//! **The person's last press wins, on what is shown and on what is heard.**
//!
//! The owner's report: « quand on skippait des sons, ça avait des fois tendance
//! à revenir sur un son d'avant, peut-être quand ça le charge ». A press moves
//! the machine at once; the engine's news (a start, an end, a failure) and the
//! network's answers come later, and some of them are about the sound from
//! BEFORE the press. Each test holds the worker or a stream so the late news
//! lands exactly after the press, and the last one mixes everything at random.

use std::collections::{HashMap, HashSet};

use super::*;
use crate::player::{Command, Job, Snapshot};

/// Records what a listener is told, and can hold the player's WORKER inside its
/// own callback: whatever is sent meanwhile is read in order once let go. The
/// thread that presses is never held.
#[derive(Default)]
struct Screen {
    told: Mutex<Vec<(u64, Option<u32>)>>,
    gate: Mutex<Option<Arc<Gate>>>,
    held: AtomicBool,
}

impl crate::player::Sink for Screen {
    fn on_snapshot(&self, snapshot: Snapshot) {
        self.told
            .lock()
            .unwrap()
            .push((snapshot.version, snapshot.index));
        if thread::current().name() == Some("nz-player") {
            let gate = self.gate.lock().unwrap().take();
            if let Some(gate) = gate {
                self.held.store(true, Ordering::SeqCst);
                gate.wait();
            }
        }
    }

    fn on_queue_changed(&self, _version: u64) {}

    fn on_fault(&self, _cause: String) {}
}

struct Rig {
    _dir: TempDir,
    bench: Bench,
    player: Arc<Player>,
    sink: nz_audio::ExternalSink,
    screen: Arc<Screen>,
}

/// `ids` served from `fixture`; a row of `cold` is served by nobody.
fn rig(ids: &[&str], fixture: Fixture) -> Rig {
    let dir = TempDir::new("burst");
    let bench = Bench::start();
    let path = fixture.write(dir.path());
    for id in ids {
        bench.track(id, &path);
    }
    let (core, player) = core_and_player(&dir, bench.base());
    // The warmer is not what this measures.
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, sink) = player.take_sink().expect("the sink");
    let screen = Arc::new(Screen::default());
    player.subscribe(screen.clone());
    Rig {
        _dir: dir,
        bench,
        player,
        sink,
        screen,
    }
}

impl Rig {
    fn play(&mut self, ids: &[&str], seconds: u32) {
        self.player.command(
            Command::PlayQueue {
                tracks: ids.iter().map(|id| track_ref_of(id, seconds)).collect(),
                start: 0,
                context: None,
            },
            1,
        );
        let _ = pump_until_audio(&mut self.sink, &self.player, 30.0, 0.05);
    }

    fn press(&self, command: Command) {
        self.player.command(command, 1);
    }

    fn shown(&self) -> Option<u32> {
        self.player.snapshot().index
    }

    fn heard(&self) -> Option<String> {
        self.player.engine.current_id()
    }

    fn pump_until(&mut self, what: &str, mut done: impl FnMut(&Rig) -> bool) {
        let deadline = Instant::now() + Duration::from_secs(20);
        while !done(self) {
            assert!(
                Instant::now() < deadline,
                "{what}: never; {:?}, heard {:?}",
                self.player.snapshot(),
                self.heard()
            );
            let _ = pump(&mut self.sink, 0.01);
        }
    }

    /// The worker stops at its next snapshot, until the gate opens.
    fn hold_worker(&mut self) -> Arc<Gate> {
        let gate = Arc::new(Gate::default());
        self.screen.held.store(false, Ordering::SeqCst);
        *self.screen.gate.lock().unwrap() = Some(Arc::clone(&gate));
        // Asked again until it is the worker that speaks: a change it has to
        // tell while another thread is telling one goes out from that thread.
        let mut asked: Option<Instant> = None;
        self.pump_until("the worker held", |rig| {
            if asked.is_none_or(|at| at.elapsed() > Duration::from_millis(200)) {
                rig.press(Command::SetVolume { v: 0.9 });
                asked = Some(Instant::now());
            }
            rig.screen.held.load(Ordering::SeqCst)
        });
        gate
    }

