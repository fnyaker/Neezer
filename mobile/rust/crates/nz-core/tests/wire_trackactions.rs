//! **The track menu and the card menus: the phone sends what the web sends.**
//! Each test runs the core calls the Kotlin model makes for one action
//! (`mobile/android/feature/trackactions/.../TrackActionsModel.kt`, cited by
//! function), against the real server, and asserts the server's own log equals
//! the web app's recording of the same action
//! (`webapp/test/wire/contracts/trackactions/*.json`, made by
//! `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/trackactions.mjs`). Inventory:
//! `docs/parity/06-track-actions.md` (the row numbers below).
//!
//! Every test starts where the recorder starts: signed in, the starred ids read
//! once (`NzLikes.refresh` at sign-in, the SPA's boot `loadFavorites`), the list
//! of playlists read and its offline warm over, then « Playlist 1 »'s page open
//! (`PlaylistModel.load`) — the screen whose first row's ⋯ every action opens.
//! Opening the menu itself is `Core::actor` + `Core::track_menu`: no request.

mod common;

use std::path::PathBuf;
use std::time::Duration;

use common::Bench;
use nz_core::actions::{MenuContext, MutationReport};
use nz_core::core::Core;

/// `PlaylistModel.RECOMMENDATIONS`, the SPA's `limit=12`.
const RECOMMENDATIONS: u32 = 12;

/// `TrackActionsModel.WATCH_BEAT_MS`: the first status read of a server job
/// comes one beat after the write (`replace.js#followJobToEnd` → `later(every)`),
/// then one per beat while it runs. The model's own timer, reproduced.
const WATCH_BEAT: Duration = Duration::from_millis(1000);

/// The recorder's state before an action (`run.mjs`), with « Playlist 1 »'s
/// page open. `playlists` is the size of bench's list on this seed.
async fn on_the_page(bench: &Bench, playlists: usize) -> (Core, PathBuf, nz_core::playlist::Data) {
    let (core, dir) = bench.device("bench", "phone").await;
    // `NzLikes.refresh` (NzLikes.kt): the starred ids, once a session exists.
    core.favorite_ids().await.expect("the starred ids");
    let from = bench.wire_mark();
    let tree = core
        .library_playlists()
        .await
        .expect("the list of playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    assert_eq!(ids.len(), playlists, "the seed's playlists");
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    let id = bench.small_playlist();
    let _ = core.cached_playlist(&id);
    let page = core.playlist(&id).await.expect("the playlist page");
    core.playlist_recommendations(&id, RECOMMENDATIONS)
        .await
        .expect("its suggestions");
    (core, dir, page)
}

/// `TrackActionsModel.open` (the ⋯): `service.actor()` and `service.menu(…)` —
/// built in the core, no request.
fn open_menu(core: &Core, row: &nz_core::lists::Row) {
    let actor = core.actor();
    let ctx = MenuContext {
        admin: actor.admin,
        can_keep: true,
        last_playlist: actor.last_playlist,
        ..MenuContext::default()
    };
    assert!(
        !core.track_menu(row, &ctx).is_empty(),
        "the menu has entries"
    );
}

/// `TrackActionsModel.watchJob`: one beat, then a status read per beat until
/// the job is over.
async fn watch(core: &Core, report: MutationReport) -> MutationReport {
    let job = report.job.clone().expect("the write answered a job");
    loop {
        tokio::time::sleep(WATCH_BEAT).await;
        let status = core.replace_status(&job).await.expect("the job's status");
        if !status.running {
            return status;
        }
    }
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// [5] ⋯ → « Ajouter aux favoris » (or « Retirer des favoris »):
/// `TrackActionsModel.setFavorite` → `service.like/unlike` → ONE
/// `POST /favorite {id, on}`, nothing re-read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_heart_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let liked = core.is_track_liked(&[row.key.as_str()]);
    core.set_track_favorite(&row.key, !liked)
        .await
        .expect("the heart moved");
    bench.assert_wire(mark, "trackactions/favorite");
    done(core, dir);
}

/// [6] ⋯ → « Je n'aime pas »: `TrackActionsModel.setDislike(true)` → ONE
/// `POST /dislike {id, on}`. Nothing plays here, so nothing is skipped.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_dislike_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    core.set_track_dislike(&row.key, true)
        .await
        .expect("disliked");
    bench.assert_wire(mark, "trackactions/dislike");
    done(core, dir);
}

