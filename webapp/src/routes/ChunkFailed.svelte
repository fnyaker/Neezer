<script>
  // What the router shows when a lazily loaded screen's code did not arrive
  // (lib/lazychunk.js#lazyRoute): the cause and « Réessayer », never an empty
  // page. A retry that succeeds renders the real screen IN PLACE, with the
  // route's own props — the router still believes this component is the route,
  // so nothing has to navigate.
  import LoadFailed from "../components/LoadFailed.svelte";
  import { chunkError, retryPlan, takeFailure } from "../lib/lazychunk.js";

  const failure = takeFailure();
  let error = failure ? failure.error : chunkError(null, navigator.onLine !== false);
  let Screen = null;
  let busy = false;
  let failedRetries = 0;

  async function retry() {
    if (busy) return;
    const online = navigator.onLine !== false;
    if (!failure || retryPlan(failedRetries, online) === "reload") {
      window.location.reload();
      return;
    }
    busy = true;
    try {
      const m = await failure.load();
      Screen = (m && m.default) || m;
    } catch (e) {
      failedRetries += 1;
      error = chunkError(e, navigator.onLine !== false);
    } finally {
      busy = false;
    }
  }
</script>

{#if Screen}
  <svelte:component this={Screen} {...$$props} />
{:else}
  <div aria-busy={busy}>
    <LoadFailed {error} notFound="Écran introuvable." on:retry={retry} />
  </div>
{/if}
