<script>
  import { copyText } from "../lib/log.js";
  import { submitField } from "../lib/fieldkeys.js";
  // Réglages → Compte → Services de streaming: which of the user's accounts
  // elsewhere a playlist can be exported to, and (admin) the server's Spotify app.
  import { onMount } from "svelte";
  import { services, loadServices, linkSpotify, unlink } from "../lib/services.js";
  import { api, failureCause } from "../lib/api.js";
  import LoadFailed from "./LoadFailed.svelte";
  import { collapse } from "../lib/motion.js";
  import { toasts, isAdmin } from "../lib/stores.js";
  import Icon from "./Icon.svelte";
  import YoutubeConnect from "./YoutubeConnect.svelte";

  let openYt = false;
  let clientId = "";
  let savingId = false;
  let clientIdLoaded = false;
  // Why the list could not be read: lib/services.js keeps the store as it was
  // on a failure (null on a first load), and this card said « Chargement… »
  // for ever. Read here so the cause can be said, with « Réessayer ».
  let loadError = null;
  async function firstLoad() {
    loadError = null;
    try {
      services.set(await api.services());
    } catch (e) {
      if (!$services) loadError = e || { status: 0 };
    }
  }
  const cause = (e) => failureCause(e) || "le serveur ne répond pas";

  onMount(() => {
    firstLoad();
    // Back from Spotify's consent page: the callback says how it went.
    const m = /[?&]svc=([a-z-]+)/.exec(window.location.hash);
    if (m) {
      const msg = {
        "spotify-ok": "Compte Spotify relié",
        "spotify-denied": "Autorisation Spotify refusée",
        "spotify-expired": "Lien Spotify expiré : recommencez",
        "spotify-error": "Spotify n'a pas pu être relié",
      }[m[1]];
      if (msg) toasts.push(msg);
      history.replaceState(history.state, "", window.location.hash.replace(/[?&]svc=[a-z-]+/, ""));
    }
  });

  $: list = ($services?.services || []).filter((s) => s.id !== "apple");
  $: spotify = list.find((s) => s.id === "spotify");
  // The redirect URI is frozen when the app is saved; opened under another
  // address (LAN vs public), saving again moves it here.
  $: moved = !!(spotify?.client_id && spotify.redirect_here && spotify.redirect_here !== spotify.redirect_uri);
  $: if (spotify && !clientIdLoaded && spotify.client_id !== undefined) {
    clientId = spotify.client_id || "";
    clientIdLoaded = true;
  }

  async function connect(s) {
    if (s.id === "spotify") {
      try {
        await linkSpotify();
      } catch (e) {
        toasts.push(`Spotify indisponible : ${cause(e)}`, "error");
      }
    } else if (s.id === "youtube") openYt = !openYt;
  }

  async function disconnect(s) {
    try {
      await unlink(s.id);
      toasts.push(`${s.name} délié`);
    } catch (e) {
      toasts.push(`${s.name} non délié : ${cause(e)}`, "error");
    }
  }

  $: idReady = !savingId && (clientId.trim() !== (spotify?.client_id || "") || moved);
  async function saveClientId() {
    savingId = true;
    try {
      await api.setSpotifyApp(clientId.trim());
      await loadServices(true);
      toasts.push(clientId.trim() ? "Application Spotify enregistrée" : "Spotify désactivé");
    } catch (e) {
      toasts.push(`Application Spotify non enregistrée : ${cause(e)}`, "error");
    }
    savingId = false;
  }

  function copy(text) {
    copyText(text).then((ok) =>
      ok ? toasts.push("Copié") : toasts.push("Copie impossible — sélectionnez l'adresse", "error"),
    );
  }

  function status(s) {
    if (s.id === "deezer") return s.ready ? "Le compte Deezer du serveur" : "Proxy Deezer désactivé";
    if (s.linked) return s.account ? `Relié : ${s.account}` : "Relié";
    if (!s.ready)
      return s.id === "spotify" ? "Pas encore configuré sur ce serveur" : "Indisponible sur ce serveur";
    return "Non relié";
  }
</script>

