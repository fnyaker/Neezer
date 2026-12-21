//! **The head of the next title, and a tap that sounds from it** — the SPA's
//! `playcache.js#prefetchHead` and `Player.svelte#startHeadHandover`, held to
//! what goes on the wire (the bench records every request, with its
//! `X-NS-Background`) and to what comes out of the mixer (the sink's frames).
//!
//! Counts, not times: every wait is on an event — a request recorded, a file in
//! the play cache, the engine's clock past a point — and a duration is only the
//! bound after which the test fails.

use std::time::{Duration, Instant};

use super::*;
use crate::player::{Command, head};

/// The requests for `id`'s audio: its stream (whole or sliced) and its head.
fn audio_requests(bench: &Bench, id: &str) -> Vec<Recorded> {
    let whole = format!("/api/stream/{id}");
    let head = format!("/api/stream/{id}/head");
    bench
        .recorded()
        .into_iter()
        .filter(|request| request.target() == whole || request.target() == head)
        .collect()
}

fn is_head(request: &Recorded) -> bool {
    request.target().ends_with("/head")
}

/// Pumps until `done()` holds, collecting the frames, or fails after `seconds`.
fn pump_while(
    sink: &mut nz_audio::ExternalSink,
    seconds: f64,
    what: &str,
    mut done: impl FnMut() -> bool,
) -> Vec<f32> {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    let mut frames = Vec::new();
    while !done() {
        assert!(Instant::now() < deadline, "never happened: {what}");
        frames.extend(pump(sink, 0.01));
    }
    frames
}

/// The longest run of silent frames after the first audible one, in ms at
/// 48 kHz: a hand-over that opened a hole in the sound shows here.
fn longest_hole_ms(frames: &[f32]) -> f64 {
    let pairs: Vec<f32> = frames
        .chunks(2)
        .map(|pair| pair[0].abs().max(pair.get(1).copied().unwrap_or(0.0).abs()))
        .collect();
    let Some(first) = pairs.iter().position(|level| *level > 1e-3) else {
        return f64::INFINITY;
    };
    let last = pairs
        .iter()
        .rposition(|level| *level > 1e-3)
        .unwrap_or(first);
    let (mut run, mut longest) = (0usize, 0usize);
    for level in &pairs[first..=last] {
        if *level < 1e-4 {
            run += 1;
            longest = longest.max(run);
        } else {
            run = 0;
        }
    }
    longest as f64 / 48.0
}

/// A row whose next title has a head: the warmer asks for it ONCE, on the
/// background lane, before its own whole-file fetch of that title.
///
/// Measured (this test): the wire for the next row reads [the engine's voice
/// preload `GET /api/stream/b?…` (bg), `GET /api/stream/b/head` (bg), the
/// warmer's whole file `GET /api/stream/b?…` (bg)] — 1 head, 2 whole-file asks,
/// the head between them.
#[test]
fn the_next_rows_head_is_asked_once_in_the_background_before_its_whole_file() {
    let dir = TempDir::new("head-next");
    let bench = Bench::start();
    let file = Fixture::Noise45.write(dir.path());
    let head6 = Fixture::Head6.write(dir.path());
    bench.track("a", &file).track("b", &file).head("b", &head6);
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
    // The warmer is done with the next row when its whole file is in the play
    // cache (it runs 3 s after the row playing became playable).
    let track = nz_model::TrackId::new("b");
    let _ = pump_while(&mut sink, 40.0, "the next row kept whole", || {
        core.cache()
            .play_cache()
            .lookup_at_least(&track, nz_api::Quality::Opus64, true)
            .ok()
            .flatten()
            .is_some()
    });
    let wire = audio_requests(&bench, "b");
    println!(
        "MEASURE next row on the wire: {:?}",
        wire.iter()
            .map(|r| format!("{}{}", r.line(), if r.background { " (bg)" } else { "" }))
            .collect::<Vec<_>>()
    );
    let heads: Vec<usize> = (0..wire.len()).filter(|i| is_head(&wire[*i])).collect();
    assert_eq!(heads.len(), 1, "one head ask, never two: {wire:?}");
    assert!(
        wire[heads[0]].background,
        "the head is a background ask: {wire:?}"
    );
    let wholes: Vec<usize> = (0..wire.len()).filter(|i| !is_head(&wire[*i])).collect();
    assert!(
        wire.iter().all(|r| r.background),
        "nothing for the next row is the person's lane: {wire:?}"
    );
    // The warmer's whole file ONLY: the engine's voice for the next row is
    // built from that copy (`Job::Warmed`), never opened beside it at the start
    // of the row playing — the web asks nothing else for the next title
    // (docs/parity/04-playback.md A16/A18; the old core asked it twice).
    assert_eq!(
        wholes.len(),
        1,
        "the warmer's whole file, and no voice preload beside it: {wire:?}"
    );
    assert!(
        heads[0] < wholes[0],
        "the head comes before the warmer's whole file: {wire:?}"
    );
    assert!(
        head::cached(core.cache(), "b"),
        "the head is kept on the device"
    );
    // Kept under its own key, never as the row: the row's own copy is the
    // whole file, and the head is not a quality of it.
    let entries = core.cache().play_cache().entries().expect("the entries");
    assert!(
        entries
            .iter()
            .any(|(track, quality)| track.as_str() == "head:b" && *quality == head::HEAD_QUALITY),
        "{entries:?}"
    );
    player.shutdown();
}

