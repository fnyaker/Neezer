//! THIS device's player, lent: the controlled side.
//!
//! The protocol is `nz_remote::host`'s (`SC5`, extracted from the desktop's
//! `wiring/remote_host.rs`): the wire session (poll `since`/`chan`, publish,
//! `ack`, the queue's fingerprint, the settings a controller may read), the two
//! keys this device keeps (`remote.device`, `remote.hosted`) and the poll loop.
//! What lives here is the half that has to know THIS app — the same half the
//! desktop keeps in its own adapter, because it touches its player:
//!
//! - [`HostPlayer`], the seam to the phone's one player: what a controller sees
//!   it doing ([`HostPlayer::now`]), its queue's rows, and how a command it sent
//!   is applied (through `Player::command`, the ONE transport path a tap, a
//!   notification and the car card already take, so the engine, the crossfade
//!   and the queue top-ups follow as if the owner had tapped);
//! - [`HostNow`] → `nz_remote::host::Published`, so the projection from the
//!   player onto the wire is written once;
//! - [`tick`], the foreground step the service's own thread calls: drain what a
//!   poll queued, apply it, hand the queue over when it moved, publish the state.
//!
//! # The rules this file keeps
//!
//! - **Nothing is sent while nothing is lent.** The poll loop starts only when a
//!   link points here ([`Host::start`]), asks the server once at a launch of a
//!   device that was lent before ([`Host::resume`]), and stops the moment the
//!   server says no link is left. A phone nobody drives spends **0 requests**
//!   (the acceptance counts them on `NzCore::stats`).
//! - **A command is never retried.** It arrives in a poll, is applied once, and
//!   the next publish's `ack` says it ran. A command older than the server's own
//!   `CMD_TTL` never even arrives (`remote.py#remote_host_poll`).
//! - **Rule 1**: every loop request is `Lane::User` and tagged `remote`, and the
//!   queue is handed over only when its version moved, so a controller on a
//!   borrowed player costs the owner nothing he can hear.

use std::sync::Arc;

use nz_api::Api;
use nz_player::Command as WireCommand;
use nz_remote::host::{self, HostStatus, Published, RemoteHost};
use serde_json::{Value, json};

use crate::core::Core;
use crate::lists::Row;
use crate::player;

/// What a controller sees this player doing, projected from the player itself.
///
/// A plain struct on purpose: the phone's player is `nz-core::player`'s, the
/// desktop's is its own `AppState`, and both hand the same six numbers to the
/// wire. The screen-shaped rows travel as [`Row`]s, never as `Entry`s, because
/// this core's player exposes what a list DRAWS.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct HostNow {
    pub index: i64,
    pub playing: bool,
    /// The position the person HEARS: `nz-audio`'s clock, which already
    /// subtracts the device latency (D9's rule, and what a controller's seek bar
    /// must show).
    pub p: f64,
    pub duration: f64,
    pub volume: f64,
    pub muted: bool,
    pub shuffle: bool,
    /// `off`, `all`, `one` — the wire's spellings, not this machine's.
    pub repeat: String,
    /// `playing`, `paused` or `idle` (`playbackStatus`).
    pub status: String,
    /// The track that is playing, as the row a list draws it.
    pub current: Option<Row>,
    /// The title this player last gave up on, while it is news
    /// (`nz_remote::host::FaultNews::recent`, 15 s): the person driving it from
    /// another phone sees no toast here, and without it a tap on a title that
    /// cannot play (YouTube unreachable, a dead track) seemed to do nothing.
    pub fault: Option<nz_remote::host::Fault>,
    /// Where the queue came from (`state.context`), as the web publishes it: the
    /// controller's lists mark the playlist or the album that is playing.
    pub context: Option<nz_player::Context>,
}

/// What this module asks of the phone's player.
///
/// Implemented once, in `nz-ffi/src/remote.rs`, over the process's ONE
/// `PlayerApi` (`MB3c`'s rule): a second `Player` would hold a second queue and
/// sound nothing. The desktop's equivalent is its `AppState`, which is why the
/// trait lives in the core and not in the FFI file.
pub trait HostPlayer: Send + Sync {
    /// The state a controller sees, built from the player right now.
    fn now(&self) -> HostNow;

    /// The queue's rows. Called only when [`queue_version`](Self::queue_version)
    /// moved — cloning 4 000 rows every 120 ms is the cost this rule exists for.
    fn queue_rows(&self) -> Vec<Row>;

    /// The queue's composition version (`Player::queue_version`).
    fn queue_version(&self) -> u64;

