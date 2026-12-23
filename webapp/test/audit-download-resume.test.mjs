// Audit weblib02-01 / -07: what `offline.js#fetchYielding` does when the link
// drops under a download, and when a body ends short of its Content-Length.
//
// The reader used to ask again AT ONCE after a failure. With the network still
// away the next request failed in the same millisecond, and so did the two
// after it: the three resumes were spent before the link had any chance to come
// back, and the bytes already on the device were thrown away. Measured here on
// a 10 s outage: 3 requests in 0 ms and a failed download before; 2 requests
// (at +1 s and +4 s) and a third at +12 s that finishes the file after.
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
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/" } };
globalThis.indexedDB = fakeIndexedDB();
globalThis.localStorage.setItem("auth.user", JSON.stringify({ name: "a" }));

const { online } = await import("../src/lib/net.js");
const { fetchYielding } = await import("../src/lib/offline.js");
online.set(true);

const hdr = (o) => ({ get: (k) => o[String(k).toLowerCase()] ?? null });
const flush = async () => {
  for (let i = 0; i < 8; i++) await new Promise((r) => setImmediate(r));
};
/** Move the mocked clock forward in 50 ms steps, letting promises run between. */
async function advance(ms) {
  for (let t = 0; t < ms; t += 50) {
    mock.timers.tick(50);
    await flush();
  }
}

function fileOf(total) {
  const all = new Uint8Array(total);
  for (let i = 0; i < total; i++) all[i] = (i * 7) & 0xff;
  return all;
}

/**
 * A server with a resumable file, on a link that can be cut: while `down()` is
 * true a request and a read both fail the way a dead network does.
 */
function serve(all, { chunk, down, shortAt = 0, onRead = () => {} }) {
  const requests = [];
  globalThis.fetch = async (url, init = {}) => {
    const headers = init.headers || {};
    const m = /^bytes=(\d+)-$/.exec(headers.Range || "");
    const offset = m ? +m[1] : 0;
    requests.push({ at: Date.now(), offset, failed: down() });
    if (down()) throw new TypeError("Failed to fetch");
    const rest = all.slice(offset);
    let i = 0;
    const reader = {
      async read() {
        await new Promise((r) => setTimeout(r, 5));
        if (down()) throw new TypeError("network error");
        // A proxy that closes the body early and cleanly: no error, just an end.
        if (shortAt && offset === 0 && i >= shortAt) return { done: true, value: undefined };
        if (i >= rest.length) return { done: true, value: undefined };
        const value = rest.slice(i, i + chunk);
        i += chunk;
        onRead(offset + i);
        return { done: false, value };
      },
    };
    const h = { "content-type": "audio/flac", "accept-ranges": "bytes", "content-length": String(rest.length) };
    if (offset) h["content-range"] = `bytes ${offset}-${all.length - 1}/${all.length}`;
    return { ok: true, status: offset ? 206 : 200, headers: hdr(h), body: { getReader: () => reader } };
  };
  return requests;
}

async function bytesOf(result) {
  return new Uint8Array(await result.blob.arrayBuffer());
}

test("01: a 10 s outage under a download costs two waiting requests, then the file resumes at its byte", async () => {
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 1_000_000 });
  try {
    const all = fileOf(4096);
    let cutAt = null;
    const down = () => cutAt !== null && Date.now() < cutAt + 10_000;
    const requests = serve(all, {
      chunk: 1024,
      down,
      // The link goes away once the first kilobyte is in.
      onRead: (n) => {
        if (n === 1024 && cutAt === null) cutAt = Date.now();
      },
    });
    let outcome = null;
    const run = fetchYielding("/api/stream/1").then(
      (r) => (outcome = { ok: true, r }),
      (e) => (outcome = { ok: false, e }),
    );
    await advance(200);
    assert.notEqual(cutAt, null, "the link was cut after the first chunk");
    // Half a second into the outage nothing may have been asked again yet.
    await advance(500);
    assert.equal(requests.filter((q) => q.offset > 0).length, 0, "no request in the first 500 ms of the outage");
    assert.equal(outcome, null, "and the download has not given up");

    await advance(14_000);
    await run;
    assert.equal(outcome.ok, true, `the download finished (${outcome.e && outcome.e.message})`);
    assert.deepEqual(await bytesOf(outcome.r), all, "byte for byte");

    const during = requests.filter((q) => q.failed);
    const resumed = requests.filter((q) => q.offset > 0 && !q.failed);
    console.log(
      `# 10 s outage: ${during.length} request(s) while down, at +${during.map((q) => q.at - cutAt).join(" / +")} ms; ` +
        `resumed at +${resumed[0].at - cutAt} ms from byte ${resumed[0].offset}`,
    );
    assert.ok(during.length <= 2, `at most two requests into a dead link, got ${during.length}`);
    assert.equal(resumed.length, 1, "one resume once the link is back");
    assert.equal(resumed[0].offset, 1024, "from the byte it had, not from zero");
    for (const q of during) assert.equal(q.offset, 1024, "every retry keeps the partial file");
  } finally {
    mock.timers.reset();
  }
});

