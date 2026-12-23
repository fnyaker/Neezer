// The spectrum bars, rebuilt on the precise band data.
//
// What a bar shows is how far its band stands from its own recent past, so a
// quiet title and a crushed one move as much as an open one — see the Rust for
// the reasoning and the numbers.
//
// THE LEVELLING IS RUST (webapp/rhythm/src/viz_bars.rs, through
// lib/viz/core.js): the grouping, the base and the spread, the level against its
// recent peak, the envelopes and the caps. This file draws what it computed,
// times the person's intensity (row.js) and nothing else.
//
// THE PICTURE IS THE SILLON ONE (`worlds/spectrum.js` is its GL twin): thick
// capsules at a constant pitch, the bass end wider than the treble, a slow
// breath in beats at rest, a pale core on the axis and the band's colour warmed
// toward the tips. The 2D path is what a device without WebGL2 gets, so it is
// drawn with flat fills — no gradient object, no shadowBlur per bar, no
// allocation in the loop — and its halo comes from post.js exactly as before.
//
// NO FIELD AND NO FRAME. The row is drawn on a CLEARED canvas: what sits behind
// it — the player's blurred cover, the projector's own backdrop — is the
// picture, and a `fillRect` of a deep palette-tinted field was exactly the
// rectangle the critique saw sitting on the artwork. The app has ONE blurred
// layer (the backdrop's), and this scene adds neither a background, nor a
// border, nor a blur of its own.
//
// AND ITS COLOURS ARE THE COVER'S — FULL SCREEN. `pal.colourAt(t)` walks the
// sleeve's own vertical zones when the palette's source is the cover (see
// palette.js), so the bass end is coloured by the left of the artwork and the
// treble by its right; with no artwork — or another palette source — the row
// keeps the palette's low -> high walk, which is what the parity oracle pins.
//
// IN THE PLAYER'S STRIP A BEAD IS ONE FLAT COLOUR, AND THE PALETTE CHOOSES IT.
// One fill per capsule: no inner fill, no axis core, no peak ghost. The colour
// is the sleeve's zone (or the chosen palette's walk) moved in luminance until
// it reads on the scrim (row.js#legible). Until 2026-12-22 the strip took the
// theme's accent whatever the palette said — white on the Pochette theme — so
// « Palette : Pochette » drew white bars under a red sleeve. The accent
// (`opts.solid`) is now only what a title with no sleeve gets, and what the row
// starts from while the sleeve is decoded; it eases into the colours.
//
// ECO. `opts.eco` draws the same row in one flat fill per bead: no inner
// gradient, no axis core, no peak ghost, no breath. Same heights, same colours,
// no finish — and the host runs no post pass over it.

import { clamp, hsl, roundRect } from "../util.js";
import { BarsCore, vizCore } from "../core.js";
import { accentShare, beadColour, css, parseHex, rowGain } from "../row.js";

// One cycle of breath every four beats — a bar at four-four.
const BREATH_BEATS = 4;
const TAU = Math.PI * 2;

