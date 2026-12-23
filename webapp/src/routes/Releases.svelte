<script context="module">
  // The releases feed is ONE payload, read by TWO screens: Nouveautés paints it
  // and the shelves opened from its cards regroup it. It lives at module scope
  // (the same pattern as the Flow's style rows) so a card click costs no
  // request, the back button repaints in the first frame, and two quick
  // navigations cannot race two copies of the same list. A reload, or a visit
  // after FEED_FRESH_MS, asks the server again; the releases watcher keeps the
  // copy it serves current.
  import { api } from "../lib/api.js";
  import { get } from "svelte/store";
  import { user } from "../lib/stores.js";

  const FEED_FRESH_MS = 5 * 60_000;
  let feed = null;
  let feedUser = null;
  let feedAt = 0;
  let feedPromise = null;

  // The feed is personal. Logging out and back in as somebody else does not
  // reload the SPA (the login screen replaces the shell), so a cache keyed on
  // nothing would hand the next account the previous one's releases.
  const who = () => get(user)?.name || "";

  export function readReleasesFeed() {
    return feed && feedUser === who() ? feed : null;
  }

  export function writeReleasesFeed(data) {
    feed = data;
    feedUser = who();
    feedAt = Date.now();
    return feed;
  }

  export function releasesFeedStale(ms = FEED_FRESH_MS) {
    return !feed || feedUser !== who() || Date.now() - feedAt > ms;
  }

  // Opening or deep-linking a shelf also means those releases have been seen.
  // The DISPLAYED count stays this visit's (`take` reads it before this runs);
  // the shared feed is what a later back navigation reads, and it must not
  // announce the same releases as new twice.
  export function clearReleasesUnseen() {
    if (feed) feed = { ...feed, unseen: 0 };
    return feed;
  }

  export function loadReleasesFeed() {
    if (feedPromise) return feedPromise;
    const requester = who();
    feedPromise = api.swr("/releases", () => {}).then(
      (d) => {
        feedPromise = null;
        // The account changed while the request was in flight: answer the
        // caller that asked, never stamp those releases as the new account's.
        if (who() !== requester) return d;
        writeReleasesFeed(d);
        if (d.unseen) {
          clearReleasesUnseen();
          api.releasesSeen().catch(() => {});
        }
        return d;
      },
      (e) => {
        feedPromise = null;
        throw e;
      }
    );
    return feedPromise;
  }

  export const SHELF_COPY = {
    artists: { title: "Tes artistes" },
    discovery: { title: "Découverte" },
  };

  /**
   * Split the flat `tracks` list on each release card's `close_to`:
   *   artists   — favourites and the artists this person listens to (no close_to)
   *   discovery — artists close to a favourite (close_to set)
   * A release is counted once and its titles keep the release's own order;
   * both sides keep the API's newest-release-first order. The cards of the
   * payload are the authority on close_to, not the track's release stub.
   */
  export function buildReleaseShelves(payload) {
    const cards = new Map();
    for (const r of payload?.releases || []) {
      if (r?.deezer_id != null) cards.set(String(r.deezer_id), r);
    }
    const make = (key) => ({ key, releases: [], tracks: [], seenReleases: new Set(), seenTracks: new Set() });
    const buckets = { artists: make("artists"), discovery: make("discovery") };

    for (const t of payload?.tracks || []) {
      const rel = t?.release;
      if (!rel?.deezer_id) continue;
      const rid = String(rel.deezer_id);
      const card = cards.get(rid) || null;
      const bucket = card?.close_to ? buckets.discovery : buckets.artists;
      const tid = t?.deezer_id != null ? String(t.deezer_id) : "";
      if (tid && bucket.seenTracks.has(tid)) continue;
      if (tid) bucket.seenTracks.add(tid);
      bucket.tracks.push(t);
      if (!bucket.seenReleases.has(rid)) {
        bucket.seenReleases.add(rid);
        bucket.releases.push(
          card || {
            deezer_id: rel.deezer_id,
            title: rel.title || "",
            cover: rel.cover || null,
            kind: rel.kind || "",
            released: rel.released || null,
            nb_tracks: rel.nb_tracks || 0,
            close_to: null,
          }
        );
      }
    }

    return {
      artists: { key: "artists", releases: buckets.artists.releases, tracks: buckets.artists.tracks },
      discovery: {
        key: "discovery",
        releases: buckets.discovery.releases,
        tracks: buckets.discovery.tracks,
      },
    };
  }
