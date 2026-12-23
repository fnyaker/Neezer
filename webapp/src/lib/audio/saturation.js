// THE EQUALIZER'S METER: what the ten bands are doing to the signal, and how
// close the chain is to saturating.
//
// WHY ITS OWN TAP. The visualizer's analysers (graph.js) read the sound the
// listener HEARS, after the safety limiter — which is right for a picture and
// useless for a setting: the limiter has already pulled the peak back down, so
// a boosted band and a flat one can read alike, and nothing there can say how
// hard the limiter is working. So graph.js carries a second, on-demand
// AnalyserNode after the tone and the balance and BEFORE the limiter (`buildSaturationTap`). Its peak is what the settings
// produce; the limiter's own gain reduction is that peak minus the peak after
// it. Neither analyser moves, and the tap never carries sound anywhere: it is
// a read-only branch, so NOTHING here changes what is heard.
//
// THE BAND PLAN is one octave per EQ slider, centred on that slider's
// frequency: the boundaries are the geometric midpoints between neighbouring
// EQ_FREQS (31, 62, … 16 000 Hz), extrapolated by half an interval at each end.
// A log plan over 22 Hz..18 kHz — the visualizer's — would spread ten bars over
// the whole spectrum instead, putting the 31 Hz bar across two sliders and
// leaving the top slider measuring half of nothing. `readBands` still does the
// reading; satPre is a single 4096-point analyser, so the plan is built with
// that FFT size on both sides.
//
// THE RATE is the display's own (requestAnimationFrame): a meter read 25 times
// a second and glided in between is always late on a 120 Hz phone. A reading is
// 4096 samples and one 4096-point FFT, and nothing runs without a subscriber: no
// node, no buffer, no frame. The 85 ms window (fftSize 4096 at 48 kHz) keeps a
// transient in several readings, so none falls between two of them; what the eye
// then follows is shaped by `createBallistics`, in time and not in frames.
//
// THE LIMITER'S REDUCTION is the limiter's own (`DynamicsCompressorNode
// .reduction`), never the difference of two windows. It used to be: the peak
// before it minus the peak after it, and the node delays the sound by 6 ms, so a
// transient that had entered the first window and not yet the second read as a
// reduction. The needle moved with the limiter doing nothing.
//
// WHAT IT CANNOT SEE, stated rather than papered over:
//  - an AnalyserNode down-mixes its input to mono before measuring (Web Audio
//    spec, §1.8.5), so a hard anti-phase stereo peak reads
//    low. It is a sample peak, not a true peak: inter-sample overs are not
//    counted;
//  - the meter measures the processed path only. On the direct path nothing
//    goes through the graph (the equalizer is inactive there): `available` is
//    false with reason "direct", never a fabricated reading.
//
// THE CONTRACT (what the equalizer screen consumes — it is the only consumer):
//
//   readSaturation() -> Snapshot            // the latest reading, never throws
//   subscribeSaturation(fn) -> unsubscribe  // fn(snapshot) at every frame,
//                                           // current value at once, stops at
//                                           // the last unsubscribe
//
//   Snapshot = {
//     available: boolean,   // false: no processed sound to measure
//     measured: boolean,    // false until a first reading (updatedAt > 0)
//     peakDb: number,       // PRE-limiter sample peak, dBFS, floored at -96
//     headroomDb: number,   // -peakDb (dB below full scale; <0 when over)
//     reductionDb: number,  // limiter gain reduction, >= 0
//     bandsDb: number[10],  // per EQ band, dBFS, floored at -60, EQ order
//     bands: number[10],    // the same, mapped 0..1 over [-60, 0] dB
//     updatedAt: number,    // performance.now() of the reading, 0 before
//     reason?: "direct" | "idle"  // only when available is false
//   }
//
// `bandsDb[i]` is the level of the signal each EQ slider acts on, NOT the
// slider's gain: a flat EQ shows the track's own spectrum, and a +6 dB bass
// slider raises band 0. The snapshot is immutable (fresh arrays per reading),
// so a component may keep it.

import {
  EQ_FREQS,
  getSaturationTap,
  isDirect,
  requestSaturationTap,
  releaseSaturationTap,
} from "./graph.js";
import { buildBandPlan, readBands } from "./spectrum.js";

/** How many bands the meter reports: the EQ's own ten. */
export const BANDS = EQ_FREQS.length;

