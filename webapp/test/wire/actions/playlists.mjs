// The person's OWN playlists, as the SPA does them (the reference), recorded by
// test/wire/run.mjs. The native half: nz-core/tests/wire_playlists.rs.
//
// Inventory: docs/parity/01-playlists.md (the row numbers in each `web`).
// Seed (run.mjs SEED): two playlists of bench's, « Playlist 0 … » (ids.big,
// 6 titles) and « Playlist 1 … » (ids.small, 12 titles), no folder, no
// member: every playlist is bench's own.
//
// Each `run` ends on the response its gesture causes (an event, never a
// sleep), then run.mjs lets the page go quiet. A write that calls
// `invalidatePlaylists()` (actions.js) is followed by ONE `GET /me/playlists`
// 600 ms later (PLAYLIST_REFRESH_DELAY): longer than Playwright's 500 ms of
// network idle, so that refetch is waited for by name, or it would fall out of
// the recording on one run and not on the next.

/** Waits for the request the action ends on: an event, never a sleep. `path`
 *  is the end of the path, or a RegExp tested on the whole path. */
const answered = (page, method, path) =>
  page.waitForResponse(
    (r) => {
      if (r.request().method() !== method) return false;
      const p = new URL(r.url()).pathname;
      return path instanceof RegExp ? path.test(p) : p.endsWith(path);
    },
    { timeout: 20000 },
  );

/** `/api/playlist-folders/<id>`: one folder (not `/order`). */
const ONE_FOLDER = /^\/api\/playlist-folders\/[0-9a-f-]{36}$/;

/** Holds the page's requests to `path` in the browser until `until` settles,
 *  then lets them go unchanged: it pins the order of two requests the SPA
 *  sends in the same tick. Raw CDP `Fetch` on that one pattern, NOT
 *  `page.route`: routing turns the browser's HTTP cache off for the whole
 *  page (Playwright does so on purpose), and the recording then lost its
 *  `If-None-Match` revalidations and gained every cover — measured. */
async function holdUntil(page, path, until) {
  const cdp = await page.context().newCDPSession(page);
  cdp.on("Fetch.requestPaused", async ({ requestId }) => {
    await until.catch(() => {});
    await cdp.send("Fetch.continueRequest", { requestId }).catch(() => {});
  });
  await cdp.send("Fetch.enable", { patterns: [{ urlPattern: `*${path}*`, requestStage: "Request" }] });
}

/** The Library's Playlists leaf, its cards painted. */
async function openLibrary(page, base) {
  await page.goto(base + "/app/#/library/playlists");
  await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).waitFor();
}

/** A playlist's page, its title painted and its edits unlocked (the fresh copy is in). */
async function openPlaylist(page, base, id) {
  await page.goto(base + "/app/#/playlist/" + id);
  await page.getByRole("heading", { level: 1, name: /^Playlist / }).waitFor();
  await page.waitForLoadState("networkidle");
}

/** One entry of the menu a ⋯ just opened (ContextMenu.svelte). */
const menuItem = (page, name) => page.getByRole("menuitem", { name });

