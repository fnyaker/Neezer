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

/// The key of the signed-in person's position mirror.
fn own_mirror(core: &Core) -> String {
    nz_core::podcasts::progress_key(core.me().expect("signed in").user.id.as_str())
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

/// [33] The panel open on a running episode: `TranscriptModel.pollStatus`, every
/// 10 s ONE `GET …/transcript?offset=0&limit=1` (the beat is the JVM test's).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_panel_polls_a_running_transcript_like_the_web() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let running = id(&bench, "running");

    let mark = bench.wire_mark();
    // `service.transcript(episodeId, 1, 0, null, null)`.
    let page = core
        .transcript(&running, 1, Some(0), None, None)
        .await
        .expect("the state");
    assert_eq!(page.status, "running");
    assert!(page.done_ms > 0, "what the panel loads its first lines on");
    bench.assert_wire(mark, "podcasts/panel-poll");
    done(core, dir);
}

/// [37] « Relancer » in a language: `ShowModel.restartTranscript(id, "auto")` →
/// ONE `POST …/transcribe {force, language}`; "auto" is SENT, as the web does,
/// so it overrides the show's language, and the old pages are forgotten.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn relaunching_a_transcript_sends_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts"]);
    let (core, dir) = phone(&bench).await;
    let ready = id(&bench, "ready");
    core.transcript(&ready, 200, Some(0), None, None)
        .await
        .expect("the text");
    assert!(core.cached_transcript(&ready, 200, 0, None).is_some());

    let mark = bench.wire_mark();
    core.start_transcript(&ready, Some("auto"), true)
        .await
        .expect("relaunched");
    bench.assert_wire(mark, "podcasts/transcript-relaunch");
    assert!(
        core.cached_transcript(&ready, 200, 0, None).is_none(),
        "the text it replaces is not shown again"
    );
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
        .get(&own_mirror(&core))
        .unwrap_or_default();
    assert_eq!(
        mirror.get(&episode).map(|entry| entry.t),
        Some(600.0),
        "the player resumes at 10:00: {mirror:?}"
    );
    done(core, dir);
}

/// The app started again over the same device, as an update leaves it.
fn relaunch(dir: &std::path::Path) -> Core {
    Core::new(nz_core::core::CoreConfig {
        data_dir: dir.join("data"),
        cache_dir: dir.join("cache"),
        app_version: "0.0.0-next".to_owned(),
        version_code: 2_000_002,
        sdk_int: 35,
        device_name: "real-phone".to_owned(),
    })
    .expect("a core")
}

fn pulls(bench: &Bench, mark: usize) -> usize {
    bench
        .wire_since(mark, 0)
        .iter()
        .filter(|line| line.m == "GET" && line.p == "/api/podcast/progress")
        .count()
}

/// Two people, one phone: each sees, resumes and is sent only their own
/// positions, and each SIGN-IN pulls once (the web's `onOwnerChange`).
///
/// Old code: one map for the phone (« membre » resumed at bench's 10:00), and
/// signing back in pulled nothing.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn positions_belong_to_the_account_and_each_sign_in_pulls_its_own() {
    let bench = Bench::start(&["--podcasts", "--admin-users", "1"]);
    let (core, dir) = phone(&bench).await;
    let episode = id(&bench, "ready");
    let web = common::raw_client(&bench, "bench").await;
    web.save_podcast_progress(&episode, 600, 3600, false)
        .await
        .expect("bench's position");
    let at = |core: &Core| core.position(&episode).map(|position| position.seconds);

    assert!(core.sync_progress_once().await);
    assert_eq!(at(&core), Some(600));

    core.logout().await.expect("signed out");
    assert_eq!(at(&core), None, "nobody is signed in");
    // Listened elsewhere meanwhile: the same person signs back in.
    web.save_podcast_progress(&episode, 900, 3600, false)
        .await
        .expect("bench's position");
    core.login("bench", common::PASSWORD).await.expect("bench");
    let mark = bench.wire_mark();
    assert!(core.sync_progress_once().await, "a new sign-in pulls");
    assert!(!core.sync_progress_once().await, "once");
    assert_eq!(pulls(&bench, mark), 1);
    assert_eq!(at(&core), Some(900));

    core.logout().await.expect("signed out");
    core.login("membre", common::PASSWORD)
        .await
        .expect("membre");
    assert_eq!(at(&core), None, "bench's place is not membre's");
    let mark = bench.wire_mark();
    assert!(core.sync_progress_once().await, "their own pull");
    assert_eq!(pulls(&bench, mark), 1);
    assert_eq!(at(&core), None);
    let theirs = common::raw_client(&bench, "membre").await;
    let server = theirs.podcast_progress().await.expect("membre's map");
    assert!(server.progress.is_empty(), "nothing of bench's was sent");

    core.logout().await.expect("signed out");
    core.login("bench", common::PASSWORD).await.expect("bench");
    assert_eq!(at(&core), Some(900), "kept on the device, no request");
    done(core, dir);
}

/// The update from the one map of the phone (`podcast.progress`): it goes to
/// the account signed in when the updated app first starts, link or no link; if
/// nobody is, nobody is shown it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_update_gives_the_phones_one_map_to_the_account_it_finds() {
    const SHARED: &str = "podcast.progress";
    let bench = Bench::start(&["--podcasts", "--admin-users", "1"]);
    let kept = std::collections::BTreeMap::from([(
        "ep-old".to_owned(),
        nz_core::player::EpisodeProgress {
            t: 1_234.0,
            d: 3_600.0,
            at: 1_790_000_000_000,
            done: false,
        },
    )]);
    let old_version = |core: Core| {
        core.cache().kv().set(SHARED, &kept).expect("the old map");
        drop(core);
    };
    let at = |core: &Core| core.position("ep-old").map(|position| position.seconds);
    let shared = |core: &Core| {
        let map: Option<std::collections::BTreeMap<String, nz_core::player::EpisodeProgress>> =
            core.cache().kv().get(SHARED);
        map.is_some()
    };

    // The person kept on the device: known before any request.
    let (core, dir) = phone(&bench).await;
    old_version(core);
    let mark = bench.wire_mark();
    let core = relaunch(&dir);
    assert_eq!(at(&core), Some(1_234), "shown at once, offline too");
    assert!(!shared(&core), "handed over, once");
    assert_eq!(bench.wire_since(mark, 0).len(), 0);
    core.logout().await.expect("signed out");
    core.login("membre", common::PASSWORD)
        .await
        .expect("membre");
    assert_eq!(at(&core), None, "not another account's");
    core.logout().await.expect("signed out");
    core.login("bench", common::PASSWORD).await.expect("bench");
    assert_eq!(at(&core), Some(1_234), "nothing lost");
    done(core, dir);

    // A cookie, but no person kept (an older version): `/api/me` names them.
    let (core, dir) = phone(&bench).await;
    core.cache().kv().delete("session.me").expect("forgotten");
    old_version(core);
    let core = relaunch(&dir);
    assert_eq!(at(&core), None, "nobody is known yet");
    core.restore().await.expect("the session").expect("bench");
    assert_eq!(at(&core), Some(1_234));
    done(core, dir);

    // Signed out before the update: whoever signs in next is not shown it.
    let (core, dir) = phone(&bench).await;
    core.logout().await.expect("signed out");
    old_version(core);
    let core = relaunch(&dir);
    core.login("membre", common::PASSWORD)
        .await
        .expect("membre");
    assert_eq!(at(&core), None);
    assert!(!shared(&core));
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
        .get(&own_mirror(&core))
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
