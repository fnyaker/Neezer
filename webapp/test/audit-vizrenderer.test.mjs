// Audit (slice weblib04): the GL renderer's GPU timer (lib/viz/gl/renderer.js).
//
//   08  The frame's TIME_ELAPSED query opens in beginFrame() and closes in
//       present(). A frame whose post programs are still compiling (the first
//       frames of a scene, KHR_parallel_shader_compile) bails out of present()
//       with the query still open, and beginFrame() does not open another
//       while one is open — so the first sample spans every frame until the
//       post pass is ready. That one inflated sample seeds the governor's
//       average (gpuMs), which reads "overloaded" and drops the render scale
//       for no reason right when a world appears.
//
// No GPU here: a WebGL2 stand-in that answers every call, with a GPU clock
// that charges 4 ms to every frame a query spans.
import test from "node:test";
import assert from "node:assert/strict";
import { createRenderer } from "../src/lib/viz/gl/renderer.js";

const FRAME_MS = 4;

function fakeGL() {
  let frame = 0;
  let compiling = true;
  let open = null;
  const consts = new Map();
  const constOf = (name) => {
    if (!consts.has(name)) consts.set(name, 0x10000 + consts.size);
    return consts.get(name);
  };
  const timer = { TIME_ELAPSED_EXT: constOf("TIME_ELAPSED_EXT"), GPU_DISJOINT_EXT: constOf("GPU_DISJOINT_EXT") };
  const parallel = { COMPLETION_STATUS_KHR: constOf("COMPLETION_STATUS_KHR") };
  const over = {
    getExtension: (n) =>
      n === "EXT_disjoint_timer_query_webgl2" ? timer
      : n === "KHR_parallel_shader_compile" ? parallel
      : n === "EXT_color_buffer_float" ? {}
      : null,
    getParameter: (p) => (p === timer.GPU_DISJOINT_EXT ? false : 4096),
    getProgramParameter: (_p, pname) => (pname === parallel.COMPLETION_STATUS_KHR ? !compiling : true),
    getShaderParameter: () => true,
    checkFramebufferStatus: () => constOf("FRAMEBUFFER_COMPLETE"),
    getUniformBlockIndex: () => 0,
    createQuery: () => ({ begin: -1, end: -1 }),
    beginQuery: (_t, q) => {
      q.begin = frame;
      open = q;
    },
    endQuery: () => {
      open.end = frame;
      open = null;
    },
    getQueryParameter: (q, pname) =>
      pname === constOf("QUERY_RESULT_AVAILABLE") ? true : (q.end - q.begin + 1) * FRAME_MS * 1e6,
  };
  const gl = new Proxy(
    {},
    {
      get(_t, prop) {
        if (prop in over) return over[prop];
        if (typeof prop === "string" && /^[A-Z0-9_]+$/.test(prop)) return constOf(prop);
        return () => ({});
      },
    }
  );
  return {
    gl,
    nextFrame() {
      frame++;
    },
    set compiling(v) {
      compiling = v;
    },
  };
}

test("08: frames whose post pass is still compiling do not inflate the GPU time", () => {
  const f = fakeGL();
  const canvas = { width: 0, height: 0, getContext: () => f.gl, addEventListener() {}, removeEventListener() {} };
  const r = createRenderer(canvas);
  assert.ok(r, "no renderer on the stand-in");
  r.setSize(640, 360, 1, 6);
  const music = new Float32Array(256);
  const spec = new Uint8Array(512);
  const look = { exposure: 1, bloom: 1, threshold: 0.7, knee: 0.5, ca: 0, grain: 0, saturation: 1, lift: 0, transparent: false, time: 0 };
  let bailed = 0;
  let firstReading = 0;
  // Half a second of frames while the post programs compile, then 40 frames.
  for (let i = 0; i < 70; i++) {
    f.nextFrame();
    f.compiling = i < 30;
    r.beginFrame(music, spec, null);
    if (!r.present(null, null, 1, 0, look)) bailed++;
    if (!firstReading && r.gpuMs > 0) firstReading = r.gpuMs;
  }
  // The governor's first look: what it would steer on once the timer reports.
  assert.ok(firstReading < FRAME_MS * 1.5, `the first GPU reading is ${firstReading.toFixed(1)} ms for ${FRAME_MS} ms frames`);
  assert.equal(bailed, 30, "the stand-in did not hold the post pass back");
  assert.ok(Math.abs(r.gpuMs - FRAME_MS) < 0.5, `gpuMs reads ${r.gpuMs.toFixed(2)} ms for ${FRAME_MS} ms frames`);
});
