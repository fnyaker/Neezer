<script>
  import { promptDialog } from "../lib/dialog.js";
  import { filterField } from "../lib/fieldkeys.js";
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { onDestroy, onMount, tick } from "svelte";
  import { push, replace } from "svelte-spa-router";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import {
    player,
    favTracks,
    toasts,
    isAdmin,
    syncing,
    downloads,
    openExport,
    resolvedUnavailable,
    unavailableVersion,
    playlists,
    playlistFolders,
    closedSections,
    openFolderSheet,
    openMoveToFolder,
    openMenu,
  } from "../lib/stores.js";
  import {
    userPlaylists,
    loadMyFavorites,
    loadUploadUsage,
    runDeezerSync,
    upsertPlaylistLocal,
    deleteFolder,
    reorderFolders,
    reorderContainer,
    flushPlaylistFolderOrders,
    invalidatePlaylists,
    isSharedPlaylist,
    favTracksError,
    playlistsError,
  } from "../lib/actions.js";
  import { listDownloads } from "../lib/offline.js";
  import { api, failureCause } from "../lib/api.js";
  import { whenClear } from "../lib/netyield.js";
  import { rememberScreen, recallScreen } from "../lib/nav.js";
  import { animate, fadeIn, DUR, EASE_CSS } from "../lib/motion.js";
  import { bytes as fmtBytes, isLocalId } from "../lib/format.js";
  import { groupPlaylists, idsOf, moveItem } from "../lib/playlistfolders.js";
  import Card from "../components/Card.svelte";
  import Cover from "../components/Cover.svelte";
  import VirtualList from "../components/VirtualList.svelte";
  import TrackBrowser from "../components/TrackBrowser.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import Icon from "../components/Icon.svelte";
  import PlayAllButton from "../components/PlayAllButton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import UnavailableList from "../components/UnavailableList.svelte";
  import ArtistTile from "../components/ArtistTile.svelte";
  import LibraryNav from "../components/LibraryNav.svelte";
  import Podcasts from "./Podcasts.svelte";
  import History from "./History.svelte";
  import TrackList from "../components/TrackList.svelte";
  import { SORTS, createProjector } from "../lib/tracklist.js";
  import { readSort, saveSort } from "../lib/listsort.js";
  import { STEP, nearEnd } from "../lib/grow.js";

  // One library, two worlds. The old row of chips mixed music with podcasts
  // and wrapped onto three rows on a phone; now a segmented control chooses the
  // world (Musique / Podcasts), then a strip of leaves filters it. The leaf is
  // still what the URL names (#/library/artists, #/library/podcasts…), so every
  // deep link and "Tout afficher" keeps working.
  export let params = {};
  const MUSIC_TABS = [
    { id: "favorites", label: "Titres" },
    { id: "history", label: "Historique" },
    { id: "artists", label: "Artistes" },
    { id: "albums", label: "Albums" },
    { id: "playlists", label: "Playlists" },
    { id: "downloaded", label: "Téléchargés", local: true },
    { id: "local", label: "Mes fichiers" },
  ];
  const PODCAST_TABS = [{ id: "podcasts", label: "Abonnements" }];
  const ALL_TABS = [...MUSIC_TABS, ...PODCAST_TABS, { id: "gone" }];
  $: musicTabs = MUSIC_TABS.filter((c) => (!c.admin || $isAdmin) && (!c.local || !REMOTE));
  const saved = recallScreen();
  let tab = (ALL_TABS.some((c) => c.id === params.tab) && params.tab) || saved?.tab || "favorites";
  // A tab the current mode does not even mount (a remote control has no
  // downloads strip) still names its content; the panel falls back to the
  // world's own tab so it is never left unlabelled.
  $: panelLabel =
    tab === "gone" || tab === "podcasts" || musicTabs.some((t) => t.id === tab)
      ? `lib-leaf-${tab}`
      : "lib-cat-music";
  // The world is a function of the leaf, so the URL stays the single source of
  // truth and an old link needs no redirect. Musique remembers the leaf you
  // left it on: switching to Podcasts and back does not throw your filter away.
  $: category = tab === "podcasts" ? "podcasts" : "music";
  let lastMusic =
    saved?.lastMusic && ALL_TABS.some((c) => c.id === saved.lastMusic)
      ? saved.lastMusic
      : tab === "podcasts"
        ? "favorites"
        : tab;
  $: if (category === "music") lastMusic = tab;
  // The podcast grid is mounted once and then kept (hidden) across a world
  // switch: its own search box and its answers survive, and coming back costs
  // no request.
  let podcastsMounted = tab === "podcasts";
  $: if (tab === "podcasts") podcastsMounted = true;
  // A hash-only navigation (`#/library/artists` → `#/library/gone`) reuses this
  // component instead of remounting it: follow the URL when it moves, but not
  // when `choose()` itself is what moved it.
  let seenTab = params.tab;
  $: if (params.tab !== seenTab) {
    seenTab = params.tab;
    if (params.tab && ALL_TABS.some((c) => c.id === params.tab)) tab = params.tab;
  }
  function choose(id) {
    tab = id;
    replace("/library/" + id);
  }
  function chooseCategory(world) {
    if (world === category) return;
    choose(world === "podcasts" ? "podcasts" : lastMusic);
  }
  // Upload usage/cap for the current user (guests get a per-user quota; admins
  // are unlimited). Null until loaded.
  let usage = null;
  $: usagePct = usage && usage.quota ? Math.min(100, (usage.used / usage.quota) * 100) : 0;
  async function loadUsage(force = false) {
    try {
      usage = await loadUploadUsage(force);
    } catch {
      usage = null;
    }
  }
  // favTracks is a shared cache: instant on revisit, refreshed in background.
  $: favorites = $favTracks;
  // Straight off the shared store: a playlist created from the "add to
  // playlist" sheet (which opens OVER this screen, so nothing here remounts)
  // shows up in this tab the moment it exists.
  $: myPlaylists = $playlists;
  let plQuery = saved?.plQuery ?? "";
  $: rememberScreen({ tab, lastMusic, plQuery, arQuery, alQuery });
  $: shownPlaylists = filterPlaylists(myPlaylists, plQuery);
  function filterPlaylists(list, term) {
    if (!list) return null;
    const t = term.trim().toLowerCase();
    if (!t) return list;
    return list.filter((p) => (p.title || "").toLowerCase().includes(t));
  }

  const SECTIONS_STEP = 8;
  const SECTION_STEP = 12;
  let sectionLimit = SECTIONS_STEP;
  let cardLimit = SECTION_STEP;
  let organizing = false;
  let organizeContainer = "folders";
  let organizeStatus = "";

  $: folders = $playlistFolders || [];
  $: allGrouped = groupPlaylists(myPlaylists || [], folders);
  $: filteredGrouped = groupPlaylists(shownPlaylists || [], folders);
  $: sections = buildSections(filteredGrouped, !!plQuery.trim());
  $: closedKeys = new Set(($closedSections || []).map(String));
  $: organizeRows =
    organizeContainer === "folders"
      ? allGrouped.groups
      : organizeContainer === "root"
        ? allGrouped.unfiled
        : allGrouped.groups.find((g) => String(g.id) === organizeContainer)?.playlists || [];

  function buildSections(grouped, filtering) {
    // A shared, unfiled list gets its own section, imported or not; one filed
    // in a folder stays in that folder.
    const shared = [
      ...grouped.unfiled.filter(isSharedPlaylist),
      ...grouped.imported.filter(isSharedPlaylist),
    ];
    const root = grouped.unfiled.filter((p) => !isSharedPlaylist(p));
    const imported = grouped.imported.filter((p) => !isSharedPlaylist(p));
    const out = grouped.groups.map((group) => ({
      kind: "folder",
      key: "folder:" + group.id,
      title: group.title,
      rows: group.playlists,
      count: group.count,
      group,
    }));
    if (root.length)
      out.push({ kind: "root", key: "root", title: "Sans dossier", rows: root, count: root.length });
    if (shared.length)
      out.push({
        kind: "shared",
        key: "shared",
        title: "Partagées avec moi",
        rows: shared,
        count: shared.length,
      });
    if (imported.length)
      out.push({
        kind: "imported",
        key: "imported",
        title: "Depuis Deezer",
        rows: imported,
        count: imported.length,
      });
    return filtering ? out.filter((section) => section.rows.length) : out;
  }

  const playlistCount = (n) => `${n} playlist${n > 1 ? "s" : ""}`;
  const trackCount = (p) => `${p.nb_tracks ?? 0} titre${p.nb_tracks > 1 ? "s" : ""}`;
  const cardSubtitle = (p) =>
    p.role && p.role !== "owner" && p.owner ? `${p.owner} · ${trackCount(p)}` : trackCount(p);

  function toggleSection(key) {
    const id = String(key);
    closedSections.update((list) =>
      (list || []).some((x) => String(x) === id)
        ? list.filter((x) => String(x) !== id)
        : [...(list || []), id]
    );
  }

  async function newPlaylistIn(group) {
    const title = (await promptDialog({ title: "Nouvelle playlist", label: "Nom de la playlist", placeholder: "Nom de la playlist", confirm: "Créer", maxlength: 100 })) || "";
    if (!title) return;
    try {
      const r = await api.createPlaylist(title, [], group.id);
      if (r?.id) {
        upsertPlaylistLocal({
          id: String(r.id),
          title,
          deezer_id: r.deezer_id,
          nb_tracks: 0,
          folder_id: r.folder_id ?? String(group.id),
        });
        invalidatePlaylists();
        push("/playlist/" + r.id);
      }
    } catch {
      toasts.push("Impossible de créer la playlist", "error");
    }
  }

  onDestroy(flushPlaylistFolderOrders);

  function moveFolderBy(group, delta) {
    const from = folders.findIndex((f) => String(f.id) === String(group.id));
    const to = from + delta;
    if (from < 0 || to < 0 || to >= folders.length) return;
    reorderFolders(idsOf(moveItem(folders, from, to)));
  }

  function sectionMenu(e, section) {
    if (section.kind !== "folder") return;
    const group = section.group;
    const index = folders.findIndex((f) => String(f.id) === String(group.id));
    const items = [
      { label: "Nouvelle playlist ici", icon: "plus", action: () => newPlaylistIn(group) },
      { label: "Renommer le dossier", icon: "edit", action: () => openFolderSheet({ mode: "rename", folder: group }) },
    ];
    if (index > 0)
      items.push({ label: "Déplacer le dossier vers le haut", icon: "chevronUp", action: () => moveFolderBy(group, -1) });
    if (index >= 0 && index < folders.length - 1)
      items.push({ label: "Déplacer le dossier vers le bas", icon: "chevronDown", action: () => moveFolderBy(group, 1) });
    items.push(
      "divider",
      { label: "Supprimer le dossier", icon: "trash", danger: true, action: () => deleteFolder(group.id) }
    );
    openMenu(e, items);
  }

  function openOrganizer() {
    organizing = true;
    organizeContainer = "folders";
    organizeStatus = "";
  }

  async function closeOrganizer() {
    await flushPlaylistFolderOrders();
    organizing = false;
  }

  function pickContainer(id) {
    organizeContainer = id;
    organizeStatus = "";
  }

  function focusOrganizerRow(id, delta) {
    const row = document.querySelector(`[data-org-row="${id}"]`);
    if (!row) return;
    const dir = delta < 0 ? "up" : "down";
    const button = row.querySelector(`[data-move="${dir}"]`);
    if (button && !button.disabled) button.focus();
    else row.querySelector("[data-move]:not(:disabled)")?.focus();
  }

  function organizeMove(index, delta) {
    const rows = organizeRows;
    const to = index + delta;
    if (to < 0 || to >= rows.length) return;
    const row = rows[index];
    const next = moveItem(rows, index, to);
    if (organizeContainer === "folders") reorderFolders(idsOf(next));
    else reorderContainer(organizeContainer === "root" ? null : organizeContainer, idsOf(next));
    organizeStatus = `${organizeContainer === "folders" ? "Déplacé" : "Déplacée"} en position ${to + 1} sur ${rows.length}`;
    tick().then(() => focusOrganizerRow(row.id, delta));
  }

  function organizerKey(e, index) {
    if (e.key !== "ArrowUp" && e.key !== "ArrowDown") return;
    e.preventDefault();
    organizeMove(index, e.key === "ArrowUp" ? -1 : 1);
  }

  // -- artists and albums you starred -----------------------------------------
  let artists = null;
  let albums = null;
  let artistsError = null;
  let albumsError = null;
  let arQuery = saved?.arQuery ?? "";
  const AR_SORTS = [
    { id: "plays", label: "Les plus écoutés" },
    { id: "name", label: "A-Z" },
    { id: "recent", label: "Ajoutés récemment" },
  ];
  let arSort = readSort("artists", AR_SORTS.map((s) => s.id), "plays").sort;
  $: saveSort("artists", arSort);
  let artistsAsked = false;
  let albumsAsked = false;
  $: if (tab === "artists" && !artistsAsked) loadArtists();
  $: if (tab === "albums" && !albumsAsked) loadAlbums();
  async function loadArtists() {
    artistsAsked = true;
    artistsError = null;
    try {
      await api.swr("/me/artists", (d) => (artists = d.artists || []));
    } catch (e) {
      if (artists === null) artistsError = e;
    }
  }
  async function loadAlbums() {
    albumsAsked = true;
    albumsError = null;
    try {
      await api.swr("/me/albums", (d) => (albums = d.albums || []));
    } catch (e) {
      if (albums === null) albumsError = e;
    }
  }
  function retryArtists() {
    artists = null;
    loadArtists();
  }
  function retryAlbums() {
    albums = null;
    loadAlbums();
  }
  const fold = (x) => (x || "").normalize("NFD").replace(/[\u0300-\u036f]/g, "").toLowerCase();
  $: shownArtists = (() => {
    if (!artists) return [];
    const t = fold(arQuery.trim());
    const list = t ? artists.filter((a) => fold(a.name).includes(t)) : artists.slice();
    if (arSort === "name") list.sort((a, b) => fold(a.name).localeCompare(fold(b.name), "fr"));
    else if (arSort === "recent") list.sort((a, b) => (b.starred || "").localeCompare(a.starred || ""));
    return list; // "plays" is the server's own order
  })();
  // The grids mount one screenful at a time (lib/grow.js); a new filter or
  // query starts again from the top.
  let arLimit = STEP;
  let alLimit = STEP;
  // « Rechercher un album » : the artists' search on the albums kept, by title
  // or artist, on the list already in hand (no request).
  let alQuery = saved?.alQuery ?? "";
  $: shownAlbums = (() => {
    if (!albums) return [];
    const t = fold(alQuery.trim());
    return t ? albums.filter((a) => fold(a.title).includes(t) || fold(a.artist?.name).includes(t)) : albums;
  })();
  let arKey, alKey, plKey;
  $: if (arKey !== (arKey = `${tab}\0${arQuery}\0${arSort}`)) arLimit = STEP;
  $: if (alKey !== (alKey = `${tab}\0${alQuery}`)) alLimit = STEP;
  $: if (plKey !== (plKey = `${tab}\0${plQuery}`)) {
    sectionLimit = SECTIONS_STEP;
    cardLimit = SECTION_STEP;
  }
  const titles = (n) => (n ? `${n} titre${n > 1 ? "s" : ""}` : "Aucun titre gardé");

  let local = null;
  let localError = null;
  let offline = null;
  let offlineError = null;
  // Tracks the server knows can no longer be played. Loaded when the tab is
  // first opened (and refreshed when a replacement lands), not on every page
  // view — it's a rare list, and a query nobody asked for is a query wasted.
  let gone = null;
  let goneError = null;
  let goneLoaded = false;
  $: if (tab === "gone" && !goneLoaded) loadGone();
  async function loadGone() {
    goneLoaded = true;
    goneError = null;
    try {
      gone = (await api.unavailableTracks()).tracks || [];
    } catch (e) {
      // A failed request is not "no unavailable title": the list already on
      // screen stays, an empty screen says why and offers to ask again.
      if (gone === null) goneError = e;
    }
  }
  function retryGone() {
    gone = null;
    loadGone();
  }
  // Dealing with a track (replaced, deleted, playable again) drops it from the
  // list at once — the server work runs in a worker thread, so refetching here
  // would just re-read the old state and the row would flicker back.
  // Once per signal: the reload below is the server's truth, and the last
  // key must not filter it again (a replacement that failed stays listed).
  let seenResolved = null;
  $: if ($resolvedUnavailable !== seenResolved) {
    seenResolved = $resolvedUnavailable;
    if (seenResolved && gone) gone = gone.filter((t) => trackKey(t) !== seenResolved);
  }
  // …then the truth, once the server says it's done.
  let seenVersion = 0;
  $: if ($unavailableVersion !== seenVersion) {
    seenVersion = $unavailableVersion;
    if (goneLoaded) loadGone();
  }

  let fileInput;
  let uploading = false;

  // The library reads what the OPENED leaf shows, nothing else (the owner's
  // rule, docs/parity/02-library-offline.md A1): `/me/favorites` costs the
  // server two live Deezer round-trips and was read on every mount, on every
  // leaf, with `/upload/usage` beside it — on a slow mobile link, the price of
  // opening « Albums ». The favourites are the Titres leaf's (the header counts
  // them once they are known), the quota bar is « Mes fichiers »'s. The list of
  // playlists stays: it is the sidebar's store, 0 requests once filled.
  // The native app has read one leaf per open since its first library (MB8).
  onMount(() => {
    userPlaylists();
  });
  $: if (tab === "favorites") loadMyFavorites();

  // Downloaded tracks come straight from IndexedDB, so this tab works offline.
  // Refreshed whenever the downloaded set changes (add / remove / evict), but
  // COALESCED: downloading a 50-track album flips that store once per track,
  // and every flip used to re-read the entire IndexedDB meta store. The
  // sequence guard stops a slower earlier read from landing on a newer one.
  let offlineSeq = 0;
  let offlineTimer = null;
  $: $downloads, scheduleOffline();
  function scheduleOffline() {
    clearTimeout(offlineTimer);
    offlineTimer = setTimeout(loadOffline, 200);
  }
  async function loadOffline() {
    const mine = ++offlineSeq;
    try {
      const list = (await listDownloads()).map((m) => m.track).filter(Boolean);
      if (mine !== offlineSeq) return;
      offline = list;
      offlineError = null;
    } catch (e) {
      // The device's store did not open: say so instead of a skeleton forever.
      if (mine === offlineSeq && offline === null)
        offlineError = { status: 500, message: (e && e.message) || "stockage de l'appareil illisible" };
    }
  }
  function retryOffline() {
    offlineError = null;
    loadOffline();
  }
  onDestroy(() => clearTimeout(offlineTimer));

  function playOffline() {
    if (offline?.length) player.playQueue(offline, 0, { kind: "downloads" });
  }
  // « Mélanger »: the favourites' shuffle on the whole leaf, the rows in hand.
  function shuffleOffline() {
    if (offline?.length) player.shufflePlay(offline, { kind: "downloads" });
  }

  // Asked when the leaf is opened, like Artistes and Albums: the list of
  // uploads is read by this one tab, and was one request on every open of the
  // library.
  let localAsked = false;
  $: if (tab === "local" && !localAsked) loadLocal();
  // The list, THEN its quota bar (the same order as after an upload, and the
  // phone's): one leaf, one screenful of requests, never two racing.
  async function loadLocal(freshUsage = false) {
    localAsked = true;
    localError = null;
    try {
      local = (await api.myLocal()).tracks || [];
    } catch (e) {
      if (local === null) localError = e;
    }
    await loadUsage(freshUsage);
  }
  function retryLocal() {
    local = null;
    loadLocal();
  }

  // « Importer des fichiers audio »: ONE file per request, one after the
  // other, each started once the player lets go of the link (lib/netyield.js,
  // CLAUDE.md rule 1: a send of minutes is background work). All the files in
  // one multipart POST was one request of the whole selection's size: on a slow
  // mobile link it starved the playing track for minutes, a failure lost every
  // file, and a refusal said nothing of which. Per file, the button counts
  // « 2 / 5 » and a failure names its file and its cause — the phone's own
  // import (`LibraryImports.upload`). No `X-NS-Background`: the server would
  // answer a background request « busy » AFTER its bytes crossed the link
  // (`webui/__init__.py#_admit_by_priority`), and an upload is never replayed.
  let uploadDone = 0;
  let uploadTotal = 0;
  async function onFiles(e) {
    const files = [...(e.target.files || [])];
    e.target.value = ""; // allow re-selecting the same files later
    if (!files.length) return;
    uploading = true;
    uploadDone = 0;
    uploadTotal = files.length;
    let count = 0;
    let quota = false;
    const skipped = [];
    const failed = [];
    try {
      for (const file of files) {
        await whenClear();
        try {
          const r = await api.upload([file]);
          count += r.count || 0;
          quota = quota || !!r.quota_exceeded;
          if (r.skipped && r.skipped.length) skipped.push(...r.skipped);
        } catch (err) {
          failed.push(`${file.name} : ${err?.status === 413 ? err.message : failureCause(err)}`);
        }
        uploadDone++;
      }
      if (count) toasts.push(`${count} fichier(s) importé(s)`);
      if (quota)
        toasts.push("Quota d'upload atteint : certains fichiers ont été refusés.", "error");
      else if (skipped.length)
        toasts.push(`${skipped.length} ignoré(s) (format non géré)`, "error");
      for (const line of failed) toasts.push(`Échec de l'import de ${line}`, "error", 6000);
      if (count) {
        await loadLocal(true);
        choose("local");
      }
    } finally {
      uploading = false;
    }
  }

  function playFavorites() {
    if (favorites?.length) player.playQueue(favorites, 0, { kind: "favorites" });
  }
  function shuffleFavorites() {
    if (favorites?.length) player.shufflePlay(favorites, { kind: "favorites" });
  }
  // The Titres table owns its action bar AND its column headings, so it cannot
  // be the shared TrackBrowser (which brings its own toolbar). Search and sort
  // still run on the same index (lib/tracklist.js) — one pass over folded
  // bytes, so a keystroke on 4 000 favourites stays cheap.
  let fQuery = "";
  let { sort: fSort, dir: fDir } = readSort("favorites", SORTS.map((s) => s.key));
  $: saveSort("favorites", fSort, fDir);
  const projectFavorites = createProjector();
  onDestroy(() => projectFavorites.free());
  $: shownFavorites = projectFavorites(favorites || [], fSort, fDir, fQuery);
  let dlBusy = false;
  async function archiveFavorites() {
    if (dlBusy) return;
    // Server-side pre-archive is for Deezer tracks: local/uploaded files are
    // already on the disk, and YouTube keeps its own Opus.
    const ids = (favorites || []).filter((t) => !t.local && !t.podcast && t.source !== "youtube").map(trackRef);
    if (!ids.length) {
      toasts.push("Rien à archiver (fichiers déjà locaux)");
      return;
    }
    dlBusy = true;
    try {
      const r = await api.download(ids);
      toasts.push(`Téléchargement de ${r.queued} titres lancé`);
    } catch {
      toasts.push("Téléchargement impossible", "error");
    } finally {
      dlBusy = false;
    }
  }
  // Header counters: only what is already on the device (the favourites and the
  // playlists are loaded on mount); a count nobody fetched is left out rather
  // than asked for on every open of the library.
  const plural = (n, one, many) => `${n} ${n > 1 ? many : one}`;
  $: counts = [
    favorites === null ? null : plural(favorites.length, "titre", "titres"),
    artists === null ? null : plural(artists.length, "artiste", "artistes"),
    myPlaylists === null ? null : plural(myPlaylists.length, "playlist", "playlists"),
  ]
    .filter(Boolean)
    .join(" · ");
  function playLocal() {
    if (local?.length) player.playQueue(local, 0, { kind: "local" });
  }
  function shuffleLocal() {
    if (local?.length) player.shufflePlay(local, { kind: "local" });
  }

  // Manual "refresh from Deezer" (shared action), then refresh the playlists.
  async function syncDeezer() {
    if (await runDeezerSync()) userPlaylists(true);
  }

  async function newPlaylist() {
    const title = (await promptDialog({ title: "Nouvelle playlist", label: "Nom de la playlist", placeholder: "Nom de la playlist", confirm: "Créer", maxlength: 100 })) || "";
    if (!title) return;
    try {
      const r = await api.createPlaylist(title, []);
      if (r?.id) upsertPlaylistLocal({ id: String(r.id), title, deezer_id: r.deezer_id });
      userPlaylists(true);
      if (r?.id) push("/playlist/" + r.id);
    } catch {
      toasts.push("Impossible de créer la playlist", "error");
    }
  }

  // The adding actions are ONE button opening a menu (a toolbar holds
  // actions, the platforms' rule): three pills of labels crowded the title on
  // a phone and read as navigation.
  function addMenu(e) {
    const items = [];
    if (CAN_KEEP) items.push({ label: "Nouvelle playlist", icon: "plus", action: newPlaylist });
    if (CAN_KEEP)
      items.push({
        label: "Nouveau dossier",
        icon: "folderPlus",
        action: () => openFolderSheet({ mode: "create" }),
      });
    if (CAN_KEEP)
      items.push({ label: "Organiser les playlists", icon: "sliders", action: openOrganizer });
    if (CAN_BROWSE)
      items.push({ label: "Importer une playlist partagée", icon: "link", action: () => push("/import") });
    if (CAN_KEEP) items.push({ label: "Importer des fichiers audio", icon: "upload", action: () => fileInput.click() });
    if ($isAdmin && CAN_ADMIN)
      items.push({ label: "Synchroniser depuis Deezer", icon: "refresh", action: syncDeezer });
    const r = e.currentTarget.getBoundingClientRect();
    openMenu({ preventDefault() {}, stopPropagation() {}, clientX: r.right, clientY: r.bottom + 4 }, items);
  }

  // -- the panel's motion (I1/I2) ---------------------------------------------
  // A leaf is written with `replace()`, so `screenKey` does not change and the
  // page does not enter again (S1 skips it): THIS is the only motion a tab gets.
  // The identity changes on a leaf switch AND on the moment the leaf's data
  // lands (skeleton → content, I1), so one committed change plays exactly ONE
  // fade — never the panel's and the content's superimposed, which reads as a
  // drop in brightness. Svelte's local rule keeps the first paint of the page
  // still (the page enter is T1's).
  const loaded = (value) => (value === null ? "wait" : "ready");
  // The dependencies must be READ here (Svelte tracks identifiers in the
  // statement, not through a helper's closure), hence the inline chain.
  $: viewState =
    tab === "favorites"
      ? loaded(favorites)
      : tab === "artists"
        ? loaded(artists)
        : tab === "albums"
          ? loaded(albums)
          : tab === "playlists"
            ? loaded(myPlaylists)
            : tab === "downloaded"
              ? loaded(offline)
              : tab === "gone"
                ? loaded(gone)
                : tab === "local"
                  ? loaded(local)
                  : "ready";
  $: viewKey = `${tab}:${viewState}`;

  // The podcast grid is MOUNTED ONCE and kept hidden across a world switch (its
  // search survives, a return costs no request — webapp.md), so it cannot get a
  // keyed intro: its appearance is animated imperatively on the one element,
  // through `animate()` (eco → null, reduced → opacity only).
  let podcastsEl = null;
  let world = tab === "podcasts" ? "podcasts" : "music";
  $: if (podcastsEl && (tab === "podcasts" ? "podcasts" : "music") !== world) {
    world = tab === "podcasts" ? "podcasts" : "music";
    if (world === "podcasts")
      tick().then(() =>
        animate(podcastsEl, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter }),
      );
  }
