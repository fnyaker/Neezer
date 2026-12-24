<script>
  // « Diffuser »: a link that turns whatever opens it into a player this account
  // drives (neezer/webui/cast.py). One screen at a time here: its QR code and
  // link while it is awaited, then what it shows, its quality, and the way to
  // take control of it. A television with no camera shows a code instead (/tv).
  //
  // `screenSheet` holds { id } for a screen already made, { code } read from a
  // television, or {} for « the next one »: a screen made and never opened is
  // used again rather than piling up.
  import { onDestroy } from "svelte";
  import { get } from "svelte/store";
  import { screenSheet, devicesSheet, player, toasts } from "../lib/stores.js";
  import { api, failureCause } from "../lib/api.js";
  import { appRoot } from "../lib/applink.js";
  import { copyText } from "../lib/log.js";
  import { submitField } from "../lib/fieldkeys.js";
  import { driving, drive, comeBack } from "../lib/remote/driving.js";
  import { modalFocus } from "../lib/modal.js";
  import { screenCode } from "../lib/screencode.js";
  import { readPhoto, scanWay } from "../lib/qrread.js";
  import { sheet, veil, swap, collapse } from "../lib/motion.js";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";
  import QrScan from "./QrScan.svelte";

  const EVERY = 2000; // while the sheet is on screen
  const VIEWS = [
    { id: "title", label: "Titre" },
    { id: "next", label: "Titres suivants" },
    { id: "animation", label: "Animation" },
  ];
  const QUALITIES = [
    { id: "FLAC", label: "FLAC" },
    { id: "OPUS_320", label: "Haute" },
    { id: "OPUS_192", label: "Bonne" },
    { id: "OPUS_128", label: "Éco" },
  ];

  let screen = null;
  let error = null;
  let run = 0;
  let timer = null;
  let code = "";
  let busy = false;
  let naming = false;
  let draft = "";
  let field = null;
  let scanning = false;
  let photo = null;
  const scan = scanWay();
  let qrPath = "";
  let qrSize = 0;

  $: open = !!$screenSheet;
  $: open ? start($screenSheet) : stop();
  $: link = screen ? window.location.origin + screen.path : "";
  $: if (link) drawQr(link);
  $: tv = `${window.location.host}${appRoot(window.location.pathname)}tv`;
  $: driven = screen && $driving?.device === screen.device;
  $: mine = $driving ? 0 : $player.queue.length;

  function start(asked) {
    if (timer) return;
    timer = setTimeout(() => {}, 0);
    const me = ++run;
    screen = null;
    error = null;
    code = asked.code || "";
    if (asked.code) return pair();
    find(asked.id, me);
  }
  function stop() {
    run += 1;
    clearTimeout(timer);
    timer = null;
    naming = false;
    scanning = false;
  }
  onDestroy(stop);
  const close = () => screenSheet.set(null);

  async function find(id, me) {
    try {
      const { links } = await api.castLinks();
      if (me !== run) return;
      const known = links.find((l) => (id ? l.id === id : !l.online && !l.track));
      screen = known || (await api.castCreate({}));
      if (me !== run) return;
      follow(me);
    } catch (e) {
      if (me === run) error = tooMany(e) || e || { status: 0 };
    }
  }
  const tooMany = (e) => {
    if (e?.status !== 409) return null;
    toasts.push("8 écrans au plus : arrête la diffusion de l'un d'eux", "error");
    close();
    return e;
  };
  // The screen opens in another room: its state is read while the sheet is on.
  function follow(me) {
    timer = setTimeout(async () => {
      if (!document.hidden && !busy) {
        try {
          const { links } = await api.castLinks();
          if (me !== run) return;
          const now = links.find((l) => l.id === screen.id);
          if (!now) return close();
          if (!busy) screen = now;
        } catch {
          /* the next read says it */
        }
      }
      if (me === run) follow(me);
    }, EVERY);
  }

  async function pair() {
    const typed = code.replace(/[^a-z0-9]/gi, "").toUpperCase();
    if (typed.length !== 6 || busy) return;
    busy = true;
    const me = run;
    try {
      const before = screen;
      const made = await api.castCreate({ code: typed });
      // The one made for the QR code was never opened: it goes.
      if (before && !before.online && !before.track) api.castCut(before.id).catch(() => {});
      if (me !== run) return;
      code = "";
      screen = made;
      follow(++run);
    } catch (e) {
      if (tooMany(e)) return;
      toasts.push(
        e?.status === 404
          ? "Code inconnu ou expiré"
          : e?.status === 429
            ? "Trop d'essais, réessaie dans quelques minutes"
            : `Écran non relié : ${failureCause(e) || "le serveur ne répond pas"}`,
        "error"
      );
      if (!screen && me === run) find(null, me);
    } finally {
      busy = false;
    }
  }

  const WRONG = "Ce n'est pas le code d'un écran";
  /** What a QR code says: the television's code ends the scan, and links it. */
  function scanned(text) {
    const found = screenCode(text);
    if (!found) return false;
    code = found;
    pair();
    return true;
  }
  async function snapped() {
    const file = photo.files[0];
    photo.value = "";
    if (!file) return;
    try {
      const said = await readPhoto(file);
      if (!said || !scanned(said)) toasts.push(said ? WRONG : "Aucun QR code sur cette photo", "error");
    } catch {
      toasts.push("Photo illisible", "error");
    }
  }

  async function set(fields) {
    const was = screen;
    screen = { ...screen, ...fields };
    busy = true;
    try {
      screen = await api.castSet(was.id, fields);
    } catch (e) {
      screen = was;
      toasts.push(`Réglage non enregistré : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    } finally {
      busy = false;
    }
  }
  function editName() {
    draft = screen.name;
    naming = true;
    requestAnimationFrame(() => field?.select());
  }
  function rename() {
    naming = false;
    if (draft.trim() && draft.trim() !== screen.name) set({ name: draft.trim() });
  }

  async function take(bring) {
    const ok = await drive({ device: screen.device, name: screen.name, kind: "cast" }, { bring });
    if (!ok) return;
    close();
    devicesSheet.set(false);
  }

  async function cut() {
    const { id, name } = screen;
    try {
      if (driven) comeBack();
      await api.castCut(id);
      toasts.push(`Diffusion arrêtée sur ${name}`);
      close();
    } catch (e) {
      if (e?.status === 404) return close();
      toasts.push(`Diffusion non arrêtée : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    }
  }

  let drawn = "";
  async function drawQr(text) {
    if (drawn === text) return;
    drawn = text;
    const { default: qrcode } = await import("qrcode-generator");
    const qr = qrcode(0, "M");
    qr.addData(text);
    qr.make();
    const n = qr.getModuleCount();
    let d = "";
    for (let r = 0; r < n; r++) for (let c = 0; c < n; c++) if (qr.isDark(r, c)) d += `M${c} ${r}h1v1h-1z`;
    if (drawn !== text) return;
    qrSize = n;
    qrPath = d;
  }

  async function copy() {
    if (await copyText(link)) toasts.push("Lien copié");
    else toasts.push("Copie impossible, sélectionne le lien", "error");
  }
  async function share() {
    if (navigator.share) {
      try {
        return await navigator.share({ title: "Diffuser ma musique", text: "Ouvre ce lien sur l'écran qui jouera la musique :", url: link });
      } catch (e) {
        if (e?.name === "AbortError") return;
      }
    }
    copy();
  }
  const slide = (list, id) => Math.max(0, list.findIndex((x) => x.id === id));
</script>

<svelte:window on:keydown={(e) => open && !naming && !scanning && e.key === "Escape" && close()} />

{#if open}
  <!-- svelte-ignore a11y_click_events_have_key_events a11y_no_static_element_interactions -->
  <div class="backdrop" transition:veil={{ for: "sheet" }} on:click={close}>
    <div class="sheet" transition:sheet role="dialog" aria-modal="true" aria-label="Diffuser" tabindex="-1" on:click|stopPropagation use:modalFocus>
      <header>
        {#if naming}
          <input bind:this={field} bind:value={draft} maxlength="40" aria-label="Nom de l'écran" use:submitField={{ enter: rename, escape: () => (naming = false) }} />
          <button class="ic" on:click={rename} aria-label="Enregistrer le nom"><Icon name="check" size={18} /></button>
        {:else}
          <div class="head">
            <h2>{screen?.online || screen?.track ? screen.name : "Diffuser"}</h2>
            {#if screen}
              {#key screen.online}
                <span class="state" class:ok={screen.online} in:swap role="status">
                  <span class="dot" data-motion="status"></span>{screen.online ? "Écran connecté" : "En attente de l'écran"}
                </span>
              {/key}
            {/if}
          </div>
          {#if screen}<button class="ic" on:click={editName} aria-label="Renommer l'écran" title="Renommer"><Icon name="edit" size={17} /></button>{/if}
        {/if}
        <button class="ic" on:click={close} aria-label="Fermer"><Icon name="close" size={20} /></button>
      </header>

      {#if error}
        <LoadFailed inline {error} notFound="L'écran n'a pas pu être préparé." on:retry={() => (stop(), start($screenSheet))} />
      {:else}
        <div class="join">
          <div class="qr">
            {#if qrPath && screen}
              <svg viewBox={`-2 -2 ${qrSize + 4} ${qrSize + 4}`} shape-rendering="crispEdges" role="img" aria-label="QR code du lien" in:swap>
                <path d={qrPath} fill="#0f0d13" />
              </svg>
            {/if}
          </div>
          <div class="ways">
            <button class="link" on:click={copy} disabled={!screen} aria-label="Copier le lien">
              <span class="url">{link.replace(/^https?:\/\//, "") || " "}</span>
              <Icon name="copy" size={16} />
            </button>
            <button class="ghost" on:click={share} disabled={!screen}><Icon name="share" size={16} /> Partager</button>
            {#if !screen?.online}
              <form class="code" on:submit|preventDefault={pair} transition:collapse>
                <label for="screen-code">Sur une télé : <b>{tv}</b></label>
                <span class="field">
                  <input id="screen-code" bind:value={code} maxlength="7" placeholder="Code affiché" autocomplete="off" autocapitalize="characters" spellcheck="false" />
                  <button class="ic" type="submit" disabled={code.replace(/[^a-z0-9]/gi, "").length !== 6 || busy} aria-label="Relier cet écran"><Icon name="check" size={18} /></button>
                </span>
                {#if scan}
                  <button class="ghost" type="button" disabled={busy} on:click={() => (scan === "live" ? (scanning = true) : photo.click())}>
                    <Icon name="scan" size={16} /> Scanner le code
                  </button>
                {/if}
                {#if scan === "photo"}
                  <input class="photo" bind:this={photo} type="file" accept="image/*" capture="environment" tabindex="-1" aria-hidden="true" on:change={snapped} />
                {/if}
              </form>
            {/if}
          </div>
        </div>

        <div class="opts" class:wait={!screen}>
          <span class="rl" id="screen-view">Affichage</span>
          <div class="seg" role="radiogroup" aria-labelledby="screen-view" style={`--n:${VIEWS.length};--i:${slide(VIEWS, screen?.view || "title")}`}>
            {#each VIEWS as v}
              <button role="radio" aria-checked={screen?.view === v.id} disabled={!screen} on:click={() => set({ view: v.id })}>{v.label}</button>
            {/each}
          </div>
          <span class="rl" id="screen-quality">Qualité</span>
          <div class="seg" role="radiogroup" aria-labelledby="screen-quality" style={`--n:${QUALITIES.length};--i:${slide(QUALITIES, screen?.quality || "OPUS_320")}`}>
            {#each QUALITIES as q}
              <button role="radio" aria-checked={screen?.quality === q.id} disabled={!screen} on:click={() => set({ quality: q.id })}>{q.label}</button>
            {/each}
          </div>
        </div>

        <footer>
          <button class="ghost" on:click={cut} disabled={!screen}>Arrêter</button>
          {#if driven}
            <button class="primary" on:click={() => (comeBack(), close())}><Icon name="logOut" size={17} /> Revenir ici</button>
          {:else if screen && !screen.track && mine}
            <button class="primary" on:click={() => take(true)} disabled={!screen.online}><Icon name="play" size={17} /> Y lancer ma file</button>
          {:else}
            <button class="primary" on:click={() => take(false)} disabled={!screen || !(screen.online || screen.track)}><Icon name="remote" size={17} /> Piloter</button>
          {/if}
        </footer>
      {/if}
    </div>
  </div>
{/if}
{#if open && scanning}
  <QrScan title="Scanner le code de l'écran" wrong={WRONG} read={scanned} onClose={() => (scanning = false)} />
{/if}

<style>
  .backdrop {
    position: fixed;
    inset: 0;
    z-index: 310;
    background: rgba(8, 6, 12, 0.62);
    display: grid;
    place-items: center;
    padding: 18px;
  }
  .sheet {
    width: min(540px, 100%);
    max-height: calc(100dvh - 36px);
    overflow-y: auto;
    background: var(--bg-elev);
    border: 1px solid var(--bg-hover);
    border-radius: 18px;
    box-shadow: 0 30px 80px rgba(0, 0, 0, 0.55);
    padding: 18px 20px 20px;
    display: flex;
    flex-direction: column;
    gap: 20px;
  }
  header {
    display: flex;
    align-items: center;
    gap: 4px;
    min-height: 48px;
    margin-right: -8px;
  }
  .head {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 3px;
  }
  h2 {
    margin: 0;
    font-size: 1.15rem;
    font-weight: 800;
    letter-spacing: -0.01em;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .state {
    display: inline-flex;
    align-items: center;
    gap: 7px;
    font-size: 0.84rem;
    color: var(--text-dim);
  }
  .dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
    background: currentColor;
    transition: background-color var(--dur-base) var(--ease-standard);
  }
  .state.ok .dot {
    background: var(--ac-mark);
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
  .join {
    display: grid;
    grid-template-columns: 188px minmax(0, 1fr);
    gap: 20px;
    align-items: stretch;
  }
  .qr {
    aspect-ratio: 1;
    border-radius: 14px;
    background: #fff;
    overflow: hidden;
    align-self: center;
  }
  .qr svg {
    display: block;
    width: 100%;
    height: 100%;
  }
  .ways {
    min-width: 0;
    display: flex;
    flex-direction: column;
    justify-content: center;
  }
  /* Margins, not a gap: the code's own goes with it as it folds away. */
  .ways > * + * {
    margin-top: 10px;
  }
  .link,
  .field {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    min-height: 44px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text);
  }
  .link {
    padding: 0 13px;
    justify-content: space-between;
    text-align: left;
  }
  .url {
    min-width: 0;
    font-size: 0.86rem;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .code {
    display: flex;
    flex-direction: column;
    gap: 7px;
    padding-top: 12px;
    border-top: 1px solid var(--bg-hover);
  }
  .code label {
    font-size: 0.82rem;
    color: var(--text-dim);
    overflow-wrap: anywhere;
  }
  .code b {
    font-weight: 650;
    color: var(--text);
  }
  input {
    flex: 1;
    min-width: 0;
    height: 44px;
    padding: 0 13px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
    color: var(--text);
    font: inherit;
  }
  .field input {
    height: 42px;
    padding: 0;
    border: 0;
    background: none;
    text-transform: uppercase;
    letter-spacing: 0.08em;
  }
  .field input::placeholder {
    text-transform: none;
    letter-spacing: 0;
    color: var(--text-dim);
  }
  .photo {
    display: none;
  }
  .field:focus-within,
  header input:focus {
    border-color: var(--ac-mark);
  }
  input:focus {
    outline: none;
  }
  .field .ic:not(:disabled) {
    color: var(--ac-text);
  }
  .opts {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr);
    gap: 10px 16px;
    align-items: center;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .opts.wait {
    opacity: 0.5;
  }
  .rl {
    font-size: 0.88rem;
    font-weight: 600;
    color: var(--text-dim);
  }
  .seg {
    position: relative;
    display: grid;
    grid-template-columns: repeat(var(--n), 1fr);
    padding: 3px;
    border-radius: 12px;
    background: var(--bg);
    border: 1px solid var(--bg-hover);
  }
  .seg::before {
    content: "";
    position: absolute;
    top: 3px;
    bottom: 3px;
    left: 3px;
    width: calc((100% - 6px) / var(--n));
    border-radius: 9px;
    background: var(--bg-hover);
    transform: translateX(calc(100% * var(--i)));
    transition: transform var(--dur-fast) var(--ease-standard);
  }
  .seg button {
    position: relative;
    min-height: 40px;
    padding: 0 4px;
    border-radius: 9px;
    font-size: 0.85rem;
    font-weight: 650;
    white-space: nowrap;
    color: var(--text-dim);
    transition: color var(--dur-fast) var(--ease-standard);
  }
  .seg [aria-checked="true"] {
    color: var(--text);
  }
  footer {
    display: flex;
    justify-content: space-between;
    gap: 10px;
  }
  .ghost,
  .primary {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    min-height: 44px;
    padding: 0 20px;
    border-radius: 999px;
    font-weight: 700;
    font-size: 0.92rem;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .ghost {
    color: var(--text);
    border: 1px solid var(--bg-hover);
  }
  .primary {
    background: var(--btn);
    color: var(--onbtn);
  }
  button:disabled {
    opacity: 0.45;
  }
  .seg button:disabled,
  .link:disabled {
    opacity: 1;
  }
  @media (hover: hover) {
    .ic:hover:not(:disabled) {
      color: var(--text);
      background: var(--bg-hover);
    }
    .ghost:hover:not(:disabled),
    .link:hover:not(:disabled) {
      background: var(--bg-hover);
    }
    .primary:hover:not(:disabled) {
      filter: brightness(1.08);
    }
  }
  @media (max-width: 359px) {
    .seg button {
      padding: 0;
      font-size: 0.74rem;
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
      max-height: 94dvh;
      padding: 14px 16px max(16px, env(safe-area-inset-bottom));
      gap: 16px;
    }
    .join {
      grid-template-columns: 1fr;
      gap: 14px;
    }
    .qr {
      width: min(52vw, 210px);
      justify-self: center;
    }
    .opts {
      grid-template-columns: 1fr;
      gap: 8px;
    }
    .opts .seg {
      margin-bottom: 6px;
    }
    footer .primary {
      flex: 1;
    }
  }
</style>