// The meter's display window. -60 dB is a conventional meter floor (quiet
// enough that a silent band reads empty, high enough that the bottom of the
// scale is still legible), and 0 dBFS is full scale.
export const BAND_FLOOR_DB = -60;
export const BAND_CEIL_DB = 0;
// An AnalyserNode's frequency data is NOT in dBFS: it is the Blackman-windowed
// FFT divided by fftSize, so a full-scale sine at a bin centre reads
// 20·log10(0.42 / 2) = -13.56 dB. (The visualizer's own CEIL_DB of -14 is that
// same fact, used as the top of its picture.) Shifting by it makes a band's dB
// the level of the sine that would fill its strongest bin, on the same scale as
// `peakDb`: an 80 Hz tone at -21.9 dBFS reads -21.9 dB in band 1, not -36.
// Broadband content reports its strongest component — what a per-band peak
// meter means — rather than a power sum, which would depend on bin width.
const ANALYSER_SINE_OFFSET_DB = 13.5556;
// A digital peak never really "is" -96 dB; this is the floor of the readout
// (and what silence reports, instead of -Infinity, so arithmetic works).
export const PEAK_FLOOR_DB = -96;

// With nothing to measure (direct path, no graph) the question is asked again
// four times a second, not at every frame.
const IDLE_MS = 250;

/** The EQ frequencies, re-exported so a meter labels itself from one import. */
export { EQ_FREQS };

// Band boundaries: the geometric midpoint between two neighbouring EQ
// frequencies, and half an interval past each end. For 31..16000 (octaves)
// this is 21.9 Hz .. 22.6 kHz, one octave per band.
export function bandEdges(freqs = EQ_FREQS) {
  const n = freqs.length;
  if (n < 2) return [freqs[0] / Math.SQRT2, freqs[0] * Math.SQRT2];
  const edges = new Array(n + 1);
  for (let i = 1; i < n; i++) edges[i] = Math.sqrt(freqs[i - 1] * freqs[i]);
  edges[0] = (freqs[0] * freqs[0]) / edges[1];
  edges[n] = (freqs[n - 1] * freqs[n - 1]) / edges[n - 1];
  return edges;
}

const round1 = (v) => Math.round(v * 10) / 10;
const round3 = (v) => Math.round(v * 1000) / 1000;
const nowMs = () =>
  typeof performance !== "undefined" && performance.now ? performance.now() : Date.now();

// `reduction` is a METER, not the gain: it falls at once and comes back at
// 325 ms (`kMeteringReleaseTimeConstant`), so a limiter that let go 13 dB ago
// still reads 1 dB a second later and the lamp would stay lit on nothing.
const REDUCTION_TAU = 0.325;
const REDUCTION_WINDOW = 0.05;

/** The limiter's gain NOW, out of its meter: what the reading must be held up by
 *  since it was last seen, that release taken back. `t` is the audio clock. */
export function createReduction() {
  let kept = []; // [audio time, meter], over the window
  let now = 0;
  return (meter, t) => {
    const last = kept[kept.length - 1];
    if (last && t === last[0]) return now; // nothing rendered since
    if (last && t < last[0]) kept = [];
    kept.push([t, meter]);
    while (kept.length > 2 && t - kept[1][0] >= REDUCTION_WINDOW) kept.shift();
    const [t0, m0] = kept[0];
    if (kept.length < 2) return now;
    const a = Math.exp(-(t - t0) / REDUCTION_TAU);
    const held = Math.min(meter, (meter - m0 * a) / (1 - a));
    // The meter and the clock are read a few render quanta apart at worst.
    now = held > 0.1 * m0 + 0.02 ? held : 0;
    return now;
  };
}

// The peak of a window, in dBFS.
function peakDb(wave) {
  let peak = 0;
  for (let i = 0; i < wave.length; i++) {
    const v = wave[i];
    const a = v < 0 ? -v : v;
    if (a > peak) peak = a;
  }
  if (!(peak > 0)) return PEAK_FLOOR_DB;
  const db = 20 * Math.log10(peak);
  return db < PEAK_FLOOR_DB ? PEAK_FLOOR_DB : db;
}

/**
 * A reading engine, allocated on first use and reused (no allocation per
 * frame). Exported so the measurement can be driven with fake analysers in the
 * unit tests; the app uses the one at the bottom of this file.
 */
