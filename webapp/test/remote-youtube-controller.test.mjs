// The controller's half of remote-youtube.test.mjs: when the player it drives
// gives up on a title, the person holding the remote is told, once — not when
// they merely join after it happened.
import test from "node:test";
import assert from "node:assert/strict";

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
mem.set("remote.session", JSON.stringify({ level: "read", owner: "ada", device: "d1", label: "Salon" }));

const hostQueue = [{ id: "t1", title: "T1", duration: 200 }];
let fault = { n: 4, text: "Titre indisponible, passage au suivant" }; // before we joined
let reads = 0;
const json = (data, status = 200) => ({ ok: status < 400, status, json: async () => data });
globalThis.fetch = async (url) => {
  const path = String(url);
  if (path.startsWith("/api/remote/queue")) return json({ queue: hostQueue, qv: "q1" });
  if (path.startsWith("/api/remote/state")) {
    reads += 1;
    return json({
      now: Date.now(),
      online: true,
      remote: { level: "read", label: "Salon", device: "d1" },
      ack: 0,
      state: { qv: "q1", index: 0, playing: false, p: 0, t: Date.now(), duration: 200, volume: 1, repeat: "off", fault },
    });
  }
  return json({}, 404);
};

const { get } = await import("svelte/store");
const { toasts } = await import("../src/lib/stores.js");
const controller = await import("../src/lib/remote/controller.js");

const texts = () => get(toasts).map((t) => t.message ?? t.text ?? t.msg ?? String(t));
const readsPast = async (n) => {
  const want = reads + n;
  for (let i = 0; i < 2000 && reads < want; i++) await new Promise((r) => setTimeout(r, 2));
};

test("joining after a failure says nothing about it", async () => {
  controller.startController();
  await readsPast(1);
  controller.remoteController.poll();
  await readsPast(1);
  assert.deepEqual(texts().filter((t) => /indisponible/.test(t)), []);
});

test("a new failure on the player is said on the remote, once", async () => {
  fault = { n: 5, text: "YouTube est injoignable depuis le serveur : titre passé" };
  controller.remoteController.poll();
  await readsPast(1);
  controller.remoteController.poll();
  await readsPast(1);
  const said = texts().filter((t) => /YouTube est injoignable/.test(t));
  assert.equal(said.length, 1, JSON.stringify(get(toasts)));
});

test.after(async () => {
  globalThis.fetch = async () => json({ error: "remote ended" }, 401);
  controller.remoteController.poll();
  for (let i = 0; i < 500 && get(controller.remoteStatus).phase !== "ended"; i++)
    await new Promise((r) => setTimeout(r, 2));
});
