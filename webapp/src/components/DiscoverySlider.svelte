<script>
  // How far from what you already play the Flow reaches. Four named
  // steps: the thumb glides to the nearest one, a tap on a name goes there. The
  // value is the person's, kept by the server (lib/discovery.js).
  import { onMount } from "svelte";
  import Slider from "./Slider.svelte";
  import { discoveryLevel, loadDiscovery, setDiscovery, stepOf, STEPS } from "../lib/discovery.js";

  export let compact = false;
  // Inside a card that already says what it is: no panel, no heading of its own.
  export let bare = false;

  onMount(() => {
    loadDiscovery();
  });

  $: step = stepOf($discoveryLevel);
  // The names' notches. A level kept before they existed (0.35 by default) is
  // drawn on the notch of its name, never beside it.
  const REST = STEPS.map((s, i) => (i === 0 ? 0 : s.from + 0.125));
</script>

<div class="disc" class:compact class:bare>
  <div class="head">
    <span class="label">{bare ? "Niveau" : "Découverte"}</span>
    <span class="step">{step.name}</span>
  </div>
  <Slider
    presets={REST}
    dots
    value={REST[STEPS.indexOf(step)]}
    label="Niveau de découverte du Flow"
    text={(v) => stepOf(v).name}
    on:input={(e) => setDiscovery(e.detail)}
  />
  <div class="ticks">
    {#each STEPS as s, i}
      <button
        class:on={step === s} aria-pressed={step === s}
        on:click={() => setDiscovery(REST[i])}
        type="button">{s.name}</button
      >
    {/each}
  </div>
</div>

<style>
  .disc {
    width: 100%;
    max-width: 420px;
    padding: 12px 16px 10px;
    border-radius: 14px;
    background: var(--bg-card);
  }
  .head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 12px;
  }
  .label {
    font-size: 0.78rem;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--text-dim);
    font-weight: 600;
  }
  .step {
    font-weight: 700;
    font-size: 0.95rem;
  }
  /* Inset by half the slider's thumb (20 px): each column is centred on its
     notch. Drawn up into the slider's 44 px box, under the thumb's reach. */
  .ticks {
    position: relative;
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    margin: -8px 10px 0;
  }
  .ticks button {
    min-height: 36px;
    padding: 6px 4px;
    font-size: 0.78rem;
    color: var(--text-dim);
    border-radius: 8px;
    text-align: center;
    /* The chosen step is colour, never movement (M6: a frequent thing). */
    transition: color var(--dur-instant) var(--ease-standard);
  }
  .ticks button:first-child {
    text-align: left;
    margin-left: -10px;
    padding-left: 0;
  }
  .ticks button:hover {
    color: var(--text);
  }
  .ticks button.on {
    color: var(--text);
    font-weight: 700;
  }
  .bare {
    max-width: 520px;
    padding: 4px 0 0;
    background: none;
  }
  .compact {
    padding: 10px 14px 6px;
  }
  /* app.css already neutralises .btn/.chip/.card/.pill under reduced motion:
     a change of colour is feedback, not a fade, and the OS asked for stillness
     (M14 — reduce, keep the meaning: the colour still changes, at once). */
  @media (prefers-reduced-motion: reduce) {
    .ticks button {
      transition: none;
    }
  }
</style>
