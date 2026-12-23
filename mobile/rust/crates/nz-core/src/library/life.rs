//! The person's playlist LIST (`GET /api/me/playlists`) over its life, the way
//! the SPA keeps its `playlists` store (`webapp/src/lib/actions.js`), so the
//! phone sends the server the same requests (`webapp/test/wire/contracts/
//! playlists/*.json`, `tests/wire_playlists.rs`).
//!
//! | Here | The SPA |
//! |---|---|
//! | [`Core::playlist_list_now`] | `userPlaylists(false)`: the kept list, **0 requests**, or ONE request shared by every caller |
//! | [`Core::invalidate_playlists`] | `invalidatePlaylists()`: one refetch [`REFRESH_DELAY`] after the LAST write (debounced) |
//! | a read while an invalidation waits | `userPlaylists(true)`: the refetch now, the timer cancelled — still one GET |
//! | [`Core::refresh_playlists_if_stale`] | `refreshPlaylistsIfStale()` on focus: at most once per [`FOCUS_AGE`] |
//! | the warm, after each list that arrives | `warmPlaylists(list)`: [`WARM_START_DELAY`], then `/me/favorites` and the first [`WARM_MAX`] playlists, one at a time, [`WARM_GAP`] apart, skipping a copy younger than [`WARM_MAX_AGE`], `X-NS-Background` |
//! | [`ListLife::reset`] | another account: nothing of the last one's list survives |
//!
//! Why in the core and not in a screen: the request a write owes the server
//! (the list's track counts and titles changed) is the CORE's to send, whatever
//! screen is on top — the Kotlin Library used to re-read only when it was shown
//! again, and nothing re-read on a return to the foreground (inventory rows 2-4,
//! `docs/parity/01-playlists.md`).
//!
//! The tasks this module starts (the timer, the shared request, the warm) hold
//! no `Core`: they take a [`Ctx`] — the client, the meter, the cache and the
//! account's corner of the cache directory — when they start, and a
//! `generation` tells them the account changed under them.

use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime};

use nz_api::{Api, ApiError, Lane};
use nz_cache::Cache;
use nz_model::PlaylistList;
use tokio::runtime::Handle;
use tokio::sync::{Notify, watch};

use super::{TAG_LIBRARY, TAG_WARM, store, wire};
use crate::core::{Core, CoreError, Meter};

/// `PLAYLIST_REFRESH_DELAY`: a write's refetch waits this long after the LAST
/// write, so ten titles added one by one cost one `GET /me/playlists`.
pub const REFRESH_DELAY: Duration = Duration::from_millis(600);
/// `PLAYLIST_FOCUS_AGE`: a return to the app re-reads a list older than this.
pub const FOCUS_AGE: Duration = Duration::from_secs(60);
/// `WARM_START_DELAY`: the screens the person looks at load first.
pub const WARM_START_DELAY: Duration = Duration::from_secs(10);
/// `WARM_GAP`: between two warmed pages.
pub const WARM_GAP: Duration = Duration::from_millis(1500);
/// `WARM_BUSY_GAP`: after the server said « busy » (503).
pub const WARM_BUSY_GAP: Duration = Duration::from_secs(5);
/// `WARM_MAX`: how many playlists one warm reads at most.
pub const WARM_MAX: usize = 25;
/// `WARM_MAX_AGE`: a copy younger than this is not read again.
pub const WARM_MAX_AGE: Duration = Duration::from_secs(24 * 60 * 60);

/// The favourites, warmed first: the list people open offline most.
const FAVORITES_PATH: &str = "/me/favorites";

/// The list's state, one per core.
#[derive(Default)]
pub struct ListLife {
    state: Mutex<State>,
    /// One writer of the device's copy at a time, in the order the memory took
    /// them ([`ListLife::on_disk`]).
    disk: Mutex<()>,
    /// Rung when a timer or a request ends ([`Core::playlists_settled`]).
    settled: Notify,
    /// [`Core::set_warm_pace`]: a test's delays for ONE warm, `None` in the app.
    pace: Mutex<Option<(Duration, Duration)>>,
}

