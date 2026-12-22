<script>
  // A sheet that lives in a store, its code fetched the first time it is opened
  // (App.svelte warms them once the first screen is quiet), then kept mounted.
  //
  // The request is held until the sheet is there, closed, and only then handed
  // to it: a sheet mounted already open skips its entrance (a Svelte local
  // transition does not play in the flush that creates its component).
  import { tick } from "svelte";
  import { get } from "svelte/store";
  import { toasts } from "../lib/stores.js";
  import { lazyFailure } from "../lib/lazychunk.js";

  export let store;
  export let load;

  let Sheet = null;
  let asked = false;

  $: if ($store && !Sheet && !asked) open();

  async function open() {
    asked = true;
    try {
      const m = await load();
      const wanted = get(store);
      store.set(null);
      Sheet = m.default;
      await tick();
      if (wanted) store.set(wanted);
    } catch {
      asked = false;
      store.set(null);
      toasts.push(lazyFailure(), "error");
    }
  }
</script>

{#if Sheet}<svelte:component this={Sheet} />{/if}
