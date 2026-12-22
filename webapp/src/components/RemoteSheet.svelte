<script>
  import { copyText } from "../lib/log.js";
  import { submitField } from "../lib/fieldkeys.js";
  // Remote control, the owner's side: make a link that lets someone drive THIS
  // player, hand it over (a QR code for the person across the room, the share
  // sheet for everyone else), see who is on which link, and cut any of them.
  //
  // A link drives the device it was made on. Four levels, each a superset of
  // the one before — the server holds the line (neezer/webui/remote.py);
  // this sheet only says plainly what each one lends.
  import { onDestroy, tick } from "svelte";
  import { remoteSheet, closeRemoteSheet, isAdmin, toasts } from "../lib/stores.js";
  import { api, failureCause } from "../lib/api.js";
  import { LEVELS, LEVEL_INFO } from "../lib/remote/mode.js";
  import { deviceId, deviceName } from "../lib/remote/device.js";
  import { remoteHost, startHosting, cutAll } from "../lib/remote/hoststate.js";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";
  import { modalFocus } from "../lib/modal.js";
  import { shortLink } from "../lib/applink.js";
  import { sheet, veil } from "../lib/motion.js";

  const DURATIONS = [
    { id: "1h", label: "1 heure", ttl: 3600 },
    { id: "1d", label: "1 jour", ttl: 86400 },
    { id: "7d", label: "7 jours", ttl: 7 * 86400 },
    { id: "none", label: "Sans limite", ttl: null },
  ];

  let level = "queue";
  let duration = "1d";
  let label = "";
  let busy = false;
  let links = [];
  let loaded = false;
  let invite = null; // the link whose QR is on screen
  let qrPath = "";
  let qrSize = 0;
  let qrFor = null;
  let confirmAll = false;
  let refresh = null;
  // Why the list could not be read (null once a read lands). A failed read is
  // not « Aucun lien »: links lent « Sans limite » may be live.
  let loadError = null;
  // One read in flight at a time, and only the newest answer counts: a read
  // that left BEFORE a create / a cut and came back AFTER it used to drop the
  // new link (and the QR on screen) or bring the cut one back.
  let reading = false;
  let gen = 0;

  const device = deviceId();
  const here = deviceName();

  $: open = $remoteSheet;
  $: levels = LEVELS.filter((l) => l !== "admin" || $isAdmin);
  $: if (open) start();
  $: if (!open) stop();
  $: live = $remoteHost.active ? $remoteHost.controllers.length : 0;
  $: if (invite && linkOf(invite) !== qrFor) makeQr(linkOf(invite));

  // The focus on open, again: `use:modalFocus` focuses once, on mount, and a
  // sheet closed then re-opened INSIDE its own outro is never unmounted (Svelte
  // reverses the transition), so the action does not run twice (M2).
  let sheetEl = null;
  let wasOpen = false;
  $: if (open !== wasOpen) {
    wasOpen = open;
    if (open)
      tick().then(() => {
        if (!sheetEl || sheetEl.contains(document.activeElement)) return;
        const first = sheetEl.querySelector("button, [href], input, [tabindex]:not([tabindex='-1'])");
        (first || sheetEl).focus?.({ preventScroll: true });
      });
  }

  function linkOf(l) {
    return shortLink("rc", l.token);
  }

  function start() {
    if (refresh) return;
    // A read left from the previous opening is void (stop() bumped `gen`):
    // this opening asks at once.
    reading = false;
    load();
    // Who is connected changes while the sheet is open; a light re-read.
    refresh = setInterval(load, 4000);
  }
  function stop() {
    clearInterval(refresh);
    refresh = null;
    invite = null;
    confirmAll = false;
    gen++;
  }
  onDestroy(stop);

  async function load() {
    if (reading) return;
    reading = true;
    const mine = ++gen;
    try {
      const r = await api.remoteLinks(device);
      if (mine !== gen) return; // a create, a cut or a close came since
      links = r.links || [];
      loadError = null;
      if (invite) invite = links.find((l) => l.id === invite.id) || null;
      loaded = true;
    } catch (e) {
      if (mine !== gen) return;
      // Keep what is shown; say the list is not current, and why.
      loadError = e || { status: 0 };
      loaded = true;
    } finally {
      reading = false;
    }
  }
  function retryLoad() {
    reading = false;
    load();
  }

  async function create() {
    if (busy) return;
    busy = true;
    try {
      const d = DURATIONS.find((x) => x.id === duration);
      gen++; // an older read in flight does not know this link
      const r = await api.remoteCreate({
        level,
        device,
        device_name: here,
        label: label.trim() || null,
        ttl: d ? d.ttl : 86400,
      });
      gen++;
      links = [r.link, ...links];
      invite = r.link;
      label = "";
      // This device is lent from now on: start answering.
      startHosting();
    } catch (e) {
      toasts.push(
        e?.status === 409
          ? "Lien impossible : 24 liens actifs au plus sur ce compte, coupes-en un"
          : `Lien impossible : ${failureCause(e) || "le serveur ne répond pas"}`,
        "error"
      );
    } finally {
      busy = false;
    }
  }

  async function cut(l) {
    try {
      gen++;
      await api.remoteRevoke(l.id);
      gen++;
      links = links.filter((x) => x.id !== l.id);
      if (invite && invite.id === l.id) invite = null;
      toasts.push(l.label ? `Lien de ${l.label} coupé` : "Lien coupé");
    } catch (e) {
      // Already gone (cut elsewhere, expired): what was asked is done.
      if (e?.status === 404) {
        links = links.filter((x) => x.id !== l.id);
        if (invite && invite.id === l.id) invite = null;
        return;
      }
      toasts.push(`Impossible de couper ce lien : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    }
  }

  async function cutEverything() {
    if (!confirmAll) {
      confirmAll = true;
      return;
    }
    try {
      gen++;
      await cutAll();
      gen++;
      links = [];
      loadError = null;
      invite = null;
      toasts.push("Contrôle à distance coupé");
    } catch (e) {
      toasts.push(`Impossible de tout couper : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    } finally {
      confirmAll = false;
    }
  }

  // The QR library is only needed here, so it is only loaded here.
  async function makeQr(link) {
    qrFor = link;
    try {
      const { default: qrcode } = await import("qrcode-generator");
      const qr = qrcode(0, "M");
      qr.addData(link);
      qr.make();
      const n = qr.getModuleCount();
      let d = "";
      for (let r = 0; r < n; r++)
        for (let c = 0; c < n; c++) if (qr.isDark(r, c)) d += `M${c} ${r}h1v1h-1z`;
      if (qrFor !== link) return;
      qrSize = n;
      qrPath = d;
    } catch {
      qrPath = "";
    }
  }

  async function copy(l) {
    if (await copyText(linkOf(l))) toasts.push("Lien copié");
    else toasts.push("Copie impossible — sélectionne le lien", "error");
  }

  async function share(l) {
    const data = {
      title: "Piloter ma musique",
      text: `Tu peux piloter ma musique (${LEVEL_INFO[l.level].name.toLowerCase()}) :`,
      url: linkOf(l),
    };
    if (navigator.share) {
      try {
        await navigator.share(data);
        return;
      } catch (e) {
        if (e && e.name === "AbortError") return;
      }
    }
    copy(l);
  }

  function expiry(l) {
    if (!l.expires) return "Sans limite";
    const ms = new Date(l.expires).getTime() - Date.now();
    if (!(ms > 0)) return "Expiré";
    // Sixty minutes are an hour: a link just lent for 1 h said « 60 min ».
    const min = Math.max(1, Math.round(ms / 60e3));
    if (min < 60) return `Expire dans ${min} min`;
    const h = Math.round(ms / 3600e3);
    if (h < 48) return `Expire dans ${h} h`;
    return `Expire dans ${Math.round(ms / 864e5)} j`;
  }

  function onKey(e) {
    if (open && e.key === "Escape") closeRemoteSheet();
  }
</script>

<svelte:window on:keydown={onKey} />

{#if open}
  <!-- svelte-ignore a11y_click_events_have_key_events a11y_no_static_element_interactions -->
  <div class="backdrop" transition:veil={{ for: "sheet" }} on:click={closeRemoteSheet}>
    <div
      class="sheet"
      transition:sheet
      bind:this={sheetEl}
      role="dialog"
      aria-modal="true"
      aria-label="Contrôle à distance"
      tabindex="-1"
      on:click|stopPropagation
      use:modalFocus
    >
      <header>
        <div class="title">
          <span class="badge" class:live={live > 0}><Icon name="remote" size={20} /></span>
          <div class="txt">
            <h2>Contrôle à distance</h2>
            {#if live > 0}
              <span class="live-line"><span class="dot"></span>{live === 1 ? "1 appareil pilote ce lecteur" : `${live} appareils pilotent ce lecteur`}</span>
            {/if}
          </div>
        </div>
        <button class="ic" on:click={closeRemoteSheet} aria-label="Fermer"><Icon name="close" size={20} /></button>
      </header>

      {#if invite}
        <div class="invite">
          <div class="qr" aria-label="QR code du lien">
            {#if qrPath}
              <svg viewBox={`-2 -2 ${qrSize + 4} ${qrSize + 4}`} shape-rendering="crispEdges" role="img" aria-label="QR code">
                <rect x="-2" y="-2" width={qrSize + 4} height={qrSize + 4} fill="#fff" />
                <path d={qrPath} fill="#0f0d13" />
              </svg>
            {:else}
              <span class="qr-ph"></span>
            {/if}
          </div>
          <div class="linkcol">
            <span class="lvl">
              <Icon name={LEVEL_INFO[invite.level].icon} size={15} />
              {LEVEL_INFO[invite.level].name}{#if invite.label} · pour {invite.label}{/if}
            </span>
            <span class="lbl muted">{expiry(invite)}.</span>
            <button class="link" on:click={() => copy(invite)} title="Copier le lien">
              <span class="url">{linkOf(invite).replace(/^https?:\/\//, "")}</span>
              <Icon name="copy" size={16} />
            </button>
            <div class="actions">
              <button class="primary" on:click={() => share(invite)}><Icon name="share" size={16} /> Partager</button>
              <button class="ghost" on:click={() => (invite = null)}><Icon name="check" size={16} /> Terminé</button>
            </div>
          </div>
        </div>
      {:else}
        <section class="new">
          <h3>Nouveau lien</h3>
          <div class="levels" role="radiogroup" aria-label="Ce que le lien permet">
            {#each levels as l}
              <button
                class="level"
                class:sel={level === l}
                class:warn={l === "admin"}
                role="radio"
                aria-checked={level === l}
                on:click={() => (level = l)}
              >
                <span class="li"><Icon name={LEVEL_INFO[l].icon} size={18} /></span>
                <span class="lt">
                  <span class="ln">{LEVEL_INFO[l].name}</span>
                </span>
                <span class="tick" aria-hidden="true">{#if level === l}<Icon name="check" size={14} />{/if}</span>
              </button>
            {/each}
          </div>

          <div class="row">
            <span class="rl">Durée</span>
            <div class="seg" role="radiogroup" aria-label="Durée du lien">
              {#each DURATIONS as d}
                <button role="radio" aria-checked={duration === d.id} class:sel={duration === d.id} on:click={() => (duration = d.id)}>{d.label}</button>
              {/each}
            </div>
          </div>
          <label class="row">
            <span class="rl">Pour</span>
            <input type="text" maxlength="40" placeholder="Prénom (facultatif)" bind:value={label} use:submitField={{ enter: create }} />
          </label>

          <footer>
            <button class="primary" on:click={create} disabled={busy}>
              {#if busy}<span class="spin" data-motion="status"></span> Création…{:else}<Icon name="link" size={17} /> Créer le lien{/if}
            </button>
          </footer>
        </section>
      {/if}

      <section class="links">
        <h3>Liens actifs</h3>
        {#if !loaded}
          <p class="muted empty">…</p>
        {:else if loadError && !links.length}
          <LoadFailed inline error={loadError} notFound="Les liens n'ont pas pu être lus." on:retry={retryLoad} />
        {:else if !links.length}
          <p class="muted empty">Aucun lien sur ce lecteur.</p>
        {:else}
          <ul>
            {#each links as l (l.id)}
              <li>
                <span class="av" class:on={l.controllers > 0}><Icon name={LEVEL_INFO[l.level].icon} size={16} /></span>
                <span class="meta">
                  <span class="name">{l.label || LEVEL_INFO[l.level].name}</span>
                  <span class="sub2">
                    {#if l.label}{LEVEL_INFO[l.level].short} · {/if}{expiry(l)}{#if l.controllers > 0} · <b class="ok">{l.controllers === 1 ? "connecté" : `${l.controllers} connectés`}</b>{/if}
                  </span>
                </span>
                <button class="mini" on:click={() => (invite = l)} aria-label="Afficher le QR code"><Icon name="share" size={16} /></button>
                <button class="mini danger" on:click={() => cut(l)} aria-label="Couper ce lien"><Icon name="close" size={16} /></button>
              </li>
            {/each}
          </ul>
          {#if loadError}
            <p class="muted stale" role="status">Liste non actualisée : {failureCause(loadError) || "le serveur ne répond pas"}.</p>
          {/if}
        {/if}
      </section>

      <footer class="endrow">
        <span class="muted here"><Icon name="monitor" size={14} /> Ce lecteur : {here}</span>
        {#if links.length || loadError}
          <button class="danger" class:armed={confirmAll} on:click={cutEverything}>
            <Icon name="logOut" size={16} />
            {confirmAll ? "Confirmer : tout le monde est déconnecté" : "Tout couper"}
          </button>
        {/if}
      </footer>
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
    width: min(600px, 100%);
    max-height: calc(100dvh - 36px);
    overflow-y: auto;
    background: var(--bg-elev);
    border: 1px solid var(--bg-hover);
    border-radius: 18px;
    box-shadow: 0 30px 80px rgba(0, 0, 0, 0.55);
    padding: 20px 22px 22px;
    display: flex;
    flex-direction: column;
    gap: 20px;
  }
  header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
  }
  .title {
    display: flex;
    align-items: center;
    gap: 14px;
    min-width: 0;
  }
  .badge {
    width: 44px;
    height: 44px;
    border-radius: 14px;
    display: grid;
    place-items: center;
    flex: none;
    color: var(--text);
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
  }
  .badge.live {
    color: var(--onbtn);
    border-color: transparent;
    background: var(--btn);
  }
  .txt {
    display: flex;
    flex-direction: column;
    gap: 3px;
    min-width: 0;
  }
  h2 {
    margin: 0;
    font-size: 1.15rem;
    font-weight: 800;
    letter-spacing: -0.01em;
  }
  .live-line {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    font-size: 0.86rem;
    color: var(--text-dim);
  }
  .dot {
    width: 8px;
    height: 8px;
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
  .ic {
    color: var(--text-dim);
    display: grid;
    place-items: center;
    padding: 6px;
    border-radius: 10px;
  }
  .ic:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  h3 {
    margin: 0 0 12px;
    font-size: 0.78rem;
    font-weight: 700;
    letter-spacing: 0.06em;
    text-transform: uppercase;
    color: var(--text-dim);
  }

  /* -- levels -------------------------------------------------------------- */
  .levels {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 10px;
  }
  .level {
    position: relative;
    display: grid;
    grid-template-columns: 34px 1fr;
    gap: 12px;
    align-items: center;
    text-align: left;
    padding: 14px 14px 14px 12px;
    border-radius: 14px;
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
    color: var(--text);
    transition:
      border-color var(--dur-instant) var(--ease-standard),
      background var(--dur-instant) var(--ease-standard);
  }
  .level:hover {
    border-color: var(--dim);
  }
  .level.sel {
    border-color: var(--ac-mark);
    background: var(--s2);
    box-shadow: 0 0 0 3px color-mix(in srgb, var(--ac-mark) 12%, transparent);
  }
  .level.warn.sel {
    border-color: var(--bad);
    background: var(--s2);
    box-shadow: 0 0 0 3px color-mix(in srgb, var(--bad) 12%, transparent);
  }
  .li {
    width: 34px;
    height: 34px;
    border-radius: 10px;
    display: grid;
    place-items: center;
    background: var(--bg);
    color: var(--text-dim);
  }
  .level.sel .li {
    color: var(--ac-text);
  }
  .level.warn.sel .li {
    color: var(--bad);
  }
  .lt {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
    padding-right: 16px;
  }
  .ln {
    font-weight: 750;
    font-size: 0.93rem;
  }
  .tick {
    position: absolute;
    top: calc(50% - 9px);
    right: 14px;
    width: 18px;
    height: 18px;
    display: grid;
    place-items: center;
    border-radius: 50%;
    color: var(--bg);
    background: transparent;
  }
  .level.sel .tick {
    background: var(--ac-mark);
  }
  .level.warn.sel .tick {
    background: var(--bad);
  }

  .row {
    display: grid;
    grid-template-columns: 64px 1fr;
    align-items: center;
    gap: 12px;
    margin-top: 14px;
  }
  .rl {
    font-size: 0.85rem;
    color: var(--text-dim);
    font-weight: 600;
  }
  .seg {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    padding: 3px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    gap: 2px;
  }
  .seg button {
    min-height: 36px;
    border-radius: 9px;
    font-size: 0.82rem;
    font-weight: 650;
    color: var(--text-dim);
    white-space: nowrap;
  }
  .seg button.sel {
    color: var(--text);
    background: var(--bg-hover);
  }
  input[type="text"] {
    min-height: 42px;
    padding: 0 12px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text);
    font: inherit;
    font-size: 0.9rem;
    min-width: 0;
  }
  input[type="text"]:focus {
    outline: none;
    border-color: var(--ac-mark);
  }
  .new footer {
    margin-top: 16px;
  }

  /* -- invite -------------------------------------------------------------- */
  .invite {
    display: grid;
    grid-template-columns: auto 1fr;
    gap: 18px;
    align-items: center;
    padding: 14px;
    border-radius: 16px;
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
  }
  .qr {
    width: 156px;
    height: 156px;
    border-radius: 12px;
    overflow: hidden;
    background: #fff;
  }
  .qr svg {
    width: 100%;
    height: 100%;
    display: block;
  }
  .qr-ph {
    display: block;
    width: 100%;
    height: 100%;
    background: linear-gradient(90deg, #eee 0%, #fafafa 50%, #eee 100%);
  }
  .linkcol {
    display: flex;
    flex-direction: column;
    gap: 9px;
    min-width: 0;
  }
  .lvl {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    font-weight: 750;
    font-size: 0.92rem;
    color: var(--ac-text);
  }
  .lbl {
    font-size: 0.8rem;
  }
  .link {
    display: flex;
    align-items: center;
    gap: 10px;
    justify-content: space-between;
    padding: 10px 12px;
    border-radius: 10px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text);
    text-align: left;
    min-width: 0;
  }
  .link:hover {
    border-color: var(--ac-mark);
  }
  .url {
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    font-size: 0.78rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    min-width: 0;
  }
  .actions {
    display: flex;
    gap: 8px;
    flex-wrap: wrap;
  }

  /* -- links --------------------------------------------------------------- */
  .stale {
    margin: 8px 0 0;
    font-size: 0.8rem;
  }
  .empty {
    margin: 0;
    font-size: 0.88rem;
    line-height: 1.45;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }
  li {
    display: grid;
    grid-template-columns: 36px 1fr auto auto;
    align-items: center;
    gap: 10px;
    padding: 8px 4px;
    border-radius: 12px;
  }
  .av {
    width: 36px;
    height: 36px;
    border-radius: 11px;
    display: grid;
    place-items: center;
    color: var(--text-dim);
    background: var(--bg-card);
    border: 1px solid var(--bg-hover);
  }
  .av.on {
    color: var(--onbtn);
    border-color: transparent;
    background: var(--btn);
  }
  .meta {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
  }
  .name {
    font-weight: 650;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .sub2 {
    font-size: 0.78rem;
    color: var(--text-dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .ok {
    color: var(--ac-text);
    font-weight: 700;
  }
  .mini {
    width: 40px;
    height: 40px;
    border-radius: 12px;
    display: grid;
    place-items: center;
    color: var(--text-dim);
    border: 1px solid var(--bg-hover);
  }
  .mini:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  .mini.danger:hover {
    color: var(--bad);
    border-color: color-mix(in srgb, var(--bad) 50%, transparent);
    background: color-mix(in srgb, var(--bad) 8%, transparent);
  }

  footer {
    display: flex;
    justify-content: flex-end;
    gap: 10px;
  }
  footer.endrow {
    justify-content: space-between;
    align-items: center;
    flex-wrap: wrap;
  }
  .here {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    font-size: 0.8rem;
  }
  button.primary,
  button.ghost,
  button.danger {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    padding: 10px 18px;
    border-radius: 999px;
    font-weight: 700;
    font-size: 0.9rem;
    min-height: 42px;
  }
  .primary {
    background: var(--btn);
    color: var(--onbtn);
  }
  .primary:hover:not(:disabled) {
    filter: brightness(1.08);
  }
  .ghost {
    color: var(--text);
    border: 1px solid var(--bg-hover);
  }
  .ghost:hover {
    background: var(--bg-hover);
  }
  .danger {
    color: var(--text-dim);
    border: 1px solid var(--bg-hover);
  }
  .danger.armed {
    color: var(--bad);
    border-color: color-mix(in srgb, var(--bad) 50%, transparent);
    background: color-mix(in srgb, var(--bad) 8%, transparent);
  }
  @media (hover: hover) {
    .danger:hover {
      color: var(--bad);
      border-color: color-mix(in srgb, var(--bad) 50%, transparent);
      background: color-mix(in srgb, var(--bad) 8%, transparent);
    }
  }
  button:disabled {
    opacity: 0.6;
  }
  .spin {
    width: 14px;
    height: 14px;
    border-radius: 50%;
    border: 2px solid color-mix(in srgb, var(--onbtn) 35%, transparent);
    border-top-color: var(--onbtn);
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
      border-radius: 20px 20px 0 0;
      border-bottom: none;
      max-height: 94dvh;
      padding: 18px 16px max(22px, env(safe-area-inset-bottom));
    }
    .levels {
      grid-template-columns: 1fr;
    }
    .row {
      grid-template-columns: 1fr;
      gap: 8px;
    }
    .seg button {
      font-size: 0.78rem;
    }
    .invite {
      grid-template-columns: 1fr;
      justify-items: center;
      text-align: center;
    }
    .qr {
      width: min(62vw, 240px);
      height: min(62vw, 240px);
    }
    .linkcol {
      width: 100%;
      align-items: center;
    }
    .link {
      width: 100%;
    }
    .actions {
      width: 100%;
      justify-content: center;
    }
    .actions button {
      flex: 1;
    }
    .new footer button {
      width: 100%;
    }
    footer.endrow {
      flex-direction: column-reverse;
      align-items: stretch;
      gap: 12px;
    }
    .here {
      justify-content: center;
    }
  }
</style>
