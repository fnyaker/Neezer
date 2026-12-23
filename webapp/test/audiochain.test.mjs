// The order of the processed chain and the transition gain's continuity
// (src/lib/audio/graph.js), the contract the web player and the native app
// share (docs/agents/playback.md, « the order of the chain » and « the
// transition gain never jumps »):
//
//  1. source → ONE level (normalization × « Gain » × the person's volume) → fade
//     → tone (the bands not at 0 dB, the bass shelf and its compressor) → balance
//     → LIMITER, the last node that can change a level, and each of them in the
//     path only while it can do something;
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

const only = (kind, p) => p.filter((n) => n.kind === kind);
// A change of stages crosses over in 60 ms of audio; its clean-up then waits for
// its timer (nothing renders here).
const crossed = () => {
  ctx.currentTime += 0.1;
  return new Promise((r) => setTimeout(r, 260));
};

test("nothing set: the sound crosses unity gains and nothing else", () => {
  const paths = earPaths();
  assert.equal(paths.length, 1, "one way to the ears");
  assert.deepEqual(kinds(paths[0]).filter((k) => k !== "gain"), ["source", "delay", "destination"]);
  for (const g of only("gain", paths[0])) assert.equal(g.gain.at(0), 1);
});

test("the chain: one level per source, the tone, then the limiter last", async () => {
  S.eqBands.set([3, 0, 0, 0, 0, 0, 0, 0, 0, -2]);
  S.eqEnabled.set(true);
  S.bassBoost.set(0.5);
  await crossed();
  const paths = earPaths();
  assert.equal(paths.length, 1, "one way to the ears with the pan stage off");
  assert.deepEqual(kinds(paths[0]), [
    "source",
    "gain", // the level: normalization × the « Gain » bar × the person's volume
    "gain", // the transition fade
    "gain", // input: the sources sum here
    "biquad:peaking", // 31 Hz
    "biquad:peaking", // 16 kHz: a band at 0 dB is not in the path
    "biquad:lowshelf", // the bass lift
    "compressor", // the bass lift's compressor
    "gain", // this stretch's gate
    "gain", // output (the analysers tap here)
    "gain", // where the ears' own stages end
    "compressor", // THE LIMITER
    "gain", // its gate
    "delay", // the look-ahead: a delay
    "destination",
  ]);
  const limiter = only("compressor", paths[0])[1];
  assert.equal(limiter.ratio.at(0), 20, "the last compressor is the brick-wall limiter");
  assert.equal(limiter.threshold.at(0), 0, "and it is the identity up to full scale");
  assert.deepEqual(G.pathState(el).stages, { bands: [0, 9], bass: true, limiter: true });
});

test("a stage comes and goes without a hole nor a double: the gates add up to 1", async () => {
  S.eqBands.set([3, 0, 0, 0, 0, 4, 0, 0, 0, -2]); // 1 kHz joins
  const t0 = ctx.currentTime;
  const paths = earPaths();
  assert.equal(paths.length, 2, "both stretches are up during the crossing");
  const gates = paths.map((p) => p[p.findIndex((n) => n.kind === "compressor") + 1]);
  assert.notEqual(gates[0], gates[1]);
  for (let ms = 0; ms <= 80; ms++) {
    const sum = gates.reduce((a, g) => a + g.gain.at(t0 + ms / 1000), 0);
    assert.ok(Math.abs(sum - 1) < 1e-6, `${ms} ms: ${sum}`);
  }
  await crossed();
  assert.equal(earPaths().length, 1);
  assert.deepEqual(G.pathState(el).stages.bands, [0, 5, 9]);
  // A band moved while it is in the path is the same node, glided.
  const band = only("biquad", earPaths()[0])[1];
  S.eqBands.set([3, 0, 0, 0, 0, 6, 0, 0, 0, -2]);
  assert.equal(only("biquad", earPaths()[0])[1], band);
  // Back at 0 it stays a second (a hand crossing 0 dB rebuilds nothing)...
  S.eqBands.set([3, 0, 0, 0, 0, 0, 0, 0, 0, -2]);
  assert.equal(only("biquad", earPaths()[0]).length, 4);
  await new Promise((r) => setTimeout(r, 1100));
  await crossed();
  assert.deepEqual(G.pathState(el).stages.bands, [0, 9], "...then leaves the path");
  // Everything off: the untouched sound again.
  S.eqEnabled.set(false);
  S.bassBoost.set(0);
  await new Promise((r) => setTimeout(r, 1100));
  await crossed();
  assert.deepEqual(G.pathState(el).stages, { bands: [], bass: false, limiter: false });
  assert.deepEqual(kinds(earPaths()[0]).filter((k) => k !== "gain"), ["source", "delay", "destination"]);
});

