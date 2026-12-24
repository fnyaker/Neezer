<script>
  import Router, { replace } from "svelte-spa-router";
  import { wrap } from "svelte-spa-router/wrap";
  import { onMount, onDestroy, tick } from "svelte";
  import { followTitle } from "./lib/pagetitle.js";
  import { onboardingTarget, stepFor, stepFromPath } from "./lib/onboarding.js";
  import { get } from "svelte/store";
  import { user, authChecked, nowPlayingOpen, player, seekTo } from "./lib/stores.js";
  import { api, failureCause } from "./lib/api.js";
  import { toasts } from "./lib/stores.js";
  import { playerShortcut, seekTarget } from "./lib/shortcuts.js";
  import { failureDelay } from "./lib/pollbackoff.js";
  import { chunkError, lazyRoute, warmChunks, retryPlan } from "./lib/lazychunk.js";
  import LoadFailed from "./components/LoadFailed.svelte";
  import ChunkFailed from "./routes/ChunkFailed.svelte";
  import NotFound from "./routes/NotFound.svelte";
  import { switchAccount, purgedAtBoot, onSessionEnd } from "./lib/account.js";
  import { cachePurgeOwner } from "./lib/apicache.js";
  import { initConnectivity, online } from "./lib/net.js";
  import { loadOfflineIndex, loadCoverCache, moveDownloadsToApp } from "./lib/offline.js";
  import { initPlayCache } from "./lib/playcache.js";
  import { initGainCache } from "./lib/gaincache.js";
  import { migrateKeysOnce } from "./lib/keymigrate.js";
  import { initQueueFilter } from "./lib/playfilter.js";
  import { loadFavorites, userPlaylists, playEntity, toggleFavorite, isFavorite } from "./lib/actions.js";
  import { initPodcastProgress } from "./lib/podcastProgress.js";
  import { initPlaylistMarks } from "./lib/resume.js";
  import { initVersionWatch } from "./lib/appversion.js";
  import { initNav, lastNavWasTraversal } from "./lib/nav.js";
  import { installRetapTop } from "./lib/retap.js";
  import { isMobile, onMobileChange } from "./lib/viewport.js";
  import { dock, watchDock } from "./lib/dock.js";
  import { initDeezerHealth } from "./lib/deezerhealth.js";
  import { initVizHost } from "./lib/viz/host.js";
  import { installCarBridge } from "./lib/car.js";
  import { startFlow } from "./lib/flow.js";
  import { trackKey } from "./lib/trackkey.js";
  import { location } from "./lib/router.js";
  import { screenCode } from "./lib/screencode.js";
  // The app's ONE source of motion (docs/agents/transitions.md): the page enter
  // and the two entrances the shell itself owns.
  import { screenKey, pageEnter, fadeIn, rise } from "./lib/motion.js";
  import Sidebar from "./components/Sidebar.svelte";
  import TopBar from "./components/TopBar.svelte";
  import MobileNav from "./components/MobileNav.svelte";
  import Player from "./components/Player.svelte";
  import NowPlaying from "./components/NowPlaying.svelte";
  // The app's ground: one blurred sleeve behind every screen (own file: the
  // one place a blur is allowed in the shell).
  import GlobalBackdrop from "./components/GlobalBackdrop.svelte";
  import { watchEco, watchStill } from "./lib/globalbackdrop.js";
  import Toasts from "./components/Toasts.svelte";
  import Dialog from "./components/Dialog.svelte";
  import Notices from "./components/Notices.svelte";
  import ContextMenu from "./components/ContextMenu.svelte";
  import PlaylistPicker from "./components/PlaylistPicker.svelte";
  import LazySheet from "./components/LazySheet.svelte";
  import { maybeResumeHosting } from "./lib/party/hostbridge.js";
  import {
    partySheet,
    genreBulkSheet,
    remoteSheet,
    shareSheet,
    replaceSheet,
    genreTagSheet,
    creditsSheet,
    exportSheet,
    transcriptExportSheet,
    devicesSheet,
    screenSheet,
    playlists,
    immersiveOpen,
    current,
    ecoMode,
    motionOff,
  } from "./lib/stores.js";
  import { REMOTE, atLeast, claimToken, rememberRemote, forgetRemote, reloadHome } from "./lib/remote/mode.js";
  import { initRemoteHost, remoteHost } from "./lib/remote/hoststate.js";
  import { driving, isDriving, comeBack, resumeDriving } from "./lib/remote/driving.js";
  import { startHere, stopHere, elsewhere } from "./lib/remote/here.js";
  import PlayerBar from "./components/PlayerBar.svelte";
  // The "controlled by… / Couper" chip, fetched the moment this player is lent.
  let RemoteHostChip = null;
  $: if ($remoteHost.active && !RemoteHostChip) loadChip(0);
  // Nobody pressed anything for this one, so there is no button to press
  // again: three quiet attempts (2, 4, 8 s apart), then it waits for the next
  // change of the lent state.
  function loadChip(attempt) {
    import("./components/RemoteHostChip.svelte")
      .then((m) => (RemoteHostChip = m.default))
      .catch(() => {
        if (attempt < 3) setTimeout(() => !RemoteHostChip && loadChip(attempt + 1), 2000 * 2 ** attempt);
      });
  }

  // A SCREEN fetched when this page turns out to be one (the invitation, a
  // party, a public playlist, the projector, the onboarding). Its chunk can
  // fail to arrive — these are exactly the pages opened by somebody whose
  // service worker is not installed yet — and without this the page stayed on
  // « … » for ever: the failure is kept, shown with its cause, and « Réessayer »
  // asks again (then reloads, when the file is plainly gone: lib/lazychunk.js).
  let screenFailure = null; // { error, retry }
  let screenRetries = 0;
  function lazyScreen(load, set) {
    load()
      .then((m) => {
        screenFailure = null;
        set(m.default);
      })
      .catch((e) => {
        const online = navigator.onLine !== false;
        screenFailure = {
          error: chunkError(e, online),
          retry: () => {
            if (retryPlan(screenRetries, navigator.onLine !== false) === "reload") {
              window.location.reload();
              return;
            }
            screenRetries += 1;
            screenFailure = null;
            lazyScreen(load, set);
          },
        };
      });
  }
  // A SHEET fetched on its first opening: a failure is said in a toast and the
  // sheet's store is closed again, so the same button asks again.
  function lazySheet(load, set, close) {
    load()
      .then((m) => set(m.default))
      .catch((e) => {
        close();
        toasts.push(
          `Ouverture impossible : ${failureCause(chunkError(e, navigator.onLine !== false)) || "réessaie"}`,
          "error"
        );
      });
  }
  // What only a REMOTE CONTROL runs (the controller loop, its banner) and what
  // only opening a link shows are fetched when this page turns out to be one:
  // everybody else's first screen does not pay for them.
  let RemoteBanner = null;
  let RemoteClaim = null;
  // Tagging a whole album is an admin's occasional act: its sheet is fetched
  // the first time one is opened, then stays mounted.
  let GenreBulkSheet = null;
  $: if ($genreBulkSheet && !GenreBulkSheet)
    lazySheet(
      () => import("./components/GenreBulkSheet.svelte"),
      (c) => (GenreBulkSheet = c),
      () => genreBulkSheet.set(null)
    );
  // The sheets nobody opens at launch (147 kB with the podcast screen and the
  // lyric card): fetched on their first opening, or before it in an idle moment.
  const SHEETS = [
    [shareSheet, () => import("./components/ShareSheet.svelte")],
    [creditsSheet, () => import("./components/CreditsSheet.svelte")],
    [replaceSheet, () => import("./components/ReplaceSheet.svelte")],
    [genreTagSheet, () => import("./components/GenreTagSheet.svelte")],
    [exportSheet, () => import("./components/ExportSheet.svelte")],
    [devicesSheet, () => import("./components/DevicesSheet.svelte")],
    [screenSheet, () => import("./components/ScreenSheet.svelte")],
    [transcriptExportSheet, () => import("./components/TranscriptExportSheet.svelte")],
  ];
  const show = () => import("./routes/Show.svelte");
  let warmed = false;
  function warmParts() {
    if (warmed) return;
    warmed = true;
    warmChunks([
      ...SHEETS.map(([, load]) => load),
      show,
      () => import("./components/LyricCard.svelte"),
      () => import("./components/ExplorerStyles.svelte"),
      () => import("./components/TranscriptPanel.svelte"),
    ]);
  }
  import NetworkIndicator from "./components/NetworkIndicator.svelte";
  import Login from "./routes/Login.svelte";
  import Home from "./routes/Home.svelte";
  import Search from "./routes/Search.svelte";
  import Artist from "./routes/Artist.svelte";
  import Album from "./routes/Album.svelte";
  import Playlist from "./routes/Playlist.svelte";
  import Library from "./routes/Library.svelte";
  import Podcasts from "./routes/Podcasts.svelte";

  // THE HEAVY SCREENS LOAD WHEN THEY ARE OPENED, not at launch.
  //
  // Everything else here is what you see in the first second and is worth
  // having in the main bundle. These three are not: Réglages carries the whole
  // animation catalogue (eighteen worlds, eight dedicated genre scenes, a
  // 227-row skin table), the genre studio carries a WebAssembly trainer, and
  // the projector is a screen most people never open. Together they were about
  // a third of the bundle every visitor downloaded, parsed and compiled before
  // the first note played, which is the "everything got slower" this answers.
  //
  // Offline still works: the service worker stages every file the build emits,
  // not only the ones index.html points at (see vite.config.js and public/sw.js
  // — the manifest exists for exactly this).
  const routes = {
    "/": Home,
    "/search": Search,
    "/search/:q": Search,
    "/artist/:id": Artist,
    "/album/:id": Album,
    "/playlist/:id": Playlist,
    "/library": Library,
    "/library/:tab": Library,
    "/podcasts": Podcasts,
    "/podcast/:id": wrap({ asyncComponent: lazyRoute(show, ChunkFailed) }),
    // One route for the list and every category, so moving between them
    // updates `params` instead of remounting the page (and refetching it all).
    "/settings/:section?": wrap({ asyncComponent: lazyRoute(() => import("./routes/Settings.svelte"), ChunkFailed) }),
    "/genres": wrap({ asyncComponent: lazyRoute(() => import("./routes/Genres.svelte"), ChunkFailed) }),
    "/import": wrap({ asyncComponent: lazyRoute(() => import("./routes/Import.svelte"), ChunkFailed) }),
    "/import/:url": wrap({ asyncComponent: lazyRoute(() => import("./routes/Import.svelte"), ChunkFailed) }),
    "/releases": wrap({ asyncComponent: lazyRoute(() => import("./routes/Releases.svelte"), ChunkFailed) }),
    // The two shelves opened from Nouveautés' cards: the same page component,
    // told which half of the feed it shows. Not a playlist route — nothing here
    // is editable.
    "/releases/artists": wrap({
      asyncComponent: lazyRoute(() => import("./routes/ReleaseShelf.svelte"), ChunkFailed),
      props: { shelf: "artists" },
    }),
    "/releases/discovery": wrap({
      asyncComponent: lazyRoute(() => import("./routes/ReleaseShelf.svelte"), ChunkFailed),
      props: { shelf: "discovery" },
    }),
    // A person's credits: what they wrote, composed, produced in the library.
    "/credits/:name": wrap({ asyncComponent: lazyRoute(() => import("./routes/Credits.svelte"), ChunkFailed) }),
    // The year in review: one screen for the latest year and for a deep link,
    // so the two URLs share the same chunk (fetched the first time one opens).
    "/recap": wrap({ asyncComponent: lazyRoute(() => import("./routes/Recap.svelte"), ChunkFailed) }),
    "/recap/:year": wrap({ asyncComponent: lazyRoute(() => import("./routes/Recap.svelte"), ChunkFailed) }),
    // An address no screen answers (a mistyped or truncated link): said, never
    // an empty page between the bars.
    "*": NotFound,
  };

  // The eco contract, put on <html> before the shell renders: `data-eco="1"`
  // tells every translucent surface to drop its backdrop blur, and the ground
  // (GlobalBackdrop) to paint no image at all. Owned by App rather than by the
  // shell so it also holds on the login, party and onboarding screens.
  const stopEco = watchEco(ecoMode);
  onDestroy(stopEco);
  // « Animations de l'interface » off: the transitions stop, eco's look does not.
  const stopStill = watchStill(motionOff);
  onDestroy(stopStill);

  // The projector renders outside the router (it is a screen, not a route), so
  // it is loaded by hand when this tab turns out to be one.
  let VizScreen = null;
  $: if (isDisplay && !VizScreen)
    lazyScreen(() => import("./routes/Viz.svelte"), (c) => (VizScreen = c));

  // A listen party GUEST is the same kind of screen: whoever opened the link
  // may have no account here at all, so it renders before (and without) the
  // login, the layout and the player — it plays through its own engine.
  $: partyId = $location.startsWith("/party/") ? $location.slice(7).split("/")[0] : null;
  let PartyScreen = null;
  $: if (partyId && !PartyScreen)
    lazyScreen(() => import("./routes/Party.svelte"), (c) => (PartyScreen = c));
  // The host's sheet is loaded the first time it is opened (it carries the QR
  // encoder), then kept.
  let PartySheet = null;
  $: if ($partySheet && !PartySheet)
    lazySheet(
      () => import("./components/PartySheet.svelte"),
      (c) => (PartySheet = c),
      () => partySheet.set(false)
    );
  // The remote-control sheet, the same way (it carries the QR encoder too).
  let RemoteSheet = null;
  $: if ($remoteSheet && !RemoteSheet)
    lazySheet(
      () => import("./components/RemoteSheet.svelte"),
      (c) => (RemoteSheet = c),
      () => remoteSheet.set(false)
    );

  // Opening a remote-control link (#/rc/<token>): like a party guest, whoever
  // holds it may have no account here, so it renders before the login.
  // A link cut in half has no token to claim: the same screen says the link is
  // no longer valid (it used to fall through to the login, as if an account
  // were missing).
  $: rcLink = $location.startsWith("/rc/");
  $: rcToken = rcLink ? claimToken("#" + $location) : null;
  $: if (rcLink && !RemoteClaim)
    lazyScreen(() => import("./routes/RemoteClaim.svelte"), (c) => (RemoteClaim = c));
  // A public read-only playlist link (#/shared/playlist/<token>): the holder
  // may have no account here. It renders before the login, with no app shell
  // and no global player — the page owns its own <audio> queue.
  const SHARED_PLAYLIST_PREFIX = "/shared/playlist/";
  $: sharedPlaylistToken = $location.startsWith(SHARED_PLAYLIST_PREFIX)
    ? $location.slice(SHARED_PLAYLIST_PREFIX.length).split("/")[0]
    : null;
  let SharedPlaylist = null;
  $: if (sharedPlaylistToken && !SharedPlaylist)
    lazyScreen(() => import("./routes/SharedPlaylist.svelte"), (c) => (SharedPlaylist = c));
  const INVITE_PREFIX = "/invite/";
  $: inviteToken = $location.startsWith(INVITE_PREFIX)
    ? $location.slice(INVITE_PREFIX.length).split("/")[0]
    : null;
  let Invite = null;
  $: if (inviteToken && !Invite)
    lazyScreen(() => import("./routes/Invite.svelte"), (c) => (Invite = c));
  // A brand-new invited account finishes its setup full screen, before the
  // shell: nothing to play yet, and the tabs would lead nowhere. The server's
  // step is the source of truth; the URL only names the step being shown.
  let Onboarding = null;
  $: onboardingRequired = !REMOTE && !!$user && stepFor($user.onboarding) !== "done";
  $: onboardingLeaf = stepFromPath($location) || "artists";
  $: if (onboardingRequired && !Onboarding)
    lazyScreen(() => import("./routes/Onboarding.svelte"), (c) => (Onboarding = c));
  // The screen this page IS has not arrived: the template shows the failure
  // (when there is one) in place of the « … ».
  $: screenMissing =
    (isDisplay && !VizScreen) ||
    (partyId && !PartyScreen) ||
    (rcLink && !RemoteClaim) ||
    (sharedPlaylistToken && !SharedPlaylist) ||
    (inviteToken && !Invite) ||
    (onboardingRequired && !Onboarding);
  $: if ($authChecked && !REMOTE) {
    const target = onboardingTarget($user && $user.onboarding, $location);
    if (target) replace(target);
  }

  onDestroy(followTitle());

  let purgeRun = REMOTE ? Promise.resolve() : cachePurgeOwner(purgedAtBoot());
  let switching = false;
  // The first real screen is here: the frame index.html painted goes, under it.
  // Until then the « … » of a screen still on its way stays unseen, so a boot is
  // one picture and not three.
  $: booted =
    !screenMissing &&
    !switching &&
    ((isDisplay || partyId || rcLink || sharedPlaylistToken || inviteToken) || $authChecked);
  $: if (booted || screenFailure) dropBoot();
  function dropBoot() {
    const boot = document.getElementById("boot");
    if (!boot || boot.className) return;
    // The mark goes at once; the bars after the layout's own 140 ms fade over
    // the same bars, so neither dims.
    boot.className = "leaving";
    setTimeout(() => {
      boot.className = "gone";
      setTimeout(() => boot.remove(), 200);
    }, 200);
  }

  // The page the account that left was on (its import, its search) is not the
  // next person's: they start on the home. A link opened since then, or by a
  // browser whose session had already expired, is kept.
  let leftOn = null;
  let shown = false;
  $: if ($user) shown = true;
  onDestroy(onSessionEnd(() => (leftOn = shown ? window.location.hash : null)));
  // Written straight into the address: the page reloads, nothing mounts first.
  function leaveScreen() {
    if (leftOn === window.location.hash) history.replaceState(history.state, "", "#/");
    leftOn = null;
  }

  function adoptAccount(u) {
    const change = switchAccount(u);
    if (!change || !change.action) return;
    if (change.purged) leaveScreen();
    if (change.purged)
      purgeRun = Promise.all([purgeRun, cachePurgeOwner(change.purged)]).catch(() => {});
    if (change.action !== "reload") return;
    switching = true;
    const ready = purgeRun;
    Promise.race([ready, new Promise((resolve) => setTimeout(resolve, 1200))]).finally(() =>
      window.location.reload()
    );
  }
  $: if (
    $authChecked &&
    !REMOTE &&
    !(partyId || rcLink || sharedPlaylistToken || inviteToken)
  )
    adoptAccount($user);

  // A remote control on the "queue" level lends the transport and the queue
  // and nothing else: the full-screen player IS the app, with nothing behind.
  const queueOnly = !!REMOTE && !atLeast("read");
  $: if (queueOnly && $current && !$immersiveOpen) immersiveOpen.set(true);

  // The projector window is a SCREEN, not a second copy of the app: no sidebar,
  // no nav, and above all no <Player> — a second player would be a second
  // stream, a second decode and a second playhead drifting out of sync with the
  // room. It renders on its own, outside the layout, and is fed by the playing
  // tab over a BroadcastChannel.
  $: isDisplay = $location === "/viz";

  const SAVED_USER = "auth.user";
  function savedUser() {
    try {
      return JSON.parse(localStorage.getItem(SAVED_USER) || "null");
    } catch {
      return null;
    }
  }
  // Snapshot the persisted session at module init — before any reactive block
  // could touch localStorage — so the offline boot always sees it.
  const bootSaved = savedUser();

  let bootedOffline = false;

  // A phone is a different shell, not a narrower desktop: the sidebar, the
  // desktop player and the Now-Playing column all give way to the tab bar and
  // the mini player (src/mobile.css). The one piece of STATE this changes is
  // the queue panel: it is a third column on a wide screen, and on a phone it
  // would be an off-screen column nobody can reach — so it is not mounted, and
  // a panel left open on the desktop is closed when the window is narrowed to
  // phone width (before mounting it, so nothing paints half off-screen).
  let mobile = isMobile();
  onMount(() => onMobileChange((v) => (mobile = v)));
  $: if (mobile && $nowPlayingOpen) nowPlayingOpen.set(false);

  // -- the page enter (transitions.md S1) ------------------------------------
  //
  // The box the router renders the page in, and the last screen it showed. A
  // push rises 8 px over 200 ms; a back / forward only fades over 140 ms, so
  // the offset the scroll memory restored is not seen to slide. Driven by
  // `onRouteLoaded`, not by `$location`: the heavy screens (Réglages, Genres,
  // Import, Nouveautés, Crédits, Récap) load their chunk first and only then
  // have a page to animate.
  //
  // The first screen of the session does not animate (S2: the very first paint
  // never does), and neither does a move inside one screen — a library tab, a
  // settings section, a search query overwrite the same history entry.
  let routeHost;
  let lastScreen = null;
  function onRouteLoaded() {
    const key = screenKey($location);
    if (key === lastScreen) return;
    const first = lastScreen === null;
    lastScreen = key;
    if (first || !routeHost) return;
    pageEnter(routeHost, { traversal: lastNavWasTraversal() });
  }

  // -- the Now-Playing column (S3) ------------------------------------------
  //
  // `npMounted` is what the {#if} mounts, `npOpen` the third column on .layout:
  // the class has to outlive the mount by the aside's outro, because dropping
  // the column in the same frame makes the leaving aside wrap to a NEW grid row
  // (it sits after </main>). The aside reports its own `outroend`.
  // Where the player can be docked there is no column of its own: the docked
  // player holds the queue (lib/dock.js).
  onMount(watchDock);
  let npMounted = false;
  let npOpen = false;
  $: if ($nowPlayingOpen && !mobile && !$dock.able) {
    npMounted = true;
    npOpen = true;
  } else npMounted = false;

  onMount(async () => {
    // A party guest needs none of the app's own machinery (the library, the
    // offline indexes, the version watch): it is a page, not an install.
    if (partyId || rcLink || sharedPlaylistToken || inviteToken) {
      authChecked.set(true);
      return;
    }
    if (REMOTE) {
      await bootRemote();
      return;
    }
    // The Android car overlay launches Flow/playlists/tracks through the
    // SPA's own functions, and toggles the current favourite. Installed once,
    // on the one page that owns the queue; a browser has no bridge and the
    // hooks are simply never called (lib/car.js). The projector is a display,
    // not a player: it must not be able to start a queue.
    if (!isDisplay)
      installCarBridge({ player, current, user, isFavorite, toggleFavorite, playEntity, startFlow, trackKey });
    initConnectivity();
    initQueueFilter();
    initNav(() => mainEl);
    installRetapTop(() => mainEl);
    // Is the server serving a newer build than the one we're running? (And, in
    // the Android shell, is there a newer APK?) Both are fire-and-forget and
    // never block the boot.
    initVersionWatch();
    // Idle until a projector window announces itself; see lib/viz/host.js.
    // Not in the projector window itself: it has no audio to analyse, so a
    // publisher there could only ever answer another display with silence.
    if (!isDisplay) initVizHost();
    // The queue filter and library views read these indexes synchronously, so
    // load them BEFORE the UI mounts — otherwise an offline launch briefly sees
    // "nothing downloaded" and filters every track out. Fast: IDB metadata only.
    await Promise.all([loadOfflineIndex(), initPlayCache(), initGainCache()]);
    loadCoverCache();
    // The records an older build keyed on Deezer ids are renamed once, behind the
    // first screen (lib/keymigrate.js); the indexes above already find them.
    if (!isDisplay) {
      // Then the downloads still held as Blobs move into the Android app's own
      // storage, once (lib/offline.js#moveDownloadsToApp).
      const later = () => migrateKeysOnce().finally(() => moveDownloadsToApp().catch(() => {}));
      if ("requestIdleCallback" in window) requestIdleCallback(later, { timeout: 8000 });
      else setTimeout(later, 3000);
    }
    await bootSession();
  });

  let bootProblem = null;
  let booting = false;
  async function bootSession() {
    if (booting) return;
    booting = true;
    // A press on « Réessayer » starts the count again.
    clearTimeout(revalTimer);
    revalTries = 0;
    try {
      const saved = savedUser();
      // Airplane-mode launch: if we're offline but have a remembered session, boot
      // straight into the (downloaded) library instead of stalling on the login
      // screen; re-validate once we're back online.
      if (saved && typeof navigator !== "undefined" && !navigator.onLine) {
        user.set(saved);
        bootedOffline = true;
        bootProblem = null;
        return;
      }
      try {
        const r = await api.me();
        if (r.remote) {
          // This browser's session is a remote control now (claimed in another
          // tab): the page has to be rebuilt as one, from the first store up.
          rememberRemote(r.remote);
          reloadHome();
          return;
        }
        user.set(r.user);
        bootProblem = null;
        // The favourites are the `$user` block's below: asked here too, they left
        // before `adoptAccount` had cleared the last account's, and left twice.
      } catch (e) {
        if (e && e.status === 401) {
          user.set(null);
          bootProblem = null;
        } else if (saved) {
          // The server answered badly (or not at all) while the link is up:
          // NOT `bootedOffline`, whose watcher would re-ask at once — a second
          // full retry budget right behind the first — and then never again.
          // The session is re-checked later, on a bounded backoff.
          user.set(saved);
          bootProblem = e;
          armRevalidate();
        } else {
          bootProblem = e;
        }
      }
    } finally {
      authChecked.set(true);
      booting = false;
    }
  }

  // Persist / clear the session so an offline launch can trust it. Guard on
  // authChecked: this reactive block runs once at init with $user still null
  // (before onMount), and without the guard it would wipe the saved session
  // right before onMount reads it — so an offline launch fell back to the login
  // screen. Only touch storage once auth has actually been resolved.
  $: if ($authChecked && !REMOTE) {
    try {
      if ($user) localStorage.setItem(SAVED_USER, JSON.stringify($user));
      else localStorage.removeItem(SAVED_USER);
    } catch {
      /* ignore */
    }
  }

  // Reload favorites + pull the server-side podcast positions at login.
  // Nothing of the shell starts while a new account is still onboarding: those
  // requests have no screen to feed and would compete with the first one.
  $: if ($user && !REMOTE && !onboardingRequired && !switching) {
    loadFavorites();
    initPodcastProgress();
    initPlaylistMarks();
    startHealthWatch();
    startPartyResume();
    startRemoteHosting();
    readScreenCode();
    warmParts();
  }
  // This device may have been lent (a remote-control link made on it): answer
  // whoever drives it. Once per session, only in the tab that plays.
  let remoteHosting = false;
  function startRemoteHosting() {
    if (remoteHosting || isDisplay || partyId) return;
    remoteHosting = true;
    initRemoteHost();
    // « Appareils »: another device of this account may take control of this one.
    startHere(isDriving);
    resumeDriving();
  }
  // A television's QR code (/tv) opens « Diffuser » on the screen that shows it:
  // at the start, after the sign-in it asked for, or in a tab already open.
  // `window.location`: the bare name is this file's own route store.
  async function readScreenCode() {
    const found = screenCode(window.location.hash);
    if (!found || !$user || REMOTE || onboardingRequired || switching || isDisplay) return;
    replace("/");
    screenSheet.set(null);
    await tick();
    screenSheet.set({ code: found });
  }
  // Another device changed the hearts or the playlists, and this one is watched.
  $: if ($elsewhere) catchUp();
  function catchUp() {
    loadFavorites(true);
    if (get(playlists)) userPlaylists(true).catch(() => {});
  }
  // Signed out: this page is nobody's player, and drives nobody's.
  $: if ($authChecked && !$user && remoteHosting) {
    remoteHosting = false;
    stopHere();
    comeBack(false);
  }
  // The line that says which device is driven: asked again while the link is cut.
  $: if ($driving && !RemoteBanner) loadBanner();
  function loadBanner() {
    import("./components/RemoteBanner.svelte").then(
      (m) => (RemoteBanner = m.default),
      () => setTimeout(() => $driving && !RemoteBanner && loadBanner(), 5000)
    );
  }

  // A remote control's boot: nothing of this device's own (no offline index,
  // no play cache, no saved account — those are this browser's, not the
  // owner's), the controller loop first so an ended grant is caught by the
  // very first request, then the server's word on who we are.
  async function bootRemote() {
    initConnectivity();
    initNav(() => mainEl);
    installRetapTop(() => mainEl);
    initVersionWatch();
    const [ctl, banner] = await Promise.all([
      import("./lib/remote/controller.js"),
      import("./components/RemoteBanner.svelte"),
    ]);
    ctl.startController();
    RemoteBanner = banner.default;
    user.set({ name: REMOTE.owner, admin: REMOTE.level === "admin" });
    authChecked.set(true);
    try {
      const r = await api.me();
      if (!r.remote) {
        // The server no longer calls this session a remote control.
        forgetRemote();
        reloadHome();
        return;
      }
      rememberRemote(r.remote);
      user.set(r.user);
      if (atLeast("read")) loadFavorites();
    } catch {
      /* offline: the controller keeps trying and says so; an ended grant is
         its hook's business (lib/api.js#onRemoteEnded) */
    }
  }
  // A listen party this user was hosting outlives a reload: its guests are
  // still on the link. Once per session, and only in the tab that plays.
  let partyResumed = false;
  function startPartyResume() {
    if (partyResumed || isDisplay || partyId) return;
    partyResumed = true;
    maybeResumeHosting();
  }
  // Watch the Deezer account (an expired ARL is otherwise a silent, total
  // outage). Once per session, not on every $user tick.
  let healthWatching = false;
  function startHealthWatch() {
    if (healthWatching) return;
    healthWatching = true;
    initDeezerHealth();
  }

  // Re-validate the session once connectivity returns after an offline boot.
  $: if (bootedOffline && $online) revalidate();
  // A session kept through a server failure is re-checked by itself: 5, 10,
  // 20, 40, 60, 60 s apart, never while the page is hidden, and then it is
  // the banner's « Réessayer » — one request per step, no storm.
  let revalTimer = null;
  let revalTries = 0;
  function armRevalidate() {
    clearTimeout(revalTimer);
    if (revalTries >= 6) return;
    const wait = failureDelay(revalTries + 1, 5000, 60000);
    revalTimer = setTimeout(() => {
      if (document.hidden) {
        armRevalidate();
        return;
      }
      revalTries += 1;
      revalidate();
    }, wait);
  }
  onDestroy(() => clearTimeout(revalTimer));
  async function revalidate() {
    bootedOffline = false;
    clearTimeout(revalTimer);
    try {
      const r = await api.me();
      if (r.remote) {
        rememberRemote(r.remote);
        reloadHome();
        return;
      }
      user.set(r.user);
      bootProblem = null;
      revalTries = 0;
      loadFavorites();
    } catch (e) {
      if (e && e.status === 401) user.set(null);
      else {
        bootProblem = e;
        armRevalidate();
      }
    }
  }

  // The router swaps the page INSIDE <main>, which keeps its own scrollTop — so
  // opening an album from halfway down a long library used to drop you halfway
  // down (or at the very bottom, once the browser clamped the offset to the new,
  // shorter page). lib/nav.js owns that now: a fresh navigation starts at the
  // top, and going BACK restores the offset the screen was left at, together
  // with whatever else it remembered (a search query, a selected tab).
  let mainEl;

  function onKey(e) {
    const target = e.target;
    if (
      target &&
      (target.isContentEditable ||
        target.closest?.("button, a, input, textarea, select, [role='button'], [contenteditable]"))
    )
      return;
    if (inviteToken || !$user || onboardingRequired) return;
    // One rule for every shortcut (lib/shortcuts.js): a key held with Ctrl,
    // Cmd or Alt is the browser's, and a key a screen already consumed
    // (`preventDefault` from its capture listener) is that screen's.
    const action = playerShortcut(e);
    if (!action) return;
    if (action === "seekForward" || action === "seekBack") {
      const { currentTime, duration } = get(player);
      if (!$current || !(duration > 0)) return;
      e.preventDefault(); // Shift+arrow would extend a text selection
      const t = seekTarget(action, currentTime, duration);
      player.setProgress(t, duration);
      seekTo.set(t);
      return;
    }
    if (action === "toggle") e.preventDefault();
    player[action]();
  }
