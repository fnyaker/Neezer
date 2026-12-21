//! A playlist shared by link, through the phone's own player (`public.rs`):
//! the queue is the page's streamable rows, the sound is the page's chain
//! (its normalisation level, its volume, the limiter — none of the person's
//! settings), a refusal stops in the page's words, and nothing of the
//! library's is asked, reported or written.

use super::*;
use crate::lists::Row;
use crate::player::public::{self, PublicChoices};
use crate::player::{Command, Normalization, PlayState};
use crate::playlist::{SharedData, SharedHeader, SharedRow};

const TOKEN: &str = "BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk";

fn shared_row(mid: &str, seconds: u32, streamable: bool, gain: Option<f64>) -> SharedRow {
    let mut row = Row::test_row(mid.parse().unwrap_or(1), &format!("Titre {mid}"));
    row.duration_s = seconds;
    SharedRow {
        row,
        mid: Some(mid.to_owned()),
        streamable,
        stream_path: None,
        gain,
    }
}

fn page(rows: Vec<SharedRow>) -> SharedData {
    SharedData {
        header: SharedHeader {
            title: "Nuits d’été".to_owned(),
            nb_tracks: rows.len() as u32,
            ..SharedHeader::default()
        },
        rows,
        token: TOKEN.to_owned(),
        download: true,
    }
}

/// Every request the bench took, without the sign-in.
fn sent(bench: &Bench) -> Vec<String> {
    bench
        .recorded()
        .iter()
        .filter(|request| !matches!(request.target(), "/api/version" | "/api/login" | "/api/me"))
        .map(Recorded::line)
        .collect()
}

/// « Lire » on a page whose titles have a loudness of −6.2 dB: the title plays
/// −(−6.2 + 18.4) + 8 = −4.2 dB at « Élevée » (the page's default, whatever the
/// person's own setting), 0 dB once the page's level is « Désactivée », at the
/// page's volume and not the person's — the same numbers as `loudness.js`.
/// And the only request is the title's capability stream.
#[test]
fn a_shared_title_plays_at_the_pages_level_and_asks_nothing_else() {
    let dir = TempDir::new("shared-level");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    bench.track("3000000", &tone);
    bench.track("3000001", &tone);
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    // The person's own choices, which the page must NOT inherit: a low volume
    // and no normalisation.
    player.command(Command::SetVolume { v: 0.25 }, 1);
    assert_eq!(player.audio().normalization, Normalization::Off);
    assert_eq!(player.shared_choices(), PublicChoices::default());

    let page = page(vec![
        shared_row("3000000", 3, true, Some(-6.2)),
        shared_row("3000001", 3, true, Some(-6.2)),
    ]);
    assert!(player.play_shared(&page, None, false, 2));
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.3);
    let snapshot = player.snapshot();
    assert_eq!(
        snapshot.volume, 1.0,
        "the page's volume, not the person's 0.25"
    );
    let high = pump(&mut sink, 0.8);

    player.set_shared_choices(PublicChoices {
        level: Normalization::Off,
        ..player.shared_choices()
    });
    let _ = pump(&mut sink, 0.1);
    let off = pump(&mut sink, 0.8);
    let delta_db = 20.0 * (rms(&high) / rms(&off)).log10();
    println!(
        "MEASURE shared level: high {:.5} off {:.5} delta {delta_db:.2} dB",
        rms(&high),
        rms(&off)
    );
    // −4.2 dB, plus the limiter's static +0.285 dB make-up that any active
    // normalisation puts last (the web's DynamicsCompressor, `audio.rs`).
    assert!(
        (-4.6..=-3.5).contains(&delta_db),
        "« Élevée » moved a −6.2 dB title by {delta_db:.2} dB, the page's −4.2"
    );
    // The person's own volume is untouched by the page.
    assert!((player.snapshot().volume - 1.0).abs() < 1e-6);

    let lines = sent(&bench);
    assert_eq!(
        lines,
        vec![format!(
            "GET /api/shared/playlist/{TOKEN}/stream/3000000?q=OPUS_128"
        )],
        "the title's stream and nothing else: no gain, bounds, head, probe, \
         archive, listen, or preload of the next row"
    );
    player.shutdown();
}

