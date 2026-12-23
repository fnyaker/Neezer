// « Appareils »: what presence costs, counted over an hour of a fake clock.
//
// Before it, an open page asked nothing of the kind: 0. The server sets the pace
// (neezer/webui/devices.py, whose tests pin the numbers used here); the page
// decides when it has nothing to say at all.
import test, { mock } from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.sessionStorage = globalThis.localStorage;
const target = () => {
  const on = {};
  return {
    addEventListener: (ev, fn) => (on[ev] ||= new Set()).add(fn),
    removeEventListener: (ev, fn) => on[ev]?.delete(fn),
    fire: (ev) => [...(on[ev] || [])].forEach((fn) => fn({})),
  };
};
globalThis.document = { ...target(), hidden: false, visibilityState: "visible" };
globalThis.window = { ...target(), location: { href: "http://x/", hash: "" } };
globalThis.location = window.location;
let pace = 120;
let driven = false;
const told = [];
globalThis.fetch = async (url, init) => {
  if (url === "/api/remote/here") told.push(JSON.parse(init.body));
  return { ok: true, status: 200, json: async () => ({ next: pace, driven, active: false }) };
};
Object.defineProperty(globalThis, "navigator", {
  value: { userAgent: "", sendBeacon: (_u, blob) => (told.push({ away: true, blob }), true) },
  configurable: true,
});

mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"], now: 1.8e12 });
const { player } = await import("../src/lib/stores.js");
const { startHere, stopHere } = await import("../src/lib/remote/here.js");

const flush = async () => {
  for (let i = 0; i < 12; i++) await Promise.resolve();
};
/** One hour, second by second; `each(s)` acts on the way. */
async function hour(each = () => {}, seconds = 3600) {
  for (let s = 0; s < seconds; s++) {
    each(s);
    mock.timers.tick(1000);
    await flush();
  }
}
const q = Array.from({ length: 40 }, (_, i) => ({ id: `t${i}`, title: `T${i}`, duration: 210 }));
async function scene({ next, playing, hidden = false, each }) {
  stopHere();
  mem.clear();
  pace = next;
  document.hidden = false;
  if (playing) player.playQueue(q, 0);
  else player.update((s) => ({ ...s, queue: [], index: -1, playing: false }));
  told.length = 0;
  startHere(() => false);
  await hour(() => {}, 5);
  if (hidden) {
    document.hidden = true;
    document.fire("visibilitychange");
  }
  await hour(each);
  return told.length;
}
const album = (s) => s % 210 === 209 && player.next();

test("one device, playing for an hour: about thirty words", async () => {
  const n = await scene({ next: 120, playing: true, each: album });
  console.log(`# one device, playing: ${n}/h`);
  assert.ok(n >= 30 && n <= 48, String(n));
});

test("two devices, one playing in the background: every 20 s and at each title", async () => {
  const n = await scene({ next: 20, playing: true, hidden: true, each: album });
  console.log(`# two devices, playing: ${n}/h`);
  assert.ok(n >= 175 && n <= 200, String(n));
});

test("screen off on a mobile link: once a minute", async () => {
  const n = await scene({ next: 60, playing: true, hidden: true, each: album });
  console.log(`# phone, screen off, mobile link: ${n}/h`);
  assert.ok(n >= 60 && n <= 80, String(n));
});

test("open but silent and untouched: it stops after ten minutes", async () => {
  const n = await scene({ next: 20, playing: false });
  console.log(`# silent, on screen, untouched: ${n}/h`);
  assert.ok(n <= 32, String(n));
});

test("silent and out of sight: one last word, then nothing", async () => {
  const n = await scene({ next: 20, playing: false, hidden: true });
  console.log(`# silent, hidden: ${n - 1}/h after the first word`);
  assert.equal(n, 2);
  assert.equal(told[1].away, true);
});

test("a second tab of the same browser says nothing while the first one plays", async () => {
  await scene({ next: 20, playing: true, each: album });
  const mine = JSON.parse(mem.get("remote.here.tab"));
  assert.equal(mine.playing, true);
  // Another tab took the word, playing: this one, silent, must not answer for it.
  player.pause();
  mem.set("remote.here.tab", JSON.stringify({ tab: "other", playing: true, at: Date.now() }));
  await hour(() => {}, 2);
  told.length = 0;
  await hour((s) => s % 100 === 0 && mem.set("remote.here.tab", JSON.stringify({ tab: "other", playing: true, at: Date.now() })), 300);
  assert.equal(told.length, 0);
});

test("what is told is what the list shows, and nothing private", async () => {
  await scene({ next: 20, playing: true });
  assert.deepEqual(Object.keys(told[0]).sort(), [
    "device", "duration", "far", "kind", "label", "muted", "p", "playing", "repeat", "shuffle", "track", "volume",
  ]);
  stopHere();
  told.length = 0;
  await hour(() => {}, 600);
  assert.equal(told.length, 0, "signed out: not a word");
});
