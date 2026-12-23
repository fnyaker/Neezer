#!/usr/bin/env node
// Sharing a TRACK as a public link, on the real SPA and the real server:
//   · the share sheet opens on "Lien" and asks the server once (no waveform
//     request, no gain request, no provider);
//   · "Partager le lien" creates the capability and hands its URL to the Web
//     Share API (stubbed here), never a file;
//   · a guest with no session opens the page: one HTML response, one cover,
//     ZERO audio bytes until play; then the stream is audio/ogg (Opus);
//   · the page carries the Open Graph / oEmbed / twitter:player tags, an
//     embeddable compact mode, and no sideways overflow at 390 px;
//   · the player: at the default level « Élevée » the measured output of a
//     known-loudness title (a 440 Hz tone at −12 dBFS, gain −6.2 dB) is
//     −(−6.2 + 18.4) + 8 = −4.2 dB; « Désactivée » gives 0 dB; the volume bar
//     at 50 % gives −6.0 dB; both choices survive a reload (localStorage);
//   · « Télécharger » saves a playable, tagged MP3 320 (ffprobe), HEAD first;
//   · Réglages → Compte lists the link and revoking it kills the page on the
//     very next request.
//
//   npm run build && node test/share/run.mjs      (SHOTS=<dir> keeps pictures)
//
// Runs tools/perf_api.py --serve with a real tone FLAC archived as the first twelve
// tracks and a real cover.jpg on every album (Deezer off). The link targets the
// first of those twelve, whose exact title/artist the tool puts in `ids.share`.
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { execFileSync, spawnSync } from "node:child_process";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { gzipSync } from "node:zlib";
import { loadPlaywright, startServer, login, checker, dataSaver } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const SHOTS = process.env.SHOTS || null;
mkdirSync("/tmp/opencode", { recursive: true });
const tmp = mkdtempSync("/tmp/opencode/share-bench-");
const WAV = join(tmp, "tone.flac");
// The track has to be a real file: the public stream transcodes it to Opus.
// A steady tone at a KNOWN level, so the loudness the page applies can be
// measured at its output.
const GAIN_DB = -6.2;
execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", "sine=f=440:d=20", "-af", "volume=-12dB",
  "-ar", "48000", "-ac", "2", WAV]);
// The file's own RMS, measured (ffmpeg's mono→stereo upmix is −3 dB per
// channel: never assume it). The limiter adds nothing: its automatic make-up,
// (1/curve(0 dBFS))^0.6, is 1 for a threshold at full scale (it was +0.285 dB
// on everything at −0.5 dB).
const fileDb = +/RMS level dB: (-?[\d.]+)\s*$/m.exec(
  spawnSync("ffmpeg", ["-hide_banner", "-i", WAV, "-af", "astats=measure_perchannel=none", "-f", "null", "-"]).stderr.toString()
)?.[1];
const TONE_RMS = 10 ** (fileDb / 20);
const COVER = resolve(dirname(fileURLToPath(import.meta.url)), "../../../tests/assets/cover.jpg");
const cleanup = () => rmSync(tmp, { recursive: true, force: true });
process.on("exit", cleanup);

const { base, ids, stop } = await startServer([
  "--audio",
  WAV,
  "--covers",
  COVER,
  "--audio-gain",
  String(GAIN_DB),
]);
const { check, state } = checker();
const target = ids.share;
const duration = `${Math.floor(target.duration / 60)}:${String(target.duration % 60).padStart(2, "0")}`;

