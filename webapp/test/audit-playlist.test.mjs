// Audit (slice webroutes02, findings -08/-09/-11): the playlist page edits
// optimistically and sends a removal as an INDEX. A refused mutation left on
// screen made the next index name another title, and the server deleted it.
//
// The page's own functions are taken out of Playlist.svelte by name and run
// against stand-ins, so what is asserted is the shipped code. Every case was
// written against the code before the fix and failed there.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createLedger, refusalPlan } from "../src/lib/playlistledger.js";

const SRC = readFileSync(new URL("../src/routes/Playlist.svelte", import.meta.url), "utf8");

function fn(src, name) {
  const m = new RegExp(`\\n  (async )?function ${name}\\(`).exec(src);
  if (!m) return "";
  const start = m.index + 1;
  let i = src.indexOf("(", start);
  let depth = 0;
  for (; i < src.length; i++) {
    if (src[i] === "(") depth++;
    else if (src[i] === ")" && --depth === 0) break;
  }
  i = src.indexOf("{", i);
  depth = 0;
  for (; i < src.length; i++) {
    if (src[i] === "{") depth++;
    else if (src[i] === "}" && --depth === 0) return src.slice(start, i + 1);
  }
  return "";
}

const NAMES = [
  "enqueue",
  "dropQueue",
  "restoreConfirmed",
  "onConflict",
  "onForbidden",
  "onNetworkError",
  "failed",
  "adoptVersion",
  "reorder",
  "queueOrder",
  "removeAt",
  "onAdded",
];

/** A playlist page reduced to its mutation machine, on a fake server that
 *  keeps its own order and answers what `answers` says, one per request. */
function page(titles, answers) {
  const server = { tracks: titles.slice(), version: 1, calls: [], gets: 0 };
  const next = () => {
    const a = answers.shift();
    if (a) throw a;
  };
  const api = {
    async removePlaylistIndexes(_id, indexes, version) {
      server.calls.push(["remove", indexes[0]]);
      next();
      if (version !== server.version) throw { status: 409, body: { scope: "content" } };
      server.tracks.splice(indexes[0], 1);
      return { version: ++server.version };
    },
    async addToPlaylist(_id, refs, version) {
      server.calls.push(["add", ...refs]);
      next();
      if (version !== server.version) throw { status: 409, body: { scope: "content" } };
      server.tracks.push(...refs);
      return { version: ++server.version };
    },
    async reorderPlaylist(_id, order, version) {
      server.calls.push(["order", order.join("")]);
      next();
      if (version !== server.version) throw { status: 409, body: { scope: "content" } };
      server.tracks = order.slice();
      return { version: ++server.version };
    },
  };
  const scope = `
    let { api, server, createLedger, refusalPlan, toastsLog } = env;
    let id = "p1", editable = true, editing = true, editingMeta = false, stale = null;
    let epoch = 0, inflight = 0, chain = Promise.resolve(), readyPromise = Promise.resolve();
    let orderTimer = null, pendingOrder = null, orderQueued = 0;
    let data = { playlist: { version: 1 }, tracks: server.tracks.slice() };
    const $user = { name: "moi" };
    const ledger = createLedger ? createLedger() : null;
    if (ledger) ledger.reset(data.tracks);
    const trackRef = (t) => t, trackKey = (t) => t;
    const toasts = { push: (m) => toastsLog.push(m) };
    const invalidatePlaylists = () => {}, forgetRecommendations = () => {}, markGone = () => {};
    const conflictOf = (e) => (e && e.status === 409 ? e.body || {} : null);
    const conflictNotice = () => "conflit";
    const pullMembers = async () => ({});
    const pullFresh = async () => {
      server.gets++;
      data = { playlist: { version: server.version }, tracks: server.tracks.slice() };
      if (ledger) ledger.reset(data.tracks);
    };
    const resyncOnce = (_k, run) => Promise.resolve().then(run);
    const setTimeout = () => 0, clearTimeout = () => {};
  `;
  const body = `${scope}\n${NAMES.map((n) => fn(SRC, n)).join("\n")}
    return { removeAt, onAdded, reorder, queueOrder, shown: () => data.tracks.slice(), idle: () => chain };`;
  const toastsLog = [];
  const p = new Function("env", body)({ api, server, createLedger, refusalPlan, toastsLog });
  const settle = async () => {
    for (let i = 0; i < 6; i++) await p.idle().catch(() => {});
    await new Promise((r) => setImmediate(r));
  };
  return { p, server, toastsLog, settle };
}

