<script>
  // The queue's own head: how many titles are left, « Vider la file » and
  // « Enregistrer en playlist ». It stands ABOVE the scroller of the list it
  // heads (QueueList), never sticky inside it: the panels are glass, and the
  // titles already played were read through « À suivre » as they passed.
  import { player, toasts, openQueueSave } from "../lib/stores.js";
  import { atLeast } from "../lib/remote/mode.js";
  import { counted, span } from "../lib/format.js";
  import { secondsAfter } from "../lib/queuelength.js";
  import Icon from "./Icon.svelte";

  export let items = [];
  export let idx = -1; // index of the playing track
  /** The QueueList under this head. */
  export let list = null;

  // Emptying is "read" level on a remote control, as every edit of the queue.
  const editable = atLeast("read");

  $: upcoming = Math.max(0, items.length - idx - 1);
  $: ahead = secondsAfter(items, idx);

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
      <span class="qcount"><span>À suivre · {counted(upcoming, "titre")}</span>{#if ahead}<span>&nbsp;· {span(ahead)}</span>{/if}</span>
      <!-- Sillon §7: what is left of the queue is a list one keeps — the same
           sheet that saves a track saves the whole run. -->
      <button class="qact qsave" on:click={openQueueSave} aria-label="Enregistrer en playlist" title="Enregistrer en playlist">
        <Icon name="plus" size={17} />
      </button>
      <button class="qact qclear" on:click={clearAll} aria-label="Vider la file" title="Vider la file">
        <Icon name="trash" size={15} />
      </button>
    </div>
  </div>
{/if}

<style>
  /* --qh-x: the side margin of the list under it, set by the panel. */
  .qhead {
    flex: none;
    padding: 10px calc(var(--qh-x, 0px) + 4px) 8px;
  }
  .qbar {
    display: flex;
    align-items: center;
    gap: 2px;
    min-width: 0;
  }
  .qcount {
    flex: 1;
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 500;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--dim);
    min-width: 0;
    /* One line: where the length does not fit it wraps out of sight whole,
       never cut in its middle. */
    display: flex;
    flex-wrap: wrap;
    line-height: 16px;
    height: 16px;
    white-space: nowrap;
    overflow: hidden;
  }
  .qact {
    flex: none;
    display: grid;
    place-items: center;
    width: 32px;
    height: 32px;
    border-radius: 8px;
    color: var(--dim);
  }
  .qact:hover {
    color: var(--tx);
    background: var(--glass-hover);
  }
  @media (pointer: coarse) {
    .qact {
      width: 44px;
      height: 44px;
      margin-block: -6px;
    }
  }
</style>
