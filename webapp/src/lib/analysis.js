// The server's verdict on a track: its tempo and its style.
//
// Both are properties of the whole piece (see neezer/deezer/analysis.py), so
// they are measured once on the server and simply read here. What that buys is
// not a marginal accuracy gain — it is that the animation is RIGHT FROM THE
// FIRST BAR. A live detector has to hear several seconds before it can say
// anything, and those seconds are the intro, which is the least representative
// part of the track. With a served BPM the beat tracker starts locked and only
// has to find the phase.
//
// Sometimes the answer does not exist YET. When the server has a way to reach
// one — a trained genre head, or the extractor plus a head on top of it — it
// measures the track in the background and tells us which ids to come back for
// (`pending`). Those ids are polled here for a while, and the moment a verdict
// lands it is written to the same cache as any other, so the player swaps to
// the served genre mid-track instead of carrying its live guess to the end.
// This is what makes the tag button pay off immediately: labelling a track
// gives it a verdict with no measurement at all.
//
// The FIRST play is the one a measurement cannot help: the verdict is measured
// from the archived file, and that play is what archives it. So the server
// answers with Deezer's published tempo in the meantime, flagged `provisional`
// (neezer/deezer/analysis.py#tempo_hints). It is used at once — the tracker
// starts on it — and it is not the last word: the measured verdict follows the
// archive, usually inside the first minute. A provisional id therefore stays
// on the poll until the real one lands or the polls run out, and a later play
// asks again, at most every REASK_MS.
//
// A track nobody has measured, and nobody can measure, simply has no entry —
// and then it has no genre: the player runs no classifier of its own any more
// (audio/engine.js), so the server's answer is the only one there is. Local
// files are asked about exactly like Deezer tracks: by their row's UUID.

import { api } from "./api.js";
import { migrateKey } from "./trackkey.js";
import { refreshTree } from "./genretree.js";

const KEY = "audio.analysis";
const MAX = 500; // a few tens of KB; the LRU drops the oldest half
const mem = new Map(); // id -> verdict | null (null = asked, nothing there)
// When each verdict was last heard from the server. A verdict kept on the
// device used to be kept for good; now it is asked again after VERDICT_TTL, and
// dropped at once when the server's GENERATION moves (a new genre head
// re-applied to the whole library, neezer/webui/genre.py#start_relabel).
const stamps = new Map(); // id -> ms
const VERDICT_TTL = 24 * 3600 * 1000;
// A MISS is kept for much less: "nothing yet" is exactly what a tag, an
// upload's analysis or a trained head turns into an answer, and a day of
// remembering it was a day of the player ignoring a genre the server had.
const MISS_TTL = 5 * 60 * 1000;
let generation = null;
// When the server last told us its generation. Every answer carries it, but an
// answer only comes when something is ASKED — and a queue whose verdicts are
// all on the device asks nothing, so a tag set elsewhere never reached it. So
// when this is older than REVALIDATE_MS, a track change asks for the
// generation alone — one empty request, the tracks re-asked only if it moved.
let heardAt = 0;
const REVALIDATE_MS = 30 * 1000;
let genCheck = null;
const pending = new Set();
let dirty = false;
let flushTimer = null;

// A track the server has put on ITS queue is worth a few more questions: the
// measurement is one ffmpeg pass plus one model run, so seconds, not minutes.
// Polled on a widening interval and then given up on — a server that is busy,
// or that died mid-job, must not keep a player asking forever.
const POLL_DELAYS = [1500, 3000, 6000, 12000, 25000];
const awaiting = new Map(); // id -> attempt count
const REASK_MS = 10 * 60 * 1000;
const reasked = new Map(); // id -> when a provisional verdict was last re-asked
let pollTimer = null;
const listeners = new Set();

function load() {
  try {
    const raw = JSON.parse(localStorage.getItem(KEY) || "null");
    if (raw && typeof raw === "object") {
      // {g, v, t}; a cache written before the generation existed is a plain
      // id -> verdict map, read as stamped long ago (so asked again soon).
      const framed = raw.v && typeof raw.v === "object";
      const verdicts = framed ? raw.v : raw;
      const times = (framed && raw.t) || {};
      for (const [raw, v] of Object.entries(verdicts)) {
        // Kept under a Deezer id by an older build: the same track's UUID now.
        const id = migrateKey(raw);
        mem.set(id, v);
        stamps.set(id, +times[raw] || 0);
      }
      if (framed && Number.isFinite(raw.g)) generation = raw.g;
    }
  } catch {
    /* a corrupt cache is just an empty one */
  }
}
load();

