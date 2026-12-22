<script>
  import { entityRef, trackEntityRef } from "../lib/entity.js";
  // Mobile now-playing. The cover carousel is a native CSS scroll-snap strip
  // (smooth, momentum, no transform math): three slots [prev, current, next],
  // current centred, neighbours peeking. When the user settles on a neighbour we
  // advance the queue and re-centre, so the cover they swiped to stays put.
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { tick, onMount, onDestroy } from "svelte";
  import { REMOTE, CAN_KEEP, CAN_BROWSE } from "../lib/remote/mode.js";
  import { push } from "svelte-spa-router";
  import { fadeIn, sheet, swap, motionLevel } from "../lib/motion.js";
  import { tracker, projected, settle, eventTime, claimDrag, releaseDrag } from "../lib/gesture.js";
  import {
    player,
    current,
    playing,
    favorites,
    immersiveOpen,
    immersiveShown,
    seekTo,
    buffered,
    openMenu,
    offlineCovers,
    openPlaylistPicker,
    openShare,
  } from "../lib/stores.js";
  import { toggleFavorite, buildTrackMenu } from "../lib/actions.js";
  import { keepNativeMenu } from "../lib/trackmenu.js";
  import { duration as fmtDuration, hiResCover, resolveCover, cssUrl } from "../lib/format.js";
  import { playbackLabel, playbackBusy } from "../lib/playback.js";
  import { createBackdrop } from "../lib/backdrop.js";
  import { api } from "../lib/api.js";
  import {
    vizMode,
    vizWorld,
    flashLevel,
    vizQuality,
    vizPalette,
    vizIntensity,
    vizFps,
    vizBeatDetect,
    vizFullBleed,
    vizScopeOrientation,
    vizScopeColour,
    vizShowStyle,
    ecoMode,
  } from "../lib/stores.js";
  import { effectiveMode, MODE_BY_ID } from "../lib/viz/modes.js";
  import { readout } from "../lib/audio/engine.js";
  import { servedStyleLabel } from "../lib/trackverdict.js";
  import Visualizer from "./Visualizer.svelte";
  import { currentLyricLine } from "../lib/lyrics.js";
  import { chaptersByEpisode, chapterAt, chapterLabel, chapterCountLabel, nextChapter, podcastAbout } from "../lib/chapters.js";
  import { panelRequest, takePanelRequest } from "../lib/transcript.js";
  import Cover from "./Cover.svelte";
  import PartyButton from "./PartyButton.svelte";
  import RemoteButton from "./RemoteButton.svelte";
  import TimeEnd from "./TimeEnd.svelte";
  import Icon from "./Icon.svelte";
  import FlowControls from "./FlowControls.svelte";
  import FlowUpNext from "./FlowUpNext.svelte";
  import { flowLive } from "../lib/flow.js";
  import ArtistLine from "./ArtistLine.svelte";
  import QualityMenu from "./QualityMenu.svelte";
  import QueueHead from "./QueueHead.svelte";
  import QueueList from "./QueueList.svelte";
  import SleepButton from "./SleepButton.svelte";
  import SpeedButton from "./SpeedButton.svelte";
  import NowPlayingMore from "./NowPlayingMore.svelte";
  import Lyrics from "./Lyrics.svelte";
  import ChapterTicks from "./ChapterTicks.svelte";

  let showQueue = false;
  let showLyrics = false;
  let panelSeg = null;
  let panelPosition = null;
  let panelToken = 0;
  let panelSegTimer = null;

  // One sheet at a time: the lyrics view, the queue and the À propos panel all
  // live over the same player, and two stacked scrollers would fight for the
  // gesture and for the close.
  function openLyrics() {
    showQueue = false;
    showLyrics = true;
  }
  function openQueue() {
    showLyrics = false;
    showQueue = true;
  }

  // A long press (a right click) on the title: what it is — its « À propos »
  // (credits, the artist, what sounds alike). A tap still opens its album.
  function titleInfo(e) {
    if (keepNativeMenu(e) || !moreAvailable) return;
    e.preventDefault();
    openMore();
  }

  function trackMenu(e) {
    e.preventDefault();
    e.stopPropagation();
    if (!$current) return;
    const coords = { clientX: e.clientX, clientY: e.clientY, preventDefault() {}, stopPropagation() {} };
    openMenu(coords, buildTrackMenu($current, go));
  }

  // -- animation -------------------------------------------------------------
  // The scene, its effort and its palette all come from the settings; the
  // Visualizer component owns the canvas and the loop. `effectiveMode` is what
  // degrades a rhythm-driven scene when the user has switched the analysis off,
  // so the player never shows a dead canvas.
  $: vmode = effectiveMode($vizMode, $vizBeatDetect, $ecoMode);
  $: fullBleed = $vizFullBleed && (MODE_BY_ID.get(vmode)?.fullBleed ?? false);
  $: stripViz = vmode === "bars";
  // The player opens first; the animation (its modules, its GL context, its
  // shaders) starts once the opening has been drawn, and stays for the exit. One
  // frame later, not in the flush that says so: building it held back the
  // hand-over of the app's ground by 90 to 350 ms.
  let staged = false;
  let staging = 0;
  $: if ($immersiveShown && !staging) staging = requestAnimationFrame(() => (staging = setTimeout(() => (staged = true))));
  // The genre is the SERVER's answer and nothing else (the analyser pins it,
  // audio/engine.js adoptVerdict, and runs no classifier of its own): a track
  // the server has no genre for shows none.
  $: styleLabel = $vizShowStyle ? $servedStyleLabel : "";

  $: podcast = !!$current?.podcast;
  $: moreAvailable =
    CAN_BROWSE &&
    !!$current &&
    (!podcast || podcastAbout($current) || $current.transcript != null);
  $: chapterEntry = podcast ? $chaptersByEpisode[String($current?.id || "")] || null : null;
  $: chapterList = chapterEntry?.chapters || [];
  $: chapterNow = podcast ? chapterAt(chapterList, $player.currentTime) : null;
  $: chapterNext = podcast && !chapterNow ? nextChapter(chapterList, $player.currentTime) : null;
  $: ctxLine = podcast
    ? chapterNow
      ? chapterLabel(chapterList, chapterNow.index)
      : chapterNext
        ? "Prochain chapitre · " + (chapterNext.chapter.title || "Chapitre " + (chapterNext.index + 1))
        : ($current?.chapter_count || 0) > 0
          ? chapterCountLabel($current.chapter_count)
          : moreAvailable
            ? "À propos"
            : "Podcast"
    : styleLabel;
  $: if (podcast && showLyrics) showLyrics = false;
  $: if (!moreAvailable && (more || panelShown)) closeMore();

  function onVisibility() {
    if (document.hidden) {
      // Belt and braces for the same class of bug as onTouchCancel: not every
      // WebView build delivers a touchcancel when the app is sent to the
      // background mid-gesture. Drop the gesture here too, so coming back can
      // never show a sheet frozen where the finger left it.
      if (dragging || dragArmed) resetDrag();
      if (covActive || covDragging) {
        covActive = false;
        covAxis = null;
        covDragging = false;
        recentering = false;
        setSnap(true);
      }
      return;
    }
    // Returning to the foreground re-runs layout; put the strip back on the
    // current cover ourselves rather than letting a drifted scroll be measured.
    gestured = false;
    tick().then(centerCurrent);
  }
  onMount(() => {
    document.addEventListener("visibilitychange", onVisibility);
    return () => document.removeEventListener("visibilitychange", onVisibility);
  });

  // Blurred backdrop — crossfading layers driven by lib/backdrop.js (shared
  // with the desktop view). Resolved through the offline cache so the
  // background also shows in airplane mode.
  const bg = createBackdrop();
  // The second argument is the same-origin, server-cached copy of the same art,
  // used only if the (Deezer CDN) URL turns out to be unreachable — the backdrop
  // used to just keep the previous track's blur forever in that case.
  $: if (!$ecoMode)
    bg.set(
      resolveCover($offlineCovers, $current?.album?.cover),
      trackRef($current) ? api.coverUrl(trackRef($current)) : ""
    );

  $: q = $player.queue;
  $: idx = $player.index;
  // The queue button says how much is left, in the thumb's own words.
  $: upcoming = Math.max(0, q.length - idx - 1);
  $: prevT = idx > 0 ? q[idx - 1] : null;
  $: nextT = idx >= 0 && idx < q.length - 1 ? q[idx + 1] : null;
  $: fav = $current && $favorites.has(trackKey($current));
  $: progress = $player.duration ? ($player.currentTime / $player.duration) * 100 : 0;
  $: bufferedPct = $player.duration
    ? Math.min(100, Math.max(progress, ($buffered / $player.duration) * 100))
    : 0;
  $: repeatIcon = $player.repeat === "one" ? "repeat1" : "repeat";

  // Keep the playing track in view when the queue sheet is open (first quarter
  // on open, then follow as it advances).
  let queueVL;
  let firstQueueFollow = true;
  $: followQueue(showQueue, idx);
  async function followQueue() {
    if (!showQueue || idx < 0) return;
    await tick();
    // The queue is windowed, so the playing row may not be in the DOM — scroll
    // by index instead of querying for it.
    queueVL?.scrollToIndex(idx, { ratio: 0.25, smooth: !firstQueueFollow });
    firstQueueFollow = false;
  }
  $: if (!showQueue) firstQueueFollow = true;

  function close() {
    immersiveOpen.set(false);
  }

  // -- swipe-down to dismiss -------------------------------------------------
  // Drag the whole sheet down with the finger; release past a threshold closes
  // it. Gestures on the sliders or the queue sheet are left alone (they have
  // their own behaviour). The COVER is not excluded: it's the biggest, most
  // natural thing to grab, so it forwards a clearly-vertical gesture here —
  // see onCoverMove. Which is why the three steps below are functions rather
  // than inline code: the carousel drives exactly the same state.
  //
  // `dragY` and `dragging` are BOUND to ImmersivePlayer's `.player-host`: that
  // host is the element the `screen` transition moves (a component root cannot
  // play one), so the finger drags the host and the closing slide starts from
  // `dragY` (transitions.md P1).
  export let dragY = 0;
  export let dragging = false;
  // A JS-driven settle owns `dragY` frame by frame; the host's CSS transition
  // must stand down for the duration or the two fight (transitions.md P1).
  export let settling = false;
  // The release speed (px/ms, positive down), bound to the host so the closing
  // slide continues at the finger's speed instead of the token's.
  export let dragV = 0;
  let dragArmed = false;
  let dragStartX = 0;
  let dragStartY = 0;
  let dragAxis = null;
  // Distance (px) a gesture must travel before we commit it to an axis, and how
  // far the sheet has to be dragged to dismiss on release. Past the fraction it
  // is gone; under it, the RELEASE VELOCITY decides: a 40 px flick at 1.2 px/ms
  // is a dismissal, a slow 90 px drag is not (plan §3, S1/S4).
  const AXIS_LOCK = 8;
  const DISMISS_FRACTION = 0.22;
  const DISMISS_V = 0.5; // px/ms
  // How the finger left, for both vertical directions: `vDismiss` in px/ms
  // positive DOWN, `vReveal` positive UP (the panel opening).
  const vDismiss = tracker();
  const vReveal = tracker();
  const vPanel = tracker();
  let cancelSettle = null;
  function stopSettle() {
    cancelSettle?.();
    cancelSettle = null;
    settling = false;
  }
  const reduceMotion = () => $motionLevel !== "full";

  // -- swipe up: what is under the player ---------------------------------------
  // For music, the credits, the artist and the tracks that sound alike; for a
  // podcast, the episode's chapters, description and facts. The same vertical
  // gesture as the dismissal, the other way: the panel follows the finger up
  // from the bottom edge, and lets go of it open or closed depending on how far
  // it got. A remote control with nothing to browse has nothing under it.
  let reveal = 0; // px of the panel on screen: 0 = away, panelH() = fully open
  let revealing = false; // a finger is moving it
  let more = false; // settled open
  let panelShown = false; // mounted (it stays mounted while it slides away)
  let hideTimer = null;
  let panelEl = null;
  let closeBtn = null;
  let lastFocus = null;
  $: if (reveal > 0) {
    panelShown = true;
    clearTimeout(hideTimer);
  }
  const panelH = () => (typeof window === "undefined" ? 800 : window.innerHeight);

  function revealMove(up) {
    if (!moreAvailable || more || up <= 0) return;
    revealing = true;
    reveal = Math.min(up, panelH());
  }
  // Returns true when the release opened the panel.
  //
  // The SAME rule as the dismissal, mirrored: past 22 % of the screen (the same
  // fraction the sheet dismisses at, plan §3) it opens, and so does a flick
  // (0.45 px/ms upward) even when it barely travelled. A release that decides
  // neither returns to where the finger found it — never a jump to 0.
  function revealEnd() {
    if (!revealing) return false;
    revealing = false;
    const h = panelH();
    const v = vReveal.velocity(); // px/ms, positive = the finger was going up
    if (reveal + projected(v) > h * 0.22 || v > 0.45) {
      openMore();
      return true;
    }
    // It was never open: glide away from where the finger left it (the CSS
    // transition starts at the current translate, so nothing jumps).
    if (!more) {
      closeMore();
      return false;
    }
    const to = h;
    if (Math.abs(reveal - to) < 0.5) return false;
    settling = true;
    cancelSettle?.();
    cancelSettle = settle({
      from: reveal,
      to,
      velocity: v * 1000,
      response: 0.3,
      damping: 0.9,
      reduce: reduceMotion(),
      apply: (y) => (reveal = y),
      done: () => {
        settling = false;
        cancelSettle = null;
        reveal = to;
      },
    });
    return false;
  }
  $: if (
    $panelRequest &&
    $current?.podcast &&
    String($panelRequest.episodeId) === String($current.id)
  ) {
    applyPanelRequest();
  }

  function applyPanelRequest() {
    const request = takePanelRequest();
    if (!request) return;
    panelSeg = request.seg || "transcript";
    panelPosition = request.position;
    panelToken += 1;
    openMore();
    clearTimeout(panelSegTimer);
    panelSegTimer = setTimeout(() => {
      panelSeg = null;
      panelPosition = null;
    }, 3000);
  }

  function openMore() {
    if (!moreAvailable) return;
    stopSettle();
    lastFocus = document.activeElement;
    showQueue = false;
    showLyrics = false;
    clearTimeout(hideTimer);
    more = true;
    revealing = false;
    reveal = panelH();
    panelShown = true;
    tick().then(() => closeBtn?.focus({ preventScroll: true }));
  }
  function closeMore(delay = 320) {
    stopSettle();
    more = false;
    revealing = false;
    reveal = 0;
    // Unmounted once it has slid away (the glide is --dur-base, 200 ms, and
    // shorter or instant under reduced motion/eco): a bounded margin after it.
    // A release that was settled frame by frame has ALREADY travelled, so its
    // caller only needs a frame of margin (`delay`).
    clearTimeout(hideTimer);
    hideTimer = setTimeout(() => {
      if (Math.abs(reveal) < 0.5 && !revealing) {
        panelShown = false;
        if (lastFocus?.isConnected) lastFocus.focus?.({ preventScroll: true });
        lastFocus = null;
      }
    }, delay);
  }
  onDestroy(() => {
    clearTimeout(hideTimer);
    clearTimeout(panelSegTimer);
  });
  // A swipe down anywhere on the panel drags it back down: on its header always,
  // on its body when the body is scrolled to the top and the finger's first
  // move is DOWN. A gesture that commits to anything else (a scroll, a
  // horizontal shelf) belongs to whatever it started on, for its whole length.
  let panelDrag = null; // { x0, y0, head, top, axis: null | "y" | "no" }
  let panelBody;
  let swallowClick = false;
  function panelStart(e) {
    if (e.touches.length !== 1) return;
    stopSettle();
    const t = e.touches[0];
    const head = !!e.target.closest?.(".under-h");
    panelDrag = { x0: t.clientX, y0: t.clientY, head, top: head || !panelBody || panelBody.scrollTop <= 0, axis: head ? "y" : null };
    vPanel.reset();
    vPanel.sample(reveal, eventTime(e));
  }
  function panelMove(e) {
    if (!panelDrag || panelDrag.axis === "no") return;
    const t = e.touches[0];
    const dx = t.clientX - panelDrag.x0;
    const dy = t.clientY - panelDrag.y0;
    if (!panelDrag.axis) {
      if (Math.abs(dx) < 6 && Math.abs(dy) < 6) return;
      panelDrag.axis = panelDrag.top && dy > 0 && dy > Math.abs(dx) ? "y" : "no";
      if (panelDrag.axis === "no") return;
    }
    if (dy <= 0 && !revealing) return;
    if (e.cancelable) e.preventDefault();
    revealing = true;
    reveal = Math.max(0, Math.min(panelH(), panelH() - dy));
    vPanel.sample(reveal, eventTime(e));
  }
  function panelEnd() {
    if (!panelDrag) return;
    panelDrag = null;
    if (!revealing) return;
    revealing = false;
    // The browser may still synthesise a click from the drag: it opened nothing.
    swallowClick = true;
    setTimeout(() => (swallowClick = false), 400);
    const h = panelH();
    const v = vPanel.velocity(); // px/ms on `reveal`: negative = going away
    // The same rule as the sheet's own dismiss, mirrored: distance OR speed.
    if (h - reveal > 90 || -v > 0.45) {
      // Slide away from where the finger let go, at the finger's speed.
      panelSettle(0, v, 0.9, () => closeMore(120));
      return;
    }
    // Not a close: spring back up from where the finger let go.
    panelSettle(h, v, 0.9);
  }
  function panelCancel() {
    // A cancel decides nothing: it stays where it was.
    panelDrag = null;
    if (!revealing) return;
    revealing = false;
    const to = more ? panelH() : 0;
    panelSettle(to, 0, 1, to === 0 ? () => closeMore(120) : null);
  }
  // One spring for the panel's own release paths: from the finger's offset and
  // speed. `after` runs once it has landed.
  function panelSettle(to, v, damping, after = null) {
    if (Math.abs(reveal - to) < 0.5) {
      reveal = to;
      after?.();
      return;
    }
    settling = true;
    cancelSettle?.();
    cancelSettle = settle({
      from: reveal,
      to,
      velocity: v * 1000,
      response: 0.3,
      damping,
      reduce: reduceMotion(),
      apply: (y) => (reveal = y),
      done: () => {
        settling = false;
        cancelSettle = null;
        reveal = to;
        after?.();
      },
    });
  }
  function onPanelKey(e) {
    if (!more) return;
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      closeMore();
      return;
    }
    if (e.key !== "Tab" || !panelEl) return;
    const focusable = [
      ...panelEl.querySelectorAll(
        'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
      ),
    ].filter((el) => el.getClientRects().length > 0);
    if (!focusable.length) {
      e.preventDefault();
      panelEl.focus();
      return;
    }
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (e.shiftKey && (document.activeElement === first || document.activeElement === panelEl)) {
      e.preventDefault();
      last.focus();
    } else if (!e.shiftKey && document.activeElement === last) {
      e.preventDefault();
      first.focus();
    }
  }

  function dismissMove(dy) {
    if (dy <= 0) return;
    dragging = true;
    dragY = dy;
  }
  // Returns true when the release actually dismissed the sheet.
  //
  // A release neither keeps nor discards the gesture by distance alone: it does
  // what it was HEADING for. `dragY + projected(v)` is where the sheet would
  // be 160 ms later at the finger's speed, so a 40 px flick at 1.2 px/ms puts
  // the sheet 232 px down — past 22 % of it — while a slow 90 px drag does not
  // (plan §3, S1/S4). Under the threshold the sheet springs back from the
  // finger's own offset and speed, so it never jumps to 0 under the finger.
  function sheetHeight() {
    return document.querySelector(".player-host")?.clientHeight || window.innerHeight;
  }
  function dismissEnd() {
    if (!dragging) return false;
    const h = sheetHeight();
    const v = vDismiss.velocity(); // px/ms, positive down
    const go = dragY + projected(v) > h * DISMISS_FRACTION || v > DISMISS_V;
    if (go) {
      dragV = Math.max(0, v);
      dragging = false;
      close(); // slide out from the dragged position; the component unmounts
      return true;
    }
    // Continue from the finger: the spring owns the transform, no CSS transition.
    settling = true;
    cancelSettle?.();
    cancelSettle = settle({
      from: dragY,
      to: 0,
      velocity: v * 1000,
      response: 0.28,
      damping: 1,
      reduce: reduceMotion(),
      apply: (y) => (dragY = y),
      done: () => {
        settling = false;
        cancelSettle = null;
        dragging = false;
        dragY = 0;
      },
    });
    return false;
  }
  // A touch does NOT always end with `touchend`. Android cancels the whole
  // stream when its own navigation gesture wins (swipe up for home/recents),
  // when the notification shade is pulled, on an incoming call, and when the app
  // is sent to the background mid-gesture. Without handling that, the sheet
  // stayed exactly where the finger left it: translated down, `.dragging`
  // holding `transition: none`, and — because a later touch that lands on the
  // carousel or a slider disarms without ever ending the drag — nothing ever put
  // it back. You come back to the app and the player is stuck offset and
  // unresponsive. That is the "l'app est comme plantée" report.
  //
  // A cancel is never a decision: it snaps back, it never dismisses.
  function resetDrag() {
    stopSettle();
    dragArmed = false;
    dragAxis = null;
    dragging = false;
    dragY = 0;
    vDismiss.reset();
    vReveal.reset();
    if (revealing) {
      revealing = false;
      if (more) reveal = panelH();
      else closeMore();
    }
  }

  function onTouchStart(e) {
    if (e.touches.length !== 1 || showQueue) {
      dragArmed = false;
      return;
    }
    const t = e.target;
    if (t.closest(".scroller") || t.closest("input") || t.closest(".sheet") || t.closest(".under")) {
      dragArmed = false;
      return;
    }
    // A finger landing mid-settle takes the movement back from it.
    stopSettle();
    dragArmed = true;
    // …and takes Escape with it: while this finger is down, the key cancels the
    // sheet's drag instead of closing the player (lib/gesture.js).
    claimDrag(resetDrag);
    dragAxis = null;
    dragStartX = e.touches[0].clientX;
    // Measured from where the sheet actually is, so re-grabbing a settling
    // sheet continues instead of teleporting it to the new finger's origin.
    dragStartY = e.touches[0].clientY - dragY;
    vDismiss.reset();
    vReveal.reset();
    vDismiss.sample(dragY, eventTime(e));
  }
  function onTouchMove(e) {
    if (!dragArmed) return;
    const dx = e.touches[0].clientX - dragStartX;
    const dy = e.touches[0].clientY - dragStartY;
    if (dragAxis === null && (Math.abs(dx) > AXIS_LOCK || Math.abs(dy) > AXIS_LOCK))
      dragAxis = Math.abs(dy) > Math.abs(dx) ? "y" : "x";
    if (dragAxis === "y" && dy > 0) {
      // cancel the browser's native pull-to-refresh while we drag to dismiss
      if (e.cancelable) e.preventDefault();
      dismissMove(dy);
      vDismiss.sample(dragY, eventTime(e));
    } else if (dragAxis === "y" && dy < 0) {
      if (e.cancelable) e.preventDefault();
      revealMove(-dy);
      vReveal.sample(reveal, eventTime(e));
    }
  }
  function onTouchEnd() {
    if (!dragArmed) return;
    dragArmed = false;
    dragAxis = null;
    releaseDrag();
    dismissEnd();
    revealEnd();
  }
  function onTouchCancel() {
    releaseDrag();
    resetDrag();
  }

  function go(p) {
    // A queue-only remote control has no screens to go to.
    if (!CAN_BROWSE) return;
    close();
    push(p);
  }
  function seek(e) {
    const t = +e.target.value;
    player.setProgress(t, $player.duration);
    seekTo.set(t);
  }

  // -- cover carousel (native scroll-snap) ----------------------------------
  // [prev?, current, next?] keyed by the track's OCCURRENCE ORDINAL in the
  // whole queue. Neither half works alone: `trackKey` is not unique (a queue may
  // hold the same track twice) and the position is not stable (every slot shifts
  // by one on an advance). The ordinal is both, so the keyed each reuses each
  // cover's DOM node across an advance — no reload, no fade flash — while a
  // duplicate track still gets a distinct key. We then re-centre on the reused
  // node, which cancels the reorder -> seamless, glitch-free.
  const trackKeys = (i) => trackKey(q[i]);
  function slotKey(i) {
    const k = trackKeys(i);
    let n = 0;
    for (let j = 0; j < i; j++) if (trackKeys(j) === k) n++;
    return k + "#" + n;
  }
  // Built only when the queue or the index changes. `q` is re-assigned on
  // every progress tick (the player store re-emits four times a second, and
  // an object always reads as "changed" to a `$:`), and `slotKey` walks the
  // queue up to the index: 12 000 `trackKey` calls a tick at title 4 000 of
  // a 4 000-title queue, for the same three slots. The store replaces the
  // queue array on every edit (copy-on-write), so identity is a safe key.
  let slots = [];
  let slotsQ = null;
  let slotsIdx = null;
  $: if (q !== slotsQ || idx !== slotsIdx) {
    slotsQ = q;
    slotsIdx = idx;
    const s = [];
    if (idx >= 0) {
      for (const i of [idx - 1, idx, idx + 1]) {
        if (i >= 0 && i < q.length) s.push({ track: q[i], key: slotKey(i) });
      }
    }
    slots = s;
  }
  $: curSlot = idx > 0 ? 1 : 0; // index of the current cover within `slots`

  let scroller;
  let recentering = false;
  let settleTimer;
  let swipeAdvance = false; // the queue change came from a finger swipe
  const GAP = 14;

  function elCenterLeft(el) {
    return el.offsetLeft - (scroller.clientWidth - el.clientWidth) / 2;
  }

  // -- motion ----------------------------------------------------------------
  // Neither the browser's snap animation nor `behavior: "smooth"` lets us pick
  // an easing, and both start braking almost immediately: the cover shoots off,
  // then spends most of the travel crawling toward the target. However hard you
  // flick it, it feels like it's arriving late.
  //
  // So we drive scrollLeft ourselves with a curve that HOLDS the speed the
  // finger left it at and only decelerates over a short, fixed tail. Both parts
  // are dynamic: the duration comes from the release velocity, and the brake is
  // always the last ~BRAKE_MS of it — so a long glide holds speed for longer
  // rather than braking proportionally earlier.
  const BRAKE_MS = 110; // wall-clock length of the deceleration itself
  // The floor is deliberately low: it only exists so a few-pixel correction
  // still animates. Set any higher and it swallows the velocity term — a hard
  // flick and a lazy drag end up taking the same time, which is precisely the
  // "it slows down too early" feeling we're getting rid of.
  const MIN_MS = 130;
  const MAX_MS = 420; // even a lazy release can't dawdle
  const MIN_SPEED = 1.2; // px/ms floor, so a gentle release still feels brisk

  // Fraction of the distance covered at time `t` (0..1) by a run that holds a
  // constant speed for the first (1 - b) of its duration, then decelerates
  // uniformly to a stop over the last `b`. Position AND velocity are continuous
  // at the join (the constant phase runs at exactly the speed the brake starts
  // from), so there's no kink where the braking begins.
  function holdThenBrake(t, b) {
    if (b <= 0) return t;
    const v = 1 / (1 - b / 2); // constant-phase speed; total distance = 1
    if (t <= 1 - b) return v * t;
    const u = (t - (1 - b)) / b;
    return v * (1 - b) + v * b * (u - (u * u) / 2);
  }

  // Snapping is the fallback for input we don't handle (trackpad, wheel). It
  // must be off while WE own the scroll position, or the browser re-snaps every
  // frame we write and fights the animation.
  function setSnap(on) {
    if (scroller) scroller.style.scrollSnapType = on ? "" : "none";
  }

  let animId = null;
  function stopAnim() {
    if (animId !== null) {
      cancelAnimationFrame(animId);
      animId = null;
    }
  }
  // Glide scrollLeft to `to`. `speed` is the gesture's release velocity in
  // px/ms (0 when there's no gesture behind it, e.g. a button press).
  function glideTo(to, speed = 0, done = null) {
    if (!scroller) return;
    stopAnim();
    const from = scroller.scrollLeft;
    const dist = to - from;
    if (Math.abs(dist) < 1) {
      scroller.scrollLeft = to;
      setSnap(true);
      holdRecenter(80); // release the guard the caller may have raised
      done?.();
      return;
    }
    const ms = Math.min(
      MAX_MS,
      Math.max(MIN_MS, Math.abs(dist) / Math.max(speed, MIN_SPEED))
    );
    const b = Math.min(0.75, BRAKE_MS / ms);
    setSnap(false);
    holdRecenter(ms + 400); // safety net if a frame is dropped; cleared below
    const t0 = performance.now();
    const step = (now) => {
      const t = Math.min(1, (now - t0) / ms);
      scroller.scrollLeft = from + dist * holdThenBrake(t, b);
      if (t < 1) {
        animId = requestAnimationFrame(step);
        return;
      }
      animId = null;
      scroller.scrollLeft = to; // land exactly on the target
      done?.();
      // Restore snapping a frame later and keep the guard up a moment longer:
      // re-enabling the property can itself fire a scroll/scrollend that must
      // not be read as a fresh user settle.
      requestAnimationFrame(() => {
        setSnap(true);
        holdRecenter(80);
      });
    };
    animId = requestAnimationFrame(step);
  }

  // -- the drag --------------------------------------------------------------
  // `touch-action: none` on the scroller hands us the gesture outright. Left to
  // the browser, the fling is intercepted by native snapping with its own
  // easing — which is the very thing we're replacing.
  let covActive = false; // a gesture we accepted is in progress
  let covDragging = false; // committed to the horizontal carousel drag
  let covAxis = null; // null until the gesture commits: "x" | "y"
  let covStartX = 0;
  let covStartY = 0;
  let covStartScroll = 0;
  // Velocity is measured over a short TRAILING window, not as a running
  // average from the start of the gesture. The first sample of a swipe is
  // almost always a slow one — the finger planting and taking up the slack —
  // and an average seeded with it stays low for the rest of a short flick, so a
  // genuine flick was scored as a slow drag and didn't change track. Only the
  // last few milliseconds describe how fast the finger was actually leaving.
  const VEL_WINDOW_MS = 80;
  let covSamples = []; // [t, clientX]

  function onCoverStart(e) {
    if (!scroller || e.touches.length !== 1 || showQueue) {
      covActive = false; // a second finger, or the queue sheet is up: not ours
      return;
    }
    covActive = true;
    gestured = true; // a finger is on the carousel: settles may change track
    stopAnim();
    clearTimeout(settleTimer);
    setSnap(false);
    stopSettle();
    dragging = false;
    dragY = 0;
    vDismiss.reset();
    vReveal.reset();
    vDismiss.sample(dragY, eventTime(e));
    covDragging = false; // not yet — we don't know whose gesture this is
    covAxis = null;
    recentering = true; // our scroll writes must not look like a user settle
    clearTimeout(recenterTimer);
    recenterTimer = null;
    covStartX = e.touches[0].clientX;
    covStartY = e.touches[0].clientY;
    covStartScroll = scroller.scrollLeft;
    covSamples = [[performance.now(), covStartX]];
  }
  // px/ms over the trailing window; positive = content moving left, i.e. the
  // finger is heading left, i.e. the user is reaching for the NEXT cover.
  function releaseVelocity() {
    if (covSamples.length < 2) return 0;
    const [t0, x0] = covSamples[0];
    const [t1, x1] = covSamples[covSamples.length - 1];
    const dt = t1 - t0;
    return dt > 0 ? (x0 - x1) / dt : 0;
  }
  function onCoverMove(e) {
    if (!covActive || !scroller || e.touches.length !== 1) return;
    const x = e.touches[0].clientX;
    const y = e.touches[0].clientY;

    // The cover is the biggest, most inviting thing on the screen, so a gesture
    // that starts on it might mean either "next track" or "put this away".
    // Decide once, at AXIS_LOCK pixels, and stick to it: a gesture that keeps
    // changing its mind mid-drag is the thing that feels broken.
    //
    // `touch-action: none` means the browser hands us the whole gesture and
    // never scrolls the page itself, so forwarding the vertical case is just a
    // matter of driving the same two functions the sheet's own handler uses.
    if (covAxis === null) {
      const dx = x - covStartX;
      const dy = y - covStartY;
      if (Math.abs(dx) < AXIS_LOCK && Math.abs(dy) < AXIS_LOCK) return;
      covAxis = Math.abs(dy) > Math.abs(dx) ? "y" : "x";
      covDragging = covAxis === "x";
    }
    if (covAxis === "y") {
      const dy = y - covStartY;
      if (dy >= 0) {
        dismissMove(dy);
        vDismiss.sample(dragY, eventTime(e));
      } else {
        revealMove(-dy);
        vReveal.sample(reveal, eventTime(e));
      }
      return;
    }

    const now = performance.now();
    covSamples.push([now, x]);
    // Keep the window, but never fewer than two points — a very fast flick may
    // only produce a couple of moves in total.
    while (covSamples.length > 2 && now - covSamples[0][0] > VEL_WINDOW_MS)
      covSamples.shift();
    const max = Math.max(0, scroller.scrollWidth - scroller.clientWidth);
    let next = covStartScroll + (covStartX - x);
    // Rubber-band past the ends rather than stopping dead: it says "there's
    // nothing that way" without feeling broken.
    if (next < 0) next *= 0.35;
    else if (next > max) next = max + (next - max) * 0.35;
    scroller.scrollLeft = next;
  }
  // Put the carousel back on its current cover and hand the scroll position
  // back to the browser. Used whenever a gesture ends without being a
  // horizontal swipe — a tap, or a vertical drag that went to the sheet.
  function settleCover() {
    covDragging = false;
    const el = scroller?.children[curSlot];
    if (!el) {
      recentering = false;
      setSnap(true);
      return;
    }
    glideTo(elCenterLeft(el));
  }
  // Same story on the carousel, which DID listen for touchcancel — but routed it
  // to onCoverEnd, i.e. it let a cancelled gesture decide. Reaching for the home
  // gesture while half-way to the next cover could jump a track, and a cancelled
  // vertical drag past the threshold dismissed the player outright. A cancel
  // commits to nothing: put the strip back on the current cover and the sheet
  // back where it was.
  function onCoverCancel() {
    if (!covActive) {
      // Still clear a vertical drag the carousel may have started before the
      // gesture was taken away from us.
      if (dragging) resetDrag();
      return;
    }
    covActive = false;
    covAxis = null;
    resetDrag();
    settleCover();
  }
  function onCoverEnd() {
    if (!covActive) return;
    covActive = false;
    const axis = covAxis;
    covAxis = null;
    if (axis === "y") {
      // Dismissing unmounts the component, so don't touch the carousel then.
      if (revealing) {
        revealEnd();
        settleCover();
        return;
      }
      if (!dismissEnd()) settleCover();
      return;
    }
    if (!covDragging) {
      settleCover(); // a tap, or a gesture that never committed
      return;
    }
    covDragging = false;
    const slides = scroller?.children;
    if (!slides || !slides.length) {
      recentering = false;
      setSnap(true);
      return;
    }
    const el = slides[curSlot];
    const step = (el?.clientWidth || scroller.clientWidth) + GAP;
    const moved = el ? scroller.scrollLeft - elCenterLeft(el) : 0;
    const vel = releaseVelocity();
    // A flick decides by INTENT, not distance: past ~0.3 px/ms we follow the
    // direction the finger was going even if it barely travelled. A slow drag
    // has to cross a third of a cover to count. The two must agree in
    // direction — a flick BACK toward centre after over-dragging means "no".
    let target = curSlot;
    if (Math.abs(vel) > 0.3) target = curSlot + (vel > 0 ? 1 : -1);
    else if (Math.abs(moved) > step * 0.34) target = curSlot + (moved > 0 ? 1 : -1);
    target = Math.max(0, Math.min(slides.length - 1, target));
    const dest = slides[target];
    if (!dest) {
      recentering = false;
      setSnap(true);
      return;
    }
    glideTo(elCenterLeft(dest), Math.abs(vel), () => {
      if (target === curSlot) return;
      swipeAdvance = true;
      // The adjacent track unconditionally — NOT player.prev(), whose "restart
      // if past 3 s" semantics (right for the button) would replay the same
      // track while the carousel has already moved to the previous cover.
      player.jump(idx + (target - curSlot));
    });
  }
  // Hold the "this scroll is ours, not the user's" flag for `ms`. It MUST be a
  // single tracked timer: the three call sites each used to fire their own
  // untracked setTimeout, so two overlapping re-centres (tapping next twice
  // quickly) let the first one clear the flag while the second was still
  // animating. onSettled then ran mid-animation, measured a transient scroll
  // position and fired a bogus player.jump() — the carousel skipping a track on
  // its own.
  let recenterTimer = null;
  function holdRecenter(ms) {
    recentering = true;
    clearTimeout(recenterTimer);
    recenterTimer = setTimeout(() => {
      recenterTimer = null;
      recentering = false;
    }, ms);
  }
  function centerCurrent() {
    if (!scroller) return;
    const el = scroller.children[curSlot];
    if (!el) return;
    stopAnim();
    holdRecenter(60);
    scroller.scrollLeft = elCenterLeft(el);
    clearTimeout(settleTimer);
  }
  // Slide the new current in from the side (used for button / auto advance, so
  // they get the same motion as a swipe instead of teleporting) — through the
  // same glide, so every way the carousel moves shares one motion language.
  function slideToCurrent(dir) {
    if (!scroller) return;
    const el = scroller.children[curSlot];
    if (!el) return;
    const center = elCenterLeft(el);
    const step = el.clientWidth + GAP;
    stopAnim();
    setSnap(false);
    holdRecenter(600);
    scroller.scrollLeft = center - step * dir; // start off-centre
    clearTimeout(settleTimer);
    requestAnimationFrame(() => glideTo(center));
  }
  // `scrollend` fires exactly when the scroll settles — INCLUDING the browser's
  // own snap animation — which is precisely when a swipe should commit. The old
  // 110 ms guess after the last scroll event fired while the snap was still
  // animating, so it measured a position that wasn't final yet and then had to
  // correct itself: that double-take is what made the swipe feel unsettled.
  // Fall back to the timer where the event isn't supported (Safari < 18.2).
  const HAS_SCROLLEND = typeof window !== "undefined" && "onscrollend" in window;
  function onScroll() {
    if (recentering || covDragging || HAS_SCROLLEND) return;
    clearTimeout(settleTimer);
    settleTimer = setTimeout(onSettled, 110);
  }
  function onScrollEnd() {
    if (recentering || covDragging) return;
    clearTimeout(settleTimer);
    settleTimer = null;
    onSettled();
  }
  // True only between a finger landing on the carousel and the settle that
  // follows it. Everything below keys off this.
  let gestured = false;

  function onSettled() {
    if (recentering || covDragging || !scroller) return;
    // A settle the USER did not cause must never change track. Coming back to
    // the foreground makes the WebView re-lay-out the page, which moves this
    // scroll-snap strip on its own; without this guard that landed here 25 ms
    // after `visibilitychange -> visible`, was read as "settled on the previous
    // cover", and quietly jumped playback a track backwards — the long-standing
    // "returning to the app goes back to the track I started".
    if (!gestured) {
      centerCurrent();
      return;
    }
    gestured = false;
    const center = scroller.scrollLeft + scroller.clientWidth / 2;
    const slides = scroller.children;
    let nearest = curSlot,
      best = Infinity;
    for (let i = 0; i < slides.length; i++) {
      const c = slides[i].offsetLeft + slides[i].clientWidth / 2;
      const d = Math.abs(c - center);
      if (d < best) {
        best = d;
        nearest = i;
      }
    }
    if (nearest < curSlot && prevT) {
      captureAnchor();
      swipeAdvance = true;
      // Go to the adjacent track unconditionally — NOT player.prev(), whose
      // "restart current if >3s" semantics (right for the button) would replay
      // the same track while the carousel has already moved to the prev cover.
      player.jump(idx - 1);
    } else if (nearest > curSlot && nextT) {
      captureAnchor();
      swipeAdvance = true;
      player.jump(idx + 1);
    } else {
      // stayed on the current cover — proximity may leave it a little off, so
      // ease it back to centre (smoothly, no jerk) only if it actually drifted.
      const el = scroller.children[curSlot];
      if (el) {
        const want = elCenterLeft(el);
        if (Math.abs(scroller.scrollLeft - want) > 6) glideTo(want);
      }
    }
  }

  // React to a track change: a swipe is already in place (seamless re-centre);
  // a button press or auto-advance slides the new cover in.
  let lastId = null;
  let prevIdx = -1;
  // Re-run on a change to the current track OR its index. Toggling shuffle
  // reorders the queue and moves the current track to index 0 WITHOUT changing
  // its id — keying on the id alone (the old code) left the carousel aligned to
  // the OLD slot, and the stale scroll position then made onSettled fire a bogus
  // swipe-advance (the "enabling shuffle skips to the next song" bug). Handling
  // the reindex re-centres instead.
  $: if (scroller && idx >= 0 && $current) recenter(trackKey($current), idx);
  // The node a commit is anchored to, captured BEFORE the store change so its
  // own move can be applied to the scroll offset once the strip has reordered.
  let pendingAnchor = null;
  function captureAnchor() {
    const node = scroller ? scroller.children[curSlot] : null;
    pendingAnchor = node ? { node, before: node.offsetLeft } : null;
  }
  async function recenter(id, index) {
    const idChanged = id !== lastId;
    const idxChanged = index !== prevIdx;
    if (!idChanged && !idxChanged) return;
    const first = lastId === null;
    const dir = index >= prevIdx ? 1 : -1;
    lastId = id;
    prevIdx = index;
    const wasSwipe = swipeAdvance;
    swipeAdvance = false;
    // A swipe already had the strip where the finger left it: after the reorder
    // we must move the scroll by exactly the distance the SAME node moved, so
    // the pixels under the finger do not change. Never assign a recomputed
    // centre here — that is the whole-cover jump this fixes.
    const anchor = wasSwipe ? pendingAnchor : null;
    pendingAnchor = null;
    const node = anchor ? anchor.node : wasSwipe && scroller ? scroller.children[curSlot] : null;
    const before = anchor ? anchor.before : node ? node.offsetLeft : 0;
    await tick();
    if (node && scroller && scroller.contains(node)) {
      stopAnim();
      holdRecenter(60);
      scroller.scrollLeft += node.offsetLeft - before;
    } else if (first || wasSwipe || !idChanged) {
      // Nothing to anchor to (first paint, a reindex): snap to centre.
      centerCurrent();
    } else {
      // A real track change (button / auto-advance) slides the new cover in.
      slideToCurrent(dir);
    }
  }
  onDestroy(() => {
    stopAnim();
    clearTimeout(settleTimer);
    clearTimeout(recenterTimer);
    bg.destroy();
  });
