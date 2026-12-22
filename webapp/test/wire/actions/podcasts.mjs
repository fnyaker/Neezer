// The podcast screens (routes/Podcasts.svelte, routes/Show.svelte, the chapter
// list), as the SPA does them (the reference), recorded by test/wire/run.mjs.
// The native half: mobile/rust/crates/nz-core/tests/wire_podcasts.rs.
//
// Inventory: docs/parity/05-podcasts.md (the row numbers in each `web`).
// Seed (run.mjs SEED) plus `--podcasts` (tools/perf_api.py#seed_podcasts):
// « Les Histoires de Neezer » (ids.podcast.show), 8 archived episodes, the
// first with 3 chapters and a ready transcript (ids.podcast.ready), the second
// with 100 chapters, the third transcribing (ids.podcast.running), the fourth
// failed. bench is an admin, so the show page offers every switch.
//
// Each `run` ends on the response its gesture causes (an event, never a
// sleep), then run.mjs lets the page go quiet (1.5 s). The show page's own
// transcription watch (`watchTranscript`, 15 s, armed on open because the
// third episode is running) fires after that: it is its own action
// (`show-transcript-watch`), waited for by name.

import { silence } from "../../harness.mjs";

const server = ["--podcasts"];
// Short enough to be buffered whole: an open media request is never quiet.
const SILENCE = silence(120);
// Covers are the SCREEN's (Cover.svelte's retry, the native image loader).
const ignore = ["/api/cover/", "/api/podcast/cover/"];

/** The request the action ends on: an event, never a sleep. */
const answered = (page, method, path, timeout = 20000) =>
  page.waitForResponse(
    (r) => {
      if (r.request().method() !== method) return false;
      const p = new URL(r.url()).pathname;
      return path instanceof RegExp ? path.test(p) : p === path;
    },
    { timeout },
  );

/** The show page, painted, its markers in. */
async function openShow(page, base, id) {
  const markers = answered(page, "GET", `/api/podcast/${id}/markers`);
  await page.goto(`${base}/app/#/podcast/${id}`);
  await page.getByRole("heading", { level: 1, name: "Les Histoires de Neezer" }).waitFor();
  await markers;
}

/** The show's « … », then its settings sheet (archiving, transcription, export). */
async function openMore(page) {
  await page.locator(".actions").getByRole("button", { name: "Plus d'actions" }).click();
}
async function openSettings(page) {
  await openMore(page);
  await page.getByRole("menuitem", { name: "Réglages de l'émission" }).click();
}

/** An episode's transcript open in the player's « À propos » panel: playing it
 *  is the web's only door (the bench has no audio: silence is served here). The
 *  show page is left first: its own 15 s re-read is row 18's contract. */
async function openTranscriptPanel(page, base, ids, row) {
  await page.route("**/api/stream/**", (route) =>
    route.fulfill({ status: 200, body: SILENCE, headers: { "Content-Type": "audio/wav" } }),
  );
  await openShow(page, base, ids.podcast.show);
  await page.locator(".episodes li").nth(row).locator(".pl").click();
  await page.goto(`${base}/app/#/podcasts`);
  await page.locator("footer.player .now").click();
  await page.locator(".d .tabs button", { hasText: "À propos" }).click();
}

// What PLAYING asks (the stream, what comes next, the position, the queue published, the
// silence bounds): the panel's own requests are the contract.
const playing = [
  ...ignore,
  "/api/stream/",
  "/api/download", // the next titles, archived ahead
  "/api/track/",
  "/api/podcast/progress",
  "/api/remote/",
  "/api/transcribe/settings",
  "/api/scrobble",
];

