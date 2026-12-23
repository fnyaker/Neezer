<script>
  // The player's bar and its full-screen views — the PICTURE of the player,
  // with no engine in it. Player.svelte renders it over the audio it drives;
  // a remote control (lib/remote/controller.js) renders exactly the same one
  // over somebody else's player, which is what "same app, another player"
  // means: every control here goes through the player store and `seekTo`,
  // never through an <audio> element.
  //
  // Sillon §7: three columns — what is playing (open the full-screen view),
  // the transport over a 4 px bar, and the room's controls with the quality
  // badge at their head.
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { push } from "svelte-spa-router";
  import { onMount, tick } from "svelte";
  import { fadeIn, swap, motionLevel } from "../lib/motion.js";
  import { tracker, settle, eventTime } from "../lib/gesture.js";
  import { MINI, miniAxis, miniRelease, miniFollow, miniFade } from "../lib/minigesture.js";
  import {
    player,
    current,
    favorites,
    nowPlayingOpen,
    immersiveOpen,
    seekTo,
    buffered,
    openMenu,
    openPlaylistPicker,
  } from "../lib/stores.js";
  import { playbackLabel, playbackBusy } from "../lib/playback.js";
  import { toggleFavorite, buildTrackMenu } from "../lib/actions.js";
  import { duration as fmtDuration, artistLine } from "../lib/format.js";
  import { chaptersByEpisode } from "../lib/chapters.js";
  import { REMOTE, atLeast } from "../lib/remote/mode.js";
  import { isMobile, onMobileChange } from "../lib/viewport.js";
  import Cover from "./Cover.svelte";
  import TimeEnd from "./TimeEnd.svelte";
  import { wheelVolume } from "../lib/wheelvolume.js";
  import Icon from "./Icon.svelte";
  import ChapterTicks from "./ChapterTicks.svelte";
  import ImmersivePlayer from "./ImmersivePlayer.svelte";
  import PartyButton from "./PartyButton.svelte";
  import RemoteButton from "./RemoteButton.svelte";
  import SleepButton from "./SleepButton.svelte";
  import SpeedButton from "./SpeedButton.svelte";
  import QualityMenu from "./QualityMenu.svelte";

  $: fav = $current && $favorites.has(trackKey($current));

  // The mini player's sleeve is 44 px, the desktop bar's 56: one number given
  // to <Cover> (it sizes its tile inline), so it is read from the viewport and
  // not fought with a CSS override.
  let mobile = isMobile();
  onMount(() => onMobileChange((v) => (mobile = v)));

  function trackMenu(e) {
    e.preventDefault();
    e.stopPropagation();
    if (!$current) return;
    const coords = { clientX: e.clientX, clientY: e.clientY, preventDefault() {}, stopPropagation() {} };
    openMenu(coords, buildTrackMenu($current, push));
  }

  // On a phone the card IS the door to the full-screen player: a tap anywhere
  // on it (its padding, the gap around the sleeve) opens it, not just the
  // sleeve+title button. Buttons answer for themselves, and the keyboard/AT
  // path stays the labelled `.now` button.
  function cardTap(e) {
    if (!mobile) return;
    // The PATH as dispatched, not the current ancestors: pressing play
    // re-renders the icon (play ⇄ pause), so by the time the event reaches the
    // footer the glyph under the finger is a detached node and `closest()` on
    // it finds nothing — the card used to open the full-screen player on every
    // press of the play button. composedPath() is captured at dispatch.
    const path = e.composedPath ? e.composedPath() : [];
    if (path.some((n) => n && n.tagName === "BUTTON")) return;
    openFull();
  }

  async function openFull() {
    if (!$current) return;
    // The flag says "open" and nothing is on screen: `set(true)` would announce
    // nothing, so the flag goes through `false` first, in a flush of its own.
    if ($immersiveOpen && !document.querySelector(".player-host")) {
      immersiveOpen.set(false);
      await tick();
    }
    immersiveOpen.set(true);
  }

  // -- the phone card's swipes (lib/minigesture.js) ---------------------------
  // Up opens the full-screen player, left is « Suivant », right « Précédent » —
  // the SAME store commands as the buttons, so the priority and preload rules
  // are theirs. A tap is never touched: nothing here runs before the browser's
  // own click, and a finger that stays inside the slop decides nothing. Once a
  // gesture has an axis it owns the finger; the click a drag may synthesise is
  // swallowed so it can neither open the player nor hit a button.
  let slideX = 0; // the sleeve and the names' follow, px
  let held = false; // a finger holds a claimed gesture (the press scale lets go)
  /** @type {null | {id: number, x0: number, y0: number, axis: "x" | "y" | null, dir: number, dirY: number, base: number}} */
  let grip = null;
  let swallowUntil = 0;
  const vx = tracker();
  const vy = tracker();
  let cancelSlide = null;

  function slideBack(v, damping = 0.85) {
    cancelSlide?.();
    if (slideX === 0) return;
    const end = () => {
      cancelSlide = null;
    };
    cancelSlide = settle({
      from: slideX,
      to: 0,
      velocity: v * 1000,
      response: 0.3,
      damping,
      reduce: $motionLevel !== "full",
      apply: (x) => (slideX = x),
      done: end,
      cancelled: end,
    });
  }

  function onCardDown(e) {
    // A new finger: whatever a previous drag would have synthesised is past, and
    // this press's own click must land (a tap on play right after a swipe).
    swallowUntil = 0;
    if (!mobile || !$current || grip || !e.isPrimary) return;
    if (e.pointerType === "mouse" && e.button !== 0) return;
    // A finger landing mid-settle takes the content where the spring had it.
    cancelSlide?.();
    grip = { id: e.pointerId, x0: e.clientX, y0: e.clientY, axis: null, dir: 0, dirY: 0, base: slideX };
    const t = eventTime(e);
    vx.reset();
    vy.reset();
    vx.sample(e.clientX, t);
    vy.sample(e.clientY, t);
  }

  function onCardMove(e) {
    const g = grip;
    if (!g || e.pointerId !== g.id) return;
    const t = eventTime(e);
    vx.sample(e.clientX, t);
    vy.sample(e.clientY, t);
    const dx = e.clientX - g.x0;
    const dy = e.clientY - g.y0;
    if (!g.axis) {
      g.axis = miniAxis(dx, dy);
      if (!g.axis) return;
      g.dir = Math.sign(dx);
      g.dirY = Math.sign(dy);
      held = true;
      // A mouse has no implicit capture: keep its moves once the card owns them.
      try {
        e.currentTarget.setPointerCapture(e.pointerId);
      } catch {
        /* the pointer already left: the next up still ends the gesture */
      }
    }
    if (g.axis === "x") slideX = miniFollow(g.base + dx - g.dir * MINI.SLOP);
  }

  function onCardUp(e) {
    const g = grip;
    if (!g || e.pointerId !== g.id) return;
    grip = null;
    if (!g.axis) return; // a tap: the browser's click does the rest, at once
    held = false;
    swallowUntil = performance.now() + 600;
    const v = { x: vx.velocity(), y: vy.velocity() };
    const act = miniRelease({
      axis: g.axis,
      pastX: e.clientX - g.x0 - g.dir * MINI.SLOP,
      pastY: e.clientY - g.y0 - g.dirY * MINI.SLOP,
      vx: v.x,
      vy: v.y,
    });
    if (act === "open") openFull();
    else if (act === "next" || act === "prev") {
      if (act === "next") player.skipNext();
      // The title BEFORE, unconditionally, as the cover strip's swipe does
      // (MobileNowPlaying#onSettled): the « Précédent » button's restart past
      // 3 s would slide the card back onto the same title.
      else if ($player.index > 0) player.jump($player.index - 1);
      else player.prev();
      try {
        navigator.vibrate?.(12);
      } catch {
        /* no haptics here — the title still changed */
      }
    }
    if (g.axis === "x") slideBack(v.x);
  }

  // A cancel is never a decision (S8): the content goes back, nothing else.
  function onCardCancel(e) {
    const g = grip;
    if (!g || e.pointerId !== g.id) return;
    grip = null;
    held = false;
    if (g.axis) swallowUntil = performance.now() + 600;
    slideBack(0, 1);
  }

  function swallowDragClick(e) {
    if (performance.now() > swallowUntil) return;
    swallowUntil = 0;
    e.preventDefault();
    e.stopPropagation();
  }

  // Through `seekTo`, like every other view: the engine chases it on a live
  // stream (performSeek), a remote control sends it to the player it drives.
  function seek(e) {
    seekTo.set(+e.target.value);
  }

  // What a remote control may touch: a narrower level sees the bar without the
  // controls it could not use (the server would refuse them anyway).
  const canKeep = atLeast("full");
  const canQueue = atLeast("read");

  // The phone's page makes room for the card once there is one (mobile.css).
  $: if ($current) document.documentElement.dataset.player = "on";

  $: progress = $player.duration ? ($player.currentTime / $player.duration) * 100 : 0;
  // Buffered region (lighter fill), clamped to never read below the playhead.
  $: bufferedPct = $player.duration
    ? Math.min(100, Math.max(progress, ($buffered / $player.duration) * 100))
    : 0;
  $: repeatIconName = $player.repeat === "one" ? "repeat1" : "repeat";
  $: volPct = Math.round(($player.muted ? 0 : $player.volume) * 100);
  $: chapterList = $current?.podcast
    ? $chaptersByEpisode[String($current.id || "")]?.chapters || []
    : [];
