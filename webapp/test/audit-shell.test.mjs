// Audit (slice webroutes01): the shell (App.svelte, the service worker) and
// the Album / Artist / Genres / Home / Import screens.
//
// The pure rules are imported; what lives inside a Svelte component or the
// service worker is read from its SOURCE, the way test/audit-player.test.mjs
// does it. Every case here was written against the code before the fix and
// failed (AUDIT_SRC points the source checks at a copy of that code).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const ROOT = process.env.AUDIT_SRC ? new URL(`file://${process.env.AUDIT_SRC}/`) : new URL("../", import.meta.url);
const src = (rel) => readFileSync(new URL(rel, ROOT), "utf8");
const APP = src("src/App.svelte");
const GENRES = src("src/routes/Genres.svelte");
const ARTIST = src("src/routes/Artist.svelte");
const ALBUM = src("src/routes/Album.svelte");
const HOME = src("src/routes/Home.svelte");
const IMPORT = src("src/routes/Import.svelte");
const SW = src("public/sw.js");

/** The source of a top-level `function name(…) {…}` ("" when it is not there). */
function fn(text, name, indent = "  ") {
  const m = new RegExp(`\\n${indent}(async )?function ${name}\\(`).exec(text);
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

const key = (k, extra = {}) => ({ key: k, ctrlKey: false, metaKey: false, altKey: false, defaultPrevented: false, ...extra });

// -- 01 + 12: one rule for the global shortcuts -------------------------------

test("shortcuts: a key held with Ctrl, Cmd or Alt is the browser's, not the player's", async () => {
  const { playerShortcut } = await import("../src/lib/shortcuts.js");
  // Ctrl+R reloads: it used to cycle the (persisted) repeat mode on the way.
  assert.equal(playerShortcut(key("r", { ctrlKey: true })), null);
  assert.equal(playerShortcut(key("s", { ctrlKey: true })), null);
  assert.equal(playerShortcut(key("m", { metaKey: true })), null);
  assert.equal(playerShortcut(key(" ", { altKey: true })), null);
  assert.equal(playerShortcut(key("r", { altKey: true })), null);
});

test("shortcuts: the plain keys and Ctrl/Cmd+arrows still drive the player", async () => {
  const { playerShortcut } = await import("../src/lib/shortcuts.js");
  assert.equal(playerShortcut(key(" ")), "toggle");
  assert.equal(playerShortcut(key("m")), "toggleMute");
  assert.equal(playerShortcut(key("s")), "toggleShuffle");
  assert.equal(playerShortcut(key("r")), "cycleRepeat");
  assert.equal(playerShortcut(key("ArrowRight", { ctrlKey: true })), "skipNext");
  assert.equal(playerShortcut(key("ArrowLeft", { metaKey: true })), "prev");
  // A bare arrow scrolls or moves the caret; Ctrl+Alt+arrow is the system's.
  assert.equal(playerShortcut(key("ArrowRight")), null);
  assert.equal(playerShortcut(key("ArrowLeft", { ctrlKey: true, altKey: true })), null);
  assert.equal(playerShortcut(key("x")), null);
});

test("shortcuts: Shift+arrows jump 10 s inside the title, once per press", async () => {
  const { playerShortcut, seekTarget } = await import("../src/lib/shortcuts.js");
  assert.equal(playerShortcut(key("ArrowRight", { shiftKey: true })), "seekForward");
  assert.equal(playerShortcut(key("ArrowLeft", { shiftKey: true })), "seekBack");
  assert.equal(playerShortcut(key("ArrowRight", { shiftKey: true, repeat: true })), null);
  assert.equal(playerShortcut(key("ArrowRight", { shiftKey: true, ctrlKey: true })), "skipNext");
  assert.equal(playerShortcut(key("ArrowRight", { shiftKey: true, altKey: true })), null);
  assert.equal(seekTarget("seekForward", 30, 200), 40);
  assert.equal(seekTarget("seekBack", 4, 200), 0);
  assert.equal(seekTarget("seekForward", 195, 200), 199.75);
});

test("shortcuts: a key a screen consumed (preventDefault) never reaches the player", async () => {
  const { playerShortcut } = await import("../src/lib/shortcuts.js");
  // The genre studio: « s » skips a candidate, Espace previews it.
  assert.equal(playerShortcut(key("s", { defaultPrevented: true })), null);
  assert.equal(playerShortcut(key(" ", { defaultPrevented: true })), null);
});

test("shortcuts: the shell decides through playerShortcut, the studio listens first", () => {
  const onKey = fn(APP, "onKey");
  assert.match(onKey, /playerShortcut\(e\)/, "App.svelte#onKey uses lib/shortcuts.js");
  assert.doesNotMatch(onKey, /case "r"|case "s"/, "no second key table in the shell");
  // The shell's listener is mounted before a route's: only the capture phase
  // lets the studio answer (and preventDefault) before it.
  assert.match(GENRES, /<svelte:window on:keydown\|capture=\{onKey\}/);
  assert.match(fn(GENRES, "onKey"), /preventDefault\(\)/);
});

// -- 02 + 03: a lazy chunk that does not arrive -------------------------------

test("lazy chunk: the failure names its cause in the shape LoadFailed reads", async () => {
  const { chunkError } = await import("../src/lib/lazychunk.js");
  const offline = chunkError(new TypeError("Failed to fetch dynamically imported module"), false);
  assert.equal(offline.status, 0);
  assert.equal(offline.offline, true);
  const stale = chunkError(new TypeError("Failed to fetch dynamically imported module"), true);
  assert.equal(stale.status, undefined);
  assert.match(stale.message, /code de cet écran/);
  assert.match(stale.detail, /dynamically imported/);
});

test("lazy chunk: « Réessayer » re-imports once, then reloads into the staged build", async () => {
  const { retryPlan } = await import("../src/lib/lazychunk.js");
  assert.equal(retryPlan(0, true), "import");
  assert.equal(retryPlan(1, true), "reload");
  // Offline a reload brings nothing the import would not: keep trying in place.
  assert.equal(retryPlan(3, false), "import");
});

test("lazy chunk: a route whose import rejects resolves to the failure screen", async () => {
  const { lazyRoute, takeFailure } = await import("../src/lib/lazychunk.js");
  const Failed = { name: "Failed" };
  const Real = { default: { name: "Real" } };
  let calls = 0;
  const load = () => (++calls === 1 ? Promise.reject(new Error("boom")) : Promise.resolve(Real));
  const route = lazyRoute(load, Failed, () => true);
  assert.equal(await route(), Failed, "the router gets something to render");
  const f = takeFailure();
  assert.equal(f.load, load);
  assert.match(f.error.message, /code de cet écran/);
  assert.equal(takeFailure(), null, "read once");
  assert.equal(await route(), Real, "a later visit loads the screen normally");
  assert.equal(takeFailure(), null);
});

test("lazy chunk: no dynamic import of the shell is left without a failure path", () => {
  const routes = APP.match(/asyncComponent:[^\n]*/g) || [];
  assert.ok(routes.length >= 7, "the async routes are still there");
  for (const r of routes) assert.match(r, /lazyRoute\(/, r.trim());
  // `import(x).then(m => Screen = m.default)` with nothing after it left the
  // invitation, the party and the public playlist on « … » for ever.
  const bare = APP.match(/import\("\.\/(?:routes|components)\/[^"]+"\)\s*\.then\([^\n]*\);/g) || [];
  assert.deepEqual(bare, []);
  assert.match(APP, /screenFailure/);
  assert.match(APP, /<LoadFailed error=\{screenFailure\.error\}/);
});

// -- 05: a server error at boot is not « hors-ligne » ------------------------

test("boot: a 5xx with a saved session re-checks on a bounded backoff", async () => {
  const { failureDelay } = await import("../src/lib/pollbackoff.js");
  const waits = [1, 2, 3, 4, 5, 6].map((n) => failureDelay(n, 5000, 60000));
  assert.deepEqual(waits, [5000, 10000, 20000, 40000, 60000, 60000]);
  assert.match(APP, /armRevalidate\(/);
});

// -- 06 + 13: Artist / Album -------------------------------------------------

test("artist: a failed « Titres » load is an error with a retry, not an empty list", () => {
  const load = fn(ARTIST, "loadTracks");
  assert.ok(load, "Artist.svelte#loadTracks");
  assert.doesNotMatch(load, /catch[^}]*allTracks = \[\]/s);
  assert.match(load, /tracksError = /);
  assert.match(ARTIST, /\{#if tracksError\}\s*<LoadFailed error=\{tracksError\}[^>]*on:retry/);
  // The reactive loader must not re-fire on its own failure (a retry storm).
  assert.match(ARTIST, /\$: if \(tab === "tracks"[^\n]*!tracksError\) loadTracks/);
});

test("album, artist: a failed refresh over a painted copy ends the catalogue skeleton", () => {
  for (const [name, text] of [["Album", ALBUM], ["Artist", ARTIST]]) {
    const load = fn(text, "load");
    assert.ok(load, `${name}.svelte#load`);
    const tail = load.slice(load.lastIndexOf("} catch"));
    assert.match(tail, /onDeezer === null\) onDeezer = \[\]/, name);
  }
});

// -- 07: Genres --------------------------------------------------------------

test("genres: nothing is written, polled or toasted after the screen is left", () => {
  assert.match(GENRES, /let alive = true/);
  assert.match(GENRES, /onDestroy\(\(\) => \{[^}]*alive = false/s);
  for (const name of ["refresh", "watchShare", "watchRelabel"]) {
    assert.match(fn(GENRES, name), /if \(!alive\) return/, name);
  }
  // A share job started before the screen was opened is followed again.
  assert.match(GENRES, /genreShareStatus\(\)/);
});

// -- 09: Home ----------------------------------------------------------------

test("home: a section that failed with nothing to show is said, with its cause", () => {
  assert.doesNotMatch(HOME, /failures >= 3/, "no « three failures » threshold");
  const loadAll = fn(HOME, "loadAll");
  for (const s of ["releases", "artists", "reco", "moods"]) {
    assert.match(loadAll, new RegExp(`fail\\("${s}", e\\)`), s);
  }
  assert.match(HOME, /\{#if missing\}\s*<section[^>]*>\s*<LoadFailed inline error=\{loadError\}[^>]*on:retry=\{loadAll\}/);
  // « Ta bibliothèque est vide » is a statement about the library: only when
  // nothing failed.
  assert.match(HOME, /\{:else if empty\}/);
  assert.match(fn(HOME, "loadReco"), /catch \(e\)[\s\S]*toasts\.push/);
});

// -- 10 + 11: Import ---------------------------------------------------------

test("poll backoff: a failed status poll waits 2, 4, 8… 30 s and speaks at the second", async () => {
  const { failureDelay, shouldSay } = await import("../src/lib/pollbackoff.js");
  assert.deepEqual([1, 2, 3, 4, 5, 6, 50].map((n) => failureDelay(n)), [2000, 4000, 8000, 16000, 30000, 30000, 30000]);
  assert.equal(failureDelay(0), 2000);
  assert.equal(failureDelay(NaN), 2000);
  assert.equal(shouldSay(1), false);
  assert.equal(shouldSay(2), true);
});

test("import: the poll backs off, stops while hidden and says why", () => {
  const poll = fn(IMPORT, "poll");
  assert.doesNotMatch(poll, /schedule\(POLL_MS \* 3\)/);
  assert.match(poll, /schedule\(failureDelay\(pollFailures\)\)/);
  assert.match(poll, /document\.hidden\) return/);
  assert.match(poll, /pollFailures = 0/);
  assert.match(IMPORT, /Suivi interrompu : \{pollCause\}/);
  assert.match(IMPORT, /on:click=\{retryPoll\}>Réessayer/);
  assert.match(IMPORT, /on:visibilitychange=\{onVisible\}/);
});

test("import: « Enregistrer » follows the server's rule (any signed-in account)", () => {
  assert.doesNotMatch(IMPORT, /canKeep = \$isAdmin/);
  assert.match(IMPORT, /\$: canKeep = CAN_KEEP;/);
});

// -- 04: the service worker keeps the running build's chunks -----------------

test("service worker: staging a build deletes nothing the open page may ask for", () => {
  const stage = fn(SW, "stageBuild", "");
  assert.ok(stage, "sw.js#stageBuild");
  assert.doesNotMatch(stage, /prune\(|cache\.delete\(/);
  // The list is on disk before AND after the shell: wherever the worker is
  // stopped, the list covers the shell.
  const order = [...stage.matchAll(/writeKeep\(|cache\.put\(SHELL_KEY/g)].map((m) => m[0]);
  assert.deepEqual(order, ["writeKeep(", "cache.put(SHELL_KEY", "writeKeep("]);
});

test("service worker: old chunks go only when no other window is open", () => {
  const code = fn(SW, "staleAssets", "");
  assert.ok(code, "sw.js#staleAssets");
  const staleAssets = new Function(`${code}; return staleAssets;`)();
  const cached = ["/app/", "/app/icon-192.png", "/app/assets/index-OLD.js", "/app/assets/Settings-OLD.js", "/app/assets/index-NEW.js"];
  const keep = ["/app/assets/index-NEW.js", "/app/icon-192.png"];
  assert.deepEqual(staleAssets(cached, keep, 0), ["/app/assets/index-OLD.js", "/app/assets/Settings-OLD.js"]);
  // Another window may still be running the old build.
  assert.deepEqual(staleAssets(cached, keep, 1), []);
  // No list (a shell cached by an older worker): nothing is known stale.
  assert.deepEqual(staleAssets(cached, null, 0), []);
  assert.deepEqual(staleAssets(cached, [], 0), []);
  const prune = fn(SW, "pruneUnused", "");
  assert.match(prune, /includeUncontrolled: true/);
  assert.match(prune, /resultingClientId/);
  assert.match(SW, /request\.mode === "navigate"\) event\.waitUntil\(pruneUnused\(event\)\)/);
});
