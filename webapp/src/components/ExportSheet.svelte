<script>
  import { copyText } from "../lib/log.js";
  import { keepChoice, lastChoice } from "../lib/lastchoice.js";
  // Export a playlist / album / your favorites: as AUDIO (one ZIP, in a format
  // you pick — a USB stick, another player, a car radio), to one of your
  // accounts on another SERVICE (Spotify, YouTube Music, the server's Deezer),
  // or as a LIST file (CSV for TuneMyMusic/Soundiiz — the way to Apple Music —,
  // XSPF for desktop players). The ZIP is a normal browser download; the
  // service export is a job on the server, followed here.
  import { onDestroy } from "svelte";
  import { sheet, veil } from "../lib/motion.js";
  import { push } from "svelte-spa-router";
  import { api, failureCause } from "../lib/api.js";
  import { pollJob } from "../lib/jobpoll.js";
  import { startDownload, refusalText } from "../lib/download.js";
  import { exportSheet, closeExport, toasts } from "../lib/stores.js";
  import { services, loadServices, linkSpotify, jobSummary } from "../lib/services.js";
  import { online } from "../lib/net.js";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";
  import { modalFocus } from "../lib/modal.js";

  let formats = [];
  let fmt = null;
  let loading = true;
  let started = false;
  let loadedFor = null;

  // Remembered for the session: whoever exports to Spotify once does it again.
  let mode = "audio";
  let service = null;
  let listFmt = lastChoice("export.list", ["csv", "xspf", "txt"], "csv");
  let name = "";
  let isPublic = false;
  let job = null;
  let jobId = null;
  let poll = null;
  // Why the last read of the export's progress failed, while it is read again.
  let lost = "";
  let formatsError = null;
  let sending = false;
  let showMissing = false;

  // The public read-only link (playlists only): read on open, created and
  // revoked here. A revocation is dead on the very next public request.
  let link = null;
  let linkLoading = false;
  let linkBusy = false;
  let confirmRevoke = false;

  $: target = $exportSheet;
  $: if (target && loadedFor !== target) open(target);
  $: if (!target) started = false;
  $: listable = target && target.kind !== "podcast";
  // Publishing a read-only link is the OWNER's act (an editor gets 403): the
  // tab exists only for a playlist the caller can manage.
  $: linkable = target && target.kind === "playlist" && !!target.canManage;

  function open(t) {
    loadedFor = t;
    started = false;
    clearTimeout(closeTimer);
    name = t.title || "";
    link = null;
    linkLoading = false;
    linkBusy = false;
    confirmRevoke = false;
    if (!job || !job.running) resetJob();
    if (t.kind === "podcast") mode = "audio";
    if (t.kind !== "playlist" || !t.canManage) {
      if (mode === "link") mode = "audio";
    }
    loadFormats();
    if (t.kind !== "podcast") loadServices(true);
    if (t.kind === "playlist" && t.canManage) loadLink();
  }

  // -- the public link --

  const linkFailure = (e) => {
    if (e?.status === 404) return "Cette playlist ne t'est plus accessible.";
    if (e?.status === 403) return "Tu ne peux pas gérer le lien public de cette playlist.";
    return e?.message || "Lien public indisponible";
  };

  async function loadLink() {
    const t = target;
    if (!t || t.kind !== "playlist" || !t.canManage) return;
    linkLoading = true;
    try {
      const r = await api.playlistShare(t.id);
      if (target !== t) return; // never one playlist's public link under another's name
      link = r.link || null;
    } catch (e) {
      if (target !== t) return;
      link = null;
      toasts.push(linkFailure(e));
    }
    linkLoading = false;
  }

  function linkUrl() {
    if (!link) return "";
    return window.location.origin + link.url;
  }

  async function createLink() {
    const t = target;
    if (!t || linkBusy || !t.canManage) return;
    linkBusy = true;
    try {
      const r = await api.createPlaylistShare(t.id);
      if (target === t) link = r.link;
      toasts.push("Lien public créé");
    } catch (e) {
      toasts.push(linkFailure(e));
    }
    if (target === t) linkBusy = false;
  }

  async function copyLink() {
    if (await copyText(linkUrl())) toasts.push("Lien copié");
    else toasts.push("Copie impossible — sélectionne le lien", "error");
  }

  async function revokeLink() {
    const t = target;
    if (!t || linkBusy || !t.canManage) return;
    linkBusy = true;
    try {
      await api.revokePlaylistShare(t.id);
      if (target === t) {
        link = null;
        confirmRevoke = false;
      }
      toasts.push("Lien révoqué");
    } catch (e) {
      toasts.push(linkFailure(e));
    }
    if (target === t) linkBusy = false;
  }

  function linkExpiry(expires) {
    if (!expires) return "Sans expiration";
    try {
      const d = new Date(expires);
      return `Expire le ${d.toLocaleDateString("fr-FR", { day: "numeric", month: "long", year: "numeric" })}`;
    } catch {
      return "Expire bientôt";
    }
  }

  async function loadFormats() {
    loading = true;
    formatsError = null;
    try {
      const r = await api.exportFormats();
      formats = r.formats || [];
      // The person's last pick, while the server still offers it.
      const ids = formats.map((f) => f.id);
      if (!ids.includes(fmt)) fmt = lastChoice("export.audio", ids, r.default || ids[0]);
    } catch (e) {
      // A failure is not « no format on this server »: say why, offer a retry.
      formats = [];
      formatsError = e || { status: 0 };
    }
    loading = false;
  }

  // The browser's own download manager takes the transfer — the right tool for
  // something that can be several GB and take minutes; a fetch+Blob would hold
  // the whole archive in memory first. It is started in a hidden frame
  // (lib/download.js), never by navigating the app: a refusal (one export at a
  // time, 429; no ffmpeg, 503; a 401) used to REPLACE the app — and stop the
  // music — with the server's JSON. Now it is a toast with its cause.
  const refused = (what) => (e) =>
    toasts.push(`${what} : ${refusalText(e) || failureCause(e) || "refusé par le serveur"}`, "error");

  let closeTimer = null;
  function start() {
    if (!fmt || !target) return;
    started = true;
    startDownload(api.exportUrl(target.kind, target.id, fmt), { onRefused: refused("Export impossible") });
    toasts.push("Export lancé — voir les téléchargements du navigateur");
    clearTimeout(closeTimer);
    closeTimer = setTimeout(closeExport, 1200);
  }

  function downloadList() {
    if (!target) return;
    startDownload(api.listFileUrl(target.kind, target.id, listFmt), { onRefused: refused("Liste impossible") });
  }

  // -- to a service --

  $: svcList = ($services?.services || []).filter((s) => s.id !== "apple");
  $: usable = svcList.filter((s) => s.linked);
  $: if (usable.length && !usable.some((s) => s.id === service))
    service = lastChoice("export.service", usable.map((s) => s.id), usable[0].id);
  $: chosen = svcList.find((s) => s.id === service);

  function resetJob() {
    poll?.stop();
    poll = null;
    lost = "";
    job = null;
    jobId = null;
    showMissing = false;
  }

  async function send() {
    if (!chosen || !target || sending) return;
    sending = true;
    resetJob();
    try {
      const r = await api.exportToService(chosen.id, target.kind, target.id, name.trim(), isPublic);
      jobId = r.job;
      job = { running: true, stage: "match", total: 0, done: 0, matched: 0 };
      follow();
    } catch (e) {
      toasts.push(e?.message || "Export impossible");
      if (e?.status === 409) loadServices(true);
    }
    sending = false;
  }

  // The export runs on the server; this follows it. A read that fails is read
  // again with a doubling delay (lib/jobpoll.js), never every 800 ms into a dead
  // link; a 404 is a verdict — the server forgot the job (it restarted) — so the
  // sheet ends on that cause and « Autre export » leads back to « Exporter »
  // (audit webcomp02-O: before, 150 requests in two minutes and a frozen bar).
  function follow() {
    if (!jobId) return;
    poll?.stop();
    const id = jobId;
    poll = pollJob({
      read: () => api.serviceExportJob(id),
      every: 800,
      onData(next) {
        job = next;
        lost = "";
        if (next?.running) return true;
        if (next?.relink) loadServices(true);
        return false;
      },
      onError(e) {
        if (e?.status === 404 || e?.status === 401 || e?.status === 403) {
          lost = "";
          job = {
            ...(job || {}),
            running: false,
            error:
              e.status === 404
                ? "Le suivi de cet export est perdu : le serveur a redémarré pendant l'export. Relance-le."
                : `Le suivi de cet export a été refusé : ${failureCause(e)}.`,
          };
          return false;
        }
        lost = failureCause(e) || "le serveur ne répond pas";
        return true;
      },
    });
    poll.now();
  }

  onDestroy(() => {
    poll?.stop();
    clearTimeout(closeTimer);
  });

  function copyMissing() {
    const text = (job?.missing || []).map((m) => [m.artist, m.title].filter(Boolean).join(" - ")).join("\n");
    copyText(text).then((ok) =>
      ok ? toasts.push("Liste copiée") : toasts.push("Copie impossible", "error"),
    );
  }

  function toSettings() {
    closeExport();
    push("/settings/account");
  }

  async function connectSpotify() {
    try {
      await linkSpotify();
    } catch (e) {
      toasts.push(e?.message || "Spotify indisponible");
    }
  }

  function onKey(e) {
    if (e.key === "Escape") closeExport();
  }

  $: label =
    target?.kind === "album"
      ? "cet album"
      : target?.kind === "favorites"
        ? "tes favoris"
        : target?.kind === "podcast"
          ? "ce podcast"
          : "cette playlist";
  $: pct = job && job.total ? Math.round((100 * job.done) / job.total) : 0;
  $: listFormats = $services?.formats || [
    { id: "csv", label: "CSV (TuneMyMusic, Soundiiz…)", ext: "csv" },
    { id: "xspf", label: "XSPF (VLC, lecteurs)", ext: "xspf" },
    { id: "txt", label: "Texte « Artiste - Titre »", ext: "txt" },
  ];
