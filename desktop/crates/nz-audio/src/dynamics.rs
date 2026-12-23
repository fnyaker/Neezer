//! The two dynamics of the chain (the bass lift's compressor and the safety
//! limiter), computed the way the browser computes them.
//!
//! The web player's are `DynamicsCompressorNode`s, and the node's behaviour is
//! an ALGORITHM, not a set of parameters: an exponential knee that starts at the
//! threshold, a detector that hits at once and lets go in 2.5 ms, an attack and
//! an adaptive release computed every 32 frames, a sine warp on the gain, a
//! 6 ms look-ahead and an automatic make-up. All three browser engines carry
//! the same code, so reading it here rather than writing "a compressor" is what
//! makes one setting one sound (N1, `docs/agents/playback.md`). The reference
//! is Chromium's `platform/audio/dynamics_compressor.cc`, followed step by step.
//!
//! What is NOT copied: a fresh node starts with its detector at zero, i.e. a
//! dip of a few tens of milliseconds at its first sound. Ours starts open.
//!
//! The table of parameters is `webapp/test/vectors/sound.json`, read by a test
//! on each side; the same file holds the browser's own output for a fixed input.

/// The look-ahead, in seconds (`kPreDelay`).
pub const LOOKAHEAD_S: f32 = 0.006;
/// Frames between two updates of the envelope (`kNumberOfDivisionFrames`).
const DIVISION: usize = 32;
/// `kSatReleaseTime`.
const DETECTOR_RELEASE_S: f32 = 0.0025;
/// The longest look-ahead: 6 ms at 192 kHz.
const RING: usize = 2048;

/// `DynamicsCompressorNode`'s five parameters.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Params {
    pub threshold: f32,
    pub knee: f32,
    pub ratio: f32,
    pub attack: f32,
    pub release: f32,
}

/// The safety limiter (`loudness.js#LIMITER`): nothing below full scale.
pub const LIMITER: Params = Params {
    threshold: 0.0,
    knee: 0.0,
    ratio: 20.0,
    attack: 0.002,
    release: 0.06,
};

/// The bass lift's compressor for a lift of `amount` 0..1 (`loudness.js#bassComp`).
pub fn bass_params(amount: f32) -> Params {
    let amount = amount.clamp(0.0, 1.0);
    Params {
        threshold: -6.0 - amount * 14.0,
        knee: 30.0,
        ratio: 2.0 + amount * 4.0,
        attack: 0.012,
        release: 0.22,
    }
}

fn to_db(x: f32) -> f32 {
    20.0 * x.log10()
}

fn to_linear(db: f32) -> f32 {
    10f32.powf(0.05 * db)
}

/// The static curve: linear to the threshold, an exponential knee, then the ratio.
#[derive(Clone, Copy, Debug)]
pub struct Curve {
    threshold: f32,
    k: f32,
    knee_threshold: f32,
    knee_threshold_db: f32,
    knee_out_db: f32,
    slope: f32,
}

impl Curve {
    pub fn new(p: Params) -> Curve {
        let threshold = to_linear(p.threshold);
        let slope = 1.0 / p.ratio;
        // `KAtSlope`: the k whose knee ends on the ratio's slope.
        let x = to_linear(p.threshold + p.knee);
        let x2 = (f64::from(x) * 1.001) as f32;
        let (x_db, x2_db) = (p.threshold + p.knee, to_db(x2));
        let (mut lo, mut hi, mut k) = (0.1f32, 10_000f32, 5f32);
        for _ in 0..15 {
            let s = if x < threshold {
                1.0
            } else {
                (to_db(knee(x2, threshold, k)) - to_db(knee(x, threshold, k))) / (x2_db - x_db)
            };
            if s < slope {
                hi = k;
            } else {
                lo = k;
            }
            k = (lo * hi).sqrt();
        }
        let knee_threshold_db = p.threshold + p.knee;
        let knee_threshold = to_linear(knee_threshold_db);
        Curve {
            threshold,
            k,
            knee_threshold,
            knee_threshold_db,
            knee_out_db: to_db(knee(knee_threshold, threshold, k)),
            slope,
        }
    }

    /// What comes out for a level of `x` (linear).
    pub fn output(&self, x: f32) -> f32 {
        if x < self.knee_threshold {
            knee(x, self.threshold, self.k)
        } else {
            to_linear(self.knee_out_db + self.slope * (to_db(x) - self.knee_threshold_db))
        }
    }

