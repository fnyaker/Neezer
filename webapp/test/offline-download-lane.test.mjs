// A device download is BACKGROUND work (CLAUDE.md rule 1, lot 4 of the parity
// plan, docs/parity/02-library-offline.md A21/A30/A33): its stream says so to
// the server (`X-NS-Background`, `X-NS-Download`), and a « later » answer
// (`503 + Retry-After`: the title is being archived, or the server's background
// share is full) is waited out with the native queue's policy, never read as a
// failure. Before, the stream went out as a foreground play (no header, the
// server's « someone is listening » mark) and a 503 failed the title at once.
import test from "node:test";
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
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", href: "http://x/" } };
globalThis.indexedDB = fakeIndexedDB();
globalThis.localStorage.setItem("auth.user", JSON.stringify({ name: "a" }));

/** What each stream request carried, and the answers to give, in order. */
const asked = [];
let answers = [];
globalThis.fetch = async (url, init = {}) => {
  if (String(url).includes("/stream/")) {
    asked.push({ url: String(url), headers: { ...(init.headers || {}) } });
    const next = answers.shift() || { status: 200 };
    if (next.status !== 200)
      return new Response(JSON.stringify({ error: "not archived yet" }), {
        status: next.status,
        headers: { "Retry-After": String(next.retryAfter) },
      });
    return new Response(new Uint8Array(2048), { headers: { "Content-Type": "audio/ogg" } });
  }
  return new Response("", { status: 404 });
};

const offline = await import("../src/lib/offline.js");
(await import("../src/lib/net.js")).online.set(true);
const U = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}`;

test("a download's stream says background and keep, by the row's uuid", async () => {
  asked.length = 0;
  answers = [{ status: 200 }];
  assert.equal(await offline.downloadTrack({ id: U(1), title: "T", gain: -6 }, "OPUS_320"), true);
  assert.equal(asked.length, 1, "one request");
  assert.match(asked[0].url, new RegExp(`/stream/${U(1)}\\?q=OPUS_320$`));
  assert.deepEqual(asked[0].headers, { "X-NS-Background": "1", "X-NS-Download": "1" });
});

test("a « later » answer is waited out with the server's Retry-After, doubled", async () => {
  asked.length = 0;
  answers = [
    { status: 503, retryAfter: 30 },
    { status: 503, retryAfter: 30 },
    { status: 200 },
  ];
  const waits = [];
  const sleep = async (ms) => waits.push(ms);
  assert.equal(await offline.downloadTrack({ id: U(2), title: "T", gain: -6 }, "OPUS_320", null, { sleep }), true);
  assert.equal(asked.length, 3, "asked again, not failed");
  assert.deepEqual(waits, [30_000, 60_000], "Retry-After, then twice it");
});

test("the eighth « later » is a failure, never an endless loop", async () => {
  asked.length = 0;
  answers = Array.from({ length: 20 }, () => ({ status: 503, retryAfter: 30 }));
  const waits = [];
  const sleep = async (ms) => waits.push(ms);
  assert.equal(await offline.downloadTrack({ id: U(3), title: "T", gain: -6 }, "OPUS_320", null, { sleep }), false);
  assert.equal(asked.length, offline.DEFER_ATTEMPTS, "8 asks");
  assert.equal(waits.length, offline.DEFER_ATTEMPTS - 1);
  assert.ok(waits.every((ms) => ms <= offline.DEFER_CAP_MS), `capped: ${waits}`);
  assert.equal(Math.max(...waits), offline.DEFER_CAP_MS, "the cap bites");
});

test("a refusal without Retry-After is a failure at once", async () => {
  asked.length = 0;
  answers = [{ status: 404, retryAfter: 0 }];
  const sleep = async () => assert.fail("no wait for a verdict");
  assert.equal(await offline.downloadTrack({ id: U(4), title: "T", gain: -6 }, "OPUS_320", null, { sleep }), false);
  assert.equal(asked.length, 1);
});

test("deferDelay is nz-offline's RetryPolicy: floor 1 s, doubling, 10 min cap", () => {
  assert.equal(offline.deferDelay(1, 0), 1000);
  assert.equal(offline.deferDelay(1, 30), 30_000);
  assert.equal(offline.deferDelay(3, 30), 120_000);
  assert.equal(offline.deferDelay(8, 30), 600_000);
});
