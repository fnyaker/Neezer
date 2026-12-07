// Audit weblib02-03: `lib/gesture.js#settle` told its caller when the spring
// LANDED and nothing when it was interrupted. A caller that put its cleanup in
// `done` alone (TrackRow: `settling = false`, `dx = 0`) was left mid-way for
// good: the row stayed 35 px out with its action band showing, its CSS
// transition off, until that very row was swiped again.
//
// The cancel cannot simply call `done`: `done` means "landed on the target",
// and the phone player's handlers assign the target there (`dragY = 0`,
// `reveal = to`) — a finger re-grabbing a settling sheet would teleport it
// (MobileNowPlaying measures the new drag from where the sheet IS). So a settle
// now ends exactly once, one of two ways: `done()` when it lands, `cancelled(v)`
// with the value it stopped at when it is interrupted; and the interruption can
// ask for the landing itself (`cancel({ land: true })`).
import test from "node:test";
import assert from "node:assert/strict";

// rAF by hand: the frames this test hands out are the frames the spring gets.
let frames = [];
let clock = 0;
globalThis.performance = { now: () => clock };
globalThis.requestAnimationFrame = (fn) => {
  frames.push(fn);
  return frames.length;
};
globalThis.cancelAnimationFrame = (id) => {
  frames[id - 1] = null;
};
function frame(ms) {
  clock += ms;
  const due = frames;
  frames = [];
  for (const fn of due) if (fn) fn(clock);
}

const { settle } = await import("../src/lib/gesture.js");

function row() {
  // TrackRow's state, and the cleanup it needs whichever way the settle ends.
  const s = { dx: 60, settling: true, landed: 0, interrupted: 0, at: null };
  const end = () => (s.settling = false);
  const cancel = settle({
    from: 60,
    to: 0,
    apply: (x) => (s.dx = x),
    done: () => {
      s.landed++;
      s.dx = 0;
      end();
    },
    cancelled: (x) => {
      s.interrupted++;
      s.at = x;
      end();
    },
  });
  return { s, cancel };
}

test("03: an interrupted settle tells its caller, once, where it stopped", () => {
  const { s, cancel } = row();
  frame(16);
  frame(16);
  frame(16);
  assert.ok(s.dx > 0 && s.dx < 60, `mid-way, got ${s.dx}`);
  const at = s.dx;
  cancel(); // the finger lands on the row again
  assert.equal(s.interrupted, 1, "the caller is told");
  assert.equal(s.at, at, "with the value on screen");
  assert.equal(s.settling, false, "so its cleanup runs: the row is not left `settling`");
  assert.equal(s.dx, at, "and nothing moved: the new gesture continues from there");
  assert.equal(s.landed, 0, "an interruption is not a landing");
  cancel();
  frame(16);
  frame(5000);
  assert.equal(s.interrupted, 1, "once");
  assert.equal(s.landed, 0, "and the spring is dead: no late `done`");
});

test("03: an interruption may ask for the landing: the target is written and `done` runs", () => {
  const { s, cancel } = row();
  frame(16);
  cancel({ land: true }); // a recycled row: it must be at rest NOW
  assert.equal(s.dx, 0);
  assert.equal(s.landed, 1);
  assert.equal(s.interrupted, 0);
  assert.equal(s.settling, false);
  cancel({ land: true });
  frame(5000);
  assert.equal(s.landed, 1, "once");
});

test("03: a settle that landed has nothing left to cancel", () => {
  const { s, cancel } = row();
  for (let i = 0; i < 400 && s.landed === 0; i++) frame(16);
  assert.equal(s.landed, 1, "it lands on its own");
  assert.equal(s.dx, 0);
  cancel();
  cancel({ land: true });
  assert.equal(s.interrupted, 0, "no `cancelled` after `done`");
  assert.equal(s.landed, 1, "and no second `done`");
});

test("03: a caller that gives no `cancelled` keeps what it had: a cancel is silent", () => {
  // The phone player and the recap cards handle their own interruption; their
  // `done` assigns the target, so it must not run on a plain cancel.
  let landed = 0;
  let y = 300;
  const cancel = settle({ from: 300, to: 0, apply: (v) => (y = v), done: () => (landed++, (y = 0)) });
  frame(16);
  frame(16);
  const at = y;
  cancel();
  frame(5000);
  assert.equal(landed, 0);
  assert.equal(y, at, "the sheet stays under the finger");
});

test("03: under reduced motion the settle has landed before it returns", () => {
  let landed = 0;
  let stopped = 0;
  let x = 60;
  const cancel = settle({
    from: 60, to: 0, reduce: true,
    apply: (v) => (x = v), done: () => landed++, cancelled: () => stopped++,
  });
  assert.equal(x, 0);
  assert.equal(landed, 1);
  cancel();
  cancel({ land: true });
  assert.equal(landed, 1);
  assert.equal(stopped, 0);
});
