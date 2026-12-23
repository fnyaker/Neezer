<script>
  // "Someone is driving this player" — and the button that stops them.
  //
  // Always on screen while a controller is connected, above the player bar on
  // every layout and over the full-screen views too: the owner never has to go
  // looking for a way to take their player back. One tap cuts every link onto
  // this device (the sheet, one tap away on the chip itself, cuts one at a time).
  //
  // Motion (F5/P23): `rise` from below like the remote banner, its `pulse` dot
  // marked as a status indicator (M13: "someone is driving" must still say so in
  // eco), and the same fade when opening the player moves the chip to the top —
  // the class flips at once, the fade only hides the jump.
  import { afterUpdate } from "svelte";
  import { rise, animate, DUR, EASE_CSS, MOVE } from "../lib/motion.js";
  import { openRemoteSheet, devicesSheet, toasts, immersiveOpen } from "../lib/stores.js";
  import { remoteHost, cutAll, takeBack } from "../lib/remote/hoststate.js";
  import { LEVEL_INFO } from "../lib/remote/mode.js";
  import Icon from "./Icon.svelte";

  let chipEl = null;
  const anchor = { top: null };
  afterUpdate(() => {
    if (!chipEl) return;
    if (anchor.top === $immersiveOpen) return;
    const moved = anchor.top !== null;
    anchor.top = $immersiveOpen;
    if (moved) animate(chipEl, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter });
  });

  let cutting = false;

  $: people = $remoteHost.active ? $remoteHost.controllers : [];
  $: shown = people.length > 0;
  // Named when we can: "Léa", "Léa et 1 autre", else the level.
  $: who = (() => {
    const named = people.map((c) => c.label).filter(Boolean);
    if (!people.length) return "";
    if (named.length === people.length && named.length <= 2) return named.join(" et ");
    if (named.length) return `${named[0]} et ${people.length - 1} autre${people.length > 2 ? "s" : ""}`;
    return people.length > 1 ? `${people.length} appareils` : "1 appareil";
  })();
  // Only the account's own devices: nothing was lent, nothing is cut — this
  // player is taken back.
  $: own = shown && people.every((c) => c.own);
  $: level = people.length === 1 && !own ? LEVEL_INFO[people[0].level]?.short : "";

  async function cut() {
    if (cutting) return;
    cutting = true;
    try {
      if (own) await takeBack();
      else {
        await cutAll();
        toasts.push("Contrôle à distance coupé");
      }
    } catch {
      toasts.push(own ? "Impossible de reprendre la main — réessaie" : "Impossible de couper — réessaie", "error");
    } finally {
      cutting = false;
    }
  }
</script>

{#if shown}
  <!-- Over the full-screen views it moves to the top: at the bottom it would
       sit on the transport, exactly where the thumb is. -->
  <div class="chip" class:top={$immersiveOpen} transition:rise={{ y: MOVE.m }} bind:this={chipEl} role="status">
    <button class="who" on:click={() => (own ? devicesSheet.set(true) : openRemoteSheet())} title={own ? "Appareils" : "Gérer le contrôle à distance"}>
      <span class="dot" aria-hidden="true" data-motion="status"></span>
      <Icon name="remote" size={15} />
      <span class="txt">
        <span class="l1">Contrôlé par {who}</span>
        {#if level}<span class="l2">{level}</span>{/if}
      </span>
    </button>
    <button class="cut" on:click={cut} disabled={cutting} aria-label={own ? "Reprendre la main" : "Couper le contrôle à distance"}>
      <Icon name={own ? "check" : "close"} size={15} />
      <span>{own ? "Reprendre" : "Couper"}</span>
    </button>
  </div>
{/if}

<style>
  .chip {
    position: fixed;
    left: calc((100% - var(--dock-w)) / 2);
    transform: translateX(-50%);
    /* Above the player bar (and the mobile mini player + nav). */
    bottom: calc(var(--player-h, 88px) + 12px);
    z-index: 260;
    display: flex;
    align-items: stretch;
    /* The app's own `.chip` is 36 px high: the button stood out of the pill. */
    height: auto;
    gap: 2px;
    padding: 4px;
    border-radius: 999px;
    background: var(--glass-bg-strong);
    border: 1px solid color-mix(in srgb, var(--ac-mark) 35%, transparent);
    box-shadow: 0 12px 34px rgba(0, 0, 0, 0.45), 0 0 0 4px color-mix(in srgb, var(--ac-mark) 6%, transparent);
    backdrop-filter: var(--glass-filter-2);
    max-width: calc(100vw - 24px);
    color: var(--tx);
  }
  button {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    border-radius: 999px;
    min-height: 40px;
  }
  .who {
    padding: 0 12px 0 12px;
    min-width: 0;
    color: var(--tx);
  }
  .who:hover {
    background: var(--glass-hover);
  }
  .dot {
    width: 8px;
    height: 8px;
    flex: none;
    border-radius: 50%;
    background: var(--ac-mark);
    animation: pulse 1.8s ease-out infinite;
  }
  @keyframes pulse {
    0% {
      box-shadow: 0 0 0 0 color-mix(in srgb, var(--ac-mark) 55%, transparent);
    }
    70% {
      box-shadow: 0 0 0 7px color-mix(in srgb, var(--ac-mark) 0%, transparent);
    }
    100% {
      box-shadow: 0 0 0 0 color-mix(in srgb, var(--ac-mark) 0%, transparent);
    }
  }
  .txt {
    display: flex;
    flex-direction: column;
    line-height: 1.15;
    min-width: 0;
    text-align: left;
  }
  .l1 {
    font-size: 0.84rem;
    font-weight: 700;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .l2 {
    font-size: 0.72rem;
    color: var(--dim);
  }
  .cut {
    flex: none;
    padding: 0 14px 0 11px;
    font-weight: 800;
    font-size: 0.84rem;
    color: var(--onbtn);
    background: var(--btn);
  }
  .cut:hover:not(:disabled) {
    filter: brightness(1.08);
  }
  .cut:disabled {
    opacity: 0.6;
  }
  .chip.top {
    bottom: auto;
    top: calc(env(safe-area-inset-top, 0px) + 64px);
  }
  /* Phone: over the mini player + bottom nav. */
  @media (max-width: 640px) {
    .chip:not(.top) {
      bottom: calc(var(--mini-room) + var(--tabbar-h) + var(--safe-bottom) + 8px + var(--notices-h, 0px));
    }
  }
</style>
