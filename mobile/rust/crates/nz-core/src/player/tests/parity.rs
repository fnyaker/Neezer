//! What the web player does and this one did not (`docs/parity/04-playback.md`):
//! the quality of the title playing, a seek the server cannot answer, a queue
//! restored paused, a tunnel, and a top-up asked before the last title.

use super::latest::{asked, keys, play, play_only, pump_while, sounds};
use super::*;
use crate::player::{Command, PlayState, Quality};

fn bench_of(dir: &TempDir, ids: &[&str]) -> Bench {
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    for id in ids {
        bench.track(id, &noise);
    }
    bench
}

fn choose(player: &Player, quality: Quality) {
    let mut audio = player.audio();
    audio.quality = quality;
    player.set_audio(audio);
}

/// A20, `Player.svelte#switchQuality`: the title playing goes on at the quality
/// just chosen, with no silence and no jump, on one more stream; back to a
/// lower one, what the device holds is enough. The queue does not move.
#[test]
fn the_quality_chosen_is_the_one_heard_in_the_same_title() {
    let dir = TempDir::new("parity-quality");
    let bench = bench_of(&dir, &["a", "b"]);
    bench.track("b", &Fixture::Silence8.write(dir.path()));
    bench.slice("a", &Fixture::Noise45.write(dir.path()));
    bench.state.sliced.lock().unwrap().insert("a".to_owned());
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    choose(&player, Quality::Opus64);
    player.command(play_only(&["a", "b"]), 1);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    let _ = pump(&mut sink, 1.0);
    let before = player.position().position_s;
    let streams = asked(&bench, "/api/stream/a");
    choose(&player, Quality::Flac);
    let mut quietest = f64::MAX;
    let mut last = before;
    pump_while_heard(&mut sink, "« a » at the quality chosen", |heard| {
        quietest = quietest.min(power_db(heard));
        let at = player.position().position_s;
        assert!((-0.05..0.5).contains(&(at - last)), "{last} then {at}");
        last = at;
        player.engine.playing_quality() == Some(nz_audio::Quality::Flac)
    });
    println!("MEASURE quality change: quietest 100 ms {quietest:.1} dB");
    assert!(quietest > -45.0, "a hole of {quietest:.1} dB");
    assert_eq!(
        asked(&bench, "/api/stream/a"),
        streams + 1,
        "{:?}",
        bench.recorded()
    );
    assert_eq!(player.snapshot().index, Some(0));

    // The whole FLAC is on the device: 128 kbit/s has nothing to save.
    player.command(Command::Next, 2);
    pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
    pump_while(&mut sink, "its FLAC on the device", || {
        player.on_device("b")
    });
    let streams = asked(&bench, "/api/stream/b");
    choose(&player, Quality::Opus128);
    let _ = pump(&mut sink, 0.5);
    assert_eq!(asked(&bench, "/api/stream/b"), streams);
    assert!(sounds_at_all(&player, "b"));
    player.shutdown();
}

fn sounds_at_all(player: &Player, id: &str) -> bool {
    player.engine.current_id().as_deref() == Some(id)
        && player.snapshot().state == PlayState::Playing
}

/// Pumps 100 ms at a time until `done` of what was heard.
fn pump_while_heard(
    sink: &mut nz_audio::ExternalSink,
    what: &str,
    mut done: impl FnMut(&[f32]) -> bool,
) {
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        assert!(Instant::now() < deadline, "never happened: {what}");
        let heard = pump(sink, 0.1);
        if done(&heard) {
            return;
        }
    }
}

/// A20: a quality the server does not answer leaves the title as it is, and
/// says it is for the next one.
#[test]
fn a_quality_that_does_not_come_is_said_for_the_next_title() {
    let dir = TempDir::new("parity-quality-kept");
    let bench = bench_of(&dir, &["a", "b"]);
    let player = player_for(&dir, bench.base());
    let said = Arc::new(Said::default());
    player.subscribe(Arc::clone(&said) as _);
    let (_, mut sink) = player.take_sink().expect("the sink");
    choose(&player, Quality::Opus64);
    player.command(play_only(&["a", "b"]), 1);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    bench.refuse("a", "502");
    choose(&player, Quality::Flac);
    pump_while(&mut sink, "the quality is said to be for later", || {
        said.faults()
            .contains(&"Qualité appliquée au prochain titre".to_owned())
    });
    assert!(sounds_at_all(&player, "a"));
    assert_eq!(
        player.engine.playing_quality(),
        Some(nz_audio::Quality::Opus64)
    );
    player.shutdown();
}

