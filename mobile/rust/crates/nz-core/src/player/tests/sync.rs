//! What the screen names is what the speaker plays.
//!
//! The owner's report (v1.6.9, a real phone): after Previous or Next the
//! title and the cover-derived background show another track than the one
//! heard. The player has two states that must agree — the MACHINE (queue
//! index, what a snapshot names) and the ENGINE (the voice the mixer plays) —
//! and these tests drive the commands a person, a notification button or a car
//! sends, then compare the two once the engine has settled.

use super::*;
use crate::player::Command;

const IDS: [&str; 5] = ["a", "b", "c", "d", "e"];

/// Five real tracks served by the bench, a player and its pumped sink.
struct Rig {
    _dir: TempDir,
    bench: Bench,
    player: Arc<Player>,
    sink: nz_audio::ExternalSink,
}

fn rig(fixture: Fixture) -> Rig {
    let dir = TempDir::new("sync");
    let bench = Bench::start();
    let path = fixture.write(dir.path());
    for id in IDS {
        bench.track(id, &path);
    }
    let player = player_for(&dir, bench.base());
    let (_, sink) = player.take_sink().expect("the sink");
    Rig {
        _dir: dir,
        bench,
        player,
        sink,
    }
}

impl Rig {
    fn queue(&mut self, start: u32) {
        let tracks = IDS.iter().map(|id| track_ref_of(id, 3)).collect::<Vec<_>>();
        self.player.command(
            Command::PlayQueue {
                tracks,
                start,
                context: None,
            },
            1,
        );
        let _ = pump_until_audio(&mut self.sink, &self.player, 30.0, 0.05);
    }

    /// Waits until the engine's preload voice is `id`.
    fn preloaded(&mut self, id: &str) {
        let deadline = Instant::now() + Duration::from_secs(10);
        while self.player.engine.preloaded_id().as_deref() != Some(id) {
            assert!(Instant::now() < deadline, "{id} never preloaded");
            let _ = pump(&mut self.sink, 0.01);
        }
    }

    /// The machine's current key, as a snapshot (what the screen draws).
    fn shown(&self) -> Option<String> {
        self.player.snapshot().current.map(|now| now.key)
    }

    /// Pumps `seconds` of audio, so every in-flight load has landed or died.
    fn settle(&mut self, seconds: f64) {
        let _ = pump(&mut self.sink, seconds);
    }

    /// The row the speaker plays.
    fn heard(&self) -> Option<String> {
        self.player.engine.current_id()
    }

    fn agree(&self, what: &str) {
        assert_eq!(
            self.shown(),
            self.heard(),
            "{what}: the screen names {:?} but the speaker plays {:?}",
            self.shown(),
            self.heard()
        );
    }
}

/// A seek still opening, then Next onto the row the engine already decoded:
/// the promotion must supersede the seek in flight. Measured on the old code:
/// the late seek lands over the promoted `b` — the screen says `b`, the speaker
/// plays `a` again.
#[test]
fn a_skip_onto_the_preloaded_voice_supersedes_the_seek_still_opening() {
    let mut rig = rig(Fixture::Silence8);
    rig.queue(0);
    rig.preloaded("b");
    let gate = rig.bench.hold("a");
    let before = rig.bench.requests();
    rig.player.command(Command::Seek { s: 4.0 }, 1);
    wait_requests(&rig.bench, before + 1, 5.0);
    assert!(
        rig.bench.requests() > before,
        "the seek never asked the server"
    );
    rig.player.command(Command::Next, 1);
    rig.settle(0.3);
    gate.open();
    rig.settle(1.0);
    assert_eq!(rig.shown().as_deref(), Some("b"));
    rig.agree("next over a seek still opening");
    rig.player.shutdown();
}

/// The same commands in many rhythms: whatever a thumb, a headset or a car does,
/// once the engine has settled the speaker plays the row the screen names.
#[test]
fn rapid_next_and_previous_end_on_the_row_the_screen_names() {
    let sequences: [&[(Command, f64)]; 6] = [
        &[
            (Command::Next, 0.0),
            (Command::Next, 0.0),
            (Command::Next, 0.0),
        ],
        &[(Command::Next, 0.0), (Command::Prev, 0.0)],
        &[
            (Command::Next, 0.05),
            (Command::Prev, 0.05),
            (Command::Next, 0.05),
            (Command::Next, 0.0),
        ],
        &[
            (Command::Next, 0.2),
            (Command::Next, 0.2),
            (Command::Prev, 0.0),
            (Command::Prev, 0.0),
        ],
        &[
            (Command::Next, 0.0),
            (Command::Prev, 0.0),
            (Command::Next, 0.0),
            (Command::Prev, 0.0),
            (Command::Next, 0.0),
        ],
        &[
            (Command::Next, 0.4),
            (Command::Prev, 0.1),
            (Command::Next, 0.01),
            (Command::Prev, 0.3),
            (Command::Next, 0.0),
        ],
    ];
    for (n, sequence) in sequences.into_iter().enumerate() {
        let mut rig = rig(Fixture::Silence8);
        rig.queue(1);
        rig.preloaded("c");
        let mut trace = Vec::new();
        for (command, gap) in sequence {
            rig.player.command(command.clone(), 1);
            trace.push(format!("{:?}", command));
            if *gap > 0.0 {
                rig.settle(*gap);
            }
        }
        rig.settle(1.5);
        rig.agree(&format!("sequence {n} {trace:?}"));
        rig.player.shutdown();
    }
}

