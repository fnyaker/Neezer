//! **« Transition adoucie » and the preloaded next title, on the phone** (the
//! owner's report, 2026-12-03: « la transition adoucie ne marche pas du tout
//! en natif, le preload on dirait que non plus ou alors c'est anormalement
//! lent »).
//!
//! Each test below reproduces one root cause and fails on the code before the
//! fix; the numbers measured on both sides are written next to the assertions:
//!
//! - the skip fade (`fade.onSkip` / `fade.skipSeconds`) never reached the
//!   engine — `AudioSettings` had no field for it and `apply_audio` sent
//!   `FadeSettings { ..Default::default() }` (`on_skip: false`) — and the
//!   mixer's promotion always took the 60 ms cut whatever the setting said;
//! - a step onto a row that was NOT preloaded cut the old title dead;
//! - the fade settings a migration (or the web) left in `kv` were shown ON by
//!   the card while the player kept `crossfade_s = 0`;
//! - a seek, a restart, or a preload that landed before the load it followed
//!   dropped the preloaded voice, and nothing ever built it again: the next
//!   title opened cold at the end (no crossfade, a gap) and on « Suivant »;
//! - « Suivant » onto the preloaded row asked the server for that row's silence
//!   bounds on the `User` lane before promoting a voice already decoded;
//! - « Vider la file » left the removed row's voice queued in the mixer;
//! - a row with no catalogue duration was faded out the moment its successor
//!   was preloaded.
//!
//! Tones are told apart by their frequency (440 Hz out, 610 Hz in), measured on
//! 40 ms Hann windows: 25 Hz bins, the two tones 6.8 bins apart, so one tone's
//! leakage into the other's bin is far under the 0.02 threshold (−28 dB under
//! the fixtures' 0.5 amplitude).

use std::time::{Duration, Instant};

use super::*;
use crate::audiofx::AudioFx;
use crate::player::Command;

/// 40 ms at 48 kHz.
const WINDOW: usize = 1_920;
/// A tone is "there" above this amplitude (the fixtures play at 0.5).
const PRESENT: f64 = 0.02;

/// The amplitude of `hz` in the left channel of one window (Hann, Goertzel).
fn tone_amp(frames: &[f32], hz: f64) -> f64 {
    let n = frames.len() / 2;
    if n == 0 {
        return 0.0;
    }
    let w = std::f64::consts::TAU * hz / 48_000.0;
    let coeff = 2.0 * w.cos();
    let (mut s1, mut s2) = (0.0f64, 0.0f64);
    for index in 0..n {
        let hann =
            0.5 - 0.5 * (std::f64::consts::TAU * index as f64 / (n as f64 - 1.0).max(1.0)).cos();
        let x = f64::from(frames[index * 2]) * hann;
        let s0 = x + coeff * s1 - s2;
        s2 = s1;
        s1 = s0;
    }
    let power = s1 * s1 + s2 * s2 - coeff * s1 * s2;
    // A Hann window keeps a quarter of a full-scale tone's |X| = A·N/2.
    4.0 * power.max(0.0).sqrt() / n as f64
}

/// How many 40 ms windows of `frames` carry `hz`, `other`, and both.
fn windows(frames: &[f32], hz: f64, other: f64) -> (usize, usize, usize) {
    let (mut one, mut two, mut both) = (0, 0, 0);
    let (chunks, _) = frames.as_chunks::<{ WINDOW * 2 }>();
    for window in chunks {
        let a = tone_amp(window, hz) > PRESENT;
        let b = tone_amp(window, other) > PRESENT;
        one += usize::from(a);
        two += usize::from(b);
        both += usize::from(a && b);
    }
    (one, two, both)
}

fn wait_preloaded(player: &Player, sink: &mut nz_audio::ExternalSink, id: &str, seconds: f64) {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    while player.engine.preloaded_id().as_deref() != Some(id) {
        assert!(
            Instant::now() < deadline,
            "« {id} » never became the preloaded voice (preloaded: {:?})",
            player.engine.preloaded_id()
        );
        let _ = pump(sink, 0.01);
    }
}

