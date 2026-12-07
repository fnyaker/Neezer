// Audit (slice weblib03): the listen party's two polling loops on a phone
// (lib/party/clock.js, lib/party/guest.js).
//
//   04  a request that HANGS (a phone that changed network) held the loop for
//       good: no timeout on the guest's poll nor on the clock probe, and the
//       guest's « hors ligne » was tested after the answer that never came.
//   05  each return to the foreground while a request was in flight started a
//       SECOND chain of timers beside the first, for the rest of the party.
//
// `fetch` is the test's: it hangs until its signal aborts, or until the test
// lets it answer. Counts of requests, never durations.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { appCoreFromBytes } from "../src/lib/appcore/core.js";

appCoreFromBytes(readFileSync(new URL("../src/lib/appcore/appcore.wasm", import.meta.url)));

const listeners = new Map();
globalThis.document = {
  hidden: false,
  visibilityState: "visible",
  addEventListener: (name, fn) => listeners.set(fn, name),
  removeEventListener: (name, fn) => listeners.delete(fn),
};
const shown = () => {
  for (const [fn, name] of listeners) if (name === "visibilitychange") fn();
};

const clock = await import("../src/lib/party/clock.js");

// A wire the test holds: every request waits for `answer()` or for its abort.
function heldWire() {
  const w = { calls: 0, inflight: 0, most: 0, pending: [] };
  globalThis.fetch = (url, init = {}) =>
    new Promise((resolve, reject) => {
      w.calls += 1;
      w.inflight += 1;
      w.most = Math.max(w.most, w.inflight);
      const done = () => {
        w.inflight -= 1;
      };
      const entry = {
        answer(data = { t1: 1000, t2: 1000 }) {
          done();
          resolve({ ok: true, status: 200, json: async () => data });
        },
      };
      w.pending.push(entry);
      if (init.signal)
        init.signal.addEventListener("abort", () => {
          w.pending.splice(w.pending.indexOf(entry), 1);
          done();
          reject(Object.assign(new Error("aborted"), { name: "AbortError" }));
        });
    });
  return w;
}
const until = async (ok, ms = 2000) => {
  for (let i = 0; i < ms / 2 && !ok(); i++) await new Promise((r) => setTimeout(r, 2));
  return ok();
};

test("04: a request that hangs is given up after its time", async () => {
  const w = heldWire();
  await assert.rejects(clock.fetchWithin("/x", {}, 20));
  assert.equal(w.inflight, 0);
});

test("04: the answer's body is read under the same limit", async () => {
  globalThis.fetch = async () => ({ ok: true, status: 200, json: () => new Promise(() => {}) });
  const read = clock.fetchWithin("/x", {}, 20, (res) => Promise.race([res.json(), new Promise((_, no) => setTimeout(() => no(new Error("late")), 200))]));
  await assert.rejects(read);
});

test("04: a clock probe that hangs is abandoned, the loop is free again", async () => {
  const w = heldWire();
  const c = clock.startClock("/api/party/p/clock", () => {}, { timeout: 20 });
  assert.equal(w.inflight, 1);
  assert.ok(await until(() => w.inflight === 0), "the probe is still out: the clock loop is stuck on it");
  c.stop();
});

test("05: wake-ups during a probe in flight never start a second loop", async () => {
  const w = heldWire();
  const c = clock.startClock("/api/party/p/clock", () => {});
  shown();
  shown();
  shown();
  assert.equal(w.inflight, 1, "one probe per wake-up was started beside the one in flight");
  // Let the loop run a few rounds: still one request at a time.
  for (let i = 0; i < 6; i++) {
    assert.ok(await until(() => w.pending.length > 0));
    shown();
    w.pending.shift().answer();
    await new Promise((r) => setTimeout(r, 5));
  }
  assert.equal(w.most, 1, "two probes were in flight at once");
  c.stop();
  while (w.pending.length) w.pending.shift().answer();
});

test("05: soloLoop — a kick while a round runs asks for ONE more round, at once", async () => {
  let rounds = 0;
  let running = 0;
  let most = 0;
  const gates = [];
  const loop = clock.soloLoop(async () => {
    rounds += 1;
    running += 1;
    most = Math.max(most, running);
    await new Promise((r) => gates.push(r));
    running -= 1;
    return 60_000; // the next round is a minute away unless somebody asks
  });
  loop.kick();
  loop.kick();
  loop.kick();
  assert.equal(rounds, 1);
  gates.shift()();
  assert.ok(await until(() => rounds === 2), "the wake-up was forgotten");
  gates.shift()();
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(rounds, 2, "one kick, one extra round");
  assert.equal(most, 1);
  loop.kick(); // waiting out its minute: a kick cuts it short
  assert.equal(rounds, 3);
  loop.stop();
  gates.shift()();
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(rounds, 3, "a stopped loop ran again");
});

test("04/05: the guest's poll goes through the timed request and the single loop", () => {
  const src = readFileSync(new URL("../src/lib/party/guest.js", import.meta.url), "utf8");
  const poll = src.slice(src.indexOf("async function poll()"), src.indexOf("async function keepAwake()"));
  assert.match(poll, /await fetchWithin\(`\$\{base\}\?\$\{q\}`, \{ cache: "no-store" \}, POLL_TIMEOUT,/);
  assert.match(poll, /const pollLoop = soloLoop\(poll\);/);
  // « hors ligne » is decided after the request settled OR gave up…
  assert.ok(poll.indexOf("patch({ offline: true })") > poll.indexOf("} catch {"));
  // …and that is no later than the moment it should show.
  assert.match(src, /const POLL_TIMEOUT = OFFLINE_AFTER;/);
  // Nothing calls a round directly any more (that was the second loop).
  assert.equal((src.match(/(?<!function )(?<![.\w])poll\(\)/g) || []).length, 0);
  assert.equal((src.match(/pollLoop\.kick\(\)/g) || []).length, 2);
});
