// « Je n'aime pas » refused by the server said « Échec, réessayez » and
// nothing else: the person could not tell a dead network from a server error
// (audit webcomp01, 2026-12). The toast now names the cause.
import test from "node:test";
import assert from "node:assert/strict";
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
globalThis.fetch = (url, opts = {}) =>
  Promise.resolve((opts.method || "GET") !== "GET" ? json(502, { error: "boom" }) : json(200, {}));

const { toggleDislike } = await import("../src/lib/actions.js");
const { toasts, disliked } = await import("../src/lib/stores.js");
const { reportOnline } = await import("../src/lib/net.js");
reportOnline();

test("a refused « Je n'aime pas » is rolled back and says why", async () => {
  const T = { id: "dddddddd-4444-4444-8444-444444444444", title: "D" };
  await toggleDislike(T);
  assert.equal(get(disliked).has(T.id), false, "rolled back");
  const last = get(toasts).at(-1);
  assert.equal(last.kind, "error");
  assert.match(last.message, /HTTP 502/);
});

test("the write lane keeps the API's error (its status), only marking it", async () => {
  const { laneWrite } = await import("../src/lib/writelane.js");
  await assert.rejects(
    laneWrite("k", () => Promise.reject({ status: 503, message: "busy" })),
    (err) => err.status === 503 && err.message === "busy" && err.superseded === false,
  );
});