#[derive(Default)]
struct State {
    /// Bumped by [`ListLife::reset`]: a task of an older generation changes
    /// nothing.
    generation: u64,
    /// The last list the server answered (or a folder write patched).
    memo: Option<Arc<PlaylistList>>,
    /// An invalidation waits: the memo is not served as fresh.
    stale: bool,
    /// Bumped by every invalidation: a request that left before the last one
    /// answers what the server had BEFORE that write.
    epoch: u64,
    /// The folder writes under way ([`ListLife::writing`]).
    writing: u32,
    /// Bumped by every LOCAL change of the list and by the end of every folder
    /// write: an answer that flew beside one is older than what the person did,
    /// and is dropped instead of taking it back.
    patches: u64,
    /// An answer was dropped: ONE read owes the truth once the writes are over.
    owed: Option<Ctx>,
    inflight: Option<Flight>,
    /// The armed refresh (its token, to know a fired timer is still the one).
    timer: Option<(u64, tokio::task::AbortHandle)>,
    next_id: u64,
    /// `playlistsTouchedAt`: when the list was last ASKED for.
    touched: Option<Instant>,
    warming: bool,
    /// The runtime the first request ran on: what a call from Kotlin's main
    /// thread ([`Core::refresh_playlists_if_stale`]) spawns on.
    runtime: Option<Handle>,
}

type Answer = Option<Result<Arc<PlaylistList>, CoreError>>;

struct Flight {
    id: u64,
    epoch: u64,
    answer: watch::Receiver<Answer>,
}

/// What a task the core starts needs, taken when it starts.
#[derive(Clone)]
pub(crate) struct Ctx {
    api: Arc<Api>,
    meter: Arc<Meter>,
    cache: Cache,
    place: store::Place,
    /// The picker's copy (`actions/store.rs`) of the same body.
    picker_dir: PathBuf,
    picker_owner: String,
}

impl Ctx {
    fn of(core: &Core) -> Result<Ctx, CoreError> {
        Ok(Ctx {
            api: core.api()?,
            meter: core.shared_meter(),
            cache: core.cache().clone(),
            place: store::Place::of(core),
            picker_dir: core.config().cache_dir.clone(),
            picker_owner: crate::actions::store::owner_of(core),
        })
    }
}

/// A request about to leave: the caller spawns `job` (or awaits it inline).
struct Launch {
    answer: watch::Receiver<Answer>,
    job: std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send>>,
}

fn lock(mutex: &Mutex<State>) -> MutexGuard<'_, State> {
    mutex.lock().unwrap_or_else(|err| err.into_inner())
}

impl ListLife {
    /// Another account (a logout, another person signing in, another server):
    /// the list, the timer, the request in flight and the warm are the last
    /// person's, and none of them may answer for the next one.
    pub fn reset(&self) {
        let mut state = lock(&self.state);
        if let Some((_, timer)) = state.timer.take() {
            timer.abort();
        }
        let generation = state.generation + 1;
        let runtime = state.runtime.take();
        *state = State {
            generation,
            runtime,
            ..State::default()
        };
        drop(state);
        self.settled.notify_waiters();
    }

    /// How long the warm waits before its first read, and between two of them.
    fn warm_pace(&self) -> (Duration, Duration) {
        let asked = self
            .pace
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take();
        asked.unwrap_or((WARM_START_DELAY, WARM_GAP))
    }

    pub(super) fn generation(&self) -> u64 {
        lock(&self.state).generation
    }

