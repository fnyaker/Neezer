<script>
  // « Appareils »: the players open on this account. One tap takes control of
  // another one and shows what IT plays; one tap comes back to this one
  // (lib/remote/driving.js). The list is read while it is on screen, and only
  // then: nothing asks who is there the rest of the time.
  import { keyed } from "../lib/keyed.js";
  import { onDestroy, tick } from "svelte";
  import { devicesSheet, screenSheet, openRemoteSheet, toasts } from "../lib/stores.js";
  import { api, failureCause } from "../lib/api.js";
  import { wire } from "../lib/remote/wire.js";
  import { deviceId, deviceName } from "../lib/remote/device.js";
  import { driving, drive, comeBack } from "../lib/remote/driving.js";
  import { modalFocus } from "../lib/modal.js";
  import { submitField } from "../lib/fieldkeys.js";
  import { sheet, veil, swap, collapse } from "../lib/motion.js";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";

  const EVERY = 3000;
  const me = deviceId();

  let devices = [];
  let screens = []; // « Diffuser »: the ones made by a link
  let myName = deviceName();
  let loaded = false;
  let loadError = null;
  let timer = null;
  let run = 0;
  let going = null; // the device being taken
  let naming = false;
  let draft = "";

  $: open = $devicesSheet;
  $: open ? start() : stop();
  // The one being driven stays in its place while its own word is late.
  $: others =
    $driving && $driving.kind !== "cast" && !devices.some((d) => d.device === $driving.device)
      ? [{ ...$driving, playing: false, track: null }, ...devices]
      : devices;
  $: rows = [...others, ...screens.filter((s) => s.online || s.track)];

  function start() {
    if (timer) return;
    run += 1;
    load(run);
  }
  function stop() {
    run += 1;
    clearTimeout(timer);
    timer = null;
    naming = false;
  }
  onDestroy(stop);

  async function load(mine) {
    clearTimeout(timer);
    timer = setTimeout(() => {}, 0); // a read is under way
    if (!document.hidden) {
      const r = await wire(`/api/remote/devices?device=${encodeURIComponent(me)}`, { timeout: 6000 });
      if (mine !== run) return;
      if (r.ok && r.data) {
        devices = r.data.devices || [];
        screens = (r.data.screens || []).map((s) => ({ ...s, kind: "cast" }));
        if (r.data.name && !naming) myName = r.data.name;
        loadError = null;
      } else loadError = r.network ? { status: 0 } : { status: r.status, message: r.data?.error };
      loaded = true;
    }
    timer = setTimeout(() => load(mine), EVERY);
  }
  const retry = () => load(++run);

  const close = () => devicesSheet.set(false);

  async function take(d) {
    if (going) return;
    if ($driving?.device === d.device) return close();
    going = d.device;
    const ok = await drive({ device: d.device, name: d.name, kind: d.kind });
    going = null;
    if (ok) close();
  }
  function home() {
    if ($driving) comeBack();
    close();
  }

  async function rename() {
    const name = draft.trim();
    naming = false;
    if (name === myName) return;
    try {
      const r = await api.remoteRename(me, name);
      myName = r.name || deviceName();
    } catch (e) {
      toasts.push(`Nom non enregistré : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    }
  }
  async function editName() {
    draft = myName;
    naming = true;
    await tick();
    field?.select();
  }
  let field = null;

  const icon = (d) =>
    d.kind === "cast" ? "cast" : d.kind === "app" || /Android|iOS/.test(d.name) ? "smartphone" : "monitor";
  const what = (d) =>
    d.track ? [d.track.title, d.track.display_artist || d.track.artist?.name].filter(Boolean).join(" · ") : "";

  function lend() {
    close();
    openRemoteSheet();
  }
</script>

<svelte:window on:keydown={(e) => open && !naming && !$screenSheet && e.key === "Escape" && close()} />

{#if open}
  <!-- svelte-ignore a11y_click_events_have_key_events a11y_no_static_element_interactions -->
  <div class="backdrop" transition:veil={{ for: "sheet" }} on:click={close}>
    <div class="sheet" transition:sheet role="dialog" aria-modal="true" aria-label="Appareils" tabindex="-1" on:click|stopPropagation use:modalFocus>
      <header>
        <h2>Appareils</h2>
        <button class="ic" on:click={close} aria-label="Fermer"><Icon name="close" size={20} /></button>
      </header>

      <ul>
        <li class="dev" class:on={!$driving}>
          {#if naming}
            <span class="av"><Icon name={icon({ name: deviceName() })} size={19} /></span>
            <input
              bind:this={field}
              bind:value={draft}
              maxlength="40"
              aria-label="Nom de cet appareil"
              use:submitField={{ enter: rename, escape: () => (naming = false) }}
            />
            <button class="mini" on:click={rename} aria-label="Enregistrer le nom"><Icon name="check" size={17} /></button>
          {:else}
            <button class="pick" on:click={home} aria-current={!$driving}>
              <span class="av"><Icon name={icon({ name: deviceName() })} size={19} /></span>
              <span class="meta">
                <span class="name">Cet appareil</span>
                <span class="sub">{myName}</span>
              </span>
              {#if !$driving}<span class="tick" in:swap><Icon name="check" size={16} /></span>{/if}
            </button>
            <button class="mini" on:click={editName} aria-label="Renommer cet appareil" title="Renommer"><Icon name="edit" size={16} /></button>
          {/if}
        </li>
        {#each keyed(rows, (d) => d.device) as { item: d, rowKey } (rowKey)}
          <li class="dev" class:on={$driving?.device === d.device} transition:collapse>
            <button class="pick" on:click={() => take(d)} disabled={!!going && going !== d.device} aria-current={$driving?.device === d.device}>
              <span class="av"><Icon name={icon(d)} size={19} /></span>
              <span class="meta">
                <span class="name">{d.name}</span>
                <span class="sub">
                  {#if d.driver}Piloté par {d.driver}{:else if d.kind === "cast" && !d.online}En attente de l'écran{:else if what(d)}{what(d)}{:else}{d.kind === "cast" ? "Prêt" : "À l'arrêt"}{/if}
                </span>
              </span>
              {#if going === d.device}
                <span class="spin" data-motion="status" aria-label="Connexion"></span>
              {:else if $driving?.device === d.device}
                <span class="tick" in:swap><Icon name="check" size={16} /></span>
              {:else if d.playing}
                <span class="eq" class:run={d.playing} data-motion="status" aria-label="En lecture"><i></i><i></i><i></i></span>
              {/if}
            </button>
            {#if d.kind === "cast"}
              <button class="mini" on:click={() => screenSheet.set({ id: d.id })} aria-label="Lien, affichage et qualité de {d.name}" title="Lien, affichage et qualité"><Icon name="settings" size={17} /></button>
            {/if}
          </li>
        {/each}
      </ul>
      {#if loadError && !devices.length}
        <LoadFailed inline error={loadError} notFound="La liste n'a pas pu être lue." on:retry={retry} />
      {:else if loaded && !rows.length}
        <p class="empty" in:swap>Aucun autre appareil ouvert</p>
      {/if}

      <div class="doors">
        <button class="door" on:click={() => screenSheet.set({})}>
          <Icon name="cast" size={18} />
          <span>Diffuser sur un écran</span>
          <Icon name="chevronRight" size={17} />
        </button>
        <button class="door" on:click={lend}>
          <Icon name="link" size={18} />
          <span>Prêter ce lecteur par un lien</span>
          <Icon name="chevronRight" size={17} />
        </button>
      </div>
    </div>
  </div>
{/if}

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 300;
    background: rgba(8, 6, 12, 0.62);
    display: grid;
    place-items: center;
    padding: 18px;
  }
  .sheet {
    width: min(460px, 100%);
    max-height: calc(100dvh - 36px);
    overflow-y: auto;
    background: var(--bg-elev);
    border: 1px solid var(--bg-hover);
    border-radius: 18px;
    box-shadow: 0 30px 80px rgba(0, 0, 0, 0.55);
    padding: 18px 16px 16px;
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 0 2px 0 8px;
  }
  h2 {
    margin: 0;
    font-size: 1.15rem;
    font-weight: 800;
    letter-spacing: -0.01em;
  }
  .ic,
  .mini {
    width: 44px;
    height: 44px;
    flex: none;
    display: grid;
    place-items: center;
    border-radius: 12px;
    color: var(--text-dim);
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .dev {
    display: flex;
    align-items: center;
    gap: 4px;
    min-height: 64px;
    padding: 0 6px 0 0;
    border-radius: 14px;
    transition: background-color var(--dur-fast) var(--ease-standard);
  }
  .dev.on {
    background: var(--bg-card);
  }
  .pick {
    flex: 1;
    min-width: 0;
    min-height: 64px;
    display: grid;
    grid-template-columns: 42px minmax(0, 1fr) auto;
    align-items: center;
    gap: 14px;
    padding: 0 8px 0 10px;
    border-radius: 14px;
    text-align: left;
    color: var(--text);
  }
  .pick:disabled {
    opacity: 0.55;
  }
  .av {
    width: 42px;
    height: 42px;
    border-radius: 13px;
    display: grid;
    place-items: center;
    color: var(--text-dim);
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
    transition:
      background-color var(--dur-fast) var(--ease-standard),
      color var(--dur-fast) var(--ease-standard);
  }
  .on .av {
    color: var(--onbtn);
    border-color: transparent;
    background: var(--btn);
  }
  .dev > .av {
    flex: none;
    margin-left: 10px;
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 3px;
    min-width: 0;
  }
  .name,
  .sub {
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .name {
    font-weight: 700;
    font-size: 0.96rem;
  }
  .sub {
    font-size: 0.82rem;
    color: var(--text-dim);
  }
  .tick {
    color: var(--ac-text);
    display: grid;
    place-items: center;
    width: 24px;
  }
  input {
    flex: 1;
    min-width: 0;
    height: 44px;
    margin-left: 10px;
    padding: 0 12px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text);
    font: inherit;
  }
  input:focus {
    outline: none;
    border-color: var(--ac-mark);
  }
  .empty {
    margin: 0;
    padding: 6px 10px 10px;
    font-size: 0.88rem;
    color: var(--text-dim);
  }
  .doors {
    border-top: 1px solid var(--bg-hover);
    padding-top: 8px;
    display: flex;
    flex-direction: column;
  }
  .door {
    display: grid;
    grid-template-columns: 42px minmax(0, 1fr) auto;
    align-items: center;
    gap: 14px;
    min-height: 52px;
    padding: 0 12px 0 10px;
    border-radius: 14px;
    text-align: left;
    font-weight: 600;
    font-size: 0.92rem;
    color: var(--text);
  }
  .door > :global(:first-child) {
    justify-self: center;
    color: var(--text-dim);
  }
  .door > :global(:last-child) {
    color: var(--text-dim);
  }
  @media (hover: hover) {
    .ic:hover,
    .mini:hover {
      color: var(--text);
      background: var(--bg-hover);
    }
    .pick:hover:not(:disabled),
    .door:hover {
      background: var(--bg-hover);
    }
  }
  .eq {
    display: flex;
    align-items: flex-end;
    justify-content: center;
    gap: 2px;
    width: 24px;
    height: 14px;
  }
  .eq i {
    width: 3px;
    height: 100%;
    border-radius: 1px;
    background: var(--ac-mark);
    transform: scaleY(0.4);
    transform-origin: bottom;
    animation: eq 0.9s ease-in-out infinite alternate;
  }
  .eq i:nth-child(2) {
    animation-delay: -0.5s;
  }
  .eq i:nth-child(3) {
    animation-delay: -0.2s;
  }
  @keyframes eq {
    to {
      transform: scaleY(1);
    }
  }
  .spin {
    width: 16px;
    height: 16px;
    margin: 0 4px;
    border-radius: 50%;
    border: 2px solid var(--bg-hover);
    border-top-color: var(--ac-mark);
    animation: spin 0.7s linear infinite;
  }
  @keyframes spin {
    to {
      transform: rotate(360deg);
    }
  }
  @media (max-width: 640px) {
    .backdrop {
      place-items: end center;
      padding: 0;
    }
    .sheet {
      width: 100%;
      border-radius: 20px 20px 0 0;
      border-bottom: none;
      max-height: 90dvh;
      padding: 16px 12px max(16px, env(safe-area-inset-bottom));
    }
  }
</style>
