#!/usr/bin/env node
// What the SHIPPED rhythm.wasm draws for one fixed recording: the reference
// `desktop/crates/nz-viz` compares the native build with, frame for frame.
//
//   node webapp/rhythm/oracle.mjs            after `npm run wasm` changed the
//                                            bars, the scope or the bands
//   node webapp/rhythm/oracle.mjs --wasm F --out F
import { readFileSync, writeFileSync } from "node:fs";
import { Rhythm, reader } from "../src/lib/audio/rhythm-core.js";
import { BarsCore, ScopeCore, vizCoreFromBytes } from "../src/lib/viz/core.js";

const arg = (name, def) => {
  const i = process.argv.indexOf(name);
  return i > 0 ? process.argv[i + 1] : new URL(def, import.meta.url);
};
const bytes = readFileSync(arg("--wasm", "../src/lib/audio/rhythm.wasm"));

const SR = 48000;
const HOP = 512;
const WINDOW = 4096;
const SPECTRUM = 1; // rhythm::LEVEL_SPECTRUM
const f = Math.fround;

/** nz-viz's `recording()`: a 220 Hz square and a little noise, single precision. */
function recording(samples) {
  let s = 0x12345678;
  const noise = () => {
    s = (Math.imul(s, 1664525) + 1013904223) >>> 0;
    return f(f((s >>> 8) / 8388608) - 1);
  };
  const left = new Float32Array(samples);
  const right = new Float32Array(samples);
  for (let i = 0; i < samples; i++) {
    const sq = f(f(Math.floor((i * 220) / SR) % 2 === 0 ? 0.6 : -0.6) * f(0.8));
    left[i] = f(sq + f(noise() * f(0.05)));
    right[i] = f(sq + f(noise() * f(0.05)));
  }
  return { left, right };
}

const analyser = new Rhythm(new WebAssembly.Instance(new WebAssembly.Module(bytes), {}), SR);
analyser.setLevel(SPECTRUM);
const core = vizCoreFromBytes(bytes);
const bars = new BarsCore(core);
bars.count(64);
const scope = new ScopeCore(core);
scope.config({ search: 40, exact: true, fine: true, interp: false });
scope.cols(512);

const pcm = recording(HOP * 100);
const wave = { left: new Float32Array(WINDOW), right: new Float32Array(WINDOW), size: WINDOW, sampleRate: SR };
const rows = [];
let dt = 0; // since the last analysis frame: the first ones only fill its window
for (let k = 0; k < 94; k++) {
  const l = pcm.left.subarray(k * HOP, (k + 1) * HOP);
  const r = pcm.right.subarray(k * HOP, (k + 1) * HOP);
  for (const [ring, block] of [[wave.left, l], [wave.right, r]]) {
    ring.copyWithin(0, HOP);
    ring.set(block, WINDOW - HOP);
  }
  dt += HOP / SR;
  const n = analyser.pushStereo(l, r);
  for (let i = 0; i < n; i++) {
    const frame = reader(analyser.layout, analyser.frame(i));
    bars.update(frame.arr("bands"), frame.f("level"), dt);
    dt = 0;
  }
  scope.update(wave, HOP / SR);
  if (k < 90) continue;
  const at = [0, 8, 16, 24, 32, 40, 48, 56];
  const trace = scope.trace();
  const second = scope.maxCols * 2;
  rows.push([
    ...at.map((i) => bars.smooth[i]),
    ...at.map((i) => bars.peaks[i]),
    ...at.flatMap((i) => [0, 1, second, second + 1].map((o) => trace[i * 16 + o])),
  ]);
}
/** The shortest literal that reads back as this single-precision value. */
const lit = (v) => {
  let p = 1;
  while (f(Number(v.toPrecision(p))) !== v) p++;
  const t = String(Number(v.toPrecision(p)));
  return /[.e]/.test(t) ? t : `${t}.0`;
};
const text = rows.map((r) => `    [\n${r.map((v) => `        ${lit(v)},\n`).join("")}    ],\n`).join("");
writeFileSync(arg("--out", "../../desktop/crates/nz-viz/src/web_rows.in"), `[\n${text}]\n`);
