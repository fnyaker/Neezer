<script>
  // One release on Nouveautés: its sleeve, its names, what it is and when it
  // came out. The sleeve and the title open it, « Lire » plays it, and « N
  // titres » lays its titles open under the row (the page owns that panel).
  import { CAN_KEEP } from "../lib/remote/mode.js";
  import { counted } from "../lib/format.js";
  import { keepNativeMenu, menuKey } from "../lib/trackmenu.js";
  import Cover from "./Cover.svelte";
  import Icon from "./Icon.svelte";
  import ArtistLine from "./ArtistLine.svelte";

  /** { id, title, cover, kind, date, people, closeTo, tracks, isNew } */
  export let release;
  export let open = false;
  export let saved = false;
  export let onplay = () => {};
  export let ontoggle = () => {};
  export let onfavorite = () => {};
  export let onmenu = () => {};

  function menu(e) {
    if (!keepNativeMenu(e)) onmenu(e);
  }
</script>

<!-- svelte-ignore a11y-no-noninteractive-element-interactions a11y-no-noninteractive-tabindex -->
<article class="release" class:open tabindex="-1" data-hold on:contextmenu={menu} on:keydown={(e) => menuKey(e, onmenu)}>
  <div class="sleeve">
    <a href={"#/album/" + release.id} tabindex="-1" aria-hidden="true"><Cover src={release.cover} alt={release.title} kind="album" /></a>
    <button class="play" on:click={onplay} aria-label={`Lire ${release.title}`} title="Lire"><Icon name="play" size={18} /></button>
  </div>
  <h3 class="title"><a href={"#/album/" + release.id} title={release.title}>{release.title}</a></h3>
  <span class="who">
    <ArtistLine list={release.people} />{#if release.closeTo}<span title={`Proche de ${release.closeTo}`}>&nbsp;· proche de {release.closeTo}</span>{/if}
  </span>
  <span class="label-mono what">{#if release.isNew}<b>Nouveau</b>{/if}<span class="kind">{release.kind}</span>{#if release.date}<span>&nbsp;· {release.date}</span>{/if}</span>
  <div class="foot">
    {#if release.tracks.length > 1}
      <button class="titles" on:click={ontoggle} aria-expanded={open}>
        {counted(release.tracks.length, "titre")}
        <span class="chev" class:rot={open}><Icon name="chevronDown" size={14} /></span>
      </button>
    {:else}
      <span class="titles still">{counted(release.count || 1, "titre")}</span>
    {/if}
    {#if CAN_KEEP}
      <button
        class="heart"
        class:on={saved}
        on:click={onfavorite}
        aria-label={saved ? "Retirer des favoris" : "Ajouter aux favoris"}
        title={saved ? "Retirer des favoris" : "Ajouter aux favoris"}
        aria-pressed={saved}
      >
        <Icon name={saved ? "heartFilled" : "heart"} size={17} />
      </button>
    {/if}
  </div>
</article>

<style>
  /* The cards' own material (Card.svelte): a tint and its two lit edges. */
  .release {
    display: flex;
    flex-direction: column;
    min-width: 0;
    padding: 12px 12px 6px;
    border: 1px solid var(--glass-border);
    border-radius: var(--r-card);
    background-color: var(--glass-bg);
    background-image: var(--glass-beam-x), var(--glass-rim-x);
    background-size: 100% 1px, 100% 1px;
    background-position: top left, bottom left;
    background-repeat: no-repeat, no-repeat;
    box-shadow: var(--glass-shadow);
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      border-color var(--dur-instant) var(--ease-standard);
    /* A long grid is free to skip; `auto` keeps each card's last height. */
    content-visibility: auto;
    contain-intrinsic-size: auto 290px;
  }
  .release:hover {
    background-color: var(--glass-hover);
  }
  /* Its titles are open under the row: the card says which one it is. */
  .release.open {
    border-color: var(--ac-mark);
  }
  .sleeve {
    position: relative;
    margin-bottom: 11px;
  }
  .sleeve a {
    display: block;
  }
  .play {
    position: absolute;
    /* Over the sleeve's art, which stacks at 1 (Cover.svelte): without it the
       button goes under the picture as soon as its entrance is over. */
    z-index: 2;
    right: 8px;
    bottom: 8px;
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    border-radius: 50%;
    background: var(--btn);
    color: var(--onbtn);
    box-shadow: 0 8px 20px rgba(0, 0, 0, 0.32);
    opacity: 0;
    transform: translateY(8px);
    transition:
      opacity var(--dur-instant) var(--ease-standard),
      transform var(--dur-instant) var(--ease-standard);
  }
  .release:hover .play,
  .release:focus-within .play {
    opacity: 1;
    transform: none;
  }
  .play:hover {
    filter: brightness(1.06);
  }
  .title,
  .who,
  .kind {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .title {
    margin: 0;
    font-family: var(--font-display);
    font-size: 15px;
    font-weight: 600;
    letter-spacing: -0.01em;
    line-height: 1.3;
  }
  .title a {
    color: inherit;
    text-decoration: none;
  }
  .title a:hover {
    text-decoration: underline;
    text-underline-offset: 3px;
  }
  .who {
    font-size: 13px;
    line-height: 1.45;
    color: var(--dim);
  }
  /* « Nouveau » and the date are never cut: the kind gives way. */
  .what {
    display: flex;
    margin-top: 5px;
    font-size: 10.5px;
    letter-spacing: 0;
    white-space: nowrap;
  }
  .kind {
    min-width: 0;
  }
  .what b {
    margin-right: 5px;
    color: var(--ac-text);
    font-weight: 600;
  }
  .foot {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin: 2px -4px 0;
  }
  .titles {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    height: 36px;
    padding: 0 8px 0 4px;
    border-radius: 999px;
    color: var(--dim);
    font-size: 12.5px;
    font-weight: 600;
    white-space: nowrap;
  }
  .heart {
    display: grid;
    place-items: center;
    flex: none;
    width: 36px;
    height: 36px;
    border-radius: 50%;
    color: var(--dim);
  }
  .titles:not(.still):hover,
  .release.open .titles,
  .heart:hover {
    color: var(--tx);
  }
  .heart.on {
    color: var(--hrt);
  }
  .chev {
    display: inline-flex;
    transition: transform var(--dur-base) var(--ease-standard);
  }
  .chev.rot {
    transform: rotate(180deg);
  }
  @media (hover: none) {
    .play {
      opacity: 1;
      transform: none;
    }
  }
  @media (pointer: coarse) {
    .titles,
    .heart {
      height: 44px;
    }
    .heart {
      width: 44px;
    }
  }
  @media (max-width: 640px) {
    .release {
      padding: 9px 9px 2px;
    }
    .sleeve {
      margin-bottom: 9px;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .chev {
      transition: none;
    }
  }
</style>
