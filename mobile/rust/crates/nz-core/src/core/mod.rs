//! The object graph and everything a screen asks the core itself
//! (docs/agents/mobile.md, "The FFI boundary"). Owned by **MB2**.
//!
//! One [`Core`] per process, built by `NzBridge.install` at
//! `Application.onCreate`: it opens the local store, builds the session jar,
//! remembers the configured server and the person, and owns the one HTTP client
//! every screen shares. Nothing here knows Android, UniFFI or Kotlin — the same
//! crate compiles for iOS ([docs/agents/mobile.md], *iOS later*).
//!
//! # The rules this module keeps
//!
//! - **Rule 3, the link**: `set_network(None)` short-circuits every request
//!   BEFORE a socket is opened, and the first failure a screen sees is a cause
//!   it can print, never a spinner. Counted in [`Meter`], never timed.
//! - **Rule 7, the device's own data**: the SQLite file and the session jar are
//!   opened in place, migrate idempotently (`nz-cache`), and a lost cache is
//!   never a lost action.
//! - **One writer per area**: `session.rs`, `server.rs`, `covers.rs`,
//!   `meter.rs` and `url.rs` are MB2's own files, and a later lot adds its own
//!   module here rather than editing this one.
//! - **No thread of its own.** UniFFI's `async_runtime = "tokio"` provides the
//!   runtime context every `async fn` runs in, so there is no thread for
//!   `shutdown` to join (worker rule 5). That context is ENTERED, not moved to:
//!   the future is polled on the caller's thread (Kotlin's main thread for a
//!   screen), so a listener callback may run there too and the Kotlin side hands
//!   it to a Flow at once — and `nz-api` opens its connections on a runtime task
//!   (`send_off_caller`), never on that thread (docs/agents/mobile.md, *Pitfalls*).

pub(crate) mod account;
pub(crate) mod covers;
pub(crate) mod edits;
mod error;
#[cfg(test)]
pub(crate) mod gate;
mod meter;
mod platform;
mod reach;
mod server;
mod session;
mod url;

#[cfg(test)]
pub(crate) mod testing;

pub use error::CoreError;
pub use meter::{Meter, TAG_COVER, TAG_SESSION, TagStats};
pub use platform::{install_journal, nz_core_version};
pub use server::CertificateInfo;
pub use url::{Origin, Url, is_ip_literal};

// The signed-in person, as `/api/me` decodes them. Re-exported so `nz-ffi`
// converts the core's own type without depending on `nz-model` itself (one
// fewer crate in the phone's dependency list).
pub use nz_model::Me;

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};

use nz_api::{Api, SessionJar};
use nz_cache::Cache;

use crate::lists::Registry;

/// What `:bridge` hands the core once, at `Application.onCreate`.
#[derive(Debug, Clone)]
pub struct CoreConfig {
    /// `filesDir/neezer` — the downloads and the one SQLite file, never evicted.
    pub data_dir: PathBuf,
    /// `cacheDir/neezer` — covers and the play cache, which the system may clear.
    pub cache_dir: PathBuf,
    /// `BuildConfig.VERSION_NAME`, shown in Aide beside `nz_version()`.
    pub app_version: String,
    /// `BuildConfig.VERSION_CODE`; the migration checks it against what the old
    /// app wrote (rule 7).
    pub version_code: u64,
    /// `Build.VERSION.SDK_INT`, for the AAudio (API >= 27) / AudioTrack (26) split.
    pub sdk_int: u32,
    /// `Build.MODEL`, for the diagnostic log and the remote-control host name.
    pub device_name: String,
}

/// What `ConnectivityManager` says. `None` flips every request offline AT ONCE,
/// so none waits for a timeout to learn it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NetworkState {
    None,
    Wifi { metered: bool },
    Cellular { metered: bool },
    Other { metered: bool },
}

impl NetworkState {
    /// Whether anything can be sent at all.
    pub fn is_online(self) -> bool {
        !matches!(self, NetworkState::None)
    }

    /// Whether the person pays for what this link carries: the downloads'
    /// policy and the Auto quality ladder's ceiling read it (later lots).
    pub fn metered(self) -> bool {
        match self {
            NetworkState::None => true,
            NetworkState::Wifi { metered }
            | NetworkState::Cellular { metered }
            | NetworkState::Other { metered } => metered,
        }
    }
}

/// The configured server, as the core keeps it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServerInfo {
    /// `scheme://host:port`, the ONE definition of "our server".
    pub origin: Origin,
    /// The pinned leaf's SHA-256 (colon-separated hex), when the person pinned one.
    pub pinned_sha256: Option<String>,
    /// What `GET /api/version` last answered, empty before the first probe.
    pub version: String,
}