    /// Starts ONE request, under the caller's lock: the timer is cancelled (this
    /// IS the refresh it waited for), the list is "touched".
    fn begin(self: &Arc<Self>, state: &mut State, ctx: Ctx) -> Launch {
        if let Some((_, timer)) = state.timer.take() {
            timer.abort();
        }
        state.touched = Some(Instant::now());
        state.next_id += 1;
        let id = state.next_id;
        let generation = state.generation;
        let epoch = state.epoch;
        let patches = state.patches;
        let (sender, answer) = watch::channel(None);
        state.inflight = Some(Flight {
            id,
            epoch,
            answer: answer.clone(),
        });
        let life = Arc::clone(self);
        let job = Box::pin(async move {
            let fetched = fetch(&ctx).await;
            let answer = life.landed(id, (generation, epoch, patches), fetched, &ctx);
            // `None`: dropped with nothing held to say instead; the caller asks again.
            if let Some(answer) = answer {
                let _ = sender.send(Some(answer));
            }
        });
        Launch { answer, job }
    }

    /// The request `id` answered. What its callers hear: the answer, or the list
    /// as the person left it when they changed it meanwhile.
    fn landed(
        self: &Arc<Self>,
        id: u64,
        (generation, epoch, patches): (u64, u64, u64),
        fetched: Result<(String, Arc<PlaylistList>), CoreError>,
        ctx: &Ctx,
    ) -> Option<Result<Arc<PlaylistList>, CoreError>> {
        // Taken before the state: the copy is written in the memory's order.
        let _disk = self
            .disk
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let mut state = lock(&self.state);
        if state.generation != generation {
            return Some(fetched.map(|(_, list)| list));
        }
        if state.inflight.as_ref().map(|flight| flight.id) == Some(id) {
            state.inflight = None;
        }
        if fetched.is_ok() && (state.patches != patches || state.writing > 0) {
            state.stale = true;
            state.owed = Some(ctx.clone());
            self.settle(&mut state);
            let held = state.memo.clone();
            drop(state);
            self.settled.notify_waiters();
            return held.map(Ok);
        }
        let body = fetched.as_ref().ok().map(|(body, _)| body.clone());
        let answer = fetched.map(|(_, list)| list);
        if let Ok(list) = &answer {
            state.memo = Some(Arc::clone(list));
            // A write landed while this request flew: its answer is older than
            // the write, and the refresh the write armed still runs.
            if state.epoch == epoch {
                state.stale = false;
            }
            // `userPlaylists` → `warmPlaylists(list)` on every list that
            // arrives; one warm at a time (`warming`), none for an empty list.
            if !state.warming && !list.playlists.is_empty() && ctx.api.is_online() {
                let runtime = Handle::try_current().ok().or_else(|| state.runtime.clone());
                if let Some(runtime) = runtime {
                    state.warming = true;
                    let ids: Vec<String> = list
                        .playlists
                        .iter()
                        .take(WARM_MAX)
                        .map(|playlist| playlist.id.as_str().to_owned())
                        .collect();
                    runtime.spawn(warm(Arc::clone(self), ctx.clone(), generation, ids));
                }
            }
        }
        drop(state);
        if let Some(body) = body
            && let Err(cause) = store::write_for(&ctx.place, store::PLAYLISTS, "", &body)
        {
            tracing::debug!(%cause, "a library cache file was not written");
        }
        self.settled.notify_waiters();
        Some(answer)
    }

    /// Writes the device's copy after the memory took the same change.
    pub(super) fn on_disk<T>(&self, write: impl FnOnce() -> T) -> T {
        let _disk = self
            .disk
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        write()
    }

    /// A folder write starts: until the guard drops, no answer replaces the list.
    pub(super) fn writing(self: &Arc<Self>) -> Writing {
        let mut state = lock(&self.state);
        state.writing += 1;
        Writing {
            generation: state.generation,
            life: Arc::clone(self),
        }
    }

    /// The writes are over and an answer was dropped beside them: one read,
    /// [`REFRESH_DELAY`] from now, unless one is armed already.
    fn settle(self: &Arc<Self>, state: &mut State) {
        if state.writing > 0 {
            return;
        }
        if let Some(ctx) = state.owed.take()
            && state.timer.is_none()
        {
            self.arm(state, ctx);
        }
    }

    /// The memo, fresh or not.
    fn kept(&self) -> Option<Arc<PlaylistList>> {
        lock(&self.state).memo.clone()
    }