/// Records what a listener was told, in the order it was told.
#[derive(Default)]
struct Told {
    versions: Mutex<Vec<(u64, Option<u32>)>>,
}

impl crate::player::Sink for Told {
    fn on_snapshot(&self, snapshot: crate::player::Snapshot) {
        // A Kotlin callback is not free (a UniFFI crossing and a state write):
        // a little work between "taken" and "delivered" is the real gap.
        thread::sleep(Duration::from_micros(200));
        self.versions
            .lock()
            .unwrap()
            .push((snapshot.version, snapshot.index));
    }

    fn on_queue_changed(&self, _version: u64) {}

    fn on_fault(&self, _cause: String) {}
}

/// Two threads push snapshots (the engine's worker after a skip, and the
/// platform's focus/route/sleep callbacks, which emit on THEIR thread). Each
/// takes the snapshot, then delivers it: without one order a stale snapshot
/// delivered late is the screen's last word, and a snapshot is only pushed on a
/// CHANGE, so it stays wrong until the next change.
#[test]
fn snapshots_reach_a_listener_in_order_and_the_last_is_the_newest() {
    let mut rig = rig(Fixture::Silence8);
    rig.queue(2);
    let told = Arc::new(Told::default());
    rig.player.subscribe(told.clone());
    let player = Arc::clone(&rig.player);
    let stop = Arc::new(AtomicBool::new(false));
    let flipper = {
        let stop = Arc::clone(&stop);
        thread::spawn(move || {
            let mut on = false;
            while !stop.load(Ordering::SeqCst) {
                on = !on;
                player.set_ducked(on);
            }
        })
    };
    for round in 0..60 {
        rig.player.command(
            if round % 2 == 0 {
                Command::Next
            } else {
                Command::Prev
            },
            1,
        );
        let _ = pump(&mut rig.sink, 0.02);
    }
    stop.store(true, Ordering::SeqCst);
    flipper.join().unwrap();
    rig.settle(1.0);
    let told = told.versions.lock().unwrap().clone();
    let newest = rig.player.snapshot();
    let mut last = 0;
    for (version, _) in &told {
        assert!(
            *version >= last,
            "a snapshot of version {version} was delivered after version {last}"
        );
        last = *version;
    }
    assert_eq!(
        told.last().map(|(version, index)| (*version, *index)),
        Some((newest.version, newest.index)),
        "the last snapshot a listener got is not the newest"
    );
    rig.player.shutdown();
}

/// Answers every snapshot with one more change, `left` times: changes that come
/// as fast as they are told.
struct Echo {
    player: std::sync::Weak<Player>,
    left: AtomicUsize,
    told: Mutex<Vec<(thread::ThreadId, u64)>>,
}

impl crate::player::Sink for Echo {
    fn on_snapshot(&self, snapshot: crate::player::Snapshot) {
        let row = (thread::current().id(), snapshot.version);
        self.told.lock().unwrap().push(row);
        let left = self.left.load(Ordering::SeqCst);
        if left > 0
            && let Some(player) = self.player.upgrade()
        {
            self.left.store(left - 1, Ordering::SeqCst);
            player.set_ducked(left.is_multiple_of(2));
        }
    }

    fn on_queue_changed(&self, _version: u64) {}

    fn on_fault(&self, _cause: String) {}
}

