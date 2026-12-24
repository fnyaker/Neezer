//! Hors ligne: the downloads per playlist/album/show/track, what the device
//! holds, its storage use and the "only downloaded" filter (lot MB15).
//!
//! This module is the PHONE's half of the downloads. The queue, the store, the
//! retry rules and the causes are `nz-offline`'s (SC4, extracted from desktop
//! D13) and this file never second-guesses them: it starts that one worker over
//! the core's cache, hands it the titles a context holds, and turns what it
//! publishes into the values a screen draws. The one behaviour that is genuinely
//! the phone's is [`LinkMeter`](crate::offline::rate::LinkMeter): feeding
//! `nz-api`'s Bulk cap from a throughput nobody else measures here.
//!
//! Four rules, each with the mechanism that keeps it:
//!
//! - **Rule 1 — what the person does now comes first.** Queuing a set reads the
//!   set's own page on `Lane::User` (tagged `offline`), then everything it
//!   fetches is `Lane::Bulk` (tagged `downloads`): one in flight, 1 s of quiet,
//!   `X-NS-Background: 1`, and a body paced at 25 % of the playing stream's
//!   measured throughput. There is no second throttle here, on purpose.
//! - **Rule 2 — long work says so, and resumes.** `add_set` returns at once with
//!   the set's optimistic row; `nz-bulk` does the transfers; every change is
//!   pushed to the Kotlin listener with n of m and the CAUSE of each failure, and
//!   the queue is SQLite rows, so a kill resumes where it stopped instead of
//!   starting over.
//! - **Rule 3 — a failure is never a verdict.** The worker keeps a dead link and
//!   a `503 Retry-After` as "later" and the row stays pending; only the server's
//!   own classification, a `4xx` or a full disk marks a row failed, with its
//!   cause.
//! - **Nothing deletes archived audio**: a download lives in `filesDir` under
//!   `nz-cache`'s own table and only the person removes one (or its set).
//!
//! ## Attaching (why an FFI object is not enough)
//!
//! `NzCore::offline()` answers an `OfflineApi` that MB0 declared as a unit
//! struct, so it cannot carry `Arc<Core>` the way `PlayerApi::open(core)` does.
//! The Kotlin side therefore calls `offlineAttach(core)` once (`:feature:offline`'s
//! `OfflineCore`), which binds this module's ONE service for the process
//! ([`attach`]). Every FFI method answers `NzError::Unsupported { feature:
//! "offline:attach" }` before that, which is a cause a screen prints rather than
//! a panic.

mod keep;
mod rate;
mod sets;
#[cfg(test)]
mod tests;
mod view;

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use nz_api::Quality;
use tracing::{debug, info, warn};

use crate::core::{Core, CoreError};

pub use rate::LinkMeter;
pub use sets::{EPISODE_PAGE, known_kind, split_context};
pub use view::{
    DownloadRow, Labels, OfflineSettingsView, OfflineState, QueuedSet, RunningTitle, SetRow,
    StorageView, TrackLabel,
};

/// What this module's own reads are counted under (`nz-api`'s per-tag totals).
pub const TAG_OFFLINE: &str = "offline";
/// What the download bodies are counted under: the acceptance's own number.
pub const TAG_DOWNLOAD: &str = "downloads";

/// The contexts this device has queued (`Vec<String>` in `nz-cache`'s `kv`).
pub const KEY_SETS: &str = "offline.sets";
/// One set's titles, under `offline.set.<kind>:<id>`: one statement per set.
pub const KEY_SET_PREFIX: &str = "offline.set.";
/// One set's row aliases, under `offline.alias.<kind>:<id>`: `[stream id, row
/// id]` pairs for the titles whose row UUID differs from their stream id. Its
/// own key (not a field of the labels) so a store written by an older build
/// reads unchanged: a missing blob is an empty list.
pub const KEY_ALIAS_PREFIX: &str = "offline.alias.";

/// `offline.preferServerQuality`: a downloaded copy BELOW the rung the player
/// wants is skipped for the server's (when it is reachable). Off by default: the
/// copy plays, which is what a download is for. A device setting.
pub const KEY_PREFER_SERVER_QUALITY: &str = "offline.preferServerQuality";

/// The idle loop's period: a download that finishes is reported within a second,
/// and an idle app costs one integer comparison every two (the same trade
/// `nz-offline`'s own worker makes).
const IDLE_POLL: Duration = Duration::from_secs(2);
/// While a download runs: one sample a second is what the link's meter needs.
const BUSY_POLL: Duration = Duration::from_secs(1);

/// Milliseconds since the epoch, for a row's order.
pub(crate) fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_millis() as i64)
        .unwrap_or(0)
}

/// Who hears about the downloads. `nz-ffi` implements this over
/// `OfflineListener`; the worker holds no lock while calling it, and the Kotlin
/// side hands the value to a Flow and returns at once.
pub trait ProgressSink: Send + Sync {
    fn progress(&self, state: &OfflineState);
    /// One title gave up: `key` is its stream id, `cause` is French.
    fn failure(&self, key: &str, cause: &str);
}

struct Inner {
    core: Arc<Core>,
    worker: nz_offline::Offline,
    listeners: Mutex<Vec<Arc<dyn ProgressSink>>>,
    /// One set's titles, by context. Kept in memory so the list, the failures'
    /// titles and the single-track rows never read SQLite on a frame.
    labels: Mutex<HashMap<String, QueuedSet>>,
    /// One set's `(stream id, row id)` pairs, by context: what lets a list row
    /// keyed by its UUID say « téléchargé » for a title stored by stream id.
    aliases: Mutex<HashMap<String, Vec<(String, String)>>>,
    /// One set's loudness, by context (`keep.rs`).
    gains: Mutex<keep::KeptGains>,
    /// The sleeves of titles taken back, for `nz-keep` to give up.
    released: Mutex<HashSet<String>>,
    /// `nz-keep` sleeps here.
    keep_bell: Doorbell,
    keep_stop: nz_offline::Stop,
    keeper: Mutex<Option<std::thread::JoinHandle<()>>>,
    /// Bumped each time the device's kept set changed (a download landed or
    /// went): the Kotlin side re-reads the rows it shows when it moves.
    downloaded_version: AtomicU64,
    /// The pointer of the `Api` the worker was last configured with: a login
    /// rebuilds the client, and a queued download must follow it.
    configured: Mutex<Option<usize>>,
    /// The runtime the downloader drives its futures on, kept from the first
    /// async entry point (`offlineAttach`): the loop thread re-points the
    /// worker at a rebuilt client (a logout, another server) with it, instead
    /// of waiting for the next screen to call in.
    runtime: Mutex<Option<tokio::runtime::Handle>>,
    meter: Mutex<LinkMeter>,
    /// The last rate handed to `nz-api` (bytes per second), for `Débit` in the
    /// diagnostic log and for the acceptance's own number.
    cap: Mutex<Option<u64>>,
    stop: AtomicBool,
    /// The loop sleeps here and every request rings it, so a click never waits
    /// for the next poll.
    bell: Doorbell,
    thread: Mutex<Option<std::thread::JoinHandle<()>>>,
}

/// The process's offline service: one worker, its labels, and the meter that
/// makes it yield.
pub struct Offline {
    inner: Arc<Inner>,
}

