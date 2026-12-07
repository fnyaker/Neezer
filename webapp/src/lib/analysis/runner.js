// The client's analysis run: ask the server what is left (`/api/analysis/todo`), and for each
// track download the original FLAC in blocks, decode it AT ITS OWN RATE (ffmpeg measures the
// source), measure it with the Rust core and send the numbers back (`/measures`). The server
// decides the style. Every track's result is stored the moment it is sent, so a run cut off
// anywhere resumes on the next `todo` with exactly what has not been sent; a failure names its
// cause per track (never just a count).

import { writable } from "svelte/store";
import { fetchBlocks } from "./download.js";

export const FAILURES_MAX = 40;
// A failure that is not the track's — the measuring thread that cannot start on this browser,
// an extractor that does not load — fails the same way for every track, after its whole FLAC was
// downloaded (and the model again). The SAME cause this many times in a row, with no success in
// between, ends that part of the work: the run for the measures (every track needs them), the
// vectors alone for the extractor (the measures go on).
export const SAME_MEASURE_FAILURES = 5;
export const SAME_EMBED_FAILURES = 3;

export const clientJob = writable({
  running: false, done: 0, failed: 0, skipped: 0, total: 0, current: [], failures: [], error: null,
  stopped: false,
});

class VersionError extends Error {}
class CannotMeasure extends Error {}

/**
 * @param deps { api, decode(bytes, rate, channels) -> {channels, mono44}, measure(...) -> {spectral, tempo},
 *               fetchBlocks, lanes }
 */
export function createRunner(deps) {
  const lanes = Math.max(1, deps.lanes || 1);
  const download = deps.fetchBlocks || fetchBlocks;
  let ctl = null;
  const state = { paused: false, running: false, done: 0, failed: 0, skipped: 0, total: 0, current: [], failures: [], error: null, stopped: false };
  const publish = () => clientJob.set({ ...state, current: [...state.current], failures: [...state.failures] });
  // The last cause of each kind and how many times it came in a row; `embedOff` is the cause the
  // extractor was given up on for this run.
  const same = { measure: { reason: null, n: 0 }, embed: { reason: null, n: 0 } };
  let embedOff = null;
  const repeated = (kind, reason) => {
    const k = same[kind];
    k.n = reason !== null && k.reason === reason ? k.n + 1 : reason === null ? 0 : 1;
    k.reason = reason;
    return k.n;
  };

  async function one(t, todo, signal) {
    const label = t.title || t.id;
    state.current.push(label);
    publish();
    // What this track lacks: the measures, the vector, or both (a model change redoes only the vector).
    const need = t.need || { measure: true, embed: false };
    const embedder = need.embed && todo.extractor && deps.embed ? deps.embed : null;
    try {
      // Only the vector was missing and the extractor is out for this run: nothing to download.
      if (embedder && embedOff && !need.measure) throw new Error(`empreinte : ${embedOff}`);
      const bytes = await download(t.url, { signal });
      let measures = null;
      if (need.measure) {
        const decoded = await deps.decode(bytes, t.rate, t.channels);
        const caps = { spectral: todo.spectral_seconds, tempo: todo.tempo_seconds };
        try {
          measures = await deps.measure({ channels: decoded.channels, rate: t.rate, mono44: decoded.mono44, caps });
          repeated("measure", null);
        } catch (e) {
          if (e?.name === "AbortError") throw e;
          const reason = String(e?.message || e);
          if (repeated("measure", reason) >= SAME_MEASURE_FAILURES) {
            state.failed++;
            if (state.failures.length < FAILURES_MAX) state.failures.push({ id: t.id, track: label, reason });
            throw new CannotMeasure(reason);
          }
          throw e;
        }
      }
      // The vector is tried after the measures so a failed network never loses them.
      let vector = null;
      let vectorError = null;
      if (embedder && embedOff) vectorError = embedOff;
      else if (embedder) {
        try {
          vector = await embedder(bytes, todo.extractor);
          repeated("embed", null);
        } catch (e) {
          if (e?.name === "AbortError") throw e;
          vectorError = String(e?.message || e);
          if (repeated("embed", vectorError) >= SAME_EMBED_FAILURES) embedOff = vectorError;
        }
      }
      if (measures) {
        await deps.api.analysisMeasures(t.id, {
          version: todo.version, ...measures, ...(vector ? { embedding: vector } : {}),
        });
      } else if (vector) {
        await deps.api.analysisEmbedding(t.id, vector);
      }
      if (vectorError) throw new Error(`empreinte : ${vectorError}`);
      if (!measures && !vector) throw new Error("rien à faire pour ce titre (pas d'extracteur ici)");
      state.done++;
    } catch (e) {
      if (e instanceof VersionError || e?.status === 409) throw new VersionError(e.message || "version");
      if (e?.name === "AbortError" || e instanceof CannotMeasure) throw e;
      state.failed++;
      if (state.failures.length < FAILURES_MAX) state.failures.push({ id: t.id, track: label, reason: String(e?.message || e) });
    } finally {
      state.current = state.current.filter((x) => x !== label);
      publish();
    }
  }

  // What the person does comes first (CLAUDE.md, rule 1): while this computer plays music the run waits
  // between tracks, and says so, instead of competing with the playback for the CPU.
  async function yieldToUser(signal) {
    if (!deps.busy || !deps.busy()) return;
    state.paused = true;
    publish();
    while (deps.busy()) {
      signal.throwIfAborted();
      await new Promise((r) => setTimeout(r, deps.busyPoll ?? 2000));
    }
    state.paused = false;
    publish();
  }

  async function run() {
    if (state.running) return;
    Object.assign(state, { paused: false, running: true, done: 0, failed: 0, skipped: 0, total: 0, current: [], failures: [], error: null, stopped: false });
    ctl = new AbortController();
    same.measure = { reason: null, n: 0 };
    same.embed = { reason: null, n: 0 };
    embedOff = null;
    publish();
    let after = null;
    try {
      const plan = await deps.api.analysisPlan().catch(() => null);
      state.total = plan ? (plan.unmeasured || 0) + (plan.stale_measure || 0) : 0;
      for (;;) {
        ctl.signal.throwIfAborted();
        const todo = await deps.api.analysisTodo(after, !!deps.embed);
        const list = todo.tracks || [];
        // `lanes` tracks at a time, each on its own decode and measure
        const queue = [...list];
        await Promise.all(
          Array.from({ length: Math.min(lanes, queue.length) }, async () => {
            while (queue.length) {
              ctl.signal.throwIfAborted();
              await yieldToUser(ctl.signal);
              await one(queue.shift(), todo, ctl.signal);
            }
          })
        );
        if (!todo.next) break;
        after = todo.next;
      }
    } catch (e) {
      if (e?.name === "AbortError") state.stopped = true;
      else if (e instanceof VersionError) state.error = `Ce navigateur ne mesure pas comme le serveur (${e.message}) : rechargez la page.`;
      else if (e instanceof CannotMeasure) state.error = `Mesure impossible sur ce navigateur, arrêt après ${SAME_MEASURE_FAILURES} échecs identiques : ${e.message}`;
      else state.error = String(e?.message || e);
    } finally {
      state.running = false;
      state.current = [];
      ctl = null;
      publish();
    }
  }

  return { run, stop: () => ctl?.abort(), state: () => ({ ...state }) };
}
