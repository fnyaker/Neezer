// The Library's own wire contracts (docs/parity/02-library-offline.md).
//
// Each action drives the real SPA; the recorder keeps what the server received
// once the action began (run.mjs). Native halves: nz-core/tests/wire_library.rs
// (lot 4).
//
// Every leaf action starts on the Playlists leaf (painted, the boot's warm
// over) and taps ANOTHER leaf: what that tap costs is the leaf's own reads,
// and nothing else (Library.svelte reads what the opened leaf shows — lot 4).
import { execFileSync } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

/** The Library on its Playlists leaf, its cards painted. */
async function onPlaylists(page, base) {
  await page.goto(base + "/app/#/library/playlists");
  await page
    .getByRole("tabpanel", { name: "Playlists" })
    .getByRole("button", { name: /^Playlist 1 / })
    .waitFor();
}

/** A tap on a leaf of the strip, then its panel painted. */
async function openLeaf(page, label) {
  await page.getByRole("tablist", { name: "Musique" }).getByRole("tab", { name: label, exact: true }).click();
  await page.getByRole("tabpanel", { name: label }).waitFor();
}

/** The page's answer to `method path` (a path suffix). */
const answered = (page, method, path) =>
  page.waitForResponse(
    (r) => r.request().method() === method && new URL(r.url()).pathname.endsWith(path),
    { timeout: 20000 },
  );

/** The album of the first favourite: one the library holds. */
const anAlbum = (page) =>
  page.evaluate(async () => {
    const r = await fetch("/api/me/favorites", { headers: { "X-NS": "1" } });
    return (await r.json()).tracks[0].album.deezer_id;
  });

/** Two short real audio files the server can import: 2 s of pink noise
 *  each, as FLAC. */
function audioFiles() {
  const dir = mkdtempSync(join(tmpdir(), "nz-wire-upload-"));
  return ["Envoi un.flac", "Envoi deux.flac"].map((name, i) => {
    const out = join(dir, name);
    execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", `anoisesrc=d=2:c=pink:r=22050:a=0.${3 + i}`,
      "-ac", "1", out]);
    return out;
  });
}