export function createSaturationMeter() {
  const edges = bandEdges(EQ_FREQS);
  let plan = null;
  let rate = 0;
  let planFft = 0;
  let preWave = null; // the pre-limiter window (SAT_FFT samples)
  let freq = null; // the pre-limiter spectrum
  const bandsDb = new Float32Array(BANDS);
  const reduction = createReduction();
  const bands01 = new Float32Array(BANDS);

  function prepare(tap) {
    const pre = tap.pre;
    if (
      plan &&
      rate === tap.sampleRate &&
      planFft === pre.fftSize &&
      preWave.length === pre.fftSize &&
      freq.length === pre.frequencyBinCount
    )
      return;
    plan = buildBandPlan({
      bands: BANDS,
      sampleRate: tap.sampleRate,
      fftLo: pre.fftSize,
      fftHi: pre.fftSize,
      edges,
    });
    preWave = new Float32Array(pre.fftSize);
    freq = new Float32Array(pre.frequencyBinCount);
    rate = tap.sampleRate;
    planFft = pre.fftSize;
  }

  return {
    /**
     * One reading. `tap` is `{ pre, limiter, sampleRate }`: an AnalyserNode
     * before the limiter (anything with fftSize / frequencyBinCount / the two
     * getters will do), the limiter's node (null when it is out of the path), the
     * context's rate and its clock (`time`). Read-only.
     */
    measure(tap, now = nowMs()) {
      prepare(tap);
      const pre = tap.pre;
      pre.getFloatTimeDomainData(preWave);
      const prePeak = peakDb(preWave);

      pre.getFloatFrequencyData(freq);
      // readBands' window is shifted into analyser units, and the dB it writes
      // is shifted back below; 0..1 is already over the -60..0 dBFS display.
      readBands(
        plan,
        freq,
        freq,
        bandsDb,
        bands01,
        BAND_FLOOR_DB - ANALYSER_SINE_OFFSET_DB,
        BAND_CEIL_DB - ANALYSER_SINE_OFFSET_DB
      );

      const metered = Math.max(0, -(tap.limiter?.reduction || 0));
      const reductionDb = tap.time === undefined ? metered : reduction(metered, tap.time);
      const bandsDbOut = new Array(BANDS);
      const bandsOut = new Array(BANDS);
      for (let i = 0; i < BANDS; i++) {
        bandsDbOut[i] = round1(bandsDb[i] + ANALYSER_SINE_OFFSET_DB);
        bandsOut[i] = round3(bands01[i]);
      }
      return {
        available: true,
        measured: true,
        peakDb: round1(prePeak),
        headroomDb: round1(-prePeak),
        reductionDb: round1(reductionDb),
        bandsDb: bandsDbOut,
        bands: bandsOut,
        updatedAt: now,
      };
    },
  };
}

// --- what the eye follows ----------------------------------------------------
//
// A digital peak meter's ballistics (IEC 60268-18): up at once, down slowly, plus
// a mark that stays on the highest value for a second before it comes down. All of
// it in dB per SECOND, so 60, 90 and 144 Hz draw the same movement.
const FALL_DB_S = 40;
const HOLD_MS = 1000;
const MARK_FALL_DB_S = 20 / 1.7; // the standard's own return: 20 dB in 1.7 s
const RANGE_DB = BAND_CEIL_DB - BAND_FLOOR_DB;

export function createBallistics(n = BANDS) {
  const level = new Float64Array(n);
  const mark = new Float64Array(n);
  const until = new Float64Array(n);
  let last = null;
  return {
    /** 0..1 over the meter's window: what the bar shows. */
    level,
    /** The same, for the peak mark. */
    mark,
    /** Feed a reading (0..1 per band, null for silence) at `now` ms. */
    step(bands, now) {
      const dt = last === null ? 0 : Math.max(0, Math.min(1, (now - last) / 1000));
      last = now;
      for (let i = 0; i < n; i++) {
        const v = Math.max(0, Math.min(1, +bands?.[i] || 0));
        level[i] = Math.max(v, level[i] - (FALL_DB_S / RANGE_DB) * dt);
        if (level[i] >= mark[i]) {
          mark[i] = level[i];
          until[i] = now + HOLD_MS;
        } else if (now > until[i]) {
          const s = Math.min(dt, (now - until[i]) / 1000);
          mark[i] = Math.max(level[i], mark[i] - (MARK_FALL_DB_S / RANGE_DB) * s);
        }
      }
    },
    /** Nothing left to move: the loop may stop. */
    get still() {
      for (let i = 0; i < n; i++) if (level[i] > 0 || mark[i] > 0) return false;
      return true;
    },
  };
}

