//! MB3b's acceptance, rule by rule, against the bench (its own recording server,
//! or `tools/perf_api.py --serve` when a Python that imports `neezer` exists).
//!
//! Every assertion carries the number it was measured at. Nothing waits on a
//! clock: a request is waited on through the server's own counter, a state
//! through the snapshot the player pushes, and audio through the sink both ends
//! share.

use std::sync::Arc;

use super::*;
use crate::player::{Command, PlayState, Repeat, SleepTimer, TrackRef};

/// `NativeRoutingTest`'s policy, ported: **background + next → advance**,
/// **empty → stall**, **repeat one → no loop**, **3 faults → stop**.
///
/// A row the server answers `404` for is a verdict about THAT title, so it is
/// consumed; the fourth failure stops the list with its cause, and the person
/// keeps a "Réessayer" and a "Suivant" that work.
#[test]
fn three_unplayable_rows_are_skipped_and_the_fourth_stops_the_list() {
    let dir = TempDir::new("faults");
    let bench = Bench::start();
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    let tracks: Vec<TrackRef> = ["bad1", "bad2", "bad3", "bad4"]
        .iter()
        .map(|id| track_ref(id))
        .collect();
    player.command(
        Command::PlayQueue {
            tracks,
            start: 0,
            context: None,
        },
        1,
    );

    let stopped = pump_until(&mut sink, &player, 30.0, |snapshot| {
        snapshot.state == PlayState::Paused && snapshot.fault.is_some()
    });
    println!(
        "4 unplayable rows: index {:?}, fault {:?}",
        stopped.index, stopped.fault
    );
    assert_eq!(stopped.index, Some(3), "three rows were consumed");
    assert_eq!(stopped.state, PlayState::Paused);
    assert!(
        stopped
            .fault
            .as_deref()
            .is_some_and(|fault| fault.contains("404")),
        "the cause names the refusal, not a count: {:?}",
        stopped.fault
    );
    assert_eq!(stopped.len, 4);
    player.shutdown();
}

/// MOBILERS04-07: a command of the person gives the link a fresh retry ladder
/// (`Faults::reloaded`, `NativeAudio.kt#cancelRetry`), and the skip streak
/// survives. Before, nothing called `reloaded()`: a tap on Lecture after two
/// failed retries went straight to the 10 s step, then the stall.
#[test]
fn a_tap_gives_a_failing_title_a_fresh_retry_ladder() {
    let dir = TempDir::new("fault-reloaded");
    let bench = Bench::start();
    bench.refuse("down", "deezer_unreachable");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("down")],
            start: 0,
            context: None,
        },
        1,
    );
    // The event: the policy has spent one retry.
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(15);
    while player.lock().faults.retries() == 0 {
        assert!(std::time::Instant::now() < deadline, "no retry was counted");
        let _ = pump(&mut sink, 0.05);
    }
    let before = player.lock().faults.retries();
    player.command(Command::Play, 2);
    let after = player.lock().faults.retries();
    println!("MEASURE retries before the tap {before}, after {after}");
    assert_eq!(after, 0, "the tap starts a fresh ladder");
    player.shutdown();
}

/// `repeat=one` is a title the person asked to hear again: a fault there STALLS
/// instead of advancing past it (the old app's own rule).
#[test]
fn repeat_one_never_advances_past_a_failing_title() {
    let dir = TempDir::new("fault-repeat");
    let bench = Bench::start();
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(Command::SetShuffle { on: false }, 1);
    player.command(Command::CycleRepeat, 2);
    player.command(Command::CycleRepeat, 3);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("bad"), track_ref("good")],
            start: 0,
            context: None,
        },
        4,
    );
    let stopped = pump_until(&mut sink, &player, 30.0, |snapshot| {
        snapshot.state == PlayState::Paused && snapshot.fault.is_some()
    });
    assert_eq!(stopped.repeat, Repeat::One);
    assert_eq!(stopped.index, Some(0), "the failing row was not consumed");
    player.shutdown();
}

/// A queue whose declared durations LIE (200 s for a 2 s file) must still hand
/// over every row: nothing in the advance may read the metadata duration.
#[test]
fn a_queue_whose_rows_lie_about_their_duration_still_advances() {
    let dir = TempDir::new("lying-duration");
    let bench = Bench::start();
    let whole = Fixture::Whole.write(dir.path());
    let ids: Vec<String> = (0..6).map(|index| format!("lie{index}")).collect();
    for id in &ids {
        bench.track(id, &whole);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| track_ref(id)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
    let seen = pump_until(&mut sink, &player, 20.0, |snapshot| {
        snapshot.index == Some((ids.len() - 1) as u32)
    });
    println!(
        "6 rows of 2 s declared as 200 s: index {:?}, state {:?}",
        seen.index, seen.state
    );
    assert_eq!(seen.index, Some((ids.len() - 1) as u32));
    player.shutdown();
}

/// A pause must reach the ENGINE, not only the state machine: the snapshot said
/// PAUSED over a mixer that kept rendering (the person's thumb on the button and
/// the sound carrying on), and a restored queue resumed by `Play` stayed silent
/// because `engine.play()` was only ever called from a `Load`.
#[test]
fn a_pause_stops_the_engine_and_a_play_resumes_it() {
    let dir = TempDir::new("transport");
    let bench = Bench::start();
    let cos = Fixture::Whole.write(dir.path());
    bench.track("a", &cos);
    bench.track("b", &cos);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("a"), track_ref("b")],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.2);
    let before = player.position().position_s;
    player.command(Command::Pause, 2);
    pump(&mut sink, 1.5);
    let paused = player.position().position_s;
    println!("pause: {before:.3} s → {paused:.3} s over 1.5 s of buffers");
    assert!(
        paused - before < 0.1,
        "the engine kept playing under a PAUSED state: {before:.3} → {paused:.3}"
    );

    player.command(Command::Play, 3);
    let _ = pump_until_audio(&mut sink, &player, 5.0, paused + 0.2);
    println!(
        "resume: clock back to {:.3} s (was {:.3})",
        player.position().position_s,
        paused
    );
    player.shutdown();
}

/// The queue restored PAUSED at its position is resumed by `Play`: the engine was
/// pumped by hand (a device it is not), so this is the service-recreation path a
/// locked phone takes.
#[test]
fn a_restored_queue_plays_when_resumed() {
    let dir = TempDir::new("restore-play");
    let bench = Bench::start();
    let cos = Fixture::Whole.write(dir.path());
    bench.track("a", &cos);
    {
        let player = player_for(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(
            Command::PlayQueue {
                tracks: vec![track_ref("a"), track_ref("b")],
                start: 0,
                context: None,
            },
            1,
        );
        let _ = pump_until_audio(&mut sink, &player, 10.0, 0.2);
        pump(&mut sink, 0.4);
        player.command(Command::Pause, 2);
        player.shutdown();
    }

    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    assert_eq!(player.snapshot().state, PlayState::Paused);
    // The restore's `Load` runs on the player's worker: a couple of buffers let
    // the engine install the voice at the stored offset (a paused clock stays
    // there, so this is the position, not a playing one).
    pump(&mut sink, 0.2);
    let at = player.position().position_s;
    assert!(at > 0.0, "the restore lost its position: {at}");
    player.command(Command::Play, 3);
    let _ = pump_until_audio(&mut sink, &player, 5.0, at + 0.2);
    println!(
        "restored at {at:.3} s, resumed to {:.3} s",
        player.position().position_s
    );
    player.shutdown();
}

/// A queue REPLACED while a voice from the old one is loaded: the old voice's
/// end and the new one's start may not advance the new queue.
#[test]
fn a_replaced_queue_starts_at_its_first_row() {
    let dir = TempDir::new("replace");
    let bench = Bench::start();
    let cos = Fixture::Whole.write(dir.path());
    bench.track("old0", &cos);
    bench.track("old1", &cos);
    bench.track("new0", &cos);
    bench.track("new1", &cos);
    bench.track("new2", &cos);
    // The new queue's first row opens over a slow link: its voice cannot be
    // installed before the old one's ring runs out, which is the window a
    // replaced queue really has (a network load, not a local file).
    bench.slow("new0", 1_000);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("old0"), track_ref("old1")],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.05);
    pump(&mut sink, 0.2);
    // No pause here: whether `Pause` reaches the engine is another test's
    // question, and this one must hold either way. The old voice has ~1.6 s of
    // a 2 s file left when the queue is replaced, so its end lands inside the
    // window below; `new0`'s header is slower than that and cannot hide it.
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("new0"), track_ref("new1"), track_ref("new2")],
            start: 0,
            context: None,
        },
        3,
    );
    pump(&mut sink, 2.0);
    let snapshot = player.snapshot();
    println!(
        "after the replacement: index {:?}, current {:?}",
        snapshot.index,
        snapshot.current.as_ref().map(|now| now.id.as_str())
    );
    assert_eq!(
        snapshot.index,
        Some(0),
        "a stale voice advanced the new queue: {:?}",
        snapshot.current.as_ref().map(|now| now.id.as_str())
    );
    assert_eq!(
        snapshot.current.as_ref().map(|now| now.id.as_str()),
        Some("new0")
    );
    player.shutdown();
}

