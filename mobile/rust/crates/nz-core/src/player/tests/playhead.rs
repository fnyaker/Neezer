//! **A position belongs to a row.** The engine's clock is the last voice's, and
//! on a phone's link the next one takes seconds to open: nothing may be kept,
//! sent or retried from it meanwhile. And the top-up of a station is asked off
//! the worker: nothing the person does waits behind it, and its answer is for
//! the list it was asked for. Every wait is on a gate the test opens or on what
//! the player says, never a clock.

use super::latest::{asked, hear, keys, play, pump_while, sounds};
use super::*;
use crate::player::Command;

const REFILL: &str = "/api/radio/next";

fn bench_of(dir: &TempDir, long: &[&str]) -> Bench {
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    for id in long {
        bench.track(id, &noise);
    }
    bench
}

/// « a » heard at `at` seconds.
fn play_at(player: &Player, sink: &mut nz_audio::ExternalSink, ids: &[&str], at: f64) {
    player.command(play(ids), 1);
    pump_while(sink, "« a » heard", || sounds(player, "a"));
    player.command(Command::Seek { s: at }, 2);
    pump_while(sink, "the seek heard", || {
        player.position().position_s > at + 0.1
    });
}

/// Old code: « b » was retried at 30 s, where « a » had been left, and its bar
/// said so from the failure on.
#[test]
fn a_title_that_did_not_open_is_retried_from_its_own_start() {
    let dir = TempDir::new("playhead-retry");
    let bench = bench_of(&dir, &["a", "b"]);
    bench.refuse("b", "409");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    play_at(&player, &mut sink, &["a", "b"], 30.0);
    player.command(Command::Next, 3);
    let mut furthest = 0.0f64;
    pump_while(&mut sink, "« b » heard after its retry", || {
        furthest = furthest.max(player.position().position_s);
        if player.lock().faults.retries() > 0 {
            bench.admit("b");
        }
        player.engine.position_of("b").is_some_and(|at| at > 0.02)
    });
    println!("MEASURE the bar of « b » while it was retried: {furthest:.2} s at most");
    assert!(
        furthest < 2.0,
        "« b » shown, or started, at {furthest:.1} s"
    );
    player.shutdown();
}

/// Old code: the tick sent « a »'s 30 s as the episode's position — past
/// `duration - 15`, so « Terminé » — and the pause sent it again.
#[test]
fn an_episode_still_opening_keeps_the_position_it_had() {
    let dir = TempDir::new("playhead-episode");
    let bench = bench_of(&dir, &["a", "ep"]);
    let gate = bench.hold("ep");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    play_at(&player, &mut sink, &["a"], 30.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![episode_ref("ep", 40)],
            start: 0,
            context: None,
        },
        3,
    );
    pump_while(&mut sink, "the episode asked", || {
        asked(&bench, "/api/stream/ep") == 1
    });
    // The worker's own tick is every second: at least one passes.
    let _ = pump(&mut sink, 1.5);
    player.command(Command::Pause, 4);
    let _ = pump(&mut sink, 0.5);
    let sent = bench.progress();
    assert!(sent.is_empty(), "sent before it was heard: {sent:?}");
    gate.open();
    player.shutdown();
}

/// The positions the server got for « ep », in order.
fn positions(bench: &Bench) -> Vec<f64> {
    bench
        .progress()
        .iter()
        .filter_map(|body| serde_json::from_str::<serde_json::Value>(body).ok())
        .filter(|body| body["episode_id"] == "ep" && body["finished"] == false)
        .filter_map(|body| body["position"].as_f64())
        .collect()
}