    /// The shown title and the heard one, once everything has landed.
    fn settles_on(&mut self, index: u32, id: &str, what: &str) {
        self.pump_until(what, |rig| rig.heard().as_deref() == Some(id));
        let _ = pump(&mut self.sink, 0.6);
        assert_eq!(self.shown(), Some(index), "{what}: the title shown");
        assert_eq!(self.heard().as_deref(), Some(id), "{what}: the title heard");
    }
}

/// `b` was loading; its start is reported while a second press is already in.
/// On the old code « Suivant, Suivant » showed `d`, and « Suivant, Précédent »
/// came back onto `b`: the late start of `b` was read as a handover to the row
/// after the one just chosen.
#[test]
fn a_start_from_before_the_press_does_not_move_the_queue() {
    for (press, index, id) in [(Command::Next, 2, "c"), (Command::Prev, 0, "a")] {
        let ids = ["a", "b", "c", "d", "e"];
        let mut rig = rig(&ids, Fixture::Silence8);
        let opening = rig.bench.hold("b");
        rig.play(&ids, 8);
        rig.press(Command::Next);
        rig.pump_until("b opening", |rig| {
            rig.player.lock().pending_load.as_deref() == Some("b")
        });
        let worker = rig.hold_worker();
        opening.open();
        rig.pump_until("b started", |rig| rig.heard().as_deref() == Some("b"));
        // Its `Started` crosses from the engine's thread to the worker's queue.
        let _ = pump(&mut rig.sink, 0.2);
        rig.press(press.clone());
        worker.open();
        rig.settles_on(index, id, &format!("Next, then {press:?}"));
        rig.player.shutdown();
    }
}

/// `a_jump_after_a_pause_and_a_seek_renders` (rules.rs) failed once on a loaded
/// machine; this is that sequence with its race held open: the jump arrives
/// while the worker is opening the seek (here inside the output's flush, up to
/// 150 ms on a phone). The seek's open is given up; on the old code its load
/// stayed "pending", and the jump's collapsed into it: nothing was ever opened.
#[test]
fn a_jump_while_the_seek_before_it_is_opening_renders() {
    let ids = ["a", "b"];
    let mut rig = rig(&ids, Fixture::Silence8);
    rig.play(&ids, 8);
    let (entered, flushed) = (Arc::new(Latch::new()), Arc::new(Gate::default()));
    let (inside, gate) = (Arc::clone(&entered), Arc::clone(&flushed));
    rig.player.engine.set_output_flush(Some(Arc::new(move || {
        inside.open();
        gate.wait();
    })));
    rig.press(Command::Pause);
    rig.press(Command::Seek { s: 0.0 });
    assert!(entered.wait(5.0), "the seek never reached the worker");
    rig.press(row(0, "a"));
    flushed.open();
    rig.pump_until("a jump over a seek still opening: sound", |rig| {
        (0.2..3.0).contains(&rig.player.position().position_s)
    });
    rig.settles_on(0, "a", "a jump over a seek still opening");
    rig.player.engine.set_output_flush(None);
    rig.player.shutdown();
}

/// The title ends by itself at the very instant of « Suivant »: ONE press, one
/// title. On the old code the handover, read after the press, moved a second
/// time (`c` instead of `b`).
#[test]
fn a_press_at_the_natural_handover_moves_one_title() {
    let ids = ["a", "b", "c", "d", "e"];
    let mut rig = rig(&ids, Fixture::Tone440);
    rig.play(&ids, 3);
    rig.pump_until("b preloaded", |rig| {
        rig.player.engine.preloaded_id().as_deref() == Some("b")
    });
    let worker = rig.hold_worker();
    rig.pump_until("the handover", |rig| rig.heard().as_deref() == Some("b"));
    let _ = pump(&mut rig.sink, 0.2);
    assert_eq!(rig.shown(), Some(0), "the worker has not read it yet");
    rig.press(Command::Next);
    worker.open();
    rig.settles_on(1, "b", "Next at the handover");
    rig.player.shutdown();
}

