// The library player (components/Player.svelte), as the SPA plays a title of a
// playlist (the reference), recorded by test/wire/run.mjs. The native half:
// mobile/rust/crates/nz-core/tests/wire_playback.rs.
//
// Inventory: docs/parity/04-playback.md (the row numbers in each `web`), and
// docs/parity/06-track-actions.md row 31 (the radio of a title).
// Seed (run.mjs SEED) plus `server` below: a real pink-noise FLAC archived as
// the first twelve titles (`--audio`, 177 s each as listed), a known loudness
// on them (`--audio-gain`), and `--share-playlist`: « Nuits d'été », those
// twelve then eight unarchived ones (ids.share.playlist), which bench OWNS — a
// playlist of its library whose rows play for real. The settings are the web's
// defaults (stores.js): quality FLAC, normalisation off, silence trim on at
// -45 dB, no crossfade, preload of the next title on.
//
// What a player contract compares: the audio (method, path, query of each
// stream, its background flag), the silence bounds, the next title's head and
// whole file, the archive ask, the listen. Not:
//  - the `Range` a browser adds to every media request (`loose`);
//  - the covers (the screen's and the player bar's own loaders), the tempo and
//    genre verdict (`POST /analyses`, row A11, the visualiser's) and the lyrics
//    (`GET /lyrics/`, row A12): rows of their own, on timers of their own,
//    which interleave with the audio differently on every run (`ignore`).
//
// Every `run` ends on an EVENT (the page's own audio clock, the response the
// action owes), then run.mjs lets the page go quiet.
import { execFileSync } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

// The audio the native half generates the same way (wire_playback.rs#noise).
const dir = mkdtempSync(join(tmpdir(), "nz-wire-playback-"));
const FLAC = join(dir, "noise.flac");
execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", "anoisesrc=d=40:c=pink:r=22050:a=0.3",
  "-ac", "1", FLAC]);

const server = ["--audio", FLAC, "--audio-gain", "-6.2", "--share-playlist"];
const loose = ["Range"];
const ignore = ["/api/cover/", "/api/analyses", "/api/lyrics/"];

/** The request the action ends on: an event, never a sleep. */
const answered = (page, method, path, timeout = 30000) =>
  page.waitForResponse(
    (r) => {
      if (r.request().method() !== method) return false;
      const p = new URL(r.url()).pathname;
      return path instanceof RegExp ? path.test(p) : p.endsWith(path);
    },
    { timeout },
  );

/** « Nuits d'été »'s page, its rows painted and its copy in. */
async function openPlaylist({ page, base, ids }) {
  await page.goto(base + "/app/#/playlist/" + ids.share.playlist);
  await page.locator(".row.track").first().waitFor();
  await page.waitForLoadState("networkidle");
}

/** The player's own clock (`window.__nsAudioPath`) is past `s` on a playing element. */
async function sounding(page, s = 0.3) {
  await page.waitForFunction(
    (at) => {
      const p = window.__nsAudioPath?.();
      return p && p.paused === false && p.t > at;
    },
    s,
    { timeout: 30000 },
  );
}

/** A tap on row `index`'s play button, then the sound and the whole start: the
 *  next title's head and file (3 s, `PREFETCH_DELAY`) and its archive ask (4 s,
 *  `ARCHIVE_DELAY`) — the event the start ends on. */
async function tapAndStart(page, index) {
  const archived = answered(page, "POST", "/api/download");
  await page.locator(".row.track").nth(index).locator("button.play").click({ force: true });
  await sounding(page);
  await archived;
}

