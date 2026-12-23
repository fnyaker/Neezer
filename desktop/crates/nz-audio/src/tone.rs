//! The tone stage: ONE bank of second-order sections for the ten equalizer
//! bands and the bass lift's shelf.
//!
//! The formulas are the Audio EQ Cookbook's, which is what the Web Audio
//! BiquadFilterNode is specified as (`peaking` with Q, `lowshelf` with slope 1),
//! so a band is the same filter in the browser and here. A section at 0 dB is
//! the identity (its numerator equals its denominator): it is not in the path
//! and costs nothing. A shelf cannot be merged INTO a band: the product of two
//! second-order sections is of order four, so the shelf stays one section of
//! the bank, the eleventh at most.
//!
//! A gain that moves glides (τ 20 ms, `setTargetAtTime(…, 0.02)` on the web):
//! the coefficients are recomputed every 32 frames while it does.

use core::f64::consts::PI;

pub use nscore::dsp::{BASS_FREQ, EQ_FREQS, EQ_MAX_DB, EQ_MIN_DB, EQ_Q};

/// The bands, then the shelf.
pub const SECTIONS: usize = 11;
/// The glide's time constant, in seconds.
const GLIDE_S: f64 = 0.02;
/// Frames between two coefficient updates while a gain moves.
const STEP: usize = 32;

/// One section's coefficients, normalised (`a0` = 1).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Coefs {
    pub b: [f64; 3],
    pub a: [f64; 2],
}

impl Coefs {
    pub const UNIT: Coefs = Coefs {
        b: [1.0, 0.0, 0.0],
        a: [0.0, 0.0],
    };

    fn new(b: [f64; 3], a: [f64; 3]) -> Coefs {
        Coefs {
            b: b.map(|v| v / a[0]),
            a: [a[1] / a[0], a[2] / a[0]],
        }
    }

    /// A band: `peaking`, Q 1.1.
    pub fn band(sr: f64, hz: f64, db: f64) -> Coefs {
        if db == 0.0 || hz >= sr * 0.5 {
            return Coefs::UNIT;
        }
        let a = 10f64.powf(db / 40.0);
        let (s, c) = (2.0 * PI * hz / sr).sin_cos();
        let alpha = s / (2.0 * EQ_Q);
        Coefs::new(
            [1.0 + alpha * a, -2.0 * c, 1.0 - alpha * a],
            [1.0 + alpha / a, -2.0 * c, 1.0 - alpha / a],
        )
    }

    /// The bass lift: `lowshelf` at 120 Hz.
    pub fn shelf(sr: f64, db: f64) -> Coefs {
        if db == 0.0 {
            return Coefs::UNIT;
        }
        let a = 10f64.powf(db / 40.0);
        let (s, c) = (2.0 * PI * BASS_FREQ / sr).sin_cos();
        let k = 2.0 * a.sqrt() * (s / 2.0 * 2f64.sqrt());
        let (p, m) = (a + 1.0, a - 1.0);
        Coefs::new(
            [
                a * (p - m * c + k),
                2.0 * a * (m - p * c),
                a * (p - m * c - k),
            ],
            [p + m * c + k, -2.0 * (m + p * c), p + m * c - k],
        )
    }

    /// Section `index` of the bank at `db`.
    pub fn section(sr: f64, index: usize, db: f64) -> Coefs {
        match EQ_FREQS.get(index) {
            Some(hz) => Coefs::band(sr, *hz, db),
            None => Coefs::shelf(sr, db),
        }
    }

    /// The power response `|H|²` at `w` radians per sample.
    pub fn power(&self, w: f64) -> f64 {
        let (s1, c1) = w.sin_cos();
        let (s2, c2) = (2.0 * w).sin_cos();
        let [b0, b1, b2] = self.b;
        let [a1, a2] = self.a;
        let nr = b0 + b1 * c1 + b2 * c2;
        let ni = b1 * s1 + b2 * s2;
        let dr = 1.0 + a1 * c1 + a2 * c2;
        let di = a1 * s1 + a2 * s2;
        (nr * nr + ni * ni) / (dr * dr + di * di)
    }
}

#[derive(Clone, Copy)]
struct Section {
    coefs: Coefs,
    /// Transposed direct form II, f64: at 31 Hz the poles sit within 0.4% of
    /// the unit circle, where an f32 state audibly rounds.
    z: [[f64; 2]; 2],
    now: f64,
    goal: f64,
}

/// The bank, running.
pub(crate) struct Tone {
    sr: f64,
    sections: [Section; SECTIONS],
    /// The indices in the path, the first `used` of them.
    path: [usize; SECTIONS],
    used: usize,
    glide: f64,
}

impl Tone {
    pub(crate) fn new(sample_rate: u32) -> Tone {
        let sr = f64::from(sample_rate.max(1));
        Tone {
            sr,
            sections: [Section {
                coefs: Coefs::UNIT,
                z: [[0.0; 2]; 2],
                now: 0.0,
                goal: 0.0,
            }; SECTIONS],
            path: [0; SECTIONS],
            used: 0,
            glide: 1.0 - (-(STEP as f64) / (GLIDE_S * sr)).exp(),
        }
    }

