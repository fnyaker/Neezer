// A whole set (an album, a playlist, a show) being downloaded to the device,
// as its page's button says it: « 6/15 » while it runs, « Téléchargée » once
// every title is here. The run lives in a store and not in the page: leaving
// the screen does not stop the download, so coming back must show it running.
import { get, writable } from "svelte/store";
import { trackKey } from "./trackkey.js";

/** `kind:id` → `{ done, total }`, only while the set is downloading. */
export const setDownloads = writable({});

// The sets the person took back while they ran: the run looks between two titles.
const cancelled = new Set();
// A menu left open past the end of the run cancels nothing, not the next run.
export const cancelSet = (key) => void (get(setDownloads)[key] && cancelled.add(key));
export const isCancelled = (key) => cancelled.has(key);

export const setKey = (kind, id) => `${kind}:${id}`;

export function publishSet(key, done, total) {
  if (key) setDownloads.update((all) => ({ ...all, [key]: { done, total } }));
}

export function endSet(key) {
  if (!key) return;
  cancelled.delete(key);
  setDownloads.update(({ [key]: _over, ...rest }) => rest);
}

/**
 * What the button shows. `run` is the set's row in `setDownloads`, `kept` the
 * device's own list (`stores.js#downloads`), `more` true when the set goes on
 * past `tracks` (a show read by pages): it is then never said complete. A title
 * gone from its source cannot be downloaded: it does not hold the set back, or a
 * long list of favourites was never complete. `here` counts what is on the device.
 */
export function setState(run, tracks, kept, more = false) {
  if (run) return { phase: "busy", done: run.done, total: run.total };
  const list = tracks || [];
  let here = 0;
  let missing = 0;
  for (const t of list) {
    if (kept.has(trackKey(t))) here++;
    else if (!t.unavailable) missing++;
  }
  return { phase: !more && here > 0 && !missing ? "done" : "idle", done: 0, total: list.length, here };
}

/**
 * What the button does: nothing of the set here, it downloads; else the set's
 * menu, the same for a playlist, an album, a show and the favourites (the native
 * app's « DownloadSetSheet »): take it back while it runs, fetch the rest, fetch
 * it again in another quality, remove it. `qualities` is empty for a show.
 */
export function setMenu(state, { download, again, remove, cancel, qualities = [] }) {
  if (state.phase === "busy") return cancel ? [{ label: "Annuler le téléchargement", icon: "close", danger: true, action: cancel }] : [];
  if (!state.here) return [];
  return [
    ...(state.phase === "idle" ? [{ label: "Télécharger le reste", icon: "download", action: download }, "divider"] : []),
    ...qualities.map((q) => ({ label: `Retélécharger en ${q.label}`, icon: "refresh", action: () => again(q.id) })),
    ...(qualities.length ? ["divider"] : []),
    { label: "Retirer des téléchargements", icon: "trash", danger: true, action: remove },
  ];
}

/** The count that fits a 44 px disc: « 6/15 », then a share past 99 titles. */
export function shortCount({ done, total }) {
  return total < 100 ? `${done}/${total}` : `${Math.floor((100 * done) / total)} %`;
}
