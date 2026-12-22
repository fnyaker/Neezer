// A Worker and the jobs waiting on it: one place for the measuring thread
// (analysis/client.js), the studio's measurers (genre/measure.js) and its
// trainer (genre/trainer.js).
//
// The rule they share: A WORKER THAT FAILED IS THROWN AWAY. One whose script
// never loaded (offline, a chunk gone after an update, a hostile CSP) fires
// `error` once and then swallows every message in silence, so a job posted to
// it afterwards waits for ever — its card stayed on « en cours » and
// « Arrêter » could do nothing. Every job in hand fails with the cause, and the
// next one starts a fresh Worker.

/**
 * @param create () -> Worker
 * @param read   (message) -> { value } | { error } | { progress } | null
 * @param lost   the cause given when the browser names none
 */
export function createWorkerJobs(create, { read, lost = "worker failed" }) {
  let worker = null;
  let seq = 0;
  const waiting = new Map(); // id -> { resolve, reject, onProgress }

  function drop(err) {
    const w = worker;
    worker = null;
    w?.terminate();
    const jobs = [...waiting.values()];
    waiting.clear();
    for (const job of jobs) job.reject(err);
  }

  function start() {
    const w = (worker = create());
    w.onmessage = (ev) => {
      const msg = ev.data || {};
      const job = waiting.get(msg.id);
      const said = job && read(msg);
      if (!said) return;
      if (said.progress) {
        job.onProgress?.(...said.progress);
        return;
      }
      waiting.delete(msg.id);
      if (said.error !== undefined) job.reject(new Error(said.error || lost));
      else job.resolve(said.value);
    };
    w.onerror = (ev) => {
      if (w === worker) drop(new Error(ev?.message || lost));
    };
  }

  return {
    /** Post one job; `message` gets its `id`. */
    run(message, transfer = [], onProgress = null) {
      return new Promise((resolve, reject) => {
        if (!worker) start();
        const id = ++seq;
        waiting.set(id, { resolve, reject, onProgress });
        try {
          worker.postMessage({ ...message, id }, transfer);
        } catch (e) {
          waiting.delete(id);
          reject(e);
        }
      });
    },
    busy: () => waiting.size > 0,
    /** Stop the thread; the jobs in hand end on `reason`. */
    release(reason = "cancelled") {
      drop(new Error(reason));
    },
  };
}
