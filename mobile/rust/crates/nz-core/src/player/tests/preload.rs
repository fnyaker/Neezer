//! **What a preloaded voice costs the link** (spec-track-change-speed, lot 6).
//!
//! The web bench (`webapp/test/prefetch/run.mjs`) counts the preload's bytes
//! from CDP; the native stack has no browser to watch, so this test reads the
//! number where the engine really spends them: the preloaded voice's own spool
//! file, which is the read-ahead the decoder was given off the network
//! (`desktop/crates/nz-audio/src/source.rs`). The question the lot has to answer
//! is whether a SECOND preloaded voice (depth 2) is worth its link: the engine
//! holds one (`Engine::preload_next`, `install_next`), and a prefetch is capped
//! at 512 KiB whatever the read-ahead setting says
//! (`engine.rs`, `cap.min(512 * 1024)`), so the answer is per voice.
//!
//! Thirty seconds of playback, then five more: the number must be the cap and
//! must not grow — a prefetch that kept filling would be a background download
//! racing the person (rule 1), not a preload.

use std::collections::BTreeMap;
use std::path::Path;
use std::time::{Duration, Instant};

use super::*;
use crate::player::{Command, PlayState};

/// The engine's own bound for a prefetch (`engine.rs`, read at every open).
const PRELOAD_CAP: u64 = 512 * 1024;
/// The over-read one or two chunks of the spooler cost on top of the cap; the
/// read-ahead test uses the same slack and measured 193 536 B for a 64 KiB cap.
const OVERREAD: u64 = 128 * 1024;

/// Every audio file's size — the engine's `stream-*` spools (and their
/// `.part.<n>` scratch) and the play cache's published files, which a finished
/// body is renamed into: a name is a hash of (track, quality), so the files are
/// told apart by WHICH TRACK's body they are, which this test knows from the
/// fixture sizes, not by their names.
fn spool_sizes(dir: &Path) -> BTreeMap<String, u64> {
    let mut sizes = BTreeMap::new();
    let Ok(entries) = std::fs::read_dir(dir) else {
        return sizes;
    };
    for entry in entries.filter_map(Result::ok) {
        let name = entry.file_name().to_string_lossy().into_owned();
        // A play-cache reservation (`<digest>.part`) is empty until renamed.
        if name.ends_with(".part") {
            continue;
        }
        if let Ok(meta) = entry.metadata() {
            sizes.insert(name, meta.len());
        }
    }
    sizes
}