</script>

<!-- the <audio> elements are created and managed in JS (see makeEl/switchQuality) -->

<!-- The phone card's whole surface opens the player; `.now` remains the
     keyboard and screen-reader control (this handler only widens the target). -->
<!-- svelte-ignore a11y_click_events_have_key_events a11y_no_static_element_interactions a11y_no_noninteractive_element_interactions -->
<footer
  class="player"
  class:empty={!$current}
  class:held
  on:click|capture={swallowDragClick}
  on:click={cardTap}
  on:pointerdown={onCardDown}
  on:pointermove={onCardMove}
  on:pointerup={onCardUp}
  on:pointercancel={onCardCancel}
>
  <!-- now playing (left / tap to open the immersive view) -->
  <div class="left">
    <button class="now" on:click={openFull} disabled={!$current} aria-label="Ouvrir le lecteur plein écran">
      {#if $current}
        <!-- The sleeve and the names: on a phone they follow a sideways swipe
             (`--mx`, written by the gesture only; a layout box on desktop). -->
        <span class="follow" style={slideX ? `--mx:${slideX.toFixed(1)}px; --mo:${miniFade(slideX).toFixed(3)}` : undefined}>
          <Cover src={$current.album?.cover} alt={$current.title} size={mobile ? 44 : 56} kind={$current.podcast ? "podcast" : "album"} fallbackId={trackRef($current)} eager />
          <!-- P15: the bar leaves its empty state with a fade (its own intro, so
               only the FIRST play animates, not every track). P12: inside it, the
               title/artist block swaps on the track's STRING key (P7's rule). -->
          <span class="info" in:fadeIn>
            {#key trackKey($current)}
              <span class="txt" in:swap>
                <span class="t">{$current.title}</span>
                <!-- While the player is working toward playback, the subtitle line says
                     WHAT is happening (Chargement…, Nouvel essai…) instead of the artist,
                     so silence under a "playing" icon is never unexplained. The
                     names are plain words: on the card they open the player. -->
                <span class="a" class:status={$playbackLabel}>{$playbackLabel || artistLine($current)}</span>
              </span>
            {/key}
          </span>
        </span>
      {:else}
        <span class="ph">Rien en lecture</span>
      {/if}
    </button>

    {#if $current && canKeep}
      <button class="fav desk" class:on={fav} on:click={() => toggleFavorite($current)} aria-label="Favori" aria-pressed={fav} title="Favori">
        {#key fav}
          <span class="glyph" in:swap={{ y: 0, scale: 0.85 }}><Icon name={fav ? "heartFilled" : "heart"} size={18} /></span>
        {/key}
      </button>
      <button class="sm add" on:click={() => openPlaylistPicker($current)} aria-label="Ajouter à une playlist" title="Ajouter à une playlist">
        <Icon name="plus" size={18} />
      </button>
    {/if}
  </div>

  <!-- transport, over its own 4 px bar (the prototype's one line, centred) -->
  <div class="controls">
    <div class="transport">
      {#if canQueue}
        <button class="sm shuf" class:on={$player.shuffle} aria-pressed={$player.shuffle} on:click={() => player.toggleShuffle()} aria-label="Aléatoire"><Icon name="shuffle" size={18} /></button>
      {/if}
      <button class="prev" on:click={() => player.prev()} aria-label="Précédent"><Icon name="prev" size={22} /></button>
      <button class="pp" class:busy={$playbackBusy} data-motion={$playbackBusy ? "status" : undefined} on:click={() => player.toggle()} aria-label={$player.playing ? "Pause" : "Lecture"}>
        <!-- P13: the glyph swaps (opacity + scale 0.85 → 1) on the state the
             press already flipped; the press repaints in the same frame (M2). -->
        {#key $player.playing}
          <span class="glyph" in:swap={{ y: 0, scale: 0.85 }}><Icon name={$player.playing ? "pause" : "play"} size={18} /></span>
        {/key}
      </button>
      <button class="next" on:click={() => player.skipNext()} aria-label="Suivant"><Icon name="next" size={22} /></button>
      {#if canQueue}
        <button class="sm rep" class:on={$player.repeat !== "off"} aria-pressed={$player.repeat !== "off"} on:click={() => player.cycleRepeat()} aria-label="Répéter">
          <Icon name={repeatIconName} size={18} />
        </button>
      {/if}
    </div>
    <div class="seek">
      <span class="time">{fmtDuration($player.currentTime)}</span>
      <div class="rail">
        <input
          type="range"
          min="0"
          max={$player.duration || 0}
          value={$player.currentTime}
          on:input={seek}
          style={`--p:${progress}%; --b:${bufferedPct}%`}
          aria-label="Position dans le titre"
        />
        {#if $current?.podcast}
          <ChapterTicks chapters={chapterList} duration={$player.duration} thumb={13} />
        {/if}
      </div>
      <span class="time"><TimeEnd /></span>
    </div>
  </div>

  <!-- the room: quality, the devices, the queue, the level, then the views -->
  <div class="extra">
    {#if canKeep}<QualityMenu />{/if}
    {#if canKeep}<SpeedButton />{/if}
    <!-- A remote control lends neither: the party plays from THIS device's
         engine, and links are the owner's to make (and the sleep timer runs
         where the audio is). -->
    {#if !REMOTE}
      <SleepButton size={18} />
      <PartyButton size={18} />
      <RemoteButton size={18} />
    {/if}
    {#if canQueue}
      <button class="sm" class:on={$nowPlayingOpen} aria-pressed={$nowPlayingOpen} on:click={() => nowPlayingOpen.update((v) => !v)} title="File d'attente" aria-label="File d'attente">
        <Icon name="queue" size={18} />
      </button>
    {/if}
    <button class="sm vol-ic" on:click={() => player.toggleMute()} aria-label={$player.muted || $player.volume === 0 ? "Rétablir le son" : "Couper le son"}>
      <Icon name={$player.muted || $player.volume === 0 ? "mute" : "volume"} size={18} />
    </button>
    <div class="vol-wrap" use:wheelVolume style={`--p:${($player.muted ? 0 : $player.volume).toFixed(3)}`}>
      <span class="vol-track" aria-hidden="true"><span class="vol-fill"></span></span>
      <span class="vol-thumb" aria-hidden="true"></span>
      <span class="vol-val" aria-hidden="true">{volPct} %</span>
      <input
        class="vol"
        type="range"
        min="0"
        max="1"
        step="0.01"
        value={$player.muted ? 0 : $player.volume}
        on:input={(e) => player.setVolume(+e.target.value)}
        aria-label="Volume"
        aria-valuetext={`${volPct} %`}
      />
    </div>
    {#if canQueue}
      <button class="sm" on:click={trackMenu} title="Plus d'options" aria-label="Plus d'options"><Icon name="more" size={18} /></button>
    {/if}
    <button class="sm max" on:click={openFull} disabled={!$current} title="Plein écran" aria-label="Plein écran"><Icon name="maximize" size={18} /></button>
  </div>

  <!-- phone only: the 2 px progress line along the mini card's bottom edge -->
  <div class="mini-progress" style={`--p:${progress}%`} aria-hidden="true"></div>
</footer>

<!-- mobile full-screen now playing -->
<ImmersivePlayer />

<style>
  .player {
    position: fixed;
    bottom: 0;
    left: 0;
    right: 0;
    height: var(--player-h);
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1.3fr) minmax(0, 1fr);
    align-items: center;
    gap: 16px;
    padding: 0 20px;
    /* Tier 1: the shell reserves the bar's height (--player-h) in the page's
       bottom padding, so nothing scrolls under it — only the ground shows
       through. Its lit edge is the top one (the liquid finish, app.css): the
       light catches the rim the page's content ends on. */
    background-color: var(--glass-bg);
    background-image: var(--glass-beam-x);
    background-size: 100% 1px;
    background-position: top left;
    background-repeat: no-repeat;
    border-top: 1px solid var(--glass-border);
    z-index: 50;
  }

  /* left: the sleeve, the names, and the two quiet actions */
  .left {
    display: flex;
    align-items: center;
    gap: 4px;
    min-width: 0;
  }
  .now {
    display: flex;
    align-items: center;
    gap: 14px;
    min-width: 0;
    padding: 0;
    text-align: left;
    color: var(--tx);
    border-radius: 10px;
  }
  /* A layout box only off the phone: the sleeve and the names stay `.now`'s
     own flex items. */
  .follow {
    display: contents;
  }
  .now:hover .t {
    text-decoration: underline;
  }
  .now .info {
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  /* The swap's own box (P12): the two lines stay the flex items, so their
     ellipsis rules keep working while the block fades in. */
  .now .txt {
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .t,
  .a {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .t {
    font-size: 15px;
    font-weight: 600;
    line-height: 1.2;
  }
  .a {
    font-size: 13px;
    color: var(--dim);
    line-height: 1.2;
  }
  .a.status {
    color: var(--ac-text);
  }
  .ph {
    color: var(--dim);
    padding-left: 4px;
  }
  /* A swapped glyph (P13/P14): its own centred box, so the swap's scale stays
     inside the button and the hit target never moves. */
  .glyph {
    display: grid;
    place-items: center;
  }
  .fav {
    flex: none;
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    border-radius: 50%;
    color: var(--dim);
    /* P14: a frequent thing barely moves — colour only, at the instant token. */
    transition: color var(--dur-instant);
  }
  .fav:hover {
    color: var(--tx);
  }
  .fav.on {
    color: var(--hrt);
  }
  .add {
    flex: none;
    display: grid;
    place-items: center;
    width: 36px;
    height: 36px;
    border-radius: 50%;
    color: var(--dim);
  }
  .add:hover {
    color: var(--tx);
    background: var(--s2);
  }

  /* centre: transport over the bar */
  .controls {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
    min-width: 0;
  }
  .transport {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 16px;
  }
  /* The transport's other buttons inherit the text colour; play/pause is a
     solid --btn disc and keeps its --onbtn glyph (this rule used to win on
     specificity and painted a white icon on the lemon). */
  .transport button:not(.pp) {
    color: var(--tx);
  }
  .transport .sm {
    color: var(--dim);
    /* P14: shuffle/repeat light up in colour, never in a jump (M6). */
    transition: color var(--dur-instant);
  }
  .transport .sm:hover {
    color: var(--tx);
  }
  .transport .sm.on {
    color: var(--ac-text);
  }
  .pp {
    width: 46px;
    height: 46px;
    border-radius: 50%;
    background: var(--btn);
    color: var(--onbtn);
    display: grid;
    place-items: center;
    position: relative;
    flex: none;
  }
  .pp:hover {
    filter: brightness(1.06);
  }
  /* Discreet spinner ring around the play/pause button while the player is
     working toward playback (loading / buffering / archiving / retrying). */
  .pp.busy::after {
    content: "";
    position: absolute;
    inset: -4px;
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
  .seek {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    max-width: 520px;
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
    font-variant-numeric: tabular-nums;
    color: var(--dim);
    min-width: 34px;
    text-align: center;
  }
  input[type="range"] {
    -webkit-appearance: none;
    appearance: none;
    flex: 1;
    height: 4px;
    border-radius: 2px;
    background: var(--ln);
    cursor: pointer;
  }
  .seek input[type="range"] {
    background: linear-gradient(
      90deg,
      var(--ac-mark) var(--p, 0%),
      color-mix(in srgb, var(--tx) 32%, transparent) var(--p, 0%),
      color-mix(in srgb, var(--tx) 32%, transparent) var(--b, 0%),
      var(--ln) var(--b, 0%)
    );
  }
  /* The level: an 8 px track, a 22 px thumb whose centre rides the track's own
     ends, a 44 px hit box, and the value under it on hover — the same language as the
     equaliser's faders, sized for the bar. The native input is invisible and
     does the keyboard, the screen reader and the pointer mapping (its thumb is
     22 px, so a click at 14 % of the TRACK is 14 %). */
  .vol-wrap {
    position: relative;
    width: 84px;
    height: 44px;
    flex: none;
  }
  .vol-track {
    position: absolute;
    left: 11px;
    right: 11px;
    top: 50%;
    height: 8px;
    border-radius: 4px;
    background: var(--bg);
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tx) 14%, transparent);
    transform: translateY(-50%);
    overflow: hidden;
  }
  .vol-fill {
    position: absolute;
    left: 0;
    top: 0;
    bottom: 0;
    width: calc(var(--p, 0) * 100%);
    border-radius: 4px;
    background: var(--ac-mark);
  }
  .vol-thumb {
    position: absolute;
    left: calc(11px + (100% - 22px) * var(--p, 0));
    top: 50%;
    width: 22px;
    height: 22px;
    border-radius: 50%;
    background: var(--tx);
    box-shadow:
      0 0 0 2px var(--s1),
      0 1px 3px rgba(0, 0, 0, 0.35);
    transform: translate(-50%, -50%);
    pointer-events: none;
  }
  .vol-val {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    font-family: var(--font-mono);
    font-size: 10px;
    line-height: 1;
    font-variant-numeric: tabular-nums;
    text-align: center;
    color: var(--dim);
    pointer-events: none;
    opacity: 0;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .vol-wrap:hover .vol-val,
  .vol-wrap:focus-within .vol-val {
    opacity: 1;
  }
  input.vol {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    margin: 0;
    border-radius: 0;
    background: none;
    flex: none;
    opacity: 0;
    cursor: pointer;
  }
  .vol-wrap input.vol::-webkit-slider-thumb {
    -webkit-appearance: none;
    width: 22px;
    height: 22px;
    border-radius: 50%;
    background: transparent;
  }
  .vol-wrap input.vol::-moz-range-thumb {
    width: 22px;
    height: 22px;
    border: none;
    border-radius: 50%;
    background: transparent;
  }
  .vol-wrap:has(input.vol:focus-visible) .vol-thumb {
    outline: 2px solid var(--ac-text);
    outline-offset: 2px;
  }
  input[type="range"]::-webkit-slider-thumb {
    -webkit-appearance: none;
    width: 10px;
    height: 10px;
    border-radius: 50%;
    background: var(--tx);
  }
  input[type="range"]::-moz-range-thumb {
    width: 10px;
    height: 10px;
    border: none;
    border-radius: 50%;
    background: var(--tx);
  }

  /* right: the room's controls */
  .extra {
    display: flex;
    align-items: center;
    justify-content: flex-end;
    gap: 4px;
    min-width: 0;
  }
  .extra .sm {
    color: var(--dim);
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
    border-radius: 8px;
    flex: none;
  }
  /* The devices' buttons draw 25 px on their own: here they are the same 34 px
     box as their neighbours, one step apart. */
  .extra :global(.pb),
  .extra :global(.rb) {
    justify-content: center;
    min-width: 34px;
    height: 34px;
    border-radius: 8px;
    flex: none;
  }
  .extra :global(.pb:not(.live):hover),
  .extra :global(.rb:not(.live):hover) {
    background: var(--s2);
  }
  .extra .sm:hover {
    color: var(--tx);
    background: var(--s2);
  }
  .extra .sm.on {
    color: var(--ac-text);
  }
  .extra .max {
    color: var(--tx);
  }

  /* Not every right-hand column has the room for nine controls: the level
     goes first (it is also in the full-screen view), then the slider. */
  @media (max-width: 1440px) {
    .extra {
      gap: 2px;
    }
    .vol-wrap {
      width: 72px;
    }
  }
  @media (max-width: 1180px) {
    .vol-wrap {
      display: none;
    }
  }

  /* narrow desktop: drop shuffle/repeat to the second row flanking the seek
     bar instead of cramming everything on one line and squeezing the play
     button. */
  @media (min-width: 641px) and (max-width: 1024px) {
    .player {
      gap: 12px;
      padding: 0 16px;
    }
    .transport {
      gap: 12px;
    }
    .extra {
      gap: 0;
    }
    .extra .max {
      display: none; /* tap the track to open the full-screen player */
    }
  }

  /* phone only (drawn in the mobile block below) */
  .mini-progress {
    display: none;
  }

  /* mobile (phone-sized): just the now-playing + play/next, tap to expand */
  @media (max-width: 640px) {
    .player {
      /* A floating card above the tab bar, not a strip welded to the bottom:
         12 px on each side, 8 px of air over the bar, the home indicator's
         inset added to the bar below it. */
      left: 12px;
      right: 12px;
      bottom: calc(var(--tabbar-h) + var(--safe-bottom) + 8px);
      height: var(--mini-h, 64px);
      padding: 0 8px 0 10px;
      grid-template-columns: minmax(0, 1fr) auto;
      align-items: center;
      gap: 6px;
      border: 1px solid var(--glass-border);
      border-radius: 16px;
      background: var(--glass-bg-2);
      box-shadow: var(--glass-shadow-2);
      overflow: hidden;
    }
    /* Everything the desktop bar carries is gone; the card is the sleeve, the
       names and two controls. */
    .controls .seek,
    .fav.desk,
    .add,
    .extra {
      display: none;
    }
    .left {
      min-width: 0;
      gap: 0;
    }
    .now {
      width: 100%;
      gap: 10px;
      padding: 2px 0;
      border-radius: 12px;
    }
    /* The card owns its finger: no browser pan or zoom reads a swipe on it
       (lib/minigesture.js decides; a tap stays the browser's click). */
    .player {
      touch-action: none;
    }
    .now {
      overflow: hidden; /* the follow never slides under the transport */
    }
    .player.held .now {
      transform: none; /* a claimed swipe lets go of the press scale */
    }
    .follow {
      display: flex;
      align-items: center;
      gap: 10px;
      flex: 1;
      min-width: 0;
      transform: translateX(var(--mx, 0px));
      opacity: var(--mo, 1);
      /* The finger and the spring write every frame (gesture.js#settle). */
      transition: none;
    }
    .now .info {
      gap: 1px;
    }
    .now .txt {
      gap: 1px;
    }
    .t {
      font-size: 14px;
      line-height: 1.2;
    }
    .a {
      font-size: 12px;
      line-height: 1.2;
    }
    .t,
    .a {
      max-width: none; /* the card already bounds its own width */
    }
    .ph {
      font-size: 13px;
      padding-left: 0;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .controls {
      flex-direction: row;
      gap: 0;
    }
    .transport {
      gap: 2px;
    }
    .transport .shuf,
    .transport .prev,
    .transport .rep {
      display: none;
    }
    .pp {
      width: 44px;
      height: 44px;
    }
    .next {
      display: grid;
      place-items: center;
      position: relative;
      width: 36px;
      height: 36px;
      color: var(--tx);
    }
    /* Drawn at 36, 44 under the finger. */
    .next::after {
      content: "";
      position: absolute;
      inset: -4px;
    }
    /* Nothing playing: no card. It rises into place with the first title and
       leaves the same way (a state of the element, not an {#if}: the engine's
       own controls stay mounted). */
    .player {
      transition:
        transform var(--dur-base) var(--ease-enter),
        opacity var(--dur-fast) var(--ease-standard),
        visibility 0s;
    }
    .player.empty {
      opacity: 0;
      visibility: hidden;
      transform: translateY(8px);
      transition:
        transform var(--dur-fast) var(--ease-exit),
        opacity var(--dur-fast) var(--ease-standard),
        visibility 0s var(--dur-fast);
    }
    .mini-progress {
      display: block;
      position: absolute;
      left: 10px;
      right: 10px;
      bottom: 0;
      height: 2px;
      border-radius: 2px 2px 0 0;
      overflow: hidden;
      background: var(--ln);
    }
    .mini-progress::after {
      content: "";
      display: block;
      height: 100%;
      width: var(--p, 0%);
      background: var(--ac-mark);
      /* The position, not an animation (M6/P16): the line follows the playback
         clock, so nothing here may transition — not even in eco, where the
         guard would have had to freeze the very information this line carries.
         `player.mjs` asserts this on the computed style. */
      transition: none;
    }
    /* The two targets keep 44 px of finger room: the card is 64 high and the
       play button sits in its middle. */
    .player .now,
    .player .pp,
    .player .next {
      -webkit-tap-highlight-color: transparent;
    }
  }
</style>
