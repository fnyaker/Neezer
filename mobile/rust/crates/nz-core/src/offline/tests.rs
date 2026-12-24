//! MB15's own bench: a real queue, a real store, a real HTTP server, and the
//! numbers the lot's acceptance asks for.
//!
//! The server is this file's own, deliberately: `nz-core`'s `core::testing` is
//! MB2's private module and `nz_offline::testing::TestServer` keeps its base URL
//! to itself, so a lot that needs a *playlist route* AND a counted body brings
//! the twenty lines it needs. It speaks the same wire the real server does
//! (`/api/version`, `/api/playlist/<id>`, `/api/stream/<id>`), throttles its link
//! through a token bucket (`Link`'s rule: a loopback bench that measures the
//! kernel proves nothing about rule 1), and counts two numbers per stream: how
//! many times it was ASKED (`hits`, the "never re-fetched" proof) and how many
//! bytes it SENT (`delivered`, the acceptance's bytes).
//!
//! Nothing here sleeps to "let it settle": a test waits on the state it needs
//! (a set's `done`, the meter's cap) through [`wait_until`], which yields to the
//! runtime instead of blocking it.

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use nz_api::{Lane, Quality};

use super::*;

// --- a local server whose link has a speed ---------------------------------

/// A token bucket shared by every connection: the "link". Without one, a
/// loopback test measures the kernel and rule 1's criterion is unmeasurable.
struct Bucket {
    rate: f64,
    state: Mutex<(Instant, f64)>,
}

impl Bucket {
    fn new(rate: Option<f64>) -> Arc<Bucket> {
        Arc::new(Bucket {
            rate: rate.unwrap_or(0.0),
            state: Mutex::new((Instant::now(), 16.0 * 1024.0)),
        })
    }

    fn take(&self, bytes: usize) {
        if self.rate <= 0.0 {
            return;
        }
        loop {
            let wait = {
                let mut state = self.state.lock().unwrap_or_else(|error| error.into_inner());
                let now = Instant::now();
                let burst = 16.0 * 1024.0;
                state.1 =
                    (state.1 + now.duration_since(state.0).as_secs_f64() * self.rate).min(burst);
                state.0 = now;
                let need = bytes as f64;
                if state.1 >= need {
                    state.1 -= need;
                    return;
                }
                (need - state.1) / self.rate
            };
            std::thread::sleep(Duration::from_secs_f64(wait.max(0.001)));
        }
    }
}

/// `GET /api/playlist/<id>`'s body: the same shape the server sends, one row per
/// id (`nz-model::PlaylistPage`), with the fields a row draws.
fn playlist_json(id: &str, title: &str, tracks: &[&str]) -> String {
    let rows: Vec<String> = tracks
        .iter()
        .map(|track| {
            format!(
                r#"{{"deezer_id":"{track}","title":"Titre {track}","duration":200,"explicit":false,"artist":{{"deezer_id":"9","name":"Artiste"}},"display_artist":"Artiste","album":{{"deezer_id":"8","title":"Album","cover":"/api/cover/8"}}}}"#
            )
        })
        .collect();
    format!(
        r#"{{"playlist":{{"id":"{id}","title":"{title}"}},"tracks":[{}]}}"#,
        rows.join(",")
    )
}

/// The bench's server: one listener, a link with a speed, counted hits and bytes.
struct Fake {
    base: String,
    stop: Arc<AtomicBool>,
    hits: Arc<Mutex<HashMap<String, usize>>>,
    delivered: Arc<Mutex<HashMap<String, u64>>>,
}

impl Fake {
    /// `bodies` maps a stream id to its byte count; `playlist` is the JSON one
    /// `/api/playlist/<anything>` answers.
    fn start(rate: Option<f64>, bodies: HashMap<String, usize>, playlist: String) -> Fake {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let base = format!("http://{}", listener.local_addr().expect("address"));
        let hits: Arc<Mutex<HashMap<String, usize>>> = Arc::default();
        let delivered: Arc<Mutex<HashMap<String, u64>>> = Arc::default();
        let stop = Arc::new(AtomicBool::new(false));
        let bucket = Bucket::new(rate);
        let bodies = Arc::new(bodies);
        let playlist = Arc::new(playlist);
        let (hits_for, delivered_for, stop_for) =
            (Arc::clone(&hits), Arc::clone(&delivered), Arc::clone(&stop));
        std::thread::Builder::new()
            .name("nz-offline-test-server".to_owned())
            .spawn(move || {
                for stream in listener.incoming() {
                    let Ok(stream) = stream else {
                        if stop_for.load(Ordering::Acquire) {
                            break;
                        }
                        continue;
                    };
                    let bodies = Arc::clone(&bodies);
                    let playlist = Arc::clone(&playlist);
                    let bucket = Arc::clone(&bucket);
                    let hits = Arc::clone(&hits_for);
                    let delivered = Arc::clone(&delivered_for);
                    std::thread::spawn(move || {
                        serve(stream, &bodies, &playlist, &bucket, &hits, &delivered)
                    });
                }
            })
            .expect("a server thread");
        Fake {
            base,
            stop,
            hits,
            delivered,
        }
    }

    fn hits(&self, id: &str) -> usize {
        self.hits
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .get(id)
            .copied()
            .unwrap_or(0)
    }

    fn delivered(&self, id: &str) -> u64 {
        self.delivered
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .get(id)
            .copied()
            .unwrap_or(0)
    }
}

impl Drop for Fake {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
    }
}

