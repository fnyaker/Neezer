//! « Ne lire que les titres téléchargés » (`offline.onlyDownloaded`, on by
//! default) — `webapp/src/lib/playfilter.js`, ported to `Player::command`.
//!
//! Before this, NOTHING read the setting (downloads audit, 2026-12-04): an
//! offline tap on an album queued every title, and the player walked through
//! « serveur injoignable » one row after another. Each test below fails on that
//! code: the queue kept every row, and no toast said why.

use std::sync::Mutex;

use super::*;
use crate::player::{Command, Sink, Snapshot};

#[derive(Default)]
struct Faults(Mutex<Vec<String>>);

impl Sink for Faults {
    fn on_snapshot(&self, _snapshot: Snapshot) {}
    fn on_queue_changed(&self, _version: u64) {}
    fn on_fault(&self, cause: String) {
        self.0.lock().unwrap().push(cause);
    }
}

/// « b » is in the play cache: the one title this device can play offline.
fn cache_b(core: &Core) {
    let play = core.cache().play_cache();
    let track = nz_model::TrackId::new("b");
    let partial = play
        .reserve(&track, nz_api::Quality::Opus320)
        .expect("a reservation");
    std::fs::write(&partial, vec![0u8; 4096]).expect("the bytes");
    play.complete(&track, nz_api::Quality::Opus320, 4096)
        .expect("published");
}

fn queue(ids: &[&str], start: u32) -> Command {
    Command::PlayQueue {
        tracks: ids.iter().map(|id| track_ref_of(id, 3)).collect(),
        start,
        context: None,
    }
}

#[test]
fn offline_a_play_queues_only_what_the_device_holds() {
    let dir = TempDir::new("offline-only");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let faults = Arc::new(Faults::default());
    player.subscribe(faults.clone());
    cache_b(&core);
    offline(&core);

    // The tapped row (« c ») cannot play here: the queue is « b » alone, and
    // the toast says what happened (the web's wording).
    player.command(queue(&["a", "b", "c"], 2), 1);
    let snapshot = player.snapshot();
    println!(
        "offline queue: len={} current={:?}",
        snapshot.len,
        snapshot.current.as_ref().map(|c| &c.id)
    );
    assert_eq!(snapshot.len, 1, "only the title on the device is queued");
    assert_eq!(snapshot.current.map(|c| c.id).as_deref(), Some("b"));
    assert_eq!(
        faults.0.lock().unwrap().as_slice(),
        ["Hors-ligne : lecture des 1 titre(s) disponibles"]
    );

    // Nothing playable: the queue is left as it was, and the person is told.
    player.command(queue(&["x", "y"], 0), 2);
    assert_eq!(player.snapshot().len, 1, "an empty result replaces nothing");
    assert_eq!(
        faults.0.lock().unwrap().last().map(String::as_str),
        Some("Aucun titre disponible hors-ligne")
    );

    // « Lecture aléatoire » goes through the same filter.
    player.command(
        Command::ShufflePlay {
            tracks: vec![track_ref_of("a", 3), track_ref_of("b", 3)],
            context: None,
        },
        3,
    );
    assert_eq!(player.snapshot().len, 1);
    player.shutdown();
}

#[test]
fn online_or_with_the_setting_off_every_title_is_queued() {
    let dir = TempDir::new("offline-only-off");
    let bench = Bench::start();
    let (core, player) = core_and_player(&dir, bench.base());
    let faults = Arc::new(Faults::default());
    player.subscribe(faults.clone());
    cache_b(&core);

    // Online: streaming works, nothing is filtered.
    player.command(queue(&["a", "b", "c"], 0), 1);
    assert_eq!(player.snapshot().len, 3);

    // Offline but the person turned the setting off: everything is queued.
    core.cache()
        .kv()
        .set("offline.onlyDownloaded", &false)
        .expect("the setting");
    offline(&core);
    player.command(queue(&["d", "e"], 1), 2);
    assert_eq!(player.snapshot().len, 2);
    // No toast from the FILTER. The engine's own « serveur injoignable » is
    // legitimate here (« d » is queued, offline, and its stream fails) and lands
    // whenever the playback thread gets there: asserting "no toast at all" was a
    // race the CI lost once (PR #509, run 47554316306).
    let faults = faults.0.lock().unwrap();
    assert!(
        !faults.iter().any(|cause| is_filter_toast(cause)),
        "no filter toast: {:?}",
        *faults
    );
    drop(faults);
    player.shutdown();
}

/// The two sentences `Player::command`'s offline filter says (the web's wording).
fn is_filter_toast(cause: &str) -> bool {
    cause.starts_with("Hors-ligne :") || cause == "Aucun titre disponible hors-ligne"
}
