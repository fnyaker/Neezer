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
//! - **The NEXT row's HEAD comes first** (`head.rs`, `prefetchHead`): its
//!   first six seconds, one ~48 KB file, on the same `Prefetch` lane, before
//!   its whole file — what makes the next tap sound at once where the whole
//!   file could not arrive. Never for a row on the device, an upload or a
//!   YouTube hit (`playcache.js#streamable`), and never twice.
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
    /// The server can have a head for it: a catalogue title, not an upload,
    /// an episode or a YouTube hit (`playcache.js#streamable`).
    pub head: bool,
}

/// What the warmer is doing, compared by value so the same plan offered again
/// (every job of the worker offers it) costs nothing.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
struct Plan {
    rows: Vec<Wanted>,
    quality: Option<nz_api::Quality>,
}

impl Plan {
    /// Whether `fresh` asks for the same work, give or take a step DOWN of the
    /// rung. Auto stepping down (the link got worse) must not throw away the
    /// title being fetched — on that very link a second start from zero is the
    /// worst answer — so the running batch keeps going and reads the new rung
    /// for the rows after it. A step UP (the person raised the quality)
    /// restarts: what is kept would no longer satisfy the ask.
    fn same_work_as(&self, fresh: &Plan) -> bool {
        self.rows == fresh.rows
            && match (self.quality, fresh.quality) {
                (Some(old), Some(new)) => new <= old,
                (old, new) => old == new,
            }
    }
}

/// What the single worker reads and the player writes, under one lock.
#[derive(Default)]
struct State {
    plan: Plan,
    /// « Précharger » is on: the network may be used.
    fetch: bool,
    /// How many of the plan's rows are wanted (`cache.prefetchCount`).
    count: usize,
    /// A worker task is alive (it clears this, under the lock, when it ends).
    running: bool,
    /// The row being fetched RIGHT NOW. A plan that still holds it lets the
    /// fetch finish: a queue that merely slid by one (the next title started)
    /// must not throw away the half of the title already received.
    inflight: Option<String>,
    /// Rows already handled since the plan was last reset (kept, failed or
    /// found on the device): never asked twice.
    tried: std::collections::HashSet<String>,
    /// Bytes this worker published for the rows still in the plan: what the
    /// batch's budget counts.
    kept: std::collections::HashMap<String, u64>,
}

impl State {
    fn wanted(&self) -> impl Iterator<Item = (usize, &Wanted)> {
        self.plan.rows.iter().take(self.count).enumerate()
    }

    fn holds(&self, id: &str) -> bool {
        self.wanted().any(|(_, row)| row.id == id)
    }
}

pub(crate) struct Warmer {
    core: Arc<Core>,
    runtime: tokio::runtime::Handle,
    /// Bumped by `cancel` and by a step UP of the rung: the fetch running
    /// then ends at its next chunk.
    generation: Arc<AtomicU64>,
    state: Arc<Mutex<State>>,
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
            state: Arc::new(Mutex::new(State::default())),
            on_published,
            delay: START_DELAY,
            ram,
        }
    }

    /// Abandons whatever is running (a new queue, the app closing), and lets
    /// go of the RAM slot.
    pub(crate) fn cancel(&self) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        {
            let mut state = lock(&self.state);
            state.plan = Plan::default();
            state.inflight = None;
            state.tried.clear();
            state.kept.clear();
        }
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
        let spawn = {
            let mut state = lock(&self.state);
            if state.plan.same_work_as(&fresh) {
                // A lower rung is taken by the worker already running.
                state.plan.quality = fresh.quality;
                return;
            }
            if !playable {
                // The queue moved under a row still opening: whatever ran is for
                // rows that are no longer next. Start again once it plays.
                if !state.plan.rows.is_empty() {
                    state.plan = Plan::default();
                    state.inflight = None;
                    state.tried.clear();
                    state.kept.clear();
                    self.generation.fetch_add(1, Ordering::SeqCst);
                }
                return;
            }
            let raised = match (state.plan.quality, fresh.quality) {
                (Some(old), Some(new)) => new > old,
                _ => false,
            };
            // The person's own settings, read once per NEW plan (not per job).
            let kv = self.core.cache().kv();
            state.fetch = kv.get::<bool>("cache.prefetch").unwrap_or(true);
            state.count = if state.fetch {
                kv.get::<u32>("cache.prefetchCount")
                    .unwrap_or(1)
                    .clamp(1, crate::settings::PREFETCH_MAX) as usize
            } else {
                1
            };
            state.plan = fresh;
            if raised {
                // What was kept at the old rung no longer satisfies the ask.
                state.tried.clear();
                state.kept.clear();
                state.inflight = None;
                self.generation.fetch_add(1, Ordering::SeqCst);
            } else {
                // Rows that left the plan are forgotten; a row that stayed
                // (the queue slid) keeps its place in the work already done.
                let ids: std::collections::HashSet<String> =
                    state.wanted().map(|(_, row)| row.id.clone()).collect();
                state.tried.retain(|id| ids.contains(id));
                state.kept.retain(|id, _| ids.contains(id));
            }
            if state.plan.rows.is_empty() || state.running {
                false
            } else {
                state.running = true;
                true
            }
        };
        if !spawn {
            return;
        }
        let worker = Worker {
            core: Arc::clone(&self.core),
            generation: Arc::clone(&self.generation),
            state: Arc::clone(&self.state),
            ram: Arc::clone(&self.ram),
            published: Arc::clone(&self.on_published),
        };
        let delay = self.delay;
        self.runtime.spawn(async move {
            tokio::time::sleep(delay).await;
            worker.run().await;
        });
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|err| err.into_inner())
}

