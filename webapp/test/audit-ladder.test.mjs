// Audit weblib02-04: one rung of the load ladder (lib/ladder.js) that never
// settles — a cover request left open by a link that froze — held every rung
// after it for the whole track: no tempo or genre for the animation, no silence
// bounds for the crossfade, the play not counted by that rung. A rung now has a
// budget: past it the next one starts, and the slow one is left to finish.
import test, { mock } from "node:test";
import assert from "node:assert/strict";

const { TIER, audioReady, beginTrack, whenReady, RUNG_BUDGET_MS } = await import("../src/lib/ladder.js");

const flush = async () => {
  for (let i = 0; i < 6; i++) await new Promise((r) => setImmediate(r));
};
async function advance(ms) {
  for (let t = 0; t < ms; t += 250) {
    mock.timers.tick(250);
    await flush();
  }
}

test("04: a rung that hangs gives way after its budget, and its work is not dropped", async () => {
  mock.timers.enable({ apis: ["setTimeout"] });
  try {
    const ran = [];
    let release;
    const hung = new Promise((r) => (release = r));
    beginTrack("h1");
    whenReady(TIER.ART, async () => {
      ran.push("art:start");
      await hung;
      ran.push("art:done");
    });
    whenReady(TIER.VERDICT, () => ran.push("verdict"));
    whenReady(TIER.EXTRA, () => ran.push("extra"));
    audioReady("h1");
    await flush();
    assert.deepEqual(ran, ["art:start"]);

    await advance(RUNG_BUDGET_MS - 500);
    assert.deepEqual(ran, ["art:start"], "inside its budget a rung is still waited for: one at a time");

    await advance(1000);
    assert.deepEqual(ran, ["art:start", "verdict", "extra"], "past it, the rest of the track's work runs");

    release(); // the frozen request finally answers
    await flush();
    assert.deepEqual(ran, ["art:start", "verdict", "extra", "art:done"], "and the slow rung still finishes");
    console.log(`# a hung rung holds the next ones ${RUNG_BUDGET_MS} ms (for the whole track before)`);
  } finally {
    beginTrack(null);
    mock.timers.reset();
  }
});

test("04: a slow rung that does finish still keeps the next one behind it", async () => {
  mock.timers.enable({ apis: ["setTimeout"] });
  try {
    const ran = [];
    beginTrack("h2");
    whenReady(TIER.ART, async () => {
      ran.push("art:start");
      await new Promise((r) => setTimeout(r, 2000));
      ran.push("art:done");
    });
    whenReady(TIER.VERDICT, () => ran.push("verdict"));
    audioReady("h2");
    await advance(1500);
    assert.deepEqual(ran, ["art:start"]);
    await advance(750);
    assert.deepEqual(ran, ["art:start", "art:done", "verdict"]);
    // The budget of the finished rung is gone: nothing fires later.
    await advance(RUNG_BUDGET_MS * 2);
    assert.deepEqual(ran, ["art:start", "art:done", "verdict"]);
  } finally {
    beginTrack(null);
    mock.timers.reset();
  }
});

test("04: a skip while a rung hangs ends the wait at once: nothing of the old track runs", async () => {
  mock.timers.enable({ apis: ["setTimeout"] });
  try {
    const ran = [];
    beginTrack("h3");
    whenReady(TIER.ART, () => new Promise(() => {}));
    whenReady(TIER.VERDICT, () => ran.push("old verdict"));
    audioReady("h3");
    await flush();
    beginTrack("h4");
    whenReady(TIER.ART, () => ran.push("new art"));
    audioReady("h4");
    await advance(RUNG_BUDGET_MS * 2);
    assert.deepEqual(ran, ["new art"]);
  } finally {
    beginTrack(null);
    mock.timers.reset();
  }
});
