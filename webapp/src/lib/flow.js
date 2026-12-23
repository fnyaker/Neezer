// The Flow, one title at a time.
//
// The server used to answer the Flow with forty titles, and what the person
// then did reached only the next forty. Now (design and sources:
// /mnt/project-files/algos/flow-personnalise.md, neezer/discover.py
// #flow_next) the queue holds the playing title and AT MOST the next one.
//
// The next one is chosen AS SOON AS a title starts, never late: a "suivant"
// must find it queued and its audio already preloaded (Player.svelte's
// prefetch follows the queue's next row), which a choice made PICK_AHEAD
// seconds before the end could not give — for most of every title nothing
// followed, and a skip waited on /flow/next, then on the first bytes
// (reported 2026-12-03: « le flow devrait toujours avoir le titre prochain
// chargé »). What the session says (heard, "plus / moins comme ça", the energy
// notch, the discovery level) re-chooses that queued next at once
// (feedbackChanged → replaceUpcoming), so steering is not lost by choosing
// early. Spotify's and YouTube Music's endless radios keep their next row
// filled the same way.
//
// Two cases keep the music going without waiting on the network:
//  - a "suivant" faster than the choice: a RESERVE title, asked with each
//    choice and held off the queue, plays at once (stores.js
//    #setQueueEndHook). With no reserve either, the player's own end-of-queue
//    continuation asks once (Player.svelte#continueAfterEnd → nextNow) — the
//    hook never asks beside it: two answers each moved the queue on, and one
//    tap skipped two titles (measured: T1 → T3 → T5).
//  - the choice fails: the reserve is queued instead.
//
// One request per title, a few hundred bytes.

import { derived, get, writable } from "svelte/store";
import { api, failureCause } from "./api.js";
import { player, setQueueEndHook, toasts, dislikedArtists, isArtistDisliked } from "./stores.js";
import { trackKey, trackRef } from "./trackkey.js";
import { discoveryLevel } from "./discovery.js";

// How many titles one choice asks: the next to queue, and a reserve.
const PICK_N = 2;
const KEY = "flow.session";
const HEARD_MAX = 40;
const PRESSES_MAX = 20;

// The energy notches, as the server names them (energy.py STEPS).
export const ENERGY_STEPS = [
  { name: "Libre", value: null },
  { name: "Très calme", value: 0.1 },
  { name: "Calme", value: 0.3 },
  { name: "Modéré", value: 0.5 },
  { name: "Énergique", value: 0.7 },
  { name: "Intense", value: 0.9 },
];
const NOTCHES = ENERGY_STEPS.slice(1).map((s) => s.value);

export function energyName(v) {
  if (v == null) return ENERGY_STEPS[0].name;
  let best = ENERGY_STEPS[1];
  for (const s of ENERGY_STEPS.slice(1)) if (Math.abs(s.value - v) < Math.abs(best.value - v)) best = s;
  return best.name;
}

// The notch the person starts from (kept by the server, a copy on the device
// paints it at once).
function readNotch() {
  try {
    const raw = localStorage.getItem("flow.energy");
    if (raw === null || raw === "null") return null;
    const v = parseFloat(raw);
    return Number.isFinite(v) ? v : null;
  } catch {
    return null;
  }
}
export const startEnergy = writable(readNotch());

// The style the Flow starts around (genre names; [] = the whole taste). Kept on the
// device: it is a mood of the moment, not a setting of the account.
function readStyles() {
  try {
    const v = JSON.parse(localStorage.getItem("flow.styles") || "[]");
    return Array.isArray(v) ? v.filter((x) => typeof x === "string").slice(0, STYLES_MAX) : [];
  } catch {
    return [];
  }
}
export const STYLES_MAX = 6;
export const startStyles = writable(readStyles());
export function setStartStyles(list) {
  const v = (list || []).slice(0, STYLES_MAX);
  startStyles.set(v);
  try {
    localStorage.setItem("flow.styles", JSON.stringify(v));
  } catch {
    /* a convenience */
  }
}

// How far the Flow strays, in SIX notches over the same discovery level the
// home's slider writes (lib/discovery.js, 0…1). The server takes one number;
// six stops are what a thumb can hit without reading a scale (M3's segmented
// choice, YouTube Music's Familiar→Discover radio setting). The two ends are
// Explorer's words — "Prudent" and "Large" — so both screens describe the same
// breadth the same way.
export const DIVERSITY_STEPS = [
  { name: "Prudent", value: 0 },
  { name: "Proche", value: 0.2 },
  { name: "Voisin", value: 0.4 },
  { name: "Exploration", value: 0.6 },
  { name: "Aventure", value: 0.8 },
  { name: "Large", value: 1 },
];

