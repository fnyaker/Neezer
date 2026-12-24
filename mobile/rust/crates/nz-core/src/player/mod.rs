//! The player: the queue, the engine and every playback rule of the SPA and of
//! the old native player, in Rust, behind one object.
//!
//! Owned by **MB3b** (`docs/agents/mobile.md`, "MB3b"). The rules it ports, and
//! where each one comes from:
//!
//! | Behaviour | Its source |
//! |---|---|
//! | the queue, shuffle, repeat, the listen ledger, the effects | `nz-player` (desktop D4) — the SAME state machine the desktop uses |
//! | gapless, crossfade, trim, speed, EQ, the clock | `nz-audio` (desktop D5/D6) through an [`ExternalSink`] |
//! | the source order download → play cache → network, the lanes | [`source`] (`docs/agents/mobile.md`, *Rule 1*) |
//! | the Auto quality ladder | [`quality`] (`docs/agents/desktop.md`, *Streams*) |
//! | the fault policy (2/5/10 s, 4xx skips, three at most) | [`fault`], ported from `NativeRouting.fault` |
//! | listens and an episode's position | [`listen`] (`Player.svelte#flushListen`, `podcastProgress.js`) |
//! | the Flow, the radios, `PlayEntity` | [`flow`] (`lib/flow.js`, `lib/api.js#radioNext`) |
//! | the sleep timer | [`sleep`] (`lib/sleep.js`) |
//! | the queue restored PAUSED at its position | [`persist`] (`nz-cache`'s `Queue`) |
//!
//! # The shape: one lock for a command, one thread for everything else
//!
//! [`Player::command`] takes the machine's lock **exactly once**, applies the
//! command to `nz-player`'s state machine, hands the resulting effects to the
//! worker thread and returns. It never waits on the engine, the network or a
//! listener — that is what "a transport command never blocks its caller" means,
//! and what the acceptance counts (`Player::locks_taken`).
//!
//! Everything that could wait happens on `nz-player`'s own thread, which
//! [`Player::shutdown`] joins: opening a stream, priming the gains and the
//! silence bounds, POSTing a listen, asking the Flow for the next title, writing
//! the queue to SQLite. The engine's events come back through the same channel,
//! so the queue advances on ONE thread and never races a command.
//!
//! | thread | owns | joined by |
//! |---|---|---|
//! | `nz-player` | the effects, the reports, the priming | [`Player::shutdown`] |
//! | `nz-player-events` | the engine's event receiver | [`Player::shutdown`] |
//! | `nz-player-net` (tokio, 2 workers) | every request the engine and the worker make | its `Runtime` is dropped only after both above are joined |
//! | the engine's own (`nz-load-*`, `nz-decode-*`, `nz-audio-spool`) | decode and spool | `Engine::shutdown`, called by [`Player::shutdown`] |
//!
//! Tokio panics — it does not return an error — when a timer is polled on a
//! runtime that is shutting down, so that order is a lifetime, not a detail.
//!
//! # Hot reads
//!
//! [`Player::position`] reads atomics only (`nz-audio`'s clock, the duration the
//! last `Started` carried, the buffered mark). The full-screen player's progress
//! bar calls it every visible frame and NOTHING while the screen is off: Rust
//! pushes [`Snapshot`]s on CHANGE, never on a timer (the old app's 4 Hz tick into
//! a sleeping page queued 115 000 states; there is no page here, and still no
//! tick).

mod fault;
mod flow;
mod head;
mod levels;
mod listen;
mod persist;
pub mod public;
mod quality;
mod ram;
mod sleep;
mod source;
mod warm;

#[cfg(test)]
mod tests;

use crate::core::account::{AccountSink, Left};
pub use fault::{FAULT_SKIPS_MAX, Faults};
pub use flow::{Fill, Filler};
pub use listen::{EpisodeProgress, ListenOutbox, Reports};
pub use persist::Store;
pub use quality::{
    AudioSettings, BANDS, Ladder, MAX_CROSSFADE_S, Normalization, Quality, RUNG_128_BYTES_PER_S,
    RUNG_320_BYTES_PER_S, rung_of,
};
use sleep::Rearm;
pub use sleep::{SLEEP_FADE_MS, SLEEP_REARM_MS, Sleep, SleepState, SleepTimer};

pub use source::{Failures, ServerOpener};

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, MutexGuard, TryLockError};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use nz_audio::{Engine, EngineConfig, EngineEvent, ExternalSink, TrackMeta};
// The queue's own vocabulary, re-exported so `nz-ffi` names ONE crate: a
// `Context` or a `Repeat` crossing the boundary is the same type the machine
// applies, never a copy that could drift.
pub use nz_player::{Context, Effect, Entry, PlayerState, Repeat};
use tokio::sync::watch;

use crate::core::{Core, CoreError};

/// The trim threshold the server measures at, which is the SPA's own default
/// (`stores.js#trimThresholdDb`, `edges.py#DEFAULT_THRESHOLD`).
pub const TRIM_DB: f64 = -45.0;
/// The threshold's range, the SPA's own slider (`AudioEffects.svelte`: −70…−25).
pub const TRIM_DB_MIN: f32 = -70.0;
pub const TRIM_DB_MAX: f32 = -25.0;
/// The read-ahead a network source may spool while somebody is looking (rule 1:
/// a prefetched next track stops instead of downloading itself whole).
pub const READ_AHEAD_ON_BYTES: u64 = 2 * 1024 * 1024;
/// ...and behind a locked screen, so the radio sleeps between bursts instead of
/// trickling for four minutes (`docs/agents/mobile.md`, *Rule 1*).
pub const READ_AHEAD_OFF_BYTES: u64 = 32 * 1024 * 1024;
/// How many titles ahead the gains and the silence bounds are primed
/// (`Player.svelte`'s `GAIN_WINDOW`: the row playing and the eight after it).
pub const PRIME_WINDOW: usize = 9;
/// How long after a row starts a loudness learned late may still be applied to
/// it (`Player.svelte#GAIN_LATE_GRACE`, 2 s): inside it the level landing reads
/// as part of the start, past it it would be an audible jump.
pub const GAIN_LATE_GRACE_S: f64 = 2.0;
/// How long before the end of the row being heard the NEXT row's voice is
/// opened from the network when the warm has not put it on the device yet: the
/// web's crossfade preload starts `fade + 4 s` before the end
/// (`Player.svelte#XFADE_PRELOAD`); a phone's link gets more room. A title
/// shorter than this has its next voice opened at once, as before.
pub const PRELOAD_LEAD_S: f64 = 20.0;
/// A manual open that follows another one within this is a burst of
/// « Suivant »: it waits this long, abandoned by the next tap, so the rows
/// flown over are never fetched nor heard. Android's own media-button handling
/// reads two presses inside `ViewConfiguration.getDoubleTapTimeout()` (300 ms)
/// as one gesture; a lone tap never waits.
pub const BURST_SETTLE_S: f64 = 0.3;
/// The next row's voice waits for its loudness and bounds already being asked,
/// but never closer than this to the end of the row being heard: from there it
/// is opened with what is known, so the handover never waits on an answer.
pub const PRELOAD_HOLD_S: f64 = 10.0;
/// The gain a ducked player drops to (audio focus said "can duck").
pub const DUCK_GAIN: f32 = 0.2;
/// The housekeeping tick, when nothing else is due.
const TICK: Duration = Duration::from_millis(1_000);
/// How long a title waits for the phone's link before it pauses with its cause:
/// a tunnel, a lift, a dead zone; past it the notification would hold the phone
/// awake for a link that may not come back today.
const LINK_WAIT_MS: u64 = 10 * 60 * 1_000;
/// How many snapshots one thread hands to the listeners before the worker takes
/// over ([`Player::deliver`]).
const DELIVERIES: usize = 4;
/// The tick while the sleep timer fades: 15 s in 150 steps, none audible.
const FADE_TICK: Duration = Duration::from_millis(100);
/// The engine's event thread is woken this often to notice a close.
const EVENT_TICK: Duration = Duration::from_millis(200);
/// How long the row after the playing one must stay next before the server is
/// asked to archive it (`Player.svelte`'s `ARCHIVE_DELAY`): a burst of
/// « Suivant » asks for nothing.
const ARCHIVE_DELAY_MS: u64 = 4_000;
/// The queue is written at most this often while it moves.
const PERSIST_EVERY_MS: u64 = 5_000;
/// How long a quit waits for the listens already queued (`ListenOutbox`).
const LISTEN_DRAIN: Duration = Duration::from_secs(2);

// Locks taken by the CURRENT thread, so `command()`'s count is exact even with
// a busy worker taking its own.
thread_local! {
    static TAKEN: std::cell::Cell<u64> = const { std::cell::Cell::new(0) };
}

/// What the transport is doing. `Buffering` is also the state of a fault the
/// policy is retrying: silence WITH a cause, never a lie.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlayState {
    Stopped,
    Buffering,
    Playing,
    Paused,
    Ended,
}

/// Where the sound goes (MB12's verdict is per connection).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct AudioRoute {
    /// `bluetooth`, `usb`, `wired`, `hdmi`, `speaker`.
    pub kind: String,
    pub name: String,
    /// Changes whenever the chosen device does, so a policy is per connection.
    pub conn: String,
}

/// The queue's identity as the caller names it: the key the row carries, the id
/// the server knows, and — when the caller has them — the fields the row DRAWS.
///
/// The display fields are the extension MB3b makes to MB0's two-field stub: a
/// queue row with no title would be a phantom row, and the phone has no route
/// that turns an id back into a track. A bare `{key, id}` is still valid (a
/// queue arriving from another device, a remote command); the row then shows
/// its id as its title, which is honest and visible.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct TrackRef {
    pub key: String,
    pub id: String,
    pub title: String,
    pub artists: String,
    pub album: String,
    pub album_id: Option<String>,
    pub artist_id: Option<String>,
    pub cover: Option<String>,
    pub duration_s: u32,
    /// An episode: no crossfade into or out of it, and the podcast speed.
    pub episode: bool,
    pub liked: bool,
    /// Each credited artist with the id its page opens, main first (the list
    /// row's `artist_refs`). Carried into the queue so the player, the queue and
    /// their menus can open the RIGHT artist of « A, B » (`ArtistLine.svelte`);
    /// empty for a row that names no artist page (then [`TrackRef::artist_id`]
    /// is the only door, as before).
    pub artist_refs: Vec<crate::lists::ArtistRef>,
    /// `youtube` for the YouTube fallback (`slimTrack`'s `source`), `None` for
    /// everything else: what a remote command's row says it is, kept so the
    /// owner's own state publishes it back as one (party-remote.md).
    pub source: Option<String>,
    /// The loudness the list row said, dB ([`crate::lists::Row::gain`]).
    pub gain: Option<f64>,
}

impl TrackRef {
    /// The id a request uses: the row's id when it is one the server accepts in
    /// a path, else the key.
    fn reference(&self) -> Option<String> {
        if playable(&self.id) {
            Some(self.id.clone())
        } else if playable(&self.key) {
            Some(self.key.clone())
        } else {
            None
        }
    }

    /// Whether [`TrackRef::artists`] reads exactly as the credits joined by
    /// « , » (then the queue need not keep the line a second time).
    fn line_is_the_names(&self) -> bool {
        let mut rest = self.artists.as_str();
        for (index, credit) in self.artist_refs.iter().enumerate() {
            if index > 0 {
                match rest.strip_prefix(", ") {
                    Some(tail) => rest = tail,
                    None => return false,
                }
            }
            match rest.strip_prefix(credit.name.as_str()) {
                Some(tail) => rest = tail,
                None => return false,
            }
        }
        rest.is_empty()
    }

    fn entry(&self) -> Option<Entry> {
        let reference = self.reference()?;
        Some(Entry {
            id: reference.clone(),
            deezer_id: (self.id != reference).then(|| self.id.clone()),
            title: if self.title.is_empty() {
                reference
            } else {
                self.title.clone()
            },
            duration: self.duration_s,
            explicit: None,
            local: None,
            podcast: self.episode.then_some(true),
            gain: self.gain.filter(|gain| gain.is_finite()),
            unavailable: None,
            archived: None,
            published: None,
            channel_id: None,
            cover: self.cover.clone(),
            // With credits, the names become one entry each (so each keeps its
            // page) and the line the row DREW stays the line, word for word:
            // « A feat. B » is not rebuilt as « A, B ». Kept only when it
            // differs from the names joined (the common case costs nothing: a
            // 4 000-row queue is held to 4 MB).
            display_artist: (!self.artist_refs.is_empty()
                && !self.artists.is_empty()
                && !self.line_is_the_names())
            .then(|| self.artists.clone()),
            artist: self
                .artist_id
                .as_ref()
                .map(|id| nz_player::EntryArtist {
                    id: Some(id.clone()),
                    deezer_id: None,
                    name: self.artists.clone(),
                    role: None,
                })
                .or_else(|| {
                    self.artist_refs
                        .first()
                        .map(|credit| nz_player::EntryArtist {
                            id: None,
                            deezer_id: Some(credit.id.clone()),
                            name: credit.name.clone(),
                            role: None,
                        })
                }),
            artists: if !self.artist_refs.is_empty() {
                self.artist_refs
                    .iter()
                    .map(|credit| nz_player::EntryArtist {
                        id: None,
                        deezer_id: Some(credit.id.clone()),
                        name: credit.name.clone(),
                        role: None,
                    })
                    .collect()
            } else if self.artists.is_empty() {
                Vec::new()
            } else {
                vec![nz_player::EntryArtist {
                    id: None,
                    deezer_id: None,
                    name: self.artists.clone(),
                    role: None,
                }]
            },
            album: (!self.album.is_empty() || self.album_id.is_some()).then(|| {
                nz_player::EntryAlbum {
                    id: self.album_id.clone(),
                    deezer_id: None,
                    title: self.album.clone(),
                    cover: self.cover.clone(),
                }
            }),
            source: self.source.clone().filter(|source| !source.is_empty()),
            youtube_id: None,
            bitrate: None,
            picked: false,
        })
    }
}

/// `format.js#artistLine` for a queued entry: the server's own line
/// (`display_artist`) when it has one, else the credited names joined, else the
/// one artist's name.
pub(crate) fn entry_artist_line(entry: &Entry) -> String {
    if let Some(line) = entry
        .display_artist
        .as_deref()
        .map(str::trim)
        .filter(|line| !line.is_empty())
    {
        return line.to_owned();
    }
    let names = entry
        .artists
        .iter()
        .map(|artist| artist.name.as_str())
        .filter(|name| !name.is_empty())
        .collect::<Vec<_>>()
        .join(", ");
    if names.is_empty() {
        entry.artist_name().to_owned()
    } else {
        names
    }
}

/// `format.js#credits` + `entity.js#entityRef` for a queued entry: each credited
/// artist that has a page (`id`, else the provider id), main credits first, each
/// id once; the one `artist` when the entry lists none.
pub(crate) fn entry_artist_refs(entry: &Entry) -> Vec<crate::lists::ArtistRef> {
    fn page(artist: &nz_player::EntryArtist) -> Option<crate::lists::ArtistRef> {
        let id = artist
            .id
            .as_deref()
            .filter(|id| !id.is_empty())
            .or_else(|| artist.deezer_id.as_deref().filter(|id| !id.is_empty()))?;
        let name = artist.name.trim();
        if name.is_empty() {
            return None;
        }
        Some(crate::lists::ArtistRef {
            id: id.to_owned(),
            name: name.to_owned(),
        })
    }
    let mut refs: Vec<(bool, crate::lists::ArtistRef)> = entry
        .artists
        .iter()
        .filter_map(|artist| {
            let featured = artist
                .role
                .as_deref()
                .is_some_and(|role| !role.is_empty() && !role.eq_ignore_ascii_case("main"));
            page(artist).map(|credit| (featured, credit))
        })
        .collect();
    if refs.is_empty()
        && let Some(credit) = entry.artist.as_ref().and_then(page)
    {
        refs.push((false, credit));
    }
    // Stable: the server's order within each group.
    refs.sort_by_key(|(featured, _)| *featured);
    // Each page once, and each NAME once: one name on the line is one target,
    // and the first credit (main, row id first) is the one it opens.
    let mut seen = std::collections::HashSet::new();
    refs.into_iter()
        .map(|(_, credit)| credit)
        .filter(|credit| {
            let id = seen.insert(credit.id.clone());
            let name = seen.insert(format!("\u{1F}{}", credit.name.to_lowercase()));
            id && name
        })
        .collect()
}

/// Whether a string can stand in a URL path segment (`commands.js#playableId`).
fn playable(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

/// The current track, as the notification, the sheet and the lock screen draw it.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct NowPlaying {
    pub key: String,
    pub id: String,
    pub title: String,
    pub artists: String,
    pub album: String,
    pub album_id: Option<String>,
    pub artist_id: Option<String>,
    pub cover: Option<String>,
    pub duration_s: f64,
    pub is_episode: bool,
    /// `320`, `128`, `64`, `flac` — the quality actually being fetched.
    pub quality: String,
    /// `deezer` or `local` — what the source chip says.
    pub source: String,
    pub liked: bool,
    /// An episode's show (`trackmenu.js`: « Ouvrir le podcast »).
    pub channel_id: Option<String>,
    /// Each credited artist with its page, main first: the full player's
    /// artist line opens the one tapped (`ArtistLine.svelte`). Empty for an
    /// episode and for a row that names no page.
    pub artist_refs: Vec<crate::lists::ArtistRef>,
}

impl NowPlaying {
    fn from_entry(entry: &Entry, quality: &str, liked: bool) -> NowPlaying {
        let artist_refs = if entry.is_podcast() {
            Vec::new()
        } else {
            entry_artist_refs(entry)
        };
        NowPlaying {
            key: entry.key().to_owned(),
            id: entry.reference().unwrap_or_default().to_owned(),
            title: entry.title.clone(),
            artists: entry_artist_line(entry),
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
                .and_then(|artist| artist.id.clone().or_else(|| artist.deezer_id.clone()))
                .or_else(|| artist_refs.first().map(|credit| credit.id.clone())),
            cover: entry.cover.clone(),
            duration_s: f64::from(entry.duration),
            is_episode: entry.is_podcast(),
            quality: quality.to_owned(),
            source: entry.source_name().to_owned(),
            liked,
            channel_id: entry.channel_id.clone().filter(|id| !id.is_empty()),
            artist_refs,
        }
    }
}

/// The whole player, pushed on every CHANGE and never on a timer.
#[derive(Debug, Clone, PartialEq)]
pub struct Snapshot {
    pub state: PlayState,
    pub current: Option<NowPlaying>,
    pub index: Option<u32>,
    pub len: u32,
    pub shuffle: bool,
    pub repeat: Repeat,
    pub volume: f32,
    pub muted: bool,
    pub streaming: bool,
    pub sleep: Option<SleepState>,
    pub error: Option<String>,
    pub fault: Option<String>,
    pub version: u64,
    /// The queue's context kind (`flow`, `radio`, `album`…): the full-screen
    /// player's header says « Flow » for a Flow, like the web's `.ctx-k`.
    pub context_kind: Option<String>,
    /// The queue's context id (an album's, a playlist's, a shelf's key), `None`
    /// without one: a list header's « Lire » reads « Pause » while its own list
    /// plays, like the web's `PlayAllButton.svelte` reads `$player.context`.
    pub context_id: Option<String>,
}

/// The HOT read: atomics only.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct Position {
    pub position_s: f64,
    pub duration_s: f64,
    pub buffered_s: f64,
    pub playing: bool,
}

/// A transport or queue command. Writes are optimistic: the state changes at
/// once, the snapshot is emitted, and the worker does the rest.
#[derive(Debug, Clone, PartialEq)]
pub enum Command {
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
        key: String,
    },
    PlayQueue {
        tracks: Vec<TrackRef>,
        start: u32,
        context: Option<Context>,
    },
    /// A list gone on with (`stores.js#playQueue`'s `at`): from second `at_s`
    /// of row `start`, in the list's own order whatever the shuffle was. One
    /// command, so it means the same here and on the player being driven.
    PlayAt {
        tracks: Vec<TrackRef>,
        start: u32,
        at_s: f64,
        context: Option<Context>,
    },
    PlayEntity {
        kind: String,
        id: String,
        shuffle: bool,
    },
    /// « Lecture aléatoire » of a list the screen already holds
    /// (`stores.js#shufflePlay`): the WHOLE list shuffled, from its first row,
    /// the original order kept for when shuffle is turned off.
    ShufflePlay {
        tracks: Vec<TrackRef>,
        context: Option<Context>,
    },
    AddToQueue {
        tracks: Vec<TrackRef>,
    },
    PlayNext {
        tracks: Vec<TrackRef>,
    },
    /// What comes after the playing row, swapped for these rows
    /// (`stores.js#replaceUpcoming`): the Flow's « plus / moins comme ça ».
    /// Unlike « Vider la file » it keeps the endless continuation on.
    ReplaceUpcoming {
        tracks: Vec<TrackRef>,
    },
    Remove {
        index: u32,
        key: String,
    },
    Move {
        from: u32,
        to: u32,
    },
    ClearUpcoming,
    /// « Annuler » on « File vidée »: the rows the last clearing dropped.
    UndoClear,
    SetShuffle {
        on: bool,
    },
    CycleRepeat,
    SetVolume {
        v: f32,
    },
    ToggleMute,
    StartRadio {
        kind: String,
        id: String,
    },
    /// « Lancer la radio » on a title the screen holds
    /// (`actions.js#startTrackRadio`): `GET /api/radio/track/<id>` FIRST,
    /// nothing plays until it answers, then the seed and what sounds like it.
    /// The row travels with the command because the station's answer never
    /// holds its own seed, and a queue that does not hold it cannot play it.
    StartTrackRadio {
        seed: TrackRef,
    },
    StartFlow {
        style: Option<String>,
    },
}

impl Command {
    /// Whether the command can change the queue's COMPOSITION (what a screen
    /// rebuilds its windowed handle for). `Play`/`Pause`/`Seek`/volume do not.
    fn touches_queue(&self) -> bool {
        !matches!(
            self,
            Command::Play
                | Command::Pause
                | Command::Toggle
                | Command::Seek { .. }
                | Command::SetVolume { .. }
                | Command::ToggleMute
        )
    }
}

/// Who hears about the player. Implemented by `nz-ffi`'s listener adapter: it
/// runs on the worker thread, never on Kotlin's main thread, and the player
/// holds no lock while calling it.
pub trait Sink: Send + Sync {
    fn on_snapshot(&self, snapshot: Snapshot);
    fn on_queue_changed(&self, version: u64);
    fn on_fault(&self, cause: String);
}

/// Where rows the server answered begin ([`Player::play_rows`]).
enum Begin {
    /// The first row, in the mode the player is in.
    First,
    /// Any row: the player shuffles them.
    Shuffled,
    /// The first row, in the list's own order (« Depuis le début »).
    Top,
    /// The row and the second a playlist was left at, opened there.
    Left(crate::playlist::Left),
}

/// What this player hands over while another device is driven.
#[derive(Debug, Clone, PartialEq)]
pub enum Errand {
    Send(nz_player::Command),
    /// « Vider la file »: what it drops is kept for [`Errand::UndoClear`].
    Clear,
    /// « Annuler » on « File vidée »: no word of the wire says it, the rows go
    /// back as titles added.
    UndoClear,
}

/// What takes this player's commands while another device is driven.
pub type Driver = Arc<dyn Fn(Errand) + Send + Sync>;

/// A list to play on another player, cut to what the wire takes around the
/// title tapped (`commands.js#packTracks`).
pub(crate) fn play_queue_for(
    rows: Vec<Entry>,
    start: usize,
    at_s: Option<f64>,
    context: Option<Context>,
) -> nz_player::Command {
    let mut at = rows
        .iter()
        .take(start)
        .filter(|row| row.is_playable())
        .count();
    let mut rows: Vec<Entry> = rows.into_iter().filter(Entry::is_playable).collect();
    let cap = nz_player::MAX_QUEUE;
    if rows.len() > cap {
        let from = at.saturating_sub(cap / 2).min(rows.len() - cap);
        rows = rows.split_off(from);
        rows.truncate(cap);
        at -= from;
    }
    nz_player::Command::play_queue_at(rows, at, at_s, context)
}

/// `cmd` for another player. `Err`: a start whose titles are asked of the
/// server first, here, and sent once they are known ([`Player::play_rows`]).
fn outward(cmd: Command) -> Result<Vec<Errand>, Box<Command>> {
    use nz_player::Command as Wire;
    let entries = |tracks: Vec<TrackRef>| tracks.iter().filter_map(TrackRef::entry).collect();
    let list = |tracks: Vec<TrackRef>, start: u32, at_s, context| {
        let before = tracks.iter().take(start as usize);
        let start = before.filter(|track| track.reference().is_some()).count();
        play_queue_for(entries(tracks), start, at_s, context)
    };
    Ok(vec![Errand::Send(match cmd {
        Command::Play => Wire::play(),
        Command::Pause => Wire::pause(),
        Command::Toggle => Wire::toggle(),
        Command::Next => Wire::next(),
        Command::Prev => Wire::prev(),
        Command::Seek { s } => Wire::seek(s.max(0.0)),
        Command::Jump { index, key } => Wire::jump_named(index as usize, key),
        Command::PlayQueue {
            tracks,
            start,
            context,
        } => list(tracks, start, None, context),
        Command::PlayAt {
            tracks,
            start,
            at_s,
            context,
        } => list(tracks, start, Some(at_s), context),
        Command::ShufflePlay { tracks, context } => Wire::shuffle_play(entries(tracks), context),
        Command::AddToQueue { tracks } => Wire::add_to_queue(entries(tracks)),
        Command::PlayNext { tracks } => Wire::play_next(entries(tracks)),
        Command::ReplaceUpcoming { tracks } => {
            return Ok(vec![
                Errand::Send(Wire::clear_upcoming()),
                Errand::Send(Wire::add_to_queue(entries(tracks))),
            ]);
        }
        Command::Remove { index, key } => Wire::remove_named(index as usize, key),
        Command::Move { from, to } => Wire::Move {
            args: nz_player::MoveArgs {
                i: i64::from(from),
                id: None,
                to: i64::from(to),
            },
        },
        Command::ClearUpcoming => return Ok(vec![Errand::Clear]),
        Command::UndoClear => return Ok(vec![Errand::UndoClear]),
        Command::SetShuffle { .. } => Wire::toggle_shuffle(),
        Command::CycleRepeat => Wire::cycle_repeat(),
        Command::SetVolume { v } => Wire::set_volume(f64::from(v)),
        Command::ToggleMute => Wire::toggle_mute(),
        asked @ (Command::PlayEntity { .. }
        | Command::StartRadio { .. }
        | Command::StartTrackRadio { .. }
        | Command::StartFlow { .. }) => return Err(Box::new(asked)),
    })])
}

/// Why the player could not start.
#[derive(Debug)]
pub enum PlayerError {
    /// The runtime or a thread could not be created.
    Start(String),
}

impl std::fmt::Display for PlayerError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            PlayerError::Start(cause) => f.write_str(cause),
        }
    }
}

impl std::error::Error for PlayerError {}

