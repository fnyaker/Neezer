<script context="module">
  import { confirmDialog } from "../lib/dialog.js";
  import { submitField } from "../lib/fieldkeys.js";
  // The bottom of a playlist asks the server for suggestions, which are the
  // library's own answer (no provider, see neezer/webui/playlistrecs.py).
  // Keeping them in module memory means coming back to a playlist paints its
  // suggestions with the playlist, with no second request; an add or a remove
  // drops the entry so the next open re-reads them.
  const recsCache = new Map(); // playlist id -> tracks
  const recsInflight = new Map(); // playlist id -> promise (one request per open)
  // A playlist whose suggestions changed while they were being fetched must
  // not have that older answer cached: the next open asks again.
  const recsStale = new Set();
  function forgetRecommendations(id) {
    const key = String(id);
    recsCache.delete(key);
    recsStale.add(key);
  }
</script>

<script>
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { onDestroy } from "svelte";
  import { derived } from "svelte/store";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import { push } from "svelte-spa-router";
  import { api } from "../lib/api.js";
  import {
    player,
    isAdmin,
    user,
    toasts,
    lastPlaylist,
    openExport,
    openGenreBulk,
    downloads,
    playlistFolders,
    playlists,
    openMoveToFolder,
    dislikedArtists,
    wanted,
    resumePlaylists,
  } from "../lib/stores.js";
  import {
    toggleEntityFavorite,
    entityHeart,
    watchEntityHeart,
    entityMeta,
    invalidatePlaylists,
    upsertPlaylistLocal,
    removePlaylistLocal,
    downloadTracks,
    setDownloadMenu,
    movePlaylistTo,
    conflictOf,
    conflictNotice,
    resyncOnce,
    probeDecision,
  } from "../lib/actions.js";
  import { flowFrom } from "../lib/flow.js";
  import { counted, duration as fmtDuration, isLocalId, span } from "../lib/format.js";
  import { carAvailable, carPin } from "../lib/car.js";
  import { SORTS, createProjector } from "../lib/tracklist.js";
  import { readSort, saveSort } from "../lib/listsort.js";
  import { heardFromServer, giveMark, marksMoved, resumePoint, takeMark } from "../lib/resume.js";
  import { reconcilePayload } from "../lib/reconcile.js";
  import { createLedger, refusalPlan } from "../lib/playlistledger.js";
  import { elsewhere } from "../lib/remote/here.js";
  import { setDownloads, setKey, setState } from "../lib/setdownload.js";
  import { grooveTint, initialsOf } from "../lib/sillon.js";
  import FactLine from "../components/FactLine.svelte";
  import Cover from "../components/Cover.svelte";
  import TrackBrowser from "../components/TrackBrowser.svelte";
  import TrackList from "../components/TrackList.svelte";
  import PlaylistTracks from "../components/PlaylistTracks.svelte";
  import AddTracksSheet from "../components/AddTracksSheet.svelte";
  import PlaylistMembersSheet from "../components/PlaylistMembersSheet.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import Icon from "../components/Icon.svelte";
  import CollectionActions from "../components/CollectionActions.svelte";
  import ListTools from "../components/ListTools.svelte";
  import { fadeIn } from "../lib/motion.js";
  import { keyed } from "../lib/keyed.js";

  export let params = {};

  let id = null;
  let data = null;
  let fav = false;
  let loading = true;
  let loadError = null; // why there is nothing to show (components/LoadFailed)

  let editing = false; // dedicated edit mode (drag handles + up/down + remove)
  let editingMeta = false; // header rename/description inputs open
  let showAdd = false; // AddTracksSheet open
  let draftTitle = "";
  let draftDesc = "";

  // View sort/search for editable playlists (like the favorites browser). A
  // non-default sort or a search shows a read-only, sorted projection; the
  // reorderable edit mode is only offered in the natural "Ordre d'origine".
  let plSort = "default";
  let plQuery = "";
  let plDir = 1;
  const PL_SORTS = SORTS;
  // Each playlist comes back in the order it was last read in (lib/listsort.js).
  // Only the person's own choice is kept, never the detour « Modifier » makes.
  const sortKeys = SORTS.map((s) => s.key);
  let beforeEdit = null; // the sorted view « Modifier » left, given back after
  function sortChosen() {
    beforeEdit = null;
    saveSort("pl:" + id, plSort, plDir);
  }
  // BEFORE what reads the sort: `load` restores this playlist's own, and a `$:`
  // that already ran in the same pass is not run again for it.
  $: if (params.id && params.id !== id) {
    id = params.id;
    load(id);
  }
  $: manualView = plSort === "default" && !plQuery.trim();
  // The same index as every other list (lib/tracklist.js).
  const projectTracks = createProjector();
  onDestroy(() => projectTracks.free());
  $: sortedTracks = projectTracks(data?.tracks || [], plSort, plDir, plQuery);

  $: editable = !!data?.playlist?.editable && CAN_KEEP;
  $: canManage = !!data?.playlist?.can_manage && CAN_KEEP;
  // The caller's own role as the server named it (`owner | editor | viewer |
  // admin | public`), and whether this is a playlist somebody ELSE is on too —
  // the only case worth a live probe: a solo list cannot move under us.
  $: role = data?.playlist?.role || null;
  $: members = data?.playlist?.members || null;
  $: memberCount = members ? members.length : 0;
  $: collaborative = !!members && memberCount > 1;
  // A sort/search can't coexist with the drag-reorder edit mode.
  $: if (!manualView && editing) editing = false;
  $: existingIds = new Set((data?.tracks || []).map((t) => trackKey(t)));

  // -- collaboration: version, conflict machine, live probe -----------------
  // Every order-sensitive mutation carries `version` (content) or
  // `members_version`; a 409 drops the queue, makes ONE GET by scope and never
  // replays. The player's own queue is never touched here.
  let ready = false;
  let readyResolve = null;
  let readyPromise = Promise.resolve();
  let epoch = 0;
  let inflight = 0;
  let stale = null; // { by, at } — the probe saw a change we have not loaded
  let gone = false; // the playlist stopped being accessible while we were on it
  let showMembers = false;

  function beginReady() {
    ready = false;
    readyPromise = new Promise((resolve) => (readyResolve = resolve));
  }
  function settleReady() {
    if (!readyResolve) {
      ready = true;
      return;
    }
    ready = true;
    const resolve = readyResolve;
    readyResolve = null;
    resolve();
  }

  // One request at a time, in the person's order; an op carries the epoch it
  // was built against, so a conflict drops what no longer applies.
  let chain = Promise.resolve();
  function enqueue(op) {
    const mine = epoch;
    const readyAt = readyPromise;
    const run = async () => {
      await readyAt;
      if (mine !== epoch) return false;
      inflight++;
      try {
        return await op();
      } finally {
        inflight--;
      }
    };
    chain = chain.then(run, run);
    return chain;
  }

  function dropQueue() {
    epoch++;
    clearTimeout(orderTimer);
    orderTimer = null;
    pendingOrder = null;
    orderQueued = 0;
  }

  // The order the SERVER is known to hold (lib/playlistledger.js). A removal
  // is sent as an index: the list on screen must never keep an operation the
  // server refused, or the next index names another title.
  const ledger = createLedger();
  function restoreConfirmed() {
    if (!data?.tracks) return;
    data.tracks = ledger.tracks();
    data = data;
  }

  function applyPayload(r, asked) {
    if (!r?.playlist) return;
    data = reconcilePayload(data, r);
    ledger.reset(data.tracks);
    heardFromServer(id, r.resume);
    fav = entityHeart("playlist", id, r.playlist.is_favorite, { asked });
    stale = null;
  }

  let freshInFlight = null;
  let freshFor = null; // a read of the playlist left behind is not this one's
  function pullFresh() {
    const plId = id;
    if (freshInFlight && freshFor === plId) return freshInFlight;
    const asked = Date.now();
    const p = api
      .playlist(plId)
      .then((r) => {
        if (plId === id) applyPayload(r, asked);
        return r;
      })
      .catch((e) => {
        if (e?.status === 404) markGone(plId);
        throw e;
      })
      .finally(() => {
        if (freshInFlight === p) freshInFlight = null;
      });
    freshInFlight = p;
    freshFor = plId;
    return p;
  }

  // Who is on it and what the caller may do, without the 4 000-track list.
  function pullMembers(announce = false) {
    const plId = id;
    return api.playlistMembers(plId).then((r) => {
      if (plId !== id || !data?.playlist) return r;
      const couldEdit = !!data.playlist.editable;
      data.playlist.members = r.members || [];
      data.playlist.members_version = r.members_version;
      data.playlist.role = r.role;
      data.playlist.admin = !!r.admin;
      data.playlist.editable = !!r.can_edit;
      data.playlist.can_manage = !!r.can_manage;
      data = data;
      if (couldEdit && !r.can_edit) {
        editing = false;
        editingMeta = false;
        if (announce)
          toasts.push("Tu n'as plus le droit de modifier cette playlist.", "error", 6000);
      }
      return r;
    });
  }

  function markGone(plId) {
    if (plId != null && String(plId) !== String(id)) return;
    removePlaylistLocal(id);
    invalidatePlaylists();
    // The access went away under an open page (not a fresh 404).
    if (!data?.playlist || gone) return;
    gone = true;
    stopProbe();
    dropQueue();
    stale = null;
    toasts.push("Cette playlist ne t'est plus accessible.", "info", 6000);
    push("/library");
  }

  function onConflict(err, plId) {
    const body = conflictOf(err);
    if (!body) return false;
    if (String(plId) !== String(id)) return false;
    dropQueue();
    stale = null;
    const scope = body.scope === "members" ? "members" : "content";
    const reload = scope === "members" ? () => pullMembers(true) : () => pullFresh();
    resyncOnce(`${id}:${scope}`, reload).catch((e) => {
      if (e?.status === 404) markGone(id);
    });
    toasts.push(conflictNotice(body), "info", 6000);
    return true;
  }

  function onForbidden(err, plId, rollback = null) {
    if (!err || err.status !== 403) return false;
    if (String(plId) !== String(id)) return false;
    dropQueue();
    editing = false;
    editingMeta = false;
    rollback?.();
    restoreConfirmed();
    resyncOnce(`${id}:members`, () => pullMembers()).catch(() => {});
    toasts.push("Tu n'as plus le droit de modifier cette playlist.", "error", 6000);
    return true;
  }

  function onNetworkError(err, plId, rollback) {
    if (!err || !(err.offline || err.status === 0)) return false;
    if (String(plId) !== String(id)) return false;
    dropQueue();
    rollback?.();
    restoreConfirmed();
    toasts.push("Hors ligne : la modification n'a pas été enregistrée.", "error", 6000);
    return true;
  }

  function failed(err, plId, message, rollback = null) {
    if (onConflict(err, plId)) return false;
    if (onForbidden(err, plId, rollback)) return false;
    if (err?.status === 404) {
      markGone(plId);
      return false;
    }
    if (onNetworkError(err, plId, rollback)) return false;
    if (String(plId) !== String(id)) return false;
    // Any other refusal (5xx, 429, a proxy's 502…): nothing says whether the
    // write happened. What was queued behind it is dropped, the list goes
    // back to the confirmed order, and ONE GET takes the truth.
    const plan = refusalPlan(err);
    dropQueue();
    rollback?.();
    if (plan.restore) restoreConfirmed();
    toasts.push(message, "error");
    if (plan.resync)
      resyncOnce(`${id}:content`, () => pullFresh()).catch((e) => {
        if (e?.status === 404) markGone(id);
      });
    return false;
  }

  // The version a queued op sends, read when it RUNS: the first edit waits for
  // the fresh copy (`readyPromise`), whose payload replaces `data.playlist` —
  // the object an op captured at the tap still holds the kept copy's version,
  // and the write met a 409 it did not cause (wire contract
  // playlists/rename-before-fresh). Only for the writes no index or order
  // depends on (a name, an append at the end). Another playlist's op keeps its own.
  function versionOf(plId, pl) {
    if (String(plId) === String(id) && data?.playlist) return data.playlist.version ?? null;
    return pl?.version ?? null;
  }

  // The next queued op must carry the version the server just returned.
  function adoptVersion(r) {
    if (!data?.playlist || !r) return;
    if (r.version != null) {
      data.playlist.version = r.version;
      data.playlist.last_edited_by = $user?.name || data.playlist.last_edited_by;
      data.playlist.last_edited_at = new Date().toISOString();
    }
    if (r.members_version != null) data.playlist.members_version = r.members_version;
    if (r.nb_tracks != null) data.playlist.nb_tracks = r.nb_tracks;
    data = data;
  }

  // Two counters (~200 B), only for a collaborative playlist and never while
  // the page is hidden.
  const PROBE_EVERY = 30000;
  const PROBE_FOCUS_AGE = 10000;
  let probeTimer = null;
  let lastProbeAt = 0;
  let probing = false;

  $: if (data?.playlist && collaborative && !gone) startProbe();
  else stopProbe();

  function startProbe() {
    if (probeTimer || typeof window === "undefined") return;
    lastProbeAt = Date.now();
    probeTimer = setTimeout(probeTick, PROBE_EVERY);
    window.addEventListener("focus", probeOnFocus);
    document.addEventListener("visibilitychange", probeOnVisibility);
  }
  function stopProbe() {
    if (probeTimer) clearTimeout(probeTimer);
    probeTimer = null;
    if (typeof window === "undefined") return;
    window.removeEventListener("focus", probeOnFocus);
    document.removeEventListener("visibilitychange", probeOnVisibility);
  }
  // Re-armed after each answer, so a focus probe is followed 30 s later.
  function scheduleProbe(delay = PROBE_EVERY) {
    if (probeTimer == null) return;
    clearTimeout(probeTimer);
    probeTimer = setTimeout(probeTick, delay);
  }
  function probeOnFocus() {
    if (!document.hidden) probe(PROBE_FOCUS_AGE);
  }
  function probeOnVisibility() {
    if (!document.hidden) probe(PROBE_FOCUS_AGE);
  }
  async function probeTick() {
    if (probeTimer == null) return;
    // Never under a save in flight or a drag about to be sent.
    if (document.hidden || inflight > 0 || pendingOrder || orderQueued) {
      scheduleProbe();
      return;
    }
    if (!(await probe(PROBE_EVERY - 1000))) scheduleProbe();
  }
  // Another device of this account changed a playlist: this one, perhaps.
  $: if ($elsewhere) probe(0, true);
  async function probe(minAge, alone = false) {
    if (gone || !(collaborative || alone) || probing || id == null || !data?.playlist) return false;
    if (Date.now() - lastProbeAt < minAge) return false;
    probing = true;
    const plId = id;
    try {
      const r = await api.playlistVersion(plId);
      lastProbeAt = Date.now();
      // An answer about the playlist we LEFT says nothing about this one.
      if (plId === id) readProbe(r);
      return true;
    } catch (e) {
      lastProbeAt = Date.now();
      if (e?.status === 404) markGone(plId);
      return true;
    } finally {
      probing = false;
      scheduleProbe();
    }
  }
  function readProbe(r) {
    const p = data?.playlist;
    if (!p || !r) return;
    const decision = probeDecision(p, r, {
      editing,
      busy: inflight > 0 || !!pendingOrder || orderQueued > 0,
    });
    if (decision.members)
      resyncOnce(`${id}:members`, () => pullMembers(true)).catch((e) => {
        if (e?.status === 404) markGone(id);
      });
    // Take the truth now, or offer the pill while the list is being edited.
    if (decision.reload) pullFresh().catch(() => {});
    else if (decision.stale) stale = { by: r.last_edited_by || "", at: r.last_edited_at || null };
  }
  function refreshStale() {
    if (!stale || inflight > 0) return;
    pullFresh().catch(() => {});
  }

  // -- recommendations at the bottom ----------------------------------------
  // Read-only suggestions from the playlist's own titles. Loaded AFTER the
  // playlist is on screen (the page never waits for them), one request per
  // playlist open, and hidden in the two modes where the list below is not the
  // playlist's own order (edit mode, search) and for a read-only/remote account.
  let recs = [];
  $: shownRecs = wanted($dislikedArtists, recs);
  let recsState = "idle"; // idle | loading | ready | failed
  let recsFor = null; // the playlist the rows belong to
  let recBusy = false; // "Tout ajouter" in flight
  let recPending = new Set(); // track keys whose own add is in flight
  $: showRecommendations = editable && !editing && !plQuery.trim();

  // Sequence guard: a delayed earlier response must not overwrite the page
  // after a quick navigation to another playlist.
  let loadSeq = 0;
  async function load(plId) {
    const mine = ++loadSeq;
    queueOrder(); // save any pending reorder of the playlist we're leaving
    beginReady();
    loading = true;
    loadError = null;
    data = null;
    gone = false;
    stale = null;
    showMembers = false;
    editing = false;
    editingMeta = false;
    showAdd = false;
    const kept = readSort("pl:" + plId, sortKeys);
    plSort = kept.sort;
    plDir = kept.dir;
    plQuery = "";
    beforeEdit = null;
    recs = [];
    recsFor = null;
    recsState = "idle";
    recPending = new Set();
    offered = false;
    shuffling = false;
    try {
      // Cached copy first, fresh one right after — a big playlist you've opened
      // before is on screen immediately instead of after a full round-trip. The
      // fresh copy is then RECONCILED into what's on screen (see reconcile.js)
      // rather than replacing it: unchanged rows keep their component and their
      // decoded cover, so the second paint adds and removes exactly what
      // changed and nothing moves under the reader.
      const asked = Date.now();
      await api.swr("/playlist/" + plId, (r, isStale) => {
        if (mine !== loadSeq) return;
        data = reconcilePayload(data, r);
        ledger.reset(data?.tracks);
        heardFromServer(plId, r.resume);
        fav = entityHeart("playlist", plId, r.playlist?.is_favorite, { asked, stale: isStale });
        loading = false;
        // The first edit waits for the fresh copy, never the cached one.
        if (!isStale) settleReady();
        // The playlist is on screen; only now does the bottom section ask.
        if (r.playlist?.editable && CAN_KEEP) loadRecommendations(plId);
      });
    } catch (e) {
      if (mine === loadSeq) {
        settleReady();
        if (!data) {
          data = null;
          loadError = e;
        }
      }
    }
    if (mine === loadSeq) {
      loading = false;
      settleReady();
    }
  }

  async function loadRecommendations(plId, { force = false } = {}) {
    const key = String(plId);
    if (force) recsCache.delete(key);
    else if (recsCache.has(key)) {
      recs = recsCache.get(key);
      recsFor = key;
      recsState = "ready";
      return;
    }
    recsStale.delete(key); // this answer will be the fresh one
    if (recsInflight.has(key)) {
      // Already on its way (a quick return to the same playlist): let its own
      // answer paint when it lands.
      if (recsFor !== key) {
        recs = [];
        recsFor = key;
        recsState = "loading";
      }
      // The request may belong to the page instance the router destroyed:
      // its answer paints THAT instance. Read the result here too.
      const settle = () => {
        if (recsFor !== key || recsState !== "loading" || recsInflight.has(key)) return;
        if (recsCache.has(key)) {
          recs = recsCache.get(key);
          recsState = "ready";
        } else loadRecommendations(key, { force: true });
      };
      recsInflight.get(key).then(() => Promise.resolve().then(settle));
      return;
    }
    if (recsFor !== key) {
      recs = [];
      recsFor = key;
    }
    recsState = "loading";
    const p = api
      .playlistRecommendations(key, 12)
      .then((r) => {
        const list = (r?.tracks || []).filter((t) => t && !existingIds.has(trackKey(t)));
        if (!recsStale.has(key)) recsCache.set(key, list);
        if (recsFor === key) {
          recs = list;
          recsState = "ready";
        }
      })
      .catch(() => {
        if (recsFor === key) {
          recsState = "failed";
        }
      })
      .finally(() => recsInflight.delete(key));
    recsInflight.set(key, p);
  }

  $: recAdds = (track) => ({
    label: "Ajouter à la playlist",
    action: () => addRecommendation(track),
    disabled: recBusy || recPending.has(trackKey(track)),
  });

  // Optimistic, like onAdded itself: the row leaves the suggestions at once
  // (the playlist below already shows the track) and comes back at its place
  // if the save failed, which onAdded reports and resyncs.
  function retryRecommendations() {
    if (id != null) loadRecommendations(id, { force: true });
  }

  async function addRecommendation(track) {
    const key = trackKey(track);
    if (recBusy || recPending.has(key) || id == null) return;
    const plId = id;
    recPending = new Set(recPending).add(key);
    const at = recs.findIndex((t) => trackKey(t) === key);
    recs = recs.filter((t) => trackKey(t) !== key);
    forgetRecommendations(plId);
    const ok = await onAdded(track);
    if (ok && plId === id) toasts.push(`« ${track.title} » ajouté à la playlist`, "info", 2400);
    if (!ok && plId === id) {
      const restored = recs.filter((t) => trackKey(t) !== key);
      restored.splice(Math.min(Math.max(at, 0), restored.length), 0, track);
      recs = restored;
    }
    const next = new Set(recPending);
    next.delete(key);
    recPending = next;
  }

  // "Tout ajouter": the visible suggestions, in their order, one request. Never
  // more than what is on screen — the list is what the person is agreeing to.
  async function addAllRecommendations() {
    if (recBusy || !shownRecs.length || id == null || !data?.playlist) return;
    const plId = id;
    const pl = data.playlist;
    const batch = shownRecs.slice();
    recBusy = true;
    data.tracks = [...data.tracks, ...batch];
    data = data;
    recs = [];
    forgetRecommendations(plId);
    const ok = await enqueue(async () => {
      try {
        const r = await api.addToPlaylist(plId, batch.map(trackRef), versionOf(plId, pl));
        if (plId === id) {
          const missing = data?.tracks ? batch.filter((t) => !data.tracks.includes(t)) : [];
          if (missing.length) data.tracks = [...data.tracks, ...missing];
          ledger.added(batch);
          adoptVersion(r);
        }
        invalidatePlaylists();
        return true;
      } catch (e) {
        return failed(e, plId, "Échec de l'ajout des suggestions");
      }
    });
    recBusy = false;
    if (ok) {
      toasts.push(
        batch.length > 1 ? `${batch.length} titres ajoutés à la playlist` : "Titre ajouté à la playlist",
        "info",
        2400,
      );
    } else if (plId === id) {
      // The failed batch may have landed partly: ask the server what is left
      // rather than trust the optimistic list.
      loadRecommendations(plId, { force: true });
    }
  }

  // -- where it was left (lib/resume.js) --------------------------------------
  const playingId = derived(player, (s) =>
    s.index >= 0 && s.context?.kind === "playlist" ? String(s.context.id) : null
  );
  $: here = $playingId === String(id);
  $: left = ($marksMoved, $resumePlaylists, !here && data?.playlist ? resumePoint(id, data.tracks) : null);
  // Its line stays for the visit once it was offered: « Depuis le début » is
  // one tap away after a resume too, and the list under it never jumps.
  let offered = false;
  $: if (left) offered = true;

  function playAll() {
    if (!data?.tracks?.length) return;
    if (left) player.playQueue(data.tracks, left.index, { kind: "playlist", id }, false, left.at);
    else player.playQueue(data.tracks, 0, { kind: "playlist", id });
  }
  function playFromTop() {
    if (data?.tracks?.length) player.playQueue(data.tracks, 0, { kind: "playlist", id }, false, 0);
  }
  $: dl = setState($setDownloads[setKey("playlist", id)], data?.tracks, $downloads);
  function downloadAll() {
    if (dl.phase !== "busy" && data?.tracks?.length) downloadTracks(data.tracks, null, { set: setKey("playlist", id) });
  }
  function shufflePlay() {
    if (data?.tracks?.length) player.shufflePlay(data.tracks, { kind: "playlist", id });
  }

  onDestroy(
    watchEntityHeart((kind, ref, on) => {
      if (kind === "playlist" && ref === String(id)) fav = on;
    })
  );
  function toggleFav() {
    const mine = id;
    return toggleEntityFavorite("playlist", id, !fav, entityMeta("playlist", data?.playlist || {}), (on) => {
      if (id === mine) fav = on;
    });
  }

  // -- editing -------------------------------------------------------------

  function openMeta() {
    draftTitle = data.playlist.title;
    draftDesc = data.playlist.description || "";
    editingMeta = true;
  }

  async function saveMeta() {
    const title = draftTitle.trim();
    if (!title || !data?.playlist) return;
    const plId = id;
    const pl = data.playlist;
    const description = draftDesc.trim();
    const previous = { title: pl.title, description: pl.description };
    editingMeta = false;
    pl.title = title;
    pl.description = description;
    data = data;
    await enqueue(async () => {
      try {
        const r = await api.editPlaylist(plId, { title, description }, versionOf(plId, pl));
        if (plId === id && data?.playlist) {
          // The fresh copy that came in meanwhile carried the old name.
          data.playlist.title = title;
          data.playlist.description = description;
          adoptVersion(r);
        }
        upsertPlaylistLocal({ id: plId, title }); // rename everywhere, at once
        invalidatePlaylists();
        return true;
      } catch (e) {
        const message =
          e?.status === 400
            ? "Nom ou description invalide (256 caractères au plus)."
            : "Échec de l'enregistrement";
        return failed(e, plId, message, () => {
          pl.title = previous.title;
          pl.description = previous.description;
          data = data;
        });
      }
    });
  }

  // -- edits: instant UI, serialized background saves -----------------------
  // Every mutation updates the page IMMEDIATELY; the matching API call is
  // pushed onto a FIFO chain (defined above), so at most one request is in
  // flight and the server applies operations in exactly the order the user made
  // them (an index-based remove racing a reorder would corrupt the playlist).
  // Each op carries the version it was built against; reorders are coalesced:
  // a burst of drags / up-down taps collapses into ONE PUT of the latest order.

  let orderTimer = null;
  let pendingOrder = null;
  let orderQueued = 0; // order saves queued and not yet run
  function reorder(newTracks) {
    if (!editable || !data?.playlist) return;
    data.tracks = newTracks;
    data = data;
    // Capture the playlist id and the payload object with the order: a quick
    // navigation swaps `data` before the debounce fires.
    pendingOrder = { plId: id, pl: data.playlist, tracks: newTracks, order: newTracks.map((t) => trackRef(t)) };
    clearTimeout(orderTimer);
    orderTimer = setTimeout(queueOrder, 400);
  }
  function queueOrder() {
    clearTimeout(orderTimer);
    orderTimer = null;
    if (!pendingOrder) return;
    // The order is taken NOW, not when the op runs: an op that read "the
    // latest order" at run time could send one made AFTER a removal queued
    // behind it, and that removal's index then named another title. The
    // 400 ms debounce is what coalesces a burst of drags.
    const { plId, pl, order, tracks: rows } = pendingOrder;
    pendingOrder = null;
    orderQueued++;
    enqueue(async () => {
      orderQueued = Math.max(0, orderQueued - 1);
      try {
        // The version of the list the order was made on (not `versionOf`): a
        // list replaced since means the server moved, and the 409 is right.
        const r = await api.reorderPlaylist(plId, order, pl?.version ?? null);
        if (plId === id) {
          ledger.reordered(rows);
          adoptVersion(r);
        }
        return true;
      } catch (e) {
        // Never replayed: the person sees the server's order and drags again.
        return failed(e, plId, "Échec du réordonnancement");
      }
    });
  }
  onDestroy(queueOrder);
  onDestroy(stopProbe);

  function toggleEditing() {
    if (!editable) return;
    if (!editing) {
      // Dragging is in the playlist's own order: go there, keep the way back.
      beforeEdit = manualView ? null : { sort: plSort, dir: plDir };
      if (beforeEdit) {
        plSort = "default";
        plDir = 1;
        plQuery = "";
      }
    } else if (beforeEdit) {
      ({ sort: plSort, dir: plDir } = beforeEdit);
      beforeEdit = null;
    }
    editing = !editing;
    // Leaving edit mode is the moment the person is done choosing an order:
    // if a co-editor moved the list meanwhile, load it now.
    if (!editing && stale) pullFresh().catch(() => {});
  }

  // The list on screen may be sorted or searched: its row names the title, the
  // stored list says where it is.
  const rowMenu = (track, at) => ({ remove: () => removeRow(track, at) });
  function removeRow(track, at) {
    const index = manualView && data?.tracks?.[at] === track ? at : (data?.tracks || []).indexOf(track);
    if (index < 0 || !editable) return;
    const plId = id;
    const pl = data.playlist;
    const next = data.tracks[index + 1] || null;
    removeAt(index);
    toasts.push(`« ${track.title} » retiré de la playlist`, "info", 6000, {
      label: "Annuler",
      run: () => putBack(plId, pl, track, next, index),
    });
  }

  // Back before the title it stood before, wherever that one is now.
  function putBack(plId, pl, track, next, index) {
    let at = index;
    if (onScreen(plId) && data?.tracks) {
      if (data.tracks.includes(track)) return; // the removal had been refused
      const found = next ? data.tracks.indexOf(next) : data.tracks.length;
      at = found < 0 ? Math.min(index, data.tracks.length) : found;
      data.tracks = [...data.tracks.slice(0, at), track, ...data.tracks.slice(at)];
      data = data;
      queueOrder();
    }
    forgetRecommendations(plId);
    enqueue(async () => {
      try {
        const r = await api.addToPlaylist(plId, [trackRef(track)], pl.version ?? null, at);
        if (plId === id) {
          ledger.added([track], at);
          adoptVersion(r);
        }
        invalidatePlaylists();
        return true;
      } catch (e) {
        return failed(e, plId, `Impossible de remettre « ${track.title} »`);
      }
    });
  }

  // « Mélanger l'ordre des titres »: the stored order, for good and for
  // everybody on the playlist. The server draws it and answers how the rows
  // moved; what is playing keeps its own queue. The list is shown in that
  // order: a sorted one would hide what was just done. « Annuler » works from
  // the next page too.
  let shuffling = false;
  function shuffleOrder(undo = null) {
    if (!undo && (!editable || !data?.playlist || shuffling)) return;
    const plId = undo?.plId ?? id;
    const pl = undo?.pl ?? data.playlist;
    const seen = onScreen(plId);
    if (seen) {
      if (!manualView) {
        plSort = "default";
        plDir = 1;
        plQuery = "";
        sortChosen();
      }
      queueOrder();
      shuffling = true;
    }
    enqueue(async () => {
      try {
        const r = await api.shufflePlaylist(plId, seen || !undo ? versionOf(plId, pl) : undo.version, undo?.seed ?? null);
        if (plId === id && data?.tracks) {
          const rows = data.tracks;
          if (r.order.length !== rows.length) await pullFresh();
          else {
            data.tracks = r.order.map((old) => rows[old]);
            ledger.reordered(data.tracks);
            adoptVersion(r);
          }
        }
        // A new order is heard from its first title; the former one from where
        // it was left.
        if (undo) giveMark(plId, undo.mark);
        else {
          const mark = takeMark(plId);
          toasts.push("Ordre des titres mélangé", "info", 6000, {
            label: "Annuler",
            run: () => shuffleOrder({ plId, pl, seed: r.undo, version: r.version, mark }),
          });
        }
        invalidatePlaylists();
        return true;
      } catch (e) {
        return failed(e, plId, "Échec du mélange");
      }
    }).finally(() => {
      if (plId === id) shuffling = false;
    });
  }

  function removeAt(index) {
    if (!editable || !data?.playlist) return;
    const plId = id;
    const pl = data.playlist;
    data.tracks = data.tracks.filter((_, i) => i !== index);
    data = data;
    forgetRecommendations(plId); // the suggestions were computed without it
    // Any pending reorder is queued FIRST: the server resolves the remove
    // index against its own order, which must match what the user saw.
    queueOrder();
    enqueue(async () => {
      try {
        // An INDEX means something only on the list it was read from: its
        // version, so a list that moved since answers 409, never the wrong row.
        const r = await api.removePlaylistIndexes(plId, [index], pl.version ?? null);
        if (plId === id) {
          ledger.removed(index);
          adoptVersion(r);
        }
        invalidatePlaylists(); // sidebar/menu track counts
        return true;
      } catch (e) {
        return failed(e, plId, "Échec de la suppression");
      }
    });
  }

  // Returns a promise of whether the save went through, so the suggestions can
  // put a row back (and only say "added" once it really is).
  function onAdded(track) {
    if (!editable || !data?.playlist) return Promise.resolve(false);
    const plId = id;
    const pl = data.playlist;
    data.tracks = [...data.tracks, track];
    data = data;
    return enqueue(async () => {
      try {
        const r = await api.addToPlaylist(plId, [trackRef(track)], versionOf(plId, pl));
        if (plId === id) {
          // A fresh copy that came in meanwhile did not have it yet.
          if (data?.tracks && !data.tracks.includes(track)) data.tracks = [...data.tracks, track];
          ledger.added([track]);
          adoptVersion(r);
        }
        invalidatePlaylists();
        forgetRecommendations(plId);
        return true;
      } catch (e) {
        return failed(e, plId, `Échec de l'ajout de « ${track.title} »`);
      }
    });
  }

  let mounted = true;
  onDestroy(() => (mounted = false));
  const onScreen = (plId) => mounted && id === plId;

  async function deletePlaylist() {
    if (!data?.playlist) return;
    // The playlist the question names, whatever page is shown once answered.
    const plId = id;
    if (!(await confirmDialog({ title: `Supprimer la playlist « ${data.playlist.title} » ?`, confirm: "Supprimer", danger: true }))) return;
    try {
      await api.deletePlaylist(plId);
      removePlaylistLocal(plId); // gone from the sidebar/library before we leave
      invalidatePlaylists();
      // Drop the "add to last playlist" shortcut if it pointed here.
      if ($lastPlaylist?.id === plId) lastPlaylist.set(null);
      toasts.push("Playlist supprimée");
      if (onScreen(plId)) push("/library");
    } catch (e) {
      if (e?.status === 404) {
        removePlaylistLocal(plId);
        invalidatePlaylists();
        if (onScreen(plId)) push("/library");
        return;
      }
      failed(e, plId, "Échec de la suppression");
    }
  }

  async function leavePlaylist() {
    if (!data?.playlist) return;
    const plId = id;
    if (!(await confirmDialog({ title: `Quitter la playlist « ${data.playlist.title} » ?`, confirm: "Quitter", danger: true }))) return;
    try {
      await api.leavePlaylist(plId);
      onLeft(plId);
    } catch (e) {
      if (e?.status === 404) {
        removePlaylistLocal(plId);
        invalidatePlaylists();
        if (onScreen(plId)) push("/library");
        return;
      }
      if (e?.status === 409) {
        toasts.push("Le propriétaire ne peut pas quitter sa playlist.", "error");
        return;
      }
      failed(e, plId, "Impossible de quitter la playlist");
    }
  }

  function onLeft(plId = id) {
    removePlaylistLocal(plId);
    invalidatePlaylists();
    toasts.push("Tu as quitté la playlist", "info", 2400);
    if (!onScreen(plId)) return;
    showMembers = false;
    push("/library");
  }

  function onMembersChanged(r) {
    if (!data?.playlist || !r || r.playlist !== id) return;
    if (r.members) data.playlist.members = r.members;
    if (r.members_version != null) data.playlist.members_version = r.members_version;
    // The sheet's own 403 path refreshes what the page may do, so a demotion
    // takes effect without a reload.
    if (r.role != null) data.playlist.role = r.role;
    if (r.admin != null) data.playlist.admin = !!r.admin;
    if (r.can_edit != null) {
      data.playlist.editable = !!r.can_edit;
      if (!r.can_edit) {
        editing = false;
        editingMeta = false;
      }
    }
    if (r.can_manage != null) data.playlist.can_manage = !!r.can_manage;
    data = data;
  }

  $: total = (data?.tracks || []).reduce((s, t) => s + (t.duration || 0), 0);
  $: myEntry = ($playlists || []).find((p) => String(p.id) === String(id)) || null;
  $: myFolder = myEntry?.folder_id
    ? ($playlistFolders || []).find((f) => String(f.id) === String(myEntry.folder_id)) || null
    : null;
  // Who is on the playlist: the owner first (the server orders it that way),
  // three faces at most, then a count.
  $: stack = (members || []).slice(0, 3);
  $: extraFaces = Math.max(0, memberCount - stack.length);
  let actions;
  $: facts = data?.playlist
    ? [
        "Playlist",
        data.playlist.owner,
        counted(data.tracks.length, "titre"),
        memberCount > 1 ? `${memberCount} collaborateurs` : null,
        span(total),
        !editable && (role === "viewer" || role === "public") ? "Lecture seule" : null,
      ]
    : [];
  $: editedBy = data?.playlist?.last_edited_by || "";
  $: editedWhen = data?.playlist?.last_edited_at ? editMoment(data.playlist.last_edited_at) : "";
  $: editedTitle = editedBy
    ? `Modifié par ${editedBy}${editedWhen ? " · " + editedWhen : ""}`
    : "";

  function editMoment(iso) {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return "";
    const time = d.toLocaleTimeString("fr-FR", { hour: "2-digit", minute: "2-digit" });
    const today = new Date();
    if (d.toDateString() === today.toDateString()) return `aujourd'hui à ${time}`;
    return `${d.toLocaleDateString("fr-FR", { day: "numeric", month: "short" })} à ${time}`;
  }

  // Everything that is not the two or three gestures a playlist is for goes
  // behind the ⋯ (DESIGN §6: deleting a playlist is not a bare icon any more).
  // The car entry only exists in an APK that carries the mode (lib/car.js),
  // and never on a remote control: those pins are this device's car, not the
  // driven player's.
  const canPinToCar = !REMOTE && carAvailable();
  function pinToCar() {
    if (!data?.playlist) return;
    // The count is already in the payload: the native tile can name it before
    // the first catalogue read (lib/car.js falls back to the two-argument
    // bridge call when the page does not know it).
    if (carPin(id, data.playlist.title, data.playlist.nb_tracks))
      toasts.push(`« ${data.playlist.title} » épinglée pour la voiture`);
    else toasts.push("Impossible d'épingler cette playlist", "error");
  }
  // The dependencies are NAMED: Svelte tracks the identifiers of the statement,
  // not what `playlistMenu()` reads — the folder entry arrives with
  // `$playlists`, after the payload on a deep link.
  $: menuItems = (myEntry, canManage, editable, ready, role, $isAdmin, data?.playlist ? playlistMenu() : []);
  function playlistMenu() {
    const items = [];
    // The whole list into the queue, what plays untouched — first in the ⋯,
    // as in Spotify's and Apple Music's playlist menu. The page holds the
    // titles: 0 request.
    if (data.tracks?.length)
      items.push(
        { label: "Lire ensuite", icon: "next", action: () => player.playNext(data.tracks) },
        { label: "Ajouter à la file", icon: "queue", action: () => player.addToQueue(data.tracks) }
      );
    // A playlist of the server: its own rows are what the Flow starts from.
    if (data.tracks?.length && isLocalId(String(data.playlist.id)))
      items.push({ label: "Lancer en Flow", icon: "radio", action: () => flowFrom(String(data.playlist.id)) });
    if (CAN_KEEP)
      items.push({
        label: "Exporter",
        icon: "archive",
        action: () => openExport("playlist", id, data.playlist.title, { canManage }),
      });
    if (CAN_KEEP && myEntry) {
      items.push({
        label: "Déplacer vers un dossier…",
        icon: "folderMove",
        action: () =>
          openMoveToFolder({
            playlist: {
              id,
              title: data.playlist.title,
              deezer_id: data.playlist.deezer_id,
              folder_id: myEntry.folder_id ?? null,
            },
          }),
      });
      if (myEntry.folder_id)
        items.push({
          label: "Retirer du dossier",
          icon: "folderMinus",
          action: () => movePlaylistTo(id, null),
        });
    }
    if (canPinToCar)
      items.push({ label: "Épingler pour la voiture", icon: "pin", action: pinToCar });
    if ($isAdmin && CAN_KEEP && data.tracks.length)
      items.push({
        label: "Donner un genre",
        icon: "tag",
        action: () => openGenreBulk({ kind: "playlist", title: data.playlist.title, cover: data.playlist.cover, tracks: data.tracks }),
      });
    if (editable && ready && data.tracks.length > 1)
      items.push({ label: "Mélanger l'ordre des titres", icon: "shuffle", action: () => shuffleOrder() });
    // Membership: every member may see who is on it; only the owner/admin gets
    // controls (the sheet hides them, and the server checks again).
    if (data.playlist.members)
      items.push({ label: "Collaborateurs", icon: "users", action: () => (showMembers = true) });
    if (canManage) {
      items.push({ label: "Renommer", icon: "edit", action: openMeta });
      items.push({ label: "Supprimer la playlist", icon: "trash", danger: true, action: deletePlaylist });
    }
    if (!REMOTE && (role === "editor" || role === "viewer"))
      items.push({ label: "Quitter la playlist", icon: "logOut", action: leavePlaylist });
    return items;
  }