/** One leaf action: the leaf's own reads, recorded from the tap. */
function leaf(name, label, web, until) {
  return {
    name,
    web,
    // The leaf's covers are the SCREEN's (Cover.svelte, the native loader):
    // the contract is the leaf's data.
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await onPlaylists(page, base);
    },
    async run({ page }) {
      const read = until ? answered(page, "GET", until) : null;
      await openLeaf(page, label);
      if (read) await read;
    },
  };
}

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
  // [A1, A2] Titres: `loadMyFavorites` (actions.js) — ONE `GET /me/favorites`.
  leaf("open-favorites", "Titres", "webapp/src/routes/Library.svelte:433 $: tab === favorites → loadMyFavorites", "/api/me/favorites"),
  // [A6] Artistes: `api.swr("/me/artists")`.
  leaf("open-artists", "Artistes", "webapp/src/routes/Library.svelte:325 loadArtists", "/api/me/artists"),
  // [A7] Albums: `api.swr("/me/albums")`.
  leaf("open-albums", "Albums", "webapp/src/routes/Library.svelte:334 loadAlbums", "/api/me/albums"),
  // [A15, A16] Mes fichiers: the list, THEN its quota bar.
  leaf("open-local", "Mes fichiers", "webapp/src/routes/Library.svelte:470 loadLocal → loadUsage", "/api/upload/usage"),
  // [A13] Téléchargés: the device's own store, 0 requests.
  leaf("open-downloaded", "Téléchargés", "webapp/src/routes/Library.svelte:440 loadOffline (IndexedDB)", null),
  // [A9] Historique, its first page: `GET /history?limit=50` (no summary flag:
  // the first page brings the 30-day summary).
  { ...leaf("open-history", "Historique", "webapp/src/routes/History.svelte:227 loadFirst", "/api/history"),
    server: ["--history-events", "120"] },
  {
    // [A10] « Charger plus »: the cursor's two halves, `limit`, `summary=0`.
    name: "history-more",
    web: "webapp/src/routes/History.svelte:250 loadMore",
    server: ["--history-events", "120"],
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await page.goto(base + "/app/#/library/history");
      await page.getByRole("button", { name: /Charger plus/ }).waitFor();
    },
    async run({ page }) {
      const more = answered(page, "GET", "/api/history");
      await page.getByRole("button", { name: /Charger plus/ }).click();
      await more;
    },
  },
  {
    // [A11] The « Écoutes » filter: page one again, `outcome=listen`.
    name: "history-filter",
    web: "webapp/src/routes/History.svelte:276 setFilter",
    server: ["--history-events", "120"],
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await page.goto(base + "/app/#/library/history");
      await page.getByRole("button", { name: /Charger plus/ }).waitFor();
    },
    async run({ page }) {
      const read = answered(page, "GET", "/api/history");
      await page.getByRole("tab", { name: "Écoutes", exact: true }).click();
      await read;
    },
  },
  {
    // [A24, A30] A playlist page's « Télécharger »: the titles the page holds,
    // ONE at a time, each `GET /stream/<uuid>?q=OPUS_320` marked background
    // and « kept » (offline.js#DOWNLOAD_HEADERS), on a bench whose every title
    // answers bytes (`--audio-all`).
    name: "download-playlist",
    web: "webapp/src/routes/Playlist.svelte:613 downloadAll → actions.js#downloadTracks → offline.js#downloadOnce",
    server: ["--audio-all"],
    // The web awaits the loudness before the first title; the phone asks both
    // at once, so a slow answer never holds the audio back.
    unordered: true,
    // Each picture of the set is kept once (offline.js#cacheCover), but when is
    // each app's own: the web fetches it after each title and shares what the
    // page painted; `a_download_keeps_its_sleeve_and_its_loudness` counts ours.
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await page.goto(base + "/app/#/playlist/" + ids.small);
      await page.getByRole("heading", { level: 1, name: /^Playlist / }).waitFor();
      await page.waitForLoadState("networkidle");
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Télécharger la playlist" }).click();
      await page.getByText(/ téléchargés?$/).waitFor({ timeout: 60000 });
    },
  },
  {
    // [A23] An album page's « Télécharger »: the page's own titles, no read.
    name: "download-album",
    web: "webapp/src/routes/Album.svelte:44 downloadAll → actions.js#downloadTracks",
    server: ["--audio-all"],
    // The web awaits the loudness before the first title; the phone asks both
    // at once, so a slow answer never holds the audio back.
    unordered: true,
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await page.goto(base + "/app/#/album/" + (await anAlbum(page)));
      await page.getByRole("button", { name: "Télécharger l'album" }).waitFor();
      await page.waitForLoadState("networkidle");
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Télécharger l'album" }).click();
      await page.getByText(/ téléchargés?$/).waitFor({ timeout: 60000 });
    },
  },
  {
    // [A25] A playlist card's menu « Télécharger »: ONE read of the list, then
    // its titles.
    name: "download-card",
    web: "webapp/src/lib/trackmenu.js:329 → actions.js#downloadEntity",
    server: ["--audio-all"],
    // The web awaits the loudness before the first title; the phone asks both
    // at once, so a slow answer never holds the audio back.
    unordered: true,
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await onPlaylists(page, base);
      await page.waitForLoadState("networkidle");
    },
    async run({ page }) {
      await page
        .getByRole("tabpanel", { name: "Playlists" })
        .getByRole("button", { name: /^Playlist 1 / })
        .click({ button: "right" });
      await page.getByRole("menuitem", { name: "Télécharger", exact: true }).click();
      await page.getByText(/ téléchargés?$/).waitFor({ timeout: 60000 });
    },
  },
  {
    // [A3] « Archiver sur le serveur » of the favourites: `POST /download`, by lots.
    name: "archive-favorites",
    web: "webapp/src/routes/Library.svelte archiveFavorites → actions.js#archiveTracks",
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await page.goto(base + "/app/#/library/favorites");
      await page.getByRole("button", { name: "Archiver sur le serveur" }).waitFor();
      await page.waitForLoadState("networkidle");
    },
    async run({ page }) {
      const sent = answered(page, "POST", "/api/download");
      await page.getByRole("button", { name: "Archiver sur le serveur" }).click();
      await sent;
    },
  },
  {
    // [A17] « Importer des fichiers audio » with two files: one `POST /upload`
    // per file, in order, then the leaf's list and its quota bar, once.
    name: "upload",
    web: "webapp/src/routes/Library.svelte:507 onFiles (one file per request)",
    // The new rows' covers are the SCREEN's.
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await onPlaylists(page, base);
    },
    async run({ page }) {
      const files = audioFiles();
      const usage = answered(page, "GET", "/api/upload/usage");
      await page.locator('input[type="file"]').first().setInputFiles(files);
      await usage;
      await page.getByRole("tabpanel", { name: "Mes fichiers" }).waitFor();
    },
  },
];
