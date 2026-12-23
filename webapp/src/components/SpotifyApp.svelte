<script>
  // Réglages → Serveur → Application Spotify: the one application every account
  // of this server links its Spotify through (neezer/webui/services.py).
  import { onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { copyText } from "../lib/log.js";
  import { submitField } from "../lib/fieldkeys.js";
  import { collapse } from "../lib/motion.js";
  import { services, loadServices } from "../lib/services.js";
  import { toasts } from "../lib/stores.js";
  import Hold from "./Hold.svelte";
  import Icon from "./Icon.svelte";
  import LoadFailed from "./LoadFailed.svelte";

  let clientId = "";
  let filled = false;
  let saving = false;
  let loadError = null;

  onMount(() => {
    if (!$services) load();
  });
  async function load() {
    loadError = null;
    try {
      services.set(await api.services());
    } catch (e) {
      loadError = e || { status: 0 };
    }
  }
  const cause = (e) => failureCause(e) || "le serveur ne répond pas";

  $: app = $services?.services?.find((s) => s.id === "spotify");
  // The redirect URI is frozen when the app is saved; opened under another
  // address (LAN vs public), saving again moves it here.
  $: moved = !!(app?.client_id && app.redirect_here && app.redirect_here !== app.redirect_uri);
  $: insecure = /^http:\/\/(?!127\.)/.test(app?.redirect_uri || "");
  $: if (app && !filled) {
    clientId = app.client_id || "";
    filled = true;
  }

  $: ready = !saving && (clientId.trim() !== (app?.client_id || "") || moved);
  async function save() {
    saving = true;
    try {
      await api.setSpotifyApp(clientId.trim());
      await loadServices(true);
      toasts.push(clientId.trim() ? "Application Spotify enregistrée" : "Spotify désactivé");
    } catch (e) {
      toasts.push(`Application Spotify non enregistrée : ${cause(e)}`, "error");
    }
    saving = false;
  }

  async function copy() {
    if (await copyText(app.redirect_uri)) toasts.push("Copié");
    else toasts.push("Copie impossible — sélectionne l'adresse", "error");
  }
</script>

<section class="card">
  <h2>Application Spotify du serveur</h2>
  <Hold name="s.spotify" ready={!!$services || !!loadError}>
    {#if !$services}
      <LoadFailed inline error={loadError} notFound="L'application n'a pas pu être lue." on:retry={load} />
    {:else if app}
      <p class="muted fine">Application à créer sur developer.spotify.com.</p>
      <div class="uri">
        <code>{app.redirect_uri}</code>
        <button class="icon-btn" on:click={copy} aria-label="Copier l'URI"><Icon name="copy" size={16} /></button>
      </div>
      {#if moved}
        <p class="warn" transition:collapse><Icon name="alert" size={14} /><span>Adresse non enregistrée : enregistre à nouveau.</span></p>
      {/if}
      {#if insecure}
        <p class="warn"><Icon name="alert" size={14} /><span>Spotify exige https.</span></p>
      {/if}
      <div class="cid">
        <input use:submitField={{ enter: () => ready && save() }} type="text" bind:value={clientId} placeholder="Client ID (32 caractères)" spellcheck="false" autocomplete="off" maxlength="32" aria-label="Client ID Spotify" />
        <button class="save" on:click={save} disabled={!ready}>Enregistrer</button>
      </div>
    {/if}
  </Hold>
</section>

<style>
  .fine {
    font-size: 0.78rem;
    line-height: 1.5;
    margin: 0;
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
  .save {
    padding: 9px 16px;
    border-radius: 999px;
    background: var(--btn);
    color: var(--onbtn);
    font-weight: 600;
    font-size: 0.9rem;
  }
  .save:disabled {
    opacity: 0.6;
    cursor: default;
  }
</style>