<section class="card">
  <h2>Services de streaming</h2>

  {#if !$services && loadError}
    <LoadFailed inline error={loadError} notFound="Les services n'ont pas pu être lus." on:retry={firstLoad} />
  {:else if !$services}
    <p class="muted">Chargement…</p>
  {:else}
    <ul class="svc">
      {#each list as s (s.id)}
        <li>
          <span class="glyph" class:on={s.linked}><Icon name={s.id === "youtube" ? "youtube" : "music"} size={18} /></span>
          <span class="txt">
            <span class="nm">{s.name}</span>
            <span class="muted st">{status(s)}</span>
          </span>
          {#if s.id !== "deezer"}
            {#if s.linked}
              <button class="ghost-btn" on:click={() => disconnect(s)}>Délier</button>
            {:else if s.ready}
              <button class="ghost-btn" on:click={() => connect(s)}>{s.id === "youtube" && openYt ? "Fermer" : "Relier"}</button>
            {/if}
          {/if}
        </li>
        {#if s.id === "youtube" && openYt && !s.linked}
          <li class="expand" transition:collapse><YoutubeConnect on:linked={() => { openYt = false; toasts.push("YouTube Music relié"); }} /></li>
        {/if}
      {/each}
    </ul>
  {/if}

  {#if $isAdmin && spotify && spotify.client_id !== undefined}
    <h3>Application Spotify du serveur</h3>
    <p class="muted fine">
      Application à créer sur developer.spotify.com.
    </p>
    <div class="uri">
      <code>{spotify.redirect_uri}</code>
      <button class="icon-btn" on:click={() => copy(spotify.redirect_uri)} aria-label="Copier l'URI"><Icon name="copy" size={16} /></button>
    </div>
    {#if moved}
      <p class="warn"><Icon name="alert" size={14} /><span>Adresse non enregistrée : enregistrez à nouveau.</span></p>
    {/if}
    {#if spotify.redirect_uri && spotify.redirect_uri.startsWith("http://") && !/^http:\/\/127\./.test(spotify.redirect_uri)}
      <p class="warn"><Icon name="alert" size={14} /> Spotify exige https.</p>
    {/if}
    <div class="cid">
      <input use:submitField={{ enter: () => idReady && saveClientId() }} type="text" bind:value={clientId} placeholder="Client ID (32 caractères)" spellcheck="false" autocomplete="off" maxlength="32" aria-label="Client ID Spotify" />
      <button class="pill" on:click={saveClientId} disabled={!idReady}>Enregistrer</button>
    </div>
  {/if}
</section>

<style>
  .card {
    background: var(--bg-card);
    border-radius: var(--radius);
    padding: 20px;
    margin-bottom: 18px;
  }
  .card h2 {
    /* The page's h2 margin (1.7em above) doubled the card's own padding over
       the title: 46 px above it against 20 at the sides. */
    margin-top: 0;
    font-size: 1.05rem;
  }
  .card h3 {
    font-size: 0.9rem;
    font-weight: 700;
    margin: 20px 0 6px;
  }
  .svc {
    list-style: none;
    margin: 0;
    padding: 0;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .svc li {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 10px 4px;
    min-height: 44px;
  }
  .svc li + li:not(.expand) {
    border-top: 1px solid var(--bg-hover);
  }
  .svc li.expand {
    display: block;
    padding: 4px 4px 14px;
  }
  .glyph {
    flex: none;
    width: 36px;
    height: 36px;
    border-radius: 10px;
    display: grid;
    place-items: center;
    background: var(--bg-hover);
    color: var(--text-dim);
  }
  .glyph.on {
    color: var(--accent);
  }
  .txt {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
  }
  .nm {
    font-weight: 600;
  }
  .st {
    font-size: 0.8rem;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .ghost-btn {
    flex: none;
    display: inline-flex;
    align-items: center;
    padding: 8px 15px;
    min-height: 36px;
    border-radius: 999px;
    border: 1px solid var(--bg-hover);
    color: var(--text-dim);
    font-weight: 600;
    font-size: 0.85rem;
    white-space: nowrap;
  }
  .ghost-btn:hover {
    color: var(--text);
    border-color: var(--text-dim);
  }
  .icon-btn {
    flex: none;
    width: 36px;
    height: 36px;
    display: grid;
    place-items: center;
    border-radius: 8px;
    color: var(--text-dim);
  }
  .icon-btn:hover {
    color: var(--text);
    background: var(--bg-hover);
  }
  .fine {
    font-size: 0.78rem;
    line-height: 1.5;
    margin: 12px 0 0;
  }
  .uri {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-top: 10px;
    background: var(--bg);
    border-radius: 10px;
    padding: 8px 8px 8px 12px;
  }
  .uri code {
    flex: 1;
    min-width: 0;
    font-size: 0.78rem;
    overflow-wrap: anywhere;
  }
  .warn {
    overflow-wrap: anywhere;
    display: flex;
    gap: 6px;
    align-items: flex-start;
    color: #f0b44c;
    font-size: 0.78rem;
    line-height: 1.45;
    margin: 8px 0 0;
  }
  .warn :global(svg) {
    flex: none;
    margin-top: 2px;
  }
  .cid {
    display: flex;
    gap: 10px;
    margin-top: 12px;
    flex-wrap: wrap;
  }
  .cid input {
    flex: 1 1 220px;
    min-width: 0;
    background: var(--bg);
    color: var(--text);
    border: 1px solid var(--bg-hover);
    border-radius: 10px;
    padding: 10px 12px;
    font: 0.85rem ui-monospace, SFMono-Regular, Menlo, monospace;
  }
  .cid input:focus {
    outline: none;
    border-color: var(--accent);
  }
  .pill:disabled {
    opacity: 0.5;
    cursor: default;
  }
</style>
