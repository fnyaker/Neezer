//! Will the limiter work? Computed from the settings, never by playing the
//! title through the chain: `webapp/src/lib/audio/forecast.js` line for line,
//! held to the same numbers by `webapp/test/vectors/forecast.json`. The
//! derivation is in `docs/agents/playback.md` (« La prévision de saturation »).

use core::f64::consts::PI;
use std::sync::OnceLock;

use crate::dsp::{Normalization, Settings, gain_db};
use crate::dynamics::{Curve, bass_params};
use crate::tone::{Coefs, EQ_FREQS};

/// The third octaves, and the average power density of recorded music at each,
/// in dB (Pestana et al., AES 135, 2013, fig. 1).
const THIRDS: [f64; 31] = [
    20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0, 315.0, 400.0,
    500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0,
    8000.0, 10000.0, 12500.0, 16000.0, 20000.0,
];
const DENSITY: [f64; 31] = [
    -59.0, -57.5, -55.0, -46.0, -40.0, -34.0, -32.5, -33.0, -34.5, -36.0, -37.0, -38.5, -41.0,
    -43.0, -44.5, -45.5, -47.5, -49.5, -51.0, -53.0, -55.0, -56.5, -58.0, -60.5, -64.0, -65.5,
    -68.5, -72.0, -76.0, -85.0, -95.0,
];
const PER_OCTAVE: f64 = 24.0;
/// ⌊24·log2(1000)⌋ + 1: 20 Hz to 20 kHz.
const POINTS: usize = 240;
const RMS_UNDER_LUFS_DB: f64 = 2.3;
const LUFS_OVER_GAIN_DB: f64 = 0.4;
const UNKNOWN_LUFS: f64 = -9.0;
/// Below this, nothing is heard and the lamp stays off.
pub const HEARD_DB: f64 = 0.1;

fn db(x: f64) -> f64 {
    20.0 * x.log10()
}

fn point(i: usize) -> f64 {
    20.0 * 2f64.powf(i as f64 / PER_OCTAVE)
}

/// What the grid is weighed with: each point's share of the energy, and the
/// highest peak of a noise with that spectrum over its r.m.s., in dB.
pub struct Forecaster {
    share: Vec<f64>,
    noise_crest_db: f64,
}

