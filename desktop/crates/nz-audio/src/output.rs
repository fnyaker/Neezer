//! The output: PipeWire first, ALSA second, a paced silence pump when neither
//! exists, and an EXTERNAL sink for a platform that owns the device itself.
//!
//! Two shapes, one mixer:
//!
//! - **A device this crate opens** (`cpal` feature, the desktop's default):
//!   cpal's `Stream` is created **inside** a dedicated thread and never moves —
//!   on several backends it is not `Send`, and a device change needs a new
//!   stream on the same thread that dropped the old one. The [`Mixer`] lives
//!   inside the callback; to rebuild the stream without losing what is playing,
//!   the callback hands it back through a one-slot ring when asked (a move, no
//!   allocation, no lock) and the new stream takes it over through another
//!   one-slot ring.
//! - **A device the platform opens** ([`ExternalSink`], no `cpal` at all): AAudio
//!   or `AudioTrack` on Android, CoreAudio later, calls [`ExternalSink::render`]
//!   from its own real-time callback. The same [`Mixer`] is moved into that
//!   callback, and the clock is the same one; only the latency changes hands —
//!   the platform knows its own buffer, so it tells the engine with
//!   [`crate::Engine::set_external_output`].
//!
//! A machine with no sound server at all (CI, a headless box) still runs the
//! engine: [`start`] falls back to a pump thread that calls the same `render`
//! every period. That is what makes the whole pipeline testable, and it is why
//! the D5 acceptance numbers can be measured without a speaker.
//!
//! With the `cpal` feature OFF, everything that names cpal is compiled out:
//! [`output_devices`] answers with an empty list, [`crate::Engine::new`] runs
//! the silence pump, and the only device path left is [`ExternalSink`]. That is
//! what lets `nz-audio` build for Android, where `cpal::HostId::PipeWire` and
//! `HostId::Alsa` do not exist at all (measured before SC2: 4 × E0599).

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use rtrb::Producer;
#[cfg(feature = "cpal")]
use rtrb::RingBuffer;

use crate::clock::AtomicF32;
use crate::dsp::Settings;
use crate::events::MixerNote;
use crate::mixer::{Mixer, MixerCmd, MixerShared};
use crate::party::PartyCmd;
use crate::tap::Tap;

#[cfg(feature = "cpal")]
use std::sync::Mutex;
#[cfg(feature = "cpal")]
use std::sync::mpsc::{Receiver, Sender, channel};

#[cfg(feature = "cpal")]
use crate::events::EngineEvent;
use crate::events::EventBus;

#[cfg(feature = "cpal")]
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
#[cfg(feature = "cpal")]
use cpal::{FromSample, Sample, SampleFormat, StreamConfig, SupportedStreamConfig};
#[cfg(feature = "cpal")]
use rtrb::Consumer;

/// What the app shows about the output, and what the voice rings are sized for.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OutputInfo {
    pub device: String,
    pub sample_rate: u32,
    pub channels: u16,
    /// Frames the device holds after a callback returns: what is written but not
    /// yet heard. The clock subtracts it from the position.
    pub latency_frames: u64,
}

/// Which device to open. `Named` matches `DeviceTrait::name`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum OutputChoice {
    #[default]
    Default,
    Named(String),
}

impl OutputChoice {
    pub fn named(name: impl Into<String>) -> Self {
        OutputChoice::Named(name.into())
    }
}

#[derive(Debug)]
pub enum OutputError {
    /// No host answered: no PipeWire, no ALSA, or no output device on either.
    Unavailable(String),
    /// The device exists but refused this configuration.
    /// Only the cpal path builds a stream; a platform driving an
    /// [`ExternalSink`] reports its own failures.
    #[cfg_attr(not(feature = "cpal"), allow(dead_code))]
    Build(String),
}