    /// The process's player itself, when this adapter has one (a test's fake does
    /// not): its queue crosses with every field the web's does, where a [`Row`]
    /// has lost some, and the sound's settings are its own.
    fn player(&self) -> Option<Arc<player::Player>> {
        None
    }

    /// Apply what a controller asked, through the app's ONE transport path.
    /// `tap_ns` is 0: the click happened on the other device, so this device has
    /// no tap instant to attribute.
    fn apply(&self, commands: &[player::Command]);
}

/// The host side of the service.
pub(crate) struct Host {
    core: Arc<Core>,
    player: Arc<dyn HostPlayer>,
    /// The client every loop request goes through (tagged `remote`).
    api: super::wire::Follow,
    /// The queue version whose rows were last handed to the wire: the ONE thing
    /// that decides whether 4 000 rows are cloned.
    held_queue: std::sync::Mutex<u64>,
    /// The settings last handed to the wire, and the steps since they were
    /// compared with the device's.
    held_settings: std::sync::Mutex<(Value, u32)>,
}

/// One change of a setting made on THIS phone reaches the controller within a
/// second: compared every so many [`tick`](Host::tick)s, because a comparison
/// reads them all from the store and nobody watches a switch 8 times a second.
const SETTINGS_EVERY: u32 = 8;

/// A seek stops this far from the end (`commands.js#runCommand`): landing on it
/// ended the title instead of showing its last instant.
const SEEK_END_S: f64 = 0.25;

impl Host {
    /// The client of the session as it is NOW (see [`super::wire::Follow`]).
    pub(crate) fn api(&self) -> Arc<Api> {
        self.api.current(&self.core)
    }

    pub(crate) fn new(core: Arc<Core>, player: Arc<dyn HostPlayer>, api: Arc<Api>) -> Host {
        Host {
            core,
            player,
            api: super::wire::Follow::new(api),
            held_queue: std::sync::Mutex::new(0),
            held_settings: std::sync::Mutex::new((Value::Null, 0)),
        }
    }

    /// Hand the settings a controller sees to the wire when they changed — or
    /// anyway (`again`), for a controller whose value this phone refused: its own
    /// Réglages only snaps back on a new version.
    fn hand_over_settings(&self, host: &RemoteHost, again: bool) {
        let settings = super::settings::snapshot(&self.core, self.player.player().as_ref());
        let mut held = lock(&self.held_settings);
        held.1 = 0;
        if again || held.0 != settings {
            held.0 = settings.clone();
            host.publish_settings(settings);
        }
    }

    /// This device's stable remote id (`remote.device`, `lib/remote/device.js`).
    pub(crate) fn device(&self) -> String {
        host::device_id(self.core.cache())
    }

    /// What the chip paints.
    pub(crate) fn status(&self) -> HostStatus {
        RemoteHost::get()
            .map(|host| host.status())
            .unwrap_or_default()
    }

    /// Whether the loops are running.
    pub(crate) fn running(&self) -> bool {
        RemoteHost::get().is_some_and(|host| host.running())
    }

    /// Whether this device was ever lent — the key that makes a launch ask the
    /// server once instead of never or always.
    pub(crate) fn hosted_before(&self) -> bool {
        RemoteHost::hosted(self.core.cache())
    }

    /// Wire the process's host service to this core's client and cache, once per
    /// session (a re-login replaces the client, so the pointer decides).
    ///
    /// A device that was never lent starts NOTHING and asks NOTHING: the feature
    /// costs a launch zero requests until somebody uses it (rule 3), and no other
    /// area's tests inherit a loop they do not drive.
    pub(crate) fn ensure(&self, runtime: tokio::runtime::Handle) {
        let host = RemoteHost::ensure(
            self.api(),
            self.core.cache().clone(),
            self.device(),
            runtime,
        );
        if self.hosted_before() {
            // The settings a controller may change: handed over here, so its own
            // Réglages shows them from its first read.
            self.hand_over_settings(&host, true);
        }
    }

    /// Ask the server whether a link still points here, and answer again if one
    /// does — the call a launch makes, so a restart with a live link does not
    /// strand a controller on "Lecteur hors ligne".
    pub(crate) fn resume(&self, runtime: tokio::runtime::Handle) {
        self.ensure(runtime);
        RemoteHost::get().unwrap().resume(self.hosted_before());
    }

    /// Start answering (a link was just made on this device, or one was found at
    /// a launch). Idempotent.
    pub(crate) fn start(&self, runtime: tokio::runtime::Handle) {
        self.ensure(runtime);
        if let Some(host) = RemoteHost::get() {
            self.hand_over_settings(&host, true);
            host.start();
        }
    }