/// Leaving an episode in the middle sends where it was, BEHIND the row chosen:
/// the server does not answer the position, and « b » is asked before it.
/// Old code: nothing was sent, up to 15 s were lost.
fn an_episode_left_by(tag: &str, leave: impl FnOnce(&Player)) {
    let dir = TempDir::new(tag);
    let bench = bench_of(&dir, &["ep", "b"]);
    let (core, player) = core_and_player(&dir, bench.base());
    let owner = core.me().expect("signed in").user.id.to_string();
    let kept = || core.cache().pending_progress().pending(&owner).unwrap();
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![episode_ref("ep", 45), track_ref_of("b", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    pump_while(&mut sink, "the episode heard", || sounds(&player, "ep"));
    player.command(Command::Seek { s: 20.0 }, 2);
    pump_while(&mut sink, "the seek heard", || {
        player.position().position_s > 22.0
    });
    let left = player.position().position_s;
    let gate = bench.hold("/api/podcast/progress");
    let before = bench.requests();
    leave(&player);
    pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
    pump_while(&mut sink, "the position asked", || {
        asked(&bench, "/api/podcast/progress") > 0
    });
    let order: Vec<String> = bench
        .since(before)
        .iter()
        .map(|request| request.target().split('?').next().unwrap().to_owned())
        .collect();
    let at = |path: &str| order.iter().position(|target| target == path);
    assert!(
        at("/api/stream/b").is_none_or(|b| Some(b) < at("/api/podcast/progress")),
        "the position went before the row chosen: {order:?}"
    );
    assert_eq!(
        kept().len(),
        1,
        "kept on the device until the server has it"
    );
    gate.open();
    pump_while(&mut sink, "the position accepted", || kept().is_empty());
    let sent = positions(&bench);
    println!("MEASURE left at {left:.2} s, sent {sent:?}");
    assert!(
        sent.last().is_some_and(|last| (last - left).abs() < 1.5),
        "left at {left:.2} s, sent {sent:?}"
    );
    player.shutdown();
}

#[test]
fn next_in_the_middle_of_an_episode_sends_where_it_was() {
    an_episode_left_by("playhead-left-next", |player| {
        player.command(Command::Next, 3);
    });
}

#[test]
fn a_tap_elsewhere_in_the_middle_of_an_episode_sends_where_it_was() {
    an_episode_left_by("playhead-left-tap", |player| {
        player.command(play(&["b"]), 3);
    });
}

/// The stream dies in the middle and never comes back: the place it reached.
#[test]
fn an_episode_that_stops_on_an_error_sends_where_it_was() {
    let dir = TempDir::new("playhead-left-error");
    let bench = bench_of(&dir, &["ep", "a"]);
    let noise = Fixture::Noise45.write(dir.path());
    bench.cut("ep", noise.metadata().unwrap().len() as usize / 4);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            // What follows takes the player before any other save.
            tracks: vec![episode_ref("ep", 45), track_ref_of("a", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let at = || player.engine.position_of("ep").unwrap_or(0.0);
    pump_while(&mut sink, "the episode heard", || at() > 1.0);
    bench.refuse("ep", "409");
    // The periodic send first, the device pulling nothing meanwhile: the next
    // one is 15 s away, the end of what came 2.
    hear(&mut sink, "past the first seconds", || at() > 8.2);
    let asked = Instant::now();
    while positions(&bench).is_empty() {
        assert!(asked.elapsed().as_secs() < 60, "no periodic position");
        thread::sleep(Duration::from_millis(5));
    }
    let mut reached = 0.0f64;
    hear(&mut sink, "the stream dead", || {
        reached = reached.max(at());
        player.lock().faults.retries() > 0
    });
    pump_while(&mut sink, "the place it stopped at sent", || {
        positions(&bench).len() > 1
    });
    let sent = positions(&bench);
    println!("MEASURE stopped at {reached:.2} s, sent {sent:?}");
    assert!((sent[1] - reached).abs() < 1.0, "at {reached:.2}: {sent:?}");
    player.shutdown();
}

/// Old code: the next title's clock was sent for the episode, or nothing.
#[test]
fn an_episode_that_runs_into_the_next_row_is_finished() {
    let dir = TempDir::new("playhead-episode-end");
    let bench = bench_of(&dir, &["a"]);
    bench.track("ep", &Fixture::Silence8.write(dir.path()));
    let player = player_for(&dir, bench.base());
    player.preload_eagerly();
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![episode_ref("ep", 8), track_ref_of("a", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    pump_while(&mut sink, "« a » after the episode", || {
        sounds(&player, "a")
    });
    pump_while(&mut sink, "the episode finished", || {
        bench.progress().iter().any(|sent| {
            sent.contains(r#""episode_id":"ep""#) && sent.contains(r#""finished":true"#)
        })
    });
    player.shutdown();
}

/// Old code: the seek waited for the station's answer (the gate), the bar
/// already at its target.
#[test]
fn a_seek_and_a_removal_do_not_wait_for_a_stations_answer() {
    let dir = TempDir::new("playhead-refill");
    let bench = bench_of(&dir, &["a", "r1"]);
    bench.radio(&["r1"]);
    let gate = bench.hold(REFILL);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a"]), 1);
    pump_while(&mut sink, "the top-up asked", || asked(&bench, REFILL) == 1);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    player.command(Command::Seek { s: 20.0 }, 2);
    pump_while(&mut sink, "the seek heard, the top-up still out", || {
        player.position().position_s > 20.1
    });
    // The person empties the queue: the station must not start on its own.
    player.command(
        Command::Remove {
            index: 0,
            key: "a".to_owned(),
        },
        3,
    );
    gate.open();
    let heard = power_db(&pump(&mut sink, 1.5)[48_000..]);
    assert!(keys(&player).is_empty(), "{:?}", keys(&player));
    assert!(heard < -80.0, "music in an emptied queue, {heard:.1} dB");
    player.shutdown();
}

/// The top-up of the list that plays while « Lire » on an album is asked: same
/// choice, another list by the time it answers.
#[test]
fn a_late_top_up_is_not_added_to_the_list_that_replaced_its_own() {
    let dir = TempDir::new("playhead-late");
    let bench = bench_of(&dir, &["a", "b", "c", "d", "e", "r1"]);
    bench.track("x", &Fixture::Tone440.write(dir.path()));
    bench.radio(&["r1"]);
    bench.list("/api/album/al1", &["b", "c", "d", "e"]);
    let album = bench.hold("/api/album/al1");
    let station = bench.hold(REFILL);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["x", "a"]), 1);
    pump_while(&mut sink, "« x » heard", || sounds(&player, "x"));
    player.command(
        Command::PlayEntity {
            kind: "album".to_owned(),
            id: "al1".to_owned(),
            shuffle: false,
        },
        2,
    );
    pump_while(&mut sink, "the list, near its end, asks for more", || {
        asked(&bench, REFILL) == 1
    });
    album.open();
    pump_while(&mut sink, "the album plays", || sounds(&player, "b"));
    station.open();
    let _ = pump(&mut sink, 1.0);
    assert_eq!(keys(&player), ["b", "c", "d", "e"]);
    player.shutdown();
}

/// The queue runs out while its top-up is on its way: that same answer goes on
/// with the music, asked once.
#[test]
fn a_queue_that_runs_out_while_its_top_up_is_asked_goes_on_with_it() {
    let dir = TempDir::new("playhead-ran-out");
    let bench = bench_of(&dir, &["r1"]);
    bench.track("x", &Fixture::Tone440.write(dir.path()));
    bench.radio(&["r1"]);
    let gate = bench.hold(REFILL);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["x"]), 1);
    pump_while(&mut sink, "« x » ended", || {
        asked(&bench, REFILL) == 1 && !player.lock().state.playing()
    });
    let _ = pump(&mut sink, 0.5);
    assert_eq!(asked(&bench, REFILL), 1, "asked again at the end");
    gate.open();
    pump_while(&mut sink, "the station goes on", || sounds(&player, "r1"));
    player.shutdown();
}
