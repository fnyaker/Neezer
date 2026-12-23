<script>
  // The one option of the swipes that change the title (lib/swipe.js): every
  // surface of this device reads it, the car mode of the Android shell included.
  import { swipeInverted } from "../lib/stores.js";
</script>

<section class="card">
  <h2>Gestes</h2>
  <label class="row">
    <span>Inverser le glissement des titres</span>
    <input
      type="checkbox"
      class="switch"
      checked={$swipeInverted}
      on:change={(e) => swipeInverted.set(e.target.checked)}
    />
  </label>
</section>

<style>
  .row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    min-height: 44px;
    font-weight: 600;
    cursor: pointer;
  }
</style>
