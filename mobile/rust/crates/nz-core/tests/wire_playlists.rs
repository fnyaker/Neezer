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
    let (core, dir) = bench.device("bench", "phone").await;
    let from = bench.wire_mark();
    let tree = core
        .library_playlists()
        .await
        .expect("the list of playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    assert_eq!(ids.len(), 2, "the seed made two playlists");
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
/// store): 0 requests; the add carries no `version`; its refresh follows.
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
