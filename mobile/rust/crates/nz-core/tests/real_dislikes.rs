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
use nz_core::core::Core;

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
    core.mute_artist(&hint.provider, &hint.id)
        .await
        .unwrap_or_else(|err| panic!("POST /api/discover/mute {hint:?}: {err:?}"));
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
