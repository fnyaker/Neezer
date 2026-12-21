//! **The podcast screens: the phone sends what the web sends.** Each test runs
//! the core calls the Kotlin models make for one action
//! (`mobile/android/feature/podcasts/.../PodcastsModel.kt`, `ShowModel.kt`,
//! cited by function), against the real server seeded with a show
//! (`tools/perf_api.py --podcasts`), and asserts the server's own log equals the
//! web app's recording of the same action
//! (`webapp/test/wire/contracts/podcasts/*.json`, made by
//! `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/podcasts.mjs`). Inventory:
//! `docs/parity/05-podcasts.md` (the row numbers below).
//!
//! bench is an administrator, like the recorder's: the show page asks the
//! transcription settings when it opens (`Show.svelte#onMount`, once per
//! session — `ShowModel.loadTranscribeSettings` through its session memo).

mod common;

use std::path::PathBuf;
use std::time::Duration;

use common::Bench;
use nz_core::core::Core;

/// `ShowModel.SHOW_POLL_MS`, the SPA's `TRANSCRIPT_POLL_MS`: the show page's
/// re-read while an episode is being transcribed.
const SHOW_POLL: Duration = Duration::from_millis(15_000);

fn id(bench: &Bench, key: &str) -> String {
    bench.ids["podcast"][key]
        .as_str()
        .unwrap_or_else(|| panic!("the bench printed no podcast.{key}: {}", bench.ids))
        .to_owned()
}

async fn phone(bench: &Bench) -> (Core, PathBuf) {
    bench.device("bench", "phone").await
}

/// `ShowModel.load` (`ShowEntry` opens it): the device's copy (disk), then the
/// page (`Core::show`: the page, then its markers), and — beside it, on the
/// screen's open, once per session for an administrator — the transcription
/// settings (`loadTranscribeSettings`). Returns whether the page loaded.
async fn open_show(core: &Core, show: &str) -> bool {
    let _ = core.cached_show(show);
    let (page, settings) = tokio::join!(core.show(show), core.transcribe_settings(false));
    let _ = settings;
    page.is_ok()
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// [1] « Podcasts » opened: `PodcastsModel.start` → the copy, then ONE
/// `GET /api/podcasts`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_list_opens_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;

    let mark = bench.wire_mark();
    let _ = core.cached_podcasts();
    let shows = core.podcasts().await.expect("the shows");
    assert!(
        shows
            .iter()
            .any(|show| show.title == "Les Histoires de Neezer")
    );
    bench.assert_wire(mark, "podcasts/open-list");
    done(core, dir);
}

/// [2] One letter typed: `PodcastsModel.setQuery("h")` → 300 ms later ONE
/// `GET /api/search/podcasts?q=h` (the web sends any non-empty term; the
/// phone waited for two). No Deezer on the bench: the answer is a refusal.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_letter_searches_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;

    let mark = bench.wire_mark();
    let _ = core.search_podcasts("h").await;
    bench.assert_wire(mark, "podcasts/search-one-letter");
    done(core, dir);
}

/// [6] A show opened: the page, its markers (by the answer's row id) and the
/// settings — 3 requests, the web's.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_show_opens_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");

    let mark = bench.wire_mark();
    assert!(open_show(&core, &show).await, "the page loaded");
    bench.assert_wire(mark, "podcasts/open-show");
    done(core, dir);
}

/// [6] The page refused (500, not retried by either client): the page and the
/// settings, and NO markers read (the old core asked them anyway).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_show_asks_nothing_more_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");

    bench.fault("GET", &format!("/api/podcast/{show}"), 500, false);
    let mark = bench.wire_mark();
    assert!(!open_show(&core, &show).await, "the page was refused");
    bench.assert_wire(mark, "podcasts/open-show-failed");
    done(core, dir);
}

/// [9] « Archiver automatiquement »: `ShowModel.toggleAuto` → ONE
/// `POST /api/podcast/<id>/auto_archive {on}`. Everything is archived: nothing
/// queued, no archive poll.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_archive_switch_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    assert!(open_show(&core, &show).await);

    let mark = bench.wire_mark();
    let answer = core.auto_archive(&show, true).await.expect("switched");
    assert_eq!(answer.queued, 0, "every episode is archived already");
    assert!(answer.show.auto_archive);
    bench.assert_wire(mark, "podcasts/auto-archive");
    done(core, dir);
}

