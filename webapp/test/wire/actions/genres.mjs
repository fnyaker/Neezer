// The genre studio (routes/Genres.svelte, GenreTree.svelte, GenreLibrary.svelte)
// and the Récap's second visit, as the SPA does them (the reference), recorded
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
