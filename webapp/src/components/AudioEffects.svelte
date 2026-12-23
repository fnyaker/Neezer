<script>
  // Settings UI for the opt-in DSP chain (see lib/audio/graph.js): volume
  // normalization, bass enhancement and a 10-band equalizer. Everything writes
  // to the persisted fx.* stores, which the audio graph subscribes to live.
  import Slider from "./Slider.svelte";
  import { tick, onMount, onDestroy } from "svelte";
  import { get } from "svelte/store";
  import {
    player,
    eqEnabled,
    eqBands,
    bassBoost,
    fxGain,
    fxGainAuto,
    normalization,
    lastNormalization,
    fxPresets,
    crossfadeEnabled,
    crossfadeSeconds,
    crossfadeOnSkip,
    crossfadeSkipSeconds,
    trimSilence,
    trimThresholdDb,
    resumePlaylists,
    audioOutput,
    nativePlayer,
    nativeFault,
    glitchRoutes,
    saveFxPreset,
    applyFxPreset,
    deleteFxPreset,
    editFxPreset,
    newPresetId,
    usedFxPreset,
    toasts,
  } from "../lib/stores.js";
  import {
    EQ_FREQS,
    EQ_MIN_DB,
    EQ_MAX_DB,
    currentLoudness,
    preampDb,
    soundForecast,
  } from "../lib/audio/graph.js";
  import {
    NORM_NOTCHES,
    PREAMP_MAX_DB,
    PREAMP_MIN_DB,
    PREAMP_STEP_DB,
  } from "../lib/audio/loudness.js";
  import {
    createBallistics,
    createLamp,
    subscribeSaturation,
  } from "../lib/audio/saturation.js";
  import {
    EQ_BAND_COUNT,
    activePresetId,
    createMeterSession,
    curvePath,
    fmtDb,
    freeName,
    presetItems,
    presetNeedsUpdate,
    updatedPreset,
  } from "../lib/eqpresets.js";
  import { outputPlan, retryNow } from "../lib/audio/output.js";
  import { REMOTE } from "../lib/remote/mode.js";
  import {
    describeBalance,
    panSettings,
    resetBalance,
    setBalance,
    setMono,
  } from "../lib/audio/pan.js";
  import {
    nativeAudioAvailable,
    nativeDspAvailable,
    nativePanAvailable,
    nativeChoiceOn,
    faultHolds,
    clearNativeFault,
  } from "../lib/audio/nativeplayer.js";
  import { start as presetAccount, sync as presetSync } from "../lib/presetaccount.js";
  import PresetSheet from "./PresetSheet.svelte";
  import { fade } from "../lib/motion.js";
  import Icon from "./Icon.svelte";

  // -- where the sound goes (lib/audio/output.js) ------------------------------
  const OUTPUT_MODES = [
    { id: "auto", label: "Automatique", short: "Auto" },
    { id: "direct", label: "Directe" },
    { id: "graph", label: "Traitée" },
  ];
  const KIND_LABEL = {
    bluetooth: "Bluetooth",
    wired: "Filaire",
    usb: "USB",
    speaker: "Haut-parleur",
    hdmi: "HDMI",
    other: "Autre sortie",
  };
  $: plan = $outputPlan;
  $: route = plan.route;
  $: routeText =
    route.kind === "unknown"
      ? ""
      : route.source === "latency"
        ? "Bluetooth probable (latence de sortie)"
        : `${KIND_LABEL[route.kind] || "Sortie"}${route.name ? " · " + route.name : ""}`;
  // The verdict on the output playing now (lib/audio/output.js), if any.
  $: verdict = $glitchRoutes[route.key] || null;
  $: whyText = {
    setting: "choisie ici",
    glitch: "le son se hachait en lecture traitée sur cette sortie",
    probing: "nouvel essai après un son haché — le lecteur écoute",
    default: routeText || "",
    native: routeText || "",
  }[plan.why];
  // The Android app's own player (lib/audio/nativeplayer.js): only offered
  // where the app has one.
  const nativeOffered = nativeAudioAvailable();
  // On by default where the app's player carries the effects too; what the
  // switch shows is the setting, a failure below it says what plays instead.
  $: nativeOn = nativeChoiceOn($nativePlayer);
  $: nativeFailed = nativeOn && faultHolds($nativeFault);
  $: native = nativeOffered && nativeOn && !nativeFailed;
  $: retryText =
    plan.why === "glitch" && plan.retryAt
      ? `Nouvel essai vers ${fmtTime(plan.retryAt)}, ou dès que la sortie se reconnecte.`
      : "Nouvel essai au prochain titre.";
  // The equalizer and the bass lift change the sound on its way THROUGH the
  // processor, which the direct path does not go through.
  // The app's own player runs them itself (bridge 6: the Rust chain).
  const nativeDsp = nativeDspAvailable();
  $: dspNote = plan.direct && !(plan.why === "native" && nativeDsp) ? "Inactif en lecture directe." : "";
  function fmtTime(ts) {
    try {
      return new Date(ts).toLocaleTimeString("fr-FR", { hour: "2-digit", minute: "2-digit" });
    } catch {
      return "";
    }
  }

  // -- mono and balance (lib/audio/pan.js) -----------------------------------
  // These change the AUDIBLE output only: the graph's analysers tap before the
  // stage, so the rhythm analysis and the visualizer keep the original stereo.
  $: pan = $panSettings;
  const nativePan = nativePanAvailable();
  $: panDisabled = plan.direct && !(plan.why === "native" && nativePan);
  $: panText = describeBalance(pan.balance);
  $: panSummary = `${pan.mono ? "Mono" : "Stéréo"} · ${panText}`;

  function onPanMono() {
    if (!panDisabled) setMono(!pan.mono);
  }
  function onPanBalance(e) {
    setBalance(e.detail);
  }
  function onPanReset() {
    if (!panDisabled) resetBalance();
  }

  // The normalisation: a switch, and five notches for its level.
  const NOTCH_LABELS = ["Basse", "Assez basse", "Normale", "Assez élevée", "Élevée"];
  $: normOn = $normalization !== "off";
  $: notch = NORM_NOTCHES.indexOf(normOn ? $normalization : $lastNormalization);

  // Master output volume — the same store the desktop player bar drives, exposed
  // here so it's reachable on mobile (where the player bar is hidden) and so the
  // user can pull the level down to offset the EQ / bass boost.
  $: volPct = Math.round(($player.muted ? 0 : $player.volume) * 100);

  function freqLabel(hz) {
    return hz >= 1000 ? hz / 1000 + "k" : String(hz);
  }

  function setBand(i, v) {
    const next = $eqBands.slice();
    next[i] = Math.max(EQ_MIN_DB, Math.min(EQ_MAX_DB, +v || 0));
    eqBands.set(next);
  }

  function toggleEq() {
    eqEnabled.set(!$eqEnabled);
  }

  function useNormalization(id) {
    normalization.set(id);
  }

  function setBass(v) {
    bassBoost.set(+v || 0);
  }

  $: bassPct = Math.round($bassBoost * 100);

  // -- the « Gain » bar ---------------------------------------------------------
  // Only the page's processed path carries it: the direct one multiplies nothing.
  $: gainOff = plan.direct;
  // What the current settings ask of the title playing (lib/audio/forecast.js):
  // read again when one of them moves, or the title does. A formula, no listening.
  const RISK_TEXT = { possible: "Risque de saturation", sure: "Saturation probable" };
  let gainShown = 0;
  let risk = "none";
  $: judgeGain($eqEnabled, $eqBands, $bassBoost, $normalization, $fxGain, $fxGainAuto, pan, $player, gainOff);
  function judgeGain() {
    const loudness = currentLoudness();
    gainShown = $fxGainAuto && !gainOff ? preampDb(loudness) : $fxGain;
    risk = gainOff || $player.muted ? "none" : soundForecast(loudness).risk;
  }

  // The faders are vertical columns on a wide screen with a mouse, and horizontal
  // rows on a phone or any touch screen (the same query as the style sheet's).
  const FADER_ROWS = "(max-width: 720px), (pointer: coarse)";
  let faderRows = typeof matchMedia === "function" && matchMedia(FADER_ROWS).matches;
  onMount(() => {
    const m = matchMedia(FADER_ROWS);
    const follow = () => (faderRows = m.matches);
    follow();
    m.addEventListener("change", follow);
    return () => m.removeEventListener("change", follow);
  });

  // -- transitions -----------------------------------------------------------
  // Tenths of a second. A length stored by an older version (1,25 s) stays what
  // it is, and is read as it is, until a hand moves it.
  const seconds = (v) => `${(+v).toFixed(2).replace(/0$/, "").replace(".", ",")} s`;
  $: fadeLabel = $crossfadeSeconds <= 0 ? "enchaîné direct" : seconds($crossfadeSeconds);
  $: skipFadeLabel = $crossfadeSkipSeconds <= 0 ? "coupe douce" : seconds($crossfadeSkipSeconds);

  // -- the equalizer's presets (the rules live in lib/eqpresets.js) ----------
  // A saved preset captures the whole chain (EQ + bass + normalisation), so it
  // restores a complete listening setup — "casque", "voiture", "nuit" — not just
  // a curve. Naming happens in an inline field rather than window.prompt: the
  // native dialog is blocked outright in some embedded webviews (including the
  // Android app's), and it looks nothing like the rest of the app.
  let pickedId = null;
  let naming = false;
  let draftName = "";
  let nameInput;
  let choosing = false; // the sheet is open
  let held = null; // what played when it opened, for « Revenir »

  $: chain = { eq: $eqEnabled, bands: $eqBands, bass: $bassBoost, gain: $fxGain, gainAuto: $fxGainAuto, norm: $normalization };
  $: items = presetItems($fxPresets);
  $: activeId = activePresetId(items, chain);
  // What the person clicked (or last applied), even after they move a slider:
  // that is the preset "Mettre à jour" writes. Without a click, the preset the
  // chain matches is the natural selection; with neither, a custom setting.
  $: picked = items.find((p) => p.id === pickedId) || null;
  $: selected = picked || items.find((p) => p.id === activeId) || null;
  $: dirty = !!selected && !selected.builtin && presetNeedsUpdate(selected, chain);

  function usePreset(p) {
    if (!p) return;
    if (p.builtin) {
      eqBands.set(p.bands.slice());
      eqEnabled.set(true);
    } else {
      applyFxPreset(p);
    }
    pickedId = p.id;
    usedFxPreset(p.id);
    // No toast: the card names the preset, and a second toast would only stack
    // under the next action's.
  }

  function openPresets() {
    held = { chain: { ...chain, bands: chain.bands.slice() }, picked: pickedId, tried: false };
    naming = false;
    choosing = true;
  }
  function tryPreset(p) {
    if (held) held = { ...held, tried: true };
    usePreset(p);
  }
  // The five values a preset can touch, as they were: heard again at once.
  function revert() {
    const c = held.chain;
    eqBands.set(c.bands.slice());
    eqEnabled.set(c.eq);
    bassBoost.set(c.bass);
    fxGain.set(c.gain);
    fxGainAuto.set(c.gainAuto);
    normalization.set(c.norm);
    pickedId = held.picked;
    held = { ...held, tried: false };
  }
  function renamePreset({ preset, name }) {
    editFxPreset(preset.id, { name: freeName(name, get(fxPresets).filter((x) => x.id !== preset.id)) });
  }
  function copyPreset(p) {
    // A built-in is a curve; its copy is a preset of mine, whole.
    const source = p.builtin
      ? { eq: true, bands: p.bands.slice(), bass: 0, gain: 0, norm: "off" }
      : get(fxPresets).find((x) => x.id === p.id);
    if (!source) return;
    const copy = { ...source, id: newPresetId(), name: freeName(p.name, items) };
    delete copy.fav;
    fxPresets.update((list) => [...list, copy]);
  }

  async function openNaming() {
    naming = true;
    draftName = "";
    await tick();
    nameInput?.focus();
  }
  function confirmSave() {
    const saved = saveFxPreset(draftName);
    if (!saved) {
      nameInput?.focus();
      return;
    }
    naming = false;
    draftName = "";
    // saveFxPreset answers with the snapshot it BUILT; re-saving an existing
    // name keeps the stored row's id, so select what storage actually holds.
    const stored = get(fxPresets).find(
      (p) => String(p.name).toLowerCase() === saved.name.toLowerCase()
    );
    pickedId = (stored || saved).id;
    toasts.push(`Préréglage « ${saved.name} » enregistré`);
    usedFxPreset(pickedId);
  }
  function cancelSave() {
    naming = false;
    draftName = "";
  }
  function onNameKey(e) {
    if (e.key === "Enter") confirmSave();
    else if (e.key === "Escape") cancelSave();
  }

  function restorePreset(p) {
    if (!p) return;
    fxPresets.update((list) => {
      const i = list.findIndex((x) => x.id === p.id);
      if (i < 0) return [...list, p];
      const next = list.slice();
      next[i] = p;
      return next;
    });
  }

  // "Mettre à jour" writes the current curve and bass lift into the selected
  // user preset. The previous row rides in the toast, so undo is one tap and
  // there is no confirmation dialog in the way.
  function updateCurrent() {
    if (!selected || selected.builtin) return;
    const before = $fxPresets.find((p) => p.id === selected.id);
    const next = updatedPreset(before, chain);
    if (!next) return;
    fxPresets.update((list) => list.map((p) => (p.id === next.id ? next : p)));
    pickedId = next.id;
    toasts.push(`Préréglage « ${next.name} » mis à jour`, "info", 2600, {
      label: "Annuler",
      run: () => restorePreset(before),
    });
  }

  function removeCustom(p) {
    if (!p || p.builtin) return;
    const at = $fxPresets.findIndex((x) => x.id === p.id);
    if (at < 0) return;
    const removed = $fxPresets[at];
    deleteFxPreset(p.id);
    if (pickedId === p.id) pickedId = null;
    toasts.push(`Préréglage « ${p.name} » supprimé`, "info", 2600, {
      label: "Annuler",
      run: () =>
        fxPresets.update((list) => {
          if (list.some((x) => x.id === removed.id)) return list;
          const next = list.slice();
          next.splice(Math.min(at, next.length), 0, removed);
          return next;
        }),
    });
  }

  // -- the live level meter (lib/audio/saturation.js) -----------------------
  // One reading per frame of the display, and only while the card is on screen in
  // a visible page. The bars, their peak marks and the lamp are written straight
  // to the DOM as transforms, and only when they moved by half a pixel: Svelte's
  // update pass over ten faders has nothing to say about them.
  let eqCard = null;
  let cardVisible = false;
  const fills = new Array(EQ_BAND_COUNT).fill(null);
  const marks = new Array(EQ_BAND_COUNT).fill(null);
  const glide = createBallistics(EQ_BAND_COUNT);
  const lamp = createLamp();
  let lampEl = null;
  let lampOn = false;
  let meterAvailable = false;
  let meterReason = "idle";
  let meterMeasured = false;
  // The readout is written straight to its three spans, not through Svelte: a
  // `stats = {...}` at 5 Hz re-ran the component's update pass 5 times a
  // second over fifteen preset chips and ten faders for three numbers, which
  // measured 98 ms of main thread a second in the phone profile. The engine's
  // own tick costs 8.
  const readValues = { peak: -96, headroom: 96, reduction: 0 };
  const readEls = { peak: null, headroom: null, reduction: null };
  let lastReadAt = 0;
  const nowMs = () =>
    typeof performance !== "undefined" && performance.now ? performance.now() : Date.now();
  $: meterState = !meterAvailable ? "off" : meterMeasured ? "live" : "pending";

  function paintReadout() {
    if (readEls.peak) readEls.peak.textContent = fmtDb(readValues.peak);
    if (readEls.headroom) readEls.headroom.textContent = fmtDb(readValues.headroom);
    if (readEls.reduction) {
      readEls.reduction.textContent = fmtDb(readValues.reduction);
      readEls.reduction.classList.toggle("lit", readValues.reduction >= 0.1);
    }
  }
  function readout(node, which) {
    readEls[which] = node;
    paintReadout();
    return {
      destroy() {
        if (readEls[which] === node) readEls[which] = null;
      },
    };
  }

  // `use:levelBar={i}` / `use:peakMark={i}`: the nodes exist only while the bars
  // are rendered, so registration follows mount/unmount.
  const register = (list, values, name) => (node, i) => {
    list[i] = node;
    node.style.setProperty(name, values[i].toFixed(3));
    return {
      destroy() {
        if (list[i] === node) list[i] = null;
      },
    };
  };
  const levelBar = register(fills, glide.level, "--lvl");
  const peakMark = register(marks, glide.mark, "--pk");

  const drawn = { "--lvl": new Float32Array(EQ_BAND_COUNT), "--pk": new Float32Array(EQ_BAND_COUNT) };
  function put(list, values, name) {
    const was = drawn[name];
    for (let i = 0; i < EQ_BAND_COUNT; i++) {
      const v = values[i];
      // A track is 170 to 330 px long: under a five-hundredth nothing moves.
      if (Math.abs(v - was[i]) < 0.002 && (v > 0 || was[i] === 0)) continue;
      was[i] = v;
      list[i]?.style.setProperty(name, v.toFixed(3));
    }
  }
  function paintBars(bands, now) {
    glide.step(bands, now);
    put(fills, glide.level, "--lvl");
    put(marks, glide.mark, "--pk");
  }
  function paintLamp(reduction, now) {
    const on = lamp(reduction, now);
    if (on === lampOn) return;
    lampOn = on;
    lampEl?.classList.toggle("on", on);
    lampEl?.setAttribute("aria-label", on ? "Limiteur actif" : "Limiteur au repos");
  }
  // The card can lose its reading (direct path, page left) with bars still up:
  // they fall as they do on a silence, then the frames stop.
  let falling = 0;
  function settle() {
    cancelAnimationFrame(falling);
    const go = () => {
      const now = nowMs();
      paintBars(null, now);
      paintLamp(0, now);
      falling = glide.still && !lampOn ? 0 : requestAnimationFrame(go);
    };
    go();
  }

  function onSaturation(snap) {
    if (!snap) return;
    const now = nowMs();
    if (!snap.available) {
      if (meterAvailable || readValues.peak !== -96) {
        meterAvailable = false;
        meterMeasured = false;
        readValues.peak = -96;
        readValues.headroom = 96;
        readValues.reduction = 0;
        settle();
      }
      if (snap.reason !== meterReason) meterReason = snap.reason || "idle";
      return;
    }
    if (!meterAvailable) {
      meterAvailable = true;
      meterReason = "";
    }
    if (snap.measured !== meterMeasured) meterMeasured = snap.measured;
    if (falling) {
      cancelAnimationFrame(falling);
      falling = 0;
    }
    paintBars(snap.bands, now);
    paintLamp(snap.reductionDb, now);

    if (now - lastReadAt >= 250) {
      lastReadAt = now;
      const peak = Math.round((+snap.peakDb || 0) * 10) / 10;
      const headroom = Math.round((+snap.headroomDb || 0) * 10) / 10;
      const reduction = Math.round((+snap.reductionDb || 0) * 10) / 10;
      if (
        peak !== readValues.peak ||
        headroom !== readValues.headroom ||
        reduction !== readValues.reduction
      ) {
        readValues.peak = peak;
        readValues.headroom = headroom;
        readValues.reduction = reduction;
        paintReadout();
      }
    }

  }

  // The engine's tap costs about 0.46 s of main thread a minute; it is worth
  // paying only while this card is on screen in a visible page. Scrolling the
  // equalizer out of view, switching tab, or leaving Réglages stops it.
  const meter = createMeterSession(subscribeSaturation, onSaturation);

  onMount(() => {
    // The account's presets: one request for the visit.
    presetAccount();
    presetSync();
    let io = null;
    const sync = () => {
      if (cardVisible && document.visibilityState !== "hidden") meter.start();
      else meter.stop();
    };
    const onVisibility = () => sync();
    document.addEventListener("visibilitychange", onVisibility);
    if (typeof IntersectionObserver === "function") {
      io = new IntersectionObserver(
        (entries) => {
          cardVisible = !!entries[entries.length - 1]?.isIntersecting;
          sync();
        },
        { rootMargin: "160px 0px" }
      );
      io.observe(eqCard);
    } else {
      cardVisible = true;
      sync();
    }
    return () => {
      io?.disconnect();
      document.removeEventListener("visibilitychange", onVisibility);
    };
  });
  onDestroy(() => {
    meter.stop();
    cancelAnimationFrame(falling);
  });

  $: unavailableText = native
    ? "Mesure indisponible avec le lecteur de l'application."
    : meterReason === "direct"
      ? "Mesure indisponible en lecture directe : le son ne traverse pas l'égaliseur."
      : "Mesure pendant la lecture.";

