// Dull sleeves are strengthened, strong ones untouched, grey ones stay grey.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { boostFor, chromaOf, GREY, litChroma, oklab, pictureBoost, STRONG, vivify } from "../src/lib/vibrance.js";
import { accentFor, contrast, fromHex, luminance, ON_ACCENT } from "../src/lib/sillon.js";

const table = JSON.parse(readFileSync(new URL("./data/vibrance.json", import.meta.url)));
const cube = [];
for (let r = 0; r < 256; r += 15) for (let g = 0; g < 256; g += 15) for (let b = 0; b < 256; b += 15) cube.push([r, g, b]);
const hue = ([, a, b]) => (Math.atan2(b, a) * 180) / Math.PI;

test("the shared table (the native app is held to the same one)", () => {
  for (const [c, k] of table.boosts) assert.ok(Math.abs(boostFor(c) - k) < 1e-5, `${c}`);
  for (const { rgb, out, accent } of table.colours) {
    assert.deepEqual(vivify(rgb), out, `${rgb}`);
    assert.equal(accentFor(out), accent, `${rgb}`);
  }
  for (const { pixels, boost } of table.pictures) assert.ok(Math.abs(pictureBoost(pixels.map(litChroma)) - boost) < 1e-5);
});

test("a saturated colour comes out to the byte, a grey one too", () => {
  let strong = 0;
  for (const rgb of cube) {
    const c = chromaOf(rgb);
    if (c < STRONG && c > GREY) continue;
    strong++;
    assert.equal(vivify(rgb), rgb);
  }
  assert.ok(strong > 2000, `${strong} colours`);
});

test("a dull colour gains chroma, never a hue or a lightness", () => {
  let least = Infinity;
  for (const rgb of cube) {
    const before = oklab(rgb);
    const c = Math.hypot(before[1], before[2]);
    if (c >= STRONG || c < 0.02 || luminance(rgb) < 0.01) continue;
    const after = oklab(vivify(rgb));
    const d = Math.abs(((hue(after) - hue(before) + 540) % 360) - 180);
    assert.ok(d < 4, `${rgb}: hue moved ${d.toFixed(1)}°`);
    assert.ok(Math.abs(after[0] - before[0]) < 0.012, `${rgb}: lightness`);
    least = Math.min(least, Math.hypot(after[1], after[2]) / c);
  }
  assert.ok(least > 0.97, `least ${least}`);
});

test("the push only shrinks as colour grows, and never reorders two sleeves", () => {
  let last = 0;
  for (let c = 0.02; c < 0.14; c += 0.001) {
    assert.ok(boostFor(c) <= boostFor(c - 0.0005) + 1e-9 || c < 0.0205, `${c}`);
    assert.ok(c * boostFor(c) >= last - 1e-9, `${c}`);
    last = c * boostFor(c);
  }
});

test("every accent still carries its label", () => {
  for (const rgb of cube) assert.ok(contrast(fromHex(accentFor(vivify(rgb))), fromHex(ON_ACCENT)) >= 4.5, `${rgb}`);
});
