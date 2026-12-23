<script>
  // The way into the listen party, wherever the player is. While a party is on
  // it becomes the live indicator too — the one thing on screen that says other
  // people are hearing this right now, and how many.
  import { openPartySheet } from "../lib/stores.js";
  import { partyHost } from "../lib/party/hostbridge.js";
  import { driving } from "../lib/remote/driving.js";
  import { swap } from "../lib/motion.js";
  import Icon from "./Icon.svelte";

  export let size = 18;

  $: live = !!$partyHost;
  $: n = live ? $partyHost.listeners.length : 0;
  $: label = live
    ? `Soirée d'écoute en direct — ${n} ${n > 1 ? "personnes" : "personne"} à l'écoute`
    : "Soirée d'écoute";
</script>

<!-- The party plays from THIS device's engine: not while another one is driven. -->
{#if !$driving}<button class="pb" class:live on:click|stopPropagation={openPartySheet} title={label} aria-label={label}>
  <Icon name="party" {size} />
  {#if live}
    <span class="n" in:swap>{n}</span>
  {/if}
</button>{/if}

<style>
  .pb {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    color: var(--dim);
    padding: 4px;
    border-radius: 999px;
    line-height: 1;
    transition:
      color var(--dur-instant) var(--ease-standard),
      background-color var(--dur-instant) var(--ease-standard);
  }
  .pb:hover {
    color: var(--tx);
  }
  .pb.live {
    color: var(--onac);
    padding: 4px 9px 4px 7px;
    background: var(--ac);
  }
  .n {
    font-size: 0.78rem;
    font-weight: 800;
    font-variant-numeric: tabular-nums;
  }
</style>
