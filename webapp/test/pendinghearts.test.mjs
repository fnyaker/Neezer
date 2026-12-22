// When a heart waits for its playlist's import: how often the server is asked,
// and when it is not (lib/pendinghearts.js).
import { test, mock } from "node:test";
import assert from "node:assert/strict";
import { createPendingHearts } from "../src/lib/pendinghearts.js";

function bench(kept = {}) {
  mock.timers.enable({ apis: ["setTimeout", "Date"], now: 1e6 });
  const b = { kept, allowed: true, busy: false, rows: [], asked: [], ended: [], fail: null, gate: null };
  b.hearts = createPendingHearts({
    ask: async () => {
      b.asked.push(Date.now() - 1e6);
      if (b.gate) await b.gate;
      if (b.fail) throw b.fail;
      return { pending: b.rows };
    },
    load: () => structuredClone(b.kept),
    save: (h) => (b.kept = h),
    allowed: () => b.allowed,
    busy: () => b.busy,
    ended: (id, end) => b.ended.push([id, end.error]),
  });
  b.pass = async (ms) => {
    for (let t = 0; t < ms; t += 500) {
      mock.timers.tick(500);
      for (let i = 0; i < 6; i++) await Promise.resolve();
    }
  };
  return b;
}
const waiting = (id) => ({ deezer_id: id, title: "T" + id, state: "waiting", error: null });
test.afterEach(() => mock.timers.reset());

test("nothing remembered: nothing asked, at launch nor later", async () => {
  const b = bench();
  b.hearts.resume();
  await b.pass(600000);
  assert.deepEqual(b.asked, []);
});

test("asked further and further apart, a minute at most, and no more once it is there", async () => {
  const b = bench();
  b.rows = [waiting("7")];
  b.hearts.add("7", "T7");
  await b.pass(600000);
  assert.equal(b.asked[0], 3000);
  assert.ok(b.asked.length <= 15, `${b.asked.length} requests in 10 min`);
  assert.ok(b.asked.at(-1) - b.asked.at(-2) >= 60000);
  assert.ok(b.hearts.has("7"));
  b.rows = [];
  await b.pass(61000);
  assert.deepEqual(b.ended, [["7", null]]);
  const n = b.asked.length;
  await b.pass(600000);
  assert.equal(b.asked.length, n);
});

test("a failure is said once, with its cause", async () => {
  const b = bench({ 7: { title: "T7", at: 0 } }); // remembered from the last launch
  b.rows = [{ ...waiting("7"), state: "failed", error: "Deezer est injoignable" }];
  b.hearts.resume();
  await b.pass(600000);
  assert.deepEqual(b.ended, [["7", "Deezer est injoignable"]]);
  assert.equal(b.asked.length, 1);
});

test("hidden: nothing is asked; shown again: it is", async () => {
  const b = bench();
  b.rows = [waiting("7")];
  b.hearts.add("7", "T7");
  b.allowed = false;
  b.hearts.pause();
  await b.pass(600000);
  assert.equal(b.asked.length, 0);
  b.allowed = true;
  b.hearts.resume();
  await b.pass(3000);
  assert.equal(b.asked.length, 1);
});

test("an answer older than a tap, or for another account, settles nothing", async () => {
  const b = bench({ 7: { title: "T7", at: 0 } });
  let open;
  b.gate = new Promise((r) => (open = r));
  b.hearts.resume();
  await b.pass(3000);
  b.hearts.remove("7"); // taken back…
  b.hearts.add("7", "T7"); // …and put again while the answer travels
  open();
  await b.pass(500);
  assert.deepEqual(b.ended, []);
  assert.ok(b.hearts.has("7"));
  b.gate = new Promise((r) => (open = r));
  await b.pass(60000);
  b.hearts.forget();
  open();
  await b.pass(500);
  assert.deepEqual(b.ended, []);
});

test("a lost request changes nothing and is not retried in a storm", async () => {
  const b = bench({ 7: { title: "T7", at: 0 } });
  b.fail = { status: 500 };
  b.hearts.resume();
  await b.pass(600000);
  assert.ok(b.hearts.has("7"));
  assert.ok(b.asked.length <= 15);
});
