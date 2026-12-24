//! The engine handle: what the app calls, and the threads it hides.
//!
//! Every method returns at once. Anything that can block — opening a stream,
//! probing a container, asking `/stream/<id>/ready` until a seek can land — runs
//! on a loader thread, because rule 4 says a click answers in the same frame and
//! a network open can take a second. The decode threads and the output then do
//! the rest without ever calling back into here.
//!
//! The seek policy is the browser's (`docs/agents/playback.md`, *A seek is
//! answered by the server, or explicitly deferred*): a finished file is seeked
//! in place (locally or with a `Range` request), a source that has to be encoded
//! is reopened with `?start=<seconds>`, and a source that is still being written
//! is awaited by polling the cheap `/ready` route — 1 s, 1.5 s while `streaming`
//! — instead of restarting from 0.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use rtrb::{Producer, PushError};

use crate::clock::AtomicF32;
use crate::crossfade::FadeSettings;
use crate::decode::{self, DecodeError};
use crate::dsp::{Normalization, Settings};
use crate::events::{EngineEvent, EventBus, Preloaded, VoiceInfo, VoiceInfoEntry};
use crate::mixer::{MixerCmd, MixerShared};
use crate::output::{self, ExternalSink, OfflineSink, Output, OutputChoice, OutputInfo};
use crate::party::{PartyCmd, Segment};
use crate::source::{Lane, Quality, SourceError, Spoolers, StreamOpener, spool_path};
use crate::tap::{TAP_FRAMES, Tap, TapReader, TapSlot, TapSubscription};
use crate::trim::{self, Edges, Trim};
use crate::voice::{VoiceConsumer, VoiceMeta, VoiceStatus};
use nscore::dsp::ChainMeter;

/// Everything the engine needs to start. `sample_rate` is a preference: the
/// device's own rate wins when it cannot do this one, and the decode threads
/// resample to whatever the mixer settled on (the rate the device opened at).
#[derive(Clone, Debug)]
pub struct EngineConfig {
    pub sample_rate: u32,
    /// 10 ms at 48 kHz: the PipeWire buffer the callback sees.
    pub period_frames: u32,
    /// The decoded audio a voice may run ahead of the output, in seconds.
    pub ring_seconds: f32,
    pub volume: f32,
    pub device: OutputChoice,
    /// Where a network body is spooled while it arrives. Defaults to
    /// `$XDG_CACHE_HOME/neezer/audio`.
    pub spool_dir: PathBuf,
    /// How long a load at a position keeps polling `/ready` before it fails; a
    /// seek, whose title is heard meanwhile, [`CHASE_LIMITS`] times longer.
    pub seek_poll_limit: Duration,
    /// How many bytes a network source may spool ahead of the decoder. Rule 1
    /// in one number: a prefetched next track stops at this distance instead of
    /// downloading itself whole while the track being heard competes for the
    /// link.
    pub read_ahead_bytes: u64,
}

impl Default for EngineConfig {
    fn default() -> Self {
        Self {
            sample_rate: 48_000,
            period_frames: 480,
            ring_seconds: 0.5,
            volume: 1.0,
            device: OutputChoice::Default,
            spool_dir: default_spool_dir(),
            seek_poll_limit: Duration::from_secs(30),
            read_ahead_bytes: 2 * 1024 * 1024,
        }
    }
}

fn default_spool_dir() -> PathBuf {
    if let Ok(dir) = std::env::var("XDG_CACHE_HOME")
        && !dir.is_empty()
    {
        return PathBuf::from(dir).join("neezer").join("audio");
    }
    if let Ok(home) = std::env::var("HOME")
        && !home.is_empty()
    {
        return PathBuf::from(home)
            .join(".cache")
            .join("neezer")
            .join("audio");
    }
    std::env::temp_dir().join("neezer-audio")
}

/// Why the engine could not do what was asked. Every variant has a sentence the
/// person can read (`docs/agents/desktop.md`, rule 3).
#[derive(Debug)]
pub enum EngineError {
    Source(SourceError),
    Decode(String),
    Output(String),
    /// No track is loaded, so there is nothing to seek in.
    NoTrack,
}

impl std::fmt::Display for EngineError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            EngineError::Source(e) => write!(f, "{e}"),
            EngineError::Decode(m) | EngineError::Output(m) => f.write_str(m),
            EngineError::NoTrack => f.write_str("aucune piste en lecture"),
        }
    }
}

impl std::error::Error for EngineError {}

impl From<SourceError> for EngineError {
    fn from(value: SourceError) -> Self {
        EngineError::Source(value)
    }
}

impl From<DecodeError> for EngineError {
    fn from(value: DecodeError) -> Self {
        EngineError::Decode(value.to_string())
    }
}

/// A loaded voice, before it is handed to the mixer.
struct Built {
    consumer: VoiceConsumer,
    status: Arc<VoiceStatus>,
    generation: u64,
    position_s: f64,
    duration_s: Option<f64>,
}

impl Built {
    fn stop(&self) {
        self.status.stop();
    }
}

/// How far ahead of what is heard a quality change opens the title, in seconds:
/// opened within it, the new voice waits for its turn and nothing is dropped.
const SWITCH_LEAD_S: f64 = 1.5;

/// A quality change not heard by then is abandoned, the voice playing goes on
/// (`Player.svelte#switchQuality`'s own 8 s).
pub const SWITCH_WAIT: Duration = Duration::from_secs(8);

/// `seekplan.js#readiness`: the wait after an answer that was a bad moment.
const CHASE_RETRY: Duration = Duration::from_millis(1_500);

/// A seek is chased this many times longer than a load waits
/// ([`EngineConfig::seek_poll_limit`]): the title is heard meanwhile, 90 s as
/// `Player.svelte#startSeekChase`.
const CHASE_LIMITS: u32 = 3;

/// How a quality change of the title playing ended ([`Engine::switch_quality`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Switched {
    /// Heard at the new quality (or as soon as a paused title goes on).
    Done,
    /// The title goes on at its old quality, the new one is for the next load.
    Failed,
    /// A load, a seek or a newer change came first.
    Superseded,
}

/// What the engine remembers about a voice so it can stop or replace it.
struct Slot {
    status: Arc<VoiceStatus>,
}

/// A preload adopted as the current row's load ([`Engine::adopt_preloading`]).
struct Adopt {
    id: String,
    quality: Quality,
    /// The row generation the preload was asked under (its own `mark`).
    preload_mark: u64,
    /// The load and row generations the adoption took: anything newer (a load,
    /// a seek, a stop, a promotion) supersedes it.
    load_mark: u64,
    row_mark: u64,
}

/// The HEAD of the current row ([`Engine::load_head`]): the track's first
/// seconds, as one finished file the app already holds, played while the rest of
/// the row opens behind it (`Player.svelte#startHeadHandover`).
struct Head {
    id: String,
    quality: Quality,
    bytes: Arc<[u8]>,
    /// Where the head hands over: each voice built from it stops here (its
    /// trim end), and the rest of the row is opened from here (`?start=`).
    at: f64,
    /// The row generation [`Engine::load_head`] took: the rest is wanted while
    /// THIS head is the engine's, whatever else moved the row counter (a next
    /// row dropped is not this row changing).
    token: u64,
    /// The rest must be queued by then, or it is abandoned and the head plays
    /// to its end (the web's 8 s).
    deadline: Instant,
    /// Every voice built from the head: its load, and each seek inside it.
    voices: Vec<u64>,
    /// The rest's voice, once queued behind the head.
    rest: Option<u64>,
}

/// What a voice built from a head is: its row, the quality the row plays at,
/// and where the head hands over (the point its rest opens at).
#[derive(Clone, Debug, PartialEq)]
pub struct HeadVoice {
    pub id: String,
    pub quality: Quality,
    pub at_s: f64,
}

/// A head is not used when the row starts (its silence trim) this close to, or
/// past, the hand-over: the web's `resumeAt < HEAD_SECONDS - 0.5` with its
/// hand-over at `HEAD_SECONDS - 0.3`.
const HEAD_START_MARGIN_S: f64 = 0.2;

/// How long an adopted preload may take to land before the row is opened on
/// the User lane after all: the 1.5 s `nz-lan` gives a peer that does not
/// answer a tapped track's head (`nz_lan::opener::STALL`). An open already in
/// flight usually answers first; one still queued behind the Prefetch gate, or
/// held by a server that yields background requests, must not hold the tap.
pub const ADOPT_WAIT: Duration = Duration::from_millis(1_500);

/// Only the voice THIS engine installed last as current. The mixer owns the
/// real current (it switches on its own at a gapless handover, and the engine
/// reads `current_generation` for that); this is only what to stop when a new
/// load replaces it.
struct State {
    current: Option<Slot>,
}

/// What the app knows about a track before it is played: the server's
/// measurements and the kind of track it is.
///
/// Every field is optional because the app asks the server for them ahead of
/// time (`lib/gaincache.js#primeGains`, `Player.svelte#primeEdgesAround`) and a
/// track whose answer has not arrived yet simply plays un-normalised and
/// untrimmed — never late, never as a verdict about the track (rule 3).
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct TrackMeta {
    /// The server's ReplayGain LOUDNESS (`GET /api/gain/<id>`, or one entry of
    /// `POST /api/gains`), NOT the gain to apply: `dsp::gain_db` turns it into
    /// one with the level the person chose.
    pub loudness: Option<f32>,
    /// Where the audio really starts and stops (`GET /api/audio/edges/<id>?db=`).
    pub edges: Option<Edges>,
    /// The track's own length from the metadata, in seconds: it is what tells a
    /// re-archive's bounds from this file's.
    pub duration_s: Option<f64>,
    /// An episode: no crossfade into or out of it, and the podcast speed
    /// applies (`Player.svelte#edgesFor`, `speed.js`).
    pub podcast: bool,
}

/// The engine, cheap to clone into the UI.
#[derive(Clone)]
pub struct Engine {
    inner: Arc<Inner>,
}

struct Inner {
    cfg: EngineConfig,
    opener: Arc<dyn StreamOpener>,
    shared: Arc<MixerShared>,
    mixer: Mutex<Producer<MixerCmd>>,
    /// The mixer's command ring stayed full for a whole wait: nothing drains it
    /// (a device that stopped calling back). Later commands try once instead of
    /// freezing their caller — the UI thread — for half a second each.
    stalled: AtomicBool,
    /// Milliseconds `send` has slept waiting for room: what a test counts.
    send_waits: AtomicU64,
    events: Arc<EventBus>,
    info: Arc<VoiceInfo>,
    /// The DSP, the speed, the crossfade and the trim: written by the app from
    /// any thread, read by the output callback and the decode threads.
    settings: Arc<Settings>,
    /// The analysis tap, taken once by the app's analysis thread.
    tap: Mutex<Option<TapReader>>,
    /// What the app told us about the tracks around the queue position.
    meta: Mutex<Vec<(String, TrackMeta)>>,
    output: Mutex<Output>,
    out_info: Mutex<OutputInfo>,
    state: Mutex<State>,
    /// The voice queued as the next one, so a manual skip can PROMOTE it
    /// instead of rebuilding it (`skip_to_preloaded`). The event thread clears
    /// it when that voice becomes current (a natural gapless handover).
    preloaded: Arc<Mutex<Option<Preloaded>>>,
    /// Bumped by every `load`/`seek`: a loader whose mark is stale installs
    /// nothing.
    load_gen: AtomicU64,
    /// Bumped by every quality change of the title playing: the last one wins
    /// ([`Engine::switch_quality`]).
    switch_gen: AtomicU64,
    /// The seek (`load_gen`) last given up with the sound going on
    /// ([`Engine::seek_given_up`]).
    given_up: AtomicU64,
    /// Bumped by everything that changes WHICH ROW is current — a load, a
    /// promotion, a stop, a fade-out, a dropped next — and NOT by a seek. A
    /// preload is tied to it: a seek inside the row it follows neither cancels
    /// it nor wipes the voice it built (it did: `land_seek` sent
    /// `InstallNext(None)` and the app never asked again, so the end of a title
    /// the person had scrubbed opened the next one cold — no crossfade, a gap).
    row_gen: AtomicU64,
    /// The preload still OPENING (`preload_next` asked, not installed or failed
    /// yet), so the app can tell "being built" from "lost" (`preloading_id`).
    preloading: Mutex<Option<(String, u64, Quality)>>,
    /// A manual change onto the row whose preload is still OPENING
    /// ([`Engine::adopt_preloading`]): that open becomes the row's load when it
    /// lands, instead of being dropped for a second request.
    adopt: Mutex<Option<Adopt>>,
    /// The current row's head and the rest queued behind it ([`Engine::load_head`]).
    head: Mutex<Option<Head>>,
    /// Asked to drop what the platform's device buffer still holds, on a manual
    /// change ([`Engine::flush_output`]). `None` on every output that does not
    /// queue audio far ahead of the mixer (the desktop's cpal, the tests).
    flush: Mutex<Option<Arc<dyn Fn() + Send + Sync>>>,
    gen_seq: AtomicU64,
    playing: AtomicBool,
    stopped: Arc<AtomicBool>,
    /// Everything asked to stop once, when the engine closes ([`Inner::shutdown`]).
    shut: AtomicBool,
    /// The loader threads this engine started (a load, a preload, a seek). The
    /// engine JOINS them when it closes: each one borrows the app's network
    /// runtime inside `StreamOpener`, and that runtime may not be dropped under
    /// a thread still inside it — tokio panics on a timer polled on a runtime
    /// that is shutting down (`docs/agents/desktop.md`, D13 *Pitfalls*).
    loaders: Mutex<Vec<JoinHandle<()>>>,
    /// The decode threads, with the flag that stops each one. Kept here, not only
    /// in the mixer, so a shutdown can stop every voice — the current one, the
    /// preloaded next one and one in a crossfade — and join them.
    voices: Mutex<Vec<(Arc<VoiceStatus>, JoinHandle<()>)>>,
    /// The spooler threads the network sources started.
    spoolers: Spoolers,
    /// How far a network body may run ahead of the decoder, in bytes. Seeded
    /// from [`EngineConfig::read_ahead_bytes`] and changed through
    /// [`Engine::set_read_ahead_bytes`]: the phone lowers it to 2 MB while the
    /// screen is on and raises it to 32 MB behind a locked screen, so the radio
    /// sleeps between bursts instead of trickling (rule 1), and both happen
    /// WITHOUT rebuilding the engine (which would lose the queue and the clock).
    read_ahead: AtomicU64,
    event_stop: Arc<AtomicBool>,
    event_thread: Mutex<Option<JoinHandle<()>>>,
    /// The listen party's scheduled PCM (`crate::party`), and its own gain.
    party: Mutex<Producer<PartyCmd>>,
    party_gain: Arc<AtomicF32>,
}

