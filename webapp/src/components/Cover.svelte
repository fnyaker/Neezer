<script>
  import { afterUpdate, onDestroy } from "svelte";
  import Icon from "./Icon.svelte";
  import { loResCover, coverKey, baseCover } from "../lib/format.js";
  import { offlineCovers } from "../lib/stores.js";
  import { online } from "../lib/net.js";
  import { api } from "../lib/api.js";
  import { forgetCachedCover } from "../lib/playcache.js";
  import { forgetDownloadedCover } from "../lib/offline.js";
  import { requestCover } from "../lib/coverqueue.js";
  import { grooveBackground } from "../lib/sillon.js";
  export let src = null;
  export let alt = "";
  export let round = false;
  export let size = null; // optional fixed px size
  // What this art represents, so a missing cover falls back to a MEANINGFUL
  // glyph (a person for an artist, a mic for a podcast…) instead of always a
  // music note. See PLACEHOLDER below.
  export let kind = "album"; // album | track | artist | playlist | mix | podcast
  // Optional TRACK/episode id (numeric Deezer id or a local UUID) whose art the
  // server can serve same-origin from `/api/cover/<id>` — it proxies + caches
  // the art on disk, so it works when the Deezer image CDN doesn't. Used as the
  // last network fallback before the placeholder. MUST be a track/episode id or
  // a local entity UUID: a numeric *album* id would resolve to the wrong thing.
  export let fallbackId = null;
  // Above-the-fold art (page headers, the now-playing views): load it eagerly at
  // high priority instead of lazily — it's the first thing the eye lands on.
  export let eager = false;

  let loaded = false;
  let failed = false;
  let blobFailed = false; // the stored blob itself wouldn't decode
  let usingProxy = false;
  let lowFailed = false;
  let img;
  // The tile, which exists before the image does — it is what the loader
  // measures to know where this cover is relative to the viewport.
  let tile;
  // Has this cover been given its turn to hit the network? See lib/coverqueue.js.
  // Art that costs no request (a cached blob, above-the-fold art) never waits.
  let admitted = false;
  let turn = null;
  // Progressive hi-res: when `src` asks for more than the canonical 500px (the
  // full-screen views do), we render the 500px IMMEDIATELY — it's the exact URL
  // the lists already fetched, so it comes straight from the HTTP cache — and
  // preload the hi-res in the background, swapping it in only once it's fully
  // decoded. Deezer generates the big sizes on the fly, which can be slow or
  // hang outright, so the hi-res may only ever *improve* the picture — never
  // delay or blank it.
  let hiUrl = null; // decoded hi-res upgrade (only when src is a hi-res URL)
  let hiLoader = null; // in-flight preloader, cancelled on src change
  let stallTimer = null;
  // The server's copy, fetched BESIDE a base art that is slow to come, and
  // shown only once it has fully arrived (see armStall).
  let proxyLoader = null;
  // Transient CDN failures: retry the base art a couple of times (delayed,
  // cache-busted) before giving up on it — the Deezer image CDN drops requests
  // often enough that a single failed fetch used to blank covers for good.
  let retries = 0;
  let retryTimer = null;

  // Downloaded/cached cover blob for this art (any resolution) — and it is not
  // a mere fallback: when we hold one it is the BEST source, full stop. It's the
  // server's archived 1000px art, already on disk, so it paints instantly, costs
  // no request, and is at least as large as anything we'd have asked the CDN
  // for. Waiting for a doomed CDN fetch to fail before using it is what left the
  // full-screen player with no hi-res artwork offline (the error path only
  // reached the blob after a retry chain, and on a stalled — not failed —
  // request, only after the 5s watchdog).
  $: blob = src ? $offlineCovers[coverKey(src)] : null;
  // Same-origin, server-cached copy of this track's art (see `fallbackId`).
  $: proxyUrl = fallbackId ? api.coverUrl(fallbackId) : null;
  // What actually renders, best-first: offline blob > server proxy > decoded
  // hi-res > base art. `retries` is passed explicitly so Svelte re-runs this
  // when a retry fires. `blobFailed` is the escape hatch for the one case where
  // preferring the blob could hurt: a stored blob that won't decode.
  $: usingBlob = !!(blob && !blobFailed);
  $: shown = usingBlob
    ? blob
    : (usingProxy || !src) && proxyUrl
      ? bust(proxyUrl, late && retries)
      : hiUrl || bust(baseCover(src), retries);
  // A cache-busted variant of a failed URL, so the retry is a real re-fetch
  // instead of the browser replaying its cached failure. No-op on blob: URLs.
  function bust(u, n) {
    if (!n || !u || u.startsWith("blob:")) return u;
    return u + (u.includes("?") ? "&" : "?") + "r=" + n;
  }
  // A few-KB downscaled version of the same cover, shown blurred underneath
  // until the full-size art finishes loading. Derived from the CANONICAL url
  // (not from `shown`), so a retry's cache-buster doesn't re-download it and a
  // local blob / proxy fallback simply skips it.
  $: low = usingBlob || usingProxy || lowFailed ? null : loResCover(baseCover(src));
  // A title that names no picture is still a title: the server finds its album's
  // (an album just announced has none in its rows, and drew placeholders only).
  $: source = src || (fallbackId ? `#${fallbackId}` : null);
  $: onSrcChange(source);
  // A blob that arrives while this cover is still queued costs no request, so
  // it must not keep waiting for a turn it does not need. AFTER onSrcChange,
  // which is what resets `admitted` for a new source.
  $: if (usingBlob && !admitted) release(true);
  // A cover that gave up while the network was down must not stay a placeholder
  // for the rest of the session: the moment connectivity returns, start the
  // fallback chain over from the top.
  $: onConnectivity($online);

  // Reset the fade + fallback state when the source changes (recycled rows, or
  // an offline↔online swap), and arm the progressive upgrade / stall watchdog.
  // Give up this cover's place in the loader's queue (or its slot, once it has
  // one). `admit` marks it free to hit the network — either because its turn
  // came, or because it never needed one.
  function release(admit = false) {
    if (turn) {
      const t = turn;
      turn = null;
      t.done();
    }
    if (admit) admitted = true;
  }

  function onSrcChange(s) {
    loaded = false;
    failed = false;
    blobFailed = false;
    usingProxy = false;
    lowFailed = false;
    hiUrl = null;
    retries = 0;
    clearTimeout(retryTimer);
    retryTimer = null;
    cancelHi();
    clearTimeout(stallTimer);
    stallTimer = null;
    cancelProxy();
    cancelLate();
    late = 0;
    // A recycled row is a different picture: whatever turn the previous one was
    // waiting for belongs to nobody now.
    release();
    admitted = false;
    if (!s) return;
    usingProxy = !src;
    // Above-the-fold art and art already on the device cost nothing to show, so
    // they never queue. Everything else asks for a turn, and the loader gives
    // the next one to whichever cover is closest to what you are looking at.
    if (eager || usingBlob) {
      admitted = true;
      armStall();
    } else
      turn = requestCover(
        () => tile,
        () => {
          admitted = true;
          armStall();
        }
      );
    // The hi-res upgrade waits for the base art (see maybeUpgrade): asked
    // here, it went out for EVERY mounted cover at once and outside the
    // loader's queue — the releases page fired 300 requests for 1000px art
    // the moment it opened, to draw 170px cards.
  }

  // A dead-network fetch can hang without ever firing load OR error, leaving
  // the art blank forever. The watchdog counts from the moment the fetch is
  // really sent — the turn coverqueue gives — not from the mount: a cover that
  // waited its turn, or whose 60 KB are simply slow on a phone link, used to be
  // switched to the server's copy at 5 s, which threw the half-downloaded art
  // away, dropped the blurred placeholder and asked our server instead (counted
  // on a throttled list: every row admitted after 5 s). Now a cover still not
  // there 5 s after its fetch started gets the server's copy fetched BESIDE it;
  // whichever lands first is shown, the other is dropped, and the placeholder
  // stays until then.
  const STALL_MS = 5000;
  function armStall() {
    clearTimeout(stallTimer);
    stallTimer = setTimeout(() => {
      stallTimer = null;
      if (loaded || usingBlob || usingProxy || failed || !proxyUrl || proxyLoader) return;
      const want = proxyUrl;
      const im = new Image();
      im.decoding = "async";
      proxyLoader = im;
      im.onload = () => {
        if (proxyLoader !== im) return;
        proxyLoader = null;
        if (loaded || proxyUrl !== want) return;
        // Already in the HTTP cache: the swap paints in the same frame.
        usingProxy = true;
        loaded = false;
      };
      im.onerror = () => {
        if (proxyLoader === im) proxyLoader = null; // keep waiting for the base art
      };
      im.src = want;
    }, STALL_MS);
  }
  function cancelProxy() {
    if (!proxyLoader) return;
    proxyLoader.onload = null;
    proxyLoader.onerror = null;
    try {
      proxyLoader.removeAttribute("src");
    } catch {
      /* ignore */
    }
    proxyLoader = null;
  }

  // A picture nothing gave is asked again while its tile is there: twice, in its
  // turn, behind the placeholder, which leaves only for a picture that is there.
  const LATE_MS = [15000, 60000];
  let late = 0;
  let lateTimer = null;
  let lateLoader = null;
  function armLate() {
    if (late >= LATE_MS.length) return;
    lateTimer = setTimeout(() => {
      lateTimer = null;
      late += 1;
      if (navigator.onLine === false) return; // the network's return starts over
      const n = retries + 1;
      const tries = [src && [bust(baseCover(src), n), false], proxyUrl && [bust(proxyUrl, n), true]];
      turn = requestCover(
        () => tile,
        () => tryLate(tries.filter(Boolean), n)
      );
    }, LATE_MS[late]);
  }
  function tryLate([next, ...rest], n) {
    if (!next) {
      lateLoader = null;
      retries = n;
      release();
      armLate();
      return;
    }
    const im = new Image();
    im.decoding = "async";
    lateLoader = im;
    im.onload = () => {
      if (lateLoader !== im) return;
      lateLoader = null;
      release(true);
      retries = n;
      usingProxy = next[1];
      loaded = false;
      failed = false;
    };
    im.onerror = () => {
      if (lateLoader === im) tryLate(rest, n);
    };
    im.src = next[0];
  }
  function cancelLate() {
    clearTimeout(lateTimer);
    lateTimer = null;
    if (!lateLoader) return;
    lateLoader.onload = null;
    lateLoader.onerror = null;
    lateLoader.removeAttribute("src");
    lateLoader = null;
  }

  let wasOnline = true;
  function onConnectivity(up) {
    const recovered = up && !wasOnline;
    wasOnline = up;
    // Only worth redoing when we actually gave up on (or fell back from) the
    // network art — a happily displayed cover is left alone.
    if (recovered && source && (failed || usingProxy || retries)) onSrcChange(source);
  }

  // Ask for the hi-res art only once the base is on screen, and only where it
  // can show: a tile drawn smaller than the base art's 500px gains nothing
  // from a 1000px copy but a bigger download. With a cached blob there is
  // nothing to upgrade to: it already IS the hi-res art.
  function maybeUpgrade() {
    if (usingBlob || usingProxy || hiUrl || hiLoader || !src || baseCover(src) === src) return;
    const dpr = (typeof window !== "undefined" && window.devicePixelRatio) || 1;
    const px = (tile && tile.clientWidth) || size || 0;
    if (px * dpr <= BASE_PX) return;
    preloadHi(src);
  }
  const BASE_PX = 500; // what baseCover asks for

  function preloadHi(url) {
    const im = new Image();
    im.decoding = "async";
    hiLoader = im;
    im.onload = () => {
      if (hiLoader !== im) return; // superseded by a newer src
      hiLoader = null;
      // decode() before swapping so the upgrade paints in one clean frame.
      const apply = () => {
        if (src === url) hiUrl = url;
      };
      if (im.decode) im.decode().then(apply, apply);
      else apply();
    };
    im.onerror = () => {
      if (hiLoader === im) hiLoader = null; // hi-res unavailable — keep the base
    };
    im.src = url;
  }
  function cancelHi() {
    if (hiLoader) {
      hiLoader.onload = null;
      hiLoader.onerror = null;
      // removeAttribute, not `src = ""`: an empty src resolves against the
      // document URL, so cancelling used to queue a fetch of the SPA page.
      try {
        hiLoader.removeAttribute("src");
      } catch {
        /* ignore */
      }
      hiLoader = null;
    }
  }
  onDestroy(() => {
    cancelHi();
    cancelProxy();
    cancelLate();
    release();
    clearTimeout(stallTimer);
    clearTimeout(retryTimer);
  });

  // …but if the new image is already cached, mark it loaded before it paints,
  // so swapping to an already-seen cover doesn't flash (no re-fade). Checked a
  // microtask later AND against currentSrc: right after a src change,
  // `complete`/`naturalWidth` still describe the PREVIOUS image (the spec only
  // updates the image data at the next stable state), so the old check marked
  // the outgoing cover as loaded — leaving the previous track's art displayed,
  // indefinitely when the new fetch stalled.
  afterUpdate(() => {
    if (loaded || !img) return;
    const want = shown;
    queueMicrotask(() => {
      if (
        !loaded &&
        img &&
        shown === want &&
        img.complete &&
        img.naturalWidth > 0 &&
        sameSrc(img.currentSrc, want)
      ) {
        loaded = true;
        if (!usingProxy) cancelProxy();
      }
    });
  });
  function sameSrc(cur, want) {
    if (!cur || !want) return false;
    try {
      return cur === new URL(want, window.location.href).href;
    } catch {
      return cur === want;
    }
  }

  // The image failed to load: step through the fallback chain — a bad cached
  // blob steps aside for the network, a failed hi-res drops back to the base,
  // the base is retried a couple of times (transient CDN failure), then the
  // server-side cached proxy, and only then the placeholder. Never a broken
  // image.
  function onError() {
    if (usingBlob) {
      // A stored blob that won't decode (truncated write, corrupted quota
      // eviction): fall through to the network sources instead of a placeholder.
      blobFailed = true;
      loaded = false;
      // And DROP it if its bytes really are broken, so the next launch (and
      // the next track that shares this album art) fetches fresh ones. The
      // flag above is per-component and resets on every src change — on its
      // own it would leave a bad blob being re-served forever. The caches
      // decode the stored bytes before deleting anything: the repeated `img
      // failed from blob:` lines this was written against were NOT bad blobs
      // but a page policy refusing every blob: image, and deleting on sight
      // re-downloaded each cover on every play.
      const url = src;
      Promise.resolve()
        .then(() => forgetCachedCover(url))
        .then((mine) => (mine ? null : forgetDownloadedCover(url)))
        .catch(() => {});
      maybeUpgrade();
    } else if (hiUrl) {
      hiUrl = null;
    } else if (!usingProxy && retries < 2 && navigator.onLine !== false) {
      clearTimeout(retryTimer);
      retryTimer = setTimeout(() => {
        retries += 1; // bumps `shown` to a cache-busted URL -> new attempt
      }, 500 * (retries + 1));
    } else if (!usingProxy && proxyUrl) {
      // Same-origin, server-cached art: works when the Deezer CDN doesn't.
      usingProxy = true;
      loaded = false;
    } else {
      failed = true;
      release(); // the slot belongs to another cover now
      armLate();
    }
  }

  // Missing art gets a glyph that says what the thing IS, not a generic note.
  const PLACEHOLDER = {
    artist: "user",
    podcast: "mic",
    playlist: "library",
    mix: "radio",
    album: "music",
    track: "music",
  };
  $: phIcon = PLACEHOLDER[kind] || "music";
  // …and behind that glyph, a record groove rather than an empty square
  // (DESIGN §4): a pair from Sillon's eight, chosen by what the art WOULD have
  // been, so the same album is the same disc on every screen and every launch.
  $: phGroove = grooveBackground(`${src || ""}|${alt || ""}|${fallbackId || ""}|${kind}`);
