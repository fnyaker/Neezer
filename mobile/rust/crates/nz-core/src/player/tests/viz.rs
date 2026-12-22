//! The visualiser over the REAL player's tap: a title plays through the engine
//! and the service publishes frames at the analyser's cadence, with a trace
//! for the scope. Reported 2026-12-03 on a phone: « l'oscillo n'affiche rien,
//! les barres tournent à 1 fps voire moins ».

use super::*;
use crate::player::Command;
use crate::viz::Viz;
use crate::viz::tap::TapSource;

fn viz_over(player: &Arc<Player>) -> Arc<Viz> {
    let tapped = Arc::clone(player);
    Viz::new(
        Arc::clone(&player.core),
        Arc::new(move || {
            tapped
                .subscribe_viz_tap()
                .map(|tap| Box::new(tap) as Box<dyn TapSource>)
        }),
    )
}

#[test]
fn the_real_tap_feeds_the_bars_and_the_scope_at_the_analysers_rate() {
    let dir = TempDir::new("viz-real");
    let bench = Bench::start();
    let path = Fixture::Tone440.write(dir.path());
    bench.track("t", &path);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let viz = viz_over(&player);
    viz.set_shape(40, 200);
    viz.set_visible("bars", true);

    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("t", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.05);

    // Real-time audio until the analysis has looked at its pacer a hundred
    // times: a busy machine spaces the looks, it does not empty them.
    let before = (viz.passes(), viz.frames());
    let started = Instant::now();
    while viz.passes() < before.0 + 100 {
        assert!(started.elapsed().as_secs() < 60, "the analysis stopped");
        let _ = pump(&mut sink, 0.1);
    }
    let (looks, drawn) = (viz.passes() - before.0, viz.frames() - before.1);
    let frame = viz.frame();
    let loudest = frame.bars.iter().cloned().fold(0.0f32, f32::max);
    eprintln!("bars: {drawn} frames in {looks} looks, loudest bar {loudest:.3}");
    assert!(drawn * 2 >= looks, "{drawn} frames in {looks} looks");
    assert!(loudest > 0.05, "the bars stay flat: {:?}", frame.bars);

    // The scope: its own view and mode.
    viz.set_mode("scope").expect("the mode");
    viz.set_visible("scope", true);
    let _ = pump(&mut sink, 0.6);
    let frame = viz.frame();
    let span = frame
        .scope_a
        .chunks(2)
        .map(|pair| (pair[1] - pair[0]).abs())
        .fold(0.0f32, f32::max);
    eprintln!(
        "scope: {} columns, widest {span:.3}, signal {}",
        frame.scope_a.len() / 2,
        frame.signal
    );
    assert!(!frame.scope_a.is_empty(), "no trace at all");
    assert!(
        span > 0.01,
        "a flat trace: {:?}",
        &frame.scope_a[..frame.scope_a.len().min(16)]
    );
    viz.shutdown();
}

/// A player on a device of a quarter of a second of latency, its bars drawn.
fn drawn(
    dir: &TempDir,
    bench: &Bench,
    latency: usize,
) -> (Arc<Player>, nz_audio::ExternalSink, Arc<Viz>) {
    let player = player_for(dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.engine.set_external_output(nz_audio::OutputInfo {
        device: "burst".to_string(),
        sample_rate: 48_000,
        channels: 2,
        latency_frames: latency as u64,
    });
    let viz = viz_over(&player);
    viz.set_shape(40, 200);
    viz.set_visible("bars", true);
    player.command(
        Command::PlayQueue {
            tracks: ["n", "o", "p"].map(|id| track_ref_of(id, 45)).to_vec(),
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.05);
    (player, sink, viz)
}

/// The phone's power-saving output: a quarter of a second per callback, and
/// the same quarter of a second of latency. Before the pacer, the analysis got
/// one burst per callback (most of it lost to the 8 192-frame ring) and the
/// bars moved four times a second.
///
/// Judged against the SAME audio pulled 25 ms at a time in the same loop. Both
/// devices pull on the wall clock, as theirs do, and a look lasts until each
/// analysis has looked at its pacer three more times: on a busy machine the
/// looks are longer, not emptier. One where the steady picture held (this very
/// loop was kept waiting) says nothing of the other.
#[test]
fn a_device_pulling_a_quarter_second_per_callback_still_draws_every_frame() {
    const BURST: usize = 12_000;
    const SLICE: usize = 1_200;
    const LOOKS: usize = 80;
    let (dir, steady_dir) = (TempDir::new("viz-burst"), TempDir::new("viz-steady"));
    let bench = Bench::start();
    // Two minutes of it: a machine at its knees takes one to look eighty times.
    for id in ["n", "o", "p"] {
        bench.track(id, &Fixture::Noise45.write(dir.path()));
    }
    let (_player, mut sink, viz) = drawn(&dir, &bench, BURST);
    let (_steady_player, mut steady_sink, steady_viz) = drawn(&steady_dir, &bench, BURST);

    let mut buffer = vec![0.0f32; BURST * 2];
    let (mut pulled, mut pulled_steady) = (0usize, 0usize);
    let (mut looks, mut moving) = (0usize, 0usize);
    let count = |viz: &Viz| (viz.passes(), viz.frames());
    let mut before = (count(&viz), count(&steady_viz));
    let mut loudest = 0.0f32;
    let started = Instant::now();
    while looks < LOOKS {
        assert!(
            started.elapsed().as_secs() < 120,
            "{looks} looks in 120 s, {moving} moved: {before:?}"
        );
        let due = (started.elapsed().as_secs_f64() * 48_000.0) as usize;
        while pulled <= due {
            sink.render(&mut buffer);
            pulled += BURST;
        }
        while pulled_steady <= due {
            steady_sink.render(&mut buffer[..SLICE * 2]);
            pulled_steady += SLICE;
        }
        thread::sleep(Duration::from_millis(2));
        let now = (count(&viz), count(&steady_viz));
        if now.0.0 < before.0.0 + 3 || now.1.0 < before.1.0 + 3 {
            continue;
        }
        // The first two callbacks prime.
        if due > 2 * BURST && now.1.1 > before.1.1 {
            looks += 1;
            moving += usize::from(now.0.1 > before.0.1);
            loudest = viz.frame().bars.iter().cloned().fold(loudest, f32::max);
        }
        before = now;
    }
    eprintln!("burst: the picture moved in {moving} looks of {looks}");
    assert!(
        moving * 100 >= looks * 90,
        "moved in {moving} of the {looks} looks the steady device moved in"
    );
    assert!(loudest > 0.05, "flat bars: {loudest}");
    viz.shutdown();
    steady_viz.shutdown();
}
