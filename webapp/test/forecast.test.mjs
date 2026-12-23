// The saturation forecast (lib/audio/forecast.js): the properties the « Gain
// automatique » promises, and the numbers it shares with the native engine.
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

import { curve, forecast, lift, panPeakDb, GRID, SHARE, NOISE_CREST_DB } from "../src/lib/audio/forecast.js";

const VECTORS = new URL("./vectors/forecast.json", import.meta.url);
const FLAT = Array(10).fill(0);
let seed = 7;
const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647;
const someBands = () => Array.from({ length: 10 }, () => Math.round(rnd() * 32 - 16));

const CASES = [
  { bands: FLAT },
  { bands: [6, 5, 4, 2, 0, 0, 0, 0, 0, 0], loudness: -8.4 },
  { bands: [0, 6, 0, 0, 0, 0, 0, 0, 0, 0], loudness: -8.4 },
  { bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 6], loudness: -8.4 },
  { bands: [0, -6, 0, 0, 3, 0, 0, 0, 0, 0], loudness: -16, gainDb: 3 },
  { bands: FLAT, bass: 0.35, loudness: -12, gainDb: -2 },
  { bands: [16, 16, 16, 16, 16, 16, 16, 16, 16, 16], bass: 1, gainDb: 20, sampleRate: 44100 },
  { bands: [3, 0, 0, -4, 0, 0, 2, 0, 0, 1], bass: 0.6, loudness: -18, gainDb: 7.6, panDb: panPeakDb(false, -1), sampleRate: 96000 },
  { bands: [-16, -16, -16, -16, -16, -16, -16, -16, -16, -16], gainDb: -10 },
];
const KEYS = ["top", "energy", "lift", "high", "low", "gain"];

test("the native engine forecasts the same numbers", () => {
  const now = CASES.map((ask) => {
    const r = forecast(ask);
    return { ask, ...Object.fromEntries(KEYS.map((k) => [k, +r[k].toFixed(6)])), risk: r.risk };
  });
  if (process.env.WRITE_VECTORS) fs.writeFileSync(VECTORS, JSON.stringify(now, null, 1) + "\n");
  const kept = JSON.parse(fs.readFileSync(VECTORS, "utf8"));
  assert.equal(kept.length, now.length);
  kept.forEach((k, i) => {
    assert.deepEqual(k.ask, JSON.parse(JSON.stringify(now[i].ask)));
    assert.equal(k.risk, now[i].risk);
    for (const key of KEYS) assert.ok(Math.abs(k[key] - now[i][key]) < 1e-4, `${i} ${key}`);
  });
});

test("nothing set is nothing forecast", () => {
  for (const loudness of [null, -4, -8.4, -12, -25]) {
    const r = forecast({ bands: FLAT, loudness });
    assert.ok(Math.abs(r.lift) < 1e-9 && r.gain === 0 && r.risk === "none", JSON.stringify(r));
  }
});

test("a band raised by x never costs more than x, and never gives any back", () => {
  let worst = 0;
  for (let n = 0; n < 150; n++) {
    const bands = someBands();
    const bass = n % 3 ? 0 : rnd();
    const ask = { bands, bass, loudness: -4 - rnd() * 18, gainDb: rnd() * 12 - 6 };
    const i = Math.floor(rnd() * 10);
    const x = Math.min(16 - bands[i], rnd() * 6);
    const up = [...bands];
    up[i] += x;
    const before = forecast(ask), after = forecast({ ...ask, bands: up });
    const cost = before.gain - after.gain;
    assert.ok(cost >= -1e-6, `raising band ${i} by ${x} gave ${-cost} dB back`);
    assert.ok(cost <= x + 1e-6, `raising band ${i} by ${x} cost ${cost} dB`);
    // Continuity is the same fact at a small step.
    const tiny = [...bands];
    tiny[i] = Math.min(16, tiny[i] + 0.01);
    assert.ok(Math.abs(forecast({ ...ask, bands: tiny }).gain - before.gain) <= 0.01 + 1e-6);
    worst = Math.max(worst, x > 0.5 ? cost / x : 0);
  }
  console.log(`MEASURE the most a decibel of band cost: ${worst.toFixed(3)} dB`);
});

test("only cuts ask for nothing", () => {
  for (let n = 0; n < 60; n++) {
    const bands = someBands().map((v) => Math.min(0, v));
    assert.equal(forecast({ bands, loudness: -6 }).gain, 0);
  }
});

test("the forecast stands between the energy and the curve's top", () => {
  for (let n = 0; n < 100; n++) {
    const u = curve(someBands(), rnd() * 12);
    const r = lift(u, 4 + rnd() * 16);
    assert.ok(r.lift <= r.top + 1e-9 && r.lift >= r.energy - 1e-6, JSON.stringify(r));
  }
});

test("the lows cost more than the highs, a loud master more than a quiet one", () => {
  const at = (i, loudness) => {
    const bands = [...FLAT];
    bands[i] = 6;
    return -forecast({ bands, loudness }).gain;
  };
  assert.ok(at(1, -8.4) > 8 * at(9, -8.4), `${at(1, -8.4)} / ${at(9, -8.4)}`);
  assert.ok(at(1, -8.4) > at(1, -17));
});

test("the automatic gain really brings the forecast back to full scale", () => {
  for (const ask of CASES.slice(1)) {
    const { gain } = forecast(ask);
    const after = forecast({ ...ask, gainDb: (ask.gainDb || 0) + gain });
    assert.ok(after.high < 1e-3, `${after.high}`);
    if (gain < 0) assert.ok(after.high > -1e-3, `${after.high}`);
  }
});

test("the constants are the ones derived from the average spectrum", () => {
  assert.ok(Math.abs(SHARE.reduce((a, b) => a + b, 0) - 1) < 1e-12);
  assert.equal(GRID.length, 240);
  assert.ok(Math.abs(NOISE_CREST_DB - 14.22) < 0.01, `${NOISE_CREST_DB}`);
});