/// Two presses, the first title still loading: when its stream answers, the
/// title skipped over must not sound under the title chosen. On the old code
/// only the voice already in the mixer was dropped, not the open in flight.
#[test]
fn a_title_skipped_while_it_loads_is_never_heard() {
    let ids = ["a", "b", "c", "d", "e"];
    let mut rig = rig(&ids, Fixture::Silence8);
    let (b, c) = (rig.bench.hold("b"), rig.bench.hold("c"));
    rig.play(&ids, 8);
    rig.press(Command::Next);
    rig.pump_until("b opening, a silenced", |rig| {
        rig.player.lock().pending_load.as_deref() == Some("b") && rig.heard().is_none()
    });
    // The worker is busy (a request, a burst's settle): b answers before it
    // reads the second press.
    let worker = rig.hold_worker();
    rig.press(Command::Next);
    b.open();
    for n in 0..80 {
        let _ = pump(&mut rig.sink, 0.01);
        assert_ne!(rig.heard().as_deref(), Some("b"), "b is heard under c");
        assert_eq!(rig.shown(), Some(2));
        if n == 40 {
            worker.open();
        }
    }
    c.open();
    rig.settles_on(2, "c", "Next over a title still loading");
    rig.player.shutdown();
}

/// `b` is already opening as the next title when « Suivant » is pressed: `a`
/// plays on until the worker makes that open the load. An older preload still
/// in the worker's queue took its place, and nothing silenced `a` any more: it
/// was heard under the title `b` for as long as `b` loaded.
#[test]
fn a_stale_preload_does_not_leave_the_old_title_playing() {
    let ids = ["a", "b", "c", "d", "e"];
    let mut rig = rig(&ids, Fixture::Silence8);
    let b = rig.bench.hold("b");
    let before = rig.bench.requests();
    rig.play(&ids, 8);
    rig.pump_until("b opening behind a", |rig| {
        rig.player.engine.preloading_id().as_deref() == Some("b")
    });
    let worker = rig.hold_worker();
    let next = rig.player.lock().state.queue()[2].clone();
    let stale =
        crate::player::Action::Effects(vec![nz_player::Effect::PreloadNext(Some((*next).clone()))]);
    rig.player
        .jobs
        .send(Job::Act(stale, 1, 0))
        .expect("the worker");
    rig.press(Command::Next);
    worker.open();
    rig.pump_until("a silenced while b opens", |rig| rig.heard().is_none());
    b.open();
    rig.settles_on(1, "b", "Next over a preload still opening");
    let asked = rig.bench.since(before);
    let asked = asked.iter().filter(|hit| hit.path == "/api/stream/b");
    assert_eq!(asked.count(), 1, "the open under way is the load");
    rig.player.shutdown();
}

/// « Suivant » while a seek in the title HEARD is still opening, the next title
/// decoded and ready: that voice is the one played, at once. The pending seek
/// used to read as « a title still opening »: every voice was dropped, the one
/// ready included, and the next title was asked for a second time.
#[test]
fn next_over_a_seek_still_opening_plays_the_title_already_decoded() {
    let ids = ["a", "b"];
    let mut rig = rig(&ids, Fixture::Noise45);
    // The body of `a` is still arriving: a seek to 30 s needs the server.
    rig.bench.slow("a", 32_000);
    rig.player.preload_eagerly();
    let before = rig.bench.requests();
    rig.play(&ids, 45);
    rig.pump_until("b decoded ahead", |rig| {
        rig.player.engine.preloaded_id().as_deref() == Some("b")
    });
    let seek = rig.bench.hold("a");
    rig.press(Command::Seek { s: 30.0 });
    rig.pump_until("the seek opening", |rig| {
        let machine = rig.player.lock();
        machine.pending_load.as_deref() == Some("a") && machine.pending_start > 0.0
    });
    assert_eq!(rig.heard().as_deref(), Some("a"));
    rig.press(Command::Next);
    rig.settles_on(1, "b", "Next over a seek still opening");
    seek.open();
    let _ = pump(&mut rig.sink, 0.3);
    assert_eq!(rig.heard().as_deref(), Some("b"), "the late seek came back");
    let asked = rig.bench.since(before);
    let asked = asked.iter().filter(|hit| hit.path == "/api/stream/b");
    assert_eq!(asked.count(), 1, "the title already decoded is asked again");
    rig.player.shutdown();
}

