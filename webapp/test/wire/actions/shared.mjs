// A playlist shared BY LINK (#/shared/playlist/<token>, routes/SharedPlaylist.svelte),
// as the SPA plays it (the reference), recorded by test/wire/run.mjs. The native
// half: mobile/rust/crates/nz-core/tests/wire_shared.rs.
//
// Inventory: docs/parity/01-playlists.md row 45.
// Seed (run.mjs SEED) plus `server` below: a real pink-noise FLAC archived as the
// first twelve titles (`--audio`), a known loudness on them (`--audio-gain`),
// and `--share-playlist`: « Nuits d'été », those twelve then eight unarchived
// ones (ids.share.playlist). The link is minted in `setup` by the owner, the
// way the share sheet does it (`POST /api/playlist/<id>/share`).
//
// What a contract can compare about AUDIO: the method, the path and the query
// of each stream request (`?q=OPUS_128`, `&start=`). Not the `Range` a browser
// adds to every media request (`bytes=0-`: Chrome's own, the native engine
// sends none on a fresh open), so `loose: ["Range"]` drops that header on both
// halves (run.mjs, `Bench::assert_wire`). The covers the list painted are the
// page's and the bar's, left out (`ignore`).
//
// Every `run` ends on an EVENT (an audio clock past a mark, a download), then
// run.mjs lets the page go quiet.
import { execFileSync } from "node:child_process";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { dataSaver } from "../../harness.mjs";

// The audio the native half generates the same way (wire_shared.rs#noise): 180 s
// of pink noise, so its Opus 128 runs at the full rate (a pure tone would be
// encoded far below it) and a seek to SEEK_TO_S lands inside the file. Mono
// 22 kHz keeps the twelve archived copies small.
const dir = mkdtempSync(join(tmpdir(), "nz-wire-shared-"));
const FLAC = join(dir, "noise.flac");
execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", "anoisesrc=d=180:c=pink:r=22050:a=0.3",
  "-ac", "1", FLAC]);

const server = ["--audio", FLAC, "--audio-gain", "-6.2", "--share-playlist"];
const loose = ["Range"];
// The covers are the SCREEN's (a list row, the bar), each platform loads them
// its own way (Cover.svelte's retry, the native image loader): the player's
// contract is the audio and the download.
const ignore = ["/api/shared/playlist/{token}/cover/"];

/** Where a seek lands, in seconds into the first title (listed 177 s by the
 *  seed): past what a phone's link has delivered a second after « Lire » — the
 *  case the `&start=` re-ask exists for (`SEEK_TO_S` in wire_shared.rs). */
const SEEK_TO_S = 165;

/** A slow mobile link (128 KB/s, Chrome's own throttle): a second after « Lire »
 *  the element holds a few seconds of the title, so a seek far ahead is not
 *  `seekable` and the page re-asks the server from there. On a loopback link
 *  the whole title is in before the finger moves, and the seek is local. */
async function slowLink(page) {
  const cdp = await page.context().newCDPSession(page);
  await cdp.send("Network.enable");
  await cdp.send("Network.emulateNetworkConditions", {
    offline: false,
    latency: 40,
    downloadThroughput: 128 * 1024,
    uploadThroughput: 128 * 1024,
  });
}

/** The owner mints the link (the share sheet's `POST`), then opens the page as
 *  a holder of it: the list painted, its covers in. */
async function openShared(ctx) {
  const { page, base, ids } = ctx;
  const r = await page.request.fetch(`${base}/api/playlist/${ids.share.playlist}/share`, {
    method: "POST",
    data: {},
  });
  if (!r.ok()) throw new Error(`the owner's share answered ${r.status()}`);
  const link = (await r.json()).link;
  const token = link.token || decodeURIComponent(link.url.split("/").pop());
  await page.addInitScript(dataSaver);
  await page.evaluate(dataSaver); // the same document: only its hash changes
  await page.goto(`${base}/app/#/shared/playlist/${encodeURIComponent(token)}`);
  await page.locator(".tracks li").first().waitFor();
  await page.waitForLoadState("networkidle");
}

/** The page's own audio clock is past `s` on the row at `index`. */
async function sounding(page, index, s = 0.3) {
  await page.waitForFunction(
    ([i, at]) =>
      document.querySelectorAll(".tracks li")[i]?.classList.contains("current") &&
      document.querySelector("audio").currentTime > at,
    [index, s],
    { timeout: 30000 },
  );
}

/** « Lire »: the first title of the list, as Opus 128. */
async function playAll(page) {
  await page.getByRole("button", { name: /^Lire$/ }).first().click();
  await sounding(page, 0);
}

export const actions = [
  {
    name: "play-all",
    web: "webapp/src/routes/SharedPlaylist.svelte:205 playAll (« Lire ») → playSeq → setSrc → streamUrl",
    server,
    loose,
    ignore,
    setup: openShared,
    async run({ page }) {
      await playAll(page);
    },
  },
  {
    name: "next",
    web: "webapp/src/routes/SharedPlaylist.svelte:249 next (« Titre suivant ») → playSeq(pos + 1)",
    server,
    loose,
    ignore,
    async setup(ctx) {
      await openShared(ctx);
      await playAll(ctx.page);
    },
    async run({ page }) {
      await page.getByRole("button", { name: "Titre suivant" }).click();
      await sounding(page, 1);
    },
  },
  {
    // « Lire », then a seek far ahead on a slow link: ONE action, because
    // run.mjs waits for the page to go quiet between `setup` and `run`, and by
    // then the whole title would be in (a local seek, nothing asked).
    name: "seek",
    web: "webapp/src/routes/SharedPlaylist.svelte:285 seekTo (the Position bar) → setSrc(current, T) → `&start=`",
    server,
    loose,
    ignore,
    async setup(ctx) {
      await openShared(ctx);
      await slowLink(ctx.page);
    },
    async run({ page }) {
      await playAll(page);
      // The bar spans the LISTED length (0…1000): the value a finger leaves at
      // SEEK_TO_S seconds, as `onSeekChange` reads it.
      await page.evaluate((at) => {
        const bar = document.querySelector('input[aria-label="Position"]');
        const [m, s] = document.querySelector(".prog .t:last-child").textContent.split(":").map(Number);
        bar.value = String(Math.round((at / (m * 60 + s)) * 1000));
        bar.dispatchEvent(new Event("input", { bubbles: true }));
        bar.dispatchEvent(new Event("change", { bubbles: true }));
      }, SEEK_TO_S);
      // The slice the page asked for sounds: its own clock starts at 0.
      await page.waitForFunction(
        () => {
          const a = document.querySelector("audio");
          return a.currentSrc.includes("start=") && a.currentTime > 0.3;
        },
        null,
        { timeout: 30000 },
      );
    },
  },
  {
    name: "download",
    web: "webapp/src/routes/SharedPlaylist.svelte:398 download (a row's « Télécharger ») → probe (HEAD) → the anchor's GET",
    server,
    loose,
    ignore,
    setup: openShared,
    async run({ page }) {
      const [dl] = await Promise.all([
        page.waitForEvent("download", { timeout: 60000 }),
        page.locator(".tracks li").nth(3).locator(".rowdl").click(),
      ]);
      await dl.path();
    },
  },
];