/// The player, once per process.
pub struct Player {
    core: Arc<Core>,
    /// Where every command goes while this device drives another one of the
    /// account (`remote/own.rs`): nothing of it is played here.
    driver: std::sync::RwLock<Option<Driver>>,
    /// The ONE lock [`Player::command`] takes.
    machine: Mutex<Machine>,
    locks: AtomicU64,
    /// How many locks the LAST `command()` took: the acceptance's "1 lock",
    /// measured on the call itself so a busy worker cannot blur the count.
    last_command_locks: AtomicU64,
    jobs: Sender<Job>,
    worker: Mutex<Option<JoinHandle<()>>>,
    events: Mutex<Option<JoinHandle<()>>>,
    /// Dropped LAST: every thread that borrows it is joined first.
    runtime: Mutex<Option<Arc<tokio::runtime::Runtime>>>,
    engine: Engine,
    /// The platform's pull sink, taken once by Android's `DroidOutput` or by a
    /// host test.
    sink: Mutex<Option<ExternalSink>>,
    opener: Arc<ServerOpener>,
    listeners: Mutex<Vec<Arc<dyn Sink>>>,
    /// One delivery at a time, the snapshot taken INSIDE it: the worker (after a
    /// skip) and the platform's callbacks (focus, route, sleep) all push, and a
    /// snapshot taken earlier but delivered later would be the screen's last
    /// word until the next change.
    delivery: Mutex<()>,
    /// A change nobody has been told of yet (`emit_change`).
    undelivered: AtomicBool,
    /// A [`Job::Deliver`] is on its way to the worker: one is enough.
    delivering: AtomicBool,
    stopped: AtomicBool,
    /// The measured rate of the last streams, in bits of an `f64` (0 = none):
    /// what the Auto ladder reads without a lock.
    rate: Arc<AtomicU64>,
    /// Network bodies being read (`source.rs`): the snapshot says « > 0 ».
    streaming: Arc<AtomicUsize>,
    tap_ns: AtomicU64,
    first_audible_ns: AtomicU64,
    /// The highest voice generation a replaced queue/row dropped. A `Started`
    /// or `Ended` at or below is a voice the stop killed after its event was
    /// already queued, and it must not advance the new queue.
    stop_generation: AtomicU64,
    /// Latest wins: bumped by every command whose effects OPEN a row (a skip,
    /// a jump, a new queue, a seek). The worker drops the `Load` and the
    /// `PreloadNext` of a command a newer one superseded, and a priming round
    /// trip in flight is abandoned the moment this moves (`prime`). A burst of
    /// « Suivant » therefore opens the row asked LAST, not every row in between
    /// (`a_burst_of_next_plays_only_the_last_row_asked`).
    load_gen: watch::Sender<u64>,
    /// Latest wins, for WHAT plays: bumped by every command that chooses it (a
    /// tapped list or row, a skip, a radio, the Flow; not a seek). A start or a
    /// refill still on the network when it moves is given up, and an answer
    /// that lands anyway is dropped. Moved and compared under the machine's
    /// lock, so an answer and a tap have one order.
    choice: watch::Sender<u64>,
    /// How many commands' loads the worker dropped as superseded (a test's
    /// count; never reset).
    superseded: AtomicU64,
    duration: AtomicU64,
    buffered: AtomicU64,
    /// Where a load or a seek was ASKED to start, until its voice speaks
    /// (`NO_TARGET` otherwise). The engine's clock still runs the OLD voice
    /// while the new one opens: read raw, the bar jumped back to where the
    /// finger left it, then forward again a second later — on the screen, the
    /// notification and the car alike.
    target: AtomicU64,
    /// Tests of the preloaded voice's own mechanics (a skip onto it, its cap,
    /// the gapless seam) open it at the row's start, as before
    /// [`PRELOAD_LEAD_S`]; the shipped player never sets it.
    preload_eager: AtomicBool,
    playing: AtomicBool,
    rebuffers: AtomicU64,
    /// The last route the platform named (MB12's verdict reads it).
    route: Mutex<AudioRoute>,
    start: Instant,
    /// The next titles kept whole on the device (`warm.rs`, `playcache.js`).
    warmer: warm::Warmer,
    /// The next row's encoded bytes, in memory (`ram.rs`).
    ram: Arc<ram::NextInRam>,
    /// The row playing from its HEAD, until the rest takes over (`head.rs`).
    /// While it is set the engine's second voice is that rest, so the next
    /// row is neither preloaded nor warmed (the web: the hand-over owns the
    /// idle element, and `needLink` makes every preload step aside).
    head: Mutex<Option<HeadPlay>>,
    /// Rows started from their head, and heads handed over to their rest: a
    /// test's counts, never reset.
    heads_played: AtomicU64,
    heads_handed_over: AtomicU64,
    /// The listens, sent off the skip's path (`listen.rs`).
    listens: Arc<ListenOutbox>,
    /// Queue documents written to the database, and the periodic checks that
    /// could have written one: what the idle-write rule is held to.
    queue_writes: AtomicU64,
    persist_checks: AtomicU64,
    /// One queue write at a time, record AND write: the quit path saves while
    /// the worker may still be finishing its own save, and an older document
    /// written last would be what the next launch restores.
    persisting: Mutex<()>,
    /// The playlist shared by link the queue may hold (`public.rs`): its
    /// capability, in memory only, read by the opener in front of the LAN.
    public: public::PublicSlot,
    /// The engine holds the PUBLIC chain right now (the page's level, volume
    /// and mute, nothing of the person's effects): a change of row that
    /// crosses the boundary re-applies the settings, any other costs nothing.
    public_chain: AtomicBool,
}

/// The row whose HEAD is playing (`Player::load`, `head.rs`), and the rung its
/// rest opens at.
#[derive(Clone, Debug)]
struct HeadPlay {
    id: String,
    quality: nz_audio::Quality,
}

/// The locked state: the machine, its settings and what the snapshot carries.
struct Machine {
    state: PlayerState,
    audio: AudioSettings,
    faults: Faults,
    sleep: Option<Sleep>,
    /// The last word about playing was « pause » (a press, a headset, a call,
    /// the sleep timer; never a fault): an answer still awaited lands paused.
    /// Cleared by a resume and by every choice of what plays.
    held: bool,
    /// The timer that just stopped the music: the next play sets it again
    /// while it is still soon enough ([`Machine::rearm_sleep`]).
    rearm: Option<Rearm>,
    version: u64,
    error: Option<String>,
    fault: Option<String>,
    /// The queue's composition version (what a windowed handle is rebuilt for).
    queue_version: u64,
    /// Whether the screen is on: it decides the read-ahead, not the sound.
    screen_on: bool,
    /// Audio focus allows a duck (a notification, a navigation prompt).
    ducked: bool,
    /// The row a `load` was just issued for, so the engine's `Started` can tell
    /// a first start (or a `repeat=one` restart) from a gapless handover.
    pending_load: Option<String>,
    /// Where the pending load starts, so a second load of the SAME row at the
    /// SAME position collapses into it instead of stacking a second voice.
    pending_start: f64,
    /// Which list is playing: moves when another one takes its place, or what
    /// follows the playing row does — never on an edit. A top-up asked for one
    /// list is not for the next ([`Player::need_more`]).
    list: u64,
    /// The presses that open a row, applied here and still on their way to the
    /// worker. While there is one, whatever the engine reports (a start, an end,
    /// a failure) is about the sound from BEFORE that press: it must not move
    /// the queue the person just moved. Counted under this lock, so a press and
    /// an event can never interleave.
    presses_waiting: u32,
    /// A fault the policy is retrying: the transport says "reprise", not
    /// "paused", and a STALL (the retry budget spent) goes back to Paused with
    /// its cause kept.
    retrying: bool,
    /// What the person chose on a shared page (`public.rs`): the level,
    /// volume and mute a shared row plays with, never the library's.
    choices: public::PublicChoices,
    /// The account the queue belongs to (`core/account.rs`). `None`, nobody's:
    /// nothing is saved.
    account: Option<String>,
}

/// [`Player::playhead`].
struct Playhead {
    entry: Entry,
    /// Seconds: the clock when it is this row's, else where it was asked to
    /// start (a load or a seek still opening), else 0.
    at: f64,
    /// The row's own voice was heard: `at` is a position the person reached or
    /// chose, not only the one it opens at.
    heard: bool,
}

impl Machine {
    fn new(state: PlayerState, audio: AudioSettings) -> Machine {
        Machine {
            state,
            audio,
            faults: Faults::new(),
            sleep: None,
            held: false,
            rearm: None,
            version: 1,
            error: None,
            fault: None,
            queue_version: 1,
            screen_on: true,
            ducked: false,
            pending_load: None,
            pending_start: 0.0,
            list: 1,
            presses_waiting: 0,
            retrying: false,
            choices: public::PublicChoices::default(),
            account: None,
        }
    }

    /// The row being heard is a shared link's.
    fn public_now(&self) -> bool {
        self.state.current().is_some_and(public::is_public)
    }

    /// The mute the engine holds: a shared row's is in its volume.
    fn muted(&self) -> bool {
        !self.public_now() && self.state.muted()
    }

    /// The gain the person's volume is multiplied by: the duck ramp and the
    /// sleep fade, exactly as `Player.svelte` multiplies `sleepFade` into the
    /// element's volume.
    fn volume(&self, now_ms: u64) -> f32 {
        // A shared row plays at the page's own volume (`publicchain.js#apply`).
        let base = if self.public_now() {
            self.choices.volume_gain()
        } else {
            self.state.volume() as f32
        };
        let ducked = if self.ducked { DUCK_GAIN } else { 1.0 };
        let sleep = self.sleep.map(|sleep| sleep.fade(now_ms)).unwrap_or(1.0);
        (base * ducked * sleep).clamp(0.0, 1.0)
    }

    /// The engine reported on `id` while a newer press waits: nothing moves,
    /// and a load of `id` is no longer pending (its voice came, or failed), so
    /// the press's own load does not collapse into it.
    fn outdated(&mut self, id: &str) -> bool {
        if self.presses_waiting == 0 {
            return false;
        }
        if self.pending_load.as_deref() == Some(id) {
            self.pending_load = None;
        }
        true
    }

    fn play_state(&self) -> PlayState {
        if self.state.current().is_none() {
            return PlayState::Stopped;
        }
        if !self.state.playing() {
            // The person's pause wins over a retry in flight: read BUFFERING,
            // a paused row was "play when ready" to Media3, so a focus loss or
            // the headset key paused it and nothing changed on the controller
            // (v1.6.26 `NzMediaServiceTest`, both focus and headset failed).
            PlayState::Paused
        } else if self.retrying {
            // A retry in flight says "reprise" — not a pause over silence, and
            // not PLAYING over a bar that does not move.
            PlayState::Buffering
        } else {
            PlayState::Playing
        }
    }

    fn bump(&mut self) {
        self.version += 1;
    }

    /// The music plays again after a sleep timer stopped it: the same timer,
    /// as a full new run, if the stop was recent enough. The first play spends
    /// the offer either way (`sleep.js#offerRearm`).
    fn rearm_sleep(&mut self, now: u64) -> bool {
        if !self.state.playing() {
            return false;
        }
        let Some(sleep) = self.rearm.take().and_then(|rearm| rearm.take(now)) else {
            return false;
        };
        self.sleep = Some(sleep);
        self.bump();
        true
    }

    /// Applies one command to the state machine, under the lock the caller
    /// already holds.
    fn apply_command(&mut self, cmd: Command, now: u64) -> Action {
        let touch = cmd.touches_queue();
        let action = match cmd {
            Command::Play => {
                self.held = false;
                self.effects(nz_player::Command::play(), now)
            }
            // A pause is where an episode's position is written (a pause is
            // often the last thing before the app is frozen), and the write is
            // I/O: the worker does it, the lock is released first.
            Command::Pause => {
                self.held = true;
                match self.effects(nz_player::Command::pause(), now) {
                    Action::Effects(effects) => Action::Pause(effects),
                    other => other,
                }
            }
            Command::Toggle => {
                self.held = self.state.playing();
                self.effects(nz_player::Command::toggle(), now)
            }
            Command::Next => self.effects(nz_player::Command::next(), now),
            Command::Prev => self.effects(nz_player::Command::prev(), now),
            Command::Seek { s } => self.effects(nz_player::Command::seek(s), now),
            Command::Jump { index, key } => {
                let index = self.resolve_index(index, &key);
                self.effects(nz_player::Command::jump(index), now)
            }
            Command::Remove { index, key } => {
                let index = self.resolve_index(index, &key);
                self.effects(nz_player::Command::remove_at(index), now)
            }
            Command::Move { from, to } => {
                self.effects(nz_player::Command::move_to(from as usize, to as usize), now)
            }
            Command::ClearUpcoming => self.effects(nz_player::Command::clear_upcoming(), now),
            Command::UndoClear => {
                let effects = self.state.undo_clear(now);
                if !effects.is_empty() {
                    self.bump();
                }
                Action::Effects(effects)
            }
            Command::SetShuffle { on } => {
                if self.state.shuffle() == on {
                    Action::Effects(Vec::new())
                } else {
                    self.effects(nz_player::Command::toggle_shuffle(), now)
                }
            }
            Command::CycleRepeat => self.effects(nz_player::Command::cycle_repeat(), now),
            // While a shared row plays, the volume the bar, the notification
            // and the car move is the page's (one volume, not two that fight).
            Command::SetVolume { v } if self.public_now() => {
                self.choices = self.choices.with_volume(v);
                self.bump();
                Action::Choices(self.choices)
            }
            Command::ToggleMute if self.public_now() => {
                self.choices = self.choices.toggled_mute();
                self.bump();
                Action::Choices(self.choices)
            }
            Command::SetVolume { v } => {
                self.effects(nz_player::Command::set_volume(f64::from(v)), now)
            }
            Command::ToggleMute => self.effects(nz_player::Command::toggle_mute(), now),
            Command::ShufflePlay { tracks, context } => {
                let entries = entries_of(tracks);
                if entries.is_empty() {
                    return Action::Effects(Vec::new());
                }
                self.list += 1;
                self.effects(nz_player::Command::shuffle_play(entries, context), now)
            }
            Command::PlayQueue {
                tracks,
                start,
                context,
            } => self.play_list(tracks, start, None, context, now),
            Command::PlayAt {
                tracks,
                start,
                at_s,
                context,
            } => self.play_list(tracks, start, Some(at_s), context, now),
            Command::AddToQueue { tracks } => {
                let entries = entries_of(tracks);
                self.effects(nz_player::Command::add_to_queue(entries), now)
            }
            Command::PlayNext { tracks } => {
                let entries = entries_of(tracks);
                self.effects(nz_player::Command::play_next(entries), now)
            }
            Command::ReplaceUpcoming { tracks } => {
                self.list += 1;
                let effects = self.state.replace_upcoming(entries_of(tracks), now);
                if !effects.is_empty() {
                    self.bump();
                }
                Action::Effects(effects)
            }
            Command::PlayEntity { kind, id, shuffle } => {
                return Action::PlayEntity { kind, id, shuffle };
            }
            Command::StartRadio { kind, id } => return Action::Radio { kind, id },
            Command::StartTrackRadio { seed } => match seed.entry() {
                Some(seed) => {
                    return Action::TrackRadio {
                        seed: Box::new(seed),
                    };
                }
                None => return Action::Effects(Vec::new()),
            },
            Command::StartFlow { style } => return Action::Flow { style },
        };
        if touch {
            self.queue_version += 1;
        }
        action
    }

    /// The index a row-named edit really means: the given one when it still
    /// holds that row, else the row carrying the key, else the given index
    /// (`commands.js#resolveIndex`: a wrong jump is worse than none, but an
    /// edit that does nothing at all is worse still).
    fn resolve_index(&self, index: u32, key: &str) -> usize {
        if key.is_empty() {
            return index as usize;
        }
        let at = index as usize;
        if let Some(entry) = self.state.queue().get(at)
            && entry.key() == key
        {
            return at;
        }
        self.state
            .queue()
            .iter()
            .position(|entry| entry.key() == key || entry.reference() == Some(key))
            .unwrap_or(at)
    }

    fn play_list(
        &mut self,
        tracks: Vec<TrackRef>,
        start: u32,
        at_s: Option<f64>,
        context: Option<Context>,
        now: u64,
    ) -> Action {
        // The tapped row is found in the list AS SENT: a row with no usable id
        // above it is dropped here, and passing `start` on unchanged started
        // the row after the one tapped.
        let mut at = None;
        let mut entries = Vec::with_capacity(tracks.len());
        for (index, track) in tracks.into_iter().enumerate() {
            if let Some(entry) = track.entry() {
                if index as u32 == start {
                    at = Some(entries.len());
                }
                entries.push(entry);
            }
        }
        if entries.is_empty() {
            return Action::Effects(Vec::new());
        }
        self.list += 1;
        // The second belongs to the row named, not to the one in its place.
        let at_s = at_s.map(|s| if at.is_some() { s } else { 0.0 });
        self.effects(
            nz_player::Command::play_queue_at(entries, at.unwrap_or(0), at_s, context),
            now,
        )
    }

    fn effects(&mut self, cmd: nz_player::Command, now: u64) -> Action {
        let effects = self.state.apply(cmd, now);
        if !effects.is_empty() {
            self.bump();
        }
        Action::Effects(effects)
    }
}

/// What the machine asked for, once a command has been applied.
enum Action {
    Effects(Vec<Effect>),
    /// A pause: the effects, and the episode's position asked for RIGHT NOW.
    Pause(Vec<Effect>),
    PlayEntity {
        kind: String,
        id: String,
        shuffle: bool,
    },
    Radio {
        kind: String,
        id: String,
    },
    TrackRadio {
        /// Boxed: a whole row would make every job as big as itself.
        seed: Box<Entry>,
    },
    Flow {
        style: Option<String>,
    },
    /// A shared page's choices moved: written to `kv` off the caller.
    Choices(public::PublicChoices),
}

/// What to do with an answer, back on the worker ([`Player::ask`]).
type Answered = Box<dyn FnOnce(&Player, &mut Work) + Send>;

/// One piece of work for the player's own thread.
enum Job {
    /// A command's action, the instant it was taken, and its load generation
    /// (`Player::load_gen`; 0 when the command opens no row). For an action
    /// that asks the network what to play, its `Player::choice` instead.
    Act(Action, u64, u64),
    /// The network answered an action that asks it what to play, with the
    /// `Player::choice` it was asked under.
    Answered(u64, Answered),
    Engine(EngineEvent),
    Audio,
    /// The changes a thread left undelivered ([`Player::deliver`]).
    Deliver,
    /// The person chose another quality: the title playing follows.
    Quality,
    /// It could not follow ([`nz_audio::Switched::Failed`]).
    QualityKept,
    Screen(bool),
    /// `warm.rs` published this row into the play cache.
    Warmed(String),
    /// Memory pressure (`onTrimMemory`): the RAM slot was let go, and a
    /// preloaded voice still decoding from it is rebuilt from disk.
    Trim,
    /// The sleep timer changed: « fin du titre » drops the next row's voice
    /// (the mixer would hand over to it), anything else puts it back.
    Sleep,
    /// `GET /api/track/<id>/probe` answered for this row (`probe_once`).
    Probed(String, nz_model::TrackProbe),
    /// `GET /api/audio/edges/<id>?db=` answered (or failed: `None` and not
    /// `answered`) for this row and threshold — the extra rung's ask.
    Edges {
        key: (String, i32),
        edges: Option<nz_audio::Edges>,
    },
    /// `POST /api/gains` answered for these rows (`None` = it failed: nothing
    /// was measured, the next load asks again).
    Gains {
        ids: Vec<String>,
        gains: Option<Vec<(String, Option<f32>)>>,
    },
    /// « Marquer comme écouté / non écouté » from an episode's menu: the
    /// mirror and the server, by the one writer of both ([`Reports`]).
    MarkEpisode {
        id: String,
        finished: bool,
        duration_s: f64,
    },
    /// The account's queue left the memory: what it heard last, and the episode
    /// it was in.
    Left(Vec<Effect>, u64, Option<Box<(Entry, f64)>>),
    /// The account what is heard belongs to, from here on.
    Account(Option<String>),
    Shutdown,
}

/// The row these effects open, if any: its length and where it starts.
fn opening(effects: &[Effect]) -> Option<(u32, f64)> {
    effects.iter().find_map(|effect| match effect {
        Effect::Load { entry, start_s, .. } => Some((entry.duration, *start_s)),
        _ => None,
    })
}

/// Everything the worker owns: created on its own thread and gone with it.
struct Work {
    jobs: Receiver<Job>,
    reports: Reports,
    /// Whose the jobs being read are: the core may already name the next person.
    account: Option<String>,
    /// The tracks whose gains and bounds are known, so a repeat play asks
    /// nothing.
    meta: HashMap<String, TrackMeta>,
    /// The loudness and the silence bounds the server answered, kept on the
    /// device.
    levels: levels::Levels,
    edges_pending: std::collections::HashSet<(String, i32)>,
    /// The bounds answered by a MISS (`ready: false`, a failure) while the
    /// row's file was already on the device: nothing will have changed when its
    /// voice is built, so they are not asked again before a row starts. A miss
    /// from before the file came is not here: the server measures only what it
    /// has archived, and the warm that brings the file is what archives it.
    edges_missed: std::collections::HashSet<(String, i32)>,
    /// The row the extra rung last ran for (the queue's version, its index), and
    /// the bounds it asked then: a seek starts a voice, not another play of the
    /// title.
    edges_asked: ((u64, i64), std::collections::HashSet<(String, i32)>),
    /// The rows whose loudness a `POST /api/gains` in flight will answer: the
    /// tap's window is asked BESIDE its stream (`Player.svelte#maybePrimeGains`),
    /// never in front of it, and a preload never asks it twice.
    gains_pending: std::collections::HashSet<String>,
    /// The NEXT row whose voice waits for its time: a title not on the device
    /// is opened [`PRELOAD_LEAD_S`] (plus the crossfade) before the end of the
    /// row being heard, or as soon as the warm put it on the device — never at
    /// the start of the row, where the web asks nothing for it but its head
    /// and whole file 3 s later (`Player.svelte`'s prefetch block).
    preload_due: Option<String>,
    /// The row the person's last command started, and when (the burst guard,
    /// [`BURST_SETTLE_S`]).
    last_manual_open: Option<(String, Instant)>,
    /// The Flow's reserve (`flow.js`'s `reserve`), for the session it belongs
    /// to: the title of a start past [`flow::FLOW_QUEUED`], or the second of a
    /// refill. Never queued until a refill fails or answers nothing.
    /// With [`Core::flow_presses`] when it was asked: a press of the controls
    /// since makes it a title chosen before that press.
    flow_reserve: Option<(String, Entry, u64)>,
    /// The last row of the queue one more pick was tried for, near its end.
    late: Option<(u64, i64)>,
    /// The episode whose voice started last: where it is left is written when
    /// the row changes ([`Player::episode_left`]).
    episode: Option<Entry>,
    /// The top-up on its way: the choice and the list ([`Machine::list`]) it
    /// was asked for. One at a time for those.
    refill: Option<(u64, u64)>,
    /// When the current row may be retried, in milliseconds.
    /// The row and position of the last CUT voice (`nz-audio`'s early-drain
    /// rule): a retry cut again at the same spot means the audio really ends
    /// there (a catalogue duration that is wrong), and the queue goes on.
    cut_at: Option<(String, f64)>,
    /// The rows whose voice really STARTED (their first sample left the mixer),
    /// newest last, a few at most: a 0 s listen is reported only for one of
    /// them — a person's skip — never for a row that failed or that a burst of
    /// « Suivant » flew over before it loaded.
    sounded: std::collections::VecDeque<String>,
    retry_at: Option<u64>,
    /// The row a fault is retrying.
    retrying: Option<String>,
    /// The row that lost the link while it played, or that the queue reached
    /// without one: it goes on by itself when the link is back, until then
    /// ([`Player::wait_for_link`]).
    waiting: Option<(String, u64)>,
    /// The row restored (or reopened) PAUSED, not on the device: nothing is
    /// asked for it before the person plays it ([`Player::unpark`]).
    parked: Option<String>,
    /// The person chose another quality while the title could not follow yet
    /// ([`Player::follow_quality`]).
    quality_due: bool,
    /// The top-up that brought nothing new, and the queue's length then: not
    /// asked again before the queue changes, or ends (`topup.js`'s
    /// `exhausted`).
    dry: Option<(u64, usize)>,
    progress_at: u64,
    /// Whether the app was in the foreground at the last tick: leaving it is
    /// the web's `pagehide`, which forces the episode's position out.
    foreground: bool,
    persist_at: u64,
    /// What the last queue document was written for: the machine's version,
    /// the index and the position in whole seconds. The periodic save writes
    /// only when one of them moved (a paused queue is written once).
    persisted: Option<(u64, i64, u64)>,
    /// What the session heard, for the Flow's own session report.
    heard: Vec<(String, u32)>,
    /// The radio refill's session: its seed and what it heard or skipped.
    radio: RadioSession,
    last_queue_version: u64,
    /// Rows whose unreadable play-cache copy was already forgotten once.
    forgot: std::collections::HashSet<String>,
    /// The effects being performed come from the PERSON (a command), not from
    /// the engine (an end, a retry): only then may the platform's device
    /// buffer be flushed — at a natural end it holds the last second of the
    /// title, which must be heard.
    manual: bool,
    /// The load generation the row being opened (or primed) was asked under:
    /// a newer one abandons its priming round trip.
    gen_at: u64,
    /// The last row the server was asked to probe (`Player.svelte`'s
    /// `probedId`): one probe per row, never one per retry.
    probed: Option<String>,
    /// The last NEXT row the server was asked to archive, or is about to be
    /// (`Player.svelte`'s `prefetchedId`), and when the ask is due.
    archive_for: Option<String>,
    archive_at: Option<(u64, String)>,
}

impl AccountSink for Player {
    fn account_left(&self, how: Left) {
        let now = self.now_ms();
        let (effects, episode) = {
            // A save being written ends first; the next one finds nobody.
            let _saving = self
                .persisting
                .lock()
                .unwrap_or_else(|err| err.into_inner());
            let playhead = self.playhead();
            let mut machine = self.lock();
            let public = machine
                .state
                .context()
                .is_some_and(|context| context.kind == public::KIND);
            let mine = machine.account.take().is_some();
            // A shared page is nobody's: it plays on for who was not signed in,
            // and under a sign-in.
            if machine.state.is_empty() || (public && (!mine || how == Left::Replaced)) {
                return;
            }
            if let Some(Playhead { at, .. }) = &playhead {
                machine.state.set_position(*at);
            }
            if mine && !public && how == Left::Expired {
                Store::new(self.core.cache()).write_queue(Store::record(&machine.state));
            }
            let effects = machine.state.flush_listen(now);
            // The device's own choices (the volume, the shuffle) stay.
            let empty = nz_player::Snapshot {
                queue: Vec::new(),
                index: -1,
                position: 0.0,
                context: None,
                orig: None,
                ..machine.state.snapshot()
            };
            machine.state = PlayerState::restore(empty).0;
            machine.faults = Faults::new();
            machine.sleep = None;
            machine.rearm = None;
            machine.held = false;
            machine.error = None;
            machine.fault = None;
            machine.retrying = false;
            machine.pending_load = None;
            machine.pending_start = 0.0;
            machine.list += 1;
            machine.queue_version += 1;
            machine.bump();
            // Neither a row being opened nor an answer awaited lands any more.
            bump(&self.load_gen);
            bump(&self.choice);
            // The engine's clock stays at the last voice's.
            self.target.store(0f64.to_bits(), Ordering::SeqCst);
            self.duration.store(0f64.to_bits(), Ordering::SeqCst);
            self.buffered.store(0, Ordering::SeqCst);
            let episode = playhead
                .filter(|playhead| playhead.heard && playhead.entry.is_podcast())
                .map(|playhead| Box::new((playhead.entry, playhead.at)));
            (effects, episode)
        };
        self.engine.cancel_load();
        // The pause first: a voice cut behind it would keep its last 60 ms for
        // the next person's first press.
        self.apply_transport(false);
        self.drop_voices(false);
        let _ = self.jobs.send(Job::Left(effects, now, episode));
        let _ = self.jobs.send(Job::Account(None));
        self.apply_volume();
        self.emit_change();
    }

    fn account_is(&self, account: &str) {
        let now = self.now_ms();
        let (effects, generation) = {
            let _saving = self
                .persisting
                .lock()
                .unwrap_or_else(|err| err.into_inner());
            let mut machine = self.lock();
            if machine.account.as_deref() == Some(account) {
                return;
            }
            machine.account = Some(account.to_owned());
            let _ = self.jobs.send(Job::Account(Some(account.to_owned())));
            // Something plays already (a shared page): it is not replaced.
            let saved = machine
                .state
                .is_empty()
                .then(|| self.core.saved_queue())
                .flatten()
                .and_then(|saved| Store::new(self.core.cache()).read_queue(saved));
            let Some(saved) = saved else {
                return;
            };
            let (state, effects) = PlayerState::restore(saved);
            machine.state = state;
            machine.queue_version += 1;
            machine.bump();
            let mut generation = 0;
            if let Some((duration, start_s)) = opening(&effects) {
                generation = bump(&self.load_gen);
                machine.presses_waiting += 1;
                self.target
                    .store(start_s.max(0.0).to_bits(), Ordering::SeqCst);
                self.duration
                    .store(f64::from(duration).to_bits(), Ordering::SeqCst);
            }
            (effects, generation)
        };
        let _ = self
            .jobs
            .send(Job::Act(Action::Effects(effects), now, generation));
        self.emit_change();
    }
}