</script>

<div class="head">
  <h1 class="page-title">Bibliothèque</h1>
  {#if counts}<span class="counts mono">{counts}</span>{/if}
  <span class="head-actions">
    <a class="btn btn-icon" href="#/import" aria-label="Importer une playlist partagée">
      <Icon name="link" size={18} />
    </a>
    {#if CAN_KEEP || CAN_BROWSE}
    <button class="btn btn-icon add" on:click={addMenu} disabled={uploading || $syncing} aria-label="Ajouter à la bibliothèque">
      {#if uploading || $syncing}<span class="spin" data-motion="status"><Icon name="refresh" size={20} /></span>{:else}<Icon name="plus" size={20} />{/if}
    </button>
    {#if uploading && uploadTotal > 1}
      <span class="upload-count label-mono" role="status" aria-live="polite" in:fadeIn>{uploadDone} / {uploadTotal}</span>
    {/if}
    {/if}
  </span>
  <input
    bind:this={fileInput}
    type="file"
    accept="audio/*,.flac,.opus,.m4a,.ogg,.wav,.aac,.wma"
    multiple
    on:change={onFiles}
    hidden
  />
</div>

{#if tab === "local" && usage && !usage.unlimited && usage.quota}
  <div class="quota">
    <div class="quota-bar"><span style={`transform:scaleX(${usagePct / 100})`} class:warn={usagePct > 90}></span></div>
    <span class="muted quota-txt label-mono">{fmtBytes(usage.used)} / {fmtBytes(usage.quota)} d'espace d'upload utilisé</span>
  </div>
{/if}

<LibraryNav
  {category}
  {tab}
  musicTabs={musicTabs}
  podcastTabs={PODCAST_TABS}
  goneCount={gone?.length || null}
  onpick={choose}
  oncategory={chooseCategory}
/>

{#snippet orgPlaylistRow(p, i)}
  <div class="org-row" data-org-row={p.id}>
    <span class="org-thumb">
      <Cover src={p.cover} alt="" size={36} kind="playlist" fallbackId={isLocalId(p.id) ? p.id : null} />
    </span>
    <span class="org-name">{p.title}</span>
    <span class="org-count mono">{p.nb_tracks || 0}</span>
    <span class="org-acts">
      <button
        class="org-act"
        data-move="up"
        disabled={i === 0}
        aria-label={`Monter la playlist ${p.title}`}
        on:click={() => organizeMove(i, -1)}
        on:keydown={(e) => organizerKey(e, i)}
      ><Icon name="chevronUp" size={18} /></button>
      <button
        class="org-act"
        data-move="down"
        disabled={i === organizeRows.length - 1}
        aria-label={`Descendre la playlist ${p.title}`}
        on:click={() => organizeMove(i, 1)}
        on:keydown={(e) => organizerKey(e, i)}
      ><Icon name="chevronDown" size={18} /></button>
      <button
        class="org-act"
        data-move="folder"
        aria-label={`Déplacer la playlist ${p.title} vers un dossier`}
        on:click={() => openMoveToFolder({ playlist: p })}
      ><Icon name="folderMove" size={18} /></button>
    </span>
  </div>
{/snippet}

<div id="library-view" role="tabpanel" aria-labelledby={panelLabel}>
{#key viewKey}
<div class="lib-pane" in:fadeIn>
{#if tab === "favorites"}
  {#if favorites === null && !$favTracksError}
    <Skeleton kind="list" />
  {:else if favorites === null}
    <LoadFailed error={$favTracksError} on:retry={() => loadMyFavorites(true)} />
  {:else if !favorites.length}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Rien ici pour l'instant</p>
      <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Explorer</button>
    </div>
  {:else}
    <div class="bar">
      <div class="bar-actions">
        <PlayAllButton context={{ kind: "favorites" }} onPlay={playFavorites} label="Tout lire" />
        <button class="btn btn-ghost" on:click={shuffleFavorites}><Icon name="shuffle" size={16} /> Mélanger</button>
        <button
          class="btn btn-ghost"
          on:click={() => openExport("favorites", "me", "Favoris")}
          title="Exporter : vers un service, en ZIP ou en liste"><Icon name="archive" size={16} /> Exporter</button>
      </div>
      <span class="spacer"></span>
      <label class="field search">
        <Icon name="search" size={16} />
        <input use:filterField={{ clear: true }} placeholder="Rechercher dans cette liste…" bind:value={fQuery} aria-label="Filtrer dans cette liste" />
      </label>
      <span class="selwrap">
        <select class="sortsel" bind:value={fSort} aria-label="Trier par">
          {#each SORTS as s}<option value={s.key}>{s.label}</option>{/each}
        </select>
        <Icon name="chevronDown" size={15} />
      </span>
      <button
        class="btn btn-icon"
        class:rev={fDir === -1}
        on:click={() => (fDir = -fDir)}
        aria-label="Inverser l'ordre"><Icon name="sort" size={17} /></button>
      <button
        class="btn btn-icon"
        on:click={archiveFavorites}
        disabled={dlBusy}
        aria-label="Télécharger la liste"
        title="Télécharger (archiver) toute la liste"><Icon name="download" size={17} /></button>
    </div>
    {#if fQuery.trim() && !shownFavorites.length}
      <p class="muted hint">Aucun titre ne correspond à « {fQuery} ».</p>
    {:else}
      <TrackList tracks={shownFavorites} context={{ kind: "favorites" }} numbered headers />
    {/if}
  {/if}
{:else if tab === "artists"}
  {#if artists === null && !artistsError}
    <Skeleton kind="shelf" />
  {:else if artists === null}
    <LoadFailed error={artistsError} on:retry={retryArtists} />
  {:else if !artists.length && !arQuery}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Aucun artiste suivi</p>
      <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Explorer</button>
    </div>
  {:else}
    <div class="tools">
      <label class="field search">
        <Icon name="search" size={16} />
        <input use:filterField={{ clear: true }} placeholder="Rechercher un artiste…" bind:value={arQuery} aria-label="Rechercher un artiste" />
      </label>
      <label class="sort">
        <span class="selwrap">
          <select class="sortsel" bind:value={arSort} aria-label="Trier les artistes">
            {#each AR_SORTS as o}<option value={o.id}>{o.label}</option>{/each}
          </select>
          <Icon name="chevronDown" size={15} />
        </span>
      </label>
      <span class="spacer"></span>
      <span class="count">{artists.length} artiste{artists.length > 1 ? "s" : ""}</span>
    </div>
    {#if !shownArtists.length}
      <p class="muted hint">Aucun artiste ne correspond à « {arQuery} ».</p>
    {:else}
      <div class="artist-grid">
        {#each shownArtists.slice(0, arLimit) as a (a.id)}<ArtistTile artist={a} detail={titles(a.tracks)} />{/each}
      </div>
      {#if shownArtists.length > arLimit}<div class="grow" use:nearEnd={() => (arLimit += STEP)}></div>{/if}
    {/if}
  {/if}
{:else if tab === "albums"}
  {#if albums === null && !albumsError}
    <Skeleton kind="shelf" />
  {:else if albums === null}
    <LoadFailed error={albumsError} on:retry={retryAlbums} />
  {:else if !albums.length}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Aucun album gardé</p>
      <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Parcourir les albums</button>
    </div>
  {:else}
    <div class="tools">
      <label class="field search">
        <Icon name="search" size={16} />
        <input use:filterField={{ clear: true }} placeholder="Rechercher un album…" bind:value={alQuery} aria-label="Rechercher un album" />
      </label>
      <span class="spacer"></span>
      <span class="count">{albums.length} album{albums.length > 1 ? "s" : ""}</span>
    </div>
    {#if !shownAlbums.length}
      <p class="muted hint">Aucun album ne correspond à « {alQuery} ».</p>
    {:else}
      <div class="grid">
        {#each shownAlbums.slice(0, alLimit) as a (a.id)}<Card item={a} kind="album" />{/each}
      </div>
      {#if shownAlbums.length > alLimit}<div class="grow" use:nearEnd={() => (alLimit += STEP)}></div>{/if}
    {/if}
  {/if}
{:else if tab === "playlists"}
  {#if myPlaylists === null && !$playlistsError}
    <Skeleton kind="shelf" />
  {:else if myPlaylists === null}
    <LoadFailed error={$playlistsError} on:retry={() => userPlaylists(true)} />
  {:else if !myPlaylists.length && !folders.length}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Aucune playlist</p>
      {#if CAN_KEEP}
        <button class="btn btn-primary" on:click={newPlaylist}><Icon name="plus" size={16} /> Nouvelle playlist</button>
      {:else}
        <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Explorer</button>
      {/if}
    </div>
  {:else if organizing}
    <div class="org">
      <div class="org-head">
        <h2 class="section-title">Organiser les playlists</h2>
        <button class="btn btn-primary" on:click={closeOrganizer}><Icon name="check" size={16} /> Terminer</button>
      </div>

      <div class="chip-row" role="group" aria-label="Conteneur à organiser">
        <button
          class="chip"
          class:chip-active={organizeContainer === "folders"}
          aria-pressed={organizeContainer === "folders"}
          on:click={() => pickContainer("folders")}
        >Dossiers</button>
        <button
          class="chip"
          class:chip-active={organizeContainer === "root"}
          aria-pressed={organizeContainer === "root"}
          on:click={() => pickContainer("root")}
        >Sans dossier</button>
        {#each folders as f (f.id)}
          <button
            class="chip"
            class:chip-active={String(organizeContainer) === String(f.id)}
            aria-pressed={String(organizeContainer) === String(f.id)}
            on:click={() => pickContainer(String(f.id))}
          >{f.title}</button>
        {/each}
      </div>

      <p class="org-status" role="status" aria-live="polite">{organizeStatus}</p>

      {#if organizeContainer === "folders"}
        {#if organizeRows.length}
          <ul class="org-list">
            {#each organizeRows as f, i (f.id)}
              <li class="org-row" data-org-row={f.id}>
                <span class="org-idx mono">{i + 1}</span>
                <span class="org-name">{f.title}</span>
                <span class="org-count mono">{playlistCount(f.count)}</span>
                <span class="org-acts">
                  <button
                    class="org-act"
                    data-move="up"
                    disabled={i === 0}
                    aria-label={`Monter le dossier ${f.title}`}
                    on:click={() => organizeMove(i, -1)}
                    on:keydown={(e) => organizerKey(e, i)}
                  ><Icon name="chevronUp" size={18} /></button>
                  <button
                    class="org-act"
                    data-move="down"
                    disabled={i === organizeRows.length - 1}
                    aria-label={`Descendre le dossier ${f.title}`}
                    on:click={() => organizeMove(i, 1)}
                    on:keydown={(e) => organizerKey(e, i)}
                  ><Icon name="chevronDown" size={18} /></button>
                </span>
              </li>
            {/each}
          </ul>
        {:else}
          <p class="muted hint">Aucun dossier pour l'instant.</p>
        {/if}
      {:else if organizeRows.length}
        {#if organizeRows.length > 60}
          <VirtualList
            items={organizeRows}
            estimateHeight={56}
            key={(p) => String(p.id)}
            let:item
            let:index
          >
            {@render orgPlaylistRow(item, index)}
          </VirtualList>
        {:else}
          <div class="org-list">
            {#each organizeRows as p, i (p.id)}
              {@render orgPlaylistRow(p, i)}
            {/each}
          </div>
        {/if}
      {:else}
        <p class="muted hint">Aucune playlist dans ce conteneur.</p>
      {/if}
    </div>
  {:else}
    <div class="tools">
      <label class="field search">
        <Icon name="search" size={16} />
        <input use:filterField={{ clear: true }} placeholder="Rechercher dans mes playlists…" bind:value={plQuery} aria-label="Rechercher une playlist" />
      </label>
      <span class="spacer"></span>
      <span class="count">{myPlaylists.length} playlist{myPlaylists.length > 1 ? "s" : ""}</span>
    </div>
    {#if plQuery.trim() && !shownPlaylists.length}
      <p class="muted hint">Aucune playlist ne correspond à « {plQuery} ».</p>
    {:else}
      <div class="pl-sections">
        {#each sections.slice(0, sectionLimit) as s (s.key)}
          <section class="pl-section">
            <div class="sec-head">
              <h2 class="section-title">
                <button
                  class="sec-toggle"
                  on:click={() => toggleSection(s.key)}
                  aria-expanded={!closedKeys.has(String(s.key))}
                  aria-controls={closedKeys.has(String(s.key)) ? undefined : "pl-sec-" + s.key}
                >
                  <!-- I4: one chevron, ROTATED (a swap between two glyphs is a
                       cut); the body fades in rather than walking its height —
                       a folder's card grid is taller than M10 allows. -->
                  <span class="sec-chevron" class:closed={closedKeys.has(String(s.key))} aria-hidden="true">
                    <Icon name="chevronDown" size={18} />
                  </span>
                  <span class="sec-title">{s.title}</span>
                  <span class="sec-count mono">{playlistCount(s.count)}</span>
                </button>
              </h2>
              {#if s.kind === "folder" && CAN_KEEP}
                <button
                  class="sec-menu"
                  on:click={(e) => sectionMenu(e, s)}
                  aria-label={`Actions pour le dossier ${s.title}`}
                ><Icon name="more" size={18} /></button>
              {/if}
            </div>
            {#if !closedKeys.has(String(s.key))}
              <div class="pl-sec-body" id={"pl-sec-" + s.key} in:fadeIn>
                {#if s.rows.length}
                  <div class="pl-grid">
                    {#each s.rows.slice(0, cardLimit) as p (p.id)}
                      <Card item={{ ...p, subtitle: cardSubtitle(p) }} kind="playlist" />
                    {/each}
                  </div>
                  {#if s.rows.length > cardLimit}
                    <div class="grow" use:nearEnd={() => (cardLimit += SECTION_STEP)}></div>
                  {/if}
                {:else}
                  <p class="folder-empty">Dossier vide.</p>
                {/if}
              </div>
            {/if}
          </section>
        {/each}
        {#if sections.length > sectionLimit}
          <div class="grow" use:nearEnd={() => (sectionLimit += SECTIONS_STEP)}></div>
        {/if}
      </div>
    {/if}
  {/if}
{:else if tab === "downloaded"}
  {#if offline === null && !offlineError}
    <Skeleton kind="list" />
  {:else if offline === null}
    <LoadFailed error={offlineError} notFound="Les téléchargements n'ont pas pu être lus." on:retry={retryOffline} />
  {:else if !offline.length}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Rien hors-ligne</p>
      <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Explorer</button>
    </div>
  {:else}
    <div class="bar">
      <PlayAllButton context={{ kind: "downloads" }} onPlay={playOffline} label="Tout lire" />
      <button class="btn btn-ghost" on:click={shuffleOffline}><Icon name="shuffle" size={16} /> Mélanger</button>
      <span class="count-line label-mono">{offline.length} titres · hors-ligne</span>
    </div>
    <TrackBrowser tracks={offline} context={{ kind: "downloads" }} downloadable={false} remember="downloads" />
  {/if}
{:else if tab === "gone"}
  {#if gone === null && !goneError}
    <Skeleton kind="list" />
  {:else if gone === null}
    <LoadFailed error={goneError} notFound="Les titres indisponibles n'ont pas pu être chargés." on:retry={retryGone} />
  {:else if !gone.length}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Aucun titre indisponible</p>
      <button class="btn btn-primary" on:click={() => choose("favorites")}><Icon name="play" size={15} /> Écouter mes favoris</button>
    </div>
  {:else}
    <p class="muted hint gone-hint">Remplacer vaut pour toutes tes playlists.</p>
    <UnavailableList bind:tracks={gone} />
  {/if}
{:else if tab === "local"}
  {#if local === null && !localError}
    <Skeleton kind="list" />
  {:else if local === null}
    <LoadFailed error={localError} on:retry={retryLocal} />
  {:else if !local.length}
    <div class="empty">
      <svg class="rings" viewBox="0 0 64 64" width="64" height="64" aria-hidden="true">
        <circle cx="32" cy="32" r="28" /><circle cx="32" cy="32" r="18" /><circle cx="32" cy="32" r="6" />
      </svg>
      <p class="empty-title">Aucun fichier à toi</p>
      {#if CAN_KEEP}
        <button class="btn btn-primary" on:click={() => fileInput.click()}><Icon name="upload" size={16} /> Importer des fichiers</button>
      {:else}
        <button class="btn btn-primary" on:click={() => push("/search")}><Icon name="search" size={16} /> Explorer</button>
      {/if}
    </div>
  {:else}
    <div class="bar">
      <PlayAllButton context={{ kind: "local" }} onPlay={playLocal} label="Tout lire" />
      <button class="btn btn-ghost" on:click={shuffleLocal}><Icon name="shuffle" size={16} /> Mélanger</button>
      <span class="count-line label-mono">{local.length} fichiers</span>
    </div>
    <TrackBrowser tracks={local} context={{ kind: "local" }} downloadable={false} remember="local" />
  {/if}
{:else if tab === "history"}
  <History />
{/if}
</div>
{/key}

{#if podcastsMounted}
  <div class="lib-podcasts" bind:this={podcastsEl} hidden={tab !== "podcasts"}><Podcasts embedded /></div>
{/if}
</div>

<style>
  .grow {
    height: 1px;
  }
  .head-actions {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .head {
    display: flex;
    align-items: flex-end;
    justify-content: space-between;
    gap: 12px 20px;
    flex-wrap: wrap;
  }
  .head .page-title {
    margin: 0;
  }
  .counts {
    margin-left: auto;
    padding-bottom: 4px;
    font-size: 12px;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .add {
    flex: none;
  }
  @keyframes spin {
    to {
      transform: rotate(360deg);
    }
  }
  .add .spin {
    display: grid;
    animation: spin 1s linear infinite;
  }
  .upload-count {
    color: var(--dim);
    font-size: 12px;
    font-variant-numeric: tabular-nums;
    min-width: 4ch;
  }
  .quota {
    margin-top: 14px;
  }
  .quota-bar {
    height: 6px;
    border-radius: 3px;
    background: var(--s2);
    overflow: hidden;
  }
  .quota-bar span {
    display: block;
    width: 100%;
    height: 100%;
    background: var(--ac);
    transform-origin: left center;
    /* I8: a bar is a transform, never a width (one layout per frame). */
    transition: transform var(--dur-base) linear;
  }
  .quota-bar span.warn {
    background: var(--tx);
  }
  .quota-txt {
    display: inline-block;
    margin-top: 6px;
    font-size: 11px;
  }
  /* With the File panel open the content column can be ~650 px while the
     window is still wide: wrapping is the container-aware answer (a window
     media query would miss it). */
  :global(.layout.np-open) .bar {
    flex-wrap: wrap;
    overflow: visible;
  }
  /* One action bar above a table: the primary on the left, the list's own
     tools on the right, everything on the 40 px rhythm (§6). */
  .bar,
  .tools {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
    margin: 0 0 10px;
  }
  .bar-actions {
    display: flex;
    align-items: center;
    gap: 10px;
  }
  .bar .spacer,
  .tools .spacer {
    flex: 1;
  }
  .field.search {
    width: 260px;
    flex: 0 1 260px;
    min-width: 160px;
  }
  .field.search input {
    border: 0;
    background: none;
    outline: none;
    color: var(--tx);
    font: inherit;
    width: 100%;
    min-width: 0;
    padding: 0;
  }
  .field:focus-within {
    border-color: var(--ac-text);
    color: var(--tx);
  }
  /* A native select on Linux paints its own grey widget: the theme owns the
     shape and the glyph instead (appearance:none + the chevron beside it). */
  .selwrap {
    position: relative;
    display: inline-flex;
    align-items: center;
  }
  .selwrap :global(svg) {
    position: absolute;
    right: 12px;
    color: var(--dim);
    pointer-events: none;
  }
  .sortsel {
    height: 40px;
    padding: 0 36px 0 14px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    background: var(--s1);
    color: var(--tx);
    font: inherit;
    font-size: 13px;
    outline: none;
    appearance: none;
    -webkit-appearance: none;
  }
  .sortsel:focus-visible,
  .btn:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .btn-icon.rev {
    color: var(--ac-text);
    border-color: var(--ac-text);
  }
  .count-line {
    display: inline-block;
    margin: 0 0 10px;
    font-size: 11px;
  }
  .tools .search {
    flex: 1 1 240px;
    width: auto;
  }
  .sort {
    display: inline-flex;
    align-items: center;
    gap: 8px;
  }
  .sort .label-mono {
    font-size: 11px;
  }
  .count {
    font-family: var(--font-mono);
    font-size: 11px;
    color: var(--dim);
    white-space: nowrap;
  }
  /* §6: seven artist portraits across, the fallback disc capped so the name
     stays the thing you read (ArtistTile's own tile is full width). */
  .artist-grid {
    display: grid;
    grid-template-columns: repeat(7, minmax(0, 1fr));
    gap: 8px 12px;
  }
  .artist-grid :global(.pic) {
    max-width: 104px;
    margin-inline: auto;
  }
  .pl-grid {
    display: grid;
    grid-template-columns: repeat(6, minmax(0, 1fr));
    gap: 16px;
  }
  .pl-sections {
    display: flex;
    flex-direction: column;
    gap: 22px;
  }
  .pl-section {
    display: flex;
    flex-direction: column;
    gap: 10px;
    min-width: 0;
  }
  .sec-head {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;
  }
  .sec-head h2 {
    flex: 1;
    min-width: 0;
  }
  .sec-toggle {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    min-width: 0;
    min-height: 40px;
    padding: 0 2px;
    border-radius: 10px;
    color: var(--tx);
    text-align: left;
  }
  .sec-toggle:hover {
    background: var(--s2);
  }
  .sec-title {
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .sec-chevron {
    flex: none;
    display: grid;
    place-items: center;
    transform: rotate(0deg);
    transition: transform var(--dur-base) var(--ease-standard);
  }
  .sec-chevron.closed {
    transform: rotate(-90deg);
  }
  .sec-count {
    flex: none;
    font-family: var(--font-mono);
    font-size: 11px;
    color: var(--dim);
  }
  .sec-menu {
    flex: none;
    width: 40px;
    height: 40px;
    display: grid;
    place-items: center;
    border-radius: 50%;
    color: var(--dim);
  }
  .sec-menu:hover {
    color: var(--tx);
    background: var(--s2);
  }
  .folder-empty {
    margin: 0;
    padding: 14px 16px;
    border: 1px dashed var(--ln);
    border-radius: var(--r-card);
    color: var(--dim);
    font-size: 14px;
    line-height: 1.5;
  }
  .org {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .org-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
  }
  .org-head .section-title {
    margin: 0;
  }
  .chip-row {
    display: flex;
    gap: 8px;
    overflow-x: auto;
    padding: 2px 2px 6px;
    scrollbar-width: none;
    -webkit-overflow-scrolling: touch;
    mask-image: linear-gradient(to right, #000 calc(100% - 20px), transparent);
    -webkit-mask-image: linear-gradient(to right, #000 calc(100% - 20px), transparent);
  }
  .chip-row::-webkit-scrollbar {
    display: none;
  }
  .chip-row .chip {
    height: 44px;
  }
  .org-status {
    margin: 0;
    min-height: 18px;
    font-size: 13px;
    color: var(--dim);
  }
  .org-list {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .org-row {
    display: flex;
    align-items: center;
    gap: 12px;
    height: 56px;
    padding: 6px 8px;
    border-radius: 10px;
    min-width: 0;
    content-visibility: auto;
    contain-intrinsic-size: auto 56px;
  }
  .org-row:hover {
    background: var(--s2);
  }
  .org-row:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .org-idx {
    flex: none;
    width: 22px;
    text-align: right;
    font-size: 11px;
    color: var(--dim);
  }
  .org-thumb {
    flex: none;
    width: 36px;
    height: 36px;
  }
  .org-name {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 14px;
  }
  .org-count {
    flex: none;
    font-size: 11px;
    color: var(--dim);
  }
  .org-acts {
    flex: none;
    display: flex;
    align-items: center;
    gap: 2px;
  }
  .org-act {
    width: 44px;
    height: 44px;
    display: grid;
    place-items: center;
    border-radius: 10px;
    color: var(--tx);
  }
  .org-act:hover:not(:disabled) {
    background: var(--s2);
  }
  .org-act:disabled {
    opacity: 0.3;
    cursor: default;
  }
  /* An empty tab is a place with an action, not a grey sentence: rings (the
     record), what happened, what to do now. */
  .empty {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 12px;
    text-align: center;
    padding: 56px 24px;
    border: 1px dashed var(--ln);
    border-radius: var(--r-card);
    margin-top: 4px;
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
  .empty .btn {
    margin-top: 4px;
  }
  .hint {
    margin-top: 20px;
  }
  .gone-hint {
    margin-bottom: 14px;
  }
  @media (max-width: 1200px) {
    .artist-grid {
      grid-template-columns: repeat(6, minmax(0, 1fr));
    }
    .pl-grid {
      grid-template-columns: repeat(5, minmax(0, 1fr));
    }
  }
  @media (max-width: 1000px) {
    .artist-grid {
      grid-template-columns: repeat(5, minmax(0, 1fr));
    }
    .pl-grid {
      grid-template-columns: repeat(4, minmax(0, 1fr));
    }
  }
  @media (max-width: 820px) {
    .artist-grid {
      grid-template-columns: repeat(4, minmax(0, 1fr));
    }
    .pl-grid {
      grid-template-columns: repeat(3, minmax(0, 1fr));
    }
  }
  /* Tablets and narrow desktop windows: the sidebar leaves ~500 px, where the
     title, the three counts and the + no longer share one line — the counts
     take their own line instead of pushing the button onto a third. */
  @media (max-width: 1024px) {
    .head {
      display: grid;
      grid-template-columns: minmax(0, 1fr) auto;
      align-items: center;
      gap: 4px 12px;
    }
    .head .page-title {
      grid-column: 1;
      grid-row: 1;
    }
    .add {
      grid-column: 2;
      grid-row: 1;
      margin-left: 0;
    }
    .counts {
      grid-column: 1 / -1;
      grid-row: 2;
      margin-left: 0;
      padding: 0;
      font-size: 11px;
    }
    /* The three actions wrap rather than scrolling the last one out of
       reach; the filter and the sort share the next row. */
    .bar-actions {
      width: 100%;
      gap: 6px;
      flex-wrap: wrap;
      overflow: visible;
      padding-bottom: 2px;
    }
    .field.search,
    .tools .search {
      flex: 1 1 200px;
      width: auto;
      max-width: none;
      min-width: 150px;
    }
    .selwrap {
      flex: 0 0 auto;
    }
  }
  @media (max-width: 640px) {
    .head {
      align-items: flex-start;
    }
    /* The counters are a sentence, not a label: on a phone a big library
       wraps them under the title instead of clipping them to "4000 titres · 3…"
       (the ellipsis was the old one-line rule). */
    .counts {
      white-space: normal;
      overflow: visible;
      line-height: 1.4;
    }
    .bar .spacer,
    .tools .spacer {
      display: none;
    }
    /* A phone cannot stack five rows of controls above the list: the three
       actions wrap (never a clipped "Exporter"), the filter takes the next
       row, and the sort shares the last with its two icons. */
    .bar,
    .tools {
      gap: 8px;
    }
    .bar-actions {
      width: 100%;
      gap: 6px;
      flex-wrap: wrap;
      overflow: visible;
      padding-bottom: 2px;
    }
    .field.search,
    .tools .search {
      flex: 1 1 100%;
      width: auto;
      max-width: none;
    }
    .selwrap {
      flex: 1 1 auto;
      min-width: 0;
    }
    .selwrap .sortsel {
      width: 100%;
      min-width: 0;
    }
    .artist-grid {
      grid-template-columns: repeat(3, minmax(0, 1fr));
      gap: 4px;
    }
    .artist-grid :global(.pic) {
      max-width: 88px;
    }
    .pl-grid {
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 12px;
    }
    .sec-toggle {
      min-height: 44px;
    }
    .sec-menu {
      width: 44px;
      height: 44px;
    }
    .chip-row .chip {
      height: 44px;
    }
    .org-idx {
      display: none;
    }
    .org-row {
      gap: 10px;
      padding: 6px 2px;
    }
    .empty {
      padding: 40px 18px;
    }
    .empty-title {
      font-size: 20px;
    }
  }
  /* M14: a rotation is a movement, not a fade — reduced motion places the
     chevron in its new orientation at once. */
  @media (prefers-reduced-motion: reduce) {
    .sec-chevron {
      transition: none;
    }
  }
</style>
