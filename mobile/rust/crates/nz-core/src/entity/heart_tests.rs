//! Hearts tapped faster than the link: what leaves, in which order, and what
//! every page keeps. The server holds an answer (`core/gate.rs`), no clock.

use std::sync::Arc;

use super::Core;
use super::testing::{self, EntityServer};
use crate::core::gate;

const ROUTE: &str = "/api/favorite/artist";
const POST: &str = "POST /api/favorite/artist";

/// A tap on the artist's heart, and its turn taken before the next one's.
async fn tap(core: &Arc<Core>, on: bool) -> tokio::task::JoinHandle<()> {
    let core = Arc::clone(core);
    let (tapped, started) = tokio::sync::oneshot::channel();
    let task = tokio::spawn(async move {
        let mut call = Box::pin(core.set_favorite("artist", "42", on, serde_json::json!({})));
        let first = std::future::poll_fn(|cx| std::task::Poll::Ready(call.as_mut().poll(cx))).await;
        let _ = tapped.send(());
        if first.is_pending() {
            let _ = call.await;
        }
    });
    let _ = started.await;
    task
}

fn sent(server: &EntityServer) -> Vec<bool> {
    server
        .hits()
        .iter()
        .filter(|hit| hit.route() == ROUTE)
        .map(|hit| hit.body.contains("\"on\":true"))
        .collect()
}

/// The page opened (its heart is lit) and the log emptied.
async fn on_the_page() -> (EntityServer, testing::TempDir, Arc<Core>) {
    let (server, dir, core) = testing::configured().await;
    core.artist("42").await.expect("the page");
    server.forget();
    (server, dir, Arc::new(core))
}

fn lit(core: &Core) -> bool {
    core.cached_artist("42").expect("the copy").favorite
}

/// Off, on, off while the first is in flight: one write at a time, and the one
/// a newer tap overtook is never sent.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn taps_leave_in_order_and_the_last_wins() {
    let (server, _dir, core) = on_the_page().await;
    let mut held = gate::hold(&server.base(), POST);
    let first = tap(&core, false).await;
    held.arrived().await;
    let second = tap(&core, true).await;
    let third = tap(&core, false).await;
    // A write that did not wait its turn has the time to leave.
    tokio::time::sleep(std::time::Duration::from_millis(200)).await;
    assert_eq!(sent(&server), [false], "one write of this heart at a time");
    held.release();
    for task in [first, second, third] {
        task.await.expect("no panic");
    }
    assert_eq!(
        sent(&server),
        [false, false],
        "the overtaken tap is not sent"
    );
    assert!(!lit(&core), "the last tap");
}

/// The first of three taps is refused while the last is on its way: the last
/// one's star stays.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_late_refusal_leaves_the_newer_tap_alone() {
    let (server, _dir, core) = on_the_page().await;
    server.break_route(ROUTE, 500);
    let mut held = gate::hold(&server.base(), POST);
    let refused = tap(&core, false).await;
    held.arrived().await;
    server.repair_route(ROUTE);
    let mut next = gate::hold(&server.base(), POST);
    let newer = tap(&core, true).await;
    let newest = tap(&core, false).await;
    held.release();
    refused.await.expect("no panic");
    next.arrived().await;
    assert!(!lit(&core), "the older refusal repainted the newest tap");
    next.release();
    for task in [newer, newest] {
        task.await.expect("no panic");
    }
    assert!(!lit(&core), "the newest tap was accepted");
}

/// Both refused: back to what the server holds, not to the opposite of the
/// last tap.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_refusals_go_back_to_the_servers_word() {
    let (server, _dir, core) = on_the_page().await;
    server.break_route(ROUTE, 500);
    let mut held = gate::hold(&server.base(), POST);
    let first = tap(&core, false).await;
    held.arrived().await;
    let second = tap(&core, true).await;
    held.release();
    for task in [first, second] {
        task.await.expect("no panic");
    }
    assert!(lit(&core), "the server never let it go out");
}

/// The kinds whose page this server has, and the heart it holds.
async fn first_page(core: &Core, kind: &str) -> bool {
    match kind {
        "artist" => core.artist("42").await.expect("the page").favorite,
        _ => core.album("501").await.expect("the page").favorite,
    }
}

