//! **The head of the next title, and a cold tap that sounds from it, against
//! the REAL server** — `tools/perf_api.py --serve --audio noise45.flac`: the
//! first twelve titles archived as a real FLAC, so `GET /api/stream/<id>/head`
//! is `webui#stream_head` running real ffmpeg (Opus 64, six seconds, one
//! finished file) and `?start=` is the server's own slice.
//!
//! The phone's requests are read ON THE WIRE: the core talks to a recording
//! proxy in front of the bench, which notes each request's line and its
//! `X-NS-Background` before passing it on untouched. What the web sends for the
//! same moments (`playcache.js#prefetchHead`, `Player.svelte#startHeadHandover`):
//!
//! | Moment | The web | Held here |
//! |---|---|---|
//! | the next row, 3 s into a row | `GET /api/stream/<next>/head` (bg), then its whole file | one head ask, background, before the warmer's whole file |
//! | the next row already on the device | nothing | no request for it at all |
//! | a row the server has not archived | the head's `503`, nothing kept | asked once, no `head:<id>` in the play cache |
//! | a cold tap on a row whose head is kept | the head plays, `GET /api/stream/<id>?q=…&start=5.700` once | the same, no whole-file ask |
//!
//! Counts, not times: every wait is on an event (a request seen, a file in the
//! play cache, the engine's clock past a point).

mod common;

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use common::Bench;
use nz_core::core::{Core, CoreConfig};
use nz_core::player::{Command, Player, TrackRef};

/// One request as it crossed the proxy.
#[derive(Clone, Debug)]
struct Seen {
    line: String,
    background: bool,
    /// When the request reached the proxy.
    at: Instant,
}

impl Seen {
    fn path(&self) -> &str {
        self.line.split_whitespace().nth(1).unwrap_or("")
    }

    fn target(&self) -> &str {
        self.path().split('?').next().unwrap_or("")
    }

    fn query(&self, key: &str) -> Option<&str> {
        self.path().split_once('?')?.1.split('&').find_map(|pair| {
            let (name, value) = pair.split_once('=')?;
            (name == key).then_some(value)
        })
    }
}

/// A recording proxy: HTTP/1.1 request heads (and their declared bodies) are
/// read, noted and forwarded as they are; answers are piped back raw.
struct Wire {
    base: String,
    seen: Arc<Mutex<Vec<Seen>>>,
}

impl Wire {
    fn start(upstream: String) -> Wire {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind the proxy");
        let base = format!("http://{}", listener.local_addr().expect("its address"));
        let seen = Arc::new(Mutex::new(Vec::new()));
        let noted = Arc::clone(&seen);
        thread::spawn(move || {
            for client in listener.incoming().map_while(Result::ok) {
                let noted = Arc::clone(&noted);
                let upstream = upstream.clone();
                thread::spawn(move || {
                    let _ = relay(client, &upstream, &noted);
                });
            }
        });
        Wire { base, seen }
    }

    fn seen(&self) -> Vec<Seen> {
        self.seen.lock().unwrap().clone()
    }

    /// What was asked for `id`'s audio: its stream (whole or sliced), its head.
    fn audio(&self, id: &str) -> Vec<Seen> {
        let whole = format!("/api/stream/{id}");
        let head = format!("/api/stream/{id}/head");
        self.seen()
            .into_iter()
            .filter(|seen| seen.target() == whole || seen.target() == head)
            .collect()
    }
}

fn relay(client: TcpStream, upstream: &str, seen: &Mutex<Vec<Seen>>) -> std::io::Result<()> {
    let server = TcpStream::connect(upstream)?;
    let mut back = server.try_clone()?;
    let mut to_client = client.try_clone()?;
    thread::spawn(move || {
        let _ = std::io::copy(&mut back, &mut to_client);
        let _ = to_client.shutdown(std::net::Shutdown::Write);
    });
    let mut reader = BufReader::new(client);
    let mut to_server = server;
    loop {
        let mut head = Vec::new();
        let mut line = String::new();
        if reader.read_line(&mut line)? == 0 {
            break;
        }
        let request = line.trim_end().to_owned();
        head.extend_from_slice(line.as_bytes());
        let mut length = 0usize;
        let mut background = false;
        loop {
            let mut header = String::new();
            if reader.read_line(&mut header)? == 0 {
                return Ok(());
            }
            head.extend_from_slice(header.as_bytes());
            let trimmed = header.trim_end();
            if trimmed.is_empty() {
                break;
            }
            if let Some((name, value)) = trimmed.split_once(':') {
                let name = name.trim().to_ascii_lowercase();
                let value = value.trim();
                if name == "content-length" {
                    length = value.parse().unwrap_or(0);
                }
                if name == "x-ns-background" && value == "1" {
                    background = true;
                }
            }
        }
        seen.lock().unwrap().push(Seen {
            line: request,
            background,
            at: Instant::now(),
        });
        to_server.write_all(&head)?;
        let mut body = vec![0u8; length];
        reader.read_exact(&mut body)?;
        to_server.write_all(&body)?;
        to_server.flush()?;
    }
    let _ = to_server.shutdown(std::net::Shutdown::Write);
    Ok(())
}

