//! **The person's LAST action wins, and it never waits for an answer it
//! supersedes.** « Lancer la radio », « Lire » on a list and the Flow ask the
//! network first; a title tapped meanwhile sounds at once, and the late answer
//! changes nothing. Every wait here is on a gate the test opens, never a clock.

use std::time::{Duration, Instant};

use super::*;
use crate::player::{Command, Normalization};

const START: Duration = Duration::from_secs(12);

pub(super) fn play(ids: &[&str]) -> Command {
    Command::PlayQueue {
        tracks: ids.iter().map(|id| track_ref_of(id, 45)).collect(),
        start: 0,
        context: None,
    }
}

/// A list that ends where it ends (a mood): no top-up joins it.
pub(super) fn play_only(ids: &[&str]) -> Command {
    match play(ids) {
        Command::PlayQueue { tracks, start, .. } => Command::PlayQueue {
            tracks,
            start,
            context: Some(nz_player::Context::new("mood")),
        },
        other => other,
    }
}

pub(super) fn keys(player: &Player) -> Vec<String> {
    player.queue_rows().into_iter().map(|row| row.key).collect()
}

pub(super) fn asked(bench: &Bench, path: &str) -> usize {
    bench
        .recorded()
        .iter()
        .filter(|request| request.target().split('?').next() == Some(path))
        .count()
}

/// Pumps until `done`, or panics naming `what`.
pub(super) fn pump_while(
    sink: &mut nz_audio::ExternalSink,
    what: &str,
    mut done: impl FnMut() -> bool,
) {
    let deadline = Instant::now() + START;
    while !done() {
        assert!(Instant::now() < deadline, "never happened: {what}");
        let _ = pump_buffers(sink, 1);
    }
}

/// Renders as fast as the decoder fills, until `done`: for a test that needs
/// seconds HEARD, which a busy machine takes far longer than real time to pump.
pub(super) fn hear(sink: &mut nz_audio::ExternalSink, what: &str, mut done: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(60);
    let mut buffer = vec![0.0f32; 480 * 2];
    while !done() {
        assert!(Instant::now() < deadline, "never happened: {what}");
        sink.render(&mut buffer);
        thread::yield_now();
    }
}

pub(super) fn sounds(player: &Player, id: &str) -> bool {
    player.engine.current_id().as_deref() == Some(id)
        && (0.02..2.0).contains(&player.position().position_s)
}

/// The four starts that ask the network first, and the route each waits for.
fn starts() -> Vec<(&'static str, Command, &'static str)> {
    vec![
        (
            "the radio of a title",
            Command::StartTrackRadio {
                seed: track_ref_of("a", 45),
            },
            "/api/radio/track/a",
        ),
        (
            "the radio of an artist",
            Command::StartRadio {
                kind: "artist".to_owned(),
                id: "9".to_owned(),
            },
            "/api/radio/artist/9",
        ),
        (
            "« Lire » on an album",
            Command::PlayEntity {
                kind: "album".to_owned(),
                id: "al1".to_owned(),
                shuffle: false,
            },
            "/api/album/al1",
        ),
        (
            "« Mélanger » on an album",
            Command::PlayEntity {
                kind: "album".to_owned(),
                id: "al1".to_owned(),
                shuffle: true,
            },
            "/api/album/al1",
        ),
        (
            "the Flow",
            Command::StartFlow { style: None },
            "/api/flow/next",
        ),
    ]
}

fn station_bench(dir: &TempDir) -> Bench {
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    for id in ["a", "b", "c", "r1", "r2", "r3"] {
        bench.track(id, &noise);
    }
    bench.radio(&["r1", "r2", "r3"]);
    bench.list("/api/album/al1", &["r1", "r2", "r3"]);
    bench.flow_batch(&["r1", "r2"]);
    bench
}

