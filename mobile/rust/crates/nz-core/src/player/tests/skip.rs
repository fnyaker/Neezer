//! **« Suivant » once the next title is preloaded** (reported 2026-12-04, from a
//! phone on a mobile link: « le son une fois préchargé, je trouve que c'est
//! beaucoup trop lent à charger quand j'appuie sur next »).
//!
//! `next_is_audible_at_once_on_a_slow_link` (preload.rs) measured 21 ms, on a
//! bench whose `/api/listen` answered at once and whose ladder never moved. The
//! phone pays what that bench could not see; each test here holds one cause,
//! and each one FAILS on the code before this lot (numbers next to the
//! assertions):
//!
//! 1. the listen report of the row left behind was POSTed, and AWAITED, before
//!    the skip's load — one mobile round trip (up to 16 s of timeouts) in front
//!    of a voice that was already decoded;
//! 2. the Auto ladder measured wall time from open to end of body, so a spool
//!    that sleeps while it is ahead of the decoder read as a slow link, and the
//!    preloaded voice (built at the old rung) was then refused at the new one;
//! 3. a tap while the preload was still OPENING threw it away and opened the
//!    same row again on the User lane;
//! 4. nothing was kept in memory: the next row is now held ENCODED in one RAM
//!    slot, and plays from it with the disk copy gone and the network cut.

use std::time::{Duration, Instant};

use super::*;
use crate::player::{Command, PlayState};

/// Pumps 10 ms buffers until « id » is the engine's current voice and its own
/// clock moved, and answers how many buffers that took — the tap-to-sound on
/// the ENGINE's clock (each buffer is 10 ms of output), not on a wall clock a
/// loaded runner stretches.
fn buffers_until_audible(
    sink: &mut nz_audio::ExternalSink,
    player: &Player,
    id: &str,
    seconds: f64,
) -> usize {
    let limit = (seconds / 0.010).round() as usize;
    for buffers in 1..=limit {
        let _ = pump_buffers(sink, 1);
        if player.engine.current_id().as_deref() == Some(id)
            && (0.02..2.0).contains(&player.position().position_s)
        {
            return buffers;
        }
    }
    panic!(
        "« {id} » never sounded in {seconds} s; snapshot {:?}, position {:?}",
        player.snapshot(),
        player.position()
    );
}

/// Pumps until the engine's preloaded voice is « id ».
fn pump_until_preloaded(sink: &mut nz_audio::ExternalSink, player: &Player, id: &str) {
    let deadline = Instant::now() + Duration::from_secs(10);
    while player.engine.preloaded_id().as_deref() != Some(id) && Instant::now() < deadline {
        let _ = pump(sink, 0.01);
    }
    assert_eq!(
        player.engine.preloaded_id().as_deref(),
        Some(id),
        "the next row never became the preloaded voice"
    );
}

fn stream_requests(bench: &Bench, id: &str) -> usize {
    let prefix = format!("/api/stream/{id}");
    bench
        .recorded()
        .iter()
        .filter(|request| {
            request.target() == prefix || request.target().starts_with(&format!("{prefix}?"))
        })
        .count()
}