    /// A folder write rewrote the list locally (`actions.js` patches its
    /// stores, it does not refetch): the memo follows, staleness unchanged.
    fn patch(&self, list: PlaylistList) {
        let mut state = lock(&self.state);
        state.patches += 1;
        // Nothing read yet (the copy on disk was patched): the next read asks.
        if state.memo.is_none() {
            state.stale = true;
        }
        state.memo = Some(Arc::new(list));
    }

    /// `removePlaylistLocal(id)`: a playlist found gone leaves the list now,
    /// before the refetch that follows it.
    fn remove(&self, id: &str) {
        let mut state = lock(&self.state);
        state.patches += 1;
        if let Some(memo) = state.memo.as_ref() {
            let mut list = PlaylistList::clone(memo);
            list.playlists.retain(|playlist| playlist.id.as_str() != id);
            state.memo = Some(Arc::new(list));
        }
    }

    /// The memo before an optimistic write, put back when the write fails.
    fn restore(&self, list: Option<Arc<PlaylistList>>) {
        let mut state = lock(&self.state);
        state.patches += 1;
        if state.memo.is_some() {
            state.memo = list;
        }
    }

    /// `invalidatePlaylists()`: the memo is no longer fresh, and ONE refetch
    /// leaves [`REFRESH_DELAY`] after the last call.
    fn invalidate(self: &Arc<Self>, ctx: Option<Ctx>) {
        let mut state = lock(&self.state);
        state.epoch += 1;
        state.stale = true;
        if let Some((_, timer)) = state.timer.take() {
            timer.abort();
        }
        // No client (offline): the next read refetches.
        if let Some(ctx) = ctx {
            self.arm(&mut state, ctx);
        }
    }

    /// ONE refetch, [`REFRESH_DELAY`] from now (without a runtime, the next
    /// read refetches).
    fn arm(self: &Arc<Self>, state: &mut State, ctx: Ctx) {
        let Some(runtime) = Handle::try_current().ok().or_else(|| state.runtime.clone()) else {
            return;
        };
        if state.runtime.is_none() {
            state.runtime = Some(runtime.clone());
        }
        state.next_id += 1;
        let token = state.next_id;
        let life = Arc::clone(self);
        let task = runtime.spawn(async move {
            tokio::time::sleep(REFRESH_DELAY).await;
            life.fire(token, ctx);
        });
        state.timer = Some((token, task.abort_handle()));
    }

    /// The timer `token` ran out: `userPlaylists(true)`.
    fn fire(self: &Arc<Self>, token: u64, ctx: Ctx) {
        let launch = {
            let mut state = lock(&self.state);
            match state.timer {
                Some((armed, _)) if armed == token => state.timer = None,
                _ => return,
            }
            let joinable = state
                .inflight
                .as_ref()
                .is_some_and(|flight| flight.epoch == state.epoch);
            (!joinable).then(|| self.begin(&mut state, ctx))
        };
        match launch {
            Some(launch) => {
                tokio::spawn(launch.job);
            }
            None => self.settled.notify_waiters(),
        }
    }

    /// Nothing armed, nothing in flight (the warm aside).
    fn idle(&self) -> bool {
        let state = lock(&self.state);
        state.timer.is_none() && state.inflight.is_none()
    }
}

/// A folder write under way ([`ListLife::writing`]).
#[must_use]
pub(super) struct Writing {
    generation: u64,
    life: Arc<ListLife>,
}

impl Drop for Writing {
    fn drop(&mut self) {
        let mut state = lock(&self.life.state);
        if state.generation != self.generation {
            return;
        }
        state.writing = state.writing.saturating_sub(1);
        // A read that left during the write may not know of it either.
        state.patches += 1;
        self.life.settle(&mut state);
    }
}