function flush() {
  flushTimer = null;
  if (!dirty) return;
  dirty = false;
  try {
    if (mem.size > MAX) {
      const drop = mem.size - Math.floor(MAX / 2);
      let i = 0;
      for (const k of mem.keys()) {
        if (i++ >= drop) break;
        mem.delete(k);
      }
    }
    const v = {};
    const t = {};
    for (const [k, val] of mem)
      if (val) {
        v[k] = val;
        t[k] = stamps.get(k) || 0;
      }
    localStorage.setItem(KEY, JSON.stringify({ g: generation, v, t }));
  } catch {
    /* quota or private mode: the in-memory cache still works this session */
  }
}
function schedule() {
  dirty = true;
  if (flushTimer === null) flushTimer = setTimeout(flush, 5000);
}

/** The verdict for a track, or null when we do not have one. */
export function knownAnalysis(id) {
  return (id && mem.get(migrateKey(id))) || null;
}

/**
 * Subscribe to verdicts that arrive LATE. Returns an unsubscribe function.
 *
 * The engine seeds a verdict once, at the track change. A verdict that lands
 * afterwards — because the server had to measure it first — would otherwise be
 * missed until the NEXT play, which is exactly the case the tag button and the
 * background analysis create. Listeners are what let the player adopt it now.
 */