</script>

<section class="card">
  <h2><Icon name="speaker" size={18} /> Sortie audio</h2>
  {#if nativeOffered}
    <button class="toggle native-tg" role="switch" aria-checked={nativeOn} on:click={() => nativePlayer.set(!nativeOn)}>
      <span class="tg-txt">
        <span class="tg-title">Lecteur de l'application</span>
      </span>
      <span class="sw" class:on={nativeOn}><span class="knob"></span></span>
    </button>
    {#if nativeFailed}
      <div class="out-next native-fail">
        <span class="muted">Lecteur Android indisponible.</span>
        <button class="g-retry" on:click={clearNativeFault}>Réessayer maintenant</button>
      </div>
    {/if}
  {/if}
  <div class="seg out-seg" class:dimmed={native} role="radiogroup" aria-label="Sortie audio">
    {#each OUTPUT_MODES as m}
      <button
        class="seg-btn"
        class:sel={$audioOutput === m.id}
        role="radio"
        aria-checked={$audioOutput === m.id}
        aria-label={m.label}
        disabled={native}
        on:click={() => audioOutput.set(m.id)}
      >
        {#if m.short}<span class="long">{m.label}</span><span class="short">{m.short}</span>{:else}{m.label}{/if}
      </button>
    {/each}
  </div>
  <div class="out-status" class:direct={plan.direct}>
    <span class="out-ico"><Icon name={route.kind === "bluetooth" ? "bluetooth" : "speaker"} size={16} /></span>
    <span class="out-txt">
      <span class="out-mode">{plan.why === "native" ? "Lecteur Android" : plan.direct ? "Lecture directe" : "Lecture traitée"}</span>
      {#if whyText}<span class="muted out-why">{whyText}</span>{/if}
      {#if plan.why === "glitch" && routeText}<span class="muted out-why">{routeText}</span>{/if}
    </span>
  </div>
  {#if plan.why === "glitch" && verdict}
    <div class="out-next">
      <span class="muted">{retryText}</span>
      <button class="g-retry" on:click={() => retryNow(route.key)}>Réessayer maintenant</button>
    </div>
  {/if}
</section>

<!-- Mono and LEFT/RIGHT balance: a stage inside the processed graph, after the
     limiter and before the look-ahead, so the analysers keep the original
     stereo. Direct playback has no graph to put it in: the controls are
     disabled and say so. A remote control drives somebody else's output, so
     the card is not shown there at all. -->
{#if !REMOTE}
<section class="card">
  <h2><Icon name="volume" size={18} /> Mono et balance</h2>

  <div class="block">
    <button
      class="toggle pan-toggle"
      role="switch"
      aria-checked={pan.mono}
      aria-describedby={panDisabled ? "pan-hint" : undefined}
      disabled={panDisabled}
      on:click={onPanMono}
    >
      <span class="tg-txt">
        <span class="tg-title">Mono</span>
      </span>
      <span class="sw" class:on={pan.mono}><span class="knob"></span></span>
    </button>

    <div class="slider-row pan-balance" class:dim={panDisabled}>
      <span class="s-label">Gauche</span>
      <Slider
        min={-1}
        max={1}
        step={0.01}
        origin={0}
        value={pan.balance}
        disabled={panDisabled}
        on:input={onPanBalance}
        label="Balance gauche-droite"
        text={describeBalance}
        describedby={panDisabled ? "pan-hint" : null}
      />
      <span class="s-label pan-right">Droite</span>
    </div>

    <div class="pan-foot">
      <span class="pan-value">{panSummary}</span>
      <button
        class="chip pan-reset"
        class:chip-active={pan.balance === 0}
        aria-pressed={pan.balance === 0}
        aria-label="Remettre la balance au centre"
        disabled={panDisabled}
        on:click={onPanReset}
      >
        Centre
      </button>
    </div>

    <!-- Only the reason a control is off; « Appliqué immédiatement » was a help
         line (CLAUDE.md rule 5). -->
    {#if panDisabled}
      <p id="pan-hint" class="muted pan-hint">Disponible en lecture traitée.</p>
    {/if}
  </div>
</section>
{/if}

<section class="card">
  <h2><Icon name="sliders" size={18} /> Audio</h2>

  <!-- Master volume ------------------------------------------------------- -->
  <div class="block">
    <div class="block-head">
      <span class="block-title">Volume</span>
    </div>
    <div class="slider-row">
      <button class="vbtn" on:click={() => player.toggleMute()} aria-label="Muet">
        <Icon name={$player.muted || $player.volume === 0 ? "mute" : "volume"} size={18} />
      </button>
      <div class="vol"><Slider
        value={$player.muted ? 0 : $player.volume}
        on:input={(e) => player.setVolume(e.detail)}
        label="Volume de sortie"
        text={(v) => `${Math.round(v * 100)} %`}
      /></div>
      <span class="val">{volPct}%</span>
    </div>
  </div>

  <!-- Volume normalization ------------------------------------------------ -->
  <div class="block">
    <button
      class="toggle"
      role="switch"
      aria-checked={normOn}
      on:click={() => useNormalization(normOn ? "off" : $lastNormalization)}
    >
      <span class="tg-txt">
        <span class="tg-title">Normalisation du volume</span>
      </span>
      <span class="sw" class:on={normOn}><span class="knob"></span></span>
    </button>
    <div class="slider-row" class:dim={!normOn}>
      <Slider
        value={notch}
        min={0}
        max={NORM_NOTCHES.length - 1}
        step={1}
        dots
        disabled={!normOn}
        label="Niveau de la normalisation"
        text={(i) => NOTCH_LABELS[i]}
        on:input={(e) => useNormalization(NORM_NOTCHES[e.detail])}
      />
      <span class="s-val">{NOTCH_LABELS[notch]}</span>
    </div>
  </div>

  <!-- Bass boost ---------------------------------------------------------- -->
  <div class="block">
    <div class="block-head">
      <span class="block-title">Amélioration des basses</span>
      {#if dspNote}<span class="muted block-hint"><span class="off-note">{dspNote}</span></span>{/if}
    </div>
    <div class="slider-row">
      <Slider
        value={$bassBoost}
        on:input={(e) => setBass(e.detail)}
        label="Amplification des basses"
        text={(v) => `${Math.round(v * 100)} %`}
      />
      <span class="val">{bassPct}%</span>
    </div>
  </div>
</section>

<!-- The equaliser: its presets first (a shortcut to a curve), then the ten
     faders with the live level of each band above them. The meter is read from
     lib/audio/saturation.js, pre-limiter, so it can say how hard the safety
     limiter is working — which is the whole point of the warning. -->
<section class="card eq-card" bind:this={eqCard}>
  <h2><Icon name="sliders" size={18} /> Égaliseur</h2>
  {#if dspNote}<p class="muted sub"><span class="off-note">{dspNote}</span></p>{/if}

  <button class="toggle" role="switch" aria-checked={$eqEnabled} on:click={toggleEq}>
    <span class="tg-txt">
      <span class="tg-title">Égaliseur 10 bandes</span>
    </span>
    <span class="sw" class:on={$eqEnabled}><span class="knob"></span></span>
  </button>

  <!-- The preset in force, on one line whatever their number; the list is a
       sheet. The line under its name says what the preset holds. -->
  <button type="button" class="pnow" aria-haspopup="dialog" on:click={openPresets}>
    <svg class="pcurve" viewBox="0 0 56 28" width="56" height="28" aria-hidden="true">
      <path class="zero" d="M2 14H54" />
      <path d={curvePath($eqBands, 56, 28)} />
    </svg>
    <span class="pn-txt">
      <span class="pn-name">{selected ? selected.name : "Réglage personnalisé"}</span>
      <span class="pn-what" class:mod={dirty} aria-live="polite"
        >{dirty
          ? "Modifié"
          : !selected
            ? "Non enregistré"
            : selected.builtin
              ? "Égaliseur"
              : "Égaliseur, basses, gain, normalisation"}</span
      >
    </span>
    <Icon name="chevronRight" size={18} />
  </button>

  {#if naming}
    <div class="naming">
      <input
        bind:this={nameInput}
        bind:value={draftName}
        on:keydown={onNameKey}
        placeholder="Nom du préréglage"
        aria-label="Nom du préréglage"
        maxlength="40"
      />
      <button class="pill sm" on:click={confirmSave} disabled={!draftName.trim()}>
        <Icon name="check" size={15} /> Enregistrer
      </button>
      <button class="ghost sm" on:click={cancelSave}>Annuler</button>
    </div>
  {:else}
    <div class="pactions">
      {#if selected && !selected.builtin}
        <button class="upd" on:click={updateCurrent} disabled={!dirty}>
          <Icon name="check" size={16} /> Mettre à jour
        </button>
      {/if}
      <button class="save" on:click={openNaming}><Icon name="plus" size={16} /> Enregistrer sous</button>
    </div>
  {/if}

  <!-- The live meter, bars painted by hand ---------------------------------- -->
  <div class="meter-block" class:off={!meterAvailable}>
    <!-- A fixed two-line status box: the readout (label over value) or the
         reason there is none. Whichever it holds, the faders stay put. -->
    <div class="meter-head">
      <span class="meter-title"><Icon name="activity" size={14} /> Niveau par bande</span>
      <span class="meter-status">
        {#if meterState === "live"}
          <span class="meter-read meter-cells">
            <span class="mcell"><span class="mk">Pic</span> <span class="mv" use:readout={"peak"}></span></span>
            <span class="mcell"><span class="mk">Marge</span> <span class="mv" use:readout={"headroom"}></span></span>
            <span class="mcell"><span class="mk">Limiteur <span class="lamp" role="img" aria-label="Limiteur au repos" bind:this={lampEl}></span></span> <span class="mv" use:readout={"reduction"}></span></span>
          </span>
        {:else if meterState === "pending"}
          <span class="meter-read meter-msg">Mesure en cours…</span>
        {:else}
          <span class="meter-read meter-msg meter-offtxt">{unavailableText}</span>
        {/if}
      </span>
    </div>

    <div class="eq" class:dim={!$eqEnabled}>
      {#each EQ_FREQS as hz, i}
        <div class="band">
          <span class="gain">{$eqBands[i] > 0 ? "+" : ""}{$eqBands[i]}<span class="unit">&nbsp;dB</span></span>
          <div class="fader">
            <Slider
              vertical={!faderRows}
              min={EQ_MIN_DB}
              max={EQ_MAX_DB}
              step={1}
              origin={0}
              value={$eqBands[i]}
              disabled={!$eqEnabled}
              on:input={(e) => setBand(i, e.detail)}
              label={freqLabel(hz) + " Hz"}
              text={(v) => fmtDb(v, { plus: true })}
            >
              <span slot="rail" class="fader-live">
                <span class="fader-level" use:levelBar={i}></span>
                <span class="fader-peak" use:peakMark={i}></span>
              </span>
            </Slider>
          </div>
          <span class="freq">{freqLabel(hz)}</span>
        </div>
      {/each}
    </div>

    <!-- One preamplifier for the whole chain, and what the settings ask of the
         limiter: the words have their line, nothing moves when they come. -->
    <div class="preamp">
      <div class="preamp-head">
        <span class="block-title">Gain</span>
        <span class="risk" class:sure={risk === "sure"} role="status">
          {#key risk}
            {#if RISK_TEXT[risk]}
              <span class="risk-in" transition:fade><Icon name="alert" size={15} />{RISK_TEXT[risk]}</span>
            {/if}
          {/key}
        </span>
      </div>
      <div class="slider-row" class:dim={gainOff}>
        <Slider
          value={gainShown}
          min={PREAMP_MIN_DB}
          max={PREAMP_MAX_DB}
          step={PREAMP_STEP_DB}
          origin={0}
          disabled={gainOff || $fxGainAuto}
          label="Gain"
          text={(v) => fmtDb(v, { plus: true })}
          on:input={(e) => fxGain.set(e.detail)}
        />
        <span class="s-val">{fmtDb(gainShown, { plus: true })}</span>
      </div>
      <button
        class="toggle"
        role="switch"
        aria-checked={$fxGainAuto}
        disabled={gainOff}
        on:click={() => fxGainAuto.set(!$fxGainAuto)}
      >
        <span class="tg-txt"><span class="tg-title">Gain automatique</span></span>
        <span class="sw" class:on={$fxGainAuto}><span class="knob"></span></span>
      </button>
    </div>
  </div>
</section>

{#if choosing}
  <PresetSheet
    {items}
    {activeId}
    {dirty}
    selectedId={selected?.id}
    tried={!!held?.tried}
    on:close={() => (choosing = false)}
    on:use={(e) => tryPreset(e.detail)}
    on:revert={revert}
    on:rename={(e) => renamePreset(e.detail)}
    on:copy={(e) => copyPreset(e.detail)}
    on:remove={(e) => removeCustom(e.detail)}
    on:fav={(e) => editFxPreset(e.detail.id, { fav: !e.detail.fav || undefined })}
  />
{/if}

<!-- Transitions ------------------------------------------------------------
     Crossfading needs the Web Audio graph (each track fades through its own
     normalization gain), so it carries the same caveat as the effects above
     and lives in the same tab. -->
<section class="card">
  <h2><Icon name="shuffle" size={18} /> Transitions</h2>

  <div class="block">
    <button
      class="toggle"
      role="switch"
      aria-checked={$crossfadeEnabled}
      on:click={() => crossfadeEnabled.set(!$crossfadeEnabled)}
    >
      <span class="tg-txt">
        <span class="tg-title">Fondu enchaîné</span>
        <span class="tg-hint muted">Superpose la fin et le début.</span>
      </span>
      <span class="sw" class:on={$crossfadeEnabled}><span class="knob"></span></span>
    </button>

    <div class="slider-row" class:dim={!$crossfadeEnabled}>
      <span class="s-label">Durée</span>
      <Slider
        min={0}
        max={12}
        step={0.1}
        value={$crossfadeSeconds}
        disabled={!$crossfadeEnabled}
        on:input={(e) => crossfadeSeconds.set(e.detail)}
        label="Durée du fondu"
        text={() => fadeLabel}
      />
      <span class="s-val">{fadeLabel}</span>
    </div>
  </div>

  <div class="block" class:dim={!$crossfadeEnabled}>
    <button
      class="toggle"
      role="switch"
      aria-checked={$crossfadeOnSkip}
      disabled={!$crossfadeEnabled}
      on:click={() => crossfadeOnSkip.set(!$crossfadeOnSkip)}
    >
      <span class="tg-txt">
        <span class="tg-title">Adoucir les changements manuels</span>
        <span class="tg-hint muted">Fondu court sur suivant et précédent.</span>
      </span>
      <span class="sw" class:on={$crossfadeOnSkip}><span class="knob"></span></span>
    </button>

    <div class="slider-row" class:dim={!$crossfadeEnabled || !$crossfadeOnSkip}>
      <span class="s-label">Durée</span>
      <Slider
        min={0}
        max={5}
        step={0.1}
        value={$crossfadeSkipSeconds}
        disabled={!$crossfadeEnabled || !$crossfadeOnSkip}
        on:input={(e) => crossfadeSkipSeconds.set(e.detail)}
        label="Durée du fondu sur suivant et précédent"
        text={() => skipFadeLabel}
      />
      <span class="s-val">{skipFadeLabel}</span>
    </div>
  </div>

  <div class="block">
    <button
      class="toggle"
      role="switch"
      aria-checked={$trimSilence}
      on:click={() => trimSilence.set(!$trimSilence)}
    >
      <span class="tg-txt">
        <span class="tg-title">Tronquer les silences</span>
        <span class="tg-hint muted">Coupe les silences en début et fin.</span>
      </span>
      <span class="sw" class:on={$trimSilence}><span class="knob"></span></span>
    </button>

    <div class="slider-row" class:dim={!$trimSilence}>
      <span class="s-label">Seuil</span>
      <Slider
        min={-70}
        max={-25}
        step={1}
        value={$trimThresholdDb}
        disabled={!$trimSilence}
        on:input={(e) => trimThresholdDb.set(e.detail)}
        label="Seuil de silence"
        text={(v) => `${v} dB`}
      />
      <span class="s-val">{$trimThresholdDb} dB</span>
    </div>
  </div>

  <div class="block">
    <button class="toggle" role="switch" aria-checked={$resumePlaylists} on:click={() => resumePlaylists.set(!$resumePlaylists)}>
      <span class="tg-txt"><span class="tg-title">Reprendre les playlists en cours</span></span>
      <span class="sw" class:on={$resumePlaylists}><span class="knob"></span></span>
    </button>
  </div>
</section>

<style>
  /* One row of three, whatever the width: a mode switch that wraps reads as
     two unrelated groups. */
  .out-seg {
    flex-wrap: nowrap;
    max-width: 480px;
  }
  .out-seg .seg-btn {
    flex: 1 1 0;
    min-width: 0;
    min-height: 40px;
    white-space: nowrap;
  }
  .out-seg .short {
    display: none;
  }
  .out-seg.dimmed {
    opacity: 0.45;
  }
  .native-tg {
    padding-bottom: 16px;
  }
  .native-fail {
    margin: -6px 0 16px;
  }
  @media (max-width: 420px) {
    .out-seg .long {
      display: none;
    }
    .out-seg .short {
      display: inline;
    }
  }
  .out-status {
    display: flex;
    align-items: center;
    gap: 12px;
    margin-top: 14px;
    padding: 11px 14px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
  }
  .out-status.direct {
    border-color: color-mix(in srgb, var(--accent) 45%, var(--bg-hover));
  }
  .out-ico {
    flex: none;
    display: flex;
    color: var(--text-dim);
  }
  .out-status.direct .out-ico {
    color: var(--accent);
  }
  .out-txt {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
  }
  .out-mode {
    font-weight: 600;
    font-size: 0.9rem;
  }
  .out-why {
    font-size: 0.78rem;
    overflow-wrap: anywhere;
  }
  .out-next {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 8px 14px;
    margin-top: 10px;
    font-size: 0.78rem;
    line-height: 1.4;
  }
  .out-next span {
    flex: 1 1 220px;
  }
  .g-retry {
    flex: none;
    margin-left: auto;
    padding: 8px 14px;
    min-height: 36px;
    border-radius: 999px;
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.8rem;
  }
  .g-retry:hover {
    color: var(--text);
    border-color: var(--text-dim);
  }
  .off-note {
    color: var(--accent);
    font-weight: 600;
  }
  .s-label {
    min-width: 58px;
    font-size: 0.82rem;
    color: var(--text-dim);
  }
  .s-val {
    min-width: 96px;
    text-align: right;
    font-size: 0.82rem;
    color: var(--text-dim);
    font-variant-numeric: tabular-nums;
  }
  .dim {
    opacity: 0.45;
  }
  /* -- mono and balance ---------------------------------------------------- */
  .pan-toggle {
    align-items: center;
    min-height: 44px;
    padding-bottom: 10px;
  }
  .pan-toggle:disabled {
    opacity: 0.55;
    cursor: default;
  }
  .pan-toggle:disabled .sw {
    opacity: 0.7;
  }
  .pan-balance {
    margin-top: 4px;
  }
  .pan-right {
    text-align: right;
  }
  .pan-foot {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    margin-top: 2px;
  }
  .pan-value {
    font-size: 0.85rem;
    font-weight: 600;
    font-variant-numeric: tabular-nums;
  }
  .pan-reset {
    min-height: 44px;
  }
  .pan-hint {
    margin: 10px 0 0;
    font-size: 0.78rem;
    line-height: 1.45;
  }
  .sub {
    font-size: 0.85rem;
    margin: 4px 0 14px;
  }
  .block {
    padding: 14px 0;
    border-top: 1px solid var(--bg-hover);
  }
  .block:first-of-type {
    border-top: none;
    padding-top: 4px;
  }
  /* The card's own padding is its last line's margin. */
  .card > .block:last-child {
    padding-bottom: 0;
  }
  /* A slider's 44 px box already holds 19 px of air under its rail. */
  .card > .block:last-child > .slider-row:last-child {
    margin-bottom: -10px;
  }
  .block-head {
    display: flex;
    flex-direction: column;
    gap: 2px;
    margin-bottom: 10px;
  }
  .block-title {
    font-weight: 600;
  }
  .block-hint {
    font-size: 0.78rem;
  }
  .seg {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }
  .seg-btn {
    padding: 8px 14px;
    border-radius: 999px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.85rem;
  }
  .seg-btn.sel {
    background: var(--ac);
    border-color: var(--ac);
    color: var(--onac);
  }
  .slider-row {
    display: flex;
    align-items: center;
    gap: 14px;
  }
  .vbtn {
    flex: none;
    min-width: 34px;
    min-height: 34px;
    justify-content: center;
    margin-inline: -8px -4px;
    color: var(--text-dim);
    display: flex;
    align-items: center;
  }
  .vbtn:hover {
    color: var(--text);
  }
  .vol {
    flex: 1;
    min-width: 0;
  }
  .val {
    font-variant-numeric: tabular-nums;
    font-weight: 600;
    width: 46px;
    text-align: right;
  }

  /* -- the equalizer's presets -------------------------------------------- */
  .eq-card {
    /* Semantic marks, not brand colours: the meter has to be readable on all
       three themes, and "safe" must not be the cover's colour on Pochette.
       Lemon on Encre, ink on Papier, the text colour on Pochette; the amber
       and red are dark enough for Papier's cream card. */
    --m-ok: var(--tx);
    --m-warn: #f5b041;
    --m-clip: #ff6b6b;
  }
  :global([data-theme="encre"]) .eq-card {
    --m-ok: var(--ac);
  }
  :global([data-theme="papier"]) .eq-card {
    --m-warn: #8a5200;
    --m-clip: #b3261e;
  }
  .pnow {
    display: flex;
    align-items: center;
    gap: 12px;
    width: 100%;
    min-height: 60px;
    margin: 6px 0 10px;
    padding: 0 14px;
    border-radius: 14px;
    border: 1px solid var(--bg-hover);
    background: var(--bg);
    color: var(--text);
    text-align: left;
  }
  .pnow:hover {
    border-color: var(--text-dim);
  }
  .pcurve {
    flex: none;
    fill: none;
    stroke: var(--ac-text);
    stroke-width: 2;
    stroke-linecap: round;
  }
  .pcurve .zero {
    stroke: var(--bg-hover);
    stroke-width: 1;
  }
  .pn-txt {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  .pn-name,
  .pn-what {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .pn-name {
    font-size: 0.95rem;
    font-weight: 600;
  }
  .pn-what {
    font-size: 0.78rem;
    color: var(--text-dim);
  }
  .pn-what.mod {
    color: var(--ac-text);
    font-weight: 600;
  }
  .pactions {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
    margin-bottom: 8px;
  }
  .upd {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    min-height: 40px;
    padding: 0 16px;
    border-radius: 999px;
    background: var(--ac);
    color: var(--onac);
    font-weight: 700;
    font-size: 0.85rem;
  }
  .upd:disabled {
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    cursor: default;
  }
  .save {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    min-height: 40px;
    padding: 0 15px;
    border-radius: 999px;
    border: 1px dashed var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.85rem;
  }
  .save:hover {
    color: var(--text);
    border-color: var(--text-dim);
  }
  .naming {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px;
  }
  .naming input {
    flex: 1;
    min-width: 180px;
    padding: 9px 14px;
    border-radius: 999px;
    border: 1px solid var(--accent);
    background: var(--bg);
    color: var(--text);
    outline: none;
    font-size: 0.9rem;
  }
  .pill.sm,
  .ghost.sm {
    font-size: 0.85rem;
    padding: 8px 14px;
    gap: 6px;
  }
  .pill.sm:disabled {
    opacity: 0.5;
    cursor: default;
    transform: none;
  }
  .ghost.sm {
    color: var(--text-dim);
  }
  .ghost.sm:hover {
    color: var(--text);
  }
  /* -- the live meter: peak, margin, limiter work, and the warning ---------- */
  .meter-block {
    margin-top: 14px;
    /* The readout picks its shape from the card's width, not the window's: the
       same card sits in a 760 px pane and on a 390 px phone. */
    container: meter / inline-size;
  }
  .meter-head {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
    align-items: center;
    gap: 6px 14px;
    margin-bottom: 8px;
  }
  .meter-title {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    font-size: 0.72rem;
    font-weight: 600;
    letter-spacing: 0.04em;
    text-transform: uppercase;
    color: var(--text-dim);
  }
  /* Two lines, always: the box does not grow when the readout replaces
     « Mesure pendant la lecture. », nor when a reason wraps. */
  .meter-status {
    display: flex;
    align-items: center;
    justify-content: flex-end;
    min-width: 0;
    height: calc(2 * 1.4 * 0.72rem);
  }
  .meter-read {
    font-family: var(--font-mono);
    font-size: 0.72rem;
    line-height: 1.4;
    color: var(--text-dim);
    font-variant-numeric: tabular-nums;
  }
  .meter-cells {
    display: grid;
    grid-template-columns: repeat(3, auto);
    gap: 0 18px;
  }
  .mcell {
    display: flex;
    flex-direction: column;
  }
  .mk {
    font-family: inherit;
    opacity: 0.8;
  }
  /* The limiter's lamp: a point of light, not an alarm. It comes on at once and
     goes out slowly (the hold is the script's). */
  .lamp {
    position: relative;
    top: -0.1em;
    display: inline-block;
    width: 6px;
    height: 6px;
    margin-left: 3px;
    border-radius: 50%;
    background: color-mix(in srgb, var(--tx) 16%, transparent);
  }
  .lamp::after {
    content: "";
    position: absolute;
    inset: 0;
    border-radius: 50%;
    background: var(--m-warn);
    box-shadow: 0 0 6px color-mix(in srgb, var(--m-warn) 55%, transparent);
    opacity: 0;
    transition: opacity var(--dur-screen) var(--ease-standard);
  }
  .lamp:global(.on)::after {
    opacity: 1;
    transition-duration: var(--dur-instant);
  }
  :global(html[data-eco="1"]) .lamp::after {
    box-shadow: none;
  }
  .meter-msg {
    display: -webkit-box;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 2;
    line-clamp: 2;
    overflow: hidden;
    text-align: right;
  }
  .meter-read :global(.lit) {
    color: var(--m-warn);
  }
  /* Fixed slots: the numbers change five times a second, the line must not. */
  .meter-read .mv {
    display: inline-block;
    min-width: 7.5ch;
    font-variant-numeric: tabular-nums;
  }
  @container meter (max-width: 600px) {
    .meter-head {
      grid-template-columns: minmax(0, 1fr);
    }
    .meter-status {
      justify-content: flex-start;
    }
    .meter-msg {
      text-align: left;
    }
  }
  .meter-block.off .meter-read {
    font-family: inherit;
  }
  .preamp {
    margin-top: 18px;
    padding-top: 14px;
    border-top: 1px solid var(--bg-hover);
  }
  .preamp-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    min-height: 1.4rem;
  }
  .risk {
    display: grid;
    font-size: 0.82rem;
    font-weight: 600;
    color: var(--m-warn);
  }
  .risk.sure {
    color: var(--m-clip);
  }
  .risk-in {
    grid-area: 1 / 1;
    display: inline-flex;
    align-items: center;
    justify-content: flex-end;
    gap: 6px;
  }
  .preamp .toggle {
    padding-bottom: 0;
  }
  .preamp .toggle:disabled {
    opacity: 0.45;
    cursor: default;
  }

  /* -- the ten faders, with the band's level and setting inside the track --- */
  .eq {
    display: flex;
    justify-content: space-between;
    gap: 6px;
    padding: 4px 2px 0;
  }
  .band {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
    flex: 1;
    min-width: 44px;
  }
  .fader {
    width: 44px;
    height: calc(var(--track-h, 170px) + 20px);
  }
  .fader-live {
    display: contents;
  }
  .fader-level {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    height: 100%;
    border-radius: 4px;
    background: color-mix(in srgb, var(--m-ok) 30%, transparent);
    /* The level meter is fed live: it IS the motion, nothing smooths it (M6). */
    transform: scaleY(var(--lvl, 0));
    transform-origin: 50% 100%;
  }
  /* The peak mark: a line on the highest level of the last second. A block as
     tall as the track whose top edge is the line, so it moves by a transform. */
  .fader-peak {
    position: absolute;
    inset: 0;
    z-index: 1; /* over the slider's fill */
    border-top: 2px solid color-mix(in srgb, var(--tx) 62%, transparent);
    transform: translateY(calc((1 - var(--pk, 0)) * 100%));
    }
  .gain {
    font-size: 0.74rem;
    font-variant-numeric: tabular-nums;
    color: var(--text-dim);
    min-height: 1em;
  }
  /* The column's value is a bare number; a row has room for its unit. */
  .gain .unit {
    display: none;
  }
  .freq {
    font-size: 0.72rem;
    color: var(--text-dim);
  }
  .eq.dim .gain {
    opacity: 0.45;
  }

  /* -- the faders as horizontal rows: a phone, a narrow window, any touch
     screen. One row per band: frequency, a full-width 44 px slider filled
     from its 0 dB mark, the value in dB. The live level runs along the same
     track, scaled from the left (transform only, as in the columns). ------- */
  @media (max-width: 720px), (pointer: coarse) {
    .eq {
      display: flex;
      flex-direction: column;
      gap: 4px;
      padding: 2px 0 0;
    }
    .band {
      display: grid;
      /* The labels take what they need ("16k", "+16 dB" in tabular figures),
         the slider everything else: 33 stops want the length. */
      grid-template-columns: 2.1rem minmax(0, 1fr) 3.1rem;
      grid-template-areas: "freq fader gain";
      align-items: center;
      gap: 0 6px;
      width: 100%;
      min-width: 0;
    }
    .freq {
      grid-area: freq;
      font-size: 0.78rem;
      font-variant-numeric: tabular-nums;
    }
    .gain {
      grid-area: gain;
      text-align: right;
      font-size: 0.8rem;
      white-space: nowrap;
    }
    .gain .unit {
      display: inline;
    }
    .fader {
      grid-area: fader;
      width: 100%;
      height: 44px;
    }
    .fader-level {
      top: 0;
      bottom: 0;
      left: 0;
      right: auto;
      width: 100%;
      height: auto;
      transform: scaleX(var(--lvl, 0));
      transform-origin: 0 50%;
    }
    .fader-peak {
      border-top: 0;
      border-right: 2px solid color-mix(in srgb, var(--tx) 62%, transparent);
      transform: translateX(calc((var(--pk, 0) - 1) * 100%));
    }
  }
  @media (pointer: coarse) {
    .seg-btn,
    .save,
    .upd,
    .naming input,
    .naming button {
      min-height: 44px;
    }
    .pan-toggle {
      min-height: 44px;
    }
    .pan-reset {
      height: 44px;
      min-height: 44px;
    }
    .vbtn {
      min-width: 44px;
      min-height: 44px;
      margin-inline: -13px -9px;
    }
  }
</style>
