// Audit (slice webroutes03): Réglages, the show page, the public playlist page
// and the build config.
//
// The pure rules are imported; what lives inside a Svelte component is read
// from the component's SOURCE, the way test/audit-player.test.mjs does it.
// Every case here was written against the code before the fix and failed.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = (rel) => readFileSync(new URL(`../${rel}`, import.meta.url), "utf8");
const SHOW = src("src/routes/Show.svelte");
const SETTINGS = src("src/routes/Settings.svelte");
const SHARED = src("src/routes/SharedPlaylist.svelte");
const VITE = src("vite.config.js");

/** The source of `function name(…) {…}` in `text` ("" when it is not there). */
function fn(text, name) {
  const m = new RegExp(`\\n  (async )?function ${name}\\(`).exec(text);
  if (!m) return "";
  const start = m.index + 1;
  let i = text.indexOf("(", start);
  let depth = 0;
  for (; i < text.length; i++) {
    if (text[i] === "(") depth++;
    else if (text[i] === ")" && --depth === 0) break;
  }
  i = text.indexOf("{", i);
  depth = 0;
  for (; i < text.length; i++) {
    if (text[i] === "{") depth++;
    else if (text[i] === "}" && --depth === 0) return text.slice(start, i + 1);
  }
  return "";
}

const eps = (from, to, extra = {}) =>
  Array.from({ length: to - from + 1 }, (_, k) => ({ id: `e${from + k}`, title: `E${from + k}`, ...extra }));

test("show poll: the first page refreshes the list, it does not replace it", async () => {
  const { mergeShowPoll } = await import("../src/lib/showmerge.js").catch(() => ({}));
  assert.equal(typeof mergeShowPoll, "function", "lib/showmerge.js#mergeShowPoll");
  const onScreen = { id: "s", archived_count: 3, episode_count: 150, episodes: eps(1, 150) };
  const page1 = {
    id: "s",
    archived_count: 9,
    episode_count: 150,
    episodes: eps(1, 50, { transcript: { status: "ready" } }),
  };
  const out = mergeShowPoll(onScreen, page1);
  assert.equal(out.episodes.length, 150, "the 100 rows loaded with « Charger plus » stay");
  assert.deepEqual(out.episodes.map((e) => e.id), onScreen.episodes.map((e) => e.id), "same order");
  assert.equal(out.archived_count, 9, "the show's own fields are the fresh ones");
  assert.equal(out.episodes[0].transcript.status, "ready", "a listed episode is refreshed");
  assert.equal(out.episodes[149].transcript, undefined, "an episode beyond the page is kept as it was");
});

test("show poll: an episode published meanwhile goes to the head, once", async () => {
  const { mergeShowPoll } = await import("../src/lib/showmerge.js").catch(() => ({}));
  assert.equal(typeof mergeShowPoll, "function");
  const onScreen = { id: "s", episodes: eps(1, 60) };
  const page1 = { id: "s", episodes: [{ id: "new" }, ...eps(1, 49)] };
  const out = mergeShowPoll(onScreen, page1);
  assert.equal(out.episodes.length, 61);
  assert.equal(out.episodes[0].id, "new");
  assert.equal(new Set(out.episodes.map((e) => e.id)).size, 61, "no duplicate key");
  assert.equal(mergeShowPoll(null, page1), page1, "nothing on screen: the answer itself");
});

test("show poll: an older episode that slides into the page keeps its place", async () => {
  const { mergeShowPoll } = await import("../src/lib/showmerge.js");
  // e2 left the show: the first page now ends with e51, not listed yet.
  const out = mergeShowPoll({ id: "s", episodes: eps(1, 50) }, { id: "s", episodes: [...eps(1, 1), ...eps(3, 51)] });
  assert.deepEqual(out.episodes.map((e) => e.id), eps(1, 51).map((e) => e.id));
});

