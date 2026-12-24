//! **A YouTube link pasted in the search box, on a real server.** The web reads
//! the link itself and asks for that ONE video (`Search.svelte#run`,
//! `youtube.js#videoLink`); the phone searched for the URL's own characters.
//! `tests/solo_server.py youtube` plays YouTube and prints what it was asked.

mod common;

use common::{Bench, SOLO_PASSWORD};
use nz_core::core::Core;
use nz_core::search::{Scope, YoutubeFailure};

const LINK: &str = "https://youtu.be/dafaaaaaaa1?si=who-shared-it";

fn requests(core: &Core) -> u64 {
    core.stats()
        .iter()
        .filter(|tag| tag.tag == "search")
        .map(|tag| tag.requests)
        .sum()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_pasted_youtube_link_is_that_one_video() {
    let bench = Bench::solo("youtube");
    let (core, dir) = bench.device_as("alice", SOLO_PASSWORD, "phone").await;

    // The box settles: nothing to look for, so nothing is asked.
    let found = core
        .search(LINK, Scope::Library, true)
        .await
        .expect("the list");
    assert!(found.linked, "the screen knows it waits for one video");
    assert!(!found.has_results());
    assert_eq!(requests(&core), 0);

    // Its own source, at once: ONE request, and the video is the whole list.
    let found = core.source_hits(LINK, "youtube").await.expect("the video");
    let titles: Vec<&str> = found.tracks.iter().map(|row| row.title.as_str()).collect();
    assert_eq!(titles, ["One More Time"]);
    assert!(found.linked && found.youtube_answered && !found.radio_offered);
    assert_eq!(requests(&core), 1);
    let asked = bench.asked_outside();
    assert!(asked.iter().any(|line| line == "youtube:song dafaaaaaaa1"));
    assert!(
        !asked.iter().any(|line| line.starts_with("youtube:search")),
        "{asked:?}"
    );

    // « Plus largement », the radio and « Récents » have nothing to do with it.
    assert!(core.youtube_wide(LINK, true).await.rows.is_empty());
    assert!(
        core.search_as_radio(LINK)
            .await
            .expect("no plan")
            .is_empty()
    );
    core.note_search(LINK);
    assert!(core.recent_searches().is_empty());
    assert_eq!(requests(&core), 1);

    // The solo YouTube fails on a video it does not know: the cause, as a state.
    let failed = core
        .source_hits("https://www.youtube.com/watch?v=zzzzzzzzzz9", "youtube")
        .await
        .expect("a state, not an error");
    assert!(failed.linked && failed.tracks.is_empty());
    assert_eq!(failed.youtube_failure, Some(YoutubeFailure::Unavailable));

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
