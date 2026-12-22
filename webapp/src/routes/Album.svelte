<script>
  import { entityRef } from "../lib/entity.js";
  import { push } from "svelte-spa-router";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import { api } from "../lib/api.js";
  import { player, toasts, isAdmin, openExport, openGenreBulk } from "../lib/stores.js";
  import { toggleEntityFavorite, entityHeart, entityMeta, downloadTracks } from "../lib/actions.js";
  import { openMenuAt, keepNativeMenu } from "../lib/trackmenu.js";
  import { counted, span } from "../lib/format.js";
  import Cover from "../components/Cover.svelte";
  import TrackList from "../components/TrackList.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import Icon from "../components/Icon.svelte";
  import PlayAllButton from "../components/PlayAllButton.svelte";
  import { fadeIn } from "../lib/motion.js";

  export let params = {};

  let id = null;
  let data = null;
  let fav = false;
  let loading = true;
  let loadError = null; // why there is nothing to show (components/LoadFailed)
  // Tracks Deezer lists on this album that the library does not hold:
  // null = loading, [] = none (or Deezer unreachable).
  let onDeezer = null;
  let deezerDown = false;

  $: if (params.id && params.id !== id) {
    id = params.id;
    load(id);
  }

  // Sequence guard: navigating quickly between albums must not let an EARLIER
  // response (delayed by the network / offline retries) overwrite the page.
  let loadSeq = 0;
  async function load(albumId) {
    const mine = ++loadSeq;
    loading = true;
    loadError = null;
    data = null;
    onDeezer = null;
    deezerDown = false;
    try {
      // Stale-while-revalidate: an album you've opened before paints straight
      // from disk instead of showing a skeleton for the length of a round-trip.
      const asked = Date.now();
      await api.swr("/album/" + albumId, (r, stale) => {
        if (mine !== loadSeq) return;
        data = r;
        fav = entityHeart("album", albumId, r.album?.is_favorite, { asked, stale }); // correct heart state on open
        loading = false;
      });
      // After the page is on screen: the rest of the tracklist.
      if (mine === loadSeq && data?.library) {
        api
          .albumOnDeezer(albumId)
          .then((r) => {
            if (mine === loadSeq) onDeezer = r.tracks || [];
          })
          .catch(() => {
            if (mine !== loadSeq) return;
            onDeezer = [];
            deezerDown = true;
          });
      }
    } catch (e) {
      if (mine === loadSeq && !data) {
        data = null;
        loadError = e;
      }
      // The page was painted from the copy on this device and the refresh
      // failed: nothing will ask Deezer, so its section must not stay a
      // skeleton for ever.
      if (mine === loadSeq && data && onDeezer === null) onDeezer = [];
    }
    if (mine === loadSeq) loading = false;
  }

  function playAll() {
    if (data?.tracks?.length) player.playQueue(data.tracks, 0, { kind: "album", id });
  }
  function shufflePlay() {
    if (data?.tracks?.length) player.shufflePlay(data.tracks, { kind: "album", id });
  }

  function toggleFav() {
    const mine = id;
    return toggleEntityFavorite("album", id, !fav, entityMeta("album", data?.album || {}), (on) => {
      if (id === mine) fav = on;
    });
  }

  let dlBusy = false;
  async function downloadAll() {
    if (dlBusy || !data?.tracks?.length) return;
    dlBusy = true;
    try {
      await downloadTracks(data.tracks);
    } finally {
      dlBusy = false;
    }
  }

  // A right click (a long press on a phone) on the band: the whole record into
  // the queue without leaving its page, as Spotify's header and Apple Music's
  // artwork offer. Only the verbs the page has no button for, and the titles in
  // hand — no request. The artist link keeps the browser's own menu.
  function bandMenu(e) {
    if (keepNativeMenu(e) || e.target.closest?.("button, a") || !data?.tracks?.length) return;
    openMenuAt(e, [
      { label: "Lire ensuite", icon: "next", action: () => player.playNext(data.tracks) },
      { label: "Ajouter à la file", icon: "queue", action: () => player.addToQueue(data.tracks) },
    ]);
  }

  $: total = (data?.tracks || []).reduce((s, t) => s + (t.duration || 0), 0);
  $: facts = data?.album
    ? [
        "Album",
        data.album.year,
        counted(data.tracks.length, "titre"),
        span(total),
      ]
        .filter(Boolean)
        .join(" · ")
    : "";
</script>

