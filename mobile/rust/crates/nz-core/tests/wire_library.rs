//! **The Library and the downloads: the phone sends what the web sends.**
//! Each test runs the core calls the Kotlin model makes for one action
//! (`mobile/android/feature/library/.../LibraryModel.kt`,
//! `feature/offline/.../DownloadsModel.kt`, cited by function), against the
//! real server, and asserts the server's own log equals the web app's
//! recording of the same action (`webapp/test/wire/contracts/library/*.json`,
//! made by `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/library.mjs`). Inventory:
//! `docs/parity/02-library-offline.md` (the row numbers below).
//!
//! Every leaf test starts where the recorder starts: signed in, the starred ids
//! read once (`NzLikes.refresh`, the SPA's boot `loadFavorites`), the Home's
//! artists shelf read (`Home.svelte:188`, the page the SPA boots on), the list
//! of playlists read and its offline warm over, and the Library open on its
//! Playlists leaf with its folder probe answered (`LibraryModel.load` →
//! `probeFolders`, once per model). Then ONE leaf is tapped
//! (`LibraryModel.selectLeaf`).

mod common;

use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

use common::Bench;
use nz_core::core::Core;

/// `PlaylistModel.RECOMMENDATIONS`, the SPA's `limit=12`.
const RECOMMENDATIONS: u32 = 12;

/// The recorder's state before a Library action: the Library on its Playlists
/// leaf.
async fn on_the_library(bench: &Bench) -> (Core, PathBuf) {
    let (core, dir) = bench.device("bench", "phone").await;
    // `NzLikes.refresh` (NzLikes.kt): the starred ids, once a session exists.
    core.favorite_ids().await.expect("the starred ids");
    // The Home's « Artistes » shelf (`/me/artists`), the screen both apps open
    // first: it is why the Artistes leaf revalidates (`If-None-Match`).
    core.artists().await.expect("the Home's artists");
    bench.warm_at_once(&core);
    let from = bench.wire_mark();
    let tree = core
        .library_playlists()
        .await
        .expect("the list of playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    // `LibraryModel.probeFolders`: once, when the Library first opens.
    let _ = core.folders_supported().await;
    (core, dir)
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// [A1, A2] « Titres »: `LibraryModel.loadFavorites` → `screenFlow(cached,
/// fresh)`: the copy (0 requests), then ONE `GET /me/favorites`. Nothing else
/// on the tap: the SPA no longer reads the favourites, the playlists and the
/// quota on every mount (Library.svelte, lot 4).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_titles_leaf_reads_what_the_web_reads() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_favorites();
    let rows = core.favorites().await.expect("the favourites");
    assert_eq!(rows.len(), 4, "the seed's four favourites");
    bench.assert_wire(mark, "library/open-favorites");
    done(core, dir);
}

/// [A6] « Artistes »: `LibraryModel.loadArtists` — ONE `GET /me/artists`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_artists_leaf_reads_what_the_web_reads() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_artists();
    core.artists().await.expect("the artists");
    bench.assert_wire(mark, "library/open-artists");
    done(core, dir);
}

/// [A7] « Albums »: `LibraryModel.loadAlbums` — ONE `GET /me/albums`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_albums_leaf_reads_what_the_web_reads() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_albums();
    core.albums().await.expect("the albums");
    bench.assert_wire(mark, "library/open-albums");
    done(core, dir);
}

/// [A15, A16] « Mes fichiers »: `LibraryModel.loadLocal` — the list, THEN the
/// quota bar's `GET /upload/usage`, in the same job.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_files_leaf_reads_what_the_web_reads() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_local();
    core.local().await.expect("my files");
    let _ = core.cached_upload_usage();
    core.upload_usage().await.expect("the quota");
    bench.assert_wire(mark, "library/open-local");
    done(core, dir);
}