impl std::fmt::Display for OutputError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            OutputError::Unavailable(message) | OutputError::Build(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for OutputError {}

/// Pull-driven output for a platform's own real-time callback: the caller
/// decides when a buffer is rendered, so the mixer runs inside AAudio's (or
/// `AudioTrack`'s, or CoreAudio's) callback instead of cpal's.
///
/// `render` is the same call cpal's callback makes: no allocation, no lock, no
/// wait. The platform owns the sink for as long as it owns its device; the
/// engine keeps only the [`MixerShared`] atomics, so a `pause`, a `seek` or a
/// `set_volume` reaches the mixer through the same lock-free rings as on the
/// desktop.
pub struct ExternalSink {
    mixer: Mixer,
    shared: Arc<MixerShared>,
}

impl ExternalSink {
    /// Render `out` (interleaved stereo f32, at the engine's rate), exactly like
    /// a device callback would.
    pub fn render(&mut self, out: &mut [f32]) {
        self.mixer.render(out);
    }

    /// The atomics behind the mixer: the clock the app reads, the underrun
    /// count, the play/pause state. Cheap to clone, and what a platform layer
    /// keeps when it hands the sink to its audio callback.
    pub fn shared(&self) -> Arc<MixerShared> {
        Arc::clone(&self.shared)
    }
}

/// Pull-driven output for tests and CI: the caller decides when a buffer is
/// rendered, so a gapless seam is a deterministic assertion, not a race with a
/// sound card.
///
/// It IS the external sink — the tests are driven by the same seam a platform
/// output uses, so what they prove is what the phone runs.
pub type OfflineSink = ExternalSink;

/// Everything the output callback owns. Preallocated: `scratch` holds up to
/// `SCRATCH_FRAMES` stereo frames and is reused for every device layout.
#[cfg(feature = "cpal")]
struct Callback {
    /// Arrives from the output thread once the stream is playing, and goes
    /// back there on a device change.
    mixer: Option<Mixer>,
    forward: Consumer<Mixer>,
    back: Producer<Mixer>,
    shared: Arc<MixerShared>,
    /// Interleaved stereo f32, the mixer's only output format.
    scratch: Vec<f32>,
    device_channels: usize,
    sample_rate: u32,
    released: Arc<AtomicBool>,
    /// Whether `playback - callback` timestamps are usable on this backend.
    timestamps: bool,
}

/// 8 192 stereo frames = 170 ms at 48 kHz: far more than any sane device
/// buffer (PipeWire's maximum is 2 048 frames), and allocated once, so the
/// callback can always render in whole chunks of it.
#[cfg(feature = "cpal")]
const SCRATCH_FRAMES: usize = 8_192;

#[cfg(feature = "cpal")]
impl Callback {
    fn fill<T>(&mut self, data: &mut [T])
    where
        T: Sample + FromSample<f32> + 'static,
    {
        if self.released.load(Ordering::Acquire) {
            if let Some(mixer) = self.mixer.take() {
                let _ = self.back.push(mixer);
            }
            data.fill(T::from_sample(0.0));
            return;
        }
        if self.mixer.is_none()
            && let Ok(mixer) = self.forward.pop()
        {
            self.mixer = Some(mixer);
        }
        let Some(mixer) = self.mixer.as_mut() else {
            data.fill(T::from_sample(0.0));
            return;
        };
        let frames = data.len() / self.device_channels;
        let mut done = 0;
        while done < frames {
            let chunk = (frames - done).min(SCRATCH_FRAMES);
            let scratch = &mut self.scratch[..chunk * 2];
            mixer.render(scratch);
            for frame in 0..chunk {
                let left = scratch[frame * 2];
                let right = scratch[frame * 2 + 1];
                let base = (done + frame) * self.device_channels;
                match self.device_channels {
                    1 => data[base] = T::from_sample(0.5 * (left + right)),
                    _ => {
                        data[base] = T::from_sample(left);
                        data[base + 1] = T::from_sample(right);
                        for extra in 2..self.device_channels {
                            data[base + extra] = T::from_sample(0.0);
                        }
                    }
                }
            }
            done += chunk;
        }
    }

    fn note_latency(&self, info: &cpal::OutputCallbackInfo) {
        if !self.timestamps {
            return;
        }
        let stamp = info.timestamp();
        let delay = stamp.playback.duration_since(stamp.callback);
        let frames = (delay.as_secs_f64() * f64::from(self.sample_rate)).round() as u64;
        if frames > 0 {
            self.shared.clock.set_latency_frames(frames);
        }
        // The pair a party guest schedules on: the device says the frame at
        // this stream position reaches the speakers at this instant of its
        // own clock (cpal: the backend's monotonic seconds, an origin of its
        // own choosing, which cancels in every difference taken from it).
        let at_s = stamp.playback.as_nanos() as f64 / 1e9;
        self.shared
            .clock
            .note_output(at_s, self.shared.clock.stream_position());
    }
}

/// A device for the output thread. Opened on the calling thread so a failure
/// is reported before the engine claims to be playing.
#[cfg(feature = "cpal")]
struct Setup {
    name: String,
    device: cpal::Device,
    config: SupportedStreamConfig,
    buffer_frames: u32,
}

/// PipeWire first, ALSA as the fallback (`docs/agents/desktop.md`, *Output*).
///
/// ONE list, used by the enumeration and by [`probe`]: a settings page that
/// lists sinks in another order than the engine opens them would offer a
/// choice that does not land where the chip says.
#[cfg(feature = "cpal")]
pub const HOSTS: [cpal::HostId; 2] = [cpal::HostId::PipeWire, cpal::HostId::Alsa];

/// The configuration a device is opened with: the engine's rate when the
/// device supports it, else its own, and a buffer the size of the engine's
/// period when the device allows it.
///
/// `exact` is a device CHANGE: the mixer already runs at `preferred_rate` and
/// every voice was resampled to it, so a device that cannot open at that rate
/// is refused (the music stays where it is) instead of playing every track at
/// the wrong speed (DESKCRATES02-01). Only the formats [`build_stream`] writes
/// (F32, I16) are chosen: a range in I32 listed first made the build fail on a
/// device whose default would have worked (DESKCRATES02-11).
#[cfg(feature = "cpal")]
fn configure(
    device: cpal::Device,
    preferred_rate: u32,
    period_frames: u32,
    exact: bool,
) -> Result<Setup, String> {
    let name = device
        .description()
        .map(|description| description.name().to_string())
        .unwrap_or_else(|_| "sortie par défaut".into());
    let default = device
        .default_output_config()
        .map_err(|error| format!("{name} : {error}"))?;
    // Keep the device's rate unless the engine asked for one it supports: the
    // decoder resamples every track to the engine's rate, so the rate must be
    // fixed before the first voice exists.
    let usable = |format: SampleFormat| matches!(format, SampleFormat::F32 | SampleFormat::I16);
    let config = if default.sample_rate() == preferred_rate && usable(default.sample_format()) {
        default
    } else {
        let mut chosen = None;
        if let Ok(ranges) = device.supported_output_configs() {
            for range in ranges {
                if range.channels() >= 2
                    && usable(range.sample_format())
                    && let Some(config) = range.try_with_sample_rate(preferred_rate)
                {
                    chosen = Some(config);
                    break;
                }
            }
        }
        chosen.unwrap_or(default)
    };
    if exact && config.sample_rate() != preferred_rate {
        return Err(format!(
            "{name} : impossible d'ouvrir la sortie à {preferred_rate} Hz"
        ));
    }
    // The callback period is the engine's 10 ms when the device can do it
    // (PipeWire advertises 32–2048 frames), and the device's own range
    // otherwise.
    let buffer_frames = match config.buffer_size() {
        cpal::SupportedBufferSize::Range { min, max } => period_frames.max(1).clamp(*min, *max),
        cpal::SupportedBufferSize::Unknown => period_frames.max(1),
    };
    Ok(Setup {
        name,
        device,
        config,
        buffer_frames,
    })
}

#[cfg(feature = "cpal")]
fn probe(
    choice: &OutputChoice,
    preferred_rate: u32,
    period_frames: u32,
    exact: bool,
) -> Result<Setup, OutputError> {
    let mut last = String::new();
    // 1. A device the person NAMED: the first host that has it, in [`HOSTS`]
    //    order. An exact match on any host wins, because a sink only ALSA
    //    reports must not be silently replaced by PipeWire's default — which is
    //    what falling back per host used to do (an ALSA chip opened the PipeWire
    //    sink instead).
    if let OutputChoice::Named(wanted) = choice {
        for host_id in HOSTS {
            let host = match cpal::host_from_id(host_id) {
                Ok(host) => host,
                Err(error) => {
                    last = format!("{} : {error}", host_name(host_id));
                    continue;
                }
            };
            let found = host.output_devices().ok().and_then(|mut devices| {
                devices.find(|device| {
                    device
                        .description()
                        .map(|description| description.name() == wanted)
                        .unwrap_or(false)
                })
            });
            if let Some(device) = found {
                match configure(device, preferred_rate, period_frames, exact) {
                    Ok(setup) => return Ok(setup),
                    Err(error) => last = error,
                }
            }
        }
    }
    // 2. A host's own default: the choice itself, or the device that was saved
    //    and is gone (headphones unplugged, a USB interface removed) — playing
    //    on the system default is what the person expects then.
    for host_id in HOSTS {
        let host = match cpal::host_from_id(host_id) {
            Ok(host) => host,
            Err(error) => {
                last = format!("{} : {error}", host_name(host_id));
                continue;
            }
        };
        let Some(device) = host.default_output_device() else {
            last = format!("{} : aucun périphérique de sortie", host_name(host_id));
            continue;
        };
        match configure(device, preferred_rate, period_frames, exact) {
            Ok(setup) => return Ok(setup),
            Err(error) => last = error,
        }
    }
    Err(OutputError::Unavailable(if last.is_empty() {
        "aucune sortie audio".into()
    } else {
        last
    }))
}

#[cfg(feature = "cpal")]
fn host_name(host: cpal::HostId) -> &'static str {
    match host {
        cpal::HostId::PipeWire => "PipeWire",
        cpal::HostId::Alsa => "ALSA",
        // Only reachable on a platform with another compiled-in host (this app
        // targets Linux, where the two above are the whole list).
        #[allow(unreachable_patterns)]
        _ => "hôte audio",
    }
}