/// « Suivant » twice, then the screen reads: it already names the second title.
/// On the old code only the worker told it, after the burst's 300 ms settle and
/// whatever request it was in: a swipe back in between left from a stale index.
#[test]
fn a_press_is_told_to_the_screens_without_waiting_for_the_worker() {
    let ids = ["a", "b", "c", "d", "e"];
    let mut rig = rig(&ids, Fixture::Silence8);
    rig.play(&ids, 8);
    for (n, expected) in [1u32, 2, 3].into_iter().enumerate() {
        rig.press(Command::Next);
        let mut told = None;
        for _ in 0..50 {
            // Another thread may be telling a change: it tells this one too
            // before it goes, so its turn ends first.
            drop(rig.player.delivery.lock());
            told = rig.screen.told.lock().unwrap().last().copied();
            if told.and_then(|(_, index)| index) == Some(expected) {
                break;
            }
            std::thread::yield_now();
        }
        assert_eq!(
            told.and_then(|(_, index)| index),
            Some(expected),
            "press {}: the screen still names another title",
            n + 1
        );
    }
    rig.settles_on(3, "d", "three presses");
    rig.player.shutdown();
}

/// « Précédent » past 3 s restarts the title (the web reads its live clock). The
/// position used here was the one last SAVED, up to 5 s old: at 3.5 s it went
/// back to the title before.
#[test]
fn previous_past_three_seconds_restarts_the_title() {
    let ids = ["a", "b", "c"];
    let mut rig = rig(&ids, Fixture::Silence8);
    rig.play(&ids, 8);
    rig.press(Command::Next);
    rig.pump_until("b past 3 s", |rig| {
        rig.heard().as_deref() == Some("b") && rig.player.position().position_s > 3.3
    });
    rig.press(Command::Prev);
    assert_eq!(rig.shown(), Some(1), "Previous left the title at 3.3 s");
    assert!(
        rig.player.position().position_s < 0.1,
        "the bar still reads the old voice"
    );
    rig.press(Command::Prev);
    assert_eq!(rig.shown(), Some(0), "a second Previous goes back");
    rig.settles_on(0, "a", "Previous twice");
    rig.player.shutdown();
}

/// A tap on a row of the queue.
fn row(index: u32, key: &str) -> Command {
    Command::Jump {
        index,
        key: key.to_owned(),
    }
}

/// xorshift64*: the sequence is the seed's, on any machine.
struct Dice(u64);

impl Dice {
    fn roll(&mut self, sides: u64) -> u64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        (self.0.wrapping_mul(0x2545_F491_4F6C_DD1D) >> 32) % sides
    }
}

const ROWS: u32 = 10;

/// Random presses over random loads: held and let go in any order, slow, or at
/// once, with the worker held or not, and stale engine news injected. Nothing
/// can end or fail here, so ONLY a press may move the title: every snapshot
/// must name the row of the press it follows, and the last press is heard.
///
/// `NZ_BURST_SEED=<n>` replays one seed.
#[test]
fn random_presses_over_late_loads_always_end_where_the_person_went() {
    let only = std::env::var("NZ_BURST_SEED")
        .ok()
        .and_then(|seed| seed.parse::<u64>().ok());
    let started = Instant::now();
    let mut played = 0;
    for seed in only.map_or(1..=6, |seed| seed..=seed) {
        if started.elapsed() > Duration::from_secs(45) {
            break;
        }
        one_burst(seed);
        played += 1;
    }
    println!("MEASURE bursts: {played} seeds in {:?}", started.elapsed());
}

