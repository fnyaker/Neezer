<script>
  // The public, read-only view of a shared playlist link: whoever holds the
  // token — no account, no session — sees the playlist and plays the titles the
  // owner archived. No app shell, no global player: the page owns its <audio>
  // and its queue, streams Opus from the capability URLs under
  // /api/shared/playlist/<token>/, and carries the same three things the public
  // TRACK page does (neezer/webui/trackshare.py), with the same model:
  //   - loudness normalisation, « Élevée » by default (lib/audio/loudness.js,
  //     a static gain per title from its `gain`, none when it is unknown);
  //   - a volume that works on iPhone too (a GainNode, lib/audio/publicchain.js);
  //   - « Télécharger » per title and for the one playing (an MP3 320 tagged
  //     from the row, `share.public_download` on the server), when the admin
  //     allows it (`download` in the payload).
  // The level, the volume and the mute are remembered on the device and shared
  // with the track page.
  import Slider from "../components/Slider.svelte";
  import { onDestroy, onMount, tick } from "svelte";
  import { api } from "../lib/api.js";
  import { counted, duration as fmtDuration } from "../lib/format.js";
  import Icon from "../components/Icon.svelte";
  import Cover from "../components/Cover.svelte";
  import { fadeIn } from "../lib/motion.js";
  import { paletteFor } from "../lib/coverpalette.js";
  import { levelFactor } from "../lib/color.js";
  import { vivify } from "../lib/vibrance.js";
  import { loadFormats } from "../lib/shareformats.js";
  import { NORM_LEVELS } from "../lib/audio/loudness.js";
  import {
    LEVEL_LABELS,
    createPublicChain,
    failureText,
    loadChoices,
    probe,
    saveChoices,
  } from "../lib/audio/publicchain.js";

  export let token = "";

  // The public stream's Opus rate: the phone-on-a-train compromise the track
  // page uses (a 4-minute FLAC is ~30 MB, its Opus 128 ~4 MB).
  const QUALITY = "OPUS_128";
  // Safari plays Ogg Opus only from 18.4: an older iPhone is sent AAC, and a link
  // measured fast enough the archived file (lib/shareformats.js, once it is here).
  let formats = null;
  let format = QUALITY; // what the element was last given
  let refused = {}; // the kinds that failed for the current title
  let prepared = ""; // the next title already asked for
  const best = () => {
    if (!formats) return QUALITY;
    const f = formats.pick("FLAC", refused);
    return f === "FLAC" ? f : formats.pick(QUALITY, refused);
  };

  let phase = "loading"; // loading | ready | missing | failed
  let loadError = null;
  let data = null; // { playlist, tracks, download }
  let barH = 0; // the player bar's height: the list keeps its last row above it
  let queue = []; // the streamable tracks, in list order
  // A public link may hold thousands of titles: paint a first slice and let the
  // person ask for more, so the DOM and the cover queue never mount 4 000 rows
  // on a phone. The queue still uses ALL streamable titles.
  const SLICE = 100;
  let shown = SLICE;
  $: visibleTracks = data ? data.tracks.slice(0, shown) : [];
  $: moreTracks = !!(data && data.tracks.length > shown);
  let seq = []; // playback order: indices into `queue`
  let pos = -1; // position in `seq`
  let playing = false;
  let busy = false;
  let shuffleOn = false;
  let started = false; // the element holds this title's src
  let off = 0; // seconds the current src starts at (a `?start=` slice)
  let posTime = 0;
  let seekVal = 0;
  let dragging = false;
  let audio;
  let chain = null;
  let { level, volume, muted } = loadChoices();
  let menuOpen = false;
  let menuEl;
  let normBtn;
  let toast = null; // { text, retry }
  let toastTimer = 0;
  let doneMid = ""; // the row whose download just started
  let doneTimer = 0;
  let tint = null; // the cover's dominant colour, once read
  let bright = 1;
  let boost = 1; // the saturation a dull sleeve lacks (lib/vibrance.js)
  let groundReady = false;

  $: queueMap = new Map(queue.map((t, i) => [t, i]));
  $: if (data) document.title = `${data.playlist.title} · Neezer`;
  $: current = pos >= 0 && seq[pos] !== undefined ? queue[seq[pos]] : null;
  $: total = current ? Number(current.duration) || 0 : 0;
  $: if (!dragging) seekVal = total ? Math.min(1000, Math.round((1000 * posTime) / total)) : 0;
  $: currentTitle = current ? current.title : "";
  $: currentArtist = current ? current.display_artist || current.artist?.name || "" : "";
  $: canDownload = !!data?.download;
  $: nbLabel = data ? counted(data.playlist.nb_tracks, "titre") : "";
  $: totalLabel = data ? listLength(data.tracks) : "";
  $: volPct = Math.round((muted ? 0 : volume) * 100);
  $: if (data?.playlist?.cover) readGround(data.playlist.cover);

  function listLength(tracks) {
    const s = tracks.reduce((n, t) => n + (Number(t.duration) || 0), 0);
    const h = Math.floor(s / 3600);
    const m = Math.round((s % 3600) / 60);
    return h ? `${h} h ${String(m).padStart(2, "0")} min` : `${m} min`;
  }

  let groundFor = "";
  function readGround(url) {
    if (url === groundFor) return;
    groundFor = url;
    paletteFor(url).then((p) => {
      if (!p || url !== groundFor) return;
      tint = vivify(p.dominant);
      bright = levelFactor(p.average);
      boost = p.boost;
    });
  }

  async function load() {
    phase = "loading";
    loadError = null;
    try {
      const d = await api.sharedPlaylist(token);
      data = d;
      queue = d.tracks.filter((t) => t.streamable);
      shown = SLICE;
      phase = "ready";
    } catch (e) {
      loadError = e;
      phase = e?.status === 404 ? "missing" : "failed";
    }
  }

  onMount(() => {
    load();
    loadFormats().then((f) => {
      if (!f || !audio) return;
      f.init(audio);
      formats = f;
      if (f.mayMeasure()) f.measure("/api/shared/probe");
    });
    window.addEventListener("keydown", onKey);
    document.addEventListener("visibilitychange", onVisible);
    document.addEventListener("click", onDocClick);
  });
  onDestroy(() => {
    if (typeof window === "undefined") return;
    window.removeEventListener("keydown", onKey);
    document.removeEventListener("visibilitychange", onVisible);
    document.removeEventListener("click", onDocClick);
    clearTimeout(toastTimer);
    clearTimeout(doneTimer);
  });

  const base = () => `/api/shared/playlist/${encodeURIComponent(token)}`;
  function streamUrl(mid, at = 0, q = format) {
    const start = at > 0.5 ? `&start=${at.toFixed(2)}` : "";
    return `${base()}/stream/${encodeURIComponent(mid)}?q=${q}${start}`;
  }
  /** Whether an AAC or MP3 file is there: "ready", "wait" or "failed". */
  async function ready(mid, q) {
    try {
      return (await (await fetch(`${streamUrl(mid, 0, q)}&ready=1`)).json()).ready;
    } catch {
      return "wait";
    }
  }
  /** A whole file is encoded before it is played: asked for until it is there. */
  async function whole(t, q, at) {
    for (let n = 0; n < 90; n++) {
      const r = await ready(t.mid, q);
      if (!started || current !== t || format !== q) return;
      if (r === "ready") return give(t, at), startPlayback();
      if (r === "failed") break;
      await new Promise((f) => setTimeout(f, 1000));
      if (!started || current !== t || format !== q) return;
    }
    refused = { ...refused, [formats.kind(q)]: 1 };
    setSrc(t, at);
    startPlayback();
  }
  const downloadUrl = (mid) => `${base()}/download/${encodeURIComponent(mid)}`;

  function ensureChain() {
    if (!chain) chain = createPublicChain(audio);
    chain.ensure();
    chain.wake();
  }
  function applyLevel(snap = false) {
    if (!chain) chain = createPublicChain(audio);
    chain.apply({ gainDb: current ? current.gain ?? null : null, level, volume, muted }, snap);
  }

  function setSrc(t, at) {
    started = true;
    format = best() || QUALITY;
    if (!formats?.whole(format)) return give(t, at);
    off = at;
    audio.removeAttribute("src");
    whole(t, format, at);
  }
  function give(t, at) {
    // The whole file seeks by byte range, so it never starts at a slice.
    const slice = format.startsWith("OPUS");
    off = slice && at > 0.5 ? at : 0;
    audio.src = streamUrl(t.mid, off);
    audio.load();
    if (!slice && at > 0.5) {
      audio.addEventListener("loadedmetadata", () => (audio.currentTime = at), { once: true });
    }
  }
  /** Half a minute before the end, the next title's file is asked for. */
  function prepareNext() {
    const t = queue[seq[pos + 1]];
    if (!t || prepared === t.mid || !(total - posTime < 30) || !formats?.whole(format)) return;
    prepared = t.mid;
    ready(t.mid, format);
  }

  async function playSeq(p, at = 0) {
    if (!queue.length || p < 0 || p >= seq.length) return;
    pos = p;
    refused = {};
    hideToast();
    await tick(); // `current` is the new title before its gain is set
    ensureChain();
    applyLevel(true); // a static gain: the title starts at its own level
    setSrc(queue[seq[p]], at);
    posTime = off;
    busy = true;
    startPlayback();
    updateSession();
  }

  function startPlayback() {
    if (!audio.getAttribute("src")) return; // still being encoded (whole)
    const p = audio.play();
    if (p && p.catch)
      p.catch((e) => {
        if (e?.name === "NotAllowedError") busy = false;
      });
  }

  function order(shuffle) {
    const idx = queue.map((_, i) => i);
    if (!shuffle) return idx;
    // Fisher–Yates: every order equally likely (a sort on a random comparator
    // is not).
    for (let i = idx.length - 1; i > 0; i--) {
      const j = Math.floor(Math.random() * (i + 1));
      [idx[i], idx[j]] = [idx[j], idx[i]];
    }
    return idx;
  }

  function playAll() {
    shuffleOn = false;
    seq = order(false);
    playSeq(0);
  }

  function shufflePlay() {
    if (!queue.length) return;
    shuffleOn = true;
    seq = order(true);
    playSeq(0);
  }

  function toggleRow(t) {
    if (!t.streamable) return;
    const qi = queueMap.get(t);
    if (qi === undefined) return;
    if (pos >= 0 && seq[pos] === qi) {
      togglePlay();
      return;
    }
    if (!seq.length) seq = order(false);
    playSeq(seq.indexOf(qi));
  }

  function togglePlay() {
    if (!current) {
      if (queue.length) playAll();
      return;
    }
    ensureChain();
    if (!started) {
      setSrc(current, posTime);
      busy = true;
      startPlayback();
      return;
    }
    if (playing) audio.pause();
    else {
      hideToast();
      startPlayback();
    }
  }

  function next() {
    if (pos >= 0 && pos < seq.length - 1) {
      playSeq(pos + 1);
      return;
    }
    // The end of the list: stop on the last title, ready to play it again.
    audio.pause();
    started = false;
    off = 0;
    posTime = 0;
    busy = false;
  }

  function prev() {
    if (!current) return;
    if (posTime - 3 > 0 || pos <= 0) {
      seekTo(0);
      return;
    }
    playSeq(pos - 1);
  }

  function nowTime() {
    return started ? off + (audio.currentTime || 0) : posTime;
  }

  function seekable(r) {
    // A stream still being encoded has no length: Chrome reports it seekable
    // from 0 to Infinity, and setting `currentTime` past what arrived stalls
    // the element for good (measured: readyState 1, nothing more downloaded).
    // Then only the bytes already here can be seeked in place.
    const s = Number.isFinite(audio.duration) ? audio.seekable : audio.buffered;
    for (let i = 0; i < s.length; i++) if (s.start(i) <= r && r <= s.end(i)) return true;
    return false;
  }

  function seekTo(T) {
    if (!current) return;
    T = Math.max(0, total ? Math.min(T, total - 0.25) : T);
    if (!started) {
      posTime = T;
      return;
    }
    const r = T - off;
    if (r >= 0 && seekable(r)) audio.currentTime = r;
    else {
      // A stream still being encoded has no byte ranges: ask the server to
      // encode from there (its seek slice) instead of replaying from 0.
      const go = playing || busy;
      setSrc(current, T);
      if (go) {
        busy = true;
        startPlayback();
      }
    }
    posTime = T;
    updatePosition(true);
  }

  function onTime() {
    posTime = nowTime();
    if (audio.currentTime > 1) formats?.played(format);
    prepareNext();
    updatePosition(false);
  }

  function onSeekInput(e) {
    dragging = true;
    seekVal = e.detail;
  }

  function onSeekChange(e) {
    dragging = false;
    seekTo((e.detail / 1000) * total);
  }

  function onVolume(e) {
    volume = e.detail / 100;
    muted = false;
    applyLevel();
  }
  function onVolumeDone() {
    saveChoices({ volume, muted });
  }
  function toggleMute() {
    if (!volume) {
      volume = 0.5;
      muted = false;
    } else muted = !muted;
    applyLevel();
    saveChoices({ volume, muted });
  }

  async function openMenu() {
    menuOpen = !menuOpen;
    if (menuOpen) {
      await tick();
      menuEl?.querySelector("[aria-checked=true]")?.focus();
    }
  }
  function chooseLevel(l) {
    level = l;
    saveChoices({ level });
    // The one mid-title change the static-gain rule allows: the person asked.
    applyLevel();
    menuOpen = false;
    normBtn?.focus();
  }
  function onMenuKey(e) {
    const items = [...menuEl.querySelectorAll("button")];
    const i = items.indexOf(document.activeElement);
    if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      items[(i + (e.key === "ArrowDown" ? 1 : items.length - 1)) % items.length].focus();
    } else if (e.key === "Escape") {
      menuOpen = false;
      normBtn?.focus();
    }
  }
  function onDocClick(e) {
    if (menuOpen && menuEl && !menuEl.contains(e.target) && !normBtn?.contains(e.target)) menuOpen = false;
  }

  function showToast(text, retry) {
    clearTimeout(toastTimer);
    toast = { text, retry };
    if (!retry) toastTimer = setTimeout(hideToast, 4200);
  }
  function hideToast() {
    clearTimeout(toastTimer);
    toast = null;
  }

  async function onAudioError() {
    if (!started) return;
    const url = audio.currentSrc || (current ? streamUrl(current.mid, off) : "");
    const at = nowTime();
    playing = false;
    busy = false;
    started = false;
    posTime = at;
    const r = await probe(url);
    if (r.ok && formats) {
      // The server gives it and this browser refuses it: the next format.
      formats.failed(format);
      refused = { ...refused, [formats.kind(format)]: 1 };
      if (best()) {
        setSrc(current, at);
        busy = true;
        return startPlayback();
      }
    }
    const why = failureText(r.ok ? 200 : r.status, r.retryAfter);
    showToast(why.text, why.retry);
  }

  function retryPlay() {
    hideToast();
    togglePlay();
  }

  async function download(t) {
    if (!t || !canDownload) return;
    const url = downloadUrl(t.mid);
    const r = await probe(url);
    if (!r.ok) {
      const why = failureText(r.status, r.retryAfter);
      showToast(why.text, false);
      return;
    }
    const a = document.createElement("a");
    a.href = url;
    a.download = "";
    a.rel = "noopener";
    document.body.appendChild(a);
    a.click();
    a.remove();
    clearTimeout(doneTimer);
    doneMid = t.mid;
    doneTimer = setTimeout(() => (doneMid = ""), 2600);
  }

  // -- the lock screen and the headset keys (Media Session API) --------------
  const session = typeof navigator !== "undefined" ? navigator.mediaSession : null;
  let lastPos = 0;
  function updateSession() {
    if (!session || !current) return;
    try {
      // eslint-disable-next-line no-undef
      session.metadata = new MediaMetadata({
        title: current.title || "",
        artist: currentArtist,
        album: current.album?.title || data?.playlist?.title || "",
        artwork: current.cover ? [{ src: current.cover, sizes: "500x500", type: "image/jpeg" }] : [],
      });
    } catch {
      /* no MediaMetadata here */
    }
  }
  function updatePosition(force) {
    if (!session?.setPositionState || !total) return;
    const t = Date.now();
    if (!force && t - lastPos < 900) return;
    lastPos = t;
    try {
      session.setPositionState({ duration: total, position: Math.min(posTime, total), playbackRate: 1 });
    } catch {
      /* a position past a stale duration: the next tick fixes it */
    }
  }
  $: if (session) session.playbackState = playing ? "playing" : current ? "paused" : "none";
  onMount(() => {
    if (!session) return;
    const handlers = {
      play: togglePlay,
      pause: togglePlay,
      previoustrack: prev,
      nexttrack: next,
      seekto: (e) => seekTo(e.seekTime),
      seekbackward: (e) => seekTo(nowTime() - (e.seekOffset || 10)),
      seekforward: (e) => seekTo(nowTime() + (e.seekOffset || 10)),
    };
    for (const [k, h] of Object.entries(handlers)) {
      try {
        session.setActionHandler(k, h);
      } catch {
        /* an action this browser does not know */
      }
    }
  });

  function onVisible() {
    if (!document.hidden && playing && chain) chain.wake();
  }

  function onKey(e) {
    if (phase !== "ready" || e.ctrlKey || e.metaKey || e.altKey) return;
    const tag = e.target?.tagName;
    const inRange = tag === "INPUT";
    if (menuOpen) return; // the menu's own keys
    if ((e.key === " " || e.key === "k") && tag !== "BUTTON" && tag !== "A") {
      e.preventDefault();
      togglePlay();
    } else if (!inRange && (e.key === "ArrowLeft" || e.key === "ArrowRight") && current) {
      e.preventDefault();
      seekTo(nowTime() + (e.key === "ArrowLeft" ? -5 : 5));
    } else if (!inRange && (e.key === "ArrowUp" || e.key === "ArrowDown")) {
      e.preventDefault();
      volume = Math.max(0, Math.min(1, Math.round(volume * 20 + (e.key === "ArrowUp" ? 1 : -1)) / 20));
      muted = false;
      applyLevel();
      saveChoices({ volume, muted });
    } else if (e.key === "m") toggleMute();
    else if (e.key === "N") next();
    else if (e.key === "P") prev();
  }

  const isCurrent = (t, c) => c === t;
