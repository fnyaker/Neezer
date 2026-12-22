// A remote control reads the controlled player ONE request at a time
// (lib/remote/controller.js#poll). Two reads used to overlap as soon as a tap
// asked for one while another was still on a slow link, and the older answer,
// landing last, put the older picture back on the screen.
//
// The wire is the test's: every read of the state waits for `answer`.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map([
  ["remote.session", JSON.stringify({ level: "full", owner: "ada", device: "d1", label: "Salon" })],
]);
globalThis.localStorage = globalThis.sessionStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
const listeners = {};
const on = (type, fn) => (listeners[type] = fn);
globalThis.window = { addEventListener: on, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener: on, visibilityState: "visible", hidden: false };
globalThis.location = globalThis.window.location;

const queue = [1, 2, 3].map((n) => ({ id: `t${n}`, title: `T${n}`, duration: 200 }));
const json = (data, status = 200) => ({ ok: status < 400, status, json: async () => data });
const reads = []; // the state requests not answered yet, oldest first
let most = 0;
let over = false;
globalThis.fetch = async (url) => {
  const path = String(url);
  if (path.startsWith("/api/remote/cmd")) return json({ error: "nope" }, 409);
  if (path.startsWith("/api/remote/queue")) return json({ queue, qv: "q1" });
  if (over) return json({ error: "remote ended" }, 401);
  return new Promise((resolve) => {
    reads.push(resolve);
    most = Math.max(most, reads.length);
  });
};
const state = (index) =>
  json({
    now: Date.now(),
    online: true,
    ack: 0,
    state: { qv: "q1", index, playing: false, p: 0, t: Date.now(), duration: 200, volume: 1, repeat: "off" },
  });

const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const controller = await import("../src/lib/remote/controller.js");

const until = async (what, ok) => {
  for (let i = 0; i < 2000 && !ok(); i++) await new Promise((r) => setTimeout(r, 2));
  assert.ok(ok(), what);
};
/** Time for whatever is due now to leave: a zero timer, then its microtasks. */
const turn = () => new Promise((r) => setTimeout(r, 20));

controller.startController();
await until("the first read leaves", () => reads.length === 1);

test("a read asked for while one is under way waits for it, once", async () => {
  // A refused command and a direct call both ask for a read at once.
  player.toggle();
  controller.remoteController.poll();
  controller.remoteController.poll();
  await turn();
  assert.equal(most, 1, "two reads were on the wire together");
  reads.shift()(state(1));
  await until("the read that was asked for follows", () => reads.length === 1);
  assert.equal(get(player).index, 1);
  await turn();
  assert.equal(most, 1);
});

test("back online, the read left on the dead link is not waited for, nor believed", async () => {
  const dead = reads.shift();
  listeners.online();
  await until("a new read leaves at once", () => reads.length === 1);
  reads.shift()(state(2));
  await until("its answer is shown", () => get(player).index === 2);
  dead(state(0));
  await turn();
  assert.equal(get(player).index, 2, "the older answer landed last and won");
});

test.after(async () => {
  over = true;
  for (const answer of reads.splice(0)) answer(json({ error: "remote ended" }, 401));
  controller.remoteController.poll();
  await until("the control ends", () => get(controller.remoteStatus).phase === "ended");
});
