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

/// The password every account of the bench has (`perf_api.BENCH_PASSWORD`): a
/// throwaway library on loopback, so a fixture and not a secret.
pub const PASSWORD: &str = "Bench1";

/// The repository root (`mobile/rust/crates/nz-core` → up four).
pub fn repo_root() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("the repository root")
}

fn python() -> String {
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
}

impl Bench {
    /// `extra` is appended to a small seed (12 tracks, 2 playlists).
    pub fn start(extra: &[&str]) -> Self {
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
                "--runs",
                "1",
                "--serve",
                "--port",
                "0",
            ])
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
        Self { child, port, ids }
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

    /// A core, as a phone builds it, signed in as `user`. `tag` keeps two
    /// devices of one test in two directories.
    pub async fn device(&self, user: &str, tag: &str) -> (Core, PathBuf) {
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
        core.login(user, PASSWORD).await.expect("a real login");
        (core, dir)
    }
}

impl Drop for Bench {
    fn drop(&mut self) {
        stop(&mut self.child);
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