</script>

<svelte:window on:keydown={onKey} on:hashchange={readScreenCode} />

{#if screenMissing && screenFailure}
  <div class="boot-retry">
    <LoadFailed error={screenFailure.error} notFound="Écran introuvable." on:retry={screenFailure.retry} />
  </div>
{:else if isDisplay}
  {#if VizScreen}
    <svelte:component this={VizScreen} />
  {:else}
    <!-- The boot frame (index.html) is what shows. -->
  {/if}
{:else if partyId}
  {#if PartyScreen}
    <svelte:component this={PartyScreen} id={partyId} />
  {:else}
    <!-- The boot frame (index.html) is what shows. -->
  {/if}
{:else if rcLink}
  {#if RemoteClaim}
    <svelte:component this={RemoteClaim} token={rcToken} />
  {:else}
    <!-- The boot frame (index.html) is what shows. -->
  {/if}
{:else if sharedPlaylistToken}
  {#if SharedPlaylist}
    <svelte:component this={SharedPlaylist} token={sharedPlaylistToken} />
  {:else}
    <!-- The boot frame (index.html) is what shows. -->
  {/if}
{:else if inviteToken}
  {#if Invite}
    <svelte:component this={Invite} token={inviteToken} savedAccount={bootSaved} />
  {:else}
    <!-- The boot frame (index.html) is what shows. -->
  {/if}
{:else if !$authChecked || switching}
  <!-- The boot frame (index.html) is what shows. -->
{:else if !$user && bootProblem}
  <div class="boot-retry">
    <h1>Le serveur ne répond pas</h1>
    <p>Impossible de vérifier ta session : {failureCause(bootProblem)}. Vérifie ta connexion, puis réessaie.</p>
    <button class="btn btn-primary" on:click={bootSession}>Réessayer</button>
  </div>
{:else if !$user}
  <Login />
{:else if onboardingRequired}
  {#if Onboarding}
    <svelte:component this={Onboarding} step={onboardingLeaf} />
  {:else}
    <div class="loading" role="status">Chargement de la préparation…</div>
  {/if}
{:else if queueOnly}
  <!-- Remote control, "queue" level: the player and its queue, full screen.
       Until the controlled player has a track, a quiet wait. -->
  {#if !$current}
    <div class="rq-wait">
      <span class="muted">En attente du lecteur de {REMOTE.owner}…</span>
    </div>
  {/if}
  <PlayerBar />
  {#if RemoteBanner}<svelte:component this={RemoteBanner} />{/if}
{:else}
  <!-- The ground of every screen, behind the shell and under the player bar.
       It is the FIRST child so its negative-z layers paint under the rest;
       the full-screen player hides it while it is open. -->
  <GlobalBackdrop />
  <div class="layout" class:np-open={npOpen} in:fadeIn>
    <Sidebar />
    <main bind:this={mainEl}>
      <!-- The shell's top bar scrolls with the page but stays at its top, and
           the persistent notices then stick just under it (the offset is the
           --topbar-h token below). -->
      <TopBar />
      <Notices />
      {#if bootProblem}
        <div class="boot-banner" role="alert" transition:rise={{ y: -8 }}>
          <p>Le serveur ne répond pas : {failureCause(bootProblem)}. Ta session et ce qui est déjà sur cet appareil restent disponibles.</p>
          <button class="btn btn-sm btn-ghost" on:click={bootSession}>Réessayer</button>
        </div>
      {/if}
      <!-- The page's own box: the ONLY thing the page enter animates, and a
           plain block — `display: contents` would have no box to animate, and
           padding here would double the page's margin. -->
      <div class="route-host" bind:this={routeHost}>
        <Router {routes} onRouteLoaded={onRouteLoaded} />
      </div>
    </main>
    {#if npMounted}
      <NowPlaying onOutroEnd={() => (npOpen = false)} />
    {/if}
  </div>
  <MobileNav />
  {#if REMOTE || $driving}
    <!-- The same bar and full-screen views, over somebody else's player: the
         engine is the one that stays home (lib/remote/controller.js). -->
    <PlayerBar />
    {#if RemoteBanner}<svelte:component this={RemoteBanner} />{/if}
  {:else}
    <Player />
    {#if RemoteHostChip}<svelte:component this={RemoteHostChip} />{/if}
  {/if}
{/if}

<Toasts />
<Dialog />
<ContextMenu />
<PlaylistPicker />
{#each SHEETS as [store, load]}<LazySheet {store} {load} />{/each}
{#if GenreBulkSheet}<svelte:component this={GenreBulkSheet} />{/if}
{#if !partyId && !inviteToken && !onboardingRequired}
  {#if PartySheet}<svelte:component this={PartySheet} />{/if}
  {#if RemoteSheet && !REMOTE}<svelte:component this={RemoteSheet} />{/if}
  <NetworkIndicator />
{/if}

<style>
  /* The shell's top bar height, ONE number read by the bar itself, by the
     notices that stick under it, and by the network pill. On a phone the bar is
     60 px instead of 68 (§9's tighter frame). */
  :global(:root) {
    --topbar-h: 68px;
  }
  main :global(.notices) {
    top: var(--topbar-h);
    /* The shell's content column: the notices float over the page, never in
       its flow (see Notices.svelte), so they start where the column starts. */
    left: calc(var(--sidebar-w) + var(--page-x));
  }
  /* The top bar brings the top margin itself, so the page's own top padding
     would double it — and a sticky box cannot be pulled up by a negative
     margin (its padding-edge position wins, see TopBar.svelte). Everything
     else main sets stays. */
  main {
    padding-top: 0;
  }

  .rq-wait {
    min-height: 100dvh;
    display: grid;
    place-items: center;
    padding: 24px;
    padding-bottom: calc(var(--player-h) + 80px);
    font-size: 0.95rem;
  }
  /* The server-unreachable banner arrives on its own (a reconnect that fails
     to revalidate the session), so it floats over the page instead of pushing
     it down — the same rule as the notices, and the same geometry. */
  .boot-banner {
    position: fixed;
    top: calc(var(--topbar-h) + 6px);
    left: calc(var(--sidebar-w) + var(--page-x));
    right: calc(var(--page-x) + var(--dock-w));
    z-index: 59;
    display: flex;
    align-items: center;
    gap: 16px;
    padding: 10px 12px 10px 16px;
    border: 1px solid var(--ln);
    border-radius: var(--r-card);
    background: var(--s1);
    box-shadow: var(--glass-shadow-2);
  }
  .boot-banner p {
    margin: 0;
    min-width: 0;
    font-size: 0.9rem;
    line-height: 1.45;
    color: var(--tx);
  }
  .boot-banner button {
    flex: none;
  }
  .boot-retry {
    min-height: 100dvh;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 14px;
    max-width: 420px;
    margin: 0 auto;
    padding: 24px;
    text-align: center;
  }
  .boot-retry h1 {
    margin: 0;
    font-size: 1.4rem;
  }
  .boot-retry p {
    margin: 0;
    color: var(--dim);
    line-height: 1.5;
  }
  .layout {
    display: grid;
    grid-template-columns: var(--sidebar-w) minmax(0, 1fr);
    height: 100vh;
    padding-bottom: var(--player-h);
    padding-right: var(--dock-w);
  }
  /* The page enter's box (S1): a plain block, no padding of its own, so the
     page's layout is exactly what it was as a direct child of <main>. */
  .route-host {
    display: block;
  }
  /* The Now-Playing panel is a real third column only on wide screens. On
     narrower (but still desktop) windows it floats as an overlay instead, so
     the main content keeps a usable width — see NowPlaying.svelte. */
  @media (min-width: 1025px) {
    .layout.np-open {
      grid-template-columns: var(--sidebar-w) 1fr var(--np-w);
    }
  }
  /* Phone-sized only: one column — the tab bar and the mini player are the
     navigation and the transport, so the sidebar and the Now-Playing column
     are gone. `dvh` follows the phone's URL bar as it hides and shows; the
     bottom padding is the room the two fixed bars take, home indicator
     included, so the last row of a list is never parked under them. */
  @media (max-width: 640px) {
    :global(:root) {
      /* The PWA status bar sits above the content: the bar keeps 60 px of
         controls and grows by the safe area, and every sticky page header
         follows the same token. */
      --topbar-h: calc(60px + var(--safe-top, 0px));
    }
    /* One column: there is no sidebar to start after. */
    main :global(.notices),
    .boot-banner {
      left: var(--page-x);
    }
    /* Above the player, where a scroll can bring out what they cover: the page
       ends that much later (see Notices.svelte). */
    main :global(.notices) {
      top: auto;
      bottom: calc(var(--mini-room) + var(--tabbar-h) + var(--safe-bottom) + 16px);
      transition: bottom var(--dur-sheet) var(--ease-enter);
    }
    main {
      padding-bottom: calc(40px + var(--notices-h, 0px));
    }
    .layout,
    .layout.np-open {
      grid-template-columns: 1fr;
      grid-template-rows: minmax(0, 1fr);
      height: 100dvh;
      padding-bottom: calc(var(--mini-room) + var(--tabbar-h) + var(--safe-bottom));
    }
  }
</style>
