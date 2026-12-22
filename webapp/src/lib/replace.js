// Replacing and auditioning stand-ins for dead tracks.
//
// Shared by the replacement sheet and the library's "Indisponibles" list, whose
// rows offer the safest matches inline: ONE audition element for both (a chip
// previewed in the list stops when the sheet starts another), and one commit
// path, so a swap made in one click is reported exactly like one made from the
// sheet.
import { get, writable } from "svelte/store";
import { api, failureCause } from "./api.js";
import {
  toasts,
  clearUnavailable,
  unavailableChanged,
  quality,
  normalization,
} from "./stores.js";
import { invalidatePlaylists, loadFavorites } from "./actions.js";
import { trackKey, trackRef } from "./trackkey.js";
import { pollJob as followJob } from "./jobpoll.js";

// -- preview -----------------------------------------------------------------
// Same pipeline as the player: the /api/stream URL at the quality you listen
// at, and the same loudness normalization, so what you audition is what you
// will get. Deliberately its OWN element — auditioning a replacement must not
// hijack (or be hijacked by) whatever is playing.

/** The trackKey being auditioned, or null. */
export const previewing = writable(null);
let previewEl = null;

export function stopPreview() {
  if (previewEl) {
    try {
      previewEl.pause();
      previewEl.removeAttribute("src");
      previewEl.load();
    } catch {
      /* ignore */
    }
  }
  previewEl = null;
  previewing.set(null);
}

export function togglePreview(track) {
  if (get(previewing) === trackKey(track)) {
    stopPreview();
    return;
  }
  stopPreview();
  const el = new Audio();
  el.src = api.streamUrl(trackRef(track), get(quality));
  el.preload = "auto";
  // Match the player's static normalization so a candidate doesn't merely
  // sound louder than the rest of your library and win on that.
  el.volume = 1;
  if (get(normalization) !== "off" && typeof track.gain === "number")
    el.volume = Math.max(0, Math.min(1, Math.pow(10, track.gain / 20)));
  const fail = () => {
    if (previewEl !== el) return;
    toasts.push("Lecture impossible pour ce titre", "error");
    stopPreview();
  };
  el.addEventListener("ended", () => previewEl === el && stopPreview());
  el.addEventListener("error", fail);
  el.play().catch(fail);
  previewEl = el;
  previewing.set(trackKey(track));
}

// -- committing --------------------------------------------------------------

