// « Appareils »: this device says it is here, so that another device of the
// same account can find it and take control (neezer/webui/devices.py).
//
// It costs next to nothing, and the SERVER sets the pace: each answer says when
// to speak again (two minutes when the account has no other device). A page
// speaks only while it plays, or while somebody is using it: once silent and
// hidden it says so in one last word, and nothing more leaves it.

import { get, writable } from "svelte/store";
import { player, current } from "../stores.js";
import { trackKey } from "../trackkey.js";
import { slimTrack } from "./commands.js";
import { deviceId, deviceName } from "./device.js";
import { remoteHost, startHosting } from "./hoststate.js";
import { wire } from "./wire.js";

const URL_HERE = "/api/remote/here";
const USED_MS = 10 * 60e3; // silent and untouched for longer: no longer offered
const CHANGE_MS = 400; // a track change moves several fields at once
const RETRY_MS = 60e3;

// Several tabs of one browser are ONE device: the tab that plays speaks for
// it, else the last one used.
const TAB_KEY = "remote.here.tab";
const TAB_STALE = 150e3;
const tab = Math.random().toString(36).slice(2, 10);

let on = false;
let timer = null;
let usedAt = 0;
let said = ""; // the last track|playing told
let there = false; // the server believes this device is awake
let telling = false;
let quiet = () => false; // this page drives another device (driving.js)

/** Moves when another device of the account changed the hearts or the playlists,
 * and somebody is looking at this one: what shows them reads them again. */
export const elsewhere = writable(0);
let rev = null; // the server's count, as last acted on

const hidden = () => typeof document !== "undefined" && document.hidden;
const playing = () => !!get(player).playing;
const awake = () => playing() || (!hidden() && Date.now() - usedAt < USED_MS);

function holder() {
  try {
    return JSON.parse(localStorage.getItem(TAB_KEY) || "null");
  } catch {
    return null;
  }
}
function claimTab() {
  const h = holder();
  if (h && h.tab !== tab && h.playing && !playing() && Date.now() - h.at < TAB_STALE) return false;
  try {
    localStorage.setItem(TAB_KEY, JSON.stringify({ tab, playing: playing(), at: Date.now() }));
  } catch {
    /* no storage: one tab is all there is */
  }
  return true;
}

function body() {
  const s = get(player);
  const t = get(current);
  const c = typeof navigator === "undefined" ? null : navigator.connection;
  return {
    device: deviceId(),
    label: deviceName(),
    kind: "web",
    playing: !!s.playing,
    p: Math.round((s.currentTime || 0) * 10) / 10,
    duration: s.duration || (t && t.duration) || 0,
    volume: s.volume,
    muted: s.muted,
    shuffle: s.shuffle,
    repeat: s.repeat,
    track: t ? slimTrack(t) : null,
    far: hidden() && !!c && (c.type === "cellular" || !!c.saveData),
  };
}

const shape = () => `${trackKey(get(current)) ?? ""}|${playing()}`;

function plan(ms) {
  clearTimeout(timer);
  timer = on ? setTimeout(tell, ms) : null;
}

async function tell() {
  timer = null;
  if (!on || quiet() || !awake() || !claimTab()) return;
  said = shape();
  telling = true;
  const r = await wire(URL_HERE, { method: "POST", body: JSON.stringify(body()), background: true });
  telling = false;
  if (!on || quiet()) return;
  if (r.status === 401 || r.status === 403 || r.status === 404) return stopHere(); // signed out, or an older server
  if (!r.ok || !r.data) return plan(RETRY_MS);
  there = true;
  if (r.data.driven) startHosting();
  // Out of sight, nothing is read: the first word once back in front will tell.
  if (typeof r.data.rev === "number" && !hidden()) {
    if (rev !== null && rev !== r.data.rev) elsewhere.update((n) => n + 1);
    rev = r.data.rev;
  }
  if (timer === null) plan((r.data.next || 60) * 1000);
}

/** One last word: not offered any more. Nothing is asked after it. */
function away() {
  clearTimeout(timer);
  timer = null;
  const h = holder();
  if (!there || (h && h.tab !== tab)) return;
  there = false;
  const data = JSON.stringify({ device: deviceId(), away: true });
  try {
    if (navigator.sendBeacon(URL_HERE, new Blob([data], { type: "application/json" }))) return;
  } catch {
    /* no beacon: the server forgets us by itself */
  }
  wire(URL_HERE, { method: "POST", body: data, background: true });
}

let hiding = null;
/** Hidden and silent: said once it has lasted, not at every glance elsewhere. */
function onVisibility() {
  clearTimeout(hiding);
  if (!hidden()) {
    used();
    if (on && !quiet() && !telling) plan(0); // what changed meanwhile
  } else if (!playing()) hiding = setTimeout(() => !awake() && away(), 5000);
}

function used() {
  const was = awake() && (telling || timer !== null);
  usedAt = Date.now();
  if (!was && on && !quiet()) plan(0);
}

const stops = [];

/** After login, on the page that owns the player. */
export function startHere(isDriving) {
  if (on || typeof document === "undefined") return;
  on = true;
  quiet = isDriving;
  usedAt = Date.now();
  let first = true;
  stops.push(
    player.subscribe(() => {
      if (first) return void (first = false);
      if (quiet() || shape() === said) return;
      if (!playing() && hidden()) return onVisibility();
      said = shape();
      plan(CHANGE_MS);
    }),
    // The player was being driven and no longer is, without having been let go
    // of: a server that restarted forgot it. Say « here » again so that it is found.
    (() => {
      let was = false;
      return remoteHost.subscribe((h) => {
        const now = h.active && h.controllers.some((c) => c.own);
        if (was && !h.active) plan(1500);
        was = now;
      });
    })()
  );
  const listen = (t, ev, fn) => {
    t.addEventListener(ev, fn, { passive: true, capture: true });
    stops.push(() => t.removeEventListener(ev, fn, { capture: true }));
  };
  listen(document, "visibilitychange", onVisibility);
  listen(document, "pointerdown", used);
  listen(document, "keydown", used);
  listen(window, "pagehide", away);
  // Not a word before the first screen is drawn.
  plan(3000);
}

/** This page starts driving another device: it is no player of its own. */
export const hereAway = () => on && away();
/** It plays for itself again. */
export const hereBack = () => on && plan(500);

export function stopHere() {
  if (!on) return;
  on = there = false;
  clearTimeout(timer);
  clearTimeout(hiding);
  timer = null;
  said = "";
  rev = null;
  while (stops.length) stops.pop()();
}
