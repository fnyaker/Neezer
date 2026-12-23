// The full-screen player's axis, on what a thumb really draws (data/thumb-paths.mjs):
// a pull down closes with either hand, a title change stays a title change.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { sheetAxis, DOWN_LEAN } from "../src/lib/gesture.js";
import { miniAxis } from "../src/lib/minigesture.js";

const paths = JSON.parse(readFileSync(new URL("./data/thumb-paths.json", import.meta.url)));
const first = (points, rule) => {
  for (const [, x, y] of points) {
    const a = rule(x, y);
    if (a) return a;
  }
  return null;
};
const LOCK = 8; // MobileNowPlaying's AXIS_LOCK
const plain = (x, y) => (Math.max(Math.abs(x), Math.abs(y)) <= LOCK ? null : Math.abs(y) > Math.abs(x) ? "y" : "x");
const wanted = (p) => (p.want === "close" ? "y" : "x");

test("every thumb path goes where it was meant to", () => {
  for (const p of paths) assert.equal(first(p.points, (x, y) => sheetAxis(x, y, LOCK)), wanted(p), p.name);
});

test("the plain diagonal gives pulls down to the cover strip", () => {
  const close = paths.filter((p) => p.want === "close");
  const lost = close.filter((p) => first(p.points, plain) === "x").length;
  // 16 of 20: the reported « ça commence le geste pour changer de son ».
  assert.ok(lost > close.length / 4, `${lost} of ${close.length}`);
});

test("only downward leans; the mini card keeps the plain diagonal", () => {
  assert.equal(sheetAxis(20, 20 * DOWN_LEAN + 1, 8), "y");
  assert.equal(sheetAxis(20, 20 * DOWN_LEAN - 1, 8), "x");
  assert.equal(sheetAxis(20, -19, 8), "x");
  assert.equal(sheetAxis(20, -21, 8), "y");
  assert.equal(sheetAxis(-8, 8, 8), null);
  assert.equal(miniAxis(20, 19), "x");
});