</script>

<script>
  // Everything newly released by the artists this person follows or listens
  // to: a grid of cards, shown at once, newest first. Above it, the doors to the
  // same feed as two plain lists of titles (their artists, and what is close to
  // those artists). The server keeps it fresh on its own; this page only reads
  // it, and opening it marks it seen.
  import { onMount } from "svelte";
  import { push } from "svelte-spa-router";
  import { dislikedArtists, player, wanted } from "../lib/stores.js";
  import { playEntity, toggleEntityFavorite, entityMeta, buildEntityMenu } from "../lib/actions.js";
  import { openMenuAt } from "../lib/trackmenu.js";
  import { rememberScreen, recallScreen } from "../lib/nav.js";
  import { STEP, nearEnd } from "../lib/grow.js";
  import Icon from "../components/Icon.svelte";
  import PlayAllButton from "../components/PlayAllButton.svelte";
  import TrackList from "../components/TrackList.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import ReleaseCard from "../components/ReleaseCard.svelte";
  import ReleaseTile from "../components/ReleaseTile.svelte";
  import { fadeIn } from "../lib/motion.js";

  let items = [];
  let sent = [];
  $: tracks = wanted($dislikedArtists, sent);
  let pending = 0;
  let newCount = 0;
  let loading = true;
  let loadError = null;
  // How far the grid was mounted and which release lay open: Back finds the page
  // as it was left, tall enough for its scroll to be restored (lib/nav.js).
  const left = recallScreen();
  let shown = (left && left.releasesShown) || STEP;
  let opened = (left && left.releasesOpen) || null;
  function more() {
    shown += STEP;
    rememberScreen({ releasesShown: shown });
  }
  function toggle(id) {
    opened = opened === id ? null : id;
    rememberScreen({ releasesOpen: opened });
  }

  const KIND = { album: "Album", single: "Single", ep: "EP", compile: "Compilation", compilation: "Compilation" };

  $: shelves = buildReleaseShelves({ releases: items, tracks });
  $: cards = ["artists", "discovery"]
    .map((key) => ({
      ...shelves[key],
      title: SHELF_COPY[key].title,
    }))
    .filter((s) => s.tracks.length);
  $: releases = listReleases(wanted($dislikedArtists, items), tracks);
  $: allTracks = releases.flatMap((r) => r.tracks);
  $: freshLabel = `${newCount} nouvelle${newCount > 1 ? "s" : ""} sortie${newCount > 1 ? "s" : ""}`;

  function day(iso) {
    const when = iso ? new Date(iso + "T12:00:00") : null;
    return when && !isNaN(when) ? when.toLocaleDateString("fr-FR", { day: "numeric", month: "short" }) : "";
  }

  // The flat payload already carries each title's release: the cards need no
  // request and keep the server's order (newest release first, each release's
  // titles in its own order). A release whose titles are not read yet is a card
  // like the others, without its titles.
  function listReleases(cards, list) {
    const byId = new Map();
    const add = (r, people) => {
      const release = {
        id: r.deezer_id,
        title: r.title,
        cover: r.cover,
        kind: KIND[r.kind] || "Sortie",
        date: day(r.released),
        closeTo: r.close_to || "",
        count: r.nb_tracks || 0,
        people,
        tracks: [],
        isNew: !!r.new,
      };
      byId.set(String(r.deezer_id), release);
      return release;
    };
    for (const r of cards) if (r?.deezer_id != null) add(r, [{ ...(r.artist || {}), name: r.artist?.name || "", role: "Main" }]);
    for (const t of list) {
      const r = t.release;
      if (!r?.deezer_id) continue;
      const release = byId.get(String(r.deezer_id)) || add(r, releasePeople(t));
      release.tracks.push(t);
      if (t.new) release.isNew = true;
    }
    return [...byId.values()];
  }

  // Whose release it is: its own artist when the row names them (a link to their
  // page), the credited text otherwise.
  function releasePeople(t) {
    const a = t.artist;
    return [{ ...(a || {}), name: a?.name || t.display_artist || "", role: "Main" }];
  }

  function playGroup(g) {
    if (g.tracks.length) player.playQueue(g.tracks, 0, { kind: "album", id: g.id });
    else playEntity("album", g.id);
  }

  // The release as the cards' menu and its favourite name it.
  const albumOf = (g) => ({
    deezer_id: g.id,
    title: g.title,
    cover: g.cover,
    artist: { deezer_id: g.people[0].deezer_id, name: g.people[0].name },
  });
  function menu(e, g) {
    openMenuAt(e, buildEntityMenu("album", albumOf(g), push), e.currentTarget);
  }

  // The heart answers at once and both ways; a refusal puts it back.
  let saved = new Set();
  function paintHeart(id, on) {
    const next = new Set(saved);
    if (on) next.add(id);
    else next.delete(id);
    saved = next;
  }
  function favoriteGroup(g) {
    toggleEntityFavorite("album", g.id, !saved.has(g.id), entityMeta("album", albumOf(g)), (on) => paintHeart(g.id, on));
  }

  function take(d) {
    items = d.releases || [];
    sent = d.tracks || [];
    pending = d.pending || 0;
    // The count this visit can announce. The shared feed's own `unseen` is
    // cleared once /releases/seen has been posted, so coming back here does
    // not call the same releases new a second time.
    newCount = d.unseen || 0;
    loading = false;
  }

  function playAll() {
    if (allTracks.length) player.playQueue(allTracks, 0, { kind: "releases" });
  }

  async function load() {
    loading = !items.length && !tracks.length;
    loadError = null;
    try {
      take(await loadReleasesFeed());
    } catch (e) {
      if (!items.length && !tracks.length) loadError = e;
    } finally {
      loading = false;
    }
  }

  onMount(() => {
    const cached = readReleasesFeed();
    if (cached) {
      take(cached);
      if (releasesFeedStale()) load(); // repaint from memory, correct quietly
    } else {
      load();
    }
    // The next click on this screen is a card, i.e. the shelf route. Fetch its
    // (6.5 kB) chunk while the cards are being read, during idle, so the click
    // itself has no code to wait for — the data is already here either way.
    const warm = () => import("./ReleaseShelf.svelte").catch(() => {});
    if ("requestIdleCallback" in window) requestIdleCallback(warm, { timeout: 2500 });
    else setTimeout(warm, 1200);
  });
