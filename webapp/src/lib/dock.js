// The player docked beside the page on a wide window: when, how wide, and what
// the person chose. Pure numbers first (test/dock.test.mjs), the store after.
//
// The docked player IS the full-screen player (ImmersivePlayer's one host): this
// module only says which box it fills. docs/agents/webapp.md, « The docked player ».

import { derived, readable } from "svelte/store";
import { current, dockOpen, dockStep } from "./stores.js";
import { REMOTE, atLeast } from "./remote/mode.js";

/** From this window on there is room for the page AND the player. */
export const DOCK_MQ = "(min-width: 1800px) and (min-height: 640px)";
export const DOCK_MIN_W = 1800;
export const DOCK_MIN_H = 640;
/** The sidebar, app.css's --sidebar-w (it only narrows under 1025 px). */
const SIDEBAR = 232;
/** What the page never goes under: a 1132 px laptop's column, sidebar aside. */
export const PAGE_MIN = 900;
/** One column: the sleeve and the transport over the queue. */
export const ONE_COLUMN = 460;
/** Under this the player's two columns do not both hold (380 + 300 + margins). */
export const TWO_COLUMNS = 760;
/** From here the player takes half the window by itself. */
export const HALF_FROM = 2200;

const SHARE = [["half", 0.5], ["wide", 0.64]];

/** The widths this window offers, narrowest first: [{ id, width }]. */
export function dockSteps(w, h) {
  if (!(w >= DOCK_MIN_W) || !(h >= DOCK_MIN_H)) return [];
  const room = w - SIDEBAR - PAGE_MIN;
  const steps = [{ id: "one", width: ONE_COLUMN }];
  for (const [id, share] of SHARE) {
    const width = Math.min(Math.round(w * share), room);
    // A step nobody could tell from the one before is not a step.
    if (width >= TWO_COLUMNS && width - steps[steps.length - 1].width >= 120) steps.push({ id, width });
  }
  return steps;
}

/** The step in use: the person's, or this window's own; the widest that fits. */
export function dockPick(w, h, choice) {
  const steps = dockSteps(w, h);
  if (!steps.length) return null;
  const order = ["one", "half", "wide"];
  const want = order.includes(choice) ? choice : w >= HALF_FROM ? "half" : "one";
  return [...steps].reverse().find((s) => order.indexOf(s.id) <= order.indexOf(want)) || steps[0];
}

/** The step whose width is closest to a dragged one. */
export function nearestStep(steps, width) {
  return steps.reduce((best, s) => (Math.abs(s.width - width) < Math.abs(best.width - width) ? s : best));
}

const size = readable({ w: 0, h: 0 }, (set) => {
  if (typeof window === "undefined") return;
  const read = () => set({ w: window.innerWidth, h: window.innerHeight });
  read();
  window.addEventListener("resize", read, { passive: true });
  return () => window.removeEventListener("resize", read);
});

// A remote control on the « queue » level has no page to stand beside.
const lonely = !!REMOTE && !atLeast("read");
const OFF = { able: false, on: false, width: 0, step: null, steps: [] };

/** `able`: this window has the room; `on`: the player stands there now. */
export const dock = derived([size, dockOpen, dockStep, current], ([s, open, choice, track]) => {
  const picked = lonely ? null : dockPick(s.w, s.h, choice);
  if (!picked) return OFF;
  const on = !!open && !!track;
  return { able: true, on, width: on ? picked.width : 0, step: picked.id, steps: dockSteps(s.w, s.h) };
});

/** Tell the shell's CSS: `data-dock` and `--dock-w` on <html> (app.css). */
export function watchDock() {
  const root = document.documentElement;
  let last = -1;
  const stop = dock.subscribe(({ on, width }) => {
    if (width === last) return;
    last = width;
    if (on) root.dataset.dock = "";
    else delete root.dataset.dock;
    root.style.setProperty("--dock-w", `${width}px`);
  });
  return () => {
    stop();
    delete root.dataset.dock;
    root.style.removeProperty("--dock-w");
  };
}
