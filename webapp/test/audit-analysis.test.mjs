// Audit WEBLIB01-09 (rule 3): the verdict poll during an outage.
//
// A first-play track gets a provisional verdict and is polled on a widening
// interval, then given up on (POLL_DELAYS, 5 steps: 1.5 → 25 s). The attempt
// was only counted when the server ANSWERED: with the server out (a tunnel, a
// restart) the poll re-armed at its first delay for ever — measured here on
// ten minutes of mock clock: 400 POSTs, one every 1.5 s. A failed poll now
// counts like an empty one: 6 polls at most, and the published tempo is kept.
import test, { mock } from "node:test";
import assert from "node:assert/strict";

const disk = new Map();
globalThis.localStorage = {
  getItem: (k) => disk.get(k) ?? null,
  setItem: (k, v) => disk.set(k, String(v)),
  removeItem: (k) => disk.delete(k),
};
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "" } };

let up = true;
let posts = 0;
globalThis.fetch = async (url, opts) => {
  if (!String(url).includes("/analys")) return { ok: true, status: 200, json: async () => ({}) };
  posts++;
  if (!up) throw new TypeError("Failed to fetch");
  const { ids } = JSON.parse(opts.body);
  const analyses = {};
  for (const id of ids) analyses[id] = { bpm: 120, provisional: true };
  return { ok: true, status: 200, json: async () => ({ analyses, pending: [], gen: 1 }) };
};

mock.timers.enable({ apis: ["setTimeout", "Date"], now: 1_780_000_000_000 });
const { knownAnalysis, primeAnalyses } = await import("../src/lib/analysis.js");

async function advance(ms) {
  for (let t = 0; t < ms; t += 500) {
    for (let j = 0; j < 30; j++) await Promise.resolve();
    mock.timers.tick(500);
  }
  for (let j = 0; j < 30; j++) await Promise.resolve();
}

const ID = "11111111-2222-4333-8444-555555555555";

test("with the server out, the poll for a first-play verdict stops by itself", async () => {
  primeAnalyses([ID]);
  await advance(500);
  assert.equal(posts, 1);
  assert.equal(knownAnalysis(ID).bpm, 120, "the published tempo is in use");

  up = false; // the tunnel
  posts = 0;
  await advance(10 * 60_000);
  assert.ok(posts >= 1, "it did try");
  assert.ok(posts <= 6, `at most 6 polls in ten minutes of outage, got ${posts} (400 before the fix)`);
  assert.equal(knownAnalysis(ID).bpm, 120, "an outage is not a verdict: the tempo in hand is kept");
});
