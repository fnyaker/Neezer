//! Remote control, the CONTROLLED side: this device's player, lent.
//!
//! Lot D15a (`docs/agents/desktop.md`), extracted for the phone by SC5
//! (`docs/agents/mobile.md`). The server contract is
//! `neezer/webui/remote.py`, the reference behaviour is
//! `webapp/src/lib/remote/host.js`, and the notes are
//! [party-remote.md](../../../../docs/agents/party-remote.md). Three rules shape
//! this module:
//!
//! - **A command is a player-store method said over the wire**, and here it is
//!   literally one: `neezer/webui/remote.py#OPS` and
//!   `webapp/src/lib/remote/commands.js` are the same vocabulary as
//!   [`nz_player::Command`]'s serde tags, so a command is DESERIALIZED into the
//!   state machine's own type and handed to the caller, which applies it through
//!   the one transport path a click, a key and MPRIS already take. The owner's
//!   own hand is never taken: their taps work as they always did, and the last
//!   action wins, whoever made it.
//! - **Polling, never a held connection** (the listen party's rule, for the
//!   same reason: one worker, a handful of threads). One loop publishes what the
//!   player is doing when it CHANGES, one asks for commands every 700 ms while
//!   somebody is driving and every 1.5 s otherwise, and both stop the moment the
//!   server says no link is left. Nothing runs at all when nothing is lent.
//! - **Rule 1: it never competes with the person's own playback.** Every request
//!   here is [`Lane::User`] — the ONE lane that never waits and never holds the
//!   single `Prefetch` slot the next track's audio needs — and the payloads are
//!   debounced (80–150 ms, coalesced), the queue is sent only when it changed,
//!   and the loops are stopped (not slowed) when nothing is lent. A remote tap
//!   is somebody else's action; it must not cost the owner a single frame of
//!   their own music.
//!
//! Why the split into a network task and a foreground tick: applying a command
//! touches the player state and the engine, which may only happen on the app's
//! own thread (the desktop's GPUI thread, Android's main looper), while the HTTP
//! lives on `nz-net` (D7's rule, and D9 measured that a `tokio::time` deadline
//! polled from the GPUI executor panics). So the network task queues what
//! arrived, the owner of the player drains it ([`RemoteHost::drain_pending`]),
//! applies it and hands the state back to publish. The latency that costs is
//! measured in the tests: **command to applied + 120 ms tick + 700 ms poll
//! period** against the lot's 1.2 s.
//!
//! Nothing here names GPUI or an app state: the caller supplies the
//! [`Published`] view, the queue rows and the settings it holds, and applies
//! what a poll asked for. The same code therefore runs in the desktop shell
//! (`desktop/app/src/wiring/remote_host.rs`) and in the phone's core
//! (`mobile/rust/crates/nz-core`, MB19).

use std::collections::VecDeque;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use nz_api::{Api, ApiError, Lane};
use nz_cache::Cache;
use nz_model::{RemoteLevel, RemoteLink};
use nz_player::{Command, Entry, Repeat};
use serde::Deserialize;
use serde_json::{Value, json};
use tracing::{debug, info};

// --- the clock of the channel -----------------------------------------------

/// How often the controlled player asks for commands while somebody drives it
/// (`host.js#FAST_MS`).
pub const FAST_POLL: Duration = Duration::from_millis(700);
/// …and while links exist but nobody is on them. The first tap of a controller
/// that just opened its link waits at most this (`host.js#SLOW_MS`: measured
/// 2.8 s at 3 s, which read as a button that does nothing).
pub const SLOW_POLL: Duration = Duration::from_millis(1500);
/// Re-anchor the position even when nothing moved.
pub const HEARTBEAT: Duration = Duration::from_millis(15_000);
/// How long a title the player gave up on stays news on the wire
/// (`host.js#FAULT_NEWS_MS`): long enough for a controller reading once a
/// second (five when hidden) to see it, short enough that one joining later is
/// not told about a failure from before.
pub const FAULT_NEWS: Duration = Duration::from_millis(15_000);
/// The server keeps at most this much of the sentence (`remote.py#_clean_fault`).
pub const FAULT_TEXT_MAX: usize = 200;
/// The foreground tick that applies what arrived and hands back the state. It
/// is the one cost of the split (see the module note) and only runs while a
/// link is live.
pub const TICK: Duration = Duration::from_millis(120);
/// What the same tick wakes at when nothing is lent: a feature nobody uses must
/// not repaint an idle app (D7's own criterion).
pub const IDLE_TICK: Duration = Duration::from_millis(2000);
/// A position this far from the published line is a seek, not progress.
pub const SEEK_JUMP_S: f64 = 1.5;
/// A change is published this long after it (`host.js#publishSoon(80)`), so a
/// burst of them — a skip moves the row, the title and the duration — is one.
pub const PUBLISH_SOON: Duration = Duration::from_millis(80);
/// The command poll gives up after this (`host.js#poll`: `timeout: 6000`)…
pub const POLL_TIMEOUT: Duration = Duration::from_millis(6000);
/// …and a publish after this (`lib/remote/wire.js`'s default, 8 s).
pub const PUBLISH_TIMEOUT: Duration = Duration::from_millis(8000);
/// The backoff ceiling of the poll loop (`host.js#RETRY_MAX`).
pub const RETRY_MAX: Duration = Duration::from_millis(15_000);
/// Where this device's own id lives (`device.js`'s `remote.device`).
pub const DEVICE_KEY: &str = "remote.device";
/// Whether this device has ever been lent. A launch whose store says NO asks the
/// server nothing at all: rule 3's "nothing fans out" starts at boot, and a
/// desktop that never used remote control must not pay a request per launch.
/// A device that has lent once asks every launch, so a link still points at it.
pub const HOSTED_KEY: &str = "remote.hosted";
/// The server's own limits (`remote.py`): a device id is 8–40 of these, and a
/// body is capped after inflation.
pub const DEVICE_LEN: usize = 18;

// --- this device -------------------------------------------------------------

/// A device id the server accepts (`remote.py#_DEVICE_RE`): 18 characters of
/// `[A-Za-z0-9_-]`, kept in the store so a link outlives a restart, a reboot and
/// an app update — a link drives ONE device.
pub fn device_id(cache: &Cache) -> String {
    let kv = cache.kv();
    if let Some(id) = kv.get::<String>(DEVICE_KEY)
        && is_device_id(&id)
    {
        return id;
    }
    let id = fresh_device_id();
    let _ = kv.set(DEVICE_KEY, &id);
    id
}

/// Whether a string is one the server will take as a device id.
pub fn is_device_id(id: &str) -> bool {
    (8..=40).contains(&id.len())
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
}

/// A new id, from the clock and the process: this needs to be unique, not
/// unguessable — the server is what authorises a controller.
fn fresh_device_id() -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-";
    let mut seed = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_nanos() as u64)
        .unwrap_or(0)
        ^ ((std::process::id() as u64) << 32);
    let mut id = String::with_capacity(DEVICE_LEN);
    for _ in 0..DEVICE_LEN {
        // An xorshift: no dependency, and this id is not a secret.
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        id.push(ALPHABET[(seed % ALPHABET.len() as u64) as usize] as char);
    }
    id
}

/// What the owner's sheet and the controller's banner call this device. The
/// SPA's `deviceName()` shape, said for a desktop app.
pub fn device_name() -> String {
    let os = match std::env::consts::OS {
        "linux" => "Linux",
        "macos" => "macOS",
        "windows" => "Windows",
        other => other,
    };
    format!("{os} · Neezer")
}

// --- what the UI reads -------------------------------------------------------

/// One controller on one link, as the owner's chip and sheet name it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Controller {
    pub link: String,
    pub level: String,
    pub label: String,
}

impl Controller {
    /// `File d'attente`, `Lecture seule`, `Complet`, `Administrateur`.
    pub fn level_label(&self) -> &'static str {
        level_label(&self.level)
    }
}

/// The French name of a level, the SPA's `LEVEL_INFO` (mode.js).
pub fn level_label(level: &str) -> &'static str {
    match RemoteLevel::parse(level) {
        Some(RemoteLevel::Queue) => "File d'attente",
        Some(RemoteLevel::Read) => "Lecture seule",
        Some(RemoteLevel::Full) => "Complet",
        Some(RemoteLevel::Admin) => "Administrateur",
        None => "Inconnu",
    }
}

/// The one-line blurb the sheet prints under each level (`mode.js#LEVEL_INFO`).
pub fn level_blurb(level: &str) -> &'static str {
    match RemoteLevel::parse(level) {
        Some(RemoteLevel::Queue) => {
            "Lecture, pause, titre suivant, position, volume — et se promener dans la file."
        }
        Some(RemoteLevel::Read) => {
            "Toute l'app sans rien modifier : chercher, ajouter à la file, choisir les animations."
        }
        Some(RemoteLevel::Full) => {
            "Tout sauf l'administration : playlists, favoris, réglages du lecteur, étiquetage."
        }
        Some(RemoteLevel::Admin) => {
            "Tout, administration comprise. Réservé à quelqu'un de confiance."
        }
        None => "",
    }
}

/// What this device is answering, for the chip over the player bar and the
/// sheet: a clone, read under a mutex, with a version so a repaint is skipped
/// when nothing moved.
#[derive(Clone, Debug, Default)]
pub struct HostStatus {
    /// The loops are running (a link points here and the server still knows it).
    pub active: bool,
    /// Who is driving right now, as the server counts them.
    pub controllers: Vec<Controller>,
    /// The last cause, in French, when the loops stopped on a failure.
    pub error: Option<String>,
    /// The last command number this device ran.
    pub applied: u64,
    /// Bumped on every change, so a screen paints once per change.
    pub version: u64,
}

impl HostStatus {
    pub fn live(&self) -> usize {
        self.controllers.len()
    }

    /// `« Contrôlé par Léa »`, `« Contrôlé par 2 appareils »` — the chip's first
    /// line, the SPA's `RemoteHostChip` wording.
    pub fn who(&self) -> String {
        let n = self.controllers.len();
        match n {
            0 => String::new(),
            1 => {
                let label = self.controllers[0].label.trim();
                if label.is_empty() {
                    "Contrôlé par 1 appareil".to_owned()
                } else {
                    format!("Contrôlé par {label}")
                }
            }
            _ => {
                let named: Vec<&str> = self
                    .controllers
                    .iter()
                    .map(|controller| controller.label.trim())
                    .filter(|label| !label.is_empty())
                    .collect();
                if named.len() == n && n <= 2 {
                    format!("Contrôlé par {}", named.join(" et "))
                } else if let Some(first) = named.first() {
                    format!("Contrôlé par {first} et {} autres", n - 1)
                } else {
                    format!("Contrôlé par {n} appareils")
                }
            }
        }
    }

    /// The level line under the chip's first line, when there is exactly one.
    pub fn level(&self) -> Option<&'static str> {
        match self.controllers.as_slice() {
            [one] => Some(one.level_label()),
            _ => None,
        }
    }
}

// --- the wire session (pure) -------------------------------------------------

/// What one publish carries. Built on the app's own thread from the player
/// state; the network task turns it into the request body.
#[derive(Clone, Debug, Default)]
pub struct Published {
    pub index: i64,
    pub playing: bool,
    /// The position the person HEARS (the engine's own clock, `nz-audio`'s
    /// `Engine::position` already subtracts the device latency).
    pub p: f64,
    pub duration: f64,
    pub volume: f64,
    pub muted: bool,
    pub shuffle: bool,
    pub repeat: String,
    /// `playing`, `paused` or `idle` (`playbackStatus`).
    pub status: String,
    pub track: Option<Value>,
    pub context: Option<Value>,
    /// The title this player last gave up on, while it is news ([`FaultNews`]):
    /// its own toast is on ITS screen, and the person driving it from another
    /// phone otherwise saw a tap that did nothing (`state.fault`, #518).
    pub fault: Option<Fault>,
}

