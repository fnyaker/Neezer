// Audit (slice weblib03): the sleep timer when the page's timers do not run
// (lib/sleep.js).
//
//   11  the « N minutes » deadline was compared with the clock only inside a
//       page `setInterval`. A backgrounded page's timers are throttled to once
//       a minute, then not run at all — while the audio (and the store updates
//       its progress drives, about four a second) carries on. The deadline is
//       now ALSO checked on every update of the player store, the clock that
//       runs for as long as something plays.
//
// What this does NOT cover, and cannot from the page: a page that is fully
// frozen while the Android app's own player (NativeAudio.kt) plays on. That
// needs the deadline handed to the native player (see the audit report).
import test, { mock } from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;

const { get } = await import("svelte/store");
const S = await import("../src/lib/stores.js");
const Z = await import("../src/lib/sleep.js");

const track = (id) => ({ deezer_id: String(id), title: `T${id}`, duration: 200 });
function playing() {
  S.player.set({
    ...get(S.player),
    queue: [1, 2, 3].map(track),
    index: 1,
    playing: true,
    currentTime: 30,
    seq: 5,
    repeat: "off",
    shuffle: false,
    _orig: null,
  });
}

// A page whose timers never fire: only the clock moves.
function frozenTimers() {
  mock.timers.enable({ apis: ["Date"], now: 1_000_000 });
  const real = globalThis.setInterval;
  globalThis.setInterval = () => 0;
  return () => {
    globalThis.setInterval = real;
    mock.timers.reset();
  };
}

test("11: with the page's timers stalled, the audio's own progress ends the timer", () => {
  const restore = frozenTimers();
  try {
    playing();
    Z.sleepIn(5);
    mock.timers.setTime(1_000_000 + 4 * 60_000);
    S.player.setProgress(60, 200); // the element's timeupdate
    assert.equal(get(S.player).playing, true);
    assert.equal(get(Z.sleepFade), 1);
    mock.timers.setTime(1_000_000 + 5 * 60_000 - 7_500);
    S.player.setProgress(100, 200);
    assert.equal(get(Z.sleepFade), 0.25, "the fade follows the audio's clock too");
    mock.timers.setTime(1_000_000 + 5 * 60_000 + 1);
    S.player.setProgress(108, 200);
    assert.equal(get(S.player).playing, false, "five minutes are up and the music plays on");
    assert.equal(get(Z.sleepTimer), null);
    assert.equal(get(S.player).index, 1, "paused, not stopped: the queue is where it was");
  } finally {
    restore();
  }
});

test("11: a timer that was cancelled no longer listens to the player", () => {
  const restore = frozenTimers();
  try {
    playing();
    Z.sleepIn(5);
    Z.cancelSleep();
    mock.timers.setTime(1_000_000 + 6 * 60_000);
    S.player.setProgress(120, 200);
    assert.equal(get(S.player).playing, true);
    // …and a new, longer one replaces the old deadline instead of adding to it.
    Z.sleepIn(1);
    Z.sleepIn(10);
    mock.timers.setTime(1_000_000 + 6 * 60_000 + 2 * 60_000);
    S.player.setProgress(130, 200);
    assert.equal(get(S.player).playing, true);
    Z.cancelSleep();
  } finally {
    restore();
  }
});