/// The device test `NowPlayingDeviceTest#theTapToSoundDelayIsMeasuredOnOneClock`
/// runs this exact sequence 20 times (play → pause → seek 0 → jump to the other
/// row) and reads the engine's clock after the jump. A jump must render.
#[test]
fn a_jump_after_a_pause_and_a_seek_renders() {
    let dir = TempDir::new("jump-after-pause");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    bench.track("9001", &cos);
    bench.track("9002", &cos);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    let rows = vec![track_ref_of("9001", 3), track_ref_of("9002", 3)];
    player.command(
        Command::PlayQueue {
            tracks: rows.clone(),
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.05);

    for trial in 0..4u32 {
        player.command(Command::Pause, 2);
        let _ = pump_until(&mut sink, &player, 5.0, |s| {
            matches!(
                s.state,
                PlayState::Paused | PlayState::Stopped | PlayState::Ended
            )
        });
        player.command(Command::Seek { s: 0.0 }, 3);
        let _ = pump_until(&mut sink, &player, 5.0, |_| {
            player.position().position_s < 0.05
        });
        let index = trial % 2;
        player.command(
            Command::Jump {
                index,
                key: rows[index as usize].key.clone(),
            },
            4,
        );
        let start = player.position().position_s;
        pump(&mut sink, 1.0);
        let after = player.position().position_s;
        println!(
            "trial {trial} (jump {index}): {start:.3} s → {after:.3} s, state {:?}, index {:?}",
            player.snapshot().state,
            player.snapshot().index
        );
        assert!(
            after > 0.05,
            "trial {trial} never rendered (state {:?}, index {:?}, snapshot {:?})",
            player.snapshot().state,
            player.snapshot().index,
            player.snapshot()
        );
    }
    player.shutdown();
}

/// An empty queue stalls without inventing a row or a cause.
#[test]
fn an_empty_queue_plays_nothing() {
    let dir = TempDir::new("empty");
    let bench = Bench::start();
    let player = player_for(&dir, bench.base());
    let _ = player.take_sink().expect("the sink");
    player.command(Command::Next, 1);
    player.command(Command::Play, 2);
    let snapshot = player.snapshot();
    assert_eq!(snapshot.state, PlayState::Stopped);
    assert!(snapshot.current.is_none());
    assert_eq!(snapshot.len, 0);
    assert!(
        bench
            .recorded()
            .iter()
            .all(|request| !request.target().starts_with("/api/stream")),
        "an empty queue asked for no stream: {:?}",
        bench
            .recorded()
            .iter()
            .map(Recorded::line)
            .collect::<Vec<_>>()
    );
    player.shutdown();
}

/// A **background + next → advance**: the transport command the lock screen's
/// button sends advances the queue and reports exactly ONE listen for the row
/// that was heard.
#[test]
fn next_advances_and_reports_one_listen() {
    let dir = TempDir::new("next");
    let bench = Bench::start();
    let cos = Fixture::Whole.write(dir.path());
    bench.track("a", &cos);
    bench.track("b", &cos);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("a"), track_ref("b")],
            start: 0,
            context: None,
        },
        1,
    );
    let playing = pump_until_audio(&mut sink, &player, 10.0, 0.2);
    assert_eq!(
        playing.current.as_ref().map(|now| now.id.as_str()),
        Some("a")
    );
    // A listen reports the seconds PLAYED: a row skipped before it played has
    // none to report, so this one is given a second of sound first.
    pump(&mut sink, 1.0);
    player.command(Command::Next, 2);
    let advanced = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.index == Some(1) && snapshot.current.as_ref().is_some_and(|now| now.id == "b")
    });
    assert_eq!(advanced.len, 2);

    let listens = wait_for_count(|| bench.listens().len(), 1, 5.0);
    assert!(listens, "one listen for the row that was left");
    let listens = bench.listens();
    assert_eq!(listens.len(), 1, "{listens:?}");
    assert!(listens[0].contains(r#""next_id":"b""#), "{}", listens[0]);
    player.shutdown();
}

/// The numbers of a listen are the seconds PLAYED, and a row that was skipped
/// before it played reports NOTHING: the server must never count a play for a
/// title nobody heard.
#[test]
fn a_row_skipped_before_it_played_reports_no_listen() {
    let dir = TempDir::new("listen-zero");
    let bench = Bench::start();
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    // Nothing is served, so both rows fail instantly: no listen may be sent.
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("x"), track_ref("y")],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until(&mut sink, &player, 30.0, |snapshot| {
        snapshot.state == PlayState::Paused && snapshot.fault.is_some()
    });
    assert!(bench.listens().is_empty(), "{:?}", bench.listens());
    player.shutdown();
}

/// An episode's position: written on a pause, kept OFFLINE in
/// `pending_progress`, then sent when the link comes back — last write wins.
#[test]
fn an_episode_position_is_kept_offline_and_sent_on_reconnection() {
    let dir = TempDir::new("podcast");
    let bench = Bench::start();
    // 40 s: long enough that a position past the SPA's 8 s noise floor (below
    // which a position is a mistaken tap) is also far from its end.
    let cos = Fixture::Silence40.write(dir.path());
    bench.track("ep", &cos);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![episode_ref("ep", 40)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.2);
    pump(&mut sink, 8.5);
    // The link goes away, and the pause is the last thing before the app is
    // frozen: the position must not be lost.
    offline(&core);
    player.command(Command::Pause, 2);
    let _ = pump_until(&mut sink, &player, 20.0, |snapshot| {
        snapshot.state == PlayState::Paused
    });
    assert!(
        bench.progress().is_empty(),
        "nothing is sent while the link is dead"
    );

    online(&core);
    let sent = wait_for_count(|| bench.progress().len(), 1, 10.0);
    assert!(sent, "the kept position was flushed on reconnection");
    let progress = bench.progress();
    println!("flushed position: {}", progress[0]);
    assert!(
        progress[0].contains(r#""episode_id":"ep""#),
        "{}",
        progress[0]
    );
    assert!(
        progress[0].contains(r#""finished":false"#),
        "{}",
        progress[0]
    );
    player.shutdown();
}

/// The app leaving the foreground writes the episode's position at once — the
/// web's `pagehide` (`Player.svelte#onPageHide` → `savePodcastProgress(true)`),
/// the last moment the system surely runs the process. Old code: nothing until
/// the next 15 s push (none within 3 s of leaving); new: one POST within the
/// next tick, at the position heard.
#[test]
fn leaving_the_foreground_writes_the_episode_position_at_once() {
    let dir = TempDir::new("podcast-hide");
    let bench = Bench::start();
    let cos = Fixture::Silence40.write(dir.path());
    bench.track("ep", &cos);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    core.set_foreground(true);
    player.command(
        Command::PlayQueue {
            tracks: vec![episode_ref("ep", 40)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.2);
    // Past the 8 s noise floor, inside the 15 s throttle of the first push.
    pump(&mut sink, 9.0);
    let before = bench.progress().len();
    core.set_foreground(false);
    let mut waited = 0.0;
    while bench.progress().len() == before && waited < 3.0 {
        let _ = pump(&mut sink, 0.05);
        waited += 0.05;
    }
    let progress = bench.progress();
    println!(
        "MEASURE background: {} position write(s) before, {} after {waited:.2} s, last {:?}",
        before,
        progress.len(),
        progress.last()
    );
    assert_eq!(
        progress.len(),
        before + 1,
        "leaving the app wrote no position"
    );
    let body: serde_json::Value =
        serde_json::from_str(progress.last().expect("a write")).expect("json");
    assert_eq!(body["episode_id"], "ep");
    assert!(
        body["position"].as_u64().unwrap_or(0) >= 9,
        "the position heard: {body}"
    );
    player.shutdown();
}

/// The queue is written and comes back PAUSED at the same row and the same
/// position — the phone does not start talking in a pocket.
#[test]
fn the_queue_is_restored_paused_at_its_position() {
    let dir = TempDir::new("restore");
    let bench = Bench::start();
    let cos = Fixture::Whole.write(dir.path());
    bench.track("a", &cos);
    bench.track("b", &cos);
    let player = player_for(&dir, bench.base());
    {
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(
            Command::PlayQueue {
                tracks: vec![track_ref("a"), track_ref("b")],
                start: 1,
                context: None,
            },
            1,
        );
        let _ = pump_until_audio(&mut sink, &player, 30.0, 0.2);
        pump(&mut sink, 1.2);
        let position = player.position().position_s;
        println!("position before the close: {position:.3} s");
        assert!(position > 0.5, "{position}");
        player.shutdown();
    }

    let again = player_for(&dir, bench.base());
    let snapshot = again.snapshot();
    assert_eq!(snapshot.len, 2, "the same queue");
    assert_eq!(snapshot.index, Some(1), "the same row");
    assert_eq!(snapshot.state, PlayState::Paused, "restored PAUSED");
    assert!(
        snapshot.current.as_ref().is_some_and(|now| now.id == "b"),
        "{:?}",
        snapshot.current
    );
    // The restored position is on the engine's clock, which starts from the
    // stored offset: a couple of buffers are enough to read it.
    let (_, mut sink) = again.take_sink().expect("the sink");
    let _ = pump_until_audio(&mut sink, &again, 10.0, 1.0);
    let position = again.position().position_s;
    println!("position after the restore: {position:.3} s");
    assert!(position > 1.0, "the position came back at {position:.3} s");
    again.shutdown();
}

/// **`command()` takes exactly ONE lock** — the acceptance's own count, measured
/// on the call.
#[test]
fn a_command_takes_one_lock() {
    let dir = TempDir::new("locks");
    let bench = Bench::start();
    let cos = Fixture::Whole.write(dir.path());
    bench.track("a", &cos);
    let player = player_for(&dir, bench.base());
    let _ = player.take_sink().expect("the sink");

    for command in [
        Command::Play,
        Command::PlayQueue {
            tracks: vec![track_ref("a")],
            start: 0,
            context: None,
        },
        Command::Next,
        Command::SetVolume { v: 0.5 },
        Command::CycleRepeat,
    ] {
        player.command(command, 1);
        assert_eq!(
            player.last_command_locks(),
            1,
            "a transport command takes one lock, and waits for nothing else"
        );
    }
    player.shutdown();
}

/// The CPU this thread has spent, in seconds.
fn thread_cpu_s() -> f64 {
    let spent = rustix::time::clock_gettime(rustix::time::ClockId::ThreadCPUTime);
    spent.tv_sec as f64 + spent.tv_nsec as f64 / 1e9
}

/// **A 4 000-entry queue costs ≤ 4 MB counted** (worker rule 4: counted bytes,
/// never a process's RSS).
#[test]
fn a_queue_of_4000_rows_costs_less_than_4_mb_counted() {
    let dir = TempDir::new("memory");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());

    let tracks: Vec<TrackRef> = (0..4_000)
        .map(|n| TrackRef {
            key: format!("11111111-2222-4333-8444-{n:012}"),
            id: format!("11111111-2222-4333-8444-{n:012}"),
            title: format!("Un titre de longueur plausible {n}"),
            artists: "Un artiste, Un autre artiste".to_owned(),
            album: "Un album au titre plausible".to_owned(),
            album_id: Some(format!("77777777-2222-4333-8444-{n:012}")),
            artist_id: Some(format!("88888888-2222-4333-8444-{n:012}")),
            cover: Some(format!("/api/cover/77777777-2222-4333-8444-{n:012}")),
            duration_s: 200,
            episode: false,
            liked: false,
            // The worst realistic row: two credits, each carried with its page.
            artist_refs: vec![
                crate::lists::ArtistRef {
                    id: format!("{}", 1_000_000 + n),
                    name: "Un artiste".to_owned(),
                },
                crate::lists::ArtistRef {
                    id: format!("{}", 2_000_000 + n),
                    name: "Un autre artiste".to_owned(),
                },
            ],
            source: None,
            gain: Some(-7.5),
        })
        .collect();
    // The tap's own cost, against a copy of the same rows made right beside it.
    // Both on this thread's own CPU clock: a preempted thread spends none.
    let mut ratios: Vec<f64> = (0..21u64)
        .map(|tap| {
            let started = thread_cpu_s();
            let copy = tracks.clone();
            let copied = thread_cpu_s() - started;
            let queue = Command::PlayQueue {
                tracks: copy,
                start: 0,
                context: None,
            };
            let started = thread_cpu_s();
            player.command(queue, tap);
            (thread_cpu_s() - started) / copied
        })
        .collect();
    ratios.sort_by(f64::total_cmp);
    let ratio = ratios[ratios.len() / 2];
    let bytes = player.memory_bytes();
    println!(
        "4 000 rows: {bytes} B counted ({} B/row), the tap costs {ratio:.2} copies",
        bytes / 4_000
    );
    assert_eq!(player.snapshot().len, 4_000);
    assert!(
        bytes <= 4 * 1024 * 1024,
        "the queue counts {bytes} B, past the 4 MB the note holds it to"
    );
    // Measured 2.6 to 7.8 on a CI runner that shares its caches: the bound is
    // far above, and far under what one pass over the queue PER row would cost.
    assert!(
        ratio < 30.0,
        "enqueuing 4 000 rows costs {ratio:.2} copies of them: {ratios:.2?}"
    );
    // …and the app's own total reports it, a moment later: `NzCore::memory()`
    // is read on the worker (it must never take the player's lock), so the test
    // waits on the VALUE, never on a duration.
    let published = wait_for_count(|| core.memory().queue_bytes as usize, bytes as usize, 5.0);
    let reported = core.memory().queue_bytes;
    println!("NzCore::memory().queue_bytes = {reported}");
    assert!(
        published && reported == bytes,
        "the core's total is the player's count: {reported} vs {bytes}"
    );
    player.shutdown();
}

/// The **Auto quality ladder**: three streams that deliver ~100 kB/s step the
/// ask down to 64, and the request the fourth track makes says so on the wire
/// (`q=OPUS_64`).
#[test]
fn three_slow_streams_step_the_quality_down_to_64() {
    let dir = TempDir::new("ladder");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["s1", "s2", "s3", "s4", "s5"] {
        bench.track(id, &cos);
    }
    for id in ["s1", "s2", "s3"] {
        // 150 kB/s: below the 200 kB/s the 128 rung needs, above the 64 KiB a
        // measurement must deliver.
        bench.slow(id, 150_000);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    // The ladder is Auto's (the default is the web's FLAC).
    player.set_audio(crate::player::AudioSettings {
        quality: crate::player::Quality::Auto,
        ..player.audio()
    });

    for (at, id) in ["s1", "s2", "s3"].iter().enumerate() {
        let started = bench.requests();
        player.command(
            Command::PlayQueue {
                tracks: vec![track_ref(id)],
                start: 0,
                context: None,
            },
            at as u64 + 1,
        );
        // The REQUEST is the event: the state is optimistic, and the previous
        // row's clock is still > 0 while the new one opens.
        let opened = wait_for_count(|| bench.requests(), started + 1, 20.0);
        assert!(opened, "the play of {id} never reached the server");
        let _ = pump_until_audio(&mut sink, &player, 20.0, 0.05);
        // 1.2 s of a 150 kB/s body is 180 kB: past the 64 KiB a measurement
        // needs, and still under the rung the ladder must step to.
        pump(&mut sink, 1.2);
        player.command(Command::Pause, 10);
        let _ = pump_until(&mut sink, &player, 5.0, |snapshot| {
            snapshot.state == PlayState::Paused
        });
    }

    // The badge says what the ladder decided, before the next request is made.
    let snapshot = player.snapshot();
    assert_eq!(
        snapshot.current.as_ref().map(|now| now.quality.as_str()),
        Some("64"),
        "three slow streams must show 64 in the player's badge"
    );

    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("s4")],
            start: 0,
            context: None,
        },
        20,
    );
    // The fourth row's STREAM request is the event: the loader opens it whether
    // or not the sink is being rendered. Not "the next request": the listen
    // report of the row left behind (`POST /api/listen`) races it.
    let deadline = Instant::now() + Duration::from_secs(20);
    while !bench
        .since(before)
        .iter()
        .any(|request| request.target().starts_with("/api/stream/s4"))
        && Instant::now() < deadline
    {
        let _ = pump(&mut sink, 0.01);
    }
    let asked: Vec<String> = bench
        .since(before)
        .into_iter()
        .filter(|request| request.target().starts_with("/api/stream/s4"))
        .map(|request| request.line())
        .collect();
    println!("after three slow streams, the fourth asked: {asked:?}");
    assert!(
        asked.iter().any(|line| line.contains("q=OPUS_64")),
        "the ladder never stepped down: {asked:?}"
    );

    // A fast stream steps it back UP (the ladder is symmetric: a link that
    // recovers must not stay at 64 for the rest of the session).
    pump_until_requests(&mut sink, &bench, before + 2, 10.0);
    pump(&mut sink, 0.3);
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("s5")],
            start: 0,
            context: None,
        },
        21,
    );
    // The STREAM request of « s5 » is the event, not « any request »: leaving
    // « s4 », which sounded, reports its listen first (`POST /api/listen`, a 0 s
    // skip is a listen now), and that request satisfied a bare count before the
    // stream was asked (CI: `asked: []`).
    let started = Instant::now();
    while started.elapsed() < Duration::from_secs(20)
        && !bench
            .since(before)
            .iter()
            .any(|request| request.target().starts_with("/api/stream/s5"))
    {
        pump(&mut sink, 0.05);
    }
    let asked: Vec<String> = bench
        .since(before)
        .into_iter()
        .filter(|request| request.target().starts_with("/api/stream/s5"))
        .map(|request| request.line())
        .collect();
    println!("after one fast stream, the fifth asked: {asked:?}");
    assert!(
        asked.iter().any(|line| line.contains("q=OPUS_320")),
        "the ladder did not recover: {asked:?}"
    );
    player.shutdown();
}

