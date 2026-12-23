<script>
  // A quantity among a few values (« 6 h », « 512 Mo »): its name, its value and
  // the one slider, its stops evenly spaced whatever they are worth. It replaces a
  // row of numbered buttons. `pick` is said ONCE, when the hand is done and only
  // for another value. A stored value that is none of them is shown as it is,
  // between its neighbours, until the person moves it.
  import { createEventDispatcher } from "svelte";
  import Slider from "./Slider.svelte";
  import { evenly } from "../lib/slider.js";

  export let title = "";
  export let values = [];
  export let value = 0;
  export let text = (v) => String(v);
  export let disabled = false;

  const say = createEventDispatcher();
  let draft = null;
  $: forget(value);
  function forget(_value) {
    draft = null;
  }
  $: shown = draft ?? value;
  const at = (i) => values[Math.round(i)];

  function done() {
    const v = draft;
    if (v !== null && v !== value) say("pick", v);
    // An owner that refuses it is believed.
    else draft = null;
  }
</script>

<div class="vs">
  <div class="vs-head">
    <span class="vs-title">{title}</span>
    <span class="vs-val" aria-hidden="true">{text(shown)}</span>
  </div>
  <Slider
    value={evenly(shown, values)}
    min={0}
    max={values.length - 1}
    step={1}
    dots={values.length <= 12}
    {disabled}
    label={title}
    text={(i) => text(draft ?? (Number.isInteger(i) ? at(i) : value))}
    on:input={(e) => (draft = at(e.detail))}
    on:change={done}
  />
</div>

<style>
  .vs {
    width: 100%;
    min-width: 0;
  }
  .vs-head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 12px;
  }
  .vs-title {
    font-weight: 600;
  }
  .vs-val {
    font-weight: 700;
    color: var(--ac-text);
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }
</style>