/// [A13] « Téléchargés »: `LibraryModel.refreshDownloaded` reads the device's
/// own store — 0 requests, as the SPA's IndexedDB read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_downloads_leaf_reads_nothing_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let core = Arc::new(core);
    let offline = nz_core::offline::Offline::start(Arc::clone(&core));
    offline.start_session().await;
    let mark = bench.wire_mark();
    assert!(offline.downloads().is_empty(), "nothing downloaded yet");
    bench.assert_wire(mark, "library/open-downloaded");
    offline.shutdown();
    drop(offline);
    let core = Arc::try_unwrap(core).unwrap_or_else(|_| panic!("the only owner"));
    done(core, dir);
}

/// `HistoryModel.PAGE`, the SPA's `PAGE = 50`.
const HISTORY_PAGE: u32 = 50;

/// [A9] « Historique »: `HistoryModel.load` → `screenFlow(cached(filter),
/// page(…))` — the copy, then ONE `GET /history?limit=50`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_history_leaf_reads_what_the_web_reads() {
    let bench = Bench::start(&["--history-events", "120"]);
    let (core, dir) = on_the_library(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_history("");
    let page = core
        .history(None, None, None, HISTORY_PAGE)
        .await
        .expect("the first page");
    assert_eq!(page.events.len(), HISTORY_PAGE as usize, "a full page");
    bench.assert_wire(mark, "library/open-history");
    done(core, dir);
}

/// [A10] « Charger plus »: `HistoryModel.loadMore` — the cursor's two halves,
/// `limit`, `summary=0`, in the SPA's order (`api.js#history`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_history_next_page_asks_what_the_web_asks() {
    let bench = Bench::start(&["--history-events", "120"]);
    let (core, dir) = on_the_library(&bench).await;
    let first = core
        .history(None, None, None, HISTORY_PAGE)
        .await
        .expect("the first page");
    let next = first.next.expect("a second page exists");
    let mark = bench.wire_mark();
    let more = core
        .history(None, Some(&next.before), Some(next.before_id), HISTORY_PAGE)
        .await
        .expect("the next page");
    assert_eq!(more.events.len(), HISTORY_PAGE as usize);
    bench.assert_wire(mark, "library/history-more");
    done(core, dir);
}

/// [A11] The « Écoutes » filter: `HistoryModel.setFilter("listen")` → the
/// copy for that filter, then page one with `outcome=listen`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_history_filter_asks_what_the_web_asks() {
    let bench = Bench::start(&["--history-events", "120"]);
    let (core, dir) = on_the_library(&bench).await;
    core.history(None, None, None, HISTORY_PAGE)
        .await
        .expect("the first page");
    let mark = bench.wire_mark();
    let _ = core.cached_history("listen");
    core.history(Some("listen"), None, None, HISTORY_PAGE)
        .await
        .expect("the listens");
    bench.assert_wire(mark, "library/history-filter");
    done(core, dir);
}