/// The one task that fetches, title by title, nearest first, until the plan
/// has nothing left that is wanted.
struct Worker {
    core: Arc<Core>,
    generation: Arc<AtomicU64>,
    state: Arc<Mutex<State>>,
    ram: Arc<super::ram::NextInRam>,
    published: Arc<dyn Fn(String) + Send + Sync>,
}

/// What the worker takes from the plan for one row.
struct Job {
    id: String,
    place: usize,
    quality: nz_api::Quality,
    fetch: bool,
    head: bool,
    mine: u64,
}

impl Worker {
    /// The next wanted row nobody handled yet, or `None` (and the worker ends,
    /// under the same lock an `offer` takes, so none is left unserved).
    fn next(&self, budget: u64) -> Option<Job> {
        let mut state = lock(&self.state);
        let spent: u64 = state.kept.values().sum();
        let pick = if spent >= budget {
            None
        } else {
            state
                .wanted()
                .find(|(_, row)| !state.tried.contains(&row.id))
                .map(|(place, row)| (place, row.id.clone()))
        };
        let Some((place, id)) = pick else {
            state.running = false;
            state.inflight = None;
            return None;
        };
        state.tried.insert(id.clone());
        state.inflight = Some(id.clone());
        let head = state
            .plan
            .rows
            .get(place)
            .is_some_and(|row| row.head && row.id == id);
        Some(Job {
            id,
            place,
            head,
            quality: state.plan.quality.unwrap_or_default(),
            fetch: state.fetch,
            mine: self.generation.load(Ordering::SeqCst),
        })
    }

    /// The fetch of `id` goes on while the plan still wants it and nothing
    /// cancelled the batch.
    fn still_wanted(&self, job: &Job) -> bool {
        self.generation.load(Ordering::SeqCst) == job.mine && lock(&self.state).holds(&job.id)
    }

    fn end(&self) {
        let mut state = lock(&self.state);
        state.running = false;
        state.inflight = None;
    }

