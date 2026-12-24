//! **The library player: the phone sends what the web sends.** Each test runs
//! what the native screens do for one action (the playlist page's
//! `NZPlaylistPlayer.play` → `PlayerCommand.PlayQueue`, the bar's « Suivant »,
//! the core's `StartRadio`) against the real server, and asserts the server's
//! own log of the requests equals the web player's recording of the same
//! action (`webapp/test/wire/contracts/playback/*.json`, made by `run.mjs` from
//! `components/Player.svelte`, actions in `webapp/test/wire/actions/playback.mjs`).
//! Inventory: `docs/parity/04-playback.md` (the row numbers below) and
//! `docs/parity/06-track-actions.md` row 31.
//!
//! The seed is the recorder's: `--audio <40 s of pink noise>` archives the
//! first twelve titles as that real FLAC (listed 177 s each), `--audio-gain
//! -6.2` gives them a known loudness, `--share-playlist` makes « Nuits d'été »,
//! a playlist of bench's own whose first twelve rows play for real. The
//! settings are the defaults of a fresh phone, which are the web's: FLAC (no
//! `q`), the silence trim on at -45 dB, normalisation off, no crossfade.
//!
//! Every test starts where the recorder starts (`run.mjs`): signed in, the
//! starred ids read, the list of playlists read and its offline warm over, then
//! « Nuits d'été »'s page open. The engine is pulled as a device's callback
//! pulls it (10 ms buffers in real time); every wait is on an event — the
//! player's own clock, a request the server logged.

mod common;

use std::path::PathBuf;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use common::{Bench, Wire};
use nz_core::core::Core;
use nz_core::player::{Command, Context, Player, TrackRef};

