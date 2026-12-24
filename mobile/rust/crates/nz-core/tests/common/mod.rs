//! The REAL server for the core's tests: `tools/perf_api.py --serve` on a
//! throwaway SQLite database, the same bench `nz-api/tests/bench.rs` and the
//! SPA's browser benches start. A hand-written fake answers what its author
//! believed the server says; this answers what the server says.
//!
//! Twice that difference reached a phone (2026-12-20): `/api/me/playlists`
//! carries NEGATIVE positions (a new playlist goes first, `MIN(position) - 1`),
//! which `u32` refused, so the whole Playlists shelf failed to load; and
//! `POST /api/playlists` answers `{ok, id, version, …}` with no title, which a
//! full `Playlist` refused, so no playlist could be created. Both fakes had
//! invented the field the real server never sends.
//!
//! The bench needs an interpreter that can `import neezer` (`pip install -e .`).
//! `NZ_PYTHON=/path/to/python` overrides the search. There is no `#[ignore]`:
//! the mobile `rust` job installs the server, and a skipped test would hide the
//! very drift it exists for.

#![allow(dead_code)]

use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant};

use nz_core::core::{Core, CoreConfig};
use nz_core::player::{Command as Press, Player, TrackRef};

/// The password every account of the bench has (`perf_api.BENCH_PASSWORD`): a
/// throwaway library on loopback, so a fixture and not a secret.
pub const PASSWORD: &str = "Bench1";

/// The account of [`Bench::solo`] (`tests/solo_server.py`), a fixture as well.
pub const SOLO_PASSWORD: &str = "Zx9-corbeau-lune";

/// The repository root (`mobile/rust/crates/nz-core` → up four).
pub fn repo_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("the repository root")
}

/// Asked once a binary: the question itself starts an interpreter and imports
/// the server (0.3 s), and a binary starts up to 36 servers.
fn python() -> &'static str {
    static FOUND: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    FOUND.get_or_init(find_python)
}

fn find_python() -> String {
    let candidates: Vec<String> = std::env::var("NZ_PYTHON")
        .ok()
        .into_iter()
        .chain([
            "python3".to_owned(),
            repo_root().join(".venv/bin/python").display().to_string(),
            repo_root().join("venv/bin/python").display().to_string(),
        ])
        .collect();
    for candidate in &candidates {
        let usable = Command::new(candidate)
            .args(["-c", "import peewee, neezer"])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|status| status.success())
            .unwrap_or(false);
        if usable {
            return candidate.clone();
        }
    }
    panic!(
        "no Python interpreter can `import neezer` (tried: {}). Install the server: \
         `python3 -m venv .venv && .venv/bin/pip install -e .`, or point NZ_PYTHON at one.",
        candidates.join(", ")
    );
}

/// A `perf_api.py` server on a throwaway database, stopped on drop.
pub struct Bench {
    child: Child,
    pub port: u16,
    pub ids: serde_json::Value,
    /// Every request the server took, one JSON line each (`tools/wirelog.py`):
    /// the wire contract's native half reads it ([`Bench::wire_since`]).
    pub wire_log: PathBuf,
    /// The test-only failure rules (`tools/wirelog.py#Faults`, `--fault-file`):
    /// [`Bench::fault`] arms one, the same way `run.mjs`'s `ctx.fault` does.
    pub faults: PathBuf,
    /// A [`Bench::solo`] server's own directory, removed on drop.
    home: Option<PathBuf>,
}

