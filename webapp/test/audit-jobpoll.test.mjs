// Following a server job (lib/jobpoll.js): a card that closes asks nothing
// more, even with a read in flight; one failed read is retried, never taken as
// the end of the job. Counts, not times: the timers are a fake clock.
import { test } from "node:test";
import assert from "node:assert/strict";
import { pollJob } from "../src/lib/jobpoll.js";

function clock() {
  let now = 0;
  const timers = new Map();
  let id = 0;
  return {
    setTimer(fn, ms) {
      timers.set(++id, { fn, at: now + ms });
      return id;
    },
    clearTimer(t) {
      timers.delete(t);
    },
    async advance(ms) {
      const end = now + ms;
      for (;;) {
        let next = null;
        for (const [k, t] of timers) if (t.at <= end && (!next || t.at < next[1].at)) next = [k, t];
        if (!next) break;
        timers.delete(next[0]);
        now = next[1].at;
        next[1].fn();
        for (let i = 0; i < 5; i++) await Promise.resolve();
      }
      now = end;
    },
    get pending() {
      return timers.size;
    },
  };
}

function deferred() {
  let resolve, reject;
  const p = new Promise((res, rej) => ((resolve = res), (reject = rej)));
  return { p, resolve, reject };
}

test("a read that lands after stop() arms nothing and applies nothing", async () => {
  const c = clock();
  let reads = 0;
  let applied = 0;
  let gate = deferred();
  const poll = pollJob({
    read: () => (reads++, gate.p),
    onData: () => (applied++, true),
    setTimer: c.setTimer,
    clearTimer: c.clearTimer,
  });
  poll.now(); // the mount's read, in flight
  poll.stop(); // the person leaves Réglages before it answers
  gate.resolve({ running: true });
  for (let i = 0; i < 5; i++) await Promise.resolve();
  await c.advance(60_000);
  assert.equal(reads, 1, "one read, the one already sent");
  assert.equal(applied, 0, "its answer is not applied to a gone card");
  assert.equal(c.pending, 0, "no timer left behind");
});

test("leaving while a tick is in flight stops the chain (40 s of a running job: 0 reads after)", async () => {
  const c = clock();
  let reads = 0;
  let gate = null;
  const poll = pollJob({
    read: () => {
      reads++;
      gate = deferred();
      return gate.p;
    },
    onData: (d) => d.running,
    setTimer: c.setTimer,
    clearTimer: c.clearTimer,
  });
  poll.now();
  gate.resolve({ running: true });
  for (let i = 0; i < 5; i++) await Promise.resolve();
  await c.advance(1500); // second read sent, still in flight
  assert.equal(reads, 2);
  poll.stop();
  gate.resolve({ running: true });
  await c.advance(40_000);
  assert.equal(reads, 2);
  assert.equal(c.pending, 0);
});

test("one failed read is retried with a doubling, capped delay — and says its cause", async () => {
  const c = clock();
  const answers = [{ running: true }, new Error("lost"), new Error("lost"), { running: true }, { running: false }];
  const seen = [];
  const errors = [];
  let reads = 0;
  const poll = pollJob({
    read: async () => {
      const a = answers[reads++];
      if (a instanceof Error) throw a;
      return a;
    },
    onData: (d) => (seen.push(d.running), d.running),
    onError: (err, n) => (errors.push([err.message, n]), true),
    setTimer: c.setTimer,
    clearTimer: c.clearTimer,
  });
  await poll.now();
  await c.advance(1500); // fails: retry in 3 s
  await c.advance(2999);
  assert.equal(reads, 2, "no read before the back-off ends");
  await c.advance(1); // fails again: retry in 6 s
  await c.advance(6000); // answers: running
  await c.advance(1500); // answers: done
  assert.deepEqual(errors, [
    ["lost", 1],
    ["lost", 2],
  ]);
  assert.deepEqual(seen, [true, true, false], "the job is followed to its end");
  assert.equal(poll.failures, 0);
  assert.equal(c.pending, 0, "a finished job is not polled");
});

test("onError returning false stops (a 403 is an answer, not a lost read)", async () => {
  const c = clock();
  let reads = 0;
  const poll = pollJob({
    read: async () => {
      reads++;
      throw Object.assign(new Error("forbidden"), { status: 403 });
    },
    onData: () => true,
    onError: (err) => err.status !== 403,
    setTimer: c.setTimer,
    clearTimer: c.clearTimer,
  });
  await poll.now();
  await c.advance(120_000);
  assert.equal(reads, 1);
});

test("the back-off never exceeds its cap (no storm, no silence)", async () => {
  const c = clock();
  let reads = 0;
  const poll = pollJob({
    read: async () => {
      reads++;
      throw new Error("down");
    },
    onData: () => true,
    every: 1500,
    maxDelay: 15000,
    setTimer: c.setTimer,
    clearTimer: c.clearTimer,
  });
  await poll.now();
  await c.advance(10 * 60_000);
  // 3 + 6 + 12 s, then every 15 s: 1 + 3 + (600 - 21) / 15 = 42 reads in ten minutes.
  assert.ok(reads >= 40 && reads <= 43, `reads: ${reads}`);
  poll.stop();
});
