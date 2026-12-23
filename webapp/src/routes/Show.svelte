<script>
  import { confirmDialog } from "../lib/dialog.js";
  import { trackKey } from "../lib/trackkey.js";
  import { push } from "svelte-spa-router";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, CAN_BROWSE } from "../lib/remote/mode.js";
  import { api, failureCause } from "../lib/api.js";
  import { online } from "../lib/net.js";
  import { get } from "svelte/store";
  import { player, currentId, playing, isAdmin, toasts, seekTo, openExport, openTranscriptExport, immersiveOpen, downloads } from "../lib/stores.js";
  import { podcastProgress, setResumePoint, whereToStart } from "../lib/podcastProgress.js";
  import FactLine from "../components/FactLine.svelte";
  import CollectionActions from "../components/CollectionActions.svelte";
  import ShowSettings from "../components/ShowSettings.svelte";
  import { episodeMarkers, loadShowMarkers, removeMarker } from "../lib/markers.js";
  import { chaptersByEpisode, loadChapters, chapterAt, chapterCountLabel } from "../lib/chapters.js";
  import { buildTrackMenu, removeTracks } from "../lib/actions.js";
  import { openMenuAt, keepNativeMenu, menuKey } from "../lib/trackmenu.js";
  import { downloadTrack } from "../lib/offline.js";
  import { isMobile } from "../lib/viewport.js";
  import { counted, duration as fmtDuration } from "../lib/format.js";
  import { cancelSet, endSet, isCancelled, publishSet, setDownloads, setKey, setMenu, setState } from "../lib/setdownload.js";
  import { onMount, onDestroy, tick } from "svelte";
  import { animate, fadeIn, DUR, EASE_CSS } from "../lib/motion.js";
  import {
    batchOptions,
    isActiveStatus,
    loadTranscribeSettings,
    requestEpisodePanel,
    transcribeSettings,
    transcriptNote,
    withRateLimitRetry,
  } from "../lib/transcript.js";
  import { mergeShowPoll, showEpisodeCount } from "../lib/showmerge.js";
  import Cover from "../components/Cover.svelte";
  import GradientHeader from "../components/GradientHeader.svelte";
  import Skeleton from "../components/Skeleton.svelte";
  import Icon from "../components/Icon.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import ChapterList from "../components/ChapterList.svelte";
  import ChapterSheet from "../components/ChapterSheet.svelte";
  import TranscriptHits from "../components/TranscriptHits.svelte";
  import { keyed } from "../lib/keyed.js";

  export let params = {};

  let id = null;
  let data = null;
  let loading = true;
  let loadError = null;
  let expanded = new Set();
  let chapterOpen = new Set();
  let chapterPos = {};
  let chapterCap = {};
  let sheet = null;
  let settingsOpen = false;
  let backlogMode = "all";
  let batchCount = 5;
  let batchBusy = false;
  let transcribeBusy = {};
  let searching = false;
  let searchQ = "";
  let searchTimer = null;
  let searchSeq = 0;
  let searchHits = [];
  let searchTotal = 0;
  let searchScope = null;
  let searchFor = "";
  let searchAttempt = "";
  let searchLoading = false;
  let searchError = null;
  let searchRetryLeft = 0;
  let searchRetryTimer = null;
  let seenNote = 0;
  let nextEpisodes = null;
  let loadingEpisodes = false;

  $: if (params.id && params.id !== id) {
    id = params.id;
    load(id);
  }

  onMount(() => {
    if ($isAdmin && CAN_ADMIN) loadTranscribeSettings();
  });

  let loadSeq = 0;
  async function load(pid) {
    const mine = ++loadSeq;
    archiving = false; // another show: its own count, not this one's
    autoBusy = false; // and its own switch
    clearTimeout(pollTimer);
    pollTimer = null;
    backlogMode = "all";
    batchBusy = false;
    transcribeBusy = {};
    searchQ = "";
    resetSearchState();
    loading = true;
    data = null;
    loadError = null;
    chapterOpen = new Set();
    chapterPos = {};
    chapterCap = {};
    sheet = null;
    settingsOpen = false;
    nextEpisodes = null;
    loadingEpisodes = false;
    try {
      const r = await api.podcast(pid);
      if (mine === loadSeq) {
        data = r;
        nextEpisodes = r.next || null;
        // By the ROW's id: the page also opens by Deezer's id, which the
        // markers route (like every route but this GET) does not take.
        loadShowMarkers(r.id || pid); // fail-soft, fills the markers store as it lands
        if (hasActiveTranscript(r)) watchTranscript();
      }
    } catch (e) {
      if (mine === loadSeq) {
        data = null;
        loadError = e;
      }
    }
    if (mine === loadSeq) loading = false;
  }

  async function loadMoreEpisodes() {
    if (!nextEpisodes || loadingEpisodes || !data) return;
    // A page asked for one show must not land in another (Back between two
    // shows keeps this component): the answer is dropped when a load ran since.
    const mine = loadSeq;
    loadingEpisodes = true;
    try {
      const r = await api.podcast(data.id, { cursor: nextEpisodes, limit: 50 });
      if (mine !== loadSeq) return;
      data = {
        ...data,
        ...r,
        episodes: [...(data?.episodes || []), ...(r.episodes || [])],
      };
      nextEpisodes = r.next || null;
    } catch {
      if (mine === loadSeq) toasts.push("Les épisodes suivants n'ont pas pu être chargés.", "error");
    } finally {
      if (mine === loadSeq) loadingEpisodes = false;
    }
  }

  function hasActiveTranscript(show) {
    return (show?.episodes || []).some(
      (ep) => ep.transcript && isActiveStatus(ep.transcript.status),
    );
  }

  function setEpisodeTranscript(episodeId, transcript) {
    if (!data) return;
    data = {
      ...data,
      episodes: (data.episodes || []).map((ep) =>
        String(ep.id) === String(episodeId) ? { ...ep, transcript: transcript || null } : ep,
      ),
    };
  }

  function transcribeError(error) {
    const code = (error && error.body && error.body.code) || (error && error.code) || "";
    const why = error && error.body && error.body.reason;
    if (why) return reasonText(why);
    if (code === "too_long") return "L'épisode dépasse la durée maximale de transcription.";
    if (code === "not_archived") return "L'épisode doit d'abord être archivé sur le serveur.";
    if (code === "no_duration") return "La durée de l'épisode est inconnue ; impossible de la borner.";
    if (code === "queue_full") return "La file de transcription est pleine.";
    if (code === "already_running") return "Cet épisode est déjà en cours de transcription.";
    if (code === "no_worker") {
      return "Aucun ordinateur n'est enrôlé pour transcrire, et le serveur n'a pas de moteur.";
    }
    return (error && error.body && error.body.error) || (error && error.message) || "La transcription n'a pas pu démarrer.";
  }

  function openSettings() {
    push("/settings/server");
  }

  async function toggleShowTranscribe() {
    if (!data || batchBusy || !transcribe) return;
    const on = !data.auto_transcribe;
    const show = data.id;
    // The answer may land on another show (Back between two of them keeps this
    // component): it is written on the one it was asked for, and only the field
    // it is about goes back.
    const here = () => data?.id === show;
    const putBack = () => {
      if (here()) data = { ...data, auto_transcribe: !on };
    };
    data = { ...data, auto_transcribe: on };
    batchBusy = true;
    try {
      const payload = on
        ? { auto: true, backlog: backlogMode, language: data.transcribe_language || "auto" }
        : { auto: false };
      const r = await withRateLimitRetry(() => api.setShowTranscribe(show, payload), {
        onWait: (seconds) => {
          putBack();
          toasts.push(`Trop de demandes. Nouvelle tentative dans ${seconds} s.`);
        },
      });
      if (data?.id === r.id) {
        data = {
          ...data,
          auto_transcribe: r.auto_transcribe,
          transcribe_language: r.transcribe_language,
        };
      }
      if (r.backlog && here()) backlogMode = r.backlog;
      if (on) {
        const skipped = r.skipped && typeof r.skipped === "object"
          ? Object.values(r.skipped).reduce((a, b) => a + (Number(b) || 0), 0)
          : Number(r.skipped) || 0;
        if (r.queued) toasts.push(`${r.queued} épisode${r.queued > 1 ? "s" : ""} en file de transcription.`);
        else if (skipped) toasts.push(`${skipped} épisode${skipped > 1 ? "s" : ""} ignoré${skipped > 1 ? "s" : ""} (trop longs ou hors budget).`, "error");
        else toasts.push("Aucun épisode à transcrire pour le moment.");
        if (here()) watchTranscript();
      }
    } catch (error) {
      putBack();
      toasts.push(transcribeError(error), "error");
    } finally {
      if (here()) batchBusy = false;
    }
  }

  async function setShowLanguage(value) {
    if (!data) return;
    const show = data.id;
    const previous = data.transcribe_language || "auto";
    data = { ...data, transcribe_language: value };
    try {
      const r = await api.setShowTranscribe(show, { language: value });
      if (data?.id === r.id) data = { ...data, transcribe_language: r.transcribe_language };
    } catch (error) {
      if (data?.id === show) data = { ...data, transcribe_language: previous };
      toasts.push(transcribeError(error), "error");
    }
  }

  async function startOne(ep) {
    if (!transcribeAvailable || transcribeBusy[ep.id]) return;
    const previous = ep.transcript || null;
    setEpisodeTranscript(ep.id, { status: "queued", progress: 0 });
    transcribeBusy = { ...transcribeBusy, [ep.id]: true };
    try {
      await withRateLimitRetry(() => api.startEpisodeTranscript(ep.id, {}), {
        onWait: (seconds) => {
          setEpisodeTranscript(ep.id, previous);
          toasts.push(`Trop de demandes. Nouvelle tentative dans ${seconds} s.`);
        },
      });
      toasts.push("Épisode en file de transcription.");
      watchTranscript();
    } catch (error) {
      setEpisodeTranscript(ep.id, previous);
      toasts.push(transcribeError(error), "error");
    } finally {
      const next = { ...transcribeBusy };
      delete next[ep.id];
      transcribeBusy = next;
    }
  }

  async function startBatch() {
    if (!transcribeAvailable || batchBusy || !data) return;
    const wanted = eligible.slice(0, batchCount);
    if (!wanted.length) return;
    const show = data.id;
    batchBusy = true;
    const previous = new Map(wanted.map((ep) => [ep.id, ep.transcript || null]));
    for (const ep of wanted) setEpisodeTranscript(ep.id, { status: "queued", progress: 0 });
    let accepted = 0;
    let skipped = 0;
    let cause = null;
    try {
      for (let index = 0; index < wanted.length; index++) {
        const ep = wanted[index];
        try {
          await withRateLimitRetry(() => api.startEpisodeTranscript(ep.id, {}), {
            onWait: (seconds) => {
              toasts.push(`Trop de demandes. Nouvelle tentative dans ${seconds} s.`);
            },
          });
          accepted++;
        } catch (error) {
          const code = error?.body?.code || error?.code || "";
          setEpisodeTranscript(ep.id, previous.get(ep.id));
          if (code === "already_running") {
            accepted++;
            setEpisodeTranscript(ep.id, { status: "queued", progress: 0 });
          } else {
            skipped++;
            cause = cause || transcribeError(error);
            if (code === "queue_full" || error?.status === 429) {
              for (const rest of wanted.slice(index + 1)) {
                setEpisodeTranscript(rest.id, previous.get(rest.id));
              }
              break;
            }
          }
        }
      }
      if (accepted) toasts.push(`${accepted} épisode${accepted > 1 ? "s" : ""} en file de transcription.`);
      if (skipped) toasts.push(`${skipped} ignoré${skipped > 1 ? "s" : ""}${cause ? ` : ${cause}` : ""}`, "error");
      if (!accepted && !skipped) toasts.push("Aucun épisode à transcrire.");
      if (accepted && data?.id === show) watchTranscript();
    } finally {
      if (data?.id === show) batchBusy = false;
    }
  }

  async function stopTranscript(ep) {
    try {
      await api.stopEpisodeTranscript(ep.id);
      setEpisodeTranscript(ep.id, { ...(ep.transcript || {}), status: "stopped" });
      toasts.push("Transcription arrêtée.");
    } catch (error) {
      toasts.push(transcribeError(error), "error");
    }
  }

  async function openTranscript(ep, at = null) {
    const index = episodes.findIndex((item) => String(item.id) === String(ep.id));
    const start = at == null ? ($currentId === trackKey(ep) ? get(player).currentTime : ($podcastProgress[trackKey(ep)]?.t || 0)) : at;
    if ($currentId === trackKey(ep)) {
      if (at != null) {
        player.setProgress(at, ep.duration || 0);
        seekTo.set(at);
        player.play();
      }
    } else if (index >= 0) {
      playAt(index, ep, start);
    }
    requestEpisodePanel(ep.id, "transcript", start);
    immersiveOpen.set(true);
  }

  function pickTranscriptHit(hit) {
    const ep = episodes.find((item) => String(item.id) === String(hit.episode_id));
    if (!ep) return;
    const index = episodes.findIndex((item) => String(item.id) === String(ep.id));
    playAt(index, ep, hit.start);
    requestEpisodePanel(ep.id, "transcript", hit.start);
    immersiveOpen.set(true);
  }

  function resetSearchState() {
    clearTimeout(searchTimer);
    clearInterval(searchRetryTimer);
    searchRetryTimer = null;
    searchSeq++;
    searching = false;
    searchHits = [];
    searchTotal = 0;
    searchScope = null;
    searchFor = "";
    searchAttempt = "";
    searchLoading = false;
    searchError = null;
    searchRetryLeft = 0;
  }

  function clearShowSearch() {
    searchQ = "";
    resetSearchState();
  }

  function onSearchInput() {
    const term = searchQ.trim();
    if (term.length < 2) {
      resetSearchState();
      return;
    }
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => runShowSearch(term), 300);
  }

  function onSearchKey(event) {
    if (event.key === "Enter") {
      event.preventDefault();
      clearTimeout(searchTimer);
      runShowSearch(searchQ.trim(), true);
      event.currentTarget.blur();
    }
  }

  function startSearchRetry(seconds) {
    clearInterval(searchRetryTimer);
    searchRetryLeft = Math.max(1, Math.ceil(Number(seconds) || 0));
    searchRetryTimer = setInterval(() => {
      searchRetryLeft = Math.max(0, searchRetryLeft - 1);
      if (searchRetryLeft === 0) {
        clearInterval(searchRetryTimer);
        searchRetryTimer = null;
      }
    }, 1000);
  }

  async function runShowSearch(term, force = false) {
    if (!term || term.length < 2) {
      resetSearchState();
      return;
    }
    if (!force && (term === searchFor || (term === searchAttempt && searchLoading))) return;
    if (searchRetryLeft > 0) return;
    const mine = ++searchSeq;
    searchAttempt = term;
    searchLoading = true;
    searchError = null;
    searching = true;
    if (!$online) {
      searchError = { offline: true };
      searchLoading = false;
      searching = false;
      return;
    }
    try {
      const payload = await api.showTranscriptSearch(data?.id || id, term, 50);
      if (mine !== searchSeq) return;
      searchHits = payload.hits || [];
      searchTotal = Number(payload.total) || searchHits.length;
      searchScope = payload.scope || null;
      searchFor = term;
    } catch (error) {
      if (mine !== searchSeq) return;
      searchHits = [];
      searchTotal = 0;
      searchScope = null;
      searchFor = term;
      searching = false;
      if (error?.status === 0 || !$online) searchError = { offline: true };
      else {
        searchError = error;
        const retry = Number(error?.retryIn || error?.body?.retry_in || 0);
        if (error?.status === 429 && retry > 0) startSearchRetry(retry);
      }
    } finally {
      if (mine === searchSeq) searchLoading = false;
    }
  }

  $: if ($transcriptNote && $transcriptNote.seq !== seenNote) {
    seenNote = $transcriptNote.seq;
    if (data && $transcriptNote.episodeId) {
      setEpisodeTranscript($transcriptNote.episodeId, $transcriptNote.transcript);
      if ($transcriptNote.transcript && isActiveStatus($transcriptNote.transcript.status)) {
        watchTranscript();
      }
    }
  }

  $: episodes = data?.episodes || [];

  $: archivedEpisodes = episodes.filter((ep) => ep.archived);
  $: readyCount = episodes.filter((ep) => ep.transcript?.status === "ready").length;
  $: eligible = episodes.filter(
    (ep) =>
      ep.archived &&
      (!ep.transcript ||
        ep.transcript.status === "none" ||
        ep.transcript.status === "error" ||
        ep.transcript.status === "stopped"),
  );
  $: choices = batchOptions(eligible.length);
  $: if (choices.length && !choices.includes(batchCount)) batchCount = choices[0];
  $: transcribe = $transcribeSettings.state === "ready" ? $transcribeSettings.data : null;
  $: transcribeAvailable = !!transcribe && transcribe.available !== false;
  $: activeTranscript = episodes.find(
    (ep) => ep.transcript && (ep.transcript.status === "running" || ep.transcript.status === "leased"),
  );
  $: queuedCount = episodes.filter((ep) => ep.transcript?.status === "queued").length;
  $: showSearch = episodes.some((ep) => ep.transcript?.status === "ready") || searching;
  $: audioSeconds = eligible.reduce((sum, ep) => sum + (Number(ep.duration) || 0), 0);
  $: audioHours = Math.round((audioSeconds / 3600) * 10) / 10;
  $: cpuHours = Math.round((audioHours / 2) * 10) / 10;

  // The admin's settings live behind « … »: what stays in the page is one line,
  // and only while something is on.
  $: admin = $isAdmin && CAN_ADMIN;
  let actions;
  // Three lines, and the rest under a tap (the phone app's own gesture).
  // A short one has nothing to unfold: plain text, never announced as a button.
  let descOpen = false;
  let descLong = false;
  $: (id, (descOpen = descLong = false));
  function measured(el) {
    const look = () => { if (!descOpen) descLong = el.scrollHeight > el.clientHeight + 1; };
    const sizes = new ResizeObserver(look);
    sizes.observe(el);
    return { destroy: () => sizes.disconnect() };
  }
  async function unfold(e) {
    const el = e.currentTarget;
    const from = el.clientHeight;
    descOpen = !descOpen;
    await tick();
    animate(el, [{ height: `${from}px` }, { height: `${el.clientHeight}px` }], { duration: DUR.base, easing: EASE_CSS.standard });
  }
  $: facts = data
    ? [
        "Podcast",
        data.local && "Local",
        counted(showEpisodeCount(data, episodes.length), "épisode"),
        data.local && counted(data.archived_count, "archivé"),
      ]
    : [];
  $: status = !admin || !data
    ? ""
    : [
        !data.local && data.auto_archive &&
          (archiving ? `Archivage ${Math.min(data.archived_count, data.episode_count)}/${data.episode_count}` : "Archivage auto"),
        activeTranscript
          ? `Transcription ${Math.round((Number(activeTranscript.transcript?.progress) || 0) * 100)} %`
          : queuedCount
            ? `${queuedCount} en attente de transcription`
            : data.auto_transcribe && "Transcription auto",
      ]
        .filter(Boolean)
        .join(" · ");

  // -- "Archiver automatiquement les nouveaux épisodes" ------------------------
  // The show's own switch (Pocket Casts' per-podcast auto-download, design S16).
  // The click answers at once; the server then queues what this show is missing
  // on its background archiver (one file at a time, behind anything played), and
  // the line under the switch counts it in: "12 sur 40 épisodes archivés". While
  // that count moves, the page re-reads the show every few seconds — and stops
  // as soon as it is complete, stalls, or the page is hidden.
  let autoBusy = false;
  async function toggleAuto() {
    if (autoBusy || !data) return;
    const on = !data.auto_archive;
    const show = data.id;
    data = { ...data, auto_archive: on };
    autoBusy = true;
    try {
      const r = await api.setPodcastAutoArchive(show, on);
      if (data?.id === r.id) data = { ...data, auto_archive: r.auto_archive, archived_count: r.archived_count };
      if (on && r.queued) {
        toasts.push(`${r.queued} épisode${r.queued > 1 ? "s" : ""} en file d'archivage`);
        if (data?.id === show) watchArchive();
      }
    } catch (e) {
      // Only this switch, and only on the show it belongs to.
      if (data?.id === show) data = { ...data, auto_archive: !on };
      const cause = failureCause(e);
      toasts.push(`Réglage non enregistré${cause ? ` : ${cause}` : ""}`, "error");
    } finally {
      if (data?.id === show) autoBusy = false;
    }
  }

  const POLL_MS = 6000;
  const TRANSCRIPT_POLL_MS = 15000;
  const STALL_POLLS = 5; // ~30 s without a new file: stop asking
  let pollTimer = null;
  let stalled = 0;
  let archiving = false;
  // `alive` ends the chain with the page; `polling` is the request in flight,
  // during which `pollTimer` is null: a watch asked then arms nothing, the
  // running poll re-arms itself (with the right delay) when it lands. Without
  // them a poll answered after the page was left kept asking for the show from
  // every screen, and a watch asked mid-request started a second chain.
  let alive = true;
  let polling = false;
  function watchArchive() {
    clearTimeout(pollTimer);
    pollTimer = null;
    stalled = 0;
    archiving = true;
    if (polling) return;
    pollTimer = setTimeout(pollArchive, POLL_MS);
  }
  function watchTranscript() {
    if (pollTimer || polling) return;
    pollTimer = setTimeout(pollArchive, TRANSCRIPT_POLL_MS);
  }
  function pollDelay() {
    return archiving ? POLL_MS : TRANSCRIPT_POLL_MS;
  }
  async function pollArchive() {
    pollTimer = null;
    if (!data) return;
    if (!archiving && !hasActiveTranscript(data)) return;
    if (document.visibilityState === "hidden") {
      pollTimer = setTimeout(pollArchive, pollDelay());
      return;
    }
    const pid = data.id;
    const was = data.archived_count;
    polling = true;
    try {
      const r = await api.podcast(pid);
      if (!alive || data?.id !== pid) return;
      // The answer is the FIRST page: it refreshes the list, it does not
      // replace it (lib/showmerge.js) — `nextEpisodes` keeps pointing after
      // the last row on screen.
      data = mergeShowPoll(data, r);
      stalled = r.archived_count > was ? 0 : stalled + 1;
    } catch {
      stalled++;
    } finally {
      polling = false;
    }
    if (!alive || data?.id !== pid) return;
    const archiveDone =
      !archiving ||
      !data.auto_archive ||
      data.archived_count >= reachable(data) ||
      stalled >= STALL_POLLS;
    if (archiveDone) archiving = false;
    if (archiving || hasActiveTranscript(data)) {
      pollTimer = setTimeout(pollArchive, pollDelay());
    }
  }
  // Episodes Deezer no longer serves cannot be archived: they don't count
  // against "complete".
  function reachable(d) {
    const gone = (d?.episodes || []).filter((e) => e.unavailable && !e.archived).length;
    return Math.max(0, (d?.episode_count || 0) - gone);
  }
  onDestroy(() => {
    alive = false;
    clearTimeout(pollTimer);
    clearTimeout(searchTimer);
    clearInterval(searchRetryTimer);
  });

  function playFrom(i) {
    if (episodes.length) player.playQueue(episodes, i, { kind: "podcast", id });
  }
  // « Lire » picks the show up where the person left it.
  $: start = whereToStart(episodes, $podcastProgress);
  function toggle(i, ep) {
    if ($currentId === trackKey(ep)) player.toggle();
    else playFrom(i);
  }

  // Jump straight to a position inside an episode (a marker tap): the playing
  // episode just seeks; another episode records the target as its resume point
  // first, so the player's load lands exactly there.
  function playAt(i, ep, position) {
    if ($currentId === trackKey(ep)) {
      player.setProgress(position, ep.duration || 0);
      seekTo.set(position);
      player.play();
      return;
    }
    setResumePoint(trackKey(ep), position, ep.duration || 0);
    playFrom(i);
  }

  function episodeMenu(e, ep) {
    if (keepNativeMenu(e)) return;
    openMenuAt(e, buildTrackMenu(ep, push), e.currentTarget);
  }

  // Download every episode to the device, one at a time. Sequential on purpose:
  // an episode is tens of megabytes, and a show can hold hundreds of them —
  // firing them all at once would saturate the connection and the server's
  // archiver both. Already-downloaded episodes are skipped by downloadTrack.
  $: dl = setState($setDownloads[setKey("podcast", data?.id)], episodes, $downloads, !!nextEpisodes);
  async function downloadAll() {
    if (dl.phase === "busy" || !episodes.length || !data) return;
    const key = setKey("podcast", data.id);
    let done = 0;
    let failed = 0;
    // The list on screen is one page of the show: « tout » follows the cursor
    // to the end, one page then one episode at a time, on a list of its own
    // (the screen's list and its cursor are not touched).
    const show = data.id;
    let list = episodes.slice();
    let cursor = nextEpisodes;
    let unread = false; // a page that could not be read: the rest is unknown
    let total = showEpisodeCount(data, list.length);
    publishSet(key, 0, total);
    try {
      for (let i = 0; i < list.length; i++) {
        if (isCancelled(key)) {
          toasts.push("Téléchargement annulé");
          return;
        }
        try {
          await downloadTrack(list[i], null);
        } catch {
          failed++;
        }
        publishSet(key, ++done, total);
        if (i === list.length - 1 && cursor) {
          try {
            const r = await api.podcast(show, { cursor, limit: 50 });
            list = list.concat(r.episodes || []);
            cursor = r.next || null;
            total = Math.max(total, list.length);
          } catch {
            unread = true;
            cursor = null;
          }
        }
      }
      const got = counted(list.length - failed, "épisode téléchargé", "épisodes téléchargés");
      toasts.push(
        unread
          ? `${got} ; la suite de la liste n'a pas pu être lue`
          : failed
            ? `${got}, ${failed} en échec`
            : got,
        failed || unread ? "error" : undefined
      );
    } finally {
      endSet(key);
    }
  }

  function toggleExpand(eid, el) {
    const n = new Set(expanded);
    const opening = !n.has(eid);
    if (opening) n.add(eid);
    else n.delete(eid);
    expanded = n;
    // I4: the clamp lifts at once (a description can be taller than M10's
    // 400 px) and the text fades back in; no height walk above a long list.
    if (opening) reveal(el);
  }

  /** A `fadeIn` on an element already in the DOM (M7, I4). */
  function reveal(el) {
    if (!el) return;
    animate(el, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter });
  }

  async function toggleChapters(ep) {
    const key = trackKey(ep);
    const next = new Set(chapterOpen);
    if (next.has(key)) {
      next.delete(key);
      chapterOpen = next;
      return;
    }
    next.add(key);
    chapterCap = { ...chapterCap, [key]: isMobile() ? 4 : 8 };
    chapterPos = { ...chapterPos, [key]: $currentId === key ? get(player).currentTime : 0 };
    chapterOpen = next;
    loadChapters(ep.id);
    // I4: the chapter list appears instantly (M10: up to 8 rows above a long
    // episode list is not a small block) and fades in; the chevron turns.
    await tick();
    reveal(document.getElementById("echapters-" + key));
  }

  function seekChapter(ep, i, start) {
    chapterPos = { ...chapterPos, [trackKey(ep)]: start };
    playAt(i, ep, start);
  }

  function openChapters(ep, i) {
    sheet = { ep, i };
  }

  async function unsubscribe() {
    // The show the question names, whatever page is shown once answered.
    const show = data?.id || id;
    const page = id;
    if (!(await confirmDialog({ title: "Se désabonner de ce podcast ?", confirm: "Se désabonner", danger: true }))) return;
    try {
      await api.unsubscribePodcast(show);
      toasts.push("Désabonné");
      if (alive && id === page) push("/library/podcasts");
    } catch (e) {
      toasts.push(e?.message || "Échec", "error");
    }
  }

  // Resume state for an episode: fraction played (0..1), seconds remaining and
  // whether it was heard to the end. null when there's nothing to show.
  function resumeOf(ep) {
    const p = $podcastProgress[trackKey(ep)];
    if (!p || (!p.t && !p.done)) return null;
    if (p.done) return { done: true, pct: 1, left: 0 };
    const dur = p.d || ep.duration || 0;
    if (!dur) return { done: false, pct: 0, left: 0 };
    return {
      done: false,
      pct: Math.min(1, p.t / dur),
      left: Math.max(0, Math.round(dur - p.t)),
    };
  }

  function fmtDate(ts) {
    if (!ts) return "";
    try {
      return new Date(ts * 1000).toLocaleDateString("fr-FR", {
        day: "numeric",
        month: "short",
        year: "numeric",
      });
    } catch {
      return "";
    }
  }