test("a removal refused with a 502 comes back on screen, and the next one removes the title tapped", async () => {
  const { p, server, settle } = page([..."ABCDEFGHIJ"], [{ status: 502 }]);
  p.removeAt(3); // D
  await settle();
  assert.deepEqual(p.shown(), [..."ABCDEFGHIJ"], "the refused removal is not left painted");
  assert.equal(server.gets, 1, "one GET takes the truth after an ambiguous refusal");
  const at = p.shown().indexOf("G");
  p.removeAt(at);
  await settle();
  assert.deepEqual(server.tracks, [..."ABCDEFHIJ"], "G, the title tapped, is the one the server removed");
  assert.deepEqual(p.shown(), server.tracks);
});

test("offline: the operations dropped behind the failed one are rolled back too", async () => {
  const { p, server, settle } = page([..."ABCDEF"], [{ status: 0, offline: true }]);
  p.removeAt(1); // B  -> fails offline
  p.removeAt(1); // C  -> dropped with the queue
  p.removeAt(1); // D  -> dropped with the queue
  await settle();
  assert.deepEqual(server.calls, [["remove", 1]], "nothing is replayed");
  assert.deepEqual(p.shown(), [..."ABCDEF"], "the screen is the confirmed order again");
  p.removeAt(p.shown().indexOf("E"));
  await settle();
  assert.deepEqual(server.tracks, [..."ABCDF"]);
});

test("a refused add does not stay in the list", async () => {
  const { p, server, toastsLog, settle } = page([..."AB"], [{ status: 500 }]);
  const ok = p.onAdded("Z");
  await settle();
  assert.equal(await ok, false);
  assert.deepEqual(p.shown(), ["A", "B"]);
  assert.deepEqual(server.tracks, ["A", "B"]);
  assert.equal(toastsLog.length, 1, "the failure is said once");
});

test("confirmed operations stay when a later one is refused", async () => {
  const { p, server, settle } = page([..."ABCDE"], [null, { status: 0, offline: true }]);
  p.removeAt(0); // A, accepted
  p.removeAt(0); // B, offline
  await settle();
  assert.deepEqual(server.tracks, [..."BCDE"]);
  assert.deepEqual(p.shown(), [..."BCDE"], "back on what the server holds, not on the first paint");
});

test("an order saved before a removal is the order of THAT moment", async () => {
  const { p, server, settle } = page([..."ABCD"], []);
  p.reorder([..."BACD"]);
  p.removeAt(0); // B: queues the pending order first, then the removal
  p.reorder([..."DAC"]); // a drag made while both are still queued
  p.queueOrder();
  await settle();
  assert.deepEqual(server.calls, [["order", "BACD"], ["remove", 0], ["order", "DAC"]]);
  assert.deepEqual(server.tracks, [..."DAC"]);
  assert.deepEqual(p.shown(), [..."DAC"]);
});

test("the ledger replays what the server accepted", () => {
  const l = createLedger();
  l.reset(["a", "b", "c"]);
  l.removed(1);
  l.added(["d"]);
  assert.deepEqual(l.tracks(), ["a", "c", "d"]);
  l.reordered(["d", "a", "c"]);
  const copy = l.tracks();
  copy.pop();
  assert.deepEqual(l.tracks(), ["d", "a", "c"], "the page cannot edit the ledger through its copy");
  l.removed(9);
  assert.equal(l.tracks().length, 3);
});

test("which refusal re-reads the playlist", () => {
  assert.deepEqual(refusalPlan({ status: 500 }), { kind: "refused", restore: true, resync: true });
  assert.equal(refusalPlan({ status: 429 }).resync, true);
  assert.equal(refusalPlan({ status: 0, offline: true }).kind, "offline");
  assert.equal(refusalPlan({ status: 403 }).kind, "forbidden");
  assert.equal(refusalPlan({ status: 409 }).restore, false);
});

test("a probe answer for the playlist that was left is not read against this one", () => {
  const probe = fn(SRC, "probe");
  assert.match(probe, /if \(plId === id\) readProbe\(r\)/);
});