/// `state.fault`: the player's `n`-th give-up and the sentence it said. A
/// controller says each new `n` once (`controller.js#sayFault`).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Fault {
    pub n: u64,
    pub text: String,
}

impl Fault {
    /// The wire's `{n, text}`, read the way the server cleans it: no number or
    /// no sentence is no fault.
    pub fn parse(value: Option<&Value>) -> Option<Fault> {
        let value = value?;
        let n = value.get("n").and_then(Value::as_u64).unwrap_or(0);
        let text = value
            .get("text")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim();
        (n > 0 && !text.is_empty()).then(|| Fault {
            n,
            text: text.to_owned(),
        })
    }
}

/// The host's count of the titles its player gave up on, and how recent the
/// last one is: [`note`](Self::note) on every give-up (`on_fault`), then each
/// publish carries [`recent`](Self::recent) — `None` past [`FAULT_NEWS`].
#[derive(Clone, Debug, Default)]
pub struct FaultNews {
    n: u64,
    text: String,
    at: Option<std::time::Instant>,
}

impl FaultNews {
    /// One more give-up, said with `text`. An empty sentence is not news.
    pub fn note(&mut self, text: &str, now: std::time::Instant) {
        let text = text.trim();
        if text.is_empty() {
            return;
        }
        self.n += 1;
        self.text = text.chars().take(FAULT_TEXT_MAX).collect();
        self.at = Some(now);
    }

    /// The last give-up while it is news.
    pub fn recent(&self, now: std::time::Instant) -> Option<Fault> {
        let at = self.at?;
        (now.saturating_duration_since(at) <= FAULT_NEWS).then(|| Fault {
            n: self.n,
            text: self.text.clone(),
        })
    }
}

/// A cheap fingerprint of the queue, so the rows are cloned and sent only when
/// they really changed: `nz-player` keeps its queue version private and its
/// `snapshot()` clones every row, which a 120 ms tick must not do to a 5 000-row
/// queue (rule 4). Pointer identity plus position catches a jump, a remove, a
/// move and a shuffle; `seq` catches a track change.
pub fn queue_fingerprint(seq: u64, queue: &[Arc<Entry>]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325_u64 ^ seq;
    for entry in queue {
        let pointer = Arc::as_ptr(entry) as usize as u64;
        hash = (hash ^ pointer.rotate_left(17))
            .wrapping_mul(0x100_0000_01b3)
            .rotate_left(5);
    }
    hash ^ (queue.len() as u64)
}

/// The session state of one channel: the command cursor, and the two versions
/// the server compares before it asks for the queue and the settings again.
#[derive(Clone, Debug)]
pub struct Session {
    pub device: String,
    /// The channel this page last saw. A page id makes every launch "new" to the
    /// server, exactly like `host.js`'s `page`, so a restart republishes.
    pub chan: String,
    /// The last command number this device has SEEN (its poll cursor).
    pub since: u64,
    /// The last command number handed to the player.
    pub applied: u64,
    /// The last command number the player has RUN: the `ack` a controller drops
    /// its optimistic view on, so it may only travel with the state that command
    /// made ([`Session::mark_ran`]).
    pub acked: u64,
    page: String,
    qn: u64,
    sn: u64,
    /// The queue version the server holds (`qv`).
    pub qv: String,
    /// The settings version the server holds (`sv`).
    pub sv: String,
}

/// What one poll asks this device to do.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Polled {
    /// No link points here any more: stop, and say nothing.
    pub ended: bool,
    /// The server rebuilt the channel (a restart, an eviction): everything goes
    /// again, and the command numbers start over.
    pub reset: bool,
    /// Who is driving, right now.
    pub controllers: Vec<Controller>,
    /// What to run, in order.
    pub commands: Vec<Pending>,
    /// The channel holds no state yet: publish at once.
    pub needs_state: bool,
}

/// One thing a poll asked this device to do.
#[derive(Clone, Debug, PartialEq)]
pub enum Pending {
    /// A transport/queue command: `nz_player::Command`, applied through the
    /// caller's one transport path (the desktop's `AppState::command`, the
    /// phone's player API).
    Command(Command),
    /// A mirrored SETTING (`set`): the same `kv` keys Réglages writes. It is not
    /// a player command, so it takes the store's own path.
    Setting { key: String, value: Value },
    /// An op this build does not know, or one whose arguments did not decode: the
    /// cursor moves past it and the log says so (rule 7: never a crash).
    Ignored(String),
}

impl Session {
    /// A session for `device`; `page` makes its versions unique per launch.
    pub fn new(device: impl Into<String>, page: impl Into<String>) -> Self {
        let page = page.into();
        Self {
            device: device.into(),
            chan: String::new(),
            since: 0,
            applied: 0,
            acked: 0,
            qv: format!("{page}.0"),
            sv: format!("{page}.0"),
            page,
            qn: 0,
            sn: 0,
        }
    }

    /// `GET /api/remote/host/<device>/poll?since=&chan=` — polling, never a held
    /// connection.
    pub fn poll_path(&self) -> String {
        format!(
            "/remote/host/{}/poll?since={}&chan={}",
            path_segment(&self.device),
            self.since,
            path_segment(&self.chan)
        )
    }

    /// `POST /api/remote/host/<device>` — what the player is doing, and what the
    /// channel still lacks.
    pub fn publish_path(&self) -> String {
        format!("/remote/host/{}", path_segment(&self.device))
    }

    /// The body of a publish: `state`, the queue and the settings only when they
    /// are due, plus `ack` (the last command this player RAN, which is what keeps
    /// a controller's tap from flickering back).
    pub fn publish_body(
        &self,
        published: &Published,
        queue: Option<&[Value]>,
        settings: Option<&Value>,
    ) -> Value {
        let mut state = json!({
            "index": published.index,
            "playing": published.playing,
            "p": published.p,
            "duration": published.duration,
            "volume": published.volume,
            "muted": published.muted,
            "shuffle": published.shuffle,
            "repeat": published.repeat,
            "status": status_wire(&published.status),
            "track": published.track,
            "context": published.context,
            "fault": published
                .fault
                .as_ref()
                .map(|fault| json!({"n": fault.n, "text": fault.text})),
        });
        // The server stamps `t` (its own clock) and echoes `qv`; sending them
        // would be overwritten anyway.
        if let Some(map) = state.as_object_mut() {
            map.retain(|_, value| !value.is_null());
        }
        let mut body = json!({
            "chan": self.chan,
            "qv": self.qv,
            "sv": self.sv,
            "ack": self.acked,
            "state": state,
        });
        if let Some(queue) = queue {
            body["queue"] = Value::Array(queue.to_vec());
        }
        if let Some(settings) = settings {
            body["settings"] = settings.clone();
        }
        body
    }

    /// Read a poll's answer: the commands to run, who is driving, and whether
    /// this device has to republish everything.
    pub fn absorb_poll(&mut self, answer: &Value) -> Polled {
        let mut polled = Polled::default();
        if !answer
            .get("active")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        {
            polled.ended = true;
            return polled;
        }
        let chan = answer
            .get("chan")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned();
        let reset = answer
            .get("reset")
            .and_then(Value::as_bool)
            .unwrap_or(false)
            || (!chan.is_empty() && chan != self.chan);
        if reset {
            // A channel this launch has not published to (the server restarted):
            // everything goes again and the numbers start over — including the
            // commands it already queued, which is why `since` resets too.
            self.chan = chan;
            self.since = 0;
            self.applied = 0;
            self.acked = 0;
            polled.reset = true;
        } else if !chan.is_empty() {
            self.chan = chan;
        }
        polled.needs_state = reset
            || !answer
                .get("has_state")
                .and_then(Value::as_bool)
                .unwrap_or(true);
        polled.controllers = parse_controllers(answer.get("controllers"));
        let mut highest = self.since;
        for raw in answer
            .get("cmds")
            .and_then(Value::as_array)
            .map(Vec::as_slice)
            .unwrap_or_default()
        {
            let seq = raw.get("seq").and_then(Value::as_u64).unwrap_or(0);
            if seq <= self.applied {
                // Already run (a replayed command after a reload): running it
                // twice would skip twice.
                highest = highest.max(seq);
                continue;
            }
            // Handed over once, whatever a later poll replays. The ack waits for
            // the player to have RUN it: sent now, it would travel with the
            // state from before, and the controller's tap would flicker back.
            highest = highest.max(seq);
            self.applied = seq;
            polled.commands.push(decode_pending(raw));
        }
        self.since = highest;
        polled
    }

    /// The player has run every command up to `seq`: the next publish says so.
    pub fn mark_ran(&mut self, seq: u64) {
        self.acked = self.acked.max(seq.min(self.applied));
    }

    /// Read a publish's answer. `true` when the channel lacks the queue or the
    /// settings and this device must send them again (a restart took them).
    pub fn absorb_publish(&mut self, answer: &Value) -> bool {
        if !answer
            .get("active")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        {
            return false;
        }
        if let Some(chan) = answer.get("chan").and_then(Value::as_str)
            && !chan.is_empty()
        {
            self.chan = chan.to_owned();
        }
        let need_queue = answer
            .get("need_queue")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let need_settings = answer
            .get("need_settings")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        need_queue || need_settings
    }

    /// A new queue version (`host.js`'s `qv`): `<page>.<n>`.
    pub fn bump_queue(&mut self) -> String {
        self.qn += 1;
        self.qv = format!("{}.{}", self.page, self.qn);
        self.qv.clone()
    }

    /// A new settings version.
    pub fn bump_settings(&mut self) -> String {
        self.sn += 1;
        self.sv = format!("{}.{}", self.page, self.sn);
        self.sv.clone()
    }
}

/// The player's status in the SPA's words (`stores.js#playbackStatus`): a player
/// that simply plays or is paused has none to say, and `""` is what the web
/// publishes then. `playing` kept the web controller's equaliser still
/// (`playback.js#playbackIdle`) over a player that was sounding.
fn status_wire(status: &str) -> &str {
    match status {
        "playing" | "paused" | "idle" => "",
        other => other,
    }
}

/// The controller list of a poll's answer.
pub fn parse_controllers(value: Option<&Value>) -> Vec<Controller> {
    value
        .and_then(Value::as_array)
        .map(|rows| {
            rows.iter()
                .filter_map(|row| {
                    Some(Controller {
                        link: row.get("link")?.as_str()?.to_owned(),
                        level: row
                            .get("level")
                            .and_then(Value::as_str)
                            .unwrap_or_default()
                            .to_owned(),
                        label: row
                            .get("label")
                            .and_then(Value::as_str)
                            .unwrap_or_default()
                            .to_owned(),
                    })
                })
                .collect()
        })
        .unwrap_or_default()
}

/// One wire command (`{"seq","op","args","link"}`) as the state machine's own
/// type. `nz_player::Command`'s serde tags ARE the server's op names, so this is
/// the whole decoder.
pub fn decode_command(raw: &Value) -> Option<Command> {
    let op = raw.get("op")?.as_str()?;
    let args = raw.get("args").cloned().unwrap_or_else(|| json!({}));
    let payload = json!({ "op": op, "args": args });
    serde_json::from_value::<Command>(payload).ok()
}

/// One wire command as the thing this device must do: a player command, a
/// mirrored setting, or an op this build ignores.
pub fn decode_pending(raw: &Value) -> Pending {
    let op = raw.get("op").and_then(Value::as_str).unwrap_or_default();
    let args = raw.get("args").cloned().unwrap_or_else(|| json!({}));
    if op == "set" {
        let key = args
            .get("key")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned();
        let value = args.get("value").cloned().unwrap_or(Value::Null);
        // The server already refuses a key the player never published; this is
        // the second half of that rule (`remote.py#_a_set`, 4 KB of JSON).
        let too_big = serde_json::to_string(&value)
            .map(|body| body.len() > 4096)
            .unwrap_or(true);
        // Which keys a build lends is the APP's to say (the phone lends more
        // than the desktop): it answers a key it does not hold by applying
        // nothing.
        if key.is_empty() || too_big {
            return Pending::Ignored(format!("set {key}"));
        }
        return Pending::Setting { key, value };
    }
    match decode_command(raw) {
        Some(command) => Pending::Command(command),
        None => Pending::Ignored(op.to_owned()),
    }
}

