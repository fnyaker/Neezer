//! **The titles that come next, kept whole on the phone** — the SPA's
//! `lib/playcache.js#prefetchUpcoming` and `Player.svelte`'s prefetch block,
//! ported.
//!
//! The engine's own preload (`Engine::preload_next`) opens the next row and
//! decodes half a second of it, capped at 512 KiB of spool: it makes the
//! handover gapless, it does not make the next title survive a tunnel. The web
//! player does both: an `<audio>` preload AND, three seconds after the current
//! title became playable, the next `cache.prefetchCount` titles fetched WHOLE
//! into the play cache, nearest first, one at a time. Until this module the
//! phone stored `cache.prefetch` / `cache.prefetchCount` (Réglages →
//! Téléchargements) and never read them.
//!
//! The rules it keeps, each one the SPA's:
//!
//! - **Rule 1.** It starts only once the row being heard is PLAYABLE (its voice
//!   is installed), waits [`START_DELAY`] so a burst of « Suivant » fetches
//!   nothing, and asks on `nz-api`'s lanes: the NEXT row on `Prefetch` (held
//!   back until no `User` request for 250 ms), the ones after it on `Bulk`
//!   (1 s behind `User`, throttled to a quarter of the stream's speed).
//! - **A skip abandons it.** Every chunk re-checks the plan's generation; a
//!   queue that moved bumps it and the half file is deleted, never published.
//! - **Sequential, nearest first, three quarters of the cap at most**, so a
//!   batch never evicts the title about to play to make room for one ten rows
//!   away (`prefetchUpcoming`'s budget).
//! - **A refusal is not a verdict.** A `503` + `Retry-After` (a cold track the
//!   server queued at prefetch priority) waits exactly what was asked, four
//!   attempts at most; any other failure skips to the next row.
//! - **Only audio is cached**: a body that does not start with `OggS` or `fLaC`
//!   is dropped (`playcache.js#isOgg`) — the play cache must never hand the
//!   decoder a page it cannot probe.
//! - **The NEXT row is also kept in RAM** (`ram.rs`, the person's ask of
//!   2026-12-04): the body of its fetch is kept while it is written, or, when it
//!   is already on the device, the file is read once — no new request either
//!   way, and only from here, after the row being heard is playable and the
//!   3 s delay. With « Précharger » off, only that free read is done.

use std::io::Write as _;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::core::Core;

/// After the current row became playable: the SPA's `PREFETCH_DELAY`.
pub(crate) const START_DELAY: Duration = Duration::from_secs(3);
/// `playcache.js#PREFETCH_ATTEMPTS`.
const ATTEMPTS: u32 = 4;
/// What one batch may spend of the cap (`prefetchUpcoming`'s budget).
const BUDGET_SHARE: f64 = 0.75;

/// One row the plan wants on the device.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Wanted {
    pub id: String,
}

/// What the warmer is doing, compared by value so the same plan offered again
/// (every job of the worker offers it) costs nothing.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
struct Plan {
    rows: Vec<Wanted>,
    quality: Option<nz_api::Quality>,
}

pub(crate) struct Warmer {
    core: Arc<Core>,
    runtime: tokio::runtime::Handle,
    generation: Arc<AtomicU64>,
    plan: Mutex<Plan>,
    /// Told the id of each row published, so the player can rebuild a
    /// network-backed preloaded voice from the finished file.
    on_published: Arc<dyn Fn(String) + Send + Sync>,
    delay: Duration,
    /// The next row's encoded bytes (`ram.rs`).
    ram: Arc<super::ram::NextInRam>,
}

impl Warmer {
    pub(crate) fn new(
        core: Arc<Core>,
        runtime: tokio::runtime::Handle,
        on_published: Arc<dyn Fn(String) + Send + Sync>,
        ram: Arc<super::ram::NextInRam>,
    ) -> Self {
        Self {
            core,
            runtime,
            generation: Arc::new(AtomicU64::new(0)),
            plan: Mutex::new(Plan::default()),
            on_published,
            delay: START_DELAY,
            ram,
        }
    }