/// The **seek plan**: in a finished file the seek lands with a byte range (one
/// request), and the position the bar reads is where the sound is.
#[test]
fn a_seek_in_a_finished_file_lands_with_one_byte_range() {
    let dir = TempDir::new("seek");
    let bench = Bench::start();
    let cos = Fixture::Silence8.write(dir.path());
    bench.track("s", &cos);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("s")],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    pump(&mut sink, 0.3);

    let before = bench.requests();
    player.command(Command::Seek { s: 5.0 }, 2);
    pump(&mut sink, 1.5);
    let position = player.position().position_s;
    let asked: Vec<String> = bench
        .since(before)
        .into_iter()
        .filter(|request| request.target().starts_with("/api/stream/s"))
        .map(|request| request.line())
        .collect();
    println!("after a seek to 5 s: position {position:.3} s, requests {asked:?}");
    assert!(
        !asked.iter().any(|line| line.contains("start=0")),
        "a seek must never restart the stream from zero: {asked:?}"
    );
    assert!(
        !asked.is_empty(),
        "the seek never asked the server anything"
    );
    assert!(
        position > 4.0,
        "the seek did not land: position {position:.3} s"
    );
    player.shutdown();
}

/// The **Flow asks ONE title at a time** and refills when the row it has runs
/// out: two `/flow/next` calls for three titles, never one per command.
#[test]
fn the_flow_asks_one_title_at_a_time_and_refills_once() {
    let dir = TempDir::new("flow");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["f1", "f2", "f3"] {
        bench.track(id, &cos);
    }
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&["f3"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(Command::StartFlow { style: None }, 1);
    let started = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Playing && snapshot.current.is_some()
    });
    println!("flow started: {} rows, at {:?}", started.len, started.index);
    assert_eq!(
        started.len, 2,
        "the start asks for the first and its reserve"
    );
    assert_eq!(
        bench.flow_calls(),
        1,
        "a start is ONE request (the first title and its reserve)"
    );

    // Play both rows out; the second one's end asks for exactly one more title.
    //
    // The wait is on the EVENT the assertion below is about — the third
    // `/flow/next` has landed — not on the instant the third row appears: the
    // two are a request apart, and on a loaded runner (`mobile.yaml` run
    // 45534618988) the counter was read in between and said 2.
    let extended = pump_until(&mut sink, &player, 25.0, |snapshot| {
        snapshot.len == 3 && bench.flow_calls() >= 3
    });
    println!(
        "after the top-up: {} rows, {} flow calls",
        extended.len,
        bench.flow_calls()
    );
    assert_eq!(
        bench.flow_calls(),
        3,
        "one request per row (the start's two titles, then one as each becomes the last)"
    );

    // …and NO storm: commands about the row that is playing ask for nothing.
    let settled = bench.flow_calls();
    player.command(Command::Play, 30);
    player.command(Command::Pause, 31);
    player.command(Command::SetVolume { v: 0.4 }, 32);
    pump(&mut sink, 0.3);
    assert_eq!(
        bench.flow_calls(),
        settled,
        "a transport command never asks the Flow for anything"
    );
    player.shutdown();
}

/// **A Flow start of three: two queued, the third is the reserve**
/// (`flow.js#startFlow`: `playQueue(tracks.slice(0, 2))`, `reserve = tracks[2]`),
/// and a refill that answers nothing queues the reserve so the music goes on
/// (`pickNext`'s catch). The home's start asks `n=3` (zone 5); before, a start
/// that got three titles queued all three and no refill could fall back.
#[test]
fn a_flow_start_keeps_its_third_title_as_the_reserve() {
    let dir = TempDir::new("flow-reserve");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["f1", "f2", "f3"] {
        bench.track(id, &cos);
    }
    bench.flow_batch(&["f1", "f2", "f3"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(Command::StartFlow { style: None }, 1);
    let started = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Playing && snapshot.current.is_some()
    });
    assert_eq!(started.len, 2, "two queued, the third held back");
    // The refill (the second row became the last) answers nothing: the
    // reserve is what comes next.
    let extended = pump_until(&mut sink, &player, 25.0, |snapshot| snapshot.len == 3);
    let keys: Vec<String> = player
        .queue_rows()
        .iter()
        .map(|row| row.id.clone())
        .collect();
    println!(
        "MEASURE flow reserve: {keys:?}, {} flow calls",
        bench.flow_calls()
    );
    assert_eq!(extended.len, 3);
    assert_eq!(
        keys.last().map(String::as_str),
        Some("f3"),
        "the reserve, queued"
    );
    player.shutdown();
}

/// « Lancer en Flow » on the favourites: the start AND every refill name the list
/// (`flow.js`'s `body().from`), or the session would leave it after two titles.
#[test]
fn a_flow_from_a_list_names_it_at_every_request() {
    let dir = TempDir::new("flow-from");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["f1", "f2", "f3"] {
        bench.track(id, &cos);
    }
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&["f3"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayEntity {
            kind: "flow-from".to_owned(),
            id: "favorites".to_owned(),
            shuffle: false,
        },
        1,
    );
    pump_until(&mut sink, &player, 25.0, |snapshot| snapshot.len == 3);
    let asked: Vec<String> = bench
        .state
        .requests
        .lock()
        .unwrap()
        .iter()
        .filter(|request| request.path == "/api/flow/next")
        .map(|request| request.body.clone())
        .collect();
    assert!(asked.len() >= 2, "a start and a refill: {asked:?}");
    assert!(
        asked
            .iter()
            .all(|body| body.contains(r#""from":"favorites""#)),
        "{asked:?}"
    );
    player.shutdown();
}

/// **A Flow the HOME started keeps its reserve for the player's refill.**
/// « Lancer le Flow » on the home asks `n: 3` itself (`Core::start_flow`): two
/// titles reach the queue through the screen, the third stays in the home's
/// session. The refill that answers nothing used to find no reserve there (the
/// player read only its own) and the music stopped after the second title.
#[test]
fn a_flow_the_home_started_queues_the_homes_reserve() {
    let dir = TempDir::new("flow-home-reserve");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["h1", "h2", "h3"] {
        bench.track(id, &cos);
    }
    bench.flow_batch(&["h1", "h2", "h3"]);
    let (core, player) = core_and_player(&dir, bench.base());
    let start = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("a runtime")
        .block_on(core.start_flow(false))
        .expect("the home's start");
    assert_eq!(start.tracks.len(), 2, "two for the queue, one held back");
    let tracks = start
        .tracks
        .iter()
        .map(|card| TrackRef {
            key: card.key.clone(),
            id: card.id.clone(),
            title: card.title.clone(),
            duration_s: card.duration_s,
            ..TrackRef::default()
        })
        .collect();
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks,
            start: 0,
            context: Some(nz_player::Context {
                kind: "flow".to_owned(),
                id: Some(start.sid.clone()),
                title: None,
            }),
        },
        1,
    );
    let extended = pump_until(&mut sink, &player, 25.0, |snapshot| snapshot.len == 3);
    let keys: Vec<String> = player
        .queue_rows()
        .iter()
        .map(|row| row.id.clone())
        .collect();
    println!(
        "MEASURE home flow reserve: {keys:?}, {} flow calls",
        bench.flow_calls()
    );
    assert_eq!(extended.len, 3);
    assert_eq!(
        keys.last().map(String::as_str),
        Some("h3"),
        "the home's reserve, queued by the player's refill"
    );
    assert!(core.take_flow_reserve(&start.sid).is_none(), "taken once");
    player.shutdown();
}

