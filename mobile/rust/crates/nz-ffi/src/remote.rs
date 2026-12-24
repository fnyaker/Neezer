//! The remote-control FFI surface — lot MB19.
//!
//! Owned by **MB19** (docs/agents/mobile.md, "Module and file ownership"): the
//! records the remote screens draw, the listener that pushes a status on CHANGE,
//! and `RemoteApi`'s methods. No rule lives here — the two roles, the levels, the
//! request budget and the French wording are `nz_core::remote`'s (`nz-remote`'s
//! protocol under it, `SC5`), and this file only converts.
//!
//! # Why `remoteAttach(core)`
//!
//! `NzCore::remote()` answers `Arc::new(RemoteApi)` — MB0 declared the object as
//! a unit struct with its final SHAPE, so it carries no `Arc<Core>` the way
//! `PlayerApi::open(core)` does. The service therefore lives in
//! `nz_core::remote`'s ONE per-process slot, and the Kotlin side binds it once:
//!
//! ```kotlin
//! remoteAttach(NzBridge.core!!)      // :feature:remote's RemoteCore
//! val api = NzBridge.core!!.remote() // then every call answers
//! ```
//!
//! Before that call every method here answers `NzError::Unsupported`, whose
//! sentence names the cause (« la télécommande n'est pas reliée au noyau ») — a
//! screen that somehow reached it shows a cause and « Réessayer », never a blank
//! button (rule 3).
//!
//! The attach is also what hands the HOST side the phone's ONE player: this file
//! owns the adapter ([`FfiPlayer`]) because `PlayerApi` is this crate's object and
//! `nz-core` may not name it. It subscribes once to the player's own listener, so
//! a 120 ms publish step reads a cached snapshot and an atomic queue version
//! instead of cloning a 4 000-row queue.
//!
//! # What crosses the boundary
//!
//! Screen-shaped values only: a link row as the sheet prints it, the chip and the
//! banner's status, the loan's view (the owner's player, its queue behind a
//! [`ListHandle`] — 4 000 rows never cross whole). Nothing carries a token except
//! [`RemoteLinkRow::url`], which is what a person shares.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use nz_core::player as core_player;
use nz_core::remote::{
    self as service, ControllerView, GrantView, HostNow, HostPlayer, LevelView, LinkView, NowView,
};
use nz_core::remote::{StatusView, Transport};
use nz_core::settings::LocalSettings;

use crate::core::NzCore;
use crate::errors::NzError;
use crate::lists::ListHandle;
use crate::player::{
    NowPlaying as FfiNowPlaying, PlayContext, PlayerApi, PlayerCommand, PlayerListener,
    PlayerSnapshot, TrackRef,
};

/// One link this device made, as the sheet lists it.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct RemoteLink {
    pub id: String,
    /// The `/rc/<token>` URL to share, built from the configured origin.
    pub url: String,
    /// `queue`, `read`, `full`, `admin`.
    pub level: String,
    /// `File d'attente`, `Lecture seule`, `Complet`, `Administrateur`.
    pub level_label: String,
    /// The owner's own name for it (« Salon »), empty when there is none.
    pub label: String,
    /// `« Complet · pour Léa »` — the row's title.
    pub title: String,
    /// `Sans limite`, `Expire dans 3 h`, `Expiré`.
    pub expiry: String,
    /// How many controllers hold it right now.
    pub controllers: u32,
}

impl From<LinkView> for RemoteLink {
    fn from(row: LinkView) -> Self {
        RemoteLink {
            id: row.id,
            url: row.url,
            level: row.level,
            level_label: row.level_label,
            label: row.label,
            title: row.title,
            expiry: row.expiry,
            controllers: row.controllers,
        }
    }
}

/// One controller driving THIS device, as the chip names it.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct RemoteController {
    pub link: String,
    pub level: String,
    pub level_label: String,
    /// The name the owner gave that link, empty when there is none.
    pub label: String,
}

impl From<ControllerView> for RemoteController {
    fn from(controller: ControllerView) -> Self {
        RemoteController {
            link: controller.link,
            level: controller.level,
            level_label: controller.level_label,
            label: controller.label,
        }
    }
}

/// Where a loan stands, as the banner paints it (`RemoteBanner.svelte`).
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum RemotePhase {
    Connecting,
    Live,
    Reconnecting,
    Ended,
}

impl From<service::Phase> for RemotePhase {
    fn from(phase: service::Phase) -> Self {
        use service::Phase;
        match phase {
            Phase::Connecting => RemotePhase::Connecting,
            Phase::Live => RemotePhase::Live,
            Phase::Reconnecting => RemotePhase::Reconnecting,
            Phase::Ended => RemotePhase::Ended,
        }
    }
}