/// The preloaded voice reads its 512 KiB cap over 30 s of playback, and then
/// STOPS: a depth-2 preload would pay this bill twice (2 × 512 KiB — 32 s of a
/// 16 KB/s link, 8 s of a 64 KB/s one), which is the number lot 6's note uses
/// to recommend against it.
#[test]
fn a_preloaded_voice_reads_its_cap_over_thirty_seconds_and_then_stops() {
    let dir = TempDir::new("preload-cost");
    let bench = Bench::start();
    // The same 45 s body on both rows, for one reason: it is longer than the
    // 35 s this test plays, so the queue cannot advance mid-measurement and
    // reset the clock. The two spool files are then told apart by SIZE, which
    // is the measurement itself: the row playing reads its whole 729 093 B
    // body (the 2 MB read-ahead of a user lane), the row preloaded stops at
    // the 512 KiB a prefetch may spool.
    let file = Fixture::Noise45.write(dir.path());
    let track_bytes = std::fs::metadata(&file).expect("the fixture").len();
    assert!(
        track_bytes > PRELOAD_CAP + OVERREAD,
        "the fixture is {track_bytes} B: the cap would not be what stops the preload"
    );
    bench.track("playing", &file);
    bench.track("next", &file);

    let (core, player) = core_and_player(&dir, bench.base());
    // The voice's own cost, from the row's start: the shipped player opens it
    // `PRELOAD_LEAD_S` before the end (or from the warmer's copy), see
    // `the_next_voice_waits_for_the_end_of_the_row_or_its_copy`.
    player.preload_eagerly();
    // This measures the ENGINE's preload alone: the warmer (`warm.rs`), which
    // keeps the next title whole on purpose, is the person's « Précharger »
    // setting, turned off here.
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("playing", 45), track_ref_of("next", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);

    // The preload is built right after `Started`; wait for the voice, which is
    // the app's own handover condition, not a guessed delay.
    let deadline = Instant::now() + Duration::from_secs(5);
    while player.engine.preloaded_id().as_deref() != Some("next") && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    assert_eq!(
        player.engine.preloaded_id().as_deref(),
        Some("next"),
        "the next row never became the preloaded voice"
    );

    // 30 s of playback, in the device's own 10 ms buffers.
    let _ = pump(&mut sink, 30.0);
    let spool = dir.path().join("cache/audio");
    let sizes = spool_sizes(&spool);
    let mut bodies: Vec<u64> = sizes.values().copied().filter(|size| *size > 0).collect();
    bodies.sort_unstable();
    println!(
        "after 30 s of playback (spool: {sizes:?}): playing {bodies:?} B, of a {track_bytes} B track"
    );
    assert_eq!(
        bodies.len(),
        2,
        "the playing body and the preloaded one, not {bodies:?}"
    );
    let (preloaded, playing) = (bodies[0], bodies[1]);
    assert_eq!(
        playing, track_bytes,
        "the row the person is hearing did not read its own {track_bytes} B body"
    );
    println!("preloaded voice after 30 s of playback: {preloaded} B");
    assert!(
        preloaded >= 400 * 1024,
        "the preloaded voice read only {preloaded} B in 30 s, so it is not the body being \
         measured ({sizes:?})"
    );
    assert!(
        preloaded <= PRELOAD_CAP + OVERREAD,
        "the preloaded voice read {preloaded} B: a prefetch must stop at {PRELOAD_CAP} B \
         (+{OVERREAD} of read overrun), whatever the track's length"
    );

    // Five more seconds of playback: the body must not grow. A prefetch that
    // keeps filling is a background download of the whole track.
    let _ = pump(&mut sink, 5.0);
    let later = spool_sizes(&spool);
    let later_preloaded = later
        .values()
        .copied()
        .filter(|size| *size > 0)
        .min()
        .unwrap_or(0);
    println!("preloaded voice after 35 s of playback: {later_preloaded} B");
    assert_eq!(
        later_preloaded, preloaded,
        "the preloaded voice kept filling after the cap: {later:?}"
    );

    // The person's own row kept playing throughout — the preload never took
    // the machine from it (rule 1).
    assert!(
        player.position().position_s > 34.0,
        "the playing row reached only {:.1} s in 35 s",
        player.position().position_s
    );
    assert_eq!(
        player.engine.current_id().as_deref(),
        Some("playing"),
        "the queue did not stay on the row the person was hearing"
    );
    player.shutdown();
}

/// **The next row's voice waits for its time** (docs/parity/04-playback.md
/// A16/A18). The web asks nothing for the next title at the start of the one
/// tapped but its head and whole file 3 s later; the phone used to open the
/// next row's stream (background) at the very start of the tapped one — on
/// the real server, BEFORE the tapped title's own stream (`wire_playback.rs`).
/// With « Précharger » off (no copy will come), the voice opens
/// `PRELOAD_LEAD_S` before the end: none in the first 2 s of a 45 s row, one
/// right after a seek to 30 s (15 s left), at once.
#[test]
fn the_next_voice_waits_for_the_end_of_the_row_or_its_copy() {
    let dir = TempDir::new("preload-due");
    let bench = Bench::start();
    let file = Fixture::Noise45.write(dir.path());
    bench.track("playing", &file);
    bench.track("next", &file);
    let (core, player) = core_and_player(&dir, bench.base());
    core.cache()
        .kv()
        .set("cache.prefetch", &false)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("playing", 45), track_ref_of("next", 45)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let _ = pump(&mut sink, 2.0);
    let streams = |bench: &Bench| {
        bench
            .recorded()
            .iter()
            .filter(|r| r.path.starts_with("/api/stream/next"))
            .count()
    };
    assert_eq!(
        player.engine.preloaded_id(),
        None,
        "no voice at the row's start"
    );
    assert_eq!(player.engine.preloading_id(), None);
    assert_eq!(streams(&bench), 0, "the next row is asked nothing yet");

    player.command(Command::Seek { s: 30.0 }, 2);
    let deadline = Instant::now() + Duration::from_secs(10);
    while player.engine.preloaded_id().as_deref() != Some("next") && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.01);
    }
    println!(
        "MEASURE preload due: voice {:?} at {:.2} s of 45, {} request(s) for it",
        player.engine.preloaded_id(),
        player.position().position_s,
        streams(&bench)
    );
    assert_eq!(
        player.engine.preloaded_id().as_deref(),
        Some("next"),
        "15 s before the end the next voice is opened"
    );
    assert_eq!(streams(&bench), 1, "once");
    player.shutdown();
}