impl Player {
    /// Builds the whole graph: the runtime, the engine and its sink, the opener,
    /// the worker and the engine's event forwarder. Cheap on the person's
    /// screen: it opens no stream and touches no network.
    pub fn open(core: Arc<Core>) -> Result<Arc<Player>, PlayerError> {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .thread_name("nz-player-net")
                .enable_all()
                .build()
                .map_err(|error| PlayerError::Start(error.to_string()))?,
        );
        let ladder = Arc::new(Mutex::new(Ladder::new()));
        let failures = Arc::new(Failures::new());
        let streaming = Arc::new(AtomicUsize::new(0));
        let rate = Arc::new(AtomicU64::new(0));
        let (gone_tx, gone_rx) = watch::channel(false);
        let ram = ram::NextInRam::new();
        let opener = Arc::new(ServerOpener::new(
            Arc::clone(&core),
            runtime.handle().clone(),
            Arc::clone(&ladder),
            Arc::clone(&rate),
            Arc::clone(&failures),
            Arc::clone(&streaming),
            gone_tx,
            Arc::clone(&ram),
        ));
        let listens = ListenOutbox::start(Arc::clone(&core), runtime.handle(), opener.gone());
        // LN13: the engine takes its opener ONCE, and the phone builds its player
        // from the first screen — before the LAN node can exist (a node enrols
        // against the session's client). `PlayerSource` is that stable opener: the
        // server's own until a node exists, a peer asked first from then on
        // (docs/agents/lan-nodes.md, *Mobile FFI*).
        let source =
            crate::lan::PlayerSource::new(Arc::clone(&opener) as Arc<dyn nz_audio::StreamOpener>);
        // A shared link's titles go to their capability URL, in FRONT of the
        // LAN peer and the device's copies, which serve the library only.
        let public: public::PublicSlot = Arc::default();
        let source = public::PublicOpener::new(Arc::clone(&public), Arc::clone(&opener), source);
        let (swept, swept_bytes) = sweep_orphan_spools(&core.cache().audio_dir());
        if swept > 0 {
            tracing::info!(files = swept, bytes = swept_bytes, "orphan spools removed");
        }
        let config = EngineConfig {
            sample_rate: 48_000,
            volume: 1.0,
            spool_dir: core.cache().audio_dir(),
            read_ahead_bytes: READ_AHEAD_ON_BYTES,
            ..EngineConfig::default()
        };
        let (engine, sink) = Engine::new_external(config, source);
        let store = Store::new(core.cache());
        let mut audio =
            crate::audiofx::AudioFx::stored_chain(&core.cache().kv(), store.load_audio());
        // The crossfade block the card SHOWS is `kv`'s (the SPA's keys, which a
        // migration from the web app fills): the engine plays with the same.
        let (crossfade_s, skip_fade_s) =
            crate::audiofx::AudioFx::stored_fade(&core.cache().kv(), &audio);
        // The silence trim likewise (`fade.trim`, ON by the web's default): the
        // card showed it ON while the engine played without it.
        let (trim, trim_db) = crate::audiofx::AudioFx::stored_trim(&core.cache().kv(), &audio);
        if (crossfade_s, skip_fade_s, trim, trim_db)
            != (
                audio.crossfade_s,
                audio.skip_fade_s,
                audio.trim_silence,
                audio.trim_db,
            )
        {
            audio.crossfade_s = crossfade_s;
            audio.skip_fade_s = skip_fade_s;
            audio.trim_silence = trim;
            audio.trim_db = trim_db;
            audio = audio.clamped();
            store.save_audio(&audio);
        }
        let account = core.account();
        let saved = core.saved_queue();
        let (mut state, restore_effects) = match saved.and_then(|saved| store.read_queue(saved)) {
            Some(snapshot) => PlayerState::restore(snapshot),
            // No queue: the shuffle, the repeat and the volume are still this
            // person's (the SPA keeps them apart from the queue).
            None => PlayerState::restore(store.empty_session()),
        };
        state.set_shuffle_seed(
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|since| since.as_nanos() as u64)
                .unwrap_or(0x5DEE_CE66_D1CE_1234),
        );
        let queue_version = 1;
        let mut machine = Machine::new(state, audio);
        machine.account = account.clone();
        machine.choices = public::PublicChoices::load(&core.cache().kv());
        let (jobs, jobs_rx) = std::sync::mpsc::channel();
        let warm_jobs = Mutex::new(jobs.clone());

        let player = Arc::new(Player {
            driver: std::sync::RwLock::new(None),
            core: Arc::clone(&core),
            machine: Mutex::new(machine),
            locks: AtomicU64::new(0),
            last_command_locks: AtomicU64::new(0),
            jobs,
            worker: Mutex::new(None),
            events: Mutex::new(None),
            runtime: Mutex::new(Some(Arc::clone(&runtime))),
            engine,
            sink: Mutex::new(Some(sink)),
            opener,
            listeners: Mutex::new(Vec::new()),
            delivery: Mutex::new(()),
            undelivered: AtomicBool::new(false),
            delivering: AtomicBool::new(false),
            stopped: AtomicBool::new(false),
            rate,
            streaming,
            tap_ns: AtomicU64::new(0),
            first_audible_ns: AtomicU64::new(0),
            stop_generation: AtomicU64::new(0),
            load_gen: watch::channel(0).0,
            choice: watch::channel(0).0,
            superseded: AtomicU64::new(0),
            queue_writes: AtomicU64::new(0),
            persist_checks: AtomicU64::new(0),
            persisting: Mutex::new(()),
            duration: AtomicU64::new(0),
            buffered: AtomicU64::new(0),
            target: AtomicU64::new(NO_TARGET),
            preload_eager: AtomicBool::new(false),
            playing: AtomicBool::new(false),
            rebuffers: AtomicU64::new(0),
            route: Mutex::new(AudioRoute::default()),
            start: Instant::now(),
            head: Mutex::new(None),
            heads_played: AtomicU64::new(0),
            heads_handed_over: AtomicU64::new(0),
            warmer: {
                let jobs = warm_jobs;
                warm::Warmer::new(
                    Arc::clone(&core),
                    runtime.handle().clone(),
                    Arc::new(move |id| {
                        let _ = jobs
                            .lock()
                            .unwrap_or_else(|err| err.into_inner())
                            .send(Job::Warmed(id));
                    }),
                    Arc::clone(&ram),
                )
            },
            ram,
            listens: Arc::clone(&listens),
            public,
            public_chain: AtomicBool::new(false),
        });

        // The settings the engine starts with, applied once so a restored
        // session sounds like the one that was closed.
        player.apply_audio();

        let worker = {
            let player = Arc::clone(&player);
            let reports = Reports::new(
                Arc::clone(&core),
                runtime.handle().clone(),
                gone_rx,
                Arc::clone(&listens),
            );
            let work = Work {
                jobs: jobs_rx,
                reports,
                account,
                meta: HashMap::new(),
                levels: levels::Levels::load(&player.core.cache().kv()),
                edges_pending: std::collections::HashSet::new(),
                edges_missed: std::collections::HashSet::new(),
                edges_asked: ((0, -1), std::collections::HashSet::new()),
                gains_pending: std::collections::HashSet::new(),
                preload_due: None,
                last_manual_open: None,
                flow_reserve: None,
                late: None,
                episode: None,
                refill: None,
                retry_at: None,
                cut_at: None,
                sounded: std::collections::VecDeque::new(),
                retrying: None,
                waiting: None,
                parked: None,
                quality_due: false,
                dry: None,
                progress_at: 0,
                foreground: false,
                persist_at: 0,
                persisted: None,
                heard: Vec::new(),
                radio: RadioSession::default(),
                last_queue_version: queue_version,
                forgot: std::collections::HashSet::new(),
                manual: false,
                gen_at: 0,
                probed: None,
                archive_for: None,
                archive_at: None,
            };
            std::thread::Builder::new()
                .name("nz-player".to_owned())
                .spawn(move || player.run(work))
                .map_err(|error| PlayerError::Start(error.to_string()))?
        };
        *player.worker.lock().unwrap_or_else(|err| err.into_inner()) = Some(worker);

        let watch: std::sync::Weak<dyn AccountSink> = Arc::downgrade(&player) as _;
        core.watch_account(watch);
        // The core may have named the person while this was being built.
        if let Some(account) = core.account() {
            player.account_is(&account);
        }

        // The engine's events, on their own thread: the bus blocks, and the
        // worker must never block on a channel only a close would drain.
        let events = {
            let player = Arc::clone(&player);
            let bus = player.engine.events();
            let jobs = player.jobs.clone();
            std::thread::Builder::new()
                .name("nz-player-events".to_owned())
                .spawn(move || {
                    while !player.stopped.load(Ordering::SeqCst) {
                        match bus.recv_timeout(EVENT_TICK) {
                            Ok(event) => {
                                if jobs.send(Job::Engine(event)).is_err() {
                                    break;
                                }
                            }
                            Err(RecvTimeoutError::Timeout) => continue,
                            Err(RecvTimeoutError::Disconnected) => break,
                        }
                    }
                })
                .map_err(|error| PlayerError::Start(error.to_string()))?
        };
        *player.events.lock().unwrap_or_else(|err| err.into_inner()) = Some(events);

        // A restored queue comes back PAUSED at the position it had: the effects
        // `restore` produced are the same ones a command produces.
        if !restore_effects.is_empty() {
            let now = player.now_ms();
            let _ = player
                .jobs
                .send(Job::Act(Action::Effects(restore_effects), now, 0));
        }
        Ok(player)
    }

    /// Enqueues a command and returns. **One lock**, and nothing that can wait:
    /// the caller is a Compose click handler.
    ///
    /// The machine's transport reaches the ENGINE here too, and not only through
    /// a `Load`: a tap on pause must silence the mixer NOW even when the worker
    /// is inside a report, and a tap on play must wake a player the restore left
    /// paused. Both are one atomic store and a conditional notify in `nz-audio`.
    pub fn command(&self, cmd: Command, tap_ns: u64) {
        let _ = self.command_if(cmd, tap_ns, None);
    }

    /// A tap that chooses what plays, its titles still to be asked by the screen
    /// itself: from here it is the person's last word, like the starts the core
    /// asks. The answer is presented with it ([`Player::command_chosen`]).
    pub fn choose(&self) -> u64 {
        let mut machine = self.lock();
        machine.held = false;
        bump(&self.choice)
    }

    /// The person's last choice of music, nothing chosen: what a screen quotes
    /// for an answer that only FOLLOWS it (« Plus comme ça »).
    pub fn current_choice(&self) -> u64 {
        self.chosen()
    }

    /// Whether `choice` is still the last one; tapped `again` while its answer is
    /// awaited, a pause said since is lifted.
    pub fn choice_stands(&self, choice: u64, again: bool) -> bool {
        let mut machine = self.lock();
        let stands = choice == self.chosen();
        if stands && again {
            machine.held = false;
        }
        stands
    }

    /// `cmd`, only while `choice` is still the person's last one (one lock with
    /// every tap: one order). After a pause its queue is installed paused, for
    /// « Lecture ». Answers the choice that stands then; `None`: nothing was done.
    pub fn command_chosen(&self, cmd: Command, tap_ns: u64, choice: u64) -> Option<u64> {
        self.command_if(cmd, tap_ns, Some(choice))
    }

    fn command_if(&self, cmd: Command, tap_ns: u64, asked: Option<u64>) -> Option<u64> {
        if asked.is_some_and(|asked| asked != self.chosen()) {
            return None;
        }
        let cmd = match self.driver() {
            None => cmd,
            Some(driver) => match outward(cmd) {
                Ok(commands) => {
                    commands.into_iter().for_each(|errand| driver(errand));
                    return Some(self.chosen());
                }
                Err(asked) => *asked,
            },
        };
        let cmd = match self.offline_queue(cmd) {
            Ok(cmd) => cmd,
            Err(cause) => {
                self.publish_fault(cause);
                return None;
            }
        };
        // « Depuis le début » of the playlist being heard in its order: 0 requests.
        let cmd = match cmd {
            Command::PlayEntity { kind, id, .. }
                if kind == flow::PLAYLIST_TOP
                    && self.driver().is_none()
                    && self.hears_list(&id) =>
            {
                Command::Jump {
                    index: 0,
                    key: String::new(),
                }
            }
            cmd => cmd,
        };
        let now = self.now_ms();
        self.tap_ns.store(tap_ns, Ordering::SeqCst);
        TAKEN.with(|taken| taken.set(0));
        // A command that REPLACES the queue, or jumps to ANOTHER row, drops the
        // voices that belonged to the old one before the transport resumes them:
        // a restored voice of the same id, resumed for a few milliseconds, ends
        // and its `Ended` would be read against the new queue and eat its first
        // rows. A jump to the SAME row keeps its pending voice: a seek that is
        // still opening at the same position is the one the jump wants, and
        // dropping it left no voice at all (`a_jump_after_a_pause_and_a_seek_renders`).
        let was_queue = matches!(
            &cmd,
            Command::PlayQueue { .. } | Command::PlayAt { .. } | Command::ShufflePlay { .. }
        );
        let was_jump = matches!(&cmd, Command::Jump { .. });
        let was_step = matches!(&cmd, Command::Next | Command::Prev);
        let engine_before = self.engine.current_id();
        let preloaded = self.engine.preloaded_id();
        let preloading = self.engine.preloading_id();
        // A command of the person gives a failing link a fresh retry ladder
        // (`NativeAudio.kt#cancelRetry`); the skip streak survives (MOBILERS04-07).
        let chosen = was_queue
            || was_jump
            || was_step
            || matches!(&cmd, Command::Play | Command::Toggle | Command::Seek { .. });
        let sets_level = matches!(&cmd, Command::SetVolume { .. } | Command::ToggleMute);
        let (action, generation, playing, replacing, soften, rearmed, standing) = {
            let mut machine = self.lock();
            if asked.is_some_and(|asked| asked != self.chosen()) {
                return None;
            }
            // « Précédent » restarts a title past its 3 s: read on the clock, as
            // the web does, not on the last position saved (up to 5 s old).
            if matches!(&cmd, Command::Prev)
                && (self.target.load(Ordering::SeqCst) != NO_TARGET
                    || engine_before.as_deref()
                        == machine.state.current().and_then(|entry| entry.reference()))
            {
                machine.state.set_position(self.position().position_s);
            }
            let mut action = machine.apply_command(cmd, now);
            // A pause said while a screen's answer was awaited stays the last word.
            let mut held = false;
            if asked.is_some()
                && machine.held
                && let Action::Effects(effects) = &mut action
                && opening(effects).is_some()
            {
                *effects = Self::kept_paused(&mut machine, std::mem::take(effects), now);
                held = true;
            }
            // Latest wins: a command that opens a row supersedes every load
            // still waiting in the worker's queue (or priming on the network),
            // and one that chooses what plays every start still being asked.
            let opens = matches!(
                &action,
                Action::Effects(effects) | Action::Pause(effects)
                    if effects.iter().any(|effect| matches!(effect, Effect::Load { .. }))
            );
            let asks = matches!(
                &action,
                Action::PlayEntity { .. }
                    | Action::Radio { .. }
                    | Action::TrackRadio { .. }
                    | Action::Flow { .. }
            );
            let mut generation = if opens { bump(&self.load_gen) } else { 0 };
            if asks || (opens && (was_queue || was_jump || was_step)) {
                let choice = bump(&self.choice);
                machine.held = held;
                if asks {
                    generation = choice;
                }
            }
            if chosen {
                machine.faults.reloaded();
            }
            if let Action::Effects(effects) | Action::Pause(effects) = &action
                && let Some((duration, start_s)) = opening(effects)
            {
                // The engine's news until the worker reads this press is older
                // than it (`Machine::outdated`), and the bar is the chosen row's
                // from this instant.
                machine.presses_waiting += 1;
                self.target
                    .store(start_s.max(0.0).to_bits(), Ordering::SeqCst);
                self.duration
                    .store(f64::from(duration).to_bits(), Ordering::SeqCst);
                self.buffered.store(0, Ordering::SeqCst);
            }
            let rearmed = machine.rearm_sleep(now);
            let new_row = machine
                .state
                .current()
                .and_then(|entry| entry.reference())
                .map(str::to_owned);
            // A skip onto the row the engine already decoded is a promotion in
            // the mixer (no gap, no reopen). A skip onto any other row opens
            // it, and the voice left behind must not go on playing under the
            // new title and cover for as long as the stream takes to open: the
            // screen names the row the person chose, so that is the one the
            // speaker serves or the silence of "loading".
            //
            // A skip onto the row whose preload is still OPENING is not a step
            // away either: dropping the voices would cancel that open, and the
            // worker's load adopts it instead (`Engine::adopt_preloading`),
            // silencing the voice left behind there.
            //
            // A row still OPENING counts as the row left behind too: nothing is
            // heard yet, but its voice would land under the title chosen since.
            // Not a load of the row being HEARD (a seek, or a start the worker
            // has not read yet): the next one, decoded ahead, is still good.
            let opening = machine.pending_load.is_some() && machine.pending_load != engine_before;
            let kept = if opening {
                machine.pending_load == new_row
            } else {
                [&engine_before, &preloaded, &preloading]
                    .into_iter()
                    .any(|row| row.is_some() && *row == new_row)
            };
            let replacing = was_queue || ((was_step || was_jump) && !kept);
            if replacing {
                // The pending load named a voice this command just dropped.
                machine.pending_load = None;
                machine.pending_start = 0.0;
            }
            // « Adoucir les changements manuels », read under this one lock.
            let soften = machine.audio.crossfade_s > 0.0 && machine.audio.skip_fade_s > 0.0;
            let playing = machine.state.playing();
            let standing = self.chosen();
            (
                action, generation, playing, replacing, soften, rearmed, standing,
            )
        };
        if replacing {
            self.engine.cancel_load();
            self.drop_voices(soften);
        }
        self.last_command_locks
            .store(TAKEN.with(|taken| taken.get()), Ordering::SeqCst);
        let _ = self.jobs.send(Job::Act(action, now, generation));
        if rearmed {
            // What `set_sleep` asks of the worker: « fin du titre » lets the
            // next row's voice go, a deadline keeps the tick.
            let _ = self.jobs.send(Job::Sleep);
        }
        self.apply_transport(playing);
        // The volume bar and the mute reach the mixer NOW (two atomic stores):
        // the machine alone changed the number on screen, not the sound.
        if sets_level {
            self.apply_volume();
        }
        // The screens hear of the press NOW, from the machine it already
        // changed. Said by the worker alone it waited behind whatever that was
        // doing (a refill's answer, a burst's settle), and a swipe or a second
        // press computed from the OLD title went back to a title already left.
        self.emit_change();
        Some(standing)
    }

    fn hears_list(&self, id: &str) -> bool {
        let machine = self.lock();
        let context = machine.state.context();
        !machine.state.shuffle()
            && context.is_some_and(|now| now.kind == "playlist" && now.id.as_deref() == Some(id))
    }

    fn driver(&self) -> Option<Driver> {
        self.driver
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// From now on every command goes to `driver` (another device of the
    /// account, driven from here); `None`: this player's own again.
    pub fn set_driver(&self, driver: Option<Driver>) {
        *self.driver.write().unwrap_or_else(|err| err.into_inner()) = driver;
    }

    /// A pause that must be heard NOW, without « Adoucir »'s ramp: the
    /// platform's audio became noisy (a headset unplugged, a Bluetooth sink
    /// gone), and a fade would play out of the phone's speaker. Otherwise the
    /// very same `Pause` command (the machine, the listeners, the session).
    pub fn pause_now(&self, tap_ns: u64) {
        self.engine.pause_now();
        if self.driver().is_some() {
            return; // the headset left THIS device: the player driven plays on
        }
        self.command(Command::Pause, tap_ns);
    }

    /// See `preload_eager`: tests of the preloaded voice itself.
    #[cfg(test)]
    pub(crate) fn preload_eagerly(&self) {
        self.preload_eager.store(true, Ordering::SeqCst);
    }

    /// How many locks the last `command()` took. The acceptance holds it to 1:
    /// the caller of a transport command waits for nothing else.
    pub fn last_command_locks(&self) -> u64 {
        self.last_command_locks.load(Ordering::SeqCst)
    }

    /// The whole picture, cheap to copy.
    pub fn snapshot(&self) -> Snapshot {
        let (mut snapshot, keys) = self.snapshot_locked(&self.lock());
        // The heart, read AFTER the machine's lock is released: the starred set
        // is a hash lookup (the device's copy is read from disk once), and no
        // command waits on it.
        if let Some(now) = snapshot.current.as_mut() {
            let keys: Vec<&str> = keys.iter().map(String::as_str).collect();
            now.liked = self.core.is_track_liked(&keys);
        }
        snapshot
    }

    /// The picture and the position of the row it names, read as ONE: what a
    /// party publishes four times a second. In two calls a press fell between
    /// them, and one title travelled with another's position. `None`: it plays,
    /// and its voice has just handed over to the next row's, which the machine
    /// is about to read. The heart is not read (`liked` is false).
    pub fn snapshot_at(&self) -> (Snapshot, Option<f64>) {
        let machine = self.lock();
        let (snapshot, _) = self.snapshot_locked(&machine);
        let at = match self.target.load(Ordering::SeqCst) {
            NO_TARGET => machine
                .state
                .current()
                .and_then(|entry| entry.reference())
                .and_then(|row| self.engine.position_of(row))
                .or_else(|| (snapshot.state != PlayState::Playing).then(|| self.engine.position())),
            asked => Some(f64::from_bits(asked)),
        };
        (snapshot, at)
    }

    fn snapshot_locked(&self, machine: &Machine) -> (Snapshot, Vec<String>) {
        let quality = self.quality_locked(machine);
        let now = self.now_ms();
        let keys = machine
            .state
            .current()
            .map(|entry| {
                [
                    Some(entry.key().to_owned()),
                    entry.reference().map(str::to_owned),
                    entry.deezer_id.clone(),
                ]
                .into_iter()
                .flatten()
                .collect()
            })
            .unwrap_or_default();
        let snapshot = Snapshot {
            state: machine.play_state(),
            current: machine
                .state
                .current()
                .map(|entry| NowPlaying::from_entry(entry, quality.as_str(), false)),
            index: (machine.state.index() >= 0).then(|| machine.state.index() as u32),
            len: machine.state.len() as u32,
            shuffle: machine.state.shuffle(),
            repeat: machine.state.repeat(),
            // A shared row plays at the page's volume: the bar shows that one.
            volume: if machine.public_now() {
                machine.choices.volume
            } else {
                machine.state.volume() as f32
            },
            muted: if machine.public_now() {
                machine.choices.muted
            } else {
                machine.state.muted()
            },
            streaming: self.streaming.load(Ordering::SeqCst) > 0,
            sleep: machine.sleep.map(|sleep| sleep.state(now)),
            error: machine.error.clone(),
            fault: machine.fault.clone(),
            version: machine.version,
            context_kind: machine.state.context().map(|context| context.kind.clone()),
            context_id: machine
                .state
                .context()
                .and_then(|context| context.id.clone()),
        };
        (snapshot, keys)
    }

    /// The HOT read — atomics and the engine's own atomic clock, no lock.
    pub fn position(&self) -> Position {
        let target = self.target.load(Ordering::SeqCst);
        Position {
            position_s: if target == NO_TARGET {
                self.engine.position()
            } else {
                f64::from_bits(target)
            },
            duration_s: f64::from_bits(self.duration.load(Ordering::SeqCst)),
            buffered_s: f64::from_bits(self.buffered.load(Ordering::SeqCst)),
            playing: self.playing.load(Ordering::SeqCst),
        }
    }

    /// Where the row the machine names is. **The one reading for whatever is
    /// kept or asked about a ROW** (a retry, an episode's position, the saved
    /// queue). The engine's clock is the last VOICE's: read bare, a title that
    /// was slow to open was retried where the previous one had stopped, and an
    /// episode was given that position, or « Terminé ».
    fn playhead(&self) -> Option<Playhead> {
        let machine = self.lock();
        let entry = machine.state.current()?.clone();
        let own = entry
            .reference()
            .and_then(|row| self.engine.position_of(row));
        let at = match self.target.load(Ordering::SeqCst) {
            NO_TARGET => own.unwrap_or(0.0),
            asked => f64::from_bits(asked),
        };
        Some(Playhead {
            entry,
            at,
            heard: own.is_some(),
        })
    }

    /// The queue's own entries: what a lent player publishes (every field the
    /// web's `slimTrack` keeps; a [`crate::lists::Row`] has lost some), one
    /// pointer per title.
    pub fn queue_entries(&self) -> Vec<Arc<Entry>> {
        self.lock().state.queue().to_vec()
    }

    /// The queue, as the rows a windowed list draws. Keyed by the track's own
    /// id: unique in a queue, and what a like/dislike patch names.
    pub fn queue_rows(&self) -> Vec<crate::lists::Row> {
        let machine = self.lock();
        machine
            .state
            .queue()
            .iter()
            .enumerate()
            .map(|(position, entry)| row_of(entry, position))
            .collect()
    }

    /// « Je n'aime pas cet artiste » (`actions.js#dropArtistAhead`): a queue the
    /// server GENERATED loses what is still ahead of the artist any of `ids`
    /// names, and the title playing if it is theirs (then `true`: skipped). A
    /// queue the person chose keeps its own titles and loses those a top-up put
    /// behind them; the radio they started ON the artist is left alone.
    pub fn drop_artist(&self, ids: &[String]) -> bool {
        const GENERATED: [&str; 8] = [
            "flow",
            "radio",
            "artist-radio",
            "reco",
            "genre-radio",
            "mood",
            "releases",
            "discover",
        ];
        let named = |id: &str| !id.is_empty() && ids.iter().any(|own| own == id);
        let theirs = |entry: &Entry| {
            entry.artist.as_ref().is_some_and(|artist| {
                [&artist.id, &artist.deezer_id]
                    .into_iter()
                    .flatten()
                    .any(|id| named(id))
            })
        };
        let (ahead, playing) = {
            let machine = self.lock();
            let context = machine.state.context();
            let generated = context.is_some_and(|c| GENERATED.contains(&c.kind.as_str()));
            if context
                .is_some_and(|c| matches!(radio_seed(c), Some(Seed::Artist(seed)) if named(&seed)))
            {
                return false;
            }
            let theirs = |entry: &Entry| (generated || entry.picked) && theirs(entry);
            let Ok(index) = usize::try_from(machine.state.index()) else {
                return false;
            };
            let queue = machine.state.queue();
            let ahead: Vec<(u32, String)> = queue
                .iter()
                .enumerate()
                .skip(index + 1)
                .filter(|(_, entry)| theirs(entry))
                .map(|(position, entry)| (position as u32, entry.id.clone()))
                .collect();
            (ahead, queue.get(index).is_some_and(|entry| theirs(entry)))
        };
        for (index, key) in ahead.into_iter().rev() {
            self.command(Command::Remove { index, key }, 0);
        }
        if playing {
            self.command(Command::Next, 0);
        }
        playing
    }

    /// The version of the queue's composition: a screen re-windows its handle
    /// when it changes (`PlayerListener::on_queue_changed`).
    pub fn queue_version(&self) -> u64 {
        self.lock().queue_version
    }

    pub fn subscribe(&self, sink: Arc<dyn Sink>) {
        self.listeners
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .push(sink);
    }

    /// Where the NEXT row's audio starts once its leading silence is trimmed,
    /// in seconds: the listen party's `next.start` (`Player.svelte#partyPlan`:
    /// the bounds' start when it is past 0.25 s, else 0). 0 with the trim off,
    /// no next row, or bounds not known yet. A lock and a map read.
    pub fn next_lead_in_s(&self) -> f64 {
        let next = {
            let machine = self.lock();
            if !machine.audio.trim_silence {
                return 0.0;
            }
            machine
                .state
                .next_entry()
                .filter(|entry| !entry.is_podcast())
                .and_then(|entry| entry.reference().map(str::to_owned))
        };
        next.and_then(|id| self.engine.track_meta(&id).edges)
            .map(|edges| edges.start)
            .filter(|start| *start > 0.25)
            .unwrap_or(0.0)
    }

    pub fn audio(&self) -> AudioSettings {
        self.lock().audio.clone()
    }

    /// Persists and applies. The engine hears it through the worker, so a slider
    /// never waits on the mixer.
    pub fn set_audio(&self, settings: AudioSettings) {
        let settings = settings.clamped();
        let requalified = {
            let mut machine = self.lock();
            if machine.audio == settings {
                return;
            }
            let before = self.quality_locked(&machine);
            machine.audio = settings.clone();
            machine.bump();
            before != self.quality_locked(&machine)
        };
        Store::new(self.core.cache()).save_audio(&settings);
        self.apply_audio();
        let _ = self.jobs.send(Job::Audio);
        if requalified {
            let _ = self.jobs.send(Job::Quality);
        }
        self.emit_change();
    }

    // -- a playlist shared by link (`public.rs`) ----------------------------

    /// « Lire », « Mélanger » or a tap on a row of a public page
    /// (`SharedPlaylist.svelte#playAll`, `#shufflePlay`, `#toggleRow`): the
    /// page's streamable rows become the queue, in its order or shuffled from
    /// the first, starting at `start` (an index into `data.rows`; a row that
    /// cannot play starts the first one that can). The link's token is held
    /// in memory for the opener, never in the queue.
    ///
    /// `false` when nothing can play (no archived row, a token no server
    /// mints): nothing changed.
    pub fn play_shared(
        &self,
        data: &crate::playlist::SharedData,
        start: Option<usize>,
        shuffle: bool,
        tap_ns: u64,
    ) -> bool {
        if !public::valid_token(&data.token) {
            return false;
        }
        let mut gains = HashMap::new();
        let mut tracks = Vec::new();
        let mut at = 0u32;
        for (index, row) in data.rows.iter().enumerate() {
            let Some(mid) = row
                .mid
                .as_deref()
                .filter(|mid| row.streamable && playable(mid))
            else {
                continue;
            };
            if start == Some(index) {
                at = tracks.len() as u32;
            }
            gains.insert(mid.to_owned(), row.gain.filter(|gain| gain.is_finite()));
            let id = public::queue_id(mid);
            tracks.push(TrackRef {
                key: id.clone(),
                id,
                title: row.row.title.clone(),
                artists: row.row.artists.clone(),
                album: row.row.album.clone(),
                // No album page and no sleeve URL in the queue: both would be
                // the library's (or carry the link to the notification).
                album_id: None,
                artist_id: None,
                cover: None,
                duration_s: row.row.duration_s,
                episode: false,
                liked: false,
                artist_refs: Vec::new(),
                source: Some(public::SOURCE.to_owned()),
                // Read from the page itself (`Public::gains`).
                gain: None,
            });
        }
        if tracks.is_empty() {
            return false;
        }
        let context = data.context_id();
        *public::write(&self.public) = Some(public::Public {
            token: data.token.clone(),
            context: context.clone(),
            gains,
            failure: None,
        });
        let context = Some(Context {
            kind: public::KIND.to_owned(),
            id: Some(context),
            title: Some(data.header.title.clone()).filter(|title| !title.is_empty()),
        });
        let cmd = if shuffle {
            Command::ShufflePlay { tracks, context }
        } else {
            Command::PlayQueue {
                tracks,
                start: at,
                context,
            }
        };
        self.command(cmd, tap_ns);
        true
    }

    /// The context id the page's rows play under (what its « Lire » compares
    /// with the snapshot's `context_id`).
    pub fn shared_context(&self) -> Option<String> {
        public::read(&self.public)
            .as_ref()
            .map(|public| public.context.clone())
    }

    /// Why the shared title stopped, in the page's words, and whether
    /// « Réessayer » can help; `None` while nothing failed.
    pub fn shared_failure(&self) -> Option<public::PublicFailure> {
        public::read(&self.public)
            .as_ref()
            .and_then(|public| public.failure.clone())
    }

    /// « Réessayer » (`SharedPlaylist.svelte#retryPlay`): the title opens
    /// again where it stopped, and plays.
    pub fn retry_shared(&self, tap_ns: u64) {
        if let Some(public) = public::write(&self.public).as_mut() {
            public.failure = None;
        }
        let at = self.position().position_s;
        self.command(Command::Play, tap_ns);
        self.command(Command::Seek { s: at }, tap_ns);
    }

    /// The page's level, volume and mute (`publicchain.js#loadChoices`).
    pub fn shared_choices(&self) -> public::PublicChoices {
        self.lock().choices
    }

    /// Sets them: heard at once when a shared row plays (two atomic stores
    /// for the volume, one for the level), written to `kv` by the worker.
    pub fn set_shared_choices(&self, choices: public::PublicChoices) {
        let choices = public::PublicChoices {
            level: choices.level,
            volume: if choices.volume.is_finite() {
                choices.volume.clamp(0.0, 1.0)
            } else {
                1.0
            },
            muted: choices.muted,
        };
        let now = self.now_ms();
        let public = {
            let mut machine = self.lock();
            if machine.choices == choices {
                return;
            }
            machine.choices = choices;
            machine.bump();
            machine.public_now()
        };
        let _ = self.jobs.send(Job::Act(Action::Choices(choices), now, 0));
        if public {
            self.apply_audio();
        }
        self.emit_change();
    }

    /// The numbers Aide and the journal show. `performance_mode` and
    /// `buffer_ms` are the PLATFORM's (Android's `DroidOutput`); this core
    /// reports what `nz-audio` knows and leaves those two to `nz-ffi`, which
    /// owns the output on the device.
    pub fn output_stats(&self) -> OutputStats {
        let info = self.engine.output_info();
        let rate = info.sample_rate.max(1);
        OutputStats {
            underruns: self.engine.underruns(),
            device_underruns: self.engine.device_underruns(),
            rebuffers: self.rebuffers.load(Ordering::SeqCst),
            buffer_ms: 0,
            sample_rate: info.sample_rate,
            latency_ms: (info.latency_frames.saturating_mul(1000) / u64::from(rate)) as u32,
            performance_mode: String::new(),
            last_tap_ns: self.tap_ns.load(Ordering::SeqCst),
            last_first_audible_ns: self.first_audible_ns.load(Ordering::SeqCst),
        }
    }

    /// Screen off raises the read-ahead to 32 MB (the radio sleeps between
    /// bursts); screen on brings it back to 2 MB (rule 1: a prefetch must not
    /// eat the link the person is using).
    pub fn set_screen_on(&self, on: bool) {
        {
            let mut machine = self.lock();
            if machine.screen_on == on {
                return;
            }
            machine.screen_on = on;
        }
        self.set_read_ahead(on);
        let _ = self.jobs.send(Job::Screen(on));
    }

    /// The audio route the platform sees (MB12's verdict is per connection).
    pub fn set_route(&self, route: AudioRoute) {
        *self.lock_route() = route;
    }

    /// A counted subscription to the engine's analysis tap (MB12): the
    /// visualiser and the equalizer card each read their own ring, so both can
    /// be on screen at once and neither takes the other's frames. The frames are
    /// after the volume and the tone, before the pan and the limiter
    /// (`nz_audio::tap`).
    pub fn subscribe_tap(&self) -> Option<nz_audio::TapSubscription> {
        self.engine.subscribe_tap()
    }

    /// The visualiser's subscription: a ring that holds a whole device buffer
    /// ([`VIZ_TAP_FRAMES`]) and the output's latency, so the analysis can be
    /// paced on what is HEARD rather than on when the device pulled it
    /// (`viz::pace`). Reported 2026-12-03: « les barres tournent à 1 fps » —
    /// the phone's power-saving stream pulls half a second per callback.
    pub fn subscribe_viz_tap(&self) -> Option<VizTap> {
        let sub = self.engine.subscribe_tap_frames(VIZ_TAP_FRAMES)?;
        Some(VizTap {
            sub,
            engine: self.engine.clone(),
        })
    }

    /// The equalizer card's meter, on while that card is on screen. Off, the
    /// output callback does exactly the arithmetic it did before (MB12).
    pub fn set_meter(&self, on: bool) {
        self.engine.set_meter(on);
    }

    /// The last buffer's pre-limiter peak and limiter reduction: the two numbers
    /// `saturation.js` shows, measured by the chain that makes them.
    pub fn chain_meter(&self) -> nz_audio::ChainMeter {
        self.engine.chain_meter()
    }

    /// The saturation forecast for the title playing, with the settings and the
    /// volume in force (`forecast.js`), and what the « Gain » bar holds, in dB.
    pub fn sound_forecast(&self) -> (nz_audio::Risk, f64) {
        let loudness = self.engine.current_loudness();
        (
            self.engine.forecast(loudness).risk,
            self.engine.preamp_db(loudness),
        )
    }

    /// What [`Player::sound_forecast`] depends on that is not a setting: ask again
    /// when it changed.
    pub fn sound_key(&self) -> (u32, u32) {
        (
            self.engine
                .current_loudness()
                .map_or(u32::MAX, f32::to_bits),
            self.engine.volume().to_bits(),
        )
    }

    pub fn route(&self) -> AudioRoute {
        self.lock_route().clone()
    }

    /// The audio focus said "pause, or duck": a duck ramps to [`DUCK_GAIN`],
    /// never to silence (`set_ducked(false)` restores the level).
    pub fn set_ducked(&self, ducked: bool) {
        {
            let mut machine = self.lock();
            if machine.ducked == ducked {
                return;
            }
            machine.ducked = ducked;
            machine.bump();
        }
        self.apply_volume();
        self.emit_change();
    }

    /// A sleep timer: minutes, or the end of the track.
    pub fn set_sleep(&self, timer: Option<SleepTimer>) {
        let now = self.now_ms();
        {
            let mut machine = self.lock();
            machine.sleep = timer.map(|timer| Sleep::new(timer, now));
            // A choice of the person's own, « Désactiver » included, is the
            // last word: nothing left over from an earlier stop comes back.
            machine.rearm = None;
            machine.bump();
        }
        let _ = self.jobs.send(Job::Sleep);
        self.emit_change();
    }

    /// The engine's scheduled-PCM channel: what a listen-party GUEST plays
    /// (MB20, `nz_audio::PartyChannel`).
    ///
    /// It is the one path into the mixer's party voice, and it is deliberately
    /// the PLAYER's engine: a guest schedules its six-second chunks on the
    /// output clock this engine reports, the sound goes through the person's own
    /// DSP chain and output, and [`nz_audio::PartyChannel::take_over`] leaves
    /// their queue in place while somebody else's music plays. A second engine
    /// would be a second output, which is what "the player is the singleton"
    /// forbids (CLAUDE.md).
    pub fn party(&self) -> nz_audio::PartyChannel {
        self.engine.party()
    }

    /// The platform's pull sink and the engine that feeds it, taken ONCE: on
    /// Android by `DroidOutput` (AAudio, or the API-26 `AudioTrack`), on the host
    /// by the tests, which render by hand.
    pub fn take_sink(&self) -> Option<(Engine, ExternalSink)> {
        let sink = self
            .sink
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take()?;
        Some((self.engine.clone(), sink))
    }

    /// The counted bytes of what the player holds in memory (worker rule 4):
    /// the queue's rows, their strings, and the list a screen reads.
    ///
    /// Plus the next row's encoded bytes kept in RAM (`ram.rs`), and what a voice
    /// still decodes from a slot it let go: up to 16 MiB each, counted.
    pub fn memory_bytes(&self) -> u64 {
        let queue: u64 = {
            let machine = self.lock();
            machine
                .state
                .queue()
                .iter()
                .map(|entry| entry_bytes(entry))
                .sum()
        };
        queue + self.ram.bytes()
    }

    /// Android's `onTrimMemory` (or any memory pressure): lets go of the RAM
    /// slot that holds the next row. Nothing else is dropped — the next row is
    /// still on disk (the play cache) and its preloaded voice is untouched — and
    /// nothing refills the slot before the queue moves on.
    ///
    /// The preloaded voice may itself be decoding FROM the slot (a voice reads
    /// the bytes it was built with): the worker rebuilds it from the disk copy,
    /// so those bytes go too. A voice already PLAYING from them keeps them
    /// until it ends, and they stay counted until then.
    pub fn trim_memory(&self) {
        self.ram.clear();
        self.core.set_queue_bytes(self.memory_bytes());
        let _ = self.jobs.send(Job::Trim);
    }

    /// « Marquer comme écouté » (`finished`) or « non écouté » on an episode,
    /// from its menu (`trackmenu.js#buildEpisodeMenu`): the web's one write —
    /// the local mirror at once, then `POST /api/podcast/progress` with the
    /// same body (`{position: d, finished: true}` or `{position: 0, finished:
    /// false}`), kept in `pending_progress` when there is no link. The worker
    /// does it, so the mirror keeps ONE writer.
    pub fn mark_episode(&self, id: &str, finished: bool, duration_s: f64) {
        if id.is_empty() {
            return;
        }
        let _ = self.jobs.send(Job::MarkEpisode {
            id: id.to_owned(),
            finished,
            duration_s,
        });
    }

    /// The bytes the RAM slot holds right now (a test reads it).
    #[cfg(test)]
    pub(crate) fn ram_bytes(&self) -> u64 {
        self.ram.bytes()
    }

    /// How many times the machine's lock was taken — the acceptance's "1 lock".
    pub fn locks_taken(&self) -> u64 {
        self.locks.load(Ordering::SeqCst)
    }

    /// Stops and JOINS every thread this player started, then drops the runtime.
    pub fn shutdown(&self) {
        if self.stopped.swap(true, Ordering::SeqCst) {
            return;
        }
        let _ = self.jobs.send(Job::Shutdown);
        self.warmer.cancel();
        // The listens already queued are sent before the link is let go: the
        // blocking POST this queue replaced had always finished by now.
        if !self.listens.drain(LISTEN_DRAIN) {
            tracing::debug!(left = self.listens.pending(), "listens left unsent at quit");
        }
        // Every in-flight wait of the opener gives up at once, so the engine's
        // threads leave the runtime instead of waiting for their next chunk.
        self.opener.shutdown();
        // The quit path: report what was heard, and the episode's position.
        let now = self.now_ms();
        let effects = {
            let mut machine = self.lock();
            machine.state.flush_listen(now)
        };
        let mut work = Work {
            jobs: std::sync::mpsc::channel().1,
            reports: Reports::new(
                Arc::clone(&self.core),
                self.runtime_handle(),
                self.opener.gone(),
                Arc::clone(&self.listens),
            ),
            account: self.lock().account.clone(),
            meta: HashMap::new(),
            levels: levels::Levels::default(),
            edges_pending: std::collections::HashSet::new(),
            edges_missed: std::collections::HashSet::new(),
            edges_asked: ((0, -1), std::collections::HashSet::new()),
            gains_pending: std::collections::HashSet::new(),
            preload_due: None,
            last_manual_open: None,
            flow_reserve: None,
            late: None,
            episode: None,
            refill: None,
            retry_at: None,
            cut_at: None,
            sounded: std::collections::VecDeque::new(),
            retrying: None,
            waiting: None,
            parked: None,
            quality_due: false,
            dry: None,
            progress_at: 0,
            foreground: false,
            persist_at: 0,
            persisted: None,
            heard: Vec::new(),
            radio: RadioSession::default(),
            last_queue_version: 0,
            forgot: std::collections::HashSet::new(),
            manual: false,
            gen_at: 0,
            probed: None,
            archive_for: None,
            archive_at: None,
        };
        self.report_progress(now, &mut work, true);
        self.perform(effects, now, Some(&mut work));
        self.persist(&mut work);
        self.engine.shutdown();
        if let Some(thread) = self
            .worker
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take()
        {
            let _ = thread.join();
        }
        if let Some(thread) = self
            .events
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take()
        {
            let _ = thread.join();
        }
        // Last: no thread of ours is inside it any more.
        let runtime = self
            .runtime
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take();
        drop(runtime);
    }

    // -- the worker ---------------------------------------------------------

    fn run(self: Arc<Self>, mut work: Work) {
        while !self.stopped.load(Ordering::SeqCst) {
            let timeout = if self.fading() { FADE_TICK } else { TICK };
            match work.jobs.recv_timeout(timeout) {
                Ok(Job::Shutdown) => break,
                Ok(job) => self.handle(job, &mut work),
                Err(RecvTimeoutError::Timeout) => {
                    let now = self.now_ms();
                    self.tick(now, &mut work);
                    // The RAM a voice let go of when it ended is counted until
                    // then: the core's total follows it on the next tick.
                    self.core.set_queue_bytes(self.memory_bytes());
                    // The sleep timer and a stall pause through the tick, and a
                    // tick has no effect list to carry that to the mixer.
                    self.transport_now();
                }
                Err(RecvTimeoutError::Disconnected) => break,
            }
        }
        work.levels.keep(&self.core.cache().kv());
    }

    /// A command's effects, minus what a NEWER command superseded: its `Load`
    /// (the row is no longer the one asked; opening it would fetch, decode and
    /// play it before the right one) and its `PreloadNext` (the next row of a
    /// row nobody will hear — `ensure_preload` rebuilds the real one after the
    /// next `Started`). The listen report and the save stay: they are about
    /// what really happened.
    fn unless_superseded(&self, effects: Vec<Effect>, generation: u64) -> Vec<Effect> {
        if generation == 0 || generation == self.loaded() {
            return effects;
        }
        tracing::debug!(generation, "a newer command superseded this load");
        self.superseded.fetch_add(1, Ordering::SeqCst);
        effects
            .into_iter()
            .filter(|effect| !matches!(effect, Effect::Load { .. } | Effect::PreloadNext(_)))
            .collect()
    }

    /// Whether a command newer than `at` asked to open a row.
    fn superseded_since(&self, at: u64) -> bool {
        self.loaded() != at
    }

    /// `source::block_on`, abandoned (`None`) as soon as a command newer than
    /// `at` opens a row: a priming round trip for a row skipped over must not
    /// hold the worker in front of the row asked last.
    fn block_on_latest<T>(
        &self,
        at: u64,
        future: impl std::future::Future<Output = T>,
    ) -> Option<T> {
        let mut gone = self.opener.gone();
        let mut newer = self.load_gen.subscribe();
        source::block_on(&self.runtime_handle(), &mut gone, async move {
            tokio::select! {
                biased;
                _ = newer.wait_for(|current| *current != at) => None,
                value = future => Some(value),
            }
        })
        .flatten()
    }

    /// The worker reads a press that opens a row (its `generation`, 0 for any
    /// other action, a restore's included): the engine's news is no longer older.
    fn press_read(&self, generation: u64) {
        if generation != 0 {
            self.lock().presses_waiting -= 1;
        }
    }

    fn handle(&self, job: Job, work: &mut Work) {
        // A command (or the answer it waited for) is the person's; an engine
        // event, a tick or a warm is not.
        work.manual = matches!(job, Job::Act(..) | Job::Answered(..));
        match job {
            Job::Shutdown => {}
            Job::Act(Action::Effects(effects), now, generation) => {
                self.press_read(generation);
                let effects = self.unless_superseded(effects, generation);
                self.perform(effects, now, Some(work));
                self.offer_work(work);
            }
            Job::Act(Action::Pause(effects), now, generation) => {
                self.press_read(generation);
                let effects = self.unless_superseded(effects, generation);
                self.perform(effects, now, Some(work));
                self.report_progress(now, work, true);
                self.offer_work(work);
            }
            Job::Act(Action::PlayEntity { kind, id, shuffle }, _, choice) => {
                self.resolve_entity(kind, id, shuffle, choice);
            }
            Job::Act(Action::Radio { kind, id }, _, choice) => {
                self.start_radio(kind, id, choice);
            }
            Job::Act(Action::TrackRadio { seed }, _, choice) => {
                self.start_track_radio(*seed, choice);
            }
            Job::Act(Action::Flow { style }, _, choice) => {
                self.start_flow(&style, None, choice);
            }
            Job::Answered(choice, then) => {
                if choice == self.chosen() {
                    then(self, work);
                    self.offer_work(work);
                }
            }
            Job::Act(Action::Choices(choices), _, _) => {
                choices.save(&self.core.cache().kv());
                self.emit_change();
            }
            Job::Engine(event) => {
                self.engine_event(event, work);
                self.offer_work(work);
            }
            Job::Audio => {
                self.apply_audio();
                self.audio_changed(work);
            }
            Job::Deliver => {
                self.delivering.store(false, Ordering::SeqCst);
                self.deliver();
            }
            Job::Quality => {
                self.follow_quality(work);
                // The next titles too, before the warm starts at the old rung.
                self.offer_work(work);
            }
            Job::QualityKept => {
                self.publish_fault("Qualité appliquée au prochain titre".to_owned());
            }
            Job::Screen(on) => self.set_read_ahead(on),
            Job::Left(effects, now, episode) => {
                if let Some((entry, at)) = episode.map(|left| *left)
                    && let Some(reference) = entry.reference()
                {
                    work.reports.follow(reference, false);
                    work.reports.for_listener(|reports| {
                        reports.podcast_left(reference, at, f64::from(entry.duration), now);
                    });
                }
                work.episode = None;
                self.perform(effects, now, Some(work));
                work.refill = None;
                work.flow_reserve = None;
                work.retry_at = None;
                work.retrying = None;
                work.waiting = None;
                work.parked = None;
                work.quality_due = false;
                work.dry = None;
                work.cut_at = None;
                work.preload_due = None;
                work.archive_at = None;
                work.persisted = None;
                work.heard.clear();
                work.sounded.clear();
                work.radio = RadioSession::default();
                self.offer_work(work);
            }
            Job::Account(account) => work.account = account,
            Job::Sleep => {
                if self.sleeps_at_track_end() {
                    self.drop_next_voice();
                } else {
                    self.ensure_preload(work);
                }
            }
            Job::Warmed(id) => self.preload_from_disk(&id, work),
            Job::Edges { key, edges } => {
                self.edges_answered(key, edges, work);
                self.preload_when_due(work);
            }
            Job::Gains { ids, gains } => {
                self.gains_answered(ids, gains, work);
                self.preload_when_due(work);
            }
            Job::Probed(id, probe) => {
                let now = self.now_ms();
                self.probed(id, probe, now, work);
                self.offer_work(work);
            }
            Job::MarkEpisode {
                id,
                finished,
                duration_s,
            } => {
                let now = self.now_ms();
                if finished {
                    work.reports.podcast_finished(&id, duration_s, now);
                } else {
                    work.reports.podcast_unplayed(&id, duration_s, now);
                }
            }
            Job::Trim => {
                if self.ram.bytes() > 0 {
                    let next = {
                        let machine = self.lock();
                        machine.state.next_entry().cloned()
                    };
                    if let Some(next) = next
                        && next.reference().is_some()
                        && self.engine.preloaded_id().as_deref() == next.reference()
                    {
                        self.preload(Some(&next), work);
                    }
                }
                self.core.set_queue_bytes(self.memory_bytes());
            }
        }
        self.unpark(work);
        work.manual = false;
        // Every job that can move the transport (an advance, an end, a stall, a
        // sleep deadline) ends here, so the engine hears it in the same turn.
        self.transport_now();
    }

    /// Applies the machine's transport to the ENGINE. A `Load` is not the only
    /// way the sound starts or stops: a pause, a resume, an end of queue, a
    /// stall and a sleep deadline all change the machine without one, and the
    /// mixer used to keep rendering through them (PAUSED over sound, and a
    /// restored queue that answered PLAY with silence).
    fn transport_now(&self) {
        let playing = {
            let machine = self.lock();
            machine.state.playing()
        };
        self.apply_transport(playing);
    }

    fn apply_transport(&self, playing: bool) {
        if playing {
            self.engine.play();
        } else {
            self.engine.pause();
        }
        self.playing.store(playing, Ordering::SeqCst);
    }

    /// Tells the screens what changed, after a job: the snapshot on every
    /// change, the queue's version when its composition moved.
    fn offer_work(&self, work: &mut Work) {
        // The core's total, so `NzCore::memory()` is the app's own number
        // (worker rule 4: counted bytes, never a process's RSS).
        self.core.set_queue_bytes(self.memory_bytes());
        self.offer_warm();
        self.arm_archive(work);
        let version = self.queue_version();
        if version != work.last_queue_version {
            work.last_queue_version = version;
            self.emit_queue(version);
        }
        self.emit_change();
    }

    /// Carries out the effects `nz-player` produced, in their own order
    /// (`ReportListen`, `Load`, `PreloadNext`, `NeedMore`, `Persist`,
    /// `Changed`).
    fn perform(&self, effects: Vec<Effect>, now: u64, mut work: Option<&mut Work>) {
        for effect in effects {
            match effect {
                Effect::ReportListen {
                    id,
                    listened_s,
                    next_id,
                    context,
                    shuffle,
                } => {
                    // Before the next row's load: the clock is still its own.
                    if let Some(work) = work.as_deref_mut()
                        && work.episode.as_ref().is_some_and(|entry| entry.key() == id)
                    {
                        self.episode_left(now, work);
                    }
                    // A 0 s listen is a person's skip ONLY if the row sounded:
                    // a row that failed, or that a burst of « Suivant » flew
                    // over before it loaded, was never heard and reports
                    // nothing. A row skipped in its first second IS reported,
                    // as the web does (`Player.svelte#flushListen`): the server
                    // keeps skips in the history — « what the radios and the
                    // Flow learn to steer away from » (`_record_play`) — and
                    // floors the play count itself. Dropping them meant the
                    // quickest « non » taught nothing to anyone.
                    if listened_s == 0
                        && !work
                            .as_deref()
                            .is_some_and(|work| work.sounded.iter().any(|row| row == &id))
                    {
                        continue;
                    }
                    // A shared link's title is not the person's listening: the
                    // page reports nothing (it has no session), and neither
                    // does the app — no history, no taste, no Flow.
                    if public::mid_of(&id).is_some()
                        || context
                            .as_ref()
                            .is_some_and(|context| context.kind == public::KIND)
                    {
                        continue;
                    }
                    let payload = nz_model::ListenPayload {
                        id: nz_model::TrackId::new(id.clone()),
                        listened: listened_s,
                        next_id: next_id.map(nz_model::TrackId::new),
                        context: context.map(|context| nz_model::ListenContext {
                            kind: context.kind,
                            id: context.id,
                            title: context.title,
                            artist: None,
                        }),
                        shuffle,
                    };
                    if payload
                        .context
                        .as_ref()
                        .is_some_and(|context| context.kind == "flow")
                        && work.as_deref().is_none_or(|work| {
                            work.account.is_none() || work.account == self.core.account()
                        })
                    {
                        self.core.note_flow_heard(&id, listened_s);
                    }
                    if let Some(work) = work.as_deref_mut() {
                        work.radio.note(
                            context_key(
                                payload
                                    .context
                                    .as_ref()
                                    .map(|c| (c.kind.as_str(), c.id.as_deref())),
                            ),
                            &id,
                            listened_s,
                        );
                        work.heard.push((id, listened_s));
                        let len = work.heard.len();
                        if len > flow::HEARD_MAX {
                            work.heard.drain(..len - flow::HEARD_MAX);
                        }
                        work.reports.listen(&payload, work.account.clone());
                    }
                }
                Effect::Load {
                    entry,
                    autoplay,
                    start_s,
                } => self.load(&entry, autoplay, start_s, now, work.as_deref_mut()),
                Effect::PreloadNext(next) => {
                    if let Some(work) = work.as_deref_mut() {
                        self.preload(next.as_ref(), work);
                    }
                }
                Effect::NeedMore { context } => {
                    if let Some(work) = work.as_deref_mut() {
                        self.need_more(context, work);
                    }
                }
                Effect::Persist => {
                    if let Some(work) = work.as_deref_mut() {
                        self.persist(work);
                    }
                }
                Effect::Changed => {}
            }
        }
    }

    /// The generation of the last press that opened a row.
    #[cfg(test)]
    pub(crate) fn load_generation(&self) -> u64 {
        self.loaded()
    }

    /// The open asked under generation `at` starts at `position`: told to
    /// whoever reads the playhead, unless a newer press opened another row
    /// since. Checked and written under the lock a press takes: written bare, a
    /// press between the check and the write gave « b » the 30 s asked for « a »
    /// (seen once in 216 618 reads).
    pub(crate) fn aim(&self, at: u64, position: f64) {
        let _machine = self.lock();
        if self.loaded() == at {
            self.target
                .store(position.max(0.0).to_bits(), Ordering::SeqCst);
        }
    }

    /// Opens a row on the engine, with the quality the ladder earns, the gains
    /// and bounds the server already answered, and the offset it was asked for.
    fn load(
        &self,
        entry: &Entry,
        autoplay: bool,
        start_s: f64,
        now: u64,
        mut work: Option<&mut Work>,
    ) {
        let Some(reference) = entry.reference().map(str::to_owned) else {
            tracing::warn!(title = %entry.title, "a row with no request id cannot be played");
            return;
        };
        // The machine is the one truth of what plays: a load it no longer names
        // (a press moved on while this waited) would be heard under another
        // title. Whoever moved it asked for its own load.
        //
        // The generation this open was asked under: a newer command that opens
        // a row abandons its priming and its open (latest wins). Read with the
        // row, under the lock that moves both.
        let at = {
            let machine = self.lock();
            let current = machine.state.current().and_then(|entry| entry.reference());
            if current != Some(reference.as_str()) {
                tracing::debug!(id = %reference, "the queue moved on: not opened");
                return;
            }
            self.loaded()
        };
        // Crossing the boundary between the person's music and a shared page
        // swaps the chain (`public.rs`): the page's level and volume, or the
        // person's effects back. Same side: nothing to do.
        let shared = public::is_public(entry);
        if shared != self.public_chain.load(Ordering::SeqCst) {
            self.apply_audio();
        }
        // A seek inside the row that is already playing is the ENGINE's plan (a
        // byte range on a finished file, `?start=` on a generated one, or an
        // explicit defer — `lib/audio/seekplan.js`), never a restart at 0.
        let same = self.engine.current_id().as_deref() == Some(reference.as_str());
        let position = if entry.is_podcast() && start_s <= 0.0 {
            work.as_deref()
                .and_then(|work| {
                    work.reports
                        .resume_point(&reference, f64::from(entry.duration))
                })
                .unwrap_or(0.0)
        } else {
            start_s
        };

        // Two loads of the SAME row at the SAME position while the first is
        // still opening (a seek then a jump — `NowPlayingDeviceTest`'s 20 taps
        // on two titles) must be ONE voice: two `Started`s of that id make the
        // second look like a `repeat=one` restart and advance the queue (the
        // device test's queue stalled on "trial 1 never rendered").
        let collapses = {
            let machine = self.lock();
            machine.pending_load.as_deref() == Some(reference.as_str())
                && (machine.pending_start - position).abs() < 0.001
        };
        if !collapses {
            self.aim(at, position);
        }
        if let Some(work) = work.as_deref_mut() {
            work.waiting = None;
            work.quality_due = false;
            // Nobody asked to hear it yet: the web's `preload="none"`. The row
            // is shown where it was left, and its bytes (a whole FLAC, at every
            // launch) are asked for by the press on play.
            let parks = !autoplay
                && !shared
                && !same
                && self.engine.current_id().is_none()
                && !self.on_device(&reference);
            work.parked = parks.then(|| reference.clone());
        }
        if work.as_deref().is_some_and(|work| work.parked.is_some()) {
            tracing::debug!(id = %reference, position, "paused, not on the device: not opened");
            self.forget_pending(&reference);
        } else if collapses {
            tracing::debug!(id = %reference, position, "load collapsed into the pending one");
        } else if same && position > 0.0 {
            // A seek inside the row that is already playing. The engine rebuilds
            // the voice at `position` and announces it with a `Started` exactly
            // like a load does, so this has to be recorded as the pending load:
            // without it `on_started` reads that `Started` as a `repeat=one`
            // restart and advances the queue. Measured: a seek to the middle of
            // a title skipped to the next one, and a fault RETRY (which seeks at
            // the position it stopped at) turned every transient error into a
            // skip — the person's "it jumps by itself at half the song".
            {
                let mut machine = self.lock();
                machine.pending_load = Some(reference.clone());
                machine.pending_start = position;
            }
            let on_head = self
                .lock_head()
                .as_ref()
                .filter(|head| head.id == reference)
                .cloned();
            match on_head {
                // The head only holds the first seconds: a seek past it leaves
                // for the stream AT the target, in one request (`?start=`), no
                // chase (`Player.svelte#performSeek`). The head's voice and its
                // rest are dropped; their late events are below the floor.
                Some(head) if position > head::SEEK_LEAVES_S => {
                    *self.lock_head() = None;
                    self.stop_generation
                        .store(self.engine.max_generation(), Ordering::SeqCst);
                    self.engine.load_from(&reference, head.quality, position);
                }
                // Inside the head (or not on one): the engine's plan — inside
                // the head, its own bytes answer and the rest stays queued.
                _ => self.engine.seek(position),
            }
        } else {
            // A new open of a row: whatever head was playing belongs to the
            // row left behind (`cancelHeadHandover`), the engine drops it too.
            *self.lock_head() = None;
            let quality = self.effective_quality();
            {
                let mut machine = self.lock();
                machine.pending_load = Some(reference.clone());
                machine.pending_start = position;
            }
            let audio_quality = to_audio_quality(quality);
            // The row was ALREADY decoded by `preload_next`: a manual skip (the
            // next button, a headset, MediaSession, the car) promotes that voice
            // in the mixer instead of reopening the source it just paid for.
            // `false` (another id or quality, or a natural handover already
            // consumed it) falls back to a real load.
            //
            // The promotion comes FIRST and asks nothing: the voice was built
            // with what its preload primed. Priming here (the silence bounds on
            // the `User` lane when the trim is on and they were not measured
            // yet) put a round trip of the phone's link in front of a voice that
            // was already decoded — « Suivant » waited on it.
            //
            // **At the rung it was built at**, when that is the ladder's doing:
            // under Auto the ladder may have moved between the preload and the
            // tap (`a_skip_plays_the_preloaded_voice_after_the_ladder_stepped_down`:
            // preloaded at 320, Auto at 64 by the tap, and the voice already
            // decoded was thrown away for a cold open at 64). Playing it NOW
            // beats a cold stream at a slightly different rate (rule 1(a)). A
            // metered ceiling is still honoured, and a FIXED setting still
            // reloads at what the person chose.
            let soften = self.softens();
            let manual = work.as_deref().is_some_and(|work| work.manual);
            let start = position <= 0.001;
            let preloaded = self
                .engine
                .preloaded_voice()
                .filter(|(id, _)| start && id == &reference)
                .and_then(|(_, built)| self.promotable(built, audio_quality));
            let adoptable = start
                && preloaded.is_none()
                && self.engine.preloading_id().as_deref() == Some(reference.as_str());
            // The platform's device buffer (AAudio: 0.5–1 s) still holds the row
            // left behind: dropped on a MANUAL change, so the row chosen is heard
            // after the device's restart instead of after the whole buffer. Not
            // with « Adoucir », whose fade-out is that audio.
            if manual && !soften {
                self.engine.flush_output();
            }
            let promoted =
                preloaded.is_some_and(|built| self.engine.skip_to_preloaded(&reference, built));
            // The preload of this row is still OPENING: that open becomes the
            // load (`Engine::adopt_preloading`) instead of being dropped for a
            // second request — the tap during a slow preload.
            let adopted = !promoted
                && adoptable
                && self
                    .engine
                    .adopt_preloading(&reference, soften && self.engine.is_playing());
            if adopted {
                tracing::debug!(id = %reference, "the preload still opening is the load");
            }
            // `command()` left the voice playing for a preload it expected to
            // adopt; that preload landed, failed or was replaced in between and
            // this is a plain open after all: the row left behind must not play
            // on under the row chosen while it opens.
            if (adoptable || manual)
                && !promoted
                && !adopted
                && self
                    .engine
                    .current_id()
                    .is_some_and(|playing| playing != reference)
            {
                self.drop_voices(soften);
            }
            let promoted = promoted || adopted;
            // A burst of « Suivant »: a row asked within [`BURST_SETTLE_S`] of
            // the previous manual open waits that long before it is opened, and
            // a newer tap in between abandons it — the rows flown over are
            // neither fetched nor heard. A lone tap (or the first of a burst)
            // opens at once.
            if manual
                && autoplay
                && start
                && let Some(work) = work.as_deref_mut()
            {
                let burst = work.last_manual_open.as_ref().is_some_and(|(row, last)| {
                    row != &reference && last.elapsed().as_secs_f64() < BURST_SETTLE_S
                });
                work.last_manual_open = Some((reference.clone(), Instant::now()));
                if !promoted
                    && burst
                    && self
                        .block_on_latest(at, async {
                            // Built inside the runtime: a timer needs its driver.
                            tokio::time::sleep(Duration::from_secs_f64(BURST_SETTLE_S)).await;
                        })
                        .is_none()
                {
                    tracing::debug!(id = %reference, "flown over by a burst: not opened");
                    self.forget_pending(&reference);
                    return;
                }
            }
            if !promoted && let Some(work) = work.as_deref_mut() {
                work.gen_at = at;
                self.prime(entry, work, true);
                let meta = work.meta.get(&reference).copied().unwrap_or_default();
                self.engine.set_track_meta(&reference, meta);
            }
            if !promoted && self.superseded_since(at) {
                // A newer row was asked while this one primed: it is never
                // opened, and the newer command's own load follows.
                tracing::debug!(id = %reference, "superseded while priming: not opened");
                self.forget_pending(&reference);
                return;
            }
            // A cold tap that starts from silence on a row whose HEAD is on the
            // device, nothing better being there: it sounds from the head at
            // once and the engine opens the rest behind it. Never a paused load
            // (nothing is heard; the stream opens as before), never a resume
            // past the start, never a crossfade's incoming (those are preloads).
            let headed = !promoted
                && !shared
                && autoplay
                && start
                && self.load_from_head(entry, &reference, audio_quality);
            if !promoted && !headed {
                self.engine.load(
                    &reference,
                    audio_quality,
                    Some(position).filter(|at| *at > 0.0),
                );
            }
            // A press while this very row was being opened dropped the voices
            // BEFORE this one existed: it goes too, its own load follows.
            if self.superseded_since(at) {
                self.engine.cancel_load();
                self.drop_voices(soften);
                self.forget_pending(&reference);
                return;
            }
        }
        if autoplay {
            self.engine.play();
            self.playing.store(true, Ordering::SeqCst);
        } else {
            self.engine.pause();
            self.playing.store(false, Ordering::SeqCst);
        }
        self.duration
            .store(f64::from(entry.duration).to_bits(), Ordering::SeqCst);
        self.buffered.store(0, Ordering::SeqCst);
        if let Some(work) = work {
            work.retry_at = None;
            work.retrying = None;
        }
        tracing::debug!(id = %reference, autoplay, position, at = now, "load");
    }

    /// The person plays the row that was only shown ([`Work::parked`]): it is
    /// opened where it was left. Any other row has a load of its own.
    fn unpark(&self, work: &mut Work) {
        let Some(parked) = work.parked.as_deref() else {
            return;
        };
        let (playing, here) = {
            let machine = self.lock();
            let current = machine.state.current().and_then(|entry| entry.reference());
            (machine.state.playing(), current == Some(parked))
        };
        if !here {
            work.parked = None;
        } else if playing {
            work.parked = None;
            self.retry_current(self.now_ms(), work);
        }
    }

    /// The person chose another quality (`Player.svelte#switchQuality`): the
    /// title playing goes on at it, and so does the next one. Not the Auto
    /// ladder's doing: a link that weakened must not cost a second open.
    fn follow_quality(&self, work: &mut Work) {
        work.quality_due = false;
        let wanted = to_audio_quality(self.effective_quality());
        let (current, busy) = {
            let machine = self.lock();
            (
                machine.state.current().cloned(),
                machine.pending_load.is_some() || machine.presses_waiting > 0,
            )
        };
        let Some(current) = current else { return };
        if busy || self.on_head() {
            // Its voice is on its way at the old quality, or its rest is: asked
            // again when it sounds.
            work.quality_due = true;
            return;
        }
        // The next row's voice, unless it may play as it is.
        let stale = match self.engine.preloaded_voice() {
            Some((_, built)) => self.promotable(built, wanted).is_none(),
            None => self.engine.preloading_id().is_some(),
        };
        if stale && !self.sleeps_at_track_end() {
            self.drop_next_voice();
            self.ensure_preload(work);
        }
        let Some(reference) = current.reference() else {
            return;
        };
        let Some(playing) = self.engine.playing_quality().filter(|_| {
            self.engine.current_id().as_deref() == Some(reference) && !current.is_podcast()
        }) else {
            return;
        };
        if playing == wanted
            || public::is_public(&current)
            || !self.core.network().is_online()
            || source::downloaded_for(&self.core, reference, api_quality(wanted)).is_some()
        {
            return;
        }
        // Every byte of a better copy is here: nothing to save.
        if rung_rank(wanted) < rung_rank(playing) && self.on_device(reference) {
            return;
        }
        let jobs = self.jobs.clone();
        self.engine.switch_quality(wanted, move |how| {
            if how == nz_audio::Switched::Failed {
                let _ = jobs.send(Job::QualityKept);
            }
        });
    }

    /// The load of `reference` was given up before anything opened: nothing is
    /// pending any more, or the next load of that row would collapse into it.
    fn forget_pending(&self, reference: &str) {
        let mut machine = self.lock();
        if machine.pending_load.as_deref() == Some(reference) {
            machine.pending_load = None;
            machine.pending_start = 0.0;
        }
    }

    /// Starts `entry` from its head (`head.rs`) when one is on the device and
    /// the engine has nothing better for it. `false` (nothing done) otherwise:
    /// the caller loads the row as usual.
    ///
    /// Only a catalogue title longer than its head: an upload, an episode or a
    /// YouTube hit has no head (`playcache.js#streamable`), and a title shorter
    /// than six seconds is all head — it would hand over to a slice past its
    /// end.
    fn load_from_head(&self, entry: &Entry, reference: &str, quality: nz_audio::Quality) -> bool {
        if entry.is_podcast() || entry.is_local() || entry.is_youtube() {
            return false;
        }
        if f64::from(entry.duration) <= head::HEAD_SECONDS {
            return false;
        }
        let Some(bytes) = head::read(self.core.cache(), reference) else {
            return false;
        };
        let size = bytes.len();
        if !self.engine.load_head(
            reference,
            quality,
            bytes,
            head::HANDOVER_S,
            head::HANDOVER_WAIT,
        ) {
            return false;
        }
        *self.lock_head() = Some(HeadPlay {
            id: reference.to_owned(),
            quality,
        });
        self.heads_played.fetch_add(1, Ordering::SeqCst);
        tracing::debug!(id = %reference, bytes = size, "the row starts on its head");
        true
    }

    /// The row playing is on its head, its rest not heard yet.
    fn on_head(&self) -> bool {
        self.lock_head().is_some()
    }

    /// Rows started from their head and heads handed over to their rest (a
    /// test's counts).
    #[cfg(test)]
    pub(crate) fn head_counts(&self) -> (u64, u64) {
        (
            self.heads_played.load(Ordering::SeqCst),
            self.heads_handed_over.load(Ordering::SeqCst),
        )
    }

    fn lock_head(&self) -> MutexGuard<'_, Option<HeadPlay>> {
        self.head.lock().unwrap_or_else(|err| err.into_inner())
    }

    /// Offers the rows after the one being heard to the warmer: cheap when the
    /// plan did not change, which is every job but a track change or an edit.
    fn offer_warm(&self) {
        let (rows, current, quality) = {
            let machine = self.lock();
            let index = machine.state.index();
            let rows: Vec<warm::Wanted> = if index < 0 {
                Vec::new()
            } else {
                machine
                    .state
                    .queue()
                    .iter()
                    .skip(index as usize + 1)
                    .take(crate::settings::PREFETCH_MAX as usize)
                    .filter(|entry| !entry.is_podcast() && !public::is_public(entry))
                    .filter_map(|entry| {
                        let head = !entry.is_local() && !entry.is_youtube();
                        entry.reference().map(|id| warm::Wanted {
                            id: id.to_owned(),
                            head,
                        })
                    })
                    .collect()
            };
            let current = machine
                .state
                .current()
                .and_then(|entry| entry.reference())
                .map(str::to_owned);
            (rows, current, self.quality_locked(&machine))
        };
        // The SPA's `get(playable)`: the row being heard has its voice — and is
        // not on its head, whose rest is the person's own next sound
        // (`netyield#needLink`: a preload steps aside until the swap).
        let playable = current.is_some() && self.engine.current_id() == current && !self.on_head();
        self.warmer.offer(
            rows,
            api_quality(to_audio_quality(quality)),
            playable,
            current.as_deref(),
        );
    }

    /// The warmer finished the NEXT row while its preloaded voice still reads
    /// the network, or after its preload failed: (re)build that voice from the
    /// file, so the handover survives a
    /// tunnel. Never in the last seconds of the row being heard (the handover
    /// or its crossfade may already be using the voice).
    fn preload_from_disk(&self, id: &str, work: &mut Work) {
        let next = {
            let machine = self.lock();
            machine.state.next_entry().cloned()
        };
        let Some(next) = next else { return };
        if next.reference() != Some(id) {
            return;
        }
        // The preloaded voice is this row's (network-backed), or there is NONE:
        // a preload refused by the server (`503` for a cold track on the
        // Prefetch lane) is never retried by the engine, so without this the
        // handover opened the stream from scratch — a gap, "pas de
        // pré-chargement". Another row's voice is left alone.
        match self.engine.preloaded_id() {
            Some(preloaded) if preloaded != id => return,
            _ => {}
        }
        let position = self.position();
        if position.duration_s - position.position_s < PRELOAD_REBUILD_MARGIN_S {
            return;
        }
        self.preload(Some(&next), work);
    }

    /// The row the machine names just began (a load, a restart, a seek, a
    /// retry): its next row must have a voice queued, or be getting one.
    /// `nz-player` announces `PreloadNext` only when the next row CHANGES, and a
    /// restart (or a preload refused while the row opened) drops the voice
    /// without changing it — the end of the title then opened the next one cold:
    /// no crossfade, a gap, and a slow « Suivant ». Asked at most once per
    /// start, and never while the same preload is still opening.
    fn ensure_preload(&self, work: &mut Work) {
        if self.sleeps_at_track_end() {
            return;
        }
        let next = {
            let machine = self.lock();
            machine.state.next_entry().cloned()
        };
        let Some(next) = next else { return };
        let Some(reference) = next.reference() else {
            return;
        };
        if self.engine.preloaded_id().as_deref() == Some(reference)
            || self.engine.preloading_id().as_deref() == Some(reference)
        {
            return;
        }
        tracing::debug!(id = %reference, "the next row's voice was lost: preloading it again");
        self.preload(Some(&next), work);
    }

    /// A sleep timer set to « fin du titre » is armed.
    fn sleeps_at_track_end(&self) -> bool {
        self.lock()
            .sleep
            .is_some_and(|sleep| sleep.at_end_of_track())
    }

    /// Lets the engine's second voice go, if it holds one. Not while the row
    /// is on its head: that voice is the rest of THIS row.
    fn drop_next_voice(&self) {
        if self.on_head() {
            return;
        }
        if self.engine.preloaded_id().is_some() || self.engine.preloading_id().is_some() {
            self.engine.clear_next();
        }
    }

    /// The row ended while « fin du titre » was armed
    /// (`lib/sleep.js#finishSleepAtTrackEnd`): the timer is spent, the queue
    /// moves on as it would, and the transport stays PAUSED — the next row is
    /// lined up, never heard. `None` when no such timer is armed.
    fn end_for_sleep(machine: &mut Machine, now: u64) -> Option<Vec<Effect>> {
        let sleep = machine.sleep.filter(|sleep| sleep.at_end_of_track())?;
        machine.sleep = None;
        machine.rearm = Some(Rearm::after(sleep, now));
        machine.held = true;
        let effects = machine.state.track_ended(now);
        let effects = Self::kept_paused(machine, effects, now);
        machine.bump();
        Some(effects)
    }

    /// The queue changed as `effects` say, and nothing sounds: the row they
    /// open is lined up, paused, for « Lecture ».
    fn kept_paused(machine: &mut Machine, mut effects: Vec<Effect>, now: u64) -> Vec<Effect> {
        effects.extend(machine.state.apply(nz_player::Command::pause(), now));
        for effect in &mut effects {
            if let Effect::Load { autoplay, .. } = effect {
                *autoplay = false;
            }
        }
        effects
    }

    /// Fills the engine's second voice, once its bounds are known (a voice built
    /// before they land plays the silence the trim exists to remove — D6's own
    /// measured rule).
    fn preload(&self, next: Option<&Entry>, work: &mut Work) {
        // On its head the engine's second voice is the rest of the row: the
        // next row is preloaded once the rest takes over (`ensure_preload`).
        // Nothing is, behind a row that is only shown.
        if self.on_head() || work.parked.is_some() {
            return;
        }
        // A press is on its way: this is the row after a title flown over, never
        // to be fetched, and its open would take the place of the one that press
        // may be about to adopt. `ensure_preload` asks again at the next
        // `Started`.
        if self.lock().presses_waiting > 0 {
            return;
        }
        // No next row any more (« Vider la file », the last row), or a sleep
        // timer that stops at the end of this one (`sleepStopsAtTrackEnd`): the
        // voice queued for the next row must go, or the mixer hands over to it —
        // fades it in, with the crossfade — at the end of this one.
        let Some(entry) = next.filter(|_| !self.sleeps_at_track_end()) else {
            self.drop_next_voice();
            return;
        };
        // A shared page plays ONE title at a time, as its single `<audio>`
        // does: the next one is asked when it is reached, never alongside.
        let current_shared = self.lock().public_now();
        if public::is_public(entry) || current_shared {
            self.drop_next_voice();
            return;
        }
        let Some(reference) = entry.reference().map(str::to_owned) else {
            return;
        };
        // Not on the device and not due yet: the web asks nothing for the next
        // title at the start of this one but its head and whole file, 3 s
        // later (the warm, `warm.rs`). The voice is opened from that copy
        // ([`Job::Warmed`] → `preload_from_disk`), or from the network
        // [`PRELOAD_LEAD_S`] before the end ([`Player::tick`]). A voice queued
        // for another row would be handed over to: it goes. Nor while its
        // loudness or its bounds are being asked: built now, it would play
        // without them (the answer opens it, [`Player::preload_when_due`]).
        let held = self.answers_pending(&reference, work)
            && self.left_s().is_some_and(|left| left > PRELOAD_HOLD_S);
        if held || !self.preload_is_due(&reference) {
            work.preload_due = Some(reference.clone());
            let other = |held: Option<String>| held.is_some_and(|held| held != reference);
            if other(self.engine.preloaded_id()) || other(self.engine.preloading_id()) {
                self.drop_next_voice();
            }
            return;
        }
        work.preload_due = None;
        let at = self.loaded();
        work.gen_at = at;
        self.prime(entry, work, false);
        if self.superseded_since(at) {
            // A command opened another row while this one primed: the next row
            // is now another one, which that command's effects preload.
            return;
        }
        let meta = work.meta.get(&reference).copied().unwrap_or_default();
        self.engine.set_track_meta(&reference, meta);
        self.engine
            .preload_next(&reference, to_audio_quality(self.effective_quality()));
    }

    /// Whether the next row's voice may be opened now: its file is on the device
    /// (a download, the play cache, the RAM slot: no request), the row being
    /// heard has no known length, or it ends within [`PRELOAD_LEAD_S`] plus the
    /// crossfade.
    fn preload_is_due(&self, reference: &str) -> bool {
        if self.on_device(reference) {
            return true;
        }
        // Its length unknown: nothing to wait for.
        let Some(left) = self.left_s() else {
            return true;
        };
        self.preload_eager.load(Ordering::SeqCst) || left <= PRELOAD_LEAD_S
    }

    /// The file is here (a download, the play cache, the RAM slot).
    fn on_device(&self, reference: &str) -> bool {
        use nz_audio::StreamOpener as _;
        let quality = to_audio_quality(self.effective_quality());
        self.opener.local(reference, quality).is_some()
            || self.opener.memory(reference, quality).is_some()
    }

    /// The loudness or the silence bounds of `reference` are being asked, and
    /// wanted: a voice built before the answer would go without them.
    fn answers_pending(&self, reference: &str, work: &Work) -> bool {
        let (loudness, trim, trim_db) = {
            let machine = self.lock();
            let audio = &machine.audio;
            (audio.wants_loudness(), audio.trim_silence, audio.trim_db)
        };
        (loudness && work.gains_pending.contains(reference))
            || (trim
                && work
                    .edges_pending
                    .contains(&(reference.to_owned(), trim_db.round() as i32)))
    }

    /// The next row's voice that waited ([`Player::preload`]) for its time, or
    /// for an answer that just landed (or failed).
    fn preload_when_due(&self, work: &mut Work) {
        let Some(due) = work.preload_due.clone() else {
            return;
        };
        let next = {
            let machine = self.lock();
            machine.state.next_entry().cloned()
        };
        match next {
            Some(next) if next.reference() == Some(due.as_str()) => {
                if self.preload_is_due(&due) {
                    self.preload(Some(&next), work);
                }
            }
            _ => work.preload_due = None,
        }
    }

    /// Seconds before the row being heard starts handing over (its end, less
    /// the crossfade), `None` when its length is not known.
    fn left_s(&self) -> Option<f64> {
        let (duration, current, crossfade) = {
            let machine = self.lock();
            let current = machine.state.current();
            (
                current
                    .map(|entry| f64::from(entry.duration))
                    .unwrap_or(0.0),
                current
                    .and_then(|entry| entry.reference())
                    .map(str::to_owned),
                f64::from(machine.audio.crossfade_s),
            )
        };
        if duration <= 0.0 || current.is_none() {
            return None;
        }
        // The engine's clock and the file's own length once it is THIS row's (a
        // load just asked still reads the row left behind): until then, its
        // start and its listed length.
        let mut duration = duration;
        let position = if self.engine.current_id() == current {
            let position = self.position();
            if position.duration_s > 0.0 {
                duration = position.duration_s;
            }
            position.position_s
        } else {
            match self.target.load(Ordering::SeqCst) {
                NO_TARGET => 0.0,
                bits => f64::from_bits(bits).clamp(0.0, duration),
            }
        };
        Some(duration - position - crossfade)
    }

    /// Asks the server for what it knows about a row before it plays.
    ///
    /// **Only what the settings need, and never in front of the tap** (rule 1,
    /// and the web's own order — docs/parity/04-playback.md A1, A9, A10):
    ///
    /// - the row being LOADED (the action just taken) waits for NOTHING: its
    ///   loudness, when normalisation is on, is asked beside its stream for the
    ///   window not known yet ([`Job::Gains`]); its silence bounds are read from
    ///   what is known and asked once the audio is under way
    ///   ([`Player::extra_rung`]);
    /// - the NEXT row's voice (a preload, which is not the tap) is built once
    ///   both are in: asked here when they are not, as plain requests — the web
    ///   sends them with no background flag.
    ///
    /// The loudness is asked once for the whole window (`lib/gaincache.js`'s
    /// batching: the playing row and the eight after it, the ids not known), so
    /// a queue that plays on asks nothing per track.
    fn prime(&self, entry: &Entry, work: &mut Work, current: bool) {
        let Some(reference) = entry.reference().map(str::to_owned) else {
            return;
        };
        // A row with no catalogue length (0) has NO length, not one of 0 s: the
        // engine fades a voice out `fade.seconds` before its length, so `0` made
        // the end-of-track fade due the moment the next row's voice landed.
        work.meta.entry(reference.clone()).or_default().duration_s =
            (entry.duration > 0).then(|| f64::from(entry.duration));
        work.meta.entry(reference.clone()).or_default().podcast = entry.is_podcast();

        // A shared title asks nothing: its loudness came with the page (the
        // payload's `gain`, `loudness.js`'s input), and the library's gain and
        // silence routes are not this link's to open. No trim, as on the page.
        if let Some(mid) = public::mid_of(&reference) {
            let loudness = public::read(&self.public)
                .as_ref()
                .and_then(|public| public.gains.get(mid).copied().flatten())
                .map(|gain| gain as f32);
            let meta = work.meta.entry(reference).or_default();
            meta.loudness = loudness;
            meta.edges = None;
            return;
        }

        // A download carries its loudness: applied with no link, asked of nobody
        // with one (`gaincache.js#gainFor`).
        self.recall_gains(work);
        if work.levels.has_gain(&reference) {
            work.meta.entry(reference.clone()).or_default().loudness = work.levels.gain(&reference);
        }

        let Ok(api) = self.core.api() else {
            return;
        };
        let (loudness, trim, trim_db) = {
            let machine = self.lock();
            (
                machine.audio.wants_loudness(),
                machine.audio.trim_silence,
                machine.audio.trim_db,
            )
        };
        // The bounds are kept per threshold, as `knownEdges(key, threshold)` keys
        // them: a moved slider asks again instead of reusing the old cut.
        let edges_key = (reference.clone(), trim_db.round() as i32);

        // The loudness: the playing row and the window after it, one request
        // for the ids not known yet (`gaincache.js#primeGains`). For the row
        // being LOADED it goes BESIDE the stream, never in front of it
        // (`Player.svelte#maybePrimeGains`, `ensureGain`): an answer that lands
        // before the voice is built is in it, a later one within
        // [`GAIN_LATE_GRACE_S`] of the start is applied live, after that the
        // row plays as it began and the value is kept for its next play.
        if loudness && !work.levels.has_gain(&reference) && !work.gains_pending.contains(&reference)
        {
            let ids: Vec<String> = {
                let machine = self.lock();
                let index = machine.state.index().max(0) as usize;
                machine
                    .state
                    .queue()
                    .iter()
                    .skip(index)
                    .take(PRIME_WINDOW)
                    .filter_map(|row| row.reference().map(str::to_owned))
                    .filter(|id| public::mid_of(id).is_none())
                    .filter(|id| !work.levels.has_gain(id) && !work.gains_pending.contains(id))
                    .collect()
            };
            if current && !ids.is_empty() {
                self.ask_gains(&api, ids, work);
            } else if !ids.is_empty() {
                let answer = self.block_on_latest(work.gen_at, api.track_gains(ids.clone()));
                // Only an ANSWER is a measurement: a row it names with `null`,
                // or does not name, is measured as absent. A failed request
                // (a 503, a dropped link) says nothing about any row, and the
                // next row asks again — at most once per load, never a loop.
                if let Some(Ok(gains)) = answer {
                    let gains = gains.gains.into_iter();
                    let gains = gains.map(|(id, gain)| (id, gain.map(|value| value as f32)));
                    work.levels.learn_gains(&ids, gains.collect());
                }
            }
        }
        let loudness = work.levels.gain(&reference);
        work.meta.entry(reference.clone()).or_default().loudness = loudness;

        // The silence bounds, once each. The row being LOADED never waits for
        // them: the web reads them from what it already knows
        // (`Player.svelte#edgesFor`, `knownEdges`) and asks the server on the
        // EXTRA rung, once the audio is under way ([`Player::extra_rung`]) — a
        // track is trimmed from the play after the one that measured it. The
        // NEXT row's voice is built once they are in (D6's measured rule: a
        // voice built before they land plays the silence the trim removes),
        // asked like the web, with no background flag.
        if trim
            && !current
            && !work.levels.has_edges(&edges_key)
            && !work.edges_missed.contains(&edges_key)
            && work.edges_pending.insert(edges_key.clone())
        {
            let answer = self.block_on_latest(
                work.gen_at,
                api.audio_edges_on(nz_api::Lane::User, &reference, f64::from(edges_key.1)),
            );
            work.edges_pending.remove(&edges_key);
            if let Some(Ok(edges)) = &answer
                && edges.ready
                && let (Some(start), Some(end), Some(duration)) =
                    (edges.start, edges.end, edges.duration)
            {
                work.levels.learn_edges(
                    &edges_key,
                    nz_audio::Edges {
                        start,
                        end,
                        duration,
                    },
                );
            } else if answer.is_some() {
                self.edges_miss(edges_key.clone(), work);
            }
        }
        let edges = work
            .levels
            .edges(&edges_key)
            .and_then(|edges| edges.accepted(Some(f64::from(entry.duration))));
        work.meta.entry(reference).or_default().edges = edges;
    }

    /// The web's EXTRA rung (`Player.svelte#loadTrackInner`, `whenReady(TIER.EXTRA)`
    /// → `primeEdgesAround`): once the row being heard has its voice, the silence
    /// bounds of that row and of the next one, when the trim is on and they are
    /// not known — two plain `GET /api/audio/edges/<id>?db=`, the current row's
    /// first, off the worker. The current row's answer moves where it ends (the
    /// engine trims a playing voice's end live); the next row's is what its voice
    /// is built with. Podcasts and shared titles are never trimmed.
    fn extra_rung(&self, work: &mut Work) {
        self.regain_window(work);
        let (row, trim, trim_db, rows) = {
            let machine = self.lock();
            let rows: Vec<String> = [machine.state.current(), machine.state.next_entry()]
                .into_iter()
                .flatten()
                .filter(|entry| !entry.is_podcast() && !public::is_public(entry))
                .filter_map(|entry| entry.reference().map(str::to_owned))
                .collect();
            let audio = &machine.audio;
            let row = (machine.queue_version, machine.state.index());
            (row, audio.trim_silence, audio.trim_db, rows)
        };
        if !trim || !self.core.network().is_online() {
            return;
        }
        if work.edges_asked.0 != row {
            // Another play: what was a miss is worth one more ask.
            work.edges_asked = (row, std::collections::HashSet::new());
            work.edges_missed.clear();
        }
        let db = trim_db.round() as i32;
        let keys: Vec<(String, i32)> = rows
            .into_iter()
            .map(|id| (id, db))
            .filter(|key| !work.levels.has_edges(key))
            .filter(|key| !work.edges_asked.1.contains(key))
            .filter(|key| work.edges_pending.insert(key.clone()))
            .collect();
        if keys.is_empty() {
            return;
        }
        let Ok(api) = self.core.api() else {
            for key in &keys {
                work.edges_pending.remove(key);
            }
            return;
        };
        work.edges_asked.1.extend(keys.iter().cloned());
        let jobs = self.jobs.clone();
        self.runtime_handle().spawn(async move {
            // One after the other, the current row first: two small answers,
            // and the order the web's two calls leave in.
            for key in keys {
                let edges = api
                    .audio_edges_on(nz_api::Lane::User, &key.0, f64::from(key.1))
                    .await
                    .ok()
                    .and_then(|edges| {
                        match (edges.ready, edges.start, edges.end, edges.duration) {
                            (true, Some(start), Some(end), Some(duration)) => {
                                Some(nz_audio::Edges {
                                    start,
                                    end,
                                    duration,
                                })
                            }
                            _ => None,
                        }
                    });
                if jobs.send(Job::Edges { key, edges }).is_err() {
                    return;
                }
            }
        });
    }

    /// `POST /api/gains {ids}` beside whatever plays, the answer back as
    /// [`Job::Gains`]; the ids are pending until it lands.
    fn ask_gains(&self, api: &Arc<nz_api::Api>, ids: Vec<String>, work: &mut Work) {
        work.gains_pending.extend(ids.iter().cloned());
        let jobs = self.jobs.clone();
        let api = Arc::clone(api);
        self.runtime_handle().spawn(async move {
            let gains = api.track_gains(ids.clone()).await.ok().map(|gains| {
                gains
                    .gains
                    .into_iter()
                    .map(|(id, gain)| (id, gain.map(|value| value as f32)))
                    .collect()
            });
            let _ = jobs.send(Job::Gains { ids, gains });
        });
    }

    /// The window's loudness that is already here: said by the list the queue
    /// was built from (`gaincache.js#primeGains`, `t.gain`), else kept with the
    /// downloads (`offline/keep.rs`).
    fn recall_gains(&self, work: &mut Work) {
        let machine = self.lock();
        let wanted = machine.audio.wants_loudness();
        let index = machine.state.index().max(0) as usize;
        for row in machine.state.queue().iter().skip(index).take(PRIME_WINDOW) {
            let Some(id) = row.reference().filter(|_| !public::is_public(row)) else {
                continue;
            };
            if let Some(gain) = row.gain.filter(|_| !row.is_podcast()) {
                work.levels.learn_listed(id, gain as f32, wanted);
            }
            if !work.levels.has_gain(id)
                && let Some(gain) = self.core.kept_gain(id)
            {
                work.levels.learn_gain(id, Some(gain));
            }
        }
    }

    /// The window's loudness when the row being heard changed and some of it is
    /// not known (`Player.svelte#maybePrimeGains`, reactive on the index): a
    /// row that began from its preloaded voice primed nothing at its load, and
    /// a failed ask is asked again here.
    fn regain_window(&self, work: &mut Work) {
        self.recall_gains(work);
        let (wanted, ids) = {
            let machine = self.lock();
            let index = machine.state.index().max(0) as usize;
            let ids: Vec<String> = machine
                .state
                .queue()
                .iter()
                .skip(index)
                .take(PRIME_WINDOW)
                .filter(|entry| !public::is_public(entry))
                .filter_map(|row| row.reference().map(str::to_owned))
                .filter(|id| !work.levels.has_gain(id) && !work.gains_pending.contains(id))
                .collect();
            (machine.audio.wants_loudness(), ids)
        };
        if !wanted || ids.is_empty() {
            return;
        }
        if let Ok(api) = self.core.api() {
            self.ask_gains(&api, ids, work);
        }
    }

    /// See [`Work::edges_missed`].
    fn edges_miss(&self, key: (String, i32), work: &mut Work) {
        if self.on_device(&key.0) {
            work.edges_missed.insert(key);
        }
    }

    /// An extra-rung answer: kept for every later play of the row, and handed to
    /// the engine — the row being heard ends where its audio ends.
    fn edges_answered(&self, key: (String, i32), edges: Option<nz_audio::Edges>, work: &mut Work) {
        work.edges_pending.remove(&key);
        let Some(edges) = edges else {
            // Not archived yet (`ready: false`) or the request failed: a MISS,
            // asked again at the row's next play (`edges.js#primeEdges`), or
            // once more for the next row when its file comes in meanwhile.
            self.edges_miss(key, work);
            return;
        };
        work.levels.learn_edges(&key, edges);
        // The row heard (its end is trimmed live) or the next one (its lead-in
        // is what the party announces, [`Player::next_lead_in_s`]).
        let (row, trim_db) = {
            let machine = self.lock();
            let row = [machine.state.current(), machine.state.next_entry()]
                .into_iter()
                .flatten()
                .find(|entry| entry.reference() == Some(key.0.as_str()))
                .cloned();
            (row, machine.audio.trim_db.round() as i32)
        };
        if trim_db != key.1 {
            return;
        }
        let accepted = edges.accepted(
            row.as_ref()
                .map(|entry| f64::from(entry.duration))
                .filter(|duration| *duration > 0.0),
        );
        let meta = work.meta.entry(key.0.clone()).or_default();
        meta.edges = accepted;
        let meta = *meta;
        if row.is_some() {
            self.engine.set_track_meta(&key.0, meta);
        }
    }

    /// The window's loudness answered ([`Job::Gains`]). A row it names with
    /// `null`, or does not name, is measured as absent; a failure measured
    /// nothing. The row being heard takes its level only in its first
    /// [`GAIN_LATE_GRACE_S`] (`Player.svelte#ensureGain`): later, a jump in the
    /// middle of a song is worse than one title un-normalised.
    fn gains_answered(
        &self,
        ids: Vec<String>,
        gains: Option<Vec<(String, Option<f32>)>>,
        work: &mut Work,
    ) {
        for id in &ids {
            work.gains_pending.remove(id);
        }
        let Some(gains) = gains else {
            return;
        };
        work.levels.learn_gains(&ids, gains);
        for id in &ids {
            let loudness = work.levels.gain(id);
            if let Some(meta) = work.meta.get_mut(id) {
                meta.loudness = loudness;
                let meta = *meta;
                self.engine.set_track_meta(id, meta);
            }
        }
        let current = self.engine.current_id();
        if let Some(current) = current.filter(|current| ids.contains(current)) {
            // The voice's own clock: a seek still opening has not moved it.
            if self.engine.position() <= GAIN_LATE_GRACE_S {
                let loudness = work.levels.gain(&current);
                self.engine.set_current_loudness(&current, loudness);
            }
        }
    }

    /// A Flow or a radio queue ran out: ask for the next title, once, off the
    /// worker ([`Player::ask`]): a seek, a pause or a removal never waits
    /// behind it.
    fn need_more(&self, context: Context, work: &mut Work) {
        // A page shared by link is its own list: none of the library's routes
        // is the visitor's.
        if self.lock().public_now() {
            return;
        }
        let Ok(api) = self.core.api() else {
            return;
        };
        // Each row's reference, and its artist: a catalogue title the library
        // does not hold yet radios on its artist (`/radio/next`'s `artist`,
        // `queryradio.js#radioContext`). Without it a search radio seeded on a
        // new release answered nothing at its first refill, and stopped.
        let (exclude, artists): (Vec<String>, Vec<Option<String>>) = {
            let machine = self.lock();
            machine
                .state
                .queue()
                .iter()
                .filter_map(|entry| {
                    let artist = entry
                        .artist
                        .as_ref()
                        .and_then(|artist| artist.deezer_id.clone().or(artist.id.clone()));
                    entry.reference().map(|id| (id.to_owned(), artist))
                })
                .unzip()
        };
        let artist_of = |id: &str| {
            exclude
                .iter()
                .position(|seen| seen == id)
                .and_then(|at| artists[at].clone())
        };
        let (asked, len, over) = {
            let choice = self.chosen();
            let machine = self.lock();
            let over = !machine.state.playing() && !machine.held;
            ((choice, machine.list), machine.state.len(), over)
        };
        // « Suivant » faster than the pick, or the title over before it: the
        // reserve plays at once (`flow.js#setQueueEndHook`), and the pick still
        // on its way is queued behind it.
        let flow = context.kind == "flow";
        if flow
            && over
            && (work.manual || self.lock().error.is_none())
            && let Some(reserve) = self.take_flow_reserve(context.id.as_deref(), work)
        {
            let now = self.now_ms();
            let effects = {
                let mut machine = self.lock();
                machine.queue_version += 1;
                machine.state.auto_extend(vec![reserve], now)
            };
            self.perform(effects, now, Some(work));
            return;
        }
        if work.refill == Some(asked) {
            // On its way: its answer reads whether the queue ran out meanwhile.
            return;
        }
        if work.dry == Some((asked.1, len)) && !over {
            return;
        }
        // The web's `nextBatch` (`Player.svelte`): a radio refills from its
        // seed, an artist from the artist's radio, a genre station from its
        // style, and ANY other list from the radio of the title that was
        // LAST when it first ran out — that seed then KEPT, so the
        // continuation never wanders a neighbour of a neighbour at a time.
        // Every refill is `POST /radio/next` (or `/radio/genre/next`) with
        // what this session heard through, skipped and queued: the station
        // follows the listener. It used to be the opening `GET` again,
        // filtered by the queue, so a station ran dry once its first draws
        // were all queued, and never heard a skip.
        let presses = self.core.flow_presses();
        let flow_body = if flow {
            self.core
                .flow_refill_body(context.id.as_deref(), &exclude, flow::FLOW_REFILL_N)
        } else {
            serde_json::Value::Null
        };
        let key = context_key(Some((context.kind.as_str(), context.id.as_deref())));
        let session = work.radio.for_key(&key);
        let seed = match radio_seed(&context) {
            _ if flow => None,
            Some(seed) => Some(seed),
            None => {
                if session.seed.is_none() {
                    session.seed = exclude.last().cloned().map(Seed::Track);
                }
                session.seed.clone()
            }
        };
        let (recent, skipped) = (session.heard.clone(), session.skipped.clone());
        let station = match &seed {
            Some(Seed::Artist(id)) => Some(("artist", id.clone(), None)),
            Some(Seed::Track(id)) => Some(("track", id.clone(), artist_of(id))),
            _ => None,
        }
        .map(|(kind, id, artist)| nz_api::RadioSeed {
            kind: kind.to_owned(),
            id,
            artist,
        });
        let heard = work.heard.clone();
        let core = Arc::clone(&self.core);
        work.refill = Some(asked);
        self.ask(
            api,
            asked.0,
            move |filler| {
                for (id, seconds) in &heard {
                    filler.heard(id, *seconds);
                }
                filler.exclude(exclude);
                Ok(match (seed, station) {
                    _ if flow => filler.flow(&core, &flow_body),
                    (Some(Seed::Genre(style)), _) => filler.genre_next(&style, &recent, &skipped),
                    (_, Some(station)) => filler.radio_next(&station, &recent, &skipped),
                    _ => Ok(Vec::new()),
                })
            },
            move |player, answer, work| player.refilled(asked, presses, &context, answer, work),
        );
    }

    /// The last title nears its end with nothing behind it (the pick failed, or
    /// answered nothing): one more try, once per title (`flow.js#tick`'s
    /// `late`), before the music would stop.
    fn last_try(&self, work: &mut Work) {
        if work.refill.is_some() || !self.core.network().is_online() {
            return;
        }
        let (row, context) = {
            let machine = self.lock();
            let state = &machine.state;
            let last = state.index() >= 0 && state.index() + 1 == state.len() as i64;
            let context = state.context().cloned().unwrap_or_else(|| Context::new(""));
            let podcast = state.current().is_some_and(|entry| entry.is_podcast());
            if !last || !state.playing() || !state.autoplay() || podcast || !context.wants_more() {
                return;
            }
            ((machine.list, state.index()), context)
        };
        if work.late == Some(row) || self.left_s().is_none_or(|left| left > flow::LAST_TRY_S) {
            return;
        }
        work.late = Some(row);
        self.need_more(context, work);
    }

    /// What [`Player::need_more`] asked for came back, `asked` naming the
    /// choice and the list it was for.
    fn refilled(
        &self,
        asked: (u64, u64),
        presses: u64,
        context: &Context,
        answer: Result<Vec<Entry>, String>,
        work: &mut Work,
    ) {
        if work.refill == Some(asked) {
            work.refill = None;
        }
        // Not a press: what it opens is neither a burst's nor a cut's.
        work.manual = false;
        let now = self.now_ms();
        // Another list plays, or the person emptied this one: its rows would
        // land behind music they were never meant for.
        let wanted =
            |machine: &Machine| asked == (self.chosen(), machine.list) && !machine.state.is_empty();
        if !wanted(&self.lock()) {
            return;
        }
        // The Flow's refill: the first title is queued, a second one is the new
        // reserve (`pickNext`); a refill that failed or answered nothing queues
        // the reserve instead, so the music goes on (`pickNext`'s catch,
        // `nextNow`).
        let answer = if context.kind == "flow" {
            match answer {
                Ok(mut rows) if !rows.is_empty() => {
                    // The reserve queued meanwhile may be one of them.
                    {
                        let machine = self.lock();
                        let queue = machine.state.queue();
                        rows.retain(|row| !queue.iter().any(|held| held.key() == row.key()));
                    }
                    let spare = (rows.len() > 1).then(|| rows.drain(1..).next()).flatten();
                    if let (Some(row), Some(sid)) = (spare, context.id.clone()) {
                        work.flow_reserve = Some((sid, row, presses));
                    }
                    Ok(rows)
                }
                other => match self.take_flow_reserve(context.id.as_deref(), work) {
                    Some(reserve) => Ok(vec![reserve]),
                    None => other,
                },
            }
        } else {
            answer
        };
        match answer {
            Ok(rows) if !rows.is_empty() => {
                let effects = {
                    let mut machine = self.lock();
                    if !wanted(&machine) {
                        return;
                    }
                    machine.queue_version += 1;
                    let len = machine.state.len();
                    let last = machine.state.index() + 1 >= len as i64;
                    // `NeedMore` is asked while titles are still to play, or as
                    // soon as the playing row is the LAST one — right after a
                    // « Pour toi » tap queued that one title.
                    // While it still plays, the station's rows are APPENDED and the
                    // playhead stays (`Player.svelte#ensureUpcoming` → `extend`);
                    // only a queue that already ran out moves on to them
                    // (`autoExtend`, the web's end-of-queue continuation). Answered
                    // with `auto_extend` every time, the tap jumped to the station's
                    // first row: the screen named David Guetta, the speaker played
                    // something else (v1.6.11, reported).
                    // Paused, it has not run out either: they come behind it.
                    if machine.state.playing() || machine.held || !last {
                        let (added, effects) = machine.state.extend(rows, now);
                        if added == 0 && context.kind != "flow" {
                            work.dry = Some((asked.1, len));
                        }
                        effects
                    } else {
                        machine.state.auto_extend(rows, now)
                    }
                };
                self.perform(effects, now, Some(work));
            }
            // A top-up that answered nothing is a station that ran out: the
            // queue stops instead of asking again on every row.
            Ok(_) => {
                tracing::debug!("no more rows for this context");
                if context.kind != "flow" {
                    work.dry = Some((asked.1, self.lock().state.len()));
                }
            }
            // Nothing the person can hear while a title plays: the next one, or
            // the end of the queue, asks again (`topup.js`).
            Err(cause) => {
                tracing::debug!(%cause, "the top-up failed");
                let over = {
                    let machine = self.lock();
                    !machine.state.playing() && !machine.held
                };
                if over {
                    self.publish_fault(cause);
                }
            }
        }
    }

    /// Asks the network what to play, OFF the worker: a pause, a seek, the next
    /// title or another tap never waits behind it. `then` runs back on the
    /// worker ([`Job::Answered`]), and only while `choice` is still the
    /// person's last one; the request itself is given up when it is not.
    fn ask<T: Send + 'static>(
        &self,
        api: Arc<nz_api::Api>,
        choice: u64,
        ask: impl FnOnce(&mut Filler) -> Result<T, String> + Send + 'static,
        then: impl FnOnce(&Player, T, &mut Work) + Send + 'static,
    ) {
        let latest = (self.choice.subscribe(), choice);
        let mut filler = Filler::new(api, self.runtime_handle(), self.opener.gone(), latest);
        let jobs = self.jobs.clone();
        self.runtime_handle().spawn_blocking(move || {
            let answer = ask(&mut filler);
            let _ = jobs.send(Job::Answered(
                choice,
                Box::new(move |player, work| match answer {
                    Ok(answer) => then(player, answer, work),
                    Err(cause) => player.publish_fault(cause),
                }),
            ));
        });
    }

    fn resolve_entity(&self, kind: String, id: String, shuffle: bool, choice: u64) {
        let Ok(api) = self.core.api() else {
            self.publish_fault("Hors ligne : impossible de charger cette liste".to_owned());
            return;
        };
        let top = kind == flow::PLAYLIST_TOP;
        let playlist = top || kind.trim().eq_ignore_ascii_case("playlist");
        let context = Context {
            kind: if top {
                "playlist".to_owned()
            } else {
                kind.clone()
            },
            id: Some(id.clone()),
            title: None,
        };
        let core = Arc::clone(&self.core);
        self.ask(
            api,
            choice,
            move |filler| match playlist {
                true => filler.playlist(&core, &id, shuffle || top),
                false => filler.entity(&kind, &id, shuffle),
            },
            move |player, answer, work| match answer {
                Fill::Rows(rows) | Fill::Playlist(rows, _) if rows.is_empty() => {
                    player.publish_fault("Cette liste est vide".to_owned());
                }
                Fill::Rows(rows) => {
                    let begin = if shuffle {
                        Begin::Shuffled
                    } else {
                        Begin::First
                    };
                    player.play_rows(rows, begin, context, choice, work);
                }
                Fill::Playlist(rows, left) => {
                    let begin = match left {
                        _ if shuffle => Begin::Shuffled,
                        Some(left) => Begin::Left(left),
                        None if top => Begin::Top,
                        None => Begin::First,
                    };
                    player.play_rows(rows, begin, context, choice, work);
                }
                Fill::Flow { style, from } => player.start_flow(&style, from, choice),
                Fill::Radio { kind, id } => player.start_radio(kind, id, choice),
            },
        );
    }

    fn start_radio(&self, kind: String, id: String, choice: u64) {
        let Ok(api) = self.core.api() else {
            self.publish_fault("Hors ligne : la radio ne peut pas démarrer".to_owned());
            return;
        };
        let (station, seed) = (kind.clone(), id.clone());
        self.ask(
            api,
            choice,
            move |filler| filler.radio(&station, &seed),
            move |player, rows, work| player.radio_answered(&kind, &id, rows, choice, work),
        );
    }

    fn radio_answered(
        &self,
        kind: &str,
        id: &str,
        mut rows: Vec<Entry>,
        choice: u64,
        work: &mut Work,
    ) {
        let context = Context {
            kind: "radio".to_owned(),
            id: Some(format!("{kind}:{id}")),
            title: None,
        };
        // « A radio starts with its own seed, then what sounds like it »
        // (`actions.js#startTrackRadio`). The station's answer need not
        // hold the seed, nor lead with it: played from its first row, a
        // « Lancer la radio » on David Guetta started somebody else.
        if kind == "track" && !rows.is_empty() {
            let is_seed = |row: &Entry| row.reference() == Some(id) || row.key() == id;
            let seed_in_rows = rows.iter().find(|row| is_seed(row)).cloned();
            rows.retain(|row| !is_seed(row));
            let now = self.now_ms();
            let mut machine = self.lock();
            if choice != self.chosen() {
                return;
            }
            if self.driver().is_none()
                && machine.state.current().and_then(|entry| entry.reference()) == Some(id)
            {
                // The seed is the title being heard: it goes on, and the
                // station replaces what was coming after it.
                machine.queue_version += 1;
                machine.list += 1;
                let mut effects = machine.state.replace_upcoming(rows, now);
                effects.extend(machine.state.set_context(Some(context), now));
                drop(machine);
                self.perform(effects, now, Some(work));
                return;
            }
            let queued = machine.state.queue().iter().find(|entry| is_seed(entry));
            let seed = queued.map(|entry| (**entry).clone()).or(seed_in_rows);
            drop(machine);
            rows.splice(0..0, seed);
        }
        if rows.is_empty() {
            self.publish_fault("Rien à proposer pour cette radio".to_owned());
            return;
        }
        self.play_rows(rows, Begin::First, context, choice, work);
    }

    /// [`Command::StartTrackRadio`]: the web's `startTrackRadio`. The seed being
    /// heard goes on and the station replaces what follows (the native
    /// « Radio » of the player, [`Player::start_radio`]); any other seed waits
    /// for the station, then plays first, the station behind it, minus the
    /// seed. An empty answer and a failure are said, never a silent tap.
    fn start_track_radio(&self, seed: Entry, choice: u64) {
        let Some(reference) = seed.reference().map(str::to_owned) else {
            return;
        };
        let current_is_seed = {
            let machine = self.lock();
            machine.state.current().and_then(|entry| entry.reference()) == Some(reference.as_str())
        };
        if current_is_seed {
            self.start_radio("track".to_owned(), reference, choice);
            return;
        }
        let Ok(api) = self.core.api() else {
            self.publish_fault("Hors ligne : la radio ne peut pas démarrer".to_owned());
            return;
        };
        let station = reference.clone();
        self.ask(
            api,
            choice,
            move |filler| filler.radio("track", &station),
            move |player, mut rows, work| {
                if rows.is_empty() {
                    player.publish_fault("Rien à proposer pour cette radio".to_owned());
                    return;
                }
                rows.retain(|row| {
                    row.reference() != Some(reference.as_str()) && row.key() != seed.key()
                });
                rows.insert(0, seed);
                let context = Context {
                    kind: "radio".to_owned(),
                    id: Some(format!("track:{reference}")),
                    title: None,
                };
                player.play_rows(rows, Begin::First, context, choice, work);
            },
        );
    }

    fn start_flow(&self, style: &Option<String>, from: Option<String>, choice: u64) {
        let Ok(api) = self.core.api() else {
            self.publish_fault("Hors ligne : le Flow ne peut pas démarrer".to_owned());
            return;
        };
        let presses = self.core.flow_presses();
        // The home's own start (`Core::start_flow`): a new session, so the
        // refill that follows reads the same notch, level and styles.
        let (session, body) = self.core.flow_start_body(style.as_deref(), from);
        let core = Arc::clone(&self.core);
        self.ask(
            api,
            choice,
            move |filler| filler.flow(&core, &body),
            move |player, mut rows, work| {
                if rows.is_empty() {
                    player.publish_fault("Rien à proposer pour l'instant".to_owned());
                    return;
                }
                // `flow.js#startFlow`: two queued, the third (when the start
                // asked for one) held as the reserve.
                let reserve = (rows.len() > flow::FLOW_QUEUED)
                    .then(|| rows.split_off(flow::FLOW_QUEUED))
                    .and_then(|rest| rest.into_iter().next());
                work.flow_reserve = reserve.map(|row| (session.sid.clone(), row, presses));
                let context = Context {
                    kind: "flow".to_owned(),
                    id: Some(session.sid),
                    title: None,
                };
                player.play_rows(rows, Begin::First, context, choice, work);
            },
        );
    }

    /// The Flow's reserve for session `sid`, taken (`flow.js`: `reserve = null`
    /// as it is queued). The player's own, from [`Player::start_flow`]; a Flow
    /// the HOME started (`Core::start_flow`, its cards played by the screen)
    /// keeps its reserve in the home's session, read when this holds none
    /// ([`Core::take_flow_reserve`]: taken once, by that session only).
    fn take_flow_reserve(&self, sid: Option<&str>, work: &mut Work) -> Option<Entry> {
        // Disliked since it was held (`flow.js` drops its reserve the same way).
        let wanted =
            |id: Option<&str>| id.is_none_or(|id| self.core.artist_disliked(&[id]) != Some(true));
        let presses = self.core.flow_presses();
        work.flow_reserve.take_if(|(_, _, asked)| *asked != presses);
        match &work.flow_reserve {
            Some((held, _, _)) if Some(held.as_str()) == sid => {
                return work
                    .flow_reserve
                    .take()
                    .map(|(_, row, _)| row)
                    .filter(|row| {
                        row.artist.as_ref().is_none_or(|artist| {
                            wanted(artist.id.as_deref()) && wanted(artist.deezer_id.as_deref())
                        })
                    });
            }
            _ => {}
        }
        let card = self
            .core
            .take_flow_reserve(sid?)
            .filter(|card| wanted(card.artist_refs.first().map(|credit| credit.id.as_str())))?;
        TrackRef {
            key: card.key,
            id: card.id,
            title: card.title,
            artists: card.artists,
            album: card.album,
            album_id: card.album_id,
            artist_id: card.artist_refs.first().map(|credit| credit.id.clone()),
            cover: card.cover,
            duration_s: card.duration_s,
            episode: false,
            liked: false,
            artist_refs: card.artist_refs,
            source: nz_player::is_other_source(&card.source).then_some(card.source),
            gain: card.gain,
        }
        .entry()
    }

    /// Drops the voices of the row (or queue) a command just left, and every
    /// event they could still send. With « Adoucir les changements manuels »
    /// on and something AUDIBLE, the voice playing fades out over the skip
    /// overlap and the row that opens next rises under it
    /// (`Player.svelte#startSkipCrossfade`) — it used to be cut dead whatever
    /// the setting, then silence until the stream opened. Otherwise it is cut,
    /// as before. `soften` is the setting, read under the caller's own lock
    /// (a transport command takes exactly one).
    fn drop_voices(&self, soften: bool) {
        self.stop_generation
            .store(self.engine.max_generation(), Ordering::SeqCst);
        if soften && self.engine.is_playing() {
            self.engine.fade_out_current();
        } else {
            self.engine.stop_current();
        }
    }

    /// « Adoucir les changements manuels » is on (and heard: it needs the
    /// crossfade's own switch, as on the web).
    fn softens(&self) -> bool {
        let machine = self.lock();
        machine.audio.crossfade_s > 0.0 && machine.audio.skip_fade_s > 0.0
    }

    /// The rows a start answered become the queue, played from the first, or
    /// shuffled by the player (`stores.js#shufflePlay`). Nothing at all when
    /// the person chose something else since: checked under the lock their tap
    /// takes, so its queue is never replaced behind it. After a pause, the queue
    /// is there and stays paused ([`Machine::held`]).
    fn play_rows(
        &self,
        rows: Vec<Entry>,
        begin: Begin,
        context: Context,
        choice: u64,
        work: &mut Work,
    ) {
        let shuffle = matches!(begin, Begin::Shuffled);
        let (start, at, left) = match begin {
            Begin::First | Begin::Shuffled => (0, None, None),
            Begin::Top => (0, Some(0.0), None),
            Begin::Left(left) => (left.index as usize, Some(f64::from(left.at_s)), Some(left)),
        };
        let list = context.id.clone().unwrap_or_default();
        if let Some(driver) = self.driver() {
            if choice != self.chosen() {
                return;
            }
            driver(Errand::Send(if shuffle {
                nz_player::Command::shuffle_play(rows, Some(context))
            } else {
                play_queue_for(rows, start, at, Some(context))
            }));
            if let Some(left) = left {
                self.core.playlist_resumed(&list, &left.title);
            }
            return;
        }
        let now = self.now_ms();
        let (effects, generation) = {
            let mut machine = self.lock();
            if choice != self.chosen() {
                return;
            }
            machine.queue_version += 1;
            machine.list += 1;
            machine.bump();
            let command = if shuffle {
                nz_player::Command::shuffle_play(rows, Some(context))
            } else {
                nz_player::Command::play_queue_at(rows, start, at, Some(context))
            };
            // A load still queued for the rows just replaced is stale.
            let mut effects = machine.state.apply(command, now);
            if machine.held {
                effects = Self::kept_paused(&mut machine, effects, now);
            }
            (effects, bump(&self.load_gen))
        };
        // The queue just changed under whatever voice was playing: drop it
        // BEFORE the new rows open, or its end/its preloaded neighbour start is
        // read against the new queue and advances it (measured: five rows eaten
        // in 0.2 s when a restored queue was replaced by a playlist).
        self.drop_voices(self.softens());
        let effects = self.unless_superseded(effects, generation);
        self.perform(effects, now, Some(work));
        if let Some(left) = left {
            self.core.playlist_resumed(&list, &left.title);
        }
    }

    /// One of the engine's own events: the gapless handover, a seek landing, a
    /// failure and a finished body are read here.
    fn engine_event(&self, event: EngineEvent, work: &mut Work) {
        let now = self.now_ms();
        match event {
            EngineEvent::Started {
                id,
                position_s,
                duration_s,
                generation,
            } => {
                if generation <= self.stop_generation.load(Ordering::SeqCst) {
                    tracing::debug!(
                        id = %id,
                        generation,
                        floor = self.stop_generation.load(Ordering::SeqCst),
                        "a start from a voice a stop already dropped"
                    );
                    return;
                }
                // The rest behind a head took over, in the buffer the head
                // ended in: the same row, going on — not a restart, not a new
                // first sound (`startHeadHandover`'s swap).
                if self.engine.is_head_rest(generation) {
                    *self.lock_head() = None;
                    self.heads_handed_over.fetch_add(1, Ordering::SeqCst);
                    self.playing.store(true, Ordering::SeqCst);
                    {
                        let mut machine = self.lock();
                        if machine.presses_waiting > 0 {
                            return;
                        }
                        self.target.store(NO_TARGET, Ordering::SeqCst);
                        machine.state.set_position(position_s);
                        machine.bump();
                    }
                    tracing::debug!(id = %id, position_s, "head handed over to the stream");
                    self.ensure_preload(work);
                    if work.quality_due {
                        self.follow_quality(work);
                    }
                    self.emit_change();
                    return;
                }
                // The engine opened the row without its head after all (the
                // head did not decode): nothing is waiting for a hand-over.
                if self.lock_head().as_ref().is_some_and(|head| head.id == id)
                    && self.engine.head_voice(generation).is_none()
                {
                    *self.lock_head() = None;
                }
                self.on_started(&id, position_s, duration_s, now, work);
                if work.quality_due {
                    self.follow_quality(work);
                }
            }
            EngineEvent::Ended { id, generation } => {
                if generation <= self.stop_generation.load(Ordering::SeqCst) {
                    tracing::debug!(
                        id = %id,
                        generation,
                        floor = self.stop_generation.load(Ordering::SeqCst),
                        "an end from a voice a stop already dropped"
                    );
                    return;
                }
                // The end belongs to the row the MACHINE names. A voice from a
                // queue the person just replaced (or one a seek superseded) can
                // finish after it: advancing on it skipped the new queue's first
                // titles (measured: five rows consumed in 0.2 s on a fresh
                // `PlayQueue`, `listened=0` on each).
                //
                // Nor does it advance over a load still pending: that row (this
                // one restarted, or sought in) has a voice of its own coming.
                {
                    let mut machine = self.lock();
                    let current = machine.state.current().and_then(|entry| entry.reference());
                    if current != Some(id.as_str()) || machine.pending_load.is_some() {
                        tracing::debug!(id = %id, "an end for a row the machine no longer names");
                        return;
                    }
                    if machine.outdated(&id) {
                        return;
                    }
                }
                // The HEAD ran out with no rest queued behind it (it did not
                // open in time): not the end of the track — it goes on from
                // where the head stops, through `?start=` (`finishHead`).
                if let Some(head) = self.engine.head_voice(generation)
                    && head.id == id
                {
                    *self.lock_head() = None;
                    self.stop_generation
                        .store(self.engine.max_generation(), Ordering::SeqCst);
                    {
                        let mut machine = self.lock();
                        // A press since the check above opens its own row.
                        if machine.outdated(&id) {
                            return;
                        }
                        machine.pending_load = Some(id.clone());
                        machine.pending_start = head.at_s;
                        machine.state.set_position(head.at_s);
                        machine.bump();
                        self.target.store(head.at_s.to_bits(), Ordering::SeqCst);
                    }
                    tracing::debug!(id = %id, at = head.at_s, "head kept to its end: the stream goes on from it");
                    self.engine.load_from(&id, head.quality, head.at_s);
                    return;
                }
                self.playing.store(false, Ordering::SeqCst);
                let over = {
                    let machine = self.lock();
                    // `repeat=one` restarts it: not over.
                    (machine.state.repeat() != Repeat::One)
                        .then(|| machine.state.current().cloned())
                        .flatten()
                };
                self.episode_over(over.as_ref(), now, work);
                let effects = {
                    let mut machine = self.lock();
                    if machine.outdated(&id) {
                        return;
                    }
                    Self::end_for_sleep(&mut machine, now)
                        .unwrap_or_else(|| machine.state.track_ended(now))
                };
                self.perform(effects, now, Some(work));
            }
            EngineEvent::Underrun { .. } => {}
            EngineEvent::SeekDeferred { .. } => {
                // The plan is doing its job (the server cannot answer yet): this
                // is a REBUFFER, the counter bridge 12 exists to tell apart from
                // an underrun — the source starved, the mixer did not. Published
                // on the core too, so `Assistance`'s report carries it without a
                // player handle.
                self.rebuffers.fetch_add(1, Ordering::SeqCst);
                self.core.note_rebuffer();
            }
            EngineEvent::Seeked { position_s } => {
                // NOT the end of the wait: the voice is built, not yet heard,
                // and the clock still counts the old one until `Started`.
                let given_up = self.engine.seek_given_up();
                let moved_on = {
                    let mut machine = self.lock();
                    if machine.presses_waiting > 0 {
                        return;
                    }
                    let pending = machine.pending_load.clone().filter(|_| given_up);
                    if pending.is_some() {
                        // The server could not answer it: the title goes on
                        // where it is heard, and no `Started` will come.
                        machine.pending_load = None;
                        machine.retrying = false;
                        self.target.store(NO_TARGET, Ordering::SeqCst);
                    }
                    let heard = self.engine.current_id();
                    match pending {
                        // The next title took over while the seek was chased.
                        Some(row) if heard.as_deref() != Some(row.as_str()) => heard,
                        _ => {
                            machine.state.set_position(position_s);
                            machine.bump();
                            None
                        }
                    }
                };
                if given_up && let Some(id) = self.engine.current_id() {
                    let _ = self.opener.failures().take(&id);
                }
                if let Some(id) = moved_on {
                    self.on_started(&id, position_s, None, now, work);
                }
            }
            EngineEvent::Error { id, message } => {
                let cause = id
                    .as_deref()
                    .and_then(|id| self.opener.failures().take(id))
                    .or(Some(nz_audio::SourceError::Message(message)));
                self.on_error(id, cause, now, work);
            }
            EngineEvent::OutputChanged { .. } => {}
            EngineEvent::StreamComplete {
                id,
                quality,
                path,
                bytes,
            } => {
                // A finished body is a complete track: publish it into the play
                // cache so a replay reads it from disk (`lib/playcache.js`).
                let heard = self.engine.current_id().as_deref() == Some(id.as_str());
                // A shared title is not the person's to keep: its finished
                // spool answers this row's own seeks (as the page's buffered
                // bytes do) and is swept at the next start, never published.
                if public::mid_of(&id).is_none() {
                    publish_spool(self.core.cache(), &id, api_quality(quality), &path, bytes);
                }
                // The PRELOADED next row completes too: only the row being heard
                // owns the progress bar's buffered mark.
                if heard {
                    self.buffered.store(
                        f64::from_bits(self.duration.load(Ordering::SeqCst)).to_bits(),
                        Ordering::SeqCst,
                    );
                }
                tracing::debug!(path = %path.display(), bytes, "track cached");
            }
        }
    }

    /// A voice began: either the row the machine already names (the load that
    /// was asked for, or a `repeat=one` restart), or the NEXT row the engine took
    /// over from gaplessly — which advances the machine at the START of the
    /// handover, so the bar and the notification name the track being heard
    /// (`Player.svelte#adoptIncoming`).
    fn on_started(
        &self,
        id: &str,
        position_s: f64,
        duration_s: Option<f64>,
        now: u64,
        work: &mut Work,
    ) {
        // A row that plays may have its copy forgotten again some other day.
        work.forgot.remove(id);
        if work.sounded.back().map(String::as_str) != Some(id) {
            work.sounded.push_back(id.to_owned());
            if work.sounded.len() > SOUNDED_MAX {
                work.sounded.pop_front();
            }
        }
        let engine_current = self.engine.current_id();
        // Read and applied under ONE lock: a press between the two would be
        // moved on from as if the engine had answered it.
        let (entry, was_current, advance, over) = {
            let mut machine = self.lock();
            if machine.outdated(id) {
                tracing::debug!(id = %id, "a start from before the press on its way");
                return;
            }
            let is_current =
                machine.state.current().and_then(|entry| entry.reference()) == Some(id);
            let is_next = machine
                .state
                .next_entry()
                .and_then(|entry| entry.reference())
                == Some(id);
            // The NEXT row's voice is a gapless handover only while no load is
            // outstanding (with one, the machine waits for that row's own start,
            // and this is the late announcement of a voice a skip promoted
            // before a Previous moved the queue back) and when the ENGINE plays
            // it (a stale seek's voice may start after a jump).
            let handover = !is_current
                && is_next
                && machine.pending_load.is_none()
                && engine_current.as_deref() == Some(id);
            if !is_current && !handover {
                // A voice of a queue, or of a row, already left. The pending load
                // is left alone, or the row it names would look restarted.
                tracing::debug!(
                    id = %id,
                    engine = ?engine_current,
                    "a start for a row the machine does not name"
                );
                return;
            }
            let over = (!is_current).then(|| machine.state.current().cloned());
            let entry = if is_current {
                machine.state.current().cloned()
            } else {
                machine.state.next_entry().cloned()
            };
            let asked = machine.pending_load.take().as_deref() == Some(id);
            if is_current {
                machine.state.set_position(position_s);
                machine.faults.started();
                machine.error = None;
                machine.fault = None;
                machine.retrying = false;
                machine.bump();
            }
            self.target.store(NO_TARGET, Ordering::SeqCst);
            // The same row started again without us asking: `repeat=one`, or the
            // same title twice in a row. Any other queue never advances on a
            // start of the row it already names.
            let again = is_current && !asked && (is_next || machine.state.repeat() == Repeat::One);
            let advance = if again {
                Some(machine.state.track_ended(now))
            } else if handover {
                // The row stops at once when « fin du titre » is armed (its voice
                // was queued before the timer was set and the drop raced it).
                Some(
                    Self::end_for_sleep(&mut machine, now)
                        .unwrap_or_else(|| machine.state.track_ended(now)),
                )
            } else {
                None
            };
            (entry, is_current, advance, over.flatten())
        };
        self.episode_over(over.as_ref(), now, work);
        if let Some(duration) = duration_s {
            self.duration.store(duration.to_bits(), Ordering::SeqCst);
        }
        self.first_audible_ns
            .store(now.saturating_mul(1_000_000), Ordering::SeqCst);
        self.playing.store(true, Ordering::SeqCst);
        work.episode = entry.clone().filter(Entry::is_podcast);
        // The row is heard: a listen waiting for the link may go.
        self.listens.sounded();
        // « Écoutés récemment »: the row whose voice began (`home/recent.rs`).
        if let Some(entry) = entry.filter(|entry| !public::is_public(entry)) {
            self.core.note_recent(&entry);
        }
        match advance {
            Some(effects) => {
                self.perform_advance(effects, id, now, work);
                if !was_current {
                    // A gapless handover is the new row's start too (`onEnded` →
                    // `loadTrack`, whose ladder reaches the extra rung).
                    self.extra_rung(work);
                }
            }
            None => {
                // The audio is under way: the extra rung's bounds, then the
                // next row's voice (when it is due).
                self.extra_rung(work);
                self.ensure_preload(work);
            }
        }
        self.emit_change();
    }

    /// Carries out an advance the ENGINE made: the `Load` for the row it is
    /// already playing is skipped (a reload would restart it), every other
    /// effect happens as usual.
    fn perform_advance(&self, effects: Vec<Effect>, started: &str, now: u64, work: &mut Work) {
        let mut rest = Vec::new();
        for effect in effects {
            match effect {
                Effect::Load { entry, .. } if entry.reference() == Some(started) => {
                    let mut machine = self.lock();
                    machine.state.set_position(0.0);
                    machine.faults.started();
                    machine.error = None;
                    machine.retrying = false;
                    machine.bump();
                }
                other => rest.push(other),
            }
        }
        self.perform(rest, now, Some(work));
    }

    fn on_error(
        &self,
        id: Option<String>,
        cause: Option<nz_audio::SourceError>,
        now: u64,
        work: &mut Work,
    ) {
        let Some(id) = id else {
            // A failure with no row (the output device): a cause, never a skip.
            self.publish_fault(Faults::cause_text(cause.as_ref()));
            return;
        };
        // Is this row still the one the MACHINE names? The engine's own
        // `current_id` is empty for a row that never opened (a 404, a dead
        // link), which is exactly the failure the policy must act on.
        //
        // `target` stays: a row that did not open is still where it was asked,
        // not where the voice before it stopped (the bar, the retry).
        let still_current = {
            let mut machine = self.lock();
            !machine.outdated(&id)
                && machine.state.current().and_then(|entry| entry.reference()) == Some(id.as_str())
        };
        if !still_current {
            // A late failure for a row that is no longer current: the person's
            // own click, not a verdict (`decode::fail`'s rule).
            tracing::debug!(id = %id, "a failure for a row that is no longer playing");
            return;
        }
        // Before any retry: what it asks takes the voice's position away.
        self.episode_left(now, work);
        if public::mid_of(&id).is_some() {
            self.public_stall(&id, cause.as_ref(), now, work);
            return;
        }
        // A copy in the PLAY CACHE that cannot be read (a file cut by a full
        // disk, an older build's bytes) would be read again by every retry and
        // every later play: the row skipped for ever while the server had it.
        // The copy is forgotten and the row is asked of the network at once;
        // a second failure finds no copy and meets the policy below. Never a
        // download: that is the person's, and it stays.
        // ONCE per row: a body that cannot be decoded is read whole by the
        // probe and published again at its end, so "forget and ask again" with
        // no bound re-downloaded it for ever, silently (measured: 16 requests in
        // 8 s for a WebM title, the screen PLAYING over silence).
        // A CUT is the same story: a generated body (no length to count
        // against) that stopped early was published into the play cache as
        // the whole title, and every retry — every later play — read the cut
        // copy and failed at the same second (measured: two retries, both at
        // 1.69 s of a 45 s title).
        if (!Faults::retryable(cause.as_ref()) || Faults::cut(cause.as_ref()))
            && work.forgot.insert(id.clone())
            && self.forget_cached(&id)
        {
            tracing::info!(id = %id, "unreadable play-cache copy forgotten, asking the network");
            {
                let mut machine = self.lock();
                if machine.pending_load.as_deref() == Some(id.as_str()) {
                    machine.pending_load = None;
                }
            }
            work.retry_at = Some(now);
            work.retrying = Some(id);
            return;
        }
        if self.wait_for_link(&id, cause.as_ref(), now, work) {
            return;
        }
        // A CUT voice (it ran out long before its duration) retried at the
        // same spot and cut there AGAIN: the audio really ends here — the
        // catalogue's duration is what was wrong. That is the title's end, so
        // the queue goes on as it would have, without three retries and a pause.
        if let Some(nz_audio::SourceError::Message(message)) = cause.as_ref()
            && message.contains(fault::CUT_SENTENCE)
        {
            let position = self.playhead().map_or(0.0, |playhead| playhead.at);
            let again = work
                .cut_at
                .as_ref()
                .is_some_and(|(row, at)| row == &id && (position - at).abs() < 2.0);
            if again {
                tracing::info!(id = %id, position, "cut again at the same spot: the audio ends here");
                work.cut_at = None;
                self.playing.store(false, Ordering::SeqCst);
                let effects = {
                    let mut machine = self.lock();
                    if machine.outdated(&id) {
                        return;
                    }
                    machine.state.track_ended(now)
                };
                self.perform(effects, now, Some(work));
                return;
            }
            work.cut_at = Some((id.clone(), position));
        }
        let resolver =
            cause.unwrap_or_else(|| nz_audio::SourceError::Message("Titre illisible".to_owned()));
        self.opener.failures().record(&id, resolver.clone());
        let (has_next, repeat_one) = {
            let machine = self.lock();
            let index = machine.state.index();
            (
                index + 1 < machine.state.len() as i64,
                machine.state.repeat() == Repeat::One,
            )
        };
        // The row's voice never opened, or a retry would collapse into it.
        self.forget_pending(&id);
        let action = {
            let mut machine = self.lock();
            match machine.faults.failed(Some(&resolver), has_next, repeat_one) {
                // Nobody asked for sound (a queue restored with no link): the
                // place the person left is kept, not walked to the last row.
                fault::Action::Skip if !machine.state.playing() => fault::Action::Stall,
                action => action,
            }
        };
        let text = Faults::cause_text(Some(&resolver));
        // Ask the server what really happened, once: a dead title must not cost
        // the whole ladder (`Player.svelte#recoverPlayback`), and one passed at
        // once (a 404, a body nobody decodes) is dead only if the server says so.
        self.probe_once(&id, &resolver, work);
        match action {
            fault::Action::Retry(delay) => {
                {
                    let mut machine = self.lock();
                    machine.error = Some(text);
                    machine.bump();
                }
                work.retry_at = Some(now.saturating_add(delay.as_millis() as u64));
                work.retrying = Some(id);
                self.lock().retrying = true;
                self.emit_change();
            }
            fault::Action::Skip => {
                let text = Faults::skip_text(Some(&resolver));
                self.publish_fault(text.clone());
                let effects = {
                    let mut machine = self.lock();
                    if machine.outdated(&id) {
                        return;
                    }
                    machine.fault = Some(text);
                    machine.queue_version += 1;
                    machine.state.apply(nz_player::Command::next(), now)
                };
                self.perform_advance(effects, &id, now, work);
            }
            fault::Action::Stall => self.stall(&id, text, now, work),
        }
    }

    /// The row stops, paused where it was, and says why.
    fn stall(&self, id: &str, text: String, now: u64, work: &mut Work) {
        self.publish_fault(text.clone());
        // The retries are over: nothing is in flight any more. Left `true`, the
        // paused row read as BUFFERING for ever — the endless "chargement" of
        // v1.6.10 (reported, reproduced against a real server answering
        // `X-NS-Error`).
        work.retry_at = None;
        work.retrying = None;
        let effects = {
            let mut machine = self.lock();
            if machine.outdated(id) {
                return;
            }
            machine.retrying = false;
            machine.error = Some(text.clone());
            machine.fault = Some(text);
            machine.state.apply(nz_player::Command::pause(), now)
        };
        self.perform(effects, now, Some(work));
    }

    /// The phone has no link at all (a tunnel) and the music was playing: the
    /// row waits, its cause said, and goes on by itself where it was when the
    /// link is back (`Player.svelte#recoverPlayback`'s `netWaiting`) — the
    /// ladder ended in a pause 17 s into the tunnel. Not a title just tapped,
    /// that never sounded: the person is looking at it, it answers at once.
    fn wait_for_link(
        &self,
        id: &str,
        cause: Option<&nz_audio::SourceError>,
        now: u64,
        work: &mut Work,
    ) -> bool {
        let tapped = work
            .last_manual_open
            .as_ref()
            .is_some_and(|(row, _)| row == id)
            && !work.sounded.iter().any(|row| row == id);
        if tapped || !Faults::retryable(cause) || self.core.network().is_online() {
            return false;
        }
        self.forget_pending(id);
        {
            let mut machine = self.lock();
            if !machine.state.playing() {
                return false;
            }
            machine.error = Some(Faults::cause_text(cause));
            machine.retrying = true;
            machine.bump();
        }
        work.retry_at = None;
        work.retrying = None;
        work.cut_at = None;
        work.waiting = Some((id.to_owned(), now.saturating_add(LINK_WAIT_MS)));
        self.emit_change();
        true
    }

    /// [`Player::wait_for_link`], on every tick.
    fn link_awaited(&self, now: u64, work: &mut Work) {
        let Some((id, until)) = work.waiting.clone() else {
            return;
        };
        let (here, playing) = {
            let machine = self.lock();
            if machine.presses_waiting > 0 {
                return;
            }
            let current = machine.state.current().and_then(|entry| entry.reference());
            (current == Some(id.as_str()), machine.state.playing())
        };
        if !here {
            work.waiting = None;
        } else if !playing {
            // Paused meanwhile: opened again by the press on play.
            work.waiting = None;
            work.parked = Some(id);
            self.lock().retrying = false;
        } else if self.core.network().is_online() {
            work.waiting = None;
            self.lock().faults.reloaded();
            self.retry_current(now, work);
            self.emit_change();
        } else if now >= until {
            work.waiting = None;
            let text = Faults::cause_text(Some(&nz_audio::SourceError::Offline));
            self.stall(&id, text, now, work);
            self.emit_change();
        }
    }

    /// A shared title failed: the page's behaviour (`SharedPlaylist.svelte`'s
    /// `onAudioError`), not the library's fault policy. The title stops where
    /// it was, the cause is said in the page's words with « Réessayer » when
    /// a retry can help, and nothing else is asked — no retry ladder, no
    /// skip, no probe (the library's routes are not this link's).
    fn public_stall(
        &self,
        id: &str,
        cause: Option<&nz_audio::SourceError>,
        now: u64,
        work: &mut Work,
    ) {
        let failure = {
            let mut slot = public::write(&self.public);
            let failure = slot
                .as_mut()
                .and_then(|public| public.failure.clone())
                .unwrap_or_else(|| match cause {
                    // The opener's own refusal, already worded; else the link.
                    Some(nz_audio::SourceError::Offline) => public::failure_text(0, None),
                    _ => public::failure_text(500, None),
                });
            if let Some(public) = slot.as_mut() {
                public.failure = Some(failure.clone());
            }
            failure
        };
        tracing::debug!(id = %id, retry = failure.retry, "a shared title stopped");
        work.retry_at = None;
        work.retrying = None;
        self.publish_fault(failure.text.clone());
        let effects = {
            let mut machine = self.lock();
            if machine.pending_load.as_deref() == Some(id) {
                machine.pending_load = None;
            }
            machine.retrying = false;
            machine.error = Some(failure.text.clone());
            machine.fault = Some(failure.text);
            machine.bump();
            machine.state.apply(nz_player::Command::pause(), now)
        };
        self.perform(effects, now, Some(work));
        self.emit_change();
    }

    /// The housekeeping tick: the sleep timer, an episode's position, a link
    /// that came back, a promised retry, the queue's own write.
    fn tick(&self, now: u64, work: &mut Work) {
        let expired = {
            let mut machine = self.lock();
            match machine.sleep {
                Some(sleep) if sleep.expired(now) => {
                    machine.sleep = None;
                    machine.rearm = Some(Rearm::after(sleep, now));
                    machine.bump();
                    true
                }
                _ => false,
            }
        };
        if expired {
            let effects = {
                let mut machine = self.lock();
                machine.held = true;
                machine.state.apply(nz_player::Command::pause(), now)
            };
            self.perform(effects, now, Some(work));
            // The engine pauses BEFORE the level goes back to the person's:
            // the other way round, the end of the fade was a burst at full
            // volume until the pause landed.
            self.transport_now();
            self.apply_volume();
            self.emit_change();
        } else if self.fading() {
            // The last 15 s: the squared ramp reaches the engine on every fine
            // tick (`FADE_TICK`, 150 steps), on top of the person's volume.
            self.apply_volume();
        }
        self.link_awaited(now, work);
        self.last_try(work);
        if let Some(at) = work.retry_at
            && now >= at
        {
            work.retry_at = None;
            let still = {
                let machine = self.lock();
                machine.presses_waiting == 0
                    && machine.state.current().and_then(|entry| entry.reference())
                        == work.retrying.as_deref()
            };
            if still {
                self.retry_current(now, work);
            }
        }
        if let Some((at, id)) = work.archive_at.clone()
            && now >= at
        {
            work.archive_at = None;
            self.archive_next(&id);
        }
        self.preload_when_due(work);
        // An episode's position while it plays (a pause and a quit write it
        // through their own paths). The app leaving the foreground is the
        // web's `pagehide` (`Player.svelte#onPageHide` →
        // `savePodcastProgress(true)`): the last moment Android surely runs
        // this process, so the position goes out at once, whatever the 15 s
        // throttle says.
        let foreground = self.core.is_foreground();
        let left = work.foreground && !foreground;
        work.foreground = foreground;
        self.report_progress(now, work, left);
        // A link that came back: the positions the phone could not send.
        if self.core.network().is_online() {
            work.reports.flush_pending();
        }
        if now.saturating_sub(work.persist_at) >= PERSIST_EVERY_MS {
            self.persist_when(work, true);
            work.levels.keep(&self.core.cache().kv());
            self.persist_checks.fetch_add(1, Ordering::SeqCst);
        }
    }

    /// Forgets every play-cache copy of a row; `true` when there was one.
    /// `GET /api/track/<id>/probe`, once per row (`Player.svelte#probeCurrent`):
    /// the first time a row fails, the server is
    /// asked whether the title is dead or the moment was bad. A row passed at
    /// once is asked about too, for the lists ([`Player::probed`]). Asked off the
    /// worker (the ladder keeps its clock); the answer comes back as
    /// [`Job::Probed`]. Not asked — as on the web — offline, for a podcast,
    /// for a copy on this device (`curIsBlob`), and not when the stream already
    /// carried the server's own refusal code: the probe's `cause` IS that
    /// `X-NS-Error`, which the web asks for only because `<audio>` cannot read
    /// it.
    fn probe_once(&self, id: &str, cause: &nz_audio::SourceError, work: &mut Work) {
        if work.probed.as_deref() == Some(id)
            || fault::refused(Some(cause))
            || public::mid_of(id).is_some()
        {
            return;
        }
        let podcast = {
            let machine = self.lock();
            machine
                .state
                .current()
                .is_some_and(|entry| entry.is_podcast())
        };
        if podcast
            || !self.core.network().is_online()
            || source::downloaded(&self.core, id).is_some()
        {
            return;
        }
        let Ok(api) = self.core.api() else {
            return;
        };
        work.probed = Some(id.to_owned());
        let jobs = self.jobs.clone();
        let id = id.to_owned();
        self.runtime_handle().spawn(async move {
            // Could not ask (offline, a 5xx): the recovery carries on as
            // before, and this row is not asked again.
            if let Ok(probe) = api.probe_track(&id).await {
                let _ = jobs.send(Job::Probed(id, probe));
            }
        });
    }

    /// The probe answered: a verdict ends the row now (no more retries), a
    /// refusal code is handed to the policy as the stream would have carried
    /// it, anything else leaves the recovery running (`fault::probe_cause`).
    fn probed(&self, id: String, probe: nz_model::TrackProbe, now: u64, work: &mut Work) {
        let (key, current) = {
            let machine = self.lock();
            let named = |entry: &Entry| entry.reference() == Some(id.as_str());
            let row = machine.state.queue().iter().find(|entry| named(entry));
            (
                row.map_or_else(|| id.clone(), |entry| entry.key().to_owned()),
                machine.state.current().is_some_and(named),
            )
        };
        if !probe.available {
            // Said even of a row already passed: the web, which retries, is
            // still on it; here a 404 costs no wait.
            if self.core.lists().mark_unavailable(&key, &id) > 0 {
                self.core.announce(vec![key]);
            }
        }
        if !current {
            // We already moved on (`curId !== id`).
            return;
        }
        let Some(cause) = fault::probe_cause(&probe) else {
            return;
        };
        tracing::info!(id = %id, cause = %cause, "probe: the server's answer ends the recovery");
        work.retry_at = None;
        work.retrying = None;
        self.lock().retrying = false;
        // A verdict, not an unreadable copy: no « forget it and ask again ».
        work.forgot.insert(id.clone());
        self.on_error(Some(id), Some(cause), now, work);
    }

    /// Arms `POST /api/download {ids:[next], why:"prefetch"}` for the row after
    /// the playing one (`Player.svelte`'s archive timer): once per next row,
    /// [`ARCHIVE_DELAY_MS`] after it became next, only online and only when the
    /// title is not already on this device. Cheap: compares one reference
    /// unless the next row changed.
    fn arm_archive(&self, work: &mut Work) {
        let next = {
            let machine = self.lock();
            machine
                .state
                .next_entry()
                .filter(|entry| !entry.is_podcast() && !public::is_public(entry))
                .and_then(|entry| entry.reference().map(str::to_owned))
        };
        let Some(next) = next else {
            return;
        };
        if work.archive_for.as_deref() == Some(next.as_str()) || !self.core.network().is_online() {
            // Offline: nothing is armed, so the link coming back arms it.
            return;
        }
        work.archive_for = Some(next.clone());
        // A title on this device plays from it: the server has nothing to do.
        work.archive_at = source::downloaded(&self.core, &next)
            .is_none()
            .then(|| (self.now_ms().saturating_add(ARCHIVE_DELAY_MS), next));
    }

    /// The archive timer fired: still the next row, still online → ONE request,
    /// fire and forget (a failure costs nothing: playback archives anyway).
    fn archive_next(&self, id: &str) {
        let still_next = {
            let machine = self.lock();
            machine
                .state
                .next_entry()
                .and_then(|entry| entry.reference())
                .is_some_and(|reference| reference == id)
        };
        if !still_next || !self.core.network().is_online() {
            return;
        }
        let Ok(api) = self.core.api() else {
            return;
        };
        let id = id.to_owned();
        self.runtime_handle().spawn(async move {
            // The track about to be needed: ahead of the bulk archiving, behind
            // nothing (`why: "prefetch"`, `workload.priority_from_name`).
            let _ = api.download([id], "prefetch").await;
        });
    }

    fn forget_cached(&self, id: &str) -> bool {
        let track = nz_model::TrackId::new(id);
        let play_cache = self.core.cache().play_cache();
        let mut forgot = false;
        for quality in [
            nz_api::Quality::Flac,
            nz_api::Quality::Opus320,
            nz_api::Quality::Opus256,
            nz_api::Quality::Opus192,
            nz_api::Quality::Opus128,
            nz_api::Quality::Opus64,
        ] {
            if play_cache.contains(&track, quality) {
                forgot |= play_cache.forget(&track, quality).unwrap_or(false);
            }
        }
        forgot
    }

    fn retry_current(&self, now: u64, work: &mut Work) {
        if let Some(Playhead { entry, at, .. }) = self.playhead() {
            // A retry reopens the row as the person left it: paused while it
            // was in flight, it stays paused (autoplay used to restart the
            // audio under a "Paused" transport).
            let playing = self.lock().state.playing();
            self.load(&entry, playing, at, now, Some(work));
        }
    }

    /// An episode's position: every 15 s while it plays, on a pause, at a track
    /// change and at quit (`savePodcastProgress`).
    fn report_progress(&self, now: u64, work: &mut Work, force: bool) {
        let Some(Playhead { entry, at, heard }) = self.playhead() else {
            return;
        };
        if !entry.is_podcast() {
            return;
        }
        let meant = self.lock().state.playing();
        let Some(reference) = entry.reference().map(str::to_owned) else {
            return;
        };
        work.reports.follow(&reference, meant);
        // Not heard yet: the position kept is the person's last one, and where
        // this opens says nothing new.
        if !heard {
            return;
        }
        let playing = self.playing.load(Ordering::SeqCst);
        if !force && (!playing || now.saturating_sub(work.progress_at) < listen::SYNC_EVERY_MS) {
            return;
        }
        work.progress_at = now;
        let duration = f64::from(entry.duration);
        // A clip shorter than the done tail would be "finished" at its first
        // second: only a real episode length can be near its end.
        let finished = duration > listen::DONE_TAIL_S && at >= duration - listen::DONE_TAIL_S;
        work.reports.for_listener(|reports| {
            if finished {
                reports.podcast_finished(&reference, duration, now);
            } else {
                reports.podcast_position(&reference, at, duration, now);
            }
        });
    }

    /// The episode is left in the middle, or stopped on an error: where it was,
    /// and nothing when its own voice has no position (it ended).
    fn episode_left(&self, now: u64, work: &mut Work) {
        let Some(entry) = &work.episode else {
            return;
        };
        let Some(reference) = entry.reference() else {
            return;
        };
        let Some(at) = self.engine.position_of(reference) else {
            return;
        };
        work.reports.follow(reference, false);
        work.reports.for_listener(|reports| {
            reports.podcast_left(reference, at, f64::from(entry.duration), now);
        });
    }

    /// An episode played to its end, whatever its listed length
    /// (`Player.svelte#onEnded` → `markEpisodeFinished`).
    fn episode_over(&self, entry: Option<&Entry>, now: u64, work: &mut Work) {
        let Some(entry) = entry.filter(|entry| entry.is_podcast()) else {
            return;
        };
        let Some(reference) = entry.reference() else {
            return;
        };
        let playing = self.playing.load(Ordering::SeqCst);
        work.progress_at = now;
        work.reports.follow(reference, playing);
        work.reports.for_listener(|reports| {
            reports.podcast_finished(reference, f64::from(entry.duration), now);
        });
    }

    fn persist(&self, work: &mut Work) {
        self.persist_when(work, false);
    }

    /// Writes the queue document. `periodic` is the tick's save, which exists
    /// for the position of a row that plays: it writes nothing when neither the
    /// machine nor the playhead moved since the last write — a paused queue is
    /// not rewritten every 5 s (a 4 000-row document is ~1.5 MB). The rows are
    /// copied under the lock; the JSON and the database write happen after it.
    fn persist_when(&self, work: &mut Work, periodic: bool) {
        let _one_at_a_time = self
            .persisting
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        // A row whose clock is another's is where it was asked to start, else at
        // 0: at a handover the machine can already name the next row while the
        // outgoing voice still reports its end (44.5 s of a 45 s title), and
        // that pair made the next launch resume the NEXT row at the PREVIOUS
        // row's end.
        let playhead = self.playhead();
        work.persist_at = self.now_ms();
        let record = {
            let mut machine = self.lock();
            if machine.account.is_none() {
                return;
            }
            // A shared page's queue is never written: its rows mean nothing
            // without the link, and the link stays in memory. The person's
            // own queue — the last one written — is what a restart brings back.
            if machine
                .state
                .context()
                .is_some_and(|context| context.kind == public::KIND)
            {
                return;
            }
            // Read before this lock: a press since then names another row.
            if let Some(Playhead { entry, at, .. }) = playhead
                && machine.state.current().map(Entry::key) == Some(entry.key())
            {
                machine.state.set_position(at);
            }
            let mark = (
                machine.version,
                machine.state.index(),
                machine.state.current_time().max(0.0) as u64,
            );
            if periodic && work.persisted == Some(mark) {
                return;
            }
            work.persisted = Some(mark);
            Store::record(&machine.state)
        };
        let kept = Store::new(self.core.cache()).write_queue(record);
        self.queue_writes.fetch_add(1, Ordering::SeqCst);
        tracing::debug!(kept, "queue persisted");
    }

    /// « Ne lire que les titres téléchargés » — `webapp/src/lib/playfilter.js`,
    /// ported. With the link down and the setting on (its default), a play that
    /// REPLACES the queue (`PlayQueue`, `ShufflePlay`: the web's `playQueue` and
    /// `shufflePlay`, the only two that call `filterQueue`) keeps only the titles
    /// this device can play: a download, or a file of the play cache. Queuing the
    /// others only stalls and skips through them. Nothing left: « Aucun titre
    /// disponible hors ligne » and the queue is left as it was; some dropped:
    /// « Hors ligne : lecture des N titres disponibles ». The tapped title
    /// keeps its place when it survives, else the first one plays (the web's
    /// `indexOf < 0 → 0`).
    ///
    /// Before this, nothing read the setting: an offline tap on an album queued
    /// every title and the player walked through « serveur injoignable ».
    ///
    /// Cost: online, one atomic read. Offline, the downloads are a set in memory
    /// (`Offline::device_keys`, stream ids and the row ids aliased to them) and
    /// the play cache ONE query, whatever the queue's length (4 000 rows).
    fn offline_queue(&self, cmd: Command) -> Result<Command, String> {
        if !matches!(
            cmd,
            Command::PlayQueue { .. } | Command::PlayAt { .. } | Command::ShufflePlay { .. }
        ) {
            return Ok(cmd);
        }
        // A shared page is never on the device: offline, its first open says
        // so (« Pas de connexion au serveur. ») instead of a filter that keeps
        // nothing.
        if let Command::PlayQueue { context, .. }
        | Command::PlayAt { context, .. }
        | Command::ShufflePlay { context, .. } = &cmd
            && context
                .as_ref()
                .is_some_and(|context| context.kind == public::KIND)
        {
            return Ok(cmd);
        }
        if self.core.network().is_online() {
            return Ok(cmd);
        }
        let cache = self.core.cache();
        if !cache
            .kv()
            .get::<bool>("offline.onlyDownloaded")
            .unwrap_or(true)
        {
            return Ok(cmd);
        }
        let mut here: HashSet<String> = crate::offline::get()
            .map(|offline| offline.device_keys())
            .unwrap_or_default();
        if let Ok(entries) = cache.play_cache().entries() {
            here.extend(
                entries
                    .into_iter()
                    .map(|(track, _)| track.as_str().to_owned()),
            );
        }
        let playable_here = |track: &TrackRef| {
            here.contains(&track.id)
                || here.contains(&track.key)
                || track.reference().is_some_and(|id| here.contains(&id))
        };
        let (tracks, start, at_s, context, shuffle) = match cmd {
            Command::PlayQueue {
                tracks,
                start,
                context,
            } => (tracks, Some(start), None, context, false),
            Command::PlayAt {
                tracks,
                start,
                at_s,
                context,
            } => (tracks, Some(start), Some(at_s), context, false),
            Command::ShufflePlay { tracks, context } => (tracks, None, None, context, true),
            other => return Ok(other),
        };
        let total = tracks.len();
        let tapped = start.and_then(|at| tracks.get(at as usize).cloned());
        let kept: Vec<TrackRef> = tracks.into_iter().filter(|t| playable_here(t)).collect();
        if kept.is_empty() {
            return Err("Aucun titre disponible hors ligne".to_owned());
        }
        if kept.len() < total {
            self.publish_fault(match kept.len() {
                1 => "Hors ligne : lecture du seul titre disponible".to_owned(),
                n => format!(
                    "Hors ligne : lecture des {} titres disponibles",
                    crate::discovery::explorer::format_thousands(n as u32)
                ),
            });
        }
        if shuffle {
            return Ok(Command::ShufflePlay {
                tracks: kept,
                context,
            });
        }
        let found = tapped.and_then(|tapped| kept.iter().position(|t| *t == tapped));
        let start = found.unwrap_or(0) as u32;
        Ok(match at_s {
            // The title that took its place starts at its own beginning.
            Some(at_s) => Command::PlayAt {
                tracks: kept,
                start,
                at_s: if found.is_some() { at_s } else { 0.0 },
                context,
            },
            None => Command::PlayQueue {
                tracks: kept,
                start,
                context,
            },
        })
    }

    /// A failure the person must be told about, on the worker thread and
    /// holding no lock.
    fn publish_fault(&self, cause: String) {
        for sink in self.listeners_snapshot() {
            sink.on_fault(cause.clone());
        }
    }

    /// Tells every listener what changed, the newest snapshot last. The snapshot
    /// is taken and delivered under ONE lock, so two pushes arrive in the order
    /// they were taken; the machine's lock is NOT held meanwhile.
    ///
    /// Nobody waits for that lock: a thread that finds it taken leaves its change
    /// to the holder, which looks again before it goes. So a press (the main
    /// thread) never waits for a listener, and a listener that sends a command
    /// from its own callback cannot deadlock.
    ///
    /// The holder looks again [`DELIVERIES`] times, then leaves the rest to the
    /// worker: without a bound, changes coming faster than a listener takes them
    /// held a press for as long as they came (measured: minutes).
    fn emit_change(&self) {
        self.undelivered.store(true, Ordering::SeqCst);
        self.deliver();
    }

    fn deliver(&self) {
        for _ in 0..DELIVERIES {
            {
                let _delivery = match self.delivery.try_lock() {
                    Ok(held) => held,
                    Err(TryLockError::Poisoned(held)) => held.into_inner(),
                    Err(TryLockError::WouldBlock) => return,
                };
                if self.undelivered.swap(false, Ordering::SeqCst) {
                    let snapshot = self.snapshot();
                    for sink in self.listeners_snapshot() {
                        sink.on_snapshot(snapshot.clone());
                    }
                }
            }
            // Read once the lock is free: who found it taken had written before.
            if !self.undelivered.load(Ordering::SeqCst) {
                return;
            }
        }
        if !self.delivering.swap(true, Ordering::SeqCst) {
            let _ = self.jobs.send(Job::Deliver);
        }
    }

    fn emit_queue(&self, version: u64) {
        for sink in self.listeners_snapshot() {
            sink.on_queue_changed(version);
        }
    }

    fn listeners_snapshot(&self) -> Vec<Arc<dyn Sink>> {
        self.listeners
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// A settings change that can move the sound of what is PLAYING.
    ///
    /// Normalisation off at the moment a row opens asks the server NOTHING (rule
    /// 1: no extra request on the play path), so a voice built then carries no
    /// loudness and the engine's gain stays at 0 dB. A person changing the level
    /// while the music plays is the one mid-track change that may move the level
    /// — the SPA's own rule (`Player.svelte#onNormalizationChange`, "the one
    /// mid-track change the [static-gain] rule doesn't apply to: the user asked
    /// for it") — so the loudness is asked for HERE, on the `User` lane, and the
    /// voice already playing takes it.
    ///
    /// Only the row playing and the preloaded next: everything else is primed by
    /// [`Player::prime`] when it plays, so one switch never becomes a queue of
    /// requests. A level change alone — the loudness already known — costs
    /// nothing: the engine's gain follows the live level on its own.
    fn audio_changed(&self, work: &mut Work) {
        let (loudness, index, queue) = {
            let machine = self.lock();
            (
                machine.audio.wants_loudness(),
                usize::try_from(machine.state.index()).ok(),
                machine.state.queue().to_vec(),
            )
        };
        let Some(index) = index else {
            // Nothing has ever played: the row that does is primed by its load.
            return;
        };
        if !loudness {
            return;
        }
        let Some(current) = queue.get(index).cloned() else {
            return;
        };
        let Some(reference) = current.reference().map(str::to_owned) else {
            return;
        };
        // Already asked (this row's own load, or an earlier change): nothing was
        // skipped, the voice carries it and the live level is enough.
        if work.levels.has_gain(&reference) {
            return;
        }
        work.gen_at = self.loaded();
        self.prime(&current, work, true);
        let meta = work.meta.get(&reference).copied().unwrap_or_default();
        self.engine.set_track_meta(&reference, meta);
        self.engine.set_current_loudness(&reference, meta.loudness);
        // The preloaded next row was built before this answer existed: rebuild it
        // so the handover is normalised too (it is not playing, so this is free).
        if let Some(next) = queue.get(index + 1).cloned() {
            self.preload(Some(&next), work);
        }
    }

    /// Applies the machine's audio settings to the engine. Idempotent, and cheap
    /// enough to call on every change.
    fn apply_audio(&self) {
        let (mut audio, volume, muted, public, level) = {
            let now = self.now_ms();
            let machine = self.lock();
            (
                machine.audio.clone(),
                machine.volume(now),
                machine.muted(),
                machine.public_now(),
                machine.choices.level,
            )
        };
        self.public_chain.store(public, Ordering::SeqCst);
        if public {
            // The page's chain (`publicchain.js`): its normalisation, its
            // volume, the limiter — none of the person's own effects.
            audio = AudioSettings {
                normalization: level,
                skip_fade_s: 0.0,
                ..AudioSettings::default()
            };
        }
        self.engine.set_normalization(audio.normalization.audio());
        for (band, db) in audio.eq_db.iter().enumerate() {
            self.engine.set_eq(band, *db);
        }
        self.engine.set_bass(audio.bass_db);
        self.engine.set_mono(audio.mono);
        self.engine.set_balance(audio.balance);
        // After what it is worked out from.
        self.engine.set_preamp(audio.gain_db, audio.gain_auto);
        self.engine.set_speed(audio.speed);
        // The whole block, the skip fade included: `..Default::default()` here
        // sent `on_skip: false` whatever the person chose, so « Adoucir les
        // changements manuels » never reached the mixer.
        self.engine.set_fade(nz_audio::FadeSettings {
            enabled: audio.crossfade_s > 0.0,
            seconds: f64::from(audio.crossfade_s),
            on_skip: audio.skip_fade_s > 0.0,
            skip_seconds: f64::from(audio.skip_fade_s),
        });
        self.engine.set_volume(volume);
        self.engine.set_mute(muted);
    }

    fn apply_volume(&self) {
        let (volume, muted) = {
            let now = self.now_ms();
            let machine = self.lock();
            (machine.volume(now), machine.muted())
        };
        self.engine.set_volume(volume);
        self.engine.set_mute(muted);
    }

    fn set_read_ahead(&self, screen_on: bool) {
        let bytes = if screen_on {
            READ_AHEAD_ON_BYTES
        } else {
            READ_AHEAD_OFF_BYTES
        };
        self.engine.set_read_ahead_bytes(bytes);
    }

    fn fading(&self) -> bool {
        let now = self.now_ms();
        self.lock()
            .sleep
            .map(|sleep| sleep.fading(now))
            .unwrap_or(false)
    }

    /// The rung a preloaded voice built at `built` may be promoted at, when the
    /// row is now asked at `asked`: its own when they agree, or when the
    /// difference is the Auto ladder's (never above a metered ceiling).
    fn promotable(
        &self,
        built: nz_audio::Quality,
        asked: nz_audio::Quality,
    ) -> Option<nz_audio::Quality> {
        if built == asked {
            return Some(built);
        }
        let (auto, cap) = {
            let machine = self.lock();
            (
                machine.audio.quality == Quality::Auto,
                machine.audio.metered_cap,
            )
        };
        if !auto {
            return None;
        }
        if self.core.network().metered() && rung_rank(built) > rung_rank(to_audio_quality(cap)) {
            return None;
        }
        Some(built)
    }

    fn effective_quality(&self) -> Quality {
        let machine = self.lock();
        self.quality_locked(&machine)
    }

    fn quality_locked(&self, machine: &Machine) -> Quality {
        let bits = self.rate.load(Ordering::SeqCst);
        let rate = (bits != 0).then(|| f64::from_bits(bits));
        let asked = if machine.audio.quality == Quality::Auto {
            rung_of(rate)
        } else {
            machine.audio.quality
        };
        let metered = self.core.network().metered();
        if metered {
            asked.lower(machine.audio.metered_cap)
        } else {
            asked
        }
    }

    /// A minutes timer that ends `ms` from now (the command's step is a minute).
    #[cfg(test)]
    fn set_sleep_in_ms(&self, ms: u64) {
        let now = self.now_ms();
        {
            let mut machine = self.lock();
            machine.sleep = Some(Sleep::ending_at(now + ms));
            machine.bump();
        }
        let _ = self.jobs.send(Job::Sleep);
        self.emit_change();
    }

    /// `(queue documents written, periodic checks)` — the idle-write test.
    #[cfg(test)]
    fn persist_counts(&self) -> (u64, u64) {
        (
            self.queue_writes.load(Ordering::SeqCst),
            self.persist_checks.load(Ordering::SeqCst),
        )
    }

    fn now_ms(&self) -> u64 {
        // The player's own clock, in milliseconds since it started: what a
        // listen ledger and a sleep deadline need, never a wall-clock instant a
        // device time change could jump.
        self.start.elapsed().as_millis() as u64
    }

    fn runtime_handle(&self) -> tokio::runtime::Handle {
        let runtime = self
            .runtime
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .clone();
        match runtime {
            Some(runtime) => runtime.handle().clone(),
            // Only reachable before `open` finishes or after `shutdown`, and no
            // caller asks for work then.
            None => tokio::runtime::Handle::current(),
        }
    }

    /// The choice that stands, copied out. Never `borrow()` it in a longer
    /// expression: the guard lives to the end of the statement, and one that
    /// also took the machine waited for [`bump`], which waited for the guard
    /// with the machine in hand (2026-12-23: one run of `real_uploads` in 13
    /// stood still for good, as the player of a phone would).
    fn chosen(&self) -> u64 {
        *self.choice.borrow()
    }

    /// The load that stands, copied out ([`Player::chosen`]).
    fn loaded(&self) -> u64 {
        *self.load_gen.borrow()
    }

    fn lock(&self) -> MutexGuard<'_, Machine> {
        self.locks.fetch_add(1, Ordering::Relaxed);
        TAKEN.with(|taken| taken.set(taken.get() + 1));
        self.machine.lock().unwrap_or_else(|err| err.into_inner())
    }

    fn lock_route(&self) -> MutexGuard<'_, AudioRoute> {
        self.route.lock().unwrap_or_else(|err| err.into_inner())
    }
}

