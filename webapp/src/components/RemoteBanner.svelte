<script>
  // On a remote control: whose player this page drives, whether it can reach
  // it, and the way out. Always on screen — the app looks exactly like one's
  // own, so this is the one thing that says it is not, and a tap on play here
  // makes sound somewhere else.
  //
  // When the grant ends (the owner cut it, it expired) it becomes a full-screen
  // notice with the account this browser had before, if it had one.
  //
  // Motion (F4/P23): the pill rises from below, the "ended" screen is the
  // plan's `veil` + `dialog` pair — the veil fades the overlay's OWN background
  // alpha rather than its opacity, so the pane's `backdrop-filter` keeps working
  // for the whole entrance (M8). Opening the player moves the pill from above
  // the player bar to under the top bar: the class flips at once (the state is
  // the truth, M2) and the pill fades back in where it now belongs instead of
  // teleporting across the screen. Its dot's `pulse`/`blink` say "connected /
  // live": that is a status indicator, so it keeps moving in eco (M13).
  import { afterUpdate } from "svelte";
  import { rise, veil, dialog, animate, DUR, EASE_CSS, MOVE } from "../lib/motion.js";
  import { immersiveOpen } from "../lib/stores.js";
  import { remoteStatus, leaveRemote, reloadHome } from "../lib/remote/controller.js";
  import { driving, comeBack } from "../lib/remote/driving.js";
  import { devicesSheet } from "../lib/stores.js";
  import { LEVEL_INFO } from "../lib/remote/mode.js";
  import Icon from "./Icon.svelte";

  // The anchor the pill was PAINTED at (null before the first paint, so the
  // entrance transition is not doubled by a fade): a plain object, never a
  // reactive dependency, or the statement would feed itself.
  let pillEl = null;
  const anchor = { top: null };
  afterUpdate(() => {
    if (!pillEl) return;
    if (anchor.top === $immersiveOpen) return;
    const moved = anchor.top !== null;
    anchor.top = $immersiveOpen;
    if (moved) animate(pillEl, [{ opacity: 0 }, { opacity: 1 }], { duration: DUR.fast, easing: EASE_CSS.enter });
  });

  let leaving = false;
  $: st = $remoteStatus;
  $: info = LEVEL_INFO[st.level] || LEVEL_INFO.queue;
  $: state =
    st.phase === "reconnecting"
      ? { cls: "wait", text: "Reconnexion…" }
      : st.phase === "connecting"
        ? { cls: "wait", text: "Connexion…" }
        : st.waking
          ? { cls: "wait", text: "Connexion…" }
        : st.screen && !st.online
          ? { cls: "wait", text: "En attente de l'écran" }
        : st.blocked
          ? { cls: "wait", text: "Active le son sur l'écran" }
        : !st.online
          ? { cls: "off", text: "Lecteur hors ligne" }
          : { cls: "ok", text: "En direct" };

  async function leave() {
    if (leaving) return;
    if ($driving) return comeBack();
    leaving = true;
    await leaveRemote();
  }
</script>

