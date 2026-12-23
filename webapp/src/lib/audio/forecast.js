// Will the limiter work? Computed from the settings, never by playing the title
// through the chain. The same arithmetic is `nz-audio/src/forecast.rs`, held to
// the same numbers by `test/vectors/forecast.json`; the derivation is in
// `docs/agents/playback.md` (« La prévision de saturation »).
//
// 1. H(f): the product of every filter in the path (ten bands, the shelf) at the
//    output's own rate, on a grid of 24 points per octave. The COMBINED curve:
//    two neighbouring bands at +6 dB make one bump of +8, not +12.
// 2. S(f): where music has its energy (the published average).
// 3. The lift: how much higher the PEAK gets. A signal whose curve is u = |H|
//    keeps its own waveform for a part t, whose peak is t; what is above t comes
//    back as something close to a noise of energy ∑S(u-t)², whose highest peak
//    over a title is K times its r.m.s. The least t + k·‖(u-t)₊‖ over t is the
//    forecast, with k = (peak of a noise) / (peak of the title), both over their
//    r.m.s. It is a norm: never under the energy's own lift, never over the
//    curve's top, 0 for a flat curve, and one band raised by x dB raises it by
//    x at most.
import { BASS_HZ, EQ_FREQS, EQ_Q, bassComp } from "./loudness.js";

/** The average spectrum of recorded music, power density in dB, at the third
 *  octaves (Pestana, Ma, Reiss, Barbosa & Black, « Spectral characteristics of
 *  popular commercial recordings 1950-2010 », AES 135, 2013, fig. 1). */
const THIRDS = [20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400, 500, 630, 800, 1000, 1250, 1600, 2000,
  2500, 3150, 4000, 5000, 6300, 8000, 10000, 12500, 16000, 20000];
const DENSITY = [-59, -57.5, -55, -46, -40, -34, -32.5, -33, -34.5, -36, -37, -38.5, -41, -43, -44.5, -45.5, -47.5,
  -49.5, -51, -53, -55, -56.5, -58, -60.5, -64, -65.5, -68.5, -72, -76, -85, -95];

const PER_OCTAVE = 24;
/** Grid: 20 Hz to 20 kHz, 24 points an octave. */
export const GRID = Array.from({ length: Math.floor(PER_OCTAVE * Math.log2(1000)) + 1 }, (_, i) => 20 * 2 ** (i / PER_OCTAVE));

/** Each point's share of the energy; they add up to 1. */
export const SHARE = (() => {
  const raw = GRID.map((f) => {
    let i = THIRDS.findIndex((x) => x >= f);
    if (i < 1) i = i === 0 ? 1 : THIRDS.length - 1;
    const at = Math.log(f / THIRDS[i - 1]) / Math.log(THIRDS[i] / THIRDS[i - 1]);
    // Density per hertz times a width proportional to f.
    return f * 10 ** ((DENSITY[i - 1] + (DENSITY[i] - DENSITY[i - 1]) * at) / 10);
  });
  const sum = raw.reduce((a, b) => a + b, 0);
  return raw.map((v) => v / sum);
})();

/** The highest peak of a noise with this spectrum over its r.m.s., for a title of
 *  four minutes, in dB: Rice's rate of crossings, then the expected maximum of
 *  that many tries, √(2 ln(2 f T)). */
export const NOISE_CREST_DB = (() => {
  const rms = Math.sqrt(GRID.reduce((a, f, i) => a + SHARE[i] * f * f, 0));
  return 10 * Math.log10(2 * Math.log(2 * rms * 240));
})();

/** r.m.s. of one channel under the title's LUFS: BS.1770's −0.691, its two
 *  channels summed (+3.01), its K curve over the average spectrum (−0.07). */
export const RMS_UNDER_LUFS_DB = 2.3;
/** Deezer's GAIN is the title's loudness less 0.4 dB (−18 − (−18.4)). */
const LUFS_OVER_GAIN_DB = 0.4;
/** A title nobody measured: today's median master. */
const UNKNOWN_LUFS = -9;
/** Below this, nothing is heard and the lamp stays off. */
export const HEARD_DB = 0.1;

const db = (x) => 20 * Math.log10(x);

/** `|H|²` of a second-order section at `w` radians a sample. */
function power(b0, b1, b2, a0, a1, a2, w) {
  const c1 = Math.cos(w), s1 = Math.sin(w), c2 = Math.cos(2 * w), s2 = Math.sin(2 * w);
  const nr = b0 + b1 * c1 + b2 * c2, ni = b1 * s1 + b2 * s2;
  const dr = a0 + a1 * c1 + a2 * c2, di = a1 * s1 + a2 * s2;
  return (nr * nr + ni * ni) / (dr * dr + di * di);
}

/** The combined curve |H| on the grid (linear). `bassDb` is the shelf's gain. */
export function curve(bands, bassDb = 0, sampleRate = 48000) {
  const u = new Float64Array(GRID.length).fill(1);
  const through = (b0, b1, b2, a0, a1, a2) => {
    for (let i = 0; i < u.length; i++) {
      const w = (2 * Math.PI * GRID[i]) / sampleRate;
      if (w < Math.PI) u[i] *= power(b0, b1, b2, a0, a1, a2, w);
    }
  };
  EQ_FREQS.forEach((hz, i) => {
    const g = Number(bands?.[i]) || 0;
    if (!g || hz >= sampleRate / 2) return;
    const a = 10 ** (g / 40), w = (2 * Math.PI * hz) / sampleRate, c = -2 * Math.cos(w);
    const alpha = Math.sin(w) / (2 * EQ_Q);
    through(1 + alpha * a, c, 1 - alpha * a, 1 + alpha / a, c, 1 - alpha / a);
  });
  if (bassDb) {
    const a = 10 ** (bassDb / 40), w = (2 * Math.PI * BASS_HZ) / sampleRate, c = Math.cos(w);
    const k = 2 * Math.sqrt(a) * (Math.sin(w) / 2) * Math.SQRT2, p = a + 1, m = a - 1;
    through(a * (p - m * c + k), 2 * a * (m - p * c), a * (p - m * c - k), p + m * c + k, -2 * (m + p * c), p + m * c - k);
  }
  for (let i = 0; i < u.length; i++) u[i] = Math.sqrt(u[i]);
  return u;
}

