// Audit weblib02-02 / -06: the page's index of downloads against the files the
// Android app keeps (lib/offline.js ↔ lib/nativeoffline.js ↔ OfflineStore.kt).
//
// The bridge answers "[]" for three different things: nothing stored, a page it
// does not trust at that instant (`MainActivity.offList`: `if (!allowed()) "[]"`)
// and a directory it could not read (`OfflineStore.list`: `listFiles()` null).
// The page took all three for "every file is gone", forgot every record, and at
// the next launch dropped the files nobody listed any more. An answer that is
// empty, missing or unreadable is not a verdict: nothing is forgotten on it.
import test from "node:test";
import assert from "node:assert/strict";
import { fakeIndexedDB } from "./fakeidb.mjs";

globalThis.window = { addEventListener() {}, location: { href: "http://srv/app/", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
const savedRows = new Map();
savedRows.set("auth.user", JSON.stringify({ name: "bench" }));
globalThis.localStorage = {
  getItem: (k) => (savedRows.has(k) ? savedRows.get(k) : null),
  setItem: (k, v) => savedRows.set(k, String(v)),
  removeItem: (k) => savedRows.delete(k),
};
const idb = fakeIndexedDB();
globalThis.indexedDB = idb;
let gainGate = null; // when set, the gain request waits on it
globalThis.fetch = async (url) => {
  if (String(url).includes("/stream/"))
    return new Response(new Uint8Array(3000), { headers: { "Content-Type": "audio/flac" } });
  if (gainGate && /gain/.test(String(url))) await gainGate;
  return new Response("", { status: 404 });
};

const { get } = await import("svelte/store");
const { activeOwner } = await import("../src/lib/account.js");
const S = await import("../src/lib/stores.js");
const N = await import("../src/lib/nativeoffline.js");
const offline = await import("../src/lib/offline.js");
// Node has a `navigator` with no `onLine`: say the link is up, as on a phone.
(await import("../src/lib/net.js")).online.set(true);

const U = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}`;
const rows = (store) => idb.dbs.get("nsupy-offline").stores.get(store).rows;
const track = (n) => ({ id: U(n), title: "T" + n, duration: 100, gain: -6, album: null, artist: { name: "A" } });

/** The app: files by key, and a list that can lie the ways the bridge does. */
function app({ list = null } = {}) {
  const files = new Map();
  const parts = new Map();
  const calls = [];
  const state = { list };
  window.NSNative = {
    bridgeVersion: () => 5,
    offAvailable: () => true,
    offDownload(key) {
      setTimeout(() => {
        files.set(key, { bytes: new Uint8Array(2000), type: "audio/flac" });
        window.__nsOffline({ id: key, st: "done", size: 2000, type: "audio/flac" });
      }, 1);
      return true;
    },
    offPut(key, offset, b64) {
      const prev = offset === 0 ? new Uint8Array(0) : parts.get(key);
      if (!prev || prev.length !== offset) return false;
      const add = Uint8Array.from(atob(b64), (c) => c.charCodeAt(0));
      const next = new Uint8Array(prev.length + add.length);
      next.set(prev);
      next.set(add, prev.length);
      parts.set(key, next);
      return true;
    },
    offCommit(key, type) {
      const p = parts.get(key);
      if (!p) return -1;
      files.set(key, { bytes: p, type });
      parts.delete(key);
      return p.length;
    },
    offRemove: (key) => {
      calls.push(["remove", key]);
      files.delete(key);
    },
    offClear: () => files.clear(),
    offList: () => {
      if (state.list) return state.list();
      return JSON.stringify([...files].map(([id, f]) => ({ id, type: f.type, size: f.bytes.length })));
    },
    offFree: () => 1e12,
  };
  N.resetNativeOffline();
  return { files, calls, state };
}

function seed(n) {
  rows("meta").set(U(n), {
    id: U(n), owner: activeOwner(), native: true, quality: "FLAC", size: 2000,
    track: { id: U(n), title: "T" + n }, addedAt: 1, lastPlayedAt: 1,
  });
}

async function fresh() {
  await offline.loadOfflineIndex(); // opens the database
  rows("meta").clear();
  rows("audio").clear();
}

const answers = [
  ["an empty list", () => "[]"],
  ["a bridge that throws", () => { throw new Error("dead object"); }],
  ["text that is not JSON", () => "<html>"],
  ["JSON that is not a list", () => "{}"],
  ["no answer at all", () => null],
];

for (const [name, list] of answers) {
  test(`02: ${name} forgets no download and drops no file`, async () => {
    const { files, calls, state } = app();
    await fresh();
    for (let n = 1; n <= 300; n++) {
      seed(n);
      files.set(U(n), { bytes: new Uint8Array(2000), type: "audio/flac" });
    }
    state.list = list;
    await offline.loadOfflineIndex();
    assert.equal(rows("meta").size, 300, "every record is still there");
    assert.equal(get(S.downloads).size, 300, "and still shown as downloaded");
    assert.equal(calls.filter((c) => c[0] === "remove").length, 0, "no file removed");
    // The files are there: the downloads must still PLAY from the app.
    assert.equal(await offline.getObjectURL(U(7)), `http://srv/__nsoffline/${U(7)}`);

    // The next launch, with the bridge answering again: nothing was lost.
    state.list = null;
    N.resetNativeOffline();
    await offline.loadOfflineIndex();
    assert.equal(files.size, 300, "300 files before, 300 after");
    assert.equal(rows("meta").size, 300);
    assert.equal(calls.filter((c) => c[0] === "remove").length, 0);
  });
}