/// A core signed in as `bench`, talking to the server THROUGH the proxy. The
/// test itself is synchronous (the player owns a runtime, which may not be
/// dropped inside another one): the sign-in runs on a runtime of its own.
fn device(wire: &Wire, tag: &str) -> (Arc<Core>, std::path::PathBuf) {
    let dir = std::env::temp_dir().join(format!("nz-core-real-head-{}-{tag}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("data")).expect("a data dir");
    std::fs::create_dir_all(dir.join("cache")).expect("a cache dir");
    let core = Core::new(CoreConfig {
        data_dir: dir.join("data"),
        cache_dir: dir.join("cache"),
        app_version: "0.0.0-real".to_owned(),
        version_code: 2_000_001,
        sdk_int: 35,
        device_name: format!("real-{tag}"),
    })
    .expect("a core");
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("a setup runtime");
    runtime.block_on(async {
        core.set_server(&wire.base).await.expect("the server");
        core.login("bench", common::PASSWORD)
            .await
            .expect("a real login");
    });
    (Arc::new(core), dir)
}

fn row(id: &str) -> TrackRef {
    TrackRef {
        key: id.to_owned(),
        id: id.to_owned(),
        title: format!("Titre {id}"),
        artists: "Artiste".to_owned(),
        album: "Album".to_owned(),
        album_id: None,
        artist_id: None,
        cover: None,
        // The archived file's own length (`noise45.flac`), not the catalogue's
        // random one: the bar and the trim read this.
        duration_s: 45,
        episode: false,
        liked: false,
        artist_refs: Vec::new(),
        source: None,
        gain: None,
    }
}

fn play(player: &Player, ids: &[&str]) {
    player.command(
        Command::PlayQueue {
            tracks: ids.iter().map(|id| row(id)).collect(),
            start: 0,
            context: None,
        },
        1,
    );
}

/// Renders 10 ms buffers in real time until `done()` holds (or fails after
/// `seconds`), collecting the frames: what a device's callback does.
fn pump_until(
    sink: &mut nz_audio::ExternalSink,
    seconds: f64,
    what: &str,
    mut done: impl FnMut() -> bool,
) -> Vec<f32> {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    let mut frames = Vec::new();
    let mut next = Instant::now();
    while !done() {
        assert!(Instant::now() < deadline, "never happened: {what}");
        let mut buffer = vec![0.0f32; 480 * 2];
        sink.render(&mut buffer);
        frames.extend_from_slice(&buffer);
        next += Duration::from_millis(10);
        if let Some(wait) = next.checked_duration_since(Instant::now()) {
            thread::sleep(wait);
        } else {
            next = Instant::now();
        }
    }
    frames
}

fn whole_copy(core: &Core, id: &str) -> bool {
    core.cache()
        .play_cache()
        .lookup_at_least(&nz_model::TrackId::new(id), nz_api::Quality::Opus64, true)
        .ok()
        .flatten()
        .is_some()
}

fn head_kept(core: &Core, id: &str) -> bool {
    core.cache().play_cache().contains(
        &nz_model::TrackId::new(format!("head:{id}")),
        nz_api::Quality::Opus64,
    )
}

fn lines(seen: &[Seen]) -> Vec<String> {
    seen.iter()
        .map(|s| format!("{}{}", s.line, if s.background { " (bg)" } else { "" }))
        .collect()
}

/// Frames (48 kHz stereo) before the first audible one, and the longest
/// silence after it, both in ms.
fn first_sound_and_hole_ms(frames: &[f32]) -> (f64, f64) {
    let levels: Vec<f32> = frames
        .chunks(2)
        .map(|pair| pair[0].abs().max(pair[1].abs()))
        .collect();
    let Some(first) = levels.iter().position(|level| *level > 1e-3) else {
        return (f64::INFINITY, f64::INFINITY);
    };
    let last = levels
        .iter()
        .rposition(|level| *level > 1e-3)
        .unwrap_or(first);
    let (mut run, mut longest) = (0usize, 0usize);
    for level in &levels[first..=last] {
        if *level < 1e-4 {
            run += 1;
            longest = longest.max(run);
        } else {
            run = 0;
        }
    }
    (first as f64 / 48.0, longest as f64 / 48.0)
}

#[test]
fn the_head_is_prefetched_and_a_cold_tap_sounds_from_it_on_the_real_server() {
    // The head and its `?start=` rest are TRANSCODES: without ffmpeg the server
    // answers `500` and the waits below would time out with no cause. Fail at
    // once with it (the repo's NS_REQUIRE_FFMPEG rule: fail, never skip).
    let ffmpeg = std::process::Command::new("ffmpeg")
        .arg("-version")
        .output()
        .is_ok_and(|out| out.status.success());
    assert!(
        ffmpeg,
        "ffmpeg is not on PATH: the server cannot transcode the head"
    );
    let audio = common::repo_root()
        .join("mobile/rust/crates/nz-core/src/player/tests/fixtures/noise45.flac");
    // 14 titles: the first twelve archived with that FLAC, the last two not.
    let bench = Bench::start(&["--tracks", "14", "--audio", &audio.display().to_string()]);
    let wire = Wire::start(format!("127.0.0.1:{}", bench.port));
    let (core, dir) = device(&wire, "head");
    let ids: Vec<String> = bench.ids["ids"]
        .as_array()
        .expect("the archived titles")
        .iter()
        .filter_map(|id| id.as_str().map(str::to_owned))
        .collect();
    assert_eq!(ids.len(), 12, "{}", bench.ids);
    // `populate`: SNG_ID 3 000 000 + i, so the 13th title exists, unarchived.
    let cold = "3000012".to_owned();
    assert!(!ids.contains(&cold));

    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");

    // -- 1. the next row: its head, once, in the background, before its file --
    let (a, b) = (ids[0].as_str(), ids[1].as_str());
    play(&player, &[a, b]);
    let _ = pump_until(&mut sink, 120.0, "the next row kept whole", || {
        whole_copy(&core, b)
    });
    let next = wire.audio(b);
    println!("MEASURE next row on the wire: {:?}", lines(&next));
    let heads: Vec<usize> = (0..next.len())
        .filter(|i| next[*i].target().ends_with("/head"))
        .collect();
    let wholes: Vec<usize> = (0..next.len())
        .filter(|i| !next[*i].target().ends_with("/head"))
        .collect();
    assert_eq!(heads.len(), 1, "one head ask: {:?}", lines(&next));
    assert!(next[heads[0]].background, "{:?}", lines(&next));
    assert!(
        next.iter().all(|s| s.background),
        "nothing for the next row on the person's lane: {:?}",
        lines(&next)
    );
    // The engine's voice preload (512 KiB, at the row's start) and the
    // warmer's whole file (3 s later): the head is asked between the two.
    assert!(
        wholes.last().is_some_and(|last| heads[0] < *last),
        "the head comes before the warmer's whole file: {:?}",
        lines(&next)
    );
    assert!(
        head_kept(&core, b),
        "the server's head is kept on the device"
    );
    let head_bytes = core
        .cache()
        .play_cache()
        .lookup(
            &nz_model::TrackId::new(format!("head:{b}")),
            nz_api::Quality::Opus64,
        )
        .ok()
        .flatten()
        .and_then(|path| std::fs::metadata(path).ok())
        .map(|meta| meta.len())
        .unwrap_or(0);
    println!("MEASURE the real head: {head_bytes} B");
    assert!(
        head_bytes > 1_000,
        "{head_bytes} B is not six seconds of Opus"
    );

    // -- 2. the next row on the device: nothing at all; the row after: no head
    let before = wire.audio(b).len();
    core.cache()
        .kv()
        .set("cache.prefetchCount", &2u32)
        .expect("the setting");
    let (c, d) = (ids[2].as_str(), ids[3].as_str());
    play(&player, &[c, b, d]);
    // The warmer walks nearest first: `d` kept whole means `b` was handled.
    let _ = pump_until(&mut sink, 120.0, "the row after next kept whole", || {
        whole_copy(&core, d)
    });
    let after = wire.audio(b);
    println!(
        "MEASURE next row on the device: {} new request(s); the row after: {:?}",
        after.len() - before,
        lines(&wire.audio(d))
    );
    assert_eq!(after.len(), before, "{:?}", lines(&after[before..]));
    assert!(
        !wire.audio(d).iter().any(|s| s.target().ends_with("/head")),
        "a head is only for the NEXT row: {:?}",
        lines(&wire.audio(d))
    );
    core.cache()
        .kv()
        .set("cache.prefetchCount", &1u32)
        .expect("the setting");

    // -- 3. a title the server has not archived: one 503, nothing kept -------
    let e = ids[4].as_str();
    play(&player, &[e, &cold]);
    // The warmer's sequence, head THEN whole file: what is waited for. Counting
    // whole-file asks alone raced it — the engine's voice preload retries its
    // own 503 a second later, so « two asks » could land before the warmer's
    // 3 s delay was over and no head had been asked yet (CI run 50721227231,
    // then reproduced here: `[stream (bg), stream (bg)]`, 0 head).
    let _ = pump_until(
        &mut sink,
        60.0,
        "the cold row's head, then its whole-file ask",
        || {
            let asks = wire.audio(&cold);
            asks.iter()
                .position(|s| s.target().ends_with("/head"))
                .is_some_and(|at| {
                    asks[at + 1..]
                        .iter()
                        .any(|s| !s.target().ends_with("/head"))
                })
        },
    );
    let refused = wire.audio(&cold);
    println!("MEASURE unarchived next row: {:?}", lines(&refused));
    assert_eq!(
        refused
            .iter()
            .filter(|s| s.target().ends_with("/head"))
            .count(),
        1,
        "{:?}",
        lines(&refused)
    );
    assert!(!head_kept(&core, &cold), "a 503 leaves no head");

    // -- 4. a cold tap on the row whose head is kept --------------------------
    // Its whole copy goes (the tap must have nothing better than the head).
    for (track, quality) in core.cache().play_cache().entries().expect("entries") {
        if track.as_str() == b {
            core.cache()
                .play_cache()
                .forget(&track, quality)
                .expect("forget");
        }
    }
    assert!(!whole_copy(&core, b) && head_kept(&core, b));
    // From silence, as the web's head is for: the row playing is paused and
    // the device has gone quiet before the tap.
    player.command(Command::Pause, 2);
    let mut quiet = 0usize;
    let _ = pump_until(&mut sink, 10.0, "silence before the tap", || {
        quiet += 1;
        quiet > 50 && !player.position().playing
    });
    let from = wire.audio(b).len();
    let tapped_at = Instant::now();
    play(&player, &[b]);
    let mut frames = pump_until(&mut sink, 30.0, "a second of the tapped row", || {
        player
            .snapshot()
            .current
            .is_some_and(|current| current.id == b)
            && player.position().position_s > 1.0
    });
    let early: Vec<Seen> = wire.audio(b)[from..].to_vec();
    println!("MEASURE cold tap, first second: {:?}", lines(&early));
    assert!(
        early.iter().all(|s| s.query("start").is_some()),
        "no whole-file ask: the sound is the head's: {:?}",
        lines(&early)
    );
    frames.extend(pump_until(&mut sink, 30.0, "past the hand-over", || {
        player.position().position_s > 7.0
    }));
    let tapped: Vec<Seen> = wire.audio(b)[from..].to_vec();
    let (first_ms, hole_ms) = first_sound_and_hole_ms(&frames);
    let asked_ms = tapped.first().map_or(f64::NAN, |s| {
        s.at.duration_since(tapped_at).as_secs_f64() * 1000.0
    });
    println!("MEASURE cold tap: the rest asked {asked_ms:.0} ms after the tap");
    println!(
        "MEASURE cold tap from silence: {:?}; first sound after {first_ms:.0} ms of rendered \
         audio, longest silence after it {hole_ms:.1} ms",
        lines(&tapped)
    );
    assert_eq!(
        tapped.len(),
        1,
        "the rest is opened once: {:?}",
        lines(&tapped)
    );
    assert_eq!(
        tapped[0].query("start"),
        Some("5.700"),
        "{:?}",
        lines(&tapped)
    );
    assert!(!tapped[0].background, "the rest is the person's own lane");
    assert!(
        hole_ms <= 25.0,
        "the hand-over opened {hole_ms:.1} ms of silence"
    );
    assert!(
        first_ms <= 300.0,
        "the tap took {first_ms:.0} ms of rendered audio to sound: the head is on the device"
    );
    assert_eq!(
        player.position().duration_s,
        45.0,
        "the bar keeps the track's length"
    );
    assert_eq!(
        player.snapshot().index,
        Some(0),
        "the head's end never advanced"
    );

    player.shutdown();
    drop(player);
    let _ = std::fs::remove_dir_all(dir);
}
