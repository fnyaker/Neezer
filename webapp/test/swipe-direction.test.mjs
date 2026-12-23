// The swipes that change the title go the same way everywhere (lib/swipe.js).
// The table is shared with the native app's NzSwipeTest and CarGesturesTest.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { swipeStep } from "../src/lib/swipe.js";
import { miniRelease } from "../src/lib/minigesture.js";

const table = JSON.parse(readFileSync(new URL("./data/swipe-direction.json", import.meta.url)));

test("left is the next title by default, on the strip and on the card", () => {
  for (const { finger, inverted, asks, entersFrom } of table.swipes) {
    const dir = finger === "left" ? -1 : 1;
    const step = asks === "next" ? 1 : -1;
    assert.equal(swipeStep(dir, inverted), step, `${finger}, inverted ${inverted}`);
    assert.equal(miniRelease({ axis: "x", pastX: dir * 80, inverted }), step > 0 ? "next" : "prev");
    // What the finger pulls in comes from the side it leaves: the strip lays
    // the title it asks for out on that side.
    const sense = swipeStep(-1, inverted);
    assert.equal(step * sense > 0 ? "right" : "left", entersFrom);
  }
});

test("the option is off for a device that never chose, the Android shell is told", async () => {
  const told = [];
  const kept = new Map();
  globalThis.localStorage = {
    getItem: (k) => kept.get(k) ?? null,
    setItem: (k, v) => kept.set(k, String(v)),
    removeItem: (k) => kept.delete(k),
  };
  globalThis.NSNative = { setSwipeInverted: (v) => told.push(v) };
  const { swipeInverted } = await import("../src/lib/stores.js");
  swipeInverted.set(true);
  assert.deepEqual(told, [false, true]);
  delete globalThis.NSNative;
});