/// [5] « Se désabonner » confirmed: `ShowModel.unsubscribe` → ONE
/// `DELETE /api/podcast/<id>` (no body), then back on the list
/// (`PodcastsModel.refreshStale`, the shelf moved) ONE `GET /api/podcasts`.
/// The old core re-read the list itself, so the tap cost two reads.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unsubscribing_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    assert!(open_show(&core, &show).await);

    let mark = bench.wire_mark();
    core.unsubscribe_podcast(&show).await.expect("unsubscribed");
    let shows = core.podcasts().await.expect("the list, back on its tab");
    // Archived episodes keep the show on the server, unsubscribed.
    assert!(
        shows.iter().all(|card| card.id != show || !card.subscribed),
        "the list says it is no longer followed: {shows:?}"
    );
    bench.assert_wire(mark, "podcasts/unsubscribe");
    done(core, dir);
}

/// [20] An episode's chapter chip: `ShowModel.loadChapters` → ONE
/// `GET /api/podcast/episode/<id>/chapters`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn chapters_are_read_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    let episode = id(&bench, "chapters3");
    assert!(open_show(&core, &show).await);

    let mark = bench.wire_mark();
    assert!(core.cached_chapters(&episode).is_none(), "nothing kept yet");
    let chapters = core.chapters(&episode).await.expect("the chapters");
    assert_eq!(chapters.chapters.len(), 3);
    bench.assert_wire(mark, "podcasts/chapters");
    done(core, dir);
}

/// [11] « Langue de l'émission » → Anglais: `ShowModel.setLanguage("en")` →
/// ONE `POST /api/podcast/<id>/transcribe {language}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_show_language_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    assert!(open_show(&core, &show).await);

    let mark = bench.wire_mark();
    let answer = core
        .set_show_transcribe(&show, None, None, Some("en"))
        .await
        .expect("the language");
    assert_eq!(answer.show.expect("the show").transcribe_language, "en");
    bench.assert_wire(mark, "podcasts/show-language");
    done(core, dir);
}

/// [10] « Transcrire automatiquement » on: `ShowModel.toggleShowTranscribe` →
/// ONE `POST /api/podcast/<id>/transcribe {auto, backlog, language}` — the
/// language the show has (`data.transcribe_language || "auto"`); the old
/// model sent no `language`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_transcription_switch_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    assert!(open_show(&core, &show).await);
    let language = core
        .cached_show(&show)
        .map(|page| page.show.transcribe_language)
        .filter(|language| !language.is_empty())
        .unwrap_or_else(|| "auto".to_owned());

    let mark = bench.wire_mark();
    let answer = core
        .set_show_transcribe(&show, Some(true), Some("all"), Some(&language))
        .await
        .expect("switched on");
    assert!(answer.show.expect("the show").auto_transcribe);
    bench.assert_wire(mark, "podcasts/show-transcribe-on");
    done(core, dir);
}

/// [17] The running episode's « Arrêter »: `ShowModel.stopTranscript` → ONE
/// `POST /api/podcast/episode/<id>/transcribe/stop {}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn stopping_a_transcription_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    let running = id(&bench, "running");
    assert!(open_show(&core, &show).await);

    let mark = bench.wire_mark();
    core.stop_transcript(&running).await.expect("stopped");
    bench.assert_wire(mark, "podcasts/transcript-stop");
    done(core, dir);
}

/// [14] « Rechercher dans le texte des épisodes… » + « mémoire »:
/// `ShowModel.setSearchQuery` → 300 ms later ONE
/// `GET /api/podcast/<id>/transcript/search?q=&limit=50`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_show_search_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");
    assert!(open_show(&core, &show).await);

    let mark = bench.wire_mark();
    let found = core
        .show_transcript_search(&show, "mémoire", 50)
        .await
        .expect("the hits");
    assert!(found.total > 0, "the ready transcript says « mémoire »");
    bench.assert_wire(mark, "podcasts/show-search");
    done(core, dir);
}

/// [18] The show page left open while an episode transcribes: 15 s after the
/// open ONE `GET /api/podcast/<id>?limit=50` (`ShowModel.watchShowTranscripts`
/// → `Core::show_status`), revalidated (`If-None-Match`, like the browser's).
/// The phone had no such re-read: its rows' chips stayed as opened.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_show_page_follows_a_transcription_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let show = id(&bench, "show");

    let mark = bench.wire_mark();
    assert!(open_show(&core, &show).await);
    assert!(
        core.active_transcripts(&show) > 0,
        "the third episode is being transcribed: the page keeps watching"
    );
    tokio::time::sleep(SHOW_POLL).await;
    core.show_status(&show).await.expect("the re-read");
    bench.assert_wire(mark, "podcasts/show-transcript-watch");
    done(core, dir);
}

