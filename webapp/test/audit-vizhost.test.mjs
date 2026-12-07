// Audit (slice weblib04): the projector's track meta (lib/viz/host.js).
//
//   01  sendMeta() posts the meta at once, then posts it AGAIN with the cover's
//       dominant colour once that resolves. The colour comes from decoding the
//       cover, so it can come back after the track has changed: skip a track
//       whose cover is slow to fetch and the next one's cover loads first,
//       the old one's answer lands last, and the projector (and the bridge's
//       cache, replayed to every new viewer) shows the PREVIOUS track's title,
//       artist and artwork for as long as the new one plays.
//
// The covers' decode is under the test's control: an `Image` whose load is
// fired by hand, in the order a slow link delivers them.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
const storage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.localStorage = storage;
globalThis.sessionStorage = storage;
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/app/", hash: "", origin: "http://x" } };
globalThis.location = globalThis.window.location;

// Covers decode when the test says so.
const pending = new Map(); // src → img
globalThis.Image = class {
  set src(v) {
    this._src = v;
    pending.set(v, this);
  }
  get src() {
    return this._src;
  }
};
const load = (needle) => {
  for (const [src, img] of pending) {
    if (src.includes(needle)) {
      pending.delete(src);
      img.onload?.();
      return true;
    }
  }
  return false;
};

// One BroadcastChannel: the host's. The test is the projector on the other end.
let chan = null;
globalThis.BroadcastChannel = class {
  constructor() {
    this.sent = [];
    chan = this;
  }
  postMessage(m) {
    this.sent.push(m);
  }
  close() {}
};

const { player } = await import("../src/lib/stores.js");
const setTrack = (t) => player.update((p) => ({ ...p, queue: t ? [t] : [], index: t ? 0 : -1, playing: false }));
const { initVizHost, stopVizHost } = await import("../src/lib/viz/host.js");

const flush = () => new Promise((r) => setTimeout(r, 0));
const metas = () => chan.sent.filter((m) => m.t === "m");
const track = (id, title) => ({ id, title, artist: { name: "a" + id }, album: { title: "al" + id, cover: `http://cdn.x/cover-${id}.jpg` } });

test("01: a late colour for the previous track does not overwrite the current one", async (t) => {
  setTrack(null);
  initVizHost();
  t.after(stopVizHost);
  // A projector says hello.
  chan.onmessage({ data: { t: "hello", id: "v1", lv: 2 } });
  setTrack(track("A", "Titre A"));
  setTrack(track("B", "Titre B"));
  await flush();
  // B's cover is decoded first, then A's (the slow one).
  assert.ok(load("cover-B"), "B's cover decode was asked for");
  await flush();
  assert.ok(load("cover-A"), "A's cover decode was asked for");
  await flush();
  const last = metas().at(-1);
  assert.equal(last.title, "Titre B", `the projector shows ${last.title} while B plays`);
  // And the colour B's own decode produced did reach it.
  assert.ok(metas().some((m) => m.title === "Titre B" && Array.isArray(m.rgb)));
});

test("01: the track ending (nothing current) is not undone by a late colour", async (t) => {
  setTrack(null);
  initVizHost();
  t.after(stopVizHost);
  chan.onmessage({ data: { t: "hello", id: "v2", lv: 2 } });
  setTrack(track("C", "Titre C"));
  setTrack(null);
  await flush();
  assert.ok(load("cover-C"));
  await flush();
  assert.equal(metas().at(-1).title, "");
});

test.after(() => setTimeout(() => process.exit(process.exitCode ?? 0), 50).unref?.());