</script>

<svelte:window on:keydown={onKey} />

{#if target}
  <!-- svelte-ignore a11y-click-events-have-key-events a11y-no-static-element-interactions -->
  <div class="overlay" transition:veil={{ for: "sheet" }} on:click|self={closeExport}>
    <div
      class="sheet"
      role="dialog"
      aria-modal="true"
      aria-label="Exporter"
      tabindex="-1"
      transition:sheet
      use:modalFocus
    >
      <header>
        <div class="ttl">
          <h2>Exporter</h2>
          <p class="muted">{label[0].toUpperCase() + label.slice(1)}{target.title ? ` — « ${target.title} »` : ""}</p>
        </div>
        <button class="close" on:click={closeExport} aria-label="Fermer"><Icon name="close" size={20} /></button>
      </header>

      {#if listable}
        <div class="seg" role="tablist">
          <button role="tab" aria-selected={mode === "service"} class:sel={mode === "service"} on:click={() => (mode = "service")}>Service</button>
          <button role="tab" aria-selected={mode === "audio"} class:sel={mode === "audio"} on:click={() => (mode = "audio")}>Audio</button>
          <button role="tab" aria-selected={mode === "list"} class:sel={mode === "list"} on:click={() => (mode = "list")}>Liste</button>
          {#if linkable}
            <button role="tab" aria-selected={mode === "link"} class:sel={mode === "link"} on:click={() => (mode = "link")}>Lien</button>
          {/if}
        </div>
      {/if}

      <div class="body">
      {#if mode === "audio" || !listable}
        {#if loading}
          <p class="muted pad">Chargement des formats…</p>
        {:else if formatsError}
          <div class="pad">
            <LoadFailed inline error={formatsError} notFound="Les formats d'export n'ont pas pu être chargés." on:retry={loadFormats} />
          </div>
        {:else if !formats.length}
          <p class="muted pad">Aucun format d'export disponible sur ce serveur.</p>
        {:else}
          <div class="fmts">
            {#each formats as f (f.id)}
              <button class="fmt" class:sel={fmt === f.id} aria-pressed={fmt === f.id} on:click={() => (fmt = keepChoice("export.audio", f.id))}>
                <span class="fname">{f.label}</span>
                <span class="fext muted">.{f.ext}</span>
                {#if fmt === f.id}<span class="tick"><Icon name="check" size={15} /></span>{/if}
              </button>
            {/each}
          </div>
        {/if}
      {:else if mode === "list"}
        <div class="fmts">
          {#each listFormats as f (f.id)}
            <button class="fmt" class:sel={listFmt === f.id} aria-pressed={listFmt === f.id} on:click={() => (listFmt = keepChoice("export.list", f.id))}>
              <span class="fname">{f.label}</span>
              <span class="fext muted">.{f.ext}</span>
              {#if listFmt === f.id}<span class="tick"><Icon name="check" size={15} /></span>{/if}
            </button>
          {/each}
        </div>
      {:else if mode === "link"}
        <p class="muted note">
          <Icon name="link" size={14} />
          Lecture seule, sans compte.
        </p>
        {#if linkLoading}
          <p class="muted pad">Chargement…</p>
        {:else if link}
          <div class="share">
            <label class="field">
              <span class="muted">Lien public</span>
              <div class="copyrow">
                <input
                  type="text"
                  readonly
                  value={linkUrl()}
                  aria-label="Lien public"
                  on:focus={(e) => e.target.select()}
                />
                <button class="mini" on:click={copyLink}>
                  <Icon name="copy" size={15} /> Copier
                </button>
              </div>
            </label>
            <p class="expiry muted">{linkExpiry(link.expires)}</p>
            {#if confirmRevoke}
              <div class="revoke-row">
                <button class="ghost" on:click={() => (confirmRevoke = false)} disabled={linkBusy}>Annuler</button>
                <button class="mini danger" on:click={revokeLink} disabled={linkBusy}>
                  Confirmer la révocation
                </button>
              </div>
            {:else}
              <button class="linkish" on:click={() => (confirmRevoke = true)}>
                <Icon name="trash" size={15} /> Révoquer le lien
              </button>
            {/if}
          </div>
        {:else}
          <div class="share">
            <button class="pill create" on:click={createLink} disabled={linkBusy || !$online}>
              <Icon name="link" size={17} /> Créer un lien public
            </button>
          </div>
        {/if}
      {:else}
        {#if !$services}
          <p class="muted pad">Chargement des services…</p>
        {:else if job}
          <div class="job">
            <div class="jhead">
              <span class="jname">{chosen?.name || ""}</span>
              {#if job.running}
                <span class="muted">{job.stage === "create" ? "Création de la playlist…" : `Recherche ${job.done} / ${job.total}`}</span>
              {/if}
            </div>
            {#if job.running}
              <div class="bar" role="progressbar" aria-valuenow={pct} aria-valuemin="0" aria-valuemax="100"><span style="transform:scaleX({(job.stage === "create" ? 100 : pct) / 100})"></span></div>
              <p class="muted small">{job.matched} trouvé{job.matched > 1 ? "s" : ""}.</p>
              {#if lost}
                <p class="result err" role="status">
                  <Icon name="alert" size={16} />
                  <span>Suivi interrompu : {lost}. Nouvel essai automatique.</span>
                </p>
              {/if}
            {:else}
              <p class:err={job.error} class="result">
                <Icon name={job.error ? "alert" : "check"} size={16} />
                <span>{jobSummary(job)}</span>
              </p>
              {#if job.url}
                <a class="pill open" href={job.url} target="_blank" rel="noopener noreferrer"><Icon name="open" size={16} /> Ouvrir sur {chosen?.name}</a>
              {/if}
              {#if job.missing_count}
                <button class="linkish" on:click={() => (showMissing = !showMissing)}>
                  <Icon name={showMissing ? "chevronUp" : "chevronDown"} size={15} />
                  {showMissing ? "Masquer" : "Voir"} les titres introuvables
                </button>
                {#if showMissing}
                  <ul class="missing">
                    {#each job.missing as m, i (i)}
                      <li><span class="mt">{m.title}</span><span class="muted ma">{m.artist}</span></li>
                    {/each}
                    {#if job.missing_count > job.missing.length}
                      <li class="muted">… et {job.missing_count - job.missing.length} autres</li>
                    {/if}
                  </ul>
                  <button class="linkish" on:click={copyMissing}><Icon name="copy" size={15} /> Copier la liste</button>
                {/if}
              {/if}
            {/if}
          </div>
        {:else}
          <div class="svcs" role="radiogroup" aria-label="Service">
            {#each svcList as s (s.id)}
              {#if s.linked}
                <button class="fmt" role="radio" aria-checked={service === s.id} class:sel={service === s.id} on:click={() => (service = keepChoice("export.service", s.id))}>
                  <Icon name={s.id === "youtube" ? "youtube" : "music"} size={17} />
                  <span class="fname">{s.name}</span>
                  <span class="fext muted acc">{s.id === "deezer" ? "compte du serveur" : s.account || ""}</span>
                  {#if service === s.id}<span class="tick"><Icon name="check" size={15} /></span>{/if}
                </button>
              {:else}
                <div class="fmt off">
                  <Icon name={s.id === "youtube" ? "youtube" : "music"} size={17} />
                  <span class="fname">{s.name}</span>
                  {#if s.id === "spotify" && s.ready}
                    <button class="mini" on:click={connectSpotify}>Relier</button>
                  {:else if s.id === "youtube" && s.ready}
                    <button class="mini" on:click={toSettings}>Relier…</button>
                  {:else}
                    <span class="fext muted acc">{s.id === "spotify" ? "pas configuré" : "indisponible"}</span>
                  {/if}
                </div>
              {/if}
            {/each}
            <button class="fmt off as-link" on:click={() => (mode = "list")}>
              <Icon name="music" size={17} />
              <span class="fname">Apple Music, Tidal…</span>
              <span class="fext muted acc">par fichier CSV</span>
            </button>
          </div>
          {#if usable.length}
            <label class="field">
              <span class="muted">Nom de la playlist</span>
              <input type="text" bind:value={name} maxlength="100" placeholder={target.title || "Playlist"} />
            </label>
            <label class="check">
              <input type="checkbox" bind:checked={isPublic} />
              <span>Playlist publique</span>
            </label>
          {/if}
        {/if}
      {/if}
      </div>

      <footer>
        {#if mode === "service" && listable}
          {#if job && !job.running}
            <button class="ghost" on:click={resetJob}>Autre export</button>
            <button class="pill" on:click={closeExport}>Terminé</button>
          {:else}
            <button class="ghost" on:click={closeExport}>{job?.running ? "Fermer" : "Annuler"}</button>
            <button class="pill" on:click={send} disabled={!chosen || !chosen.linked || sending || job?.running || !$online}>
              <Icon name="upload" size={17} />
              Exporter{#if chosen}<span class="to">&nbsp;vers {chosen.name}</span>{/if}
            </button>
          {/if}
        {:else if mode === "list" && listable}
          <button class="ghost" on:click={closeExport}>Annuler</button>
          <button class="pill" on:click={downloadList} disabled={!$online}>
            <Icon name="download" size={17} />
            Télécharger la liste
          </button>
        {:else if mode === "link"}
          <button class="pill" on:click={closeExport}>Fermer</button>
        {:else}
          <button class="ghost" on:click={closeExport}>Annuler</button>
          <button class="pill" on:click={start} disabled={!fmt || loading || started || !$online}>
            <Icon name="download" size={17} />
            {started ? "Démarré…" : "Télécharger le ZIP"}
          </button>
        {/if}
      </footer>
    </div>
  </div>
{/if}

<style>
  .overlay {
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.6);
    display: grid;
    place-items: center;
    z-index: 300;
    padding: 20px;
  }
  .sheet {
    background: var(--bg-elev);
    border-radius: 16px;
    width: min(460px, 100%);
    max-height: 86vh;
    display: flex;
    flex-direction: column;
    overflow: hidden;
    box-shadow: 0 30px 80px rgba(0, 0, 0, 0.55);
  }
  header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
    padding: 18px 20px 12px;
  }
  .ttl h2 {
    margin: 0;
    font-size: 1.15rem;
  }
  .ttl p {
    margin: 4px 0 0;
    font-size: 0.85rem;
  }
  .close {
    flex: none;
    color: var(--text-dim);
  }
  .close:hover {
    color: var(--text);
  }
  .pad {
    padding: 8px 20px 20px;
  }
  .fmts {
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 4px 14px;
    overflow-y: auto;
  }
  .fmt {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    text-align: left;
    padding: 12px 14px;
    border-radius: 10px;
    border: 1px solid transparent;
    background: var(--bg);
    color: var(--text);
  }
  .fmt:hover {
    background: var(--bg-hover);
  }
  .fmt.sel {
    border-color: var(--accent);
    background: var(--bg-hover);
  }
  .fname {
    font-weight: 600;
  }
  .fext {
    font-size: 0.8rem;
    font-variant-numeric: tabular-nums;
  }
  .tick {
    margin-left: auto;
    color: var(--accent);
    display: flex;
  }
  .note {
    display: flex;
    align-items: flex-start;
    gap: 8px;
    font-size: 0.78rem;
    line-height: 1.45;
    margin: 14px 20px 0;
  }
  .note :global(svg) {
    flex: none;
    margin-top: 2px;
  }
  footer {
    display: flex;
    justify-content: flex-end;
    align-items: center;
    gap: 10px;
    padding: 16px 20px;
    margin-top: 6px;
    border-top: 1px solid var(--bg-hover);
  }
  .ghost {
    color: var(--text-dim);
    padding: 8px 12px;
  }
  .ghost:hover {
    color: var(--text);
  }
  .pill {
    gap: 8px;
  }
  .pill:disabled {
    opacity: 0.5;
    cursor: default;
    transform: none;
  }
  .seg {
    display: flex;
    gap: 4px;
    margin: 0 16px 10px;
    padding: 4px;
    background: var(--bg);
    border-radius: 12px;
  }
  .seg button {
    flex: 1 1 0;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    padding: 9px 4px;
    border-radius: 9px;
    font-weight: 600;
    font-size: 0.85rem;
    color: var(--text-dim);
    white-space: nowrap;
    /* I3: this tablist marks its active tab by a surface, not by a moving
       indicator, so the colour walk IS the tab motion (M6: --dur-instant). */
    transition:
      background-color var(--dur-instant) var(--ease-standard),
      color var(--dur-instant) var(--ease-standard);
  }
  .seg button.sel {
    background: var(--bg-hover);
    color: var(--text);
  }
  footer .pill {
    white-space: nowrap;
  }
  /* A phone's footer holds "Annuler" and one button: the service is already
     ticked right above it, so the button says only what it does. */
  @media (max-width: 440px) {
    .to {
      display: none;
    }
  }
  .body {
    overflow-y: auto;
    min-height: 0;
  }
  .svcs {
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 4px 14px;
  }
  .fmt.off {
    color: var(--text-dim);
    cursor: default;
  }
  .fmt.as-link {
    cursor: pointer;
  }
  .acc {
    margin-left: auto;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    min-width: 0;
  }
  .fmt .acc + .tick {
    margin-left: 8px;
  }
  .mini {
    margin-left: auto;
    padding: 6px 14px;
    border-radius: 999px;
    border: 1px solid var(--bg-hover);
    font-weight: 600;
    font-size: 0.8rem;
    color: var(--text);
  }
  .mini:hover {
    border-color: var(--text-dim);
  }
  .field {
    display: flex;
    flex-direction: column;
    gap: 6px;
    margin: 14px 20px 0;
    font-size: 0.8rem;
  }
  .field input {
    background: var(--bg);
    color: var(--text);
    border: 1px solid var(--bg-hover);
    border-radius: 10px;
    padding: 10px 12px;
    font-size: 0.95rem;
  }
  .field input:focus {
    outline: none;
    border-color: var(--accent);
  }
  .check {
    display: flex;
    align-items: center;
    gap: 10px;
    margin: 12px 20px 0;
    font-size: 0.9rem;
    min-height: 32px;
  }
  .job {
    padding: 4px 20px 0;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .jhead {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    gap: 10px;
    font-size: 0.9rem;
  }
  .jname {
    font-weight: 700;
  }
  .bar {
    height: 6px;
    border-radius: 3px;
    background: var(--bg-hover);
    overflow: hidden;
  }
  .bar span {
    display: block;
    height: 100%;
    background: linear-gradient(90deg, var(--accent), var(--accent-2));
    /* I8 (M1): a job's progress is a `scaleX`, never a `width` walk — one
       paint per step instead of a layout. --dur-base linear, and eco's guard
       leaves it static. */
    width: 100%;
    transform-origin: left center;
    transition: transform var(--dur-base) linear;
  }
  .small {
    font-size: 0.78rem;
    margin: 0;
  }
  .result {
    display: flex;
    gap: 8px;
    align-items: flex-start;
    margin: 0;
    font-weight: 600;
    line-height: 1.4;
  }
  .result :global(svg) {
    flex: none;
    margin-top: 2px;
    color: var(--accent);
  }
  .result.err :global(svg) {
    color: var(--danger);
  }
  .open {
    align-self: flex-start;
    text-decoration: none;
  }
  .linkish {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    align-self: flex-start;
    color: var(--text-dim);
    font-size: 0.85rem;
    font-weight: 600;
    padding: 4px 0;
  }
  .linkish:hover {
    color: var(--text);
  }
  .missing {
    list-style: none;
    margin: 0;
    padding: 8px 12px;
    background: var(--bg);
    border-radius: 10px;
    max-height: 220px;
    overflow-y: auto;
    font-size: 0.85rem;
  }
  .missing li {
    display: flex;
    flex-direction: column;
    padding: 5px 0;
  }
  .missing li + li {
    border-top: 1px solid var(--bg-hover);
  }
  .mt {
    font-weight: 600;
  }
  .ma {
    font-size: 0.78rem;
  }
  /* -- the public link tab -- */
  .share {
    padding: 4px 20px 8px;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .copyrow {
    display: flex;
    align-items: stretch;
    gap: 8px;
    width: 100%;
  }
  .copyrow input {
    flex: 1;
    min-width: 0;
    background: var(--bg);
    color: var(--text);
    border: 1px solid var(--bg-hover);
    border-radius: 10px;
    padding: 10px 12px;
    font-size: 0.85rem;
    font-family: var(--font-mono);
    text-overflow: ellipsis;
  }
  .copyrow input:focus {
    outline: none;
    border-color: var(--accent);
  }
  .copyrow .mini {
    flex: none;
    display: inline-flex;
    align-items: center;
    gap: 6px;
    margin: 0;
    border-radius: 10px;
    padding: 0 16px;
    min-height: 42px;
  }
  .expiry {
    margin: 6px 0 0;
    font-size: 0.8rem;
  }
  .pill.create {
    align-self: flex-start;
    margin-top: 6px;
  }
  .revoke-row {
    display: flex;
    align-items: center;
    gap: 10px;
    margin-top: 10px;
  }
  .mini.danger {
    display: inline-flex;
    align-items: center;
    border-color: #b3402f;
    color: #ff8a76;
  }
  @media (pointer: coarse) {
    .copyrow .mini,
    .mini.danger,
    .revoke-row .ghost {
      min-height: 44px;
    }
  }
  /* A phone's sheet stands on the bottom edge, like every other one. */
  @media (max-width: 640px) {
    .overlay {
      place-items: end center;
      padding: 0;
    }
    .sheet {
      width: 100%;
      max-height: 92dvh;
      padding-bottom: env(safe-area-inset-bottom, 0px);
      border-radius: 24px 24px 0 0;
      border-bottom: none;
    }
  }
</style>
