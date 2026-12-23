// Where a playlist was left (lib/resume.js): what the device keeps, what it
// says to the server and when, and where a mark falls in a list that moved.
import test from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
const heard = {};
globalThis.window = {
  addEventListener: (kind, fn) => (heard[kind] = fn),
  removeEventListener() {},
  localStorage,
  location: { href: "http://x/app/", hash: "" },
};
globalThis.location = window.location;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };

const sent = [];
let answer = (body) => ({ resume: { id: body.id, place: body.place, position: body.position, at: Date.now() - 1000 } });
globalThis.fetch = async (url, opts = {}) => {
  sent.push({ url: String(url), method: opts.method || "GET", body: opts.body ? JSON.parse(opts.body) : null });
  const out = answer(sent.at(-1).body);
  return new Response(JSON.stringify(out), { status: out.error ? 404 : 200, headers: { "content-type": "application/json" } });
};

const account = await import("../src/lib/account.js");
account.switchAccount({ id: "u1", name: "a" });
const { player, resumePlaylists } = await import("../src/lib/stores.js");
const { online } = await import("../src/lib/net.js");
const resume = await import("../src/lib/resume.js");

const uuid = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}`;
const title = (n) => ({ id: uuid(n), title: `T${n}`, duration: 200 });
const LIST = [1, 2, 3, 4, 5].map(title);
const PL = uuid(900);
const OTHER = uuid(901);
const here = { kind: "playlist", id: PL };
const puts = () => sent.filter((r) => r.url.endsWith("/resume"));
const settled = () => new Promise((r) => setTimeout(r, 0));
const mark = (over) => ({ id: uuid(3), place: 2, t: 80, at: 1, sent: 80, ...over });

online.set(true); // Node has no navigator.onLine
resume.initPlaylistMarks();

test("a mark follows its title through a list that changed", () => {
  const at = (m, list = LIST) => resume.whereLeft(mark(m), list);
  assert.deepEqual(at({}), { index: 2, at: 80 });
  assert.deepEqual(at({}, [...LIST].reverse()), { index: 2, at: 80 });
  assert.deepEqual(at({ id: uuid(5), place: 1 }), { index: 4, at: 80 });
  // Held twice: the copy nearest to where it was.
  assert.deepEqual(at({ place: 5 }, [...LIST, title(3)]), { index: 5, at: 80 });
  // Gone from the list: what took its place, from its first second.
  assert.deepEqual(at({}, LIST.filter((t) => t.title !== "T3")), { index: 2, at: 0 });
  // Left in the last seconds of a title: the next one.
  assert.deepEqual(at({ t: 195 }), { index: 3, at: 0 });
});

test("nothing to go on with: heard through, never begun, nothing kept", () => {
  assert.equal(resume.whereLeft(mark({ id: null, place: 5, t: 0 }), LIST), null);
  assert.equal(resume.whereLeft(mark({ id: uuid(5), place: 4, t: 195 }), LIST), null);
  assert.equal(resume.whereLeft(mark({ id: uuid(1), place: 0, t: 9 }), LIST), null);
  assert.equal(resume.whereLeft(null, LIST), null);
  assert.equal(resume.whereLeft(mark({}), []), null);
});

test("music going on costs no request; leaving the list costs one", async () => {
  player.playQueue(LIST, 1, here);
  player.setProgress(0, 200);
  for (let t = 1; t <= 60; t++) player.setProgress(t, 200);
  player.next();
  for (let t = 0; t <= 45; t++) player.setProgress(t, 200);
  await settled();
  assert.equal(puts().length, 0);
  assert.deepEqual(resume.resumePoint(PL, LIST), { index: 2, at: 40 });
  player.playQueue(LIST, 0, { kind: "album", id: OTHER });
  await settled();
  assert.deepEqual(puts().map((r) => [r.method, r.body.id, r.body.place, r.body.position]), [["PUT", uuid(3), 2, 40]]);
  // Said once: the page going away has nothing to add.
  heard.pagehide();
  await settled();
  assert.equal(puts().length, 1);
});

test("resuming takes the list's own order and that second, whatever the shuffle was", () => {
  player.toggleShuffle();
  const was = get(player).seq;
  player.playQueue(LIST, 2, here, false, 40);
  const s = get(player);
  assert.equal(s.shuffle, false);
  assert.deepEqual(s.queue.map((t) => t.title), LIST.map((t) => t.title));
  assert.deepEqual(s.startAt, { seq: was + 1, at: 40 });
  assert.equal(resume.resumePoint(PL, LIST).at, 40);
});

test("a shuffled listening does not move it", () => {
  player.shufflePlay(LIST, here);
  player.setProgress(100, 200);
  player.next();
  player.setProgress(100, 200);
  assert.deepEqual(resume.resumePoint(PL, LIST), { index: 2, at: 40 });
  player.toggleShuffle();
});

test("the latest wins, whichever device wrote it", () => {
  resume.heardFromServer(PL, { id: uuid(4), place: 3, position: 12, at: Date.now() - 86400000 });
  assert.equal(resume.resumePoint(PL, LIST).index === 3 && resume.resumePoint(PL, LIST).at === 12, false);
  resume.heardFromServer(PL, { id: uuid(4), place: 3, position: 12, at: Date.now() + 5000 });
  assert.deepEqual(resume.resumePoint(PL, LIST), { index: 3, at: 12 });
});

test("offline it is kept, and said once on the way back", async () => {
  sent.length = 0;
  resume.heardFromServer(PL, { id: uuid(2), place: 1, position: 0, at: Date.now() });
  player.playQueue(LIST, 1, here, false, 0);
  online.set(false);
  for (let t = 0; t <= 70; t++) player.setProgress(t, 200);
  heard.pagehide();
  await settled();
  assert.equal(puts().length, 0);
  assert.deepEqual(resume.resumePoint(PL, LIST), { index: 1, at: 70 });
  const { reportOnline } = await import("../src/lib/net.js");
  reportOnline();
  await settled();
  await settled();
  assert.deepEqual(puts().map((r) => r.body.position), [70]);
});

// « Appareils »: the store shows the other player's queue. It was written here
// as this device's own, and said to the server over the other's.
test("the player driven from here keeps the bookmark, this one writes nothing", async () => {
  sent.length = 0;
  player.lend();
  player.playQueue(LIST, 3, here);
  for (let t = 0; t <= 60; t++) player.setProgress(t, 200);
  player.pause();
  heard.pagehide();
  await settled();
  assert.deepEqual(resume.resumePoint(PL, LIST), { index: 1, at: 70 });
  assert.deepEqual(puts(), []);
  player.takeBack();
  player.play();
  await settled();
  assert.deepEqual(resume.resumePoint(PL, LIST), { index: 1, at: 70 });
});

test("a playlist that is gone is not said again", async () => {
  sent.length = 0;
  answer = () => ({ error: "not found" });
  for (let t = 70; t <= 100; t++) player.setProgress(t, 200);
  heard.pagehide();
  await settled();
  await settled();
  assert.equal(puts().length, 1);
  assert.equal(resume.resumePoint(PL, LIST), null);
});

test("switched off, nothing is offered and the place is kept all the same", () => {
  resume.heardFromServer(OTHER, { id: uuid(3), place: 2, position: 30, at: Date.now() });
  resumePlaylists.set(false);
  assert.equal(resume.resumePoint(OTHER, LIST), null);
  resumePlaylists.set(true);
  assert.deepEqual(resume.resumePoint(OTHER, LIST), { index: 2, at: 30 });
});

test("another account on this device has its own places", () => {
  account.switchAccount({ id: "u2", name: "b" });
  assert.equal(resume.resumePoint(OTHER, LIST), null);
  account.switchAccount({ id: "u1", name: "a" });
  assert.deepEqual(resume.resumePoint(OTHER, LIST), { index: 2, at: 30 });
});