/// A next row already on the device (a complete play-cache copy, the same
/// lookup a download goes through) is asked NOTHING: no head, no whole file.
#[test]
fn a_next_row_on_the_device_gets_no_head() {
    let dir = TempDir::new("head-ondevice");
    let bench = Bench::start();
    let file = Fixture::Noise45.write(dir.path());
    let head6 = Fixture::Head6.write(dir.path());
    bench.track("a", &file).track("b", &file).head("b", &head6);
    let (core, player) = core_and_player(&dir, bench.base());
    let copy = dir.path().join("b-copy.flac");
    std::fs::copy(&file, &copy).expect("a copy");
    let bytes = std::fs::metadata(&copy).expect("the copy").len();
    assert!(crate::player::publish_spool(
        core.cache(),
        "b",
        nz_api::Quality::Flac,
        &copy,
        bytes
    ));
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    // The warmer reached the row: it read the file into the RAM slot.
    let _ = pump_while(&mut sink, 30.0, "the next row read into RAM", || {
        player.ram_bytes() > 0
    });
    let wire = audio_requests(&bench, "b");
    println!(
        "MEASURE next row on the device, on the wire: {} request(s)",
        wire.len()
    );
    assert!(
        wire.is_empty(),
        "a row on the device costs no request: {wire:?}"
    );
    assert!(!head::cached(core.cache(), "b"));
    player.shutdown();
}

/// A title the server has not archived answers its head with `503` +
/// `Retry-After`: asked once, never retried, nothing kept — and the whole-file
/// fetch that follows still runs (it is what queues the archive).
#[test]
fn a_503_head_leaves_no_head_and_is_not_asked_again() {
    let dir = TempDir::new("head-503");
    let bench = Bench::start();
    let file = Fixture::Noise45.write(dir.path());
    bench.track("a", &file).track("b", &file);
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
    let track = nz_model::TrackId::new("b");
    let _ = pump_while(&mut sink, 40.0, "the next row kept whole", || {
        core.cache()
            .play_cache()
            .lookup_at_least(&track, nz_api::Quality::Opus64, true)
            .ok()
            .flatten()
            .is_some()
    });
    let heads = audio_requests(&bench, "b")
        .into_iter()
        .filter(is_head)
        .count();
    println!("MEASURE 503 head: asked {heads} time(s)");
    assert_eq!(heads, 1, "a refused head is not asked again");
    assert!(!head::cached(core.cache(), "b"), "a 503 leaves no head");
    player.shutdown();
}

/// What a cold tap on a row whose head is on the device needs: the head kept,
/// the rest served as a `?start=` slice, and that rest HELD at the server
/// until the test opens the gate (a slow link, without a clock).
fn headed_row(dir: &TempDir, bench: &Bench, core: &Core, id: &str) -> Arc<Gate> {
    let rest = Fixture::Tone440.write(dir.path());
    let head6 = Fixture::Head6.write(dir.path());
    bench.track(id, &rest).slice(id, &rest);
    assert!(head::store(
        core.cache(),
        id,
        &std::fs::read(&head6).expect("the head")
    ));
    bench.hold(id)
}

