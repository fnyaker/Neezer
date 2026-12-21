// An episode's menu settles it as heard or starts it over (Apple Podcasts,
// Pocket Casts and Overcast all put this verb on the episode's long press).
// The entry reads the episode's state when the menu opens and writes ONE
// position, pushed to the server at once so every device agrees.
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

const posts = [];
const { api } = await import("../src/lib/api.js");
api.savePodcastProgress = async (id, position, duration, finished) => {
  posts.push({ id, position, duration, finished });
  return {};
};
const { createTrackMenus } = await import("../src/lib/trackmenu.js");
const { getEpisodeProgress, saveEpisodeProgress } = await import("../src/lib/podcastProgress.js");
const { trackKey } = await import("../src/lib/trackkey.js");

const menus = createTrackMenus({ downloadTrackTo() {}, undownloadTrack() {} });
const ep = {
  id: "9b2f6c1e-0000-4000-8000-000000000001",
  deezer_id: "9b2f6c1e-0000-4000-8000-000000000001",
  podcast: true,
  title: "Épisode 12",
  duration: 3600,
  channel_id: "show-1",
};
const labels = (items) => items.filter((it) => it && it !== "divider").map((it) => it.label);
const pick = (items, label) => items.find((it) => it && it.label === label);

test("an episode not heard to the end offers « Marquer comme écouté »", () => {
  const items = menus.track(ep, () => {});
  assert.ok(labels(items).includes("Marquer comme écouté"));
  assert.ok(!labels(items).includes("Marquer comme non écouté"));
});

test("marking it heard writes one finished position, pushed at once", () => {
  const key = trackKey(ep);
  if (!getEpisodeProgress(key)) saveEpisodeProgress(key, 600, 3600, false);
  posts.length = 0;
  pick(menus.track(ep, () => {}), "Marquer comme écouté").action();
  assert.equal(getEpisodeProgress(key).done, true);
  assert.deepEqual(posts, [{ id: key, position: 3600, duration: 3600, finished: true }]);
});

test("a heard episode offers the way back, which starts it over everywhere", () => {
  const key = trackKey(ep);
  const items = menus.track(ep, () => {});
  assert.ok(!labels(items).includes("Marquer comme écouté"));
  posts.length = 0;
  pick(items, "Marquer comme non écouté").action();
  const p = getEpisodeProgress(key);
  assert.equal(p.done, false);
  assert.equal(p.t, 0);
  assert.deepEqual(posts, [{ id: key, position: 0, duration: 3600, finished: false }]);
  assert.ok(labels(menus.track(ep, () => {})).includes("Marquer comme écouté"));
});
