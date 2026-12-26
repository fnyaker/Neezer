//! **The person's own playlists: the phone sends what the web sends.** Each test
//! runs the core calls a native screen makes for one action, against the real
//! server, and asserts the server's own log of the requests equals the web app's
//! recording of the same action (`webapp/test/wire/contracts/playlists/*.json`,
//! made by `webapp/test/wire/run.mjs` from the real SPA). The web is the
//! reference: a difference here is a native bug, or a web one to fix on both.
//!
//! Every test starts where the recorder starts (`run.mjs`): signed in, the list
//! of playlists read once, and the offline warm that read triggers OVER — the
//! SPA's `warmPlaylists` and the core's (`library/life.rs`) both read each
//! listed page once, `X-NS-Background`, ten seconds after the list arrived. That
//! is why a page opened afterwards revalidates (`If-None-Match`).
//!
//! The calls after `wire_mark` are the Kotlin screen model's, in its order, each
//! cited by `file:line` (`mobile/android/feature/...`). Calls that send nothing
//! (a disk copy, a memory move) are kept: they are what the screen does, and a
//! request they started sending would show here.

mod common;

use std::path::PathBuf;

use common::Bench;
use nz_core::core::Core;
use nz_core::library::LibraryTree;

/// `PlaylistModel.RECOMMENDATIONS` (PlaylistModel.kt:1313), the SPA's `limit=12`.
const RECOMMENDATIONS: u32 = 12;

/// The recorder's state before an action: a phone signed in as `bench`, its
/// list of playlists read once (the shell's first Library read), and the warm
/// that read set off finished — waited on the wire log, not on a clock.
async fn warmed(bench: &Bench) -> (Core, PathBuf, LibraryTree) {
    warmed_with(bench, 2).await
}

/// [`warmed`] on a seed with `playlists` in bench's list (`--member-playlist`
/// adds one it is only a member of).
async fn warmed_with(bench: &Bench, playlists: usize) -> (Core, PathBuf, LibraryTree) {
    let (core, dir) = bench.device("bench", "phone").await;
    bench.warm_at_once(&core);
    let from = bench.wire_mark();
    let tree = core
        .library_playlists()
        .await
        .expect("the list of playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    assert_eq!(ids.len(), playlists, "the seed's playlists");
    bench.wait_warm(from, &ids);
    // Nothing of the boot is left armed (no write happened, nothing to refresh).
    core.playlists_settled().await;
    (core, dir, tree)
}

/// `LibraryModel.load(LibraryLeaf.Playlists)` (LibraryModel.kt:451): the folder
/// probe (`probeFolders`, :731 — one `OPTIONS`, native-only, row 36) and the leaf
/// (`loadTree`, :691-704: the copy, then `service.tree()`).
async fn open_library(core: &Core) -> LibraryTree {
    let _ = core.folders_supported().await;
    let _ = core.cached_library_playlists();
    core.library_playlists().await.expect("the Playlists leaf")
}

/// `PlaylistModel.load()` (PlaylistModel.kt:234-262): the copy, the fresh page,
/// then `loadRecommendations()` (:690-698) once the fresh page is painted; and
/// the page's folder model (`PlaylistFolders.start`, PlaylistFolders.kt:155:
/// the tree from the device).
async fn open_playlist(core: &Core, id: &str) -> nz_core::playlist::Data {
    let _ = core.cached_playlist(id);
    let page = core.playlist(id).await.expect("the playlist page");
    core.playlist_recommendations(id, RECOMMENDATIONS)
        .await
        .expect("its suggestions");
    let _ = core.cached_library_playlists();
    page
}

/// `ExportFlow.loadLink` (ExportFlow.kt:339-343): the « Lien public » tab reads
/// the link.
async fn open_link_tab(core: &Core, id: &str) {
    let _ = core.playlist_share(id).await.expect("the link tab");
}

fn folder_id(tree: &LibraryTree, title: &str) -> String {
    tree.folders
        .iter()
        .find(|folder| folder.title == title)
        .unwrap_or_else(|| panic!("the folder « {title} » is in the tree"))
        .id
        .clone()
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// [9] « Nouvelle playlist » — the request the SPA's `createPlaylistFrom` sends,
/// then `invalidatePlaylists()`'s refetch 600 ms later: here the core's own
/// debounced refresh (`library/life.rs`), nobody reads the list.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn create_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;

    let mark = bench.wire_mark();
    core.create_playlist("Contrat", &[]).await.expect("created");
    bench.assert_wire(mark, "playlists/create");
    done(core, dir);
}

/// [9] The same, as `LibraryModel.newPlaylist` (LibraryModel.kt:751-758) does it:
/// `createPlaylist` then `service.tree()` AT ONCE. The read IS the refresh the
/// write armed (the timer is cancelled): still ONE `GET /me/playlists`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn create_then_the_library_read_is_still_one_get() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;

    let mark = bench.wire_mark();
    core.create_playlist("Contrat", &[]).await.expect("created");
    let tree = core.library_playlists().await.expect("the tree re-read");
    assert!(tree.playlists.iter().any(|card| card.title == "Contrat"));
    bench.assert_wire(mark, "playlists/create");
    done(core, dir);
}

