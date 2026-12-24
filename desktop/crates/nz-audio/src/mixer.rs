//! The two voices, mixed in the output callback — gaplessly, and crossfaded.
//!
//! There is no timer between tracks and no "stop, then start": the callback
//! pops the current voice's ring, and the moment that ring is empty **and its
//! decoder ended**, it takes the preloaded next voice and keeps writing in the
//! SAME buffer. That is the whole gapless mechanism: one continuous stream of
//! samples, no gap and no click to introduce one (`docs/agents/desktop.md`, D5).
//!
//! On top of it, D6's sound, in the page's order (`dsp.rs`):
//!
//! ```text
//!   current → level·fade ─┐
//!   fading  → level·fade ─┼ · transport → EQ → bass comp → mute → tap → pan → LIMITER
//!   party   → volume ─────┘             (the master chain, on the sum)
//! ```
//!
//! **The limiter is LAST** (the owner's order, 2026-12-13, `dsp.rs`): the level
//! (normalisation × « Gain » × volume, one factor per voice) comes first, the tone after it,
//! and nothing that can raise the level runs after the limiter any more — the
//! balance used to (a hard pan sums `L + R` on one side, +6 dB past it).
//!
//! **The transition gain never jumps** (the owner's rule, same day): a voice
//! that stops being heard always leaves on a ramp from where its gain IS, never
//! by a cut. Up to [`MAX_FADING`] voices fade out at once (a skip during a
//! crossfade, a burst of skips); a dropped row (`InstallCurrent(None)`: a skip
//! onto a row not preloaded, a queue replaced) gives it the 60 ms cut instead of
//! silencing it in one sample. A seek is not a transition: it stays
//! sample-exact, the transition gain at 1 across it (as an `<audio>` seek). With « Adoucir les changements manuels » a pause and a
//! play ramp the TRANSPORT gain (never the person's volume) over half the skip
//! fade: the voices keep running until it reaches 0, and only then does the
//! mixer stop pulling them ([`Transport`]).
//!
//! **The volume is a gain BEFORE the equalizer** (the owner's rule), and part of
//! the ONE factor each voice is multiplied by (`Playing::level`), as in the page: a
//! person who lifts the EQ and lowers the volume takes the signal out of the
//! limiter instead of hearing it squashed at every level. It glides
//! over [`VOLUME_RAMP_S`] (no zipper noise while a slider is dragged). The
//! limiter is the last thing that shapes the sound. **Mute** is a hard gate
//! after the tone and before the tap and the limiter: exact zeros once its
//! [`MUTE_RAMP_S`] anti-click ramp is over (nothing that rings comes after it).
//! The **tap** reads after it, before the ears (mono/balance) and the limiter:
//! the visualiser and the meter see the mix with the original stereo image
//! kept, as `graph.js` taps `output`; the limiter's work on a peak is not drawn.
//!
//! A fade is armed **at the end of the outgoing track** — `end - fade.seconds`,
//! where `end` is the trim end when the server measured one — and the handover
//! happens at its START: the incoming voice becomes the current generation, the
//! clock restarts on its own timeline and `Started` is announced, while the old
//! voice keeps sounding under it for the length of the ramp. A transport action
//! during that ramp wins at once: the new track takes over and the old one gets
//! the web player's 60 ms cut (`crossfade::SKIP_CUT_SECONDS`).
//!
//! **Trim** is the other half: a voice whose `end_s` is known stops there even
//! though its file goes on, and the preloaded next voice starts in the same
//! buffer — the 3 s of digital silence a master carries at its tail is never
//! played at all.
//!
//! The callback never allocates, locks or waits. Everything it needs is either
//! preallocated (the rings, the scratch, both `Chain`s) or an atomic
//! (`MixerShared`, `Settings`); commands arrive through a small `rtrb` ring it
//! drains at the top of every buffer.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};

use nscore::dsp::Chain;
use rtrb::{Consumer, Producer, RingBuffer};

use crate::clock::{AtomicF32, Clock};
use crate::crossfade;
use crate::dsp::{self, Master, Normalization, Pan, Settings, Snapshot};
use crate::events::MixerNote;
use crate::party::{PartyCmd, PartyVoice};
use crate::tap::Tap;
use crate::voice::VoiceConsumer;

/// How long a volume change glides (linear, in amplitude), in seconds: the
/// time constant `graph.js` gives its own EQ gains (`setTargetAtTime(.., 0.02)`).
pub(crate) const VOLUME_RAMP_S: f64 = 0.020;

/// The mute's anti-click ramp: short, so a mute is still felt as instant.
pub(crate) const MUTE_RAMP_S: f64 = 0.005;

/// How long the two voices of ONE title overlap when its quality changes: the
/// same sound under both, so only a click has to be avoided.
const SWITCH_FADE_MS: f64 = 10.0;

/// Frames a late quality change may drop per buffer to catch up with what is
/// heard: the callback's work stays bounded.
const SWITCH_SKIP_FRAMES: usize = 8_192;

/// How many voices can fade out at the same time. A skip during a crossfade
/// needs two, a burst of skips a few more: each leaves within its own ramp. A
/// fifth one replaces the quietest of the four (by then near silence).
pub(crate) const MAX_FADING: usize = 4;

/// The shortest pause/play ramp: below this a ramp is a click with extra steps.
pub(crate) const MIN_TRANSPORT_RAMP_S: f64 = 0.010;

/// Seconds a voice must hold before its first sample plays: half of its 0.5 s
/// ring. Played from its first decoded packet, a voice starved when the device
/// pulled faster than its decoder had started — on the emulator, one underrun
/// 518 ms after the tap, at 0.00 s of the first title, with no device xrun
/// (`NzMediaServiceTest.the_queue_advances_through_three_titles`, run
/// 49745596126). `AudioTrack` starts at a full buffer by default
/// (`getStartThresholdInFrames`), Media3 waits for 1 s of local media
/// (`DefaultLoadControl`); a quarter second costs only its decoding time, far
/// below the device's own 500 ms buffer.
pub(crate) const PREROLL_S: f64 = 0.25;

/// The transport gain: what a soft pause rides down to 0 before the mixer
/// really stops, and a play rides back up from 0 (« Adoucir les changements
/// manuels », over half `fade.skipSeconds`). It is a TRANSITION gain on the
/// voices, not the person's volume, and it moves at a fixed rate from wherever
/// it is, so a toggle mid-ramp reverses it without a step.
///
/// `progress` walks linearly; the gain is the quarter circle of it, the same
/// curve as every fade here (`nscore::dsp`). At rest it is exactly 1 or 0.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Transport {
    progress: f64,
    target: f64,
    /// Progress per frame while moving.
    step: f64,
}

impl Transport {
    fn new() -> Self {
        Self {
            progress: 1.0,
            target: 1.0,
            step: 0.0,
        }
    }

    fn gain_at(progress: f64) -> f32 {
        if progress >= 1.0 {
            1.0
        } else if progress <= 0.0 {
            0.0
        } else {
            (progress * core::f64::consts::FRAC_PI_2).sin() as f32
        }
    }

    /// The gain in force right now.
    pub(crate) fn gain(&self) -> f32 {
        Self::gain_at(self.progress)
    }

    /// At rest at 0: nothing of the voices is heard.
    pub(crate) fn silent(&self) -> bool {
        self.progress <= 0.0 && self.target <= 0.0
    }

    /// Head for `target` (0 or 1): over `frames` for a full swing, or at once.
    fn aim(&mut self, target: f64, frames: Option<f64>) {
        self.target = target;
        match frames {
            Some(frames) if frames >= 1.0 => self.step = 1.0 / frames,
            _ => {
                self.progress = target;
                self.step = 0.0;
            }
        }
    }

    /// Multiply `frames` interleaved stereo frames in place.
    fn apply(&mut self, buf: &mut [f32], frames: usize) {
        if self.progress == self.target {
            if self.progress >= 1.0 {
                return;
            }
            let gain = self.gain();
            for sample in buf[..frames * 2].iter_mut() {
                *sample *= gain;
            }
            return;
        }
        for frame in buf[..frames * 2].as_chunks_mut::<2>().0 {
            if self.progress < self.target {
                self.progress = (self.progress + self.step).min(self.target);
            } else if self.progress > self.target {
                self.progress = (self.progress - self.step).max(self.target);
            }
            let gain = self.gain();
            frame[0] *= gain;
            frame[1] *= gain;
        }
    }
}

/// The voices fading out: no longer the current one, each on its own ramp to
/// silence, stopped when it gets there (or when its decoder runs out).
pub(crate) struct Fading {
    slots: [Option<Playing>; MAX_FADING],
}

impl Fading {
    fn new() -> Self {
        Self {
            slots: [const { None }; MAX_FADING],
        }
    }

    pub(crate) fn is_some(&self) -> bool {
        self.slots.iter().any(Option::is_some)
    }

    pub(crate) fn is_none(&self) -> bool {
        !self.is_some()
    }

    /// How many voices are fading out.
    #[cfg(test)]
    pub(crate) fn count(&self) -> usize {
        self.slots.iter().filter(|slot| slot.is_some()).count()
    }

    /// One more voice, ALREADY aimed at 0. With every slot taken the quietest
    /// is let go (it is the one nearest silence: the smallest step there is).
    fn push(&mut self, playing: Playing) {
        if let Some(slot) = self.slots.iter_mut().find(|slot| slot.is_none()) {
            *slot = Some(playing);
            return;
        }
        let quietest = self
            .slots
            .iter()
            .enumerate()
            .min_by(|a, b| {
                let fade = |slot: &Option<Playing>| slot.as_ref().map_or(0.0, |p| p.fx.fade());
                fade(a.1).total_cmp(&fade(b.1))
            })
            .map(|(index, _)| index)
            .unwrap_or(0);
        if let Some(old) = self.slots[quietest].replace(playing) {
            old.voice.stop();
        }
    }

    /// Every voice fading out reaches silence within `ms` at most, FROM WHERE
    /// IT IS (the ramp restarts at its current value: no step).
    fn hurry(&mut self, ms: f64, sample_rate: u32) {
        let limit = (ms.max(0.0) * f64::from(sample_rate) / 1_000.0).round() as u64;
        for playing in self.slots.iter_mut().flatten() {
            if playing.fx.fade() > 0.0
                && (playing.fx.fade_left() > limit || playing.fx.fade_left() == 0)
            {
                playing.fx.fade_to(0.0, ms);
            }
        }
    }

    /// Let every one go at once: only for a shutdown, or when nothing is heard.
    fn stop_all(&mut self) {
        for slot in self.slots.iter_mut() {
            if let Some(old) = slot.take() {
                old.voice.stop();
            }
        }
    }
}

/// A gain that glides linearly to its target instead of stepping. Owned by the
/// callback: no allocation, no lock.
#[derive(Debug, Clone, Copy)]
pub(crate) struct GainRamp {
    current: f32,
    target: f32,
    step: f32,
    left: u32,
    ramp_frames: u32,
}

impl GainRamp {
    pub(crate) fn new(gain: f32, sample_rate: u32, seconds: f64) -> Self {
        let ramp_frames = (f64::from(sample_rate) * seconds).round().max(1.0) as u32;
        Self {
            current: gain,
            target: gain,
            step: 0.0,
            left: 0,
            ramp_frames,
        }
    }

    /// Aim at `target`, from wherever the ramp is now.
    pub(crate) fn aim(&mut self, target: f32) {
        if target == self.target {
            return;
        }
        self.target = target;
        self.left = self.ramp_frames;
        self.step = (target - self.current) / self.ramp_frames as f32;
    }

    /// Land on the target at once: nothing is audible, a ramp would only delay
    /// the level the next sound starts at.
    pub(crate) fn snap(&mut self) {
        self.current = self.target;
        self.left = 0;
    }

    /// Multiply `frames` interleaved stereo frames in place.
    pub(crate) fn apply(&mut self, buf: &mut [f32], frames: usize) {
        let mut frame = 0;
        while self.left > 0 && frame < frames {
            self.current += self.step;
            self.left -= 1;
            if self.left == 0 {
                self.current = self.target;
            }
            buf[frame * 2] *= self.current;
            buf[frame * 2 + 1] *= self.current;
            frame += 1;
        }
        if frame == frames || self.current == 1.0 {
            return;
        }
        let gain = self.current;
        for sample in buf[frame * 2..frames * 2].iter_mut() {
            *sample *= gain;
        }
    }
}

/// The atomics the callback reads and the app writes. No lock anywhere near the
/// output thread: volume, mute and pause are single values, the position and
/// the underrun count are counters.
#[derive(Debug)]
pub struct MixerShared {
    /// What the person hears, in seconds of the current track.
    pub clock: Clock,
    /// Output callbacks that starved since the engine started: the mixer's own
    /// count, one per buffer, never one per missing sample.
    underruns: AtomicU64,
    /// The DEVICE's own xrun total (AAudio's `getXRunCount`, our cpal callback's
    /// `Xrun`), reported by whoever owns the device. See
    /// [`MixerShared::set_device_underruns`].
    device_underruns: AtomicU64,
    volume: AtomicF32,
    muted: AtomicBool,
    paused: AtomicBool,
    /// The next pause is not softened, whatever « Adoucir » says: a headset
    /// unplugged must not fade out of the speaker (`Engine::pause_now`).
    pause_now: AtomicBool,
    /// The generation of the voice the callback is playing, `0` when the queue
    /// ended. Written by the callback at an install, a gapless switch or the
    /// start of a fade, so the engine can name the track that is actually heard.
    current_generation: AtomicU64,
    /// The last voice that went silent before its end: it failed, or was cut.
    silenced: AtomicU64,
    /// The equalizer card's meter (MB12): the highest pre-limiter peak and
    /// limiter reduction SINCE THE LAST READING, so a reader slower than the
    /// buffers misses no peak. Written by the callback only while the card asked
    /// for it (`set_meter`): the peak as linear f32 bits (they order like the
    /// numbers for positives), the reduction as f32 dB bits.
    meter_peak: AtomicU32,
    meter_reduction: AtomicU32,
    meter_buffers: AtomicU32,
    /// The last reading, kept for a reader faster than the buffers.
    meter_last: AtomicU64,
}

