// Audit (slice weblib03): the queue under shuffle and its persisted window
// (lib/stores.js).
//
//   01  « Lire ensuite » and « Retirer » while shuffled are part of the order
//       un-shuffling goes back to: the title stays, the removed one does not
//       come back, and the title that is PLAYING keeps playing.
//   02  a shuffled queue longer than the persisted window (1 000) comes back
//       with an order that holds the SAME titles as the window, so turning the
//       shuffle off after a reload stays on the playing title.
//   03  a jump outside the persisted window re-writes the window, so a resume
//       lands on the title that was playing and not on the window's last one.
//
// Worst realistic input (CLAUDE.md rule 4): a 4 000-track queue. Every case
// was run against the code before the fix and failed.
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
mem.set("auth.user", JSON.stringify({ name: "audit" }));

const { get } = await import("svelte/store");
const { scopedKey } = await import("../src/lib/account.js");
const { trackKey } = await import("../src/lib/trackkey.js");
const { player, current } = await import("../src/lib/stores.js");

const track = (id) => ({ deezer_id: String(id), title: `T${id}`, duration: 200 });
const ids = (p = player) => get(p).queue.map((t) => t.deezer_id);
const blob = () => JSON.parse(mem.get(scopedKey("player.session")));
// The queue blob is written on an idle callback; node has none, so stores.js
// falls back to a 1 ms timer. Wait on the WRITE, not on a clock.
async function written(test_) {
  for (let i = 0; i < 200; i++) {
    const raw = mem.get(scopedKey("player.session"));
    if (raw && test_(JSON.parse(raw))) return;
    await new Promise((r) => setTimeout(r, 2));
  }
  assert.fail("the queue blob was never written");
}

// 1 2 [3] 4 5 6 in the ORIGINAL order, played shuffled as [3] 6 1 5 2 4.
function shuffledSix() {
  const orig = [1, 2, 3, 4, 5, 6].map(track);
  const by = (n) => orig[n - 1];
  player.set({
    ...get(player),
    queue: [3, 6, 1, 5, 2, 4].map(by),
    index: 0,
    playing: true,
    currentTime: 42,
    seq: 10,
    shuffle: true,
    repeat: "off",
    autoplay: true,
    _orig: orig,
  });
  return by;
}

test("01: a title queued with « Lire ensuite » under shuffle survives un-shuffling", () => {
  shuffledSix();
  const x = track(99);
  player.playNext([x]);
  assert.deepEqual(ids(), ["3", "99", "6", "1", "5", "2", "4"]);
  const seq = get(player).seq;
  player.toggleShuffle();
  // Back in the original order, with the queued title right after the one
  // that plays — where « Lire ensuite » put it.
  assert.deepEqual(ids(), ["1", "2", "3", "99", "4", "5", "6"]);
  assert.equal(get(current).deezer_id, "3");
  assert.equal(get(player).seq, seq, "un-shuffling is not a navigation");
});

test("01: un-shuffling while the « Lire ensuite » title plays keeps it playing", () => {
  shuffledSix();
  player.playNext([track(99)]);
  player.next();
  assert.equal(get(current).deezer_id, "99");
  player.toggleShuffle();
  assert.equal(get(current).deezer_id, "99", "the playing title was swapped for another");
  assert.equal(ids().filter((id) => id === "99").length, 1);
});

test("01: a title removed under shuffle does not come back when un-shuffling", () => {
  shuffledSix();
  player.removeAt(2); // title 1
  assert.deepEqual(ids(), ["3", "6", "5", "2", "4"]);
  player.toggleShuffle();
  assert.deepEqual(ids(), ["2", "3", "4", "5", "6"]);
  assert.equal(get(current).deezer_id, "3");
});

test("01: of two copies of a title, removing one under shuffle keeps the other", () => {
  const by = shuffledSix();
  // The same title twice, as two rows (two objects).
  const twin = { ...by(5) };
  player.set({ ...get(player), queue: [...get(player).queue, twin], _orig: [...get(player)._orig, twin] });
  player.removeAt(6); // the twin
  player.toggleShuffle();
  assert.deepEqual(ids(), ["1", "2", "3", "4", "5", "6"]);
});

test("01: a playing title the original order never knew still plays after un-shuffling", () => {
  const by = shuffledSix();
  const stray = track(77);
  player.set({ ...get(player), queue: [stray, by(6), by(1)], index: 0 });
  player.toggleShuffle();
  assert.equal(get(current).deezer_id, "77");
});

test("02: a 4 000-track shuffled queue restores an order made of the window's titles", async () => {
  const all = Array.from({ length: 4000 }, (_, i) => track(i + 1));
  player.set({
    ...get(player), queue: all, index: 3499, playing: true, currentTime: 12,
    shuffle: false, repeat: "off", _orig: null, context: null,
  });
  player.toggleShuffle(); // title 3500 leads, the 3 999 others shuffled behind
  assert.equal(get(current).deezer_id, "3500");
  player.flushSession();
  const snap = blob();
  assert.equal(snap.queue.length, 1000);
  const inWindow = new Set(snap.queue.map(trackKey));
  assert.equal(snap._orig.length, 1000);
  assert.ok(snap._orig.every((t) => inWindow.has(trackKey(t))), "the saved order holds titles the window does not");
  // In the ORIGINAL order.
  const order = snap._orig.map((t) => Number(t.deezer_id));
  assert.deepEqual(order, order.slice().sort((a, b) => a - b));

  const { player: again, current: cur2 } = await import("../src/lib/stores.js?audit02");
  assert.equal(get(cur2).deezer_id, "3500");
  assert.equal(get(again).shuffle, true);
  again.toggleShuffle();
  assert.equal(get(cur2).deezer_id, "3500", "turning the shuffle off after a reload changed the title");
  assert.equal(get(again).queue.length, 1000);
});

test("03: a jump outside the persisted window re-writes it; the resume is on that title", async () => {
  const all = Array.from({ length: 4000 }, (_, i) => track(i + 1));
  if (get(player).shuffle) player.toggleShuffle();
  player.playQueue(all, 0);
  await written((s) => s.queue.length === 1000 && s.queue[0].deezer_id === "1");
  player.jump(2999); // title 3000, 2 000 titles past the window
  player.setProgress(33, 200);
  await written((s) => s.queue.some((t) => t.deezer_id === "3000"));
  const snap = blob();
  assert.equal(snap.queue.length, 1000);
  assert.equal(snap.queue[snap.index].deezer_id, "3000");
  // Still inside the new window: the tick alone, no re-write of 255 KB.
  const before = mem.get(scopedKey("player.session"));
  player.jump(3100);
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(mem.get(scopedKey("player.session")), before, "a move inside the window re-wrote the queue");

  const { current: cur3 } = await import("../src/lib/stores.js?audit03");
  assert.equal(get(cur3).deezer_id, "3101");
});
