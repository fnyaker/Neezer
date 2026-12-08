<script>
  // Réglages → Découverte: the titles the person said they do not like, each
  // with "Retirer" (Deezer's "Manage my dislikes"). Read once when the card
  // opens; a removal is optimistic and puts the row back if the server says no.
  import { onMount } from "svelte";
  import { get } from "svelte/store";
  import { push } from "svelte-spa-router";
  import { api, failureCause } from "../lib/api.js";
  import { fadeIn } from "../lib/motion.js";
  import { disliked } from "../lib/stores.js";
  import { buildTrackMenu, toggleDislike } from "../lib/actions.js";
  import { openMenuAt, keepNativeMenu, menuKey } from "../lib/trackmenu.js";
  import { trackKey } from "../lib/trackkey.js";
  import { artistLine } from "../lib/format.js";
  import Cover from "./Cover.svelte";
  import Icon from "./Icon.svelte";

  const PAGE = 30;
  let tracks = null;
  let failed = "";
  let shown = PAGE;

  async function load() {
    failed = "";
    try {
      tracks = (await api.myDislikes()).tracks || [];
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

  function menu(e, track) {
    if (keepNativeMenu(e)) return;
    openMenuAt(e, buildTrackMenu(track, push), e.currentTarget);
  }

  onMount(load);
</script>

<section class="card">
  <h2>Titres que vous n'aimez pas</h2>
  {#if failed}
    <div class="state">
      <span class="muted">Liste indisponible : {failed}.</span>
      <button class="ghost-btn" on:click={load}><Icon name="refresh" size={15} /> Réessayer</button>
    </div>
  {:else if tracks === null}
    <div class="state"><span class="muted">Chargement…</span></div>
  {:else if !tracks.length}
    <div class="state empty">
      <Icon name="thumbsDown" size={18} />
      <span class="muted">Aucun pour l'instant.</span>
    </div>
  {:else}
    <ul class="list" in:fadeIn>
      {#each tracks.slice(0, shown) as t (trackKey(t))}
        <!-- svelte-ignore a11y-no-static-element-interactions a11y-no-noninteractive-element-interactions -->
        <li
          tabindex="-1"
          on:contextmenu={(e) => menu(e, t)}
          on:keydown={(e) => menuKey(e, (ev) => menu(ev, t))}
        >
          <span class="cov"><Cover src={t.album?.cover} alt={t.title} kind="album" /></span>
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
</section>

<style>
  .card {
    background: var(--bg-card);
    border-radius: var(--radius);
    padding: 20px;
    margin-bottom: 18px;
  }
  .card h2 {
    margin-top: 0;
    font-size: 1.05rem;
  }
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
