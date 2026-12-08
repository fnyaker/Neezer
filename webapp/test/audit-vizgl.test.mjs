// Audit (slice weblib04): the GL scene's policy (lib/viz/scenes/gl.js), on a
// renderer with no GPU — what is pinned is what the ENGINE does, not pixels.
//
//   05  A world's chunk that failed to load (a dropped link, a deploy that
//       replaced the chunk hashes) was never asked for again: `want()` memoised
//       the key, `promote()` dropped the failed stage, and a fixed mode (pulse,
//       aurora, spectrum, scope) drew a cleared canvas for the life of the
//       scene. Now the failed world is retried on a bounded exponential backoff
//       (2, 4, 8 … 60 s — never a storm), a blank screen shows a fallback world
//       meanwhile, and when nothing at all can load the scene says so
//       (`unavailable`) instead of staying silently blank.
//   04  Eco is pushed into a live scene (setOptions). Turning it on, off and on
//       again threw: the toggle reset the memoised eco grade (`gqEco = null`)
//       but not the key it was memoised on, so the next read returned null and
//       `applySize` dereferenced it — the live scene died on a person's tap.
//   07  setCover(url) uploads the artwork for the worlds that draw WITH it
//       (artwork, stage, vinyl…). A cover that failed to load did nothing: the
//       PREVIOUS track's sleeve stayed in the texture (uCoverOK still 1), and
//       the same URL was never fetched again once the link came back.
import { readFileSync } from "node:fs";
import test from "node:test";
import assert from "node:assert/strict";
import { createGeometry } from "../src/lib/viz/geometry.js";
import { vizCoreFromBytes } from "../src/lib/viz/core.js";
import { tierPreset } from "../src/lib/viz/quality.js";
import { createPalette } from "../src/lib/viz/palette.js";
import { createGLScene } from "../src/lib/viz/scenes/gl.js";
import { loadWorld } from "../src/lib/viz/worlds/index.js";

const core = vizCoreFromBytes(readFileSync(new URL("../src/lib/audio/rhythm.wasm", import.meta.url)));
const BANDS = 120;

function frameAt(t) {
  const bands = new Float32Array(BANDS).fill(0.4);
  const beatEvery = 0.5;
  const idx = Math.floor(t / beatEvery);
  const beat = idx !== Math.floor((t - 1 / 94) / beatEvery);
  return {
    t, dt: 1 / 94, bands,
    energy: { sub: 0.4, bass: 0.5, lowMid: 0.3, mid: 0.35, high: 0.2, air: 0.12 },
    features: {
      level: 0.7, flux: 0.02, lowFlux: 0.03, midFlux: 0.02, highFlux: 0.01, centroidN: 0.45,
      flatness: 0.35, percussivity: 0.6, vocalMod: 0.4, crest: 3, silent: false, kick: beat ? 0.9 : 0.2,
      dynamics: 1, tonal: 0.5, melody: 0.6, melodyPitch: 0.5, melodyFlux: 0.03, chordChange: 0.1,
      chroma: new Float32Array(12),
    },
    beat: {
      bpm: 120, confidence: 0.8, phase: (t % beatEvery) / beatEvery, beat, beatIndex: idx, barPos: idx % 4,
      beatsPerBar: 4, downbeat: beat && idx % 4 === 0, onset: beat ? 0.8 : 0, kickPulse: 0.8,
      sinceBeat: t % beatEvery, period: beatEvery, locked: true,
    },
    style: null,
    wave: null,
  };
}

// A renderer that records what reached the screen.
function fakeRenderer() {
  const h = { f() {}, v2() {}, v4() {}, v4a() {}, use() {}, ready: true };
  const rec = { presented: 0, cleared: 0, drawn: new Map() };
  const target = { a: true, out: null, fresh: true, dispose() {} };
  return {
    rec,
    lost: false,
    gpuMs: 0,
    program: () => ({ ready: true, use: () => {}, failed: false }),
    worldTarget: () => target,
    dataTexture: () => ({ upload() {}, dispose() {} }),
    setSize() {},
    setCover() {},
    clear() {
      rec.cleared++;
    },
    beginFrame: () => true,
    drawWorld: (_h, _t, fill) => {
      fill(h);
      return true;
    },
    present: () => {
      rec.presented++;
      return true;
    },
  };
}

// `seconds` of a running scene: the analysis at 94 Hz, pictures at 60, the
// event loop given a turn every picture so a chunk's promise can settle.
async function play(seconds, opts) {
  let simT = 0;
  const scene = createGLScene({
    preset: tierPreset("high"), now: () => simT, fps: 60, flash: "off", layout: "full", core, ...opts,
  });
  const renderer = fakeRenderer();
  const pal = createPalette("neon");
  scene.attach(renderer);
  scene.resize(640, 360, tierPreset("high"), createGeometry().out, 1);
  const log = [];
  let nextDraw = 0;
  let presentedAt = null;
  for (let t = 0; t < seconds; t += 1 / 94) {
    simT = t;
    const f = frameAt(t);
    pal.update(f, 1 / 94);
    scene.update(f, 1 / 94);
    if (t >= nextDraw) {
      nextDraw = t + 1 / 60;
      const before = renderer.rec.presented;
      scene.draw(null, 640, 360, pal.out, null);
      if (renderer.rec.presented > before && presentedAt === null) presentedAt = t;
      log.push({ t, world: scene.world, presented: renderer.rec.presented });
      await new Promise((r) => setImmediate(r));
    }
  }
  const out = { scene, rec: renderer.rec, log, presentedAt, world: scene.world, unavailable: scene.unavailable };
  scene.dispose();
  return out;
}

