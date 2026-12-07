// Audit WEBLIB01-08 (rule 2): `runDeezerSync` polls the job's status and, on a
// FAILED poll (the link dropped, a 5xx), used to stop there and say
// « Bibliothèque à jour » — while the sync was still running, or had never
// run. A failed poll is now "don't know yet": it is asked again, a bounded
// number of times, and if the state stays unknown the toast says so with the
// cause — never a success.
import test, { mock } from "node:test";
import assert from "node:assert/strict";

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

const json = (status, body) => ({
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

// `status` is a script: each poll takes the next entry ("down" = the link is
// gone, else the body); the last entry repeats.
let script = [];
let polls = 0;
globalThis.fetch = async (url) => {
  const path = String(url).replace(/^\/api/, "");
  if (path === "/sync/status") {
    const step = script[Math.min(polls, script.length - 1)];
    polls++;
    if (step === "down") throw new TypeError("Failed to fetch");
    return json(200, step);
  }
  if (path === "/me/favorite-ids") return json(200, { ids: [], disliked: [] });
  return json(200, {});
};

mock.timers.enable({ apis: ["setTimeout"] });
const { runDeezerSync } = await import("../src/lib/actions.js");
const { toasts, syncing } = await import("../src/lib/stores.js");
const { reportOnline } = await import("../src/lib/net.js");
const { get } = await import("svelte/store");

const said = [];
toasts.subscribe((list) => {
  for (const t of list || []) if (!said.includes(t.message)) said.push(t.message);
});

async function run() {
  reportOnline();
  polls = 0;
  said.length = 0;
  let out;
  const p = runDeezerSync().then((v) => (out = v));
  for (let i = 0; i < 2000 && out === undefined; i++) {
    for (let j = 0; j < 30; j++) await Promise.resolve();
    mock.timers.tick(500);
  }
  await p;
  return out;
}

test("a link that drops during the sync is not a finished sync", async () => {
  script = ["down"];
  const ok = await run();
  assert.equal(ok, false);
  assert.equal(said.includes("Bibliothèque à jour"), false, "no success is announced (it was, before the fix)");
  assert.ok(said.some((m) => /Synchronisation/.test(m) && /réseau/.test(m)), "the toast gives the cause: " + said.join(" | "));
  assert.equal(get(syncing), false);
  assert.ok(polls >= 2 && polls <= 40, `the status is asked again, a bounded number of times: ${polls}`);
});

test("a blip is ridden out: the sync is followed to its end", async () => {
  // Six failed fetches in a row: more than one poll's own retries (4).
  script = [{ running: true }, "down", "down", "down", "down", "down", "down", { running: true }, { running: false }];
  const ok = await run();
  assert.equal(ok, true);
  assert.equal(said.includes("Bibliothèque à jour"), true);
  assert.ok(polls >= script.length, `followed until the server said it was over: ${polls} polls (stopped at the blip before the fix)`);
});
