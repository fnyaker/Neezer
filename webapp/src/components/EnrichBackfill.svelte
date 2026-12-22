<script>
  import { onDestroy, onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { counted, formatCount } from "../lib/format.js";
  import { pollJob } from "../lib/jobpoll.js";
  import { toasts } from "../lib/stores.js";
  import Icon from "./Icon.svelte";
  import JobFailures from "./JobFailures.svelte";

  // MusicBrainz completes a track's facts (first release date, composer,
  // lyricist, producer) on its own, in the background, as titles are archived
  // or uploaded. This button catches up the library that was archived before.
  let job = null;
  let force = false;
  let watching = false;
  // Why the last status read failed (shown while it is retried): a lost read
  // is not the end of the run, nor a reason to hide it (lib/jobpoll.js).
  let lost = "";
  let denied = false;

  const METHODS = { isrc: "ISRC", acoustid: "empreinte", search: "recherche" };

  $: pct =
    job && job.total ? Math.min(100, Math.round(((job.done + job.failed) / job.total) * 100)) : 0;
  $: found = job?.coverage?.found || {};
  $: foundTotal = Object.values(found).reduce((a, b) => a + b, 0);
  $: byMethod = Object.entries(found)
    .map(([m, n]) => `${n} par ${METHODS[m] || m}`)
    .join(", ");

  // Read on mount, every 1.5 s while the run goes on, and nothing once the card
  // is gone: a read in flight when Réglages closed used to arm a new timer, poll
  // the whole run on another screen and toast its end there; and ONE failed read
  // wiped the running job off the card (audit webcomp02-A/D).
  const poll = pollJob({
    read: () => api.enrichStatus(),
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
        else toasts.push("Faits à jour");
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
      job = await api.enrichBackfill(force);
      lost = "";
      if (job?.running) {
        watching = true;
        poll.later();
      }
    } catch (e) {
      toasts.push(`Impossible de lancer le rattrapage : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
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
    <button class="ghost" on:click={start} disabled={job && !job.enabled}>
      <Icon name="refresh" size={16} /> Compléter depuis MusicBrainz
    </button>
    <label class="check">
      <input type="checkbox" bind:checked={force} />
      Tout recommencer
    </label>
    <span class="muted small said">
      {#if job && !job.enabled}
        Désactivé dans la configuration ([enrich] enabled).
      {:else if job?.coverage?.tried}
        {counted(foundTotal, "titre")} complété{foundTotal > 1 ? "s" : ""}{byMethod ? ` (${byMethod})` : ""},
        {formatCount(job.coverage.untried)} pas encore essayé{job.coverage.untried > 1 ? "s" : ""}.
      {/if}
    </span>
  {/if}
</div>
{#if lost && !denied}
  <div class="banner bad" role="status">
    <Icon name="alert" size={16} />
    <span>{job?.running ? "Suivi du rattrapage interrompu" : "État du rattrapage illisible"} : {lost}. Nouvel essai automatique.</span>
  </div>
{/if}
{#if job?.error}
  <div class="banner bad"><Icon name="alert" size={16} /><span>{job.error}</span></div>
{/if}
<JobFailures {job} label="faits" />

<style>
  /* Its line is there before the server has said what goes on it. */
  .said {
    flex: 1 0 100%;
    min-height: 1.5em;
  }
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
  .bar .progress {
    margin: 0;
  }
  .bar button {
    display: inline-flex;
    align-items: center;
    gap: 8px;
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
  .check input {
    width: 18px;
    height: 18px;
    accent-color: var(--accent, #22d3ee);
  }
  @media (pointer: coarse) {
    .check {
      min-height: 44px;
      margin-block: -10px;
    }
  }
</style>
