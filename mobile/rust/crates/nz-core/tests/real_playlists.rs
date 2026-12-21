//! **The person's OWN playlists, end to end, on the real server** — every
//! action the web app's Bibliothèque and playlist page offer, driven through
//! the same `Core` calls the phone's screens make, against `perf_api.py`.
//!
//! Why this file exists (2026-12-20): the native app could neither LOAD nor
//! CREATE the person's playlists while the web app could, and every native
//! test was green — each ran against a hand-written fake that answered what
//! its author believed (`position: u32`, a title in the create answer). Here
//! nothing is faked: a field the server does not send, or a shape it changes,
//! is a red line in CI instead of « Tes playlists n'ont pas pu se charger ».
//!
//! Each step also counts the requests it cost (`Core::stats`) and asserts the
//! web app's own count for the same action (`webapp/src/lib/actions.js`,
//! `Playlist.svelte`): one request per click, no hidden refetch. The list's own
//! life (`library/life.rs`: the refetch a write owes, the offline warm) runs on
//! its timers like the SPA's; each count starts once the last write's refetch
//! has gone (`Core::playlists_settled`), and the warm, which no click sends, is
//! nobody's count (`TAG_WARM`). WHICH requests an action sends, in which order,
//! is `tests/wire_playlists.rs`'s.

mod common;

use common::Bench;
use nz_core::core::Core;
use nz_core::library::{FolderCard, LibraryTree, PlaylistCard, TAG_WARM};
use nz_core::playlist::Role;

/// What the clicks cost: the warm (`library/life.rs`) is no click's.
fn requests(core: &Core) -> u64 {
    core.stats()
        .iter()
        .filter(|tag| tag.tag != TAG_WARM)
        .map(|tag| tag.requests)
        .sum()
}

/// The tree the SERVER holds, read by a plain client: the phone's own read
/// answers from the list it keeps (`userPlaylists()`), which a folder write
/// patches without asking the server — so it proves nothing about the server.
async fn server_tree(api: &nz_api::Api) -> LibraryTree {
    let body = api
        .bytes(nz_api::Lane::User, "/me/playlists")
        .await
        .expect("GET /api/me/playlists");
    let list: nz_model::PlaylistList =
        nz_model::decode::from_str(std::str::from_utf8(&body).expect("utf-8"))
            .expect("/api/me/playlists decodes");
    LibraryTree::new(
        list.folders.iter().map(FolderCard::from).collect(),
        list.playlists.iter().map(PlaylistCard::from).collect(),
    )
}