/// [7] The dislike's toast → « Annuler »: `TrackActionsModel.undoDislike` →
/// ONE `POST /dislike {id, on:false}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_dislike_undone_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_menu(&core, &row);
    core.set_track_dislike(&row.key, true)
        .await
        .expect("disliked");

    let mark = bench.wire_mark();
    core.set_track_dislike(&row.key, false)
        .await
        .expect("undone");
    bench.assert_wire(mark, "trackactions/dislike-undo");
    done(core, dir);
}

/// [10] ⋯ → « Ajouter à une playlist… »: `TrackActionsModel.openPicker` →
/// `cachedPlaylists()` then `playlists()` — the list this process holds,
/// 0 requests (the SPA's store).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_picker_opens_without_a_request_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let _ = core.cached_menu_playlists();
    let choices = core.menu_playlists().await.expect("the picker's list");
    assert_eq!(choices.len(), 2);
    bench.assert_wire(mark, "trackactions/picker-open");
    done(core, dir);
}

/// [9] The one-tap « Ajouter à « Playlist 0 … » » the menu offers after a
/// title went there: `TrackActionsModel.addToPlaylist(last.id, last.title)` →
/// `POST /playlist/<id>/tracks {tracks}`, then the core's debounced
/// `GET /me/playlists`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_one_tap_add_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    // The setup's picker tick, as the recorder's.
    let choices = core.menu_playlists().await.expect("the picker's list");
    let big = choices
        .iter()
        .find(|choice| choice.id == bench.big_playlist())
        .expect("« Playlist 0 » is a target");
    core.add_to_playlist(&big.id, &big.title, &[page.rows[0].key.clone()])
        .await
        .expect("added once");
    core.playlists_settled().await;
    let row = page.rows[1].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let last = core.actor().last_playlist.expect("the menu's shortcut");
    assert_eq!(last.id, bench.big_playlist());
    core.add_to_playlist(&last.id, &last.title, std::slice::from_ref(&row.key))
        .await
        .expect("added in one tap");
    bench.assert_wire(mark, "trackactions/add-to-last");
    done(core, dir);
}

/// [11] The picker's « Nouvelle playlist » → « Créer et ajouter »:
/// `TrackActionsModel.createPlaylist` → `POST /playlists {title, tracks, folder}`,
/// then the debounced refresh.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_made_from_the_picker_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let _ = core.cached_menu_playlists();
    core.menu_playlists().await.expect("the picker's list");
    let made = core
        .create_playlist("Contrat", std::slice::from_ref(&row.key))
        .await
        .expect("created");
    assert_eq!(made.title, "Contrat");
    bench.assert_wire(mark, "trackactions/picker-create");
    assert_eq!(
        core.actor().last_playlist.map(|last| last.id),
        Some(made.id),
        "a playlist made WITH a title is the next one-tap target"
    );
    done(core, dir);
}

