#!/usr/bin/env node
// A server whose only source is not Deezer, walked with eyes: every screen a person meets,
// on a desktop and on a phone, against the real server (tests/solo_server.py; only the
// network is replaced). On each screen: no word names a source that is not there, no
// picture is broken, nothing spins once it has settled, no script error.
//
//   npm run build && node test/onesource/run.mjs [youtube|fake] [--phone]   (SHOTS=<dir> keeps pictures)
import { spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { checker, loadPlaywright } from "../harness.mjs";

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), "../../..");
const SOURCE = process.argv.includes("fake") ? "fake" : "youtube";
const PHONE = process.argv.includes("--phone");
const SHOTS = process.env.SHOTS;
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const { chromium } = await loadPlaywright();
const { check, state } = checker();

// -- the server --------------------------------------------------------------------
const dir = mkdtempSync(join(tmpdir(), "onesource-"));
writeFileSync(
  join(dir, "conf"),
  `[base]\ndatabase_uri = sqlite:///${dir}/neezer.db\n[webapp]\ncache_dir = ${dir}/cache\nmount_webui = on\nmount_api = on\n`,
);
const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(DEEZER|NEEZER|SUPYSONIC)_/.test(k)));
const venv = join(REPO, ".venv/bin/python");
const srv = spawn(
  process.env.PYTHON || (existsSync(venv) ? venv : "python3"),
  ["-m", "tests.solo_server", join(dir, "conf"), SOURCE, join(dir, "port")],
  { cwd: REPO, env, stdio: ["ignore", "ignore", "pipe"] },
);
let said = "";
srv.stderr.on("data", (d) => (said = (said + d).slice(-20000)));
process.on("exit", () => {
  srv.kill("SIGKILL");
  rmSync(dir, { recursive: true, force: true });
});
while (!existsSync(join(dir, "port"))) {
  if (srv.exitCode !== null) throw new Error("the server died:\n" + said);
  await new Promise((r) => setTimeout(r, 100));
}
const base = `http://127.0.0.1:${readFileSync(join(dir, "port"), "utf8")}`;
const PASSWORD = "Zx9-corbeau-lune";

// -- the browser -------------------------------------------------------------------
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const view = PHONE
  ? { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true }
  : { viewport: { width: 1360, height: 900 } };

const pages = [];
process.on("unhandledRejection", stopped);
process.on("uncaughtException", stopped);
/** A walk that stops shows where: the picture of every page, then the error. */
async function stopped(e) {
  if (SHOTS) for (const [i, p] of pages.entries()) await p.screenshot({ path: join(SHOTS, `stopped-${i}.png`) }).catch(() => {});
  console.error(e, said.slice(-3000));
  process.exit(1);
}

async function person(name) {
  const ctx = await browser.newContext({ ...view, locale: "fr-FR" });
  // The player's elements are not in the page: kept here as it makes them.
  await ctx.addInitScript(() => {
    window.heard = [];
    window.Audio = new Proxy(window.Audio, {
      construct: (made, args) => window.heard[window.heard.push(Reflect.construct(made, args)) - 1],
    });
  });
  const page = await ctx.newPage();
  page.setDefaultTimeout(30000);
  pages.push(page);
  page.on("pageerror", (e) => check(false, `${name}: no script error`, e.message));
  const call = async (method, path, data) => {
    const r = await ctx.request.fetch(base + path, { method, data, headers: { Origin: base } });
    if (!r.ok()) throw new Error(`${method} ${path}: ${r.status()} ${(await r.text()).slice(0, 200)}`);
    return r.json().catch(() => null);
  };
  return { ctx, page, call };
}

