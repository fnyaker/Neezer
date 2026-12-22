//! The SPA's transport rules, on a socket: how long a request may stay silent,
//! how many times a GET is asked, and the browser's `If-None-Match`.
//!
//! `webapp/src/lib/api.js` is the reference (`docs/agents/desktop.md`,
//! *Network errors*): a GET waits 30 s for its headers and is not asked again
//! once that deadline ran out; a mutation has no deadline; a body is untimed
//! while bytes come; a GET that met a `502` is fetched four times; a JSON GET
//! revalidates its last `ETag`. The 30 s waits cost nothing: once the server
//! holds the request, tokio's clock is paused, so an idle client jumps
//! straight to its next deadline (pausing earlier would let that jump beat the
//! server thread to the socket). Every assertion counts requests.

use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use nz_api::{Api, ApiError, Fresh, Lane, ResponseCache, SessionJar};

/// Run `request` until the server holds `received` requests and has written
/// its reply's first bytes, then pause the clock and finish it: any deadline
/// the client has now fires at once, in virtual time.
async fn after_receipt<T: Send + 'static>(
    server: &Script,
    received: usize,
    request: impl std::future::Future<Output = T> + Send + 'static,
) -> T {
    let task = tokio::spawn(request);
    let real = std::time::Instant::now();
    while server.replied.load(Ordering::SeqCst) < received {
        assert!(
            real.elapsed() < Duration::from_secs(10),
            "the request never arrived"
        );
        tokio::task::yield_now().await;
        thread::sleep(Duration::from_millis(1));
    }
    tokio::time::pause();
    task.await.expect("the request task")
}

/// What the scripted server does with the `n`-th request (0-based).
enum Reply {
    /// Write these bytes, then close.
    Send(Vec<u8>),
    /// Write these bytes, then hold the socket open and say nothing more.
    Hold(Vec<u8>),
}

/// A one-request-per-connection server that records every request head.
struct Script {
    base: String,
    heads: Arc<Mutex<Vec<String>>>,
    /// How many replies have been written (a held one included).
    replied: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
    thread: Option<thread::JoinHandle<()>>,
}

impl Script {
    fn start(reply: impl Fn(usize, &str) -> Reply + Send + 'static) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").expect("a port");
        listener.set_nonblocking(true).expect("non-blocking");
        let base = format!("http://{}", listener.local_addr().expect("an address"));
        let heads = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));
        let replied = Arc::new(AtomicUsize::new(0));
        let (seen, halt, wrote) = (Arc::clone(&heads), Arc::clone(&stop), Arc::clone(&replied));
        let thread = thread::spawn(move || {
            let mut held: Vec<TcpStream> = Vec::new();
            while !halt.load(Ordering::SeqCst) {
                let Ok((mut socket, _)) = listener.accept() else {
                    thread::sleep(Duration::from_millis(5));
                    continue;
                };
                socket.set_nonblocking(false).expect("blocking");
                let head = read_request(&mut socket);
                let n = {
                    let mut seen = seen.lock().expect("heads");
                    seen.push(head.clone());
                    seen.len() - 1
                };
                match reply(n, &head) {
                    Reply::Send(bytes) => {
                        let _ = socket.write_all(&bytes);
                    }
                    Reply::Hold(bytes) => {
                        let _ = socket.write_all(&bytes);
                        held.push(socket);
                    }
                }
                wrote.fetch_add(1, Ordering::SeqCst);
            }
        });
        Script {
            base,
            heads,
            replied,
            stop,
            thread: Some(thread),
        }
    }

    fn api(&self) -> Api {
        self.api_with(Arc::new(Copies::default()))
    }

    /// A client whose offline copy the test can read and fill, signed in as `u1`.
    fn api_with(&self, copies: Arc<Copies>) -> Api {
        let api = Api::builder(self.base.clone())
            .session(Arc::new(SessionJar::in_memory()))
            .cache(copies)
            .build()
            .expect("a client");
        api.set_owner(Some("u1".into()));
        api
    }

    fn heads(&self) -> Vec<String> {
        self.heads.lock().expect("heads").clone()
    }
}

