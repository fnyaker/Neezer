//! The analysis is paced on what is HEARD, not on when the device pulled it.
//!
//! Reported 2026-12-03 on a phone: « les barres tournent à 1 fps voire
//! moins ». The analysis thread read the tap as fast as it filled, and the tap
//! fills one OUTPUT CALLBACK at a time. The desktop's callback is 10 ms, so
//! that was smooth. The phone's power-saving AAudio stream is a deep buffer of
//! 0.5 to 1 s, and its callback hands over a large part of it at once.
//! Firefox's cubeb notes the same: power-saving bursts are larger
//! (`0005-increase-aaudio-powersaving-buffering.patch`). So the bars got one
//! burst of frames, all analysed in a microsecond, then nothing until the next
//! callback. The picture also ran up to a second AHEAD of the sound.
//!
//! The web never had the problem: an `AnalyserNode` reads the graph at the
//! output's clock, and web.dev's *Synchronize audio and video playback*
//! (`AudioContext.outputLatency`) is the rule for painting what is heard.
//!
//! So [`Pacer`] keeps what the tap delivered in a backlog and hands the
//! analysis frames at the wall clock's rate:
//!
//! - **Priming.** After a silence it hands nothing until the backlog holds the
//!   output's latency. The frame analysed is then the one leaving the speaker.
//! - **Tracking.** A small proportional nudge (±20 % at most) keeps the
//!   backlog's average on that latency. A burst makes the backlog swing by
//!   its own size, and the nudge averages that out instead of chasing it.
//! - **Recovering.** A backlog more than a second over the target (after a
//!   stall) is cut back to the target at once. An empty backlog holds the last
//!   picture. A tap silent for [`SILENCE`] (a pause) primes again.

use std::collections::VecDeque;
use std::time::{Duration, Instant};

/// How long the tap may stay silent before the next audio primes again: a
/// pause, a stop, a seek's flush. Shorter than any pause a person makes,
/// longer than any gap between two callbacks of a healthy stream.
pub const SILENCE: Duration = Duration::from_millis(1_500);

/// The nudge per second of error, and its ceiling.
const GAIN: f64 = 0.4;
const NUDGE: f64 = 0.2;

/// Paces the tap's frames on the wall clock (see the module).
pub struct Pacer {
    rate: f64,
    backlog: VecDeque<f32>,
    cap_frames: usize,
    primed: bool,
    due: f64,
    last_take: Option<Instant>,
    last_feed: Option<Instant>,
}

impl Pacer {
    /// A pacer for a stereo stream at `rate`, holding at most `cap_frames`.
    pub fn new(rate: f64, cap_frames: usize) -> Pacer {
        Pacer {
            rate,
            backlog: VecDeque::with_capacity(cap_frames.min(96_000) * 2),
            cap_frames: cap_frames.max(1),
            primed: false,
            due: 0.0,
            last_take: None,
            last_feed: None,
        }
    }

    /// Frames waiting to be analysed.
    pub fn backlog_frames(&self) -> usize {
        self.backlog.len() / 2
    }

    /// Has the backlog reached the latency since the last silence?
    pub fn primed(&self) -> bool {
        self.primed
    }

    /// What the tap delivered (interleaved stereo), at `now`. Over the cap,
    /// the OLDEST frames go: the newest audio is what will be heard.
    pub fn feed(&mut self, stereo: &[f32], now: Instant) {
        let whole = stereo.len() & !1;
        if whole == 0 {
            return;
        }
        self.backlog.extend(&stereo[..whole]);
        let over = self.backlog.len().saturating_sub(self.cap_frames * 2);
        if over > 0 {
            self.backlog.drain(..over);
        }
        self.last_feed = Some(now);
    }

    /// Hands the frames due at `now` into `out` (cleared first), aiming the
    /// backlog at `target` frames (the output's latency). Returns the frames
    /// handed.
    pub fn take(&mut self, now: Instant, target: usize, out: &mut Vec<f32>) -> usize {
        out.clear();
        let target = target.min(self.cap_frames.saturating_sub(1));
        let frames = self.backlog_frames();
        let silent = self
            .last_feed
            .is_none_or(|at| now.saturating_duration_since(at) >= SILENCE);
        if frames == 0 && silent {
            self.primed = false;
            self.due = 0.0;
            self.last_take = None;
            return 0;
        }
        if !self.primed {
            if frames == 0 || frames < target {
                return 0;
            }
            self.primed = true;
            self.due = 0.0;
            self.last_take = Some(now);
            // Over the target already (a big first burst): drop to it, the
            // oldest of it has been heard. An unknown latency (0) keeps all.
            if target > 0 {
                self.cut_to(target);
            }
            return 0;
        }
        // A stall left more than a second of audio behind: catch up at once.
        if frames > target + self.rate as usize {
            self.cut_to(target);
        }
        let frames = self.backlog_frames();
        let elapsed = self
            .last_take
            .map_or(0.0, |at| now.saturating_duration_since(at).as_secs_f64());
        self.last_take = Some(now);
        let error_s = (frames as f64 - target as f64) / self.rate;
        let factor = 1.0 + (error_s * GAIN).clamp(-NUDGE, NUDGE);
        self.due += elapsed * self.rate * factor;
        let n = (self.due.floor() as usize).min(frames);
        if n == 0 {
            // Starved, or less than a frame due: the picture holds. What is
            // owed and cannot be paid is forgotten, never paid in a rush later.
            if frames == 0 {
                self.due = 0.0;
            }
            return 0;
        }
        self.due -= n as f64;
        out.extend(self.backlog.drain(..n * 2));
        n
    }

