<script>
  import { trackRef } from "../lib/trackkey.js";
  import TrackList from "./TrackList.svelte";
  import ListTools from "./ListTools.svelte";
  import Icon from "./Icon.svelte";
  import { archiveTracks } from "../lib/actions.js";
  import { onDestroy } from "svelte";
  import { SORTS, createProjector } from "../lib/tracklist.js";
  import { animate, DUR, EASE_CSS } from "../lib/motion.js";
  import { readSort, saveSort } from "../lib/listsort.js";

  export let tracks = [];
  export let context = null;
  export let numbered = true;
  export let showAlbum = true;
  export let showCover = true;
  export let downloadable = true;
  /** The name this list's order is remembered under ("" : not remembered). */
  export let remember = "";
  export let placeholder = undefined;

  let query = "";
  const kept = remember ? readSort(remember, SORTS.map((s) => s.key)) : { sort: "default", dir: 1 };
  let sort = kept.sort;
  let dir = kept.dir; // 1 = ascending, -1 = descending
  $: if (remember) saveSort(remember, sort, dir);
  let dlBusy = false;

  // Search and sort run on the app core's index (lib/tracklist.js): built
  // once per list, so a keystroke on 4 000 favourites is one pass over folded
  // bytes, and "beyonce" finds "Beyoncé".
  const project = createProjector();
  onDestroy(() => project.free());
  $: shown = project(tracks, sort, dir, query);

  // A COMMITTED change of the list (another sort, the reversed order, Enter in
  // the field) fades the results block in once — never per keystroke: the list
  // updating under the letters being typed IS the motion, animating it would add
  // lag (M6, M7). One element, opacity only; eco does nothing, reduced keeps
  // 140 ms.
  let results;
  let committed = `${sort}:${dir}`;
  $: if (results && `${sort}:${dir}` !== committed) {
    committed = `${sort}:${dir}`;
    animate(results, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter });
  }

  function commit() {
    animate(results, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter });
  }

  async function downloadAll() {
    if (dlBusy) return;
    dlBusy = true;
    try {
      await archiveTracks(tracks);
    } finally {
      dlBusy = false;
    }
  }
</script>

<div class="tools">
  <ListTools bind:query bind:sort bind:dir sorts={SORTS} {placeholder} on:commit={commit}>
    {#if downloadable}
      <button class="btn btn-icon" on:click={downloadAll} disabled={dlBusy} aria-label="Télécharger la liste" title="Télécharger (archiver) toute la liste">
        <Icon name="download" size={17} />
      </button>
    {/if}
  </ListTools>
</div>

{#if query.trim() && !shown.length}
  <p class="muted empty">Aucun titre ne correspond à « {query} ».</p>
{:else}
  <div class="results" bind:this={results}>
    <TrackList tracks={shown} {context} {numbered} {showAlbum} {showCover} />
  </div>
{/if}

<style>
  .tools {
    margin: 6px 0 12px;
  }
  .empty {
    margin-top: 18px;
  }
</style>
