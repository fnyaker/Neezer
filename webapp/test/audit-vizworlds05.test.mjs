// Audit (slice weblib05): what the worlds draw over time, read from their own
// shader source and their drivers.
//
//   PL1  plasma sized its globe on `-1 - uHoleR.z`, a negative band height, so
//        under the artwork the globe was always its 0.12 floor.
//   R1   rain's runners, lasers' fan swing and slices' scroll were
//   L1   `uClock.x × a speed that changes` (breakdown, build): the phase is
//        the whole elapsed clock times the change, so a breakdown fade or a
//        build threw them across the frame every frame. The phase is now
//        integrated by the driver.
//   PU1  pulse and spectrum flashed on the frame they were created when the
//        session had already had a drop (a world switch after a drop).
//   ST1  stage and shatter switched their beams on `breakdown > 0.5`: one
//        frame, while the breakdown itself is eased over 0.6 s.
//   V1   vinyl's grooves: `floor(max(0, (r-rs)/pitch + thR/TAU))` with the
//        record's ever-growing turn inside `thR` collapsed to k = 0 after ~25
//        turns (under a minute): no history rings for the rest of the track.
//   S1, W1, M1, P1  long clocks that never wrapped (saw, vinyl, warehouse) or
//        wrapped at a period the picture is not periodic in (microwave,
//        pixels).
//   M2   microwave's VFD counted 32 steps per 16-beat phrase.
//   SS1  soundsystem and vinyl shook at 71 / 90 rad a beat (24-31 Hz).
//   O1   pingpong allocated 420 spark instances of which 60 can ever live.
//
// Shader formulas are evaluated in JavaScript FROM THE SOURCE (a few lines of
// GLSL scalar code turned into JS), so the test reads what the GPU runs.

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createMusical } from "../src/lib/viz/musical.js";
import { vizCoreFromBytes } from "../src/lib/viz/core.js";
import { LOOK_KEYS } from "../src/lib/audio/style.js";
import { worldIds, loadWorld } from "../src/lib/viz/worlds/index.js";

vizCoreFromBytes(readFileSync(new URL("../src/lib/audio/rhythm.wasm", import.meta.url)));

const W = {};
for (const id of worldIds()) W[id] = await loadWorld(id);