</script>

<div
  class="page"
  style={`--pl-tint:${tint ? `rgb(${tint[0]} ${tint[1]} ${tint[2]} / 0.55)` : "transparent"};--pl-bright:${bright.toFixed(2)};--pl-boost:${boost.toFixed(2)}`}
>
  {#if data?.playlist?.cover}
    <div class="ground" class:on={groundReady} aria-hidden="true">
      <img src={data.playlist.cover} alt="" on:load={() => (groundReady = true)} />
    </div>
  {/if}
  <div class="scrim" aria-hidden="true"></div>

  <header class="top">
    <span class="brand"><span class="disc"></span>Neezer</span>
  </header>

  {#if phase === "loading"}
    <div class="center" aria-busy="true">
      <span class="spinner" data-motion="status" aria-label="Chargement"></span>
    </div>
  {:else if phase === "missing"}
    <div class="center msg" in:fadeIn>
      <span class="mark dead"></span>
      <h1>Ce lien n’est plus valide</h1>
      <p class="muted">Révoqué ou expiré.</p>
    </div>
  {:else if phase === "failed"}
    <div class="center msg" in:fadeIn>
      <span class="mark"><Icon name="cloudOff" size={30} /></span>
      <h1>Chargement impossible.</h1>
      <p class="muted">
        {loadError?.status === 0 || loadError?.offline ? "Pas de connexion au serveur." : "Le serveur ne répond pas pour l’instant."}
      </p>
      <button class="btn btn-primary" on:click={load}>Réessayer</button>
    </div>
  {:else}
    <main class="body" class:playing-bar={!!current} style:--barh={barH ? `${barH}px` : null} in:fadeIn>
      <section class="hero">
        <div class="cover">
          <Cover src={data.playlist.cover} kind="playlist" eager />
        </div>
        <div class="meta">
          <p class="kicker">Playlist</p>
          <h1>{data.playlist.title}</h1>
          {#if data.playlist.description}
            <p class="desc">{data.playlist.description}</p>
          {/if}
          <p class="by">
            {#if data.playlist.owner}<strong>{data.playlist.owner}</strong><span class="sep" aria-hidden="true">·</span>{/if}<span>{nbLabel}</span>{#if data.tracks.length}<span class="sep" aria-hidden="true">·</span><span>{totalLabel}</span>{/if}
          </p>
          <div class="actions">
            <button class="btn btn-primary big" on:click={playAll} disabled={!queue.length}>
              <Icon name="play" size={18} />
              Lire
            </button>
            <button class="btn btn-ghost big" class:on={shuffleOn} aria-pressed={shuffleOn} on:click={shufflePlay} disabled={!queue.length}>
              <Icon name="shuffle" size={18} />
              Mélanger
            </button>
          </div>
          {#if !queue.length && data.tracks.length}
            <p class="note">Aucun titre n’est sur le serveur pour l’instant.</p>
          {/if}
        </div>
      </section>

      {#if data.tracks.length}
        <ol class="tracks">
          <!-- Keyed by POSITION: `mid` names the track, and a playlist may hold
               the same title twice — two equal keys make Svelte throw, in
               production too. The list only ever grows at its end. -->
          {#each visibleTracks as t, i (i)}
            <li class:current={isCurrent(t, current)} class:off={!t.streamable}>
              {#if t.streamable}
                <button
                  class="row"
                  on:click={() => toggleRow(t)}
                  aria-label={isCurrent(t, current) && playing ? `Pause : ${t.title}` : `Lire : ${t.title}`}
                  aria-current={isCurrent(t, current) ? "true" : undefined}
                >
                  <span class="num">{i + 1}</span>
                  <span class="tcover">
                    <Cover src={t.cover} kind="track" />
                    <span class="glyph">
                      {#if isCurrent(t, current) && playing}
                        <span class="eq" aria-hidden="true"><i></i><i></i><i></i></span>
                      {:else}
                        <Icon name="play" size={16} />
                      {/if}
                    </span>
                  </span>
                  <span class="names">
                    <span class="tt">{t.title}</span>
                    <span class="aa">{t.display_artist || t.artist?.name || ""}</span>
                  </span>
                  <span class="dur">{fmtDuration(t.duration)}</span>
                </button>
                {#if canDownload}
                  <button
                    class="rowdl"
                    class:done={doneMid === t.mid}
                    on:click={() => download(t)}
                    aria-label={`Télécharger : ${t.title}`}
                  >
                    <span class="ic a"><Icon name="download" size={18} /></span>
                    <span class="ic b"><Icon name="check" size={18} /></span>
                  </button>
                {/if}
              {:else}
                <div class="row off">
                  <span class="num">{i + 1}</span>
                  <span class="tcover">
                    <Cover src={t.cover} kind="track" />
                  </span>
                  <span class="names">
                    <span class="tt">{t.title}</span>
                    <span class="aa"><span class="why">Non archivé&nbsp;·&nbsp;</span>{t.display_artist || t.artist?.name || ""}</span>
                  </span>
                  <span class="chip">Non archivé</span>
                  <span class="dur">{fmtDuration(t.duration)}</span>
                </div>
                {#if canDownload}<span class="rowdl-gap" aria-hidden="true"></span>{/if}
              {/if}
            </li>
          {/each}
        </ol>
        {#if moreTracks}
          <div class="more">
            <button class="btn btn-ghost" on:click={() => (shown += SLICE)}>
              Afficher les {Math.min(SLICE, data.tracks.length - shown)} titres suivants
            </button>
            <span class="count">{shown} sur {data.tracks.length}</span>
          </div>
        {/if}
      {:else}
        <p class="empty">Cette playlist ne contient aucun titre.</p>
      {/if}

      <footer class="bar" class:on={current} aria-label="Lecteur" bind:offsetHeight={barH}>
        <div class="now">
          <span class="ncover">{#if current}<Cover src={current.cover} kind="track" />{/if}</span>
          <span class="nnames">
            <span class="nt">{currentTitle}</span>
            <span class="na">{currentArtist}</span>
          </span>
        </div>
        <div class="ctrl">
          <button class="ib" on:click={prev} aria-label="Titre précédent" disabled={!current}>
            <Icon name="prev" size={20} />
          </button>
          <button
            class="play"
            class:busy
            data-s={playing ? "on" : "off"}
            on:click={togglePlay}
            aria-label={playing ? "Mettre en pause" : "Lire"}
          >
            <span class="pi ip"><Icon name="play" size={22} /></span>
            <span class="pi pz"><Icon name="pause" size={22} /></span>
          </button>
          <button class="ib" on:click={next} aria-label="Titre suivant" disabled={!current || pos >= seq.length - 1}>
            <Icon name="next" size={20} />
          </button>
        </div>
        <div class="prog">
          <span class="t">{fmtDuration(dragging ? (seekVal / 1000) * total : posTime)}</span>
          <Slider
            max={1000}
            step={1}
            value={seekVal}
            live
            on:input={onSeekInput}
            on:change={onSeekChange}
            label="Position"
            text={(v) => fmtDuration((v / 1000) * total)}
          />
          <span class="t">{fmtDuration(total)}</span>
        </div>
        <div class="tools">
          <button class="ib" on:click={toggleMute} aria-label={muted ? "Rétablir le son" : "Couper le son"}>
            <Icon name={muted || !volume ? "mute" : "volume"} size={19} />
          </button>
          <div class="vol">
            <Slider
              max={100}
              step={1}
              value={volPct}
              on:input={onVolume}
              on:change={onVolumeDone}
              label="Volume"
              text={(v) => `${v} %`}
            />
          </div>
          <div class="lvl">
            <button
              class="chip-btn"
              bind:this={normBtn}
              on:click|stopPropagation={openMenu}
              aria-haspopup="menu"
              aria-expanded={menuOpen}
              aria-label={`Normalisation : ${LEVEL_LABELS[level]}`}
            >
              <Icon name="gauge" size={18} />
              <span class="lbl">{LEVEL_LABELS[level]}</span>
            </button>
            <div class="menu" class:open={menuOpen} role="menu" tabindex="-1" aria-label="Normalisation" bind:this={menuEl} on:keydown={onMenuKey}>
              <p class="mh" aria-hidden="true">Normalisation</p>
              {#each NORM_LEVELS as l}
                <button role="menuitemradio" aria-checked={level === l} tabindex={menuOpen ? 0 : -1} on:click={() => chooseLevel(l)}>
                  {LEVEL_LABELS[l]}
                  <span class="tick"><Icon name="check" size={17} /></span>
                </button>
              {/each}
            </div>
          </div>
          {#if canDownload}
            <button
              class="ib dlnow"
              class:done={current && doneMid === current.mid}
              on:click={() => download(current)}
              aria-label="Télécharger ce titre"
              disabled={!current}
            >
              <span class="ic a"><Icon name="download" size={19} /></span>
              <span class="ic b"><Icon name="check" size={19} /></span>
            </button>
          {/if}
        </div>
      </footer>
    </main>
  {/if}

  <div class="toast" class:on={!!toast} role="status" aria-live="polite">
    <span>{toast?.text || ""}</span>
    {#if toast?.retry}
      <button on:click={retryPlay}>Réessayer</button>
    {/if}
  </div>

  <!-- svelte-ignore a11y-media-has-caption -->
  <audio
    bind:this={audio}
    preload="none"
    on:ended={next}
    on:timeupdate={onTime}
    on:play={() => {
      playing = true;
      chain?.wake();
    }}
    on:playing={() => (busy = false)}
    on:waiting={() => (busy = true)}
    on:pause={() => {
      playing = false;
      busy = false;
    }}
    on:error={onAudioError}
  ></audio>
</div>

<style>
  .page {
    position: fixed;
    inset: 0;
    overflow-y: auto;
    background: var(--bg);
    color: var(--tx);
    font-family: var(--font-body);
    isolation: isolate;
  }
  /* The app's ground (components/GlobalBackdrop.svelte), on this page's own
     cover: the sleeve blurred, held to the brightness band (lib/color.js), its
     dominant colour as a tint, under the theme's scrim. The image fades in
     once decoded and the tint once read: nothing pops. */
  .ground,
  .scrim {
    position: fixed;
    inset: 0;
    z-index: -1;
    pointer-events: none;
  }
  .ground {
    overflow: hidden;
    opacity: 0;
    transition: opacity var(--dur-screen) var(--ease-standard);
  }
  .ground.on {
    opacity: 1;
  }
  .ground img {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    object-fit: cover;
    filter: blur(44px) saturate(calc(1.3 * var(--pl-boost, 1))) brightness(var(--pl-bright, 1));
    transform: scale(1.14);
  }
  .ground::after {
    content: "";
    position: absolute;
    inset: 0;
    background: radial-gradient(90% 70% at 50% 0%, var(--pl-tint), transparent 100%);
  }
  .scrim {
    background:
      radial-gradient(125% 100% at 50% 40%, transparent 32%, color-mix(in srgb, var(--bg) 65%, transparent) 100%),
      linear-gradient(
        180deg,
        color-mix(in srgb, var(--bg) 78%, transparent) 0%,
        color-mix(in srgb, var(--bg) 84%, transparent) 40%,
        color-mix(in srgb, var(--bg) 92%, transparent) 100%
      );
  }
  .top {
    display: flex;
    align-items: center;
    padding: max(18px, env(safe-area-inset-top)) var(--page-x, 24px) 0;
    max-width: 960px;
    margin: 0 auto;
  }
  .brand {
    display: inline-flex;
    align-items: center;
    gap: 9px;
    font-weight: 650;
    font-size: 14px;
    color: var(--dim);
  }
  .disc {
    width: 18px;
    height: 18px;
    border-radius: 50%;
    border: 2px solid var(--ac-mark);
    display: grid;
    place-items: center;
  }
  .disc::after {
    content: "";
    width: 4px;
    height: 4px;
    border-radius: 50%;
    background: var(--ac-mark);
  }
  .center {
    min-height: calc(100vh - 80px);
    min-height: calc(100dvh - 80px);
    display: grid;
    place-items: center;
    align-content: center;
    gap: 14px;
    padding: 24px;
    text-align: center;
  }
  .spinner {
    width: 34px;
    height: 34px;
    border-radius: 50%;
    border: 3px solid var(--s2);
    border-top-color: var(--ac-mark);
    animation: spin 0.9s linear infinite;
  }
  @keyframes spin {
    to {
      transform: rotate(360deg);
    }
  }
  .msg {
    max-width: 420px;
    margin: 0 auto;
  }
  .msg h1 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 1.5rem;
    letter-spacing: -0.03em;
  }
  .msg p {
    margin: 0;
    line-height: 1.5;
  }
  .mark {
    position: relative;
    display: grid;
    place-items: center;
    width: 60px;
    height: 60px;
    border-radius: 50%;
    background: var(--s2);
    border: 1px solid var(--ln);
    color: var(--dim);
  }
  .mark.dead::before,
  .mark.dead::after {
    content: "";
    position: absolute;
    left: 18px;
    right: 18px;
    top: 28px;
    height: 2px;
    border-radius: 2px;
    background: var(--dim);
    transform: rotate(45deg);
  }
  .mark.dead::after {
    transform: rotate(-45deg);
  }
  .body {
    max-width: 960px;
    margin: 0 auto;
    padding: 28px var(--page-x, 24px) 48px;
    transition: padding-bottom var(--dur-base) var(--ease-standard);
  }
  .body.playing-bar {
    padding-bottom: calc(var(--barh, 150px) + 28px);
  }
  .hero {
    display: flex;
    gap: 32px;
    align-items: flex-end;
  }
  .cover {
    flex: none;
    width: 232px;
    height: 232px;
    border-radius: 18px;
    overflow: hidden;
    box-shadow: 0 18px 44px rgba(0, 0, 0, 0.45);
  }
  .cover :global(> *) {
    width: 100%;
    height: 100%;
  }
  .meta {
    min-width: 0;
    flex: 1;
  }
  .kicker {
    margin: 0 0 8px;
    color: var(--ac-text);
    font-size: 12px;
    font-weight: 650;
    letter-spacing: 0.1em;
    text-transform: uppercase;
  }
  .meta h1 {
    margin: 0;
    font-family: var(--font-display);
    font-size: clamp(1.8rem, 1rem + 3vw, 3.2rem);
    line-height: 1.04;
    letter-spacing: -0.035em;
    overflow-wrap: anywhere;
  }
  .desc {
    margin: 12px 0 0;
    font-size: 0.95rem;
    line-height: 1.5;
    color: var(--dim);
    display: -webkit-box;
    -webkit-line-clamp: 3;
    line-clamp: 3;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }
  .by {
    margin: 12px 0 0;
    font-size: 0.9rem;
    color: var(--dim);
  }
  .by .sep {
    margin: 0 0.45em;
  }
  .by strong {
    color: var(--tx);
    font-weight: 600;
  }
  .actions {
    display: flex;
    gap: 10px;
    margin-top: 22px;
  }
  .btn.big {
    height: 48px;
    padding: 0 24px;
    font-size: 15px;
  }
  .btn-ghost.on {
    color: var(--ac-text);
    border-color: color-mix(in srgb, var(--ac-text) 40%, var(--ln));
  }
  .note {
    margin: 14px 0 0;
    font-size: 0.86rem;
    color: var(--dim);
  }
  .tracks {
    list-style: none;
    margin: 36px 0 0;
    padding: 0;
  }
  .tracks li {
    display: flex;
    align-items: center;
    border-radius: 14px;
    transition: background-color var(--dur-fast) var(--ease-standard);
  }
  .tracks li:hover:not(.off) {
    background: color-mix(in srgb, var(--tx) 6%, transparent);
  }
  .tracks li.current {
    background: color-mix(in srgb, var(--tx) 8%, transparent);
  }
  .row {
    flex: 1;
    min-width: 0;
    display: flex;
    align-items: center;
    gap: 14px;
    min-height: 64px;
    padding: 9px 12px;
    border: 0;
    border-radius: 14px;
    background: none;
    color: var(--tx);
    text-align: left;
    font-family: var(--font-body);
    cursor: pointer;
  }
  .row.off {
    cursor: default;
    color: var(--dim);
  }
  .row.off .aa,
  .row.off .dur {
    color: var(--dim);
  }
  .row.off .tcover {
    opacity: 0.5;
  }
  .why {
    display: none;
  }
  .num {
    flex: none;
    width: 28px;
    text-align: right;
    font-size: 0.8rem;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .tcover {
    position: relative;
    flex: none;
    width: 46px;
    height: 46px;
    border-radius: 8px;
    overflow: hidden;
  }
  .tcover :global(> *) {
    width: 100%;
    height: 100%;
  }
  .glyph {
    position: absolute;
    inset: 0;
    display: grid;
    place-items: center;
    background: rgba(0, 0, 0, 0.48);
    color: #fff;
    opacity: 0;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .row:hover .glyph,
  .row:focus-visible .glyph,
  .current .glyph {
    opacity: 1;
  }
  .eq {
    display: flex;
    align-items: flex-end;
    gap: 3px;
    height: 16px;
  }
  .eq i {
    width: 3px;
    height: 100%;
    border-radius: 2px;
    background: var(--ac);
    transform-origin: bottom;
    animation: eq 0.9s ease-in-out infinite;
  }
  .eq i:nth-child(2) {
    animation-delay: -0.3s;
  }
  .eq i:nth-child(3) {
    animation-delay: -0.6s;
  }
  @keyframes eq {
    0%,
    100% {
      transform: scaleY(0.3);
    }
    50% {
      transform: scaleY(1);
    }
  }
  .names {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .tt {
    font-weight: 600;
    font-size: 0.95rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    transition: color var(--dur-fast) var(--ease-standard);
  }
  .current .tt {
    color: var(--ac-text);
  }
  .aa {
    font-size: 0.82rem;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .chip {
    flex: none;
    font-size: 11px;
    font-weight: 600;
    letter-spacing: 0.05em;
    color: var(--dim);
    border: 1px solid var(--ln);
    border-radius: 999px;
    padding: 5px 10px;
  }
  .dur {
    flex: none;
    min-width: 3.4em;
    text-align: right;
    font-size: 0.8rem;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .rowdl,
  .ib {
    position: relative;
    flex: none;
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    padding: 0;
    border: 0;
    border-radius: 50%;
    background: transparent;
    color: var(--tx);
    cursor: pointer;
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      opacity var(--dur-fast) var(--ease-standard),
      color var(--dur-fast) var(--ease-standard);
  }
  .rowdl-gap {
    flex: none;
    width: 44px;
    margin-right: 4px;
  }
  .rowdl {
    margin-right: 4px;
    color: var(--dim);
    opacity: 0;
  }
  .tracks li:hover .rowdl,
  .tracks li:focus-within .rowdl,
  .tracks li.current .rowdl {
    opacity: 1;
  }
  .rowdl:hover,
  .ib:hover:not(:disabled) {
    background: color-mix(in srgb, var(--tx) 10%, transparent);
    color: var(--tx);
  }
  .ib:disabled {
    opacity: 0.35;
    cursor: default;
  }
  .ic {
    grid-area: 1 / 1;
    display: grid;
    transition:
      opacity var(--dur-fast) var(--ease-standard),
      transform var(--dur-fast) var(--ease-standard);
  }
  .ic.b,
  .done .ic.a {
    opacity: 0;
    transform: scale(0.6);
  }
  .done .ic.b {
    opacity: 1;
    transform: none;
    color: var(--ac-text);
  }
  .more {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin: 18px 0 0;
    flex-wrap: wrap;
  }
  .count {
    font-size: 0.78rem;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .empty {
    margin: 36px 0 0;
    text-align: center;
    color: var(--dim);
  }

  /* -- the player bar --------------------------------------------------- */
  .bar {
    --slider-h: 32px;
    position: fixed;
    left: 0;
    right: 0;
    bottom: 0;
    z-index: 4;
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto minmax(0, 1.5fr) auto;
    align-items: center;
    gap: 20px;
    padding: 12px max(var(--page-x, 24px), 16px) calc(12px + env(safe-area-inset-bottom, 0px));
    background: var(--glass-bg-strong, var(--s1));
    backdrop-filter: var(--glass-filter-2);
    -webkit-backdrop-filter: var(--glass-filter-2);
    border-top: 1px solid var(--glass-border, var(--ln));
    box-shadow: 0 -12px 32px rgba(0, 0, 0, 0.28);
    transform: translateY(104%);
    transition: transform var(--dur-base) var(--ease-standard);
  }
  .bar.on {
    transform: none;
  }
  .now {
    min-width: 0;
    display: flex;
    align-items: center;
    gap: 12px;
  }
  .ncover {
    flex: none;
    width: 48px;
    height: 48px;
    border-radius: 8px;
    overflow: hidden;
    background: var(--s2);
  }
  .ncover :global(> *) {
    width: 100%;
    height: 100%;
  }
  .nnames {
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .nt {
    font-weight: 600;
    font-size: 0.92rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .na {
    font-size: 0.8rem;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .ctrl {
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .play {
    position: relative;
    flex: none;
    display: grid;
    place-items: center;
    width: 54px;
    height: 54px;
    border: 0;
    border-radius: 50%;
    background: var(--btn);
    color: var(--onbtn);
    cursor: pointer;
    transition:
      transform var(--dur-instant) var(--ease-standard),
      filter var(--dur-instant) var(--ease-standard);
  }
  .play:hover {
    filter: brightness(1.06);
  }
  .play:active {
    transform: scale(0.95);
  }
  .pi {
    grid-area: 1 / 1;
    display: grid;
    transition:
      opacity var(--dur-fast) var(--ease-standard),
      transform var(--dur-fast) var(--ease-standard);
  }
  .ip {
    margin-left: 3px;
  }
  .pz,
  .play[data-s="on"] .ip {
    opacity: 0;
    transform: scale(0.55);
  }
  .play[data-s="on"] .pz {
    opacity: 1;
    transform: none;
  }
  .play::after {
    content: "";
    position: absolute;
    inset: -5px;
    border-radius: 50%;
    border: 2px solid transparent;
    border-top-color: var(--btn);
    opacity: 0;
    transition: opacity var(--dur-base) var(--ease-standard);
    animation: spin 0.8s linear infinite;
  }
  .play.busy::after {
    opacity: 1;
  }
  .prog {
    display: flex;
    align-items: center;
    gap: 12px;
    min-width: 0;
  }
  .prog .t {
    flex: none;
    min-width: 3.4em;
    font-size: 0.76rem;
    color: var(--dim);
    font-variant-numeric: tabular-nums;
  }
  .prog .t:last-child {
    text-align: right;
  }
  .tools {
    display: flex;
    align-items: center;
    gap: 4px;
  }
  .vol {
    width: 110px;
    margin-right: 6px;
  }
  .lvl {
    position: relative;
  }
  .chip-btn {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    height: 44px;
    padding: 0 14px;
    border-radius: 999px;
    border: 1px solid var(--ln);
    background: color-mix(in srgb, var(--tx) 4%, transparent);
    color: var(--tx);
    font-family: var(--font-body);
    font-size: 0.84rem;
    font-weight: 600;
    cursor: pointer;
    transition: background-color var(--dur-instant) var(--ease-standard);
  }
  .chip-btn:hover {
    background: color-mix(in srgb, var(--tx) 10%, transparent);
  }
  .menu {
    position: absolute;
    right: 0;
    bottom: calc(100% + 10px);
    z-index: 6;
    min-width: 214px;
    padding: 6px;
    border-radius: 18px;
    background: var(--glass-bg-strong, var(--s1));
    backdrop-filter: var(--glass-filter-2);
    -webkit-backdrop-filter: var(--glass-filter-2);
    border: 1px solid var(--glass-border, var(--ln));
    box-shadow: var(--glass-shadow-2);
    opacity: 0;
    visibility: hidden;
    transform: translateY(6px) scale(0.98);
    transform-origin: 100% 100%;
    transition:
      opacity var(--dur-base) var(--ease-standard),
      transform var(--dur-base) var(--ease-standard),
      visibility 0s linear var(--dur-base);
  }
  .menu.open {
    opacity: 1;
    visibility: visible;
    transform: none;
    transition-delay: 0s;
  }
  .mh {
    margin: 6px 12px;
    font-size: 11px;
    font-weight: 650;
    letter-spacing: 0.08em;
    text-transform: uppercase;
    color: var(--dim);
  }
  .menu button {
    display: flex;
    width: 100%;
    height: 44px;
    align-items: center;
    justify-content: space-between;
    padding: 0 12px;
    border: 0;
    border-radius: 12px;
    background: none;
    color: var(--tx);
    font-family: var(--font-body);
    font-size: 0.92rem;
    text-align: left;
    cursor: pointer;
  }
  .menu button:hover,
  .menu button:focus-visible {
    background: color-mix(in srgb, var(--tx) 8%, transparent);
    outline: 0;
  }
  .tick {
    display: grid;
    color: var(--ac-text);
    opacity: 0;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .menu [aria-checked="true"] .tick {
    opacity: 1;
  }
  .toast {
    position: fixed;
    z-index: 8;
    left: 50%;
    bottom: calc(env(safe-area-inset-bottom, 0px) + 168px);
    display: flex;
    align-items: center;
    gap: 12px;
    max-width: calc(100% - 24px);
    padding: 8px 16px;
    border-radius: 999px;
    background: var(--glass-bg-strong, var(--s1));
    backdrop-filter: var(--glass-filter-2);
    border: 1px solid var(--glass-border, var(--ln));
    box-shadow: var(--glass-shadow-2);
    font-size: 0.88rem;
    opacity: 0;
    visibility: hidden;
    transform: translate(-50%, 8px);
    transition:
      opacity var(--dur-base) var(--ease-standard),
      transform var(--dur-base) var(--ease-standard),
      visibility 0s linear var(--dur-base);
  }
  .toast.on {
    opacity: 1;
    visibility: visible;
    transform: translate(-50%, 0);
    transition-delay: 0s;
  }
  .toast button {
    flex: none;
    height: 36px;
    margin-right: -8px;
    padding: 0 14px;
    border: 0;
    border-radius: 999px;
    background: var(--btn);
    color: var(--onbtn);
    font-family: var(--font-body);
    font-weight: 650;
    cursor: pointer;
  }

  @media (pointer: coarse) {
    .rowdl {
      opacity: 1;
    }
    .row {
      min-height: 68px;
    }
  }
  @media (max-width: 1080px) {
    .bar {
      grid-template-columns: minmax(0, 1fr) auto auto;
      grid-template-rows: auto auto;
      gap: 6px 18px;
    }
    .prog {
      grid-column: 1 / -1;
      grid-row: 1;
    }
    .now {
      grid-row: 2;
    }
    .ctrl {
      grid-row: 2;
    }
    .tools {
      grid-row: 2;
    }
  }
  @media (max-width: 640px) {
    .body {
      padding-top: 18px;
    }
    .body.playing-bar {
      padding-bottom: calc(var(--barh, 210px) + 20px);
    }
    .hero {
      flex-direction: column;
      align-items: stretch;
      gap: 20px;
    }
    .cover {
      width: 172px;
      height: 172px;
      border-radius: 16px;
    }
    .actions .btn {
      flex: 1;
    }
    .tracks {
      margin-top: 26px;
      margin-left: -8px;
      margin-right: -8px;
    }
    .num,
    .chip {
      display: none;
    }
    /* No room for the chip: the reason leads the second line. */
    .why {
      display: inline;
    }
    .row {
      gap: 12px;
      padding: 8px;
    }
    .bar {
      grid-template-columns: minmax(0, 1fr) auto;
      grid-template-rows: auto auto auto;
      gap: 2px 10px;
      padding-top: 6px;
    }
    .prog {
      grid-column: 1 / -1;
      grid-row: 1;
    }
    .now {
      grid-column: 1;
      grid-row: 2;
    }
    .ctrl {
      grid-column: 2;
      grid-row: 2;
      gap: 2px;
    }
    .tools {
      grid-column: 1 / -1;
      grid-row: 3;
      margin: 2px -10px 0 -10px;
    }
    .vol {
      flex: 1;
      width: auto;
      min-width: 60px;
    }
    .ncover {
      width: 42px;
      height: 42px;
    }
    .play {
      width: 52px;
      height: 52px;
    }
    .toast {
      bottom: calc(env(safe-area-inset-bottom, 0px) + 214px);
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bar,
    .ground,
    .menu,
    .toast,
    .pi,
    .ic,
    .body {
      transition: none;
    }
    .eq i,
    .play::after {
      animation: none;
    }
  }
</style>
