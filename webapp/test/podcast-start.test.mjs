// « Lire » of a show picks up where the person left it — the same rule, case by
// case, as nz-core's `a_show_starts_where_the_person_left_it`.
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

const { whereToStart } = await import("../src/lib/podcastProgress.js");
const { createTrackMenus } = await import("../src/lib/trackmenu.js");

const episodes = Array.from({ length: 12 }, (_, i) => ({ id: `ep-${i}`, deezer_id: `ep-${i}`, podcast: true }));
const heard = (at) => ({ t: 3600, d: 3600, at, done: true });
const half = (t, at) => ({ t, d: 3600, at, done: false });

test("a show starts at the episode in progress, else at the newest not heard", () => {
  assert.deepEqual(whereToStart(episodes, {}), { index: 0, resumes: false });
  assert.deepEqual(whereToStart(episodes, { "ep-0": heard(10) }), { index: 1, resumes: false });
  assert.deepEqual(
    whereToStart(episodes, { "ep-2": half(900, 10), "ep-7": half(60, 20), "ep-9": heard(30) }),
    { index: 7, resumes: true },
    "two in progress: the last one listened to"
  );
  const all = Object.fromEntries(episodes.map((ep) => [ep.id, heard(1)]));
  assert.deepEqual(whereToStart(episodes, all), { index: 0, resumes: false });
  assert.deepEqual(whereToStart([], {}), { index: 0, resumes: false });
});

test("a held show's card menu plays or opens it", () => {
  const played = [];
  const went = [];
  const menus = createTrackMenus({ playShow: (id) => played.push(id) });
  const items = menus.podcast({ id: "show-1", title: "Les Histoires" }, (to) => went.push(to), { subscribed: true });
  assert.deepEqual(items.map((it) => it.label), ["Lire", "Ouvrir"]);
  items.forEach((it) => it.action());
  assert.deepEqual([played, went], [["show-1"], ["/podcast/show-1"]]);
});
