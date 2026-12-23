// When the player docks beside the page, and how wide (lib/dock.js).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DOCK_MIN_W, DOCK_MIN_H, DOCK_MQ, PAGE_MIN, dockSteps, dockPick, nearestStep } from "../src/lib/dock.js";

const widths = (w, h = 1080) => dockSteps(w, h).map((s) => s.width);

test("laptops and phones keep their layout", () => {
  for (const [w, h] of [[390, 844], [1280, 720], [1440, 900], [1512, 982], [1536, 864], [1728, 1117], [1799, 1080], [2560, 600]])
    assert.equal(dockPick(w, h, "wide"), null, `${w}x${h}`);
});

test("each screen's own width, and the wider ones it offers", () => {
  assert.deepEqual(widths(1920), [460, 788]);
  assert.deepEqual(widths(2560), [460, 1280, 1428]);
  assert.deepEqual(widths(3440, 1440), [460, 1720, 2202]);
  assert.equal(dockPick(1920, 1080, "auto").id, "one");
  for (const w of [2293, 2560, 2752, 3440, 3840]) {
    const own = dockPick(w, 1080, "auto");
    assert.equal(own.id, "half", String(w));
    assert.equal(own.width, Math.min(Math.round(w / 2), w - 232 - PAGE_MIN));
  }
});

test("the page never gets narrower than a laptop's, whatever is asked", () => {
  for (let w = DOCK_MIN_W; w <= 5120; w += 7)
    for (const choice of ["auto", "one", "half", "wide", "?"]) {
      const { width } = dockPick(w, 1080, choice);
      assert.ok(w - 232 - width >= PAGE_MIN, `${w} ${choice}: ${width}`);
    }
});

test("a choice a window has no room for falls back, and is not lost", () => {
  assert.equal(dockPick(1800, 1080, "wide").width, 460);
  assert.equal(dockPick(3440, 1440, "wide").id, "wide");
});

test("a dragged edge takes the nearest step", () => {
  const steps = dockSteps(3440, 1440);
  assert.equal(nearestStep(steps, 0).id, "one");
  assert.equal(nearestStep(steps, 1500).id, "half");
  assert.equal(nearestStep(steps, 3000).id, "wide");
});

test("the first frame and the media query use the same two numbers", () => {
  const boot = readFileSync(new URL("../public/theme-boot.js", import.meta.url), "utf8");
  for (const n of [DOCK_MIN_W, DOCK_MIN_H]) {
    assert.ok(boot.includes(String(n)), `theme-boot.js: ${n}`);
    assert.ok(DOCK_MQ.includes(`${n}px`), `DOCK_MQ: ${n}`);
  }
});
