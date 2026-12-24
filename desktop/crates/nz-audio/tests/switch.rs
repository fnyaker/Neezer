//! The title goes on through two actions that used to stop it: its quality
//! changes in the middle ([`Engine::switch_quality`]), and a seek the server
//! cannot answer yet is chased, or given up.

mod support;

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{Receiver, channel};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use nz_audio::{
    ByteStream, Engine, EngineConfig, EngineEvent, Lane, OfflineSink, Quality, SourceError,
    StreamOpener, StreamReady, Switched,
};
use support::*;

fn engine(
    dir: &std::path::Path,
    opener: Arc<dyn StreamOpener>,
    limit: Duration,
) -> (Engine, OfflineSink, Receiver<EngineEvent>) {
    let cfg = EngineConfig {
        sample_rate: 48_000,
        spool_dir: dir.join("spool"),
        seek_poll_limit: limit,
        ..Default::default()
    };
    let (engine, sink) = Engine::new_offline(cfg, opener);
    let events = engine.events();
    (engine, sink, events)
}

fn noise_flac(path: &std::path::Path, seconds: f64) {
    let source = format!("anoisesrc=d={seconds}:c=pink:r=48000:a=0.5:seed=7");
    ffmpeg(&[
        "-f",
        "lavfi",
        "-i",
        &source,
        "-ac",
        "2",
        "-c:a",
        "flac",
        path.to_str().unwrap(),
    ]);
}

/// Answers `/ready` as told, and counts who asked; the rest is the file.
struct Moody {
    inner: TestOpener,
    ready: Mutex<Result<StreamReady, SourceError>>,
    asked: AtomicUsize,
}

impl StreamOpener for Moody {
    fn open(
        &self,
        id: &str,
        quality: Quality,
        start: Option<f64>,
        from_byte: Option<u64>,
        lane: Lane,
    ) -> Result<Box<dyn ByteStream>, SourceError> {
        self.inner.open(id, quality, start, from_byte, lane)
    }

    fn ready(&self, _id: &str, _quality: Quality) -> Result<StreamReady, SourceError> {
        self.asked.fetch_add(1, Ordering::SeqCst);
        self.ready.lock().unwrap().clone()
    }

    fn local(&self, _id: &str, _quality: Quality) -> Option<std::path::PathBuf> {
        None
    }
}

/// A title whose quality changes in the middle is heard whole: the samples are
/// the file's own, in their place, but for the 10 ms under both voices, and
/// nothing says that a title started.
#[test]
fn a_quality_change_keeps_every_sample_in_its_place() {
    let dir = scratch("switch");
    let file = dir.join("noise.flac");
    noise_flac(&file, 12.0);
    let play = |switched: bool| {
        let opener = Arc::new(TestOpener::default().with_file("a", &file));
        let (engine, mut sink, events) = engine(&dir, opener, Duration::from_secs(10));
        engine.load("a", Quality::Opus64, None);
        wait_for(&mut sink, &events, Duration::from_secs(10), |event| {
            matches!(event, EngineEvent::Started { .. })
        });
        engine.play();
        let mut heard = pump_for(&mut sink, 1.0);
        let (done, outcome) = channel();
        if switched {
            engine.switch_quality(Quality::Flac, move |how| {
                let _ = done.send(how);
            });
        }
        heard.extend(pump_for(&mut sink, 3.0));
        let quality = engine.playing_quality();
        let restarts = events
            .try_iter()
            .filter(|event| matches!(event, EngineEvent::Started { .. }))
            .count();
        let position = engine.position();
        (heard, outcome.try_recv().ok(), quality, restarts, position)
    };
    let (plain, _, _, _, at) = play(false);
    let (heard, outcome, quality, restarts, position) = play(true);
    assert_eq!(outcome, Some(Switched::Done));
    assert_eq!(quality, Some(Quality::Flac));
    assert_eq!(restarts, 0, "nothing started");
    assert!((position - at).abs() < 0.05, "{position} for {at}");
    let first = |samples: &[f32]| samples.iter().position(|sample| *sample != 0.0).unwrap();
    let (plain, heard) = (&plain[first(&plain)..], &heard[first(&heard)..]);
    let off: Vec<usize> = plain
        .iter()
        .zip(heard)
        .enumerate()
        .filter(|(_, (plain, heard))| (*plain - *heard).abs() > 1e-4)
        .map(|(index, _)| index / 2)
        .collect();
    let (from, to) = (off.first().copied(), off.last().copied());
    println!("MEASURE switch: frames that differ {from:?}..{to:?}");
    let span = to.unwrap_or(0) - from.unwrap_or(0);
    assert!(from.is_some(), "the second voice was heard");
    assert!(span <= 600, "{span} frames differ, 10 ms are 480");
}

