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

use std::sync::Arc;
use std::sync::atomic::AtomicBool;

use common::{Bench, raw_client};
use nz_api::{Lane, Method};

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
