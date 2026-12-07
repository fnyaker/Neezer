// The measuring thread: one wasm instance, one job at a time, so the page never runs the FFT
// nor the network. Jobs: "measure" (spectral, loudness, tempo) and "embed" (the extractor).
import { loadMeasureAt, measureTrack } from "./measure.js";
import { embedSamples, encodeVector, sessionKeeper } from "./embed.js";

let core = null;

// One network in memory, named by `model.key` (embed.js#modelKey): a replaced
// extractor has another key, so it is fetched instead of the old one being used.
const session = sessionKeeper(
  async (model) => {
    const ort = await import("onnxruntime-web/wasm");
    ort.env.wasm.wasmPaths = { wasm: model.wasm, mjs: model.mjs };
    ort.env.wasm.numThreads = 1; // one core: the machine stays the person's own
    ort.env.wasm.proxy = false;
    const { fetchBlocks } = await import("./download.js");
    const bytes = await fetchBlocks(model.url, { maxBytes: 1024 * 1024 * 1024 });
    const s = await ort.InferenceSession.create(bytes, { executionProviders: ["wasm"], graphOptimizationLevel: "all" });
    return { session: s, ort };
  },
  (held) => held.session.release?.()
);

self.onmessage = async (ev) => {
  const { id, wasm, kind, job } = ev.data;
  try {
    core ||= await loadMeasureAt(wasm);
    if (kind === "embed") {
      const n = await session(job.model);
      const vec = await embedSamples(core, n.session, n.ort, job.samples);
      self.postMessage({ id, out: { version: job.version, data: encodeVector(vec) } });
    } else {
      self.postMessage({ id, out: measureTrack(core, job) });
    }
  } catch (e) {
    self.postMessage({ id, error: String(e?.message || e) });
  }
};