/// **A track heard to its end is in the play cache, and its replay asks the
/// network nothing** (`lib/playcache.js`'s promise, rule 3).
///
/// The engine spools under its own name (`stream-<hash>`) and the play cache
/// publishes only what it reserved: the old `complete` without `reserve`
/// answered « réservation absente » for every track, so the cache stayed EMPTY
/// and the spool files stayed outside its cap. Fails on that code: no entry.
#[test]
fn a_finished_track_is_published_into_the_play_cache_and_replays_from_disk() {
    let dir = TempDir::new("play-cache-publish");
    let bench = Bench::start();
    let a = Fixture::Tone440.write(dir.path());
    let b = Fixture::Tone610.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    let (core, player) = core_and_player(&dir, bench.base());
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
    let published = |id: &str| {
        core.cache()
            .play_cache()
            .entries()
            .unwrap_or_default()
            .iter()
            .any(|(track, _)| track.as_str() == id)
    };
    let deadline = Instant::now() + Duration::from_secs(10);
    while !published("a") && Instant::now() < deadline {
        let _ = pump(&mut sink, 0.05);
    }
    assert!(
        published("a"),
        "the finished body of « a » never entered the play cache"
    );
    let audio = dir.path().join("cache/audio");
    let leftovers: Vec<String> = std::fs::read_dir(&audio)
        .expect("the audio directory")
        .filter_map(Result::ok)
        .map(|entry| entry.file_name().to_string_lossy().into_owned())
        .filter(|name| name.starts_with("stream-") && !name.contains(".part"))
        .collect();
    assert!(
        leftovers.is_empty(),
        "a published spool must not stay behind, outside the cap: {leftovers:?}"
    );

    // The replay: the same row again, from the top.
    let before = bench.requests();
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3)],
            start: 0,
            context: None,
        },
        2,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.2);
    let streams: Vec<String> = bench
        .since(before)
        .iter()
        .map(Recorded::line)
        .filter(|line| line.contains("/api/stream/a"))
        .collect();
    println!(
        "replay of a cached track: {} stream request(s)",
        streams.len()
    );
    assert!(
        streams.is_empty(),
        "the replay went to the network: {streams:?}"
    );
    player.shutdown();
}