test("05: a fixed world that cannot load is not a blank screen: a fallback world draws", async () => {
  // A world id with no chunk: loadWorld rejects exactly as a failed import does.
  const r = await play(4, { fixed: "nowhere" });
  assert.ok(r.rec.presented > 0, `nothing reached the screen in 4 s (${r.rec.cleared} cleared pictures)`);
  assert.ok(r.presentedAt < 1, `the first picture came at ${r.presentedAt?.toFixed(2)} s`);
  assert.equal(r.world, "spectrum", `the fallback world is ${r.world}`);
});

test("05: a chunk that failed is retried on a bounded backoff, and its world comes back", async () => {
  const calls = [];
  let fails = 2;
  const load = (id) => {
    calls.push(id);
    if (id === "aurora" && fails > 0) {
      fails--;
      return Promise.reject(new Error("chunk fetch failed"));
    }
    return loadWorld(id);
  };
  const r = await play(30, { fixed: "aurora", loadWorld: load });
  const auroraCalls = calls.filter((c) => c === "aurora").length;
  assert.ok(auroraCalls >= 3, `aurora was asked for ${auroraCalls} times: never retried`);
  assert.ok(auroraCalls <= 4, `aurora was asked for ${auroraCalls} times in 30 s: a storm`);
  assert.equal(r.world, "aurora", `the retried world never came back (on screen: ${r.world})`);
  // The screen was never blank once the first picture was up.
  const firstUp = r.log.findIndex((e) => e.presented > 0);
  assert.ok(firstUp >= 0 && r.log[firstUp].t < 1, "the fallback never drew");
  for (let i = firstUp + 1; i < r.log.length; i++)
    assert.ok(r.log[i].presented > r.log[i - 1].presented, `blank picture at ${r.log[i].t.toFixed(2)} s`);
});

test("05: nothing can load → the scene says so, and keeps asking only on the backoff", async () => {
  const calls = [];
  const load = (id) => {
    calls.push(id);
    return Promise.reject(new Error("offline"));
  };
  const r = await play(125, { fixed: "pulse", loadWorld: load });
  assert.equal(r.unavailable, true, "a scene that can draw nothing does not say so");
  assert.equal(r.rec.presented, 0);
  const per = {};
  for (const c of calls) per[c] = (per[c] || 0) + 1;
  // 2, 4, 8, 16, 32, 60 s: attempts at 0, 2, 6, 14, 30, 62, 122 → 7 in 125 s.
  for (const [id, n] of Object.entries(per)) assert.ok(n <= 7, `${id} was asked for ${n} times in 125 s`);
  assert.ok(calls.length <= 3 * 7, `${calls.length} chunk requests in 125 s`);
});

test("04: eco on → off → on keeps the live scene alive, at the right grade", () => {
  let simT = 0;
  const sizes = [];
  const scene = createGLScene({ preset: tierPreset("high"), fixed: "spectrum", now: () => simT, core });
  const renderer = fakeRenderer();
  renderer.setSize = (...a) => sizes.push(a);
  scene.attach(renderer);
  scene.resize(400, 300, tierPreset("high"), createGeometry().out, 1);
  for (const eco of [true, false, true, false, true]) {
    assert.doesNotThrow(() => scene.setOptions({ eco }), `eco ${eco} threw`);
    // The mip chain the renderer is sized with is the grade's own: none in
    // eco (no post pass), the tier's otherwise.
    const bloom = sizes.at(-1)[3];
    assert.equal(bloom, eco ? 0 : tierPreset("high").gl.bloom, `eco ${eco}: ${bloom} bloom levels`);
  }
  scene.dispose();
});

test("07: a cover that fails to load clears the last one, and is fetched again next time", () => {
  const made = [];
  globalThis.Image = class {
    set src(v) {
      this._src = v;
      made.push(this);
    }
    get src() {
      return this._src;
    }
  };
  try {
    const scene = createGLScene({ preset: tierPreset("high"), fixed: "spectrum", now: () => 0, core });
    const renderer = fakeRenderer();
    const uploads = [];
    renderer.setCover = (img) => uploads.push(img ? img.src : null);
    scene.attach(renderer);
    scene.setCover("http://x/a.jpg");
    made.at(-1).onload();
    assert.deepEqual(uploads, ["http://x/a.jpg"]);
    scene.setCover("http://x/b.jpg");
    made.at(-1).onerror();
    assert.equal(uploads.at(-1), null, `track B shows ${uploads.at(-1)} (the previous sleeve)`);
    // The link is back: the same URL is asked for again, and lands.
    const before = made.length;
    scene.setCover("http://x/b.jpg");
    assert.equal(made.length, before + 1, "the failed cover was never fetched again");
    made.at(-1).onload();
    assert.equal(uploads.at(-1), "http://x/b.jpg");
    // No artwork at all: the texture goes back to the placeholder too.
    scene.setCover("");
    assert.equal(uploads.at(-1), null, "a track with no cover kept the last sleeve");
    scene.dispose();
  } finally {
    delete globalThis.Image;
  }
});