test("02: a list that names other files is a verdict: the record whose file is gone is forgotten", async () => {
  const { files, calls } = app();
  await fresh();
  seed(1);
  seed(2);
  files.set(U(1), { bytes: new Uint8Array(2000), type: "audio/flac" });
  files.set(U(90), { bytes: new Uint8Array(5), type: "audio/flac" }); // never recorded
  await offline.loadOfflineIndex();
  assert.equal(rows("meta").has(U(2)), false, "its file is positively not there");
  assert.ok(rows("meta").has(U(1)));
  assert.deepEqual(calls, [["remove", U(90)]], "and the file nobody lists is dropped");
});

test("02: with no record at all, an empty list is simply an empty store", async () => {
  const { calls } = app();
  await fresh();
  await offline.loadOfflineIndex();
  assert.equal(get(S.downloads).size, 0);
  assert.equal(calls.length, 0);
});

test("06: a file whose record is being written is not taken for an orphan", async () => {
  const { files, calls } = app();
  await fresh();
  seed(1);
  files.set(U(1), { bytes: new Uint8Array(2000), type: "audio/flac" });
  await offline.loadOfflineIndex();
  // The download is done in the app; the page is still fetching the gain
  // before it writes the record. The index is reloaded in that window.
  let open;
  gainGate = new Promise((r) => (open = r));
  const t = { ...track(50), gain: undefined };
  const dl = offline.downloadTrack(t, "FLAC");
  await new Promise((r) => setTimeout(r, 20));
  assert.ok(files.has(U(50)), "the app has the file");
  assert.equal(rows("meta").has(U(50)), false, "the record is not written yet");
  await offline.loadOfflineIndex();
  assert.equal(calls.some((c) => c[0] === "remove" && c[1] === U(50)), false, "the file is left alone");
  open();
  gainGate = null;
  assert.equal(await dl, true);
  assert.ok(files.has(U(50)) && rows("meta").has(U(50)), "a record AND its file");
});

function seedBlob(n, size) {
  rows("meta").set(U(n), {
    id: U(n), owner: activeOwner(), quality: "FLAC", size,
    track: { id: U(n), title: "T" + n }, addedAt: 1, lastPlayedAt: 1,
  });
  rows("audio").set(U(n), { id: U(n), blob: new Blob([new Uint8Array(size)], { type: "audio/flac" }) });
}

test("06: a download removed while it moves to the app does not come back", async () => {
  const { files } = app();
  await fresh();
  seedBlob(60, 3 * 768 * 1024); // three pieces: time to remove it mid-move
  await offline.loadOfflineIndex();
  const move = offline.moveDownloadsToApp();
  await new Promise((r) => setTimeout(r, 5));
  assert.equal(await offline.removeTrack(U(60)), true);
  await move;
  assert.equal(rows("meta").has(U(60)), false, "the record the person removed is not written again");
  assert.equal(files.has(U(60)), false, "and the app does not keep a file nobody lists");
  assert.equal(get(S.downloads).has(U(60)), false);
});

test("06: one record that cannot move does not block the ones after it", async () => {
  const { files } = app();
  await fresh();
  seedBlob(70, 0); // an empty Blob: the app cannot commit it, ever
  seedBlob(71, 4096);
  seedBlob(72, 4096);
  await offline.loadOfflineIndex();
  assert.equal(await offline.moveDownloadsToApp(), 2, "the two good ones moved (0 before)");
  assert.ok(files.has(U(71)) && files.has(U(72)));
  assert.equal(rows("meta").get(U(71)).native, true);
  assert.ok(rows("audio").has(U(70)), "the one that could not move is left exactly as it was");
});
