//! The spectrum bars' levelling, for the canvas the bars are drawn on where
//! there is no WebGL2 (see lib/viz/scenes/bars.js for the drawing).
//!
//! WHAT A BAR SHOWS IS HOW FAR ITS BAND STANDS FROM ITS OWN RECENT PAST, not
//! how loud it is. The bands arrive in decibels, and there a finished master is
//! nearly flat: on a limited one a band spends its life within a few percent of
//! its mean, so « the band times a gain » drew every bar at the same height and
//! left it there. Reported 2026-12-22 (« beaucoup trop aplaties, plus assez de
//! mouvement »): the heights moved by 0.045 of the row on a crushed loop, and by
//! 0.052 on the same loop played 24 dB down. Three things carry the reading now:
//!
//!  1. A BASE per bar: half the slow mean of its zone (bass, mid, high — one
//!     mean over the whole row parks the bass at the bottom), half its OWN slow
//!     mean. It is per-channel energy normalisation (PCEN, Wang et al. 2017)
//!     taken half way: all the way whitens the spectrum and every bar looks
//!     alike; not at all leaves the tilt of the mix, which never moves.
//!  2. A SPREAD per zone: how far the bands usually stray from that base. The
//!     height is measured in it, so a compressed title moves as much as an open
//!     one. It has a floor: a held note does not have its noise amplified.
//!  3. THE LEVEL, AGAINST ITS OWN RECENT PEAK. A breakdown is still a row of
//!     small beads, but a title mastered (or uploaded) 24 dB lower is not one
//!     long breakdown. Under the noise floor the row goes to rest.
//!
//! Then a gamma for contrast, a fast attack and a slower release, and peaks that
//! fall slowly and faster the higher they are. All of it is in the output: a
//! renderer multiplies by the person's intensity and by nothing else.

use crate::util::MinMax;

pub const MAX_BARS: usize = 256;
/// The analyser's bands, at most.
pub const MAX_BANDS: usize = 256;
const CENTRES: [f64; 3] = [1.0 / 6.0, 0.5, 5.0 / 6.0];

/// How long a mean remembers, and a spread, in seconds: a bar or two.
const MEAN_TAU: f64 = 1.2;
const DEV_TAU: f64 = 1.6;
/// The share of a bar's base that is its own past rather than its zone's.
const OWN: f64 = 0.6;
/// Where a band at its base sits, and how many spreads fill the row.
const REST: f64 = 0.38;
const REACH: f64 = 2.8;
/// The least the denominator can be, in band units (1 = the analyser's range).
const DEV_FLOOR: f64 = 0.03;
const GAMMA: f64 = 1.15;
/// The recent peak of the level: quick to rise, slow to forget.
const REF_RISE: f64 = 0.3;
const REF_FALL: f64 = 12.0;
const REF_MIN: f64 = 0.05;
/// Under this level the row fades to rest (a gap, a run-out groove).
const GATE: f64 = 0.03;
/// Under this, in band units, a bar's band is empty: an empty band equals its
/// own past, and would otherwise stand at REST (a tone alone lit the whole row).
const EMPTY: f64 = 0.06;
/// What a passage far under the recent peak keeps.
const QUIET: f64 = 0.45;

#[inline]
fn approach(v: f64, target: f64, tau: f64, dt: f64) -> f64 {
    v + (target - v) * (1.0 - (-dt / tau.fmax(1e-4)).exp())
}

pub struct Bars {
    n: usize,
    input: Vec<f32>,
    grouped: Vec<f32>,
    /// `smooth` in the first MAX_BARS, `peaks` in the next.
    out: Vec<f32>,
    /// Each zone's slow mean and slow spread; each bar's own slow mean.
    mean: [f64; 3],
    dev: [f64; 3],
    own: Vec<f64>,
    /// Whether `own` has seen a frame since the count changed.
    seen: bool,
    level: f64,
    /// The recent peak of `level`.
    peak: f64,
}

impl Bars {
    pub fn new() -> Bars {
        Bars {
            n: 0,
            input: vec![0.0; MAX_BANDS],
            grouped: vec![0.0; MAX_BARS],
            out: vec![0.0; MAX_BARS * 2],
            mean: [0.15; 3],
            dev: [0.1; 3],
            own: vec![0.0; MAX_BARS],
            seen: false,
            level: 0.0,
            peak: REF_MIN,
        }
    }

    pub fn set_count(&mut self, n: usize) {
        let n = n.fmin(MAX_BARS);
        if n == self.n {
            return;
        }
        self.n = n;
        self.seen = false;
        self.grouped.iter_mut().for_each(|v| *v = 0.0);
        self.out.iter_mut().for_each(|v| *v = 0.0);
    }