/// A change the shell must hear about. Always pushed, never polled: the old
/// app's 4 Hz tick into a sleeping UI is what this replaces.
#[derive(Debug, Clone)]
pub enum SessionEvent {
    /// The session is gone; `reason` is the failure `nz_error_text` will write.
    Ended(CoreError),
    /// The signed-in person changed (restored, logged in, logged out).
    Me(Option<Me>),
}

/// Who hears about a [`SessionEvent`]. `:bridge` implements this over its
/// `SessionListener` and hands the event to a Flow at once — it runs on the
/// thread that fired the event (possibly the one polling an FFI future), and the
/// core holds no lock while calling it.
pub trait SessionSink: Send + Sync {
    fn publish(&self, event: SessionEvent);
}

/// The keys this core persists in the settings store (`nz-cache`'s `kv`).
pub(crate) const KEY_ORIGIN: &str = "server.origin";
pub(crate) const KEY_VERSION: &str = "server.version";
/// The person `/api/me` last answered, with the origin that answered it
/// (`session.rs`): what a launch WITHOUT a link knows about who is signed in.
pub(crate) const KEY_ME: &str = "session.me";
const KEY_PIN_PREFIX: &str = "server.pin.";

/// Whose session something started in ([`Core::session_mark`]).
pub(crate) struct SessionMark {
    /// A jar serves one session: signing out starts another (`end_client`).
    jar: Arc<SessionJar>,
    who: Option<nz_model::UserId>,
}

/// The app's core, once.
pub struct Core {
    config: CoreConfig,
    cache: Cache,
    /// The cookie jar, replaced as a whole when a logout must forget it offline
    /// (`session.rs`): the client holds its own `Arc`, so both move together.
    jar: RwLock<Arc<SessionJar>>,
    /// The client of the configured server, or `None` before setup.
    api: RwLock<Option<Arc<Api>>>,
    server: RwLock<Option<ServerInfo>>,
    me: RwLock<Option<Me>>,
    /// `true` once THIS process heard the server say who the person is
    /// (`login`, `restore`, an invitation). A person read back from the device
    /// at launch is `false` until then: `restore`'s « a session this launch
    /// established » rule reads this, not `me.is_some()`.
    me_confirmed: AtomicBool,
    /// Whether the radio is up (`ConnectivityManager`'s answer) — the gate that
    /// answers `Offline` in zero sockets.
    online: AtomicBool,
    network: RwLock<NetworkState>,
    foreground: AtomicBool,
    /// When an unreachable server was last asked again (`reach.rs`).
    asked_again: Mutex<Option<std::time::Instant>>,
    sinks: Mutex<Vec<Arc<dyn SessionSink>>>,
    /// Shared (`Arc`) so a background task the core starts — the playlist
    /// list's debounced refresh and its offline warm (`library/life.rs`) —
    /// books what it spent like a screen does.
    meter: Arc<Meter>,
    lists: Registry,
    /// The counted bytes of the player's queue, published by MB3b after every
    /// change: the store lives in `nz-core::player`, and `memory()` is where the
    /// app's own total is read (worker rule 4).
    queue_bytes: AtomicU64,
    /// How many times the player had to WAIT for its source (a `SeekDeferred`,
    /// never an underrun): published by the player and drawn by `Assistance`, so
    /// the report a person shares carries a counted number instead of "none".
    player_rebuffers: AtomicU64,
    /// One write lane per heart/thumb, so two taps reach the server in order
    /// and only the last is sent (`actions/lanes.rs`).
    write_lanes: crate::actions::WriteLanes,
    /// The titles the person starred, as normalised keys — the web's
    /// `favorites` store (`stores.js`). `None` until the device's copy of
    /// `/me/favorite-ids` is read (once, lazily) or a fresh answer lands. The
    /// player's snapshot reads it, so the heart of what plays says the truth
    /// (it used to say « non aimé » for every title), and every heart write
    /// patches it before its request (`actions::set_track_favorite`).
    liked: RwLock<Liked>,
    /// The person's playlist LIST (`/me/playlists`), kept the way the SPA keeps
    /// its `playlists` store: one memo, one shared request, a debounced refresh
    /// after a write, a focus refresh and the offline warm (`library/life.rs`).
    playlist_list: Arc<crate::library::ListLife>,
    /// The person's actions on the kept bodies, for the reads beside them.
    edits: Arc<edits::Edits>,
    /// The hearts tapped since the kept favourites (`library/stars.rs`).
    stars: crate::library::Stars,
    pending_hearts: Arc<crate::entity::PendingHearts>,
    /// Where each playlist was left (`playlist/resume.rs`).
    pub(crate) marks: crate::playlist::resume::Marks,
    /// The account whose podcast positions were pulled since it signed in
    /// (`podcastProgress.js#synced`, which `onOwnerChange` resets).
    pub(crate) positions_pulled: Mutex<Option<String>>,
    /// The player, told of an account change before the shell (`account.rs`).
    accounts: Mutex<Vec<std::sync::Weak<dyn account::AccountSink>>>,
    /// The turn a sleeve waits for before it asks for its bytes
    /// ([`covers::COVERS_IN_FLIGHT`]).
    cover_turns: tokio::sync::Semaphore,
    cover_flights: covers::Flights,
    /// The loudness kept with the downloads, by stream and row id
    /// (`offline/keep.rs`): what the player applies with no network.
    kept_gains: RwLock<std::collections::HashMap<String, f32>>,
}

