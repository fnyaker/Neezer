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

    // One second of real-time audio: the analyser runs at ~94 Hz.
    let before = viz.frames();
    let _ = pump(&mut sink, 1.0);
    let bars_per_second = viz.frames() - before;
    let frame = viz.frame();
    let loudest = frame.bars.iter().cloned().fold(0.0f32, f32::max);
    eprintln!("bars: {bars_per_second} frames in 1 s, loudest bar {loudest:.3}");
    assert!(
        bars_per_second >= 50,
        "{bars_per_second} frames in a second"
    );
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

/// The phone's power-saving output: a quarter of a second per callback, and
/// the same quarter of a second of latency. Before the pacer, the analysis got
/// one burst per callback (most of it lost to the 8 192-frame ring) and the
/// bars moved four times a second.
#[test]
fn a_device_pulling_a_quarter_second_per_callback_still_draws_every_frame() {
    const BURST: usize = 12_000;
    let dir = TempDir::new("viz-burst");
    let bench = Bench::start();
    let path = Fixture::Noise45.write(dir.path());
    bench.track("n", &path);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.engine.set_external_output(nz_audio::OutputInfo {
        device: "burst".to_string(),
        sample_rate: 48_000,
        channels: 2,
        latency_frames: BURST as u64,
    });
    let viz = viz_over(&player);
    viz.set_shape(40, 200);
    viz.set_visible("bars", true);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("n", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.05);

    // Ten looks per callback, 25 ms apart; the first two callbacks prime.
    let (mut looks, mut moving) = (0usize, 0usize);
    for callback in 0..10 {
        let mut buffer = vec![0.0f32; BURST * 2];
        sink.render(&mut buffer);
        for _ in 0..10 {
            let before = viz.frames();
            thread::sleep(Duration::from_millis(25));
            if callback >= 2 {
                looks += 1;
                if viz.frames() > before {
                    moving += 1;
                }
            }
        }
    }
    eprintln!("burst: the picture moved in {moving} of {looks} looks");
    assert!(
        moving * 100 >= looks * 90,
        "moved in {moving} of {looks} looks"
    );
    let loudest = viz.frame().bars.iter().cloned().fold(0.0f32, f32::max);
    assert!(loudest > 0.05, "flat bars: {loudest}");
    viz.shutdown();
}
