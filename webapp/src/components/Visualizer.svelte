<script context="module">
  // WebGL canvases kept from views that went away, each with its renderer
  // (context, compiled programs, render targets). Creating a WebGL2 context is
  // the single most expensive thing opening the full-screen player did — 344 ms
  // of the 500 before its first frame under a 4x CPU throttle, and the shaders
  // compiled again behind it — and tearing it down was the hitch on closing.
  // So a closing view hands its canvas back here and the next one adopts it:
  // the same context, its programs already compiled. Bounded, because a browser
  // caps live contexts (Chromium: 16) and drops the oldest past that.
  const glPool = [];
  const GL_POOL_MAX = 3;
  // The 2D post pass's grain tile. Built once per SESSION as its comment always
  // said, rather than once per view (200 ms on every opening, measured).
  let grainCache = "";
</script>

<script>
  // Canvas host for the animation scenes.
  //
  // It owns what the scenes should not have to care about: the canvases and
  // their device-pixel backing, the render loop and its frame-rate ceiling, the
  // palette, the WebGL renderer, the quality governor, and — for the two canvas
  // scenes only — the 2D post pass.
  //
  // TWO KINDS OF SCENE, TWO CANVASES. Every full-screen mode except the
  // oscilloscope is drawn by the WebGL2 engine (lib/viz/scenes/gl.js), which
  // does its own bloom, tone map and grain on the GPU. The oscilloscope draws
  // the samples themselves on a 2D canvas, and a device with no WebGL2 gets the
  // spectrum on a 2D canvas instead of any GL scene. A canvas can only ever
  // have ONE context type, so there are two elements and the scene's `kind`
  // decides which one is shown. The WebGL renderer belongs to its canvas, not
  // to the scene: a mode change or a tier change rebuilds the scene and keeps
  // every shader already compiled.
  //
  // ANALYSIS AND RENDERING ARE SEPARATE RATES on purpose. The engine ticks at
  // ~94 Hz off the audio thread and every tick calls scene.update() — that is
  // where a beat or an onset is caught, and dropping one because a frame was
  // busy would mean a missed flash. Painting happens on rAF, capped by the
  // user's setting. A scene therefore never misses an event and never paints
  // more often than the screen (or the user) wants.
  //
  // THE HOST ADDS NOTHING TO THE PICTURE. No background, no frame, no blur, no
  // image layer: the host is two canvases and (for the canvas fallback) the
  // post pass, and a scene draws its own light over whatever the page puts
  // behind the element. The one blurred cover in the app belongs to the
  // backdrop's own layer, not to this component — and the sleeve's colours
  // reach the scenes through `lib/coverpalette.js`, the decoder that layer
  // already uses, so nothing here decodes an image a second time.
  import { trackRef } from "../lib/trackkey.js";
  import { onMount, onDestroy } from "svelte";
  import { get } from "svelte/store";
  import { current, offlineCovers } from "../lib/stores.js";
  import { resolveCover, loResCover } from "../lib/format.js";
  import { dominantColor } from "../lib/color.js";
  import { api } from "../lib/api.js";
  import { subscribeFrames } from "../lib/audio/engine.js";
  import { createScene, createFallback, levelFor, needsWave } from "../lib/viz/index.js";
  import { glAvailable } from "../lib/viz/glstatus.js";
  import { createGeometry } from "../lib/viz/geometry.js";
  import { createPalette, zonesOfPalette } from "../lib/viz/palette.js";
  import { resolveTier, tierPreset, createGovernor, TIERS } from "../lib/viz/quality.js";
  import { createPost, grainDataUrl, withPostGain, POST } from "../lib/viz/post.js";

  export let mode = "bars";
  export let quality = "auto";
  export let palette = "cover";
  export let intensity = 0.7;
  export let fps = 60;
  export let layout = "strip"; // bars: "strip" (transparent, in the player) | "full"
  export let active = true;
  // Playback stopped. The scene rides out a short fade and then stops entirely
  // — no rendering, no analysis — rather than sitting frozen on its last frame,
  // which is both ugly and a needless drain while nothing is playing.
  export let paused = false;
  // The projector window is fed by the bridge instead of subscribing to the
  // engine itself (there is no audio in that tab to analyse).
  export let external = false;
  export let coverRgb = null;
  // The projector is told the artwork's URL over the bridge; everywhere else it
  // is resolved from the playing track.
  export let coverUrl = "";
  // The artwork, when there is one in front of the canvas. Scenes route their
  // best material around whatever box this element occupies instead of putting
  // it behind the cover — see lib/viz/geometry.js.
  export let occluder = null;
  // "box" uses the element's own rectangle (the desktop cover already is the
  // artwork); "square" takes the largest centred square inside it, which is
  // what the mobile cover carousel actually shows.
  export let occluderShape = "box";
  // Changed by the host when the artwork MOVED without changing size (a column
  // folded beside it): no observer sees that.
  export let placed = 0;
  // The oscilloscope's own two settings.
  export let scopeOrientation = "horizontal";
  export let scopeColour = "duo";
  // The smart engine's world ("auto" = the genre decides) and the flash policy.
  export let world = "auto";
  export let flash = "soft";
  // Energy saving. The app already keeps the whole visualizer off when eco is
  // on (`effectiveMode` returns "off", and this component's host draws nothing)
  // — that is the cheapest picture there is. This flag exists for the paths that
  // still can draw one (a preview, a projector, a host that has not caught up):
  // it asks the scene for its flat grade — no bloom, no grain, no fringe, no
  // glow, no afterglow, a reduced render scale — and stops the canvas post pass.
  export let eco = false;

  let canvas; // 2D
  let glSlot; // the WebGL2 canvas in the template, replaced by a pooled one
  let glCanvas = null; // the WebGL2 canvas in use
  // The renderer's lifecycle callbacks go through this object, so a pooled
  // renderer answers to whichever view holds it now.
  let glHooks = { onRestored: null };
  let box;
  let g = null;
  let bloomCanvas;
  let grainUrl = "";
  const post = createPost();
  let posting = false;
  let renderer = null;
  let glFailed = false;
  // Which canvas the scene draws on; "none" until a scene has arrived, so a
  // view whose GL scene is still loading does not size (and allocate) the 2D
  // canvas it will never use.
  let kind = "none";
  // The 2D pass can decide on its own that this device cannot afford it (see
  // post.js): that drops the two layers and leaves the scene exactly as it was,
  // rather than stepping the whole tier down and taking the particles with it.
  post.onDisabled = () => {
    posting = false;
    preset = tierPreset(tier);
    buildScene();
    sizeCanvas();
  };
  let scene = null;
  // Papier's player scrim is cream, not near-black: the transparent strip has
  // to draw INK there rather than light, or a lemon row disappears into the
  // paper. Read from the theme attribute, which is what the whole app paints
  // from; a change of theme is pushed into the live scene, not a rebuild.
  let light = false;
  let themeObserver = null;
  // The theme's readable accent (--ac-text) — the strip's colour for a title with no sleeve,
  // and the same colour the app uses for accent text: the lemon on Encre, the
  // ink on Papier, --ac on Pochette, or a custom accent's ink variant written
  // inline on <html>. Resolved through the browser's OWN colour parser (a 1x1
  // canvas), because the token can be a var(), a color-mix() or a modern colour
  // space, and the GL path needs sRGB bytes. Read at mount and when <html>
  // changes theme or rewrites its tokens — never per frame.
  let accentCtx = null;
  let solid = readAccent();
  function readAccent() {
    if (typeof document === "undefined") return "";
    const cs = getComputedStyle(document.documentElement);
    // On Pochette --ac-text is the page's near-white ink: the title's own accent
    // is --ac there, the one its play button wears.
    const own = document.documentElement.dataset.theme === "pochette" ? "--ac" : "--ac-text";
    const css = (cs.getPropertyValue(own) || "").trim() || (cs.getPropertyValue("--tx") || "").trim();
    if (!css) return "";
    try {
      if (!accentCtx) {
        const c = document.createElement("canvas");
        c.width = c.height = 1;
        accentCtx = c.getContext("2d", { willReadFrequently: true });
      }
      if (!accentCtx) return "";
      // An invalid assignment leaves the previous value: the sentinel is how an
      // unparseable token is recognised rather than silently painted black.
      accentCtx.fillStyle = "#010203";
      accentCtx.fillStyle = css;
      if (accentCtx.fillStyle === "#010203") return "";
      accentCtx.clearRect(0, 0, 1, 1);
      accentCtx.fillRect(0, 0, 1, 1);
      const [r, g, b] = accentCtx.getImageData(0, 0, 1, 1).data;
      return "#" + [r, g, b].map((v) => v.toString(16).padStart(2, "0")).join("");
    } catch {
      return "";
    }
  }
  let pal = createPalette(palette);
  let tier = resolveTier(quality);
  let preset = withPostGain(tierPreset(tier), tier);
  let governor = null;
  let unsub = null;
  let raf = 0;
  let ro = null;
  let cssW = 0;
  let cssH = 0;
  let lastPaint = 0;
  const geometry = createGeometry();
  let reduced = false;
  let dimmed = false;
  let idle = false;
  let idleTimer = null;
  let starved = 0;
  const FADE_MS = 600;

  // A 4K projector at devicePixelRatio 2 is 33 million pixels a frame; nothing
  // draws that in 16 ms and nobody can see the difference on a beamer. Cap the
  // total and let the backing store be coarser than the display when it has to.
  const MAX_PIXELS = 1920 * 1080 * 2.2;

  // The projector window has no analysis engine of its own, so a pushed frame
  // has to drive the palette as well as the scene.
  export function pushFrame(f) {
    if (!scene || !active) return;
    pal.update(f, f.dt);
    scene.update(f, f.dt, geometry.out);
  }

  // The GL renderer, built on first use and kept for the life of the canvas.
  // Null — for good — on a device with no WebGL2. Built through the scene so
  // the engine stays in the scene's chunk (see scenes/gl.js#makeRenderer).
  function ensureRenderer(built) {
    if (renderer || glFailed || !glCanvas) return renderer;
    const hooks = glHooks;
    renderer = built.makeRenderer(glCanvas, { onRestored: () => hooks.onRestored?.() });
    if (!renderer) glFailed = true;
    glAvailable.set(!!renderer);
    return renderer;
  }

  function sceneOpts() {
    return {
      preset,
      layout,
      intensity,
      reducedMotion: reduced,
      orientation: scopeOrientation,
      colour: scopeColour,
      world,
      flash,
      fps,
      light,
      solid,
      eco,
    };
  }

  // The scene MODULE is fetched on demand (lib/viz/index.js), so building one
  // is asynchronous and the mode can change again while it is in flight. A
  // token per build is what keeps a late arrival from replacing a newer scene.
  let sceneToken = 0;
  function buildScene() {
    const token = ++sceneToken;
    const p = createScene(mode, sceneOpts());
    if (!p) {
      replaceScene(null);
      return;
    }
    p.then(async (built) => {
      if (token !== sceneToken || !built) return;
      if (built.kind === "gl") {
        const r = ensureRenderer(built);
        if (!r) {
          // No WebGL2 here: the mode's canvas version (the scope, or the
          // spectrum bars for every other mode), rather than nothing.
          built.dispose?.();
          const fb = await createFallback(mode, sceneOpts()).catch(() => null);
          if (token !== sceneToken) return;
          replaceScene(fb);
          return;
        }
        built.attach(r);
      }
      replaceScene(built);
    }).catch(() => {
      // The chunk could not be fetched (offline mid-deploy, a failed update).
      // Leave the canvas empty rather than throwing: the next mode change, or
      // the next launch, tries again.
      if (token === sceneToken) replaceScene(null);
    });
  }

  // The GL scene said it has nothing to draw and nothing that can load (every
  // world, the fallback ones included, failed): the mode's canvas twin — the
  // scope, or the spectrum bars — for the rest of this build. The next rebuild
  // (a mode, quality or tier change) tries the GL engine again.
  let twinFor = -1;
  function fallBackTo2d() {
    const token = sceneToken;
    if (twinFor === token) return;
    twinFor = token;
    createFallback(mode, sceneOpts())
      .then((fb) => {
        if (token !== sceneToken) {
          fb?.dispose?.();
          return;
        }
        if (fb) replaceScene(fb);
      })
      .catch(() => {
        // Not even the canvas twin's chunk: the scene stays as it is and the
        // next rebuild tries again (a background layer has no « Réessayer »).
      });
  }

  function replaceScene(next) {
    if (scene && scene !== next) scene.dispose?.();
    scene = next;
    kind = next ? (next.kind === "gl" ? "gl" : "2d") : "none";
    if (!next) return;
    sizeCanvas();
    next.setOptions?.(sceneOptions());
    // Only a smart scene can land on a world that paints with the artwork (see
    // useCover): the fixed modes never fetch it as a texture.
    if (next.kind === "gl" && lastCoverUrl && mode === "smart") next.setCover?.(lastCoverUrl);
  }

  function readLight() {
    light = document.documentElement.dataset.theme === "papier";
  }

  // The artwork's box, in canvas coordinates. Measured rather than assumed, and
  // only when the layout moves.
  function measureOccluder() {
    if (!box) return null;
    if (!occluder || typeof occluder.getBoundingClientRect !== "function") return null;
    const r = occluder.getBoundingClientRect();
    const b = box.getBoundingClientRect();
    if (!r.width || !r.height) return null;
    let { width, height } = r;
    let x = r.left - b.left;
    let y = r.top - b.top;
    if (occluderShape === "square") {
      const side = Math.min(width, height);
      x += (width - side) / 2;
      y += (height - side) / 2;
      width = height = side;
    }
    return { x, y, w: width, h: height };
  }

  function sizeCanvas() {
    if (!box) return;
    const w = box.clientWidth;
    const h = box.clientHeight;
    if (!w || !h) return;
    cssW = w;
    cssH = h;
    let dpr = Math.min(window.devicePixelRatio || 1, preset.dpr);
    const px = w * h * dpr * dpr;
    if (px > MAX_PIXELS) dpr = Math.max(0.6, Math.sqrt(MAX_PIXELS / (w * h)));
    geometry.set(w, h, measureOccluder());
    if (kind === "none") return;
    if (kind === "gl") {
      // The GL scene sizes its own canvas (and its render targets, at whatever
      // scale the dynamic-resolution governor has settled on).
      posting = false;
      scene?.resize(w, h, preset, geometry.out, dpr);
      return;
    }
    if (!canvas) return;
    const pw = Math.max(1, Math.round(w * dpr));
    const ph = Math.max(1, Math.round(h * dpr));
    if (canvas.width !== pw || canvas.height !== ph) {
      canvas.width = pw;
      canvas.height = ph;
    }
    g = canvas.getContext("2d", { alpha: true });
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    // Eco: no post pass at all — no bloom, no fringe, no grain. The scene's own
    // drawing is the picture, and the canvas stays transparent over the page.
    //
    // THE STRIP HAS NO POST PASS EITHER, on any theme. Its bloom is a second
    // canvas blend over the page (mix-blend-mode: screen) and its grain is a div
    // covering the whole host: over a transparent row both veil the backdrop
    // outside the capsules — the band that used to sit behind the bars — and
    // the strip is a flat picture, not light.
    posting = eco || layout === "strip" ? false : post.resize(canvas, bloomCanvas, pw, ph, tier);
    ensureGrain();
    // A scene keeps trails by washing over the previous frame, so a resize —
    // which clears the backing store — has to start from a clean state.
    g.clearRect(0, 0, w, h);
    post.clear();
    scene?.resize(w, h, preset, geometry.out);
  }

  // Built once per session, on the first tier that asks for it.
  function ensureGrain() {
    if (grainUrl || !posting || !POST[tier]?.grain) return;
    try {
      grainCache = grainCache || grainDataUrl();
      grainUrl = grainCache;
    } catch {
      grainUrl = "";
    }
  }

  function startLoop() {
    if (!raf) raf = requestAnimationFrame(paint);
  }
  function stopLoop() {
    if (raf) cancelAnimationFrame(raf);
    raf = 0;
  }

  function paint(now) {
    raf = 0;
    if (idle) return;
    raf = requestAnimationFrame(paint);
    if (!scene || !cssW) return;
    if (fps > 0) {
      // Allow a couple of ms of slack: at a 60 cap on a 60 Hz display, an exact
      // comparison drops every other frame whenever a vsync runs 0.1 ms early.
      if (now - lastPaint < 1000 / fps - 2) return;
    }
    lastPaint = now;
    if (kind === "gl") {
      // Nothing on screen and no world that can load (scenes/gl.js): the
      // canvas twin takes over rather than a blank frame.
      if (scene.unavailable) {
        fallBackTo2d();
        return;
      }
      scene.draw(null, cssW, cssH, pal.out, geometry.out);
      // The GL scene steers its own resolution; only when it has run out of
      // room to (pinned at its floor and still missing frames) does the whole
      // tier step down.
      if (scene.starved) {
        if (++starved > 240) {
          starved = 0;
          const i = TIERS.indexOf(tier);
          if (i > 0) onTier(TIERS[i - 1]);
        }
      } else starved = 0;
      return;
    }
    if (!g) return;
    const t0 = performance.now();
    scene.draw(g, cssW, cssH, pal.out, geometry.out);
    if (posting) post.run();
    governor?.sample(performance.now() - t0, fps > 0 ? 1000 / fps : 16.7);
  }

  function onTier(next) {
    tier = next;
    preset = withPostGain(tierPreset(next), next);
    governor?.reset(next);
    buildScene();
    detach();
    attach();
  }

  function attach() {
    if (unsub || idle || external || !active || mode === "off") return;
    unsub = subscribeFrames(
      (f) => {
        pal.update(f, f.dt);
        scene?.update(f, f.dt, geometry.out);
      },
      levelFor(mode),
      // The raw per-channel samples, for the scope and for nothing else.
      { wave: needsWave(mode) ? preset.scope?.buffer || 4096 : 0 }
    );
  }
  function detach() {
    unsub?.();
    unsub = null;
  }

  // Keep drawing through the fade so the scene winds down instead of freezing,
  // then stop everything once it is invisible.
  function applyPaused(p, a) {
    clearTimeout(idleTimer);
    if (p || !a) {
      dimmed = true;
      idleTimer = setTimeout(goIdle, FADE_MS + 80);
    } else {
      dimmed = false;
      if (idle) {
        idle = false;
        startLoop();
      }
      attach();
    }
  }
  function goIdle() {
    idle = true;
    detach();
    stopLoop();
    // Leave nothing behind: a resume fades IN over a blank canvas rather than
    // over the last frame of the previous session.
    if (g && cssW) {
      g.clearRect(0, 0, cssW, cssH);
      post.clear();
    }
    renderer?.clear();
  }

  onMount(() => {
    readLight();
    const accent0 = readAccent();
    if (accent0) solid = accent0;
    themeObserver = new MutationObserver(() => {
      const was = light;
      const hadAccent = solid;
      readLight();
      // The custom accent is written INLINE on <html> (lib/theme.js), so the
      // same observer watches the style attribute as the theme.
      const accent = readAccent();
      if (accent) solid = accent;
      if (was !== light || solid !== hadAccent) scene?.setOptions?.(sceneOptions());
    });
    themeObserver.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ["data-theme", "style"],
    });
    const mq = window.matchMedia("(prefers-reduced-motion: reduce)");
    reduced = mq.matches;
    const onMq = () => {
      reduced = mq.matches;
      scene?.setOptions?.(sceneOptions());
    };
    mq.addEventListener("change", onMq);
    const pooled = glPool.pop();
    if (pooled && !pooled.renderer.lost) {
      glSlot.replaceWith(pooled.canvas);
      glCanvas = pooled.canvas;
      renderer = pooled.renderer;
      glHooks = pooled.hooks;
    } else {
      pooled?.renderer.dispose();
      glCanvas = glSlot;
    }
    // A lost context draws nothing until it is restored; the scene keeps
    // reading the music meanwhile and resumes on the restored one.
    glHooks.onRestored = () => {
      sizeCanvas();
      if (scene?.kind === "gl") scene.attach(renderer);
    };
    governor = createGovernor(tier, onTier);
    buildScene();
    sizeCanvas();
    ro = new ResizeObserver(sizeCanvas);
    ro.observe(box);
    startLoop();
    return () => {
      mq.removeEventListener("change", onMq);
    };
  });

  onDestroy(() => {
    themeObserver?.disconnect();
    themeObserver = null;
    detach();
    clearTimeout(idleTimer);
    stopLoop();
    ro?.disconnect();
    // Invalidate any scene still being fetched, so it cannot arrive after the
    // component has gone and hold the whole module graph alive.
    sceneToken++;
    scene?.dispose?.();
    scene = null;
    if (renderer && !renderer.lost && glCanvas && glPool.length < GL_POOL_MAX) {
      // Kept for the next view (see glPool): blank, out of the document, and
      // answering to nobody until it is adopted.
      renderer.clear();
      glHooks.onRestored = null;
      glCanvas.remove();
      glPool.push({ canvas: glCanvas, renderer, hooks: glHooks });
    } else renderer?.dispose();
    renderer = null;
    glCanvas = null;
  });

  // Rebuild only for the things that change a scene's SHAPE. Intensity, the
  // pinned world and the flash policy are pushed into the live scene instead:
  // rebuilding would reset every envelope, which is exactly the frame the user
  // is looking at while they drag a slider in the settings preview.
  let builtKey = "";
  let lastQuality = null;
  $: rebuildIfNeeded(mode, quality, layout);
  function rebuildIfNeeded(m, q, l) {
    const key = `${m}|${q}|${l}`;
    if (key === builtKey) return;
    builtKey = key;
    // Re-resolve the tier only when the SETTING changed. Re-resolving on every
    // rebuild would undo the governor.
    if (q !== lastQuality) {
      lastQuality = q;
      tier = resolveTier(q);
      preset = withPostGain(tierPreset(tier), tier);
      governor?.reset(tier);
    }
    buildScene();
    detach();
    attach();
  }
  // The player binds its cover after this component has mounted, so the
  // occluder arrives late; and it changes size with the viewport, which the
  // observer catches.
  let watched = null;
  $: if (ro && occluder !== watched) {
    if (watched) ro.unobserve(watched);
    watched = occluder;
    if (watched) ro.observe(watched);
    sizeCanvas();
  }
  $: replace(placed);
  function replace(n) {
    if (n) sizeCanvas();
  }
  function sceneOptions() {
    return {
      intensity,
      reducedMotion: reduced,
      orientation: scopeOrientation,
      colour: scopeColour,
      world,
      flash,
      fps,
      light,
      solid,
      eco,
    };
  }
  $: applyOptions(intensity, reduced, scopeOrientation, scopeColour, world, flash, fps, eco);
  function applyOptions() {
    scene?.setOptions?.(sceneOptions());
  }
  // Eco is a GRADE, not a scene: it is pushed into the live scene and the
  // canvas post pass follows it. Nothing is rebuilt, so flipping it never
  // resets an envelope.
  let ecoApplied = null;
  $: if (eco !== ecoApplied) {
    ecoApplied = eco;
    scene?.setOptions?.(sceneOptions());
    sizeCanvas();
  }
  $: if (glCanvas) {
    glCanvas.classList.toggle("dim", dimmed);
    glCanvas.classList.toggle("off", kind !== "gl");
  }
  $: pal.setMode(palette);
  $: applyPaused(paused, active);

  // The artwork: its dominant colour for the palette, its vertical zones for the
  // row of bars, and — for the worlds that draw WITH it — a small copy as a
  // texture. The projector is handed both over the bridge; everywhere else they
  // are resolved from the track.
  let lastCoverUrl = "";
  function useCover(url) {
    if (!url) {
      // A track with no artwork: the last track's must not stay on as the
      // texture of a world that paints with it.
      if (lastCoverUrl) {
        lastCoverUrl = "";
        if (scene?.kind === "gl") scene.setCover?.("");
      }
      return;
    }
    lastCoverUrl = url;
    // The artwork is a TEXTURE only for the worlds that draw WITH it, and all
    // four of those live in the smart catalogue (`artwork`, `stage`, `static`,
    // `vinyl`): the fixed bars, pulse, aurora and scope never sample uCover, so
    // they do not make the browser fetch a second image per track on a mobile
    // link. A change of mode pushes it then — see replaceScene.
    // `setCover` ignores the URL it already holds. (It used to be sent to every
    // GL scene on each new URL — `fresh || smart` — so the default bars strip
    // fetched a 256 px sleeve per track for a texture it never samples: audit
    // webcomp06-11.)
    if (scene?.kind === "gl" && mode === "smart") scene.setCover?.(url);
  }

  // THE APP'S ONE COVER DECODER (`lib/coverpalette.js`, the blurred backdrop's
  // own): one decode per URL, one bounded cache, and the same answer for the
  // ground and for the bars. It is resolved through a glob rather than a static
  // import so this view still builds and draws if that module is ever moved or
  // absent — and so that nothing about a sleeve is ever decoded twice here.
  const coverModules = import.meta.glob("../lib/coverpalette*.js");
  let coverPaletteFn;
  async function coverPalette(url) {
    if (coverPaletteFn === undefined) {
      coverPaletteFn = null;
      const load = coverModules["../lib/coverpalette.js"];
      if (load) {
        try {
          const m = await load();
          const fn = m.paletteFor || m.default?.paletteFor || (typeof m.default === "function" ? m.default : null);
          if (typeof fn === "function") coverPaletteFn = fn;
        } catch {
          coverPaletteFn = null;
        }
      }
    }
    if (!coverPaletteFn) return null;
    try {
      return (await coverPaletteFn(url)) || null;
    } catch {
      return null;
    }
  }

  $: if (coverRgb) pal.setCover(coverRgb);
  $: if (coverUrl) useCover(loResCover(coverUrl, 256) || coverUrl);
  else if (external) useCover("");
  // The PROJECTOR is told the artwork over the bridge (its colour and its URL)
  // rather than resolving it from a track: its zones come from the same shared
  // decoder, from the URL it already carries, so a beamer's row is coloured by
  // the sleeve exactly as the player's is.
  let externalFor = null;
  $: if (external && coverUrl && coverUrl !== externalFor) {
    externalFor = coverUrl;
    loadCoverUrl(coverUrl);
  }
  // Once per TRACK: `$current` is handed over again on every progress tick
  // (four times a second), and this asked for the artwork and re-set the
  // palette on each one — measured, thirteen requests for a cover in three
  // seconds of the full-screen player when the cover answered 404 (a failure
  // is deliberately not memoised by dominantColor).
  let coverFor = null;
  $: if (!external && !coverRgb && $current) {
    const key = trackRef($current) + "|" + ($current.album?.cover || "");
    if (key !== coverFor) {
      coverFor = key;
      loadCover($current);
    }
  }
  async function loadCover(t) {
    const url =
      resolveCover(get(offlineCovers), t.album?.cover) ||
      (trackRef(t) ? api.coverUrl(trackRef(t)) : "");
    if (!url) {
      // No artwork at all: no texture and the accent, not the last sleeve.
      coverSeq++;
      useCover("");
      pal.setZones(null);
      pal.setCover(null);
      return;
    }
    loadCoverUrl(url);
  }

  // One per artwork asked for: a decode that lands after a newer one (the
  // previous track's sleeve, slower off the network) is dropped instead of
  // colouring the current track (audit webcomp06-10).
  let coverSeq = 0;
  async function loadCoverUrl(url) {
    const mine = ++coverSeq;
    useCover(loResCover(url, 256) || url);
    // One decode of the sleeve: its horizontal zones colour the row band by
    // band, and its vivid colour is the accent the rest of the palette draws
    // with. The old extractor is only asked when the shared module is not in
    // the tree — there is never a second decode of the same artwork — and a
    // sleeve that cannot be READ goes back to the accent rather than keeping
    // the last track's colours (the app's documented fallback).
    const palette = await coverPalette(url);
    if (mine !== coverSeq) return;
    if (palette) {
      pal.setZones(zonesOfPalette(palette));
      pal.setCover(palette.vivid || palette.dominant || palette.average);
      return;
    }
    pal.setZones(null);
    if (!coverPaletteFn) {
      let rgb = null;
      try {
        rgb = await dominantColor(url);
      } catch {
        rgb = null;
      }
      if (mine === coverSeq) pal.setCover(rgb);
    } else pal.setCover(null);
  }
