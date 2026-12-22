// The tab says what plays, as on every web player: the title is found again
// among twenty tabs, and in the window list. A pause gives the app its name back.
import { get } from "svelte/store";
import { artistLine } from "./format.js";
import { current, player } from "./stores.js";

export const APP_TITLE = "Neezer";

export function pageTitle(track, playing) {
  if (!playing || !track?.title) return APP_TITLE;
  const who = artistLine(track);
  return who ? `${track.title} · ${who}` : track.title;
}

/** Writes on a change only: `player` also emits on every tick, and the party
 *  and shared-playlist pages name themselves while nothing plays here. */
export function followTitle(doc = document) {
  let last = APP_TITLE;
  return player.subscribe((s) => {
    const next = pageTitle(get(current), s.playing);
    if (next !== last) doc.title = last = next;
  });
}