/** The playlist page's ⋯ (Plus d'actions). */
const playlistActions = (page) => page.getByRole("main").getByRole("button", { name: /^Plus d'actions/ });

/** « Ajouter à la bibliothèque » → « Nouveau dossier » → typed name → Enter, as a person does it. */
async function createFolderInLibrary(page, title) {
  await page.getByRole("main").getByRole("button", { name: "Ajouter à la bibliothèque" }).click();
  await menuItem(page, "Nouveau dossier").click();
  await page.locator("#folder-name").fill(title);
  const done = answered(page, "POST", "/playlist-folders");
  await page.locator("#folder-name").press("Enter");
  await done;
  await page.getByRole("heading", { level: 2, name: new RegExp("^" + title + " ") }).waitFor();
}

/** The ⋯ of a folder's section in the Library (the sidebar has its own, same name). */
const folderActions = (page, title) =>
  page
    .getByRole("tabpanel", { name: "Playlists" })
    .getByRole("button", { name: `Actions pour le dossier ${title}`, exact: true });

/** The playlist page's export sheet, on its « Lien public » tab, the link read. */
async function openLinkTab(page) {
  await playlistActions(page).click();
  await menuItem(page, "Exporter").click();
  const sheet = page.getByRole("dialog", { name: "Exporter" });
  await sheet.getByRole("tab", { name: "Lien public" }).click();
  await page.waitForLoadState("networkidle");
  return sheet;
}

export const actions = [
  {
    name: "create",
    web: "webapp/src/lib/actions.js#createPlaylistFrom (Sidebar « Nouvelle playlist »)",
    async setup({ page, base }) {
      await page.goto(base + "/app/#/");
      await page.getByRole("button", { name: "Nouvelle playlist" }).first().waitFor();
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Nouvelle playlist" }).first().click();
      await page.locator("#pl-name").fill("Contrat");
      // The debounced refetch of the list (PLAYLIST_REFRESH_DELAY) is part of
      // the action: it is how every screen learns the server's copy.
      const refetch = answered(page, "GET", "/me/playlists");
      await page.locator("#pl-name").press("Enter");
      await refetch;
    },
  },
  {
    // [5] The card in Bibliothèque → Playlists. The page reads the playlist,
    // then its suggestions (Pl.svelte:473-530, editable + CAN_KEEP), then the
    // covers its rows put on screen.
    name: "open",
    web: "webapp/src/routes/Playlist.svelte:450 (load → api.swr('/playlist/'+id)), from Library.svelte card",
    // The sleeves are the image layer's, not the page's backend: how many the
    // SPA asks depends on the window (8 at 1280×900), the native app's on its
    // own list, and both go through their cover queue (lib/coverqueue.js,
    // nz-cache), whose cost the cover benches count. The page's own reads stay.
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await openLibrary(page, base);
    },
    async run({ page, ids }) {
      const recs = answered(page, "GET", `/playlist/${ids.small}/recommendations`);
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await recs;
    },
  },
  {
    // [14] A title's ⋯ on a playlist page → « Ajouter à une playlist… » →
    // tick the other playlist. The picker reads nothing (the list is in the
    // store since boot); the add is followed by the debounced list refetch.
    name: "add-track",
    web: "webapp/src/lib/actions.js:903 addTrackToPlaylist (PlaylistPicker.svelte tick, from lib/trackmenu.js « Ajouter à une playlist… »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      await page.getByRole("main").getByRole("button", { name: "Plus d'options" }).first().click();
      await menuItem(page, "Ajouter à une playlist…").click();
      const picker = page.getByRole("dialog", { name: "Ajouter à une playlist" });
      const added = answered(page, "POST", `/playlist/${ids.big}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await picker.getByRole("checkbox", { name: /^Ajouter à « Playlist 0 / }).click();
      await added;
      await refetch;
    },
  },
  {
    // [17] ⋯ → « Renommer » → a new title → « Enregistrer ».
    name: "rename",
    web: "webapp/src/routes/Playlist.svelte:626 saveMeta (⋯ « Renommer »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      await playlistActions(page).click();
      await menuItem(page, "Renommer").click();
      await page.getByRole("main").getByRole("textbox", { name: "Nom de la playlist" }).fill("Renommée");
      const saved = answered(page, "PATCH", `/playlist/${ids.small}`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("main").getByRole("button", { name: "Enregistrer" }).click();
      await saved;
      await refetch;
    },
  },
  {
    // [18] Edit mode, « Descendre le titre » on the first row. The SPA
    // coalesces moves for 400 ms (orderTimer) before ONE PUT: the run waits on
    // that PUT, not on the clock. No list refetch follows a reorder.
    name: "reorder",
    web: "webapp/src/routes/Playlist.svelte:667 reorder → queueOrder (PlaylistTracks.svelte « Descendre le titre »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await page.getByRole("main").getByRole("button", { name: "Modifier" }).click();
      await page.getByRole("button", { name: "Descendre le titre" }).first().waitFor();
    },
    async run({ page, ids }) {
      const saved = answered(page, "PUT", `/playlist/${ids.small}/order`);
      await page.getByRole("button", { name: "Descendre le titre" }).first().click();
      await saved;
    },
  },
  {
    // [19] Edit mode, « Retirer de la playlist » on the first row.
    name: "remove-track",
    web: "webapp/src/routes/Playlist.svelte:709 removeAt (PlaylistTracks.svelte « Retirer de la playlist »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await page.getByRole("main").getByRole("button", { name: "Modifier" }).click();
      await page.getByRole("button", { name: "Retirer de la playlist" }).first().waitFor();
    },
    async run({ page, ids }) {
      const removed = answered(page, "DELETE", `/playlist/${ids.small}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("button", { name: "Retirer de la playlist" }).first().click();
      await removed;
      await refetch;
    },
  },
  {
    // [20] ⋯ → « Supprimer la playlist » → confirm. The SPA then goes to the
    // Library, whose mount reads are part of what the gesture costs.
    name: "delete",
    web: "webapp/src/routes/Playlist.svelte:765 deletePlaylist (⋯ « Supprimer la playlist »)",
    // The Library's MOUNT reads (`/me/favorites`, `/upload/usage`,
    // Library.svelte:421-425) are what opening the Library costs, wherever one
    // comes from: they belong to the « open the Library » contract (lot 4,
    // docs/parity/02-library-offline.md), not to the delete. The delete's own
    // traffic — the DELETE and the debounced `/me/playlists` — stays.
    ignore: ["/api/me/favorites", "/api/upload/usage"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      // The Library's mount sends `GET /me/favorites` and `GET /upload/usage`
      // in the same tick (Library.svelte:421-425), and which reaches the
      // server first is a race (1 run in 4 had them the other way round).
      // Their order means nothing, but a contract is a sequence: the
      // favourites read is held in the browser until the usage read has been
      // answered (the usual order), so every run records the same list. Both
      // are still sent and recorded, with their real headers.
      await holdUntil(page, "/api/me/favorites", answered(page, "GET", "/api/upload/usage"));
      await playlistActions(page).click();
      await menuItem(page, "Supprimer la playlist").click();
      const gone = answered(page, "DELETE", `/playlist/${ids.small}`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("alertdialog").getByRole("button", { name: "Supprimer", exact: true }).click();
      await gone;
      await refetch;
    },
  },
  {
    // [28] Bibliothèque → « Ajouter à la bibliothèque » → « Nouveau dossier ».
    name: "folder-create",
    web: "webapp/src/lib/actions.js:368 createFolder (FolderSheet.svelte, from Library.svelte addMenu « Nouveau dossier »)",
    async setup({ page, base }) {
      await openLibrary(page, base);
    },
    async run({ page }) {
      await createFolderInLibrary(page, "Rangement");
    },
  },
  {
    // [29] A folder section's ⋯ → « Renommer le dossier » → a new name → Enter.
    name: "folder-rename",
    web: "webapp/src/lib/actions.js:401 renameFolder (FolderSheet.svelte, from Library.svelte sectionMenu)",
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Rangement");
    },
    async run({ page }) {
      await folderActions(page, "Rangement").click();
      await menuItem(page, "Renommer le dossier").click();
      await page.locator("#folder-name").fill("Classement");
      const saved = answered(page, "PATCH", ONE_FOLDER);
      await page.locator("#folder-name").press("Enter");
      await saved;
    },
  },
  {
    // [30] A folder section's ⋯ → « Supprimer le dossier » (no confirm: the
    // toast offers « Annuler » for 8 s instead, row 31).
    name: "folder-delete",
    web: "webapp/src/lib/actions.js:427 deleteFolder (Library.svelte sectionMenu « Supprimer le dossier »)",
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Rangement");
    },
    async run({ page }) {
      await folderActions(page, "Rangement").click();
      const gone = answered(page, "DELETE", ONE_FOLDER);
      await menuItem(page, "Supprimer le dossier").click();
      await gone;
    },
  },
  {
    // [32] Two folders; the first one's ⋯ → « Déplacer le dossier vers le
    // bas ». The SPA's non-drag way (Library.svelte:258 moveFolderBy; the
    // organiser's « Descendre le dossier » calls the same reorderFolders).
    // Debounced 400 ms per key (FOLDER_ORDER_DELAY): the run waits on the PUT.
    name: "folder-reorder",
    web: "webapp/src/lib/actions.js:492 reorderFolders (Library.svelte:242 moveFolderBy, sectionMenu « Déplacer le dossier vers le bas »)",
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Premier");
      await createFolderInLibrary(page, "Second");
    },
    async run({ page }) {
      await folderActions(page, "Premier").click();
      const saved = answered(page, "PUT", "/playlist-folders/order");
      await menuItem(page, "Déplacer le dossier vers le bas").click();
      await saved;
    },
  },
  {
    // [34] A folder made in the Library first; then the playlist page's ⋯ →
    // « Déplacer vers un dossier… » → the folder (MoveToFolderSheet.svelte).
    name: "move-to-folder",
    web: "webapp/src/lib/actions.js:508 movePlaylistTo (MoveToFolderSheet.svelte, from Playlist.svelte ⋯ « Déplacer vers un dossier… »)",
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Rangement");
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await page.getByRole("heading", { level: 1, name: /^Playlist 1 / }).waitFor();
    },
    async run({ page }) {
      await playlistActions(page).click();
      await menuItem(page, "Déplacer vers un dossier…").click();
      const sheet = page.getByRole("dialog", { name: "Déplacer vers" });
      const moved = answered(page, "PUT", "/order");
      await sheet.getByRole("button", { name: /^Déplacer vers Rangement, / }).click();
      await moved;
    },
  },
  {
    // [42] ⋯ → « Exporter » → « Lien public » (the read of the link is setup)
    // → « Créer un lien public ».
    name: "share-create",
    web: "webapp/src/components/ExportSheet.svelte:102 createLink (« Lien public » tab)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await openLinkTab(page);
    },
    async run({ page, ids }) {
      const sheet = page.getByRole("dialog", { name: "Exporter" });
      const made = answered(page, "POST", `/playlist/${ids.small}/share`);
      await sheet.getByRole("button", { name: "Créer un lien public" }).click();
      await made;
    },
  },
  {
    // [42] The same tab with a link made in setup → « Révoquer le lien » →
    // « Confirmer la révocation ».
    name: "share-revoke",
    web: "webapp/src/components/ExportSheet.svelte:120 revokeLink (« Lien public » tab)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      const sheet = await openLinkTab(page);
      const made = answered(page, "POST", `/playlist/${ids.small}/share`);
      await sheet.getByRole("button", { name: "Créer un lien public" }).click();
      await made;
      await sheet.getByRole("button", { name: "Révoquer le lien" }).waitFor();
    },
    async run({ page, ids }) {
      const sheet = page.getByRole("dialog", { name: "Exporter" });
      await sheet.getByRole("button", { name: "Révoquer le lien" }).click();
      const gone = answered(page, "DELETE", `/playlist/${ids.small}/share`);
      await sheet.getByRole("button", { name: "Confirmer la révocation" }).click();
      await gone;
    },
  },
];
