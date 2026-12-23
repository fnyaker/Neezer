#!/usr/bin/env node
// The equalizer's presets, in the account, on two devices and the real server:
//
//   npm run build && node test/presets/run.mjs
//
//  - presets saved before the account had any go to it once, nothing doubled;
//  - what one device changes the other shows at its next visit, a deletion
//    included; offline, the change waits and leaves when the network is back;
//  - ONE request to open the card, one per change;
//  - the card's height is the same with 0, 3 and 50 presets; the sheet searches,
//    sorts, renames, duplicates, deletes with « Annuler », and gives back what
//    played before a preset was tried.
//
// SHOTS=<dir> keeps a picture of the card and of the sheet at each size.
import { mkdirSync } from "node:fs";
import { loadPlaywright, startServer, login, checker, deezerHost } from "../harness.mjs";

const SHOTS = process.env.SHOTS || "";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const { base, stop } = await startServer();
const { chromium } = await loadPlaywright();
const browser = await chromium.launch();
const { check, state } = checker();

const NAMES = "Casque Voiture Nuit Salon Bureau Train Vinyle Podcast Piano Techno Jazz Chorale Cuisine Enceinte Studio".split(" ");
const preset = (i, more = {}) => ({
  id: `old${i}`,
  name: NAMES[i % NAMES.length] + (i >= NAMES.length ? ` ${1 + Math.floor(i / NAMES.length)}` : ""),
  eq: true,
  bands: Array.from({ length: 10 }, (_, b) => Math.round(8 * Math.sin((i + 1) * 0.7 + b * 0.6))),
  bass: (i % 5) / 10,
  norm: ["off", "low", "medium", "high"][i % 4],
  gain: -(i % 6),
  ...more,
});

/** One device: its own browser, its own storage; the requests it made. */
async function device(presets, { viewport = { width: 1280, height: 900 }, theme = "" } = {}) {
  const ctx = await browser.newContext({ viewport, ...(viewport.width < 600 ? { hasTouch: true } : {}) });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.addInitScript(
    ([list, theme]) => {
      if (localStorage.getItem("bench.seeded")) return;
      localStorage.setItem("bench.seeded", "1");
      if (list) localStorage.setItem("fx.presets", JSON.stringify(list));
      localStorage.setItem("fx.eq.enabled", "true");
      if (theme) localStorage.setItem("ui.theme", theme);
    },
    [presets, theme]
  );
  const page = await ctx.newPage();
  page.on("pageerror", (e) => check(false, "no page error", e.message));
  const asked = [];
  page.on("request", (r) => {
    if (new URL(r.url()).pathname === "/api/sound/presets") asked.push(r.method());
  });
  await login(page, base);
  const settle = () => page.waitForTimeout(400);
  const visit = async () => {
    await page.goto(base + "/app/#/");
    await page.reload();
    const answered = page.waitForResponse((r) => r.url().endsWith("/api/sound/presets"), { timeout: 30000 });
    await page.evaluate(() => (location.hash = "#/settings/playback"));
    await page.locator(".eq-card .pnow").waitFor({ timeout: 30000 });
    await answered;
    await settle();
  };
  const names = () => page.evaluate(() => JSON.parse(localStorage.getItem("fx.presets") || "[]").map((p) => p.name));
  const open = async () => {
    await page.locator(".eq-card .pnow").click();
    await page.locator(".sheet").waitFor();
    await settle();
  };
  const close = async () => {
    await page.locator(".sheet footer .btn-primary").click();
    await page.locator(".sheet").waitFor({ state: "detached" });
  };
  const sent = () => page.waitForResponse((r) => r.request().method() === "PUT" && r.url().endsWith("/api/sound/presets"));
  const act = async (name, label) => {
    await page.locator(`.sheet .row:has(.nm:text-is("${name}")) .ico[aria-expanded]`).click();
    await page.locator(".sheet .acts button", { hasText: label }).click();
  };
  const shot = async (name) => {
    if (!SHOTS) return;
    await settle();
    await page.screenshot({ path: `${SHOTS}/${name}.png` });
  };
  return { ctx, page, asked, visit, names, open, close, act, sent, shot };
}
const height = (d) => d.page.locator(".eq-card").evaluate((el) => Math.round(el.getBoundingClientRect().height));
/** Every preset away, as if deleted while the page was closed: the visit says so. */
const wipe = (d) => d.page.evaluate(() => localStorage.setItem("fx.presets", "[]"));

// -- 1. the upgrade: two devices from before the account ----------------------
const heights = [];
const a = await device([preset(0), preset(1), preset(2)]);
await a.visit();
check(a.asked.join() === "PUT", "the first visit is one request, which carries the old presets", a.asked.join());
heights.push(await height(a));
await a.shot("card-3-1280");
await a.open();
check((await a.page.locator(".sheet .searchbox").count()) === 0, "three presets: no search");
await a.shot("sheet-3-1280");
await a.close();

const b = await device([preset(0, { id: "z1" }), preset(1, { id: "z2", bass: 0.9 })]);
await b.visit();
check((await b.names()).sort().join() === "Casque,Nuit,Voiture,Voiture 2", "the second device: nothing doubled, nothing lost", (await b.names()).join());

a.asked.length = 0;
await a.visit();
check(a.asked.join() === "GET", "nothing changed here: the next visit is one read", a.asked.join());
check((await a.names()).join() === "Casque,Voiture,Nuit,Voiture 2", "and it brings the other device's", (await a.names()).join());

