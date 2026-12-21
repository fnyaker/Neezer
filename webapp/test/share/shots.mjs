// Pictures of the two public players, at deviceScaleFactor 2, on a real server
// with a real tone FLAC (measured gain known) archived as the shared titles.
//   npm run build && OUT=<dir> node test/share/shots.mjs
import { mkdtempSync, mkdirSync, rmSync } from "node:fs";
import { join, resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { execFileSync } from "node:child_process";
import { loadPlaywright, startServer, login } from "../harness.mjs";

const OUT = resolve(process.env.OUT || "screenshots");
mkdirSync(OUT, { recursive: true });
mkdirSync("/tmp/opencode", { recursive: true });
const tmp = mkdtempSync("/tmp/opencode/share-shots-");
const FLAC = join(tmp, "tone.flac");
execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", "sine=f=440:d=40", "-af", "volume=-12dB", "-ar", "44100", "-ac", "2", FLAC]);
// A saturated sleeve by default, so the cover-colour ground can be judged
// (COVER=<jpeg> for another one, e.g. tests/assets/cover.jpg).
let COVER = process.env.COVER ? resolve(process.env.COVER) : join(tmp, "cover.jpg");
if (!process.env.COVER)
  execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i",
    "gradients=s=600x600:c0=0xe0306a:c1=0xff8a1f:x0=0:y0=0:x1=600:y1=600:nb_colors=2",
    "-frames:v", "1", COVER]);
const SUFFIX = process.env.SUFFIX || "";
process.on("exit", () => rmSync(tmp, { recursive: true, force: true }));

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer(["--audio", FLAC, "--covers", COVER, "--audio-gain", "-6.2", "--share-playlist"]);
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
try {
  const ctx = await browser.newContext();
  const page = await ctx.newPage();
  await login(page, base);
  const links = await page.evaluate(async ({ t, p }) => {
    const post = (u) => fetch(u, { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" }).then((r) => r.json());
    return { track: await post(`/api/track/${t}/share`), playlist: await post(`/api/playlist/${p}/share`) };
  }, { t: ids.share.id, p: ids.share.playlist });
  const abs = (u) => (u.startsWith("/") ? base + u : u);
  const trackUrl = abs(links.track.link?.url || links.track.url);
  const plUrl = abs(links.playlist.link?.url || links.playlist.url);
  console.log("track", trackUrl, "playlist", plUrl);

  const shoot = async (name, url, viewport, act) => {
    const phone = viewport.width < 640 && viewport.height > 400;
    const c = await browser.newContext({ viewport, deviceScaleFactor: 2, isMobile: phone, hasTouch: phone });
    const p = await c.newPage();
    p.on("pageerror", (e) => console.log(name, "pageerror:", e.message));
    await p.goto(url, { waitUntil: "load" });
    await p.waitForTimeout(700);
    if (act) await act(p);
    await p.waitForFunction(() => [...document.images].every((i) => i.complete), null, { timeout: 10000 });
    await p.waitForTimeout(300);
    const fit = await p.evaluate(() => {
      const bar = document.querySelector(".bar.on");
      const list = document.querySelector(".tracks");
      const r = bar?.getBoundingClientRect();
      return {
        scrollH: document.documentElement.scrollHeight,
        innerH: innerHeight,
        overflowX: document.documentElement.scrollWidth > innerWidth,
        bar: r ? { top: Math.round(r.top), h: Math.round(r.height), bottom: Math.round(r.bottom) } : null,
        bodyPad: list ? getComputedStyle(document.querySelector(".body")).paddingBottom : null,
        controlsBottom: Math.round(document.querySelector(".row2")?.getBoundingClientRect().bottom || 0),
      };
    });
    await p.screenshot({ path: join(OUT, name + SUFFIX + ".png") });
    console.log("shot", join(OUT, name + SUFFIX + ".png"), JSON.stringify(fit));
    await c.close();
  };
  const playTrack = async (p) => {
    await p.click("#play");
    await p.waitForFunction(() => document.querySelector("audio").currentTime > 1.2, null, { timeout: 15000 });
    await p.waitForTimeout(400);
  };
  const openMenu = async (p) => {
    await p.click("#norm");
    await p.waitForTimeout(350);
  };
  await shoot("track-phone-paused", trackUrl, { width: 390, height: 844 });
  await shoot("track-phone-playing", trackUrl, { width: 390, height: 844 }, playTrack);
  await shoot("track-phone-level-menu", trackUrl, { width: 390, height: 844 }, async (p) => { await playTrack(p); await openMenu(p); });
  await shoot("track-phone-375x667", trackUrl, { width: 375, height: 667 }, playTrack);
  await shoot("track-desktop", trackUrl, { width: 1440, height: 900 }, playTrack);
  await shoot("track-embed-480x180", trackUrl + "?embed=1", { width: 480, height: 180 });
  const playPl = async (p) => {
    await p.getByRole("button", { name: /^Lire/ }).first().click();
    await p.waitForFunction(() => [...document.querySelectorAll("audio")].some((a) => a.currentTime > 1.2), null, { timeout: 15000 });
    await p.waitForTimeout(400);
  };
  await shoot("playlist-phone", plUrl, { width: 390, height: 844 });
  await shoot("playlist-phone-playing", plUrl, { width: 390, height: 844 }, playPl);
  await shoot("playlist-desktop", plUrl, { width: 1440, height: 900 }, playPl);
} finally {
  await browser.close();
  await stop();
}
