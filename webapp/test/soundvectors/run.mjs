// The browser's own sound for a fixed input, as the reference the native engine
// is held to (N1: one setting is one sound on every device).
//
//   node test/soundvectors/run.mjs           checks the browser still gives it
//   node test/soundvectors/run.mjs --write   writes test/vectors/sound.json
//
// The chain is the app's: level, the ten bands, the bass shelf, its compressor,
// the limiter, each with the parameters of lib/audio/loudness.js. Both sides
// build the input from the same formula (`input`, copied in
// desktop/crates/nz-audio/tests/vectors.rs).
import { readFileSync, writeFileSync } from "node:fs";
import { loadPlaywright } from "../harness.mjs";
import * as L from "../../src/lib/audio/loudness.js";

const FILE = new URL("../vectors/sound.json", import.meta.url);
const RATE = 48000;
const SECONDS = 1.5;
const FROM = 0.75; // past the node's own start-up dip
const STRIDE = 101;

export const CASES = [
  { name: "untouched", level: 0, eq: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0], bass: 0 },
  { name: "raised 6 dB", level: 6, eq: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0], bass: 0 },
  { name: "smile curve", level: 0, eq: [6, 4, 2, 0, -1, -1, 0, 2, 4, 6], bass: 0 },
  { name: "half the bass", level: -4, eq: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0], bass: 0.5 },
  { name: "everything", level: 3, eq: [5, -3, 0, 2, 0, 0, -4, 0, 3, 7], bass: 1 },
];

const table = {
  sampleRate: RATE,
  seconds: SECONDS,
  from: Math.round(FROM * RATE),
  stride: STRIDE,
  limiter: L.LIMITER,
  bassComp: [0.1, 0.5, 1].map((amount) => ({ amount, ...L.bassComp(amount) })),
  eq: { freqs: L.EQ_FREQS, q: L.EQ_Q, min: L.EQ_MIN_DB, max: L.EQ_MAX_DB, bassHz: L.BASS_HZ, bassMaxDb: L.BASS_MAX_DB },
  norm: { reference: L.RG_REFERENCE, offsets: L.NORM_OFFSET, min: L.GAIN_MIN_DB, max: L.GAIN_MAX_DB },
};

async function render() {
  const { chromium } = await loadPlaywright();
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM || undefined });
  try {
    const page = await browser.newPage();
    return await page.evaluate(
      async ({ cases, table, Q }) => {
        const { sampleRate: rate, seconds, from, stride } = table;
        const n = Math.round(rate * seconds);
        const input = (ch) => {
          const x = new Float32Array(n);
          for (let i = 0; i < n; i++) {
            const t = i / rate;
            const beat = t % 0.25; // four kicks a second
            const kick = Math.sin(2 * Math.PI * 55 * t) * Math.exp(-beat * 18) * 0.62;
            const pad = Math.sin(2 * Math.PI * (220 + ch * 3) * t) * 0.17 + Math.sin(2 * Math.PI * 1310 * t) * 0.09;
            const hat = Math.sin(2 * Math.PI * 9100 * t) * Math.exp(-((t + 0.125) % 0.25) * 60) * 0.11;
            x[i] = kick + pad + hat;
          }
          return x;
        };
        const out = [];
        for (const c of cases) {
          const ctx = new OfflineAudioContext(2, n, rate);
          const buf = ctx.createBuffer(2, n, rate);
          buf.copyToChannel(input(0), 0);
          buf.copyToChannel(input(1), 1);
          const src = ctx.createBufferSource();
          src.buffer = buf;
          const g = ctx.createGain();
          g.gain.value = 10 ** (c.level / 20);
          let node = src.connect(g);
          c.eq.forEach((db, i) => {
            if (!db) return;
            const b = ctx.createBiquadFilter();
            b.type = "peaking";
            b.frequency.value = table.eq.freqs[i];
            b.Q.value = Q;
            b.gain.value = db;
            node = node.connect(b);
          });
          const comp = (p) => {
            const d = ctx.createDynamicsCompressor();
            for (const k of ["threshold", "knee", "ratio", "attack", "release"]) d[k].value = p[k];
            node = node.connect(d);
          };
          if (c.bass) {
            const b = ctx.createBiquadFilter();
            b.type = "lowshelf";
            b.frequency.value = table.eq.bassHz;
            b.gain.value = c.bass * table.eq.bassMaxDb;
            node = node.connect(b);
            comp(c.bassComp);
          }
          comp(table.limiter);
          node.connect(ctx.destination);
          src.start();
          const r = await ctx.startRendering();
          const take = (ch) => {
            const d = r.getChannelData(ch);
            const v = [];
            for (let i = from; i < n; i += stride) v.push(+d[i].toFixed(6));
            return v;
          };
          out.push({ name: c.name, level: c.level, eq: c.eq, bass: c.bass, left: take(0), right: take(1) });
        }
        return out;
      },
      { cases: CASES.map((c) => ({ ...c, bassComp: L.bassComp(c.bass) })), table, Q: L.EQ_Q }
    );
  } finally {
    await browser.close();
  }
}

const cases = await render();
if (process.argv.includes("--write")) {
  writeFileSync(FILE, JSON.stringify({ ...table, cases }) + "\n");
  console.log(`written: ${cases.length} cases, ${cases[0].left.length} frames each`);
} else {
  const kept = JSON.parse(readFileSync(FILE, "utf8"));
  let worst = 0;
  kept.cases.forEach((c, i) =>
    ["left", "right"].forEach((side) => c[side].forEach((v, k) => (worst = Math.max(worst, Math.abs(v - cases[i][side][k])))))
  );
  console.log(`largest difference with the stored browser output: ${worst.toExponential(2)}`);
  if (worst > 1e-3) process.exit(1);
}
