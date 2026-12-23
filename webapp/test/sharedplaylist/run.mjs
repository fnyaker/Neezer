#!/usr/bin/env node
// The public PLAYLIST page (/pl/<token>, SharedPlaylist.svelte) as a guest with
// no session, on the built SPA and the real server, with REAL audio:
//   · opening it costs ONE payload request and zero audio bytes;
//   · « Lire » streams Opus (`?q=OPUS_128`, audio/ogg) on a link nobody may
//     measure, and the archived FLAC on one measured fast enough for it;
//   · at the default level « Élevée » the measured output of a known-loudness
//     title (440 Hz at −12 dBFS, gain −6.2 dB) is −4.2 dB; « Désactivée » 0 dB;
//     the volume bar at 50 % −6.0 dB; both kept on the device;
//   · « Titre suivant » and the end of a title move to the next one (a new
//     stream each), the Media Session names the title playing;
//   · a row's « Télécharger » saves a tagged MP3 320 (HEAD first);
//   · unarchived titles are listed « Non archivé » and never requested;
//   · 390 px and 1440 px: no sideways overflow, the last row stays above the bar.
//
//   npm run build && node test/sharedplaylist/run.mjs
import { mkdirSync, mkdtempSync, rmSync } from "node:fs";
import { execFileSync, spawnSync } from "node:child_process";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { loadPlaywright, startServer, login, checker, dataSaver } from "../harness.mjs";

const { chromium } = await loadPlaywright();
mkdirSync("/tmp/opencode", { recursive: true });
const tmp = mkdtempSync("/tmp/opencode/sharedpl-bench-");
process.on("exit", () => rmSync(tmp, { recursive: true, force: true }));
const FLAC = join(tmp, "tone.flac");
const SECONDS = 8;
execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", `sine=f=440:d=${SECONDS}`, "-af", "volume=-12dB",
  "-ar", "48000", "-ac", "2", FLAC]);
// The file's own RMS, measured (ffmpeg's mono→stereo upmix is −3 dB per
// channel: never assume it). The limiter adds nothing: its automatic make-up,
// (1/curve(0 dBFS))^0.6, is 1 for a threshold at full scale (it was +0.285 dB
// on everything at −0.5 dB).
const fileDb = +/RMS level dB: (-?[\d.]+)\s*$/m.exec(
  spawnSync("ffmpeg", ["-hide_banner", "-i", FLAC, "-af", "astats=measure_perchannel=none", "-f", "null", "-"]).stderr.toString()
)?.[1];
const TONE_RMS = 10 ** (fileDb / 20);
const GAIN_DB = -6.2;
const COVER = resolve(dirname(fileURLToPath(import.meta.url)), "../../../tests/assets/cover.jpg");

const { base, ids, stop } = await startServer([
  "--audio", FLAC, "--covers", COVER, "--audio-gain", String(GAIN_DB), "--share-playlist",
]);
const { check, state } = checker();
// A UTF-8 locale: Chromium on Linux names a download in the filesystem's
// charset, and with LANG unset an accented « Artiste - Titre.mp3 » (RFC 5987
// filename*) falls back to « download » — a bench artefact, not the header's.
const browser = await chromium.launch({
  args: ["--autoplay-policy=no-user-gesture-required"],
  env: { ...process.env, LANG: "C.UTF-8", LC_ALL: "C.UTF-8" },
});

const instrument = () => {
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
};