/// **1. The listen report is off the skip's path.** `/api/listen` answers in
/// 2 s (a slow mobile round trip); « Suivant » onto the preloaded « b » must
/// still be heard at once, and the listen of « a » must still reach the server.
///
/// Old code: **2 000 ms** (200 buffers) — the worker sat in the POST before the
/// load. New: **30 ms** (3 buffers).
#[test]
fn next_does_not_wait_for_the_listen_report() {
    let dir = TempDir::new("next-listen-slow");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::Tone440.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    bench.delay_listen(2_000);
    let (core, player) = core_and_player(&dir, bench.base());
    // The skip onto a preloaded voice is the subject: it is opened at the
    // row's start (the shipped player waits for its copy or its time).
    player.preload_eagerly();
    // The engine's preload alone: the warmer is lot NC1's, measured elsewhere.
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    pump_until_preloaded(&mut sink, &player, "b");
    // A second of « a » heard: its listen is owed.
    let _ = pump(&mut sink, 1.0);
    player.command(Command::Next, 2);
    let buffers = buffers_until_audible(&mut sink, &player, "b", 15.0);
    println!(
        "MEASURE next with a 2 s /api/listen: « b » audible after {buffers} buffers ({} ms of output)",
        buffers * 10
    );
    assert!(
        buffers <= 10,
        "« b » took {} ms of output after the tap: the skip waited on the listen report",
        buffers * 10
    );
    // …and the listen still reaches the server, with the row it was about.
    let deadline = Instant::now() + Duration::from_secs(10);
    while bench.listens().is_empty() && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.05);
    }
    let listens = bench.listens();
    println!("MEASURE listens after the skip: {listens:?}");
    assert_eq!(listens.len(), 1, "{listens:?}");
    assert!(listens[0].contains(r#""id":"a""#), "{}", listens[0]);
    assert!(listens[0].contains(r#""next_id":"b""#), "{}", listens[0]);
    player.shutdown();
}

/// **2a. A spool that waits for the decoder is not a slow link.** A 729 093 B
/// body served at full speed, behind a 96 KiB read-ahead: the spooler reads a
/// little, sleeps until the decoder catches up, reads again. Measured from open
/// to the drop of the body, that read as **74 410 B/s** and dropped Auto to 64 —
/// the drift that made the preloaded voice (built at 320) unusable.
///
/// Old code: **rung Opus64** (74 kB/s). New: the time spent actually waiting
/// for bytes, **15–43 MB/s**, Opus320.
#[test]
fn a_spool_that_waits_for_the_decoder_does_not_drop_the_auto_rung() {
    let dir = TempDir::new("ladder-idle-spool");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    bench.track("a", &a);
    let (core, player) = core_and_player(&dir, bench.base());
    // The ladder is Auto's (the default is the web's FLAC).
    player.set_audio(crate::player::AudioSettings {
        quality: crate::player::Quality::Auto,
        ..player.audio()
    });
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    player.engine.set_read_ahead_bytes(96 * 1024);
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
    let _ = pump(&mut sink, 3.0);
    // The voice goes: its body is dropped mid-way, which is a measurement (a
    // person who skips is exactly who the ladder is for).
    player.engine.stop_current();
    let deadline = Instant::now() + Duration::from_secs(5);
    // Pumped: the mixer applies the stop on its next buffer, which is what
    // ends the decoder, its source and the body.
    while player.rate.load(Ordering::SeqCst) == 0 && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    let bits = player.rate.load(Ordering::SeqCst);
    assert_ne!(bits, 0, "the dropped body was never measured");
    let rate = f64::from_bits(bits);
    let rung = crate::player::rung_of(Some(rate));
    println!("MEASURE a throttled spool on a fast link: {rate:.0} B/s, rung {rung:?}");
    assert_eq!(
        rung,
        crate::player::Quality::Opus320,
        "a spool that slept while ahead of the decoder read as a {rate:.0} B/s link"
    );
    player.shutdown();
}

/// **2b. A skip plays the preloaded voice even after the ladder moved.** « b »
/// is preloaded at 320 (nothing measured yet); « a »'s body then ends on a
/// 150 kB/s link and Auto steps down to 64. « Suivant » must promote the voice
/// that is already decoded — the action just taken plays NOW (rule 1) — not
/// open « b » again, cold, at 64.
///
/// Old code: **1** new `/api/stream/b?q=OPUS_64` after the tap (a cold open on
/// the User lane; 30 ms only because the bench is on loopback). New: 0, « b »
/// in 20–30 ms.
#[test]
fn a_skip_plays_the_preloaded_voice_after_the_ladder_stepped_down() {
    let dir = TempDir::new("next-after-ladder");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    // 13 783 B: under the 64 KiB a measurement needs, so the preload's own
    // (fast) body teaches the ladder nothing and « a »'s slow one decides.
    let b = Fixture::Silence8.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    bench.slow("a", 150_000);
    let (core, player) = core_and_player(&dir, bench.base());
    // The skip onto a preloaded voice is the subject: it is opened at the
    // row's start (the shipped player waits for its copy or its time).
    player.preload_eagerly();
    // The ladder is Auto's (the default is the web's FLAC).
    player.set_audio(crate::player::AudioSettings {
        quality: crate::player::Quality::Auto,
        ..player.audio()
    });
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 8)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    pump_until_preloaded(&mut sink, &player, "b");
    // « a »'s whole body (729 kB at 150 kB/s) ends, and the ladder says 64.
    let stepped = pump_until(&mut sink, &player, 20.0, |snapshot| {
        snapshot
            .current
            .as_ref()
            .is_some_and(|now| now.quality == "64")
    });
    assert_eq!(stepped.index, Some(0));
    let before = stream_requests(&bench, "b");
    player.command(Command::Next, 2);
    let buffers = buffers_until_audible(&mut sink, &player, "b", 15.0);
    let reopened = stream_requests(&bench, "b") - before;
    println!(
        "MEASURE next after Auto stepped to 64: « b » audible after {} ms, {reopened} new /api/stream/b",
        buffers * 10
    );
    assert_eq!(
        reopened, 0,
        "the preloaded « b » was thrown away and opened again at the new rung"
    );
    assert!(buffers <= 10, "« b » took {} ms of output", buffers * 10);
    player.shutdown();
}

/// **3. A tap while the preload still opens adopts it.** « b »'s answer is held
/// at the server (a slow open); « Suivant » lands while the preload waits for
/// it. The open already in flight IS the tapped row's: it must become the
/// current voice when it arrives, not be dropped for a second request.
///
/// Old code: **2** `/api/stream/b`. New: 1.
#[test]
fn a_tap_while_the_next_row_still_opens_opens_it_once() {
    let dir = TempDir::new("next-while-preloading");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::Tone440.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    let gate = bench.hold("b");
    let (core, player) = core_and_player(&dir, bench.base());
    // The skip onto a preloaded voice is the subject: it is opened at the
    // row's start (the shipped player waits for its copy or its time).
    player.preload_eagerly();
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    // The preload's request is AT the server, held: the open is in flight.
    let deadline = Instant::now() + Duration::from_secs(10);
    while (stream_requests(&bench, "b") == 0
        || player.engine.preloading_id().as_deref() != Some("b"))
        && Instant::now() < deadline
    {
        let _ = pump(&mut sink, 0.01);
    }
    assert_eq!(stream_requests(&bench, "b"), 1, "the preload never asked");
    let _ = pump(&mut sink, 0.3);
    player.command(Command::Next, 2);
    let _ = pump(&mut sink, 0.2);
    gate.open();
    let _ = pump_until(&mut sink, &player, 15.0, |snapshot| {
        snapshot.index == Some(1)
            && snapshot.state == PlayState::Playing
            && player.engine.current_id().as_deref() == Some("b")
            && player.position().position_s > 0.02
    });
    let opened = stream_requests(&bench, "b");
    println!("MEASURE a tap during the preload's open: /api/stream/b opened {opened} time(s)");
    assert_eq!(
        opened, 1,
        "the preload in flight was dropped and « b » was opened a second time"
    );
    player.shutdown();
}

/// **4. The next title is kept in RAM** (the person's own ask: « précharger le
/// son en RAM… au minimum le son suivant »). Once « a » plays, the next row's
/// ENCODED bytes (192 819 B of FLAC here; a 4 min Opus 320 is ~9.6 MB, under the
/// 16 MiB slot) are held in memory; a tap on « b » plays from them with the
/// disk copy gone (an eviction, « Vider le cache ») and the network cut.
///
/// Old code: **no sound** (« serveur injoignable ») — nothing held, nothing on
/// disk, no link. New: « b » in 30 ms, 0 requests.
#[test]
fn the_next_row_kept_in_ram_plays_with_the_disk_copy_gone_and_the_network_cut() {
    let dir = TempDir::new("next-in-ram");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::Tone440.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let track = nz_model::TrackId::new("b");
    let qualities = [
        nz_api::Quality::Flac,
        nz_api::Quality::Opus320,
        nz_api::Quality::Opus128,
        nz_api::Quality::Opus64,
    ];
    // The warmer reads « b » into RAM 3 s after « a » is playable
    // (`warm::START_DELAY`): the slot's own count is the event.
    let deadline = Instant::now() + Duration::from_secs(20);
    while player.ram_bytes() == 0 && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    let held = player.ram_bytes();
    let file = std::fs::metadata(&b).expect("the fixture").len();
    println!("MEASURE the next row in RAM: {held} B (the file is {file} B)");
    assert_eq!(held, file, "the RAM slot holds the next row's whole file");
    assert!(
        player.memory_bytes() >= held,
        "the player's counted bytes include the slot"
    );
    // Its file in, « b » gets its voice, and that voice asks its bounds one last
    // time (the server had not archived it at the start): the link is cut on a
    // player with nothing left to ask, not on the way to that request.
    while player.engine.preloaded_id().as_deref() != Some("b") && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    assert_eq!(player.engine.preloaded_id().as_deref(), Some("b"));
    // The disk copy goes (the play cache's cap, « Vider le cache »), and so does
    // the link.
    for quality in qualities {
        let _ = core.cache().play_cache().forget(&track, quality);
    }
    offline(&core);
    let before = bench.requests();
    player.command(
        Command::Jump {
            index: 1,
            key: "b".to_owned(),
        },
        2,
    );
    let buffers = buffers_until_audible(&mut sink, &player, "b", 10.0);
    let asked = bench.since(before);
    println!(
        "MEASURE « b » from RAM, network cut: audible after {} ms, {} request(s)",
        buffers * 10,
        asked.len()
    );
    assert!(asked.is_empty(), "{asked:?}");
    player.shutdown();
}

/// **`onTrimMemory` lets the slot go**, and the count says so; the next row is
/// still on disk, so the skip still plays.
#[test]
fn trimming_memory_drops_the_ram_slot_and_the_skip_still_plays() {
    let dir = TempDir::new("next-in-ram-trim");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::Tone440.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let deadline = Instant::now() + Duration::from_secs(20);
    while player.ram_bytes() == 0 && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    let held = player.ram_bytes();
    assert!(held > 0, "the slot was never filled");
    let before = player.memory_bytes();
    player.trim_memory();
    // The preloaded « b » was built FROM the slot: the worker rebuilds it from
    // the disk copy, and the bytes are free once that old voice is gone.
    let deadline = Instant::now() + Duration::from_secs(10);
    while player.ram_bytes() > 0 && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    let after = player.memory_bytes();
    println!("MEASURE trim_memory: {before} B -> {after} B (slot {held} B)");
    assert_eq!(
        player.ram_bytes(),
        0,
        "a voice still holds the slot's bytes"
    );
    assert_eq!(before - after, held);
    let deadline = Instant::now() + Duration::from_secs(5);
    while core.memory().queue_bytes != after && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    assert_eq!(core.memory().queue_bytes, after, "the core's total follows");
    player.command(Command::Next, 2);
    let buffers = buffers_until_audible(&mut sink, &player, "b", 10.0);
    println!("MEASURE next after a trim: {} ms", buffers * 10);
    player.shutdown();
}

/// **5. A burst of « Suivant » goes straight to the LAST row asked** (reported
/// 2026-12-13: « quand je change de son plusieurs fois […] ça charge plein de
/// sons entre deux avant d'arriver au bon »).
///
/// Eight taps 120 ms apart over nine rows, with the trim and the normalisation
/// on and a 400 ms round trip for each row's silence bounds (a mobile link).
/// The cause was the worker: every tap's `Load` was carried out in turn, each
/// one priming its row on the network (400 ms, blocking) and then OPENING it, so
/// the rows in between were fetched, decoded and heard one after the other
/// before the one the person wanted.
///
/// Old code: **6** intermediate `/api/stream` requests, **3 to 6** of the rows
/// in between heard (two runs: c d h; c d e f g h), « i » audible
/// **2 820–2 843 ms** after the last tap.
/// Then (priming in front): **0** requests, « i » after **1 068 ms**. Since
/// the start asks the bounds and the gains BESIDE the row (the web's order),
/// nothing blocked the worker any more and every tap opened its row: 6
/// requests, all of « c »…« h » heard. Now the burst guard
/// ([`super::super::BURST_SETTLE_S`], 300 ms): **0** requests, **0** rows
/// heard in between, « i » after the measured figure printed below.
#[test]
fn a_burst_of_next_plays_only_the_last_row_asked() {
    let dir = TempDir::new("next-burst");
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    let ids = ["a", "b", "c", "d", "e", "f", "g", "h", "i", "j"];
    for id in ids {
        bench.track(id, &noise);
        bench.edges(id, 0.0, 45.0, 45.0);
        bench.gains(id, Some(-10.0));
    }
    let (core, player) = core_and_player(&dir, bench.base());
    // The skip onto a preloaded voice is the subject: it is opened at the
    // row's start (the shipped player waits for its copy or its time).
    player.preload_eagerly();
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let mut audio = player.audio();
    audio.trim_silence = true;
    audio.normalization = crate::player::Normalization::Medium;
    player.set_audio(audio);
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| track_ref_of(id, 45)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    pump_until_preloaded(&mut sink, &player, "b");
    // From here on, every priming waits a mobile round trip.
    bench.delay_edges(400);
    let from = bench.requests();
    let mut heard: Vec<String> = Vec::new();
    let note = |player: &Player, heard: &mut Vec<String>| {
        if let Some(id) = player.engine.current_id()
            && heard.last() != Some(&id)
        {
            heard.push(id);
        }
    };
    let mut last_tap = Instant::now();
    for tap in 0..8u64 {
        last_tap = Instant::now();
        player.command(Command::Next, 10 + tap);
        for _ in 0..12 {
            let _ = pump_buffers(&mut sink, 1);
            note(&player, &mut heard);
        }
    }
    let deadline = last_tap + Duration::from_secs(20);
    loop {
        let _ = pump_buffers(&mut sink, 1);
        note(&player, &mut heard);
        if player.engine.current_id().as_deref() == Some("i") && player.position().position_s > 0.02
        {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "« i » never sounded; heard {heard:?}, snapshot {:?}",
            player.snapshot()
        );
    }
    let to_last = last_tap.elapsed().as_millis();
    let between = ["c", "d", "e", "f", "g", "h"];
    let fetched = bench
        .since(from)
        .iter()
        .filter(|request| {
            between
                .iter()
                .any(|id| request.target() == format!("/api/stream/{id}"))
        })
        .count();
    let heard_between: Vec<&String> = heard
        .iter()
        .filter(|id| between.contains(&id.as_str()))
        .collect();
    println!(
        "MEASURE 8 taps 120 ms apart, 400 ms priming: « i » audible {to_last} ms after the last tap; \
         {fetched} /api/stream requests for the rows in between; heard {heard:?}"
    );
    assert_eq!(
        player.snapshot().current.map(|now| now.id),
        Some("i".to_owned()),
        "the queue must land on the row asked last"
    );
    assert_eq!(
        fetched,
        0,
        "the rows in between were opened: {:?}",
        bench.since(from)
    );
    assert!(
        heard_between.is_empty(),
        "the rows in between were heard: {heard:?}"
    );
    assert!(
        to_last < 1_500,
        "« i » took {to_last} ms after the last tap: the worker walked the queue"
    );
    player.shutdown();
}