// The limiter's lamp. Lit from the first tenth of a decibel (under it nothing is
// heard, and nothing was: the limiter is the identity up to full scale), held long
// enough to be seen, then let go; the fade is the style sheet's.
export const LAMP_DB = 0.1;
const LAMP_HOLD_MS = 250;
export function createLamp() {
  let at = -Infinity;
  return (reductionDb, now) => {
    if (reductionDb >= LAMP_DB) at = now;
    return now - at < LAMP_HOLD_MS;
  };
}

// --- the shared reading, and the loop that only exists for a subscriber ------

const meter = createSaturationMeter();
const entries = new Set();
let current = blank(true);
let lastReason = "";

function blank(available, reason) {
  const snap = {
    available,
    measured: false,
    peakDb: PEAK_FLOOR_DB,
    headroomDb: -PEAK_FLOOR_DB,
    reductionDb: 0,
    bandsDb: new Array(BANDS).fill(BAND_FLOOR_DB),
    bands: new Array(BANDS).fill(0),
    updatedAt: 0,
  };
  if (reason) snap.reason = reason;
  return snap;
}

function emit(snap) {
  for (const e of entries) {
    try {
      e.fn(snap);
    } catch {
      /* a broken subscriber must not stop the meter or the others */
    }
  }
}

function publish(snap) {
  current = snap;
  lastReason = "";
  emit(snap);
}

// An unavailable state is published once, not at every frame: a screen that
// is showing "direct" has nothing changing behind it.
function publishUnavailable(reason) {
  if (!current.available && lastReason === reason) return;
  current = blank(false, reason);
  lastReason = reason;
  emit(current);
}

// One pass: publishes, and answers whether there is a sound to follow.
function tick() {
  if (isDirect()) {
    publishUnavailable("direct");
    return false;
  }
  const tap = getSaturationTap();
  if (!tap) {
    publishUnavailable("idle");
    return false;
  }
  // Suspended (paused, or the page put it to sleep): the window holds its last
  // samples, so a reading would be a frozen one dressed as a live one. Keep the
  // last value; `updatedAt` ages, which is the honest signal.
  if (!tap.running) return false;
  try {
    publish(meter.measure(tap));
    return true;
  } catch {
    // A context torn down between the tap and the reads: say so next time.
    publishUnavailable("idle");
    return false;
  }
}

const frames = typeof requestAnimationFrame === "function";
let cancel = null;

function loop() {
  cancel = null;
  const live = tick();
  if (!entries.size) return;
  if (live && frames) {
    const id = requestAnimationFrame(loop);
    cancel = () => cancelAnimationFrame(id);
  } else {
    const id = setTimeout(loop, live ? 16 : IDLE_MS);
    cancel = () => clearTimeout(id);
  }
}

function stopLoop() {
  cancel?.();
  cancel = null;
}

/**
 * The latest reading. Never throws and never measures: it reports the last
 * tick, or why nothing can be measured right now. Call it from a subscriber,
 * or once for a diagnostic; `available === false` means ignore the numbers.
 * With no subscriber there is no tap (nothing is being measured), so on the
 * processed path this answers "idle" rather than inventing a value — the
 * screen's reading path is `subscribeSaturation`.
 */
export function readSaturation() {
  if (isDirect()) return blank(false, "direct");
  if (!getSaturationTap()) return blank(false, "idle");
  return current.available ? current : blank(true);
}

/**
 * Follow the meter at the display's rate. `fn` is called once immediately with the current
 * value, then on every reading. The frame loop, the analyser and the buffers exist
 * only while at least one subscriber does; the returned function is idempotent.
 */
export function subscribeSaturation(fn) {
  if (typeof fn !== "function") return () => {};
  const entry = { fn };
  entries.add(entry);
  if (entries.size === 1) {
    requestSaturationTap();
    loop(); // the first reading is there when the screen mounts
  }
  try {
    fn(readSaturation());
  } catch {
    /* a broken subscriber must not stop the meter */
  }
  return () => {
    if (!entries.delete(entry)) return;
    if (entries.size) return;
    stopLoop();
    releaseSaturationTap();
  };
}