{#if loading}
  <Skeleton kind="header" />
  <Skeleton kind="list" />
{:else if !data?.album}
  <LoadFailed error={loadError} notFound="Album introuvable." on:retry={() => load(id)} />
{:else}
  <div in:fadeIn>
    <!-- §6: the same band as the artist and playlist pages — `--s2`, a
         hairline, a 200 px sleeve and the title at 72. -->
    <header class="banner gh" on:contextmenu={bandMenu}>
      <div class="art"><Cover src={data.album.cover} alt={data.album.title} kind="album" eager /></div>
      <div class="meta">
        <span class="kind">{facts}</span>
        <h1>{data.album.title}</h1>
        <button class="artist" on:click={() => entityRef(data.album.artist) && push("/artist/" + entityRef(data.album.artist))}>
          {data.album.artist?.name}
        </button>
      </div>
    </header>

    <div class="actions">
      <PlayAllButton context={{ kind: "album", id }} onPlay={playAll} />
      <button class="btn btn-ghost" on:click={shufflePlay}><Icon name="shuffle" size={16} /> Mélanger</button>
      {#if !REMOTE}
        <button class="btn btn-ghost" on:click={downloadAll} disabled={dlBusy} aria-label="Télécharger l'album" title="Télécharger sur l'appareil (hors-ligne)"><Icon name="download" size={16} /> Télécharger</button>
      {/if}
      {#if CAN_KEEP}
        <button class="btn btn-ghost" on:click={() => openExport("album", id, data.album.title)} aria-label="Exporter" title="Exporter : vers Spotify, YouTube Music…, en ZIP ou en liste"><Icon name="archive" size={16} /> Exporter</button>
        <button class="btn btn-icon" class:on={fav} on:click={toggleFav} aria-label="Favori" aria-pressed={fav}><Icon name={fav ? "heartFilled" : "heart"} size={20} /></button>
      {/if}
      {#if $isAdmin && CAN_KEEP}
        <button
          class="btn btn-icon"
          on:click={() => openGenreBulk({ kind: "album", title: data.album.title, cover: data.album.cover, tracks: data.tracks })}
          aria-label="Donner un genre à l'album"
          title="Donner un genre à tout l'album"><Icon name="tag" size={20} /></button>
      {/if}
    </div>

    <TrackList tracks={data.tracks} numbered showAlbum={false} showCover={false} context={{ kind: "album", id }} />

    {#if data.library && onDeezer === null}
      <h2 class="section-title more">Disponible sur Deezer</h2>
      <Skeleton kind="list" count={3} />
    {:else if onDeezer?.length}
      <h2 class="section-title more">Disponible sur Deezer</h2>
      <TrackList tracks={onDeezer} showAlbum={false} showCover={false} context={{ kind: "album", id }} />
    {:else if deezerDown}
      <p class="muted down">Deezer est injoignable : la suite de l'album n'est pas affichée.</p>
    {/if}
  </div>
{/if}

<style>
  .banner {
    display: flex;
    align-items: flex-end;
    gap: 28px;
    margin: calc(-1 * var(--page-y)) calc(-1 * var(--page-x)) 20px;
    padding: 40px var(--page-x) 28px;
    background: var(--s2);
    border-bottom: 1px solid var(--ln);
  }
  .art {
    width: 200px;
    flex: none;
    border-radius: var(--r-cover);
    overflow: hidden;
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 10px;
    min-width: 0;
  }
  .kind {
    font-family: var(--font-mono);
    font-size: 12px;
    letter-spacing: 0.04em;
    color: var(--dim);
  }
  h1 {
    margin: 0;
    font-family: var(--font-display);
    font-weight: 800;
    text-wrap: balance;
    font-size: clamp(34px, 6vw, 72px);
    line-height: 0.95;
    letter-spacing: -0.04em;
    overflow-wrap: anywhere;
  }
  .artist {
    /* A link set as a button: without this the button's own padding indented
       the artist from the title and the label above it. */
    align-self: flex-start;
    padding: 0;
    font-family: var(--font-display);
    font-weight: 600;
    font-size: 16px;
    letter-spacing: -0.01em;
    color: var(--tx);
  }
  .artist:hover {
    text-decoration: underline;
  }
  .actions {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
    margin: 0 0 18px;
  }
  .btn-icon.on {
    color: var(--hrt);
    border-color: var(--hrt);
  }
  .more {
    margin: 28px 0 10px;
  }
  .down {
    margin: 18px 0 0;
    font-size: 0.9rem;
  }
  @media (max-width: 640px) {
    /* Same as the playlist page: one scrolling row of actions, not three. */
    .actions {
      flex-wrap: wrap;
      overflow: visible;
      padding-bottom: 2px;
    }
    /* Spotify's phone header: the sleeve and the facts share one short band,
       so the tracklist is not pushed a screen and a half down. */
    .banner {
      flex-direction: row;
      align-items: center;
      gap: 14px;
      padding: 16px var(--page-x) 16px;
    }
    .art {
      width: 96px;
    }
    .meta {
      gap: 6px;
    }
    h1 {
      /* §9: the entity title is 32–40 under a finger. It was 25–27 (a 7vw
         clamp), which read as a caption beside the 96 px sleeve. The band
         stays short because the sleeve is; a long title wraps to two or three
         lines and grows the band by its own line-height, never sideways. */
      font-size: clamp(32px, 8.5vw, 40px);
    }
    .kind {
      line-height: 1.5;
    }
    .artist {
      font-size: 15px;
    }
  }
</style>
