<script>
  // The position in the title, on the app's one slider, for the three players
  // (the bar, the desktop's full player, the phone's). While the hand holds, the
  // thumb and the times show where it would go (`at`); the seek is sent ONCE, when
  // it lets go: each one makes the engine chase a live stream, or crosses the wire
  // of a remote control. A gesture the browser takes back sends nothing.
  import { buffered, player, seekTo } from "../lib/stores.js";
  import { duration as clock } from "../lib/format.js";
  import ChapterTicks from "./ChapterTicks.svelte";
  import Slider from "./Slider.svelte";

  export let label = "Position dans le titre";
  /** An episode's chapters, marked on the rail. */
  export let chapters = [];
  /** The second shown: the hand's while it holds, the player's otherwise. */
  export let at = 0;

  let held = null;
  $: at = held ?? $player.currentTime;
  $: duration = $player.duration || 0;
  // All of it received: to the rail's edge, past where the thumb stops.
  $: got = duration ? Math.min(1, Math.max(at, $buffered) / duration) : 0;

  function commit(e) {
    if (held === null) return; // pressed on its own place: nothing to seek
    player.setProgress(e.detail, duration);
    held = null;
    seekTo.set(e.detail);
  }
</script>

<div class="seekbar">
  <Slider
    live
    {label}
    value={at}
    max={duration}
    step={1}
    text={clock}
    on:input={(e) => (held = e.detail)}
    on:change={commit}
    on:cancel={() => (held = null)}
  >
    <span slot="rail" class="ahead" style={`--b:${got > 0.995 ? 2 : got}`}></span>
  </Slider>
  {#if chapters.length}<ChapterTicks {chapters} {duration} thumb={20} />{/if}
</div>

<style>
  /* The finger's box is taller than the line it takes in the layout. */
  .seekbar {
    --slider-h: 24px;
    position: relative;
    isolation: isolate;
    display: flex;
    align-items: center;
    flex: 1;
    min-width: 0;
    height: var(--seek-h, 16px);
  }
  .seekbar > :global(.slider) {
    flex: 1 0 0;
  }
  /* The thumb passes over a chapter's mark. */
  .seekbar :global(.run) {
    z-index: 1;
  }
  /* The part already received, to where the thumb's centre would stand on it. */
  .ahead {
    position: absolute;
    inset: 0 0 0 calc(var(--thumb) / 2);
    background: linear-gradient(
      90deg,
      color-mix(in srgb, var(--tx) 32%, transparent) calc((100% - var(--thumb) / 2) * var(--b)),
      transparent 0
    );
  }
</style>