/// Old code: « b » never sounded while the answer was held (the worker sat in
/// the request); once it came, the station replaced the queue « b » had.
#[test]
fn a_title_tapped_while_a_start_waits_plays_at_once_and_keeps_its_queue() {
    for (name, start, path) in starts() {
        let dir = TempDir::new("latest-tap");
        let bench = station_bench(&dir);
        let gate = bench.hold(path);
        let player = player_for(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(start, 1);
        pump_while(&mut sink, &format!("{name} asked"), || {
            asked(&bench, path) == 1
        });
        let tap = Instant::now();
        player.command(play_only(&["b", "c"]), 2);
        pump_while(&mut sink, &format!("« b » heard during {name}"), || {
            sounds(&player, "b")
        });
        println!(
            "MEASURE « b » over {name}: {:?} after the tap",
            tap.elapsed()
        );
        gate.open();
        let _ = pump(&mut sink, 1.0);
        assert_eq!(keys(&player), ["b", "c"], "{name} replaced the tap's queue");
        assert_eq!(player.engine.current_id().as_deref(), Some("b"), "{name}");
        assert!(
            !bench
                .recorded()
                .iter()
                .any(|request| request.target().starts_with("/api/stream/r")),
            "{name} opened a title nobody asked for"
        );
        player.shutdown();
    }
}

type Pause = (&'static str, fn(&Player));

/// The ways the person, a call or the timer says « stop ».
fn pauses() -> Vec<Pause> {
    vec![
        ("the button", |player| player.command(Command::Toggle, 3)),
        ("a headset or a call", |player| {
            player.command(Command::Pause, 3)
        }),
        ("the headphones pulled out", |player| player.pause_now(3)),
        ("the sleep timer", |player| player.set_sleep_in_ms(1)),
    ]
}

/// A pause is an action like another: the answer of a start asked before it is
/// installed PAUSED, and « Lecture » plays it at once, with no new request.
///
/// Old code: the station started over the pause.
#[test]
fn a_pause_while_a_start_waits_is_not_followed_by_music() {
    let from_radio = || {
        starts().into_iter().take(1).flat_map(|start| {
            pauses()
                .into_iter()
                .map(move |pause| (start.clone(), pause))
        })
    };
    let from_button = || {
        starts()
            .into_iter()
            .skip(1)
            .map(|start| (start, pauses().remove(0)))
    };
    for ((name, start, path), (how, pause)) in from_radio().chain(from_button()) {
        let dir = TempDir::new("latest-pause");
        let bench = station_bench(&dir);
        let gate = bench.hold(path);
        let player = player_for(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(play(&["b", "c"]), 1);
        pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
        player.command(start, 2);
        pump_while(&mut sink, &format!("{name} asked"), || {
            asked(&bench, path) == 1
        });
        pause(&player);
        pump_while(&mut sink, &format!("paused by {how}"), || {
            !player.lock().state.playing()
        });
        // The pause's own short ramp.
        let _ = pump(&mut sink, 0.5);
        gate.open();
        pump_while(&mut sink, &format!("{name} installed"), || {
            keys(&player).first().map(String::as_str) != Some("b")
        });
        let heard = power_db(&pump(&mut sink, 1.5));
        assert!(heard < -80.0, "{name}: music after {how}, {heard:.1} dB");
        assert!(!player.lock().state.playing(), "{name}, {how}");

        let first = keys(&player)[0].clone();
        player.command(Command::Play, 4);
        pump_while(&mut sink, &format!("{name} heard at « Lecture »"), || {
            sounds(&player, &first)
        });
        let stream = format!("/api/stream/{first}");
        assert_eq!(asked(&bench, &stream), 1, "{name}: opened once");
        assert_eq!(asked(&bench, path), 1, "{name}: asked once");
        player.shutdown();
    }
}

/// Paused then resumed, or paused BEFORE the start: it plays.
#[test]
fn a_start_plays_when_the_pause_is_not_the_last_word() {
    for resumed in [true, false] {
        let dir = TempDir::new("latest-resume");
        let bench = station_bench(&dir);
        let gate = bench.hold("/api/radio/track/a");
        let player = player_for(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        let start = || Command::StartTrackRadio {
            seed: track_ref_of("a", 45),
        };
        player.command(play(&["b", "c"]), 1);
        pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
        if resumed {
            player.command(start(), 2);
            player.command(Command::Pause, 3);
            player.command(Command::Play, 4);
        } else {
            player.command(Command::Pause, 2);
            player.command(start(), 3);
        }
        gate.open();
        pump_while(&mut sink, "the radio of « a »", || sounds(&player, "a"));
        player.shutdown();
    }
}

/// A pause on the last row, while its station's refill is asked: the rows come
/// behind it and nothing sounds. Old code: a paused queue read as one that had
/// run out, and the refill started its first row.
#[test]
fn a_pause_while_a_station_refills_is_not_followed_by_music() {
    let dir = TempDir::new("latest-refill-pause");
    let bench = station_bench(&dir);
    let gate = bench.hold("/api/radio/next");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a"]), 1);
    pump_while(&mut sink, "the refill asked", || {
        asked(&bench, "/api/radio/next") == 1
    });
    player.command(Command::Pause, 2);
    let _ = pump(&mut sink, 0.5);
    gate.open();
    pump_while(&mut sink, "the refill landed", || keys(&player).len() > 1);
    let heard = power_db(&pump(&mut sink, 1.5));
    assert!(heard < -80.0, "music after the pause, {heard:.1} dB");
    let row = player
        .lock()
        .state
        .current()
        .and_then(|entry| entry.reference().map(str::to_owned));
    assert_eq!(row.as_deref(), Some("a"), "still the row that was paused");
    player.shutdown();
}

/// Two starts: the last asked is the one that plays, whatever the order the
/// answers come in. Old code: the second one was not even asked before the
/// first answered.
#[test]
fn the_last_of_two_starts_wins() {
    let dir = TempDir::new("latest-two");
    let bench = station_bench(&dir);
    let gate = bench.hold("/api/radio/track/a");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    for (tap, id) in ["a", "b"].into_iter().enumerate() {
        player.command(
            Command::StartTrackRadio {
                seed: track_ref_of(id, 45),
            },
            1 + tap as u64,
        );
        let path = format!("/api/radio/track/{id}");
        pump_while(&mut sink, &path, || asked(&bench, &path) == 1);
    }
    pump_while(&mut sink, "the radio of « b »", || sounds(&player, "b"));
    gate.open();
    let _ = pump(&mut sink, 1.0);
    assert_eq!(keys(&player), ["b", "r1", "r2", "r3"]);
    player.shutdown();
}

/// A seek is not another choice of music: it lands while the station is still
/// asked, and the station then plays. Old code: the seek waited behind it.
#[test]
fn a_seek_while_a_radio_is_asked_lands_and_the_radio_still_starts() {
    let dir = TempDir::new("latest-seek");
    let bench = station_bench(&dir);
    let gate = bench.hold("/api/radio/track/a");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["b", "c"]), 1);
    let _ = pump_until_audio(&mut sink, &player, 15.0, 0.1);
    player.command(
        Command::StartTrackRadio {
            seed: track_ref_of("a", 45),
        },
        2,
    );
    pump_while(&mut sink, "the station asked", || {
        asked(&bench, "/api/radio/track/a") == 1
    });
    player.command(Command::Seek { s: 20.0 }, 3);
    pump_while(&mut sink, "the seek landed", || {
        player.position().position_s > 20.1
    });
    gate.open();
    pump_while(&mut sink, "the radio of « a »", || sounds(&player, "a"));
    assert_eq!(keys(&player), ["a", "r1", "r2", "r3"]);
    player.shutdown();
}

/// The refill of a station (one row left) is the same shape: a list tapped
/// while it is asked plays at once and does not receive the station's rows.
#[test]
fn a_list_tapped_while_a_station_refills_plays_at_once_and_keeps_its_rows() {
    let dir = TempDir::new("latest-refill");
    let bench = station_bench(&dir);
    let gate = bench.hold("/api/radio/next");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a"]), 1);
    pump_while(&mut sink, "the refill asked", || {
        asked(&bench, "/api/radio/next") == 1
    });
    player.command(play_only(&["b", "c"]), 2);
    pump_while(&mut sink, "« b » heard during the refill", || {
        sounds(&player, "b")
    });
    gate.open();
    let _ = pump(&mut sink, 1.0);
    assert_eq!(keys(&player), ["b", "c"]);
    player.shutdown();
}

/// « Suivant », « Suivant », « Précédent » in a burst before anything sounded:
/// the row flown over by the first « Suivant » is the one asked last. Old code:
/// its abandoned load stayed the pending one, the second load « collapsed »
/// into it and nothing was ever opened.
#[test]
fn a_burst_that_comes_back_to_a_row_it_flew_over_opens_it() {
    let dir = TempDir::new("latest-burst-back");
    let bench = station_bench(&dir);
    let gate = bench.hold("a");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a", "b", "c"]), 1);
    pump_while(&mut sink, "« a » asked", || {
        asked(&bench, "/api/stream/a") == 1
    });
    player.command(Command::Next, 2);
    // The worker is in the burst guard's wait for « b »: its load is pending.
    pump_while(&mut sink, "« b » pending", || {
        player.lock().pending_load.as_deref() == Some("b")
    });
    player.command(Command::Next, 3);
    player.command(Command::Prev, 4);
    pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
    gate.open();
    player.shutdown();
}

/// « b » is on the device and « a » just began, its window's loudness still
/// being asked: « b » must be heard at ITS level, on the gapless handover. The
/// answer is what builds its voice, and no request is added.
///
/// Old code: the voice was built at once with no loudness, and the answer only
/// stored it for the next play.
#[test]
fn the_next_title_on_the_device_carries_the_loudness_that_lands_after_the_tap() {
    let dir = TempDir::new("latest-gains");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    let noise = Fixture::Noise45.write(dir.path());
    bench.track("a", &noise);
    bench.track("b", &tone);
    // 0 dB measured: « Moyenne » plays it 14 dB down, far from un-normalised.
    bench.gains("a", Some(0.0));
    bench.gains("b", Some(0.0));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mut audio = player.audio();
    audio.trim_silence = false;
    player.set_audio(audio.clone());
    let queue = || Command::PlayQueue {
        tracks: vec![track_ref_of("a", 45), track_ref_of("b", 3)],
        start: 0,
        context: None,
    };
    // First, « b » reaches the play cache (the warmer's file).
    player.command(queue(), 1);
    pump_while(&mut sink, "« b » on the device", || {
        player.engine.preloaded_id().as_deref() == Some("b")
    });
    let unlevelled = {
        player.command(Command::Next, 2);
        pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
        power_db(&pump(&mut sink, 0.5))
    };

    let gate = bench.hold("/api/gains");
    audio.normalization = Normalization::Medium;
    player.set_audio(audio);
    pump_while(&mut sink, "« b »'s own loudness asked", || {
        asked(&bench, "/api/gains") == 1
    });
    player.command(queue(), 3);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    let _ = pump(&mut sink, 0.5);
    gate.open();
    pump_while(&mut sink, "« b » ready with its loudness", || {
        player.engine.preloaded_id().as_deref() == Some("b")
            && player.engine.track_meta("b").loudness == Some(0.0)
    });
    // Past the 2 s grace, so nothing but the voice itself can carry the level.
    let _ = pump(&mut sink, 0.3);
    let streams = asked(&bench, "/api/stream/b");
    player.command(Command::Next, 4);
    pump_while(&mut sink, "« b » heard again", || sounds(&player, "b"));
    let levelled = power_db(&pump(&mut sink, 0.5));
    println!(
        "MEASURE « b » un-normalised {unlevelled:.1} dB, then {levelled:.1} dB; {} gains asked",
        asked(&bench, "/api/gains")
    );
    assert!(
        unlevelled - levelled > 6.0,
        "« b » played un-normalised: {levelled:.1} dB against {unlevelled:.1}"
    );
    assert_eq!(asked(&bench, "/api/stream/b"), streams, "no new stream");
    player.shutdown();
}

/// The same for the silence trim: « b », on the device, was just played and its
/// bounds are still being asked when it becomes the next title of « a ». Its
/// voice waits for them, and starts after its half second of silence.
///
/// Old code: the voice was built untrimmed at once, and heard from 0.
#[test]
fn the_next_title_on_the_device_carries_the_bounds_that_land_after_it() {
    let dir = TempDir::new("latest-edges");
    let bench = Bench::start();
    bench.track("a", &Fixture::Noise45.write(dir.path()));
    bench.track("b", &Fixture::Padded.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let trim = |on: bool| {
        let mut audio = player.audio();
        audio.trim_silence = on;
        player.set_audio(audio);
    };
    // The file's own length: bounds of another length are refused.
    let queue = |ids: &[(&str, u32)]| Command::PlayQueue {
        tracks: ids.iter().map(|(id, s)| track_ref_of(id, *s)).collect(),
        start: 0,
        context: None,
    };
    let (a, b) = (("a", 45), ("b", Fixture::Padded.seconds()));
    // « b » reaches the device with the trim off: its bounds are not asked.
    trim(false);
    player.command(queue(&[a, b]), 1);
    pump_while(&mut sink, "« b » on the device", || {
        player.engine.preloaded_id().as_deref() == Some("b")
    });
    trim(true);
    bench.edges("b", 0.5, 2.5, 5.5);
    let gate = bench.hold("/api/audio/edges/b");
    player.command(queue(&[b]), 2);
    pump_while(&mut sink, "« b »'s bounds asked", || {
        asked(&bench, "/api/audio/edges/b") == 1
    });
    player.command(queue(&[a, b]), 3);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    let _ = pump(&mut sink, 0.3);
    gate.open();
    pump_while(&mut sink, "« b » ready with its bounds", || {
        player.engine.preloaded_id().as_deref() == Some("b")
            && player.engine.track_meta("b").edges.is_some()
    });
    player.command(Command::Next, 4);
    pump_while(&mut sink, "« b » heard", || {
        player.engine.current_id().as_deref() == Some("b") && player.engine.position() > 0.0
    });
    let first = player.engine.position();
    println!("MEASURE « b » begins at {first:.2} s");
    assert!(first >= 0.5, "« b » played its silence, from {first:.2} s");
    assert_eq!(asked(&bench, "/api/audio/edges/b"), 1, "asked once");
    player.shutdown();
}

/// Bounds the server does not have (`ready: false`) are asked once per play of
/// a title, as the web does (`Player.svelte#primeEdgesAround`), and once more
/// for the next one when its file has come in since: the server measures only
/// what it has archived, and that download is what archives it.
///
/// Old code: a next title already on the device was asked twice within the same
/// second, at every start, for the same `ready: false`.
#[test]
fn a_miss_is_asked_again_only_when_the_file_came_in_since() {
    let dir = TempDir::new("latest-miss");
    let bench = Bench::start();
    bench.track("a", &Fixture::Noise45.write(dir.path()));
    bench.track("b", &Fixture::Padded.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mut audio = player.audio();
    audio.trim_silence = true;
    player.set_audio(audio);
    let queue = || Command::PlayQueue {
        tracks: vec![
            track_ref_of("a", 45),
            track_ref_of("b", Fixture::Padded.seconds()),
        ],
        start: 0,
        context: None,
    };
    let bounds = |id: &str| asked(&bench, &format!("/api/audio/edges/{id}"));
    let ready = || player.engine.preloaded_id().as_deref() == Some("b");

    // « b » is not on the device: a miss at the start, one more ask once its
    // file is in.
    player.command(queue(), 1);
    pump_while(&mut sink, "« b » ready", ready);
    println!("MEASURE first play: a {}, b {}", bounds("a"), bounds("b"));
    assert_eq!((bounds("a"), bounds("b")), (1, 2), "the file came in once");

    // Now it is: the miss is the answer, for its voice too.
    player.command(queue(), 2);
    pump_while(&mut sink, "the second play's bounds asked", || {
        bounds("b") >= 3
    });
    pump_while(&mut sink, "« b » ready again", ready);
    let _ = pump(&mut sink, 0.3);
    println!("MEASURE second play: a {}, b {}", bounds("a"), bounds("b"));
    assert_eq!(
        (bounds("a"), bounds("b")),
        (2, 3),
        "asked again for nothing"
    );

    // Moving inside the title is not another play of it.
    for (tap, at) in [(3, 20.0), (4, 10.0), (5, 30.0)] {
        player.command(Command::Seek { s: at }, tap);
        pump_while(&mut sink, "the seek heard", || {
            player.position().position_s > at + 0.05
                && player.engine.position() > at
                && player.engine.position() < at + 2.0
        });
        pump_while(&mut sink, "« b » still ready", ready);
        let _ = pump(&mut sink, 0.2);
    }
    println!(
        "MEASURE after 3 seeks: a {}, b {}",
        bounds("a"),
        bounds("b")
    );
    assert_eq!(
        (bounds("a"), bounds("b")),
        (2, 3),
        "a seek asked the bounds"
    );

    // The next play may: measured since, « b » has them.
    bench.edges("b", 0.5, 2.5, 5.5);
    player.command(queue(), 6);
    pump_while(&mut sink, "« b » ready with its bounds", || {
        ready() && player.engine.track_meta("b").edges.is_some()
    });
    player.shutdown();
}

/// The wait is bounded by the title being heard, never by the answer: with the
/// loudness never answered, « b » (on the device) is ready while « a » ends
/// ([`crate::player::PRELOAD_HOLD_S`]) and takes over with no request.
#[test]
fn an_answer_that_never_comes_does_not_hold_the_handover() {
    let dir = TempDir::new("latest-hold");
    let bench = Bench::start();
    bench.track("a", &Fixture::Tone440.write(dir.path()));
    bench.track("b", &Fixture::Tone610.write(dir.path()));
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let queue = || Command::PlayQueue {
        tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
        start: 0,
        context: None,
    };
    player.command(queue(), 1);
    pump_while(&mut sink, "« b » on the device", || sounds(&player, "b"));
    let gate = bench.hold("/api/gains");
    let mut audio = player.audio();
    audio.normalization = Normalization::Medium;
    player.set_audio(audio);
    let streams = asked(&bench, "/api/stream/b");
    player.command(queue(), 2);
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    pump_while(&mut sink, "« b » ready during « a »", || {
        player.engine.preloaded_id().as_deref() == Some("b")
    });
    pump_while(&mut sink, "« b » heard after « a »", || {
        sounds(&player, "b")
    });
    assert_eq!(asked(&bench, "/api/stream/b"), streams, "no new stream");
    gate.open();
    player.shutdown();
}

/// A start whose titles the SCREEN asks (a mood, a station, a shared video): its
/// answer is one of these, presented with the choice taken at the tap.
/// Old code: a plain `PlayQueue`, which replaced the title tapped since.
#[test]
fn a_screens_late_answer_never_replaces_a_later_choice() {
    let dir = TempDir::new("latest-ticket");
    let bench = station_bench(&dir);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");

    let first = player.choose();
    let second = player.choose();
    assert!(!player.choice_stands(first, true) && player.choice_stands(second, false));
    assert_eq!(player.command_chosen(play(&["r1"]), 1, first), None);
    let standing = player
        .command_chosen(play(&["a", "c"]), 2, second)
        .expect("the last tap plays");
    pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
    // What goes with it still follows it (« Lire à 12:05 »'s seek).
    assert!(player.choice_stands(standing, false));

    let late = player.choose();
    let follows = player.current_choice();
    player.command(play_only(&["b", "c"]), 3);
    pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
    assert_eq!(player.command_chosen(play(&["r1", "r2"]), 4, late), None);
    assert_eq!(player.command_chosen(Command::Next, 5, follows), None);
    let _ = pump(&mut sink, 0.5);
    assert_eq!(keys(&player), ["b", "c"]);
    assert_eq!(player.engine.current_id().as_deref(), Some("b"));
    player.shutdown();
}

/// Paused while the screen's answer is awaited: the queue comes, silent, and
/// « Lecture » plays it; the button tapped again lifts the pause instead.
#[test]
fn a_pause_while_a_screen_asks_is_not_followed_by_music() {
    for again in [false, true] {
        let dir = TempDir::new("latest-ticket-pause");
        let bench = station_bench(&dir);
        let player = player_for(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        player.command(play_only(&["b", "c"]), 1);
        pump_while(&mut sink, "« b » heard", || sounds(&player, "b"));
        let choice = player.choose();
        player.command(Command::Pause, 2);
        let _ = pump(&mut sink, 0.5);
        if again {
            assert!(player.choice_stands(choice, true));
        }
        assert!(
            player
                .command_chosen(play_only(&["a", "c"]), 3, choice)
                .is_some()
        );
        if !again {
            let heard = power_db(&pump(&mut sink, 1.5));
            assert!(heard < -80.0, "music after the pause, {heard:.1} dB");
            assert!(!player.lock().state.playing());
            assert_eq!(keys(&player), ["a", "c"]);
            player.command(Command::Play, 4);
        }
        pump_while(&mut sink, "« a » heard", || sounds(&player, "a"));
        player.shutdown();
    }
}