static SERVICE: OnceLock<Arc<Offline>> = OnceLock::new();

/// Bind the process's offline service to `core`, once.
///
/// Idempotent on purpose: `:bridge` and the settings section both reach it, and
/// the second call must not start a second `nz-bulk` (two workers over one
/// queue would both fetch the same row).
pub fn attach(core: &Arc<Core>) -> Arc<Offline> {
    Arc::clone(SERVICE.get_or_init(|| Offline::start(Arc::clone(core))))
}

/// The service, when [`attach`] has run.
pub fn get() -> Option<Arc<Offline>> {
    SERVICE.get().cloned()
}

/// A setting the worker keeps in memory, written through
/// `Core::set_local_setting` (Réglages, a remote) rather than through this
/// service: the worker follows it.
///
/// Réglages wrote `offline.onlyDownloaded`, `offline.quality` and `cache.limit`
/// straight to `kv` (downloads audit, 2026-12-04). The worker's own copy, read
/// once at start, stayed old: the Downloads page showed the old value, the next
/// download used the old quality, and the worker's next `SaveSettings` wrote the
/// old values back over the person's choice.
pub(crate) fn follow_setting(key: &str, value: &serde_json::Value) {
    if let Some(service) = get() {
        service.follow(key, value);
    }
}

/// Stop the process's worker and join it (worker rule 5: the loop borrows the
/// tokio runtime with `Handle::block_on`, so it must be joined before the
/// runtime is dropped — D13's pitfall).
pub fn shutdown() {
    if let Some(service) = SERVICE.get() {
        service.shutdown();
    }
}

/// Re-points the worker at the fetcher LN13 wraps, once the LAN node exists.
///
/// Called by `nz_core::lan::LanCore::start`, from a runtime context (every FFI
/// `async fn` is): `configure` needs a `Handle` for the downloader's lanes, and a
/// caller outside one leaves the worker as it is rather than panicking on
/// Kotlin's main thread.
pub fn reconfigure() {
    let Some(service) = get() else {
        return;
    };
    if tokio::runtime::Handle::try_current().is_err() && lock(&service.inner.runtime).is_none() {
        return;
    }
    *lock(&service.inner.configured) = None;
    service.configure();
}

impl Offline {
    /// Start a service over `core`'s cache. Public so a test owns its own (the
    /// process's one is [`attach`]'s).
    pub fn start(core: Arc<Core>) -> Arc<Offline> {
        let worker = nz_offline::Offline::start(core.cache().clone());
        let labels = load_labels(core.cache());
        let aliases = load_aliases(core.cache(), labels.keys());
        let gains = keep::load_gains(core.cache(), labels.keys());
        let labels = Mutex::new(labels);
        let inner = Arc::new(Inner {
            core,
            worker,
            listeners: Mutex::new(Vec::new()),
            labels,
            aliases: Mutex::new(aliases),
            gains: Mutex::new(gains),
            released: Mutex::default(),
            keep_bell: Doorbell::default(),
            keep_stop: nz_offline::Stop::new(),
            keeper: Mutex::new(None),
            downloaded_version: AtomicU64::new(0),
            configured: Mutex::new(None),
            runtime: Mutex::new(tokio::runtime::Handle::try_current().ok()),
            meter: Mutex::new(LinkMeter::new()),
            cap: Mutex::new(None),
            stop: AtomicBool::new(false),
            bell: Doorbell::default(),
            thread: Mutex::new(None),
        });
        let offline = Arc::new(Offline {
            inner: Arc::clone(&inner),
        });
        // Pointed at the session's client at once, link or not: the worker reads
        // the disk with no network (a cold start offline lists and plays what
        // is downloaded) and resumes by itself when the link comes back.
        offline.configure();
        // What the store already holds marks the lists from the first frame,
        // not from the loop's first tick two seconds later.
        offline.sync_kept();
        keep::publish(&inner);
        let kept = Arc::clone(&inner);
        match std::thread::Builder::new()
            .name("nz-keep".to_owned())
            .spawn(move || keep::run(&kept))
        {
            Ok(thread) => *lock(&inner.keeper) = Some(thread),
            Err(error) => warn!(%error, "the downloads' sleeves are not kept"),
        }
        let looped = Arc::clone(&inner);
        let spawned = std::thread::Builder::new()
            .name("nz-offline".to_owned())
            .spawn(move || supervise(looped));
        match spawned {
            Ok(thread) => *lock(&inner.thread) = Some(thread),
            Err(error) => warn!(%error, "le guetteur hors ligne n'a pas démarré"),
        }
        offline
    }

    pub fn core(&self) -> &Arc<Core> {
        &self.inner.core
    }

    /// The `nz-offline` worker itself, for nz-lan's playlist download (LN13):
    /// « Télécharger » on « Sur vos appareils » queues jobs in the same queue the
    /// downloads screen draws.
    pub fn worker(&self) -> &nz_offline::Offline {
        &self.inner.worker
    }

    /// Stop the loop, join it, then stop `nz-bulk` and join it. Idempotent.
    pub fn shutdown(&self) {
        self.inner.stop.store(true, Ordering::Release);
        self.inner.keep_stop.set();
        self.inner.keep_bell.ring();
        self.wake();
        let keeper = lock(&self.inner.keeper).take();
        if let Some(thread) = keeper {
            let _ = thread.join();
        }
        let thread = lock(&self.inner.thread).take();
        if let Some(thread) = thread {
            let _ = thread.join();
        }
        self.inner.worker.shutdown();
    }

    fn wake(&self) {
        self.inner.bell.ring();
    }

    /// Point the worker at the session's client, when it changed.
    ///
    /// Called from every async entry point (the only place a runtime handle
    /// exists — `nz-bulk` drives its futures with `Handle::block_on`). A login
    /// rebuilds the `Api`, so the pointer is what decides, not a flag.
    ///
    /// The client is taken WITHOUT the offline gate (`api_snapshot`): with no
    /// link the worker still needs it for the owner and the store — it lists
    /// and serves what is on the disk — and the client's own online flag (set
    /// by `set_network`) is what tells the worker when it may fetch again.
    fn configure(&self) {
        let Some(api) = self.inner.core.api_snapshot() else {
            return;
        };
        let pointer = Arc::as_ptr(&api) as usize;
        {
            let configured = lock(&self.inner.configured);
            if *configured == Some(pointer) {
                return;
            }
        }
        let handle = {
            let mut runtime = lock(&self.inner.runtime);
            if let Ok(current) = tokio::runtime::Handle::try_current() {
                *runtime = Some(current);
            }
            runtime.clone()
        };
        let Some(handle) = handle else {
            return;
        };
        // The download bodies count under their own tag: the link meter reads
        // `TAG_NONE` only, so a download can never inflate the rate it is
        // throttled by (rule 1).
        let tagged = Arc::new(api.with_tag(TAG_DOWNLOAD));
        let plain: Arc<dyn nz_offline::Downloader> =
            Arc::new(nz_offline::ApiDownloader::new(tagged, handle));
        // LN13: a peer is asked before the server once the LAN node exists, and
        // its fetcher is `Bulk` on the SAME gates this worker already obeys
        // (docs/agents/lan-nodes.md, *Downloads and playlists*).
        let downloader = crate::lan::peer_downloader(Arc::clone(&plain)).unwrap_or(plain);
        self.inner
            .worker
            .configure_with(Arc::clone(&api), downloader);
        *lock(&self.inner.configured) = Some(pointer);
        debug!("worker hors ligne configuré");
    }

