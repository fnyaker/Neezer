// What the row of bars and the player's strip share between the canvas scenes
// and the GL world: how tall « Intensité » makes the row, and which colour a
// bead of the strip has. The native player ports this file (VizDraw.kt); the
// numbers of both are held by test/data/viz-row.json.

import { approach, hslToRgb } from "./util.js";

/**
 * « Intensité » is the ROW'S HEIGHT: 0 keeps it to beads that barely stir, 1
 * lets it hit the edges. The shipped 0.7 is exactly 1, the height the levelling
 * gives. (It used to reach the bars nowhere on the web, and on Android only
 * through a level that was already clipped: the slider did nothing.)
 */
export function rowGain(intensity) {
  return 0.3 + Math.min(1, Math.max(0, intensity ?? 0.7));
}

const toLinear = (v) => (v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4));
const toSrgb = (v) => (v <= 0.0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - 0.055);

/** The luminance a bead has at least on a dark screen, at most on paper: 3:1
 *  or better against either ground, WCAG's figure for a graphic. */
export const LIT_MIN = 0.2;
export const INK_MAX = 0.16;

/**
 * The colour, moved in luminance only as far as it takes to be seen over the
 * player's scrim: toward white on a dark screen, toward black on paper. The hue
 * is the sleeve's. `rgb` is sRGB 0..1, changed in place.
 */
export function legible(rgb, light) {
  const r = toLinear(rgb[0]);
  const g = toLinear(rgb[1]);
  const b = toLinear(rgb[2]);
  const y = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  if (light) {
    if (y <= INK_MAX) return rgb;
    const k = INK_MAX / y;
    rgb[0] = toSrgb(r * k);
    rgb[1] = toSrgb(g * k);
    rgb[2] = toSrgb(b * k);
  } else {
    if (y >= LIT_MIN) return rgb;
    const k = (LIT_MIN - y) / (1 - y);
    rgb[0] = toSrgb(r + (1 - r) * k);
    rgb[1] = toSrgb(g + (1 - g) * k);
    rgb[2] = toSrgb(b + (1 - b) * k);
  }
  return rgb;
}

const zone = [0, 0, 0];

/** The palette's colour at `t` along the row, readable, into `out` (sRGB 0..1). */
export function beadColour(pal, t, light, out) {
  let hue = pal.low + (pal.high - pal.low) * t;
  let sat = pal.sat;
  let val = pal.light;
  if (pal.colourAt && pal.colourAt(t, zone)) {
    hue = zone[0];
    sat = zone[1];
    val = zone[2];
  }
  hslToRgb(hue / 360, sat, val, out);
  return legible(out, light);
}

/** "#rrggbb" as sRGB 0..1, or null. */
export function parseHex(css) {
  const m = /^#([0-9a-f]{6})$/i.exec((css || "").trim());
  if (!m) return null;
  const n = parseInt(m[1], 16);
  return [((n >> 16) & 255) / 255, ((n >> 8) & 255) / 255, (n & 255) / 255];
}

/** The part of a bead that is the theme's accent rather than the palette's: 1
 *  only while « Pochette » is chosen and no sleeve has answered. It eases, so
 *  the colours arrive with the cover instead of popping. */
export const ACCENT_TAU = 0.18;
export function accentShare(share, pal, hasAccent, dt) {
  const want = hasAccent && (pal.mode ?? "cover") === "cover" && !pal.hasZones ? 1 : 0;
  if (share == null) return want;
  const next = approach(share, want, ACCENT_TAU, dt);
  return Math.abs(next - want) < 0.004 ? want : next;
}

export function css(rgb, a = 1) {
  const c = (v) => Math.round(Math.min(1, Math.max(0, v)) * 255);
  return a >= 1 ? `rgb(${c(rgb[0])},${c(rgb[1])},${c(rgb[2])})` : `rgba(${c(rgb[0])},${c(rgb[1])},${c(rgb[2])},${a})`;
}
