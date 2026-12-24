//! One decoded track, as the two ends of a lock-free ring.
//!
//! A voice is what the mixer can play: a `0.5 s` ring of interleaved stereo
//! f32 at the device rate, filled by one decode thread, plus a small shared
//! state the callback reads (`ended`, `failed`). The decode thread owns the
//! producer, the mixer owns the consumer, and neither ever waits for the other:
//! the producer sleeps when the ring is full (that is the whole back-pressure
//! design, `docs/agents/desktop.md`, *Design*), the consumer pops what is there.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use rtrb::{Consumer, Producer, RingBuffer};

/// The half of a voice the decode thread and the mixer share. Only atomics, so
/// the output callback can read it without a lock.
#[derive(Debug, Default)]
pub(crate) struct VoiceStatus {
    /// The decoder read the last packet and every decoded frame is in the ring.
    ended: AtomicBool,
    /// The voice ended because its source or decoder FAILED, not because the
    /// track ran out: an end the mixer must not turn into a handover.
    failed: AtomicBool,
    /// The engine no longer wants this voice: the decoder stops at its next
    /// packet boundary.
    stop: AtomicBool,
}

impl VoiceStatus {
    pub(crate) fn is_ended(&self) -> bool {
        self.ended.load(Ordering::Acquire)
    }

    /// A failure ends the voice too, but it is not the track's end: the app's
    /// fault policy owns what happens next (retry, skip, stall).
    pub(crate) fn is_failed(&self) -> bool {
        self.failed.load(Ordering::Acquire)
    }

    pub(crate) fn is_stopped(&self) -> bool {
        self.stop.load(Ordering::Acquire)
    }

    pub(crate) fn finish(&self) {
        self.ended.store(true, Ordering::Release);
    }

    /// A decode failure ends the voice exactly like a natural end; the cause
    /// travels as its own `EngineEvent::Error` from the decode thread.
    pub(crate) fn fail(&self) {
        self.failed.store(true, Ordering::Release);
        self.ended.store(true, Ordering::Release);
    }

    pub(crate) fn stop(&self) {
        self.stop.store(true, Ordering::Release);
    }
}

/// The decode side of a voice.
pub(crate) struct VoiceProducer {
    ring: Producer<f32>,
    status: Arc<VoiceStatus>,
    /// Frames pushed, and the speed the next ones are stretched at.
    pushed: u64,
    speed: f32,
    speeds: Producer<(u64, f32)>,
}

impl VoiceProducer {
    /// The frames pushed from here on are stretched at `speed`. Said IN FRONT
    /// of them, so the mixer counts what it plays at the speed it was made at:
    /// the ring holds half a second of the old one. A full queue of changes (64
    /// in half a second) says it again at the next packet.
    pub(crate) fn set_speed(&mut self, speed: f32) {
        if speed != self.speed && self.speeds.push((self.pushed, speed)).is_ok() {
            self.speed = speed;
        }
    }

    /// Push as many whole stereo frames as fit; returns how many samples were
    /// taken (always an even number when `samples` is even, because the ring
    /// capacity is even and the consumer pops whole frames).
    pub(crate) fn push(&mut self, samples: &[f32]) -> usize {
        let (pushed, _rest) = self.ring.push_partial_slice(samples);
        self.pushed += (pushed.len() / 2) as u64;
        pushed.len()
    }

    pub(crate) fn is_stopped(&self) -> bool {
        self.status.is_stopped()
    }
}

/// What the app knows about a track that the mixer and the decode thread need:
/// the bounds the server measured (`trim`), the loudness its gain comes from,
/// and whether an episode's speed applies. Set on the loader thread right after
/// the voice is built, before it is installed, so the callback only ever reads
/// a finished value.
#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct VoiceMeta {
    /// Media seconds where the audio stops (a trim end), if it stops early.
    pub end_s: Option<f64>,
    /// Media seconds of the whole track, from the container or the app: where a
    /// crossfade has to fit in front of when no trim was measured.
    pub duration_s: Option<f64>,
    /// The server's ReplayGain LOUDNESS for this track (`/api/gain/<id>`), not
    /// the gain to apply (`dsp::gain_db` turns it into one).
    pub loudness: Option<f32>,
    /// May this voice be blended into its neighbour? False for an episode
    /// (`Player.svelte`: an episode is not something to blend into what
    /// follows it), and false by default so a test never gets a surprise fade.
    pub allows_fade: bool,
    /// Does the podcast speed apply? False for music, always.
    pub allows_speed: bool,
    /// Seconds the FILE itself declares (FLAC's STREAMINFO, the container's
    /// length), never the catalogue's: what tells a body that was cut from a
    /// row whose catalogue duration is wrong (`mixer.rs#retire_current`).
    pub file_s: Option<f64>,
}

/// The mixer side of a voice, plus what the event thread needs to name it.
pub(crate) struct VoiceConsumer {
    ring: Consumer<f32>,
    status: Arc<VoiceStatus>,
    /// Unique per voice; the event thread maps it back to the track.
    pub(crate) generation: u64,
    /// Where in the track this voice starts, in seconds.
    pub(crate) start_s: f64,
    meta: VoiceMeta,
    speeds: Consumer<(u64, f32)>,
    /// Frames played, the speed they were made at, and the media they are.
    played: u64,
    speed: f32,
    media: f64,
}