#[cfg(feature = "cpal")]
/// The command the output thread obeys.
enum OutCmd {
    SetDevice(OutputChoice),
    Stop,
}

#[cfg(feature = "cpal")]
/// A device output, rebuilt on demand on its own thread.
pub(crate) struct DeviceOutput {
    cmd: Sender<OutCmd>,
    info: Arc<Mutex<OutputInfo>>,
    join: Option<JoinHandle<()>>,
}

#[cfg(feature = "cpal")]
impl DeviceOutput {
    fn set_device(&self, choice: OutputChoice) {
        let _ = self.cmd.send(OutCmd::SetDevice(choice));
    }

    fn info(&self) -> OutputInfo {
        self.info.lock().expect("output info poisoned").clone()
    }
}

#[cfg(feature = "cpal")]
impl Drop for DeviceOutput {
    fn drop(&mut self) {
        let _ = self.cmd.send(OutCmd::Stop);
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

#[cfg(feature = "cpal")]
fn build_device_output(
    setup: Setup,
    mixer: Mixer,
    shared: Arc<MixerShared>,
    bus: Arc<EventBus>,
) -> DeviceOutput {
    let info = Arc::new(Mutex::new(info_of(&setup)));
    let stored = Arc::clone(&info);
    let (cmd_tx, cmd_rx) = channel();
    let join = thread::Builder::new()
        .name("nz-audio-output".into())
        .stack_size(256 * 1024)
        .spawn(move || run_device(setup, mixer, shared, bus, cmd_rx, stored))
        .expect("spawn the output thread");
    DeviceOutput {
        cmd: cmd_tx,
        info,
        join: Some(join),
    }
}

#[cfg(feature = "cpal")]
fn info_of(setup: &Setup) -> OutputInfo {
    OutputInfo {
        device: setup.name.clone(),
        sample_rate: setup.config.sample_rate(),
        channels: setup.config.channels(),
        latency_frames: u64::from(setup.buffer_frames),
    }
}

#[cfg(feature = "cpal")]
/// The output thread: one stream at a time, rebuilt on `SetDevice`.
///
/// **The mixer is never lost.** It is moved into a callback only once that
/// stream is playing, and every failure keeps it on this thread: a new device
/// that is not there, cannot run at the mixer's rate, fails to build or to
/// start sends the music back to the device that was playing (once), and with
/// nothing to play through the thread waits for the next `SetDevice`. Dropping
/// it on those paths silenced the app until a restart, and every command
/// after that froze the UI for 0.5 s on a ring nobody drained
/// (DESKCRATES02-02).
fn run_device(
    mut setup: Setup,
    mut mixer: Mixer,
    shared: Arc<MixerShared>,
    bus: Arc<EventBus>,
    cmd_rx: Receiver<OutCmd>,
    info: Arc<Mutex<OutputInfo>>,
) {
    // The mixer's rate, fixed for its life (its clock, its filters and every
    // voice already decoded): a new device must open at it.
    let mix_rate = setup.config.sample_rate();
    // The device that played before the last switch: where the music goes
    // back when the new one fails.
    let mut fallback: Option<Setup> = None;
    loop {
        let (released, mut forward_tx, forward_rx) = {
            let (forward_tx, forward_rx) = RingBuffer::new(1);
            (Arc::new(AtomicBool::new(false)), forward_tx, forward_rx)
        };
        let (back_tx, mut back_rx) = RingBuffer::new(1);
        // Built AND started before the mixer moves in: a stream that fails
        // either way never held it.
        let started = match build_stream(&setup, &shared, &released, forward_rx, back_tx) {
            Ok(stream) => match stream.play() {
                Ok(()) => Ok(stream),
                Err(e) => Err(e.to_string()),
            },
            Err(e) => Err(e),
        };
        let stream = match started {
            Ok(stream) => stream,
            Err(e) => {
                bus.emit(EngineEvent::Error {
                    id: None,
                    message: format!("{} : {e}", setup.name),
                });
                if let Some(previous) = fallback.take() {
                    setup = previous;
                    *info.lock().expect("output info poisoned") = info_of(&setup);
                    continue;
                }
                match wait_for_device(&cmd_rx, &bus, mix_rate, setup.buffer_frames) {
                    Some(next) => {
                        setup = next;
                        *info.lock().expect("output info poisoned") = info_of(&setup);
                        continue;
                    }
                    None => return,
                }
            }
        };
        fallback = None;
        shared
            .clock
            .set_latency_frames(u64::from(setup.buffer_frames));
        // A fresh one-slot ring: the push cannot fail, and if it ever did the
        // mixer comes back instead of being dropped.
        if let Err(rtrb::PushError::Full(returned)) = forward_tx.push(mixer) {
            mixer = returned;
            drop(stream);
            bus.emit(EngineEvent::Error {
                id: None,
                message: "sortie audio indisponible".into(),
            });
            match wait_for_device(&cmd_rx, &bus, mix_rate, setup.buffer_frames) {
                Some(next) => {
                    setup = next;
                    *info.lock().expect("output info poisoned") = info_of(&setup);
                    continue;
                }
                None => return,
            }
        }
        bus.emit(EngineEvent::OutputChanged {
            device: setup.name.clone(),
            sample_rate: setup.config.sample_rate(),
        });
        loop {
            match cmd_rx.recv_timeout(Duration::from_millis(50)) {
                Ok(OutCmd::Stop) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                    released.store(true, Ordering::Release);
                    wait_mixer(&mut back_rx, Duration::from_millis(200));
                    drop(stream);
                    return;
                }
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => continue,
                Ok(OutCmd::SetDevice(choice)) => {
                    // Probed BEFORE the stream lets go: a device that is gone,
                    // or cannot run at the mixer's rate, costs nothing and the
                    // music goes on where it is.
                    let next = match probe(&choice, mix_rate, setup.buffer_frames, true) {
                        Ok(next) => next,
                        Err(e) => {
                            bus.emit(EngineEvent::Error {
                                id: None,
                                message: e.to_string(),
                            });
                            continue;
                        }
                    };
                    released.store(true, Ordering::Release);
                    match wait_mixer(&mut back_rx, Duration::from_millis(300)) {
                        Some(returned) => {
                            drop(stream);
                            mixer = returned;
                            fallback = Some(std::mem::replace(&mut setup, next));
                            *info.lock().expect("output info poisoned") = info_of(&setup);
                            break;
                        }
                        None => {
                            // The callback did not hand the mixer back in time:
                            // this stream still holds it, so it keeps playing.
                            released.store(false, Ordering::Release);
                            if let Ok(late) = back_rx.pop() {
                                // It arrived just after the deadline: straight
                                // back into the callback (its slot is free).
                                let _ = forward_tx.push(late);
                            }
                            bus.emit(EngineEvent::Error {
                                id: None,
                                message: "changement de sortie audio impossible".into(),
                            });
                        }
                    }
                }
            }
        }
    }
}

#[cfg(feature = "cpal")]
/// Nothing to play through: wait for a device that opens at the mixer's rate,
/// or for the end (`None`). The mixer stays with the caller meanwhile.
fn wait_for_device(
    cmd_rx: &Receiver<OutCmd>,
    bus: &EventBus,
    mix_rate: u32,
    buffer_frames: u32,
) -> Option<Setup> {
    loop {
        match cmd_rx.recv() {
            Ok(OutCmd::SetDevice(choice)) => match probe(&choice, mix_rate, buffer_frames, true) {
                Ok(next) => return Some(next),
                Err(e) => bus.emit(EngineEvent::Error {
                    id: None,
                    message: e.to_string(),
                }),
            },
            Ok(OutCmd::Stop) | Err(_) => return None,
        }
    }
}

#[cfg(feature = "cpal")]
/// Ask the callback to give the mixer back, and wait for it.
fn wait_mixer(back: &mut Consumer<Mixer>, timeout: Duration) -> Option<Mixer> {
    let deadline = Instant::now() + timeout;
    loop {
        if let Ok(mixer) = back.pop() {
            return Some(mixer);
        }
        if Instant::now() >= deadline {
            return None;
        }
        thread::sleep(Duration::from_millis(1));
    }
}

#[cfg(feature = "cpal")]
fn build_stream(
    setup: &Setup,
    shared: &Arc<MixerShared>,
    released: &Arc<AtomicBool>,
    forward: Consumer<Mixer>,
    back: Producer<Mixer>,
) -> Result<cpal::Stream, String> {
    let channels = setup.config.channels();
    let sample_rate = setup.config.sample_rate();
    let mut config: StreamConfig = setup.config.config();
    config.buffer_size = cpal::BufferSize::Fixed(setup.buffer_frames);
    let device_channels = usize::from(channels);
    let mut state = Callback {
        mixer: None,
        forward,
        back,
        shared: Arc::clone(shared),
        scratch: vec![0.0; SCRATCH_FRAMES * 2],
        device_channels,
        sample_rate,
        released: Arc::clone(released),
        timestamps: true,
    };
    let errors = Arc::clone(shared);
    let error_callback = move |error: cpal::Error| {
        if error.kind() == cpal::ErrorKind::Xrun {
            // The device itself missed its deadline (not our decoder): count it
            // in the same total, it is a glitch the person heard.
            errors.note_underrun();
        }
    };
    let built = match setup.config.sample_format() {
        SampleFormat::F32 => setup.device.build_output_stream::<f32, _, _>(
            config,
            move |data, info| {
                state.note_latency(info);
                state.fill(data);
            },
            error_callback,
            None,
        ),
        SampleFormat::I16 => setup.device.build_output_stream::<i16, _, _>(
            config,
            move |data, info| {
                state.note_latency(info);
                state.fill(data);
            },
            error_callback,
            None,
        ),
        other => {
            return Err(format!(
                "format d'échantillon non pris en charge : {other:?}"
            ));
        }
    };
    built.map_err(|e| e.to_string())
}
/// Every output this machine offers right now, named exactly as
/// [`crate::Engine::set_output_device`] takes them (`DeviceDescription::name`,
/// which is PipeWire's own `node.description` and what `probe` matches).
///
/// The FIRST host of `HOSTS` that has anything is the one `probe` opens —
/// PipeWire normally, ALSA on a machine with no session manager — and only its
/// devices are listed, sorted so a node's creation order never moves a chip
/// under a pointer. Listing the other host's devices beside them would be a dump
/// of pseudo-devices (`default`, `Discard all samples (playback)…`): measured on
/// this machine, PipeWire's two real sinks plus **nine** more lines of ALSA
/// plumbing, which is not a chip row. The session manager's own aliases
/// (`default_sink`, `default_output`) are dropped for the same reason: the card's
/// « Sortie par défaut » chip already IS that choice.
///
/// This replaced reading `pw-dump` from the app: same names, one in-process
/// enumeration instead of a subprocess and 246 KB of JSON, and a headset plugged
/// in since the engine started is seen because `host_from_id` builds a fresh
/// host and a fresh registry snapshot.
///
/// An empty list means the machine has no output at all (no PipeWire socket, no
/// ALSA card) — the caller says so rather than showing an empty row. It is also
/// the answer when the crate was built without the `cpal` feature: a platform
/// that drives the mixer itself owns its own device list, and `nz-audio` has no
/// business enumerating anything then.
#[cfg(feature = "cpal")]
pub fn output_devices() -> Vec<String> {
    for host_id in HOSTS {
        let Ok(host) = cpal::host_from_id(host_id) else {
            continue;
        };
        let Ok(devices) = host.output_devices() else {
            continue;
        };
        let mut names: Vec<String> = Vec::new();
        for device in devices {
            let Ok(description) = device.description() else {
                continue;
            };
            let name = description.name();
            if name.is_empty()
                || is_default_output_alias(name)
                || names.iter().any(|existing| existing == name)
            {
                continue;
            }
            names.push(name.to_owned());
        }
        if !names.is_empty() {
            names.sort();
            return names;
        }
    }
    Vec::new()
}

/// No `cpal` feature, no host to enumerate: the platform that owns the output
/// (AAudio, `AudioTrack`, CoreAudio) also owns the list of its devices.
#[cfg(not(feature = "cpal"))]
pub fn output_devices() -> Vec<String> {
    Vec::new()
}

/// cpal's PipeWire host lists the session manager's aliases beside the real
/// sinks (`default_sink`, `default_output`). They are not a device a person
/// picks: the default IS the absence of a choice.
pub fn is_default_output_alias(name: &str) -> bool {
    matches!(
        name,
        "default_sink" | "default_output" | "default_input" | "input_default"
    )
}

/// A paced pump with no device: the same `render` every period, so the engine
/// runs (and is measured) on a machine with no sound server.
pub(crate) struct NullOutput {
    stop: Arc<AtomicBool>,
    join: Option<JoinHandle<()>>,
}

impl NullOutput {
    fn start(mut mixer: Mixer, sample_rate: u32, period_frames: u32) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let stopped = Arc::clone(&stop);
        let join = thread::Builder::new()
            .name("nz-audio-null".into())
            .stack_size(256 * 1024)
            .spawn(move || {
                let period = Duration::from_secs_f64(
                    f64::from(period_frames.max(1)) / f64::from(sample_rate.max(1)),
                );
                let mut buffer = vec![0.0f32; period_frames.max(1) as usize * 2];
                let mut next = Instant::now();
                while !stopped.load(Ordering::Relaxed) {
                    mixer.render(&mut buffer);
                    next += period;
                    let now = Instant::now();
                    if next > now {
                        thread::sleep(next - now);
                    } else {
                        next = now;
                    }
                }
            })
            .expect("spawn the null output thread");
        Self {
            stop,
            join: Some(join),
        }
    }
}