/// [5] A card of the Library → the playlist page: the page (revalidated: the
/// warm read it), then its suggestions.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn open_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;

    let mark = bench.wire_mark();
    open_playlist(&core, &bench.small_playlist()).await;
    bench.assert_wire(mark, "playlists/open");
    done(core, dir);
}

/// [14] A title's ⋯ → « Ajouter à une playlist… » → tick « Playlist 0 »:
/// `TrackActionsModel.openPicker` → `readPicker(withCopy = true)`
/// (TrackActionsModel.kt:525-563: the copy, then `service.playlists()`), then
/// `addToPlaylist` (:608-619). The picker reads the list in memory (the SPA's
/// store): 0 requests, and asks once which lists hold the title; the add carries
/// no `version`; its refresh follows.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn add_track_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let page = open_playlist(&core, &bench.small_playlist()).await;
    let key = page.rows[0].key.clone();

    let mark = bench.wire_mark();
    let _ = core.cached_menu_playlists();
    let choices = core.menu_playlists().await.expect("the picker's list");
    let target = choices
        .iter()
        .find(|choice| choice.id == bench.big_playlist())
        .expect("« Playlist 0 » is a target");
    core.playlists_holding(&key)
        .await
        .expect("the yellow boxes");
    core.add_to_playlist(&target.id, &target.title, &[key])
        .await
        .expect("added");
    bench.assert_wire(mark, "playlists/add-track");
    done(core, dir);
}

/// [17] ⋯ → « Renommer » → « Enregistrer »: `PlaylistModel.saveMeta`
/// (PlaylistModel.kt:439-467): `freshen` reads nothing (no other screen moved
/// the list), then `service.edit(id, title, description)` — both fields, trimmed.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn rename_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    let write = core
        .playlist_edit(
            &id,
            Some("Renommée".to_owned()),
            Some(page.meta.description.trim().to_owned()),
        )
        .await
        .expect("renamed");
    assert!(write.conflict.is_none());
    bench.assert_wire(mark, "playlists/rename");
    done(core, dir);
}

/// [18] Edit mode, « Descendre le titre » on the first row: `PlaylistModel.move`
/// (PlaylistModel.kt:551-571: the rows move in memory) → `armOrderSave` (:580,
/// 400 ms, no request meanwhile) → `saveOrder` (:594). No list refresh follows a
/// reorder, on either side.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn reorder_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    core.playlist_move(&id, 0, 1).expect("the instant move");
    let order = core.playlist_save_order(&id).await.expect("saved");
    assert!(order.conflict.is_none());
    bench.assert_wire(mark, "playlists/reorder");
    done(core, dir);
}

/// [19] Edit mode, « Retirer de la playlist » on the first row:
/// `PlaylistModel.removeAt` (PlaylistModel.kt:619-640): `cut` in memory, then
/// `saveCut` — and the list's refresh.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn remove_track_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let write = core.playlist_save_cut(&id, &[0]).await.expect("removed");
    assert!(write.conflict.is_none());
    bench.assert_wire(mark, "playlists/remove-track");
    done(core, dir);
}

/// « Retirer de la playlist » from a title's own menu, then « Annuler »:
/// `PlaylistModel.removeAt` then `putBack` — the title goes back to its place.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_removal_undone_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    let before: Vec<String> = page.rows.iter().map(|row| row.id.clone()).collect();

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[2]).expect("the instant cut");
    core.playlist_save_cut(&id, &[2]).await.expect("removed");
    core.playlist_put(&id, &[page.rows[2].clone()], Some(2))
        .expect("the instant half");
    let write = core.playlist_save_append(&id).await.expect("put back");
    assert!(write.conflict.is_none());
    bench.assert_wire(mark, "playlists/remove-undone");
    let kept: Vec<String> = write.data.rows.iter().map(|row| row.id.clone()).collect();
    assert_eq!(kept, before, "this device");
    let there = core.playlist(&id).await.expect("read again");
    let there: Vec<String> = there.rows.iter().map(|row| row.id.clone()).collect();
    assert_eq!(there, before, "the server");
    done(core, dir);
}

