//! **Explorer, the home and the Nouveautés: the phone sends what the web sends.**
//! Each test runs the core calls the Kotlin model makes for one action
//! (`mobile/android/feature/search/.../SearchModel.kt`, `feature/home/.../HomeModel.kt`,
//! `feature/discovery/.../ReleasesModel.kt`, cited by function), against the
//! real server, and asserts the server's own log equals the web app's
//! recording of the same action (`webapp/test/wire/contracts/search/*.json`,
//! made by `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/search.mjs`). Inventory:
//! `docs/parity/03-search-browse-home.md` (the row ids below).
//!
//! The SPA boots on the home, so every web action starts after one home read;
//! the native tests that need it read it first ([`booted`]). A contract marked
//! `unordered` is a set (the home's reads leave in one tick and are logged as
//! their answers leave): `Bench::assert_wire` compares it sorted.
//!
//! What a contract cannot hold (it logs body KEYS, not values) is asserted
//! here or in the unit tests: the Flow's `n` (`home::the_flow_start_carries…`).

mod common;

use std::path::PathBuf;

use common::Bench;
use nz_core::core::Core;
use nz_core::search::Scope;

/// The term `search.mjs` types (`TERM`).
const TERM: &str = "nuit";

/// The SPA's boot: the home read once (`Home.svelte#loadAll` and the style
/// chips) — what the recorder's page did before every action.
async fn booted(bench: &Bench) -> (Core, PathBuf) {
    let (core, dir) = bench.device("bench", "phone").await;
    let _ = core.cached_home();
    let (home, styles) = tokio::join!(core.home(), core.flow_styles());
    home.expect("the boot's home");
    styles.expect("the boot's chips");
    (core, dir)
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// `SearchModel.load`: the kept copy (disk), then ONE read.
async fn settled(core: &Core, term: &str) -> nz_core::search::SearchData {
    let _ = core.cached_search(term, Scope::Library, true);
    core.search(term, Scope::Library, true)
        .await
        .expect("a search answer")
}

/// [S2] A word typed in the box: after the debounce (`SearchModel.DEBOUNCE_MS`,
/// the web's 280 ms — the JVM test holds the beat), ONE `GET /search?q=nuit`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_word_typed_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let answer = settled(&core, TERM).await;
    assert_eq!(answer.term, TERM);
    bench.assert_wire(mark, "search/type");
    done(core, dir);
}

/// [S2] ONE letter is a search on the web (`Search.svelte#run` refuses only an
/// empty term): `GET /search?q=n`. Old core: no request (`MIN_TERM` was 2).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_letter_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let answer = settled(&core, "n").await;
    assert_eq!(answer.term, "n");
    bench.assert_wire(mark, "search/one-letter");
    // The passages keep their two characters (`runTranscriptSearch`).
    let mark = bench.wire_mark();
    core.search("n", Scope::Podcasts, true)
        .await
        .expect("an empty answer");
    assert_eq!(
        bench.wire_since(mark, 0).len(),
        0,
        "one letter is no passage search"
    );
    done(core, dir);
}

/// [S3] Enter on a term whose answer is on screen: `SearchModel.submit` keeps
/// the term (`note_search`, the device's kv) and asks NOTHING — and so does the
/// web now (`Search.svelte#onKey`, fixed with this lot: it re-ran `/search`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn enter_on_an_answered_term_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    settled(&core, TERM).await;
    let mark = bench.wire_mark();
    core.note_search(TERM);
    assert_eq!(
        core.recent_searches().first().map(String::as_str),
        Some(TERM)
    );
    bench.assert_wire(mark, "search/enter-again");
    done(core, dir);
}

/// [S16] Back to a finished search: the page is kept (SB2) and
/// `LoadWhenShown` fires once per term, so the way back reads only what the
/// device kept — 0 requests, the web's `recallScreen`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn coming_back_to_a_search_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    settled(&core, TERM).await;
    // The web's setup goes home in between.
    core.home().await.expect("the home in between");
    let mark = bench.wire_mark();
    assert!(core.cached_search(TERM, Scope::Library, true).is_some());
    bench.assert_wire(mark, "search/return");
    done(core, dir);
}

/// [H1-H4] The FIRST home of a session (a fresh document on the web, a launch
/// on the phone): `HomeModel.load` asks the chips beside the sections
/// (`StylePicker` mounts first on the web), and `Core::home` the six reads.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_cold_home_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let mark = bench.wire_mark();
    let _ = core.cached_home();
    let (home, styles) = tokio::join!(core.home(), core.flow_styles());
    let home = home.expect("a home");
    styles.expect("the chips");
    assert_eq!(home.failures, 0);
    bench.assert_wire(mark, "search/home-cold");
    done(core, dir);
}

/// [H1-H4] The home shown AGAIN: `HomeModel.revisit` → `Core::home` reads the
/// four sections (with `If-None-Match`), and NOT `/discover/prefs` (once per
/// session, `discovery.js#loadDiscovery`), `/recap/years` (10 min,
/// `recapyears.js`) or `/flow/styles` (`StylePicker#loadStyleRows`). Old
/// core: seven requests.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_home_shown_again_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let (home, styles) = tokio::join!(core.home(), core.flow_styles());
    home.expect("the home again");
    styles.expect("the session's chips");
    bench.assert_wire(mark, "search/home-reopen");
    done(core, dir);
}

