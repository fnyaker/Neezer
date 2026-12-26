<script>
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { filterField } from "../lib/fieldkeys.js";
  import { onDestroy } from "svelte";
  import { api } from "../lib/api.js";
  import { toasts } from "../lib/stores.js";
  import { duration as fmtDuration, artistLine } from "../lib/format.js";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";
  import { modalFocus } from "../lib/modal.js";
  import { iconOf, offMain, sourceTitle, localFile } from "../lib/sources.js";
  import { sheet, veil } from "../lib/motion.js";
  import { toBody } from "../lib/portal.js";
  import Cover from "./Cover.svelte";
  import { keyed } from "../lib/keyed.js";

  // Modal (desktop) / bottom-sheet (mobile) to add tracks to a playlist. Search
  // covers both Deezer and the local library (the /search endpoint merges them),
  // so a single box adds either kind. Adds are fully optimistic: the box ticks
  // instantly and the parent page performs (and sequences) the actual API call.
  // Same grammar as PlaylistPicker: a ticked box IS the add, once per opening.
  // A title the playlist already held (`existingIds`) has a yellow box that can
  // still be ticked: a list may hold a title twice.
  export let existingIds = new Set();
  export let onclose = null;
  export let onadd = null; // (track) => void — owns the API call

  let q = "";
  let results = [];
  let loading = false;
  let searchError = null;
  let added = new Set();
  let timer = null;

  function onInput() {
    clearTimeout(timer);
    searchError = null;
    // No verdict before the answer: « Aucun résultat » flashed at the first key.
    loading = !!q.trim();
    timer = setTimeout(search, 280);
  }

  // Sequence guard: a slow earlier query must not overwrite a newer one's
  // results (typing "dire straits" could land back on the "dir" results).
  let seq = 0;
  async function search() {
    const term = q.trim();
    const mine = ++seq;
    searchError = null;
    if (!term) {
      results = [];
      loading = false;
      return;
    }
    loading = true;
    try {
      const r = await api.search(term);
      if (mine === seq) results = r.tracks || [];
    } catch (e) {
      if (mine === seq) {
        results = [];
        searchError = e;
      }
    } finally {
      if (mine === seq) loading = false;
    }
  }

  async function add(track) {
    const id = trackKey(track);
    if (added.has(id)) return;
    added = new Set(added).add(id);
    let ok = true;
    try {
      ok = onadd ? (await onadd(track)) !== false : true;
    } catch {
      ok = false;
    }
    if (ok) toasts.push("Ajouté à la playlist", "info", 2400);
    else {
      // Only this row: another one may have been added while it was refused.
      added = new Set(added);
      added.delete(id);
    }
  }

  const boxLabel = (t, on, has) =>
    on ? `« ${t.title} » ajouté à la playlist` : `Ajouter « ${t.title} »${has ? " (déjà dans la playlist)" : ""}`;

  function onKey(e) {
    if (e.key === "Escape") onclose?.();
  }

  // Hand the focus back to the button that opened the sheet (the page's +):
  // the router keeps that page mounted, so the element is still there. Read at
  // INIT — by mount time the autofocused search box already holds the focus.
  let returnFocus = typeof document !== "undefined" ? document.activeElement : null;
  onDestroy(() => {
    if (returnFocus && returnFocus.isConnected) returnFocus.focus?.({ preventScroll: true });
  });
</script>

<svelte:window on:keydown={onKey} />

