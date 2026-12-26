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

/** The playlist page's export sheet, on its « Lien » tab, the link read. */
async function openLinkTab(page) {
  await playlistActions(page).click();
  await menuItem(page, "Exporter").click();
  const sheet = page.getByRole("dialog", { name: "Exporter" });
  await sheet.getByRole("tab", { name: "Lien" }).click();
  await page.waitForLoadState("networkidle");
  return sheet;
}

/** What ANOTHER device does on the server, signed in as the same person:
 *  Playwright's request context shares the session cookie but not the page's
 *  HTTP cache (a `fetch` from the page would drop the browser's copy of the
 *  URL it writes, and with it the `If-None-Match` the page then sends — the
 *  native side's other device is a raw client too). Setup only. */
async function elsewhere(page, method, path, data) {
  const r = await page.request.fetch(new URL(path, page.url()).href, { method, data });
  if (!r.ok()) throw new Error(`the other device's ${method} ${path} answered ${r.status()}`);
}

/** Another device changes the playlist (its description): the copy this page
 *  holds is one version behind. */
const editElsewhere = (page, id) => elsewhere(page, "PATCH", `/api/playlist/${id}`, { description: "Changée ailleurs" });

/** Edit mode on a playlist page, its « Retirer » buttons drawn. */
async function openEditMode(page, base, id) {
  await openPlaylist(page, base, id);
  await page.getByRole("main").getByRole("button", { name: "Modifier" }).click();
  await page.getByRole("button", { name: "Retirer de la playlist" }).first().waitFor();
}

/** « Retirer de la playlist » on the first row, ending on the DELETE's answer. */
async function removeFirst(page, id) {
  const removed = answered(page, "DELETE", `/playlist/${id}/tracks`);
  await page.getByRole("button", { name: "Retirer de la playlist" }).first().click();
  await removed;
}

/** The page's own heart (its action line), not a row's « Favori ». */
const pageHeart = (page) =>
  page.getByRole("main").locator(".actions").getByRole("button", { name: "Favori", exact: true });

/** The Library's « Organiser les playlists » panel, on one container's chip. */
async function openOrganizer(page, chip) {
  await page.getByRole("main").getByRole("button", { name: "Ajouter à la bibliothèque" }).click();
  await menuItem(page, "Organiser les playlists").click();
  await page.getByRole("heading", { level: 2, name: "Organiser les playlists" }).waitFor();
  await page.getByRole("group", { name: "Conteneur à organiser" }).getByRole("button", { name: chip, exact: true }).click();
}

/** Three moves in a burst, from the keyboard (`organizerKey`: ↓ ↑ ↓ on the row
 *  that has the focus, a few ms apart — inside the 400 ms of
 *  FOLDER_ORDER_DELAY), ending on the ONE PUT they cost. */