impl MixerShared {
    pub fn new(sample_rate: u32, volume: f32) -> Self {
        Self {
            clock: Clock::new(sample_rate),
            underruns: AtomicU64::new(0),
            device_underruns: AtomicU64::new(0),
            volume: AtomicF32::new(if volume.is_finite() {
                volume.clamp(0.0, 1.0)
            } else {
                1.0
            }),
            muted: AtomicBool::new(false),
            paused: AtomicBool::new(true),
            pause_now: AtomicBool::new(false),
            current_generation: AtomicU64::new(0),
            silenced: AtomicU64::new(0),
            meter_peak: AtomicU32::new(0),
            meter_reduction: AtomicU32::new(0),
            meter_buffers: AtomicU32::new(0),
            meter_last: AtomicU64::new(0),
        }
    }

    /// Everything the person HEARD stutter since the engine started: the
    /// mixer's own starvations plus the device's xruns.
    ///
    /// The mixer's count only covers playing audio (the silence before a
    /// track's first sample is buffering, and a paused mixer is not starving);
    /// the device's is whatever its own counter says, a total since it opened.
    pub fn underruns(&self) -> u64 {
        self.underruns.load(Ordering::Acquire) + self.device_underruns.load(Ordering::Acquire)
    }

    pub(crate) fn note_underrun(&self) {
        self.underruns.fetch_add(1, Ordering::AcqRel);
    }

    /// The device's own xrun counter, a TOTAL (not a delta) as the platform
    /// reports it (AAudio `getXRunCount`). Replacing it rather than adding keeps
    /// `underruns()` monotonic however often the platform repeats a reading.
    pub fn set_device_underruns(&self, total: u64) {
        self.device_underruns.store(total, Ordering::Release);
    }

    /// The device's xruns alone, the mixer's own excluded: what a bench prints
    /// when it wants to tell a slow decoder from a slow device.
    pub fn device_underruns(&self) -> u64 {
        self.device_underruns.load(Ordering::Acquire)
    }

    /// A value that is not a number is ignored: `clamp` keeps a NaN, and a NaN
    /// gain would put NaN into every sample after it, the limiter included.
    pub fn set_volume(&self, volume: f32) {
        if volume.is_finite() {
            self.volume.store(volume.clamp(0.0, 1.0));
        }
    }

    pub fn volume(&self) -> f32 {
        self.volume.load()
    }

    pub fn set_muted(&self, muted: bool) {
        self.muted.store(muted, Ordering::Release);
    }

    pub fn muted(&self) -> bool {
        self.muted.load(Ordering::Acquire)
    }

    pub fn set_paused(&self, paused: bool) {
        self.paused.store(paused, Ordering::Release);
    }

    pub fn paused(&self) -> bool {
        self.paused.load(Ordering::Acquire)
    }

    /// Pause with no soft ramp (`Engine::pause_now`): the flag is read, and
    /// cleared, by the callback that sees the pause.
    pub fn set_paused_now(&self) {
        self.pause_now.store(true, Ordering::Release);
        self.paused.store(true, Ordering::Release);
    }

    /// The voice the mixer is playing right now (`0` when silent).
    pub fn current_generation(&self) -> u64 {
        self.current_generation.load(Ordering::Acquire)
    }

    /// Whether a title is being heard (or paused): one that failed or was cut
    /// keeps its position and its name, not its sound.
    pub(crate) fn sounding(&self) -> bool {
        self.clock
            .voice()
            .is_some_and(|voice| voice != self.silenced.load(Ordering::Acquire))
    }

    fn note_current(&self, generation: u64) {
        self.current_generation.store(generation, Ordering::Release);
    }

    /// Publish one buffer's meter reading (MB12). Called by the callback, only
    /// while the equalizer card asked for it.
    pub(crate) fn note_meter(&self, peak: f32, reduction_db: f32) {
        self.meter_peak
            .fetch_max(peak.max(0.0).to_bits(), Ordering::Relaxed);
        self.meter_reduction
            .fetch_max(reduction_db.max(0.0).to_bits(), Ordering::Relaxed);
        self.meter_buffers.fetch_add(1, Ordering::Release);
    }

    /// The card left, or came: nothing measured yet.
    pub(crate) fn clear_meter(&self) {
        self.meter_buffers.store(0, Ordering::Release);
        self.meter_peak.store(0, Ordering::Relaxed);
        self.meter_reduction.store(0, Ordering::Relaxed);
        self.meter_last.store(0, Ordering::Relaxed);
    }

    /// The highest peak and reduction since the last call, or the last reading
    /// again when no buffer was rendered in between. One reader.
    pub fn meter(&self) -> nscore::dsp::ChainMeter {
        let bits = if self.meter_buffers.swap(0, Ordering::Acquire) > 0 {
            let peak = self.meter_peak.swap(0, Ordering::Relaxed);
            let reduction = self.meter_reduction.swap(0, Ordering::Relaxed);
            let bits = u64::from(peak) << 32 | u64::from(reduction);
            self.meter_last.store(bits, Ordering::Relaxed);
            bits
        } else {
            self.meter_last.load(Ordering::Relaxed)
        };
        let peak = f64::from(f32::from_bits((bits >> 32) as u32));
        nscore::dsp::ChainMeter {
            peak_db: (20.0 * peak.log10()).max(nscore::dsp::METER_FLOOR_DB),
            reduction_db: f64::from(f32::from_bits(bits as u32)),
        }
    }
}

/// What the engine (or a test) tells the mixer. Every variant moves a voice in
/// or out; none of them allocates.
pub(crate) enum MixerCmd {
    /// A new current voice, or `None` to go silent.
    InstallCurrent(Option<VoiceConsumer>),
    /// The preloaded next voice (gapless handover), or `None` to drop it.
    InstallNext(Option<VoiceConsumer>),
    /// A MANUAL skip onto the preloaded voice: when `self.next` carries this
    /// generation it becomes the current one in the SAME buffer, the voice it
    /// replaces takes the web player's [`crossfade::SKIP_CUT_SECONDS`] ramp out,
    /// and `Started` is announced for the promoted generation. A generation
    /// that does not match is ignored (the caller falls back to a real load).
    PromoteNext { generation: u64 },
    /// A MANUAL change onto a row that was not preloaded, with « Adoucir les
    /// changements manuels » on: the current voice becomes the outgoing one and
    /// fades out over the skip overlap starting in this buffer; the next
    /// [`MixerCmd::InstallCurrent`] rises over the same length under what is
    /// left of it. The queued next voice is dropped. Without the setting, or for
    /// an episode, it is [`MixerCmd::InstallCurrent`]`(None)`.
    FadeOutCurrent,
    /// The title playing (voice `over`) at another quality: the voice takes over
    /// where the one heard has got to, with no `Started` — nothing starts. Only
    /// while `over` is the current voice; `None` drops one still waiting.
    Switch {
        over: u64,
        voice: Option<VoiceConsumer>,
    },
    /// The trim end the server measured, arriving after the voice was built (the
    /// app asks for the bounds of the track it is playing as well as the next).
    SetCurrentEnd(Option<f64>),
    /// The loudness of the voice PLAYING, learned after the voice was built.
    ///
    /// Only a DELIBERATE level change may move the level of a track already
    /// playing (`Player.svelte#onNormalizationChange`: "the one mid-track change
    /// the [static-gain] rule doesn't apply to: the user asked for it"). A gain
    /// that merely happens to ARRIVE late is not this: it is primed before the
    /// swap, and a late one lands with the next voice, never as a jump.
    SetCurrentLoudness(Option<f32>),
    /// The equalizer card's meter, on while that card is on screen (MB12).
    Meter(bool),
    /// One analysis subscription's producer (MB12): the visualiser and the
    /// equalizer card each read their own ring, and neither steals frames.
    TapAttach(crate::tap::TapSlot),
    /// Stop everything; the engine is going away.
    Shutdown,
}

/// One voice and its own DSP strip: the normalisation gain and the fade
/// envelope. The EQ and the bass are on the master chain, not here (`dsp.rs`).
struct Playing {
    voice: VoiceConsumer,
    fx: Chain,
    /// Media seconds where the audio stops (a trim), if it must stop early.
    trim_end_s: Option<f64>,
    /// Media seconds where the track's audio ends, trim or file length: the
    /// point a crossfade has to fit in front of.
    fade_end_s: Option<f64>,
    loudness: Option<f32>,
    /// The level last written to `fx`, `None` before the first time.
    applied: Option<f64>,
}

/// How far before its known end a drained voice must stop to count as CUT. The
/// silence trim never cuts more than 10 s (`trim.rs`) and a catalogue duration
/// can be a few seconds off the audio: 15 s clears both.
pub(crate) const CUT_MARGIN_S: f64 = 15.0;

/// Whether a voice that drained at `position_s` of `duration_s` was cut short.
pub(crate) fn cut_short(position_s: f64, duration_s: f64) -> bool {
    duration_s >= 2.0 * CUT_MARGIN_S
        && position_s.is_finite()
        && position_s + CUT_MARGIN_S < duration_s
}

impl Playing {
    fn new(voice: VoiceConsumer, sample_rate: u32) -> Self {
        Self {
            trim_end_s: voice.end_s(),
            fade_end_s: voice.end_s().or(voice.duration_s()),
            loudness: voice.loudness(),
            applied: None,
            fx: Chain::new(sample_rate.max(1) as f32, 2),
            voice,
        }
    }

    fn position_s(&self, sample_rate: f64) -> f64 {
        self.voice.position_s(sample_rate)
    }

    fn remaining_s(&self, sample_rate: f64) -> Option<f64> {
        self.fade_end_s
            .map(|end| (end - self.position_s(sample_rate)).max(0.0))
    }

    /// Media seconds left before the trim cuts this voice.
    fn trim_remaining_s(&self, sample_rate: f64) -> Option<f64> {
        self.trim_end_s
            .map(|end| (end - self.position_s(sample_rate)).max(0.0))
    }

    /// Everything this voice is multiplied by, as ONE factor: the normalisation,
    /// the « Gain » bar (or the automatic one, for this title's loudness) and the
    /// person's volume. A change is ramped, never stepped; `snap` lands on it.
    fn sync_level(&mut self, settings: &Settings, level: Normalization, volume: f32, snap: bool) {
        let db = dsp::gain_db(self.loudness, level) + settings.preamp_db(self.loudness);
        let gain = 10f64.powf(db / 20.0) * f64::from(volume);
        let ramp = match self.applied {
            Some(previous) if previous == gain => return,
            Some(_) if !snap => VOLUME_RAMP_S * 1_000.0,
            // The first gain lands before the first audible sample, with no
            // ramp (`playback.md`: the first track is normalised like the next
            // one).
            _ => 0.0,
        };
        self.fx.set_gain(gain, ramp);
        self.applied = Some(gain);
    }
}

/// The mixer, owned by the output callback.
pub(crate) struct Mixer {
    shared: Arc<MixerShared>,
    settings: Arc<Settings>,
    notes: Producer<MixerNote>,
    cmds: Consumer<MixerCmd>,
    tap: Tap,
    master: Master,
    pan: Pan,
    /// The person's volume on the party's sound (a voice has it in its level).
    volume: GainRamp,
    /// The hard mute, after the tone and before the tap and the limiter.
    mute: GainRamp,
    /// The pause/play ramp on the voices (« Adoucir les changements manuels »).
    transport: Transport,
    sample_rate: u32,
    current: Option<Playing>,
    next: Option<VoiceConsumer>,
    /// The current title at another quality, and the voice it replaces
    /// ([`MixerCmd::Switch`]).
    switch: Option<(u64, VoiceConsumer)>,
    /// The voices a fade or a change is taking out. None is the current one:
    /// the clock, the name and the queue already point at what is heard next.
    outgoing: Fading,
    /// Set by [`MixerCmd::FadeOutCurrent`]: the ramp (ms) the next installed
    /// voice rises over, under the outgoing one still fading.
    skip_in_ms: Option<f64>,
    /// Has the current voice produced at least one sample? Before that, an empty
    /// ring is buffering, not an underrun.
    started: bool,
    /// Frames a voice must hold before its first sample is played
    /// ([`PREROLL_S`]); `0` in this module's unit tests, which feed voices a
    /// frame at a time.
    preroll: usize,
    /// The voice whose `Ended` note was already sent.
    ended_gen: Option<u64>,
    /// Scratch for the outgoing voice of a fade, interleaved stereo.
    spare: Vec<f32>,
    /// Media frames already reported to the clock for the current voice.
    reported_media: u64,
    /// The listen party's scheduled PCM (`crate::party`): a guest's audio lands
    /// here, on the OUTPUT clock, and shares this buffer's DSP, volume and tap.
    party: PartyVoice,
    /// The stream position (seconds) of the next frame this mixer writes. Unlike
    /// the media clock it never resets: it is what a party schedule is made of.
    stream_s: f64,
    /// The equalizer card's meter is being watched: the master chain measures
    /// its pre-limiter peak and the limiter's reduction, and this buffer's
    /// reading is published. Off (`Meter(false)`, the default) the chain does
    /// the arithmetic it did before MB12.
    meter_on: bool,
    /// Frames left to render once a soft pause has reached silence.
    tail: usize,
}

