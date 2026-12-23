<script>
  import { push } from "svelte-spa-router";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import { onMount, onDestroy } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { isAdmin, toasts } from "../lib/stores.js";
  import { subscribeToPodcast, buildPodcastMenu } from "../lib/actions.js";
  import { openMenuAt, keepNativeMenu, menuKey } from "../lib/trackmenu.js";
  import Cover from "../components/Cover.svelte";
  import PodcastCard from "../components/PodcastCard.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import Icon from "../components/Icon.svelte";
  import { fadeIn } from "../lib/motion.js";
  import { keyed } from "../lib/keyed.js";

  // Inside the library's "Podcasts" chip: the library already says where you are.
  export let embedded = false;

  let channels = null;
  let loading = true;
  let loadError = null;

  // search
  let q = "";
  let searchResults = [];
  let searching = false;
  let searchError = null;
  let searchedFor = "";
  let timer;
  let seq = 0;

  onMount(load);
  let alive = true;
  onDestroy(() => {
    alive = false;
    clearTimeout(timer);
  });

  async function load() {
    loading = true;
    loadError = null;
    try {
      const r = await api.podcasts();
      channels = r?.podcasts || [];
    } catch (e) {
      if (channels === null) loadError = e;
    }
    loading = false;
  }

  function menu(e, show) {
    if (keepNativeMenu(e)) return;
    openMenuAt(e, buildPodcastMenu(show, push, { subscribed: true }), e.currentTarget);
  }

  const isShowLink = (term) => /deezer\.com\/.*(show|episode)\//.test(term);

  function onInput() {
    clearTimeout(timer);
    const term = q.trim();
    searchError = null;
    if (!term) {
      searchResults = [];
      searching = false;
      return;
    }
    searching = true;
    timer = setTimeout(() => runSearch(term), 300);
  }

  async function runSearch(term) {
    const mine = ++seq;
    searchedFor = term;
    searchError = null;
    try {
      const r = await api.searchPodcasts(term);
      if (mine === seq) searchResults = r?.podcasts || [];
    } catch (e) {
      if (mine === seq) {
        searchResults = [];
        searchError = e;
      }
    } finally {
      if (mine === seq) searching = false;
    }
  }

  // Allow pasting a direct Deezer show URL and pressing Enter to add it.
  // The server reads the whole show first (seconds): the field says it is at
  // work, a second Enter asks nothing, and whoever left meanwhile stays where
  // they are.
  let adding = false;
  async function onSubmit() {
    const term = q.trim();
    if (adding || !isShowLink(term)) return;
    adding = true;
    clearTimeout(timer); // a link is added, not searched for
    seq++;
    searching = false;
    try {
      const c = await api.subscribePodcast(term);
      toasts.push("Podcast ajouté");
      if (!alive) return;
      q = "";
      searchResults = [];
      if (c?.id) push("/podcast/" + c.id);
    } catch (e) {
      const cause = failureCause(e);
      toasts.push(`Le podcast n'a pas pu être ajouté${cause ? ` : ${cause}` : ""}.`, "error");
    } finally {
      adding = false;
    }
  }
</script>