/// **A Flow's refill is chosen with the session that started it** — the
/// notch, the level, the styles, its id and what was heard — exactly like its
/// first pick (`flow.js#body` for every request). The refill used to send
/// `sid`, `d` and `energy` as null and no style: from the third title on, a
/// « Techno · Prudent » Flow played the whole taste.
#[test]
fn a_flow_refill_carries_the_session_that_started_it() {
    let dir = TempDir::new("flow-session");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["f1", "f2", "f3"] {
        bench.track(id, &cos);
    }
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&["f3"]);
    let (core, player) = core_and_player(&dir, bench.base());
    core.store_energy(Some(0.7));
    core.store_level(0.2);
    core.store_styles(&["Techno".to_owned()]);
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(Command::StartFlow { style: None }, 1);
    pump_until(&mut sink, &player, 25.0, |_| bench.flow_calls() >= 3);
    let bodies: Vec<serde_json::Value> = bench
        .recorded()
        .into_iter()
        .filter(|request| request.path.starts_with("/api/flow/next"))
        .map(|request| serde_json::from_str(&request.body).expect("a JSON body"))
        .collect();
    for body in &bodies {
        println!("flow body: {body}");
    }
    assert!(
        bodies.len() >= 3,
        "a start and two refills: {}",
        bodies.len()
    );
    let sid = bodies[0]["sid"]
        .as_str()
        .expect("the start names its session")
        .to_owned();
    assert_eq!(
        player.snapshot().context_kind.as_deref(),
        Some("flow"),
        "the header says « Flow » (the snapshot carries the context kind)"
    );
    assert_eq!(sid.len(), 16, "eight random bytes, hex");
    for body in &bodies {
        assert_eq!(
            body["sid"].as_str(),
            Some(sid.as_str()),
            "one session: {body}"
        );
        assert_eq!(body["energy"].as_f64(), Some(0.7), "the notch: {body}");
        assert_eq!(body["d"].as_f64(), Some(0.2), "the level: {body}");
        assert_eq!(
            body["styles"],
            serde_json::json!(["Techno"]),
            "the styles: {body}"
        );
    }
    let last = bodies.last().expect("a refill");
    assert!(
        last["heard"]
            .as_array()
            .is_some_and(|heard| heard.iter().any(|row| row["id"] == "f1")),
        "the refill after f1 played says it was heard: {last}"
    );
    assert!(
        last["exclude"]
            .as_array()
            .is_some_and(|ids| ids.iter().any(|id| id == "f1")),
        "what the queue holds is not offered again: {last}"
    );
    player.shutdown();
}

/// **« Plus / moins comme ça » swaps the next title and the Flow goes on.**
/// The home used to send « Vider la file » then « Lire ensuite »: clearing
/// turns the endless continuation off (`stores.js#clearUpcoming`), so the Flow
/// stopped after the title the press chose. `ReplaceUpcoming` keeps it on.
#[test]
fn a_flow_press_replaces_the_next_title_and_the_flow_goes_on() {
    let dir = TempDir::new("flow-press");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    for id in ["f1", "f2", "p1", "f3"] {
        bench.track(id, &cos);
    }
    bench.flow_batch(&["f1", "f2"]);
    bench.flow_batch(&["f3"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(Command::StartFlow { style: None }, 1);
    pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Playing && snapshot.len == 2
    });
    player.command(
        Command::ReplaceUpcoming {
            tracks: vec![track_ref("p1")],
        },
        2,
    );
    let swapped = pump_until(&mut sink, &player, 5.0, |snapshot| snapshot.len == 2);
    let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
    assert_eq!(
        keys,
        ["f1", "p1"],
        "the next title is the press's: {swapped:?}"
    );

    // p1 becomes the last row: the Flow asks for one more, as before the press.
    // A « Suivant » gets there without waiting on f1's own end, which a loaded
    // runner did not reach in 25 s (run 46551010719).
    player.command(Command::Next, 3);
    let refilled = pump_until(&mut sink, &player, 25.0, |snapshot| snapshot.len == 3);
    let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
    println!(
        "after the press: {keys:?}, {} flow calls",
        bench.flow_calls()
    );
    assert_eq!(
        keys,
        ["f1", "p1", "f3"],
        "the continuation stayed on: {refilled:?}"
    );
    player.shutdown();
}

/// **A burst of « Suivant » in a Flow ends PLAYING** — the bughunt's burst
/// (20 taps 100 ms apart on the full-screen player, run 46550775358) left the
/// player stopped with a frozen clock. A Flow holds one title ahead, so most
/// taps land on the LAST row while a refill is in flight.
#[test]
fn a_burst_of_next_in_a_flow_ends_playing() {
    let dir = TempDir::new("flow-burst");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    let ids: Vec<String> = (0..40).map(|n| format!("f{n}")).collect();
    for id in &ids {
        bench.track(id, &cos);
    }
    bench.flow_batch(&[ids[0].as_str(), ids[1].as_str()]);
    for id in &ids[2..] {
        bench.flow_batch(&[id.as_str()]);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(Command::StartFlow { style: None }, 1);
    let _ = pump_until_audio(&mut sink, &player, 15.0, 0.3);

    for n in 0..20 {
        player.command(Command::Next, 2 + n);
        pump(&mut sink, 0.1);
    }
    let after = pump_until(&mut sink, &player, 20.0, |snapshot| {
        snapshot.state == PlayState::Playing
    });
    let at = player.position().position_s;
    pump(&mut sink, 1.5);
    let later = player.position().position_s;
    println!(
        "MEASURE flow burst: {:?} at index {:?} of {}, clock {at:.2} -> {later:.2}, {} flow calls",
        after.state,
        after.index,
        after.len,
        bench.flow_calls()
    );
    assert!(
        later > at,
        "the clock moves after the burst: {at} -> {later}"
    );
    player.shutdown();
}

/// A `Minutes` timer's label says what is left (nothing is invented on screen),
/// and clearing it clears the label. The deadline itself — the fade and the
/// pause — is `a_sleep_timer_fades_out_then_pauses_at_its_deadline`.
#[test]
fn a_sleep_timer_label_counts_its_minutes() {
    let dir = TempDir::new("sleep");
    let bench = Bench::start();
    let cos = Fixture::Tone440.write(dir.path());
    bench.track("a", &cos);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref("a")],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    player.set_sleep(Some(SleepTimer::Minutes { minutes: 1 }));
    let snapshot = player.snapshot();
    assert_eq!(
        snapshot.sleep,
        Some(crate::player::SleepState {
            minutes: 1,
            at_end_of_track: false
        })
    );
    player.set_sleep(None);
    assert!(player.snapshot().sleep.is_none());
    player.shutdown();
}

/// A minutes timer's last 15 s bring the level down (`sleep.js#fadeAt`,
/// `(left / 15 s)²`) and its deadline PAUSES the transport — measured on the
/// engine's output, not on the label. Before the fix the tick never handed the
/// fade to the engine: full level until the deadline, then a hard cut
/// (measured: peak 0.50 two seconds before the end).
#[test]
fn a_sleep_timer_fades_out_then_pauses_at_its_deadline() {
    let dir = TempDir::new("sleep-fade");
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    bench.track("a", &noise);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let full = peak(&pump(&mut sink, 0.5));

    // 3 s left: inside the fade from the start, at (3/15)² = 4 % and falling.
    player.set_sleep_in_ms(3_000);
    let _ = pump(&mut sink, 0.4);
    let fading = peak(&pump(&mut sink, 0.5));
    // The deadline is the event: the transport pauses, and nothing loud is
    // heard on the way (the fade restored to 1 before the pause would be).
    let paused = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Paused
    });
    let loudest_after = peak(&pump(&mut sink, 0.3));
    println!(
        "MEASURE sleep fade: full {full:.3}, fading {fading:.4}, after the deadline {loudest_after:.4}, state {:?}, sleep {:?}",
        paused.state, paused.sleep
    );
    assert!(full > 0.1, "the reference is audible: {full}");
    assert!(
        fading < full * 0.1,
        "2.5 s before the end the level is faded: {fading:.4} vs {full:.3}"
    );
    assert_eq!(paused.state, PlayState::Paused, "the deadline pauses");
    assert!(paused.sleep.is_none(), "the timer is spent");
    assert!(
        loudest_after < 0.01,
        "nothing is heard after the deadline: {loudest_after:.4}"
    );

    // Play pressed right after the stop sets the same timer again, as a full
    // new run (`sleep.js#offerRearm`); « Désactiver » is still the last word.
    player.command(Command::Play, 2);
    let rearmed = player.snapshot().sleep;
    assert_eq!(
        rearmed.map(|sleep| (sleep.minutes, sleep.at_end_of_track)),
        Some((1, false)),
        "the same timer runs again"
    );
    player.set_sleep(None);
    player.command(Command::Pause, 3);
    player.command(Command::Play, 4);
    assert!(player.snapshot().sleep.is_none(), "the offer was spent");
    player.shutdown();
}

/// « À la fin du titre » (`lib/sleep.js#finishSleepAtTrackEnd`): the row that
/// plays is finished, the next one is lined up PAUSED, and the timer is spent.
/// Before the fix nothing read `at_end_of_track()`: « b » started and played on
/// (measured: state Playing on index 1, peak 0.5 after the seam).
#[test]
fn a_sleep_timer_at_the_end_of_the_track_pauses_on_the_next_row() {
    let dir = TempDir::new("sleep-end");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    bench.track("a", &tone);
    bench.track("b", &tone);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    player.set_sleep(Some(SleepTimer::EndOfTrack));
    assert_eq!(
        player.snapshot().sleep.map(|sleep| sleep.at_end_of_track),
        Some(true)
    );

    // The event: the queue leaves « a ». It must arrive paused.
    let after = pump_until(&mut sink, &player, 15.0, |snapshot| {
        snapshot.index != Some(0) || snapshot.state != PlayState::Playing
    });
    // Let a wrongly started voice reach the speaker before listening.
    let _ = pump(&mut sink, 0.3);
    let heard = pump(&mut sink, 0.5);
    let snapshot = player.snapshot();
    println!(
        "MEASURE sleep end of track: {:?} index {:?} (first change {:?} {:?}), peak after {:.4}, sleep {:?}",
        snapshot.state,
        snapshot.index,
        after.state,
        after.index,
        peak(&heard),
        snapshot.sleep
    );
    assert_eq!(snapshot.state, PlayState::Paused, "the timer pauses");
    assert_eq!(
        snapshot.index,
        Some(1),
        "the next row is lined up, as on the web"
    );
    assert!(snapshot.sleep.is_none(), "the timer is spent");
    assert!(
        peak(&heard) < 0.01,
        "nothing is heard after the end: peak {:.4}",
        peak(&heard)
    );

    // Play pressed right after: « fin du titre » again, for the row now on.
    player.command(Command::Play, 2);
    assert_eq!(
        player.snapshot().sleep.map(|sleep| sleep.at_end_of_track),
        Some(true),
        "who presses play half asleep wants it to stop again"
    );
    player.shutdown();
}