fn one_burst(seed: u64) {
    let mut dice = Dice(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1);
    let ids: Vec<String> = (0..ROWS).map(|n| format!("r{n}")).collect();
    let ids: Vec<&str> = ids.iter().map(String::as_str).collect();
    let mut rig = rig(&ids, Fixture::Silence40);
    let mut gates: HashMap<u32, Arc<Gate>> = HashMap::new();
    for (n, id) in ids.iter().enumerate().skip(1) {
        match dice.roll(4) {
            0 | 1 => drop(gates.insert(n as u32, rig.bench.hold(id))),
            2 => rig.bench.slow(id, 60_000),
            _ => {}
        }
    }
    // The next title is decoded ahead at once, as near the end of a title: the
    // row a press moves onto is then often ready while the last one still lands.
    rig.player.preload_eagerly();
    rig.play(&ids, 40);
    rig.press(row(4, "r4"));
    let mut index = 4u32;
    let mut trace = vec!["Jump 4".to_owned()];
    // (first version that can name the row, version by which it must, row)
    let mut presses: Vec<(u64, u64, u32)> = vec![(0, rig.player.snapshot().version, index)];
    let mut worker: Option<Arc<Gate>> = None;
    for _ in 0..24 {
        let before = rig.player.snapshot().version;
        let command = match dice.roll(10) {
            0..=3 => {
                index = (index + 1).min(ROWS - 1);
                (index > presses.last().unwrap().2).then_some(Command::Next)
            }
            4..=6 => {
                // Under 3 s: a step back, never past the first row.
                let back = rig.player.position().position_s < 2.0 && index > 0;
                index -= u32::from(back);
                back.then_some(Command::Prev)
            }
            7 => {
                index = dice.roll(u64::from(ROWS)) as u32;
                Some(row(index, ids[index as usize]))
            }
            8 => Some(Command::Toggle),
            _ => None,
        };
        if let Some(command) = command {
            trace.push(format!("{command:?}"));
            rig.press(command);
            assert_eq!(
                rig.shown(),
                Some(index),
                "seed {seed}: the press is not shown; {trace:?}"
            );
            presses.push((before, rig.player.snapshot().version, index));
        }
        match dice.roll(5) {
            // The bad moment, on purpose: the title asked last answers while the
            // worker is busy, so its start waits BEHIND the next press.
            0 | 1 if worker.is_none() => {
                let _ = pump(&mut rig.sink, 0.35); // past a burst's settle
                worker = Some(rig.hold_worker());
                if let Some(gate) = gates.remove(&index) {
                    gate.open();
                }
                let _ = pump(&mut rig.sink, 0.15);
                trace.push("(it lands, worker held)".to_owned());
            }
            2 => {
                if let Some(gate) = gates.remove(&index) {
                    gate.open();
                    trace.push("(it lands)".to_owned());
                }
            }
            3 => {
                if let Some(gate) = worker.take() {
                    gate.open();
                    trace.push("(worker let go)".to_owned());
                }
            }
            _ => {}
        }
        let _ = pump(&mut rig.sink, dice.roll(12) as f64 * 0.01);
        assert_eq!(
            rig.shown(),
            Some(index),
            "seed {seed}: the title moved by itself; {trace:?}"
        );
    }
    if let Some(gate) = worker.take() {
        gate.open();
    }
    // The last word is a tap on a row, playing.
    index = dice.roll(u64::from(ROWS)) as u32;
    let before = rig.player.snapshot().version;
    rig.press(row(index, ids[index as usize]));
    rig.press(Command::Play);
    presses.push((before, rig.player.snapshot().version, index));
    trace.push(format!("Jump {index}, Play"));
    for gate in gates.values() {
        gate.open();
    }
    let what = format!("seed {seed}: {trace:?}");
    rig.settles_on(index, ids[index as usize], &what);
    // What the screens were TOLD, snapshot by snapshot.
    let told = rig.screen.told.lock().unwrap().clone();
    for (version, row) in told {
        let after = presses.iter().rposition(|(_, by, _)| *by <= version);
        let allowed = presses
            .iter()
            .enumerate()
            .filter(|(n, (from, by, _))| Some(*n) == after || (*from < version && version <= *by))
            .any(|(_, (_, _, index))| Some(*index) == row);
        assert!(
            allowed || after.is_none(),
            "{what}: a snapshot (version {version}) named row {row:?}"
        );
    }
    rig.player.shutdown();
}