    // --- what a screen reads ------------------------------------------------

    /// The whole state, as one value: the sets, the settings, the storage and
    /// the worker's own sentence.
    pub fn state(&self) -> OfflineState {
        let snapshot = self.inner.worker.snapshot();
        let labels = self.labels();
        // One sentence per failed title, by its stream id: a set's causes are
        // the failures of ITS members as the store links them (`set_work`), so
        // a set queued by another surface (a LAN playlist, an older build) with
        // no labels here still shows its causes and its « Réessayer ».
        let by_track = label_index(&labels);
        let sentences: HashMap<&str, String> = snapshot
            .failures
            .iter()
            .map(|failure| {
                let label = by_track.get(failure.track.as_str()).copied();
                (failure.track.as_str(), failure_sentence_of(failure, label))
            })
            .collect();
        let mut sets: Vec<SetRow> = snapshot
            .sets
            .iter()
            .map(|set| {
                let context = format!("{}:{}", set.kind, set.ident);
                let work = snapshot.set_work.get(&context);
                let causes = work
                    .map(|work| {
                        work.failed
                            .iter()
                            .map(|track| {
                                sentences.get(track.as_str()).cloned().unwrap_or_else(|| {
                                    format!("{} — cause inconnue", track.as_str())
                                })
                            })
                            .collect::<Vec<_>>()
                    })
                    .unwrap_or_default();
                SetRow {
                    context,
                    kind: set.kind.clone(),
                    id: set.ident.clone(),
                    title: set.title.clone(),
                    done: set.done as u32,
                    total: set.tracks as u32,
                    failed: causes.len() as u32,
                    // Still to fetch: a queued or written row. `done < tracks`
                    // said « running » for ever once a title had FAILED, which
                    // hid the button's « Réessayer » and kept the process alive.
                    running: work.is_some_and(|work| work.pending > 0),
                    paused: self.inner.worker.paused(),
                    failures: causes,
                }
            })
            .collect();
        // A set the worker has not refreshed yet (a click one frame ago) is
        // drawn from its optimistic row instead of vanishing (rule 4).
        let owner = self.owner().unwrap_or_default();
        for (context, queued) in &labels {
            // Another account's set is not this one's download, and it said
            // « en cours » for ever: nobody fetches it.
            if queued.owner != owner {
                continue;
            }
            if sets.iter().any(|set| &set.context == context) {
                continue;
            }
            if let Some((kind, id)) = sets::split_context(context) {
                sets.push(SetRow {
                    context: context.clone(),
                    kind: kind.to_owned(),
                    id: id.to_owned(),
                    title: queued.title.clone(),
                    done: 0,
                    total: queued.tracks.len() as u32,
                    failed: 0,
                    running: true,
                    paused: self.inner.worker.paused(),
                    failures: Vec::new(),
                });
            }
        }
        sets.sort_by(|a, b| a.context.cmp(&b.context));
        OfflineState {
            version: snapshot.version,
            state: snapshot.state.label().to_owned(),
            paused: self.inner.worker.paused(),
            sets,
            settings: self.settings(),
            storage: StorageView {
                downloads_bytes: snapshot.progress.bytes.max(0) as u64,
                cache_bytes: snapshot.play_cache_bytes.max(0) as u64,
                covers_bytes: snapshot.covers_bytes.max(0) as u64,
                tracks: snapshot.progress.done as u32,
                free_bytes: 0,
            },
            note: snapshot.note.clone(),
            downloaded: Arc::clone(&snapshot.downloaded),
            downloaded_version: self.inner.downloaded_version.load(Ordering::Acquire),
            running: snapshot.running.as_ref().map(|running| RunningTitle {
                key: running.track.clone(),
                title: find_label(&labels, &running.track)
                    .map(|label| label.title.clone())
                    .filter(|title| !title.is_empty())
                    .unwrap_or_else(|| running.title.clone()),
                contexts: snapshot
                    .set_work
                    .iter()
                    .filter(|(_, work)| work.pending > 0)
                    .map(|(context, _)| context.clone())
                    .filter(|context| {
                        labels.get(context).is_none_or(|queued| {
                            queued.tracks.iter().any(|label| label.id == running.track)
                        })
                    })
                    .collect(),
                bytes: running.bytes,
                total: running.total.unwrap_or(0),
            }),
        }
    }

    /// The person who owns the downloads on this device: the signed-in one,
    /// kept across a cold start offline (`Core::new` reads the person back), or
    /// the client's own owner.
    fn owner(&self) -> Option<String> {
        self.inner
            .core
            .me()
            .map(|me| me.user.id.as_str().to_owned())
            .or_else(|| self.inner.core.api_snapshot().and_then(|api| api.owner()))
    }

    /// The key a title is STORED under. A list keys a title by its row UUID
    /// while a set stores it by its stream id (`sets.rs`): the aliases a set
    /// kept say which, so « Retirer », « Réessayer » and « téléchargé » reach
    /// the same row whichever id the surface holds. Memory only.
    pub fn stored_key(&self, key: &str) -> String {
        let downloaded = Arc::clone(&self.inner.worker.snapshot().downloaded);
        if downloaded.contains(key) {
            return key.to_owned();
        }
        lock(&self.inner.aliases)
            .values()
            .flat_map(|pairs| pairs.iter())
            .find(|(stream, row)| row == key && stream != key)
            .map(|(stream, _)| stream.clone())
            .unwrap_or_else(|| key.to_owned())
    }

    /// Every key a list row may carry for a title on the device: its stream
    /// id, and the row ids it was queued under (a list keys a title by its
    /// UUID when the server sent one). Memory only.
    pub fn device_keys(&self) -> HashSet<String> {
        let downloaded = Arc::clone(&self.inner.worker.snapshot().downloaded);
        let mut keys: HashSet<String> = downloaded.iter().cloned().collect();
        for pairs in lock(&self.inner.aliases).values() {
            for (stream, row) in pairs {
                if downloaded.contains(stream) {
                    keys.insert(row.clone());
                }
            }
        }
        keys
    }

    /// Hands the device's kept set to the open lists (`lists::Registry`): a
    /// list built after this says « téléchargé » at build time, one already
    /// open is patched in place. Answers whether the set changed, which is
    /// when `downloaded_version` moves and the Kotlin side re-reads its rows.
    ///
    /// Runs on the `nz-offline` thread (or once at start), never on a click's
    /// path: a comparison when nothing changed, one pass per open list when
    /// something did.
    fn sync_kept(&self) -> bool {
        let keys = self.device_keys();
        let registry = self.inner.core.lists();
        if *registry.downloaded() == keys {
            return false;
        }
        let rows = registry.set_downloaded(keys);
        let version = self.inner.downloaded_version.fetch_add(1, Ordering::AcqRel) + 1;
        debug!(rows, version, "lignes « téléchargé » mises à jour");
        true
    }

    /// One set's row, when the device knows it.
    pub fn progress(&self, kind: &str, id: &str) -> Option<SetRow> {
        let context = format!("{kind}:{id}");
        self.state()
            .sets
            .into_iter()
            .find(|set| set.context == context)
    }

