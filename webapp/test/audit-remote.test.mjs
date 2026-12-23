// Audit (slice weblib03): the remote control's two halves agree.
//
//   09  the controller rebinds a LIST of player-store methods to "do it here,
//       then send it". Every « Suivant » button calls `player.skipNext()`, the
//       queue's handle calls `player.move()` and « Vider » calls
//       `player.clearUpcoming()` — none of the three was in the list, so on a
//       remote control they changed the local picture only and the player
//       being driven never heard of them (the next poll put the picture back).
//       No new wire command: `next`, `move` and `clear` were already in the
//       server's table and in every controlled player (web, desktop, mobile).
//       (10, the controlled side, is in test/audit-remotehost.test.mjs.)
//
// This file runs the controller for real: the page is a remote control
// (`remote.session` in storage) and `fetch` is the wire.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";

const mem = new Map();
const storage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.localStorage = storage;
globalThis.sessionStorage = storage;
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible", hidden: false };
globalThis.location = globalThis.window.location;
mem.set("remote.session", JSON.stringify({ level: "full", owner: "ada", device: "d1", label: "Salon" }));

const track = (n) => ({ id: `t${n}`, title: `T${n}`, duration: 200 });
const hostQueue = [1, 2, 3, 4, 5].map(track);
const sent = [];
let seq = 0;
let slowCmd = null; // a test's own answers to the POSTs
let owner = { ack: 0, index: 1 }; // what the controlled player says of itself
let reads = 0;
const json = (data, status = 200) => ({ ok: status < 400, status, json: async () => data });
globalThis.fetch = async (url, init = {}) => {
  const path = String(url);
  if (path.startsWith("/api/remote/cmd")) {
    sent.push(JSON.parse(init.body));
    if (slowCmd) return slowCmd();
    return json({ seq: ++seq });
  }
  if (path.startsWith("/api/remote/queue")) return json({ queue: hostQueue, qv: "q1" });
  if (path.startsWith("/api/remote/state")) {
    reads += 1;
    return json({
      now: Date.now(),
      online: true,
      remote: { level: "full", label: "Salon", device: "d1" },
      ack: owner.ack,
      state: { qv: "q1", index: owner.index, playing: true, p: 10, t: Date.now(), duration: 200, volume: 1, repeat: "off" },
    });
  }
  return json({}, 404);
};

const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const { commandFor } = await import("../src/lib/remote/commands.js");
const controller = await import("../src/lib/remote/controller.js");

controller.startController();
// Wait on the EVENT: the first read of the controlled player's queue.
for (let i = 0; i < 500 && get(player).queue.length !== hostQueue.length; i++)
  await new Promise((r) => setTimeout(r, 2));

const ops = () => sent.map((c) => c.op);
async function settle() {
  await new Promise((r) => setTimeout(r, 5));
}

test("09: the controller shows the controlled player's queue", () => {
  assert.equal(get(player).queue.length, 5);
  assert.equal(get(player).index, 1);
});

test("09: « Suivant » (player.skipNext) is sent to the controlled player", async () => {
  sent.length = 0;
  player.skipNext();
  await settle();
  assert.deepEqual(ops(), ["next"]);
  assert.equal(get(player).index, 2, "and it answers at once on the controller");
});

// « Suivant » twice, quickly: the first POST is answered, the player has run only
// that one, and the second is still on its way. The answer of the first used to
// end the wait, so the title went back to the one just skipped.
test("the first skip's answer does not undo the second", async () => {
  const answers = [];
  slowCmd = () => new Promise((done) => answers.push(done));
  player.jump(0);
  player.skipNext();
  player.skipNext();
  assert.equal(get(player).index, 2);
  const first = seq + 2; // the jump is seq + 1
  answers[0](json({ seq: first - 1 }));
  answers[1](json({ seq: first }));
  await settle();
  owner = { ack: first, index: 1 };
  const read = reads + 2;
  for (let i = 0; i < 1000 && reads < read; i++) {
    if (i % 5 === 0) controller.remoteController.poll();
    await new Promise((r) => setTimeout(r, 2));
  }
  await settle();
  assert.equal(get(player).index, 2, "the title went back to the first skip");
  // The second lands: the player's own state is the truth again.
  answers[2](json({ seq: first + 1 }));
  seq = first + 1;
  owner = { ack: first + 1, index: 2 };
  slowCmd = null;
  await settle();
  assert.equal(get(player).index, 2);
});