test("show page: the poll merges, checks it is still wanted, and never doubles", () => {
  const poll = fn(SHOW, "pollArchive");
  assert.ok(poll, "pollArchive");
  assert.match(poll, /mergeShowPoll\(/, "the poll merges the page into the list");
  assert.doesNotMatch(poll, /\n\s*data = r;/, "never a wholesale replacement");
  assert.match(poll, /if \(!alive/, "an answer landing after the page was left arms nothing");
  assert.match(fn(SHOW, "watchTranscript"), /polling/, "no second timer while a poll is in flight");
  assert.match(fn(SHOW, "watchArchive"), /polling/, "no second timer while a poll is in flight");
});

test("show page: counts the show's episodes and downloads past the first page", () => {
  assert.match(SHOW, /showEpisodeCount\(data, episodes\.length\)/, "the header counts the whole show");
  const dl = fn(SHOW, "downloadAll");
  assert.match(dl, /cursor/, "« Tout télécharger » follows the cursor");
  assert.match(dl, /api\.podcast\(/, "…page by page");
});

test("show page: calls made after the load name the show by its row id", () => {
  assert.doesNotMatch(SHOW, /unsubscribePodcast\(id\)/);
  assert.doesNotMatch(fn(SHOW, "load"), /loadShowMarkers\(pid\)/);
  const more = fn(SHOW, "loadMoreEpisodes");
  assert.match(more, /loadSeq/, "a page of another show is dropped");
});

test("public playlist: rows are keyed by position (a title can be there twice)", () => {
  assert.doesNotMatch(SHARED, /\{#each visibleTracks as t \(t\.mid\)\}/);
  assert.match(SHARED, /\{#each visibleTracks as t, i \(i\)\}/);
});

test("settings: the archive poller stops with the page", async () => {
  for (const name of ["pollJob"]) {
    const body = fn(SETTINGS, name);
    assert.ok(body, name);
    // Run the REAL loop against a server that never finishes, then leave.
    let calls = 0;
    const env = { alive: true, toasts: [] };
    const run = new Function(
      "env",
      `let job = null, mig = null, jobPolling = false, migPolling = false;
       const api = { archiveStatus: async () => (env.calls(), { running: true }),
                     archiveMigrateStatus: async () => (env.calls(), { running: true }) };
       const toasts = { push: (m) => env.toasts.push(m) };
       const loadStorage = () => {};
       const pause = () => new Promise((r) => setTimeout(r, 1));
       const setTimeout_ = setTimeout;
       let alive = true; env.leave = () => (alive = false);
       ${body.replace(/await new Promise\(\(r\) => setTimeout\(r, \d+\)\);/, "await pause();")}
       return ${name}();`,
    );
    env.calls = () => {
      calls++;
      if (calls === 3) env.leave();
      if (calls > 20) throw new Error("the loop outlived the page");
    };
    await run(env);
    assert.ok(calls <= 4, `${name}: ${calls} requests after the page was left at the third`);
    assert.deepEqual(env.toasts, [], "no end-of-job toast from a page that is gone");
  }
});

test("settings: emptying the quota field neither removes the card nor saves « illimité »", () => {
  assert.doesNotMatch(SETTINGS, /&& quotaGb !== null\}/, "the bound value is not the loaded flag");
  const save = fn(SETTINGS, "saveQuota");
  let sent = null;
  const toasts = [];
  const run = new Function(
    "env",
    `let quotaGb = env.value, quotaSaving = false;
     const api = { setSettings: async (b) => ((env.sent = b), { upload_quota_gb: b.upload_quota_gb }) };
     const toasts = { push: (m, k) => env.toasts.push([m, k]) };
     ${save}
     return saveQuota();`,
  );
  const env = { value: null, toasts, set sent(v) { sent = v; } };
  return run(env).then(() => {
    assert.equal(sent, null, "an empty field sends nothing");
    assert.equal(toasts[0]?.[1], "error");
  });
});

test("settings: a failed load on Serveur / Découverte is shown with « Réessayer »", () => {
  for (const name of ["loadRules", "loadStorage", "loadReleases", "loadArchive"]) {
    assert.doesNotMatch(fn(SETTINGS, name), /catch \{\s*(\/\*[^*]*\*\/)?\s*(\w+ = null;)?\s*\}/, `${name} keeps its error`);
  }
  assert.match(SETTINGS, /<LoadFailed error=\{serverError\} inline on:retry=\{retryServer\}/);
  assert.match(SETTINGS, /<LoadFailed error=\{relError\} inline on:retry=\{loadReleases\}/);
});

test("settings: a refused Nouveautés value is put back, a check that fails says so", () => {
  const save = fn(SETTINGS, "saveReleases");
  assert.match(save, /restore/, "the control is put back to the stored value");
  assert.match(save, /"error"\)/, "the refusal is an error toast");
  assert.doesNotMatch(fn(SETTINGS, "checkReleases"), /catch \{\s*return;\s*\}/, "a failed check is not silent");
  assert.doesNotMatch(fn(SETTINGS, "checkReleases"), /setInterval\(/, "no overlapping interval");
  assert.match(fn(SETTINGS, "loadReleases"), /watchReleases\(\)/, "a check already running is followed");
});

test("settings: lazy cards have a failure branch; no double read of the downloads", () => {
  const awaits = SETTINGS.match(/\{#await [^}]*import\([^}]*\}/g) || [];
  assert.ok(awaits.length >= 2);
  const catches = SETTINGS.match(/\{:catch /g) || [];
  assert.equal(catches.length, awaits.length, "every {#await import()} has a {:catch}");
  assert.doesNotMatch(SETTINGS, /onMount\(refresh\);/, "the reactive statement already reads once");
  const server = /tab === "server" && !loaded\.server\) \{([\s\S]*?)\} else if/.exec(SETTINGS)?.[1] || "";
  assert.doesNotMatch(server, /loadReleases\(\)/, "Serveur no longer asks for the releases settings");
});

test("build: no manifest after a failed build; theme-boot.js is precompressed", () => {
  assert.match(VITE, /closeBundle\(error\)/, "the hook reads Rollup's error");
  assert.match(VITE, /if \(error \|\| !assets\.length\) return;/);
  assert.match(VITE, /"theme-boot\.js"/, "the blocking pre-paint script gets its .br/.gz");
});