export const actions = [
  {
    // [1] « Mes podcasts »: `load()` on mount → ONE `GET /api/podcasts`.
    name: "open-list",
    web: "webapp/src/routes/Podcasts.svelte:34 load → api.podcasts()",
    server,
    ignore,
    async run({ page, base }) {
      const read = answered(page, "GET", "/api/podcasts");
      await page.goto(`${base}/app/#/podcasts`);
      await read;
      await page.getByText("Les Histoires de Neezer").first().waitFor();
    },
  },
  {
    // [2] One letter typed in the search field: 300 ms later, ONE
    // `GET /api/search/podcasts?q=h` (the bench has no Deezer: the answer is
    // a failure, the request is the contract).
    name: "search-one-letter",
    web: "webapp/src/routes/Podcasts.svelte:46 onInput → runSearch (any non-empty term)",
    server,
    ignore,
    async setup({ page, base }) {
      const read = answered(page, "GET", "/api/podcasts");
      await page.goto(`${base}/app/#/podcasts`);
      await read;
    },
    async run({ page }) {
      const sent = answered(page, "GET", "/api/search/podcasts");
      await page.getByPlaceholder("Nom du podcast ou lien Deezer…").pressSequentially("h");
      await sent;
    },
  },
  {
    // [6] A show opened: `GET /api/podcast/<id>?limit=50`, then (once it
    // answered) `GET /api/podcast/<row id>/markers`.
    name: "open-show",
    // `/transcribe/settings` is asked on mount, beside the page: their
    // answers leave in either order, so the contract is their set.
    unordered: true,
    web: "webapp/src/routes/Show.svelte:80 load → api.podcast(pid) → loadShowMarkers(r.id)",
    server,
    ignore,
    async run({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
  },
  {
    // [6] The page's GET refused (500, which `req` does not retry): ONE
    // request, no markers read, and the screen says why (LoadFailed).
    name: "open-show-failed",
    // `/transcribe/settings` is asked on mount, beside the page: their
    // answers leave in either order, so the contract is their set.
    unordered: true,
    web: "webapp/src/routes/Show.svelte:80 load (api.podcast throws: no loadShowMarkers)",
    server,
    ignore,
    async run({ page, base, ids, fault }) {
      const id = ids.podcast.show;
      fault({ m: "GET", p: `/api/podcast/${id}`, status: 500, when: "before" });
      await page.goto(`${base}/app/#/podcast/${id}`);
      await page.getByRole("button", { name: "Réessayer" }).waitFor({ timeout: 30000 });
    },
  },
  {
    // [9] « Archiver les nouveaux épisodes »: ONE
    // `POST /api/podcast/<id>/auto_archive {on}`. Every episode is archived
    // already, so nothing is queued and no archive poll starts.
    name: "auto-archive",
    web: "webapp/src/routes/Show.svelte:474 toggleAuto → api.setPodcastAutoArchive",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const sent = answered(page, "POST", `/api/podcast/${ids.podcast.show}/auto_archive`);
      await openSettings(page);
      await page.getByRole("switch", { name: /Archiver les nouveaux/ }).click();
      await sent;
    },
  },
  {
    // [5] « Se désabonner » confirmed: `DELETE /api/podcast/<id>` (no body),
    // then the library's Podcasts tab mounts and reads the list.
    name: "unsubscribe",
    web: "webapp/src/routes/Show.svelte:700 unsubscribe → push('/library/podcasts')",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const sent = answered(page, "DELETE", `/api/podcast/${ids.podcast.show}`);
      const list = answered(page, "GET", "/api/podcasts");
      await openMore(page);
      await page.getByRole("menuitem", { name: "Se désabonner" }).click();
      await page.getByRole("alertdialog").getByRole("button", { name: "Se désabonner" }).click();
      await sent;
      await list;
    },
  },
  {
    // [20] An episode's chapter chip: ONE `GET /api/podcast/episode/<id>/chapters`.
    name: "chapters",
    web: "webapp/src/routes/Show.svelte:678 toggleChapters → lib/chapters.js:84 loadChapters",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const read = answered(page, "GET", `/api/podcast/episode/${ids.podcast.chapters3}/chapters`);
      await page.locator(".chapters-chip").first().click();
      await read;
    },
  },
  {
    // [11] « Langue de l'émission » → Anglais: ONE
    // `POST /api/podcast/<id>/transcribe {language}`.
    name: "show-language",
    web: "webapp/src/routes/Show.svelte:220 setShowLanguage",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const sent = answered(page, "POST", `/api/podcast/${ids.podcast.show}/transcribe`);
      await openSettings(page);
      await page.getByLabel("Langue de l'émission").selectOption("en");
      await sent;
    },
  },
  {
    // [10] « Transcrire les nouveaux épisodes » on: ONE
    // `POST /api/podcast/<id>/transcribe {auto, backlog, language}`.
    name: "show-transcribe-on",
    web: "webapp/src/routes/Show.svelte:176 toggleShowTranscribe (on)",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const sent = answered(page, "POST", `/api/podcast/${ids.podcast.show}/transcribe`);
      await openSettings(page);
      await page.getByRole("switch", { name: /Transcrire les nouveaux/ }).click();
      await sent;
    },
  },
  {
    // [17] The running episode's « … · Arrêter » chip: ONE
    // `POST /api/podcast/episode/<id>/transcribe/stop {}`.
    name: "transcript-stop",
    web: "webapp/src/routes/Show.svelte:301 stopTranscript",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const sent = answered(page, "POST", `/api/podcast/episode/${ids.podcast.running}/transcribe/stop`);
      await page.locator(".tr-chip.stop").first().click();
      await sent;
    },
  },
  {
    // [14] « Rechercher dans le texte des épisodes… » + « mémoire »: 300 ms
    // after the last key, ONE `GET /api/podcast/<id>/transcript/search?q=&limit=50`.
    name: "show-search",
    web: "webapp/src/routes/Show.svelte:355 onSearchInput → runShowSearch",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page, ids }) {
      const sent = answered(page, "GET", `/api/podcast/${ids.podcast.show}/transcript/search`);
      await page.getByLabel("Rechercher dans les transcriptions de cette émission").fill("mémoire");
      await sent;
    },
  },
  {
    // An episode's « ⋯ » → « Marquer comme écouté »: ONE
    // `POST /api/podcast/progress {episode_id, position, duration, finished}`,
    // the body the player's own writes carry (`podcastProgress.js#pushToServer`).
    name: "mark-heard",
    web: "webapp/src/lib/trackmenu.js buildEpisodeMenu → podcastProgress.js markEpisodeFinished",
    server,
    ignore,
    async setup({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
    },
    async run({ page }) {
      const sent = answered(page, "POST", "/api/podcast/progress");
      await page.locator(".episodes li .emenu").first().click();
      await page.getByRole("menuitem", { name: "Marquer comme écouté" }).click();
      await sent;
    },
  },
  {
    // [18] The show page open while an episode transcribes: 15 s after the
    // open, ONE `GET /api/podcast/<id>?limit=50` (`watchTranscript`), merged.
    name: "show-transcript-watch",
    // `/transcribe/settings` is asked on mount, beside the page: their
    // answers leave in either order, so the contract is their set.
    unordered: true,
    web: "webapp/src/routes/Show.svelte:515 watchTranscript → pollArchive (TRANSCRIPT_POLL_MS)",
    server,
    ignore,
    async run({ page, base, ids }) {
      await openShow(page, base, ids.podcast.show);
      await answered(page, "GET", `/api/podcast/${ids.podcast.show}`, 25000);
    },
  },
  {
    // [33] The panel open on a running episode: every 10 s ONE
    // `GET …/transcript?offset=0&limit=1`.
    name: "panel-poll",
    web: "webapp/src/components/TranscriptPanel.svelte:435 poll (POLL_MS)",
    server,
    ignore: playing,
    async setup({ page, base, ids }) {
      await openTranscriptPanel(page, base, ids, 2);
      await page.getByText(/Transcription en cours — 42/).first().waitFor();
    },
    async run({ page, ids }) {
      await answered(page, "GET", `/api/podcast/episode/${ids.podcast.running}/transcript`);
    },
  },
  {
    // [37] « Changer la langue et relancer… » → Anglais → « Relancer »: ONE
    // `POST …/transcribe {force, language}`. « auto » is sent as "auto".
    name: "transcript-relaunch",
    web: "webapp/src/components/TranscriptPanel.svelte:880 performRelaunch",
    server,
    ignore: playing,
    async setup({ page, base, ids }) {
      await openTranscriptPanel(page, base, ids, 0);
      await page.locator(".side .chapter-row").first().waitFor();
      await page.locator(".side .seg-tabs button", { hasText: "Transcription" }).click();
      await page.locator(".side .seg").first().waitFor();
    },
    async run({ page, ids }) {
      const sent = answered(page, "POST", `/api/podcast/episode/${ids.podcast.ready}/transcribe`);
      await page.getByRole("button", { name: "Options de la transcription" }).click();
      await page.getByRole("menuitem", { name: /relancer/ }).click();
      await page.getByRole("group", { name: "Relancer la transcription" }).getByRole("button", { name: "Relancer", exact: true }).click();
      await sent;
    },
  },
];