/// The thread that presses tells a few changes, never everybody's for as long as
/// they come: the worker tells the rest, in order, down to the last. On the old
/// code this thread told them all.
#[test]
fn a_press_is_not_held_by_the_changes_of_others() {
    let mut rig = rig(Fixture::Silence8);
    rig.queue(0);
    let echo = Arc::new(Echo {
        player: Arc::downgrade(&rig.player),
        left: AtomicUsize::new(500),
        told: Mutex::default(),
    });
    rig.player.subscribe(echo.clone());
    let me = thread::current().id();
    rig.player.command(Command::SetVolume { v: 0.4 }, 1);
    let mine = |told: &[(thread::ThreadId, u64)]| told.iter().filter(|row| row.0 == me).count();
    let told = mine(&echo.told.lock().unwrap());
    assert!(
        told <= 16,
        "{told} snapshots told by the thread that pressed"
    );

    let deadline = Instant::now() + Duration::from_secs(30);
    let newest = || rig.player.snapshot().version;
    while echo.left.load(Ordering::SeqCst) > 0
        || echo.told.lock().unwrap().last().map(|row| row.1) != Some(newest())
    {
        assert!(Instant::now() < deadline, "the last change was never told");
        thread::sleep(Duration::from_millis(5));
    }
    let versions: Vec<u64> = echo.told.lock().unwrap().iter().map(|row| row.1).collect();
    assert!(versions.is_sorted(), "{versions:?}");
    rig.player.shutdown();
}

/// A track that ends by itself (a gapless handover, nobody tapping): the screen
/// moves to the next row when the speaker does, row after row.
#[test]
fn a_natural_handover_moves_the_screen_with_the_speaker() {
    let mut rig = rig(Fixture::Tone440);
    rig.queue(0);
    for expected in ["b", "c"] {
        let deadline = Instant::now() + Duration::from_secs(15);
        while rig.shown().as_deref() != Some(expected) {
            assert!(Instant::now() < deadline, "{expected} never became current");
            let _ = pump(&mut rig.sink, 0.05);
        }
        rig.agree(&format!("handover to {expected}"));
    }
    rig.player.shutdown();
}

/// Next onto a row whose stream is still opening (a slow link): the screen
/// names it at once, so the OLD row must stop being heard under the new title.
/// Measured on the old code: `a` kept playing for as long as `b` took to open,
/// under `b`'s title and cover. Jump already silenced the old voice; the skip
/// buttons did not.
#[test]
fn the_old_row_is_not_heard_under_the_new_title_while_the_next_one_opens() {
    let mut rig = rig(Fixture::Silence8);
    let gate = rig.bench.hold("b");
    rig.queue(0);
    rig.player.command(Command::Next, 1);
    let _ = wait_state(&rig.player, 5.0, |snapshot| {
        snapshot.current.as_ref().is_some_and(|now| now.key == "b")
    });
    rig.settle(0.3);
    assert_ne!(
        rig.heard().as_deref(),
        Some("a"),
        "the screen names b while a is still heard"
    );
    gate.open();
    let deadline = Instant::now() + Duration::from_secs(10);
    while rig.heard().as_deref() != Some("b") {
        assert!(Instant::now() < deadline, "b never played");
        let _ = pump(&mut rig.sink, 0.05);
    }
    rig.agree("the held row finally opened");
    rig.player.shutdown();
}

/// **The bughunt's « burst »: 20 « Suivant » 100 ms apart, on a slow link.**
///
/// Run 46263095774 read `title_changed=0` on the emulator. Here the same burst
/// over a link that sends 48 kB/s per stream: the screen and the speaker must
/// end on the row 20 places further, and the streams opened for rows that were
/// already passed are counted (each one is a server transcode and a slot of the
/// User lane in front of the row the person wants).
#[test]
fn a_burst_of_twenty_nexts_ends_on_the_twentieth_row_heard_and_shown() {
    let dir = TempDir::new("burst");
    let bench = Bench::start();
    let path = Fixture::Silence8.write(dir.path());
    let ids: Vec<String> = (0..24).map(|n| format!("r{n}")).collect();
    for id in &ids {
        bench.track(id, &path);
        bench.slow(id, 48_000);
    }
    let (core, player) = core_and_player(&dir, bench.base());
    // The warmer is not what this measures.
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| track_ref_of(id, 8)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let before = bench.requests();
    for _ in 0..20 {
        player.command(Command::Next, 1);
        let _ = pump(&mut sink, 0.1);
    }
    let started = Instant::now();
    while player.engine.current_id().as_deref() != Some("r20")
        && started.elapsed() < Duration::from_secs(20)
    {
        let _ = pump(&mut sink, 0.05);
    }
    let waited = started.elapsed().as_secs_f64();
    let streams = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/"))
        .count();
    println!(
        "MEASURE burst: {streams} stream requests for 20 taps, r20 heard {waited:.2} s after the last tap"
    );
    // 3 measured (r1, its next, r20). It was 16 to 19: each title flown over
    // still had the one after it preloaded. The margin is a loaded machine's
    // taps, further apart than a burst's settle.
    assert!(
        streams <= 8,
        "{streams} streams asked for 20 taps: the titles flown over are fetched"
    );
    assert_eq!(
        player.snapshot().current.map(|now| now.key).as_deref(),
        Some("r20"),
        "the screen does not name the row 20 places further"
    );
    assert_eq!(
        player.engine.current_id().as_deref(),
        Some("r20"),
        "the speaker does not play the row the screen names"
    );
    player.shutdown();
}

