import { swipeStep } from "./swipe.js";

// The phone's collapsed player card: what a finger on it means.
//
//   tap anywhere (sleeve, title, the artists' names) → the full-screen player
//   swipe up (a short pull or a quick flick)          → the full-screen player
//   swipe left                                        → « Suivant »
//   swipe right                                       → « Précédent »
//   (the other way round with the person's option, lib/swipe.js)
//
// The convention is the established apps' own: Spotify's Now Playing bar (swipe
// left skips, right goes back), YouTube Music's miniplayer (left/right for
// next/previous, up opens the player; it dropped swipe-down to keep the gestures
// apart) and Apple Music's MiniPlayer since iOS 26.1 (left = next, right =
// previous, a light haptic on the change). The native app's `MiniGesture.kt`
// holds the same table with the same numbers in dp.
//
// The axis is decided ONCE, by the dominant one past a small slop (the track
// row's AXIS_LOCK): a sideways swipe never opens the player and a vertical one
// never skips. Nothing here waits for a second tap, so a single tap is never
// delayed — the decision runs on pointerup, the tap is the browser's own click.
//
// Pure: no DOM, no store. `PlayerBar.svelte` feeds it the finger's travel and
// release speed (`lib/gesture.js#tracker`), and `test/minigesture.test.mjs`
// holds the table.

export const MINI = Object.freeze({
  /** px a finger may wander before a gesture commits to an axis. */
  SLOP: 10,
  /** A pull up of this much past the slop opens the player (native: 16 dp). */
  OPEN_PX: 16,
  /** …or an upward flick at this speed, px/ms (native: 400 dp/s). */
  OPEN_V: 0.4,
  /** A sideways travel past the slop that changes the title (the row swipe's 64 px). */
  SKIP_PX: 64,
  /** …or a sideways flick at this speed, px/ms (the row swipe's 0.6). */
  SKIP_V: 0.6,
  /** How far the sleeve and the names may follow the finger, band included. */
  MAX_FOLLOW: 88,
  /** The share of the travel past SKIP_PX the content still follows. */
  BAND: 0.35,
  /** How much the content fades at the far end of its follow. */
  FADE: 0.4,
});

/**
 * The axis once the finger has left the slop; `null` while it is inside it.
 * A perfect diagonal is vertical: a skip needs a clearly sideways finger.
 * @param {number} dx @param {number} dy @param {number} [slop]
 * @returns {"x" | "y" | null}
 */
export function miniAxis(dx, dy, slop = MINI.SLOP) {
  if (Math.abs(dx) <= slop && Math.abs(dy) <= slop) return null;
  return Math.abs(dx) > Math.abs(dy) ? "x" : "y";
}

/**
 * What a released gesture asks for. `pastX`/`pastY` are the travel BEYOND the
 * slop (what the content followed), `vx`/`vy` the release speed in px/ms,
 * positive right and down. Distance OR a flick; a clear flick BACK cancels even
 * past the distance (the finger changed its mind — the sheet's own rule).
 * @param {{axis: "x" | "y" | null, pastX?: number, pastY?: number, vx?: number, vy?: number, inverted?: boolean}} g
 * @returns {"next" | "prev" | "open" | null}
 */
export function miniRelease({ axis, pastX = 0, pastY = 0, vx = 0, vy = 0, inverted = false }, m = MINI) {
  if (axis === "x") {
    const dir = pastX !== 0 ? Math.sign(pastX) : Math.sign(vx);
    if (dir === 0) return null;
    const along = vx * dir;
    if (along <= -m.SKIP_V) return null;
    if (Math.abs(pastX) >= m.SKIP_PX || along >= m.SKIP_V) return swipeStep(dir, inverted) > 0 ? "next" : "prev";
    return null;
  }
  if (axis === "y") {
    const up = -pastY;
    const upSpeed = -vy;
    if (upSpeed <= -m.OPEN_V) return null;
    if (up >= m.OPEN_PX || upSpeed >= m.OPEN_V) return "open";
    return null;
  }
  return null;
}

/**
 * How far the content follows a sideways travel of `past` px: 1:1 up to the
 * commit distance, then a rubber band, capped.
 * @param {number} past
 */
export function miniFollow(past, m = MINI) {
  const a = Math.abs(past);
  const band = a <= m.SKIP_PX ? a : m.SKIP_PX + (a - m.SKIP_PX) * m.BAND;
  return Math.sign(past) * Math.min(band, m.MAX_FOLLOW) || 0;
}

/** The content's opacity at a follow of `x` px. */
export function miniFade(x, m = MINI) {
  return 1 - m.FADE * Math.min(1, Math.abs(x) / m.MAX_FOLLOW);
}