/// The numbers Aide and the journal show. `performance_mode` and `buffer_ms` are
/// the PLATFORM's (`DroidOutput`); a host build leaves them empty.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct OutputStats {
    pub underruns: u64,
    /// The part of `underruns` the DEVICE counted (AAudio `getXRunCount`); the
    /// rest is the mixer's own starvations (the decoder fell behind).
    pub device_underruns: u64,
    pub rebuffers: u64,
    pub buffer_ms: u32,
    pub sample_rate: u32,
    pub latency_ms: u32,
    pub performance_mode: String,
    pub last_tap_ns: u64,
    pub last_first_audible_ns: u64,
}

/// The caller's rows, as the queue's own entries. A row with no reference the
/// server accepts in a path is dropped (one unplayable row must not make a whole
/// queue unreadable — `nz-player`'s `clean` does the same).
fn entries_of(tracks: Vec<TrackRef>) -> Vec<Entry> {
    tracks
        .into_iter()
        .filter_map(|track| track.entry())
        .collect()
}

/// 0 is the smallest body (64), 5 the largest (FLAC).
fn rung_rank(quality: nz_audio::Quality) -> u8 {
    match quality {
        nz_audio::Quality::Opus64 => 0,
        nz_audio::Quality::Opus128 => 1,
        nz_audio::Quality::Opus192 => 2,
        nz_audio::Quality::Opus256 => 3,
        nz_audio::Quality::Opus320 => 4,
        nz_audio::Quality::Flac => 5,
    }
}

