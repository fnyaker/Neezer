<script>
  /** What holding the band (or a right click) opens. */
  export let onmenu = null;
</script>

<!-- The header band of a show, an import job and a credits page: the SAME band as
     the album, artist and playlist pages (`--s2`, a hairline). It used to be a
     violet or sleeve-tinted gradient that stayed dark on Papier, under ink. -->
<header class="gh" data-hold={onmenu ? "" : undefined} on:contextmenu={(e) => onmenu?.(e)}>
  <slot />
</header>

<style>
  /* The band bleeds the page's own margins away, so it takes them from <main>
     (--page-y / --page-x, app.css) instead of repeating the numbers. */
  .gh {
    display: flex;
    align-items: flex-end;
    gap: 28px;
    margin: calc(-1 * var(--page-y, 28px)) calc(-1 * var(--page-x, 32px)) 20px;
    padding: 40px var(--page-x, 32px) 28px;
    background: var(--s2);
    border-bottom: 1px solid var(--ln);
  }
  @media (max-width: 640px) {
    /* One short row, as on the album page: the sleeve beside the facts. */
    .gh {
      align-items: center;
      gap: 14px;
      padding: 16px var(--page-x, 20px);
    }
    .gh > :global(.art) {
      width: 96px;
      height: 96px;
    }
  }
</style>