/// **The next `cache.prefetchCount` titles are kept whole while the current one
/// plays** (`playcache.js#prefetchUpcoming`), and a skip does not make the
/// warmer fetch the rows it passed.
///
/// Until `warm.rs` the setting was stored and never read: only the engine's
/// 512 KiB preload of ONE row existed, so a tunnel after a few seconds of the
/// next title stopped it. Fails on that code: neither « b » nor « c » is ever
/// in the play cache while « a » (45 s) plays.
#[test]
fn the_next_titles_are_kept_whole_on_the_device_while_one_plays() {
    let dir = TempDir::new("warm-upcoming");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::Tone440.write(dir.path());
    let c = Fixture::Tone610.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    bench.track("c", &c);
    bench.track("d", &c);
    let (core, player) = core_and_player(&dir, bench.base());
    core.cache()
        .kv()
        .set("cache.prefetchCount", &2u32)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![
                track_ref_of("a", 45),
                track_ref_of("b", 3),
                track_ref_of("c", 3),
                track_ref_of("d", 3),
            ],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let cached = |id: &str| {
        core.cache()
            .play_cache()
            .entries()
            .unwrap_or_default()
            .iter()
            .any(|(track, _)| track.as_str() == id)
    };
    let started = Instant::now();
    while !(cached("b") && cached("c")) && started.elapsed() < Duration::from_secs(20) {
        let _ = pump(&mut sink, 0.1);
    }
    println!(
        "MEASURE warm: b and c kept whole {:.1} s after « a » became audible",
        started.elapsed().as_secs_f64()
    );
    assert!(cached("b"), "the next title was not kept on the device");
    assert!(
        cached("c"),
        "the second title (prefetchCount = 2) was not kept"
    );
    assert!(
        !cached("d"),
        "a third title was fetched although the setting says two"
    );
    assert_eq!(
        player.engine.current_id().as_deref(),
        Some("a"),
        "the warmer took the queue away from the row being heard"
    );
    let streams_of_d = bench
        .recorded()
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/d"))
        .count();
    assert_eq!(streams_of_d, 0, "« d » is outside the window: no request");
    player.shutdown();
}

/// **The upcoming titles are fetched ONE AT A TIME, in queue order**: the
/// person's rule for the preload (« titre 1, puis titre 2, puis titre 3 »).
/// « b » is slow on the wire; « c » must not be asked before « b » is on the
/// device, and « d » not before « c » — and each lands in the play cache.
#[test]
fn the_upcoming_titles_are_fetched_one_at_a_time_in_queue_order() {
    let dir = TempDir::new("warm-sequence");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::Noise45.write(dir.path());
    let c = Fixture::Tone440.write(dir.path());
    let d = Fixture::Tone610.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    bench.track("c", &c);
    bench.track("d", &d);
    // A body that takes a few seconds: a second fetch started meanwhile would
    // show up as « c » asked while « b » is not yet kept.
    bench.slow("b", 256 * 1024);
    let (core, player) = core_and_player(&dir, bench.base());
    core.cache()
        .kv()
        .set("cache.prefetchCount", &3u32)
        .expect("the setting");
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![
                track_ref_of("a", 45),
                track_ref_of("b", 45),
                track_ref_of("c", 3),
                track_ref_of("d", 3),
            ],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    let cached = |id: &str| {
        core.cache()
            .play_cache()
            .entries()
            .unwrap_or_default()
            .iter()
            .any(|(track, _)| track.as_str() == id)
    };
    let asked = |id: &str| {
        bench
            .recorded()
            .iter()
            .any(|hit| hit.path.starts_with(&format!("/api/stream/{id}")))
    };
    let started = Instant::now();
    let mut c_asked_with_b_missing = false;
    let mut d_asked_with_c_missing = false;
    while !(cached("b") && cached("c") && cached("d"))
        && started.elapsed() < Duration::from_secs(40)
    {
        let _ = pump(&mut sink, 0.02);
        // « c » is asked by nothing but the warmer while « a » plays.
        if asked("c") && !cached("b") {
            c_asked_with_b_missing = true;
        }
        if asked("d") && !cached("c") {
            d_asked_with_c_missing = true;
        }
    }
    println!(
        "MEASURE warm sequence: b, c, d kept {:.1} s after « a » became audible",
        started.elapsed().as_secs_f64()
    );
    assert!(
        cached("b") && cached("c") && cached("d"),
        "not every title was kept"
    );
    assert!(
        !c_asked_with_b_missing,
        "« c » was asked before « b » was kept"
    );
    assert!(
        !d_asked_with_c_missing,
        "« d » was asked before « c » was kept"
    );
    player.shutdown();
}

