<script>
  import { trackEntityRef } from "../lib/entity.js";
  // Desktop now-playing: Sillon §7 — the sleeve and its named actions on the
  // left, one raised card on the right holding the queue, the lyrics and what
  // the track is. The blurred backdrop and the animation stay as they were.
  import { trackKey, trackRef } from "../lib/trackkey.js";
  import { onDestroy, tick } from "svelte";
  import { REMOTE, CAN_KEEP, CAN_BROWSE } from "../lib/remote/mode.js";
  import { push } from "svelte-spa-router";
  import { animate, DUR, EASE_CSS, fade, fadeIn, swap } from "../lib/motion.js";
  import {
    player,
    current,
    playing,
    favorites,
    disliked,
    immersiveOpen,
    dockOpen,
    openMenu,
    openPlaylistPicker,
    offlineCovers,
    openShare,
    quality,
  } from "../lib/stores.js";
  import { toggleFavorite, toggleDislike, buildTrackMenu, startTrackRadio } from "../lib/actions.js";
  import { addMarkerAt } from "../lib/markers.js";
  import { chaptersByEpisode, chapterAt, chapterLabel, chapterCountLabel, nextChapter, podcastAbout } from "../lib/chapters.js";
  import { panelRequest, takePanelRequest } from "../lib/transcript.js";
  import { duration as fmtDuration, hiResCover, resolveCover, cssUrl } from "../lib/format.js";
  import { nameOf } from "../lib/sources.js";
  import { playbackLabel, playbackBusy } from "../lib/playback.js";
  import { createBackdrop } from "../lib/backdrop.js";
  import { rgb } from "../lib/color.js";
  import { api } from "../lib/api.js";

  // Blurred backdrop — crossfading layers driven by lib/backdrop.js (shared
  // with the mobile view). Resolved through the offline cache so it also works
  // in airplane mode.
  const bg = createBackdrop();
  const { entering } = bg;
  // The second argument is the same-origin, server-cached copy of the same art,
  // used only if the (Deezer CDN) URL turns out to be unreachable — the backdrop
  // used to just keep the previous track's blur forever in that case.
  $: if (!$ecoMode)
    bg.set(
      resolveCover($offlineCovers, $current?.album?.cover),
      trackRef($current) ? api.coverUrl(trackRef($current)) : ""
    );
  $: glow = $bg.length ? $bg[$bg.length - 1].glow : null;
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
  import { effectiveMode, inStrip, MODE_BY_ID } from "../lib/viz/modes.js";
  import { readout } from "../lib/audio/engine.js";
  import { servedStyleLabel } from "../lib/trackverdict.js";
  import Visualizer from "./Visualizer.svelte";
  import EcoToggle from "./EcoToggle.svelte";
  import { TWO_COLUMNS } from "../lib/dock.js";
  import { currentLyricLine, lyricsState } from "../lib/lyrics.js";
  import Cover from "./Cover.svelte";
  import Lyrics from "./Lyrics.svelte";
  import PartyButton from "./PartyButton.svelte";
  import RemoteButton from "./RemoteButton.svelte";
  import TimeEnd from "./TimeEnd.svelte";
  import { wheelVolume } from "../lib/wheelvolume.js";
  import Icon from "./Icon.svelte";
  import FlowControls from "./FlowControls.svelte";
  import FlowUpNext from "./FlowUpNext.svelte";
  import { flowLive } from "../lib/flow.js";
  import ArtistLine from "./ArtistLine.svelte";
  import QualityMenu from "./QualityMenu.svelte";
  import QueueHead from "./QueueHead.svelte";
  import QueueList from "./QueueList.svelte";
  import NowPlayingMore from "./NowPlayingMore.svelte";
  import SleepButton from "./SleepButton.svelte";
  import SpeedButton from "./SpeedButton.svelte";
  import SeekBar from "./SeekBar.svelte";
  import Slider from "./Slider.svelte";

  let tab = "queue";
  let panelSeg = null;
  let panelPosition = null;
  let panelToken = 0;
  let panelSegTimer = null;
  // How much of the stage goes to reading, decided by what the columns need.
  // 1200 px is where the sleeve column, the player and the queue still hold
  // their comfortable widths; 1600 px adds a fourth column (the facts) without
  // taking width from the other three. Both are Material's large / extra-large
  // window classes, and both are measured in test/fullscreen/run.mjs.
  // Below ROOMY, the lyrics return to the queue card's tabs; below WIDE, so do
  // the facts. That order is the whole point: the queue never gives way first.
  // The BOX counts, not the window: docked beside the page it is narrower.
  const ROOMY = 1200;
  const WIDE = 1600;
  /** Docked beside the page (ImmersivePlayer owns the box and says its width). */
  export let docked = false;
  export let width = 0;
  /** The box is in place: the animation may start, and runs until it leaves. */
  export let shown = false;
  $: roomy = width >= ROOMY;
  $: wide = width >= WIDE;
  // A tab that gained a column of its own must not leave a duplicate view
  // behind in the queue card.
  $: if (roomy && tab === "lyrics") tab = "queue";
  $: if (wide && tab === "more") tab = "queue";

  // The words' own column, folded for a title the server knows has none. The
  // player slides to its new centre instead of jumping there; the queue, on the
  // other side, does not move. (Read before the DOM changes, played after.)
  let mainEl;
  let lyricsCol = false;
  let placed = 0; // tells the animation the sleeve has a new place
  $: setLyricsCol(roomy && CAN_BROWSE && !$current?.podcast && $lyricsState !== "none");
  function setLyricsCol(want) {
    if (want === lyricsCol) return;
    lyricsCol = want;
    const from = mainEl?.getBoundingClientRect().left;
    if (from === undefined) return;
    tick().then(() => {
      const dx = from - mainEl.getBoundingClientRect().left;
      if (Math.abs(dx) < 1) return;
      const slide = animate(mainEl, [{ transform: `translateX(${dx}px)` }, { transform: "none" }], {
        duration: DUR.base,
        easing: EASE_CSS.standard,
      });
      Promise.resolve(slide?.finished).then(() => (placed += 1), () => {});
    });
  }

  // The artwork's box, handed to the animation so its scenes lay themselves out
  // AROUND the cover instead of behind it (lib/viz/geometry.js). An element
  // rather than a measurement: the cover is min(330px, 46vh, 100%) wide and
  // centred in a column that is itself centred, and none of that belongs in a
  // scene.
  let coverBox;

  const QUALITY_LABEL = {
    FLAC: "FLAC",
    OPUS_320: "Opus 320",
    OPUS_256: "Opus 256",
    OPUS_192: "Opus 192",
    OPUS_128: "Opus 128",
    OPUS_64: "Opus 64",
  };
  function trackMenu(e) {
    e.preventDefault();
    e.stopPropagation();
    if (!$current) return;
    const coords = { clientX: e.clientX, clientY: e.clientY, preventDefault() {}, stopPropagation() {} };
    openMenu(coords, buildTrackMenu($current, go));
  }

  $: q = $player.queue;
  $: idx = $player.index;

  $: standing = docked || $immersiveOpen;
  // Keep the playing track in view in the queue list (first quarter): jump
  // instantly when the queue tab (re)opens, then follow smoothly as it plays.
  let queueVL;
  let firstQueueFollow = true;
  $: followQueue(tab, idx, standing);
  async function followQueue() {
    if (tab !== "queue" || !standing || idx < 0) return;
    await tick();
    // The queue is windowed, so the playing row may not be in the DOM — scroll
    // by index instead of querying for it.
    queueVL?.scrollToIndex(idx, { ratio: 0.25, smooth: !firstQueueFollow });
    firstQueueFollow = false;
  }
  $: if (tab !== "queue" || !standing) firstQueueFollow = true;

  $: fav = $current && $favorites.has(trackKey($current));
  $: no = !!($current && $disliked.has(trackKey($current)));
  let at = 0; // the second the times show
  $: repeatIcon = $player.repeat === "one" ? "repeat1" : "repeat";

  function close() {
    immersiveOpen.set(false);
  }
  function go(p) {
    // A queue-only remote control has no screens to go to.
    if (!CAN_BROWSE) return;
    close();
    push(p);
  }
  // -- what the track is (the À propos tab) ---------------------------------
  // Only what the app already holds: no request of its own (the credits and the
  // similar tracks below ask theirs, keyed on the id).
  $: albumTitle = $current?.album?.title || "";
  $: sourceLabel = $current?.podcast ? "Podcast" : nameOf($current?.source) || "Archive du serveur";
  $: qualityText = QUALITY_LABEL[$quality];
  $: hasFacts = !!$current && !$current.podcast;

  // -- animation -------------------------------------------------------------
  // Settings own the scene, its effort and its palette; Visualizer.svelte owns
  // the canvas and the loop. `effectiveMode` degrades a rhythm-driven scene
  // when the analysis is switched off, so nothing ever renders as a dead canvas.
  $: vmode = effectiveMode($vizMode, $vizBeatDetect, $ecoMode);
  $: fullBleed = $vizFullBleed && (MODE_BY_ID.get(vmode)?.fullBleed ?? false);
  // One column beside the page has no band for the strip: no loop for it either.
  $: stripViz = inStrip(vmode, $vizFullBleed) && !(docked && width < TWO_COLUMNS);
  // The player opens first; the animation (its modules, its GL context, its
  // shaders) starts once the opening has been drawn, and stays for the exit. One
  // frame later, not in the flush that says so: building it held back the
  // hand-over of the app's ground by 90 to 350 ms.
  let staged = false;
  let staging = 0;
  $: if (shown && !staging) staging = requestAnimationFrame(() => (staging = setTimeout(() => (staged = true))));
  // The genre is the SERVER's answer and nothing else (the analyser pins it,
  // audio/engine.js adoptVerdict, and runs no classifier of its own): a track
  // the server has no genre for shows none.
  $: styleLabel = $vizShowStyle ? $servedStyleLabel : "";

  $: podcast = !!$current?.podcast;
  $: aboutAvailable = !!$current && (!podcast || podcastAbout($current) || $current.transcript != null);
  $: hasSecondTab = CAN_BROWSE && ((!podcast && !roomy) || (aboutAvailable && !wide));
  $: if (tab === "more" && !aboutAvailable) tab = "queue";
  $: if (tab === "lyrics" && podcast) tab = "queue";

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
    if (aboutAvailable && !wide) tab = "more";
    clearTimeout(panelSegTimer);
    panelSegTimer = setTimeout(() => {
      panelSeg = null;
      panelPosition = null;
    }, 3000);
  }

  $: chapterEntry = podcast ? $chaptersByEpisode[String($current?.id || "")] || null : null;
  $: chapterList = chapterEntry?.chapters || [];
  $: chapterNow = podcast ? chapterAt(chapterList, $player.currentTime) : null;
  $: chapterNext = podcast && !chapterNow ? nextChapter(chapterList, $player.currentTime) : null;
  $: aboutLine = podcast
    ? chapterNow
      ? chapterLabel(chapterList, chapterNow.index)
      : chapterNext
        ? "Prochain chapitre · " + (chapterNext.chapter.title || "Chapitre " + (chapterNext.index + 1))
        : ($current?.chapter_count || 0) > 0
          ? chapterCountLabel($current.chapter_count)
          : aboutAvailable
            ? "À propos"
            : "Podcast"
    : styleLabel;

  onDestroy(() => {
    bg.destroy();
    clearTimeout(panelSegTimer);
  });