fn serve(
    mut stream: TcpStream,
    bodies: &HashMap<String, usize>,
    playlist: &str,
    bucket: &Bucket,
    hits: &Mutex<HashMap<String, usize>>,
    delivered: &Mutex<HashMap<String, u64>>,
) {
    let mut buffer = [0u8; 4096];
    let read = stream.read(&mut buffer).unwrap_or(0);
    let request = String::from_utf8_lossy(&buffer[..read]).to_string();
    let path = request
        .split_whitespace()
        .nth(1)
        .unwrap_or("/")
        .split('?')
        .next()
        .unwrap_or("/")
        .to_owned();
    let id = path.rsplit('/').next().unwrap_or_default().to_owned();

    if path == "/api/version" {
        let body = r#"{"version":"9.9.9"}"#;
        let _ = stream.write_all(
            format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            )
            .as_bytes(),
        );
        return;
    }
    // The favourites answer the same rows as the playlist (`{"tracks": [...]}`;
    // the page's extra `playlist` key is ignored by `TrackList`).
    if path.starts_with("/api/playlist/") || path == "/api/me/favorites" {
        let _ = stream.write_all(
            format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{playlist}",
                playlist.len()
            )
            .as_bytes(),
        );
        return;
    }
    if path == "/api/gains" {
        *hits
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .entry("gains".to_owned())
            .or_default() += 1;
        let body = r#"{"gains":{"101":-7.5,"102":null}}"#;
        let _ = stream.write_all(
            format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            )
            .as_bytes(),
        );
        return;
    }
    // Every stream request is counted, a refused one too: « Réessayer » is
    // proven by the requests it makes (and the ones it must not make).
    *hits
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .entry(id.clone())
        .or_default() += 1;
    let Some(&len) = bodies.get(&id) else {
        let _ = stream.write_all(
            b"HTTP/1.1 404 Not Found\r\nContent-Length: 2\r\nConnection: close\r\n\r\nno",
        );
        return;
    };
    let _ = stream.write_all(
        b"HTTP/1.1 200 OK\r\nContent-Type: audio/ogg\r\nAccept-Ranges: none\r\nConnection: close\r\n\r\n",
    );
    let mut chunk = vec![0u8; 16 * 1024];
    let mut sent = 0usize;
    while sent < len {
        let take = (len - sent).min(chunk.len());
        for (index, byte) in chunk[..take].iter_mut().enumerate() {
            *byte = ((sent + index) % 251) as u8;
        }
        bucket.take(take);
        if stream.write_all(&chunk[..take]).is_err() {
            return;
        }
        *delivered
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .entry(id.clone())
            .or_default() += take as u64;
        sent += take;
    }
}

// --- the scaffolding --------------------------------------------------------

/// One test's two roots, removed on drop (a few kB of SQLite and the files it
/// downloaded; nothing big ever lands in `/tmp`'s tmpfs).
struct Scratch(std::path::PathBuf);

impl Scratch {
    fn new(tag: &str) -> Scratch {
        static NEXT: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "neezer-mb15-{tag}-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("data")).expect("data dir");
        std::fs::create_dir_all(dir.join("cache")).expect("cache dir");
        Scratch(dir)
    }

    fn core(&self) -> Core {
        Core::new(crate::core::CoreConfig {
            data_dir: self.0.join("data"),
            cache_dir: self.0.join("cache"),
            app_version: "0.0.0-test".to_owned(),
            version_code: 2_000_001,
            sdk_int: 35,
            device_name: "test".to_owned(),
        })
        .expect("a core over a throwaway directory")
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// A core pointed at `server`, with a session owner (what `restore` leaves).
async fn core_for(server: &Fake, scratch: &Scratch) -> Arc<Core> {
    let core = Arc::new(scratch.core());
    core.set_server(&server.base)
        .await
        .expect("the probe answers /api/version");
    core.api()
        .expect("a client")
        .set_owner(Some("7".to_owned()));
    core
}

/// Wait on a state, yielding to the runtime — never a sleep to "let it settle"
/// (worker rule 6: a test waits on an event).
async fn wait_until(timeout: Duration, mut done: impl FnMut() -> bool) -> bool {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
        if done() {
            return true;
        }
        if tokio::time::Instant::now() >= deadline {
            return done();
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

fn stream_bodies(ids: &[&str], size: usize) -> HashMap<String, usize> {
    ids.iter().map(|id| ((*id).to_owned(), size)).collect()
}

// --- the tests --------------------------------------------------------------

/// **The acceptance's first row.** A playlist's download queues every title it
/// holds with ONE read, publishes them through the worker, and the whole thing
/// costs the counted requests the PR prints: **1** read on the `offline` tag and
/// **1** body per title on `downloads`, 16 384 bytes for two 8 KiB files.
///
/// The list the settings section draws comes from the labels this module wrote
/// (`kv`, one blob for the set), so a restart reads them back.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_download_queues_every_title_and_publishes_them() {
    let scratch = Scratch::new("playlist");
    let server = Fake::start(
        None,
        stream_bodies(&["101", "102"], 8 * 1024),
        playlist_json("42", "Nuit", &["101", "102"]),
    );
    let core = core_for(&server, &scratch).await;
    let api = core.api().expect("a client");
    api.clear_stats();
    let offline = Offline::start(Arc::clone(&core));

    let row = offline
        .add_set("playlist", "42", "OPUS_320", "", "")
        .await
        .expect("the set is queued");
    assert_eq!(row.context, "playlist:42");
    assert_eq!(row.total, 2, "both titles of the page are wanted");
    assert_eq!(row.title, "Nuit");

    assert!(
        wait_until(Duration::from_secs(30), || {
            offline
                .state()
                .sets
                .first()
                .is_some_and(|set| set.done == 2 && set.settled())
        })
        .await,
        "both titles are published: {:?}",
        offline.state().sets
    );

    let stats = api.stats();
    let read = stats
        .iter()
        .find(|row| row.tag == TAG_OFFLINE)
        .map(|row| row.requests)
        .unwrap_or(0);
    let body_stats = stats
        .iter()
        .find(|row| row.tag == TAG_DOWNLOAD)
        .map(|row| (row.requests, row.bytes_in))
        .unwrap_or((0, 0));
    assert_eq!(read, 1, "a 2-title playlist costs ONE read");
    assert_eq!(body_stats, (2, 16 * 1024), "two bodies, 8 KiB each");

    let state = offline.state();
    let set = &state.sets[0];
    assert!(set.complete(), "nothing failed: {:?}", set.failures);
    assert_eq!(state.storage.tracks, 2);
    assert_eq!(state.storage.downloads_bytes, 16 * 1024);

    let downloads = offline.downloads();
    assert_eq!(downloads.len(), 2, "the settings list has both rows");
    assert!(
        downloads.iter().all(|row| row.title.starts_with("Titre ")),
        "the titles come from the page, not from the id: {downloads:?}"
    );
    assert_eq!(
        offline.keep_downloaded(&["101".to_owned(), "404".to_owned()]),
        vec!["101".to_owned()],
        "the only-downloaded filter keeps exactly what is here"
    );

    // The labels survive a restart: the list is readable with no network.
    let labels = load_labels(core.cache());
    assert_eq!(
        labels.get("playlist:42").map(|set| set.tracks.len()),
        Some(2)
    );
    assert_eq!(
        labels.get("playlist:42").map(|set| set.title.clone()),
        Some("Nuit".to_owned())
    );
    offline.shutdown();
}

/// **« Tout effacer »** (`Settings.svelte#wipe`): a downloaded playlist and
/// its titles all go — the set, the files, the labels — and the device reports
/// zero titles and zero bytes, with no request to the server.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn clearing_every_download_leaves_nothing_on_the_device() {
    let scratch = Scratch::new("wipe");
    let server = Fake::start(
        None,
        stream_bodies(&["101", "102"], 8 * 1024),
        playlist_json("42", "Nuit", &["101", "102"]),
    );
    let core = core_for(&server, &scratch).await;
    let api = core.api().expect("a client");
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "42", "OPUS_320", "", "")
        .await
        .expect("the set is queued");
    assert!(
        wait_until(Duration::from_secs(30), || offline.state().storage.tracks
            == 2)
        .await,
        "both titles are on the device first"
    );
    api.clear_stats();

    let removed = offline.remove_all_downloads().await.expect("cleared");
    assert_eq!(removed, 2, "it says how many titles were on the device");
    assert!(
        wait_until(Duration::from_secs(30), || {
            let state = offline.state();
            state.sets.is_empty() && state.storage.tracks == 0 && state.storage.downloads_bytes == 0
        })
        .await,
        "nothing is left: {:?}",
        offline.state().storage
    );
    assert!(offline.downloads().is_empty(), "the settings list is empty");
    assert!(
        load_labels(core.cache()).is_empty(),
        "no label survives to a restart"
    );
    assert!(
        set_blob(&core, "playlist:42").is_none(),
        "the set's own blob goes with it (MOBILERS04-02)"
    );
    assert!(
        api.stats().iter().all(|row| row.requests == 0),
        "clearing is local: {:?}",
        api.stats()
    );
    offline.shutdown();
}

/// **« Télécharger la liste » on the favourites** (lot D2b, the SPA's Favoris
/// tab): `favorites:me` resolves through `GET /api/me/favorites` — ONE read for
/// the whole list — and queues every title under the tab's own name.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_favourites_download_is_one_read_and_every_title() {
    let scratch = Scratch::new("favorites");
    let server = Fake::start(
        None,
        stream_bodies(&["201", "202", "203"], 4 * 1024),
        playlist_json("ignored", "ignored", &["201", "202", "203"]),
    );
    let core = core_for(&server, &scratch).await;
    let api = core.api().expect("a client");
    api.clear_stats();
    let offline = Offline::start(Arc::clone(&core));

