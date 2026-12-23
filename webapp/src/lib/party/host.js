// Hosting a listen party: publish where THIS player is, on the shared clock, so
// every guest can play the same instant.
//
// The host's player is left exactly as it is — its two <audio> elements, its
// crossfade, its trimming, its effects. This module only WATCHES it: four times
// a second it reads the active element's position against the party clock
// (clock.js), fits the readings to a line (anchor.js), and publishes that line
// whenever it stops describing the player — a new track, a pause, a seek, a
// stall, or the element's own audio clock drifting a couple of milliseconds off
// it. Between those, nothing is sent but a heartbeat: guests extrapolate.
//
// It also publishes what comes NEXT and where — the point in this track the
// player will hand over, the next track's trimmed start, the crossfade length
// and how late this player usually is to actually start it — which is what
// lets guests start the next track on the beat instead of a poll after the
// host did.

import { trackKey } from "../trackkey.js";
import { shortLink } from "../applink.js";
import { get } from "svelte/store";
import { api } from "../api.js";
import { current, normalization, player } from "../stores.js";
import { splitNorm } from "../audio/loudness.js";
import { compressorsIn, getContext, isWired, lookaheadSeconds } from "../audio/graph.js";
import { elementLag, outputClockGeneration, sampleOutputClock } from "../audio/latency.js";
import { gainFor } from "../gaincache.js";
import { artistLine } from "../format.js";
import { startClock } from "./clock.js";
import { AnchorFit } from "./anchor.js";
import { loadAppCore } from "../appcore/core.js";
import { positionAt, serverTimeAt } from "./timeline.js";
import { compressorDelay } from "./latency.js";
import { HOLD, elementState, hostState, publishRetryDelay } from "./hostrules.js";
import { HOST_KEY, hostEntry, onPartyPoke, partyHost, partySource } from "./hostbridge.js";

export { partyHost };

const MEASURE_MS = 250;
const HEARTBEAT_MS = 10_000;
const DRIFT_S = 0.0025; // republish when the player is this far off its line
const JUMP_S = 0.25; // ...and at once when it is this far (a seek, a stall)
const MIN_GAP_MS = 150; // between two publishes of the same track
// A fresh line — a new track, a seek, a resume — is read QUICK_MS apart until
// it is trustworthy. The first reading after a start is the worst there is:
// the element says it plays a render or two before its clock moves, and a line
// drawn through that one reading was measured 23 ms off — which guests then
// played until their next chunk seam. So a line only goes out once FIT_FIRST
// readings agree on it (the median outvotes the stale one), and is corrected
// on drift once it has FIT_GOOD: a third of a second after the start, where
// the regular pace took two seconds to get there.
const QUICK_MS = 40;
const FIT_FIRST = 3;
const FIT_GOOD = 8;
const STORE_KEY = HOST_KEY;

let session = null;

// Something just happened on the player (a seek, a pause): look now rather
// than at the next tick.
onPartyPoke(() => {
  if (session && !session.elsewhere) setTimeout(measure, 0);
});

// -- lifecycle ---------------------------------------------------------------

export async function startParty() {
  if (session) return get(partyHost);
  // Before the server opens anything: a page that cannot run the clock must
  // not leave a party open with nobody publishing to it.
  await loadAppCore();
  const view = await api.partyStart();
  await begin(view);
  return get(partyHost);
}

// On launch: pick up the party this user was hosting (a reload, or the server
// restarting under it), so its guests are not stranded on a dead link.
// `mine` is what the server says (hostbridge.js asked), `saved` what this
// browser remembers hosting.
export async function resumeHosting(mine, saved) {
  if (session) return;
  if (mine) return begin(mine);
  if (!saved) return;
  try {
    const view = await api.partyStart({ resume: saved.id });
    if (view.id === saved.id) await begin(view);
    else {
      // Somebody else holds that id now; this user did not ask for a new party.
      await api.partyEnd(view.id).catch(() => {});
      clearSaved();
    }
  } catch {
    /* offline: try again next launch */
  }
}