/// A paused queue that nothing changes is NOT written again: the periodic save
/// exists for the position of a row that plays. Before the fix every tick past
/// 5 s rewrote the whole document under the machine lock (measured: 2 writes
/// in 2 checks while paused; ~1.5 MB each for 4 000 shuffled rows). A real
/// change is still saved.
#[test]
fn an_idle_queue_is_not_rewritten_and_a_real_change_is_saved() {
    let dir = TempDir::new("persist-idle");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    for id in ["a", "b", "c"] {
        bench.track(id, &tone);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![
                track_ref_of("a", 3),
                track_ref_of("b", 3),
                track_ref_of("c", 3),
            ],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    player.command(Command::Pause, 2);
    let _ = pump_until(&mut sink, &player, 5.0, |snapshot| {
        snapshot.state == PlayState::Paused
    });

    // The event is the worker's own periodic check, counted: let one pass so the
    // paused position is on disk, then two more must write nothing.
    let (_, checks) = player.persist_counts();
    let mut wait_checks = |target: u64| {
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(30);
        while player.persist_counts().1 < target {
            assert!(std::time::Instant::now() < deadline, "no periodic check");
            let _ = pump(&mut sink, 0.05);
        }
    };
    wait_checks(checks + 1);
    let (writes_before, checks_before) = player.persist_counts();
    wait_checks(checks_before + 2);
    let (writes_after, checks_after) = player.persist_counts();
    println!(
        "MEASURE idle persist: {} writes in {} periodic checks while paused",
        writes_after - writes_before,
        checks_after - checks_before
    );
    assert_eq!(
        writes_after, writes_before,
        "a paused, unchanged queue is not rewritten"
    );

    // A real change (the playhead moves) is written, and is what a restart reads.
    player.command(Command::Next, 3);
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    while player.persist_counts().0 == writes_after {
        assert!(
            std::time::Instant::now() < deadline,
            "the change was never saved"
        );
        let _ = pump(&mut sink, 0.05);
    }
    let stored = crate::player::Store::new(player.core.cache())
        .load_queue()
        .expect("a stored queue");
    assert_eq!(
        stored.index, 1,
        "the saved queue names the row the person moved to"
    );
    player.shutdown();
}

/// Renders while waiting for the server to see one more request: the request is
/// the event, the rendering only keeps the engine's own threads moving.
fn pump_until_requests(
    sink: &mut nz_audio::ExternalSink,
    bench: &Bench,
    count: usize,
    seconds: f64,
) {
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs_f64(seconds);
    while std::time::Instant::now() < deadline {
        if bench.requests() >= count {
            return;
        }
        let mut buffer = vec![0.0f32; 480 * 2];
        sink.render(&mut buffer);
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
}

/// Waits on an EVENT by polling a cheap read, and says how long it took: the
/// bound is the test's failure message, not its assertion.
fn wait_for_count(mut read: impl FnMut() -> usize, count: usize, seconds: f64) -> bool {
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs_f64(seconds);
    while std::time::Instant::now() < deadline {
        if read() >= count {
            return true;
        }
        std::thread::sleep(std::time::Duration::from_millis(5));
    }
    read() >= count
}

/// A `Player` is `Send + Sync` (Kotlin holds it behind an `Arc` from any
/// thread): this fails to COMPILE if a future change makes it not.
#[test]
fn the_player_is_shareable_across_threads() {
    fn assert_shareable<T: Send + Sync>(_: &T) {}
    let dir = TempDir::new("share");
    let bench = Bench::start();
    let player = player_for(&dir, bench.base());
    assert_shareable(&player);
    assert_shareable(&Arc::clone(&player));
    player.shutdown();
}

/// **A seek is not a track change.** The engine rebuilds the voice at the
/// position asked and announces it with a `Started`; treating that as a
/// `repeat=one` restart consumed the next row instead (measured: a seek to the
/// middle of a title jumped to the next one, and a fault retry — which seeks at
/// the position it stopped at — turned every transient error into a skip).
#[test]
fn a_seek_mid_track_keeps_the_same_row_and_plays_on() {
    let dir = TempDir::new("seek-mid-advance");
    let bench = Bench::start();
    let cos = Fixture::Silence8.write(dir.path());
    for id in ["a", "b", "c"] {
        bench.track(id, &cos);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let rows = vec![
        track_ref_of("a", 8),
        track_ref_of("b", 8),
        track_ref_of("c", 8),
    ];
    player.command(
        Command::PlayQueue {
            tracks: rows,
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 20.0, 0.2);
    pump(&mut sink, 0.3);

    player.command(Command::Seek { s: 4.0 }, 2);
    pump(&mut sink, 1.5);
    let snap = player.snapshot();
    println!(
        "seek to the middle: index {:?}, state {:?}, position {:.2}",
        snap.index,
        snap.state,
        player.position().position_s
    );
    assert_eq!(
        snap.current.as_ref().map(|now| now.id.as_str()),
        Some("a"),
        "a seek advanced the queue: {:?}",
        snap.current.as_ref().map(|now| now.id.as_str())
    );
    assert_eq!(snap.index, Some(0), "a seek advanced the queue");
    assert_eq!(snap.state, PlayState::Playing, "a seek stopped the sound");
    assert!(
        player.position().position_s > 4.0,
        "the seek did not land: {:.2}",
        player.position().position_s
    );
    player.shutdown();
}

/// **Deezer out passes to the next row, which may be on the server's disk.** A
/// `503` + `X-NS-Error` (Deezer out, off or refused) is FINAL by the server's
/// contract: never retried — but the next row may be archived and play at full
/// speed without Deezer (CLAUDE.md), so the list moves on like the web's
/// `failCurrentTrack`, the cause shown. It used to STOP the whole queue at the
/// first title not yet archived (#480), with archived titles right behind it.
#[test]
fn a_provider_refusal_passes_to_the_next_row_with_its_cause() {
    let dir = TempDir::new("provider-refusal");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    bench.refuse("a", "deezer-unreachable");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let started = Instant::now();
    let moved = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.index == Some(1) && snapshot.state == PlayState::Playing
    });
    let took = started.elapsed().as_secs_f64();
    let streams = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a"))
        .count();
    println!(
        "MEASURE provider refusal: on « b » after {took:.2} s, {streams} request(s) for « a », fault {:?}",
        moved.fault
    );
    assert_eq!(streams, 1, "a final refusal is not asked again");
    assert_eq!(
        moved.fault.as_deref(),
        Some("Deezer est injoignable depuis le serveur"),
        "the cause is said while the list goes on"
    );
    player.shutdown();
}

/// **A YouTube title the server cannot fetch is passed with the web's sentence.**
///
/// The owner's report (#518): a YouTube title tapped from the remote. The server
/// answers `503` + `X-NS-Error: youtube-unreachable` (its 60 s memory of the
/// failed fetch): final, never asked again, and the list goes on — and the
/// sentence is the web's own (`Player.svelte`, `${ytRefusal} : titre passé`),
/// which the remote then shows to the friend (`state.fault`).
#[test]
fn a_youtube_refusal_passes_the_title_with_the_webs_sentence() {
    let dir = TempDir::new("youtube-refusal");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    bench.refuse("a", "youtube-unreachable");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let started = Instant::now();
    let moved = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.index == Some(1) && snapshot.state == PlayState::Playing
    });
    let took = started.elapsed().as_secs_f64();
    let streams = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a"))
        .count();
    println!(
        "MEASURE youtube refusal: on « b » after {took:.2} s, {streams} request(s) for « a », fault {:?}",
        moved.fault
    );
    assert_eq!(streams, 1, "a final refusal is not asked again");
    assert_eq!(
        moved.fault.as_deref(),
        Some("YouTube est injoignable depuis le serveur : titre passé"),
        "the web's sentence, said while the list goes on"
    );
    player.shutdown();
}

/// **A proxy's 502 is a moment, not a verdict about the title.**
///
/// A cold YouTube title sends nothing until yt-dlp is done; a reverse proxy in
/// front of the server may give up first (nginx `proxy_read_timeout` 60 s,
/// Cloudflare 100 s) and answer its own `502` page, with no `X-NS-Error`. The
/// fault policy's doc says a `5xx` reopens the same source (2/5/10 s) — but the
/// bare `ApiError::Http` became a `SourceError::Message`, read as the title's
/// own failure: the title was SKIPPED. Retried, it joins the server's running
/// fetch and plays.
#[test]
fn a_proxys_bad_gateway_is_retried_not_skipped() {
    let dir = TempDir::new("proxy-502");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    bench.refuse("a", "502-once");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let started = Instant::now();
    // The engine's own clock, not the optimistic state: sound came out.
    let playing = pump_until_audio(&mut sink, &player, 15.0, 0.2);
    let took = started.elapsed().as_secs_f64();
    let streams = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a"))
        .count();
    println!(
        "MEASURE proxy 502: playing index {:?} after {took:.2} s, {streams} request(s) for « a »",
        playing.index
    );
    assert_eq!(playing.index, Some(0), "the title was not passed");
    assert_eq!(playing.state, PlayState::Playing);
    assert_eq!(streams, 2, "one 502, one retry that played");
    player.shutdown();
}

/// **A cold title that sends nothing for 16 s is waited for, not given up.**
///
/// The measurement behind #518's first question: the native stream has no
/// first-byte timeout (`nz-api`'s `stream` keeps only the 4 s connect bound;
/// the API deadlines and `STALL_TIMEOUT` 15 s are not applied to it), so a
/// cold YouTube fetch that answers late still plays, on ONE request — and the
/// person sees « chargement » the whole time, no fault.
#[test]
fn a_cold_title_that_answers_late_is_waited_for_on_one_request() {
    let dir = TempDir::new("late-first-byte");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    let gate = bench.hold("a");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let started = Instant::now();
    let _ = pump(&mut sink, 16.0);
    let waited = player.snapshot();
    let held = started.elapsed().as_secs_f64();
    assert!(
        waited.fault.is_none() && waited.error.is_none(),
        "no fault while the server works: {:?} / {:?}",
        waited.fault,
        waited.error
    );
    assert!(
        matches!(waited.state, PlayState::Playing | PlayState::Buffering),
        "still asked to play (optimistic) after {held:.1} s: {:?}",
        waited.state
    );
    assert!(player.position().position_s < 0.01, "no sound yet");
    gate.open();
    let playing = pump_until_audio(&mut sink, &player, 10.0, 0.2);
    let took = started.elapsed().as_secs_f64();
    let streams = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a"))
        .count();
    println!(
        "MEASURE late first byte: held {held:.1} s ({:?}), playing after {took:.2} s, {streams} stream request(s)",
        waited.state
    );
    assert_eq!(playing.state, PlayState::Playing);
    assert_eq!(streams, 1, "one request, never a storm");
    player.shutdown();
}

