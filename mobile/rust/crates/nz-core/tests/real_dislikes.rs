//! **« Je n'aime pas » and « Ne plus le recommander », on the real server.**
//!
//! The SPA's `lib/actions.js#toggleDislike` reads `artist_hint` from the answer
//! of `POST /api/dislike`: on the THIRD title of one artist the person turned
//! down, the toast offers to stop recommending the artist, which posts the
//! hint's `provider` and `id` to `/api/discover/mute`. Until 2026-12-21 the
//! phone dropped that answer (`send_none`), so the offer never came. This file
//! drives the phone's own `Core` calls against `perf_api.py`: the hint must come
//! on the third dislike, the mute must be accepted with exactly what the hint
//! named, and a muted artist is not offered again — one request per tap, the
//! web app's count.

mod common;

use std::collections::BTreeMap;

use common::Bench;
use nz_core::actions::{MenuAction, MenuContext, MenuEntry, MenuItem};
use nz_core::core::Core;
use nz_core::lists::Row;

fn requests(core: &Core) -> u64 {
    core.stats().iter().map(|tag| tag.requests).sum()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_third_dislike_offers_to_mute_its_artist_on_the_real_server() {
    // The small seed's 12 titles spread over 20 artists: 200 give each artist
    // about ten, and the big playlist holds them all.
    let bench = Bench::start(&["--tracks", "200", "--big-playlist", "200"]);
    let (core, dir) = bench.device("bench", "phone").await;

    let big = bench.ids["big"]
        .as_str()
        .unwrap_or_else(|| panic!("the bench printed no big playlist: {}", bench.ids))
        .to_owned();
    let page = core.playlist(&big).await.expect("the big playlist's page");
    // Four titles of one artist: three to reach the hint, one to see it gone
    // once the artist is muted.
    let mut by_artist: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for row in page.rows.iter() {
        if let Some(artist) = row.artist_refs.first() {
            by_artist
                .entry(artist.id.clone())
                .or_default()
                .push(row.key.clone());
        }
    }
    let (artist, keys) = by_artist
        .into_iter()
        .find(|(_, keys)| keys.len() >= 4)
        .expect("the bench library has an artist with four titles in the big playlist");

    for (index, key) in keys.iter().take(2).enumerate() {
        let before = requests(&core);
        let hint = core
            .set_track_dislike(key, true)
            .await
            .unwrap_or_else(|err| panic!("dislike #{}: {err:?}", index + 1));
        assert_eq!(requests(&core) - before, 1, "one request per tap");
        assert_eq!(hint, None, "no offer before the third title");
    }

    let before = requests(&core);
    let hint = core
        .set_track_dislike(&keys[2], true)
        .await
        .expect("the third dislike")
        .expect("the server names the artist on the third title");
    assert_eq!(requests(&core) - before, 1, "one request per tap");
    assert_eq!(hint.count, 3, "the server's own count");
    assert!(!hint.name.is_empty(), "the toast names the artist");
    assert!(
        !hint.provider.is_empty() && !hint.id.is_empty(),
        "what /api/discover/mute needs: {hint:?}"
    );

    let before = requests(&core);
    let muted = core
        .set_artist_dislike(&hint.id, true, &hint.name, false)
        .await;
    assert_eq!(muted.cause, None, "POST /api/discover/mute {hint:?}");
    assert_eq!(
        requests(&core) - before,
        1,
        "« Ne plus le recommander » is one request"
    );

    let after_mute = core
        .set_track_dislike(&keys[3], true)
        .await
        .expect("a fourth dislike");
    assert_eq!(
        after_mute, None,
        "a muted artist ({artist}) is not offered again"
    );

    // Taking a dislike back never offers anything.
    assert_eq!(
        core.set_track_dislike(&keys[0], false)
            .await
            .expect("undone"),
        None
    );

    let _ = core.logout().await;
    let _ = std::fs::remove_dir_all(dir);
}

/// « Je n'aime pas cet artiste », whole: the real server ends the follow and lists
/// the artist; the undo gives everything back, and
/// a follow takes the dislike back.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_artist_disliked_is_listed_and_comes_back_on_the_real_server() {
    let bench = Bench::start(&["--tracks", "200", "--big-playlist", "200"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let big = bench.big_playlist();
    let page = core.playlist(&big).await.expect("the big playlist's page");
    let artist = page.rows[0].artist_refs[0].clone();

    let opened = core.artist(&artist.id).await.expect("the artist's page");
    let (row, deezer) = (opened.id.clone(), opened.deezer_id.clone());
    assert_eq!(core.artist_disliked(&[&row]), Some(false));
    if !opened.favorite {
        core.set_favorite("artist", &row, true, serde_json::json!({}))
            .await;
    }

    let before = requests(&core);
    let off = core
        .set_artist_dislike(&artist.id, true, &artist.name, false)
        .await;
    assert_eq!(off.cause, None);
    assert_eq!(requests(&core) - before, 1, "one request per tap");
    assert!(off.unfollowed, "it was followed");
    assert_eq!(core.artist_disliked(&[&row]), Some(true));
    assert_eq!(core.artist_disliked(&[&deezer]), Some(true));
    let kept = core.cached_artist(&artist.id).expect("the kept page");
    assert!(!kept.favorite, "the heart of the kept page");

    core.disliked_tracks().await.expect("the list");
    let listed = core.cached_disliked_artists();
    assert_eq!(listed.len(), 1);
    assert_eq!((&listed[0].id, &listed[0].name), (&row, &artist.name));

    // Their own page, chosen by the person, still opens and still plays.
    let again = core.artist(&artist.id).await.expect("their page");
    assert!(!again.top.is_empty() && !again.favorite);
    assert_eq!(core.artist_disliked(&[&row]), Some(true));

    let back = core
        .set_artist_dislike(&artist.id, false, &artist.name, off.unfollowed)
        .await;
    assert_eq!(back.cause, None);
    assert!(core.cached_disliked_artists().is_empty());
    let again = core.artist(&artist.id).await.expect("their page");
    assert!(again.favorite, "followed again");
    assert_eq!(core.artist_disliked(&[&row]), Some(false));

    // Following excludes disliking.
    core.set_artist_dislike(&row, true, &artist.name, false)
        .await;
    core.set_favorite("artist", &row, true, serde_json::json!({}))
        .await;
    assert_eq!(core.artist_disliked(&[&row, &deezer]), Some(false));
    core.disliked_tracks().await.expect("the list");
    assert!(core.cached_disliked_artists().is_empty());

    let _ = core.logout().await;
    let _ = std::fs::remove_dir_all(dir);
}

/// `stores.js#disliked`: a title disliked on one device, or before a restart,
/// offers « Retirer de « Je n'aime pas » » in the menu of any list that shows it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_disliked_title_says_so_in_every_menu_on_the_real_server() {
    let bench = Bench::start(&["--tracks", "200", "--big-playlist", "200"]);
    let (first, first_dir) = bench.device("bench", "phone").await;
    let big = bench.big_playlist();
    let row = first.playlist(&big).await.expect("the page").rows[0].clone();
    first
        .set_track_dislike(&row.key, true)
        .await
        .expect("disliked");

    let (core, dir) = bench.device("bench", "tablet").await;
    let row = core.playlist(&big).await.expect("the page").rows[0].clone();
    core.favorite_ids().await.expect("read at sign-in");
    let before = requests(&core);
    assert_eq!(thumb(&core, &row), Some(false), "« Retirer »");
    core.set_disliked(&row.id, false)
        .await
        .expect("Réglages → « Retirer »");
    assert_eq!(requests(&core) - before, 1, "a menu asks nothing");
    assert_eq!(thumb(&core, &row), Some(true), "« Je n'aime pas » again");

    let _ = first.logout().await;
    let _ = core.logout().await;
    let _ = std::fs::remove_dir_all(first_dir);
    let _ = std::fs::remove_dir_all(dir);
}

/// What the menu's thumb would write.
fn thumb(core: &Core, row: &Row) -> Option<bool> {
    core.track_menu(row, &MenuContext::own_list())
        .into_iter()
        .find_map(|entry| match entry {
            MenuEntry::Item(MenuItem {
                action: MenuAction::Dislike { on },
                ..
            }) => Some(on),
            _ => None,
        })
}
