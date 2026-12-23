// SPECTRE — the spectrum as one groove of light.
//
// The most literal picture in the catalogue, and the one where fashion shows
// most. It used to be glass tubes: a rim light down each edge, a specular
// stripe, a hot top, hairline peak caps hanging above, a mirror-polished floor
// reflecting it all — every one of them a 2005 idea, and together they read as
// a media player from that year. The capsules that replaced them were honest
// but thin, evenly spaced and evenly coloured: a generic equaliser in a nicer
// dress. This is the Sillon version, and what it is made of is:
//
//   THE SHAPE. One capsule per band, fully rounded and mirrored about its axis
//   as ONE shape (two rounded bars meeting in the middle drew a dark pinch
//   along the axis). They are THICK now — one per 16 CSS px rather than one per
//   seven — so a band reads as a bead of light rather than a hairline, with a
//   gap you can see. The width follows the level: a quiet band is a dot, a loud
//   one swells into a lozenge, and the low end swells on the kick.
//   THE BREATH. At rest the row is never frozen: a slow wave, one cycle per bar,
//   travels along the bands so a breakdown is a groove breathing, not fifty
//   dead dashes. It is a clock in BEATS (uClock.x), and prefers-reduced-motion
//   holds it still.
//   THE COLOUR. The palette's, everywhere. Full screen the row is the sleeve's
//   OWN colours, walked left to right: `uZone` is the artwork's vertical zones
//   (lib/coverpalette.js through palette.js#zones), so the bass end takes the
//   colour of the cover under it and the treble takes the cover's other end. No
//   artwork, or a palette source that is not the cover, falls back to the
//   palette's low -> high walk (`pal`). Along each capsule: a pale, hot core on
//   the axis and the band's own colour warmed at the tips. The bloom does the
//   halo; nothing is painted on to fake one. In the PLAYER'S STRIP the same
//   colours are PRINTED FLAT, one per bead (the driver computes them: row.js),
//   with no core, no warm tip and no brightness that follows the level. Until
//   2026-12-22 the strip was the theme's accent whatever the palette said: white
//   bars under a red sleeve on the Pochette theme. The accent is now what a
//   title with no sleeve gets.
//   THE LEVEL. The heights are the core's own (rhythm/src/viz_bars.rs, through
//   BarsCore), the very numbers the canvas twin and the native players draw: how
//   far a band stands from its own recent past, so a quiet or a crushed title
//   moves as much as an open one. They used to be levelled a second time here,
//   in the shader, by other constants.
//   THE WEIGHT. The low register is the subject: the sub's own envelope
//   (uPump.x) adds light behind the bass end and fattens those bands, so the
//   drop lands in the body before it is seen in the tips.
//   THE TRAIL. No peak caps. The core's slow-falling peak of each band is drawn
//   as a faint extension of the capsule, an afterglow. The strip does not draw
//   it: over a player's artwork that ghost read as a smudge.
//
// NO FIELD, NO FRAME. Full screen used to lay a deep palette-tinted room behind
// the row, with the light the row cast along its own axis. That field WAS the
// rectangle the critique saw sitting on the artwork: the app has one blurred
// backdrop and the bars are a row of light over it, nothing else. So the world
// now writes COLOUR AND ALPHA everywhere — the beads, their afterglow, and
// nothing in between — and the page's own backdrop shows through. There is no
// vignette, no border and no glow layer of this world's. Full screen the
// engine's bloom is the only halo; the STRIP has none at all (a bloom over a
// transparent canvas becomes alpha in the final pass, i.e. a veil the width of
// the strip — the band that used to sit behind the row), and eco is off.
//
// ON PAPER. Papier's player scrim is cream, not near-black, so a lemon row
// there is 1.02:1 and disappears: the strip's colours are taken down to an ink
// there (row.js#legible). A full-screen row stays the light one, because the
// screen it is on (the projector, the settings preview) is a dark field on every
// theme.
//
// Full screen the row runs along the middle of the frame; with the artwork in
// front, one row fills the band under it and one the band above, so they frame
// it instead of growing up behind it. In the player's strip (the `strip`
// layout) the row sits nearer the edges of its 40-64 px band.
//
// Parameters:
//   width    capsule width as a share of its pitch   trail  the afterglow
//   pitch    CSS px per band in the strip (fewer, rounder capsules = larger)

