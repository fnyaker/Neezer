// The controlled player's state arrives and its queue does not (a long queue on
// a bad link). The playing title is the one the state names, never the row that
// happens to stand at its index in the previous queue, and the rows are taken
// as soon as a later read brings them.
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
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible", hidden: false };
globalThis.location = globalThis.window.location;

const rows = (...ids) => ids.map((id) => ({ id, title: id, duration: 200 }));
const json = (data, status = 200) => ({ ok: status < 400, status, json: async () => data });
let host = { qv: "q1", queue: rows("1", "2", "3"), index: 2 };
let queueFails = false;
let asked = 0; // the queue reads, failed ones included
let over = false;
globalThis.fetch = async (url) => {
  if (over) return json({ error: "remote ended" }, 401);
  if (String(url).startsWith("/api/remote/queue")) {
    asked += 1;
    return queueFails ? json({ error: "x" }, 504) : json({ queue: host.queue, qv: host.qv });
  }
  const { qv, queue, index } = host;
  return json({
    now: Date.now(),
    online: true,
    ack: 0,
    state: { qv, index, track: queue[index], playing: false, p: 0, t: Date.now(), duration: 200, volume: 1 },
  });
};

const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const controller = await import("../src/lib/remote/controller.js");
const shown = () => {
  const s = get(player);
  return [s.queue.map((t) => t.id), s.index];
};
const until = async (what, ok) => {
  for (let i = 0; i < 2000 && !ok(); i++) await new Promise((r) => setTimeout(r, 2));
  assert.ok(ok(), `${what}: ${JSON.stringify(shown())}`);
};

test("a queue that did not load shows the playing title, then lands", async () => {
  controller.startController();
  await until("the first queue", () => shown()[0].length === 3);

  // Another album: its rows do not load.
  queueFails = true;
  host = { qv: "q2", queue: rows("7", "8", "9", "10"), index: 1 };
  let before = asked;
  controller.remoteController.poll();
  await until("the new queue is asked for", () => asked > before);
  await until("the title alone", () => shown()[0].length === 1);
  assert.deepEqual(shown(), [["8"], 0], "not the old queue's second row");

  queueFails = false;
  controller.remoteController.poll();
  await until("the rows land", () => shown()[0].length === 4);
  assert.equal(shown()[1], 1);

  // The same queue, one title longer: the rows on screen still name the title.
  queueFails = true;
  host = { qv: "q3", queue: [...host.queue, ...rows("11")], index: 1 };
  before = asked;
  controller.remoteController.poll();
  await until("the longer queue is asked for", () => asked > before);
  await new Promise((r) => setTimeout(r, 20));
  assert.deepEqual(shown(), [["7", "8", "9", "10"], 1]);
});

test.after(async () => {
  over = true;
  controller.remoteController.poll();
  await until("the control ends", () => get(controller.remoteStatus).phase === "ended");
});