export function createBarsScene(opts = {}) {
  const layout = opts.layout || "strip"; // "strip" (centred) | "full" (grounded)
  let reduced = !!opts.reducedMotion;
  // Papier's player scrim is cream: the transparent strip draws ink there so
  // the row keeps its contrast. Full screen is a dark room on every theme (the
  // projector's own page), so only the strip takes the ink path.
  let light = !!opts.light;
  // The theme's readable accent, for the strip of a title with no sleeve. Null
  // when the host could not measure one.
  let solid = parseHex(opts.solid);
  // How much of a bead is that accent (row.js#accentShare).
  let share = null;
  let since = 0;
  let intensity = opts.intensity ?? 0.7;
  // Energy saving: the row, flat. See the header.
  let eco = !!opts.eco;
  const core = opts.core || vizCore();
  if (!core) throw new Error("bars: the animation core is not loaded");
  const rb = new BarsCore(core);
  let bars = 0;
  let width = 0;
  // Continuous beats, for the rest breath. The beat tracker already carries a
  // continuous position (`beatIndex + phase`), so this needs no clock of its
  // own and pauses with the music.
  let beats = 0;
  // The colour of the band being drawn — one scratch array for the whole
  // scene, so a frame allocates nothing.
  const zl = [0, 0, 0];
  const bead = [0, 0, 0];

  function setCount(n) {
    if (n === bars) return;
    bars = Math.min(n, rb.max);
    rb.count(bars);
  }

  function resize(w, h, preset) {
    width = w;
    // The same pitch as the GL world: one bead per 16 CSS px in the strip,
    // one per 20.5 full screen, inside the tier's ceiling. Thicker than the
    // old one-per-seven, and a constant physical width at any resolution.
    const want = clamp(Math.floor(w / (layout === "full" ? 20.5 : 16)), 18, preset.bars);
    setCount(want);
    void h;
  }

  function update(frame, dt) {
    if (!bars || !frame.bands) return;
    rb.update(frame.bands, frame.features?.level || 0, dt);
    since += dt;
    const b = frame.beat;
    if (b && Number.isFinite(b.beatIndex)) beats = b.beatIndex + (b.phase || 0);
    else beats += dt / Math.max(0.2, b?.period || 0.5);
  }

  function draw(g, w, h, pal) {
    if (!bars || !w || !h) return;
    const full = layout === "full";
    const ink = !full && light;
    // The strip: one flat shape per capsule, in the palette's colour (see the
    // header). The full-screen row keeps its layers.
    const flat = !full;
    if (flat) {
      share = accentShare(share, pal, !!solid, since);
      since = 0;
    }
    // Nothing behind the row: the canvas is cleared, never washed (see the
    // header). This is what lets the artwork's own blurred backdrop show
    // through on every layout.
    g.clearRect(0, 0, w, h);
    const bw = w / bars;
    const body = Math.max(2, Math.min(bw * 0.64, h * 0.55));
    const r = body / 2;
    const axis = h / 2;
    const reach = full ? h * 0.31 : h / 2 - 1;
    const smooth = rb.smooth;
    const peaks = rb.peaks;
    const amp = rowGain(intensity);
    const breathe = !reduced && !eco;

    for (let i = 0; i < bars; i++) {
      const t = i / (bars - 1 || 1);
      const v = Math.min(1, smooth[i] * amp);
      // The bass is a lozenge, the treble a needle; a loud band swells.
      const taper = 1.06 - 0.26 * t;
      const weight = Math.max(0, 1 - t * 2.5) * Math.min(1, v * 1.4);
      const halfW = Math.min(r * taper * (0.88 + 0.22 * Math.min(1, v / 0.9) + 0.18 * weight), bw * 0.46);
      const breath = breathe ? Math.sin(TAU * (beats / BREATH_BEATS + t * 0.55)) : 0;
      const rest = 1 - 0.65 * clamp((v - 0.05) / 0.65, 0, 1);
      const minHalf = halfW * (1 + 0.46 * (0.5 + 0.5 * breath) * rest);
      const half = Math.max(minHalf, v * reach);
      const x = i * bw + (bw - halfW * 2) / 2;
      // THE STRIP: one flat shape, and nothing else. No second fill, no axis
      // core, no peak — the cheapest row there is.
      if (flat) {
        beadColour(pal, t, ink, bead);
        if (share > 0 && solid) for (let k = 0; k < 3; k++) bead[k] += (solid[k] - bead[k]) * share;
        g.fillStyle = css(bead);
        roundRect(g, x, axis - half, halfW * 2, half * 2, halfW);
        g.fill();
        continue;
      }
      // The band's colour: the sleeve's zone under this position when the
      // palette is walking the cover, else the palette's own low -> high walk
      // (so the low end and the top end stay visibly different registers).
      let hue = pal.low + (pal.high - pal.low) * t;
      let sat = pal.sat;
      let val = pal.light;
      if (pal.colourAt && pal.colourAt(t, zl)) {
        hue = zl[0];
        sat = zl[1];
        val = zl[2];
      }
      const ph = Math.max(minHalf, Math.min(1, peaks[i] * amp) * reach);
      if (!eco && ph > half + 1.5) {
        g.fillStyle = hsl(hue + 12, sat * 0.9, val, 0.16);
        roundRect(g, x, axis - ph, halfW * 2, ph * 2, halfW);
        g.fill();
      }
      // The capsule's own gradient, in two fills: a warm rim, then the lit
      // body inside it. Flat colours on purpose — a gradient object per bar
      // per frame is garbage the fallback cannot afford.
      g.fillStyle = hsl(hue + 14, sat, Math.min(0.9, val - 0.01), 0.92);
      roundRect(g, x, axis - half, halfW * 2, half * 2, halfW);
      g.fill();
      // Eco stops there: one flat shape per band is the whole object.
      if (eco) continue;
      const inset = Math.min(1.4, halfW * 0.3);
      const iw = halfW * 2 - inset * 2;
      const ih = half * 2 - inset * 2;
      if (iw > 0.6 && ih > 0.6) {
        g.fillStyle = hsl(hue, sat * 0.85, Math.min(0.92, val + 0.1 + 0.22 * v), 0.74 + 0.26 * Math.min(1, v / 0.6));
        roundRect(g, x + inset, axis - half + inset, iw, ih, Math.max(0.5, halfW - inset));
        g.fill();
      }
      // A pale bead on the axis — the hot core, not a specular stripe.
      const coreH = Math.max(1, Math.min(half, halfW * 1.7));
      g.fillStyle = hsl(hue, sat * 0.3, 0.9, 0.2 + 0.3 * Math.min(1, v / 0.6));
      roundRect(g, x + inset, axis - coreH, Math.max(0.6, halfW * 2 - inset * 2), coreH * 2, Math.max(0.5, halfW - inset));
      g.fill();
    }
  }

  // The OS setting can change while a scene is on screen; the Visualizer pushes
  // it into the live scene rather than rebuilding one.
  function setOptions(next = {}) {
    if (next.reducedMotion != null) reduced = !!next.reducedMotion;
    if (next.light != null) light = !!next.light;
    if (next.eco != null) eco = !!next.eco;
    if (typeof next.solid === "string") solid = parseHex(next.solid);
    if (typeof next.intensity === "number") intensity = next.intensity;
  }

  function dispose() {
    rb.free();
  }

  return {
    resize, update, draw, setOptions, dispose,
    get bars() { return bars; },
    get level() { return rb.level; },
  };
}