/// The queue is the page's streamable rows, in its order; a tap on a row
/// starts THAT row (an unarchived one above it shifts nothing); « Mélanger »
/// plays all of them shuffled; the context names the page by a hash; the
/// queue is never written to the device; a token no server mints is refused.
#[test]
fn the_queue_is_the_pages_streamable_rows_and_is_never_written() {
    let dir = TempDir::new("shared-queue");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let page = page(vec![
        shared_row("3000000", 200, true, None),
        shared_row("3000001", 200, false, None),
        shared_row("3000002", 200, true, Some(-3.0)),
        shared_row("3000003", 200, true, None),
    ]);

    assert!(player.play_shared(&page, Some(2), false, 1));
    let snapshot = wait_state(&player, 5.0, |snapshot| snapshot.len == 3);
    assert_eq!(
        snapshot.index,
        Some(1),
        "row 2 of the page is row 1 of the queue"
    );
    assert_eq!(snapshot.context_kind.as_deref(), Some(public::KIND));
    assert_eq!(snapshot.context_id, Some(public::context_id(TOKEN)));
    assert_eq!(player.shared_context(), Some(public::context_id(TOKEN)));
    let rows = player.queue_rows();
    let ids: Vec<&str> = rows.iter().map(|row| row.id.as_str()).collect();
    assert_eq!(ids, ["shared_3000000", "shared_3000002", "shared_3000003"]);
    assert!(
        rows.iter()
            .all(|row| row.album_id.is_none() && row.cover.is_none())
    );

    // « Mélanger »: every streamable row, shuffled, from the first.
    assert!(player.play_shared(&page, None, true, 2));
    let snapshot = wait_state(&player, 5.0, |snapshot| snapshot.shuffle);
    assert_eq!(snapshot.len, 3);
    let mut shuffled: Vec<String> = player.queue_rows().into_iter().map(|row| row.id).collect();
    shuffled.sort();
    assert_eq!(
        shuffled,
        ["shared_3000000", "shared_3000002", "shared_3000003"]
    );

    // A token no server mints: nothing changes, nothing is asked.
    let before = bench.requests();
    let mut forged = page.clone();
    forged.token = "../../api/me".to_owned();
    assert!(!player.play_shared(&forged, None, false, 3));
    assert_eq!(player.shared_context(), Some(public::context_id(TOKEN)));
    // Nothing playable: nothing changes either.
    let mut cold = page.clone();
    for row in &mut cold.rows {
        row.streamable = false;
    }
    assert!(!player.play_shared(&cold, None, false, 4));
    assert_eq!(bench.requests(), before);
    // Never written, not even by the quit's own save: the device's restore
    // point stays the person's own queue.
    player.shutdown();
    assert!(
        crate::player::Store::new(core.cache())
            .load_queue()
            .is_none(),
        "a shared page's queue reached the database"
    );
}

/// The page's choices are its own and survive a restart (`publicchain.js`'s
/// `neezer.public.*`): the volume bar moved while a shared title plays is the
/// page's, not the person's.
#[test]
fn the_pages_choices_are_kept_apart_and_persist() {
    let dir = TempDir::new("shared-choices");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    bench.track("3000000", &tone);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let page = page(vec![shared_row("3000000", 3, true, None)]);
    assert!(player.play_shared(&page, None, false, 1));
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.1);

    player.command(Command::SetVolume { v: 0.4 }, 2);
    player.command(Command::ToggleMute, 3);
    let choices = player.shared_choices();
    assert!((choices.volume - 0.4).abs() < 1e-6);
    assert!(choices.muted);
    let snapshot = player.snapshot();
    assert!(snapshot.muted && (snapshot.volume - 0.4).abs() < 1e-6);
    // Muted is silence, through the page's volume stage.
    let _ = pump(&mut sink, 0.1);
    let muted = pump(&mut sink, 0.3);
    assert!(peak(&muted) < 1e-4, "muted, peak {}", peak(&muted));
    player.set_shared_choices(PublicChoices {
        level: Normalization::Medium,
        ..player.shared_choices()
    });
    // Written by the worker: waited on the store, never a clock.
    let stored = wait_for(5.0, || {
        let stored = PublicChoices::load(&core.cache().kv());
        (stored.level == Normalization::Medium).then_some(stored)
    });
    assert!(stored.muted && (stored.volume - 0.4).abs() < 1e-6);
    player.shutdown();
}

/// A refusal stops the title where it was, in the page's words, with
/// « Réessayer » when it can help (`failureText`): a 429 says how long, the
/// queue does NOT skip, and the library's recovery (a probe, a retry ladder)
/// is never asked. « Réessayer » then plays it.
#[test]
fn a_refusal_stops_in_the_pages_words_and_retry_plays() {
    let dir = TempDir::new("shared-refusal");
    let bench = Bench::start();
    let tone = Fixture::Tone440.write(dir.path());
    bench.track("3000000", &tone);
    bench.track("3000001", &tone);
    bench.refuse("3000000", "429");
    let player = player_for(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    let page = page(vec![
        shared_row("3000000", 3, true, None),
        shared_row("3000001", 3, true, None),
    ]);
    assert!(player.play_shared(&page, None, false, 1));
    let snapshot = pump_until(&mut sink, &player, 10.0, |snapshot| {
        snapshot.state == PlayState::Paused && snapshot.error.is_some()
    });
    let failure = player.shared_failure().expect("the cause");
    assert_eq!(
        failure.text,
        "Trop de demandes depuis cette connexion. Réessayez dans 3 min."
    );
    assert!(failure.retry);
    assert_eq!(snapshot.error.as_deref(), Some(failure.text.as_str()));
    assert_eq!(snapshot.index, Some(0), "no skip");
    let asked = sent(&bench);
    assert_eq!(asked.len(), 1, "one ask, no retry, no probe: {asked:?}");

    bench.admit("3000000");
    player.retry_shared(2);
    let _ = pump_until_audio(&mut sink, &player, 30.0, 0.3);
    assert!(player.shared_failure().is_none());
    assert_eq!(player.snapshot().index, Some(0));
    player.shutdown();
}

fn wait_for<T>(seconds: f64, mut probe: impl FnMut() -> Option<T>) -> T {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    loop {
        if let Some(value) = probe() {
            return value;
        }
        assert!(Instant::now() < deadline, "never happened");
        thread::sleep(Duration::from_millis(10));
    }
}

fn rms(frames: &[f32]) -> f64 {
    if frames.is_empty() {
        return 0.0;
    }
    let sum: f64 = frames
        .iter()
        .map(|sample| f64::from(*sample) * f64::from(*sample))
        .sum();
    (sum / frames.len() as f64).sqrt()
}
