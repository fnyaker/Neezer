<script>
  // The right end of a progress bar: how long the title is, or — a tap on it —
  // how much is left (Apple Music's and Spotify's own gesture). The choice is
  // this device's and every player of the app follows it.
  import { player, timeLeft } from "../lib/stores.js";
  import { timeEnd } from "../lib/format.js";

  /** The second shown, while a hand moves it; null: the player's. */
  export let at = null;
</script>

<button
  type="button"
  on:click={() => timeLeft.update((v) => !v)}
  title={$timeLeft ? "Afficher la durée du titre" : "Afficher le temps restant"}
>{timeEnd(at ?? $player.currentTime, $player.duration, $timeLeft)}</button>

<style>
  button {
    position: relative;
    margin: 0;
    padding: 0;
    border: 0;
    background: none;
    font: inherit;
    font-variant-numeric: inherit;
    color: inherit;
    white-space: nowrap;
    cursor: pointer;
  }
  /* The label is 11 px: the finger gets 44, the layout does not move. */
  button::after {
    content: "";
    position: absolute;
    inset: -15px -6px;
  }
  button:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 3px;
    border-radius: 4px;
  }
</style>
