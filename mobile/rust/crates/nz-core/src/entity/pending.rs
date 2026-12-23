//! Hearts put on a playlist the server is still importing (`"pending": true` in
//! the answer of `POST /favorite/playlist`): `webapp/src/lib/pendinghearts.js`,
//! the same contract.
//!
//! The heart stays lit; `GET /favorites/pending` says how it ended. It is asked
//! only while THIS device remembers such a heart (per account, across a
//! restart): [`FIRST`] after the tap, the launch, the app shown again or the
//! link back, then further and further apart up to [`MAX`]. Never in the
//! background, offline or signed out, and on the `Bulk` lane (it yields, and
//! says `X-NS-Background`). A heart that is in the answer no more is done; one
//! that failed goes out and is said once. An expired session keeps what is
//! remembered, a logout forgets it.

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use nz_api::{Api, ApiError};
use nz_cache::Cache;
use tokio::runtime::Handle;

use super::PLAYLIST_STAR;
use crate::core::edits::Edits;
use crate::core::{Core, Meter};
use crate::library;

/// Before the first question.
#[cfg(not(test))]
const FIRST: Duration = Duration::from_secs(3);
/// The unit tests count questions; `tests/wire_playlists.rs` waits the real one.
#[cfg(test)]
const FIRST: Duration = Duration::from_millis(50);
const MAX: Duration = Duration::from_secs(60);

/// The tag its requests are counted under.
const TAG: &str = "hearts";

pub(super) fn later(delay: Duration) -> Duration {
    delay.mul_f64(1.7).min(MAX)
}

/// What the device remembers of one, by the playlist's Deezer id.
#[derive(Debug, Clone, Default, serde::Serialize, serde::Deserialize)]
struct Remembered {
    title: String,
}

type Hearts = BTreeMap<String, Remembered>;

/// Who tells the person (the shell: whatever page is open).
pub trait HeartSink: Send + Sync {
    /// The import of `id` ended. `error`: `None`, it is in the favourites;
    /// `Some`, it is not and the heart is out (empty: no cause known).
    fn import_ended(&self, id: &str, title: &str, error: Option<&str>);
}

#[derive(Default)]
pub(crate) struct PendingHearts {
    state: Mutex<State>,
    sink: Mutex<Option<Arc<dyn HeartSink>>>,
}

#[derive(Default)]
struct State {
    /// Moved by a logout: an answer still on its way is nobody's.
    visit: u64,
    next_token: u64,
    /// The task that asks, while there is something to ask.
    task: Option<(u64, tokio::task::AbortHandle)>,
    asking: bool,
    delay: Duration,
    /// Kept for a start from Kotlin's main thread (the app shown again).
    runtime: Option<Handle>,
}

/// What the task needs: it holds no `Core`.
struct Ctx {
    api: Arc<Api>,
    meter: Arc<Meter>,
    cache: Cache,
    owner: String,
    data_dir: PathBuf,
    edits: Arc<Edits>,
    refresh_playlists: Box<dyn Fn() + Send + Sync>,
}

fn key(owner: &str) -> String {
    format!("hearts.pending.{owner}")
}

fn load(cache: &Cache, owner: &str) -> Hearts {
    cache.kv().get(&key(owner)).unwrap_or_default()
}

fn save(cache: &Cache, owner: &str, hearts: &Hearts) {
    let kept = if hearts.is_empty() {
        cache.kv().delete(&key(owner)).map(|_| ())
    } else {
        cache.kv().set(&key(owner), hearts)
    };
    if let Err(error) = kept {
        // The server still finishes it; only its end may not be said.
        tracing::warn!(%error, "a pending heart was not kept");
    }
}

impl Core {
    pub fn subscribe_hearts(&self, sink: Arc<dyn HeartSink>) {
        *lock(&self.pending_hearts().sink) = Some(sink);
    }

    /// Whether this heart still waits for its playlist.
    pub(crate) fn heart_pending(&self, id: &str) -> bool {
        self.signed_in()
            .is_some_and(|owner| load(self.cache(), &owner).contains_key(id))
    }

    /// The server took a playlist's heart: it is waited for, or no longer.
    pub(super) fn note_playlist_heart(&self, visit: u64, id: &str, title: &str, importing: bool) {
        let (Some(owner), true) = (self.signed_in(), self.pending_hearts().visit() == visit) else {
            return;
        };
        // The server names it by its Deezer id, and so does the answer.
        let named = !id.is_empty() && id.bytes().all(|byte| byte.is_ascii_digit());
        {
            let _state = lock(&self.pending_hearts().state);
            let mut hearts = load(self.cache(), &owner);
            if importing && named {
                let title = title.to_owned();
                hearts.insert(id.to_owned(), Remembered { title });
            } else if hearts.remove(id).is_none() {
                return;
            }
            save(self.cache(), &owner, &hearts);
        }
        if importing {
            self.follow_pending_hearts();
        }
    }