fn tap(player: &Player, rows: Vec<crate::player::TrackRef>) {
    player.command(
        Command::PlayQueue {
            tracks: rows,
            start: 0,
            context: None,
        },
        1,
    );
}

/// The tap sounds from the head while the stream is not even answered, the
/// rest is opened ONCE at `?start=5.700` on the person's lane, and it takes
/// over without a hole; the bar keeps the track's own length.
///
/// Measured (this test): the head sounds with 1 request out (the held
/// `?start=5.700`), 0 whole-file asks, 0 head asks; after the hand-over still 1
/// request, and the longest silence after the first sound is printed below
/// (0.0 ms: the mixer's gapless handover, in the same buffer).
#[test]
fn a_cold_tap_sounds_from_the_head_and_opens_the_rest_once() {
    let dir = TempDir::new("head-tap");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let gate = headed_row(&dir, &bench, &core, "h");
    let (_, mut sink) = player.take_sink().expect("the sink");
    tap(&player, vec![track_ref_of("h", 9)]);
    // A second of sound with the stream still held at the server: it is the
    // head that is heard.
    let mut frames = pump_while(&mut sink, 15.0, "a second of the head", || {
        player.position().position_s > 1.0
    });
    let wire = audio_requests(&bench, "h");
    println!(
        "MEASURE cold tap, while the head sounds: {:?}",
        wire.iter().map(Recorded::line).collect::<Vec<_>>()
    );
    assert_eq!(wire.len(), 1, "only the rest is asked: {wire:?}");
    assert_eq!(wire[0].query("start"), Some("5.700"), "{wire:?}");
    assert!(!wire[0].background, "the rest is the person's own lane");
    assert_eq!(player.head_counts(), (1, 0));
    gate.open();
    frames.extend(pump_while(&mut sink, 15.0, "past the hand-over", || {
        player.position().position_s > 6.5
    }));
    let hole = longest_hole_ms(&frames);
    let first = frames
        .chunks(2)
        .position(|pair| pair[0].abs() > 1e-3)
        .map_or(f64::INFINITY, |frame| frame as f64 / 48.0);
    println!("MEASURE cold tap: first sound after {first:.0} ms of rendered audio");
    assert!(first <= 300.0, "the head took {first:.0} ms to sound");
    let wire = audio_requests(&bench, "h");
    println!(
        "MEASURE hand-over: {} request(s) for the row, longest silence after the first sound {hole:.1} ms",
        wire.len()
    );
    assert_eq!(wire.len(), 1, "the rest is opened once: {wire:?}");
    assert_eq!(player.head_counts(), (1, 1), "the rest took over");
    assert!(hole <= 25.0, "the hand-over opened {hole:.1} ms of silence");
    let position = player.position();
    assert_eq!(
        position.duration_s, 9.0,
        "the bar keeps the track's own length"
    );
    assert_eq!(
        player.snapshot().index,
        Some(0),
        "a head's end never advances"
    );
    player.shutdown();
}

/// The rest not there when the head runs out: the head plays to its end, then
/// the track goes on from that point through `?start=` (`finishHead`) — the
/// web's two asks (the first abandoned), never a skip.
#[test]
fn a_head_that_runs_out_goes_on_from_where_it_stops() {
    let dir = TempDir::new("head-runout");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let gate = headed_row(&dir, &bench, &core, "h");
    let (_, mut sink) = player.take_sink().expect("the sink");
    tap(&player, vec![track_ref_of("h", 9)]);
    let _ = pump_while(&mut sink, 20.0, "the head's end asking again", || {
        audio_requests(&bench, "h").len() >= 2
    });
    let wire = audio_requests(&bench, "h");
    println!(
        "MEASURE head ran out: {:?}",
        wire.iter().map(Recorded::line).collect::<Vec<_>>()
    );
    assert_eq!(wire.len(), 2, "{wire:?}");
    assert!(
        wire.iter()
            .all(|r| r.query("start") == Some("5.700") && !r.background),
        "{wire:?}"
    );
    assert_eq!(
        player.snapshot().index,
        Some(0),
        "the head's end did not skip"
    );
    gate.open();
    let _ = pump_while(&mut sink, 15.0, "the track going on", || {
        player.position().position_s > 6.2
    });
    assert_eq!(player.snapshot().index, Some(0));
    assert_eq!(
        player.head_counts(),
        (1, 0),
        "no hand-over: the head ran out"
    );
    assert_eq!(audio_requests(&bench, "h").len(), 2, "nothing more");
    player.shutdown();
}

