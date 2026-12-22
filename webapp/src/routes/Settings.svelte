<script>
  import { confirmDialog } from "../lib/dialog.js";
  import { filterField } from "../lib/fieldkeys.js";
  import { trackRef } from "../lib/trackkey.js";
  import { onMount, onDestroy } from "svelte";
  import { REMOTE, CAN_KEEP, CAN_ADMIN, LEVEL_INFO } from "../lib/remote/mode.js";
  import { leaveRemote } from "../lib/remote/controller.js";
  import { push, replace } from "svelte-spa-router";
  import {
    user,
    downloadQuality,
    downloads,
    downloadsSize,
    playCacheLimit,
    playCacheSize,
    prefetchEnabled,
    prefetchCount,
    setPrefetchCount,
    PREFETCH_MAX,
    offlineOnlyDownloaded,
    toasts,
  } from "../lib/stores.js";
  import { api, signOut, failureCause } from "../lib/api.js";
  import { lanFeature } from "../lib/lan.js";
  import { fadeIn, rise } from "../lib/motion.js";
  import { listDownloads, removeTrack, clearAll } from "../lib/offline.js";
  import { clearPlayCache, enforce } from "../lib/playcache.js";
  import { bytes as fmtBytes, counted, duration as fmtDuration, artistLine } from "../lib/format.js";
  import { logsEnabled, logCount, clearLog, downloadLog, copyLog } from "../lib/log.js";
  import { clearDeezerNotice } from "../lib/deezerhealth.js";
  import {
    nativeDeezerLogin,
    nativeDeezerLoginAvailable,
  } from "../lib/nativeDeezer.js";
  import { carAvailable, openCarSettings } from "../lib/car.js";
  import Icon from "../components/Icon.svelte";
  import LoadFailed from "../components/LoadFailed.svelte";
  import HardReload from "../components/HardReload.svelte";
  import EnrichBackfill from "../components/EnrichBackfill.svelte";
  import CreditsBackfill from "../components/CreditsBackfill.svelte";
  import Cover from "../components/Cover.svelte";
  import VirtualList from "../components/VirtualList.svelte";
  import AudioEffects from "../components/AudioEffects.svelte";
  import VisualizerSettings from "../components/VisualizerSettings.svelte";
  import AppearanceSettings from "../components/AppearanceSettings.svelte";
  import AccessSettings from "../components/AccessSettings.svelte";
  import SourceOrder from "../components/SourceOrder.svelte";
  import MyAccounts from "../components/MyAccounts.svelte";
  import ServicesSettings from "../components/ServicesSettings.svelte";
  import DiscoverySlider from "../components/DiscoverySlider.svelte";
  import DislikedTracks from "../components/DislikedTracks.svelte";
  import LanSettings from "../components/LanSettings.svelte";
  import SharedLinks from "../components/SharedLinks.svelte";


  const QUALITIES = [
    { id: "FLAC", label: "FLAC", hint: "Sans perte — lourd" },
    { id: "OPUS_320", label: "Opus 320", hint: "Haute qualité (recommandé)" },
    { id: "OPUS_256", label: "Opus 256", hint: "Haute qualité" },
    { id: "OPUS_192", label: "Opus 192", hint: "Bon compromis" },
    { id: "OPUS_128", label: "Opus 128", hint: "Standard, léger" },
    { id: "OPUS_64", label: "Opus 64", hint: "Données réduites" },
  ];
  // How many upcoming tracks to keep buffered ahead: a 1..PREFETCH_MAX slider
  // with a tick per stop. The drag only moves the number on screen; the store
  // (which re-arms the player's preloads and is mirrored to a remote control)
  // is written once, at `change` — the release, or each arrow key.
  const AHEAD_TICKS = Array.from({ length: PREFETCH_MAX }, (_, i) => i + 1);
  let aheadDraft = null;
  $: aheadShown = aheadDraft ?? $prefetchCount;
  $: aheadPct = PREFETCH_MAX > 1 ? (aheadShown - 1) / (PREFETCH_MAX - 1) : 0;
  const titresLabel = (n) => `${n} titre${n > 1 ? "s" : ""}`;
  function aheadInput(e) {
    aheadDraft = Math.round(+e.currentTarget.value) || 1;
  }
  function aheadCommit(e) {
    const v = Math.round(+e.currentTarget.value) || 1;
    aheadDraft = null;
    if (v !== $prefetchCount) setPrefetchCount(v);
  }
  // Size caps for the playback cache (the prefetch buffer, not downloads).
  const CACHE_LIMITS = [
    { v: 256 * 1024 ** 2, label: "256 Mo" },
    { v: 512 * 1024 ** 2, label: "512 Mo" },
    { v: 1 * 1024 ** 3, label: "1 Go" },
    { v: 2 * 1024 ** 3, label: "2 Go" },
    { v: 4 * 1024 ** 3, label: "4 Go" },
  ];

  export let params = {};

  // Réglages is a list of CATEGORIES, each a page of its own (design:
  // /mnt/project-files/ui/refonte-navigation.md, *Réglages* — the iOS and
  // Android settings pattern: two levels, every setting where its name says).
  // On a phone the list is a screen and a category another, with a back
  // button; on a desktop the list is a column beside the open category.
  // On a remote control these are the DRIVEN player's settings (mirrored, see
  // lib/remote/settings.js), narrowed to what the link lends: the animations
  // from "read", the sound from "full". This device's own storage is not
  // shown there at all — it is not the one playing.
  const ADMIN = () => !REMOTE && CAN_ADMIN && $user?.admin;
  // « Appareils et amis » exists only where the server has the LAN routes: an
  // older server answers 404 on /api/lan/status and the category is not drawn
  // at all, exactly as an app does not start its LAN node there (rule 7). The
  // probe is memoised by lib/lan.js, so it costs one request per page load and
  // none per visit. A remote-control session never sees it: every LAN route is
  // NEVER for a lent link, so the screen would only collect 403s.
  let lanHere = false;
  onMount(async () => {
    if (REMOTE) return;
    const probe = await lanFeature();
    lanHere = !!probe?.supported;
  });
  $: SECTIONS = [
    ...(CAN_KEEP ? [{ id: "playback", label: "Lecture & son", icon: "speaker" }] : []),
    // The theme is THIS device's preference (`ui.theme`, lib/theme.js), so it
    // is not offered while driving somebody else's player — like the storage
    // and the accounts below, it would speak about the wrong machine.
    ...(REMOTE ? [] : [{ id: "appearance", label: "Apparence", icon: "moon" }]),
    { id: "viz", label: "Animations", icon: "sparkles" },
    ...(REMOTE ? [] : [{ id: "downloads", label: "Téléchargements", icon: "download" }]),
    { id: "discovery", label: "Découverte", icon: "compass" },
    ...(REMOTE ? [] : [{ id: "sources", label: "Sources", icon: "link" }]),
    ...(REMOTE || !lanHere
      ? []
      : [{ id: "lan", label: "Appareils et amis", icon: "monitor" }]),
    { id: "account", label: REMOTE ? "Contrôle" : "Compte", icon: "user" },
    ...($user?.admin && ADMIN() ? [{ id: "users", label: "Utilisateurs", icon: "users" }] : []),
    ...($user?.admin && ADMIN() ? [{ id: "server", label: "Serveur", icon: "archive" }] : []),
    { id: "help", label: "Assistance", icon: "info" },
  ];
  // The menu, grouped (DESIGN §6): Écoute, Bibliothèque, Comptes & serveur. A
  // group and its items come from SECTIONS, so the conditions above (REMOTE,
  // admin, CAN_KEEP) still decide what exists — a group with nothing left in
  // it is not drawn.
  const GROUPS = [
    { id: "listen", label: "Écoute" },
    { id: "library", label: "Bibliothèque" },
    { id: "accounts", label: "Comptes & serveur" },
  ];
  const IN_GROUP = {
    listen: ["playback", "appearance", "viz"],
    library: ["downloads", "discovery"],
    accounts: ["sources", "lan", "account", "users", "server", "help"],
  };

  // -- the menu's own filter -------------------------------------------------
  // "Chercher un réglage…" narrows the MENU, not the page: no route, no
  // request, no state beyond this field. Matching is accent- and case-blind
  // ("decouverte" finds "Découverte"), which is what a thumb on a phone types.
  const fold = (s) =>
    (s || "")
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .toLowerCase()
      .trim();
  let query = "";
  $: needle = fold(query);
  $: found = needle ? SECTIONS.filter((c) => fold(c.label).includes(needle)) : SECTIONS;
  // Built from SECTIONS (not IN_GROUP) so an item always shows in the group
  // it belongs to, in the order declared above.
  $: groups = GROUPS.map((g) => ({
    ...g,
    items: found.filter((c) => IN_GROUP[g.id].includes(c.id)),
  })).filter((g) => g.items.length);
  // Old links and older builds name the tabs this page used to have.
  const OLD = { fx: "playback", quality: "downloads", theme: "appearance", apparence: "appearance" };
  // Back from Spotify's consent page (?svc=…): the services live in "Compte".
  $: wanted = /[?&]svc=/.test(window.location.hash) && !REMOTE ? "account" : OLD[params?.section] || params?.section || null;
  $: section = SECTIONS.find((x) => x.id === wanted) ? wanted : null;
  $: current = SECTIONS.find((x) => x.id === section) || null;
  // The desktop opens on the first category; a phone opens on the list.
  let wide = typeof matchMedia === "function" && matchMedia("(min-width: 900px)").matches;
  onMount(() => {
    if (typeof matchMedia !== "function") return;
    const mq = matchMedia("(min-width: 900px)");
    const on = () => (wide = mq.matches);
    mq.addEventListener?.("change", on);
    return () => mq.removeEventListener?.("change", on);
  });
  $: tab = section || (wide ? SECTIONS[0]?.id : null);
  function open(id) {
    sub = null;
    if (id === section) return;
    // A phone goes INTO a category (back returns to the list); a desktop
    // switches between columns' contents and replaces the entry.
    if (wide && section) replace("/settings/" + id);
    else {
      fromList = true;
      push("/settings/" + id);
    }
  }
  // Back goes to the list: the history entry when the list pushed us here,
  // else (a deep link, a "Réglages > Sources" button elsewhere) the list itself.
  let fromList = false;
  function back() {
    if (fromList) history.back();
    else replace("/settings");
    fromList = false;
  }
  // A settings tab that opens onto a full LIST needs to be a page of its own —
  // otherwise the list buries the settings under it. `sub` is that page; the
  // header turns into a back button while it's up.
  let sub = null;

  // -- diagnostic log ---------------------------------------------------------
  // The count is re-read whenever the panel could have changed, rather than
  // subscribed to: the logger is deliberately a plain module (no store on the
  // hot path) so that logging costs one boolean read when it is switched off.
  let logLines = logCount();
  let copied = false;
  $: if ($logsEnabled !== undefined) logLines = logCount();
  function saveLog() {
    if (!downloadLog()) toasts.push("Téléchargement refusé par le navigateur", "error");
  }
  async function copyLogToClipboard() {
    copied = await copyLog();
    toasts.push(copied ? "Journal copié" : "Copie impossible", copied ? undefined : "error");
    if (copied) setTimeout(() => (copied = false), 2000);
  }
  function wipeLog() {
    clearLog();
    logLines = 0;
  }

  let items = [];
  async function refresh() {
    items = await listDownloads();
  }

  // Admin-only: per-user upload quota (GB) applied to non-admin accounts.
  // `quotaLoaded` is what shows the card: the bound value itself is null
  // whenever the field is empty (Svelte's number binding), and using it as the
  // "loaded" flag removed the card under the person backspacing the old value.
  let quotaGb = null;
  let quotaLoaded = false;
  let quotaSaving = false;
  // Admin-only: whether a public link (/t/…, /pl/…) offers « Télécharger »
  // (Meta overrides the config file; absent everywhere = allowed).
  let publicDownload = true;
  let publicDownloadSaving = false;
  // Admin-only: the Deezer account credential (ARL). The server never sends the
  // value back — only whether one is set, where it comes from and its last four
  // characters — so the field always starts empty and only a real paste saves.
  let dz = null;
  let dzError = null;
  let arlDraft = "";
  let arlSaving = false;
  let dzStatus = null;
  let dzChecking = false;
  // The Android app can sign in on Deezer's own page and hand back the ARL, so
  // there is nothing to paste there. Constant for the life of the page: the
  // bridge is injected before any of it runs.
  const canLinkDeezer = nativeDeezerLoginAvailable();
  // The car mode lives in the installed APK, never in this page: a browser (and
  // an older APK without the bridge method) sees no card at all.
  const canCar = !REMOTE && carAvailable();
  function openCar() {
    if (!openCarSettings()) toasts.push("Réglages du mode voiture indisponibles", "error");
  }
  let arlLinking = false;
  async function loadSettings() {
    dzError = null;
    try {
      const s = await api.getSettings();
      quotaGb = s.upload_quota_gb;
      publicDownload = s.public_download !== false;
      quotaLoaded = true;
      dz = s.deezer || null;
    } catch (e) {
      dzError = e;
      if (tab === "server") serverError = serverError || e;
    }
  }
  // The page is still there: every poll loop and late answer checks it, so a
  // job that runs for hours is not followed from every other screen (and a
  // second visit does not add a second follower).
  let alive = true;
  onDestroy(() => (alive = false));
  // What failed to load under Serveur: the cards it feeds are not drawn, so
  // the tab says why and offers one « Réessayer » (it was a page that merely
  // looked shorter).
  let serverError = null;
  function loadServer() {
    serverError = null;
    loadSettings();
    refreshDeezerStatus();
    loadStorage();
    loadRules();
    loadCleanup();
    loadArchive();
  }
  function retryServer() {
    loadServer();
  }
  let loaded = { sources: false, server: false, discovery: false };
  // A card whose code is its own chunk: a chunk that does not arrive (no
  // service worker on a plain-http address, a tab older than the server's
  // build) is a failure with a cause and a retry, not an empty pane.
  let lazyTry = 0;
  const chunkError = (e) => (e && e.status !== undefined ? e : { status: 0, message: e?.message });
  async function loadArchive() {
    try {
      job = await api.archiveStatus();
      if (job?.running) pollJob();
    } catch (e) {
      serverError = serverError || e;
    }
    try {
      mig = await api.archiveMigrateStatus();
      if (mig?.running) pollMigrate();
    } catch (e) {
      serverError = serverError || e;
    }
  }
  $: if ($user?.admin && CAN_ADMIN) {
    if (tab === "sources" && !loaded.sources) {
      loaded = { ...loaded, sources: true };
      loadSettings();
      refreshDeezerStatus();
    } else if (tab === "server" && !loaded.server) {
      loaded = { ...loaded, server: true };
      loadServer();
    } else if (tab === "discovery" && !loaded.discovery) {
      // the Nouveautés and Sources de découverte cards live here
      loaded = { ...loaded, discovery: true };
      if (!rel) loadReleases();
    }
  }

  // Admin: the releases check (neezer/releases.py) — how often, how many
  // close artists, how far back — and a button to run it now.
  let rel = null;
  let relSaving = false;
  let relError = null;
  let relWatching = false;
  async function loadReleases() {
    relError = null;
    try {
      rel = await api.releasesSettings();
      // A check already running (the scheduled one, or one started before this
      // page opened) is followed to its end: the button used to stay on
      // « Vérification… » until the page was left.
      if (rel?.running) watchReleases();
    } catch (e) {
      // What was on screen stays; with nothing to show, the tab says why.
      if (!rel) relError = e;
    }
  }
  // `restore` puts the control back to the STORED value: after a refusal the
  // reload brings the same value back, and Svelte does not rewrite a DOM
  // property whose bound value did not change — the field kept what was typed
  // while the server held the old setting.
  async function saveReleases(key, value, restore) {
    relSaving = true;
    try {
      rel = await api.saveReleasesSettings({ [key]: value });
    } catch (e) {
      toasts.push(`Réglage refusé : ${failureCause(e)}`, "error");
      await loadReleases();
      restore?.(rel);
    } finally {
      relSaving = false;
    }
  }
  const backTo = (el, prop, key) => (r) => {
    if (r && el) el[prop] = prop === "checked" ? (key === "ext" ? r.ext !== false : !!r[key]) : r[key];
  };
  let lastfmDraft = "";
  async function saveLastfm() {
    const key = lastfmDraft.trim();
    if (!/^[0-9a-fA-F]{32}$/.test(key)) {
      toasts.push("Une clé API Last.fm compte 32 caractères hexadécimaux");
      return;
    }
    await saveReleases("lastfm_key", key);
    if (rel?.lastfm) lastfmDraft = "";
  }
  async function checkReleases() {
    try {
      rel = await api.releasesCheck();
    } catch (e) {
      toasts.push(`Vérification impossible : ${failureCause(e)}`, "error");
      return;
    }
    watchReleases();
  }
  // One request at a time, 2 s after the previous ANSWER (an interval stacked
  // them on a link slower than its period), until the check ends, a read
  // fails, or the page is left.
  async function watchReleases() {
    if (relWatching) return;
    relWatching = true;
    try {
      while (alive && rel?.running) {
        await new Promise((r) => setTimeout(r, 2000));
        if (!alive) break;
        try {
          rel = await api.releasesSettings();
        } catch {
          break;
        }
      }
    } finally {
      relWatching = false;
    }
  }

  async function refreshDeezerStatus(force = false) {
    if (!$user?.admin || !CAN_ADMIN) return;
    dzChecking = true;
    try {
      dzStatus = await api.deezerStatus(force);
    } catch {
      dzStatus = null;
    } finally {
      dzChecking = false;
    }
  }

  // The server checks the ARL against Deezer before storing it, so a refusal
  // leaves the previous one in place — pasted or captured, same path.
  async function applyArl(value, okMessage) {
    const r = await api.setSettings({ deezer_arl: value });
    dz = r.deezer || dz;
    arlDraft = "";
    clearDeezerNotice();
    toasts.push(okMessage);
    await refreshDeezerStatus(true);
  }

  async function saveArl() {
    const value = arlDraft.trim();
    if (!value) {
      toasts.push("Collez d'abord un ARL", "error");
      return;
    }
    arlSaving = true;
    try {
      await applyArl(value, "ARL Deezer enregistré et vérifié");
    } catch (e) {
      toasts.push(e?.message || "Échec de l'enregistrement de l'ARL", "error");
    } finally {
      arlSaving = false;
    }
  }

  // Android only: opens Deezer's own login page in a separate WebView and saves
  // the session key it hands back. The password is typed at Deezer and never
  // reaches this app or the server — see lib/nativeDeezer.js.
  async function linkDeezerAccount() {
    arlLinking = true;
    try {
      const arl = await nativeDeezerLogin();
      await applyArl(arl, "Compte Deezer connecté");
    } catch (e) {
      // Backing out of the login screen is not an error worth shouting about.
      if (!e?.cancelled)
        toasts.push(e?.message || "Échec de la connexion à Deezer", "error");
    } finally {
      arlLinking = false;
    }
  }

  async function clearArl() {
    if (!(await confirmDialog({ title: "Revenir à l'ARL du fichier de configuration ?", confirm: "Revenir" }))) return;
    arlSaving = true;
    try {
      const r = await api.setSettings({ deezer_arl: "" });
      dz = r.deezer || dz;
      toasts.push("ARL personnalisé supprimé");
      await refreshDeezerStatus(true);
    } catch (e) {
      toasts.push(e?.message || "Échec de la suppression", "error");
    } finally {
      arlSaving = false;
    }
  }
  // -- keeping the archive complete -----------------------------------------
  // Archiving is event-driven server-side: playing, starring, favoriting an
  // album/playlist/artist or subscribing to a show queues the audio right then.
  // This button is the safety net that sweeps up whatever those events missed.
  // It only ever adds.
  let job = null;
  let jobPolling = false;
  $: jobPct = job?.total ? Math.min(100, (job.done / job.total) * 100) : 0;

  async function startBackfill(scope = "all") {
    try {
      await api.archiveBackfill(scope);
      toasts.push("Archivage lancé — il continue même si vous fermez l'app");
      pollJob();
    } catch (e) {
      toasts.push(e?.message || "Impossible de lancer l'archivage", "error");
    }
  }

  async function pollJob() {
    if (jobPolling) return;
    jobPolling = true;
    try {
      for (;;) {
        const now = await api.archiveStatus();
        if (!alive) return;
        job = now;
        if (!job.running) break;
        await new Promise((r) => setTimeout(r, 1500));
        if (!alive) return;
      }
      if (job && job.total) {
        const bits = [counted(job.archived, "archivé")];
        if (job.unavailable) bits.push(counted(job.unavailable, "indisponible"));
        if (job.failed) bits.push(counted(job.failed, "échec"));
        toasts.push("Archivage terminé : " + bits.join(", "));
      }
      loadStorage();
    } catch {
      /* the job keeps running server-side regardless */
    } finally {
      jobPolling = false;
    }
  }

  // -- migrating the files already on disk (admin) ---------------------------
  // The archive's format changed (no Deezer loudness in the tags, a facts block
  // in the sidecar). The server rewrites the old files in the background, once.
  let mig = null;
  let migPolling = false;

  async function startMigrate() {
    try {
      mig = await api.archiveMigrate();
      toasts.push("Mise à niveau lancée — elle continue même si vous fermez l'app");
      pollMigrate();
    } catch (e) {
      toasts.push(e?.message || "Impossible de lancer la mise à niveau", "error");
    }
  }

  async function pollMigrate() {
    if (migPolling) return;
    migPolling = true;
    try {
      for (;;) {
        const now = await api.archiveMigrateStatus();
        if (!alive) return;
        mig = now;
        if (!mig.running) break;
        await new Promise((r) => setTimeout(r, 2000));
        if (!alive) return;
      }
      toasts.push(
        mig.failed
          ? `Mise à niveau terminée : ${counted(mig.done, "fichier")}, ${counted(mig.failed, "échec")}`
          : `Mise à niveau terminée : ${counted(mig.done, "fichier vérifié", "fichiers vérifiés")}`
      );
    } catch {
      /* the job keeps running server-side regardless */
    } finally {
      migPolling = false;
    }
  }

  // -- archive rules (admin) -------------------------------------------------
  // Which events archive, how much of a favourited artist to take, and the
  // cleanup policy. Saved one field at a time (each control is its own
  // decision) with an optimistic local update so nothing feels laggy.
  let rules = null;
  let rulesMeta = null;
  let rulesSaving = false;

  const EVENT_LABELS = {
    on_play_context: "Lire un titre archive tout son album / sa playlist",
    on_fav_track: "Titre mis en favori",
    on_fav_album: "Album mis en favori",
    on_fav_playlist: "Playlist mise en favori",
    on_fav_artist: "Artiste mis en favori",
    on_playlist_add: "Titre ajouté à une playlist",
    on_podcast: "Nouveau podcast : archivage automatique activé (réglable sur sa page)",
  };
  const SCOPE_LABELS = {
    all: "Toute la discographie",
    releases: "Les N sorties les plus récentes",
    top: "Les N titres les plus écoutés",
  };
  const ORDER_LABELS = {
    oldest_play: "Le plus anciennement écouté",
    least_played: "Le moins écouté",
    largest: "Le plus volumineux",
    oldest: "Le plus anciennement archivé",
  };

  async function loadRules() {
    if (!$user?.admin || !CAN_ADMIN) return;
    try {
      rulesMeta = await api.archiveRules();
      rules = { ...rulesMeta.rules };
    } catch (e) {
      rules = null;
      serverError = serverError || e;
    }
  }

  async function saveRule(key, value) {
    if (!rules) return;
    const previous = rules[key];
    rules = { ...rules, [key]: value }; // optimistic
    rulesSaving = true;
    try {
      const r = await api.setArchiveRules({ [key]: value });
      rules = { ...r.rules };
      if (key.startsWith("clean")) loadCleanup();
    } catch (e) {
      rules = { ...rules, [key]: previous }; // put it back, say why
      toasts.push(e?.message || "Réglage non enregistré", "error");
    } finally {
      rulesSaving = false;
    }
  }

  // -- cleanup (admin) -------------------------------------------------------
  // The one destructive feature in the app: always show what would go before
  // anything goes.
  let cleanup = null;
  let cleaning = false;
  let cleanupOpen = false;

  async function loadCleanup() {
    if (!$user?.admin || !CAN_ADMIN) return;
    try {
      cleanup = await api.cleanupPreview();
    } catch {
      cleanup = null;
    }
  }

  async function runCleanup() {
    if (cleaning) return;
    cleaning = true;
    try {
      const r = await api.runCleanup();
      toasts.push(
        r.deleted
          ? `${counted(r.deleted, "fichier supprimé", "fichiers supprimés")}, ${fmtBytes(r.freed || 0)} libérés`
          : "Rien à libérer : le disque est au-dessus du seuil"
      );
      await Promise.all([loadCleanup(), loadStorage()]);
    } catch (e) {
      toasts.push(e?.message || "Nettoyage impossible", "error");
    } finally {
      cleaning = false;
    }
  }

  // -- storage (admin) -------------------------------------------------------
  let store = null;
  let flushing = false;
  async function loadStorage() {
    if (!$user?.admin || !CAN_ADMIN) return;
    try {
      store = await api.storage();
    } catch (e) {
      store = null;
      serverError = serverError || e;
    }
  }
  $: diskPct =
    store?.disk_total ? Math.min(100, ((store.disk_total - store.disk_free) / store.disk_total) * 100) : 0;

  async function flushCaches() {
    if (flushing) return;
    flushing = true;
    try {
      const r = await api.flushCache();
      toasts.push(`Cache serveur vidé (${fmtBytes(r.freed || 0)} libérés)`);
      await loadStorage();
    } catch (e) {
      toasts.push(e?.message || "Impossible de vider le cache", "error");
    } finally {
      flushing = false;
    }
  }

  // Optimistic: the switch moves at once, and comes back if the save fails.
  async function togglePublicDownload() {
    if (publicDownloadSaving) return;
    const want = !publicDownload;
    publicDownload = want;
    publicDownloadSaving = true;
    try {
      const s = await api.setSettings({ public_download: want });
      publicDownload = s.public_download !== false;
    } catch (e) {
      publicDownload = !want;
      toasts.push(`Réglage non enregistré : ${e?.message || "le serveur ne répond pas"}`, "error");
    } finally {
      publicDownloadSaving = false;
    }
  }

  async function saveQuota() {
    const v = Number(quotaGb);
    // An empty field is null, and Number(null) is 0 — « illimité ».
    if (quotaGb === null || quotaGb === "" || !Number.isFinite(v) || v < 0) {
      toasts.push("Valeur de quota invalide", "error");
      return;
    }
    quotaSaving = true;
    try {
      quotaGb = (await api.setSettings({ upload_quota_gb: v })).upload_quota_gb;
      toasts.push(v === 0 ? "Quota d'upload désactivé (illimité)" : `Quota d'upload réglé à ${quotaGb} Go`);
    } catch {
      toasts.push("Échec de l'enregistrement du quota", "error");
    } finally {
      quotaSaving = false;
    }
  }
  // Reload the list whenever the downloaded set changes (add / remove).
  // …and only where the list or its count is on screen: the read is the whole
  // IndexedDB store, and it ran twice on every mount, whatever the category.
  $: if (tab === "downloads" || sub === "downloads") $downloads, refresh();

  $: qualityLabel = (id) => QUALITIES.find((q) => q.id === id)?.label || id;
  $: cachePct = $playCacheLimit ? Math.min(100, ($playCacheSize / $playCacheLimit) * 100) : 0;

  function setCacheLimit(v) {
    playCacheLimit.set(v);
    enforce(v); // lowering the cap trims the cache right away
  }
  async function wipeCache() {
    await clearPlayCache();
    toasts.push("Cache de lecture vidé");
  }

  async function remove(id, title) {
    await removeTrack(id);
    toasts.push(`« ${title} » retiré des téléchargements`);
  }
  async function wipe() {
    if (!items.length) return;
    if (!(await confirmDialog({ title: "Supprimer tous les titres téléchargés ?", confirm: "Tout supprimer", danger: true }))) return;
    await clearAll();
    toasts.push("Téléchargements supprimés");
  }

  // The sidebar (desktop) is the usual logout entry point, but it's hidden on
  // phones — so Settings carries the only mobile-reachable Déconnexion.
  const logout = () => signOut();
