<script>
  // What a show does by itself (archiving, transcription) and what the admin
  // runs on it by hand, in one sheet behind the page's « … ». It is set once
  // per show: standing in the page it put the first episode 1 400 px down.
  //
  // The page owns the state and the calls; this draws them.
  import { sheet, veil } from "../lib/motion.js";
  import { modalFocus } from "../lib/modal.js";
  import { toBody } from "../lib/portal.js";
  import { counted } from "../lib/format.js";
  import { reasonText } from "../lib/transcript.js";
  import Icon from "./Icon.svelte";

  export let show;
  export let archiving = false;
  export let autoBusy = false;
  export let settings = { state: "loading", data: null }; // transcribeSettings
  export let batchBusy = false;
  export let backlog = "all";
  export let batchCount = 5;
  export let choices = [];
  export let archived = 0;
  export let ready = 0;
  export let eligible = 0;
  export let hours = "";
  export let active = null; // the episode being transcribed
  export let queued = 0;

  export let onclose = () => {};
  export let onauto = () => {};
  export let onretry = () => {};
  export let onserver = () => {};
  export let ontranscribe = () => {};
  export let onlanguage = () => {};
  export let onbatch = () => {};
  export let onstop = () => {};
  export let onexport = () => {};

  const LANGUAGES = [
    ["auto", "Détection automatique"],
    ["fr", "Français"],
    ["en", "Anglais"],
    ["es", "Espagnol"],
    ["de", "Allemand"],
    ["it", "Italien"],
    ["pt", "Portugais"],
  ];

  $: transcribe = settings.state === "ready" ? settings.data : null;
  $: done = Math.min(show.archived_count, show.episode_count);
  $: pct = Math.round((Number(active?.transcript?.progress) || 0) * 100);
</script>

<svelte:window
  on:keydown={(e) => {
    if (e.key === "Escape" && !e.defaultPrevented) onclose();
  }}
/>