</script>

{#if loading}
  <Skeleton kind="header" />
  <Skeleton kind="list" />
{:else if !data}
  <LoadFailed error={loadError} notFound="Podcast introuvable." on:retry={() => load(id)} />
{:else}
  <div in:fadeIn>
    <GradientHeader onmenu={(e) => actions?.bandMenu(e)}>
      <div class="art"><Cover src={data.cover} alt={data.title} kind="podcast" fallbackId={data.id} eager /></div>
      <div class="meta">
        <FactLine {facts} />
        <h1>{data.title}</h1>
        {#if data.description}
          {#if descLong}
            <button class="desc" class:open={descOpen} aria-expanded={descOpen} use:measured on:click={unfold}>{data.description}</button>
          {:else}
            <p class="desc" use:measured>{data.description}</p>
          {/if}
        {/if}
      </div>
    </GradientHeader>

    <div class="acts">
      <CollectionActions
        bind:this={actions}
        play={{ context: { kind: "podcast", id }, action: () => playFrom(start.index), label: start.resumes ? "Reprendre" : "Lire", disabled: !episodes.length }}
        download={{ state: dl, action: downloadAll, menu: setMenu(dl, { download: downloadAll, remove: () => removeTracks(episodes), cancel: () => cancelSet(setKey("podcast", data.id)) }), name: "Tout télécharger", label: "Tout télécharger", done: "Téléchargé", title: "Télécharger tous les épisodes sur cet appareil", disabled: !episodes.length }}
        extras={[
          CAN_KEEP && { label: "Exporter", icon: "archive", action: () => openExport("podcast", data.id || id, data.title), title: "Exporter en ZIP (clé USB, autre lecteur…)", disabled: !episodes.length },
        ]}
        items={[
          admin && { label: "Réglages de l'émission", icon: "settings", action: () => (settingsOpen = true) },
          $isAdmin && CAN_KEEP && { label: "Se désabonner", icon: "trash", danger: true, action: unsubscribe },
        ].filter(Boolean)}
      />
    </div>
    {#if status}
      <button class="show-state" on:click={() => (settingsOpen = true)} aria-label={`Réglages de l'émission : ${status}`} in:fadeIn>
        <span>{status}</span>
        <Icon name="chevronRight" size={14} />
      </button>
    {/if}

    {#if showSearch}
      <form
        class="tr-search"
        on:submit|preventDefault={() => runShowSearch(searchQ.trim(), true)}
      >
        <Icon name="search" size={16} />
        <input
          type="search"
          bind:value={searchQ}
          placeholder="Rechercher dans le texte des épisodes…"
          aria-label="Rechercher dans les transcriptions de cette émission"
          enterkeyhint="search"
          on:input={onSearchInput}
          on:keydown={onSearchKey}
        />
        {#if searchQ}
          <button type="button" class="tr-clear" on:click={clearShowSearch} aria-label="Effacer la recherche">
            Effacer
          </button>
        {/if}
      </form>
      {#if searchQ.trim().length === 1}
        <p class="tr-help">2 caractères minimum.</p>
      {/if}
    {/if}

    {#if searchError}
      <p class="tr-search-error" role="alert">
        {#if searchError.offline}
          La recherche dans les transcriptions a besoin du serveur.
        {:else if searchError.status === 429}
          Trop de recherches. Réessaie dans {searchRetryLeft} s.
        {:else}
          La recherche a échoué.
          <button type="button" class="tr-link" on:click={() => runShowSearch(searchFor || searchQ.trim(), true)}>
            Réessayer
          </button>
        {/if}
      </p>
    {/if}

    {#if searching}
      {#if searchLoading}
        <p class="tr-state" role="status">Recherche dans les épisodes…</p>
      {:else}
        <div class="tr-results-head">
          <span>{searchTotal} passage{searchTotal > 1 ? "s" : ""}</span>
          <button type="button" class="tr-link" on:click={clearShowSearch}>Effacer</button>
        </div>
        {#if searchScope?.truncated}
          <p class="tr-help">
            Recherche dans les {searchScope.episodes} épisodes transcrits les plus récents.
          </p>
        {/if}
        {#if searchHits.length}
          <TranscriptHits hits={searchHits} query={searchFor} showChannel={false} onPick={pickTranscriptHit} />
        {:else}
          <p class="tr-state">Aucun passage pour « {searchQ.trim()} » dans cette émission.</p>
        {/if}
      {/if}
    {:else if !episodes.length}
      <p class="muted">Aucun épisode disponible.</p>
    {:else}
      <ul class="episodes">
        {#each keyed(episodes, trackKey) as { item: ep, rowKey }, i (rowKey)}
          {@const active = $currentId === trackKey(ep)}
          {@const resume = resumeOf(ep)}
          {@const marks = $episodeMarkers[trackKey(ep)] || []}
          {@const key = trackKey(ep)}
          {@const cOpen = chapterOpen.has(key)}
          {@const cEntry = $chaptersByEpisode[String(ep.id)] || null}
          {@const cList = cEntry?.chapters || []}
          {@const cCap = chapterCap[key] || 8}
          {@const cPos = chapterPos[key] || 0}
          {@const cAt = $currentId === key ? chapterAt(cList, cPos) : null}
          {@const tr = ep.transcript === undefined ? undefined : ep.transcript || null}
          {@const trPct = Math.round((Number(tr?.progress) || 0) * 100)}
          <!-- svelte-ignore a11y-no-static-element-interactions a11y-no-noninteractive-element-interactions -->
          <li
            class:active
            tabindex="-1"
            data-hold
            on:contextmenu={(e) => episodeMenu(e, ep)}
            on:keydown={(e) => menuKey(e, (ev) => episodeMenu(ev, ep))}
          >
            <button class="pl" on:click={() => toggle(i, ep)} aria-label={active && $playing ? "Mettre l'épisode en pause" : "Lire l'épisode"}>
              <Icon name={active && $playing ? "pause" : "play"} size={18} />
            </button>
            <div class="body">
              <div class="top">
                <span class="etitle" class:on={active}>{ep.title}</span>
                <span class="side-r">
                  <span class="when muted">{fmtDate(ep.published)}</span>
                  <button class="emenu" on:click={(e) => episodeMenu(e, ep)} aria-label="Options de l'épisode" aria-haspopup="menu">
                    <Icon name="moreVertical" size={17} />
                  </button>
                </span>
              </div>
              {#if ep.description}
                <button
                  type="button"
                  class="edesc"
                  class:clamped={!expanded.has(trackKey(ep))}
                  on:click={(e) => toggleExpand(trackKey(ep), e.currentTarget)}
                >
                  {ep.description}
                </button>
              {/if}
              <div class="foot muted">
                {#if resume?.done}
                  <span class="doneb"><Icon name="check" size={13} /> Terminé</span>
                {:else if resume}
                  <span class="resume">Reprendre · il reste {fmtDuration(resume.left)}</span>
                {:else}
                  {fmtDuration(ep.duration)}
                {/if}
                {#if ep.status === "completed"}<Icon name="downloaded" size={14} />{/if}
                {#if ep.unavailable}
                  · <span class="gone"><Icon name="alert" size={13} /> non archivé</span>
                {/if}
                {#if (ep.chapter_count || 0) > 0}
                  <button
                    type="button"
                    class="chapters-chip"
                    aria-expanded={cOpen}
                    aria-controls={"echapters-" + key}
                    title={cOpen ? "Masquer les chapitres" : "Afficher les chapitres"}
                    on:click={() => toggleChapters(ep)}
                  >
                    <Icon name="chapters" size={14} />
                    <span>{chapterCountLabel(ep.chapter_count)}</span>
                    <span class="chev" class:rot={cOpen}><Icon name="chevronDown" size={14} /></span>
                  </button>
                {/if}
                {#if tr !== undefined}
                  {#if tr?.status === "ready"}
                    <button
                      type="button"
                      class="tr-chip"
                      aria-label={"Lire la transcription de " + ep.title}
                      on:click={() => openTranscript(ep)}
                    >
                      <Icon name="transcript" size={14} /> Transcription
                    </button>
                  {:else if tr && (tr.status === "running" || tr.status === "leased" || tr.status === "queued")}
                    {#if $isAdmin && CAN_ADMIN}
                      <button
                        type="button"
                        class="tr-chip stop"
                        aria-label="Arrêter la transcription"
                        on:click={() => stopTranscript(ep)}
                      >
                        <Icon name="transcript" size={14} />
                        {tr.status === "queued" ? "En attente" : `${trPct} %`} · Arrêter
                      </button>
                    {:else}
                      <span class="tr-chip static">
                        <Icon name="transcript" size={14} />
                        {tr.status === "queued" ? "En attente" : `${trPct} %`}
                      </span>
                    {/if}
                  {:else if tr?.status === "stopped"}
                    <span class="tr-chip static">
                      <Icon name="transcript" size={14} />
                      {$isAdmin && CAN_ADMIN ? `Arrêtée · ${trPct} %` : "Arrêtée"}
                    </span>
                  {:else if tr?.status === "error"}
                    <span class="tr-chip static">
                      <Icon name="alert" size={14} /> Échec
                    </span>
                  {:else if (!tr || tr.status === "none") && $isAdmin && CAN_ADMIN && ep.archived && transcribeAvailable}
                    <button
                      type="button"
                      class="tr-chip"
                      disabled={!!transcribeBusy[ep.id]}
                      aria-label={"Transcrire " + ep.title}
                      on:click={() => startOne(ep)}
                    >
                      {transcribeBusy[ep.id] ? "Envoi…" : "Transcrire"}
                    </button>
                  {/if}
                {/if}
              </div>
              {#if resume && !resume.done}
                <div class="ebar"><span style={`width:${resume.pct * 100}%`}></span></div>
              {/if}
              <div
                class="chblock"
                id={"echapters-" + key}
                role="region"
                aria-label="Chapitres"
                hidden={!cOpen}
              >
                {#if cOpen}
                  {#if !cEntry || cEntry.state === "loading" || cEntry.state === "idle"}
                    <p class="ch-note" role="status">Chargement des chapitres…</p>
                    <ChapterList loading />
                  {:else if cEntry.state === "error"}
                    <p class="ch-note">
                      {cEntry.error?.offline
                        ? "Hors ligne : les chapitres n'ont pas encore été chargés."
                        : "Chapitres indisponibles."}
                    </p>
                    <button type="button" class="ch-retry" on:click={() => loadChapters(ep.id, { force: true })}>
                      <Icon name="refresh" size={15} /> Réessayer
                    </button>
                  {:else if cEntry.archived === false}
                    <p class="ch-note">Les chapitres seront lus à la fin de l'archivage.</p>
                  {:else if !cList.length}
                    <p class="ch-note">Aucun chapitre pour cet épisode.</p>
                  {:else}
                    {#if cEntry.offline}
                      <p class="ch-note ch-offline"><Icon name="cloudOff" size={14} /> Hors ligne — dernière copie</p>
                    {/if}
                    <ChapterList
                      chapters={cList.slice(0, cCap)}
                      currentIndex={cAt ? cAt.index : -1}
                      variant="inline"
                      onSeek={(start) => seekChapter(ep, i, start)}
                    />
                    {#if cList.length > cCap}
                      <button type="button" class="ch-see" aria-haspopup="dialog" on:click={() => openChapters(ep, i)}>
                        Voir les {cList.length} chapitres <Icon name="chevronRight" size={15} />
                      </button>
                    {/if}
                  {/if}
                {/if}
              </div>
              {#if marks.length}
                <div class="marks">
                  {#each marks as m (m.id)}
                    <span class="mark">
                      <button
                        class="mjump"
                        on:click={() => playAt(i, ep, m.position)}
                        title={"Lire à " + fmtDuration(m.position)}
                      >
                        <Icon name="bookmarkFilled" size={12} />
                        <span class="mt">{fmtDuration(m.position)}</span>
                        {#if m.label}<span class="ml">{m.label}</span>{/if}
                      </button>
                      <button class="mdel" on:click={() => removeMarker(m)} aria-label="Supprimer le marqueur">
                        <Icon name="close" size={12} />
                      </button>
                    </span>
                  {/each}
                </div>
              {/if}
            </div>
          </li>
        {/each}
      </ul>
      {#if nextEpisodes}
        <div class="ep-more">
          <button
            type="button"
            class="tr-btn ghost"
            disabled={loadingEpisodes}
            on:click={loadMoreEpisodes}
          >
            {loadingEpisodes ? "Chargement…" : "Charger plus d'épisodes"}
          </button>
        </div>
      {/if}
    {/if}
  </div>
{/if}

{#if settingsOpen && data}
  <ShowSettings
    show={data}
    {archiving}
    {autoBusy}
    settings={$transcribeSettings}
    {batchBusy}
    bind:backlog={backlogMode}
    bind:batchCount
    {choices}
    archived={archivedEpisodes.length}
    ready={readyCount}
    eligible={eligible.length}
    hours={`${audioHours} h d'audio, environ ${cpuHours} h de calcul`}
    active={activeTranscript}
    queued={queuedCount}
    onclose={() => (settingsOpen = false)}
    onauto={toggleAuto}
    onretry={() => loadTranscribeSettings(true)}
    onserver={openSettings}
    ontranscribe={toggleShowTranscribe}
    onlanguage={setShowLanguage}
    onbatch={startBatch}
    onstop={stopTranscript}
    onexport={() => {
      settingsOpen = false;
      openTranscriptExport(data.id || id, data.title);
    }}
  />
{/if}

{#if sheet}
  {@const skey = trackKey(sheet.ep)}
  {@const sEntry = $chaptersByEpisode[String(sheet.ep.id)] || null}
  {@const sList = sEntry?.chapters || []}
  {@const sPos = chapterPos[skey] || 0}
  {@const sAt = $currentId === skey ? chapterAt(sList, sPos) : null}
  <ChapterSheet
    episode={sheet.ep}
    chapters={sList}
    currentIndex={sAt ? sAt.index : -1}
    state={sEntry?.state || "idle"}
    error={sEntry?.error || null}
    onSeek={(start) => seekChapter(sheet.ep, sheet.i, start)}
    onClose={() => (sheet = null)}
    onRetry={() => loadChapters(sheet.ep.id, { force: true })}
  />
{/if}

<style>
  .acts {
    margin: 16px 0;
  }
  /* What the show does by itself, said only while it does it. */
  .show-state {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    max-width: 100%;
    margin: -6px 0 14px;
    padding: 4px 0;
    color: var(--dim);
    font-size: 13px;
  }
  .show-state span {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .show-state:hover {
    color: var(--tx);
  }

  .gone {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    color: var(--accent-2);
  }
  .art {
    /* It stays where it is while the description unfolds beside it. */
    align-self: flex-start;
    width: 200px;
    flex: none;
    box-shadow: 0 16px 40px rgba(0, 0, 0, 0.5);
    border-radius: var(--radius);
    overflow: hidden;
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 8px;
    min-width: 0;
  }
  h1 {
    margin: 0;
    font-weight: 800;
    font-size: var(--title-entity);
    line-height: 0.95;
    letter-spacing: -0.04em;
    text-wrap: balance;
    overflow-wrap: anywhere;
  }
  .desc {
    margin: 2px 0 0;
    padding: 0;
    border: 0;
    background: none;
    font: inherit;
    text-align: left;
    white-space: pre-line;
    color: var(--text-dim);
    font-size: 0.9rem;
    max-width: 60ch;
    display: -webkit-box;
    -webkit-line-clamp: 3;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }
  .desc.open {
    -webkit-line-clamp: none;
  }
  .episodes {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
  }
  .episodes li {
    display: flex;
    gap: 14px;
    padding: 14px 10px;
    border-top: 1px solid var(--bg-hover);
    align-items: flex-start;
  }
  .episodes li.active {
    background: var(--bg-hover);
    border-radius: var(--radius);
  }
  .pl {
    width: 40px;
    height: 40px;
    flex: none;
    border-radius: 50%;
    background: var(--bg-card);
    color: var(--text);
    display: grid;
    place-items: center;
    margin-top: 2px;
  }
  .pl:hover {
    background: var(--btn);
    color: var(--onbtn);
  }
  .body {
    min-width: 0;
    flex: 1;
  }
  .top {
    display: flex;
    justify-content: space-between;
    gap: 12px;
    align-items: baseline;
  }
  .etitle {
    font-weight: 700;
  }
  .etitle.on {
    color: var(--accent-2);
  }
  .side-r {
    display: flex;
    align-items: center;
    gap: 8px;
    flex: none;
  }
  .when {
    font-size: 0.8rem;
    white-space: nowrap;
    flex: none;
  }
  .emenu {
    color: var(--text-dim);
    display: grid;
    place-items: center;
    padding: 2px;
    border-radius: 6px;
  }
  .emenu:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  .edesc {
    font-size: 0.88rem;
    color: var(--text-dim);
    margin: 6px 0;
    cursor: pointer;
    text-align: left;
    display: block;
    width: 100%;
    background: none;
    border: none;
    padding: 0;
    font-family: inherit;
  }
  .edesc.clamped {
    display: -webkit-box;
    -webkit-line-clamp: 2;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }
  .foot {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
    row-gap: 4px;
    font-size: 0.82rem;
  }
  .chapters-chip {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 32px;
    padding: 0 10px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    color: var(--dim);
    font-size: 0.78rem;
    font-weight: 600;
    white-space: nowrap;
  }
  .chapters-chip > :global(svg) {
    color: var(--ac-text);
  }
  .chapters-chip:hover {
    background: var(--s2);
    color: var(--tx);
  }
  .chapters-chip:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .chev {
    display: inline-flex;
    transition: transform var(--dur-base) var(--ease-standard);
  }
  .chev.rot {
    transform: rotate(180deg);
  }
  @media (pointer: coarse) {
    .chapters-chip {
      height: 44px;
      padding: 0 14px;
    }
  }
  .chblock {
    margin-top: 10px;
    border-top: 1px solid var(--ln);
    padding-top: 8px;
  }
  .chblock[hidden] {
    display: none;
  }
  .ch-note {
    margin: 6px 2px 8px;
    font-size: 0.86rem;
    line-height: 1.5;
    color: var(--text-dim);
  }
  .ch-offline {
    display: flex;
    align-items: center;
    gap: 6px;
    color: var(--ac-text);
  }
  .ch-retry {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    min-height: 44px;
    margin: 0 0 6px 2px;
    padding: 0 14px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    color: var(--ac-text);
    font-size: 0.88rem;
    font-weight: 600;
  }
  .ch-retry:hover {
    background: var(--s2);
  }
  .ch-retry:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .ch-see {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 5px;
    width: 100%;
    min-height: 44px;
    margin-top: 2px;
    color: var(--ac-text);
    font-size: 0.88rem;
    font-weight: 600;
  }
  .ch-see:hover {
    background: var(--s2);
  }
  .ch-see:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: -2px;
  }
  @media (prefers-reduced-motion: reduce) {
    .chev {
      transition: none;
    }
  }
  .resume {
    color: var(--ac-text);
    font-weight: 600;
  }
  .doneb {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    color: var(--text-dim);
    font-weight: 600;
  }
  .ebar {
    margin-top: 8px;
    height: 3px;
    border-radius: 2px;
    background: var(--bg-hover);
    overflow: hidden;
    max-width: 320px;
  }
  .ebar span {
    display: block;
    height: 100%;
    background: var(--accent);
  }
  .marks {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 10px;
  }
  .mark {
    display: inline-flex;
    align-items: center;
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
    border-radius: 999px;
    overflow: hidden;
  }
  .mjump {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    padding: 4px 8px 4px 10px;
    color: var(--text-dim);
    font-size: 0.78rem;
    max-width: 240px;
  }
  .mjump:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  .mjump :global(svg) {
    color: var(--ac-text);
    flex: none;
  }
  .mt {
    font-variant-numeric: tabular-nums;
    font-weight: 600;
  }
  .ml {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .mdel {
    display: grid;
    place-items: center;
    padding: 4px 8px 4px 4px;
    color: var(--text-dim);
  }
  .mdel:hover {
    color: var(--text);
  }
  .tr-help {
    margin: 0;
    color: var(--dim);
    font-size: 0.82rem;
    line-height: 1.45;
    max-width: 70ch;
  }
  .tr-state {
    margin: 0;
    color: var(--dim);
    font-size: 0.84rem;
    line-height: 1.45;
  }
  .ep-more {
    display: flex;
    justify-content: center;
    padding: 16px 0 8px;
  }

  .tr-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    min-height: 44px;
    padding: 0 15px;
    border-radius: 999px;
    border: 1px solid transparent;
    font-size: 0.86rem;
    font-weight: 650;
    white-space: nowrap;
  }
  .tr-btn.ghost {
    border-color: var(--ln);
    color: var(--ac-text);
  }
  .tr-btn.ghost:hover {
    background: var(--s2);
  }
  .tr-btn:disabled {
    opacity: 0.55;
    cursor: default;
  }
  .tr-btn:focus-visible,
  .tr-chip:focus-visible,
  .tr-clear:focus-visible,
  .tr-link:focus-visible,
  .tr-search:focus-within {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .tr-search {
    display: flex;
    align-items: center;
    gap: 8px;
    width: 100%;
    height: 44px;
    margin: 4px 0 10px;
    padding: 0 12px;
    border: 1px solid var(--ln);
    border-radius: 999px;
    background: var(--s1);
    color: var(--dim);
  }
  .tr-search input {
    flex: 1;
    min-width: 0;
    height: 100%;
    border: 0;
    background: transparent;
    color: var(--text);
    font-size: 0.9rem;
    text-overflow: ellipsis;
  }
  .tr-search input::placeholder {
    color: var(--dim);
    opacity: 1;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .tr-search input::-webkit-search-cancel-button {
    -webkit-appearance: none;
  }
  .tr-search input:focus-visible {
    outline: none;
  }
  .tr-clear {
    flex: none;
    min-height: 36px;
    padding: 0 8px;
    color: var(--ac-text);
    font-size: 0.8rem;
    font-weight: 650;
  }
  .tr-search-error {
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
    margin: 0 0 10px;
    color: var(--text-dim);
    font-size: 0.8rem;
    line-height: 1.45;
  }
  .tr-results-head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 12px;
    margin: 8px 0;
    color: var(--dim);
    font-size: 0.8rem;
  }
  .tr-link {
    padding: 0;
    color: var(--ac-text);
    font-size: inherit;
    font-weight: 650;
  }
  .tr-link:hover {
    text-decoration: underline;
  }
  .tr-chip {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 32px;
    padding: 0 10px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    color: var(--dim);
    font-size: 0.78rem;
    font-weight: 600;
    white-space: nowrap;
  }
  .tr-chip > :global(svg) {
    color: var(--ac-text);
  }
  .tr-chip:hover:not(:disabled) {
    background: var(--s2);
    color: var(--tx);
  }
  .tr-chip.stop {
    color: var(--ac-text);
    border-color: var(--ac-text);
  }
  .tr-chip.static {
    cursor: default;
  }
  .tr-chip:disabled {
    opacity: 0.6;
    cursor: default;
  }
  @media (pointer: coarse) {
    .tr-chip {
      height: 44px;
      padding: 0 14px;
    }
    .tr-clear {
      min-height: 44px;
    }
  }
  @media (max-width: 640px) {
    .art {
      width: 96px;
    }
  }
</style>