</script>

{#if loading}
  <Skeleton kind="header" />
  <Skeleton kind="list" />
{:else if !data?.playlist}
  <LoadFailed error={loadError} notFound="Playlist introuvable." on:retry={() => load(id)} />
{:else}
  <div in:fadeIn>
    <header class="banner gh" data-hold on:contextmenu={(e) => actions?.bandMenu(e)}>
      <div class="art"><Cover src={data.playlist.cover} alt={data.playlist.title} kind="playlist" fallbackId={isLocalId(id) ? id : null} eager /></div>
      <div class="meta">
        {#if editingMeta}
          <input use:submitField={{ enter: saveMeta, escape: () => (editingMeta = false) }} class="title-input" bind:value={draftTitle} maxlength="256" placeholder="Nom de la playlist" aria-label="Nom de la playlist" />
          <textarea class="desc-input" bind:value={draftDesc} maxlength="256" rows="2" placeholder="Description (optionnel)"></textarea>
          <div class="meta-actions">
            <button class="btn btn-primary btn-sm" on:click={saveMeta}><Icon name="check" size={16} /> Enregistrer</button>
            <button class="btn btn-ghost btn-sm" on:click={() => (editingMeta = false)}>Annuler</button>
          </div>
        {:else}
          <FactLine {facts} />
          {#if canManage}
            <!-- The name of a list the person manages renames it (Spotify's « Modifier les
                 infos » opens on the title too); a reader gets plain text. -->
            <h1><button class="title-edit" on:click={openMeta} title="Renommer">{data.playlist.title}</button></h1>
          {:else}
            <h1>{data.playlist.title}</h1>
          {/if}
          {#if data.playlist.description}<p class="desc muted">{data.playlist.description}</p>{/if}
          {#if memberCount > 1}
            <button
              class="members-stack"
              on:click={() => (showMembers = true)}
              aria-label={`Voir les collaborateurs (${memberCount})`}
            >
              <span class="faces" aria-hidden="true">
                {#each keyed(stack, (m) => m.id || m.name) as { item: m, rowKey } (rowKey)}
                  <span class="face" style={`background-image:${grooveTint(m.name)}`}>{initialsOf(m.name)}</span>
                {/each}
                {#if extraFaces}<span class="face more mono">+{extraFaces}</span>{/if}
              </span>
            </button>
          {/if}
          {#if editedBy}
            <span class="edited mono" title={editedTitle}>
              Modifié par {editedBy}<span class="when">{editedWhen ? ` · ${editedWhen}` : ""}</span>
            </span>
          {/if}
          {#if myFolder}
            <a class="folder-link" href="#/library/playlists">Dossier · {myFolder.title}</a>
          {/if}
        {/if}
      </div>
    </header>

    <div class="acts">
      <CollectionActions
        bind:this={actions}
        play={{ context: { kind: "playlist", id }, action: playAll, label: left || (offered && here) ? "Reprendre" : "Lire" }}
        second={{ label: "Mélanger", icon: "shuffle", action: shufflePlay }}
        download={REMOTE ? null : { state: dl, action: downloadAll, menu: setDownloadMenu(dl, setKey("playlist", id), data?.tracks), name: "Télécharger la playlist", title: "Télécharger sur l'appareil (hors ligne)" }}
        heart={!editable && CAN_KEEP ? { on: fav, action: toggleFav, name: "Favori" } : null}
        extras={editable
          ? [
              { label: "Ajouter des titres", name: "Ajouter des titres", icon: "plus", action: () => (showAdd = true), disabled: !ready },
              { key: "edit", label: editing ? "Terminé" : "Modifier", icon: editing ? "check" : "edit", action: toggleEditing, disabled: !ready, active: editing },
            ]
          : []}
        items={menuItems}
        moreName="Plus d'actions : exporter, collaborateurs, renommer, supprimer"
      />
      {#if offered}
        <div class="left" in:fadeIn>
          <span class="where" class:off={!left}>
            {#if left}<span class="wt">{data.tracks[left.index].title}</span>{#if left.at}<span class="mono">{fmtDuration(left.at)}</span>{/if}{/if}
          </span>
          <button class="top" on:click={playFromTop}>Depuis le début</button>
        </div>
      {/if}
      {#if stale}
        <button class="btn btn-ghost stale" on:click={refreshStale} in:fadeIn>
          <Icon name="refresh" size={16} />
          <span>{stale.by ? `Modifiée par ${stale.by} : actualiser` : "La playlist a changé : actualiser"}</span>
        </button>
      {/if}
    </div>

    {#if role === "viewer" && !editable}
      <!-- A viewer sees the whole list and can play it; the sentence names the
           person who can change that, instead of leaving a dead screen. -->
      <p class="readnote">
        <Icon name="eye" size={15} />
        <span>Lecture seule — demande à {data.playlist.owner} de te donner l'accès en modification.</span>
      </p>
    {/if}

    {#if editable}
      <!-- Sort/search toolbar (like the favourites browser). -->
      <div class="toolbar">
        <ListTools
          bind:query={plQuery}
          bind:sort={plSort}
          bind:dir={plDir}
          sorts={PL_SORTS}
          placeholder="Rechercher dans la playlist…"
          name="Rechercher dans la playlist"
          on:order={sortChosen}
        />
      </div>
      {#if editing}
        <!-- Reorderable edit mode (drag + up/down + remove). Only in the manual
             order; the toggle goes back to it by itself. -->
        <PlaylistTracks
          tracks={data.tracks}
          context={{ kind: "playlist", id }}
          {editing}
          onreorder={reorder}
          onremove={removeAt}
        />
      {:else if plQuery.trim() && !sortedTracks.length}
        <p class="muted empty-hint">Aucun titre ne correspond à « {plQuery} ».</p>
      {:else}
        <!-- View mode: the virtualized list — smooth scrolling on huge playlists. -->
        <div class="list" class:shuffling>
          <TrackList tracks={sortedTracks} context={{ kind: "playlist", id }} numbered={true} headers menuOptions={rowMenu} />
        </div>
      {/if}
    {:else}
      <TrackBrowser tracks={data.tracks} context={{ kind: "playlist", id }} remember={"pl:" + id} />
    {/if}

    {#if showRecommendations}
      <!-- Where the playlist stops: library titles near its own, loaded after
           the list is on screen (never in its way). I6: the ANSWER fades in —
           one block, never a per-row intro (M11) — and the section itself has
           no entrance, so the two can't be superimposed (M7). -->
      <section class="recs" aria-labelledby="recs-title">
        <div class="rec-head">
          <h2 class="section-title" id="recs-title">Titres recommandés</h2>
          {#if shownRecs.length > 1}
            <button class="btn btn-ghost btn-sm" on:click={addAllRecommendations} disabled={recBusy}>
              <Icon name="plus" size={15} /> Tout ajouter
            </button>
          {/if}
        </div>

        {#if recsState === "failed"}
          <div class="rec-state">
            <span>Impossible de charger les suggestions.</span>
            <button class="btn btn-ghost btn-sm" on:click={retryRecommendations}>
              <Icon name="refresh" size={15} /> Réessayer
            </button>
          </div>
        {:else if shownRecs.length}
          <!-- Titles like any other: a tap plays, whole menu, heart, swipe.
               Their « + » adds to THIS playlist. -->
          <div in:fadeIn>
            <TrackList tracks={shownRecs} radio adds={recAdds} />
          </div>
        {:else if recsState === "loading"}
          <p class="rec-state">Recherche de suggestions…</p>
        {:else if recsState === "ready"}
          <p class="rec-state">Pas de suggestion pour l'instant</p>
        {/if}
      </section>
    {/if}
  </div>

  {#if showAdd}
    <AddTracksSheet
      {existingIds}
      onadd={onAdded}
      onclose={() => (showAdd = false)}
    />
  {/if}

  {#if showMembers && data?.playlist?.members}
    <PlaylistMembersSheet
      id={id}
      title={data.playlist.title}
      members={data.playlist.members}
      membersVersion={data.playlist.members_version}
      role={data.playlist.role}
      canManage={canManage}
      admin={!!data.playlist.admin}
      privateTracks={data.playlist.private_tracks || 0}
      me={$user?.name || ""}
      onclose={() => (showMembers = false)}
      onchange={onMembersChanged}
      ongone={markGone}
      onleave={onLeft}
    />
  {/if}
{/if}

<style>
  /* §6: playlist header — 200 px sleeve, title at 72, the facts in mono. */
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
    max-width: 62ch;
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
  .title-edit {
    all: inherit;
    display: inline;
    cursor: pointer;
    border-radius: 6px;
    transition: background-color var(--dur-fast) var(--ease-standard);
  }
  .title-edit:hover {
    background-color: color-mix(in srgb, var(--tx) 6%, transparent);
  }
  .title-edit:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 4px;
  }
  .desc {
    margin: 0;
    font-size: 14px;
    line-height: 1.45;
  }
  .folder-link {
    width: fit-content;
    font-family: var(--font-mono);
    font-size: 11px;
    letter-spacing: 0.04em;
    color: var(--ac-text);
    border-radius: 6px;
  }
  .folder-link:hover {
    text-decoration: underline;
  }
  /* The people on a playlist: three faces, then the count. It is one 44 px
     target (the whole row), because "who is on it" and "manage who is on it"
     are the same question. */
  .members-stack {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    width: fit-content;
    min-height: 44px;
    padding: 0 12px 0 4px;
    margin-left: -4px;
    border-radius: 999px;
    color: var(--dim);
  }
  .members-stack:hover {
    color: var(--tx);
    background: var(--s2);
  }
  .faces {
    display: inline-flex;
    align-items: center;
  }
  .face {
    display: grid;
    place-items: center;
    width: 22px;
    height: 22px;
    flex: none;
    border-radius: 50%;
    overflow: hidden;
    background-size: cover;
    background-position: center;
    box-shadow: 0 0 0 2px var(--s2);
    color: #f1efe8;
    font-family: var(--font-display);
    font-weight: 700;
    font-size: 10px;
    letter-spacing: -0.02em;
    line-height: 1;
    user-select: none;
  }
  /* Touching discs, not a pile: an initial must stay readable at 22 px, and a
     deep overlap cuts the middle of it out. */
  .face + .face {
    margin-left: -2px;
  }
  .face.more {
    background: var(--s1);
    border: 1px solid var(--ln);
    font-family: var(--font-mono);
    font-size: 9px;
    font-weight: 500;
    color: var(--dim);
    box-shadow: 0 0 0 2px var(--s2);
  }
  .edited {
    max-width: 100%;
    font-size: 11px;
    letter-spacing: 0.02em;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .stale {
    height: 44px;
  }
  .readnote {
    display: flex;
    align-items: flex-start;
    gap: 8px;
    margin: 0 0 14px;
    padding: 10px 12px;
    border: 1px solid var(--ln);
    border-radius: 12px;
    background: var(--s1);
    color: var(--dim);
    font-size: 13px;
    line-height: 1.45;
  }
  .readnote :global(svg) {
    flex: none;
    margin-top: 1px;
  }
  .title-input {
    font-family: var(--font-display);
    font-size: clamp(26px, 4vw, 44px);
    font-weight: 800;
    letter-spacing: -0.03em;
    background: var(--s1);
    border: 1px solid var(--ln);
    border-radius: 10px;
    color: var(--tx);
    padding: 6px 10px;
    outline: none;
    max-width: 100%;
  }
  .desc-input {
    max-width: 100%;
    background: var(--s1);
    border: 1px solid var(--ln);
    border-radius: 10px;
    color: var(--tx);
    padding: 8px 10px;
    outline: none;
    resize: vertical;
    font: inherit;
  }
  .title-input:focus,
  .desc-input:focus {
    border-color: var(--ac-text);
  }
  .meta-actions {
    display: flex;
    gap: 8px;
    margin-top: 2px;
  }
  .acts {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    margin: 0 0 16px;
  }
  .acts > :global(.actions) {
    max-width: 100%;
  }
  /* Where the playlist was left, under the button that goes back there. */
  .left {
    display: flex;
    align-items: center;
    gap: 14px;
    width: 100%;
    min-width: 0;
    margin: -4px 0 -8px;
    font-size: 14px;
    color: var(--dim);
  }
  .where {
    display: flex;
    align-items: baseline;
    gap: 8px;
    min-width: 0;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .where.off {
    display: none;
  }
  .wt {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .where .mono {
    flex: none;
    font-size: 12px;
  }
  .top {
    flex: none;
    padding: 0;
    min-height: 44px;
    font-weight: 600;
    color: var(--ac-text);
  }
  .top:hover {
    text-decoration: underline;
  }
  .list {
    transition: opacity var(--dur-base) var(--ease-standard);
  }
  .list.shuffling {
    opacity: 0.4;
  }
  .toolbar {
    margin: 6px 0 12px;
  }
  .empty-hint {
    margin-top: 18px;
  }
  /* The bottom of a playlist: a section heading with a quiet "Tout ajouter",
     then the same rows as the list above. It sits AFTER the list, so it never
     delays it and never moves it while loading. */
  .recs {
    margin: 30px 0 10px;
    padding-top: 18px;
    border-top: 1px solid var(--ln);
  }
  .rec-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 6px;
  }
  .rec-state {
    display: flex;
    align-items: center;
    gap: 10px;
    margin: 0;
    padding: 6px 8px;
    color: var(--dim);
    font-size: 14px;
  }
  @media (max-width: 640px) {
    /* The exact moment is a tooltip under a finger: the name is what fits on
       one line in a 230 px metadata column. */
    .edited .when {
      display: none;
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
    .acts > :global(.actions) {
      width: 100%;
    }
    .toolbar {
      margin: 0 0 10px;
    }
  }
</style>