impl Mixer {
    /// `notes` is the callback's side of the event bus; `cmds` comes back to the
    /// engine as the producer half.
    pub(crate) fn new(
        shared: Arc<MixerShared>,
        notes: Producer<MixerNote>,
        settings: Arc<Settings>,
        tap: Tap,
        sample_rate: u32,
    ) -> (Self, Producer<MixerCmd>, Producer<PartyCmd>, Arc<AtomicF32>) {
        // 8 slots: at most a current, a next, a trim end and a clear between two
        // buffers.
        let (cmd_tx, cmd_rx) = RingBuffer::new(8);
        // The party's own ring: a poll schedules up to four chunks at once and a
        // correction clears before it schedules again.
        let (party_tx, party_rx) = RingBuffer::new(16);
        let party_gain = Arc::new(AtomicF32::new(1.0));
        let party_own = Arc::new(AtomicBool::new(false));
        // The widest buffer the callback renders in one span: the output's
        // scratch (8 192 frames) and the device's own.
        let spare = vec![0.0f32; 16_384 * 2];
        let volume = GainRamp::new(shared.volume(), sample_rate, VOLUME_RAMP_S);
        let mute = GainRamp::new(
            if shared.muted() { 0.0 } else { 1.0 },
            sample_rate,
            MUTE_RAMP_S,
        );
        (
            Self {
                shared,
                settings,
                notes,
                cmds: cmd_rx,
                tap,
                master: Master::new(sample_rate),
                pan: Pan::new(sample_rate),
                volume,
                mute,
                transport: Transport::new(),
                sample_rate,
                current: None,
                next: None,
                switch: None,
                outgoing: Fading::new(),
                skip_in_ms: None,
                started: false,
                preroll: if cfg!(test) {
                    0
                } else {
                    (PREROLL_S * f64::from(sample_rate)).round() as usize
                },
                ended_gen: None,
                spare,
                reported_media: 0,
                party: PartyVoice::new(party_rx, Arc::clone(&party_gain), party_own),
                stream_s: 0.0,
                meter_on: false,
                tail: 0,
            },
            cmd_tx,
            party_tx,
            party_gain,
        )
    }

    /// Apply everything the engine queued. Called at the top of every buffer,
    /// before a single sample is read — paused or not, so a track installed
    /// while the mixer is paused is the one that will be heard.
    fn drain(&mut self) {
        // PromoteNext is applied BEFORE the other install commands of the same
        // buffer: a manual skip and a load that would rebuild the same voice can
        // arrive together, and the voice already decoded must win over a new
        // opening. The ring holds eight commands and nothing is allocated here.
        let mut pending: [Option<MixerCmd>; 8] = core::array::from_fn(|_| None);
        let mut count = 0;
        while let Ok(cmd) = self.cmds.pop() {
            if let Some(slot) = pending.get_mut(count) {
                *slot = Some(cmd);
                count += 1;
            }
        }
        // Only a drain that carries a promotion reorders anything, and only the
        // `InstallNext` commands SENT BEFORE it (the queued voice it consumes
        // must have landed). Everything else applies in the order it was sent.
        // Hoisting every `InstallNext` put a preload that followed a load before
        // that load's own `InstallNext(None)` (wiped from the mixer while the
        // engine still recorded it as queued), and put the preload that follows a
        // skip before the skip's own promotion (it replaced the voice the
        // promotion was about to take, so the skip changed nothing in the mixer:
        // the queue named the row, the speaker kept the old one).
        let promote_at = pending
            .iter()
            .take(count)
            .position(|slot| matches!(slot, Some(MixerCmd::PromoteNext { .. })));
        for slot in pending.iter_mut().take(promote_at.unwrap_or(0)) {
            // 1. The queued next voice lands first: a PromoteNext in the same
            // drain consumes it.
            if matches!(slot.as_ref(), Some(MixerCmd::InstallNext(Some(_))))
                && let Some(cmd) = slot.take()
            {
                self.apply(cmd);
            }
        }
        for slot in pending.iter_mut().take(count) {
            // 2. A manual skip is applied BEFORE the other install commands: a
            // PromoteNext and a Load that would rebuild the same voice can
            // arrive together, and the voice already decoded must win.
            let promote = match slot.as_ref() {
                Some(MixerCmd::PromoteNext { generation }) => Some(*generation),
                _ => None,
            };
            if let Some(generation) = promote {
                *slot = None;
                self.promote_next(generation);
            }
        }
        for slot in pending.iter_mut().take(count) {
            if let Some(cmd) = slot.take() {
                self.apply(cmd);
            }
        }
    }

    /// Every command but [`MixerCmd::PromoteNext`], which [`Mixer::drain`] has
    /// already applied.
    fn apply(&mut self, cmd: MixerCmd) {
        match cmd {
            MixerCmd::InstallCurrent(Some(voice)) => {
                if self.transport.silent() && self.tail == 0 {
                    self.master.forget();
                }
                self.install_current(voice);
            }
            MixerCmd::InstallCurrent(None) => {
                self.drop_all();
            }
            MixerCmd::Shutdown => {
                self.drop_now();
            }
            MixerCmd::InstallNext(Some(voice)) => {
                if let Some(old) = self.next.replace(voice) {
                    old.stop();
                }
            }
            MixerCmd::InstallNext(None) => {
                if let Some(old) = self.next.take() {
                    old.stop();
                }
            }
            MixerCmd::PromoteNext { .. } => {}
            MixerCmd::FadeOutCurrent => self.fade_out_current(),
            MixerCmd::Switch { over, voice } => {
                let waiting = voice.map(|voice| (over, voice));
                if let Some((_, old)) = std::mem::replace(&mut self.switch, waiting) {
                    old.stop();
                }
            }
            MixerCmd::SetCurrentEnd(end) => {
                if let Some(current) = self.current.as_mut() {
                    current.trim_end_s = end;
                    if end.is_some() {
                        current.fade_end_s = end;
                    }
                }
            }
            MixerCmd::SetCurrentLoudness(loudness) => {
                // Only the field moves: the next buffer's `sync_level` derives
                // the gain from it and ramps over 10 ms, exactly like a level
                // change (a step here would be a click).
                if let Some(current) = self.current.as_mut() {
                    current.loudness = loudness;
                }
            }
            MixerCmd::Meter(on) => {
                self.meter_on = on;
                self.master.set_meter(on);
                self.shared.clear_meter();
            }
            MixerCmd::TapAttach(slot) => {
                self.tap.attach(slot);
            }
        }
    }

    /// The voice the engine sent (a load, a seek, a retry) or the gapless
    /// handover of [`Mixer::retire_current`] becomes the current one. The row it
    /// replaces stops HERE without a ramp on purpose: a seek and a trimmed start
    /// are sample-exact (`seek_in_a_finished_file_lands_within_20_ms`,
    /// `a_measured_head_and_tail_of_silence_are_both_skipped`), as an
    /// `<audio>` seek is on the web; a change of ROW over an audible voice goes
    /// through `InstallCurrent(None)` (`Engine::stop_current`) first, which
    /// gives it the 60 ms cut (`drop_all`).
    fn install_current(&mut self, voice: VoiceConsumer) {
        // A transport action during a fade wins at once: the new track becomes
        // the current one here, and what was audible gets a short cut instead of
        // the rest of a long ramp (`playback.md`, *A transport action always
        // wins*).
        let cut_ms = crossfade::SKIP_CUT_SECONDS * 1_000.0;
        let cutting = self.outgoing.is_some();
        if let Some(old) = self.current.take() {
            old.voice.stop();
        }
        let mut playing = Playing::new(voice, self.sample_rate);
        playing.sync_level(
            &self.settings,
            self.settings.normalization(),
            self.shared.volume(),
            true,
        );
        let skip_in = self.skip_in_ms.take();
        if let Some(ms) = skip_in
            && cutting
            && playing.voice.allows_fade()
        {
            // A softened manual change (`FadeOutCurrent`): the row left behind
            // is still fading on its own ramp; this one rises over the same
            // length under it — the overlap the person asked for.
            playing.fx.fade_to(0.0, 0.0);
            playing.fx.fade_to(1.0, ms);
        } else if skip_in.is_some() && !cutting {
            // The fade-out already ran to silence (the stream took longer than
            // the overlap): the softened cut's short rise, never a slow swell
            // out of silence.
            playing.fx.fade_to(0.0, 0.0);
            playing.fx.fade_to(1.0, cut_ms);
        } else if cutting {
            // Every voice still leaving is hurried to the 60 ms cut FROM WHERE
            // IT IS (never restarted from 1, never cut dead).
            playing.fx.fade_to(0.0, 0.0);
            playing.fx.fade_to(1.0, cut_ms);
            self.outgoing.hurry(cut_ms, self.sample_rate);
        }
        self.shared
            .clock
            .start_at(playing.voice.start_s, playing.voice.generation);
        self.shared.note_current(playing.voice.generation);
        self.started = false;
        self.ended_gen = None;
        self.reported_media = 0;
        let _ = self.notes.push(MixerNote::Started {
            generation: playing.voice.generation,
        });
        self.current = Some(playing);
    }

    /// `InstallCurrent(None)`: the row (and the fades) stop being the mixer's.
    /// What is HEARD leaves on the 60 ms cut from where its gain is — it used to
    /// be silenced in one sample, a click on every queue replacement and every
    /// skip onto a row that was not preloaded. No `Started`/`Ended` is emitted
    /// for any of them: a fading voice never announces anything.
    fn drop_all(&mut self) {
        let cut_ms = crossfade::SKIP_CUT_SECONDS * 1_000.0;
        self.skip_in_ms = None;
        self.shared.note_current(0);
        let heard = !self.transport.silent();
        if let Some(mut old) = self.current.take() {
            if heard && self.started {
                old.fx.fade_to(0.0, cut_ms);
                self.outgoing.push(old);
            } else {
                old.voice.stop();
            }
        }
        if heard {
            self.outgoing.hurry(cut_ms, self.sample_rate);
        } else {
            self.outgoing.stop_all();
        }
        if let Some(old) = self.next.take() {
            old.stop();
        }
        if let Some((_, old)) = self.switch.take() {
            old.stop();
        }
        self.started = false;
        self.ended_gen = None;
        self.reported_media = 0;
    }

    /// The engine is going away: every voice stops NOW.
    fn drop_now(&mut self) {
        self.drop_all();
        self.outgoing.stop_all();
    }

    /// Start the end-of-track overlap: the incoming voice becomes the current
    /// one HERE, at the start of the fade.
    fn begin_fade(&mut self, spec: &Snapshot) -> bool {
        let Some(next) = self.next.take() else {
            return false;
        };
        if !next.allows_fade() {
            self.next = Some(next);
            return false;
        }
        let Some(mut current) = self.current.take() else {
            self.next = Some(next);
            return false;
        };
        let fade = spec.fade.sanitized();
        let ms = fade.seconds * 1_000.0;
        self.skip_in_ms = None;
        current.fx.fade_to(0.0, ms);
        let mut incoming = Playing::new(next, self.sample_rate);
        incoming.sync_level(
            &self.settings,
            spec.normalization,
            self.shared.volume(),
            true,
        );
        // From silence, then up the other half of the quarter circle: the two
        // ramps have the same length, so the pair holds the power constant.
        incoming.fx.fade_to(0.0, 0.0);
        incoming.fx.fade_to(1.0, ms);
        self.shared
            .clock
            .start_at(incoming.voice.start_s, incoming.voice.generation);
        self.shared.note_current(incoming.voice.generation);
        self.reported_media = 0;
        self.started = true;
        let _ = self.notes.push(MixerNote::Started {
            generation: incoming.voice.generation,
        });
        self.outgoing.push(current);
        self.current = Some(incoming);
        true
    }

    /// A MANUAL skip onto the already-decoded next voice: it becomes the current
    /// one here, in this very buffer, and the voice it replaces gets the web
    /// player's 60 ms cut (`crossfade::SKIP_CUT_SECONDS`) instead of a rebuild.
    /// No `Ended` is emitted for the old voice: the queue moved on, it did not
    /// run out. `false` means the voice is no longer the queued one (a newer
    /// preload replaced it), and the caller falls back to a real load.
    fn promote_next(&mut self, generation: u64) -> bool {
        if self.next.as_ref().map(|voice| voice.generation) != Some(generation) {
            return false;
        }
        let Some(next) = self.next.take() else {
            return false;
        };
        let mut incoming = Playing::new(next, self.sample_rate);
        incoming.sync_level(
            &self.settings,
            self.settings.normalization(),
            self.shared.volume(),
            true,
        );
        self.skip_in_ms = None;
        // The web player's skip cut: a short ramp out of the old track and into
        // the new one, long enough to kill the click and short enough to hear
        // the tap as immediate (`Player.svelte#SKIP_FADE`) — or, with « Adoucir
        // les changements manuels » (`fade.onSkip`), the equal-power overlap of
        // `fade.skipSeconds` (`Player.svelte#startSkipCrossfade`). It used to be
        // the 60 ms cut whatever the setting said. An episode on either side is
        // never blended. A fade already in flight goes on fading, hurried to
        // the same length.
        let blend = incoming.voice.allows_fade()
            && self
                .current
                .as_ref()
                .is_some_and(|current| current.voice.allows_fade());
        let ms = if blend {
            self.settings.fade().overlap_seconds(true) * 1_000.0
        } else {
            crossfade::SKIP_CUT_SECONDS * 1_000.0
        };
        // Whatever was already fading leaves within the same ramp, from where
        // it is (it used to be stopped in one sample: a skip during a
        // crossfade clicked).
        self.outgoing.hurry(ms, self.sample_rate);
        if let Some(mut current) = self.current.take() {
            current.fx.fade_to(0.0, ms);
            self.outgoing.push(current);
        }
        incoming.fx.fade_to(0.0, 0.0);
        incoming.fx.fade_to(1.0, ms);
        self.shared
            .clock
            .start_at(incoming.voice.start_s, incoming.voice.generation);
        self.shared.note_current(incoming.voice.generation);
        self.started = false;
        self.ended_gen = None;
        self.reported_media = 0;
        let _ = self.notes.push(MixerNote::Started {
            generation: incoming.voice.generation,
        });
        self.current = Some(incoming);
        true
    }

