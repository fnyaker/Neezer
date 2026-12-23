<script>
  import { entityRef, trackEntityRef } from "../lib/entity.js";
  // What lives under the full-screen player: for a podcast, the episode's
  // chapters, description and facts; for music, the credits of the track, the
  // artist behind it and — last, because it is the long one — tracks that sound
  // like it. On the phone it is what a swipe up from
  // the player reveals; on the desktop it is a tab beside the queue.
  //
  // The similar tracks are Deezer's own mix for the track (the same call the
  // radio uses) — until we can compute them from our own analysis; the panel
  // only asks for a list of tracks, so that swap is one call.
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { onMount, onDestroy } from "svelte";
  import { push } from "svelte-spa-router";
  import { fadeIn } from "../lib/motion.js";
  import { api } from "../lib/api.js";
  import { player, immersiveOpen, toasts, seekTo } from "../lib/stores.js";
  import { compactNumber } from "../lib/format.js";
  import Card from "./Card.svelte";
  import Cover from "./Cover.svelte";
  import Icon from "./Icon.svelte";
  import PodcastEpisodePanel from "./PodcastEpisodePanel.svelte";
  import TrackCredits from "./TrackCredits.svelte";
  import TrackList from "./TrackList.svelte";

  export let track = null;
  export let position = 0;
  export let seg = null;
  export let initialPosition = null;
  export let segToken = 0;

  $: podcast = !!track?.podcast;

  // What the mix and the credits are asked by: the row's id (a request names a
  // track by trackRef). An episode has neither.
  $: id = track && !track.podcast ? trackRef(track) : null;
  $: artistId = track && !track.podcast ? trackEntityRef(track, "artist", track.artist) || null : null;

  let similar = null; // null = loading
  let similarFailed = false;
  let about = null;
  // The artist `about` describes. While the next artist is being asked for,
  // the previous one's card stays in place (no jump of the sections below)
  // but is marked stale — dimmed and inert — and it goes away if the new
  // answer never comes: the previous artist never sits under a new track.
  let aboutFor = null;
  let credits = null; // { credits: [{role, label, people}], info } — null until known
  let seqS = 0;
  let seqA = 0;
  let seqC = 0;
  const memo = new Map(); // track id -> similar tracks, for the moment the panel is reopened

  $: loadSimilar(id);
  $: loadAbout(artistId);
  // A string, on purpose: `track` is the store's object, handed over again on
  // every progress tick, and a reactive statement reading it would ask again
  // four times a second. A string only changes when the track does.
  $: cid = track && !track.podcast ? trackRef(track) : null;
  $: loadCredits(cid);

  // Who wrote it, composed it, produced it. Best-effort: with nothing to show
  // the section is simply not there.
  async function loadCredits(tid) {
    const mine = ++seqC;
    credits = null;
    if (!tid) return;
    try {
      const d = await api.swr("/track/" + tid + "/credits", (c) => {
        if (mine === seqC) credits = c;
      });
      if (mine === seqC) credits = d;
    } catch {
      /* nothing to show */
    }
  }

  async function loadSimilar(tid) {
    const mine = ++seqS;
    similarFailed = false;
    if (!tid) {
      similar = [];
      return;
    }
    if (memo.has(tid)) {
      similar = memo.get(tid);
      return;
    }
    similar = null;
    try {
      const r = await api.trackRadio(tid);
      if (mine !== seqS) return;
      similar = (r.tracks || []).filter((t) => trackKey(t) !== trackKey(track));
      if (similar.length) {
        if (memo.size > 30) memo.clear();
        memo.set(tid, similar);
      }
    } catch {
      if (mine === seqS) {
        similar = [];
        similarFailed = true;
      }
    }
  }

  async function loadAbout(aid) {
    const mine = ++seqA;
    if (!aid) {
      about = null;
      aboutFor = null;
      return;
    }
    // The page's copy first (it may be in the offline cache), then the fresh one.
    try {
      await api.swr("/artist/" + aid, (d) => {
        if (mine !== seqA) return;
        about = d;
        aboutFor = aid;
      });
    } catch {
      // No answer for THIS artist (and no cached copy): the card goes, rather
      // than keep the previous artist under the new track.
      if (mine === seqA && aboutFor !== aid) {
        about = null;
        aboutFor = null;
      }
    }
  }

  function playAll() {
    if (!similar?.length) return;
    player.playQueue(similar, 0, { kind: "similar", id });
  }
  function queueAll() {
    if (!similar?.length) return;
    player.addToQueue(similar);
  }
  function retry() {
    loadSimilar(id);
  }

  // Following a link from in here (a card, a row's menu) leaves the player.
  const away = () => immersiveOpen.set(false);
  onMount(() => window.addEventListener("hashchange", away));
  onDestroy(() => window.removeEventListener("hashchange", away));

  $: aboutStale = !!about && aboutFor !== artistId;
  $: top = about?.top?.slice(0, 5) || [];
  $: related = about?.related || [];
</script>

