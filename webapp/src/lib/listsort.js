// The order a library list was last read in, kept per account on this device:
// the favourites sorted by artist come back sorted by artist (the native app's
// `LibraryPrefs`, the same lists). The search box is never kept: a list that
// opens filtered by yesterday's word looks like a list with titles missing.
import { scopedKey } from "./account.js";

const KEY = "ui.listSort";
const PLAIN = { sort: "default", dir: 1 };

function readAll() {
  try {
    const all = JSON.parse(localStorage.getItem(scopedKey(KEY)) || "{}");
    return all && typeof all === "object" && !Array.isArray(all) ? all : {};
  } catch {
    return {};
  }
}

/** `{ sort, dir }` of the list `name`; an order the list no longer has is not believed. */
export function readSort(name, allowed, fallback = PLAIN.sort) {
  const kept = readAll()[name];
  const sort = allowed.includes(kept?.sort) ? kept.sort : fallback;
  return { sort, dir: kept?.dir === -1 && sort === kept.sort ? -1 : 1 };
}

export function saveSort(name, sort, dir = 1) {
  const key = scopedKey(KEY);
  if (!key) return;
  const all = readAll();
  if (all[name]?.sort === sort && (all[name]?.dir || 1) === dir) return;
  all[name] = { sort, dir };
  try {
    localStorage.setItem(key, JSON.stringify(all));
  } catch {
    /* a full storage loses the order, nothing else */
  }
}