export function onAnalysis(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

function announce(id, verdict) {
  for (const fn of listeners) {
    try {
      fn(id, verdict);
    } catch {
      /* a broken listener must not stop the others */
    }
  }
}

/**
 * The server's verdict generation, from any answer that carries it. When it
 * moves, every verdict kept here was decided under a head that is gone: drop
 * them all (the answer in hand is stored right after this).
 */
function noteGeneration(g) {
  if (!Number.isFinite(g)) return;
  heardAt = Date.now();
  if (generation !== null && g !== generation) {
    mem.clear();
    stamps.clear();
    // The genre tree may be what moved: take the server's copy (an unchanged
    // one is a 304), so a genre without a picture of its own finds its shelf.
    refreshTree();
  }
  if (g !== generation) {
    generation = g;
    schedule();
  }
}

const fresh = (id) =>
  Date.now() - (stamps.get(id) || 0) < (mem.get(id) ? VERDICT_TTL : MISS_TTL);

function store(id, verdict) {
  const had = mem.get(id) || null;
  mem.set(id, verdict || null);
  stamps.set(id, Date.now());
  // The re-ask clock runs from the last time the server could only offer the
  // published tempo: asking again sooner would get the same answer.
  if (provisional(verdict)) reasked.set(id, Date.now());
  schedule();
  // A miss is not an event: it is the absence of one, and it is remembered so
  // the same track is not re-asked on every play.
  if (verdict && JSON.stringify(had) !== JSON.stringify(verdict))
    announce(id, verdict);
}

const provisional = (v) => !!(v && v.provisional);

// A track the server can answer for, named by its UUID — the row's id, for
// every kind of track (a Deezer one, an upload, a scanned library file, a
// YouTube fallback). A Deezer id is turned into the UUID its row has.
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export function verdictId(raw) {
  const id = raw == null ? "" : migrateKey(raw);
  return UUID_RE.test(id) ? id : null;
}

/** Come back for these in a moment; the server has them on its queue. */
function watch(ids) {
  let grew = false;
  for (const id of ids || []) {
    const key = String(id);
    const have = mem.get(key);
    if (have && !provisional(have)) continue;
    if (!awaiting.has(key)) {
      awaiting.set(key, 0);
      grew = true;
    }
  }
  if (grew) armPoll();
}

function armPoll() {
  if (pollTimer !== null || !awaiting.size) return;
  pollTimer = setTimeout(pollDue, POLL_DELAYS[0]);
}

function pollDue() {
  pollTimer = null;
  const ids = [...awaiting.keys()];
  if (!ids.length) return;
  api
    .trackAnalyses(ids)
    .then((r) => {
      noteGeneration(r && r.gen);
      const got = (r && r.analyses) || {};
      // Back into `awaiting` only if the server still says it is working on it.
      const still = new Set((r && r.pending) || []);
      for (const id of ids) {
        const v = got[id];
        if (v && !provisional(v)) {
          store(id, v);
          awaiting.delete(id);
          continue;
        }
        // A provisional answer is used NOW and the real one still waited for:
        // it follows the archive, which the server cannot name as pending
        // until the file is on disk.
        if (v) store(id, v);
        const n = (awaiting.get(id) || 0) + 1;
        const interim = provisional(mem.get(id));
        if (n > POLL_DELAYS.length || (!interim && still.size && !still.has(id))) {
          // Either we have asked enough, or the server has stopped working on
          // it — an unmeasurable track, or a job that died. Leave the miss (or
          // the published tempo) in the cache and stop asking; the live
          // detector carries the rest.
          awaiting.delete(id);
          if (!interim) mem.set(id, null);
        } else {
          awaiting.set(id, n);
        }
      }
    })
    .catch(() => {
      // An outage is not a reason to hammer: a failed poll counts like an
      // unanswered one, so the delay widens and the asking ENDS (it used to
      // re-arm at 1.5 s for as long as the server was out — 400 POSTs in ten
      // minutes, measured). It is not a verdict either: nothing is recorded as
      // a miss, and the next play asks again.
      for (const id of ids) {
        if (!awaiting.has(id)) continue;
        const n = (awaiting.get(id) || 0) + 1;
        if (n > POLL_DELAYS.length) awaiting.delete(id);
        else awaiting.set(id, n);
      }
    })
    .finally(() => {
      schedule();
      if (awaiting.size) {
        let max = 0;
        for (const n of awaiting.values()) if (n > max) max = n;
        pollTimer = setTimeout(pollDue, POLL_DELAYS[Math.min(max, POLL_DELAYS.length - 1)]);
      }
    });
}

function reaskDue(id) {
  const now = Date.now();
  if (now - (reasked.get(id) || 0) < REASK_MS) return false;
  reasked.set(id, now);
  return true;
}

/**
 * Ask for a run of tracks in one call, skipping the ones already answered.
 * Fire-and-forget: answers land in the cache for `knownAnalysis` to find.
 */
export function primeAnalyses(ids) {
  const want = [];
  for (const raw of ids || []) {
    if (!raw) continue;
    const id = verdictId(raw);
    if (!id) continue;
    if (pending.has(id)) continue;
    if (mem.has(id) && fresh(id) && !(provisional(mem.get(id)) && reaskDue(id))) continue;
    want.push(id);
  }
  if (!want.length) {
    // Everything is on the device: ask only for the generation (an empty
    // list), at most every REVALIDATE_MS, and ask the tracks themselves again
    // only if it moved — a tag set elsewhere since.
    if (ids && ids.length && Date.now() - heardAt > REVALIDATE_MS && !genCheck) {
      heardAt = Date.now();
      const before = generation;
      genCheck = api
        .trackAnalyses([])
        .then((r) => {
          noteGeneration(r && r.gen);
          if (generation !== before) primeAnalyses(ids);
        })
        .catch(() => {})
        .finally(() => {
          genCheck = null;
        });
    }
    return;
  }
  for (const id of want) pending.add(id);
  api
    .trackAnalyses(want)
    .then((r) => {
      noteGeneration(r && r.gen);
      const got = (r && r.analyses) || {};
      for (const id of want) {
        // Remember a miss as well as a hit: a track that has not been measured
        // must not be re-asked on every play. A reload picks it up once the
        // server has caught up, which is the right cadence for something that
        // only changes when the archive does. A published tempo already in
        // hand is kept rather than forgotten when a re-ask comes back empty.
        // (Only a PROVISIONAL tempo is kept that way: a real verdict that is
        // gone — a tag removed — is gone.)
        const had = mem.get(id);
        store(id, got[id] || (provisional(had) ? had : null));
      }
      // ...unless the server has just started measuring it, in which case the
      // answer is a moment away and we should be there to catch it — and a
      // provisional answer is always followed by the measured one.
      watch([...((r && r.pending) || []), ...want.filter((id) => provisional(got[id]))]);
    })
    .catch(() => {
      for (const id of want) pending.delete(id);
    })
    .finally(() => {
      for (const id of want) pending.delete(id);
    });
}

/**
 * Record a verdict a caller obtained itself (the tag picker writes one), so the
 * player uses it at once instead of waiting for the next play to notice.
 */
export function putAnalysis(id, verdict) {
  if (!id) return;
  pending.delete(String(id));
  awaiting.delete(String(id));
  store(String(id), verdict || null);
}

if (typeof window !== "undefined") window.addEventListener("pagehide", flush);