/// The fingerprint of a queue as a function of its rows only, for a test.
pub fn queue_values(entries: &[Arc<Entry>]) -> Option<Vec<Value>> {
    let rows: Vec<Value> = entries
        .iter()
        .map(|entry| serde_json::to_value(entry.as_ref()).ok())
        .collect::<Option<Vec<Value>>>()?;
    Some(rows)
}

/// A path segment: the server's own alphabet, and nothing that could steer a
/// request somewhere else (`remote.py#_DEVICE_RE` is the same rule). Public so
/// the controller encodes its query values with the same rule.
pub fn path_segment(value: &str) -> String {
    value
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .collect()
}

/// A query value, percent-encoded (`encodeURIComponent`). Not [`path_segment`],
/// which drops what it does not know: a settings version is `<page>.<n>`, and
/// without its dot it never matched the server's, so every read of the state
/// carried the owner's whole settings again.
pub fn query_value(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || b"-_.~".contains(&byte) {
            out.push(byte as char);
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}

// --- the process's service ---------------------------------------------------

/// One channel's live state, shared between the network task and the app thread.
#[derive(Default)]
struct Shared {
    api: Mutex<Option<Arc<Api>>>,
    /// The local store, for the two keys this service owns (`remote.device`,
    /// `remote.hosted`).
    cache: Mutex<Option<Cache>>,
    runtime: Mutex<Option<tokio::runtime::Handle>>,
    status: Mutex<HostStatus>,
    /// The last state the app handed over.
    view: Mutex<Option<Published>>,
    /// The queue rows to send, and the version they belong to.
    queue: Mutex<Push>,
    /// The settings to send.
    settings: Mutex<Push>,
    /// Commands that arrived on the network task and wait for the app thread.
    /// Taken BEFORE `session` wherever both are, so a drain always knows the
    /// number of the last command it took.
    pending: Mutex<VecDeque<Pending>>,
    /// The number of the last command drained (what `note_applied` acks).
    drained: Mutex<u64>,
    /// The wire session, owned by the network task.
    session: Mutex<Option<Session>>,
    /// Ask the network task to stop (the owner cut every link, or logged out).
    stop: Mutex<bool>,
    /// One poll loop per process, whatever a re-login does.
    looping: Mutex<bool>,
    /// A republish is due (a command ran, a setting changed, the heartbeat).
    publish_due: Mutex<bool>,
    /// The fingerprint of the queue last handed over.
    fingerprint: Mutex<u64>,
    /// When the state was last published (the heartbeat).
    published_at: Mutex<Option<std::time::Instant>>,
    /// The SHAPE last handed over ([`shape_of`]): a publish is due when it
    /// changes, not on every tick.
    shape: Mutex<String>,
    /// The position line last published `(p, playing, at)`: plain progress
    /// follows from it, and only a jump off it (a seek) is news.
    line: Mutex<Option<(f64, bool, std::time::Instant)>>,
    /// Wakes the network task for a publish that is due now, instead of at the
    /// next poll (`host.js#publishSoon`: 80 ms, not a poll period later).
    wake: tokio::sync::Notify,
}

/// What makes a state NEWS (`host.js#watch`'s `key`): the row, the title, the
/// transport, the duration to a tenth, the volume, mute, shuffle, repeat — and
/// the player's status and fault, which the SPA watches as stores of their own.
/// The position is not in it: guests of a line extrapolate.
pub fn shape_of(published: &Published) -> String {
    let track = published
        .track
        .as_ref()
        .and_then(|track| track.get("id"))
        .map(|id| match id {
            Value::String(id) => id.clone(),
            other => other.to_string(),
        })
        .unwrap_or_default();
    format!(
        "{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",
        published.index,
        track,
        published.playing,
        (published.duration * 10.0).round() as i64,
        published.volume,
        published.muted,
        published.shuffle,
        published.repeat,
        published.status,
        published.fault.as_ref().map_or(0, |fault| fault.n),
    )
}

/// Whether a state handed over by the tick must be published (`host.js#watch`):
/// its shape changed, or — same shape, playing — its position left the line last
/// published by more than [`SEEK_JUMP_S`].
pub fn is_news(
    published: &Published,
    shape: &str,
    line: Option<(f64, bool, std::time::Instant)>,
) -> bool {
    if shape_of(published) != shape {
        return true;
    }
    match line {
        Some((p, playing, at)) if published.playing => {
            let expected = p + if playing {
                at.elapsed().as_secs_f64()
            } else {
                0.0
            };
            (published.p - expected).abs() > SEEK_JUMP_S
        }
        _ => false,
    }
}

/// One payload waiting to be sent (`host.js`'s `queueDirty` / `settingsDirty`).
#[derive(Default, Clone)]
struct Push {
    version: String,
    body: Option<Value>,
    sent: String,
}

impl Push {
    fn pending(&self) -> bool {
        self.body.is_some() && self.sent != self.version
    }
}

static SERVICE: OnceLock<RemoteHost> = OnceLock::new();

/// The handle the chip, the sheet and the foreground tick hold. Cheap to clone;
/// the state is behind the process's `OnceLock`, like `nz-offline`'s service.
#[derive(Clone)]
pub struct RemoteHost {
    shared: Arc<Shared>,
}

impl RemoteHost {
    /// The process's service, when one was started.
    pub fn get() -> Option<RemoteHost> {
        SERVICE.get().cloned()
    }

    /// What the chip and the sheet paint.
    pub fn status(&self) -> HostStatus {
        lock(&self.shared.status).clone()
    }

    /// Start the service for this session, once: the client, the runtime and a
    /// fresh wire session (a launch is always "new" to the server, so a restart
    /// republishes everything).
    ///
    /// Asked again while the loops answer (a second link made here), the wire
    /// session stays: a new one has seen no command, and the server replays what
    /// is younger than 8 s to a player that has seen none — a skip ran twice.
    pub fn ensure(
        api: Arc<Api>,
        cache: Cache,
        device: String,
        runtime: tokio::runtime::Handle,
    ) -> RemoteHost {
        let service = SERVICE.get_or_init(|| RemoteHost {
            shared: Arc::new(Shared::default()),
        });
        service.wire(api, cache, device, runtime);
        service.clone()
    }

    fn wire(&self, api: Arc<Api>, cache: Cache, device: String, runtime: tokio::runtime::Handle) {
        *lock(&self.shared.api) = Some(api);
        *lock(&self.shared.runtime) = Some(runtime);
        *lock(&self.shared.cache) = Some(cache);
        let running = self.running();
        let mut session = lock(&self.shared.session);
        let live = running && session.as_ref().is_some_and(|live| live.device == device);
        if !live {
            *session = Some(Session::new(device, page_id()));
        }
    }

    /// This device's id, for the sheet's create call.
    pub fn device(&self) -> String {
        lock(&self.shared.session)
            .as_ref()
            .map(|session| session.device.clone())
            .unwrap_or_default()
    }

    /// Whether the loops are running.
    pub fn running(&self) -> bool {
        *lock(&self.shared.looping)
    }

    /// Hand the player state to the wire: the foreground tick calls this, so the
    /// network task always publishes something recent.
    ///
    /// A publish is due only when the state is NEWS ([`is_news`], the SPA's
    /// rule): the tick hands a state over every 120 ms, and marking each one due
    /// published on every poll — a POST every 0.7-1.5 s while lent, where the SPA
    /// sends one per change plus a heartbeat every 15 s.
    pub fn publish_state(&self, published: Published) {
        let news = {
            let shape = lock(&self.shared.shape);
            is_news(&published, &shape, *lock(&self.shared.line))
        };
        if news {
            *lock(&self.shared.shape) = shape_of(&published);
        }
        *lock(&self.shared.view) = Some(published);
        if news {
            *lock(&self.shared.publish_due) = true;
            self.shared.wake.notify_one();
        }
    }

    /// Whether the store says this device has been lent before (`remote.hosted`).
    pub fn hosted(cache: &Cache) -> bool {
        cache.kv().get::<bool>(HOSTED_KEY).unwrap_or(false)
    }

    /// Remember that this device is lent, so the next launch asks the server
    /// whether a link still points here (`remote.hosted`).
    pub fn note_hosted(cache: &Cache) {
        let _ = cache.kv().set(HOSTED_KEY, &true);
    }

    /// Run the loops for this device (after a link was made, or a link was found
    /// at the session). Idempotent, and it records that this device is lent, so
    /// the next launch resumes without being asked.
    pub fn start(&self) {
        // A link may outlive this process: the next launch asks for it once.
        if let Some(cache) = lock(&self.shared.cache).clone() {
            Self::note_hosted(&cache);
        }
        self.answer();
    }

    /// Answer a controller for as long as there is one, with no link made: one
    /// of the account's own devices took control (« Appareils »).
    pub fn answer(&self) {
        *lock(&self.shared.stop) = false;
        {
            let mut looping = lock(&self.shared.looping);
            if *looping {
                return;
            }
            *looping = true;
        }
        let (Some(api), Some(runtime)) = (
            lock(&self.shared.api).clone(),
            lock(&self.shared.runtime).clone(),
        ) else {
            *lock(&self.shared.looping) = false;
            return;
        };
        let this = self.clone();
        runtime.spawn(async move { this.poll_loop(api).await });
        info!(device = %self.device(), "contrôle à distance : ce lecteur répond");
    }

    /// Stop answering (the owner cut every link, or the server says none is
    /// left). Nothing is sent anywhere afterwards.
    pub fn stop(&self) {
        self.stop_with(None);
    }

    /// Cut every link onto this device — the owner's chip and « Tout couper »,
    /// always within reach. The loops stop BEFORE the answer: nothing is sent on
    /// a link that is being cut.
    pub fn cut_all(&self) {
        let Some(api) = lock(&self.shared.api).clone() else {
            return;
        };
        let Some(runtime) = lock(&self.shared.runtime).clone() else {
            return;
        };
        let device = self.device();
        self.stop();
        runtime.spawn(async move {
            match api.remote_revoke_device(&device).await {
                Ok(()) => info!("liens de contrôle coupés sur ce lecteur"),
                Err(error) => debug!(%error, "coupure des liens de contrôle"),
            }
        });
    }

    /// Ask the server whether a link points here, and start the loops if one
    /// does. The call the session makes at a login, so a restart with a live link
    /// answers again without anybody opening the sheet — and a device that has
    /// never been lent asks nothing at all.
    pub fn resume(&self, hosted_before: bool) {
        if !hosted_before {
            debug!("ce lecteur n'a jamais été prêté : aucune interrogation");
            return;
        }
        let Some(api) = lock(&self.shared.api).clone() else {
            return;
        };
        let Some(runtime) = lock(&self.shared.runtime).clone() else {
            return;
        };
        let this = self.clone();
        runtime.spawn(async move {
            match api.remote_links(Some(&this.device())).await {
                Ok(links) if !links.links.is_empty() => this.start(),
                Ok(_) => debug!("aucun lien de contrôle sur ce lecteur"),
                Err(error) => {
                    // Offline at start: creating a link starts the loops without
                    // asking, so this is not a dead end.
                    debug!(%error, "liens de contrôle illisibles au démarrage");
                }
            }
        });
    }

    // --- the network side ----------------------------------------------------

    /// The poll loop: ask for commands, absorb them, publish what is due, sleep.
    async fn poll_loop(&self, api: Arc<Api>) {
        let mut failures = 0_u32;
        loop {
            if self.stopped() {
                break;
            }
            let Some(path) = lock(&self.shared.session).as_ref().map(Session::poll_path) else {
                break;
            };
            let started = std::time::Instant::now();
            // Bounded like the SPA's (`host.js#poll`, 6 s): a poll that hung on a
            // dead link held the loop under the client's 30 s deadline.
            let answer = tokio::time::timeout(POLL_TIMEOUT, api.get::<Value>(Lane::User, &path))
                .await
                .unwrap_or(Err(ApiError::Offline));
            let polled = match answer {
                Ok(fresh) => {
                    failures = 0;
                    let mut pending = lock(&self.shared.pending);
                    let mut guard = lock(&self.shared.session);
                    match guard.as_mut() {
                        Some(session) => {
                            let mut polled = session.absorb_poll(&fresh.value);
                            pending.extend(polled.commands.drain(..));
                            polled
                        }
                        None => break,
                    }
                }
                Err(error) => {
                    failures += 1;
                    if matches!(error, ApiError::Unauthorized | ApiError::RemoteEnded { .. }) {
                        // The session ended: whatever was lent went with it.
                        self.stop_with(Some(
                            "Session terminée : le contrôle à distance est arrêté.".to_owned(),
                        ));
                        break;
                    }
                    // Offline, a restart, a 5xx: keep asking, less and less
                    // often. The player itself plays on regardless.
                    debug!(%error, "interrogation du contrôle à distance");
                    tokio::time::sleep(backoff(failures)).await;
                    continue;
                }
            };
            if polled.ended {
                self.stop_with(None);
                break;
            }
            if polled.reset {
                // The channel was rebuilt (or this is the first look): the
                // state, the queue and the settings all go again
                // (`host.js#poll`: `queueDirty = settingsDirty = true`). Their
                // bodies are kept for exactly this: wiping them, as this did,
                // sent the first publish with neither — the controller of a
                // fresh loan saw an empty queue until the queue next changed.
                self.resend_all();
            }
            if polled.needs_state {
                *lock(&self.shared.publish_due) = true;
            }
            // Who is driving, for the chip and the fast period.
            let driving = {
                let mut status = lock(&self.shared.status);
                let changed = status.controllers != polled.controllers || !status.active;
                status.controllers = polled.controllers;
                status.active = true;
                status.error = None;
                if changed {
                    status.version += 1;
                }
                !status.controllers.is_empty()
            };
            let heartbeat =
                lock(&self.shared.published_at).is_none_or(|at| at.elapsed() >= HEARTBEAT);
            if heartbeat {
                *lock(&self.shared.publish_due) = true;
            }
            if self.take_publish_due() {
                self.publish(&api).await;
            }
            let period = if driving { FAST_POLL } else { SLOW_POLL };
            // Until the next poll, a change is published when it happens (80 ms
            // later, so a burst of them goes as one), not a poll period late.
            let next = started + period;
            loop {
                let left = next.saturating_duration_since(std::time::Instant::now());
                if left.is_zero() || self.stopped() {
                    break;
                }
                tokio::select! {
                    () = tokio::time::sleep(left) => break,
                    () = self.shared.wake.notified() => {
                        tokio::time::sleep(PUBLISH_SOON).await;
                        if self.stopped() {
                            break;
                        }
                        if self.take_publish_due() {
                            self.publish(&api).await;
                        }
                    }
                }
            }
        }
        *lock(&self.shared.looping) = false;
    }

    fn stopped(&self) -> bool {
        *lock(&self.shared.stop)
    }

    fn take_publish_due(&self) -> bool {
        std::mem::take(&mut *lock(&self.shared.publish_due))
    }

    /// Publish the state, and the queue/settings when they are due.
    async fn publish(&self, api: &Api) {
        // What is read here is the latest state: a change handed over before
        // this instant goes out with it, so its due mark is spent too (the SPA's
        // one `publishSoon` timer for a poll's reset and the first look).
        *lock(&self.shared.publish_due) = false;
        let Some(view) = lock(&self.shared.view).clone() else {
            // Nothing has been handed over yet (the first tick has not run):
            // the next poll asks again.
            *lock(&self.shared.publish_due) = true;
            return;
        };
        // The line is dated when the position is READ, and holds whatever the
        // answer (`host.js#publish`). Dated after the round trip, a link slower
        // than SEEK_JUMP_S read its own line as a seek; left alone by a failure,
        // a real seek stayed "news" on every tick: both posted back to back.
        *lock(&self.shared.line) = Some((view.p, view.playing, std::time::Instant::now()));
        let (queue, sent_queue) = {
            let push = lock(&self.shared.queue);
            let rows = push
                .pending()
                .then(|| push.body.clone())
                .flatten()
                .and_then(|body| body.as_array().cloned());
            (rows, push.version.clone())
        };
        let (settings, sent_settings) = {
            let push = lock(&self.shared.settings);
            (
                push.pending().then(|| push.body.clone()).flatten(),
                push.version.clone(),
            )
        };
        let (path, body) = match lock(&self.shared.session).as_ref() {
            Some(session) => (
                session.publish_path(),
                session.publish_body(&view, queue.as_deref(), settings.as_ref()),
            ),
            None => return,
        };
        let sent = tokio::time::timeout(
            PUBLISH_TIMEOUT,
            api.send::<Value, Value>(Lane::User, reqwest::Method::POST, &path, Some(&body)),
        )
        .await
        .unwrap_or(Err(ApiError::Offline));
        match sent {
            Ok(answer) => {
                let answer = answer.unwrap_or(Value::Null);
                if !answer
                    .get("active")
                    .and_then(Value::as_bool)
                    .unwrap_or(true)
                {
                    self.stop_with(None);
                    return;
                }
                *lock(&self.shared.published_at) = Some(std::time::Instant::now());
                let republish = match lock(&self.shared.session).as_mut() {
                    Some(session) => session.absorb_publish(&answer),
                    None => false,
                };
                if queue.is_some() {
                    let mut push = lock(&self.shared.queue);
                    if push.version == sent_queue {
                        // Sent; the rows are KEPT for a channel that loses them.
                        push.sent = sent_queue;
                    }
                }
                if settings.is_some() {
                    let mut push = lock(&self.shared.settings);
                    if push.version == sent_settings {
                        push.sent = sent_settings;
                    }
                }
                if republish {
                    // A channel that lost what this page sent asks for it again.
                    self.resend_all();
                }
            }
            Err(error) => {
                // The poll loop owns the backoff: its next answer publishes this.
                debug!(%error, "publication de l'état du lecteur");
                *lock(&self.shared.publish_due) = true;
            }
        }
    }

    /// Everything goes out again on the next publish, under new versions: the
    /// state, the queue rows and the settings last handed over.
    fn resend_all(&self) {
        let (qv, sv) = match lock(&self.shared.session).as_mut() {
            Some(session) => (session.bump_queue(), session.bump_settings()),
            None => (String::new(), String::new()),
        };
        for (push, version) in [(&self.shared.queue, qv), (&self.shared.settings, sv)] {
            let mut push = lock(push);
            if push.body.is_some() {
                push.version = version;
                push.sent.clear();
            }
        }
        // The state goes with them because the publish is due; its shape is
        // left as it is, or the very next tick would read it as news and send
        // the same state a second time.
        *lock(&self.shared.publish_due) = true;
    }

    fn stop_with(&self, error: Option<String>) {
        *lock(&self.shared.stop) = true;
        *lock(&self.shared.looping) = false;
        lock(&self.shared.pending).clear();
        {
            let mut status = lock(&self.shared.status);
            status.active = false;
            status.controllers.clear();
            if let Some(error) = error {
                status.error = Some(error);
            }
            status.version += 1;
        }
        if let Some(session) = lock(&self.shared.session).as_mut() {
            session.reset_cursor();
        }
    }

    // --- the app's own side --------------------------------------------------

    /// Take the commands a poll queued: the caller applies them on the thread
    /// that owns the player, then calls [`note_applied`](Self::note_applied).
    pub fn drain_pending(&self) -> Vec<Pending> {
        let mut pending = lock(&self.shared.pending);
        if let Some(session) = lock(&self.shared.session).as_ref() {
            *lock(&self.shared.drained) = session.applied;
        }
        pending.drain(..).collect()
    }

    /// Say that the `ran` commands last drained were applied. Their ack goes out
    /// with the state they made (the caller hands it over in the same step),
    /// [`PUBLISH_SOON`] later like the SPA's (`host.js#poll`, 60 ms).
    pub fn note_applied(&self, ran: usize) {
        if ran == 0 {
            return;
        }
        let drained = *lock(&self.shared.drained);
        if let Some(session) = lock(&self.shared.session).as_mut() {
            session.mark_ran(drained);
        }
        {
            let mut status = lock(&self.shared.status);
            status.applied = drained;
            status.version += 1;
        }
        *lock(&self.shared.publish_due) = true;
        self.shared.wake.notify_one();
    }

    /// The queue's change detector, and the hand-over it triggers. One function
    /// so the state and the rows can never be published out of step; the caller
    /// hands over its own queue (`nz_player`'s `seq()` and `queue()`) every tick
    /// and gets the fingerprint back.
    pub fn hand_over_queue(&self, seq: u64, queue: &[Arc<Entry>]) -> u64 {
        let fingerprint = queue_fingerprint(seq, queue);
        let mut known = lock(&self.shared.fingerprint);
        if *known == fingerprint {
            return 0;
        }
        *known = fingerprint;
        if let Some(rows) = queue_values(queue) {
            let version = match lock(&self.shared.session).as_mut() {
                Some(session) => session.bump_queue(),
                None => String::new(),
            };
            *lock(&self.shared.queue) = Push {
                version,
                body: Some(Value::Array(rows)),
                sent: String::new(),
            };
            // A new queue is news (`host.js`: the key carries `qv`).
            *lock(&self.shared.publish_due) = true;
            self.shared.wake.notify_one();
        }
        fingerprint
    }

    /// Hand the settings to publish (the keys this build mirrors, see
    /// [`settings_snapshot`]), as a new version: the caller says it when one moved,
    /// or when it refused one, so the controller that drew it snaps back.
    pub fn publish_settings(&self, settings: Value) {
        let version = match lock(&self.shared.session).as_mut() {
            Some(session) => session.bump_settings(),
            None => String::new(),
        };
        *lock(&self.shared.settings) = Push {
            version,
            body: Some(settings),
            sent: String::new(),
        };
        *lock(&self.shared.publish_due) = true;
        self.shared.wake.notify_one();
    }

    /// Read the settings from the store and hand them over, once per session and
    /// whenever one of them changes.
    pub fn hand_over_settings(&self, cache: &Cache) {
        self.publish_settings(settings_snapshot(cache));
    }
}

impl Session {
    fn reset_cursor(&mut self) {
        self.since = 0;
        self.applied = 0;
        self.acked = 0;
    }
}

/// `off`, `all`, `one` — the wire's repeat spellings (`remote.py#_clean_state`).
pub fn repeat_wire(repeat: Repeat) -> &'static str {
    match repeat {
        Repeat::Off => "off",
        Repeat::All => "all",
        Repeat::One => "one",
    }
}

