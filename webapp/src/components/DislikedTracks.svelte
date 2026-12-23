<script>
  // Réglages → Découverte: the artists and the titles the person said they do
  // not like, each with "Retirer" (Deezer's "Manage my dislikes"). Read once when the card
  // opens; a removal is optimistic and puts the row back if the server says no.
  import { onMount } from "svelte";
  import { get } from "svelte/store";
  import { push } from "svelte-spa-router";
  import { api, failureCause } from "../lib/api.js";
  import { fadeIn } from "../lib/motion.js";
  import { disliked, dislikedArtists, isArtistDisliked } from "../lib/stores.js";
  import { buildTrackMenu, buildEntityMenu, toggleDislike, toggleArtistDislike } from "../lib/actions.js";
  import { openMenuAt, keepNativeMenu, menuKey } from "../lib/trackmenu.js";
  import { trackKey } from "../lib/trackkey.js";
  import { artistLine } from "../lib/format.js";
  import { entityRef } from "../lib/entity.js";
  import Avatar from "./Avatar.svelte";
  import Cover from "./Cover.svelte";
  import Icon from "./Icon.svelte";
  import Hold from "./Hold.svelte";
  import { keyed } from "../lib/keyed.js";

  const PAGE = 30;
  let tracks = null;
  let artists = [];
  let failed = "";
  let shown = PAGE;
  let shownArtists = PAGE;

  async function load() {
    failed = "";
    try {
      const r = await api.myDislikes();
      artists = r.artists || [];
      tracks = r.tracks || [];
    } catch (e) {
      failed = failureCause(e) || "le serveur ne répond pas";
    }
  }

  // The removal is the heart's own write (lib/actions.js toggleDislike): it
  // goes through the per-title write lane and is laid over a favourite-ids read
  // still on its way — written directly, that read landed afterwards with the
  // server's earlier word and marked the title disliked again everywhere.
  async function remove(t) {
    const id = trackKey(t);
    const i = tracks.indexOf(t);
    tracks = tracks.filter((x) => x !== t);
    // This list IS the server's word: the store may not hold the title yet (its
    // ids still loading), and toggleDislike toggles what the store says.
    if (!get(disliked).has(id)) disliked.add(id);
    await toggleDislike(t, { quiet: true });
    // toggleDislike puts the title back (and says the failure) when the server
    // refused; the row comes back with it.
    if (get(disliked).has(id) && !tracks.includes(t)) {
      tracks = [...tracks.slice(0, i), t, ...tracks.slice(i)];
    }
  }

  async function removeArtist(a) {
    const i = artists.indexOf(a);
    artists = artists.filter((x) => x !== a);
    if (!isArtistDisliked(get(dislikedArtists), a)) dislikedArtists.add(entityRef(a));
    await toggleArtistDislike(a, { quiet: true });
    if (isArtistDisliked(get(dislikedArtists), a) && !artists.includes(a)) {
      artists = [...artists.slice(0, i), a, ...artists.slice(i)];
    }
  }

  function menu(e, items) {
    if (keepNativeMenu(e)) return;
    openMenuAt(e, items(), e.currentTarget);
  }
  const trackMenu = (t) => () => buildTrackMenu(t, push);
  const artistMenu = (a) => () => buildEntityMenu("artist", a, push);

  onMount(load);
</script>

<section class="card">
  <h2>Je n'aime pas</h2>
  <Hold name="s.disliked" ready={tracks !== null || !!failed}>  {#if failed}
    <div class="state">
      <span class="muted">Liste indisponible : {failed}.</span>
      <button class="ghost-btn" on:click={load}><Icon name="refresh" size={15} /> Réessayer</button>
    </div>
  {:else if !tracks.length && !artists.length}
    <div class="state empty">
      <Icon name="thumbsDown" size={18} />
      <span class="muted">Aucun pour l'instant.</span>
    </div>
  {:else}
    <div in:fadeIn>
    {#if artists.length}
    <p class="label-mono sub">Artistes</p>
    <ul class="list">
      {#each keyed(artists.slice(0, shownArtists), entityRef) as { item: a, rowKey } (rowKey)}
        <!-- svelte-ignore a11y-no-static-element-interactions a11y-no-noninteractive-element-interactions -->
        <li
          tabindex="-1"
          data-hold
          on:contextmenu={(e) => menu(e, artistMenu(a))}
          on:keydown={(e) => menuKey(e, (ev) => menu(ev, artistMenu(a)))}
        >
          <span class="cov"><Avatar src={a.picture} name={a.name} size={44} /></span>
          <span class="txt"><span class="t">{a.name}</span></span>
          <button class="ghost-btn rm" on:click={() => removeArtist(a)} aria-label="Retirer {a.name} de « Je n'aime pas »">
            Retirer
          </button>
        </li>
      {/each}
    </ul>
    {#if artists.length > shownArtists}
      <button class="ghost-btn more" on:click={() => (shownArtists += PAGE)}>
        Afficher {Math.min(PAGE, artists.length - shownArtists)} de plus
      </button>
    {/if}
    {/if}
    {#if tracks.length}
    <p class="label-mono sub">Titres</p>
    <ul class="list">
      {#each keyed(tracks.slice(0, shown), trackKey) as { item: t, rowKey } (rowKey)}
        <!-- svelte-ignore a11y-no-static-element-interactions a11y-no-noninteractive-element-interactions -->
        <li
          tabindex="-1"
          data-hold
          on:contextmenu={(e) => menu(e, trackMenu(t))}
          on:keydown={(e) => menuKey(e, (ev) => menu(ev, trackMenu(t)))}
        >
          <span class="cov"><Cover src={t.album?.cover} alt={t.title} kind="track" /></span>
          <span class="txt">
            <span class="t">{t.title}</span>
            <span class="a muted">{artistLine(t)}</span>
          </span>
          <button class="ghost-btn rm" on:click={() => remove(t)} aria-label="Retirer {t.title} de « Je n'aime pas »">
            Retirer
          </button>
        </li>
      {/each}
    </ul>
    {#if tracks.length > shown}
      <button class="ghost-btn more" on:click={() => (shown += PAGE)}>
        Afficher {Math.min(PAGE, tracks.length - shown)} de plus
      </button>
    {/if}
    {/if}
    </div>
  {/if}
  </Hold>
</section>

<style>
  .ghost-btn {
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 8px 15px;
    min-height: 36px;
    border-radius: 999px;
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.85rem;
    white-space: nowrap;
  }
  .ghost-btn:hover {
    color: var(--text);
    border-color: var(--text-dim);
  }
  .state {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    padding: 6px 0 2px;
  }
  .state.empty {
    color: var(--text-dim);
    align-items: flex-start;
  }
  .sub {
    margin: 14px 0 0;
  }
  .list {
    list-style: none;
    margin: 4px 0 0;
    padding: 0;
    display: flex;
    flex-direction: column;
  }
  li {
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 56px;
    padding: 6px 0;
    border-top: 1px solid var(--bg-hover);
  }
  li:first-child {
    border-top: none;
  }
  .cov {
    width: 44px;
    height: 44px;
    flex: none;
    border-radius: 6px;
    overflow: hidden;
  }
  .txt {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .t,
  .a {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .t {
    font-weight: 600;
  }
  .a {
    font-size: 0.85rem;
  }
  .rm {
    flex: none;
  }
  .more {
    margin-top: 10px;
  }
</style>
