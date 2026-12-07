// Audit WEBLIB01-01 (rule 7): a device whose remembered account has NO id — the
// shape every build before the id-keyed owner saved — used to be treated as an
// account SWITCH on the first boot after the update, the moment /api/me
// answered with the id: the queue, the position and the offline API cache were
// purged, the page reloaded, and every download stayed stamped with an owner
// nobody would ever be again (0 titre in Téléchargements, the bytes still on
// the disk). The name-keyed owner is now ADOPTED: it is bound to the id and
// stays the owner of this device, so nothing is renamed, purged or reloaded.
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
globalThis.window = {
  addEventListener() {},
  removeEventListener() {},
  location: { hash: "", origin: "http://srv" },
};
globalThis.indexedDB = fakeIndexedDB();

// What an older build left on the device: an account without an id, and the
// personal keys before they were scoped.
const ls = globalThis.localStorage;
ls.setItem("auth.user", JSON.stringify({ name: "alice", admin: false }));
// (the queue itself is rewritten by the stores as they load; the two keys below
// stand for the five personal keys, which move together.)
ls.setItem("playlist.lastUsed", '"QUEUE"');
ls.setItem("podcast.progress", '{"e1":12}');
ls.setItem("theme", "dark");

const A = await import("../src/lib/account.js");
const { cacheGet, cachePut } = await import("../src/lib/apicache.js");
const { loadOfflineIndex, listDownloads } = await import("../src/lib/offline.js");
const { downloads } = await import("../src/lib/stores.js");

async function put(store, row) {
  const db = globalThis.indexedDB.dbs.get("nsupy-offline");
  const t = db.transaction(store, "readwrite");
  t.objectStore(store).put(row);
  await new Promise((resolve, reject) => {
    t.oncomplete = resolve;
    t.onerror = () => reject(t.error);
  });
}

const ME = { id: "u-1", name: "alice", admin: false };
let owner0 = null;

test("first boot after the update: the account gets its id and NOTHING is lost", async () => {
  owner0 = A.activeOwner();
  assert.ok(owner0, "the remembered account is the owner before the server answers");
  // The boot order of App.svelte: the offline index first, then /api/me.
  await loadOfflineIndex();
  await put("meta", { id: "old1", size: 10, quality: "FLAC", track: { id: "old1" } });
  await put("audio", { id: "old1", blob: new Blob(["aa"]) });
  await loadOfflineIndex();
  assert.deepEqual([...get(downloads)], ["old1"]);
  await cachePut("/me/playlists", { playlists: [{ id: "p1" }] });
  assert.equal(ls.getItem(A.scopedKey("playlist.lastUsed")), '"QUEUE"');

  const out = A.switchAccount(ME); // what /api/me answers
  assert.equal(out.action, null, "not an account switch: no purge, no reload");
  assert.equal(A.activeOwner(), owner0, "the owner everything is stamped with stays");
  assert.equal(ls.getItem(A.scopedKey("playlist.lastUsed")), '"QUEUE"');
  assert.equal(ls.getItem(A.scopedKey("podcast.progress")), '{"e1":12}');
  assert.deepEqual(await cacheGet("/me/playlists"), { playlists: [{ id: "p1" }] });
  await loadOfflineIndex();
  assert.deepEqual([...get(downloads)], ["old1"], "1 download before, 1 after (0 before the fix)");
  assert.deepEqual((await listDownloads()).map((m) => m.id), ["old1"]);
  assert.equal(JSON.parse(ls.getItem("auth.user")).id, "u-1", "the id is remembered");
  assert.equal(ls.getItem("theme"), "dark");
});

test("the next boots resolve the same owner from the saved account (now with its id)", async () => {
  const B = await import("../src/lib/account.js?boot=2");
  assert.equal(B.activeOwner(), owner0);
  assert.equal(B.savedOwner(), owner0);
  assert.equal(ls.getItem(B.scopedKey("playlist.lastUsed")), '"QUEUE"');
  assert.equal(B.switchAccount(ME).action, null);
  // Renamed on the server: the id is what binds the account, not the name.
  assert.equal(B.switchAccount({ ...ME, name: "alicia" }).action, null);
  assert.equal(B.activeOwner(), owner0);
});

test("another account that carries the same name does not inherit the device", async () => {
  const C = await import("../src/lib/account.js?boot=3");
  assert.equal(C.activeOwner(), owner0);
  const other = { id: "u-2", name: "alice", admin: false };
  assert.notEqual(C.accountOwner(other), owner0);
  const out = C.switchAccount(other);
  assert.equal(out.action, "reload");
  assert.equal(out.prev, owner0);
  assert.equal(out.next, "http://srv/id:u-2");
  assert.equal(ls.getItem("neezer:" + owner0 + ":playlist.lastUsed"), null, "the first account's queue is purged");
  // … and the first account, back on this device, is its downloads' owner again.
  assert.equal(C.accountOwner(ME), owner0);
});

test("an account first seen with its id is keyed by the id, as before", async () => {
  assert.equal(A.accountOwner({ id: "u-9", name: "zed" }), "http://srv/id:u-9");
  assert.equal(A.accountOwner({ name: "zed" }), "http://srv/zed");
  assert.equal(A.accountOwner(null), null);
});