impl Core {
    /// `userPlaylists(false)`: the list this process holds, **0 requests**; or,
    /// the first time and after a write, ONE `GET /me/playlists` that every
    /// caller asking meanwhile shares. A read made while a write's refresh is
    /// armed IS that refresh (the timer is cancelled): still one GET.
    pub(crate) async fn playlist_list_now(&self) -> Result<Arc<PlaylistList>, CoreError> {
        let life = Arc::clone(self.playlist_list());
        for _ in 0..3 {
            // The gate first, memo or not: a dead link answers `Offline` before
            // anything (the screen keeps its copy and prints the cause), as the
            // core's every other read does (rule 3).
            let ctx = Ctx::of(self)?;
            let (answer, launch, generation) = {
                let mut state = lock(&life.state);
                if let Some(memo) = state.memo.as_ref()
                    && !state.stale
                {
                    return Ok(Arc::clone(memo));
                }
                let generation = state.generation;
                match state.inflight.as_ref() {
                    // A request that left after the last write answers for it.
                    Some(flight) if flight.epoch == state.epoch => {
                        (flight.answer.clone(), None, generation)
                    }
                    _ => {
                        if let Ok(runtime) = Handle::try_current()
                            && state.runtime.is_none()
                        {
                            state.runtime = Some(runtime);
                        }
                        let launch = life.begin(&mut state, ctx);
                        (launch.answer.clone(), Some(launch.job), generation)
                    }
                }
            };
            if let Some(job) = launch {
                match Handle::try_current() {
                    // Spawned: a screen that goes away mid-request does not take
                    // the shared answer down with it.
                    Ok(runtime) => {
                        runtime.spawn(job);
                    }
                    Err(_) => job.await,
                }
            }
            let mut answer = answer;
            let got = answer
                .wait_for(Option::is_some)
                .await
                .ok()
                .and_then(|answer| answer.clone());
            match got {
                Some(answer) if life.generation() == generation => return answer,
                // The request died, or another account signed in meanwhile.
                _ => continue,
            }
        }
        Err(CoreError::Internal {
            detail: "la liste des playlists n'a pas pu être lue".to_owned(),
        })
    }

    /// The list this process holds, fresh or not — memory, no request.
    pub(crate) fn kept_playlist_list(&self) -> Option<Arc<PlaylistList>> {
        self.playlist_list().kept()
    }

    /// A folder write changed the list locally; the memo follows it.
    pub(crate) fn patch_playlist_list(&self, list: PlaylistList) {
        self.playlist_list().patch(list);
    }

    /// `removePlaylistLocal(id)`: the playlist is gone (a write met its `404`);
    /// every list drops it now, and [`Core::invalidate_playlists`] refetches.
    pub(crate) fn forget_playlist_locally(&self, id: &str) {
        self.playlist_list().remove(id);
    }

    /// Puts back the memo a refused folder write had patched.
    pub(crate) fn restore_playlist_list(&self, list: Option<Arc<PlaylistList>>) {
        self.playlist_list().restore(list);
    }

    /// `invalidatePlaylists()`: a write changed what `/me/playlists` answers
    /// (a title, a count, a list gone). One refetch follows [`REFRESH_DELAY`]
    /// after the last write; a read before that sends it at once.
    ///
    /// Called after exactly the writes the SPA invalidates after — create, add
    /// (picker and page), rename, remove, delete, leave, an import kept, a
    /// replacement or a deletion of titles, a Deezer sync that ended — and NOT
    /// after a reorder or a folder write, which patch the list instead.
    pub(crate) fn invalidate_playlists(&self) {
        let ctx = Ctx::of(self).ok();
        self.playlist_list().invalidate(ctx);
    }

    /// The same for a task that holds no `Core`: what it needs, taken now.
    pub(crate) fn playlists_invalidator(&self) -> impl Fn() + Send + Sync + use<> {
        let ctx = Ctx::of(self).ok();
        let life = Arc::clone(self.playlist_list());
        move || life.invalidate(ctx.clone())
    }

