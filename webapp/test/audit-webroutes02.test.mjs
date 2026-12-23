// Audit (slice webroutes02): the onboarding's loads, the Récap's guard, the
// remote-control claim and the search's restored screen. Each function is
// taken out of its route by name and run against stand-ins (see
// audit-player.test.mjs for the method); every case failed before the fix.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const read = (name) => readFileSync(new URL(`../src/routes/${name}`, import.meta.url), "utf8");

function fn(src, name) {
  const m = new RegExp(`\\n  (async )?function ${name}\\(`).exec(src);
  if (!m) return "";
  const start = m.index + 1;
  let i = src.indexOf("(", start);
  let depth = 0;
  for (; i < src.length; i++) {
    if (src[i] === "(") depth++;
    else if (src[i] === ")" && --depth === 0) break;
  }
  i = src.indexOf("{", i);
  depth = 0;
  for (; i < src.length; i++) {
    if (src[i] === "{") depth++;
    else if (src[i] === "}" && --depth === 0) return src.slice(start, i + 1);
  }
  return "";
}
const tickAll = async (n = 8) => {
  for (let i = 0; i < n; i++) await new Promise((r) => setImmediate(r));
};

// -- Onboarding --------------------------------------------------------------
const OB = read("Onboarding.svelte");

function onboarding(env) {
  const names = ["rememberFeed", "seedLiked", "persistList", "onEmpty", "loadPage", "retryFeed",
    "buildGaveUp", "stopBuildWake", "waitVisible", "startBuildPoll"];
  const scope = `
    let { api, doc, timers } = env;
    const PAGE_FIRST = 36, PAGE_NEXT = 36, BUILD_TRIES = 15;
    let artists = [], next = "", feed = null, listError = null, feedAttempts = 0, loadingMore = false;
    let listSeq = 0, buildTimer = null, buildTries = 0, destroyed = false, likedIds = new Set();
    let actionError = null, record = null, buildWake = null;
    let taps = 0, tapped = new Map(), pendingIds = new Set();
    const likedAfter = (liked) => liked;
    const document = doc;
    const setTimeout = (f) => { timers.push(f); return timers.length; };
    const clearTimeout = () => {};
    const idOf = (a) => String(a.id), reconcilePage = (a, b) => [...a, ...b];
    const writeStore = () => {}, cacheList = (x) => x, accountName = () => "", finishToHome = () => {};
  `;
  const body = `${scope}\n${names.map((n) => fn(OB, n)).join("\n")}
    return { loadPage, retryFeed, startBuildPoll,
      state: () => ({ artists, loadingMore, listError, buildTries, buildTimer }) };`;
  return new Function("env", body)(env);
}

test("onboarding: « Réessayer » during a page load does not leave the list unable to load", async () => {
  const waiting = [];
  const api = {
    onboardingArtists: () => new Promise((resolve) => waiting.push(resolve)),
    onboardingFeedRetry: async () => ({}),
    onboardingState: async () => ({}),
  };
  const ob = onboarding({ api, doc: { visibilityState: "visible" }, timers: [] });
  ob.loadPage({ first: true }); // slow link: in flight
  ob.retryFeed(); // the person taps again
  await tickAll();
  assert.equal(waiting.length, 2, "the retry really asks for the page");
  waiting[0]({ items: [{ id: 1 }] }); // the superseded answer
  waiting[1]({ items: [{ id: 2 }, { id: 3 }] });
  await tickAll();
  const s = ob.state();
  assert.equal(s.loadingMore, false, "the flag is cleared: later pages can load");
  assert.deepEqual(s.artists.map((a) => a.id), [2, 3]);
});

test("onboarding: a selection still building after every try ends on a cause, not on placeholders", async () => {
  const timers = [];
  const api = {
    onboardingState: async () => ({ feed: { state: "building", building: true } }),
    onboardingArtists: async () => ({ items: [], building: true }),
  };
  const ob = onboarding({ api, doc: { visibilityState: "visible" }, timers });
  ob.startBuildPoll();
  for (let i = 0; i < 40 && timers.length; i++) {
    timers.shift()();
    await tickAll(3);
  }
  const s = ob.state();
  assert.equal(s.buildTries, 15);
  assert.ok(s.listError, "the screen gets an error to show with « Réessayer »");
});

test("onboarding: a hidden page stops asking and resumes when it is shown again", async () => {
  const timers = [];
  let asked = 0;
  const listeners = [];
  const doc = {
    visibilityState: "hidden",
    addEventListener: (_n, f) => listeners.push(f),
    removeEventListener: (_n, f) => listeners.splice(listeners.indexOf(f), 1),
  };
  const api = {
    onboardingState: async () => (asked++, { feed: { state: "building", building: true } }),
    onboardingArtists: async () => ({ items: [], building: true }),
  };
  const ob = onboarding({ api, doc, timers });
  ob.startBuildPoll();
  timers.shift()();
  await tickAll(3);
  assert.equal(asked, 0, "nothing is asked while hidden");
  assert.equal(listeners.length, 1, "it waits for the page to be shown");
  doc.visibilityState = "visible";
  listeners[0]();
  assert.equal(listeners.length, 0);
  timers.shift()();
  await tickAll(3);
  assert.equal(asked, 1, "the poll is back");
});