export async function endParty() {
  const s = session;
  if (!s) return;
  stop();
  clearSaved();
  partyHost.set(null);
  try {
    await api.partyEnd(s.id);
  } catch {
    /* it expires on its own */
  }
}

export function partyLink(id) {
  return shortLink("party", id);
}

async function begin(view) {
  // The line and the clock are the app core's (Rust); it is loaded once per
  // page and is usually there long before anyone hosts a party.
  await loadAppCore();
  const comp = await compressorDelay();
  const s = {
    id: view.id,
    fit: new AnchorFit(),
    fitId: null,
    pub: null, // what guests currently believe
    inflight: false,
    dirty: false,
    lastSent: 0,
    stallSince: 0,
    comp,
    gaps: { cut: null, fade: null },
    gapProbe: null,
    xfade: { id: null, v: 0 },
    elsewhere: false,
  };
  session = s;
  partyHost.set({
    id: view.id,
    link: partyLink(view.id),
    listeners: view.listeners || [],
    clock: null,
    elsewhere: false,
    lost: false,
  });
  // One tab publishes. A second tab of the same account (or the same tab
  // reloaded while the old one lingers) would otherwise fight it for the
  // timeline — and an idle one publishes "nothing playing" over a party.
  if (!(await takeLock())) {
    s.elsewhere = true;
    partyHost.update((h) => h && { ...h, elsewhere: true });
    // …until that tab goes: this one then takes the party over. Left at
    // "elsewhere" for good, it kept showing the link while nobody published
    // or sent a heartbeat, and the guests played a dead line until it expired.
    waitLock(s);
    return;
  }
  publishFrom(s);
}

// This tab holds the lock: it is the one that publishes.
function publishFrom(s) {
  save(s.id);
  s.clock = startClock(`/api/party/${s.id}/clock`, (e) => {
    partyHost.update((h) => h && { ...h, clock: e ? { spread: e.spread, rtt: e.rtt } : null });
    measure();
  });
  s.timer = setInterval(measure, MEASURE_MS);
  // The output clock, read ten times a second whatever else is going on: it is
  // one call, and a step in it has to be SEEN within half a second, not within
  // the few seconds four measurements a second would take to notice it.
  s.clockTimer = setInterval(() => {
    const el = partySource()?.element?.();
    if (el && isWired(el)) sampleOutputClock(getContext());
  }, 100);
  s.hb = setInterval(heartbeat, HEARTBEAT_MS);
  window.addEventListener("pagehide", onPageHide);
  // Where this player is on the shared clock: the fitted line it publishes,
  // and the raw reading behind it. Read-only, for the console and the
  // end-to-end check.
  (window.__nsParty = window.__nsParty || {}).host = () => {
    const est = s.clock && s.clock.now();
    const src = partySource();
    const el = src && src.element && src.element();
    if (!est || !el) return null;
    const now = performance.now();
    return {
      S: now + est.offset,
      id: s.fitId,
      pos: s.fit.positionAt(now),
      raw: el.currentTime - latencyOf(el),
      latency: latencyOf(el),
      published: s.pub && { t: s.pub.t, p: s.pub.p, playing: s.pub.playing },
      clock: est,
    };
  };
}

function stop() {
  const s = session;
  if (!s) return;
  session = null;
  if (s.clock) s.clock.stop();
  s.fit.free();
  clearInterval(s.timer);
  clearInterval(s.clockTimer);
  clearInterval(s.hb);
  clearTimeout(s.quick);
  if (s.lockWait) s.lockWait.abort();
  s.lockWait = null;
  window.removeEventListener("pagehide", onPageHide);
  if (window.__nsParty) delete window.__nsParty.host;
  if (releaseLock) releaseLock();
  releaseLock = null;
}

let releaseLock = null;
function takeLock() {
  if (!navigator.locks || !navigator.locks.request) return Promise.resolve(true);
  return new Promise((resolve) => {
    navigator.locks
      .request("neezer-party-host", { ifAvailable: true }, (lock) => {
        if (!lock) {
          resolve(false);
          return undefined;
        }
        resolve(true);
        return new Promise((release) => (releaseLock = release));
      })
      .catch(() => resolve(true));
  });
}