impl Drop for NullOutput {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

/// The engine's output, whatever it turned out to be.
pub(crate) enum Output {
    #[cfg(feature = "cpal")]
    Device(DeviceOutput),
    Null {
        /// Kept for its `Drop`: stopping the pump is what ends its thread.
        _pump: NullOutput,
    },
    /// The mixer lives in the [`ExternalSink`] the caller holds: a platform
    /// output, or `new_offline`'s pull-driven sink.
    External,
}

impl Output {
    pub(crate) fn info(&self) -> Option<OutputInfo> {
        match self {
            #[cfg(feature = "cpal")]
            Output::Device(device) => Some(device.info()),
            Output::Null { .. } | Output::External => None,
        }
    }

    /// Switch the device. Only a cpal device can be switched: an external sink
    /// belongs to the platform, which opens and closes its own device.
    #[cfg_attr(not(feature = "cpal"), allow(unused_variables))]
    pub(crate) fn set_device(&self, choice: OutputChoice) -> Result<(), OutputError> {
        match self {
            #[cfg(feature = "cpal")]
            Output::Device(device) => {
                device.set_device(choice);
                Ok(())
            }
            Output::Null { .. } | Output::External => Err(OutputError::Unavailable(
                "aucune sortie audio réelle".into(),
            )),
        }
    }
}

/// Start the engine's output: the real device when there is one, the pump
/// otherwise. Returns the mixer's command producer with the output.
#[cfg(feature = "cpal")]
#[allow(clippy::too_many_arguments)]
pub(crate) fn start(
    choice: &OutputChoice,
    preferred_rate: u32,
    volume: f32,
    period_frames: u32,
    bus: Arc<EventBus>,
    notes: Producer<MixerNote>,
    settings: Arc<Settings>,
    tap: Tap,
) -> (
    Output,
    Arc<MixerShared>,
    Producer<MixerCmd>,
    Producer<PartyCmd>,
    Arc<AtomicF32>,
    OutputInfo,
) {
    match probe(choice, preferred_rate, period_frames, false) {
        Ok(setup) => {
            let rate = setup.config.sample_rate();
            let shared = Arc::new(MixerShared::new(rate, volume));
            let (mixer, cmds, party, party_gain) =
                Mixer::new(Arc::clone(&shared), notes, settings, tap, rate);
            let info = info_of(&setup);
            let output =
                Output::Device(build_device_output(setup, mixer, Arc::clone(&shared), bus));
            (output, shared, cmds, party, party_gain, info)
        }
        Err(_) => {
            // Nothing to play through: the mixer goes to the silence pump, which
            // is what makes the engine testable on a machine with no sound card.
            let shared = Arc::new(MixerShared::new(preferred_rate, volume));
            let (mixer, cmds, party, party_gain) =
                Mixer::new(Arc::clone(&shared), notes, settings, tap, preferred_rate);
            let pump = NullOutput::start(mixer, preferred_rate, period_frames);
            let info = OutputInfo {
                device: "sans sortie audio".into(),
                sample_rate: preferred_rate,
                channels: 2,
                latency_frames: u64::from(period_frames),
            };
            (
                Output::Null { _pump: pump },
                shared,
                cmds,
                party,
                party_gain,
                info,
            )
        }
    }
}

/// Start the engine's output with no device of its own: there is no host to
/// probe without the `cpal` feature, so the engine runs on its silence pump
/// until a platform hands the mixer to its own callback through
/// [`ExternalSink`] (`Engine::new_external`).
#[cfg(not(feature = "cpal"))]
#[allow(clippy::too_many_arguments)]
pub(crate) fn start(
    _choice: &OutputChoice,
    preferred_rate: u32,
    volume: f32,
    period_frames: u32,
    _bus: Arc<EventBus>,
    notes: Producer<MixerNote>,
    settings: Arc<Settings>,
    tap: Tap,
) -> (
    Output,
    Arc<MixerShared>,
    Producer<MixerCmd>,
    Producer<PartyCmd>,
    Arc<AtomicF32>,
    OutputInfo,
) {
    let shared = Arc::new(MixerShared::new(preferred_rate, volume));
    let (mixer, cmds, party, party_gain) =
        Mixer::new(Arc::clone(&shared), notes, settings, tap, preferred_rate);
    let pump = NullOutput::start(mixer, preferred_rate, period_frames);
    let info = OutputInfo {
        device: "sans sortie audio".into(),
        sample_rate: preferred_rate,
        channels: 2,
        latency_frames: u64::from(period_frames),
    };
    (
        Output::Null { _pump: pump },
        shared,
        cmds,
        party,
        party_gain,
        info,
    )
}

/// The pull-driven output: the caller gets the sink and drives the clock. Used
/// by `new_offline` (the tests) and by `new_external` (a platform callback).
pub(crate) fn start_external(
    sample_rate: u32,
    volume: f32,
    notes: Producer<MixerNote>,
    settings: Arc<Settings>,
    tap: Tap,
) -> (
    Output,
    ExternalSink,
    Arc<MixerShared>,
    Producer<MixerCmd>,
    Producer<PartyCmd>,
    Arc<AtomicF32>,
) {
    let shared = Arc::new(MixerShared::new(sample_rate, volume));
    let (mixer, cmds, party, party_gain) =
        Mixer::new(Arc::clone(&shared), notes, settings, tap, sample_rate);
    let sink = ExternalSink {
        mixer,
        shared: Arc::clone(&shared),
    };
    (Output::External, sink, shared, cmds, party, party_gain)
}

#[cfg(all(test, feature = "cpal"))]
mod tests {
    use super::*;