    /// The worker's sentence for a `LoadFailed` (never a code).
    pub fn worker_note(&self) -> Option<String> {
        self.inner.worker.snapshot().note
    }

    /// Every published title, as the settings list draws it — newest first.
    ///
    /// Pure memory: the labels and the published set, no SQLite statement (the
    /// list must not cost a query per row on a 4 000-download device). A title
    /// whose label was lost shows its id, like the SPA's `slimTrack` fallback.
    pub fn downloads(&self) -> Vec<DownloadRow> {
        let snapshot = self.inner.worker.snapshot();
        // Read under the lock, never cloned, and indexed once: a scan of every
        // set per title was O(titles × labels) — 8 000 × 8 000 on a big device.
        let labels = lock(&self.inner.labels);
        let by_track = label_index(&labels);
        let mut rows: Vec<DownloadRow> = snapshot
            .downloaded
            .iter()
            .map(|id| {
                let label = by_track.get(id.as_str()).copied();
                DownloadRow {
                    key: id.clone(),
                    title: label
                        .map(|label| label.title.clone())
                        .filter(|title| !title.is_empty())
                        .unwrap_or_else(|| id.clone()),
                    artist: label.map(|label| label.artist.clone()).unwrap_or_default(),
                    cover: label.and_then(|label| label.cover.clone()),
                    duration_s: label.map(|label| label.duration_s).unwrap_or(0),
                    explicit: label.map(|label| label.explicit).unwrap_or(false),
                    quality: String::new(),
                    bytes: 0,
                    added_at: label.map(|label| label.added_at).unwrap_or(0),
                }
            })
            .collect();
        // Last arrived first. The SPA sorts by last PLAYED; here a play does not
        // reshuffle the list the person is reading (docs/parity/02, A13).
        drop(by_track);
        drop(labels);
        rows.sort_by(|a, b| {
            b.added_at
                .cmp(&a.added_at)
                .then_with(|| a.title.cmp(&b.title))
        });
        rows
    }

    /// The quality and the bytes of `keys`, read for the page a list is showing
    /// (never its 4 000 rows): one store read and one `stat` per visible title.
    ///
    /// The disk only: no client is needed, so the page reads the same with the
    /// link down (it used to answer nothing offline: the gate of `Core::api`).
    pub fn facts(&self, keys: &[String]) -> Vec<(String, String, u64)> {
        let Some(owner) = self.owner() else {
            return keys
                .iter()
                .map(|key| (key.clone(), String::new(), 0))
                .collect();
        };
        let store = self.inner.core.cache();
        keys.iter()
            .map(|key| {
                let track = nz_api::TrackId::new(self.stored_key(key));
                match store.downloads().local(&owner, &track) {
                    Ok(Some((path, quality))) => {
                        let bytes = std::fs::metadata(&path).map(|meta| meta.len()).unwrap_or(0);
                        (
                            key.clone(),
                            quality.wire().unwrap_or("FLAC").to_owned(),
                            bytes,
                        )
                    }
                    _ => (key.clone(), String::new(), 0),
                }
            })
            .collect()
    }

    /// The play cache's own facts, for the settings section.
    pub fn play_cache_bytes(&self) -> u64 {
        self.inner
            .core
            .cache()
            .play_cache()
            .total_bytes()
            .unwrap_or(0)
            .max(0) as u64
    }

    /// `true` when `track` is downloaded and playable — the SPA's `isDownloaded`.
    ///
    /// Through the aliases: a row keyed by its UUID answers for the title its
    /// album stored under the stream id.
    pub fn is_downloaded(&self, track: &str) -> bool {
        let downloaded = Arc::clone(&self.inner.worker.snapshot().downloaded);
        downloaded.contains(track) || downloaded.contains(&self.stored_key(track))
    }

    /// `lib/offline.js#isDownloaded` over a queue: what the "only downloaded"
    /// filter keeps. `offline_only` decides whether anything is filtered at all,
    /// and the caller applies it only when the link is down.
    ///
    /// Through the aliases, like [`Offline::is_downloaded`]: a queue keyed by
    /// row UUIDs keeps the titles stored under their stream ids. One pass over
    /// the aliases, then one lookup per row.
    pub fn keep_downloaded(&self, keys: &[String]) -> Vec<String> {
        let downloaded = Arc::clone(&self.inner.worker.snapshot().downloaded);
        let aliases = lock(&self.inner.aliases);
        let rows: HashSet<&str> = aliases
            .values()
            .flat_map(|pairs| pairs.iter())
            .filter(|(stream, _)| downloaded.contains(stream))
            .map(|(_, row)| row.as_str())
            .collect();
        keys.iter()
            .filter(|key| downloaded.contains(*key) || rows.contains(key.as_str()))
            .cloned()
            .collect()
    }

    /// The settings the SPA keeps under `offline.*` and `cache.limit`.
    pub fn settings(&self) -> OfflineSettingsView {
        let settings = self.inner.worker.settings();
        OfflineSettingsView {
            quality: settings.quality.wire().unwrap_or("FLAC").to_owned(),
            offline_only: settings.offline_only,
            play_cache_cap: settings.play_cache_cap,
            prefetch: self.prefetch(),
            prefetch_count: self.prefetch_count(),
            prefer_server_quality: self
                .inner
                .core
                .cache()
                .kv()
                .get::<bool>(KEY_PREFER_SERVER_QUALITY)
                .unwrap_or(false),
        }
    }

    /// « Copie téléchargée de qualité inférieure » : play it, or ask the server.
    pub fn set_prefer_server_quality(&self, on: bool) -> Result<(), CoreError> {
        self.inner
            .core
            .set_local_setting(KEY_PREFER_SERVER_QUALITY, serde_json::Value::from(on))
            .map(|_| ())
    }

    /// « Retélécharger en… »: every title of a set fetched again at `quality`,
    /// each older copy playing until its new file lands (`nz-cache`'s
    /// `requalify_set`). Returns at once; the worker says the rest.
    pub fn requalify_set(&self, kind: &str, id: &str, quality: &str) -> Result<(), CoreError> {
        let quality = Quality::parse(Some(quality)).ok_or_else(|| CoreError::Internal {
            detail: format!("qualité inconnue : {quality}"),
        })?;
        let id = if kind == "track" {
            self.stored_key(id)
        } else {
            id.to_owned()
        };
        self.configure();
        self.inner.worker.requalify_set(kind, &id, quality);
        self.wake();
        Ok(())
    }

    /// `cache.prefetch`, as the warmer reads it.
    fn prefetch(&self) -> bool {
        self.inner
            .core
            .cache()
            .kv()
            .get::<bool>("cache.prefetch")
            .unwrap_or(true)
    }

    /// `cache.prefetchCount`, as the warmer reads it.
    fn prefetch_count(&self) -> u32 {
        self.inner
            .core
            .cache()
            .kv()
            .get::<u32>("cache.prefetchCount")
            .unwrap_or(1)
            .clamp(1, crate::settings::PREFETCH_MAX)
    }