impl VoiceConsumer {
    /// One interleaved stereo frame, or `None` when the ring is empty.
    ///
    /// The ring always holds whole frames: the producer is handed even slices,
    /// the capacity is even, and the consumer only ever pops two samples.
    pub(crate) fn frame(&mut self) -> Option<(f32, f32)> {
        let left = self.ring.pop().ok()?;
        let right = self.ring.pop().ok()?;
        // Read AFTER the frame: a change is queued before the frames it is for.
        // Music has none, and does not look for one at every frame.
        while self.meta.allows_speed
            && let Ok(&(at, speed)) = self.speeds.peek()
            && at <= self.played
        {
            self.speed = speed;
            let _ = self.speeds.pop();
        }
        self.played += 1;
        self.media += f64::from(self.speed);
        Some((left, right))
    }

    /// Where the next frame is in the track, in media seconds.
    pub(crate) fn position_s(&self, sample_rate: f64) -> f64 {
        self.start_s + self.media / sample_rate
    }

    /// Media frames played so far: a podcast at 1.5× still reads media time.
    pub(crate) fn media(&self) -> f64 {
        self.media
    }

    /// The speed the frame played last was made at (1× for music).
    pub(crate) fn speed(&self) -> f64 {
        f64::from(self.speed)
    }

    /// The faster of that and the change waiting in the ring: a span held to it
    /// never runs past a trim end.
    pub(crate) fn fastest(&self) -> f64 {
        let next = self.speeds.peek().map_or(self.speed, |&(_, speed)| speed);
        f64::from(self.speed.max(next))
    }

    pub(crate) fn is_ended(&self) -> bool {
        self.status.is_ended()
    }

    /// May the mixer start popping this voice? Once `preroll` frames are
    /// decoded (capped below the ring's capacity, which a decoder pushing whole
    /// packets may never fill to the last frame), or once the decoder ended (a
    /// track shorter than the pre-roll). See `mixer.rs#PREROLL_S`.
    pub(crate) fn primed(&self, preroll: usize) -> bool {
        let capacity = self.ring.buffer().capacity() / 2;
        let wanted = preroll.min(capacity * 9 / 10);
        self.ring.slots() / 2 >= wanted || self.is_ended()
    }

    /// The voice died on an error, not on the end of its track.
    pub(crate) fn is_failed(&self) -> bool {
        self.status.is_failed()
    }

    /// The status the engine keeps to stop this voice later.
    pub(crate) fn status(&self) -> Arc<VoiceStatus> {
        Arc::clone(&self.status)
    }

    /// Stop the decoder behind this voice (when the engine replaces it).
    pub(crate) fn stop(&self) {
        self.status.stop();
    }

    pub(crate) fn set_meta(&mut self, meta: VoiceMeta) {
        self.meta = meta;
    }

    pub(crate) fn end_s(&self) -> Option<f64> {
        self.meta.end_s
    }

    pub(crate) fn duration_s(&self) -> Option<f64> {
        self.meta.duration_s
    }

    pub(crate) fn file_s(&self) -> Option<f64> {
        self.meta.file_s
    }

    pub(crate) fn loudness(&self) -> Option<f32> {
        self.meta.loudness
    }

    pub(crate) fn allows_fade(&self) -> bool {
        self.meta.allows_fade
    }
}

/// A voice's ring: `seconds` of stereo audio at `sample_rate`, never odd.
pub(crate) fn voice_ring(
    sample_rate: u32,
    seconds: f32,
    generation: u64,
    start_s: f64,
) -> (VoiceProducer, VoiceConsumer, Arc<VoiceStatus>) {
    let frames = (f64::from(sample_rate) * f64::from(seconds)).round() as usize;
    // Even, so a stereo frame can never be split across a push boundary; at
    // least 1024 samples so a small `seconds` still decodes in useful chunks.
    let capacity = (frames * 2).max(1024) & !1;
    let (producer, consumer) = RingBuffer::new(capacity);
    let (speeds_in, speeds_out) = RingBuffer::new(64);
    let status = Arc::new(VoiceStatus::default());
    (
        VoiceProducer {
            ring: producer,
            status: Arc::clone(&status),
            pushed: 0,
            speed: 1.0,
            speeds: speeds_in,
        },
        VoiceConsumer {
            ring: consumer,
            status: Arc::clone(&status),
            generation,
            start_s,
            meta: VoiceMeta::default(),
            speeds: speeds_out,
            played: 0,
            speed: 1.0,
            media: 0.0,
        },
        status,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    /// D5's ring is 0.5 s per voice, and it must be able to hold whole stereo
    /// frames only: an odd capacity would let `push_partial_slice` split a
    /// frame across the wrap, and the mixer pops two samples at a time.
    #[test]
    fn a_half_second_ring_is_even_and_fits_half_a_second() {
        let count = |seconds: f32| {
            let frames = (48_000.0 * f64::from(seconds)).round() as usize;
            (frames * 2).max(1024) & !1
        };
        assert_eq!(count(0.5), 48_000);
        assert_eq!(count(0.5) % 2, 0);
        assert!(count(0.5) >= 48_000);
        // A tenth of a second still rounds up to a whole number of frames.
        assert_eq!(count(0.1), 9_600);
    }

    #[test]
    fn a_voice_reports_failure_as_end_of_stream() {
        let status = VoiceStatus::default();
        assert!(!status.is_ended());
        status.fail();
        assert!(
            status.is_ended(),
            "the mixer must move on after a decode error"
        );
    }

    #[test]
    fn pushing_a_whole_frame_round_trips_in_order() {
        let (mut producer, mut consumer, _) = voice_ring(48_000, 0.5, 1, 0.0);
        assert_eq!(producer.push(&[0.1, -0.1, 0.2, -0.2]), 4);
        assert_eq!(consumer.frame(), Some((0.1f32, -0.1f32)));
        assert_eq!(consumer.frame(), Some((0.2f32, -0.2f32)));
        assert_eq!(consumer.frame(), None);
    }
}