/// [H6] « Exploration » on the hero's discovery panel: `HomeModel.chooseDiscovery`
/// with the web's value (`HomeModel.tuneLevel` = 0.625) saves the level and,
/// in the same tick, reads « Pour toi » at it — `PUT /discover/prefs {level}`
/// and `GET /recommend?d=0.63` (`toFixed(2)`: Rust's `{:.2}` said `0.62`).
/// Old core: the PUT alone.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_discovery_level_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let (saved, rows) = tokio::join!(core.save_discovery_level(0.625), core.suggestions_at(0.625));
    assert_eq!(saved.expect("the level saved"), 0.625);
    rows.expect("« Pour toi » at the new level");
    bench.assert_wire(mark, "search/discovery-level");
    done(core, dir);
}

/// [H9] « Lancer le Flow »: `HomeModel.launchFlow` → `Core::start_flow`, ONE
/// `POST /flow/next` with the web's keys (`n: 3` is asserted by the unit test:
/// the log keeps keys, not values).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_flow_start_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let start = core.start_flow(false).await.expect("the Flow's answer");
    assert!(
        start.tracks.len() <= 2,
        "two titles queued at most, the rest held"
    );
    assert_eq!(start.sid.len(), 16);
    bench.assert_wire(mark, "search/flow-start");
    done(core, dir);
}

/// The Nouveautés screen opened from the home (`ReleasesModel.load`): the kept
/// feed (disk), then `Core::releases` — `GET /releases` (revalidated: the home
/// read it) and `POST /releases/seen`, the feed carrying a badge.
async fn open_releases(core: &Core) -> nz_core::discovery::ReleasesData {
    let _ = core.cached_releases();
    core.releases().await.expect("the feed")
}

/// [N1] « Tout afficher » of the home's Nouveautés, the first visit.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_releases_open_sends_what_the_web_sends() {
    let bench = Bench::start(&["--releases", "8"]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let feed = open_releases(&core).await;
    assert!(feed.unseen > 0, "the seed's releases are new");
    bench.assert_wire(mark, "search/releases-open");
    done(core, dir);
}

/// [N1] Nouveautés again within five minutes (`FEED_FRESH_MS`): the feed in
/// memory, 0 requests. Old core: `GET /releases` on every visit.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_releases_again_send_what_the_web_sends() {
    let bench = Bench::start(&["--releases", "8"]);
    let (core, dir) = booted(&bench).await;
    open_releases(&core).await;
    core.home().await.expect("the home in between");
    let mark = bench.wire_mark();
    let feed = open_releases(&core).await;
    assert!(!feed.tracks.is_empty());
    bench.assert_wire(mark, "search/releases-reopen");
    done(core, dir);
}

/// [N2] A shelf of the Nouveautés (`ReleaseShelfModel.load`: the shelf built
/// from the feed, then `freshPage` = `Core::releases` + the shelf): 0 requests
/// within the feed's five minutes, and no second `POST /releases/seen` (the
/// screen's own `seenOnShelf` is gone). Old core: `GET /releases`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_release_shelf_sends_what_the_web_sends() {
    let bench = Bench::start(&["--releases", "8"]);
    let (core, dir) = booted(&bench).await;
    open_releases(&core).await;
    let mark = bench.wire_mark();
    let _ = core.release_shelf("artists");
    core.releases().await.expect("the feed in memory");
    let shelf = core.release_shelf("artists").expect("the shelf");
    assert_eq!(shelf.key, "artists");
    bench.assert_wire(mark, "search/release-shelf");
    done(core, dir);
}

/// [S1/B1] Explorer opened from the home, the box empty:
/// `ExplorerModel.load` (`SearchEntry`'s hoisted model) — the kept tiles
/// (disk), then ONE `GET /explorer/styles`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn explorer_opened_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_explorer_styles();
    core.explorer_styles().await.expect("the style tiles");
    bench.assert_wire(mark, "search/explorer-open");
    done(core, dir);
}

/// [S12] Explorer opened by a MEMBER: `SearchModel.start` asks once whether a
/// transcript is ready; opened again it does not (the JVM test holds that half:
/// `aMemberAsksForTheTranscriptsStatusOncePerSession`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_member_asks_the_transcripts_status_like_the_web() {
    let bench = Bench::start(&["--podcasts", "--plain-bench"]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let status = core.transcribe_status().await.expect("the status");
    assert_eq!(status.ready, 1, "the seed's one ready transcript");
    bench.assert_wire(mark, "search/member-explorer-twice");
    done(core, dir);
}

/// [S10] The « Podcasts » chip, then a word: ONE
/// `GET /transcripts/search?q=&limit=20`, no catalogue search.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_passages_send_what_the_web_sends() {
    let bench = Bench::start(&["--podcasts", "--plain-bench"]);
    let (core, dir) = booted(&bench).await;
    let mark = bench.wire_mark();
    let _ = core.cached_search("mémoire", Scope::Podcasts, true);
    let answer = core
        .search("mémoire", Scope::Podcasts, true)
        .await
        .expect("the passages");
    assert!(!answer.transcripts.is_empty(), "the seed says « mémoire »");
    bench.assert_wire(mark, "search/passages");
    done(core, dir);
}