impl Drop for Script {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

/// The offline copy, in memory.
#[derive(Default)]
struct Copies(Mutex<BTreeMap<String, String>>);

impl Copies {
    fn holding(path: &str, body: &str) -> Arc<Self> {
        let copies = Self::default();
        copies.put("u1", path, body);
        Arc::new(copies)
    }
}

impl ResponseCache for Copies {
    fn get(&self, owner: &str, path: &str) -> Option<String> {
        let rows = self.0.lock().expect("copies");
        rows.get(&format!("{owner} {path}")).cloned()
    }
    fn put(&self, owner: &str, path: &str, body: &str) {
        let mut rows = self.0.lock().expect("copies");
        rows.insert(format!("{owner} {path}"), body.to_owned());
    }
    fn delete(&self, owner: &str, path: &str) {
        let mut rows = self.0.lock().expect("copies");
        rows.remove(&format!("{owner} {path}"));
    }
}

const PAGE: &str = "/playlist/p1";
const V1: &str = r#"{"title":"v1"}"#;
const V2: &str = r#"{"title":"v2"}"#;

fn copy_of(title: &str) -> Result<Fresh<serde_json::Value>, ApiError> {
    Ok(Fresh {
        value: serde_json::json!({ "title": title }),
        from_cache: true,
    })
}

/// Wait, in real time, for something another thread does.
async fn until(what: &str, mut done: impl FnMut() -> bool) {
    let real = std::time::Instant::now();
    while !done() {
        assert!(real.elapsed() < Duration::from_secs(10), "never: {what}");
        tokio::task::yield_now().await;
        thread::sleep(Duration::from_millis(1));
    }
}

/// The request head, lower-cased, and its body read off the socket.
fn read_request(socket: &mut TcpStream) -> String {
    let mut buf = Vec::new();
    let mut byte = [0u8; 1];
    while !buf.ends_with(b"\r\n\r\n") {
        match socket.read(&mut byte) {
            Ok(1) => buf.push(byte[0]),
            _ => break,
        }
    }
    let head = String::from_utf8_lossy(&buf).to_ascii_lowercase();
    let length = head
        .lines()
        .find_map(|line| line.strip_prefix("content-length:"))
        .and_then(|value| value.trim().parse::<usize>().ok())
        .unwrap_or(0);
    let mut body = vec![0u8; length];
    let _ = socket.read_exact(&mut body);
    head
}

fn json(status: &str, extra: &str, body: &str) -> Vec<u8> {
    format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nConnection: close\r\n{extra}Content-Length: {}\r\n\r\n{body}",
        body.len()
    )
    .into_bytes()
}

/// **A GET whose server never answers costs ONE wait of 30 s, not four.**
///
/// `api.js`: « A deadline that ran out already cost the person the whole
/// wait: asking three more times would be two more minutes of the same
/// silence. » Before, the client cut at 12 s and asked three times.
#[tokio::test]
async fn a_silent_get_fails_once_at_its_deadline() {
    let server = Script::start(|_, _| Reply::Hold(Vec::new()));
    let api = server.api();
    let started = tokio::time::Instant::now();
    let answer = after_receipt(&server, 1, async move {
        api.get::<serde_json::Value>(Lane::User, "/me/playlists")
            .await
    })
    .await;
    assert_eq!(answer.err(), Some(ApiError::Offline));
    assert_eq!(
        server.heads().len(),
        1,
        "a deadline that ran out is not asked again"
    );
    let waited = started.elapsed();
    assert!(
        waited >= Duration::from_secs(30) && waited < Duration::from_secs(31),
        "the SPA's GET_DEADLINE_MS is 30 s, waited {waited:?}"
    );
}

