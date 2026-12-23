<script>
  // The app's one slider. A native range input is under it, invisible: the
  // keyboard and the screen reader are the browser's. The pointer is handled here
  // (iOS only moves a native thumb it was grabbed by), and so are the rail and the
  // thumb, damped (lib/slider.js) and written as transforms outside Svelte: one
  // compositor layer, nothing laid out while it moves.
  //
  //  - `input`  (detail: number): the value NOW, at every change. Apply it.
  //  - `change` (detail: number): the hand is done. Save it.
  //  - `cancel` (`live` only): the browser took the gesture back. Nothing to save.
  //  - `presets`: the values it may rest on. The thumb follows the finger between
  //    them and glides to the nearest on release; a step wide enough to be seen
  //    (≤ 40 of them) behaves the same way.
  import { createEventDispatcher, onDestroy, onMount } from "svelte";
  import { motionLevel } from "../lib/motion.js";
  import { FOLLOW, GLIDE, fraction, keyed, settled, springStep, stopsOf, valueAt } from "../lib/slider.js";

  export let value = 0;
  export let min = 0;
  export let max = 1;
  export let step = 0.01;
  export let presets = null;
  export let disabled = false;
  export let label = "";
  export let labelledby = null;
  export let describedby = null;
  export let id = null;
  /** (value) => what a reader hears. */
  export let text = null;
  /** Where the fill starts from (a balance's middle, 0 dB); null: the start. */
  export let origin = null;
  export let vertical = false;
  /** A notch across the rail for each stop. */
  export let dots = false;
  /** A playback position: its own small steps are drawn as they come (four a
   *  second would keep the spring awake for nothing), a jump still glides. */
  export let live = false;
  /** The thumb and the rail, in px: a player bar's are thinner. */
  export let thumb = 20;
  export let track = 6;

  const say = createEventDispatcher();
  let box, input, run, fill;

  $: shape = { min, max, step };
  // A position has no stops, however short the title.
  $: stops = live ? null : stopsOf({ min, max, step, presets });
  $: base = origin == null ? null : fraction(origin, min, max);

  // Where the hand is (0..1) while it holds, else null: the thumb is under the
  // finger, the value on its stop.
  let hand = null;
  let moves = 0;
  // The value just sent: until the owner hands one back, `value` is the old one
  // and the thumb must not set out for it. An owner that refuses it is believed
  // a second after the hand let go.
  let sent = null;
  let sentTimer = null;
  $: adopt(value);
  function adopt(_value) {
    sent = null;
  }
  $: target = hand ?? fraction(sent ?? value, min, max);

  const s = { x: 0, v: 0 };
  let mounted = false;
  let frame = 0;
  let last = 0;

  function draw() {
    const x = s.x * 100;
    const travel = vertical ? `translateY(${-x}%)` : `translateX(${x}%)`;
    if (run) run.style.transform = travel;
    if (!fill) return;
    const from = base ?? 0;
    const size = s.x - from;
    fill.style.transform = vertical
      ? `translateY(${-from * 100}%) scaleY(${size})`
      : `translateX(${from * 100}%) scaleX(${size})`;
  }

  function tick(now) {
    // A tab that slept or a long task: one frame of 30 Hz at most, never a jump.
    const dt = Math.min(1 / 30, Math.max(0.001, (now - last) / 1000));
    last = now;
    springStep(s, target, dt, hand !== null && moves > 1 ? FOLLOW : GLIDE);
    if (settled(s, target)) {
      s.x = target;
      s.v = 0;
      frame = 0;
    } else {
      frame = requestAnimationFrame(tick);
    }
    draw();
  }

  function go(to, still) {
    if (!mounted) return;
    if (still) {
      cancelAnimationFrame(frame);
      frame = 0;
      s.x = to;
      s.v = 0;
      draw();
    } else if (live && !frame && hand === null && Math.abs(to - s.x) < 0.02) {
      s.x = to;
      draw();
    } else if (!frame && s.x !== to) {
      last = performance.now();
      frame = requestAnimationFrame(tick);
    }
  }
  $: go(target, $motionLevel !== "full");
  $: if (mounted) (base, vertical, draw());

  onMount(() => {
    // The first paint is where the value is: a slider does not fly in.
    s.x = target;
    mounted = true;
    draw();
  });
  onDestroy(() => {
    cancelAnimationFrame(frame);
    clearTimeout(sentTimer);
  });

  function emit(v) {
    if (v === (sent ?? value)) return false;
    sent = v;
    clearTimeout(sentTimer);
    sentTimer = setTimeout(() => id0 === null && (sent = null), 1000);
    say("input", v);
    return true;
  }

  // A screen reader's gesture: the input moved by its own step. Between two
  // presets further apart than that step, it means the next one.
  function onInput(e) {
    const raw = +e.currentTarget.value;
    const now = sent ?? value;
    let v = valueAt(raw, shape, stops);
    if (v === now && raw !== now) v = keyed(raw > now ? "ArrowRight" : "ArrowLeft", now, shape, stops);
    if (emit(v)) say("change", v);
    e.currentTarget.value = String(v);
  }

  // -- the hand ---------------------------------------------------------------
  // A finger has to travel this far before a slider knows whether it means the
  // value or the page behind it: ten equaliser rows fill a phone.
  const SLOP = 8;
  let waiting = null;
  let id0 = null;
  function at(e) {
    const r = box.getBoundingClientRect();
    const span = Math.max(1, (vertical ? r.height : r.width) - thumb);
    const p = vertical ? r.bottom - thumb / 2 - e.clientY : e.clientX - r.left - thumb / 2;
    moves += 1;
    hand = Math.min(1, Math.max(0, p / span));
    emit(valueAt(min + hand * (max - min), shape, stops));
  }
  function grab(e) {
    waiting = null;
    id0 = e.pointerId;
    moves = 0;
    input.focus({ preventScroll: true });
    try {
      box.setPointerCapture(e.pointerId);
    } catch {
      /* the pointer is already gone: its tap still counts */
    }
    at(e);
  }
  function down(e) {
    if (disabled || id0 !== null || (e.pointerType === "mouse" && e.button !== 0)) return;
    if (e.pointerType === "touch") {
      waiting = { id: e.pointerId, x: e.clientX, y: e.clientY };
      return;
    }
    e.preventDefault();
    grab(e);
  }
  function move(e) {
    if (waiting?.id === e.pointerId) {
      const dx = Math.abs(e.clientX - waiting.x);
      const dy = Math.abs(e.clientY - waiting.y);
      if (Math.max(dx, dy) < SLOP) return;
      // Across the slider, the browser scrolls and cancels the pointer.
      if (dx > dy !== vertical) grab(e);
      else waiting = null;
      return;
    }
    if (id0 === e.pointerId) at(e);
  }
  function up(e) {
    if (waiting?.id === e.pointerId) grab(e); // a tap
    if (id0 === e.pointerId) letGo();
  }
  function cancel(e) {
    if (waiting?.id === e.pointerId) waiting = null;
    if (id0 === e.pointerId) letGo(!live);
  }
  function letGo(kept = true) {
    id0 = null;
    if (!kept) {
      hand = sent = null;
      say("cancel");
      return;
    }
    const v = sent ?? value;
    hand = null;
    say("change", v);
    clearTimeout(sentTimer);
    sentTimer = setTimeout(() => (sent = null), 1000);
  }

  function onKey(e) {
    if (disabled || e.metaKey || e.ctrlKey || e.altKey) return;
    const v = keyed(e.key, sent ?? value, shape, stops);
    if (v === null) return;
    e.preventDefault();
    if (emit(v)) say("change", v);
  }
