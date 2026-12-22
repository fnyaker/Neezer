// The Flow's settings chosen while the page still reads the kept ones
// (GET /api/discover/prefs): the choice stays, whatever that read answers.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;

let answer;
const held = new Promise((r) => (answer = r));
const json = (body) => ({ ok: true, status: 200, headers: { get: () => null }, json: async () => body, text: async () => JSON.stringify(body) });
globalThis.fetch = async (url, opts) =>
  String(url).includes("/discover/prefs") && (!opts || !opts.method || opts.method === "GET")
    ? held.then(() => json({ level: 0.2, energy: 0.1 }))
    : json({});

const { get } = await import("svelte/store");
const { discoveryLevel, loadDiscovery, setDiscovery } = await import("../src/lib/discovery.js");
const { startEnergy, setStartEnergy } = await import("../src/lib/flow.js");

test("a Flow setting chosen during the first read is kept", async () => {
  const read = loadDiscovery();
  setDiscovery(0.8);
  setStartEnergy(0.9);
  answer();
  assert.equal(await read, 0.8);
  assert.equal(get(discoveryLevel), 0.8);
  assert.equal(get(startEnergy), 0.9);
  assert.equal(mem.get("discover.level"), "0.8");
  assert.equal(mem.get("flow.energy"), "0.9");
});
