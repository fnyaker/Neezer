// A long press on iPhone and iPad opens what a right click opens.
//
// WebKit on iOS never sends `contextmenu` for a finger held down (WebKit bugs
// 213953 and 202143), and a phone's rows have no « … »: a title's menu could not
// be reached there at all. Every surface with a menu already listens to
// `contextmenu`, so this sends that very event, from ONE listener on the
// document, and no component knows about it.
//
// The shape is the established one: Leaflet's Map.TapHold (Safari only, a
// simulated `contextmenu`, the click after it prevented), Radix's ContextMenu
// (a native `contextmenu` clears the timer: « some platforms already fire
// it »), Base UI and React Aria (500 ms; Base UI cancels past 10 px or at a
// second finger).
//
// Only a surface that says it has a menu is held: `aria-haspopup="menu"`, or
// `data-hold` where that role would lie (a header band). The same two selectors
// carry `user-select: none` and `-webkit-touch-callout: none` in app.css, so a
// text anywhere else keeps its own long press (select, copy).
// `test/longpress.test.mjs` holds that every `on:contextmenu` wears one.

export const HOLD = Object.freeze({ MS: 500, SLOP: 10 });
export const HOLD_SELECTOR = '[aria-haspopup="menu"], [data-hold]';

/** iOS/iPadOS WebKit, whatever the browser's name: the only engine with
 *  `GestureEvent`, on a device with a touch screen (a Mac has none). */
export function needsLongPress(win = window) {
  return "GestureEvent" in win && (win.navigator?.maxTouchPoints || 0) > 0;
}

export function installLongPress(doc = document, win = window) {
  if (!needsLongPress(win)) return () => {};
  let timer = null;
  let from = null; // { x, y, target }
  let held = false; // the menu was asked for, the finger is still down

  function disarm() {
    clearTimeout(timer);
    timer = null;
    from = null;
  }

  function fire() {
    const press = from;
    disarm();
    if (!press || !press.target.isConnected) return;
    const event = new win.MouseEvent("contextmenu", {
      bubbles: true,
      cancelable: true,
      view: win,
      button: 2,
      clientX: press.x,
      clientY: press.y,
    });
    // Consumed (a menu opened): what is left of this touch belongs to nobody.
    held = !press.target.dispatchEvent(event);
  }

  function onStart(e) {
    disarm();
    held = false;
    if (e.touches.length !== 1) return;
    const target = e.target;
    if (!target?.closest?.(HOLD_SELECTOR) || target.closest("input, textarea, select")) return;
    const t = e.touches[0];
    from = { x: t.clientX, y: t.clientY, target };
    timer = setTimeout(fire, HOLD.MS);
  }

  function onMove(e) {
    if (held) {
      // The menu is up: the row under it neither swipes nor scrolls.
      e.stopPropagation();
      if (e.cancelable) e.preventDefault();
      return;
    }
    if (!from) return;
    const t = e.touches[0];
    if (e.touches.length !== 1 || Math.abs(t.clientX - from.x) > HOLD.SLOP || Math.abs(t.clientY - from.y) > HOLD.SLOP)
      disarm();
  }

  function onEnd(e) {
    disarm();
    if (!held || e.touches.length) return;
    held = false;
    // No click after it: it would play the title, or close the menu it opened.
    if (e.cancelable) e.preventDefault();
  }

  // The scroller under the finger moved (a fling it just stopped).
  function onScroll(e) {
    if (from && e.target?.contains?.(from.target)) disarm();
  }

  // An engine that does send it (a future iOS): its own event wins, and one
  // that comes after ours is the same press said twice.
  function onNative(e) {
    if (!e.isTrusted) return;
    disarm();
    if (!held) return;
    e.preventDefault();
    e.stopPropagation();
  }

  const on = [
    ["touchstart", onStart, { capture: true, passive: true }],
    ["touchmove", onMove, { capture: true, passive: false }],
    ["touchend", onEnd, { capture: true, passive: false }],
    ["touchcancel", onEnd, { capture: true, passive: true }],
    ["contextmenu", onNative, { capture: true }],
    ["scroll", onScroll, { capture: true, passive: true }],
  ];
  for (const [type, fn, opts] of on) doc.addEventListener(type, fn, opts);
  return () => {
    disarm();
    for (const [type, fn, opts] of on) doc.removeEventListener(type, fn, opts);
  };
}