    /// « Précharger les titres suivants » and how many (`Settings.svelte`'s
    /// play-cache card). The warmer reads both at its next plan.
    pub fn set_prefetch(&self, on: bool, count: u32) -> Result<(), CoreError> {
        self.inner
            .core
            .set_local_setting("cache.prefetch", serde_json::Value::from(on))?;
        self.inner.core.set_local_setting(
            "cache.prefetchCount",
            serde_json::Value::from(count.clamp(1, crate::settings::PREFETCH_MAX)),
        )?;
        Ok(())
    }

    /// Counted bytes of this module's own memory (worker rule 4).
    pub fn memory_bytes(&self) -> u64 {
        self.labels()
            .values()
            .map(|queued| {
                queued.title.len()
                    + std::mem::size_of::<QueuedSet>()
                    + queued
                        .tracks
                        .iter()
                        .map(|label| {
                            std::mem::size_of::<TrackLabel>()
                                + label.id.len()
                                + label.title.len()
                                + label.artist.len()
                                + label.cover.as_ref().map(String::len).unwrap_or(0)
                        })
                        .sum::<usize>()
            })
            .sum::<usize>() as u64
    }

    fn labels(&self) -> HashMap<String, QueuedSet> {
        lock(&self.inner.labels).clone()
    }

    // --- the session -------------------------------------------------------

    /// Point the worker at the signed-in client and let a queue left by the last
    /// process carry on (rule 2: a download resumes instead of starting over).
    ///
    /// `offlineAttach` calls it from an async context, which is the only place a
    /// runtime handle exists for `nz-bulk` to drive its futures with. Idempotent.
    pub async fn start_session(&self) {
        self.configure();
        self.wake();
    }

    // --- what a person asks for --------------------------------------------

    /// Queue a context (`playlist:42`, `album:7`, `show:3`, `track:<id>`).
    ///
    /// The set's titles are read on `Lane::User` (the person just pressed the
    /// button), the titles are labelled in one `kv` statement, and the transfer
    /// itself is `nz-bulk`'s. Returns at once: the row is optimistic, and the
    /// worker corrects it a frame later (rule 4).
    pub async fn add_set(
        &self,
        kind: &str,
        id: &str,
        quality: &str,
        title_hint: &str,
        artist_hint: &str,
    ) -> Result<SetRow, CoreError> {
        if !sets::known_kind(kind) {
            return Err(CoreError::Unsupported {
                feature: format!("téléchargement de « {kind} »"),
            });
        }
        // A single title is stored under the key its album or playlist already
        // uses: a row's UUID is resolved to the stream id an earlier set kept,
        // so « Télécharger » on a title of a downloaded album neither fetches
        // nor stores it twice.
        let row_id = id;
        let resolved_id = if kind == "track" {
            self.stored_key(id)
        } else {
            id.to_owned()
        };
        let id = resolved_id.as_str();
        let api = self.inner.core.api()?;
        self.configure();
        let api = api.with_tag(TAG_OFFLINE);
        let mut resolved = sets::resolve(&api, kind, id, title_hint, artist_hint).await?;
        if kind == "track"
            && let Some(row) = self
                .inner
                .core
                .lists()
                .find(|row| [&row.key, &row.id].iter().any(|name| *name == row_id))
        {
            for wanted in &mut resolved.tracks {
                wanted.adopt(&row);
            }
        }
        self.queue_resolved(kind, id, row_id, resolved, quality)
    }

    /// The « Télécharger » of a page the person is looking at (an album, a
    /// playlist): the titles of the copy the page painted, **0 requests** —
    /// the SPA hands its page's own `data.tracks` to the downloader
    /// (`Album.svelte#downloadAll`, `Playlist.svelte#downloadAll`). With no
    /// copy on the device it is [`Offline::add_set`], one read.
    pub async fn add_shown_set(
        &self,
        kind: &str,
        id: &str,
        quality: &str,
    ) -> Result<SetRow, CoreError> {
        let Some(resolved) = sets::resolve_shown(&self.inner.core, kind, id) else {
            return self.add_set(kind, id, quality, "", "").await;
        };
        // The session's client, as `add_set` binds it: without one the worker
        // could not fetch what this queues.
        self.inner.core.api()?;
        self.configure();
        self.queue_resolved(kind, id, id, resolved, quality)
    }

    /// Labels, aliases and the worker's queue for a resolved context.
    fn queue_resolved(
        &self,
        kind: &str,
        id: &str,
        row_id: &str,
        mut resolved: sets::Resolved,
        quality: &str,
    ) -> Result<SetRow, CoreError> {
        // The other way round of `add_set`'s single title: one taken alone first
        // is stored under its row's UUID, and its list goes on with that file.
        if kind != "track" {
            let downloaded = Arc::clone(&self.inner.worker.snapshot().downloaded);
            let labels = lock(&self.inner.labels);
            // The labels say what was asked at once, the worker a moment later.
            let held = |key: &str| {
                downloaded.contains(key) || labels.contains_key(&format!("track:{key}"))
            };
            for wanted in &mut resolved.tracks {
                if !held(&wanted.id)
                    && let Some(row) = wanted.row.take_if(|row| held(row))
                {
                    wanted.label.id.clone_from(&row);
                    wanted.row = Some(std::mem::replace(&mut wanted.id, row));
                }
            }
        }
        if resolved.tracks.is_empty() {
            return Err(CoreError::Invalid {
                detail: format!(
                    "« {} » ne contient aucun titre à télécharger",
                    if resolved.title.is_empty() {
                        id
                    } else {
                        &resolved.title
                    }
                ),
            });
        }
        // An empty rung is the settings' own (`offline.quality`); anything the
        // server would accept but the engine cannot decode is refused here, with
        // the cause a screen prints.
        let quality = match quality.trim() {
            "" => self.inner.worker.settings().quality,
            raw => Quality::parse(Some(raw)).ok_or_else(|| CoreError::Invalid {
                detail: format!("qualité inconnue : « {raw} »"),
            })?,
        };
        let context = format!("{kind}:{id}");
        {
            let mut labels = lock(&self.inner.labels);
            labels.insert(
                context.clone(),
                QueuedSet {
                    title: resolved.title.clone(),
                    tracks: resolved
                        .tracks
                        .iter()
                        .map(|wanted| wanted.label.clone())
                        .collect(),
                    owner: self.owner().unwrap_or_default(),
                },
            );
            save_labels(
                self.inner.core.cache(),
                &labels,
                std::slice::from_ref(&context),
            );
        }
        {
            let mut pairs: Vec<(String, String)> = resolved
                .tracks
                .iter()
                .filter_map(|wanted| wanted.row.clone().map(|row| (wanted.id.clone(), row)))
                .collect();
            if kind == "track" && row_id != id {
                pairs.push((id.to_owned(), row_id.to_owned()));
            }
            let mut aliases = lock(&self.inner.aliases);
            save_alias(self.inner.core.cache(), &context, &pairs);
            if pairs.is_empty() {
                aliases.remove(&context);
            } else {
                aliases.insert(context.clone(), pairs);
            }
        }
        // The loudness the page carried is the download's: 0 requests. The rest
        // is asked by `nz-keep`, which this wakes.
        let carried = resolved
            .tracks
            .iter()
            .filter(|wanted| wanted.gain.is_some())
            .map(|wanted| keep::KeptGain {
                id: wanted.id.clone(),
                gain: wanted.gain,
                at: now_ms(),
            })
            .collect::<Vec<_>>();
        if !carried.is_empty() {
            keep::store_gains(&self.inner, &context, carried);
        }
        self.inner.keep_bell.ring();
        let choices = resolved
            .tracks
            .iter()
            .map(|wanted| nz_offline::Choice {
                track: wanted.id.clone(),
                title: wanted.label.title.clone(),
                artist: wanted.label.artist.clone(),
                quality: Some(quality),
            })
            .collect::<Vec<_>>();
        info!(
            context,
            tracks = choices.len(),
            quality = quality.wire().unwrap_or("FLAC"),
            "téléchargement demandé"
        );
        self.inner
            .worker
            .add_set(kind, id, &resolved.title, choices);
        self.wake();
        Ok(self.progress(kind, id).unwrap_or(SetRow {
            context,
            kind: kind.to_owned(),
            id: id.to_owned(),
            title: resolved.title,
            done: 0,
            total: resolved.tracks.len() as u32,
            failed: 0,
            running: true,
            paused: false,
            failures: Vec::new(),
        }))
    }

