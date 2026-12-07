// The only part of hosting a listen party that every visitor downloads.
//
// The player has to hand its element over and say when something happened,
// and the player button has to know whether a party is on — that is all this
// is. The machinery behind it (the clock, the anchor fit, publishing:
// host.js) is loaded when somebody actually hosts, or when there is a party
// to pick back up after a reload.

import { writable } from "svelte/store";
import { api } from "../api.js";
import { activeOwner } from "../account.js";

// null, or { id, link, listeners, clock: { spread, rtt } | null, elsewhere, lost }
export const partyHost = writable(null);

let source = null;
let poke = null;

// What the player gives us (Player.svelte): the element that is audible, the
// track that element carries (null while a new one is being attached), the
// crossfade in progress, and its plan for the next track.
export function bindPartySource(s) {
  source = s;
}
export function partySource() {
  return source;
}

// Something just happened on the player (a seek, a pause): look now.
export function partyPoke() {
  if (poke) poke();
}
export function onPartyPoke(fn) {
  poke = fn;
}

export const HOST_KEY = "party.host";
export const RESUME_WINDOW = 25 * 60 * 1000; // < the server's PARTY_TTL

export function loadHost() {
  return import("./host.js");
}

// On launch: is there a party this user was hosting? One cheap request, and
// the host module only when the answer is yes.
/**
 * What this browser remembers hosting, for the account that is logged in NOW.
 *
 * The entry is device-wide, and the server re-creates a party under any id
 * nobody holds for whoever asks (`resume`). So an entry left by ANOTHER account
 * — it logged out, the next one logged in on the same browser — is not this
 * account's to resume: it would host, unasked, under the link the first one
 * handed out, and its listening would go to those guests. Such an entry is
 * dropped. One written before entries carried their owner is kept (a page that
 * reloads into this build while its party is on must still pick it up).
 */
export function savedHost(now = Date.now()) {
  try {
    const v = JSON.parse(localStorage.getItem(HOST_KEY) || "null");
    if (!v || !v.id) return null;
    if (v.owner && v.owner !== activeOwner()) {
      localStorage.removeItem(HOST_KEY);
      return null;
    }
    return now - v.at < RESUME_WINDOW ? v : null;
  } catch {
    return null; // private mode
  }
}

/** The entry to write: the party, when, and whose it is. */
export function hostEntry(id, now = Date.now()) {
  return { id, at: now, owner: activeOwner() };
}

export async function maybeResumeHosting() {
  const saved = savedHost();
  let mine = null;
  try {
    mine = (await api.partyMine()).party;
  } catch {
    return;
  }
  if (!mine && !saved) return;
  const host = await loadHost();
  await host.resumeHosting(mine, saved);
}
