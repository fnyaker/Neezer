#!/usr/bin/env node
// The Flow on a phone, tapped the way people tap it: « Suivant » moves ONE
// title, the cover in the middle of the strip is the title playing, and a next
// title is always queued (so its audio preloads before any tap).
//
//   npm run build && node test/flow/run.mjs
//
// The Flow's picks are the bench playlist's titles, each given its own cover
// (an SVG of its own colour), so the strip's centre can be matched to the title.
// Before the fix (2026-12-03) one tap skipped two titles — T1 → T3 → T5 — the
// Flow's own end-of-queue request and the player's continuation each moving the
// queue on; nothing followed the playing title for most of each track.
import { loadPlaywright, startServer, silence, login, checker, deezerApi, dzcdn } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer();
const { check, state } = checker();
const WAV = silence(30);

const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
await ctx.route(deezerApi, (r) => r.abort());
await ctx.route(dzcdn, (r) => {
  const m = r.request().url().match(/cover\/0*(\d+)\//);
  const i = m ? +m[1] : 0;
  r.fulfill({
    status: 200,
    contentType: "image/svg+xml",
    body: `<svg xmlns="http://www.w3.org/2000/svg" width="250" height="250"><rect width="250" height="250" fill="hsl(${(i * 47) % 360},70%,50%)"/></svg>`,
  });
});
await ctx.route(/\/api\/stream\//, (r) =>
  r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
);
const page = await ctx.newPage();
page.on("pageerror", (e) => console.log("pageerror:", e.message));
await login(page, base);
await page.reload();
const pool = (await page.evaluate(async (id) => (await fetch("/api/playlist/" + id)).json(), ids.big)).tracks
  .slice(0, 100)
  .map((t, i) => ({
    ...t,
    title: "T" + i,
    album: { ...(t.album || {}), cover: `https://cdn-images.dzcdn.net/images/cover/${String(i + 1).padStart(32, "0")}/250x250-000000-80-0-0.jpg` },
  }));
let k = 0;
const asked = [];
await ctx.route(/\/api\/flow\/next/, (r) => {
  const n = JSON.parse(r.request().postData() || "{}").n || 1;
  asked.push(n);
  r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ tracks: Array.from({ length: n }, () => pool[k++ % pool.length]) }) });
});

await page.goto(base + "/app/#/");
await page.locator('button:has-text("Lancer mon Flow")').first().click();
await page.waitForTimeout(1500);
await page.locator('button[aria-label="Ouvrir le lecteur plein écran"]').first().click();
await page.waitForSelector(".m .slide img");
await page.waitForTimeout(800);

// What the screen shows: the title line, the cover at the strip's centre (what
// a finger there would land on), and how many slides follow the current one.
const shown = () =>
  page.evaluate(() => {
    const slides = [...document.querySelectorAll(".m .slide")];
    const strip = slides[0]?.parentElement?.getBoundingClientRect();
    const hit = strip ? document.elementFromPoint(strip.left + strip.width / 2, strip.top + strip.height / 2) : null;
    const img = hit?.closest(".slide")?.querySelector("img");
    const titleEl = document.querySelector(".m .txt .t");
    const cur = img ? slides.indexOf(img.closest(".slide")) : -1;
    return { title: titleEl?.textContent?.trim(), cover: img?.alt, after: cur >= 0 ? slides.length - 1 - cur : -1 };
  });

let s = await shown();
check(s.title && s.cover === s.title, "the cover in the middle is the title playing", `${s.cover} / ${s.title}`);
check(s.after === 1, "a next title is queued from the start", s.after);
check(asked.length === 1, "starting costs one request", asked.join(","));

const seen = [s.title];
for (const wait of [1200, 1200, 150, 150, 150, 1200]) {
  const before = asked.length;
  await page.locator('.m button[aria-label="Suivant"]').first().click();
  await page.waitForTimeout(wait);
  s = await shown();
  seen.push(s.title);
  check(Boolean(s.title) && s.cover === s.title, `after a tap the cover follows the title (${wait} ms)`, `${s.cover} / ${s.title}`);
  check(asked.length - before <= 1, `one tap, at most one request (${wait} ms)`, asked.length - before);
}
await page.waitForTimeout(1500);
s = await shown();
check(s.after === 1, "after the taps a next title is still queued", s.after);
// Each tap moved ONE title: the titles seen are consecutive in the queue.
const queue = await page.evaluate(() => {
  for (const key of Object.keys(localStorage)) {
    if (!/session/i.test(key) || /flow/.test(key)) continue;
    try {
      const v = JSON.parse(localStorage.getItem(key));
      if (v && Array.isArray(v.queue)) return v.queue.map((t) => t.title);
    } catch {
      /* not ours */
    }
  }
  return null;
});
const at = seen.map((t) => (queue || []).indexOf(t));
check(at.every((v, i) => v === at[0] + i), "each tap moved exactly one title", `${seen.join(" → ")} at ${at.join(",")}`);

await browser.close();
stop();
process.exit(state.failed ? 1 : 0);