/// **A queue that is all Deezer, Deezer out, stops — fast, with its cause.**
/// At most `PROVIDER_SKIPS_MAX` rows are passed in a row (one refused request
/// each, milliseconds apart), then the queue pauses and says why: never a
/// spinner, never a request storm.
#[test]
fn a_queue_all_refused_stops_with_its_cause() {
    let dir = TempDir::new("provider-all");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    let ids: Vec<String> = (0..20).map(|n| format!("r{n}")).collect();
    for id in &ids {
        bench.track(id, &path);
        bench.refuse(id, "deezer-disabled");
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| track_ref_of(id, 3)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
    let stopped = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Paused && snapshot.fault.is_some()
    });
    let streams = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/"))
        .count();
    println!(
        "MEASURE all refused: paused at {:?}, {streams} stream request(s)",
        stopped.index
    );
    assert_eq!(
        stopped.index,
        Some(crate::player::fault::PROVIDER_SKIPS_MAX),
        "PROVIDER_SKIPS_MAX rows passed, then the stop"
    );
    assert!(
        streams <= 2 * (crate::player::fault::PROVIDER_SKIPS_MAX as usize + 1),
        "one request per row (a preload at most beside it): {streams}"
    );
    let _ = pump(&mut sink, 1.0);
    assert_eq!(
        player.snapshot().state,
        PlayState::Paused,
        "it STAYS paused"
    );
    player.shutdown();
}

/// **The retries spent, the row is PAUSED with its cause — not « chargement »
/// for ever.** The server says "not archived yet" (`409` + `Retry-After`) for
/// the whole budget (2, 5, 10 s): the stall must clear the retry in flight.
/// Fails on the old code: BUFFERING after the stall.
#[test]
fn a_stall_after_the_retries_is_a_pause_not_an_endless_buffering() {
    let dir = TempDir::new("stall-pause");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.refuse("a", "409");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let mut saw_buffering = false;
    let stopped = pump_until(&mut sink, &player, 40.0, |snapshot| {
        saw_buffering |= snapshot.state == PlayState::Buffering;
        snapshot.fault.is_some() && snapshot.state != PlayState::Buffering
    });
    println!(
        "MEASURE stall: state {:?}, cause {:?}",
        stopped.state, stopped.fault
    );
    assert!(saw_buffering, "the retries in flight read as « reprise »");
    assert_eq!(stopped.state, PlayState::Paused);
    let _ = pump(&mut sink, 1.0);
    assert_eq!(
        player.snapshot().state,
        PlayState::Paused,
        "it stays a pause"
    );
    player.shutdown();
}

/// **A pause during a retry IS a pause, at once, and the retry does not undo
/// it.** The server says "not archived yet" (`409`), the row reads BUFFERING
/// (« reprise »); the person pauses (or a call takes the focus, or the headset
/// key): the transport must say PAUSED now — Media3 maps BUFFERING to "play
/// when ready", so the pause was invisible to the controller and to the
/// headset key (v1.6.26 `NzMediaServiceTest`: focus and headset tests failed
/// together). The server then answers: the retry reopens the row PAUSED, no
/// audio, and Play plays it. Fails on the old code: BUFFERING after the pause,
/// then audio under a paused transport once the retry lands.
#[test]
fn a_pause_during_a_retry_is_a_pause_and_the_retry_keeps_it() {
    let dir = TempDir::new("retry-pause");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.refuse("a", "409");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Buffering
    });
    player.command(Command::Pause, 2);
    let paused = pump_until(&mut sink, &player, 1.0, |snapshot| {
        snapshot.state != PlayState::Buffering
    });
    assert_eq!(paused.state, PlayState::Paused, "the pause shows at once");
    bench.admit("a");
    let from = bench.requests();
    // The retry budget's first steps (2 then 5 s) are well inside 12 s.
    let mut asked = false;
    let mut loud = 0.0f32;
    for _ in 0..12 {
        let frames = pump(&mut sink, 1.0);
        asked |= bench.since(from).iter().any(|r| r.target().contains("/a"));
        loud = loud.max(peak(&frames));
        assert_eq!(
            player.snapshot().state,
            PlayState::Paused,
            "it stays paused"
        );
    }
    println!("MEASURE retry-pause: retried {asked}, peak while paused {loud}");
    assert!(
        loud < 1e-3,
        "no audio under a paused transport: peak {loud}"
    );
    player.command(Command::Play, 3);
    pump_until_audio(&mut sink, &player, 10.0, 0.2);
    player.shutdown();
}

/// **A title restored at a position plays from there even when the server has
/// not archived it**: the whole body is asked (which starts the server's
/// download) and the head is decoded away up to the position.
///
/// The server answers a `?start=` slice of a cold title with `409` and starts
/// NOTHING, and its `/ready` says "not ready, nobody writing". The engine used
/// to poll `/ready` for 30 s (`seek_poll_limit`), the bar frozen, then gave up
/// and SKIPPED the title the person had just resumed. Fails on that code: no
/// audio inside 10 s, then the row is skipped.
#[test]
fn a_cold_title_restored_at_a_position_plays_from_there() {
    let dir = TempDir::new("restore-cold");
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    bench.track("a", &noise);
    bench.track("b", &noise);
    let restored_at;
    {
        let (core, player) = core_and_player(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(
            Command::PlayQueue {
                tracks: vec![track_ref_of("a", 45), track_ref_of("b", 45)],
                start: 0,
                context: None,
            },
            1,
        );
        let _ = pump_until_audio(&mut sink, &player, 10.0, 3.0);
        player.command(Command::Pause, 2);
        pump(&mut sink, 0.2);
        restored_at = player.position().position_s;
        player.shutdown();
        // The phone kept nothing of it: the next play must ask the server.
        let _ = core.cache().play_cache().clear();
    }
    bench.cold("a");

    let before = bench.requests();
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    pump(&mut sink, 0.2);
    player.command(Command::Play, 3);
    let started = Instant::now();
    let snapshot = pump_until_audio(&mut sink, &player, 10.0, restored_at + 0.5);
    let took = started.elapsed().as_secs_f64();
    let lines: Vec<String> = bench.since(before).iter().map(Recorded::line).collect();
    println!(
        "MEASURE cold resume: restored at {restored_at:.2} s, audible again at {:.2} s after {took:.2} s; requests {lines:?}",
        player.position().position_s
    );
    assert_eq!(snapshot.index, Some(0), "the resumed title was skipped");
    assert_eq!(player.engine.current_id().as_deref(), Some("a"));
    assert!(
        player.position().position_s >= restored_at,
        "it restarted from the top instead of the position"
    );
    // What a cold title costs is one ask of its stream, not a wait: a second
    // one is a retry the person sat through.
    let streams = lines
        .iter()
        .filter(|line| line.contains("/api/stream/a") && !line.contains("/ready"))
        .count();
    assert_eq!(streams, 1, "asked more than once: {lines:?}");
    player.shutdown();
}

/// **A « Pour toi » tap plays the title tapped, and its radio comes AFTER it.**
///
/// The home queues that one title with a `radio` context (`playThenRadio`).
/// Being the last row, it asks the station for more at once — and the answer
/// was `auto_extend`, which appends AND moves the playhead: the speaker jumped
/// to the station's first row while the screen still named the tapped title
/// (v1.6.11, reported: « je vois David Guetta, j'ai totalement autre chose »).
/// Fails on that code: the engine plays « r1 ».
#[test]
fn a_tapped_recommendation_plays_itself_and_its_radio_follows() {
    let dir = TempDir::new("reco-radio");
    let bench = Bench::start();
    let path = Fixture::Noise45.write(dir.path());
    for id in ["seed", "r1", "r2", "r3"] {
        bench.track(id, &path);
    }
    bench.radio(&["r1", "r2", "r3"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("seed", 45)],
            start: 0,
            context: Some(nz_player::Context {
                kind: "radio".to_owned(),
                id: Some("seed".to_owned()),
                title: None,
            }),
        },
        1,
    );
    let _ = pump_until(&mut sink, &player, 15.0, |snapshot| snapshot.len == 4);
    let _ = pump_until_audio(&mut sink, &player, 15.0, 1.0);
    let snapshot = player.snapshot();
    println!(
        "MEASURE reco tap: queue {} rows, index {:?}, heard {:?}",
        snapshot.len,
        snapshot.index,
        player.engine.current_id()
    );
    assert_eq!(
        snapshot.index,
        Some(0),
        "the playhead moved off the tapped title"
    );
    assert_eq!(
        snapshot.current.map(|now| now.key).as_deref(),
        Some("seed"),
        "the screen names another title"
    );
    assert_eq!(
        player.engine.current_id().as_deref(),
        Some("seed"),
        "the speaker plays another title"
    );
    assert_eq!(
        snapshot.len, 4,
        "the station's rows follow the tapped title"
    );
    player.shutdown();
}

/// **« Lancer la radio » starts with its own seed** (`actions.js#startTrackRadio`).
///
/// The station's answer need not hold the seed, nor lead with it: played from
/// its head, a radio on the title being heard cut it and started somebody else.
/// The title being heard goes on (no reload) and the station follows it; a
/// seed elsewhere in the queue is played FIRST. Fails on the old code: « r1 ».
#[test]
fn a_track_radio_starts_with_its_own_seed() {
    let dir = TempDir::new("track-radio-seed");
    let bench = Bench::start();
    let path = Fixture::Noise45.write(dir.path());
    for id in ["seed", "other", "r1", "r2"] {
        bench.track(id, &path);
    }
    bench.radio(&["r1", "r2"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    // 1. The seed is the title being heard.
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("seed", 45), track_ref_of("other", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 15.0, 1.0);
    let before = player.position().position_s;
    player.command(
        Command::StartRadio {
            kind: "track".to_owned(),
            id: "seed".to_owned(),
        },
        2,
    );
    let snapshot = pump_until(&mut sink, &player, 10.0, |snapshot| snapshot.len == 3);
    let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
    println!(
        "MEASURE radio on the playing seed: queue {keys:?}, at {:.2} s (was {before:.2})",
        player.position().position_s
    );
    assert_eq!(keys, vec!["seed", "r1", "r2"]);
    assert_eq!(snapshot.index, Some(0));
    assert_eq!(player.engine.current_id().as_deref(), Some("seed"));
    assert!(
        player.position().position_s >= before,
        "the seed was restarted"
    );

    // 2. The seed is another row of the queue: it plays first.
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("other", 45), track_ref_of("seed", 45)],
            start: 0,
            context: None,
        },
        3,
    );
    let _ = pump_until_audio(&mut sink, &player, 15.0, 0.5);
    player.command(
        Command::StartRadio {
            kind: "track".to_owned(),
            id: "seed".to_owned(),
        },
        4,
    );
    let _ = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot
            .current
            .as_ref()
            .is_some_and(|now| now.key == "seed")
    });
    let _ = pump_until_audio(&mut sink, &player, 15.0, 0.5);
    let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
    println!("MEASURE radio on a queued seed: queue {keys:?}");
    assert_eq!(keys.first().map(String::as_str), Some("seed"));
    assert_eq!(player.engine.current_id().as_deref(), Some("seed"));
    player.shutdown();
}