/// The backoff of a failing poll, `host.js`'s `1000 · 2^failures`, capped.
pub fn backoff(failures: u32) -> Duration {
    let factor = 1_u64 << failures.min(4);
    Duration::from_millis((1000 * factor).min(RETRY_MAX.as_millis() as u64))
}

/// A page id: the versions this launch sends must differ from the previous
/// launch's, so a restart is always "new" to the server.
pub fn page_id() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.subsec_nanos() as u64)
        .unwrap_or(0);
    format!("{:x}{:x}", std::process::id(), nanos)
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|error| error.into_inner())
}

// --- the settings a controller may change -----------------------------------

/// The device settings a controller MIRRORS, by the SPA's own key names
/// (`lib/remote/settings.js#MIRRORED` intersected with what this build applies).
///
/// Deliberately short, and the server is the gate: `remote.py#_a_set` only
/// accepts a key the player PUBLISHED, so a controller asking for a setting this
/// build does not have is refused there, not silently ignored here. What is
/// missing and why: `viz.*` belongs to the desktop's visualiser settings and the
/// `audio.*` / `fade.*` keys are this build's own — a controller that cannot see
/// those in its own Réglages would never send them either.
pub const MIRRORED: [&str; 5] = [
    "player.quality",
    "podcast.speeds",
    "offline.quality",
    "offline.onlyDownloaded",
    "cache.limit",
];

