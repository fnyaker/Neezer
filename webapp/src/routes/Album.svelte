<script>
  import { entityRef } from "../lib/entity.js";
  import { push } from "svelte-spa-router";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import { api } from "../lib/api.js";
  import { player, toasts, isAdmin, openExport, openGenreBulk, downloads } from "../lib/stores.js";
  import { setDownloads, setKey, setState } from "../lib/setdownload.js";
  import { toggleEntityFavorite, entityHeart, entityMeta, downloadTracks, setDownloadMenu } from "../lib/actions.js";
  import { openMenuAt, keepNativeMenu } from "../lib/trackmenu.js";
  import { counted, span } from "../lib/format.js";
  import FactLine from "../components/FactLine.svelte";
  import Cover from "../components/Cover.svelte";
  import TrackList from "../components/TrackList.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import Icon from "../components/Icon.svelte";
  import CollectionActions from "../components/CollectionActions.svelte";
  import { fadeIn } from "../lib/motion.js";
  import { mainSource } from "../lib/sources.js";

  export let params = {};

  let id = null;
  let data = null;
  let fav = false;
  let loading = true;
  let loadError = null; // why there is nothing to show (components/LoadFailed)
  // Tracks Deezer lists on this album that the library does not hold:
  // null = loading, [] = none (or Deezer unreachable).
  let onDeezer = null;
  $: elsewhere = $mainSource?.name || "Deezer";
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

  $: dl = setState($setDownloads[setKey("album", id)], data?.tracks, $downloads);
  function downloadAll() {
    if (dl.phase !== "busy" && data?.tracks?.length) downloadTracks(data.tracks, null, { set: setKey("album", id) });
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
        data.album.year && String(data.album.year),
        counted(data.tracks.length, "titre"),
        span(total),
      ]
    : [];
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
    <header class="banner gh" data-hold on:contextmenu={bandMenu}>
      <div class="art"><Cover src={data.album.cover} alt={data.album.title} kind="album" eager /></div>
      <div class="meta">
        <FactLine {facts} />
        <h1>{data.album.title}</h1>
        <button class="artist" on:click={() => entityRef(data.album.artist) && push("/artist/" + entityRef(data.album.artist))}>
          {data.album.artist?.name}
        </button>
      </div>
    </header>

    <div class="acts">
      <CollectionActions
        play={{ context: { kind: "album", id }, action: playAll }}
        second={{ label: "Mélanger", icon: "shuffle", action: shufflePlay }}
        download={REMOTE ? null : { state: dl, action: downloadAll, menu: setDownloadMenu(dl, setKey("album", id), data?.tracks), name: "Télécharger l'album", done: "Téléchargé", title: "Télécharger sur l'appareil (hors ligne)" }}
        heart={CAN_KEEP ? { on: fav, action: toggleFav, name: "Favori" } : null}
        extras={[
          CAN_KEEP && { label: "Exporter", name: "Exporter", icon: "archive", action: () => openExport("album", id, data.album.title), title: "Exporter : vers Spotify, YouTube Music…, en ZIP ou en liste" },
          $isAdmin && CAN_KEEP && {
            label: "Donner un genre",
            icon: "tag",
            compact: true,
            name: "Donner un genre à l'album",
            title: "Donner un genre à tout l'album",
            action: () => openGenreBulk({ kind: "album", title: data.album.title, cover: data.album.cover, tracks: data.tracks }),
          },
        ]}
      />
    </div>

    <TrackList tracks={data.tracks} numbered showAlbum={false} showCover={false} context={{ kind: "album", id }} />

    {#if data.library && onDeezer === null && $mainSource}
      <h2 class="section-title more">Disponible sur {elsewhere}</h2>
      <Skeleton kind="list" count={3} />
    {:else if onDeezer?.length}
      <h2 class="section-title more">Disponible sur {elsewhere}</h2>
      <TrackList tracks={onDeezer} showAlbum={false} showCover={false} context={{ kind: "album", id }} />
    {:else if deezerDown}
      <p class="muted down">{elsewhere} est injoignable : la suite de l'album n'est pas affichée.</p>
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
  h1 {
    margin: 0;
    font-family: var(--font-display);
    font-weight: 800;
    text-wrap: balance;
    font-size: var(--title-entity);
    line-height: 0.95;
    letter-spacing: -0.04em;
    overflow-wrap: anywhere;
  }
  .artist {
    /* A link set as a button: without this the button's own padding indented
       the artist from the title and the label above it. */
    align-self: flex-start;
    padding: 0;
    text-align: left;
    font-family: var(--font-display);
    font-weight: 600;
    font-size: 16px;
    letter-spacing: -0.01em;
    color: var(--tx);
  }
  .artist:hover {
    text-decoration: underline;
  }
  .acts {
    margin: 0 0 18px;
  }
  .more {
    margin: 28px 0 10px;
  }
  .down {
    margin: 18px 0 0;
    font-size: 0.9rem;
  }
  @media (max-width: 640px) {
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
    .artist {
      font-size: 15px;
    }
  }
</style>