    /// Take a set back, files and all. Returns at once; the worker deletes.
    pub async fn remove_set(&self, kind: &str, id: &str) -> Result<(), CoreError> {
        // A single title's set is keyed by the stored id (see `add_set`).
        let stored = if kind == "track"
            && !self
                .inner
                .worker
                .snapshot()
                .sets
                .iter()
                .any(|set| set.kind == kind && set.ident == id)
        {
            self.stored_key(id)
        } else {
            id.to_owned()
        };
        let id = stored.as_str();
        let context = format!("{kind}:{id}");
        self.configure();
        self.inner.worker.remove_set(kind, id);
        {
            let mut labels = lock(&self.inner.labels);
            let gone = labels.remove(&context);
            self.release(gone.iter().flat_map(|queued| &queued.tracks));
            save_labels(
                self.inner.core.cache(),
                &labels,
                std::slice::from_ref(&context),
            );
        }
        lock(&self.inner.aliases).remove(&context);
        save_alias(self.inner.core.cache(), &context, &[]);
        keep::forget_gains(&self.inner, &context);
        self.inner.keep_bell.ring();
        self.wake();
        Ok(())
    }

    /// Remove ONE downloaded title (the settings list's bin).
    ///
    /// `key` may be the row's UUID or the stream id: it is resolved through the
    /// aliases, and a title the device does not hold at all is an honest
    /// `Invalid` (« Retirer » used to toast « Téléchargement retiré » while the
    /// file stayed, because the UUID named no stored row).
    pub async fn remove_download(&self, key: &str) -> Result<(), CoreError> {
        self.configure();
        let stored = self.stored_key(key);
        let held = self.inner.worker.snapshot().downloaded.contains(&stored)
            || self.owner().is_some_and(|owner| {
                self.inner
                    .core
                    .cache()
                    .downloads()
                    .has_row(&owner, &nz_api::TrackId::new(stored.clone()))
                    .unwrap_or(false)
            });
        if !held {
            return Err(CoreError::Invalid {
                detail: "Ce titre n'est pas téléchargé sur cet appareil".to_owned(),
            });
        }
        let key = stored.as_str();
        self.inner.worker.drop_track(key);
        {
            let mut labels = lock(&self.inner.labels);
            let mut touched = Vec::new();
            for (context, queued) in labels.iter_mut() {
                let before = queued.tracks.len();
                self.release(queued.tracks.iter().filter(|label| label.id == key));
                queued.tracks.retain(|label| label.id != key);
                if queued.tracks.len() != before {
                    touched.push(context.clone());
                }
            }
            labels.retain(|_, queued| !queued.tracks.is_empty());
            save_labels(self.inner.core.cache(), &labels, &touched);
        }
        self.inner.keep_bell.ring();
        self.wake();
        Ok(())
    }