    /// Something changed: the app shown or hidden, the link, who is signed in, a
    /// new heart. Asks again from [`FIRST`], or stops. No disk here (Kotlin's main
    /// thread): the task looks whether there is anything to ask.
    pub(crate) fn follow_pending_hearts(&self) {
        let hearts = self.pending_hearts();
        let ctx = self
            .signed_in()
            .filter(|_| self.is_foreground() && self.network().is_online())
            .zip(self.api_snapshot())
            .map(|(owner, api)| Ctx {
                api,
                meter: self.shared_meter(),
                cache: self.cache().clone(),
                owner,
                data_dir: self.config().data_dir.clone(),
                edits: self.shared_edits(),
                refresh_playlists: Box::new(self.playlists_invalidator()),
            });
        let mut state = lock(&hearts.state);
        if let Ok(runtime) = Handle::try_current() {
            state.runtime = Some(runtime);
        }
        state.delay = FIRST;
        let Some(ctx) = ctx else {
            state.stop();
            return;
        };
        // The presets changed offline leave on the same occasions.
        let person = self.me().filter(|me| me.remote.is_none());
        if let (Some(runtime), Some(me)) = (&state.runtime, person) {
            crate::audiofx::account::send_waiting(
                runtime,
                ctx.cache.clone(),
                Arc::clone(&ctx.api),
                me.user.id.to_string(),
            );
        }
        if state.asking {
            return; // the next question follows this one
        }
        state.stop();
        // None before the first call of the process: signing in follows.
        let Some(runtime) = state.runtime.clone() else {
            return;
        };
        state.next_token += 1;
        let token = state.next_token;
        let task = runtime.spawn(Arc::clone(hearts).run(ctx, token));
        state.task = Some((token, task.abort_handle()));
    }

    /// « Se déconnecter » (an expired session keeps them).
    pub(crate) fn purge_pending_hearts(&self) {
        let mut state = lock(&self.pending_hearts().state);
        state.visit += 1;
        state.stop();
        if let Some(owner) = self.signed_in() {
            save(self.cache(), &owner, &Hearts::new());
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl State {
    fn stop(&mut self) {
        self.asking = false;
        if let Some((_, task)) = self.task.take() {
            task.abort();
        }
    }

    fn runs(&self, token: u64) -> bool {
        self.task.as_ref().is_some_and(|(held, _)| *held == token)
    }
}

impl PendingHearts {
    pub(super) fn visit(&self) -> u64 {
        lock(&self.state).visit
    }

    /// The runtime the app's calls run on, for a task started from a thread that
    /// has none. `None` before the first call of the process.
    pub(crate) fn runtime(&self) -> Option<Handle> {
        lock(&self.state).runtime.clone()
    }

    async fn run(self: Arc<Self>, ctx: Ctx, token: u64) {
        loop {
            let delay = {
                let mut state = lock(&self.state);
                let delay = state.delay;
                state.delay = later(delay);
                delay
            };
            tokio::time::sleep(delay).await;
            {
                let mut state = lock(&self.state);
                if !state.runs(token) {
                    return;
                }
                if load(&ctx.cache, &ctx.owner).is_empty() {
                    state.stop();
                    return;
                }
                state.asking = true;
            }
            let marks = ctx.edits.marks(PLAYLIST_STAR);
            let answer = ctx.ask().await;
            let ended = {
                let mut state = lock(&self.state);
                if !state.runs(token) {
                    return;
                }
                state.asking = false;
                match answer {
                    Ok(answer) => ctx.settle(&marks, &answer),
                    // A server that knows nothing of it.
                    Err(ApiError::Http { status: 404, .. }) => {
                        ctx.settle(&marks, &nz_model::PendingFavorites::default())
                    }
                    Err(ApiError::Unauthorized) => {
                        state.stop(); // signing in again follows them
                        return;
                    }
                    Err(_) => Vec::new(), // the next one
                }
            };
            for (id, title, error) in ended {
                if error.is_none() {
                    (ctx.refresh_playlists)();
                }
                let sink = lock(&self.sink).clone();
                if let Some(sink) = sink {
                    sink.import_ended(&id, &title, error.as_deref());
                }
            }
        }
    }
}

impl Ctx {
    async fn ask(&self) -> Result<nz_model::PendingFavorites, ApiError> {
        let api = self.api.with_tag(TAG);
        let before = library::totals(&api, TAG);
        let answer = api.pending_favorites().await;
        library::book(&self.meter, &api, TAG, before);
        answer
    }

    /// Forgets the hearts whose import ended, and says which. One tapped since
    /// the question left is not settled by its answer.
    fn settle(
        &self,
        marks: &crate::core::edits::Marks,
        answer: &nz_model::PendingFavorites,
    ) -> Vec<(String, String, Option<String>)> {
        let mut hearts = load(&self.cache, &self.owner);
        let mut ended = Vec::new();
        hearts.retain(|id, heart| {
            if !self.edits.settled_among(marks, id) {
                return true;
            }
            let row = answer.pending.iter().find(|row| row.deezer_id == *id);
            let error = match row {
                Some(row) if row.state != "failed" => return true,
                Some(row) => Some(row.error.clone().unwrap_or_default()),
                None => None,
            };
            let title = row
                .and_then(|row| row.title.clone())
                .filter(|title| !title.is_empty())
                .unwrap_or_else(|| std::mem::take(&mut heart.title));
            ended.push((id.clone(), title, error));
            false
        });
        if !ended.is_empty() {
            save(&self.cache, &self.owner, &hearts);
        }
        for (id, _, error) in &ended {
            // An edit: a page read beside it was made before the end.
            let _edit = self.edits.begin(PLAYLIST_STAR, id);
            self.edits.leave(PLAYLIST_STAR, id, Some(error.is_none()));
            crate::playlist::write_star(&self.data_dir, id, error.is_none());
        }
        ended
    }
}
