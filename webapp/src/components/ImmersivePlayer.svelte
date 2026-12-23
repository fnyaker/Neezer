<script>
  // Full-screen now-playing. Mobile and desktop are deliberately two separate
  // components — the experiences are different enough that one responsive layout
  // just fought itself.
  //
  // THE TRANSITION LIVES HERE, on `.player-host`, and not on the components'
  // own root elements: a Svelte local transition runs when the element sits in
  // the block that changed — for a component's root element it is registered
  // inside the component's own branch, which is created in the same flush, so
  // its intro never plays (measured: `.m`/`.d` came up with 0 animations and no
  // inline style). `.player-host` is an ordinary element of THIS template, the
  // `{#if}` block beneath PlayerBar has run since mount, so `screen` really
  // plays (transitions.md P1/P2).
  //
  // `dragY` is the phone sheet's drag offset, bound from MobileNowPlaying: the
  // host follows the finger and the EXIT starts from it (`fromY`), so a swipe
  // down continues into the closing slide instead of jumping to 0 first (P1).
  // The snap-back after a cancelled drag is the host's own CSS transition.
  //
  // ON A WIDE WINDOW the same host, holding the same player, stands docked
  // beside the page instead of leaving (lib/dock.js). Docked or full screen is
  // the BOX it fills, never another instance: its panes, its place in the queue
  // and its one animation go through the change.
  import { onMount, tick } from "svelte";
  import { immersiveOpen, immersiveShown, current, contextMenu, dockOpen, dockStep, toasts } from "../lib/stores.js";
  import { cancelDragIfAny } from "../lib/gesture.js";
  import { screen, panel, animate, DUR, EASE_CSS } from "../lib/motion.js";
  import { CAN_BROWSE } from "../lib/remote/mode.js";
  import { dock, nearestStep } from "../lib/dock.js";
  import MobileNowPlaying from "./MobileNowPlaying.svelte";
  import DesktopNowPlaying from "./DesktopNowPlaying.svelte";

  let mobile = false;
  const mq = "(max-width: 640px)";
  if (typeof window !== "undefined") mobile = window.matchMedia(mq).matches;

  onMount(() => {
    const m = window.matchMedia(mq);
    const on = () => (mobile = m.matches);
    m.addEventListener("change", on);
    return () => m.removeEventListener("change", on);
  });

  // -- docked beside the page --------------------------------------------------
  let winW = typeof window === "undefined" ? 0 : window.innerWidth;
  $: standing = $immersiveOpen || $dock.on;
  // How it leaves is how it stood: both hold their last value through the exit,
  // when `immersiveOpen` and the dock's width are already gone.
  let docked = false;
  let dockW = 0;
  $: if (standing) docked = !$immersiveOpen;
  $: if ($dock.on) dockW = $dock.width;

  function arrive(node, params) {
    const [full, side] = [screen(node, params), panel(node, { x: 24 })];
    return (options) => (docked ? side : full)(options);
  }

  // `landed`: the entrance is over. The page's ground hides only under a player
  // that COVERS it, once it does (M12), and shows again before it uncovers it.
  let landed = false;
  let widening = false;
  $: immersiveShown.set(landed && $immersiveOpen && !docked && !widening);

  // From one box to a wider one, the host takes the new box at once and slides
  // in from where its edge was: a transform, one layout. To a narrower one it is
  // the page that comes back, and the page fades in.
  let host;
  let edge = null;
  $: moveTo(standing ? (docked ? winW - dockW : 0) : null);
  function moveTo(left) {
    const from = edge;
    edge = left;
    if (from === null || left === null || from === left || !host || mobile) return;
    // The window is being resized (the store hears of it first): not a change of box.
    if (resizing || window.innerWidth !== winW) return;
    const page = document.querySelector("main > .route-host");
    if (left < from) {
      widening = true;
      tick().then(() => {
        const slide = animate(host, [{ transform: `translateX(${from - left}px)` }, { transform: "none" }], {
          duration: DUR.base,
          easing: EASE_CSS.enter,
        });
        Promise.resolve(slide?.finished).then(() => (widening = false), () => (widening = false));
      });
    } else if (page) animate(page, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter });
  }
  let resizing = false;
  let settled = 0;
  function onResize() {
    resizing = true;
    winW = window.innerWidth;
    clearTimeout(settled);
    settled = setTimeout(() => (resizing = false), 150);
  }

  // -- its width ---------------------------------------------------------------
  // The edge follows the pointer; the two panes take the closest step as it
  // passes (at most two layouts a drag, never one a frame).
  let pull = null; // { x0, w0, dx }
  function grab(e) {
    if (e.button) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    pull = { x0: e.clientX, w0: dockW, dx: 0 };
  }
  function drag(e) {
    if (!pull) return;
    const { steps } = $dock;
    const min = steps[0].width;
    const max = steps[steps.length - 1].width;
    const wanted = Math.min(max, Math.max(min, pull.w0 + pull.x0 - e.clientX));
    const step = nearestStep(steps, wanted);
    if (step.width !== dockW) dockStep.set(step.id);
    pull = { ...pull, dx: step.width - wanted };
  }
  function drop() {
    pull = null;
  }
  function byKey(e) {
    const { steps, step } = $dock;
    const at = steps.findIndex((s) => s.id === step);
    const next = { ArrowLeft: at + 1, ArrowRight: at - 1, Home: 0, End: steps.length - 1 }[e.key];
    if (next === undefined) return;
    e.preventDefault();
    e.stopPropagation();
    if (steps[next]) dockStep.set(steps[next].id);
  }

  let dragY = 0;
  let dragging = false;
  // True while `lib/gesture.js#settle` owns `dragY` frame by frame: the host's
  // CSS snap-back must stand down for the duration (transitions.md P1).
  let settling = false;
  let dragV = 0;
  // A fresh open starts from the top: the previous dismissal left `dragY` at
  // the finger's position, and the outro needs it until the host is gone.
  let wasOpen = false;
  $: if ($immersiveOpen) {
    if (!wasOpen) {
      dragY = 0;
      dragV = 0;
      dragging = false;
      wasOpen = true;
    }
  } else wasOpen = false;

  // An exception while the player is built or updated must not take its door
  // with it. Uncaught, it aborted the opening half-way: nothing on screen, the
  // flag left on `true`, and every later tap set `true` again, which a store
  // does not announce (transitions.md, *The player's door*; test/door/run.mjs).
  // The view is rebuilt once per opening; a second failure closes it cleanly.
  let rebuilt = false;
  $: if (!standing) rebuilt = false;
  async function onBroken(error, reset) {
    console.error("[player] the full-screen view failed", error);
    dragY = 0;
    dragV = 0;
    dragging = false;
    settling = false;
    const again = !rebuilt;
    rebuilt = true;
    // `reset` may not be called from inside the handler itself.
    await tick();
    if (again) {
      if (standing) reset();
      return;
    }
    toasts.push("Le lecteur plein écran n'a pas pu s'afficher.", "error");
    // A queue-only remote control has no page behind the player: App.svelte
    // would reopen it at once, for ever.
    if (!CAN_BROWSE) return;
    immersiveOpen.set(false);
    // The dock holds the same view: folded, the bar and its transport are back.
    if ($dock.on) dockOpen.set(false);
  }

  function onKey(e) {
    // Escape first belongs to whatever is on top: with a contextual menu open
    // it closes THAT (and gives the focus back to its row), never the player
    // underneath it. The menu marks the key handled; the store covers the case
    // where this listener happens to run before the menu's own window handler.
    //
    // A finger still down inside the player owns Escape too (lib/gesture.js):
    // the phone sheet's dismissal or the queue's reorder is cancelled and
    // NOTHING closes. Without this the player left while the drag was still
    // armed, its `pointerup` landed nowhere and the gesture stayed half-applied
    // (transitions.md T3/T4/T7; test/queue/run.mjs --phone).
    if (e.key === "Escape" && $immersiveOpen && !e.defaultPrevented && !$contextMenu) {
      if (cancelDragIfAny()) return;
      immersiveOpen.set(false);
    }
  }
