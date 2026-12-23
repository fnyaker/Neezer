<script>
  // Réglages → Serveur → « Travaux de nuit »: when the server looks after the
  // library, for how long, and where each of its three jobs stands. Nothing to
  // press: they start by themselves (neezer/webui/nightly.py, analysis.py) and
  // stop as soon as somebody listens.
  import { onDestroy, onMount } from "svelte";
  import { api, failureCause } from "../lib/api.js";
  import { counted, formatCount } from "../lib/format.js";
  import { pollJob } from "../lib/jobpoll.js";
  import { fadeIn } from "../lib/motion.js";
  import { toasts } from "../lib/stores.js";
  import Hold from "./Hold.svelte";
  import JobFailures from "./JobFailures.svelte";
  import LoadFailed from "./LoadFailed.svelte";
  import ValueSlider from "./ValueSlider.svelte";

  // What the server accepts: any stored length is on the slider.
  const HOURS = Array.from({ length: 23 }, (_, i) => i + 1);
  const WHY = {
    stream: "quelqu'un écoute",
    listening: "quelqu'un écoute",
    download: "un téléchargement est en cours",
    load: "le serveur est occupé",
  };
  const METHODS = { isrc: "ISRC", acoustid: "empreinte", search: "recherche" };

  let schedule = null;
  let plan = null;
  let analysis = null;
  let files = null;
  let facts = null;
  let failed = null;

  const poll = pollJob({
    every: 2000,
    async read() {
      const [p, a, f, e] = await Promise.allSettled([
        api.analysisPlan(),
        api.analysisBackfillStatus(),
        api.archiveMigrateStatus(),
        api.enrichStatus(),
      ]);
      if (p.status === "rejected") throw p.reason;
      return { p: p.value, a: a.value, f: f.value, e: e.value };
    },
    onData({ p, a, f, e }) {
      failed = null;
      plan = p;
      analysis = a || analysis;
      files = f || files;
      facts = e || facts;
      // A choice on its way is the person's: a poll may not put it back.
      if (!saving) schedule = p.schedule;
      return !!(analysis?.running || files?.running || facts?.running);
    },
    onError(err) {
      failed = err || { status: 0 };
      return !!plan;
    },
  });
  onMount(() => poll.now());
  onDestroy(() => poll.stop());

  let saving = 0;
  async function save(change) {
    const before = schedule;
    schedule = { ...schedule, ...change };
    const mine = ++saving;
    try {
      const r = await api.analysisSchedule(schedule);
      if (mine === saving && r?.schedule) schedule = r.schedule;
    } catch (e) {
      if (mine === saving) schedule = before;
      toasts.push(`Enregistrement impossible : ${failureCause(e) || "le serveur ne répond pas"}`, "error");
    } finally {
      if (mine === saving) saving = 0;
    }
  }

  const waits = (job) => (job.paused ? ` · en pause : ${WHY[job.paused] || job.paused}` : "");

  function filesLine(j) {
    if (!j) return "";
    if (j.running) return `En cours · ${counted(j.done, "fichier")}${waits(j)}`;
    if (!j.done && !j.failed) return "Au prochain passage";
    return `${counted(j.done, "fichier")} au dernier passage`;
  }
  function factsLine(j) {
    if (!j) return "";
    if (!j.enabled) return "Désactivé dans la configuration ([enrich] enabled)";
    if (j.running) return `En cours · ${formatCount(j.done + j.failed)} / ${formatCount(j.total || 0)}${waits(j)}`;
    const found = Object.entries(j.coverage?.found || {});
    const total = found.reduce((sum, [, n]) => sum + n, 0);
    const how = found.map(([m, n]) => `${formatCount(n)} par ${METHODS[m] || m}`).join(", ");
    const left = j.coverage?.untried || 0;
    return [
      total ? `${counted(total, "titre complété", "titres complétés")}${how ? ` (${how})` : ""}` : "",
      left ? `${formatCount(left)} à demander` : "",
    ].filter(Boolean).join(" · ") || "À jour";
  }
  function analysisLine(j, p) {
    if (!p) return "";
    if (j?.running) return `En cours · ${formatCount(j.scanned)} / ${formatCount(j.total)}${waits(j)}`;
    return p.todo ? `${counted(p.todo, "titre")} à analyser` : "À jour";
  }
  $: rows = [
    { id: "files", name: "Mise à niveau des fichiers", line: filesLine(files), job: files, label: "mise à niveau" },
    { id: "facts", name: "Compléter avec MusicBrainz", line: factsLine(facts), job: facts, label: "faits" },
    { id: "analysis", name: "Analyse de la bibliothèque", line: analysisLine(analysis, plan), job: analysis, label: "analyse" },
  ];
</script>

<section class="card">
  <h2>Travaux de nuit</h2>
  <Hold name="s.night" ready={!!schedule || !!failed}>
    {#if !schedule}
      {#if failed}
        <LoadFailed inline error={failed} notFound="L'état des travaux n'a pas pu être lu." on:retry={() => poll.now()} />
      {/if}
    {:else}
      <div in:fadeIn>
        <button class="toggle" role="switch" aria-checked={schedule.enabled} on:click={() => save({ enabled: !schedule.enabled })}>
          <span class="tg-txt"><span class="tg-title">Chaque nuit</span></span>
          <span class="sw" class:on={schedule.enabled}><span class="knob"></span></span>
        </button>
        <div class="when" class:dim={!schedule.enabled}>
          <label>
            <span>Heure de début</span>
            <input
              type="time"
              value={schedule.at}
              disabled={!schedule.enabled}
              on:change={(e) => e.currentTarget.value && save({ at: e.currentTarget.value })}
            />
          </label>
          <ValueSlider
            title="Durée maximale"
            values={HOURS}
            value={schedule.hours}
            text={(h) => `${h} h`}
            disabled={!schedule.enabled}
            on:pick={(e) => save({ hours: e.detail })}
          />
        </div>
        <ul>
          {#each rows as r (r.id)}
            <li>
              <span class="name">{r.name}</span>
              <span class="said muted" aria-live="polite">{r.line}</span>
              {#if r.job?.error}<span class="said bad">{r.job.error}</span>{/if}
              <JobFailures job={r.job} label={r.label} />
            </li>
          {/each}
        </ul>
      </div>
    {/if}
  </Hold>
</section>

<style>
  .when {
    display: grid;
    gap: 14px;
    margin: 14px 0 18px;
    transition: opacity var(--dur-fast) var(--ease-standard);
  }
  .when.dim {
    opacity: 0.5;
  }
  label {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    font-weight: 600;
  }
  input[type="time"] {
    min-height: 44px;
    padding: 0 12px;
    border: 1px solid var(--ln);
    border-radius: 10px;
    background: var(--bg);
    color: var(--tx);
    font: inherit;
    font-variant-numeric: tabular-nums;
  }
  ul {
    list-style: none;
    margin: 0;
    padding: 0;
    border-top: 1px solid var(--ln);
  }
  li {
    display: flex;
    flex-direction: column;
    gap: 3px;
    padding: 13px 0;
  }
  li + li {
    border-top: 1px solid var(--ln);
  }
  li:last-child {
    padding-bottom: 0;
  }
  .name {
    font-weight: 600;
  }
  .said {
    min-height: 1.4em;
    font-size: 0.84rem;
    line-height: 1.4;
    font-variant-numeric: tabular-nums;
    overflow-wrap: anywhere;
  }
  .bad {
    color: var(--danger);
  }
</style>