/// A heart tapped on a CARD while its page is read for the very first time:
/// nothing is kept yet, the page still opens with the tap, landed or not.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_very_first_page_keeps_a_heart_tapped_on_its_card() {
    for (kind, id) in [("artist", "42"), ("album", "501")] {
        for taken_first in [true, false] {
            let (served, _other_dir, other) = testing::configured().await;
            let before = first_page(&other, kind).await;
            drop(served);

            let (server, _dir, core) = testing::configured().await;
            let core = Arc::new(core);
            let mut page = gate::hold(&server.base(), &format!("GET /api/{kind}/{id}"));
            let mut write = gate::hold(&server.base(), &format!("POST /api/favorite/{kind}"));
            let reading = {
                let (core, kind) = (Arc::clone(&core), kind.to_owned());
                tokio::spawn(async move { first_page(&core, &kind).await })
            };
            page.arrived().await;
            let tap = {
                let (core, kind, id) = (Arc::clone(&core), kind.to_owned(), id.to_owned());
                tokio::spawn(async move {
                    core.set_favorite(&kind, &id, !before, serde_json::json!({}))
                        .await
                })
            };
            write.arrived().await;
            let shown = if taken_first {
                write.release();
                tap.await.expect("no panic");
                page.release();
                reading.await.expect("no panic")
            } else {
                page.release();
                let shown = reading.await.expect("no panic");
                write.release();
                tap.await.expect("no panic");
                shown
            };
            assert_eq!(shown, !before, "{kind}, write taken first: {taken_first}");
            let kept = match kind {
                "artist" => core.cached_artist(id).expect("kept").favorite,
                _ => core.cached_album(id).expect("kept").favorite,
            };
            assert_eq!(kept, !before, "{kind}: the next visit");
        }
    }
}

/// The same tap, refused: the heart is the page's own word. The card did not
/// know it (it offered to follow somebody already followed).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_card_heart_leaves_the_first_page_its_word() {
    for refused_first in [true, false] {
        let (server, _dir, core) = testing::configured().await;
        let core = Arc::new(core);
        server.break_route(ROUTE, 500);
        let mut page = gate::hold(&server.base(), "GET /api/artist/42");
        let mut write = gate::hold(&server.base(), POST);
        let reading = {
            let core = Arc::clone(&core);
            tokio::spawn(async move { first_page(&core, "artist").await })
        };
        page.arrived().await;
        let refused = tap(&core, true).await;
        write.arrived().await;
        if refused_first {
            write.release();
            refused.await.expect("no panic");
            page.release();
            reading.await.expect("no panic");
        } else {
            page.release();
            reading.await.expect("no panic");
            write.release();
            refused.await.expect("no panic");
        }
        assert!(lit(&core), "refused first: {refused_first}");
    }
}

// -- a playlist the server is still importing ---------------------------------

const PENDING: &str = "/api/favorites/pending";
const WAITING: &str = r#"{"pending":[{"deezer_id":"908","title":"Nuit","state":"waiting"}]}"#;

#[derive(Default)]
struct Ends(std::sync::Mutex<Vec<(String, String, Option<String>)>>);

impl Ends {
    fn said(&self) -> Vec<(String, String, Option<String>)> {
        self.0.lock().unwrap().clone()
    }
}

impl super::HeartSink for Ends {
    fn import_ended(&self, id: &str, title: &str, error: Option<&str>) {
        self.0
            .lock()
            .unwrap()
            .push((id.to_owned(), title.to_owned(), error.map(str::to_owned)));
    }
}

