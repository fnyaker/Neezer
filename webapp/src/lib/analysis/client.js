// Wires the runner to the browser: a measuring Worker (decoded audio is transferred, never
// copied), the real decoder, the real API. One lane: the machine stays the person's own.
import wasmUrl from "../measure/measure.wasm?url";
// onnxruntime-web's own runtime, as a file the Worker fetches (a deep path: its package map hides it)
import ortWasmUrl from "../../../node_modules/onnxruntime-web/dist/ort-wasm-simd-threaded.wasm?url";
import ortMjsUrl from "../../../node_modules/onnxruntime-web/dist/ort-wasm-simd-threaded.mjs?url";
import { get } from "svelte/store";
import { api } from "../api.js";
import { playing } from "../stores.js";
import { createRunner } from "./runner.js";
import { decodeTrack, decodeMono16 } from "./decode.js";
import { modelKey } from "./embed.js";

let runner = null;

function workerJobs() {
  let worker = null;
  let seq = 0;
  // One pair of listeners for the Worker's life (a listener per job stayed attached for good: one
  // closure per track of the library); a Worker error fails every job still waiting.
  const waiting = new Map(); // id -> { resolve, reject }
  const start = () => {
    worker = new Worker(new URL("./worker.js", import.meta.url), { type: "module" });
    worker.addEventListener("message", (ev) => {
      const w = waiting.get(ev.data.id);
      if (!w) return;
      waiting.delete(ev.data.id);
      ev.data.error ? w.reject(new Error(ev.data.error)) : w.resolve(ev.data.out);
    });
    worker.addEventListener("error", (e) => {
      const err = new Error(e.message || "worker failed");
      for (const w of waiting.values()) w.reject(err);
      waiting.clear();
    });
  };
  return (kind, job, transfer) =>
    new Promise((resolve, reject) => {
      if (!worker) start();
      const id = ++seq;
      waiting.set(id, { resolve, reject });
      try {
        worker.postMessage({ id, kind, wasm: new URL(wasmUrl, location.href).href, job }, [...new Set(transfer)]);
      } catch (e) {
        waiting.delete(id);
        reject(e);
      }
    });
}

export function clientAnalysis() {
  if (runner) return runner;
  const send = workerJobs();
  runner = createRunner({
    api,
    decode: decodeTrack,
    measure: (job) => send("measure", job, [...job.channels.map((c) => c.buffer), job.mono44.buffer]),
    // The vector: the track as 16 kHz mono here (the browser decodes), the network in the Worker.
    embed: async (bytes, extractor) => {
      const samples = await decodeMono16(bytes);
      const model = {
        url: extractor.url,
        key: modelKey(extractor),
        wasm: new URL(ortWasmUrl, location.href).href,
        mjs: new URL(ortMjsUrl, location.href).href,
      };
      return send("embed", { samples, model, version: extractor.version }, [samples.buffer]);
    },
    lanes: 1,
    busy: () => get(playing),
  });
  return runner;
}
