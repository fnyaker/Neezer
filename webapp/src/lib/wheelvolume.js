// The wheel over the volume moves it, without aiming at the thumb.
import { get } from "svelte/store";
import { player } from "./stores.js";

const NOTCH = 100; // px a wheel's notch scrolls; a trackpad sends fractions of it
const STEP = 0.05; // of the whole range, per notch
const LINE = 33; // px in a line, for the browsers that count in lines

/** The level after a wheel event: up is louder, a muted output starts from 0. */
export function wheelLevel(level, { deltaY, deltaMode = 0 }) {
  const notches = Math.max(-2, Math.min(2, (deltaY * (deltaMode ? LINE : 1)) / NOTCH));
  return Math.max(0, Math.min(1, Math.round((level - notches * STEP) * 1000) / 1000));
}

export function wheelVolume(node) {
  const onWheel = (e) => {
    if (e.ctrlKey || !e.deltaY) return; // a pinch zooms, a sideways swipe is not ours
    e.preventDefault();
    const { volume, muted } = get(player);
    const level = muted ? 0 : volume;
    const next = wheelLevel(level, e);
    if (next !== level) player.setVolume(next);
  };
  node.addEventListener("wheel", onWheel, { passive: false });
  return { destroy: () => node.removeEventListener("wheel", onWheel) };
}
