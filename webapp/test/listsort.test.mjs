// The remembered order of the library's lists (lib/listsort.js).
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, localStorage, location: { href: "http://x/app/", hash: "" } };
globalThis.location = globalThis.window.location;

const account = await import("../src/lib/account.js");
const { readSort, saveSort } = await import("../src/lib/listsort.js");
const KEYS = ["default", "title", "album"];

test("a list comes back in the order it was left in, each list its own", () => {
  account.switchAccount({ id: "u1", name: "a" });
  assert.deepEqual(readSort("favorites", KEYS), { sort: "default", dir: 1 });
  saveSort("favorites", "album", -1);
  saveSort("downloads", "title", 1);
  assert.deepEqual(readSort("favorites", KEYS), { sort: "album", dir: -1 });
  assert.deepEqual(readSort("downloads", KEYS), { sort: "title", dir: 1 });
  assert.deepEqual(readSort("local", KEYS), { sort: "default", dir: 1 });
});

test("another account on the same device has its own orders", () => {
  account.switchAccount({ id: "u2", name: "b" });
  assert.deepEqual(readSort("favorites", KEYS), { sort: "default", dir: 1 });
});

test("an unknown order or a damaged entry reads as the list's own order", () => {
  saveSort("favorites", "gone", -1);
  assert.deepEqual(readSort("favorites", KEYS), { sort: "default", dir: 1 });
  assert.deepEqual(readSort("artists", ["plays", "name"], "plays"), { sort: "plays", dir: 1 });
  for (const k of mem.keys()) if (k.endsWith("ui.listSort")) mem.set(k, "[1");
  assert.deepEqual(readSort("favorites", KEYS), { sort: "default", dir: 1 });
});
