// Which title a sideways swipe asks for, the same on every surface.
//
// NATURAL by default: the finger drags the titles, as it drags a page (left
// brings the next one in from the right). One option, « Inverser le glissement
// des titres », turns it over on this device: the finger then drags the row the
// other way round, and the DRAWING still follows the finger, because the next
// title is laid out on the left. Every surface asks this file (the phone's
// cover strip, the collapsed card), the native app asks `NzSwipe.kt` (its
// player, its card, the car mode), and test/data/swipe-direction.json holds the
// two to one table.

/**
 * @param {number} dir the finger's direction: < 0 left, > 0 right
 * @param {boolean} inverted the person's option
 * @returns {1 | -1} 1 = the next title, -1 = the previous one
 */
export function swipeStep(dir, inverted) {
  return dir < 0 !== !!inverted ? 1 : -1;
}

/** Tell the Android shell around the page, whose car mode swipes too. */
export function tellShell(inverted) {
  try {
    globalThis.NSNative?.setSwipeInverted?.(!!inverted);
  } catch {
    /* an older APK: its car mode keeps its own setting */
  }
}