<!-- svelte-ignore a11y-click-events-have-key-events a11y-no-static-element-interactions -->
<div class="backdrop" use:toBody transition:veil={{ for: "sheet" }} on:click={() => onclose?.()}>
  <div
    class="sheet"
    transition:sheet
    on:click|stopPropagation
    role="dialog"
    aria-modal="true"
    tabindex="-1"
    aria-label="Ajouter des titres"
    use:modalFocus={{ initial: ".searchbox input" }}
  >
    <header>
      <div class="ttl">
        <h2>Ajouter des titres</h2>
      </div>
      <button type="button" class="close" on:click={() => onclose?.()} aria-label="Fermer">
        <Icon name="close" size={18} />
      </button>
    </header>

    <label class="searchbox">
      <Icon name="search" size={16} />
      <!-- svelte-ignore a11y-autofocus -->
      <input use:filterField placeholder="Rechercher un titre…" aria-label="Rechercher un titre" bind:value={q} on:input={onInput} autofocus />
    </label>

    <div class="results">
      {#if loading && !results.length}
        <p class="state">Recherche…</p>
      {:else if searchError}
        <LoadFailed error={searchError} inline on:retry={() => search()} />
      {:else if q.trim() && !results.length}
        <p class="state">Aucun résultat pour « {q.trim()} ».</p>
      {/if}

      {#each keyed(results, trackKey) as { item: t, rowKey } (rowKey)}
        {@const on = added.has(trackKey(t))}
        {@const has = !on && existingIds.has(trackKey(t))}
        <div class="res">
          <span class="thumb"><Cover src={t.album?.cover} alt={t.title} size={40} kind="track" fallbackId={trackRef(t)} /></span>
          <span class="meta">
            <span class="t">
              {#if offMain(t.source)}<span class="src" title={sourceTitle(t.source)}><Icon name={iconOf(t.source)} size={12} /></span>{:else if localFile(t)}<span class="src" title="Fichier local"><Icon name="cloudOff" size={12} /></span>{/if}
              <span class="tt">{t.title}</span>
            </span>
            <span class="sub2">{artistLine(t)}{t.album?.title ? " · " + t.album.title : ""}</span>
          </span>
          <span class="dur mono">{fmtDuration(t.duration)}</span>
          <button
            type="button"
            class="box"
            class:on
            class:has
            role="checkbox"
            aria-checked={on}
            aria-label={boxLabel(t, on, has)}
            disabled={on}
            on:click={() => add(t)}
          >
            {#if on || has}<Icon name="check" size={14} />{/if}
          </button>
        </div>
      {/each}
    </div>
  </div>
</div>

<style>
  /* The veil is the theme's ink at 60 % — the same rule as PlaylistPicker. */
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 400;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 20px;
    background: color-mix(in srgb, var(--onac) 60%, transparent);
    overscroll-behavior: contain;
    touch-action: none;
  }
  .sheet {
    width: min(520px, 100%);
    min-width: 0;
    max-width: 100%;
    max-height: min(720px, calc(100vh - 40px));
    max-height: min(720px, calc(100dvh - 40px));
    box-sizing: border-box;
    display: flex;
    flex-direction: column;
    gap: 16px;
    padding: 24px;
    background: var(--s1);
    border: 1px solid var(--ln);
    border-radius: 24px;
    color: var(--tx);
    box-shadow: 0 24px 64px color-mix(in srgb, var(--onac) 45%, transparent);
    touch-action: auto;
  }
  header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
  }
  .ttl {
    min-width: 0;
  }
  .ttl h2 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 24px;
    font-weight: 700;
    letter-spacing: -0.02em;
    line-height: 1.1;
  }
  .close {
    flex: none;
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    border-radius: 999px;
    background: var(--s2);
    color: var(--tx);
  }
  .close:hover {
    background: color-mix(in srgb, var(--tx) 12%, var(--s2));
  }
  .searchbox {
    display: flex;
    align-items: center;
    gap: 8px;
    height: 44px;
    flex: none;
    padding: 0 14px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    background: var(--bg);
    color: var(--dim);
    font-size: 14px;
  }
  .searchbox:focus-within {
    border-color: var(--ac-text);
    color: var(--tx);
  }
  .searchbox input {
    flex: 1;
    min-width: 0;
    border: none;
    background: none;
    outline: none;
    color: var(--tx);
    font: inherit;
  }
  .searchbox input::placeholder {
    color: var(--dim);
    opacity: 1;
  }
  .results {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-height: 0;
    overflow-y: auto;
    margin: 0 -6px;
    padding: 0 6px;
  }
  .state {
    margin: 0;
    padding: 18px 6px;
    text-align: center;
    color: var(--dim);
    font-size: 14px;
  }
  .res {
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 56px;
    padding: 8px;
    border-radius: 12px;
  }
  .res:hover {
    background: var(--s2);
  }
  .thumb {
    flex: none;
    width: 40px;
    height: 40px;
  }
  .meta {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 1px;
  }
  .t {
    display: flex;
    align-items: center;
    gap: 4px;
    min-width: 0;
    font-weight: 600;
    font-size: 15px;
  }
  .tt {
    min-width: 0;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .src {
    flex: none;
    display: inline-flex;
    color: var(--dim);
  }
  .sub2 {
    font-size: 12px;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .dur {
    flex: none;
    font-size: 12px;
    color: var(--dim);
  }
  .box {
    flex: none;
    display: grid;
    place-items: center;
    width: 26px;
    height: 26px;
    border-radius: 7px;
    border: 2px solid var(--dim);
    color: var(--onac);
    transition:
      background-color var(--dur-fast) var(--ease-standard),
      border-color var(--dur-fast) var(--ease-standard);
  }
  .box:hover:not(:disabled) {
    border-color: var(--tx);
  }
  /* Already in the playlist, and still a box to tick: yellow, not the accent. */
  .box.has {
    background: var(--have);
    border-color: var(--have-ln);
  }
  .box.on {
    background: var(--ac);
    border-color: var(--ac-text);
  }
  .box:disabled {
    cursor: default;
  }
  @media (pointer: coarse) {
    .close {
      width: 44px;
      height: 44px;
    }
    .box {
      width: 30px;
      height: 30px;
    }
  }
  @media (max-width: 640px) {
    .backdrop {
      align-items: flex-end;
      padding: 0;
    }
    .sheet {
      width: 100%;
      max-width: 100%;
      max-height: 92vh;
      max-height: 92dvh;
      border-radius: 24px 24px 0 0;
      border-bottom: none;
      padding: 20px 18px calc(18px + env(safe-area-inset-bottom, 0px));
    }
    .close {
      width: 44px;
      height: 44px;
    }
  }
</style>
