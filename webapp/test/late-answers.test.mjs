// An answer that lands late belongs to what it was asked for: a queue replaced
// meanwhile is not refilled, a refused heart or folder move undoes itself and
// nothing else, a dead Worker does not swallow the next job.
import test from "node:test";
import assert from "node:assert/strict";
import { register } from "node:module";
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

const answer = (status, body = {}) => ({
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
let statusHeld = null; // a list: /deezer/status waits in it
// Every write waits for the test to answer it.
const wire = [];
globalThis.fetch = (url, opts = {}) => {
  const method = opts.method || "GET";
  if (method === "GET" && String(url).includes("/deezer/status") && statusHeld)
    return new Promise((resolve) => statusHeld.push((body) => resolve(answer(200, body))));
  if (method === "GET") return Promise.resolve(answer(200, {}));
  return new Promise((resolve) =>
    wire.push({ path: String(url).replace(/^\/api/, ""), method, reply: (status, body) => resolve(answer(status, body)) })
  );
};
const tick = () => new Promise((r) => setTimeout(r, 5));
const next = async () => {
  for (let i = 0; i < 100 && !wire.length; i++) await tick();
  assert.ok(wire.length, "a write should have left");
  return wire.shift();
};

const { player, playlists, playlistFolders, toasts } = await import("../src/lib/stores.js");
const actions = await import("../src/lib/actions.js");
const { reportOnline, online } = await import("../src/lib/net.js");
reportOnline();
const track = (id) => ({ id, title: id, artist: "a", duration: 200 });

// -- the radio's refill -------------------------------------------------------
const topupModule = await import("../src/lib/topup.js").catch(() => null);
function radio() {
  const asks = [];
  let clock = 1e6;
  const run = topupModule.createTopup({
    player,
    online,
    seedOf: (s) => (s.context?.kind === "radio" ? { kind: "track", id: s.context.id } : null),
    ask: () => new Promise((resolve, reject) => asks.push({ resolve, reject })),
    now: () => clock,
  });
  return { asks, run, wait: (ms) => (clock += ms) };
}
const start = (id, tracks) => player.playQueue(tracks.map(track), 0, { kind: "radio", id });
const ids = () => get(player).queue.map((t) => t.id);

test("a refill asked for one queue is dropped once another one plays", async () => {
  const r = radio();
  start("A", ["a1", "a2"]);
  const first = r.run();
  start("B", ["b1", "b2"]);
  // The new queue does not wait for the old one's answer, nor for the 5 s floor.
  const second = r.run();
  assert.equal(r.asks.length, 2);
  r.asks[0].resolve([track("a3")]);
  await first;
  assert.deepEqual(ids(), ["b1", "b2"]);
  // The old request ending does not open the door to a second one for B.
  r.wait(60000);
  await r.run();
  assert.equal(r.asks.length, 2);
  r.asks[1].resolve([track("b3")]);
  await second;
  assert.deepEqual(ids(), ["b1", "b2", "b3"]);
});

test("« Vider la file » is not refilled by an answer on its way", async () => {
  const r = radio();
  start("A", ["a1", "a2", "a3"]);
  const p = r.run();
  player.clearUpcoming();
  r.asks[0].resolve([track("a4")]);
  await p;
  assert.deepEqual(ids(), ["a1"]);
});

test("the storm guards hold: one request per 5 s, never twice for nothing new", async () => {
  const r = radio();
  start("A", ["a1", "a2"]);
  const p = r.run();
  for (let i = 0; i < 50; i++) r.run();
  assert.equal(r.asks.length, 1);
  r.asks[0].resolve([track("a1")]); // already queued: nothing new
  await p;
  for (let i = 0; i < 50; i++) {
    r.wait(10000);
    await r.run();
  }
  assert.equal(r.asks.length, 1);
});

// -- the hearts ---------------------------------------------------------------
test("an entity heart is drawn at once, and only its own refusal undoes it", async () => {
  const seen = [];
  const p = actions.toggleEntityFavorite("album", "1", true, {}, (on) => seen.push(on));
  assert.deepEqual(seen, [true], "drawn before the network");
  (await next()).reply(500, { error: "boom" });
  await p;
  assert.deepEqual(seen, [true, false]);
  const said = get(toasts).at(-1);
  assert.match(said.message || said.text || said.msg || JSON.stringify(said), /Le favori n'a pas pu être mis à jour : /);
});

test("two taps refused in a row go back to what the server holds", async () => {
  const seen = [];
  const paint = (on) => seen.push(on);
  const a = actions.toggleEntityFavorite("album", "2", true, {}, paint);
  const one = await next();
  const b = actions.toggleEntityFavorite("album", "2", false, {}, paint);
  one.reply(500);
  await a;
  assert.equal(seen.at(-1), false, "the older refusal does not repaint");
  (await next()).reply(500);
  await b;
  assert.equal(seen.at(-1), false, "never liked on the server");
});

test("a page read that left before the tap does not erase it", async () => {
  const asked = Date.now();
  const p = actions.toggleEntityFavorite("artist", "3", true, {}, () => {});
  assert.equal(actions.entityHeart("artist", "3", false, { asked }), true, "in flight");
  (await next()).reply(200);
  await p;
  assert.equal(actions.entityHeart("artist", "3", false, { asked }), true, "older answer");
  assert.equal(actions.entityHeart("artist", "3", false, { asked: Date.now() + 1000, stale: true }), true, "device copy");
  assert.equal(actions.entityHeart("artist", "3", false, { asked: Date.now() + 1000 }), false, "a newer answer is the truth");
  assert.equal(actions.entityHeart("artist", "4", true, {}), true);
});

// -- the folders --------------------------------------------------------------
const pl = (id, folder_id = null, position = 0) => ({ id, title: id, editable: true, folder_id, position });
const where = () => Object.fromEntries(get(playlists).map((p) => [p.id, p.folder_id ?? null]));

test("a refused move puts back that playlist only", async () => {
  playlistFolders.set([{ id: "f", name: "F", position: 0 }]);
  playlists.set([pl("p1", null, 0), pl("p2", null, 1), pl("p3", null, 2)]);
  const a = actions.movePlaylistTo("p1", "f");
  const one = await next();
  const b = actions.movePlaylistTo("p2", "f");
  actions.upsertPlaylistLocal(pl("p4"));
  one.reply(500);
  await a;
  assert.equal(where().p1, null);
  assert.equal(where().p2, "f", "the second move stays");
  assert.ok("p4" in where(), "the playlist created meanwhile stays");
  (await next()).reply(200);
  await b;
});

test("a refused folder deletion brings back the folder and its playlists only", async () => {
  playlistFolders.set([{ id: "f", name: "F", position: 0 }, { id: "g", name: "G", position: 1 }]);
  playlists.set([pl("p1", "f", 0), pl("p2", null, 0), pl("p3", "f", 1)]);
  const a = actions.deleteFolder("f");
  const one = await next();
  const b = actions.movePlaylistTo("p3", "g");
  playlistFolders.update((l) => l.map((f) => (f.id === "g" ? { ...f, name: "G2" } : f)));
  one.reply(500);
  await a;
  assert.deepEqual(where(), { p1: "f", p2: null, p3: "g" });
  assert.deepEqual(get(playlistFolders).map((f) => f.name), ["F", "G2"]);
  (await next()).reply(200);
  await b;
});

// -- the Workers --------------------------------------------------------------
const workerModule = await import("../src/lib/workerjobs.js").catch(() => null);
test("a Worker that failed is thrown away: the next job gets a live one", async () => {
  const made = [];
  const jobs = workerModule.createWorkerJobs(
    () => {
      const w = { sent: [], gone: false, postMessage: (m) => w.sent.push(m), terminate: () => (w.gone = true) };
      made.push(w);
      return w;
    },
    { read: (m) => (m.error ? { error: m.error } : { value: m.out }), lost: "perdu" }
  );
  const a = jobs.run({ n: 1 });
  const b = jobs.run({ n: 2 });
  made[0].onerror({});
  await assert.rejects(a, /perdu/);
  await assert.rejects(b, /perdu/);
  assert.ok(made[0].gone);
  assert.equal(jobs.busy(), false);
  const c = jobs.run({ n: 3 });
  assert.equal(made.length, 2);
  // A late error of the dead one does not touch the living.
  made[0].onerror({});
  made[1].onmessage({ data: { id: made[1].sent[0].id, out: 7 } });
  assert.equal(await c, 7);
  const d = jobs.run({ n: 4 });
  jobs.release();
  await assert.rejects(d, /cancelled/);
  assert.ok(made[1].gone);
});

test("a check of the old Deezer credential says nothing once another one is saved", async () => {
  // The router ships Svelte sources only: node cannot load it, the notice needs its `push` alone.
  register(`data:text/javascript,${encodeURIComponent(`
    export const resolve = (name, context, next) =>
      name === "svelte-spa-router" ? { url: "data:text/javascript,export const push = () => {}", shortCircuit: true } : next(name, context);
  `)}`);
  const { checkDeezer, clearDeezerNotice } = await import("../src/lib/deezerhealth.js");
  const { notices, user } = await import("../src/lib/stores.js");
  user.set({ id: "u", admin: true });
  const said = () => get(notices).filter((n) => n.id === "deezer-arl").length;
  statusHeld = [];
  const old = checkDeezer({ force: true });
  assert.equal(statusHeld.length, 1);
  clearDeezerNotice(); // what Réglages does once the new ARL is stored
  const fresh = checkDeezer({ force: true });
  assert.equal(statusHeld.length, 2, "the new credential gets its own check");
  statusHeld[1]({ ok: true });
  await fresh;
  statusHeld[0]({ ok: false, reason: "arl", admin: true });
  await old;
  assert.equal(said(), 0);
  // An expired credential nobody replaced is still said.
  statusHeld = [];
  const again = checkDeezer({ force: true });
  statusHeld[0]({ ok: false, reason: "arl", admin: true });
  await again;
  assert.equal(said(), 1);
  statusHeld = null;
  clearDeezerNotice();
});