/// The desktop's `player.quality` value in the SPA's vocabulary (`stores.js`
/// keeps `"FLAC"`, `"OPUS_320"`…), which is what its Réglages show.
pub fn quality_wire(quality: &str) -> &'static str {
    match quality.trim().to_ascii_lowercase().as_str() {
        "flac" => "FLAC",
        "opus_320" | "320" => "OPUS_320",
        "opus_256" | "256" => "OPUS_256",
        "opus_192" | "192" => "OPUS_192",
        "opus_128" | "128" => "OPUS_128",
        "opus_64" | "64" => "OPUS_64",
        _ => "AUTO",
    }
}

/// The rung a controller asked for, or `None` when this player does
/// not know it: the setting then stays as it is.
pub fn parse_quality(value: &Value) -> Option<&'static str> {
    match value.as_str()?.trim().to_ascii_uppercase().as_str() {
        "FLAC" => Some("flac"),
        "AUTO" => Some("auto"),
        "OPUS_320" | "320" => Some("opus_320"),
        "OPUS_256" | "256" => Some("opus_256"),
        "OPUS_192" | "192" => Some("opus_192"),
        "OPUS_128" | "128" => Some("opus_128"),
        "OPUS_64" | "64" => Some("opus_64"),
        _ => None,
    }
}

/// The offline default's French label, from the key D13 stores: the SPA's
/// `offline.quality` vocabulary is `nz_api::Quality`'s, so the wire value is
/// `quality.wire()`'s (`"OPUS_320"`, or FLAC for none).
pub fn offline_quality_wire(raw: &str) -> String {
    // `Quality::wire()` is the `q=` value of a stream URL, where FLAC is the
    // ABSENCE of `q` — that is NOT how a setting is spelled. The store writes
    // "FLAC" out loud (`nz-offline`'s `Settings::write`, "read by a human in
    // `sqlite3` as often as by the code"), so reading it back must spell it out
    // too: `and_then(wire)` with a default turned a person's FLAC into
    // OPUS_320 for every controller that mirrors their settings (SC5's find
    // (b), the desktop's own mirror included).
    match nz_api::Quality::parse(Some(raw)) {
        Some(quality) => quality.wire().unwrap_or("FLAC").to_owned(),
        None => "OPUS_320".to_owned(),
    }
}

/// The settings snapshot a publish carries: the SPA's keys, read from the same
/// `kv` every other screen uses.
pub fn settings_snapshot(cache: &Cache) -> Value {
    let kv = cache.kv();
    let quality = kv
        .get::<String>("playback.quality")
        .unwrap_or_else(|| "auto".to_owned());
    let speeds = kv.get::<Value>("podcast.speeds").unwrap_or(Value::Null);
    let offline_quality = kv
        .get::<String>("offline.quality")
        .unwrap_or_else(|| "opus_320".to_owned());
    let offline_only = kv.get::<bool>("offline.onlyDownloaded").unwrap_or(true);
    let cache_limit = kv.get::<i64>("cache.limit").unwrap_or(1024 * 1024 * 1024);
    json!({
        "player.quality": quality_wire(&quality),
        "podcast.speeds": speeds,
        "offline.quality": offline_quality_wire(&offline_quality),
        "offline.onlyDownloaded": offline_only,
        "cache.limit": cache_limit,
    })
}

/// What one `set` from a controller changed, so the caller can do the part that
/// is its own: the desktop sets its engine's rung and says so in a toast, the
/// phone's player does the same. The `kv` write is here, so the person's own
/// Réglages and a controller's `set` land in ONE place.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Changed {
    /// `player.quality`: the rung to apply at the next track.
    Quality(&'static str),
    /// A key stored in `kv`, named as the log writes it (`offline.quality=FLAC`).
    Stored(String),
}

/// Apply one `set` command from a controller to this device: the same `kv` keys
/// the Réglages screen writes, so the change is the person's own. Returns what
/// changed, for the caller and the log, or `None` when this build cannot honour
/// it (the controller's value then snaps back on the next state read, which is
/// the honest answer).
///
/// `cache` is the caller's store: `None` is a session without one, where only
/// `player.quality` can be honoured (it lives in the player, not the store).
pub fn apply_setting(cache: Option<&Cache>, key: &str, value: &Value) -> Option<Changed> {
    if key == "player.quality" {
        let rung = parse_quality(value)?;
        if let Some(cache) = cache {
            let _ = cache.kv().set("playback.quality", &rung.to_owned());
        }
        // The SPA's chip says the same thing: the rung applies at the next
        // track, so a change during one does not restart it.
        return Some(Changed::Quality(rung));
    }
    let cache = cache?;
    let kv = cache.kv();
    match key {
        "offline.onlyDownloaded" => {
            let flag = value.as_bool()?;
            let _ = kv.set("offline.onlyDownloaded", &flag);
            Some(Changed::Stored(format!("offline.onlyDownloaded={flag}")))
        }
        "cache.limit" => {
            let bytes = value.as_i64()?;
            if bytes <= 0 {
                return None;
            }
            let _ = kv.set("cache.limit", &bytes);
            Some(Changed::Stored(format!("cache.limit={bytes}")))
        }
        "offline.quality" => {
            // D13 stores the WIRE spelling (`Settings::write`: `quality.wire()`,
            // so `OPUS_320` or `FLAC`); every one of the web's six is a
            // download this player can keep.
            let quality = nz_api::Quality::parse(value.as_str())?;
            let wire = quality.wire().unwrap_or("FLAC");
            let _ = kv.set("offline.quality", &wire.to_owned());
            Some(Changed::Stored(format!("offline.quality={wire}")))
        }
        "podcast.speeds" => {
            if !value.is_null() && !value.is_object() {
                return None;
            }
            let _ = kv.set("podcast.speeds", value);
            Some(Changed::Stored("podcast.speeds".to_owned()))
        }
        _ => None,
    }
}

/// Read one mirrored setting as this build holds it (the controller's own `set`
/// diffing): the value in the SPA's shape, read from the one key it lives in.
pub fn mirrored_value(cache: &Cache, key: &str) -> Option<Value> {
    let kv = cache.kv();
    Some(match key {
        "player.quality" => {
            let raw = kv
                .get::<String>("playback.quality")
                .unwrap_or_else(|| "auto".to_owned());
            Value::String(quality_wire(&raw).to_owned())
        }
        "podcast.speeds" => kv.get::<Value>("podcast.speeds")?,
        "offline.quality" => {
            let raw = kv
                .get::<String>("offline.quality")
                .unwrap_or_else(|| "opus_320".to_owned());
            Value::String(offline_quality_wire(&raw))
        }
        "offline.onlyDownloaded" => Value::Bool(kv.get::<bool>("offline.onlyDownloaded")?),
        "cache.limit" => Value::from(kv.get::<i64>("cache.limit")?),
        _ => return None,
    })
}

/// A link's URL, built from the server's ROOT the way `lib/applink.js#shortLink`
/// builds it: a deployment under a path prefix keeps its prefix.
pub fn link_url(api: &Api, token: &str) -> String {
    format!(
        "{}/rc/{}",
        api.base_url(),
        path_segment(token.split('.').next().unwrap_or(token))
    )
}

/// A link row's expiry in French (`RemoteSheet.svelte#expiry`): « Sans limite »,
/// « Expire dans 3 h », or « Expiré ».
pub fn expiry_label(expires: Option<&str>) -> String {
    let Some(raw) = expires else {
        return "Sans limite".to_owned();
    };
    let Ok(then) = parse_iso_seconds(raw) else {
        return "Sans limite".to_owned();
    };
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_secs() as i64)
        .unwrap_or(0);
    let left = then - now;
    if left <= 0 {
        return "Expiré".to_owned();
    }
    left_label(left)
}

/// The time left, ROUNDED as the web rounds it: a link lent for 24 h said 23 h
/// one second later. Sixty minutes are an hour.
fn left_label(seconds: i64) -> String {
    let rounded = |unit: i64| (seconds + unit / 2) / unit;
    match (rounded(60), rounded(3600)) {
        (minutes, _) if minutes < 60 => format!("Expire dans {} min", minutes.max(1)),
        (_, hours) if hours < 48 => format!("Expire dans {hours} h"),
        _ => format!("Expire dans {} j", rounded(86_400)),
    }
}

/// `2026-11-16T21:04:05.123456+00:00` → seconds since the epoch. The server's
/// `isoformat()` carries microseconds and an offset; only the date and the time
/// matter here, and a value this parser does not know simply does not expire.
fn parse_iso_seconds(raw: &str) -> Result<i64, ()> {
    let bytes = raw.as_bytes();
    if bytes.len() < 19 {
        return Err(());
    }
    let number = |from: usize, to: usize| -> Result<i64, ()> {
        raw.get(from..to)
            .and_then(|text| text.parse::<i64>().ok())
            .ok_or(())
    };
    let year = number(0, 4)?;
    let month = number(5, 7)?;
    let day = number(8, 10)?;
    let hour = number(11, 13)?;
    let minute = number(14, 16)?;
    let second = number(17, 19)?;
    Ok(days_from_civil(year, month, day) * 86_400 + hour * 3600 + minute * 60 + second)
}

/// Howard Hinnant's `days_from_civil`: days since 1970-01-01 for a proleptic
/// Gregorian date. Twelve lines instead of a `chrono` dependency.
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = if year >= 0 { year } else { year - 399 } / 400;
    let year_of_era = year - era * 400;
    let month_index = if month > 2 { month - 3 } else { month + 9 };
    let day_of_year = (153 * month_index + 2) / 5 + day - 1;
    let day_of_era = year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year;
    era * 146_097 + day_of_era - 719_468
}

/// One link row as the sheet prints it.
#[derive(Clone, Debug, Default)]
pub struct LinkRow {
    pub id: String,
    pub level: String,
    pub label: String,
    pub controllers: u32,
    pub expiry: String,
    pub url: String,
}

impl LinkRow {
    pub fn from_link(api: &Api, link: &RemoteLink) -> Self {
        Self {
            id: link.id.clone(),
            level: link.level.clone(),
            label: link.label.clone(),
            controllers: link.controllers,
            expiry: expiry_label(link.expires.as_deref()),
            url: link_url(api, &link.token),
        }
    }

    /// `« Complet · pour Léa »` — the sheet's own wording for a link.
    pub fn title(&self) -> String {
        let level = level_label(&self.level);
        if self.label.trim().is_empty() {
            level.to_owned()
        } else {
            format!("{level} · pour {}", self.label.trim())
        }
    }
}

/// `{"link": …}` of a create, read tolerantly.
#[derive(Debug, Clone, Default, Deserialize)]
pub struct Created {
    #[serde(default)]
    pub link: RemoteLink,
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::controller::{Read, parse_queue};
    use crate::testing::{Bench, Scratch, runtime};
    use nz_player::{Effect, PlayerState};

    /// The state one publish carries, from a `PlayerState`: the app builds a
    /// [`Published`] from its own state, and this is the same projection.
    fn snapshot_of_player(player: &PlayerState) -> Published {
        Published {
            index: player.index(),
            playing: player.playing(),
            p: player.current_time(),
            duration: player.duration(),
            volume: player.volume(),
            muted: player.muted(),
            shuffle: player.shuffle(),
            repeat: repeat_wire(player.repeat()).to_owned(),
            status: if player.playing() {
                "playing"
            } else {
                "paused"
            }
            .to_owned(),
            track: player
                .current()
                .and_then(|entry| serde_json::to_value(entry).ok()),
            context: player
                .context()
                .and_then(|context| serde_json::to_value(context).ok()),
            fault: None,
        }
    }