fn to_audio_quality(quality: Quality) -> nz_audio::Quality {
    quality.start()
}

/// Publishes the engine's finished spool into the play cache, then holds the
/// cache under its cap.
///
/// The engine spools under ITS name (`stream-<hash>`, `nz-audio`'s
/// `spool_path`) and the play cache publishes only what it reserved
/// (`<digest>.part`), so a bare `complete` always answered « réservation
/// absente »: until this, NO played track ever entered the play cache, the
/// replay leaned on the engine's own spool file, and those files were outside
/// the cap — they grew for ever. The desktop's `publish_spool` (D3) does the
/// same three steps: reserve, rename, complete.
pub(crate) fn publish_spool(
    cache: &nz_cache::Cache,
    id: &str,
    quality: nz_api::Quality,
    path: &std::path::Path,
    bytes: u64,
) -> bool {
    let track = nz_model::TrackId::new(id);
    let play_cache = cache.play_cache();
    let reserved = match play_cache.reserve(&track, quality) {
        Ok(reserved) => reserved,
        Err(error) => {
            tracing::debug!(%error, "the play cache could not reserve the finished body");
            return false;
        }
    };
    if reserved.as_path() != path
        && std::fs::rename(path, &reserved).is_err()
        && std::fs::copy(path, &reserved).is_err()
    {
        let _ = std::fs::remove_file(&reserved);
        tracing::debug!("the finished body could not be moved into the play cache");
        return false;
    }
    let published = match play_cache.complete(&track, quality, bytes) {
        Ok(_) => true,
        Err(error) => {
            tracing::debug!(%error, "the finished body was not published");
            false
        }
    };
    let _ = std::fs::remove_file(path);
    let cap = cache
        .kv()
        .get::<i64>(nz_offline::PLAY_CACHE_CAP_KEY)
        .filter(|cap| *cap > 0)
        .unwrap_or(nz_offline::DEFAULT_PLAY_CACHE_CAP);
    if let Err(error) = play_cache.evict_to(cap) {
        tracing::debug!(%error, "play cache eviction");
    }
    published
}