/// Where the OUTPUT clock was when it was read: the device instant at which the
/// stream position `position_s` is heard, and how much of what the mixer wrote
/// the device still holds.
///
/// This is what a listen-party guest schedules on: `at_s` is in the audio
/// backend's own monotonic clock (its origin cancels in every difference taken
/// from it), and `position_s` is in seconds of the stream the mixer writes — the
/// domain [`crate::party::Segment::from_s`] lives in.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct OutputClock {
    pub at_s: f64,
    pub position_s: f64,
    pub latency_s: f64,
    /// How many times the device's mapping stepped: a host restarts its line
    /// when this moves, or the guests follow a line that is off by the step.
    pub generation: u64,
}

/// The scheduled-PCM channel of a listen party (see [`crate::party`]).
///
/// Cheap to clone; it holds no audio. Every call posts to the output callback
/// through the same lock-free ring the transport uses, so nothing here waits for
/// the device.
#[derive(Clone)]
pub struct PartyChannel {
    inner: std::sync::Weak<Inner>,
}

impl PartyChannel {
    /// Hand the callback a run of PCM to have HEARD over its own `[from_s, to_s)`
    /// of the output stream. A correction is [`Self::clear`] plus a new segment.
    pub fn schedule(&self, segment: Segment) {
        self.send(PartyCmd::Schedule(segment));
    }

    /// Cut what sounds over one edge and drop everything still to come: a pause,
    /// a skip, a rewind, or a correction too big for a seam.
    pub fn clear(&self) {
        self.send(PartyCmd::Clear);
    }

    /// Drop only what has not begun, so the segment being heard plays out and the
    /// next one lands on the corrected line (a correction inside a seam's worth).
    pub fn clear_future(&self) {
        self.send(PartyCmd::ClearFuture);
    }

    /// The party's own level (the person's `volume` on the party, not the app's).
    pub fn set_gain(&self, gain: f32) {
        if let Some(inner) = self.inner.upgrade() {
            inner.party_gain.store(gain.clamp(0.0, 1.0));
        }
    }

    /// Listen to the party INSTEAD of the local player: the person's voices keep
    /// their position and their queue and are simply not mixed in.
    pub fn take_over(&self, on: bool) {
        self.send(PartyCmd::TakeOver(on));
    }

    /// Give the output back and forget the schedule (leaving the party).
    pub fn close(&self) {
        self.clear();
        self.take_over(false);
    }

    /// Where the OUTPUT clock is, exactly as [`Engine::output_clock`] answers:
    /// a guest schedules on this and needs no other handle on the engine.
    pub fn output_clock(&self) -> OutputClock {
        let Some(inner) = self.inner.upgrade() else {
            return OutputClock::default();
        };
        let (at_s, position_s, latency_s) = inner.shared.clock.output_anchor();
        OutputClock {
            at_s,
            position_s,
            latency_s,
            generation: inner.shared.clock.output_generation(),
        }
    }

    fn send(&self, command: PartyCmd) {
        let Some(inner) = self.inner.upgrade() else {
            return;
        };
        let mut guard = inner.party.lock().expect("party ring poisoned");
        let mut pending = command;
        for _ in 0..50 {
            match guard.push(pending) {
                Ok(()) => return,
                Err(PushError::Full(returned)) => {
                    // The callback drains every buffer (10 ms): half a second of
                    // retries is a device that stopped, and dropping a party
                    // command then is what the next poll repairs.
                    pending = returned;
                    thread::sleep(Duration::from_millis(10));
                }
            }
        }
    }
}

impl Engine {
    /// Start on the real output (PipeWire, then ALSA, then a paced silence
    /// pump when the machine has no sound server).
    pub fn new(cfg: EngineConfig, opener: Arc<dyn StreamOpener>) -> Self {
        Self::build(cfg, opener)
    }

    /// Start with a pull-driven sink the caller renders: what the acceptance
    /// tests use, so a gapless seam does not race a sound card.
    ///
    /// It IS the platform path ([`Engine::new_external`]): the same mixer, the
    /// same clock, the same seam — only the reason for not opening a device
    /// differs.
    pub fn new_offline(cfg: EngineConfig, opener: Arc<dyn StreamOpener>) -> (Self, OfflineSink) {
        let rate = cfg.sample_rate;
        Self::build_external(cfg, opener, "sortie de test", rate)
    }

    /// [`Engine::new_offline`] with a mixer at `device_rate` while `cfg` asks
    /// for another: what the cpal path does on a device that cannot open at the
    /// requested rate. For the tests that prove every voice follows the mixer.
    #[doc(hidden)]
    pub fn new_offline_at_device_rate(
        cfg: EngineConfig,
        opener: Arc<dyn StreamOpener>,
        device_rate: u32,
    ) -> (Self, OfflineSink) {
        Self::build_external(cfg, opener, "sortie de test", device_rate)
    }

    /// Start with an EXTERNAL sink: the platform owns the device — AAudio or
    /// `AudioTrack` on Android, CoreAudio later — and calls
    /// [`ExternalSink::render`] from its own real-time callback.
    ///
    /// The platform must open its device at [`EngineConfig::sample_rate`] (the
    /// decode threads resample every track to it, and the voices are built
    /// before the first callback runs), then say what it really opened with
    /// [`Engine::set_external_output`] — the latency of THAT buffer is what the
    /// clock subtracts. `nz-audio` opens nothing here: on a target without the
    /// `cpal` feature there is no host to open.
    pub fn new_external(cfg: EngineConfig, opener: Arc<dyn StreamOpener>) -> (Self, ExternalSink) {
        let rate = cfg.sample_rate;
        Self::build_external(cfg, opener, "sortie de l'hôte", rate)
    }

    fn build(cfg: EngineConfig, opener: Arc<dyn StreamOpener>) -> Self {
        let _ = std::fs::create_dir_all(&cfg.spool_dir);
        let events = EventBus::new();
        let notes = events.take_note_producer();
        let settings = Settings::new();
        let (tap, reader) = Tap::pair(TAP_FRAMES);
        let (output, shared, mixer, party, party_gain, out_info) = output::start(
            &cfg.device,
            cfg.sample_rate,
            cfg.volume,
            cfg.period_frames,
            Arc::clone(&events),
            notes,
            Arc::clone(&settings),
            tap,
        );
        let info = Arc::new(VoiceInfo::default());
        let preloaded = Arc::new(Mutex::new(None));
        let event_stop = Arc::new(AtomicBool::new(false));
        let event_thread = events.spawn_bridge(
            Arc::clone(&event_stop),
            Arc::clone(&info),
            Arc::clone(&shared),
            Arc::clone(&preloaded),
        );
        let engine = Engine {
            inner: Arc::new(Inner {
                read_ahead: AtomicU64::new(cfg.read_ahead_bytes),
                cfg,
                opener,
                shared,
                mixer: Mutex::new(mixer),
                stalled: AtomicBool::new(false),
                send_waits: AtomicU64::new(0),
                events,
                info,
                settings,
                tap: Mutex::new(Some(reader)),
                meta: Mutex::new(Vec::new()),
                output: Mutex::new(output),
                out_info: Mutex::new(out_info),
                state: Mutex::new(State { current: None }),
                preloaded,
                load_gen: AtomicU64::new(0),
                switch_gen: AtomicU64::new(0),
                given_up: AtomicU64::new(0),
                row_gen: AtomicU64::new(0),
                preloading: Mutex::new(None),
                adopt: Mutex::new(None),
                head: Mutex::new(None),
                flush: Mutex::new(None),
                gen_seq: AtomicU64::new(0),
                playing: AtomicBool::new(false),
                stopped: Arc::new(AtomicBool::new(false)),
                shut: AtomicBool::new(false),
                loaders: Mutex::new(Vec::new()),
                voices: Mutex::new(Vec::new()),
                spoolers: Spoolers::default(),
                event_stop,
                event_thread: Mutex::new(Some(event_thread)),
                party: Mutex::new(party),
                party_gain,
            }),
        };
        engine.inner.emit_output();
        engine
    }

    /// The pull-driven engine: the mixer goes into the sink the caller holds.
    /// `device` is only what `output_info()` answers before the platform's first
    /// [`Engine::set_external_output`].
    fn build_external(
        cfg: EngineConfig,
        opener: Arc<dyn StreamOpener>,
        device: &str,
        mix_rate: u32,
    ) -> (Self, ExternalSink) {
        let _ = std::fs::create_dir_all(&cfg.spool_dir);
        let events = EventBus::new();
        let notes = events.take_note_producer();
        let settings = Settings::new();
        let (tap, reader) = Tap::pair(TAP_FRAMES);
        // `spool_dir` is always the caller's: no `$XDG` default on a phone,
        // where `EngineConfig::default` would land in a directory that does not
        // exist (SC2, docs/agents/mobile.md).
        let (output, sink, shared, mixer, party, party_gain) =
            output::start_external(mix_rate, cfg.volume, notes, Arc::clone(&settings), tap);
        let out_info = OutputInfo {
            device: device.into(),
            sample_rate: mix_rate,
            channels: 2,
            latency_frames: 0,
        };
        let info = Arc::new(VoiceInfo::default());
        let preloaded = Arc::new(Mutex::new(None));
        let event_stop = Arc::new(AtomicBool::new(false));
        let event_thread = events.spawn_bridge(
            Arc::clone(&event_stop),
            Arc::clone(&info),
            Arc::clone(&shared),
            Arc::clone(&preloaded),
        );
        let engine = Engine {
            inner: Arc::new(Inner {
                read_ahead: AtomicU64::new(cfg.read_ahead_bytes),
                cfg,
                opener,
                shared,
                mixer: Mutex::new(mixer),
                stalled: AtomicBool::new(false),
                send_waits: AtomicU64::new(0),
                events,
                info,
                settings,
                tap: Mutex::new(Some(reader)),
                meta: Mutex::new(Vec::new()),
                output: Mutex::new(output),
                out_info: Mutex::new(out_info),
                state: Mutex::new(State { current: None }),
                preloaded,
                load_gen: AtomicU64::new(0),
                switch_gen: AtomicU64::new(0),
                given_up: AtomicU64::new(0),
                row_gen: AtomicU64::new(0),
                preloading: Mutex::new(None),
                adopt: Mutex::new(None),
                head: Mutex::new(None),
                flush: Mutex::new(None),
                gen_seq: AtomicU64::new(0),
                playing: AtomicBool::new(false),
                stopped: Arc::new(AtomicBool::new(false)),
                shut: AtomicBool::new(false),
                loaders: Mutex::new(Vec::new()),
                voices: Mutex::new(Vec::new()),
                spoolers: Spoolers::default(),
                event_stop,
                event_thread: Mutex::new(Some(event_thread)),
                party: Mutex::new(party),
                party_gain,
            }),
        };
        (engine, sink)
    }

    /// Load a track. Returns at once; `Started` says when it is audible.
    pub fn load(&self, id: &str, quality: Quality, start: Option<f64>) {
        let inner = &self.inner;
        let mark = inner.load_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let row = inner.row_gen.fetch_add(1, Ordering::SeqCst) + 1;
        inner.drop_head();
        inner.shared.clock.ask(start.unwrap_or(0.0));
        inner.spawn_load(mark, id.to_string(), quality, start, Some(row));
    }