// Queue for the lock another tab holds; it is granted when that tab closes (or
// ends its party). Abandoned by stop() through the signal.
function waitLock(s) {
  if (!navigator.locks || !navigator.locks.request) return;
  const ac = typeof AbortController === "function" ? new AbortController() : null;
  s.lockWait = ac;
  navigator.locks
    .request("neezer-party-host", ac ? { signal: ac.signal } : {}, () => {
      s.lockWait = null;
      if (session !== s) return undefined; // ended here meanwhile: let it go
      return new Promise((release) => {
        releaseLock = release;
        s.elsewhere = false;
        partyHost.update((h) => h && { ...h, elsewhere: false });
        publishFrom(s);
      });
    })
    .catch(() => {
      /* aborted by stop(), or the API refused: stay "elsewhere" */
    });
}

function save(id) {
  try {
    localStorage.setItem(STORE_KEY, JSON.stringify(hostEntry(id)));
  } catch {
    /* private mode */
  }
}
function clearSaved() {
  try {
    localStorage.removeItem(STORE_KEY);
  } catch {
    /* ignore */
  }
}

// -- measuring -----------------------------------------------------------------

// How far behind its own currentTime this element is HEARD (lib/audio/latency.js
// holds the model). An element played directly carries its output latency in
// currentTime already; one routed through the Web Audio graph (effects,
// crossfade, visualizer) is heard after the graph: the context's lag behind
// the listener at that very instant (the OS-reported output latency, a render
// burst at a time), the analysis look-ahead and the compressors in the path. The
// device's own trim comes on top either way.
//
// This used to be baseLatency + outputLatency, a constant. The context runs
// between outputLatency and outputLatency + baseLatency ahead of the listener,
// so that sum is the far end of the swing: measured end to end (host and guest
// in headless Chromium, clicks detected on what each really plays), every
// guest was heard ~14 ms after the host, and each reading the fit was given
// scattered by a whole render burst. Read against the context at the same
// instant, the scatter is ±1.5 ms and the guests land within 0.5 ms.
function latencyOf(el, nowMs = performance.now(), ctxTime) {
  const ctx = getContext();
  const wired = isWired(el);
  if (wired) sampleOutputClock(ctx);
  return elementLag(el, {
    wired,
    ctx,
    lookahead: lookaheadSeconds(),
    graphDelay: compressorsIn() * (session ? session.comp : 0),
    nowMs,
    ctxTime,
  });
}

function trackInfo(t) {
  return {
    id: trackKey(t),
    title: t.title || "",
    artist: artistLine(t) || "",
    album: (t.album && t.album.title) || "",
    duration: t.duration || 0,
    podcast: !!t.podcast,
    gain: gainFor(t),
  };
}

