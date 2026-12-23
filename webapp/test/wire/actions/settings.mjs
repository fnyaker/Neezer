// Réglages (routes/Settings.svelte and the cards it draws), as the SPA does it
// (the reference), recorded by test/wire/run.mjs. The native half:
// mobile/rust/crates/nz-core/tests/wire_settings.rs.
//
// Inventory: docs/parity/07-settings-account.md (the row numbers in each `web`).
// Seed (run.mjs SEED) plus `server` below: `--seed-provider-account` links one
// Deezer account to bench (« Banque essentielle », the default one, no secret,
// no provider ever called). bench is an administrator, so every category is
// drawn. Deezer is off on the bench: an import ends at once with « aucun ARL
// enregistré » (`reason: "auth"`), a deterministic end the poll can wait for.
//
// Every action starts on Réglages' first category (`#/settings`: « Lecture &
// son », whose LAN probe `GET /api/lan/status` is the menu's and belongs to
// docs/parity/07 row 14, zone 8), then a click opens the category it is about.
// Each `run` ends on the response its gesture causes (an event, never a sleep),
// then run.mjs lets the page go quiet (1.5 s).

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

const account = ["--seed-provider-account"];
// Réglages → Utilisateurs: three members plus `membre`, `desactive_moi`,
// `supprime_moi`, and two pending invitations (tools/perf_api.py#seed_admin).
const admin = ["--admin-users", "3", "--admin-invites", "2"];

/** Réglages, on its first category (the menu is a column beside it at 1280 px). */
async function openSettings({ page, base }) {
  await page.goto(base + "/app/#/settings");
  await page.locator("button.cat").first().waitFor();
  await page.waitForLoadState("networkidle");
}

/** One category of the menu (`button.cat`, its label). */
const category = (page, name) => page.locator("button.cat").filter({ hasText: name });

/** Réglages → Sources, its five reads answered. */
async function openSources(ctx) {
  await openSettings(ctx);
  const read = answered(ctx.page, "GET", "/api/access");
  await category(ctx.page, "Sources").click();
  await read;
  await ctx.page.getByRole("radiogroup").first().waitFor();
}

/** Réglages → Compte. */
async function openAccount(ctx) {
  await openSettings(ctx);
  const read = answered(ctx.page, "GET", "/api/services");
  await category(ctx.page, "Compte").click();
  await read;
}

// While the server measures its archive, the page asks for the storage card every
// 2 s: not a request of the person's action.
const CARD = ["/api/storage"];

/** Réglages → Serveur, its cards painted. */
async function openServer(ctx) {
  await openSettings(ctx);
  await category(ctx.page, "Serveur").click();
  await ctx.page.locator("input.quota-input").waitFor();
  await ctx.page.getByLabel("Client ID Spotify").waitFor();
  // The transcription card is its own chunk, its store read once per page.
  await ctx.page.getByRole("slider", { name: "Durée maximale d'un épisode" }).waitFor();
}

/** Réglages → Utilisateurs, its two reads answered. */
async function openUsers(ctx) {
  await openSettings(ctx);
  const invites = answered(ctx.page, "GET", "/api/admin/invites");
  await category(ctx.page, "Utilisateurs").click();
  await invites;
}

/** A new group, made the way the card makes it (`AccessSettings.svelte#addGroup`). */
async function addGroup(page, name) {
  const made = answered(page, "POST", "/api/groups");
  const reread = answered(page, "GET", "/api/access");
  await page.getByLabel("Nom du nouveau groupe").fill(name);
  await page.getByLabel("Nom du nouveau groupe").press("Enter");
  await made;
  await reread;
}

