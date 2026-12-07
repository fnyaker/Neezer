// Audit WEBLIB01-07: a heart tapped while the list of favourite ids is on its
// way (the boot request, on a slow link) was erased when that older answer
// landed — the write had succeeded, the heart showed off, and it took a second
// tap. Same for « Je n'aime pas ». What the person did during a read is now
// laid over the answer of that read.
import test from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";

const rows = new Map();
globalThis.localStorage = {
  getItem: (k) => (rows.has(k) ? rows.get(k) : null),
  setItem: (k, v) => rows.set(k, String(v)),
  removeItem: (k) => rows.delete(k),
  key: (i) => [...rows.keys()][i] ?? null,
  get length() {
    return rows.size;
  },
};
globalThis.sessionStorage = globalThis.localStorage;
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };
globalThis.indexedDB = { open() { throw new Error("no IndexedDB here"); } };

const json = (status, body) => ({
  ok: status < 300,
  status,
  statusText: "",
  headers: { get: () => null },
  json: async () => body,
  text: async () => JSON.stringify(body),
  clone() {
    return this;
  },
});

// The server: `/me/favorite-ids` answers when the test says so, with what it
// knew when the request LEFT; a write answers at once (or is refused).
let answerIds = null;
let refuseWrites = false;
const writes = [];
globalThis.fetch = (url, opts = {}) => {
  const path = String(url).replace(/^\/api/, "");
  if (path === "/me/favorite-ids")
    return new Promise((resolve) => {
      answerIds = (ids, disliked = []) => resolve(json(200, { ids, disliked }));
    });
  if ((opts.method || "GET") !== "GET") {
    writes.push(path);
    return Promise.resolve(refuseWrites ? json(500, { error: "boom" }) : json(200, { ok: true }));
  }
  return Promise.resolve(json(200, {}));
};

const { loadFavorites, toggleFavorite } = await import("../src/lib/actions.js");
const { favorites } = await import("../src/lib/stores.js");
const { reportOnline } = await import("../src/lib/net.js");
reportOnline();
const tick = () => new Promise((r) => setTimeout(r, 5));

const A = { id: "aaaaaaaa-1111-4111-8111-111111111111", title: "A" };
const B = { id: "bbbbbbbb-2222-4222-8222-222222222222", title: "B" };
const C = { id: "cccccccc-3333-4333-8333-333333333333", title: "C" };

test("a heart set while the ids are loading survives the answer", async () => {
  const read = loadFavorites(true);
  await tick();
  await toggleFavorite(A); // the person hearts the playing title; the POST succeeds
  assert.equal(get(favorites).has(A.id), true);
  answerIds([B.id]); // what the server knew before the tap
  await read;
  assert.equal(get(favorites).has(A.id), true, "the heart stays on (it went off before the fix)");
  assert.equal(get(favorites).has(B.id), true, "and the answer is still taken");
  assert.equal(writes.length, 1);
});

test("a heart removed during the read stays removed", async () => {
  const read = loadFavorites(true);
  await tick();
  await toggleFavorite(B);
  answerIds([A.id, B.id]);
  await read;
  assert.equal(get(favorites).has(B.id), false);
  assert.equal(get(favorites).has(A.id), true);
});

test("a refused heart is not kept by the overlay", async () => {
  refuseWrites = true;
  const read = loadFavorites(true);
  await tick();
  await toggleFavorite(C); // refused: rolled back
  answerIds([A.id]);
  await read;
  refuseWrites = false;
  assert.equal(get(favorites).has(C.id), false);
});

test("a tap made with no read in flight does not outlive the next answer", async () => {
  await toggleFavorite(C); // on, written
  const read = loadFavorites(true);
  await tick();
  answerIds([A.id]); // the server says otherwise AFTER the tap (removed elsewhere)
  await read;
  assert.equal(get(favorites).has(C.id), false, "the server's later word wins");
});