    /// Load a row from its HEAD — the track's first seconds as one finished
    /// file the app already holds (`GET /api/stream/<id>/head`) — and hand over
    /// to the rest of it before the head runs out: `Player.svelte#startHeadHandover`.
    ///
    /// The head's voice plays at once and stops at `at_s` (its trim end, so it
    /// never fades: a head is not the end of a track). The rest is opened at
    /// the same moment on the User lane as a `?start=<at_s>` slice — directly,
    /// no `/ready` first: the server only has a head for a title it archived,
    /// which is exactly when it can slice — and queued as the mixer's NEXT
    /// voice, so the hand-over is the gapless handover the mixer already makes
    /// at a trim end, in the same buffer. It is not a preload: no skip may
    /// promote it ([`Engine::preloaded_voice`] never names it).
    ///
    /// Every way out is the web's:
    /// - the rest not queued within `wait`: abandoned, the head plays to its
    ///   end, and that end is an `Ended` of a voice [`Engine::head_voice`]
    ///   names — the app continues at `at_s` with [`Engine::load_from`];
    /// - a seek INSIDE the head is answered from its bytes (no request), and
    ///   the rest stays queued; a seek past it is the app's
    ///   [`Engine::load_from`];
    /// - a new load, a stop or a skip drops the head and its rest.
    ///
    /// `false`, with nothing done, when something better is on the device (the
    /// row's whole file in memory or on disk: the engine's own order wins), or
    /// when the row starts (its silence trim) too close to `at_s`. The caller
    /// then loads the row as usual.
    pub fn load_head(
        &self,
        id: &str,
        quality: Quality,
        head: Arc<[u8]>,
        at_s: f64,
        wait: Duration,
    ) -> bool {
        let inner = &self.inner;
        if !(at_s.is_finite() && at_s > 0.0) || head.is_empty() {
            return false;
        }
        if inner.opener.memory(id, quality).is_some() || local_path(inner, id, quality).is_some() {
            return false;
        }
        let start = inner.start_of(id, None);
        if start >= at_s - HEAD_START_MARGIN_S {
            return false;
        }
        let mark = inner.load_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let row = inner.row_gen.fetch_add(1, Ordering::SeqCst) + 1;
        *inner.head.lock().expect("head poisoned") = Some(Head {
            id: id.to_string(),
            quality,
            bytes: Arc::clone(&head),
            at: at_s,
            token: row,
            deadline: Instant::now() + wait,
            voices: Vec::new(),
            rest: None,
        });
        inner.shared.clock.ask(start);
        let loading = Arc::clone(inner);
        let id = id.to_string();
        inner.spawn_loader(format!("nz-head-{mark}"), move || {
            loading.run_head(mark, row, &id, quality, &head, at_s, start);
        });
        true
    }

    /// Load the row from `start_s` as a `?start=` slice opened DIRECTLY (no
    /// `/ready` first), as a new row: what follows a head — its end reached with
    /// no rest queued (`Player.svelte#finishHead`), or a seek past it
    /// (`performSeek`'s head branch). The head and any rest queued behind it are
    /// dropped at once, so the mixer cannot hand over to a rest opened for
    /// another point while this opens. A finished file on the device (the row
    /// fetched whole meanwhile) is still read first.
    pub fn load_from(&self, id: &str, quality: Quality, start_s: f64) {
        let inner = &self.inner;
        let mark = inner.load_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let row = inner.row_gen.fetch_add(1, Ordering::SeqCst) + 1;
        if inner.drop_head() {
            let slot = inner.preloaded.lock().expect("preloaded poisoned");
            if slot.is_none() {
                inner.send(MixerCmd::InstallNext(None));
            }
        }
        let loading = Arc::clone(inner);
        let id = id.to_string();
        let start_s = start_s.max(0.0);
        inner.shared.clock.ask(start_s);
        inner.spawn_loader(format!("nz-from-{mark}"), move || {
            let wanted = || {
                !loading.stopped.load(Ordering::Relaxed)
                    && mark == loading.load_gen.load(Ordering::SeqCst)
            };
            if !wanted() {
                return;
            }
            match guarded_slice(&loading, &id, quality, start_s, &wanted) {
                Ok(mut built) => {
                    // A window of the track: its own length is not the track's,
                    // which the app already shows.
                    built.duration_s = None;
                    loading.install_current(mark, &id, quality, built, Some(row));
                }
                Err(e) => {
                    if mark == loading.load_gen.load(Ordering::SeqCst) {
                        loading.fail(Some(&id), e);
                    }
                }
            }
        });
    }

    /// The voice `generation` was built from the current row's head (its load,
    /// or a seek inside it): its `Ended` is the head running out, never the end
    /// of the track.
    pub fn head_voice(&self, generation: u64) -> Option<HeadVoice> {
        let head = self.inner.head.lock().expect("head poisoned");
        head.as_ref()
            .filter(|head| head.voices.contains(&generation))
            .map(|head| HeadVoice {
                id: head.id.clone(),
                quality: head.quality,
                at_s: head.at,
            })
    }

    /// The voice `generation` is the REST queued behind the current row's head:
    /// its `Started` is the hand-over, not a new start of the row.
    pub fn is_head_rest(&self, generation: u64) -> bool {
        let head = self.inner.head.lock().expect("head poisoned");
        head.as_ref()
            .is_some_and(|head| head.rest == Some(generation))
    }

    /// Silences and drops every voice the mixer holds — the row it was playing,
    /// the outgoing half of a fade and the preloaded next — and emits NO
    /// `Started`/`Ended` for them.
    ///
    /// A queue REPLACEMENT needs this: the old row's voice could end (or its
    /// preloaded neighbour start) after the new queue is in the machine, and both
    /// events would be read against the new queue and advance it. Measured: a
    /// fresh `PlayQueue` over a restored one consumed five rows in 0.2 s. A
    /// manual skip does NOT use it (the preloaded next is the row being skipped
    /// to); the player calls it for a command that replaces the queue or the row
    /// (before the transport resumes the old voice) and again in `play_rows`.
    pub fn stop_current(&self) {
        self.inner.row_gen.fetch_add(1, Ordering::SeqCst);
        self.inner.drop_head();
        self.inner.clear_preloaded();
        self.inner.send(MixerCmd::InstallCurrent(None));
    }

    /// The row still OPENING is no longer wanted (the person already chose
    /// another one, whose own [`Engine::load`] follows): its open is abandoned
    /// and never becomes the voice heard. [`Engine::stop_current`] silences what
    /// the mixer holds; a load in flight is not in the mixer yet, and used to
    /// land after the stop — the row skipped over was heard under the new title.
    pub fn cancel_load(&self) {
        self.inner.load_gen.fetch_add(1, Ordering::SeqCst);
    }

    /// [`Engine::stop_current`] for a MANUAL change with « Adoucir les
    /// changements manuels » on (`fade.onSkip`): the voice playing fades out
    /// over `fade.skipSeconds` from the next buffer instead of being cut dead,
    /// and the voice the next `load` installs rises over the same length under
    /// it — `Player.svelte#startSkipCrossfade`'s overlap, for a row that was not
    /// preloaded. The preloaded next voice is dropped (it belonged to the row
    /// left behind) and, as with a stop, no `Started`/`Ended` is emitted for the
    /// voice fading out: it is no longer the mixer's current one. Without the
    /// setting (or for an episode) the mixer cuts as [`Engine::stop_current`].
    pub fn fade_out_current(&self) {
        self.inner.row_gen.fetch_add(1, Ordering::SeqCst);
        self.inner.drop_head();
        // The fading voice belongs to the MIXER now (it stops it when its ramp
        // ends, or when anything drops it): the next load must not stop its
        // decoder, or the ramp starves after the half second its ring holds.
        let _ = self
            .inner
            .state
            .lock()
            .expect("engine state poisoned")
            .current
            .take();
        let mut slot = self.inner.preloaded.lock().expect("preloaded poisoned");
        slot.take();
        self.inner.send(MixerCmd::FadeOutCurrent);
    }

    /// Drop the queued next voice: the queue has no next row any more (« Vider
    /// la file », the last row reached). Without this the mixer kept the removed
    /// row queued and handed over to it — faded it in, with the crossfade on —
    /// at the end of the title.
    pub fn clear_next(&self) {
        self.inner.row_gen.fetch_add(1, Ordering::SeqCst);
        let mut slot = self.inner.preloaded.lock().expect("preloaded poisoned");
        if slot.take().is_some() {
            self.inner.send(MixerCmd::InstallNext(None));
        }
    }

    /// The highest voice generation this engine has allocated. A caller that
    /// stops the voices records it and ignores every `Started`/`Ended` at or
    /// below: those are voices the stop dropped, and an event already in flight
    /// must not advance the queue the stop prepared.
    pub fn max_generation(&self) -> u64 {
        self.inner.gen_seq.load(Ordering::SeqCst)
    }

    /// Queue the track that follows: decoded up to 0.5 s ahead, then idle, so
    /// the handover is a ring the mixer already has.
    pub fn preload_next(&self, id: &str, quality: Quality) {
        let inner = Arc::clone(&self.inner);
        // The ROW generation, not the load one: a seek in the row this follows
        // must not cancel it (see `row_gen`).
        let mark = inner.row_gen.load(Ordering::SeqCst);
        let id = id.to_string();
        *inner.preloading.lock().expect("preloading poisoned") = Some((id.clone(), mark, quality));
        let loading = Arc::clone(&inner);
        inner.spawn_loader(format!("nz-preload-{id}"), move || {
            // Wanted while the row it follows is current, AND while a manual
            // change adopted it as that change's own load.
            let wanted = || {
                !loading.stopped.load(Ordering::Relaxed)
                    && (mark == loading.row_gen.load(Ordering::SeqCst)
                        || loading.adopted(&id, mark))
            };
            if wanted() {
                match guarded_build(&loading, &id, quality, None, Lane::Prefetch, false, &wanted) {
                    Ok(built) => loading.install_next(mark, &id, quality, built),
                    Err(e) => {
                        // An ADOPTED preload that fails is the tapped row's
                        // load failing to arrive: the row is opened on the User
                        // lane now (a background refusal — a cold track's 503 on
                        // Prefetch — is no verdict on the person's tap).
                        if let Some((load_mark, quality)) = loading.take_adoption(&id, mark) {
                            loading.spawn_load(load_mark, id.clone(), quality, None, None);
                        } else if mark == loading.row_gen.load(Ordering::SeqCst) {
                            // A prefetch that fails is not a verdict about the
                            // track: the app can try again when it becomes
                            // current (rule 3, *A failure to reach a provider is
                            // never a verdict*). It is silent when the engine is
                            // closing, and when a newer load made this one moot.
                            loading.fail(Some(&id), e);
                        }
                    }
                }
            }
            let mut pending = loading.preloading.lock().expect("preloading poisoned");
            if pending
                .as_ref()
                .is_some_and(|(asked, at, _)| *asked == id && *at == mark)
            {
                *pending = None;
            }
        });
    }

    /// The id of the preload still being OPENED (asked, neither installed nor
    /// failed yet), while the row it follows is still the current one.
    pub fn preloading_id(&self) -> Option<String> {
        let mark = self.inner.row_gen.load(Ordering::SeqCst);
        self.inner
            .preloading
            .lock()
            .expect("preloading poisoned")
            .as_ref()
            .filter(|(_, at, _)| *at == mark)
            .map(|(id, _, _)| id.clone())
    }

    /// The id of the voice the last `preload_next` queued, while it is still
    /// queued: `None` once a natural handover consumed it or a newer preload
    /// replaced it.
    pub fn preloaded_id(&self) -> Option<String> {
        self.inner
            .preloaded
            .lock()
            .expect("preloaded poisoned")
            .as_ref()
            .map(|pending| pending.id.clone())
    }

    /// The queued next voice's id AND the quality it was built at, so a manual
    /// skip can promote it whatever rung the app's ladder says now (a voice
    /// already decoded beats a cold open at a slightly different rate).
    pub fn preloaded_voice(&self) -> Option<(String, Quality)> {
        self.inner
            .preloaded
            .lock()
            .expect("preloaded poisoned")
            .as_ref()
            .map(|pending| (pending.id.clone(), pending.quality))
    }

    /// A manual change onto the row whose preload is still OPENING (asked, not
    /// installed yet): that open becomes this row's load. The voice playing is
    /// silenced now — or faded with `soften` (« Adoucir les changements
    /// manuels »), exactly as [`Engine::fade_out_current`] — and the preloaded
    /// voice is installed as the CURRENT one the moment it is built, with its
    /// `Started`, as a load would. No second request is made for the row.
    ///
    /// If the preload fails, or has not landed after [`ADOPT_WAIT`], the row is
    /// opened on the User lane after all (the tap must never wait on a
    /// background request). Anything newer — a load, a seek, a stop, a
    /// promotion — supersedes the adoption.
    ///
    /// `false` when `id` is not the preload being opened for the current row
    /// (the caller then loads it), or when its voice already landed (the caller
    /// promotes it with [`Engine::skip_to_preloaded`]).
    pub fn adopt_preloading(&self, id: &str, soften: bool) -> bool {
        let inner = &self.inner;
        let mut slot = inner.preloaded.lock().expect("preloaded poisoned");
        if slot.as_ref().is_some_and(|pending| pending.id == id) {
            return false;
        }
        let row = inner.row_gen.load(Ordering::SeqCst);
        let quality = {
            let preloading = inner.preloading.lock().expect("preloading poisoned");
            match preloading.as_ref() {
                Some((asked, at, quality)) if asked == id && *at == row => *quality,
                _ => return false,
            }
        };
        let load_mark = inner.load_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let row_mark = inner.row_gen.fetch_add(1, Ordering::SeqCst) + 1;
        inner.drop_head();
        *inner.adopt.lock().expect("adopt poisoned") = Some(Adopt {
            id: id.to_string(),
            quality,
            preload_mark: row,
            load_mark,
            row_mark,
        });
        inner.shared.clock.ask(0.0);
        // A voice queued for ANOTHER row is stale (the silence below drops the
        // mixer's next voice too).
        slot.take();
        if soften && self.is_playing() {
            // The fading voice belongs to the mixer (see `fade_out_current`).
            let _ = inner
                .state
                .lock()
                .expect("engine state poisoned")
                .current
                .take();
            inner.send(MixerCmd::FadeOutCurrent);
        } else {
            inner.send(MixerCmd::InstallCurrent(None));
        }
        drop(slot);
        let waiting = Arc::clone(inner);
        let id = id.to_string();
        inner.spawn_loader(format!("nz-adopt-{id}"), move || {
            if !waiting.poll_wait(ADOPT_WAIT) {
                return;
            }
            if let Some((load_mark, quality)) = waiting.take_adoption(&id, row) {
                tracing::debug!(
                    id,
                    "adopted preload still opening: opening on the User lane"
                );
                waiting.spawn_load(load_mark, id, quality, None, None);
            }
        });
        true
    }