    /// Abandons whatever is running (a skip, a new queue, the app closing),
    /// and lets go of the RAM slot.
    pub(crate) fn cancel(&self) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        *self.plan.lock().unwrap_or_else(|err| err.into_inner()) = Plan::default();
        self.ram.clear();
    }

    /// Offers the rows after the one being heard (up to `PREFETCH_MAX`, nearest
    /// first). `playable` is the SPA's `get(playable)`: nothing starts while the
    /// current row is still opening. Cheap when nothing changed.
    ///
    /// `current` is the row being heard: while it is still opening (`!playable`)
    /// it may be opening FROM the RAM slot, which therefore keeps it until its
    /// voice exists.
    pub(crate) fn offer(
        &self,
        rows: Vec<Wanted>,
        quality: nz_api::Quality,
        playable: bool,
        current: Option<&str>,
    ) {
        // The slot follows the plan on every offer (one lock): the next row, or
        // the row still opening from it.
        {
            let mut keep: Vec<&str> = rows.iter().take(1).map(|row| row.id.as_str()).collect();
            if !playable && let Some(current) = current {
                keep.push(current);
            }
            self.ram.keep_only(&keep);
        }
        let fresh = Plan {
            rows,
            quality: Some(quality),
        };
        {
            let mut plan = self.plan.lock().unwrap_or_else(|err| err.into_inner());
            if *plan == fresh {
                return;
            }
            if !playable {
                // The queue moved under a row still opening: whatever ran is for
                // rows that are no longer next. Start again once it plays.
                if !plan.rows.is_empty() {
                    *plan = Plan::default();
                    self.generation.fetch_add(1, Ordering::SeqCst);
                }
                return;
            }
            *plan = fresh.clone();
        }
        let mine = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        // The person's own settings, read once per NEW plan (not per job).
        let kv = self.core.cache().kv();
        // « Précharger » off: no fetch at all, but the next row already on the
        // device still goes to RAM (one file read, no byte of the link).
        let fetch = kv.get::<bool>("cache.prefetch").unwrap_or(true);
        let count = if fetch {
            kv.get::<u32>("cache.prefetchCount")
                .unwrap_or(1)
                .clamp(1, crate::settings::PREFETCH_MAX) as usize
        } else {
            1
        };
        let rows: Vec<Wanted> = fresh.rows.into_iter().take(count).collect();
        if rows.is_empty() {
            return;
        }
        let core = Arc::clone(&self.core);
        let generation = Arc::clone(&self.generation);
        let delay = self.delay;
        let published = Arc::clone(&self.on_published);
        let ram = Arc::clone(&self.ram);
        self.runtime.spawn(async move {
            tokio::time::sleep(delay).await;
            let batch = Batch {
                core,
                generation,
                mine,
                quality,
                fetch,
                ram,
            };
            run(batch, rows, move |id| published(id)).await;
        });
    }
}

/// What one batch runs with.
struct Batch {
    core: Arc<Core>,
    generation: Arc<AtomicU64>,
    mine: u64,
    quality: nz_api::Quality,
    /// « Précharger » is on: the network may be used.
    fetch: bool,
    ram: Arc<super::ram::NextInRam>,
}

/// The batch: one row at a time, nearest first, until the plan changes.
async fn run(batch: Batch, rows: Vec<Wanted>, published: impl Fn(String)) {
    let Batch {
        core,
        generation,
        mine,
        quality,
        fetch: may_fetch,
        ram,
    } = batch;
    let current = || generation.load(Ordering::SeqCst) == mine;
    let cache = core.cache();
    let cap = cache
        .kv()
        .get::<i64>(nz_offline::PLAY_CACHE_CAP_KEY)
        .filter(|cap| *cap > 0)
        .unwrap_or(nz_offline::DEFAULT_PLAY_CACHE_CAP);
    let budget = (cap as f64 * BUDGET_SHARE) as u64;
    let mut spent = 0u64;
    for (place, row) in rows.iter().enumerate() {
        if !current() {
            return;
        }
        let Ok(api) = core.api() else {
            // Offline: nothing to fetch, and nothing to wait for.
            return;
        };
        let track = nz_model::TrackId::new(row.id.clone());
        if let Some((path, download)) = on_device(&core, &track, quality) {
            if place == 0 && !ram.holds(&row.id) {
                keep_file_in_ram(&ram, &row.id, quality, download, path, &current).await;
            }
            continue;
        }
        if !may_fetch {
            return;
        }
        let lane = if place == 0 {
            nz_api::Lane::Prefetch
        } else {
            nz_api::Lane::Bulk
        };
        let scratch = scratch_path(&cache.audio_dir(), &row.id, quality, mine);
        let mut attempt = 0;
        // The NEXT row's body is also kept in memory while it is written.
        let mut kept: Option<Vec<u8>>;
        let fetched = loop {
            attempt += 1;
            kept = (place == 0).then(Vec::new);
            match fetch(&api, &track, quality, lane, &scratch, &current, &mut kept).await {
                Ok(bytes) => break Some(bytes),
                Err(Failure::Wait(seconds)) if attempt < ATTEMPTS && current() => {
                    tokio::time::sleep(Duration::from_secs(u64::from(seconds.clamp(2, 30)))).await;
                }
                Err(Failure::Stop) => {
                    let _ = std::fs::remove_file(&scratch);
                    return;
                }
                Err(_) => break None,
            }
        };
        let Some(bytes) = fetched else {
            let _ = std::fs::remove_file(&scratch);
            continue;
        };
        if !current() {
            let _ = std::fs::remove_file(&scratch);
            return;
        }
        if super::publish_spool(cache, &row.id, quality, &scratch, bytes) {
            tracing::debug!(id = %row.id, bytes, place, "upcoming title kept on the device");
            if let Some(body) = kept.take().filter(|body| body.len() as u64 == bytes)
                && current()
                && ram.put(&row.id, Some(quality), body)
            {
                tracing::debug!(id = %row.id, bytes, "next title kept in RAM");
            }
            published(row.id.clone());
            spent += bytes;
            if spent >= budget {
                return;
            }
        }
    }
}