/// The grant a loan runs under: whose player this is, and what may be done to it.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct RemoteGrant {
    pub level: String,
    pub level_label: String,
    pub owner: String,
    pub device: String,
    pub label: String,
    /// `mode.js#CAN_BROWSE/CAN_KEEP/CAN_ADMIN`: the UI hides what the level
    /// cannot do; the server enforces it on every request.
    pub can_browse: bool,
    pub can_keep: bool,
    pub can_admin: bool,
}

impl From<GrantView> for RemoteGrant {
    fn from(grant: GrantView) -> Self {
        RemoteGrant {
            level: grant.level,
            level_label: grant.level_label,
            owner: grant.owner,
            device: grant.device,
            label: grant.label,
            can_browse: grant.can_browse,
            can_keep: grant.can_keep,
            can_admin: grant.can_admin,
        }
    }
}

/// The chip and the banner, in one record: what both roles are doing right now,
/// with a version so a repaint happens once per CHANGE.
#[derive(uniffi::Record, Debug, Clone)]
pub struct RemoteStatus {
    /// `none`, `controlled` (another device drives this one) or `controller`
    /// (this one drives another). A string rather than a UniFFI enum with fields:
    /// the two screens only need to know WHICH card to draw.
    pub role: String,
    /// This device's player is answering a controller (the chip).
    pub host_active: bool,
    /// `« Contrôlé par Léa »` — the chip's first line.
    pub who: String,
    pub controllers: Vec<RemoteController>,
    /// The level line under the chip's first line, when exactly one drives.
    pub host_level: Option<String>,
    /// The last command number this device RAN (the `ack` a controller waits on).
    pub applied: u32,
    /// Why the host loops stopped, when they stopped on a failure.
    pub host_error: Option<String>,
    /// This device drives somebody else's player (the banner).
    pub phase: RemotePhase,
    pub online: bool,
    pub grant: Option<RemoteGrant>,
    /// `Connexion…`, `En direct · Complet`, `Reconnexion…` — the banner's line.
    pub line: String,
    /// The controller's last cause, in French.
    pub error: Option<String>,
    /// The account the server handed back when the loan ended, when it named one.
    pub restored: Option<String>,
    /// What the owner's player said when it last gave up on a title
    /// (« YouTube est injoignable depuis le serveur : titre passé »).
    #[uniffi(default = None)]
    pub fault: Option<String>,
    /// Moves once per new [`fault`](Self::fault): toast when it changes.
    #[uniffi(default = 0)]
    pub faults: u64,
    pub version: u64,
    /// The account's own device this one drives (« Appareils »), by its name.
    #[uniffi(default = None)]
    pub driving: Option<String>,
    /// Moves when another device changed the hearts or the playlists.
    #[uniffi(default = 0)]
    pub elsewhere: u64,
}

/// One player of the account, or a screen of « Diffuser » (`kind` = `cast`).
#[derive(uniffi::Record, Debug, Clone, PartialEq)]
pub struct RemoteDevice {
    pub device: String,
    pub name: String,
    /// `web`, `app`, `desktop`, `cast`.
    pub kind: String,
    /// The screen's link id, empty for a device.
    pub id: String,
    pub online: bool,
    pub playing: bool,
    pub title: String,
    pub artists: String,
    pub cover: Option<String>,
    /// Who drives it already.
    pub driver: Option<String>,
}

/// The list « Appareils » shows.
#[derive(uniffi::Record, Debug, Clone, PartialEq)]
pub struct RemoteDevices {
    /// This device's own name on the account.
    pub name: String,
    pub rows: Vec<RemoteDevice>,
}

impl From<nz_core::remote::DevicesView> for RemoteDevices {
    fn from(view: nz_core::remote::DevicesView) -> Self {
        RemoteDevices {
            name: view.name,
            rows: view
                .rows
                .into_iter()
                .map(|row| RemoteDevice {
                    device: row.device,
                    name: row.name,
                    kind: row.kind,
                    id: row.id,
                    online: row.online,
                    playing: row.playing,
                    title: row.title,
                    artists: row.artists,
                    cover: row.cover,
                    driver: row.driver,
                })
                .collect(),
        }
    }
}

/// One screen of « Diffuser ».
#[derive(uniffi::Record, Debug, Clone, PartialEq)]
pub struct RemoteScreen {
    pub id: String,
    pub device: String,
    pub name: String,
    /// The link that makes whatever opens it the player.
    pub url: String,
    pub view: String,
    pub quality: String,
    pub online: bool,
    /// It has something to play already.
    pub loaded: bool,
}

impl From<nz_core::remote::ScreenView> for RemoteScreen {
    fn from(view: nz_core::remote::ScreenView) -> Self {
        RemoteScreen {
            id: view.id,
            device: view.device,
            name: view.name,
            url: view.url,
            view: view.view,
            quality: view.quality,
            online: view.online,
            loaded: view.loaded,
        }
    }
}

