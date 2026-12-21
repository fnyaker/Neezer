// The Library's own wire contracts (docs/parity/02-library-offline.md).
//
// Each action drives the real SPA; the recorder keeps what the server received
// once the action began (run.mjs). Native halves: nz-core/tests/wire_library.rs
// (lot 4).

export const actions = [
  {
    // Coming back to the Library from a playlist a moment later. The SPA used
    // to re-read `/me/favorites` (two live Deezer round-trips on the server,
    // actions.js) and `/upload/usage` on EVERY mount, whatever the tab; a copy
    // younger than a minute is now the truth (`FAVORITES_FRESH_AGE`,
    // `USAGE_FRESH_AGE`), so the way back costs what the list itself costs.
    name: "revisit",
    web: "webapp/src/routes/Library.svelte:421 onMount (loadMyFavorites, userPlaylists, loadUsage)",
    async setup({ page, base, ids }) {
      await page.goto(base + "/app/#/library/playlists");
      const list = page.getByRole("tabpanel", { name: "Playlists" });
      await list.getByRole("button", { name: /^Playlist 1 / }).waitFor();
      await list.getByRole("button", { name: /^Playlist 1 / }).click();
      await page.getByRole("heading", { level: 1, name: /^Playlist / }).waitFor();
      void ids;
    },
    async run({ page }) {
      await page.goBack();
      await page
        .getByRole("tabpanel", { name: "Playlists" })
        .getByRole("button", { name: /^Playlist 1 / })
        .waitFor();
    },
  },
];
