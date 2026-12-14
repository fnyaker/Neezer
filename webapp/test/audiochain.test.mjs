// The order of the processed chain and the transition gain's continuity
// (src/lib/audio/graph.js), the contract the web player and the native app
// share (docs/agents/playback.md, « the order of the chain » and « the
// transition gain never jumps »):
//
//  1. source → normalization → the person's volume → tone (EQ, bass shelf and
//     its compressor) → LIMITER, the limiter being the last node the ear path
//     crosses before the destination (a delay only delays) — with the
//     mono/balance stage engaged too, since the balance can raise a sample;
//  2. a transition gain re-armed by a new event starts from the value it HAS
//     at that moment, sampled the way the audio thread renders it: no step;
//  3. an instantaneous write to an AUDIBLE element's transition gain is a
//     ramp, never a step; to a silent one it is immediate.
//
// The Web Audio stand-in (test/fakeaudio.mjs) renders AudioParam timelines by
// the spec and reads `param.value` one quantum behind `currentTime`, as an
// engine does.
import test from "node:test";
import assert from "node:assert/strict";
import { FakeContext, fakeElement, pathsToDestination } from "./fakeaudio.mjs";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { AudioContext: FakeContext, addEventListener() {}, location: { href: "http://srv/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;

const S = await import("../src/lib/stores.js");
const P = await import("../src/lib/audio/pan.js");
const G = await import("../src/lib/audio/graph.js");

// The chain only exists once something routes an element.
const el = fakeElement();
G.wireAudio(el);
const ctx = FakeContext.last;
assert.ok(ctx, "the graph was built on the stand-in");
const source = ctx.nodes.find((n) => n.kind === "source" && n.element === el);

function earPaths() {
  return pathsToDestination(source, ctx.destination).filter(
    // The analysis taps end on analysers, not the destination; the only
    // other way to the destination is the ear path.
    (p) => !p.some((n) => n.kind === "analyser")
  );
}
const kinds = (p) => p.map((n) => (n.kind === "biquad" ? `biquad:${n.type}` : n.kind));
// The last node of a path before the destination that can change a level
// (a delay only delays).
const lastLeveller = (p) => [...p].reverse().find((n) => n.kind !== "destination" && n.kind !== "delay");

test("the chain: normalization and volume, then tone, then the limiter last", () => {
  const paths = earPaths();
  assert.equal(paths.length, 1, "one way to the ears with the pan stage off");
  const k = kinds(paths[0]);
  assert.deepEqual(k, [
    "source",
    "gain", // normalization (per source)
    "gain", // the transition fade (per source)
    "gain", // input: the sources sum here
    "gain", // the person's volume (shared)
    ...new Array(10).fill("biquad:peaking"), // the ten EQ bands
    "biquad:lowshelf", // the bass lift
    "compressor", // the bass lift's compressor
    "compressor", // THE LIMITER
    "gain", // output (the analysers tap here)
    "delay", // the look-ahead: a delay
    "destination",
  ]);
  const comp = paths[0].filter((n) => n.kind === "compressor");
  assert.equal(lastLeveller(paths[0]), paths[0][paths[0].indexOf(comp[1]) + 1], "only `output` (unity) follows the limiter");
  assert.equal(comp[1].ratio.at(0), 20, "the last compressor is the brick-wall limiter");
  assert.equal(comp[1].threshold.at(0), -0.5);
});

test("the person's volume is a node before the tone stage, and a routed element plays at unity", () => {
  G.setPlayerVolume(0.5, [el]);
  assert.equal(el.volume, 1, "the routed element no longer carries the level");
  const p = earPaths()[0];
  const volume = p[4];
  ctx.currentTime = 1;
  assert.ok(Math.abs(volume.gain.at(1) - 0.5) < 1e-3, `the volume node holds the level (${volume.gain.at(1)})`);
  // Smoothed: a slider step is not a step in the sound.
  assert.ok(volume.gain.at(0.005) > 0.55, "a volume change glides (τ 10 ms), it does not step");
  G.setPlayerVolume(1, [el]);
  ctx.currentTime = 2;
  // An element nothing routes keeps its own volume, as before.
  const plain = fakeElement();
  G.setPlayerVolume(0.4, [plain]);
  assert.equal(plain.volume, 0.4);
  G.syncElementVolume(el);
  assert.equal(el.volume, 1);
  G.setPlayerVolume(1, [plain]);
});

test("the share sheet's preview keeps its own volume: it joins after the volume node", () => {
  const pv = fakeElement();
  pv.volume = 0.3; // the share sheet mirrors the player's level onto it
  G.wirePreview(pv);
  const src = ctx.nodes.find((n) => n.kind === "source" && n.element === pv);
  const p = pathsToDestination(src, ctx.destination).find((x) => !x.some((n) => n.kind === "analyser"));
  assert.deepEqual(kinds(p).slice(0, 4), ["source", "gain", "gain", "biquad:peaking"], "norm, fade, then the tone stage");
  assert.equal(pv.volume, 0.3, "its level is left on the element");
  G.syncElementVolume(pv);
  G.releasePreview();
});

test("the analysers read the limited signal, before the balance", () => {
  const all = pathsToDestination(source, ctx.destination);
  const analyser = ctx.nodes.find((n) => n.kind === "analyser");
  const output = earPaths()[0].at(-3);
  assert.ok([...output.outs].some((n) => n.kind === "gain" && [...n.outs].includes(analyser)), "output → analysisBus → analysers");
  assert.ok(all.length >= 1);
});

test("with the balance on, the ear path still ends on a limiter", async () => {
  P.setBalance(0.6);
  ctx.currentTime = 3;
  // The stage is entered through a short dry/wet fade; the wet path is the
  // steady one.
  const paths = earPaths();
  const wet = paths.find((p) => p.some((n) => n.kind === "panner"));
  assert.ok(wet, "the stage is in the path");
  const k = kinds(wet);
  const at = k.indexOf("panner");
  assert.deepEqual(k.slice(at), ["panner", "compressor", "delay", "destination"], `after the panner: ${k.slice(at)}`);
  assert.equal(lastLeveller(wet).kind, "compressor", "the balance cannot push a sample past the ceiling");
  assert.equal(lastLeveller(wet).ratio.at(0), 20);
  const state = G.pathState(el);
  assert.equal(state.pan.limiter, true);
  P.setBalance(0);
});

// -- the transition gain -------------------------------------------------------

const fadeParamOf = (e) => {
  const s = ctx.nodes.find((n) => n.kind === "source" && n.element === e);
  return [...[...s.outs][0].outs][0].gain; // source → norm → fade
};

// Renders a param 1 ms at a time AS THE CLOCK MOVES (an event changes the
// timeline from its time on; what was rendered before it stays rendered), and
// keeps the largest step between two consecutive renders.
function sampler(param, t0, dt = 0.001) {
  let t = t0;
  let prev = param.at(t0);
  const s = {
    max: 0,
    // Render up to `to`, then move the context's clock there.
    to(to) {
      for (; t + dt <= to + 1e-9; ) {
        t += dt;
        const v = param.at(t);
        s.max = Math.max(s.max, Math.abs(v - prev));
        prev = v;
      }
      ctx.currentTime = to;
      return s;
    },
  };
  ctx.currentTime = t0;
  return s;
}

test("a fade interrupted by the next event continues from the value it has: no step", () => {
  const e = fakeElement();
  G.wireAudio(e);
  const g = fadeParamOf(e);
  e.paused = true;
  ctx.currentTime = 10;
  G.setFade(e, 0);
  e.paused = false;
  const s = sampler(g, 10);
  // A 60 ms skip ramp up (the steepest one the player uses)...
  G.fadeElement(e, 1, 0.06);
  // ...interrupted 9.3 ms in (a skip right after a skip), ramp back down.
  s.to(10.0093);
  G.fadeElement(e, 0, 0.06);
  // ...and again 20 ms later, back up (a play pressed during a softened pause).
  s.to(10.0293);
  G.fadeElement(e, 1, 0.75);
  s.to(11);
  // Equal-power at 60 ms: the steepest legitimate change is π/2 / 60 ms ≈ 0.026
  // per ms. A step from a stale read (`param.value`, one quantum behind) was
  // 0.04-0.07 on these ramps.
  assert.ok(s.max < 0.03, `largest change between two 1 ms renders: ${s.max.toFixed(4)}`);
  assert.equal(g.at(11), 1, "a finished ramp ends exactly at 1");
});

test("a crossfade interrupted mid-way and taken down from where it is", () => {
  const e = fakeElement();
  G.wireAudio(e);
  const g = fadeParamOf(e);
  e.paused = true;
  ctx.currentTime = 20;
  G.setFade(e, 0);
  e.paused = false;
  const s = sampler(g, 20);
  G.fadeElement(e, 1, 3); // a 3 s fade in
  s.to(21.2);
  const here = g.at(21.2);
  assert.ok(Math.abs(G.fadeLevel(e) - here) < 1e-6, "fadeLevel reads the envelope now");
  G.fadeElement(e, 0, 1.5); // a skip: it is now the outgoing title
  assert.ok(Math.abs(g.at(21.2) - here) < 1e-6, "the new ramp starts where the old one was");
  s.to(23);
  assert.ok(s.max < 0.005, `no step over the whole thing (${s.max.toFixed(4)})`);
  assert.equal(g.at(23), 0);
});

test("an instantaneous write to an audible element's gain is a ramp; to a silent one it is immediate", () => {
  const e = fakeElement();
  G.wireAudio(e);
  const g = fadeParamOf(e);
  const s = sampler(g, 30);
  G.fadeElement(e, 0.4, 0.5);
  s.to(30.5);
  const before = s.max;
  // Playing: setFade(1) is what cancelCrossfade/finishCrossfade used to do to
  // the incoming title at 0.4 — a +8 dB step. Now a 60 ms ramp.
  G.setFade(e, 1);
  assert.ok(Math.abs(g.at(30.5) - 0.4) < 1e-6, "still where it was at the write");
  s.max = 0;
  s.to(31);
  assert.ok(s.max < 0.03, `ramped (${s.max.toFixed(4)}; ${before.toFixed(4)} before)`);
  assert.equal(g.at(31), 1);
  // Paused (or loading, or empty): nothing is heard, the value lands at once.
  e.paused = true;
  ctx.currentTime = 32;
  G.setFade(e, 0);
  assert.equal(g.at(32), 0);
  assert.equal(G.fadeLevel(e), 0);
});

test("a pause's ramp down and the play's ramp up, reversed half way, never step", () => {
  // What Player.svelte#softPause / rampUp schedule: 0.75 s (half of a 1.5 s
  // manual-change time) down, a play 0.3 s into it, back up from there.
  const e = fakeElement();
  G.wireAudio(e);
  const g = fadeParamOf(e);
  const s = sampler(g, 40);
  G.fadeElement(e, 0, 0.75);
  s.to(40.3);
  const level = G.fadeLevel(e);
  assert.ok(level > 0.5 && level < 0.95, `0.3 s into the pause the gain is part-way (${level.toFixed(3)})`);
  G.fadeElement(e, 1, 0.75 * (1 - level));
  s.to(41.5);
  assert.equal(g.at(41.5), 1);
  // Down to 0 then the element pauses; the next play starts it at 0 (paused:
  // immediate) and brings it up.
  s.to(42);
  G.fadeElement(e, 0, 0.75);
  s.to(42.75);
  e.paused = true;
  G.setFade(e, 0);
  e.paused = false;
  s.to(43);
  G.fadeElement(e, 1, 0.75);
  s.to(44);
  assert.ok(s.max < 0.01, `no step (${s.max.toFixed(4)})`);
  assert.equal(g.at(44), 1);
});

test("valueAt follows the spec's curve interpolation", () => {
  const e = fakeElement();
  G.wireAudio(e);
  const g = fadeParamOf(e);
  ctx.currentTime = 50;
  G.fadeElement(e, 0, 1);
  for (const t of [50, 50.013, 50.25, 50.5, 50.77, 50.999, 51, 52]) {
    assert.ok(Math.abs(G.valueAt(g, t) - g.at(t)) < 1e-6, `at ${t}: ${G.valueAt(g, t)} vs ${g.at(t)}`);
  }
});

S.crossfadeEnabled.set(false);

test("a lagging audio thread: a leaving title waits for the AUDIO clock, a person's wait does not", async () => {
  // On a loaded machine the context renders late: wall clock passes the ramp's
  // end while the audio thread is still inside it. The net used to resolve at
  // the fade + 0.25 s of wall clock, and a retiring title was stopped where
  // its ramp had got to (CI, 2026-12-14: 0.529 of full level, one step).
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const t0 = ctx.currentTime;
  let resolved = false;
  const done = G.fadeDone(el, 0.05, { audioClock: true }).then(() => (resolved = true));
  await sleep(450); // past 0.05 + 0.25 s of wall clock; the audio clock has not moved
  assert.equal(resolved, false, "resolved while the audio thread was still inside the ramp");
  ctx.currentTime = t0 + 0.06; // the audio thread catches up past the ramp's end
  await sleep(400);
  assert.equal(resolved, true, "still waiting once the ramp was rendered");
  await done;

  // A context that stops rendering does not hold the caller: suspended, the
  // net resolves at once.
  resolved = false;
  const again = G.fadeDone(el, 0.05, { audioClock: true }).then(() => (resolved = true));
  ctx.state = "suspended";
  await sleep(400);
  ctx.state = "running";
  assert.equal(resolved, true, "a suspended context held the wait");
  await again;

  // A wait a person is behind (a « Suivant » awaits its soft ramp) keeps the
  // wall clock: on the audio clock a lagging context held the tap until the
  // next one replaced it (flowfade, CI 2026-12-14: 2 moves for 3 taps).
  resolved = false;
  const tap = G.fadeDone(el, 0.05).then(() => (resolved = true));
  await sleep(450); // audio clock still, wall clock past 0.05 + 0.25 s
  assert.equal(resolved, true, "a person's wait was held by the audio clock");
  await tap;

  // And the leaving title is not held past the cap if the clock never moves.
  resolved = false;
  const stuck = G.fadeDone(el, 0.05, { audioClock: true }).then(() => (resolved = true));
  await sleep(0.05 * 1000 + 1500 + 700);
  assert.equal(resolved, true, "a stopped audio clock held the leaving title past the cap");
  await stuck;
});