let n = 0;
/** What a screen must hold once it has settled; and its picture. */
async function look(page, name, { names = false, portraits = false } = {}) {
  // Settled: nothing turns any more. A spinner that never ends fails here, by name.
  const still = await page
    .waitForFunction(
      () => ![...document.querySelectorAll(".spin, .spinner, [aria-busy=true], .sk")].some((e) => e.checkVisibility()),
      null,
      { timeout: 20000 },
    )
    .then(() => true, () => false);
  await page.waitForFunction(() => [...document.images].every((i) => i.complete || !i.checkVisibility()), null, { timeout: 20000 }).catch(() => {});
  await page.evaluate(() => Promise.all(document.getAnimations().filter((a) => a.effect?.getTiming().iterations !== Infinity).map((a) => a.finished.catch(() => {}))));
  if (portraits) {
    const seen = await page.waitForFunction(() => document.querySelectorAll(".tile img").length > 2 && [...document.querySelectorAll(".tile img")].slice(0, 3).every((i) => i.naturalWidth > 1 && getComputedStyle(i).opacity === "1"), null, { timeout: 20000 }).then(() => true, () => false);
    check(seen, `${name}: the portraits are there`);
  }
  if (SHOTS) await page.screenshot({ path: join(SHOTS, `${SOURCE}-${PHONE ? "phone" : "desk"}-${String(++n).padStart(2, "0")}-${name}.png`) });
  const seen = await page.evaluate(() => ({
    deezer: document.body.innerText.split("\n").filter((l) => /deezer/i.test(l)),
    broken: [...document.images].filter((i) => i.checkVisibility() && i.complete && !i.naturalWidth && getComputedStyle(i).opacity !== "0").map((i) => i.src),
    blank: [...document.querySelectorAll("h1, h2, button")].filter((e) => e.checkVisibility() && /undefined|null|NaN/.test(e.innerText)).map((e) => e.innerText),
  }));
  check(still, `${name}: nothing is left spinning`);
  if (!names) check(!seen.deezer.length, `${name}: nobody names Deezer`, seen.deezer.join(" | "));
  check(!seen.broken.length, `${name}: no broken picture`, seen.broken.join(" "));
  check(!seen.blank.length, `${name}: no blank value`, seen.blank.join(" | "));
}
const go = async (page, hash) => {
  await page.evaluate((h) => (location.hash = h), hash);
  await page.waitForTimeout(400);
};

// -- the walk ----------------------------------------------------------------------
const admin = await person("admin");
await admin.call("POST", "/api/login", { username: "alice", password: PASSWORD });
const { token } = await admin.call("POST", "/api/admin/invites", {});
const { ctx, page, call } = await person("elodie");
await call("POST", "/api/invites/redeem", {
  token, username: "elodie", password: PASSWORD, password_confirm: PASSWORD,
});

// Their first screen: the source's artists, with their portraits.
await page.goto(base + "/app/");
const tile = (who) => page.locator("button.tile", { hasText: who }).first();
/** The first screen draws 36 of the chart's hundred: down the list until this one. */
const like = async (who) => {
  await page.locator("button.tile").first().waitFor();
  for (let all = 0; !(await tile(who).count()); ) {
    const now = await page.locator("button.tile").count();
    if (now === all) throw new Error(`onboarding: ${who} is not among the ${all} artists`);
    all = now;
    await page.locator("button.tile").last().scrollIntoViewIfNeeded();
    await page.waitForFunction((n) => document.querySelectorAll("button.tile").length > n, all, { timeout: 15000 }).catch(() => {});
  }
  await tile(who).click();
};
await page.locator("button.tile").first().waitFor();
await look(page, "onboarding", { portraits: true });
await like("Justice");
await page.waitForFunction(() => document.querySelectorAll("button.tile .near").length > 0, null, { timeout: 15000 }).catch(() => {});
if (SOURCE === "youtube") check(await page.locator(".tile .near").count(), "onboarding: a like brings who is close");
await like("Daft Punk");
await look(page, "onboarding-aime");
await page.fill("#ob-search", "daft");
await page.waitForFunction(() => document.querySelectorAll("button.tile").length === 1);
await look(page, "onboarding-recherche");
await page.fill("#ob-search", "");
await page.click("button.finish");
await page.waitForFunction(() => /2 sur 2/i.test(document.querySelector(".steplabel").textContent));
await look(page, "onboarding-comptes");
await page.click("button.finish");
await page.waitForFunction(() => !document.querySelector(".steplabel"));
await page.locator("h1, h2").first().waitFor();
await look(page, "accueil-vide");

