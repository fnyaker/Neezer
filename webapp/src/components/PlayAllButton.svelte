<script>
  // A list's « Lire » / « Tout lire ». While THIS list is what plays, the same
  // button pauses and resumes it instead of restarting it from the top, as the
  // big play button of an album or a playlist does in the established players
  // (Spotify, Apple Music, Deezer). Before, a tap on « Lire » of the list
  // already playing restarted its first track: the only visible change was the
  // clock jumping back, and the button read as one that does nothing (the bug
  // hunt's bloquant on « Nouveautés › Tes artistes », 2026-12-21).
  import { player } from "../lib/stores.js";
  import Icon from "./Icon.svelte";

  /** The context the list plays under (`{ kind, id }`, as `playQueue` gets it). */
  export let context = null;
  /** Starts the list from its top: the screen's own `playAll`. */
  export let onPlay = () => {};
  export let label = "Lire";
  /** Text after the label (a count), kept while it plays. */
  export let suffix = "";
  export let disabled = false;

  $: here = sameContext($player.context, context) && $player.index >= 0;
  $: pausing = here && $player.playing;

  function sameContext(a, b) {
    if (!a || !b) return false;
    return a.kind === b.kind && String(a.id ?? "") === String(b.id ?? "");
  }

  function click() {
    if (here) player.toggle();
    else onPlay();
  }
</script>

<!-- Both labels share one grid cell, the idle one hidden: the button keeps
     the width of the longer, so « Lire » ↔ « Pause » never moves its row. -->
<button class="btn btn-primary" on:click={click} {disabled}>
  <Icon name={pausing ? "pause" : "play"} size={15} />
  <span class="labels">
    <span class:off={pausing}>{label}{suffix}</span>
    <span class:off={!pausing}>Pause{suffix}</span>
  </span>
</button>

<style>
  .labels {
    display: inline-grid;
  }
  .labels > span {
    grid-area: 1 / 1;
    text-align: center;
  }
  .labels > .off {
    visibility: hidden;
  }
</style>