</script>

<div class="viz-host" bind:this={box} class:hidden={mode === "off"}>
  <canvas bind:this={canvas} class:dim={dimmed} class:off={kind !== "2d"} aria-hidden="true"></canvas>
  <!-- Its classes are set from the script: the element may be a pooled one. -->
  <canvas bind:this={glSlot} class="off" aria-hidden="true"></canvas>
  <!-- The 2D scenes' bloom, drawn at a fifth of the size and stretched by the
       compositor. The GL scenes do their own, on the GPU. -->
  <canvas
    bind:this={bloomCanvas}
    class="bloom"
    class:dim={dimmed}
    class:off={!posting || kind !== "2d"}
    aria-hidden="true"
  ></canvas>
  {#if posting && grainUrl && kind === "2d"}
    <div class="grain" class:dim={dimmed} style="background-image:url({grainUrl})"></div>
  {/if}
</div>

<style>
  .viz-host {
    position: absolute;
    inset: 0;
    overflow: hidden;
    pointer-events: none;
    /* The bloom blends with the scene under it and with nothing else on the
       page: without this, `mix-blend-mode` would reach through to whatever the
       player happens to be sitting on. */
    isolation: isolate;
  }
  .viz-host.hidden {
    display: none;
  }
  canvas {
    position: absolute;
    inset: 0;
    display: block;
    width: 100%;
    height: 100%;
    opacity: 1;
    transition: opacity 0.6s ease;
  }
  canvas.off {
    display: none;
  }
  canvas.dim,
  .grain.dim {
    opacity: 0;
  }
  /* The 2D bloom is a fifth of the frame, stretched back over it. */
  canvas.bloom {
    mix-blend-mode: screen;
    will-change: transform;
  }
  .grain {
    position: absolute;
    inset: -96px;
    background-repeat: repeat;
    mix-blend-mode: screen;
    opacity: 0.05;
    pointer-events: none;
    animation: grain-drift 0.6s steps(6, end) infinite;
    transition: opacity 0.6s ease;
    will-change: transform;
  }
  @keyframes grain-drift {
    0% { transform: translate3d(0, 0, 0); }
    20% { transform: translate3d(-13px, 7px, 0); }
    40% { transform: translate3d(9px, -11px, 0); }
    60% { transform: translate3d(-5px, -6px, 0); }
    80% { transform: translate3d(11px, 4px, 0); }
    100% { transform: translate3d(0, 0, 0); }
  }
  @media (prefers-reduced-motion: reduce) {
    canvas {
      transition-duration: 0.2s;
    }
    .grain {
      animation: none;
    }
  }
</style>