impl From<StatusView> for RemoteStatus {
    fn from(status: StatusView) -> Self {
        let role = if status.host_active || !status.controllers.is_empty() {
            "controlled"
        } else if status.grant.is_some() || status.phase != service::Phase::Connecting {
            "controller"
        } else {
            "none"
        };
        RemoteStatus {
            role: role.to_owned(),
            host_active: status.host_active,
            who: status.who,
            controllers: status.controllers.into_iter().map(Into::into).collect(),
            host_level: status.host_level,
            applied: status.applied,
            host_error: status.host_error,
            phase: status.phase.into(),
            online: status.online,
            grant: status.grant.map(Into::into),
            line: status.line,
            error: status.error,
            restored: status.restored.filter(|name| !name.is_empty()),
            fault: status.fault,
            faults: status.faults,
            version: status.version,
            driving: status.driving,
            elsewhere: status.elsewhere,
        }
    }
}

/// The owner's player, as this device drives it: the "Contrôle distant" screen.
#[derive(uniffi::Record, Debug, Clone)]
pub struct RemoteNow {
    pub track: Option<crate::lists::TrackRow>,
    pub playing: bool,
    pub index: i64,
    pub len: u32,
    pub position_s: f64,
    pub duration_s: f64,
    pub volume: f64,
    pub muted: bool,
    pub shuffle: bool,
    pub repeat: String,
    /// `playing`, `paused`, `idle` — the owner's own status word.
    pub status: String,
    /// The owner's player answers.
    pub online: bool,
    /// The version of the queue those rows belong to: the screen re-windows its
    /// handle only when this moves.
    pub queue_version: u64,
    /// The list it plays, as `PlayerSnapshot` names this phone's own.
    pub context_kind: Option<String>,
    pub context_id: Option<String>,
}

impl From<NowView> for RemoteNow {
    fn from(view: NowView) -> Self {
        let (context_kind, context_id) = match view.context {
            Some(context) => (Some(context.kind), context.id),
            None => (None, None),
        };
        RemoteNow {
            track: view.track.map(Into::into),
            playing: view.playing,
            index: view.index,
            len: view.len,
            position_s: view.position_s,
            duration_s: view.duration_s,
            volume: view.volume,
            muted: view.muted,
            shuffle: view.shuffle,
            repeat: view.repeat,
            status: view.status,
            online: view.online,
            queue_version: view.queue_version,
            context_kind,
            context_id,
        }
    }
}

/// One level the sheet offers, with the words it prints.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct RemoteLevel {
    /// `queue`, `read`, `full`, `admin` — what `create_link` takes.
    pub id: String,
    pub label: String,
    /// The SPA's own one-line blurb under the level's name.
    pub blurb: String,
    pub short: String,
}

impl From<LevelView> for RemoteLevel {
    fn from(level: LevelView) -> Self {
        RemoteLevel {
            id: level.id,
            label: level.label,
            blurb: level.blurb,
            short: level.short,
        }
    }
}

/// One link duration the sheet offers (`RemoteSheet.svelte#DURATIONS`).
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct RemoteDuration {
    /// `1h`, `1d`, `7d`, `none` — what `create_link` takes.
    pub id: String,
    pub label: String,
}

/// This device's own settings, for the loan's Réglages (`mode.js`: a controller
/// keeps its settings apart).
#[derive(uniffi::Record, Debug, Clone, PartialEq)]
pub struct RemoteLocalSettings {
    pub theme: String,
    pub viz_mode: String,
    pub viz_eco: bool,
    pub quality: String,
}

impl From<LocalSettings> for RemoteLocalSettings {
    fn from(settings: LocalSettings) -> Self {
        RemoteLocalSettings {
            theme: settings.theme,
            viz_mode: settings.viz_mode,
            viz_eco: settings.eco,
            quality: settings.quality,
        }
    }
}

/// One transport command from the loan's screen (`commands.js#OPS`, cut to what
/// this screen offers).
#[derive(uniffi::Enum, Debug, Clone, PartialEq)]
pub enum RemoteCommand {
    Play,
    Pause,
    Toggle,
    Next,
    Prev,
    Seek {
        s: f64,
    },
    Jump {
        index: u32,
    },
    Volume {
        v: f64,
    },
    Mute,
    Shuffle,
    Repeat,
    /// « Retirer de la file » on a row of the owner's queue.
    Remove {
        index: u32,
    },
    /// A row moved; « Lire ensuite » is `to = playing + 1`.
    Move {
        from: u32,
        to: u32,
    },
    /// « Vider la suite ».
    Clear,
    /// « Ajouter à la file de … ».
    Add {
        tracks: Vec<crate::lists::TrackRow>,
    },
    /// « Lire ensuite sur … ».
    PlayNext {
        tracks: Vec<crate::lists::TrackRow>,
    },
}