const row = (title) => page.locator(".row", { hasText: title }).first();
/** The player shows this title and what it makes the sound with runs. */
const sounds = (title) => page
  .waitForFunction((t) => document.querySelector(".now, .mini")?.innerText.includes(t)
    && window.heard.some((a) => !a.paused && a.currentTime > 0.05), title, { timeout: 20000 })
  .then(() => true, () => false);
async function play(title, where) {
  await row(title).locator("button.play").dispatchEvent("click");
  check(await sounds(title), `${where}: « ${title} » plays`);
}
async function heart(where) {
  const it = page.locator("button.heart").first();
  const answered = page.waitForResponse((r) => /\/api\/favorite\//.test(r.url()));
  await it.click();
  check((await answered).ok(), `${where}: the heart is kept`);
}

// The source's own words, then the screens they open.
await go(page, "/search/daft%20punk");
await row("One More Time").waitFor();
await look(page, "recherche");
await play("One More Time", "recherche");
await look(page, "lecture");
const song = (await call("GET", "/api/search?q=daft+punk")).tracks.find((t) => t.title === "Voyager");
await go(page, "/album/" + song.album.deezer_id);
await look(page, "album");
check(await row("Voyager").count(), "album: its titles, from the source");
await go(page, "/artist/" + song.artist.deezer_id);
await look(page, "artiste");

// The releases of who they follow, once the server has looked.
await admin.call("POST", "/api/releases/check", {});
while ((await admin.call("GET", "/api/releases/settings")).running) await page.waitForTimeout(500);
await page.reload();
await go(page, "/");
await look(page, "accueil");
await go(page, "/releases");
await look(page, "nouveautes");
const fresh = (await call("GET", "/api/releases")).releases;
check(fresh.length === 1 && fresh[0].title === "Hyperdrama", "nouveautés: what came out today", JSON.stringify(fresh.map((r) => r.title)));
await go(page, "/album/" + fresh[0].deezer_id);
await row("Neverender").waitFor();
await look(page, "album-pas-ici");
await play("Neverender", "nouveautés");
await page.locator("button[aria-label='Favori'], .heart").first().waitFor();
await heart("album-pas-ici");
await go(page, "/");
await go(page, "/album/" + fresh[0].deezer_id);
check(await row("Neverender").count(), "a liked album keeps its titles");
await go(page, "/artist/" + fresh[0].artist.deezer_id);
await look(page, "artiste-suivi");
const far = (await call("POST", "/api/flow", { d: 1 })).tracks.find((t) => t.artist.name === "Air");
check(!!far, "flow: somebody the library has nothing of");
await go(page, "/artist/" + far.artist.deezer_id);
await look(page, "artiste-pas-ici");
await page.locator(".actions button").first().click();
check(await sounds("La femme d'argent"), "an artist nothing here is by: « Lire » plays");
await page.locator(".actions button.second").first().click();
await look(page, "artiste-radio");
await page.locator(".tabs button", { hasText: "Titres" }).click();
await look(page, "artiste-titres");
await heart("artiste-pas-ici");
await go(page, "/");
await go(page, "/artist/" + far.artist.deezer_id);
await look(page, "artiste-suivi-sans-titre");

// A playlist of the source, by its link.
await go(page, "/import");
await look(page, "import");
await page.fill("input[placeholder^='https://open']", SOURCE === "fake" ? "https://fake.example/p/mix" : "https://music.youtube.com/playlist?list=PLfrenchtouch00");
await page.click("button.go");
await page.locator("text=Enregistrer").first().waitFor();
await look(page, "import-lu");
await page.locator("button.ghost", { hasText: "Enregistrer" }).click();
await page.locator("button.pill", { hasText: "Enregistrer" }).click();
await page.locator("button.ghost", { hasText: /playlist/i }).first().waitFor();
await page.locator("button.ghost", { hasText: /playlist/i }).first().click();
await row("Genesis").waitFor();
await look(page, "playlist");

// Kept, then heard with no network at all.
await page.locator("button[aria-label*='élécharger']").first().click();
await page.waitForFunction(() => document.querySelector("[aria-label*='éléchargé'], [aria-label*='etirer']"), null, { timeout: 60000 }).catch(() => {});
await page.waitForTimeout(4000);
await look(page, "playlist-telechargee");
await ctx.setOffline(true);
await page.waitForTimeout(500);
await play("Genesis", "hors ligne");
await look(page, "hors-ligne");
await ctx.setOffline(false);

await go(page, "/library/artists");
await look(page, "bibliotheque-artistes");
await go(page, "/library/albums");
await look(page, "bibliotheque-albums");
for (const part of ["sources", "discovery", "account"]) {
  await go(page, "/settings/" + part);
  await look(page, "reglages-" + part, { names: part === "sources" });
}
// A tone of three seconds has no style of its own: their taste is given here.
await page.route("**/api/explorer/styles", (route) => route.fulfill({ json: {
  source: "listens", tracks: 9, styles: [{ name: "House", tracks: 9, weight: 1, leaf: false, picture: null }] } }));
await go(page, "/search");
const style = page.locator("[aria-label^='Découvrir ']").first();
await style.waitFor({ timeout: 20000 }).catch(() => {});
await look(page, "explorer");
check(await style.count(), "explorer: a style to discover");
if (await style.count()) {
  await style.click();
  await page.locator("button.go").click();
  const found = page.locator(".row", { hasText: "2026" });
  await found.waitFor({ timeout: 30000 }).catch(() => {});
  await look(page, "explorer-decouvrir");
  const says = (await page.locator(".pcount").allInnerTexts()).join(", ");
  check(await found.count(), "explorer: playlists named after the style", says);
  // Nobody listened to those titles.
  check(!/vérifi/.test((await found.locator(".pcount").allInnerTexts()).join()), "explorer: nothing claims it was checked", says);
  await found.locator("button.play").click();
  check(await page.waitForFunction(() => window.heard.some((a) => !a.paused && a.currentTime > 0.05), null, { timeout: 20000 })
    .then(() => true, () => false), "explorer: a found playlist plays");
}
await page.locator("button[aria-label='Toutes les stations']").first().click();
await page.waitForTimeout(800);
await look(page, "explorer-stations");
await page.locator("button.x[aria-label='Fermer']").first().click();
await go(page, "/");
await page.locator("button", { hasText: "Lancer le Flow" }).first().click();
await page.waitForTimeout(2500);
await look(page, "flow");

// « Diffuser »: a screen, opened by its link, that this phone drives.
await page.locator("button[aria-label='Appareils'], button.rb").first().dispatchEvent("click");
await page.waitForTimeout(800);
await look(page, "appareils");
await page.locator("button.door").first().click();
await page.locator(".sheet svg[role=img]").waitFor();
await look(page, "diffuser");
const link = (await call("GET", "/api/cast/links")).links[0];
const tv = await (await browser.newContext({ viewport: { width: 1280, height: 720 } })).newPage();
await tv.goto(base + link.path);
await page.locator(".sheet button.primary").first().click();
const shown = await tv.waitForFunction(() => { const a = document.querySelector("audio"); return a && !a.paused && a.currentTime > 0.05; }, null, { timeout: 30000 }).then(() => true, () => false);
check(shown, "« Diffuser »: the screen plays what the phone was playing");
await look(tv, "ecran");
await look(page, "diffuser-pilote");

// The admin's side: the sources, the server.
await admin.page.goto(base + "/app/");
await admin.page.waitForTimeout(1500);
await look(admin.page, "admin-accueil");
for (const part of ["sources", "server", "account"]) {
  await go(admin.page, "/settings/" + part);
  await look(admin.page, "admin-" + part, { names: true });
}

const wrong = said.split("\n").filter((l) => /Traceback|HTTP\/1.1" 5\d\d/.test(l));
check(!wrong.length, "the server answered everything", wrong.join(" | "));
console.log(`${state.checked} checks, ${state.failed} failed`);
await browser.close();
process.exit(state.failed ? 1 : 0);