    pub fn input_ptr(&mut self) -> *mut f32 {
        self.input.as_mut_ptr()
    }

    pub fn output_ptr(&self) -> *const f32 {
        self.out.as_ptr()
    }

    pub fn level(&self) -> f64 {
        self.level
    }

    /// A zone's value at `t`, interpolated between the zone centres so the three
    /// never show a seam.
    fn at(of: &[f64; 3], t: f64) -> f64 {
        if t <= CENTRES[0] {
            return of[0];
        }
        if t >= CENTRES[2] {
            return of[2];
        }
        let z = if t < CENTRES[1] { 0 } else { 1 };
        let f = (t - CENTRES[z]) / (CENTRES[z + 1] - CENTRES[z]);
        of[z] * (1.0 - f) + of[z + 1] * f
    }

    fn zone(i: usize, nf: f64) -> usize {
        let fi = i as f64;
        if fi < nf / 3.0 {
            0
        } else if fi < 2.0 * nf / 3.0 {
            1
        } else {
            2
        }
    }

    /// One update: the first `nbands` of the input are this frame's bands.
    pub fn update(&mut self, nbands: usize, level: f64, dt: f64) {
        let n = self.n;
        if n == 0 {
            return;
        }
        let nb = nbands.fmin(MAX_BANDS);
        // Group the bands into bars by the PEAK of each group (bars.js /
        // util.js#groupBands): a loud partial inside a group should show.
        let per = nb as f64 / n as f64;
        for i in 0..n {
            let a = (i as f64 * per).floor() as usize;
            let b = nb.fmin((a + 1).fmax(((i + 1) as f64 * per).floor() as usize));
            let mut m = 0f32;
            for &x in &self.input[a.fmin(nb)..b] {
                if x > m {
                    m = x;
                }
            }
            self.grouped[i] = m;
        }
        self.level = approach(self.level, level, 0.15, dt);

        let tau = if self.level > self.peak { REF_RISE } else { REF_FALL };
        self.peak = approach(self.peak, self.level, tau, dt).fmax(REF_MIN);

        let nf = n as f64;
        if !self.seen {
            for i in 0..n {
                self.own[i] = self.grouped[i] as f64;
            }
            self.seen = true;
        }
        let mut sum = [0f64; 3];
        let mut cnt = [0f64; 3];
        for i in 0..n {
            let g = self.grouped[i] as f64;
            self.own[i] = approach(self.own[i], g, MEAN_TAU, dt);
            let z = Self::zone(i, nf);
            sum[z] += g;
            cnt[z] += 1.0;
        }
        for z in 0..3 {
            let mean = if cnt[z] > 0.0 { sum[z] / cnt[z] } else { 0.0 };
            self.mean[z] = approach(self.mean[z], mean, MEAN_TAU, dt);
        }
        let mut stray = [0f64; 3];
        for i in 0..n {
            let base = Self::at(&self.mean, i as f64 / nf) * (1.0 - OWN) + self.own[i] * OWN;
            stray[Self::zone(i, nf)] += (self.grouped[i] as f64 - base).abs();
        }
        for z in 0..3 {
            let dev = if cnt[z] > 0.0 { stray[z] / cnt[z] } else { 0.0 };
            self.dev[z] = approach(self.dev[z], dev, DEV_TAU, dt);
        }
        // The level against its own recent peak: 1 at the peak, QUIET far under.
        let rel = (self.level / self.peak).fmin(1.0);
        let loud = (QUIET + (1.0 - QUIET) * rel * rel) * (self.level / GATE).fmin(1.0);

        let (smooth, peaks) = self.out.split_at_mut(MAX_BARS);
        for i in 0..n {
            let t = i as f64 / nf;
            let base = Self::at(&self.mean, t) * (1.0 - OWN) + self.own[i] * OWN;
            let span = Self::at(&self.dev, t) * REACH + DEV_FLOOR;
            let v = (REST + (self.grouped[i] as f64 - base) / span).fmax(0.0).fmin(1.0);
            let there = ((self.grouped[i] as f64).fmax(self.own[i]) / EMPTY).fmin(1.0);
            let v = v.powf(GAMMA) * loud * there;
            let s = smooth[i] as f64;
            let s = if v > s { approach(s, v, 0.035, dt) } else { approach(s, v, 0.16, dt) };
            smooth[i] = s as f32;
            let s = smooth[i] as f64;
            let p = peaks[i] as f64;
            peaks[i] = if s > p { smooth[i] } else { s.fmax(p - dt * (0.22 + p * 0.35)) as f32 };
        }
    }
}

impl Default for Bars {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const DT: f64 = 512.0 / 48000.0;
    const N: usize = 24;