/// Pumps `seconds` and answers whether `id` was the preloaded voice at the end.
fn preloaded_after(
    player: &Player,
    sink: &mut nz_audio::ExternalSink,
    id: &str,
    seconds: f64,
) -> bool {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    while Instant::now() < deadline {
        if player.engine.preloaded_id().as_deref() == Some(id) {
            return true;
        }
        let _ = pump(sink, 0.01);
    }
    player.engine.preloaded_id().as_deref() == Some(id)
}

fn crossfade(player: &Player, fade_s: f32, skip_s: f32) {
    let mut audio = player.audio();
    audio.crossfade_s = fade_s;
    audio.skip_fade_s = skip_s;
    player.set_audio(audio);
}

/// **The fade the person chose on the web (or that the migration copied) is
/// the one the engine plays with, from the first track.** The card reads
/// `fade.*` from `kv`; the player read only its own `crossfade_s`, 0 for a
/// device that never saved the card — so « Fondu enchaîné » showed ON and
/// nothing blended. Old code: `enabled = false`, `on_skip = false`.
#[test]
fn the_fade_left_in_kv_reaches_the_engine_at_start() {
    let dir = TempDir::new("fade-kv");
    let bench = Bench::start();
    let core = Arc::new(core_for(&dir, bench.base()));
    let kv = core.cache().kv();
    kv.set("fade.enabled", &true).unwrap();
    kv.set("fade.seconds", &4.0f64).unwrap();
    kv.set("fade.onSkip", &true).unwrap();
    kv.set("fade.skipSeconds", &2.0f64).unwrap();
    let player = Player::open(Arc::clone(&core)).expect("the player starts");
    let fade = player.engine.fade();
    println!("engine fade at start: {fade:?}");
    assert!(
        fade.enabled,
        "« Fondu enchaîné » is on in kv, off in the engine"
    );
    assert_eq!(fade.seconds, 4.0);
    assert!(
        fade.on_skip,
        "« Adoucir les changements manuels » never reached the engine"
    );
    assert_eq!(fade.skip_seconds, 2.0);
    assert_eq!(
        player.audio().crossfade_s,
        4.0,
        "the player's own copy follows"
    );
    player.shutdown();
}

/// **The skip-fade switch and slider reach the engine, live.** Old code: the
/// card's save wrote `kv` and `crossfade_s` only; `on_skip` stayed `false`
/// whatever the person chose (`overlap_seconds(true)` = 0.06 s always).
#[test]
fn the_skip_fade_card_reaches_the_engine_live() {
    let dir = TempDir::new("fade-card");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let fx = AudioFx::new(Arc::clone(&core), Arc::clone(&player));
    let mut settings = fx.settings();
    settings.crossfade_enabled = true;
    settings.crossfade_s = 3.0;
    settings.crossfade_on_skip = true;
    settings.crossfade_skip_s = 2.0;
    fx.save(settings.clone());
    let fade = player.engine.fade();
    println!(
        "after the card: {fade:?}, skip overlap {} s",
        fade.overlap_seconds(true)
    );
    assert!(fade.enabled && fade.seconds == 3.0);
    assert!(
        fade.on_skip,
        "the skip fade's switch did not reach the engine"
    );
    assert_eq!(fade.overlap_seconds(true), 2.0);

    // Off again: the plain 60 ms cut, at once.
    settings.crossfade_on_skip = false;
    fx.save(settings);
    // `crossfade::SKIP_CUT_SECONDS`, the web player's `SKIP_FADE`.
    assert_eq!(player.engine.fade().overlap_seconds(true), 0.06);
    player.shutdown();
}

/// **The end-of-track crossfade blends the two titles** (1 s, a 3 s title
/// whose catalogue duration is its real one). Measured: 440 Hz and 610 Hz
/// both audible in 25 windows of 40 ms (1.0 s) before and after the fix — the
/// natural end itself was not broken; `the_crossfade_is_equal_power` used rows
/// that claim 200 s, so its fade never started and it measured a gapless seam.
#[test]
fn the_natural_end_blends_for_the_fade_seconds() {
    let dir = TempDir::new("fade-end");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 0.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    let played = pump(&mut sink, 4.0);
    let (low, high, both) = windows(&played, 440.0, 610.0);
    println!("natural end: 440 Hz in {low}, 610 Hz in {high}, both in {both} windows of 40 ms");
    assert!(
        both >= 20,
        "the two titles overlapped in {both} windows of 40 ms, not the 1 s fade (25)"
    );
    player.shutdown();
}

