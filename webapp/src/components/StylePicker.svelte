<script context="module">
  import { api } from "../lib/api.js";

  // What counts as a "style family": the widest roots, with Electronics split
  // into its children (it is too wide to be one chip). One rule, read by the
  // home's chips and by Explorer's tiles, so both screens name the same styles.
  // The rows come from /flow/styles (GET).
  export function styleFamilies(rows) {
    const byParent = {};
    for (const r of rows || []) (byParent[r.parent || ""] ||= []).push(r);
    return [
      ...(byParent[""] || []).filter((r) => r.name !== "Électronique"),
      ...(byParent["Électronique"] || []),
    ]
      .filter((r) => r.branch > 0)
      .sort((a, b) => b.branch - a.branch)
      .slice(0, 16);
  }

  // The list itself, asked ONCE per session and shared: the home's chips and
  // Explorer's tiles mount on different screens, and a second screen must not
  // cost a second request on the link this app is built for. A failed load is
  // forgotten so the next visit tries again. The list moves slowly; a reload
  // is what refreshes it.
  let rowsPromise = null;
  let known = []; // what it answered, for a picker that opens later
  export function loadStyleRows() {
    if (!rowsPromise) {
      rowsPromise = api.swr("/flow/styles", () => {}).then(
        (d) => (known = d.styles || []),
        () => {
          rowsPromise = null;
          return [];
        }
      );
    }
    return rowsPromise;
  }
</script>

<script>
  // The style the Flow plays around: one family, several, or none ("Tout" = the
  // whole taste). Picking a family means ALL of it; its sub-genres open under the
  // row for a finer choice. The Flow then rests on what this person likes inside
  // the style, and the discovery slider decides how far from it the rest strays
  // (neezer/discover.py#style_taste). Kept on the device, like the energy notch.
  import { onMount } from "svelte";
  import { startStyles, setStartStyles, STYLES_MAX } from "../lib/flow.js";
  import { STYLE_FALLBACK } from "../lib/sillon.js";
  import { collapse } from "../lib/motion.js";
  import Icon from "./Icon.svelte";
  import { keyed } from "../lib/keyed.js";

  let rows = known;
  let open = null; // the family whose sub-genres show
  let failed = false;

  $: byParent = rows.reduce((m, r) => ((m[r.parent || ""] ||= []).push(r), m), {});
  $: families = styleFamilies(rows);
  $: visibleFamilies = families.length ? families : STYLE_FALLBACK.map((name) => ({ name }));
  $: subs = open ? flat(open) : [];
  // Only what the row of chips does not already show ticked: a sub-genre.
  $: others = $startStyles.filter((name) => !visibleFamilies.some((f) => f.name === name));

  function flat(name, depth = 0) {
    const out = [];
    for (const r of byParent[name] || []) {
      if (r.branch > 0) {
        out.push(r);
        if (depth < 2) out.push(...flat(r.name, depth + 1));
      }
    }
    return out;
  }

  function toggle(name) {
    const cur = $startStyles;
    setStartStyles(cur.includes(name) ? cur.filter((n) => n !== name) : [...cur, name].slice(-STYLES_MAX));
  }

  // One tap on a chip IS the choice (that is what a filter chip promises):
  // selecting a family also opens its sub-genres to refine it. A second tap
  // removes it, as the old row did for its sub-chips.
  function pick(name) {
    if ($startStyles.includes(name)) {
      toggle(name);
      if (open === name) open = null;
    } else {
      toggle(name);
      open = name;
    }
  }

  onMount(async () => {
    try {
      rows = await loadStyleRows();
    } catch {
      failed = true;
    }
  });
</script>