    /// The platform's output registers how to drop what its device buffer still
    /// holds (Android's AAudio queues 0.5–1 s ahead of the mixer); `None`
    /// unregisters it. Nothing else calls it: the desktop's output holds a few
    /// milliseconds and keeps the default no-op.
    pub fn set_output_flush(&self, flush: Option<Arc<dyn Fn() + Send + Sync>>) {
        *self.inner.flush.lock().expect("flush poisoned") = flush;
    }

    /// A MANUAL change is about to be handed to the mixer: the platform output
    /// drops the audio it already holds for the row left behind, so the person
    /// hears the row they chose after the device's restart instead of after the
    /// whole buffer. A no-op when no output registered a flush. The callee
    /// bounds its own wait.
    pub fn flush_output(&self) {
        let flush = self.inner.flush.lock().expect("flush poisoned").clone();
        if let Some(flush) = flush {
            flush();
        }
    }

    /// A manual skip onto the voice `preload_next` ALREADY decoded: when `id`
    /// and `quality` are the ones it was built with, it becomes the current
    /// voice in the mixer in the SAME buffer (the web player's 60 ms cut, no
    /// `Ended` for the row left behind), `Started` is announced exactly like a
    /// load, and no source is opened again.
    ///
    /// `false` when there is no such voice — a different id or quality, a
    /// preload already consumed by a natural handover, or a voice that is
    /// current already — and the caller falls back to [`Engine::load`].
    pub fn skip_to_preloaded(&self, id: &str, quality: Quality) -> bool {
        let Some(preloaded) = self.inner.take_preloaded(id, quality) else {
            return false;
        };
        // The promotion IS a load: a `load` or a `seek` still opening for the
        // row left behind carries the previous mark and would otherwise land
        // over the promoted voice (`install_current` only drops a stale mark),
        // so the speaker played the old row while the queue named this one.
        self.inner.load_gen.fetch_add(1, Ordering::SeqCst);
        self.inner.row_gen.fetch_add(1, Ordering::SeqCst);
        self.inner.drop_head();
        {
            // The voice left behind is NOT stopped here: the mixer keeps it as
            // its outgoing voice for the skip's ramp and stops it when the ramp
            // ends. Stopping its decoder now starved that ramp after the half
            // second its ring held (measured: a 1 s « Adoucir les changements
            // manuels » heard for 0.52 s).
            let mut state = self.inner.state.lock().expect("engine state poisoned");
            state.current = Some(Slot {
                status: Arc::clone(&preloaded.status),
            });
        }
        self.inner.shared.clock.ask(0.0);
        self.inner.send(MixerCmd::PromoteNext {
            generation: preloaded.generation,
        });
        true
    }

    pub fn play(&self) {
        self.inner.playing.store(true, Ordering::SeqCst);
        self.inner.shared.set_paused(false);
    }

    pub fn pause(&self) {
        self.inner.playing.store(false, Ordering::SeqCst);
        self.inner.shared.set_paused(true);
    }

    /// A pause that skips « Adoucir »'s ramp: the output goes silent from the
    /// next buffer (the platform's audio becoming noisy — a headset unplugged,
    /// a Bluetooth sink gone — must not fade out of the phone's speaker).
    pub fn pause_now(&self) {
        self.inner.playing.store(false, Ordering::SeqCst);
        self.inner.shared.set_paused_now();
    }

    pub fn is_playing(&self) -> bool {
        self.inner.playing.load(Ordering::SeqCst) && !self.inner.shared.paused()
    }

    /// Seek in the current track. Applies at once (`Seeked`), or after the
    /// server can answer (`SeekDeferred`, then `Seeked`).
    pub fn seek(&self, position_s: f64) {
        let target = position_s.max(0.0);
        let inner = Arc::clone(&self.inner);
        let mark = inner.load_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let Some((id, quality)) = inner.now_playing() else {
            inner.events.emit(EngineEvent::Error {
                id: None,
                message: EngineError::NoTrack.to_string(),
            });
            return;
        };
        let seeking = Arc::clone(&inner);
        inner.spawn_loader(format!("nz-seek-{mark}"), move || {
            seeking.run_seek(mark, &id, quality, target)
        });
    }

    /// Whether the last seek asked was given up — the server could not answer it
    /// — with the title still heard where it was: its `Seeked` says where that
    /// is, and no `Started` follows (`Player.svelte#startSeekChase`'s way out).
    pub fn seek_given_up(&self) -> bool {
        let last = self.inner.load_gen.load(Ordering::SeqCst);
        last != 0 && self.inner.given_up.load(Ordering::SeqCst) == last
    }

    /// The quality of the voice being heard.
    pub fn playing_quality(&self) -> Option<Quality> {
        self.inner.now_playing().map(|(_, quality)| quality)
    }

    /// The title playing goes on at `quality` (`Player.svelte#switchQuality`):
    /// it is opened a moment ahead of what is heard, on the User lane, while the
    /// voice playing goes on, and takes over where that one has got to. No
    /// event: nothing starts. `done` says how it ended, from another thread,
    /// within [`SWITCH_WAIT`]. A load, a seek or a newer change supersedes it.
    pub fn switch_quality(&self, quality: Quality, done: impl FnOnce(Switched) + Send + 'static) {
        let inner = Arc::clone(&self.inner);
        let mark = inner.load_gen.load(Ordering::SeqCst);
        let turn = inner.switch_gen.fetch_add(1, Ordering::SeqCst) + 1;
        self.inner
            .spawn_loader(format!("nz-switch-{turn}"), move || {
                done(inner.run_switch(mark, turn, quality));
            });
    }

    /// How far a network body may run ahead of the decoder, in bytes. What the
    /// phone calls when the screen goes off (32 MB: the radio sleeps between
    /// bursts instead of trickling for four minutes) and comes back on (2 MB: a
    /// read-ahead must never eat the link the person is using).
    ///
    /// It applies to the NEXT fill of a voice: a body already spooling keeps the
    /// cap it started with, which is what makes the change free — no voice is
    /// restarted, no decoder is rebuilt, the clock does not move. A prefetched
    /// next track stays capped at 512 KiB whatever this says (rule 1).
    pub fn set_read_ahead_bytes(&self, bytes: u64) {
        self.inner.read_ahead.store(bytes, Ordering::SeqCst);
    }

    /// The cap in force right now.
    pub fn read_ahead_bytes(&self) -> u64 {
        self.inner.read_ahead.load(Ordering::SeqCst)
    }

    /// The volume in force.
    pub fn volume(&self) -> f32 {
        self.inner.shared.volume()
    }

    /// The person's volume, 0..=1 in amplitude: a gain BEFORE the EQ (the
    /// limiter stays after it), ramped over 20 ms by the mixer. Never the
    /// system volume: that is the platform's (the hardware keys drive it).
    pub fn set_volume(&self, volume: f32) {
        self.inner.shared.set_volume(volume);
    }

    /// A hard mute after the tone and before the limiter (exact silence after
    /// a 5 ms ramp); the stored volume is kept.
    pub fn set_mute(&self, muted: bool) {
        self.inner.shared.set_muted(muted);
    }

    // -- D6: the web player's sound -------------------------------------------
    //
    // Every setter is a plain atomic store (rule 4: a click answers in the same
    // frame); the callback picks the value up at the top of its next buffer.

    /// Réglages → Lecture's crossfade block (`fade.enabled`, `fade.seconds`,
    /// `fade.onSkip`, `fade.skipSeconds`). The app turns it off while an episode
    /// plays: a podcast is never blended into what follows it.
    pub fn set_fade(&self, fade: FadeSettings) {
        self.inner.settings.set_fade(fade);
    }

    pub fn fade(&self) -> FadeSettings {
        self.inner.settings.fade()
    }

    /// `off` / `low` / `medium` / `high` (`stores.js#normalization`).
    pub fn set_normalization(&self, level: Normalization) {
        self.inner.settings.set_normalization(level);
    }

    pub fn normalization(&self) -> Normalization {
        self.inner.settings.normalization()
    }

    /// One of the ten bands of Réglages → Égaliseur, in dB (±16).
    pub fn set_eq(&self, band: usize, db: f32) {
        self.inner.settings.set_eq(band, db);
    }

    pub fn eq(&self, band: usize) -> f64 {
        self.inner.settings.eq(band)
    }

    /// The bass lift, 0…+16 dB (its compressor follows it, `graph.js`).
    pub fn set_bass(&self, db: f32) {
        self.inner.settings.set_bass(db)
    }

    pub fn bass(&self) -> f64 {
        self.inner.settings.bass()
    }

    /// The mono fold, for the ears only: the analysis tap stays stereo.
    pub fn set_mono(&self, mono: bool) {
        self.inner.settings.set_mono(mono);
    }

    pub fn mono(&self) -> bool {
        self.inner.settings.mono()
    }

    /// −1 hard left … 0 centre … 1 hard right.
    pub fn set_balance(&self, balance: f32) {
        self.inner.settings.set_balance(balance);
    }

    pub fn balance(&self) -> f64 {
        self.inner.settings.balance()
    }

    /// The « Gain » bar in dB, ±20, or « Gain automatique »: what the forecast
    /// asks for each title. Called after the settings it is worked out from.
    pub fn set_preamp(&self, db: f32, auto: bool) {
        self.inner.settings.set_preamp(db, auto);
    }

    /// What the bar adds to a title of this loudness, in dB.
    pub fn preamp_db(&self, loudness: Option<f32>) -> f64 {
        self.inner.settings.preamp_db(loudness)
    }

    /// The loudness of the title playing, when somebody measured it.
    pub fn current_loudness(&self) -> Option<f32> {
        let (id, _) = self.inner.now_playing()?;
        self.inner.meta_of(&id).loudness
    }

    /// The saturation forecast (`forecast.rs`) for a title of this loudness, with
    /// the settings, the gain and the volume in force.
    pub fn forecast(&self, loudness: Option<f32>) -> crate::Forecast {
        crate::forecast::of_settings(&self.inner.settings, loudness, self.inner.shared.volume())
    }

    /// The podcast speed, 0.5–3×, pitch kept. It applies to an episode only
    /// ([`TrackMeta::podcast`]); music always plays at 1× whatever this says.
    pub fn set_speed(&self, speed: f32) {
        self.inner.settings.set_speed(speed);
    }

    pub fn speed(&self) -> f32 {
        self.inner.settings.speed()
    }

    /// What the app knows about a track: its loudness, its measured bounds, and
    /// whether it is an episode. Called before `load`/`preload_next`, and again
    /// when an answer arrives late — the track playing is then trimmed from
    /// where its audio really ends (`Player.svelte#audioEndsAt` reads live too).
    pub fn set_track_meta(&self, id: &str, meta: TrackMeta) {
        self.inner.store_meta(id, meta);
        if let Some((current, _)) = self.inner.now_playing()
            && current == id
            && !self.inner.head_is_playing()
        {
            // A head's voice keeps its own end (the hand-over point): moving
            // it would play past the point its rest starts at.
            let end = trim::trim_for(meta.edges, None, meta.duration_s).end;
            self.inner.send(MixerCmd::SetCurrentEnd(end));
        }
    }

    pub fn track_meta(&self, id: &str) -> TrackMeta {
        self.inner.meta_of(id)
    }

    /// The loudness of the track PLAYING, when it was learned after its voice was
    /// built — which is the one case a gain may move a track mid-play.
    ///
    /// A DELIBERATE level change is that case (`Player.svelte#onNormalizationChange`:
    /// "the one mid-track change the [static-gain] rule doesn't apply to: the user
    /// asked for it"). A gain that merely ARRIVES late is not: the app primes it
    /// before the swap, and a late answer lands with the next voice
    /// ([`Engine::set_track_meta`]) rather than as a jump in the middle of a song.
    ///
    /// `id` is checked the way [`Engine::set_track_meta`] checks it: a call that
    /// races a track change is a no-op, never the next track's level. The gain is
    /// re-derived from the live level on the next buffer and ramped over 10 ms,
    /// never stepped.
    pub fn set_current_loudness(&self, id: &str, loudness: Option<f32>) {
        if let Some((current, _)) = self.inner.now_playing()
            && current == id
        {
            self.inner.send(MixerCmd::SetCurrentLoudness(loudness));
        }
    }

    /// The analysis tap: post-DSP stereo frames, dropped when the reader is
    /// behind. ONE reader per engine — the app's analysis thread takes it once.
    ///
    /// A second view that wants the same sound asks for
    /// [`Engine::subscribe_tap`] instead: since MB12 the tap carries counted
    /// subscriptions, so the visualiser and the equalizer's card can both read
    /// it without stealing each other's frames.
    pub fn tap(&self) -> Option<TapReader> {
        self.inner.tap.lock().expect("tap poisoned").take()
    }

