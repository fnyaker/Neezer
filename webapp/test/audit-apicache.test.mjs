// Audit WEBLIB01-03 and -04: the bound on the offline API cache.
//
// -03 (cost): `prune()` trimmed the store back to exactly 400 rows, so once it
// was full EVERY cached GET found 401 and read all 401 bodies (`getAll()`: the
// favourites and the big playlists are megabytes each) to find the one oldest.
// Measured here on a full store, 50 more answers cached (25 of them new rows):
// 10 050 bodies read before; after, 0 playlist/album body and at most one trim
// of the small per-track rows (≤ 425) — the store is looked at by its keys
// only, every 25 writes.
//
// -04 (what is evicted): one write-ordered list of 400 rows was shared by the
// rows written at every track change (`/lyrics/<id>`, `/track/<id>/credits`)
// and the ones that make the library browsable offline. 400 titles played and
// the playlists warmed before them were gone. Per-track rows now have their own
// bound and are never paid for with a playlist.
import test from "node:test";
import assert from "node:assert/strict";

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

// An in-memory IndexedDB that COUNTS what it hands out: `bodies` is the number
// of stored records (with their text) read back, `keys` the key-only reads.
const io = { bodies: 0, content: 0, keys: 0 };
function note(row) {
  io.bodies++;
  if (!/^\/(lyrics|track)\//.test(row.path)) io.content++; // a playlist, an album: the heavy ones
}
function countingIndexedDB() {
  const dbs = new Map();
  const later = (fn) => queueMicrotask(fn);
  function transaction(db) {
    const t = { pending: 0, done: false, oncomplete: null };
    t.settle = () =>
      later(() =>
        later(() => {
          if (t.done || t.pending) return;
          t.done = true;
          if (t.oncomplete) t.oncomplete();
        })
      );
    t.objectStore = (name) => {
      const s = db.stores.get(name);
      const req = (fn) => {
        const r = { onsuccess: null, onerror: null, result: undefined };
        t.pending++;
        later(() => {
          r.result = fn();
          if (r.onsuccess) r.onsuccess({ target: r });
          t.pending--;
          t.settle();
        });
        return r;
      };
      return {
        get: (k) => req(() => (s.rows.has(k) ? (note(s.rows.get(k)), s.rows.get(k)) : undefined)),
        getAll: () => req(() => ([...s.rows.values()].forEach(note), [...s.rows.values()])),
        getAllKeys: () => req(() => (io.keys++, [...s.rows.keys()])),
        count: () => req(() => s.rows.size),
        put: (v) => req(() => void s.rows.set(v[s.keyPath], v)),
        delete: (k) => req(() => void s.rows.delete(k)),
        clear: () => req(() => s.rows.clear()),
      };
    };
    t.settle();
    return t;
  }
  return {
    dbs,
    open(name) {
      const req = { onsuccess: null, onerror: null, onupgradeneeded: null, result: undefined };
      later(() => {
        let db = dbs.get(name);
        const fresh = !db;
        if (fresh) {
          db = {
            stores: new Map(),
            objectStoreNames: { contains: (n) => db.stores.has(n) },
            createObjectStore: (n, { keyPath }) => db.stores.set(n, { keyPath, rows: new Map() }),
            transaction: () => transaction(db),
          };
          dbs.set(name, db);
        }
        req.result = db;
        if (fresh && req.onupgradeneeded) req.onupgradeneeded();
        if (req.onsuccess) req.onsuccess();
      });
      return req;
    },
  };
}

globalThis.localStorage = memoryStorage();
globalThis.sessionStorage = memoryStorage();
globalThis.window = { addEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.indexedDB = countingIndexedDB();
globalThis.localStorage.setItem("auth.user", JSON.stringify({ id: "u1", name: "a" }));

// A clock that moves with every write, so "oldest" is the order of the writes.
let clock = 1_780_000_000_000;
Date.now = () => (clock += 1000);

const { cachePut, cacheGet, MAX_ENTRIES, PER_TRACK_MAX } = await import("../src/lib/apicache.js");
const rows = () => globalThis.indexedDB.dbs.get("nsupy-apicache").stores.get("responses").rows;
const paths = () => [...rows().values()].map((r) => r.path);
// cachePut prunes without being awaited: let it finish.
const settle = () => new Promise((r) => setTimeout(r, 5));

test("the two bounds are exported for the notes and the tests", () => {
  assert.equal(MAX_ENTRIES, 400);
  assert.equal(PER_TRACK_MAX, 400);
});

test("400 titles played do not push the warmed playlists off the device", async () => {
  for (let i = 0; i < 30; i++) await cachePut("/playlist/p" + i, { playlist: { id: "p" + i } });
  await cachePut("/me/favorites", { tracks: [] });
  // Days of listening: the lyrics at every track change, credits now and then.
  for (let i = 0; i < 900; i++) {
    await cachePut("/lyrics/t" + i, { lines: ["la"] });
    if (i % 3 === 0) await cachePut("/track/t" + i + "/credits", { credits: [] });
  }
  await settle();
  const kept = paths();
  const playlists = kept.filter((p) => p.startsWith("/playlist/")).length;
  assert.equal(playlists, 30, `30 playlists kept (0 before the fix), got ${playlists}`);
  assert.ok(kept.includes("/me/favorites"));
  assert.deepEqual(await cacheGet("/playlist/p0"), { playlist: { id: "p0" } });
  const perTrack = kept.filter((p) => p.startsWith("/lyrics/") || p.startsWith("/track/")).length;
  assert.ok(perTrack <= PER_TRACK_MAX + 25, `per-track rows are bounded, got ${perTrack}`);
  assert.ok(kept.includes("/lyrics/t899"), "the newest lyrics are the ones kept");
  assert.equal(kept.includes("/lyrics/t0"), false, "the oldest are the ones dropped");
});

test("the content rows are still bounded, oldest first", async () => {
  for (let i = 0; i < 500; i++) await cachePut("/album/a" + i, { album: { title: "A" + i } });
  await settle();
  const kept = paths();
  const content = kept.filter((p) => !p.startsWith("/lyrics/") && !p.startsWith("/track/")).length;
  assert.ok(content <= MAX_ENTRIES + 25, `content rows are bounded, got ${content}`);
  assert.ok(kept.includes("/album/a499"));
  assert.equal(kept.includes("/playlist/p0"), false, "written first, dropped first");
});

test("a full store no longer reads every body for each cached answer", async () => {
  await settle();
  io.bodies = io.content = io.keys = 0;
  // 50 more answers on a store at its bounds — refreshed rows and new ones.
  for (let i = 0; i < 25; i++) await cachePut("/lyrics/t" + (850 + i), { lines: ["la", "la"] });
  for (let i = 0; i < 25; i++) await cachePut("/lyrics/n" + i, { lines: ["la"] });
  await settle();
  assert.equal(io.content, 0, `0 playlist/album body read (${io.content}); before the fix every row, 25 times`);
  assert.ok(
    io.bodies <= PER_TRACK_MAX + 25,
    `at most ONE trim of the small per-track rows for 50 writes: ${io.bodies} bodies (10 050 before the fix)`
  );
  assert.ok(io.keys <= 3, `the store is looked at every 25 writes, keys only: ${io.keys} looks`);
});
