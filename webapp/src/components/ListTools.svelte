<script>
  // The search and the order of a list of titles, one shape everywhere (the
  // favourites, a playlist, the downloads, the person's files, the artists).
  //
  // A desktop reads the order in a pill and turns it round beside it. A phone
  // holds the two on one line: the field, then one button whose sheet lists
  // the orders and the way round — the door the native library has
  // (LibraryBits.kt « Trier »). Side by side the field was 90 px, « Rech ».
  import { createEventDispatcher, onDestroy } from "svelte";
  import { filterField } from "../lib/fieldkeys.js";
  import { openMenu } from "../lib/stores.js";
  import { isMobile, onMobileChange } from "../lib/viewport.js";
  import Icon from "./Icon.svelte";

  export let query = "";
  /** `[{ key, label }]`; the first one is the list's own order. */
  export let sorts = [];
  export let sort = sorts[0]?.key;
  /** 1 or -1; null where the order has no way round. */
  export let dir = null;
  export let placeholder = "Rechercher dans cette liste…";
  export let name = "Filtrer dans cette liste";
  export let sortName = "Trier par";

  const say = createEventDispatcher(); // `order` (a chosen order), `commit` (Enter)

  let phone = isMobile();
  onDestroy(onMobileChange((m) => (phone = m)));

  $: current = sorts.find((s) => s.key === sort) || sorts[0];
  $: changed = sort !== sorts[0]?.key || dir === -1;

  function turn() {
    dir = -dir;
    say("order");
  }
  function pick(key) {
    sort = key;
    say("order");
  }
  function openSorts(e) {
    const r = e.currentTarget.getBoundingClientRect();
    const items = sorts.map((s) => ({
      label: s.label,
      icon: s.key === sort ? "check" : "",
      action: () => pick(s.key),
    }));
    if (dir !== null)
      items.push("divider", {
        label: dir === 1 ? "Inverser l'ordre" : "Remettre à l'endroit",
        icon: "arrowUpDown",
        action: turn,
      });
    openMenu(
      { preventDefault() {}, stopPropagation() {}, currentTarget: e.currentTarget, clientX: r.left, clientY: r.bottom + 4 },
      items
    );
  }
</script>

<div class="listtools">
  <label class="field searchbox">
    <Icon name="search" size={16} />
    <input
      use:filterField={{ clear: true }}
      {placeholder}
      bind:value={query}
      aria-label={name}
      on:keydown={(e) => e.key === "Enter" && say("commit")}
    />
  </label>
  {#if sorts.length}
    {#if phone}
      <button
        class="btn btn-icon sortdoor"
        class:rev={changed}
        on:click={openSorts}
        aria-haspopup="menu"
        aria-label={`${sortName} : ${current?.label || ""}${dir === -1 ? ", ordre inversé" : ""}`}
      >
        <Icon name="sort" size={17} />
      </button>
    {:else}
      <span class="selwrap">
        <select class="sortsel" bind:value={sort} on:change={() => say("order")} aria-label={sortName}>
          {#each sorts as s (s.key)}<option value={s.key}>{s.label}</option>{/each}
        </select>
        <Icon name="chevronDown" size={15} />
      </span>
      {#if dir !== null}
        <button class="btn btn-icon" class:rev={dir === -1} on:click={turn} aria-label="Inverser l'ordre" title="Inverser l'ordre">
          <Icon name="sort" size={17} />
        </button>
      {/if}
    {/if}
  {/if}
  <slot />
</div>

<style>
  .listtools {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
  }
  .searchbox {
    flex: 0 1 260px;
    min-width: 160px;
  }
  .searchbox input {
    width: 100%;
    min-width: 0;
    padding: 0;
    border: none;
    background: none;
    outline: none;
    color: var(--tx);
    font: inherit;
    text-overflow: ellipsis;
  }
  .searchbox:focus-within {
    border-color: var(--ac-text);
    color: var(--tx);
  }
  .rev {
    color: var(--ac-text);
    border-color: var(--ac-text);
  }
  @media (max-width: 640px) {
    .listtools {
      gap: 8px;
    }
    .searchbox {
      flex: 1 1 auto;
      min-width: 0;
      height: 44px;
    }
    .sortdoor {
      width: 44px;
      height: 44px;
    }
  }
</style>