impl Bench {
    /// `extra` is appended to a small seed (12 tracks, 2 playlists).
    pub fn start(extra: &[&str]) -> Self {
        let wire_log = std::env::temp_dir().join(format!(
            "nz-core-wire-{}-{}.jsonl",
            std::process::id(),
            WIRE_LOGS.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let faults = wire_log.with_extension("faults.json");
        let mut child = Command::new(python())
            .arg(repo_root().join("tools/perf_api.py"))
            .args([
                "--tracks",
                "12",
                "--playlists",
                "2",
                "--favorites",
                "4",
                "--big-playlist",
                "6",
                // The seed and the server, no timing of 27 routes: half the start.
                "--runs",
                "0",
                "--serve",
                "--port",
                "0",
                "--request-log",
            ])
            .arg(&wire_log)
            .arg("--fault-file")
            .arg(&faults)
            .args(extra)
            .current_dir(repo_root())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .stdin(Stdio::null())
            .spawn()
            .expect("start perf_api.py");
        let stdout = child.stdout.take().expect("its stdout");
        let (sender, receiver) = mpsc::channel::<String>();
        std::thread::spawn(move || {
            for line in BufReader::new(stdout).lines().map_while(Result::ok) {
                let _ = sender.send(line);
            }
        });
        let deadline = Instant::now() + Duration::from_secs(180);
        let mut ready = None;
        while let Some(left) = deadline.checked_duration_since(Instant::now()) {
            match receiver.recv_timeout(left) {
                Ok(line) if line.starts_with("READY ") => {
                    let mut parts = line.splitn(3, ' ');
                    parts.next();
                    let port = parts.next().and_then(|port| port.parse::<u16>().ok());
                    let ids = parts
                        .next()
                        .and_then(|raw| serde_json::from_str(raw).ok())
                        .unwrap_or(serde_json::Value::Null);
                    ready = port.map(|port| (port, ids));
                    break;
                }
                Ok(_) => continue,
                Err(_) => break,
            }
        }
        let (port, ids) = ready.expect("perf_api.py never printed READY");
        Self {
            child,
            port,
            ids,
            wire_log,
            faults,
            home: None,
        }
    }

    /// The real application led by ONE source and no Deezer
    /// (`tests/solo_server.py`, the server of `test_one_source.py`): its account
    /// is `alice` / [`SOLO_PASSWORD`].
    pub fn solo(source: &str) -> Self {
        let home = std::env::temp_dir().join(format!(
            "nz-core-solo-{}-{}",
            std::process::id(),
            WIRE_LOGS.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&home);
        std::fs::create_dir_all(&home).expect("the server's directory");
        let config = home.join("neezer.conf");
        std::fs::write(
            &config,
            format!(
                "[base]\ndatabase_uri = sqlite:///{0}/neezer.db\n[webapp]\ncache_dir = {0}/cache\n\
                 mount_webui = on\nmount_api = on\n",
                home.display()
            ),
        )
        .expect("its configuration");
        let ports = home.join("port");
        let mut command = Command::new(python());
        for (name, _) in std::env::vars_os() {
            // No setting of this machine reaches it, a credential least of all.
            let text = name.to_string_lossy();
            if ["DEEZER_", "NEEZER_", "SUPYSONIC_"]
                .iter()
                .any(|prefix| text.starts_with(prefix))
            {
                command.env_remove(&name);
            }
        }
        let mut child = command
            .args(["-m", "tests.solo_server"])
            .arg(&config)
            .arg(source)
            .arg(&ports)
            .current_dir(repo_root())
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::inherit())
            .spawn()
            .expect("start tests.solo_server");
        let deadline = Instant::now() + Duration::from_secs(180);
        let port = loop {
            // Written under another name then renamed: never read by half.
            if let Some(port) = std::fs::read_to_string(&ports)
                .ok()
                .and_then(|text| text.trim().parse::<u16>().ok())
            {
                break port;
            }
            let gone = child.try_wait().ok().flatten();
            assert!(gone.is_none(), "tests.solo_server ended: {gone:?}");
            assert!(
                Instant::now() < deadline,
                "tests.solo_server never listened"
            );
            std::thread::sleep(Duration::from_millis(50));
        };
        Self {
            child,
            port,
            ids: serde_json::Value::Null,
            wire_log: home.join("wire.jsonl"),
            faults: home.join("faults.json"),
            home: Some(home),
        }
    }

    /// The requests a [`Bench::solo`] server tried to send, and what its source
    /// was asked, one line each.
    pub fn asked_outside(&self) -> Vec<String> {
        let home = self.home.as_ref().expect("a solo server");
        std::fs::read_to_string(home.join("port.out"))
            .unwrap_or_default()
            .lines()
            .map(str::to_owned)
            .collect()
    }

    /// Makes the server fail the next `method path` with `status`: `after`
    /// lets the application apply it first (the ambiguous failure, a `503`
    /// after the write landed), `before` refuses it unseen (`tools/wirelog.py`).
    pub fn fault(&self, method: &str, path: &str, status: u16, after: bool) {
        let mut rules: Vec<serde_json::Value> = std::fs::read_to_string(&self.faults)
            .ok()
            .and_then(|raw| serde_json::from_str(&raw).ok())
            .unwrap_or_default();
        rules.push(serde_json::json!({
            "m": method,
            "p": path,
            "status": status,
            "when": if after { "after" } else { "before" },
        }));
        std::fs::write(&self.faults, serde_json::to_string(&rules).expect("rules"))
            .expect("the fault file");
    }

    /// Where the wire log stands now: pass it to [`Bench::wire_since`] after
    /// the action.
    pub fn wire_mark(&self) -> usize {
        read_wire(&self.wire_log).len()
    }

    /// The requests taken since `mark`, waiting (bounded, on the file, never a
    /// fixed sleep) until there are at least `at_least` of them.
    pub fn wire_since(&self, mark: usize, at_least: usize) -> Vec<Wire> {
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            let lines = read_wire(&self.wire_log);
            let new: Vec<Wire> = lines.into_iter().skip(mark).collect();
            if new.len() >= at_least || Instant::now() >= deadline {
                return new;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    /// Asserts that the API requests since `mark` are EXACTLY the web's
    /// recording for `contract` (`webapp/test/wire/contracts/<contract>.json`,
    /// written by `webapp/test/wire/run.mjs`): same order, same method and
    /// route, same query, same body keys, same priority headers. Ids are
    /// compared by shape (`{id}`), since two runs mint their own; the
    /// contract's `ignore` prefixes (a poll that interleaves) are left out on
    /// both sides.
    pub fn assert_wire(&self, mark: usize, contract: &str) {
        let path = repo_root()
            .join("webapp/test/wire/contracts")
            .join(format!("{contract}.json"));
        let raw = std::fs::read_to_string(&path)
            .unwrap_or_else(|error| panic!("no wire contract {}: {error}", path.display()));
        let parsed: serde_json::Value = serde_json::from_str(&raw)
            .unwrap_or_else(|error| panic!("{} is not JSON: {error}", path.display()));
        let expected: Vec<Wire> = serde_json::from_value(parsed["requests"].clone())
            .unwrap_or_else(|error| panic!("{}: requests: {error}", path.display()));
        let strings = |key: &str| -> Vec<String> {
            parsed[key]
                .as_array()
                .map(|list| {
                    list.iter()
                        .filter_map(|item| item.as_str().map(str::to_owned))
                        .collect()
                })
                .unwrap_or_default()
        };
        let ignore = strings("ignore");
        // `run.mjs`'s `loose`: headers whose value is the client's transport
        // (an audio element's `Range`), dropped from both halves.
        let loose = strings("loose");
        let counted = |wire: &Wire| {
            let path = token_shaped(&wire.p);
            // « Appareils »: said at the pace the server sets (normalize.mjs#counted).
            path != "/api/remote/here"
                && (path.starts_with("/api/") || path.starts_with("/rest/"))
                && !ignore.iter().any(|rule| ignored(rule, &path))
        };
        let unheaded = |mut wire: Wire| {
            wire.h
                .retain(|key, _| !loose.iter().any(|name| name == key));
            wire
        };
        let expected: Vec<Wire> = expected.into_iter().map(unheaded).collect();
        // The web's half ends once the page went QUIET (`run.mjs`, `QUIET_MS`):
        // the same here, so a request the core sends late (a refresh, a
        // re-read) is in the recording instead of after it. Lines are counted
        // on the file, which the server appends as each answer leaves.
        let deadline = Instant::now() + Duration::from_secs(20);
        let mut seen = usize::MAX;
        let mut since = Instant::now();
        let got = loop {
            let got: Vec<Wire> = self
                .wire_since(mark, 0)
                .into_iter()
                .filter(counted)
                .map(unheaded)
                .collect();
            if got.len() != seen {
                seen = got.len();
                since = Instant::now();
            }
            let quiet = since.elapsed() >= WIRE_QUIET;
            if (got.len() >= expected.len() && quiet) || Instant::now() >= deadline {
                break got;
            }
            std::thread::sleep(Duration::from_millis(20));
        };
        let mut expected: Vec<String> = expected.iter().map(Wire::normalized).collect();
        let mut got: Vec<String> = got.iter().map(Wire::normalized).collect();
        // `run.mjs`'s `unordered`: reads fired in one tick, logged as their
        // answers leave — the contract is their set, compared sorted.
        if parsed["unordered"].as_bool() == Some(true) {
            expected.sort();
            got.sort();
        }
        assert_eq!(
            got,
            expected,
            "{contract}: the native core's requests differ from the web's ({})",
            path.display()
        );
    }

    /// The core's NEXT offline warm starts at once, its reads 20 ms apart: the same
    /// requests in the same order, without the ten seconds the app leaves to the
    /// screens (a warm after that one waits as in the app: its reads stay out of
    /// what a test measures). Called before the first list; [`Bench::wait_warm`] still waits for
    /// every one of them.
    pub fn warm_at_once(&self, core: &Core) {
        core.set_warm_pace(Duration::from_millis(50), Duration::from_millis(20));
    }

    /// Waits, on the wire log (never a sleep), until the core's offline warm
    /// read every playlist of `ids` after `from` (`library/life.rs#warm`) —
    /// the recorder's own wait before each action (`run.mjs#warmWatch`), so a
    /// contract never catches the warm in the middle of an action.
    pub fn wait_warm(&self, from: usize, ids: &[String]) {
        let deadline = Instant::now() + Duration::from_secs(60);
        loop {
            let lines = self.wire_since(from, 0);
            let missing: Vec<&String> = ids
                .iter()
                .filter(|id| {
                    !lines.iter().any(|line| {
                        line.m == "GET"
                            && line.p == format!("/api/playlist/{id}")
                            && line.h.contains_key("X-NS-Background")
                    })
                })
                .collect();
            if missing.is_empty() {
                return;
            }
            assert!(
                Instant::now() < deadline,
                "the core's playlist warm never read {missing:?}"
            );
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    pub fn base(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    /// The seed's small playlist (the bench's `ids.small`).
    pub fn small_playlist(&self) -> String {
        self.ids["small"]
            .as_str()
            .unwrap_or_else(|| panic!("the bench printed no playlist id: {}", self.ids))
            .to_owned()
    }

    /// The seed's big playlist (`ids.big`, « Playlist 0 »).
    pub fn big_playlist(&self) -> String {
        self.ids["big"]
            .as_str()
            .unwrap_or_else(|| panic!("the bench printed no playlist id: {}", self.ids))
            .to_owned()
    }

    /// A core, as a phone builds it, signed in as `user`. `tag` keeps two
    /// devices of one test in two directories.
    pub async fn device(&self, user: &str, tag: &str) -> (Core, PathBuf) {
        self.device_as(user, PASSWORD, tag).await
    }

    pub async fn device_as(&self, user: &str, password: &str, tag: &str) -> (Core, PathBuf) {
        let dir = std::env::temp_dir().join(format!(
            "nz-core-real-{}-{}-{tag}",
            std::process::id(),
            self.port
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("data")).expect("a data dir");
        std::fs::create_dir_all(dir.join("cache")).expect("a cache dir");
        let core = Core::new(CoreConfig {
            data_dir: dir.join("data"),
            cache_dir: dir.join("cache"),
            app_version: "0.0.0-real".to_owned(),
            version_code: 2_000_001,
            sdk_int: 35,
            device_name: format!("real-{tag}"),
        })
        .expect("a core");
        core.set_server(&self.base()).await.expect("the server");
        core.login(user, password).await.expect("a real login");
        (core, dir)
    }
}

impl Drop for Bench {
    fn drop(&mut self) {
        stop(&mut self.child);
        let _ = std::fs::remove_file(&self.wire_log);
        let _ = std::fs::remove_file(&self.faults);
        if let Some(home) = &self.home {
            let _ = std::fs::remove_dir_all(home);
        }
    }
}

/// SIGTERM first (the bench removes its throwaway library on it), SIGKILL only
/// as a last resort — the same reasoning as `nz-api/tests/bench.rs`.
fn stop(child: &mut Child) {
    const SIGTERM: i32 = 15;
    unsafe extern "C" {
        fn kill(pid: i32, signal: i32) -> i32;
    }
    if matches!(child.try_wait(), Ok(Some(_))) {
        return;
    }
    // SAFETY: the pid of a child this struct owns, and the platform's SIGTERM.
    unsafe {
        kill(child.id() as i32, SIGTERM);
    }
    let deadline = Instant::now() + Duration::from_secs(20);
    while Instant::now() < deadline {
        if matches!(child.try_wait(), Ok(Some(_))) {
            return;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    let _ = child.kill();
    let _ = child.wait();
}

/// A plain `nz-api` client signed in as `user`: what a SECOND client (the web
/// app, another device) reads and writes, raw, beside the phone's core.
pub async fn raw_client(bench: &Bench, user: &str) -> nz_api::Api {
    let api = nz_api::Api::builder(bench.base())
        .session(std::sync::Arc::new(nz_api::SessionJar::in_memory()))
        .build()
        .expect("a client");
    api.login(user, PASSWORD).await.expect("a raw login");
    api
}

/// `run.mjs`'s `QUIET_MS`: no new request for this long = the action is over.
pub const WIRE_QUIET: Duration = Duration::from_millis(1500);

static WIRE_LOGS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

/// One request, as `tools/wirelog.py` wrote it.
#[derive(Debug, Clone, serde::Deserialize)]
pub struct Wire {
    pub m: String,
    pub p: String,
    #[serde(default)]
    pub q: std::collections::BTreeMap<String, Vec<String>>,
    #[serde(default)]
    pub b: serde_json::Value,
    #[serde(default)]
    pub h: std::collections::BTreeMap<String, serde_json::Value>,
    #[serde(default)]
    pub s: Option<u16>,
}

impl Wire {
    /// The comparable form: ids by shape, everything else as sent. The status
    /// is left out: it is the server's answer, not what the client did.
    pub fn normalized(&self) -> String {
        let query: Vec<String> = self
            .q
            .iter()
            .map(|(key, values)| {
                let values: Vec<String> =
                    values.iter().map(|value| id_shape(value, false)).collect();
                format!("{key}={}", values.join(","))
            })
            .collect();
        let path: Vec<String> = self.p.split('/').map(|part| id_shape(part, true)).collect();
        format!(
            "{} {}?{} body={} headers={}",
            self.m,
            path.join("/"),
            query.join("&"),
            self.b,
            serde_json::to_string(&self.h).unwrap_or_default()
        )
    }
}

/// A public link's capability (`playlist_share.py#_TOKEN_RE`: the share id of
/// 16–24 URL-safe characters, a dot, its 24-character MAC) — `normalize.mjs`'s
/// `TOKEN`. Minted per run, so compared by shape.
pub fn is_token(part: &str) -> bool {
    let safe = |text: &str| {
        text.bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
    };
    match part.split_once('.') {
        Some((id, mac)) => {
            (16..=24).contains(&id.len()) && mac.len() == 24 && safe(id) && safe(mac)
        }
        None => false,
    }
}

/// The path with each capability as `{token}` (`normalize.mjs#tokenShaped`):
/// what a contract stores and what an `ignore` prefix is matched against.
pub fn token_shaped(path: &str) -> String {
    path.split('/')
        .map(|part| if is_token(part) { "{token}" } else { part })
        .collect::<Vec<_>>()
        .join("/")
}

/// One `ignore` rule (`normalize.mjs#ignored`): a prefix of the path as logged,
/// or of the path with its ids shaped (`/api/party/{id}/clock`); a rule ending
/// in `$` is one exact path (`/api/party/{id}$`: the guest's poll, not `/join`).
pub fn ignored(rule: &str, path: &str) -> bool {
    let shaped: Vec<String> = path.split('/').map(|part| id_shape(part, true)).collect();
    let shaped = shaped.join("/");
    match rule.strip_suffix('$') {
        Some(exact) => path == exact || shaped == exact,
        None => path.starts_with(rule) || shaped.starts_with(rule),
    }
}

/// `{id}` for an id, `{token}` for a capability, the text itself otherwise — the same rule as
/// `webapp/test/wire/normalize.mjs`: a UUID or a long hex anywhere, a number
/// only in the path (the fourth tag is 4) (in the query it is a limit or an offset).
pub fn id_shape(part: &str, in_path: bool) -> String {
    if is_token(part) {
        return "{token}".to_owned();
    }
    let hex = part.len() >= 16
        && part.chars().all(|c| c.is_ascii_hexdigit() || c == '-')
        && part.chars().any(|c| c.is_ascii_digit());
    let number = in_path && !part.is_empty() && part.chars().all(|c| c.is_ascii_digit());
    if hex || number {
        "{id}".to_owned()
    } else {
        part.to_owned()
    }
}

fn read_wire(path: &std::path::Path) -> Vec<Wire> {
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    raw.lines()
        .filter(|line| !line.trim().is_empty())
        .filter_map(|line| serde_json::from_str(line).ok())
        .collect()
}

fn to_play(id: &str, title: &str) -> TrackRef {
    TrackRef {
        key: id.to_owned(),
        id: id.to_owned(),
        title: title.to_owned(),
        artists: String::new(),
        album: String::new(),
        album_id: None,
        artist_id: None,
        cover: None,
        duration_s: 3,
        episode: false,
        liked: false,
        artist_refs: Vec::new(),
        source: None,
        gain: None,
    }
}

/// Plays `id` from the server until something is heard, as a device's callback
/// asks for it.
pub fn hear(player: &Player, sink: &mut nz_audio::ExternalSink, id: &str, title: &str) {
    player.command(
        Press::PlayQueue {
            tracks: vec![to_play(id, title)],
            start: 0,
            context: None,
        },
        1,
    );
    let deadline = Instant::now() + Duration::from_secs(120);
    let mut buffer = vec![0.0f32; 480 * 2];
    loop {
        buffer.fill(0.0);
        sink.render(&mut buffer);
        if buffer.iter().any(|sample| sample.abs() > 1e-3) {
            return;
        }
        assert!(
            Instant::now() < deadline,
            "« {title} » never sounded: {:?} {:?}",
            player.position(),
            player.snapshot()
        );
        std::thread::sleep(Duration::from_millis(10));
    }
}
