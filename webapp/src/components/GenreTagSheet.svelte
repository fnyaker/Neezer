<script>
  // Tag the track that is playing, from the player itself.
  //
  // The studio (routes/Genres.svelte) is where a tagging PASS happens: it brings
  // a candidate to you, you label it, the next one appears. This is the other
  // half of that — the moment when you are already listening to a track and know
  // exactly what it is. Before this, that moment meant leaving the player,
  // finding the track in the studio's candidate list (it may not even be there),
  // and labelling it there. Now it is a button away, from the fullscreen player,
  // while the track is still playing.
  //
  // A tag applied here is not just a label for the studio's NEXT training run:
  // the server treats a hand-applied tag as the authority on the track's genre
  // (see deezer/analysis.py), so it is served to the player immediately and the
  // animation, the readout and the studio all agree from this moment on.
  //
  // Admin-only, like every write in the studio: one library, one model, and two
  // people labelling it would train it against itself. The whole component is
  // inert for anyone else.
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { fadeIn, sheet, veil } from "../lib/motion.js";
  import { onDestroy, tick } from "svelte";
  import { api } from "../lib/api.js";
  import { genreTagSheet, closeGenreTag, toasts } from "../lib/stores.js";
  import { putAnalysis, verdictId } from "../lib/analysis.js";
  import { rankTags, searchTags, noteRecent } from "../lib/genre/rank.js";
  import { contrast, fromHex } from "../lib/sillon.js";
  import Icon from "./Icon.svelte";
  import Cover from "./Cover.svelte";
  import LoadFailed from "./LoadFailed.svelte";

  // A tag can carry a colour from the server's palette. Its ink cannot be the
  // theme's --bg-card: that pair is readable only while the colour and the
  // theme sit on the same side (Papier's cream text on #eab308 was 1.9:1).
  const CHIP_INK_DARK = [12, 12, 11];
  const CHIP_INK_LIGHT = [244, 241, 245];
  function chipInk(hex) {
    const rgb = fromHex(hex);
    return contrast(rgb, CHIP_INK_DARK) >= contrast(rgb, CHIP_INK_LIGHT) ? "#0c0c0b" : "#f4f1f5";
  }

  // The placeholder's chips, as wide as genre names are.
  const WAIT_CHIPS = [112, 84, 138, 96, 122, 76, 150, 104, 90, 130, 82, 116, 98, 142, 88, 108, 126, 80];

  let tags = [];
  let counts = {};
  let scores = [];
  let loaded = false;
  let loading = false;
  let busy = 0; // tag id being written, or 0
  let query = "";
  let loadedFor = null;
  let input = null;
  let loadError = null;
  // Every load and every close bumps it: an answer for a sheet that was closed
  // (or reopened on another title) is dropped, never painted over the current
  // one (audit webcomp02-H).
  let loadSeq = 0;

  $: track = $genreTagSheet?.track || null;
  $: if (track && loadedFor !== track && !loading) load(track);
  $: if (!track) teardown();
  // The vocabulary in THIS track's order (lib/genre/rank.js): the model's and
  // the prototypes' opinion first, then what the library uses most — never the
  // alphabet, which put the genre you wanted somewhere in a wall of 200 chips.
  $: ranked = rankTags(tags, scores, counts);
  $: shown = query.trim() ? searchTags(ranked, query) : ranked;
  $: scored = ranked.length > 0 && ranked[0].score != null;

  async function load(t) {
    const mine = ++loadSeq;
    loadedFor = t;
    loading = true;
    loadError = null;
    try {
      // The vocabulary, and this track's own tag and ranking — one row, not the
      // whole labelled set read to find it.
      const [status, mine2] = await Promise.all([
        api.genreStatus(),
        api.genreTrack(trackRef(t)).catch(() => null),
      ]);
      if (mine !== loadSeq) return;
      tags = status?.tags || [];
      counts = status?.counts || {};
      scores = mine2?.scores || [];
      currentTagId = mine2?.tag?.id ?? null;
    } catch (e) {
      if (mine !== loadSeq) return;
      // A failure is not « no genre in the vocabulary »: the sheet says why
      // and offers to ask again (rule 3).
      tags = [];
      loadError = e || { status: 0 };
    } finally {
      if (mine === loadSeq) {
        loading = false;
        loaded = true;
      }
    }
    if (mine !== loadSeq) return;
    // A keyboard is there to type with; a phone's would cover half the list.
    await tick();
    if (input && window.matchMedia?.("(pointer: fine)").matches) input.focus();
  }

  let currentTagId = null;

  function teardown() {
    loadSeq++;
    loadError = null;
    loadedFor = null;
    loaded = false;
    loading = false;
    busy = 0;
    query = "";
    scores = [];
    currentTagId = null;
  }
  onDestroy(teardown);

  async function apply(tag) {
    const t = track;
    if (busy || !t) return;
    // The sheet may show another track (or none) once the answer lands.
    const shows = () => track === t;
    busy = tag?.id || -1;
    // A track's genre is exactly what the analysis serves, so ask the server
    // for the verdict it now holds rather than guessing the shape here: the
    // archetype, the label and the source all come from the same place the
    // player would have read them from anyway.
    try {
      await api.genreLabel(trackRef(t), tag ? tag.id : null);
      if (shows()) currentTagId = tag ? tag.id : null;
      if (tag) noteRecent(tag.id);
      toasts.push(
        tag ? `« ${t.title} » étiqueté ${tag.name}` : "Étiquette retirée"
      );
      await refreshVerdict(t);
      if (shows()) closeGenreTag();
    } catch (e) {
      toasts.push(e?.message || "Étiquetage impossible", "error");
      if (shows()) busy = 0;
    }
  }

  // The server has just re-derived the track's verdict with the tag in hand;
  // fetch it and hand it to the player's cache, so the animation adopts the
  // label NOW instead of on the next play (lib/analysis.js broadcasts it).
  async function refreshVerdict(t) {
    const id = verdictId(trackKey(t));
    if (!id) return;
    try {
      const r = await api.trackAnalysis(id);
      if (r && r.ready) putAnalysis(id, r);
      else putAnalysis(id, null);
    } catch {
      /* the next prime will pick the verdict up; nothing to report */
    }
  }

  // Listened in the CAPTURE phase on the window and stopped there (the same
  // rule as LyricCard, PartySheet, FlowControls): the sheet opens from the ⋯
  // menu of the full-screen player, whose own window Escape handler closed the
  // player under the sheet — even when the key only cleared the search box
  // (audit webcomp02-F).
  function onKey(e) {
    if (!track) return;
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopImmediatePropagation();
      if (query) query = "";
      else closeGenreTag();
      return;
    }
    // Enter on a focused chip is that chip's own click, not "the first one".
    if (e.key === "Enter" && shown[0] && !busy && e.target?.tagName !== "BUTTON") {
      e.preventDefault();
      apply(shown[0].tag);
      return;
    }
    // 1..9 pick from the ranking — only when the box is empty, since a digit
    // typed into it is part of a name.
    const n = parseInt(e.key, 10);
    if (!query && n >= 1 && n <= 9 && shown[n - 1] && !busy && !(e.metaKey || e.ctrlKey || e.altKey)) {
      e.preventDefault();
      apply(shown[n - 1].tag);
    }
  }