impl From<RemoteCommand> for Transport {
    fn from(command: RemoteCommand) -> Self {
        match command {
            RemoteCommand::Play => Transport::Play,
            RemoteCommand::Pause => Transport::Pause,
            RemoteCommand::Toggle => Transport::Toggle,
            RemoteCommand::Next => Transport::Next,
            RemoteCommand::Prev => Transport::Prev,
            RemoteCommand::Seek { s } => Transport::Seek(s),
            RemoteCommand::Jump { index } => Transport::Jump(index),
            RemoteCommand::Volume { v } => Transport::Volume(v),
            RemoteCommand::Mute => Transport::Mute,
            RemoteCommand::Shuffle => Transport::Shuffle,
            RemoteCommand::Repeat => Transport::Repeat,
            RemoteCommand::Remove { index } => Transport::Remove(index),
            RemoteCommand::Move { from, to } => Transport::Move { from, to },
            RemoteCommand::Clear => Transport::Clear,
            RemoteCommand::Add { tracks } => {
                Transport::Add(tracks.into_iter().map(Into::into).collect())
            }
            RemoteCommand::PlayNext { tracks } => {
                Transport::PlayNext(tracks.into_iter().map(Into::into).collect())
            }
        }
    }
}

/// Pushed on a Rust thread when the composed status CHANGED, never on a timer.
/// Kotlin hands it to a Flow and returns at once.
#[uniffi::export(callback_interface)]
pub trait RemoteListener: Send + Sync {
    fn on_status(&self, status: RemoteStatus);
    /// The loan ended (a cut, an expiry, the owner logging out). `restored` is
    /// the account the server handed back, when it named one.
    fn on_ended(&self, restored: Option<String>);
}

/// The Kotlin listener as the core's sink: it runs on the thread that fired it,
/// holds no lock, and returns at once.
struct Sink(Arc<dyn RemoteListener>);

impl service::StatusSink for Sink {
    fn status(&self, status: &StatusView) {
        self.0.on_status(status.clone().into());
        if status.phase == service::Phase::Ended {
            self.0
                .on_ended(status.restored.clone().filter(|name| !name.is_empty()));
        }
    }
}

/// The remote-control API — one per process (`NzCore::remote()`).
#[derive(uniffi::Object)]
pub struct RemoteApi;

/// The service, or the French cause a screen prints before `remoteAttach`.
fn service() -> Result<Arc<service::Remote>, NzError> {
    service::get().ok_or_else(|| NzError::Unsupported {
        feature: "remote:attach".to_owned(),
    })
}

/// The phone's player as the host side needs it: the state read whole at each
/// publish, an atomic queue version, and the one transport path.
struct FfiPlayer {
    player: Arc<PlayerApi>,
    /// `PlayerListener::on_queue_changed`'s last number: what decides whether
    /// 4 000 rows are cloned.
    queue_version: AtomicU64,
    /// The titles the player gave up on (`on_fault`), published 15 s each as
    /// `state.fault` so the person driving this phone is told too.
    faults: Mutex<nz_core::remote::FaultNews>,
}

impl FfiPlayer {
    fn new(player: Arc<PlayerApi>) -> Arc<FfiPlayer> {
        Arc::new(FfiPlayer {
            player,
            queue_version: AtomicU64::new(0),
            faults: Mutex::new(nz_core::remote::FaultNews::default()),
        })
    }
}

/// The listener this adapter subscribes to the player. A struct of its own
/// because `PlayerApi::subscribe` takes the listener by value and the adapter
/// must keep reading what arrived.
struct Feed(Arc<FfiPlayer>);

impl PlayerListener for Feed {
    // The state is read whole when it is published (`now`), never kept here:
    // this only says that « here » may have something new to tell.
    fn on_snapshot(&self, _: PlayerSnapshot) {
        if let Some(service) = service::get() {
            service.stirred();
        }
    }

    fn on_queue_changed(&self, version: u64) {
        self.0.queue_version.store(version, Ordering::Release);
    }

    fn on_fault(&self, cause: String) {
        // The player gave up on a title (or could not start a list): its toast
        // is on THIS screen, so the next publishes carry it as `state.fault`
        // for 15 s and the controller says it once (party-remote.md).
        lock(&self.0.faults).note(&cause, std::time::Instant::now());
    }
}

impl HostPlayer for FfiPlayer {
    fn now(&self) -> HostNow {
        // One read: in two, a « Suivant » fell between them and one title was
        // published with another's position (`party/host.rs` has the same).
        let (snapshot, heard) = self.player.snapshot_at();
        let listed = snapshot.current.as_ref().map_or(0.0, |now| now.duration_s);
        let duration = if listed > 0.0 {
            listed
        } else {
            self.player.position().duration_s.max(0.0)
        };
        HostNow {
            index: snapshot.index.map(i64::from).unwrap_or(-1),
            playing: matches!(snapshot.state, crate::player::PlayState::Playing),
            // Handed over already: this title is at its end.
            p: heard.unwrap_or(duration).max(0.0),
            duration,
            volume: f64::from(snapshot.volume),
            muted: snapshot.muted,
            shuffle: snapshot.shuffle,
            repeat: service::repeat_wire(core_repeat(snapshot.repeat)).to_owned(),
            status: match snapshot.state {
                crate::player::PlayState::Playing => "playing",
                crate::player::PlayState::Buffering => "loading",
                crate::player::PlayState::Paused => "paused",
                crate::player::PlayState::Stopped | crate::player::PlayState::Ended => "idle",
            }
            .to_owned(),
            current: snapshot
                .current
                .map(|now| row_of(now, snapshot.index.unwrap_or(0))),
            fault: lock(&self.faults).recent(std::time::Instant::now()),
            context: snapshot.context_kind.map(|kind| core_player::Context {
                kind,
                id: snapshot.context_id,
                title: None,
            }),
        }
    }