async function burst(page, button, path) {
  await button.focus();
  const saved = answered(page, "PUT", path);
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("ArrowUp");
  await page.keyboard.press("ArrowDown");
  await saved;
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
    // The kept copy paints while the page's own read is on its way, and the
    // bottom section asks at that paint: two reads in flight together, logged
    // as their answers leave.
    unordered: true,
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
    // tick the other playlist. The picker has the list (in the store since
    // boot) and asks once which ones hold the title; the add is followed by the debounced list refetch.
    name: "add-track",
    web: "webapp/src/lib/actions.js:903 addTrackToPlaylist (PlaylistPicker.svelte tick, from lib/trackmenu.js « Ajouter à une playlist… »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      await page.getByRole("main").getByRole("button", { name: "Plus d'options" }).first().click();
      const holding = answered(page, "GET", /^\/api\/track\/[^/]+\/playlists$/);
      await menuItem(page, "Ajouter à une playlist…").click();
      await holding;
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
    // « Retirer de la playlist » from the third title's own menu, then
    // « Annuler »: the title goes back to its place, ONE request each way.
    name: "remove-undone",
    web: "webapp/src/routes/Playlist.svelte removeRow → putBack (lib/trackmenu.js « Retirer de la playlist »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      const removed = answered(page, "DELETE", `/playlist/${ids.small}/tracks`);
      await page.getByRole("main").getByRole("button", { name: "Plus d'options" }).nth(2).click();
      await menuItem(page, "Retirer de la playlist").click();
      await removed;
      const back = answered(page, "POST", `/playlist/${ids.small}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("button", { name: "Annuler", exact: true }).click();
      await back;
      await refetch;
    },
  },
  {
    // ⋯ → « Mélanger l'ordre des titres », then « Annuler ».
    name: "shuffle-order",
    web: "webapp/src/routes/Playlist.svelte shuffleOrder (⋯ « Mélanger l'ordre des titres »)",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      const drawn = answered(page, "POST", `/playlist/${ids.small}/shuffle`);
      await playlistActions(page).click();
      await menuItem(page, "Mélanger l'ordre des titres").click();
      await drawn;
      const undone = answered(page, "POST", `/playlist/${ids.small}/shuffle`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("button", { name: "Annuler", exact: true }).click();
      await undone;
      await refetch;
    },
  },
  {
    // [15] « Ajouter des titres » on « Playlist 0 » (6 of the 12 titles), the
    // name of a title it does not hold typed in the box, then THAT row's box
    // ticked: the search once the box rests (280 ms), then ONE POST per tapped
    // title (AddTracksSheet.svelte#add → Playlist.svelte#onAdded) and the
    // list's refetch. The term is the first title of « Playlist 1 » that
    // « Playlist 0 » lacks — read in setup by another client, the same rule as
    // the native half (nz-core/tests/wire_playlists.rs#title_to_add).
    name: "add-tracks-sheet",
    web: "webapp/src/components/AddTracksSheet.svelte:64 add → Playlist.svelte:748 onAdded",
    // The search finds what is ON DISK (`_local_search_tracks`: archived or
    // uploaded) and the bench has no Deezer: every title archived, one file.
    server: ["--audio-all"],
    // The results' sleeves are the image layer's.
    ignore: ["/api/cover/"],
    async setup(ctx) {
      const { page, base, ids } = ctx;
      await openPlaylist(page, base, ids.big);
      const read = async (id) => {
        const r = await page.request.get(new URL(`/api/playlist/${id}`, page.url()).href);
        return (await r.json()).tracks || [];
      };
      const held = new Set((await read(ids.big)).map((t) => t.id));
      const pick = (await read(ids.small)).find((t) => !held.has(t.id));
      if (!pick) throw new Error("the seed has no title « Playlist 0 » lacks");
      ctx.term = pick.title;
    },
    async run({ page, ids, term }) {
      await page.getByRole("main").getByRole("button", { name: "Ajouter des titres" }).click();
      const sheet = page.getByRole("dialog", { name: "Ajouter des titres" });
      const searched = answered(page, "GET", "/search");
      await sheet.getByRole("textbox", { name: "Rechercher un titre" }).fill(term);
      await searched;
      const added = answered(page, "POST", `/playlist/${ids.big}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await sheet.getByRole("checkbox", { name: `Ajouter « ${term} »` }).first().click();
      await added;
      await refetch;
    },
  },
  {
    // [19] Edit mode, « Descendre le titre » on the first row, then at once
    // (inside the 400 ms of orderTimer) « Retirer de la playlist » on the new
    // first row. The remove queues the pending order FIRST (queueOrder): the
    // server resolves the index against its own order, which must be the one
    // the person saw. PUT, then DELETE, then the list's refetch.
    name: "reorder-then-remove",
    web: "webapp/src/routes/Playlist.svelte:720 removeAt → queueOrder before the DELETE",
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await page.getByRole("main").getByRole("button", { name: "Modifier" }).click();
      await page.getByRole("button", { name: "Descendre le titre" }).first().waitFor();
    },
    async run({ page, ids }) {
      const saved = answered(page, "PUT", `/playlist/${ids.small}/order`);
      const removed = answered(page, "DELETE", `/playlist/${ids.small}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("button", { name: "Descendre le titre" }).first().click();
      await page.getByRole("button", { name: "Retirer de la playlist" }).first().click();
      await saved;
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
      // The Library this lands on reads only the leaf it shows (lot 4,
      // library/open-*): its mount no longer races `/me/favorites` against
      // `/upload/usage`, so nothing has to be held to pin their order.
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
    // [10] A folder section's ⋯ → « Nouvelle playlist ici » → a typed name →
    // « Créer » (Library.svelte#newPlaylistIn): ONE POST /playlists with the
    // folder, the card upserted locally, the page of the new playlist opened
    // (its read, then its suggestions: it is editable), and the debounced
    // refetch of the list 600 ms after the POST.
    name: "folder-new-playlist",
    web: "webapp/src/routes/Library.svelte:223 newPlaylistIn (sectionMenu « Nouvelle playlist ici »)",
    // The sleeves are the image layer's (see « open »).
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Rangement");
    },
    async run({ page }) {
      await folderActions(page, "Rangement").click();
      await menuItem(page, "Nouvelle playlist ici").click();
      const dialog = page.getByRole("alertdialog");
      await dialog.getByRole("textbox", { name: "Nom de la playlist" }).fill("Dans le dossier");
      const refetch = answered(page, "GET", "/me/playlists");
      await dialog.getByRole("button", { name: "Créer", exact: true }).click();
      await page.getByRole("heading", { level: 1, name: /^Dans le dossier/ }).waitFor();
      await refetch;
    },
  },
  {
    // [31] A folder holding « Playlist 1 » (moved there from its page) is
    // deleted (setup: the DELETE answers the order it held), then the toast's
    // « Annuler » (actions.js#restoreFolder): POST /playlist-folders {id, title}
    // with the SAME id, then ONE PUT <id>/order {playlists} with the order the
    // DELETE answered. No refetch: the store is patched.
    name: "folder-restore",
    web: "webapp/src/lib/actions.js:468 restoreFolder (the « Annuler » of deleteFolder's toast)",
    // The Library's mount reads (lot 4) and the sleeves are not this action's.
    ignore: ["/api/me/favorites", "/api/upload/usage", "/api/cover/"],
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Rangement");
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await page.getByRole("heading", { level: 1, name: /^Playlist 1 / }).waitFor();
      await playlistActions(page).click();
      await menuItem(page, "Déplacer vers un dossier…").click();
      const moved = answered(page, "PUT", "/order");
      await page
        .getByRole("dialog", { name: "Déplacer vers" })
        .getByRole("button", { name: /^Déplacer vers Rangement, / })
        .click();
      await moved;
      await page.goto(base + "/app/#/library/playlists");
      await folderActions(page, "Rangement").waitFor();
      await folderActions(page, "Rangement").click();
      const gone = answered(page, "DELETE", ONE_FOLDER);
      await menuItem(page, "Supprimer le dossier").click();
      await gone;
    },
    async run({ page }) {
      const restored = answered(page, "PUT", /^\/api\/playlist-folders\/[0-9a-f-]{36}\/order$/);
      await page.locator(".toast.with-action").getByRole("button", { name: "Annuler", exact: true }).click();
      await restored;
      await page.getByText("Dossier restauré").waitFor();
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
    // [42] ⋯ → « Exporter » → « Lien » (the read of the link is setup)
    // → « Créer un lien public ».
    name: "share-create",
    web: "webapp/src/components/ExportSheet.svelte:102 createLink (« Lien » tab)",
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
    web: "webapp/src/components/ExportSheet.svelte:120 revokeLink (« Lien » tab)",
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
  {
    // [25] A remove the server APPLIED and then failed to confirm (a 503 after
    // the write: tools/wirelog.py « after »). Nothing says whether it landed:
    // the page goes back to the confirmed list and reads the playlist ONCE
    // (Playlist.svelte#failed → refusalPlan « refused » → pullFresh).
    name: "remove-refused",
    web: "webapp/src/routes/Playlist.svelte:220 failed (refusalPlan: refused → restore + resyncOnce content)",
    // A 5xx also wakes the Deezer health watcher (lib/deezerhealth.js, at most
    // once a minute): the settings area's own check (docs/parity/07), not the
    // playlist's. The sleeves of the re-read rows are the image layer's.
    ignore: ["/api/deezer/", "/api/cover/"],
    async setup({ page, base, ids, fault }) {
      await openEditMode(page, base, ids.small);
      fault({ m: "DELETE", p: `/api/playlist/${ids.small}/tracks`, status: 503, when: "after" });
    },
    async run({ page, ids }) {
      const reread = answered(page, "GET", `/playlist/${ids.small}`);
      await removeFirst(page, ids.small);
      await reread;
    },
  },
  {
    // [25] A remove refused 403 (the right went away): the list is put back and
    // ONE read of the members says what the person may do now (onForbidden).
    name: "remove-forbidden",
    web: "webapp/src/routes/Playlist.svelte:206 onForbidden (restore + resyncOnce members)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids, fault }) {
      await openEditMode(page, base, ids.small);
      fault({ m: "DELETE", p: `/api/playlist/${ids.small}/tracks`, status: 403, when: "before" });
    },
    async run({ page, ids }) {
      const members = answered(page, "GET", `/playlist/${ids.small}/members`);
      await removeFirst(page, ids.small);
      await members;
    },
  },
  {
    // [25] The playlist was deleted on another device while its page was open:
    // the remove answers a REAL 404. The page drops it from the lists, which
    // refetch (markGone → removePlaylistLocal + invalidatePlaylists), and
    // leaves for the Library.
    name: "remove-gone",
    web: "webapp/src/routes/Playlist.svelte:191 markGone (removePlaylistLocal, invalidatePlaylists, push /library)",
    // The Library's mount reads are the « open the Library » contract's (lot 4),
    // as in « delete »; the sleeves are the image layer's.
    ignore: ["/api/me/favorites", "/api/upload/usage", "/api/cover/"],
    async setup({ page, base, ids }) {
      await openEditMode(page, base, ids.small);
      await elsewhere(page, "DELETE", `/api/playlist/${ids.small}`);
    },
    async run({ page, ids }) {
      const refetch = answered(page, "GET", "/me/playlists");
      await removeFirst(page, ids.small);
      await refetch;
    },
  },
  {
    // [25] Offline (no link at all): the list goes back and NOTHING is sent —
    // no re-read into a dead network (onNetworkError).
    name: "remove-offline",
    web: "webapp/src/routes/Playlist.svelte:213 onNetworkError (restore, no request)",
    async setup({ page, base, ids }) {
      await openEditMode(page, base, ids.small);
      await page.context().setOffline(true);
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Retirer de la playlist" }).first().click();
      await page.getByText("Hors ligne : la modification n'a pas été enregistrée.").waitFor();
    },
  },
  {
    // [24] Another device changed the playlist after this page read it: the
    // remove carries the old version, the server answers 409 and the page
    // reads the playlist ONCE, never replaying the remove (onConflict).
    name: "remove-conflict",
    web: "webapp/src/routes/Playlist.svelte:175 onConflict (dropQueue + resyncOnce content)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openEditMode(page, base, ids.small);
      await editElsewhere(page, ids.small);
    },
    async run({ page, ids }) {
      const reread = answered(page, "GET", `/playlist/${ids.small}`);
      await removeFirst(page, ids.small);
      await reread;
    },
  },
  {
    // [26] The page opens from its kept copy, one version behind (another
    // device renamed nothing but changed the description), and the person
    // renames it before the fresh copy is in. The rename waits for that copy
    // (Playlist.svelte#enqueue awaits readyPromise) and carries ITS version:
    // no 409. The fresh read is held in the browser until the click, so the
    // race is the same every run.
    name: "rename-before-fresh",
    web: "webapp/src/routes/Playlist.svelte:104 enqueue (awaits readyPromise) + saveMeta",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await openLibrary(page, base);
      await editElsewhere(page, ids.small);
    },
    async run({ page, ids }) {
      let release = () => {};
      const clicked = new Promise((resolve) => (release = resolve));
      await holdUntil(page, `/api/playlist/${ids.small}`, clicked);
      const fresh = answered(page, "GET", `/playlist/${ids.small}`);
      const saved = answered(page, "PATCH", `/playlist/${ids.small}`);
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await page.getByRole("heading", { level: 1, name: /^Playlist 1 / }).waitFor();
      await playlistActions(page).click();
      await menuItem(page, "Renommer").click();
      await page.getByRole("main").getByRole("textbox", { name: "Nom de la playlist" }).fill("Renommée");
      await page.getByRole("main").getByRole("button", { name: "Enregistrer" }).click();
      release();
      await fresh;
      await saved;
    },
  },
  {
    // [6] Back to a playlist opened earlier in the session: the page is read
    // again (revalidated), its suggestions are NOT (`recsCache`, one read per
    // playlist per session).
    name: "reopen",
    web: "webapp/src/routes/Playlist.svelte:473 loadRecommendations (recsCache hit)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openLibrary(page, base);
      const recs = answered(page, "GET", `/playlist/${ids.small}/recommendations`);
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await recs;
      await openLibrary(page, base);
    },
    async run({ page, ids }) {
      const fresh = answered(page, "GET", `/playlist/${ids.small}`);
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await fresh;
    },
  },
  {
    // [6] The same, after a remove on that playlist: the remove dropped its
    // suggestions (`forgetRecommendations`), so this open reads them again.
    name: "reopen-after-remove",
    web: "webapp/src/routes/Playlist.svelte:13 forgetRecommendations (removeAt) → loadRecommendations",
    ignore: ["/api/cover/"],
    unordered: true, // the kept copy's paint and the page's own read, as in « open »
    async setup({ page, base, ids }) {
      await openLibrary(page, base);
      const recs = answered(page, "GET", `/playlist/${ids.small}/recommendations`);
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await recs;
      await page.getByRole("main").getByRole("button", { name: "Modifier" }).click();
      const refetch = answered(page, "GET", "/me/playlists");
      await removeFirst(page, ids.small);
      await refetch;
      await openLibrary(page, base);
    },
    async run({ page, ids }) {
      const recs = answered(page, "GET", `/playlist/${ids.small}/recommendations`);
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click();
      await recs;
    },
  },
  {
    // [32] « Organiser les playlists » → « Dossiers », three moves in a burst:
    // debounced 400 ms per key, the last order wins, ONE PUT.
    name: "folder-reorder-burst",
    web: "webapp/src/lib/actions.js:492 reorderFolders → scheduleOrder (Library.svelte:294 organizeMove)",
    async setup({ page, base }) {
      await openLibrary(page, base);
      await createFolderInLibrary(page, "Premier");
      await createFolderInLibrary(page, "Second");
      await openOrganizer(page, "Dossiers");
    },
    async run({ page }) {
      await burst(page, page.getByRole("button", { name: "Descendre le dossier Premier" }), "/playlist-folders/order");
    },
  },
  {
    // [33] The same on « Sans dossier »: three moves of a playlist, ONE PUT of
    // the root container's order.
    name: "container-reorder-burst",
    web: "webapp/src/lib/actions.js:501 reorderContainer → scheduleOrder (Library.svelte:294 organizeMove)",
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await openLibrary(page, base);
      await openOrganizer(page, "Sans dossier");
    },
    async run({ page }) {
      const first = page.locator("[data-org-row]").first().locator('[data-move="down"]');
      await burst(page, first, "/playlist-folders/root/order");
    },
  },
  {
    // [22] A playlist somebody else is on too: the page probes its version
    // every 30 s (Playlist.svelte#probeTick). Nobody waits for that answer:
    // it is a background request (X-NS-Background), like the native one.
    name: "version-probe",
    web: "webapp/src/routes/Playlist.svelte:368 probe → api.playlistVersion",
    server: ["--admin-users", "1"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await page.goto(base + "/app/#/");
      await elsewhere(page, "POST", `/api/playlist/${ids.small}/members`, { username: "membre", role: "editor" });
      await openPlaylist(page, base, ids.small);
    },
    async run({ page, ids }) {
      await page.waitForResponse(
        (r) => r.request().method() === "GET" && new URL(r.url()).pathname === `/api/playlist/${ids.small}/version`,
        { timeout: 45000 },
      );
    },
  },
  {
    // [37] A playlist somebody else owns, bench an editor on it (perf_api.py
    // --member-playlist): « Voir les collaborateurs (2) » opens the sheet from
    // the page's own payload — no request (PlaylistMembersSheet.svelte).
    name: "members-open",
    web: "webapp/src/routes/Playlist.svelte:997 members-stack → PlaylistMembersSheet.svelte (request on open: none)",
    server: ["--member-playlist"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.member.id);
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Voir les collaborateurs (2)" }).click();
      await page.getByRole("dialog", { name: "Collaborateurs" }).waitFor();
    },
  },
  {
    // [41] The same playlist, ⋯ → « Quitter la playlist » → « Quitter »: ONE
    // POST /leave {}, then the page leaves for the Library and the lists
    // refetch (onLeft → removePlaylistLocal + invalidatePlaylists).
    name: "leave",
    web: "webapp/src/routes/Playlist.svelte:812 leavePlaylist → onLeft",
    server: ["--member-playlist"],
    // The Library's mount reads are the « open the Library » contract's (lot 4),
    // as in « delete »; the sleeves are the image layer's.
    ignore: ["/api/me/favorites", "/api/upload/usage", "/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.member.id);
    },
    async run({ page, ids }) {
      await playlistActions(page).click();
      await menuItem(page, "Quitter la playlist").click();
      const left = answered(page, "POST", `/playlist/${ids.member.id}/leave`);
      const refetch = answered(page, "GET", "/me/playlists");
      await page.getByRole("alertdialog").getByRole("button", { name: "Quitter", exact: true }).click();
      await left;
      await refetch;
    },
  },
  {
    // [21] A playlist bench may only READ (perf_api.py --member-role viewer,
    // and --plain-bench: an admin may edit every playlist):
    // the page shows the heart instead of « Modifier » (Playlist.svelte:1053,
    // `!editable && CAN_KEEP`); one tap → ONE POST /favorite/playlist
    // {title, id, on} (toggleEntityFavorite → api.favoriteEntity). Nothing is
    // re-read after it.
    name: "favorite",
    web: "webapp/src/routes/Playlist.svelte:626 toggleFav → actions.js#toggleEntityFavorite",
    server: ["--member-playlist", "--member-role", "viewer", "--plain-bench"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.member.id);
      await pageHeart(page).waitFor();
    },
    async run({ page }) {
      const starred = answered(page, "POST", "/favorite/playlist");
      await pageHeart(page).click();
      await starred;
      await page.getByText("Ajouté à tes favoris").waitFor();
    },
  },
  {
    // [21] The same heart on a Deezer playlist this server has to import first:
    // the POST answers « pending », then ONE background GET /favorites/pending
    // (3 s later, lib/pendinghearts.js) says it is in, and the list is re-read.
    name: "pending-heart",
    web: "webapp/src/lib/actions.js toggleEntityFavorite → lib/pendinghearts.js",
    server: ["--pending-heart", "--plain-bench"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.pending_heart.id);
      await pageHeart(page).waitFor();
    },
    async run({ page, ids }) {
      await pageHeart(page).click();
      await page.getByText("Ajout à tes favoris en cours…").waitFor();
      await page.getByText(`« ${ids.pending_heart.title} » est dans tes favoris`).waitFor({ timeout: 30000 });
    },
  },
  {
    // [52] ⋯ → « Exporter » → « Télécharger le ZIP »: the browser downloads
    // the archive through a hidden frame — a plain request, the person's own.
    name: "export-zip",
    web: "webapp/src/components/ExportSheet.svelte:171 start → lib/download.js#startDownload",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await playlistActions(page).click();
      await menuItem(page, "Exporter").click();
      const sheet = page.getByRole("dialog", { name: "Exporter" });
      await sheet.getByRole("button", { name: "Télécharger le ZIP" }).waitFor();
      // FLAC, picked by hand: the sheet's default is the server's, and a server
      // without ffmpeg (the CI's phone-bench job) offers FLAC alone — a copy of
      // the archive, the one format every server has.
      await sheet.getByRole("button", { name: /^FLAC/ }).click();
      await page.waitForLoadState("networkidle");
    },
    async run({ page, ids }) {
      const zip = page.waitForRequest((r) => new URL(r.url()).pathname === `/api/export/playlist/${ids.small}`, {
        timeout: 20000,
      });
      await page.getByRole("dialog", { name: "Exporter" }).getByRole("button", { name: "Télécharger le ZIP" }).click();
      await zip;
    },
  },
];