    /// Twelve seconds of a four-to-the-floor pattern as the analyser would hand
    /// it: a tilted spectrum, a kick, hats off the beat. `depth` is how far the
    /// bands move (a limiter shrinks it), `gain` where they sit (the master).
    fn play(depth: f64, gain: f64, level: f64) -> Vec<Vec<f32>> {
        let mut bars = Bars::new();
        bars.set_count(N);
        let mut rows = Vec::new();
        for f in 0..1125 {
            let t = f as f64 * DT;
            let beat = (t % 0.5) / 0.5;
            let hat = ((t + 0.25) % 0.5) / 0.5;
            for b in 0..120 {
                let x = b as f64 / 119.0;
                let tilt = 0.6 - 0.25 * x;
                let kick = (-beat * 5.0).exp() * (1.0 - x).powi(3);
                let hats = (-hat * 9.0).exp() * x * x;
                let own = 0.4 * (t * (1.0 + 3.0 * x) + b as f64).sin();
                let v = gain * (tilt + depth * (kick + hats + own - 0.4));
                unsafe { *bars.input_ptr().add(b) = v.fmax(0.0).fmin(1.0) as f32 };
            }
            bars.update(120, level, DT);
            if t > 4.0 {
                rows.push(unsafe { core::slice::from_raw_parts(bars.output_ptr(), N) }.to_vec());
            }
        }
        rows
    }

    /// How much a bar moves over time, on average: the standard deviation of its
    /// height, in rows.
    fn movement(rows: &[Vec<f32>]) -> f64 {
        let k = rows.len() as f64;
        (0..N)
            .map(|i| {
                let mean = rows.iter().map(|r| r[i] as f64).sum::<f64>() / k;
                (rows.iter().map(|r| (r[i] as f64 - mean).powi(2)).sum::<f64>() / k).sqrt()
            })
            .sum::<f64>()
            / N as f64
    }

    #[test]
    fn a_crushed_title_moves_like_an_open_one() {
        let open = movement(&play(0.30, 1.0, 0.45));
        let crushed = movement(&play(0.08, 1.0, 0.6));
        eprintln!("movement: open {open:.3}, crushed {crushed:.3}");
        assert!(crushed > 0.6 * open, "crushed {crushed:.3} against {open:.3}");
    }

    #[test]
    fn a_quiet_title_moves_like_a_loud_one() {
        let loud = movement(&play(0.2, 1.0, 0.5));
        let quiet = movement(&play(0.2, 0.55, 0.1));
        eprintln!("movement: loud {loud:.3}, quiet {quiet:.3}");
        assert!(quiet > 0.7 * loud, "quiet {quiet:.3} against {loud:.3}");
    }

    #[test]
    fn silence_is_a_row_at_rest_and_nothing_leaves_the_row() {
        let rows = play(0.2, 0.0, 0.0);
        assert!(rows.iter().flatten().all(|&v| v < 1e-3));
        assert!(play(0.6, 1.0, 1.0).iter().flatten().all(|&v| (0.0..=1.0).contains(&v)));
    }

    #[test]
    fn a_band_with_nothing_in_it_stays_down() {
        let mut bars = Bars::new();
        bars.set_count(N);
        for _ in 0..400 {
            for b in 0..120 {
                unsafe { *bars.input_ptr().add(b) = if b >= 100 { 0.6 } else { 0.0 } };
            }
            bars.update(120, 0.4, DT);
        }
        let row = unsafe { core::slice::from_raw_parts(bars.output_ptr(), N) };
        assert!(row[..18].iter().all(|&v| v < 1e-3), "{row:?}");
        assert!(row[21] > 0.2, "{row:?}");
    }

    #[test]
    fn a_breakdown_is_lower_than_the_drop_before_it() {
        let mut bars = Bars::new();
        bars.set_count(N);
        let mut mean = |level: f64, secs: f64| {
            let mut sum = 0.0;
            let mut k = 0.0;
            for f in 0..(secs / DT) as usize {
                for b in 0..120 {
                    let v = level * (1.0 + 0.3 * ((f * (b % 7 + 1)) as f64 * 0.11).sin());
                    unsafe { *bars.input_ptr().add(b) = v as f32 };
                }
                bars.update(120, level, DT);
                if f as f64 * DT > secs / 2.0 {
                    let row = unsafe { core::slice::from_raw_parts(bars.output_ptr(), N) };
                    sum += row.iter().map(|&v| v as f64).sum::<f64>() / N as f64;
                    k += 1.0;
                }
            }
            sum / k
        };
        let drop = mean(0.6, 6.0);
        let down = mean(0.25, 3.0);
        assert!(down < 0.75 * drop, "the breakdown is {down:.3}, the drop {drop:.3}");
    }
}
