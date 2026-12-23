<script>
  // Réglages → Compte → Services de streaming: which of the user's accounts
  // elsewhere a playlist can be exported to. The Spotify application those links
  // go through is the server's: Réglages → Serveur (SpotifyApp.svelte).
  import { onMount } from "svelte";
  import { services, linkSpotify, unlink } from "../lib/services.js";
  import { api, failureCause } from "../lib/api.js";
  import LoadFailed from "./LoadFailed.svelte";
  import { collapse } from "../lib/motion.js";
  import { toasts } from "../lib/stores.js";
  import Icon from "./Icon.svelte";
  import YoutubeConnect from "./YoutubeConnect.svelte";
  import Hold from "./Hold.svelte";

  let openYt = false;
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
        "spotify-expired": "Lien Spotify expiré : recommence",
        "spotify-error": "Spotify n'a pas pu être relié",
      }[m[1]];
      if (msg) toasts.push(msg);
      history.replaceState(history.state, "", window.location.hash.replace(/[?&]svc=[a-z-]+/, ""));
    }
  });

  $: list = ($services?.services || []).filter((s) => s.id !== "apple");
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
  <Hold name="s.services" ready={!!$services || !!loadError}>
  {#if !$services && loadError}
    <LoadFailed inline error={loadError} notFound="Les services n'ont pas pu être lus." on:retry={firstLoad} />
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
  </Hold>
</section>

<style>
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
    color: var(--ac-text);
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
</style>