/// The app in front, on a server that imports the playlist 908 first.
async fn importing() -> (EntityServer, testing::TempDir, Core, Arc<Ends>) {
    let (server, dir, core) = testing::configured().await;
    let ends = Arc::new(Ends::default());
    core.subscribe_hearts(Arc::clone(&ends) as Arc<dyn super::HeartSink>);
    core.set_foreground(true);
    server.answer("/api/favorite/playlist", r#"{"ok":true,"pending":true}"#);
    server.answer(PENDING, WAITING);
    (server, dir, core, ends)
}

async fn heart(core: &Core, on: bool) -> super::HeartState {
    core.set_favorite("playlist", "908", on, serde_json::json!({"title": "Nuit"}))
        .await
        .state
}

fn asked(server: &EntityServer) -> usize {
    let hits = server.hits();
    hits.iter().filter(|hit| hit.route() == PENDING).count()
}

async fn until(what: &str, done: impl Fn() -> bool) {
    for _ in 0..400 {
        if done() {
            return;
        }
        tokio::time::sleep(std::time::Duration::from_millis(25)).await;
    }
    panic!("never: {what}");
}

/// Long enough for three questions, had they not stopped.
async fn a_while() {
    tokio::time::sleep(std::time::Duration::from_millis(1500)).await;
}

#[test]
fn the_questions_are_further_and_further_apart() {
    let mut delay = std::time::Duration::from_secs(3);
    let mut seconds = Vec::new();
    for _ in 0..8 {
        seconds.push(delay.as_secs());
        delay = super::pending::later(delay);
    }
    assert_eq!(seconds, [3, 5, 8, 14, 25, 42, 60, 60]);
}

/// Nothing remembered, nothing asked; then asked until the server has it no
/// more, said once, and quiet again.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_pending_heart_is_followed_to_its_end() {
    let (server, _dir, core, ends) = importing().await;
    a_while().await;
    assert_eq!(asked(&server), 0, "nothing is waited for");

    assert_eq!(heart(&core, true).await, super::HeartState::Importing);
    until("two questions", || asked(&server) >= 2).await;
    assert!(core.heart_pending("908"));
    assert_eq!(ends.said(), []);

    server.answer(PENDING, r#"{"pending":[]}"#);
    until("its end", || !ends.said().is_empty()).await;
    assert_eq!(ends.said(), [("908".to_owned(), "Nuit".to_owned(), None)]);
    assert!(!core.heart_pending("908"));
    let last = asked(&server);
    a_while().await;
    assert_eq!(asked(&server), last, "nothing left to ask");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_failed_import_is_said_once_with_its_cause() {
    let (server, _dir, core, ends) = importing().await;
    heart(&core, true).await;
    server.answer(
        PENDING,
        r#"{"pending":[{"deezer_id":"908","title":null,"state":"failed","error":"Deezer ne répond pas"}]}"#,
    );
    until("its end", || !ends.said().is_empty()).await;
    a_while().await;
    let cause = Some("Deezer ne répond pas".to_owned());
    assert_eq!(ends.said(), [("908".to_owned(), "Nuit".to_owned(), cause)]);
    assert!(!core.heart_pending("908"));
}

/// The question left, then the heart was taken off and put again: its answer
/// (« nothing pending ») speaks of the first one.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_answer_older_than_a_tap_settles_nothing() {
    let (server, _dir, core, ends) = importing().await;
    server.answer(PENDING, r#"{"pending":[]}"#);
    let mut held = gate::hold(&server.base(), "GET /api/favorites/pending");
    heart(&core, true).await;
    held.arrived().await;
    heart(&core, false).await;
    heart(&core, true).await;
    server.answer(PENDING, WAITING);
    held.release();
    until("the next question", || asked(&server) >= 2).await;
    assert_eq!(ends.said(), []);
    assert!(core.heart_pending("908"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_heart_taken_back_is_not_asked_about() {
    let (server, _dir, core, ends) = importing().await;
    heart(&core, true).await;
    server.answer("/api/favorite/playlist", r#"{"ok":true}"#);
    heart(&core, false).await;
    a_while().await;
    assert_eq!((asked(&server), ends.said()), (0, vec![]));
}

/// Hidden or offline: no question. Back: they resume, the heart remembered.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn nothing_is_asked_in_the_background_or_offline() {
    use crate::core::NetworkState;
    let (server, _dir, core, _ends) = importing().await;
    heart(&core, true).await;
    core.set_foreground(false);
    a_while().await;
    assert_eq!(asked(&server), 0, "in the background");
    core.set_network(NetworkState::None);
    core.set_foreground(true);
    a_while().await;
    assert_eq!(asked(&server), 0, "offline");
    // As Kotlin's callback does: from a thread that knows no runtime.
    std::thread::scope(|scope| {
        scope.spawn(|| core.set_network(NetworkState::Wifi { metered: false }));
    });
    until("a question", || asked(&server) > 0).await;
}

/// « Se déconnecter » forgets them; a session the server ended does not.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_logout_forgets_and_an_expiry_remembers() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    let (server, _dir, core, _ends) = importing().await;
    heart(&core, true).await;
    core.set_me(None);
    a_while().await;
    assert_eq!(asked(&server), 0, "signed out");
    core.login("bench", "Bench1").await.expect("a session");
    until("a question", || asked(&server) > 0).await;

    let _ = core.logout().await;
    core.login("bench", "Bench1").await.expect("a session");
    assert!(!core.heart_pending("908"));
}

/// Signed out while a heart and a « je n'aime pas » wait their turn: neither
/// leaves with the next person's cookie, and the answers already on their way
/// mark nothing of theirs.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_tap_never_lands_under_the_next_account() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    let (server, _dir, core) = on_the_page().await;
    let mut held = gate::hold(&server.base(), POST);
    let mut muting = gate::hold(&server.base(), "POST /api/discover/mute");
    let first = tap(&core, false).await;
    held.arrived().await;
    let waiting = tap(&core, true).await;
    let mut mutes = Vec::new();
    for on in [true, false] {
        let core = Arc::clone(&core);
        let (tapped, started) = tokio::sync::oneshot::channel();
        mutes.push(tokio::spawn(async move {
            let mut call = Box::pin(core.set_artist_dislike("42", on, "Ascenseur", false));
            let first =
                std::future::poll_fn(|cx| std::task::Poll::Ready(call.as_mut().poll(cx))).await;
            let _ = tapped.send(());
            if first.is_pending() {
                let _ = call.await;
            }
        }));
        let _ = started.await;
    }
    muting.arrived().await;

    let _ = core.logout().await;
    core.login("other", "Bench1").await.expect("another person");
    held.release();
    muting.release();
    for task in [first, waiting].into_iter().chain(mutes) {
        task.await.expect("no panic");
    }
    assert_eq!(sent(&server), [false], "the heart that waited stayed");
    let mutes: Vec<_> = server.hits();
    let mutes = mutes.iter().filter(|h| h.route() == "/api/discover/mute");
    assert_eq!(mutes.count(), 1, "the dislike that waited stayed");
    assert!(!core.artist_disliked(&["42"]).unwrap_or(false));
}
