import test from "node:test";
import assert from "node:assert/strict";
import { laneWrite, laneCount } from "../src/lib/writelane.js";

const tick = () => new Promise((r) => setTimeout(r, 0));

// A slow server: each write resolves when the test says so, so the order on
// the wire is what the lane decided, not the scheduler.
function slowServer() {
  const sent = [];
  const waiting = [];
  const write = (on) => () =>
    new Promise((resolve, reject) => {
      sent.push(on);
      waiting.push({ resolve, reject });
    });
  const answer = async (ok = true) => {
    while (!waiting.length) await new Promise((r) => setTimeout(r, 0));
    const w = waiting.shift();
    if (ok) w.resolve();
    else w.reject(new Error("500"));
  };
  return { sent, write, answer };
}

test("on, off, on in a row: two writes in order, the middle never sent", async () => {
  const server = slowServer();
  const a = laneWrite("fav:1", server.write(true));
  await tick(); // two taps are two events: the first has left when the next comes
  const b = laneWrite("fav:1", server.write(false));
  const c = laneWrite("fav:1", server.write(true));
  await server.answer();
  await server.answer();
  const [ra, rb, rc] = await Promise.all([a, b, c]);
  assert.deepEqual(server.sent, [true, true]);
  assert.deepEqual(ra, { sent: true, latest: false });
  assert.deepEqual(rb, { sent: false, latest: false });
  assert.deepEqual(rc, { sent: true, latest: true });
  assert.equal(laneCount(), 0, "no lane left behind");
});

test("an older refusal is marked superseded, the latest one is not", async () => {
  const server = slowServer();
  const a = laneWrite("fav:2", server.write(true));
  await tick();
  const b = laneWrite("fav:2", server.write(false));
  await server.answer(false);
  await assert.rejects(a, (err) => err.superseded === true);
  await server.answer(false);
  await assert.rejects(b, (err) => err.superseded === false);
  assert.equal(laneCount(), 0);
});

test("taps made in the same instant send only the last", async () => {
  const server = slowServer();
  const a = laneWrite("fav:4", server.write(true));
  const b = laneWrite("fav:4", server.write(false));
  await server.answer();
  assert.deepEqual(await a, { sent: false, latest: false });
  assert.deepEqual(await b, { sent: true, latest: true });
  assert.deepEqual(server.sent, [false]);
});

test("two keys never wait on each other", async () => {
  const server = slowServer();
  laneWrite("fav:3", server.write(true));
  laneWrite("dislike:3", server.write(true));
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(server.sent.length, 2);
  await server.answer();
  await server.answer();
});
