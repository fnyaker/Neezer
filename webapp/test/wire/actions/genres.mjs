// The genre studio (routes/Genres.svelte, GenreTree.svelte, GenreLibrary.svelte,
// GenreBulkSheet.svelte) and the Récap's second visit, as the SPA does them (the reference), recorded
// by test/wire/run.mjs. The native half: nz-core/tests/wire_genres.rs.
//
// Inventory: docs/parity/08-party-remote-misc.md section 5 (the row numbers in
// each `web`), and Q4 for the Récap.
//
// `--seed-genre-scores` (tools/perf_api.py): « Hardtek », « Ambient » and
// « Techno » each worn by one title, and ONE untagged title with a vector — so
// the labelling queue holds a single candidate, and labelling it empties it.
// The genres are in the server's default tree.
//
// Each `run` ends on the response its gesture causes (an event, never a sleep).

const SCORES = ["--seed-genre-scores"];

/** The request the action ends on: an event, never a sleep. */
function answered(page, method, path) {
  return page.waitForResponse((r) => {
    if (r.request().method() !== method) return false;
    return new URL(r.url()).pathname === path;
  });
}

async function openStudio({ page, base }) {
  const ready = Promise.all([answered(page, "GET", "/api/genre/status"), answered(page, "GET", "/api/genre/candidates")]);
  await page.goto(base + "/app/#/genres");
  await ready;
}

const tab = (page, name) => page.locator("nav.tabs button.tab").filter({ hasText: name });

async function openTree(ctx) {
  await openStudio(ctx);
  const read = answered(ctx.page, "GET", "/api/genre/tree");
  await tab(ctx.page, "Arbre").click();
  await read;
}

/** One request of the setup, sent by the page itself (its session, its cookie). */
function send(page, method, path, body) {
  return page.evaluate(
    async ([m, p, b]) => {
      const res = await fetch("/api" + p, {
        method: m,
        headers: { "Content-Type": "application/json" },
        body: b === undefined ? undefined : JSON.stringify(b),
      });
      if (!res.ok) throw new Error(`${m} ${p}: ${res.status}`);
    },
    [method, path, body],
  );
}

/** « Banc » under « Techno »: a genre of the action's own, so no contract leans on the default tree's shape. */
async function ownGenre({ page }, parent = "Techno") {
  await send(page, "POST", "/genre/tags", { name: "Banc" });
  if (parent) await send(page, "POST", "/genre/tree/edge", { child: "Banc", parent, weight: 1 });
}

/** The row of « Banc », searched (a search shows the tree open). */
async function ownRow(page) {
  await page.getByPlaceholder("Chercher un genre (avec ses sous-genres)").fill("Banc");
  const row = page.locator('[role="treeitem"]').filter({ has: page.locator(".name", { hasText: /^Banc$/ }) });
  await row.hover();
  return row;
}

async function openOwnTree(ctx, parent) {
  await ownGenre(ctx, parent);
  await openTree(ctx);
}

/** A linear head of zeros over 8 numbers: float16 weights then biases, 2 labels. */
const HEAD = {
  labels: ["Hardtek", "Ambient"],
  weights: Buffer.alloc((2 * 8 + 2) * 2).toString("base64"),
  dim: 8,
  kind: "linear",
  hidden: 0,
  metrics: {},
};

/** The studio's *Modèle* tab with a model in service, its own relabel over. */
async function openModel(ctx) {
  await send(ctx.page, "PUT", "/genre/model", HEAD);
  await ctx.page.waitForFunction(async () => !(await (await fetch("/api/genre/relabel")).json()).running);
  await openStudio(ctx);
  await tab(ctx.page, "Modèle").click();
}

/** The same head at the width this server reads, so its file is importable here. */
const REAL_HEAD = { ...HEAD, dim: 3840, weights: Buffer.alloc((2 * 3840 + 2) * 2).toString("base64") };

/** The server's own model file, made while [head] was in service (or none). */
async function modelFile(page, head) {
  if (head) await send(page, "PUT", "/genre/model", head);
  await page.waitForFunction(async () => !(await (await fetch("/api/genre/relabel")).json()).running);
  const text = await page.evaluate(async () => (await fetch("/api/genre/share/export")).text());
  return { name: "banc.nsgenre.json", mimeType: "application/json", buffer: Buffer.from(text) };
}

