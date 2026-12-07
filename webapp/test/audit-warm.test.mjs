// Audit WEBLIB01-06 (rule 1): the playlist warmer pulls up to 26 track lists
// into the offline cache while nobody is looking. It is background work, and it
// neither said so to the server nor stepped aside for the player:
//  - no `X-NS-Background`, so the server could not hold it to its share of the
//    pool (each warm costs it live Deezer calls);
//  - it fetched while the playing title or the preload of the next one needed
//    the link (lib/netyield.js), on the same mobile link.
// Measured before the fix: 3 warm requests out of 3 without the header, 3 sent
// while the link was held, and a server « busy » (503) asked 4 times.
import test, { mock } from "node:test";
import assert from "node:assert/strict";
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
globalThis.location = globalThis.window.location;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };
globalThis.indexedDB = fakeIndexedDB();
globalThis.localStorage.setItem("auth.user", JSON.stringify({ id: "u1", name: "a" }));

function response(status, body) {
  const text = JSON.stringify(body);
  const make = () => ({
    ok: status >= 200 && status < 300,
    status,
    statusText: "",
    headers: { get: () => null },
    json: async () => JSON.parse(text),
    text: async () => text,
    clone: make,
  });
  return make();
}

let seen = [];
let busy = new Set();
globalThis.fetch = async (url, opts = {}) => {
  const path = String(url).replace(/^\/api/, "");
  seen.push({ path, headers: opts.headers || {} });
  if (busy.has(path)) return response(503, { error: "busy", background: true });
  return response(200, { playlist: { id: path }, tracks: [] });
};

mock.timers.enable({ apis: ["setTimeout"] });
const { warmPlaylists } = await import("../src/lib/actions.js");
const { onServerError } = await import("../src/lib/api.js");
const { hold, resetNetYield } = await import("../src/lib/netyield.js");
const { reportOnline } = await import("../src/lib/net.js");
reportOnline(); // node has a `navigator` without `onLine`

async function advance(ms) {
  for (let t = 0; t <= ms; t += 250) {
    for (let j = 0; j < 40; j++) await Promise.resolve();
    mock.timers.tick(t === 0 ? 0 : 250);
  }
  for (let j = 0; j < 40; j++) await Promise.resolve();
}
const warms = () => seen.filter((s) => s.path === "/me/favorites" || s.path.startsWith("/playlist/"));

test("the warmer says it is background, and waits while the player holds the link", async () => {
  resetNetYield();
  const release = hold(); // the preload of the next title is reading
  const run = warmPlaylists([{ id: "p1" }, { id: "p2" }]);
  await advance(60_000);
  assert.equal(warms().length, 0, "0 request while the link is held (3 before the fix)");
  release();
  await advance(30_000);
  await run;
  assert.deepEqual(warms().map((s) => s.path), ["/me/favorites", "/playlist/p1", "/playlist/p2"]);
  for (const s of warms())
    assert.equal(s.headers["X-NS-Background"], "1", s.path + " carries X-NS-Background");
});

test("a server that answers « busy » is asked once, and is not reported as failing", async () => {
  resetNetYield();
  seen = [];
  busy = new Set(["/playlist/p3"]);
  const reported = [];
  const off = onServerError((status, path) => reported.push([status, path]));
  const run = warmPlaylists([{ id: "p3" }, { id: "p4" }]);
  await advance(120_000);
  await run;
  if (typeof off === "function") off();
  assert.equal(warms().filter((s) => s.path === "/playlist/p3").length, 1, "1 request (4 before)");
  assert.equal(warms().filter((s) => s.path === "/playlist/p4").length, 1, "the rest still warms");
  assert.deepEqual(reported, []);
});