    async fn run(self) {
        let core = Arc::clone(&self.core);
        let cache = core.cache();
        let cap = cache
            .kv()
            .get::<i64>(nz_offline::PLAY_CACHE_CAP_KEY)
            .filter(|cap| *cap > 0)
            .unwrap_or(nz_offline::DEFAULT_PLAY_CACHE_CAP);
        let budget = (cap as f64 * BUDGET_SHARE) as u64;
        while let Some(job) = self.next(budget) {
            let current = || self.still_wanted(&job);
            if !current() {
                continue;
            }
            let Ok(api) = core.api() else {
                // Offline: nothing to fetch, and nothing to wait for. The row
                // is not marked: the next offer tries it again.
                lock(&self.state).tried.remove(&job.id);
                self.end();
                return;
            };
            let track = nz_model::TrackId::new(job.id.clone());
            let quality = job.quality;
            if let Some((path, download)) = on_device(&core, &track, quality) {
                if job.place == 0 && !self.ram.holds(&job.id) {
                    keep_file_in_ram(&self.ram, &job.id, quality, download, path, &current).await;
                }
                continue;
            }
            if !job.fetch {
                self.end();
                return;
            }
            // The HEAD first, for the next row only: a finished ~48 KB file is
            // what the next tap costs, and it arrives long before the whole
            // file could. Sequential, never beside it: one link, one read.
            if job.place == 0 && job.head && !super::head::cached(cache, &job.id) {
                match super::head::fetch(&api, cache, &job.id, nz_api::Lane::Prefetch, &current)
                    .await
                {
                    super::head::Fetched::Kept(bytes) => {
                        tracing::debug!(id = %job.id, bytes, "next title's head kept on the device");
                    }
                    super::head::Fetched::Missed => {}
                    super::head::Fetched::Offline => {
                        lock(&self.state).tried.remove(&job.id);
                        self.end();
                        return;
                    }
                }
                if !current() {
                    continue;
                }
            }
            let lane = if job.place == 0 {
                nz_api::Lane::Prefetch
            } else {
                nz_api::Lane::Bulk
            };
            let scratch = scratch_path(&cache.audio_dir(), &job.id, quality, job.mine);
            let mut attempt = 0;
            // The NEXT row's body is also kept in memory while it is written.
            let mut kept: Option<Vec<u8>>;
            let fetched = loop {
                attempt += 1;
                kept = (job.place == 0).then(Vec::new);
                match fetch(&api, &track, quality, lane, &scratch, &current, &mut kept).await {
                    Ok(bytes) => break Some(bytes),
                    Err(Failure::Wait(seconds)) if attempt < ATTEMPTS && current() => {
                        tokio::time::sleep(Duration::from_secs(u64::from(seconds.clamp(2, 30))))
                            .await;
                    }
                    Err(Failure::Stop) => {
                        let _ = std::fs::remove_file(&scratch);
                        if current() {
                            // The link is gone, not the plan: stop, and let
                            // the next offer try this row again.
                            lock(&self.state).tried.remove(&job.id);
                            self.end();
                            return;
                        }
                        break None;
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
                continue;
            }
            if super::publish_spool(cache, &job.id, quality, &scratch, bytes) {
                tracing::debug!(id = %job.id, bytes, place = job.place, "upcoming title kept on the device");
                if let Some(body) = kept.take().filter(|body| body.len() as u64 == bytes)
                    && current()
                    && self.ram.put(&job.id, Some(quality), body)
                {
                    tracing::debug!(id = %job.id, bytes, "next title kept in RAM");
                }
                (self.published)(job.id.clone());
                let mut state = lock(&self.state);
                if state.holds(&job.id) {
                    state.kept.insert(job.id.clone(), bytes);
                }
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
        .lookup_at_least(track, quality, false)
        .ok()
        .flatten()
        .map(|(path, _)| (path, false))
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

#[cfg(test)]
mod tests {
    use super::*;

    fn plan(ids: &[&str], quality: nz_api::Quality) -> Plan {
        Plan {
            rows: ids
                .iter()
                .map(|id| Wanted {
                    id: (*id).into(),
                    head: true,
                })
                .collect(),
            quality: Some(quality),
        }
    }

    /// Auto stepping DOWN must not abandon the title being fetched; the person
    /// raising the quality, or the queue changing, must.
    #[test]
    fn a_step_down_of_the_rung_is_the_same_work_and_a_step_up_is_not() {
        use nz_api::Quality::{Flac, Opus64, Opus320};
        let running = plan(&["b", "c"], Opus320);
        assert!(running.same_work_as(&plan(&["b", "c"], Opus320)));
        assert!(running.same_work_as(&plan(&["b", "c"], Opus64)));
        assert!(!running.same_work_as(&plan(&["b", "c"], Flac)));
        assert!(!running.same_work_as(&plan(&["c", "d"], Opus320)));
        assert!(!Plan::default().same_work_as(&plan(&["b"], Opus320)));
    }

    /// The state hands rows out title by title, nearest first, none twice.
    #[test]
    fn rows_are_wanted_nearest_first_and_only_within_the_count() {
        let mut state = State {
            plan: plan(&["b", "c", "d"], nz_api::Quality::Opus128),
            count: 2,
            ..State::default()
        };
        let order: Vec<&str> = state.wanted().map(|(_, row)| row.id.as_str()).collect();
        assert_eq!(order, ["b", "c"]);
        assert!(state.holds("c") && !state.holds("d"));
        // The queue slid by one: « c » is now first and still wanted.
        state.plan = plan(&["c", "d", "e"], nz_api::Quality::Opus128);
        assert_eq!(state.wanted().next().map(|(place, _)| place), Some(0));
        assert!(state.holds("c") && state.holds("d") && !state.holds("b"));
    }
}