/// « Mélanger l'ordre des titres », then « Annuler »: `PlaylistModel.shuffleOrder`
/// and `unshuffle`. One request each, the server's order on the screen.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_shuffled_order_and_its_undo_send_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    let ids = |rows: &nz_core::playlist::Rows| -> Vec<String> {
        rows.iter().map(|row| row.id.clone()).collect()
    };
    let before = ids(&page.rows);

    let mark = bench.wire_mark();
    let drawn = core.playlist_shuffle(&id, None).await.expect("shuffled");
    let undone = core
        .playlist_shuffle(&id, drawn.undo)
        .await
        .expect("undone");
    bench.assert_wire(mark, "playlists/shuffle-order");
    assert_ne!(ids(&drawn.order.rows), before);
    assert_eq!(ids(&undone.order.rows), before, "the exact order back");
    core.playlist_shuffle(&id, None).await.expect("shuffled");
    let here = ids(&core.playlist_rows(&id).expect("open"));
    let there = core.playlist(&id).await.expect("read again");
    assert_eq!(ids(&there.rows), here, "the server's own order");
    done(core, dir);
}

/// The title « Ajouter des titres » looks for: the first of « Playlist 1 » that
/// « Playlist 0 » lacks, read by another client — the web action's own rule
/// (`webapp/test/wire/actions/playlists.mjs`, `add-tracks-sheet`).
async fn title_to_add(bench: &Bench) -> String {
    let api = common::raw_client(bench, "bench").await;
    let held: Vec<_> = api
        .playlist(&bench.big_playlist())
        .await
        .expect("Playlist 0")
        .tracks
        .into_iter()
        .map(|track| track.deezer_id)
        .collect();
    api.playlist(&bench.small_playlist())
        .await
        .expect("Playlist 1")
        .tracks
        .into_iter()
        .find(|track| !held.contains(&track.deezer_id))
        .expect("a title Playlist 0 lacks")
        .title
}

/// [15] « Ajouter des titres » on « Playlist 0 », a title it lacks typed, its
/// row tapped: `PlaylistModel.openAddTracks` (the page's keys from memory, 0
/// requests), `onAddTerm` → 280 ms → `searchTracks` (`Screens.search`, library
/// scope, no fallback), then `addFromSheet` → `addTracks`: the instant append
/// and ONE `POST …/tracks {tracks, version}` for THAT title, and the list's
/// refresh. The old sheet gathered the picks behind « Ajouter » (one POST for
/// all of them); the web adds at each tap, and so does the phone now.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn each_tap_in_the_add_sheet_is_one_post_like_the_web() {
    let bench = Bench::start(&["--audio-all"]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.big_playlist();
    let page = open_playlist(&core, &id).await;
    let term = title_to_add(&bench).await;

    let mark = bench.wire_mark();
    let held: Vec<String> = core
        .playlist_rows(&id)
        .expect("the open page")
        .iter()
        .map(|row| row.key.clone())
        .collect();
    assert_eq!(held.len(), page.rows.len());
    let found = core
        .search_whole(&term, false)
        .await
        .expect("the sheet's search");
    let row = found
        .tracks
        .iter()
        .find(|row| row.title == term && !held.contains(&row.key))
        .cloned()
        .unwrap_or_else(|| panic!("« {term} » is among the hits"));
    core.playlist_append(&id, &[row]).expect("the instant add");
    let write = core.playlist_save_append(&id).await.expect("added");
    assert!(write.conflict.is_none());
    bench.assert_wire(mark, "playlists/add-tracks-sheet");
    done(core, dir);
}

/// [19] Edit mode, « Descendre le titre » then, inside the 400 ms debounce,
/// « Retirer de la playlist » on the new first row: `PlaylistModel.move` (the
/// rows move in memory, `armOrderSave`), then `removeAt` (the core's `cut`
/// takes the unsent order with it, `saveCut`), then the armed `saveOrder` if it
/// still fires (nothing left to send). The web sends the PUT FIRST
/// (`queueOrder()` in `removeAt`): the server resolves the index against its
/// own order. The old core sent the DELETE alone, then the PUT 400 ms later,
/// and the server removed the title the person had NOT tapped.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_remove_during_a_reorder_sends_the_order_first_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    let before: Vec<String> = page.rows.iter().map(|row| row.id.clone()).collect();

    let mark = bench.wire_mark();
    core.playlist_move(&id, 0, 1).expect("the instant move");
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let write = core.playlist_save_cut(&id, &[0]).await.expect("removed");
    assert!(write.conflict.is_none());
    let order = core
        .playlist_save_order(&id)
        .await
        .expect("the armed order");
    assert!(order.conflict.is_none());
    bench.assert_wire(mark, "playlists/reorder-then-remove");

    // The server's list: the second title (the one moved up and tapped) is gone.
    let after: Vec<String> = core
        .playlist(&id)
        .await
        .expect("re-read")
        .rows
        .iter()
        .map(|row| row.id.clone())
        .collect();
    let mut want = before.clone();
    want.remove(1);
    assert_eq!(after, want, "the title the person removed is the one gone");
    done(core, dir);
}

