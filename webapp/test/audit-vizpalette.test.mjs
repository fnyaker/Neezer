// Audit (slice weblib04): the bars' palette reading the cover decoder's zones
// (lib/viz/palette.js).
//
//   03  The one decoder (lib/coverpalette.js#analysePixels) answers in BYTES:
//       every channel goes through clamp8, an integer 0..255, and its only
//       caller (Visualizer.svelte → zonesOfPalette → setZones) passes that on.
//       zoneRgbOf "tolerated 0..1 floats" by guessing: max ≤ 1 meant floats. A
//       black sleeve's zone is exactly that — [1, 1, 1], [1, 0, 1] — and was
//       multiplied by 255: a black border drew the LIGHTEST bead of the row,
//       a near-black with one unit of chroma a full magenta.
//       And the hue of a near-black is noise either way: HSL saturation is
//       (max-min)/(max+min), so [1, 0, 1] has s = 1. A zone (or a dominant
//       colour) with almost no CHROMA has no hue of its own and borrows the
//       sleeve's — the rule already written for a grey band.
import test from "node:test";
import assert from "node:assert/strict";
import { createPalette } from "../src/lib/viz/palette.js";

const frame = {
  features: { level: 0.5, percussivity: 0.5, chordChange: 0 },
  beat: { locked: true, period: 0.5, beatsPerBar: 4 },
  energy: { sub: 1, bass: 1, lowMid: 1, mid: 1, high: 1, air: 1 },
};
const hueDist = (a, b) => Math.abs((((a - b) % 360) + 540) % 360 - 180);
const at = (pal, t) => {
  const c = [0, 0, 0];
  pal.colourAt(t, c);
  return c;
};

test("03: a black zone in bytes is a deep bead, not the lightest one", () => {
  const pal = createPalette("cover");
  pal.setCover([30, 80, 220]);
  pal.setZones([
    [1, 1, 1],
    [1, 1, 1],
    [1, 1, 1],
  ]);
  pal.update(frame, 1 / 60);
  const black = at(pal, 0.5);
  const white = createPalette("cover");
  white.setCover([30, 80, 220]);
  white.setZones([
    [254, 254, 254],
    [254, 254, 254],
    [254, 254, 254],
  ]);
  white.update(frame, 1 / 60);
  const w = at(white, 0.5);
  assert.ok(black[2] < w[2] - 0.1, `a black sleeve's bead (L ${black[2].toFixed(3)}) is deeper than a white one's (L ${w[2].toFixed(3)})`);
  assert.ok(black[2] <= 0.501, `black reads as the row's deepest value, got L ${black[2].toFixed(3)}`);
});

test("03: a near-black zone has no hue of its own: it borrows the sleeve's", () => {
  const pal = createPalette("cover");
  pal.setCover([30, 80, 220]); // a blue sleeve, hue ≈ 222°
  pal.setZones([
    [1, 0, 1],
    [2, 0, 3],
    [0, 1, 0],
  ]);
  pal.update(frame, 1 / 60);
  for (const t of [0, 0.5, 1]) {
    const c = at(pal, t);
    assert.ok(hueDist(c[0], 222) < 6, `a black border walks ${c[0].toFixed(0)}° at ${t}, not the sleeve's blue`);
  }
});

test("03: a near-black dominant colour is hueless (the accent), like a grey one", () => {
  const pal = createPalette("cover");
  pal.setCover([2, 0, 3]);
  pal.setZones([
    [128, 128, 128],
    [128, 128, 128],
    [128, 128, 128],
  ]);
  pal.update(frame, 1 / 60);
  const c = at(pal, 0.5);
  assert.ok(hueDist(c[0], 73.8) < 1, `a black sleeve's grey band walks ${c[0].toFixed(0)}°, not the accent`);
});

test("03: real colours, dark ones included, keep their own hue", () => {
  const pal = createPalette("cover");
  pal.setCover([250, 150, 40]);
  pal.setZones([
    [30, 80, 220],
    [10, 10, 40], // a dark navy: dark, but a colour
    [40, 200, 120],
  ]);
  pal.update(frame, 1 / 60);
  assert.ok(hueDist(at(pal, 0)[0], 222) < 3);
  assert.ok(hueDist(at(pal, 0.5)[0], 240) < 3, `navy walks ${at(pal, 0.5)[0]}`);
  assert.ok(hueDist(at(pal, 1)[0], 151) < 3);
});