    /// `refreshPlaylistsIfStale()`: the app came back to the foreground. One
    /// `GET /me/playlists` when a list was read before, none is in flight, the
    /// link is up and the last ask is older than [`FOCUS_AGE`] — a list shared
    /// with the person while the app was away appears without a reload, and a
    /// flaky link never turns « come back » into a request per visit.
    ///
    /// Never blocks: called from Kotlin's main thread, it spawns on the runtime
    /// the list was first read on.
    pub fn refresh_playlists_if_stale(&self) {
        // `api()` answers `Offline` with no link: never offline (`get(online)`).
        let Ok(ctx) = Ctx::of(self) else {
            return;
        };
        let life = Arc::clone(self.playlist_list());
        let launch = {
            let mut state = lock(&life.state);
            if state.memo.is_none() || state.inflight.is_some() {
                return;
            }
            if state
                .touched
                .is_some_and(|touched| touched.elapsed() < FOCUS_AGE)
            {
                return;
            }
            let Some(runtime) = Handle::try_current().ok().or_else(|| state.runtime.clone()) else {
                return;
            };
            (life.begin(&mut state, ctx), runtime)
        };
        let (launch, runtime) = launch;
        runtime.spawn(launch.job);
    }

    /// The NEXT warm's two delays, for a test that needs that warm over before
    /// what it measures; the ones after it keep [`WARM_START_DELAY`] and
    /// [`WARM_GAP`], which are the person's. The app never calls this.
    #[doc(hidden)]
    pub fn set_warm_pace(&self, start: Duration, gap: Duration) {
        let life = self.playlist_list();
        *life.pace.lock().unwrap_or_else(|err| err.into_inner()) = Some((start, gap));
    }

    /// Waits until no refresh of the list is armed or in flight (the warm
    /// aside): for a test or a measure that counts what ONE action cost.
    pub async fn playlists_settled(&self) {
        let life = Arc::clone(self.playlist_list());
        loop {
            let notified = life.settled.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if life.idle() {
                return;
            }
            notified.await;
        }
    }
}

/// `GET /api/me/playlists` on the `User` lane (the SPA's refetch is a plain
/// request), kept on the device for the Library and the picker, counted under
/// [`TAG_LIBRARY`].
async fn fetch(ctx: &Ctx) -> Result<(String, Arc<PlaylistList>), CoreError> {
    let api = ctx.api.with_tag(TAG_LIBRARY);
    let before = totals(&api, TAG_LIBRARY);
    let answer = async {
        let body = wire::fetch_playlists(&api).await?;
        // The picker's copy is written before the parse (`menu_playlists`'s
        // rule): a body this build cannot read is what the next one may read.
        if let Err(cause) = crate::actions::store::write_playlists_for(
            &ctx.cache,
            &ctx.picker_dir,
            &ctx.picker_owner,
            &body,
        ) {
            tracing::debug!(%cause, "the picker's playlist copy was not kept");
        }
        let parsed = wire::parse_playlists(&body)?;
        Ok::<_, CoreError>((body, Arc::new(parsed)))
    }
    .await;
    book(&ctx.meter, &api, TAG_LIBRARY, before);
    answer
}

/// `warmPlaylists(list)`: once a list arrived, the favourites and the first
/// [`WARM_MAX`] playlists are read into the device's offline copy, one at a
/// time, on the `Bulk` lane — `X-NS-Background: 1` (the SPA's `WARM_REQUEST`),
/// and the lane's gate is `whenClear()`: nothing starts while the person's own
/// requests use the link (rule 1).
async fn warm(life: Arc<ListLife>, ctx: Ctx, generation: u64, ids: Vec<String>) {
    struct Done(Arc<ListLife>, u64);
    impl Drop for Done {
        fn drop(&mut self) {
            let mut state = lock(&self.0.state);
            if state.generation == self.1 {
                state.warming = false;
            }
        }
    }
    let _done = Done(Arc::clone(&life), generation);
    let (start, pause) = life.warm_pace();
    tokio::time::sleep(start).await;
    let api = ctx.api.with_tag(TAG_WARM);
    let paths = std::iter::once(FAVORITES_PATH.to_owned())
        .chain(ids.iter().map(|id| format!("/playlist/{}", encode(id))));
    for path in paths {
        if life.generation() != generation || !api.is_online() {
            break;
        }
        if age(&ctx, &path).is_some_and(|age| age < WARM_MAX_AGE) {
            continue;
        }
        let before = totals(&api, TAG_WARM);
        let answer = warm_one(&ctx, &api, &path).await;
        book(&ctx.meter, &api, TAG_WARM, before);
        // « busy »: the server keeps its threads for somebody who waits.
        let gap = match answer {
            Err(ApiError::Busy { .. } | ApiError::Http { status: 503, .. }) => WARM_BUSY_GAP,
            Err(error) => {
                // One unreachable playlist must not stop the rest.
                tracing::debug!(%error, path, "a warm read failed");
                pause
            }
            Ok(()) => pause,
        };
        tokio::time::sleep(gap).await;
    }
}