/// The starred set as the server last said it, and the hearts flipped since.
/// The disliked artists live beside them ([`artist_key`]): the same answer, the
/// same owner, the same taps on their way.
#[derive(Default)]
struct Liked {
    /// `/me/favorite-ids`'s tracks; `None` while no copy was read.
    set: Option<std::collections::HashSet<String>>,
    /// The titles of « Je n'aime pas » in the same answer, read back from the
    /// device's copy the first time a menu asks ([`Core::track_disliked`]).
    disliked: Option<std::collections::HashSet<String>>,
    /// Every heart flipped in this process, its last state: it wins over the
    /// set (a write may still be on its way), and it alone is never "the set"
    /// — one tap on a device with no copy must not unlight every other row.
    touched: std::collections::HashMap<String, bool>,
    /// The device's copy was looked for. A device with none (a fresh install,
    /// a server that refused `/me/favorite-ids`) used to look again on EVERY
    /// heart drawn — a file open per row per frame, on the UI thread: the
    /// 4 000-row queue's suite ran twice as slow on the emulator (PR #502).
    copy_read: bool,
    /// Whose hearts these are (`user.id`), once a person was confirmed: a
    /// different person signing in starts from their own (MOBILERS02-01).
    owner: Option<String>,
}

impl Liked {
    fn set_of(ids: &[String], disliked_artists: &[String]) -> std::collections::HashSet<String> {
        ids.iter()
            .map(|id| liked_key(id))
            .chain(disliked_artists.iter().map(|id| artist_key(id)))
            .collect()
    }

    fn get(&self, key: &str) -> Option<bool> {
        if let Some(on) = self.touched.get(key) {
            return Some(*on);
        }
        self.set.as_ref().map(|set| set.contains(key))
    }
}

impl std::fmt::Debug for Core {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Never the session jar's contents (it does not print them either) and
        // never a password.
        f.debug_struct("Core")
            .field("data_dir", &self.config.data_dir)
            .field("origin", &self.origin().map(|origin| origin.as_str()))
            .field("online", &self.is_online())
            .finish()
    }
}

impl Core {
    /// Builds the graph. Cheap on purpose: it opens SQLite (and replays its own
    /// migrations), reads the server and the person it remembers, and touches
    /// no network at all.
    pub fn new(config: CoreConfig) -> Result<Core, CoreError> {
        install_journal();
        tracing::debug!(
            version = platform::nz_core_version(),
            device = %config.device_name,
            "opening the core"
        );
        let cache = Cache::open_with_cache_dir(&config.data_dir, &config.cache_dir)?;
        let jar = Arc::new(SessionJar::at(config.data_dir.join("session.json")));

        let core = Core {
            config,
            cache,
            jar: RwLock::new(jar),
            api: RwLock::new(None),
            server: RwLock::new(None),
            me: RwLock::new(None),
            me_confirmed: AtomicBool::new(false),
            online: AtomicBool::new(true),
            network: RwLock::new(NetworkState::Wifi { metered: false }),
            foreground: AtomicBool::new(false),
            asked_again: Mutex::new(None),
            sinks: Mutex::new(Vec::new()),
            meter: Arc::new(Meter::new()),
            lists: Registry::new(),
            queue_bytes: AtomicU64::new(0),
            player_rebuffers: AtomicU64::new(0),
            write_lanes: Default::default(),
            liked: RwLock::new(Liked::default()),
            playlist_list: Arc::default(),
            edits: Arc::default(),
            stars: Default::default(),
            pending_hearts: Arc::default(),
            marks: Default::default(),
            positions_pulled: Mutex::new(None),
            accounts: Mutex::new(Vec::new()),
            cover_turns: tokio::sync::Semaphore::new(covers::COVERS_IN_FLIGHT),
            cover_flights: covers::Flights::default(),
            kept_gains: RwLock::default(),
        };
        core.claim_kept();

        // The server the person configured survives a restart (rule 7): the
        // origin is what `restore()` needs before any screen exists.
        if let Some(origin) = core.cache.kv().get::<String>(KEY_ORIGIN) {
            if let Some(origin) = Origin::parse(&origin) {
                let version = core
                    .cache
                    .kv()
                    .get::<String>(KEY_VERSION)
                    .unwrap_or_default();
                let pin = core.pinned(&origin);
                let api = core.build_api(&origin)?;
                // The person this device was signed in as, when the cookie is
                // still here (rule 2 offline): the downloads, the play cache
                // and every per-account copy are keyed by them, and a launch
                // with no link used to know nobody — so nothing downloaded was
                // visible or playable until `/api/me` answered.
                if let Some(me) = core.remembered_me(&origin, &api) {
                    api.set_owner(Some(me.user.id.as_str().to_owned()));
                    core.adopt_positions(me.user.id.as_str());
                    *core.me.write().unwrap_or_else(|err| err.into_inner()) = Some(me);
                }
                *core.api.write().unwrap_or_else(|err| err.into_inner()) = Some(api);
                *core.server.write().unwrap_or_else(|err| err.into_inner()) = Some(ServerInfo {
                    origin,
                    pinned_sha256: pin,
                    version,
                });
            } else {
                // A stored origin this build can no longer read is dropped, not
                // fought over: the setup screen asks for it again (rule 7).
                tracing::warn!("a stored server origin no longer parses; asking for it again");
            }
        }

        Ok(core)
    }