/// Titles that end and titles nobody can serve, under the same presses: the
/// queue then moves by itself, but only FORWARD from the last press, and only
/// over a title that was heard or that nobody serves.
#[test]
fn between_two_presses_the_queue_only_passes_titles_heard_or_dead() {
    let started = Instant::now();
    for seed in 1..=4u64 {
        if started.elapsed() > Duration::from_secs(45) {
            break;
        }
        let mut dice = Dice(seed.wrapping_mul(0xD134_2543_DE82_EF95) | 1);
        let ids: Vec<String> = (0..24).map(|n| format!("r{n}")).collect();
        let ids: Vec<&str> = ids.iter().map(String::as_str).collect();
        // One row in four is served by nobody (404: skipped by the policy).
        let served: Vec<&str> = ids
            .iter()
            .enumerate()
            .filter(|(n, _)| n % 4 != 2)
            .map(|(_, id)| *id)
            .collect();
        let mut rig = rig(&served, Fixture::Whole);
        rig.play(&ids, 2);
        let mut trace = Vec::new();
        for _ in 0..16 {
            let shown = rig.shown().expect("a title");
            if dice.roll(3) == 0 && shown > 1 && rig.player.position().position_s < 2.0 {
                rig.press(Command::Prev);
                trace.push("Prev");
            } else if shown < 20 {
                rig.press(Command::Next);
                trace.push("Next");
            }
            let mut last = rig.shown().expect("a title");
            let mut heard = HashSet::new();
            let worker = (dice.roll(3) == 0).then(|| rig.hold_worker());
            for _ in 0..=dice.roll(60) {
                let _ = pump(&mut rig.sink, 0.01);
                heard.extend(rig.heard());
                let now = rig.shown().expect("a title");
                for row in last..now {
                    assert!(
                        row % 4 == 2 || heard.contains(ids[row as usize]),
                        "seed {seed}: row {row} passed without a sound; {trace:?}"
                    );
                }
                assert!(
                    now >= last,
                    "seed {seed}: back from row {last} to {now} by itself; {trace:?}"
                );
                last = now;
            }
            // Let go AFTER the next press, half of the time.
            if let Some(worker) = worker {
                if dice.roll(2) == 0 && rig.shown().is_some_and(|row| row < 20) {
                    rig.press(Command::Next);
                    trace.push("Next, worker held");
                }
                worker.open();
            }
        }
        let what = format!("seed {seed}: {trace:?}");
        rig.pump_until(&what, |rig| {
            let shown = rig.shown().map(|index| ids[index as usize].to_owned());
            shown.is_some() && shown == rig.heard()
        });
        rig.player.shutdown();
    }
}

/// An answer about the past, word for word: the engine reports the end and the
/// failure of the title left behind after the press that left it.
#[test]
fn an_end_and_a_failure_from_before_the_press_are_dropped() {
    let ids = ["a", "b", "a", "c"];
    let mut rig = rig(&["a", "b", "c"], Fixture::Silence8);
    rig.play(&ids, 8);
    rig.press(row(1, "b"));
    rig.settles_on(1, "b", "b");
    let worker = rig.hold_worker();
    let generation = rig.player.engine.max_generation() + 100;
    for event in [
        nz_audio::EngineEvent::Ended {
            id: "a".to_owned(),
            generation,
        },
        nz_audio::EngineEvent::Error {
            id: Some("a".to_owned()),
            message: "late".to_owned(),
        },
    ] {
        rig.player
            .jobs
            .send(Job::Engine(event))
            .expect("the worker");
    }
    // The same title sits at row 2: only the ORDER tells that end from its own.
    rig.press(Command::Next);
    worker.open();
    rig.settles_on(2, "a", "a late end of the same title");
    rig.player.shutdown();
}