/// [20] ⋯ → « Supprimer la playlist » → confirm: `PlaylistModel.delete`
/// (PlaylistModel.kt:913-923) → `service.delete` — no body — and the list's
/// refresh. (The SPA's Library mount reads after it are the « open the
/// Library » contract's, ignored by this one.)
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn delete_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    core.playlist_delete(&id).await.expect("deleted");
    bench.assert_wire(mark, "playlists/delete");
    done(core, dir);
}

/// [28] Bibliothèque → « Nouveau dossier »: `LibraryModel.submitFolderSheet`
/// (LibraryModel.kt:800-817) → `service.createFolder(title)` — the id is the
/// client's own, the tree the one in memory (no re-read).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn folder_create_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;

    let mark = bench.wire_mark();
    let tree = core.create_folder("Rangement").await.expect("created");
    folder_id(&tree, "Rangement");
    bench.assert_wire(mark, "playlists/folder-create");
    done(core, dir);
}

/// [29] A folder's ⋯ → « Renommer le dossier »: `submitFolderSheet`
/// (LibraryModel.kt:815) → `service.renameFolder(id, title)`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn folder_rename_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    let tree = core.create_folder("Rangement").await.expect("created");
    let folder = folder_id(&tree, "Rangement");

    let mark = bench.wire_mark();
    core.rename_folder(&folder, "Classement")
        .await
        .expect("renamed");
    bench.assert_wire(mark, "playlists/folder-rename");
    done(core, dir);
}

/// [30] A folder's ⋯ → « Supprimer le dossier »: `LibraryModel.deleteFolder`
/// (LibraryModel.kt:844-851) — no body.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn folder_delete_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    let tree = core.create_folder("Rangement").await.expect("created");
    let folder = folder_id(&tree, "Rangement");

    let mark = bench.wire_mark();
    core.delete_folder(&folder).await.expect("deleted");
    bench.assert_wire(mark, "playlists/folder-delete");
    done(core, dir);
}

/// [10] A folder's ⋯ → « Nouvelle playlist ici » → a name → « Créer »:
/// `LibraryModel.newPlaylistIn` → `service.createPlaylistIn(title, folder)` →
/// `Core::create_playlist_in` (ONE `POST /playlists {title, tracks, folder}`,
/// the card upserted, the refetch armed), then the shell opens the new page
/// (`PlaylistModel.load`) — and the list's debounced refetch lands after it,
/// as the SPA's does.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_made_in_a_folder_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    let tree = core.create_folder("Rangement").await.expect("created");
    let folder = folder_id(&tree, "Rangement");

    let mark = bench.wire_mark();
    let (id, tree) = core
        .create_playlist_in("Dans le dossier", Some(&folder))
        .await
        .expect("created in the folder");
    assert!(
        tree.container(Some(&folder))
            .iter()
            .any(|card| card.id == id),
        "the card is in the folder before any read"
    );
    open_playlist(&core, &id).await;
    bench.assert_wire(mark, "playlists/folder-new-playlist");
    let tree = core.library_playlists().await.expect("the list");
    assert!(
        tree.container(Some(&folder))
            .iter()
            .any(|card| card.id == id),
        "the server placed it in the folder too"
    );
    done(core, dir);
}

/// [31] A folder holding « Playlist 1 », deleted; then the toast's « Annuler »:
/// `LibraryModel.restoreFolder` → `service.restoreFolder(id, title, order)` →
/// `Core::restore_folder` — `POST /playlist-folders {id, title}` with the same
/// id, then ONE `PUT <id>/order {playlists}` with the order the `DELETE`
/// answered. No read: the tree is patched.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_folder_undo_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    let tree = core.create_folder("Rangement").await.expect("created");
    let folder = folder_id(&tree, "Rangement");
    let id = bench.small_playlist();
    core.move_playlist_to(&id, Some(&folder))
        .await
        .expect("moved");
    let deleted = core.delete_folder(&folder).await.expect("deleted");
    assert_eq!(
        deleted.playlists,
        std::slice::from_ref(&id),
        "the order the server answered"
    );

    let mark = bench.wire_mark();
    let tree = core
        .restore_folder(&deleted.id, &deleted.title, &deleted.playlists)
        .await
        .expect("restored");
    assert_eq!(tree.container(Some(&folder)).len(), 1);
    bench.assert_wire(mark, "playlists/folder-restore");
    let tree = core.library_playlists().await.expect("the list");
    assert!(
        tree.container(Some(&folder))
            .iter()
            .any(|card| card.id == id),
        "the server holds it back in the folder"
    );
    done(core, dir);
}