    /// The automatic make-up, linear: exactly 1 for a threshold at full scale.
    pub fn makeup(&self) -> f32 {
        (1.0 / self.output(1.0)).powf(0.6)
    }
}

fn knee(x: f32, threshold: f32, k: f32) -> f32 {
    if x < threshold {
        return x;
    }
    threshold + (1.0 - (f64::from(-k * (x - threshold))).exp() as f32) / k
}

/// One stereo compressor.
pub struct Dynamics {
    sample_rate: f32,
    params: Params,
    curve: Curve,
    makeup: f32,
    /// The adaptive release's polynomial, in frames.
    poly: [f32; 5],
    ring: Box<[[f32; 2]; RING]>,
    write: usize,
    delay: usize,
    detector: f32,
    gain: f32,
    max_attack_db: f32,
    envelope: f32,
    target: f32,
    at: usize,
    /// How far into the path it is, 0..1: entering or leaving crosses a short
    /// fade, because the look-ahead moves the sound by 6 ms.
    wet: f32,
    on: bool,
    /// Frames before the ring holds sound (the fade starts after them).
    warm: usize,
    /// The lowest gain since [`Dynamics::take_lowest`]: what a meter shows.
    lowest: f32,
}

impl Dynamics {
    pub fn new(sample_rate: u32, params: Params) -> Dynamics {
        let sr = sample_rate.max(1) as f32;
        let mut d = Dynamics {
            sample_rate: sr,
            params,
            curve: Curve::new(params),
            makeup: 1.0,
            poly: [0.0; 5],
            ring: Box::new([[0.0; 2]; RING]),
            write: 0,
            delay: ((LOOKAHEAD_S * sr) as usize).clamp(1, RING - 1),
            detector: 1.0,
            gain: 1.0,
            max_attack_db: -1.0,
            envelope: 1.0,
            target: 1.0,
            at: 0,
            wet: 0.0,
            on: false,
            warm: 0,
            lowest: 1.0,
        };
        d.derive();
        d
    }

    fn derive(&mut self) {
        self.curve = Curve::new(self.params);
        self.makeup = self.curve.makeup();
        const Z: [f64; 4] = [0.09, 0.16, 0.42, 0.98];
        let mix = |c: [f64; 4]| (c[0] * Z[0] + c[1] * Z[1] + c[2] * Z[2] + c[3] * Z[3]) as f32;
        let frames = self.sample_rate * self.params.release;
        self.poly = [
            mix([
                0.999_999_999_999_999_8,
                1.843_221_968_432_392_3e-16,
                -1.937_339_435_167_642_3e-16,
                8.824_516_011_816_245e-18,
            ]),
            mix([
                -1.578_832_035_284_588_8,
                2.330_583_703_207_428_6,
                -0.914_119_420_484_042_9,
                0.162_367_752_561_203_2,
            ]),
            mix([
                0.533_414_286_910_642_4,
                -1.272_736_789_213_631,
                0.925_885_604_220_751_2,
                -0.186_563_101_917_762_26,
            ]),
            mix([
                0.087_834_631_382_072_34,
                -0.169_416_296_792_562_2,
                0.085_880_579_515_952_72,
                -0.004_298_914_105_462_83,
            ]),
            mix([
                -0.042_416_883_008_123_074,
                0.111_569_382_798_760_2,
                -0.097_646_763_252_658_72,
                0.028_494_263_462_021_576,
            ]),
        ]
        .map(|c| c * frames);
    }

    pub fn set(&mut self, params: Params) {
        if params != self.params {
            self.params = params;
            self.derive();
        }
    }

    /// In or out of the path. Both cross a fade ([`Dynamics::process`]).
    pub fn enable(&mut self, on: bool) {
        if on && !self.on && self.wet == 0.0 {
            self.clear();
            self.warm = self.delay;
        }
        self.on = on;
    }

    /// How late the sound comes out once this stage is in the path, in frames.
    pub fn delay(&self) -> usize {
        if self.on { self.delay } else { 0 }
    }

    /// Whether it still costs anything.
    pub fn active(&self) -> bool {
        self.on || self.wet > 0.0
    }

    /// Straight in, no fade: nothing has been heard yet.
    pub fn snap(&mut self) {
        self.wet = if self.on { 1.0 } else { 0.0 };
        self.warm = 0;
    }

