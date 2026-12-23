import { REMOTE } from "./remote/mode.js";

const SAVED = "auth.user";
const PREFIX = "neezer:";
const SWITCH = "neezer:account-switched";

const PERSONAL = [
  "player.session",
  "player.pos",
  "recent.tracks",
  "playlist.lastUsed",
  "podcast.progress",
  "hearts.pending",
];

const SHARED_PERSONAL = [
  "search.recent",
  "flow.session",
  "flow.energy",
  "flow.styles",
  "discover.level",
  "explorer.discover.level",
  "genre.recent",
];

// The same, kept for the tab alone (sessionStorage): the device this account was
// driving, its onboarding (likes waiting for the link, the import followed).
const TAB_PERSONAL = ["remote.driving"];
const TAB_PREFIXES = ["nsOnboarding."];

function area(name) {
  try {
    const v = globalThis[name];
    return v && typeof v.getItem === "function" ? v : null;
  } catch {
    return null;
  }
}

function origin() {
  try {
    if (typeof location !== "undefined" && location && location.origin) return String(location.origin);
    const w = globalThis.window;
    if (w && w.location && w.location.origin) return String(w.location.origin);
  } catch {
    return "app";
  }
  return "app";
}

export function savedUser() {
  const ls = area("localStorage");
  if (!ls) return null;
  try {
    const raw = ls.getItem(SAVED);
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

// A device that remembered its account before accounts carried an id owns
// everything under the NAME form (`origin/name`): the scoped keys, the offline
// API cache rows, every download's `meta.owner`. When /api/me then gives the id
// this is the same person, not an account switch — treating it as one purged
// the queue, the position and the cache, and left every download stamped with
// an owner nobody would ever be again (rule 7). So the name-keyed owner is
// ADOPTED instead of renamed: it is bound to the id here, once, and stays this
// device's owner for that id. Nothing is moved, purged or reloaded, the three
// stores never disagree half-way, and it works offline. Another account that
// later carries the same name has another id, so it does not inherit it.
const PIN = "auth.owner";

function readPin() {
  const ls = area("localStorage");
  if (!ls) return null;
  try {
    const pin = JSON.parse(ls.getItem(PIN) || "null");
    if (!pin || typeof pin.owner !== "string" || pin.id == null) return null;
    return pin.owner.startsWith(origin() + "/") ? { id: String(pin.id), owner: pin.owner } : null;
  } catch {
    return null;
  }
}

function writePin(id, ownerName) {
  const ls = area("localStorage");
  if (!ls) return false;
  try {
    ls.setItem(PIN, JSON.stringify({ id: String(id), owner: ownerName }));
    return true;
  } catch {
    return false;
  }
}

function nameOwner(user) {
  const name = user && user.name ? String(user.name) : "";
  return name ? origin() + "/" + name : null;
}

export function accountOwner(user) {
  if (!user || typeof user !== "object") return null;
  if (user.id != null && String(user.id)) {
    const pin = readPin();
    if (pin && pin.id === String(user.id)) return pin.owner;
    return origin() + "/id:" + String(user.id);
  }
  return nameOwner(user);
}

export function ownerPrefix(owner) {
  return PREFIX + owner + ":";
}

// WHOSE DATA RESTS HERE. A session that ends by itself (a 401: it expired) is
// not the person leaving: their queue, position, recents and podcast positions
// stay under their own keys, unread by anybody, and `auth.last` names them. The
// same account signing in finds them; any other one has them purged BEFORE it
// becomes the owner. `auth.left` is the opposite: the person pressed
// « Déconnexion » ({ owner, told }): purged at once, and `told` stays false
// until the server confirmed it (lib/api.js#settleSignOut), so a sign-out made
// offline is never undone by the cookie still in the browser.
const LAST = "auth.last";
const LEFT = "auth.left";

let unsaved = null; // `auth.left` where the browser keeps nothing: this page's word

function readKey(key) {
  try {
    return area("localStorage")?.getItem(key) ?? null;
  } catch {
    return null;
  }
}

function writeKey(key, value) {
  try {
    const ls = area("localStorage");
    if (!ls) return false;
    if (value === null) ls.removeItem(key);
    else ls.setItem(key, value);
    return true;
  } catch {
    return false;
  }
}

function writeLeft(left) {
  unsaved = writeKey(LEFT, left && JSON.stringify(left)) ? null : left;
}

function readLeft() {
  try {
    const left = JSON.parse(readKey(LEFT) || "null");
    return left && typeof left === "object" ? left : unsaved;
  } catch {
    return unsaved;
  }
}

// WHAT WAS ASKED IN AN ACCOUNT'S NAME ENDS WITH ITS SESSION. An answer that
// lands after the account left (signed out, expired, replaced) has nobody to go
// to: it neither resolves nor fails, so no toast, no rollback and no store of
// that person runs under the next one. And from then on until the page reloads
// (every sign-in after a departure does, `switchAccount`), this page asks and
// writes nothing more on its own: a timer armed by the first person would act
// with the second one's cookie.
let epoch = 0;
let gone = false;
const endListeners = new Set();

export const sessionEpoch = () => epoch;
export const sessionGone = () => gone;
/** Called at the instant the account leaves, before anything else changes. */
export function onSessionEnd(fn) {
  endListeners.add(fn);
  return () => endListeners.delete(fn);
}
function endSession() {
  epoch += 1;
  gone = true;
  for (const fn of endListeners) {
    try {
      fn();
    } catch {}
  }
}
/** A promise for nobody. */
export const unanswered = () => new Promise(() => {});
/** Runs `work` for the account signed in now; it settles only while it still is. */
export function duringSession(work) {
  if (gone) return unanswered();
  const mine = epoch;
  return Promise.resolve(work()).then(
    (value) => (mine === epoch ? value : unanswered()),
    (error) => {
      if (mine !== epoch) return unanswered();
      throw error;
    }
  );
}

// The person is leaving: said BEFORE the server is told and before the shell
// lets go of the account, so a 401 landing meanwhile is not read as an expiry.
export function leaveAccount({ told = false } = {}) {
  writeLeft({ owner, told });
  if (owner) endSession();
}
export function signOutPending() {
  const left = readLeft();
  return !!left && !left.told;
}
export function signOutTold() {
  const left = readLeft();
  if (left) writeLeft({ ...left, told: true });
}
// The server still names somebody although this device signed out: the sign-out
// is to be told again. False when there was none.
export function signOutUndone() {
  const left = readLeft();
  if (left) writeLeft({ ...left, told: false });
  return !!left;
}
// A new session was opened: the sign-out before it is history.
export function signedIn() {
  writeLeft(null);
}

let bootOwner = accountOwner(savedUser());
let bootPurge = null; // an account whose data the page found and dropped at boot
if (!REMOTE) {
  const last = readKey(LAST);
  const left = readLeft();
  if (left && left.owner && (left.owner === bootOwner || (!bootOwner && left.owner === last))) {
    bootPurge = left.owner;
    bootOwner = null;
    removeSaved();
    writeKey(LAST, null);
  } else if (bootOwner && last && last !== bootOwner) bootPurge = last;
  if (bootPurge) purgeLocal(bootPurge);
  if (bootOwner) writeKey(LAST, bootOwner);
}
let owner = bootOwner;
const listeners = new Set();
const suspendListeners = new Set();

// The account whose cached pages are still to be purged (lib/apicache.js).
export function purgedAtBoot() {
  return bootPurge;
}

export function savedOwner() {
  return bootOwner;
}

export function activeOwner() {
  return owner;
}

export function scopedKey(key) {
  return owner && !REMOTE ? ownerPrefix(owner) + key : null;
}

// Called while the account is still the owner, when its session expired: the
// last moment to write down what it will find again.
export function onAccountSuspend(fn) {
  suspendListeners.add(fn);
  return () => suspendListeners.delete(fn);
}

export function onOwnerChange(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

function writeSaved(user) {
  const ls = area("localStorage");
  if (!ls) return;
  try {
    ls.setItem(SAVED, JSON.stringify(user));
  } catch {}
}

function removeSaved() {
  const ls = area("localStorage");
  if (!ls) return;
  try {
    ls.removeItem(SAVED);
  } catch {}
}

function flag(name) {
  const st = area("sessionStorage") || area("localStorage");
  if (!st) return null;
  try {
    return st.getItem(name);
  } catch {
    return null;
  }
}

function setFlag(name, on) {
  const st = area("sessionStorage") || area("localStorage");
  if (!st) return;
  try {
    if (on) st.setItem(name, "1");
    else st.removeItem(name);
  } catch {}
}

function adoptLegacy() {
  const ls = area("localStorage");
  if (!ls || !owner) return;
  for (const key of PERSONAL) {
    try {
      const scoped = ownerPrefix(owner) + key;
      if (ls.getItem(scoped) !== null) continue;
      const legacy = ls.getItem(key);
      if (legacy === null) continue;
      ls.setItem(scoped, legacy);
      ls.removeItem(key);
    } catch {}
  }
}

function purgeLocal(ownerName) {
  const ls = area("localStorage");
  if (!ls || !ownerName) return;
  const prefix = ownerPrefix(ownerName);
  const doomed = [];
  try {
    const n = Number(ls.length) || 0;
    for (let i = 0; i < n; i++) {
      const key = ls.key(i);
      if (key && key.startsWith(prefix)) doomed.push(key);
    }
    for (const key of doomed) ls.removeItem(key);
    for (const key of PERSONAL) ls.removeItem(key);
    for (const key of SHARED_PERSONAL) ls.removeItem(key);
  } catch {}
  const tab = area("sessionStorage");
  if (!tab) return;
  try {
    for (const key of TAB_PERSONAL) tab.removeItem(key);
    const kept = [];
    for (let i = 0; i < (Number(tab.length) || 0); i++) kept.push(tab.key(i));
    for (const key of kept) if (key && TAB_PREFIXES.some((p) => key.startsWith(p))) tab.removeItem(key);
  } catch {}
}

// The remembered account had no id and the server now names it: same name,
// an owner no id is bound to yet.
function adopts(prev, user) {
  if (!prev || !user || user.id == null || !String(user.id)) return false;
  if (prev !== nameOwner(user)) return false;
  const pin = readPin();
  return !pin || pin.owner !== prev;
}

export function switchAccount(user) {
  const prev = owner;
  const resting = prev || readKey(LAST); // whose data this device holds
  let next = accountOwner(user);
  if (next !== resting && adopts(resting, user) && writePin(user.id, resting)) next = resting;
  if (next === prev) {
    if (user) writeSaved(user);
    // Left, then back without the shell seeing the gap: this page is spent.
    return { prev, next, action: user && gone ? "reload" : null, purged: null };
  }
  const left = readLeft();
  const expired = !next && !(left && left.owner === prev);
  if (expired) for (const fn of suspendListeners) fn();
  if (prev && !gone) endSession();
  owner = next;
  if (user) writeSaved(user);
  else removeSaved();
  const purged = resting && resting !== next && !expired ? resting : null;
  if (purged) purgeLocal(purged);
  if (!expired) writeKey(LAST, next);
  if (next) {
    if (left && left.told) signedIn();
    adoptLegacy();
  }
  const pending = flag(SWITCH) === "1";
  let action = null;
  if (prev && next) action = "reload";
  else if (prev && !next) action = "defer";
  else if (!prev && next && (pending || purged || gone)) action = "reload";
  if (action === "defer") setFlag(SWITCH, true);
  if (action === "reload") setFlag(SWITCH, false);
  for (const fn of listeners) {
    try {
      fn(next, prev);
    } catch {}
  }
  return { prev, next, action, purged };
}

adoptLegacy();
