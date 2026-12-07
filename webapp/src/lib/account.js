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

const bootOwner = accountOwner(savedUser());
let owner = bootOwner;
const listeners = new Set();

export function savedOwner() {
  return bootOwner;
}

export function activeOwner() {
  return owner;
}

export function scopedKey(key) {
  return owner && !REMOTE ? ownerPrefix(owner) + key : null;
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
  let next = accountOwner(user);
  if (next !== prev && adopts(prev, user) && writePin(user.id, prev)) next = prev;
  if (next === prev) {
    if (user) writeSaved(user);
    return { prev, next, action: null };
  }
  owner = next;
  if (user) writeSaved(user);
  else removeSaved();
  if (prev) purgeLocal(prev);
  if (next) adoptLegacy();
  const pending = flag(SWITCH) === "1";
  let action = null;
  if (prev && next) action = "reload";
  else if (prev && !next) action = "defer";
  else if (!prev && next && pending) action = "reload";
  if (action === "defer") setFlag(SWITCH, true);
  if (action === "reload") setFlag(SWITCH, false);
  for (const fn of listeners) {
    try {
      fn(next, prev);
    } catch {}
  }
  return { prev, next, action };
}

adoptLegacy();