/// **The bar stays where the finger left it while the seek opens.**
///
/// The engine's clock runs the OLD voice until the new one speaks; read raw,
/// `position()` answered ≈ 0.3 s right after a seek to 4 s on a link that holds
/// the answer, so the bar jumped back and forward again. Fails on that code.
#[test]
fn the_position_is_the_seek_target_until_the_seek_lands() {
    let dir = TempDir::new("seek-target");
    let bench = Bench::start();
    let path = Fixture::Noise45.write(dir.path());
    bench.track("a", &path);
    // 32 kB/s: the body is still arriving, so a seek to 30 s needs the server.
    bench.slow("a", 32_000);
    let (core, player) = core_and_player(&dir, bench.base());
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.5);
    let gate = bench.hold("a");
    player.command(Command::Seek { s: 30.0 }, 1);
    let mut worst = 30.0f64;
    for _ in 0..30 {
        let _ = pump(&mut sink, 0.02);
        let shown = player.position().position_s;
        if (shown - 30.0).abs() > (worst - 30.0).abs() {
            worst = shown;
        }
    }
    println!("MEASURE seek: farthest position shown while the answer is held = {worst:.2} s");
    assert!(
        (worst - 30.0).abs() < 0.05,
        "the bar jumped to {worst:.2} s while the seek to 30 s was opening"
    );
    gate.open();
    let started = Instant::now();
    while player.position().position_s < 30.2 && started.elapsed() < Duration::from_secs(15) {
        let _ = pump(&mut sink, 0.05);
    }
    let landed = player.position().position_s;
    assert!(
        (30.0..40.0).contains(&landed),
        "the clock does not run from the target after the seek landed: {landed:.2} s"
    );
    player.shutdown();
}

/// « Écoutés récemment » (`home/recent.rs`): a row is noted when its voice
/// starts — the one a command loads AND the one a gapless handover reaches with
/// no command at all (the web's crossfade path pushes it too,
/// `Player.svelte#adoptIncoming`). Newest album first, one sleeve per album.
#[test]
fn a_row_that_starts_lands_in_the_recent_albums_even_through_a_handover() {
    let dir = TempDir::new("recent");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    for id in IDS {
        bench.track(id, &path);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let tracks = IDS
        .iter()
        .map(|id| crate::player::TrackRef {
            album: format!("Album {id}"),
            album_id: Some(format!("al-{id}")),
            ..track_ref_of(id, Fixture::Tone440.seconds())
        })
        .collect::<Vec<_>>();
    player.command(
        Command::PlayQueue {
            tracks,
            start: 0,
            context: None,
        },
        1,
    );
    let albums = |player: &Player| -> Vec<String> {
        player
            .core
            .recent_albums()
            .into_iter()
            .map(|album| album.id)
            .collect()
    };
    let deadline = Instant::now() + Duration::from_secs(20);
    // `a` plays to its end; `b` takes over by itself.
    while player.engine.current_id().as_deref() != Some("b") {
        assert!(Instant::now() < deadline, "the handover to b never came");
        let _ = pump(&mut sink, 0.05);
    }
    let _ = pump(&mut sink, 0.1);
    assert_eq!(albums(&player), ["al-b", "al-a"], "the handover is noted");
    let first = &player.core.recent_albums()[1];
    assert_eq!(first.title, "Album a");
    assert_eq!(first.artist, "Artiste");
    player.command(Command::Next, 1);
    while player.engine.current_id().as_deref() != Some("c") {
        assert!(Instant::now() < deadline, "c never played");
        let _ = pump(&mut sink, 0.05);
    }
    let _ = pump(&mut sink, 0.1);
    assert_eq!(albums(&player), ["al-c", "al-b", "al-a"]);
    player.shutdown();
}

/// The heart of the title PLAYING says the truth. The snapshot used to build
/// it with a hard-coded `false`, so the player's heart was empty for a starred
/// title and stayed empty after a tap.
#[test]
fn the_snapshot_heart_follows_the_starred_set() {
    let mut rig = rig(Fixture::Whole);
    rig.queue(1);
    let key = rig.shown().expect("a title plays");
    assert!(!rig.player.snapshot().current.expect("now").liked);
    rig.player.core.mark_liked(&key, true);
    assert!(rig.player.snapshot().current.expect("now").liked, "starred");
    rig.player.core.mark_liked(&key, false);
    assert!(
        !rig.player.snapshot().current.expect("now").liked,
        "unstarred"
    );
}