/// [32] Two folders; the first one's ⋯ → « Déplacer le dossier vers le bas »:
/// `LibraryModel.moveFolder(id, +1)` (LibraryModel.kt:870) →
/// `writeFolderOrder` (:977-986) → `service.reorderFolders(ids)`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn folder_reorder_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    core.create_folder("Premier").await.expect("created");
    let tree = core.create_folder("Second").await.expect("created");
    let ids = vec![folder_id(&tree, "Second"), folder_id(&tree, "Premier")];

    let mark = bench.wire_mark();
    let tree = core.reorder_folders(&ids).await.expect("reordered");
    assert_eq!(tree.folders[0].title, "Second");
    bench.assert_wire(mark, "playlists/folder-reorder");
    done(core, dir);
}

/// [34] A folder made in the Library, then the playlist page's ⋯ →
/// « Déplacer vers un dossier… » → the folder: `PlaylistFolderModel.openMove`
/// (PlaylistFolders.kt:180 → `refresh`, :163-168: `service.tree()`, the list in
/// memory: 0 requests, as the SPA's sheet reads its store) → `choose` → `move`
/// (:209-214).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_to_folder_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    let tree = core.create_folder("Rangement").await.expect("created");
    let folder = folder_id(&tree, "Rangement");
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    let tree = core.library_playlists().await.expect("the sheet's tree");
    assert!(tree.folder(&folder).is_some());
    let tree = core
        .move_playlist_to(&id, Some(&folder))
        .await
        .expect("moved");
    assert_eq!(tree.container(Some(&folder)).len(), 1);
    bench.assert_wire(mark, "playlists/move-to-folder");
    done(core, dir);
}

/// [42] ⋯ → « Exporter » → « Lien public » → « Créer un lien public »:
/// `ExportFlow.createLink` (ExportFlow.kt:354-360) — the body is `{}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn share_create_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;
    open_link_tab(&core, &id).await;

    let mark = bench.wire_mark();
    core.playlist_create_share(&id, None).await.expect("a link");
    bench.assert_wire(mark, "playlists/share-create");
    done(core, dir);
}

/// [42] The same tab with a link → « Révoquer le lien » → confirm:
/// `ExportFlow.revokeLink` (ExportFlow.kt:385-391) — no body.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn share_revoke_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;
    open_link_tab(&core, &id).await;
    core.playlist_create_share(&id, None).await.expect("a link");

    let mark = bench.wire_mark();
    core.playlist_revoke_share(&id).await.expect("revoked");
    bench.assert_wire(mark, "playlists/share-revoke");
    done(core, dir);
}

// -- a refused write, by cause (row 25, `Playlist.svelte#failed`) -------------
//
// The server's answer is forced by the bench's fault file (`tools/wirelog.py`,
// `perf_api.py --fault-file`, test-only): the SAME rule the web recording used,
// on the same route, so both sides meet the same refusal.

/// [25] A remove the server answers `503` (after doing it — the worst case:
/// the client cannot know): the rows go back to the confirmed list and the page
/// is read ONCE (`refusalPlan` → `resyncOnce("content")`), never replayed.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_remove_rereads_the_page_once_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    bench.fault("DELETE", &format!("/api/playlist/{id}/tracks"), 503, true);

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let refused = core.playlist_save_cut(&id, &[0]).await;
    assert!(refused.is_err(), "a 503 is a refusal: {refused:?}");
    bench.assert_wire(mark, "playlists/remove-refused");
    // The re-read is the server's truth: it DID remove the title.
    let rows = core.playlist_rows(&id).expect("still open");
    assert_eq!(rows.len(), page.rows.len() - 1);
    done(core, dir);
}

/// [25] A remove the server refuses `403` (the person lost the right to edit):
/// the rows go back and the MEMBERS are read once (`onForbidden`), the page is
/// not.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_forbidden_remove_rereads_the_members_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    bench.fault("DELETE", &format!("/api/playlist/{id}/tracks"), 403, false);

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let refused = core.playlist_save_cut(&id, &[0]).await;
    assert!(refused.is_err(), "a 403 is a refusal: {refused:?}");
    bench.assert_wire(mark, "playlists/remove-forbidden");
    let rows = core.playlist_rows(&id).expect("still open");
    assert_eq!(rows.len(), page.rows.len(), "the cut was rolled back");
    done(core, dir);
}

