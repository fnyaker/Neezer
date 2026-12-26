// The track menu (lib/trackmenu.js) and the card menus, as the SPA does them
// (the reference), recorded by test/wire/run.mjs. The native half:
// nz-core/tests/wire_trackactions.rs.
//
// Inventory: docs/parity/06-track-actions.md (the row numbers in each `web`).
// Seed (run.mjs SEED): « Playlist 0 … » (ids.big, 6 titles) and « Playlist 1 … »
// (ids.small, 12 titles), bench's own, 4 favourites. Every action starts on
// « Playlist 1 »'s page and opens the FIRST row's ⋯ (« Plus d'options »).
// `--lost-upload` (tools/perf_api.py) puts there an upload whose file is gone,
// the twin of the playlist's next title: the replacement sheet finds that
// twin, and its deletion goes through without Deezer.
//
// Each `run` ends on the response its gesture causes (an event, never a sleep),
// then run.mjs lets the page go quiet (1.5 s): the debounced
// `GET /me/playlists` 600 ms after a write is waited for by name.

import { execFileSync } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

// A real audio file the person picks for « Importer mon fichier » (row 16): 3 s
// of a tone, tagged, as FLAC — what `/api/upload` imports on the spot. The
// native half makes the same file (wire_trackactions.rs#own_file).
const ownDir = mkdtempSync(join(tmpdir(), "nz-wire-own-"));
const OWN_FILE = join(ownDir, "mon-titre.flac");
execFileSync("ffmpeg", ["-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
  "-metadata", "title=Mon titre", "-metadata", "artist=Moi", OWN_FILE]);

/** The request the action ends on: an event, never a sleep. */
const answered = (page, method, path) =>
  page.waitForResponse(
    (r) => {
      if (r.request().method() !== method) return false;
      const p = new URL(r.url()).pathname;
      return path instanceof RegExp ? path.test(p) : p.endsWith(path);
    },
    { timeout: 20000 },
  );

/** A playlist's page, its title painted and its edits unlocked (the fresh copy is in). */
async function openPlaylist(page, base, id) {
  await page.goto(base + "/app/#/playlist/" + id);
  await page.getByRole("heading", { level: 1, name: /^Playlist / }).waitFor();
  await page.waitForLoadState("networkidle");
}

/** One entry of the menu a ⋯ just opened (ContextMenu.svelte). */
const menuItem = (page, name) => page.getByRole("menuitem", { name });

/** The page of the first title's artist, everything it reads of its own accord
 *  read (the seed's `ids.artist` may hold no title in a library this small). */
async function openArtist(page, base, playlist) {
  const id = await page.evaluate(
    async (pl) => (await (await fetch("/api/playlist/" + pl)).json()).tracks[0].artist.deezer_id,
    playlist,
  );
  await page.goto(base + "/app/#/artist/" + id);
  await page.getByRole("heading", { level: 1 }).waitFor();
  await page.waitForLoadState("networkidle");
}

/** The artist page's « … » → « Je n'aime pas cet artiste », up to its « Annuler ». */
async function dislikeArtist(page) {
  await page.getByRole("button", { name: "Plus d'actions" }).first().click();
  const sent = answered(page, "POST", "/api/discover/mute");
  await menuItem(page, "Je n'aime pas cet artiste").click();
  await sent;
  await toastAction(page, "Annuler").waitFor();
}

/** The first row's ⋯ on the open playlist page (lib/trackmenu.js#buildTrackMenu). */
async function firstRowMenu(page) {
  await page.getByRole("main").getByRole("button", { name: "Plus d'options" }).first().click();
}

/** The toast's own button (Toasts.svelte, `.toast.with-action`). */
const toastAction = (page, name) => page.locator(".toast.with-action").getByRole("button", { name, exact: true });

