<script>
  // The camera, looking for one QR code. `read(text)` says whether it is the one
  // awaited; the first that is closes the scan, any other is named and passed.
  import { onMount, onDestroy } from "svelte";
  import { cameraProblem, loadDecoder, readFrame } from "../lib/qrread.js";
  import { modalFocus } from "../lib/modal.js";
  import { sheet, veil, swap } from "../lib/motion.js";
  import Icon from "./Icon.svelte";

  export let title = "Scanner";
  export let wrong = "Ce n'est pas le bon QR code";
  export let read;
  export let onClose;

  const EVERY = 110; // ms between two readings: a held phone is seen in one or two
  let video;
  let stream = null;
  let ready = false;
  let mirror = false;
  let problem = null;
  let other = false;
  let gone = false;
  let timer = null;

  async function start() {
    problem = null;
    try {
      const [decode, got] = await Promise.all([
        loadDecoder(),
        navigator.mediaDevices.getUserMedia({
          audio: false,
          video: { facingMode: { ideal: "environment" }, width: { ideal: 1280 }, height: { ideal: 720 } },
        }).then((s) => {
          // Closed while the browser was asking: the camera's light goes out.
          stream = s;
          if (gone) stop();
          return s;
        }),
      ]);
      if (gone) return;
      const facing = got.getVideoTracks()[0]?.getSettings?.().facingMode;
      mirror = facing ? facing === "user" : matchMedia("(pointer: fine)").matches;
      video.srcObject = got;
      await video.play();
      ready = true;
      look(decode, document.createElement("canvas"));
    } catch (e) {
      stop();
      if (!gone) problem = e?.name ? cameraProblem(e) : "Le lecteur de QR code n'a pas pu être chargé.";
    }
  }
  function look(decode, canvas) {
    timer = setTimeout(() => {
      if (gone) return;
      const said = document.hidden ? null : readFrame(decode, video, video.videoWidth, video.videoHeight, canvas);
      if (said && read(said)) return onClose();
      if (said) other = true;
      look(decode, canvas);
    }, EVERY);
  }
  function stop() {
    clearTimeout(timer);
    stream?.getTracks().forEach((t) => t.stop());
    stream = null;
    ready = false;
  }
  onMount(start);
  onDestroy(() => {
    gone = true;
    stop();
  });
  function onKey(e) {
    if (e.key !== "Escape") return;
    e.stopImmediatePropagation();
    onClose();
  }
</script>

<svelte:window on:keydown|capture={onKey} />

<!-- svelte-ignore a11y_click_events_have_key_events a11y_no_static_element_interactions -->
<div class="backdrop" transition:veil={{ for: "sheet" }} on:click|stopPropagation={onClose}>
  <div class="scan" transition:sheet role="dialog" aria-modal="true" aria-label={title} tabindex="-1" on:click|stopPropagation use:modalFocus>
    <header>
      <h2>{title}</h2>
      <button class="ic" on:click={onClose} aria-label="Fermer"><Icon name="close" size={20} /></button>
    </header>
    <div class="view">
      <!-- svelte-ignore a11y_media_has_caption -->
      <video bind:this={video} class:ready class:mirror muted playsinline></video>
      {#if problem}
        <div class="problem" role="alert" in:swap>
          <p>{problem}</p>
          <button class="retry" on:click={start}><Icon name="refresh" size={16} /> Réessayer</button>
        </div>
      {:else}
        <span class="aim" class:ready aria-hidden="true"></span>
      {/if}
      {#if other && !problem}<p class="other" role="status" in:swap>{wrong}</p>{/if}
    </div>
  </div>
</div>

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 320;
    background: rgba(8, 6, 12, 0.72);
    display: grid;
    place-items: center;
    padding: 18px;
  }
  .scan {
    width: min(480px, 100%);
    background: var(--bg-elev);
    border: 1px solid var(--bg-hover);
    border-radius: 18px;
    box-shadow: 0 30px 80px rgba(0, 0, 0, 0.55);
    padding: 14px 16px 16px;
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  header {
    display: flex;
    align-items: center;
    margin-right: -8px;
  }
  h2 {
    flex: 1;
    min-width: 0;
    margin: 0;
    font-size: 1.15rem;
    font-weight: 800;
    letter-spacing: -0.01em;
  }
  .ic {
    width: 44px;
    height: 44px;
    flex: none;
    display: grid;
    place-items: center;
    border-radius: 12px;
    color: var(--text-dim);
  }
  .view {
    position: relative;
    aspect-ratio: 1;
    border-radius: 14px;
    overflow: hidden;
    background: #0c0c0b;
    color: #f4f2ee;
  }
  video {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    object-fit: cover;
    opacity: 0;
    transition: opacity var(--dur-base) var(--ease-standard);
  }
  video.ready {
    opacity: 1;
  }
  video.mirror {
    transform: scaleX(-1);
  }
  /* Four corners: one gradient a stroke, eight strokes. */
  .aim {
    --c: #fff;
    --w: 4px;
    --l: 34px;
    position: absolute;
    inset: 16%;
    opacity: 0.4;
    transition: opacity var(--dur-base) var(--ease-standard);
    background:
      linear-gradient(var(--c), var(--c)) 0 0 / var(--l) var(--w),
      linear-gradient(var(--c), var(--c)) 0 0 / var(--w) var(--l),
      linear-gradient(var(--c), var(--c)) 100% 0 / var(--l) var(--w),
      linear-gradient(var(--c), var(--c)) 100% 0 / var(--w) var(--l),
      linear-gradient(var(--c), var(--c)) 0 100% / var(--l) var(--w),
      linear-gradient(var(--c), var(--c)) 0 100% / var(--w) var(--l),
      linear-gradient(var(--c), var(--c)) 100% 100% / var(--l) var(--w),
      linear-gradient(var(--c), var(--c)) 100% 100% / var(--w) var(--l);
    background-repeat: no-repeat;
    border-radius: 6px;
    /* The room around it: white corners on a white wall would not be seen. */
    box-shadow: 0 0 0 100vmax rgba(12, 12, 11, 0.5);
  }
  .aim.ready {
    opacity: 1;
  }
  .problem {
    position: absolute;
    inset: 0;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 18px;
    padding: 28px;
    text-align: center;
  }
  .problem p,
  .other {
    margin: 0;
    line-height: 1.45;
  }
  .retry {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    min-height: 44px;
    padding: 0 20px;
    border-radius: 999px;
    border: 1px solid rgba(255, 255, 255, 0.28);
    color: inherit;
    font-weight: 700;
    font-size: 0.92rem;
  }
  .other {
    position: absolute;
    left: 50%;
    bottom: 14px;
    transform: translateX(-50%);
    padding: 8px 14px;
    border-radius: 999px;
    background: rgba(12, 12, 11, 0.78);
    font-size: 0.86rem;
    white-space: nowrap;
  }
  @media (hover: hover) {
    .ic:hover {
      color: var(--text);
      background: var(--bg-hover);
    }
    .retry:hover {
      background: rgba(255, 255, 255, 0.1);
    }
  }
  @media (max-width: 640px) {
    .backdrop {
      place-items: end center;
      padding: 0;
    }
    .scan {
      width: 100%;
      border-radius: 20px 20px 0 0;
      border-bottom: none;
      padding-bottom: max(16px, env(safe-area-inset-bottom));
    }
  }
</style>