</script>

<div
  bind:this={tile}
  class="cover"
  class:round
  style={`${size ? `width:${size}px;height:${size}px` : ""};--groove:${phGroove}`}
>
  {#if shown && !failed && admitted}
    {#if low && !loaded}
      <img
        class="low"
        src={low}
        alt=""
        aria-hidden="true"
        decoding="async"
        fetchpriority="low"
        on:error={() => (lowFailed = true)}
      />
    {/if}
    <!-- Thumbnails are explicitly LOW priority. On a slow link twenty 500px
         covers are the best part of a megabyte, and at the browser's default
         "auto" they queue ahead of — and delay — the very API call that
         produces the list they belong to. Low keeps them strictly in the
         background: the list lands first and the art fills in behind it. The
         above-the-fold art (`eager`) is the one thing that stays high. -->
    <img
      bind:this={img}
      src={shown}
      {alt}
      loading={eager ? "eager" : "lazy"}
      fetchpriority={eager ? "high" : "low"}
      decoding="async"
      class:loaded
      on:load={() => {
        loaded = true;
        if (!usingProxy) cancelProxy(); // the base art won: the server's copy is not needed
        release(); // the slot goes to the next cover the moment this one settles
        maybeUpgrade();
      }}
      on:error={onError}
    />
  {:else if shown && !failed}
    <!-- Waiting its turn: the tile's own background IS the placeholder, so a
         queued cover looks exactly like a loading one rather than flashing a
         "no artwork" glyph at everything below the fold. -->
  {:else}
    <!-- Named only when there's something to say; an unnamed role="img" is
         worse for a screen reader than a decorative, hidden tile. -->
    {#if alt}
      <div class="ph" role="img" aria-label={alt} style={`--groove:${phGroove}`}>
        <Icon name={phIcon} size={24} />
      </div>
    {:else}
      <div class="ph" aria-hidden="true" style={`--groove:${phGroove}`}>
        <Icon name={phIcon} size={24} />
      </div>
    {/if}
  {/if}
</div>

<style>
  .cover {
    position: relative;
    aspect-ratio: 1 / 1;
    width: 100%;
    border-radius: var(--r-cover);
    overflow: hidden;
    background-color: var(--s2);
    /* The groove paints from the first frame: a queued or loading cover is a
       record sleeve waiting for its art, never an empty tile. The image and
       the low-res blur sit on top of it. */
    background-image: var(--groove);
  }
  .cover.round {
    border-radius: 50%;
  }
  img {
    width: 100%;
    height: 100%;
    object-fit: cover;
  }
  /* the full-size art fades in over the low-res placeholder (200 ms, the
     decode-and-paint step: art already on the device is marked loaded before it
     paints, so this fade only ever covers a real arrival) */
  img:not(.low) {
    position: relative;
    z-index: 1;
    opacity: 0;
    transition: opacity var(--dur-base) var(--ease-enter);
  }
  img.loaded {
    opacity: 1;
  }
  /* instant low-quality placeholder, slightly blurred + scaled to hide its edges */
  img.low {
    position: absolute;
    inset: 0;
    filter: blur(8px);
    transform: scale(1.08);
  }
  /* Default art. Deliberately not a flat grey square: the sleeve we don't have
     is a record groove (DESIGN §4), deterministic from the art that would have
     been there, with a soft scrim behind the glyph so it reads on the lighter
     rings too. The glyph SCALES with the tile, so it reads as considered at
     40px in a track row and at 400px in the full-screen player alike. */
  .ph {
    width: 100%;
    height: 100%;
    display: grid;
    place-items: center;
    background-color: var(--s2);
    background-image:
      radial-gradient(closest-side, rgba(12, 12, 11, 0.46), rgba(12, 12, 11, 0) 78%),
      var(--groove);
    color: #f1efe8;
  }
  .ph :global(svg) {
    width: 36%;
    height: 36%;
    min-width: 13px;
    min-height: 13px;
    max-width: 64px;
    max-height: 64px;
    stroke-width: 1.5;
    opacity: 0.8;
  }
</style>
