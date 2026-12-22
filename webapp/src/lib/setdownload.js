// A whole set (an album, a playlist, a show) being downloaded to the device,
// as its page's button says it: « 6/15 » while it runs, « Téléchargée » once
// every title is here. The run lives in a store and not in the page: leaving
// the screen does not stop the download, so coming back must show it running.
import { writable } from "svelte/store";
import { trackKey } from "./trackkey.js";

/** `kind:id` → `{ done, total }`, only while the set is downloading. */
export const setDownloads = writable({});

export const setKey = (kind, id) => `${kind}:${id}`;

export function publishSet(key, done, total) {
  if (key) setDownloads.update((all) => ({ ...all, [key]: { done, total } }));
}

export function endSet(key) {
  if (!key) return;
  setDownloads.update(({ [key]: _over, ...rest }) => rest);
}

/**
 * What the button shows. `run` is the set's row in `setDownloads`, `kept` the
 * device's own list (`stores.js#downloads`), `more` true when the set goes on
 * past `tracks` (a show read by pages): it is then never said complete.
 */
export function setState(run, tracks, kept, more = false) {
  if (run) return { phase: "busy", done: run.done, total: run.total };
  const list = tracks || [];
  const all = !more && list.length > 0 && list.every((t) => kept.has(trackKey(t)));
  return { phase: all ? "done" : "idle", done: 0, total: list.length };
}

/** The count that fits a 44 px disc: « 6/15 », then a share past 99 titles. */
export function shortCount({ done, total }) {
  return total < 100 ? `${done}/${total}` : `${Math.floor((100 * done) / total)} %`;
}
