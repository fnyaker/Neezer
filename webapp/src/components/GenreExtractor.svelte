<script>
  import { confirmDialog } from "../lib/dialog.js";
  // The frozen ONNX model that turns a track into its fingerprint. An admin,
  // one-off act: import the .onnx you obtained yourself (it has its own licence,
  // so the server never fetches it), then run the built-in check that proves it
  // measures audio instead of merely loading.
  import { createEventDispatcher, onDestroy, onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { pollJob } from "../lib/jobpoll.js";
  import { toasts } from "../lib/stores.js";
  import { bytes as fmtBytes } from "../lib/format.js";
  import { fadeIn } from "../lib/motion.js";
  import Icon from "./Icon.svelte";

  /** `status.extractor` from /genre/status. */
  export let extractor = { available: false };
  const dispatch = createEventDispatcher();

  let uploading = false;
  let removing = false;
  let testing = false;
  let result = null;
  let fileInput = null;
  // Why the last read of the check failed, while it is read again (a lost read
  // is not the end of the check: audit webcomp02-D).
  let lost = "";
  let alive = true;

  const pct = (v) => Math.round((v || 0) * 100);

  async function pick(ev) {
    const file = ev.target.files?.[0];
    if (!file) return;
    if (!/\.onnx$/i.test(file.name)) {
      toasts.push("Il faut un fichier .onnx", "error");
      ev.target.value = "";
      return;
    }
    uploading = true;
    result = null;
    stop();
    try {
      const res = await api.genreExtractorUpload(file);
      toasts.push("Extracteur installé");
      dispatch("change");
      if (res?.extractor?.onnxruntime) await check();
    } catch (e) {
      toasts.push(e?.message || "envoi impossible", "error");
    } finally {
      uploading = false;
      if (fileInput) fileInput.value = "";
    }
  }

  async function remove() {
    if (!(await confirmDialog({ title: "Supprimer l'extracteur importé ?", confirm: "Supprimer", danger: true }))) return;
    removing = true;
    stop();
    result = null;
    try {
      await api.genreExtractorDelete();
      toasts.push("Extracteur supprimé");
      dispatch("change");
    } catch (e) {
      toasts.push(e?.message || "suppression impossible", "error");
    } finally {
      removing = false;
    }
  }

  async function check() {
    testing = true;
    lost = "";
    try {
      result = await api.genreExtractorTest();
    } catch (e) {
      testing = false;
      toasts.push(e?.message || "test impossible", "error");
      return;
    }
    if (!alive) return;
    follow();
  }

  // Runs server-side on real tracks, so this is a poll: leaving the page is fine,
  // the next visit picks the verdict back up. A read that lands after the page
  // is left (or after an upload/removal replaced the check) arms nothing
  // (lib/jobpoll.js); a failed read is retried, slower, and said.
  let poll = null;
  function follow() {
    stop();
    if (!alive) return;
    poll = pollJob({
      read: () => api.genreExtractorTestStatus(),
      every: 1200,
      onData(next) {
        result = next;
        lost = "";
        if (next?.running) return true;
        testing = false;
        poll = null;
        if (next?.ok) toasts.push("Extracteur vérifié");
        return false;
      },
      onError(e) {
        if (e?.status === 403) {
          testing = false;
          return false;
        }
        lost = failureCause(e) || "le serveur ne répond pas";
        return true;
      },
    });
    poll.later(800);
  }

  function stop() {
    poll?.stop();
    poll = null;
    lost = "";
  }

  onMount(async () => {
    try {
      const s = await api.genreExtractorTestStatus();
      if (!alive) return;
      if (s?.running) {
        result = s;
        testing = true;
        follow();
      } else if (s?.started) {
        result = s;
      }
    } catch {
      /* nothing to resume */
    }
  });
  onDestroy(() => {
    alive = false;
    stop();
  });

  $: r = result?.result;
</script>

<div class="ext">
  {#if !extractor.onnxruntime}
    <div class="st-note bad">
      <Icon name="alert" size={16} />
      <span><code>onnxruntime</code> n'est pas installé sur le serveur (<code>neezer[embedding]</code>).</span>
    </div>
  {/if}
  {#if extractor.session_error}
    <div class="st-note bad">
      <Icon name="alert" size={16} />
      <span>Le modèle ne se charge pas : {extractor.session_error}</span>
    </div>
  {/if}

  {#if extractor.model}
    <div class="row">
      <div class="info">
        <strong>{extractor.model.filename}</strong>
        <span class="st-dim small">
          {fmtBytes(extractor.model.size)} ·
          {extractor.model.source === "config" ? "défini par embed_model" : "importé sur ce serveur"}
        </span>
      </div>
      <div class="acts">
        {#if extractor.onnxruntime}
          <button class="st-btn sm" on:click={check} disabled={testing}>
            <Icon name={testing ? "refresh" : "check"} size={15} />
            {testing ? "Vérification…" : "Vérifier"}
          </button>
        {/if}
        {#if extractor.uploadable}
          <label class="st-btn sm file" class:off={uploading}>
            <Icon name="upload" size={15} />{uploading ? "Envoi…" : "Remplacer"}
            <input bind:this={fileInput} type="file" accept=".onnx,application/octet-stream" on:change={pick} disabled={uploading} />
          </label>
        {/if}
        {#if extractor.model.source !== "config"}
          <button class="st-btn sm danger" on:click={remove} disabled={removing} aria-label="Supprimer">
            <Icon name="trash" size={15} />
          </button>
        {/if}
      </div>
    </div>

    {#if testing && !r}
      <!-- An indeterminate bar says a job runs: it is a status indicator, the
           one thing eco mode keeps moving (M13). -->
      <div class="bar indet" data-motion="status"><i></i></div>
    {/if}
    {#if testing && lost}
      <div class="st-note bad" role="status"><Icon name="alert" size={16} /><span>Suivi de la vérification interrompu : {lost}. Nouvel essai automatique.</span></div>
    {/if}
    {#if r}
      {#if r.same_track !== undefined}
        <div class="st-note" in:fadeIn class:ok={result.ok} class:bad={!result.ok}>
          <Icon name={result.ok ? "check" : "alert"} size={16} />
          <span>
            {#if result.ok}
              {r.tracks} titres · même morceau {pct(r.same_track)} % · autre morceau {pct(r.different_tracks)} %
            {:else}
              {r.reason || result.error || "échec de la vérification"}
            {/if}
          </span>
        </div>
      {:else}
        <div class="st-note" in:fadeIn><Icon name="info" size={16} /><span>{r.reason || "vérification impossible pour l'instant"}</span></div>
      {/if}
    {:else if result?.error}
      <div class="st-note bad" in:fadeIn><Icon name="alert" size={16} /><span>{result.error}</span></div>
    {/if}
  {:else}
    <div class="empty">
      <Icon name="upload" size={26} />
      <p>Aucun extracteur installé</p>
      {#if extractor.uploadable}
        <label class="st-btn primary file" class:off={uploading}>
          <Icon name="upload" size={16} />{uploading ? "Envoi…" : "Importer le modèle .onnx"}
          <input bind:this={fileInput} type="file" accept=".onnx,application/octet-stream" on:change={pick} disabled={uploading} />
        </label>
        <p class="st-dim small">
          <a href={extractor.model_url} target="_blank" rel="noopener">discogs-effnet-bsdynamic-1.onnx</a>
          (≈ 18 Mo)
        </p>
      {:else}
        <p class="small"><code>cache_dir</code> manquant dans <code>[webapp]</code>.</p>
      {/if}
    </div>
  {/if}
</div>

<style>
  .small { font-size: 0.8rem; }
  .row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
  .info { display: grid; gap: 2px; min-width: 0; }
  .info strong { overflow-wrap: anywhere; }
  .acts { display: flex; gap: 8px; flex-wrap: wrap; }
  .file { position: relative; overflow: hidden; }
  .file input { position: absolute; inset: 0; opacity: 0; cursor: pointer; }
  .file.off { opacity: 0.45; pointer-events: none; }
  .empty { display: grid; justify-items: center; gap: 10px; padding: 22px 0; text-align: center; color: var(--text-dim, #9aa0a6); }
  .empty p { margin: 0; }
  code { background: var(--surface-2, #1b1d21); border-radius: 6px; padding: 1px 6px; font-size: 0.86em; }
  .bar { height: 5px; background: var(--surface-2, #1b1d21); border-radius: 3px; overflow: hidden; margin: 14px 0; }
  .bar i { display: block; height: 100%; width: 35%; background: var(--accent, #22d3ee); animation: slide 1.1s ease-in-out infinite; }
  @keyframes slide { 0% { transform: translateX(-100%); } 100% { transform: translateX(300%); } }
</style>