    /// One countable subscription to the analysis tap ([`crate::tap`]): its own
    /// ring, its own drop counter, and nothing pushed into it once it is
    /// dropped (the mixer notices at the next buffer). `None` only when every
    /// slot is taken or the engine is going away.
    pub fn subscribe_tap(&self) -> Option<TapSubscription> {
        self.subscribe_tap_frames(TAP_FRAMES)
    }

    /// [`Engine::subscribe_tap`] with a ring of `frames` instead of
    /// [`TAP_FRAMES`]: the push is one output buffer at a time, so a device
    /// whose callback hands over half a second at once (Android's power-saving
    /// AAudio stream) needs a ring larger than that buffer or it loses most of
    /// every callback. Clamped to [`TAP_FRAMES`]..10 s.
    pub fn subscribe_tap_frames(&self, frames: usize) -> Option<TapSubscription> {
        if self.inner.shut.load(Ordering::SeqCst) {
            return None;
        }
        let frames = frames.clamp(TAP_FRAMES, 480_000);
        let (slot, subscription) = TapSlot::pair(frames);
        // `send` retries for a bounded time and drops the command if the mixer
        // stopped draining (the engine is going away): the subscription then
        // simply receives nothing, and its `dropped()` stays 0.
        self.inner.send(MixerCmd::TapAttach(slot));
        Some(subscription)
    }

    /// Turns the equalizer card's meter on or off (MB12). Off by default, and
    /// off costs the callback exactly nothing: the master chain skips the two
    /// maxima and the two logarithms it would otherwise compute.
    pub fn set_meter(&self, on: bool) {
        self.inner.send(MixerCmd::Meter(on));
        if !on {
            // A card that left must not find a stale number when it comes back:
            // forget the reading in the same call that stops measuring it.
            self.inner.shared.clear_meter();
        }
    }

    /// The last buffer's meter reading (`saturation.js`'s peak and limiter
    /// reduction). Cheap: two atomic loads.
    pub fn chain_meter(&self) -> ChainMeter {
        self.inner.shared.meter()
    }

    /// Switch the output device without stopping the music: the mixer is handed
    /// to the new stream. `None` is the host's default.
    pub fn set_output_device(&self, device: Option<&str>) -> Result<(), EngineError> {
        let choice = match device {
            Some(name) => OutputChoice::named(name),
            None => OutputChoice::Default,
        };
        self.inner
            .output
            .lock()
            .expect("output poisoned")
            .set_device(choice)
            .map_err(|e| EngineError::Output(e.to_string()))
    }

    /// Seconds of the current track that have reached the speakers.
    pub fn position(&self) -> f64 {
        self.inner.shared.clock.position()
    }

    /// Where the row `id` is, read on its OWN voice — playing, stopped or cut
    /// by a failure. `None` when it has none: still opening, played to its end,
    /// or another row's voice took over. **What anything written about a row
    /// reads** (a retry, a saved queue, an episode's progress).
    pub fn position_of(&self, id: &str) -> Option<f64> {
        let clock = &self.inner.shared.clock;
        let voice = clock.voice()?;
        if self.inner.info.get(voice)?.id != id {
            return None;
        }
        let position = clock.position();
        // The voice changed under this reading: it is nobody's.
        (clock.voice() == Some(voice)).then_some(position)
    }

    /// What the platform's device really is — its rate, its channel count and,
    /// above all, how many frames it holds after a callback returns. Called by a
    /// platform output ([`Engine::new_external`]) whenever it opens or re-opens
    /// its device, because the latency is the one number the engine cannot
    /// guess: the position is `rendered frames − latency_frames`, exactly as on
    /// the cpal path, and a route change (a headset plugged in, a Bluetooth
    /// sink) calls this again.
    ///
    /// The device must be at [`EngineConfig::sample_rate`]; the voices were
    /// decoded at it before the first callback. A different rate is recorded as
    /// asked — it is what `output_info()` and Réglages show — but the mix is
    /// still produced at the engine's rate.
    pub fn set_external_output(&self, info: OutputInfo) {
        if info.sample_rate != self.inner.mix_rate() {
            tracing::warn!(
                target: "nz_audio",
                opened = info.sample_rate,
                engine = self.inner.mix_rate(),
                "la sortie de l'hôte n'a pas le taux du moteur : le mix reste au taux du moteur"
            );
        }
        self.inner
            .shared
            .clock
            .set_latency_frames(info.latency_frames);
        *self.inner.out_info.lock().expect("output info poisoned") = info;
        self.inner.emit_output();
    }

    /// The platform's own xrun counter — AAudio's `getXRunCount`, `AudioTrack`'s
    /// `getUnderrunCount` — a TOTAL since the device opened, not a delta. It is
    /// added to the mixer's own starvation count so `underruns()` is the one
    /// number the person's « Réglages » page shows: what they actually heard
    /// stutter, whatever missed the deadline.
    pub fn note_underruns(&self, total: u64) {
        self.inner.shared.set_device_underruns(total);
    }

    pub fn events(&self) -> Receiver<EngineEvent> {
        self.inner.events.subscribe()
    }

    pub fn underruns(&self) -> u64 {
        self.inner.shared.underruns()
    }

    /// The device's own xruns alone, the mixer's starvations excluded: tells a
    /// late output (the platform missed its deadline) from a late decoder.
    pub fn device_underruns(&self) -> u64 {
        self.inner.shared.device_underruns()
    }

    pub fn output_info(&self) -> OutputInfo {
        self.inner
            .output
            .lock()
            .expect("output poisoned")
            .info()
            .unwrap_or_else(|| {
                self.inner
                    .out_info
                    .lock()
                    .expect("output info poisoned")
                    .clone()
            })
    }

    /// The id of the track the mixer is playing (or about to), if any. Read
    /// from the mixer's own current voice, so it is right after a gapless
    /// handover too.
    pub fn current_id(&self) -> Option<String> {
        self.inner.now_playing().map(|(id, _)| id)
    }

    /// Stop every thread this engine started, and WAIT for them.
    ///
    /// The app must call this — through [`EngineHandle::shutdown`] or straight
    /// here — before it drops the tokio runtime its [`StreamOpener`] borrows
    /// with `Handle::block_on`: tokio panics when a timer is polled on a runtime
    /// that is shutting down. Idempotent, and safe to call from any thread; no
    /// audio is heard afterwards.
    pub fn shutdown(&self) {
        self.inner.shutdown();
    }

    /// A handle that survives the app dropping the [`Engine`] itself: the close
    /// path keeps one so it can still stop and join the engine's threads.
    pub fn handle(&self) -> EngineHandle {
        EngineHandle(Arc::downgrade(&self.inner))
    }

    /// The OUTPUT clock, as the device reported it on its last callback: the
    /// instant `at_s` at which the stream position `position_s` is heard, and the
    /// latency the device still holds. What a listen-party guest schedules on and
    /// what a party host publishes its anchor from — a device timestamp, which is
    /// better than a browser's `performance.now()` (D15b).
    ///
    /// `None` only when no callback has run yet; an offline sink answers with the
    /// stream as its own clock (`at_s == position_s`).
    pub fn output_clock(&self) -> OutputClock {
        let (at_s, position_s, latency_s) = self.inner.shared.clock.output_anchor();
        OutputClock {
            at_s,
            position_s,
            latency_s,
            generation: self.inner.shared.clock.output_generation(),
        }
    }

    /// This machine's scheduled-PCM channel: what a listen-party guest plays
    /// (`crate::party`). It goes through the same DSP chain, volume and tap as a
    /// track, and [`PartyChannel::take_over`] stops the local voices from being
    /// mixed under it.
    pub fn party(&self) -> PartyChannel {
        PartyChannel {
            inner: Arc::downgrade(&self.inner),
        }
    }
}

/// A weak reference to a running engine, for the app's close path.
///
/// It is deliberately WEAK: the app holds it in a process-wide registry (the
/// same place `NetRuntime` lives), and a strong reference there would keep the
/// engine — and its threads — alive for the life of the process.
#[derive(Clone)]
pub struct EngineHandle(std::sync::Weak<Inner>);

impl EngineHandle {
    /// Is the engine still alive? A handle whose engine went away has nothing
    /// left to join.
    pub fn is_alive(&self) -> bool {
        self.0.strong_count() > 0
    }

    /// Stop and join the engine's threads; a no-op if it is already gone.
    pub fn shutdown(&self) {
        if let Some(inner) = self.0.upgrade() {
            inner.shutdown();
        }
    }
}

impl Inner {
    fn emit_output(&self) {
        let info = self.out_info.lock().expect("output info poisoned").clone();
        self.events.emit(EngineEvent::OutputChanged {
            device: info.device,
            sample_rate: info.sample_rate,
        });
    }

    /// The app's last word on a track. Bounded like the voice table: a long
    /// session must not grow it forever, and the entry for a track three hours
    /// ago is not one any voice will be built from again.
    fn store_meta(&self, id: &str, meta: TrackMeta) {
        let mut entries = self.meta.lock().expect("track meta poisoned");
        if let Some((_, slot)) = entries.iter_mut().find(|(key, _)| key == id) {
            *slot = meta;
            return;
        }
        entries.push((id.to_string(), meta));
        if entries.len() > 512 {
            let drop_to = entries.len() - 256;
            entries.drain(..drop_to);
        }
    }

    fn meta_of(&self, id: &str) -> TrackMeta {
        self.meta
            .lock()
            .expect("track meta poisoned")
            .iter()
            .rev()
            .find(|(key, _)| key == id)
            .map(|(_, meta)| *meta)
            .unwrap_or_default()
    }

    /// The track the mixer is actually playing: its generation, then the table
    /// that names it. After a gapless switch this is the NEXT track, which the
    /// engine's installed-current bookkeeping no longer represents.
    fn now_playing(&self) -> Option<(String, Quality)> {
        let generation = self.shared.current_generation();
        if generation == 0 {
            return None;
        }
        self.info
            .get(generation)
            .map(|entry| (entry.id, entry.quality))
    }

    /// The rate the MIXER runs at, which every voice is resampled to. It is the
    /// rate the device really opened with (a 44.1 kHz-only card makes it
    /// 44 100 whatever [`EngineConfig::sample_rate`] asked), fixed for the
    /// mixer's life: decoding at the requested rate instead played every track
    /// 8 % slow and 1.4 semitones flat on such a card (DESKCRATES02-01).
    fn mix_rate(&self) -> u32 {
        self.shared.clock.sample_rate()
    }

    fn next_gen(&self) -> u64 {
        self.gen_seq.fetch_add(1, Ordering::SeqCst) + 1
    }

    /// Forget the queued next voice. Its decoder (if any) is stopped by the
    /// mixer's own `InstallNext(None)`/`InstallCurrent(None)`; dropping the
    /// status here only ends the engine's bookkeeping.
    fn clear_preloaded(&self) {
        let _ = self.preloaded.lock().expect("preloaded poisoned").take();
    }

    /// The queued next voice, when it is the one `id`/`quality` name AND it is
    /// still promotable. A voice that is already the mixer's current one cannot
    /// be (a natural handover happened, and the event thread may not have
    /// cleared the record yet); the caller falls back to a real load.
    fn take_preloaded(&self, id: &str, quality: Quality) -> Option<Preloaded> {
        let mut slot = self.preloaded.lock().expect("preloaded poisoned");
        let pending = slot.as_ref()?;
        if pending.id != id || pending.quality != quality {
            return None;
        }
        if self.shared.current_generation() == pending.generation {
            return None;
        }
        slot.take()
    }

    fn send(&self, command: MixerCmd) {
        let mut guard = self.mixer.lock().expect("mixer poisoned");
        let mut pending = command;
        // A ring that already stayed full once is not waited on again until
        // something drains it: one freeze of 0.5 s at most, not one per command
        // (DESKCRATES02-02).
        let tries = if self.stalled.load(Ordering::Acquire) {
            1
        } else {
            500
        };
        for attempt in 0..tries {
            match guard.push(pending) {
                Ok(()) => {
                    self.stalled.store(false, Ordering::Release);
                    return;
                }
                Err(PushError::Full(returned)) => {
                    pending = returned;
                    if attempt + 1 < tries {
                        self.send_waits.fetch_add(1, Ordering::Relaxed);
                        thread::sleep(Duration::from_millis(1));
                    }
                }
            }
        }
        // Nothing drains the ring: the engine is going away, or the device
        // stopped calling back. The command is dropped (the next state the app
        // sends repairs it) and the caller is not held any longer.
        self.stalled.store(true, Ordering::Release);
        tracing::warn!(target: "nz_audio", "la sortie audio ne lit plus ses commandes");
    }

    fn fail(&self, id: Option<&str>, error: EngineError) {
        // A thread that returns BECAUSE the engine is closing has nothing to
        // report: the app is going away, and "application fermée" is not a
        // verdict about the track (`docs/agents/desktop.md`, rule 3).
        if self.shut.load(Ordering::SeqCst) {
            return;
        }
        self.events.emit(EngineEvent::Error {
            id: id.map(str::to_string),
            message: error.to_string(),
        });
    }