    /// Where the ten bands and the shelf must go, in dB.
    pub(crate) fn aim(&mut self, eq: &[f64; 10], bass_db: f64) {
        for (index, section) in self.sections.iter_mut().enumerate() {
            section.goal = eq.get(index).copied().unwrap_or(bass_db);
        }
        self.relist();
    }

    /// Land on the goals at once: nothing has been heard yet.
    pub(crate) fn snap(&mut self) {
        for (index, section) in self.sections.iter_mut().enumerate() {
            section.now = section.goal;
            section.coefs = Coefs::section(self.sr, index, section.now);
        }
        self.relist();
    }

    /// How many sections the sound crosses.
    #[cfg(test)]
    pub(crate) fn sections(&self) -> usize {
        self.used
    }

    fn relist(&mut self) {
        self.used = 0;
        for (index, section) in self.sections.iter_mut().enumerate() {
            if section.now != 0.0 || section.goal != 0.0 {
                self.path[self.used] = index;
                self.used += 1;
            } else {
                section.z = [[0.0; 2]; 2];
            }
        }
    }

    /// One step of the glide; `true` when a section left the path.
    fn glide(&mut self) -> bool {
        let mut left = false;
        for &index in &self.path[..self.used] {
            let section = &mut self.sections[index];
            if section.now == section.goal {
                continue;
            }
            section.now += (section.goal - section.now) * self.glide;
            if (section.now - section.goal).abs() < 1e-3 {
                section.now = section.goal;
                left |= section.goal == 0.0;
            }
            section.coefs = Coefs::section(self.sr, index, section.now);
        }
        left
    }

    pub(crate) fn process(&mut self, buf: &mut [f32], frames: usize) {
        let frames = frames.min(buf.len() / 2);
        for chunk in buf[..frames * 2].chunks_mut(STEP * 2) {
            if self.used == 0 {
                return;
            }
            if self.glide() {
                self.relist();
            }
            for frame in chunk.as_chunks_mut::<2>().0 {
                let mut x = [f64::from(frame[0]), f64::from(frame[1])];
                for &index in &self.path[..self.used] {
                    let s = &mut self.sections[index];
                    let Coefs { b, a } = s.coefs;
                    for (c, x) in x.iter_mut().enumerate() {
                        let y = b[0] * *x + s.z[0][c];
                        s.z[0][c] = b[1] * *x - a[0] * y + s.z[1][c];
                        s.z[1][c] = b[2] * *x - a[1] * y;
                        *x = y;
                    }
                }
                *frame = [x[0] as f32, x[1] as f32];
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Every section is the browser's filter: nscore's own copy of the formulas
    /// (held against `getFrequencyResponse` there) and this one agree.
    #[test]
    fn a_section_is_the_web_audio_filter() {
        let sr = 48_000.0;
        for (index, hz) in EQ_FREQS.iter().enumerate() {
            for db in [-16.0, -3.0, 0.5, 16.0] {
                let mut old = nscore::dsp::Biquad::flat();
                old.peaking(sr, *hz, EQ_Q, db);
                for f in [20.0, 90.0, 400.0, 1_500.0, 9_000.0, 19_000.0] {
                    let new = Coefs::section(sr, index, db)
                        .power(2.0 * PI * f / sr)
                        .sqrt();
                    assert!((new - old.magnitude(sr, f)).abs() < 1e-9);
                }
            }
        }
        let mut old = nscore::dsp::Biquad::flat();
        old.lowshelf(sr, BASS_FREQ, 7.0);
        for f in [20.0, 120.0, 500.0, 5_000.0] {
            let new = Coefs::shelf(sr, 7.0).power(2.0 * PI * f / sr).sqrt();
            assert!((new - old.magnitude(sr, f)).abs() < 1e-9);
        }
    }

    /// A band put back to 0 dB leaves the path, and the sound is then the
    /// file's own samples again.
    #[test]
    fn a_band_at_zero_costs_nothing() {
        let mut tone = Tone::new(48_000);
        let mut eq = [0.0; 10];
        tone.aim(&eq, 0.0);
        assert_eq!(tone.sections(), 0);
        eq[4] = 6.0;
        tone.aim(&eq, 3.0);
        assert_eq!(tone.sections(), 2);
        let mut buf = vec![0.25f32; 48_000];
        tone.process(&mut buf, 24_000);
        tone.aim(&[0.0; 10], 0.0);
        tone.process(&mut buf, 24_000);
        assert_eq!(tone.sections(), 0, "the glide ended at 0 dB");
        let source: Vec<f32> = (0..2_000).map(|i| (i as f32 * 0.37).sin() * 0.9).collect();
        let mut buf = source.clone();
        tone.process(&mut buf, 1_000);
        assert_eq!(buf, source);
    }
}