    fn player(&self) -> Option<Arc<core_player::Player>> {
        self.player.player().cloned()
    }

    fn queue_rows(&self) -> Vec<nz_core::lists::Row> {
        // The core's own rows, with the flags it computed (`local`, `unavailable`,
        // `explicit`): going through the FFI's `TrackRef` dropped them and put
        // invented values back, so a controller never saw a local or unavailable
        // entry (audit mobilers09-03). One conversion of 4 000 rows less, too.
        self.player
            .player()
            .map(|player| player.queue_rows())
            .unwrap_or_default()
    }

    fn queue_version(&self) -> u64 {
        self.queue_version.load(Ordering::Acquire)
    }

    fn apply(&self, commands: &[core_player::Command]) {
        for command in commands {
            self.player.command(player_command(command.clone()), 0);
        }
    }
}

/// A track as the list row the wire publishes.
fn row_of(track: FfiNowPlaying, index: u32) -> nz_core::lists::Row {
    nz_core::lists::Row {
        artist_refs: Vec::new(),
        key: track.key,
        id: track.id,
        title: track.title,
        artists: track.artists,
        album: track.album,
        album_id: track.album_id,
        duration_s: track.duration_s as u32,
        cover: track.cover,
        explicit: false,
        liked: track.liked,
        disliked: false,
        unavailable: false,
        downloaded: false,
        source: track.source,
        position: index,
        played_at: 0,
        added_at: 0,
        gain: None,
    }
}

/// The FFI's repeat as the machine's (the wire spellings are the host's).
fn core_repeat(repeat: crate::player::Repeat) -> core_player::Repeat {
    match repeat {
        crate::player::Repeat::Off => core_player::Repeat::Off,
        crate::player::Repeat::One => core_player::Repeat::One,
        crate::player::Repeat::All => core_player::Repeat::All,
    }
}

/// `nz-core`'s command as this crate's enum — the mirror of `nz-ffi/src/player.rs`'s
/// `core_command`, kept here because that one is private and this file may not
/// edit it. Every variant is listed, so a command added there stops compiling
/// here instead of silently not crossing.
fn player_command(command: core_player::Command) -> PlayerCommand {
    match command {
        core_player::Command::Play => PlayerCommand::Play,
        core_player::Command::Pause => PlayerCommand::Pause,
        core_player::Command::Toggle => PlayerCommand::Toggle,
        core_player::Command::Next => PlayerCommand::Next,
        core_player::Command::Prev => PlayerCommand::Prev,
        core_player::Command::Seek { s } => PlayerCommand::Seek { s },
        core_player::Command::Jump { index, key } => PlayerCommand::Jump { index, key },
        core_player::Command::PlayQueue {
            tracks,
            start,
            context,
        } => PlayerCommand::PlayQueue {
            tracks: tracks.into_iter().map(track_ref).collect(),
            start,
            context: context.map(|context| PlayContext {
                kind: context.kind,
                id: context.id.unwrap_or_default(),
            }),
        },
        core_player::Command::PlayAt {
            tracks,
            start,
            at_s,
            context,
        } => PlayerCommand::PlayAt {
            tracks: tracks.into_iter().map(track_ref).collect(),
            start,
            at_s,
            context: context.map(|context| PlayContext {
                kind: context.kind,
                id: context.id.unwrap_or_default(),
            }),
        },
        core_player::Command::ShufflePlay { tracks, context } => PlayerCommand::ShufflePlay {
            tracks: tracks.into_iter().map(track_ref).collect(),
            context: context.map(|context| PlayContext {
                kind: context.kind,
                id: context.id.unwrap_or_default(),
            }),
        },
        core_player::Command::PlayEntity { kind, id, shuffle } => {
            PlayerCommand::PlayEntity { kind, id, shuffle }
        }
        core_player::Command::AddToQueue { tracks } => PlayerCommand::AddToQueue {
            tracks: tracks.into_iter().map(track_ref).collect(),
        },
        core_player::Command::PlayNext { tracks } => PlayerCommand::PlayNext {
            tracks: tracks.into_iter().map(track_ref).collect(),
        },
        core_player::Command::ReplaceUpcoming { tracks } => PlayerCommand::ReplaceUpcoming {
            tracks: tracks.into_iter().map(track_ref).collect(),
        },
        core_player::Command::Remove { index, key } => PlayerCommand::Remove { index, key },
        core_player::Command::Move { from, to } => PlayerCommand::Move { from, to },
        core_player::Command::ClearUpcoming => PlayerCommand::ClearUpcoming,
        core_player::Command::UndoClear => PlayerCommand::UndoClear,
        core_player::Command::SetShuffle { on } => PlayerCommand::SetShuffle { on },
        core_player::Command::CycleRepeat => PlayerCommand::CycleRepeat,
        core_player::Command::SetVolume { v } => PlayerCommand::SetVolume { v },
        core_player::Command::ToggleMute => PlayerCommand::ToggleMute,
        core_player::Command::StartRadio { kind, id } => PlayerCommand::StartRadio { kind, id },
        core_player::Command::StartTrackRadio { seed } => PlayerCommand::StartTrackRadio {
            seed: track_ref(seed),
        },
        core_player::Command::StartFlow { style } => PlayerCommand::StartFlow { style },
    }
}

