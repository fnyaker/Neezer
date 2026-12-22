<script>
  // The full page behind a shelf card: the same payload Nouveautés already
  // holds, regrouped by artist proximity. It is a playlist-LIKE page — banner,
  // facts, Lire / Mélanger, the whole TrackList with headings and a
  // search/sort — but it is read-only: a shelf is not a playlist, so there is
  // nothing to rename, reorder, add or remove here.
  import { onDestroy, onMount } from "svelte";
  import { readSort, saveSort } from "../lib/listsort.js";
  import { player } from "../lib/stores.js";
  import { span } from "../lib/format.js";
  import { SORTS, createProjector } from "../lib/tracklist.js";
  import {
    SHELF_COPY,
    buildReleaseShelves,
    loadReleasesFeed,
    readReleasesFeed,
  } from "./Releases.svelte";
  import Cover from "../components/Cover.svelte";
  import Icon from "../components/Icon.svelte";
  import CollectionActions from "../components/CollectionActions.svelte";
  import ListTools from "../components/ListTools.svelte";
  import TrackList from "../components/TrackList.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import { fadeIn } from "../lib/motion.js";

  export let shelf = "artists";
  // A route prop (App.svelte): "artists" or "discovery". Anything else is a
  // bad link, and the page falls back to the first shelf instead of a blank.
  $: key = SHELF_COPY[shelf] ? shelf : "artists";
  $: copy = SHELF_COPY[key];

  // The feed is module-scoped in Releases.svelte: a card click reaches this page
  // with the payload already in memory, so the first paint is immediate and
  // costs no request. Only a deep link (a reload, a shared URL) fetches.
  let feed = readReleasesFeed();
  let loading = !feed;
  let loadError = null;

  let query = "";
  // One order for both shelves, kept like the library's lists (lib/listsort.js).
  let { sort, dir } = readSort("releases", SORTS.map((s) => s.key));
  $: saveSort("releases", sort, dir);
  const project = createProjector();
  onDestroy(() => project.free());

  $: shelves = feed ? buildReleaseShelves(feed) : null;
  $: view = shelves?.[key] || { tracks: [], releases: [] };
  $: tracks = view.tracks;
  $: releases = view.releases;
  $: total = tracks.reduce((s, t) => s + (t.duration || 0), 0);
  $: facts = [
    `${tracks.length} titre${tracks.length > 1 ? "s" : ""}`,
    `${releases.length} sortie${releases.length > 1 ? "s" : ""}`,
  ]
    .filter(Boolean)
    .join(" · ");
  const failureText = "Cette sélection n'a pas pu être chargée.";
  $: shown = project(tracks, sort, dir, query);
  $: searching = !!query.trim();
  $: context = { kind: "releases", id: key };

  // The banner is a mosaic of what is in the shelf; one sleeve is shown whole,
  // two side by side, three or four as the familiar 2x2.
  $: sleeves = (releases.length ? releases : [null]).slice(0, 4);
  $: mosaic = sleeves.some((r) => r && r.cover) ? sleeves : sleeves.slice(0, 1);
  $: cells = mosaic.length;

  async function load() {
    loading = true;
    loadError = null;
    try {
      await loadReleasesFeed();
      feed = readReleasesFeed();
    } catch (e) {
      if (!feed) loadError = e;
    } finally {
      loading = false;
    }
  }
  onMount(() => {
    if (!feed) load();
  });

  function playAll() {
    if (tracks.length) player.playQueue(tracks, 0, context);
  }
  function shufflePlay() {
    if (tracks.length) player.shufflePlay(tracks, context);
  }
</script>