function measure() {
  const s = session;
  if (!s || s.elsewhere || !s.clock) return;
  const est = s.clock.now();
  if (!est) return; // no clock yet: an anchor would be meaningless
  const track = get(current);
  const source = partySource();
  const el = source && source.element && source.element();
  const tNow = performance.now();
  // A line that never arrived is said again — once its delay has run out
  // (hostrules.js#publishRetryDelay), not at every look.
  const retry = !!s.retry && tNow >= (s.retryAt || 0);
  if (!track || !el) {
    if (!retry && s.pub && s.pub.id === null) return;
    return send(s, { id: null });
  }
  const ctx = getContext();
  const a = performance.now();
  const raw = el.currentTime;
  const ct = ctx ? ctx.currentTime : 0;
  const b = performance.now();
  const at = (a + b) / 2;
  const heard = Math.max(0, raw - latencyOf(el, at, ct));
  const id = trackKey(track);
  if (id !== s.fitId) {
    s.fit.reset();
    s.fitId = id;
    s.stallSince = 0;
  }
  // The output clock moved under the line (Chromium steps its mapping by a
  // render burst a few seconds into a context's life): every reading the fit
  // holds is off by that step. Start the line again, as after a seek — the
  // median fit would otherwise take seconds to walk across it, and measured
  // end to end the guests followed a line 21.6 ms off for 4.5 s.
  // Likewise a compressor that entered or left the path (6 ms each).
  const gen = `${outputClockGeneration()}/${compressorsIn()}`;
  if (gen !== s.clockGen) {
    s.clockGen = gen;
    s.fit.reset();
  }
  // The crossfade that brought this track in, if one did — read at the change,
  // while it is still in progress.
  if (s.xfade.id !== id) s.xfade = { id, v: (source.xfading && source.xfading()) || 0 };

  // Does the element carry this track yet? Not between a skip and the new
  // source being attached — and a position read then is the OLD track's.
  const loaded = source.loaded ? source.loaded() : trackKey(track);
  const onTrack = loaded != null && String(loaded) === id;
  // Playing, paused, or on its way to playing (loading, rebuffering, or just
  // past the end of a track the queue is about to move on from).
  const { running, wants } = elementState({
    onTrack,
    paused: el.paused,
    ended: el.ended,
    readyState: el.readyState,
    intent: get(player).playing,
  });
  if (wants && !running) {
    if (!s.stallSince) s.stallSince = tNow;
  } else s.stallSince = 0;

  let broke = false;
  if (running) broke = !s.fit.add(at, heard);
  else s.fit.reset();
  if (running && s.fit.n < FIT_GOOD) quick(s);
  if (running && s.fit.n < FIT_FIRST) return; // one or two readings are not a line yet
  const t = (running ? tNow : at) + est.offset;
  const pub = s.pub;
  const st = hostState({
    pub,
    id,
    onTrack,
    running,
    wants,
    waited: s.stallSince ? tNow - s.stallSince : 0,
    t,
    heard,
    fitPos: running ? s.fit.positionAt(tNow) : 0,
  });
  if (st === HOLD) return; // guests carry on with what they have
  const { playing, buf, p, handover } = st;

  // A handover we announced has happened: learn how late this player was to
  // start the next track, so the next prediction lands where it will be.
  if (s.gapProbe && s.gapProbe.id === id && running && s.fit.n >= 6) {
    const startedAt = t + (s.gapProbe.start - p) * 1000;
    const g = (startedAt - s.gapProbe.predicted) / 1000;
    if (g > -0.05 && g < 2.5) {
      const k = s.gapProbe.fade ? "fade" : "cut";
      const old = s.gaps[k];
      s.gaps[k] = old == null ? Math.max(0, g) : Math.max(0, old * 0.5 + g * 0.5);
    }
    s.gapProbe = null;
  }

  const plan = playing ? planNext(s) : null;
  const nextKey = plan
    ? [plan.track.id, plan.at.toFixed(3), plan.start.toFixed(3), plan.fade, plan.gap.toFixed(3)].join("|")
    : "";
  const norm = get(normalization) || "off";

  let need =
    retry ||
    !pub ||
    pub.id !== id ||
    pub.playing !== playing ||
    !!pub.buf !== buf ||
    pub.nextKey !== nextKey ||
    pub.norm !== norm;
  if (!need && playing) {
    const drift = Math.abs(positionAt({ t: pub.t, p: pub.p, playing: true }, t) - p);
    if (broke || drift > JUMP_S) need = true;
    else if (s.fit.n >= FIT_GOOD && drift > DRIFT_S && tNow - s.lastSent > MIN_GAP_MS) need = true;
  } else if (!need && !playing && Math.abs(pub.p - p) > 0.05) {
    need = true; // seeked while paused
  }
  if (!need) return;

  // Remember what we predicted, to measure the real gap once it happens.
  if (handover) {
    s.gapProbe = {
      id,
      fade: pub.next.fade > 0,
      start: pub.next.start,
      predicted: serverTimeAt({ t: pub.t, p: pub.p }, pub.next.at),
    };
  }

  send(s, {
    id,
    track: trackInfo(track),
    playing,
    buf,
    t,
    p,
    xfade: s.xfade.v,
    next: plan,
    nextKey,
    norm,
  });
}