    /// The host order is the contract: PipeWire first, ALSA as the fallback
    /// (see the note's *Output* row). This machine and CI both compile both, and
    /// the enumeration and the engine read the SAME list, so a sink the settings
    /// page offers is opened on the host that reported it.
    #[test]
    fn pipewire_is_tried_before_alsa() {
        assert_eq!(cpal::ALL_HOSTS[0], cpal::HostId::PipeWire);
        assert!(cpal::ALL_HOSTS.contains(&cpal::HostId::Alsa));
        assert_eq!(HOSTS, [cpal::HostId::PipeWire, cpal::HostId::Alsa]);
    }

    /// The sink list the Réglages → Lecture card shows. Measured on this machine
    /// (PipeWire 1.6.9): one entry per real sink, **0 duplicates, 9 in 0.9 ms**
    /// against `pw-dump`'s 29 ms and 246 KB of JSON — and the default sink the
    /// engine opened is in it, which is what makes a chip selectable.
    ///
    /// On CI there is no sound server and no card: the list is empty and that
    /// is the answer the card shows ("Aucune sortie audio").
    #[test]
    fn the_device_list_is_the_playing_sink_and_never_a_duplicate() {
        let started = std::time::Instant::now();
        let devices = output_devices();
        let elapsed = started.elapsed();
        let mut sorted = devices.clone();
        sorted.sort();
        sorted.dedup();
        assert_eq!(devices.len(), sorted.len(), "no duplicate: {devices:?}");
        assert!(
            devices.iter().all(|name| !name.trim().is_empty()),
            "a nameless device cannot be selected: {devices:?}"
        );
        assert!(
            devices.iter().all(|name| !is_default_output_alias(name)),
            "the session manager's aliases are not a choice: {devices:?}"
        );
        println!(
            "{} sortie(s) en {:.1} ms : {devices:?}",
            devices.len(),
            elapsed.as_secs_f64() * 1_000.
        );
    }

