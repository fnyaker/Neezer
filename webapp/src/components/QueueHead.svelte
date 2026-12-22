<script>
  // The queue's own head: how many titles are left, « Vider la file » and
  // « Enregistrer en playlist ». It stands ABOVE the scroller of the list it
  // heads (QueueList), never sticky inside it: the panels are glass, and the
  // titles already played were read through « À suivre » as they passed.
  import { player, toasts, openQueueSave } from "../lib/stores.js";
  import { atLeast } from "../lib/remote/mode.js";
  import Icon from "./Icon.svelte";

  export let items = [];
  export let idx = -1; // index of the playing track
  /** The QueueList under this head. */
  export let list = null;

  // Emptying is "read" level on a remote control, as every edit of the queue.
  const editable = atLeast("read");

  $: upcoming = Math.max(0, items.length - idx - 1);

  // One tap with no confirm, so the toast can take it back: a slip of the thumb
  // on a 4 000-title queue costs nothing.
  function clearAll() {
    const undo = player.clearUpcoming();
    if (!undo) return; // a remote control that may not: it has said so
    toasts.push("File vidée", "info", 2600, { label: "Annuler", run: undo });
    list?.showRest();
  }
</script>

{#if editable && upcoming > 0}
  <div class="qhead">
    <div class="qbar">
      <span class="qcount">À suivre · {upcoming} titre{upcoming > 1 ? "s" : ""}</span>
      <button class="qclear" on:click={clearAll} aria-label="Vider la file" title="Vider la file">
        <Icon name="trash" size={15} />
      </button>
    </div>
    <!-- Sillon §7: what is left of the queue is a list one keeps — the same
         sheet that saves a track saves the whole run. -->
    <button class="qsave" on:click={openQueueSave}>
      <Icon name="plus" size={14} />
      Enregistrer en playlist
    </button>
  </div>
{/if}

<style>
  /* --qh-x: the side margin of the list under it, set by the panel. */
  .qhead {
    flex: none;
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 10px calc(var(--qh-x, 0px) + 4px) 8px;
  }
  .qbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    min-width: 0;
  }
  .qcount {
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 500;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .qclear {
    flex: none;
    display: grid;
    place-items: center;
    width: 30px;
    height: 30px;
    border-radius: 8px;
    color: var(--dim);
  }
  .qclear:hover {
    color: var(--tx);
    background: var(--glass-hover);
  }
  /* The accent action of the header: what a finished listen becomes. */
  .qsave {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    height: 32px;
    padding: 0 14px;
    border-radius: 999px;
    background: var(--ac);
    color: var(--onac);
    font-size: 12px;
    font-weight: 700;
    letter-spacing: 0.01em;
    white-space: nowrap;
  }
  .qsave:hover {
    filter: brightness(1.06);
  }
</style>