    /// Stop answering. Nothing is sent anywhere afterwards.
    /// Answer the account's own device that took control, for as long as it
    /// does: no link, so nothing to remember for the next launch.
    pub(crate) fn answer(&self, runtime: tokio::runtime::Handle) {
        self.ensure(runtime);
        if let Some(host) = RemoteHost::get() {
            self.hand_over_settings(&host, true);
            host.answer();
        }
    }

    pub(crate) fn stop(&self) {
        if let Some(host) = RemoteHost::get() {
            host.stop();
        }
    }

    /// The owner's always-reachable button: stop the loops FIRST (nothing may be
    /// sent on a link that is being cut), then cut every link onto this device.
    pub(crate) async fn cut_all(&self) -> Result<(), crate::core::CoreError> {
        if let Some(host) = RemoteHost::get() {
            host.stop();
        }
        super::wire::revoke_device(&self.api(), &self.device()).await
    }

    /// One foreground step: apply what a poll queued, then hand over what this
    /// player is doing. Called by the service's own thread every 120 ms while the
    /// loops run, which is the desktop's `spawn_tick` cadence — and does NOTHING
    /// when nothing is lent.
    pub(crate) fn tick(&self) {
        let Some(host) = RemoteHost::get() else {
            return;
        };
        if !host.running() {
            return;
        }
        // 1. What a controller asked, applied through the one transport path.
        let pending = host.drain_pending();
        let ran = pending.len();
        let mut settings_asked = false;
        for item in pending {
            match item {
                host::Pending::Command(command) => {
                    let now = self.player.now();
                    let keys = || self.entries().iter().map(|e| e.key().to_owned()).collect();
                    match resolve_row(command, keys) {
                        Some(command) => {
                            let command = short_of_the_end(command, now.duration);
                            self.player.apply(&core_commands(command, now.shuffle));
                        }
                        None => tracing::debug!("ligne disparue de la file : commande ignorée"),
                    }
                }
                host::Pending::Setting { key, value } => {
                    // The crate does not decide what THIS build lends: the key
                    // must be one of ours, and its value is validated by the
                    // same `check` Réglages uses. A refused write changes
                    // nothing, and the controller's card snaps back on its next
                    // read — the honest answer.
                    let player = self.player.player();
                    match super::settings::apply(&self.core, player.as_ref(), &key, &value) {
                        Some(Ok(())) => {}
                        Some(Err(error)) => {
                            tracing::debug!(key, %error, "réglage de télécommande refusé");
                        }
                        None => tracing::debug!(key, "réglage non prêté, ignoré"),
                    }
                    settings_asked = true;
                }
                host::Pending::Ignored(op) => {
                    tracing::debug!(op, "commande de contrôle ignorée");
                }
            }
        }
        let due = {
            let mut held = lock(&self.held_settings);
            held.1 += 1;
            held.1 >= SETTINGS_EVERY
        };
        if settings_asked || due {
            self.hand_over_settings(&host, settings_asked);
        }
        // 2. What this player is doing: the queue first when it moved, then the
        // state that describes it, so the two never travel out of step.
        let version = self.player.queue_version();
        {
            let mut held = lock(&self.held_queue);
            if *held != version {
                *held = version;
                host.hand_over_queue(version, &self.entries());
            }
        }
        host.publish_state(published(self.player.now()));
        // Last: the ack leaves with the state the commands made, never before.
        host.note_applied(ran);
    }

    /// The queue as it crosses: the player's own entries, else its rows'.
    fn entries(&self) -> Vec<Arc<nz_player::Entry>> {
        match self.player.player() {
            Some(player) => player.queue_entries(),
            None => self
                .player
                .queue_rows()
                .iter()
                .map(entry_of)
                .map(Arc::new)
                .collect(),
        }
    }
}

/// A `seek` that stops short of the end ([`SEEK_END_S`]).
fn short_of_the_end(command: WireCommand, duration: f64) -> WireCommand {
    match command {
        WireCommand::Seek { args } if duration > 0.0 => {
            WireCommand::seek(args.t.clamp(0.0, (duration - SEEK_END_S).max(0.0)))
        }
        other => other,
    }
}

/// What one publish carries, from the player's own numbers.
fn published(now: HostNow) -> Published {
    Published {
        index: now.index,
        playing: now.playing,
        p: now.p,
        duration: now.duration,
        volume: now.volume,
        muted: now.muted,
        shuffle: now.shuffle,
        repeat: now.repeat,
        status: now.status,
        track: now.current.as_ref().map(slim_track),
        context: now
            .context
            .and_then(|context| serde_json::to_value(context).ok()),
        fault: now.fault,
    }
}