// The notch a level falls on: the NEAREST stop, ties upward — the same rule a
// slider's own value reads back with. A value from an older build (0.35, say)
// lands on "Voisin", not on a notch that does not exist.
export function diversityIndex(level) {
  const v = Number.isFinite(Number(level)) ? Math.min(1, Math.max(0, Number(level))) : 0;
  let best = 0;
  for (let i = 1; i < DIVERSITY_STEPS.length; i++) {
    if (Math.abs(DIVERSITY_STEPS[i].value - v) <= Math.abs(DIVERSITY_STEPS[best].value - v)) best = i;
  }
  return best;
}

export function diversityStep(level) {
  return DIVERSITY_STEPS[diversityIndex(level)];
}

// "Techno, House +1 · Voisin": what the Flow will aim at, in the width of a
// chip. Two names at most — a summary that must be read is not a summary — and
// never the word "genres" when there are none: "Tous les styles" says it.
export function flowAimSummary(styles = [], level = 0) {
  const names = (styles || []).filter((s) => typeof s === "string" && s).slice(0, STYLES_MAX);
  const label =
    !names.length
      ? "Tous les styles"
      : names.length <= 2
        ? names.join(", ")
        : `${names.slice(0, 2).join(", ")} +${names.length - 2}`;
  return `${label} · ${diversityStep(level).name}`;
}

// The same aim for a button that is only ~150 px wide on a narrow player
// column: past two genres the NAMES are what gives way, not the breadth — the
// word a person needs to recognise their own setting ("Voisin") must survive
// the ellipsis. The full list is in the panel, one tap away.
export function flowAimShort(styles = [], level = 0) {
  const names = (styles || []).filter((s) => typeof s === "string" && s).slice(0, STYLES_MAX);
  const label =
    !names.length
      ? "Tous les styles"
      : names.length <= 2
        ? names.join(", ")
        : `${names.length} genres`;
  return `${label} · ${diversityStep(level).name}`;
}

let energyChosen = false; // same rule as discovery.js `chosen`
export function setStartEnergy(v) {
  energyChosen = true;
  startEnergy.set(v);
  try {
    localStorage.setItem("flow.energy", String(v));
  } catch {
    /* a convenience */
  }
  api.setFlowEnergy(v).catch(() => {});
}

export function adoptPrefs(prefs) {
  if (energyChosen || !prefs || !("energy" in prefs)) return;
  startEnergy.set(prefs.energy ?? null);
  try {
    localStorage.setItem("flow.energy", String(prefs.energy ?? null));
  } catch {
    /* a convenience */
  }
}

// -- the session --------------------------------------------------------------

function newSid() {
  const a = new Uint8Array(8);
  crypto.getRandomValues(a);
  return Array.from(a, (b) => b.toString(16).padStart(2, "0")).join("");
}

function load() {
  try {
    const s = JSON.parse(localStorage.getItem(KEY) || "null");
    if (s && typeof s.sid === "string" && Array.isArray(s.heard)) return s;
  } catch {
    /* none */
  }
  return null;
}

// { sid, energy, from, heard: [{id, s}], more: [id], less: [id] } | null
export const flowSession = writable(load());
flowSession.subscribe((s) => {
  try {
    if (s) localStorage.setItem(KEY, JSON.stringify(s));
    else localStorage.removeItem(KEY);
  } catch {
    /* a convenience */
  }
});

// True while the playing queue is this device's Flow session: the steering
// row is shown (FlowControls.svelte) and the full-screen player makes room.
export const flowLive = derived(
  [player, flowSession],
  ([$p, $s]) => !!($p.context && $p.context.kind === "flow" && $s && $p.context.id === $s.sid)
);

let reserve = null; // a title held off the queue, for an instant "suivant"
dislikedArtists.subscribe((set) => {
  if (reserve && isArtistDisliked(set, reserve.artist)) reserve = null;
});
let reserveTimer = null;
let picking = null; // the choice in flight (a promise)
let gen = 0; // bumped by every feedback: an answer from before is stale

function isFlow(s = get(player)) {
  return !!(s.context && s.context.kind === "flow");
}

function session() {
  const s = get(flowSession);
  const ctx = get(player).context;
  if (s && ctx && ctx.id === s.sid) return s;
  // A Flow queue saved by an older app (forty titles, no session): it goes on
  // one title at a time, in a session of its own, once that queue runs out.
  if (ctx && ctx.kind === "flow" && !ctx.id) {
    const sess = { sid: newSid(), energy: get(startEnergy), styles: get(startStyles), heard: [], more: [], less: [] };
    flowSession.set(sess);
    player.setContext({ kind: "flow", id: sess.sid });
    return sess;
  }
  return null;
}

