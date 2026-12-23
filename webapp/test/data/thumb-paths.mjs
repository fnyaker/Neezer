// Writes thumb-paths.json: what a thumb draws on a phone, one hand, in dp.
//   node test/data/thumb-paths.mjs
//
// A MODEL, not captures of a hand: the thumb turns around its base (the pivot,
// at the phone's edge) and bends at the same time, with a tremor of ±0.6 dp. The
// two are what a straight `swipe()` leaves out, and what made the closing
// gesture begin sideways. Read by thumb-paths.test.mjs, the swipe bench and the
// native ThumbPathTest: one list, two apps.
import { writeFileSync } from "node:fs";

let seed = 20261222;
const rand = () => ((seed = (seed * 48271) % 2147483647) / 2147483647) * 2 - 1;

/** `turn` in radians (positive: the tip goes down), `bend`: share of the radius given up. */
function thumb({ hand, start, pivot, turn, bend, ms }) {
  const vx = start[0] - pivot[0];
  const vy = start[1] - pivot[1];
  const r0 = Math.hypot(vx, vy);
  const a0 = Math.atan2(vy, vx);
  const n = Math.round(ms / 8);
  const out = [];
  for (let k = 1; k <= n; k++) {
    // Planted, then quick to the end: the release keeps its speed.
    const p = Math.pow(k / n, 1.5);
    const a = a0 - turn * p;
    // The turn leads, the bend follows: the pull starts sideways and straightens.
    const r = r0 * (1 - bend * p * p);
    const x = pivot[0] + r * Math.cos(a) - start[0] + rand() * 0.6;
    const y = pivot[1] + r * Math.sin(a) - start[1] + rand() * 0.6;
    out.push([k * 8, +(hand === "right" ? x : -x).toFixed(1), +y.toFixed(1)]);
  }
  return out;
}

const paths = [];
// Drawn for a right hand (pivot on the right edge) and mirrored for the left.
const CLOSE = [
  { start: [195, 300], pivot: [370, 610], turn: 0.62, bend: 0.3 },
  { start: [195, 330], pivot: [385, 620], turn: 0.6, bend: 0.22 },
  { start: [160, 320], pivot: [380, 600], turn: 0.55, bend: 0.15 },
  { start: [230, 280], pivot: [385, 580], turn: 0.7, bend: 0.3 },
  { start: [140, 340], pivot: [375, 560], turn: 0.6, bend: 0.1 },
];
// Flat ones, and arcs that dip or rise at the ends.
const ACROSS = [
  { start: [260, 340], pivot: [330, 700], turn: 0.5, bend: 0.02 },
  { start: [280, 350], pivot: [360, 720], turn: 0.45, bend: 0.06 },
  { start: [250, 320], pivot: [300, 690], turn: 0.4, bend: 0 },
];
const BACK = [
  { start: [130, 380], pivot: [330, 720], turn: -0.5, bend: 0 },
  { start: [110, 340], pivot: [300, 700], turn: -0.5, bend: 0.05 },
  { start: [150, 330], pivot: [260, 700], turn: -0.45, bend: 0.02 },
];
for (const hand of ["right", "left"]) {
  for (const ms of [160, 280]) {
    const add = (list, want) =>
      list.forEach((g, i) =>
        paths.push({ name: `${want} ${hand} ${ms} ms #${i + 1}`, want, points: thumb({ hand, ms, ...g }) })
      );
    add(CLOSE, "close");
    // The finger to the left asks for the next title; the mirror swaps the two.
    add(ACROSS, hand === "right" ? "next" : "previous");
    add(BACK, hand === "right" ? "previous" : "next");
  }
}
writeFileSync(new URL("./thumb-paths.json", import.meta.url), JSON.stringify(paths).replaceAll('{"name"', '\n{"name"') + "\n");