    /// Forgets everything (the subscription went away).
    pub fn reset(&mut self) {
        self.backlog.clear();
        self.primed = false;
        self.due = 0.0;
        self.last_take = None;
        self.last_feed = None;
    }

    fn cut_to(&mut self, target: usize) {
        let frames = self.backlog_frames();
        if frames > target {
            self.backlog.drain(..(frames - target) * 2);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RATE: f64 = 48_000.0;

    fn block(frames: usize, value: f32) -> Vec<f32> {
        vec![value; frames * 2]
    }

    /// A device that pulls `burst` frames every `burst / RATE` seconds, and a
    /// reader taking every 10 ms: how many of the reader's looks got frames.
    fn simulate(burst: usize, target: usize, seconds: f64) -> (usize, usize, Pacer) {
        let mut pacer = Pacer::new(RATE, 72_000);
        let start = Instant::now();
        let step = Duration::from_millis(10);
        let mut out = Vec::new();
        let mut fed = 0usize;
        let (mut looks, mut handed) = (0usize, 0usize);
        let mut t = Duration::ZERO;
        while t.as_secs_f64() < seconds {
            let now = start + t;
            let rendered = (t.as_secs_f64() * RATE) as usize;
            while fed <= rendered {
                pacer.feed(&block(burst, 0.5), now);
                fed += burst;
            }
            let n = pacer.take(now, target, &mut out);
            // The second half only: the first is priming and settling.
            if t.as_secs_f64() > seconds / 2.0 {
                looks += 1;
                if n > 0 {
                    handed += 1;
                }
            }
            t += step;
        }
        (looks, handed, pacer)
    }

    #[test]
    fn a_half_second_burst_is_spread_over_the_half_second() {
        let (looks, handed, pacer) = simulate(24_000, 30_000, 8.0);
        assert!(
            handed * 100 >= looks * 95,
            "{handed} of {looks} looks got audio"
        );
        // And the backlog sits around the latency, never runs away.
        let backlog = pacer.backlog_frames();
        assert!(backlog <= 30_000 + 24_000 + 4_800, "backlog {backlog}");
    }

    #[test]
    fn a_ten_millisecond_callback_is_unchanged() {
        let (looks, handed, _) = simulate(480, 480, 2.0);
        assert!(handed * 100 >= looks * 95, "{handed} of {looks}");
    }

    #[test]
    fn nothing_is_handed_before_the_latency_is_in_the_backlog() {
        let mut pacer = Pacer::new(RATE, 72_000);
        let now = Instant::now();
        let mut out = Vec::new();
        pacer.feed(&block(10_000, 0.1), now);
        assert_eq!(pacer.take(now, 24_000, &mut out), 0);
        assert!(!pacer.primed());
        pacer.feed(&block(20_000, 0.2), now);
        assert_eq!(pacer.take(now, 24_000, &mut out), 0);
        assert!(pacer.primed());
        assert_eq!(pacer.backlog_frames(), 24_000, "primed AT the latency");
        let n = pacer.take(now + Duration::from_millis(10), 24_000, &mut out);
        assert!((470..=490).contains(&n), "10 ms is about 480 frames: {n}");
        assert_eq!(out.len(), n * 2);
    }

    #[test]
    fn a_pause_primes_again_and_a_stall_catches_up() {
        let mut pacer = Pacer::new(RATE, 200_000);
        let t0 = Instant::now();
        let mut out = Vec::new();
        pacer.feed(&block(4_800, 0.1), t0);
        pacer.take(t0, 0, &mut out);
        assert!(pacer.primed());
        // Drained, then silent for longer than SILENCE: primes again.
        pacer.take(t0 + Duration::from_millis(200), 0, &mut out);
        assert_eq!(pacer.backlog_frames(), 0);
        let later = t0 + SILENCE + Duration::from_millis(300);
        assert_eq!(pacer.take(later, 0, &mut out), 0);
        assert!(!pacer.primed());
        // Two seconds arrive at once over a 0.25 s target: cut to the target.
        pacer.feed(&block(96_000, 0.3), later);
        pacer.take(later, 12_000, &mut out);
        assert_eq!(pacer.backlog_frames(), 12_000);
    }

    #[test]
    fn the_cap_drops_the_oldest_frames() {
        let mut pacer = Pacer::new(RATE, 1_000);
        let now = Instant::now();
        pacer.feed(&block(800, 0.1), now);
        pacer.feed(&block(800, 0.9), now);
        assert_eq!(pacer.backlog_frames(), 1_000);
        let mut out = Vec::new();
        pacer.take(now, 0, &mut out);
        let n = pacer.take(now + Duration::from_millis(5), 0, &mut out);
        assert!(n > 0);
        // 200 old frames survived, then the new ones.
        assert_eq!(out[0], 0.1);
    }
}