/// **« Suivant » with « Adoucir les changements manuels » blends for the skip
/// seconds.** Old code: 440 Hz heard in 2 windows of 40 ms after the tap, both
/// tones in 2 (the 60 ms cut whatever the setting); new: 440 Hz in 25, both in
/// 24 — the 1 s blend. In between, the old voice's decoder was stopped at the
/// promotion and its ring ran dry after 0.5 s (13 windows).
#[test]
fn a_manual_next_blends_for_the_skip_seconds() {
    let dir = TempDir::new("fade-skip");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 1.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    wait_preloaded(&player, &mut sink, "high", 5.0);
    player.command(Command::Next, 2);
    let after = pump(&mut sink, 1.4);
    let (low, high, both) = windows(&after, 440.0, 610.0);
    println!("manual next: 440 Hz in {low}, 610 Hz in {high}, both in {both} windows of 40 ms");
    assert!(
        both >= 20,
        "the skip blended in {both} windows of 40 ms, not the 1 s chosen (25)"
    );
    assert!(
        high >= 30,
        "the next title is not the one that stays: {high} windows"
    );
    player.shutdown();
}

/// **A step onto a row that was not preloaded fades the old title out instead
/// of cutting it, and the new one rises under it.** Old code: 0 windows of
/// 440 Hz after « Précédent » (`stop_current`, a dead cut, then silence until
/// the stream opens), both tones in 0; new: 440 Hz in 24, both in 23.
#[test]
fn a_step_onto_a_row_not_preloaded_fades_the_old_one_out() {
    let dir = TempDir::new("fade-prev");
    let bench = Bench::start();
    bench.track("before", &Fixture::Tone610.write(dir.path()));
    bench.track("playing", &Fixture::Tone440.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 1.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("before", 3), track_ref_of("playing", 3)],
            start: 1,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.3);
    player.command(Command::Prev, 2);
    let after = pump(&mut sink, 1.4);
    let (old, new, both) = windows(&after, 440.0, 610.0);
    println!("step back: 440 Hz in {old}, 610 Hz in {new}, both in {both} windows of 40 ms");
    assert!(
        old >= 15,
        "the old title was cut instead of faded: 440 Hz in {old} windows of 40 ms"
    );
    assert!(
        both >= 5,
        "the new title never rose under the old one ({both})"
    );
    assert!(new >= 20, "the row stepped to did not play ({new})");
    let snapshot = wait_state(&player, 2.0, |s| s.index == Some(0));
    assert_eq!(snapshot.index, Some(0));
    player.shutdown();
}

/// The same step, its race held open: the worker reads the press BEFORE the
/// mixer's next buffer (nothing is rendered until the stream is asked). The
/// press's fade-out is then still in the ring, the mixer still names the title
/// left behind, and the load drops it a second time. That used to hurry the
/// fade to the 60 ms cut: 440 Hz in 2 windows, about one « Précédent » in 5.
#[test]
fn a_load_read_before_the_next_buffer_does_not_cut_the_fade() {
    let dir = TempDir::new("fade-prev-early");
    let bench = Bench::start();
    bench.track("before", &Fixture::Tone610.write(dir.path()));
    bench.track("playing", &Fixture::Tone440.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 1.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("before", 3), track_ref_of("playing", 3)],
            start: 1,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.3);
    player.command(Command::Prev, 2);
    let deadline = Instant::now() + Duration::from_secs(10);
    while !bench
        .recorded()
        .iter()
        .any(|request| request.path == "/api/stream/before")
    {
        assert!(Instant::now() < deadline, "the load never asked its stream");
        std::thread::sleep(Duration::from_millis(1));
    }
    let after = pump(&mut sink, 1.4);
    let (old, new, both) = windows(&after, 440.0, 610.0);
    println!("early load: 440 Hz in {old}, 610 Hz in {new}, both in {both} windows of 40 ms");
    assert!(old >= 15, "the old title was cut: 440 Hz in {old} windows");
    assert!(
        both >= 5,
        "the new title never rose under the old one ({both})"
    );
    assert!(new >= 20, "the row stepped to did not play ({new})");
    player.shutdown();
}