async function openShare(ctx) {
  await openStudio(ctx);
  await tab(ctx.page, "Modèle").click();
  await ctx.page.getByRole("button", { name: "Importer un fichier" }).waitFor();
}

/** The file chosen, its review on screen. */
async function pickFile(page, file) {
  const read = answered(page, "POST", "/api/genre/share/preview");
  await page.locator('.share-actions input[type="file"]').setInputFiles(file);
  await read;
  await page.locator(".share-review").waitFor();
}

/** « Étiqueter Hardtek » reviewed in the sheet that just opened. */
async function reviewBulk(page) {
  const read = answered(page, "POST", "/api/genre/bulk/preview");
  await page.locator(".sheet .chip").filter({ hasText: /^\s*Hardtek\s*$/ }).click();
  await read;
}

export const actions = [
  {
    // [G1, G2, G9] The studio opened: five reads in one tick (`onMount`).
    name: "open",
    web: "webapp/src/routes/Genres.svelte:1043 onMount (refresh, watchRelabel, loadConstruction, share status, loadCandidates)",
    server: SCORES,
    unordered: true,
    ignore: ["/api/cover/"],
    run: openStudio,
  },
  {
    // [G2] The first proposed genre on the only candidate: one write, then the
    // queue is empty and is asked again, `last` = the genre just chosen.
    name: "label",
    web: "webapp/src/routes/Genres.svelte:270 label → loadCandidates",
    server: SCORES,
    ignore: ["/api/cover/", "/api/stream/"],
    setup: openStudio,
    async run({ page }) {
      const again = answered(page, "GET", "/api/genre/candidates");
      await page.locator(".picks .pick").first().click();
      await again;
    },
  },
  {
    // [G2] « Là où le modèle hésite »: `sort=active`.
    name: "sort-active",
    web: "webapp/src/routes/Genres.svelte:263 switchSort",
    server: SCORES,
    ignore: ["/api/cover/"],
    setup: openStudio,
    async run({ page }) {
      const again = answered(page, "GET", "/api/genre/candidates");
      await page.getByRole("tab", { name: "Là où le modèle hésite" }).click();
      await again;
    },
  },
  {
    // [G6] The *Arbre* tab: one read.
    name: "tree-open",
    web: "webapp/src/components/GenreTree.svelte:52 load",
    server: SCORES,
    setup: openStudio,
    async run({ page }) {
      const read = answered(page, "GET", "/api/genre/tree");
      await tab(page, "Arbre").click();
      await read;
    },
  },
  {
    // [G7] « Nouveau genre » under a parent: the genre, its link, the tree,
    // then the studio's vocabulary.
    name: "tree-create",
    web: "webapp/src/components/GenreTree.svelte:236 create → Genres.svelte on:change refresh",
    server: SCORES,
    setup: openTree,
    async run({ page }) {
      await page.getByRole("button", { name: "Nouveau genre" }).click();
      const form = page.locator("form.create");
      await form.getByPlaceholder("Nom du genre").fill("Banc");
      await form.getByLabel("Sous quel genre").selectOption("Techno");
      const status = answered(page, "GET", "/api/genre/status");
      await form.getByRole("button", { name: "Créer" }).click();
      await status;
    },
  },
  {
    // [G7] The same as a root: no link.
    name: "tree-create-root",
    web: "webapp/src/components/GenreTree.svelte:236 create",
    server: SCORES,
    setup: openTree,
    async run({ page }) {
      await page.getByRole("button", { name: "Nouveau genre" }).click();
      const form = page.locator("form.create");
      await form.getByPlaceholder("Nom du genre").fill("Banc");
      const status = answered(page, "GET", "/api/genre/status");
      await form.getByRole("button", { name: "Créer" }).click();
      await status;
    },
  },
  {
    // [G7] « Renommer ».
    name: "tree-rename",
    web: "webapp/src/components/GenreTree.svelte:212 rename",
    server: SCORES,
    setup: openOwnTree,
    async run({ page }) {
      const row = await ownRow(page);
      await row.getByTitle("Renommer").click();
      const dialog = page.getByRole("alertdialog");
      await dialog.getByRole("textbox").fill("Banc deux");
      const status = answered(page, "GET", "/api/genre/status");
      await dialog.getByRole("button", { name: "Renommer" }).click();
      await status;
    },
  },
  {
    // [G7] « Supprimer », confirmed.
    name: "tree-remove",
    web: "webapp/src/components/GenreTree.svelte:223 remove",
    server: SCORES,
    setup: openOwnTree,
    async run({ page }) {
      const row = await ownRow(page);
      await row.getByTitle("Supprimer").click();
      const status = answered(page, "GET", "/api/genre/status");
      await page.getByRole("alertdialog").getByRole("button", { name: "Supprimer" }).click();
      await status;
    },
  },
  {
    // [G7] « Ranger sous… » another genre: one write, from the row's own parent.
    name: "tree-move",
    web: "webapp/src/components/GenreTree.svelte:190 moveTo",
    server: SCORES,
    setup: openOwnTree,
    async run({ page }) {
      const row = await ownRow(page);
      await row.getByTitle("Ranger sous…").click();
      const picker = page.getByRole("dialog", { name: "Ranger Banc" });
      await picker.getByPlaceholder("Chercher un genre").fill("Ambient");
      const moved = answered(page, "POST", "/api/genre/tree/move");
      await picker.getByRole("button", { name: "Ambient", exact: true }).click();
      await moved;
    },
  },
  {
    // [G7] « + second parent »: a partial link beside the row's own.
    name: "tree-second-parent",
    web: "webapp/src/components/GenreTree.svelte:196 addParent",
    server: SCORES,
    setup: openOwnTree,
    async run({ page }) {
      const row = await ownRow(page);
      await row.getByTitle("Ranger sous…").click();
      const picker = page.getByRole("dialog", { name: "Ranger Banc" });
      await picker.getByPlaceholder("Chercher un genre").fill("Ambient");
      const linked = answered(page, "POST", "/api/genre/tree/edge");
      const line = picker.locator("li").filter({ has: page.getByRole("button", { name: "Ambient", exact: true }) });
      await line.getByRole("button", { name: "+ second parent" }).click();
      await linked;
    },
  },
  {
    // [G7] « Poids du lien ».
    name: "tree-weight",
    web: "webapp/src/components/GenreTree.svelte:202 setWeight",
    server: SCORES,
    setup: openOwnTree,
    async run({ page }) {
      const row = await ownRow(page);
      await row.getByTitle("Poids du lien").click();
      const linked = answered(page, "PATCH", "/api/genre/tree/edge");
      await page.locator('.picker input[type="range"]').press("ArrowLeft");
      await linked;
    },
  },
  {
    // [G7] « Retirer ce lien ».
    name: "tree-cut",
    web: "webapp/src/components/GenreTree.svelte:207 cut",
    server: SCORES,
    setup: openOwnTree,
    async run({ page }) {
      const row = await ownRow(page);
      const cut = answered(page, "DELETE", "/api/genre/tree/edge");
      await row.getByTitle("Retirer ce lien").click();
      await cut;
    },
  },
  {
    // [G10] « Désactiver », confirmed: the relabel, then the status.
    name: "model-disable",
    web: "webapp/src/routes/Genres.svelte:957 disableModel",
    server: SCORES,
    unordered: true,
    setup: openModel,
    async run({ page }) {
      await page.getByRole("button", { name: "Désactiver" }).click();
      const over = Promise.all([answered(page, "GET", "/api/genre/relabel"), answered(page, "GET", "/api/genre/status")]);
      await page.getByRole("alertdialog").getByRole("button", { name: "Désactiver" }).click();
      await over;
    },
  },
  {
    // [G8] A playlist tagged at once: the vocabulary, the review, one write.
    name: "bulk-playlist",
    web: "webapp/src/components/GenreBulkSheet.svelte:80 loadTags, :101 choose, :140 apply",
    server: SCORES,
    async setup({ page, base, ids }) {
      await page.goto(base + "/app/#/playlist/" + ids.small);
      await page.getByRole("heading", { level: 1, name: /^Playlist / }).waitFor();
      await page.waitForLoadState("networkidle");
    },
    async run({ page }) {
      await page.getByRole("main").getByRole("button", { name: /^Plus d'actions/ }).click();
      await page.getByRole("menuitem", { name: "Donner un genre" }).click();
      await reviewBulk(page);
      const written = answered(page, "POST", "/api/genre/bulk");
      await page.getByRole("button", { name: /^Étiqueter \d/ }).click();
      await written;
    },
  },
  {
    // [G8] An artist: the review names the artist, not a list of titles.
    name: "bulk-artist",
    web: "webapp/src/components/GenreBulkSheet.svelte:96 scopeBody",
    server: SCORES,
    async setup({ page, base, ids }) {
      // One the library holds: the seed's own `ids.artist` may have no title here.
      const id = await page.evaluate(
        async (playlist) => (await (await fetch("/api/playlist/" + playlist)).json()).tracks[0].artist.deezer_id,
        ids.small,
      );
      await page.goto(base + "/app/#/artist/" + id);
      await page.getByRole("button", { name: "Donner un genre à l'artiste" }).waitFor();
      await page.waitForLoadState("networkidle");
    },
    // The sheet's picture, retried by the bench's own missing art.
    ignore: ["/api/cover/"],
    async run({ page }) {
      await page.getByRole("button", { name: "Donner un genre à l'artiste" }).click();
      await reviewBulk(page);
    },
  },
  {
    // [G12] « Exporter ».
    name: "share-export",
    web: "webapp/src/routes/Genres.svelte:824 exportShare",
    server: SCORES,
    setup: openShare,
    async run({ page }) {
      const read = answered(page, "GET", "/api/genre/share/export");
      await page.getByRole("button", { name: "Exporter", exact: true }).click();
      await read;
    },
  },
  {
    // [G12] « Importer un fichier », then the labels alone: the job is followed
    // once a second, and the studio read again at its end.
    name: "share-import-tags",
    web: "webapp/src/routes/Genres.svelte:853 pickShare, :900 importShare, :887 watchShare",
    server: SCORES,
    async setup(ctx) {
      ctx.file = await modelFile(ctx.page);
      await openShare(ctx);
    },
    async run({ page, file }) {
      await pickFile(page, file);
      const over = answered(page, "GET", "/api/genre/share/import");
      await page.getByRole("button", { name: "Importer", exact: true }).click();
      await over;
    },
  },
  {
    // [G12] The model alone, over the one in service: confirmed, then the relabel
    // followed and the studio read. How often the relabel is read is how long the
    // SERVER takes, so its count is not in the contract; that it is read is what
    // `run` waits for here, and what the native half asserts.
    name: "share-import-head",
    web: "webapp/src/routes/Genres.svelte:900 importShare",
    server: SCORES,
    ignore: ["/api/genre/relabel"],
    async setup(ctx) {
      ctx.file = await modelFile(ctx.page, REAL_HEAD);
      await openShare(ctx);
    },
    async run({ page, file }) {
      await pickFile(page, file);
      await page.locator(".share-opt").filter({ hasText: "Ajouter les étiquettes" }).locator("input").uncheck();
      await page.getByRole("button", { name: "Importer", exact: true }).click();
      const over = Promise.all([answered(page, "GET", "/api/genre/relabel"), answered(page, "GET", "/api/genre/status")]);
      await page.getByRole("alertdialog").getByRole("button", { name: "Remplacer" }).click();
      await over;
    },
  },
  {
    // [G14] « Exploration automatique »: one write, 300 ms after the gesture.
    name: "explorer-save",
    web: "webapp/src/components/GenreLibrary.svelte:176 saveExplorer",
    server: SCORES,
    async setup(ctx) {
      await openStudio(ctx);
      const read = answered(ctx.page, "GET", "/api/explorer");
      await tab(ctx.page, "Bibliothèque").click();
      await read;
    },
    // The plan's own 15 s poll has nothing to do with the switch.
    ignore: ["/api/analysis/"],
    async run({ page }) {
      const saved = answered(page, "PUT", "/api/explorer");
      await page.locator("label").filter({ hasText: "Chercher de nouveaux sons" }).click();
      await saved;
    },
  },
  {
    // [Q4] A year of the Récap already read, opened again: conditional, so an
    // unchanged year is a 304 and no body.
    name: "recap-reopen",
    web: "webapp/src/routes/Recap.svelte:219 fetchYear (the browser's own HTTP cache)",
    async setup({ page, base }) {
      const read = answered(page, "GET", "/api/recap/2026");
      await page.goto(base + "/app/#/recap/2026");
      await read;
      const home = answered(page, "GET", "/api/home");
      await page.goto(base + "/app/#/");
      await home.catch(() => {});
    },
    async run({ page, base }) {
      const read = answered(page, "GET", "/api/recap/2026");
      await page.goto(base + "/app/#/recap/2026");
      await read;
    },
  },
];
