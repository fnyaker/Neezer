// Audit (slice weblib03): what a list keeps and what a menu removes.
//
//   12  lib/reconcile.js keeps the object already on screen when the fetched
//       one "says the same thing" — judged on title, duration, cover, artist.
//       A row also DRAWS `unavailable`, `bitrate`, `source` and `local`: a
//       favourite that became unavailable since the cached copy kept its old
//       row for the whole session.
//   14  the queue's menu « Retirer de la file » removed the FIRST row with the
//       same title after the playing one, not the row the menu was opened on
//       (lib/trackmenu.js) — while the row's own « × » removed that row.
import test from "node:test";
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

const { reconcileList } = await import("../src/lib/reconcile.js");
const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const { createTrackMenus } = await import("../src/lib/trackmenu.js");

const row = (id, extra = {}) => ({
  id: `u${id}`,
  title: `T${id}`,
  duration: 200,
  artist: { name: "A" },
  album: { title: "Al", cover: "c" },
  ...extra,
});

for (const [field, was, now] of [
  ["unavailable", false, true],
  ["unavailable", undefined, true],
  ["bitrate", 133, 320],
  ["bitrate", undefined, 1411],
  ["source", "deezer", "youtube"],
  ["local", false, true],
]) {
  test(`12: a row whose \`${field}\` went from ${was} to ${now} takes the fetched copy`, () => {
    const prev = [row(1), row(2, was === undefined ? {} : { [field]: was }), row(3)];
    const next = [row(1), row(2, { [field]: now }), row(3)];
    const out = reconcileList(prev, next);
    assert.equal(out[1][field], now, "the list kept the cached row");
    assert.equal(out[0], prev[0], "the rows that did not change keep their identity");
    assert.equal(out[2], prev[2]);
  });
}

test("12: a list that says the same thing is still handed back untouched", () => {
  const prev = [row(1, { unavailable: false, bitrate: 320, source: "deezer" }), row(2, { local: true })];
  const next = [row(1, { bitrate: 320, source: "deezer" }), row(2, { local: true, unavailable: false })];
  assert.equal(reconcileList(prev, next), prev);
});

const menus = createTrackMenus({});
const noNav = () => {};
function queueOf(ids, index) {
  const queue = ids.map((id) => row(id));
  player.set({ ...get(player), queue, index, playing: true, shuffle: false, _orig: null });
  return queue;
}
const remove = (items) => items.find((it) => it && it.label === "Retirer de la file");

test("14: « Retirer de la file » removes the row the menu was opened on", () => {
  // 1 [2] 3 4 3 5 — title 3 is queued twice.
  const queue = queueOf([1, 2, 3, 4, 3, 5], 1);
  const item = remove(menus.track(queue[4], noNav, { surface: "queue", index: 4, currentIndex: 1 }));
  item.action();
  assert.deepEqual(get(player).queue.map((t) => t.id), ["u1", "u2", "u3", "u4", "u5"]);
  assert.equal(get(player).queue[2], queue[2], "the first copy was removed instead of the one that was tapped");
});

test("14: the same for a podcast episode's menu", () => {
  const queue = queueOf([1, 2, 3, 4, 3, 5], 1).map((t) => ({ ...t, podcast: true }));
  player.set({ ...get(player), queue });
  remove(menus.episode(queue[4], noNav, { surface: "queue", index: 4, currentIndex: 1 })).action();
  assert.equal(get(player).queue[2], queue[2]);
  assert.equal(get(player).queue.length, 5);
});

test("14: a queue that moved since the menu opened still removes that title, never another", () => {
  const queue = queueOf([1, 2, 3, 4, 5], 1);
  const item = remove(menus.track(queue[3], noNav, { surface: "queue", index: 3, currentIndex: 1 }));
  player.removeAt(2); // the owner's « × » on another row, meanwhile
  item.action();
  assert.deepEqual(get(player).queue.map((t) => t.id), ["u1", "u2", "u5"]);
});