</script>

{#snippet dlRow(m)}
  <div class="row">
    <div class="thumb"><Cover src={m.track?.album?.cover} alt={m.track?.title} size={40} kind="track" fallbackId={trackRef(m.track)} /></div>
    <div class="meta">
      <div class="t">{m.track?.title}</div>
      <div class="a muted">{artistLine(m.track)}</div>
    </div>
    <span class="q-badge">{qualityLabel(m.quality)}</span>
    <span class="sz muted">{fmtBytes(m.size)}</span>
    <button class="rm" on:click={() => remove(m.id, m.track?.title)} aria-label="Retirer"><Icon name="trash" size={17} /></button>
  </div>
{/snippet}

{#if sub === "downloads"}
  <div class="head sub-head">
    <button class="back" on:click={() => (sub = null)} aria-label="Retour aux réglages">
      <Icon name="chevronLeft" size={22} />
    </button>
    <h1>Titres téléchargés</h1>
  </div>

  <section class="card">
    <div class="dl-head">
      <h2>
        Sur cet appareil <span class="count muted">({items.length} · {fmtBytes($downloadsSize)})</span>
      </h2>
      {#if items.length}
        <button class="wipe" on:click={wipe}><Icon name="trash" size={16} /> Tout effacer</button>
      {/if}
    </div>

    <!-- 4 000 downloads must not be 4 000 mounted rows (rule 4): above 60 the
         shared VirtualList keeps only what is on screen, like the Organiser. -->
    <div class="list">
      {#if items.length > 60}
        <VirtualList {items} estimateHeight={52} key={(m) => String(m.id)} let:item>
          {@render dlRow(item)}
        </VirtualList>
      {:else}
        {#each items as m (m.id)}
          {@render dlRow(m)}
        {/each}
      {/if}
    </div>
  </section>
{:else}
<div class="settings" class:wide>
{#if wide || !tab}
<div class="side" in:rise={wide ? { duration: 0 } : {}}>
  <h1 class="side-title">Réglages</h1>
  <div class="field setsearch">
    <Icon name="search" size={16} />
    <input
      use:filterField={{ clear: true }}
      type="search"
      placeholder="Chercher un réglage…"
      aria-label="Chercher un réglage"
      autocomplete="off"
      spellcheck="false"
      bind:value={query}
    />
    {#if query}
      <button class="setsearch-clear" on:click={() => (query = "")} aria-label="Effacer la recherche">
        <Icon name="close" size={14} />
      </button>
    {/if}
  </div>
  <nav class="cats" aria-label="Catégories des réglages">
    {#each groups as g (g.id)}
      <div class="cat-group label-mono">{g.label}</div>
      {#each g.items as c (c.id)}
        <button class="cat" class:sel={tab === c.id} aria-current={tab === c.id ? "page" : undefined} on:click={() => open(c.id)}>
          <span class="cat-ico"><Icon name={c.icon} size={19} /></span>
          <span class="cat-txt">
            <span class="cat-title">{c.label}</span>
          </span>
          {#if !wide}<Icon name="chevronRight" size={18} />{/if}
        </button>
      {/each}
    {/each}
    {#if !groups.length}
      <p class="no-hit muted">Aucun réglage ne porte ce nom.</p>
    {/if}
  </nav>
</div>
{/if}
{#if tab}
<div class="pane" class:admin={tab === "users"} in:rise={wide ? { duration: 0 } : {}}>
{#if !wide}
  <div class="head sub-head">
    <button class="back" on:click={back} aria-label="Retour aux réglages">
      <Icon name="chevronLeft" size={22} />
    </button>
    <h1>{current?.label || ""}</h1>
  </div>
{:else}
  <h2 class="pane-title">{current?.label || SECTIONS.find((x) => x.id === tab)?.label || ""}</h2>
{/if}
<!-- The section's content: keyed on the section, so switching categories
     replaces it and the new one fades in (I1/M7). On a phone the pane itself
     rises above (the two-level list → section move), so the body stays
     still and only one motion plays. -->
{#key tab}
<div class="pane-body" in:fadeIn={wide ? {} : { duration: 0 }}>
{#if tab === "playback"}
  <AudioEffects />
{/if}

{#if tab === "appearance"}
  <AppearanceSettings />
  {#if canCar}
    <section class="card">
      <h2>Mode voiture</h2>
      <button class="save car-open" on:click={openCar}>
        <Icon name="settings" size={16} />
        Ouvrir les réglages du mode voiture
      </button>
    </section>
  {/if}
{/if}

{#if tab === "viz"}
  <VisualizerSettings />
{/if}

{#if tab === "sources"}
  <SourceOrder />
  <MyAccounts />
  <AccessSettings />
{/if}

{#if tab === "lan"}
  <LanSettings />
{/if}

{#if tab === "downloads"}
<section class="card">
  <h2>Qualité de téléchargement par défaut</h2>
  <div class="quality">
    {#each QUALITIES as q}
      <button class="q" class:sel={$downloadQuality === q.id} aria-pressed={$downloadQuality === q.id} on:click={() => downloadQuality.set(q.id)}>
        <span class="qn">{q.label}</span>
        <span class="qh muted">{q.hint}</span>
        {#if $downloadQuality === q.id}<span class="tick"><Icon name="check" size={16} /></span>{/if}
      </button>
    {/each}
  </div>
</section>

<section class="card">
  <h2>Stockage des téléchargements</h2>

  <div class="gauge-txt">
    <span><strong>{fmtBytes($downloadsSize)}</strong> utilisés sur cet appareil</span>
    <span class="muted">{items.length} titre{items.length > 1 ? "s" : ""}</span>
  </div>

  <button class="toggle" role="switch" aria-checked={$offlineOnlyDownloaded} on:click={() => offlineOnlyDownloaded.set(!$offlineOnlyDownloaded)}>
    <span class="tg-txt">
      <span class="tg-title">Hors-ligne : ne lire que les titres téléchargés</span>
    </span>
    <span class="sw" class:on={$offlineOnlyDownloaded}><span class="knob"></span></span>
  </button>
</section>

<section class="card">
  <div class="dl-head">
    <h2>Cache de lecture</h2>
    {#if $playCacheSize > 0}
      <button class="wipe" on:click={wipeCache}><Icon name="trash" size={16} /> Vider</button>
    {/if}
  </div>

  <button class="toggle" role="switch" aria-checked={$prefetchEnabled} on:click={() => prefetchEnabled.set(!$prefetchEnabled)}>
    <span class="tg-txt">
      <span class="tg-title">Précharger les titres suivants</span>
    </span>
    <span class="sw" class:on={$prefetchEnabled}><span class="knob"></span></span>
  </button>

  {#if $prefetchEnabled}
    <div class="ahead">
      <span class="tg-title">Titres préchargés d'avance</span>
      <div class="ahead-row">
        <div class="ahead-slider" style={`--p:${aheadPct.toFixed(4)}`}>
          <span class="ahead-track" aria-hidden="true">
            <span class="ahead-fill"></span>
            <span class="ahead-ticks">
              {#each AHEAD_TICKS as n}<i class:on={n <= aheadShown} style={`left:${(100 * (n - 1)) / (PREFETCH_MAX - 1)}%`}></i>{/each}
            </span>
          </span>
          <input
            type="range"
            min="1"
            max={PREFETCH_MAX}
            step="1"
            value={aheadShown}
            on:input={aheadInput}
            on:change={aheadCommit}
            on:blur={(e) => aheadDraft !== null && aheadCommit(e)}
            aria-label="Nombre de titres préchargés"
            aria-valuetext={titresLabel(aheadShown)}
          />
        </div>
        <span class="ahead-val" aria-hidden="true">{aheadShown}</span>
      </div>
    </div>
  {/if}

  <div class="gauge">
    <div class="bar"><span style={`transform:scaleX(${cachePct / 100})`} class:warn={cachePct > 90}></span></div>
    <div class="gauge-txt">
      <span>{fmtBytes($playCacheSize)} en cache</span>
      <span class="muted">limite {fmtBytes($playCacheLimit)}</span>
    </div>
  </div>

  <div class="limits">
    {#each CACHE_LIMITS as l}
      <button class="lim" class:sel={$playCacheLimit === l.v} aria-pressed={$playCacheLimit === l.v} on:click={() => setCacheLimit(l.v)}>{l.label}</button>
    {/each}
  </div>
</section>

<!-- The downloaded titles are a LIST, potentially thousands of rows: it has no
     business sitting between two settings cards. It gets its own page, reached
     from a row that says what's in it. -->
<button class="subnav" on:click={() => (sub = "downloads")}>
  <span class="sub-txt">
    <span class="sub-title">Titres téléchargés</span>
    <span class="sub-hint muted">
      {items.length} titre{items.length > 1 ? "s" : ""} · {fmtBytes($downloadsSize)} sur cet appareil
    </span>
  </span>
  <Icon name="chevronRight" size={20} />
</button>
{/if}

{#if tab === "account"}
{#if REMOTE}
<section class="card">
  <h2>Contrôle à distance</h2>
  <div class="acct">
    <div class="acct-info">
      <span class="acct-name">Lecteur de {REMOTE.owner}</span>
      <span class="muted acct-sub">{LEVEL_INFO[REMOTE.level].name}{#if REMOTE.device} · {REMOTE.device}{/if}</span>
    </div>
    <button class="logout" on:click={leaveRemote}><Icon name="logOut" size={16} /> Quitter le contrôle</button>
  </div>
  <p class="muted sub">S'applique au lecteur piloté.</p>
</section>
{:else}
<section class="card">
  <h2>Compte</h2>
  <div class="acct">
    <div class="acct-info">
      <span class="acct-name">{$user?.name}</span>
      <span class="muted acct-sub">{$user?.admin ? "Administrateur" : "Utilisateur"}</span>
    </div>
    <button class="logout" on:click={logout}><Icon name="user" size={16} /> Déconnexion</button>
  </div>
</section>
<ServicesSettings />
<SharedLinks />
{/if}
{/if}

{#if tab === "users" && $user?.admin && ADMIN()}
  {#key lazyTry}
    {#await import("../components/AdminUsers.svelte") then { default: AdminUsers }}
      <AdminUsers />
    {:catch e}
      <LoadFailed error={chunkError(e)} inline on:retry={() => lazyTry++} />
    {/await}
  {/key}
{/if}

{#if tab === "server"}
{#if $user?.admin && CAN_ADMIN && serverError}
  <LoadFailed error={serverError} inline on:retry={retryServer} />
{/if}
{#if $user?.admin && CAN_ADMIN}
<section class="card">
  <h2>Archive du serveur</h2>

  {#if job?.running}
    <div class="gauge">
      <div class="bar"><span style={`transform:scaleX(${jobPct / 100})`}></span></div>
      <div class="gauge-txt">
        <span>Archivage en cours… {job.done} / {job.total}</span>
        <span class="muted">
          {counted(job.archived, "archivé")}{job.unavailable ? ` · ${counted(job.unavailable, "indisponible")}` : ""}
        </span>
      </div>
    </div>
    <p class="muted hint">Le serveur continue.</p>
  {:else}
    <div class="arch-btns">
      <button class="save" on:click={() => startBackfill("all")}>
        <Icon name="archive" size={16} /> Tout archiver maintenant
      </button>
      <button class="ghost" on:click={() => startBackfill("favorites")}>Favoris</button>
      <button class="ghost" on:click={() => startBackfill("playlists")}>Playlists</button>
      <button class="ghost" on:click={() => startBackfill("podcasts")}>Podcasts</button>
    </div>
    {#if job && job.total}
      <p class="muted hint">
        Dernier passage&nbsp;: {counted(job.archived, "archivé")}{job.unavailable
          ? `, ${counted(job.unavailable, "indisponible")}`
          : ""}{job.failed ? `, ${counted(job.failed, "échec")}` : ""}.
      </p>
    {/if}
  {/if}

  <h3>Mise à niveau des fichiers</h3>
  {#if mig?.running}
    <div class="gauge">
      <div class="bar"><span class="indeterminate" data-motion="status"></span></div>
      <div class="gauge-txt">
        <span>Mise à niveau en cours… {counted(mig.done, "fichier")}</span>
        <span class="muted">
          {counted(mig.counts?.tags || 0, "étiquette")} · {counted(mig.counts?.bpm || 0, "tempo appris", "tempos appris")}
        </span>
      </div>
    </div>
  {:else}
    <div class="arch-btns">
      <button class="ghost" on:click={startMigrate}>
        <Icon name="refresh" size={16} /> Mettre à niveau les fichiers
      </button>
    </div>
    {#if mig && (mig.done || mig.failed)}
      <p class="muted hint">
        Dernier passage&nbsp;: {counted(mig.done, "fichier")}{mig.failed ? `, ${counted(mig.failed, "échec")}` : ""}.
      </p>
    {/if}
  {/if}

  <h3>Faits complétés par MusicBrainz</h3>
  <EnrichBackfill />

  <h3>Crédits des titres</h3>
  <CreditsBackfill />
</section>
{/if}

{#if $user?.admin && CAN_ADMIN && rules}
<section class="card">
  <h2>Règles d'archivage</h2>

  {#if rulesMeta && !rulesMeta.archive_library}
    <p class="muted hint warn">
      <Icon name="alert" size={14} /> Archivage désactivé côté serveur.
    </p>
  {/if}

  <div class="rules">
    {#each rulesMeta?.events || [] as ev}
      <label class="rule">
        <input
          type="checkbox"
          checked={rules[ev]}
          disabled={rulesSaving}
          on:change={(e) => saveRule(ev, e.currentTarget.checked)}
        />
        <span>{EVENT_LABELS[ev] || ev}</span>
      </label>
    {/each}
  </div>

  <h3>Artiste mis en favori</h3>
  <div class="row">
    <select
      value={rules.artist_scope}
      disabled={rulesSaving || !rules.on_fav_artist}
      on:change={(e) => saveRule("artist_scope", e.currentTarget.value)}
    >
      {#each rulesMeta?.artist_scopes || [] as scope}
        <option value={scope}>{SCOPE_LABELS[scope] || scope}</option>
      {/each}
    </select>
    {#if rules.artist_scope !== "all"}
      <label class="num">
        N&nbsp;=
        <input
          type="number"
          min="1"
          max="1000"
          value={rules.artist_limit}
          disabled={rulesSaving || !rules.on_fav_artist}
          on:change={(e) => saveRule("artist_limit", e.currentTarget.value)}
        />
      </label>
    {/if}
  </div>

  <h3>Chapitres des épisodes</h3>
  <div class="rules">
    <label class="rule">
      <input
        type="checkbox"
        checked={rules.chapters}
        disabled={rulesSaving}
        on:change={(e) => saveRule("chapters", e.currentTarget.checked)}
      />
      <span>
        Lire les chapitres à l'archivage
      </span>
    </label>
    <label class="rule">
      <input
        type="checkbox"
        checked={rules.chapter_urls}
        disabled={rulesSaving}
        on:change={(e) => saveRule("chapter_urls", e.currentTarget.checked)}
      />
      <span>
        Suivre aussi le lien de chapitres du fichier
      </span>
    </label>
  </div>
</section>
{/if}

{#if $user?.admin && CAN_ADMIN}
  {#key lazyTry}
    {#await import("../components/TranscribeSettings.svelte") then { default: TranscribeSettings }}
      <TranscribeSettings />
    {:catch e}
      <LoadFailed error={chunkError(e)} inline on:retry={() => lazyTry++} />
    {/await}
  {/key}
{/if}

{#if $user?.admin && CAN_ADMIN && rules}
<section class="card danger">
  <h2>Nettoyage automatique</h2>

  <label class="rule">
    <input
      type="checkbox"
      checked={rules.clean_on}
      disabled={rulesSaving}
      on:change={(e) => saveRule("clean_on", e.currentTarget.checked)}
    />
    <span>Activer le nettoyage quand le disque se remplit</span>
  </label>

  {#if rules.clean_on}
    <div class="row">
      <label class="num">
        Déclencher sous
        <input
          type="number"
          min="0"
          step="1"
          value={rules.clean_min_free_gb}
          disabled={rulesSaving}
          on:change={(e) => saveRule("clean_min_free_gb", e.currentTarget.value)}
        />
        Go libres
      </label>
      <label class="num">
        Pas écouté depuis
        <input
          type="number"
          min="7"
          max="3650"
          value={rules.clean_stale_days}
          disabled={rulesSaving}
          on:change={(e) => saveRule("clean_stale_days", e.currentTarget.value)}
        />
        jours
      </label>
    </div>
    {#if !rules.clean_min_free_gb}
      <p class="muted hint warn">
        <Icon name="alert" size={14} /> Rien ne sera supprimé.
      </p>
    {/if}

    <h3>Ce qui est protégé</h3>
    <div class="rules">
      <label class="rule">
        <input
          type="checkbox"
          checked={rules.clean_keep_fav}
          disabled={rulesSaving}
          on:change={(e) => saveRule("clean_keep_fav", e.currentTarget.checked)}
        />
        <span>Mes favoris</span>
      </label>
      <label class="rule">
        <input
          type="checkbox"
          checked={rules.clean_keep_playlist}
          disabled={rulesSaving}
          on:change={(e) => saveRule("clean_keep_playlist", e.currentTarget.checked)}
        />
        <span>Les titres présents dans une playlist</span>
      </label>
      <label class="rule">
        <input
          type="checkbox"
          checked={rules.clean_keep_podcast}
          disabled={rulesSaving}
          on:change={(e) => saveRule("clean_keep_podcast", e.currentTarget.checked)}
        />
        <span>
          Les épisodes de podcast
        </span>
      </label>
    </div>

    <h3>Priorité de suppression</h3>
    <select
      value={rules.clean_order}
      disabled={rulesSaving}
      on:change={(e) => saveRule("clean_order", e.currentTarget.value)}
    >
      {#each rulesMeta?.cleanup_orders || [] as order}
        <option value={order}>{ORDER_LABELS[order] || order}</option>
      {/each}
    </select>

    <div class="clean-foot">
      <button class="ghost" on:click={loadCleanup}>
        <Icon name="refresh" size={16} /> Prévisualiser
      </button>
      <button class="wipe" on:click={runCleanup} disabled={cleaning || !cleanup?.needed_bytes}>
        <Icon name="trash" size={16} /> {cleaning ? "Nettoyage…" : "Libérer maintenant"}
      </button>
    </div>

    {#if cleanup}
      <p class="muted hint">
        {#if cleanup.needed_bytes}
          Il manque <strong>{fmtBytes(cleanup.needed_bytes)}</strong> pour
          revenir au seuil&nbsp;; {counted(cleanup.tracks.length, "titre partirait", "titres partiraient")},
          soit {fmtBytes(cleanup.would_free)}.
        {:else}
          Le disque est au-dessus du seuil&nbsp;: rien ne sera supprimé.
          {counted(cleanup.eligible, "titre serait éligible", "titres seraient éligibles")} si nécessaire.
        {/if}
      </p>
      {#if cleanup.tracks.length}
        <ul class="cand">
          {#each cleanup.tracks.slice(0, 12) as t}
            <li>
              <span class="ct">{t.title}</span>
              <span class="ca muted">{t.artist}</span>
              <span class="cb muted">{fmtBytes(t.bytes)}</span>
            </li>
          {/each}
        </ul>
      {/if}
    {/if}
  {/if}
</section>
{/if}

{#if $user?.admin && CAN_ADMIN && store}
  <section class="card">
    <div class="dl-head">
      <h2>Stockage serveur</h2>
      <button class="wipe" on:click={flushCaches} disabled={flushing}>
        <Icon name="trash" size={16} /> {flushing ? "Vidage…" : "Vider le cache"}
      </button>
    </div>

    <div class="gauge">
      <div class="bar"><span style={`transform:scaleX(${diskPct / 100})`} class:warn={diskPct > 90}></span></div>
      <div class="gauge-txt">
        <span><strong>{fmtBytes(store.disk_free)}</strong> libres sur le disque d'archives</span>
        <span class="muted">{fmtBytes(store.disk_total)} au total</span>
      </div>
    </div>

    <div class="stats">
      <div class="stat">
        <span class="sv">{fmtBytes(store.archive_bytes)}</span>
        <span class="sl muted">Archive</span>
      </div>
      <div class="stat">
        <span class="sv">{store.tracks_archived} / {store.tracks_total}</span>
        <span class="sl muted">Titres archivés</span>
      </div>
      <div class="stat">
        <span class="sv">{fmtBytes(store.transcode_bytes)}</span>
        <span class="sl muted">Cache transcodage</span>
      </div>
      <div class="stat">
        <span class="sv">{fmtBytes(store.cache_bytes)}</span>
        <span class="sl muted">Cache images</span>
      </div>
    </div>
    {#if store.archive_dir}
      <p class="muted hint path">{store.archive_dir}</p>
    {/if}
  </section>
{/if}

{/if}

{#if tab === "discovery"}
<section class="card">
  <h2>Découverte</h2>
  <DiscoverySlider bare />
</section>

{#if CAN_KEEP}<DislikedTracks />{/if}

{#if $user?.admin && CAN_ADMIN && !rel && relError}
  <LoadFailed error={relError} inline on:retry={loadReleases} />
{/if}
{#if $user?.admin && CAN_ADMIN && rel}
  <section class="card">
    <h2>Nouveautés</h2>
    <label class="rule">
      <input type="checkbox" checked={rel.on} disabled={relSaving} on:change={(e) => saveReleases("on", e.currentTarget.checked, backTo(e.currentTarget, "checked", "on"))} />
      <span>Vérifier les nouveautés automatiquement</span>
    </label>
    {#if rel.on}
      <div class="rel-grid">
        <label class="rel-field">
          <span>Vérifier toutes les</span>
          <span class="rel-input"><input type="number" min="1" max="168" value={rel.every} disabled={relSaving} on:change={(e) => saveReleases("every", e.currentTarget.value, backTo(e.currentTarget, "value", "every"))} /> h</span>
        </label>
        <label class="rel-field">
          <span>Plus écoutés suivis par personne</span>
          <span class="rel-input"><input type="number" min="0" max="200" value={rel.listened} disabled={relSaving} on:change={(e) => saveReleases("listened", e.currentTarget.value, backTo(e.currentTarget, "value", "listened"))} /></span>
        </label>
        <label class="rel-field">
          <span>Artistes proches par favori</span>
          <span class="rel-input"><input type="number" min="0" max="5" value={rel.close} disabled={relSaving} on:change={(e) => saveReleases("close", e.currentTarget.value, backTo(e.currentTarget, "value", "close"))} /></span>
        </label>
        <label class="rel-field">
          <span>Sorties des derniers</span>
          <span class="rel-input"><input type="number" min="7" max="365" value={rel.window} disabled={relSaving} on:change={(e) => saveReleases("window", e.currentTarget.value, backTo(e.currentTarget, "value", "window"))} /> jours</span>
        </label>
      </div>
    {/if}
    <div class="rel-foot">
      <button class="ghost-btn" on:click={checkReleases} disabled={rel.running}>
        <Icon name="refresh" size={16} /> {rel.running ? "Vérification…" : "Vérifier maintenant"}
      </button>
      <span class="muted hint">
        {rel.watched} artistes suivis (dont {rel.favourites} favoris) · {rel.releases} sorties connues
        {#if rel.last_run}<br />Dernière vérification {new Date(rel.last_run).toLocaleString("fr-FR", { dateStyle: "short", timeStyle: "short" })}{/if}
      </span>
    </div>
    {#if rel.last_error}<p class="muted hint warn"><Icon name="alert" size={14} /> {rel.last_error}</p>{/if}
  </section>

  <section class="card">
    <h2>Sources de découverte</h2>
    <label class="rule">
      <input type="checkbox" checked={rel.ext !== false} disabled={relSaving} on:change={(e) => saveReleases("ext", e.currentTarget.checked, backTo(e.currentTarget, "checked", "ext"))} />
      <span>Artistes proches selon ListenBrainz et MusicBrainz</span>
    </label>
    <div class="arl-row">
      <input
        class="arl-input"
        type="password"
        autocomplete="off"
        spellcheck="false"
        aria-label="Clé API Last.fm"
        placeholder={rel.lastfm ? "Clé API Last.fm enregistrée" : "Clé API Last.fm (facultative)"}
        bind:value={lastfmDraft}
        on:keydown={(e) => e.key === "Enter" && saveLastfm()}
      />
      <button class="save" on:click={saveLastfm} disabled={relSaving || !lastfmDraft.trim()}>Enregistrer</button>
    </div>
    {#if rel.lastfm}
      <button class="ghost danger" on:click={() => saveReleases("lastfm_key", "")} disabled={relSaving}>
        <Icon name="trash" size={16} /> Oublier la clé Last.fm
      </button>
    {/if}
    {#if rel.found?.listenbrainz || rel.found?.lastfm}
      <p class="muted hint">
        {[
          rel.found.listenbrainz ? `${rel.found.listenbrainz} artiste${rel.found.listenbrainz > 1 ? "s" : ""} trouvé${rel.found.listenbrainz > 1 ? "s" : ""} via ListenBrainz` : "",
          rel.found.lastfm ? `${rel.found.lastfm} via Last.fm` : "",
        ].filter(Boolean).join(" · ")}
      </p>
    {/if}
    {#if rel.ext_error}<p class="muted hint warn fail"><Icon name="alert" size={14} /> {rel.ext_error}</p>{/if}
  </section>
{/if}

{/if}

{#if tab === "sources"}
{#if $user?.admin && CAN_ADMIN && dz}
  <section class="card">
    <h2>Compte Deezer (ARL)</h2>

    <div class="arl-state">
      <span class="pill" class:ok={dzStatus?.ok} class:bad={dzStatus && !dzStatus.ok}>
        <span class="pdot"></span>
        {#if dzChecking}Vérification…
        {:else if dzStatus?.ok}Connecté{dzStatus.account ? ` — ${dzStatus.account}` : ""}
        {:else if dzStatus?.reason === "arl"}ARL invalide ou expiré
        {:else if dzStatus?.reason === "network"}Deezer injoignable
        {:else if dzStatus?.reason === "disabled"}Proxy Deezer désactivé
        {:else}État inconnu{/if}
      </span>
      <span class="muted arl-src">
        {#if dz.arl_set}
          ARL actif {dz.arl_hint ?? ""} · source&nbsp;:
          {dz.arl_source === "database" ? "saisi ici" : "configuration serveur"}
        {:else}
          Aucun ARL configuré
        {/if}
      </span>
      <button class="ghost" on:click={() => refreshDeezerStatus(true)} disabled={dzChecking}>
        <Icon name="refresh" size={16} /> Tester
      </button>
    </div>

    {#if canLinkDeezer}
      <button class="save link-dz" on:click={linkDeezerAccount} disabled={arlLinking}>
        <Icon name="user" size={16} />
        {arlLinking ? "Connexion en cours…" : "Se connecter avec mon compte Deezer"}
      </button>
      <div class="or"><span>ou coller un ARL</span></div>
    {/if}

    <div class="arl-row">
      <input
        class="arl-input"
        type="password"
        autocomplete="off"
        spellcheck="false"
        placeholder="Coller le nouvel ARL…"
        bind:value={arlDraft}
        on:keydown={(e) => e.key === "Enter" && saveArl()}
      />
      <button class="save" on:click={saveArl} disabled={arlSaving || !arlDraft.trim()}>
        {arlSaving ? "Vérification…" : "Enregistrer"}
      </button>
    </div>
    {#if dz.arl_source === "database"}
      <button class="ghost danger" on:click={clearArl} disabled={arlSaving}>
        <Icon name="trash" size={16} /> Revenir à l'ARL du serveur
      </button>
    {/if}
  </section>
{:else if $user?.admin && CAN_ADMIN && dzError}
  <LoadFailed error={dzError} inline on:retry={loadSettings} />
{/if}

{/if}

{#if tab === "server"}
{#if $user?.admin && CAN_ADMIN && quotaLoaded}
  <section class="card">
    <h2>Quota d'upload (utilisateurs non-admin)</h2>
    <div class="quota-row">
      <input class="quota-input" type="number" min="0" step="1" bind:value={quotaGb} />
      <span class="muted">Go / utilisateur</span>
      <button class="save" on:click={saveQuota} disabled={quotaSaving}>
        {quotaSaving ? "Enregistrement…" : "Enregistrer"}
      </button>
    </div>
  </section>

  <section class="card">
    <h2>Liens publics</h2>
    <button
      class="toggle"
      role="switch"
      aria-checked={publicDownload}
      aria-busy={publicDownloadSaving}
      on:click={togglePublicDownload}
    >
      <span class="tg-txt">
        <span class="tg-title">Téléchargement depuis les liens publics</span>
      </span>
      <span class="sw" class:on={publicDownload}><span class="knob"></span></span>
    </button>
  </section>
{/if}

{/if}

{#if tab === "help"}
<section class="card">
  <h2>Recharger l'application</h2>
  <HardReload />
</section>

<section class="card">
  <h2>Diagnostic</h2>
  <label class="dbg-toggle">
    <input type="checkbox" checked={$logsEnabled} on:change={(e) => logsEnabled.set(e.target.checked)} />
    <span>Enregistrer le journal</span>
  </label>
  {#if $logsEnabled}
    <p class="muted sub logline">
      {logLines} ligne{logLines > 1 ? "s" : ""} enregistrée{logLines > 1 ? "s" : ""}.
    </p>
    <div class="logbtns">
      <button class="save" on:click={saveLog} disabled={!logLines}>
        <Icon name="download" size={16} /> Télécharger (.txt)
      </button>
      <button class="ghost" on:click={copyLogToClipboard} disabled={!logLines}>
        <Icon name="share" size={16} /> {copied ? "Copié" : "Copier"}
      </button>
      <button class="ghost" on:click={wipeLog} disabled={!logLines}>
        <Icon name="trash" size={16} /> Vider
      </button>
    </div>
  {/if}
</section>
{/if}
</div>
{/key}
</div>
{/if}
</div>
{/if}

<style>
  .head h1 {
    margin-bottom: 18px;
  }
  /* -- sub-page ---------------------------------------------------------- */
  .sub-head {
    display: flex;
    align-items: center;
    gap: 6px;
  }
  .back {
    display: grid;
    place-items: center;
    width: 38px;
    height: 38px;
    margin-bottom: 18px;
    border-radius: 50%;
    color: var(--text-dim);
  }
  .back:hover {
    background: var(--bg-hover);
    color: var(--text);
  }
  .subnav {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
    text-align: left;
    padding: 15px 18px;
    margin-bottom: 16px;
    border-radius: var(--r-card);
    border: 1px solid var(--ln);
    background: var(--s1);
    color: var(--dim);
  }
  .subnav:hover {
    background: var(--s2);
    color: var(--tx);
  }
  .sub-txt {
    display: flex;
    flex-direction: column;
    gap: 2px;
    flex: 1;
    min-width: 0;
  }
  .sub-title {
    font-weight: 700;
    font-size: 1.05rem;
    color: var(--tx);
  }
  .sub-hint {
    font-size: 0.83rem;
  }
  /* -- the menu --------------------------------------------------------- */
  /* A phone: the list IS the screen, one row per category with what it holds
     said under its name (rows of at least 56 px, Material's list item). A
     desktop: a 200 px column of names, sticky, beside the open category —
     DESIGN §6, the prototype's grid is 200px | contenu (760 max). */
  .side {
    min-width: 0;
  }
  .wide .side {
    position: sticky;
    /* 16 px from the scrollport's top edge: close enough to the page's own
       margin that the title does not look like it is sliding away. */
    top: 16px;
    /* A sticky column taller than the window would hide its last rows for
       good (the footer's 88 px are not part of <main>'s scrollport, so take
       them off the height): nine rows and three group labels reach ~560 px. */
    max-height: calc(100vh - var(--player-h) - 32px);
    overflow-y: auto;
    /* the scrollbar sits beside the content, not over it */
    padding-right: 2px;
  }
  /* On a short window the menu would only be reachable through its own
     scrollbar (a wheel trapped in the column): let it scroll with the page. */
  @media (max-height: 660px) {
    .wide .side {
      position: static;
      max-height: none;
      overflow: visible;
    }
  }
  .side-title {
    font-size: 36px;
    letter-spacing: -0.03em;
    margin: 0 0 12px;
  }
  .setsearch {
    width: 100%;
    height: 40px;
    margin-bottom: 14px;
    color: var(--dim);
  }
  .setsearch:focus-within {
    border-color: var(--btn);
  }
  .setsearch input {
    flex: 1;
    min-width: 0;
    height: 100%;
    padding: 0;
    border: none;
    background: none;
    color: var(--tx);
    font-size: 14px;
  }
  .setsearch input:focus-visible {
    /* the pill is the focus ring (border above): a second outline inside it
       drew a doubled box around the caret. */
    outline: none;
  }
  .setsearch input::placeholder {
    color: var(--dim);
    opacity: 1;
  }
  /* Chrome draws its own × in a search field, in a colour no theme owns. */
  .setsearch input::-webkit-search-cancel-button {
    display: none;
  }
  .setsearch-clear {
    display: grid;
    place-items: center;
    flex: none;
    width: 22px;
    height: 22px;
    border-radius: 50%;
    background: var(--s2);
    color: var(--dim);
  }
  .setsearch-clear:hover {
    color: var(--tx);
  }
  .cats {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .cat-group {
    padding: 16px 12px 4px;
  }
  .cat-group:first-child {
    padding-top: 2px;
  }
  .no-hit {
    padding: 10px 12px;
    font-size: 13px;
    line-height: 1.45;
  }
  .cat {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
    min-height: 56px;
    padding: 10px 12px;
    border-radius: 10px;
    text-align: left;
    color: var(--tx);
  }
  .cat:hover {
    background: var(--s2);
  }
  /* --btn, not --ac: on Papier the accent is lemon, and a lemon glyph on a
     lemon-tinted chip was a 1.2:1 outline. --btn is the accent's ink in every
     theme (Encre lemon, Papier ink, Pochette the sleeve's colour). */
  .cat-ico {
    flex: none;
    display: grid;
    place-items: center;
    width: 38px;
    height: 38px;
    border-radius: 11px;
    background: color-mix(in srgb, var(--btn) 16%, transparent);
    color: var(--btn);
  }
  .cat-txt {
    display: flex;
    flex-direction: column;
    gap: 3px;
    flex: 1;
    min-width: 0;
  }
  .cat-title {
    font-weight: 700;
    font-size: 1rem;
    color: var(--tx);
  }
  /* The desktop menu is the prototype's: names only, 38 px rows, the open one
     on the accent pill. At 200 px an icon chip plus a label left ~110 px for
     the words ("Téléchargements" wrapped). */
  .wide {
    display: grid;
    grid-template-columns: 200px minmax(0, 1fr);
    gap: 32px;
    align-items: start;
  }
  .wide .cat {
    min-height: 38px;
    padding: 0 12px;
    font-size: 14px;
    font-weight: 500;
  }
  .wide .cat-ico {
    display: none;
  }
  .wide .cat.sel {
    background: var(--ac);
    color: var(--onac);
  }
  .wide .cat.sel .cat-title {
    color: var(--onac);
    font-weight: 700;
  }
  .pane {
    min-width: 0;
    max-width: 760px;
  }
  .pane.admin {
    max-width: 1100px;
  }
  .pane-title {
    font-family: var(--font-display);
    font-size: 32px;
    font-weight: 700;
    letter-spacing: -0.02em;
    line-height: 1.1;
    margin: 0 0 16px;
  }
  /* Below the desktop grid the title is the phone's 32 px on both screens —
     the list and the category it opens (the global h1 is 44 between 641 and
     899, which made the two screens disagree). */
  @media (max-width: 899px) {
    .side-title,
    .head h1 {
      font-size: 32px;
    }
    /* A category's own header on a phone: the back circle and the title share
       one baseline. The 18 px margin under .back (it aligns the button with a
       title set at 44) pulled the circle 9 px above the 32 px title. */
    .sub-head {
      gap: 8px;
      margin-bottom: 14px;
    }
    .sub-head .back {
      margin-bottom: 0;
    }
    .sub-head h1 {
      margin: 0;
    }
  }
  /* A finger needs 44 px on the search field too (DESIGN §10). */
  @media (pointer: coarse) {
    .setsearch {
      height: 44px;
    }
    .back {
      width: 44px;
      height: 44px;
    }
  }
  .acct {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
  }
  .acct-info {
    display: flex;
    flex-direction: column;
  }
  .acct-name {
    font-weight: 700;
  }
  .acct-sub {
    font-size: 0.82rem;
  }
  .logout {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    padding: 9px 15px;
    border-radius: 999px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text);
    font-weight: 600;
    font-size: 0.9rem;
  }
  .logout:hover {
    border-color: var(--btn);
    color: var(--btn);
  }
  .card {
    background: var(--s1);
    border: 1px solid var(--ln);
    border-radius: var(--r-card);
    padding: 22px;
    margin-bottom: 16px;
  }
  /* A card's title is interface text (16 px / 600), not the display face:
     inside a 22 px card a 24 px masthead shouted over the setting it named. */
  .card h2 {
    /* The page's h2 margin (1.5em above) doubled the card's own padding over
       the title: 36 px above it against 22 at the sides. */
    margin: 0 0 8px;
    font-family: var(--font-body);
    font-size: 16px;
    font-weight: 600;
    letter-spacing: 0;
    line-height: 1.3;
  }
  .quota-row {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
  }
  .quota-input {
    width: 90px;
    padding: 9px 12px;
    border-radius: 10px;
    border: 1px solid var(--bg-hover);
    background: var(--bg);
    color: var(--text);
    font-weight: 600;
    font-size: 0.95rem;
  }
  .save {
    padding: 9px 16px;
    border-radius: 999px;
    background: var(--btn);
    color: var(--onbtn);
    font-weight: 600;
    font-size: 0.9rem;
  }
  .save:disabled {
    opacity: 0.6;
    cursor: default;
  }
  .car-open {
    display: inline-flex;
    align-items: center;
    gap: 8px;
  }
  .sub {
    font-size: 0.85rem;
    margin: 4px 0 14px;
  }
  /* -- archive rules & cleanup -------------------------------------------- */
  .card h3 {
    font-size: 0.9rem;
    font-weight: 700;
    margin: 20px 0 6px;
    color: var(--text);
  }
  .card h3:first-of-type {
    margin-top: 22px;
  }
  .rules {
    display: grid;
    gap: 2px;
    margin: 4px 0;
  }
  .rule {
    display: flex;
    align-items: center;
    gap: 11px;
    padding: 9px 10px;
    margin: 0 -10px;
    border-radius: 10px;
    cursor: pointer;
    font-size: 0.9rem;
    line-height: 1.35;
  }
  .rule:hover {
    background: var(--bg);
  }
  .rule input[type="checkbox"] {
    flex: none;
    width: 17px;
    height: 17px;
    accent-color: var(--accent);
    cursor: pointer;
  }
  .rule input:disabled {
    cursor: default;
  }
  @media (pointer: coarse) {
    .rule {
      min-height: 44px;
    }
  }
  .row {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    margin-top: 6px;
  }
  .row select,
  .card > select {
    padding: 9px 12px;
    border-radius: 10px;
    border: 1px solid var(--bg-hover);
    background: var(--bg);
    color: var(--text);
    font-weight: 600;
    font-size: 0.9rem;
    max-width: 100%;
  }
  .num {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    font-size: 0.88rem;
    color: var(--text-dim);
  }
  .num input {
    width: 82px;
    padding: 9px 12px;
    border-radius: 10px;
    border: 1px solid var(--bg-hover);
    background: var(--bg);
    color: var(--text);
    font-weight: 600;
    font-size: 0.9rem;
    font-variant-numeric: tabular-nums;
  }
  .note {
    color: var(--text-dim);
    font-style: normal;
    font-size: 0.82rem;
  }
  .warn {
    display: flex;
    align-items: center;
    gap: 7px;
    color: var(--btn);
  }
  .warn.fail {
    color: var(--accent-2);
  }
  .card.danger {
    border: 1px solid color-mix(in srgb, var(--accent-2) 30%, transparent);
  }
  .clean-foot {
    display: flex;
    gap: 12px;
    align-items: center;
    flex-wrap: wrap;
    margin-top: 18px;
  }
  .clean-foot .ghost,
  .clean-foot .wipe {
    display: inline-flex;
    align-items: center;
    gap: 7px;
  }
  .clean-foot .wipe:disabled {
    opacity: 0.45;
    cursor: default;
  }
  .cand {
    list-style: none;
    margin: 10px 0 0;
    padding: 0;
    display: grid;
    gap: 1px;
    font-size: 0.85rem;
  }
  .cand li {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 0.8fr) auto;
    gap: 12px;
    align-items: baseline;
    padding: 7px 10px;
    margin: 0 -10px;
    border-radius: 8px;
  }
  .cand li:nth-child(odd) {
    background: var(--bg);
  }
  .ct,
  .ca {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .cb {
    font-variant-numeric: tabular-nums;
  }

  /* -- archive & storage -------------------------------------------------- */
  .arch-btns {
    display: flex;
    gap: 10px;
    flex-wrap: wrap;
    align-items: center;
  }
  .arch-btns .save {
    display: inline-flex;
    align-items: center;
    gap: 8px;
  }
  .stats {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
    gap: 10px;
    margin-top: 14px;
  }
  .stat {
    display: flex;
    flex-direction: column;
    gap: 3px;
    padding: 12px 14px;
    border-radius: 10px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
  }
  .sv {
    font-weight: 800;
    font-size: 1.05rem;
    font-variant-numeric: tabular-nums;
  }
  .sl {
    font-size: 0.78rem;
  }
  .path {
    margin-top: 12px;
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    font-size: 0.76rem;
    word-break: break-all;
  }

  /* -- prefetch depth --------------------------------------------------- */
  /* Its own band between two rules: the cache gauge below is a bar too, and
     must not read as the slider's track. */
  .ahead {
    margin: 14px 0 16px;
    padding: 14px 0 8px;
    border-top: 1px solid var(--bg-hover);
    border-bottom: 1px solid var(--bg-hover);
  }
  .ahead-row {
    display: flex;
    align-items: center;
    gap: 14px;
    margin-top: 4px;
  }
  .ahead-val {
    flex: none;
    min-width: 2ch;
    text-align: right;
    font-size: 1.4rem;
    font-weight: 800;
    line-height: 1;
    color: var(--btn);
    font-variant-numeric: tabular-nums;
  }
  /* A native range (keyboard, screen readers, a touch that scrolls the page
     vertically) over a painted track: the track runs between the thumb's two
     extreme centres, so the fill and the ten ticks land under the thumb. */
  .ahead-slider {
    position: relative;
    flex: 1;
    min-width: 0;
    height: 44px;
  }
  .ahead-track {
    position: absolute;
    left: 11px;
    right: 11px;
    top: 50%;
    height: 8px;
    border-radius: 4px;
    background: var(--bg);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tx) 14%, transparent);
    transform: translateY(-50%);
    pointer-events: none;
  }
  .ahead-fill {
    position: absolute;
    left: 0;
    top: 0;
    bottom: 0;
    width: 100%;
    border-radius: 4px;
    background: var(--accent);
    transform: scaleX(var(--p, 0));
    transform-origin: 0 50%;
  }
  .ahead-ticks {
    position: absolute;
    inset: 0;
  }
  .ahead-ticks i {
    position: absolute;
    top: 50%;
    width: 4px;
    height: 4px;
    border-radius: 50%;
    background: color-mix(in srgb, var(--tx) 32%, transparent);
    transform: translate(-50%, -50%);
  }
  .ahead-ticks i.on {
    background: color-mix(in srgb, var(--onac, #000) 55%, transparent);
  }
  .ahead-slider input {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    margin: 0;
    padding: 0;
    background: transparent;
    -webkit-appearance: none;
    appearance: none;
    cursor: pointer;
    touch-action: pan-y;
  }
  .ahead-slider input::-webkit-slider-runnable-track {
    height: 100%;
    background: transparent;
  }
  .ahead-slider input::-moz-range-track {
    background: transparent;
  }
  .ahead-slider input::-webkit-slider-thumb {
    -webkit-appearance: none;
    width: 22px;
    height: 22px;
    margin-top: 11px;
    border-radius: 50%;
    background: var(--accent);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.32);
  }
  .ahead-slider input::-moz-range-thumb {
    width: 22px;
    height: 22px;
    border: none;
    border-radius: 50%;
    background: var(--accent);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.32);
  }
  .ahead-slider input:focus-visible {
    outline: none;
  }
  .ahead-slider input:focus-visible::-webkit-slider-thumb {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }
  .ahead-slider input:focus-visible::-moz-range-thumb {
    outline: 2px solid var(--accent);
    outline-offset: 2px;
  }

  /* -- Deezer credential ---------------------------------------------- */
  .arl-state {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    margin-bottom: 14px;
  }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 6px 13px;
    border-radius: 999px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    /* The local surface is the page, not the global .pill's --btn; without
       this it inherited --onbtn and painted ink on ink. */
    color: var(--tx);
    font-size: 0.85rem;
    font-weight: 600;
  }
  .pdot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: var(--text-dim);
  }
  .pill.ok .pdot {
    background: #3fbf6a;
  }
  .pill.bad {
    border-color: rgba(255, 0, 146, 0.45);
  }
  .pill.bad .pdot {
    background: var(--accent-2);
  }
  .arl-src {
    font-size: 0.83rem;
  }
  .arl-state .ghost {
    margin-left: auto;
  }
  .link-dz {
    display: inline-flex;
    align-items: center;
    gap: 9px;
    padding: 11px 20px;
  }
  .link-hint {
    margin: 10px 0 0;
  }
  /* Separator between the one-tap flow and the manual paste below it. */
  .or {
    display: flex;
    align-items: center;
    gap: 12px;
    margin: 18px 0 14px;
    color: var(--text-dim);
    font-size: 0.78rem;
    text-transform: uppercase;
    letter-spacing: 0.08em;
  }
  .or::before,
  .or::after {
    content: "";
    flex: 1;
    height: 1px;
    background: var(--bg-hover);
  }
  .arl-row {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
  }
  .arl-input {
    flex: 1;
    min-width: 220px;
    padding: 9px 12px;
    border-radius: 10px;
    border: 1px solid var(--bg-hover);
    background: var(--bg);
    color: var(--text);
    font-size: 0.95rem;
    letter-spacing: 0.04em;
  }
  .arl-input:focus {
    outline: none;
    border-color: var(--btn);
  }
  .ghost.danger {
    margin-top: 12px;
  }
  .ghost.danger:hover:not(:disabled) {
    color: var(--btn);
    border-color: var(--btn);
  }
  .dbg-toggle {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    cursor: pointer;
    font-weight: 600;
    user-select: none;
  }
  .dbg-toggle input {
    width: 18px;
    height: 18px;
    accent-color: var(--accent);
    cursor: pointer;
  }
  .logline {
    margin: 14px 0 12px;
  }
  .logbtns {
    display: flex;
    gap: 10px;
    flex-wrap: wrap;
  }
  .logbtns .save,
  .ghost {
    display: inline-flex;
    align-items: center;
    gap: 7px;
  }
  .ghost {
    padding: 9px 16px;
    border-radius: 999px;
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.9rem;
  }
  .ghost:hover:not(:disabled) {
    color: var(--text);
    border-color: var(--text-dim);
  }
  .ghost:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .quality {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(180px, 1fr));
    gap: 8px;
  }
  .q {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 1px;
    padding: 10px 12px;
    border-radius: 10px;
    border: 1px solid var(--bg-hover);
    background: var(--bg);
    position: relative;
    text-align: left;
  }
  .q.sel {
    border-color: var(--btn);
  }
  .qn {
    font-weight: 700;
  }
  .qh {
    font-size: 0.72rem;
  }
  .tick {
    position: absolute;
    top: 10px;
    right: 10px;
    color: var(--btn);
  }
  .gauge {
    margin-bottom: 14px;
  }
  .bar {
    height: 8px;
    border-radius: 4px;
    background: var(--bg-hover);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    width: 100%;
    background: var(--accent);
    /* I8: a job's progress is a paint, not a layout — scaleX on a full-width
       element, one curve, linear so the bar reads as steady progress. */
    transform-origin: left center;
    transition: transform var(--dur-base) linear;
  }
  .bar span.warn {
    background: var(--accent-2);
  }
  .bar span.indeterminate {
    width: 35%;
    transform: none;
    animation: bar-slide 1.4s ease-in-out infinite;
    transition: none;
  }
  @keyframes bar-slide {
    from {
      transform: translateX(-100%);
    }
    to {
      transform: translateX(300%);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bar span.indeterminate {
      animation: none;
      width: 100%;
      opacity: 0.5;
    }
  }
  .gauge-txt {
    display: flex;
    justify-content: space-between;
    font-size: 0.85rem;
    margin-top: 6px;
  }
  .limits {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }
  .lim {
    padding: 7px 14px;
    border-radius: 999px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.85rem;
  }
  .lim.sel {
    background: var(--btn);
    color: var(--onbtn);
    border-color: transparent;
  }
  .toggle {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 16px;
    width: 100%;
    text-align: left;
    padding: 4px 0 16px;
  }
  .tg-txt {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .tg-title {
    font-weight: 600;
  }
  .tg-hint {
    font-size: 0.78rem;
  }
  .sw {
    flex: none;
    width: 44px;
    height: 26px;
    border-radius: 999px;
    background: var(--s2);
    /* The off track sat 1.2:1 from its card: the ring is what makes the
       switch a control before its knob is read. */
    border: 1px solid var(--dim);
    position: relative;
    transition:
      background var(--dur-instant) var(--ease-standard),
      border-color var(--dur-instant) var(--ease-standard);
  }
  .sw.on {
    background: var(--btn);
    border-color: var(--btn);
  }
  .knob {
    position: absolute;
    top: 3px;
    left: 3px;
    width: 20px;
    height: 20px;
    border-radius: 50%;
    background: var(--tx);
    transition:
      transform var(--dur-instant) var(--ease-standard),
      background var(--dur-instant) var(--ease-standard);
  }
  /* --btn/--onbtn is the one accent pair guaranteed in every theme: Papier's
     ink track needs its cream knob, not --onac (ink on ink). */
  .sw.on .knob {
    background: var(--onbtn);
    transform: translateX(16px);
  }

  /* Reduced motion keeps the STATE and drops the displacement (M14): the knob
     is where it belongs at once, the track's colour still fades. */
  @media (prefers-reduced-motion: reduce) {
    .knob {
      transition: none;
    }
  }
  .dl-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
  }
  .count {
    white-space: nowrap;
    font-weight: 400;
    font-size: 0.9rem;
  }
  .wipe {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    flex-shrink: 0;
    white-space: nowrap;
    color: var(--text-dim);
    font-size: 0.85rem;
  }
  .wipe:hover {
    color: var(--btn);
  }
  .hint {
    margin-top: 8px;
    font-size: 0.85rem;
  }
  .list {
    display: flex;
    flex-direction: column;
    margin-top: 8px;
  }
  .row {
    display: grid;
    grid-template-columns: 40px 1fr auto auto 32px;
    align-items: center;
    gap: 12px;
    padding: 6px 4px;
    border-radius: 8px;
  }
  .row:hover {
    background: var(--bg-hover);
  }
  .thumb {
    width: 40px;
  }
  .meta {
    min-width: 0;
  }
  .t {
    font-weight: 600;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .a {
    font-size: 0.82rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .q-badge {
    font-size: 0.72rem;
    font-weight: 700;
    color: var(--text-dim);
    border: 1px solid var(--bg-hover);
    border-radius: 6px;
    padding: 2px 7px;
  }
  .sz {
    font-size: 0.82rem;
    font-variant-numeric: tabular-nums;
  }
  .rm {
    color: var(--text-dim);
    display: flex;
    justify-content: center;
  }
  .rm:hover {
    color: var(--btn);
  }
  .rel-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(190px, 1fr));
    gap: 12px;
    margin: 14px 0 4px;
  }
  .rel-field {
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 12px 14px;
    border-radius: 12px;
    background: var(--bg-hover);
    font-size: 0.85rem;
    color: var(--text-dim);
  }
  .rel-input {
    margin-top: auto;
    display: flex;
    align-items: center;
    gap: 8px;
    color: var(--text);
  }
  .rel-input input {
    width: 76px;
    min-height: 38px;
    padding: 6px 10px;
    border-radius: 8px;
    border: 1px solid var(--border, rgba(255, 255, 255, 0.12));
    background: var(--bg);
    color: var(--text);
    font: inherit;
    font-weight: 700;
  }
  .rel-foot {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 10px 16px;
    margin-top: 14px;
  }
  .rel-foot .hint {
    margin: 0;
    flex: 1 1 200px;
  }
  .ghost-btn {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    min-height: 40px;
    padding: 8px 16px;
    border-radius: 999px;
    background: var(--bg-hover);
    color: var(--text);
    font-size: 0.85rem;
    font-weight: 600;
    white-space: nowrap;
  }
  .ghost-btn:disabled {
    opacity: 0.6;
  }
</style>
