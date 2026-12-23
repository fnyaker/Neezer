// The five notches of the normalisation, and what everything that only knows
// three of them (an older app, an older guest of a party, a preset saved here and
// read there) makes of an in-between: its neighbour, never « off ».
import test from "node:test";
import assert from "node:assert/strict";

const rows = new Map();
globalThis.localStorage = {
  getItem: (k) => (rows.has(k) ? rows.get(k) : null),
  setItem: (k, v) => rows.set(k, String(v)),
  removeItem: (k) => rows.delete(k),
  key: (i) => [...rows.keys()][i] ?? null,
  get length() {
    return rows.size;
  },
};
globalThis.sessionStorage = globalThis.localStorage;

const L = await import("../src/lib/audio/loudness.js");
const S = await import("../src/lib/stores.js");
const { get } = await import("svelte/store");
const { presetMatches } = await import("../src/lib/eqpresets.js");

const OLD = ["off", "low", "medium", "high"]; // what an older build accepts
const stored = (k) => {
  const key = [...rows.keys()].find((x) => x === k || x.endsWith("/" + k));
  const raw = rows.get(key);
  try {
    return JSON.parse(raw);
  } catch {
    return raw;
  }
};

test("five notches, one in the middle, a step and a half apart, the old three untouched", () => {
  assert.equal(L.NORM_NOTCHES.length, 5);
  assert.equal(L.NORM_NOTCHES[2], "medium");
  const at = L.NORM_NOTCHES.map((n) => L.normalizationDb(-8, n));
  for (let i = 1; i < 5; i++) assert.ok(Math.abs(at[i] - at[i - 1] - 1.5) < 1e-9, String(at));
  assert.ok(Math.abs(L.normalizationDb(-8, "low") - -8.4) < 1e-9);
  assert.ok(Math.abs(L.normalizationDb(-8, "medium") - -5.4) < 1e-9);
  assert.ok(Math.abs(L.normalizationDb(-8, "high") - -2.4) < 1e-9);
});

test("an older client reads a neighbour, never off, and its own choice wins over a stale step", () => {
  for (const n of [...L.NORM_NOTCHES, "off"]) {
    const { level, step } = L.splitNorm(n);
    assert.ok(OLD.includes(level), `${n} is stored as ${level}`);
    assert.equal(level === "off", n === "off", `${n} never turns into off`);
    assert.equal(L.joinNorm(level, step), n);
    assert.ok(Math.abs(L.normalizationDb(-8, level) - L.normalizationDb(-8, n)) <= 1.5 + 1e-9);
  }
  assert.equal(L.joinNorm("high", "low-medium"), "high");
  assert.equal(L.joinNorm("off", "low-medium"), "off");
  assert.equal(L.joinNorm("nonsense", "low-medium"), "off");
});

test("the store writes what an older build can read, and comes back to its notch", () => {
  S.normalization.set("medium-high");
  assert.equal(get(S.normalization), "medium-high");
  assert.equal(stored("fx.normalize"), "medium");
  assert.equal(stored("fx.normalizeStep"), "medium-high");
  S.normalization.set("off");
  assert.equal(stored("fx.normalize"), "off");
  assert.equal(get(S.lastNormalization), "medium-high");
  S.normalization.set("high");
  assert.equal(stored("fx.normalizeStep"), "");
});

test("a preset keeps its notch here, and its neighbour elsewhere", () => {
  S.normalization.set("low-medium");
  S.saveFxPreset("Voiture");
  const p = get(S.fxPresets).find((x) => x.name === "Voiture");
  assert.ok(OLD.includes(p.norm) && p.norm !== "off");
  S.normalization.set("off");
  S.applyFxPreset(p);
  assert.equal(get(S.normalization), "low-medium");
  const chain = { eq: p.eq, bands: p.bands, bass: p.bass, norm: "low-medium" };
  assert.ok(presetMatches(p, chain));
  assert.ok(!presetMatches(p, { ...chain, norm: "low" }));
  // One saved by an older build.
  S.applyFxPreset({ id: "x", name: "x", eq: false, bands: p.bands, bass: 0, norm: "high" });
  assert.equal(get(S.normalization), "high");
});

// `nz-audio/tests/vectors.rs` holds the native engine to this same file: a side
// that changes alone fails its own half.
test("the sound's table is the one the native engine reads", async () => {
  const fs = await import("node:fs");
  const v = JSON.parse(fs.readFileSync(new URL("./vectors/sound.json", import.meta.url), "utf8"));
  assert.deepEqual(L.LIMITER, v.limiter);
  for (const { amount, ...c } of v.bassComp) {
    const mine = L.bassComp(amount);
    for (const k in c) assert.ok(Math.abs(mine[k] - c[k]) < 1e-9, `bass ${amount} ${k}`);
  }
  assert.deepEqual(L.EQ_FREQS, v.eq.freqs);
  assert.deepEqual([L.EQ_Q, L.EQ_MIN_DB, L.EQ_MAX_DB, L.BASS_HZ, L.BASS_MAX_DB], [v.eq.q, v.eq.min, v.eq.max, v.eq.bassHz, v.eq.bassMaxDb]);
  assert.deepEqual(L.NORM_OFFSET, v.norm.offsets);
  assert.deepEqual([L.RG_REFERENCE, L.GAIN_MIN_DB, L.GAIN_MAX_DB], [v.norm.reference, v.norm.min, v.norm.max]);
});
