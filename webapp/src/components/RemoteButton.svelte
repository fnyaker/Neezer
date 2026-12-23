<script>
  // The way into « Appareils », next to the listen party wherever the player
  // is. It lights up while this page drives another device, and while somebody
  // is driving this player — then it counts them, as the party button does.
  import { devicesSheet } from "../lib/stores.js";
  import { driving } from "../lib/remote/driving.js";
  import { remoteHost } from "../lib/remote/hoststate.js";
  import { swap } from "../lib/motion.js";
  import Icon from "./Icon.svelte";

  export let size = 18;

  $: n = $remoteHost.active ? $remoteHost.controllers.length : 0;
  $: live = n > 0 || !!$driving;
  $: label = $driving
    ? `Appareils — ${$driving.name}`
    : n
      ? `Appareils — ${n} ${n > 1 ? "appareils connectés" : "appareil connecté"}`
      : "Appareils";
</script>

<button class="rb" class:live on:click|stopPropagation={() => devicesSheet.set(true)} title={label} aria-label={label}>
  <Icon name="remote" {size} />
  {#if n}
    <span class="n" in:swap>{n}</span>
  {/if}
</button>

<style>
  .rb {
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
  .rb:hover {
    color: var(--tx);
  }
  .rb.live {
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