<!-- svelte-ignore a11y-click-events-have-key-events a11y-no-static-element-interactions -->
<div class="overlay" use:toBody transition:veil={{ for: "sheet" }} on:click|self={onclose}>
  <div
    class="sheet"
    role="dialog"
    aria-modal="true"
    aria-label="Réglages de l'émission"
    tabindex="-1"
    transition:sheet
    use:modalFocus
  >
    <header>
      <div class="ttl">
        <h2>Réglages de l'émission</h2>
        <p class="muted">{show.title}</p>
      </div>
      <button class="close" on:click={onclose} aria-label="Fermer"><Icon name="close" size={20} /></button>
    </header>

    <div class="body">
      {#if !show.local}
        <section>
          <button class="toggle auto" role="switch" aria-checked={!!show.auto_archive} disabled={autoBusy} on:click={onauto}>
            <span class="tg-txt">
              <span class="tg-title">Archiver les nouveaux épisodes</span>
              <span class="tg-hint">
                {archiving ? "En cours · " : ""}{done} sur {counted(show.episode_count, "épisode")}
              </span>
              {#if show.auto_archive && show.episode_count}
                <span class="tr-bar" aria-hidden="true">
                  <span style={`transform:scaleX(${Math.min(1, done / show.episode_count)})`}></span>
                </span>
              {/if}
            </span>
            <span class="sw" class:on={show.auto_archive}><span class="knob"></span></span>
          </button>
        </section>
      {/if}

      <section class="tr-card">
        {#if settings.state === "error" && !transcribe}
          <p class="tr-state" role="alert">Impossible de vérifier la transcription.</p>
          <button type="button" class="btn btn-ghost tr-btn" on:click={onretry}><Icon name="refresh" size={15} /> Réessayer</button>
        {:else if !transcribe}
          <p class="tr-state" role="status" aria-busy="true">Vérification de la transcription…</p>
        {:else if transcribe.available === false}
          <p class="tr-state">{reasonText(transcribe.reason)}</p>
          <button type="button" class="btn btn-ghost tr-btn" on:click={onserver}><Icon name="settings" size={15} /> Ouvrir Réglages</button>
        {:else}
          <button
            type="button"
            class="toggle tr-switch"
            role="switch"
            aria-checked={!!show.auto_transcribe}
            disabled={batchBusy}
            on:click={ontranscribe}
          >
            <span class="tg-txt">
              <span class="tg-title">Transcrire les nouveaux épisodes</span>
              <span class="tg-hint">{ready} sur {counted(archived, "épisode archivé", "épisodes archivés")}</span>
            </span>
            <span class="sw" class:on={show.auto_transcribe}><span class="knob"></span></span>
          </button>
          <label class="line">
            <span>À l'activation</span>
            <span class="selwrap">
              <select class="sortsel" bind:value={backlog} aria-label="Rattrapage à l'activation">
                <option value="all">Tout l'historique archivé</option>
                <option value="recent">Les 10 plus récents</option>
                <option value="none">Aucun rattrapage</option>
              </select>
              <Icon name="chevronDown" size={15} />
            </span>
          </label>
          <label class="line">
            <span>Langue</span>
            <span class="selwrap">
              <select
                class="sortsel"
                value={show.transcribe_language || "auto"}
                on:change={(e) => onlanguage(e.currentTarget.value)}
                aria-label="Langue de l'émission"
              >
                {#each LANGUAGES as [code, label] (code)}<option value={code}>{label}</option>{/each}
              </select>
              <Icon name="chevronDown" size={15} />
            </span>
          </label>
          {#if eligible}
            <div class="line tr-batch">
              <label class="pick">
                <span>Les plus récents</span>
                <span class="selwrap">
                  <select class="sortsel" bind:value={batchCount} aria-label="Nombre d'épisodes à transcrire">
                    {#each choices as count (count)}<option value={count}>{count}</option>{/each}
                  </select>
                  <Icon name="chevronDown" size={15} />
                </span>
              </label>
              <button type="button" class="btn btn-primary tr-btn primary" on:click={onbatch} disabled={batchBusy}>
                {batchBusy ? "Envoi…" : "Transcrire"}
              </button>
            </div>
            <p class="tr-estimate mono">{counted(eligible, "épisode")} à transcrire · {hours}</p>
          {/if}
        {/if}

        {#if active}
          <div class="tr-progress">
            <span class="tr-progress-title">{active.title}</span>
            <span
              class="tr-bar"
              role="progressbar"
              aria-label="Progression de la transcription"
              aria-valuemin="0"
              aria-valuemax="100"
              aria-valuenow={pct}
            >
              <span style={`transform:scaleX(${pct / 100})`}></span>
            </span>
            <span class="tr-pct mono">{pct} %</span>
            <button type="button" class="btn btn-ghost btn-sm" on:click={() => onstop(active)}>Arrêter</button>
          </div>
        {/if}
        {#if queued}<p class="tr-state">{counted(queued, "épisode")} en attente.</p>{/if}
      </section>

      <section>
        <button type="button" class="btn btn-ghost tr-btn export" on:click={onexport}>
          <Icon name="download" size={15} /> Exporter les transcriptions
        </button>
      </section>
    </div>
  </div>
</div>

<style>
  .overlay {
    position: fixed;
    inset: 0;
    z-index: 280;
    display: grid;
    place-items: center;
    padding: 20px;
    background: rgba(0, 0, 0, 0.6);
  }
  .sheet {
    display: flex;
    flex-direction: column;
    width: min(480px, 100%);
    max-height: 86vh;
    border-radius: 20px;
    overflow: hidden;
  }
  header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
    padding: 18px 20px 8px;
  }
  .ttl {
    min-width: 0;
  }
  .ttl h2 {
    margin: 0;
    font-size: 20px;
  }
  .ttl p {
    margin: 4px 0 0;
    font-size: 13px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .close {
    flex: none;
    display: grid;
    place-items: center;
    width: 44px;
    height: 44px;
    margin: -8px -12px 0 0;
    color: var(--dim);
  }
  .close:hover {
    color: var(--tx);
  }
  .body {
    min-height: 0;
    overflow-y: auto;
    padding: 0 20px calc(20px + var(--safe-bottom, 0px));
  }
  section {
    display: flex;
    flex-direction: column;
    gap: 10px;
    padding: 14px 0;
  }
  section + section {
    border-top: 1px solid var(--ln);
  }
  .line {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    min-height: 44px;
    font-size: 14px;
  }
  .line .selwrap {
    flex: 0 1 auto;
  }
  .pick .selwrap {
    flex: none;
  }
  .pick {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
  }
  .tr-state,
  .tr-estimate {
    margin: 0;
    color: var(--dim);
    font-size: 13px;
  }
  .tr-estimate {
    font-size: 11px;
  }
  .tr-btn {
    align-self: flex-start;
  }
  .tr-batch .tr-btn {
    align-self: center;
  }
  .tr-progress {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto auto;
    align-items: center;
    gap: 6px 10px;
  }
  .tr-progress-title {
    grid-column: 1 / -1;
    overflow: hidden;
    color: var(--dim);
    font-size: 13px;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
  .tr-pct {
    color: var(--dim);
    font-size: 11px;
  }
  .tr-bar {
    display: block;
    height: 4px;
    border-radius: 999px;
    background: var(--s2);
    overflow: hidden;
  }
  .toggle .tr-bar {
    margin-top: 5px;
  }
  .tr-bar span {
    display: block;
    height: 100%;
    border-radius: 999px;
    background: var(--ac-mark);
    transform-origin: left;
    transition: transform var(--dur-base) linear;
  }
  @media (max-width: 640px) {
    .overlay {
      place-items: end stretch;
      padding: 0;
    }
    .sheet {
      width: 100%;
      border-radius: 20px 20px 0 0;
    }
  }
  @media (prefers-reduced-motion: reduce) {
    .tr-bar span {
      transition: none;
    }
  }
</style>
