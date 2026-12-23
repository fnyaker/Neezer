<script>
  import { onMount, onDestroy } from "svelte";
  import { get } from "svelte/store";
  import { providerRefusal, sourceRefusal } from "../lib/refusal.js";
  import {
    player,
    current,
    immersiveOpen,
    seekTo,
    buffered,
    pushRecent,
    quality,
    toasts,
    prefetchEnabled,
    prefetchCount,
    prefetchAhead,
    markUnavailable,
    offlineCovers,
    setPlaybackStatus,
    notePlaybackFault,
    normalization,
    crossfadeEnabled,
    crossfadeSeconds,
    crossfadeOnSkip,
    crossfadeSkipSeconds,
    trimSilence,
    trimThresholdDb,
  } from "../lib/stores.js";
  import { api } from "../lib/api.js";
  import { tick as flowTick, noteHeard as flowHeard, nextNow as flowNextNow, prefetchAhead as flowPrefetchAhead } from "../lib/flow.js";
  import { online } from "../lib/net.js";
  import { createTopup } from "../lib/topup.js";
  import { logInfo } from "../lib/log.js";
  import { isDownloaded, getObjectURL, touch } from "../lib/offline.js";
  import { nativeHas } from "../lib/nativeoffline.js";
  import {
    isCached,
    getCachedAudioURL,
    getCachedHeadURL,
    prefetchUpcoming,
    prefetchHead,
    cacheCoverFor,
    HEAD_SECONDS,
  } from "../lib/playcache.js";
  import { resolveCover, coverKey, baseCover, artistLine } from "../lib/format.js";
  import {
    registerSource,
    resumeAudio,
    setElementGain,
    fadeElement,
    fadeDone,
    setFade,
    canCrossfade,
    wireAudio,
    isWired,
    isDirect,
    releaseElement,
    setPlayerVolume,
    disableCapture,
    pathState,
    tickVolumes,
    requestContextReset,
    directVolumeFor,
    fadeLevel,
    syncElementVolume,
  } from "../lib/audio/graph.js";
  import {
    directOutput,
    outputPlan,
    reportGlitch,
    retryIfDue,
    noteGoodWindow,
    noteContextLatency,
  } from "../lib/audio/output.js";
  import { startTimekeeper, judge } from "../lib/audio/timekeeper.js";
  import {
    seekPlan,
    seekableAt,
    bufferedAt,
    readiness,
    trackTimeOf,
    elementTimeOf,
    seekVerdict,
    SEEK_LAND_MS,
    SEEK_WAIT_MS,
  } from "../lib/audio/seekplan.js";
  import { createNativeElement, isNativeEl, nativeAudioWanted } from "../lib/audio/nativeplayer.js";
  import { primeEdges, knownEdges } from "../lib/edges.js";
  import { primeGains, knownGain, gainFor } from "../lib/gaincache.js";
  import { primeAnalyses } from "../lib/analysis.js";
  import {
    TIER,
    audioReady,
    beginTrack,
    playable,
    watchAudio,
    whenReady,
  } from "../lib/ladder.js";
  import { watchElement, needLink } from "../lib/netyield.js";
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { activeOwner } from "../lib/account.js";
  import {
    getEpisodeProgress,
    saveEpisodeProgress,
    markEpisodeFinished,
    leaveEpisode,
    sendLeftEpisodes,
  } from "../lib/podcastProgress.js";
  import { bindPartySource, partyPoke, partyHost } from "../lib/party/hostbridge.js";
  import { sleepFade, sleepStopsAtTrackEnd, finishSleepAtTrackEnd } from "../lib/sleep.js";
  import { currentSpeed } from "../lib/speed.js";
  import PlayerBar from "./PlayerBar.svelte";

  // Two managed audio elements so a quality change can be gapless: we preload
  // the new bitrate on the idle element at the exact current position, then
  // hand playback over with no reload pause. `audio` is whichever is playing.
  let audio = null;
  let els = [];
  let curId = null; // trackKey currently loaded on `audio`
  let curQ = null; // quality currently loaded on `audio`
  let curSeq = -1; // player.seq the active element was (re)started for
  let switching = false;
  // When the active track is served from an on-device download, its src is a
  // blob: URL of a fixed quality — so quality switching / network recovery don't
  // apply, and the object URL must be revoked when we move on.
  let curBlobUrl = null;
  let curIsBlob = false;
  // Last position we actually saw progress at, so we can restore it if the
  // browser silently rewinds the element to 0 after a long suspend (mobile lock).
  let lastKnownTime = 0;
  // True from the moment a track change starts until its new source is attached.
  // The outgoing element can still fire `timeupdate` during that (async) gap, so
  // this flag makes onTime ignore those stale, previous-track positions.
  let loadingTrack = false;

  // Every listener an element carries, so one discarded for good (renewElements)
  // can be stripped of them.
  const EL_EVENTS = [
    ["timeupdate", onTime],
    ["ended", onEnded],
    ["nsadvance", onNativeAdvance],
    ["nsneednext", onNativeNeedNext],
    ["nsbackground", onNativeBackground],
    ["nsforeground", onNativeForeground],
    ["nsdesync", onNativeDesync],
    ["play", onElPlay],
    ["playing", onElPlaying],
    ["pause", onElPause],
    ["error", onElError],
    ["stalled", onElStall],
    ["waiting", onElWaiting],
    ["progress", onProgress],
    // Position discontinuities: the OS media session interpolates the playhead
    // itself from the last snapshot, so setPositionState only needs to fire on
    // jumps — not on every timeupdate (see onPosJump / updatePositionState).
    ["loadedmetadata", onPosJump],
    ["durationchange", onPosJump],
    ["seeked", onPosJump],
    ["ratechange", onPosJump],
    // A listen party republishes on these at once instead of at its next look.
    ["seeked", partyPoke],
    ["play", partyPoke],
    ["pause", partyPoke],
  ];
  function makeEl() {
    // The Android app's own player when the setting asks for it (and the app
    // could make one), the page's <audio> otherwise.
    const el = (get(nativeAudioWanted) && createNativeElement()) || new Audio();
    el.preload = "auto";
    // A podcast at 1.5x must still sound like the same voice.
    el.preservesPitch = true;
    el.webkitPreservesPitch = true;
    // The rate the player wants, from birth: an element made to replace another
    // (renewElements) must not play a podcast at 1x until the next change.
    el.defaultPlaybackRate = wantedRate || 1;
    el.playbackRate = wantedRate || 1;
    for (const [ev, fn] of EL_EVENTS) el.addEventListener(ev, fn);
    // While it plays from the network with little in hand, downloads give it
    // the link (lib/netyield.js).
    watchElement(el);
    return el;
  }

  function guard(where, fn) {
    try {
      return fn();
    } catch (err) {
      logInfo("player", `${where}: ${err && err.name ? err.name : "error"} ${err && err.message ? err.message : err}`, null, {
        important: true,
      });
      return null;
    }
  }

  onMount(() => {
    els = [makeEl(), makeEl()];
    audio = els[0]; // assignment kicks the reactive load/transport blocks
    // The listen party watches this player; it never drives it.
    bindPartySource({
      element: () => audio,
      // The track the active element actually carries — null between a skip
      // and the new source being attached, when it still plays the old one.
      loaded: () => (loadingTrack ? null : curId),
      xfading: () => (xfade && xfade.phase === "fading" ? xfade.fade : 0),
      plan: partyPlan,
    });
    startWatchdog();
    stopPace = startTimekeeper({
      element: () => audio,
      busy: () => switching || recovering || loadingTrack || chasing || !!xfade,
      // A browser (or an older app) cannot name its output: the latency its
      // context reports can say "Bluetooth" (lib/audio/output.js).
      onTick: (ctx) => noteContextLatency(ctx),
      onVerdict: onPaceVerdict,
      // A clean window on the processed path while a verdict is being retried
      // counts toward forgetting it (lib/audio/output.js#noteGoodWindow).
      onWindow: (w) => {
        if (w.wired && !judge(w)) noteGoodWindow();
      },
    });
    // One call from a remote devtools session (or a browser test) says which
    // path the music takes right now and why.
    window.__nsAudioPath = () => ({
      ...pathState(audio),
      plan: get(outputPlan),
      active: els.indexOf(audio),
      t: audio ? audio.currentTime : null,
      paused: audio ? audio.paused : null,
      volume: audio ? audio.volume : null,
      // The transport the element last applied, for the desync diagnosis: a
      // state the app has received but not applied must not undo it.
      seq: audio && isNativeEl(audio) ? audio._pSeq : null,
      srcSeq: audio && isNativeEl(audio) ? audio._srcSeq : null,
    });
    // MainActivity.onStop/onStart tell the page when the activity is stopped:
    // the WebView is deliberately not paused, so visibilitychange alone cannot
    // be trusted on a screen-off. The native side calls these before/after its
    // own state says `bg`, and the page then names a much longer list.
    window.__nsAppBackground = onNativeAppBackground;
    window.__nsAppForeground = onNativeAppForeground;
    document.addEventListener("visibilitychange", onVisibility);
    // Last reliable moment before the tab is discarded: report the current
    // track's play time (reportListen uses keepalive, so it survives unload).
    window.addEventListener("pagehide", onPageHide);
  });
  function onPageHide() {
    savePodcastProgress(true);
    flushListen(null);
  }
  onDestroy(() => {
    savePodcastProgress(true);
    stopWatchdog();
    if (stopPace) stopPace();
    cancelCrossfade(false);
    cancelRecovery();
    cancelSwitch();
    cancelPauseMirror();
    cancelPendingSeek();
    cancelSeekChase();
    clearTimeout(prefetchTimer);
    clearTimeout(archiveTimer);
    document.removeEventListener("visibilitychange", onVisibility);
    window.removeEventListener("pagehide", onPageHide);
    if (window.__nsAppBackground === onNativeAppBackground) delete window.__nsAppBackground;
    if (window.__nsAppForeground === onNativeAppForeground) delete window.__nsAppForeground;
    if (nativeNeedTimer) clearTimeout(nativeNeedTimer);
    releaseWakeLock();
    setBlobUrl(null); // revoke any live object URL
    for (const el of els) {
      try {
        el.pause();
        el.removeAttribute("src");
        el.load();
      } catch {
        /* ignore */
      }
    }
  });

  // --- Screen wake lock ------------------------------------------------------
  // A SCREEN wake lock keeps the display on — costly, and useless for keeping
  // background audio alive (it's auto-dropped the moment the page is hidden, and
  // the browser/OS already holds the partial wake lock that audio playback needs
  // — that one is battery-exempt). So we hold it ONLY while the full-screen
  // player is open and visible, purely so the screen doesn't dim while the user
  // is watching the now-playing view / visualizer — never just because audio is
  // playing in the background.
  let wakeLock = null;
  async function requestWakeLock() {
    if (!("wakeLock" in navigator) || wakeLock) return;
    try {
      wakeLock = await navigator.wakeLock.request("screen");
      wakeLock.addEventListener("release", () => {
        wakeLock = null;
      });
    } catch {
      wakeLock = null; // e.g. denied while not visible — retried on visibility
    }
  }
  function releaseWakeLock() {
    try {
      wakeLock?.release();
    } catch {
      /* ignore */
    }
    wakeLock = null;
  }
  function onVisibility() {
    pageHidden = document.visibilityState === "hidden";
    if (pageHidden) onNativeAppBackground();
    else onNativeAppForeground();
    const s = get(player);
    logInfo("player", `visibility=${document.visibilityState} index=${s.index} playing=${s.playing} t=${(s.currentTime || 0).toFixed(1)}`,
            null, { important: true });
    if (document.visibilityState !== "visible") return;
    // Coming back to the foreground: re-arm the visualizer's AudioContext (the
    // OS may have suspended it while hidden) and re-take the screen lock if the
    // full-screen player is still up.
    resumeAudio();
    if (get(immersiveOpen) && get(player).playing) requestWakeLock();
    // A frozen page may have missed the app's end-of-list `ended` (events are
    // suppressed until the advance is adopted). The person is looking now:
    // move the queue on, exactly as the element's own `ended` would have.
    if (audio && isNativeEl(audio) && audio.advancedKey && !loadingTrack && get(player).playing) {
      onNativeAdvance({ target: audio });
      return;
    }
    if (audio && isNativeEl(audio) && audio.ended && !loadingTrack && get(player).playing) {
      onEnded({ target: audio });
      return;
    }
    // A resume refused while we were away (the lock-screen play button, a
    // headset click) leaves the transport wedged, and a backgrounded page's
    // timers are throttled to as little as once a minute — so don't make the
    // user wait out a throttled watchdog tick for it. Arm the wedge as overdue
    // and the now-unthrottled interval acts on its next pass.
    if (
      get(player).playing &&
      audio &&
      audio.paused &&
      !switching &&
      !recovering &&
      !loadingTrack &&
      !chasing &&
      !stuckSince
    )
      stuckSince = Date.now() - STUCK_MS;
  }
  // Keep the screen awake only while the full-screen player is open AND playing.
  $: if ($immersiveOpen && $player.playing) requestWakeLock();
  else releaseWakeLock();

  // --- Playback watchdog / auto-recovery -------------------------------------
  // If playback dies on a bug (network drop, decode error, a stalled live
  // transcode) we reload the source and resume at the same position. We must
  // NOT auto-resume a *clean* pause: when another app grabs audio focus (a GPS
  // voice prompt, etc.) the element fires `pause`, onElPause flips the store to
  // paused, and the watchdog then sees playing=false and stays out of the way.
  let watchdog = null;
  let lastPos = -1;
  let lastAdvance = 0;
  let recovering = false;
  let recoverAttempts = 0;
  let recoverFloor = 0; // track time a recovery on a slice must get past to count as progress
  let recoverDeadline = null; // hard timeout so a recovery can't wedge forever
  // Has the current track ever produced audio progress? A track that never has
  // (first play of a cold Deezer track being archived/transcoded server-side)
  // gets a long grace window before we treat a frozen playhead as a stall —
  // reloading too early aborts the in-flight archive and turns slowness into a
  // skip. Reset on every (re)load / restart.
  let hadProgress = false;
  // True while playback is interrupted purely because the network is down: we
  // hold the track + position and resume on reconnect instead of skipping.
  let netWaiting = false;
  const RECOVER_MAX = 4;
  const STALL_MS = 6000; // a track that HAS played but froze → real stall
  const COLD_START_MS = 30000; // a track that never started → let the server work
  const RECOVER_DEADLINE_MS = 12000; // give up on a single recovery attempt
  // How long "the store says playing, the element is paused" has to hold before
  // we treat it as a refused play() rather than a state that's still settling.
  const STUCK_MS = 2500;
  let stuckSince = 0; // when that mismatch was first seen (0 = not stuck)
  let stuckNudges = 0; // attempts made to get this wedge moving again

  function startWatchdog() {
    stopWatchdog();
    lastAdvance = Date.now();
    watchdog = setInterval(() => {
      // A hand-over off Web Audio that had to wait (a switch, a crossfade, a
      // load in flight) is retried here, once the player is between states.
      if (renewWanted) renewElements("retry");
      if (loadingTrack && Date.now() - loadStartedAt > LOAD_STUCK_MS) {
        loadingTrack = false;
        logInfo("load", "load flag held too long: released", null, { important: true });
      }
      if (!audio || switching || recovering || loadingTrack || chasing) return;
      const s = get(player);
      if (!s.playing) {
        // Not trying to play: a clean pause, and none of our business.
        stuckSince = 0;
        stuckNudges = 0;
        return;
      }
      if (audio.paused) {
        // The store wants playback but the element is sitting parked. This is
        // the state a REFUSED play() leaves behind — a resume after a long
        // pause, once the browser has released the paused element's decoder or
        // dropped its buffered resource, and the reload it needs fails or the
        // OS denies audio focus. `play()` returns a rejected promise, which
        // used to be swallowed, and every check below reads currentTime, which
        // simply never moves. So nothing saw it: pause icon over silence, and
        // pressing play again just toggled the store. Frozen until the track
        // was changed by hand.
        //
        // Requiring the state to hold across ticks is what keeps this from
        // fighting the OS: when another app grabs audio focus the element
        // pauses and onElPause mirrors that into the store within ~300ms, so
        // playing=true + paused=true never lasts STUCK_MS unless we're wedged.
        if (!stuckSince) {
          stuckSince = Date.now();
          return;
        }
        if (Date.now() - stuckSince < STUCK_MS) return;
        stuckSince = Date.now();
        // Nudge once — a single refusal is often transient (a racing load, a
        // moment of lost focus). A nudge that doesn't take means the source
        // itself needs rebuilding, which is exactly what recovery does.
        if (stuckNudges++ < 1) {
          setPlaybackStatus("loading");
          startPlayback("watchdog");
        } else if (isNativeEl(audio)) {
          resyncNative("the store plays, the app's player does not");
        } else {
          recoverPlayback();
        }
        return;
      }
      stuckSince = 0;
      stuckNudges = 0;
      if (trackTime() !== lastPos) {
        lastPos = trackTime();
        lastAdvance = Date.now();
        if (trackTime() > 0.25) {
          hadProgress = true;
          setPlaybackStatus("idle");
        }
        return;
      }
      // currentTime frozen while we believe we're playing.
      const frozen = Date.now() - lastAdvance;
      const limit = hadProgress ? STALL_MS : COLD_START_MS;
      // Say WHAT is happening while we wait, so the silence isn't unexplained.
      if (frozen > 1500 && !netWaiting)
        setPlaybackStatus(hadProgress ? "buffering" : "archiving");
      if (frozen > limit) {
        if (isNativeEl(audio)) resyncNative("the position has not moved");
        else recoverPlayback();
      }
    }, 2000);
  }
  function stopWatchdog() {
    clearTimeout(watchdog);
    clearInterval(watchdog);
    watchdog = null;
  }

  /**
   * Start the active element, and NOTICE when it refuses.
   *
   * `play()` rejects for reasons that are entirely normal on mobile — the
   * browser reclaimed a long-paused element's resources and the reload it now
   * needs failed, another app holds audio focus, the source went away. Every
   * one of those used to be swallowed by `.catch(() => {})`, leaving the store
   * on "playing" with a parked element and no path back. Surfacing it lets the
   * watchdog's stuck check act on the next tick instead of never.
   */
  function startPlayback(reason) {
    if (!audio) return;
    const el = audio;
    // A resume is a fresh start for the stall clock: `lastAdvance` is otherwise
    // still sitting at the moment playback stopped, so the very first check
    // after a long pause would read as a minutes-long freeze and reload a track
    // that had simply been paused.
    //
    // `lastPos` is deliberately NOT reset with it. onTime clears the recovery
    // budget on `currentTime > lastPos`, so parking it at -1 makes any position
    // count as progress — which pinned the retry ladder at 1/4 forever and left
    // a permanently broken stream retrying instead of moving on to the next
    // track. Resetting the clock is what a resume needs; the budget isn't ours.
    lastAdvance = Date.now();
    let p;
    try {
      p = el.play();
    } catch {
      return; // synchronous throw (very old engines) — the watchdog picks it up
    }
    if (!p || typeof p.catch !== "function") return;
    p.catch((err) => {
      // Superseded (element swapped) or the user paused meanwhile: not a wedge.
      if (el !== audio || !get(player).playing) return;
      logInfo("audio", `play() refused (${reason}): ${err && err.name}`, null, {
        important: true,
      });
      // The browser wants a user gesture (autoplay policy). Retrying can't help
      // and reloading the source certainly can't — the recovery ladder would
      // just burn its budget and end up SKIPPING a perfectly good track. Show
      // the honest state instead: paused, one tap away from playing.
      if (err && err.name === "NotAllowedError") {
        player.pause();
        setPlaybackStatus("idle");
        return;
      }
      setPlaybackStatus("loading");
      // Hand the retry to the watchdog rather than reloading from here: this
      // fires on every refusal, including the harmless "a newer load() is
      // already on its way" one, and reloading on that would fight it. Arm the
      // wedge as already overdue though, so it acts on its NEXT tick instead of
      // spending two of them confirming what the rejection just told us — the
      // difference between a resume that takes ~2s and one that takes ~6s.
      if (!stuckSince) stuckSince = Date.now() - STUCK_MS;
    });
  }

  function onElError(e) {
    if (e && e.target !== audio) return;
    logInfo("audio", "error code=" + (audio?.error?.code ?? "?"), null, { important: true });
    if (loadingTrack) return; // stale error from the outgoing source
    // The app's player itself failed (nativeplayer.js#noteNativeFault): the
    // page's carries the track on from where it was, instead of reloading it
    // into the player that just broke.
    if (isNativeEl(audio) && !get(nativeAudioWanted)) {
      fallBackToPage();
      return;
    }
    // A failing chase reload (network dropped mid-chase): fold back into the
    // normal recovery path, which parks offline / resumes at the last position.
    if (chasing) cancelSeekChase();
    if (get(player).playing) recoverPlayback();
  }
  function onElStall(e) {
    if (e && e.target !== audio) return;
    // Give buffering a moment; the watchdog handles a sustained freeze.
    if (get(player).playing && !recovering && !switching)
      setPlaybackStatus(hadProgress ? "buffering" : "archiving");
  }
  // The element ran out of buffered data and is waiting for more — surface it
  // right away (faster than the watchdog) so silence isn't unexplained.
  function onElWaiting(e) {
    if (e && e.target !== audio) return;
    if (loadingTrack || recovering || switching) return;
    if (get(player).playing && !netWaiting)
      setPlaybackStatus(hadProgress ? "buffering" : "archiving");
  }

  // Tear down any in-flight recovery so a late loadedmetadata/error can't fire
  // after the track changed OR after the user paused — that stale handler used
  // to re-`play()` a paused track and leave `recovering` stuck (the "pause does
  // nothing / silence with the play icon on" wedge). Safe to call any time.
  let recoverCleanup = null;
  function cancelRecovery() {
    clearTimeout(recoverDeadline);
    recoverDeadline = null;
    if (recoverCleanup) {
      recoverCleanup();
      recoverCleanup = null;
    }
    recovering = false;
  }

  // Reload the current track in place and resume where it died. Capped so a
  // permanently broken stream can't spin in a reload loop, and bounded by a hard
  // deadline so a HUNG reload (upstream that never answers) can't wedge the
  // transport — the whole point: the user's pause must always take effect.
  function recoverPlayback() {
    const cur = get(current);
    if (!cur || !audio || switching || recovering || loadingTrack) return;
    // Network down: don't burn the retry budget or skip the track. Park it and
    // let the reconnect handler resume from the same spot. A downloaded track
    // plays from a local blob, so the network is irrelevant — recover it in
    // place (reloading the object URL) instead of parking or hitting the net.
    if (!curIsBlob && (!navigator.onLine || !get(online))) {
      netWaiting = true;
      setPlaybackStatus("waiting-network");
      return;
    }
    // Ask the server what actually happened, in parallel with this attempt. The
    // element only ever says "it broke"; the server can tell a dead track from a
    // bad moment, and a dead one must not cost four reloads and twelve seconds
    // of silence before we move on.
    probeCurrent(cur, curId);
    if (recoverAttempts >= RECOVER_MAX) {
      failCurrentTrack(); // permanently broken stream — move on
      return;
    }
    cancelSeekWatch();
    recovering = true;
    recoverAttempts++;
    setPlaybackStatus("recovering", { attempt: recoverAttempts, max: RECOVER_MAX });
    const recoverId = curId; // the track this attempt belongs to
    const el = audio;
    const pos =
      el.currentTime > 0.5
        ? trackTime(el)
        : lastKnownTime || get(player).currentTime || 0;
    // The element may still carry preload=none from a paused restore — with it,
    // load() defers fetching and loadedmetadata below would never fire.
    el.preload = "auto";
    const wasSlice = audioOffset > 0.05;
    audioOffset = wasSlice ? pos : 0;
    // A slice reopened at `pos` reports `pos` at its very first timeupdate:
    // that is the reload, not progress (see onTime).
    recoverFloor = wasSlice ? pos + 0.25 : 0;
    el.src = curIsBlob && curBlobUrl ? curBlobUrl : sourceUrl(cur, audioOffset);
    el.load();
    const cleanup = () => {
      clearTimeout(recoverDeadline);
      recoverDeadline = null;
      el.removeEventListener("loadedmetadata", onMeta);
      el.removeEventListener("error", onErr);
      recoverCleanup = null;
      recovering = false;
    };
    recoverCleanup = cleanup;
    const onMeta = () => {
      // The track changed or the element was swapped meanwhile: don't touch it.
      if (recoverId !== curId || el !== audio) {
        cleanup();
        return;
      }
      try {
        // Only seek when the reloaded source actually allows it: forcing it on
        // a still-generating (rangeless) stream made the browser restart the
        // fetch and bounce playback to 0.
        if (!audioOffset && pos > 0 && seekableAt(el, pos)) el.currentTime = pos;
      } catch {
        /* not seekable yet */
      }
      // Only resume if the user still WANTS playback — a recovery must never
      // override a pause the user made while we were reloading.
      if (get(player).playing) el.play().catch(() => {});
      cleanup();
      lastAdvance = Date.now();
      setPlaybackStatus("idle");
    };
    // The reload itself failed (e.g. server 502) OR the deadline fired (a hung
    // upstream): schedule the next attempt with backoff. Once the budget is
    // spent the next call skips the track (or parks it if offline).
    const onErr = () => {
      cleanup();
      // Never 0: whatever reset the budget, a retry is never a tight loop.
      const delay = Math.min(800 * Math.max(1, recoverAttempts), 4000);
      setTimeout(() => {
        if (get(player).playing && recoverId === curId) recoverPlayback();
      }, delay);
    };
    el.addEventListener("loadedmetadata", onMeta);
    el.addEventListener("error", onErr);
    recoverDeadline = setTimeout(() => {
      recoverDeadline = null;
      if (recoverId === curId && el === audio) onErr();
      else cleanup();
    }, RECOVER_DEADLINE_MS);
  }

  // A buffer underrun makes some browsers fire a transient `pause` (immediately
  // followed by `play` once data arrives). Mirroring that blip straight into the
  // store makes the transport block react and fight the element, which can spin
  // into a rapid play/pause oscillation — and once the store reads paused the
  // watchdog bails, so a stuck stream never recovers on its own (you have to
  // restart it by hand). So we DEFER mirroring a pause: only reflect it if the
  // element is still paused a moment later (a genuine, sustained pause — audio
  // focus lost, user paused from the OS), and cancel the pending mirror the
  // instant playback resumes.
  let pauseMirrorTimer = null;
  function cancelPauseMirror() {
    if (pauseMirrorTimer) {
      clearTimeout(pauseMirrorTimer);
      pauseMirrorTimer = null;
    }
  }

  function onElPlay(e) {
    if (e.target !== audio) return;
    cancelPauseMirror(); // resumed — the pause (if any) was just a rebuffer blip
    registerSource(audio); // wires Web Audio only if a visualizer view wants it
    resumeAudio();
    pushPositionState(); // fresh snapshot: the OS interpolates from here
    // A long suspend (mobile lock) can silently rewind the element to 0. If we
    // resume play near the start but knew a later position, restore it. The
    // guard (knew > 2s, now ~0) keeps legit fresh starts at the beginning.
    if (lastKnownTime > 2 && audioOffset + audio.currentTime < 0.5) safeSeek(lastKnownTime);
    // Reflect a NATIVE resume (OS/lock-screen play) back into the store — but
    // NOT while we're mid-recovery/switch/chase, where the play() is ours or a
    // stale handler's: promoting it there would resurrect a playback the user
    // just paused (the "pause won't stick / play button inverted" bug).
    if (!get(player).playing && !recovering && !switching && !chasing)
      player.play();
  }
  function onElPause(e) {
    if (e.target !== audio) return;
    // Freeze the OS playhead at the exact pause position — with positionState
    // only sent on jumps, skipping this would leave it stuck at the last one.
    if (!loadingTrack && !chasing) pushPositionState();
    if (loadingTrack) return; // a load silences the player itself: not a pause
    if (!get(player).playing) return; // already paused in the store (our own doing)
    if (audio.ended) return; // end-of-track is handled by onEnded, not here
    if (chasing) return; // our own programmatic pause while chasing a seek
    cancelPauseMirror();
    pauseMirrorTimer = setTimeout(() => {
      pauseMirrorTimer = null;
      // Still paused, still active, not at the end and still meant to be playing
      // → a real pause (a rebuffer would have fired `play` and cancelled this).
      // The element reports the app's APPLIED playWhenReady, so a buffering
      // player (which keeps it true) can never reach this line.
      if (audio && audio.paused && !audio.ended && get(player).playing) player.pause();
    }, 300);
  }


  // Play telemetry: when the track changes, report how long the previous one
  // was played (feeds Deezer recommendations; server no-ops unless enabled).
  // Only time actually spent PLAYING counts — wall time used to include pauses
  // (an hour paused reported as an hour listened).
  let listenId = null;
  let listenAccum = 0; // ms played so far for the current track
  let listenMark = 0; // timestamp playback last resumed at (0 = paused)
  $: trackListenState($player.playing);
  // Persist an episode's position the moment it's paused — a pause is often the
  // last thing that runs before the tab is backgrounded and frozen.
  // Once per pause, not once per store change while paused: the statement
  // re-runs on every `$player` update, and a volume drag on a paused episode was
  // one forced POST per input event.
  let podWasPlaying = false;
  $: notePodcastPause($player.playing);
  function notePodcastPause(p) {
    if (!p && podWasPlaying) savePodcastProgress(true);
    podWasPlaying = p;
  }
  function trackListenState(p) {
    if (p && !listenMark) listenMark = Date.now();
    else if (!p && listenMark) {
      listenAccum += Date.now() - listenMark;
      listenMark = 0;
    }
  }
  // Closed listens waiting for their turn on the link. The COUNT is closed at
  // the track change itself (closeListen, synchronous); only the request waits
  // for the ladder's last rung. Closing it at the rung charged a title skipped
  // before its rung to the title before it, and never reported the skipped one
  // (the ladder drops the rungs of a track that is left).
  let pendingListens = [];
  function closeListen(nextId = null) {
    if (listenId === nextId) return;
    if (listenId) {
      const played = listenAccum + (listenMark ? Date.now() - listenMark : 0);
      const listened = Math.max(0, Math.round(played / 1000));
      const s = get(player);
      pendingListens.push({ id: listenId, listened, next_id: nextId, context: s.context || null, shuffle: s.shuffle });
    }
    listenId = nextId;
    listenAccum = 0;
    listenMark = get(player).playing ? Date.now() : 0;
  }
  function flushListen(nextId = null) {
    closeListen(nextId);
    const due = pendingListens;
    pendingListens = [];
    sendLeftEpisodes(); // same turn: behind the title chosen
    for (const l of due) {
      noteSession(get(player), l.id, l.listened);
      if (l.context && l.context.kind === "flow") flowHeard(l.id, l.listened);
      api.reportListen(l);
    }
  }

  // ReplayGain, preloaded — never fetched from under a playing track.
  //
  // Normalization is static: loadTrack picks a track's gain at the source
  // handover and holds it for the whole track. So a gain that lands one request
  // later isn't a refinement, it is the volume moving in the middle of a song —
  // which is what "la normalisation s'est activée au milieu du morceau" was.
  //
  // Hence: the CURRENT track and the whole prefetch window are primed together,
  // in one request (lib/gaincache.js), as soon as the queue moves — and the
  // answers are kept on the device, so a track played once never waits for the
  // network again. The window is the same one whose audio is prefetched: what
  // gets its bytes cached ahead gets its gain cached ahead too.
  //
  // How far ahead they are primed. Independent of the audio prefetch depth on
  // purpose: that setting is about mobile DATA, and this is one small request
  // for the whole run — deep enough that skipping a few tracks still lands on
  // known values.
  const GAIN_WINDOW = 8;
  // The player store ticks ~4x a SECOND while audio plays (position updates), so
  // this block runs that often whatever it reads. Everything below the guard is
  // therefore off-limits unless the window actually moved: three comparisons per
  // tick, and real work only on a track/queue change.
  let gainNorm = null;
  let gainIdx = -1;
  let gainQueue = null;
  $: maybePrimeGains($normalization, $player.index, $player.queue);
  function maybePrimeGains(norm, index, queue) {
    if (norm === gainNorm && index === gainIdx && queue === gainQueue) return;
    gainNorm = norm;
    gainIdx = index;
    gainQueue = queue;
    if (norm === "off" || index < 0) return;
    primeGains(queue.slice(index, index + 1 + GAIN_WINDOW)).catch(() => {});
  }

  // Turning normalization on — or changing its level — IS a deliberate act, so
  // it may move the level right now, current track included, even if that means
  // learning its gain at this moment. This is the one mid-track change the rule
  // above doesn't apply to: the user asked for it.
  let lastNorm = get(normalization);
  $: onNormalizationChange($normalization);
  async function onNormalizationChange(level) {
    if (level === lastNorm) return;
    lastNorm = level;
    if (level === "off") return;
    const cur = get(current);
    // Already known: the visualizer's own subscription to the level re-applies
    // it, with no help from here.
    if (!cur || typeof gainFor(cur) === "number") return;
    await primeGains([cur]);
    const g = gainFor(cur);
    if (typeof g === "number" && trackKey(get(current)) === trackKey(cur))
      setElementGain(audio, g, false);
  }

  // How long after a track starts a freshly-learned gain may still be applied to
  // it. Inside this window the track has barely begun (and is often still
  // buffering), so landing the correct level reads as part of the start; past
  // it, it would be an audible jump, and we'd rather this one play un-normalized
  // and be right the next time — the value is cached either way.
  const GAIN_LATE_GRACE = 2;
  async function ensureGain(track) {
    if (get(normalization) === "off" || !track) return;
    if (typeof track.gain === "number") return;
    const cached = knownGain(trackKey(track));
    if (typeof cached === "number") {
      track.gain = cached;
      return;
    }
    if (cached === null || !get(online)) return; // known to have none
    await primeGains([track]);
    const g = gainFor(track);
    if (typeof g !== "number") return;
    // Apply live only if this track is the one currently AUDIBLE — not while a
    // track change is mid-load (loadingTrack), where the outgoing track is still
    // playing and the incoming source hasn't been swapped in yet — and only if
    // it has only just started (see GAIN_LATE_GRACE). loadTrack's own
    // setTrackGain at the handover picks up the value we just cached, so a gain
    // that arrives while the next track is still loading still lands exactly
    // when that track starts.
    if (loadingTrack || trackKey(get(current)) !== trackKey(track)) return;
    if (trackTime() > GAIN_LATE_GRACE) return;
    setElementGain(audio, g, false); // already audible: ramp, don't click
  }

  // Podcast resume: remember the playhead of the current episode so it can be
  // picked up later. Throttled during playback (~5s), forced on pause/hide.
  let lastPodSave = 0;
  function savePodcastProgress(force = false) {
    const cur = get(current);
    if (!cur || !cur.podcast || !audio) return;
    // Only while the element CARRIES this episode: during a change of track
    // (a paused one included: the sleep timer's « fin du titre ») `current` is
    // already the next episode while the element still holds the one that
    // ended, and its position would be written onto the next one.
    if (loadingTrack || trackKey(cur) !== curId) return;
    const now = Date.now();
    if (!force && now - lastPodSave < 5000) return;
    lastPodSave = now;
    const d =
      audio.duration && isFinite(audio.duration) ? audio.duration : cur.duration || 0;
    // `force` also pushes straight to the server (pause / page-hide are often
    // the last code to run before the tab is frozen).
    saveEpisodeProgress(trackKey(cur), trackTime(), d, force);
  }

  // The episode the element carries, from its source to the next change of
  // title: `current` is already the next one when the change is noticed.
  let loadedEpisode = null;
  // Leaving it in the middle keeps its place (« Suivant », another title, an
  // error). `advanced`: the Android app went on by itself, the episode is over
  // and its element already carries the next title.
  function leaveLoadedEpisode(nextId, advanced) {
    const ep = loadedEpisode;
    loadedEpisode = null;
    if (!ep || ep.id === nextId || advanced || !audio || audio.ended) return;
    if (ep.owner !== activeOwner()) return; // the account changed under it
    // An element emptied by an error or chasing a seek reads 0 (or the old place).
    const at = chasing || audio.currentTime < 0.25 ? lastKnownTime : trackTime();
    const own = audioOffset > 0.05 || !isFinite(audio.duration) ? 0 : audio.duration;
    leaveEpisode(ep.id, at, own || ep.duration);
  }

  // Seek requests from other views (e.g. the immersive player). Routed through
  // performSeek so non-seekable live streams are chased instead of reset to 0.
  $: if (audio && $seekTo != null) {
    const t = $seekTo;
    seekTo.set(null);
    performSeek(t);
  }


  // Load a new track onto the active element when the track changes — OR restart
  // the current one when the player navigated to it deliberately even though it
  // carries the same deezer id (a duplicate in the queue, a "restart" prev).
  $: if (audio && $current)
    guard("load", () => {
      if (trackKey($current) !== curId) loadTrack($current);
      else if ($player.seq !== curSeq) restartCurrent();
    });
  // The queue emptied (last track removed): stop and release the element so it
  // doesn't keep playing a track that's no longer current while the UI shows
  // "nothing playing".
  $: if (audio && !$current && curId !== null) teardownAudio();

  function teardownAudio() {
    cancelCrossfade(false);
    trimmedId = null;
    loadToken++; // a load still resolving its source must not attach it now
    loadingTrack = false;
    // The head's hand-over would go on loading `?start=` on the idle element.
    cancelHeadHandover();
    curIsHead = false;
    leaveLoadedEpisode(null, false); // the queue emptied under it
    flushListen(null); // playback stops here: report the last title
    cancelRecovery();
    cancelSwitch();
    cancelSeekChase();
    cancelPendingSeek();
    try {
      audio.pause();
      audio.removeAttribute("src");
      audio.load();
    } catch {
      /* ignore */
    }
    setBlobUrl(null);
    audioOffset = 0;
    curId = null;
    curIsBlob = false;
    buffered.set(0);
    player.setProgress(0, 0);
    setPlaybackStatus("idle");
    clearMediaSession();
  }

  // Nothing is loaded any more: tell the OS so, or the media notification
  // outlives the queue that fed it. Nothing used to clear the session at all —
  // on Android the shim keeps republishing the LAST track's metadata (its
  // `active` flag is derived from title/duration), so emptying the queue left a
  // notification up for a track the player no longer has, with transport
  // buttons that did nothing.
  function clearMediaSession() {
    if (!("mediaSession" in navigator)) return;
    artSeq++; // drop any in-flight artwork fetch for the track we just dropped
    try {
      navigator.mediaSession.metadata = null;
    } catch {
      /* ignore */
    }
    // Duration is half of what makes the session look "active"; a no-argument
    // call is the spec's way of resetting it.
    try {
      navigator.mediaSession.setPositionState?.();
    } catch {
      /* ignore */
    }
    try {
      navigator.mediaSession.playbackState = "none";
      sessionPlaybackState = "none";
    } catch {
      /* ignore */
    }
  }
  // A quality change for the SAME track is handed off gaplessly instead of
  // reloading the element in place.
  $: if (
    audio &&
    $current &&
    trackKey($current) === curId &&
    $quality !== curQ &&
    !switching &&
    !curIsHead && // a head lasts seconds: the hand-over reads the quality itself
    !xfade && // mid-crossfade both elements are in use; apply it on the next load
    !curIsBlob // a downloaded track is a fixed-quality blob; ignore quality changes
  )
    switchQuality($quality);

  // Prefer an on-device download (instant, plays in airplane mode) over the
  // network. Returns { url, blob } — blob true means a revocable object URL.
  // `head: false` refuses the track's head: a crossfade's incoming must be the
  // real stream, because the head lasts seconds and something else is already
  // playing.
  async function resolveSource(track, q, { head = true } = {}) {
    const key = trackKey(track);
    // 1) A permanent download (fixed quality, plays in airplane mode).
    if (isDownloaded(key)) {
      try {
        const u = await getObjectURL(key);
        if (u) return { url: u, blob: true };
      } catch {
        /* fall back to the cache / network */
      }
    }
    // 2) The playback cache (prefetched next track) — check before the network
    //    so a drop right at the track change doesn't stall playback. The cached
    //    bitrate must match the asked quality while online (else stream fresh).
    //    Not on the app's own player while online: a blob plays in a PAGE
    //    <audio>, which the screen going off kills — a skip to a prefetched
    //    title left the app's player (test/native/run.mjs « skip … on one
    //    player »). The app fetches the server's URL itself; offline, the blob
    //    is still the only way to play, so it is kept there.
    if (isCached(key) && !(audio && isNativeEl(audio) && get(online))) {
      try {
        const u = await getCachedAudioURL(key, q);
        if (u) return { url: u, blob: true };
      } catch {
        /* fall back to the network */
      }
    }
    // 3) The HEAD of the track (its first seconds, Opus 64) — enough for the tap
    //    to make a sound at once where the whole file could never arrive, and
    //    loadTrackInner hands over to the full stream before it runs out. Not on
    //    the app's own player: a blob is played in the page, and the native side
    //    would see a six-second track.
    if (audio && !isNativeEl(audio) && head) {
      try {
        const u = await getCachedHeadURL(key);
        if (u) return { url: u, blob: true, head: true };
      } catch {
        /* fall back to the network */
      }
    }
    // 4) Stream from the server.
    return { url: api.streamUrl(trackRef(track), q), blob: false };
  }

  // --- the head of a track: onto the full stream before it runs out ----------
  //
  // A tap on a track whose HEAD is on the device (lib/playcache.js#prefetchHead)
  // starts on those first HEAD_SECONDS — Opus 64, one finished file: at 64 KB/s
  // that is 0.75 s of link, where the whole FLAC cannot arrive at all. The full
  // stream is opened meanwhile on the IDLE element at the point the head ends
  // (`?start=`, so its own zero is that moment and `audioOffset` carries it) and
  // swapped in the way a quality switch is — before the head runs out, so the
  // sound never stops.
  //
  // Every way out is covered: a stream that cannot open in 8 s leaves the head
  // playing to its end, then continues on the same offset (`finishHead`); a seek
  // past the head leaves it at once; a new track cancels the lot; and the head's
  // own `ended` never advances the queue.
  let curIsHead = false; // the element is playing the head, not the track
  let headHandover = null;
  const HEAD_SWITCH_AHEAD = 0.3; // swap this far before the head's own end

  function startHeadHandover(track, token) {
    const head = audio;
    if (!head || !curIsHead) return;
    const incoming = els.find((e) => e !== head);
    if (!incoming) return; // no idle element: the head's end falls back
    // Still sounding the title a skip left (retireElement): it is free in one
    // SKIP_FADE, and the head lasts seconds.
    if (retiring.has(incoming)) {
      retired(incoming).then(() => {
        if (token === loadToken && audio === head && curIsHead && !headHandover) startHeadHandover(track, token);
      });
      return;
    }
    const at = Math.max(0, HEAD_SECONDS - HEAD_SWITCH_AHEAD);
    const h = { track, token, head, incoming, at, done: false, timer: null };
    headHandover = h;
    const isMine = () => headHandover === h && !h.done;
    const cleanup = () => {
      clearTimeout(h.timer);
      needLink(incoming, false);
      incoming.removeEventListener("canplay", swap);
      incoming.removeEventListener("error", onErr);
    };
    const park = () => {
      try {
        incoming.pause();
        incoming.removeAttribute("src");
        incoming.load();
      } catch {
        /* ignore */
      }
    };
    const abandon = (why) => {
      if (!isMine()) return;
      h.done = true;
      headHandover = null;
      cleanup();
      park();
      logInfo("audio", `head kept to its end (${why})`, null, { important: true });
    };
    const onErr = () => abandon("the full stream failed to load");
    function swap() {
      if (!isMine()) return;
      if (token !== loadToken || !curIsHead || audio !== head) return;
      if (trackKey(get(current)) !== trackKey(track)) return;
      // Paused on the head, or not there yet: the head's END does the reload
      // (`finishHead`), which keeps the position; swapping under a paused person
      // would move it.
      if (!get(player).playing || head.currentTime < h.at) return;
      h.done = true;
      headHandover = null;
      cleanup();
      // Both elements stay in the pool: only which one is `audio` changes. The
      // incoming one already WAS the pool's idle element, and mapping the head
      // onto it left `els` holding the same element twice — from the first
      // hand-over on there was no idle element at all: no crossfade, natural or
      // skipped, and no further hand-over (a head then ran out into a gap) until
      // the page was reloaded (test/flowfade/run.mjs, 2026-12-03).
      audio = incoming;
      curIsHead = false;
      curIsBlob = false;
      audioOffset = h.at;
      head.pause();
      registerSource(incoming);
      setElementGain(incoming, gainFor(track));
      if (detachLadder) {
        detachLadder();
        detachLadder = watchAudio(incoming, trackKey(track));
      }
      resumeAudio();
      incoming.play().catch(() => {});
      try {
        head.removeAttribute("src");
        head.load();
      } catch {
        /* ignore */
      }
      setBlobUrl(null);
      player.setProgress(trackTime(), shownDuration());
      pushPositionState();
      logInfo("audio", `head handed over to the stream at ${h.at.toFixed(2)} s`);
    }
    h.swap = swap;
    incoming.preload = "auto";
    syncElementVolume(incoming);
    incoming.muted = head.muted;
    // Its gain before its first sample, as a quality switch does it.
    setElementGain(incoming, gainFor(track));
    // The link is the person's own next sound until the swap: a preload must
    // step aside for it even though this element is paused (lib/netyield.js).
    needLink(incoming, true);
    incoming.src = sourceUrl(track, at);
    incoming.load();
    incoming.addEventListener("canplay", swap);
    incoming.addEventListener("error", onErr);
    h.timer = setTimeout(() => abandon("the full stream took too long"), 8000);
  }

  function cancelHeadHandover() {
    const h = headHandover;
    if (!h) return;
    headHandover = null;
    h.done = true;
    clearTimeout(h.timer);
    needLink(h.incoming, false);
    try {
      h.incoming.pause();
      h.incoming.removeAttribute("src");
      h.incoming.load();
    } catch {
      /* ignore */
    }
  }

  // The head ran to its end with the full stream never becoming playable: go on
  // with the track from where the head stops, through the server's `?start=`,
  // whose own zero is that moment.
  function finishHead() {
    const cur = get(current);
    cancelHeadHandover();
    curIsHead = false;
    curIsBlob = false;
    if (!cur || !audio) return;
    audioOffset = HEAD_SECONDS;
    lastKnownTime = HEAD_SECONDS;
    audio.src = sourceUrl(cur, HEAD_SECONDS);
    audio.load();
    setBlobUrl(null);
    player.setProgress(HEAD_SECONDS, cur.duration || 0);
    if (get(player).playing) startPlayback("head end");
  }

  // The length of the audio the ELEMENT carries: the trim's bounds and every
  // "has it ended?" comparison are about this, and a track's metadata is not it.
  function elementDuration() {
    const d = audio?.duration;
    return d && isFinite(d) ? d : $current?.duration || get(player).duration || 0;
  }

  // The duration the PERSON sees. A source opened at an offset (`?start=`: the
  // head's hand-over, a chased seek) carries only what is LEFT of the track, so
  // its own duration would end the bar early — the track's own length is the
  // truth there. The HEAD is the same trap from the other end: a file of its
  // own holding the track's first HEAD_SECONDS, so its duration (6) is not the
  // track's. Read as one, every rail, the lock screen and the Flow's "time
  // left" showed a six-second title that then grew into the real one at the
  // hand-over — « la transition s'affiche comme une courte piste (6 secs) »
  // (2026-12-04, a « Suivant » overlapped onto a head; test/flowfade/run.mjs).
  function shownDuration() {
    const own = $current?.duration || 0;
    if (curIsHead) return own || get(player).duration || 0;
    if (audioOffset > 0.05 && own) return own;
    return elementDuration();
  }

  function setBlobUrl(url) {
    if (curBlobUrl && curBlobUrl !== url) {
      try {
        URL.revokeObjectURL(curBlobUrl);
      } catch {
        /* ignore */
      }
    }
    curBlobUrl = url;
  }

  // `loadingTrack` gates every timeupdate, the watchdog and the recovery ladder,
  // so a load that dies halfway with it still set leaves the new track PLAYING
  // under a seek bar frozen at 0 and a status that says "loading" for good —
  // with nothing left that would notice. A load therefore always hands the flag
  // back: when it throws (the newest one only; a superseded load's flag belongs
  // to whoever replaced it) and, as the backstop, when the watchdog finds it
  // held for longer than any real load takes.
  let loadToken = 0;
  let loadStartedAt = 0;
  const LOAD_STUCK_MS = 10000;

  function loadTrack(track, opts = {}) {
    const token = ++loadToken;
    return loadTrackInner(track, opts, token).catch((err) => {
      if (token !== loadToken) return;
      loadingTrack = false;
      logInfo("load", `load failed: ${err?.message || err}`, null, { important: true });
      if (get(player).playing) recoverPlayback();
    });
  }

  async function loadTrackInner(track, opts, token) {
    const firstLoad = curId === null;
    // A quality switch (or a hand-over to a fresh element) still preloading is
    // for the track that is leaving: left alive, its `loadedmetadata` seeked
    // the pool's idle element — the one the next crossfade or head hand-over
    // uses — to the OLD title's position.
    cancelSwitch();
    // A crossfade in flight is for a track that is no longer where we are
    // going. Do not restore the outgoing element's level: it is about to be
    // given a new source anyway, and the skip ramp below owns it from here.
    cancelCrossfade(false);
    trimmedId = null;
    // A head belongs to the track that is leaving: its hand-over dies with it.
    cancelHeadHandover();
    curIsHead = false;
    logInfo("load", `${track.podcast ? "episode" : "track"} ${trackKey(track)} "${track.title}"`
      + (firstLoad ? " (first load after restore)" : ""), null, { important: firstLoad });
    // Where to (re)start this track:
    //  - a podcast episode always resumes from its own saved position, whenever
    //    it's loaded (replaying it days later still picks up where you stopped);
    //  - otherwise, only the very first (session-restored) load resumes.
    // The Android app already went on to this track by itself, while the page
    // was frozen behind a locked screen (onNativeAdvance): take its source over
    // where it has reached, instead of loading it again from the start.
    const adopt =
      adoptKey !== null && adoptKey === trackKey(track) && isNativeEl(audio) && !stale(audio)
      && audio.advancedKey === adoptKey;
    const advanced = adoptKey !== null;
    adoptKey = null;
    let resumeAt = 0;
    if (adopt) {
      resumeAt = audio.currentTime || 0;
    } else if (track.podcast) {
      const p = getEpisodeProgress(trackKey(track));
      // A finished episode restarts from the top instead of the credits.
      if (p && !p.done && p.t > 1) resumeAt = p.t;
    } else if (startedAt()) {
      resumeAt = startedAt();
    } else if (firstLoad && $player.currentTime > 1) {
      resumeAt = $player.currentTime;
    }
    // Skip the file's leading silence, when the server has measured it and the
    // user asked for it. Only past a quarter of a second: below that the seek
    // costs more than the silence it saves.
    if (!resumeAt && !adopt) {
      const e = edgesFor(track);
      if (e && e.start > 0.25) resumeAt = e.start;
    }
    leaveLoadedEpisode(trackKey(track), advanced);
    curId = trackKey(track);
    audioOffset = 0;
    closeListen(trackRef(track)); // the outgoing title's play time stops HERE
    // From here, everything that is not the audio itself waits its turn behind
    // it (see lib/ladder.js).
    beginTrack(trackKey(track));
    curQ = get(quality);
    curSeq = get(player).seq;
    lastKnownTime = resumeAt;
    // Per-track volume normalization is applied at the source HANDOVER below
    // (right where the element's src is swapped), NOT here. Setting it now would
    // re-gain the half-second of the OUTGOING track that keeps playing during the
    // async resolveSource() — an audible volume "flash" whenever the next track
    // normalizes louder. Only the lazy ReplayGain backfill starts here (no-op
    // when the gain is already known, which is the common case).
    ensureGain(track);
    recoverAttempts = 0; // fresh track, fresh recovery budget
    stuckSince = 0; // ...and a fresh wedge detector
    stuckNudges = 0;
    hadProgress = false; // this track hasn't produced audio yet (cold-start grace)
    cancelRecovery(); // a recovery for the OUTGOING track must not touch this one
    cancelPauseMirror(); // drop a deferred pause from the outgoing track
    cancelPendingSeek(); // a stale seek must never land on this new track
    cancelSeekChase(); // ditto for a chase targeting the outgoing track
    buffered.set(0); // new source -> nothing loaded yet
    setPlaybackStatus(get(player).playing ? "loading" : "idle");
    // Reset the seek bar NOW — before the (possibly async) source resolve — so a
    // skip never leaves the outgoing track's position/duration on screen, and
    // gate onTime so a late timeupdate from the old source can't write it back.
    loadingTrack = true;
    loadStartedAt = Date.now();
    player.setProgress(resumeAt, track.duration || 0);
    // A listen party announces the change now, not at its next look: guests
    // stop the old track a quarter of a second sooner.
    partyPoke();

    // A manual skip with the crossfade on: overlap the two tracks over the
    // (short, user-set) skip duration. Where that cannot be done — no Web Audio
    // to blend through, a podcast, nothing audible yet, a duration of 0 — it
    // falls through to the softened cut below.
    if (!adopt && !opts.hard && skipOverlapWanted(track, firstLoad || !!startedAt())) {
      const fade = skipFadeSeconds();
      const done = await startSkipCrossfade(track, fade, token);
      if (done) return;
      if (token !== loadToken) return; // superseded while arming
      // Not blended: the arming dropped the incoming element, carry on cutting.
    }

    // A manual skip cuts hard by default. With the crossfade on, soften it:
    // a ramp short enough to be inaudible as a delay, long enough to kill the
    // click of a cut mid-waveform. Deliberately NOT an overlap — a skip is
    // meant to be immediate; the overlap is for the end of a track.
    const soften =
      !adopt && !firstLoad && get(crossfadeEnabled) && get(crossfadeOnSkip) && get(player).playing;
    // Not the head when the title resumes past it (a restored session, an
    // episode): the seek clamped to the head's end and the title resumed at
    // 0:06 instead of where it was left.
    const srcPromise = adopt
      ? Promise.resolve({ url: audio.src, blob: false })
      : resolveSource(track, curQ, { head: resumeAt < HEAD_SECONDS - 0.5 });
    // A softened pause still on its way down (a skip pressed right after a
    // pause): it finishes its ramp — a new source now would cut it where it
    // is — but no longer pauses anything; the load owns the element.
    const pausing =
      pauseFade && pauseFade.el === audio && pauseFade.done && !pauseFade.settled ? pauseFade : null;
    endSoftPause();
    rampOnPlay = null; // the load sets this element's gain itself, below
    if (soften) {
      fadeElement(audio, 0, SKIP_FADE);
      // On the fade's own clock, never a bare timer: in the background a
      // timer can hold the skip for up to a minute (graph.js#fadeDone).
      await fadeDone(audio, SKIP_FADE);
    } else if (pausing && pausing.done) await pausing.done;
    const src = await srcPromise;
    // A newer load may have superseded us while reading the blob from IndexedDB.
    // By its TOKEN, not the id: A → B → A leaves the id equal for the first
    // load of A, which then attached too (two requests for A, and its blob URL
    // revoked under the element by the second).
    if (token !== loadToken) {
      if (src.blob) {
        try {
          URL.revokeObjectURL(src.url);
        } catch {
          /* ignore */
        }
      }
      return; // the superseding load owns loadingTrack from here
    }
    setBlobUrl(src.blob ? src.url : null);
    curIsBlob = src.blob;
    curIsHead = !!src.head;
    curPodcast = !!track.podcast;
    loadedEpisode = track.podcast
      ? { id: trackKey(track), duration: track.duration || 0, owner: activeOwner() }
      : null;
    // A track change is where the processed path is tried again after a
    // measured fault, once its retry is due (lib/audio/output.js): the source
    // is being replaced anyway, so routing the element now is inaudible, and
    // the context it goes into is a fresh one.
    if (!adopt) retryIfDue();
    // The path went direct while this element was routed through Web Audio,
    // which it can never leave: the new track goes onto a fresh element. The
    // outgoing sound is being cut here anyway (a new source), so this is the
    // one hand-over that costs nothing.
    if (stale(audio)) swapToFresh("track change");
    // A paused session-restore boot must not buffer audio in the background —
    // that silently burned data on EVERY app launch. preload=none defers the
    // fetch until the user actually presses play (play() triggers the load).
    audio.preload = firstLoad && !get(player).playing ? "none" : "auto";
    if (detachLadder) detachLadder();
    detachLadder = watchAudio(audio, trackKey(track));
    if (!(adopt && audio.adopt(trackKey(track)))) {
      // A newer native advance landed while this adopt was in flight: do not
      // reattach the older source over the app's current one. The newer
      // nsadvance already moved the queue; its own load will attach it.
      if (adopt && isNativeEl(audio) && audio.advancedKey && audio.advancedKey !== trackKey(track)) {
        loadingTrack = false;
        return;
      }
      if (isNativeEl(audio)) audio.dropAdvance();
      audio.src = src.url;
      audio.load();
    }
    // The element is silent from here until it buffers, so the fade gain can be
    // set without a click: a softened skip rises over the same short ramp it
    // fell on, anything else simply goes back to unity (a cancelled crossfade
    // may have left it ducked).
    if (soften) {
      setFade(audio, 0);
      fadeElement(audio, 1, SKIP_FADE);
    } else {
      setFade(audio, 1);
    }
    loadingTrack = false; // new source attached — accept its timeupdates again
    lastAdvanceKey = null; // the next native advance may name this key again
    // The outgoing audio is silenced the instant its src is reassigned above, so
    // flip the normalization gain to THIS track's value now — synced to the
    // audible handover. The new source is still buffering (silent) here, so we
    // SNAP the gain (setTrackGain's default): it's fully in place before the
    // first audible sample, and — crucially — it can't carry the previous track's
    // gain into the start of this one, even when this track plays instantly from
    // the prefetch cache. track.gain is preloaded for upcoming tracks (see the
    // reactive below), so the snapped value is already the correct one, with no
    // unity-then-correct jump. No-op unless normalization is on.
    const handoverGain = gainFor(track);
    setElementGain(audio, handoverGain);
    // What the normalization ACTUALLY got at this track's start, in the log the
    // app already keeps: "none" here is the whole answer when a person reports
    // that tracks are not levelled (the value is the server's `Track.gain` —
    // null means the track was never measured, and no client can invent it),
    // and a number here with a flat-sounding library means it is the SETTING.
    logInfo(
      "load",
      `gain ${typeof handoverGain === "number" ? handoverGain.toFixed(1) + " dB" : "none"}`
        + ` (normalisation ${$normalization}) for ${trackKey(track)}`,
      null,
      { important: false }
    );
    if (src.blob) touch(trackKey(track)); // bump LRU recency

    if (resumeAt > 0 && !adopt) seekOnceLoaded(resumeAt);
    if ($player.playing) startPlayback("load");
    // Seed duration from metadata right away so the seek bar is correct before
    // the first timeupdate (live transcodes report no duration).
    player.setProgress(resumeAt, track.duration || 0);
    // The head is only the first seconds: open the full stream on the idle
    // element NOW and move onto it before the head runs out. A paused load does
    // not (nothing is being heard, and its end falls back on its own).
    if (src.head && get(player).playing) startHeadHandover(track, token);
    pushRecent(track);
    // Title and artist on the lock screen NOW: it is local, it costs nothing,
    // and a notification that names the previous track is a bug. The artwork is
    // the part that costs a request, so it waits its turn below.
    updateMediaSession(track, { art: false });

    // THE LADDER. Everything from here is about the track that is loading, and
    // none of it IS the track. Fired here it was six requests racing the audio
    // on one connection; behind it, in order, it is six requests the listener
    // never waits for. See lib/ladder.js.
    whenReady(TIER.ART, async () => {
      // Keep this track's artwork on the device (best effort, tiny, evictable):
      // what you have played should still show its real pochette offline. Doing
      // it FIRST also means the lock screen is served from the blob this just
      // stored — the two used to fetch the same cover twice per track change.
      await cacheCoverFor(track).catch(() => {});
      updateMediaSession(track);
    });
    // The animation asks for the tempo and the genre; a second late is fine,
    // silence is not.
    whenReady(TIER.VERDICT, () => primeAnalyses([trackKey(track)]));
    whenReady(TIER.EXTRA, () => {
      flushListen(trackRef(track));
      // Measure this track and the next one. The next one is the point: a
      // crossfade needs its bounds before it starts, and the server only
      // measures what is already archived — so a track is trimmed from the play
      // AFTER the one that archived it, never on first contact.
      primeEdgesAround(track);
    });
  }

  // Restart the already-loaded track from the top (same deezer id, new queue
  // slot or a deliberate "restart"). Avoids a full reload of the element.
  function restartCurrent() {
    cancelCrossfade();
    trimmedId = null;
    curSeq = get(player).seq;
    lastKnownTime = 0;
    hadProgress = false;
    cancelRecovery();
    cancelPendingSeek(); // a pending resume-seek would undo the restart
    cancelSeekChase(); // so would a chase still aiming at an old target
    if (audioOffset) {
      audioOffset = 0;
      loadTrack($current, { hard: true });
      return;
    }
    try {
      audio.currentTime = 0;
    } catch {
      /* not seekable yet */
    }
    player.setProgress(0, $current?.duration || get(player).duration || 0);
    recoverAttempts = 0;
    if (get(player).playing) startPlayback("restart");
    if (startedAt()) performSeek(startedAt());
  }
  // The second a playlist resumed asked this very start to begin at.
  function startedAt() {
    const { startAt, seq } = get(player);
    return startAt && startAt.seq === seq ? startAt.at : 0;
  }

  // Back online after a network drop: clear the wait, reset the retry budget and
  // resume from the same position (the element may have emptied during the
  // outage, so go through recoverPlayback to reload + reseek).
  $: if ($online && netWaiting) resumeAfterNetwork();
  function resumeAfterNetwork() {
    netWaiting = false;
    recoverAttempts = 0;
    lastAdvance = Date.now();
    if (audio && get(current) && get(player).playing) recoverPlayback();
  }

  // A track we couldn't play at all (no playable source / archiving failed /
  // repeated decode errors). Skip to the next one instead of freezing.
  function failCurrentTrack(message = "Titre indisponible, passage au suivant") {
    cancelRecovery();
    cancelSwitch();
    setPlaybackStatus("error");
    const s = get(player);
    toasts.push(message, "error");
    notePlaybackFault(message);
    if (s.index < s.queue.length - 1) player.next();
    else player.halt();
  }

  // Deezer off or out, said by the server (the probe's `cause`, the same code
  // the stream refuses with in `X-NS-Error`, which <audio> cannot read): no
  // verdict about the title, but no reload either — every retry would meet the
  // same 503. The title is passed at once (the next one may be archived), with
  // ONE toast per run of refusals, and a queue that is all Deezer stops after
  // PROVIDER_SKIPS_MAX titles with its cause: the native player's rule
  // (nz-core player/fault.rs, PROVIDER_SKIPS_MAX = 10).
  const PROVIDER_SKIPS_MAX = 10;
  let providerSkips = 0;
  function passRefused(sentence) {
    cancelRecovery();
    cancelSwitch();
    setPlaybackStatus("error");
    const s = get(player);
    providerSkips++;
    const last = s.index >= s.queue.length - 1 || s.repeat === "one";
    notePlaybackFault(sentence);
    if (last || providerSkips >= PROVIDER_SKIPS_MAX) {
      providerSkips = 0;
      toasts.push(`${sentence} : lecture arrêtée`, "error", 5000);
      player.halt();
      return;
    }
    if (providerSkips === 1) toasts.push(`${sentence} : titres non archivés passés`, "error", 4000);
    player.next();
  }

  // One probe per track, fired the first time a track misbehaves. A verdict of
  // "unavailable" ends the track there and then — no retries, no waiting — and
  // is remembered so every list shows it and the replacement flow can offer to
  // fix it. Anything else (network, a 502, an inconclusive answer) leaves the
  // normal recovery running: a bad minute must never condemn a good track.
  let probedId = null;
  async function probeCurrent(track, id) {
    if (!track || probedId === id || curIsBlob || !get(online)) return;
    probedId = id;
    let verdict;
    try {
      verdict = await api.probeTrack(trackRef(track));
    } catch {
      return; // couldn't ask — recovery carries on as before
    }
    if (curId !== id) return; // we already moved on
    const refusal = providerRefusal(verdict);
    if (refusal) {
      passRefused(refusal);
      return;
    }
    // YouTube held off, switched off or refused to this account: the server
    // answers every reload of this title the same way. Pass it now, with the
    // cause (it used to cost four reloads and end on « Titre indisponible »).
    const ytRefusal = sourceRefusal(verdict);
    if (ytRefusal) {
      logInfo("audio", `probe: ${trackKey(track)} refused by YouTube (${verdict.cause})`, null, {
        important: true,
      });
      failCurrentTrack(`${ytRefusal} : titre passé`);
      return;
    }
    if (!verdict || verdict.available) return;
    logInfo("audio", `probe: ${trackKey(track)} is unavailable — skipping`, null, {
      important: true,
    });
    markUnavailable(trackKey(track));
    failCurrentTrack("Titre indisponible — tu peux le remplacer");
  }

  // Apply a target time, immediately if the element can already seek, else once
  // its metadata is (re)loaded.
  function safeSeek(t) {
    try {
      if (audio.readyState >= 1) {
        audio.currentTime = elementTime(t);
        return;
      }
    } catch {
      /* fall through to the deferred path */
    }
    seekOnceLoaded(t);
  }

  // -- robust seeking ---------------------------------------------------------
  // A FIRST play streams from a live source (the archive downloading, or a
  // transcode being generated): no Content-Length, no range support. Setting
  // currentTime outside its buffered region makes the browser re-fetch the URL,
  // get a fresh full stream back, and reset playback to 0 — the "seek snaps
  // back to the start" bug (then the stall watchdog reloaded and lost the
  // position again). So every user seek goes through performSeek: an in-range
  // target seeks immediately; otherwise we CHASE it — keep playing while the
  // growing buffer reaches the target, and after a few seconds reload the URL
  // once (the server archives/caches WHILE it streams, so by then it usually
  // serves a finished file WITH range support) and land the seek as soon as
  // the element allows it.
  let chase = null; // { t, el, onAvail, reloadTimer, capTimer }
  let chasing = false; // gates transport auto-play / pause mirroring / onTime
  // A stream opened at an offset (`?start=`, the server's answer for a source a
  // byte range cannot seek) starts its own clock at 0 where the track is at
  // `audioOffset`: everything the person sees and every track-time decision
  // goes through these two.
  let audioOffset = 0;
  function trackTime(el = audio) {
    if (!el) return 0;
    return trackTimeOf(el.currentTime, el === audio ? audioOffset : 0);
  }
  function elementTime(t) {
    return elementTimeOf(t, audioOffset);
  }
  function sourceUrl(track, at = 0) {
    return api.streamUrl(trackRef(track), curQ, at > 0.05 ? at : 0);
  }

  function performSeek(t) {
    if (!audio || !curId) return;
    // The end of the track is no longer where the fade assumed it was.
    cancelCrossfade();
    trimmedId = null;
    const dur = get(player).duration;
    t = Math.max(0, dur ? Math.min(t, Math.max(0, dur - 0.2)) : t);
    // The head only holds the first seconds: a seek past it leaves the head for
    // the full stream AT the target, in one request (`?start=`), no chase.
    if (curIsHead && t > HEAD_SECONDS - 0.5) {
      cancelHeadHandover();
      curIsHead = false;
      curIsBlob = false;
      audioOffset = t;
      lastKnownTime = t;
      audio.src = sourceUrl($current, t);
      audio.load();
      setBlobUrl(null);
      cancelSeekChase();
      cancelPendingSeek();
      player.setProgress(t, dur);
      if (get(player).playing) startPlayback("head seek");
      return;
    }
    cancelSeekChase(); // a new seek supersedes a chase in progress
    cancelPendingSeek(); // ...and a target still waiting for metadata
    // Reflect the intent on the bar right away (also stops the thumb snapping
    // back under the pointer between input events while dragging).
    player.setProgress(t, dur);
    // Behind the start of a slice: its own zero is the offset, so the element
    // cannot reach back. Decided BEFORE the plan, which reads the element's
    // ranges: they are in ELEMENT time, where a track time behind the offset is
    // just a small number the slice has buffered — the seek went « direct » and
    // landed on the slice's start. Ask the server for a new one, without
    // landing on 0.
    if (audioOffset > 0.05 && t < audioOffset - 0.5) {
      startSeekChase(t, dur, { hold: true });
      return;
    }
    const plan = seekPlan(audio, elementTime(t), { direct: curIsBlob || isNativeEl(audio) });
    if (plan === "direct") {
      safeSeek(t);
      watchSeek(t, dur);
      return;
    }
    if (plan === "defer") {
      seekOnceLoaded(t);
      return;
    }
    startSeekChase(t, dur);
  }

  let seekWatch = null;
  function cancelSeekWatch() {
    if (!seekWatch) return;
    const { el, timer, check } = seekWatch;
    seekWatch = null;
    clearTimeout(timer);
    el.removeEventListener("seeked", check);
    el.removeEventListener("timeupdate", check);
  }
  function watchSeek(t, dur = 0) {
    cancelSeekWatch();
    const el = audio;
    if (!el || curIsBlob) return;
    const at = Date.now();
    const elT = elementTime(t);
    const check = () => {
      if (el !== audio || seekWatch?.el !== el) {
        cancelSeekWatch();
        return;
      }
      const verdict = seekVerdict({
        position: el.currentTime,
        target: elT,
        startedAt: at,
        now: Date.now(),
        readyState: el.readyState,
      });
      if (verdict === "landed") {
        // A seek that arrived is over: later positions are playback, not a miss.
        cancelSeekWatch();
        return;
      }
      if (verdict !== "lost") return;
      cancelSeekWatch();
      logInfo("audio", `seek to ${t.toFixed(1)} s did not land: chasing`, null, { important: true });
      startSeekChase(t, dur);
    };
    const timer = setTimeout(check, SEEK_LAND_MS + 50);
    seekWatch = { el, timer, check };
    el.addEventListener("seeked", check);
    el.addEventListener("timeupdate", check);
  }

  function startSeekChase(t, dur = 0, opts = {}) {
    const el = audio;
    if (!el) return;
    cancelSeekWatch();
    const shown = dur || get(player).duration;
    const onAvail = () => {
      if (!chase || chase.hold) return;
      // In the time of the source the element carries NOW: the chase's own
      // reload changes the offset (reloadForChase), and a target computed at
      // the start landed the old offset too early.
      const elT = elementTime(t);
      if (!seekableAt(chase.el, elT)) return;
      const target = chase.el;
      cancelSeekChase();
      try {
        target.currentTime = elT;
      } catch {
        /* lost the race — give up quietly */
      }
      player.setProgress(t, shown);
      if (get(player).playing) target.play().catch(() => {});
    };
    chase = { t, el, hold: !!opts.hold, onAvail, reloadTimer: null, capTimer: null };
    chasing = true;
    // Listeners live on the ELEMENT, so they survive the reload's src change.
    el.addEventListener("progress", onAvail);
    el.addEventListener("canplay", onAvail);
    el.addEventListener("timeupdate", onAvail);
    // The reload that makes the target reachable is made WHEN THE SERVER HAS THE FILE
    // (a length and byte ranges), not blind after a fixed wait: a reload while the
    // download is still going gets another generated stream back, silence and the
    // start of the track. Until then the sound goes on from where it is. Backward
    // seeks wait the same way (a forward-only stream never re-buffers what is behind).
    chase.reloadTimer = setTimeout(pollReady, 600);
    // Give up silently after a while — the bar falls back to the real position.
    chase.capTimer = setTimeout(cancelSeekChase, 90000);
    player.setProgress(t, shown);
    if (!chase.hold) onAvail(); // in case it became seekable between the check and now
  }

  async function pollReady() {
    if (!chase) return;
    const mine = chase;
    const cur = get(current);
    let wait = SEEK_WAIT_MS;
    let stop = false;
    if (cur && !curIsBlob && get(online)) {
      let verdict;
      try {
        verdict = readiness(await api.streamReady(trackRef(cur), curQ));
      } catch (err) {
        verdict = readiness(err && err.body, (err && err.status) || 0);
      }
      if (chase !== mine) return;
      if (verdict.mode === "ready") {
        reloadForChase(mine, 0);
        return;
      }
      if (verdict.mode === "offset") {
        reloadForChase(mine, mine.t);
        return;
      }
      wait = verdict.retryMs || wait;
      stop = verdict.mode === "stop";
    }
    if (chase !== mine) return;
    if (stop) {
      cancelSeekChase();
      return;
    }
    mine.reloadTimer = setTimeout(pollReady, wait);
  }

  function reloadForChase(mine, offsetT = 0) {
    const cur = get(current);
    if (!mine || !cur || curIsBlob || !get(online)) return;
    const el = mine.el;
    el.pause();
    el.preload = "auto";
    const at = offsetT > 0.05 ? Math.max(0, offsetT) : 0;
    audioOffset = at;
    el.src = sourceUrl(cur, at);
    el.load();
    if (!at && mine.t > 0.05) {
      // The whole file, from its start: the target is reachable in it, so the
      // chase lands it (a « hold » was only about the slice that just left —
      // kept, it left the element paused until the 90 s cap).
      mine.hold = false;
      return;
    }
    // A slice opened at the target (or the very start asked for): play it.
    cancelSeekChase();
    lastKnownTime = at;
    player.setProgress(at, get(player).duration);
    if (get(player).playing) startPlayback("offset");
  }

  function cancelSeekChase() {
    cancelSeekWatch();
    if (!chase) return;
    const { el, onAvail, reloadTimer, capTimer } = chase;
    el.removeEventListener("progress", onAvail);
    el.removeEventListener("canplay", onAvail);
    el.removeEventListener("timeupdate", onAvail);
    clearTimeout(reloadTimer);
    clearTimeout(capTimer);
    chase = null;
    chasing = false;
  }
  // Gapless quality switch: buffer the new bitrate on the idle element at the
  // current position, then swap playback over once it can play through. Keeps
  // the position to the element's full precision so there's no audible jump.
  // Abort an in-flight quality switch and keep the CURRENT element as-is, so a
  // user pause during a (possibly hung) preload takes effect immediately on the
  // still-playing element instead of waiting out the 8s deadline.
  let switchCleanup = null;
  function cancelSwitch() {
    if (switchCleanup) {
      switchCleanup();
      switchCleanup = null;
    }
    // A hand-over off Web Audio is a switch too (renewElements): a pause drops
    // it, and the watchdog moves the source across quietly instead.
    if (renewCleanup) renewCleanup();
    switching = false;
  }

  function switchQuality(newQ) {
    const cur = get(current);
    const incoming = els.find((e) => e !== audio);
    if (!audio || !cur || !incoming) return;
    // No network: the preload below could never succeed. Keep the current
    // stream playing and adopt the new quality for the next load — also aligns
    // curQ so the reactive block doesn't re-trigger this on every store change.
    if (!get(online)) {
      curQ = newQ;
      return;
    }
    cancelSeekChase(); // the swap changes elements — a chase would misfire
    forceRetired(incoming); // a quality change does not wait on a skip's tail
    switching = true;
    const old = audio;
    // Where the playing element IS, read when it is needed: the preload takes
    // a moment (replaying it is heard), and a seek made meanwhile must hold.
    // The offset is the OLD source's and stays until the swap: cleared here it
    // left a slice that kept playing (preload, cancel, abort) 5.7 s behind.
    const here = () => (audio === old ? trackTime() : 0);
    syncElementVolume(incoming);
    incoming.muted = audio.muted;
    incoming.preload = "auto"; // may carry preload=none from a paused restore
    incoming.src = api.streamUrl(trackRef(cur), newQ);
    incoming.load();

    let done = false;
    let failTimer = null;
    // Paused until the swap, so netyield does not see it wanting the link: say
    // so (the person asked for this), until it is promoted or dropped.
    needLink(incoming, true);
    const onMeta = () => {
      try {
        incoming.currentTime = here();
      } catch {
        /* not seekable yet */
      }
    };
    const cleanup = () => {
      clearTimeout(failTimer);
      switchCleanup = null;
      needLink(incoming, false);
      incoming.removeEventListener("loadedmetadata", onMeta);
      incoming.removeEventListener("canplay", swap);
      incoming.removeEventListener("error", abort);
    };
    // Tear down the incoming preload without swapping, keeping the current
    // element playing. Used both by a user pause mid-switch (cancelSwitch) and
    // as the base of `abort`.
    switchCleanup = () => {
      if (done) return;
      done = true;
      cleanup();
      try {
        incoming.pause();
        incoming.removeAttribute("src");
        incoming.load();
      } catch {
        /* ignore */
      }
      curQ = newQ; // adopt for the next load; avoids an instant retry loop
      switching = false;
    };
    // The preload failed (404/network) or stalled past the deadline: DON'T hand
    // playback to a dead element (that used to kill the audio outright) — keep
    // playing at the old bitrate and apply the new quality on the next load.
    const abort = () => {
      if (done) return;
      const teardown = switchCleanup;
      teardown && teardown();
      toasts.push("Qualité appliquée au prochain titre", "info");
    };
    const swap = () => {
      if (done) return;
      done = true;
      cleanup();
      // Bail if the track changed underneath us while preloading.
      if (trackKey(get(current)) !== trackKey(cur)) {
        switching = false;
        return;
      }
      if (audio !== old) {
        switching = false;
        return;
      }
      const target = here();
      const off = Math.abs(incoming.currentTime - target);
      try {
        // Close the gap the preload opened when the bytes are there; past 1.5 s
        // it is a seek the person made, honoured whatever it costs.
        if (off > 0.05 && (bufferedAt(incoming, target) || off > 1.5)) incoming.currentTime = target;
      } catch {
        /* ignore */
      }
      audio = incoming; // make it active BEFORE play so the handlers accept it
      audioOffset = 0; // the new source is the whole file
      curQ = newQ;
      registerSource(incoming);
      // The idle element still carries the gain of whatever it last played (a
      // crossfade's incoming track, two songs ago): this is the same track.
      setElementGain(incoming, gainFor(cur));
      resumeAudio();
      // Recompute intent at SWAP time — a pause made during the preload must not
      // be undone by a stale `wasPlaying` captured when the switch started.
      if (get(player).playing) incoming.play().catch(() => {});
      old.pause();
      try {
        old.removeAttribute("src");
        old.load();
      } catch {
        /* ignore */
      }
      switching = false;
    };
    incoming.addEventListener("loadedmetadata", onMeta);
    incoming.addEventListener("canplay", swap); // enough buffered at `pos` to start
    incoming.addEventListener("error", abort); // dead source -> abort, don't swap
    // Deadline: a preload that can't get ready in time is abandoned (it used to
    // force-swap onto a possibly broken element and kill playback).
    failTimer = setTimeout(abort, 8000);
  }


  // --- leaving Web Audio (lib/audio/output.js) --------------------------------
  //
  // On some outputs the processed path loses audio (a Bluetooth car radio: the
  // music sounds sped up, with pieces cut out), and the policy then says
  // DIRECT. But an element routed through createMediaElementSource stays routed
  // for its whole life, so the only way off the graph is a NEW element: the idle
  // one is simply replaced, and the playing one hands its track over to its
  // replacement at the position it has reached, the way a quality switch does.
  // Where that cannot land cleanly (a live first-play stream that cannot seek)
  // it waits for the next track, whose new source goes onto a fresh element
  // anyway (loadTrack → swapToFresh).
  let renewWanted = false;
  let renewCleanup = null;
  // The track a mid-song hand-over already failed on: not tried again while it
  // plays (each try is a new request for the stream), only once it is paused or
  // when the next track loads.
  let renewDeferredFor = null;
  let stopPace = null;

  // An element discarded for good: no listener of ours left on it, nothing
  // playing, and nothing the graph keeps for it.
  function disposeEl(el) {
    if (!el) return;
    for (const [ev, fn] of EL_EVENTS) el.removeEventListener(ev, fn);
    stopElement(el);
    releaseElement(el);
    if (isNativeEl(el)) el.release();
  }

  // An element that must be replaced: routed through Web Audio while the path
  // is direct (it can never leave the graph), or played by the wrong player
  // (the app's own one, or the page's, whichever the setting no longer asks
  // for).
  function stale(e) {
    if (!e) return false;
    if (isDirect() && isWired(e)) return true;
    return isNativeEl(e) !== get(nativeAudioWanted);
  }

  // The idle element, if routed and not in use, is replaced at once: nothing
  // is playing on it.
  function renewIdle() {
    const idle = els.find((e) => e !== audio);
    if (!idle || !stale(idle) || switching) return;
    if (xfade && (xfade.el === idle || xfade.old === idle)) return;
    const el = makeEl();
    els = els.map((e) => (e === idle ? el : e));
    disposeEl(idle);
  }

  // Put a fresh element in the active one's place, with no hand-over — for the
  // moments its sound is being cut anyway (a new track) or is not playing.
  function swapToFresh(reason) {
    const old = audio;
    if (pendingSeek && pendingSeek.el === old) cancelPendingSeek();
    const el = makeEl();
    els = els.map((e) => (e === old ? el : e));
    audio = el;
    registerSource(el);
    disposeEl(old);
    renewIdle();
    renewWanted = els.some(stale);
    logInfo("audio", `fresh element from here (${reason}, ${isNativeEl(el) ? "app player" : "page player"})`, null, { important: true });
    return el;
  }

  function currentSourceUrl(cur) {
    if (curIsBlob && curBlobUrl) return curBlobUrl;
    return cur ? api.streamUrl(trackRef(cur), curQ) : null;
  }

  function renewElements(reason) {
    if (!audio || !els.some(stale)) {
      renewWanted = false;
      return;
    }
    renewWanted = true;
    // Mid-transition states own the elements; the head's own hand-over owns them
    // too, and the watchdog tries again later.
    if (switching || recovering || chasing || loadingTrack || xfade || curIsHead) return;
    // An element playing a slice has its own zero at `audioOffset`: its
    // position is not the source's. The next track's load moves it.
    if (audioOffset > 0.05) return;
    renewIdle();
    if (!stale(audio)) {
      renewWanted = false;
      return;
    }
    const cur = get(current);
    if (!cur || !curId) {
      swapToFresh(reason);
      return;
    }
    // Nothing is being heard from it: move the source across quietly.
    const quiet = !get(player).playing || audio.readyState < 2;
    if (!quiet && renewDeferredFor === curId) return;
    if (quiet) {
      moveSourceToFresh(cur, reason);
      return;
    }
    handOverToFresh(cur, reason);
  }

  // The current track onto a fresh element, at the position it had reached.
  function moveSourceToFresh(cur, reason) {
    const old = audio;
    const pos = old.readyState >= 1 && old.currentTime > 0 ? trackTime(old) : get(player).currentTime || 0;
    const preload = old.preload;
    const wasSlice = audioOffset > 0.05;
    const url = curIsBlob ? currentSourceUrl(cur) : sourceUrl(cur, wasSlice ? pos : 0);
    const el = swapToFresh(reason);
    el.preload = preload;
    if (detachLadder) {
      detachLadder();
      detachLadder = watchAudio(el, curId);
    }
    audioOffset = curIsBlob || !wasSlice ? 0 : pos;
    el.src = url;
    el.load();
    setElementGain(el, gainFor(cur));
    if (pos > 0 && !audioOffset) seekOnceLoaded(pos);
    if (get(player).playing) startPlayback(reason);
  }

  // The app's player failed under the playing track: whatever was recovering
  // or chasing it belongs to the broken element.
  function fallBackToPage() {
    cancelRecovery();
    if (chasing) cancelSeekChase();
    const cur = get(current);
    if (!cur || !curId) {
      swapToFresh("app player failed");
      return;
    }
    moveSourceToFresh(cur, "app player failed");
  }

  function handOverToFresh(cur, reason) {
    const old = audio;
    const incoming = makeEl();
    switching = true;
    incoming.preload = "auto";
    // Its gain before its first sample: on the direct path it is part of the
    // element's volume, which registerSource applies at the swap.
    setElementGain(incoming, gainFor(cur));
    incoming.src = currentSourceUrl(cur);
    incoming.load();
    let done = false;
    let failTimer = null;
    // Aim where the playing element is NOW, and again at the swap: the preload
    // takes a moment, and replaying that moment would be heard as a stutter.
    const onMeta = () => {
      try {
        incoming.currentTime = old.currentTime;
      } catch {
        /* not seekable yet */
      }
    };
    const cleanup = () => {
      clearTimeout(failTimer);
      renewCleanup = null;
      incoming.removeEventListener("loadedmetadata", onMeta);
      incoming.removeEventListener("canplay", swap);
      incoming.removeEventListener("error", onErr);
    };
    const abandon = (why) => {
      if (done) return;
      done = true;
      cleanup();
      disposeEl(incoming);
      switching = false;
      renewWanted = true; // the next track change, or a quiet moment, does it
      if (why !== "cancelled") renewDeferredFor = trackKey(cur);
      logInfo("audio", `hand-over to a fresh element postponed (${why})`, null, { important: true });
    };
    const onErr = () => abandon("the fresh element failed to load");
    renewCleanup = () => abandon("cancelled");
    function swap() {
      if (done) return;
      if (audio !== old || trackKey(get(current)) !== trackKey(cur)) {
        abandon("the track changed");
        return;
      }
      const target = old.currentTime;
      if (Math.abs(incoming.currentTime - target) > 0.08) {
        if (bufferedAt(incoming, target)) {
          try {
            incoming.currentTime = target;
          } catch {
            /* keep where it is */
          }
        } else if (Math.abs(incoming.currentTime - target) > 1.5) {
          // A stream that cannot seek there (a live first play): swapping now
          // would jump. The next track's load does it cleanly.
          abandon("the source cannot seek to the position");
          return;
        }
      }
      done = true;
      cleanup();
      els = els.map((e) => (e === old ? incoming : e));
      audio = incoming;
      registerSource(incoming);
      setElementGain(incoming, gainFor(cur));
      if (detachLadder) {
        detachLadder();
        detachLadder = watchAudio(incoming, trackKey(cur));
      }
      lastAdvance = Date.now();
      if (get(player).playing) startPlayback("renew");
      disposeEl(old);
      switching = false;
      renewWanted = els.some(stale);
      logInfo("audio", `fresh element from here (${reason}, handed over at ${target.toFixed(2)} s)`, null, {
        important: true,
      });
    }
    incoming.addEventListener("loadedmetadata", onMeta);
    incoming.addEventListener("canplay", swap);
    incoming.addEventListener("error", onErr);
    failTimer = setTimeout(() => abandon("the fresh element took too long"), 8000);
  }

  $: onDirectChange($directOutput);
  function onDirectChange(d) {
    if (!els.length) return;
    if (d) renewElements("direct output");
    else renewWanted = els.some(stale);
  }

  // The app's own player switched on or off: the elements change hands at the
  // next quiet moment, or at once when nothing is being heard.
  $: onNativeChange($nativeAudioWanted);
  function onNativeChange() {
    if (!els.length) return;
    renewElements("app player setting");
  }

  // The timekeeper's verdict (lib/audio/timekeeper.js): the music is not keeping
  // time on this output.
  let pinnedWarned = false;
  function onPaceVerdict({ why, wired, capturing, window: w }) {
    if (wired) {
      const acted = reportGlitch({ why, ratio: w && w.pace });
      logInfo(
        "audio",
        `the processed path is losing audio on this output (${why})` +
          (acted ? " — going direct" : " — the setting keeps it processed"),
        null,
        { important: true }
      );
      if (acted) {
        // The context that lost the audio is not used again: closed once the
        // hand-over is done, a fresh one built for whatever needs it next.
        requestContextReset();
        toasts.push("Son haché détecté : lecture directe activée", "info", 5000);
      }
      else if (!pinnedWarned) {
        pinnedWarned = true;
        toasts.push(
          "Le traitement audio perd des morceaux sur cette sortie — Réglages › Audio › Sortie audio : Automatique",
          "error",
          8000
        );
      }
    } else if (capturing) {
      // Direct, and still off time while the animations copy the sound: the
      // copy goes, the music stays.
      disableCapture();
      logInfo("audio", `direct playback lost time while copied for the animations (${why}) — copy stopped`, null, {
        important: true,
      });
    }
  }

  // Apply a target time once the freshly-loaded source can seek. Cached/archived
  // files honour range requests; a live transcode may ignore it (best-effort).
  // The armed listener is tracked so a track change can CANCEL it — otherwise a
  // pending seek (e.g. the session-restore position) fires on the NEXT track's
  // metadata and teleports it to the old position (possibly near its end).
  let pendingSeek = null; // { el, fn } of the armed loadedmetadata handler
  function cancelPendingSeek() {
    if (pendingSeek) {
      pendingSeek.el.removeEventListener("loadedmetadata", pendingSeek.fn);
      pendingSeek = null;
    }
  }
  function seekOnceLoaded(t) {
    cancelPendingSeek();
    const el = audio;
    if (!el) return;
    const apply = () => {
      cancelPendingSeek();
      if (el !== audio) return;
      const elT = elementTime(t);
      if (seekPlan(el, elT, { direct: curIsBlob || isNativeEl(el) }) === "chase") {
        startSeekChase(t);
        return;
      }
      try {
        el.currentTime = elT;
        watchSeek(t);
      } catch {
        /* not seekable yet */
      }
    };
    pendingSeek = { el, fn: apply };
    el.addEventListener("loadedmetadata", apply, { once: true });
  }

  // Reflect transport state onto the element, but ONLY on a real mismatch.
  // This block re-runs on every player-store change (incl. 4×/s progress
  // updates), so blindly calling audio.play()/pause() here would fight the OS:
  // when another app (e.g. a TTS that grabs audio focus) pauses us, the element
  // is paused while the store may still read playing=true for a tick, and an
  // unconditional play() gets cut off again → a rapid play/pause loop. Guarding
  // on audio.paused makes each direction idempotent and breaks the oscillation.
  // A track that has just ENDED is paused with the store still "playing": the
  // end handler (onEnded) owns what comes next — the next track, a repeat, or
  // the sleep timer's stop. Restarting it here, in the microtask between the
  // element's `pause` and `ended` events, replayed the finished track and its
  // late `play` event put the store back to playing AFTER the sleep timer had
  // stopped it (test/player/run.mjs, « À la fin du titre »). Once onEnded has
  // run for this track (a press on play at the end of the queue), a restart is
  // the person's and goes through.
  let endSeenFor = null;
  const endPending = () => !!audio && audio.ended && endSeenFor !== curId;
  $: if (audio && curId)
    guard("transport", () => {
      if (!$player.playing) {
        // A pause ALWAYS wins, in EVERY state. First tear down any in-flight
        // recovery / quality-switch / seek-chase — otherwise their late handlers
        // would re-`play()` the element a moment later and the pause "does
        // nothing" (silence with the play icon on, or the button feels inverted).
        // Then pause the element. Guard on audio.paused so we don't fight the OS.
        if (recovering) cancelRecovery();
        if (switching) cancelSwitch();
        if (chasing) cancelSeekChase();
        // A fade runs on the audio clock, which does not stop with the element:
        // leaving one in flight would keep ramping a track nobody can hear and
        // hand over to the next one while paused.
        //
        // With the manual changes softened, the pause is too: the transition
        // gain goes down to 0 over half the manual-change time, THEN the
        // element pauses (softPause). The store, the icon, the lock screen and
        // the listen count have already paused; only the last fraction of a
        // second of sound is still on its way out.
        const d = manualFadeSeconds();
        const soft = d > 0 && !audio.paused && !loadingTrack && canSoften(audio);
        if (xfade) cancelCrossfade(!soft, soft ? d : SKIP_FADE);
        if (soft) softPause(audio, d);
        else if (!audio.paused) {
          endSoftPause();
          audio.pause();
        }
        stuckSince = 0; // a deliberate pause is never a wedge
        stuckNudges = 0;
        setPlaybackStatus("idle"); // paused = not trying to play = no indicator
      } else if (softPausing(audio)) {
        // Play pressed while the pause was still fading out: the element never
        // paused. Back up from where the gain IS — no restart, no step.
        endSoftPause();
        rampUp(audio);
      } else if (!switching && !recovering && !chasing && audio.paused && !endPending()) {
        // Playback starts: restore eager buffering if the paused-restore load
        // deferred it (play() fetches regardless, but rebuffers stay eager too).
        // Mid-transition states own their own play(), so don't double-drive here.
        if (audio.preload !== "auto") audio.preload = "auto";
        endSoftPause();
        // Softened: the element starts at 0 (it is paused — nothing is heard
        // moving) and comes up once it actually plays (`playing`, or its first
        // `timeupdate`). Off: a gain a softened pause left at 0 goes back to 1
        // while it is still silent.
        if (manualFadeSeconds() > 0 && canSoften(audio)) {
          setFade(audio, 0);
          rampOnPlay = audio;
        } else if (rampOnPlay === audio) {
          rampOnPlay = null;
          setFade(audio, 1);
        }
        startPlayback("transport");
      }
    });

  // -- pause and play, softened -------------------------------------------------
  //
  // « Adoucir les changements manuels » covers play and pause too (the person's
  // rule, 2026-12-13): a pause takes the TRANSITION gain (never the volume the
  // person set) down to 0 over HALF the manual-change time, then pauses the
  // element; a play starts it at 0 and brings it up over the same time. Just
  // enough to kill the click of a waveform stopped or started mid-cycle. Every
  // pause goes through the store and the transport block above — the button,
  // the lock screen, a remote, the listen party, the sleep timer — so every one
  // of them is softened the same way. Rapid toggles reverse from where the gain
  // is (graph.js#fadeElement starts every ramp from the envelope's own value).
  // Not on the Android app's own player (its volume crosses a bridge) nor on
  // the direct path in a hidden page (a ramp stepped by throttled timers would
  // hold the pause for up to a minute): there the pause is immediate, as before.
  let pauseFade = null; // { el, live, deadline, done } — a pause on its way down
  let rampOnPlay = null; // the element whose gain is parked at 0 until it plays

  function manualFadeSeconds() {
    if (!get(crossfadeEnabled) || !get(crossfadeOnSkip)) return 0;
    // « coupe douce » (0 s) is still the 60 ms anti-click ramp: half of it.
    return Math.max(SKIP_FADE, skipFadeSeconds()) / 2;
  }

  function canSoften(el) {
    if (!el || isNativeEl(el)) return false;
    if (isWired(el)) return true;
    return isDirect() && !(typeof document !== "undefined" && document.visibilityState === "hidden");
  }

  function softPausing(el) {
    return !!(pauseFade && pauseFade.live && pauseFade.el === el && !el.paused);
  }

  function softPause(el, d) {
    if (softPausing(el)) return; // already on its way down (the block re-runs 4×/s)
    endSoftPause();
    rampOnPlay = null;
    // As long as the level it has left asks for: a play pressed and undone at
    // once does not take the full time to go back down.
    const dd = Math.max(0.02, d * fadeLevel(el));
    const rec = { el, live: true, settled: false, deadline: Date.now() + dd * 1000 + 250, done: null };
    pauseFade = rec;
    if (!fadeElement(el, 0, dd)) {
      completePause(rec);
      return;
    }
    rec.done = fadeDone(el, dd).then(() => {
      rec.settled = true;
      completePause(rec);
    });
  }

  // The gain is at 0: pause for real, and keep it there until the next play.
  function completePause(rec) {
    if (!rec.live) return;
    rec.live = false;
    const el = rec.el;
    if (el !== audio || get(player).playing) return;
    if (!el.paused) el.pause();
    rampOnPlay = el;
  }

  function endSoftPause() {
    if (pauseFade) pauseFade.live = false;
  }

  // Bring an element's gain up to 1 from where it is, over the play time.
  function rampUp(el) {
    const d = manualFadeSeconds() || SKIP_FADE;
    const level = fadeLevel(el);
    if (level >= 1 - 1e-3) return;
    fadeElement(el, 1, Math.max(0.02, d * (1 - level)));
  }

  // The element parked at 0 is playing: up it comes. Called on `playing` and on
  // every `timeupdate` (the first one is where a resume really starts).
  function rampIfParked(el) {
    if (rampOnPlay !== el || el !== audio || el.paused || !get(player).playing) return;
    rampOnPlay = null;
    rampUp(el);
  }
  function onElPlaying(e) {
    rampIfParked(e.target);
  }
  $: if (audio)
    guard("volume", () => {
      // The sleep timer's fade-out rides on top of the volume, so the level the
      // user chose is never touched and never has to be put back.
      const v = ($player.muted ? 0 : $player.volume) * $sleepFade;
      // The outgoing element of a crossfade is still audible: a volume change
      // mid-fade has to reach it too, or the two tracks drift apart in level. On
      // the direct path the graph folds each element's normalization and fade
      // into its volume (graph.js#setPlayerVolume).
      setPlayerVolume(v, [audio, xfade?.old]);
    });

  // Podcast speed: remembered per show, and music always plays at 1. It goes on
  // BOTH elements (the idle one is what a quality switch hands over to) and as
  // the default rate too, because load() puts playbackRate back to that on every
  // new source. A hosted listen party plays at 1: its guests schedule the audio
  // in real time, so a faster host would leave them further behind each second.
  $: wantedRate = $partyHost ? 1 : $currentSpeed;
  $: if (els.length)
    guard("rate", () => {
      for (const el of els) {
        el.defaultPlaybackRate = wantedRate;
        el.playbackRate = wantedRate;
      }
    });

  // Keep the OS media notification's transport state in sync (play/pause glyph).
  // Guarded on an actual change: this reactive block re-runs on EVERY store tick
  // (4×/s progress updates), and on Android the WebView shim forwards each
  // assignment over the JNI bridge to the native MediaSession — mirroring an
  // unchanged value 4×/s was a constant Binder/CPU drain during playback.
  let sessionPlaybackState = null;
  $: if ("mediaSession" in navigator) {
    // "none" once nothing is loaded — otherwise the next store tick after a
    // teardown says "paused", which reads as a live-but-paused session.
    const st = !$current ? "none" : $player.playing ? "playing" : "paused";
    if (st !== sessionPlaybackState) {
      sessionPlaybackState = st;
      navigator.mediaSession.playbackState = st;
    }
  }

  function onTime(e) {
    // A direct crossfade's envelope steps on the media pipeline's clock too
    // (graph.js#tickVolumes): timers may be throttled in the background.
    tickVolumes();
    // Behind a locked screen a crossfade not yet begun is dropped: the app cuts
    // to the next track itself (nativeOwnsTransition).
    if (xfade && xfade.phase === "arming" && nativeOwnsTransition()) cancelCrossfade();
    xfadeTick();
    // A softened pause's deadline on the media clock too, like the crossfade's.
    if (pauseFade && pauseFade.live && Date.now() >= pauseFade.deadline) completePause(pauseFade);
    if (e && e.target !== audio) return; // ignore the idle/preloading element
    rampIfParked(audio);
    if (loadingTrack) return; // a track change is mid-flight — position is stale
    if (chasing) return; // chasing a seek — hold the bar at the target
    // A head reaching the hand-over point moves onto the full stream NOW: the
    // swap must happen while the head still has audio left, never after.
    if (headHandover) headHandover.swap();
    checkNativeStep();
    // If the visualizer wired the element through a Web Audio context that the
    // OS later suspended (backgrounded tab), the element "plays" but is silent —
    // resumeAudio() is a no-op unless the context is actually suspended.
    resumeAudio();
    // Healthy progress: clear the recovery budget so a later, unrelated stall
    // gets its full retry allowance again. PROGRESS, not a position: a reload
    // that fails at once still fires a timeupdate at 0, and 0 > -1 (lastPos
    // before the track ever played) cleared the budget on every attempt — with
    // the retry delay scaled by that budget, a track the server refused (Deezer
    // switched off or unreachable, never archived) was reloaded every 15 ms,
    // 70 requests a second, for as long as it stayed on screen.
    // On a `?start=` slice the same trap had a second door: the reload reopens
    // the slice AT the position, so its first timeupdate (element time 0) reads
    // as track time `pos` > lastPos — the budget was cleared at every attempt
    // and a broken slice was reloaded every 0.8 s for ever (recoverFloor).
    if (recoverAttempts && trackTime() > Math.max(lastPos, 0, recoverFloor)) recoverAttempts = 0;
    if (providerSkips && trackTime() > Math.max(lastPos, 0)) providerSkips = 0;
    // A live, on-the-fly transcoded stream (e.g. Opus/ogg piped from ffmpeg)
    // has no Content-Length, so audio.duration is Infinity/NaN. Fall back to
    // the duration we already know from the track metadata. A source opened at
    // an offset (`?start=`) has a duration — of what is LEFT — so it must not
    // shorten the track either: `shownDuration` knows the difference.
    const d = shownDuration();
    if (trackTime() > 0.25) {
      lastKnownTime = trackTime();
      hadProgress = true;
      if (!audio.paused) setPlaybackStatus("idle"); // real audio is flowing
    }
    if (netWaiting) netWaiting = false; // progress resumed on its own
    player.setProgress(trackTime(), d);
    updateBuffered();
    savePodcastProgress(); // throttled; no-op for non-podcast tracks
    maybeCrossfade();
    // The TRIM's bounds are measured against the audio the element really
    // carries, never against the track's metadata: a display duration is not a
    // file length. A `?start=` slice holds only the rest, so its offset is added
    // back: the bounds, the end and trackTime() are all in track time.
    maybeTrimEnding(trackLength());
  }

  // Trailing silence with no crossfade to hide it: end the track where its
  // audio ends rather than playing out the file's tail. Guarded by the id it
  // fired for, because `ended` advances the queue asynchronously and four
  // timeupdates a second would otherwise advance it four times.
  function maybeTrimEnding(d) {
    if (xfade || !get(trimSilence) || trimmedId === curId) return;
    // The head's end is the hand-over's (finishHead), never the track's.
    if (curIsHead) return;
    if (nativeOwnsTransition()) return; // the app cuts it there itself
    if (loadingTrack || chasing || switching) return;
    // Stopping at the end of this track: let the file end, do not cut it short.
    if (sleepStopsAtTrackEnd()) return;
    if (!$current || $current.podcast || !get(player).playing) return;
    const end = audioEndsAt();
    // Only when there is something to trim: `audioEndsAt` falls back to the
    // full duration whenever bounds are unknown, and cutting at the duration
    // would just race the element's own `ended`.
    if (!end || !d || end > d - 0.2) return;
    if (trackTime() < end - 0.05) return;
    trimmedId = curId;
    onEnded({ target: audio });
  }

  // Publish how far we've buffered ahead of the playhead so the seek bars can
  // paint the loaded region (seeking past it = a re-buffer pause). Fires on the
  // element's `progress` events and every timeupdate.
  function onProgress(e) {
    if (e && e.target !== audio) return;
    updateBuffered();
  }
  function updateBuffered() {
    if (!audio) return;
    const now = audio.currentTime;
    let end = now;
    try {
      const b = audio.buffered;
      for (let i = 0; i < b.length; i++) {
        // The range covering (or just reached by) the playhead.
        if (b.start(i) <= now + 0.25 && b.end(i) >= now) {
          end = Math.max(end, b.end(i));
          break;
        }
      }
    } catch {
      /* buffered may throw if the element isn't ready */
    }
    buffered.set(end + audioOffset);
  }

  // Feed the OS media notification a duration/position so it can draw a seek
  // bar. Per the MediaSession spec the OS advances the playhead itself from the
  // last snapshot (position + rate), so this is only sent on DISCONTINUITIES —
  // load/seek/rate/play/pause — never per timeupdate. The old per-timeupdate
  // call was pure churn: 4×/s of main-thread + IPC work for a value the OS
  // already interpolates (and on Android, 4×/s of JNI → MediaSession traffic).
  function onPosJump(e) {
    if (e && e.target !== audio) return; // ignore the idle/preloading element
    // Mid track-change or mid seek-chase: the element's position is transient
    // (the chase's reload passes through 0) — the landing seek/play pushes one.
    if (loadingTrack || chasing) return;
    pushPositionState();
  }
  function pushPositionState() {
    if (!audio) return;
    // Same rule as onTime: a live transcode has no length, and a source opened
    // at an offset has only what is left of the track.
    updatePositionState(trackTime(), shownDuration());
  }
  // Throws if duration <= 0 or position > duration, so clamp + guard.
  function updatePositionState(position, duration) {
    if (!("mediaSession" in navigator) || !("setPositionState" in navigator.mediaSession))
      return;
    if (!duration || !isFinite(duration)) return;
    try {
      navigator.mediaSession.setPositionState({
        duration,
        position: Math.min(Math.max(position, 0), duration),
        playbackRate: audio?.playbackRate || 1,
      });
    } catch {
      /* ignore */
    }
  }


  // -- crossfade + silence trimming -----------------------------------------
  //
  // Two separate ideas that happen to need each other:
  //
  //  - TRIMMING asks the server where a file's audio actually starts and stops
  //    (neezer/webui/edges.py) and plays only that. Masters routinely carry
  //    a beat of digital silence at each end, and a crossfade that ignores them
  //    blends one track's silence into the next one's — which is the gap it was
  //    supposed to remove.
  //  - CROSSFADING overlaps the two tracks on the player's two <audio>
  //    elements, each through its OWN normalization gain in the Web Audio graph
  //    so the overlap respects each track's ReplayGain instead of stepping one
  //    of them. That per-source gain is why the graph had to change at all.
  //
  // The handover happens at the START of the fade, not at its end: the incoming
  // element becomes `audio` and the queue advances there and then, so the seek
  // bar, the media notification and the lock screen all name the track you are
  // beginning to hear rather than the one fading out. The outgoing element is
  // only stopped when its ramp reaches zero.
  //
  // Everything here is best-effort and reversible. No trim is known for a track
  // until the server has measured it (which it only does once the file is
  // archived), and a crossfade that cannot be prepared in time is simply
  // dropped — the ordinary `ended` path then advances the queue exactly as it
  // always did.
  const XFADE_MAX = 12; // beyond this it stops being a crossfade
  // Prepare the incoming element this long before the fade, so it has buffered
  // enough to start without a hole.
  const XFADE_PRELOAD = 4;
  // A manual skip is meant to be immediate, so it gets a ramp short enough to
  // be inaudible as a delay and long enough to kill the click of a cut
  // mid-waveform. It is not an overlap.
  const SKIP_FADE = 0.06;

  let xfade = null;
  // The track we have already stopped for a trimmed ending, so the four
  // timeupdates a second between that and the next track's load can't advance
  // the queue four times.
  let trimmedId = null;

  function fadeSeconds() {
    return Math.max(0, Math.min(XFADE_MAX, +get(crossfadeSeconds) || 0));
  }

  // The bounds of the audio inside a track's file, when we know them and the
  // user asked for them. Podcasts are excluded deliberately: a spoken intro
  // that opens quietly is not silence to be cut, and an episode is not
  // something to blend into whatever follows it.
  function edgesFor(track) {
    if (!track || track.podcast || !get(trimSilence)) return null;
    const e = knownEdges(trackKey(track), get(trimThresholdDb));
    if (!e) return null;
    // A trim is for the EDGES: the beat of silence a master carries at each
    // end. Bounds that would cut more than EDGE_MAX off either end, or that
    // were measured on a file whose length is not this track's (a re-archive,
    // another version), would skip part of the song — a "skip in the middle"
    // the listener hears — so they are no bounds at all.
    const dur = +e.duration || 0;
    if (e.start > EDGE_MAX || (dur && dur - e.end > EDGE_MAX)) return null;
    const meta = +track.duration || 0;
    if (dur && meta && Math.abs(dur - meta) > EDGE_LENGTH_SLACK) return null;
    return e;
  }
  const EDGE_MAX = 10; // s — neezer/webui/edges.py MAX_EDGE_TRIM
  const EDGE_LENGTH_SLACK = 2.5; // s — metadata durations are whole seconds

  // Measure this track and the one after it. The next one is the point: its
  // bounds have to be in hand BEFORE the crossfade into it starts, and the
  // server only measures files it has already archived — so a track is trimmed
  // from the play after the one that archived it, never on first contact.
  function primeEdgesAround(track) {
    if (!get(trimSilence)) return;
    const db = get(trimThresholdDb);
    if (track && !track.podcast) primeEdges(trackKey(track), db);
    const n = peekNext(get(player));
    if (n && !n.podcast) primeEdges(trackKey(n), db);
  }

  // The CURRENT track's length in track time (the clock trackTime() reads).
  // The element may hold only part of it: the HEAD (its first six seconds, a
  // file of its own) or what is left of it from `audioOffset` on (`?start=`).
  // Its own duration then says nothing about where the track ends — read as
  // the track's length, a head's six seconds made every crossfade "due" the
  // moment a skip landed on a head: the new title faded into the one after it
  // within a second (test/flowfade/run.mjs, reported 2026-12-03 in the Flow).
  function trackLength() {
    if (!audio) return 0;
    const own = audio.duration && isFinite(audio.duration) ? audio.duration : 0;
    if (curIsHead || !own) return $current?.duration || get(player).duration || 0;
    return audioOffset + own;
  }

  // Where the CURRENT track's audio stops, in track time.
  function audioEndsAt() {
    const d = trackLength();
    if (!d) return 0;
    const e = edgesFor($current);
    // Guard against bounds measured on a different file than the one playing
    // (a re-archive, a stale cache): anything outside the element's own
    // duration is not describing this audio.
    if (!e || !(e.end > 0) || e.end > d + 0.5) return d;
    // The element's own length must agree with the file that was measured.
    if (e.duration && Math.abs(e.duration - d) > EDGE_LENGTH_SLACK) return d;
    return Math.min(e.end, d);
  }

  // Repeating a queue of one IS repeating the track: it restarts like repeat
  // "one" (onEnded → jump(0) → restartCurrent), never crossfades into itself.
  function repeatsItself(s) {
    return s.repeat === "all" && s.queue.length === 1;
  }

  // Mirrors player.next()'s own rule, so what we preload is what it will pick.
  function peekNext(s) {
    if (s.index < s.queue.length - 1) return s.queue[s.index + 1];
    if (s.repeat === "all" && s.queue.length) return s.queue[0];
    return null;
  }

  // What this player will do at the end of the current track, for the listen
  // party to announce ahead of time: the point it hands over (`at`, in this
  // track), the next track and where it starts, and the crossfade length. It
  // applies exactly the rules the handover itself does (maybeCrossfade,
  // maybeTrimEnding, onEnded, loadTrack's trimmed start) — a prediction that
  // disagrees with them would have every guest start the next track at the
  // wrong moment.
  function partyPlan() {
    const cur = $current;
    if (!cur || !audio) return null;
    const s = get(player);
    const end = audioEndsAt();
    if (!end) return null;
    // Nothing is announced when the player is about to stop at this track's end.
    if (sleepStopsAtTrackEnd()) return null;
    if (s.repeat === "one" || repeatsItself(s)) return { track: cur, at: end, start: 0, fade: 0 };
    const next = peekNext(s);
    if (!next) return null;
    // No Web Audio, no crossfade (armCrossfade gives up): a plain cut then.
    const graph = typeof window !== "undefined" && (window.AudioContext || window.webkitAudioContext);
    const fade =
      graph && get(crossfadeEnabled) && !cur.podcast && !next.podcast ? Math.min(fadeSeconds(), end) : 0;
    const e = edgesFor(next);
    return { track: next, at: Math.max(0, end - fade), start: e && e.start > 0.25 ? e.start : 0, fade };
  }

  function maybeCrossfade() {
    if (xfade || !get(crossfadeEnabled)) return;
    // Behind a locked screen the app goes on by itself, with no overlap: a
    // fade stepped by a throttled page is the transition that never ended.
    if (nativeOwnsTransition()) return;
    if (switching || chasing || loadingTrack || recovering) return;
    // A head is six seconds of the track, and its hand-over to the stream owns
    // the idle element: arming here took that element from it (the hand-over
    // then parked the incoming track mid-fade). Its end is far away anyway.
    if (curIsHead || headHandover) return;
    // Nothing to blend into when the player stops at the end of this track.
    if (sleepStopsAtTrackEnd()) return;
    const cur = $current;
    if (!cur || cur.podcast) return;
    const s = get(player);
    if (!s.playing || s.repeat === "one" || repeatsItself(s)) return;
    const next = peekNext(s);
    if (!next || next.podcast) return;
    const end = audioEndsAt();
    if (!end) return;
    const fade = fadeSeconds();
    const remain = end - trackTime();
    if (remain <= 0 || remain > fade + XFADE_PRELOAD) return;
    armCrossfade(next, fade, Math.max(0, remain - fade));
  }

  async function armCrossfade(track, fade, delay, skip = null) {
    const incoming = els.find((e) => e !== audio);
    if (!incoming) return false;
    // The idle element has usually never been wired: crossfading is the one
    // case that needs a source node on an element that is not playing yet.
    wireAudio(incoming);
    // No Web Audio at all (an old engine, a blocked context): there is nothing
    // to blend through. The trimmed ending below still applies.
    if (!canCrossfade(audio, incoming)) return false;

    const mine = {
      skip, // set when a manual skip asked for this overlap (see startSkipCrossfade)
      el: incoming,
      track,
      fade,
      phase: "arming",
      old: null,
      oldBlobUrl: null,
      startTimer: null,
      endTimer: null,
      giveUp: null,
      // The same three deadlines as wall-clock instants, checked on every
      // `timeupdate` too (xfadeTick): the timers above may be throttled to
      // once a minute in a backgrounded page, the media pipeline's events
      // are not.
      beginAt: 0,
      giveUpAt: 0,
      endsAt: 0,
      onMeta: null,
      onReady: null,
      startAt: 0,
      blobUrl: null,
      isBlob: false,
      q: get(quality),
    };
    xfade = mine;

    // A skip may start on the title's HEAD, exactly as the plain cut would: on
    // a link too slow for the stream, waiting for it held the OLD title for
    // SKIP_READY_MS and then cut anyway (« la transition adoucie n'a pas
    // marché », 2026-12-03). The end-of-track fade keeps the stream: it is
    // armed seconds ahead, and a head is shorter than most fades.
    // The idle element may still be RETIRING — the outgoing title of a fade this
    // skip interrupted, on its way down to 0 (retireElement). A new source now
    // would cut it where it is; it is free within one SKIP_FADE, read in
    // parallel with the source.
    const [src] = await Promise.all([resolveSource(track, mine.q, { head: !!skip }), retired(incoming)]);
    if (xfade !== mine) {
      // Cancelled while we were reading the blob out of IndexedDB.
      if (src.blob) {
        try {
          URL.revokeObjectURL(src.url);
        } catch {
          /* ignore */
        }
      }
      return false;
    }
    mine.blobUrl = src.blob ? src.url : null;
    mine.isBlob = src.blob;
    // The head's hand-over to the stream needs the outgoing element, which is
    // only free once the fade ends: a short fade leaves it the time to open.
    mine.isHead = !!src.head;
    if (mine.isHead) mine.fade = Math.min(mine.fade, HEAD_FADE_MAX);
    incoming.preload = "auto";
    incoming.src = src.url;
    incoming.load();
    syncElementVolume(incoming);
    incoming.muted = audio.muted;
    // A skip's incoming title is what the person just tapped, and it is paused
    // until it can play: netyield must be told, or a prefetch or a download
    // shares the link with it for up to SKIP_READY_MS. (The end-of-track
    // fade's preload is a preload: it takes its turn.)
    if (skip) needLink(incoming, true);
    setFade(incoming, 0); // silent until the ramp starts
    // Its OWN ReplayGain, snapped before its first audible sample. This is the
    // whole reason the graph carries a gain per source: during the overlap both
    // tracks are audible and one shared value could only be right for one.
    setElementGain(incoming, gainFor(track));
    const e = edgesFor(track);
    mine.startAt = e && e.start > 0.25 ? e.start : 0;
    if (mine.startAt) {
      const onMeta = () => {
        try {
          incoming.currentTime = mine.startAt;
        } catch {
          /* not seekable yet — beginCrossfade tries again */
        }
      };
      incoming.addEventListener("loadedmetadata", onMeta);
      mine.onMeta = onMeta;
    }
    // A skip starts NOW: a setTimeout(0) is still a timer, and a throttled one
    // was what kept the old track playing after "next" in the background.
    if (delay > 0) {
      mine.beginAt = Date.now() + delay * 1000;
      mine.startTimer = setTimeout(beginCrossfade, delay * 1000);
    } else beginCrossfade();
    return true;
  }

  // -- a manual skip, overlapped ------------------------------------------------
  // The end-of-track fade already knows how to bring a second element in under
  // the first; a skip only differs in that the queue has ALREADY moved (the
  // store did it before we got here) and in how long it is willing to wait for
  // the incoming track to be playable: the old one keeps sounding meanwhile, so
  // a few seconds of grace cost nothing, but past them the skip cuts to the
  // still-loading title (giveUpCrossfade) rather than leave the listener on the
  // old song. With the title's head on the device none of this waits at all.
  const SKIP_READY_MS = 3000;
  // The longest overlap a skip that starts on a head gets: the hand-over to
  // the stream starts when the fade ends, and needs the rest of the head's
  // six seconds (minus HEAD_SWITCH_AHEAD) to open the stream before it runs out.
  const HEAD_FADE_MAX = 2;
  let curPodcast = false;

  function skipFadeSeconds() {
    return Math.max(0, Math.min(5, +get(crossfadeSkipSeconds) || 0));
  }

  function skipOverlapWanted(track, firstLoad) {
    if (firstLoad || !track || track.podcast || curPodcast) return false;
    if (!get(crossfadeEnabled) || !get(crossfadeOnSkip) || skipFadeSeconds() <= 0) return false;
    if (!get(player).playing || !audio) return false;
    // Something has to be audible to blend out of.
    return !audio.paused && audio.readyState >= 2;
  }

  // Resolves true once the incoming track is the current one and fading in,
  // false when it could not be blended (the caller then cuts instead).
  function startSkipCrossfade(track, fade, token) {
    return new Promise((resolve) => {
      armCrossfade(track, fade, 0, { token, resolve }).then((armed) => {
        if (!armed) resolve(false);
      });
    });
  }

  function beginCrossfade() {
    const x = xfade;
    if (!x || x.phase !== "arming") return;
    const el = x.el;
    if (el.readyState < 2) {
      // Not buffered yet. Wait for it, but not past the end of the outgoing
      // track: a crossfade that cannot start in time is dropped, and the
      // ordinary end-of-track path takes over. That is never worse than
      // holding a silent gap open.
      if (!x.giveUp) {
        const onReady = () => beginCrossfade();
        el.addEventListener("canplay", onReady);
        x.onReady = onReady;
        const wait = x.skip ? SKIP_READY_MS : (x.fade + 1) * 1000;
        x.giveUpAt = Date.now() + wait;
        x.giveUp = setTimeout(() => {
          if (xfade === x) giveUpCrossfade();
        }, wait);
      }
      return;
    }
    clearTimeout(x.giveUp);
    x.giveUp = null;
    if (x.onReady) {
      el.removeEventListener("canplay", x.onReady);
      x.onReady = null;
    }
    if (x.onMeta) {
      el.removeEventListener("loadedmetadata", x.onMeta);
      x.onMeta = null;
    }
    // The queue may have moved under us while we preloaded (a track removed, a
    // reorder). Blending into something that is no longer next would be worse
    // than not blending at all.
    // (A skip has moved the queue already: what must still hold is that the
    // track it asked for is the one that is current.)
    const stale = x.skip
      ? trackKey(get(current)) !== trackKey(x.track)
      : trackKey(peekNext(get(player))) !== trackKey(x.track) || sleepStopsAtTrackEnd();
    if (stale) {
      cancelCrossfade();
      return;
    }
    if (x.startAt && Math.abs(el.currentTime - x.startAt) > 0.15) {
      try {
        el.currentTime = x.startAt;
      } catch {
        /* play it from the top rather than not at all */
      }
    }
    x.phase = "fading";
    const old = audio;
    x.old = old;
    el.play().catch(() => {
      if (xfade === x) cancelCrossfade(); // never a fade armed since
    });
    fadeElement(el, 1, x.fade);
    fadeElement(old, 0, x.fade);
    adoptIncoming(x);
    x.endsAt = Date.now() + x.fade * 1000;
    x.endTimer = setTimeout(finishCrossfade, x.fade * 1000);
    if (xfade === x && x.skip) x.skip.resolve(true);
  }

  // The incoming title is still not playable when its grace runs out. At the
  // end of a track that drops the fade: the ordinary `ended` path takes over.
  // A SKIP cuts — but onto the element that is already loading the title: the
  // plain cut used to throw it away and ask the server for the same stream
  // again, so a slow link paid its first byte twice (measured on a 3.5 s link:
  // 6.5 s from « Suivant » to the new title, 3.5 s now — test/flowfade/run.mjs).
  function giveUpCrossfade() {
    const x = xfade;
    if (!x || x.phase !== "arming") return;
    if (!x.skip || trackKey(get(current)) !== trackKey(x.track)) {
      cancelCrossfade();
      return;
    }
    const el = x.el;
    clearTimeout(x.giveUp);
    x.giveUp = null;
    if (x.onReady) {
      el.removeEventListener("canplay", x.onReady);
      x.onReady = null;
    }
    if (x.onMeta) {
      el.removeEventListener("loadedmetadata", x.onMeta);
      x.onMeta = null;
    }
    x.phase = "fading";
    x.fade = SKIP_FADE;
    const old = audio;
    x.old = old;
    // Silent until its first bytes; the outgoing title goes on the short ramp
    // a plain cut gets.
    setFade(el, 1);
    fadeElement(old, 0, SKIP_FADE);
    adoptIncoming(x, false);
    if (xfade !== x) return; // the queue moved meanwhile: the normal load has it
    if (x.startAt) {
      if (el.readyState >= 1) {
        try {
          el.currentTime = x.startAt;
        } catch {
          /* play it from the top rather than not at all */
        }
      } else seekOnceLoaded(x.startAt);
    }
    if (get(player).playing) {
      setPlaybackStatus("loading");
      el.play().catch(() => {});
    }
    x.endsAt = Date.now() + SKIP_FADE * 1000;
    x.endTimer = setTimeout(finishCrossfade, SKIP_FADE * 1000);
    if (xfade === x) x.skip.resolve(true);
  }

  // The crossfade's deadlines, on the media pipeline's clock: called on every
  // `timeupdate` of either element (four a second, whatever the page's timers
  // are doing). The timers stay the precise path; this is the floor under them.
  function xfadeTick() {
    const x = xfade;
    if (!x) return;
    const now = Date.now();
    if (x.phase === "fading") {
      if (x.endsAt && now >= x.endsAt) finishCrossfade();
    } else if (x.phase === "arming") {
      if (x.giveUpAt && now >= x.giveUpAt) giveUpCrossfade();
      else if (x.beginAt && !x.giveUp && now >= x.beginAt) beginCrossfade();
    }
  }

  // Make the incoming element the current one and advance the queue to match,
  // at the MOMENT THE FADE STARTS. Everything the UI shows — the seek bar, the
  // title, the media notification — then names the track you are beginning to
  // hear.
  function adoptIncoming(x, ready = true) {
    const el = x.el;
    // Promoted: from here its own events say whether it needs the link.
    if (x.skip) needLink(el, false);
    audio = el;
    curId = trackKey(x.track);
    curQ = x.q;
    curIsBlob = x.isBlob;
    curIsHead = !!x.isHead;
    // The outgoing element is still playing its blob, so its URL must outlive
    // the fade — `curBlobUrl` is adopted here without revoking the old one, and
    // finishCrossfade revokes it once the element has actually stopped.
    x.oldBlobUrl = curBlobUrl;
    curBlobUrl = x.blobUrl;
    audioOffset = 0;
    lastKnownTime = el.currentTime;
    // A skip that gave up waiting adopts an element still loading: it keeps
    // the cold-start grace a fresh load gets.
    hadProgress = ready;
    loadingTrack = false;
    recoverAttempts = 0;
    stuckSince = 0;
    stuckNudges = 0;
    netWaiting = false;
    buffered.set(0);
    cancelRecovery();
    cancelPendingSeek();
    cancelPauseMirror();

    if (!x.skip) player.next(); // a skip is already there: the store moved first
    curPodcast = !!x.track.podcast;
    // Adopt the store's new sequence BEFORE the reactive block runs, so it sees
    // an element already loaded with this track and leaves it alone instead of
    // reloading it from the top.
    curSeq = get(player).seq;
    const landed = get(current);
    if (trackKey(landed) !== trackKey(x.track)) {
      // The queue changed between the check in beginCrossfade and here. Let the
      // normal path load whatever is actually current — a hard cut, but right.
      cancelCrossfade();
      curId = null;
      return;
    }
    registerSource(el);
    resumeAudio();
    setElementGain(el, gainFor(x.track));
    player.setProgress(el.currentTime, x.track.duration || 0);
    setPlaybackStatus("idle");
    if (x.isBlob) touch(trackKey(x.track));
    pushRecent(x.track);
    updateMediaSession(x.track, { art: false });
    closeListen(trackRef(x.track)); // the outgoing title's play time stops HERE
    trimmedId = null;
    // A crossfade reaches a new current track without going through loadTrack,
    // so the ladder has to be opened and closed here — this element is already
    // playing, so there is nothing for the rest to wait for. Without this the
    // lyrics, the artwork cache and the verdict would still be waiting on the
    // PREVIOUS track's signal, which has already fired.
    if (detachLadder) detachLadder();
    detachLadder = null;
    beginTrack(trackKey(x.track));
    whenReady(TIER.ART, async () => {
      await cacheCoverFor(x.track).catch(() => {});
      updateMediaSession(x.track);
    });
    whenReady(TIER.VERDICT, () => primeAnalyses([trackKey(x.track)]));
    whenReady(TIER.EXTRA, () => {
      flushListen(trackRef(x.track));
      primeEdgesAround(x.track);
    });
    // Registered first, released now: past the ladder's gate they would each
    // start immediately instead of taking their turn. An element that is not
    // playable yet releases them when it is, as a load does.
    if (ready) audioReady(trackKey(x.track));
    else detachLadder = watchAudio(el, trackKey(x.track));
  }

  // The ramp has reached zero: stop the outgoing element and release it.
  function finishCrossfade() {
    const x = xfade;
    if (!x || x.phase !== "fading") return;
    xfade = null;
    clearTimeout(x.endTimer);
    // The ramp is over on the audio clock or within a quantum of it (the timer
    // and the clock are two clocks): retiring stops it at once when it is at 0
    // and lets the last of the ramp run when it is not — never a cut.
    retireElement(x.old, SKIP_FADE, x.oldBlobUrl);
    setFade(audio, 1); // already 1, or reached over a ramp (graph.js#setFade)
    headAfterFade(x);
  }

  // A skip overlapped from the incoming title's HEAD: the outgoing element is
  // free now, so the head's hand-over to the full stream can take it (the same
  // one loadTrackInner starts for a cut onto a head).
  function headAfterFade(x) {
    if (x.isHead && curIsHead && audio === x.el && !headHandover && get(player).playing)
      startHeadHandover(x.track, loadToken);
  }

  function stopElement(el) {
    if (!el) return;
    try {
      el.pause();
      el.removeAttribute("src");
      el.load();
    } catch {
      /* ignore */
    }
  }

  // -- an element that leaves while it can still be heard ----------------------
  //
  // THE TRANSITION GAIN NEVER JUMPS (the person's rule, 2026-12-13: « soit elle
  // monte ou descend en douceur, soit elle est à 1 après une transition finie »).
  // An element taken off the air mid-ramp — the outgoing title of a fade that a
  // skip, a pause or a seek interrupts — used to be stopped where it was: at
  // 0.6 of its level, a cut, heard as a click and a hole. It is RETIRED instead:
  // its gain goes on down from where it IS to 0 over `seconds`, then it stops,
  // goes back to 1 (silent and empty: the gain an idle element carries), and
  // its blob URL is let go. Whoever wants the element meanwhile waits for
  // `retired(el)` — at most one SKIP_FADE.
  const retiring = new Map(); // el -> { done: Promise, url }
  function retireElement(el, seconds = SKIP_FADE, blobUrl = null) {
    if (!el) return Promise.resolve();
    const prev = retiring.get(el);
    if (prev) {
      if (blobUrl && !prev.urls.includes(blobUrl)) prev.urls.push(blobUrl);
      return prev.done;
    }
    const rec = { urls: blobUrl ? [blobUrl] : [], done: null };
    const finish = () => {
      if (retiring.get(el) !== rec) return;
      retiring.delete(el);
      // Taken over meanwhile (it is `audio` again, or loading for someone):
      // only the URL is ours to drop.
      if (el !== audio && !(xfade && xfade.el === el)) {
        stopElement(el);
        setFade(el, 1);
      }
      for (const u of rec.urls) {
        if (u && u !== curBlobUrl && !(xfade && xfade.blobUrl === u)) {
          try {
            URL.revokeObjectURL(u);
          } catch {
            /* ignore */
          }
        }
      }
    };
    const level = el.paused ? 0 : fadeLevel(el);
    if (level <= 1e-3 || !(seconds > 0)) {
      retiring.set(el, rec);
      finish();
      return Promise.resolve();
    }
    retiring.set(el, rec);
    // A fade only as long as the level it has left asks for: a title already
    // at 0.1 is not dragged out for the whole ramp.
    const d = Math.max(0.02, seconds * Math.min(1, level));
    if (!fadeElement(el, 0, d)) {
      finish();
      return Promise.resolve();
    }
    // On the audio clock: nobody waits on this but `retired(el)`, and a timer
    // racing a late audio thread stopped the title mid-ramp (graph.js#fadeDone).
    rec.done = fadeDone(el, d, { audioClock: true }).then(finish);
    return rec.done;
  }
  // Resolves once `el` is free to be given a new source.
  function retired(el) {
    const r = el && retiring.get(el);
    return r && r.done ? r.done : Promise.resolve();
  }
  // Something has to take the element NOW (a path change, a hand-over that
  // cannot wait): what is left of the retirement is cut short.
  function forceRetired(el) {
    const r = el && retiring.get(el);
    if (!r) return;
    retiring.delete(el);
    stopElement(el);
    setFade(el, 1);
    for (const u of r.urls) {
      if (u && u !== curBlobUrl) {
        try {
          URL.revokeObjectURL(u);
        } catch {
          /* ignore */
        }
      }
    }
  }

  // Drop whatever is in flight. Before the handover this reverts to the
  // outgoing track; after it, the incoming track is already the current one, so
  // the only thing left to do is end the ramp now instead of later.
  //
  // Nothing here makes a gain jump. The outgoing element of a fade in flight is
  // RETIRED (down from where it is, then stopped); the incoming one — already
  // `audio` — keeps its envelope: brought on up to 1 from where it is when the
  // player stays on it (`restore`), left exactly where it is when the caller
  // is about to start the next transition from it (a skip, a pause).
  // `retireSeconds`: how long the outgoing one may take (a pause's own fade).
  function cancelCrossfade(restore = true, retireSeconds = SKIP_FADE) {
    const x = xfade;
    if (!x) return;
    xfade = null;
    clearTimeout(x.startTimer);
    clearTimeout(x.endTimer);
    clearTimeout(x.giveUp);
    if (x.skip) x.skip.resolve(false); // a no-op once it has resolved true
    if (x.skip) needLink(x.el, false);
    if (x.onMeta) x.el.removeEventListener("loadedmetadata", x.onMeta);
    if (x.onReady) x.el.removeEventListener("canplay", x.onReady);

    if (x.phase === "fading") {
      retireElement(x.old, retireSeconds, x.oldBlobUrl);
      if (restore) {
        fadeElement(audio, 1, 0.25);
        headAfterFade(x);
      }
      return;
    }

    stopElement(x.el);
    setFade(x.el, 1);
    if (x.blobUrl) {
      try {
        URL.revokeObjectURL(x.blobUrl);
      } catch {
        /* ignore */
      }
    }
    // Bring the track that is still playing back to full. Ramped, because the
    // fade may already have ducked it — and it keeps playing either way, so a
    // snap here would be an audible step.
    if (restore) fadeElement(audio, 1, 0.25);
  }

  // -- the Android app going on by itself ------------------------------------
  // Behind a locked screen the page is silent to Chromium (the app plays the
  // sound), so its timers are throttled (once a minute after five minutes) and
  // the OS may stop it altogether, while the app's events still reach it: a
  // track change it started there (on `ended`, a trimmed ending, a crossfade)
  // stalled, and nothing played until the phone was unlocked.
  // So while the page is hidden it tells the app's player which tracks follow
  // (those onEnded would go to, where loadTrack would start each, at the
  // volume it would get), and the app starts them by itself. The page catches
  // up when it runs again: the queue moves to the track the app is on and
  // loadTrack ADOPTS the element's source. On bridge 8 the list is kept while
  // visible too, with where each track's audio ends, and the app follows it
  // only while its activity is stopped (cutting a trimmed track itself); the
  // page then starts no transition of its own (nativeOwnsTransition). Visible,
  // nothing the app does changes.
  const HINT_AHEAD = 32;
  const HINT_AHEAD_BG = 200;
  const META_AHEAD = 8;
  const EDGES_AHEAD = 5;
  const edgesAsked = new Set();
  let pageHidden = typeof document !== "undefined" && document.visibilityState === "hidden";
  // MainActivity.onStop/onStart (and the native `bg` state) say the activity
  // is stopped even when the WebView never hears visibilitychange.
  let nativeBackground = false;
  let nativeNeedTimer = null;
  let adoptKey = null; // the track loadTrack is to take over rather than load
  let lastAdvanceKey = null; // the last nsadvance handled (a burst repeats the key)
  let hinted = []; // [{ key, index }]: what the app was told follows
  let hintSig = "";
  let hintEl = null; // the element hintSig was sent to
  let hintSeq = 0;

  // The app's bridge 10 can hold a long list and ask for a refill; before it,
  // the page sends the same ten entries it always did. This is a property of
  // the WIRE, not of whether this element is about to be replaced: a stale
  // element (a Web Audio hand-over, a fresh element about to take over) must
  // still be given the long background list, or the page falls back to ten at
  // exactly the moment the activity stops.
  function nativeLongNext() {
    return isNativeEl(audio) && audio.longNext;
  }
  function hintAhead() {
    if (!nativeLongNext()) return 10;
    return pageHidden || nativeBackground || (isNativeEl(audio) && audio.appInBackground)
      ? HINT_AHEAD_BG
      : HINT_AHEAD;
  }
  function repeatModeFor(s) {
    if (!s) return "off";
    if (s.repeat === "one" || repeatsItself(s)) return "one";
    if (s.repeat === "all") return "all";
    return "off";
  }
  function onNativeAppBackground() {
    if (nativeBackground || !nativeLongNext()) return;
    nativeBackground = true;
    // Name the long list even if this element is stale: a hand-over may be
    // replacing it, and the new element needs the list too. The old one is
    // harmless to tell; updateNativeNext is driven by `audio` again after the
    // swap.
    if (audio) {
      // The Flow's queue holds at most the next title: ask for a batch now,
      // while the page can still run, so the app has ten titles to follow.
      if ($player.context && $player.context.kind === "flow") flowPrefetchAhead(10);
      updateNativeNext(true);
    }
  }
  function onNativeAppForeground() {
    if (!nativeBackground) return;
    nativeBackground = false;
    // The app may have run out of its list while the page was frozen: the
    // element is ended and no `ended` survived the suppression. The person is
    // here now; move the queue on the way the element would have.
    if (audio && isNativeEl(audio) && audio.advancedKey && !loadingTrack && get(player).playing) {
      onNativeAdvance({ target: audio });
      return;
    }
    if (audio && isNativeEl(audio) && audio.ended && !loadingTrack && get(player).playing) {
      onEnded({ target: audio });
    }
  }
  function onNativeBackground(e) {
    if (e && e.target !== audio) return;
    onNativeAppBackground();
  }
  function onNativeForeground(e) {
    if (e && e.target !== audio) return;
    onNativeAppForeground();
  }
  function onNativeNeedNext(e) {
    if (!e || e.target !== audio) return;
    // The app asks as soon as its list is low, which can be right after a
    // burst of advances: let the nsadvance coalescer/jump settle first, or the
    // list would be named from the page's old index.
    if (nativeNeedTimer) clearTimeout(nativeNeedTimer);
    nativeNeedTimer = setTimeout(() => {
      nativeNeedTimer = null;
      if (isNativeEl(audio) && audio === e.target) updateNativeNext(true);
    }, 60);
  }

  const RESYNC_MAX = 2;
  let resyncAt = 0;
  let resyncStep = 0;
  let resyncBusy = false;

  function onNativeDesync(e) {
    if (e && e.target && e.target !== audio) return;
    resyncNative(e && e.target && e.target.desyncReason ? e.target.desyncReason : "the app's player says so");
  }

  function adoptAppTrack(el, reason) {
    const key = el.advancedKey;
    if (!key) return false;
    const at = hinted.findIndex((h) => h.key === key);
    const h = at >= 0 ? hinted[at] : null;
    const s = get(player);
    if (h && trackKey(s.queue[h.index] || {}) === key) {
      logInfo("audio", `resync (${reason}): the app is on ${key}, the queue follows`, null, { important: true });
      onNativeAdvance({ target: el });
      return true;
    }
    logInfo("audio", `resync (${reason}): the app is on ${key}, which the queue does not hold`, null, {
      important: true,
    });
    el.dropAdvance();
    if ($current) loadTrack($current, { hard: true });
    return true;
  }

  function resyncNative(reason) {
    const el = audio;
    if (!el || !isNativeEl(el)) return;
    const nowMs = Date.now();
    if (nowMs - resyncAt < 300) return;
    resyncAt = nowMs;
    if (loadingTrack || switching || chasing || recovering || xfade) return;
    if (el.advancedKey) {
      if (adoptAppTrack(el, reason)) return;
    }
    const cur = $current;
    if (!cur || !curId || resyncBusy) return;
    resyncBusy = true;
    logInfo("audio", `resync (${reason})`, null, { important: true });
    el.probe()
      .then((probed) => {
        resyncBusy = false;
        if (probed !== audio) return;
        resyncStep = 0;
        if (probed.advancedKey && adoptAppTrack(probed, reason)) return;
        const pos = lastKnownTime > 0.5 ? lastKnownTime : probed.currentTime;
        if (get(player).playing) {
          if (isFinite(pos) && pos > 0.5 && Math.abs(probed.currentTime - pos) > 1.5) safeSeek(pos);
          if (probed.paused) startPlayback("resync");
        } else if (!probed.paused) probed.pause();
        updateNativeNext(true);
        pushPositionState();
      })
      .catch(() => {
        resyncBusy = false;
        if (el !== audio) return;
        resyncStep++;
        logInfo("audio", `resync (${reason}): the app's player did not answer (${resyncStep})`, null, {
          important: true,
        });
        if (resyncStep > RESYNC_MAX) {
          noteNativeFault("the app's player stopped answering");
          fallBackToPage();
          return;
        }
        if ($current) moveSourceToFresh($current, "the app's player did not answer");
      });
  }

  function checkNativeStep() {
    const el = audio;
    if (!el || !isNativeEl(el)) return;
    if (el.advancedKey && el.advancedKey !== curId) {
      resyncNative("the app is on another track");
      return;
    }
    if (!el.paused && el.currentTime > 0.25) resyncStep = 0;
  }

  // From bridge 8 the app keeps the list while the page is VISIBLE too: naming
  // it only once the page was hidden raced the page being throttled (an
  // IndexedDB read per track, on a page about to stop running), and the app
  // only follows it while its activity is stopped anyway.
  function nativeOwnsBackground() {
    return isNativeEl(audio) && !stale(audio) && audio.ownsBackground;
  }
  // The app ends this track and goes on by itself: the page must not start a
  // crossfade or a trimmed ending of its own. A hidden page still runs the
  // events the app sends it (only its timers are throttled), so it used to
  // start one on a timeupdate and stall halfway through it.
  function nativeOwnsTransition() {
    return nativeOwnsBackground() && (pageHidden || nativeBackground || audio.appInBackground) && hinted.length > 0;
  }
  // Where a track's audio ends, for the app to cut there (0: its file's end).
  function trimEndFor(track) {
    const e = edgesFor(track);
    if (!e || !(e.end > 0)) return 0;
    const d = +e.duration || +track.duration || 0;
    if (!d || e.end > d - 0.2) return 0;
    return e.end;
  }

  function hintTransient() {
    // A load/switch/chase in flight is not "nothing follows": keep the app's
    // current list instead of clearing it (a background transition would then
    // lose the very list the app is following).
    return !curId || loadingTrack || switching || chasing || recovering;
  }

  function nextHintTargets() {
    // The explicit onStop hook is a background signal even when the WebView
    // never hears visibilitychange (the app deliberately skips onPause), and
    // a stale native element still has to be told the long list before it is
    // replaced.
    if (!pageHidden && !nativeBackground && !nativeOwnsBackground()) return [];
    // A crossfade being armed (its incoming track preloading, XFADE_PRELOAD
    // before the fade) keeps the list: the screen may lock right then, and the
    // fade is the page's own to give up (onTime). Once fading, the list is the
    // incoming element's, which is `audio` by then.
    if (hintTransient()) return [];
    if (sleepStopsAtTrackEnd()) return [];
    const s = get(player);
    if (s.repeat === "one" || repeatsItself(s) || !s.queue.length) return [];
    const out = [];
    let prev = curId;
    for (let i = 1; i <= hintAhead(); i++) {
      let index = s.index + i;
      if (index >= s.queue.length) {
        if (s.repeat !== "all") break;
        index %= s.queue.length;
      }
      const track = s.queue[index];
      // The same track twice in a row is a restart of the element, not a new source.
      if (!track || trackKey(track) === prev) break;
      out.push({ track, index });
      prev = trackKey(track);
    }
    return out;
  }

  async function hintUrl(track) {
    const key = trackKey(track);
    const abs = (u) => new URL(u, window.location.href).href;
    // Only a file the APP keeps is of use to it. A download kept by the page
    // is a blob the app cannot read: asking for its URL read two IndexedDB
    // records and made an object URL just to revoke it, for up to 200 titles
    // as the app went to the background.
    if (isDownloaded(key) && nativeHas(key)) {
      try {
        const u = await getObjectURL(key);
        if (u && u.startsWith("blob:")) URL.revokeObjectURL(u);
        else if (u) return abs(u); // kept by the app itself
      } catch {
        /* below */
      }
    }
    // Offline, the page would play its own copy, which the app cannot read.
    if (!get(online)) return null;
    return abs(api.streamUrl(trackRef(track), get(quality)));
  }

  async function updateNativeNext(force = false) {
    const el = audio;
    if (!isNativeEl(el) || !el.canChain) return;
    // A native advance is waiting for the page to adopt it: keep the list that
    // names it. Re-arming now from the page's old index (a visibility change,
    // a progress tick) would forget the track the app is already playing.
    if (el.advancedKey) return;
    const targets = nextHintTargets();
    // Do not clear the app's list while a load/switch/chase is in flight: the
    // previous list is still the app's to follow if the screen goes off now.
    if (!targets.length && hintTransient()) return;
    // Where the first few end is asked now (once per track, kept on the device):
    // the server only says it for the current and the next one otherwise, and
    // the app cuts a song it was given no bounds for at its file's end.
    if (el.ownsBackground && get(trimSilence)) {
      const db = get(trimThresholdDb);
      for (const { track } of targets.slice(0, EDGES_AHEAD)) {
        // This runs on every progress tick, and a miss (not archived yet) is
        // not kept by edges.js: one ask per track and threshold per session.
        const ask = trackKey(track) + "@" + db;
        if (track.podcast || edgesAsked.has(ask)) continue;
        edgesAsked.add(ask);
        primeEdges(trackKey(track), db);
      }
    }
    const want = targets.map(({ track, index }) => {
      const e = edgesFor(track);
      return {
        track, index, at: e && e.start > 0.25 ? e.start : 0, e: trimEndFor(track), v: directVolumeFor(gainFor(track)),
      };
    });
    const end = want.length && $current ? trimEndFor($current) : 0;
    const rep = repeatModeFor(get(player));
    const sig = want.length
      ? get(quality) + "|" + end + "|" + rep + "|" +
        want.map((w) => `${trackKey(w.track)}@${w.index}:${w.at}:${w.e}:${w.v.toFixed(3)}`).join(",")
      : "";
    // Per element: a quality switch or a crossfade hands the track to the other
    // player, which has been told nothing, whatever the list looks like. A
    // refill request (force) re-sends even when the signature is unchanged.
    if (sig === hintSig && el === hintEl && !force) return;
    hintSig = sig;
    hintEl = el;
    const seq = ++hintSeq;
    const list = [];
    const keys = [];
    for (const [i, w] of want.entries()) {
      const url = await hintUrl(w.track);
      if (seq !== hintSeq || el !== audio) return;
      if (!url) break; // the app cannot play this one: it stops there
      const t = w.track;
      let cover = "";
      try {
        cover = new URL(api.coverUrl(trackRef(t)), window.location.href).href;
      } catch {
        /* none */
      }
      // The near titles carry the full metadata (the notification names them
      // now); far ones are compact so 200 entries stay under the bridge limit.
      const full = i < META_AHEAD;
      const cut = (s, n) => String(s || "").slice(0, n);
      list.push({
        url,
        at: w.at,
        e: w.e,
        v: w.v,
        k: trackKey(t),
        meta: {
          title: cut(t.title, full ? 200 : 90),
          artist: cut(artistLine(t), full ? 200 : 90),
          album: cut(t.album?.title, full ? 200 : 70),
          cover,
          duration: t.duration || 0,
        },
      });
      keys.push({ key: trackKey(t), index: w.index });
    }
    hinted = keys;
    el.setNext(list, list.length ? end : 0, rep, force);
  }
  // Every input of the decision; the signature keeps a progress tick from
  // sending anything.
  $: audio, $player, $current, $quality, pageHidden, nativeBackground, loadingTrack, xfade, chasing,
    guard("native-next", updateNativeNext);

  function onNativeAdvance(e) {
    const el = e && e.target;
    if (!el || !isNativeEl(el)) return;
    const key = el.advancedKey;
    if (!key || key === lastAdvanceKey) return; // a coalesced burst, or already handled
    lastAdvanceKey = key;
    logInfo("audio", `the app went on to ${key} by itself`, null, { important: true });
    const at = hinted.findIndex((h) => h.key === key);
    const h = at >= 0 ? hinted[at] : null;
    // What is left of the list is what the app still has.
    hinted = h ? hinted.slice(at + 1) : [];
    const s = get(player);
    if (el !== audio || !h || trackKey(s.queue[h.index] || {}) !== key) {
      // Not a track the queue expects (it moved meanwhile): the page plays
      // what it decides, from a source of its own.
      hintSig = "";
      el.dropAdvance();
      if (el === audio && !loadingTrack) {
        if (s.repeat === "one" && $current) loadTrack($current, { hard: true });
        else onEnded({ target: el });
      }
      return;
    }
    // A page frozen through several advances hears them in a burst. If a load
    // for an older key is still in flight, supersede it with the newest one
    // instead of dropping it: the old load's token/curId check bails out, and
    // the queue lands on the track the app is really playing.
    if (loadingTrack && (curId === key || get(player).index === h.index)) {
      lastAdvanceKey = null;
      return;
    }
    const cur = $current;
    if (cur && cur.podcast) markEpisodeFinished(trackKey(cur), cur.duration || 0);
    adoptKey = key;
    player.follow(h.index);
  }

  async function onEnded(e) {
    logInfo("audio", "ended", null, { important: true });
    // The track a watch belongs to is over: its target means nothing here.
    cancelSeekWatch();
    // Mid-crossfade the outgoing element reaches its own end while still
    // ramping down. That is expected and harmless: its ramp finishes on its
    // timer, and the queue has already advanced. Acting on it here would
    // advance it a second time.
    if (xfade && xfade.phase === "fading" && e && e.target === xfade.old) return;
    if (e && e.target !== audio) return; // ignore the idle/preloading element
    endSeenFor = curId;
    // The head is not the track: its end is the hand-over's backstop, never the
    // end of the track — six seconds in, it must not advance the queue.
    if (curIsHead) {
      finishHead();
      return;
    }
    // A track ending while a crossfade is still being prepared means the
    // preload lost the race. Drop it and advance normally.
    if (xfade) cancelCrossfade();
    // A track change is mid-flight: this `ended` comes from the OUTGOING source
    // finishing during the load gap — acting on it would double-advance.
    if (loadingTrack) return;
    const s = get(player);
    const cur = $current;
    // Finished a podcast episode: flag it done (shows as "Terminé", no resume
    // into the credits). (repeat "one" restarts it, so leave it alone.)
    if (cur && cur.podcast && s.repeat !== "one")
      markEpisodeFinished(trackKey(cur), cur.duration || 0);
    // A sleep timer set to "end of the track" ends here: the next track is lined
    // up, paused, and the play time is reported like any other stop.
    if (finishSleepAtTrackEnd()) {
      flushListen(null);
      return;
    }
    if (s.repeat === "one") {
      // The same restart as a "previous" from mid-track, NOT a bare seek to 0:
      // the element's last known position (the end) would survive it, and
      // onElPlay's guard against a mobile suspend rewinding the element to 0
      // would send it straight back there — every archived track then "ended"
      // again at once, over and over. A first-play stream cannot seek, which is
      // why it only broke once the track was on disk. It also re-arms the
      // trimmed ending for the next pass.
      restartCurrent();
      return;
    }
    if (s.index < s.queue.length - 1) {
      player.next();
      return;
    }
    if (s.repeat === "all") {
      player.follow(0);
      return;
    }
    if (s.autoplay && cur) {
      const queueId = player.queueId();
      const seq = s.seq;
      try {
        const more = (await nextBatch(s)).filter((t) => trackKey(t) !== trackKey(cur));
        if (more.length) {
          appendAndMove(queueId, cur, s.index, more);
          return;
        }
      } catch {
        /* ignore */
      }
      // Something else was started while the answer travelled: an empty or a
      // failed one must not stop it.
      if (player.queueId() !== queueId || get(player).seq !== seq) return;
    }
    flushListen(null); // playback stops here — report the final track
    player.halt();
  }

  // A "next" tapped on the LAST title has nowhere to go. skipNext() deliberately
  // leaves the audio playing and bumps atEndSeq (so the tap never reads as a
  // silent pause); this answers it like a natural end would — the same
  // continuation nextBatch() — and, when that yields nothing (no autoplay,
  // offline, empty source, error, or 3 s without an answer), says so with a way
  // back instead of leaving a dead button. A late answer after the timeout is
  // dropped. The initial 0 is ignored (only a change fires).
  let lastAtEndSeq = $player.atEndSeq;
  let endContinuationBusy = false;
  // An answer to "what comes after `cur`" lands only where it was asked: the
  // person (or another refill) may have moved on while it travelled. Appended
  // blindly with autoExtend, a second answer moved the queue on AGAIN — one
  // tap on « Suivant » skipped two titles in the Flow (measured T1 → T3).
  function appendAndMove(queueId, cur, index, more) {
    if (player.queueId() !== queueId) return; // another queue, or this one was cleared
    const now = get(player);
    if (now.index !== index || trackKey(now.queue[now.index]) !== trackKey(cur)) return;
    if (now.index < now.queue.length - 1) {
      // Something else queued a next meanwhile: play it, append nothing.
      player.next();
      return;
    }
    player.autoExtend(more);
  }
  async function continueAfterEnd() {
    if (endContinuationBusy) return;
    endContinuationBusy = true;
    try {
      const s = get(player);
      const queueId = player.queueId();
      const cur = s.queue[s.index];
      const flow = !!(s.context && s.context.kind === "flow");
      if (s.autoplay && cur) {
        let timedOut = false;
        // The Flow has no list to fall back on: its one request gets a mobile
        // link's time (the reserve normally answers before any of this).
        const timeout = new Promise((resolve) =>
          setTimeout(() => {
            timedOut = true;
            resolve(null);
          }, flow ? 10000 : 3000)
        );
        const more = await Promise.race([
          nextBatch(s)
            .then((list) => (list || []).filter((t) => trackKey(t) !== trackKey(cur)))
            .catch(() => null),
          timeout,
        ]);
        if (!timedOut && more && more.length) {
          appendAndMove(queueId, cur, s.index, more);
          return;
        }
      }
      // What plays now is another queue: nothing about this one is worth saying.
      if (player.queueId() !== queueId) return;
      if (flow) {
        toasts.push("Le Flow ne répond pas", "error", 6000, {
          label: "Réessayer",
          run: () => player.skipNext(),
        });
        return;
      }
      toasts.push("Fin de la file", "info", 6000, {
        label: "Relancer",
        run: () => player.jump(0),
      });
    } finally {
      endContinuationBusy = false;
    }
  }
  $: if ($player.atEndSeq !== lastAtEndSeq) {
    const seq = $player.atEndSeq;
    lastAtEndSeq = seq;
    if (seq > 0) continueAfterEnd();
  }

  // What this listening session said, for the radio and the Flow refills:
  // the titles heard through and the ones skipped (under 30 s — the server's
  // own rule, neezer/listening.py). A new context is a new session.
  const SKIP_UNDER = 30;
  let session = { key: null, heard: [], skipped: [], seed: null };
  function sessionFor(s) {
    const c = s.context || {};
    const key = `${c.kind || ""}:${c.id || ""}`;
    if (session.key !== key) session = { key, heard: [], skipped: [], seed: null };
    return session;
  }
  function noteSession(s, id, listened) {
    const ss = sessionFor(s);
    if (listened < SKIP_UNDER) ss.skipped = [...ss.skipped.slice(-29), id];
    else ss.heard = [...ss.heard.slice(-19), id];
  }
  // The seed every refill of this queue is asked with: a radio's own, else the
  // title playing when the queue first ran out — and then kept, so the
  // continuation never wanders off a neighbour of a neighbour at a time.
  function radioSeed(s) {
    const c = s.context || {};
    if (c.kind === "radio" && c.id)
      return c.artist
        ? { kind: "track", id: String(c.id), artist: String(c.artist) }
        : { kind: "track", id: String(c.id) };
    if ((c.kind === "artist-radio" || c.kind === "artist") && c.id)
      return { kind: "artist", id: String(c.id) };
    // A genre station refills from its STYLE, never from the title playing:
    // the server keeps it in the branch and steers with the same session.
    if (c.kind === "genre-radio" && c.id) return { kind: "genre", id: String(c.id) };
    const ss = sessionFor(s);
    if (!ss.seed) {
      const t = s.queue[s.queue.length - 1] || s.queue[s.index];
      if (t) ss.seed = { kind: "track", id: String(trackRef(t)) };
    }
    return ss.seed;
  }
  async function nextBatch(s) {
    const ss = sessionFor(s);
    const exclude = s.queue.slice(-400).map((t) => trackRef(t));
    // The Flow is chosen one title at a time (lib/flow.js): here only when
    // its choice failed and the queue ran out.
    if (s.context && s.context.kind === "flow") return flowNextNow();
    const seed = radioSeed(s);
    if (!seed) return [];
    if (seed.kind === "genre")
      return (
        (await api.genreRadioNext(seed.id, { recent: ss.heard, skipped: ss.skipped, exclude }))
          .tracks || []
      );
    return (
      (await api.radioNext(seed, { recent: ss.heard, skipped: ss.skipped, exclude })).tracks || []
    );
  }

  // Keep the queue topped up so a radio plays endlessly (lib/topup.js).
  const ensureUpcoming = createTopup({
    player,
    online,
    seedOf: radioSeed,
    ask: nextBatch,
    onExhausted: (key) => logInfo("queue", `top-up found nothing new (${key}) — not asking again`),
  });

  // Re-check the buffer each time the playing track changes.
  $: if ($current) ensureUpcoming();

  // The Flow's next title is chosen as soon as the playing one is the last
  // (lib/flow.js#tick), so it is queued and preloaded before any "suivant".
  $: if ($player.context && $player.context.kind === "flow") {
    const s = $player;
    const fade = get(crossfadeEnabled) ? +get(crossfadeSeconds) || 0 : 0;
    const remaining = s.duration > 0 ? s.duration - s.currentTime - fade : Infinity;
    flowTick(s, { remaining, background: pageHidden || !!audio?.appInBackground });
  }

  // Ask the SERVER to pre-archive only the next track (n+1) so it starts
  // instantly, and re-fire whenever that upcoming track changes — a skip, a
  // queue extension, or a Flow re-tune. Keeping that to a single track avoids
  // hammering the archiver; the on-device prefetch below covers the rest, and
  // pulling a track through /api/stream archives it server-side anyway.
  let prefetchedId = null;
  let lastAhead = 0;
  let prefetchTimer = null;
  let archiveTimer = null;
  // Debounce before asking the server to pre-archive the next track. Without
  // it, zapping through a playlist queued one FLAC archive job PER SKIP on the
  // server — only a "next" that survives the debounce gets archived.
  const ARCHIVE_DELAY = 4000;
  // Delay before pulling the next track's audio into the on-device cache. It
  // gives the CURRENT track's buffering first claim on the bandwidth, and it
  // means skipping through a playlist doesn't fire a full audio download per
  // skip — only a "next" that survives the delay gets fetched. Three seconds,
  // not twelve: the read steps aside entirely (abort + Range) while an element
  // wants the link (lib/playcache.js#prefetchTrack), so starting earlier can no
  // longer cost the current track anything, and the next one has that much more
  // of its file in hand when the person taps.
  const PREFETCH_DELAY = 3000;
  // Still the upcoming track at fire time? A skip meanwhile changed `next`
  // (and rescheduled us).
  function stillNext(id) {
    const s = get(player);
    return s.index >= 0 && trackKey(s.queue[s.index + 1]) === id;
  }
  // Is `track` still inside the window we're supposed to be buffering?
  function stillUpcoming(track) {
    const s = get(player);
    if (s.index < 0) return false;
    const upcoming = s.queue.slice(s.index + 1, s.index + 1 + prefetchAhead());
    return upcoming.some((t) => t && trackKey(t) === trackKey(track));
  }
  $: {
    const ahead = $prefetchCount; // re-arm when the setting changes
    const nextTrack =
      $player.index >= 0 ? $player.queue[$player.index + 1] : null;
    const nextId = trackKey(nextTrack);
    const nextRef = trackRef(nextTrack);
    // Raising the buffer depth mid-play should take effect now, not at the next
    // track change — so a changed setting re-arms even on the same "next".
    if (ahead !== lastAhead) {
      lastAhead = ahead;
      prefetchedId = null;
    }
    // Skip when offline or when the next track is already on the device (it'll
    // play from its local blob anyway).
    if (nextId && nextId !== prefetchedId && $online && !isDownloaded(nextId)) {
      prefetchedId = nextId;
      clearTimeout(archiveTimer);
      archiveTimer = setTimeout(() => {
        if (stillNext(nextId) && get(online))
          // Prefetch priority: this one track is about to be needed, so it goes
          // ahead of whatever bulk archiving is running, and behind nothing.
          api.download([nextRef], "prefetch").catch(() => {});
      }, ARCHIVE_DELAY);
      clearTimeout(prefetchTimer);
      const runPrefetch = async () => {
        if (!stillNext(nextId) || !get(online) || !get(prefetchEnabled)) return;
        // The last rung of the ladder. A track that is still buffering has not
        // finished wanting the link, and the NEXT track wanting it too is how
        // the one you are listening to stalls. Wait it out rather than dropping
        // the batch: the point is to go last, not to be skipped.
        if (!get(playable)) {
          prefetchTimer = setTimeout(runPrefetch, 2000);
          return;
        }
        const s = get(player);
        const upcoming = s.queue.slice(s.index + 1, s.index + 1 + prefetchAhead());
        // The HEAD first — the track's first seconds, a finished ~48 KB file:
        // that is what makes the next tap sound at once where the whole stream
        // could not arrive, and it costs a fraction of it. Sequential, never
        // parallel: one link, one read at a time, and the whole file is worth
        // more once the head is in hand.
        // Never on the app's own player: a head is a blob, which it does not play.
        if (!(audio && isNativeEl(audio)))
          await prefetchHead(upcoming[0], get(quality), stillUpcoming).catch(() => {});
        if (!stillNext(nextId) || !get(online) || !get(prefetchEnabled)) return;
        // The whole configured run, nearest first — prefetchUpcoming walks it
        // one track at a time and gives up as soon as the queue moves on.
        await prefetchUpcoming(upcoming, get(quality), stillUpcoming).catch(() => {});
      };
      prefetchTimer = setTimeout(runPrefetch, PREFETCH_DELAY);
    }
  }


  // The OS fetches the notification artwork itself, ONCE, with no retry — and
  // the Deezer image CDN is flaky enough that this regularly left the system
  // notification artless. So the art is fetched HERE (retried, through the
  // server-side cached /api/cover proxy, with the page's session cookie) and
  // handed to the media session as a local blob: URL that always displays.
  let detachLadder = null; // readiness listeners on the element in use
  let artSeq = 0; // invalidates an in-flight artwork fetch on track change
  let artCache = { key: null, url: null }; // current track's fetched artwork

  async function notificationArt(track) {
    const cover = track.album?.cover;
    const offline = resolveCover(get(offlineCovers), cover);
    if (offline && offline !== cover) return offline; // already a local blob
    const key = coverKey(cover) || "id:" + trackKey(track);
    if (artCache.key === key && artCache.url) return artCache.url;
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        const res = await fetch(api.coverUrl(trackRef(track)), {
          credentials: "include",
        });
        // The server's answer that there is no art at all: asking again in
        // 800 ms gets the same one (it was asked three times per such track).
        if (res.status === 404) break;
        if (!res.ok) throw new Error(String(res.status));
        const url = URL.createObjectURL(await res.blob());
        if (artCache.url && artCache.url.startsWith("blob:")) {
          try {
            URL.revokeObjectURL(artCache.url);
          } catch {
            /* ignore */
          }
        }
        artCache = { key, url };
        return url;
      } catch {
        await new Promise((r) => setTimeout(r, 800 * (attempt + 1)));
      }
    }
    return cover || null; // last resort: let the OS try the CDN URL itself
  }

  function updateMediaSession(track, { art = true } = {}) {
    if (!("mediaSession" in navigator) || !track) return;
    const seq = ++artSeq;
    const setMeta = (art) => {
      try {
        // Beyond the primary art (often a blob: the Android app's shim can't
        // fetch), also list the same-origin /api/cover proxy (server-cached,
        // reliable) and the plain CDN URL. Browsers use the first entry; the
        // native shim picks the first non-blob one.
        const artwork = [];
        const add = (u) => {
          if (u && !artwork.some((a) => a.src === u))
            artwork.push({ src: u, sizes: "500x500" });
        };
        add(art);
        try {
          add(new URL(api.coverUrl(trackRef(track)), window.location.href).href);
        } catch {
          /* ignore */
        }
        add(baseCover(track.album?.cover));
        navigator.mediaSession.metadata = new MediaMetadata({
          title: track.title,
          // The full credit line, so the lockscreen / car head unit shows the
          // features too — same string as the app's own now-playing.
          artist: artistLine(track),
          album: track.album?.title,
          artwork,
        });
      } catch {
        /* ignore */
      }
    };
    // Title/artist must show instantly; the artwork upgrade follows as soon as
    // the reliable (blob) copy is in hand.
    setMeta(resolveCover(get(offlineCovers), track.album?.cover));
    if (art)
      notificationArt(track).then((a) => {
        if (a && seq === artSeq) setMeta(a);
      });
    try {
      navigator.mediaSession.setActionHandler("play", () => player.play());
      navigator.mediaSession.setActionHandler("pause", () => player.pause());
      navigator.mediaSession.setActionHandler("nexttrack", () => player.skipNext());
      navigator.mediaSession.setActionHandler("previoustrack", () => player.prev());
      // Scrubbing + skip from the OS notification / lock screen. All through
      // performSeek so live streams are chased instead of reset to 0.
      navigator.mediaSession.setActionHandler("seekto", (d) => {
        if (audio && d.seekTime != null) performSeek(d.seekTime);
      });
      navigator.mediaSession.setActionHandler("seekbackward", (d) => {
        if (audio) performSeek(Math.max(0, trackTime() - (d.seekOffset || 10)));
      });
      navigator.mediaSession.setActionHandler("seekforward", (d) => {
        if (audio) performSeek(trackTime() + (d.seekOffset || 10));
      });
    } catch {
      /* ignore */
    }
  }
</script>

<!-- the <audio> elements are created and managed in JS (see makeEl/switchQuality).
     The bar and the full-screen views are their own component: a remote
     control renders exactly the same ones, with no engine behind them. -->
<PlayerBar />