// A UTF-8 locale: Chromium on Linux names a download in the filesystem's
// charset, and with LANG unset an accented « Artiste - Titre.mp3 » (RFC 5987
// filename*) falls back to « download » — a bench artefact, not the header's.
const browser = await chromium.launch({
  args: ["--autoplay-policy=no-user-gesture-required"],
  env: { ...process.env, LANG: "C.UTF-8", LC_ALL: "C.UTF-8" },
});
try {
  // -- the owner's share sheet ------------------------------------------------
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 900 } });
  await ctx.route(/dzcdn\.net|api\.deezer\.com|scdn\.co/, (r) => r.abort());
  // Headless Chromium has no OS share panel: capture what the app hands it.
  await ctx.addInitScript(() => {
    try {
      Object.defineProperty(navigator, "share", {
        configurable: true,
        value: async (data) => {
          window.__nsShared = data;
        },
      });
    } catch {
      /* no navigator.share: the app falls back to the clipboard */
    }
  });
  const page = await ctx.newPage();
  page.on("pageerror", (e) => console.log("pageerror:", e.message));

  const api = [];
  page.on("request", (r) => {
    const u = r.url();
    if (u.startsWith(base) && /\/api\//.test(u)) api.push({ url: u.slice(base.length), method: r.method() });
  });

  await login(page, base);
  await page.reload();
  await page.waitForTimeout(1400);

  // Find the exact title the tool archived, in the real search screen.
  await page.goto(base + "/app/#/search");
  await page.locator(".bar input").fill(target.title);
  await page.waitForTimeout(1400);
  await page.waitForSelector(".row.track", { timeout: 30000 });
  let rows = page.locator(".row.track").filter({ hasText: target.title }).filter({ hasText: target.artist });
  if ((await rows.count()) > 1) rows = rows.filter({ hasText: duration });
  const row = rows.first();
  check((await row.count()) === 1, `the archived track is findable by its title, artist and duration (${duration})`);
  const box = await row.boundingBox();
  await page.mouse.click(box.x + 24, box.y + 20, { button: "right" });
  await page.waitForSelector(".menu[role=menu]", { timeout: 30000 });
  await page.locator(".menu[role=menu] [role=menuitem]", { hasText: "Partager…" }).first().click();
  await page.waitForSelector(".sheet[role=dialog]", { timeout: 30000 });
  await page.waitForSelector(".linkpane", { timeout: 30000 });

  check(
    (await page.locator(".modes button.on", { hasText: "Lien" }).count()) === 1,
    "the sheet opens on the Lien tab, not the waveform"
  );
  check((await page.locator(".wave-wrap").count()) === 0, "the excerpt waveform is not even mounted");
  const shareGets = api.filter((r) => r.method === "GET" && /^\/api\/track\/[^/]+\/share$/.test(r.url));
  check(shareGets.length === 1, "opening the sheet asks the server ONCE for the live link", `${shareGets.length} GET`);
  const waveCalls = api.filter((r) => r.url.startsWith("/api/share/waveform/"));
  check(waveCalls.length === 0, "and asks for NO waveform (the ffmpeg decode is deferred)", `${waveCalls.length} waveform`);
  const gainCalls = api.filter((r) => /\/gain$/.test(r.url));
  check(gainCalls.length === 0, "and asks for NO ReplayGain (the link preview plays nothing)", `${gainCalls.length} gain`);

  const beforePost = api.length;
  await page.locator(".sheet footer .primary", { hasText: "Partager le lien" }).click();
  await page.waitForFunction(() => window.__nsShared && window.__nsShared.url, { timeout: 30000 });
  const shared = await page.evaluate(() => window.__nsShared);
  const post = api.slice(beforePost).filter((r) => r.method === "POST" && /^\/api\/track\/[^/]+\/share$/.test(r.url));
  check(post.length === 1, "the button creates the capability in ONE POST", `${post.length} POST`);
  check(
    /^http:\/\/127\.0\.0\.1:\d+\/t\/[A-Za-z0-9_-]{16,24}\.[A-Za-z0-9_-]{24}$/.test(shared.url),
    "the shared value is a public /t/<id>.<mac> URL, not a file",
    shared.url
  );
  check(!shared.files, "no File is handed to the share sheet");
  const shown = await page.locator(".linkbox input").inputValue();
  check(shown === shared.url, "the sheet shows the same link it shared");
  if (SHOTS) await page.screenshot({ path: join(SHOTS, "share-sheet-link.png") });

  // -- a guest with no session -------------------------------------------------
  const guestCtx = await browser.newContext({ viewport: { width: 1280, height: 900 }, acceptDownloads: true });
  // Loopback is measured fast enough for the archived FLAC; a guest's link here is not to be measured.
  await guestCtx.addInitScript(dataSaver);
  // The page's Web Audio graph, seen from outside: every GainNode it makes and
  // its limiter (the graph's last node), so the bench can tap the OUTPUT.
  await guestCtx.addInitScript(() => {
    window.__gains = [];
    const AC = window.AudioContext;
    if (!AC) return;
    const g = AC.prototype.createGain;
    AC.prototype.createGain = function () {
      const n = g.call(this);
      window.__gains.push(n);
      return n;
    };
    const dc = AC.prototype.createDynamicsCompressor;
    AC.prototype.createDynamicsCompressor = function () {
      const n = dc.call(this);
      window.__limiter = n;
      return n;
    };
  });
  const guestApi = [];
  const guestPage = await guestCtx.newPage();
  guestPage.on("pageerror", (e) => console.log("guest pageerror:", e.message));
  guestPage.on("request", (r) => {
    const u = r.url();
    if (u.startsWith(base) && /\/api\//.test(u)) guestApi.push({ url: u.slice(base.length), method: r.method() });
  });
  const resp = await guestPage.goto(shared.url, { waitUntil: "load" });
  check(resp.status() === 200, "the guest page answers 200", `${resp.status()}`);
  check(resp.headers()["cache-control"] === "no-store", "and is never cached (revocation is immediate)");
  check(resp.headers()["x-robots-tag"] === "noindex, nofollow", "and stays out of crawlers");
  check(resp.headers()["referrer-policy"] === "no-referrer", "and leaks no referrer");
  const raw = (await resp.body()).length;
  const packed = gzipSync(await resp.body()).length;
  // A whole minimal player in one response (seek, volume, loudness, download,
  // Media Session, the cover's ground): measured 25.9 kB raw / 8.65 kB gzip. The
  // gzip limit was 8.6: a browser without Opus in Ogg is now sent AAC, encoded
  // first, which costs 0.3 kB here. Still under the 14 kB of a connection's first
  // round trip (ten segments), the figure a phone's bad link feels.
  check(raw <= 26_200, `the HTML is small: ${raw} B raw`, `${raw} B`);
  check(packed <= 8_800, `and ${packed} B gzipped`, `${packed} B gzip`);
  const first = await guestPage.evaluate(() => ({
    level: document.querySelector("#nl")?.textContent,
    vol: document.querySelector("#vol")?.value,
    dl: !!document.querySelector("#dl"),
  }));
  check(first.level === "Élevée", "the loudness level is « Élevée » by default", first.level);
  check(first.vol === "100", "the volume bar starts full", first.vol);
  check(first.dl, "the page offers « Télécharger »");
  const streamBefore = guestApi.filter((r) => r.url.endsWith("/stream"));
  check(streamBefore.length === 0, "no audio byte is fetched before the play button", `${streamBefore.length} stream`);
  const preview = await guestPage.evaluate(() => {
    const meta = (p) => document.querySelector(`meta[property='${p}']`)?.content || "";
    const name = (n) => document.querySelector(`meta[name='${n}']`)?.content || "";
    const a = document.querySelector("audio");
    return {
      title: document.title,
      ogType: meta("og:type"),
      ogTitle: meta("og:title"),
      ogImage: meta("og:image"),
      ogAudio: meta("og:audio"),
      twitterPlayer: name("twitter:player"),
      oembed: document.querySelector("link[rel=alternate]")?.href || "",
      preload: a?.preload,
      src: a?.getAttribute("src"),
      dataSrc: a?.getAttribute("data-src"),
      overflow: document.documentElement.scrollWidth - window.innerWidth,
    };
  });
  check(preview.title.includes(target.title), "the page names the title", preview.title);
  check(preview.ogType === "music.song", "Open Graph says music.song", preview.ogType);
  check(preview.ogTitle.includes(target.title), "og:title carries the title", preview.ogTitle);
  check(preview.ogImage.startsWith(base + "/api/shared/track/"), "og:image is the capability cover", preview.ogImage);
  check(preview.ogAudio.endsWith("/stream"), "og:audio points at the Opus stream", preview.ogAudio);
  check(preview.twitterPlayer.includes("embed=1"), "twitter:player points at the compact player", preview.twitterPlayer);
  check(preview.oembed.includes("/api/oembed?url="), "the page discovers its oEmbed endpoint", preview.oembed);
  check(preview.preload === "none" && !preview.src && !!preview.dataSrc, "the audio element is lazy: no src until play");
  check(preview.overflow <= 0, "no horizontal overflow on the page", `${preview.overflow}px`);
  if (SHOTS) await guestPage.screenshot({ path: join(SHOTS, "share-page-desktop.png"), fullPage: true });

  const streamResponses = [];
  guestPage.on("response", (r) => {
    if (r.url().endsWith("/stream")) streamResponses.push(r);
  });
  await guestPage.locator("#play").click();
  await guestPage.waitForFunction(
    () => {
      const a = document.querySelector("#a");
      return a && a.currentTime > 0.2;
    },
    { timeout: 30000 }
  );
  const playing = await guestPage.evaluate(() => {
    const a = document.querySelector("#a");
    return { paused: a.paused, src: a.currentSrc, time: a.currentTime };
  });
  check(!playing.paused && playing.time > 0.2, "the guest player really plays", `${playing.time.toFixed(2)} s`);
  check(playing.src.endsWith("/stream"), "and its source is the capability stream", playing.src);
  check(streamResponses.length >= 1, "the audio request happened after the click", `${streamResponses.length} stream`);
  const streamType = streamResponses[0]?.headers()["content-type"] || "";
  check(streamType.startsWith("audio/ogg"), "the stream is Opus (audio/ogg), never the FLAC", streamType);

  // -- loudness and volume, measured at the graph's OUTPUT -------------------
  // RMS over ~0.6 s from an analyser on the limiter (the last node), in dB
  // against the tone's own RMS.
  const levelDb = () =>
    guestPage.evaluate(async (ref) => {
      const lim = window.__TAP === "pre" ? window.__gains[1] : window.__limiter;
      if (!lim) return null;
      const an = lim.context.createAnalyser();
      an.fftSize = 8192;
      lim.connect(an);
      const buf = new Float32Array(an.fftSize);
      let acc = 0;
      let n = 0;
      await new Promise((r) => setTimeout(r, 250)); // let a ramp (τ 10 ms) settle
      for (let k = 0; k < 8; k++) {
        await new Promise((r) => setTimeout(r, 80));
        an.getFloatTimeDomainData(buf);
        for (const x of buf) acc += x * x;
        n += buf.length;
      }
      lim.disconnect(an);
      return 20 * Math.log10(Math.sqrt(acc / n) / ref);
    }, TONE_RMS);
  const nodes = () => guestPage.evaluate(() => window.__gains.map((g) => +g.gain.value.toFixed(4)));
  const expectHigh = -(GAIN_DB + 18.4) + 8; // −4.2 dB
  const atHigh = await levelDb();
  const gHigh = await nodes();
  check(
    gHigh.length === 2 && Math.abs(gHigh[0] - 10 ** (expectHigh / 20)) < 0.005,
    `« Élevée »: the loudness GainNode is ${expectHigh.toFixed(1)} dB (×${(10 ** (expectHigh / 20)).toFixed(4)})`,
    JSON.stringify(gHigh)
  );
  check(
    atHigh !== null && Math.abs(atHigh - expectHigh) < 0.3,
    `and the measured output is ${atHigh?.toFixed(2)} dB (want ${expectHigh.toFixed(1)} ± 0.3)`,
    `${atHigh}`
  );
  await guestPage.locator("#norm").click();
  await guestPage.locator("#menu button[data-l=off]").click();
  const atOff = await levelDb();
  const gOff = await nodes();
  check(Math.abs(gOff[0] - 1) < 0.005, "« Désactivée »: the loudness GainNode is ×1", JSON.stringify(gOff));
  check(Math.abs(atOff) < 0.3, `and the measured output is ${atOff?.toFixed(2)} dB (want 0 ± 0.3)`, `${atOff}`);
  await guestPage.locator("#vol").evaluate((el) => {
    el.value = "50";
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
  });
  const atHalf = await levelDb();
  const gHalf = await nodes();
  check(Math.abs(gHalf[1] - 0.5) < 0.005, "the volume bar at 50 % sets the volume GainNode to ×0.5", JSON.stringify(gHalf));
  check(
    Math.abs(atHalf - atOff + 6.02) < 0.3,
    `and the output drops by ${(atOff - atHalf).toFixed(2)} dB (want 6.02 ± 0.3)`,
    `${atHalf}`
  );
  const stored = await guestPage.evaluate(() => ({
    norm: localStorage.getItem("neezer.public.norm"),
    vol: localStorage.getItem("neezer.public.volume"),
  }));
  check(stored.norm === "off" && stored.vol === "0.5", "both choices are kept on the device", JSON.stringify(stored));
  await guestPage.reload({ waitUntil: "load" });
  const kept = await guestPage.evaluate(() => ({
    level: document.querySelector("#nl").textContent,
    vol: document.querySelector("#vol").value,
  }));
  check(kept.level === "Désactivée" && kept.vol === "50", "and come back after a reload", JSON.stringify(kept));
  await guestPage.evaluate(() => localStorage.clear());

  // -- « Télécharger »: a HEAD first (the cause of a refusal), then the file --
  const dlCalls = guestApi.length;
  const [download] = await Promise.all([guestPage.waitForEvent("download", { timeout: 60000 }), guestPage.locator("#dl").click()]);
  const mp3 = join(tmp, "dl.mp3");
  await download.saveAs(mp3);
  const dlReqs = guestApi.slice(dlCalls).filter((r) => r.url.endsWith("/download"));
  // (the GET itself is the download: Playwright reports it as one, not as a
  // page request)
  check(
    dlReqs.length === 1 && dlReqs[0].method === "HEAD",
    "the button asks the server first (HEAD: the cause of a refusal), then downloads",
    dlReqs.map((r) => r.method).join(",")
  );
  check(
    download.suggestedFilename() === `${target.artist} - ${target.title}.mp3`.replace(/[\\/:*?"<>|]/g, "_"),
    "the file is named « Artiste - Titre.mp3 »",
    download.suggestedFilename()
  );
  const probe = JSON.parse(
    execFileSync("ffprobe", ["-v", "0", "-show_streams", "-show_format", "-of", "json", mp3]).toString()
  );
  const aud = probe.streams.find((x) => x.codec_type === "audio");
  const tags = Object.fromEntries(Object.entries(probe.format.tags || {}).map(([k, v]) => [k.toLowerCase(), v]));
  check(aud?.codec_name === "mp3" && +aud.bit_rate === 320000, "it is a playable MP3 at 320 kb/s", `${aud?.codec_name} ${aud?.bit_rate}`);
  check(Math.abs(+probe.format.duration - 20) < 0.2, "of the whole title", probe.format.duration);
  check(tags.title === target.title && tags.artist === target.artist, "tagged with its title and artist", JSON.stringify(tags));
  check(
    probe.streams.some((x) => x.disposition?.attached_pic),
    "and its sleeve as the front cover"
  );
  const dlUrl = await guestPage.locator("#dl").evaluate((a) => a.href);
  const dlHead = await guestCtx.request.head(dlUrl);
  check(
    dlHead.headers()["cache-control"] === "no-store" &&
      dlHead.headers()["referrer-policy"] === "no-referrer" &&
      (dlHead.headers()["content-disposition"] || "").startsWith("attachment;"),
    "the download is an attachment, never cached, with no referrer",
    JSON.stringify(dlHead.headers())
  );
  const ranged = await guestCtx.request.get(dlUrl, { headers: { Range: "bytes=0-99" } });
  check(ranged.status() === 206 && (await ranged.body()).length === 100, "once encoded it answers byte ranges", `${ranged.status()}`);
  check(readFileSync(mp3).length > 700_000, "and holds the whole file", `${readFileSync(mp3).length} B`);

  // The compact player an oEmbed consumer embeds.
  const embed = await guestCtx.newPage();
  await embed.goto(shared.url + "?embed=1", { waitUntil: "load" });
  const embedState = await embed.evaluate(() => ({
    cls: document.body.className,
    width: document.querySelector(".card").getBoundingClientRect().width,
    overflow: document.documentElement.scrollWidth - window.innerWidth,
  }));
  check(embedState.cls.includes("embed"), "?embed=1 renders the compact player");
  check(embedState.width <= 680, "the compact card fits an iframe", `${Math.round(embedState.width)}px`);
  check(embedState.overflow <= 0, "and does not scroll sideways", `${embedState.overflow}px`);
  if (SHOTS) await embed.screenshot({ path: join(SHOTS, "share-page-embed.png") });

  const oe = await guestCtx.request.get(
    base + "/api/oembed?url=" + encodeURIComponent(shared.url)
  );
  const oembed = await oe.json();
  check(oe.status() === 200, "the oEmbed endpoint answers", `${oe.status()}`);
  check(oembed.type === "rich" && oembed.html.includes("<iframe"), "with a rich iframe embed", oembed.type);
  check(oembed.width === 480 && oembed.height === 180, "and its own dimensions");
  check((oembed.thumbnail_url || "").includes("/cover?w=640"), "and the 640 px cover", oembed.thumbnail_url);

  // Phone: the same page, one column, no sideways scroll.
  const phoneCtx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    isMobile: true,
    hasTouch: true,
  });
  const phone = await phoneCtx.newPage();
  await phone.goto(shared.url, { waitUntil: "load" });
  const phoneOverflow = await phone.evaluate(
    () => document.documentElement.scrollWidth - window.innerWidth
  );
  check(phoneOverflow <= 0, "390 px: no horizontal overflow", `${phoneOverflow}px`);
  if (SHOTS) await phone.screenshot({ path: join(SHOTS, "share-page-phone.png"), fullPage: true });

  // -- Réglages → Compte: list and revoke -------------------------------------
  await page.keyboard.press("Escape");
  await page.waitForSelector(".sheet[role=dialog]", { state: "detached", timeout: 30000 });
  await page.goto(base + "/app/#/settings/account");
  await page.waitForSelector("h2:has-text('Liens partagés')", { timeout: 20000 });
  await page.waitForSelector(".links .link", { timeout: 20000 });
  const listed = await page.locator(".links .link", { hasText: target.title }).count();
  check(listed === 1, "Réglages lists the link with its track", `${listed} row`);
  await page.locator(".links .link", { hasText: target.title }).locator(".icon.cut").click();
  await page.locator(".links .link", { hasText: target.title }).locator(".danger", { hasText: "Révoquer" }).click();
  await page.waitForFunction(
    (title) => ![...document.querySelectorAll(".links .link")].some((li) => li.textContent.includes(title)),
    target.title,
    { timeout: 30000 }
  );
  const dead = await guestPage.goto(shared.url, { waitUntil: "load" });
  check(dead.status() === 404, "after the revocation the public page is a 404", `${dead.status()}`);
  check(
    (await guestPage.locator("body").innerText()).includes("Ce lien n’est plus valide."),
    "and says it calmly, with no server detail"
  );

  await Promise.allSettled([ctx.close(), guestCtx.close(), phoneCtx.close()]);
} finally {
  await browser.close();
  await stop();
  cleanup();
}

console.log(state.failed ? `\nFAIL: ${state.failed} check(s) failed` : "\nshare: all checks passed");
process.exit(state.failed ? 1 : 0);