/** The replacement sheet of the first row (ReplaceSheet.svelte), its candidates read. */
async function openReplace(page) {
  await firstRowMenu(page);
  const read = answered(page, "GET", /^\/api\/replace\/candidates\//);
  await menuItem(page, "Remplacer le titre…").click();
  await read;
  return page.locator(".sheet").filter({ has: page.getByRole("heading", { name: "Remplacer le titre" }) });
}


/** ⋯ → « Partager… » on the first row: the sheet opens on « Lien » and reads
 *  the live link (`ShareSheet.svelte#loadLink`, one GET). */
async function openShare(page) {
  await firstRowMenu(page);
  const read = answered(page, "GET", /^\/api\/track\/[^/]+\/share$/);
  await menuItem(page, "Partager…").click();
  await read;
  return page.getByRole("dialog", { name: "Partager" });
}

/** A tab of the share sheet that draws the timeline: its one waveform read. */
async function shareTab(page, sheet, name) {
  const wave = answered(page, "GET", /^\/api\/share\/waveform\//);
  await sheet.getByRole("tab", { name }).click();
  await wave;
}

/** « Télécharger » (`ShareSheet.svelte#download`, an `<a download>`): the file
 *  the browser saved, to its last byte. */
async function saveFile(page, sheet) {
  const [file] = await Promise.all([
    page.waitForEvent("download", { timeout: 60000 }),
    sheet.getByRole("button", { name: "Télécharger", exact: true }).click(),
  ]);
  await file.path();
}

// Every title archived (one silent WAV, 60 s), so the share routes answer
// bytes; the share contracts are about the sheet, not the player.
const archivedAll = ["--audio-all", "--audio-all-seconds", "60"];

export const actions = [
  {
    // [5] ⋯ → « Ajouter aux favoris » (or « Retirer des favoris », whichever the
    // first row offers: the body's keys are the same) → `toggleFavorite`.
    name: "favorite",
    web: "webapp/src/lib/actions.js:713 toggleFavorite (lib/trackmenu.js « Ajouter aux favoris »)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      await firstRowMenu(page);
      const sent = answered(page, "POST", "/api/favorite");
      await menuItem(page, /^(Ajouter aux|Retirer des) favoris$/).click();
      await sent;
    },
  },
  {
    // [6] ⋯ → « Je n'aime pas » → `toggleDislike`: one POST. Nothing plays, so
    // no title is skipped (the generated-queue skip is the player's, row 6).
    name: "dislike",
    web: "webapp/src/lib/actions.js:750 toggleDislike (lib/trackmenu.js « Je n'aime pas »)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      await firstRowMenu(page);
      const sent = answered(page, "POST", "/api/dislike");
      await menuItem(page, "Je n'aime pas").click();
      await sent;
      await toastAction(page, "Annuler").waitFor();
    },
  },
  {
    // [7] The dislike's toast → « Annuler »: `toggleDislike(track, {quiet:true})`,
    // one POST back, and no toast of its own.
    name: "dislike-undo",
    web: "webapp/src/lib/actions.js:785 « Annuler » → toggleDislike(track, { quiet: true })",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await firstRowMenu(page);
      const sent = answered(page, "POST", "/api/dislike");
      await menuItem(page, "Je n'aime pas").click();
      await sent;
      await toastAction(page, "Annuler").waitFor();
    },
    async run({ page }) {
      const sent = answered(page, "POST", "/api/dislike");
      await toastAction(page, "Annuler").click();
      await sent;
    },
  },
  {
    // Artist page's « … » → « Je n'aime pas cet artiste »: ONE POST /discover/mute.
    name: "artist-dislike",
    web: "webapp/src/lib/actions.js toggleArtistDislike (lib/trackmenu.js#artistDislikeItem)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openArtist(page, base, ids.small);
    },
    async run({ page }) {
      await dislikeArtist(page);
    },
  },
  {
    // Its toast → « Annuler »: ONE DELETE, and no toast of its own.
    name: "artist-dislike-undo",
    web: "webapp/src/lib/actions.js toggleArtistDislike(artist, { quiet: true })",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openArtist(page, base, ids.small);
      await dislikeArtist(page);
    },
    async run({ page }) {
      const sent = answered(page, "DELETE", "/api/discover/mute");
      await toastAction(page, "Annuler").click();
      await sent;
    },
  },
  {
    // [10] ⋯ → « Ajouter à une playlist… »: the picker reads the `playlists`
    // store, filled at boot, and asks once which lists already hold the title.
    name: "picker-open",
    web: "webapp/src/components/PlaylistPicker.svelte loadList → actions.js:93 userPlaylists(false)",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      await firstRowMenu(page);
      const holding = answered(page, "GET", /^\/api\/track\/[^/]+\/playlists$/);
      await menuItem(page, "Ajouter à une playlist…").click();
      await page.getByRole("dialog", { name: "Ajouter à une playlist" }).getByRole("checkbox").first().waitFor();
      await holding;
    },
  },
  {
    // [9] The one-tap « Ajouter à « Playlist 0 … » » the menu offers once a title
    // went there (`lastPlaylist`): the add, then the debounced list refetch.
    name: "add-to-last",
    web: "webapp/src/lib/trackmenu.js:166 « Ajouter à « <dernière> » » → actions.js:914 addTrackToPlaylist",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await firstRowMenu(page);
      await menuItem(page, "Ajouter à une playlist…").click();
      const picker = page.getByRole("dialog", { name: "Ajouter à une playlist" });
      const added = answered(page, "POST", `/playlist/${ids.big}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await picker.getByRole("checkbox", { name: /^Ajouter à « Playlist 0 / }).click();
      await added;
      await refetch;
      await picker.getByRole("button", { name: "Terminé" }).click();
    },
    async run({ page, ids }) {
      await page.getByRole("main").getByRole("button", { name: "Plus d'options" }).nth(1).click();
      const added = answered(page, "POST", `/playlist/${ids.big}/tracks`);
      const refetch = answered(page, "GET", "/me/playlists");
      await menuItem(page, /^Ajouter à « Playlist 0 /).click();
      await added;
      await refetch;
    },
  },
  {
    // [11] The picker's « Nouvelle playlist » → a name → « Créer et ajouter »:
    // `createPlaylistFrom(title, [trackRef])`, then the debounced refetch.
    name: "picker-create",
    web: "webapp/src/components/PlaylistPicker.svelte:205 submit → actions.js:978 createPlaylistFrom",
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      await firstRowMenu(page);
      await menuItem(page, "Ajouter à une playlist…").click();
      const picker = page.getByRole("dialog", { name: "Ajouter à une playlist" });
      await picker.getByRole("button", { name: "Nouvelle playlist" }).click();
      await picker.locator("#pl-name").fill("Contrat");
      const created = answered(page, "POST", "/api/playlists");
      const refetch = answered(page, "GET", "/me/playlists");
      await picker.locator("#pl-name").press("Enter");
      await created;
      await refetch;
    },
  },
  {
    // [12] The queue panel's « Enregistrer en playlist » → a name → Enter:
    // `saveQueueAsPlaylist(title, queueRefs)` — the queue's titles IN ORDER,
    // one `POST /playlists`, then the debounced refetch. The queue is the
    // playlist, played then paused in the setup; what the player itself asks
    // (the audio, its gains and edges, the covers) is the playback inventory's,
    // and `/api/analyses` is a poll due 1.5 s after the play: it fell in or out
    // of the window with the machine's load (2 runs in 4).
    name: "queue-save",
    web: "webapp/src/components/QueueList.svelte:280 openQueueSave → PlaylistPicker.svelte submit → actions.js:999 saveQueueAsPlaylist",
    server: ["--audio-all", "--audio-all-seconds", "600"],
    ignore: ["/api/cover/", "/api/stream/", "/api/gains", "/api/audio/", "/api/lyrics/", "/api/analysis/", "/api/analyses", "/api/history", "/api/scrobble", "/api/track/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      const streaming = answered(page, "GET", /^\/api\/stream\//);
      await page.locator('button.play[aria-label="Lire"]').first().click({ force: true });
      await streaming;
      await page.locator('button.pp[aria-label="Pause"]').first().click();
      await page.locator('button[aria-label="File d\'attente"]').first().click();
      await page.locator(".qsave").first().waitFor();
    },
    async run({ page }) {
      await page.locator(".qsave").first().click();
      const sheet = page.getByRole("dialog", { name: "Enregistrer la file en playlist" });
      await sheet.locator("#pl-name").fill("Ma file");
      const created = answered(page, "POST", "/api/playlists");
      const refetch = answered(page, "GET", "/me/playlists");
      await sheet.locator("#pl-name").press("Enter");
      await created;
      await refetch;
    },
  },
  {
    // [15] ⋯ → « Remplacer le titre… » (the sheet reads its candidates: the
    // lost upload's archived twin) → « Remplacer »: `applyReplacement` —
    // `POST /replace`, then at once the list's refresh (debounced) and
    // `loadFavorites(true)`, then the job's first status read 1 s later, and
    // the list's refresh again once the job says it is over (`watchJob`).
    name: "replace",
    web: "webapp/src/lib/replace.js:73 applyReplacement + :266 watchJob (ReplaceSheet.svelte replaceWith)",
    server: ["--lost-upload"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      const sheet = await openReplace(page);
      const sent = answered(page, "POST", "/api/replace");
      const status = answered(page, "GET", /^\/api\/replace\/status\//);
      await sheet.getByRole("button", { name: "Remplacer", exact: true }).first().click();
      await sent;
      await status;
    },
  },
  {
    // [18] ⋯ → « Remplacer le titre… » → « Supprimer ce titre » twice (the
    // sheet asks once): `DELETE /track/<ref>`, the same refreshes and job
    // following as a replacement.
    name: "delete",
    web: "webapp/src/components/ReplaceSheet.svelte:196 removeTrack + replace.js:266 watchJob",
    server: ["--lost-upload"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      const sheet = await openReplace(page);
      await sheet.getByRole("button", { name: /^Supprimer ce titre/ }).click();
      const sent = answered(page, "DELETE", /^\/api\/track\//);
      const status = answered(page, "GET", /^\/api\/replace\/status\//);
      await sheet.getByRole("button", { name: "Confirmer la suppression" }).click();
      await sent;
      await status;
    },
  },
  {
    // [42] A playlist card that came from Deezer (`deezer_id`) → its menu →
    // « Ajouter aux favoris »: `toggleEntityFavorite("playlist", id, true, {title})`.
    name: "entity-favorite-playlist",
    web: "webapp/src/lib/trackmenu.js:318 buildEntityMenu « Ajouter aux favoris » → actions.js:822 toggleEntityFavorite",
    server: ["--deezer-playlist"],
    ignore: ["/api/cover/"],
    async setup({ page, base }) {
      await page.goto(base + "/app/#/library/playlists");
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).waitFor();
    },
    async run({ page }) {
      await page.getByRole("tabpanel", { name: "Playlists" }).getByRole("button", { name: /^Playlist 1 / }).click({ button: "right" });
      const sent = answered(page, "POST", "/favorite/playlist");
      await menuItem(page, "Ajouter aux favoris").click();
      await sent;
      await page.getByText("Ajouté à tes favoris").waitFor();
    },
  },
  {
    // [28] « Partager… » → « Fichier complet » (the tab draws the timeline:
    // one waveform read) → « Télécharger »: the archive as it is, through an
    // `<a download>` — no `fmt`, and no `X-NS-Background` (a file the person
    // asked for, not background work).
    name: "share-file",
    web: "webapp/src/components/ShareSheet.svelte:149 setMode(full) → loadWave, :916 download → api.shareFileUrl",
    server: archivedAll,
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await openShare(page);
    },
    async run({ page }) {
      const sheet = page.getByRole("dialog", { name: "Partager" });
      await shareTab(page, sheet, "Fichier complet");
      await saveFile(page, sheet);
    },
  },
  {
    // [27] « Partager… » → « Extrait » (one waveform read) → « Télécharger »:
    // the default selection (nothing plays: 0 → 30 s), MP3, through an
    // `<a download>`, no `X-NS-Background`.
    name: "share-clip",
    web: "webapp/src/components/ShareSheet.svelte:149 setMode(clip) → loadWave, :916 download → api.shareClipUrl",
    server: archivedAll,
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await openShare(page);
    },
    async run({ page }) {
      const sheet = page.getByRole("dialog", { name: "Partager" });
      await shareTab(page, sheet, "Extrait");
      await saveFile(page, sheet);
    },
  },
  {
    // [26] « Extrait » → « Pré-écoute »: the sheet's own element on the
    // archived file, `GET /api/stream/<ref>` (no `q`: the stream as it is,
    // its byte ranges make a seek instant), never a cut clip. Normalization
    // is off by default (`fx.normalize`), so no `/gains`. The `Range` a media
    // element adds is the browser's transport (`loose`).
    name: "share-preview",
    web: "webapp/src/components/ShareSheet.svelte:401 togglePreview → ensurePreview → api.streamUrl(ref)",
    server: archivedAll,
    ignore: ["/api/cover/"],
    loose: ["Range"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      const sheet = await openShare(page);
      await shareTab(page, sheet, "Extrait");
    },
    async run({ page }) {
      const sheet = page.getByRole("dialog", { name: "Partager" });
      const stream = answered(page, "GET", /^\/api\/stream\//);
      await sheet.getByRole("button", { name: "Pré-écoute" }).click();
      await stream;
      await sheet.locator(".wave-tools").getByRole("button", { name: "Pré-écoute" }).click();
    },
  },
  {
    // [26] The same, with normalization on (Réglages → « Normale »): the tab
    // that draws the timeline also learns the title's loudness when the row
    // has none (`ensurePreviewGain` → `primeGains`: ONE `POST /gains`), then
    // « Pré-écoute » streams the file as above.
    name: "share-preview-normalized",
    web: "webapp/src/components/ShareSheet.svelte:149 setMode(clip) → ensurePreviewGain → gaincache.js primeGains; :401 togglePreview",
    server: archivedAll,
    ignore: ["/api/cover/"],
    loose: ["Range"],
    async setup({ page, base, ids }) {
      await page.evaluate(() => localStorage.setItem("fx.normalize", JSON.stringify("medium")));
      await page.reload();
      await openPlaylist(page, base, ids.small);
      await openShare(page);
    },
    async run({ page }) {
      const sheet = page.getByRole("dialog", { name: "Partager" });
      const gains = answered(page, "POST", "/api/gains");
      await shareTab(page, sheet, "Extrait");
      await gains;
      const stream = answered(page, "GET", /^\/api\/stream\//);
      await sheet.getByRole("button", { name: "Pré-écoute" }).click();
      await stream;
      await sheet.locator(".wave-tools").getByRole("button", { name: "Pré-écoute" }).click();
    },
  },
  {
    // [20] ⋯ → « Étiqueter le genre… »: the vocabulary and this title's own tag
    // read TOGETHER (`Promise.all`, a failing track read is `null`), then the
    // first chip: `POST /genre/label {track, tag}`, and the verdict re-read so
    // the player adopts the label now (`refreshVerdict`).
    name: "genre-tag",
    web: "webapp/src/components/GenreTagSheet.svelte:66 load (Promise.all) + :117 apply → :146 refreshVerdict",
    ignore: ["/api/cover/"],
    // The status and the title's own genres leave in one tick.
    unordered: true,
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      await firstRowMenu(page);
      const status = answered(page, "GET", "/api/genre/status");
      const own = answered(page, "GET", /^\/api\/genre\/track\//);
      await menuItem(page, "Étiqueter le genre…").click();
      await Promise.all([status, own]);
      const sheet = page.locator(".sheet").filter({ has: page.getByRole("heading", { name: "Donner un genre" }) });
      const verdict = answered(page, "GET", /^\/api\/analysis\//);
      await sheet.locator("button.chip").first().click();
      await verdict;
    },
  },
  {
    // [16] ⋯ → « Remplacer le titre… » → « Importer mon fichier » (a file
    // picked): `api.upload` (multipart, no `X-NS-Background`), then
    // `replaceWith(r.imported[0])` — the replacement of row 15 by the
    // imported row's uuid, its refreshes and its job.
    name: "replace-upload",
    web: "webapp/src/components/ReplaceSheet.svelte:168 onFile → api.upload → replaceWith(imported[0]) → replace.js:73 applyReplacement",
    server: ["--lost-upload"],
    ignore: ["/api/cover/"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
    },
    async run({ page }) {
      const sheet = await openReplace(page);
      const sent = answered(page, "POST", "/api/replace");
      const status = answered(page, "GET", /^\/api\/replace\/status\//);
      await sheet.locator('input[type="file"]').setInputFiles(OWN_FILE);
      await sent;
      await status;
    },
  },
  {
    // [17] ⋯ → « Remplacer le titre… » → a candidate's « Écouter »: its own
    // element on `GET /api/stream/<ref>` at the quality the person listens at
    // (`quality`, FLAC by default: no `q`), its volume from the row's gain —
    // no `/gains`. Then « Arrêter l'écoute ».
    name: "replace-audition",
    web: "webapp/src/lib/replace.js:44 togglePreview → api.streamUrl(trackRef(track), get(quality))",
    server: ["--lost-upload", ...archivedAll],
    ignore: ["/api/cover/"],
    loose: ["Range"],
    async setup({ page, base, ids }) {
      await openPlaylist(page, base, ids.small);
      await openReplace(page);
    },
    async run({ page }) {
      const sheet = page.locator(".sheet").filter({ has: page.getByRole("heading", { name: "Remplacer le titre" }) });
      const stream = answered(page, "GET", /^\/api\/stream\//);
      await sheet.getByRole("button", { name: "Écouter" }).first().click();
      await stream;
      await sheet.getByRole("button", { name: "Arrêter l'écoute" }).first().click();
    },
  },
];
