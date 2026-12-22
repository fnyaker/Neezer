// Connectivity state, shared across the app.
//
// `navigator.onLine` is unreliable (it reports true on a connected-but-dead
// network, and doesn't notice a server that went away), so we treat it only as
// a hint and refine the real state from actual request outcomes: api.js calls
// reportOnline()/reportOffline() on every success/network-failure. While we
// believe we're offline we actively probe the server so playback and the UI
// recover even when no `online` event ever fires.

import { writable, get } from "svelte/store";
import { signOutPending } from "./account.js";

export const online = writable(
  typeof navigator === "undefined" ? true : navigator.onLine
);

// Bumped every time we transition back to online, so consumers (the player) can
// react to "we just reconnected" without polling.
export const reconnectedAt = writable(0);

// The same moment, for the screens that failed to load while the link was down
// (LoadFailed.svelte asks again once). Held to one per RECOVER_GAP_MS: a link
// that flaps every two seconds must not turn each flap into a round of requests;
// the last recovery is then served when the gap is over, if we are still online.
export const RECOVER_GAP_MS = 15000;
export const recoveredAt = writable(0);
let recoverTimer = null;
function recovered() {
  clearTimeout(recoverTimer);
  const last = get(recoveredAt);
  const wait = last ? last + RECOVER_GAP_MS - Date.now() : 0;
  if (wait <= 0) recoveredAt.set(Date.now());
  else recoverTimer = setTimeout(() => get(online) && recoveredAt.set(Date.now()), wait);
}

let probeTimer = null;

export function reportOnline() {
  if (!get(online)) {
    online.set(true);
    reconnectedAt.set(Date.now());
    recovered();
  }
  stopProbe();
}

export function reportOffline() {
  if (get(online)) online.set(false);
  startProbe();
}

// Lightweight reachability check: a cheap, credentialed GET. A 401 still proves
// the server is reachable (we're just logged out), so it counts as online.
async function probeOnce() {
  try {
    // Every signed answer renews the cookie: with a sign-out still to be told,
    // the probe goes without it (a 401 is an answer too).
    const credentials = signOutPending() ? "omit" : "include";
    const r = await fetch("/api/me", { credentials, cache: "no-store" });
    return r.ok || r.status === 401;
  } catch {
    return false;
  }
}

let probeDelay = 2000;

function startProbe(immediate = false) {
  if (probeTimer && !immediate) return;
  clearTimeout(probeTimer);
  const tick = async () => {
    probeTimer = null;
    if (get(online)) return;
    if (await probeOnce()) {
      reportOnline();
      return;
    }
    probeDelay = Math.min(Math.round(probeDelay * 1.6), 30000);
    probeTimer = setTimeout(tick, probeDelay);
  };
  probeTimer = setTimeout(tick, immediate ? 0 : probeDelay);
}

function stopProbe() {
  if (probeTimer) {
    clearTimeout(probeTimer);
    probeTimer = null;
  }
  probeDelay = 2000;
}

export function initConnectivity() {
  if (typeof window === "undefined") return;
  // The browser events are a fast hint; the probe confirms real reachability.
  window.addEventListener("online", () => {
    if (navigator.onLine) startProbe(true); // verify before declaring us back
  });
  window.addEventListener("offline", reportOffline);
  // Coming back to the app while offline: check right away instead of waiting
  // out the (backed-off) probe interval — recovery feels instant.
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible" && !get(online)) startProbe(true);
  });
  // Booting offline: arm the probe now, otherwise nothing would ever notice the
  // network coming back (no request fails, so reportOffline never fires).
  if (!navigator.onLine) reportOffline();
}
