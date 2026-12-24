//! **A heart tapped on another screen, on the real server**: the title enters or
//! leaves the open « Favoris » and its kept copy with the ONE `POST /favorite`
//! (`actions.js#updateFavTracksCache`), and the server's own list agrees.

mod common;

use common::Bench;
use nz_core::lists::{List, Row};

fn ids(rows: &[Row]) -> Vec<String> {
    rows.iter().map(|row| row.id.clone()).collect()
}

fn shown(list: &List) -> Vec<String> {
    ids(&list.window(0, 100))
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_heart_from_a_playlist_enters_and_leaves_the_open_favourites() {
    let bench = Bench::start(&["--favorites", "4"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let favorites = core.open_favorites(core.favorites().await.expect("the favourites"));
    let before = shown(&favorites);
    assert!(!before.is_empty());
    let page = core
        .playlist(&bench.small_playlist())
        .await
        .expect("a playlist");
    let row = page
        .rows
        .iter()
        .find(|row| !before.contains(&row.id))
        .expect("a title that is no favourite")
        .clone();
    let _playlist = core.lists().open(page.rows.iter().cloned().collect());

    // The server dates a heart to the second: the seed's are older by one.
    tokio::time::sleep(std::time::Duration::from_millis(1_100)).await;
    let mark = bench.wire_mark();
    core.set_track_favorite(&row.key, true).await.expect("lit");
    let with: Vec<String> = [vec![row.id.clone()], before.clone()].concat();
    assert_eq!(shown(&favorites), with, "first, as the server will say");
    assert_eq!(ids(&core.cached_favorites().expect("the copy")), with);
    assert_eq!(core.favorites_missed(), 0, "nothing to read again");

    // Out again, from the player: the queue names the title by its bare id.
    core.set_track_favorite(&row.id, false).await.expect("out");
    assert_eq!(shown(&favorites), before);
    assert_eq!(ids(&core.cached_favorites().expect("the copy")), before);
    core.set_track_favorite(&row.key, true).await.expect("lit");
    let wires = bench.wire_since(mark, 3);
    assert_eq!(wires.len(), 3, "one request a tap: {wires:?}");

    // The server's own list, asked last: the same titles in the same order.
    assert_eq!(ids(&core.favorites().await.expect("a fresh read")), with);
    // Taken out on another device: this phone's tap does not hold it back.
    let other = common::raw_client(&bench, "bench").await;
    other
        .favorite(&row.id, false)
        .await
        .expect("the other device");
    assert_eq!(ids(&core.favorites().await.expect("a fresh read")), before);

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