test("09: a reorder of the queue (player.move) is sent", async () => {
  sent.length = 0;
  player.move(4, 3);
  await settle();
  assert.deepEqual(ops(), ["move"]);
  assert.deepEqual(sent[0].args, { i: 4, id: "t5", to: 3 });
});

test("09: « Vider la file » (player.clearUpcoming) is sent", async () => {
  sent.length = 0;
  const undo = player.clearUpcoming();
  await settle();
  assert.deepEqual(ops(), ["clear"]);
  // « Annuler » reaches the controlled player too, not only this page's picture.
  const gone = get(player).queue.length;
  undo();
  await settle();
  assert.deepEqual(ops(), ["clear", "add"]);
  assert.equal(get(player).queue.length, gone + sent[1].args.tracks.length);
  assert.ok(sent[1].args.tracks.length > 0, "the rows that were cleared");
});

const rows = (n) => Array.from({ length: n }, (_, i) => ({ id: `r${(i * 7) % n}`, title: `R${i}`, duration: 200 }));
const show = (queue, index = 0) => player.update((s) => ({ ...s, queue, index }));

test("« Annuler » sends a long queue back whole, in its order, after the clearing, once", async () => {
  const queue = rows(4001);
  show(queue);
  sent.length = 0;
  // A slow link: the clearing is still on its way when « Annuler » is tapped.
  let land;
  slowCmd = () => new Promise((ok) => (land = () => ok(json({ seq: ++seq }))));
  const undo = player.clearUpcoming();
  await settle();
  undo();
  undo();
  assert.equal(get(player).queue.length, 4001, "shown at once");
  await settle();
  assert.deepEqual(ops(), ["clear"], "nothing overtakes the clearing");
  slowCmd = null;
  land();
  await settle();
  assert.deepEqual(ops(), ["clear", "add", "add"]);
  assert.deepEqual(
    sent.flatMap((c) => c.args.tracks || []).map((t) => t.id),
    queue.slice(1).map((t) => t.id)
  );
});

test("« Annuler » puts nothing behind another title", async () => {
  show(rows(5));
  sent.length = 0;
  const undo = player.clearUpcoming();
  await settle();
  show([{ id: "z1", title: "Z", duration: 9 }]);
  undo();
  await settle();
  assert.deepEqual(ops(), ["clear"]);
  assert.equal(get(player).queue.length, 1);
});

test("09: skipNext is the same command as next", () => {
  assert.deepEqual(commandFor("skipNext", [], { queue: hostQueue, index: 0 }), { op: "next", args: {} });
});

test("09: every store verb a screen calls that has a wire command is rebound", () => {
  // The verbs the app's own code calls on the player store…
  const root = new URL("../src/", import.meta.url);
  const files = [];
  const walk = (dir) => {
    for (const e of readdirSync(new URL(dir, root), { withFileTypes: true })) {
      if (e.isDirectory()) walk(`${dir}${e.name}/`);
      else if (/\.(svelte|js)$/.test(e.name)) files.push(`${dir}${e.name}`);
    }
  };
  walk("");
  const verbs = new Set();
  for (const f of files) {
    if (f === "lib/stores.js" || f.startsWith("lib/remote/")) continue;
    for (const m of readFileSync(new URL(f, root), "utf8").matchAll(/\bplayer\.([A-Za-z]+)\(/g)) verbs.add(m[1]);
  }
  assert.ok(verbs.has("skipNext") && verbs.has("move") && verbs.has("clearUpcoming"));
  // …and the ones commandFor can put on the wire, whatever the arguments.
  const state = { queue: hostQueue, index: 1 };
  const shapes = [[], [0], [0, 1], [[track(9)]], [track(9)], [0.5]];
  const missing = [];
  for (const verb of verbs) {
    const wired = shapes.some((args) => commandFor(verb, args, state));
    if (wired && !controller.REBOUND.includes(verb)) missing.push(verb);
  }
  assert.deepEqual(missing, [], "called by a screen, known to the wire, never sent");
});

// The loops end the way they do for a person: the server says the loan is over.
test.after(async () => {
  globalThis.fetch = async () => json({ error: "remote ended" }, 401);
  controller.remoteController.poll();
  for (let i = 0; i < 500 && get(controller.remoteStatus).phase !== "ended"; i++)
    await new Promise((r) => setTimeout(r, 2));
});
