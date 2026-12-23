// The one slider's arithmetic (src/lib/slider.js): the values it may rest on,
// what a hand and a key mean, and a thumb that never teleports nor overshoots.
import test from "node:test";
import assert from "node:assert/strict";
import { FOLLOW, GLIDE, evenly, fraction, keyed, settled, springStep, stopsOf, valueAt } from "../src/lib/slider.js";

const HOURS = { min: 1, max: 12, step: 1 };
const VOLUME = { min: 0, max: 1, step: 0.01 };
const LEVEL = { min: 0, max: 1, step: 0.01, presets: [0.875, 0, 0.375, 0.625] };

test("a value between two stops means the nearest, a fine step is continuous", () => {
  const hours = stopsOf(HOURS);
  assert.equal(hours.length, 12);
  assert.equal(valueAt(6.4, HOURS, hours), 6);
  assert.equal(valueAt(6.6, HOURS, hours), 7);
  assert.equal(stopsOf(VOLUME), null);
  assert.equal(valueAt(0.123456, VOLUME, null), 0.12);
  assert.equal(valueAt(0.30000000000000004, VOLUME, null), 0.3);
  assert.deepEqual(stopsOf(LEVEL), [0, 0.375, 0.625, 0.875]);
  assert.equal(valueAt(0.49, LEVEL, stopsOf(LEVEL)), 0.375);
  assert.equal(valueAt(0.51, LEVEL, stopsOf(LEVEL)), 0.625);
  assert.equal(valueAt(1, LEVEL, stopsOf(LEVEL)), 0.875);
  assert.equal(valueAt(NaN, VOLUME, null), 0);
});

test("a key goes to the next stop, and an old value between two is not skipped over", () => {
  const stops = stopsOf(LEVEL);
  assert.equal(keyed("ArrowRight", 0.375, LEVEL, stops), 0.625);
  assert.equal(keyed("ArrowLeft", 0.375, LEVEL, stops), 0);
  assert.equal(keyed("ArrowRight", 0.35, LEVEL, stops), 0.375);
  assert.equal(keyed("ArrowLeft", 0.4, LEVEL, stops), 0.375);
  assert.equal(keyed("End", 0.375, LEVEL, stops), 0.875);
  assert.equal(keyed("ArrowRight", 0.875, LEVEL, stops), 0.875);
  assert.equal(keyed("ArrowUp", 0.5, VOLUME, null), 0.51);
  assert.equal(keyed("PageDown", 0.5, VOLUME, null), 0.4);
  assert.equal(keyed("a", 0.5, VOLUME, null), null);
  // A title of 3 min 35: an arrow is a second, a page a tenth of the title.
  const TITLE = { min: 0, max: 215, step: 1 };
  assert.equal(keyed("ArrowRight", 60, TITLE, null), 61);
  assert.equal(keyed("PageUp", 60, TITLE, null), 82);
});

test("the thumb never teleports, never overshoots, and lands on the same curve at any frame rate", () => {
  for (const k of [FOLLOW, GLIDE]) {
    for (const fps of [30, 60, 120]) {
      const s = { x: 0, v: 0 };
      let biggest = 0;
      let frames = 0;
      while (!settled(s, 1)) {
        const before = s.x;
        springStep(s, 1, 1 / fps, k);
        biggest = Math.max(biggest, s.x - before);
        assert.ok(s.x >= before - 1e-12 && s.x <= 1 + 1e-9, "monotone, no overshoot");
        assert.ok(++frames < fps, "within a second");
      }
      if (k === GLIDE && fps >= 60) assert.ok(biggest < 0.2, `one frame drew ${biggest} of the rail`);
    }
  }
  const slow = { x: 0, v: 0 };
  const fast = { x: 0, v: 0 };
  springStep(slow, 1, 0.1, GLIDE);
  for (let i = 0; i < 12; i++) springStep(fast, 1, 0.1 / 12, GLIDE);
  assert.ok(Math.abs(slow.x - fast.x) < 1e-9);
});

test("a target that moves keeps the thumb's speed", () => {
  const s = { x: 0, v: 0 };
  for (let i = 0; i < 4; i++) springStep(s, 0.5, 1 / 60, GLIDE);
  const speed = s.v;
  springStep(s, 0.9, 1e-6, GLIDE);
  assert.ok(Math.abs(s.v - speed) < 0.05 * speed + 0.01);
});

test("a rail of no length has no position", () => {
  assert.equal(fraction(3, 0, 0), 0);
  assert.equal(fraction(-3, 0, 10), 0);
  assert.equal(fraction(5, 0, 10), 0.5);
});

test("evenly spaced values, and an old one between its neighbours", () => {
  const sizes = [256, 512, 1024, 2048, 4096];
  assert.deepEqual(sizes.map((v) => evenly(v, sizes)), [0, 1, 2, 3, 4]);
  assert.equal(evenly(768, sizes), 1.5);
  assert.equal(evenly(1, sizes), 0);
  assert.equal(evenly(9000, sizes), 4);
});