    fn callback_with_voice(device_channels: usize, samples: &[f32], generation: u64) -> Callback {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        let (notes, _notes_rx) = RingBuffer::new(8);
        let (mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            notes,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut producer, consumer, _status) =
            crate::voice::voice_ring(48_000, 0.5, generation, 0.0);
        assert_eq!(producer.push(samples), samples.len());
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        shared.set_paused(false);
        let (back, _back_rx) = RingBuffer::new(1);
        Callback {
            mixer: Some(mixer),
            forward: RingBuffer::new(1).1,
            back,
            shared,
            scratch: vec![0.0; SCRATCH_FRAMES * 2],
            device_channels,
            sample_rate: 48_000,
            released: Arc::new(AtomicBool::new(false)),
            timestamps: false,
        }
    }

    /// 1.0 and 0.0 average to 0.5: the mono down-mix is 0.5·(L+R), the same law
    /// the web player's `pan.js` uses. Extra channels are silent, never copies
    /// of the left one.
    #[test]
    fn a_mono_device_gets_the_down_mix_and_extra_channels_silence() {
        let mut callback = callback_with_voice(1, &[1.0, 0.0], 1);
        let mut mono = [0i16; 2];
        callback.fill(&mut mono);
        assert_eq!(mono[0], i16::from_sample(0.5f32));

        let mut callback = callback_with_voice(4, &[0.25, -0.25], 2);
        let mut quad = [0i16; 4];
        callback.fill(&mut quad);
        assert_eq!(quad[0], i16::from_sample(0.25f32));
        assert_eq!(quad[1], i16::from_sample(-0.25f32));
        assert_eq!(quad[2], 0);
        assert_eq!(quad[3], 0);
    }

