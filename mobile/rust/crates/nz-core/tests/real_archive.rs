//! **« Télécharger la liste » on the real server** — the read-only list's
//! toolbar (`webapp/src/components/TrackBrowser.svelte#downloadAll`), driven
//! through the same `Core` calls the phone's playlist and import screens make,
//! against `perf_api.py`.
//!
//! What it holds (2026-12-21): the native read-only playlist had no way to ask
//! the server to archive its titles, while the web's toolbar did. The phone now
//! sends the web's request — `POST /api/download {ids, why: "bulk"}`, one per
//! lot of 2 000, the ids `trackRef` names — and nothing else: the refs come from
//! memory (0 requests), an empty lot costs nothing, an oversize lot is refused
//! before the network, and the bench's own refusal (no Deezer) fails in ONE
//! request with the provider's cause, the toast's « Téléchargement impossible :
//! <cause> ».

mod common;

use common::Bench;
use nz_core::core::{Core, CoreError};
use nz_core::playlist::{ARCHIVE_LOT, archive_refs};

fn requests(core: &Core) -> u64 {
    core.stats().iter().map(|tag| tag.requests).sum()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_list_archive_sends_the_webs_request_on_the_real_server() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let id = bench.small_playlist();

    // -- the page, then its refs from memory ---------------------------------
    let before = requests(&core);
    let page = core.playlist(&id).await.expect("the seed playlist opens");
    assert_eq!(requests(&core) - before, 1, "one request for the page");
    assert!(!page.rows.is_empty(), "the seed playlist holds titles");

    let before = requests(&core);
    let refs = core
        .playlist_archive_refs(&id)
        .expect("the page is open in memory");
    assert_eq!(requests(&core) - before, 0, "the refs cost no request");
    assert_eq!(
        refs,
        archive_refs(&page.rows),
        "the whole list, in its order"
    );
    assert!(!refs.is_empty(), "the seed's titles are Deezer titles");
    println!(
        "MEASURE archive refs: {} of {} rows",
        refs.len(),
        page.rows.len()
    );
    assert!(
        core.playlist_archive_refs("not-open").is_none(),
        "a page that is not open has no refs"
    );

    // -- nothing to send: no request ------------------------------------------
    let before = requests(&core);
    let empty = core.archive_tracks(&[]).await.expect("an empty lot");
    assert_eq!(empty.queued, 0);
    assert_eq!(requests(&core) - before, 0, "an empty lot is not sent");

    // -- a lot past the server's cap: refused here, never cut there -----------
    let oversize: Vec<String> = (0..=ARCHIVE_LOT).map(|n| n.to_string()).collect();
    let before = requests(&core);
    match core.archive_tracks(&oversize).await {
        Err(CoreError::Invalid { .. }) => {}
        other => panic!("a {}-id lot was not refused: {other:?}", oversize.len()),
    }
    assert_eq!(requests(&core) - before, 0, "refused before the network");

    // -- the real request ------------------------------------------------------
    let before = requests(&core);
    let answer = core.archive_tracks(&refs).await;
    let spent = requests(&core) - before;
    println!("MEASURE real archive lot: {answer:?} in {spent} request(s)");
    assert_eq!(spent, 1, "one POST /api/download per lot");
    match answer {
        // The bench runs without Deezer: the server's downloader refuses with
        // the provider's code, which the toast turns into its cause.
        Err(CoreError::Provider { code, .. }) => {
            assert_eq!(code.as_deref(), Some("deezer-disabled"))
        }
        Ok(lot) => assert!(
            lot.queued + lot.dropped <= refs.len() as u32,
            "the server queued no more than it was sent: {lot:?}"
        ),
        Err(other) => panic!("not the provider's refusal: {other:?}"),
    }

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
