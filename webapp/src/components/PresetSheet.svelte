<script>
  // Every preset, in its own sheet: the equalizer's card stays as short with
  // fifty of them as with none. A tap is heard at once and the sheet stays, so
  // presets are compared by ear; « Revenir » gives back what played before.
  import { createEventDispatcher, onDestroy, onMount, tick } from "svelte";
  import { fxPresetsSort, fxPresetsUsed } from "../lib/stores.js";
  import { curvePath, presetGroups } from "../lib/eqpresets.js";
  import { collapse, sheet, veil } from "../lib/motion.js";
  import { toBody } from "../lib/portal.js";
  import Icon from "./Icon.svelte";

  /** The card's own list, the one being heard, whether something was tried. */
  export let items = [];
  export let activeId = null;
  export let selectedId = null;
  export let dirty = false;
  export let tried = false;

  const say = createEventDispatcher();
  let query = "";
  let open = null; // the row whose actions show
  let renaming = null;
  let draft = "";
  let sheetEl = null;
  let nameEl = null;
  let back = null;

  // The order of the moment it opened: a tap must not make the rows jump.
  const used = { ...$fxPresetsUsed };
  $: mine = items.filter((p) => !p.builtin).length;
  $: groups = presetGroups(items, { query, sort: $fxPresetsSort, used });

  onMount(() => {
    back = document.activeElement;
    tick().then(() => {
      sheetEl?.focus({ preventScroll: true });
      sheetEl?.querySelector('[data-now="true"]')?.scrollIntoView({ block: "center" });
    });
  });
  onDestroy(() => back?.isConnected && back.focus?.({ preventScroll: true }));

  const close = () => say("close");

  async function rename(p) {
    renaming = p.id;
    draft = p.name;
    await tick();
    nameEl?.focus({ preventScroll: true });
    nameEl?.select();
  }
  function renamed(p) {
    if (renaming !== p.id) return;
    const name = draft.trim();
    renaming = null;
    open = null;
    if (name && name !== p.name) say("rename", { preset: p, name });
  }
  function nameKey(e, p) {
    if (e.key === "Enter") renamed(p);
    else if (e.key === "Escape") {
      e.stopPropagation();
      renaming = null;
    }
  }

  function key(e) {
    if (e.key === "Escape") {
      e.preventDefault();
      close();
      return;
    }
    if (e.key !== "Tab" || !sheetEl) return;
    const all = [...sheetEl.querySelectorAll("button, input")].filter((el) => !el.disabled && el.offsetParent !== null);
    if (!all.length) return;
    const at = document.activeElement;
    if (e.shiftKey && (at === all[0] || at === sheetEl)) {
      e.preventDefault();
      all[all.length - 1].focus();
    } else if (!e.shiftKey && at === all[all.length - 1]) {
      e.preventDefault();
      all[0].focus();
    }
  }
</script>

<div
  class="overlay"
  role="presentation"
  use:toBody
  transition:veil={{ for: "sheet" }}
  on:click={(e) => e.target === e.currentTarget && close()}