/// [25] A remove on a playlist another device deleted: `404` → the playlist
/// goes from the device's list and the list is refreshed ONCE, debounced
/// (`markGone` → `removePlaylistLocal` + `invalidatePlaylists()`); the page
/// itself is not re-read (it is gone).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_remove_on_a_deleted_playlist_drops_it_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;
    let other = common::raw_client(&bench, "bench").await;
    other
        .delete_playlist(&id, None)
        .await
        .expect("deleted elsewhere");

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let refused = core.playlist_save_cut(&id, &[0]).await;
    assert!(refused.is_err(), "a 404 is a refusal: {refused:?}");
    bench.assert_wire(mark, "playlists/remove-gone");
    let tree = core.cached_library_playlists().expect("the list");
    assert!(
        tree.playlists.iter().all(|card| card.id != id),
        "the deleted playlist left the device's list"
    );
    done(core, dir);
}

/// [25] A remove with no link: the rows go back at once and NOTHING is sent
/// (`onNetworkError`: « Hors ligne : la modification n'a pas été enregistrée. »).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_offline_remove_sends_nothing_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    core.set_network(nz_core::core::NetworkState::None);

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let refused = core.playlist_save_cut(&id, &[0]).await;
    assert!(
        matches!(refused, Err(nz_core::core::CoreError::Offline)),
        "{refused:?}"
    );
    bench.assert_wire(mark, "playlists/remove-offline");
    let rows = core.playlist_rows(&id).expect("still open");
    assert_eq!(rows.len(), page.rows.len(), "the cut was rolled back");
    done(core, dir);
}

/// [24] A remove after another device changed the playlist: `409` → the queue
/// is dropped and the page read ONCE (`onConflict`), the remove never replayed.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_conflicting_remove_rereads_once_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;
    let other = common::raw_client(&bench, "bench").await;
    other
        .edit_playlist(
            &id,
            &serde_json::json!({ "description": "Changée ailleurs" }),
            None,
        )
        .await
        .expect("edited elsewhere");

    let mark = bench.wire_mark();
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    let write = core.playlist_save_cut(&id, &[0]).await.expect("answered");
    assert!(write.conflict.is_some(), "a stale remove is a conflict");
    bench.assert_wire(mark, "playlists/remove-conflict");
    done(core, dir);
}

/// [26] The page opens from its kept copy, one version behind, and the person
/// renames it while the fresh copy is still on its way. The rename WAITS for
/// that copy and carries its version (`enqueue` awaits `readyPromise`): one
/// `GET`, one `PATCH`, the list's refresh — and no `409`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_rename_before_the_fresh_copy_waits_for_it_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    let page = open_playlist(&core, &id).await;
    open_library(&core).await;
    let other = common::raw_client(&bench, "bench").await;
    other
        .edit_playlist(
            &id,
            &serde_json::json!({ "description": "Changée ailleurs" }),
            None,
        )
        .await
        .expect("edited elsewhere");

    let mark = bench.wire_mark();
    // `PlaylistModel.load`: the kept copy is drawn, the fresh read leaves;
    // « Renommer » → « Enregistrer » is pressed before it answers.
    let _ = core.cached_playlist(&id);
    let (fresh, write) = tokio::join!(
        core.playlist(&id),
        core.playlist_edit(
            &id,
            Some("Renommée".to_owned()),
            Some(page.meta.description.trim().to_owned()),
        )
    );
    fresh.expect("the fresh copy");
    let write = write.expect("renamed");
    assert!(
        write.conflict.is_none(),
        "the rename carried the fresh version"
    );
    assert_eq!(write.data.meta.title, "Renommée");
    bench.assert_wire(mark, "playlists/rename-before-fresh");
    done(core, dir);
}

// -- the suggestions, once per playlist per session (row 6) -------------------

/// [6] Back to a playlist opened earlier: the page is revalidated, its
/// suggestions are NOT asked again (`recsCache`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_reopen_does_not_ask_the_suggestions_again_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_library(&core).await;
    open_playlist(&core, &id).await;
    open_library(&core).await;

    let mark = bench.wire_mark();
    open_playlist(&core, &id).await;
    bench.assert_wire(mark, "playlists/reopen");
    done(core, dir);
}

/// [6] The same after a remove on that playlist: the remove dropped the kept
/// suggestions (`forgetRecommendations`), so the reopen asks them again.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_reopen_after_a_remove_asks_the_suggestions_again_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_library(&core).await;
    open_playlist(&core, &id).await;
    core.playlist_cut(&id, &[0]).expect("the instant cut");
    core.playlist_save_cut(&id, &[0]).await.expect("removed");
    core.playlists_settled().await;
    open_library(&core).await;

    let mark = bench.wire_mark();
    open_playlist(&core, &id).await;
    bench.assert_wire(mark, "playlists/reopen-after-remove");
    done(core, dir);
}

// -- the folder orders, debounced per container (rows 32, 33) -----------------