#[derive(Default)]
struct Said(Mutex<Vec<String>>);

impl Said {
    fn faults(&self) -> Vec<String> {
        self.0.lock().unwrap().clone()
    }
}

impl crate::player::Sink for Said {
    fn on_snapshot(&self, _: crate::player::Snapshot) {}
    fn on_queue_changed(&self, _: u64) {}
    fn on_fault(&self, cause: String) {
        self.0.lock().unwrap().push(cause);
    }
}

/// A8, `Player.svelte#startSeekChase`: a seek the server refuses while it still
/// writes the title. The title goes on where it was heard and the bar comes
/// back to it. Old code: the refusal was read as the title's own failure, and
/// the queue passed to the next one.
#[test]
fn a_seek_the_server_refuses_leaves_the_title_playing() {
    let dir = TempDir::new("parity-seek");
    let bench = bench_of(&dir, &["a", "b"]);
    let _rest = bench.writing("a", 400_000, 400);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play_only(&["a", "b"]), 1);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    player.command(Command::Seek { s: 40.0 }, 2);
    assert!(player.position().position_s > 39.0, "the bar answers");
    pump_while(&mut sink, "the bar back where the title is heard", || {
        asked(&bench, "/api/stream/a/ready") > 0 && player.position().position_s < 20.0
    });
    let at = player.position().position_s;
    let heard = power_db(&pump(&mut sink, 0.5));
    assert!(heard > -45.0, "{heard:.1} dB");
    assert!(player.position().position_s > at, "it goes on");
    assert!(sounds_at_all(&player, "a"));
    assert_eq!(player.snapshot().index, Some(0));
    assert_eq!(player.snapshot().error, None);
    bench.written();
    player.shutdown();
}

/// A7, the web's `preload="none"`: a queue restored paused asks nothing for a
/// title that is not on the device; the press on play opens it where it was
/// left, once.
#[test]
fn a_queue_restored_paused_asks_nothing_before_play() {
    let dir = TempDir::new("parity-restore");
    let bench = bench_of(&dir, &["a", "b"]);
    let left = {
        // Still being written: never whole on the device.
        let _rest = bench.writing("a", 400_000, 409);
        let player = player_for(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(play_only(&["a", "b"]), 1);
        pump_while(&mut sink, "« a » heard for a while", || {
            player.position().position_s > 3.0
        });
        player.command(Command::Pause, 2);
        let _ = pump(&mut sink, 0.2);
        let left = player.position().position_s;
        player.shutdown();
        left
    };
    bench.written();
    let from = bench.requests();
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    // Past two ticks of the worker: whatever it had to ask, it asked.
    let silent = power_db(&pump(&mut sink, 2.5));
    assert!(silent < -80.0);
    let audio = |request: &Recorded| request.target().starts_with("/api/stream/");
    let early: Vec<Recorded> = bench.since(from).into_iter().filter(audio).collect();
    assert!(early.is_empty(), "{early:?}");
    let shown = player.position().position_s;
    assert!((shown - left).abs() < 1.5, "{shown} for {left}");
    assert_eq!(player.snapshot().state, PlayState::Paused);

    player.command(Command::Play, 3);
    pump_while(&mut sink, "« a » heard where it was left", || {
        player.engine.current_id().as_deref() == Some("a")
            && player.position().position_s > shown + 0.1
    });
    assert!(player.position().position_s < shown + 5.0);
    player.shutdown();
}

/// A4, `Player.svelte#recoverPlayback`'s `netWaiting`: the link goes in the
/// middle of a title. It waits with its cause and goes on by itself, where it
/// was, when the link is back. Old code: 17 s of ladder, then a pause.
#[test]
fn a_title_cut_by_a_tunnel_goes_on_by_itself_after_it() {
    let dir = TempDir::new("parity-tunnel");
    let bench = bench_of(&dir, &["a", "b"]);
    bench.slice("a", &Fixture::Noise45.write(dir.path()));
    bench.state.sliced.lock().unwrap().insert("a".to_owned());
    let _rest = bench.writing("a", 100_000, 409);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play_only(&["a", "b"]), 1);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    offline(&core);
    // The connection dies with the link: the body ends there.
    bench.written();
    let deadline = Instant::now() + Duration::from_secs(60);
    while player.snapshot().state != PlayState::Buffering {
        assert!(
            Instant::now() < deadline,
            "never waited: {:?} at {:?}",
            player.snapshot().error,
            player.position()
        );
        let _ = pump(&mut sink, 0.1);
    }
    let at = player.position().position_s;
    // Longer than the whole old ladder's first steps, by the player's own
    // count: it is not retrying, it waits.
    assert_eq!(player.lock().faults.retries(), 0);
    assert_eq!(player.snapshot().index, Some(0));
    assert!(player.snapshot().error.is_some(), "it says why");
    let from = bench.requests();

    online(&core);
    pump_while(&mut sink, "« a » goes on by itself", || {
        player.engine.current_id().as_deref() == Some("a")
            && player.position().position_s > at + 0.1
            && player.snapshot().state == PlayState::Playing
    });
    assert!(player.position().position_s < at + 5.0, "where it was");
    let streams = bench
        .since(from)
        .iter()
        .filter(|request| request.target().split('?').next() == Some("/api/stream/a"))
        .count();
    assert!((1..=2).contains(&streams), "{streams} streams");
    player.shutdown();
}