/// One warmed path: the response cache keeps it (`api.get` caches on
/// success; `cached_playlist` paints it offline), the favourites also as the
/// Library's own copy (`cached_favorites`). The client keeps its validator, so
/// the person's next open of that page revalidates (`If-None-Match`).
async fn warm_one(ctx: &Ctx, api: &Api, path: &str) -> Result<(), ApiError> {
    let body = api.bytes(Lane::Bulk, path).await?;
    let text = String::from_utf8_lossy(&body);
    if let Some(owner) = ctx.api.owner() {
        ctx.cache.put(&owner, path, &text);
    }
    if path == FAVORITES_PATH
        && let Err(cause) = store::write_for(&ctx.place, store::FAVORITES, "", &text)
    {
        tracing::debug!(%cause, "the warmed favourites were not kept");
    }
    Ok(())
}

/// `cacheAge(path)`: how old the device's copy is, `None` without one.
fn age(ctx: &Ctx, path: &str) -> Option<Duration> {
    let mut newest: Option<SystemTime> = ctx
        .api
        .owner()
        .and_then(|owner| ctx.cache.cached_at(&owner, path))
        .and_then(|ms| u64::try_from(ms).ok())
        .map(|ms| SystemTime::UNIX_EPOCH + Duration::from_millis(ms));
    if path == FAVORITES_PATH
        && let Some(written) = store::written_at(&ctx.place, store::FAVORITES, "")
    {
        newest = Some(newest.map_or(written, |kept| kept.max(written)));
    }
    newest.map(|at| SystemTime::now().duration_since(at).unwrap_or_default())
}

#[derive(Default, Clone, Copy)]
pub(crate) struct Totals {
    requests: u64,
    bytes_in: u64,
    bytes_out: u64,
}

pub(crate) fn totals(api: &Api, tag: &str) -> Totals {
    api.stats()
        .into_iter()
        .find(|row| row.tag == tag)
        .map(|row| Totals {
            requests: row.requests,
            bytes_in: row.bytes_in,
            bytes_out: row.bytes_out,
        })
        .unwrap_or_default()
}

/// Books what one call spent in the core's meter (`NzCore::stats`).
pub(crate) fn book(meter: &Meter, api: &Api, tag: &'static str, before: Totals) {
    let after = totals(api, tag);
    let requests = after.requests.saturating_sub(before.requests);
    if requests == 0 {
        return;
    }
    meter.record(
        tag,
        after.bytes_in.saturating_sub(before.bytes_in),
        after.bytes_out.saturating_sub(before.bytes_out),
    );
    for _ in 1..requests {
        meter.record(tag, 0, 0);
    }
}

/// `encodeURIComponent`, as `nz-api` builds `/playlist/<id>`: the warmed path
/// must be the page read's own, or its validator would not be found.
fn encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z'
            | b'a'..=b'z'
            | b'0'..=b'9'
            | b'-'
            | b'_'
            | b'.'
            | b'!'
            | b'~'
            | b'*'
            | b'\''
            | b'('
            | b')' => out.push(byte as char),
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

