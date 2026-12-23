// Audit weblib02-05 / -06 / -P1: the page's own download store (lib/offline.js)
// when everything is cleared, when the account changes under a download, and
// what clearing 200 downloads costs in IndexedDB reads.
import test from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";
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
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", href: "http://x/" } };
const idb = fakeIndexedDB();
globalThis.indexedDB = idb;
globalThis.localStorage.setItem("auth.user", JSON.stringify({ name: "a" }));

let streamGate = null; // when set, the stream waits on it
globalThis.fetch = async (url) => {
  if (String(url).includes("/stream/")) {
    if (streamGate) await streamGate;
    return new Response(new Uint8Array(3000), { headers: { "Content-Type": "audio/flac" } });
  }
  return new Response("", { status: 404 });
};

const { switchAccount, accountOwner, activeOwner } = await import("../src/lib/account.js");
const offline = await import("../src/lib/offline.js");
const { migrateKey } = await import("../src/lib/trackkey.js");
const { downloads, downloading, downloadsSize } = await import("../src/lib/stores.js");
(await import("../src/lib/net.js")).online.set(true);

const A = accountOwner({ name: "a" });
const B = accountOwner({ name: "b" });
const store = (name) => idb.dbs.get("nsupy-offline").stores.get(name).rows;
const U = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}`;

test("05: after « tout effacer », a track stored under its old Deezer key downloads and plays again", async () => {
  await offline.loadOfflineIndex();
  const key = migrateKey("12345");
  store("meta").set("12345", { id: "12345", owner: A, size: 10, quality: "FLAC", track: { id: "12345" } });
  store("audio").set("12345", { id: "12345", blob: new Blob(["old"]) });
  await offline.loadOfflineIndex();
  assert.ok(get(downloads).has(key), "listed under the key it will have");
  assert.equal(await offline.clearAll(), true);
  assert.equal(store("meta").size, 0);

  assert.equal(await offline.downloadTrack({ id: key, title: "T", gain: -6 }, "FLAC"), true);
  assert.ok(store("meta").has(key), "stored under its key");
  const url = await offline.getObjectURL(key);
  assert.match(String(url), /^blob:/, "and found again: it plays offline");
  assert.equal(await offline.removeTrack(key), true);
  assert.equal(store("meta").has(key), false, "and removing it removes THAT record");
});

test("P1: clearing 200 downloads reads the index twice, not once per cover", async () => {
  store("meta").clear();
  store("audio").clear();
  store("covers").clear();
  for (let n = 1; n <= 200; n++) {
    const cover = `http://x/cover/${n}.jpg`;
    store("meta").set(U(n), { id: U(n), owner: A, size: 10, quality: "FLAC", track: { id: U(n), album: { cover } } });
    store("audio").set(U(n), { id: U(n), blob: new Blob(["a"]) });
    store("covers").set(cover, { url: cover, blob: new Blob(["c"]) });
  }
  // Another account's download keeps its cover.
  const kept = "http://x/cover/kept.jpg";
  store("meta").set(U(900), { id: U(900), owner: B, size: 10, quality: "FLAC", track: { id: U(900), album: { cover: kept } } });
  store("covers").set(kept, { url: kept, blob: new Blob(["c"]) });
  // And one of mine shares a cover with it: it must stay too.
  store("meta").set(U(201), { id: U(201), owner: A, size: 10, quality: "FLAC", track: { id: U(201), album: { cover: kept } } });
  await offline.loadOfflineIndex();

  const db = idb.dbs.get("nsupy-offline");
  const real = db.transaction;
  let reads = 0;
  let transactions = 0;
  db.transaction = (...a) => {
    transactions++;
    const t = real(...a);
    const os = t.objectStore;
    t.objectStore = (name) => {
      const s = os(name);
      if (name !== "meta") return s;
      const all = s.getAll;
      return { ...s, getAll: () => (reads++, all()) };
    };
    return t;
  };
  try {
    assert.equal(await offline.clearAll(), true);
  } finally {
    db.transaction = real;
  }
  console.log(`# clearAll of 201 downloads, 201 covers: ${reads} reads of the whole index, ${transactions} transactions`);
  assert.deepEqual([...store("covers").keys()], [kept], "every cover of mine is gone, the shared one stays");
  assert.deepEqual([...store("meta").keys()], [U(900)]);
  assert.ok(reads <= 2, `the index is read ${reads} times`);
  assert.ok(transactions <= 6, `${transactions} transactions`);
});

test("06: a download that ends after the account changed is not shown to the new account", async () => {
  store("meta").clear();
  store("audio").clear();
  await offline.loadOfflineIndex();
  let open;
  streamGate = new Promise((r) => (open = r));
  const dl = offline.downloadTrack({ id: U(300), title: "T", gain: -6 }, "FLAC");
  await new Promise((r) => setTimeout(r, 10));
  switchAccount({ name: "b" });
  assert.equal(activeOwner(), B);
  await new Promise((r) => setTimeout(r, 10));
  open();
  streamGate = null;
  let said = false;
  dl.then(() => (said = true));
  for (let i = 0; i < 200 && get(downloading).has(U(300)); i++) await new Promise((r) => setTimeout(r, 5));
  assert.equal(get(downloading).has(U(300)), false, "it ended");
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(said, false, "and B is told nothing of it");
  assert.equal(get(downloads).has(U(300)), false, "B never downloaded it");
  assert.equal(get(downloadsSize), 0, "and B's total does not count it");
  const m = store("meta").get(U(300));
  assert.ok(!m || m.owner === A, "whatever was written belongs to the account that asked");
  switchAccount({ name: "a" });
  await offline.loadOfflineIndex();
});
