<script>
  import { onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { submitField } from "../lib/fieldkeys.js";
  import { user } from "../lib/stores.js";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";
  // The option cards replace the skeleton with a fade (I1), each error line
  // arrives with one (I7), and the export bar grows by transform (I8).
  import { fadeIn } from "../lib/motion.js";
  import {
    accountSummary,
    dropStore,
    importFailure,
    importNote,
    importProgress,
    isImportRunning,
    linkFailure,
    readStore,
    saveFailure,
    unmatchedCount,
    unmatchedItems,
    writeStore,
  } from "../lib/onboarding.js";

  export let options = null;
  export let onActivity = null;

  const POLL_MS = 1500;
  const POLL_MAX = 5 * 60 * 1000;
  // A linked account's import can outlast the first five minutes (an 8 000
  // track library): after them its progress is read every 15 s instead of
  // never, so the card still ends on the result or its cause. A failed read
  // doubles the wait (up to a minute): a dead link is asked again, never
  // stormed. Nothing at all is asked while the page is hidden.
  const ACCOUNT_LATE_MS = 15000;
  const ACCOUNT_BACKOFF_MAX = 60000;
  // Consecutive failed reads before the card says the follow-up is stalled
  // (one lost poll on a weak link is not a verdict).
  const ACCOUNT_TROUBLE_AFTER = 3;

  let opts = options || null;
  let seen = options;
  let open = "";
  let arl = "";
  let headers = "";
  let url = "";
  let busy = "";
  let error = null;
  let notice = "";
  let skipped = [];
  let job = null;
  let lastUrl = "";
  let pollTimer = null;
  let accountTimer = null;
  let accountStart = 0;
  let pollStart = 0;
  let capped = false;
  let loadError = null;
  let accountWatching = false;
  let accountFails = 0;
  let accountTrouble = null;

  $: if (options !== seen) {
    seen = options;
    if (options) opts = options;
  }

  $: dz = opts ? opts.deezer || null : null;
  // A source this server does not have is not a card saying so.
  $: offersDeezer = !dz || dz.available || !!dz.account;
  $: offersYoutube = !yt || yt.available || !!yt.account;
  $: yt = opts ? opts.youtube || null : null;
  $: imports = opts && Array.isArray(opts.imports) ? opts.imports : [];
  $: playlistAvailable = imports.some((entry) => entry && entry.available);
  $: dzState = dz ? (!dz.available ? { text: "Indisponible sur ce serveur.", tone: "error" } : accountSummary(dz.account)) : null;
  $: ytState = yt
    ? !yt.available
      ? {
          text:
            yt.reason === "absent"
              ? "YouTube Music n'est pas installé sur ce serveur."
              : "YouTube Music est désactivé sur ce serveur.",
          tone: "error",
        }
      : yt.denied
        ? { text: "Ton compte n'a pas accès à ce service.", tone: "error" }
        : accountSummary(yt.account)
    : null;
  $: progress = importProgress(job);
  $: missed = unmatchedCount(job);
  $: missedList = unmatchedItems(job);
  $: note = importNote(job);
  $: runningAccount = !!((dz && dz.account && dz.account.running) || (yt && yt.account && yt.account.running));
  $: importInFlight = runningAccount || isImportRunning(job);
  $: if (runningAccount) watchAccounts();
  $: if (!runningAccount) endAccountWatch();
  $: if (onActivity) onActivity(importInFlight);

  // False once the step is left. A read in flight at that moment re-armed its
  // timer when it landed, and `runningAccount`, no longer recomputed in a
  // destroyed component, stayed true: the poll went on for ever.
  let alive = true;

  onMount(() => {
    const account = accountName();
    const saved = readStore("import", { maxAge: 3 * 60 * 60 * 1000 });
    const savedSkips = readStore("skipped", { maxAge: null });
    skipped = savedSkips && savedSkips.account === account && Array.isArray(savedSkips.ids) ? savedSkips.ids : [];
    if (!richOptions(opts)) loadOptions({ retries: 1 });
    if (saved && saved.account === account && saved.id) {
      job = { id: saved.id, state: "reading" };
      lastUrl = saved.url || "";
      startPolling();
    } else if (opts && opts.job && opts.job.id) {
      job = { ...opts.job };
      startPolling();
    }
    watchAccounts();
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      alive = false;
      document.removeEventListener("visibilitychange", onVisibility);
      stopPolling();
      stopAccountPoll();
    };
  });

  function richOptions(value) {
    if (!value || !Array.isArray(value.imports)) return false;
    const deezer = value.deezer || {};
    return (
      "can_link" in deezer &&
      value.imports.every((entry) => entry && "available" in entry)
    );
  }

  // `quiet`: a progress read while the cards are on screen. Its failure is
  // counted, never put in place of the cards (they would vanish and come back
  // under the finger on every lost poll). `retries`: the first load asks once
  // more before it shows a failure — but not for an answer that will not
  // change (session, access, a server without the route).
  async function loadOptions({ quiet = false, retries = 0 } = {}) {
    if (!quiet) loadError = null;
    for (let attempt = 0; ; attempt++) {
      try {
        opts = await api.onboardingAccountOptions();
        loadError = null;
        accountFails = 0;
        accountTrouble = null;
        return true;
      } catch (e) {
        if (quiet && opts) {
          accountFails += 1;
          if (accountFails >= ACCOUNT_TROUBLE_AFTER) accountTrouble = e;
          return false;
        }
        const final = e && (e.status === 401 || e.status === 403 || e.status === 404);
        if (attempt < retries && !final) {
          await new Promise((resolve) => setTimeout(resolve, POLL_MS));
          if (!alive) return false;
          continue;
        }
        loadError = e;
        return false;
      }
    }
  }

  function accountName() {
    return ($user && $user.name) || "";
  }

  function memo(key, value) {
    if (value) writeStore(key, value);
    else dropStore(key);
  }

  function persistSkips() {
    memo("skipped", { account: accountName(), ids: skipped });
  }

  function skip(id) {
    if (skipped.includes(id)) return;
    skipped = [...skipped, id];
    persistSkips();
  }

  function unskip(id) {
    skipped = skipped.filter((value) => value !== id);
    persistSkips();
  }

  async function link(provider) {
    if (busy) return;
    const payload = { provider };
    if (provider === "deezer") {
      const secret = arl.trim();
      if (!secret) {
        error = { provider, message: "Colle ton ARL Deezer." };
        return;
      }
      payload.arl = secret;
    } else {
      const raw = headers.trim();
      if (!raw) {
        error = { provider, message: "Colle les en-têtes d'une session YouTube Music." };
        return;
      }
      payload.headers = raw;
    }
    busy = provider;
    error = null;
    notice = "";
    try {
      const result = await api.onboardingAccountLink(payload);
      if (result && result.options) opts = result.options;
      arl = "";
      headers = "";
      open = "";
      notice =
        provider === "deezer"
          ? "Compte Deezer relié. L'import de tes favoris a démarré sur le serveur."
          : "Compte YouTube Music relié. L'import de tes favoris a démarré sur le serveur.";
      watchAccounts(true);
    } catch (e) {
      error = { provider, message: linkFailure(e) };
    } finally {
      busy = "";
    }
  }

  async function startImport() {
    if (busy) return;
    const linkUrl = url.trim();
    if (!linkUrl) {
      error = { provider: "playlist", message: "Colle le lien d'une playlist." };
      return;
    }
    busy = "playlist";
    error = null;
    notice = "";
    try {
      const result = await api.onboardingAccountImport({ url: linkUrl });
      if (result && result.options) opts = result.options;
      job = result && result.job ? result.job : { id: result.id, state: "reading" };
      lastUrl = linkUrl;
      memo("import", { account: accountName(), id: job.id, url: linkUrl });
      url = "";
      open = "";
      startPolling();
    } catch (e) {
      error = { provider: "playlist", message: importFailure(e) };
    } finally {
      busy = "";
    }
  }

  async function save() {
    if (busy || !job) return;
    busy = "save";
    error = null;
    try {
      await api.importSave(job.id, job.name || "", null);
      startPolling(0);
    } catch (e) {
      error = { provider: "playlist", message: saveFailure(e) };
    } finally {
      busy = "";
    }
  }

  function retryImport() {
    if (!lastUrl) {
      job = null;
      memo("import", null);
      open = "playlist";
      return;
    }
    job = null;
    memo("import", null);
    url = lastUrl;
    open = "playlist";
  }

  function stopPolling() {
    if (pollTimer) clearTimeout(pollTimer);
    pollTimer = null;
  }

  function stopAccountPoll() {
    if (accountTimer) clearTimeout(accountTimer);
    accountTimer = null;
  }

  function pageHidden() {
    return typeof document !== "undefined" && document.visibilityState === "hidden";
  }

  // 1.5 s for the first five minutes of a watch, 15 s after; each failed read
  // in a row doubles it, up to a minute.
  function accountDelay() {
    const base = Date.now() - accountStart > POLL_MAX ? ACCOUNT_LATE_MS : POLL_MS;
    return accountFails ? Math.min(ACCOUNT_BACKOFF_MAX, base * 2 ** accountFails) : base;
  }

  function watchAccounts(restart = false) {
    if (!runningAccount) {
      endAccountWatch();
      return;
    }
    // The clock of the fast phase starts when a watch starts (or restarts),
    // not at every poll — it used to be reset by each poll, so the cap below
    // never applied.
    if (!alive) return;
    if (restart || !accountWatching) {
      accountWatching = true;
      accountStart = Date.now();
    }
    if (accountTimer || pageHidden()) return; // a hidden page is resumed by onVisibility
    accountTimer = setTimeout(pollAccounts, accountDelay());
  }

  function endAccountWatch() {
    stopAccountPoll();
    accountWatching = false;
    accountFails = 0;
    accountTrouble = null;
  }

  async function pollAccounts() {
    accountTimer = null;
    if (pageHidden()) return;
    await loadOptions({ quiet: true });
    watchAccounts();
  }

  function startPolling(delay = POLL_MS) {
    stopPolling();
    pollStart = Date.now();
    capped = false;
    schedule(delay);
  }

  function schedule(delay) {
    if (pollTimer) clearTimeout(pollTimer);
    if (!alive) return;
    if (typeof document !== "undefined" && document.visibilityState === "hidden") {
      pollTimer = null;
      return;
    }
    pollTimer = setTimeout(pollOnce, delay);
  }

  async function pollOnce() {
    pollTimer = null;
    if (!job || !job.id) return;
    if (Date.now() - pollStart > POLL_MAX) {
      capped = true;
      return;
    }
    try {
      const next = await api.importStatus(job.id);
      if (next && next.id) job = next;
      if (isImportRunning(job)) {
        schedule(POLL_MS);
        return;
      }
      memo("import", job.state === "saved" ? null : { account: accountName(), id: job.id, url: lastUrl });
    } catch (e) {
      if (e && e.status === 404) {
        job = { ...job, state: "error", error: "L'analyse a expiré : relance-la." };
        memo("import", null);
        return;
      }
      schedule(POLL_MS * 2);
    }
  }

  function refresh() {
    startPolling(0);
  }

  function onVisibility() {
    if (document.visibilityState === "hidden") {
      stopPolling();
      stopAccountPoll();
      return;
    }
    if (job && isImportRunning(job) && !capped) schedule(0);
    // Back in front: read the account at once and follow it closely again.
    // Without this the account's poll, dropped while hidden, never came back
    // and the card stayed on « Import en cours » for good.
    if (runningAccount && !accountTimer) {
      accountStart = Date.now();
      accountTimer = setTimeout(pollAccounts, 0);
    }
  }

  function failureFor(id) {
    return error && error.provider === id ? error.message : "";
  }