/// **« Lecture aléatoire » shuffles the WHOLE list and keeps its order**
/// (`stores.js#shufflePlay`).
///
/// The library and the playlist sent « play in order, then shuffle on »: the
/// list's FIRST title began every shuffle. The entity sheet shuffled the rows
/// itself, so turning shuffle off "restored" a shuffled order.
#[test]
fn a_shuffle_play_draws_its_first_row_and_turning_it_off_restores_the_order() {
    let dir = TempDir::new("shuffle-play");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    let ids: Vec<String> = (0..30).map(|n| format!("t{n}")).collect();
    for id in &ids {
        bench.track(id, &path);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mut firsts = Vec::new();
    for round in 0..6 {
        player.command(
            Command::ShufflePlay {
                tracks: ids.iter().map(|id| track_ref_of(id, 3)).collect(),
                context: None,
            },
            round + 1,
        );
        let snapshot = pump_until(&mut sink, &player, 5.0, |snapshot| {
            snapshot.shuffle && snapshot.len == 30 && snapshot.index == Some(0)
        });
        firsts.push(snapshot.current.map(|now| now.key).unwrap_or_default());
    }
    println!("MEASURE shuffle play: first rows {firsts:?}");
    assert!(
        firsts.iter().any(|first| first != "t0"),
        "every shuffle began with the list's first row: {firsts:?}"
    );
    player.command(Command::SetShuffle { on: false }, 9);
    let _ = pump_until(&mut sink, &player, 5.0, |snapshot| !snapshot.shuffle);
    let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
    assert_eq!(keys, ids, "shuffle off restores the list's own order");
    player.shutdown();
}

/// **The row tapped is the row heard, even below a row with no usable id.**
///
/// The core drops a row it cannot name in a URL before the queue sees it; the
/// tapped index was then passed on unchanged and started the NEXT row. Fails on
/// that code: « y » plays for a tap on « x ».
#[test]
fn a_tap_below_an_unplayable_row_plays_the_row_tapped() {
    let dir = TempDir::new("tap-below-bad");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("x", &path);
    bench.track("y", &path);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let bad = crate::player::TrackRef {
        key: "not a url id".to_owned(),
        id: "pas/valide".to_owned(),
        ..track_ref_of("bad", 3)
    };
    player.command(
        Command::PlayQueue {
            tracks: vec![bad, track_ref_of("x", 3), track_ref_of("y", 3)],
            start: 1,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.3);
    assert_eq!(player.engine.current_id().as_deref(), Some("x"));
    assert_eq!(
        player.snapshot().current.map(|now| now.key).as_deref(),
        Some("x")
    );
    player.shutdown();
}

/// **An album that ends goes on with the radio of its last title**, like the
/// web (`Player.svelte#radioSeed`: every new queue is `autoplay`). The phone
/// stopped dead at the end of every album and playlist. Fails on that code: the
/// queue never grows and nothing plays after « b ».
#[test]
fn an_album_that_ends_goes_on_with_the_radio_of_its_last_title() {
    let dir = TempDir::new("album-continues");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    for id in ["a", "b", "r1", "r2"] {
        bench.track(id, &path);
    }
    bench.radio(&["r1", "r2"]);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 1,
            context: Some(nz_player::Context {
                kind: "album".to_owned(),
                id: Some("al1".to_owned()),
                title: None,
            }),
        },
        1,
    );
    let grown = pump_until(&mut sink, &player, 10.0, |snapshot| snapshot.len == 4);
    assert_eq!(grown.index, Some(1), "the top-up never moves the playhead");
    let seeds = |bench: &Bench| -> Vec<serde_json::Value> {
        bench
            .recorded()
            .into_iter()
            .filter(|request| request.line().starts_with("POST /api/radio/next"))
            .map(|request| serde_json::from_str::<serde_json::Value>(&request.body).expect("JSON"))
            .collect()
    };
    let asked = seeds(&bench);
    println!("MEASURE album continuation: {asked:?}");
    let first = asked.first().expect("a refill");
    assert_eq!(
        (first["seed"]["kind"].as_str(), first["seed"]["id"].as_str()),
        (Some("track"), Some("b")),
        "the continuation is the radio of the LAST title: {asked:?}"
    );
    let next = pump_until(&mut sink, &player, 15.0, |snapshot| {
        snapshot.index == Some(2)
    });
    assert_eq!(next.current.map(|now| now.key).as_deref(), Some("r1"));

    // The station runs out again at r2: the seed is STILL « b », never « r2 »
    // (`Player.svelte#radioSeed` keeps it), and the body says what is queued.
    bench.radio(&["r1", "r2", "r3"]);
    bench.track("r3", &path);
    pump_until(&mut sink, &player, 20.0, |_| seeds(&bench).len() >= 2);
    let asked = seeds(&bench);
    let again = asked.last().expect("a second refill");
    assert_eq!(
        (again["seed"]["kind"].as_str(), again["seed"]["id"].as_str()),
        (Some("track"), Some("b")),
        "{again}"
    );
    assert!(
        again["exclude"]
            .as_array()
            .is_some_and(|ids| ids.iter().any(|id| id == "r2")),
        "the queue is excluded: {again}"
    );
    player.shutdown();
}

/// **A connection that drops mid-track does not skip the title** (reported
/// 2026-12-01: « les sons se skip tout seuls »). The first answer declares the
/// whole FLAC and stops at 40 % of it; the engine resumes at that byte with ONE
/// `Range` request and the title plays to its end — the next row only starts
/// once « a » has really been heard through. Before: the cut body decoded to a
/// clean end at ~1.2 s and the queue moved on.
#[test]
fn a_dropped_connection_resumes_the_title_instead_of_skipping() {
    let dir = TempDir::new("cut-resume");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    let size = std::fs::metadata(&path).expect("the fixture").len() as usize;
    bench.track("a", &path);
    bench.track("b", &path);
    bench.cut("a", size * 2 / 5);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let mut heard_a = 0.0f64;
    let moved = pump_until(&mut sink, &player, 15.0, |snapshot| {
        if snapshot.index == Some(0) {
            heard_a = heard_a.max(player.position().position_s);
        }
        snapshot.index == Some(1) && snapshot.state == PlayState::Playing
    });
    let streams_a = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a") && !hit.path.contains("/ready"))
        .count();
    println!(
        "MEASURE cut at 40 %: « a » heard to {heard_a:.2} s of 3, {streams_a} stream request(s), fault {:?}",
        moved.fault
    );
    assert!(heard_a >= 2.5, "« a » was skipped at {heard_a:.2} s of 3");
    assert_eq!(streams_a, 2, "the whole answer, then ONE resume");
    assert_eq!(moved.fault, None, "a resumed cut is not a fault");
    player.shutdown();
}

/// **A body the server ends long before the title's duration is a cut, not
/// the song's end.** A GENERATED answer (no length to count against) stops at
/// ~5 % of a 45 s title: the player retries « a » at its position instead of
/// moving to « b ».
#[test]
fn an_end_long_before_the_duration_is_retried_not_skipped() {
    let dir = TempDir::new("early-end");
    let bench = Bench::start();
    let path = Fixture::Noise45.write(dir.path());
    let size = std::fs::metadata(&path).expect("the fixture").len() as usize;
    bench.track("a", &path);
    bench.track("b", &path);
    bench.end_early("a", size / 20);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    // Past the cut (~2.3 s) and the policy's first retry (2 s later): « a »
    // must be playing again, beyond where it was cut, and never « b ».
    let mut saw_b = false;
    let resumed = pump_until(&mut sink, &player, 15.0, |snapshot| {
        saw_b |= snapshot.index == Some(1);
        snapshot.index == Some(0)
            && snapshot.state == PlayState::Playing
            && player.position().position_s > 4.0
    });
    let streams_a = bench
        .since(before)
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a") && !hit.path.contains("/ready"))
        .count();
    println!(
        "MEASURE early end at 5 % of 45 s: « a » again at {:.2} s, {streams_a} stream request(s), index {:?}",
        player.position().position_s,
        resumed.index
    );
    assert!(!saw_b, "the cut title was skipped to « b »");
    assert!(streams_a >= 2, "the cut was retried ({streams_a} request)");
    player.shutdown();
}

/// **A row skipped in its first second IS a listen of 0 s** — the person's
/// quickest « non ». The web reports it (`Player.svelte#flushListen`) and the
/// server keeps it in the history the radios and the Flow learn from
/// (`_record_play`), flooring the play count itself. The native player dropped
/// every 0 s report, so those skips taught nothing. A row that never SOUNDED
/// still reports nothing (`a_row_skipped_before_it_played_reports_no_listen`).
#[test]
fn a_row_skipped_in_its_first_second_reports_a_zero_listen() {
    let dir = TempDir::new("listen-quick-skip");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    // « a » really sounding, then « Suivant » well inside its first second.
    let _ = pump_until(&mut sink, &player, 10.0, |_| {
        player.engine.current_id().as_deref() == Some("a") && player.position().position_s > 0.02
    });
    player.command(Command::Next, 2);
    let listens = wait_for_count(|| bench.listens().len(), 1, 5.0);
    let first = bench.listens().first().cloned().unwrap_or_default();
    println!("MEASURE quick skip: {listens} listen(s), first {first}");
    assert!(
        first.contains("\"a\""),
        "the quick skip of « a » was not reported: {first}"
    );
    assert!(
        first.contains("\"listened\":0"),
        "it is a 0 s listen: {first}"
    );
    player.shutdown();
}

/// **The owner's first symptom, as the device hunt measures it** (bughunt run
/// 46649876519, release APK: `taps=40 gap_ms=100 playing=0 clock_delta=no`):
/// 21 « Suivant » 100 ms apart on an ordinary queue of LONG titles served at a
/// mobile rate, then the player must be PLAYING with its clock moving.
#[test]
fn a_burst_of_next_on_long_titles_over_a_slow_link_ends_playing() {
    let dir = TempDir::new("burst-long");
    let bench = Bench::start();
    let long = Fixture::Noise45.write(dir.path());
    let ids: Vec<String> = (0..30).map(|n| format!("t{n}")).collect();
    for id in &ids {
        bench.track(id, &long);
        bench.slow(id, 256 * 1024);
    }
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| track_ref_of(id, 45)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 20.0, 0.3);
    for n in 0..21 {
        player.command(Command::Next, 2 + n);
        pump(&mut sink, 0.1);
    }
    let started = Instant::now();
    let after = pump_until(&mut sink, &player, 15.0, |snapshot| {
        snapshot.state == PlayState::Playing && player.position().position_s > 0.2
    });
    let took = started.elapsed().as_secs_f64();
    let at = player.position().position_s;
    pump(&mut sink, 1.5);
    let later = player.position().position_s;
    println!(
        "MEASURE long burst: {:?} at index {:?} after {took:.2} s, clock {at:.2} -> {later:.2}, engine on {:?}, {} requests",
        after.state,
        after.index,
        player.engine.current_id(),
        bench.requests()
    );
    assert_eq!(after.index, Some(21), "21 « Suivant » land on the 22nd row");
    assert!(
        later > at,
        "the clock moves after the burst: {at} -> {later}"
    );
    player.shutdown();
}

/// How many requests of `bench` since `from` are exactly `method target`.
fn hits_of(bench: &Bench, from: usize, method: &str, target: &str) -> Vec<Recorded> {
    bench
        .since(from)
        .into_iter()
        .filter(|hit| hit.method == method && hit.target() == target)
        .collect()
}