import { BarsCore } from "../core.js";
import { accentShare, beadColour, parseHex, rowGain } from "../row.js";

// A row of texels for the heights (level, peak), a row for the strip's colours
// (red-green, then blue: the texture has two channels, so two texels a bead).
const MAX_BEADS = 128;

export default {
  id: "spectrum",
  uses: ["sdf"],
  params: { width: 0.64, trail: 1, pitch: 16 },
  data: { width: MAX_BEADS * 2, height: 2 },
  // No lens fringe: on thin light lines it reads as a colour-fringed LCD, and
  // on a 40 px strip it split every capsule into three. `transparent` says this
  // world writes its own coverage instead of an opaque field: the engine grades
  // it as premultiplied light, so whatever the page puts behind the canvas is
  // what the row sits on.
  look: { exposure: 1, bloom: 1.0, threshold: 0.68, saturation: 1.08, ca: 0, transparent: true },

  fragment: `
// A capsule of half width w and half height h (h >= w), centred on the origin.
float capsule(vec2 q, float w, float h) {
  return sdRound2(q, vec2(w, max(h, w)), w);
}

// The warm end of a band's colour: the band's own hue pushed through a warm
// gel, not a second palette. It is what makes the tips read as light that went
// through something, the way the canvas post pass grades its halo.
vec3 warmTip(vec3 c) {
  return mix(c, c * vec3(1.16, 1.0, 0.72) * 1.12, 0.45);
}

// The sleeve's zones arrive as sRGB; the engine's light is linear, and the
// palette's own colours arrive luminance-normalised so a pale sleeve and a dark
// one expose the same. The zones do the same, to the same 0.26 the block uses.
vec3 coverLight(vec3 c) {
  vec3 l = vec3(
    c.r <= 0.04045 ? c.r / 12.92 : pow((c.r + 0.055) / 1.055, 2.4),
    c.g <= 0.04045 ? c.g / 12.92 : pow((c.g + 0.055) / 1.055, 2.4),
    c.b <= 0.04045 ? c.b / 12.92 : pow((c.b + 0.055) / 1.055, 2.4));
  return l * clamp(0.26 / max(luma(l), 1e-4), 0.5, 3.5);
}

// The colour at a band's position across the row: the cover's own zone under
// it when there is one, else the palette's walk. Seven zones, six spans.
vec3 zoneAt(float t) {
  if (uZoneOK < 0.5) return pal(t);
  float x = clamp(t, 0.0, 1.0) * 6.0;
  float i = min(floor(x), 5.0);
  vec3 a = uZone[int(i)].rgb;
  vec3 b = uZone[int(i) + 1].rgb;
  return coverLight(mix(a, b, x - i));
}

void main() {
  vec2 frag = gl_FragCoord.xy;
  bool strip = uCtl.z > 0.5;
  float N = max(8.0, uS0.w);
  float pitchPx = uRes.x / N;
  float bi = clamp(floor(frag.x / pitchPx), 0.0, N - 1.0);
  float f = (bi + 0.5) / N;
  // The bead's height and its slow-falling peak, levelled by the core.
  vec2 lp = texelFetch(uData, ivec2(int(bi), 0), 0).xy;
  float v = min(1.0, lp.x * uS0.x);
  // Where the row runs: its axis and how far a capsule may reach from it, in
  // pixels, so the edges are anti-aliased at any size.
  float axis = 0.5 * uRes.y;
  float reach = strip ? 0.5 * uRes.y - 1.5 : 0.31 * uRes.y;
  if (!strip && uHole.z > 0.0) {
    // With the artwork in front: the band under it and the band above it,
    // each with its own row, when both have room for one.
    float below = (0.5 + 0.5 * uHoleR.z) * uRes.y;
    float above = (0.5 + 0.5 * (uHole.y + uHole.w + 0.03)) * uRes.y;
    float lo = below - 0.04 * uRes.y;
    float hi = 0.96 * uRes.y - above;
    if (min(lo, hi) > 0.1 * uRes.y) {
      bool upper = frag.y > 0.5 * (below + above);
      axis = upper ? above + 0.5 * hi : 0.04 * uRes.y + 0.5 * lo;
      reach = 0.46 * (upper ? hi : lo);
    }
  }

  // The low end is the subject. The sub's own cone (uPump.x) and any kick
  // weight the bands near the bottom of the spectrum...
  float low = pow(1.0 - f, 2.2);
  float kick = uHit.x * (0.55 + 0.45 * uHit.y);
  float sub = 0.6 * uPump.x + 0.4 * uHit.y;
  float weight = clamp(0.65 * kick + 0.7 * sub, 0.0, 1.0) * low;
  float vv = clamp(v + weight * 0.22 * (0.4 + 0.6 * v), 0.0, 1.0);

  // A band's width follows its level and its register: the bass is a lozenge,
  // the treble a needle, and a loud band swells — a quiet one is a dot. The low
  // end fattens on the kick, which is the difference between an equaliser and
  // a body.
  float taper = mix(1.06, 0.8, smoothstep(0.0, 1.0, f));
  float wBase = pitchPx * P_WIDTH * 0.5;
  float halfW = min(wBase * taper * (0.88 + 0.22 * smoothstep(0.0, 0.9, vv) + 0.18 * weight), pitchPx * 0.46);
  // At rest, a slow wave — one cycle per bar — travels along the row, so a
  // quiet passage breathes rather than freezing into dashes. In BEATS, and
  // held still under prefers-reduced-motion.
  float breath = uCtl.y > 0.5 ? 0.0 : sin(TAU * (uClock.x * 0.25 + f * 0.55));
  float rest = 1.0 - 0.65 * smoothstep(0.05, 0.7, vv);
  float minHalf = halfW * (1.0 + 0.46 * (0.5 + 0.5 * breath) * rest);
  float hh = max(minHalf, vv * reach);

  float cx = (bi + 0.5) * pitchPx;
  vec2 q = vec2(frag.x - cx, frag.y - axis);
  float sd = capsule(q, halfW, hh);
  float cover = clamp(0.5 - sd, 0.0, 1.0);
  float along = clamp(abs(q.y) / max(hh, 1.0), 0.0, 1.0);
  if (strip) {
    // PRINTED: the driver's colour for this bead, in display sRGB, which the
    // engine's final pass writes out ungraded (look.flat).
    int k = int(bi) * 2;
    vec2 rg = texelFetch(uData, ivec2(k, 1), 0).xy;
    emitA(vec3(rg, texelFetch(uData, ivec2(k + 1, 1), 0).x), cover);
    return;
  }

  vec3 base = zoneAt(f);
  // The warm end of the capsule, also read by the afterglow.
  vec3 tip = warmTip(base);
  // The band's own colour at this position across the row, and along each
  // capsule: hot core at the axis, the band's colour warmed at the tips.
  vec3 core = mix(base, vec3(1.0), 0.45);
  vec3 body = mix(core, tip, smoothstep(0.0, 1.0, along));
  body *= (0.62 + 0.68 * vv + 0.6 * weight + 0.18 * uHit2.w);
  // The tips melt into the bloom instead of ending on a hard edge.
  body *= 1.0 - 0.14 * smoothstep(0.72, 1.0, along);
  // A quiet band is a little translucent, a loud one solid: the row reads as
  // light over the artwork rather than stickers on it.
  float aBody = cover * (0.82 + 0.18 * smoothstep(0.0, 0.5, vv));

  // The afterglow: the core's peak, which hangs and falls. Zeroed in eco
  // (P_TRAIL).
  float cap = min(1.0, lp.y * uS0.x);
  float hg = max(minHalf, cap * reach);
  float ghost = clamp(0.5 - capsule(q, halfW, hg), 0.0, 1.0) * (1.0 - cover);
  vec3 g = mix(tip, base, 0.5) * (0.45 + 0.55 * cap);
  float ga = ghost * 0.2 * P_TRAIL;
  // The ghost hangs BEHIND the bead and never inside it, so the two layers
  // resolve as one straight colour and one coverage — what the engine's final
  // pass expects of a transparent world.
  float k2 = ga * (1.0 - aBody);
  float outA = aBody + k2;
  vec3 outC = (body * aBody + g * k2) / max(outA, 1e-4);

  // No field, no spill, no halo behind the row: the page's backdrop is the
  // picture this light is drawn on. Alpha is the row's own coverage.
  emitA(outC * uEnergy, outA);
}
`,

  create({ preset, state, flash, params, opts, data, core }) {
    const rb = core ? new BarsCore(core) : null;
    const src = new Float32Array(MAX_BEADS * 2 * 2 * 2);
    const COLOURS = MAX_BEADS * 2 * 2;
    const bead = [0, 0, 0];
    let accent = null;
    let accentOf = null;
    let share = null;
    let beads = 0;
    // Read from the second frame on (see pulse.js): a world created after a
    // drop must not flash for it.
    let drop = null;
    const ceiling = Math.min(MAX_BEADS, Math.max(24, preset.bars || 64));
    const pitch = Math.max(6, params?.pitch ?? 16);
    return {
      // Every analysis frame: the bands through the core, at its own rate.
      hear(frame, dt) {
        if (!rb || !beads || !frame.bands) return;
        rb.update(frame.bands, frame.features?.level || 0, dt);
      },
      step(dt, m, c) {
        // As many bands as the frame has room for, at a CONSTANT pitch in CSS
        // pixels: one per `pitch` in the strip, one per 20.5 full screen. A
        // row of beads is a physical width on any display, and the count is
        // stable while the window does not change. Always under the tier's
        // ceiling, so a smaller device draws fewer beads, not thinner ones.
        const aspect = c.aspect || 16 / 9;
        const width = c.width || aspect * 100;
        const strip = opts?.layout === "strip";
        const want = strip ? width / pitch : width / 20.5;
        const n = Math.round(Math.min(ceiling, Math.max(18, want)));
        state[3] = n;
        state[0] = rowGain(opts?.intensity);
        if (rb && data) {
          if (n !== beads) {
            beads = n;
            rb.count(n);
          }
          const smooth = rb.smooth;
          const peaks = rb.peaks;
          for (let i = 0; i < n; i++) {
            src[i * 2] = smooth[i];
            src[i * 2 + 1] = peaks[i];
          }
          const pal = c.pal;
          if (strip && pal) {
            if (opts.solid !== accentOf) {
              accentOf = opts.solid;
              accent = parseHex(accentOf);
            }
            share = accentShare(share, pal, !!accent, dt);
            for (let i = 0; i < n; i++) {
              beadColour(pal, i / (n - 1), !!opts.light, bead);
              if (share > 0 && accent) for (let k = 0; k < 3; k++) bead[k] += (accent[k] - bead[k]) * share;
              const at = COLOURS + i * 4;
              src[at] = bead[0];
              src[at + 1] = bead[1];
              src[at + 2] = bead[2];
            }
          }
          data.src = src;
          data.dirty = true;
        }
        if (drop === null) drop = m.stamp.drop;
        else if (m.stamp.drop !== drop) {
          drop = m.stamp.drop;
          flash(0.5);
        }
      },
      dispose() {
        rb?.free();
      },
    };
  },
};
