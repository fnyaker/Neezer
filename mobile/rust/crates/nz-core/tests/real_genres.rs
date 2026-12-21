//! **The genre studio's model file, extractor and explorer, end to end, on the
//! real server** — the native ports of `Genres.svelte`'s « Partager le
//! modèle » (export → preview → import → its job), `GenreExtractor.svelte`'s
//! import and removal, and `GenreLibrary.svelte`'s « Exploration automatique »,
//! driven through the `Studio` calls the phone's screens make, against
//! `perf_api.py` (`tests/common/mod.rs`).
//!
//! Why on the real server: the fake answers what its author believed. Three
//! shapes the shared client had wrong were found HERE, not by the fake:
//! `nz-api` merged the file's keys into the import's top level where the route
//! reads `file` (`genreshare.py`: every import was « ce fichier n'est pas un
//! modèle »), `ExtractorInfo.model` was a string where the server sends
//! `{filename, size, source}` (the whole `/genre/status` failed once an
//! extractor was installed), and `Explorer.paused` a boolean where it is the
//! throttle's word.
//!
//! Each step counts its requests (`Core::stats`) and asserts the page's own
//! count for the same gesture: one per tap, then one per poll.

mod common;

use std::sync::Arc;

use common::Bench;
use nz_core::core::{Core, CoreError};
use nz_core::genres::Studio;

fn requests(core: &Core) -> u64 {
    core.stats().iter().map(|tag| tag.requests).sum()
}