function body(sess, n) {
  const s = get(player);
  return {
    sid: sess.sid,
    d: Number(get(discoveryLevel).toFixed(2)),
    energy: sess.energy,
    styles: sess.styles || [],
    from: sess.from || undefined,
    heard: sess.heard,
    more: sess.more,
    less: sess.less,
    exclude: s.queue.slice(-400).map((t) => trackRef(t)),
    n,
  };
}

async function ask(n) {
  const sess = session();
  if (!sess) return [];
  const r = await api.flowPick(body(sess, n));
  return (r && r.tracks) || [];
}

// Start a Flow: one request — the first title plays, the second is queued
// (so it preloads and a "suivant" finds it), the third is the reserve.
// `from`: the playlist (its id) or "favorites" it is launched from, whose titles
// come first (neezer/flowseed.py).
export async function startFlow(energy = get(startEnergy), from = null) {
  const sess = { sid: newSid(), energy: energy ?? null, styles: get(startStyles), from, heard: [], more: [], less: [] };
  const start = player.starting();
  let r = null;
  try {
    r = await api.flowPick({ ...body(sess, 3), exclude: [] }, { signal: start.signal });
  } catch (err) {
    if (start.current()) throw err;
  }
  if (!start.current()) return undefined; // something else was chosen meanwhile
  const tracks = (r && r.tracks) || [];
  if (!tracks.length) {
    toasts.push("Rien à proposer pour l'instant", "info");
    return false;
  }
  // The session changes hands only now: until its answer lands (or for ever,
  // if it never does) the Flow that plays keeps its own.
  flowSession.set(sess);
  gen++;
  start.play(tracks.slice(0, 2), 0, { kind: "flow", id: sess.sid });
  reserve = tracks[2] || null;
  return true;
}

// « Lancer en Flow » in a playlist's or the favourites' menu.
export async function flowFrom(from) {
  try {
    if (await startFlow(undefined, from)) toasts.push("Flow lancé");
  } catch (err) {
    const cause = failureCause(err);
    toasts.push(`Impossible de lancer le Flow${cause ? ` : ${cause}` : ""}`, "error");
  }
}

// What the player reports at each track change (Player.svelte#flushListen).
export function noteHeard(id, seconds) {
  const sess = session();
  if (!sess || !id) return;
  flowSession.set({ ...sess, heard: [...sess.heard, { id: String(id), s: Math.round(seconds) }].slice(-HEARD_MAX) });
}

// Choose the next title now and queue it (replacing a stale one).
async function pickNext({ replace = false } = {}) {
  if (picking) return picking;
  const s0 = get(player);
  const cur = s0.queue[s0.index];
  const myGen = gen;
  picking = (async () => {
    try {
      const got = await ask(PICK_N);
      if (myGen !== gen || !isFlow()) return false;
      const t = got[0];
      if (!t) throw new Error("empty");
      // The second title is the reserve: a skip faster than the next choice.
      if (got[1]) reserve = got[1];
      const s = get(player);
      if (trackKey(s.queue[s.index]) !== trackKey(cur)) return false; // moved on meanwhile
      if (replace) player.replaceUpcoming([t]);
      else if (s.index === s.queue.length - 1) player.extend([t]);
      return true;
    } catch {
      // The choice failed: the reserve keeps the music going.
      const s = get(player);
      if (reserve && s.index === s.queue.length - 1 && trackKey(s.queue[s.index]) === trackKey(cur)) {
        player.extend([reserve]);
        reserve = null;
      }
      return false;
    } finally {
      picking = null;
    }
  })();
  return picking;
}

// The app's native player goes on by itself while its activity is stopped; a
// hidden page cannot choose one title at a time. When the activity goes to the
// background, ask for a BATCH and queue it, so the app has ten titles to follow
// instead of the Flow's usual one. A frozen page keeps the batch it already
// named; past it the Flow stops until the page runs again (documented limit).
export async function prefetchAhead(n = 10) {
  if (!isFlow() || !session()) return false;
  // A title already being chosen (the usual background pick) is part of the
  // batch; wait for it, then ask for the rest rather than starting a second
  // request beside it.
  if (picking) {
    try {
      await picking;
    } catch {
      /* the pick's own catch already queued the reserve */
    }
    if (!isFlow() || !session() || picking) return false;
  }
  const s0 = get(player);
  if (s0.index < 0) return false;
  const have = s0.queue.length - s0.index - 1;
  if (have >= n) return false;
  const cur = s0.queue[s0.index];
  const myGen = gen;
  picking = (async () => {
    try {
      const got = await ask(n - have);
      if (myGen !== gen || !isFlow()) return false;
      const s = get(player);
      if (trackKey(s.queue[s.index]) !== trackKey(cur)) return false;
      const added = player.extend(got.slice(0, n - have));
      return added > 0;
    } catch {
      return false;
    } finally {
      picking = null;
    }
  })();
  return picking;
}