test("onboarding: a queued choice refused for good leaves the queue; a network failure keeps it", () => {
  const queueFailure = new Function(`${fn(OB, "queueFailure")}; return queueFailure;`)();
  assert.equal(queueFailure({ status: 404 }), "drop");
  assert.equal(queueFailure({ status: 400 }), "drop");
  assert.equal(queueFailure({ status: 409, body: { code: "onboarding_done" } }), "done");
  assert.equal(queueFailure({ status: 0, offline: true }), "retry");
  assert.equal(queueFailure({ status: 503 }), "retry");
  assert.equal(queueFailure({ status: 429 }), "retry");
});

// -- Récap -------------------------------------------------------------------
test("récap: the guards read after an await are cleared when the screen is left", () => {
  const src = read("Recap.svelte");
  const mount = /onMount\(\(\) => \{[\s\S]*?\n  \}\);/.exec(src)[0];
  assert.match(mount, /return \(\) => \{[\s\S]*mounted = false;/);
});

// -- RemoteClaim -------------------------------------------------------------
test("remote claim: only a 404 says the link is dead", () => {
  const src = read("RemoteClaim.svelte");
  const claimPhase = new Function(`${fn(src, "claimPhase")}; return claimPhase;`)();
  assert.equal(claimPhase({ status: 404 }), "invalid");
  assert.equal(claimPhase({ status: 429 }), "busy");
  assert.equal(claimPhase({ status: 502 }), "offline");
  assert.equal(claimPhase({ status: 0, offline: true }), "offline");
  assert.match(src, /phase === "busy"[\s\S]*Réessayer/);
});

// -- Search ------------------------------------------------------------------
test("search: a restored screen asks again only when its results do not answer its query", () => {
  const src = read("Search.svelte");
  const need = new Function(
    "playlistLink",
    `${fn(src, "restoredNeedsSearch")}; return restoredNeedsSearch;`,
  )((t) => (/^https?:/.test(t) ? { url: t } : null));
  assert.equal(need("daft punk", "daft"), true, "left before the answer: the previous term's results");
  assert.equal(need("daft punk", ""), true, "left on a failure or before any answer");
  assert.equal(need("daft punk", "daft punk"), false, "a complete screen costs no request");
  assert.equal(need("", ""), false);
  assert.equal(need("https://deezer.com/playlist/1", ""), false, "a pasted link is an import");
  // the answer's term is recorded once the whole answer is written, and remembered
  const run = fn(src, "run");
  assert.match(run, /results = \{ \.\.\.EMPTY, \.\.\.whole \};[^}]*\}\s*resultsFor = term;\s*\} catch/);
  assert.match(run, /resultsFor = "";\s*loadError = e;/);
  assert.match(src, /rememberScreen\(\{[^}]*resultsFor,/);
});

test("search: a failed main search is said even when the fallback has rows", () => {
  const src = read("Search.svelte");
  assert.match(src, /\{:else\}\s*\{#if loadError\}[\s\S]{0,400}<LoadFailed error=\{loadError\} inline/);
});

// -- Party -------------------------------------------------------------------
test("party: a request that failed is not « cette party n'existe plus »", async () => {
  const src = read("Party.svelte");
  const make = (peekParty, coreOk = true) =>
    new Function(
      "peekParty",
      "loadAppCore",
      `let phase = "loading", peek = null, id = "x";\n${fn(src, "open")}\nreturn { open, phase: () => phase };`,
    )(peekParty, () => (coreOk ? Promise.resolve({}) : Promise.reject(new Error("wasm"))));
  let p = make(async () => {
    throw new Error("network");
  });
  await p.open();
  assert.equal(p.phase(), "failed");
  p = make(async () => null);
  await p.open();
  assert.equal(p.phase(), "missing", "only the 404 is a verdict");
  p = make(async () => ({ host: "A" }), false);
  await p.open();
  assert.equal(p.phase(), "failed", "the app core that did not load is not an unsupported browser");
  p = make(async () => ({ host: "A" }));
  await p.open();
  assert.equal(p.phase(), "landing");
  assert.match(src, /phase === "failed"[\s\S]{0,400}on:click=\{open\}[\s\S]{0,80}Réessayer/);
});

// -- Library -----------------------------------------------------------------
test("library: a failed « Indisponibles » or « Téléchargés » read is a failure with a retry", () => {
  const src = read("Library.svelte");
  const loadGone = fn(src, "loadGone");
  assert.doesNotMatch(loadGone, /catch \{\s*gone = \[\];/, "a failure is not an empty list");
  assert.match(src, /<LoadFailed error=\{goneError\}[^>]*on:retry=\{retryGone\}/);
  assert.match(fn(src, "loadOffline"), /catch/);
  assert.match(src, /<LoadFailed error=\{offlineError\}[^>]*on:retry=\{retryOffline\}/);
  // the uploads list is asked when its leaf opens, not on every open of the library
  // (lot 4: the mount reads the playlists' store only; every leaf reads its own)
  const mount = /onMount\(\(\) => \{\n    userPlaylists\(\);[\s\S]*?\}\);/.exec(src)[0];
  assert.doesNotMatch(mount, /loadLocal\(\)|loadMyFavorites\(\)|loadUsage\(\)/);
  assert.match(src, /if \(tab === "local" && !localAsked\) loadLocal\(\);/);
});