test("normalization, « Gain » and volume are one multiplication, and it glides", () => {
  G.setElementGain(el, -10); // replayGain = -(-10 + 18.4) = -8.4
  S.normalization.set("medium"); // +5: -3.4 dB
  S.fxGain.set(-2);
  G.setPlayerVolume(0.5, [el]);
  assert.equal(el.volume, 1, "the routed element no longer carries the level");
  const level = [...source.outs][0];
  const want = 0.5 * 10 ** (-5.4 / 20);
  ctx.currentTime += 1;
  assert.ok(Math.abs(level.gain.at(ctx.currentTime) - want) < 1e-3, `${level.gain.at(ctx.currentTime)} for ${want}`);
  assert.equal([...level.outs][0].gain.at(ctx.currentTime), 1, "the fade is the transitions' own");
  // Smoothed: a slider step is not a step in the sound.
  const t = ctx.currentTime;
  G.setPlayerVolume(1, [el]);
  const at5 = level.gain.at(t + 0.005) / want;
  assert.ok(at5 > 1.2 && at5 < 1.6, `a volume change glides (τ 10 ms), it does not step (${at5})`);
  S.fxGain.set(0);
  S.normalization.set("off");
  ctx.currentTime += 1;
  // An element nothing routes keeps its own volume, as before.
  const plain = fakeElement();
  G.setPlayerVolume(0.4, [plain]);
  assert.equal(plain.volume, 0.4);
  G.syncElementVolume(el);
  assert.equal(el.volume, 1);
  G.setPlayerVolume(1, [plain]);
});

test("« Gain automatique » holds what the forecast asks for, whatever the volume, and the bar waits", () => {
  S.eqBands.set([0, 6, 0, 0, 0, 0, 0, 0, 0, 0]);
  S.eqEnabled.set(true);
  S.fxGain.set(4);
  S.fxGainAuto.set(true);
  G.setElementGain(el, -8.4); // a -8 LUFS master
  const auto = G.preampDb(-8.4);
  assert.ok(auto < -3 && auto > -6, `62 Hz +6 dB asks for ${auto}`);
  assert.equal(G.soundForecast(-8.4).risk, "none", "and then nothing is left to fear");
  G.setPlayerVolume(0.3, [el]);
  assert.equal(G.preampDb(-8.4), auto, "one number for the title: a volume move does not change it");
  G.setPlayerVolume(1, [el]);
  S.fxGainAuto.set(false);
  assert.equal(G.preampDb(-8.4), 4);
  assert.equal(G.soundForecast(-8.4).risk, "sure");
  S.fxGain.set(0);
  S.eqEnabled.set(false);
});

test("the share sheet's preview keeps its own volume: its level leaves the player's out", () => {
  const pv = fakeElement();
  pv.volume = 0.3; // the share sheet mirrors the player's level onto it
  G.setPlayerVolume(0.3, [el]);
  G.wirePreview(pv);
  ctx.currentTime += 1;
  const src = ctx.nodes.find((n) => n.kind === "source" && n.element === pv);
  assert.equal([...src.outs][0].gain.at(ctx.currentTime), 1);
  assert.equal(pv.volume, 0.3, "its level is left on the element");
  G.syncElementVolume(pv);
  G.releasePreview();
  G.setPlayerVolume(1, [el]);
});

test("with the balance on, the limiter is after it, and there is one", async () => {
  P.setBalance(0.6);
  await crossed();
  ctx.currentTime += 1;
  await crossed();
  // The stage is entered through a short dry/wet fade; the wet path is the
  // steady one.
  const wet = earPaths().find((p) => p.some((n) => n.kind === "panner"));
  assert.ok(wet, "the stage is in the path");
  const k = kinds(wet);
  assert.deepEqual(k.slice(k.indexOf("panner")), ["panner", "gain", "compressor", "gain", "delay", "destination"]);
  assert.equal(only("compressor", wet).length, 1);
  assert.equal(only("compressor", wet)[0].ratio.at(0), 20);
  // The analysers read before the balance: the original stereo image.
  const output = wet[wet.indexOf(only("panner", wet)[0]) - 2];
  const analyser = ctx.nodes.find((n) => n.kind === "analyser");
  assert.ok([...output.outs].some((n) => n.kind === "gain" && [...n.outs].includes(analyser)), "output → analysisBus → analysers");
  P.setBalance(0);
  await crossed();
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