    /// The body the host's service publishes for this player right now.
    fn publish_body(session: &Session, player: &PlayerState) -> Value {
        let rows = queue_values(player.queue());
        session.publish_body(&snapshot_of_player(player), rows.as_deref(), None)
    }

    #[test]
    fn a_device_id_is_one_the_server_takes() {
        let id = fresh_device_id();
        assert_eq!(id.len(), DEVICE_LEN);
        assert!(is_device_id(&id), "{id}");
        assert_ne!(id, fresh_device_id(), "deux identifiants frais diffèrent");
        assert!(!is_device_id("court"));
        assert!(!is_device_id("../../api/evil"));
    }

    #[test]
    fn a_wire_command_becomes_the_state_machines_own_type() {
        // The server's `OPS` and `nz_player::Command`'s serde tags are one
        // vocabulary, so a remote command is DESERIALIZED, never re-dispatched.
        let played = decode_command(&json!({"seq":3,"op":"play_queue","args":{
            "tracks":[{"id":"abc","title":"T","duration":3}],"start":0,"context":null}}))
        .expect("a queue command");
        assert_eq!(played.op(), "play_queue");
        assert_eq!(
            decode_command(&json!({"seq":4,"op":"next"})),
            Some(Command::next())
        );
        assert_eq!(
            decode_command(&json!({"seq":5,"op":"seek","args":{"t":42.5}})),
            Some(Command::seek(42.5))
        );
        assert_eq!(
            decode_command(&json!({"seq":6,"op":"jump","args":{"i":2,"id":"row"}})),
            Some(Command::jump_named(2, "row"))
        );
        // An op this build does not know is skipped, not a crash (rule 7).
        assert_eq!(decode_command(&json!({"seq":7,"op":"teleport"})), None);
    }

    #[test]
    fn a_poll_absorbs_its_commands_once_and_carries_the_cursor() {
        let mut session = Session::new("dev12345", "page1");
        assert_eq!(
            session.poll_path(),
            "/remote/host/dev12345/poll?since=0&chan="
        );
        let polled = session.absorb_poll(&json!({
            "active": true, "chan": "boot1", "reset": true, "seq": 2,
            "cmds": [
                {"seq":1,"op":"next","args":{},"link":"l1"},
                {"seq":2,"op":"pause","args":{},"link":"l1"}
            ],
            "controllers": [{"link":"l1","level":"queue","label":"Léa"}],
            "has_state": false
        }));
        assert!(polled.reset, "a channel this launch has not seen");
        assert!(polled.needs_state);
        assert_eq!(
            polled.commands,
            vec![
                Pending::Command(Command::next()),
                Pending::Command(Command::pause())
            ]
        );
        assert_eq!(polled.controllers[0].label, "Léa");
        assert_eq!(session.applied, 2, "handed over once");
        // The ack waits for the player to have run them, or it would travel with
        // the state from before and the controller's tap would flicker back.
        let ack = |session: &Session| {
            session.publish_body(&Published::default(), None, None)["ack"].clone()
        };
        assert_eq!(ack(&session), 0);
        session.mark_ran(2);
        assert_eq!(ack(&session), 2);
        assert!(session.poll_path().contains("since=2"));
        assert!(session.poll_path().contains("chan=boot1"));

        // The same answer replayed (a reload) does not run twice.
        let again = session.absorb_poll(&json!({
            "active": true, "chan": "boot1", "reset": false, "seq": 2,
            "cmds": [{"seq":2,"op":"pause","args":{},"link":"l1"}],
            "controllers": [], "has_state": true
        }));
        assert!(again.commands.is_empty(), "déjà exécutée : ignorée");
        assert!(!again.reset);
    }

    /// Any well-formed setting reaches the app, which says whether it lends that
    /// key: a whitelist of the desktop's five here swallowed the phone's others.
    #[test]
    fn the_app_decides_which_settings_it_lends() {
        let set = |key: &str, value: Value| {
            decode_pending(&json!({"seq": 1, "op": "set", "args": {"key": key, "value": value}}))
        };
        assert_eq!(
            set("viz.palette", json!("aurora")),
            Pending::Setting {
                key: "viz.palette".to_owned(),
                value: json!("aurora")
            }
        );
        assert_eq!(set("", json!(1)), Pending::Ignored("set ".to_owned()));
        let big = "x".repeat(5000);
        assert!(matches!(set("fx.presets", json!(big)), Pending::Ignored(_)));
        assert_eq!(query_value("1a2b.3"), "1a2b.3");
        assert_eq!(query_value("a b&c"), "a%20b%26c");
    }

    #[test]
    fn no_link_left_ends_the_loops() {
        let mut session = Session::new("dev12345", "page1");
        let polled = session.absorb_poll(&json!({"active": false}));
        assert!(polled.ended);
        assert!(polled.commands.is_empty());
    }

    #[test]
    fn a_publish_announces_a_new_queue_only_when_it_is_due() {
        let mut session = Session::new("dev12345", "page1");
        let published = Published {
            index: 3,
            playing: true,
            p: 12.5,
            duration: 200.0,
            volume: 0.8,
            muted: false,
            shuffle: true,
            repeat: "all".to_owned(),
            status: "playing".to_owned(),
            track: Some(json!({"id":"abc","title":"T"})),
            context: Some(json!({"kind":"album","id":"9"})),
            fault: None,
        };
        let body = session.publish_body(&published, None, None);
        assert_eq!(body["state"]["index"], 3);
        assert_eq!(body["state"]["p"], 12.5);
        assert_eq!(body["state"]["repeat"], "all");
        // A player that simply plays says nothing: any word here stops the web
        // controller's equaliser (`playback.js#playbackIdle`).
        assert_eq!(body["state"]["status"], "");
        assert!(body.get("queue").is_none(), "pas de file : rien n'a bougé");
        assert_eq!(body["ack"], 0);

        let version = session.bump_queue();
        assert_eq!(version, "page1.1");
        let rows = vec![json!({"id":"abc"})];
        let body = session.publish_body(&published, Some(&rows), None);
        assert_eq!(body["queue"][0]["id"], "abc");
        assert_eq!(body["qv"], "page1.1");

        // A channel that lacks what this page sent asks for it again.
        assert!(session.absorb_publish(
            &json!({"active":true,"chan":"boot1","need_queue":true,"need_settings":false})
        ));
        assert!(session.absorb_publish(
            &json!({"active":true,"chan":"boot1","need_queue":false,"need_settings":true})
        ));
        assert!(!session.absorb_publish(
            &json!({"active":true,"chan":"boot1","need_queue":false,"need_settings":false})
        ));
    }

    /// **A title the player gave up on is said on the wire for 15 s**
    /// (`host.js#recentFault`, the web host's contract since #518): `{n, text}`
    /// with `n` counting give-ups, nothing once it is old, nothing for an empty
    /// sentence, and the sentence held to the server's 200 characters.
    #[test]
    fn a_give_up_is_published_as_news_for_fifteen_seconds() {
        let start = std::time::Instant::now();
        let mut news = FaultNews::default();
        assert_eq!(news.recent(start), None, "rien à dire");
        news.note("  ", start);
        assert_eq!(
            news.recent(start),
            None,
            "une phrase vide n'est pas une nouvelle"
        );
        news.note(
            "YouTube est injoignable depuis le serveur : titre passé",
            start,
        );
        let fault = news
            .recent(start + Duration::from_secs(14))
            .expect("encore une nouvelle");
        assert_eq!(fault.n, 1);
        assert_eq!(
            fault.text,
            "YouTube est injoignable depuis le serveur : titre passé"
        );
        assert_eq!(
            news.recent(start + Duration::from_secs(16)),
            None,
            "plus une nouvelle"
        );
        news.note(&"é".repeat(500), start);
        let fault = news.recent(start).expect("la deuxième");
        assert_eq!((fault.n, fault.text.chars().count()), (2, FAULT_TEXT_MAX));

        let session = Session::new("dev12345", "page1");
        let mut published = Published {
            status: "paused".to_owned(),
            repeat: "off".to_owned(),
            ..Published::default()
        };
        let body = session.publish_body(&published, None, None);
        assert!(
            body["state"].get("fault").is_none(),
            "pas de faute : la clé est absente"
        );
        published.fault = news.recent(start);
        let body = session.publish_body(&published, None, None);
        assert_eq!(body["state"]["fault"]["n"], 2);
        assert_eq!(Fault::parse(body["state"].get("fault")), news.recent(start));
        assert_eq!(Fault::parse(Some(&json!({"n": 0, "text": "x"}))), None);
        assert_eq!(Fault::parse(Some(&json!({"n": 3, "text": ""}))), None);
        assert_eq!(Fault::parse(Some(&json!("x"))), None);
    }

    #[test]
    fn a_queue_fingerprint_follows_reorders_and_removals() {
        let entries: Vec<Arc<Entry>> = ["a", "b", "c"]
            .iter()
            .map(|id| Arc::new(Entry::new(*id)))
            .collect();
        let before = queue_fingerprint(0, &entries);
        assert_eq!(before, queue_fingerprint(0, &entries), "stable");
        assert_ne!(
            before,
            queue_fingerprint(1, &entries),
            "un changement de piste"
        );

        let mut swapped = entries.clone();
        swapped.swap(0, 2);
        assert_ne!(
            before,
            queue_fingerprint(0, &swapped),
            "un déplacement change la position, pas seulement l'ensemble"
        );
        let shorter = &entries[..2];
        assert_ne!(before, queue_fingerprint(0, shorter));
    }

    #[test]
    fn the_chip_names_who_is_driving() {
        let mut status = HostStatus::default();
        assert_eq!(status.who(), "");
        status.controllers = vec![Controller {
            link: "l".to_owned(),
            level: "queue".to_owned(),
            label: String::new(),
        }];
        assert_eq!(status.who(), "Contrôlé par 1 appareil");
        assert_eq!(status.level(), Some("File d'attente"));
        status.controllers[0].label = "Léa".to_owned();
        assert_eq!(status.who(), "Contrôlé par Léa");
        status.controllers.push(Controller {
            link: "m".to_owned(),
            level: "full".to_owned(),
            label: "Salon".to_owned(),
        });
        assert_eq!(status.who(), "Contrôlé par Léa et Salon");
        assert_eq!(status.level(), None);
        status.controllers.push(Controller {
            link: "n".to_owned(),
            level: "read".to_owned(),
            label: String::new(),
        });
        assert_eq!(status.who(), "Contrôlé par Léa et 2 autres");
    }

    #[test]
    fn a_link_expiry_reads_in_french() {
        for (seconds, said) in [
            (20, "1 min"),
            (3_599, "1 h"),
            (86_399, "24 h"),
            (7 * 86_400 - 1, "7 j"),
        ] {
            assert_eq!(left_label(seconds), format!("Expire dans {said}"));
        }
        assert_eq!(expiry_label(None), "Sans limite");
        // 2026-11-16T00:00:00Z is in the past for the clock this test runs on in
        // 2026; a far-future date is what the cases need.
        assert!(expiry_label(Some("2099-01-01T00:00:00+00:00")).starts_with("Expire dans"));
        assert_eq!(expiry_label(Some("2001-01-01T00:00:00+00:00")), "Expiré");
        assert_eq!(expiry_label(Some("n'importe quoi")), "Sans limite");
        // The epoch itself decodes exactly (the civil-days helper's own check),
        // and a date the server really sends: `now()` is a UTC ISO string.
        assert_eq!(parse_iso_seconds("1970-01-01T00:00:00Z"), Ok(0));
        assert_eq!(parse_iso_seconds("1970-01-02T00:00:00Z"), Ok(86_400));
        assert_eq!(parse_iso_seconds("2026-11-16T00:00:00Z"), Ok(1_794_787_200));
    }

