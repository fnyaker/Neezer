<script>
  // The one action row above a list of titles: an album, a playlist, an artist,
  // a show, the library's lists.
  //
  // On a desktop every action stands in the row. On a phone the row is ONE
  // line — play, the second verb, download, heart, « … » — and the rest waits
  // behind « … »: at 360 px the playlist had four rows of buttons and its first
  // title was under the mini player.
  import { onDestroy, onMount, tick } from "svelte";
  import { openMenu } from "../lib/stores.js";
  import { keepNativeMenu, openMenuAt } from "../lib/trackmenu.js";
  import { onMobileChange, isMobile } from "../lib/viewport.js";
  import { shortCount } from "../lib/setdownload.js";
  import { swap } from "../lib/motion.js";
  import Icon from "./Icon.svelte";
  import PlayAllButton from "./PlayAllButton.svelte";

  /** `{ context, action, label?, suffix?, disabled? }` */
  export let play;
  /** The second verb (Mélanger, Radio): `{ label, icon, action, disabled? }`. */
  export let second = null;
  /** `{ state, action, menu?, name, label?, done?, title?, disabled? }`, `state` from lib/setdownload.js,
   *  `menu` (actions.js#setDownloadMenu) what the button opens once some of the set is here. */
  export let download = null;
  /** `{ on, action, name, title? }` */
  export let heart = null;
  /**
   * What a desktop shows in the row and a phone behind « … »:
   * `{ label, icon, action, name?, title?, disabled?, active?, compact? }`.
   * `compact` is an icon alone, after the heart. While one is `active` (the
   * edit mode) a phone's row holds these and nothing else.
   */
  export let extras = [];
  /** What is behind « … » everywhere. */
  export let items = [];
  export let moreName = "Plus d'actions";

  let phone = isMobile();
  onDestroy(onMobileChange((m) => (phone = m)));

  $: shown = extras.filter(Boolean);
  $: mode = phone && shown.some((x) => x.active);
  $: folded = phone && !mode ? shown.filter((x) => !x.disabled) : [];
  $: menu = folded.length && items.length ? [...folded, "divider", ...items] : folded.length ? folded : items;
  $: st = download?.state || { phase: "idle", done: 0, total: 0 };

  // The second verb whole, or its glyph alone in a circle: measured, because the
  // system's text size decides as much as the width. An observer runs before the
  // paint, so neither state is ever seen on its way to the other.
  let rowEl;
  let fitEl;
  let bare = false;
  async function fit() {
    bare = false;
    if (!phone || !second) return;
    await tick();
    const word = fitEl?.lastElementChild;
    bare = !!word && word.offsetTop > fitEl.offsetTop + 10;
  }
  onMount(() => {
    const ro = new ResizeObserver(fit);
    ro.observe(rowEl);
    return () => ro.disconnect();
  });
  $: (phone, play.label, second?.label, !!download, !!heart, menu.length, rowEl && fit());

  $: rows = menu.map((x) => (x === "divider" ? x : { label: x.label, icon: x.icon, danger: x.danger, action: x.action }));

  /** The page's band held down, or right clicked: the same menu as « … ». Its
   *  links and buttons keep their own press, but for the title that renames. */
  export function bandMenu(e) {
    const own = e.target.closest?.("a, button");
    if (!rows.length || keepNativeMenu(e) || (own && !own.closest("h1"))) return;
    openMenuAt(e, rows);
  }

  $: dlRows = download?.menu || [];
  $: dlMenu = dlRows.length > 0;
  const openMore = (e) => openUnder(e, rows);
  function openUnder(e, rows) {
    const r = e.currentTarget.getBoundingClientRect();
    openMenu(
      { preventDefault() {}, stopPropagation() {}, currentTarget: e.currentTarget, clientX: r.left, clientY: r.bottom + 4 },
      rows
    );
  }
</script>

