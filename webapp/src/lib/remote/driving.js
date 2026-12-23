// « Appareils »: this page drives another player of the SAME account.
//
// Whoever takes control shows what the other one plays — its title, its queue,
// its position, its modes — and sends it NOTHING by doing so. This device's own
// queue is set aside, its sound stops, and both come back untouched, paused,
// when it lets go. The session stays this account's: only what concerns the
// player crosses the channel (controller.js#METHODS and the mirrored settings);
// a heart, a playlist, a search go to the server as they always did.

import { writable, get } from "svelte/store";
import { tick } from "svelte";
import { player, seekTo, toasts, lendSettings, takeBackSettings } from "../stores.js";
import { REMOTE } from "./mode.js";
import { MIRRORED } from "./settings.js";
import { partyHost } from "../party/hostbridge.js";
import { cancelSleep } from "../sleep.js";
import { hereAway, hereBack } from "./here.js";

/** {device, name, kind} of the player this page drives, or null. */
export const driving = writable(null);
export const isDriving = () => get(driving) !== null;

// Across a reload of the tab: the person was driving that player.
const KEY = "remote.driving";
function remember(target) {
  try {
    if (target) sessionStorage.setItem(KEY, JSON.stringify(target));
    else sessionStorage.removeItem(KEY);
  } catch {
    /* no storage: a reload comes back to this device */
  }
}

let ctl = null;
let busy = false;

/** Takes control of `target`. Resolves true once its player is on screen.
 * `bring`, for a screen with nothing to play (« Y lancer ma file »): this
 * device's queue is started there, where it was. */
export async function drive(target, { bring = false } = {}) {
  if (REMOTE || busy) return false;
  if (get(partyHost)) {
    toasts.push("Termine d'abord ton écoute en groupe", "info");
    return false;
  }
  busy = true;
  try {
    ctl = await import("./controller.js");
    // Asked before anything changes here: a player that does not answer costs
    // this one nothing.
    const r = await ctl.attach(target.device);
    if (!r.ok || !(r.data?.online || r.data?.screen)) {
      toasts.push(`${target.name} ne répond plus`, "error");
      remember(null);
      return false;
    }
    const from = get(driving);
    const mine = bring && !from ? get(player) : null;
    if (from) ctl.stopController();
    else {
      cancelSleep(); // it would pause the OTHER player
      player.lend();
      lendSettings([...MIRRORED, "player.volume", "player.muted", "player.shuffle", "player.repeat"]);
    }
    driving.set(target);
    remember(target);
    // The audio engine leaves with its component BEFORE the store's verbs are
    // rebound: what it says on its way out is not for the other player.
    await tick();
    if (!from) hereAway();
    ctl.startController(target, letGo);
    if (mine?.queue.length) {
      player.playQueue(mine.queue, Math.max(0, mine.index), mine.context);
      if (mine.currentTime > 3) seekTo.set(mine.currentTime);
    }
    return true;
  } catch {
    toasts.push(`${target.name} ne répond pas`, "error");
    return false;
  } finally {
    busy = false;
  }
}

function letGo(status) {
  const name = get(driving)?.name || "L'autre appareil";
  comeBack(false);
  if (status === 410) toasts.push(`${name} a repris la main`);
  else if (status === 404) toasts.push(`${name} n'est plus disponible`, "error");
}

/** Back to this device: its own queue, where it was, paused. */
export function comeBack(tell = true) {
  if (!get(driving)) return;
  if (ctl) ctl.stopController(tell);
  takeBackSettings();
  player.takeBack();
  remember(null);
  driving.set(null);
  hereBack();
}

/** After a reload in the middle of driving. */
export function resumeDriving() {
  try {
    const t = JSON.parse(sessionStorage.getItem(KEY) || "null");
    if (t && typeof t.device === "string" && typeof t.name === "string") drive(t);
  } catch {
    /* nothing to resume */
  }
}