/// A core track reference as the FFI's own record.
fn track_ref(track: core_player::TrackRef) -> TrackRef {
    TrackRef {
        key: track.key,
        id: track.id,
        title: track.title,
        artists: track.artists,
        album: track.album,
        album_id: track.album_id,
        artist_id: track.artist_id,
        cover: track.cover,
        duration_s: track.duration_s,
        episode: track.episode,
        liked: track.liked,
        artist_refs: crate::player::people(track.artist_refs),
        source: track.source,
        gain: track.gain,
    }
}

/// The phone's player as the remote host drives it, following its own news.
pub(crate) fn host_player(player: Arc<PlayerApi>) -> Arc<dyn HostPlayer> {
    let adapter = FfiPlayer::new(Arc::clone(&player));
    player.subscribe(Box::new(Feed(Arc::clone(&adapter))));
    adapter
}

/// Bind the process's remote-control service AND the phone's player to it.
///
/// One call from `:feature:remote`'s own door (`RemoteCore`), which every call of
/// this file goes through. It resumes what the session already is: a device that
/// was lent before asks the server ONCE whether a link still points here; a
/// session that is a loan starts driving. Nothing else is sent.
#[uniffi::export(async_runtime = "tokio")]
pub async fn remote_attach(core: Arc<NzCore>) -> Result<(), NzError> {
    let service = service::attach(core.core());
    if !service.has_player() {
        service.attach_player(host_player(core.player()));
    }
    // This device's id, the one a link points at: created on first attach, so a
    // link made later names a phone the server already knows.
    let _ = service.device();
    if service.grant().is_some() {
        service.start_loan().await.map_err(NzError::from)?;
    } else {
        service.resume_host().await.map_err(NzError::from)?;
        service.start_here();
    }
    Ok(())
}

/// Detach: stop both roles and join the service's thread. The app never needs it
/// (Android kills the process); a test that rebuilds a core does.
#[uniffi::export]
pub fn remote_shutdown() {
    service::shutdown();
}

// `async_runtime = "tokio"`: an async export runs on THIS crate's runtime, not on
// the caller's thread. Without it the first request of a claim was answered
// `Internal { detail: "there is no reactor running, must be called from the
// context of a Tokio 1.x runtime" }` on a device — measured on the emulator,
// 2026-11-18, its claim screen printing exactly that sentence.
#[uniffi::export(async_runtime = "tokio")]
impl RemoteApi {
    /// The chip and the banner, composed. Synchronous and cheap: the screen
    /// reads it once per pushed change, and on the repaint that follows.
    pub fn status(&self) -> Result<RemoteStatus, NzError> {
        Ok(service()?.status().into())
    }

    /// The loan's view of the owner's player. The position inside it is the
    /// owner's published line extrapolated — see [`RemoteApi::position`] for the
    /// per-frame read.
    pub fn now(&self) -> Result<RemoteNow, NzError> {
        Ok(service()?.now().into())
    }

    /// Where the owner's track is right now: the HOT read a progress bar calls
    /// each visible frame (an atomic plus the published line), and NOTHING while
    /// the screen is off.
    pub fn position(&self) -> Result<f64, NzError> {
        Ok(service()?.position())
    }

    /// The owner's queue, windowed (`ListHandle`): 4 000 rows never cross whole.
    /// Ask again when [`RemoteNow::queue_version`] moved.
    pub fn queue(&self) -> Result<Arc<ListHandle>, NzError> {
        let service = service()?;
        let core = Arc::clone(service.core());
        Ok(crate::lists::open_rows(&core, service.queue_rows()))
    }

    /// The links this device made, as last read — memory only: a token is a
    /// capability, and the SPA keeps no offline copy either.
    pub fn cached_links(&self) -> Result<Vec<RemoteLink>, NzError> {
        Ok(service()?
            .cached_links()
            .into_iter()
            .map(RemoteLink::from)
            .collect())
    }