/// Removes what the engine left in the audio directory before this version
/// published its spools: `stream-<hash>` files (complete tracks whose id the
/// hash no longer names, outside the cap) and `.part.<n>` scratch of a process
/// that was killed mid-body. Run once, BEFORE the engine exists, so it can never
/// take a file a live spool is writing. Rule 7: an upgraded phone gets back the
/// space the old builds leaked.
fn sweep_orphan_spools(dir: &std::path::Path) -> (u32, u64) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return (0, 0);
    };
    let (mut files, mut bytes) = (0u32, 0u64);
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if !name.starts_with("stream-") {
            continue;
        }
        let len = entry.metadata().map(|meta| meta.len()).unwrap_or(0);
        if std::fs::remove_file(entry.path()).is_ok() {
            files += 1;
            bytes += len;
        }
    }
    (files, bytes)
}

/// How far from the end of the row being heard the preloaded voice may still
/// be rebuilt from a finished file (a crossfade is at most 12 s).
const PRELOAD_REBUILD_MARGIN_S: f64 = 15.0;
/// The rows remembered as having sounded ([`Work::sounded`]).
const SOUNDED_MAX: usize = 8;

/// `Player::target` when no load or seek is waiting for its voice.
const NO_TARGET: u64 = u64::MAX;

fn api_quality(quality: nz_audio::Quality) -> nz_api::Quality {
    match quality {
        nz_audio::Quality::Flac => nz_api::Quality::Flac,
        nz_audio::Quality::Opus320 => nz_api::Quality::Opus320,
        nz_audio::Quality::Opus256 => nz_api::Quality::Opus256,
        nz_audio::Quality::Opus192 => nz_api::Quality::Opus192,
        nz_audio::Quality::Opus128 => nz_api::Quality::Opus128,
        nz_audio::Quality::Opus64 => nz_api::Quality::Opus64,
    }
}