{#if loading}
  <Skeleton kind="header" />
  <Skeleton kind="list" />
{:else if !feed}
  <LoadFailed
    error={loadError}
    notFound={failureText}
    on:retry={load}
  />
{:else}
  <div in:fadeIn>
    <header class="banner">
      <div
        class="art"
        class:one={cells === 1}
        class:two={cells === 2}
        class:three={cells === 3}
        class:four={cells === 4}
      >
        {#each mosaic as r, i (r?.deezer_id || i)}
          <span class="cell">
            <Cover src={r?.cover || null} alt={r?.title || copy.title} kind="album" eager />
          </span>
        {/each}
      </div>
      <div class="meta">
        <span class="kind"><span class="prefix">Nouveautés · </span>{facts}{#if total}<span class="total"> · {span(total)}</span>{/if}</span>
        <h1>{copy.title}</h1>
      </div>
    </header>

    <div class="acts">
      <CollectionActions
        play={{ context, action: playAll, disabled: !tracks.length }}
        second={{ label: "Mélanger", icon: "shuffle", action: shufflePlay, disabled: !tracks.length }}
      />
    </div>

    {#if tracks.length}
      <div class="tools">
        <ListTools bind:query sorts={SORTS} bind:sort bind:dir placeholder="Rechercher dans cette sélection…" name="Rechercher dans cette sélection" />
      </div>
      {#if searching && !shown.length}
        <p class="muted empty-hint">Aucun titre ne correspond à « {query} ».</p>
      {:else}
        <TrackList tracks={shown} {context} numbered headers />
      {/if}
    {:else}
      <div class="empty">
        <p class="empty-title">Rien par ici pour l'instant</p>
        <a class="btn btn-ghost" href="#/releases"><Icon name="sparkles" size={15} /> Voir les nouveautés</a>
      </div>
    {/if}
  </div>
{/if}

<style>
  /* The playlist page's band, copied rather than shared: this page is a
     read-only sibling, and the playlist file owns its own editing rules. */
  .banner {
    display: flex;
    align-items: flex-end;
    gap: 28px;
    margin: calc(-1 * var(--page-y)) calc(-1 * var(--page-x)) 20px;
    padding: 40px var(--page-x) 28px;
    background: var(--s2);
    border-bottom: 1px solid var(--ln);
  }
  .art {
    display: grid;
    gap: 2px;
    width: 200px;
    flex: none;
    aspect-ratio: 1 / 1;
    border-radius: var(--r-cover);
    overflow: hidden;
    background: var(--s2);
  }
  .art.one {
    grid-template-columns: 1fr;
  }
  .art.two {
    grid-template-columns: 1fr 1fr;
  }
  .art.three,
  .art.four {
    grid-template-columns: 1fr 1fr;
    grid-template-rows: 1fr 1fr;
  }
  .art.three .cell:last-child {
    grid-column: 1 / -1;
  }
  .cell {
    min-width: 0;
    min-height: 0;
    overflow: hidden;
  }
  .cell :global(.cover) {
    border-radius: 0;
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 8px;
    min-width: 0;
    max-width: 62ch;
  }
  .kind {
    font-family: var(--font-mono);
    font-size: 12px;
    letter-spacing: 0.04em;
    color: var(--dim);
    min-width: 0;
  }
  h1 {
    margin: 0;
    font-family: var(--font-display);
    font-weight: 800;
    text-wrap: balance;
    font-size: var(--title-entity);
    line-height: 0.95;
    letter-spacing: -0.04em;
    overflow-wrap: anywhere;
  }
  .empty-hint {
    margin-top: 18px;
  }
  .empty {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 8px;
    margin-top: 20px;
    padding: 24px;
    border: 1px dashed var(--ln);
    border-radius: var(--r-card);
  }
  .empty-title {
    margin: 0;
    font-family: var(--font-display);
    font-size: 20px;
    font-weight: 600;
  }
  .empty .btn {
    margin-top: 6px;
  }

  .acts,
  .tools {
    margin: 0 0 16px;
  }
  @media (max-width: 640px) {
    .banner {
      flex-direction: row;
      align-items: center;
      gap: 14px;
      padding: 16px var(--page-x) 16px;
    }
    .art {
      width: 96px;
    }
    .meta {
      gap: 6px;
    }
    .kind {
      line-height: 1.5;
    }
    .kind .prefix,
    .kind .total {
      /* The sleeve and the title already carry the band; on a phone those are
         the two facts that push the line to a second row. */
      display: none;
    }
  }
</style>
