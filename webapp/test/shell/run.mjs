#!/usr/bin/env node
// The shell as a person meets it: what the 2026-12 web audit found on screen and
// no other bench looks at (toasts leaving, header bands, an unknown address, a
// menu near the bottom edge, a screen that failed while the link was down…).
//
//   npm run build && node test/shell/run.mjs
//   ONLY=toast,menu  SHOTS=/tmp/shell  DIST=/path/to/dist  node test/shell/run.mjs
//
// Counts, geometry and colours, never wall-clock durations.
import { mkdirSync } from "node:fs";
import { loadPlaywright, startServer, login, checker, deezerHost, pathOn, silence } from "../harness.mjs";
import { trackEntityRef } from "../../src/lib/entity.js";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer(["--podcasts"]);
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM || undefined,
  args: ["--no-sandbox", "--autoplay-policy=no-user-gesture-required"],
});
const { check, state } = checker();
const SHOTS = process.env.SHOTS || "";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const ONLY = (process.env.ONLY || "").split(",").filter(Boolean);
const WAV = silence(200);
const PHONE = { width: 412, height: 915, phone: true };
const SMALL = { width: 360, height: 740, phone: true };
const DESK = { width: 1280, height: 800, phone: false };

async function open({ width, height, phone, theme = "encre", hash = "#/", sw = false, init = null, signIn = true } = {}) {
  const ctx = await browser.newContext({
    viewport: { width, height },
    deviceScaleFactor: 1,
    isMobile: phone,
    hasTouch: phone,
    serviceWorkers: sw ? "allow" : "block",
  });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(pathOn("/api/stream/"), (r) =>
    r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  await ctx.addInitScript((t) => localStorage.setItem("ui.theme", JSON.stringify(t)), theme);
  if (init) await ctx.addInitScript(init);
  const page = await ctx.newPage();
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));
  if (signIn) await login(page, base);
  await page.goto("about:blank");
  await page.goto(base + "/app/" + hash);
  if (signIn) await page.waitForSelector("main", { timeout: 60000 });
  await page.waitForTimeout(600);
  const shot = async (name) => SHOTS && page.screenshot({ path: `${SHOTS}/${name}.png` });
  return { ctx, page, shot, errors };
}

/** Contrast of `sel`'s ink on the pixels really painted behind it. */
async function contrast(page, sel) {
  const el = page.locator(sel).first();
  await el.scrollIntoViewIfNeeded();
  const box = await el.boundingBox();
  const ink = await el.evaluate((n) => {
    const c = getComputedStyle(n).color;
    n.style.setProperty("transition", "none", "important");
    n.style.setProperty("color", "transparent", "important");
    return c;
  });
  const png = await page.screenshot({
    clip: { x: box.x + 2, y: box.y + 2, width: Math.max(4, Math.min(box.width - 4, 120)), height: Math.max(4, box.height - 4) },
  });
  await el.evaluate((n) => n.style.removeProperty("color"));
  return page.evaluate(
    async ({ bytes, ink }) => {
      const bmp = await createImageBitmap(new Blob([new Uint8Array(bytes)], { type: "image/png" }));
      const c = document.createElement("canvas");
      c.width = bmp.width;
      c.height = bmp.height;
      const x = c.getContext("2d", { willReadFrequently: true });
      x.drawImage(bmp, 0, 0);
      const d = x.getImageData(0, 0, c.width, c.height).data;
      const bg = [0, 0, 0];
      for (let i = 0; i < d.length; i += 4) for (let k = 0; k < 3; k++) bg[k] += d[i + k];
      const n = d.length / 4;
      const back = bg.map((v) => v / n);
      x.clearRect(0, 0, 1, 1);
      x.fillStyle = ink;
      x.fillRect(0, 0, 1, 1);
      const f = [...x.getImageData(0, 0, 1, 1).data];
      const a = f[3] / 255;
      const fore = back.map((v, k) => v * (1 - a) + f[k] * a);
      const lum = (rgb) =>
        rgb.map((v) => ((v /= 255) <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)).reduce((s, v, k) => s + v * [0.2126, 0.7152, 0.0722][k], 0);
      const [p, q] = [lum(fore), lum(back)];
      return +((Math.max(p, q) + 0.05) / (Math.min(p, q) + 0.05)).toFixed(2);
    },
    { bytes: [...png], ink }
  );
}