/// Runs `$action` and asserts it cost exactly `$expected` requests.
macro_rules! costs {
    ($core:expr, $expected:expr, $what:expr, $action:expr) => {{
        let before = requests(&$core);
        let answer = $action;
        let spent = requests(&$core) - before;
        assert_eq!(
            spent, $expected,
            "{}: {} requests, the web app sends {}",
            $what, spent, $expected
        );
        answer
    }};
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_model_file_round_trips_and_the_extractor_reaches_its_route() {
    // `--seed-genre-scores`: three hand labels, so the export carries labels.
    let bench = Bench::start(&["--seed-genre-scores"]);
    let (core, dir) = bench.device("bench", "genres").await;
    let core = Arc::new(core);
    let studio = Studio::start(Arc::clone(&core));

    let status = costs!(core, 1, "the studio", studio.studio().await).expect("/genre/status");
    let labelled = status.labelled;
    assert!(labelled >= 3, "the seed labelled three tracks: {labelled}");

    // -- « Exporter »: ONE request, the file written whole ---------------------
    let file = dir.join("exports/modele-genres.nsgenre.json");
    let bytes = costs!(
        core,
        1,
        "« Exporter »",
        studio.share_export(&file.to_string_lossy()).await
    )
    .expect("the export");
    let text = std::fs::read_to_string(&file).expect("the exported file");
    assert_eq!(bytes, text.len() as u64);
    let exported: serde_json::Value = serde_json::from_str(&text).expect("the export is JSON");
    assert!(
        exported.get("format").is_some(),
        "a model file names its format: {text:.200}"
    );
    let entries = exported["tags"].as_array().map_or(0, Vec::len);
    assert_eq!(entries as u32, labelled, "one entry per hand label");

    // -- « Importer un fichier »: the preview, ONE request ----------------------
    let name = "modele-genres-2026-12-21.nsgenre.json";
    let preview = costs!(
        core,
        1,
        "the preview",
        studio.share_preview(&file.to_string_lossy(), name).await
    )
    .expect("the real server previews its own export");
    assert_eq!(preview.name, name);
    assert_eq!(preview.tags_total, labelled);
    assert_eq!(
        preview.tags_local, labelled,
        "every label of this server's own file is already in its library"
    );
    assert_eq!(
        preview.tags_already, labelled,
        "and already wears that genre"
    );
    assert!(preview.new_genres.is_empty(), "{:?}", preview.new_genres);

    // A head the file does not carry is the server's own refusal, in its words.
    if preview.head.is_none() {
        let error = costs!(
            core,
            1,
            "importing a missing head",
            studio
                .share_import(&file.to_string_lossy(), true, false)
                .await
        )
        .expect_err("no head in this file");
        assert!(
            format!("{error:?}").contains("ne contient pas de modèle"),
            "{error:?}"
        );
    }

    // -- « Importer » the labels: ONE request, then ONE per poll ---------------
    let imported = costs!(
        core,
        1,
        "« Importer »",
        studio
            .share_import(&file.to_string_lossy(), false, true)
            .await
    )
    .expect("the import starts");
    assert!(!imported.head);
    let mut job = imported.job.expect("the labels' job");
    let mut polls = 0u64;
    let before = requests(&core);
    while job.running {
        polls += 1;
        assert!(polls < 300, "the import never ended: {job:?}");
        // The page's own beat (`watchShare`, 1 s); a test needs less.
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        job = studio.share_status().await.expect("a poll");
    }
    assert_eq!(requests(&core) - before, polls, "one request per poll");
    eprintln!("real_genres: export {bytes} B, {labelled} labels, import followed in {polls} polls");
    assert_eq!(job.total, labelled);
    assert_eq!(job.done, labelled);
    assert_eq!(
        job.already, labelled,
        "the same server's labels are already there: {job:?}"
    );
    assert_eq!(
        (job.tagged, job.failed, job.not_found),
        (0, 0, 0),
        "{job:?}"
    );
    // The job's state is still readable once it ended (the page's « Étiquettes
    // importées : … » line after a reload).
    let read = costs!(core, 1, "the job read on open", studio.share_status().await)
        .expect("the finished job");
    assert!(!read.running && read.done == labelled);

    // -- the extractor: ONE multipart request reaches the real route ----------
    let extractor = &status.extractor;
    assert!(
        extractor.uploadable,
        "the bench has a cache_dir: {extractor:?}"
    );
    let staged = dir.join("staged-extractor");
    std::fs::write(&staged, b"not an onnx graph").expect("a staged file");
    let upload = costs!(
        core,
        1,
        "« Importer le modèle .onnx »",
        studio
            .extractor_upload(&staged.to_string_lossy(), "discogs-effnet-bsdynamic-1.onnx")
            .await
    );
    eprintln!(
        "real_genres: extractor upload with onnxruntime={} -> {:?}",
        extractor.runtime,
        upload.as_ref().map(|view| view.model.clone())
    );
    if extractor.runtime {
        // onnxruntime loads the file and refuses it: the route READ the `files`
        // part (a wrong field name is « no file »), and said why.
        let error = upload.expect_err("onnxruntime refuses a graph that is not one");
        match &error {
            CoreError::Server {
                status: 400,
                detail,
            } => assert!(
                detail.contains("could not be installed") || detail.contains("input"),
                "{error:?}"
            ),
            other => panic!("expected the route's 400 refusal, got {other:?}"),
        }
        let error = costs!(core, 1, "« Supprimer »", studio.extractor_delete().await)
            .expect_err("nothing was installed");
        assert!(
            format!("{error:?}").contains("no uploaded extractor to remove"),
            "{error:?}"
        );
    } else {
        // Without onnxruntime the server stores what it cannot check: the
        // model is in place, with the server's own object.
        let view = upload.expect("stored without onnxruntime to check it");
        assert_eq!(
            view.model.as_deref(),
            Some("discogs-effnet-bsdynamic-1.onnx")
        );
        assert_eq!(view.model_size, b"not an onnx graph".len() as u64);
        assert_eq!(view.model_source.as_deref(), Some("models"));
        // The studio's status still decodes with a model in place.
        let again = costs!(core, 1, "the studio again", studio.studio().await)
            .expect("/genre/status with an installed model");
        assert_eq!(again.extractor.model_size, view.model_size);
        costs!(core, 1, "« Supprimer »", studio.extractor_delete().await)
            .expect("the uploaded extractor is removed");
    }
    assert!(staged.exists(), "the staged file is the caller's to remove");

    // -- « Exploration automatique »: ONE read, ONE write per change ----------
    let explorer = costs!(core, 1, "the explorer card", studio.explorer().await)
        .expect("/api/explorer decodes");
    let flipped = costs!(
        core,
        1,
        "a switch",
        studio
            .explorer_save(explorer.enabled, !explorer.archive, explorer.pool)
            .await
    )
    .expect("PUT /api/explorer");
    assert_eq!(flipped.archive, !explorer.archive);
    assert_eq!(flipped.enabled, explorer.enabled);
    assert_eq!(
        flipped.pool, explorer.pool,
        "the pool is sent back unchanged"
    );
    let back = costs!(
        core,
        1,
        "the switch back",
        studio
            .explorer_save(explorer.enabled, explorer.archive, explorer.pool)
            .await
    )
    .expect("PUT /api/explorer");
    assert_eq!(back.archive, explorer.archive);

    studio.shutdown();
    drop(core);
    let _ = std::fs::remove_dir_all(&dir);
}