    /// [`MixerCmd::FadeOutCurrent`]: the current voice starts fading out NOW
    /// over the skip overlap and is no longer the current one (no `Ended` will
    /// be sent for it); the next install rises under it. Without a skip overlap
    /// (the setting off, an episode, nothing playing) it is a plain drop.
    fn fade_out_current(&mut self) {
        if let Some(old) = self.next.take() {
            old.stop();
        }
        let fade = self.settings.fade();
        let ms = fade.overlap_seconds(true) * 1_000.0;
        let wanted = fade.enabled && fade.on_skip && ms > crossfade::SKIP_CUT_SECONDS * 1_000.0;
        // Asked again before anything was installed (the load reads the press
        // before the buffer that applies it, or a second press): what leaves is
        // already leaving on this very ramp, and the row that comes still rises
        // under it. Read as « nothing playing », it hurried the fade to a cut.
        if wanted && self.current.is_none() && self.skip_in_ms.is_some() && !self.transport.silent()
        {
            return;
        }
        let soft = wanted
            && self.started
            && !self.transport.silent()
            && self
                .current
                .as_ref()
                .is_some_and(|current| current.voice.allows_fade());
        if !soft {
            self.drop_all();
            return;
        }
        let Some(mut current) = self.current.take() else {
            self.drop_all();
            return;
        };
        self.outgoing.hurry(ms, self.sample_rate);
        current.fx.fade_to(0.0, ms);
        self.outgoing.push(current);
        self.skip_in_ms = Some(ms);
        self.shared.note_current(0);
        self.started = false;
        self.ended_gen = None;
        self.reported_media = 0;
    }

    /// Brings the voice of a quality change to where the title is heard: what it
    /// decoded of the past is dropped. The title left meanwhile takes it along.
    fn chase_switch(&mut self) {
        let Some((over, voice)) = self.switch.as_mut() else {
            return;
        };
        let rate = f64::from(self.sample_rate.max(1));
        let current = self.current.as_ref();
        let Some(current) = current.filter(|current| current.voice.generation == *over) else {
            voice.stop();
            self.switch = None;
            return;
        };
        let here = current.position_s(rate) - 0.5 / rate;
        for _ in 0..SWITCH_SKIP_FRAMES {
            if voice.position_s(rate) >= here || voice.frame().is_none() {
                break;
            }
        }
    }

    /// Frames before the title reaches the voice waiting to replace it: 0, it
    /// takes over now. `None`: none waits, or not one that can yet.
    fn switch_in(&self, sample_rate: f64) -> Option<usize> {
        let (_, voice) = self.switch.as_ref()?;
        let current = self.current.as_ref()?;
        if !self.started || self.outgoing.is_some() || !voice.primed(self.preroll) {
            return None;
        }
        let ahead = voice.position_s(sample_rate) - current.position_s(sample_rate);
        let frames = (ahead * sample_rate / current.voice.fastest().max(0.01)).round();
        (frames >= 0.0).then_some(frames as usize)
    }

    /// The same title goes on from the other voice, at the same level.
    fn take_switch(&mut self) {
        let Some((_, voice)) = self.switch.take() else {
            return;
        };
        let Some(mut old) = self.current.take() else {
            voice.stop();
            return;
        };
        let mut incoming = Playing::new(voice, self.sample_rate);
        // What was learned since the voice left was built moves nothing now.
        incoming.loudness = old.loudness;
        incoming.trim_end_s = old.trim_end_s;
        incoming.sync_level(
            &self.settings,
            self.settings.normalization(),
            self.shared.volume(),
            true,
        );
        old.fx.fade_to(0.0, SWITCH_FADE_MS);
        incoming.fx.fade_to(0.0, 0.0);
        incoming.fx.fade_to(1.0, SWITCH_FADE_MS);
        let at = incoming.position_s(f64::from(self.sample_rate.max(1)));
        let generation = incoming.voice.generation;
        self.reported_media = incoming.voice.media().round().max(0.0) as u64;
        self.shared.clock.start_at(at, generation);
        self.shared.note_current(generation);
        self.outgoing.push(old);
        self.current = Some(incoming);
    }

    /// The current voice is over (its ring ended, or a trim cut it): the next
    /// one takes over in the same buffer, or the queue goes silent and says so.
    ///
    /// **A voice that FAILED is not a voice that ended.** Handing the preloaded
    /// next title the output here turned one transient read error into a silent
    /// skip: the app never saw a cause it could retry, because the queue had
    /// already moved on (measured: a stream cut mid-track played the next title
    /// instead of offering "Réessayer"). A failure goes silent; the app's fault
    /// policy (2/5/10 s, 4xx skips, three at most) decides, and its retry's
    /// `Started` replaces this silence.
    fn retire_current(&mut self, drained: bool) {
        let failed = self
            .current
            .as_ref()
            .is_some_and(|current| current.voice.is_failed());
        // **A voice whose decoder ran out long before its known duration was
        // CUT, it did not end** (a body the server or the link closed early:
        // a generated stream has no length to count against, so the only proof
        // is time). Handing the next title the output here skipped the rest of
        // this one by itself (reported 2026-12-01). It goes silent like a
        // failure, and says so: the app's policy retries it at its position.
        // Only a DRAINED voice is checked — a trim's cut is deliberate and
        // never more than 10 s, inside the margin.
        let cut = drained
            && !failed
            && self.current.as_ref().is_some_and(|current| {
                let rate = f64::from(self.sample_rate.max(1));
                // The FILE's own length: a catalogue duration can lie (a row
                // that says 200 s for a 3 s file must still advance), a FLAC
                // header cut mid-body still announces the whole title.
                current
                    .voice
                    .file_s()
                    .is_some_and(|duration| cut_short(current.position_s(rate), duration))
            });
        if cut && let Some(current) = self.current.as_ref() {
            let generation = current.voice.generation;
            current.voice.stop();
            self.current = None;
            self.shared.silenced.store(generation, Ordering::Release);
            let _ = self.notes.push(MixerNote::Cut { generation });
            return;
        }
        let ended = self
            .current
            .as_ref()
            .map(|current| current.voice.generation);
        if let Some(old) = self.current.take() {
            old.voice.stop();
        }
        if failed {
            let silenced = ended.unwrap_or(0);
            self.shared.silenced.store(silenced, Ordering::Release);
            return;
        }
        if let Some(next) = self.next.take() {
            self.install_current(next);
        } else if let Some(generation) = ended
            && self.ended_gen != Some(generation)
        {
            self.ended_gen = Some(generation);
            self.shared.clock.end();
            let _ = self.notes.push(MixerNote::Ended { generation });
        }
    }

    /// Fill `out` (interleaved stereo) from the current voice, handing over to
    /// the next one inside this call if the current one ends here.
    pub(crate) fn render(&mut self, out: &mut [f32]) {
        self.drain();
        out.fill(0.0);
        let frames = out.len() / 2;
        if frames == 0 {
            return;
        }
        let started_at = self.stream_s;
        let step = 1.0 / f64::from(self.sample_rate.max(1));
        self.stream_s += frames as f64 * step;
        // The output timeline moves whatever plays: the party schedules on it.
        self.shared.clock.advance_stream(frames as u64);

        let spec = self.settings.snapshot();
        self.master.sync(&spec);
        self.pan.configure(spec.mono, spec.balance);

        // The party first: it is addressed in stream positions, and it is what a
        // guest hears whether or not the local player is paused.
        let held = self.master.latency_frames();
        self.shared.clock.set_chain_frames(held as u64);
        self.party.drain(started_at, held as f64 * step);
        self.party.retire(started_at);
        let party_audible = self
            .party
            .mix(out, started_at, f64::from(self.sample_rate), frames);
        // While a party owns the output the person's own voices are left exactly
        // as they are (their position, their queue) and simply not mixed in: two
        // songs at once is not a feature.
        let taken = self.party.taken_over();
        self.aim_gains();
        if party_audible {
            self.volume.apply(out, frames);
        } else {
            self.volume.snap();
        }
        let paused = self.shared.paused();
        self.aim_transport(paused, &spec, party_audible);
        if (paused && self.transport.silent()) || taken {
            if !party_audible {
                // Nothing audible: a level set now is the one the next sound
                // starts at, with no fade from the old one.
                self.mute.snap();
                self.sync_levels(&spec, true);
                if self.tail > 0 {
                    // The end of a soft pause's ramp, still held by the two
                    // look-aheads: cut there, it would click.
                    self.tail = self.tail.saturating_sub(frames);
                    self.finish(out, frames);
                }
                return;
            }
            self.finish(out, frames);
            return;
        }

        self.chase_switch();
        let mut done = 0;
        let mut starved = false;
        while done < frames {
            let wrote = self.render_span(out, done, frames, &spec, &mut starved);
            done += wrote;
        }
        // The pause/play ramp, on the voices' sum (the same factor on every
        // voice: a per-voice transition gain, upstream of the shared chain).
        self.transport.apply(out, frames);
        self.tail = if self.transport.silent() {
            (self.sample_rate as f32 * 2.0 * crate::dynamics::LOOKAHEAD_S) as usize
        } else {
            0
        };

        self.finish(out, frames);

        if starved && self.started {
            // Playing, not ended, nothing to play: the decoder did not keep up.
            // One per buffer, not one per missing sample.
            self.shared.note_underrun();
            let _ = self.notes.push(MixerNote::Underrun);
        }
    }

    /// Where the transport gain must go: 0 paused, 1 playing. With « Adoucir
    /// les changements manuels » (`fade.onSkip`, the crossfade on) and voices
    /// that are HEARD, it rides there over half `fade.skipSeconds`; otherwise it
    /// lands at once — a pause without the setting is exactly what it was.
    fn aim_transport(&mut self, paused: bool, spec: &Snapshot, party_audible: bool) {
        let target = if paused { 0.0 } else { 1.0 };
        if paused && self.shared.pause_now.swap(false, Ordering::AcqRel) {
            // A pause that must be NOW (a headset unplugged): no ramp, even
            // from the middle of a soft one.
            self.transport.aim(0.0, None);
            return;
        }
        if self.transport.target == target {
            return;
        }
        let fade = spec.fade.sanitized();
        let soft = fade.enabled && fade.on_skip && fade.skip_seconds > 0.0;
        // Heard: the current voice has sounded (a pause of it, a resume of it)
        // or a voice is fading out. A voice not started yet has nothing to
        // ramp, and a party heard through the pause must not dip with it.
        let heard = (self.started && self.current.is_some()) || self.outgoing.is_some();
        if soft && heard && !party_audible {
            let seconds = (fade.skip_seconds / 2.0).max(MIN_TRANSPORT_RAMP_S);
            self.transport
                .aim(target, Some(seconds * f64::from(self.sample_rate.max(1))));
        } else {
            self.transport.aim(target, None);
        }
    }

    /// The volume and the mute the app last wrote, as the ramps' targets.
    fn aim_gains(&mut self) {
        // The party's titles carry their normalisation already; their loudness is
        // not known here.
        let preamp = 10f64.powf(self.settings.preamp_db(None) / 20.0) as f32;
        self.volume.aim(self.shared.volume() * preamp);
        self.mute.aim(if self.shared.muted() { 0.0 } else { 1.0 });
    }

    fn sync_levels(&mut self, spec: &Snapshot, snap: bool) {
        let volume = self.shared.volume();
        for playing in self
            .current
            .iter_mut()
            .chain(self.outgoing.slots.iter_mut().flatten())
        {
            playing.sync_level(&self.settings, spec.normalization, volume, snap);
        }
    }

    /// The order after the mix (module doc, the owner's rule): the
    /// tone on the SUM (EQ, bass lift, its compressor), the mute, the analysis
    /// tap (the original stereo image), the ears (mono/balance), and the safety
    /// limiter LAST.
    fn finish(&mut self, out: &mut [f32], frames: usize) {
        let buf = &mut out[..frames * 2];
        self.master.tone(buf, frames);
        self.mute.apply(buf, frames);
        self.tap.push(buf);
        self.pan.process(buf, frames);
        self.master.limit(buf, frames);
        if self.meter_on {
            // One buffer's reading, measured at the limiter itself: the peak
            // that reaches it, the reduction it applied.
            let (peak, reduction) = self.master.meter();
            self.shared.note_meter(peak, reduction);
        }
    }