// Called by the player on every position update and track change: as soon as
// the playing title is the last one, the next is chosen (one request; a choice
// already in flight is not doubled). `remaining` (seconds before the
// transition, the crossfade counted) only buys a failed choice ONE more try
// near the end, before the queue would run out.
// ONE attempt per playing title: the player calls this ~4 times a second, and
// a choice that failed (offline, a 500) must not turn into a request per
// position update; the next title, or a press of the controls, tries again.
let triedFor = null;
const LAST_TRY = 20; // seconds before the end
export function tick(s, { remaining } = {}) {
  if (!isFlow(s) || s.index < 0 || !session()) return;
  if (s.index < s.queue.length - 1 || picking) return;
  const late = Number.isFinite(remaining) && remaining <= LAST_TRY;
  const key = `${trackKey(s.queue[s.index])}#${s.index}${late ? ":end" : ""}`;
  if (key === triedFor) return;
  triedFor = key;
  pickNext();
}

// "Suivant" with nothing chosen yet: the reserve, at once (stores.js calls
// this from player.next()). Without one it returns nothing and asks NOTHING:
// the player's end-of-queue continuation asks once (Player.svelte
// #continueAfterEnd → nextNow); a second request here made two answers that
// each moved the queue on.
setQueueEndHook((s) => {
  if (!isFlow(s)) return null;
  const t = reserve;
  reserve = null;
  return t || null;
});

// The track the controls act on, and its energy as the server measured it.
function current() {
  const s = get(player);
  return s.index >= 0 ? s.queue[s.index] : null;
}

function feedbackChanged() {
  gen++;
  reserve = null;
  picking = null;
  const s = get(player);
  // A next already chosen was chosen before this: choose again.
  pickNext({ replace: s.index < s.queue.length - 1 });
}

export function moreLikeThis() {
  const sess = session();
  const t = current();
  if (!sess || !t) return;
  flowSession.set({ ...sess, more: [...sess.more, String(trackRef(t))].slice(-PRESSES_MAX) });
  toasts.push("Plus de titres comme celui-ci");
  feedbackChanged();
}

// "Moins comme ça": noted, and this one makes way for a fresh choice.
export async function lessLikeThis() {
  const sess = session();
  const t = current();
  if (!sess || !t) return;
  flowSession.set({ ...sess, less: [...sess.less, String(trackRef(t))].slice(-PRESSES_MAX) });
  gen++;
  reserve = null;
  picking = null;
  const before = trackKey(t);
  let got = [];
  try {
    got = await ask(1);
  } catch {
    /* below: the plain next */
  }
  const s = get(player);
  if (trackKey(s.queue[s.index]) !== before) return;
  if (got[0]) {
    player.replaceUpcoming([got[0]]);
    player.next();
  } else if (s.index < s.queue.length - 1) player.next();
  toasts.push("Moins de titres comme celui-ci");
}

// One notch up or down. From "Libre", the step is taken from the playing
// title's own energy.
export function nudgeEnergy(dir) {
  const sess = session();
  if (!sess) return;
  const t = current();
  const from = sess.energy ?? (Number.isFinite(t?.energy) ? t.energy : 0.5);
  let i = 0;
  for (let k = 0; k < NOTCHES.length; k++) if (Math.abs(NOTCHES[k] - from) < Math.abs(NOTCHES[i] - from)) i = k;
  if (sess.energy != null || NOTCHES[i] === from) i += dir;
  else if ((NOTCHES[i] - from) * dir <= 0) i += dir;
  i = Math.max(0, Math.min(NOTCHES.length - 1, i));
  const v = NOTCHES[i];
  flowSession.set({ ...sess, energy: v });
  toasts.push(`Énergie : ${energyName(v)}`);
  feedbackChanged();
}

export function setSessionEnergy(v) {
  const sess = session();
  if (!sess) return;
  flowSession.set({ ...sess, energy: v });
  feedbackChanged();
}

// The discovery slider moved while the Flow plays: the next title is chosen
// again at the new level (the playing one is never cut).
export function retune() {
  if (isFlow() && session()) feedbackChanged();
}

// The end-of-queue fallback (Player.svelte#onEnded, when the choice failed).
export async function nextNow() {
  if (reserve) {
    const t = reserve;
    reserve = null;
    return [t];
  }
  return ask(1);
}

// For tests.
export function _state() {
  return { reserve, picking, gen };
}