    let row = offline
        .add_set("favorites", "me", "OPUS_320", "", "")
        .await
        .expect("the favourites are a known set");
    assert_eq!(row.context, "favorites:me");
    assert_eq!(row.total, 3, "every starred title is wanted");
    assert_eq!(row.title, sets::FAVORITES_TITLE);

    assert!(
        wait_until(Duration::from_secs(30), || {
            offline
                .state()
                .sets
                .first()
                .is_some_and(|set| set.done == 3 && set.settled())
        })
        .await,
        "the three titles are published: {:?}",
        offline.state().sets
    );
    let read = api
        .stats()
        .iter()
        .find(|row| row.tag == TAG_OFFLINE)
        .map(|row| row.requests)
        .unwrap_or(0);
    assert_eq!(read, 1, "the whole list costs ONE read");
    offline.shutdown();
}

/// **The acceptance's "reprise après kill".** Four titles, a slow link, and the
/// worker stopped mid-set exactly as a process death stops it: the row stays
/// `active` in SQLite, and the next start finishes the set WITHOUT asking for a
/// title it already published (counted at the server: one hit, ever).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_kill_mid_download_resumes_without_refetching_finished_titles() {
    let scratch = Scratch::new("resume");
    let ids = ["201", "202", "203", "204"];
    // 64 KiB per title at 256 kB/s: the first two land, the third is in flight
    // when the worker is stopped.
    let server = Fake::start(
        Some(256.0 * 1024.0),
        stream_bodies(&ids, 64 * 1024),
        playlist_json("7", "Long", &ids),
    );
    let core = core_for(&server, &scratch).await;
    let first = Offline::start(Arc::clone(&core));
    first
        .add_set("playlist", "7", "OPUS_320", "", "")
        .await
        .expect("queued");
    assert!(
        wait_until(Duration::from_secs(30), || {
            first.state().sets.first().is_some_and(|set| set.done >= 2)
        })
        .await,
        "two titles are published before the kill: {:?}",
        first.state().sets
    );
    first.shutdown();
    let published: Vec<String> = first.downloaded_ids();
    assert!(!published.is_empty(), "something was published");
    let hits_before: HashMap<String, usize> = ids
        .iter()
        .map(|id| ((*id).to_owned(), server.hits(id)))
        .collect();

    // A new process, the same directories: the queue is the store's.
    let second_core = Arc::new(scratch.core());
    second_core
        .api()
        .expect("the stored server")
        .set_owner(Some("7".to_owned()));
    let second = Offline::start(second_core);
    // What `offlineAttach` does at process start: bind the client and let the
    // queue left by the killed process carry on.
    second.start_session().await;
    assert!(
        wait_until(Duration::from_secs(60), || {
            second
                .state()
                .sets
                .first()
                .is_some_and(|set| set.complete())
        })
        .await,
        "the new process finishes the set: {:?}",
        second.state().sets
    );
    for id in &published {
        assert_eq!(
            server.hits(id),
            *hits_before.get(id).unwrap_or(&1),
            "a published title is never fetched again ({id})"
        );
    }
    let finished: Vec<String> = second.downloaded_ids();
    assert!(
        published.iter().all(|id| finished.contains(id)),
        "what was published survives the kill: {published:?} vs {finished:?}"
    );
    second.shutdown();
}