{#if st.phase === "ended"}
  <div class="ended" transition:veil={{ for: "dialog" }} role="alertdialog" aria-label="Contrôle terminé">
    <div class="card" transition:dialog>
      <span class="badge"><Icon name="remote" size={26} /></span>
      <h2>Le contrôle est terminé</h2>
      <p class="muted">
        {st.owner ? `${st.owner} a coupé ce lien, ou il a expiré.` : "Ce lien a été coupé, ou il a expiré."}
        Rien n'a été gardé sur cet appareil.
      </p>
      <button class="primary" on:click={() => reloadHome()}>
        {#if st.restored}<Icon name="user" size={17} /> Revenir à mon compte ({st.restored.name}){:else}<Icon name="home" size={17} /> Ouvrir l'app{/if}
      </button>
    </div>
  </div>
{:else}
  <div class="pill" class:top={$immersiveOpen} transition:rise={{ y: MOVE.m }} bind:this={pillEl} role="status">
    <svelte:element this={$driving ? "button" : "span"} class="who" on:click={() => $driving && devicesSheet.set(true)} role={$driving ? "button" : undefined}>
      <span class="dot {state.cls}" aria-hidden="true" data-motion="status"></span>
      <Icon name="remote" size={15} />
      <span class="txt">
        {#if $driving}
          <span class="l1">{st.device}</span>
          <span class="l2">{state.text}</span>
        {:else}
          <span class="l1">Lecteur de {st.owner || "…"}{#if st.device}<span class="dev">· {st.device}</span>{/if}</span>
          <span class="l2">{state.text} · {info.short}</span>
        {/if}
      </span>
    </svelte:element>
    <button class="quit" on:click={leave} disabled={leaving} aria-label={$driving ? "Revenir à cet appareil" : "Quitter le contrôle à distance"}>
      <Icon name="logOut" size={15} />
      <span>Quitter</span>
    </button>
  </div>
{/if}

<style>
  .pill {
    position: fixed;
    left: calc((100% - var(--dock-w)) / 2);
    transform: translateX(-50%);
    bottom: calc(var(--player-h, 88px) + 12px);
    z-index: 260;
    display: flex;
    align-items: center;
    gap: 4px;
    padding: 4px;
    border-radius: 999px;
    background: rgba(18, 16, 24, 0.92);
    border: 1px solid rgba(31, 163, 255, 0.35);
    box-shadow: 0 12px 34px rgba(0, 0, 0, 0.45);
    backdrop-filter: var(--glass-filter-2);
    max-width: calc(100vw - 24px);
    color: #fff;
  }
  .pill.top {
    left: 50%; /* over the full-screen player, docked or not under it */
    bottom: auto;
    top: calc(env(safe-area-inset-top, 0px) + 64px);
  }
  .who {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 0 10px 0 12px;
    min-width: 0;
    min-height: 40px;
    color: #eaf6ff;
  }
  .dot {
    width: 8px;
    height: 8px;
    flex: none;
    border-radius: 50%;
    background: #8a8595;
  }
  .dot.ok {
    background: #2bd4a4;
    animation: pulse 1.8s ease-out infinite;
  }
  .dot.wait {
    background: #ffc857;
    animation: blink 1s ease-in-out infinite;
  }
  @keyframes pulse {
    0% {
      box-shadow: 0 0 0 0 rgba(43, 212, 164, 0.55);
    }
    70% {
      box-shadow: 0 0 0 7px rgba(43, 212, 164, 0);
    }
    100% {
      box-shadow: 0 0 0 0 rgba(43, 212, 164, 0);
    }
  }
  @keyframes blink {
    50% {
      opacity: 0.35;
    }
  }
  .txt {
    display: flex;
    flex-direction: column;
    line-height: 1.15;
    min-width: 0;
  }
  .l1 {
    font-size: 0.84rem;
    font-weight: 700;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .dev {
    margin-left: 0.35em;
    font-weight: 500;
    color: rgba(234, 246, 255, 0.62);
  }
  .l2 {
    font-size: 0.72rem;
    color: rgba(234, 246, 255, 0.62);
  }
  .quit {
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 7px;
    min-height: 40px;
    padding: 0 14px 0 12px;
    border-radius: 999px;
    font-weight: 800;
    font-size: 0.84rem;
    color: #fff;
    background: rgba(255, 255, 255, 0.08);
  }
  .quit:hover:not(:disabled) {
    background: rgba(255, 255, 255, 0.14);
  }
  .quit:disabled {
    opacity: 0.6;
  }
  @media (max-width: 640px) {
    .pill:not(.top) {
      bottom: calc(var(--mini-room) + var(--tabbar-h) + var(--safe-bottom) + 8px + var(--notices-h, 0px));
    }
  }

  .ended {
    position: fixed;
    inset: 0;
    z-index: 400;
    display: grid;
    place-items: center;
    padding: 24px;
    background: rgba(8, 6, 12, 0.82);
    backdrop-filter: var(--glass-filter-2);
  }
  .card {
    width: min(420px, 100%);
    display: flex;
    flex-direction: column;
    align-items: center;
    text-align: center;
    gap: 14px;
    padding: 28px 24px 24px;
    border-radius: 20px;
    background: var(--bg-elev);
    border: 1px solid var(--bg-hover);
    box-shadow: 0 30px 80px rgba(0, 0, 0, 0.55);
  }
  .badge {
    width: 56px;
    height: 56px;
    border-radius: 18px;
    display: grid;
    place-items: center;
    color: #06140f;
    background: linear-gradient(135deg, #2bd4a4, #1fa3ff);
  }
  h2 {
    margin: 4px 0 0;
    font-size: 1.2rem;
    font-weight: 800;
  }
  p {
    margin: 0;
    font-size: 0.92rem;
    line-height: 1.5;
  }
  .primary {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    margin-top: 6px;
    min-height: 44px;
    padding: 10px 20px;
    border-radius: 999px;
    font-weight: 750;
    color: #06140f;
    background: linear-gradient(90deg, #2bd4a4, #1fa3ff);
    width: 100%;
  }
</style>