>
  <!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
  <div
    class="sheet"
    role="dialog"
    aria-modal="true"
    aria-label="Préréglages"
    tabindex="-1"
    transition:sheet
    bind:this={sheetEl}
    on:keydown={key}
  >
    <header>
      <h2>Préréglages</h2>
      <button type="button" class="close" on:click={close} aria-label="Fermer"><Icon name="close" size={18} /></button>
    </header>

    {#if mine > 7}
      <label class="searchbox">
        <Icon name="search" size={16} />
        <input type="search" placeholder="Rechercher" aria-label="Rechercher un préréglage" bind:value={query} autocomplete="off" />
      </label>
    {/if}
    {#if mine > 2}
      <div class="sort" role="group" aria-label="Ordre">
        {#each [["recent", "Récents"], ["name", "Nom"]] as [id, label]}
          <button type="button" aria-pressed={$fxPresetsSort === id} on:click={() => fxPresetsSort.set(id)}>{label}</button>
        {/each}
      </div>
    {/if}

    <div class="list">
      {#each groups as g (g.id)}
        <h3>{g.title}</h3>
        {#each g.items as p (p.id)}
          <div class="row" class:now={activeId === p.id} data-now={selectedId === p.id}>
            {#if renaming === p.id}
              <input
                class="name-in"
                bind:this={nameEl}
                bind:value={draft}
                maxlength="40"
                aria-label="Nom du préréglage"
                on:keydown={(e) => nameKey(e, p)}
                on:blur={() => renamed(p)}
              />
            {:else}
              <button type="button" class="pick" aria-pressed={activeId === p.id} on:click={() => say("use", p)}>
                <svg class="curve" viewBox="0 0 56 28" width="56" height="28" aria-hidden="true">
                  <path class="zero" d="M2 14H54" />
                  <path d={curvePath(p.bands, 56, 28)} />
                </svg>
                <span class="nm">{p.name}</span>
                {#if selectedId === p.id && dirty && !p.builtin}<span class="mod">modifié</span>{/if}
                {#if activeId === p.id}<Icon name="check" size={16} />{/if}
              </button>
            {/if}
            {#if !p.builtin}
              <button
                type="button"
                class="ico"
                class:on={p.fav}
                aria-pressed={!!p.fav}
                aria-label={`Favori : ${p.name}`}
                on:click={() => say("fav", p)}
              ><Icon name={p.fav ? "heartFilled" : "heart"} size={18} /></button>
            {/if}
            <button
              type="button"
              class="ico"
              aria-expanded={open === p.id}
              aria-label={`Actions : ${p.name}`}
              on:click={() => (open = open === p.id ? null : p.id)}
            ><Icon name="more" size={18} /></button>
          </div>
          {#if open === p.id}
            <div class="acts" transition:collapse>
              {#if !p.builtin}
                <button type="button" on:click={() => rename(p)}><Icon name="edit" size={16} /> Renommer</button>
              {/if}
              <button type="button" on:click={() => { open = null; say("copy", p); }}><Icon name="copy" size={16} /> Dupliquer</button>
              {#if !p.builtin}
                <button type="button" on:click={() => { open = null; say("remove", p); }}><Icon name="trash" size={16} /> Supprimer</button>
              {/if}
            </div>
          {/if}
        {/each}
      {:else}
        <p class="none">Aucun préréglage à ce nom.</p>
      {/each}
    </div>

    <footer>
      <button type="button" class="btn btn-ghost" disabled={!tried} on:click={() => say("revert")}>Revenir</button>
      <button type="button" class="btn btn-primary" on:click={close}>{tried ? "Garder" : "Fermer"}</button>
    </footer>
  </div>
</div>

<style>
  .overlay {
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
    width: min(460px, 100%);
    height: min(640px, calc(100dvh - 40px));
    box-sizing: border-box;
    display: flex;
    flex-direction: column;
    gap: 14px;
    padding: 24px 24px 18px;
    background: var(--s1);
    border: 1px solid var(--ln);
    border-radius: 24px;
    color: var(--tx);
    box-shadow: 0 24px 64px color-mix(in srgb, var(--onac) 45%, transparent);
    touch-action: auto;
  }
  .sheet:focus {
    outline: none;
  }
  header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
  }
  h2 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 24px;
    font-weight: 700;
    letter-spacing: -0.02em;
    line-height: 1.1;
  }
  .close {
    flex: none;
    width: 36px;
    height: 36px;
    display: grid;
    place-items: center;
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
    font-size: 15px;
  }
  .sort {
    display: flex;
    flex: none;
    gap: 4px;
    padding: 3px;
    border-radius: 999px;
    background: var(--bg);
  }
  .sort button {
    flex: 1;
    min-height: 36px;
    border-radius: 999px;
    color: var(--dim);
    font-size: 14px;
    font-weight: 600;
    transition: background-color var(--dur-fast) var(--ease-standard), color var(--dur-fast) var(--ease-standard);
  }
  .sort button[aria-pressed="true"] {
    background: var(--s2);
    color: var(--tx);
  }
  .list {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    overscroll-behavior: contain;
    margin: 0 -8px;
    padding: 0 8px;
  }
  h3 {
    margin: 14px 0 4px;
    font-size: 13px;
    font-weight: 600;
    color: var(--dim);
  }
  h3:first-child {
    margin-top: 0;
  }
  .row {
    display: flex;
    align-items: center;
    min-height: 52px;
    margin: 0 -8px;
    border-radius: 12px;
  }
  .row:hover {
    background: var(--s2);
  }
  .pick {
    flex: 1;
    min-width: 0;
    min-height: 52px;
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 0 8px;
    border-radius: 12px;
    text-align: left;
    font: inherit;
    font-size: 15px;
    font-weight: 600;
    color: var(--tx);
  }
  .curve {
    flex: none;
    fill: none;
    stroke: var(--dim);
    stroke-width: 2;
    stroke-linecap: round;
  }
  .curve .zero {
    stroke: var(--ln);
    stroke-width: 1;
  }
  .now .pick,
  .now .curve {
    color: var(--ac-text);
    stroke: var(--ac-text);
  }
  .now .curve .zero {
    stroke: var(--ln);
  }
  .nm {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .mod {
    flex: none;
    font-size: 13px;
    font-weight: 500;
    color: var(--dim);
  }
  .ico {
    flex: none;
    width: 44px;
    height: 44px;
    display: grid;
    place-items: center;
    border-radius: 999px;
    color: var(--dim);
  }
  .ico:hover,
  .ico[aria-expanded="true"] {
    color: var(--tx);
  }
  .ico.on {
    color: var(--ac-text);
  }
  .name-in {
    flex: 1;
    min-width: 0;
    height: 44px;
    margin: 4px 0 4px 8px;
    padding: 0 14px;
    border-radius: 12px;
    border: 1px solid var(--ac-text);
    background: var(--bg);
    color: var(--tx);
    font: inherit;
    font-size: 15px;
    outline: none;
  }
  .acts {
    display: flex;
    flex-wrap: wrap;
    gap: 4px 8px;
    padding: 0 0 8px 68px;
  }
  .acts button {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    min-height: 44px;
    padding: 0 12px;
    border-radius: 999px;
    background: var(--bg);
    color: var(--tx);
    font-size: 14px;
    font-weight: 600;
  }
  .none {
    margin: 0;
    padding: 24px 0;
    text-align: center;
    color: var(--dim);
    font-size: 14px;
  }
  footer {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 10px;
    flex: none;
  }
  footer .btn {
    justify-content: center;
    min-height: 44px;
  }
  @media (max-width: 640px) {
    .overlay {
      align-items: flex-end;
      padding: 0;
    }
    .sheet {
      width: 100%;
      height: 86dvh;
      border-radius: 24px 24px 0 0;
      border-bottom: none;
      padding: 20px 18px calc(14px + env(safe-area-inset-bottom, 0px));
    }
    .close {
      width: 44px;
      height: 44px;
    }
    .acts {
      padding-left: 0;
    }
  }
</style>