/// **The acceptance's "mode avion".** With the radio down, queuing a set fails
/// at once with `Offline` (no socket, no timeout), while everything already on
/// the device is still listed, still filtered in, and still answerable as a
/// LOCAL file — which is what the engine's opener asks before it reaches the
/// network.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn with_no_link_a_downloaded_set_still_lists_and_plays_locally() {
    let scratch = Scratch::new("airplane");
    let server = Fake::start(
        None,
        stream_bodies(&["301"], 4 * 1024),
        playlist_json("5", "Avion", &["301"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "5", "", "", "")
        .await
        .expect("queued");
    assert!(
        wait_until(Duration::from_secs(30), || {
            offline.state().storage.tracks == 1
        })
        .await
    );

    core.set_network(crate::core::NetworkState::None);
    let refused = offline
        .add_set("playlist", "5", "", "", "")
        .await
        .expect_err("no link, no request");
    assert_eq!(refused, CoreError::Offline);

    assert_eq!(offline.state().storage.tracks, 1, "the list still reads");
    assert_eq!(offline.downloads().len(), 1);
    let (path, quality) = offline.local("301").expect("the file is on the device");
    assert!(path.is_file(), "the engine opens this path: {path:?}");
    assert_eq!(quality, Quality::Opus320);
    assert_eq!(offline.keep_downloaded(&["301".to_owned()]).len(), 1);
    offline.shutdown();
}

/// `playlist_json`, with each row's UUID beside its stream id — what the real
/// server sends (`_db_track`: `"id"` is the row, `"deezer_id"` the stream).
fn playlist_rows_json(id: &str, title: &str, tracks: &[(&str, &str)]) -> String {
    let rows: Vec<String> = tracks
        .iter()
        .map(|(row, track)| {
            format!(
                r#"{{"id":"{row}","deezer_id":"{track}","title":"Titre {track}","duration":200,"explicit":false,"artist":{{"deezer_id":"9","name":"Artiste"}},"display_artist":"Artiste","album":{{"deezer_id":"8","title":"Album","cover":"/api/cover/8"}}}}"#
            )
        })
        .collect();
    format!(
        r#"{{"playlist":{{"id":"{id}","title":"{title}"}},"tracks":[{}]}}"#,
        rows.join(",")
    )
}

/// A list row as every builder makes it: keyed by the row's UUID.
fn list_row(row: &str, position: usize) -> crate::lists::Row {
    crate::lists::Row {
        key: row.to_owned(),
        id: row.to_owned(),
        ..crate::lists::Row::test_row(position, row)
    }
}

/// **Fix 7 of the 2026-12-03 audit**: « disponible hors-ligne » showed on no
/// list — every builder wrote `downloaded: false` and nothing patched an open
/// list when a download landed. Now a title kept on the device says so in a
/// list ALREADY OPEN when it lands (patched, its version bumped) and in a list
/// built AFTER (marked at build time), matched by the row UUID every list
/// keys it by (the store holds the stream id), and a removed title stops
/// saying so. Measured: 2 rows of 3 flip in the open list, 2 of 3 are marked
/// in the fresh one, `downloaded_version` moves (0 → ≥ 1) so Kotlin
/// re-reads, then 1 row flips back after the bin. Old code: 0 of 3, always.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_downloaded_title_says_so_in_open_and_new_lists() {
    let scratch = Scratch::new("marks");
    let server = Fake::start(
        None,
        stream_bodies(&["401", "402"], 4 * 1024),
        playlist_rows_json("6", "Marques", &[("row-401", "401"), ("row-402", "402")]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    // On screen before the download: two of its titles and one stranger.
    let rows = || {
        vec![
            list_row("row-401", 0),
            list_row("row-402", 1),
            list_row("row-999", 2),
        ]
    };
    let open = core.lists().open(rows());
    let before = open.version();
    assert_eq!(offline.state().downloaded_version, 0, "nothing kept yet");
    assert!(open.window(0, 3).iter().all(|row| !row.downloaded));

    offline
        .add_set("playlist", "6", "", "", "")
        .await
        .expect("queued");
    let flags = |list: &crate::lists::List| -> Vec<bool> {
        list.window(0, 3).iter().map(|row| row.downloaded).collect()
    };
    assert!(
        wait_until(Duration::from_secs(30), || flags(&open)
            == [true, true, false])
        .await,
        "the open list follows the landed downloads: {:?}",
        flags(&open)
    );
    assert!(
        open.version() > before,
        "its version moved, so the UI re-windows"
    );
    assert!(
        offline.state().downloaded_version >= 1,
        "the listener is told the kept set moved"
    );

    let fresh = core.lists().open(rows());
    assert_eq!(flags(&fresh), [true, true, false], "marked at build time");

    let version = offline.state().downloaded_version;
    offline.remove_download("401").await.expect("binned");
    assert!(
        wait_until(Duration::from_secs(30), || flags(&open)
            == [false, true, false])
        .await,
        "a removed title stops saying so: {:?}",
        flags(&open)
    );
    assert_eq!(flags(&fresh), [false, true, false]);
    assert!(offline.state().downloaded_version > version);

    // The aliases survive a restart: a store read back marks by UUID too.
    let aliases = load_aliases(core.cache(), ["playlist:6".to_owned()].iter());
    assert_eq!(aliases.get("playlist:6").map(Vec::len), Some(2));
    offline.shutdown();
}

/// **Rule 1, the acceptance's own sentence**: while a track streams, a queued
/// set reads at most a quarter of what that stream reads.
///
/// Both figures are COUNTED BYTES over the same window: the reader's own chunks
/// (the untagged client, as the player is) and the server's `delivered` for the
/// set's titles. The 64 KiB allowance is `nz-api`'s own burst — the bucket's
/// capacity, documented rather than hidden: the cap bites after it.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_long_download_yields_to_the_streaming_track() {
    let scratch = Scratch::new("yield");
    let ids: Vec<String> = (0..40).map(|n| format!("40{n:02}")).collect();
    let id_refs: Vec<&str> = ids.iter().map(String::as_str).collect();
    let mut bodies = stream_bodies(&id_refs, 64 * 1024);
    // The stream the person is reading: one body the reader loops over.
    bodies.insert("999".to_owned(), 64 * 1024);
    let server = Fake::start(
        Some(800.0 * 1024.0),
        bodies,
        playlist_json("9", "Débit", &id_refs),
    );
    let core = core_for(&server, &scratch).await;
    let api = core.api().expect("a client");
    let offline = Offline::start(Arc::clone(&core));

    // The reader: the untagged client, the User lane, whole bodies read the way
    // the player reads its stream. Its bytes are counted as they arrive.
    let stop = Arc::new(AtomicBool::new(false));
    let read = Arc::new(AtomicU64::new(0));
    let reader = {
        let api = Arc::clone(&api);
        let stop = Arc::clone(&stop);
        let read = Arc::clone(&read);
        tokio::spawn(async move {
            while !stop.load(Ordering::Acquire) {
                match api.bytes(Lane::User, "/stream/999").await {
                    Ok(body) => {
                        read.fetch_add(body.len() as u64, Ordering::AcqRel);
                    }
                    Err(_) => break,
                }
            }
        })
    };

    offline
        .add_set("playlist", "9", "OPUS_320", "", "")
        .await
        .expect("queued");
    // An EVENT: the meter has bound a cap, so a download is really paced.
    assert!(
        wait_until(Duration::from_secs(20), || offline.bulk_cap().is_some()).await,
        "the link meter bound a cap (rate {} B/s)",
        offline.stream_rate()
    );
    let cap = offline.bulk_cap().expect("a cap");
    assert!(cap > 0);

    let read_before = read.load(Ordering::Acquire);
    let delivered_before: u64 = ids.iter().map(|id| server.delivered(id)).sum();
    // One window of the download's own work, ended on an EVENT: the queue
    // moving ten titles forward (or finishing).
    let target = offline
        .state()
        .storage
        .tracks
        .saturating_add(10)
        .min(ids.len() as u32);
    let _ = wait_until(Duration::from_secs(30), || {
        offline.state().storage.tracks >= target
    })
    .await;
    let read_during = read.load(Ordering::Acquire) - read_before;
    let delivered_during: u64 =
        ids.iter().map(|id| server.delivered(id)).sum::<u64>() - delivered_before;

    assert!(read_during > 0, "the stream really read");
    assert!(
        delivered_during <= read_during / 4 + 64 * 1024,
        "the download read {delivered_during} B against the stream's {read_during} B \
         (a quarter plus nz-api's 64 KiB burst), cap {cap} B/s at {} B/s measured",
        offline.stream_rate()
    );
    stop.store(true, Ordering::Release);
    let _ = reader.await;
    offline.shutdown();
}

/// The person `/api/me` answered, as the bench's session (`user.id = 7`, the
/// owner `core_for` sets): kept on the device by `set_me`, with a cookie.
fn sign_in(core: &Core, server: &Fake) {
    core.jar().seed(&server.base, "session=bench");
    let me: crate::core::Me =
        serde_json::from_str(r#"{"user":{"id":"7","name":"bench"}}"#).expect("a person");
    core.set_me(Some(me));
}

/// **Defect 1 of the 2026-12-04 audit — a cold start with no link.** The person
/// was only in memory (`/api/me` or a login set it), `restore()` answers `None`
/// offline, and the worker was configured only through `Core::api()`, whose
/// gate answers `Offline`: after a kill, in airplane mode, NOTHING downloaded
/// was listed, counted or playable (`player/source.rs::downloaded` stops at
/// `core.me()?`, the worker said « Aucune session ouverte »).
///
/// Now a new core over the same directories knows the person it was signed in
/// as (kept with the origin, read back only while the cookie is there), the
/// service is pointed at the client without the gate, and the worker describes
/// the disk before any network. Measured: `me()` = 7 offline, `storage.tracks`
/// = 1, `local("301")` is the file, the opener's own lookup
/// (`downloads().local(me, id)`, what `downloaded()` runs) answers it, the
/// Downloads page's quality/size (`facts`) = `OPUS_320` / 4 096 B, and **0**
/// requests. Old code: `me()` = None, tracks 0, facts empty.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_cold_start_offline_lists_and_plays_what_is_downloaded() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    let scratch = Scratch::new("cold-offline");
    let server = Fake::start(
        None,
        stream_bodies(&["301"], 4 * 1024),
        playlist_json("5", "Avion", &["301"]),
    );
    {
        let core = core_for(&server, &scratch).await;
        sign_in(&core, &server);
        let offline = Offline::start(Arc::clone(&core));
        offline
            .add_set("playlist", "5", "", "", "")
            .await
            .expect("queued");
        assert!(
            wait_until(Duration::from_secs(30), || offline.state().storage.tracks
                == 1)
            .await
        );
        offline.shutdown();
    }
    let hits = server.hits("301");

    // The process is killed; the phone is in airplane mode at the next launch,
    // and nobody calls `restore()` (it would answer `None` offline anyway).
    let core = Arc::new(scratch.core());
    core.set_network(crate::core::NetworkState::None);
    let me = core.me().expect("the person is known offline");
    assert_eq!(me.user.id.as_str(), "7");
    let offline = Offline::start(Arc::clone(&core));
    assert!(
        wait_until(Duration::from_secs(10), || offline.state().storage.tracks
            == 1)
        .await,
        "the downloaded title is counted offline: {:?}",
        offline.state()
    );
    let path = core
        .cache()
        .downloads()
        .local(me.user.id.as_str(), &nz_api::TrackId::new("301"))
        .expect("the store")
        .map(|(path, _)| path);
    assert!(
        path.is_some_and(|path| path.is_file()),
        "the opener finds it"
    );
    assert!(offline.local("301").is_some(), "and the worker's seam too");
    assert!(offline.is_downloaded("301"));
    assert_eq!(offline.downloads().len(), 1);
    let facts = offline.facts(&["301".to_owned()]);
    println!("hors ligne : {facts:?}");
    assert_eq!(facts[0].1, "OPUS_320", "the quality, from the disk");
    assert_eq!(facts[0].2, 4096, "the size, from the disk");
    assert_eq!(server.hits("301"), hits, "not one request");
    offline.shutdown();

    // A logout forgets the person on the device: the next launch knows nobody.
    core.logout().await.expect("logout");
    let again = scratch.core();
    assert!(again.me().is_none(), "a logged-out device keeps nobody");
}

/// The labels are one index for the device. Old code: the second person's
/// Réglages said the first one's list was « en cours », for ever.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn another_accounts_download_is_not_listed_as_running() {
    let scratch = Scratch::new("two-accounts");
    let server = Fake::start(
        None,
        stream_bodies(&["301"], 4 * 1024),
        playlist_json("5", "Avion", &["301"]),
    );
    let core = core_for(&server, &scratch).await;
    sign_in(&core, &server);
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "5", "", "", "")
        .await
        .expect("queued");
    let listed = |done| offline.state().sets.iter().any(|set| set.done == done);
    assert!(wait_until(Duration::from_secs(30), || listed(1)).await);

    let mut other = core.me().expect("signed in");
    other.user.id = nz_model::UserId::new("8");
    core.set_me(Some(other));
    offline.configure();
    offline.wake();
    assert!(
        wait_until(Duration::from_secs(10), || offline.state().sets.is_empty()).await,
        "the other's: {:?}",
        offline.state().sets
    );
    offline.shutdown();
}