    /// The sleeves of titles that go: `nz-keep` gives up those nobody else uses.
    fn release<'a>(&self, gone: impl Iterator<Item = &'a TrackLabel>) {
        lock(&self.inner.released).extend(gone.filter_map(|label| label.cover.clone()));
    }

    /// « Tout effacer » (`Settings.svelte#wipe`): every set taken back, then
    /// every title still on the device — the same worker jobs as one bin, so
    /// the files go off the click's path and the store stays the one writer.
    /// Answers how many titles were on the device.
    pub async fn remove_all_downloads(&self) -> Result<usize, CoreError> {
        self.configure();
        let snapshot = self.inner.worker.snapshot();
        for set in &snapshot.sets {
            self.inner.worker.remove_set(&set.kind, &set.ident);
        }
        for track in snapshot.downloaded.iter() {
            self.inner.worker.drop_track(track);
        }
        {
            let mut labels = lock(&self.inner.labels);
            let touched: Vec<String> = labels.keys().cloned().collect();
            self.release(labels.values().flat_map(|queued| &queued.tracks));
            for context in &touched {
                keep::forget_gains(&self.inner, context);
            }
            labels.clear();
            save_labels(self.inner.core.cache(), &labels, &touched);
        }
        {
            let mut aliases = lock(&self.inner.aliases);
            for context in aliases.keys() {
                save_alias(self.inner.core.cache(), context, &[]);
            }
            aliases.clear();
        }
        self.inner.keep_bell.ring();
        self.wake();
        Ok(snapshot.downloaded.len())
    }

    /// Give failures another chance: one title (`key` is a stream id or a row
    /// UUID) or one context (`kind:id`), with the cause cleared — and ONLY the
    /// failures: a published title keeps its file (« Réessayer » used to mark
    /// every member of the set pending, so the worker fetched the whole album
    /// again). Works offline too: the rows wait in the queue for the link.
    pub async fn retry(&self, key: &str) -> Result<(), CoreError> {
        self.configure();
        let snapshot = self.inner.worker.snapshot();
        if let Some((kind, id)) = sets::split_context(key) {
            let failed = snapshot
                .set_work
                .get(&format!("{kind}:{id}"))
                .is_some_and(|work| !work.failed.is_empty());
            if !failed {
                // Nothing was failed under that key: an HONEST answer, not a
                // silent success (rule 2: a button that seems to do nothing is a bug).
                return Err(CoreError::Invalid {
                    detail: "Aucun échec à réessayer".to_owned(),
                });
            }
            self.inner.worker.retry_set(kind, id);
        } else {
            let stored = self.stored_key(key);
            if !snapshot
                .failures
                .iter()
                .any(|failure| failure.track == stored)
            {
                return Err(CoreError::Invalid {
                    detail: "Aucun échec à réessayer".to_owned(),
                });
            }
            self.inner.worker.retry_track(&stored);
        }
        self.wake();
        Ok(())
    }

    /// Retry every failure of every set — the settings section's one button.
    pub async fn retry_all(&self) -> Result<(), CoreError> {
        self.configure();
        self.inner.worker.retry();
        self.wake();
        Ok(())
    }

    pub async fn pause(&self) -> Result<(), CoreError> {
        self.configure();
        self.inner.worker.pause();
        self.wake();
        Ok(())
    }

    pub async fn resume(&self) -> Result<(), CoreError> {
        self.configure();
        self.inner.worker.resume();
        self.wake();
        Ok(())
    }

    pub async fn set_quality(&self, quality: &str) -> Result<(), CoreError> {
        let parsed = Quality::parse(Some(quality)).ok_or_else(|| CoreError::Invalid {
            detail: format!("qualité inconnue : « {quality} »"),
        })?;
        self.inner.worker.set_quality(parsed);
        self.wake();
        Ok(())
    }

    /// [`follow_setting`] for this service: the worker takes the value the
    /// settings store just accepted. Other keys are not the worker's.
    pub fn follow(&self, key: &str, value: &serde_json::Value) {
        let worker = &self.inner.worker;
        match key {
            "offline.onlyDownloaded" => match value.as_bool() {
                Some(on) => worker.set_offline_only(on),
                None => return,
            },
            "offline.quality" => match value.as_str().and_then(|raw| Quality::parse(Some(raw))) {
                Some(quality) => worker.set_quality(quality),
                None => return,
            },
            "cache.limit" => match value.as_i64().filter(|bytes| *bytes > 0) {
                Some(bytes) => worker.set_play_cache_cap(bytes),
                None => return,
            },
            _ => return,
        }
        self.wake();
    }

    pub async fn set_offline_only(&self, offline_only: bool) -> Result<(), CoreError> {
        self.inner.worker.set_offline_only(offline_only);
        self.wake();
        Ok(())
    }

    pub async fn set_play_cache_cap(&self, bytes: i64) -> Result<(), CoreError> {
        if bytes <= 0 {
            return Err(CoreError::Invalid {
                detail: "capacité de cache invalide".to_owned(),
            });
        }
        self.inner.worker.set_play_cache_cap(bytes);
        self.wake();
        Ok(())
    }

    /// Empty the play cache. Downloads are untouched: they are not a cache, and
    /// nothing but the person deletes one.
    pub async fn clear_play_cache(&self) -> Result<(), CoreError> {
        self.inner.worker.clear_play_cache();
        self.wake();
        Ok(())
    }

    /// Where a downloaded track is, at the quality it really is.
    pub fn local(&self, track: &str) -> Option<(PathBuf, Quality)> {
        self.inner.worker.local(track)
    }

    /// Every published title, as the shell's rows draw it (id first).
    pub fn downloaded_ids(&self) -> Vec<String> {
        self.inner
            .worker
            .snapshot()
            .downloaded
            .iter()
            .cloned()
            .collect()
    }

    pub fn subscribe(&self, sink: Arc<dyn ProgressSink>) {
        lock(&self.inner.listeners).push(Arc::clone(&sink));
        // The first value at once: a screen that subscribes after a download
        // started must not wait for the next change to paint (rule 2). The
        // listener is called with NO lock held: a Kotlin callback that reads
        // the state back must not deadlock the worker.
        let state = self.state();
        tell(&sink, |sink| sink.progress(&state));
    }

    /// The last rate the link meter measured, in bytes per second — the number
    /// the acceptance prints.
    pub fn stream_rate(&self) -> u64 {
        lock(&self.inner.meter).rate() as u64
    }

    /// The cap handed to `nz-api`'s Bulk lane, in bytes per second.
    pub fn bulk_cap(&self) -> Option<u64> {
        *lock(&self.inner.cap)
    }

    /// Read the client's counted bytes and hand `nz-api` the cap that follows.
    fn sample_link(&self) {
        let Ok(api) = self.inner.core.api() else {
            return;
        };
        // The untagged client is the player's and the core's own: a download is
        // tagged `downloads` and a set read `offline`, so neither is measured as
        // the stream it must yield to.
        let total: u64 = api
            .stats()
            .into_iter()
            .filter(|stats| stats.tag == nz_api::TAG_NONE)
            .map(|stats| stats.bytes_in)
            .sum();
        let now = Instant::now();
        let (rate, stale) = {
            let mut meter = lock(&self.inner.meter);
            (meter.observe(now, total), meter.stale(now))
        };
        if let Some(rate) = rate.filter(|rate| *rate > 0.0) {
            api.set_bulk_cap_from_stream(Some(rate as u64));
            *lock(&self.inner.cap) = nz_api::bulk_cap_from_stream(Some(rate as u64));
        } else if stale {
            // Only STALE_AFTER without a byte lifts the cap (one quiet second
            // between two bursts of the stream does not).
            api.set_bulk_cap_from_stream(None);
            *lock(&self.inner.cap) = None;
        }
    }

    fn publish(&self, state: &OfflineState) {
        let listeners: Vec<Arc<dyn ProgressSink>> = lock(&self.inner.listeners).clone();
        if listeners.is_empty() {
            return;
        }
        for listener in listeners {
            tell(&listener, |listener| listener.progress(state));
        }
    }

    fn publish_failure(&self, key: &str, cause: &str) {
        let listeners: Vec<Arc<dyn ProgressSink>> = lock(&self.inner.listeners).clone();
        for listener in listeners {
            tell(&listener, |listener| listener.failure(key, cause));
        }
    }
}

/// A wake-up that is never lost: a ring while the loop is busy (between two
/// waits) is KEPT and ends the next wait at once. A bare `Condvar` without a
/// predicate dropped it, and the click that rang waited up to `IDLE_POLL`.
#[derive(Default)]
struct Doorbell {
    rung: Mutex<bool>,
    bell: Condvar,
}

impl Doorbell {
    fn ring(&self) {
        *lock(&self.rung) = true;
        self.bell.notify_all();
    }

    /// Sleep until a ring (one that came before this call included) or
    /// `timeout`; answers whether it was a ring. The ring is consumed.
    fn wait(&self, timeout: Duration) -> bool {
        let rung = lock(&self.rung);
        // `Condvar` refuses a deadline past the clock's end: `Duration::MAX` is
        // « until rung », a day at a time.
        let (mut rung, _) = self
            .bell
            .wait_timeout_while(rung, timeout.min(Duration::from_secs(86_400)), |rung| {
                !*rung
            })
            .unwrap_or_else(|error| error.into_inner());
        std::mem::take(&mut *rung)
    }
}

/// The loop: sample the link while a download is queued, and publish when the
/// worker's version moved. Nothing is published on a timer — the version is what
/// decides (`nz-offline` bumps it only on change).
/// Calls one listener, and keeps a failing one from taking the loop with it.
///
/// A Kotlin listener that throws reaches Rust as a PANIC (UniFFI's callback
/// contract for a method with no error type). Uncaught, it ended the
/// `nz-offline` thread: no progress, no failure toast, no « téléchargé » row for
/// the rest of the process, while `nz-bulk` kept downloading unseen. One bad
/// call is logged and skipped; the next change is told again.
fn tell<L: ?Sized>(listener: &Arc<L>, call: impl FnOnce(&L)) {
    if let Err(payload) =
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| call(listener.as_ref())))
    {
        warn!(
            message = nz_offline::panic_text(payload.as_ref()),
            "un écouteur des téléchargements a échoué"
        );
    }
}