/** What a curve does, in dB: `top` (its highest point), `energy` (the r.m.s. of
 *  the average title through it), `lift` (the forecast rise of the peak of a
 *  title whose peak is `crestDb` over its r.m.s.). `share`: where the title has
 *  its energy, the average one unless someone measured it. */
export function lift(u, crestDb, share = SHARE) {
  let top = 0, power = 0;
  for (let i = 0; i < u.length; i++) {
    if (u[i] > top) top = u[i];
    power += share[i] * u[i] * u[i];
  }
  const k = 10 ** (Math.max(0, NOISE_CREST_DB - crestDb) / 20);
  const at = (t) => {
    let e = 0;
    for (let i = 0; i < u.length; i++) if (u[i] > t) e += share[i] * (u[i] - t) ** 2;
    return t + k * Math.sqrt(e);
  };
  // Convex in t: thirds.
  let lo = 0, hi = top;
  for (let i = 0; i < 60; i++) {
    const a = lo + (hi - lo) / 3, b = hi - (hi - lo) / 3;
    if (at(a) <= at(b)) hi = b;
    else lo = a;
  }
  return { top: db(top), energy: 10 * Math.log10(power), lift: db(Math.min(at(lo), at(hi), top)) };
}

/** The compressor's static curve (Chromium's exponential knee), in dB. */
export function compCurve(p) {
  const lin = (x) => 10 ** (x / 20);
  const th = lin(p.threshold);
  const knee = (x, k) => (x < th ? x : th + (1 - Math.exp(-k * (x - th))) / k);
  const x = lin(p.threshold + p.knee), x2 = x * 1.001;
  let lo = 0.1, hi = 10000, k = 5;
  for (let i = 0; i < 15; i++) {
    const s = x < th ? 1 : (db(knee(x2, k)) - db(knee(x, k))) / (db(x2) - db(x));
    if (s < 1 / p.ratio) hi = k;
    else lo = k;
    k = Math.sqrt(lo * hi);
  }
  const end = db(knee(x, k)), from = p.threshold + p.knee;
  const out = (l) => (l < from ? db(knee(lin(l), k)) : end + (l - from) / p.ratio);
  const makeup = -0.6 * out(0);
  return { out, makeup };
}

/**
 * The forecast for one title.
 *
 * `gainDb`: everything the chain multiplies by before the tone (normalisation,
 * volume, the « Gain » bar). `loudness`: the title's GAIN, null when unknown.
 * `panDb`: what the balance adds at most (`panPeakDb`).
 *
 * Answers the peak that would reach the limiter in dBFS, `high` (the forecast)
 * and `low` (the energy alone), the risk they say (`none`, `possible`, `sure`)
 * and `gain`, what « Gain automatique » would add: ≤ 0, and 0 when there is room.
 */
export function forecast({ bands, bass = 0, gainDb = 0, loudness = null, panDb = 0, sampleRate = 48000, bassMaxDb = 12 }) {
  const amount = Math.max(0, Math.min(1, Number(bass) || 0));
  const u = curve(bands, amount * bassMaxDb, sampleRate);
  const lufs = loudness == null || !Number.isFinite(Number(loudness)) ? UNKNOWN_LUFS : Number(loudness) + LUFS_OVER_GAIN_DB;
  // A finished master peaks at full scale (0 dBFS).
  const crest = Math.max(3, RMS_UNDER_LUFS_DB - lufs);
  const l = lift(u, crest);
  // The bass lift's compressor, at the level the title holds: a sine's 3 dB over
  // its r.m.s. Its attack lets the peaks through at that gain, plus the make-up.
  const comp = amount > 0.001 ? compCurve(bassComp(amount)) : null;
  const through = (peak) => {
    if (!comp) return peak + panDb;
    const held = peak - (crest - 3);
    return peak + (comp.out(held) - held) + comp.makeup + panDb;
  };
  const high = through(gainDb + l.lift);
  const low = through(gainDb + l.energy);
  // The input peak whose output is full scale: `through` never falls.
  let room = -panDb;
  if (comp) {
    let a = -80, b = 40;
    for (let i = 0; i < 50; i++) {
      const m = (a + b) / 2;
      if (through(m) > 0) b = m;
      else a = m;
    }
    room = a;
  }
  const gain = -Math.max(0, gainDb + l.lift - room);
  const risk = low > HEARD_DB ? "sure" : high > HEARD_DB ? "possible" : "none";
  return { ...l, high, low, gain: gain || 0, risk };
}

/** The most a balance can add: the panner folds one side into the other. */
export function panPeakDb(mono, balance) {
  const b = Math.max(-1, Math.min(1, Number(balance) || 0));
  if (mono || Math.abs(b) < 0.005) return 0;
  // W3C stereo panner, stereo input: L + R·cos(x·π/2) with x = 1 - |b|.
  return db(1 + Math.cos(((1 - Math.abs(b)) * Math.PI) / 2));
}