const scenarios = {
  // -- W1: a leaving toast keeps its size and its place --------------------------
  async toast() {
    for (const [name, size] of [["phone", PHONE], ["desktop", DESK]]) {
      const { ctx, page, shot } = await open({ ...size, hash: "#/playlist/" + ids.big });
      await page.waitForSelector(".row.track", { timeout: 30000 });
      await page.evaluate(() => {
        window.__pill = [];
        const loop = () => {
          const p = document.querySelector(".toast");
          if (p) {
            const r = p.getBoundingClientRect();
            const leaving = p.closest(".tslot").getAnimations().length > 0 || getComputedStyle(p.closest(".tslot")).position === "absolute";
            window.__pill.push({ w: r.width, h: r.height, y: r.y, leaving });
          }
          requestAnimationFrame(loop);
        };
        loop();
      });
      await page.locator('.row.track button[aria-label*="avori"]').first().click();
      await page.waitForSelector(".toast", { timeout: 15000 });
      await page.waitForTimeout(1200);
      const rest = await page.evaluate(() => {
        const r = document.querySelector(".toast").getBoundingClientRect();
        window.__pill.length = 0;
        return { w: r.width, h: r.height, y: r.y };
      });
      await shot(`toast-${name}`);
      await page.waitForFunction(() => !document.querySelector(".toast"), null, { timeout: 15000 });
      const out = await page.evaluate(() => window.__pill.filter((p) => p.leaving));
      const dw = Math.max(0, ...out.map((p) => Math.abs(p.w - rest.w)));
      const dh = Math.max(0, ...out.map((p) => Math.abs(p.h - rest.h)));
      const dy = Math.max(0, ...out.map((p) => Math.abs(p.y - rest.y)));
      check(out.length > 0, `toast ${name}: the exit was sampled`, `${out.length} frames`);
      check(dw < 1 && dh < 1, `toast ${name}: it leaves at its own size`, `Δw ${dw.toFixed(1)} Δh ${dh.toFixed(1)} px from ${rest.w.toFixed(0)}x${rest.h.toFixed(0)}`);
      check(dy <= 8.5, `toast ${name}: it leaves from its place (8 px of rise at most)`, `Δy ${dy.toFixed(1)} px`);
      await ctx.close();
    }
  },

  // -- W2: « Réglages › Serveur » reads on the three themes --------------------------
  async server() {
    for (const theme of ["papier", "encre", "pochette"]) {
      const { ctx, page, shot } = await open({ ...PHONE, theme, hash: "#/settings/server" });
      for (const label of ["Compléter depuis MusicBrainz", "Compléter les crédits", "Tout recommencer"]) {
        const sel = `.bar :is(button, label):has-text("${label}")`;
        await page.waitForSelector(sel, { timeout: 30000 });
        const c = await contrast(page, sel);
        check(c >= 4.5, `server ${theme}: « ${label} » is readable`, `${c}:1`);
      }
      await shot(`server-${theme}`);
      await ctx.close();
    }
  },

  // -- W3: a show's and a credits page's header band -----------------------------------
  async band() {
    for (const theme of ["papier", "encre", "pochette"])
      for (const [name, hash] of [["show", "#/podcast/" + ids.podcast.show], ["credits", "#/credits/Nadia%20Ourdane"]]) {
        const { ctx, page, shot } = await open({ ...PHONE, theme, hash });
        await page.waitForSelector(".gh h1", { timeout: 30000 });
        await page.waitForTimeout(700);
        await shot(`band-${name}-${theme}`);
        const c = await contrast(page, ".gh h1");
        check(c >= 4.5, `band ${name} ${theme}: the title is readable`, `${c}:1`);
        if (await page.locator(".gh .muted").count()) {
          const m = await contrast(page, ".gh .muted");
          check(m >= 4.5, `band ${name} ${theme}: the second line too`, `${m}:1`);
        }
        await ctx.close();
      }
  },

  // -- W4: a screen that failed while the link was down asks again when it is back -----
  async recover() {
    const { ctx, page, shot } = await open({ ...PHONE });
    let asked = 0;
    const paths = [];
    page.on("request", (r) => /^\/api\/album\/[^/]+$/.test(new URL(r.url()).pathname) && paths.push(r.url()) && asked++);
    const track = await page.evaluate(async (id) => (await (await fetch("/api/playlist/" + id)).json()).tracks[0], ids.big);
    const album = trackEntityRef(track, "album", track.album);
    await ctx.setOffline(true);
    await page.goto(base + "/app/#/album/" + album);
    await page.waitForSelector(".failed", { timeout: 60000 });
    const failed = asked;
    await page.waitForTimeout(500);
    await ctx.setOffline(false);
    const back = await page.waitForSelector(".banner h1", { timeout: 8000 }).then(() => true, () => false);
    await shot("recover");
    check(back, "recover: the album opens by itself once the link is back");
    check(asked - failed === 1, "recover: one request, not a storm", paths.slice(failed).map((u) => u.slice(base.length)).join(" "));
    await ctx.close();
  },

  // -- W5: an address nothing answers ----------------------------------------------
  async notfound() {
    for (const [name, size] of [["phone", PHONE], ["desktop", DESK]]) {
      const { ctx, page, shot } = await open({ ...size, hash: "#/nimporte" });
      await shot(`notfound-${name}`);
      const text = await page.evaluate(() => document.querySelector(".route-host")?.innerText.trim() || "");
      check(/Page introuvable/.test(text), `notfound ${name}: the page says so`, JSON.stringify(text));
      const home = page.locator('.route-host button:has-text("Accueil")');
      if (await home.count()) {
        await home.click();
        await page.waitForTimeout(300);
      }
      check((await page.evaluate(() => location.hash)) === "#/", `notfound ${name}: « Accueil » leads home`);
      await ctx.close();
    }
  },

  // -- W6: the whole menu is on screen ---------------------------------------------
  async menu() {
    for (const height of [700, 800, 1000]) {
      const { ctx, page, shot } = await open({ width: 1280, height, phone: false, hash: "#/playlist/" + ids.big });
      await page.waitForSelector(".row.track", { timeout: 30000 });
      const at = await page.evaluate(() => {
        const rows = [...document.querySelectorAll(".row.track")].map((r) => r.getBoundingClientRect()).filter((r) => r.bottom < innerHeight - 100);
        const r = rows.at(-1);
        return { x: r.x + 300, y: r.y + r.height / 2 };
      });
      await page.mouse.click(at.x, at.y, { button: "right" });
      await page.waitForSelector(".menu", { timeout: 5000 });
      await page.waitForTimeout(500);
      await shot(`menu-${height}`);
      const bottom = await page.evaluate(() => document.querySelector(".menu").getBoundingClientRect().bottom);
      check(bottom <= height - 7, `menu ${height}: it ends above the edge`, `${bottom.toFixed(1)} of ${height}`);
      await ctx.close();
    }
  },

  // -- W7: the sheet does not call a playing title dead -------------------------------
  async replace() {
    const { ctx, page, shot } = await open({ ...DESK, hash: "#/playlist/" + ids.big });
    await page.locator(".row.track").first().click({ button: "right" });
    await page.locator('.menu [role="menuitem"]:has-text("Remplacer le titre")').click();
    await page.waitForSelector(".sheet header p");
    await page.waitForTimeout(400);
    await shot("replace");
    const line = await page.locator(".sheet header p").innerText();
    check(!/plus lisible/.test(line) && line.trim().length > 0, "replace: the sheet names the title and nothing else", JSON.stringify(line));
    await ctx.close();
  },

  // -- W8: a remote-control link cut in half -------------------------------------------
  async rclink() {
    const { ctx, page, shot } = await open({ ...PHONE, hash: "#/rc/xxx", signIn: false });
    await page.waitForFunction(() => document.body.innerText.trim().length > 3, null, { timeout: 30000 });
    await page.waitForTimeout(400);
    await shot("rclink");
    const text = await page.evaluate(() => document.body.innerText);
    check(/Ce lien n'est plus valide/.test(text) && !/mot de passe/i.test(text), "rclink: the link is said dead, no login asked", JSON.stringify(text.slice(0, 80)));
    await ctx.close();
  },
};

for (const [name, run] of Object.entries(scenarios)) {
  if (ONLY.length && !ONLY.includes(name)) continue;
  try {
    await run();
  } catch (e) {
    check(false, `${name}: the scenario ran`, String(e.message || e).split("\n")[0]);
  }
}

await browser.close();
await stop();
console.log(`\n${state.checked - state.failed}/${state.checked} checks passed`);
process.exit(state.failed ? 1 : 0);