// -- 2. a deletion, « Annuler », a deletion again --------------------------------
await a.open();
a.asked.length = 0;
let put = a.sent();
await a.act("Voiture 2", "Supprimer");
await put;
check(!(await a.names()).includes("Voiture 2"), "deleted");
put = a.sent();
await a.page.locator("button", { hasText: "Annuler" }).last().click();
await put;
check((await a.names()).includes("Voiture 2"), "« Annuler » gives it back");
put = a.sent();
await a.act("Voiture 2", "Supprimer");
await put;
check(a.asked.join() === "PUT,PUT,PUT", "one write per change", a.asked.join());
await b.visit();
check(!(await b.names()).includes("Voiture 2"), "the other device lets it go", (await b.names()).join());

// -- 3. renamed, duplicated, a favourite ----------------------------------------
put = a.sent();
await a.act("Nuit", "Renommer");
await a.page.locator(".sheet .name-in").fill("Casque");
await a.page.keyboard.press("Enter");
await a.page.locator('.sheet .row:has(.nm:text-is("Voiture")) .ico[aria-pressed]').click();
await a.act("Voiture", "Dupliquer");
await put;
check((await a.names()).sort().join() === "Casque,Casque 2,Voiture,Voiture 2", "a name is never taken twice", (await a.names()).join());
check((await a.page.locator(".sheet h3").allInnerTexts()).join() === "Favoris,Mes préréglages,Intégrés", "the favourites first");

// -- 4. tried by ear, then given back --------------------------------------------
const bandsOf = (d) => d.page.evaluate(() => localStorage.getItem("fx.eq.bands"));
const was = await bandsOf(a);
await a.page.locator('.sheet .pick:has(.nm:text-is("Voiture"))').click();
check((await bandsOf(a)) !== was, "a tap is applied at once");
check(await a.page.locator(".sheet").isVisible(), "the sheet stays for the next one");
await a.page.locator(".sheet footer .btn-ghost").click();
check((await bandsOf(a)) === was, "« Revenir » gives back what played");
await a.page.locator('.sheet .pick:has(.nm:text-is("Voiture"))').click();
await a.close();
check((await a.page.locator(".pnow .pn-name").innerText()) === "Voiture", "the card names it");
check(await a.page.locator(".eq-card .upd").isDisabled(), "nothing to update yet");

// -- 5. offline: the change waits, then leaves by itself --------------------------
await a.ctx.setOffline(true);
await a.page.locator(".eq-card .eq .fader input").first().focus();
await a.page.keyboard.press("ArrowUp");
await a.page.keyboard.press("ArrowUp");
check((await a.page.locator(".pn-what").innerText()) === "Modifié", "the card says it was modified");
await a.shot("card-modified-1280");
await a.page.locator(".eq-card .upd").click();
await a.page.waitForTimeout(2000);
put = a.sent();
await a.ctx.setOffline(false);
await put;
const curve = await bandsOf(a);
await b.visit();
const seen = await b.page.evaluate(() => JSON.parse(localStorage.getItem("fx.presets")).find((p) => p.name === "Voiture").bands);
check(JSON.stringify(seen) === curve, "changed offline, on the other device once the network is back", JSON.stringify(seen));

// -- 6. none, and fifty, at three widths -------------------------------------------
await a.ctx.close();
await wipe(b);
await b.visit();
check((await b.names()).length === 0, "none left", (await b.names()).join());
heights.push(await height(b));
await b.shot("card-0-1280");
await b.open();
await b.shot("sheet-0-1280");
await b.ctx.close();

// Fifty of its own: the first three were deleted above, and stay deleted.
const fifty = Array.from({ length: 50 }, (_, i) => preset(i, { id: `mine${i}`, ...(i % 12 === 0 ? { fav: true } : {}) }));
const c = await device(fifty);
await c.visit();
heights.push(await height(c));
check(new Set(heights).size === 1, "the card is as tall with 3, 0 and 50 presets", heights.join(" / "));
await c.open();
await c.shot("sheet-50-1280");
await c.page.locator(".sheet .searchbox input").fill("cui");
check((await c.page.locator(".sheet .nm").allInnerTexts()).every((n) => n.startsWith("Cuisine")), "the search");
await c.page.locator(".sheet .searchbox input").fill("");
await c.page.locator(".sheet .sort button", { hasText: "Nom" }).click();
const mine = (await c.page.locator(".sheet .nm").allInnerTexts()).slice(5, -5);
check(mine.join() === [...mine].sort((x, y) => x.localeCompare(y, "fr", { numeric: true })).join(), "sorted by name");
await c.ctx.close();

for (const [w, h, theme] of [[390, 844, "papier"], [320, 700, ""]]) {
  const d = await device(null, { viewport: { width: w, height: h }, theme });
  await d.visit();
  check((await d.names()).length === 50, `${w}: the account brings them all`, String((await d.names()).length));
  await d.page.locator(".eq-card").evaluate((el) => el.scrollIntoView({ block: "start" }));
  await d.shot(`card-50-${w}`);
  await d.open();
  const wide = await d.page.evaluate(() => {
    const s = document.querySelector(".sheet");
    return { over: s.scrollWidth - s.clientWidth, small: [...s.querySelectorAll("button")].filter((b) => b.offsetParent && b.getBoundingClientRect().height < 36).length };
  });
  check(wide.over <= 0 && wide.small === 0, `${w}: nothing overflows, nothing is too small to touch`, JSON.stringify(wide));
  await d.page.locator(".sheet .row .ico[aria-expanded]").first().click();
  await d.shot(`sheet-50-${w}`);
  await d.ctx.close();
}

await browser.close();
stop();
process.exit(state.failed ? 1 : 0);