// Look again soon (a young line), without piling up timers.
function quick(s) {
  if (s.quick) return;
  s.quick = setTimeout(() => {
    s.quick = null;
    if (session === s) measure();
  }, QUICK_MS);
}

function planNext(s) {
  const source = partySource();
  const plan = source && source.plan && source.plan();
  if (!plan || !plan.track) return null;
  const fade = plan.fade > 0 ? plan.fade : 0;
  const learnt = s.gaps[fade ? "fade" : "cut"];
  return {
    track: trackInfo(plan.track),
    at: Math.max(0, plan.at),
    start: Math.max(0, plan.start || 0),
    fade,
    gap: learnt == null ? (fade ? 0.02 : 0.15) : learnt,
  };
}

// -- publishing ------------------------------------------------------------------

function send(s, st) {
  s.pub = st; // guests will believe this from now on
  s.retry = false;
  if (s.inflight) {
    s.dirty = true;
    return;
  }
  flush(s);
}

async function flush(s) {
  const st = s.pub;
  s.inflight = true;
  s.dirty = false;
  s.lastSent = performance.now();
  const body =
    st.id === null
      ? { track: null, playing: false }
      : {
          track: st.track,
          playing: st.playing,
          buf: st.buf,
          t: st.t,
          p: st.p,
          xfade: st.xfade,
          next: st.next,
          // The in-between levels travel as their neighbour plus a step: a
          // guest or a server that does not know them plays the neighbour.
          norm: splitNorm(st.norm).level,
          normStep: splitNorm(st.norm).step,
        };
  try {
    const view = await api.partyPublish(s.id, body);
    s.fails = 0;
    if (session === s) listeners(view);
  } catch (e) {
    if (session === s && e && e.status === 404) await recover(s);
    // It never arrived: guests still hold the previous line. The heartbeat
    // carries no state, so say it again — after a delay that doubles with
    // each failure in a row, never at every look (four a second).
    else if (session === s) {
      s.fails = (s.fails || 0) + 1;
      s.retryAt = performance.now() + publishRetryDelay(s.fails);
      s.retry = true;
    }
  } finally {
    s.inflight = false;
    if (session === s && s.dirty) flush(s);
  }
}

async function heartbeat() {
  const s = session;
  if (!s || s.elsewhere) return;
  if (performance.now() - s.lastSent < HEARTBEAT_MS * 0.8) return;
  s.lastSent = performance.now();
  try {
    listeners(await api.partyPublish(s.id, { hb: 1 }));
    save(s.id);
  } catch (e) {
    if (e && e.status === 404) await recover(s);
  }
}

function listeners(view) {
  if (!view) return;
  partyHost.update((h) => h && { ...h, listeners: view.listeners || [] });
}

// The server forgot the party (it restarted): take the same id back, so the
// guests' link keeps working, and republish everything.
async function recover(s) {
  try {
    const view = await api.partyStart({ resume: s.id });
    if (view.id !== s.id) {
      stop();
      await begin(view);
      // Until the party ends: cleared by the next publish, « Lien changé » was on
      // screen for the time of one round trip.
      partyHost.update((h) => h && { ...h, lost: true });
      return;
    }
    s.pub = null;
    measure();
  } catch {
    /* unreachable: the link is still the right one, and the next publish tries again */
  }
}

// Closing the tab stops the music here; say so, so guests stop with it rather
// than playing on to the end of the track.
function onPageHide(e) {
  const s = session;
  if (!s || !s.pub || !s.pub.id || e.persisted) return;
  const est = s.clock && s.clock.now();
  if (!est) return;
  const p = s.pub.playing ? positionAt({ t: s.pub.t, p: s.pub.p, playing: true }, performance.now() + est.offset) : s.pub.p;
  try {
    fetch(`/api/party/${s.id}/state`, {
      method: "POST",
      keepalive: true,
      credentials: "include",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ track: s.pub.track, playing: false, t: performance.now() + est.offset, p }),
    });
  } catch {
    /* best effort */
  }
}
