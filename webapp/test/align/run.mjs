#!/usr/bin/env node
// Left edges and leaving cards: what a screenshot shows and no unit test does.
//
//   · a title that is a <button> starts where the artist line under it starts
//     (the browser gives a bare button 6 px of padding);
//   · the side panel has ONE left edge, from its head to the queue's covers;
//   · each heading of a track table starts where its column does;
//   · a dismissed notice leaves from its place, never over the player and tabs;
//   · Réglages' job cards are readable on the light theme.
//
// And three touches only a real page shows: the wheel over the volume, the tab's
// title while a track plays, and the playlists without a lone « Sans dossier ».
//
//   npm run build && node test/align/run.mjs      (SHOTS=<dir> keeps pictures)
import { join } from "node:path";
import { loadPlaywright, startServer, silence, login, checker } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer();
const { check, state } = checker();
const WAV = silence(60);
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const PHONE = { viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true };
const DESKTOP = { viewport: { width: 1440, height: 900 } };

async function open(view, theme = "encre") {
  const ctx = await browser.newContext(view);
  await ctx.addInitScript((t) => localStorage.setItem("ui.theme", JSON.stringify(t)), theme);
  await ctx.route((u) => ["dzcdn.net", "api.deezer.com"].some((h) => u.hostname === h || u.hostname.endsWith("." + h)), (r) => r.abort());
  await ctx.route(/\/api\/stream\//, (r) => r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } }));
  const page = await ctx.newPage();
  page.on("pageerror", (e) => check(false, "no page error", e.message));
  await login(page, base);
  return { ctx, page };
}
async function go(page, hash, ready) {
  await page.goto(`${base}/app/#${hash}`);
  await page.reload();
  await page.waitForSelector(ready);
}
const shot = (page, name) => process.env.SHOTS && page.screenshot({ path: join(process.env.SHOTS, `${name}.png`) });
/** Left edge of the TEXT (or of the box, for a picture) of the first match. */
const lefts = (page, picks) =>
  page.evaluate((list) => list.map((sel) => {
    const el = document.querySelector(sel);
    if (!el) return null;
    if (sel.includes(".cover") || sel.includes(".tabs")) return Math.round(el.getBoundingClientRect().left);
    const walk = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
    while (walk.nextNode()) if (walk.currentNode.data.trim()) {
      const range = document.createRange();
      range.selectNodeContents(walk.currentNode);
      return Math.round(range.getBoundingClientRect().left);
    }
    return null;
  }), picks);
const spread = (xs) => (xs.includes(null) ? Infinity : Math.max(...xs) - Math.min(...xs));

{ // desktop: table headings, then the side panel
  const { ctx, page } = await open(DESKTOP);
  await go(page, `/playlist/${ids.small}`, ".row.track");
  const heads = await lefts(page, [".h-title", ".h-alb"]);
  const cells = await lefts(page, [".row.track .t", ".row.track .alb"]);
  check(Math.abs(heads[0] - cells[0]) <= 1, "table: « Titre » starts over the titles", `${heads[0]} / ${cells[0]}`);
  check(Math.abs(heads[1] - cells[1]) <= 1, "table: « Album » starts over the albums", `${heads[1]} / ${cells[1]}`);
  await page.locator(".row.track .titles").first().click();
  await page.locator('button[aria-label="File d\'attente"]').click();
  await page.waitForSelector(".np .qrow");
  await page.waitForTimeout(600); // the panel's own entrance
  const text = await lefts(page, [".np .info .t", ".np .info .a"]);
  check(spread(text) <= 1, "side panel: the title and the artist share an edge", text.join(" / "));
  const edge = await lefts(page, [".np .np-head", ".np .art .cover", ".np .tabs button", ".np .qcount", ".np .qrow .cover"]);
  check(spread(edge) <= 1, "side panel: one left edge from the head to the queue", edge.join(" / "));
  const cover = await page.locator(".np .art .cover").boundingBox();
  check(cover.width >= 48, "side panel: the playing sleeve is larger than the queue's", `${cover.width}px`);
  await shot(page, "panel");

  const title = await page.title();
  check(/ · /.test(title) && title.startsWith(await page.locator(".np .info .t").innerText()), "the tab says what plays", title);
  const level = () => page.locator(".vol-wrap input").evaluate((el) => Math.round(el.value * 100));
  const before = await level();
  await page.locator(".vol-wrap").hover();
  await page.mouse.wheel(0, 200);
  await page.waitForFunction((v) => Math.round(document.querySelector(".vol-wrap input").value * 100) !== v, before, { timeout: 3000 }).catch(() => {});
  check((await level()) === before - 10, "two notches of the wheel are 10 % of volume", `${before} → ${await level()}`);
  await page.locator('.transport button[aria-label="Pause"]').click();
  await page.waitForFunction(() => document.title === "Neezer", null, { timeout: 3000 }).catch(() => {});
  check((await page.title()) === "Neezer", "a pause gives the tab its name back", await page.title());

  await go(page, "/library/playlists", ".pl-section .card");
  check((await page.locator(".pl-section .sec-head").count()) === 0, "playlists: no heading over the only pile");
  check((await page.locator(".tools .count").count()) === 0, "playlists: counted once, in the page's head");
  await page.locator('input[aria-label="Rechercher une playlist"]').fill("Vent");
  await page.waitForSelector(".tools .count", { timeout: 3000 }).catch(() => {});
  const kept = await page.locator(".tools .count").allTextContents();
  check(/^\d+ playlists?$/.test((kept[0] || "").replace(/\s/g, " ")), "playlists: a search says how many it kept", kept.join());
  await ctx.close();
}
{ // phone: the full player, and a notice that leaves
  const { ctx, page } = await open(PHONE);
  await go(page, `/playlist/${ids.small}`, ".row.track");
  await page.waitForSelector(".notices .notice");
  await page.waitForTimeout(600); // its own entrance
  const path = await page.evaluate(async () => {
    const card = document.querySelector(".notices .notice");
    const tops = [card.getBoundingClientRect().top];
    card.querySelector(".x").click();
    for (let i = 0; i < 60 && card.isConnected; i++) {
      await new Promise(requestAnimationFrame);
      if (card.isConnected) tops.push(card.getBoundingClientRect().top);
    }
    return tops.map(Math.round);
  });
  check(path.length > 2 && spread(path) <= 12, "phone: a dismissed notice leaves from its place", path.join(" "));
  await page.locator(".row.track .titles").first().click();
  await page.locator("button.now").click();
  await page.waitForSelector("div.info button.t");
  await page.waitForTimeout(600); // the sheet's entrance
  const text = await lefts(page, ["div.info button.t", "div.info .a"]);
  check(spread(text) <= 1, "phone player: the title and the artist share an edge", text.join(" / "));
  await shot(page, "phone-player");
  await ctx.close();
}
for (const [name, view] of [["phone", PHONE], ["desktop", DESKTOP]]) { // the home's « Nouveautés »
  const { ctx, page } = await open(view);
  await page.route("**/api/releases*", (r) => r.fulfill({ json: {
    unseen: 60,
    tracks: Array.from({ length: 209 }, (_, i) => ({
      deezer_id: String(9e6 + i), title: `Sortie ${i}`, duration: 200, artist: { deezer_id: "1", name: "Artiste" },
      album: { deezer_id: String(8e6 + i), title: `Album ${i}` }, release_date: "2026-12-20",
    })),
  } }));
  await go(page, "/", ".releases .fresh");
  const head = await page.evaluate(() => {
    const box = (q) => document.querySelector(q).getBoundingClientRect();
    const [h2, pill, count] = [box(".releases h2"), box(".releases .fresh"), box(".releases .count")];
    return { lines: Math.round(h2.height), pill: Math.round(pill.top - h2.top), whole: pill.bottom <= h2.bottom + 1, count: count.top >= h2.bottom - 1 ? "left out" : count.right <= h2.right + 1 ? "whole" : "cut" };
  });
  check(head.lines <= 34 && head.whole && head.pill < 12, `${name} home: « Nouveautés » and what is new on one line`, JSON.stringify(head));
  check(head.count === (name === "phone" ? "left out" : "whole"), `${name} home: the total whole or not at all`, head.count);
  await shot(page, `home-${name}`);
  await ctx.close();
}
{ // the light theme: text of the job cards against what is painted under it
  const { ctx, page } = await open(DESKTOP, "papier");
  await go(page, "/settings/server", ".bar button");
  const contrast = await page.evaluate(() => {
    const px = document.createElement("canvas").getContext("2d", { willReadFrequently: true });
    const lum = (color) => {
      px.fillStyle = color;
      px.fillRect(0, 0, 1, 1);
      return [...px.getImageData(0, 0, 1, 1).data].slice(0, 3).map((v) => v / 255).map((v) => (v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)).reduce((sum, v, i) => sum + v * [0.2126, 0.7152, 0.0722][i], 0);
    };
    return [...document.querySelectorAll(".bar button, .bar .check")].map((el) => {
      const [a, b] = [lum(getComputedStyle(el).color), lum(getComputedStyle(el.closest(".bar")).backgroundColor)].sort((x, y) => y - x);
      return Math.round(((a + 0.05) / (b + 0.05)) * 10) / 10;
    });
  });
  check(contrast.length > 0 && Math.min(...contrast) >= 4.5, "Papier: the server's job cards are readable", contrast.join(" / "));
  await shot(page, "papier-server");
  await ctx.close();
}
await browser.close();
await stop();
console.log(`${state.checked - state.failed}/${state.checked}`);
process.exit(state.failed ? 1 : 0);