</script>

<!-- The touch handlers implement swipe-down-to-dismiss on the whole sheet — a
     purely gestural affordance (the close button is the accessible path).
     The sheet's own `screen` transition lives on ImmersivePlayer's host (a
     local transition plays from the block it sits in, which a component root
     is not): this component only reports the finger's offset (`dragY`) and the
     fact that a finger owns it (`dragging`), both bound by the parent. -->
<!-- svelte-ignore a11y_no_static_element_interactions -->
<div
  class="m"
  on:touchstart|passive={onTouchStart}
  on:touchmove={onTouchMove}
  on:touchend={onTouchEnd}
  on:touchcancel={onTouchCancel}
>
  {#if !$ecoMode}
    {#each $bg as layer (layer.id)}
      <div
        class="bg"
        style={`background-image:${cssUrl(layer.src)}; --bg-bright:${layer.bright ?? 1}`}
      ></div>
    {/each}
  {/if}
  <div class="scrim"></div>

  {#if fullBleed && staged}
    <div class="viz-full" aria-hidden="true" in:fadeIn>
      <Visualizer
        mode={vmode}
        quality={$vizQuality}
        palette={$vizPalette}
        intensity={$vizIntensity}
        fps={$vizFps}
        layout="full"
        active={$immersiveShown}
        paused={!$playing}
        scopeOrientation={$vizScopeOrientation}
        scopeColour={$vizScopeColour}
        world={$vizWorld}
        flash={$flashLevel}
        occluder={scroller}
        occluderShape="square"
      />
    </div>
  {/if}

  <header>
    {#if CAN_BROWSE}
      <button class="ic" on:click={close} aria-label="Réduire"><Icon name="chevronDown" size={26} /></button>
    {:else}
      <!-- A queue-only remote control has nothing behind this view. -->
      <span class="ic" aria-hidden="true"></span>
    {/if}
    <span class="ctx">
      <span class="ctx-k">{$player.context?.kind === "flow" ? "Flow" : "En lecture"}</span>
      {#if podcast}
        {#if moreAvailable}
          <button
            class="ctx-s ctx-b"
            aria-label={ctxLine + ". Ouvrir À propos de l'épisode"}
            title="Ouvrir À propos de l'épisode"
            aria-haspopup="dialog"
            on:click={openMore}
          >{ctxLine}</button>
        {:else}
          <span class="ctx-s">Podcast</span>
        {/if}
      {:else if styleLabel}
        <span class="ctx-s">{styleLabel}{#if $readout.bpm} · {$readout.bpm} BPM{/if}</span>
      {/if}
    </span>
    <span class="hdr-r">
      {#if $current?.podcast && CAN_KEEP}<SpeedButton align="right" placement="down" />{/if}
      {#if !REMOTE}<SleepButton size={21} align="right" placement="down" />{/if}
      {#if CAN_KEEP}
        <!-- Sillon §7: the quality is one clickable mono badge, and the header
             is where the full-screen player says how it streams. Its box is 44
             even though the badge keeps its small outline (§10). -->
        <span class="hdr-q"><QualityMenu align="right" placement="down" /></span>
      {/if}
      {#if CAN_BROWSE}
        <button class="ic" on:click={trackMenu} aria-label="Plus d'options"><Icon name="more" size={22} /></button>
      {/if}
    </span>
  </header>

  <div class="body">
    <div class="mid" class:strip={stripViz}>
      <div class="cur-lyric" aria-hidden="true">
        {#if $currentLyricLine && !$ecoMode}
          {#key $currentLyricLine}
            <span in:swap>{$currentLyricLine}</span>
          {/key}
        {/if}
      </div>

      <div class="stagebox">
      <div
        class="scroller"
        bind:this={scroller}
        on:scroll|passive={onScroll}
        on:scrollend={onScrollEnd}
        on:touchstart|passive={onCoverStart}
        on:touchmove|passive={onCoverMove}
        on:touchend={onCoverEnd}
        on:touchcancel={onCoverCancel}
      >
        {#each slots as s (s.key)}
          <div class="slide"><Cover src={hiResCover(s.track.album?.cover, 1000)} alt={s.track.title} kind={s.track.podcast ? "podcast" : "album"} fallbackId={trackRef(s.track)} eager /></div>
        {/each}
      </div>
      </div>

      <div class="info">
        <!-- P7: keyed on the track's STRING key (never `$current`, which
             re-emits on every progress tick), intro only (M7: the old block
             goes at once, the new one fades in where it stands). -->
        {#key trackKey($current)}
          <div class="txt" in:swap>
            <button class="t" on:click={() => trackEntityRef($current, "album", $current.album) && go("/album/" + trackEntityRef($current, "album", $current.album))} data-hold on:contextmenu={titleInfo}>{$current.title}</button>
            <span class="a" class:status={$playbackLabel}>{#if $playbackLabel}{$playbackLabel}{:else}<ArtistLine track={$current} navigate={go} />{/if}</span>
          </div>
        {/key}
        {#if CAN_KEEP}
          <!-- The heart is the only action beside the title: "je n'aime pas" and
               the genre tag are one tap away in the ⋯ menu, and the room the
               thumb needs is the title's. -->
          <button class="fav" class:on={fav} on:click={() => toggleFavorite($current)} aria-label="Favori" aria-pressed={fav}>
            <Icon name={fav ? "heartFilled" : "heart"} size={24} />
          </button>
        {/if}
      </div>

      <div class="seek">
        <span class="time">{fmtDuration($player.currentTime)}</span>
        <div class="rail">
          <input type="range" min="0" max={$player.duration || 0} value={$player.currentTime} on:input={seek} aria-label="Progression" style={`--p:${progress}%; --b:${bufferedPct}%`} />
          {#if podcast}
            <ChapterTicks chapters={chapterList} duration={$player.duration} thumb={15} />
          {/if}
        </div>
        <span class="time"><TimeEnd /></span>
      </div>

      <div class="controls">
        <button class="sm" class:on={$player.shuffle} aria-pressed={$player.shuffle} class:gone={!CAN_BROWSE} disabled={!CAN_BROWSE} on:click={() => player.toggleShuffle()} aria-label="Aléatoire"><Icon name="shuffle" size={22} /></button>
        <button on:click={() => player.prev()} aria-label="Précédent"><Icon name="prev" size={30} /></button>
        <button class="pp" class:busy={$playbackBusy} data-motion={$playbackBusy ? "status" : undefined} on:click={() => player.toggle()} aria-label={$playing ? "Pause" : "Lecture"}><Icon name={$playing ? "pause" : "play"} size={28} /></button>
        <button on:click={() => player.skipNext()} aria-label="Suivant"><Icon name="next" size={30} /></button>
        <button class="sm" class:on={$player.repeat !== "off"} aria-pressed={$player.repeat !== "off"} class:gone={!CAN_BROWSE} disabled={!CAN_BROWSE} on:click={() => player.cycleRepeat()} aria-label="Répéter"><Icon name={repeatIcon} size={22} /></button>
      </div>

      {#if CAN_KEEP && $flowLive}<div class="flow-steer"><FlowControls /></div>{/if}

      {#if stripViz}
        <div class="viz">
          {#if staged}<Visualizer
            mode="bars"
            quality={$vizQuality}
            palette={$vizPalette}
            intensity={$vizIntensity}
            fps={$vizFps}
            layout="strip"
            active={$immersiveShown}
            paused={!$playing}
          />{/if}
        </div>
      {/if}
    </div>

    <!-- Sillon §9: one thumb row under the transport — adding it to a playlist,
         the devices, the lyrics, and what is left of the queue. Everything rarer
         (share, download, credits, artist…) lives in the ⋯ menu. -->
    <div class="footer">
      {#if CAN_KEEP}
        <button class="fb" on:click={() => openPlaylistPicker($current)} aria-label="Ajouter à une playlist" title="Ajouter à une playlist">
          <Icon name="plus" size={22} />
        </button>
      {/if}
      {#if !REMOTE}
        <PartyButton size={21} />
        <RemoteButton size={21} />
      {/if}
      {#if !podcast}
        <button class="fb" on:click={openLyrics} aria-label="Paroles" title="Paroles">
          <Icon name="music" size={21} />
          <span class="fl">Paroles</span>
        </button>
      {/if}
      <!-- The name is exactly "File d'attente": it is the queue's own door (the
           benches click it by that label), the count is what the eye reads. -->
      <button class="fb file" on:click={openQueue} aria-label="File d'attente" title={`File d'attente · ${upcoming} titre${upcoming > 1 ? "s" : ""}`}>
        <span class="fl">File ·</span>
        <span class="n mono">{upcoming}</span>
      </button>
    </div>
    {#if moreAvailable}
      <button class="peek" on:click={openMore} aria-label={podcast ? "À propos de l'épisode" : "À propos du titre"}>
        <Icon name="chevronUp" size={16} /> À propos
      </button>
    {/if}
  </div>

  {#if panelShown}
    <div
      class="under"
      class:revealing
      class:settling
      bind:this={panelEl}
      style={`transform:translateY(${panelH() - reveal}px)`}
      role="dialog"
      aria-modal="true"
      aria-label={podcast ? "À propos de l'épisode" : "Crédits, artiste et titres similaires"}
      aria-hidden={!more}
      inert={!more}
      on:touchstart={panelStart}
      on:touchmove|nonpassive={panelMove}
      on:touchend={panelEnd}
      on:touchcancel={panelCancel}
      on:keydown={onPanelKey}
      on:click|capture={(e) => {
        if (swallowClick) {
          e.preventDefault();
          e.stopPropagation();
        }
      }}
    >
      <div class="under-h">
        <span class="grab" aria-hidden="true"></span>
        {#if podcast}
          <div class="under-t about-h">
            <div class="lyrics-meta">
              <span class="lyrics-k">À propos</span>
              <span class="lyrics-t">{$current.title}</span>
              <span class="lyrics-a">{$current.album?.title || $current.artist?.name || ""}</span>
            </div>
            <button class="ic" bind:this={closeBtn} on:click={closeMore} aria-label="Fermer"><Icon name="chevronDown" size={22} /></button>
          </div>
        {:else}
          <div class="under-t">
            <span>À propos de ce titre</span>
            <!-- What it is, then pass it on: the share sheet from the facts. -->
            {#if CAN_KEEP}
              <button class="ic share" on:click={() => openShare($current)} aria-label="Partager ce titre"><Icon name="share" size={20} /></button>
            {/if}
            <button class="ic" bind:this={closeBtn} on:click={closeMore} aria-label="Fermer"><Icon name="chevronDown" size={22} /></button>
          </div>
        {/if}
      </div>
      <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
      <div class="under-b" bind:this={panelBody} tabindex={podcast ? "0" : undefined}>
        <NowPlayingMore
          track={$current}
          position={$player.currentTime}
          seg={panelSeg}
          initialPosition={panelPosition}
          segToken={panelToken}
        />
      </div>
    </div>
  {/if}

  {#if showQueue}
    <div class="sheet on-photo" transition:sheet role="dialog" aria-modal="true" aria-label="File d'attente">
      <div class="sheet-h">
        <span>File d'attente</span>
        <button class="ic" on:click={() => (showQueue = false)} aria-label="Fermer la file d'attente"><Icon name="chevronDown" size={22} /></button>
      </div>
      <QueueHead items={q} {idx} list={queueVL} />
      <div class="queue">
        <QueueList items={q} {idx} bind:this={queueVL} onPick={() => (showQueue = false)} />
        <FlowUpNext />
      </div>
    </div>
  {/if}

  {#if showLyrics}
    <!-- A real view, not a drawer behind a gesture: its own header names the
         track and the artist, the close is a 44 px button, and the only
         scroller is the lyrics list inside it. -->
    <div class="sheet on-photo lyrics-view" transition:sheet role="dialog" aria-modal="true" aria-label="Paroles">
      <div class="sheet-h lyrics-h">
        <div class="lyrics-meta">
          <span class="lyrics-k">Paroles</span>
          <span class="lyrics-t">{$current.title}</span>
          <span class="lyrics-a"><ArtistLine track={$current} navigate={go} /></span>
        </div>
        <button class="ic" on:click={() => (showLyrics = false)} aria-label="Fermer les paroles"><Icon name="chevronDown" size={22} /></button>
      </div>
      <div class="lyrics-sheet">
        <Lyrics />
      </div>
    </div>
  {/if}
</div>

<style>
  /* A control this remote-control link does not lend: gone, its place kept so
     the transport stays centred. */
  .gone {
    visibility: hidden;
  }
  .m {
    /* INSIDE ImmersivePlayer's fixed `.player-host`, which owns the transition
       (P1): this box just fills it, exactly as it filled the viewport before. */
    position: absolute;
    inset: 0;
    color: var(--tx);
    display: flex;
    flex-direction: column;
    overflow: hidden;
    /* Not merely hidden: the blurred sleeve is 1.3 times the screen, and a box
       that hides its overflow can still be scrolled by code — the whole player
       slid 60 px aside with the queue open. */
    overflow: clip;
    /* opaque base: the page behind never shows through, and it follows the
       theme — Papier's player reads as paper, not as a dark screen with ink
       text on it. */
    background: var(--bg);
  }
  .bg {
    position: absolute;
    inset: 0;
    background-size: cover;
    background-position: center;
    /* The sleeve's own LEVEL, normalised (`lib/color.js#levelFactor`): a white
       cover is pulled down, a black one lifted, so the backdrop behind the
       glass sits in a band instead of washing out or going black. */
    filter: blur(60px) saturate(1.25) brightness(var(--bg-bright, 1));
    transform: scale(1.3);
    animation: bg-in 600ms cubic-bezier(0.4, 0, 0.2, 1) both;
  }
  @keyframes bg-in {
    from {
      opacity: 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bg {
      animation: none;
    }
    /* M14: no displacement. The finger's own drag is not motion we add, but
       the panel's glide is — it lands at once. (`screen` is ImmersivePlayer's,
       and motion.js already makes it instant on a phone.) */
    .under {
      transition: none;
    }
  }
  .scrim {
    position: absolute;
    inset: 0;
    background: linear-gradient(
      180deg,
      color-mix(in srgb, var(--bg) 68%, transparent) 0%,
      color-mix(in srgb, var(--bg) 92%, transparent) 100%
    );
  }
  header,
  .body {
    position: relative;
    z-index: 1;
  }
  header {
    display: flex;
    align-items: center;
    gap: 4px;
    /* Sillon §9: the notch/status bar is the header's own — the full-screen
       player is a screen, not a page. G1's --safe-top when it lands, the
       platform's inset otherwise. */
    padding: calc(var(--safe-top, env(safe-area-inset-top, 0px)) + 4px) 8px 4px;
    flex: none;
    /* Above the body: the quality badge and the sleep chip open a list that
       hangs DOWN over it, and a body painted later would cover it. */
    z-index: 2;
  }
  .ctx {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 1px;
    padding: 0 4px;
    font-family: var(--font-mono);
    line-height: 1.25;
  }
  .ctx-k {
    font-size: 11px;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
  }
  .ctx-s {
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-size: 11px;
    font-weight: 500;
    letter-spacing: 0.04em;
    color: var(--tx);
  }
  .ctx-b {
    display: block;
    width: 100%;
    min-height: 44px;
    line-height: 44px;
    max-width: 100%;
    padding: 0 4px;
    border-radius: 8px;
    min-width: 0;
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 500;
    text-align: center;
  }
  .ctx-b:hover {
    background: var(--s2);
  }
  .ctx-b:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: -2px;
  }
  .ic {
    color: var(--tx);
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    border-radius: 50%;
    flex: none;
  }
  .ic:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .ic:active {
    background: var(--s2);
  }
  .hdr-r {
    display: flex;
    align-items: center;
    gap: 0;
    flex: none;
  }
  /* The speed chip and the sleep moon keep their designed shape; the TARGET is
     44 whatever the glyph (§10). */
  .hdr-r :global(.sp .trigger),
  .hdr-r :global(.sl .trigger) {
    min-height: 44px;
    min-width: 44px;
  }
  /* The quality badge keeps its 26 px mono outline; this grows its hit area to
     44 without drawing a bigger badge. */
  .hdr-q {
    display: grid;
    place-items: center;
    min-width: 44px;
    min-height: 44px;
    flex: none;
  }
  .hdr-q :global(.trigger) {
    position: relative;
  }
  .hdr-q :global(.trigger)::after {
    content: "";
    position: absolute;
    /* Vertically only: the badge is already 66 px wide, and growing it
       sideways would steal the sleep chip's taps. */
    inset: -9px 0;
    border-radius: 12px;
  }

  .body {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-height: 0;
    /* G1's --safe-bottom when it lands; the platform's inset otherwise. */
    padding-bottom: calc(var(--safe-bottom, env(safe-area-inset-bottom, 0px)) + 2px);
  }
  /* Everything above the thumb row: the stack the person reads and reaches
     for, centred in whatever the footer leaves. The cover shrinks here rather
     than pushing the transport off a 360x640 screen. */
  .mid {
    flex: 1;
    min-height: 0;
    display: flex;
    flex-direction: column;
    justify-content: center;
  }

  /* Current synced lyric line, above the cover carousel (up to 3 lines).
     The box is ALWAYS three lines tall, empty or not: a line that appears,
     disappears or wraps to a second or third row changes nothing around it.
     It used to be `display: none` without a line and to grow with its text,
     so the cover and the transport jumped at every lyric line (measured at
     412x915: the carousel's top 133.6 px with a one-row line, 118.1 px with
     none, 161.8 px with a three-row one — 43.8 px of jump; the transport the
     same, and 42.4 px at 360x640. Both 0 after this rule, CLS 0.0643 -> 0). The
     swap of `in:swap` is opacity and transform only, never height. */
  .cur-lyric {
    margin: 0 22px 2px;
    height: calc(3 * 1.3 * 1.02rem);
    overflow: hidden;
    /* grid stack: crossfading lines share one cell, centred in the fixed box
       instead of growing it */
    display: grid;
    justify-items: center;
    align-items: center;
  }
  .cur-lyric span {
    grid-area: 1 / 1;
    text-align: center;
    font-family: var(--font-display);
    font-size: 1.02rem;
    line-height: 1.3;
    font-weight: 700;
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 3;
    overflow: hidden;
    color: var(--ac-text);
  }

  /* The carousel's box: a square sleeve up to 78 % of the width or 42 % of the
     height, whichever is smaller — the thumb's centre — and it GIVES that
     height back when the screen has less (a 360x640 phone, the Flow's steering
     row, the lyric line), the covers shrinking with it instead of being cut. */
  .stagebox {
    height: calc(min(78vw, 42vh) + 20px);
    height: calc(min(78vw, 42dvh) + 20px);
    flex: 0 1 auto;
    min-height: 96px;
    container-type: size;
  }

  /* native scroll-snap cover carousel */
  .scroller {
    height: 100%;
    box-sizing: border-box;
    /* Sized off the box above (container units) so the slide width and the
       side padding share one base and total exactly 100 (see the padding
       below); the slide is also never taller than the box. */
    --slide-w: min(78cqw, 100cqh - 20px);
    --slide-pad: calc((100cqw - var(--slide-w)) / 2);
    display: flex;
    gap: 14px;
    overflow-x: auto;
    /* MANDATORY, not proximity. With proximity the browser often doesn't snap
       at all: the fling just stops wherever momentum ran out, and our own timer
       then had to notice and animate the cover back into place — a visible
       second movement after the finger had left, which is what made the swipe
       feel loose. Mandatory hands the settle to the browser's native snap
       animation, so the cover lands where the finger aimed, in one motion.
       `scroll-snap-stop: always` on the slides keeps a hard fling to one track
       at a time instead of shooting past to the far edge. */
    scroll-snap-type: x mandatory;
    scrollbar-width: none;
    -webkit-overflow-scrolling: touch;
    /* The side padding MUST be exactly what's left over once a slide is
       centred, or the first and last covers can never reach the middle: the
       scroll simply clamps short of them. It did — `flex-basis: 85%` resolves
       against the scroller's CONTENT box while `padding: 7.5%` resolves against
       its containing block, so the two never added up to a full width. Both are
       in the box's units here so they're guaranteed to: w + 2·(100 − w)/2. */
    padding: 10px var(--slide-pad);
    overscroll-behavior-x: contain;
    /* The gesture is ours (see onCoverStart): the browser must not scroll,
       fling or snap this element on touch, because its fling easing is exactly
       what we're replacing. Snapping stays declared above as the fallback for
       input we don't handle — a trackpad, a wheel — and is switched off
       inline while we're driving. The sheet's swipe-down-to-dismiss already
       ignores gestures that begin on the carousel, so nothing is given up. */
    touch-action: none;
  }
  .scroller::-webkit-scrollbar {
    display: none;
  }
  .slide {
    flex: 0 0 var(--slide-w);
    align-self: center;
    scroll-snap-align: center;
    scroll-snap-stop: always;
    aspect-ratio: 1 / 1;
  }
  .slide :global(.cover) {
    box-shadow: 0 22px 55px color-mix(in srgb, var(--bg) 65%, transparent);
  }

  .info {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 10px 18px 0 24px; /* the seek bar and the strip start at 24 */
  }
  .txt {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .t {
    padding: 0;
    font-family: var(--font-display);
    font-size: 1.875rem;
    font-weight: 800;
    letter-spacing: -0.03em;
    line-height: 1.12;
    text-align: left;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  /* `display: block` is load-bearing: this wraps one button per credited
     artist, and ellipsis doesn't apply to an inline. */
  .a {
    display: block;
    font-size: 0.9375rem;
    text-align: left;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .fav {
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    border-radius: 50%;
    color: var(--dim);
    flex: none;
  }
  .fav:hover {
    color: var(--tx);
  }
  .fav.on {
    color: var(--hrt);
  }

  /* A 44 px grip on a 6 px rail: the finger gets the target, the eye the line. */
  .seek {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 0 18px;
  }
  .rail {
    position: relative;
    display: flex;
    align-items: center;
    flex: 1;
    min-width: 0;
  }
  .time {
    font-family: var(--font-mono);
    font-size: 11px;
    color: var(--dim);
    width: 40px;
    text-align: center;
    font-variant-numeric: tabular-nums;
    flex: none;
  }
  .seek input[type="range"] {
    -webkit-appearance: none;
    appearance: none;
    height: 44px;
    flex: 1;
    min-width: 0;
    background: transparent;
    cursor: pointer;
  }
  .seek input[type="range"]:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
    border-radius: 999px;
  }
  /* Played (accent), buffered (a lighter ink), rest (the line token) — the same
     three bands as before, drawn on the rail itself. */
  .seek input[type="range"]::-webkit-slider-runnable-track {
    height: 6px;
    border-radius: 999px;
    background: linear-gradient(
      90deg,
      var(--ac-mark) var(--p, 0%),
      color-mix(in srgb, var(--tx) 42%, transparent) var(--p, 0%),
      color-mix(in srgb, var(--tx) 42%, transparent) var(--b, 0%),
      var(--ln) var(--b, 0%)
    );
  }
  .seek input[type="range"]::-webkit-slider-thumb {
    -webkit-appearance: none;
    width: 15px;
    height: 15px;
    margin-top: -4.5px;
    border-radius: 50%;
    background: var(--tx);
  }
  .seek input[type="range"]::-moz-range-track {
    height: 6px;
    border-radius: 999px;
    background: linear-gradient(
      90deg,
      var(--ac-mark) var(--p, 0%),
      color-mix(in srgb, var(--tx) 42%, transparent) var(--p, 0%),
      color-mix(in srgb, var(--tx) 42%, transparent) var(--b, 0%),
      var(--ln) var(--b, 0%)
    );
  }
  .seek input[type="range"]::-moz-range-thumb {
    width: 15px;
    height: 15px;
    border: 0;
    border-radius: 50%;
    background: var(--tx);
  }

  .flow-steer {
    padding: 4px 16px 0;
  }
  .controls {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: clamp(8px, 5vw, 26px);
    padding: 4px 0 0;
  }
  .controls button {
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    min-width: 44px;
    min-height: 44px;
    border-radius: 50%;
    color: var(--tx);
    flex: none;
  }
  .controls button:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .controls button:not(.pp):active {
    background: color-mix(in srgb, var(--tx) 12%, transparent);
  }
  .controls .pp:active {
    transform: scale(0.96);
  }
  .controls .sm {
    color: var(--dim);
  }
  .controls .sm.on {
    color: var(--ac-text);
  }
  .controls .pp {
    width: 68px;
    height: 68px;
    border-radius: 50%;
    background: var(--btn);
    color: var(--onbtn);
    display: grid;
    place-items: center;
    position: relative;
  }
  .controls .pp.busy::after {
    content: "";
    position: absolute;
    inset: -5px;
    border-radius: 50%;
    border: 2px solid transparent;
    border-top-color: var(--tx);
    animation: pp-spin 0.8s linear infinite;
  }
  @keyframes pp-spin {
    to {
      transform: rotate(360deg);
    }
  }
  .a.status {
    color: var(--ac-text) !important;
  }

  .viz {
    position: relative;
    height: 40px;
    flex: none;
    margin: 0 22px;
    /* NO opacity and NO filter: the strip's flat colour must be EXACTLY
       `--ac-text`, and a veil here would composite it with the sleeve behind
       (measured `#a9cd33` for `#d2ff3c` on Encre at 0.9). */
  }
  /* The bars live in the space between the transport and the thumb row, not
     against the controls: the auto margins centre the fixed 40 px band in the
     leftover height, and the thumb row stays on the bottom edge. */
  .mid.strip > .stagebox,
  .mid.strip .viz {
    margin-top: auto;
  }
  .mid.strip .viz {
    margin-bottom: auto;
  }
  /* Sits above the blurred cover and its scrim, below the controls: the
     backdrop becomes the animation instead of competing with it. */
  .viz-full {
    position: absolute;
    inset: 0;
    pointer-events: none;
  }
  /* The thumb row: a control is 44 px under a finger, and on a 360 px phone
     seven of them is the budget — the spacing gives way, never the target. */
  /* The thumb row (§9): adding it to a playlist, the devices, the lyrics and
     what is left of the queue. Five targets of 44 on a 360 px phone — the
     spacing gives way, never the target. The quality badge is in the header. */
  .footer {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: clamp(2px, 1.5vw, 10px);
    padding: 2px clamp(10px, 3vw, 18px) 0;
    min-height: 48px;
  }
  /* The devices' and the app's own buttons keep their designed shape at
    36 px; the TARGET is 44 whatever the glyph (§10). */
  .footer :global(button) {
    min-width: 44px;
    min-height: 44px;
  }
  .footer :global(.pb),
  .footer :global(.rb) {
    justify-content: center;
  }
  .fb {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    min-width: 44px;
    height: 44px;
    padding: 0 8px;
    border-radius: 12px;
    color: var(--dim);
    flex: none;
    /* A pane of glass on the frosted sleeve (tier 1's fill, no blur of its
       own): the specular hairline on its top edge is what makes a 44 px door
       read as a control over a photograph instead of a floating glyph. 34 %
       keeps `--dim` legible over the darkest and the brightest scrim. The ring
       is an INSET shadow, not a border: a border would widen the five targets
       the thumb row has to fit on a 360 px phone. */
    background-color: color-mix(in srgb, var(--s1) 34%, transparent);
    background-image: var(--glass-beam-x);
    background-size: 100% 1px;
    background-position: top left;
    background-repeat: no-repeat;
    box-shadow:
      inset 0 0 0 1px color-mix(in srgb, var(--tx) 8%, transparent),
      inset 0 -1px 0 color-mix(in srgb, var(--glass-lo) 60%, transparent);
  }
  .fb:hover {
    color: var(--tx);
    background-color: var(--glass-hover);
  }
  .fb:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .fb:active {
    color: var(--tx);
    background-color: color-mix(in srgb, var(--tx) 14%, transparent);
  }
  .fb.file {
    font-size: 13px;
    font-weight: 700;
    color: var(--tx);
    padding: 0 10px;
  }
  /* Both labelled doors of the thumb row (Paroles, File) speak at the same
     size: a 44 px target with the word inside it. */
  .fb .fl {
    font-size: 13px;
    font-weight: 700;
  }
  .fb.file .n {
    font-family: var(--font-mono);
    font-size: 11px;
    color: var(--dim);
    min-width: 16px;
    text-align: right;
    font-variant-numeric: tabular-nums;
  }

  /* queue bottom sheet — the glass ladder's tier 3 (a sheet over the player) */
  .sheet {
    position: absolute;
    inset: 0;
    z-index: 3;
    /* `on-photo` (app.css): the THICK step, because this panel is full-bleed
       over the SLEEVE (a photograph) and not over the page's own 86–91 %
       scrim. Measured over a white-ish cover: at 88 % the À propos panel's
       11 px `--dim` labels read 4.43:1, below the 4.5 the app holds; the
       thick step keeps 93 % and is lit from inside, so they stay above 4.8:1
       and the sleeve still shows through the frost. No outer shadow: a
       full-bleed panel has nothing to cast onto. */
    box-shadow: none;
    backdrop-filter: var(--glass-filter-3);
    display: flex;
    flex-direction: column;
    --qh-x: 10px;
  }
  .sheet-h {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: calc(var(--safe-top, env(safe-area-inset-top, 0px)) + 6px) 10px 8px 18px;
    font-family: var(--font-display);
    font-size: 1.15rem;
    font-weight: 700;
    color: var(--tx);
    border-bottom: 1px solid var(--glass-border);
  }
  .queue {
    margin: 0;
    padding: 0 10px calc(24px + var(--safe-bottom, env(safe-area-inset-bottom, 0px)));
    overflow-y: auto;
    flex: 1;
    min-height: 0;
    /* A hover is a step of the same material, not a solid block on the glass
       (QueueList says this itself: --ql-hover is the row under the pointer). */
    --ql-hover: var(--glass-hover);
    --ql-ghost: var(--glass-bg-2);
    color: var(--tx);
  }
  .lyrics-sheet {
    flex: 1;
    min-height: 0;
    /* One scroller only: Lyrics.svelte owns the scroll (it follows the active
       line); the view reserves the home indicator under it. */
    overflow: hidden;
    padding: 0 18px calc(24px + var(--safe-bottom, env(safe-area-inset-bottom, 0px)));
    color: var(--tx);
  }
  .lyrics-h {
    align-items: flex-start;
    gap: 12px;
  }
  .lyrics-meta {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
    flex: 1;
    padding-top: 1px;
  }
  .lyrics-k {
    font-family: var(--font-mono);
    font-size: 11px;
    font-weight: 500;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
  }
  .lyrics-t {
    font-family: var(--font-display);
    font-size: 1.15rem;
    font-weight: 700;
    line-height: 1.2;
    color: var(--tx);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    max-width: 100%;
  }
  .lyrics-a {
    display: block;
    font-size: 0.9rem;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    max-width: 100%;
  }

  /* The swipe-up panel's door: a quiet hint, still a 44 px target — and a
     capsule of glass, so the gesture is visible instead of guessed. */
  .peek {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    align-self: center;
    margin-top: 8px;
    min-height: 44px;
    padding: 2px 14px;
    border-radius: 999px;
    font-family: var(--font-mono);
    font-size: 0.68rem;
    font-weight: 500;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
    background-color: color-mix(in srgb, var(--s1) 26%, transparent);
    background-image: var(--glass-beam-x);
    background-size: 100% 1px;
    background-position: top left;
    background-repeat: no-repeat;
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tx) 7%, transparent);
  }
  .peek:hover {
    color: var(--tx);
    background-color: var(--glass-hover);
  }
  .peek:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  .under {
    position: absolute;
    inset: 0;
    z-index: 4;
    display: flex;
    flex-direction: column;
    /* The thick step, for the same reason as the queue sheet above (a
       photograph behind, no page scrim). The panel rises from the bottom, so
       its shadow must go UP: that is the one direction the ladder's own depth
       token cannot express. */
    background-color: var(--glass-bg-strong);
    background-image: var(--glass-beam-x);
    background-size: 100% 1px;
    background-position: top left;
    background-repeat: no-repeat;
    backdrop-filter: var(--glass-filter-3);
    border-radius: 18px 18px 0 0;
    box-shadow: 0 -14px 44px color-mix(in srgb, var(--bg) 70%, transparent);
    transition: transform var(--dur-base) var(--ease-standard);
    will-change: transform;
  }
  .under.revealing {
    transition: none;
  }
  /* A JS settle writes `reveal` frame by frame; the CSS transition must not
     fight it (the same rule as `.player-host.settling`). */
  .under.settling {
    transition: none;
  }  .under-h {
    flex: none;
    touch-action: none;
    padding: calc(var(--safe-top, env(safe-area-inset-top, 0px)) + 4px) 10px 4px 18px;
  }
  .grab {
    display: block;
    width: 38px;
    height: 4px;
    margin: 2px auto 6px;
    border-radius: 4px;
    background: var(--ln);
  }
  .under-t {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-family: var(--font-display);
    font-size: 1.15rem;
    font-weight: 700;
    color: var(--tx);
  }
  .under-t .share {
    margin-left: auto;
  }
  .under-t.about-h {
    align-items: flex-start;
    gap: 12px;
  }
  .under-b {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    overscroll-behavior: contain;
    padding: 0 14px calc(24px + var(--safe-bottom, env(safe-area-inset-bottom, 0px)));
  }
  .under-b:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: -2px;
  }
</style>