/// Runs `$action` and asserts it cost exactly `$expected` requests.
macro_rules! costs {
    ($core:expr, $expected:expr, $what:expr, $action:expr) => {{
        // The previous write's refetch (600 ms later) is that write's, not this.
        $core.playlists_settled().await;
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
async fn own_playlists_load_create_and_manage_on_the_real_server() {
    // `--admin-users 1` seeds « membre », a second account to invite.
    let bench = Bench::start(&["--admin-users", "1"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let raw = common::raw_client(&bench, "bench").await;

    // -- load: the seed's two playlists -------------------------------------
    let tree = costs!(
        core,
        1,
        "the Playlists shelf",
        core.library_playlists().await
    )
    .expect("/api/me/playlists decodes");
    assert_eq!(tree.playlists.len(), 2, "the seed made two playlists");

    // -- create, three times: the server places each one FIRST, at
    // `MIN(position) - 1`, so positions go negative — the 2026-12-20 failure.
    let mut created = Vec::new();
    for title in ["Trajet", "Footing", "Cuisine"] {
        let choice = costs!(
            core,
            1,
            "create a playlist",
            core.create_playlist(title, &[]).await
        )
        .unwrap_or_else(|err| panic!("POST /api/playlists « {title} »: {err:?}"));
        assert_eq!(choice.title, title, "the picker names what was typed");
        assert_eq!(choice.nb_tracks, 0);
        assert!(choice.editable, "a new list is the creator's to write");
        assert!(!choice.id.is_empty(), "the server's id came back");
        created.push(choice);
    }
    let tree = core
        .library_playlists()
        .await
        .expect("the shelf still loads with negative positions");
    assert_eq!(tree.playlists.len(), 5);
    let negatives = tree
        .playlists
        .iter()
        .filter(|card| card.position.is_some_and(|position| position < 0))
        .count();
    assert!(
        negatives >= 2,
        "the server placed new lists before the first (MIN-1): {:?}",
        tree.playlists
            .iter()
            .map(|card| (&card.title, card.position))
            .collect::<Vec<_>>()
    );
    for choice in &created {
        let card = tree
            .playlists
            .iter()
            .find(|card| card.id == choice.id)
            .unwrap_or_else(|| panic!("« {} » is on the shelf", choice.title));
        assert_eq!(card.title, choice.title);
        assert_eq!(card.role, "owner");
        assert!(card.editable && card.can_manage && !card.shared);
    }
    // The newest is first, as the web shelf shows it.
    let first_root = tree
        .playlists
        .iter()
        .filter(|card| card.folder_id.is_none())
        .min_by_key(|card| card.position.unwrap_or(i64::MAX))
        .expect("a root playlist");
    assert_eq!(first_root.title, "Cuisine", "the last created goes first");
    // What the device kept decodes too: the next opening paints from it.
    let cached = core
        .cached_library_playlists()
        .expect("the shelf's copy decodes");
    assert_eq!(cached.playlists.len(), 5);

    // -- the « Ajouter à une playlist » picker reads the list in memory -------
    // `PlaylistPicker.svelte` → `userPlaylists(false)`: 0 requests once the
    // list is in (row 13). It was 1 before the core kept the list.
    let picker = costs!(core, 0, "the playlist picker", core.menu_playlists().await)
        .expect("the picker decodes /api/me/playlists");
    assert_eq!(picker.len(), 5);
    assert!(
        core.cached_menu_playlists()
            .is_some_and(|rows| rows.len() == 5)
    );

    // -- create WITH titles (the track menu's « Nouvelle playlist ») ---------
    let seed = core
        .playlist(&bench.small_playlist())
        .await
        .expect("the seed's playlist page");
    let seed_rows: Vec<_> = seed.rows.iter().cloned().collect();
    assert!(
        seed_rows.len() >= 3,
        "the seed playlist has titles to reuse"
    );
    let keys: Vec<String> = seed_rows
        .iter()
        .take(3)
        .map(|row| row.key.clone())
        .collect();
    let with_tracks = costs!(
        core,
        1,
        "create a playlist with titles",
        core.create_playlist("Soirée", &keys).await
    )
    .expect("create with titles");
    assert_eq!(with_tracks.nb_tracks, 3);
    let page = costs!(
        core,
        1,
        "open a playlist",
        core.playlist(&with_tracks.id).await
    )
    .expect("the new playlist's page");
    assert_eq!(page.meta.title, "Soirée");
    assert_eq!(page.rows.len(), 3, "the server stored the three titles");
    assert_eq!(page.role, Role::Owner);
    assert!(page.editable && page.can_manage);

    // -- add titles from the track menu --------------------------------------
    let more: Vec<String> = seed_rows
        .iter()
        .skip(3)
        .take(2)
        .map(|row| row.key.clone())
        .collect();
    let added = costs!(
        core,
        1,
        "add to a playlist",
        core.add_to_playlist(&with_tracks.id, "Soirée", &more).await
    )
    .expect("POST /api/playlist/<id>/tracks");
    assert_eq!(added as usize, more.len());
    let page = core.playlist(&with_tracks.id).await.expect("reopen");
    assert_eq!(page.rows.len(), 3 + more.len());

    // -- append from the page itself (optimistic, then one request) ----------
    core.playlist_append(&with_tracks.id, &seed_rows[..1])
        .expect("the instant append");
    let write = costs!(
        core,
        1,
        "append on the page",
        core.playlist_save_append(&with_tracks.id).await
    )
    .expect("the append is saved");
    assert!(
        write.conflict.is_none(),
        "no conflict: {:?}",
        write.conflict
    );
    let count = 4 + more.len();
    assert_eq!(
        core.playlist(&with_tracks.id).await.unwrap().rows.len(),
        count
    );

    // -- reorder: drag the first row to the third place ----------------------
    let before: Vec<String> = core
        .playlist(&with_tracks.id)
        .await
        .unwrap()
        .rows
        .iter()
        .map(|row| row.id.clone())
        .collect();
    core.playlist_move(&with_tracks.id, 0, 2)
        .expect("the instant move");
    let order = costs!(
        core,
        1,
        "save a reorder",
        core.playlist_save_order(&with_tracks.id).await
    )
    .expect("the order is saved");
    assert!(order.conflict.is_none());
    let after: Vec<String> = core
        .playlist(&with_tracks.id)
        .await
        .unwrap()
        .rows
        .iter()
        .map(|row| row.id.clone())
        .collect();
    let mut expected = before.clone();
    let moved = expected.remove(0);
    expected.insert(2, moved);
    assert_eq!(after, expected, "the SERVER holds the new order");

    // -- remove two titles ----------------------------------------------------
    core.playlist_cut(&with_tracks.id, &[0, 1])
        .expect("the instant cut");
    let cut = costs!(
        core,
        1,
        "remove titles",
        core.playlist_save_cut(&with_tracks.id, &[0, 1]).await
    )
    .expect("the cut is saved");
    assert!(cut.conflict.is_none());
    let page = core.playlist(&with_tracks.id).await.unwrap();
    assert_eq!(page.rows.len(), count - 2);
    assert_eq!(
        page.rows
            .iter()
            .map(|row| row.id.clone())
            .collect::<Vec<_>>(),
        expected[2..].to_vec(),
        "the server removed exactly the two cut rows"
    );

    // -- rename and describe --------------------------------------------------
    let edit = costs!(
        core,
        1,
        "rename a playlist",
        core.playlist_edit(
            &with_tracks.id,
            Some("Soirée d'été".to_owned()),
            Some("Pour le balcon".to_owned()),
        )
        .await
    )
    .expect("PATCH /api/playlist/<id>");
    assert!(edit.conflict.is_none());
    let page = core.playlist(&with_tracks.id).await.unwrap();
    assert_eq!(page.meta.title, "Soirée d'été");
    assert_eq!(page.meta.description, "Pour le balcon");

    // -- folders: create, move into, reorder, rename, delete -----------------
    let tree = costs!(
        core,
        1,
        "create a folder",
        core.create_folder("Voiture").await
    )
    .expect("POST /api/playlist-folders");
    let voiture = tree
        .folders
        .iter()
        .find(|folder| folder.title == "Voiture")
        .expect("the folder is in the tree")
        .id
        .clone();
    core.create_folder("Sport").await.expect("a second folder");
    let server = server_tree(&raw).await;
    assert_eq!(server.folders.len(), 2, "the server holds both folders");
    let sport = server
        .folders
        .iter()
        .find(|folder| folder.title == "Sport")
        .expect("Sport on the server")
        .id
        .clone();

    for choice in &created[..2] {
        costs!(
            core,
            1,
            "move a playlist into a folder",
            core.move_playlist_to(&choice.id, Some(&voiture)).await
        )
        .expect("move into Voiture");
    }
    let server = server_tree(&raw).await;
    let filed: Vec<&str> = server
        .playlists
        .iter()
        .filter(|card| card.folder_id.as_deref() == Some(voiture.as_str()))
        .map(|card| card.title.as_str())
        .collect();
    assert_eq!(filed, ["Trajet", "Footing"], "filed, in the order moved");
    assert_eq!(
        server.folder(&voiture).map(|folder| folder.count),
        Some(2),
        "the server counts the folder's playlists"
    );

    // Reorder inside the folder.
    let reversed = vec![created[1].id.clone(), created[0].id.clone()];
    costs!(
        core,
        1,
        "reorder a folder",
        core.reorder_container(Some(&voiture), &reversed).await
    )
    .expect("PUT /api/playlist-folders/<id>/order");
    let server = server_tree(&raw).await;
    let filed: Vec<&str> = server
        .playlists
        .iter()
        .filter(|card| card.folder_id.as_deref() == Some(voiture.as_str()))
        .map(|card| card.title.as_str())
        .collect();
    assert_eq!(filed, ["Footing", "Trajet"]);

    // Reorder the folders themselves.
    costs!(
        core,
        1,
        "reorder the folders",
        core.reorder_folders(&[sport.clone(), voiture.clone()])
            .await
    )
    .expect("PUT /api/playlist-folders/order");
    let server = server_tree(&raw).await;
    let order: Vec<&str> = server.folders.iter().map(|f| f.title.as_str()).collect();
    assert_eq!(order, ["Sport", "Voiture"]);

    // Back to the root.
    costs!(
        core,
        1,
        "move a playlist out of a folder",
        core.move_playlist_to(&created[0].id, None).await
    )
    .expect("move to Sans dossier");

    costs!(
        core,
        1,
        "rename a folder",
        core.rename_folder(&voiture, "En voiture").await
    )
    .expect("PATCH /api/playlist-folders/<id>");
    let server = server_tree(&raw).await;
    assert!(server.folders.iter().any(|f| f.title == "En voiture"));

    costs!(
        core,
        1,
        "delete a folder",
        core.delete_folder(&voiture).await
    )
    .expect("DELETE /api/playlist-folders/<id>");
    let server = server_tree(&raw).await;
    assert_eq!(server.folders.len(), 1, "only Sport is left");
    assert!(
        server
            .playlists
            .iter()
            .find(|card| card.id == created[1].id)
            .is_some_and(|card| card.folder_id.is_none()),
        "its playlist went back to « Sans dossier », not away"
    );
    assert_eq!(
        server.playlists.len(),
        6,
        "a folder's deletion keeps its lists"
    );

    // -- members: invite, change the role, remove ----------------------------
    // Opening the sheet costs NOTHING (the page carries the list, on both sides:
    // `PlaylistModel.openMembers`, `PlaylistMembersSheet.svelte` — proven by
    // `wire_playlists.rs::opening_the_members_sheet_sends_nothing_like_the_web`).
    // This ONE `GET …/members` is the re-read the live probe asks when it sees
    // the members move (`PlaylistModel.probe`, row 22 of docs/parity/01).
    let members = costs!(
        core,
        1,
        "re-read the members (the probe saw them move)",
        core.playlist_members(&with_tracks.id).await
    )
    .expect("GET /api/playlist/<id>/members");
    assert!(members.can_manage && !members.denied);
    let invited = costs!(
        core,
        1,
        "invite a member",
        core.playlist_invite(&with_tracks.id, "membre", Role::Editor)
            .await
    )
    .expect("POST /api/playlist/<id>/members");
    assert!(invited.conflict.is_none(), "{:?}", invited.conflict);
    let member = invited
        .members
        .iter()
        .find(|row| row.name == "membre")
        .expect("« membre » is a member")
        .clone();
    assert_eq!(member.role, Role::Editor);

    // The invited account sees it, from its own device, as shared.
    let (friend, friend_dir) = bench.device("membre", "friend").await;
    let friend_raw = common::raw_client(&bench, "membre").await;
    let theirs = friend.library_playlists().await.expect("their shelf loads");
    let shared = theirs
        .playlists
        .iter()
        .find(|card| card.id == with_tracks.id)
        .expect("the invited account sees the playlist");
    assert!(shared.shared && shared.editable && !shared.can_manage);
    assert_eq!(shared.role, "editor");

    let viewer = costs!(
        core,
        1,
        "change a member's role",
        core.playlist_set_role(&with_tracks.id, &member.id, Role::Viewer)
            .await
    )
    .expect("PATCH /api/playlist/<id>/members/<user>");
    assert!(
        viewer
            .members
            .iter()
            .any(|row| row.id == member.id && row.role == Role::Viewer)
    );
    let removed = costs!(
        core,
        1,
        "remove a member",
        core.playlist_remove_member(&with_tracks.id, &member.id)
            .await
    )
    .expect("DELETE /api/playlist/<id>/members/<user>");
    assert!(removed.members.iter().all(|row| row.id != member.id));
    // Their phone keeps its list until a write, a sync or the return to the
    // app refetches it (the SPA's store does too): the server says it now.
    let theirs = server_tree(&friend_raw).await;
    assert!(
        theirs
            .playlists
            .iter()
            .all(|card| card.id != with_tracks.id),
        "a removed member no longer sees it"
    );

    // -- the public link ------------------------------------------------------
    assert_eq!(core.playlist_share(&with_tracks.id).await.unwrap(), None);
    let link = costs!(
        core,
        1,
        "create a public link",
        core.playlist_create_share(&with_tracks.id, None).await
    )
    .expect("POST /api/playlist/<id>/share");
    assert!(!link.token.is_empty() && link.url.contains(&link.token));
    assert_eq!(
        core.playlist_share(&with_tracks.id)
            .await
            .unwrap()
            .map(|l| l.token),
        Some(link.token.clone())
    );
    costs!(
        core,
        1,
        "revoke the public link",
        core.playlist_revoke_share(&with_tracks.id).await
    )
    .expect("DELETE /api/playlist/<id>/share");
    assert_eq!(core.playlist_share(&with_tracks.id).await.unwrap(), None);

    // -- delete ---------------------------------------------------------------
    costs!(
        core,
        1,
        "delete a playlist",
        core.playlist_delete(&with_tracks.id).await
    )
    .expect("DELETE /api/playlist/<id>");
    let server = server_tree(&raw).await;
    assert!(
        server
            .playlists
            .iter()
            .all(|card| card.id != with_tracks.id)
    );
    assert_eq!(server.playlists.len(), 5);

    // -- a second device of the SAME account reads the same tree ------------
    let (tablet, tablet_dir) = bench.device("bench", "tablet").await;
    let theirs = tablet
        .library_playlists()
        .await
        .expect("the tablet's shelf");
    let titles = |tree: &nz_core::library::LibraryTree| {
        let mut rows: Vec<(String, Option<String>)> = tree
            .playlists
            .iter()
            .map(|card| (card.title.clone(), card.folder_id.clone()))
            .collect();
        rows.sort();
        rows
    };
    assert_eq!(titles(&theirs), titles(&server));

    drop(friend);
    drop(tablet);
    drop(core);
    for dir in [dir, friend_dir, tablet_dir] {
        let _ = std::fs::remove_dir_all(dir);
    }
}