    /// `GET /api/remote/links?device=` — every live link onto this device. ONE
    /// request on the `User` lane, counted under `remote`.
    pub async fn links(&self) -> Result<Vec<RemoteLink>, NzError> {
        let rows = service()?.links().await.map_err(NzError::from)?;
        Ok(rows.into_iter().map(RemoteLink::from).collect())
    }

    /// Makes a claim link and returns it, so the sheet can show its QR code and
    /// share it. `duration` is one of [`RemoteApi::durations`]' ids.
    pub async fn create_link(
        &self,
        level: String,
        duration: String,
        label: Option<String>,
    ) -> Result<RemoteLink, NzError> {
        let row = service()?
            .create_link(&level, &duration, label.as_deref())
            .await
            .map_err(NzError::from)?;
        Ok(row.into())
    }

    /// Cuts ONE link: the controller it let in ends on its very next request.
    pub async fn revoke_link(&self, id: String) -> Result<(), NzError> {
        service()?.revoke_link(&id).await.map_err(NzError::from)
    }

    /// « Tout couper » — every link onto this device.
    pub async fn revoke_all(&self) -> Result<(), NzError> {
        service()?.revoke_all().await.map_err(NzError::from)
    }

    /// Claims `/rc/<token>`: from now on this device controls that player.
    pub async fn claim(&self, token: String) -> Result<RemoteGrant, NzError> {
        let grant = service()?.claim(&token).await.map_err(NzError::from)?;
        Ok(grant.into())
    }

    /// Starts driving the owner's player (after a claim, or at the attach of a
    /// session that is a loan).
    pub async fn start_loan(&self) -> Result<(), NzError> {
        service()?.start_loan().await.map_err(NzError::from)
    }

    /// One step of the loan's traffic, for a test that owns the events: read
    /// `/api/remote/state`, adopt it, follow the line. The app's own loop does
    /// this itself, several times a second.
    pub async fn step_loan(&self) -> Result<(), NzError> {
        service()?.step_loan().await.map_err(NzError::from)
    }

    /// Hands the loan back. Returns the account the server restored, when it
    /// named one.
    pub async fn leave(&self) -> Result<Option<String>, NzError> {
        service()?.leave().await.map_err(NzError::from)
    }

    /// One transport command for the owner's player: optimistic (the view changes
    /// in the same frame), then POSTed. A level that refuses it changes NOTHING
    /// and its French sentence is the error's.
    pub async fn send(&self, command: RemoteCommand) -> Result<(), NzError> {
        service()?.send(command.into()).await.map_err(NzError::from)
    }

    /// Starts answering a controller: called right after a link is made, and
    /// again at the attach of a device that was lent before.
    pub async fn start_host(&self) -> Result<(), NzError> {
        service()?.start_host().await.map_err(NzError::from)
    }

    /// Asks the server once whether a link still points here. `false` when this
    /// device was never lent — the case that must cost ZERO requests.
    pub async fn resume_host(&self) -> Result<bool, NzError> {
        service()?.resume_host().await.map_err(NzError::from)
    }

    /// « Appareils »: the other players of the account, asked while the list
    /// is on screen.
    pub async fn devices(&self) -> Result<RemoteDevices, NzError> {
        Ok(service()?.devices().await.map_err(NzError::from)?.into())
    }

    /// This device's name for the others; empty gives it its own back.
    pub async fn rename_device(&self, name: String) -> Result<String, NzError> {
        service()?.rename(&name).await.map_err(NzError::from)
    }

    /// Takes control of `device`; with `bring`, this phone's queue starts there.
    pub async fn drive(&self, device: String, name: String, bring: bool) -> Result<(), NzError> {
        let service = service()?;
        if bring {
            service.drive_with_queue(&device, &name).await
        } else {
            service.drive(&device, &name).await
        }
        .map_err(NzError::from)
    }

    /// Takes this player back from the account's own device that drives it.
    pub async fn take_back(&self) -> Result<(), NzError> {
        service()?.take_back().await.map_err(NzError::from)
    }

    /// « Diffuser »: the screens this account drives.
    pub async fn screens(&self) -> Result<Vec<RemoteScreen>, NzError> {
        let screens = service()?.screens().await.map_err(NzError::from)?;
        Ok(screens.into_iter().map(Into::into).collect())
    }

    /// A new screen, or the television that shows `code`.
    pub async fn screen_create(&self, code: Option<String>) -> Result<RemoteScreen, NzError> {
        let made = service()?.screen_create(code.as_deref()).await;
        Ok(made.map_err(NzError::from)?.into())
    }

    /// `name`, `view` (`title`, `next`, `animation`), `quality`: what is given.
    pub async fn screen_set(
        &self,
        id: String,
        name: Option<String>,
        view: Option<String>,
        quality: Option<String>,
    ) -> Result<RemoteScreen, NzError> {
        let set = service()?
            .screen_set(&id, name.as_deref(), view.as_deref(), quality.as_deref())
            .await;
        Ok(set.map_err(NzError::from)?.into())
    }

