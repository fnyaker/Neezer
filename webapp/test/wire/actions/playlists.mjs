// The person's OWN playlists, as the SPA does them (the reference), recorded by
// test/wire/run.mjs. The native half: nz-core/tests/wire_playlists.rs.

/** Waits for the request the action ends on: an event, never a sleep. */
const answered = (page, method, pathEnd) =>
  page.waitForResponse(
    (r) => r.request().method() === method && new URL(r.url()).pathname.endsWith(pathEnd),
    { timeout: 20000 },
  );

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
];