/// « Suivant » twice, the second one while the title in between still opens:
/// the title heard goes on fading over the second chosen, and the last one
/// asked rises under it. The second press used to hurry it to the 60 ms cut.
#[test]
fn a_second_next_does_not_cut_the_fade_of_the_first() {
    let dir = TempDir::new("fade-next-next");
    let bench = Bench::start();
    let tone = Fixture::Tone610.write(dir.path());
    bench.track("playing", &Fixture::Tone440.write(dir.path()));
    bench.track("between", &tone);
    bench.track("last", &tone);
    let between = bench.hold("between");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 1.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![
                track_ref_of("playing", 3),
                track_ref_of("between", 3),
                track_ref_of("last", 3),
            ],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.3);
    player.command(Command::Next, 2);
    let mut after = pump(&mut sink, 0.1);
    player.command(Command::Next, 3);
    after.extend(pump(&mut sink, 1.5));
    between.open();
    let (old, new, both) = windows(&after, 440.0, 610.0);
    println!("next, next: 440 Hz in {old}, 610 Hz in {new}, both in {both} windows of 40 ms");
    assert!(old >= 15, "the old title was cut: 440 Hz in {old} windows");
    assert!(both >= 5, "the last title never rose under it ({both})");
    assert_eq!(player.engine.current_id().as_deref(), Some("last"));
    player.shutdown();
}

/// **A seek keeps the next title preloaded, so the end still blends.** Old
/// code: the seek's voice wiped the queued one (`install_current` →
/// `InstallNext(None)`), `nz-player` never asked for it again, and the end
/// opened the next title cold: 2 opens of `/api/stream/high`, 0 windows of
/// overlap. New: 1 open, both tones in 23 windows (the 1 s fade).
#[test]
fn a_seek_keeps_the_next_row_preloaded_and_the_end_blends() {
    let dir = TempDir::new("fade-seek");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 0.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    wait_preloaded(&player, &mut sink, "high", 5.0);
    player.command(Command::Seek { s: 0.5 }, 2);
    let _ = pump_until_audio(&mut sink, &player, 5.0, 0.5);
    let played = pump(&mut sink, 3.0);
    let (_, _, both) = windows(&played, 440.0, 610.0);
    let opens = bench
        .recorded()
        .iter()
        .filter(|request| request.target() == "/api/stream/high")
        .count();
    println!("after a seek: {opens} open(s) of the next title, both tones in {both} windows");
    assert_eq!(
        opens, 1,
        "the next title was opened again after a seek: the preload was lost"
    );
    assert!(
        both >= 20,
        "the end did not blend after a seek: {both} windows of 40 ms"
    );
    player.shutdown();
}

/// **A preload that lands BEFORE the load it followed is kept.** The next
/// title is on the device (the play cache) and the current one still opening:
/// the preload built from disk installed first, then the load's
/// `install_current` wiped it. Old code: no preloaded voice for the rest of
/// the title; new: the voice stays.
#[test]
fn a_preload_that_lands_before_the_load_is_kept() {
    let dir = TempDir::new("fade-early-preload");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let (core, player) = core_and_player(&dir, bench.base());
    let mut audio = player.audio();
    audio.quality = crate::player::Quality::Flac;
    player.set_audio(audio);
    // « high » is already whole on the device.
    let copy = dir.path().join("copy");
    std::fs::create_dir_all(&copy).unwrap();
    let file = Fixture::Tone610.write(&copy);
    let bytes = std::fs::metadata(&file).unwrap().len();
    assert!(crate::player::publish_spool(
        core.cache(),
        "high",
        nz_api::Quality::Flac,
        &file,
        bytes
    ));
    let gate = bench.hold("low");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    wait_preloaded(&player, &mut sink, "high", 5.0);
    gate.open();
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.05);
    let kept = preloaded_after(&player, &mut sink, "high", 1.0);
    println!("preload landed before its load: kept = {kept}");
    assert!(kept, "the load that opened after the preload wiped it");
    player.shutdown();
}

