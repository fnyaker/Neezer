<script>
  import { onDestroy, onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { counted } from "../lib/format.js";
  import { pollJob } from "../lib/jobpoll.js";
  import { toasts } from "../lib/stores.js";
  import Icon from "./Icon.svelte";
  import JobFailures from "./JobFailures.svelte";

  // The radio, the flow and the "sounds like" shelves read ONE table: the 50
  // closest tracks of each. It fills itself as vectors arrive; this recomputes
  // it for a library whose vectors were measured before it existed.
  let job = null;
  let force = false;
  let watching = false;
  // Why the last status read failed (shown while it is retried): one lost read
  // is neither the end of the run nor a reason to hide it (lib/jobpoll.js).
  let lost = "";
  let denied = false;

  $: pct =
    job && job.total ? Math.min(100, Math.round(((job.done + job.failed) / job.total) * 100)) : 0;

  // Read on mount, every 0.9 s while the run goes on, and nothing once the
  // card is gone: a read in flight when the studio closed used to arm a new
  // timer and poll the whole run from a destroyed card (then toast its end on
  // another screen), and one failed read set `job` to null — the bar vanished
  // and « Recalculer » came back while the run went on.
  const poll = pollJob({
    read: () => api.similarStatus(),
    every: 900,
    onData(next) {
      job = next;
      lost = "";
      if (next?.running) {
        watching = true;
        return true;
      }
      if (watching) {
        watching = false;
        if (next?.failed) toasts.push(`${next.failed} titre${next.failed > 1 ? "s" : ""} en échec`, "error");
        else toasts.push("Voisins sonores à jour");
      }
      return false;
    },
    onError(e) {
      // Not an admin: the bar is not for this account.
      if (e?.status === 403) {
        denied = true;
        return false;
      }
      lost = failureCause(e) || "le serveur ne répond pas";
      return true;
    },
  });

  async function start() {
    try {
      job = await api.similarRebuild(force);
      lost = "";
      if (job?.running) {
        watching = true;
        poll.later();
      }
    } catch (e) {
      toasts.push(`Impossible de lancer le calcul : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    }
  }

  onMount(() => {
    poll.now();
  });
  onDestroy(() => poll.stop());
</script>

<div class="bar" class:running={job?.running}>
  {#if job?.running}
    <div class="progress"><i style={`width:${pct}%`}></i></div>
    <div class="stats muted small">
      <span>{job.done + job.failed}/{job.total || "?"} titres</span>
      {#if job.failed}<span class="sep">·</span><span class="bad">{job.failed} en échec</span>{/if}
    </div>
  {:else}
    <button class="ghost" on:click={start}>
      <Icon name="activity" size={16} /> Recalculer les voisins sonores
    </button>
    <label class="check">
      <input type="checkbox" bind:checked={force} />
      Tout recommencer
    </label>
    {#if job?.tracks}
      <span class="muted small">
        {counted(job.tracks, "titre")} avec voisins
      </span>
    {/if}
  {/if}
</div>
{#if lost && !denied}
  <div class="banner bad" role="status">
    <Icon name="alert" size={16} />
    <span>{job?.running ? "Suivi du calcul interrompu" : "État du calcul illisible"} : {lost}. Nouvel essai automatique.</span>
    <button class="ghost retry" on:click={() => poll.now()}>Réessayer</button>
  </div>
{/if}
{#if job?.error}
  <div class="banner bad"><Icon name="alert" size={16} /><span>{job.error}</span></div>
{/if}
<JobFailures {job} label="voisins" />

<style>
  .bar {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    background: var(--surface-2);
    border-radius: 12px;
    padding: 10px 12px;
    margin: 14px 0;
    font-size: 0.84rem;
  }
  .bar.running {
    display: grid;
    grid-template-columns: 1fr;
    gap: 6px;
  }
  .bar button,
  .retry {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    min-height: 36px;
    padding: 0 14px;
    border: 1px solid var(--bg-hover);
    border-radius: 999px;
    font-weight: 600;
  }
  .bar .progress {
    margin: 0;
  }
  .stats {
    display: flex;
    gap: 6px;
    flex-wrap: wrap;
    font-variant-numeric: tabular-nums;
  }
  .check {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    color: var(--text-dim, #9aa0a6);
    white-space: nowrap;
  }
  .retry {
    margin-left: auto;
    padding: 4px 10px;
    font-size: 0.8rem;
  }
  .check input {
    width: 18px;
    height: 18px;
    accent-color: var(--accent, #22d3ee);
  }
  @media (pointer: coarse) {
    .bar button {
      min-height: 44px;
    }
    .check {
      min-height: 44px;
      margin-block: -10px;
    }
  }
</style>
