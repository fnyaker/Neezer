// The one slider's arithmetic (components/Slider.svelte): which value a hand
// means, and where the thumb is drawn while it gets there.
//
// The VALUE is never late: a volume or an equaliser band is applied the instant
// the hand asks for it. Only the DRAWING is damped: a critically damped spring
// (no overshoot, the velocity kept when the target moves), so the thumb never
// teleports: it leans after a finger, and glides on a tap, on a release between
// two stops and on a value that changed elsewhere. The native app has the same
// two constants (designsystem/Controls.kt), Compose's `spring(1f, stiffness)`.

/** Under a moving finger: 97 ms to 2 %, a lean and not a lag. */
export const FOLLOW = 3600;
/** A tap, a release, a preset, another device: 240 ms, an eased glide. */
export const GLIDE = 600;

/**
 * One step of the spring, exact for any `dt` (closed form, not integrated: a
 * dropped frame lands on the same curve). `s` is { x, v }, seconds.
 */
export function springStep(s, target, dt, stiffness) {
  const w = Math.sqrt(stiffness);
  const d = s.x - target;
  const c = s.v + w * d;
  const e = Math.exp(-w * dt);
  s.x = target + (d + c * dt) * e;
  s.v = (s.v - w * c * dt) * e;
  return s;
}

/** Close enough to be drawn at the target (a fraction of the rail). */
export const settled = (s, target) => Math.abs(s.x - target) < 0.0005 && Math.abs(s.v) < 0.005;

const near = (n, step, min) => {
  const v = min + Math.round((n - min) / step) * step;
  // 0.1 + 0.2: the digits of the step are the digits of the value.
  const digits = (String(step).split(".")[1] || "").length + (String(min).split(".")[1] || "").length;
  return +v.toFixed(Math.min(10, digits));
};

/**
 * The stops of a slider: its `presets` when it has some, else every step when
 * they are few enough to be seen as stops (≤ 40), else none: it is continuous.
 */
export function stopsOf({ min, max, step, presets = null }) {
  if (presets && presets.length) return [...presets].sort((a, b) => a - b);
  const n = Math.round((max - min) / step);
  if (!(n >= 1) || n > 40) return null;
  return Array.from({ length: n + 1 }, (_, i) => near(min + i * step, step, min));
}

/** The value a raw position means: the nearest stop, or the nearest step. */
export function valueAt(raw, { min, max, step }, stops) {
  const v = Math.min(max, Math.max(min, Number(raw) || 0));
  if (!stops) return Math.min(max, near(v, step, min));
  let best = stops[0];
  for (const s of stops) if (Math.abs(s - v) < Math.abs(best - v)) best = s;
  return best;
}

/** What a key does, as a range input does it, stop by stop when it has some. */
export function keyed(key, value, { min, max, step }, stops) {
  const by = { ArrowRight: 1, ArrowUp: 1, ArrowLeft: -1, ArrowDown: -1, PageUp: 10, PageDown: -10 }[key];
  if (key === "Home") return stops ? stops[0] : min;
  if (key === "End") return stops ? stops[stops.length - 1] : max;
  if (!by) return null;
  // A page is a tenth of the rail, and at least one step or stop.
  if (!stops) {
    const move = Math.abs(by) === 1 ? by * step : Math.sign(by) * Math.max(step, (max - min) / 10);
    return valueAt(value + move, { min, max, step }, null);
  }
  const jump = Math.abs(by) === 1 ? by : Math.sign(by) * Math.max(1, Math.round(stops.length / 10));
  let i = stops.indexOf(valueAt(value, { min, max, step }, stops));
  // Between two stops (an old value): the next one in that direction.
  if (stops[i] !== value && Math.sign(stops[i] - value) === Math.sign(jump)) i -= Math.sign(jump);
  return stops[Math.min(stops.length - 1, Math.max(0, i + jump))];
}

export const fraction = (v, min, max) => (max > min ? Math.min(1, Math.max(0, (v - min) / (max - min))) : 0);

/** Where `v` stands among evenly spaced `values` (0..n-1), between two when it is none of them. */
export function evenly(v, values) {
  const last = values.length - 1;
  if (last < 1 || v <= values[0]) return 0;
  if (v >= values[last]) return last;
  let i = last - 1;
  while (values[i] > v) i--;
  return i + (v - values[i]) / (values[i + 1] - values[i]);
}