/// What the settings and the title are, at the moment asked.
#[derive(Clone, Copy, Debug)]
pub struct Ask {
    /// The bands in dB (zeros when the equalizer is off).
    pub bands: [f64; 10],
    /// The bass lift's shelf, in dB (0..12).
    pub bass_db: f64,
    /// Everything multiplied in before the tone, in dB.
    pub gain_db: f64,
    /// The title's GAIN, when somebody measured it.
    pub loudness: Option<f64>,
    /// What the balance adds at most ([`pan_peak_db`]).
    pub pan_db: f64,
    pub sample_rate: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Risk {
    None,
    Possible,
    Sure,
}

impl Risk {
    pub fn as_str(self) -> &'static str {
        match self {
            Risk::None => "none",
            Risk::Possible => "possible",
            Risk::Sure => "sure",
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Forecast {
    /// The combined curve's highest point.
    pub top: f64,
    /// The rise of the average title's r.m.s.
    pub energy: f64,
    /// The forecast rise of the peak.
    pub lift: f64,
    /// The peak that would reach the limiter, dBFS: the forecast…
    pub high: f64,
    /// …and the energy alone.
    pub low: f64,
    /// What « Gain automatique » adds: ≤ 0.
    pub gain: f64,
    pub risk: Risk,
}

impl Default for Forecaster {
    fn default() -> Self {
        Self::new()
    }
}

impl Forecaster {
    pub fn new() -> Forecaster {
        let mut share: Vec<f64> = (0..POINTS)
            .map(|n| {
                let f = point(n);
                let i = THIRDS
                    .iter()
                    .position(|x| *x >= f)
                    .unwrap_or(THIRDS.len() - 1)
                    .max(1);
                let at = (f / THIRDS[i - 1]).ln() / (THIRDS[i] / THIRDS[i - 1]).ln();
                f * 10f64.powf((DENSITY[i - 1] + (DENSITY[i] - DENSITY[i - 1]) * at) / 10.0)
            })
            .collect();
        let sum: f64 = share.iter().sum();
        share.iter_mut().for_each(|v| *v /= sum);
        let rms = share
            .iter()
            .enumerate()
            .map(|(i, s)| s * point(i).powi(2))
            .sum::<f64>()
            .sqrt();
        Forecaster {
            share,
            noise_crest_db: 10.0 * (2.0 * (2.0 * rms * 240.0).ln()).log10(),
        }
    }

    /// The combined curve |H| on the grid.
    fn curve(&self, ask: &Ask) -> Vec<f64> {
        let sr = ask.sample_rate;
        let sections: Vec<Coefs> = (0..EQ_FREQS.len())
            .map(|i| Coefs::band(sr, EQ_FREQS[i], ask.bands[i]))
            .chain([Coefs::shelf(sr, ask.bass_db)])
            .filter(|c| *c != Coefs::UNIT)
            .collect();
        (0..POINTS)
            .map(|i| {
                let w = 2.0 * PI * point(i) / sr;
                if w >= PI {
                    return 1.0;
                }
                sections.iter().map(|c| c.power(w)).product::<f64>().sqrt()
            })
            .collect()
    }

    /// How many dB a noise's peak is over the title's, both over their r.m.s.
    fn noisier(&self, crest_db: f64) -> f64 {
        (self.noise_crest_db - crest_db).max(0.0)
    }

    /// `(top, energy, lift)` of a curve, in dB, for a title `noisier_db` denser
    /// than a noise.
    fn lift(&self, u: &[f64], noisier_db: f64) -> (f64, f64, f64) {
        let top = u.iter().fold(0.0f64, |m, v| m.max(*v));
        let power: f64 = u.iter().zip(&self.share).map(|(u, s)| s * u * u).sum();
        let k = 10f64.powf(noisier_db / 20.0);
        let at = |t: f64| {
            let e: f64 = u
                .iter()
                .zip(&self.share)
                .filter(|(u, _)| **u > t)
                .map(|(u, s)| s * (u - t).powi(2))
                .sum();
            t + k * e.sqrt()
        };
        let (mut lo, mut hi) = (0.0, top);
        for _ in 0..60 {
            let (a, b) = (lo + (hi - lo) / 3.0, hi - (hi - lo) / 3.0);
            if at(a) <= at(b) {
                hi = b;
            } else {
                lo = a;
            }
        }
        (
            db(top),
            10.0 * power.log10(),
            db(at(lo).min(at(hi)).min(top)),
        )
    }

    pub fn forecast(&self, ask: &Ask) -> Forecast {
        let crest = crest_db(ask.loudness);
        let (top, energy, lift) = self.lift(&self.curve(ask), self.noisier(crest));
        self.judge(ask, crest, top, energy, lift)
    }

    fn judge(&self, ask: &Ask, crest: f64, top: f64, energy: f64, lift: f64) -> Forecast {
        let amount = (ask.bass_db / 12.0).clamp(0.0, 1.0);
        let comp = (amount > 0.001).then(|| Curve::new(bass_params(amount as f32)));
        let through = |peak: f64| match &comp {
            None => peak + ask.pan_db,
            Some(c) => {
                let held = peak - (crest - 3.0);
                let out = db(f64::from(c.output(10f64.powf(held / 20.0) as f32)));
                peak + (out - held) + db(f64::from(c.makeup())) + ask.pan_db
            }
        };
        let high = through(ask.gain_db + lift);
        let low = through(ask.gain_db + energy);
        let mut room = -ask.pan_db;
        if comp.is_some() {
            let (mut a, mut b) = (-80.0, 40.0);
            for _ in 0..50 {
                let m = (a + b) / 2.0;
                if through(m) > 0.0 {
                    b = m;
                } else {
                    a = m;
                }
            }
            room = a;
        }
        Forecast {
            top,
            energy,
            lift,
            high,
            low,
            gain: -(ask.gain_db + lift - room).max(0.0),
            risk: if low > HEARD_DB {
                Risk::Sure
            } else if high > HEARD_DB {
                Risk::Possible
            } else {
                Risk::None
            },
        }
    }
}

/// The peak of a finished master (0 dBFS) over its r.m.s., from its loudness.
fn crest_db(loudness: Option<f64>) -> f64 {
    let lufs = loudness
        .filter(|v| v.is_finite())
        .map_or(UNKNOWN_LUFS, |v| v + LUFS_OVER_GAIN_DB);
    (RMS_UNDER_LUFS_DB - lufs).max(3.0)
}

/// The most a balance can add: the panner folds one side into the other.
pub fn pan_peak_db(mono: bool, balance: f64) -> f64 {
    let b = balance.clamp(-1.0, 1.0).abs();
    if mono || b < crate::dsp::CENTRE_EPS {
        return 0.0;
    }
    db(1.0 + ((1.0 - b) * PI / 2.0).cos())
}

/// The one forecaster of the process: its grid is worked out once.
fn shared() -> &'static Forecaster {
    static SHARED: OnceLock<Forecaster> = OnceLock::new();
    SHARED.get_or_init(Forecaster::new)
}

/// What the settings ask, for a title of this loudness.
fn ask(settings: &Settings, loudness: Option<f64>, gain_db: f64) -> Ask {
    Ask {
        bands: std::array::from_fn(|band| settings.eq(band)),
        bass_db: settings.bass(),
        gain_db,
        loudness,
        pan_db: pan_peak_db(settings.mono(), settings.balance()),
        // The page's own (`graph.js#soundForecast`): the forecast is the
        // settings', not the device's.
        sample_rate: 48_000.0,
    }
}

fn normalized(loudness: Option<f64>, level: Normalization) -> f64 {
    gain_db(loudness.map(|v| v as f32), level)
}

/// The forecast for the title playing, at the volume and with the gain in force.
pub(crate) fn of_settings(settings: &Settings, loudness: Option<f32>, volume: f32) -> Forecast {
    let l = loudness.map(f64::from);
    let gain = normalized(l, settings.normalization())
        + settings.preamp_db(loudness)
        + db(f64::from(volume).max(1e-5));
    shared().forecast(&ask(settings, l, gain))
}

/// « Gain automatique », as a table over the loudness of a title: the callback
/// looks its voices up instead of computing anything.
pub(crate) const AUTO_POINTS: usize = 337;
const AUTO_FROM: f64 = -40.0;
const AUTO_STEP: f64 = 0.125;
/// The lift between "no denser than a noise" and the densest title there is
/// (a crest of 3 dB). It bends where it meets the top of the curve: with eight
/// points and half-dB steps the table was 0.11 dB short there, as much as
/// [`HEARD_DB`]; with these the test below measures what is left.
const LIFTS: usize = 32;

/// The gain at each loudness of the table, then for a title nobody measured.
pub(crate) fn auto_gains(settings: &Settings) -> [f64; AUTO_POINTS + 1] {
    let f = shared();
    let base = ask(settings, None, 0.0);
    let u = f.curve(&base);
    let span = f.noisier(3.0);
    let lifts: [f64; LIFTS] =
        std::array::from_fn(|i| f.lift(&u, span * i as f64 / (LIFTS - 1) as f64).2);
    std::array::from_fn(|i| {
        let loudness = (i < AUTO_POINTS).then_some(AUTO_FROM + AUTO_STEP * i as f64);
        let crest = crest_db(loudness);
        let at = f.noisier(crest) / span * (LIFTS - 1) as f64;
        let n = (at as usize).min(LIFTS - 2);
        let lift = lifts[n] + (lifts[n + 1] - lifts[n]) * (at - n as f64);
        let ask = Ask {
            gain_db: normalized(loudness, settings.normalization()),
            loudness,
            ..base
        };
        f.judge(&ask, crest, 0.0, 0.0, lift).gain
    })
}

/// Where a loudness falls in the table: `(index, share of the next one)`.
pub(crate) fn auto_at(loudness: Option<f32>) -> (usize, f64) {
    match loudness.map(f64::from).filter(|v| v.is_finite()) {
        None => (AUTO_POINTS, 0.0),
        Some(v) => {
            let at = ((v - AUTO_FROM) / AUTO_STEP).clamp(0.0, (AUTO_POINTS - 1) as f64);
            let n = (at as usize).min(AUTO_POINTS - 2);
            (n, at - n as f64)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The callback's table says what the formula says, whatever the title.
    #[test]
    fn the_automatic_gain_is_the_forecasts_at_every_loudness() {
        let mut worst = 0f64;
        for (eq, bass, level, balance) in [
            ([0.0; 10], 0.0, Normalization::High, 0.0),
            (
                [6.0, 5.0, 4.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
                0.0,
                Normalization::Off,
                0.0,
            ),
            ([0.0; 10], 9.0, Normalization::Medium, 0.4),
            (
                [-3.0, 0.0, 4.0, 0.0, 9.0, 0.0, -6.0, 0.0, 0.0, 12.0],
                6.0,
                Normalization::LowMedium,
                0.0,
            ),
        ] {
            let settings = Settings::new();
            for (band, db) in eq.iter().enumerate() {
                settings.set_eq(band, *db);
            }
            settings.set_bass(bass);
            settings.set_normalization(level);
            settings.set_balance(balance);
            settings.set_preamp(3.0, true);
            for n in 0..=430 {
                let loudness = (n < 430).then(|| -41.0 + 0.1 * n as f32);
                let l = loudness.map(f64::from);
                let want = shared()
                    .forecast(&ask(&settings, l, normalized(l, level)))
                    .gain;
                worst = worst.max((settings.preamp_db(loudness) - want).abs());
                // With it in, nothing is left to announce.
                let left = of_settings(&settings, loudness, 1.0);
                assert_eq!(left.risk, Risk::None, "{loudness:?} {bass} {left:?}");
            }
        }
        let settings = Settings::new();
        let t = std::time::Instant::now();
        for n in 0..100 {
            settings.set_bass(n as f32 / 10.0);
            settings.set_preamp(0.0, true);
        }
        println!(
            "MEASURE one change of a setting: {:?} (debug)",
            t.elapsed() / 100
        );
        println!("MEASURE the table is within {worst:.4} dB of the formula");
        assert!(worst < 0.05, "{worst}");
    }
}