export const actions = [
  {
    // [16, 17, 19, 27] Réglages → Sources, as the administrator: the two admin
    // cards' reads (`loadSettings`, `refreshDeezerStatus`, Settings.svelte:315)
    // and the three cards' own (SourceOrder, MyAccounts, AccessSettings), all
    // fired in the same tick: the set, not the order the answers left in.
    name: "sources-open",
    web: "webapp/src/routes/Settings.svelte:315 (tab sources) + SourceOrder.svelte:25, MyAccounts.svelte:89, AccessSettings.svelte:29",
    server: account,
    unordered: true,
    setup: openSettings,
    async run({ page }) {
      const read = answered(page, "GET", "/api/access");
      await category(page, "Sources").click();
      await read;
      await page.getByRole("radiogroup").first().waitFor();
    },
  },
  {
    // [20] « Plateforme par défaut » → « Aucune »: `chooseDefault(null)`, ONE
    // PUT whose answer IS the list (`adopt`), nothing re-read.
    name: "accounts-default",
    web: "webapp/src/components/MyAccounts.svelte:163 chooseDefault → api.setDefaultAccount",
    server: account,
    setup: openSources,
    async run({ page }) {
      const sent = answered(page, "PUT", "/api/me/accounts/default");
      await page.getByRole("radio", { name: "Aucune" }).click();
      await sent;
    },
  },
  {
    // [21] One kind's switch (« Albums », off in the seed): ONE PUT
    // `{auto: {albums: true}}`, the answer's `account` merged, nothing re-read.
    name: "accounts-auto",
    web: "webapp/src/components/MyAccounts.svelte:184 toggleAuto → api.setAccountAuto",
    server: account,
    setup: openSources,
    async run({ page }) {
      const sent = answered(page, "PUT", /^\/api\/me\/accounts\/[^/]+$/);
      await page.getByRole("switch", { name: /Albums/ }).click();
      await sent;
    },
  },
  {
    // [22] « Importer maintenant »: POST `{}` (no `kinds`), the answer merged,
    // then `schedule(true)`: ONE `GET /me/accounts` 1.5 s later, which finds
    // the import over (no ARL on the bench) and ends the follow-up.
    name: "accounts-import",
    web: "webapp/src/components/MyAccounts.svelte:200 importNow → api.importAccount, schedule(true)",
    server: account,
    setup: openSources,
    async run({ page }) {
      const sent = answered(page, "POST", /^\/api\/me\/accounts\/[^/]+\/import$/);
      const followed = answered(page, "GET", "/api/me/accounts");
      await page.getByRole("button", { name: "Importer maintenant" }).click();
      await sent;
      await followed;
    },
  },
  {
    // [23] Any other source's account, one credential (`linkOther`): the POST,
    // then `load()`. Only the credential's KEY is in the contract. Deezer stays
    // the default, so no import starts.
    name: "accounts-link-source",
    web: "webapp/src/components/MyAccounts.svelte:252 linkOther → api.linkSource, load",
    server: [...account, "--seed-linkable-source"],
    setup: openSources,
    async run({ page, ids }) {
      const form = page.locator("article.acc.add").filter({ hasText: ids.linkable.name });
      const sent = answered(page, "POST", "/api/me/accounts/source/" + ids.linkable.id);
      const read = answered(page, "GET", "/api/me/accounts");
      await form.getByRole("button", { name: "Relier" }).click();
      await form.locator("input").fill("fake-token");
      await form.locator("input").press("Enter");
      await sent;
      await read;
    },
  },
  {
    // [22] An import that ended with something new (`announce`): the hearts at
    // once, the playlists 600 ms later. No Deezer on the bench, so only the
    // account's LISTING is answered here ("running", then "3 titles added");
    // what the contract holds is what the SPA then really asks the server.
    name: "accounts-import-landed",
    web: "webapp/src/components/MyAccounts.svelte:98 announce → invalidatePlaylists, loadFavorites(true)",
    server: account,
    // An intercepted page has no HTTP cache: its revalidation header is lost.
    loose: ["If-None-Match"],
    async setup(ctx) {
      await openSettings(ctx);
      let reads = 0;
      await ctx.page.route("**/api/me/accounts", async (route) => {
        const response = await route.fetch();
        const body = await response.json();
        const row = body.accounts[0];
        reads += 1;
        row.running = reads < 3 ? { phase: "connect" } : null;
        row.last = { at: "2026-11-17T10:00:00", added: { tracks: 3 }, kept: {} };
        await route.fulfill({ response, json: body });
      });
    },
    ignore: ["/api/me/accounts", "/api/sources", "/api/access", "/api/settings", "/api/deezer/status", "/api/cover/"],
    async run(ctx) {
      const hearts = answered(ctx.page, "GET", "/api/me/favorite-ids");
      const lists = answered(ctx.page, "GET", "/api/me/playlists");
      await category(ctx.page, "Sources").click();
      await hearts;
      await lists;
    },
  },
  {
    // [24] « Délier », then « Délier ? » (the two-tap confirm): DELETE, no
    // body, then `load()` = ONE `GET /me/accounts`.
    name: "accounts-unlink",
    web: "webapp/src/components/MyAccounts.svelte:256 unlink → api.unlinkAccount, load()",
    server: account,
    setup: openSources,
    async run({ page }) {
      await page.getByRole("button", { name: "Délier", exact: true }).click();
      const sent = answered(page, "DELETE", /^\/api\/me\/accounts\/[^/]+$/);
      const reread = answered(page, "GET", "/api/me/accounts");
      await page.getByRole("button", { name: "Délier ?" }).click();
      await sent;
      await reread;
    },
  },
  {
    // [29] « Nouveau groupe » + Entrée: POST `{name, members: []}`, then
    // `load()` = ONE `GET /access`.
    name: "group-create",
    web: "webapp/src/components/AccessSettings.svelte:59 addGroup → api.createGroup, load()",
    server: account,
    setup: openSources,
    async run({ page }) {
      await addGroup(page, "Famille");
    },
  },
  {
    // [30] The group's « Membres », then bench's chip: ONE PUT `{members}`,
    // the answer's members patched in.
    name: "group-member",
    web: "webapp/src/components/AccessSettings.svelte:74 toggleMember → api.updateGroup",
    server: account,
    async setup(ctx) {
      await openSources(ctx);
      await addGroup(ctx.page, "Famille");
    },
    async run({ page }) {
      const sent = answered(page, "PUT", /^\/api\/groups\/[^/]+$/);
      await page.locator("button.chip").filter({ hasText: "bench" }).first().click();
      await sent;
    },
  },
  {
    // [31] The group's bin, then « Supprimer ? »: DELETE, no body, then
    // `load()` = ONE `GET /access`.
    name: "group-delete",
    web: "webapp/src/components/AccessSettings.svelte:88 removeGroup → api.deleteGroup, load()",
    server: account,
    async setup(ctx) {
      await openSources(ctx);
      await addGroup(ctx.page, "Famille");
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Supprimer le groupe Famille" }).click();
      const sent = answered(page, "DELETE", /^\/api\/groups\/[^/]+$/);
      const reread = answered(page, "GET", "/api/access");
      await page.getByRole("button", { name: "Supprimer ?" }).click();
      await sent;
      await reread;
    },
  },
  {
    // [38, 43] Réglages → Compte: ServicesSettings' `GET /services` and
    // SharedLinks' `GET /track-shares`, in one tick.
    name: "account-open",
    web: "webapp/src/components/ServicesSettings.svelte:22 firstLoad + SharedLinks.svelte:25",
    unordered: true,
    setup: openSettings,
    async run({ page }) {
      const read = answered(page, "GET", "/api/services");
      const links = answered(page, "GET", "/api/track-shares");
      await category(page, "Compte").click();
      await read;
      await links;
    },
  },
  {
    // [42] The server's Spotify application (admin): PUT `{client_id}`, then
    // ONE `GET /services`.
    name: "spotify-app",
    web: "webapp/src/components/SpotifyApp.svelte:46 save",
    setup: openServer,
    ignore: CARD,
    async run({ page }) {
      const sent = answered(page, "PUT", "/api/services/spotify/app");
      const reread = answered(page, "GET", "/api/services");
      await page.getByLabel("Client ID Spotify").fill("0123456789abcdef0123456789abcdef");
      await page.locator("section", { has: page.getByLabel("Client ID Spotify") }).getByRole("button", { name: "Enregistrer" }).click();
      await sent;
      await reread;
    },
  },
  {
    // [4] Réglages → Compte → « Déconnexion »: ONE `POST /logout`, no body.
    name: "logout",
    web: "webapp/src/routes/Settings.svelte:748 logout → api.js signOut",
    setup: openAccount,
    async run({ page }) {
      const sent = answered(page, "POST", "/api/logout");
      await page.getByRole("button", { name: "Déconnexion" }).click();
      await sent;
    },
  },
  {
    // [36] Réglages → Serveur → « Quota d'upload »: ONE POST
    // `{upload_quota_gb}`, its answer shown, nothing re-read.
    name: "server-quota",
    web: "webapp/src/routes/Settings.svelte:699 saveQuota → api.setSettings",
    ignore: CARD,
    async setup(ctx) {
      await openSettings(ctx);
      await category(ctx.page, "Serveur").click();
      await ctx.page.locator("input.quota-input").waitFor();
    },
    async run({ page }) {
      const sent = answered(page, "POST", "/api/settings");
      await page.locator("input.quota-input").fill("7");
      await page.locator(".quota-row button.save").click();
      await sent;
    },
  },
  {
    // [61a] Réglages → Utilisateurs (no copy younger than 60 s on a fresh
    // page): the first page, THEN the pending invitations, serial
    // (`loadFirst`: `await api.adminUsers(...)`, then `loadInvites()`).
    name: "users-open",
    web: "webapp/src/components/AdminUsers.svelte:192 loadFirst → api.adminUsers, then loadInvites",
    server: admin,
    setup: openSettings,
    async run({ page }) {
      const invites = answered(page, "GET", "/api/admin/invites");
      await category(page, "Utilisateurs").click();
      await invites;
    },
  },
  {
    // [63] « Inviter quelqu'un » → « Créer le lien »: ONE POST
    // `{expires_in}` (`note` left out when empty), the link built locally.
    name: "invite-create",
    web: "webapp/src/components/InviteSheet.svelte:69 submit → api.adminInviteCreate",
    server: admin,
    setup: openUsers,
    async run({ page }) {
      await page.getByRole("button", { name: /Inviter/ }).first().click();
      const sent = answered(page, "POST", "/api/admin/invites");
      await page.getByRole("button", { name: "Créer le lien" }).click();
      await sent;
    },
  },
  {
    // [62] A member's card → « Désactiver le compte » → the dialog's own
    // « Désactiver le compte »: ONE `PATCH /admin/users/<id> {disabled}`.
    name: "user-disable",
    web: "webapp/src/components/AdminUsers.svelte:569 askDisable → confirm → api.adminUserPatch",
    server: admin,
    setup: openUsers,
    async run({ page }) {
      await page.getByRole("button", { name: "Ouvrir le compte de desactive_moi" }).first().click();
      await page.getByRole("button", { name: /Désactiver le compte/ }).first().click();
      const sent = answered(page, "PATCH", /^\/api\/admin\/users\/[^/]+$/);
      await page.getByRole("dialog").last().getByRole("button", { name: "Désactiver le compte" }).click();
      await sent;
    },
  },
  {
    // [53] Réglages → Serveur → « Lire les chapitres à l'archivage »: ONE POST
    // `{chapters}`; the answer's `rules` replace the card's, nothing re-read
    // (not a `clean*` key, so no cleanup preview either).
    name: "server-rule",
    web: "webapp/src/routes/Settings.svelte:602 saveRule → api.setArchiveRules",
    ignore: CARD,
    setup: openServer,
    async run({ page }) {
      const sent = answered(page, "POST", "/api/archive/rules");
      await page.getByRole("checkbox", { name: /Lire les chapitres/ }).click();
      await sent;
    },
  },
  {
    // [58] Réglages → Serveur → Transcription → « Durée maximale d'un épisode », one notch: ONE PUT
    // `{max_minutes}`, whose answer IS the card.
    name: "transcribe-save",
    web: "webapp/src/components/TranscribeSettings.svelte:228 save(max_minutes) → api.saveTranscribeSettings",
    ignore: CARD,
    setup: openServer,
    async run({ page }) {
      const sent = answered(page, "PUT", "/api/transcribe/settings");
      await page.getByRole("slider", { name: "Durée maximale d'un épisode" }).press("ArrowLeft");
      await sent;
    },
  },
];