/// **A restart of the row (the same row tapped again, « Précédent » after
/// 3 s) builds the next title's voice again.** The restart is a real load and
/// drops what was queued; `nz-player` announces a preload only when the next
/// row CHANGES, so nothing rebuilt it. Old code: none for good; new: rebuilt.
#[test]
fn a_restart_preloads_the_next_row_again() {
    let dir = TempDir::new("fade-restart");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    wait_preloaded(&player, &mut sink, "high", 5.0);
    let _ = pump(&mut sink, 0.3);
    player.command(
        Command::Jump {
            index: 0,
            key: "low".to_owned(),
        },
        2,
    );
    // The restart's own voice first, then the next title's again.
    let deadline = Instant::now() + Duration::from_secs(5);
    while player.position().position_s > 0.25 && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    let rebuilt = preloaded_after(&player, &mut sink, "high", 1.5);
    println!("after a restart: next title preloaded again = {rebuilt}");
    assert!(
        rebuilt,
        "the next title's voice was dropped by the restart for good"
    );
    player.shutdown();
}

/// **« Vider la file » drops the preloaded voice.** `PreloadNext(None)` did
/// nothing, so the mixer kept the removed row queued and handed over to it at
/// the end (with the crossfade, faded it in). Old code: still queued.
#[test]
fn clearing_the_upcoming_rows_drops_the_preloaded_voice() {
    let dir = TempDir::new("fade-clear");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    wait_preloaded(&player, &mut sink, "high", 5.0);
    player.command(Command::ClearUpcoming, 2);
    let still = preloaded_after(&player, &mut sink, "high", 0.0);
    let _ = pump(&mut sink, 0.3);
    let after = player.engine.preloaded_id();
    println!("after « Vider la file »: preloaded {after:?} (immediately: {still})");
    assert_eq!(after, None, "the removed row is still queued in the mixer");
    // And the end of the title is the end of the queue, not the removed row.
    let played = pump(&mut sink, 3.0);
    // A window that holds the abrupt end of « low » leaks a little energy at
    // every frequency (measured: 0.027 at 610 Hz beside 0.25 at 440): only a
    // window of 610 Hz WITHOUT 440 is the removed row heard.
    let (_, high, both) = windows(&played, 440.0, 610.0);
    let high = high - both;
    assert_eq!(high, 0, "the removed row played at the end: {high} windows");
    player.shutdown();
}

/// **« Suivant » onto the preloaded row asks the network nothing.** With the
/// trim on and the next row's bounds not measured yet (`ready: false`), `load`
/// primed the row on the `User` lane — one round trip on the phone's link —
/// before promoting a voice that was already decoded. The bench answers the
/// bounds after 800 ms (a phone's bad link): the switch must not wait for
/// them. The bounds the web asks again once the row is under way (its extra
/// rung, `ready: false` being a miss) are asked beside the row, never in front
/// of it. Old code: the switch waited the round trip; new: 2 buffers (20 ms).
#[test]
fn a_manual_next_onto_the_preloaded_row_asks_the_network_nothing() {
    let dir = TempDir::new("fade-next-prime");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mut audio = player.audio();
    audio.trim_silence = true;
    player.set_audio(audio);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 3), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    wait_preloaded(&player, &mut sink, "high", 5.0);
    bench.delay_edges(800);
    let before = bench.requests();
    player.command(Command::Next, 2);
    let mut buffers = 0;
    while player.engine.current_id().as_deref() != Some("high") && buffers < 300 {
        let _ = pump(&mut sink, 0.01);
        buffers += 1;
    }
    let _ = pump(&mut sink, 0.3);
    let asked: Vec<String> = bench
        .since(before)
        .iter()
        .map(Recorded::line)
        .filter(|line| line.contains("/api/stream/high"))
        .collect();
    println!(
        "next onto the preloaded row: switched after {buffers} buffers of 10 ms, streams {asked:?}"
    );
    assert!(
        buffers < 20,
        "« Suivant » waited for the network before promoting the decoded voice: {buffers} buffers"
    );
    assert!(
        asked.is_empty(),
        "the decoded voice was opened again: {asked:?}"
    );
    player.shutdown();
}

