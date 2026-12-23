<script>
  import { copyText } from "../lib/log.js";
  // Réglages → Compte → Liens partagés: every public link this account still
  // holds, newest first. A link is a capability (one track, no account) and it
  // is cut here; the public page lives in neezer/webui/trackshare.py.
  import { createEventDispatcher, onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import LoadFailed from "./LoadFailed.svelte";
  import { formatCount } from "../lib/format.js";
  import { fadeIn } from "../lib/motion.js";
  import { toasts } from "../lib/stores.js";
  import Cover from "./Cover.svelte";
  import Icon from "./Icon.svelte";
  import Hold from "./Hold.svelte";

  import VirtualList from "./VirtualList.svelte";
  import { filterField } from "../lib/fieldkeys.js";

  // The card in « Compte » shows the newest ones and the door to `full`, the page
  // that has them all: a filter, and only the rows on screen in the DOM.
  export let full = false;
  /** The list, shared by the card and the page: read once. */
  export let links = null;
  const FEW = 4;
  const say = createEventDispatcher();
  let query = "";
  const fold = (s) => (s || "").normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase().trim();
  $: needle = fold(query);
  $: all = links || [];
  $: shown = !full
    ? all.slice(0, FEW)
    : needle
      ? all.filter((l) => fold(`${l.track.title} ${l.track.artist}`).includes(needle))
      : all;
  let loading = !links;
  let failed = null; // the error, so its cause can be said
  let busy = null;
  let confirm = null;

  onMount(() => links || load());

  async function load() {
    loading = true;
    failed = null;
    try {
      const r = await api.trackShares();
      links = r.links || [];
    } catch (e) {
      failed = e || { status: 0 };
    }
    loading = false;
  }

  function url(l) {
    return window.location.origin + l.url;
  }

  async function copy(l) {
    if (await copyText(url(l))) toasts.push("Lien copié");
    else toasts.push("Copie impossible — sélectionne le lien", "error");
  }

  async function revoke(l) {
    if (busy) return;
    busy = l.id;
    try {
      await api.revokeTrackShareById(l.id);
      links = links.filter((x) => x.id !== l.id);
      confirm = null;
      toasts.push("Lien révoqué");
    } catch (e) {
      if (e?.status === 404) {
        // Already gone (expired, revoked from the share sheet): done.
        links = links.filter((x) => x.id !== l.id);
        confirm = null;
      } else {
        toasts.push(`Révocation impossible : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
      }
    }
    busy = null;
  }

  function expiry(l) {
    if (!l.expires) return "Sans expiration";
    try {
      return `Expire le ${new Date(l.expires).toLocaleDateString("fr-FR", {
        day: "numeric",
        month: "short",
        year: "numeric",
      })}`;
    } catch {
      return "Expire bientôt";
    }
  }

  function listened(l) {
    if (!l.last_used) return "Pas encore écouté";
    try {
      return `Écouté le ${new Date(l.last_used).toLocaleDateString("fr-FR", {
        day: "numeric",
        month: "short",
      })}`;
    } catch {
      return "Écouté";
    }
  }
</script>

{#snippet row(l)}
  <div class="link" role="listitem">
    <span class="art">
      <Cover src={l.track.cover} alt="" size={42} kind="track" fallbackId={l.track.id} />
    </span>
    <span class="txt">
      <span class="t">{l.track.title}</span>
      <span class="a muted">{l.track.artist}</span>
      <span class="meta muted"><span>{expiry(l)}</span><span>{listened(l)}</span></span>
    </span>
    {#if confirm === l.id}
      <span class="confirm">
        <button class="ghost" on:click={() => (confirm = null)} disabled={busy === l.id}>Annuler</button>
        <button class="danger" on:click={() => revoke(l)} disabled={busy === l.id}>
          {busy === l.id ? "Révocation…" : "Révoquer"}
        </button>
      </span>
    {:else}
      <span class="acts">
        <button class="icon" on:click={() => copy(l)} aria-label="Copier le lien">
          <Icon name="copy" size={17} />
        </button>
        <button
          class="icon cut"
          on:click={() => (confirm = l.id)}
          aria-label="Révoquer le lien"
        >
          <Icon name="trash" size={17} />
        </button>
      </span>
    {/if}
  </div>
{/snippet}

<section class="card" class:full>
  {#if !full}<h2>Liens partagés</h2>{/if}
  <Hold name="s.links" ready={!loading}>
  {#if failed}
    <LoadFailed inline error={failed} notFound="Impossible de charger tes liens." on:retry={load} />
  {:else if !all.length}
    <div class="state">
      <span class="glyph"><Icon name="link" size={18} /></span>
      <span class="muted">Aucun lien pour l'instant.</span>
    </div>
  {:else}
    {#if full && all.length > 12}
      <div class="field find">
        <Icon name="search" size={16} />
        <input
          use:filterField={{ clear: true }}
          type="search"
          placeholder="Titre ou artiste"
          aria-label="Chercher un lien"
          autocomplete="off"
          spellcheck="false"
          bind:value={query}
        />
      </div>
    {/if}
    <div class="links" role="list">
      {#if shown.length > 60}
        <VirtualList items={shown} estimateHeight={77} key={(l) => l.id} let:item>
          {@render row(item)}
        </VirtualList>
      {:else}
        {#each shown as l (l.id)}
          {@render row(l)}
        {/each}
      {/if}
    </div>
    {#if full && !shown.length}
      <p class="muted none" in:fadeIn>Aucun lien ne correspond.</p>
    {:else if !full && all.length > FEW}
      <button class="ghost every" on:click={() => say("all")}>
        Voir les {formatCount(all.length)} liens <Icon name="chevronRight" size={16} />
      </button>
    {/if}
  {/if}
  </Hold>
</section>

<style>
  .state {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 10px;
    flex-wrap: wrap;
    min-height: 74px;
    text-align: center;
    font-size: 0.86rem;
    line-height: 1.45;
  }
  .glyph {
    display: grid;
    place-items: center;
    width: 38px;
    height: 38px;
    border-radius: 12px;
    background: var(--bg-hover);
    color: var(--accent);
  }
  .full {
    padding: 16px 18px;
  }
  .find {
    margin-bottom: 10px;
  }
  .find input {
    flex: 1;
    min-width: 0;
    height: 100%;
    padding: 0;
    border: none;
    background: none;
    color: var(--tx);
    font-size: 14px;
  }
  .find input:focus-visible {
    outline: none;
  }
  .find:focus-within {
    border-color: var(--btn);
  }
  .find input::-webkit-search-cancel-button {
    display: none;
  }
  .none {
    margin: 14px 0 4px;
    text-align: center;
  }
  .every {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    min-height: 44px;
    margin-top: 10px;
  }
  .link {
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 60px;
    padding: 8px 2px;
  }
  .link + .link {
    border-top: 1px solid var(--bg-hover);
  }
  .art {
    flex: none;
    width: 42px;
    height: 42px;
    border-radius: 8px;
    overflow: hidden;
  }
  .art :global(> *) {
    width: 100%;
    height: 100%;
  }
  .txt {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 1px;
  }
  .t {
    font-weight: 600;
    font-size: 0.9rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .a,
  .meta {
    font-size: 0.78rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .meta {
    font-variant-numeric: tabular-nums;
  }
  .acts {
    flex: none;
    display: flex;
    align-items: center;
    gap: 2px;
  }
  .icon {
    display: grid;
    place-items: center;
    width: 40px;
    height: 40px;
    border-radius: 10px;
    color: var(--text-dim);
  }
  .icon:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  .icon.cut:hover {
    color: var(--danger);
  }
  .confirm {
    flex: none;
    display: flex;
    align-items: center;
    gap: 6px;
  }
  .ghost {
    padding: 8px 12px;
    border: 1px solid var(--bg-hover);
    border-radius: 999px;
    font-size: 0.8rem;
    font-weight: 600;
    color: var(--text);
  }
  .ghost:hover:not(:disabled) {
    background: var(--bg-hover);
  }
  .danger {
    padding: 8px 12px;
    border: 1px solid rgba(255, 120, 100, 0.4);
    border-radius: 999px;
    font-size: 0.8rem;
    font-weight: 700;
    color: var(--danger);
  }
  .danger:hover:not(:disabled) {
    background: rgba(255, 120, 100, 0.12);
  }
  .meta {
    display: flex;
    gap: 0 14px;
  }
  .meta span {
    overflow: hidden;
    text-overflow: ellipsis;
  }
  @media (max-width: 560px) {
    /* The two dates on their own line: every row the same height, and the two
       buttons beside the text instead of a line of their own. */
    .meta {
      flex-direction: column;
    }
    .confirm {
      flex-direction: column-reverse;
      align-items: stretch;
    }
  }
</style>