</script>

<div class="headline">
  <h1 class="page-title">Nouveautés</h1>
</div>

{#if loading && !items.length && !tracks.length}
  <Skeleton kind="list" />
{:else if loadError && !items.length && !tracks.length}
  <div class="failure">
    <LoadFailed
      error={loadError}
      notFound="Les nouveautés n'ont pas pu être chargées."
      on:retry={load}
    />
  </div>
{:else if !items.length && !tracks.length}
  <div class="empty">
    <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
      <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
    </svg>
    <p class="empty-title">Rien de neuf pour l'instant</p>
    <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Explorer</button>
  </div>
{:else}
  <div class="bar">
    {#if allTracks.length}
      <PlayAllButton context={{ kind: "releases" }} onPlay={playAll} label="Tout lire" suffix={` · ${allTracks.length}`} />
    {/if}
    {#if newCount}
      <span class="fresh" aria-label={freshLabel}>{freshLabel}</span>
    {/if}
  </div>

  {#if cards.length}
    <div class="shelves-wrap" in:fadeIn>
      <div class="shelves">
        {#each cards as s (s.key)}
          <ReleaseCard shelf={s} />
        {/each}
      </div>
    </div>
  {/if}

  {#if releases.length}
    <section class="all" in:fadeIn>
      <h2 class="section-title">Toutes les sorties <span class="mono count">{releases.length}</span></h2>
      {#if pending}
        <p class="muted all-hint" role="status">
          {pending} sortie{pending > 1 ? "s" : ""} en cours de lecture.
        </p>
      {/if}
      <div class="releases">
        {#each releases.slice(0, shown) as g (g.id)}
          <ReleaseTile
            release={g}
            open={opened === g.id}
            saved={saved.has(g.id)}
            onplay={() => playGroup(g)}
            ontoggle={() => toggle(g.id)}
            onfavorite={() => favoriteGroup(g)}
            onmenu={(e) => menu(e, g)}
          />
          {#if opened === g.id}
            <!-- After its card in the page, under its whole row on the screen. -->
            <section class="opened" aria-label={g.title} in:fadeIn>
              <TrackList tracks={g.tracks} numbered showAlbum={false} showCover={false} context={{ kind: "album", id: g.id }} />
            </section>
          {/if}
        {/each}
      </div>
      {#if releases.length > shown}<div use:nearEnd={more}></div>{/if}
    </section>
  {/if}
{/if}

<style>
  .headline {
    display: flex;
    flex-direction: column;
    gap: 6px;
    margin-bottom: 8px;
  }
  .headline .page-title {
    margin: 0;
  }
  .bar {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
    margin: 18px 0 20px;
  }
  .fresh {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 28px;
    padding: 0 11px;
    border-radius: 999px;
    background: var(--ac);
    color: var(--onac);
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 600;
    letter-spacing: 0.02em;
    white-space: nowrap;
  }
  .shelves-wrap {
    container-type: inline-size;
    container-name: shelves;
  }
  .shelves {
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: 10px;
  }
  @container shelves (min-width: 640px) {
    .shelves {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
  .all {
    margin-top: 34px;
  }
  .all .section-title {
    display: flex;
    align-items: baseline;
    gap: 9px;
  }
  .count {
    font-family: var(--font-mono);
    font-size: 13px;
    font-weight: 400;
    letter-spacing: 0;
    color: var(--dim);
  }
  .all-hint {
    margin: 8px 0 0;
    font-size: 13px;
    line-height: 1.45;
  }
  /* `dense`: an opened release takes a whole line of its own and the cards
     after it still fill the row it was opened from. */
  .releases {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
    grid-auto-flow: row dense;
    align-items: start;
    gap: 16px;
    margin-top: 14px;
  }
  .opened {
    grid-column: 1 / -1;
    min-width: 0;
    padding: 10px 12px;
    border: 1px solid var(--ln);
    border-radius: var(--r-card);
    background: var(--s1);
  }
  .empty {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 12px;
    text-align: center;
    padding: 56px 24px;
    border: 1px dashed var(--ln);
    border-radius: var(--r-card);
    margin-top: 20px;
  }
  .rings {
    fill: none;
    stroke: var(--dim);
    stroke-width: 2;
    opacity: 0.8;
  }
  .empty-title {
    margin: 0;
    font-family: var(--font-display);
    font-size: 22px;
    font-weight: 600;
    letter-spacing: -0.015em;
  }
  .failure {
    text-align: center;
  }
  @media (max-width: 640px) {
    .bar {
      gap: 8px;
    }
    .fresh {
      height: 26px;
      padding-inline: 9px;
    }
    .all {
      margin-top: 28px;
    }
    .releases {
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 10px;
    }
    .opened {
      padding: 4px 6px;
    }
  }
</style>
