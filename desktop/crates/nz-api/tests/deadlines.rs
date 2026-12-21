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

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use nz_api::{Api, ApiError, Lane, SessionJar};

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
        Api::builder(self.base.clone())
            .session(Arc::new(SessionJar::in_memory()))
            .build()
            .expect("a client")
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