/// [32] « Organiser les playlists » → « Dossiers », three moves in a burst
/// (`LibraryModel.organizeMove`, each one calling the core at once): ONE `PUT`
/// 400 ms after the last, carrying the last order (`scheduleOrder`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_folder_reorder_burst_is_one_put_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    core.create_folder("Premier").await.expect("created");
    let tree = core.create_folder("Second").await.expect("created");
    let (first, second) = (folder_id(&tree, "Premier"), folder_id(&tree, "Second"));
    let down = vec![second.clone(), first.clone()];
    let up = vec![first.clone(), second.clone()];

    let mark = bench.wire_mark();
    let (a, b, c) = tokio::join!(
        core.reorder_folders(&down),
        core.reorder_folders(&up),
        core.reorder_folders(&down),
    );
    for answer in [a, b, c] {
        answer.expect("each gesture answered");
    }
    bench.assert_wire(mark, "playlists/folder-reorder-burst");
    let tree = core.cached_library_playlists().expect("the tree");
    assert_eq!(tree.folders[0].id, second, "the last order won");
    done(core, dir);
}

/// [33] The same on « Sans dossier »: three moves of its first playlist, ONE
/// `PUT` of the root container's order.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_container_reorder_burst_is_one_put_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let tree = open_library(&core).await;
    let root: Vec<String> = tree
        .container(None)
        .iter()
        .map(|card| card.id.clone())
        .collect();
    assert_eq!(root.len(), 2, "the seed's two playlists are at the root");
    let down = vec![root[1].clone(), root[0].clone()];

    let mark = bench.wire_mark();
    let (a, b, c) = tokio::join!(
        core.reorder_container(None, &down),
        core.reorder_container(None, &root),
        core.reorder_container(None, &down),
    );
    for answer in [a, b, c] {
        answer.expect("each gesture answered");
    }
    bench.assert_wire(mark, "playlists/container-reorder-burst");
    done(core, dir);
}

/// [32] Leaving the library sends an armed order AT ONCE
/// (`flushPlaylistFolderOrders`): the `PUT` is on the wire before its 400 ms ran
/// out, and the gesture's caller hears it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn leaving_the_library_sends_the_armed_order_at_once() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    open_library(&core).await;
    core.create_folder("Premier").await.expect("created");
    let tree = core.create_folder("Second").await.expect("created");
    let mut order = vec![folder_id(&tree, "Second"), folder_id(&tree, "Premier")];

    // Waiting for the debounce costs its 400 ms EVERY time, a loaded machine
    // only sometimes: one gesture faster than the delay proves the flush.
    let mut fastest = std::time::Duration::MAX;
    for _ in 0..8 {
        let mark = bench.wire_mark();
        let started = std::time::Instant::now();
        let (answer, ()) = tokio::join!(core.reorder_folders(&order), async {
            tokio::task::yield_now().await;
            core.flush_folder_orders();
        });
        fastest = fastest.min(started.elapsed());
        answer.expect("sent");
        bench.assert_wire(mark, "playlists/folder-reorder-burst");
        if fastest < nz_core::library::ORDER_DELAY {
            break;
        }
        order.reverse();
    }
    assert!(
        fastest < nz_core::library::ORDER_DELAY,
        "the flush waited for the debounce ({fastest:?} at best)"
    );
    done(core, dir);
}

// -- a playlist bench is only a member of (rows 37-41) --------------------------

/// `perf_api.py --member-playlist`'s « Playlist partagée »: owned by
/// `proprio`, bench an editor.
fn member_playlist(bench: &Bench) -> String {
    bench.ids["member"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("the bench printed no member playlist: {}", bench.ids))
        .to_owned()
}

/// [37] « Voir les collaborateurs (2) »: `PlaylistModel.openMembers`
/// (PlaylistModel.kt:839) paints the sheet from the page it holds — no core
/// call, so nothing leaves; the web's sheet reads nothing either. (The
/// `GET …/members` `real_playlists.rs` counts is the probe's re-read when the
/// members moved, row 22 — not the sheet.)
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn opening_the_members_sheet_sends_nothing_like_the_web() {
    let bench = Bench::start(&["--member-playlist"]);
    let (core, dir, _) = warmed_with(&bench, 3).await;
    let id = member_playlist(&bench);
    let page = open_playlist(&core, &id).await;
    assert_eq!(page.members.len(), 2, "the sheet's list is in the page");
    assert_eq!(page.role, nz_core::playlist::Role::Editor);

    let mark = bench.wire_mark();
    bench.assert_wire(mark, "playlists/members-open");
    done(core, dir);
}

