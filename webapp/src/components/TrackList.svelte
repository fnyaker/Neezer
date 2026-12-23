<script>
  import { onDestroy, onMount, tick } from "svelte";
  import { player } from "../lib/stores.js";
  import { playThenRadio } from "../lib/actions.js";
  import { isMobile, onMobileChange } from "../lib/viewport.js";
  import TrackRow from "./TrackRow.svelte";

  export let tracks = [];
  export let numbered = false;
  export let showAlbum = true;
  export let showCover = true;
  export let context = null;
  // Titles that stand on their own (the home, search results, suggestions):
  // a tap plays THAT title and then its radio, not the rows under it.
  export let radio = false;
  // Handed to each row: `(track, index) => options` of its menu, and
  // `(track) => { label, action, disabled }` of its « + » (see TrackRow).
  export let menuOptions = null;
  export let adds = null;
  // Optional column headings (`# · Titre · Album · Qualité · [actions] · Durée`),
  // rendered once ABOVE the window — never per row — so they cost nothing to
  // scroll and cannot drift out of alignment with the virtual list. Additive:
  // only the library's table asks for them.
  export let headers = false;

  // Windowed rendering (virtual list): only the rows actually on screen (plus a
  // small buffer) are mounted, no matter how long the playlist is. The list
  // reserves its full height with a spacer, and visible rows are absolutely
  // positioned, so scrolling a 5000-track favorites list keeps ~20 rows in the
  // DOM instead of thousands — the difference between smooth and janky.
  const BUFFER = 8; // extra rows above/below the viewport (smooth fast scroll)
  const FALLBACK_H = 56; // row height until measured (44 px cover + padding)

  let listEl;
  let scroller = null; // nearest scrolling ancestor (the app's <main>)
  let rowH = FALLBACK_H;
  let start = 0;
  let end = 0;
  // No buffer until the list has been painted once. Opening a screen used to
  // mount the window from a guess (the scroller's height + 8, as if the list
  // started at its top), so a phone's library — header, tabs and toolbar above
  // the list — built 24 rows to show 8, and destroyed 8 of them a moment
  // later, all before the first frame of the screen. The first frame now gets
  // the rows it shows; the buffer follows right after it.
  let buffer = 0;

  $: total = tracks.length;
  $: topPad = start * rowH;
  $: visible = tracks.slice(start, end);

  function findScroller(node) {
    let el = node.parentElement;
    while (el) {
      const oy = getComputedStyle(el).overflowY;
      if (oy === "auto" || oy === "scroll") return el;
      el = el.parentElement;
    }
    return document.scrollingElement || document.documentElement;
  }
  // The document scroller is a special case: its bounding rect describes the
  // WHOLE page, not the visible area, so measuring it like a normal element
  // reported a viewport as tall as the document — and the window degenerated
  // into "render every row", which is exactly what windowing exists to avoid.
  function viewport(el) {
    if (el === document.scrollingElement || el === document.documentElement || el === document.body)
      return { top: 0, height: window.innerHeight };
    const r = el.getBoundingClientRect();
    return { top: r.top, height: r.height };
  }

  function recompute() {
    if (!listEl || !scroller) return;
    const lr = listEl.getBoundingClientRect();
    const sr = viewport(scroller);
    // Where the viewport sits relative to the list's own top.
    const above = sr.top - lr.top; // list content scrolled above the viewport
    const viewH = sr.height;
    let s = Math.floor(above / rowH) - buffer;
    let e = Math.ceil((above + viewH) / rowH) + buffer;
    s = Math.max(0, Math.min(s, total));
    e = Math.max(0, Math.min(e, total));
    if (s !== start || e !== end) {
      start = s;
      end = e;
    }
  }

  let ticking = false;
  function onScroll() {
    if (ticking) return;
    ticking = true;
    requestAnimationFrame(() => {
      ticking = false;
      recompute();
    });
  }

  // Measure the real (natural) row height once rows exist — rows flow normally
  // inside the translated window, so an accurate uniform height keeps their
  // absolute offsets pixel-perfect. Covers theme/font/zoom differences.
  async function measure() {
    await tick();
    const row = listEl?.querySelector(".vrow");
    if (row) {
      const h = row.getBoundingClientRect().height;
      if (h && Math.abs(h - rowH) > 0.5) {
        rowH = h;
        await tick();
      }
    }
    recompute();
  }

  onMount(() => {
    scroller = findScroller(listEl);
    recompute();
    let growTimer = 0;
    const growFrame = requestAnimationFrame(() => {
      growTimer = setTimeout(() => {
        buffer = BUFFER;
        recompute();
      }, 0);
    });
    scroller?.addEventListener("scroll", onScroll, { passive: true });
    window.addEventListener("resize", onScroll, { passive: true });
    // The scroll container can change size without the WINDOW ever resizing —
    // opening/closing the now-playing panel, the toolbar wrapping. Watching only
    // `resize` left the window stale (too few rows mounted, blank space below)
    // until the next scroll event nudged it.
    let ro = null;
    if (typeof ResizeObserver !== "undefined" && scroller) {
      ro = new ResizeObserver(onScroll);
      ro.observe(scroller);
    }
    measure();
    return () => {
      scroller?.removeEventListener("scroll", onScroll);
      window.removeEventListener("resize", onScroll);
      ro?.disconnect();
      cancelAnimationFrame(growFrame);
      clearTimeout(growTimer);
    };
  });

  // Re-window whenever the list contents change (new playlist, sort, filter, or
  // an in-place edit like un-starring a row). We DON'T jump to the top — the
  // window is recomputed from the current scroll position, so removing a row
  // mid-list keeps you where you were.
  let lastRef = null;
  $: if (tracks !== lastRef) {
    lastRef = tracks;
    if (scroller) measure();
  }

  // A row without a number but with a cover drops its first column (the play
  // glyph sits on the cover): the headings must drop it too, or every label
  // shifts one column left of its value.
  // A phone keeps the number where there is no sleeve (an album): beside one it
  // took 44 px from a title already cut at 148 of 412.
  let phone = isMobile();
  onDestroy(onMobileChange((m) => (phone = m)));
  $: number = numbered && !(phone && showCover);
  $: over = !number && showCover;

  function playFrom(i) {
    if (radio) return playThenRadio(tracks[i]);
    player.playQueue(tracks, i, context);
  }