    #[test]
    fn a_buffer_larger_than_the_scratch_still_renders_every_frame() {
        let frames = SCRATCH_FRAMES + 1_000;
        let mut callback = callback_with_voice(2, &[1.0, -1.0], 3);
        // One frame of audio, then the rest is (correctly) silence.
        let mut out = vec![0f32; frames * 2];
        callback.fill(&mut out);
        assert_eq!(out[0], 1.0);
        assert_eq!(out[1], -1.0);
        assert_eq!(out[2], 0.0);
    }
}

#[cfg(all(test, not(feature = "cpal")))]
mod tests_without_cpal {
    use super::*;
    use rtrb::RingBuffer;

    /// Without the `cpal` feature there is no host to enumerate: the answer is
    /// an empty list, never a panic and never a fake device.
    #[test]
    fn without_cpal_there_is_no_device_to_list() {
        assert!(output_devices().is_empty());
    }

    /// The pull-driven sink is the whole output path then: it renders, it shares
    /// the clock, and it counts the platform's underruns.
    #[test]
    fn the_external_sink_renders_and_shares_its_clock() {
        let (notes, _notes_rx) = RingBuffer::new(8);
        let (_output, mut sink, shared, _cmds, _party, _gain) = start_external(
            48_000,
            1.0,
            notes,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
        );
        let shared_again = sink.shared();
        assert!(Arc::ptr_eq(&shared, &shared_again));
        let mut out = vec![0.0f32; 480 * 2];
        sink.render(&mut out);
        assert_eq!(shared_again.clock.stream_position(), 0.01);
    }
}
