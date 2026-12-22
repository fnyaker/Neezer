// The choice a sheet was last used with (the format of an export, of a shared
// clip), kept per account on this device: whoever takes FLAC takes FLAC again.
// Only what the person tapped is kept, and it is believed only while it is
// still offered. Nothing that lends or publishes something belongs here: a
// link's rights and duration start from the careful default every time.
import { scopedKey } from "./account.js";

const KEY = "ui.lastChoice";

function readAll() {
  try {
    const all = JSON.parse(localStorage.getItem(scopedKey(KEY)) || "{}");
    return all && typeof all === "object" && !Array.isArray(all) ? all : {};
  } catch {
    return {};
  }
}

/** The kept choice of `name` when `offered` still has it, else `fallback`. */
export function lastChoice(name, offered, fallback = null) {
  const kept = readAll()[name];
  return offered.includes(kept) ? kept : fallback;
}

/** Keeps `value` for `name` and hands it back, so a click can set and keep at once. */
export function keepChoice(name, value) {
  const key = scopedKey(KEY);
  if (!key) return value;
  try {
    localStorage.setItem(key, JSON.stringify({ ...readAll(), [name]: value }));
  } catch {
    /* a full storage loses the choice, nothing else */
  }
  return value;
}