/// A seek past the head leaves it at once for the stream AT the target, one
/// request (`?start=7.000`), and the rest opened for 5.7 is dropped.
#[test]
fn a_seek_past_the_head_opens_the_target_at_once() {
    let dir = TempDir::new("head-seekpast");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let gate = headed_row(&dir, &bench, &core, "h");
    let (_, mut sink) = player.take_sink().expect("the sink");
    tap(&player, vec![track_ref_of("h", 12)]);
    let _ = pump_while(&mut sink, 15.0, "the head sounding", || {
        player.position().position_s > 0.5
    });
    player.command(Command::Seek { s: 7.0 }, 2);
    let _ = pump_while(&mut sink, 10.0, "the seek's request", || {
        audio_requests(&bench, "h").len() >= 2
    });
    gate.open();
    let _ = pump_while(&mut sink, 15.0, "the target heard", || {
        player.position().position_s > 7.3
    });
    let wire = audio_requests(&bench, "h");
    println!(
        "MEASURE seek past the head: {:?}",
        wire.iter().map(Recorded::line).collect::<Vec<_>>()
    );
    let starts: Vec<Option<&str>> = wire.iter().map(|r| r.query("start")).collect();
    assert_eq!(starts, vec![Some("5.700"), Some("7.000")], "{wire:?}");
    assert!(!wire.iter().any(|r| r.background));
    assert_eq!(player.head_counts(), (1, 0), "the rest never took over");
    assert_eq!(player.snapshot().index, Some(0));
    player.shutdown();
}

/// A seek INSIDE the head is answered from its own bytes — no request — and
/// the rest queued behind it still takes over.
#[test]
fn a_seek_inside_the_head_asks_nothing() {
    let dir = TempDir::new("head-seekin");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let gate = headed_row(&dir, &bench, &core, "h");
    gate.open();
    let (_, mut sink) = player.take_sink().expect("the sink");
    tap(&player, vec![track_ref_of("h", 9)]);
    let _ = pump_while(&mut sink, 15.0, "the head sounding", || {
        player.position().position_s > 1.5
    });
    player.command(Command::Seek { s: 0.5 }, 2);
    let _ = pump_while(&mut sink, 5.0, "the seek landing", || {
        player.position().position_s < 1.2
    });
    let _ = pump_while(&mut sink, 15.0, "past the hand-over", || {
        player.position().position_s > 6.5
    });
    let wire = audio_requests(&bench, "h");
    println!("MEASURE seek inside the head: {} request(s)", wire.len());
    assert_eq!(wire.len(), 1, "the seek asked nothing: {wire:?}");
    assert_eq!(player.head_counts(), (1, 1));
    player.shutdown();
}

/// A new track drops the head and its rest: the rest answered afterwards is
/// never installed, and the queue stays on the row chosen.
#[test]
fn a_new_track_drops_the_head_and_its_rest() {
    let dir = TempDir::new("head-next-track");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let gate = headed_row(&dir, &bench, &core, "h");
    let other = Fixture::Tone610.write(dir.path());
    bench.track("t", &other);
    let (_, mut sink) = player.take_sink().expect("the sink");
    tap(&player, vec![track_ref_of("h", 9), track_ref_of("t", 3)]);
    let _ = pump_while(&mut sink, 15.0, "the head sounding", || {
        player.position().position_s > 0.5
    });
    player.command(Command::Next, 2);
    let _ = pump_while(&mut sink, 15.0, "the next row heard", || {
        player.snapshot().index == Some(1) && player.position().position_s > 0.3
    });
    gate.open();
    let _ = pump(&mut sink, 1.0);
    assert_eq!(player.snapshot().index, Some(1));
    assert_eq!(player.engine.current_id().as_deref(), Some("t"));
    assert_eq!(player.head_counts(), (1, 0));
    assert_eq!(audio_requests(&bench, "h").len(), 1, "nothing asked again");
    player.shutdown();
}