/// A24, `lib/topup.js`: an endless queue asks for more with two titles still to
/// play behind the one heard, the rows are appended, and the playhead stays.
#[test]
fn a_station_is_refilled_before_its_last_title() {
    let dir = TempDir::new("parity-topup");
    let bench = bench_of(&dir, &["a", "b", "c", "d", "r1", "r2"]);
    bench.radio(&["r1", "r2"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a", "b", "c", "d"]), 1);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    assert_eq!(asked(&bench, "/api/radio/next"), 0, "three behind it");
    player.command(Command::Next, 2);
    pump_while(&mut sink, "the refill", || keys(&player).len() == 6);
    pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
    assert_eq!(keys(&player), ["a", "b", "c", "d", "r1", "r2"]);
    assert_eq!(player.snapshot().index, Some(1));
    assert_eq!(asked(&bench, "/api/radio/next"), 1);
    player.shutdown();
}

/// A24: a refill that fails while titles remain is nobody's business; one that
/// brings nothing new is not asked again on the next title.
#[test]
fn a_refill_that_brings_nothing_is_silent_and_not_repeated() {
    let dir = TempDir::new("parity-dry");
    let bench = bench_of(&dir, &["a", "b", "c"]);
    bench.radio(&["a", "b", "c"]);
    bench.state.radio_down.store(true, Ordering::SeqCst);
    let player = player_for(&dir, bench.base());
    let said = Arc::new(Said::default());
    player.subscribe(Arc::clone(&said) as _);
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a", "b", "c"]), 1);
    pump_while(&mut sink, "« a » heard, its refill refused", || {
        sounds(&player, "a") && asked(&bench, "/api/radio/next") > 0
    });
    let _ = pump(&mut sink, 0.5);
    assert!(said.faults().is_empty(), "{:?}", said.faults());

    bench.state.radio_down.store(false, Ordering::SeqCst);
    let before = asked(&bench, "/api/radio/next");
    player.command(Command::Next, 2);
    pump_while(&mut sink, "« b » heard, asked again", || {
        sounds(&player, "b") && asked(&bench, "/api/radio/next") == before + 1
    });
    let _ = pump(&mut sink, 0.5);
    player.command(Command::Next, 3);
    pump_while(&mut sink, "« c » heard", || sounds(&player, "c"));
    let _ = pump(&mut sink, 0.5);
    assert_eq!(
        asked(&bench, "/api/radio/next"),
        before + 1,
        "nothing new at this length: not asked again"
    );
    assert!(said.faults().is_empty(), "{:?}", said.faults());
    player.shutdown();
}

/// The `/flow/next` bodies asked so far.
fn flow_bodies(bench: &Bench) -> Vec<serde_json::Value> {
    bench
        .recorded()
        .into_iter()
        .filter(|request| request.path == "/api/flow/next")
        .map(|request| serde_json::from_str(&request.body).expect("a JSON body"))
        .collect()
}

fn flow_started(player: &Player, sink: &mut nz_audio::ExternalSink) {
    player.command(Command::StartFlow { style: None }, 1);
    pump_while(sink, "the Flow", || {
        player.snapshot().state == PlayState::Playing && player.snapshot().len == 2
    });
}

/// H10, `flow.js`'s `PICK_N`: a refill asks two titles, the next one and the
/// reserve; the reserve plays the moment « Suivant » goes faster than the next
/// pick, which then lands behind it. Old code asked one, and that press left
/// silence until the server answered.
#[test]
fn a_next_faster_than_the_flows_pick_plays_the_reserve() {
    let dir = TempDir::new("parity-flow-reserve");
    let bench = bench_of(&dir, &["f1", "f2", "f3", "f4", "f5"]);
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&["f3", "f4"]);
    // The server may offer the reserve again: it is queued once.
    bench.flow_batch(&["f4", "f5"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    flow_started(&player, &mut sink);
    player.command(Command::Next, 2);
    pump_while(&mut sink, "the pick", || {
        keys(&player) == ["f1", "f2", "f3"]
    });
    assert_eq!(flow_bodies(&bench)[1]["n"], 2);

    let gate = bench.hold("/api/flow/next");
    player.command(Command::Next, 3);
    pump_while(&mut sink, "« f3 » heard", || sounds(&player, "f3"));
    pump_while(&mut sink, "the next pick on its way", || {
        flow_bodies(&bench).len() == 3
    });
    player.command(Command::Next, 4);
    // The server still has not answered.
    pump_while(&mut sink, "the reserve heard", || sounds(&player, "f4"));
    assert_eq!(keys(&player), ["f1", "f2", "f3", "f4"]);
    gate.open();
    pump_while(&mut sink, "the pick behind it", || {
        keys(&player) == ["f1", "f2", "f3", "f4", "f5"]
    });
    assert_eq!(player.engine.current_id().as_deref(), Some("f4"));
    player.shutdown();
}

/// H10, `flow.js`'s `LAST_TRY`: a pick that brought nothing is tried once more
/// 20 s before the end of the last title, and the music goes on.
#[test]
fn a_flow_whose_pick_failed_tries_once_more_before_the_end() {
    let dir = TempDir::new("parity-flow-late");
    let bench = bench_of(&dir, &["f1", "f2", "f3"]);
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&[]);
    bench.flow_batch(&[]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    flow_started(&player, &mut sink);
    player.command(Command::Next, 2);
    pump_while(&mut sink, "« f2 » heard", || sounds(&player, "f2"));
    // Far from the end: asked at the title's start, and not again.
    let _ = pump(&mut sink, 2.5);
    let early = flow_bodies(&bench).len();
    player.command(Command::Seek { s: 27.0 }, 3);
    pump_while(&mut sink, "the last try", || {
        flow_bodies(&bench).len() == early + 1
    });
    // One: the ticks after it ask nothing, though it brought nothing either.
    let _ = pump(&mut sink, 2.5);
    assert_eq!(flow_bodies(&bench).len(), early + 1);
    player.shutdown();
}

/// « Plus / moins comme ça » drops the reserve the PLAYER holds too: it was
/// chosen before the press, and a pick that then fails must not play it.
#[test]
fn a_press_drops_the_reserve_the_player_holds() {
    let dir = TempDir::new("parity-flow-press");
    let bench = bench_of(&dir, &["f1", "f2", "f3", "old", "new"]);
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&["f3", "old"]);
    bench.flow_batch(&["new"]);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    flow_started(&player, &mut sink);
    player.command(Command::Next, 2);
    pump_while(&mut sink, "the pick", || {
        keys(&player) == ["f1", "f2", "f3"]
    });

    let runtime = tokio::runtime::Runtime::new().expect("a runtime");
    let next = runtime
        .block_on(core.flow_feedback(crate::home::FlowFeedback::Less))
        .expect("the press");
    assert_eq!(next.map(|card| card.key).as_deref(), Some("new"));
    // Its pick is not queued yet, and the one after it brings nothing.
    player.command(Command::Next, 3);
    pump_while(&mut sink, "« f3 » heard", || sounds(&player, "f3"));
    pump_while(&mut sink, "the pick that brings nothing", || {
        flow_bodies(&bench).len() >= 4
    });
    let _ = pump(&mut sink, 2.5);
    assert!(!keys(&player).contains(&"old".to_owned()));
    player.shutdown();
}

/// `flow.js#nudgeEnergy` from « Libre »: the first step leaves from the energy
/// the server measured on the title playing, not from the middle notch.
#[test]
fn from_libre_the_first_step_leaves_from_the_title_playing() {
    let dir = TempDir::new("parity-flow-energy");
    let bench = bench_of(&dir, &["f1", "f2"]);
    bench.flow_batch(&["f1", "f2"]);
    *bench.state.energy.lock().unwrap() = Some(0.9);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    flow_started(&player, &mut sink);
    assert_eq!(core.nudge_energy(-1), Some(0.7), "down from 0.9");
    player.shutdown();
}