/// [12] The queue's « Enregistrer en playlist » → a name → OK:
/// `TrackActionsModel.openQueueSave(keys)` then `saveQueue` →
/// `service.createPlaylist(name, keys)` — the queue's keys IN ORDER (here the
/// playlist, which the recorder played then paused), ONE `POST /playlists`,
/// then the debounced refresh. The player's own requests are not this row's
/// (the contract ignores them; nothing plays on this side).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn saving_the_queue_sends_what_the_web_sends() {
    let bench = Bench::start(&["--audio-all", "--audio-all-seconds", "600"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let queue: Vec<String> = page.rows.iter().map(|row| row.key.clone()).collect();
    assert!(queue.len() > 1, "a queue of several titles");

    let mark = bench.wire_mark();
    let _ = core.cached_menu_playlists();
    core.menu_playlists().await.expect("the picker's list");
    let made = core
        .create_playlist("Ma file", &queue)
        .await
        .expect("saved");
    bench.assert_wire(mark, "trackactions/queue-save");
    let saved = core.playlist(&made.id).await.expect("the new playlist");
    let order: Vec<String> = saved.rows.iter().map(|row| row.key.clone()).collect();
    assert_eq!(order, queue, "the queue's titles, in its order");
    done(core, dir);
}

/// [15] ⋯ → « Remplacer le titre… » → « Remplacer »:
/// `TrackActionsModel.openReplace` (`loadCandidates`: ONE
/// `GET /replace/candidates/<ref>`), then `commitReplace`: `POST /replace
/// {from, to}` (`to` = the candidate's row UUID), the hearts re-read, the
/// list's debounced refresh, the job's status one beat later, and the list's
/// refresh again once the job is over.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_replacement_sends_what_the_web_sends() {
    let bench = Bench::start(&["--lost-upload"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    let lost = &bench.ids["lost"];
    assert_eq!(
        nz_core::actions::reference_of(&row.key),
        lost["id"].as_str().expect("the lost upload's id"),
        "the first row is the lost upload"
    );

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let answer = core
        .replace_candidates(&row.key, "", false)
        .await
        .expect("the candidates");
    let twin = answer
        .candidates
        .first()
        .expect("the archived twin is a stand-in")
        .clone();
    assert_eq!(
        twin.id,
        lost["twin"].as_str().expect("the twin's id"),
        "`to` is the candidate's row UUID (`trackRef`), not its Deezer id"
    );
    let started = core.replace(&row.key, &twin.id).await.expect("accepted");
    let report = watch(&core, started).await;
    assert!(report.ok, "the server's job swapped the title: {report:?}");
    bench.assert_wire(mark, "trackactions/replace");
    done(core, dir);
}

/// [18] ⋯ → « Remplacer le titre… » → « Supprimer ce titre » twice:
/// `TrackActionsModel.deleteTarget` → `DELETE /track/<ref>` (no body), then the
/// same refreshes and job following as a replacement.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_deletion_sends_what_the_web_sends() {
    let bench = Bench::start(&["--lost-upload"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    core.replace_candidates(&row.key, "", false)
        .await
        .expect("the candidates");
    let started = core.delete_track(&row.key).await.expect("deleted");
    let report = watch(&core, started).await;
    assert!(report.ok, "the server's job removed the title: {report:?}");
    bench.assert_wire(mark, "trackactions/delete");
    done(core, dir);
}

/// [42] A playlist card from Deezer → « Ajouter aux favoris »:
/// `EntityMenuRunner.run(Favorite)` → `NzEntityActionsPort.favorite` →
/// `Screens.setEntityFavorite("playlist", …)` → ONE
/// `POST /favorite/playlist {title, id, on}`. The old core refused the kind.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_cards_heart_sends_what_the_web_sends() {
    let bench = Bench::start(&["--deezer-playlist"]);
    let (core, dir) = bench.device("bench", "phone").await;
    core.favorite_ids().await.expect("the starred ids");
    let from = bench.wire_mark();
    let tree = core.library_playlists().await.expect("the list");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    let card = tree
        .playlists
        .iter()
        .find(|card| card.id == bench.small_playlist())
        .expect("« Playlist 1 »'s card")
        .clone();

    let mark = bench.wire_mark();
    let meta = Core::favorite_meta("playlist", &card.title, None, None);
    core.set_favorite("playlist", &card.id, true, meta)
        .await
        .expect("starred");
    bench.assert_wire(mark, "trackactions/entity-favorite-playlist");
    done(core, dir);
}