test("01: a link that never comes back still fails, after its three spaced resumes", async () => {
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 2_000_000 });
  try {
    const all = fileOf(4096);
    let dead = false;
    const requests = serve(all, {
      chunk: 1024,
      down: () => dead,
      onRead: (n) => {
        if (n === 1024) dead = true;
      },
    });
    let outcome = null;
    const run = fetchYielding("/api/stream/1").then(
      () => (outcome = "ok"),
      () => (outcome = "failed"),
    );
    await advance(30_000);
    await run;
    assert.equal(outcome, "failed");
    assert.equal(requests.filter((q) => q.failed).length, 3, "three resumes, as documented (server.md)");
    const gaps = requests.filter((q) => q.failed).map((q, i, a) => (i ? q.at - a[i - 1].at : 0));
    assert.ok(gaps.slice(1).every((g) => g >= 1000), `the resumes are spaced, got ${gaps.join(", ")} ms`);
  } finally {
    mock.timers.reset();
  }
});

test("01: a failure before the first byte is still immediate (a refusal fails fast)", async () => {
  globalThis.fetch = async () => {
    throw new TypeError("Failed to fetch");
  };
  // The clock stands still: a back-off would never end, and fail the test.
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 2_000_000 });
  try {
    await assert.rejects(fetchYielding("/api/stream/1"), /Failed to fetch/);
  } finally {
    mock.timers.reset();
  }
});

test("01: a flaky link that keeps making progress is not out of resumes after three drops", async () => {
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 3_000_000 });
  try {
    const CH = 128 * 1024;
    const all = fileOf(20 * CH);
    // The link drops for 300 ms after every fourth chunk: 4 drops over the file.
    let downUntil = 0;
    let lastCut = 0;
    const requests = serve(all, {
      chunk: CH,
      down: () => Date.now() < downUntil,
      onRead: (n) => {
        if (n - lastCut >= 4 * CH && n < all.length) {
          lastCut = n;
          downUntil = Date.now() + 300;
        }
      },
    });
    let outcome = null;
    const run = fetchYielding("/api/stream/1").then(
      (r) => (outcome = { ok: true, r }),
      (e) => (outcome = { ok: false, e }),
    );
    await advance(30_000);
    await run;
    assert.equal(outcome.ok, true, "512 KiB of progress between two drops earns the resumes back");
    assert.equal((await bytesOf(outcome.r)).length, all.length);
    const resumes = requests.filter((q) => q.offset > 0).length;
    console.log(`# flaky link: ${resumes} resumes over ${all.length >> 10} KiB`);
    assert.ok(resumes >= 4, `more than three drops were survived, got ${resumes}`);
  } finally {
    mock.timers.reset();
  }
});

test("07: a body that ends cleanly short of its Content-Length is resumed, never stored short", async () => {
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 4_000_000 });
  try {
    const all = fileOf(4096);
    const requests = serve(all, { chunk: 1024, down: () => false, shortAt: 2048 });
    let outcome = null;
    const run = fetchYielding("/api/stream/1").then(
      (r) => (outcome = { ok: true, r }),
      (e) => (outcome = { ok: false, e }),
    );
    await advance(5_000);
    await run;
    assert.equal(outcome.ok, true);
    assert.deepEqual(await bytesOf(outcome.r), all, "the whole file, not the 2 KiB the first body held");
    assert.deepEqual(
      requests.map((q) => q.offset),
      [0, 2048],
      "one resume at the byte the short body stopped at",
    );
  } finally {
    mock.timers.reset();
  }
});

test("01: while the app knows the server is away, no resume is sent until it is back", async () => {
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 5_000_000 });
  try {
    const all = fileOf(4096);
    let dead = false;
    const requests = serve(all, {
      chunk: 1024,
      down: () => dead,
      onRead: (n) => {
        if (n === 1024 && !requests.some((q) => q.offset)) {
          dead = true;
          online.set(false);
        }
      },
    });
    let outcome = null;
    const run = fetchYielding("/api/stream/1").then(
      (r) => (outcome = { ok: true, r }),
      (e) => (outcome = { ok: false, e }),
    );
    await advance(20_000);
    assert.equal(requests.length, 1, "20 s offline: not one request into the dead link");
    assert.equal(outcome, null);
    dead = false;
    online.set(true);
    await advance(1_000);
    await run;
    assert.equal(outcome.ok, true);
    assert.deepEqual(
      requests.map((q) => q.offset),
      [0, 1024],
      "resumed as soon as the link was announced back",
    );
  } finally {
    online.set(true);
    mock.timers.reset();
  }
});
