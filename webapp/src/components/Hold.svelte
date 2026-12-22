<script>
  // A block that arrives after its screen, with its place kept.
  //
  // `ready` false: a quiet placeholder as tall as the block was last time on
  // this device (lib/holdheight.js), so what is under it does not
  // move when the answer lands. Réglages › Sources shifted by 0.61 without it.
  import { fadeIn } from "../lib/motion.js";
  import { heldHeight, holdHeight } from "../lib/holdheight.js";

  export let name;
  export let ready = false;
  /** The block is a card of its own, title included. */
  export let card = false;

  let h = 0;
  const kept = heldHeight(name);
  $: if (ready && h) holdHeight(name, h);
</script>

{#if ready}
  <div bind:offsetHeight={h} in:fadeIn><slot /></div>
{:else}
  <div class:card class="hold" style={`height:${kept}px`} aria-busy="true" aria-label="Chargement">
    {#each Array(Math.max(1, Math.min(4, Math.floor(kept / 64)))) as _, i (i)}<span class="bar" style={`width:${[62, 84, 48, 70][i]}%`}></span>{/each}
  </div>
{/if}

<style>
  .hold {
    display: flex;
    flex-direction: column;
    justify-content: space-evenly;
    box-sizing: border-box;
    overflow: hidden;
  }
  .bar {
    flex: none;
    height: 10px;
    border-radius: 5px;
    background: var(--s2);
  }
</style>
