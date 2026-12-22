<script>
  import { trackRef } from "../lib/trackkey.js";
  import { filterField } from "../lib/fieldkeys.js";
  import TrackList from "./TrackList.svelte";
  import Icon from "./Icon.svelte";
  import { api, failureCause } from "../lib/api.js";
  import { toasts } from "../lib/stores.js";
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

  // The server takes at most 2 000 ids a request (webui download(): the rest
  // was dropped without a word) and fewer when its archive queue is full
  // (`dropped`): a 4 000-title playlist is sent in lots, one after the other,
  // and the toast says what was really queued.
  const LOT = 2000;
  async function downloadAll() {
    if (dlBusy) return;
    // Server-side pre-archive is for Deezer tracks (numeric ids). Local/uploaded
    // files (UUID ids) are already on the server's disk, so filter them out —
    // sending them made the server queue nothing and report "0 titres".
    const ids = tracks.filter((t) => !t.local && !t.podcast && t.source !== "youtube").map(trackRef);
    if (!ids.length) {
      toasts.push("Rien à archiver (fichiers déjà locaux)");
      return;
    }
    dlBusy = true;
    let queued = 0;
    let dropped = 0;
    try {
      for (let i = 0; i < ids.length; i += LOT) {
        const r = await api.download(ids.slice(i, i + LOT));
        queued += r?.queued || 0;
        dropped += r?.dropped || 0;
        // A full queue will not take the next lot either.
        if (r?.busy) {
          dropped += Math.max(0, ids.length - i - LOT);
          break;
        }
      }
      const n = (k) => `${k} titre${k > 1 ? "s" : ""}`;
      if (dropped) toasts.push(`Archivage : ${n(queued)} en file, ${n(dropped)} refusé${dropped > 1 ? "s" : ""} (file d'archivage pleine)`, "error");
      else toasts.push(`Téléchargement de ${n(queued)} lancé`);
    } catch (e) {
      const done = queued ? ` (${queued} déjà en file)` : "";
      toasts.push(`Téléchargement impossible${done} : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    } finally {
      dlBusy = false;
    }
  }
</script>

<div class="toolbar">
  <div class="searchbox">
    <Icon name="search" size={16} />
    <input use:filterField={{ clear: true }} placeholder="Rechercher dans cette liste…" bind:value={query} on:keydown={(e) => e.key === "Enter" && commit()} />
  </div>
  <div class="spacer"></div>
  <select class="sortsel" bind:value={sort} aria-label="Trier par">
    {#each SORTS as s}<option value={s.key}>{s.label}</option>{/each}
  </select>
  <button class="tb" class:rev={dir === -1} on:click={() => (dir = -dir)} aria-label="Inverser l'ordre" title="Inverser l'ordre">
    <Icon name="sort" size={17} />
  </button>
  {#if downloadable}
    <button class="tb" on:click={downloadAll} disabled={dlBusy} aria-label="Télécharger la liste" title="Télécharger (archiver) toute la liste">
      <Icon name="download" size={17} />
    </button>
  {/if}
</div>

{#if query.trim() && !shown.length}
  <p class="muted empty">Aucun titre ne correspond à « {query} ».</p>
{:else}
  <div class="results" bind:this={results}>
    <TrackList tracks={shown} {context} {numbered} {showAlbum} {showCover} />
  </div>
{/if}

<style>
  .toolbar {
    display: flex;
    align-items: center;
    gap: 10px;
    margin: 6px 0 12px;
  }
  .searchbox {
    display: flex;
    align-items: center;
    gap: 8px;
    background: var(--bg-card);
    border: 1px solid transparent;
    border-radius: 999px;
    padding: 8px 14px;
    color: var(--text-dim);
    max-width: 340px;
    flex: 1;
  }
  .searchbox:focus-within {
    border-color: var(--accent);
    color: var(--text);
  }
  .searchbox input {
    border: none;
    background: none;
    outline: none;
    color: var(--text);
    width: 100%;
  }
  .spacer {
    flex: 1;
  }
  .sortsel {
    background: var(--bg-card);
    color: var(--text);
    border: 1px solid var(--bg-hover);
    border-radius: 8px;
    padding: 8px 10px;
    outline: none;
    cursor: pointer;
  }
  .tb {
    display: grid;
    place-items: center;
    width: 38px;
    height: 38px;
    border-radius: 8px;
    background: var(--bg-card);
    color: var(--text-dim);
  }
  .tb:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  .tb.rev {
    color: var(--accent);
  }
  .tb:disabled {
    opacity: 0.5;
  }
  .empty {
    margin-top: 18px;
  }
  /* A phone has no room for the search box beside the sort controls (it was
     squeezed to "Recherc"): it takes its own line, the sort fills the next. */
  @media (max-width: 640px) {
    .toolbar {
      flex-wrap: wrap;
    }
    .searchbox {
      max-width: none;
      flex: 1 1 100%;
    }
    .sortsel {
      flex: 1;
      min-width: 0;
    }
    .spacer {
      display: none;
    }
  }
</style>