    #[test]
    fn a_link_url_keeps_the_deployment_path_and_drops_the_mac() {
        // Built, never written out: a `<id>.<mac>` literal is what the secret
        // scanners read as an API key (`security.yaml`'s Gitleaks, measured).
        let token = format!("{}.{}", "id0", "0".repeat(24));
        let api = Api::new("http://192.168.1.20:5000").expect("a client");
        assert_eq!(link_url(&api, &token), "http://192.168.1.20:5000/rc/id0");
        let prefixed = Api::new("https://example.org/neezer").expect("a client");
        assert_eq!(
            link_url(&prefixed, &token),
            "https://example.org/neezer/rc/id0"
        );
    }

    #[test]
    fn the_backoff_stops_at_the_ceiling() {
        assert_eq!(backoff(1), Duration::from_millis(2000));
        assert_eq!(backoff(2), Duration::from_millis(4000));
        assert_eq!(backoff(9), RETRY_MAX);
    }

    #[test]
    fn the_settings_a_controller_mirrors_are_the_ones_this_build_applies() {
        // Every published key has a handler: a key in the snapshot with no
        // `apply_setting` arm would be a setting a controller can see and never
        // change. Each one is driven through the real store, so the two halves
        // (what is published, what is applied) are proven to be the same list.
        let scratch = Scratch::new("mirrored");
        let cache = scratch.cache();
        let cases: [(&str, Value); 5] = [
            ("player.quality", json!("OPUS_128")),
            ("podcast.speeds", json!({"1": 1.25})),
            // FLAC included since SC5's find (b) was fixed here: a stored
            // "FLAC" reads back as "FLAC", never as the OPUS_320 default.
            ("offline.quality", json!("FLAC")),
            ("offline.onlyDownloaded", json!(false)),
            ("cache.limit", json!(512 * 1024 * 1024_i64)),
        ];
        for key in MIRRORED {
            let (_, value) = cases
                .iter()
                .find(|(case, _)| *case == key)
                .unwrap_or_else(|| panic!("{key} est publié sans être applicable"));
            let changed = apply_setting(Some(&cache), key, value)
                .unwrap_or_else(|| panic!("{key} n'a pas de traitement"));
            // The controller sees the value it just set, read back through the
            // same `kv` a Réglages screen writes.
            assert_eq!(
                mirrored_value(&cache, key).as_ref(),
                Some(value),
                "{key} ne se relit pas tel qu'il a été écrit ({changed:?})"
            );
        }
        assert_eq!(quality_wire("opus_320"), "OPUS_320");
        assert_eq!(quality_wire("auto"), "AUTO");
        assert_eq!(parse_quality(&json!("OPUS_128")), Some("opus_128"));
        assert_eq!(parse_quality(&json!("OPUS_999")), None, "unknown: refused");
        for wire in ["OPUS_256", "OPUS_192"] {
            assert!(apply_setting(Some(&cache), "player.quality", &json!(wire)).is_some());
            assert_eq!(mirrored_value(&cache, "player.quality"), Some(json!(wire)));
            assert!(apply_setting(Some(&cache), "offline.quality", &json!(wire)).is_some());
            assert_eq!(mirrored_value(&cache, "offline.quality"), Some(json!(wire)));
        }
        assert_eq!(
            apply_setting(Some(&cache), "offline.quality", &json!("MP3")),
            None
        );
        // A session without a store can still change the player's own rung, and
        // nothing else — the same rule the old `AppState` version had.
        assert_eq!(
            apply_setting(None, "player.quality", &json!("AUTO")),
            Some(Changed::Quality("auto"))
        );
        assert_eq!(apply_setting(None, "cache.limit", &json!(1)), None);
    }

    /// The service's own queue hand-over: the rows are cloned and given a new
    /// version only when the queue really changed (rule 4 on a 120 ms tick), and
    /// a poll's commands are drained once, for the thread that owns the player.
    #[test]
    fn a_queue_is_handed_over_only_when_it_changed() {
        let scratch = Scratch::new("handover");
        let runtime = runtime();
        let api = Api::new("http://127.0.0.1:9").expect("a client");
        let host = RemoteHost::ensure(
            Arc::new(api),
            scratch.cache(),
            "deskdev1".to_owned(),
            runtime.handle().clone(),
        );
        assert_eq!(host.device(), "deskdev1");
        let entries: Vec<Arc<Entry>> = ["a", "b"]
            .iter()
            .map(|id| Arc::new(Entry::new(*id)))
            .collect();

        assert_ne!(
            host.hand_over_queue(0, &entries),
            0,
            "une première file se remet"
        );
        // Asked again with the same queue and the same `seq`: nothing to send,
        // and no new version (rule 4 on a 120 ms tick).
        assert_eq!(host.hand_over_queue(0, &entries), 0, "rien n'a bougé");
        assert_ne!(
            host.hand_over_queue(1, &entries),
            0,
            "un changement de piste se remet"
        );
        assert_ne!(
            host.hand_over_queue(1, &entries[..1]),
            0,
            "une file plus courte diffère"
        );

        // A poll's commands wait for the app's thread, and are taken once.
        assert!(host.drain_pending().is_empty());
        assert_eq!(host.status().applied, 0);
        drop(runtime);
        drop(scratch);
    }

    /// A second link made while this player is driven: the commands it has run are
    /// not run again. The server replays the recent ones to a session that names
    /// no channel, so the cursor and the channel must survive.
    #[test]
    fn a_second_link_does_not_replay_the_commands_already_run() {
        let scratch = Scratch::new("second-link");
        let runtime = runtime();
        let api = Arc::new(Api::new("http://127.0.0.1:9").expect("a client"));
        let host = RemoteHost {
            shared: Arc::new(Shared::default()),
        };
        let wire = |device: &str| {
            host.wire(
                Arc::clone(&api),
                scratch.cache(),
                device.to_owned(),
                runtime.handle().clone(),
            );
        };
        let poll = || {
            let mut session = lock(&host.shared.session);
            let session = session.as_mut().expect("a session");
            // The server's rule (`remote_host_poll`): another channel, or none,
            // is a reset, and a reset replays.
            let reset = session.chan != "boot1";
            let polled = session.absorb_poll(&json!({
                "active": true, "chan": "boot1", "reset": reset, "has_state": true,
                "cmds": [{"seq": 1, "op": "next", "args": {}}],
            }));
            polled.commands.len()
        };
        wire("deskdev1");
        *lock(&host.shared.looping) = true;
        assert_eq!(poll(), 1, "the skip");
        wire("deskdev1");
        assert_eq!(poll(), 0, "the same skip, run twice");
        // Another device, or loops that stopped: a new session, as ever.
        wire("deskdev2");
        assert_eq!(poll(), 1);
        *lock(&host.shared.looping) = false;
        wire("deskdev2");
        assert_eq!(poll(), 1);
    }

    /// **The lot's acceptance (SC5), the controlled half**: a `pause` posted by
    /// the CONTROLLER service reaches the host's channel, is applied to the
    /// owner's player, and comes back as the `ack` the controller reads — the
    /// same three bodies the SPA's `host.js`/`controller.js` exchange.
    ///
    /// Every step is driven by the previous answer, so there is no sleep and no
    /// background task: the controller's `submit` → `flush` → the server, the
    /// host's `Session` poll → publish, then the controller's `read_once` →
    /// `take_read`. Requests: 1 claim, 1 POST `/remote/cmd`, 2 polls, 2 publishes,
    /// 2 reads, 1 queue read — all on `Lane::User`.
    #[test]
    fn a_controllers_pause_reaches_the_host_and_is_acked() {
        let bench = Bench::start();
        let runtime = runtime();
        runtime.block_on(async {
            // -- the owner's player, and its channel -----------------------
            let owner = bench.client();
            owner.login("owner", "Owner1").await.expect("a real login");
            let created = owner
                .remote_create(&json!({
                    "level": "read",
                    "device": "deskdev1",
                    "device_name": "Linux · Neezer",
                    "label": "Le bench",
                    "ttl": 3600,
                }))
                .await
                .expect("a link");
            let token = created.link.token.clone();
            let (mut player, effects) = bench.playing_queue();
            assert!(
                effects
                    .iter()
                    .any(|effect| matches!(effect, Effect::Load { .. })),
                "the owner's queue starts a track"
            );

            let mut session = Session::new("deskdev1", page_id());
            // A channel this launch has not seen: everything goes again.
            let first = owner
                .get::<Value>(Lane::User, &session.poll_path())
                .await
                .expect("a poll")
                .value;
            assert!(session.absorb_poll(&first).reset);
            owner
                .send::<Value, Value>(
                    Lane::User,
                    reqwest::Method::POST,
                    &session.publish_path(),
                    Some(&publish_body(&session, &player)),
                )
                .await
                .expect("a publish")
                .expect("a body");

            // -- the controller: its own client, the claimed link -----------
            let controller_api = bench.client();
            controller_api
                .remote_claim(&token)
                .await
                .expect("the claim");
            let controller = crate::controller::Controller::ensure(
                Arc::new(controller_api.clone()),
                runtime.handle().clone(),
                crate::controller::Grant {
                    level: RemoteLevel::Full,
                    owner: "owner".to_owned(),
                    device: "deskdev1".to_owned(),
                    label: "Salon".to_owned(),
                },
            );
            // Its local view: the owner's queue, as a controller holds it.
            let mut local = PlayerState::new();
            local.apply(Command::play_queue(bench.queue(), 0, None), 0);

            // -- the tap ----------------------------------------------------
            assert_eq!(
                controller.submit(&mut local, Command::pause(), 0),
                crate::controller::Sent::Sent
            );
            assert!(!local.playing(), "le tap répond dans la même image");
            assert_eq!(controller.queued(), 1);
            controller.flush(&controller_api).await;
            assert_eq!(controller.queued(), 0, "la pause est partie");

            // -- the owner's poll carries it, and running it pauses --------
            let poll = owner
                .get::<Value>(Lane::User, &session.poll_path())
                .await
                .expect("a poll")
                .value;
            let polled = session.absorb_poll(&poll);
            assert_eq!(
                polled.commands,
                vec![Pending::Command(Command::pause())],
                "une seule commande, celle du tap"
            );
            for pending in &polled.commands {
                let Pending::Command(command) = pending else {
                    panic!("unexpected {pending:?}");
                };
                player.apply(command.clone(), 0);
            }
            assert!(
                !player.playing(),
                "la pause atteint le lecteur du propriétaire"
            );

            // -- the ack rides the next publish -----------------------------
            session.mark_ran(1);
            owner
                .send::<Value, Value>(
                    Lane::User,
                    reqwest::Method::POST,
                    &session.publish_path(),
                    Some(&publish_body(&session, &player)),
                )
                .await
                .expect("a publish")
                .expect("a body");
            assert_eq!(session.applied, 1, "un accusé pour une commande exécutée");

            // -- and the controller reads it --------------------------------
            assert_eq!(
                controller.read_once(&controller_api).await,
                crate::controller::ReadStep::Read
            );
            assert_eq!(controller.status().phase(), crate::controller::Phase::Live);
            let outcome = controller.take_read(&mut local, 0);
            assert!(
                outcome.adopted,
                "l'état du propriétaire remplace la vue locale"
            );
            assert!(!local.playing(), "le contrôleur voit la pause, en pause");
            let state = controller_api
                .get::<Value>(Lane::User, "/remote/state?sv=")
                .await
                .expect("the state")
                .value;
            assert_eq!(
                state.get("ack").and_then(Value::as_u64),
                Some(1),
                "l'accusé est le dernier numéro exécuté"
            );
        });
    }

