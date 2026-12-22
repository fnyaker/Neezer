<script context="module">
  // What has arrived once is there at once the next time.
  const arrived = new Map();
</script>

<script>
  // A part of a screen whose code is fetched when it is first shown. The failure
  // is said (a toast with its cause), and `onfail` lets the owner put its own
  // state back, so the same gesture asks again. A part that enters or leaves with
  // a transition declares it `|global`: a local one belongs to the block below.
  import { onMount } from "svelte";
  import { toasts } from "../lib/stores.js";
  import { lazyFailure } from "../lib/lazychunk.js";

  export let load;
  export let props = {};
  export let onfail = null;

  let Part = arrived.get(load) || null;
  onMount(() => {
    if (Part) return;
    let gone = false;
    load()
      .then((m) => {
        arrived.set(load, m.default);
        if (!gone) Part = m.default;
      })
      .catch(() => {
        if (gone) return;
        toasts.push(lazyFailure(), "error");
        onfail?.();
      });
    return () => (gone = true);
  });
</script>

{#if Part}<svelte:component this={Part} {...props} />{/if}