/// **Defects 5 and 6.** A set whose last title FAILED is settled, not running
/// (`done < tracks` said « running » for ever: the button's « Réessayer » was
/// unreachable, the keep-alive job waited 6 h, the LAN host said
/// « downloading »); and its « Réessayer » asks again for the failure ONLY —
/// it used to mark every member pending, so the published title was fetched a
/// second time.
///
/// Measured: `running = false`, `failed = 1` with « Titre 502 — … 404 … »;
/// after the retry, `502` is asked **once more** and `501` **0 more** (old
/// code: `running = true` for ever, and `501` asked a second time).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_failed_title_settles_its_set_and_a_retry_asks_only_for_it() {
    let scratch = Scratch::new("retry-failed");
    let server = Fake::start(
        None,
        stream_bodies(&["501"], 4 * 1024),
        playlist_json("9", "Moitié", &["501", "502"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "9", "", "", "")
        .await
        .expect("queued");
    let settled = |offline: &Offline| {
        offline
            .progress("playlist", "9")
            .is_some_and(|set| set.done == 1 && set.failed == 1 && !set.running)
    };
    assert!(
        wait_until(Duration::from_secs(30), || settled(&offline)).await,
        "a failed title settles the set: {:?}",
        offline.progress("playlist", "9")
    );
    let set = offline.progress("playlist", "9").expect("the set");
    println!("réglé : {set:?}");
    assert!(set.settled());
    assert!(set.failures[0].contains("Titre 502"), "{:?}", set.failures);
    let (asked_ok, asked_failed) = (server.hits("501"), server.hits("502"));

    offline
        .retry("playlist:9")
        .await
        .expect("a failure to retry");
    assert!(
        wait_until(Duration::from_secs(30), || server.hits("502")
            > asked_failed
            && settled(&offline))
        .await,
        "the failure was asked again: {:?}",
        offline.progress("playlist", "9")
    );
    assert_eq!(
        server.hits("501"),
        asked_ok,
        "the published title is not fetched again"
    );
    assert_eq!(server.hits("502"), asked_failed + 1);
    let error = offline
        .retry("track:501")
        .await
        .expect_err("nothing failed there");
    assert!(matches!(error, CoreError::Invalid { .. }), "{error:?}");
    offline.shutdown();
}

/// **Defect 7 — a row's UUID reaches the title stored under its stream id.**
/// « Retirer le téléchargement » passed the row UUID: nothing was removed while
/// the toast said it was, `is_downloaded(uuid)` said no, and « Télécharger » on
/// one title of a downloaded album keyed a second copy by the UUID.
///
/// Measured: `is_downloaded("row-601")` = true, a single-title download of
/// `row-601` costs **0** requests (stored under `601`, already published), the
/// bin by UUID removes the file, and a title the device never held answers
/// `Invalid` (old code: false, 1 request + a second file, the file stayed and
/// the bin answered `Ok`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_row_uuid_reaches_the_title_stored_by_its_stream_id() {
    let scratch = Scratch::new("aliases");
    let server = Fake::start(
        None,
        stream_bodies(&["601", "602"], 4 * 1024),
        playlist_rows_json("6", "Alias", &[("row-601", "601"), ("row-602", "602")]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "6", "", "", "")
        .await
        .expect("queued");
    assert!(
        wait_until(Duration::from_secs(30), || offline.state().storage.tracks
            == 2)
        .await
    );
    assert!(
        offline.is_downloaded("row-601"),
        "the UUID says « téléchargé »"
    );
    // MOBILERS04-03: the « titres téléchargés seulement » filter agrees with
    // `is_downloaded` — a queue keyed by UUID keeps its titles.
    assert_eq!(
        offline.keep_downloaded(&["row-601".to_owned(), "row-999".to_owned(), "602".to_owned()]),
        vec!["row-601".to_owned(), "602".to_owned()]
    );

    let asked = server.hits("601");
    let single = offline
        .add_set("track", "row-601", "", "Titre 601", "Artiste")
        .await
        .expect("queued");
    assert_eq!(single.context, "track:601", "keyed like the album's copy");
    assert!(
        wait_until(Duration::from_secs(10), || offline
            .progress("track", "601")
            .is_some_and(|set| set.complete()))
        .await
    );
    assert_eq!(server.hits("601"), asked, "no second download");
    assert_eq!(offline.state().storage.tracks, 2, "no second copy");

    let (path, _) = offline.local("601").expect("the file");
    offline
        .remove_set("track", "row-601")
        .await
        .expect("its own set");
    offline
        .remove_download("row-601")
        .await
        .expect("binned by its UUID");
    assert!(
        wait_until(Duration::from_secs(10), || !path.exists()
            && !offline.is_downloaded("row-601"))
        .await,
        "the file went"
    );
    let error = offline
        .remove_download("row-999")
        .await
        .expect_err("nothing to remove");
    assert!(matches!(error, CoreError::Invalid { .. }), "{error:?}");
    offline.shutdown();
}

/// The other way round: the title first, then its playlist. It was fetched and
/// stored a second time, under its stream id.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_goes_on_with_the_title_taken_alone_before_it() {
    let scratch = Scratch::new("alone-first");
    let server = Fake::start(
        None,
        stream_bodies(&["row-601", "601", "602"], 4 * 1024),
        playlist_rows_json("6", "Alias", &[("row-601", "601"), ("row-602", "602")]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("track", "row-601", "", "Titre 601", "Artiste")
        .await
        .expect("queued");
    // Whether it has landed yet or not: the playlist follows at once.
    offline
        .add_set("playlist", "6", "", "", "")
        .await
        .expect("queued");
    assert!(
        wait_until(Duration::from_secs(30), || offline
            .progress("playlist", "6")
            .is_some_and(|set| set.complete()))
        .await
    );
    assert_eq!((server.hits("row-601"), server.hits("601")), (1, 0));
    assert_eq!(offline.state().storage.tracks, 2, "no second copy");
    for key in ["row-601", "601", "row-602", "602"] {
        assert!(offline.is_downloaded(key), "{key} says « téléchargé »");
    }

    // The one taken alone goes, the playlist keeps its file.
    offline
        .remove_set("track", "row-601")
        .await
        .expect("its own set");
    assert!(
        wait_until(Duration::from_secs(10), || offline
            .progress("track", "row-601")
            .is_none())
        .await
    );
    assert!(offline.is_downloaded("601"), "the playlist still holds it");
    offline.shutdown();
}

/// A title asked from its own menu keeps what its row drew: « Téléchargés » showed
/// it with no sleeve and 0:00, and its picture was never kept for a dead link.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_single_title_keeps_its_sleeve_and_its_length() {
    let scratch = Scratch::new("single");
    let server = Fake::start(
        None,
        stream_bodies(&["row-701", "8"], 4 * 1024),
        playlist_json("42", "Nuit", &["701"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    let _list = core.lists().open(vec![crate::lists::Row {
        key: "deezer:row-701".to_owned(),
        id: "row-701".to_owned(),
        cover: Some("/api/cover/8".to_owned()),
        duration_s: 200,
        gain: Some(-6.0),
        ..crate::lists::Row::test_row(701, "Titre 701")
    }]);
    offline
        .add_set("track", "row-701", "", "Titre 701", "Artiste")
        .await
        .expect("queued");
    let sleeve = format!("{}/api/cover/8", server.base);
    assert!(
        wait_until(Duration::from_secs(30), || {
            offline.is_downloaded("row-701") && core.cache().covers().file(&sleeve).is_some()
        })
        .await,
        "the title and its sleeve"
    );
    let row = offline.downloads().remove(0);
    assert_eq!(
        (row.cover.as_deref(), row.duration_s, row.artist.as_str()),
        (Some("/api/cover/8"), 200, "Artiste")
    );
    assert_eq!(core.kept_gain("row-701"), Some(-6.0));
    assert_eq!(server.hits("gains"), 0, "the row said it");
    offline.shutdown();
}

/// **Defect 3 — a running title says how far it is.** The worker's own
/// `Running` (title, bytes) used to stop at `nz-offline`, so a single title's
/// button read « 0 / 1 » until it landed. Measured on a 64 KiB/s link, a
/// 256 KiB title: `running.bytes` > 0 while it downloads, named, and wanted by
/// `track:701`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_running_title_reports_its_bytes() {
    let scratch = Scratch::new("running");
    let server = Fake::start(
        Some(64.0 * 1024.0),
        stream_bodies(&["701"], 256 * 1024),
        playlist_json("1", "x", &[]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("track", "701", "", "Lent", "Artiste")
        .await
        .expect("queued");
    assert!(
        wait_until(Duration::from_secs(20), || offline
            .state()
            .running
            .is_some_and(|running| running.bytes > 0))
        .await,
        "the bytes show while it downloads: {:?}",
        offline.state().running
    );
    let running = offline.state().running.expect("running");
    println!("en cours : {running:?}");
    assert_eq!(running.key, "701");
    assert_eq!(running.title, "Lent");
    assert!(running.contexts.contains(&"track:701".to_owned()));
    offline.shutdown();
}

/// Réglages writes these three through `Core::set_local_setting`; the worker
/// kept its start-up copy, so the Downloads page showed the old value and the
/// worker's next save wrote it back (downloads audit, 2026-12-04). It follows
/// now, and what it saves is the person's choice.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_setting_written_in_reglages_reaches_the_worker() {
    let scratch = Scratch::new("follow-setting");
    let server = Fake::start(None, HashMap::new(), playlist_json("5", "Avion", &[]));
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    assert!(offline.settings().offline_only, "on by default");

    offline.follow("offline.onlyDownloaded", &serde_json::Value::Bool(false));
    offline.follow("offline.quality", &serde_json::Value::from("OPUS_128"));
    offline.follow(
        "cache.limit",
        &serde_json::Value::from(256_i64 * 1024 * 1024),
    );
    offline.follow("ui.theme", &serde_json::Value::from("papier"));
    let settings = offline.settings();
    println!("worker settings after Réglages: {settings:?}");
    assert!(!settings.offline_only);
    assert_eq!(settings.quality, "OPUS_128");
    assert_eq!(settings.play_cache_cap, 256 * 1024 * 1024);

    // Its own save keeps the person's choice instead of writing the old one back.
    assert!(
        wait_until(Duration::from_secs(5), || core
            .cache()
            .kv()
            .get::<bool>("offline.onlyDownloaded")
            == Some(false))
        .await
    );
    offline.shutdown();
}

/// MOBILERS04-04: a request that rings while the loop is busy (between two
/// waits) is KEPT, so the next wait ends on it rather than on its poll timeout.
/// The event is the answer of `wait`, never a clock: with the old bare
/// `Condvar`, the same sequence answered "timed out" (see the fixed report).
#[test]
fn a_ring_before_the_wait_is_not_lost() {
    let bell = super::Doorbell::default();
    bell.ring();
    assert!(
        bell.wait(Duration::from_secs(60)),
        "the ring that came first ends the wait"
    );
    // Consumed: the next wait is a plain poll.
    assert!(!bell.wait(Duration::from_millis(1)));
    // And a ring from another thread wakes a sleeping loop.
    let bell = std::sync::Arc::new(super::Doorbell::default());
    let ringer = {
        let bell = std::sync::Arc::clone(&bell);
        std::thread::spawn(move || bell.ring())
    };
    assert!(bell.wait(Duration::from_secs(60)));
    ringer.join().expect("the ringer");
}

/// The set's labels as they sit in `kv` (`offline.set.<context>`).
fn set_blob(core: &Core, context: &str) -> Option<QueuedSet> {
    core.cache()
        .kv()
        .get::<QueuedSet>(&format!("{KEY_SET_PREFIX}{context}"))
}

/// MOBILERS04-02: taking a set back (or binning its last title) deletes its
/// `offline.set.<context>` blob. Only the index forgot it, so every removed
/// set's labels stayed in SQLite for ever.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_removed_set_leaves_no_blob_behind() {
    let scratch = Scratch::new("blob");
    let server = Fake::start(
        None,
        stream_bodies(&["101", "102"], 4 * 1024),
        playlist_json("42", "Nuit", &["101", "102"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "42", "OPUS_320", "", "")
        .await
        .expect("queued");
    assert!(set_blob(&core, "playlist:42").is_some(), "labelled at once");
    assert!(
        wait_until(Duration::from_secs(30), || offline.state().storage.tracks
            == 2)
        .await,
        "both titles land"
    );

    // Binning the titles one by one: the blob shrinks, then goes.
    offline.remove_download("101").await.expect("binned");
    assert_eq!(
        set_blob(&core, "playlist:42").map(|set| set.tracks.len()),
        Some(1)
    );
    offline.remove_download("102").await.expect("binned");
    assert!(
        set_blob(&core, "playlist:42").is_none(),
        "a set with no title left has no blob"
    );

    // Queued again, then taken back as a set.
    offline
        .add_set("playlist", "42", "OPUS_320", "", "")
        .await
        .expect("queued again");
    assert!(set_blob(&core, "playlist:42").is_some());
    offline
        .remove_set("playlist", "42")
        .await
        .expect("taken back");
    assert!(
        set_blob(&core, "playlist:42").is_none(),
        "remove_set deletes it"
    );
    assert!(load_labels(core.cache()).is_empty());
    offline.shutdown();
}

/// MOBILERS04-O2: the one-pass label index answers, title for title, what the
/// per-title scan answered — including a title two sets both label (the first
/// set in the map's own order wins in both) — over 40 sets × 200 titles.
#[test]
fn the_label_index_agrees_with_the_scan() {
    let mut labels: HashMap<String, QueuedSet> = HashMap::new();
    for set in 0..40 {
        let tracks = (0..200)
            .map(|n| TrackLabel {
                // Half the ids are shared with the next set.
                id: format!("{}", set * 100 + n),
                title: format!("set {set} title {n}"),
                ..TrackLabel::default()
            })
            .collect();
        labels.insert(
            format!("playlist:{set}"),
            QueuedSet {
                title: format!("set {set}"),
                tracks,
                ..Default::default()
            },
        );
    }
    let index = label_index(&labels);
    let mut compared = 0;
    for id in (0..4_200).map(|n| n.to_string()) {
        assert_eq!(
            index.get(id.as_str()).copied(),
            find_label(&labels, &id),
            "{id}"
        );
        compared += 1;
    }
    assert_eq!(compared, 4_200);
    assert_eq!(index.len(), 4_100, "every labelled id once");
}

/// A listener that throws, as a Kotlin callback reaches Rust: a panic.
struct Throws;

impl ProgressSink for Throws {
    fn progress(&self, _state: &OfflineState) {
        panic!("l'écouteur Kotlin a levé une exception");
    }

    fn failure(&self, _key: &str, _cause: &str) {
        panic!("l'écouteur Kotlin a levé une exception");
    }
}

/// Counts what it is told.
#[derive(Default)]
struct Counts(std::sync::atomic::AtomicUsize);

impl ProgressSink for Counts {
    fn progress(&self, _state: &OfflineState) {
        self.0.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    }

    fn failure(&self, _key: &str, _cause: &str) {}
}

/// **A listener that fails never stops the downloads' progress.** A Kotlin
/// callback that throws is a panic on the `nz-offline` thread; it used to end
/// that thread, and from then on no screen, notification or « téléchargé » row
/// moved again for the whole process.
///
/// Measured: the throwing listener is told first, every time, and the counting
/// one still hears the download through to its end (≥ 2 values after the
/// subscribe's own). Before the fix: the first publication killed the thread,
/// and the counter stayed at the subscribe's single value.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_failing_listener_never_stops_the_progress() {
    let scratch = Scratch::new("throwing-listener");
    let server = Fake::start(
        None,
        stream_bodies(&["301", "302"], 8 * 1024),
        playlist_json("7", "Écoute", &["301", "302"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline.subscribe(Arc::new(Throws));
    let counts = Arc::new(Counts::default());
    offline.subscribe(Arc::clone(&counts) as Arc<dyn ProgressSink>);
    let told_at_subscribe = counts.0.load(std::sync::atomic::Ordering::Relaxed);
    assert_eq!(told_at_subscribe, 1, "the subscribe paints at once");

    offline
        .add_set("playlist", "7", "OPUS_320", "", "")
        .await
        .expect("the set is queued");
    assert!(
        wait_until(Duration::from_secs(30), || {
            offline
                .state()
                .sets
                .first()
                .is_some_and(|set| set.done == 2 && set.settled())
        })
        .await,
        "the set downloads: {:?}",
        offline.state().sets
    );
    assert!(
        wait_until(Duration::from_secs(10), || {
            counts.0.load(std::sync::atomic::Ordering::Relaxed) >= told_at_subscribe + 2
        })
        .await,
        "the progress kept reaching the other listener: {} value(s)",
        counts.0.load(std::sync::atomic::Ordering::Relaxed)
    );
    offline.shutdown();
}

/// [A35, A36, A37] A download keeps its sleeve and its loudness: ONE request per
/// picture and one for the set, none at the next launch; neither the covers'
/// LRU nor a system that empties the cache directory takes the sleeve. Taken
/// back, the sleeve is the LRU's again.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_download_keeps_its_sleeve_and_its_loudness() {
    let scratch = Scratch::new("keep");
    let server = Fake::start(
        None,
        stream_bodies(&["101", "102", "8"], 4 * 1024),
        playlist_json("42", "Nuit", &["101", "102"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "42", "", "", "")
        .await
        .expect("queued");
    let sleeve = format!("{}/api/cover/8", server.base);
    let kept = |core: &Core| core.cache().covers().file(&sleeve);
    assert!(
        wait_until(Duration::from_secs(30), || {
            offline
                .progress("playlist", "42")
                .is_some_and(|set| set.complete())
                && kept(&core).is_some()
                && core.kept_gain("101").is_some()
        })
        .await,
        "set {:?}, sleeve {:?}, gain {:?}",
        offline.progress("playlist", "42"),
        kept(&core),
        core.kept_gain("101")
    );
    assert_eq!(core.kept_gain("101"), Some(-7.5));
    assert_eq!(core.kept_gain("102"), None, "a null invents nothing");
    core.cache().covers().evict_to(0).expect("a full LRU");
    std::fs::remove_dir_all(core.cache().covers_dir()).expect("the system's clean-up");
    std::fs::create_dir_all(core.cache().covers_dir()).expect("the directory");
    assert!(kept(&core).is_some(), "the download's sleeve stays");

    // The next launch reads them off the disk.
    offline.shutdown();
    core.set_kept_gains(HashMap::new());
    let offline = Offline::start(Arc::clone(&core));
    assert_eq!(core.kept_gain("101"), Some(-7.5), "from the first frame");
    offline.start_session().await;
    offline.inner.keep_bell.ring();
    assert!(
        wait_until(Duration::from_secs(30), || offline.is_downloaded("101")).await,
        "the store is read"
    );
    offline.remove_set("playlist", "42").await.expect("back");
    assert!(
        wait_until(Duration::from_secs(30), || {
            let _ = core.cache().covers().evict_to(0);
            kept(&core).is_none()
        })
        .await,
        "a sleeve no download uses goes back to the LRU"
    );
    assert_eq!(server.hits("8"), 1, "one request per picture, ever");
    assert_eq!(server.hits("gains"), 1, "one per hundred titles, ever");
    offline.shutdown();
    assert!(
        keep::load_gains(core.cache(), ["playlist:42".to_owned()].iter()).is_empty(),
        "nothing of the set is left"
    );
}

/// Rule 7: the downloads of an older build (their files, their labels, no
/// sleeve and no loudness of their own) are all still there, and get both.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_downloads_of_an_older_build_stay_and_get_their_sleeves() {
    let scratch = Scratch::new("keep-upgrade");
    let server = Fake::start(
        None,
        stream_bodies(&["101", "102", "8"], 4 * 1024),
        playlist_json("42", "Nuit", &["101", "102"]),
    );
    let core = core_for(&server, &scratch).await;
    let offline = Offline::start(Arc::clone(&core));
    offline
        .add_set("playlist", "42", "", "", "")
        .await
        .expect("queued");
    let sleeve = format!("{}/api/cover/8", server.base);
    let settled =
        || core.cache().covers().file(&sleeve).is_some() && core.kept_gain("101").is_some();
    assert!(wait_until(Duration::from_secs(30), settled).await);
    offline.shutdown();
    // What the older build left: neither key nor pinned picture.
    core.cache()
        .kv()
        .delete("offline.gain.playlist:42")
        .expect("no loudness");
    core.cache().covers().clear().expect("no sleeve");
    core.set_kept_gains(HashMap::new());

    let offline = Offline::start(Arc::clone(&core));
    offline.start_session().await;
    assert!(
        wait_until(Duration::from_secs(30), || offline.is_downloaded("101")
            && offline.is_downloaded("102"))
        .await,
        "both titles are still on the device"
    );
    let (path, _) = offline.local("101").expect("its file");
    assert_eq!(std::fs::metadata(path).expect("the file").len(), 4 * 1024);
    // Without waiting START_DELAY.
    offline.inner.keep_bell.ring();
    assert!(wait_until(Duration::from_secs(30), settled).await);
    assert_eq!(server.hits("101"), 1, "no title is fetched again");
    offline.shutdown();
}