/// **A mutation has no deadline** (an import, a sync, an upload may be long,
/// and aborting one does not undo it): the same server silence that fails a
/// GET at 30 s is waited out by a POST, which gets its answer.
#[tokio::test]
async fn a_mutation_waits_out_a_silence_that_fails_a_get() {
    let release = Arc::new(AtomicBool::new(false));
    let open = Arc::clone(&release);
    let server = Script::start(move |_, head| {
        if head.starts_with("post ") {
            // The answer comes only once the client has been idle under the
            // paused clock: any deadline it had would have fired by then.
            let open = Arc::clone(&open);
            thread::spawn(move || {
                // Bounded, so a client that gave up early fails the test
                // instead of leaving this thread (and the suite) waiting.
                let real = std::time::Instant::now();
                while !open.load(Ordering::SeqCst) && real.elapsed() < Duration::from_secs(10) {
                    thread::sleep(Duration::from_millis(5));
                }
            })
            .join()
            .expect("the gate");
            Reply::Send(json("200 OK", "", r#"{"ok":true}"#))
        } else {
            Reply::Hold(Vec::new())
        }
    });
    let api = server.api();
    let poster = api.clone();
    let posting = tokio::spawn(async move {
        poster
            .send::<serde_json::Value, serde_json::Value>(
                Lane::User,
                reqwest::Method::POST,
                "/me/import",
                Some(&serde_json::json!({"kinds": []})),
            )
            .await
    });
    let real = std::time::Instant::now();
    while server.heads().is_empty() {
        assert!(
            real.elapsed() < Duration::from_secs(10),
            "the POST never arrived"
        );
        tokio::task::yield_now().await;
        thread::sleep(Duration::from_millis(1));
    }
    tokio::time::pause();
    // A whole minute of virtual silence, which would fire any deadline.
    tokio::time::sleep(Duration::from_secs(60)).await;
    assert!(!posting.is_finished(), "a mutation has no deadline");
    tokio::time::resume();
    release.store(true, Ordering::SeqCst);
    let posted = posting
        .await
        .expect("the task")
        .expect("a mutation is waited for");
    assert_eq!(posted, Some(serde_json::json!({"ok": true})));

    let answer = after_receipt(&server, 2, async move {
        api.get::<serde_json::Value>(Lane::User, "/me").await
    })
    .await;
    assert_eq!(
        answer.err(),
        Some(ApiError::Offline),
        "the same silence on a GET runs out its deadline"
    );
}

/// **A body that stops sending is given up after 30 s of silence, once.**
#[tokio::test]
async fn a_stalled_body_fails_once() {
    let server = Script::start(|_, _| {
        Reply::Hold(
            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n[1,2,"
                .to_vec(),
        )
    });
    let api = server.api();
    let answer = after_receipt(&server, 1, async move {
        api.get::<serde_json::Value>(Lane::User, "/me/favorites")
            .await
    })
    .await;
    assert_eq!(answer.err(), Some(ApiError::Offline));
    assert_eq!(
        server.heads().len(),
        1,
        "a stall is a deadline: not asked again"
    );
}

/// **A GET that meets a `502` is fetched four times**, the SPA's `attempt < 3`
/// after the first; a mutation once.
#[tokio::test]
async fn a_transient_502_is_fetched_four_times_and_a_mutation_once() {
    let server = Script::start(|_, _| Reply::Send(json("502 Bad Gateway", "", "{}")));
    let api = server.api();
    let answer = api.get::<serde_json::Value>(Lane::User, "/me").await;
    assert!(matches!(answer, Err(ApiError::Http { status: 502, .. })));
    assert_eq!(server.heads().len(), 4);

    let posted = api
        .send::<serde_json::Value, serde_json::Value>(
            Lane::User,
            reqwest::Method::POST,
            "/playlists",
            Some(&serde_json::json!({})),
        )
        .await;
    assert!(posted.is_err());
    assert_eq!(server.heads().len(), 5, "a mutation is never replayed");
}

/// **A JSON GET revalidates, as the browser does**: the server's weak `ETag`
/// with `private, no-cache` comes back as `If-None-Match`, a `304` is the kept
/// body, and an invalidation (`forget`) keeps the validator, the way the
/// browser's HTTP cache outlives the SPA's own copy. An answer without
/// `no-cache` (a long-lived image) is never re-asked conditionally.
#[tokio::test]
async fn a_json_get_revalidates_its_etag_like_the_browser() {
    let server = Script::start(|n, head| {
        let conditional = head.contains("if-none-match: w/\"v1\"");
        match (n, conditional) {
            (0, _) => Reply::Send(json(
                "200 OK",
                "ETag: W/\"v1\"\r\nCache-Control: private, no-cache\r\n",
                r#"[{"id":"a"}]"#,
            )),
            (_, true) => Reply::Send(
                b"HTTP/1.1 304 Not Modified\r\nETag: W/\"v1\"\r\nConnection: close\r\n\r\n"
                    .to_vec(),
            ),
            (_, false) => Reply::Send(json(
                "200 OK",
                "ETag: W/\"img\"\r\nCache-Control: max-age=86400\r\n",
                r#"{"other":true}"#,
            )),
        }
    });
    let api = server.api();
    let first = api
        .get::<serde_json::Value>(Lane::User, "/me/playlists")
        .await
        .expect("the first answer");
    let second = api
        .get::<serde_json::Value>(Lane::User, "/me/playlists")
        .await
        .expect("a 304 is the kept body");
    assert_eq!(first, second);
    api.forget("/me/playlists");
    let third = api
        .get::<serde_json::Value>(Lane::User, "/me/playlists")
        .await
        .expect("still revalidated after an invalidation");
    assert_eq!(first, third);

    // A long-lived answer: no validator kept, so the next GET is plain.
    api.bytes(Lane::User, "/cover/x").await.expect("a body");
    api.bytes(Lane::User, "/cover/x").await.expect("a body");

    let heads = server.heads();
    let conditional: Vec<bool> = heads
        .iter()
        .map(|head| head.contains("if-none-match:"))
        .collect();
    assert_eq!(conditional, [false, true, true, false, false], "{heads:#?}");
}

/// **A silent link with a copy on the device costs 8 s, not 30**, and the late
/// answer still refreshes the copy (`GET_PATIENCE_MS`; before, the person waited
/// the whole deadline in front of a page the phone already held).
#[tokio::test]
async fn a_silent_get_serves_its_copy_after_eight_seconds_and_still_refreshes_it() {
    let release = Arc::new(AtomicBool::new(false));
    let open = Arc::clone(&release);
    let server = Script::start(move |_, _| {
        let real = std::time::Instant::now();
        while !open.load(Ordering::SeqCst) && real.elapsed() < Duration::from_secs(10) {
            thread::sleep(Duration::from_millis(5));
        }
        Reply::Send(json("200 OK", "", V2))
    });
    let copies = Copies::holding(PAGE, V1);
    let api = server.api_with(Arc::clone(&copies));
    let asked = tokio::spawn(async move { api.get(Lane::User, PAGE).await });
    until("the request arrives", || !server.heads().is_empty()).await;
    let started = tokio::time::Instant::now();
    tokio::time::pause();
    let answer = asked.await.expect("the task");
    assert_eq!(answer, copy_of("v1"));
    let waited = started.elapsed();
    assert!(
        waited <= Duration::from_secs(8),
        "the SPA's GET_PATIENCE_MS is 8 s, waited {waited:?}"
    );

    tokio::time::resume();
    release.store(true, Ordering::SeqCst);
    until("the copy is refreshed", || {
        copies.get("u1", PAGE).as_deref() == Some(V2)
    })
    .await;
    assert_eq!(server.heads().len(), 1, "the same request, left to finish");
}

/// **A link that dies on the request serves the copy at the first failure**:
/// four tries in front of a page the phone holds were 2.8 s of nothing.
#[tokio::test]
async fn a_dead_link_serves_its_copy_without_asking_again() {
    let server = Script::start(|_, _| Reply::Send(Vec::new()));
    let api = server.api_with(Copies::holding(PAGE, V1));
    assert_eq!(api.get(Lane::User, PAGE).await, copy_of("v1"));
    assert_eq!(server.heads().len(), 1);
    // Nothing on the device: the four tries, for they may still succeed.
    api.set_online(true);
    let bare: Result<Fresh<serde_json::Value>, _> = api.get(Lane::User, "/playlist/p2").await;
    assert_eq!(bare.err(), Some(ApiError::Offline));
    assert_eq!(server.heads().len(), 1 + 4);
}

/// **A server that restarts serves the copy too** (RFC 5861, `stale-if-error`),
/// once its four tries are spent.
#[tokio::test]
async fn a_restarting_server_serves_the_copy_after_its_tries() {
    let server = Script::start(|_, _| Reply::Send(json("502 Bad Gateway", "", "{}")));
    let api = server.api_with(Copies::holding(PAGE, V1));
    assert_eq!(api.get(Lane::User, PAGE).await, copy_of("v1"));
    assert_eq!(server.heads().len(), 4);
}

/// **A 502 proves the server is there**, so it is asked again even when the
/// request started on a link believed dead (`api.js`: « the server IS
/// reachable »).
#[tokio::test]
async fn a_502_met_while_believed_offline_is_asked_again() {
    let server = Script::start(|n, _| {
        Reply::Send(match n {
            0 => json("502 Bad Gateway", "", "{}"),
            _ => json("200 OK", "", V2),
        })
    });
    let api = server.api();
    api.set_online(false);
    let answer: Fresh<serde_json::Value> = api.get(Lane::User, "/me").await.expect("the answer");
    assert!(!answer.from_cache);
    assert_eq!(server.heads().len(), 2);
}

/// **A captive portal's page is not an answer.** It says 200 to everything: a
/// GET is a dead link asked once and the copy stays, a heart is a failure the
/// screen rolls back.
#[tokio::test]
async fn a_captive_portal_is_a_dead_link_for_a_read_and_for_a_write() {
    let server = Script::start(|_, _| {
        let page = "<html>Connexion au Wi-Fi</html>";
        Reply::Send(
            format!(
                "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{page}",
                page.len()
            )
            .into_bytes(),
        )
    });
    let copies = Copies::holding(PAGE, V1);
    let api = server.api_with(Arc::clone(&copies));
    assert_eq!(api.get(Lane::User, PAGE).await, copy_of("v1"));
    assert_eq!(copies.get("u1", PAGE).as_deref(), Some(V1));
    assert!(!api.is_online());
    assert_eq!(
        api.bytes(Lane::User, "/me/artists").await,
        Err(ApiError::Offline)
    );
    let heart = api
        .send::<serde_json::Value, serde_json::Value>(
            Lane::User,
            reqwest::Method::POST,
            "/favorite",
            Some(&serde_json::json!({"id": "t", "on": true})),
        )
        .await;
    assert_eq!(heart, Err(ApiError::Offline));
    assert_eq!(server.heads().len(), 3, "each asked once");
}

/// **A connection that never opens costs ONE wait of 10 s.** The listener's
/// queue is full, so the kernel drops every further SYN: a link that swallows
/// packets. Before, four connections of 4 s — 18.8 s with the backoffs — none of
/// which a link with a 1.3 s round trip could finish.
#[cfg(target_os = "linux")]
#[tokio::test]
async fn a_connection_that_never_opens_fails_once_after_ten_seconds() {
    let socket = tokio::net::TcpSocket::new_v4().expect("a socket");
    socket
        .bind("127.0.0.1:0".parse().expect("an address"))
        .expect("a port");
    let listener = socket.listen(0).expect("a listener");
    let address = listener.local_addr().expect("an address");
    let mut fillers = Vec::new();
    while let Ok(filler) = TcpStream::connect_timeout(&address, Duration::from_millis(300)) {
        fillers.push(filler);
        assert!(fillers.len() < 16, "the queue never fills");
    }
    let api = Api::builder(format!("http://{address}"))
        .session(Arc::new(SessionJar::in_memory()))
        .build()
        .expect("a client");
    tokio::time::pause();
    let started = tokio::time::Instant::now();
    let answer = api.bytes(Lane::User, "/me").await;
    assert_eq!(answer, Err(ApiError::Offline));
    let waited = started.elapsed();
    assert!(
        waited >= Duration::from_secs(10) && waited < Duration::from_secs(11),
        "one connection of 10 s, waited {waited:?}"
    );
}

/// **A sleeve's silent host is asked once** (12 s), and the wait between two
/// tries holds no slot: six dead sleeves must not queue the tapped track.
#[tokio::test]
async fn a_silent_sleeve_host_is_asked_once() {
    let server = Script::start(|_, _| Reply::Hold(Vec::new()));
    let api = server.api();
    let url = format!("{}/sleeve.jpg", server.base);
    let started = tokio::time::Instant::now();
    let answer = after_receipt(
        &server,
        1,
        async move { api.bytes_url(Lane::User, &url).await },
    )
    .await;
    assert_eq!(answer, Err(ApiError::Offline));
    assert_eq!(server.heads().len(), 1);
    assert!(started.elapsed() < Duration::from_secs(13));
}

/// The SPA's numbers and its slow routes, read from the SPA itself.
#[test]
fn the_deadlines_are_the_spas_own() {
    let source = std::fs::read_to_string(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../../webapp/src/lib/api.js"
    ))
    .expect("api.js");
    let number = |name: &str| -> u64 {
        let line = source
            .lines()
            .find_map(|line| line.strip_prefix(&format!("export const {name} = ")))
            .unwrap_or_else(|| panic!("{name} left api.js"));
        line.trim_end_matches(';').parse().expect("a number")
    };
    let ms = |d: Duration| d.as_millis() as u64;
    assert_eq!(number("GET_PATIENCE_MS"), ms(nz_api::GET_PATIENCE));
    assert_eq!(number("GET_DEADLINE_MS"), ms(nz_api::GET_DEADLINE));
    assert_eq!(number("SLOW_GET_MS"), ms(nz_api::SLOW_GET_DEADLINE));
    let slow: std::collections::BTreeSet<&str> = source
        .lines()
        .filter(|line| line.contains("SLOW_GET)"))
        .map(|line| {
            let route = line.split("req(\"").nth(1).expect("a route");
            route.split(['"', '?']).next().expect("a path")
        })
        .collect();
    assert_eq!(
        slow,
        nz_api::SLOW_GETS.into_iter().collect(),
        "api.js SLOW_GET routes"
    );
}

/// [08 R7] A queue published to a controller goes out gzipped from 16 KiB, as the
/// SPA's (`remote/wire.js#jsonBody`); a small one, and any other route (which
/// would not inflate it), goes as it is.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_long_published_queue_goes_out_gzipped() {
    let server = Script::start(|_, _| Reply::Send(json("200 OK", "", V1)));
    let api = server.api();
    let row = |i: usize| serde_json::json!({ "id": i, "title": format!("Titre {i}"), "artist": "Une voix" });
    let long = serde_json::json!({ "queue": (0..1_000).map(row).collect::<Vec<_>>() });
    let short = serde_json::json!({ "queue": [row(0)] });
    let plain = long.to_string().len();
    for (path, body) in [
        ("/remote/host/phone", &long),
        ("/remote/host/phone", &short),
        ("/playlist", &long),
    ] {
        api.send::<_, serde_json::Value>(Lane::User, nz_api::Method::POST, path, Some(body))
            .await
            .expect("sent");
    }
    let zipped: Vec<bool> = server
        .heads()
        .iter()
        .map(|head| head.to_lowercase().contains("content-encoding: gzip"))
        .collect();
    assert_eq!(zipped, [true, false, false]);
    let sent: u64 = api.stats().iter().map(|tag| tag.bytes_out).sum();
    let small = sent as usize - plain - short.to_string().len();
    println!("MEASURE 1000-row queue: {plain} bytes plain, {small} gzipped");
    assert!(small * 5 < plain, "{small} bytes of {plain}");
}