<div class="more" in:fadeIn>
  <!-- A panel that fails to draw costs the panel, not the player around it. -->
  <svelte:boundary onerror={(e) => console.error("[player] the panel failed", e)}>
  {#snippet failed()}<p class="muted empty">Affichage impossible.</p>{/snippet}
  {#if podcast}
    <PodcastEpisodePanel
      episode={track}
      {position}
      {initialPosition}
      {seg}
      {segToken}
      isCurrent={true}
      onSeek={(seconds) => {
        player.setProgress(seconds, $player.duration);
        seekTo.set(seconds);
      }}
    />
  {:else}
  {#if !id && !artistId && !credits?.credits?.length}
    <p class="muted empty">Rien à afficher.</p>
  {/if}

  <!-- P17/I6: one section, one fade when its answer arrives — never a per-card
       intro (M11). The wrapper is a plain block, so the headings' margins
       collapse exactly as they did without it. -->
  {#if credits && (credits.credits?.length || Object.keys(credits.info || {}).length)}
    <section class="sect" in:fadeIn>
      <h3 class="first">Crédits</h3>
      <TrackCredits data={credits} />
    </section>
  {/if}

  {#if about && about.artist}
    <section
      class="sect about"
      class:stale={aboutStale}
      inert={aboutStale}
      aria-hidden={aboutStale ? "true" : undefined}
      aria-busy={aboutStale}
      in:fadeIn
    >
      <h3 class="sec">À propos de l'artiste</h3>
      <!-- M7: the new artist replaces the old in place, intro only. -->
      {#key aboutFor}
      <div in:fadeIn>
      <button class="artist" on:click={() => push("/artist/" + entityRef(about.artist))}>
        <span class="pic"><Cover src={about.artist.picture} alt={about.artist.name} kind="artist" round /></span>
        <span class="ameta">
          <span class="aname">{about.artist.name}</span>
          {#if about.artist.nb_fan}<span class="muted">{compactNumber(about.artist.nb_fan)} fans</span>{/if}
        </span>
        <Icon name="chevronRight" size={18} />
      </button>
      {#if top.length}
        <h4>Titres populaires</h4>
        <TrackList tracks={top} numbered showAlbum={false} context={{ kind: "artist", id: entityRef(about.artist) }} />
      {/if}
      {#if related.length}
        <h4>Artistes similaires</h4>
        <div class="shelf">{#each related as a, i (entityRef(a) + ":" + i)}<Card item={a} kind="artist" />{/each}</div>
      {/if}
      </div>
      {/key}
    </section>
  {/if}

  {#if id}
    <section class="sect" in:fadeIn>
      <div class="head sec">
        <h3>Titres similaires</h3>
        {#if similar?.length}
          <div class="acts">
            <button class="pill" on:click={playAll}><Icon name="play" size={15} /> Tout lire</button>
            <button class="ghost" on:click={queueAll} aria-label="Ajouter à la file"><Icon name="queue" size={17} /></button>
          </div>
        {/if}
      </div>
      {#if similar === null}
        <p class="muted status">Recherche de titres qui vont bien avec celui-ci…</p>
      {:else if similar.length}
        <TrackList tracks={similar} numbered context={{ kind: "similar", id }} showAlbum={false} />
      {:else}
        <p class="muted status">
          {similarFailed ? "Titres similaires indisponibles pour le moment." : "Aucun titre similaire trouvé."}
          {#if similarFailed}<button class="link" on:click={retry}>Réessayer</button>{/if}
        </p>
      {/if}
    </section>
  {/if}
  {/if}
  </svelte:boundary>
</div>

<style>
  /* The surface hands its own colours down (the desktop side card is --s1,
     the phone's panel is the same theme surface): nothing here is literal. */
  .more {
    padding: 0 0 24px;
    color: var(--tx);
    --tc-dim: var(--dim);
    --tc-line: var(--ln);
  }
  /* The previous artist while the next one is asked for: still there (the
     sections below do not jump), plainly not the current one. Opacity only,
     on a token (M1/M6); the card it holds has no backdrop of its own (M8). */
  .about {
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .about.stale {
    opacity: 0.4;
  }
  .head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 6px;
  }
  h3 {
    margin: 12px 0 8px;
    font-family: var(--font-display);
    font-size: 1.1rem;
    letter-spacing: -0.01em;
  }
  .head h3 {
    margin: 0;
  }
  .sec {
    margin-top: 24px;
  }
  .head.sec {
    margin-bottom: 6px;
  }
  h3.first {
    margin-top: 6px;
  }
  h4 {
    margin: 18px 0 8px;
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 500;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
  }
  .acts {
    display: flex;
    gap: 8px;
    align-items: center;
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 8px 14px;
    font-size: 0.82rem;
    font-weight: 700;
    border-radius: 999px;
    color: var(--onbtn);
    background: var(--btn);
    /* An accent control on the material wears its hairline (app.css). */
    box-shadow:
      inset 0 1px 0 var(--glass-hi),
      inset 0 -1px 0 color-mix(in srgb, var(--glass-lo) 60%, transparent);
  }
  .ghost {
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    border-radius: 999px;
    background-color: color-mix(in srgb, var(--s1) 46%, transparent);
    background-image: var(--glass-beam-x);
    background-size: 100% 1px;
    background-position: top left;
    background-repeat: no-repeat;
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tx) 9%, transparent);
    color: var(--tx);
  }
  .ghost:hover {
    background-color: var(--glass-hover);
  }
  .status,
  .empty {
    margin: 14px 2px;
    line-height: 1.5;
  }
  .link {
    margin-left: 6px;
    color: var(--ac-text);
    font-weight: 700;
  }
  .artist {
    display: flex;
    align-items: center;
    gap: 14px;
    width: 100%;
    padding: 10px;
    border-radius: 14px;
    text-align: left;
    color: inherit;
    /* The artist card is a card: tier 1's fill, never a blurred backdrop (this
       panel already sits on one), with the light on its top edge. */
    background-color: var(--glass-bg);
    background-image: var(--glass-beam-x), var(--glass-rim-x);
    background-size: 100% 1px, 100% 1px;
    background-position: top left, bottom left;
    background-repeat: no-repeat, no-repeat;
    border: 1px solid var(--glass-border);
  }
  .artist:hover {
    background-color: var(--glass-hover);
  }
  .pic {
    width: 64px;
    height: 64px;
    flex: none;
  }
  .ameta {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
    flex: 1;
  }
  .aname {
    font-weight: 800;
    font-size: 1.05rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
</style>
