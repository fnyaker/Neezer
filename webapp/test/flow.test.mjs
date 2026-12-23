// The Flow one title at a time (lib/flow.js): the next title is queued as soon
// as a title starts (so it preloads), re-chosen when the session says
// something, and a "suivant" never waits on the network.
//
// Counts, not times: each test says how many /api/flow/next requests an
// action costs and what they carried.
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

let n = 0;
let fail = false;
const asked = [];
globalThis.fetch = async (url, opts) => {
  const b = opts && opts.body ? JSON.parse(opts.body) : null;
  if (!String(url).includes("/flow/next")) return response(200, {});
  asked.push(b);
  if (fail) return response(500, {});
  const tracks = Array.from({ length: b.n || 1 }, () => ({ deezer_id: `t${++n}`, title: `T${n}`, duration: 200, energy: 0.4 }));
  return response(200, { tracks });
};
function response(status, body) {
  return { ok: status < 300, status, headers: { get: () => null }, json: async () => body, text: async () => JSON.stringify(body) };
}

const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const flow = await import("../src/lib/flow.js");
const settle = () => new Promise((r) => setTimeout(r, 0));
const ids = () => get(player).queue.map((t) => t.deezer_id);

async function started(energy = null) {
  asked.length = 0;
  fail = false;
  await flow.startFlow(energy);
  await settle();
}

test("starting asks once for three titles: one plays, one is queued, one is held back", async () => {
  await started(0.7);
  assert.equal(asked.length, 1);
  assert.equal(asked[0].n, 3);
  assert.equal(asked[0].energy, 0.7);
  assert.equal(ids().length, 2, "the next is queued at once, so it preloads");
  assert.equal(get(player).context.kind, "flow");
  assert.ok(flow._state().reserve);
});

test("the next title is chosen as soon as the playing one is the last, once", async () => {
  await started();
  player.next();
  const s = () => get(player);
  assert.equal(s().index, s().queue.length - 1);
  const before = asked.length;
  flow.tick(s(), { remaining: 180, background: false });
  flow.tick(s(), { remaining: 179.8, background: false });
  flow.tick(s(), { remaining: 179.5, background: false });
  await settle();
  await settle();
  assert.equal(asked.length, before + 1, "one choice, not one per position update");
  assert.equal(asked[asked.length - 1].n, 2, "the next and a reserve, in one request");
  assert.equal(s().index, s().queue.length - 2, "a next is queued minutes before the end");
  flow.tick(s(), { remaining: 10, background: false });
  await settle();
  assert.equal(asked.length, before + 1, "a next already chosen is not asked again");
});

test("a failed choice is tried once more near the end, not on every update", async () => {
  await started();
  fail = true;
  player.next();
  player.next(); // the reserve is spent: a failure has nothing to fall back on
  assert.equal(flow._state().reserve, null);
  const before = asked.length;
  const s = () => get(player);
  for (let i = 0; i < 6; i++) flow.tick(s(), { remaining: 150 - i, background: false });
  await settle();
  await settle();
  for (let i = 0; i < 4; i++) flow.tick(s(), { remaining: 150 - i, background: false });
  await settle();
  assert.equal(asked.length, before + 1, "one try while the title has time");
  flow.tick(s(), { remaining: 19, background: false });
  flow.tick(s(), { remaining: 18, background: false });
  await settle();
  await settle();
  assert.equal(asked.length, before + 2, "one more try before the queue runs out");
  fail = false;
});

test("'suivant' faster than the choice plays the reserve at once, with no request", async () => {
  await started();
  player.next(); // onto the queued second title: now the last
  const reserve = flow._state().reserve.deezer_id;
  const before = asked.length;
  player.next();
  assert.equal(get(player).queue[get(player).index].deezer_id, reserve);
  assert.equal(asked.length, before, "nothing waited on the network");
});

test("with no reserve, 'suivant' at the end asks nothing itself (the player's continuation asks once)", async () => {
  await started();
  player.next();
  player.next(); // the reserve is spent
  assert.equal(flow._state().reserve, null);
  const s0 = get(player);
  const before = asked.length;
  const r = player.skipNext();
  await settle();
  await settle();
  assert.equal(r.moved, false);
  assert.equal(get(player).index, s0.index, "the tap does not move on by itself");
  assert.equal(asked.length, before, "no request beside the player's own");
  // The player's continuation (Player.svelte#continueAfterEnd) then asks once:
  const more = await flow.nextNow();
  assert.equal(more.length, 1);
  assert.equal(asked.length, before + 1);
});

test("what was heard and the buttons go with the next choice", async () => {
  await started();
  const first = ids()[0];
  flow.noteHeard(first, 7);
  flow.moreLikeThis();
  flow.nudgeEnergy(1);
  await settle();
  await settle();
  const last = asked[asked.length - 1];
  assert.deepEqual(last.heard, [{ id: first, s: 7 }]);
  assert.deepEqual(last.more, [first]);
  // from "Libre", one notch up from the playing title's own energy (0.4)
  assert.equal(last.energy, 0.5);
  assert.ok(last.exclude.includes(first));
});

test("feedback after the choice chooses the next again", async () => {
  await started();
  const chosen = ids()[1];
  flow.nudgeEnergy(-1);
  await settle();
  await settle();
  assert.equal(ids().length, 2);
  assert.notEqual(ids()[1], chosen);
});

