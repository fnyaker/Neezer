<script>
  // The door to one half of the feed as a plain list of titles: four sleeves,
  // its name, how much it holds. One link, and nothing the grid of releases
  // under it already shows.
  import Cover from "./Cover.svelte";
  import Icon from "./Icon.svelte";
  import { keyed } from "../lib/keyed.js";

  export let shelf; // { key, title, tracks, releases }

  $: trackCount = shelf.tracks.length;
  $: releaseCount = shelf.releases.length;
  $: count = `${trackCount} titre${trackCount > 1 ? "s" : ""} · ${releaseCount} sortie${releaseCount > 1 ? "s" : ""}`;
  $: titleId = `shelf-title-${shelf.key}`;
  $: countId = `shelf-count-${shelf.key}`;
  // Four sleeves make a mosaic; grooves alone would read as "no artwork", so a
  // shelf without a single cover shows one placeholder instead of four.
  $: sleeves = (shelf.releases.length ? shelf.releases : [null]).slice(0, 4);
  $: mosaic = sleeves.some((r) => r && r.cover) ? sleeves : sleeves.slice(0, 1);
  $: cells = mosaic.length;
</script>

<a
  class="rc card"
  href={"#/releases/" + shelf.key}
  aria-labelledby="{titleId} {countId}"
>
  <span class="rc-head">
    <span
      class="rc-mosaic"
      class:one={cells === 1}
      class:two={cells === 2}
      class:three={cells === 3}
      class:four={cells === 4}
      aria-hidden="true"
    >
      {#each keyed(mosaic, (r) => r?.deezer_id) as { item: r, rowKey }, i (rowKey)}
        <span class="rc-cell">
          <Cover src={r?.cover || null} alt={r?.title || ""} kind="album" />
        </span>
      {/each}
    </span>
    <span class="rc-heading">
      <h2 class="rc-title" id={titleId}>{shelf.title}</h2>
      <span class="rc-count mono" id={countId}>{count}</span>
    </span>
    <span class="rc-go"><Icon name="chevronRight" size={18} /></span>
  </span>
</a>

<style>
  .rc {
    display: flex;
    flex-direction: column;
    min-width: 0;
    padding: 12px 18px 12px 12px;
    color: var(--tx);
    text-decoration: none;
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      border-color var(--dur-instant) var(--ease-standard),
      transform var(--dur-instant) var(--ease-standard);
  }
  .rc:hover,
  .rc:focus-visible {
    background: var(--s2);
    border-color: var(--dim);
  }
  .rc:active {
    transform: scale(0.98);
  }
  .rc-head {
    display: flex;
    align-items: center;
    gap: 14px;
    min-width: 0;
  }
  .rc-mosaic {
    flex: none;
    display: grid;
    gap: 2px;
    width: 64px;
    aspect-ratio: 1 / 1;
    overflow: hidden;
    border-radius: 12px;
    background: var(--s2);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tx) 8%, transparent);
  }
  .rc-mosaic.one {
    grid-template-columns: 1fr;
  }
  .rc-mosaic.two {
    grid-template-columns: 1fr 1fr;
  }
  .rc-mosaic.three,
  .rc-mosaic.four {
    grid-template-columns: 1fr 1fr;
    grid-template-rows: 1fr 1fr;
  }
  .rc-mosaic.three .rc-cell:last-child {
    grid-column: 1 / -1;
  }
  .rc-cell {
    min-width: 0;
    min-height: 0;
    overflow: hidden;
  }
  .rc-cell :global(.cover) {
    border-radius: 0;
  }
  .rc-heading {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
    flex: 1;
  }
  .rc-title {
    margin: 0;
    font-family: var(--font-display);
    font-size: 20px;
    font-weight: 700;
    letter-spacing: -0.02em;
    line-height: 1.05;
    overflow-wrap: anywhere;
  }
  .rc-count {
    color: var(--dim);
    font-size: 11.5px;
    letter-spacing: 0.02em;
  }
  .rc-go {
    flex: none;
    display: inline-flex;
    color: var(--dim);
  }
  .rc:hover .rc-go {
    color: var(--ac-text);
  }

  @media (max-width: 640px) {
    .rc {
      padding: 10px 12px 10px 10px;
    }
    .rc-title {
      font-size: 18px;
    }
  }
</style>