/// A track as the other side needs it: what the lists and the player DRAW, and
/// nothing else (`commands.js#slimTrack`).
///
/// A 5 000-track queue crosses in full whenever it changes, and a podcast
/// episode's description alone can be a paragraph: the keys below are the SPA's
/// own list, cut to what a [`Row`] carries.
pub(super) fn slim_track(row: &Row) -> Value {
    let id = if playable(&row.id) {
        row.id.clone()
    } else {
        row.key.clone()
    };
    let mut out = json!({
        "id": id,
        "title": row.title,
        "duration": row.duration_s,
        "explicit": row.explicit,
        "cover": row.cover,
        "unavailable": row.unavailable,
        "local": row.source == "local",
    });
    if nz_player::is_other_source(&row.source) {
        // `slimTrack`'s `source`: the controller's « YT » chip, and a title it
        // sends back stays one.
        out["source"] = json!(row.source);
    }
    if !row.artists.is_empty() {
        out["artist"] = json!({ "name": row.artists });
    }
    if !row.album.is_empty() || row.album_id.is_some() {
        out["album"] = json!({
            "id": row.album_id,
            "title": row.album,
            "cover": row.cover,
        });
    }
    out
}

/// Whether a string can stand in a URL path segment (`commands.js#playableId`).
fn playable(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

/// A queue row as the entry the wire's fingerprint and body are built from.
pub(crate) fn entry_of(row: &Row) -> nz_player::Entry {
    let id = if playable(&row.id) {
        row.id.clone()
    } else {
        row.key.clone()
    };
    let mut entry = nz_player::Entry::new(id.clone());
    entry.title = if row.title.is_empty() {
        id
    } else {
        row.title.clone()
    };
    entry.duration = row.duration_s;
    entry.gain = row.gain;
    entry.cover = row.cover.clone();
    entry.local = (row.source == "local").then_some(true);
    entry.source = nz_player::is_other_source(&row.source).then(|| row.source.clone());
    entry.unavailable = row.unavailable.then_some(true);
    entry.explicit = row.explicit.then_some(true);
    if !row.artists.is_empty() {
        entry.artist = Some(nz_player::EntryArtist {
            id: None,
            deezer_id: row.artist_refs.first().map(|artist| artist.id.clone()),
            name: row.artists.clone(),
            role: None,
        });
    }
    if !row.album.is_empty() || row.album_id.is_some() {
        entry.album = Some(nz_player::EntryAlbum {
            id: row.album_id.clone(),
            deezer_id: None,
            title: row.album.clone(),
            cover: row.cover.clone(),
        });
    }
    entry
}

/// Where the row a command names is NOW (`commands.js#resolveIndex`): the
/// controller's view may be behind (a Flow top-up, the owner's own edit), so a
/// row travels by index AND key — the index while it still holds that key, else
/// the nearest row that does, else `None`: a jump to the wrong title, or another
/// title taken out of the queue, is worse than nothing. A `move`'s destination is
/// carried over by however far the row itself moved. `keys` is read only for a
/// command that names a row, so an ordinary one never walks the queue
/// (MOBILERS06-04).
pub(crate) fn resolve_row(
    command: WireCommand,
    keys: impl FnOnce() -> Vec<String>,
) -> Option<WireCommand> {
    use nz_player::Command as Wire;
    let (i, id) = match &command {
        Wire::Jump { args } | Wire::RemoveAt { args } => (args.i, args.id.as_deref()),
        Wire::Move { args } => (args.i, args.id.as_deref()),
        _ => return Some(command),
    };
    let Some(id) = id.filter(|id| !id.is_empty()) else {
        return Some(command);
    };
    // An older controller names a title by its Deezer number.
    let id = nz_player::migrate_key(id);
    let keys = keys();
    let at = keys
        .iter()
        .enumerate()
        .filter(|(_, key)| **key == id || nz_player::migrate_key(key) == id)
        .map(|(at, _)| at as i64)
        .min_by_key(|at| (at - i).abs())?;
    Some(match command {
        Wire::Jump { .. } => Wire::jump_named(at as usize, keys[at as usize].clone()),
        Wire::RemoveAt { .. } => Wire::remove_named(at as usize, keys[at as usize].clone()),
        Wire::Move { mut args } => {
            args.to = (args.to + at - args.i).clamp(0, keys.len() as i64 - 1);
            args.i = at;
            Wire::Move { args }
        }
        other => other,
    })
}

/// A command that came over the wire, as this player's own commands.
///
/// One wire op is one of ours; `toggle_shuffle` reads the player's state
/// (`shuffle_now`) because the core's command is a SET. Everything else is one
/// for one — the wire's tags ARE `commands.js`'s op names, which is
/// why a remote command is DECODED by `nz-remote` and never re-dispatched here.
pub(crate) fn core_commands(command: WireCommand, shuffle_now: bool) -> Vec<player::Command> {
    use nz_player::Command as Wire;
    match command {
        Wire::Play { .. } => vec![player::Command::Play],
        Wire::Pause { .. } => vec![player::Command::Pause],
        Wire::Toggle { .. } => vec![player::Command::Toggle],
        Wire::Next { .. } => vec![player::Command::Next],
        Wire::Prev { .. } => vec![player::Command::Prev],
        Wire::Seek { args } => vec![player::Command::Seek { s: args.t.max(0.0) }],
        Wire::Jump { args } => vec![player::Command::Jump {
            index: args.i.max(0) as u32,
            key: args.id.unwrap_or_default(),
        }],
        Wire::RemoveAt { args } => vec![player::Command::Remove {
            index: args.i.max(0) as u32,
            key: args.id.unwrap_or_default(),
        }],
        Wire::Move { args } => vec![player::Command::Move {
            from: args.i.max(0) as u32,
            to: args.to.max(0) as u32,
        }],
        Wire::ClearUpcoming { .. } => vec![player::Command::ClearUpcoming],
        Wire::SetVolume { args } => vec![player::Command::SetVolume {
            v: args.v.clamp(0.0, 1.0) as f32,
        }],
        Wire::ToggleMute { .. } => vec![player::Command::ToggleMute],
        // A TOGGLE: it was `on: true` every time, so a controller could turn
        // shuffle on and never off again.
        Wire::ToggleShuffle { .. } => vec![player::Command::SetShuffle { on: !shuffle_now }],
        Wire::CycleRepeat { .. } => vec![player::Command::CycleRepeat],
        Wire::AddToQueue { args } => vec![player::Command::AddToQueue {
            tracks: tracks_of(args.tracks),
        }],
        Wire::PlayNext { args } => vec![player::Command::PlayNext {
            tracks: tracks_of(args.tracks),
        }],
        Wire::PlayQueue { args } => vec![match args.at {
            None => player::Command::PlayQueue {
                tracks: tracks_of(args.tracks),
                start: args.start as u32,
                context: args.context,
            },
            Some(at_s) => player::Command::PlayAt {
                tracks: tracks_of(args.tracks),
                start: args.start as u32,
                at_s,
                context: args.context,
            },
        }],
        // `stores.js#shufflePlay`, the player's own: the WHOLE list shuffled
        // from its first row. As « play in order, then shuffle on » the first
        // row was always the list's first.
        Wire::ShufflePlay { args } => vec![player::Command::ShufflePlay {
            tracks: tracks_of(args.tracks),
            context: args.context,
        }],
    }
}

/// The wire's entries, as the phone's queue names a track.
fn tracks_of(entries: Vec<nz_player::Entry>) -> Vec<player::TrackRef> {
    entries.iter().map(track_of).collect()
}

/// One wire entry as the row the phone's player draws and resolves by id.
fn track_of(entry: &nz_player::Entry) -> player::TrackRef {
    player::TrackRef {
        key: entry.key().to_owned(),
        id: entry.reference().unwrap_or(entry.key()).to_owned(),
        title: entry.title.clone(),
        artists: player::entry_artist_line(entry),
        album: entry
            .album
            .as_ref()
            .map(|album| album.title.clone())
            .unwrap_or_default(),
        album_id: entry
            .album
            .as_ref()
            .and_then(|album| album.id.clone().or_else(|| album.deezer_id.clone())),
        artist_id: entry
            .artist
            .as_ref()
            .and_then(|artist| artist.id.clone().or_else(|| artist.deezer_id.clone())),
        cover: entry.cover.clone(),
        duration_s: entry.duration,
        episode: entry.is_podcast(),
        liked: false,
        artist_refs: if entry.is_podcast() {
            Vec::new()
        } else {
            player::entry_artist_refs(entry)
        },
        // A YouTube hit a friend sent stays one on this player (and in what it
        // publishes back): `slimTrack`'s `source` since #518.
        source: entry.source.clone(),
        gain: entry.gain,
    }
}

fn lock<T>(mutex: &std::sync::Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|error| error.into_inner())
}