test("'moins comme ça' notes it and moves on to a title chosen with it", async () => {
  await started();
  const cur = ids()[0];
  await flow.lessLikeThis();
  const last = asked.filter((b) => b.less.length).pop();
  assert.deepEqual(last.less, [cur]);
  assert.notEqual(get(player).queue[get(player).index].deezer_id, cur);
});

test("a failed choice falls back on the reserve", async () => {
  await started();
  const reserve = flow._state().reserve.deezer_id;
  fail = true;
  player.next();
  flow.tick(get(player), { remaining: 3, background: false });
  await settle();
  await settle();
  await settle();
  assert.equal(ids()[2], reserve);
  fail = false;
});

test("nudges stop at the ends, and the names are the server's", async () => {
  await started(0.9);
  flow.nudgeEnergy(1);
  assert.equal(get(flow.flowSession).energy, 0.9);
  flow.nudgeEnergy(-1);
  assert.equal(get(flow.flowSession).energy, 0.7);
  assert.equal(flow.energyName(null), "Libre");
  assert.equal(flow.energyName(0.68), "Énergique");
});

test("a Flow queue saved by an older app goes on, in a session of its own", async () => {
  asked.length = 0;
  fail = false;
  flow.flowSession.set(null);
  player.playQueue([{ deezer_id: "old1", duration: 200 }], 0, { kind: "flow" });
  flow.tick(get(player), { remaining: 5, background: false });
  await settle();
  await settle();
  assert.equal(asked.length >= 1, true);
  assert.ok(get(player).context.id, "the queue is given a session");
  assert.equal(get(player).context.id, get(flow.flowSession).sid);
  assert.equal(ids().length, 2);
});

// -- what the steering panel shows (FlowPicker) -------------------------------
// Six stops over the ONE discovery level the server stores: the numbers are the
// contract, the names are the UI's (labels say where the thumb is, and a level
// written by an older build lands on the nearest stop, never between two).

test("diversity has six stops, ascending, each with a French name", () => {
  const steps = flow.DIVERSITY_STEPS;
  assert.equal(steps.length, 6);
  assert.equal(steps[0].value, 0);
  assert.equal(steps[steps.length - 1].value, 1);
  for (let i = 1; i < steps.length; i++) {
    assert.ok(steps[i].value > steps[i - 1].value, "the stops ascend");
    assert.notEqual(steps[i].name, steps[i - 1].name, "two stops never share a name");
  }
  for (const s of steps) assert.ok(s.name, `"${s.name}" is labelled`);
  assert.equal(steps[0].name, "Prudent");
  assert.equal(steps[5].name, "Large");
});

test("a level lands on the nearest stop, ties upward", () => {
  assert.equal(flow.diversityStep(0).name, "Prudent");
  assert.equal(flow.diversityStep(0.35).name, "Voisin", "the stored default (0.35) has a home");
  assert.equal(flow.diversityStep(0.5).name, "Exploration", "0.5 is equidistant: the wider stop wins");
  assert.equal(flow.diversityStep(1).name, "Large");
  assert.equal(flow.diversityStep(-3).name, "Prudent", "a value outside 0…1 is clamped, not invented");
  assert.equal(flow.diversityStep(9).name, "Large");
  assert.equal(flow.diversityIndex(NaN), 0, "a missing level starts at the careful end");
});

test("the aim summary says the genres then the breadth, in two names at most", () => {
  assert.equal(flow.flowAimSummary([], 0.4), "Tous les styles · Voisin");
  assert.equal(flow.flowAimSummary(["Techno"], 0.6), "Techno · Exploration");
  assert.equal(flow.flowAimSummary(["Techno", "House"], 0.8), "Techno, House · Aventure");
  assert.equal(flow.flowAimSummary(["Techno", "House", "Trance"], 1), "Techno, House +1 · Large");
  assert.equal(
    flow.flowAimSummary(["A", "B", "C", "D", "E", "F", "G"], 0),
    "A, B +4 · Prudent",
    "never more than STYLES_MAX names, and the chip stays short"
  );
  assert.equal(flow.flowAimSummary([null, "", "Pop"], 0.2), "Pop · Proche", "junk is ignored");
});

test("the short aim keeps the breadth when the genre names run out of room", () => {
  assert.equal(flow.flowAimShort([], 0.4), "Tous les styles · Voisin");
  assert.equal(flow.flowAimShort(["Techno"], 0.6), "Techno · Exploration");
  assert.equal(flow.flowAimShort(["Techno", "House"], 0.8), "Techno, House · Aventure");
  assert.equal(flow.flowAimShort(["Techno", "House", "Trance"], 0.8), "3 genres · Aventure");
  assert.equal(flow.flowAimShort(["A", "B", "C", "D", "E", "F", "G"], 1), "6 genres · Large");
});

test("a Flow launched from a list names it at every choice, and an ordinary one names nothing", async () => {
  asked.length = 0;
  await flow.flowFrom("favorites");
  await settle();
  assert.equal(asked[0].from, "favorites");
  player.next();
  flow.tick(get(player));
  await settle();
  assert.equal(asked.at(-1).from, "favorites", "the next title is chosen from the list too");
  await started();
  assert.equal("from" in asked[0], false);
});