    /// `row` is the load's own row generation: a preloaded voice ASKED before
    /// it belongs to the row this load replaces and is wiped, one asked after
    /// it (the `PreloadNext` that follows the `Load`, which may land FIRST when
    /// it reads the play cache while this opens the network) is kept. `None` is
    /// a seek: the same row, whose next voice stays.
    fn install_current(
        &self,
        mark: u64,
        id: &str,
        quality: Quality,
        built: Built,
        row: Option<u64>,
    ) {
        if self.stopped.load(Ordering::Relaxed) || mark != self.load_gen.load(Ordering::SeqCst) {
            built.stop();
            return;
        }
        self.info.insert(
            built.generation,
            VoiceInfoEntry {
                id: id.to_string(),
                quality,
                start_s: built.position_s,
                duration_s: built.duration_s,
            },
        );
        let mut state = self.state.lock().expect("engine state poisoned");
        if let Some(old) = state.current.replace(Slot {
            status: Arc::clone(&built.status),
        }) {
            old.status.stop();
        }
        drop(state);
        // Whatever was preloaded belongs to the old queue position: playing it
        // now would jump the queue. The mixer's next voice and the engine's
        // record of it change TOGETHER, under the record's lock, against
        // `install_next`: interleaved, a preload landed in the mixer and was
        // wiped from it while its record survived, and the skip that promoted
        // that record changed nothing in the mixer (the queue named the row, the
        // speaker kept the old one).
        if let Some(row) = row {
            let mut slot = self.preloaded.lock().expect("preloaded poisoned");
            if slot.as_ref().is_none_or(|pending| pending.mark < row) {
                self.send(MixerCmd::InstallNext(None));
                slot.take();
            }
        }
        self.send(MixerCmd::InstallCurrent(Some(built.consumer)));
        if self.playing.load(Ordering::SeqCst) {
            self.shared.set_paused(false);
        }
    }

    fn install_next(&self, mark: u64, id: &str, quality: Quality, built: Built) {
        // The check, the mixer command and the record are ONE step under the
        // record's lock (see `install_current`).
        let mut slot = self.preloaded.lock().expect("preloaded poisoned");
        if self.stopped.load(Ordering::Relaxed) {
            built.stop();
            return;
        }
        // A manual change adopted this preload as its own load: the voice is the
        // CURRENT one now, exactly as the load it replaced would have installed
        // it (`Started` follows), and the next voice the app already queued for
        // the row after stays (`row: None`).
        if let Some((load_mark, quality)) = self.take_adoption(id, mark) {
            drop(slot);
            self.install_current(load_mark, id, quality, built, None);
            return;
        }
        if mark != self.row_gen.load(Ordering::SeqCst) {
            built.stop();
            return;
        }
        self.info.insert(
            built.generation,
            VoiceInfoEntry {
                id: id.to_string(),
                quality,
                start_s: built.position_s,
                duration_s: built.duration_s,
            },
        );
        // The mixer replaces (and stops) any previously queued next voice on
        // its own; the engine keeps no second copy that could go stale at a
        // gapless handover.
        self.send(MixerCmd::InstallNext(Some(built.consumer)));
        // Recorded AFTER the command: a skip that raced the preload sees no
        // record and falls back to a real load, which is always correct.
        *slot = Some(Preloaded {
            id: id.to_string(),
            quality,
            generation: built.generation,
            status: Arc::clone(&built.status),
            mark,
        });
    }

    /// Install the voice a seek produced, then announce it only once the clock
    /// carries the new position: the bar must never move before the sound does
    /// (`docs/agents/playback.md`, *A transport action always wins*).
    fn land_seek(&self, mark: u64, id: &str, quality: Quality, built: Built) {
        let position_s = built.position_s;
        // A seek stays in the row: its preloaded next voice is still the next.
        self.install_current(mark, id, quality, built, None);
        let deadline = Instant::now() + Duration::from_millis(500);
        while (self.shared.clock.base() - position_s).abs() > 0.001 && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(1));
        }
        self.events.emit(EngineEvent::Seeked { position_s });
    }

    /// [`Engine::switch_quality`], on its own thread.
    fn run_switch(&self, mark: u64, turn: u64, quality: Quality) -> Switched {
        let over = self.shared.current_generation();
        let wanted = || {
            !self.stopped.load(Ordering::Relaxed)
                && mark == self.load_gen.load(Ordering::SeqCst)
                && turn == self.switch_gen.load(Ordering::SeqCst)
                && over == self.shared.current_generation()
        };
        let Some((id, _)) = self.now_playing() else {
            return Switched::Superseded;
        };
        let deadline = Instant::now() + SWITCH_WAIT;
        let built = loop {
            let clock = &self.shared.clock;
            // What the device still holds is mixed already.
            let held = clock.latency_frames() as f64 / f64::from(clock.sample_rate().max(1));
            let start = clock.position() + held + SWITCH_LEAD_S;
            let length = self.info.get(over).and_then(|entry| entry.duration_s);
            if length.is_some_and(|length| start + SWITCH_LEAD_S >= length) {
                return Switched::Failed;
            }
            match guarded_build(self, &id, quality, Some(start), Lane::User, false, &wanted) {
                Ok(built) if wanted() => break built,
                Ok(built) => {
                    built.stop();
                    return Switched::Superseded;
                }
                Err(_) if !wanted() => return Switched::Superseded,
                // Not at this quality yet: the server is still writing the title.
                Err(EngineError::Source(SourceError::NotReady { .. }))
                    if Instant::now() < deadline =>
                {
                    self.poll_wait(Duration::from_secs(1));
                }
                Err(error) => {
                    tracing::debug!(id, %error, "the title did not open at the new quality");
                    return Switched::Failed;
                }
            }
        };
        let generation = built.generation;
        self.info.insert(
            generation,
            VoiceInfoEntry {
                id: id.clone(),
                quality,
                start_s: built.position_s,
                duration_s: built.duration_s,
            },
        );
        let status = Arc::clone(&built.status);
        self.send(MixerCmd::Switch {
            over,
            voice: Some(built.consumer),
        });
        loop {
            if self.shared.current_generation() == generation {
                let mut state = self.state.lock().expect("engine state poisoned");
                if mark == self.load_gen.load(Ordering::SeqCst) {
                    state.current = Some(Slot { status });
                }
                return Switched::Done;
            }
            if !wanted() {
                return Switched::Superseded;
            }
            if self.shared.paused() {
                // Nothing moves: it takes over when the title goes on.
                return Switched::Done;
            }
            if Instant::now() >= deadline {
                self.send(MixerCmd::Switch { over, voice: None });
                return Switched::Failed;
            }
            thread::sleep(Duration::from_millis(5));
        }
    }

    /// The server cannot answer this seek: the title goes on where it is heard,
    /// and the bar goes back to it. With nothing heard any more it is a failure
    /// like another, to try again.
    fn give_up_seek(&self, mark: u64, id: &str) {
        if !self.shared.sounding() {
            let later = SourceError::NotReady { retry_after: 2 };
            self.fail(Some(id), later.into());
            return;
        }
        self.given_up.store(mark, Ordering::SeqCst);
        self.events.emit(EngineEvent::Seeked {
            position_s: self.shared.clock.position(),
        });
    }

    /// The seek policy, on its own thread.
    fn run_seek(&self, mark: u64, id: &str, quality: Quality, target: f64) {
        let cancelled =
            || self.stopped.load(Ordering::Relaxed) || mark != self.load_gen.load(Ordering::SeqCst);
        // Inside the head the row is playing from: its own bytes answer, no
        // request, and the rest queued behind it stays queued (the web seeks
        // the head's element in place).
        if let Some((bytes, at, token)) = self.head_for_seek(id, target) {
            match guarded_head(self, id, &bytes, target, at) {
                Ok(built) if !cancelled() && self.note_head_voice(token, built.generation) => {
                    self.land_seek(mark, id, quality, built);
                }
                Ok(built) => built.stop(),
                Err(e) => {
                    if !cancelled() {
                        self.fail(Some(id), e);
                    }
                }
            }
            return;
        }
        // A complete local file (the play cache, or a finished spool) is seeked
        // in place: no request at all.
        if local_path(self, id, quality).is_some() {
            match guarded_build(self, id, quality, Some(target), Lane::User, false, &|| {
                !cancelled()
            }) {
                Ok(built) => self.land_seek(mark, id, quality, built),
                // A seek overtaken by another one, or by a track change, is a
                // cancellation: the person's later gesture won.
                Err(e) => {
                    if !cancelled() {
                        self.fail(Some(id), e);
                    }
                }
            }
            return;
        }
        let started = Instant::now();
        let mut deferred = false;
        loop {
            if cancelled() {
                return;
            }
            match self.opener.ready(id, quality) {
                Ok(ready) if ready.ready || ready.offset => {
                    match guarded_build(self, id, quality, Some(target), Lane::User, false, &|| {
                        !cancelled()
                    }) {
                        Ok(built) => self.land_seek(mark, id, quality, built),
                        Err(e) => {
                            if !cancelled() {
                                self.fail(Some(id), e);
                            }
                        }
                    }
                    return;
                }
                // Nothing is heard: a retry of a title that stopped, whose
                // cause the app must know now.
                Err(e) if !self.shared.sounding() => {
                    if !cancelled() {
                        self.fail(Some(id), e.into());
                    }
                    return;
                }
                answer => {
                    let wait = match answer {
                        Ok(ready) => Some(ready.retry_delay()),
                        // A bad moment (`seekplan.js#readiness`): the title is
                        // still heard, and the answer may come.
                        Err(SourceError::Offline | SourceError::NotReady { .. }) => {
                            Some(CHASE_RETRY)
                        }
                        Err(SourceError::Provider { status, .. }) if status >= 500 => {
                            Some(CHASE_RETRY)
                        }
                        Err(_) => None,
                    };
                    let limits = if self.shared.sounding() {
                        CHASE_LIMITS
                    } else {
                        1
                    };
                    let over = started.elapsed() > self.cfg.seek_poll_limit * limits;
                    let Some(wait) = wait.filter(|_| !over) else {
                        if !cancelled() {
                            self.give_up_seek(mark, id);
                        }
                        return;
                    };
                    if !deferred {
                        deferred = true;
                        self.events
                            .emit(EngineEvent::SeekDeferred { target_s: target });
                    }
                    if !self.poll_wait(wait) {
                        return;
                    }
                }
            }
        }
    }

    /// The seek policy's own wait: a deferred seek polls `/ready` every 1 s
    /// (1.5 s while an archive is written), but a shutdown must never wait out
    /// that interval — the engine JOINS this thread before the network runtime
    /// it borrows goes away. So the wait is cut into slices that re-read the
    /// stop, and the total stays exactly what `retry_delay` asked for.
    /// Whether a manual change adopted the preload of `id` asked under `mark`
    /// (and nothing superseded it since).
    fn adopted(&self, id: &str, mark: u64) -> bool {
        self.adopt
            .lock()
            .expect("adopt poisoned")
            .as_ref()
            .is_some_and(|adopt| {
                adopt.id == id
                    && adopt.preload_mark == mark
                    && adopt.load_mark == self.load_gen.load(Ordering::SeqCst)
                    && adopt.row_mark == self.row_gen.load(Ordering::SeqCst)
            })
    }

    /// Takes the adoption of `id`'s preload asked under `mark`, ONCE: the
    /// preload that lands, the preload that fails and the [`ADOPT_WAIT`] timer
    /// race for it, and exactly one acts. Answers the load mark and quality to
    /// act with, or `None` when there is none or something newer superseded it.
    fn take_adoption(&self, id: &str, mark: u64) -> Option<(u64, Quality)> {
        let mut adopt = self.adopt.lock().expect("adopt poisoned");
        if !adopt
            .as_ref()
            .is_some_and(|adopt| adopt.id == id && adopt.preload_mark == mark)
        {
            return None;
        }
        let taken = adopt.take()?;
        (taken.load_mark == self.load_gen.load(Ordering::SeqCst)
            && taken.row_mark == self.row_gen.load(Ordering::SeqCst))
        .then_some((taken.load_mark, taken.quality))
    }

    /// The loader of a User-lane load already given its `mark` (and, for a new
    /// row, its `row` generation; `None` keeps the queued next voice).
    fn spawn_load(
        self: &Arc<Self>,
        mark: u64,
        id: String,
        quality: Quality,
        start: Option<f64>,
        row: Option<u64>,
    ) {
        let loading = Arc::clone(self);
        self.spawn_loader(format!("nz-load-{mark}"), move || {
            // A burst of « Suivant » starts a loader per tap: one already
            // superseded must not open a stream, or it holds one of the User
            // lane's six slots in front of the row the person last asked for.
            let wanted = || {
                !loading.stopped.load(Ordering::Relaxed)
                    && mark == loading.load_gen.load(Ordering::SeqCst)
            };
            if !wanted() {
                return;
            }
            match guarded_build(&loading, &id, quality, start, Lane::User, true, &wanted) {
                Ok(built) => loading.install_current(mark, &id, quality, built, row),
                // A load SUPERSEDED by a later one (the person tapped another
                // track while this one was still opening) is not a failure:
                // nothing is wrong with this track, it is simply not wanted any
                // more. Reporting it put an error toast on a fast next/next.
                Err(e) => {
                    if mark == loading.load_gen.load(Ordering::SeqCst) {
                        loading.fail(Some(&id), e);
                    }
                }
            }
        });
    }

    /// Where a voice of `id` asked at `start` begins: the audio's own
    /// beginning (its silence trim) when the person is not seeking past it
    /// (`Player.svelte#loadTrack`: `e.start > 0.25 ? e.start : 0`).
    fn start_of(&self, id: &str, start: Option<f64>) -> f64 {
        let meta = self.meta_of(id);
        let trim_start = meta
            .edges
            .and_then(|edges| edges.accepted(meta.duration_s))
            .map(Edges::start_offset)
            .unwrap_or(0.0);
        let requested = start.unwrap_or(0.0).max(0.0);
        if requested <= trim::MIN_TRIM_START_S {
            requested.max(trim_start)
        } else {
            requested
        }
    }

    /// Forgets the current row's head (a new row, a stop): its rest is no
    /// longer wanted. `true` when there was one.
    fn drop_head(&self) -> bool {
        self.head.lock().expect("head poisoned").take().is_some()
    }

    /// The mixer is playing a voice built from the head right now.
    fn head_is_playing(&self) -> bool {
        let playing = self.shared.current_generation();
        self.head
            .lock()
            .expect("head poisoned")
            .as_ref()
            .is_some_and(|head| head.voices.contains(&playing))
    }

    /// A seek of `id` to `target` that the head answers: the row is on its head
    /// (the voice playing is one of the head's) and the target is before the
    /// hand-over. The head's bytes, its hand-over point and its token.
    fn head_for_seek(&self, id: &str, target: f64) -> Option<(Arc<[u8]>, f64, u64)> {
        let playing = self.shared.current_generation();
        let head = self.head.lock().expect("head poisoned");
        head.as_ref()
            .filter(|head| head.id == id && head.voices.contains(&playing) && target < head.at)
            .map(|head| (Arc::clone(&head.bytes), head.at, head.token))
    }

    /// Records `generation` as a voice of the head `token`, BEFORE it is
    /// installed (its `Started` and `Ended` are read against this). `false`
    /// when that head is no longer the engine's.
    fn note_head_voice(&self, token: u64, generation: u64) -> bool {
        let mut head = self.head.lock().expect("head poisoned");
        match head.as_mut() {
            Some(head) if head.token == token => {
                head.voices.push(generation);
                true
            }
            _ => false,
        }
    }

    /// The head `token` is still the engine's, its rest not queued yet, and
    /// within its wait.
    fn wants_rest(&self, token: u64) -> bool {
        !self.stopped.load(Ordering::Relaxed)
            && self
                .head
                .lock()
                .expect("head poisoned")
                .as_ref()
                .is_some_and(|head| {
                    head.token == token && head.rest.is_none() && Instant::now() < head.deadline
                })
    }

    /// The loader of [`Engine::load_head`]: the head's voice, installed as the
    /// row's own, then the rest of the row opened at the hand-over and queued
    /// behind it.
    #[allow(clippy::too_many_arguments)]
    fn run_head(
        &self,
        mark: u64,
        token: u64,
        id: &str,
        quality: Quality,
        bytes: &Arc<[u8]>,
        at: f64,
        start: f64,
    ) {
        let wanted = || {
            !self.stopped.load(Ordering::Relaxed) && mark == self.load_gen.load(Ordering::SeqCst)
        };
        if !wanted() {
            return;
        }
        match guarded_head(self, id, bytes, start, at) {
            Ok(built) => {
                if !self.note_head_voice(token, built.generation) {
                    built.stop();
                    return;
                }
                self.install_current(mark, id, quality, built, Some(token));
            }
            Err(error) => {
                // A head is only ever a shortcut: one the decoder refuses is
                // dropped, and the row opens as it would have.
                tracing::debug!(id, %error, "the head did not decode: opening the row");
                self.drop_head();
                match guarded_build(self, id, quality, None, Lane::User, true, &wanted) {
                    Ok(built) => self.install_current(mark, id, quality, built, Some(token)),
                    Err(e) => {
                        if mark == self.load_gen.load(Ordering::SeqCst) {
                            self.fail(Some(id), e);
                        }
                    }
                }
                return;
            }
        }
        // The rest of the row, opened NOW at the point the head hands over: the
        // person's own next sound, on the User lane.
        let wants = || self.wants_rest(token);
        if !wants() {
            return;
        }
        match guarded_slice(self, id, quality, at, &wants) {
            Ok(built) => self.queue_rest(token, id, quality, built),
            // Not a verdict on the row: the head plays to its end, and that end
            // continues at the same point (the app's `load_from`).
            Err(error) => tracing::debug!(id, %error, "the rest behind the head did not open"),
        }
    }

    /// Queues the rest as the mixer's next voice, so it takes over in the
    /// buffer the head's voice reaches its end in. Under the preload record's
    /// lock, like every change of the mixer's next voice ([`Inner::install_next`]),
    /// but never recorded there: it is not a row a skip may promote.
    fn queue_rest(&self, token: u64, id: &str, quality: Quality, built: Built) {
        let _slot = self.preloaded.lock().expect("preloaded poisoned");
        let mut head = self.head.lock().expect("head poisoned");
        let wanted = !self.stopped.load(Ordering::Relaxed)
            && head.as_ref().is_some_and(|head| {
                head.token == token && head.rest.is_none() && Instant::now() < head.deadline
            });
        let Some(head) = head.as_mut().filter(|_| wanted) else {
            // Too late (the web's 8 s), or the row moved on: the head keeps
            // playing to its end, which continues at the same point.
            tracing::debug!(id, "the rest behind the head was abandoned");
            built.stop();
            return;
        };
        head.rest = Some(built.generation);
        self.info.insert(
            built.generation,
            VoiceInfoEntry {
                id: id.to_string(),
                quality,
                start_s: built.position_s,
                // A window of the track: the app keeps the track's own length.
                duration_s: None,
            },
        );
        self.send(MixerCmd::InstallNext(Some(built.consumer)));
    }

    fn poll_wait(&self, total: Duration) -> bool {
        let deadline = Instant::now() + total;
        loop {
            if self.stopped.load(Ordering::Relaxed) {
                return false;
            }
            let now = Instant::now();
            if now >= deadline {
                return true;
            }
            thread::sleep((deadline - now).min(Duration::from_millis(20)));
        }
    }
}