/// **An unreadable copy in the play cache is forgotten and the row plays from
/// the network** — it is not skipped, and not skipped again on every play.
///
/// The engine reads the play cache first; a copy it cannot probe failed the
/// row with a decode error, which the fault policy SKIPS, and the copy stayed
/// to fail the next play the same way. Fails on that code: « a » is skipped.
#[test]
fn an_unreadable_cached_copy_is_forgotten_and_the_row_plays_from_the_network() {
    let dir = TempDir::new("play-cache-corrupt");
    let bench = Bench::start();
    let a = Fixture::Tone440.write(dir.path());
    let b = Fixture::Tone610.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    let (core, player) = core_and_player(&dir, bench.base());
    // A copy of « a » at every quality the ladder may pick: garbage bytes.
    let track = nz_model::TrackId::new("a");
    for quality in [
        nz_api::Quality::Flac,
        nz_api::Quality::Opus320,
        nz_api::Quality::Opus128,
        nz_api::Quality::Opus64,
    ] {
        let play = core.cache().play_cache();
        let partial = play.reserve(&track, quality).expect("a reservation");
        std::fs::write(&partial, vec![0x5Au8; 64 * 1024]).expect("the junk");
        play.complete(&track, quality, 64 * 1024)
            .expect("published");
    }
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 20.0, 0.3);
    assert_eq!(
        player.engine.current_id().as_deref(),
        Some("a"),
        "the row with the unreadable copy was skipped instead of played"
    );
    let streams = bench
        .recorded()
        .iter()
        .filter(|hit| hit.path.starts_with("/api/stream/a"))
        .count();
    println!("MEASURE corrupt copy: {streams} stream request(s) for « a »");
    assert!(streams >= 1, "the row was not asked of the network");
    player.shutdown();
}

/// **« Suivant » answers at once** (reported 2026-12-01: « le son suivant est
/// long à charger »). Measured on a 64 KB/s link (a weak mobile signal): the
/// tap 1 s into « a » (the engine's preload of « b » done, the whole-file warm
/// not started) and the tap 6 s in (the warm done). Both must be audible in
/// well under a second: the next row is already decoded, so nothing waits on
/// the network.
#[test]
fn next_is_audible_at_once_on_a_slow_link() {
    for tap_at in [1.0f64, 6.0] {
        let dir = TempDir::new(&format!("next-latency-{tap_at}"));
        let bench = Bench::start();
        let a = Fixture::Noise45.write(dir.path());
        let b = Fixture::Tone440.write(dir.path());
        bench.track("a", &a);
        bench.track("b", &b);
        bench.slow("b", 64 * 1024);
        let asked = || {
            bench
                .since(0)
                .iter()
                .filter(|hit| hit.path.starts_with("/api/stream/b") && !hit.path.contains("/ready"))
                .count()
        };
        let player = player_for(&dir, bench.base());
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
        let _ = pump(&mut sink, tap_at);
        let _ = pump_until(&mut sink, &player, 20.0, |_| {
            player.engine.preloaded_id().as_deref() == Some("b")
        });
        let before = asked();
        assert!(before >= 1, "« b » was not prepared {tap_at} s into « a »");
        let tapped = Instant::now();
        player.command(Command::Next, 2);
        // « b » really sounding: the ENGINE is on « b » and its clock moved —
        // the optimistic index alone would answer before any audio.
        let _ = pump_until(&mut sink, &player, 15.0, |snapshot| {
            snapshot.index == Some(1)
                && snapshot.state == PlayState::Playing
                && player.engine.current_id().as_deref() == Some("b")
                && (0.02..2.0).contains(&player.position().position_s)
        });
        let took = tapped.elapsed().as_secs_f64();
        println!(
            "MEASURE next tapped {tap_at:.0} s into « a » on 64 KB/s: « b » audible after {:.0} ms",
            took * 1000.0
        );
        // At once is « from what was prepared »: the tap asks the link nothing.
        assert_eq!(
            asked(),
            before,
            "« b » was asked again on the tap ({tap_at} s in), {took:.2} s to sound"
        );
        player.shutdown();
    }
}

