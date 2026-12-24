<script>
  import { entityRef } from "../lib/entity.js";
  import { api, failureCause } from "../lib/api.js";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import { player, toasts, isAdmin, openGenreBulk, dislikedArtists, wantedArtists } from "../lib/stores.js";
  import { toggleEntityFavorite, entityHeart, watchEntityHeart, entityMeta, startArtistRadio, toggleArtistDislike } from "../lib/actions.js";
  import { artistDislikeItem } from "../lib/trackmenu.js";
  import FactLine from "../components/FactLine.svelte";
  import { counted } from "../lib/format.js";
  import Avatar from "../components/Avatar.svelte";
  import Card from "../components/Card.svelte";
  import TrackList from "../components/TrackList.svelte";
  import PersonCredits from "../components/PersonCredits.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import CollectionActions from "../components/CollectionActions.svelte";
  import Icon from "../components/Icon.svelte";
  import { isMobile, onMobileChange } from "../lib/viewport.js";
  import { onDestroy } from "svelte";
  import { rememberScreen, recallScreen } from "../lib/nav.js";
  import { fadeIn } from "../lib/motion.js";
  import { mainSource } from "../lib/sources.js";
  import { keyed } from "../lib/keyed.js";

  export let params = {};

  // The row of actions stands under the name on a desktop; on a phone the
  // column beside the portrait is 200 px wide, so it takes the page's width.
  let phone = isMobile();
  onDestroy(onMobileChange((m) => (phone = m)));

  let id = null;
  let data = null;
  let disco = null;
  // Albums Deezer has and the library does not: null = loading, [] = none (or
  // Deezer unreachable — the library page above is complete on its own).
  let onDeezer = null;
  $: elsewhere = $mainSource?.name || "Deezer";
  let deezerDown = false;
  let fav = false;
  let loading = true;
  let loadError = null; // why there is nothing to show (components/LoadFailed)

  // Two views on the artist page: the card-based overview and a flat, full
  // "Titres" list (all of the artist's tracks, loaded lazily on first open).
  let tab = "overview";
  let allTracks = null; // null = not loaded yet, [] = loaded/empty
  let tracksLoading = false;
  // Why the list could not be read. A failure is NOT « aucun titre »: the pane
  // says the cause and offers « Réessayer », and the header keeps its fans
  // count instead of claiming « 0 titre ».
  let tracksError = null;
  // Which tab we were on when we left this history entry. load() clears the tab
  // on every artist change, so it is consumed THERE (on the first load) rather
  // than applied here, where it would be overwritten a moment later.
  let restoredTab = recallScreen()?.tab || null;
  $: rememberScreen({ tab });

  $: if (params.id && params.id !== id) {
    id = params.id;
    load(id);
  }

  // Lazily fetch the full track list the first time the "Titres" tab is opened.
  $: if (tab === "tracks" && allTracks === null && !tracksLoading && !tracksError) loadTracks(id);

  async function loadTracks(artistId) {
    tracksLoading = true;
    tracksError = null;
    try {
      const r = await api.artistTracks(artistId);
      if (artistId === id) allTracks = r.tracks || [];
    } catch (e) {
      // One request per press: the reactive loader above waits for « Réessayer ».
      if (artistId === id) tracksError = e || { status: 0 };
    }
    if (artistId === id) tracksLoading = false;
  }

  function playAllTracks() {
    if (allTracks?.length) player.playQueue(allTracks, 0, { kind: "artist", id });
  }
  // « Mélanger »: the album page's shuffle on the artist's whole list — the
  // rows the tab already holds, no request.
  function shuffleAllTracks() {
    if (allTracks?.length) player.shufflePlay(allTracks, { kind: "artist", id });
  }

  // Sequence guard: a delayed earlier response (network / offline retries)
  // must not overwrite the page after a quick navigation to another artist.
  let loadSeq = 0;
  async function load(artistId) {
    const mine = ++loadSeq;
    loading = true;
    loadError = null;
    data = null;
    disco = null;
    onDeezer = null;
    deezerDown = false;
    fav = false;
    tab = restoredTab || "overview";
    restoredTab = null;
    allTracks = null;
    tracksLoading = false;
    tracksError = null;
    try {
      // Cached copy first, fresh one right after — no skeleton on a revisit.
      const asked = Date.now();
      await api.swr("/artist/" + artistId, (r, stale) => {
        if (mine !== loadSeq) return;
        data = r;
        fav = entityHeart("artist", artistId, r.artist?.is_favorite, { asked, stale }); // correct when the source reports it
        loading = false;
      });
      // After the page is on screen: what only Deezer has.
      if (mine === loadSeq && data?.library) loadOnDeezer(artistId, mine);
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
    if (mine !== loadSeq || !data) return; // no page: nothing to put a discography on
    api
      .discography(artistId)
      .then((r) => {
        if (mine === loadSeq) disco = r.discography;
      })
      .catch(() => {
        if (mine === loadSeq) disco = null;
      });
  }

  function loadOnDeezer(artistId, mine) {
    api
      .artistOnDeezer(artistId)
      .then((r) => {
        if (mine === loadSeq) onDeezer = r.albums || [];
      })
      .catch(() => {
        if (mine !== loadSeq) return;
        onDeezer = [];
        deezerDown = true;
      });
  }

  async function playTop() {
    if (data?.top?.length) return player.playQueue(data.top, 0, { kind: "artist", id });
    // Nothing of them is on the page: the titles the « Titres » tab shows.
    const start = player.starting();
    if (allTracks === null) await loadTracks(id);
    if (!start.current()) return;
    if (allTracks?.length) start.play(allTracks, 0, { kind: "artist", id });
    else toasts.push(tracksError ? failureCause(tracksError) || "Impossible de lire ses titres" : "Aucun titre à lire", tracksError ? "error" : "info");
  }

  const startRadio = () => startArtistRadio(id);

  function toggleFav() {
    const mine = id;
    return toggleEntityFavorite("artist", id, !fav, entityMeta("artist", data?.artist || {}), (on) => {
      if (id === mine) fav = on;
    });
  }

  // « Je n'aime pas cet artiste » ends the follow; its « Annuler » gives it back.
  onDestroy(
    watchEntityHeart((kind, ref, on) => {
      if (kind === "artist" && ref === String(id)) fav = on;
    })
  );

  const TYPE_LABEL = { album: "Album", single: "Single", ep: "EP", compile: "Compilation" };
  function releaseSubtitle(r) {
    const type = TYPE_LABEL[r.record_type] || "Sortie";
    return r.year ? `${type} · ${r.year}` : type;
  }

  $: albums = disco?.album || data?.albums || [];
  $: singles = disco?.single || [];
  $: related = wantedArtists($dislikedArtists, data?.related);
  $: featured = disco?.featured || [];
  // The 5 most recent official releases (backend already sorts `all` by date).
  $: latest = ((disco?.all && disco.all.length ? disco.all : albums) || [])
    .slice(0, 5)
    .map((r) => ({ ...r, subtitle: releaseSubtitle(r) }));
  let actions;
  $: facts = data?.artist
    ? [
        "Artiste",
        allTracks !== null
          ? counted(allTracks.length, "titre")
          : data.artist.nb_fan
            ? counted(data.artist.nb_fan, "fan")
            : null,
      ]
    : [];
</script>

{#snippet acts()}
  <CollectionActions
    bind:this={actions}
    play={{ context: null, action: playTop }}
    second={{ label: "Radio", icon: "radio", action: startRadio }}
    heart={CAN_KEEP ? { on: fav, action: toggleFav, name: "Suivre", title: fav ? "Ne plus suivre" : "Suivre" } : null}
    extras={[
      // Every track of this artist the library holds, reviewed first.
      $isAdmin && CAN_KEEP && {
        label: "Donner un genre",
        icon: "tag",
        compact: true,
        name: "Donner un genre à l'artiste",
        title: "Donner un genre à tous ses titres de la bibliothèque",
        action: () => openGenreBulk({ kind: "artist", artist: id, title: data.artist.name, cover: data.artist.picture }),
      },
    ]}
    items={CAN_KEEP ? ($dislikedArtists, [artistDislikeItem(data.artist, toggleArtistDislike)]) : []}
  />
{/snippet}

{#if loading}
  <Skeleton kind="header" />
  <Skeleton kind="list" />
{:else if !data?.artist}
  <LoadFailed error={loadError} notFound="Artiste introuvable." on:retry={() => load(id)} />
{:else}
  <div in:fadeIn>
    <!-- §6: a plain `--s2` band under a hairline, not a gradient. The photo is
         round and 168 px, the name set at 88 in Bricolage 800. -->
    <header class="banner gh" data-hold on:contextmenu={(e) => actions?.bandMenu(e)}>
      <div class="art"><Avatar src={data.artist.picture} name={data.artist.name} size="100%" /></div>
      <div class="meta">
        <FactLine {facts} />
        <h1>{data.artist.name}</h1>
        {#if !phone}{@render acts()}{/if}
      </div>
    </header>
    {#if phone}<div class="acts">{@render acts()}</div>{/if}

    <div class="tabs" role="tablist" aria-label="Sections de l'artiste">
      <button
        class="chip"
        class:chip-active={tab === "overview"}
        role="tab"
        aria-selected={tab === "overview"}
        on:click={() => (tab = "overview")}>Aperçu</button>
      <button
        class="chip"
        class:chip-active={tab === "tracks"}
        role="tab"
        aria-selected={tab === "tracks"}
        on:click={() => (tab = "tracks")}>Titres</button>
      <!-- What this artist wrote, composed or produced for other titles of the
           library: shown only when there is some. -->
      {#if data.credited}
        <button
          class="chip"
          class:chip-active={tab === "credits"}
          role="tab"
          aria-selected={tab === "credits"}
          on:click={() => (tab = "credits")}>Crédits</button>
      {/if}
    </div>

    <!-- I2: the artist stays the same page (screenKey is /artist/x), so the
         TAB is the motion — one element fades, opacity only, no translate
         (the tabs differ in height, M7). A keyed block, so a tab click is the
         one committed change that plays it. -->
    {#key tab}
    <div class="tab-pane" in:fadeIn>
    {#if tab === "credits" && data.credited}
      <PersonCredits name={data.artist.name} />
    {:else if tab === "tracks"}
      {#if tracksError}
        <LoadFailed error={tracksError} notFound="Liste des titres introuvable." on:retry={() => loadTracks(id)} />
      {:else if allTracks === null}
        <Skeleton kind="list" />
      {:else if !allTracks.length}
        <p class="muted">Aucun titre trouvé pour cet artiste.</p>
      {:else}
        <div class="bar">
          <button class="btn btn-primary" on:click={playAllTracks}><Icon name="play" size={15} /> Tout lire</button>
          <button class="btn btn-ghost" on:click={shuffleAllTracks}><Icon name="shuffle" size={16} /> Mélanger</button>
          <span class="count label-mono">{counted(allTracks.length, "titre")}</span>
        </div>
        <TrackList tracks={allTracks} context={{ kind: "artist", id }} numbered />
      {/if}
    {:else}
      {#if latest.length}
        <h2 class="section-title">Dernières sorties</h2>
        <div class="latest">{#each keyed(latest, entityRef) as { item: a, rowKey } (rowKey)}<Card item={a} kind="album" />{/each}</div>
      {/if}

      {#if data.top?.length}
        <h2 class="section-title">Titres populaires</h2>
        <TrackList tracks={data.top.slice(0, 10)} numbered showAlbum={false} />
      {/if}

      {#if albums.length}
        <h2 class="section-title">Albums</h2>
        <div class="grid">{#each keyed(albums, entityRef) as { item: a, rowKey } (rowKey)}<Card item={a} kind="album" />{/each}</div>
      {/if}

      {#if data.library && onDeezer === null && $mainSource}
        <h2 class="section-title">Disponible sur {elsewhere}</h2>
        <Skeleton kind="shelf" count={5} />
      {:else if onDeezer?.length}
        <h2 class="section-title">Disponible sur {elsewhere}</h2>
        <div class="grid">{#each keyed(onDeezer, entityRef) as { item: a, rowKey } (rowKey)}<Card item={a} kind="album" />{/each}</div>
      {:else if deezerDown}
        <p class="muted down">{elsewhere} est injoignable : le reste du catalogue n'est pas affiché.</p>
      {/if}

      {#if singles.length}
        <h2 class="section-title">Singles &amp; EP</h2>
        <div class="grid">{#each keyed(singles, entityRef) as { item: a, rowKey } (rowKey)}<Card item={a} kind="album" />{/each}</div>
      {/if}

      {#if featured.length}
        <h2 class="section-title">Apparaît dans</h2>
        <div class="grid">{#each keyed(featured, entityRef) as { item: a, rowKey } (rowKey)}<Card item={a} kind="album" />{/each}</div>
      {/if}

      {#if related.length}
        <h2 class="section-title">Artistes similaires</h2>
        <div class="shelf">{#each keyed(related, entityRef) as { item: a, rowKey } (rowKey)}<Card item={a} kind="artist" />{/each}</div>
      {/if}

      {#if data.bio}
        <h2 class="section-title">Biographie</h2>
        <p class="bio muted">{data.bio}</p>
      {/if}
    {/if}
    </div>
    {/key}
  </div>
{/if}

<style>
  .section-title {
    margin: 32px 0 14px;
  }
  .section-title:first-child {
    margin-top: 0;
  }
  /* The band bleeds the page's own margins away (--page-y / --page-x), exactly
     as the old gradient header did, so the colour reaches both edges. */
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
    width: 168px;
    height: 168px;
    aspect-ratio: 1;
    flex: none;
    border-radius: 50%;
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
  .acts {
    margin: -4px 0 16px;
  }
  .tabs {
    display: flex;
    gap: 6px;
    flex-wrap: wrap;
    margin: 4px 0 24px;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 14px;
    flex-wrap: wrap;
    margin-bottom: 14px;
  }
  .count {
    font-size: 11px;
  }
  /* §6's "Dernières sorties" rail: six across, the caption under the sleeve. */
  .latest {
    display: grid;
    grid-template-columns: repeat(6, minmax(0, 1fr));
    gap: 16px;
  }
  .section-title {
    margin: 32px 0 14px;
  }
  .section-title:first-child {
    margin-top: 0;
  }
  .down {
    margin: 18px 0 0;
    font-size: 0.9rem;
  }
  .bio {
    line-height: 1.6;
    max-width: 70ch;
    white-space: pre-line;
  }
  @media (max-width: 1100px) {
    .latest {
      grid-template-columns: repeat(4, minmax(0, 1fr));
    }
  }
  @media (max-width: 820px) {
    .latest {
      grid-template-columns: repeat(3, minmax(0, 1fr));
    }
  }
  @media (max-width: 640px) {
    /* §9: a short band, like the album's and the playlist's — a 104 px disc
       and the name beside it, not a portrait stacked above three lines of
       chrome. The name is 32–40 at a finger, the actions scroll on one row. */
    .banner {
      flex-direction: row;
      align-items: center;
      gap: 14px;
      padding: 16px var(--page-x);
    }
    .art {
      width: 104px;
      height: 104px;
    }
    .meta {
      gap: 6px;
    }
    .latest {
      display: flex;
      gap: 12px;
      overflow-x: auto;
      padding-bottom: 4px;
      scroll-snap-type: x proximity;
    }
    .latest :global(.card) {
      flex: none;
      width: 148px;
      scroll-snap-align: start;
    }
  }
</style>