impl Drop for Inner {
    fn drop(&mut self) {
        self.shutdown();
    }
}

/// Stop the engine's threads and JOIN them.
///
/// This is the rule `docs/agents/desktop.md` (D13, *Pitfalls*) states for every
/// thread that borrows the app's network runtime: the app's `StreamOpener`
/// drives `nz-api` with `Handle::block_on`, and tokio PANICS — it returns no
/// error — when a timer is polled on a runtime that is shutting down. So the
/// engine owns the threads it starts, and the runtime's owner joins them here
/// before it drops the runtime (the app calls [`Engine::shutdown`] from the
/// same place it stops the download worker).
///
/// The order is the contract:
/// 1. `stopped`, so no new loader, spooler or source starts anything;
/// 2. `opener.shutdown()`, so every wait already in flight is abandoned at
///    once instead of finishing a request nobody wants;
/// 3. every voice stopped (the current one, the preloaded next one, a
///    crossfading one), so their decode threads return;
/// 4. the loaders, the decode threads and the spoolers joined — once this
///    returns, no thread of this engine can touch the runtime again.
///
/// Idempotent, and a no-op the second time: `Inner::drop` calls it, and so does
/// the app's close path.
impl Inner {
    fn shutdown(&self) {
        if self.shut.swap(true, Ordering::SeqCst) {
            return;
        }
        self.stopped.store(true, Ordering::SeqCst);
        self.opener.shutdown();
        {
            let mut state = self.state.lock().expect("engine state poisoned");
            if let Some(slot) = state.current.take() {
                slot.status.stop();
            }
        }
        for (status, _) in self.voices.lock().expect("engine voices poisoned").iter() {
            status.stop();
        }
        // The mixer drops its voices (and with them the preloaded next one) on
        // this command; `try` push, because a shutdown may be late enough for
        // the output to have stopped draining and it must not wait 500 ms.
        self.send_now(MixerCmd::Shutdown);

        let loaders: Vec<JoinHandle<()>> = {
            let mut loaders = self.loaders.lock().expect("engine loaders poisoned");
            std::mem::take(&mut *loaders)
        };
        for loader in loaders {
            Inner::join(loader);
        }
        let voices: Vec<(Arc<VoiceStatus>, JoinHandle<()>)> = {
            let mut voices = self.voices.lock().expect("engine voices poisoned");
            std::mem::take(&mut *voices)
        };
        for (status, voice) in voices {
            status.stop();
            Inner::join(voice);
        }
        self.spoolers.join_all();
        self.event_stop.store(true, Ordering::Release);
        if let Some(handle) = self
            .event_thread
            .lock()
            .expect("event thread poisoned")
            .take()
        {
            let _ = handle.join();
        }
    }

    /// Join a thread this engine started — unless the caller IS that thread.
    ///
    /// A thread that drops the last `Arc<Inner>` (a loader whose engine the app
    /// let go of, with no close path) runs `Inner::drop` on ITSELF, and
    /// `JoinHandle::join` on one's own thread fails with `EDEADLK` — a panic in
    /// a worker, which is exactly what this lot exists to stop. The handle is
    /// dropped instead; that thread is on its way out anyway.
    fn join(handle: JoinHandle<()>) {
        if handle.thread().id() == thread::current().id() {
            return;
        }
        let _ = handle.join();
    }

    /// Start a loader thread and keep its handle: the engine joins it when it
    /// closes, so that no thread is left inside the network runtime
    /// ([`Inner::shutdown`]).
    fn spawn_loader(&self, name: String, task: impl FnOnce() + Send + 'static) {
        let spawned = thread::Builder::new()
            .name(name)
            .stack_size(512 * 1024)
            .spawn(task);
        if let Ok(handle) = spawned {
            let mut loaders = self.loaders.lock().expect("engine loaders poisoned");
            loaders.retain(|loader| !loader.is_finished());
            loaders.push(handle);
        }
    }

    /// Keep a decode thread's handle and stop flag, so [`Inner::shutdown`] can
    /// stop and join it whatever the mixer is doing.
    fn register_voice(&self, status: Arc<VoiceStatus>, handle: JoinHandle<()>) {
        let mut voices = self.voices.lock().expect("engine voices poisoned");
        voices.retain(|(_, voice)| !voice.is_finished());
        voices.push((status, handle));
    }

    /// Queue a mixer command without waiting for room. Only the shutdown uses
    /// it: waiting up to 500 ms for an output that is going away would make a
    /// close slower than the frame it happened in.
    fn send_now(&self, command: MixerCmd) {
        if let Ok(mut mixer) = self.mixer.lock() {
            let _ = mixer.push(command);
        }
    }
}

fn local_path(inner: &Inner, id: &str, quality: Quality) -> Option<PathBuf> {
    // A 0-byte file is not a track: an empty body (a slice past the end, a
    // connection that died before its first byte) must never become a local
    // source, or the title ends instantly on every replay.
    fn usable(path: &Path) -> bool {
        std::fs::metadata(path)
            .map(|meta| meta.is_file() && meta.len() > 0)
            .unwrap_or(false)
    }
    if let Some(path) = inner.opener.local(id, quality)
        && usable(&path)
    {
        return Some(path);
    }
    let spool = spool_path(&inner.cfg.spool_dir, id, quality);
    if usable(&spool) { Some(spool) } else { None }
}

/// [`build_at`], with a panic turned into an error.
///
/// The prober and the decoder's constructor run here, on a file or a body
/// the engine does not control; a panic in either used to end the loader in
/// silence — no install and no `Error` — so the row stayed "chargement" for
/// ever and nothing advanced. As an error the fault policy acts on it.
fn guarded_build(
    inner: &Inner,
    id: &str,
    quality: Quality,
    start: Option<f64>,
    lane: Lane,
    wait: bool,
    wanted: &dyn Fn() -> bool,
) -> Result<Built, EngineError> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        build_at(inner, id, quality, start, lane, wait, wanted)
    }))
    .unwrap_or_else(|_| {
        Err(EngineError::Decode(
            "ouverture interrompue : fichier abîmé".into(),
        ))
    })
}

/// [`guarded_build`] of a `?start=` slice opened directly on the User lane
/// ([`build_at_mode`]'s `direct`), with a panic turned into an error.
fn guarded_slice(
    inner: &Inner,
    id: &str,
    quality: Quality,
    start_s: f64,
    wanted: &dyn Fn() -> bool,
) -> Result<Built, EngineError> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        build_at_mode(
            inner,
            id,
            quality,
            Some(start_s),
            Lane::User,
            true,
            wanted,
            true,
        )
    }))
    .unwrap_or_else(|_| {
        Err(EngineError::Decode(
            "ouverture interrompue : fichier abîmé".into(),
        ))
    })
}

/// A voice from a head's bytes at `start_s`, stopping at `at_s`, with a panic
/// turned into an error (the bytes are a file the engine did not write).
fn guarded_head(
    inner: &Inner,
    id: &str,
    bytes: &Arc<[u8]>,
    start_s: f64,
    at_s: f64,
) -> Result<Built, EngineError> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let prepared = decode::prepare(
            Box::new(std::io::Cursor::new(Arc::clone(bytes))),
            start_s,
            inner.mix_rate(),
            None,
            true,
        )?;
        finish_as(inner, prepared, id, start_s, false, Some(at_s))
    }))
    .unwrap_or_else(|_| {
        Err(EngineError::Decode(
            "ouverture interrompue : fichier abîmé".into(),
        ))
    })
}

