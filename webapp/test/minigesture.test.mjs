// The phone's collapsed player card: the gesture table (lib/minigesture.js).
// Left = next, right = previous, up = open (Spotify, YouTube Music, Apple Music);
// the axis is decided once, by the dominant one past the slop.
import { test } from "node:test";
import assert from "node:assert/strict";
import { MINI, miniAxis, miniRelease, miniFollow, miniFade } from "../src/lib/minigesture.js";

test("nothing is decided inside the slop", () => {
  assert.equal(miniAxis(5, -9), null);
  assert.equal(miniAxis(-10, 10), null);
});

test("the dominant axis wins once the slop is crossed; a diagonal is vertical", () => {
  assert.equal(miniAxis(-14, 6), "x");
  assert.equal(miniAxis(6, -14), "y");
  assert.equal(miniAxis(12, -12), "y");
});

test("a swipe left is next, a swipe right is previous", () => {
  assert.equal(miniRelease({ axis: "x", pastX: -70, vx: -0.1 }), "next");
  assert.equal(miniRelease({ axis: "x", pastX: 70, vx: 0.1 }), "prev");
});

test("a short slow sideways drag changes nothing", () => {
  assert.equal(miniRelease({ axis: "x", pastX: -40, vx: -0.15 }), null);
  assert.equal(miniRelease({ axis: "x", pastX: 40, vx: 0.15 }), null);
});

test("a quick flick skips whatever the distance", () => {
  assert.equal(miniRelease({ axis: "x", pastX: -12, vx: -1.2 }), "next");
  assert.equal(miniRelease({ axis: "x", pastX: 12, vx: 1.2 }), "prev");
});

test("a flick back cancels even past the distance", () => {
  assert.equal(miniRelease({ axis: "x", pastX: -70, vx: 0.9 }), null);
  assert.equal(miniRelease({ axis: "y", pastY: -30, vy: 0.6 }), null);
});

test("a horizontal gesture never opens, a vertical one never skips", () => {
  for (const vx of [-2, 0, 2]) {
    assert.notEqual(miniRelease({ axis: "x", pastX: -80, pastY: -200, vx, vy: -2 }), "open");
    assert.equal(miniRelease({ axis: "y", pastX: -200, pastY: -80, vx, vy: -2 }), "open");
  }
});

test("a short pull up or a quick flick up opens; a pull down does nothing", () => {
  assert.equal(miniRelease({ axis: "y", pastY: -MINI.OPEN_PX, vy: -0.05 }), "open");
  assert.equal(miniRelease({ axis: "y", pastY: -4, vy: -0.5 }), "open");
  assert.equal(miniRelease({ axis: "y", pastY: -10, vy: -0.1 }), null);
  assert.equal(miniRelease({ axis: "y", pastY: 40, vy: 0.3 }), null);
  assert.equal(miniRelease({ axis: null }), null);
});

test("the follow is 1:1, then a rubber band, then capped; the fade follows it", () => {
  assert.equal(miniFollow(-35), -35);
  assert.equal(miniFollow(64), 64);
  assert.equal(miniFollow(84), 64 + 20 * MINI.BAND);
  assert.equal(miniFollow(-400), -MINI.MAX_FOLLOW);
  assert.equal(miniFollow(0), 0);
  assert.equal(miniFade(0), 1);
  assert.equal(miniFade(MINI.MAX_FOLLOW), 1 - MINI.FADE);
});
