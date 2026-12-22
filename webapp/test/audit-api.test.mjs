// Audit WEBLIB01-02 (rule 3) and WEBLIB01-05: `req()` on a link that accepts
// the connection and then goes silent (a lift, a tunnel, a captive Wi-Fi).
//
// Before: `fetch` had no deadline, so the request never REJECTED — and the
// cached copy, the « hors ligne » state and « Réessayer » are all reached only
// through a rejection. Measured here on a stalled link, 5 minutes of mock
// clock: 1 request, 0 answer, with the copy sitting in IndexedDB.
//
// After: a GET waits GET_PATIENCE_MS (8 s) when the device holds a copy, then
// serves it (the request goes on and refreshes the copy if it ever lands), and
// GET_DEADLINE_MS (30 s) otherwise, then fails as a network failure — ONE
// request, no retry into a dead link. A mutation has no default deadline (an
// import, a sync or an upload may be long); `timeout` sets one per call.
//
// Time is node's mock clock; counts, not durations, are what is asserted.
import test, { mock } from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";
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
globalThis.indexedDB = fakeIndexedDB();
globalThis.localStorage.setItem("auth.user", JSON.stringify({ id: "u1", name: "a" }));

function response(status, body, { html = false } = {}) {
  const text = html ? String(body) : JSON.stringify(body);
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

// The link: per path, either an answer after `delay` ms, or silence ("stall")
// until the page gives up. Every request is recorded with its signal.
const plans = new Map();
let seen = [];
globalThis.fetch = (url, opts = {}) =>
  new Promise((resolve, reject) => {
    const path = String(url).replace(/^\/api/, "");
    const entry = { path, opts, aborted: false };
    seen.push(entry);
    if (opts.signal)
      opts.signal.addEventListener("abort", () => {
        entry.aborted = true;
        reject(Object.assign(new Error("aborted"), { name: "AbortError" }));
      });
    const plan = plans.get(path) ?? (path === "/me" ? { delay: 0, res: () => response(200, {}) } : "stall");
    if (plan === "stall") return;
    setTimeout(() => resolve(plan.res()), plan.delay);
  });
const count = (path) => seen.filter((s) => s.path === path).length;

mock.timers.enable({ apis: ["setTimeout"] });
const { api, GET_PATIENCE_MS, GET_DEADLINE_MS } = await import("../src/lib/api.js");
const { online, reportOnline } = await import("../src/lib/net.js");

// Move the mock clock, letting promises and the fake IndexedDB run in between.
async function advance(ms) {
  for (let t = 0; t <= ms; t += 250) {
    for (let j = 0; j < 30; j++) await Promise.resolve();
    mock.timers.tick(t === 0 ? 0 : 250);
  }
  for (let j = 0; j < 30; j++) await Promise.resolve();
}
function watch(promise) {
  const out = { done: false, value: undefined, error: undefined };
  promise.then(
    (v) => ((out.done = true), (out.value = v)),
    (e) => ((out.done = true), (out.error = e))
  );
  return out;
}
function reset() {
  seen = [];
  plans.clear();
  reportOnline();
}

test("the two delays are what the notes say", () => {
  assert.equal(GET_PATIENCE_MS, 8000);
  assert.equal(GET_DEADLINE_MS, 30000);
});

test("a stalled link with a copy on the device: the copy is served, with ONE request", async () => {
  reset();
  plans.set("/playlist/p1", { delay: 0, res: () => response(200, { playlist: { title: "v1" } }) });
  const first = watch(api.get("/playlist/p1"));
  await advance(500);
  assert.deepEqual(first.value, { playlist: { title: "v1" } });

  seen = [];
  plans.set("/playlist/p1", "stall");
  const r = watch(api.get("/playlist/p1"));
  await advance(GET_PATIENCE_MS - 500);
  assert.equal(r.done, false, "still waiting for the network inside the patience");
  await advance(1000);
  assert.deepEqual(r.value, { playlist: { title: "v1" } }, "the copy, 8 s in (never, before the fix)");
  assert.equal(count("/playlist/p1"), 1);
  assert.equal(seen[0].aborted, false, "the request is left to finish …");
  await advance(GET_DEADLINE_MS);
  assert.equal(seen[0].aborted, true, "… but not for ever");
  await advance(5 * 60_000);
  assert.equal(count("/playlist/p1"), 1, "no retry into a dead link");
});

test("a slow answer after the copy was served still refreshes the copy", async () => {
  reset();
  plans.set("/playlist/p1", {
    delay: 12_000,
    res: () => response(200, { playlist: { title: "v2" } }),
  });
  const r = watch(api.get("/playlist/p1"));
  await advance(GET_PATIENCE_MS + 500);
  assert.deepEqual(r.value, { playlist: { title: "v1" } });
  await advance(5000);
  assert.deepEqual(await peekLater("/playlist/p1"), { playlist: { title: "v2" } });
  assert.equal(count("/playlist/p1"), 1);
  assert.equal(seen[0].aborted, false);
});

async function peekLater(path) {
  const p = watch(api.peek(path));
  await advance(500);
  return p.value;
}

test("a late answer that is not JSON (captive portal) never replaces the good copy", async () => {
  reset();
  plans.set("/playlist/p1", {
    delay: 12_000,
    res: () => response(200, "<html>Connexion au Wi-Fi</html>", { html: true }),
  });
  const r = watch(api.get("/playlist/p1"));
  await advance(GET_PATIENCE_MS + 500);
  assert.deepEqual(r.value, { playlist: { title: "v2" } });
  await advance(5000);
  assert.deepEqual(await peekLater("/playlist/p1"), { playlist: { title: "v2" } });
});

test("a stalled link with nothing on the device: one request, a network failure at the deadline", async () => {
  reset();
  const r = watch(api.get("/playlist/unknown"));
  await advance(GET_DEADLINE_MS - 1000);
  assert.equal(r.done, false);
  await advance(2000);
  assert.equal(r.done, true, "settled at the deadline (never, before the fix)");
  assert.equal(r.error.status, 0);
  assert.equal(r.error.offline, true);
  assert.equal(r.error.timeout, true);
  assert.equal(get(online), false);
  await advance(5 * 60_000);
  assert.equal(count("/playlist/unknown"), 1, "4 requests would be a retry storm; 1 is asked");
});

test("a slow but living server is not cut: the answer at 20 s is delivered", async () => {
  reset();
  plans.set("/search?q=x", { delay: 20_000, res: () => response(200, { tracks: [] }) });
  const r = watch(api.get("/search?q=x"));
  await advance(21_000);
  assert.deepEqual(r.value, { tracks: [] });
  assert.equal(count("/search?q=x"), 1);
});

test("a mutation has no default deadline; `timeout` gives one, and 0 removes it from a GET", async () => {
  reset();
  const post = watch(api.createPlaylist("longue"));
  const patient = watch(api.get("/playlist/slow", { timeout: 0 }));
  const hasty = watch(api.get("/playlist/hasty", { timeout: 5000 }));
  await advance(6000);
  assert.equal(hasty.error.timeout, true);
  await advance(5 * 60_000);
  assert.equal(post.done, false, "an import or a sync may be long: not cut");
  assert.equal(patient.done, false);
  const sent = seen.find((s) => s.opts.method === "POST");
  assert.equal(sent.aborted, false);
  assert.equal("timeout" in sent.opts, false, "`timeout` is not handed to fetch");
});

test("a 200 that is not JSON is a network failure the screen can retry, not a SyntaxError", async () => {
  reset();
  plans.set("/playlist/portal", {
    delay: 0,
    res: () => response(200, "<html>Connexion au Wi-Fi</html>", { html: true }),
  });
  const r = watch(api.get("/playlist/portal"));
  await advance(60_000);
  assert.equal(r.done, true);
  assert.equal(r.error.status, 0);
  assert.equal(r.error.offline, true);
  assert.equal(r.error instanceof SyntaxError, false);
});

test("a heart tapped on a dead link is given up at 30 s, once, and says it is the network", async () => {
  reset();
  const writes = [
    watch(api.favorite("t1", true)),
    watch(api.dislike("t1", true)),
    watch(api.favoriteEntity("artist", "a1", true)),
  ];
  await advance(GET_DEADLINE_MS - 1000);
  assert.deepEqual(writes.map((w) => w.done), [false, false, false]);
  await advance(2000);
  for (const w of writes) {
    assert.equal(w.error?.status, 0);
    assert.equal(w.error?.timeout, true);
  }
  await advance(5 * 60_000);
  assert.equal(seen.filter((s) => s.opts.method === "POST").length, 3, "never replayed");
});

test("a server that restarts: the copy after the four tries, an error with no copy", async () => {
  reset();
  plans.set("/playlist/p1", { delay: 0, res: () => response(200, { playlist: { title: "v3" } }) });
  const first = watch(api.get("/playlist/p1"));
  await advance(500);
  assert.deepEqual(first.value, { playlist: { title: "v3" } });
  seen = [];
  const down = { delay: 0, res: () => response(502, { error: "bad gateway" }) };
  plans.set("/playlist/p1", down);
  plans.set("/playlist/nocopy", down);
  const kept = watch(api.get("/playlist/p1"));
  const bare = watch(api.get("/playlist/nocopy"));
  await advance(15_000);
  assert.deepEqual(kept.value, { playlist: { title: "v3" } });
  assert.equal(count("/playlist/p1"), 4);
  assert.equal(bare.error.status, 502);
});