/// [21] The session's pull of the positions (`initPodcastProgress`, the shell's
/// `NzPodcastProgress.pull` once signed in): ONE `GET /api/podcast/progress`
/// for the first call, NOTHING for the second, and a position saved by
/// another device is where the PLAYER resumes (its mirror), not only the bar.
/// No contract: the SPA pulls at boot, before any recording starts.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_positions_are_pulled_once_and_the_player_resumes_there() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let episode = id(&bench, "ready");
    // The web saved 10:00 on another device.
    let web = common::raw_client(&bench, "bench").await;
    web.save_podcast_progress(&episode, 600, 3600, false)
        .await
        .expect("the web's position");

    let mark = bench.wire_mark();
    assert!(core.sync_progress_once().await, "the first call pulls");
    assert!(!core.sync_progress_once().await, "the second sends nothing");
    let lines = bench.wire_since(mark, 1);
    let pulls: Vec<String> = lines
        .iter()
        .filter(|line| line.p.starts_with("/api/"))
        .map(|line| format!("{} {}", line.m, line.p))
        .collect();
    assert_eq!(
        pulls,
        ["GET /api/podcast/progress"],
        "ONE request for the session"
    );

    let position = core.position(&episode).expect("the position");
    assert_eq!(position.seconds, 600);
    // The mirror the player resumes from (`player::listen#resume_point`).
    let mirror: std::collections::BTreeMap<String, nz_core::player::EpisodeProgress> = core
        .cache()
        .kv()
        .get(nz_core::podcasts::KEY_PROGRESS)
        .unwrap_or_default();
    assert_eq!(
        mirror.get(&episode).map(|entry| entry.t),
        Some(600.0),
        "the player resumes at 10:00: {mirror:?}"
    );
    done(core, dir);
}

/// An episode's « ⋯ » → « Marquer comme écouté » (`TrackActionsModel`'s episode
/// menu → `PlayerApi.markEpisode`): ONE `POST /api/podcast/progress`, the web's
/// body (`podcastProgress.js#markEpisodeFinished`), written by the player's own
/// worker so the mirror keeps one writer — and the mirror says heard at once.
// A plain test: the player owns a runtime, which may not be dropped inside
// another one.
#[test]
fn marking_an_episode_heard_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime");
    let show = id(&bench, "show");
    let (core, dir) = runtime.block_on(async {
        let (core, dir) = phone(&bench).await;
        assert!(open_show(&core, &show).await);
        (core, dir)
    });
    let first = core
        .cached_show(&show)
        .and_then(|page| page.episodes.first().cloned())
        .expect("the show's first episode");
    let core = std::sync::Arc::new(core);
    let player = nz_core::player::Player::open(std::sync::Arc::clone(&core)).expect("the player");
    // `run.mjs` lets the page go quiet between setup and run.
    let from = bench.wire_mark();
    let mut seen = 0;
    let mut since = std::time::Instant::now();
    let deadline = std::time::Instant::now() + Duration::from_secs(20);
    while since.elapsed() < common::WIRE_QUIET && std::time::Instant::now() < deadline {
        let now = bench.wire_since(from, 0).len();
        if now != seen {
            seen = now;
            since = std::time::Instant::now();
        }
        std::thread::sleep(Duration::from_millis(50));
    }

    let mark = bench.wire_mark();
    player.mark_episode(&first.id, true, f64::from(first.duration_s));
    let sent = bench.wire_since(mark, 1);
    assert!(
        sent.iter()
            .any(|line| line.m == "POST" && line.p == "/api/podcast/progress"),
        "the mark reached the server: {sent:?}"
    );
    bench.assert_wire(mark, "podcasts/mark-heard");
    let mirror: std::collections::BTreeMap<String, nz_core::player::EpisodeProgress> = core
        .cache()
        .kv()
        .get(nz_core::podcasts::KEY_PROGRESS)
        .unwrap_or_default();
    assert!(
        mirror.get(&first.id).is_some_and(|entry| entry.done),
        "heard on the device too: {mirror:?}"
    );
    player.shutdown();
    drop(player);
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
    drop(runtime);
}