</script>

<svelte:window on:keydown={onKey} on:resize={onResize} />

{#if standing && $current}
  <!-- P1/P2: `screen` — the phone slides by its own height (no opacity: the
       panes inside are glass, M8), the desktop fades and scales 0.98. P3: the
       app's ground is handed over by event, on `introend`/`outrostart` (M12). -->
  <div
    class="player-host"
    class:dragging
    class:settling
    class:docked
    bind:this={host}
    style={docked ? `width:${dockW}px` : `transform:translateY(${dragY}px)`}
    transition:arrive={{ fromY: dragY, velocity: dragV }}
    on:introend={() => (landed = true)}
    on:outrostart={() => (landed = false)}
  >
    <svelte:boundary onerror={onBroken}>
      {#if mobile}
        <MobileNowPlaying bind:dragY bind:dragging bind:settling bind:dragV />
      {:else}
        <DesktopNowPlaying {docked} shown={landed} width={docked ? dockW : winW} />
        {#if docked && $dock.steps.length > 1}
          <!-- svelte-ignore a11y_no_noninteractive_tabindex a11y_no_noninteractive_element_interactions -->
          <div
            class="edge"
            class:held={pull}
            style={pull ? `transform:translateX(${pull.dx}px)` : ""}
            role="separator"
            aria-orientation="vertical"
            aria-label="Largeur du lecteur"
            aria-valuemin={$dock.steps[0].width}
            aria-valuemax={$dock.steps[$dock.steps.length - 1].width}
            aria-valuenow={dockW}
            tabindex="0"
            on:pointerdown={grab}
            on:pointermove={drag}
            on:pointerup={drop}
            on:pointercancel={drop}
            on:dblclick={() => dockStep.set("auto")}
            on:keydown={byKey}
          ></div>
        {/if}
      {/if}
    </svelte:boundary>
  </div>
{/if}

<style>
  /* The host is the full-screen box: its transform is what moves, and a fixed
     descendant (.m's sheets, .d's menus) is anchored to it — the same viewport
     box it filled before. */
  .player-host {
    position: fixed;
    inset: 0;
    z-index: 200;
    /* The snap-back after a cancelled drag (P1): an in-place move, M5/M15. */
    transition: transform var(--dur-base) var(--ease-standard);
  }
  /* Beside the page: under every menu, sheet and toast, and the page's own box
     is narrower by as much (App.svelte's .layout). */
  .player-host.docked {
    left: auto;
    z-index: 50;
    border-left: 1px solid var(--ln);
  }
  .edge {
    position: absolute;
    z-index: 5;
    top: 0;
    bottom: 0;
    left: -6px;
    width: 12px;
    cursor: col-resize;
    touch-action: none;
    transition: transform var(--dur-base) var(--ease-standard);
  }
  .edge.held {
    transition: none;
  }
  .edge::before,
  .edge::after {
    content: "";
    position: absolute;
    left: 50%;
    top: 50%;
    border-radius: 999px;
    transform: translate(-50%, -50%);
    transition:
      opacity var(--dur-instant),
      background-color var(--dur-instant);
  }
  .edge::before {
    width: 2px;
    height: 100%;
    background: var(--ac-mark);
    opacity: 0;
  }
  .edge::after {
    width: 4px;
    height: 44px;
    background: color-mix(in srgb, var(--tx) 45%, transparent);
  }
  .edge:hover::before,
  .edge:focus-visible::before,
  .edge.held::before {
    opacity: 1;
  }
  .edge:hover::after,
  .edge:focus-visible::after,
  .edge.held::after {
    background: var(--ac-mark);
  }
  .edge:focus-visible {
    outline: none;
  }
  .player-host.dragging {
    transition: none; /* follow the finger 1:1 while dragging */
  }
  /* A JS settle owns the transform: no CSS transition may fight its frames. */
  .player-host.settling {
    transition: none;
  }
  @media (prefers-reduced-motion: reduce) {
    /* M14: no displacement — the snap-back lands at once. */
    .player-host {
      transition: none;
    }
  }
</style>