/// The same audio `playback.mjs` generates: 40 s of pink noise, mono 22 kHz —
/// short enough that the browser's `<audio>` takes the whole FLAC in at once
/// (a 180 s one kept its request open for the whole recording), long enough
/// that no action reaches its end.
fn noise() -> PathBuf {
    let ffmpeg = std::process::Command::new("ffmpeg")
        .arg("-version")
        .output()
        .is_ok_and(|out| out.status.success());
    assert!(
        ffmpeg,
        "ffmpeg is not on PATH: the server cannot measure or serve a title"
    );
    let dir = std::env::temp_dir().join(format!("nz-wire-playback-{}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("a dir for the noise");
    let flac = dir.join("noise.flac");
    if !flac.exists() {
        let made = std::process::Command::new("ffmpeg")
            .args(["-v", "error", "-y", "-f", "lavfi", "-i"])
            .arg("anoisesrc=d=40:c=pink:r=22050:a=0.3")
            .args(["-ac", "1"])
            .arg(&flac)
            .status()
            .expect("run ffmpeg");
        assert!(made.success(), "ffmpeg could not make the noise");
    }
    flac
}

fn bench(extra: &[&str]) -> Bench {
    let flac = noise().display().to_string();
    let mut args = vec![
        "--audio",
        flac.as_str(),
        "--audio-gain",
        "-6.2",
        "--share-playlist",
    ];
    args.extend_from_slice(extra);
    Bench::start(&args)
}

fn runtime() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime")
}

fn share_playlist(bench: &Bench) -> String {
    bench.ids["share"]["playlist"]
        .as_str()
        .unwrap_or_else(|| panic!("no playlist of archived titles in the seed: {}", bench.ids))
        .to_owned()
}

/// The recorder's state before an action, « Nuits d'été »'s page open
/// (`PlaylistModel.load`: the copy, then `GET /api/playlist/<id>`).
async fn on_the_page(bench: &Bench) -> (Arc<Core>, PathBuf, nz_core::playlist::Data) {
    let (core, dir) = bench.device("bench", "phone").await;
    // `NzLikes.refresh` (NzLikes.kt): the starred ids, once a session exists.
    core.favorite_ids().await.expect("the starred ids");
    bench.warm_at_once(&core);
    let from = bench.wire_mark();
    let tree = core
        .library_playlists()
        .await
        .expect("the list of playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    let id = share_playlist(bench);
    let _ = core.cached_playlist(&id);
    let page = core.playlist(&id).await.expect("the playlist page");
    assert!(page.rows.len() >= 12, "the twelve archived titles first");
    (Arc::new(core), dir, page)
}

/// `PlaylistPorts.kt`'s `NZPlaylistPlayer.ref`: a screen row as the queue's.
fn track_ref(row: &nz_core::lists::Row) -> TrackRef {
    TrackRef {
        key: row.key.clone(),
        id: row.id.clone(),
        title: row.title.clone(),
        artists: row.artists.clone(),
        album: row.album.clone(),
        album_id: row.album_id.clone(),
        artist_id: None,
        cover: row.cover.clone(),
        duration_s: row.duration_s,
        episode: false,
        liked: row.liked,
        artist_refs: row.artist_refs.clone(),
        source: None,
        gain: row.gain,
    }
}

/// A tap on row `start` of the page (`NZPlaylistPlayer.play`).
fn play_page(player: &Player, bench: &Bench, page: &nz_core::playlist::Data, start: u32) {
    player.command(
        Command::PlayQueue {
            tracks: page.rows.iter().map(track_ref).collect(),
            start,
            context: Some(Context {
                kind: "playlist".to_owned(),
                id: Some(share_playlist(bench)),
                title: None,
            }),
        },
        1,
    );
}

/// Renders 10 ms buffers in real time until `done()` holds.
fn pump_until(
    sink: &mut nz_audio::ExternalSink,
    seconds: f64,
    what: &str,
    mut done: impl FnMut() -> bool,
) {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    let mut next = Instant::now();
    let mut buffer = vec![0.0f32; 480 * 2];
    while !done() {
        assert!(Instant::now() < deadline, "never happened: {what}");
        sink.render(&mut buffer);
        next += Duration::from_millis(10);
        if let Some(wait) = next.checked_duration_since(Instant::now()) {
            thread::sleep(wait);
        } else {
            next = Instant::now();
        }
    }
}

/// The row at `index` is the one playing and its clock is past `s`.
fn sounding(player: &Player, index: u32, s: f64) -> bool {
    let snapshot = player.snapshot();
    let position = player.position();
    snapshot.index == Some(index) && position.playing && position.position_s > s
}

/// The server logged `method path…` since `mark` (an event, never a sleep).
fn logged(bench: &Bench, mark: usize, method: &str, prefix: &str) -> bool {
    bench
        .wire_since(mark, 0)
        .iter()
        .any(|wire| wire.m == method && wire.p.starts_with(prefix))
}

/// The requests as a reader checks them: covers left out, the background flag
/// spelled.
fn lines(wires: &[Wire]) -> Vec<String> {
    wires
        .iter()
        .filter(|wire| !wire.p.starts_with("/api/cover/"))
        .map(|wire| {
            let bg = if wire.h.contains_key("X-NS-Background") {
                " [bg]"
            } else {
                ""
            };
            let query: Vec<String> = wire
                .q
                .iter()
                .map(|(key, values)| format!("{key}={}", values.join(",")))
                .collect();
            format!("{} {}?{}{bg}", wire.m, wire.p, query.join("&"))
        })
        .collect()
}

fn cleanup(dir: PathBuf) {
    let _ = std::fs::remove_dir_all(dir);
}

/// [A1, A2, A9, A15, A16, A17] A cold tap on the first title
/// (`Player.svelte:1225` `loadTrackInner`): the stream with NO `q` (the web's
/// FLAC) and nothing in front of it, then — once it sounds — the silence
/// bounds of this title and of the next (the extra rung, plain requests), the
/// next title's head and whole file in the background 3 s later (the warm),
/// and its archive ask 4 s after it became next. No voice is opened for the
/// next title at the start of this one: its copy on the device will be it.
///
/// Old core: `?q=OPUS_320` on both streams, the next title's stream opened
/// (background) BEFORE the tapped one, and no `/audio/edges` at all — the
/// player kept its own `trim_silence = false` while the card showed ON.
// A plain test: the player owns a runtime, which may not be dropped inside
// another one's context; the core's own calls run on a runtime of the test.
#[test]
fn a_tap_sends_what_the_web_sends() {
    let bench = bench(&[]);
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(on_the_page(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let audio = player.audio();
    let mark = bench.wire_mark();

    let tapped = Instant::now();
    play_page(&player, &bench, &page, 0);
    let mut first_sound = None;
    let mut before_sound = 0;
    pump_until(&mut sink, 60.0, "the first title sounds", || {
        let heard = sounding(&player, 0, 0.0);
        if heard && first_sound.is_none() {
            first_sound = Some(tapped.elapsed());
            before_sound = lines(&bench.wire_since(mark, 0)).len();
        }
        sounding(&player, 0, 0.3)
    });
    pump_until(&mut sink, 30.0, "the next title's archive ask", || {
        logged(&bench, mark, "POST", "/api/download")
    });
    let sent = bench.wire_since(mark, 0);
    println!(
        "MEASURE tap: first sound {first_sound:?} after the tap, {before_sound} request(s) before it"
    );
    println!("MEASURE tap: {:#?}", lines(&sent));
    bench.assert_wire(mark, "playback/tap");
    assert_eq!(
        audio.quality,
        nz_core::player::Quality::Flac,
        "the web's default"
    );
    assert!(audio.trim_silence, "the web's default (`fade.trim`)");
    assert_eq!(
        before_sound, 1,
        "only the tapped title's stream goes before its first sound"
    );
    // The value a contract cannot hold: the ids. The tapped title, then its next.
    let first = &page.rows[0].id;
    let second = &page.rows[1].id;
    let streams: Vec<String> = sent
        .iter()
        .filter(|wire| wire.m == "GET" && wire.p.starts_with("/api/stream/"))
        .map(|wire| wire.p.clone())
        .collect();
    assert_eq!(
        streams,
        vec![
            format!("/api/stream/{first}"),
            format!("/api/stream/{second}/head"),
            format!("/api/stream/{second}"),
        ]
    );
    player.shutdown();
    cleanup(dir);
}

/// [A21, A9, A16, A17] « Suivant » once the first title has played a while and
/// the next one is on the device (`Player.svelte:748` `flushListen` and the
/// prefetch block): NO stream (the copy the warm kept plays), the first title's
/// listen, the bounds of the title after (the new current's are known), its
/// head and whole file in the background, its archive ask.
#[test]
fn next_sends_what_the_web_sends() {
    let bench = bench(&[]);
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(on_the_page(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let from = bench.wire_mark();
    play_page(&player, &bench, &page, 0);
    pump_until(&mut sink, 60.0, "the first title sounds", || {
        sounding(&player, 0, 0.3)
    });
    pump_until(&mut sink, 30.0, "the next title's archive ask", || {
        logged(&bench, from, "POST", "/api/download")
    });
    // `run.mjs` waits for the page to go quiet between setup and run.
    let mut seen = bench.wire_since(from, 0).len();
    let mut since = Instant::now();
    pump_until(&mut sink, 30.0, "quiet", || {
        let now = bench.wire_since(from, 0).len();
        if now != seen {
            seen = now;
            since = Instant::now();
        }
        since.elapsed() >= common::WIRE_QUIET
    });
    let mark = bench.wire_mark();

    let tapped = Instant::now();
    player.command(Command::Next, 2);
    let mut first_sound = None;
    pump_until(&mut sink, 60.0, "the second title sounds", || {
        let heard = sounding(&player, 1, 0.0);
        if heard && first_sound.is_none() {
            first_sound = Some(tapped.elapsed());
        }
        sounding(&player, 1, 0.3)
    });
    pump_until(&mut sink, 30.0, "the listen and the archive ask", || {
        logged(&bench, mark, "POST", "/api/listen") && logged(&bench, mark, "POST", "/api/download")
    });
    let sent = bench.wire_since(mark, 0);
    println!("MEASURE next: first sound {first_sound:?} after the tap");
    println!("MEASURE next: {:#?}", lines(&sent));
    bench.assert_wire(mark, "playback/next");
    let third = &page.rows[2].id;
    assert!(
        sent.iter()
            .any(|wire| wire.p == format!("/api/audio/edges/{third}")),
        "the bounds asked are the title after the new current"
    );
    player.shutdown();
    cleanup(dir);
}

/// [A2, A10, A20] The web's 256 and 192: a tap streams the real transcode at the
/// rung chosen, the same title goes on at the next one chosen, and what the
/// device keeps is filed under its own rung. With the normalisation on, the
/// page's own rows say the loudness of the whole window: no `POST /api/gains`
/// at all (1 before they were read).
#[test]
fn the_web_s_middle_rungs_play_and_a_listed_loudness_is_not_asked() {
    use nz_core::player::{Normalization, Quality};
    let bench = bench(&[]);
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(on_the_page(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let choose = |quality: Quality| {
        let mut audio = player.audio();
        audio.quality = quality;
        audio.normalization = Normalization::High;
        player.set_audio(audio);
    };
    let first = page.rows[0].id.clone();
    let streamed = |mark: usize, rung: &str| {
        bench.wire_since(mark, 0).iter().any(|wire| {
            wire.p == format!("/api/stream/{first}")
                && wire.q.get("q").is_some_and(|q| q == &vec![rung.to_owned()])
        })
    };
    let mark = bench.wire_mark();
    choose(Quality::Opus256);
    play_page(&player, &bench, &page, 0);
    pump_until(&mut sink, 60.0, "the title sounds at 256", || {
        sounding(&player, 0, 0.3) && streamed(mark, "OPUS_256")
    });
    assert_eq!(player.snapshot().current.expect("a title").quality, "256");
    choose(Quality::Opus192);
    pump_until(&mut sink, 60.0, "the same title goes on at 192", || {
        streamed(mark, "OPUS_192")
    });
    let at = player.position().position_s;
    pump_until(&mut sink, 60.0, "it still plays", || {
        sounding(&player, 0, at + 0.5)
    });
    // The next title comes whole at the rung chosen, and is kept under its name.
    let next = nz_model::TrackId::new(&page.rows[1].id);
    let kept = |quality| {
        let found = core.cache().play_cache().lookup(&next, quality);
        found.ok().flatten().is_some()
    };
    pump_until(&mut sink, 60.0, "the next title on the device", || {
        kept(nz_model::Quality::Opus192)
    });
    assert!(!kept(nz_model::Quality::Opus320) && !kept(nz_model::Quality::Opus128));
    player.command(Command::Next, 2);
    pump_until(&mut sink, 60.0, "the second title sounds", || {
        sounding(&player, 1, 0.3)
    });
    let sent = lines(&bench.wire_since(mark, 0));
    println!("MEASURE middle rungs: {sent:#?}");
    let gains = |line: &&String| line.starts_with("POST /api/gains");
    assert_eq!(sent.iter().filter(gains).count(), 0, "every row said it");
    player.shutdown();
    cleanup(dir);
}

/// An episode left in the middle (`Player.svelte#leaveLoadedEpisode`): its place
/// reaches the server behind the title chosen, with the listen. ONE
/// `POST /api/podcast/progress`, no more.
#[test]
fn leaving_an_episode_sends_what_the_web_sends() {
    let bench = bench(&["--podcasts"]);
    let runtime = runtime();
    let show = bench.ids["podcast"]["show"]
        .as_str()
        .expect("the seed's show")
        .to_owned();
    let web = runtime.block_on(common::raw_client(&bench, "bench"));
    let (core, dir, _) = runtime.block_on(on_the_page(&bench));
    let page = runtime.block_on(core.show(&show)).expect("the show page");
    let first = page.episodes[0].id.clone();
    // It resumes at 20 s of the 40 the file holds, as in the recording.
    runtime
        .block_on(web.save_podcast_progress(&first, 20, 40, false))
        .expect("another device's position");
    assert!(runtime.block_on(core.sync_progress_once()), "pulled");
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let from = bench.wire_mark();
    player.command(
        Command::PlayQueue {
            tracks: page
                .episodes
                .iter()
                .map(|episode| TrackRef {
                    key: episode.id.clone(),
                    id: episode.id.clone(),
                    title: episode.title.clone(),
                    duration_s: episode.duration_s,
                    episode: true,
                    ..TrackRef::default()
                })
                .collect(),
            start: 0,
            context: None,
        },
        1,
    );
    pump_until(&mut sink, 60.0, "the episode sounds where it was", || {
        sounding(&player, 0, 20.3)
    });
    let mut seen = bench.wire_since(from, 0).len();
    let mut since = Instant::now();
    pump_until(&mut sink, 30.0, "quiet", || {
        let now = bench.wire_since(from, 0).len();
        if now != seen {
            seen = now;
            since = Instant::now();
        }
        since.elapsed() >= common::WIRE_QUIET
    });
    let mark = bench.wire_mark();
    player.command(Command::Next, 2);
    pump_until(&mut sink, 60.0, "the place and the listen", || {
        logged(&bench, mark, "POST", "/api/podcast/progress")
            && logged(&bench, mark, "POST", "/api/listen")
    });
    println!("MEASURE leave: {:#?}", lines(&bench.wire_since(mark, 0)));
    bench.assert_wire(mark, "playback/leave-episode");
    let server = runtime
        .block_on(web.podcast_progress())
        .expect("the server's map");
    let place = server.progress[&first].position;
    assert!(
        (20..26).contains(&place),
        "the place it was left at: {place}"
    );
    player.shutdown();
    cleanup(dir);
}

/// [06-track-actions 31] « Lancer la radio » on a title, nothing playing
/// (`actions.js:870` `startTrackRadio`): the station is asked FIRST and nothing
/// plays until it answers; then the seed sounds, first of the new queue
/// (`Command::StartTrackRadio`, the row travelling with it: the station's answer
/// never holds its own seed). `--archived` gives the library the vectors a
/// station is drawn from (the bounds are `tap`'s, left out of this contract).
///
/// Old core: `StartRadio` on a row not playing played the station's FIRST
/// title, not the seed (an empty queue holds no seed to put first), with
/// `?q=OPUS_320` and the next one's voice opened at once; the menu's own path
/// (`TrackActionsPorts.startRadio`, a one-row `PlayQueue`) streamed the seed
/// BEFORE asking the station.
#[test]
fn a_radio_from_a_title_sends_what_the_web_sends() {
    let bench = bench(&["--archived"]);
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(on_the_page(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let seed = page.rows[0].id.clone();
    let mark = bench.wire_mark();

    player.command(
        Command::StartTrackRadio {
            seed: track_ref(&page.rows[0]),
        },
        1,
    );
    pump_until(&mut sink, 60.0, "the seed sounds", || {
        sounding(&player, 0, 0.3)
    });
    let sent = bench.wire_since(mark, 0);
    println!("MEASURE radio: {:#?}", lines(&sent));
    bench.assert_wire(mark, "playback/radio");
    let snapshot = player.snapshot();
    assert_eq!(snapshot.context_kind.as_deref(), Some("radio"));
    assert!(snapshot.len > 1, "the seed, then the station");
    assert_eq!(
        sent.iter()
            .find(|wire| wire.p.starts_with("/api/stream/"))
            .map(|wire| wire.p.clone()),
        Some(format!("/api/stream/{seed}")),
        "the seed is what sounds"
    );
    player.shutdown();
    cleanup(dir);
}

/// A playlist goes on where it was left, on another device: a title played
/// twenty seconds in, a pause that lasts, ONE `PUT …/resume` — and the second
/// phone opens the page, reads the title and the second, and « Reprendre »
/// (`NZPlaylistPlayer.playAt`: one `PlayAt`) sounds from there and
/// nowhere before.
#[test]
fn a_playlist_goes_on_where_it_was_left_on_another_device() {
    let bench = bench(&[]);
    let runtime = runtime();
    let id = share_playlist(&bench);
    let resume = format!("/api/playlist/{id}/resume");
    let (core, dir, page) = runtime.block_on(on_the_page(&bench));
    assert_eq!(core.playlist_left(&id), None, "never begun");
    let player = Player::open(Arc::clone(&core)).expect("the player");
    nz_core::playlist::watch(&core, &player);
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mark = bench.wire_mark();
    play_page(&player, &bench, &page, 1);
    pump_until(&mut sink, 60.0, "the second title sounds", || {
        sounding(&player, 1, 0.3)
    });
    player.command(Command::Seek { s: 20.0 }, 2);
    pump_until(&mut sink, 60.0, "it is twenty seconds in", || {
        sounding(&player, 1, 20.2)
    });
    player.command(Command::Pause, 3);
    pump_until(&mut sink, 60.0, "the bookmark is sent", || {
        logged(&bench, mark, "PUT", &resume)
    });
    let puts = || {
        bench
            .wire_since(mark, 0)
            .iter()
            .filter(|wire| wire.m == "PUT")
            .count()
    };
    assert_eq!(puts(), 1, "one request for the whole listening");
    let here = core.playlist_left(&id).expect("this device knows at once");
    assert_eq!(
        (here.index, here.title.as_str()),
        (1, page.rows[1].title.as_str())
    );
    player.shutdown();
    drop(player);
    cleanup(dir);

    let (core, dir, page) = runtime.block_on(on_the_page(&bench));
    let left = core.playlist_left(&id).expect("the other device knows");
    println!("MEASURE resume: {left:?}, {} PUT", puts());
    assert_eq!((left.index, left.at_s), (1, here.at_s));
    assert!((20..30).contains(&left.at_s), "{left:?}");
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let at = f64::from(left.at_s);
    // The app's ONE command: a play then a seek has a moment at 0 s between.
    player.command(
        Command::PlayAt {
            tracks: page.rows.iter().map(track_ref).collect(),
            start: left.index,
            at_s: at,
            context: Some(Context {
                kind: "playlist".to_owned(),
                id: Some(id.clone()),
                title: None,
            }),
        },
        1,
    );
    let mut lowest = f64::MAX;
    pump_until(&mut sink, 60.0, "« Reprendre » sounds from there", || {
        if player.position().playing {
            lowest = lowest.min(player.position().position_s);
        }
        sounding(&player, 1, at + 0.5)
    });
    assert!(
        lowest >= at - 0.5,
        "nothing of the start was heard: {lowest}"
    );
    player.shutdown();
    cleanup(dir);

    // A third device that never opened the page: a card, the search, the car.
    let (core, dir) = runtime.block_on(bench.device("bench", "car"));
    let core = Arc::new(core);
    let said = Arc::new(Said::default());
    core.subscribe_resumed(Arc::clone(&said) as Arc<dyn nz_core::playlist::ResumedSink>);
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let start = |kind: &str| Command::PlayEntity {
        kind: kind.to_owned(),
        id: id.clone(),
        shuffle: false,
    };
    player.command(Command::SetShuffle { on: true }, 1);
    let read = bench.wire_mark();
    player.command(start("playlist"), 2);
    let mut lowest = f64::MAX;
    pump_until(&mut sink, 60.0, "the card goes on from there", || {
        if player.position().playing {
            lowest = lowest.min(player.position().position_s);
        }
        sounding(&player, 1, at + 0.5)
    });
    assert!(lowest >= at - 0.5, "the start was heard: {lowest}");
    assert!(
        !player.snapshot().shuffle,
        "a place in the list's own order"
    );
    let title = page.rows[1].title.clone();
    assert_eq!(*said.0.lock().unwrap(), [(id.clone(), title)]);
    let page_of = format!("/api/playlist/{id}");
    let reads = || {
        let asked = bench.wire_since(read, 0);
        asked.iter().filter(|wire| wire.p == page_of).count()
    };
    assert_eq!(reads(), 1);

    // Another player is driven from here: that one keeps the bookmark.
    player.command(Command::Pause, 3);
    runtime.block_on(core.playlist(&id)).expect("its page");
    nz_core::playlist::watch(&core, &player);
    let writes = bench.wire_mark();
    let sent = Arc::new(std::sync::Mutex::new(Vec::new()));
    let wire = Arc::clone(&sent);
    player.set_driver(Some(Arc::new(move |command| {
        wire.lock().unwrap().push(command);
    })));
    player.command(start("playlist"), 4);
    pump_until(&mut sink, 60.0, "the other one starts", || {
        !sent.lock().unwrap().is_empty()
    });
    let first = match &sent.lock().unwrap()[..] {
        [nz_core::player::Errand::Send(nz_player::Command::PlayQueue { args })] => {
            (args.start, args.at)
        }
        other => panic!("one command: {other:?}"),
    };
    assert_eq!(first, (1, Some(at)), "where it was left");
    play_page(&player, &bench, &page, 3);
    player.command(Command::Pause, 5);
    let from = Instant::now();
    pump_until(&mut sink, 60.0, "a pause that lasts", || {
        from.elapsed() > Duration::from_secs(4)
    });
    let own = core.playlist_left(&id).expect("its own copy");
    assert_eq!(own.index, 1, "not what the other one plays");
    assert!(
        !logged(&bench, writes, "PUT", &resume),
        "nothing is written"
    );
    player.set_driver(None);

    let read = bench.wire_mark();
    player.command(start("playlist-top"), 6);
    pump_until(&mut sink, 60.0, "« Depuis le début »", || {
        sounding(&player, 0, 0.3)
    });
    assert!(!logged(&bench, read, "GET", &page_of), "the list is there");
    player.shutdown();
    cleanup(dir);
}

#[derive(Default)]
struct Said(std::sync::Mutex<Vec<(String, String)>>);

impl nz_core::playlist::ResumedSink for Said {
    fn resumed(&self, id: &str, title: &str) {
        let one = (id.to_owned(), title.to_owned());
        self.0.lock().unwrap().push(one);
    }
}