</script>

<!-- svelte-ignore a11y_no_static_element_interactions -->
<div
  class="slider"
  class:vertical
  class:disabled
  class:whole={base === null}
  data-slider
  style={`--thumb:${thumb}px;--track:${track}px`}
  bind:this={box}
  on:pointerdown={down}
  on:pointermove={move}
  on:pointerup={up}
  on:pointercancel={cancel}
  on:lostpointercapture={cancel}
>
  <span class="rail" aria-hidden="true">
    <slot name="rail" />
    <span class="fill" bind:this={fill}></span>
  </span>
  {#if base !== null}<span class="origin" style={`--at:${base}`} aria-hidden="true"></span>{/if}
  {#if dots && stops}
    <span class="dots" aria-hidden="true">
      {#each stops as d (d)}<span class="dot" style={`--at:${fraction(d, min, max)}`}></span>{/each}
    </span>
  {/if}
  <span class="run" bind:this={run} aria-hidden="true"><span class="thumb"></span></span>
  <input
    bind:this={input}
    {id}
    type="range"
    {min}
    {max}
    step={presets ? "any" : step}
    value={sent ?? value}
    {disabled}
    aria-orientation={vertical ? "vertical" : undefined}
    aria-label={labelledby ? undefined : label}
    aria-labelledby={labelledby}
    aria-describedby={describedby}
    aria-valuetext={text ? text(sent ?? value) : undefined}
    on:keydown={onKey}
    on:input={onInput}
    on:blur
  />
</div>

<style>
  .slider {
    position: relative;
    display: block;
    flex: 1;
    width: 100%;
    min-width: 0;
    height: var(--slider-h, 44px); /* the finger's box; the rail itself is thin */
    cursor: pointer;
    touch-action: pan-y;
    user-select: none;
    -webkit-user-select: none;
  }
  .rail,
  .run,
  .dots {
    position: absolute;
    left: calc(var(--thumb) / 2);
    right: calc(var(--thumb) / 2);
    pointer-events: none;
  }
  .rail {
    top: calc(50% - var(--track) / 2);
    height: var(--track);
    border-radius: 999px;
    overflow: hidden;
    background: color-mix(in srgb, var(--tx) 16%, transparent);
  }
  .fill {
    position: absolute;
    inset: 0;
    background: var(--slider-fill, var(--ac-mark));
    transform-origin: 0 50%;
    transform: scaleX(0);
    will-change: transform;
  }
  /* The rail reaches the edges its neighbours are aligned on, whatever its fill
     starts from. Filled from its start, the first half-thumb is always under the
     thumb or behind it. */
  .slider:not(.vertical) .rail {
    left: 0;
    right: 0;
  }
  .slider:not(.vertical) .fill {
    left: calc(var(--thumb) / 2);
    right: calc(var(--thumb) / 2);
  }
  .whole:not(.vertical) .rail::before {
    content: "";
    position: absolute;
    inset: 0 auto 0 0;
    width: calc(var(--thumb) / 2);
    background: var(--slider-fill, var(--ac-mark));
  }
  .run {
    top: 50%;
    height: 0;
    will-change: transform;
  }
  .thumb {
    position: absolute;
    left: calc(var(--thumb) / -2);
    top: calc(var(--thumb) / -2);
    width: var(--thumb);
    height: var(--thumb);
    border-radius: 50%;
    background: var(--slider-thumb, var(--tx));
    box-shadow: 0 1px 6px rgba(0, 0, 0, 0.4);
    transition: box-shadow var(--dur-instant) var(--ease-standard);
  }
  .slider:has(input:focus-visible) .thumb {
    box-shadow: 0 0 0 4px color-mix(in srgb, var(--ac-text) 45%, transparent);
  }
  .origin {
    position: absolute;
    left: calc(var(--thumb) / 2 + (100% - var(--thumb)) * var(--at) - 1px);
    top: calc(50% - 7px);
    width: 2px;
    height: 14px;
    border-radius: 1px;
    background: var(--text-dim);
    pointer-events: none;
  }
  .dots {
    top: 50%;
    height: 0;
  }
  .dot {
    position: absolute;
    left: calc(100% * var(--at) - 1px);
    top: -7px;
    width: 2px;
    height: 14px;
    border-radius: 1px;
    background: color-mix(in srgb, var(--tx) 42%, var(--s1, #222));
  }
  input {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    margin: 0;
    opacity: 0;
    pointer-events: none;
  }
  .disabled {
    opacity: 0.4;
  }
  .slider.disabled {
    cursor: default;
  }

  .vertical {
    width: 44px;
    height: 100%;
    flex: none;
    touch-action: none;
  }
  .vertical .rail,
  .vertical .run {
    top: calc(var(--thumb) / 2);
    bottom: calc(var(--thumb) / 2);
    height: auto;
  }
  .vertical .rail {
    left: calc(50% - var(--track) / 2);
    right: auto;
    width: var(--track);
  }
  .vertical .fill {
    transform-origin: 50% 100%;
  }
  .vertical .run {
    left: 50%;
    right: auto;
    width: 0;
  }
  .vertical .thumb {
    top: auto;
    bottom: calc(var(--thumb) / -2);
  }
  .vertical .origin {
    left: calc(50% - 11px);
    width: 22px;
    height: 2px;
    top: auto;
    bottom: calc(var(--thumb) / 2 + (100% - var(--thumb)) * var(--at) - 1px);
  }
  @media (pointer: coarse) {
    .slider:not(.vertical) {
      height: 44px;
    }
  }
</style>