/// The rules the web recorder cannot record (a focus, a burst, two screens at
/// once, another account), on the library's fake server: counts, not times.
#[cfg(test)]
mod tests {
    use super::super::testing::configured;
    use super::*;

    const LIST: &str = "GET /api/me/playlists";

    /// Two screens asking at once (the Library and the picker): ONE request,
    /// one answer for both.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn two_reads_at_once_share_one_request() {
        let (server, _dir, core) = configured().await;
        let (one, two) = tokio::join!(core.playlist_list_now(), core.playlist_list_now());
        assert!(Arc::ptr_eq(&one.expect("one"), &two.expect("two")));
        assert_eq!(server.routes(), [LIST]);
        // And the next read is the memo.
        core.playlist_list_now().await.expect("the memo");
        assert_eq!(server.count(), 1);
    }

    /// Three writes in a row: ONE refetch, after the last (`invalidatePlaylists`
    /// is debounced); a read before the timer sends it at once, still ONE.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_burst_of_writes_costs_one_refetch() {
        let (server, _dir, core) = configured().await;
        core.playlist_list_now().await.expect("the first read");
        server.forget();
        for _ in 0..3 {
            core.invalidate_playlists();
        }
        core.playlists_settled().await;
        assert_eq!(server.routes(), [LIST], "one GET for three writes");

        server.forget();
        core.invalidate_playlists();
        core.playlist_list_now().await.expect("served at once");
        core.playlists_settled().await;
        assert_eq!(server.routes(), [LIST], "the read took the timer's place");
    }

    /// The foreground hook: nothing before a first read, nothing under 60 s,
    /// ONE request past it — and none while offline.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn the_focus_refresh_keeps_the_webs_sixty_seconds() {
        let (server, _dir, core) = configured().await;
        core.refresh_playlists_if_stale();
        core.playlists_settled().await;
        assert_eq!(server.count(), 0, "no list read yet: nothing to refresh");

        core.playlist_list_now().await.expect("the first read");
        server.forget();
        core.refresh_playlists_if_stale();
        core.playlists_settled().await;
        assert_eq!(server.count(), 0, "read a moment ago");

        let past = Instant::now() - FOCUS_AGE - Duration::from_secs(1);
        lock(&core.playlist_list().state).touched = Some(past);
        let accepted = server.accepted();
        core.set_network(crate::core::NetworkState::None);
        core.refresh_playlists_if_stale();
        core.playlists_settled().await;
        assert_eq!(server.accepted(), accepted, "offline: no socket");
        assert_eq!(server.count(), 0);

        core.set_network(crate::core::NetworkState::Wifi { metered: false });
        core.refresh_playlists_if_stale();
        core.playlists_settled().await;
        assert_eq!(server.routes(), [LIST], "past 60 s: one GET");
    }

    /// Another account: the memo, the timer and the flight are the last
    /// person's; the next read asks again.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn another_account_drops_the_list() {
        let (server, _dir, core) = configured().await;
        core.playlist_list_now().await.expect("the first read");
        core.invalidate_playlists();
        core.forget_liked();
        core.playlists_settled().await;
        assert_eq!(server.count(), 1, "the armed refresh died with the account");
        assert!(lock(&core.playlist_list().state).memo.is_none());
        core.playlist_list_now().await.expect("read again");
        assert_eq!(server.count(), 2);
    }

    /// What a person's device waits (the SPA's numbers): a test goes faster for
    /// the one warm it asked for, and for no other.
    #[test]
    fn the_warm_waits_ten_seconds_then_a_second_and_a_half_between_two_pages() {
        let life = ListLife::default();
        let normal = (Duration::from_secs(10), Duration::from_millis(1500));
        assert_eq!(life.warm_pace(), normal);
        let quick = (Duration::ZERO, Duration::from_millis(1));
        *life.pace.lock().expect("the pace") = Some(quick);
        assert_eq!(life.warm_pace(), quick);
        assert_eq!(life.warm_pace(), normal);
    }
}