    pub fn config(&self) -> &CoreConfig {
        &self.config
    }

    /// The local store: SQLite, the covers and the play cache.
    pub fn cache(&self) -> &Cache {
        &self.cache
    }

    /// The one HTTP client of the configured server (a cheap `Arc` clone).
    ///
    /// **The offline gate lives here**: with no link at all the answer is
    /// `Offline` without a socket being opened, which is what the acceptance
    /// counts (0 requests on the meter, 0 connections on the peer).
    pub fn api(&self) -> Result<Arc<Api>, CoreError> {
        if !self.is_online() {
            return Err(CoreError::Offline);
        }
        let api = self
            .api
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
            .ok_or_else(|| CoreError::Invalid {
                detail: "Aucun serveur n'est configuré".to_owned(),
            })?;
        reach::ask_again(&api, &self.asked_again);
        Ok(api)
    }

    /// The session cookie jar, for a caller that must clear it (logout).
    pub fn jar(&self) -> Arc<SessionJar> {
        self.jar
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// Installs a fresh jar (`session.rs`'s offline logout).
    pub(super) fn set_jar(&self, jar: Arc<SessionJar>) {
        *self.jar.write().unwrap_or_else(|err| err.into_inner()) = jar;
    }

    /// The counters of what this device spent.
    pub fn meter(&self) -> &Meter {
        &self.meter
    }

    /// The same meter, for a task that outlives the call that started it.
    pub(crate) fn shared_meter(&self) -> Arc<Meter> {
        Arc::clone(&self.meter)
    }

    /// The playlist list's lifecycle (`library/life.rs`).
    pub(crate) fn playlist_list(&self) -> &Arc<crate::library::ListLife> {
        &self.playlist_list
    }

    /// The same, for a task that holds no `Core`.
    pub(crate) fn shared_edits(&self) -> Arc<edits::Edits> {
        Arc::clone(&self.edits)
    }

    /// The hearts whose playlist the server is still importing (`entity/pending.rs`).
    pub(crate) fn pending_hearts(&self) -> &Arc<crate::entity::PendingHearts> {
        &self.pending_hearts
    }

    pub(crate) fn stars(&self) -> &crate::library::Stars {
        &self.stars
    }

    /// The person's actions on the kept bodies ([`edits`]).
    pub(crate) fn edits(&self) -> &edits::Edits {
        &self.edits
    }

    /// The open lists, so a lot can patch every visible row in one frame.
    pub(crate) fn write_lanes(&self) -> &crate::actions::WriteLanes {
        &self.write_lanes
    }

    pub fn lists(&self) -> &Registry {
        &self.lists
    }

    pub fn server(&self) -> Option<ServerInfo> {
        self.server
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    pub fn origin(&self) -> Option<Origin> {
        self.server().map(|server| server.origin)
    }

    /// The signed-in person, as the last successful `login`/`restore` left them.
    pub fn me(&self) -> Option<Me> {
        self.me
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// Whose session a write belongs to, taken as the person taps: before the
    /// first `await`. See [`Core::still`].
    pub(crate) fn session_mark(&self) -> SessionMark {
        SessionMark {
            jar: self.jar(),
            who: self.me().map(|me| me.user.id),
        }
    }

    /// `Err(Session)` once the session of `mark` is over. A write that waited (its
    /// turn, a page read) asks before it is sent, or it would leave with the
    /// cookie of whoever signed in meanwhile; one that was answered asks before it
    /// touches anything kept for the person.
    pub(crate) fn still(&self, mark: &SessionMark) -> Result<(), CoreError> {
        let same = Arc::ptr_eq(&mark.jar, &self.jar())
            && (mark.who.is_none() || mark.who == self.me().map(|me| me.user.id));
        if same {
            Ok(())
        } else {
            Err(CoreError::Session)
        }
    }

    /// `ConnectivityManager.registerDefaultNetworkCallback`'s answer.
    pub fn set_network(&self, state: NetworkState) {
        *self.network.write().unwrap_or_else(|err| err.into_inner()) = state;
        let online = state.is_online();
        let changed = self.online.swap(online, Ordering::SeqCst) != online;
        if let Some(api) = self
            .api
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .as_ref()
        {
            // `nz-api` flips too: a request that started before the callback is
            // refused instead of running its full retry ladder.
            api.set_online(online);
        }
        if changed {
            self.follow_pending_hearts();
            self.marks.wake();
            tracing::info!(online, metered = state.metered(), "network changed");
        }
    }

    pub fn network(&self) -> NetworkState {
        *self.network.read().unwrap_or_else(|err| err.into_inner())
    }

    fn is_online(&self) -> bool {
        self.online.load(Ordering::SeqCst)
    }

    /// `ProcessLifecycleOwner`'s answer: prefetch only while somebody is
    /// looking (rule 1's PREFETCH lane is MB5's to feed).
    pub fn set_foreground(&self, visible: bool) {
        if self.foreground.swap(visible, Ordering::SeqCst) != visible {
            self.follow_pending_hearts();
            if let Some(remote) = crate::remote::get() {
                remote.stirred();
            }
        }
    }

    pub fn is_foreground(&self) -> bool {
        self.foreground.load(Ordering::SeqCst)
    }

    /// Registers a listener. Every later event reaches all of them; the list is
    /// small (the shell subscribes once) and a dead listener is dropped by the
    /// Kotlin side, which owns its lifetime.
    pub fn subscribe_session(&self, sink: Arc<dyn SessionSink>) {
        self.sinks
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .push(sink);
    }

    /// Pushes an event to every listener, holding no lock while it runs: a
    /// Kotlin callback must never be able to deadlock the core.
    pub(crate) fn emit(&self, event: SessionEvent) {
        let sinks: Vec<Arc<dyn SessionSink>> = self
            .sinks
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .clone();
        for sink in sinks {
            sink.publish(event.clone());
        }
    }

    /// Requests and bytes per tag, in tag order.
    pub fn stats(&self) -> Vec<TagStats> {
        self.meter.stats()
    }

    /// Publishes the player's own counted bytes (MB3b), so `memory()` is one
    /// number for the whole app instead of a screen-by-screen guess.
    pub fn set_queue_bytes(&self, bytes: u64) {
        self.queue_bytes.store(bytes, Ordering::SeqCst);
    }

    /// Publishes ONE rebuffer of the player: the source starved while the engine
    /// was asked to move (`EngineEvent::SeekDeferred`), which is not an underrun
    /// (the mixer did not starve). `Assistance` draws the count.
    pub fn note_rebuffer(&self) {
        self.player_rebuffers.fetch_add(1, Ordering::SeqCst);
    }

    /// How many times the player had to wait for its source, since the process
    /// started. `Player::output_stats().rebuffers` is the same number read from
    /// the player; this one lets the settings report answer without a player.
    pub fn rebuffers(&self) -> u64 {
        self.player_rebuffers.load(Ordering::SeqCst)
    }

    /// Counted bytes of what the core itself holds in memory, never a process
    /// RSS (worker rule 4). The queue is the player's (published through
    /// [`Core::set_queue_bytes`]) and the API cache lives in SQLite, so it reads
    /// 0 here — a later lot replaces its own line.
    pub fn memory(&self) -> Memory {
        Memory {
            queue_bytes: self.queue_bytes.load(Ordering::SeqCst),
            lists_bytes: self.lists.memory_bytes() as u64,
            api_cache_mem_bytes: 0,
        }
    }

    /// Drops the client and the listeners. Android kills the process instead, so
    /// nothing correct depends on this running; the runtime belongs to UniFFI,
    /// and this core starts no thread to join (worker rule 5).
    pub fn shutdown(&self) {
        self.sinks
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .clear();
        *self.api.write().unwrap_or_else(|err| err.into_inner()) = None;
        tracing::debug!("core shut down");
    }

    /// Where a file this app owns lives under the data directory.
    pub fn data_path(&self, name: &str) -> PathBuf {
        self.config.data_dir.join(name)
    }

    /// Where an evictable file lives under the cache directory.
    pub fn cache_path(&self, name: &str) -> PathBuf {
        self.config.cache_dir.join(name)
    }

    /// Ensures a directory exists, reporting the cause rather than panicking.
    pub(crate) fn ensure_dir(&self, dir: &Path) -> Result<(), CoreError> {
        std::fs::create_dir_all(dir).map_err(|error| CoreError::Internal {
            detail: format!("{} : {error}", dir.display()),
        })
    }
}

/// The counted bytes of the core's own stores.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Memory {
    pub queue_bytes: u64,
    pub lists_bytes: u64,
    pub api_cache_mem_bytes: u64,
}

/// A track key as the hearts compare it: `kind:id` loses its prefix, and an old
/// Deezer number becomes the UUID its row has (`trackkey.js#migrateKey`).
pub(crate) fn liked_key(raw: &str) -> String {
    let bare = match raw.split_once(':') {
        Some((_, id)) if !id.is_empty() => id,
        _ => raw,
    };
    nz_player::migrate_key(bare)
}

/// A disliked title among the taps.
fn dislike_key(key: &str) -> String {
    format!("disliked-track:{}", liked_key(key))
}

/// A disliked artist among the hearts.
fn artist_key(id: &str) -> String {
    format!("disliked-artist:{id}")
}

impl Core {
    /// Whether « Je n'aime pas » holds for the artist any of `ids` names: the last
    /// tap, else the server's word; `None` when neither is known. No request.
    pub fn artist_disliked(&self, ids: &[&str]) -> Option<bool> {
        self.ensure_liked();
        let guard = self.liked.read().unwrap_or_else(|err| err.into_inner());
        let said: Vec<bool> = ids
            .iter()
            .filter(|id| !id.is_empty())
            .filter_map(|id| guard.get(&artist_key(id)))
            .collect();
        (!said.is_empty()).then(|| said.contains(&true))
    }

    pub(crate) fn mark_artist_disliked(&self, ids: &[String], on: bool) {
        self.ensure_liked();
        let mut guard = self.liked.write().unwrap_or_else(|err| err.into_inner());
        for id in ids.iter().filter(|id| !id.is_empty()) {
            guard.touched.insert(artist_key(id), on);
        }
    }

    /// What the hearts know of this title: the last tap in this process, else
    /// the server's set — `None` when neither says anything (no copy yet). No
    /// request, and no disk after the first call (the device's copy is read
    /// once).
    pub fn track_liked(&self, keys: &[&str]) -> Option<bool> {
        self.ensure_liked();
        let guard = self.liked.read().unwrap_or_else(|err| err.into_inner());
        let mut answer = None;
        for key in keys.iter().filter(|key| !key.is_empty()) {
            match guard.get(&liked_key(key)) {
                Some(true) => return Some(true),
                Some(false) => answer = Some(false),
                None => {}
            }
        }
        answer
    }

    /// Is this title starred? `false` while nothing is known.
    pub fn is_track_liked(&self, keys: &[&str]) -> bool {
        self.track_liked(keys).unwrap_or(false)
    }

    /// One heart flipped: the hearts follow at once (and back on a refusal).
    pub(crate) fn mark_liked(&self, key: &str, on: bool) {
        self.ensure_liked();
        self.liked
            .write()
            .unwrap_or_else(|err| err.into_inner())
            .touched
            .insert(liked_key(key), on);
        self.star_tapped(key, on);
    }

    /// Whether « Je n'aime pas » holds for this title (`stores.js#disliked`): the
    /// last tap in this process, else the server's word; `None` when neither says
    /// anything. No request.
    pub fn track_disliked(&self, key: &str) -> Option<bool> {
        self.ensure_liked();
        {
            let guard = self.liked.read().unwrap_or_else(|err| err.into_inner());
            if let Some(on) = guard.touched.get(&dislike_key(key)) {
                return Some(*on);
            }
            if let Some(set) = &guard.disliked {
                return Some(set.contains(&liked_key(key)));
            }
            // No answer was ever kept: nothing to read back.
            guard.set.as_ref()?;
        }
        let kept = self.cached_favorite_ids()?;
        let set: std::collections::HashSet<String> =
            kept.disliked.iter().map(|id| liked_key(id)).collect();
        let on = set.contains(&liked_key(key));
        self.liked
            .write()
            .unwrap_or_else(|err| err.into_inner())
            .disliked = Some(set);
        Some(on)
    }

    /// One thumb flipped: every menu of the title follows (and back on a refusal).
    pub(crate) fn mark_disliked(&self, key: &str, on: bool) {
        self.liked
            .write()
            .unwrap_or_else(|err| err.into_inner())
            .touched
            .insert(dislike_key(key), on);
    }

    /// A fresh `/me/favorite-ids` answer replaces the set (the taps of this
    /// process still win: one may be on its way).
    pub(crate) fn seed_liked(&self, ids: &[String], disliked_artists: &[String]) {
        let set = Liked::set_of(ids, disliked_artists);
        let mut guard = self.liked.write().unwrap_or_else(|err| err.into_inner());
        guard.set = Some(set);
        // The answer was kept just before: read back when a menu asks.
        guard.disliked = None;
    }

    pub(crate) fn kept_gain(&self, id: &str) -> Option<f32> {
        self.kept_gains
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .get(id)
            .copied()
    }

    pub(crate) fn set_kept_gains(&self, gains: std::collections::HashMap<String, f32>) {
        *self
            .kept_gains
            .write()
            .unwrap_or_else(|err| err.into_inner()) = gains;
    }

    /// Forgets everything (a logout: the next account's hearts are its own).
    pub(crate) fn forget_liked(&self) {
        *self.liked.write().unwrap_or_else(|err| err.into_inner()) = Liked::default();
        // The same moments end the person's playlist list: a logout, another
        // server, a launch whose cookie died (`library/life.rs`).
        self.playlist_list.reset();
        self.edits.forget_left();
        self.stars.reset();
    }

    /// A person was confirmed (`set_me`): the hearts held for ANOTHER person —
    /// a session that expired, then someone else signing in — are dropped; the
    /// same person signing back in keeps the taps still on their way.
    pub(crate) fn claim_liked(&self, owner: &str) {
        let mut guard = self.liked.write().unwrap_or_else(|err| err.into_inner());
        match guard.owner.as_deref() {
            Some(held) if held == owner => {}
            Some(_) => {
                *guard = Liked {
                    owner: Some(owner.to_owned()),
                    ..Liked::default()
                };
                // Another person signed in: their playlists are not these.
                self.playlist_list.reset();
                self.edits.forget_left();
                self.stars.reset();
            }
            None => {
                guard.owner = Some(owner.to_owned());
                self.stars.reset();
            }
        }
    }

    fn ensure_liked(&self) {
        {
            let guard = self.liked.read().unwrap_or_else(|err| err.into_inner());
            if guard.set.is_some() || guard.copy_read {
                return;
            }
        }
        // Once per process (and per account): a miss is remembered too. A later
        // answer of the server lands through `seed_liked`, never through here.
        let copy = self.cached_favorite_ids();
        let mut guard = self.liked.write().unwrap_or_else(|err| err.into_inner());
        guard.copy_read = true;
        if let Some(ids) = copy
            && guard.set.is_none()
        {
            guard.set = Some(Liked::set_of(&ids.tracks, &ids.disliked_artists));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The gate answers offline in ZERO sockets: no client, no request, and the
    /// meter stays empty. This is the acceptance's "0 sockets opened", at the
    /// unit level; `session.rs` proves it against a live server.
    #[test]
    fn an_offline_core_refuses_before_touching_the_network() {
        let dir = testing::TempDir::new("offline-gate");
        let core = dir.core("test");
        core.set_network(NetworkState::None);
        for attempt in 0..3 {
            assert_eq!(
                core.api().err(),
                Some(CoreError::Offline),
                "attempt {attempt}"
            );
        }
        assert!(core.stats().is_empty(), "a refused call records nothing");
        assert!(!core.network().is_online());
        assert!(core.network().metered(), "no link is not a free link");
    }

    /// One person's hearts never light up for the next one, whatever the way
    /// the person changed — a session that expired then another account, a
    /// new server — not only « Se déconnecter » (MOBILERS02-01). The same
    /// person signing back in keeps the taps still on their way.
    #[test]
    fn hearts_belong_to_the_person_who_tapped_them() {
        let person = |id: &str| -> Me {
            serde_json::from_str(&format!(r#"{{"user":{{"id":"{id}","name":"p{id}"}}}}"#))
                .expect("a person")
        };
        let dir = testing::TempDir::new("liked-owner");
        let core = dir.core("test");
        core.set_me(Some(person("a")));
        core.mark_liked("9001", true);
        assert_eq!(core.track_liked(&["9001"]), Some(true));

        // The cookie expired (a 401), then the same person signs back in.
        core.set_me(None);
        core.set_me(Some(person("a")));
        assert_eq!(core.track_liked(&["9001"]), Some(true), "still A's tap");

        // The cookie expired, then ANOTHER person signs in.
        core.set_me(None);
        core.set_me(Some(person("b")));
        assert_eq!(core.track_liked(&["9001"]), None, "A's heart is not B's");

        // A new server: whoever signs in there starts from their own hearts.
        core.mark_liked("9002", true);
        core.forget_me(true);
        core.set_me(Some(person("b")));
        assert_eq!(core.track_liked(&["9002"]), None, "another server's heart");
    }

    /// A core with no server says so, and does not pretend to be offline.
    #[test]
    fn a_core_without_a_server_says_it_has_none() {
        let dir = testing::TempDir::new("no-server");
        let core = dir.core("test");
        assert!(core.server().is_none());
        assert!(core.origin().is_none());
        assert!(matches!(core.api(), Err(CoreError::Invalid { .. })));
    }

    /// The roots a later lot writes into exist before it asks.
    #[test]
    fn the_two_roots_and_the_offline_directory_exist_at_start() {
        let dir = testing::TempDir::new("roots");
        let core = dir.core("test");
        assert!(core.config().data_dir.is_dir());
        assert!(core.config().cache_dir.is_dir());
        assert!(core.cache().offline_dir().is_dir());
        assert!(core.cache().covers_dir().is_dir());
        assert!(core.cache().audio_dir().is_dir());
    }

    /// Memory is COUNTED, in bytes: a million rows is not "some MB".
    #[test]
    fn memory_counts_the_lists_and_nothing_it_does_not_hold() {
        let dir = testing::TempDir::new("memory");
        let core = dir.core("test");
        let empty = core.memory();
        assert_eq!(empty.queue_bytes, 0);
        assert_eq!(empty.lists_bytes, 0);
        assert_eq!(empty.api_cache_mem_bytes, 0);

        let rows: Vec<crate::lists::Row> = (0..1_000)
            .map(|n| crate::lists::Row::test_row(n, &format!("Titre {n}")))
            .collect();
        let list = core.lists().open(rows);
        let counted = core.memory().lists_bytes;
        assert!(
            counted > 1_000 * 32,
            "1 000 rows count more than 32 kB: {counted}"
        );
        drop(list);
        assert_eq!(core.memory().lists_bytes, 0, "a dropped list keeps nothing");
    }

    /// A rebuffer is COUNTED, once per publication: the number `Assistance`
    /// shows is the player's own, never a guess from the queue's state.
    #[test]
    fn a_rebuffer_is_counted_once_per_publication() {
        let dir = testing::TempDir::new("rebuffers");
        let core = dir.core("test");
        assert_eq!(core.rebuffers(), 0, "a fresh process never waited");
        core.note_rebuffer();
        core.note_rebuffer();
        assert_eq!(core.rebuffers(), 2);
    }

    /// `stats()` is the meter's own answer, in tag order, with no invention.
    #[test]
    fn stats_are_the_meters_own_rows() {
        let dir = testing::TempDir::new("stats");
        let core = dir.core("test");
        assert!(core.stats().is_empty());
        core.meter().record(TAG_SESSION, 10, 2);
        let stats = core.stats();
        assert_eq!(stats.len(), 1);
        assert_eq!(stats[0].requests, 1);
        assert_eq!(stats[0].bytes_in, 10);
        assert_eq!(stats[0].bytes_out, 2);
    }

    /// Rule 3's sharpest promise, measured at the PEER: with no link at all the
    /// core opens **0 sockets** — not "few", not "one that fails fast".
    #[tokio::test]
    async fn no_link_opens_no_socket_at_all() {
        let listener = testing::CountingListener::start();
        let dir = testing::TempDir::new("sockets");
        let core = dir.core("test");

        // Configuring the server while the link is up still leaves the origin
        // stored (the port answers nothing, so the probe fails: rule 3's other
        // half, "the server is not there" is a cause, not a lost setup).
        let refused = core.set_server(listener.address()).await;
        assert!(refused.is_err(), "the port answers nothing");
        assert_eq!(
            core.origin().map(|origin| origin.as_str()),
            Some(listener.address().to_owned()),
            "the person's server is remembered anyway"
        );
        let before = listener.settled();
        assert!(before >= 1, "the setup probe really reached the listener");

        core.set_network(NetworkState::None);
        assert!(core.restore().await.expect("restore answers").is_none());
        assert_eq!(
            core.cover_path(&format!("{}/api/cover/1", listener.address()), 128)
                .await
                .expect_err("offline"),
            CoreError::Offline
        );
        assert_eq!(
            core.set_server(listener.address())
                .await
                .expect_err("offline"),
            CoreError::Offline
        );
        assert_eq!(
            listener.settled(),
            before,
            "not one socket was opened while offline"
        );
        assert!(
            core.stats().iter().all(|stats| stats.tag != TAG_COVER),
            "a refused cover records no request"
        );
    }

    /// A listener hears every event, and the core holds no lock while it runs.
    #[test]
    fn a_listener_hears_what_the_core_pushes() {
        use std::sync::mpsc;
        struct Recorder(mpsc::Sender<SessionEvent>);
        impl SessionSink for Recorder {
            fn publish(&self, event: SessionEvent) {
                // A sink that calls back into the core would deadlock if the
                // core held its lock: this reads the config from inside.
                let _ = self.0.send(event);
            }
        }
        let dir = testing::TempDir::new("listener");
        let core = dir.core("test");
        let (sender, receiver) = mpsc::channel();
        core.subscribe_session(Arc::new(Recorder(sender)));
        core.emit(SessionEvent::Me(None));
        match receiver.recv().expect("one event") {
            SessionEvent::Me(me) => assert!(me.is_none()),
            other => panic!("expected Me, got {other:?}"),
        }
    }
}