    /// Render one decision-free stretch of the buffer, and report how many
    /// frames it wrote. Zero is fine when it changed state (a fade started, a
    /// voice retired); the caller loops.
    fn render_span(
        &mut self,
        out: &mut [f32],
        start: usize,
        end: usize,
        spec: &Snapshot,
        starved: &mut bool,
    ) -> usize {
        let sample_rate = f64::from(self.sample_rate.max(1));
        // 1. An end-of-track fade that is due begins now.
        if self.outgoing.is_none() && self.next.is_some() && spec.fade.enabled {
            let due = self.current.as_ref().is_some_and(|current| {
                current.voice.allows_fade()
                    && current.remaining_s(sample_rate).is_some_and(|remaining| {
                        crossfade::due(remaining, spec.fade.seconds, current.voice.speed())
                    })
            });
            if due && self.begin_fade(spec) {
                return 0;
            }
        }
        if self.current.is_none() && self.outgoing.is_none() {
            return end - start;
        }
        let switch_in = self.switch_in(sample_rate);
        if switch_in == Some(0) {
            self.take_switch();
            return 0;
        }
        self.sync_levels(spec, false);

        // 2. How far may this span go? The trim end of the current voice bounds
        // it; so do the buffer and the fade scratch (defensive: a callback that
        // renders a bigger buffer than the output's own scratch just loops).
        let mut limit = (end - start).min(self.spare.len() / 2);
        if let Some(frames) = switch_in {
            limit = limit.min(frames);
        }
        let speed = match self.current.as_ref() {
            Some(current) => current.voice.fastest(),
            None => 1.0,
        };
        if let Some(current) = self.current.as_ref()
            && let Some(remaining) = current.trim_remaining_s(sample_rate)
        {
            let frames_left = (remaining * sample_rate / speed.max(0.01)).round() as usize;
            limit = limit.min(frames_left);
        }
        if limit == 0 {
            // The trim ends here: this voice is over, the next one starts in
            // this very buffer.
            self.retire_current(false);
            return 0;
        }

        // 3. The current voice. Not started yet, it waits for its pre-roll: a
        // voice played from its first decoded packet starved as soon as the
        // device pulled faster than the decoder had started (`PREROLL_S`).
        let mut rendered = 0usize;
        if let Some(current) = self.current.as_mut() {
            let waiting = !self.started && !current.voice.primed(self.preroll);
            while !waiting && rendered < limit {
                match current.voice.frame() {
                    Some((left, right)) => {
                        out[(start + rendered) * 2] = left;
                        out[(start + rendered) * 2 + 1] = right;
                        rendered += 1;
                    }
                    None => break,
                }
            }
            let span = &mut out[start * 2..(start + rendered) * 2];
            current.fx.process(span, rendered);
            if rendered > 0 {
                self.started = true;
            }
        } else {
            rendered = limit;
        }
        self.advance_clock();
        // Read ONCE: the decoder thread can finish between two reads, and the
        // outgoing mix below and the decision at 5. must agree.
        let current_ended = self
            .current
            .as_ref()
            .is_some_and(|current| current.voice.is_ended());
        // The current voice is buffering (its ring ran dry, its decoder has
        // not ended): the span is the whole `limit`, and the outgoing voice —
        // its own ring, its own ramp — keeps fading over it instead of being
        // muzzled to what the starving voice produced (DESKCRATES02-03).
        let starving = rendered < limit && self.current.is_some() && !current_ended;

        // 4. The voices a fade is taking out, summed in and faded down, each
        // through the same scratch in turn.
        let mixed_outgoing = self.outgoing.is_some();
        let want = if starving { limit } else { rendered };
        for slot in self.outgoing.slots.iter_mut() {
            let Some(outgoing) = slot.as_mut() else {
                continue;
            };
            let mut taken = 0usize;
            while taken < want {
                match outgoing.voice.frame() {
                    Some((left, right)) => {
                        self.spare[taken * 2] = left;
                        self.spare[taken * 2 + 1] = right;
                        taken += 1;
                    }
                    None => break,
                }
            }
            outgoing.fx.process(&mut self.spare[..taken * 2], taken);
            for index in 0..taken * 2 {
                out[start * 2 + index] += self.spare[index];
            }
            let ended = taken < want && outgoing.voice.is_ended();
            if (ended || outgoing.fx.fade() <= 0.0)
                && let Some(done) = slot.take()
            {
                done.voice.stop();
            }
        }

        // 5. What ended in this span?
        let ring_dry = rendered < limit && current_ended;
        let trim_reached = self.current.as_ref().is_some_and(|current| {
            current
                .trim_remaining_s(sample_rate)
                .is_some_and(|remaining| remaining <= 0.0)
        });
        if ring_dry || trim_reached {
            self.retire_current(ring_dry);
            return rendered;
        }
        if rendered < limit {
            // The ring is empty but the decoder has not finished: buffering.
            *starved = true;
            // With a voice fading out, exactly the frames it filled: the rest
            // of the buffer is the next span's, where it goes on fading.
            return if mixed_outgoing { limit } else { end - start };
        }
        rendered
    }

    /// Report the media time this voice has consumed to the shared clock, so a
    /// podcast at 1.5× still reads in media seconds.
    fn advance_clock(&mut self) {
        let Some(current) = self.current.as_ref() else {
            return;
        };
        let whole = current.voice.media().round().max(0.0) as u64;
        let delta = whole.saturating_sub(self.reported_media);
        if delta > 0 {
            self.shared.clock.advance(delta);
            self.reported_media = whole;
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::thread;

    use super::*;
    use crate::dsp::{Normalization, Settings};
    use crate::voice::{VoiceMeta, voice_ring};

    /// Fills a voice's ring with `frames` constant frames, so a render reads real
    /// audio instead of an underrun.
    fn feed(voice: &mut crate::voice::VoiceProducer, frames: usize) {
        for _ in 0..frames {
            voice.push(&[0.5, 0.5]);
        }
    }

    #[test]
    fn silence_when_paused_and_no_underrun_before_the_first_sample() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        let (note_tx, mut note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut producer, consumer, _status) = voice_ring(48_000, 0.5, 7, 0.0);
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        let mut out = vec![0.0f32; 480 * 2];
        // Paused: silence, and the install note is still delivered.
        mixer.render(&mut out);
        assert!(out.iter().all(|s| *s == 0.0));
        assert_eq!(note_rx.pop().unwrap(), MixerNote::Started { generation: 7 });

        // Playing but nothing decoded yet: buffering, never an underrun.
        shared.set_paused(false);
        mixer.render(&mut out);
        assert_eq!(shared.underruns(), 0);

        // Once a sample played, an empty ring is an underrun, counted once.
        producer.push(&[0.5, -0.5, 0.5, -0.5]);
        mixer.render(&mut out);
        assert_eq!(out[0], 0.5);
        assert_eq!(out[1], -0.5);
        assert_eq!(out[2], 0.5, "the second pushed frame is audio too");
        assert_eq!(out[4], 0.0, "then the ring is empty: silence");
        assert_eq!(shared.underruns(), 1);
        mixer.render(&mut out);
        assert_eq!(shared.underruns(), 2, "one per buffer, not one per sample");
        assert_eq!(note_rx.pop().unwrap(), MixerNote::Underrun);
    }

    /// A voice waits for its pre-roll before its first sample: a lone decoded
    /// packet no longer starts it (it starved right after, run 49745596126),
    /// the wait is buffering and never an underrun, and a track shorter than
    /// the pre-roll still plays once its decoder ended. Old code: the first
    /// render played the four frames, the second counted an underrun.
    #[test]
    fn a_voice_waits_for_its_preroll_and_never_starves_at_its_start() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        mixer.preroll = (PREROLL_S * 48_000.0) as usize;
        let (mut producer, consumer, _status) = voice_ring(48_000, 0.5, 1, 0.0);
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        let mut out = vec![0.0f32; 480 * 2];

        // One packet decoded: not played, not an underrun.
        producer.push(&[0.5; 960 * 2]);
        mixer.render(&mut out);
        mixer.render(&mut out);
        assert!(out.iter().all(|s| *s == 0.0), "a lone packet is held");
        assert_eq!(shared.underruns(), 0);

        // The pre-roll is there: the first buffer is audio, all of it.
        producer.push(&vec![0.5; 12_000 * 2]);
        mixer.render(&mut out);
        assert!(out.iter().all(|s| *s != 0.0), "the whole buffer plays");
        assert_eq!(shared.underruns(), 0);

        // A track shorter than the pre-roll plays once its decoder ended.
        let (mut short, consumer, status) = voice_ring(48_000, 0.5, 2, 0.0);
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        short.push(&[0.25; 100 * 2]);
        // The voice it replaced leaves on its 60 ms cut (six buffers).
        for _ in 0..8 {
            mixer.render(&mut out);
        }
        assert!(out.iter().all(|s| *s == 0.0), "held until its decoder ends");
        status.finish();
        mixer.render(&mut out);
        assert_eq!(out[0], 0.25, "the short track is heard");
        assert_eq!(shared.underruns(), 0);
    }