{#if visibleFamilies.length}
  <div class="style-block">
    <span class="label">Styles</span>
    <div class="chips" role="group" aria-label="Style du Flow">
      <button
        type="button"
        class="chip"
        class:chip-active={!$startStyles.length}
        aria-pressed={!$startStyles.length}
        on:click={() => setStartStyles([])}
      >
        {#if !$startStyles.length}<Icon name="check" size={13} />{/if}
        Tout
      </button>
      {#each keyed(visibleFamilies, (f) => f.name) as { item: f, rowKey } (rowKey)}
        <button
          type="button"
          class="chip"
          class:chip-active={$startStyles.includes(f.name)}
          class:open={open === f.name}
          aria-pressed={$startStyles.includes(f.name)}
          aria-expanded={open === f.name}
          on:click={() => pick(f.name)}
        >
          {#if $startStyles.includes(f.name)}<Icon name="check" size={13} />{/if}
          {f.name}
        </button>
      {/each}
    </div>
    {#if open}
      <div class="subs" transition:collapse>
        <button
          type="button"
          class="chip sub all"
          class:chip-active={$startStyles.includes(open)}
          on:click={() => toggle(open)}
        >
          <Icon name={$startStyles.includes(open) ? "check" : "play"} size={13} /> Tout {open}
        </button>
        {#each keyed(subs, (g) => g.name) as { item: g, rowKey } (rowKey)}
          <button
            type="button"
            class="chip sub"
            class:chip-active={$startStyles.includes(g.name)}
            on:click={() => toggle(g.name)}
          >
            {g.name}
          </button>
        {/each}
      </div>
    {/if}
    {#if others.length}
      <!-- Comes and goes with the first style picked and the last removed:
           `collapse` (M10, a small block), never a jump of the page below. -->
      <p class="chosen" transition:collapse>
        <span class="chosen-label">Flow autour de</span>
        {#each others as s}
          <button type="button" class="tag" on:click={() => pick(s)} title="Retirer {s}">
            {s} <Icon name="close" size={11} />
          </button>
        {/each}
      </p>
    {/if}
  </div>
{/if}

<style>
  .style-block {
    display: flex;
    flex-direction: column;
    gap: 12px;
    min-width: 0;
  }
  .label {
    font-size: 0.78rem;
    font-weight: 600;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--dim);
  }
  /* A phone: one scrolling row, the standard chip rail of the app. A wide
     window gets the prototype's wrap: the whole vocabulary is worth seeing. */
  .chips {
    display: flex;
    gap: 8px;
    min-width: 0;
    overflow-x: auto;
    scrollbar-width: none;
    padding: 3px;
    margin: -3px;
  }
  .chips::-webkit-scrollbar {
    display: none;
  }
  /* A style is picked, not moved (M6): the chip's own colour is the feedback.
     The global design-system `.chip` carries no transition of its own, so the
     studio's motion tokens say it here. */
  .chips .chip {
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      border-color var(--dur-instant) var(--ease-standard),
      color var(--dur-instant) var(--ease-standard);
  }
  @media (min-width: 900px) {
    .chips {
      flex-wrap: wrap;
      overflow: visible;
    }
  }
  .chip.open:not(.chip-active) {
    border-color: var(--ac-text);
  }
  .subs {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    padding: 12px;
    border: 1px solid var(--ln);
    border-radius: 16px;
    background: var(--s1);
  }
  .sub {
    height: 36px;
    font-size: 12.5px;
    font-weight: 500;
  }
  .sub.all {
    font-weight: 700;
  }
  .chosen {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px;
    margin: 0;
    font-size: 13px;
    color: var(--dim);
  }
  .chosen-label {
    margin-right: 2px;
  }
  .tag {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    height: 28px;
    padding: 0 10px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    background: var(--s2);
    color: var(--tx);
    font-size: 12.5px;
    font-weight: 500;
  }
  .tag:hover {
    border-color: var(--dim);
  }
  /* The pill keeps its 28 px look; on a finger its TARGET reaches 44 px
     (rule 5): an invisible band above and below, inside the row's own gap. */
  @media (pointer: coarse) {
    .tag {
      position: relative;
    }
    .tag::before {
      content: "";
      position: absolute;
      inset: -8px 0;
    }
  }
  /* app.css already neutralises .btn/.chip/.card/.pill under reduced motion:
     a change of colour is feedback, not a fade, and the OS asked for stillness
     (M14 — reduce, keep the meaning: the colour still changes, at once). */
  @media (prefers-reduced-motion: reduce) {
    .chips .chip {
      transition: none;
    }
  }
</style>
