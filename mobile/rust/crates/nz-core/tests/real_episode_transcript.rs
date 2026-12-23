//! **One episode's transcript, exported on the real server** — the web panel's
//! « Exporter » (`TranscriptPanel.svelte#exportTranscript`), driven through the
//! same `Core` call the phone's episode panel makes, against `perf_api.py
//! --podcasts` (a show whose first episode has a ready 240-line transcript, a
//! running one and a failed one).
//!
//! The podcasts fake (`podcasts/testing.rs`) answers what its author believed;
//! this proves the route, the `format=` the server reads, and that the bytes
//! written are the server's own rendering (`neezer/transcribe/export.py`), not
//! a JSON refusal saved under the file's name.

mod common;

use common::Bench;
use nz_core::core::{Core, CoreError};

fn requests(core: &Core) -> u64 {
    core.stats().iter().map(|tag| tag.requests).sum()
}

fn id(bench: &Bench, key: &str) -> String {
    bench.ids["podcast"][key]
        .as_str()
        .unwrap_or_else(|| panic!("the bench printed no podcast `{key}`: {}", bench.ids))
        .to_owned()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_episode_s_transcript_exports_in_each_format_on_the_real_server() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let ready = id(&bench, "ready");
    let cancel = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));

    // What each format's file starts with and carries (`export.py#render`):
    // the 240 lines are 15 s each, so line 2 starts at 00:00:15.
    let expected: [(&str, &str, &str); 4] = [
        (
            "txt",
            "Titre : Épisode 1 · La maison des histoires\nÉmission : Les Histoires de Neezer\n",
            "\n[00:00:15] Ligne 2. On parle de mémoire",
        ),
        (
            "srt",
            "1\n00:00:00,000 --> 00:00:15,000\nLigne 1. On parle de mémoire",
            "\n240\n00:59:45,000 --> 01:00:00,000\nLigne 240.",
        ),
        (
            "vtt",
            "WEBVTT\n\n00:00:00.000 --> 00:00:15.000\nLigne 1.",
            "\n00:00:15.000 --> 00:00:30.000\nLigne 2.",
        ),
        (
            "md",
            "# Épisode 1 · La maison des histoires\n\n*Les Histoires de Neezer",
            "\n\n**[00:00:15]** Ligne 2. On parle de mémoire",
        ),
    ];
    for (fmt, head, inside) in expected {
        let destination = dir.join("exports").join(format!("episode.{fmt}"));
        let before = requests(&core);
        let bytes = core
            .export_episode_transcript(&ready, fmt, destination.clone(), cancel.clone())
            .await
            .unwrap_or_else(|err| panic!("export {fmt}: {err:?}"));
        assert_eq!(
            requests(&core) - before,
            1,
            "{fmt}: one request, the web's one download"
        );
        let text = std::fs::read_to_string(&destination).expect("the file is UTF-8 text");
        assert_eq!(
            bytes,
            text.len() as u64,
            "{fmt}: the bytes counted are the bytes on disk"
        );
        assert!(
            text.starts_with(head),
            "{fmt} starts with {head:?}: {:?}",
            &text[..120.min(text.len())]
        );
        assert!(text.contains(inside), "{fmt} carries {inside:?}");
        assert_eq!(
            text.matches("Ligne ").count(),
            240,
            "{fmt}: every line, not one page"
        );
        assert!(
            !destination.with_extension(format!("{fmt}.part")).exists(),
            "{fmt}: no half file left"
        );
    }

    // A transcript still running is the server's `409 not_ready`: one request,
    // its cause carried to the toast, and no file where one was asked for.
    let running = id(&bench, "running");
    let destination = dir.join("exports").join("running.txt");
    let before = requests(&core);
    let refused = core
        .export_episode_transcript(&running, "txt", destination.clone(), cancel.clone())
        .await;
    assert!(
        matches!(&refused, Err(CoreError::Conflict { detail, .. }) if detail.contains("pas encore")),
        "{refused:?}"
    );
    assert_eq!(requests(&core) - before, 1, "a refusal is answered once");
    assert!(!destination.exists());

    // A format the server does not write never leaves the device.
    let before = requests(&core);
    let refused = core
        .export_episode_transcript(&ready, "pdf", dir.join("exports/x.pdf"), cancel)
        .await;
    assert!(
        matches!(refused, Err(CoreError::Invalid { .. })),
        "{refused:?}"
    );
    assert_eq!(requests(&core) - before, 0);
}