    /// The screen stops, its link is dead.
    pub async fn screen_cut(&self, id: String) -> Result<(), NzError> {
        service()?.screen_cut(&id).await.map_err(NzError::from)
    }

    /// This phone's model: its name until the person gives it one.
    pub fn set_device_label(&self, label: String) -> Result<(), NzError> {
        service()?.set_label(&label);
        Ok(())
    }

    /// Stops answering (a logout, the person's own switch).
    pub fn stop_host(&self) -> Result<(), NzError> {
        service()?.stop_host();
        Ok(())
    }

    /// Whether this phone was ever lent: what decides whether a launch probes.
    pub fn hosted_before(&self) -> Result<bool, NzError> {
        Ok(service()?.hosted_before())
    }

    /// The levels the sheet offers, `admin` only to an administrator.
    pub fn levels(&self) -> Result<Vec<RemoteLevel>, NzError> {
        Ok(service()?
            .levels()
            .into_iter()
            .map(RemoteLevel::from)
            .collect())
    }

    /// The four durations the sheet offers (`RemoteSheet.svelte#DURATIONS`).
    pub fn durations(&self) -> Result<Vec<RemoteDuration>, NzError> {
        Ok(service::DURATIONS
            .iter()
            .map(|id| RemoteDuration {
                id: (*id).to_owned(),
                label: duration_label(id).to_owned(),
            })
            .collect())
    }

    /// This device's own settings, resolved: the loan's Réglages keeps them apart
    /// from the owner's (`mode.js`).
    pub fn local_settings(&self) -> Result<RemoteLocalSettings, NzError> {
        Ok(service()?.local_settings().into())
    }

    /// Registers a listener and answers its id: a status is pushed on every
    /// CHANGE (a controller arrived, a tap was acked, the loan ended), never on a
    /// timer. The screen hands the id back to [`RemoteApi::unsubscribe`] when it
    /// goes away (audit finding 16: the list used to only grow).
    pub fn subscribe(&self, listener: Box<dyn RemoteListener>) -> Result<u64, NzError> {
        Ok(service()?.subscribe(Arc::new(Sink(Arc::from(listener)))))
    }

    /// Drops the listener [`RemoteApi::subscribe`] answered `id` for — really
    /// removed from the core's list. Idempotent, and a no-op before attach.
    pub fn unsubscribe(&self, id: u64) {
        if let Ok(service) = service() {
            service.unsubscribe(id);
        }
    }
}

/// `RemoteSheet.svelte#DURATIONS`'s labels.
fn duration_label(id: &str) -> &'static str {
    match id {
        "1h" => "1 heure",
        "1d" => "1 jour",
        "7d" => "7 jours",
        _ => "Sans limite",
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|error| error.into_inner())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The wire's repeat spellings and the machine's are one vocabulary: a
    /// mismatch would make a controller's repeat button do nothing visible.
    #[test]
    fn repeat_crosses_as_the_wire_spells_it() {
        for (machine, wire) in [
            (core_player::Repeat::Off, "off"),
            (core_player::Repeat::All, "all"),
            (core_player::Repeat::One, "one"),
        ] {
            assert_eq!(service::repeat_wire(machine), wire);
            assert_eq!(
                core_repeat(crate::player::Repeat::Off),
                core_player::Repeat::Off
            );
        }
    }

    /// Every duration the sheet offers has a French label and a TTL the core
    /// accepts — a chip with no label would print an empty pill.
    #[test]
    fn every_duration_has_a_label_and_a_ttl() {
        for id in service::DURATIONS {
            assert!(service::ttl_for(id).is_some(), "{id} a un TTL");
            assert!(!duration_label(id).is_empty(), "{id} a un libellé");
        }
        assert_eq!(service::ttl_for("1h"), Some(Some(3600)));
        assert_eq!(service::ttl_for("none"), Some(None));
        assert_eq!(service::ttl_for("2h"), None);
    }

    /// A `PlayQueue` crosses with its rows, so a controller's "play this album"
    /// is not a queue of phantom rows.
    #[test]
    fn a_queue_command_carries_its_rows() {
        let command = core_player::Command::PlayQueue {
            tracks: vec![core_player::TrackRef {
                key: "row-1".to_owned(),
                id: "3135556".to_owned(),
                title: "Titre".to_owned(),
                artists: "Artiste".to_owned(),
                duration_s: 200,
                ..core_player::TrackRef::default()
            }],
            start: 0,
            context: None,
        };
        match player_command(command) {
            PlayerCommand::PlayQueue { tracks, .. } => {
                assert_eq!(tracks.len(), 1);
                assert_eq!(tracks[0].title, "Titre");
                assert_eq!(tracks[0].id, "3135556");
            }
            other => panic!("une file attendue, reçu {other:?}"),
        }
    }
}