    /// Forget the sound held and the reduction in force.
    pub fn clear(&mut self) {
        self.ring.fill([0.0; 2]);
        self.detector = 1.0;
        self.gain = 1.0;
        self.max_attack_db = -1.0;
        self.at = 0;
    }

    /// The lowest gain applied since the last call, make-up apart (1: it did
    /// nothing).
    pub fn take_lowest(&mut self) -> f32 {
        core::mem::replace(&mut self.lowest, 1.0)
    }

    /// The envelope's rate for the next 32 frames.
    fn update(&mut self) {
        self.target = self.detector.asin() / core::f32::consts::FRAC_PI_2;
        let releasing = self.target > self.gain;
        let mut diff = if self.target == 0.0 {
            if releasing { -1.0 } else { 1.0 }
        } else {
            to_db(self.gain / self.target)
        };
        if releasing {
            self.max_attack_db = -1.0;
            if !diff.is_finite() {
                diff = -1.0;
            }
            let x = 0.25 * (diff.clamp(-12.0, 0.0) + 12.0);
            let [a, b, c, d, e] = self.poly;
            let x2 = x * x;
            let frames = a + b * x + c * x2 + d * x2 * x + e * x2 * x2;
            self.envelope = to_linear(5.0 / frames);
        } else {
            if !diff.is_finite() {
                diff = 1.0;
            }
            if self.max_attack_db == -1.0 || self.max_attack_db < diff {
                self.max_attack_db = diff;
            }
            let x = 0.25 / self.max_attack_db.max(0.5);
            let frames = self.params.attack.max(0.001) * self.sample_rate;
            self.envelope = 1.0 - x.powf(1.0 / frames);
        }
    }

    /// Process `frames` stereo frames in place, through the entering/leaving fade.
    pub fn process(&mut self, buf: &mut [f32], frames: usize) {
        if !self.active() {
            return;
        }
        // The detector's slowest step (an attenuation under 2 dB counts as 2):
        // the common case, computed once.
        let detector_frames = DETECTOR_RELEASE_S * self.sample_rate;
        let idle_rate = to_linear(2.0 / detector_frames) - 1.0;
        let fade = 1.0 / (0.03 * self.sample_rate);
        let len = frames.min(buf.len() / 2) * 2;
        for frame in buf[..len].as_chunks_mut::<2>().0 {
            if self.at == 0 {
                self.update();
            }
            self.at = (self.at + 1) % DIVISION;
            let input = *frame;
            self.ring[self.write] = input;
            let read = (self.write + RING - self.delay) % RING;
            self.write = (self.write + 1) % RING;

            let level = input[0].abs().max(input[1].abs());
            if level <= self.curve.threshold {
                if self.detector < 1.0 {
                    self.detector = (self.detector + (1.0 - self.detector) * idle_rate).min(1.0);
                    if self.detector > 1.0 - 1e-6 {
                        self.detector = 1.0;
                    }
                }
            } else if level.is_finite() {
                let attenuation = if level <= 1e-4 {
                    1.0
                } else {
                    self.curve.output(level) / level
                };
                let rate = if attenuation > self.detector {
                    to_linear((-to_db(attenuation)).max(2.0) / detector_frames) - 1.0
                } else {
                    1.0
                };
                self.detector = (self.detector + (attenuation - self.detector) * rate).min(1.0);
            }

            if self.envelope < 1.0 {
                self.gain += (self.target - self.gain) * self.envelope;
            } else {
                self.gain = (self.gain * self.envelope).min(1.0);
            }
            let total = if self.gain == 1.0 {
                self.makeup
            } else {
                let g = warp(self.gain);
                self.lowest = self.lowest.min(g);
                self.makeup * g
            };
            let held = self.ring[read];
            let out = [held[0] * total, held[1] * total];

            let goal = if self.on { 1.0 } else { 0.0 };
            if self.warm > 0 {
                self.warm -= 1;
            } else if self.wet != goal {
                self.wet = if self.on {
                    (self.wet + fade).min(1.0)
                } else {
                    (self.wet - fade).max(0.0)
                };
            }
            *frame = if self.wet == 1.0 {
                out
            } else {
                [
                    input[0] + (out[0] - input[0]) * self.wet,
                    input[1] + (out[1] - input[1]) * self.wet,
                ]
            };
        }
    }
}

/// `sin(π/2 · g)`: the node's smoothing of the gain's corners.
fn warp(gain: f32) -> f32 {
    f64::from(core::f32::consts::FRAC_PI_2 * gain).sin() as f32
}