{#snippet extra(x)}
  {#if x.compact}
    <button class="btn btn-icon" on:click={x.action} disabled={x.disabled} aria-label={x.name || x.label} title={x.title}>
      <Icon name={x.icon} size={20} />
    </button>
  {:else}
    <button
      class="btn"
      class:btn-ghost={!x.active}
      class:on={x.active}
      on:click={x.action}
      disabled={x.disabled}
      aria-label={x.name}
      aria-pressed={x.active === undefined ? undefined : x.active}
      title={x.title}
    >
      <!-- M6/I2: a mode's glyph SWAPS in the same frame as the state. -->
      {#key x.icon}<span class="glyph" in:swap><Icon name={x.icon} size={16} /></span>{/key}
      {x.label}
    </button>
  {/if}
{/snippet}

<div class="actions" class:phone bind:this={rowEl}>
  {#if mode}
    {#each shown.filter((x) => !x.compact) as x (x.key || x.label)}{@render extra(x)}{/each}
  {:else}
    <PlayAllButton
      context={play.context}
      onPlay={play.action}
      label={play.label || "Lire"}
      suffix={play.suffix || ""}
      disabled={!!play.disabled}
    />
    {#if second}
      <button class="btn btn-ghost second" class:bare on:click={second.action} disabled={second.disabled} aria-label={second.label}>
        <span class="fit" bind:this={fitEl}><Icon name={second.icon} size={16} /><span>{second.label}</span></span>
      </button>
    {/if}
    {#if download}
      <button
        class="btn dl"
        class:btn-ghost={!phone}
        class:btn-icon={phone}
        class:done={st.phase === "done"}
        on:click={(e) => (dlMenu ? openUnder(e, dlRows) : download.action(e))}
        disabled={download.disabled}
        aria-haspopup={dlMenu ? "menu" : undefined}
        aria-busy={st.phase === "busy"}
        aria-label={st.phase === "busy" ? `${download.name} : ${st.done} sur ${st.total}` : download.name}
        title={st.phase === "done" ? download.done || "Téléchargée" : download.title}
      >
        {#if phone}
          {#if st.phase === "busy"}
            <svg class="ring" viewBox="0 0 44 44" aria-hidden="true">
              <circle cx="22" cy="22" r="20.5" />
              <circle class="arc" cx="22" cy="22" r="20.5" pathLength="1" style={`stroke-dashoffset:${1 - st.done / (st.total || 1)}`} />
            </svg>
            <span class="count mono">{shortCount(st)}</span>
          {:else}
            {#key st.phase}<span class="glyph" in:swap><Icon name={st.phase === "done" ? "downloaded" : "download"} size={18} /></span>{/key}
          {/if}
        {:else}
          {#key st.phase === "done"}<span class="glyph" in:swap><Icon name={st.phase === "done" ? "downloaded" : "download"} size={16} /></span>{/key}
          <!-- One cell for the three words: the row never moves as they change. -->
          <span class="words">
            <span class:off={st.phase !== "idle"}>{download.label || "Télécharger"}</span>
            <span class="mono" class:off={st.phase !== "busy"}>{st.phase === "busy" ? `${st.done}/${st.total}` : ""}</span>
            <span class:off={st.phase !== "done"}>{download.done || "Téléchargée"}</span>
          </span>
        {/if}
      </button>
    {/if}
    {#if !phone}
      {#each shown.filter((x) => !x.compact) as x (x.key || x.label)}{@render extra(x)}{/each}
    {/if}
    {#if heart}
      <button class="btn btn-icon heart" class:on={heart.on} on:click={heart.action} aria-label={heart.name} aria-pressed={heart.on} title={heart.title}>
        {#key heart.on}<span class="glyph" in:swap><Icon name={heart.on ? "heartFilled" : "heart"} size={20} /></span>{/key}
      </button>
    {/if}
    {#if !phone}
      {#each shown.filter((x) => x.compact) as x (x.key || x.label)}{@render extra(x)}{/each}
    {/if}
    {#if menu.length}
      <button class="btn btn-icon more" on:click={openMore} aria-label={moreName} aria-haspopup="menu">
        <Icon name="more" size={20} />
      </button>
    {/if}
  {/if}
</div>

<style>
  .actions {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
    min-width: 0;
  }
  .glyph {
    display: grid;
    place-items: center;
  }
  .btn.on {
    color: var(--onac);
    background: var(--ac);
    border-color: transparent;
  }
  .heart.on {
    color: var(--hrt);
    background: var(--s1);
    border-color: var(--hrt);
  }
  .fit {
    display: inline-flex;
    align-items: center;
    gap: 8px;
  }
  .words {
    display: inline-grid;
  }
  .words > span {
    grid-area: 1 / 1;
    text-align: center;
  }
  .words > .mono {
    font-size: 13px;
    font-weight: 500;
  }
  .words > .off {
    visibility: hidden;
  }
  .dl.done {
    color: var(--ac-text);
  }
  .ring {
    position: absolute;
    inset: -1px;
    width: calc(100% + 2px);
    height: calc(100% + 2px);
    transform: rotate(-90deg);
    fill: none;
    stroke: var(--ln);
    stroke-width: 2.5;
  }
  .ring .arc {
    stroke: var(--ac-mark);
    stroke-linecap: round;
    stroke-dasharray: 1;
    transition: stroke-dashoffset var(--dur-base) var(--ease-standard);
  }
  .count {
    font-size: 10px;
    letter-spacing: -0.04em;
  }

  /* ONE line, whatever the width and the system's text size: « Lire » keeps
     its word, the icons keep their 44 px, and the second verb takes what is
     left. A word that does not fit falls on a second line, which is how fit()
     knows; it is never drawn cut. */
  .phone {
    flex-wrap: nowrap;
    gap: 6px;
  }
  .phone .btn {
    height: 44px;
  }
  .phone .btn-icon {
    position: relative;
    width: 44px;
    min-width: 44px;
  }
  .phone > :global(.btn-primary) {
    flex: 0 1 auto;
    min-width: 0;
    padding: 0 16px;
  }
  .phone .second {
    flex: 0 1 auto;
    min-width: 44px;
    padding: 0 14px;
    overflow: hidden;
  }
  .phone .fit {
    flex-wrap: wrap;
    justify-content: center;
    min-width: 0;
    gap: 20px 6px;
    height: 20px;
    overflow: hidden;
    line-height: 20px;
  }
  .phone .fit > :global(svg) {
    height: 20px;
  }
  .phone .more {
    margin-left: auto;
  }
  .phone .second.bare {
    flex: none;
    width: 44px;
    padding: 0;
  }
  .phone .second.bare .fit > span {
    display: none;
  }
</style>