/// A download or the play cache already holds it (the opener's own order):
/// its file, and whether it is a download (served at any rung).
fn on_device(
    core: &Core,
    track: &nz_model::TrackId,
    quality: nz_api::Quality,
) -> Option<(PathBuf, bool)> {
    // A set download is stored under the stream id, the row under its UUID:
    // the alias is followed, or the warmer fetched a title already kept whole.
    if let Some(path) = super::source::downloaded_for(core, track.as_str(), quality) {
        return Some((path, true));
    }
    core.cache()
        .play_cache()
        .lookup(track, quality)
        .ok()
        .flatten()
        .map(|path| (path, false))
}

/// One read of a file already on the device into the RAM slot, off the
/// runtime's workers, and only when it fits the slot.
async fn keep_file_in_ram(
    ram: &Arc<super::ram::NextInRam>,
    id: &str,
    quality: nz_api::Quality,
    download: bool,
    path: PathBuf,
    current: &impl Fn() -> bool,
) {
    let fits = std::fs::metadata(&path)
        .map(|meta| {
            meta.is_file() && meta.len() > 0 && meta.len() <= super::ram::SLOT_MAX_BYTES as u64
        })
        .unwrap_or(false);
    if !fits {
        return;
    }
    let Ok(Ok(body)) = tokio::task::spawn_blocking(move || std::fs::read(path)).await else {
        return;
    };
    if !is_audio(&body[..body.len().min(4)]) || !current() {
        return;
    }
    let bytes = body.len();
    if ram.put(id, (!download).then_some(quality), body) {
        tracing::debug!(id, bytes, "next title read into RAM");
    }
}

/// The scratch file of one fetch. `stream-` so the player's start-up sweep
/// takes it back if the process dies mid-body; the generation in the name so
/// two batches never write the same file.
fn scratch_path(dir: &Path, id: &str, quality: nz_api::Quality, mine: u64) -> PathBuf {
    use std::hash::{Hash, Hasher};
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    id.hash(&mut hasher);
    format!("{quality:?}").hash(&mut hasher);
    dir.join(format!("stream-warm-{:016x}-{mine}", hasher.finish()))
}

enum Failure {
    /// The server asked for a wait (`503` + `Retry-After`, `409` not ready).
    Wait(u32),
    /// The plan changed or the link is gone: the batch ends.
    Stop,
    /// This row only: the next one may still be fetched.
    Skip,
}

async fn fetch(
    api: &nz_api::Api,
    track: &nz_model::TrackId,
    quality: nz_api::Quality,
    lane: nz_api::Lane,
    scratch: &Path,
    current: &impl Fn() -> bool,
    // The body, kept in memory too while it fits the RAM slot (`None` once it
    // does not, or when not asked).
    kept: &mut Option<Vec<u8>>,
) -> Result<u64, Failure> {
    let id = nz_api::TrackId::from(track.as_str());
    let mut response = match api.stream(lane, &id, quality, None, None).await {
        Ok(response) => response,
        Err(error) => {
            return Err(match error.retry_after() {
                Some(seconds) => Failure::Wait(seconds),
                None if matches!(error, nz_api::ApiError::Offline) => Failure::Stop,
                None => Failure::Skip,
            });
        }
    };
    if response.status != 200 {
        return Err(Failure::Skip);
    }
    let mut file = std::fs::File::create(scratch).map_err(|_| Failure::Stop)?;
    let mut bytes = 0u64;
    let mut head = Vec::with_capacity(4);
    loop {
        if !current() {
            return Err(Failure::Stop);
        }
        match response.chunk().await {
            Ok(Some(chunk)) => {
                if head.len() < 4 {
                    head.extend(chunk.iter().take(4 - head.len()));
                    if head.len() == 4 && !is_audio(&head) {
                        return Err(Failure::Skip);
                    }
                }
                file.write_all(&chunk).map_err(|_| Failure::Stop)?;
                bytes += chunk.len() as u64;
                if let Some(body) = kept.as_mut() {
                    if body.len() + chunk.len() <= super::ram::SLOT_MAX_BYTES {
                        body.extend_from_slice(&chunk);
                    } else {
                        *kept = None;
                    }
                }
            }
            Ok(None) => break,
            Err(nz_api::ApiError::Offline) => return Err(Failure::Stop),
            Err(_) => return Err(Failure::Skip),
        }
    }
    if bytes == 0 || !is_audio(&head) {
        return Err(Failure::Skip);
    }
    file.flush().map_err(|_| Failure::Stop)?;
    Ok(bytes)
}

/// Ogg (Opus) or FLAC: the two containers the server sends.
fn is_audio(head: &[u8]) -> bool {
    head.starts_with(b"OggS") || head.starts_with(b"fLaC")
}