/** Swap `target` for `candidate` everywhere. Resolves true once accepted. */
export async function applyReplacement(target, candidate) {
  if (get(previewing) === trackKey(candidate)) stopPreview();
  try {
    const r = await api.replaceTrack(trackRef(target), trackRef(candidate));
    // The dead track is gone from your library, so drop its badge; the
    // stand-in is playable, so make sure it doesn't inherit one.
    clearUnavailable(trackKey(target));
    invalidatePlaylists();
    loadFavorites(true);
    toasts.push(
      candidate.title === target.title && candidate.album?.title
        ? `« ${target.title} » remplacé par la version de « ${candidate.album.title} »`
        : `« ${candidate.title} » remplace « ${target.title} »`
    );
    if (r?.job) watchJob(r.job);
    return true;
  } catch (e) {
    toasts.push(`« ${target.title} » n'a pas pu être remplacé : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    return false;
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/**
 * Follow a replace/delete job until it ends (lib/jobpoll.js: a read that lands
 * late is dropped, a failed read is retried with a doubling delay). Resolves
 *   { status }          the job ended (`status.ok` says how);
 *   { status, timeout } `max` reads saw it still running;
 *   { lost }            it cannot be followed any more: the server no longer
 *                       knows the job (404 — it restarted), the session ended,
 *                       or `maxFailures` reads in a row failed.
 * One failed read is never the end: on a phone link one request in a hundred
 * simply does not come back (audit webcomp06-07).
 */
export function followJobToEnd(
  job,
  onProgress,
  {
    read = (j) => api.replaceStatus(j),
    every = 1000,
    max = Infinity,
    maxFailures = Infinity,
    maxDelay = 15000,
    setTimer,
    clearTimer,
  } = {}
) {
  return new Promise((resolve) => {
    let reads = 0;
    const timers = {};
    if (setTimer) timers.setTimer = setTimer;
    if (clearTimer) timers.clearTimer = clearTimer;
    const f = followJob({
      read: () => read(job),
      every,
      maxDelay,
      ...timers,
      onData: (s) => {
        reads += 1;
        if (!s || !s.running) {
          resolve({ status: s || null });
          return false;
        }
        onProgress?.(s, null);
        if (reads >= max) {
          resolve({ status: s, timeout: true });
          return false;
        }
        return true;
      },
      onError: (err, failures) => {
        const final = err && (err.status === 404 || err.status === 401 || err.status === 403);
        if (final || failures >= maxFailures) {
          resolve({ lost: err || { status: 0 } });
          return false;
        }
        onProgress?.(null, err);
        return true;
      },
    });
    f.later(every);
  });
}

/** Poll a replace/delete job until it ends; resolves its final status (or null). */
export async function pollJob(job, onProgress, { every = 1000, max = 600, maxFailures = 6 } = {}) {
  const r = await followJobToEnd(job, (s) => s && onProgress?.(s), { every, max, maxFailures });
  return r.status && !r.timeout ? r.status : null;
}

// Why a request of the bulk deletion failed, for the person (rule 2: the
// cause, never a count alone).
function deletionCause(err) {
  if (!err || err.status === 0) return "le serveur ne répond pas (réseau)";
  if (err.status === 401) return "session expirée : reconnectez-vous";
  if (err.status === 403) return "accès refusé";
  if (err.status === 404) return "le serveur a perdu la suppression en cours (redémarrage ?)";
  if (err.status === 409) return "une autre suppression est déjà en cours";
  if (err.status === 429) return "le serveur est occupé par d'autres suppressions";
  if (err.status >= 500) return `erreur du serveur (HTTP ${err.status})`;
  return err.message || `HTTP ${err.status}`;
}

/**
 * Delete `ids` in chunks of `chunk` (the server's cap per request), ONE job at
 * a time: the server runs one deletion per person and answers 409 to a second,
 * so the next chunk is sent only once the previous job has really ended — a
 * lost status read is retried, never taken for its end. A 409 that names the
 * job still running (another tab, or our own POST whose answer was lost) is
 * followed to its end and this chunk sent once more; a 429 waits once.
 * Resolves { deleted: [id], kept: [{id, reason}], failed: [{id, cause}] }.
 */
export async function deleteInChunks(
  ids,
  {
    chunk = 200,
    deleteTracks = (part) => api.deleteTracks(part),
    readStatus = (job) => api.replaceStatus(job),
    onProgress,
    wait = (seconds) => sleep(seconds * 1000),
    every = 700,
    setTimer,
    clearTimer,
  } = {}
) {
  const deleted = [];
  const kept = [];
  const failed = [];
  const follow = (job, base) =>
    followJobToEnd(
      job,
      (s, err) => onProgress?.(s ? { done: base + (s.done || 0), total: ids.length } : { stalled: err }),
      { read: readStatus, every, setTimer, clearTimer }
    );

  for (let i = 0; i < ids.length; i += chunk) {
    const part = ids.slice(i, i + chunk);
    const want = new Set(part);
    const settle = (s) => {
      for (const id of s.deleted || []) if (want.delete(id)) deleted.push(id);
      for (const k of s.kept || []) if (want.delete(k.id)) kept.push(k);
      for (const id of s.missing || []) if (want.delete(id)) failed.push({ id, cause: "introuvable sur le serveur" });
    };
    let started = null;
    let waitedFor409 = false;
    let waitedFor429 = false;
    let refusal = null;
    while (!started) {
      try {
        started = await deleteTracks([...want]);
      } catch (err) {
        if (err && err.status === 409 && err.body?.job && !waitedFor409) {
          waitedFor409 = true;
          const prev = await follow(err.body.job, i);
          // It may have been THIS chunk (a POST whose answer was lost): what
          // it settled is not sent again.
          if (prev.status) settle(prev.status);
          if (!want.size) break;
          continue;
        }
        if (err && err.status === 429 && !waitedFor429) {
          waitedFor429 = true;
          await wait(Number(err.retryIn) > 0 ? Number(err.retryIn) : 10);
          continue;
        }
        refusal = err || { status: 0 };
        break;
      }
    }
    if (started?.job) {
      const end = await follow(started.job, i);
      if (end.status) {
        settle(end.status);
        if (!end.status.ok && want.size) {
          const why = end.status.error ? `erreur du serveur : ${end.status.error}` : "erreur du serveur";
          for (const id of want) failed.push({ id, cause: why });
          want.clear();
        }
      } else refusal = end.lost;
    } else if (started && !started.job && want.size) {
      refusal = { status: 500, message: "réponse sans suivi" };
    }
    if (want.size) {
      const cause = deletionCause(refusal);
      for (const id of want) failed.push({ id, cause });
    }
    onProgress?.({ done: Math.min(ids.length, i + part.length), total: ids.length });
  }
  return { deleted, kept, failed };
}

// The rewrite runs server-side; poll just long enough to report the outcome.
export async function watchJob(job, failure = "Le remplacement a échoué côté serveur") {
  const s = await pollJob(job, null, { max: 40 });
  if (!s) return;
  if (s.ok) {
    // Only NOW is the database actually in its new state — the swap runs in
    // a worker thread. Anything showing the unavailable list re-reads it.
    unavailableChanged();
    const bits = [];
    if (s.playlists) bits.push(`${s.playlists} playlist${s.playlists > 1 ? "s" : ""}`);
    if (s.favorites) bits.push("favoris");
    if (bits.length) toasts.push("Mis à jour dans " + bits.join(" et "));
    invalidatePlaylists();
  } else {
    toasts.push(failure, "error");
  }
}