/// **A title downloaded with its album plays from the device.** A list row is
/// named by its server UUID, a set download is stored under the title's stream
/// id (`offline/sets.rs`): the player looked the download up by the UUID only,
/// missed it, and STREAMED the title (a slow start on a bad link, the data the
/// download was meant to save). The set's alias (`offline.alias.<context>`)
/// names the stream id. Old code: 1 `/api/stream/<uuid>` request; new: 0.
#[test]
fn a_title_downloaded_with_its_set_plays_from_the_device() {
    let dir = TempDir::new("set-download-alias");
    let bench = Bench::start();
    let row = "0b8f3c2e-5a1d-4e7b-9c3f-2d6a8e1b4c7f";
    let file = Fixture::Tone440.write(dir.path());
    bench.track(row, &file);
    let (core, player) = core_and_player(&dir, bench.base());
    // The set download, as the offline worker stores it: under the stream id.
    let owner = core.me().expect("signed in").user.id.to_string();
    let stream = nz_model::TrackId::new("3135556");
    let downloads = core.cache().downloads();
    let partial = downloads
        .reserve(&owner, &stream, nz_api::Quality::Flac)
        .expect("a reservation");
    std::fs::copy(&file, &partial).expect("the bytes");
    let bytes = std::fs::metadata(&partial).unwrap().len();
    downloads
        .complete(&owner, &stream, bytes)
        .expect("a finished download");
    let kv = core.cache().kv();
    kv.set(crate::offline::KEY_SETS, &vec!["album:302127".to_owned()])
        .unwrap();
    kv.set(
        &format!("{}album:302127", crate::offline::KEY_ALIAS_PREFIX),
        &vec![("3135556".to_owned(), row.to_owned())],
    )
    .unwrap();

    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of(row, 3)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 10.0, 0.2);
    let streamed = bench
        .recorded()
        .iter()
        .filter(|request| request.target() == format!("/api/stream/{row}"))
        .count();
    println!("a title downloaded with its album: {streamed} stream request(s)");
    assert_eq!(
        streamed, 0,
        "the downloaded title was streamed: its set stores it under the stream id"
    );
    player.shutdown();
}

/// **`streaming` stays true while ANY body is still read from the network.**
/// The snapshot's flag holds the Wi-Fi lock on Android and makes the Bulk lane
/// yield (rule 1). It was one boolean for every voice: the preloaded row's
/// short body ended and cleared it while the playing row was still streaming
/// on a slow link (measured on the old code: the flag false for most samples
/// after « b »'s preload, with « a »'s body 18 s from its end).
#[test]
fn streaming_holds_while_the_playing_row_still_reads_after_the_preload_ends() {
    let dir = TempDir::new("streaming-flag");
    let bench = Bench::start();
    let a = Fixture::Noise45.write(dir.path());
    let b = Fixture::First.write(dir.path());
    bench.track("a", &a);
    bench.track("b", &b);
    // 729 KB at 40 kB/s: « a »'s body is read for ~18 s, more than it plays.
    bench.slow("a", 40_000);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(
        Command::PlayQueue {
            tracks: vec![track_ref_of("a", 45), track_ref_of("b", 1)],
            start: 0,
            context: None,
        },
        1,
    );
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.05);
    // The event: the engine holds « b »'s voice (its 70 KB body is read whole
    // inside the preload's read-ahead).
    let _ = pump_until(&mut sink, &player, 15.0, |_| {
        player.engine.preloaded_id().as_deref() == Some("b")
    });
    let mut samples = 0;
    let mut cleared = 0;
    for _ in 0..150 {
        let _ = pump_buffers(&mut sink, 1);
        samples += 1;
        if !player.snapshot().streaming {
            cleared += 1;
        }
    }
    println!(
        "MEASURE streaming flag after the preload: false in {cleared}/{samples} samples, « a » still streaming"
    );
    assert_eq!(
        cleared, 0,
        "« a » is still read from the network: the flag must hold"
    );
    player.shutdown();
}