/// Turns a queued `Entry` into the row a `ListHandle` draws.
fn row_of(entry: &Entry, position: usize) -> crate::lists::Row {
    crate::lists::Row {
        // The queue's rows open the right artist too (a tap on a name, the
        // menu's « Aller à l'artiste »), as the list they were played from did.
        artist_refs: if entry.is_podcast() {
            Vec::new()
        } else {
            entry_artist_refs(entry)
        },
        key: entry.key().to_owned(),
        id: entry.reference().unwrap_or_default().to_owned(),
        title: entry.title.clone(),
        artists: entry_artist_line(entry),
        album: entry
            .album
            .as_ref()
            .map(|album| album.title.clone())
            .unwrap_or_default(),
        album_id: entry
            .album
            .as_ref()
            .and_then(|album| album.id.clone().or_else(|| album.deezer_id.clone())),
        duration_s: entry.duration,
        cover: entry.cover.clone(),
        explicit: entry.is_explicit(),
        liked: false,
        disliked: false,
        unavailable: entry.is_unavailable(),
        // Another source's hit arrives `local` (no Deezer id): not a download.
        downloaded: entry.is_local()
            && !entry
                .source
                .as_deref()
                .is_some_and(nz_player::is_other_source),
        source: entry.source_name().to_owned(),
        position: position as u32,
        played_at: 0,
        added_at: 0,
        gain: entry.gain,
    }
}