</script>

<div class="account">
  <header class="intro">
    <h1>Relie ce que tu écoutes ailleurs</h1>
  </header>

  {#if notice}
    <p class="notice" role="status" in:fadeIn>
      <Icon name="check" size={16} /><span>{notice}</span>
    </p>
  {/if}

  {#if loadError}
    <div class="failed" in:fadeIn>
      <LoadFailed
        error={loadError}
        notFound="Impossible de lire les options de compte"
        on:retry={() => loadOptions()}
      />
    </div>
  {:else if !opts}
    <div class="cards" aria-busy="true">
      {#each [1, 2, 3] as _}
        <div class="card wait">
          <span class="sk sq"></span>
          <span class="sk l"></span>
          <span class="sk l short"></span>
          <span class="sk button"></span>
        </div>
      {/each}
    </div>
  {:else}
    {#if importInFlight}
      <p class="queued">
        <Icon name="refresh" size={14} />
        <span>Un import est déjà en cours.</span>
      </p>
    {/if}
    {#if accountTrouble && runningAccount}
      <p class="err" role="alert" in:fadeIn>
        <Icon name="alert" size={14} /><span>Suivi de l'import interrompu : {failureCause(accountTrouble)}.</span>
      </p>
    {/if}
    <div class="cards" class:solo={!offersDeezer || !offersYoutube} in:fadeIn>
      {#if offersDeezer}
      <article class="card" class:done={skipped.includes("deezer")}>
        {#if skipped.includes("deezer")}
          <div class="skipped">
            <span class="who"><Icon name="music" size={16} /> Deezer — Ignoré</span>
            <button class="link" type="button" on:click={() => unskip("deezer")}>
              Relier quand même
            </button>
          </div>
        {:else}
          <div class="head">
            <span class="glyph"><Icon name="music" size={20} /></span>
            <div class="titles">
              <h2>Deezer</h2>
            </div>
          </div>
          {#if dzState}
            <p class="state" class:ok={dzState.tone === "ok"} class:err={dzState.tone === "error"}>
              {#if dzState.tone === "ok"}<Icon name="check" size={14} />
              {:else if dzState.tone === "error"}<Icon name="alert" size={14} />
              {:else if dzState.tone === "busy"}<Icon name="refresh" size={14} />{/if}
              <span>{dzState.text}</span>
            </p>
          {/if}
          {#if dz && dz.account && dz.available}
            {#if dz.account.running && dz.account.running.running}
              <p class="hint">Import en cours sur le serveur.</p>
            {/if}
          {:else if dz && open !== "deezer" && dz.can_link}
            <button
              class="primary"
              type="button"
              disabled={importInFlight}
              on:click={() => (open = "deezer")}
            >
              Relier mon compte
            </button>
          {:else if dz && dz.can_link}
            <label for="ob-arl">ARL Deezer</label>
            <input
              id="ob-arl"
              type="password"
              autocomplete="off"
              autocapitalize="none"
              spellcheck="false"
              bind:value={arl}
              use:submitField={{ enter: () => link("deezer") }}
              placeholder="Colle ton ARL"
            />
            <button
              class="primary"
              type="button"
              disabled={busy === "deezer"}
              on:click={() => link("deezer")}
            >
              {busy === "deezer" ? "Connexion…" : "Relier mon compte"}
            </button>
          {/if}
          {#if failureFor("deezer")}
            <p class="err" role="alert" in:fadeIn><Icon name="alert" size={14} /><span>{failureFor("deezer")}</span></p>
          {/if}
          <div class="cardfoot">
            <button class="ghost small" type="button" on:click={() => skip("deezer")}>Ignorer</button>
          </div>
        {/if}
      </article>
      {/if}

      {#if offersYoutube}
      <article class="card" class:done={skipped.includes("youtube")}>
        {#if skipped.includes("youtube")}
          <div class="skipped">
            <span class="who"><Icon name="youtube" size={16} /> YouTube Music — Ignoré</span>
            <button class="link" type="button" on:click={() => unskip("youtube")}>
              Relier quand même
            </button>
          </div>
        {:else}
          <div class="head">
            <span class="glyph"><Icon name="youtube" size={20} /></span>
            <div class="titles">
              <h2>YouTube Music</h2>
            </div>
          </div>
          {#if ytState}
            <p class="state" class:ok={ytState.tone === "ok"} class:err={ytState.tone === "error"}>
              {#if ytState.tone === "ok"}<Icon name="check" size={14} />
              {:else if ytState.tone === "error"}<Icon name="alert" size={14} />
              {:else if ytState.tone === "busy"}<Icon name="refresh" size={14} />{/if}
              <span>{ytState.text}</span>
            </p>
          {/if}
          {#if yt && yt.account && yt.available}
            {#if yt.account.running && yt.account.running.running}
              <p class="hint">Import en cours sur le serveur.</p>
            {/if}
          {:else if yt && yt.can_link && open !== "youtube"}
            <button
              class="primary"
              type="button"
              disabled={importInFlight}
              on:click={() => (open = "youtube")}
            >
              Relier YouTube Music
            </button>
          {:else if yt && yt.can_link}
            <label for="ob-yt">En-têtes de la requête browse</label>
            <textarea
              id="ob-yt"
              rows="4"
              spellcheck="false"
              autocapitalize="none"
              bind:value={headers}
              placeholder="cookie: …&#10;authorization: …"
            ></textarea>
            <p class="hint">Depuis un ordinateur uniquement.</p>
            <button
              class="primary"
              type="button"
              disabled={busy === "youtube"}
              on:click={() => link("youtube")}
            >
              {busy === "youtube" ? "Connexion…" : "Relier YouTube Music"}
            </button>
          {/if}
          {#if failureFor("youtube")}
            <p class="err" role="alert" in:fadeIn><Icon name="alert" size={14} /><span>{failureFor("youtube")}</span></p>
          {/if}
          <div class="cardfoot">
            <button class="ghost small" type="button" on:click={() => skip("youtube")}>Ignorer</button>
          </div>
        {/if}
      </article>
      {/if}

      <article class="card playlist" class:done={skipped.includes("playlist")}>
        {#if skipped.includes("playlist")}
          <div class="skipped">
            <span class="who"><Icon name="link" size={16} /> Playlist publique — Ignoré</span>
            <button class="link" type="button" on:click={() => unskip("playlist")}>
              Importer quand même
            </button>
          </div>
        {:else}
          <div class="head">
            <span class="glyph"><Icon name="link" size={20} /></span>
            <div class="titles">
              <h2>Playlist publique</h2>
            </div>
          </div>

          {#if job}
            <p class="state" class:ok={progress.saved || progress.done} class:err={progress.failed} role="status">
              {#if progress.failed}<Icon name="alert" size={14} />
              {:else if progress.busy}<Icon name="refresh" size={14} />
              {:else}<Icon name="check" size={14} />{/if}
              <span>{progress.label}</span>
            </p>
            {#if progress.busy}
              {#if progress.percent == null}
                <div class="bar indet" aria-hidden="true"><span data-motion="status"></span></div>
              {:else}
                <div
                  class="bar"
                  role="progressbar"
                  aria-label="Progression de l'import"
                  aria-valuemin="0"
                  aria-valuemax="100"
                  aria-valuenow={progress.percent}
                >
                  <span style={`transform:scaleX(${Math.max(0, Math.min(100, progress.percent)) / 100})`}></span>
                </div>
              {/if}
              <p class="hint">Import en cours sur le serveur.</p>
            {:else if progress.done}
              {#if missed}
                <details class="missed">
                  <summary>{missed} {missed > 1 ? "titres n'ont pas été trouvés" : "titre n'a pas été trouvé"}</summary>
                  <ul>
                    {#each missedList as item}
                      <li>
                        <span class="t">{item.line.title}</span>
                        <span class="a">{Array.isArray(item.line.artists) ? item.line.artists.join(", ") : ""}</span>
                      </li>
                    {/each}
                  </ul>
                  {#if missed > missedList.length}
                    <p class="hint">et {missed - missedList.length} autres.</p>
                  {/if}
                </details>
              {/if}
              {#if note}<p class="hint">{note}</p>{/if}
              {#if job.state === "done"}
                <button
                  class="primary"
                  type="button"
                  disabled={busy === "save"}
                  on:click={save}
                >
                  {busy === "save" ? "Ajout…" : "Ajouter à ma bibliothèque"}
                </button>
              {/if}
            {:else if progress.failed}
              <button class="ghost" type="button" on:click={retryImport}>Relancer</button>
            {/if}
            {#if capped && isImportRunning(job)}
              <button class="ghost small" type="button" on:click={refresh}>Actualiser</button>
            {/if}
          {:else if !playlistAvailable}
            <p class="hint">Aucune playlist publique n'est disponible sur ce serveur.</p>
          {:else if open !== "playlist"}
            <button
              class="primary"
              type="button"
              disabled={importInFlight}
              on:click={() => (open = "playlist")}
            >
              Importer une playlist
            </button>
          {:else}
            <label for="ob-url">Lien de la playlist</label>
            <input
              id="ob-url"
              type="url"
              inputmode="url"
              autocomplete="off"
              autocapitalize="none"
              spellcheck="false"
              bind:value={url}
              use:submitField={{ enter: startImport }}
              placeholder="https://open.spotify.com/playlist/…"
            />
            <button class="primary" type="button" disabled={busy === "playlist"} on:click={startImport}>
              {busy === "playlist" ? "Analyse…" : "Importer"}
            </button>
          {/if}
          {#if failureFor("playlist")}
            <p class="err" role="alert" in:fadeIn><Icon name="alert" size={14} /><span>{failureFor("playlist")}</span></p>
          {/if}
          <div class="cardfoot">
            <button class="ghost small" type="button" on:click={() => skip("playlist")}>Ignorer</button>
          </div>
        {/if}
      </article>
    </div>
  {/if}
</div>

<style>
  .account {
    width: min(960px, 100%);
    margin: 0 auto;
    display: flex;
    flex-direction: column;
    gap: 24px;
  }
  .intro {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  h1 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 26px;
    font-weight: 700;
    line-height: 1.15;
    letter-spacing: -0.03em;
  }
  .notice {
    display: flex;
    align-items: flex-start;
    gap: 8px;
    margin: 0;
    padding: 12px 14px;
    border: 1px solid var(--ln);
    border-radius: 12px;
    background: var(--s1);
    font-size: 13.5px;
    line-height: 1.45;
  }
  .notice :global(svg) {
    flex: none;
    margin-top: 1px;
    color: var(--ac-text);
  }
  .queued {
    display: flex;
    align-items: flex-start;
    gap: 8px;
    margin: 0;
    color: var(--dim);
    font-size: 12.5px;
    line-height: 1.45;
  }
  .queued :global(svg) {
    flex: none;
    margin-top: 1px;
  }
  .cards {
    display: grid;
    grid-template-columns: 1fr;
    gap: 16px;
  }
  .card {
    display: flex;
    flex-direction: column;
    gap: 12px;
    padding: 20px;
    border: 1px solid var(--ln);
    border-radius: var(--r-card);
    background: var(--s1);
  }
  .card.done {
    background: transparent;
  }
  .head {
    display: flex;
    align-items: flex-start;
    gap: 14px;
  }
  .glyph {
    flex: none;
    width: 44px;
    height: 44px;
    display: grid;
    place-items: center;
    border-radius: 12px;
    background: var(--s2);
    color: var(--tx);
  }
  .titles {
    display: flex;
    flex-direction: column;
    gap: 4px;
    min-width: 0;
  }
  h2 {
    margin: 0;
    font-family: var(--font-display);
    font-size: 18px;
    font-weight: 700;
    letter-spacing: -0.02em;
  }
  .state {
    display: flex;
    align-items: flex-start;
    gap: 6px;
    margin: 0;
    color: var(--dim);
    font-family: var(--font-mono);
    font-size: 12.5px;
    line-height: 1.45;
  }
  .state :global(svg) {
    flex: none;
    margin-top: 1px;
  }
  .state.ok {
    color: var(--tx);
  }
  .state.err {
    color: var(--ac-text);
  }
  label {
    font-size: 13px;
    font-weight: 600;
  }
  input,
  textarea {
    width: 100%;
    min-height: 48px;
    padding: 12px 14px;
    border: 1px solid var(--ln);
    border-radius: 12px;
    background: var(--bg);
    color: var(--tx);
    font-size: 15px;
    line-height: 1.4;
  }
  textarea {
    resize: vertical;
    font-family: var(--font-mono);
    font-size: 12.5px;
  }
  input:focus,
  textarea:focus {
    border-color: var(--ac-text);
  }
  .hint {
    margin: 0;
    color: var(--dim);
    font-size: 12.5px;
    line-height: 1.45;
  }
  .err {
    display: flex;
    align-items: flex-start;
    gap: 6px;
    margin: 0;
    color: var(--ac-text);
    font-size: 12.5px;
    line-height: 1.45;
  }
  .err :global(svg) {
    flex: none;
    margin-top: 1px;
  }
  .primary,
  .ghost {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    min-height: 44px;
    padding: 0 18px;
    border-radius: 999px;
    font-size: 14px;
    font-weight: 700;
    align-self: flex-start;
  }
  .primary {
    background: var(--btn);
    color: var(--onbtn);
  }
  .primary:disabled {
    opacity: 0.5;
    cursor: default;
  }
  .ghost {
    border: 1px solid var(--ln);
    color: var(--tx);
  }
  .ghost:hover {
    background: var(--s2);
  }
  .small {
    min-height: 44px;
    padding: 0 12px;
    border: 0;
    color: var(--dim);
    font-size: 13px;
    font-weight: 600;
  }
  .small:hover {
    color: var(--tx);
  }
  .cardfoot {
    display: flex;
    align-items: center;
    gap: 12px;
    justify-content: flex-end;
    flex-wrap: wrap;
    margin-top: auto;
  }
  .skipped {
    display: flex;
    align-items: center;
    gap: 12px;
    justify-content: space-between;
    min-height: 44px;
    flex-wrap: wrap;
  }
  .who {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    color: var(--dim);
    font-size: 14px;
  }
  .link {
    min-height: 44px;
    padding: 0 6px;
    color: var(--tx);
    font-size: 13.5px;
    font-weight: 600;
    text-decoration: underline;
    text-underline-offset: 3px;
  }
  .link:hover {
    color: var(--ac-text);
  }
  .bar {
    height: 3px;
    border-radius: 2px;
    background: var(--ln);
    overflow: hidden;
  }
  .bar span {
    display: block;
    width: 100%;
    height: 100%;
    background: var(--ac-text);
    /* A job's progress moves by transform (I8/M1): no layout on a phone that
       is downloading at the same time. */
    transform-origin: 0 50%;
    transition: transform var(--dur-base) linear;
  }
  .bar.indet span {
    width: 36%;
    animation: slide 1.2s ease-in-out infinite;
  }
  @keyframes slide {
    0% {
      transform: translateX(-110%);
    }
    100% {
      transform: translateX(320%);
    }
  }
  .missed {
    font-size: 12.5px;
    color: var(--dim);
  }
  .missed summary {
    min-height: 44px;
    display: flex;
    align-items: center;
    cursor: pointer;
    color: var(--tx);
  }
  .missed ul {
    margin: 0;
    padding: 0 0 0 18px;
    display: flex;
    flex-direction: column;
    gap: 6px;
    max-height: 260px;
    overflow-y: auto;
  }
  .missed li {
    display: flex;
    flex-direction: column;
    gap: 1px;
  }
  .missed .t {
    color: var(--tx);
  }
  .missed .a {
    font-size: 11.5px;
  }
  .wait {
    gap: 10px;
  }
  .sk {
    display: block;
    border-radius: 8px;
    background: var(--s2);
  }
  .sk.sq {
    width: 44px;
    height: 44px;
    border-radius: 12px;
  }
  .sk.l {
    height: 12px;
    width: 72%;
  }
  .sk.l.short {
    width: 48%;
  }
  .sk.button {
    height: 44px;
    width: 160px;
    border-radius: 999px;
  }
  .failed {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 16px;
  }
  .failed :global(.failed) {
    margin: 0;
    padding: 0;
  }
  @media (min-width: 900px) {
    .cards {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
    .card.playlist,
    .solo .card {
      grid-column: span 2;
    }
    h1 {
      font-size: 40px;
      line-height: 1.1;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .bar.indet span {
      animation: none;
      width: 100%;
      opacity: 0.5;
    }
    .primary,
    .ghost {
      transition: none;
    }
  }
</style>