<div>
  {#if !embedded}
    <div class="head">
      <h1 class="page-title">Podcasts</h1>
    </div>
  {/if}

  {#if $isAdmin && CAN_KEEP}
    <form class="search" on:submit|preventDefault={onSubmit} aria-busy={adding}>
      <label class="field">
        <Icon name="search" size={16} />
        <input
          placeholder="Nom du podcast ou lien Deezer…"
          aria-label="Chercher ou ajouter un podcast"
          bind:value={q}
          readonly={adding}
          on:input={onInput}
        />
      </label>
      {#if adding}
        <span class="adding" role="status" transition:fadeIn>
          <span class="spin" data-motion="status" aria-hidden="true"></span>Ajout…
        </span>
      {/if}
    </form>

    {#if q.trim()}
      {#if searching || adding}
        <Skeleton kind="list" />
      {:else if searchError}
        <LoadFailed error={searchError} inline on:retry={() => runSearch(searchedFor || q.trim())} />
      {:else if searchResults.length}
        <h2>Résultats</h2>
        <div class="grid" in:fadeIn>
          {#each keyed(searchResults, (p) => p.deezer_id) as { item: p, rowKey } (rowKey)}
            <PodcastCard item={p} />
          {/each}
        </div>
      {:else}
        <p class="muted empty" in:fadeIn>Aucun podcast pour « {q} ».</p>
      {/if}
    {/if}
  {/if}

  {#if !embedded}<h2 class:hidden={$isAdmin && q.trim()}>Mes podcasts</h2>{/if}
  {#if (loading || channels === null) && !loadError}
    <Skeleton kind="list" />
  {:else if channels === null}
    <LoadFailed error={loadError} on:retry={load} />
  {:else if !channels.length}
    <p class="muted empty" in:fadeIn>Aucun abonnement pour l'instant.</p>
  {:else}
    <div class="grid" class:hidden={$isAdmin && q.trim()} in:fadeIn>
      {#each channels as c (c.id)}
        <div
          class="card"
          role="button"
          tabindex="0"
          title={c.title}
          aria-haspopup="menu"
          on:click={() => push("/podcast/" + c.id)}
          on:contextmenu={(e) => menu(e, c)}
          on:keydown={(e) => {
            if (!menuKey(e, (ev) => menu(ev, c)) && e.key === "Enter") push("/podcast/" + c.id);
          }}
        >
          <Cover src={c.cover} alt={c.title} kind="podcast" fallbackId={c.id} />
          <div class="meta">
            <div class="title">{c.title}</div>
            <div class="sub muted">
              {c.episode_count} épisode{c.episode_count > 1 ? "s" : ""}
              {#if c.auto_archive}<span class="auto" title="Nouveaux épisodes archivés automatiquement"><Icon name="archive" size={12} /> auto</span>{/if}
            </div>
          </div>
        </div>
      {/each}
    </div>
  {/if}
</div>

<style>
  h2 {
    margin: 20px 0 12px;
  }
  h2.hidden {
    display: none;
  }
  .search {
    position: relative;
    margin-bottom: 18px;
  }
  .search .field:focus-within {
    border-color: var(--ac-text);
    color: var(--tx);
  }
  .search[aria-busy="true"] input {
    padding-right: 104px;
  }
  .adding {
    position: absolute;
    inset: 0 14px 0 auto;
    display: inline-flex;
    align-items: center;
    gap: 8px;
    color: var(--text-dim);
    font-size: 0.85rem;
    pointer-events: none;
  }
  .spin {
    width: 14px;
    height: 14px;
    border: 2px solid color-mix(in srgb, currentColor 35%, transparent);
    border-top-color: currentColor;
    border-radius: 50%;
    animation: spin 0.8s linear infinite;
  }
  @keyframes spin {
    to {
      transform: rotate(360deg);
    }
  }
  .search input {
    flex: 1;
    min-width: 0;
    padding: 0;
    border: 0;
    background: none;
    color: var(--tx);
    font: inherit;
    outline: none;
  }
  @media (pointer: coarse) {
    .search .field {
      height: 44px;
    }
  }
  .empty {
    margin-top: 20px;
  }
  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(160px, 1fr));
    gap: 16px;
  }
  .grid.hidden {
    display: none;
  }
  .card {
    padding: 12px;
    border-radius: var(--r-card);
    cursor: pointer;
    transition: background-color var(--dur-instant) var(--ease-standard);
  }
  .card:hover {
    background: var(--bg-hover);
  }
  .meta {
    margin-top: 12px;
  }
  .title {
    font-weight: 700;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .auto {
    display: inline-flex;
    align-items: center;
    gap: 3px;
    margin-left: 6px;
    padding: 1px 7px;
    border-radius: 999px;
    background: color-mix(in srgb, var(--accent) 16%, transparent);
    color: var(--ac-text);
    font-size: 0.72rem;
    font-weight: 700;
    vertical-align: 1px;
  }
  .sub {
    font-size: 0.85rem;
    margin-top: 2px;
  }
</style>