// --- GLSL scalar code, run in JS ---------------------------------------------
const fract = (x) => x - Math.floor(x);
const LIB = {
  floor: Math.floor, abs: Math.abs, sin: Math.sin, cos: Math.cos, exp: Math.exp, sqrt: Math.sqrt,
  min: Math.min, max: Math.max, pow: Math.pow, fract,
  mod: (x, y) => x - y * Math.floor(x / y),
  clamp: (x, a, b) => Math.min(b, Math.max(a, x)),
  mix: (a, b, t) => a + (b - a) * t,
  step: (e, x) => (x < e ? 0 : 1),
  smoothstep: (a, b, x) => {
    const t = Math.min(1, Math.max(0, (x - a) / (b - a)));
    return t * t * (3 - 2 * t);
  },
  vec2: (a, b) => [a, b],
  float: (x) => x,
  PI: Math.PI,
  TAU: Math.PI * 2,
  // glsl.js:290, ported as written.
  hash11: (p) => {
    p = fract(p * 0.1031);
    p *= p + 33.33;
    p *= p + p;
    return fract(p);
  },
};
/** Run GLSL statements (scalar floats, `?:`, `if`) and return the named locals. */
function glsl(code, scope, outs) {
  const js = code
    .split("\n")
    .filter((l) => !/^\s*\/\//.test(l))
    .join("\n")
    .replace(/\b(float|int|bool)\s+(?=\w+\s*=)/g, "let ")
    .replace(/\bvec2\s+(?=\w+\s*=)/g, "let ");
  const all = { ...LIB, ...scope };
  const names = Object.keys(all);
  // eslint-disable-next-line no-new-func
  const fn = new Function(...names, `${js}\nreturn { ${outs.join(", ")} };`);
  return fn(...names.map((k) => all[k]));
}
/** A GLSL function body as a JS function of `args`. */
function glslFn(src, args) {
  const js = src
    .split("\n")
    .filter((l) => !/^\s*\/\//.test(l))
    .join("\n")
    .replace(/\b(float|int|bool)\s+(?=\w+\s*=)/g, "let ");
  // eslint-disable-next-line no-new-func
  const fn = new Function(...Object.keys(LIB), ...args, js);
  return (...vals) => fn(...Object.values(LIB), ...vals);
}
/** The body of a GLSL function `name` in `src`. */
function body(src, sig) {
  const at = src.indexOf(sig);
  assert.ok(at >= 0, `no ${sig}`);
  let i = src.indexOf("{", at) + 1;
  let depth = 1;
  const start = i;
  while (depth > 0) {
    if (src[i] === "{") depth++;
    else if (src[i] === "}") depth--;
    i++;
  }
  return src.slice(start, i - 1);
}
/** The source lines from the one matching `from` (exclusive unless `incl`) to the one matching `to` (inclusive). */
function lines(src, from, to, incl = false) {
  const ls = src.split("\n");
  const a = ls.findIndex((l) => from.test(l));
  assert.ok(a >= 0, `no line ${from}`);
  const b = ls.findIndex((l, i) => i > a && to.test(l));
  assert.ok(b >= 0, `no line ${to}`);
  return ls.slice(incl ? a : a + 1, b + 1).join("\n");
}

// --- a track, frame by frame (the arrangement of musical.test.mjs) ----------
function frameAt(t, { bpm, dt = 1 / 60 }) {
  const period = 60 / bpm;
  const ph = (t % period) / period;
  const idx = Math.floor(t / period);
  const hit = ph < dt / period;
  const section = t % 48;
  const breakdown = section >= 32 && section < 40 ? 1 : 0;
  const build = section >= 8 && section < 16 ? (section - 8) / 8 : 0;
  const drop = (section >= 16 && section - dt < 16) || (section >= 40 && section - dt < 40);
  const loud = breakdown ? 0.2 : 1;
  const kick = breakdown ? 0 : Math.max(0, 1 - ph * 7);
  const snare = !breakdown && hit && idx % 2 === 1;
  const bands = new Float32Array(120);
  for (let i = 0; i < 120; i++) bands[i] = Math.min(1, (Math.pow(1 - i / 120, 1.4) * 0.8 + kick * Math.pow(1 - i / 120, 6)) * loud);
  const look = {};
  for (const k of LOOK_KEYS) look[k] = 0.6;
  return {
    t, dt, bands, bandsDb: bands,
    energy: { sub: 0.4 * loud, bass: 0.45 * loud, lowMid: 0.3 * loud, mid: 0.3 * loud, high: 0.2 * loud, air: 0.1 * loud },
    features: {
      level: 0.7 * loud, levelDb: -12, peak: 0.9, crest: 3, dynamics: loud, flux: 0.02 * loud, lowFlux: 0.03 * loud,
      midFlux: snare ? 0.4 : 0.01 * loud, highFlux: hit ? 0.1 : 0.01, kick, kickHit: hit && !breakdown, centroid: 1500,
      centroidN: 0.45, flatness: 0.35, rolloff: 4000, rolloffN: 0.4, percussivity: 0.7 * loud, vocalMod: 0.2, tonal: 0.4,
      melody: 0.5, melodyPitch: 0.5 + 0.3 * Math.sin(t * 1.3), melodyFlux: idx % 2 === 0 && hit ? 0.3 : 0.01,
      chordChange: idx % 8 === 0 && hit ? 0.6 : 0.05, silent: false,
    },
    beat: {
      bpm, confidence: 0.9, phase: ph, beat: hit, beatIndex: idx, barPos: idx % 4, beatsPerBar: 4,
      downbeat: hit && idx % 4 === 0, onset: hit ? 0.8 : 0, kickPulse: kick, sinceBeat: t % period, period, locked: true,
    },
    pattern: {
      mainKick: hit && !breakdown, mainPower: 0.9, bigKick: hit && idx % 16 === 0, rollKick: false, roll: 0, rollDiv: 0,
      drop, dropped: 0, sinceDrop: 999, build, breakdown, energy: loud,
    },
    style: {
      archetypes: { sustain: 0, voice: 0, groove: 0, hard: 0.9, rock: 0 }, look, dominant: "techno",
      dominantLabel: "techno", archetype: "hard", confidence: 0.9, kick: { type: "hard", strength: 0.9, decay: 0.12, hit },
    },
  };
}

function makeDriver(def, extra = {}) {
  const state = new Float32Array(8);
  const ev = new Float32Array(32);
  const flashes = [];
  const driver = def.create({
    params: { ...(def.params || {}) }, preset: {}, skin: {}, opts: {},
    flash: (p) => flashes.push(p), state, ev, ...extra,
  });
  return { driver, state, ev, flashes };
}

/**
 * Play `seconds` of the arranged track into a world's driver at 60 fps and
 * hand every frame's uniforms to `each`.
 */
function play(def, { bpm = 140, seconds = 48, each }) {
  const d = makeDriver(def);
  const m = createMusical();
  const clocks = { beats: 0, bars: 0, phrases: 0, dt: 1 / 60, aspect: 16 / 9, spec: new Float32Array(128), pitch: 0.5, hole: [0, 0, 0, 0] };
  const dt = 1 / 60;
  for (let i = 1; i <= Math.round(seconds / dt); i++) {
    const t = i * dt;
    m.update(frameAt(t, { bpm, dt }), dt);
    clocks.beats = (t * bpm) / 60;
    clocks.bars = clocks.beats / 4;
    clocks.phrases = clocks.bars / 8;
    d.driver.step(dt, m, clocks);
    const s = d.state;
    each({
      t, m,
      uClock: { x: clocks.beats, y: clocks.bars, z: clocks.phrases },
      uArc: { x: m.dropped, y: m.build, z: m.breakdown },
      uS0: { x: s[0], y: s[1], z: s[2], w: s[3] },
      uS1: { x: s[4], y: s[5], z: s[6], w: s[7] },
    });
  }
  m.dispose();
  return d;
}

/** The smallest distance between two phases on a circle of `period`. */
const wrapDelta = (a, b, period = 1) => {
  const d = (((b - a) % period) + period * 1.5) % period - period * 0.5;
  return Math.abs(d);
};

// --- PL1 ----------------------------------------------------------------------
test("PL1: under the artwork the plasma globe fills the free band below it", () => {
  const src = W.plasma.fragment;
  const lampR = body(src, "float lampR()");
  const lampCore = body(src, "vec2 lampCore()");
  const hz = { z: 0.4 };
  for (const [top, want] of [[-0.25, 0.27], [0.0, 0.36], [-0.6, 0.144]]) {
    const HR = { z: top };
    // Helpers the two functions may call, from the same source.
    const bandH = src.includes("float bandH()") ? glslFn(body(src, "float bandH()"), ["uHoleR"]).bind(null, HR) : () => NaN;
    const R = glslFn(lampR, ["uHole", "uHoleR", "bandH"])(hz, HR, bandH);
    const c = glslFn(lampCore, ["uHole", "uHoleR", "bandH"])(hz, HR, bandH);
    // band height is uHoleR.z + 1 (viz_scene.rs:525): 0.75 -> R 0.27
    assert.ok(Math.abs(R - want) < 1e-6, `band ${(top + 1).toFixed(2)}: globe R ${R.toFixed(3)}, want ${want}`);
    // The globe stays in the band, under the artwork's bottom edge.
    assert.ok(c[1] + R <= top + 1e-9, `globe top ${(c[1] + R).toFixed(3)} above the band's top ${top}`);
    assert.ok(c[1] - R > -1.0, `globe bottom ${(c[1] - R).toFixed(3)} under the frame`);
  }
});

// --- R1 / L1 --------------------------------------------------------------------
test("R1: rain's runners move continuously through a drop and a breakdown", (t) => {
  const src = W.rain.fragment;
  const code = lines(src, /if \(hc\.z < 0\.6 \* P_RUNNERS\)/, /^\s*float cyc = /);
  const cols = [0.02, 0.37, 0.61, 0.98].map((x) => ({ x, y: 0.4, z: 0 }));
  let prev = null;
  let worst = 0;
  let at = 0;
  play(W.rain, {
    each: (u) => {
      const now = cols.map((hc) => glsl(code, { ...u, hc, P_RUNNERS: 1 }, ["cyc"]).cyc);
      if (prev) for (let k = 0; k < now.length; k++) {
        const d = wrapDelta(prev[k], now[k]);
        if (d > worst) { worst = d; at = u.t; }
      }
      prev = now;
    },
  });
  // Fastest honest motion: speed 0.8 + gust 0.8, a 60th of a second at 140
  // BPM -> 0.024 of the pane per frame.
  t.diagnostic(`worst runner step ${worst.toFixed(4)} at ${at.toFixed(2)} s`);
  assert.ok(worst < 0.05, `a runner jumped ${worst.toFixed(3)} of its fall in one frame at ${at.toFixed(2)} s`);
});

test("L1: the lasers' fan swing never jumps between two frames", (t) => {
  const src = W.lasers.fragment;
  const code = lines(src, /^\s*float open = /, /^\s*float swing = /);
  let prev = null;
  let worst = 0;
  let at = 0;
  play(W.lasers, {
    each: (u) => {
      const s = glsl(code, {
        ...u, uSpeed: 1, P_SWEEP: 1, bars: u.uClock.y, build: u.uArc.y, drive: 0.5, uHit: { y: 0 }, amp: 1,
        punch: 0,
      }, ["swing"]).swing;
      if (prev !== null && Math.abs(s - prev) > worst) { worst = Math.abs(s - prev); at = u.t; }
      prev = s;
    },
  });
  // sin of a phase moving at most 2π·(1+build) a bar: 0.061 a frame at 140 BPM.
  t.diagnostic(`worst swing step ${worst.toFixed(4)} at ${at.toFixed(2)} s`);
  assert.ok(worst < 0.1, `the swing jumped ${worst.toFixed(3)} in one frame at ${at.toFixed(2)} s`);
});

test("L1: the slices' scroll never jumps between two frames", (t) => {
  const src = W.slices.fragment;
  const code = lines(src, /float dir = mod\(bi, 2\.0\)/, /^\s*float u = /, true);
  const bands = [0, 1, 2, 5];
  let prev = null;
  let worst = 0;
  let at = 0;
  play(W.slices, {
    each: (u) => {
      // The snare's jumps (uS0.x) are deliberate cuts; the scroll is what is read.
      const S0 = { ...u.uS0, x: 0 };
      const now = bands.map((bi) => glsl(code, { ...u, uS0: S0, uSpeed: 1, P_JUMP: 1, bi, q: { x: 0 } }, ["u"]).u);
      if (prev) for (let k = 0; k < now.length; k++) {
        const d = Math.abs(now[k] - prev[k]);
        if (d > worst) { worst = d; at = u.t; }
      }
      prev = now;
    },
  });
  // 0.4 × 0.25 a beat at most: 0.004 a frame at 140 BPM.
  t.diagnostic(`worst scroll step ${worst.toFixed(4)} at ${at.toFixed(2)} s`);
  assert.ok(worst < 0.02, `a band's scroll jumped ${worst.toFixed(3)} in one frame at ${at.toFixed(2)} s`);
});

// --- PU1 ------------------------------------------------------------------------
test("PU1: a world created after a drop does not flash for it; the next drop flashes", () => {
  const bpm = 140;
  const dt = 1 / 60;
  const late = [];
  for (const id of ["pulse", "spectrum", "rain", "vinyl", "wobble", "tropics", "static", "saw"]) {
    const m = createMusical();
    const clocks = { beats: 0, bars: 0, phrases: 0, dt, aspect: 16 / 9, spec: new Float32Array(128), pitch: 0.5, hole: [0, 0, 0, 0] };
    let d = null;
    let early = 0;
    for (let i = 1; i <= 41.5 / dt; i++) {
      const t = i * dt;
      m.update(frameAt(t, { bpm, dt }), dt);
      clocks.beats = (t * bpm) / 60;
      if (t >= 20 && !d) d = makeDriver(W[id]);
      if (!d) continue;
      d.driver.step(dt, m, clocks);
      if (t < 39) early = d.flashes.length;
    }
    m.dispose();
    if (early) late.push(`${id} flashed ${early}x with no drop since it was created`);
    assert.ok(d.flashes.length > early, `${id}: no flash at the drop that came after it`);
  }
  assert.deepEqual(late, []);
});

// --- ST1 ------------------------------------------------------------------------
test("ST1: stage and shatter pass through the breakdown on its eased value, not a threshold", (t) => {
  for (const id of ["stage", "shatter"]) {
    const src = W[id].fragment;
    assert.doesNotMatch(src, /\b(calm|quiet)\s*>\s*0\.5\b/, `${id} switches on a breakdown threshold`);
  }
  // Shatter's beam levels, evaluated from the source while uArc.z eases
  // 0 -> 1 with the analyser's 0.6 s constant at 60 fps.
  const src = W.shatter.fragment;
  const q = lines(src, /^\s*float nBeam = /, /^\s*float quiet = /);
  const ls = src.split("\n");
  const a = ls.findIndex((l) => /^\s*float on = /.test(l));
  const on = ls.slice(a, a + 3).filter((l) => /(^|\s)on = /.test(l)).join("\n");
  let z = 0;
  let prev = null;
  let worst = 0;
  for (let f = 0; f < 240; f++) {
    z += (1 - z) * (1 - Math.exp(-1 / 60 / 0.6));
    const levels = [0, 1, 2, 3].map((i) => glsl(`${q}\n${on}`, { uArc: { z }, uFlow: { x: 0.6 }, i }, ["on"]).on);
    if (prev) for (let k = 0; k < 4; k++) worst = Math.max(worst, Math.abs(levels[k] - prev[k]));
    prev = levels;
  }
  // The ease moves uArc.z by at most 0.027 a frame; a smoothstep over 0.2 of
  // it moves a level by at most ~0.4 of its range in one frame.
  t.diagnostic(`worst beam level step ${worst.toFixed(3)}`);
  assert.ok(worst < 0.5, `a beam level jumped ${worst.toFixed(2)} in one frame`);
});

// --- long clocks ------------------------------------------------------------------
/** A musical reading that only does what the drivers ask of it, for hours. */
function stubM(bpm) {
  const beat = 60 / bpm;
  const m = {
    beat, bar: beat * 4, phrase: beat * 16, beatsPerBar: 4, beats: 0,
    drive: 0.8, build: 0, breakdown: 0, weight: 0.6, roll: 0, kick: 0.8, mainPower: 0.9, bigKick: false,
    melodic: 0.1, note: 0, dropped: 0, calm: 0.2, genre: { buzz: 0.4 },
    stamp: { kick: -1e9, main: -1e9, big: -1e9, roll: -1e9, snare: -1e9, hat: -1e9, note: -1e9, chord: -1e9, drop: -1e9, bar: -1e9, beat: -1e9 },
    count: { kick: 0, main: 0, snare: 0, drop: 0, bar: 0, beat: 0 },
    overBeats: (n) => n * beat,
    perBeat: (n) => n / beat,
    ease: (v, t, n, dt) => v + (t - v) * (1 - Math.exp(-dt / Math.max(0.001, n * beat))),
  };
  return m;
}
function hours(def, { bpm, h, dt = 1 / 20, each }) {
  const d = makeDriver(def);
  const m = stubM(bpm);
  const clocks = { beats: 0, bars: 0, phrases: 0, dt, aspect: 16 / 9, spec: new Float32Array(128), pitch: 0.5, hole: [0, 0, 0, 0] };
  const n = Math.round((h * 3600) / dt);
  let lastBeat = -1;
  for (let i = 0; i < n; i++) {
    m.beats += dt / m.beat;
    const b = Math.floor(m.beats);
    if (b !== lastBeat) {
      lastBeat = b;
      m.stamp.main = m.stamp.kick = m.stamp.beat = b;
      m.count.main++;
      if (b % 2) m.stamp.snare = b;
      if (b % 4 === 0) m.stamp.bar = b;
    }
    clocks.beats = m.beats;
    clocks.dt = dt;
    d.driver.step(dt, m, clocks);
    each?.(d.state, i);
  }
  return d;
}
const peakOf = (def, k, opts) => {
  let peak = 0;
  hours(def, { ...opts, each: (s) => (peak = Math.max(peak, Math.abs(s[k]))) });
  return peak;
};

test("S1: the saw's blade angle wraps, and the blade is periodic in it", () => {
  const peak = peakOf(W.saw, 0, { bpm: 170, h: 4 });
  assert.ok(peak < 4 * Math.PI, `the blade's angle reached ${peak.toFixed(0)} rad in 4 h (float32 step ${(peak * 2 ** -23).toExponential(1)})`);
  // Every use of the angle in the blade is periodic in 2π: no noise sampled
  // AT the raw angle (fbm(…, ang * 2.0) changed its grain at each wrap and drew
  // a seam where atan wraps).
  assert.doesNotMatch(W.saw.fragment, /fbm\([^;]*\bang\s*\*/, "the grain samples noise at the raw angle");
});

test("V1: the record's grooves keep their history however long it has turned", () => {
  const src = W.vinyl.fragment;
  const code = lines(src, /^\s*float pitch = /, /^\s*float k = /, true);
  const R = 0.93;
  const rs = R * 0.64;
  const bandsAt = (spin) => {
    const ks = new Set();
    for (let r = rs + 0.001; r < R; r += 0.002)
      for (const th of [-3, -1.5, 0, 1.5, 3]) ks.add(glsl(code, { R, rs, r, thR: th - spin }, ["k"]).k);
    return ks;
  };
  const at0 = bandsAt(0.3);
  const atLong = bandsAt(1000.3);
  assert.ok(at0.size >= 20, `only ${at0.size} groove bands on a fresh record`);
  assert.ok(atLong.size >= 20, `after 160 turns the played grooves show ${atLong.size} band(s): ${[...atLong].slice(0, 5)}`);
  // And the band a point reads is the same one turn later: the turn may wrap.
  for (const r of [rs + 0.02, rs + 0.1, R - 0.01])
    for (const th of [-2, 0.5, 2.9]) {
      const a = glsl(code, { R, rs, r, thR: th - 0.7 }, ["k"]).k;
      const b = glsl(code, { R, rs, r, thR: th - 0.7 - 2 * Math.PI }, ["k"]).k;
      assert.equal(a, b, `r ${r.toFixed(2)} θ ${th}: band ${a} then ${b} one turn later`);
    }
  // The driver's turn and the strobe drift stay small for a night.
  assert.ok(peakOf(W.vinyl, 0, { bpm: 128, h: 8 }) < 2 * Math.PI + 2, "the record's turn is not wrapped");
});

test("W1: the warehouse camera wraps at a period of the hall, and the hall is periodic in it", () => {
  const src = W.warehouse.fragment;
  const m = src.match(/const float WRAP = ([\d.]+);/);
  assert.ok(m, "no WRAP period in the shader");
  const wrap = Number(m[1]);
  // A whole number of moving-head colour pairs (4 bays).
  const pairs = wrap / (4 * 2.2);
  assert.ok(Math.abs(pairs - Math.round(pairs)) < 1e-9, `WRAP ${wrap} is ${pairs} head pairs`);
  let peak = 0;
  let worst = 0;
  let prev = null;
  hours(W.warehouse, {
    bpm: 128, h: 8,
    each: (s) => {
      peak = Math.max(peak, s[0]);
      if (prev !== null) worst = Math.max(worst, wrapDelta(prev, s[0], wrap));
      prev = s[0];
    },
  });
  assert.ok(peak < wrap + 1e-3, `the camera reached z ${peak.toFixed(0)} in 8 h (wrap ${wrap})`);
  assert.ok(worst < 0.1, `the camera jumped ${worst.toFixed(3)} at a wrap`);
  // What is not periodic by construction (each row's head figure, the haze
  // and the concrete's noise) is read through the same period.
  assert.match(src, /headDir\(mod\(row, /, "the heads' figure is keyed on the raw row");
  assert.doesNotMatch(src, /\bnoise3\(pos\b/, "noise sampled at the raw world position jumps at the wrap");
});

test("M1: microwave's stirrer wraps where every hot spot lands back on itself", () => {
  // hotSpot (microwave.js) ported: which cell each of the 18 spots sits in.
  const spots = (stir, rows) => {
    const out = [];
    const mode = [3, rows, 3];
    for (let i = 0; i < 3 * rows * 3; i++) {
      const k = [i % 3, Math.floor(i / 3) % rows, Math.floor(i / (3 * rows))];
      const ph = [stir * ((2 * Math.PI) / 5), stir * ((2 * Math.PI) / 7), stir * ((2 * Math.PI) / 9)];
      out.push(k.map((kk, a) => LIB.mod(kk + 0.5 - ph[a] / Math.PI, mode[a]) / mode[a]));
    }
    return out;
  };
  const wrapAt = Number(W.microwave.create.toString().match(/if \(stirTo >= (\d+)/)[1]);
  const peak = peakOf(W.microwave, 1, { bpm: 160, h: 1 });
  assert.ok(peak < wrapAt + 3, `the stirrer reached ${peak.toFixed(0)}`);
  for (const rows of [2, 3])
    for (const s of [3, 17.4, 101]) {
      const a = spots(s, rows);
      const b = spots(s + wrapAt, rows);
      for (let i = 0; i < a.length; i++)
        for (let ax = 0; ax < 3; ax++)
          assert.ok(Math.abs(a[i][ax] - b[i][ax]) < 1e-6, `rows ${rows}: spot ${i} moves at the wrap of ${wrapAt}`);
    }
});

test("M2: microwave's display counts the phrase down one beat at a time", () => {
  const src = W.microwave.fragment;
  const code = lines(src, /^\s*vec3 glassC = /, /^\s*bool ding = /);
  const seen = [];
  // A 4/4 phrase is 16 beats; the driver hands the count over.
  const d = makeDriver(W.microwave);
  const m = stubM(128);
  d.driver.step(1 / 60, m, { beats: 0, dt: 1 / 60 });
  const S1 = { x: d.state[4], y: d.state[5], z: d.state[6], w: d.state[7] };
  for (let b = 0; b < 16; b += 0.25) {
    const r = glsl(code, { uPhase: { z: b / 16 }, uS1: S1 }, ["left", "ding"]);
    seen.push(r.ding ? "End" : r.left);
  }
  const distinct = [...new Set(seen)];
  assert.equal(distinct.length, 16, `${distinct.length} readings in a 16-beat phrase: ${distinct.join(" ")}`);
  assert.equal(seen.filter((x) => x === "End").length, 4, "End must hold for exactly one beat");
});

test("P1: the pixel runner's wraps re-deal nothing on screen", () => {
  const src = W.pixels.fragment;
  // The ground scroll wraps at a period of the tiles (8), the speed lines
  // (46 / 2.5) and the coin segment whose hash it keys on.
  const wrap = Number(W.pixels.create.toString().match(/state\[0\] = cam % (\d+)/)[1]);
  const peak = peakOf(W.pixels, 0, { bpm: 150, h: 1 });
  assert.ok(peak < wrap, `the scroll reached ${peak.toFixed(0)}`);
  const lineDiv = Number(src.match(/cam \* 2\.5 \+ lr \* 300\.0\) \/ ([\d.]+)\)/)[1]);
  assert.equal(wrap % 8, 0, `scroll wrap ${wrap} is not a whole number of tiles`);
  assert.ok(Math.abs(((wrap * 2.5) / lineDiv) % 1) < 1e-9, `scroll wrap ${wrap} shifts the speed lines by ${((wrap * 2.5) / lineDiv).toFixed(2)}`);
  // Coins: the segment's draw is the same one wrap later.
  const coin = src.match(/if \((hash11\([^;]*seg[^;]*?\)) < \(/)[1];
  for (const seg of [0, 3, 11, 40, 63])
    for (const x of [0, 17]) {
      const s1 = seg;
      const s2 = seg + wrap / 64;
      const a = glsl(`float v = ${coin.replace(/\bseg\b/g, "S")};`, { S: s1, x }, ["v"]).v;
      const b = glsl(`float v = ${coin.replace(/\bseg\b/g, "S")};`, { S: s2, x }, ["v"]).v;
      assert.ok(Math.abs(a - b) < 1e-9, `coin segment ${seg}: ${a.toFixed(3)} then ${b.toFixed(3)} after a wrap`);
    }
  // Skyline and stars key their hashes on the index modulo their own wrap.
  assert.match(src, /mod\(bi, 1024\.0\)/, "buildings re-deal at the skyline wrap");
  assert.doesNotMatch(src, /hash31\(bi\b|hash12\(vec2\(bi\b/, "a building hash keyed on the raw index");
  assert.match(src, /mod\((?:sc\.x|c\.x \+ uS1\.w), 4096\.0\)/, "stars re-deal at their wrap");
});

// --- shakes ---------------------------------------------------------------------------
test("SS1: nothing in any world oscillates on the beat clock faster than a screen can show", () => {
  // 15 Hz at 250 BPM is 3.6 cycles a beat: 22.6 rad a beat.
  const fast = [];
  for (const [id, def] of Object.entries(W)) {
    const src = (def.fragment || "") + (def.particles?.vertex || "");
    for (const mm of src.matchAll(/\b(?:sin|cos)\(\s*(?:uClock\.x|beats|tb)\s*\*\s*([\d.]+)/g))
      if (Number(mm[1]) > 22.6) fast.push(`${id}: ${mm[0]}`);
  }
  assert.deepEqual(fast, []);
});

// --- O1 ------------------------------------------------------------------------
test("O1: pingpong allocates only sparks that can live, and a tier's cut takes from every strike", () => {
  const def = W.pingpong;
  const v = def.particles.vertex;
  const code = lines(v, /^\s*float j = float\(id\);/, /^\s*if \(age > 1\.6 \|\| age < 0\.0\) return;/, true)
    .replace(/^\s*if \(age.*$/m, "")
    .replace(/^\s*col = .*$/m, "");
  const count = def.particles.count;
  const alive = new Set();
  const slotsInHalf = new Set();
  for (let tb = 10; tb < 14; tb += 0.05)
    for (let id = 0; id < Math.max(count, 420); id++) {
      const r = glsl(code, { id, uClock: { x: tb }, uSpeed: 1 }, ["age", "strike"]);
      if (r.age <= 1.6 && r.age >= 0) {
        alive.add(id);
        if (id < count / 2) slotsInHalf.add(r.strike);
      }
    }
  const top = Math.max(...alive) + 1;
  assert.ok(count <= top, `${count} instances drawn, only ids below ${top} ever live`);
  assert.ok(slotsInHalf.size >= 2, "half the share draws only one strike's sparks");
});

test("S1 (stairs): a melody that climbs all night keeps the camera where float32 is exact", () => {
  const def = W.stairs;
  const K = Math.max(8, Math.floor(def.params.steps + 0.5));
  let peak = 0;
  let prev = null;
  let worst = 0;
  hours(def, {
    bpm: 128, h: 8,
    each: (s, i) => {
      peak = Math.max(peak, Math.abs(s[0]));
      // A rebase moves the camera by whole turns only.
      if (prev !== null) {
        const d = s[0] - prev;
        // What is left once the whole rebases are taken out: the camera's own
        // motion that frame (a tenth of a step), never a jump.
        if (Math.abs(d) > 1) worst = Math.max(worst, Math.abs(d - Math.round(d / (64 * K)) * 64 * K));
      }
      prev = s[0];
    },
  });
  assert.ok(peak < 64 * K + 64, `the climb reached ${peak.toFixed(0)} steps in 8 h (float32 step ${(peak * 2 ** -23 * (2 * Math.PI / K)).toExponential(1)} rad of orbit)`);
  assert.ok(worst < 0.5, `a rebase moved the camera ${worst.toFixed(3)} steps off a whole number of turns`);
  // The dust is read modulo the rebase, crossfaded over its seam.
  assert.match(def.fragment, /mod\(c, REB\(\)\)/, "the dust follows the raw climb");
});