/// [A24, A30] A playlist page's « Télécharger » (`DownloadButton` →
/// `DownloadsModel.add` → `FfiOfflinePort.addSet` → `addShownSet`): the titles
/// of the page on screen, with no read of the page again (the SPA hands its
/// `data.tracks` to `downloadTracks`), then one title at a time, each
/// `GET /stream/<id>?q=OPUS_320` with `X-NS-Background` and `X-NS-Download`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_download_sends_what_the_web_sends() {
    let bench = Bench::start(&["--audio-all"]);
    let (core, dir) = bench.device("bench", "phone").await;
    core.favorite_ids().await.expect("the starred ids");
    bench.warm_at_once(&core);
    let from = bench.wire_mark();
    let tree = core.library_playlists().await.expect("the playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    let id = bench.small_playlist();
    // `PlaylistModel.load`: the page, then its suggestions.
    let _ = core.cached_playlist(&id);
    let page = core.playlist(&id).await.expect("the playlist page");
    core.playlist_recommendations(&id, RECOMMENDATIONS)
        .await
        .expect("its suggestions");
    let titles = page.rows.len();
    assert!(titles > 0, "the page holds titles");
    let core = Arc::new(core);
    let offline = nz_core::offline::Offline::start(Arc::clone(&core));
    offline.start_session().await;

    let mark = bench.wire_mark();
    let set = offline
        .add_shown_set("playlist", &id, "")
        .await
        .expect("queued");
    assert_eq!(set.total as usize, titles, "every title of the page");
    let deadline = Instant::now() + Duration::from_secs(120);
    while !offline
        .progress("playlist", &id)
        .is_some_and(|set| set.complete())
    {
        assert!(Instant::now() < deadline, "the set never completed");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    bench.assert_wire(mark, "library/download-playlist");
    // The VALUES the contract does not compare: the rung, and one request per
    // title of the page.
    let streams: Vec<_> = bench
        .wire_since(mark, 0)
        .into_iter()
        .filter(|line| line.p.starts_with("/api/stream/"))
        .collect();
    assert_eq!(streams.len(), titles, "one request per title");
    assert!(
        streams.iter().all(|line| line
            .q
            .get("q")
            .is_some_and(|q| q == &vec!["OPUS_320".to_owned()])),
        "the default rung, Opus 320: {streams:?}"
    );
    offline.shutdown();
    drop(offline);
    let core = Arc::try_unwrap(core).unwrap_or_else(|_| panic!("the only owner"));
    done(core, dir);
}

/// A set queued from `add`, walked to its end, against its contract.
async fn assert_download<F, Fut>(bench: &Bench, core: Core, dir: PathBuf, contract: &str, add: F)
where
    F: FnOnce(Arc<nz_core::offline::Offline>) -> Fut,
    Fut: std::future::Future<Output = nz_core::offline::SetRow>,
{
    let core = Arc::new(core);
    let offline = Arc::new(nz_core::offline::Offline::start(Arc::clone(&core)));
    offline.start_session().await;
    let mark = bench.wire_mark();
    let set = add(Arc::clone(&offline)).await;
    let (kind, id) = set.context.split_once(':').expect("kind:id");
    let deadline = Instant::now() + Duration::from_secs(120);
    while !offline.progress(kind, id).is_some_and(|set| set.complete()) {
        assert!(Instant::now() < deadline, "the set never completed");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    bench.assert_wire(mark, contract);
    offline.shutdown();
    drop(offline);
    let core = Arc::try_unwrap(core).unwrap_or_else(|_| panic!("the only owner"));
    done(core, dir);
}

/// [A23] An album page's « Télécharger » (`DownloadsModel.add` →
/// `addShownSet("album")`): the page's own titles, no read of it again.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_album_download_sends_what_the_web_sends() {
    let bench = Bench::start(&["--audio-all"]);
    let (core, dir) = on_the_library(&bench).await;
    let favorites = core.favorites().await.expect("the favourites");
    let album = favorites[0].album_id.clone().expect("its album");
    core.album(&album).await.expect("the album page");
    assert_download(
        &bench,
        core,
        dir,
        "library/download-album",
        |offline| async move {
            offline
                .add_shown_set("album", &album, "")
                .await
                .expect("queued")
        },
    )
    .await;
}

/// [A25] A card's « Télécharger » (`DownloadsModel.add` → `addSet`): ONE read
/// of the list, then its titles.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_card_download_sends_what_the_web_sends() {
    let bench = Bench::start(&["--audio-all"]);
    let (core, dir) = on_the_library(&bench).await;
    let id = bench.small_playlist();
    assert_download(
        &bench,
        core,
        dir,
        "library/download-card",
        |offline| async move {
            offline
                .add_set("playlist", &id, "", "", "")
                .await
                .expect("queued")
        },
    )
    .await;
}

