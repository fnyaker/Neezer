//! **The now-playing sheet's reads, on the real server**, with the very key the
//! screen hands them: `NowPlaying.key`, the key of the row the title was played
//! from (`NowPlayingModel.lyricsKeyWhenPlayable`, `nz-ffi/src/player.rs`). That
//! key depends on the LIST: a favourite's row is keyed by its bare UUID, a
//! playlist's by `<source>:<id>` (measured here, 2026-12-20).
//!
//! The server names a title by its bare id (`_gain_key`: a UUID or a Deezer
//! number) and answers `{"lyrics": null}` — not an error — for anything else,
//! so a key sent verbatim showed « Paroles indisponibles » on every title that
//! has words. Only the real server can say that: a fake answers any path.

mod common;

use common::Bench;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_sheet_reads_the_words_of_the_title_playing() {
    let bench = Bench::start(&["--favorites", "12", "--seed-lyrics"]);
    let (core, dir) = bench.device("bench", "phone").await;

    let seeded = bench.ids["lyrics"]
        .as_array()
        .expect("the bench seeded lyrics")
        .clone();
    assert_eq!(seeded.len(), 2, "one synced, one plain");

    let favorites = core
        .favorites()
        .await
        .expect("the favourites, as the shelf reads them");
    // The same two titles in a playlist, whose rows carry `<source>:<id>` keys.
    let ids: Vec<String> = seeded
        .iter()
        .map(|lyric| lyric["id"].as_str().expect("an id").to_owned())
        .collect();
    let made = core
        .create_playlist("Paroles", &ids)
        .await
        .expect("a playlist holding the two titles");
    let page = core.playlist(&made.id).await.expect("its page");
    assert_eq!(page.rows.len(), 2, "both titles are in it");
    let playlist_rows: Vec<_> = page.rows.iter().cloned().collect();
    assert!(
        playlist_rows.iter().all(|row| row.key.contains(':')),
        "a playlist row's key is `<source>:<id>`"
    );
    for (list, rows) in [("favoris", &favorites), ("playlist", &playlist_rows)] {
        for lyric in &seeded {
            let id = lyric["id"].as_str().expect("a row id");
            let kind = lyric["kind"].as_str().expect("a kind");
            let row = rows
                .iter()
                .find(|row| row.id == id)
                .unwrap_or_else(|| panic!("the lyric title {id} is in « {list} »"));
            let words = core
                .lyrics(&row.key)
                .await
                .unwrap_or_else(|err| panic!("lyrics of {}: {err:?}", row.key));
            assert!(
                !words.plain.trim().is_empty(),
                "« {} » played from « {list} » has {kind} words on the server, the sheet got none (key {})",
                row.title,
                row.key
            );
            assert_eq!(words.source, "archive");
            match kind {
                "synced" => assert_eq!(words.synced.len(), 3, "three timed lines"),
                _ => assert!(words.synced.is_empty(), "plain words carry no times"),
            }
        }
    }

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