    /// The moved D15a bench: a controller's commands reach the owner's engine
    /// within the lot's budget, the ack follows, a restart republishes, and the
    /// owner's cut ends the controller's session.
    ///
    /// The two sides are the SPA's own routes and bodies (`lib/remote/host.js`,
    /// `controller.js`): the host publishes `POST /api/remote/host/<device>`
    /// (state, queue, ack) and polls
    /// `GET /api/remote/host/<device>/poll?since=&chan=`, the controller reads
    /// `GET /api/remote/state` and `GET /api/remote/queue` and posts
    /// `POST /api/remote/cmd`.
    #[test]
    fn a_controllers_command_reaches_the_players_engine_in_under_the_budget() {
        let bench = Bench::start();
        let rt = runtime();
        rt.block_on(async {
            // -- the owner's player, and its channel -----------------------
            let owner = bench.client();
            let me = owner.login("owner", "Owner1").await.expect("a real login");
            assert!(me.user.admin, "the bench's owner is an admin");
            let created = owner
                .remote_create(&json!({
                    "level": "read",
                    "device": "deskdev1",
                    "device_name": "Linux · Neezer",
                    "label": "Le bench",
                    "ttl": 3600,
                }))
                .await
                .expect("a link");
            let token = created.link.token.clone();
            assert!(token.contains('.'), "a capability token");

            let (mut player, effects) = bench.playing_queue();
            assert!(
                effects
                    .iter()
                    .any(|effect| matches!(effect, Effect::Load { .. })),
                "the queue starts a track"
            );

            let mut session = Session::new("deskdev1", page_id());
            let publish = |session: &Session, player: &PlayerState| {
                let published = snapshot_of_player(player);
                let rows = queue_values(player.queue());
                session.publish_body(&published, rows.as_deref(), None)
            };

            // The first poll is a new channel: everything goes again.
            let first = owner
                .get::<Value>(Lane::User, &session.poll_path())
                .await
                .expect("a poll")
                .value;
            let polled = session.absorb_poll(&first);
            assert!(polled.reset, "a channel this launch has not seen");
            assert!(polled.commands.is_empty());
            let answer = owner
                .send::<Value, Value>(
                    Lane::User,
                    reqwest::Method::POST,
                    &session.publish_path(),
                    Some(&publish(&session, &player)),
                )
                .await
                .expect("a publish")
                .expect("a body");
            // The publish CARRIED the queue, so the channel has it: `need_queue`
            // is the server asking for what a publish left out.
            assert!(
                !answer
                    .get("need_queue")
                    .and_then(Value::as_bool)
                    .unwrap_or(true),
                "la file est arrivée avec la première publication"
            );

            // -- the controller: claim, read, command ----------------------
            let controller = bench.client();
            controller.remote_claim(&token).await.expect("the claim");
            let state = controller
                .get::<Value>(Lane::User, "/remote/state?sv=")
                .await
                .expect("the state")
                .value;
            let read = Read::parse(&state);
            assert!(read.online, "the owner's player is answering");
            let snapshot = read.state.clone().expect("a state");
            assert_eq!(snapshot.queue.len(), 1, "the state names the playing track");
            assert_eq!(snapshot.queue[0].title, "Alpha");
            assert!(read.anchor.is_some_and(|anchor| anchor.playing));
            let queue = controller
                .get::<Value>(Lane::User, "/remote/queue")
                .await
                .expect("the queue")
                .value;
            let rows = parse_queue(&queue);
            assert_eq!(rows.len(), bench.queue().len(), "the whole queue crossed");
            assert_eq!(rows[0].title, "Alpha");

            // -- the taps: each POST to the moment the owner's player sounds --
            //
            // The owner's loop polls every FAST_POLL. A tap that lands just
            // BEFORE a poll is the best case (one round trip); one that lands
            // just after waits a whole period, which is the worst case the lot's
            // 1.2 s is about. Both are measured, and the worst is asserted.
            let mut worst = Duration::ZERO;
            let mut best = Duration::from_secs(60);
            for (index, op) in ["next", "prev", "next"].into_iter().enumerate() {
                // The cadence: a whole period has passed since the last poll, as
                // it has for a tap that lands between two of them.
                if index > 0 {
                    tokio::time::sleep(FAST_POLL).await;
                }
                let posted = std::time::Instant::now();
                let answer = controller
                    .send::<Value, Value>(
                        Lane::User,
                        reqwest::Method::POST,
                        "/remote/cmd",
                        Some(&json!({"op": op, "args": {}})),
                    )
                    .await
                    .expect("the command")
                    .expect("a body");
                assert!(answer.get("seq").and_then(Value::as_u64).unwrap_or(0) > 0);
                // Where the tap fell in the cadence: the first one just before a
                // poll (best case), the others right after one (a whole period).
                if index > 0 {
                    tokio::time::sleep(FAST_POLL).await;
                }
                loop {
                    let poll = owner
                        .get::<Value>(Lane::User, &session.poll_path())
                        .await
                        .expect("a poll")
                        .value;
                    let polled = session.absorb_poll(&poll);
                    assert!(!polled.ended);
                    if !polled.commands.is_empty() {
                        for pending in &polled.commands {
                            let Pending::Command(command) = pending else {
                                panic!("unexpected {pending:?}");
                            };
                            // The app applies it through its one transport path;
                            // here the state machine itself, whose `Load` is what
                            // makes sound.
                            let effects = player.apply(command.clone(), 0);
                            assert!(
                                effects
                                    .iter()
                                    .any(|effect| matches!(effect, Effect::Load { .. })),
                                "{op} loads a track: that is the sound"
                            );
                        }
                        let latency = posted.elapsed();
                        worst = worst.max(latency);
                        best = best.min(latency);
                        break;
                    }
                    assert!(
                        posted.elapsed() < Duration::from_secs(5),
                        "the command never arrived"
                    );
                    tokio::time::sleep(FAST_POLL).await;
                }
            }
            eprintln!(
                "commande → son : meilleur {best:?}, pire {worst:?} (période {} ms)",
                FAST_POLL.as_millis()
            );
            assert!(
                worst < Duration::from_millis(1200),
                "commande → son en {worst:?} (budget 1,2 s, période d'interrogation 700 ms)"
            );
            assert_eq!(player.index(), 1, "le deuxième titre du banc");

            // -- the ack: the controller learns its tap landed ---------------
            session.mark_ran(session.applied);
            owner
                .send::<Value, Value>(
                    Lane::User,
                    reqwest::Method::POST,
                    &session.publish_path(),
                    Some(&publish(&session, &player)),
                )
                .await
                .expect("a publish")
                .expect("a body");
            let state = controller
                .get::<Value>(Lane::User, "/remote/state?sv=")
                .await
                .expect("the state")
                .value;
            assert_eq!(
                state.get("ack").and_then(Value::as_u64),
                Some(session.applied),
                "l'accusé est le dernier numéro exécuté"
            );
            assert_eq!(
                state
                    .get("state")
                    .and_then(|state| state.get("index"))
                    .and_then(Value::as_i64),
                Some(1),
                "le contrôleur voit le titre suivant"
            );

            // -- a restart: a new launch republishes everything --------------
            let mut restarted = Session::new("deskdev1", page_id());
            let poll = owner
                .get::<Value>(Lane::User, &restarted.poll_path())
                .await
                .expect("a poll")
                .value;
            let polled = restarted.absorb_poll(&poll);
            assert!(polled.reset, "a new launch is a new channel to the server");
            // A publish that leaves the queue out: the server answers that it
            // lacks it, which is the restart's own cue.
            let body = restarted.publish_body(&snapshot_of_player(&player), None, None);
            let answer = owner
                .send::<Value, Value>(
                    Lane::User,
                    reqwest::Method::POST,
                    &restarted.publish_path(),
                    Some(&body),
                )
                .await
                .expect("a publish")
                .expect("a body");
            assert!(
                answer
                    .get("need_queue")
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
                "the new channel starts empty: it asks for the queue"
            );
            let answer = owner
                .send::<Value, Value>(
                    Lane::User,
                    reqwest::Method::POST,
                    &restarted.publish_path(),
                    Some(&publish(&restarted, &player)),
                )
                .await
                .expect("a publish")
                .expect("a body");
            assert!(
                !answer
                    .get("need_queue")
                    .and_then(Value::as_bool)
                    .unwrap_or(true),
                "the queue is back on the channel"
            );

            // -- the owner cuts: the controller is ended ---------------------
            owner
                .remote_revoke_device("deskdev1")
                .await
                .expect("the cut");
            let poll = owner
                .get::<Value>(Lane::User, &restarted.poll_path())
                .await
                .expect("a poll")
                .value;
            assert!(
                !poll.get("active").and_then(Value::as_bool).unwrap_or(true),
                "plus de lien : le lecteur cesse de répondre"
            );
            let ended = controller
                .get::<Value>(Lane::User, "/remote/state?sv=")
                .await;
            assert!(
                matches!(
                    ended,
                    Err(ApiError::Unauthorized) | Err(ApiError::RemoteEnded { .. })
                ),
                "la session du contrôleur est terminée : {ended:?}"
            );
        });
    }

    /// A seek whose publish fails waits for the next poll: the ticks that follow
    /// it are plain progress, not one more POST every 120 ms on a dead link.
    #[test]
    fn a_failed_publish_waits_for_the_poll_not_the_next_tick() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("a runtime");
        runtime.block_on(async {
            let port = {
                let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("a free port");
                listener.local_addr().expect("its address").port()
            };
            let dead = nz_api::Api::builder(format!("http://127.0.0.1:{port}"))
                .build()
                .expect("a client");
            let host = RemoteHost {
                shared: Arc::new(Shared::default()),
            };
            *lock(&host.shared.session) = Some(Session::new("deskdev1", page_id()));
            let state = |p: f64| Published {
                playing: true,
                p,
                duration: 200.0,
                ..Published::default()
            };
            host.publish_state(state(30.0));
            host.publish(&dead).await;
            host.publish_state(state(90.0));
            host.publish(&dead).await;
            assert!(host.take_publish_due(), "the next poll publishes the seek");
            host.publish_state(state(90.1));
            assert!(!host.take_publish_due(), "a tick after it is not news");
            host.publish_state(state(20.0));
            assert!(host.take_publish_due(), "another seek still is");
        });
    }

    /// The SPA publishes on a change of SHAPE or a seek, never on progress
    /// (`host.js#watch`). The phone's tick hands a state over every 120 ms and
    /// each one used to be marked due: a POST on every poll while lent.
    #[test]
    fn only_a_change_or_a_seek_is_news() {
        let state = Published {
            index: 2,
            playing: true,
            p: 30.0,
            duration: 200.0,
            volume: 0.8,
            repeat: "off".to_owned(),
            status: "playing".to_owned(),
            track: Some(json!({"id": "3000001", "title": "T"})),
            ..Published::default()
        };
        let shape = shape_of(&state);
        let line = Some((30.0, true, std::time::Instant::now()));
        assert!(is_news(&state, "", None), "the first state goes out");
        let mut ticked = state.clone();
        ticked.p = 30.3;
        assert!(
            !is_news(&ticked, &shape, line),
            "plain progress follows from the line"
        );
        let mut seeked = state.clone();
        seeked.p = 90.0;
        assert!(is_news(&seeked, &shape, line), "a seek is news");
        for change in [
            Published {
                playing: false,
                status: "paused".to_owned(),
                ..state.clone()
            },
            Published {
                index: 3,
                track: Some(json!({"id": "3000002"})),
                ..state.clone()
            },
            Published {
                volume: 0.5,
                ..state.clone()
            },
            Published {
                fault: Some(Fault {
                    n: 1,
                    text: "Titre indisponible".to_owned(),
                }),
                ..state.clone()
            },
        ] {
            assert!(is_news(&change, &shape, line), "{change:?}");
        }
        let mut paused = state.clone();
        paused.playing = false;
        paused.p = 500.0;
        assert!(
            !is_news(&paused, &shape_of(&paused), line),
            "a paused position is not compared with a line"
        );
    }
}