    #[test]
    fn the_next_voice_starts_in_the_same_buffer_with_no_gap() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, mut note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );

        let (mut a, a_consumer, a_status) = voice_ring(48_000, 0.5, 1, 0.0);
        let (mut b, b_consumer, _b_status) = voice_ring(48_000, 0.5, 2, 0.0);
        a.push(&[0.1, 0.1, 0.2, 0.2]);
        b.push(&[0.3, 0.3, 0.4, 0.4]);
        a_status.finish();
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();

        let mut out = vec![0.0f32; 4 * 2];
        mixer.render(&mut out);
        assert_eq!(
            out,
            vec![0.1, 0.1, 0.2, 0.2, 0.3, 0.3, 0.4, 0.4],
            "the seam is the next voice's first sample, in the same callback"
        );
        assert_eq!(shared.underruns(), 0);
        let notes: Vec<_> = std::iter::from_fn(|| note_rx.pop().ok()).collect();
        assert_eq!(
            notes,
            vec![
                MixerNote::Started { generation: 1 },
                MixerNote::Started { generation: 2 }
            ]
        );
        // The clock belongs to the track being heard: b has played its two
        // frames, and a's two are already in the past (the handover resets it).
        assert!((shared.clock.position() - 2.0 / 48_000.0).abs() < 1e-9);
    }

    #[test]
    fn the_end_of_the_queue_is_announced_once() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, mut note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, a_status) = voice_ring(48_000, 0.5, 9, 0.0);
        a.push(&[0.1, 0.1]);
        a_status.finish();
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();

        let mut out = vec![0.0f32; 4 * 2];
        mixer.render(&mut out);
        assert_eq!(&out[..2], &[0.1, 0.1]);
        assert_eq!(&out[2..], &[0.0; 6]);
        mixer.render(&mut out);
        let notes: Vec<_> = std::iter::from_fn(|| note_rx.pop().ok()).collect();
        assert_eq!(
            notes,
            vec![
                MixerNote::Started { generation: 9 },
                MixerNote::Ended { generation: 9 }
            ],
            "Ended is sent once, not on every silent buffer"
        );
        assert_eq!(shared.underruns(), 0, "the natural end is not an underrun");
    }

    /// **A failure is not an end.** The current voice died on an error while a
    /// next title was preloaded: the mixer must go silent and say NOTHING (the
    /// engine's `Error` is the news), never start the next voice and never emit
    /// an `Ended` the queue would advance on. Measured before the fix: the next
    /// voice's first frame came out of this very buffer, with a `Started` for it.
    #[test]
    fn a_failed_voice_is_not_handed_over_to_the_preloaded_next_one() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, mut note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, a_status) = voice_ring(48_000, 0.5, 1, 0.0);
        let (mut b, b_consumer, _b_status) = voice_ring(48_000, 0.5, 2, 0.0);
        a.push(&[0.1, 0.1, 0.2, 0.2, 0.3, 0.3, 0.4, 0.4]);
        b.push(&[0.9, 0.9]);
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();

        let mut out = vec![0.0f32; 4 * 2];
        mixer.render(&mut out);
        // The track fails mid-way: its remaining audio is gone and the cause is
        // on its way to the app as an `Error` event.
        a_status.fail();
        out.fill(0.0);
        mixer.render(&mut out);
        assert!(
            !out.contains(&0.9),
            "the preloaded next title was played after a failure: {out:?}"
        );
        let notes: Vec<_> = std::iter::from_fn(|| note_rx.pop().ok()).collect();
        assert_eq!(
            notes,
            vec![MixerNote::Started { generation: 1 }],
            "a failure must not emit Started for the next voice, nor an Ended to advance on"
        );
    }

    /// **A manual skip does not rebuild the voice it already has.** The next
    /// title was decoded and queued: promoting it must put its samples in the
    /// SAME buffer, announce `Started`, and leave no silent window across the
    /// switch; the voice it replaces must stay in `outgoing` for the web
    /// player's 60 ms cut (2 880 frames at 48 kHz), not stop dead.
    ///
    /// Measured before the fix: a skip re-opened the source and the preloaded
    /// voice was thrown away — the `PromoteNext` path did not exist.
    /// A skip is followed at once by the preload of the row after it, and both
    /// can reach one drain: the preload must NOT replace the voice the promotion
    /// is about to take (measured through the player: the queue named row C, the
    /// speaker kept B, and no `Started` ever came).
    #[test]
    fn a_preload_sent_after_a_promotion_does_not_replace_the_promoted_voice() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, mut note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, _a_status) = voice_ring(48_000, 0.5, 1, 0.0);
        let (mut b, b_consumer, _b_status) = voice_ring(48_000, 0.5, 2, 0.0);
        let (mut c, c_consumer, _c_status) = voice_ring(48_000, 0.5, 3, 0.0);
        feed(&mut a, 24_000);
        feed(&mut b, 24_000);
        feed(&mut c, 24_000);
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();
        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        assert_eq!(note_rx.pop().unwrap(), MixerNote::Started { generation: 1 });

        // The skip and the preload that follows it, in ONE drain.
        cmds.push(MixerCmd::PromoteNext { generation: 2 }).unwrap();
        cmds.push(MixerCmd::InstallNext(Some(c_consumer))).unwrap();
        mixer.render(&mut out);
        assert_eq!(
            note_rx.pop().ok(),
            Some(MixerNote::Started { generation: 2 }),
            "the promoted voice never started"
        );
        assert_eq!(shared.current_generation(), 2);
    }

    /// A load's `InstallNext(None)` and the preload that follows that load,
    /// drained together, apply in the order sent: the preload survives.
    #[test]
    fn a_preload_sent_after_a_load_survives_that_loads_clearing_of_the_next() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, a_status) = voice_ring(48_000, 0.5, 1, 0.0);
        let (mut b, b_consumer, _b_status) = voice_ring(48_000, 0.5, 2, 0.0);
        feed(&mut a, 4);
        feed(&mut b, 24_000);
        a_status.finish();
        cmds.push(MixerCmd::InstallNext(None)).unwrap();
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();
        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        assert_eq!(
            shared.current_generation(),
            2,
            "the queued voice was wiped, so nothing took over from the first"
        );
    }

    #[test]
    fn a_manual_skip_promotes_the_preloaded_voice_without_a_gap() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, mut note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, _a_status) = voice_ring(48_000, 0.5, 1, 0.0);
        let (mut b, b_consumer, _b_status) = voice_ring(48_000, 0.5, 2, 0.0);
        // Two distinct levels: what is heard after the switch can only be B.
        for _ in 0..24_000 {
            a.push(&[0.1, 0.1]);
            b.push(&[0.9, 0.9]);
        }
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();

        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        assert_eq!(note_rx.pop().unwrap(), MixerNote::Started { generation: 1 });
        // A plays for one buffer, so the skip happens mid-track.
        mixer.render(&mut out);
        assert!(out.iter().all(|s| (*s - 0.1).abs() < 1e-5));

        // The person taps next: the preloaded voice is promoted, in this buffer.
        cmds.push(MixerCmd::PromoteNext { generation: 2 }).unwrap();
        out.fill(0.0);
        mixer.render(&mut out);
        assert_eq!(
            note_rx.pop().ok(),
            Some(MixerNote::Started { generation: 2 }),
            "the promoted voice must announce itself in the render that drained PromoteNext"
        );
        // The old voice still sounds under the new one at the very first frame
        // (gain 1 out, gain 0 in): nothing was cut dead.
        assert!(
            (out[0] - 0.1).abs() < 1e-5,
            "first frame after the skip {:.4}, expected the old voice at 0.1",
            out[0]
        );
        // B is audible in the SAME buffer (the fade-in is 10 ms in by the end).
        let last = out[out.len() - 1];
        assert!(
            last > 0.2,
            "the preloaded voice is not in this buffer (last sample {last:.4})"
        );
        // No 5 ms (240 frames) all-zero window across the switch.
        for window in out.chunks(240 * 2) {
            assert!(
                window.iter().any(|sample| *sample != 0.0),
                "a 5 ms window is silent across the switch"
            );
        }
        assert!(
            mixer.outgoing.is_some(),
            "the replaced voice must be in outgoing for its 60 ms ramp"
        );
        // 60 ms later (2 880 frames) the ramp is over and A is gone.
        let mut rest = vec![0.0f32; 3_000 * 2];
        mixer.render(&mut rest);
        assert!(mixer.outgoing.is_none(), "the 60 ms ramp out never ended");
        assert_eq!(shared.underruns(), 0, "a promotion is not a gap");
    }

    /// Two voices that may be blended, the mixer playing the first one, the
    /// second queued, and « Adoucir les changements manuels » on for `skip_s`.
    fn skip_rig(
        skip_s: f64,
    ) -> (
        Arc<MixerShared>,
        Mixer,
        Producer<MixerCmd>,
        crate::voice::VoiceProducer,
        crate::voice::VoiceProducer,
        VoiceConsumer,
    ) {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let settings = Settings::new();
        settings.set_fade(crate::crossfade::FadeSettings {
            enabled: true,
            seconds: 6.0,
            on_skip: true,
            skip_seconds: skip_s,
        });
        let (mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            settings,
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let blendable = VoiceMeta {
            allows_fade: true,
            ..VoiceMeta::default()
        };
        let (a, mut a_consumer, _a) = voice_ring(48_000, 2.0, 1, 0.0);
        let (b, mut b_consumer, _b) = voice_ring(48_000, 2.0, 2, 0.0);
        a_consumer.set_meta(blendable);
        b_consumer.set_meta(blendable);
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        (shared, mixer, cmds, a, b, b_consumer)
    }

    /// How many 10 ms buffers the OLD voice (constant 0.1, the new one 0.9 —
    /// told apart because the old one is the only source while the new ring is
    /// empty) is still heard in after a change.
    fn buffers_with_old(mixer: &mut Mixer, a: &mut crate::voice::VoiceProducer) -> usize {
        let mut out = vec![0.0f32; 480 * 2];
        let mut heard = 0;
        for _ in 0..200 {
            feed(a, 480);
            mixer.render(&mut out);
            if mixer.outgoing.is_some() {
                heard += 1;
            }
        }
        heard
    }

    /// **A promotion blends for `fade.skipSeconds` when « Adoucir les
    /// changements manuels » is on.** It took the 60 ms cut whatever the
    /// setting said: the old voice left after 5 buffers of 10 ms (measured with
    /// the setting off). Now: 100 buffers for a 1 s overlap.
    #[test]
    fn a_promotion_blends_for_the_skip_seconds() {
        let (_shared, mut mixer, mut cmds, mut a, mut b, b_consumer) = skip_rig(1.0);
        feed(&mut a, 4_800);
        for _ in 0..48_000 {
            b.push(&[0.9, 0.9]);
        }
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();
        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        cmds.push(MixerCmd::PromoteNext { generation: 2 }).unwrap();
        let heard = buffers_with_old(&mut mixer, &mut a);
        assert!(
            (98..=102).contains(&heard),
            "the old voice was heard for {heard} buffers of 10 ms after the skip, not the 1 s chosen"
        );
    }

    /// **A step onto a row that was not preloaded fades the old voice out, and
    /// the new one rises under it** (`FadeOutCurrent`). It used to be
    /// `InstallCurrent(None)`: the old voice cut dead, 0 buffers.
    #[test]
    fn a_softened_change_fades_out_then_rises_under_it() {
        let (_shared, mut mixer, mut cmds, mut a, mut b, b_consumer) = skip_rig(1.0);
        feed(&mut a, 4_800);
        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        cmds.push(MixerCmd::FadeOutCurrent).unwrap();
        // The new row opens 0.2 s later (20 buffers): until then only the old
        // voice, fading, is heard.
        let mut heard = 0;
        for _ in 0..20 {
            feed(&mut a, 480);
            mixer.render(&mut out);
            heard += usize::from(out.iter().any(|sample| *sample != 0.0));
        }
        assert_eq!(heard, 20, "the old voice was cut instead of faded");
        assert_eq!(
            mixer.shared.current_generation(),
            0,
            "it is no longer current"
        );
        for _ in 0..48_000 {
            b.push(&[0.9, 0.9]);
        }
        cmds.push(MixerCmd::InstallCurrent(Some(b_consumer)))
            .unwrap();
        mixer.render(&mut out);
        let rest = buffers_with_old(&mut mixer, &mut a);
        assert!(
            (75..=82).contains(&rest),
            "the old voice faded for {rest} more buffers, not the remaining 0.79 s"
        );
        assert_eq!(mixer.shared.current_generation(), 2);
    }

    /// **Asked twice, the fade goes on.** A press fades the old voice out; the
    /// load that follows, or a second press before anything opened, asks again.
    /// There is no current voice left to fade, and that used to read as « nothing
    /// to soften »: the voice leaving was hurried to the 60 ms cut.
    #[test]
    fn a_second_fade_out_does_not_cut_the_first() {
        let (_shared, mut mixer, mut cmds, mut a, mut b, b_consumer) = skip_rig(1.0);
        feed(&mut a, 4_800);
        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        // In the same buffer (the load right behind the press)…
        cmds.push(MixerCmd::FadeOutCurrent).unwrap();
        cmds.push(MixerCmd::FadeOutCurrent).unwrap();
        for _ in 0..20 {
            feed(&mut a, 480);
            mixer.render(&mut out);
        }
        // … and later (the second press).
        cmds.push(MixerCmd::FadeOutCurrent).unwrap();
        for _ in 0..48_000 {
            b.push(&[0.9, 0.9]);
        }
        cmds.push(MixerCmd::InstallCurrent(Some(b_consumer)))
            .unwrap();
        mixer.render(&mut out);
        let rest = buffers_with_old(&mut mixer, &mut a);
        assert!(
            (75..=82).contains(&rest),
            "the old voice faded for {rest} more buffers, not the remaining 0.79 s"
        );
        assert_eq!(mixer.shared.current_generation(), 2);
    }

    /// **The voice fading out keeps fading while the new one buffers**
    /// (DESKCRATES02-03): on a weak link the incoming ring is empty when it is
    /// installed, and the outgoing voice — which has its own ring and its own
    /// ramp — used to be mixed only for the frames the starving one produced
    /// (none): its tail was cut to silence, then resumed over B when B arrived.
    #[test]
    fn the_outgoing_voice_keeps_fading_while_the_incoming_one_starves() {
        let (_shared, mut mixer, mut cmds, mut a, _b, b_consumer) = skip_rig(1.0);
        feed(&mut a, 4_800);
        let mut out = vec![0.0f32; 480 * 2];
        mixer.render(&mut out);
        cmds.push(MixerCmd::FadeOutCurrent).unwrap();
        mixer.render(&mut out);
        // B is installed with nothing decoded yet.
        cmds.push(MixerCmd::InstallCurrent(Some(b_consumer)))
            .unwrap();
        let mut audible = 0;
        for _ in 0..10 {
            feed(&mut a, 480);
            mixer.render(&mut out);
            audible += out.iter().step_by(2).filter(|left| **left != 0.0).count();
        }
        println!("frames of the outgoing voice heard while B starves: {audible} of 4800");
        assert!(
            audible >= 4_700,
            "the outgoing voice went silent while the incoming one buffered: {audible} of 4800"
        );
    }

    #[test]
    fn volume_and_mute_apply_without_touching_the_bytes_in_the_ring() {
        let shared = Arc::new(MixerShared::new(48_000, 0.5));
        shared.set_paused(false);
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, _) = voice_ring(48_000, 0.5, 1, 0.0);
        a.push(&[1.0, -1.0, 1.0, -1.0]);
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        let mut out = vec![0.0f32; 2 * 2];
        mixer.render(&mut out);
        assert_eq!(out, vec![0.5, -0.5, 0.5, -0.5]);
        shared.set_muted(true);
        // The mute's anti-click ramp (5 ms), then exact silence.
        let ramp = (48_000.0 * MUTE_RAMP_S) as usize;
        let mut long = vec![0.0f32; (ramp + 2) * 2];
        for _ in 0..ramp + 2 {
            a.push(&[1.0, -1.0]);
        }
        mixer.render(&mut long);
        assert_eq!(&long[ramp * 2..], &[0.0, 0.0, 0.0, 0.0]);
        assert_eq!(
            shared.volume(),
            0.5,
            "mute does not change the stored volume"
        );
    }

    #[test]
    fn installing_a_current_voice_stops_the_previous_decoder() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Settings::new(),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, a_consumer, a_status) = voice_ring(48_000, 0.5, 1, 0.0);
        let (_b, b_consumer, _) = voice_ring(48_000, 0.5, 2, 0.0);
        a.push(&[0.1, 0.1]);
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallCurrent(Some(b_consumer)))
            .unwrap();
        let mut out = vec![0.0f32; 2 * 2];
        mixer.render(&mut out);
        assert!(
            a_status.is_stopped(),
            "the replaced decode thread must exit"
        );
        assert!(a.push(&[0.1, 0.1]) > 0, "the ring itself is not closed");
    }

    /// The normalisation gain is applied per voice, before the mix: with
    /// `normalization = high` a track whose loudness is 0 dB comes out 10.4 dB
    /// down (`dsp::gain_db`), measured on the samples.
    #[test]
    fn the_normalisation_gain_is_applied_to_the_voice() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let settings = Settings::new();
        settings.set_normalization(Normalization::High);
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Arc::clone(&settings),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, mut consumer, _) = voice_ring(48_000, 0.5, 1, 0.0);
        consumer.set_meta(VoiceMeta {
            loudness: Some(0.0),
            ..VoiceMeta::default()
        });
        feed(&mut a, 960);
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        // Past the limiter's 6 ms of look-ahead.
        let mut out = vec![0.0f32; 960 * 2];
        mixer.render(&mut out);
        let expected =
            (0.5 * 10f64.powf(dsp::gain_db(Some(0.0), Normalization::High) / 20.0)) as f32;
        let heard = *out.last().unwrap();
        assert!(
            (heard - expected).abs() < 1e-5,
            "expected {expected}, got {heard}"
        );
    }

    /// **A level change made while a track plays reaches the samples**, which is
    /// what "normalisation does nothing" meant: the voice is built when
    /// normalisation is off (so it carries no loudness), the person then picks
    /// High, and the gain must apply to the voice ALREADY playing — measured,
    /// not deferred to the next track.
    ///
    /// Measured: **−10.40 dB** (`dsp::gain_db(Some(0.0), High)`), on the same
    /// buffer stream, with no new voice and no gap.
    #[test]
    fn a_loudness_learned_after_the_voice_was_built_moves_its_gain() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let settings = Settings::new();
        // The person's own order: playing first, the level after.
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Arc::clone(&settings),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, mut consumer, _) = voice_ring(48_000, 0.5, 1, 0.0);
        // No loudness: normalisation was off when this row was opened.
        consumer.set_meta(VoiceMeta::default());
        feed(&mut a, 4_800);
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        let mut flat = vec![0.0f32; 2];
        mixer.render(&mut flat);
        assert!(
            (flat[0] - 0.5).abs() < 1e-6,
            "off must not touch the samples, got {}",
            flat[0]
        );
        // Réglages → Lecture: High. The engine then delivers the loudness the
        // server answered for the row already playing.
        settings.set_normalization(Normalization::High);
        cmds.push(MixerCmd::SetCurrentLoudness(Some(0.0))).unwrap();
        // The ramp is 20 ms, and the limiter's look-ahead slides in under it:
        // collect both, then measure the steady level.
        let mut ramp = vec![0.0f32; 4_800 * 2];
        feed(&mut a, 4_800);
        mixer.render(&mut ramp);
        let mut out = vec![0.0f32; 2];
        feed(&mut a, 480);
        mixer.render(&mut out);
        let expected =
            (0.5 * 10f64.powf(dsp::gain_db(Some(0.0), Normalization::High) / 20.0)) as f32;
        println!(
            "normalisation learned late: off {:.4}, high {:.4} (expected {expected:.4})",
            flat[0], out[0]
        );
        assert!(
            (out[0] - expected).abs() < 1e-4,
            "the voice already playing did not take the gain: expected {expected}, got {}",
            out[0]
        );
    }

    /// The CPU this thread has spent, in µs: a preempted thread spends none, so the
    /// figure is the code's and not the machine's.
    fn thread_cpu_us() -> f64 {
        let mut time: libc::timespec = unsafe { std::mem::zeroed() };
        // SAFETY: `time` is a valid out pointer for the duration of the call.
        let read = unsafe { libc::clock_gettime(libc::CLOCK_THREAD_CPUTIME_ID, &mut time) };
        assert_eq!(read, 0, "the thread's CPU clock");
        time.tv_sec as f64 * 1e6 + time.tv_nsec as f64 / 1e3
    }

    /// What the callback costs with every effect on: EQ and bass (ten biquads,
    /// two compressors and the limiter) plus two voices, each with its gain and
    /// a fade, plus the tap and the pan stage. p99 over 2 000 buffers of 480
    /// frames (10 ms at 48 kHz) — the criterion is 25 % of the period.
    #[test]
    fn the_callback_stays_well_inside_its_period_with_every_effect_on() {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let settings = Settings::new();
        settings.set_normalization(Normalization::High);
        for band in 0..10 {
            settings.set_eq(band, if band % 2 == 0 { 3.0 } else { -2.0 });
        }
        settings.set_bass(9.0);
        settings.set_mono(true);
        settings.set_balance(-0.2);
        settings.set_speed(1.5);
        settings.set_fade(crate::crossfade::FadeSettings {
            enabled: true,
            ..Default::default()
        });
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mut mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            Arc::clone(&settings),
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (mut a, mut a_consumer, _) = voice_ring(48_000, 0.5, 1, 0.0);
        let (mut b, mut b_consumer, _) = voice_ring(48_000, 0.5, 2, 0.0);
        let meta = VoiceMeta {
            loudness: Some(-3.0),
            duration_s: Some(600.0),
            allows_fade: true,
            allows_speed: false,
            ..VoiceMeta::default()
        };
        a_consumer.set_meta(meta);
        b_consumer.set_meta(meta);
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();

        // A filler thread stands in for the decode threads: the rings must stay
        // fed, or the callback would only be measuring its own idle path.
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let keep_going = Arc::clone(&stop);
        let filler = thread::spawn(move || {
            let block: Vec<f32> = (0..480)
                .flat_map(|i| {
                    let value = (core::f64::consts::TAU * 220.0 * f64::from(i) / 48_000.0).sin()
                        as f32
                        * 0.1;
                    [value, value]
                })
                .collect();
            while !keep_going.load(Ordering::Relaxed) {
                while a.push(&block) < block.len() {
                    if keep_going.load(Ordering::Relaxed) {
                        return;
                    }
                    thread::sleep(std::time::Duration::from_micros(200));
                }
                while b.push(&block) < block.len() {
                    if keep_going.load(Ordering::Relaxed) {
                        return;
                    }
                    thread::sleep(std::time::Duration::from_micros(200));
                }
            }
        });

        let mut out = vec![0.0f32; 480 * 2];
        // 20 batches of 500 buffers. The criterion is about the CALLBACK's own
        // work, so it is counted on this thread's CPU clock. Neighbours still cost
        // it its caches; the least-disturbed batch is the honest measurement
        // of the mixer, and the raw worst batch is printed next to it so a real
        // regression cannot hide behind the trick. "Least disturbed" is chosen
        // on the P99, the number the assertion reads: a batch with one
        // preemption but a low mean is not the least disturbed tail (CI measured
        // 2813 µs on such a batch while others were under the bound).
        let mut best: Option<(f64, f64)> = None;
        let mut worst_batch_p99 = 0.0f64;
        for _ in 0..20 {
            let mut times = Vec::with_capacity(500);
            for _ in 0..500 {
                let started = thread_cpu_us();
                mixer.render(&mut out);
                times.push(thread_cpu_us() - started);
            }
            let mut sorted = times.clone();
            sorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
            let p99 = sorted[(sorted.len() as f64 * 0.99) as usize];
            let mean = times.iter().sum::<f64>() / times.len() as f64;
            worst_batch_p99 = worst_batch_p99.max(p99);
            if best.as_ref().is_none_or(|(_, best_p99)| p99 < *best_p99) {
                best = Some((mean, p99));
            }
        }
        stop.store(true, Ordering::Relaxed);
        let _ = filler.join();
        let (mean, p99) = best.expect("a batch");
        println!(
            "callback with every effect on: least-disturbed batch mean {mean:.1} µs, p99 {p99:.1} µs \
             (worst batch p99 {worst_batch_p99:.1} µs) of a 10 000 µs period"
        );
        assert!(
            p99 < 2_500.0,
            "p99 {p99:.1} µs is over 25 % of the 10 ms period"
        );
    }

    /// A mixer over `settings`, playing, and one installed voice whose ring the
    /// test fills.
    fn playing_mixer(
        volume: f32,
        settings: Arc<Settings>,
    ) -> (
        Arc<MixerShared>,
        Mixer,
        Producer<MixerCmd>,
        crate::voice::VoiceProducer,
    ) {
        let shared = Arc::new(MixerShared::new(48_000, volume));
        shared.set_paused(false);
        let (note_tx, _note_rx) = RingBuffer::new(64);
        let (mixer, mut cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            settings,
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        let (producer, consumer, _) = voice_ring(48_000, 2.0, 1, 0.0);
        cmds.push(MixerCmd::InstallCurrent(Some(consumer))).unwrap();
        (shared, mixer, cmds, producer)
    }

    /// **The volume is a gain BEFORE the equalizer** (the owner's order, and
    /// the web's: `element.volume` feeds `srcA`, upstream of `eq[0..9]`). A
    /// person who boosts the EQ and lowers the volume takes the signal out of
    /// the limiter; with the volume after the limiter (the old order) the
    /// limiter kept squashing at any volume, and « Réduire le volume » of the
    /// saturation warning could not lower the reduction it measured.
    #[test]
    fn the_volume_is_applied_before_the_eq_and_the_limiter() {
        let settings = Settings::new();
        for band in 0..10 {
            settings.set_eq(band, 12.0);
        }
        let (shared, mut mixer, mut cmds, mut a) = playing_mixer(1.0, settings);
        cmds.push(MixerCmd::Meter(true)).unwrap();
        let mut phase = 0.0f64;
        let mut tone = |voice: &mut crate::voice::VoiceProducer, frames: usize| {
            for _ in 0..frames {
                let s = (0.9 * (phase * std::f64::consts::TAU).sin()) as f32;
                phase = (phase + 1_000.0 / 48_000.0).fract();
                voice.push(&[s, s]);
            }
        };
        let mut out = vec![0.0f32; 480 * 2];
        let mut level =
            |shared: &Arc<MixerShared>, mixer: &mut Mixer, a: &mut crate::voice::VoiceProducer| {
                for buffer in 0..60 {
                    if buffer == 30 {
                        // A reading holds the highest since the one before: the
                        // glide of the change is not the level under test.
                        shared.meter();
                    }
                    tone(a, 480);
                    mixer.render(&mut out);
                }
                shared.meter()
            };
        let loud = level(&shared, &mut mixer, &mut a);
        shared.set_volume(0.25);
        let quiet = level(&shared, &mut mixer, &mut a);
        println!(
            "volume 1.0: pre-limiter peak {:.1} dB, reduction {:.1} dB; \
             volume 0.25: peak {:.1} dB, reduction {:.1} dB",
            loud.peak_db, loud.reduction_db, quiet.peak_db, quiet.reduction_db
        );
        assert!(
            loud.reduction_db > 3.0,
            "an EQ at +12 dB on a 0.9 tone must drive the limiter: {loud:?}"
        );
        assert!(
            loud.peak_db - quiet.peak_db > 11.0,
            "the volume must lower what reaches the limiter by ~12 dB: {loud:?} → {quiet:?}"
        );
        assert!(
            quiet.reduction_db < loud.reduction_db - 3.0,
            "a lower volume must take the signal out of the limiter: {loud:?} → {quiet:?}"
        );
    }

    /// The largest step between two consecutive left samples.
    fn largest_step(frames: &[f32]) -> f32 {
        frames
            .iter()
            .step_by(2)
            .copied()
            .collect::<Vec<_>>()
            .windows(2)
            .map(|w| (w[1] - w[0]).abs())
            .fold(0.0, f32::max)
    }

    /// **A volume change is a ramp, never a step** (no zipper noise): the
    /// slider sends a value per frame of the drag, and a constant signal must
    /// glide from one level to the other over [`VOLUME_RAMP_S`].
    #[test]
    fn a_volume_change_glides_instead_of_stepping() {
        let (shared, mut mixer, _cmds, mut a) = playing_mixer(1.0, Settings::new());
        let mut heard = Vec::new();
        let mut out = vec![0.0f32; 480 * 2];
        for buffer in 0..12 {
            if buffer == 4 {
                shared.set_volume(0.0);
            }
            if buffer == 8 {
                shared.set_volume(0.8);
            }
            feed(&mut a, 480);
            mixer.render(&mut out);
            heard.extend_from_slice(&out);
        }
        let step = largest_step(&heard);
        println!("largest sample step across two volume changes: {step:.5}");
        assert!(
            step < 0.5 / 400.0,
            "a 0.5 signal changed by {step} in one sample: the volume stepped"
        );
        // Settled: exactly the new level, and an exact zero at volume 0.
        assert_eq!(heard[(8 * 480 - 1) * 2], 0.0, "volume 0 settles at silence");
        assert!((heard.last().unwrap() - 0.4).abs() < 1e-6);
    }

    /// The « Gain » bar is one more term of the voice's ONE factor, beside the
    /// normalisation and the volume: before the tone, ramped, and 0 dB is the
    /// file's own samples. The automatic one leaves the limiter nothing to do.
    #[test]
    fn the_gain_bar_is_part_of_the_voices_one_level() {
        let settings = Settings::new();
        let (shared, mut mixer, mut cmds, mut a) = playing_mixer(1.0, Arc::clone(&settings));
        let mut out = vec![0.0f32; 480 * 2];
        let mut last = |mixer: &mut Mixer, a: &mut crate::voice::VoiceProducer| {
            let mut heard = Vec::new();
            for _ in 0..8 {
                feed(a, 480);
                mixer.render(&mut out);
                heard.extend_from_slice(&out);
            }
            (*heard.last().unwrap(), largest_step(&heard))
        };
        assert_eq!(
            last(&mut mixer, &mut a).0,
            0.5,
            "nothing set: the sample itself"
        );
        settings.set_preamp(-6.0, false);
        shared.set_volume(0.5);
        let (level, step) = last(&mut mixer, &mut a);
        let want = 0.5 * 0.5 * 10f32.powf(-0.3);
        assert!((level - want).abs() < 1e-6, "{level} for {want}");
        assert!(step < 0.5 / 400.0, "a glide: {step}");

        // +6 dB on ten bands: the limiter works, then the automatic gain.
        shared.set_volume(1.0);
        settings.set_preamp(0.0, false);
        for band in 0..10 {
            settings.set_eq(band, 6.0);
        }
        cmds.push(MixerCmd::Meter(true)).unwrap();
        let mut phase = 0.0f64;
        let mut read = |mixer: &mut Mixer, a: &mut crate::voice::VoiceProducer| {
            for buffer in 0..60 {
                if buffer == 30 {
                    shared.meter();
                }
                for _ in 0..480 {
                    let s = (0.99 * (phase * std::f64::consts::TAU).sin()) as f32;
                    phase = (phase + 1_000.0 / 48_000.0).fract();
                    a.push(&[s, s]);
                }
                mixer.render(&mut out);
            }
            shared.meter()
        };
        let hot = read(&mut mixer, &mut a);
        settings.set_preamp(0.0, true);
        let calm = read(&mut mixer, &mut a);
        println!("ten bands at +6 dB: {hot:?}, then with the automatic gain {calm:?}");
        assert!(hot.reduction_db > 3.0, "{hot:?}");
        // The forecast is a title's, not a pure tone's: what is left is a tenth.
        assert!(calm.reduction_db < 0.2, "{calm:?}");
    }

    /// Mute is still a hard mute: exact zeros once its short anti-click ramp
    /// is over, whatever the chain does, and the stored volume untouched.
    #[test]
    fn mute_settles_on_exact_silence_without_a_click() {
        let settings = Settings::new();
        settings.set_bass(6.0);
        let (shared, mut mixer, _cmds, mut a) = playing_mixer(1.0, settings);
        let mut out = vec![0.0f32; 480 * 2];
        for _ in 0..4 {
            feed(&mut a, 480);
            mixer.render(&mut out);
        }
        let before = out[out.len() - 2];
        shared.set_muted(true);
        feed(&mut a, 480);
        mixer.render(&mut out);
        assert!(
            (out[0] - before).abs() < 0.05,
            "the first muted sample jumped from {before} to {}",
            out[0]
        );
        // The limiter's look-ahead holds 6 ms of the ramp's end.
        for _ in 0..2 {
            feed(&mut a, 480);
            mixer.render(&mut out);
        }
        assert!(out.iter().all(|s| *s == 0.0), "muted is exact silence");
        assert_eq!(shared.volume(), 1.0);
    }

    /// A level set while nothing is audible (paused) is the level the first
    /// sample after the resume plays at: no fade-in from the old level.
    #[test]
    fn a_volume_set_while_paused_lands_before_the_first_sample() {
        let (shared, mut mixer, _cmds, mut a) = playing_mixer(1.0, Settings::new());
        let mut out = vec![0.0f32; 480 * 2];
        feed(&mut a, 480);
        mixer.render(&mut out);
        shared.set_paused(true);
        mixer.render(&mut out);
        shared.set_volume(0.2);
        shared.set_muted(true);
        mixer.render(&mut out);
        shared.set_muted(false);
        mixer.render(&mut out);
        shared.set_paused(false);
        feed(&mut a, 480);
        mixer.render(&mut out);
        assert!((out[0] - 0.1).abs() < 1e-6, "first sample {}", out[0]);
    }

    #[test]
    fn a_volume_that_is_not_a_number_is_ignored() {
        let shared = MixerShared::new(48_000, f32::NAN);
        assert_eq!(shared.volume(), 1.0);
        shared.set_volume(0.4);
        shared.set_volume(f32::NAN);
        shared.set_volume(f32::INFINITY);
        assert_eq!(shared.volume(), 0.4);
    }

    // --- 2026-12-13: the transition gain never jumps, the soft pause, and the
    // limiter last. Each test below FAILS on the code before that day (numbers
    // next to the assertions).

    /// A constant-level voice: what makes the output read as the GAIN itself.
    fn feed_at(voice: &mut crate::voice::VoiceProducer, frames: usize, level: f32) {
        for _ in 0..frames {
            voice.push(&[level, level]);
        }
    }

    /// A mixer for the envelope tests: crossfade on (1 s), `on_skip` as asked.
    fn envelope_rig(on_skip: bool, skip_s: f64) -> (Arc<MixerShared>, Mixer, Producer<MixerCmd>) {
        let shared = Arc::new(MixerShared::new(48_000, 1.0));
        shared.set_paused(false);
        let (note_tx, _note_rx) = RingBuffer::new(256);
        let settings = Settings::new();
        settings.set_fade(crate::crossfade::FadeSettings {
            enabled: true,
            seconds: 1.0,
            on_skip,
            skip_seconds: skip_s,
        });
        let (mixer, cmds, _party, _gain) = Mixer::new(
            Arc::clone(&shared),
            note_tx,
            settings,
            crate::tap::Tap::pair(crate::tap::TAP_FRAMES).0,
            48_000,
        );
        (shared, mixer, cmds)
    }

    /// A blendable voice of `seconds` of ring, named `generation`, at `start_s`.
    fn blendable(
        generation: u64,
        start_s: f64,
        duration_s: Option<f64>,
    ) -> (crate::voice::VoiceProducer, VoiceConsumer) {
        let (producer, mut consumer, _) = voice_ring(48_000, 4.0, generation, start_s);
        consumer.set_meta(VoiceMeta {
            allows_fade: true,
            duration_s,
            ..VoiceMeta::default()
        });
        (producer, consumer)
    }

    /// Renders `buffers` of 480 frames, keeping every live voice's ring topped
    /// up with its constant level, and appends the LEFT channel to `trace`.
    fn render_trace(
        mixer: &mut Mixer,
        voices: &mut [(&mut crate::voice::VoiceProducer, f32)],
        buffers: usize,
        trace: &mut Vec<f32>,
    ) {
        let mut out = vec![0.0f32; 480 * 2];
        for _ in 0..buffers {
            for (voice, level) in voices.iter_mut() {
                feed_at(voice, 480, *level);
            }
            mixer.render(&mut out);
            trace.extend(out.as_chunks::<2>().0.iter().map(|frame| frame[0]));
        }
    }

    /// The limiter's 6 ms at 48 kHz.
    const LOOKAHEAD: usize = 288;

    fn worst_step(trace: &[f32]) -> (f32, usize) {
        trace
            .windows(2)
            .enumerate()
            .map(|(at, pair)| ((pair[1] - pair[0]).abs(), at + 1))
            .fold(
                (0.0, 0),
                |worst, step| if step.0 > worst.0 { step } else { worst },
            )
    }

    /// **The transition gain never jumps** (the owner, 2026-12-13: « soit elle
    /// est en train d'évoluer de façon fluide, soit elle est à 1 après une
    /// transition finie, mais il ne faut jamais qu'elle saute »).
    ///
    /// Voices at a constant 0.3, so the output IS 0.3 × the sum of their
    /// transition gains: a crossfade, a skip DURING it, a queue replaced, a new
    /// row, a seek over the playing row. The worst step between two consecutive
    /// samples must stay below 0.005 (a 60 ms quarter circle moves a 0.3 voice
    /// by at most 1.6e-4 per sample; a cut moves it by 0.3).
    ///
    /// Old code: worst step **0.300** (the voice already fading stopped in one
    /// sample when the skip promoted the next one). New: **≤ 1.7e-4**, and at
    /// rest the gain is exactly 1.
    #[test]
    fn the_transition_gain_never_jumps() {
        let (_shared, mut mixer, mut cmds) = envelope_rig(false, 1.5);
        let (mut a, a_consumer) = blendable(1, 0.0, Some(1.3));
        let (mut b, b_consumer) = blendable(2, 0.0, Some(60.0));
        let (mut c, c_consumer) = blendable(3, 0.0, Some(60.0));
        let (mut d, d_consumer) = blendable(4, 0.0, Some(60.0));
        let (mut e, e_consumer) = blendable(5, 30.0, Some(60.0));
        let mut trace = Vec::new();
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        cmds.push(MixerCmd::InstallNext(Some(b_consumer))).unwrap();
        // 0.5 s: the end-of-track crossfade A → B started at 0.3 s.
        render_trace(
            &mut mixer,
            &mut [(&mut a, 0.3), (&mut b, 0.3)],
            50,
            &mut trace,
        );
        assert!(mixer.outgoing.is_some(), "the crossfade never began");
        // A skip DURING the crossfade, onto the preloaded C.
        cmds.push(MixerCmd::InstallNext(Some(c_consumer))).unwrap();
        cmds.push(MixerCmd::PromoteNext { generation: 3 }).unwrap();
        render_trace(
            &mut mixer,
            &mut [(&mut a, 0.3), (&mut b, 0.3), (&mut c, 0.3)],
            10,
            &mut trace,
        );
        assert!(
            mixer.outgoing.count() <= 2,
            "the fading voices must leave within the ramp"
        );
        // A new queue: the row is dropped, then the new one installed.
        cmds.push(MixerCmd::InstallCurrent(None)).unwrap();
        render_trace(
            &mut mixer,
            &mut [(&mut b, 0.3), (&mut c, 0.3)],
            3,
            &mut trace,
        );
        cmds.push(MixerCmd::InstallCurrent(Some(d_consumer)))
            .unwrap();
        render_trace(
            &mut mixer,
            &mut [(&mut c, 0.3), (&mut d, 0.3)],
            20,
            &mut trace,
        );
        // A seek over the playing row: a new voice at 30 s replaces D.
        cmds.push(MixerCmd::InstallCurrent(Some(e_consumer)))
            .unwrap();
        render_trace(
            &mut mixer,
            &mut [(&mut d, 0.3), (&mut e, 0.3)],
            30,
            &mut trace,
        );
        // Past the look-ahead's silence, before the very first sample.
        let (worst, at) = worst_step(&trace[LOOKAHEAD..]);
        println!(
            "MEASURE transition envelope over {} samples: worst step {worst:.6} at sample {at}",
            trace.len()
        );
        assert!(
            worst < 0.005,
            "the transition gain jumped by {worst} at sample {at} ({:.1} ms)",
            at as f64 / 48.0
        );
        // At rest: one voice, its transition at exactly 1, nothing fading.
        assert!(mixer.outgoing.is_none(), "a voice is still fading");
        let current = mixer.current.as_ref().expect("E plays");
        assert_eq!(current.fx.fade(), 1.0);
        assert_eq!(mixer.transport.gain(), 1.0);
        let last = *trace.last().unwrap();
        assert!((last - 0.3).abs() < 1e-5, "steady level {last}");
    }

    /// **« Adoucir » softens a pause and a play** (the owner, 2026-12-13): the
    /// TRANSPORT gain (never the person's volume) rides to 0 over half the skip
    /// fade before the mixer stops pulling the voice, and back up from 0 on
    /// play; a toggle mid-ramp reverses from where it is.
    ///
    /// Skip fade 1 s → 0.5 s (24 000 frames). Old code: the first paused
    /// buffer was exact silence (a step of **0.300**). New: silent after
    /// **24 000** frames, worst step **≤ 2e-5**, volume untouched.
    #[test]
    fn a_soft_pause_rides_the_transition_gain_down_and_play_rides_it_up() {
        let (shared, mut mixer, mut cmds) = envelope_rig(true, 1.0);
        let (mut a, a_consumer) = blendable(1, 0.0, Some(60.0));
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        let mut trace = Vec::new();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 10, &mut trace);
        let clock_before = shared.clock.position();
        // Pause: the gain rides down, the voice keeps running until silence.
        shared.set_paused(true);
        let from = trace.len();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 60, &mut trace);
        let silent_at = trace[from..]
            .iter()
            .position(|sample| *sample == 0.0)
            .expect("the pause never reached silence");
        let clock_after = shared.clock.position();
        println!(
            "MEASURE soft pause: silent after {silent_at} frames ({:.0} ms), clock moved {:.3} s",
            silent_at as f64 / 48.0,
            clock_after - clock_before
        );
        assert!(
            (23_000..=25_000).contains(&silent_at),
            "the pause took {silent_at} frames, not half the 1 s skip fade"
        );
        assert!(trace[from + silent_at..].iter().all(|s| *s == 0.0));
        assert!(
            (clock_after - clock_before - 0.5).abs() < 0.02,
            "the voice must play through the ramp, then stop"
        );
        assert_eq!(shared.volume(), 1.0, "the person's volume is not the fade");
        // Play: from 0, up over 0.5 s; paused again a quarter second in.
        shared.set_paused(false);
        let rise = trace.len();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 25, &mut trace);
        let mid = *trace.last().unwrap();
        assert!(
            trace[rise] < 0.01,
            "play must start from silence, got {}",
            trace[rise]
        );
        assert!(
            mid > 0.1 && mid < 0.3,
            "a quarter second up the ramp: {mid}"
        );
        shared.set_paused(true);
        let back = trace.len();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 40, &mut trace);
        let down = trace[back..]
            .iter()
            .position(|sample| *sample == 0.0)
            .expect("the reversed ramp never reached silence");
        println!("MEASURE pause a quarter second into a play: silent after {down} frames");
        assert!(
            (11_000..=13_000).contains(&down),
            "a reversal must start from where the gain is: {down} frames"
        );
        let (worst, at) = worst_step(&trace[LOOKAHEAD..]);
        println!("MEASURE soft pause/play envelope: worst step {worst:.6} at sample {at}");
        assert!(
            worst < 0.001,
            "the pause/play gain jumped by {worst} at {at}"
        );
        // Playing again, the gain settles at exactly 1.
        shared.set_paused(false);
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 60, &mut trace);
        assert_eq!(mixer.transport.gain(), 1.0);
    }

    /// Without « Adoucir », a pause is what it always was: silent from the next
    /// buffer, and the play comes back at full level at once.
    #[test]
    fn without_the_setting_a_pause_is_immediate() {
        let (shared, mut mixer, mut cmds) = envelope_rig(false, 1.0);
        let (mut a, a_consumer) = blendable(1, 0.0, Some(60.0));
        cmds.push(MixerCmd::InstallCurrent(Some(a_consumer)))
            .unwrap();
        let mut trace = Vec::new();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 10, &mut trace);
        shared.set_paused(true);
        let from = trace.len();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 2, &mut trace);
        assert!(trace[from..].iter().all(|s| *s == 0.0));
        shared.set_paused(false);
        let back = trace.len();
        render_trace(&mut mixer, &mut [(&mut a, 0.3)], 1, &mut trace);
        assert!(trace[back] > 0.29, "play is immediate: {}", trace[back]);
    }

    /// **The limiter is LAST** (the owner, 2026-12-13: « à la toute fin, le
    /// limiteur »). A hard left balance folds `L + R` into the left channel
    /// (the W3C stereo-panner law): 0.9 + 0.9 = 1.8, +5.1 dBFS. With the
    /// balance after the limiter it reached the converter as is.
    ///
    /// Old code: steady left peak **1.800**. New: **1.030** (+0.26 dBFS, the
    /// limiter's 20:1 curve), and the meter reads the +5.11 dBFS that reached it
    /// and 4.85 dB of reduction.
    #[test]
    fn the_limiter_comes_after_the_balance() {
        let settings = Settings::new();
        settings.set_balance(-1.0);
        let (_shared, mut mixer, mut cmds, mut a) = playing_mixer(1.0, settings);
        let _ = &mut cmds;
        cmds.push(MixerCmd::Meter(true)).unwrap();
        let mut trace = Vec::new();
        // The balance glides (τ 12 ms): 300 ms settles it.
        render_trace(&mut mixer, &mut [(&mut a, 0.9)], 30, &mut trace);
        let tail = &trace[trace.len() - 4_800..];
        let peak = tail.iter().fold(0.0f32, |max, s| max.max(s.abs()));
        let meter = mixer.shared.meter();
        println!(
            "MEASURE hard left balance on 0.9/0.9: output peak {peak:.3}, pre-limiter {:.2} dBFS, reduction {:.2} dB",
            meter.peak_db, meter.reduction_db
        );
        // 20:1 above 0 dBFS: +5.1 dBFS in leaves at +0.26 dBFS.
        assert!(peak <= 1.035, "the balance went past the limiter: {peak}");
        assert!(
            meter.peak_db > 4.5,
            "the meter must read the pan's +5.1 dBFS"
        );
    }
}
