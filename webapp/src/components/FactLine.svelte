<script>
  // The facts over a page's title: « Playlist · Nina · 15 titres · 1 h 06 ».
  // The dot belongs BETWEEN two facts of one line. In a sentence it stayed
  // behind at the wrap (« 15 titres · » over « 1 h 06 » on a phone): here each
  // fact brings the dot before it, and the one opening a line is out of sight.
  /** Strings, or `{ text, wide: true }` for one a phone does without; a falsy
   *  entry is a fact nobody has. */
  export let facts = [];
  $: shown = facts.filter(Boolean).map((f) => (typeof f === "string" ? { text: f } : f));
</script>

<span class="facts">{#each shown as f, i (i)}<span class:wide={f.wide}>{#if i}<span class="read">, </span>{/if}{f.text}</span>{/each}</span>

<style>
  .facts {
    --dot: 3ch;
    display: flex;
    flex-wrap: wrap;
    min-width: 0;
    margin-left: calc(-1 * var(--dot));
    clip-path: inset(0 0 0 var(--dot));
    font-family: var(--font-mono);
    font-size: 12px;
    line-height: 1.5;
    letter-spacing: 0.04em;
    color: var(--dim);
  }
  .facts > span {
    position: relative;
    max-width: 100%;
    padding-left: var(--dot);
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .facts > span::before {
    content: "·";
    content: "·" / "";
    position: absolute;
    left: 0;
    width: var(--dot);
    text-align: center;
  }
  /* Heard, not seen: a screen reader pauses where the eye has the dot. */
  .read {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip-path: inset(50%);
  }
  @media (max-width: 640px) {
    .facts > .wide {
      display: none;
    }
  }
</style>
