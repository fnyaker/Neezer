// Explorer (the search), the home and the Nouveautés, as the SPA does them (the
// reference), recorded by test/wire/run.mjs. The native half:
// mobile/rust/crates/nz-core/tests/wire_search.rs.
//
// Inventory: docs/parity/03-search-browse-home.md (the row ids in each `web`).
// Seed (run.mjs SEED) plus `--releases 8` where the Nouveautés are read: eight
// recent releases of the artists the bench account follows.
//
// The SPA boots on the home (`#/`), so the boot already read it once: every
// action here starts where its screen is NOT open yet, and ends on the
// response its gesture causes (an event, never a sleep), then run.mjs lets the
// page go quiet.
//
// `unordered`: the home fires its reads in the same tick (`Home.svelte#loadAll`)
// and the server logs each as its answer leaves, so their order on the log is
// the order the answers were READY, not a choice of either client (it changed
// between two runs of the same build). Those contracts compare the requests as
// a set; a chained read (`/discover/prefs` THEN `/recommend`) stays visible in
// what is in the set.

/** The request the action ends on: an event, never a sleep. */
const answered = (page, method, path) =>
  page.waitForResponse(
    (r) => {
      if (r.request().method() !== method) return false;
      const p = new URL(r.url()).pathname;
      return path instanceof RegExp ? path.test(p) : p === path;
    },
    { timeout: 20000 },
  );

/** The search box (Search.svelte's `input[type=search]`). */
const box = (page) => page.getByRole("searchbox", { name: /^Rechercher/ });

/** A nav entry of the sidebar (Sidebar.svelte), as a person clicks it. */
const nav = (page, name) => page.locator(".nav a").filter({ hasText: name }).first();

/** Explorer, open and empty: its style tiles read (`ExplorerStyles`). */
async function openExplorer(page) {
  const styles = answered(page, "GET", "/api/explorer/styles");
  await nav(page, "Explorer").click();
  await box(page).waitFor();
  await styles.catch(() => {});
}

/** A term typed key by key at a quick typist's pace (60 ms a key, inside the
 *  280 ms debounce): ONE settled query. */
async function typeTerm(page, term) {
  const sent = answered(page, "GET", "/api/search");
  await box(page).pressSequentially(term, { delay: 60 });
  await sent;
}

const TERM = "nuit";

// The covers a list paints are the screen's (Cover.svelte, the native image
// loader), each platform loads them its own way: the contracts are the reads.
const ignore = ["/api/cover/"];

/** What the home reads when it is walked back to: its own contracts hold it. */
const HOME = ["/api/recommend", "/api/discover/", "/api/flow/", "/api/releases", "/api/me/", "/api/moods"];