</script>

<!-- One source for the facts, rendered either in the queue card's À propos tab
     or in its own right-hand column when the stage can afford it. Exactly one
     of the two is mounted, so the credits and the mix are never asked twice. -->
{#snippet aboutContent()}
  {#if hasFacts}
    <div class="facts">
      <div class="fact">
        <span class="label-mono">Artiste</span>
        <span class="v"><ArtistLine track={$current} navigate={go} /></span>
      </div>
      <div class="fact">
        <span class="label-mono">Album</span>
        <span class="v ellipsis" title={albumTitle}>{albumTitle || "—"}</span>
      </div>
      <div class="fact">
        <span class="label-mono">Genre</span>
        <span class="v ellipsis" title={styleLabel}>{styleLabel || "—"}</span>
      </div>
      <div class="fact">
        <span class="label-mono">Qualité</span>
        <span class="v mono">{qualityText}</span>
      </div>
      <div class="fact">
        <span class="label-mono">Durée</span>
        <span class="v mono">{fmtDuration($current.duration)}</span>
      </div>
      <div class="fact">
        <span class="label-mono">Source</span>
        <span class="v ellipsis" title={sourceLabel}>{sourceLabel}</span>
      </div>
    </div>
  {/if}
  <NowPlayingMore
    track={$current}
    position={$player.currentTime}
    seg={panelSeg}
    initialPosition={panelPosition}
    segToken={panelToken}
  />
{/snippet}

<!-- INSIDE ImmersivePlayer's `.player-host`, which owns the `screen` transition
     (a component root cannot play a local transition): this box fills it. -->
<div class="d" class:docked role={docked ? "region" : undefined} aria-label={docked ? "Lecteur" : undefined}>
  {#if !$ecoMode}
    {#each $bg as layer (layer.id)}
      <div
        class="bg"
        use:entering={layer.id}
        style={`background-image:${cssUrl(layer.src)}; --bg-bright:${layer.bright ?? 1}; --bg-boost:${layer.boost ?? 1}`}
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
        active={shown}
        paused={!$playing}
        scopeOrientation={$vizScopeOrientation}
        scopeColour={$vizScopeColour}
        world={$vizWorld}
        flash={$flashLevel}
        occluder={coverBox}
        {placed}
      />
    </div>
  {/if}

  <header>
    {#if docked}
      <button class="ic" on:click={() => dockOpen.set(false)} title="Replier le lecteur" aria-label="Replier le lecteur"><Icon name="panelRightClose" size={20} /></button>
    {:else if CAN_BROWSE}
      <button class="ic" on:click={close} aria-label="Réduire"><Icon name="chevronDown" size={24} /></button>
    {:else}
      <!-- A queue-only remote control has nothing behind this view. -->
      <span class="ic" aria-hidden="true"></span>
    {/if}
    <span class="ctx">
      <span class="label-mono where">{$player.context?.kind === "flow" ? "Flow" : "En lecture"}</span>
      {#if podcast}
        {#if aboutAvailable && CAN_BROWSE && !wide}
          <button class="genre about-line" on:click={() => (tab = "more")} aria-controls="np-side-body" title="Ouvrir À propos de l'épisode">{aboutLine}</button>
        {:else}
          <span class="genre">{aboutLine}</span>
        {/if}
      {:else if styleLabel}
        <span class="genre">{styleLabel}{#if $readout.bpm} · {$readout.bpm} BPM{/if}</span>
      {/if}
    </span>
    <span class="end">
      {#if CAN_KEEP}
        <QualityMenu placement="down" />
      {:else if !docked}
        <span class="ic" aria-hidden="true"></span>
      {/if}
      {#if docked}
        <button class="ic" on:click={() => immersiveOpen.set(true)} title="Plein écran" aria-label="Plein écran"><Icon name="maximize" size={18} /></button>
      {/if}
    </span>
  </header>

  <div class="stage">
    {#if lyricsCol}
      <aside class="lyrics-col" aria-label="Paroles" in:fadeIn>
        <header class="col-h"><span class="label-mono">Paroles</span></header>
        <div class="lyrics-body"><Lyrics floating /></div>
      </aside>
    {/if}
    <section class="main" bind:this={mainEl} class:steer={CAN_KEEP && $flowLive} class:strip={stripViz}>
      <div class="cur-lyric" aria-hidden="true">
        {#if $currentLyricLine && !$ecoMode}
          {#key $currentLyricLine}
            <span in:swap>{$currentLyricLine}</span>
          {/key}
        {/if}
      </div>

      <div class="cover" bind:this={coverBox}>
        {#if !$ecoMode}
          <div class="glow" style={glow ? `--glow-c:${rgb(glow)}` : ""}></div>
        {/if}
        {#key trackKey($current)}
          <div class="cover-fade" transition:fade>
            <!-- 1000px: 1500 is 2-3× the bytes for a marginal gain, and the CDN
                 generates big sizes on demand (slow). Cover.svelte shows the
                 cached 500px instantly and upgrades when this one is decoded. -->
            <Cover src={hiResCover($current.album?.cover, 1000)} alt={$current.title} kind={$current.podcast ? "podcast" : "track"} fallbackId={trackRef($current)} eager />
          </div>
        {/key}
      </div>

      <div class="info">
        <!-- P7: the STRING key, intro only (M7). The old block goes in the same
             frame; the new one fades in where it stands. -->
        {#key trackKey($current)}
          <div class="txt" in:swap>
            <button class="t" on:click={() => trackEntityRef($current, "album", $current.album) && go("/album/" + trackEntityRef($current, "album", $current.album))}>{$current.title}</button>
            <span class="a" class:status={$playbackLabel}>{#if $playbackLabel}{$playbackLabel}{:else}<ArtistLine track={$current} navigate={go} />{/if}</span>
          </div>
        {/key}
        {#if CAN_KEEP && !$current.podcast}
          <!-- "not this one" is said less often than "more of this", and must
               never be hit for the other: quieter, and apart from the heart. -->
          <button class="fav no" class:on={no} on:click={() => toggleDislike($current)} aria-label={no ? "Retirer de « Je n'aime pas »" : "Je n'aime pas"} aria-pressed={no} title={no ? "Retirer de « Je n'aime pas »" : "Je n'aime pas"}>
            <Icon name={no ? "thumbsDownFilled" : "thumbsDown"} size={19} />
          </button>
        {/if}
        {#if CAN_KEEP}
          <button class="fav" class:on={fav} on:click={() => toggleFavorite($current)} aria-label="Favori" aria-pressed={fav} title="Favori">
            <Icon name={fav ? "heartFilled" : "heart"} size={24} />
          </button>
        {/if}
      </div>

      <!-- Named actions: what you came here to do, spelled out. -->
      <div class="pills">
        {#if CAN_KEEP}
          <button class="pill" on:click={() => openPlaylistPicker($current)}><Icon name="plus" size={15} /> Playlist</button>
          <button class="pill" on:click={() => startTrackRadio($current)}><Icon name="radio" size={15} /> Radio du titre</button>
          <button class="pill" on:click={() => openShare($current)}><Icon name="share" size={15} /> Partager</button>
        {/if}
      </div>

      <div class="seek">
        <span class="time">{fmtDuration(at)}</span>
        <SeekBar bind:at chapters={podcast ? chapterList : []} />
        <span class="time"><TimeEnd {at} /></span>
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
            mode={vmode}
            quality={$vizQuality}
            palette={$vizPalette}
            intensity={$vizIntensity}
            fps={$vizFps}
            layout="strip"
            active={shown}
            paused={!$playing}
          />{/if}
        </div>
      {/if}

      <div class="footer">
        <div class="vol" use:wheelVolume>
          <button class="sm" on:click={() => player.toggleMute()} aria-label={$player.muted || $player.volume === 0 ? "Rétablir le son" : "Couper le son"}>
            <Icon name={$player.muted || $player.volume === 0 ? "mute" : "volume"} size={19} />
          </button>
          <div class="vol-range">
            <Slider label="Volume" value={$player.muted ? 0 : $player.volume} text={(v) => `${Math.round(v * 100)} %`} on:input={(e) => player.setVolume(e.detail)} />
          </div>
        </div>
        <div class="tools">
          {#if !REMOTE || CAN_KEEP}<SpeedButton />{/if}
          {#if $current.podcast && CAN_KEEP}
            <button
              class="sm"
              on:click={() => addMarkerAt($current, $player.currentTime)}
              title="Marquer cette position"
              aria-label="Marquer cette position"
            >
              <Icon name="bookmarkPlus" size={20} />
            </button>
          {/if}
          {#if !REMOTE}
            <SleepButton size={19} />
            <PartyButton size={19} />
            <RemoteButton size={19} />
          {/if}
          {#if CAN_BROWSE}
            <button class="sm" on:click={trackMenu} aria-label="Plus d'options" aria-haspopup="menu"><Icon name="more" size={20} /></button>
            <EcoToggle />
          {/if}
        </div>
      </div>
    </section>

    <aside class="side">
      {#if hasSecondTab}
        <div class="tabs">
          <button class:active={tab === "queue"} aria-pressed={tab === "queue"} aria-controls="np-side-body" on:click={() => (tab = "queue")}>File d'attente</button>
          {#if CAN_BROWSE && !roomy && !podcast}
            <button class:active={tab === "lyrics"} aria-pressed={tab === "lyrics"} aria-controls="np-side-body" on:click={() => (tab = "lyrics")}>Paroles</button>
          {/if}
          {#if aboutAvailable && !wide}
            <button class:active={tab === "more"} aria-pressed={tab === "more"} aria-controls="np-side-body" on:click={() => (tab = "more")}>À propos</button>
          {/if}
        </div>
      {:else}
        <header class="col-h"><span class="label-mono">File d'attente</span></header>
      {/if}
      {#if tab === "queue"}
        <QueueHead items={q} {idx} list={queueVL} />
      {/if}
      <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
      <div class="side-body" id="np-side-body" tabindex={podcast ? "0" : undefined}>
        {#if tab === "queue"}
          <div class="queue" in:fadeIn>
            <QueueList items={q} {idx} bind:this={queueVL} showDuration />
            <FlowUpNext />
          </div>
        {:else if tab === "more"}
          {@render aboutContent()}
        {:else}
          <Lyrics />
        {/if}
      </div>
    </aside>

    {#if wide && CAN_BROWSE && aboutAvailable}
      <aside class="about" aria-label="À propos">
        <header class="col-h"><span class="label-mono">À propos</span></header>
        <!-- svelte-ignore a11y_no_noninteractive_tabindex -->
        <div class="side-body about-body" tabindex={podcast ? "0" : undefined}>{@render aboutContent()}</div>
      </aside>
    {/if}
  </div>
</div>

<style>
  /* A control this remote-control link does not lend: gone, its place kept so
     the transport stays centred. */
  .gone {
    visibility: hidden;
  }
  /* The full-screen player is a room built over the sleeve: its own ground,
     its scrim, and the theme's own text colours — so Papier reads as paper and
     Encre as ink instead of every theme forcing white on a dark blur. */
  .d {
    /* The full-screen box inside ImmersivePlayer's fixed `.player-host`. */
    position: absolute;
    inset: 0;
    /* Every breakpoint below asks THIS box, not the window: docked beside the
       page the player is a third or a half of it (ImmersivePlayer). */
    container: deck / size;
    color: var(--tx);
    overflow: hidden;
    background: var(--bg);
  }
  .bg {
    position: absolute;
    inset: 0;
    background-size: cover;
    background-position: center;
    /* The sleeve's own LEVEL, normalised (`lib/color.js#levelFactor`): a white
       cover is pulled down, a black one lifted, so the backdrop behind the
       glass sits in a band instead of washing out or going black. A dull one
       gets its colour back (`lib/vibrance.js`). */
    filter: blur(64px) saturate(calc(1.35 * var(--bg-boost, 1))) brightness(var(--bg-bright, 1));
    transform: scale(1.25);
    animation: bg-in 600ms cubic-bezier(0.4, 0, 0.2, 1) both;
  }
  @keyframes bg-in {
    from {
      opacity: 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bg,
    .glow {
      animation: none;
      transition: none;
    }
  }
  .scrim {
    position: absolute;
    inset: 0;
    background:
      radial-gradient(ellipse 85% 75% at 50% 45%, transparent 0%, color-mix(in srgb, var(--bg) 78%, transparent) 100%),
      linear-gradient(180deg, color-mix(in srgb, var(--bg) 70%, transparent) 0%, color-mix(in srgb, var(--bg) 92%, transparent) 100%);
  }
  header,
  .stage {
    position: relative;
    z-index: 1;
  }
  /* The header's quality badge opens its list DOWN over the stage: the header
     must paint above the card, or the menu slides under it. */
  header {
    z-index: 3;
  }
  /* Two equal sides: what plays is said on the middle, whatever they hold. */
  header {
    display: grid;
    grid-template-columns: minmax(max-content, 1fr) minmax(0, auto) minmax(max-content, 1fr);
    align-items: center;
    gap: 16px;
    padding: 16px 24px;
  }
  .end {
    justify-self: end;
    display: flex;
    align-items: center;
    gap: 10px;
  }
  .ctx {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 2px;
    min-width: 0;
    text-align: center;
  }
  .ctx .where {
    color: var(--dim);
  }
  .ctx .genre {
    font-family: var(--font-display);
    font-size: 14px;
    font-weight: 600;
    color: var(--tx);
    max-width: 40cqw;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .ctx .about-line {
    min-height: 32px;
    padding: 0 10px;
    border-radius: 999px;
    font-family: var(--font-display);
    font-size: 14px;
    font-weight: 600;
    text-align: center;
  }
  .ctx .about-line:hover {
    background: var(--s2);
  }
  .ctx .about-line:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: -2px;
  }
  .ic {
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    border-radius: 50%;
    border: 1px solid var(--ln);
    color: var(--tx);
    flex: none;
  }
  span.ic {
    border-color: transparent;
  }
  .ic:hover {
    background: var(--s2);
  }

  .stage {
    height: calc(100% - 76px);
    display: flex;
    align-items: stretch;
    gap: 32px;
    padding: 0 32px 24px;
    max-width: 1240px;
    margin: 0 auto;
  }
  .main {
    flex: 1;
    min-width: 0;
    max-width: 520px;
    margin: 0 auto;
    display: flex;
    flex-direction: column;
    justify-content: center;
    gap: 18px;
    container-type: inline-size;
    container-name: nowmain;
    /* The strip's height, raised where the column has the room (below): the
       visualizer fills whatever its host gives it, and the extra 12 px comes
       out of the free band the auto margins leave, never off the footer. */
    --viz-strip-h: 44px;
  }

  /* The reading columns. `.about` is a raised card (Sillon's material, same
     as the queue's); `.lyrics-col` is deliberately NOT one: in the wide
     desktop player the words float straight on the player's blurred sleeve,
     with no ground, frame or shadow of their own — the way Spotify, Deezer
     and Apple Music's full-screen players show them. The text carries its own
     theme-coloured shadow (Lyrics.svelte, "the separated column"), which is
     what keeps it legible without painting a surface behind it. */
  .lyrics-col,
  .about {
    flex: none;
    min-height: 0;
    display: flex;
    flex-direction: column;
    overflow: hidden;
  }
  .about {
    background: var(--s1);
    border: 1px solid var(--ln);
    border-radius: 24px;
  }
  .lyrics-col {
    width: clamp(250px, 21cqw, 300px);
  }
  .about {
    width: clamp(300px, 19cqw, 360px);
  }
  .col-h {
    flex: none;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    min-height: 56px;
    padding: 16px 18px 8px;
    color: var(--dim);
  }
  /* The floating column's label sits on the same ground as its words: aligned
     to their left edge, and shadowed like them (a card's padding would leave
     the label hanging in the air). */
  .lyrics-col .col-h {
    min-height: 44px;
    padding: 12px 6px 4px;
  }
  .lyrics-col .col-h .label-mono {
    text-shadow:
      0 1px 2px color-mix(in srgb, var(--bg) 72%, transparent),
      0 0 18px color-mix(in srgb, var(--bg) 55%, transparent);
  }
  .lyrics-body {
    flex: 1;
    min-height: 0;
    padding: 0 6px 10px;
  }
  .about .side-body {
    flex: 1;
    min-height: 0;
    padding: 6px 16px 18px;
  }
  .about-body .facts {
    margin: 6px 0 18px;
  }

  .cover {
    position: relative;
    width: min(330px, 46cqh, 100%);
    aspect-ratio: 1 / 1;
    margin: 0 auto;
    flex: none;
  }
  /* The sleeve's halo: the cover's dominant colour in a radial mask, NOT a
     second blurred image — it costs one paint, transitions as a colour, and
     leaves the blurred backdrop the only `filter: blur` in the player. */
  .glow {
    position: absolute;
    inset: -6%;
    border-radius: 28%;
    z-index: -1;
    background: var(--glow-c, transparent);
    -webkit-mask-image: radial-gradient(closest-side, #000 38%, transparent 78%);
    mask-image: radial-gradient(closest-side, #000 38%, transparent 78%);
    opacity: 0.5;
    transition: background-color 600ms cubic-bezier(0.4, 0, 0.2, 1);
    pointer-events: none;
  }
  /* keyed crossfade: old + new overlap during the transition */
  .cover-fade {
    position: absolute;
    inset: 0;
  }
  .cover :global(.cover) {
    box-shadow: 0 30px 70px color-mix(in srgb, var(--bg) 70%, transparent);
  }

  /* current synced lyric line, above the cover (up to 3 lines). Fixed at
     three lines, empty or not, so a line arriving, going away or wrapping
     never moves the cover, the pills or the transport under it. */
  .cur-lyric {
    height: calc(3 * 1.3 * 1.1rem);
    overflow: hidden;
    /* grid stack: the crossfading lines share one cell, centred in the box
       instead of growing it */
    display: grid;
    justify-items: center;
    align-items: center;
  }
  .cur-lyric span {
    grid-area: 1 / 1;
    text-align: center;
    font-family: var(--font-display);
    font-size: 1.1rem;
    line-height: 1.3;
    font-weight: 700;
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 3;
    overflow: hidden;
    color: var(--ac-text);
  }

  .info {
    display: flex;
    align-items: center;
    gap: 12px;
  }
  .txt {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .t {
    /* A button's default inline padding set the title 6 px right of the
       artist line under it. The box is one line of 1: its « g » needs 4 px more. */
    padding: 0 0 4px;
    margin-bottom: -4px;
    font-family: var(--font-display);
    font-size: clamp(24px, 12.6cqi, 44px);
    line-height: 1;
    letter-spacing: -0.03em;
    font-weight: 800;
    text-align: left;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  /* A narrow main column (the player with its queue panel beside it at 641–800)
     cannot hold a title on one line: it wraps to two and the column keeps the
     room. A seven-letter stub was what the one-line rule produced. The strip
     gives way first, as it already does under 820 px of height. */
  @container nowmain (max-width: 460px) {
    .t {
      white-space: normal;
      overflow-wrap: anywhere;
      display: -webkit-box;
      -webkit-box-orient: vertical;
      -webkit-line-clamp: 2;
      line-height: 1.04;
    }
    .viz {
      display: none;
    }
  }
  /* `display: block` is load-bearing: this used to be a <button> and now wraps
     one button per credited artist (each with its own hover), and ellipsis
     doesn't apply to an inline. */
  .a {
    display: block;
    font-size: 18px;
    text-align: left;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .t:hover {
    text-decoration: underline;
  }
  .fav {
    display: grid;
    place-items: center;
    width: 48px;
    height: 48px;
    border-radius: 50%;
    color: var(--dim);
    flex: none;
  }
  .fav:hover {
    background: var(--s2);
    color: var(--tx);
  }
  .fav.on {
    color: var(--hrt);
  }
  .fav.no {
    color: var(--dim);
  }
  .fav.no.on {
    color: var(--tx);
  }

  .pills {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }
  .pills .pill {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    height: 38px;
    padding: 0 16px;
    border-radius: 999px;
    /* The same glass door as the phone's thumb row: a faint tint, the light on
       the top edge, and no filter of its own (a row of pills must not be a row
       of backdrop passes). The ring is inset so the pills' geometry — and the
       44 px targets — stay exactly as measured. */
    background-color: color-mix(in srgb, var(--s1) 30%, transparent);
    background-image: var(--glass-beam-x);
    background-size: 100% 1px;
    background-position: top left;
    background-repeat: no-repeat;
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tx) 10%, transparent);
    color: var(--tx);
    font-size: 14px;
    font-weight: 600;
    white-space: nowrap;
  }
  .pills .pill:hover {
    background-color: var(--glass-hover);
  }

  .seek {
    display: flex;
    align-items: center;
    gap: 12px;
  }
  .time {
    font-family: var(--font-mono);
    font-size: 12px;
    color: var(--dim);
    width: 38px;
    text-align: center;
    font-variant-numeric: tabular-nums;
    flex: none;
  }
  .vol-range {
    --slider-h: 34px;
    width: 96px;
  }
  /* The Flow's steering row (one line in a full column, two when narrow):
     the cover gives up that height so nothing below is pushed off screen
     (test/fullscreen/run.mjs, "Flow" sizes). */
  .flow-steer {
    margin-top: -4px;
  }
  .main.steer .cover {
    width: min(calc(46cqh - 72px), 100%);
  }
  .controls {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 26px;
  }
  .controls button {
    color: var(--tx);
    flex: none;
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
  .controls .pp:hover {
    filter: brightness(1.06);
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
    color: var(--ac-text);
  }

  .viz {
    position: relative;
    width: 100%;
    height: var(--viz-strip-h, 44px);
    flex: none;
    /* NO opacity and NO filter on this box: the strip is a single flat colour
       that must be EXACTLY `--ac-text` (the animation agent's contract), and any
       veil here composites it with the sleeve behind (measured `#a9cd33` for
       `#d2ff3c` on Encre at 0.9). The bars' own transparency is the scene's. */
  }
  /* Taller bars where the column can pay for them: 56 px from 880 px of window
     height without a Flow, and only from 1060 with one, whose steering row
     already takes the band (measured: 900/880 is the fixed rows' budget, and
     with Flow the footer still leaves the bottom padding at 1040). Below those
     the strip keeps 44 px, and under 821 px it is not drawn at all. */
  @container deck (min-height: 880px) {
    .main:not(.steer) {
      --viz-strip-h: 56px;
    }
  }
  @container deck (min-height: 1060px) {
    .main.steer {
      --viz-strip-h: 56px;
    }
  }
  /* The strip lives in the empty band between the transport and the footer
     instead of hugging the controls: the flexible auto margins put it in the
     middle of that band, footer on the bottom edge. Only when the strip is
     actually drawn (the ± and the bars are one setting) and only while the
     height query leaves the band room — below that the strip is hidden. */
  @container deck (min-height: 821px) {
    .main.strip > .cur-lyric,
    .main.strip .viz {
      margin-top: auto;
    }
    .main.strip .viz {
      margin-bottom: auto;
    }
  }
  /* Above the blurred cover and its scrim, below the stage: the backdrop
     becomes the animation instead of competing with it. */
  .viz-full {
    position: absolute;
    inset: 0;
    pointer-events: none;
  }

  .footer {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
  }
  .vol {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .footer .sm {
    color: var(--dim);
    display: grid;
    place-items: center;
    width: 34px;
    height: 34px;
  }
  .footer .sm:hover {
    color: var(--tx);
  }
  .tools {
    display: flex;
    align-items: center;
    gap: 6px;
  }

  /* right: the raised card (Sillon §7). Tier 1 of the ladder — a tint over the
     blurred sleeve, no filter of its own — with the liquid finish: the light on
     its top edge, its dark rim below, and one shadow with thickness. */
  .side {
    --qh-x: 12px;
    width: clamp(300px, 34cqw, 360px);
    flex: none;
    display: flex;
    flex-direction: column;
    background-color: var(--glass-bg);
    background-image: var(--glass-beam-x), var(--glass-rim-x);
    background-size: 100% 1px, 100% 1px;
    background-position: top left, bottom left;
    background-repeat: no-repeat, no-repeat;
    border: 1px solid var(--glass-border);
    border-radius: 24px;
    box-shadow: var(--glass-shadow);
    --ln: var(--glass-border);
    overflow: hidden;
  }
  .tabs {
    display: flex;
    gap: 6px;
    padding: 16px 16px 8px;
  }
  .tabs button {
    white-space: nowrap;
    height: 32px;
    padding: 0 14px;
    border-radius: 999px;
    color: var(--dim);
    font-weight: 600;
    font-size: 0.84rem;
    /* P11/I3: the active pill is a colour change, not a moving indicator. */
    transition: background-color var(--dur-instant), color var(--dur-instant);
  }
  .tabs button:hover {
    color: var(--tx);
  }
  .tabs button.active {
    background: var(--ac);
    color: var(--onac);
    /* An accent control on glass wears the same top hairline as the material
       around it (app.css, "the liquid finish"), or it reads as a sticker. */
    box-shadow:
      inset 0 1px 0 var(--glass-hi),
      inset 0 -1px 0 color-mix(in srgb, var(--glass-lo) 60%, transparent);
  }
  @media (pointer: coarse) {
    .tabs button {
      height: 44px;
    }
  }
  .side-body {
    flex: 1;
    overflow-y: auto;
    padding: 6px 12px 16px;
    min-height: 0;
  }
  .side-body:focus-visible {
    outline: 2px solid var(--ac-text);
    outline-offset: -2px;
  }
  .queue {
    margin: 0;
    padding: 0;
    color: var(--tx);
    /* A hover is a step of the same material (QueueList's own contract). */
    --ql-hover: var(--glass-hover);
    --ql-ghost: var(--glass-bg-2);
  }

  /* À propos: what the track IS, in six labelled cells (three across, two
     down — a 340 px panel has no room for six stacked lines), then the one
     action it invites, then the long reading under it (credits, the artist,
     the similar titles). */
  .facts {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 6px 14px;
    margin: 6px 4px 18px;
  }
  .fact {
    display: flex;
    align-items: flex-start;
    gap: 8px;
    min-width: 0;
    line-height: 1.5;
  }
  .fact .label-mono {
    flex: none;
    width: 52px;
    font-size: 10px;
    letter-spacing: 0.06em;
  }
  .fact .v {
    display: block;
    font-size: 12.5px;
    color: var(--tx);
    min-width: 0;
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }
  .fact .v.mono {
    font-size: 12px;
  }
  .ellipsis {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  @container deck (min-width: 1200px) {
    /* Three columns: the sleeve column, the player, the queue. The row is
       centred in a wider stage; the queue card keeps its full width so its
       rows stay readable, and the player takes what is left (still > 470 px
       at 1200, its full 520 from 1244). */
    .stage {
      max-width: 1440px;
      gap: 24px;
      justify-content: center;
    }
  }
  @container deck (min-width: 1600px) {
    /* Four columns: the facts get their own card to the right of the queue. */
    .stage {
      max-width: 1720px;
    }
    .lyrics-col {
      width: clamp(280px, 18cqw, 340px);
    }
  }
  @container deck (max-width: 900px) {
    .stage {
      gap: 20px;
      padding: 0 20px 20px;
    }
    .controls {
      gap: 18px;
    }
    .tabs {
      gap: 2px;
      padding: 12px 12px 6px;
    }
    .tabs button {
      padding: 0 10px;
    }
  }
  /* The Flow's steering row is 92 px high in the player (the Genres door, the
     two feedback chips and the energy wrap onto two lines), against 40 px for
     the old row. At 900 px high the row and the 44 px strip together push the
     footer off the screen — measured at 1440x900: footer 879-913 in a 900 px
     window. The strip is decoration, the row and the footer are not: the bars
     yield whenever the Flow is live and the window is under 950 px high.
     1920x1080 keeps them; 1440x900 without Flow keeps them too. */
  @container deck (max-height: 949px) {
    .main.steer .viz {
      display: none;
    }
  }
  /* A narrow window keeps the full layout (the programs this runs in have both
     dimensions): the sleeve gives up width before the named pills wrap into a
     third line. */
  @container deck (max-width: 1100px) {
    .cover,
    .main.steer .cover {
      width: min(280px, 46cqh, 100%);
    }
  }
  /* Short viewports: the fixed-height rows below the sleeve (pills, controls,
     visualizer, volume/tools footer) can still overflow and get clipped.
     Degrade gracefully — the visualizer first, then spacing, then the cover —
     so the transport is never the thing that disappears (swept at nine sizes
     by test/fullscreen/run.mjs). */
  @container deck (max-height: 820px) {
    .main {
      gap: 14px;
    }
    .viz {
      display: none;
    }
    .cover {
      width: min(330px, 38cqh, 100%);
    }
    .main.steer .cover {
      width: min(calc(38cqh - 72px), 100%);
    }
  }
  @container deck (max-height: 700px) {
    .stage {
      padding: 0 24px 16px;
    }
    .main {
      gap: 10px;
    }
    .cover,
    .main.steer .cover {
      width: min(30cqh, 100%);
    }
    .t {
      font-size: 32px;
    }
    .a {
      font-size: 16px;
    }
    .controls {
      gap: 18px;
    }
    .controls .pp {
      width: 56px;
      height: 56px;
    }
    .pills .pill {
      height: 34px;
      font-size: 13px;
    }
    .footer {
      gap: 8px;
    }
  }
  @container deck (max-height: 600px) {
    header {
      padding: 10px 20px;
    }
    .stage {
      height: calc(100% - 64px);
      padding: 0 20px 12px;
    }
    .main {
      gap: 8px;
    }
    .cover,
    .main.steer .cover {
      width: min(24cqh, 100%);
    }
    .t {
      font-size: 26px;
    }
    .a {
      font-size: 15px;
    }
    .vol-range {
      width: 72px;
    }
  }
  @container nowmain (max-width: 320px) {
    .controls {
      gap: 12px;
    }
  }
  /* -- a big screen -----------------------------------------------------------
     The sleeve and the player's column grow with the box instead of leaving a
     330 px stamp in the middle of 1 440; a very wide one gives the words, the
     queue and the facts their share too. */
  @container deck (min-width: 1200px) and (min-height: 1100px) {
    .main {
      max-width: 620px;
      gap: 22px;
    }
    .cover {
      width: min(560px, 42cqh, 100%);
    }
    .main.steer .cover {
      width: min(560px, calc(42cqh - 72px), 100%);
    }
  }
  @container deck (min-width: 1680px) {
    .stage {
      max-width: 1880px;
    }
    .about {
      width: 400px;
    }
  }
  @container deck (min-width: 2100px) {
    .stage {
      max-width: 2280px;
      gap: 40px;
    }
    .lyrics-col,
    .about {
      width: 440px;
    }
    .side {
      width: 460px;
    }
  }
  /* -- docked, one column -------------------------------------------------------
     The sleeve and the transport over the queue, which takes the rest of the
     height: a player beside the page, not a small copy of the full screen. */
  @container deck (max-width: 759px) {
    .docked header {
      padding: 12px 16px 8px;
    }
    .docked .stage {
      height: calc(100% - 64px);
      flex-direction: column;
      gap: 18px;
      padding: 0 16px 16px;
    }
    .docked .main {
      flex: none;
      width: 100%;
      max-width: 460px;
      gap: 14px;
      padding: 0 8px;
    }
    .docked .cur-lyric,
    .docked .main .viz {
      display: none;
    }
    .docked .cover,
    .docked .main.steer .cover {
      width: min(300px, 27cqh, 100%);
    }
    .docked .t {
      font-size: 26px;
    }
    .docked .a {
      font-size: 16px;
    }
    .docked .pills .pill {
      flex: 1;
      justify-content: center;
      height: 36px;
      padding: 0 10px;
      font-size: 13px;
    }
    .docked .side {
      flex: 1;
      width: 100%;
      min-height: 0;
      border-radius: 20px;
    }
  }
  /* The narrowest desktop player (641–700 px, its queue panel beside it): the
     footer wraps to two rows, so the column's own gaps give the height back. */
  @container deck (max-width: 700px) {
    .main {
      gap: 14px;
    }
  }
</style>
