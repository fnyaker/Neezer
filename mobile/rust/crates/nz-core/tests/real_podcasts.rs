//! **Podcasts on the real server**, where the phone and the web must agree.
//!
//! A marker is stored in SECONDS (`PodcastMarker.position  # seconds`) and the
//! SPA writes and reads seconds (`markers.js#addMarkerAt`). Both native apps
//! wrote and read the screen's milliseconds raw: a marker placed at 10:00 on a
//! phone opened 166 hours in on the web, and one placed on the web opened at
//! 0:00.6 on the phone. The transcript export asked `fmt=` where the server
//! reads `format=`, so it answered 400 (« format inconnu »). Found by the
//! web/native request listing, proven here against the server (2026-12-20).

mod common;

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::AtomicBool;

use common::{Bench, raw_client};
use nz_api::{Lane, Method};
use nz_core::podcasts::EpisodeCard;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn markers_and_the_transcript_export_agree_with_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let web = raw_client(&bench, "bench").await;
    let episode = bench.ids["podcast"]["ready"]
        .as_str()
        .expect("an episode with a transcript")
        .to_owned();
    let show = bench.ids["podcast"]["show"]
        .as_str()
        .expect("its show")
        .to_owned();
    let path = format!("/podcast/episode/{episode}/markers");

    // -- placed on the phone at 10:00 -----------------------------------------
    let placed = core
        .add_marker(&episode, 600_000, Some("La maison"))
        .await
        .expect("POST /api/podcast/episode/<id>/markers");
    assert!(
        !placed.id.is_empty(),
        "the server's id came back: {placed:?}"
    );
    assert!(
        !placed.id.starts_with("local-"),
        "not the optimistic stand-in"
    );
    assert_eq!(placed.position_ms, 600_000);
    let stored: serde_json::Value = web
        .get(Lane::User, &path)
        .await
        .expect("the web's read of the same markers")
        .value;
    let positions: Vec<i64> = stored["markers"]
        .as_array()
        .expect("a list")
        .iter()
        .filter_map(|marker| marker["position"].as_i64())
        .collect();
    assert_eq!(positions, [600], "the web reads 600 seconds, i.e. 10:00");

    // -- placed on the web at 12:34 -------------------------------------------
    let body = serde_json::json!({ "position": 754, "label": "Le pont" });
    let _: Option<serde_json::Value> = web
        .send(Lane::User, Method::POST, &path, Some(&body))
        .await
        .expect("the web's own POST");
    let read = core
        .load_episode_markers(&episode)
        .await
        .expect("the phone's read");
    let mut seen: Vec<(u32, String)> = read
        .iter()
        .map(|marker| (marker.position_ms, marker.time_label()))
        .collect();
    seen.sort();
    assert_eq!(
        seen,
        [(600_000, "10:00".to_owned()), (754_000, "12:34".to_owned())],
        "the phone shows the web's marker where the web put it"
    );

    // -- the phone's marker can be removed (its id is the server's) ----------
    core.remove_marker(&placed.id)
        .await
        .expect("DELETE /api/podcast/marker/<id>");
    let left = core.load_episode_markers(&episode).await.unwrap();
    assert_eq!(left.len(), 1);
    assert_eq!(left[0].position_ms, 754_000);

    // -- the transcript export -----------------------------------------------
    let destination = dir.join("transcripts.zip");
    let bytes = core
        .export_transcripts(
            &show,
            "all",
            "txt",
            destination.clone(),
            Arc::new(AtomicBool::new(false)),
        )
        .await
        .expect("GET /api/podcast/<id>/transcripts/export");
    assert!(bytes > 0, "a ZIP with the ready transcript");
    let head = std::fs::read(&destination).expect("the file");
    assert_eq!(&head[..2], b"PK", "a real ZIP");

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// The file under `dir` that holds the page of `show` (its episodes with it).
fn held_page(dir: &Path, show: &str) -> Option<(PathBuf, serde_json::Value)> {
    std::fs::read_dir(dir).ok()?.flatten().find_map(|entry| {
        let path = entry.path();
        if path.is_dir() {
            return held_page(&path, show);
        }
        let page: serde_json::Value = serde_json::from_slice(&std::fs::read(&path).ok()?).ok()?;
        let ours = page["show"]["id"] == show && page["episodes"].is_array();
        ours.then_some((path, page))
    })
}

/// The show page left open while an episode is published (`Show.svelte`'s poll,
/// `showmerge.js#mergeShowPoll`): the poll's ONE request puts it on top. The
/// phone left it for the next open. The device's copy is made a page read
/// before the first episode came out.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_episode_published_meanwhile_joins_the_open_show() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let show = bench.ids["podcast"]["show"]
        .as_str()
        .expect("a show")
        .to_owned();
    let served = core.show(&show).await.expect("the show").episodes;
    assert!(served.len() > 2);
    let (path, mut page) = held_page(&dir, &show).expect("the device's copy");
    page["episodes"].as_array_mut().expect("rows").remove(0);
    std::fs::write(&path, page.to_string()).expect("the older copy");
    assert_eq!(
        core.cached_show(&show).expect("copy").episodes.len(),
        served.len() - 1
    );

    let mark = bench.wire_mark();
    let status = core.show_status(&show).await.expect("the poll");
    assert_eq!(status.added, 1);
    let held = core.cached_show(&show).expect("copy").episodes;
    let ids = |rows: &[EpisodeCard]| rows.iter().map(|row| row.id.clone()).collect::<Vec<_>>();
    assert_eq!(ids(&held), ids(&served), "on top, as the server lists it");
    assert_eq!(bench.wire_since(mark, 1).len(), 1);
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// Rows 28, 34 and 38 of `docs/parity/05-podcasts.md`: removing a marker or a
/// transcript carries no body, and the panel's search asks the web's `limit=100`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_deletes_and_the_panel_search_are_the_webs() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let episode = bench.ids["podcast"]["ready"]
        .as_str()
        .expect("an episode with a transcript")
        .to_owned();
    let placed = core
        .add_marker(&episode, 60_000, None)
        .await
        .expect("a marker");

    let mark = bench.wire_mark();
    core.transcript(&episode, 100, None, None, Some("mémoire"))
        .await
        .expect("the panel's search");
    core.remove_marker(&placed.id).await.expect("removed");
    core.delete_transcript(&episode).await.expect("deleted");
    let sent = bench.wire_since(mark, 3);
    let lines: Vec<(&str, &str)> = sent
        .iter()
        .map(|one| (one.m.as_str(), one.p.as_str()))
        .collect();
    let base = format!("/api/podcast/episode/{episode}/transcript");
    let marker = format!("/api/podcast/marker/{}", placed.id);
    assert_eq!(
        lines,
        [
            ("GET", base.as_str()),
            ("DELETE", marker.as_str()),
            ("DELETE", base.as_str()),
        ]
    );
    assert_eq!(sent[0].q["limit"], ["100"]);
    assert_eq!(sent[0].q["q"], ["mémoire"]);
    assert!(sent[1].b.is_null() && sent[2].b.is_null(), "{sent:?}");
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
