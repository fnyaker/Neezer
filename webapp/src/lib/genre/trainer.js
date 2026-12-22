// Main-thread side of the training worker.
//
// One worker, created on demand and kept for the session: spinning one up costs
// a module graph and a WebAssembly compile, and the studio trains repeatedly
// (that is the whole workflow — tag a few more, retrain, look at the numbers).

import { createWorkerJobs } from "../workerjobs.js";

const jobs = createWorkerJobs(() => new Worker(new URL("./worker.js", import.meta.url), { type: "module" }), {
  read: (msg) =>
    msg.type === "progress"
      ? { progress: [msg.stage, msg.pct] }
      : msg.type === "done"
        ? { value: msg.head }
        : msg.type === "error"
          ? { error: msg.message }
          : null,
  lost: "training worker failed",
});

/**
 * Train a head off the main thread.
 *
 * @param {{X: Float32Array, y: Int32Array, n: number, d: number, labels: string[],
 *          groups?: Int32Array}} data  `groups`: an artist id per row, for folds
 *          that hold out whole artists (`options.grouped`)
 * @param {"linear"|"deep"} mode
 */
export function train(data, mode = "linear", onProgress = null, options = {}) {
  // The caller's arrays are transferred, so they are detached here afterwards —
  // the studio rebuilds its matrix per run, which is cheap next to training.
  const X = data.X.buffer;
  const y = data.y.buffer;
  const groups = data.groups ? data.groups.buffer : null;
  return jobs.run(
    { type: "train", mode, X, y, groups, n: data.n, dim: data.d, labels: data.labels, options },
    groups ? [X, y, groups] : [X, y],
    onProgress
  );
}

/** Drop the worker (the studio does this when its page unmounts). */
export const release = () => jobs.release();