/// A quality that does not open leaves the voice playing alone, and says so.
#[test]
fn a_quality_that_does_not_open_leaves_the_title_playing() {
    let dir = scratch("switch-refused");
    let file = dir.join("dc.flac");
    dc_flac(&file, 60.0, 48_000);
    let server = TestServer::start(file, StreamReady::default(), Body::Generated);
    let opener = Arc::new(Moody {
        inner: TestOpener::http(&server),
        ready: Mutex::new(Ok(StreamReady::default())),
        asked: AtomicUsize::new(0),
    });
    let refused = SourceError::Provider {
        status: 404,
        message: "no".into(),
    };
    *opener.ready.lock().unwrap() = Err(refused);
    let (engine, mut sink, events) = engine(&dir, opener, Duration::from_secs(10));
    engine.load("a", Quality::Opus64, None);
    wait_for(&mut sink, &events, Duration::from_secs(10), |event| {
        matches!(event, EngineEvent::Started { .. })
    });
    engine.play();
    pump_for(&mut sink, 0.3);
    let (done, outcome) = channel();
    engine.switch_quality(Quality::Flac, move |how| {
        let _ = done.send(how);
    });
    let mut how = None;
    let deadline = Instant::now() + Duration::from_secs(20);
    while how.is_none() && Instant::now() < deadline {
        let heard = pump_for(&mut sink, 0.05);
        assert!(heard.iter().all(|sample| *sample > 0.1), "never silent");
        how = outcome.try_recv().ok();
    }
    assert_eq!(how, Some(Switched::Failed));
    assert_eq!(engine.playing_quality(), Some(Quality::Opus64));
    assert!(
        !events
            .try_iter()
            .any(|event| matches!(event, EngineEvent::Error { .. }))
    );
}

/// A seek whose `/ready` meets a bad moment is asked again while the title goes
/// on, and lands; it used to fail at the first 5xx, and the app read that as
/// the title's own failure.
#[test]
fn a_chased_seek_outlives_a_bad_moment() {
    let dir = scratch("chase");
    let file = dir.join("dc.flac");
    dc_flac(&file, 60.0, 48_000);
    let server = TestServer::start(file, StreamReady::default(), Body::Generated);
    let busy = SourceError::Provider {
        status: 502,
        message: "bad gateway".into(),
    };
    let opener = Arc::new(Moody {
        inner: TestOpener::http(&server),
        ready: Mutex::new(Err(busy)),
        asked: AtomicUsize::new(0),
    });
    let (engine, mut sink, events) =
        engine(&dir, Arc::clone(&opener) as _, Duration::from_secs(10));
    engine.load("a", Quality::Opus64, None);
    wait_for(&mut sink, &events, Duration::from_secs(10), |event| {
        matches!(event, EngineEvent::Started { .. })
    });
    engine.play();
    pump_for(&mut sink, 0.3);
    engine.seek(20.0);
    let deadline = Instant::now() + Duration::from_secs(20);
    let mut landed = None;
    while landed.is_none() && Instant::now() < deadline {
        let asked = opener.asked.load(Ordering::SeqCst);
        if asked == 1 {
            assert!(!engine.seek_given_up());
        }
        if asked >= 2 {
            *opener.ready.lock().unwrap() = Ok(StreamReady {
                offset: true,
                ..StreamReady::default()
            });
        } else {
            let heard = pump_for(&mut sink, 0.05);
            assert!(heard.iter().all(|sample| *sample > 0.1), "never silent");
        }
        pump_for(&mut sink, 0.05);
        for event in events.try_iter() {
            match event {
                EngineEvent::Seeked { position_s } => landed = Some(position_s),
                EngineEvent::Error { message, .. } => panic!("{message}"),
                _ => {}
            }
        }
    }
    assert_eq!(landed, Some(20.0));
    assert!(!engine.seek_given_up());
}