/// **A dead title is asked about ONCE and passed at once, with the web's
/// sentence** (`Player.svelte#probeCurrent`). The stream's `502` (Deezer's
/// metadata read failed, no `X-NS-Error`) is a moment by the policy — 2, 5,
/// 10 s of retries — but the server KNOWS the title is gone: one
/// `GET /api/track/a/probe`, `available: false`, and the row ends before the
/// first retry is due, « Titre indisponible — tu peux le remplacer ».
#[test]
fn a_dead_title_is_probed_once_and_passed_with_the_webs_sentence() {
    let dir = TempDir::new("probe-dead");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    bench.refuse("a", "502");
    bench.probe("a", r#"{"available":false,"reason":"unavailable"}"#);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let started = Instant::now();
    let moved = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.index == Some(1) && snapshot.state == PlayState::Playing
    });
    let took = started.elapsed().as_secs_f64();
    let probes = hits_of(&bench, before, "GET", "/api/track/a/probe").len();
    let streams = hits_of(&bench, before, "GET", "/api/stream/a").len();
    println!(
        "MEASURE probe dead: on « b » after {took:.2} s, {probes} probe(s), {streams} stream(s) of « a », fault {:?}",
        moved.fault
    );
    assert_eq!(probes, 1, "one probe for the row");
    assert_eq!(
        streams, 1,
        "the verdict ended the ladder before its first retry"
    );
    assert_eq!(
        moved.fault.as_deref(),
        Some(crate::player::fault::UNAVAILABLE_SENTENCE),
        "the web's own sentence"
    );
    assert_eq!(
        hits_of(&bench, before, "GET", "/api/track/b/probe").len(),
        0,
        "a title that plays is never probed"
    );
    player.shutdown();
}

/// **A title that answers 404 is marked in the lists only when the server says
/// it is dead** (`Player.svelte#probeCurrent` → `markUnavailable`). « a » is
/// gone, « b » is there after all, the server cannot say for « c »: each passed
/// at once, each asked about once, and « a » alone wears the badge, in the list
/// on screen and in the one opened afterwards. The old core asked nothing and
/// marked nothing.
#[test]
fn a_404_marks_the_title_only_when_the_server_says_it_is_dead() {
    let dir = TempDir::new("probe-404");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    let ids = ["a", "b", "c", "d"];
    for id in ids {
        bench.track(id, &path);
    }
    for id in ["a", "b", "c"] {
        bench.refuse(id, "404");
    }
    bench.probe("a", r#"{"available":false,"reason":"unavailable"}"#);
    bench.probe("c", "503");
    let (core, player) = core_and_player(&dir, bench.base());
    let rows = || -> Vec<crate::lists::Row> {
        ids.iter()
            .map(|id| crate::lists::Row {
                key: format!("row-{id}"),
                id: (*id).to_owned(),
                ..crate::lists::Row::test_row(1, id)
            })
            .collect()
    };
    let flags = |list: &crate::lists::List| -> Vec<bool> {
        list.window(0, 4)
            .iter()
            .map(|row| row.unavailable)
            .collect()
    };
    let open = core.lists().open(rows());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| track_ref_of(id, 3)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
    let on = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.index == Some(3) && snapshot.state == PlayState::Playing
    });
    assert_eq!(on.index, Some(3), "three titles passed, none waited for");
    let probes = |id: &str| hits_of(&bench, before, "GET", &format!("/api/track/{id}/probe")).len();
    let asked = || ids.map(probes);
    pump_until(&mut sink, &player, 10.0, |_| {
        flags(&open)[0] && asked() == [1, 1, 1, 0]
    });
    println!("MEASURE 404: probes {:?}, dead {:?}", asked(), flags(&open));
    assert_eq!(asked(), [1, 1, 1, 0], "one question per failed title");
    assert_eq!(flags(&open), [true, false, false, false]);
    assert_eq!(
        flags(&core.lists().open(rows())),
        [true, false, false, false],
        "and in the list opened next"
    );
    core.lists().clear_unavailable("a");
    assert_eq!(flags(&open), [false; 4], "replaced: the badge goes");
    player.shutdown();
}

/// **A good title is probed once, never once per retry.** The server answers
/// `available: true` (a bad moment): the ladder goes on as before, and its
/// second attempt asks nothing more — « once per failure, never in a loop ».
#[test]
fn a_title_the_server_still_has_is_probed_once_whatever_the_retries() {
    let dir = TempDir::new("probe-once");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    bench.refuse("a", "502");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    // The first attempt, then the 2 s retry: two streams of « a ».
    let deadline = Instant::now() + Duration::from_secs(8);
    let mut buffer = vec![0.0f32; 480 * 2];
    while hits_of(&bench, before, "GET", "/api/stream/a").len() < 2 && Instant::now() < deadline {
        sink.render(&mut buffer);
        std::thread::sleep(Duration::from_millis(10));
    }
    // The second failure is handled on the worker: let it land.
    let settle = Instant::now() + Duration::from_millis(500);
    while Instant::now() < settle {
        sink.render(&mut buffer);
        std::thread::sleep(Duration::from_millis(10));
    }
    let after = player.snapshot();
    let probes = hits_of(&bench, before, "GET", "/api/track/a/probe").len();
    let streams = hits_of(&bench, before, "GET", "/api/stream/a").len();
    println!(
        "MEASURE probe once: {streams} stream(s) of « a », {probes} probe(s), index {:?}",
        after.index
    );
    assert!(streams >= 2, "the retry ran: {streams}");
    assert_eq!(probes, 1, "one probe for the row, whatever its retries");
    assert_eq!(
        after.index,
        Some(0),
        "a bad moment never condemned the title"
    );
    player.shutdown();
}

/// **The next row is archived ONCE, four seconds after it became next**
/// (`Player.svelte`'s archive timer, `ARCHIVE_DELAY`): `POST /api/download`
/// `{"ids":["b"],"why":"prefetch"}`, the very body the web sends, so the server
/// puts it ahead of the bulk queue. Paused, so the clock and not the audio
/// decides; the web's timer does not look at the transport either.
#[test]
fn the_next_row_is_archived_once_four_seconds_after_it_became_next() {
    let dir = TempDir::new("archive-next");
    let bench = Bench::start();
    let path = Fixture::Silence8.write(dir.path());
    bench.track("a", &path);
    bench.track("b", &path);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let before = bench.requests();
    let asked = Instant::now();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 8), track_ref_of("b", 8)],
            start: 0,
            context: None,
        },
        1,
    );
    pump_until(&mut sink, &player, 5.0, |snapshot| {
        snapshot.state == PlayState::Playing
    });
    player.command(Command::Pause, 2);
    let deadline = Instant::now() + Duration::from_secs(9);
    while hits_of(&bench, before, "POST", "/api/download").is_empty() && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(50));
    }
    let took = asked.elapsed().as_secs_f64();
    // Two more ticks: nothing else is asked for the same next row.
    std::thread::sleep(Duration::from_millis(2_200));
    let downloads = hits_of(&bench, before, "POST", "/api/download");
    println!(
        "MEASURE archive next: {} request(s), the first {took:.2} s after the tap, body {:?}",
        downloads.len(),
        downloads.first().map(|hit| hit.body.clone())
    );
    assert_eq!(downloads.len(), 1, "one ask per next row");
    let body: serde_json::Value = serde_json::from_str(&downloads[0].body).expect("a JSON body");
    assert_eq!(body, serde_json::json!({"ids": ["b"], "why": "prefetch"}));
    assert!(
        took >= 3.5,
        "asked {took:.2} s after the tap: the delay is 4 s"
    );
    player.shutdown();
}

/// **The snapshot names the list that plays** (`PlayAllButton.svelte`): a list
/// header's « Lire » reads « Pause » while ITS list plays, so the shell must see
/// the context's id as well as its kind. Without `context_id` an album's header
/// could not tell its own album from another one: both said `album`.
#[test]
fn the_snapshot_names_the_context_kind_and_id() {
    let dir = TempDir::new("context-id");
    let bench = Bench::start();
    let path = Fixture::Noise45.write(dir.path());
    bench.track("a1", &path);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    assert_eq!(player.snapshot().context_id, None, "no queue, no context");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a1", 45)],
            start: 0,
            context: Some(nz_player::Context {
                kind: "album".to_owned(),
                id: Some("al-7".to_owned()),
                title: None,
            }),
        },
        1,
    );
    let snapshot = pump_until(&mut sink, &player, 15.0, |snapshot| snapshot.len == 1);
    assert_eq!(snapshot.context_kind.as_deref(), Some("album"));
    assert_eq!(
        snapshot.context_id.as_deref(),
        Some("al-7"),
        "the header compares the id too"
    );
    player.shutdown();
}

/// « Je n'aime pas cet artiste » (`actions.js#dropArtistAhead`): a queue the
/// server generated loses the titles ahead of them and skips the one playing;
/// what the person chose (a playlist, the radio started ON the artist) does not
/// move.
#[test]
fn a_disliked_artist_leaves_a_generated_queue_only() {
    let dir = TempDir::new("artist-dislike");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    for id in ["a", "b", "c", "d"] {
        bench.track(id, &tone);
    }
    let player = player_for(&dir, bench.base());
    let theirs = [
        "42".to_owned(),
        "aaaaaaaa-1111-4111-8111-111111111111".to_owned(),
    ];
    let by = |id: &str, artist: &str| crate::player::TrackRef {
        artist_id: Some(artist.to_owned()),
        ..track_ref(id)
    };
    let play = |kind: &str, context: &str| {
        player.command(
            Command::PlayQueue {
                // One names the artist by its row, the other by its Deezer id.
                tracks: vec![
                    by("a", "42"),
                    by("b", "7"),
                    by("c", &theirs[1]),
                    by("d", "7"),
                ],
                start: 0,
                context: Some(crate::player::Context {
                    kind: kind.to_owned(),
                    id: Some(context.to_owned()),
                    title: None,
                }),
            },
            1,
        );
        let skipped = player.drop_artist(&theirs);
        let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
        (skipped, keys, player.snapshot().index)
    };
    let all = ["a", "b", "c", "d"].map(str::to_owned).to_vec();
    assert_eq!(play("playlist", "p"), (false, all.clone(), Some(0)));
    assert_eq!(play("radio", "artist:42"), (false, all, Some(0)));
    let left = ["a", "b", "d"].map(str::to_owned).to_vec();
    assert_eq!(play("radio", "track:9"), (true, left.clone(), Some(1)));
    for kind in ["reco", "mood", "releases", "discover"] {
        assert_eq!(play(kind, ""), (true, left.clone(), Some(1)), "{kind}");
    }
    // A chosen queue keeps its own titles and loses what a top-up put behind.
    let row = |id: &str, artist: &str| by(id, artist).entry().expect("a row");
    play("playlist", "p");
    player
        .lock()
        .state
        .extend(vec![row("e", "42"), row("f", "7")], 2);
    assert!(
        !player.drop_artist(&theirs),
        "the title playing is not touched"
    );
    let keys: Vec<String> = player.queue_rows().into_iter().map(|row| row.key).collect();
    assert_eq!(keys, ["a", "b", "c", "d", "f"]);
    player.shutdown();
}