/// [`run`], restarted after a pause when it panics (a store read, a label):
/// the downloads keep their progress and their causes for the whole process.
/// A stop ends it.
fn supervise(inner: Arc<Inner>) {
    let mut pause = Duration::from_secs(2);
    loop {
        let looped = Arc::clone(&inner);
        let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || run(looped)));
        if inner.stop.load(Ordering::Acquire) {
            return;
        }
        let Err(payload) = outcome else {
            return;
        };
        tracing::error!(
            message = nz_offline::panic_text(payload.as_ref()),
            "le guetteur hors ligne a planté : il repart"
        );
        inner.bell.wait(pause);
        pause = (pause * 2).min(Duration::from_secs(300));
    }
}

fn run(inner: Arc<Inner>) {
    let mut seen_version = 0u64;
    // What was on the device at the start waits for the walk's own delay.
    let mut seen_downloaded = inner.downloaded_version.load(Ordering::Acquire);
    let mut seen_failures: HashSet<String> = HashSet::new();
    let mut was_online = true;
    loop {
        if inner.stop.load(Ordering::Acquire) {
            return;
        }
        let busy = {
            let snapshot = inner.worker.snapshot();
            snapshot.progress.pending + snapshot.progress.active > 0 && !inner.worker.paused()
        };
        inner.bell.wait(if busy { BUSY_POLL } else { IDLE_POLL });
        if inner.stop.load(Ordering::Acquire) {
            return;
        }
        // A rebuilt client (a logout, a login, another server) is followed
        // here, not at the next screen's call: one pointer comparison a tick.
        Offline {
            inner: Arc::clone(&inner),
        }
        .configure();
        // What the link's loss left to keep is taken up when it returns.
        let online = inner.core.api().is_ok_and(|api| api.is_online());
        if online && !was_online {
            inner.keep_bell.ring();
        }
        was_online = online;
        if busy {
            sample_link_inner(&inner);
        }
        let snapshot = inner.worker.snapshot();
        if snapshot.version != seen_version {
            seen_version = snapshot.version;
            let offline = Offline {
                inner: Arc::clone(&inner),
            };
            // The open lists first, THEN the listener: when Kotlin sees
            // `downloaded_version` move and re-reads its rows, Rust's rows
            // already say it (fix 7 of the 2026-12-03 audit).
            offline.sync_kept();
            let state = offline.state();
            // A title landed: its sleeve is kept with it.
            if state.downloaded_version != seen_downloaded {
                seen_downloaded = state.downloaded_version;
                inner.keep_bell.ring();
            }
            offline.publish(&state);
            let failures: HashSet<String> = snapshot
                .failures
                .iter()
                .map(|failure| failure.track.clone())
                .collect();
            let labels = offline.labels();
            for failure in &snapshot.failures {
                if !seen_failures.contains(&failure.track) {
                    // The title AND the cause: a toast that says « 404 » without
                    // naming what failed is the count rule 2 forbids.
                    offline.publish_failure(&failure.track, &failure_sentence(failure, &labels));
                }
            }
            seen_failures = failures;
        }
    }
}

fn sample_link_inner(inner: &Arc<Inner>) {
    let offline = Offline {
        inner: Arc::clone(inner),
    };
    offline.sample_link();
}

fn lock<T>(lock: &Mutex<T>) -> MutexGuard<'_, T> {
    // A panic in another task must not turn every later call into a panic: what
    // is behind these locks is plain data.
    lock.lock().unwrap_or_else(|error| error.into_inner())
}

/// The labels of every set, read once at start (`LABELS` is the phone's own
/// store: one blob per set, so a 4 000-track playlist is one statement).
fn load_labels(cache: &nz_cache::Cache) -> HashMap<String, QueuedSet> {
    let contexts: Vec<String> = cache.kv().get(KEY_SETS).unwrap_or_default();
    let mut labels = HashMap::new();
    for context in contexts {
        let key = format!("{KEY_SET_PREFIX}{context}");
        if let Some(queued) = cache.kv().get::<QueuedSet>(&key)
            && !queued.tracks.is_empty()
        {
            labels.insert(context, queued);
        }
    }
    labels
}

/// The row aliases of every set the index names, read once at start. A store
/// written before aliases existed has none: those titles match by stream id
/// only until their set is queued again.
fn load_aliases<'a>(
    cache: &nz_cache::Cache,
    contexts: impl Iterator<Item = &'a String>,
) -> HashMap<String, Vec<(String, String)>> {
    contexts
        .filter_map(|context| {
            let key = format!("{KEY_ALIAS_PREFIX}{context}");
            cache
                .kv()
                .get::<Vec<(String, String)>>(&key)
                .filter(|pairs| !pairs.is_empty())
                .map(|pairs| (context.clone(), pairs))
        })
        .collect()
}

/// Persist one set's aliases (one statement), or drop them when there are none.
fn save_alias(cache: &nz_cache::Cache, context: &str, pairs: &[(String, String)]) {
    let key = format!("{KEY_ALIAS_PREFIX}{context}");
    let saved = if pairs.is_empty() {
        cache.kv().delete(&key).map(|_| ())
    } else {
        cache.kv().set(&key, &pairs)
    };
    if let Err(error) = saved {
        warn!(context, %error, "alias des téléchargements non enregistrés");
    }
}

/// Persist the sets a change `touched` — one statement each, a DELETE for a set
/// that is gone — and the index. The other sets' blobs are as they were: every
/// set used to be rewritten on each change (a 4 000-title playlist re-encoded
/// for one bin elsewhere), and a removed set's blob was never deleted.
fn save_labels(cache: &nz_cache::Cache, labels: &HashMap<String, QueuedSet>, touched: &[String]) {
    let contexts: Vec<String> = labels.keys().cloned().collect();
    for context in touched {
        let key = format!("{KEY_SET_PREFIX}{context}");
        let saved = match labels.get(context) {
            Some(queued) => cache.kv().set(&key, queued),
            None => cache.kv().delete(&key).map(|_| ()),
        };
        if let Err(error) = saved {
            warn!(context, %error, "libellés des téléchargements non enregistrés");
        }
    }
    if let Err(error) = cache.kv().set(KEY_SETS, &contexts) {
        warn!(%error, "index des téléchargements non enregistré");
    }
}

fn find_label<'a>(labels: &'a HashMap<String, QueuedSet>, track: &str) -> Option<&'a TrackLabel> {
    labels
        .values()
        .flat_map(|queued| queued.tracks.iter())
        .find(|label| label.id == track)
}

/// Every title's label, by stream id, in ONE pass: the label [`find_label`]
/// answers for each (the first set met in the map's own order wins, so the two
/// agree title for title).
fn label_index(labels: &HashMap<String, QueuedSet>) -> HashMap<&str, &TrackLabel> {
    let mut index = HashMap::new();
    for label in labels.values().flat_map(|queued| queued.tracks.iter()) {
        index.entry(label.id.as_str()).or_insert(label);
    }
    index
}

/// One French sentence for a failed title: « titre — cause ».
fn failure_sentence(failure: &nz_offline::Failure, labels: &HashMap<String, QueuedSet>) -> String {
    failure_sentence_of(failure, find_label(labels, &failure.track))
}

fn failure_sentence_of(failure: &nz_offline::Failure, label: Option<&TrackLabel>) -> String {
    let title = label
        .map(|label| label.title.clone())
        .filter(|title| !title.is_empty())
        .or_else(|| (!failure.title.is_empty()).then(|| failure.title.clone()))
        .unwrap_or_else(|| failure.track.clone());
    format!("{title} — {}", failure.cause)
}