export const actions = [
  {
    // [A1, A2, A9, A15, A16, A17] A cold tap on the first title.
    name: "tap",
    web: "webapp/src/components/Player.svelte:1225 loadTrackInner (TrackRow « Lire » → stores.js#playQueue)",
    server,
    loose,
    ignore,
    setup: openPlaylist,
    async run({ page }) {
      await tapAndStart(page, 0);
    },
  },
  {
    // [A21, A1, A9, A16, A17] « Suivant » (the player bar) once the first title has played
    // a while and its preload is done: the next title from the device, the
    // listen of the first, the bounds and preload of the one after.
    name: "next",
    web: "webapp/src/components/Player.svelte:748 closeListen/flushListen + the prefetch block (PlayerBar « Suivant » → player.skipNext)",
    server,
    loose,
    ignore,
    async setup(ctx) {
      await openPlaylist(ctx);
      await tapAndStart(ctx.page, 0);
    },
    async run({ page }) {
      const listened = answered(page, "POST", "/api/listen");
      const archived = answered(page, "POST", "/api/download");
      await page.locator(".bar button.next, button.next").first().click();
      await listened;
      await archived;
    },
  },
  {
    // An episode left in the middle (« Suivant »): its place reaches the server
    // BEHIND the title chosen, with the listen — ONE `POST /api/podcast/progress`.
    // It resumes at 20 s (a position the server had) so the place is worth
    // keeping (8 s and more) without ten seconds of playing.
    name: "leave-episode",
    web: "webapp/src/components/Player.svelte leaveLoadedEpisode → podcastProgress.js#leaveEpisode/sendLeftEpisodes (flushListen)",
    server: [...server, "--podcasts"],
    loose,
    unordered: true, // both leave in one tick, logged as their answers do
    // What the next title itself asks is `next`'s.
    ignore: [...ignore, "/api/podcast/cover/", "/api/stream/", "/api/audio/edges", "/api/download", "/api/track/", "/api/remote/"],
    async setup({ page, base, ids }) {
      await page.goto(`${base}/app/#/podcast/${ids.podcast.show}`);
      const row = page.locator(".episodes li").first();
      await row.waitFor();
      await page.evaluate(async (episode_id) => {
        const saved = await fetch("/api/podcast/progress", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ episode_id, position: 20, duration: 40, finished: false }),
        });
        await saved.text(); // read, or it stays in flight for good
      }, ids.podcast.ready);
      const pulled = answered(page, "GET", "/api/podcast/progress");
      await page.reload();
      await pulled;
      await row.locator(".pl").click();
      await sounding(page, 20.3);
    },
    async run({ page, ids }) {
      // The place of the episode LEFT: the next one sends its own 8 s later.
      const place = page.waitForResponse((r) => {
        if (!r.url().endsWith("/api/podcast/progress") || r.request().method() !== "POST") return false;
        return r.request().postDataJSON().episode_id === ids.podcast.ready;
      }, { timeout: 30000 });
      const listened = answered(page, "POST", "/api/listen");
      await page.locator(".bar button.next, button.next").first().click();
      await place;
      await listened;
    },
  },
  {
    // [06-track-actions row 31] A playlist row's ⋯ → « Lancer la radio », nothing
    // playing: the station is asked FIRST, and nothing plays until it answers;
    // then the seed, then what sounds like it (`startTrackRadio`). `--archived`
    // gives the library the vectors a station is drawn from; the draw is fresh
    // on every call, so the contract ends once the seed sounds: the next
    // title's preload is `tap`'s, and the bounds are too. That preload starts
    // 3 s after the title, on a timer: a machine slow enough for the page to
    // still be busy then had it in the recording (5 lines for 2, at a load of
    // 20), hence `until` its first request, the next title's head.
    name: "radio",
    web: "webapp/src/lib/actions.js:870 startTrackRadio (lib/trackmenu.js « Lancer la radio »)",
    server: [...server, "--archived"],
    loose,
    ignore: [...ignore, "/api/audio/edges/"],
    until: (line) => line.p.startsWith("/api/stream/") && line.p.endsWith("/head"),
    setup: openPlaylist,
    async run({ page }) {
      await page.getByRole("main").getByRole("button", { name: "Plus d'options" }).first().click();
      const station = answered(page, "GET", /^\/api\/radio\/track\//);
      await page.getByRole("menuitem", { name: "Lancer la radio" }).click();
      await station;
      await sounding(page);
    },
  },
];
