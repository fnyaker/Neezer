// Audit (slice weblib03): the play cache after a change of quality, and what
// its eviction pass costs (lib/playcache.js).
//
//   13  an entry is keyed by track; the quality is only a field. The player
//       refuses a copy at another quality while online — but the prefetch took
//       that copy for "already here" and never replaced it: after a change of
//       quality every recently played title started cold at each « suivant ».
//       A stale copy is now fetched again and REPLACES the old one (its bytes
//       are given back to the running total).
//   O1  `enforce()` read both stores in full (two getAll, every record cloned)
//       after every prefetch and at every track start. It is skipped while the
//       running total says the cache fits.
//
// A fake IndexedDB and a fake stream, like test/playcache.test.mjs. Counts of
// requests and of store reads.
import test from "node:test";
import assert from "node:assert/strict";
import { fakeIndexedDB } from "./fakeidb.mjs";

function memoryStorage() {
  const rows = new Map();
  return {
    getItem: (k) => (rows.has(k) ? rows.get(k) : null),
    setItem: (k, v) => rows.set(k, String(v)),
    removeItem: (k) => rows.delete(k),
    key: (i) => [...rows.keys()][i] ?? null,
    get length() {
      return rows.size;
    },
  };
}
globalThis.localStorage = memoryStorage();
globalThis.sessionStorage = memoryStorage();
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/" } };
const idb = fakeIndexedDB();
globalThis.indexedDB = idb;
globalThis.localStorage.setItem("auth.user", JSON.stringify({ name: "a" }));

const { get } = await import("svelte/store");
const ny = await import("../src/lib/netyield.js");
const { online } = await import("../src/lib/net.js");
const { playCacheSize } = await import("../src/lib/stores.js");
const playcache = await import("../src/lib/playcache.js");
online.set(true);
ny.resetNetYield();

const hdr = (o) => ({ get: (k) => o[String(k).toLowerCase()] ?? null });
// The body's size says which quality was served: FLAC 4 KiB, anything else 1 KiB.
const sizeOf = (url) => (/OPUS/.test(url) ? 1024 : 4096);
let requests = [];
globalThis.fetch = async (url) => {
  url = String(url);
  if (!url.includes("/api/stream/")) return { ok: true, status: 200, headers: hdr({ "content-type": "application/json" }), body: null, json: async () => ({}) };
  requests.push(url);
  const bytes = new Uint8Array(sizeOf(url));
  let sent = false;
  return {
    ok: true,
    status: 200,
    headers: hdr({ "content-type": "audio/flac", "accept-ranges": "bytes", "content-length": String(bytes.length) }),
    body: {
      getReader: () => ({
        async read() {
          if (sent) return { done: true, value: undefined };
          sent = true;
          return { done: false, value: bytes };
        },
        async cancel() {},
      }),
    },
  };
};

let n = 0;
const track = () => ({
  id: `6c2f3d54-0000-4000-8000-${String(++n).padStart(12, "0")}`,
  deezer_id: String(9000 + n),
  title: "Song " + n,
  duration: 40,
  artist: { name: "Band" },
  album: { title: "Album", cover: "" },
});
const stored = (id) => idb.dbs.get("nsupy-playcache")?.stores.get("audio").rows.get(id);

// Every full read of a store, counted where it happens.
let fullReads = 0;
async function countFullReads() {
  const db = idb.dbs.get("nsupy-playcache");
  if (db.counted) return;
  db.counted = true;
  const open = db.transaction;
  db.transaction = (...a) => {
    const t = open(...a);
    const store = t.objectStore;
    t.objectStore = (name) => {
      const s = store(name);
      const all = s.getAll;
      s.getAll = () => {
        fullReads += 1;
        return all();
      };
      return s;
    };
    return t;
  };
}

test("13: after a change of quality the cached title is fetched again and replaced", async () => {
  const t = track();
  await playcache.prefetchTrack(t, "FLAC");
  assert.equal(requests.length, 1);
  assert.equal(stored(t.id).quality, "FLAC");
  const sizeBefore = get(playCacheSize);

  await playcache.prefetchTrack(t, "OPUS_128");
  assert.equal(requests.length, 2, "the copy at the old quality passed for the title");
  assert.equal(stored(t.id).quality, "OPUS_128");
  assert.equal(stored(t.id).size, 1024);
  assert.equal(get(playCacheSize) - sizeBefore, 1024 - 4096, "the replaced copy's bytes are still counted");
  assert.ok(await playcache.getCachedAudioURL(t.id, "OPUS_128"), "the player still refuses the cached copy");

  // The same quality again: on the device, no request.
  await playcache.prefetchTrack(t, "OPUS_128");
  assert.equal(requests.length, 2);
});

test("13: a run of upcoming titles replaces the stale ones too, and only those", async () => {
  const a = track();
  const b = track();
  await playcache.prefetchTrack(a, "FLAC");
  await playcache.prefetchTrack(b, "OPUS_128");
  requests = [];
  await playcache.prefetchUpcoming([a, b], "OPUS_128");
  assert.equal(requests.length, 1);
  assert.equal(stored(a.id).quality, "OPUS_128");
});

test("13: the quality of what is on the device is known again after a restart", async () => {
  const t = track();
  await playcache.prefetchTrack(t, "FLAC");
  await playcache.initPlayCache(); // what a launch does
  requests = [];
  await playcache.prefetchTrack(t, "FLAC");
  assert.equal(requests.length, 0);
  await playcache.prefetchTrack(t, "OPUS_128");
  assert.equal(requests.length, 1);
});

test("13: the head is fetched for a title whose cached copy is at another quality", async () => {
  const t = track();
  await playcache.prefetchTrack(t, "FLAC");
  requests = [];
  globalThis.__headAsked = 0;
  const real = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes("/head")) globalThis.__headAsked += 1;
    return real(url, init);
  };
  try {
    await playcache.prefetchHead(t, "FLAC");
    assert.equal(globalThis.__headAsked, 0, "the whole title is here at this quality: no head");
    await playcache.prefetchHead(t, "OPUS_128");
    assert.equal(globalThis.__headAsked, 1, "the cached copy cannot play at this quality, yet no head was asked");
  } finally {
    globalThis.fetch = real;
  }
});

test("O1: under its cap, the cache is not read in full after every title", async () => {
  await playcache.enforce(1 << 30); // the first look is always a full one
  await countFullReads();
  fullReads = 0;
  for (let i = 0; i < 20; i++) await playcache.enforce(1 << 30);
  assert.equal(fullReads, 0, `${fullReads} full store reads for 20 titles under the cap`);
});

test("O1: over its cap, the oldest entries still go", async () => {
  const before = get(playCacheSize);
  assert.ok(before > 4096);
  fullReads = 0;
  await playcache.enforce(4096);
  assert.equal(fullReads, 2);
  assert.ok(get(playCacheSize) <= 4096, `${get(playCacheSize)} bytes left over a 4096 cap`);
});