export const actions = [
  {
    // S2: a word typed in the box → 280 ms after the last key, ONE
    // `GET /api/search?q=<term>` (Search.svelte#onInput → run).
    name: "type",
    web: "webapp/src/routes/Search.svelte:427 onInput (280 ms) → run → api.search",
    ignore,
    setup: ({ page }) => openExplorer(page),
    async run({ page }) {
      await typeTerm(page, TERM);
    },
  },
  {
    // S2: ONE character is a search on the web (`run` only refuses an empty
    // term): `GET /api/search?q=n`.
    name: "one-letter",
    web: "webapp/src/routes/Search.svelte:427 onInput → run (any non-empty term)",
    ignore,
    setup: ({ page }) => openExplorer(page),
    async run({ page }) {
      await typeTerm(page, "n");
    },
  },
  {
    // S3: Enter on a term whose answer is on screen.
    name: "enter-again",
    web: "webapp/src/routes/Search.svelte:361 onKey (Enter)",
    ignore,
    async setup({ page }) {
      await openExplorer(page);
      await typeTerm(page, TERM);
    },
    async run({ page }) {
      await box(page).press("Enter");
    },
  },
  {
    // S16: back to a finished search from the album it opened: the screen is
    // restored from memory (lib/nav.js#recallScreen) and asks nothing.
    name: "return",
    web: "webapp/src/routes/Search.svelte:594 onMount (restoredNeedsSearch)",
    ignore,
    async setup({ page }) {
      await openExplorer(page);
      await typeTerm(page, TERM);
      await nav(page, "Accueil").click();
      await answered(page, "GET", "/api/recommend").catch(() => {});
    },
    async run({ page }) {
      await page.goBack();
      await box(page).waitFor();
    },
  },
  {
    // H1-H4: the home opened for the FIRST time in this page's life (a fresh
    // document on the Library): the four sections, the prefs then « Pour toi »,
    // the Récap years and the style chips.
    name: "home-cold",
    web: "webapp/src/routes/Home.svelte:178 loadAll + StylePicker.svelte:80 loadStyleRows",
    ignore,
    unordered: true,
    async setup({ page, base }) {
      // A first launch: nothing in the browser's HTTP cache either (the boot
      // read the home once, and its ETags would be revalidated), the way a
      // phone starts with no validator in memory (nz-api `validators.rs`).
      const cdp = await page.context().newCDPSession(page);
      await cdp.send("Network.clearBrowserCache");
      await page.goto(base + "/app/#/library");
      await page.reload();
      await page.getByRole("heading", { level: 1 }).first().waitFor();
    },
    async run({ page }) {
      const reco = answered(page, "GET", "/api/recommend");
      await nav(page, "Accueil").click();
      await reco;
    },
  },
  {
    // H1-H4: the home opened AGAIN in the same session: the prefs (once per
    // page, discovery.js#loadDiscovery), the Récap years (10 min,
    // recapyears.js) and the style chips (once, StylePicker#loadStyleRows) are
    // not asked again.
    name: "home-reopen",
    web: "webapp/src/routes/Home.svelte:178 loadAll (second mount)",
    ignore,
    unordered: true,
    async setup({ page }) {
      await nav(page, "Explorer").click();
      await box(page).waitFor();
    },
    async run({ page }) {
      const reco = answered(page, "GET", "/api/recommend");
      await nav(page, "Accueil").click();
      await reco;
    },
  },
  {
    // N1: « Tout afficher » of the home's Nouveautés: the feed (`GET`), then
    // `POST /releases/seen` because it carried an unseen badge.
    name: "releases-open",
    web: "webapp/src/routes/Releases.svelte:277 onMount → loadReleasesFeed",
    ignore,
    server: ["--releases", "8"],
    async run({ page }) {
      const read = answered(page, "GET", "/api/releases");
      await page.getByRole("link", { name: "Tout afficher" }).first().click();
      await read;
    },
  },
  {
    // N1: Nouveautés opened again within FEED_FRESH_MS (5 min): the feed in
    // memory is the page, nothing is asked.
    name: "releases-reopen",
    web: "webapp/src/routes/Releases.svelte:277 onMount (feed younger than FEED_FRESH_MS)",
    ignore,
    server: ["--releases", "8"],
    async setup({ page }) {
      const read = answered(page, "GET", "/api/releases");
      await page.getByRole("link", { name: "Tout afficher" }).first().click();
      await read;
      await page.getByRole("heading", { level: 1 }).first().waitFor();
      await nav(page, "Accueil").click();
      await answered(page, "GET", "/api/recommend").catch(() => {});
    },
    async run({ page }) {
      await page.getByRole("link", { name: "Tout afficher" }).first().click();
      await page.getByRole("heading", { level: 1 }).first().waitFor();
    },
  },
  {
    // N2: a shelf of the Nouveautés (« Tes artistes »): built from the feed in
    // memory, nothing asked.
    name: "release-shelf",
    web: "webapp/src/routes/ReleaseShelf.svelte:58 load (feed in memory; ReleaseCard.svelte's door)",
    ignore,
    server: ["--releases", "8"],
    async setup({ page }) {
      const read = answered(page, "GET", "/api/releases");
      await page.getByRole("link", { name: "Tout afficher" }).first().click();
      await read;
    },
    async run({ page }) {
      await page.locator("a[href='#/releases/artists'], a[href='#/releases/discovery']").first().click();
      await page.waitForURL(/#\/releases\/(artists|discovery)$/);
      await page.getByRole("heading", { level: 1 }).first().waitFor();
    },
  },
  {
    // H6: a stop of the hero's discovery panel (DiscoverySlider.svelte, « Exploration »
    // = `s.from + 0.125` = 0.625): 450 ms after the tap (SETTLE_MS) the level is
    // saved (`PUT /discover/prefs {level}`, fire-and-forget) and « Pour toi » is
    // read again at it (`GET /recommend?d=0.63`, `toFixed(2)`) — the same tick.
    name: "discovery-level",
    web: "webapp/src/lib/discovery.js:84 settle (PUT) + Home.svelte:224 onDiscoverySettled → loadReco",
    ignore,
    unordered: true,
    async setup({ page }) {
      await page.locator("button.tune").click();
      await page.getByRole("button", { name: "Exploration", exact: true }).waitFor();
    },
    async run({ page }) {
      const reco = answered(page, "GET", "/api/recommend");
      await page.getByRole("button", { name: "Exploration", exact: true }).click();
      await reco;
    },
  },
  {
    // H9: « Lancer le Flow » (HomeHero.svelte): ONE `POST /flow/next`, n=3 — the
    // two titles queued and the reserve (flow.js#startFlow). What the player
    // then streams is the playback zone's (ignored here).
    name: "flow-start",
    web: "webapp/src/lib/flow.js:261 startFlow (HomeHero.svelte:34 « Lancer le Flow »)",
    ignore: [...ignore, "/api/stream/", "/api/gains", "/api/audio/", "/api/track/", "/api/lyrics/", "/api/now", "/api/listen", "/api/scrobble", "/api/analysis", "/rest/"],
    async run({ page }) {
      const pick = answered(page, "POST", "/api/flow/next");
      await page.getByRole("button", { name: "Lancer le Flow" }).click();
      await pick;
    },
  },
  {
    // S1/B1: Explorer opened from the home, its box empty: the style tiles
    // (`ExplorerStyles.svelte#loadStyles`, `GET /explorer/styles`).
    name: "explorer-open",
    web: "webapp/src/components/ExplorerStyles.svelte:341 loadStyles (Search.svelte's landing)",
    ignore,
    async run({ page }) {
      await openExplorer(page);
    },
  },
  {
    // S12, podcasts [43]: Explorer opened by a MEMBER asks once whether a
    // transcript is ready (`$transcribeStatus.state === "idle"`); opened again,
    // it does not. An administrator is never asked for.
    name: "member-explorer-twice",
    web: "webapp/src/routes/Search.svelte:631 onMount → lib/transcript.js loadTranscribeStatus",
    server: ["--podcasts", "--plain-bench"],
    ignore: [...ignore, "/api/explorer/", ...HOME],
    async run({ page }) {
      const status = answered(page, "GET", "/api/transcribe/status");
      await openExplorer(page);
      await status;
      await nav(page, "Accueil").click();
      await box(page).waitFor({ state: "detached" });
      await nav(page, "Explorer").click();
      await box(page).waitFor();
    },
  },
  {
    // S10, podcasts [44]: a member's « Podcasts » chip, then a word: 300 ms
    // after the last key ONE `GET /api/transcripts/search?q=&limit=20`, and no
    // catalogue search.
    name: "passages",
    web: "webapp/src/routes/Search.svelte:512 runTranscriptSearch → api.searchTranscripts",
    server: ["--podcasts", "--plain-bench"],
    ignore,
    async setup({ page }) {
      const status = answered(page, "GET", "/api/transcribe/status");
      await openExplorer(page);
      await status;
      await page.getByRole("button", { name: /^Chercher dans les titres des émissions/ }).click();
    },
    async run({ page }) {
      const sent = answered(page, "GET", "/api/transcripts/search");
      await box(page).fill("mémoire");
      await sent;
    },
  },
];