/// The counted bytes of one row: its own size plus the bytes of every string it
/// owns — what "a 4 000-row queue costs ≤ 4 MB" measures (worker rule 4: counted
/// bytes, never a process's RSS).
fn entry_bytes(entry: &Entry) -> u64 {
    let mut total = std::mem::size_of::<Entry>() as u64;
    total += entry.id.len() as u64 + entry.title.len() as u64;
    if let Some(display) = &entry.display_artist {
        total += display.len() as u64;
    }
    if let Some(deezer) = &entry.deezer_id {
        total += deezer.len() as u64;
    }
    if let Some(cover) = &entry.cover {
        total += cover.len() as u64;
    }
    for artist in &entry.artists {
        total += std::mem::size_of::<nz_player::EntryArtist>() as u64;
        total += artist.name.len() as u64;
        if let Some(id) = &artist.id {
            total += id.len() as u64;
        }
        if let Some(id) = &artist.deezer_id {
            total += id.len() as u64;
        }
    }
    if let Some(album) = &entry.album {
        total += std::mem::size_of::<nz_player::EntryAlbum>() as u64;
        total += album.title.len() as u64;
        if let Some(cover) = &album.cover {
            total += cover.len() as u64;
        }
    }
    total
}

/// `radio:track:1234` → (`track`, `1234`): the shape a radio's context keeps,
/// so a refill asks the seed it started from and not the last title it played.
pub fn split_context(context: &Context) -> (String, String) {
    let id = context.id.clone().unwrap_or_default();
    match id.split_once(':') {
        Some((kind, rest)) => (kind.to_owned(), rest.to_owned()),
        None => ("track".to_owned(), id),
    }
}

/// What a refill is seeded on (`Player.svelte#radioSeed`).
#[derive(Debug, Clone, PartialEq, Eq)]
enum Seed {
    Track(String),
    Artist(String),
    Genre(String),
}

/// Moves a latest-wins counter on, and answers what it became.
fn bump(counter: &watch::Sender<u64>) -> u64 {
    let mut now = 0;
    counter.send_modify(|count| {
        *count += 1;
        now = *count;
    });
    now
}

/// The seed a context names by itself: a radio's own, an artist's, a genre
/// station's style. `None` for any other list: its seed is the title that was
/// last when it first ran out, kept by [`RadioSession`].
fn radio_seed(context: &Context) -> Option<Seed> {
    let id = context.id.as_deref().filter(|id| !id.is_empty())?;
    match context.kind.as_str() {
        "radio" => {
            let (kind, id) = split_context(context);
            (!id.is_empty()).then(|| {
                if kind == "artist" {
                    Seed::Artist(id)
                } else {
                    Seed::Track(id)
                }
            })
        }
        "artist" | "artist-radio" => Some(Seed::Artist(
            id.split_once(':').map_or(id, |(_, rest)| rest).to_owned(),
        )),
        "genre-radio" => Some(Seed::Genre(id.to_owned())),
        _ => None,
    }
}

/// `kind:id`, the web's `sessionFor` key: a new context is a new session.
fn context_key(context: Option<(&str, Option<&str>)>) -> String {
    match context {
        Some((kind, id)) => format!("{kind}:{}", id.unwrap_or_default()),
        None => ":".to_owned(),
    }
}

/// Under this many seconds a title was skipped (`neezer/listening.py`, the
/// web's `SKIP_UNDER`).
const SKIP_UNDER_S: u32 = 30;

/// What one queue's continuation said (`Player.svelte#session`): the titles
/// heard through (20 at most) and skipped (30 at most), and the seed it keeps.
#[derive(Debug, Default)]
struct RadioSession {
    key: String,
    heard: Vec<String>,
    skipped: Vec<String>,
    seed: Option<Seed>,
}

impl RadioSession {
    fn for_key(&mut self, key: &str) -> &mut Self {
        if self.key != key {
            *self = RadioSession {
                key: key.to_owned(),
                ..RadioSession::default()
            };
        }
        self
    }

    fn note(&mut self, key: String, id: &str, listened_s: u32) {
        let session = self.for_key(&key);
        let (list, max) = if listened_s < SKIP_UNDER_S {
            (&mut session.skipped, 30)
        } else {
            (&mut session.heard, 20)
        };
        list.push(id.to_owned());
        let len = list.len();
        if len > max {
            list.drain(..len - max);
        }
    }
}

/// The core's error, as the sentence the person reads: a server that is not
/// configured is a cause, not a code.
pub fn core_cause(error: &CoreError) -> String {
    match error {
        CoreError::Offline => "Hors ligne".to_owned(),
        CoreError::Timeout => "Le serveur ne répond pas".to_owned(),
        CoreError::Session => "Session expirée".to_owned(),
        CoreError::RemoteEnded { .. } => "Télécommande terminée".to_owned(),
        CoreError::NotReady { retry_after_s } => {
            format!("Pas encore prêt (réessayer dans {retry_after_s} s)")
        }
        CoreError::QueueFull { .. } => "La file de transcription est pleine".to_owned(),
        CoreError::Conflict { detail, .. }
        | CoreError::Provider { detail, .. }
        | CoreError::Server { detail, .. }
        | CoreError::Invalid { detail }
        | CoreError::Internal { detail } => detail.clone(),
        CoreError::Certificate { changed, .. } => {
            if *changed {
                "Le certificat du serveur a changé".to_owned()
            } else {
                "Certificat du serveur refusé".to_owned()
            }
        }
        CoreError::Unsupported { feature } => {
            format!("Fonction absente de ce serveur : {feature}")
        }
    }
}

/// 1.5 s at 48 kHz: larger than the largest callback the phone's output asks
/// for (`OutputPrefs::buffer_ms_max` = 1 s), so a burst lands whole. 576 kB,
/// held only while a visualiser is on screen.
pub const VIZ_TAP_FRAMES: usize = 72_000;

/// [`Player::subscribe_viz_tap`]'s reader: the tap, and the output latency the
/// pacer aims at. Drop unsubscribes (the tap's own rule).
pub struct VizTap {
    sub: nz_audio::TapSubscription,
    engine: nz_audio::Engine,
}

impl crate::viz::tap::TapSource for VizTap {
    fn read(&mut self, out: &mut [f32]) -> usize {
        self.sub.read(out)
    }

    fn frames_available(&self) -> usize {
        self.sub.frames_available()
    }

    fn dropped(&self) -> u64 {
        self.sub.dropped()
    }

    fn clear(&mut self) {
        self.sub.clear()
    }

    fn latency_frames(&self) -> u64 {
        self.engine.output_info().latency_frames
    }
}
