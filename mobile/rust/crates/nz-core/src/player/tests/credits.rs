//! The credits a queued title carries: each artist with the page it opens, so a
//! tap on « B » in « A feat. B » (the full player, the queue, their menus) opens
//! B — `ArtistLine.svelte`'s one button per credited name, on the phone.

use super::{Bench, TempDir, track_ref};
use crate::lists::ArtistRef;
use crate::player::{Command, NowPlaying, TrackRef, entry_artist_line, entry_artist_refs};
use nz_player::{Entry, EntryArtist};

fn credit(id: &str, name: &str) -> ArtistRef {
    ArtistRef {
        id: id.to_owned(),
        name: name.to_owned(),
    }
}

fn credited(line: &str, refs: Vec<ArtistRef>) -> TrackRef {
    TrackRef {
        artists: line.to_owned(),
        artist_id: None,
        artist_refs: refs,
        ..track_ref("t1")
    }
}

#[test]
fn a_feat_line_keeps_its_words_and_each_name_its_page() {
    let track = credited(
        "Alpha feat. Beta",
        vec![credit("27", "Alpha"), credit("75", "Beta")],
    );
    let entry = track.entry().expect("a playable row");
    let now = NowPlaying::from_entry(&entry, "320", false);
    assert_eq!(
        now.artists, "Alpha feat. Beta",
        "the line the row drew, word for word"
    );
    assert_eq!(
        now.artist_refs,
        vec![credit("27", "Alpha"), credit("75", "Beta")]
    );
    assert_eq!(
        now.artist_id.as_deref(),
        Some("27"),
        "the main artist is the one door kept"
    );
    let row = super::super::row_of(&entry, 0);
    assert_eq!(row.artists, "Alpha feat. Beta");
    assert_eq!(
        row.artist_refs, now.artist_refs,
        "the queue row opens the same pages"
    );
}

#[test]
fn a_plain_join_is_not_kept_twice() {
    let track = credited(
        "Alpha, Beta",
        vec![credit("27", "Alpha"), credit("75", "Beta")],
    );
    let entry = track.entry().expect("a playable row");
    assert_eq!(entry.display_artist, None, "the names already ARE the line");
    assert_eq!(entry_artist_line(&entry), "Alpha, Beta");
    assert_eq!(entry_artist_refs(&entry).len(), 2);
}

#[test]
fn a_row_without_credits_keeps_its_one_door() {
    // What every queue held before credits travelled: a line and, maybe, one id.
    let entry = track_ref("t1").entry().expect("a playable row");
    let now = NowPlaying::from_entry(&entry, "320", false);
    assert_eq!(now.artists, "Artiste");
    assert_eq!(now.artist_id.as_deref(), Some("a1"));
    assert_eq!(now.artist_refs, vec![credit("a1", "Artiste")]);
    let bare = TrackRef {
        artist_id: None,
        ..track_ref("t2")
    };
    let entry = bare.entry().expect("a playable row");
    assert!(entry_artist_refs(&entry).is_empty(), "no page, no link");
    assert_eq!(entry_artist_line(&entry), "Artiste");
}

#[test]
fn the_servers_credits_open_main_first_each_once() {
    let artist =
        |id: Option<&str>, deezer: Option<&str>, name: &str, role: Option<&str>| EntryArtist {
            id: id.map(str::to_owned),
            deezer_id: deezer.map(str::to_owned),
            name: name.to_owned(),
            role: role.map(str::to_owned),
        };
    let entry = Entry {
        display_artist: Some("Alpha, Gamma feat. Beta".to_owned()),
        artists: vec![
            artist(None, Some("75"), "Beta", Some("Featured")),
            artist(Some("uuid-a"), Some("27"), "Alpha", Some("Main")),
            artist(None, Some("27"), "Alpha", Some("Main")),
            artist(None, Some("9"), "Gamma", None),
            artist(None, None, "Sans page", Some("Main")),
            artist(None, Some("11"), "", Some("Main")),
        ],
        ..Entry::new("t1")
    };
    assert_eq!(
        entry_artist_refs(&entry),
        vec![
            credit("uuid-a", "Alpha"),
            credit("9", "Gamma"),
            credit("75", "Beta")
        ],
        "main credits first, each name once (the row id before the provider id), no page = no link"
    );
    assert_eq!(
        entry_artist_line(&entry),
        "Alpha, Gamma feat. Beta",
        "the server's own line"
    );
    // One `artist` only (an older payload): it is the door.
    let lone = Entry {
        artist: Some(artist(None, Some("27"), "Alpha", None)),
        ..Entry::new("t2")
    };
    assert_eq!(entry_artist_refs(&lone), vec![credit("27", "Alpha")]);
}

#[test]
fn an_episode_names_no_artist_page() {
    let mut episode = credited("Le podcast", vec![credit("27", "Alpha")]);
    episode.episode = true;
    let entry = episode.entry().expect("a playable row");
    let now = NowPlaying::from_entry(&entry, "64", false);
    assert!(now.artist_refs.is_empty());
    assert!(super::super::row_of(&entry, 0).artist_refs.is_empty());
}

/// Rule 7: the queue is written to disk and read back at the next launch; the
/// credits come back with it, and a queue an older build wrote (one nameless
/// `artists` entry, no id) reads as before — a line, no link.
#[test]
fn the_credits_survive_the_saved_queue_and_an_old_one_still_reads() {
    let track = credited(
        "Alpha feat. Beta",
        vec![credit("27", "Alpha"), credit("75", "Beta")],
    );
    let saved = serde_json::to_string(&track.entry().expect("a playable row")).expect("json");
    let read: Entry = serde_json::from_str(&saved).expect("read back");
    assert_eq!(
        entry_artist_refs(&read),
        vec![credit("27", "Alpha"), credit("75", "Beta")]
    );
    assert_eq!(entry_artist_line(&read), "Alpha feat. Beta");

    let old: Entry =
        serde_json::from_str(r#"{"id":"t9","title":"Vieux","artists":[{"name":"Alpha, Beta"}]}"#)
            .expect("old json");
    assert!(entry_artist_refs(&old).is_empty());
    assert_eq!(entry_artist_line(&old), "Alpha, Beta");
}

/// Through the real player: a list's credits reach the snapshot the full
/// player draws and the rows the queue sheet draws, before any audio.
#[test]
fn the_player_hands_the_credits_to_the_sheet_and_the_queue() {
    let dir = TempDir::new("credits");
    let bench = Bench::start();
    let player = super::player_for(&dir, bench.base());
    player.command(
        Command::PlayQueue {
            tracks: vec![
                credited(
                    "Alpha feat. Beta",
                    vec![credit("27", "Alpha"), credit("75", "Beta")],
                ),
                TrackRef {
                    key: "t2".to_owned(),
                    id: "t2".to_owned(),
                    ..credited("Gamma", vec![credit("9", "Gamma")])
                },
            ],
            start: 0,
            context: None,
        },
        1,
    );
    let now = player.snapshot().current.expect("a current title");
    assert_eq!(
        now.artist_refs,
        vec![credit("27", "Alpha"), credit("75", "Beta")]
    );
    let rows = player.queue_rows();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[1].artist_refs, vec![credit("9", "Gamma")]);
    player.shutdown();
}