/// [21] A playlist bench may only read (`--member-role viewer`, and
/// `--plain-bench`: an admin may edit every playlist): the page shows
/// the heart (`PlaylistScreen.ActionLine`, `!editable`), and one tap is
/// `PlaylistModel.toggleFavorite` → `service.setFavorite` →
/// `Core::set_favorite`: ONE `POST /favorite/playlist {title, id, on}`,
/// nothing re-read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_heart_of_a_read_only_playlist_sends_what_the_web_sends() {
    let bench = Bench::start(&[
        "--member-playlist",
        "--member-role",
        "viewer",
        "--plain-bench",
    ]);
    let (core, dir, _) = warmed_with(&bench, 3).await;
    let id = member_playlist(&bench);
    let page = open_playlist(&core, &id).await;
    assert!(
        !page.editable,
        "a viewer cannot edit it: the page offers the heart"
    );
    assert!(!page.meta.is_favorite);

    let mark = bench.wire_mark();
    let meta = Core::favorite_meta("playlist", &page.meta.title, None, None);
    let heart = core.set_favorite("playlist", &id, true, meta).await;
    assert_eq!(heart.cause, None, "starred");
    assert!(
        core.cached_playlist(&id)
            .expect("the page")
            .meta
            .is_favorite,
        "the page in memory holds the new heart"
    );
    bench.assert_wire(mark, "playlists/favorite");
    done(core, dir);
}

/// [21] The same heart on a playlist the server imports first: the POST
/// answers « pending », ONE background question 3 s later finds it done, and
/// the list is read again (`entity/pending.rs`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_heart_that_waits_for_its_import_asks_what_the_web_asks() {
    use nz_core::entity::HeartState;
    let bench = Bench::start(&["--pending-heart", "--plain-bench"]);
    let (core, dir, _) = warmed_with(&bench, 2).await;
    let id = bench.ids["pending_heart"]["id"]
        .as_str()
        .expect("--pending-heart")
        .to_owned();
    let page = core.playlist(&id).await.expect("the Deezer page");
    assert!(!page.meta.is_favorite);
    core.set_foreground(true);

    let mark = bench.wire_mark();
    let meta = Core::favorite_meta("playlist", &page.meta.title, None, None);
    let heart = core.set_favorite("playlist", &id, true, meta).await;
    assert_eq!((heart.state, heart.on), (HeartState::Importing, true));
    bench.assert_wire(mark, "playlists/pending-heart");
    done(core, dir);
}

/// [41] ⋯ → « Quitter la playlist » → « Quitter »: `PlaylistModel.leave`
/// (PlaylistModel.kt:907) → `service.leave` → `Core::playlist_leave`: ONE
/// `POST …/leave {}`, then the list's debounced refresh (`onLeft` →
/// `invalidatePlaylists()`). The page goes away (`gone`): nothing is re-read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn leaving_a_shared_playlist_sends_what_the_web_sends() {
    let bench = Bench::start(&["--member-playlist"]);
    let (core, dir, _) = warmed_with(&bench, 3).await;
    let id = member_playlist(&bench);
    open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    core.playlist_leave(&id).await.expect("left");
    bench.assert_wire(mark, "playlists/leave");
    let tree = core.library_playlists().await.expect("the list");
    assert!(
        !tree.playlists.iter().any(|card| card.id == id),
        "the playlist left the person's list"
    );
    done(core, dir);
}

// -- lanes: the probe, the ZIP (rows 22, 52) ----------------------------------

/// [22] A shared playlist's version probe (every 30 s while the page is open):
/// nobody waits for it — `X-NS-Background`, on both sides.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_version_probe_is_background_like_the_web() {
    let bench = Bench::start(&["--admin-users", "1"]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;
    core.playlist_invite(&id, "membre", nz_core::playlist::Role::Editor)
        .await
        .expect("invited");

    let mark = bench.wire_mark();
    core.playlist_version(&id).await.expect("the probe");
    bench.assert_wire(mark, "playlists/version-probe");
    done(core, dir);
}

/// [52] ⋯ → « Exporter » → « Télécharger le ZIP »: the person's own download —
/// the device keeps it on its `Bulk` lane (it yields the link to what plays),
/// but it does not claim a server background slot: no `X-NS-Background`, like
/// the SPA's hidden-frame download.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_zip_export_is_the_persons_request_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, _) = warmed(&bench).await;
    let id = bench.small_playlist();
    open_playlist(&core, &id).await;

    let mark = bench.wire_mark();
    let cancel = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    let export = core.export_archive("playlist", &id, "flac", dir.join("export.zip"), cancel);
    // The body's fate (ffmpeg, the seed's audio) is not this contract's: the
    // request as it left is.
    let _ = tokio::time::timeout(std::time::Duration::from_secs(60), export).await;
    bench.assert_wire(mark, "playlists/export-zip");
    done(core, dir);
}