/// **A row with no catalogue duration is not faded out at once.** The row's
/// `0` became `Some(0.0)` as its length, so the end-of-track fade was due the
/// moment the next title's voice landed. Old code: 610 Hz in 31 of 37 windows
/// over the first 1.5 s; new: 0.
#[test]
fn a_row_with_no_duration_is_not_faded_out_at_once() {
    let dir = TempDir::new("fade-no-duration");
    let bench = Bench::start();
    bench.track("low", &Fixture::Tone440.write(dir.path()));
    bench.track("high", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    crossfade(&player, 1.0, 0.0);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("low", 0), track_ref_of("high", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.02);
    let played = pump(&mut sink, 1.5);
    let (low, high, _) = windows(&played, 440.0, 610.0);
    println!("a row with no duration: 440 Hz in {low}, 610 Hz in {high} windows over 1.5 s");
    assert_eq!(high, 0, "the next title came in {high} windows early");
    player.shutdown();
}

/// **« Adoucir les changements manuels » softens a pause and a play** (the
/// owner, 2026-12-13: « sur pause, le gain de transition descend rapidement à
/// 0, puis met en pause ; sur play il remonte rapidement »), end to end through
/// the player: `command(Pause)` reports PAUSED at once (the snapshot the
/// MediaSession and the notification read), while the speaker rides down over
/// HALF the skip fade (1 s → 0.5 s), then is exactly silent. The person's
/// volume is untouched. `pause_now` (a headset unplugged) is silent from the
/// next buffer.
///
/// Old code: the first buffer after the pause was exact silence (a click: the
/// noise stopped mid-waveform). New: sound for **~500 ms** after
/// the tap, then silence; `pause_now` **0** ms.
#[test]
fn a_softened_pause_fades_the_sound_and_reports_paused_at_once() {
    let dir = TempDir::new("soft-pause");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    bench.track("a", &a);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mut audio = player.audio();
    audio.crossfade_s = 3.0;
    audio.skip_fade_s = 1.0;
    player.set_audio(audio);
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.3);
    let volume = player.snapshot().volume;
    player.command(Command::Pause, 2);
    assert_eq!(
        player.snapshot().state,
        crate::player::PlayState::Paused,
        "the session must say paused at once, whatever the speaker still fades"
    );
    let frames = pump(&mut sink, 1.0);
    let last_sound = frames
        .as_chunks::<2>()
        .0
        .iter()
        .rposition(|frame| frame[0] != 0.0)
        .map_or(0, |at| at + 1);
    let worst = frames
        .as_chunks::<2>()
        .0
        .iter()
        .take(480)
        .map(|frame| frame[0].abs())
        .fold(0.0f32, f32::max);
    println!(
        "MEASURE soft pause through the player: sound for {:.0} ms after the tap, first 10 ms peak {worst:.3}",
        last_sound as f64 / 48.0
    );
    assert!(
        worst > 0.05,
        "the pause cut the sound at once (peak {worst})"
    );
    assert!(
        (400.0..=620.0).contains(&(last_sound as f64 / 48.0)),
        "the fade lasted {:.0} ms, not half the 1 s skip fade",
        last_sound as f64 / 48.0
    );
    assert_eq!(
        player.snapshot().volume,
        volume,
        "the fade is not the volume"
    );
    // Play, then a headset unplugged: silent from the next buffer.
    player.command(Command::Play, 3);
    let _ = pump(&mut sink, 1.0);
    player.pause_now(4);
    let frames = pump(&mut sink, 0.1);
    assert!(
        frames.iter().all(|sample| *sample == 0.0),
        "pause_now must not fade"
    );
    assert_eq!(player.snapshot().state, crate::player::PlayState::Paused);
    player.shutdown();
}