try {
  const owner = await (await browser.newContext()).newPage();
  await login(owner, base);
  const made = await owner.evaluate(async (pl) => {
    const r = await fetch(`/api/playlist/${pl}/share`, { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
    return r.json();
  }, ids.share.playlist);
  const url = made.link.url.startsWith("/") ? base + made.link.url : made.link.url;

  // -- desktop guest -----------------------------------------------------------
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 }, acceptDownloads: true });
  await ctx.addInitScript(instrument);
  await ctx.addInitScript(dataSaver);
  const page = await ctx.newPage();
  page.on("pageerror", (e) => console.log("pageerror:", e.message));
  const reqs = [];
  page.on("request", (r) => {
    const u = r.url();
    if (u.startsWith(base) && u.includes("/api/")) reqs.push({ url: u.slice(base.length), method: r.method() });
  });
  const streams = [];
  page.on("response", (r) => {
    if (r.url().includes("/stream/")) streams.push({ url: r.url().slice(base.length), type: r.headers()["content-type"] || "" });
  });
  await page.goto(url, { waitUntil: "load" });
  await page.waitForSelector(".tracks li", { timeout: 20000 });
  await page.waitForTimeout(400);
  const payloads = reqs.filter((r) => /^\/api\/shared\/playlist\/[^/]+$/.test(r.url));
  check(payloads.length === 1, "opening the page asks for the list ONCE", `${payloads.length}`);
  check(reqs.filter((r) => r.url.includes("/stream/") || r.url.includes("/download/")).length === 0,
    "and fetches no audio byte before « Lire »");
  const list = await page.evaluate(() => ({
    rows: document.querySelectorAll(".tracks li").length,
    off: [...document.querySelectorAll(".tracks .chip")].filter((c) => c.textContent.includes("Non archivé")).length,
    level: document.querySelector(".chip-btn .lbl")?.textContent,
    durs: [...document.querySelectorAll(".tracks .dur")].map((d) => Math.round(d.getBoundingClientRect().right)),
  }));
  check(list.rows === 20, "the 20 titles are listed", `${list.rows}`);
  check(list.off === 8, "the 8 unarchived ones say « Non archivé »", `${list.off}`);
  check(new Set(list.durs).size === 1, "every duration ends on the same column", JSON.stringify([...new Set(list.durs)]));

  await page.getByRole("button", { name: /^Lire$/ }).first().click();
  await page.waitForFunction(() => document.querySelector("audio").currentTime > 0.3, null, { timeout: 30000 });
  check(streams.length === 1 && /\?q=OPUS_128$/.test(streams[0].url), "« Lire » streams the first title as Opus 128",
    JSON.stringify(streams));
  check(streams[0]?.type.startsWith("audio/ogg"), "audio/ogg, never the FLAC", streams[0]?.type);
  check(await page.evaluate(() => document.querySelector(".chip-btn .lbl").textContent) === "Élevée",
    "the loudness level is « Élevée » by default");

  const levelDb = () =>
    page.evaluate(async (ref) => {
      const lim = window.__TAP === "pre" ? window.__gains[1] : window.__limiter;
      if (!lim) return null;
      const an = lim.context.createAnalyser();
      an.fftSize = 8192;
      lim.connect(an);
      const buf = new Float32Array(an.fftSize);
      let acc = 0;
      let n = 0;
      await new Promise((r) => setTimeout(r, 250));
      for (let k = 0; k < 6; k++) {
        await new Promise((r) => setTimeout(r, 80));
        an.getFloatTimeDomainData(buf);
        for (const x of buf) acc += x * x;
        n += buf.length;
      }
      lim.disconnect(an);
      return 20 * Math.log10(Math.sqrt(acc / n) / ref);
    }, TONE_RMS);
  const nodes = () => page.evaluate(() => window.__gains.map((g) => +g.gain.value.toFixed(4)));
  const want = -(GAIN_DB + 18.4) + 8;
  const high = await levelDb();
  await page.evaluate(() => (window.__TAP = "pre"));
  const preHigh = await levelDb();
  await page.evaluate(() => (window.__TAP = ""));
  check(Math.abs(high - preHigh) < 0.1,
    `under full scale the limiter adds nothing (${(high - preHigh).toFixed(3)} dB)`, `${preHigh} → ${high}`);
  const gHigh = await nodes();
  check(gHigh.length === 2 && Math.abs(gHigh[0] - 10 ** (want / 20)) < 0.005,
    `« Élevée »: the loudness GainNode is ${want.toFixed(1)} dB`, JSON.stringify(gHigh));
  check(Math.abs(high - want) < 0.3, `and the measured output is ${high?.toFixed(2)} dB (want ${want.toFixed(1)} ± 0.3)`, `${high}`);
  await page.locator(".chip-btn").click();
  await page.getByRole("menuitemradio", { name: /Désactivée/ }).click();
  const off = await levelDb();
  check(Math.abs((await nodes())[0] - 1) < 0.005 && Math.abs(off) < 0.3,
    `« Désactivée »: ×1, measured ${off?.toFixed(2)} dB (want 0 ± 0.3)`, `${off}`);
  await page.locator('.vol input[type="range"]').evaluate((el) => {
    el.value = "50";
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
  });
  const half = await levelDb();
  check(Math.abs((await nodes())[1] - 0.5) < 0.005 && Math.abs(half - off + 6.02) < 0.3,
    `the volume bar at 50 %: ×0.5, output down ${(off - half).toFixed(2)} dB (want 6.02 ± 0.3)`, `${half}`);
  const kept = await page.evaluate(() => ({
    norm: localStorage.getItem("neezer.public.norm"),
    vol: localStorage.getItem("neezer.public.volume"),
  }));
  check(kept.norm === "off" && kept.vol === "0.5", "both choices are kept on the device", JSON.stringify(kept));
  await page.evaluate(() => {
    localStorage.removeItem("neezer.public.norm");
    localStorage.removeItem("neezer.public.volume");
  });

  // Next, by the button, then by the end of the title.
  await page.getByRole("button", { name: "Titre suivant" }).click();
  await page.waitForFunction(() => document.querySelectorAll(".tracks li")[1].classList.contains("current"), null, { timeout: 30000 });
  await page.waitForFunction(() => document.querySelector("audio").currentTime > 0.3, null, { timeout: 30000 });
  check(streams.length === 2, "« Titre suivant » streams the second title", `${streams.length}`);
  const sessionTitle = await page.evaluate(() => navigator.mediaSession?.metadata?.title || "");
  const secondTitle = await page.evaluate(() => document.querySelectorAll(".tracks li .tt")[1].textContent);
  check(sessionTitle === secondTitle, "the Media Session names the title playing", sessionTitle);
  await page.waitForFunction(() => document.querySelectorAll(".tracks li")[2].classList.contains("current"), null,
    { timeout: (SECONDS + 15) * 1000 });
  await page.waitForFunction(() => document.querySelector("audio").currentTime > 0.2, null, { timeout: 30000 });
  check(streams.length === 3, "the end of a title plays the next one", `${streams.length}`);

  // A row's download.
  const before = reqs.length;
  const [dl] = await Promise.all([
    page.waitForEvent("download", { timeout: 60000 }),
    page.locator(".tracks li").nth(3).locator(".rowdl").click(),
  ]);
  const mp3 = join(tmp, "row.mp3");
  await dl.saveAs(mp3);
  const dlReqs = reqs.slice(before).filter((r) => r.url.includes("/download/"));
  // (the GET itself is the download: Playwright reports it as one, not as a page request)
  check(dlReqs.map((r) => r.method).join(",") === "HEAD", "a row's « Télécharger » asks the server first (HEAD), then downloads",
    dlReqs.map((r) => r.method).join(","));
  check(dl.suggestedFilename().endsWith(".mp3") && dl.suggestedFilename().includes(" - "),
    "the file is named « Artiste - Titre.mp3 »", dl.suggestedFilename());
  const probe = JSON.parse(execFileSync("ffprobe", ["-v", "0", "-show_streams", "-show_format", "-of", "json", mp3]).toString());
  const aud = probe.streams.find((x) => x.codec_type === "audio");
  const tags = Object.fromEntries(Object.entries(probe.format.tags || {}).map(([k, v]) => [k.toLowerCase(), v]));
  check(aud?.codec_name === "mp3" && +aud.bit_rate === 320000 && Math.abs(+probe.format.duration - SECONDS) < 0.2,
    "a playable MP3 320 of the whole title", `${aud?.codec_name} ${aud?.bit_rate} ${probe.format.duration}`);
  const rowTitle = await page.evaluate(() => document.querySelectorAll(".tracks li .tt")[3].textContent);
  check(tags.title === rowTitle, "tagged with the row's title", JSON.stringify(tags));
  check(streams.every((x) => x.url.includes("?q=OPUS_128")), "no stream asks for the archived file itself",
    `${streams.length} streams`);
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - innerWidth);
  check(overflow <= 0, "1440 px: no sideways overflow", `${overflow}px`);
  await ctx.close();

  // -- phone guest -------------------------------------------------------------
  const phoneCtx = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
  const phone = await phoneCtx.newPage();
  await phone.goto(url, { waitUntil: "load" });
  await phone.waitForSelector(".tracks li");
  await phone.getByRole("button", { name: /^Lire$/ }).first().click();
  await phone.waitForSelector(".bar.on");
  await phone.waitForTimeout(500);
  const fit = await phone.evaluate(async () => {
    const lis = document.querySelectorAll(".tracks li");
    lis[lis.length - 1].scrollIntoView({ block: "end" });
    const scroller = document.scrollingElement;
    scroller.scrollTop = scroller.scrollHeight;
    for (const el of document.querySelectorAll("*")) if (el.scrollHeight > el.clientHeight + 4 && getComputedStyle(el).overflowY !== "visible") el.scrollTop = el.scrollHeight;
    await new Promise((r) => setTimeout(r, 300));
    const last = lis[lis.length - 1].getBoundingClientRect();
    const bar = document.querySelector(".bar").getBoundingClientRect();
    return { lastBottom: Math.round(last.bottom), barTop: Math.round(bar.top), barH: Math.round(bar.height),
      overflow: document.documentElement.scrollWidth - innerWidth,
      rowDl: getComputedStyle(document.querySelector(".rowdl")).opacity };
  });
  check(fit.overflow <= 0, "390 px: no sideways overflow", `${fit.overflow}px`);
  check(fit.lastBottom <= fit.barTop, "the last row scrolls clear of the player bar", JSON.stringify(fit));
  check(fit.rowDl === "1", "on touch, every row's download is visible", fit.rowDl);
  await phoneCtx.close();

  // -- a browser without Ogg Opus (Safari before 18.4) ---------------------------
  // It gets a whole AAC file, and a seek stays inside it, never a `?start=` slice.
  const oldCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
  await oldCtx.addInitScript(dataSaver);
  await oldCtx.addInitScript(() => {
    Object.defineProperty(navigator, "mediaCapabilities", { value: undefined }); // it would say yes for this Chromium
    const can = HTMLMediaElement.prototype.canPlayType;
    HTMLMediaElement.prototype.canPlayType = function (type) {
      return /opus/i.test(type) ? "" : can.call(this, type);
    };
  });
  const old = await oldCtx.newPage();
  const oldStreams = [];
  old.on("request", (r) => {
    if (r.url().includes("/stream/")) oldStreams.push(r.url().slice(base.length));
  });
  await old.goto(url, { waitUntil: "load" });
  await old.waitForSelector(".tracks li");
  await old.getByRole("button", { name: /^Lire$/ }).first().click();
  await old.waitForFunction(() => document.querySelector("audio").currentTime > 0.3, null, { timeout: 30000 });
  check(oldStreams.length >= 1 && oldStreams.every((u) => /\?q=AAC_128(&|$)/.test(u)),
    "without Opus, « Lire » plays AAC 128", JSON.stringify(oldStreams));
  const seen = oldStreams.length;
  await old.evaluate(() => {
    // To 5 s: the bar spans the title's LISTED length, the bench's file is 8 s.
    const bar = document.querySelector('input[aria-label="Position"]');
    const [m, sec] = document.querySelector(".prog .t:last-child").textContent.split(":").map(Number);
    bar.value = String(Math.round((5 / (m * 60 + sec)) * 1000));
    bar.dispatchEvent(new Event("input", { bubbles: true }));
    bar.dispatchEvent(new Event("change", { bubbles: true }));
  });
  await old.waitForFunction(() => document.querySelector("audio").currentTime > 5, null, { timeout: 30000 });
  check(oldStreams.slice(seen).every((u) => !u.includes("start=")),
    "and a seek stays inside it (no slice asked)", JSON.stringify(oldStreams.slice(seen)));
  await oldCtx.close();

  // -- a fast link ---------------------------------------------------------------
  const fastCtx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const fast = await fastCtx.newPage();
  const probed = fast.waitForResponse((r) => r.url().includes("/api/shared/probe"), { timeout: 20000 });
  await fast.goto(url, { waitUntil: "load" });
  await (await probed).finished();
  const sent = fast.waitForRequest((r) => r.url().includes("/stream/"), { timeout: 20000 });
  await fast.getByRole("button", { name: /^Lire$/ }).first().click();
  const got = (await sent).url().slice(base.length);
  check(got.endsWith("?q=FLAC"), "on a link measured fast, « Lire » plays the archived FLAC", got);
  await fastCtx.close();
} finally {
  await browser.close();
  await stop();
}

console.log(state.failed ? `\nFAIL: ${state.failed} check(s) failed` : "\nsharedplaylist: all checks passed");
process.exit(state.failed ? 1 : 0);