/// A seek the server refuses, or never answers in time, is given up: no error,
/// the title goes on where it is heard and its `Seeked` says where.
#[test]
fn a_seek_given_up_leaves_the_title_where_it_is_heard() {
    let dir = scratch("give-up");
    let file = dir.join("dc.flac");
    dc_flac(&file, 60.0, 48_000);
    let server = TestServer::start(file, StreamReady::default(), Body::Generated);
    let refused = SourceError::Provider {
        status: 400,
        message: "invalid id".into(),
    };
    let writing = StreamReady {
        streaming: true,
        ..StreamReady::default()
    };
    for (what, ready) in [("refused", Err(refused)), ("never ready", Ok(writing))] {
        let opener = Arc::new(Moody {
            inner: TestOpener::http(&server),
            ready: Mutex::new(ready),
            asked: AtomicUsize::new(0),
        });
        let (engine, mut sink, events) = engine(&dir, opener, Duration::from_millis(100));
        engine.load("a", Quality::Opus64, None);
        wait_for(&mut sink, &events, Duration::from_secs(10), |event| {
            matches!(event, EngineEvent::Started { .. })
        });
        engine.play();
        pump_for(&mut sink, 0.3);
        engine.seek(20.0);
        let deadline = Instant::now() + Duration::from_secs(20);
        let mut back = None;
        while back.is_none() && Instant::now() < deadline {
            let heard = pump_for(&mut sink, 0.05);
            assert!(heard.iter().all(|sample| *sample > 0.1), "never silent");
            for event in events.try_iter() {
                match event {
                    EngineEvent::Seeked { position_s } => back = Some(position_s),
                    EngineEvent::Error { message, .. } => panic!("{what}: {message}"),
                    _ => {}
                }
            }
        }
        let back = back.unwrap_or_else(|| panic!("{what}: never given up"));
        assert!(
            back < 10.0,
            "{what}: {back} is where it is heard, not the target"
        );
        assert!(engine.seek_given_up(), "{what}");
    }
}

/// A title that was cut keeps its position, not its sound: the app's retry (a
/// seek where it stopped) hears as soon as it is silent that the server is unreachable, instead
/// of a silent chase.
#[test]
fn a_seek_after_a_cut_fails_with_its_cause() {
    let dir = scratch("cut");
    let file = dir.join("noise.flac");
    noise_flac(&file, 20.0);
    let whole = std::fs::read(&file).unwrap();
    let cut = dir.join("cut.flac");
    std::fs::write(&cut, &whole[..whole.len() / 10]).unwrap();
    let server = TestServer::start(cut, StreamReady::default(), Body::Generated);
    let opener = Arc::new(Moody {
        inner: TestOpener::http(&server),
        ready: Mutex::new(Err(SourceError::Offline)),
        asked: AtomicUsize::new(0),
    });
    let (engine, mut sink, events) =
        engine(&dir, Arc::clone(&opener) as _, Duration::from_secs(10));
    engine.load("a", Quality::Opus64, None);
    engine.play();
    let failure = |sink: &mut OfflineSink| {
        let event = wait_for(sink, &events, Duration::from_secs(20), |event| {
            matches!(event, EngineEvent::Error { .. })
        });
        match event {
            EngineEvent::Error { message, .. } => message,
            _ => unreachable!(),
        }
    };
    let cause = failure(&mut sink);
    assert!(
        ["lecture impossible", "flux coupé"]
            .iter()
            .any(|cut| cause.contains(cut)),
        "{cause}"
    );
    assert_eq!(
        engine.current_id().as_deref(),
        Some("a"),
        "it keeps its name"
    );
    // The app forgets the cut body before it asks again (`forget_cached`).
    std::fs::remove_dir_all(dir.join("spool")).unwrap();
    std::fs::create_dir_all(dir.join("spool")).unwrap();
    // Within the wait: the chase of a title still heard lasts 90 s. (Its last
    // buffered sound may still be playing at the first ask.)
    engine.seek(engine.position());
    assert_eq!(failure(&mut sink), "serveur injoignable");
}
