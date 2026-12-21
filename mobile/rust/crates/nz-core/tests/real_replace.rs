//! **The four web actions around a dead title, against the REAL server** —
//! `tools/perf_api.py --serve --unavailable 2`, no fake.
//!
//! Each call below is the one the phone makes, and each is the web's own request
//! (`webapp/src/lib/api.js`):
//!
//! | The phone | The web |
//! |---|---|
//! | `Core::best_replacements(key, 2)` (« Indisponibles », wide screen) | `bestReplacements(id)` → `GET /api/replace/candidates/<id>?best=2` |
//! | `Core::delete_track(key)` (the sheet's « Supprimer ce titre ») | `deleteTrack(id)` → `DELETE /api/track/<id>` |
//! | `Api::probe_track(id)` (the player, a row that fails and stays) | `probeTrack(id)` → `GET /api/track/<id>/probe` |
//! | `Api::download([next], "prefetch")` (the player's archive timer) | `download([nextRef], "prefetch")` → `POST /api/download` |
//!
//! The bench has no Deezer, which is a real server's state too (the proxy
//! switched off): the probe of a live title answers its `cause`
//! (`deezer-disabled`), the deletion is refused (`409`, « Deezer may still have
//! it »), and the archive ask is the provider's refusal. Every one decodes
//! through `nz_model::decode` — a shape the server stops sending is a red line
//! here, not « Suggestions indisponibles » on a phone.

mod common;

use common::Bench;
use nz_core::core::{Core, CoreError};

fn requests(core: &Core) -> u64 {
    core.stats().iter().map(|tag| tag.requests).sum()
}

fn api_requests(api: &nz_api::Api, tag: &str) -> u64 {
    api.stats()
        .iter()
        .filter(|stats| stats.tag == tag)
        .map(|stats| stats.requests)
        .sum()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_dead_title_actions_answer_the_native_calls_on_the_real_server() {
    let bench = Bench::start(&["--unavailable", "2"]);
    let (core, dir) = bench.device("bench", "replace").await;
    let dead: Vec<String> = bench.ids["unavailable"]
        .as_array()
        .expect("the bench printed its dead titles")
        .iter()
        .filter_map(|id| id.as_str().map(str::to_owned))
        .collect();
    assert_eq!(dead.len(), 2, "{}", bench.ids);
    let live = bench.ids["ids"][0]
        .as_str()
        .expect("a live title")
        .to_owned();

    // The « Indisponibles » leaf: both dead titles, by the key every list uses.
    let rows = core.unavailable().await.expect("/api/unavailable decodes");
    let keys: Vec<String> = rows.iter().map(|row| row.key.clone()).collect();
    // A row's key is `<source>:<id>`, or the bare id the server named it by.
    let names = |key: &str, id: &str| key == id || key.ends_with(&format!(":{id}"));
    for id in &dead {
        assert!(
            keys.iter().any(|key| names(key, id)),
            "{id} is not listed: {keys:?}"
        );
    }
    let key = keys
        .iter()
        .find(|key| names(key, &dead[0]))
        .expect("the first dead title's key")
        .clone();

    // -- 2. the inline stand-ins: ONE `?best=2` per row asked ----------------
    let before = requests(&core);
    let best = core
        .best_replacements(&key, 2)
        .await
        .expect("the `best` answer decodes");
    let spent = requests(&core) - before;
    println!(
        "MEASURE real best: {spent} request(s), {} stand-in(s) for {key}",
        best.len()
    );
    assert_eq!(
        spent, 1,
        "one request per row, as `UnavailableList.svelte` sends"
    );
    assert!(best.len() <= 2, "the server caps it at n: {best:?}");

    // -- 1. « Supprimer ce titre »: ONE `DELETE /api/track/<id>` --------------
    // Deezer is off: the server cannot prove the title gone, and refuses — the
    // `409` the sheet spells « Ce titre est en fait disponible ».
    let before = requests(&core);
    let refused = core.delete_track(&key).await;
    let spent = requests(&core) - before;
    println!("MEASURE real delete: {spent} request(s), answer {refused:?}");
    assert_eq!(spent, 1, "one request, never retried");
    assert!(
        matches!(refused, Err(CoreError::Conflict { .. })),
        "a deletion Deezer cannot confirm is the server's 409: {refused:?}"
    );
    // Nothing was removed.
    let still = core.unavailable().await.expect("the list again");
    assert_eq!(
        still.len(),
        rows.len(),
        "a refused deletion removed nothing"
    );

    // -- 3. the player's probe: the verdict, and a live title's cause --------
    let api = core
        .api()
        .expect("a signed-in client")
        .with_tag("real-probe");
    let verdict = api.probe_track(&dead[0]).await.expect("the probe decodes");
    println!("MEASURE real probe (dead): {verdict:?}");
    assert!(
        !verdict.available,
        "a recorded verdict is the probe's answer"
    );
    assert_eq!(verdict.reason.as_deref(), Some("unavailable"));
    let moment = api.probe_track(&live).await.expect("the probe decodes");
    println!("MEASURE real probe (live): {moment:?}");
    assert!(moment.available, "no Deezer is no verdict about the title");
    assert_eq!(
        moment.cause.as_deref(),
        Some("deezer-disabled"),
        "the code the stream refuses with, which the player passes the title on"
    );
    assert_eq!(api_requests(&api, "real-probe"), 2, "one request per probe");

    // -- 4. the archive ask for the next row ---------------------------------
    let archive = core
        .api()
        .expect("a signed-in client")
        .with_tag("real-archive");
    let queued = archive.download([live.clone()], "prefetch").await;
    println!("MEASURE real download: {queued:?}");
    assert_eq!(api_requests(&archive, "real-archive"), 1, "one request");
    match queued {
        // The provider's own refusal, as `X-NS-Error` names it: the player's
        // fire-and-forget ask costs nothing more.
        Err(nz_api::ApiError::Provider { code, .. }) => assert_eq!(code, "deezer-disabled"),
        Ok(answer) => panic!("a server with no Deezer queued it: {answer:?}"),
        Err(other) => panic!("not the provider's refusal: {other:?}"),
    }

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