/// [A3] « Télécharger la liste » of the favourites
/// (`LibraryModel.archiveFavorites` → `archiveInLots`): the ids in hand, one
/// `POST /download` a lot.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_favourites_archive_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let rows = core.favorites().await.expect("the favourites");
    let mark = bench.wire_mark();
    let ids = core.favorites_archive_refs();
    assert_eq!(ids.len(), rows.len(), "the bench's favourites are Deezer's");
    // The bench has no Deezer: the server refuses, after the request it is about.
    let refused = core.archive_tracks(&ids).await;
    assert!(refused.is_err(), "{refused:?}");
    bench.assert_wire(mark, "library/archive-favorites");
    done(core, dir);
}

/// Two short real audio files the server imports (`library.mjs#audioFiles`).
fn audio_files() -> Vec<PathBuf> {
    let dir = std::env::temp_dir().join(format!("nz-wire-upload-{}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("a dir for the files");
    ["Envoi un.flac", "Envoi deux.flac"]
        .iter()
        .enumerate()
        .map(|(index, name)| {
            let out = dir.join(name);
            let made = std::process::Command::new("ffmpeg")
                .args(["-v", "error", "-y", "-f", "lavfi", "-i"])
                .arg(format!("anoisesrc=d=2:c=pink:r=22050:a=0.{}", 3 + index))
                .args(["-ac", "1"])
                .arg(&out)
                .status()
                .expect("run ffmpeg");
            assert!(made.success(), "ffmpeg could not make {name}");
            out
        })
        .collect()
}

/// [A17] « Importer des fichiers audio », two files:
/// `LibraryImports.upload` → one `Core::upload_file` per file, in order, then
/// `LibraryModel.afterUpload` → `loadLocal(force)`: `GET /me/local`, then
/// `GET /upload/usage`. No `X-NS-Background` on the sends.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_upload_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = on_the_library(&bench).await;
    let files = audio_files();
    let mark = bench.wire_mark();
    let mut imported = 0;
    for file in &files {
        let name = file
            .file_name()
            .and_then(|name| name.to_str())
            .expect("a name");
        let outcome = core
            .upload_file(file.to_str().expect("a path"), name)
            .await
            .expect("the file went");
        imported += outcome.imported;
    }
    assert_eq!(imported, 2, "both files imported");
    let rows = core.local().await.expect("my files");
    assert_eq!(rows.len(), 2, "both listed");
    core.upload_usage().await.expect("the quota");
    bench.assert_wire(mark, "library/upload");
    done(core, dir);
}

/// [A21] A file the person sent has no provider's id: its menu's « Télécharger »
/// names it by its row, and « Téléchargés » draws it as the list did.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_persons_own_file_downloads() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let file = audio_files().remove(0);
    core.upload_file(file.to_str().expect("a path"), "Envoi un.flac")
        .await
        .expect("the file went");
    let rows = core.local().await.expect("my files");
    let row = rows[0].clone();
    let _list = core.lists().open(rows);
    let core = Arc::new(core);
    let offline = nz_core::offline::Offline::start(Arc::clone(&core));
    offline.start_session().await;
    let mark = bench.wire_mark();
    offline
        .add_set("track", &row.id, "", &row.title, &row.artists)
        .await
        .expect("queued");
    let deadline = Instant::now() + Duration::from_secs(120);
    while !offline.is_downloaded(&row.id) {
        assert!(Instant::now() < deadline, "{:?}", offline.state());
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    let kept = offline.downloads().remove(0);
    assert_eq!((kept.title, kept.duration_s), (row.title, row.duration_s));
    assert!(row.duration_s > 0);
    let streams = bench.wire_since(mark, 1);
    let streams = streams.iter().filter(|w| w.p.starts_with("/api/stream/"));
    assert_eq!(streams.count(), 1, "one request");
    offline.shutdown();
    drop(offline);
    let core = Arc::try_unwrap(core).unwrap_or_else(|_| panic!("the only owner"));
    done(core, dir);
}