/// Open the best source for this request and prepare the decoder. `wait` makes
/// a source that cannot answer a seek yet be awaited (the seek policy); a
/// prefetch never waits.
fn build_at(
    inner: &Inner,
    id: &str,
    quality: Quality,
    start: Option<f64>,
    lane: Lane,
    wait: bool,
    wanted: &dyn Fn() -> bool,
) -> Result<Built, EngineError> {
    build_at_mode(inner, id, quality, start, lane, wait, wanted, false)
}

/// [`build_at`], with `direct` opening a network body at `start` as a
/// `?start=` slice straight away — no `/ready` first. Only for a caller that
/// KNOWS the server can slice the title: the rest of a head, whose existence
/// proves the archive ([`Engine::load_head`], [`Engine::load_from`]).
#[allow(clippy::too_many_arguments)]
fn build_at_mode(
    inner: &Inner,
    id: &str,
    quality: Quality,
    start: Option<f64>,
    lane: Lane,
    wait: bool,
    wanted: &dyn Fn() -> bool,
    direct: bool,
) -> Result<Built, EngineError> {
    let begin = inner.start_of(id, start);
    let target = (begin > 0.001).then_some(begin);
    // 0. The whole track, already in memory (the phone's next row): neither the
    // disk nor the link, and a seek is a seek in the same bytes.
    if let Some(bytes) = inner.opener.memory(id, quality) {
        let prepared = decode::prepare(
            Box::new(std::io::Cursor::new(bytes)),
            target.unwrap_or(0.0),
            inner.mix_rate(),
            None,
            true,
        )?;
        return finish(inner, prepared, id, target.unwrap_or(0.0), false);
    }
    // 1. A finished local file: no request, and a seek is a file seek.
    if let Some(path) = local_path(inner, id, quality) {
        let file = std::fs::File::open(&path)
            .map_err(|e| EngineError::Decode(format!("{} : {e}", path.display())))?;
        let prepared = decode::prepare(
            Box::new(file),
            target.unwrap_or(0.0),
            inner.mix_rate(),
            None,
            true,
        )?;
        return finish(inner, prepared, id, target.unwrap_or(0.0), false);
    }

    // 2. A network body. What the server says decides the mechanism.
    let deadline = Instant::now() + inner.cfg.seek_poll_limit;
    let mut announced_deferred = false;
    // The probe reads the head only (a seekable source makes symphonia read the
    // END first). An MP4 whose `moov` index sits AFTER its data — what ffmpeg
    // writes without `+faststart`, and yt-dlp's m4a fixup does — cannot be
    // probed that way at all: « isomp4: missing moov atom », a YouTube title
    // the web player (which fetches the end with a Range) plays and the phone
    // refused. Such a body is opened once more with ranges allowed in the probe.
    let mut seek_in_probe = false;
    loop {
        if inner.stopped.load(Ordering::Relaxed) {
            return Err(EngineError::Decode("moteur arrêté".into()));
        }
        // Superseded (a later load, a later seek): no request for a row nobody
        // waits for. The caller drops this error without a word.
        if !wanted() {
            return Err(EngineError::Decode("remplacé".into()));
        }
        // A COLD title (not archived, nobody writing it): a slice is refused
        // and starts nothing server-side, so waiting for `/ready` would wait
        // the whole `seek_poll_limit` for an answer that never comes — then skip
        // the title the person resumed. The whole body starts the server's
        // download; its head is decoded away up to the target below.
        let mut whole_then_skip = false;
        let ready = if direct && target.is_some() {
            // The caller knows the server slices this title (`?start=`).
            Some(crate::source::StreamReady {
                offset: true,
                ..Default::default()
            })
        } else if target.is_some() {
            let ready = inner.opener.ready(id, quality)?;
            if !ready.ready && !ready.offset && !ready.streaming && wait {
                whole_then_skip = true;
                None
            } else if !ready.ready && !ready.offset {
                if !wait {
                    return Err(EngineError::Source(SourceError::NotReady {
                        retry_after: 2,
                    }));
                }
                if !announced_deferred {
                    announced_deferred = true;
                    inner.events.emit(EngineEvent::SeekDeferred {
                        target_s: target.unwrap_or(0.0),
                    });
                }
                if Instant::now() > deadline {
                    // The server is still writing the title: a moment, never
                    // the title's own failure (the app skipped it).
                    return Err(SourceError::NotReady { retry_after: 2 }.into());
                }
                if !inner.poll_wait(ready.retry_delay()) {
                    return Err(EngineError::Decode("moteur arrêté".into()));
                }
                continue;
            } else {
                Some(ready)
            }
        } else {
            None
        };

        // `?start=` is the server slicing a finished file at a time; byte ranges
        // are the file itself, seeked by the container.
        let slice = ready.as_ref().map(|ready| ready.offset).unwrap_or(false);
        let body = match (target, slice) {
            (Some(seconds), true) => inner.opener.open(id, quality, Some(seconds), None, lane)?,
            _ => inner.opener.open(id, quality, None, None, lane)?,
        };
        // A body with a length can be rewound (byte ranges); a generated one
        // cannot, and its seek is a decode-and-drop (`decode::prepare`).
        let rewindable = body.len_hint().is_some();
        let position_s = if slice {
            body.start_offset_s()
        } else {
            target.unwrap_or(0.0)
        };
        if whole_then_skip {
            tracing::debug!(id, target = ?target, "cold title: the whole body, its head decoded away");
        }
        let spool_dir = inner.cfg.spool_dir.clone();
        let restart = match (target, slice) {
            // A slice is a window into the track, not the track's bytes: it must
            // never be seeked as if it started at 0.
            (_, true) => None,
            _ => Some((Arc::clone(&inner.opener), lane)),
        };
        // A prefetched next track may run far less far ahead than the one being
        // heard: 512 KiB of FLAC is several seconds, and the rest of rule 1 is
        // `nz-api`'s lane.
        // Read at every open, so a change lands on the next fill without
        // rebuilding the engine.
        let cap = inner.read_ahead.load(Ordering::SeqCst);
        let ahead = if lane == Lane::Prefetch {
            cap.min(512 * 1024)
        } else {
            cap
        };
        let source = crate::source::HttpSource::new(
            body,
            crate::source::SourceSpec {
                dir: &spool_dir,
                id,
                quality,
                restart,
                bus: Some(Arc::clone(&inner.events)),
                ahead,
                // A body opened at 0 without `?start=` is the whole track (a
                // cold title's included, whatever position it is played from);
                // anything else is a window and must never become the cached
                // track.
                publish: !slice && (target.is_none() || whole_then_skip),
                stop: Arc::clone(&inner.stopped),
                spoolers: inner.spoolers.clone(),
            },
        )
        .map_err(|e| EngineError::Decode(format!("tampon disque : {e}")))?;
        let probing = source.probe_handle();
        if seek_in_probe {
            probing.store(false, Ordering::Release);
        }
        let seek_s = if slice { 0.0 } else { target.unwrap_or(0.0) };
        let prepared = match decode::prepare(
            Box::new(source),
            seek_s,
            inner.mix_rate(),
            (!seek_in_probe).then_some(probing),
            rewindable,
        ) {
            Ok(prepared) => prepared,
            Err(decode::DecodeError::Unsupported(cause))
                if !seek_in_probe && rewindable && !slice =>
            {
                tracing::debug!(id, %cause, "head-only probe failed: probing again with ranges");
                seek_in_probe = true;
                continue;
            }
            Err(error) => return Err(error.into()),
        };
        return finish(inner, prepared, id, position_s, slice && target.is_some());
    }
}

/// The length a voice's fade and position are measured against.
///
/// The file's own length for a whole file: it is what actually plays, and the
/// catalogue's can be 0 (unknown) or another version's (a YouTube fallback, a
/// remaster). Preferring the catalogue faded a track whose catalogue said 0
/// about 6 s after its start, and cut or skipped the fade of one whose
/// catalogue was off (DESKCRATES02-04). A `?start=` slice is shorter than the
/// track, so the catalogue's length comes first there. Zero is never a length.
fn voice_duration(sliced: bool, catalogue: Option<f64>, file: Option<f64>) -> Option<f64> {
    let known = |value: Option<f64>| value.filter(|seconds| seconds.is_finite() && *seconds > 0.0);
    if sliced {
        known(catalogue).or(known(file))
    } else {
        known(file).or(known(catalogue))
    }
}

fn finish(
    inner: &Inner,
    prepared: decode::Prepared,
    id: &str,
    position_s: f64,
    sliced: bool,
) -> Result<Built, EngineError> {
    finish_as(inner, prepared, id, position_s, sliced, None)
}

/// [`finish`]; `head_end` makes the voice a HEAD's ([`Engine::load_head`]):
/// it stops at that point whatever the track's own bounds say, never fades
/// (its end is a hand-over, not the end of a track), and reports no length of
/// its own — six seconds are not the track's.
fn finish_as(
    inner: &Inner,
    prepared: decode::Prepared,
    id: &str,
    position_s: f64,
    sliced: bool,
    head_end: Option<f64>,
) -> Result<Built, EngineError> {
    let duration_s = prepared.duration_s;
    let meta = inner.meta_of(id);
    // The bounds this voice may skip: a trim end only when the file plays past
    // its audio, and never when the measured file is not this track's.
    let trim: Trim = trim::trim_for(meta.edges, duration_s, meta.duration_s);
    let generation = inner.next_gen();
    let (mut consumer, handle) = decode::spawn(
        prepared,
        inner.mix_rate(),
        inner.cfg.ring_seconds,
        generation,
        position_s,
        Arc::clone(&inner.events),
        id.to_string(),
        Arc::clone(&inner.settings),
        meta.podcast,
    )?;
    let head = head_end.is_some();
    consumer.set_meta(VoiceMeta {
        end_s: head_end.or(trim.end),
        // A slice: the track's own length (the slice is shorter, and the
        // trim's window is measured in the track's media time). A whole file:
        // its own length (`voice_duration`). A head: the track's.
        duration_s: voice_duration(sliced || head, meta.duration_s, duration_s),
        loudness: meta.loudness,
        allows_fade: !meta.podcast && !head,
        allows_speed: meta.podcast,
        file_s: duration_s,
    });
    let status = consumer.status();
    // The engine owns the decode thread: it stops and joins it when it closes,
    // before the runtime the opener borrows goes away.
    inner.register_voice(Arc::clone(&status), handle);
    Ok(Built {
        consumer,
        status,
        generation,
        position_s,
        duration_s: if head { None } else { duration_s },
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_default_spool_directory_is_under_the_cache_home() {
        // Not an environment assertion (CI sets XDG_CACHE_HOME): the path must
        // simply be absolute and end in neezer/audio.
        let dir = default_spool_dir();
        assert!(dir.is_absolute(), "{}", dir.display());
        assert!(dir.ends_with("neezer/audio"), "{}", dir.display());
    }

    /// A mixer nobody renders (a device that stopped calling back) costs its
    /// caller ONE wait, not half a second per command: `send` runs on the UI
    /// thread (transport, meter, every DSP setter).
    #[test]
    fn a_ring_nobody_drains_freezes_the_caller_once_not_per_command() {
        struct NoStreams;
        impl StreamOpener for NoStreams {
            fn open(
                &self,
                _id: &str,
                _quality: Quality,
                _start: Option<f64>,
                _from_byte: Option<u64>,
                _lane: Lane,
            ) -> Result<Box<dyn crate::source::ByteStream>, SourceError> {
                Err(SourceError::Offline)
            }

            fn ready(
                &self,
                _id: &str,
                _quality: Quality,
            ) -> Result<crate::source::StreamReady, SourceError> {
                Err(SourceError::Offline)
            }

            fn local(&self, _id: &str, _quality: Quality) -> Option<PathBuf> {
                None
            }
        }
        let dir = std::env::temp_dir().join(format!("nz-audio-stall-{}", std::process::id()));
        let cfg = EngineConfig {
            spool_dir: dir,
            ..Default::default()
        };
        let (engine, _sink) = Engine::new_offline(cfg, Arc::new(NoStreams));
        for _ in 0..20 {
            engine.inner.send(MixerCmd::Meter(true));
        }
        let waited = engine.inner.send_waits.load(Ordering::Relaxed);
        println!("20 commands into a ring of 8 nobody drains: {waited} ms of waits");
        assert!(
            waited <= 500,
            "the caller waited {waited} ms: one stall at most, not one per command"
        );
        engine.shutdown();
    }

    /// A whole file is measured by its own length, a slice by the track's,
    /// and 0 is never a length (DESKCRATES02-04). The old rule
    /// (`catalogue.or(file)`) answered `Some(0.0)` for the first case: the
    /// fade was due as soon as the next track was ready.
    #[test]
    fn a_voice_is_measured_by_the_file_unless_it_is_a_slice() {
        assert_eq!(voice_duration(false, Some(0.0), Some(212.4)), Some(212.4));
        assert_eq!(voice_duration(false, Some(180.0), Some(212.4)), Some(212.4));
        assert_eq!(voice_duration(false, Some(180.0), None), Some(180.0));
        assert_eq!(voice_duration(true, Some(212.0), Some(90.0)), Some(212.0));
        assert_eq!(voice_duration(true, Some(0.0), Some(90.0)), Some(90.0));
        assert_eq!(voice_duration(false, Some(0.0), Some(0.0)), None);
        assert_eq!(voice_duration(false, None, Some(f64::NAN)), None);
    }

    #[test]
    fn quality_round_trips_through_the_engine_reexport() {
        assert_eq!(Quality::parse("OPUS_64"), Some(Quality::Opus64));
    }
}