</script>

<svelte:window on:keydown|capture={onKey} />

{#if track}
  <!-- svelte-ignore a11y-click-events-have-key-events a11y-no-static-element-interactions -->
  <div class="overlay" transition:veil={{ for: "sheet" }} on:click|self={closeGenreTag}>
    <div class="sheet" transition:sheet>
      <header>
        <div class="thumb">
          <Cover src={track.album?.cover} alt={track.title} size={48} kind="track" fallbackId={trackRef(track)} />
        </div>
        <div class="ttl">
          <h2>Donner un genre</h2>
          <p class="muted">« {track.title} »</p>
        </div>
        <button class="close" on:click={closeGenreTag} aria-label="Fermer">
          <Icon name="close" size={20} />
        </button>
      </header>

      <div class="body">
        {#if loading}
          <!-- The search field and the first rows of chips, at their size: the
               answer takes this place instead of growing the sheet. -->
          <div class="wait" aria-busy="true" aria-label="Chargement des genres">
            <span class="bone field"></span>
            <div class="grid">
              {#each [...WAIT_CHIPS, ...WAIT_CHIPS] as w, i (i)}<span class="bone" style={`width:${w}px`}></span>{/each}
            </div>
          </div>
        {:else if loadError}
          <div class="pad">
            <LoadFailed inline error={loadError} notFound="Les genres n'ont pas pu être chargés." on:retry={() => load(track)} />
          </div>
        {:else if !tags.length}
          <p class="muted pad">
            Aucun genre dans le vocabulaire.
          </p>
        {:else}
          <div class="ready" in:fadeIn>
          <div class="q">
            <Icon name="search" size={16} />
            <input
              bind:this={input}
              type="search"
              placeholder="Chercher un genre…"
              bind:value={query}
              autocomplete="off"
              spellcheck="false"
              aria-label="Chercher un genre"
            />
          </div>
          {#if !query}
            <p class="order muted">
              {scored ? "Du plus au moins probable" : "Les plus utilisés d'abord"}
            </p>
          {/if}
          <div class="grid">
            {#each shown as r, i (r.tag.id)}
              <button
                class="chip"
                class:on={String(currentTagId) === String(r.tag.id)} aria-pressed={String(currentTagId) === String(r.tag.id)}
                class:top={i === 0 && (scored || query)}
                class:busy={busy === r.tag.id}
                disabled={!!busy}
                style={r.tag.color ? `--chip:${r.tag.color};--chip-ink:${chipInk(r.tag.color)}` : ""}
                on:click={() => apply(r.tag)}>
                {#if i < 9 && !query}<kbd>{i + 1}</kbd>{/if}
                <span>{r.tag.name}</span>
                {#if r.score != null && r.score >= 0.01}<small>{Math.round(r.score * 100)} %</small>{/if}
              </button>
            {/each}
            {#if !shown.length}
              <p class="muted pad">Aucun genre ne correspond.</p>
            {/if}
          </div>
          </div>
        {/if}
      </div>

      {#if currentTagId}
        <footer>
          <button class="clear" disabled={!!busy} on:click={() => apply(null)}>
            Retirer l'étiquette
          </button>
        </footer>
      {/if}
    </div>
  </div>
{/if}

<style>
  .overlay {
    position: fixed;
    inset: 0;
    z-index: 320;
    background: rgba(0, 0, 0, 0.6);
    display: grid;
    place-items: center;
    padding: 20px;
  }
  .sheet {
    width: min(520px, 100%);
    /* One height: the vocabulary fills it, and neither its arrival nor a search
       moves the sheet under the finger. */
    height: min(78vh, 680px);
    display: flex;
    flex-direction: column;
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
    border-radius: 16px;
    box-shadow: 0 24px 70px rgba(0, 0, 0, 0.55);
    overflow: hidden;
  }
  header {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 16px 16px 10px;
  }
  .thumb {
    width: 48px;
    flex: none;
  }
  .ttl {
    min-width: 0;
    flex: 1;
  }
  .ttl h2 {
    margin: 0 0 2px;
    font-size: 1.05rem;
  }
  .ttl p {
    margin: 0;
    font-size: 0.85rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .close {
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    border-radius: 50%;
    color: var(--text-dim);
    flex: none;
  }
  .close:hover {
    background: var(--bg-hover);
    color: var(--text);
  }
  .body {
    overflow-y: auto;
    padding: 0 16px 10px;
    flex: 1;
  }
  .bone {
    height: 38px;
    border-radius: 999px;
    background: var(--bg-elev);
  }
  .bone.field {
    display: block;
    height: 44px;
    margin-bottom: 18px;
    border-radius: 12px;
  }
  .q {
    display: flex;
    align-items: center;
    gap: 8px;
    height: 44px;
    padding: 0 12px;
    margin-bottom: 8px;
    border-radius: 12px;
    background: var(--bg-elev);
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
  }
  .q:focus-within {
    border-color: var(--accent);
  }
  .q input {
    flex: 1;
    min-width: 0;
    height: 100%;
    border: 0;
    background: none;
    outline: none;
    color: var(--text);
    font-size: 0.95rem;
  }
  .order {
    margin: 0 0 10px;
    font-size: 0.75rem;
    text-transform: uppercase;
    letter-spacing: 0.06em;
  }
  .grid {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    padding-bottom: 8px;
  }
  .chip {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    min-height: 38px;
    padding: 7px 14px;
    border-radius: 999px;
    border: 1px solid var(--bg-hover);
    background: var(--bg-elev);
    color: var(--text);
    font-weight: 600;
    font-size: 0.85rem;
  }
  .chip:hover {
    border-color: var(--chip, var(--accent));
  }
  .chip.on {
    background: var(--chip, var(--accent));
    border-color: var(--chip, var(--accent));
    color: var(--chip-ink, var(--onbtn));
  }
  .chip.top:not(.on) {
    border-color: var(--chip, var(--accent));
    background: color-mix(in srgb, var(--chip, var(--accent)) 12%, var(--bg-elev));
  }
  .chip kbd {
    background: color-mix(in srgb, var(--tx) 8%, transparent);
    border-radius: 5px;
    padding: 0 5px;
    font: inherit;
    font-size: 0.7rem;
    font-weight: 700;
    color: var(--text-dim);
  }
  .chip.on kbd {
    color: inherit;
  }
  .chip small {
    font-weight: 500;
    opacity: 0.7;
    font-variant-numeric: tabular-nums;
  }
  .chip.busy {
    opacity: 0.6;
  }
  .pad {
    padding: 16px 4px 20px;
    font-size: 0.9rem;
  }
  footer {
    padding: 10px 16px 16px;
    border-top: 1px solid var(--bg-hover);
  }
  .clear {
    color: var(--text-dim);
    font-size: 0.85rem;
    font-weight: 600;
  }
  .clear:hover {
    color: var(--text);
  }
  /* No key to press under a finger. */
  @media (pointer: coarse) {
    .chip kbd {
      display: none;
    }
  }
  /* A phone's sheet stands on the bottom edge, like every other one. */
  @media (max-width: 640px) {
    .overlay {
      place-items: end center;
      padding: 0;
    }
    .sheet {
      width: 100%;
      max-height: 92dvh;
      padding-bottom: env(safe-area-inset-bottom, 0px);
      border-radius: 24px 24px 0 0;
      border-bottom: none;
    }
  }
</style>