</script>

<div class="tl" class:flush={over && !headers} class:noalb={!showAlbum}>
  {#if headers}
    <div class="heads" class:noalbum={!showAlbum} class:over aria-hidden="true">
      {#if !over}<span class="h-num">#</span>{/if}
      <span class="h-title" class:sleeve={showCover}>Titre</span>
      {#if showAlbum}<span class="h-alb">Album</span>{/if}
      <span class="h-q">Qualité</span>
      <span class="h-acts"></span>
      <span class="h-dur">Durée</span>
    </div>
  {/if}
  <div class="list" bind:this={listEl} style="height:{total * rowH}px">
    <div class="win" style="transform:translateY({topPad}px)">
      <!-- Keyed by POSITION, not by track: a search, a sort or a new window
           hands the same ~30 row components new tracks instead of destroying
           and rebuilding them — measured, that churn (DOM built and torn down,
           a store subscription set per row, a cover per row) was most of what a
           keystroke cost on a 4000-track list. Rows and covers are written for
           it: Cover.svelte resets on a new source, TrackRow drops a gesture in
           progress when its track changes. -->
      {#each visible as track, i (start + i)}
        <div class="vrow">
          <TrackRow
            {track}
            index={number ? start + i + 1 : null}
            {showAlbum}
            {showCover}
            onplay={() => playFrom(start + i)}
            menuOptions={menuOptions && (() => menuOptions(track, start + i))}
            adds={adds && adds(track)}
          />
        </div>
      {/each}
    </div>
  </div>
</div>

<style>
  /* The headings lay themselves out on the LIST's width, not the screen's —
     the player's side panel is phone-narrow on a desktop. */
  .tl {
    container: tracklist / inline-size;
  }
  /* No number and no heading over it: the covers stand under the section's own
     title, and only the row's hover ground reaches past it. */
  .tl.flush {
    margin-inline: -8px;
  }
  .heads {
    display: grid;
    grid-template-columns: var(--track-play-col) minmax(0, 1fr) minmax(0, 0.8fr) 64px var(--track-acts-col) 56px;
    align-items: center;
    gap: 12px;
    padding: 0 8px 8px;
    border-bottom: 1px solid var(--ln);
    margin-bottom: 4px;
  }
  .heads.noalbum {
    grid-template-columns: var(--track-play-col) minmax(0, 1fr) 64px var(--track-acts-col) 56px;
  }
  .heads.over {
    grid-template-columns: minmax(0, 1fr) minmax(0, 0.8fr) 64px var(--track-acts-col) 56px;
  }
  .heads.over.noalbum {
    grid-template-columns: minmax(0, 1fr) 64px var(--track-acts-col) 56px;
  }
  .heads span {
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 500;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  /* Over the title, not over its sleeve (44 px and the row's gap). */
  .h-title.sleeve {
    padding-left: 56px;
  }
  .h-dur {
    text-align: right;
  }
  /* Over what it names: the numbers and the quality badges are centred. */
  .heads .h-num,
  .heads .h-q {
    text-align: center;
  }
  /* One column left has nothing to tell apart: « Titre » alone over a phone's
     titles was a row saying what the page is. */
  @media (max-width: 640px) {
    .heads {
      display: none;
    }
  }
  @container tracklist (max-width: 520px) {
    .heads {
      display: none;
    }
  }
  /* The rows' own columns on a big window (TrackRow.svelte). */
  @media (min-width: 1800px) {
    .tl.noalb {
      max-width: 1040px;
    }
    @container tracklist (min-width: 780px) {
      .heads,
      .heads.noalbum {
        grid-template-columns:
          [play] var(--track-play-col) [titles] minmax(0, var(--track-title-col)) [acts] var(--track-acts-col)
          [more] 40px [alb] minmax(0, 1fr) [q] 64px [dur] 56px;
      }
      .heads.over,
      .heads.over.noalbum {
        grid-template-columns:
          [titles] minmax(0, var(--track-title-col)) [acts] var(--track-acts-col) [more] 40px
          [alb] minmax(0, 1fr) [q] 64px [dur] 56px;
      }
      .h-title {
        grid-column: titles;
      }
      .h-alb {
        grid-column: alb;
      }
      .h-q {
        grid-column: q;
      }
      .h-acts {
        grid-column: acts;
        grid-row: 1;
      }
      .h-dur {
        grid-column: dur;
      }
    }
  }
  .list {
    position: relative;
    width: 100%;
  }
  .win {
    position: absolute;
    top: 0;
    left: 0;
    right: 0;
    will-change: transform;
  }
</style>
