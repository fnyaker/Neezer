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
import { loadPlaywright, startServer, login, checker, deezerHost, pathOn, silence, still } from "../harness.mjs";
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
// ms: longer than the hold that opens a menu on an iPhone.
const HOLD = 800;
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
  await still(page);
  const shot = async (name) => SHOTS && page.screenshot({ path: `${SHOTS}/${name}.png` });
  return { ctx, page, shot, errors };
}

/** The document has painted something (the frame drawn before any bundle). */
const painted = (page) =>
  page.waitForFunction(() => performance.getEntriesByName("first-contentful-paint").length > 0, null, { timeout: 30000 }).catch(() => {});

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
      // Read from the frames themselves: asked for afterwards, the pill had left
      // before a loaded machine answered (its life is 2 to 4 s).
      await page.waitForFunction(() => window.__pill.some((p) => !p.leaving), null, { timeout: 30000 });
      await shot(`toast-${name}`);
      await page.waitForFunction(() => !document.querySelector(".toast"), null, { timeout: 30000 });
      const pill = await page.evaluate(() => window.__pill);
      const at = pill.findLastIndex((p) => !p.leaving);
      const rest = pill[at];
      const out = pill.slice(at + 1);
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
      const button = (label) => [label, `.bar :is(button, label):has-text("${label}")`];
      for (const [label, sel] of [
        ["Compléter avec MusicBrainz", '.card li .name:has-text("Compléter avec MusicBrainz")'], // a night job's row now
        button("Compléter les crédits"),
        button("Tout recommencer"),
      ]) {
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
        await still(page);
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
    await still(page);
    await ctx.setOffline(false);
    const back = await page.waitForSelector(".banner h1", { timeout: 30000 }).then(() => true, () => false);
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
        await page.waitForFunction(() => location.hash === "#/", null, { timeout: 30000 }).catch(() => {});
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
      await page.waitForSelector(".menu", { timeout: 30000 });
      await still(page);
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
    await still(page);
    await shot("replace");
    const line = await page.locator(".sheet header p").innerText();
    check(!/plus lisible/.test(line) && line.trim().length > 0, "replace: the sheet names the title and nothing else", JSON.stringify(line));
    await ctx.close();
  },

  // -- W8: a remote-control link cut in half -------------------------------------------
  async rclink() {
    const { ctx, page, shot } = await open({ ...PHONE, hash: "#/rc/xxx", signIn: false });
    await page.waitForFunction(() => document.body.innerText.trim().length > 3, null, { timeout: 30000 });
    await still(page);
    await shot("rclink");
    const text = await page.evaluate(() => document.body.innerText);
    check(/Ce lien n'est plus valide/.test(text) && !/mot de passe/i.test(text), "rclink: the link is said dead, no login asked", JSON.stringify(text.slice(0, 80)));
    await ctx.close();
  },

  // -- W9: what is painted before the bundle is the frame the app then fills ------------
  async boot() {
    const box = (page, sel) =>
      page.evaluate((s) => {
        const n = document.querySelector(s);
        if (!n || getComputedStyle(n).display === "none") return null;
        const r = n.getBoundingClientRect();
        const c = getComputedStyle(n);
        return { x: r.x, y: r.y, r: r.right, b: r.bottom, line: [c.borderTopColor, c.borderRightColor, c.borderBottomColor], bg: c.backgroundColor };
      }, sel);
    for (const [name, size] of [["phone", PHONE], ["small", SMALL], ["desktop", DESK]]) {
      for (const theme of ["encre", "papier", "pochette"]) {
        const { ctx, page, shot } = await open({ ...size, theme });
        let release;
        const held = new Promise((r) => (release = r));
        await ctx.route(/\/app\/assets\/.*\.(js|css)$/, async (r) => (await held, r.continue()));
        await page.goto("about:blank");
        await page.goto(base + "/app/", { waitUntil: "commit" });
        await painted(page);
        const pairs = [[".b-top", ".topbar", "b"], [".b-find", ".topbar .search", "y"], [".b-find", ".topbar .search", "r"], ["bar", "bar", "y"], ...(size.phone ? [] : [[".b-side", ".sidebar", "r"]])];
        const bar = size.phone ? ".mobilenav" : "footer.player";
        const early = {};
        for (const [a] of pairs) early[a] = await box(page, a === "bar" ? "#boot .b-bar" : "#boot " + a);
        const ground = await page.evaluate(() => getComputedStyle(document.documentElement).backgroundColor);
        const paint = await page.evaluate(() => performance.getEntriesByName("first-contentful-paint").length);
        // A page with nothing painted never answers a screenshot.
        if (SHOTS) await page.screenshot({ path: `${SHOTS}/boot-${name}-${theme}-before.png`, timeout: 5000 }).catch(() => {});
        release();
        await page.waitForSelector("main", { timeout: 30000 });
        await still(page);
        await shot(`boot-${name}-${theme}-after`);
        const off = [];
        for (const [a, b, edge] of pairs) {
          const real = await box(page, a === "bar" ? bar : b);
          if (!early[a] || !real) off.push(`${a}: ${early[a] ? "no " + b : "nothing painted"}`);
          else if (Math.abs(early[a][edge] - real[edge]) > 1.5) off.push(`${a}: ${early[a][edge]} then ${real[edge]}`);
        }
        const after = await page.evaluate(() => getComputedStyle(document.documentElement).backgroundColor);
        check(paint === 1 && !off.length && ground === after, `boot ${name} ${theme}: the frame is painted before any bundle, and does not move`, off.join("; ") || (ground === after ? "" : `${ground} → ${after}`));
        check((await page.locator("#boot").count()) === 0, `boot ${name} ${theme}: it is gone once the app is there`);
        await ctx.close();
      }
    }
    // Signed out, an invitation, a party: the mark, never the bars of an app.
    const { ctx, page } = await open({ ...PHONE, signIn: false });
    await ctx.route(/\/app\/assets\/.*\.js$/, () => {});
    await page.goto("about:blank");
    await page.goto(base + "/app/", { waitUntil: "commit" });
    await painted(page);
    const seen = await page.evaluate(() => ({
      bars: [...document.querySelectorAll("#boot i")].filter((i) => getComputedStyle(i).display !== "none").length,
      mark: !!document.querySelector("#boot svg"),
    }));
    check(seen.mark && !seen.bars, "boot: signed out, the mark without the bars", JSON.stringify(seen));
    await ctx.close();
  },

  // -- W10, W13: what the first screen asks for, and a sheet opened offline ----------------
  async launch() {
    // The first launch after a login: the account is adopted, its stores cleared.
    const { ctx, page } = await open({
      ...PHONE,
      init: () => {
        const real = window.fetch;
        window.__fav = 0;
        window.fetch = (...a) => {
          if (String(a[0]?.url || a[0]).includes("/me/favorite-ids")) window.__fav++;
          return real(...a);
        };
      },
    });
    await page.waitForSelector(".home h1", { timeout: 30000 });
    await still(page, { quiet: 1000 }); // a second asking would follow the first at once
    const fav = await page.evaluate(() => window.__fav);
    check(fav === 1, "launch: the favourites are asked once", `${fav}`);
    await ctx.close();

    const sw = await open({ ...PHONE, sw: true, hash: "#/playlist/" + ids.big });
    await sw.page.evaluate(() => navigator.serviceWorker.ready);
    const staged = await sw.page.evaluate(async () => {
      const want = (await (await fetch("/app/version.json")).json()).assets;
      for (let i = 0; i < 60; i++) {
        let n = 0;
        for (const u of want) if (await caches.match(u)) n++;
        if (n === want.length) return { n, of: want.length };
        await new Promise((r) => setTimeout(r, 500));
      }
      return { n: -1, of: want.length };
    });
    check(staged.n === staged.of, "launch: the worker holds every file of the build", JSON.stringify(staged));
    await sw.ctx.setOffline(true);
    await sw.page.reload();
    await sw.page.waitForSelector(".row.track", { timeout: 30000 });
    await sw.page.evaluate(() => {
      window.__in = [];
      const a = Element.prototype.animate;
      Element.prototype.animate = function (k, o) {
        window.__in.push(this.className + "");
        return a.call(this, k, o);
      };
    });
    await sw.page.locator(".row.track").first().dispatchEvent("contextmenu", { clientX: 100, clientY: 300 });
    await sw.page.locator('.menu [role="menuitem"]:has-text("Partager")').click();
    const opened = await sw.page.waitForSelector('.sheet[role="dialog"]', { timeout: 30000 }).then(() => true, () => false);
    await still(sw.page);
    await sw.shot("lazy-share-offline");
    check(opened, "launch: a sheet never opened before opens offline");
    check(await sw.page.evaluate(() => window.__in.some((c) => /\bsheet\b/.test(c))), "launch: and enters with its transition");
    await sw.ctx.close();
  },

  // -- W12: the player opens, THEN the animation starts -----------------------------------
  async opening() {
    for (const [name, size] of [["phone", PHONE], ["desktop", DESK]]) {
      const { ctx, page } = await open({ ...size, hash: "#/playlist/" + ids.big, init: () => localStorage.setItem("ui.viz.mode", '"smart"') });
      await page.locator(".row.track").first().click({ position: { x: 150, y: 20 } });
      await page.waitForSelector("footer.player .now .t", { timeout: 30000 });
      await still(page);
      await page.evaluate(() => {
        window.__early = null;
        const loop = () => {
          const h = document.querySelector(".player-host");
          if (h) {
            const moving = h.getAnimations().some((a) => a.playState === "running");
            const n = h.querySelectorAll("canvas").length;
            if (window.__early === null) window.__early = 0;
            if (moving) window.__early = Math.max(window.__early, n);
          }
          requestAnimationFrame(loop);
        };
        loop();
      });
      await page.locator("footer.player .now").click();
      await page
        .waitForFunction(() => {
          const h = document.querySelector(".player-host");
          return h?.querySelector("canvas") && !h.getAnimations().some((a) => a.playState === "running");
        }, null, { timeout: 30000 })
        .catch(() => {}); // the checks below say what is missing
      const r = await page.evaluate(() => ({ early: window.__early, now: document.querySelectorAll(".player-host canvas").length }));
      check(r.early === 0, `opening ${name}: no canvas is built while the player moves`, JSON.stringify(r));
      check(r.now > 0, `opening ${name}: the animation is there after`, JSON.stringify(r));
      await ctx.close();
    }
  },

  // -- W18, W19: the home with nothing playing ----------------------------------------------
  async idle() {
    for (const [name, size] of [["phone", PHONE], ["small", SMALL], ["desktop", DESK]]) {
      for (const theme of name === "small" ? ["encre"] : ["encre", "papier", "pochette"]) {
        const { ctx, page, shot } = await open({ ...size, theme });
        await page.waitForSelector(".home h1");
        await still(page);
        await shot(`home-idle-${name}-${theme}`);
        const r = await page.evaluate(() => {
          const seen = (n) => n && n.offsetParent !== null && getComputedStyle(n).visibility !== "hidden";
          return {
            flow: [...document.querySelectorAll("button")].filter((b) => seen(b) && /Lancer (le|mon) Flow/.test(b.innerText + (b.getAttribute("aria-label") || ""))).length,
            nothing: (document.body.innerText.match(/Rien en/g) || []).length,
            card: getComputedStyle(document.querySelector("footer.player")).visibility,
            room: innerHeight - document.querySelector("main").getBoundingClientRect().bottom,
          };
        });
        check(r.flow === 1, `idle ${name} ${theme}: one Flow on screen`, `${r.flow}`);
        check(r.nothing <= (size.phone ? 0 : 1), `idle ${name} ${theme}: « rien en lecture » at most once`, `${r.nothing}`);
        if (size.phone) check(r.card === "hidden" && r.room <= 66, `idle ${name} ${theme}: no empty card, its 64 px are the page's`, JSON.stringify(r));
        await ctx.close();
      }
    }
    // The card comes: with a transition, and nothing of the page moves.
    const { ctx, page, shot } = await open({ ...PHONE, hash: "#/playlist/" + ids.big });
    await page.waitForSelector(".row.track");
    await page.evaluate(() => (document.querySelector("main").scrollTop = 900));
    await still(page, { quiet: 400 });
    const y = () => page.evaluate(() => document.querySelector("main").scrollTop + "/" + document.querySelector(".route-host").getBoundingClientRect().y);
    const before = await y();
    await page.evaluate(() => {
      // The browser's own event, not frames: a loaded machine draws none of them.
      window.__op = [];
      const card = document.querySelector("footer.player");
      card.addEventListener("transitionend", (e) => e.target === card && window.__op.push([e.propertyName, e.elapsedTime]));
    });
    await page.evaluate(() => {
      const rows = [...document.querySelectorAll(".row.track .t")];
      rows[Math.floor(rows.length / 2)].click();
    });
    await page.waitForFunction(() => getComputedStyle(document.querySelector("footer.player")).opacity === "1" && document.querySelector("footer.player .t"), null, { timeout: 30000 });
    await still(page);
    await shot("mini-first");
    const steps = await page.evaluate(() => window.__op);
    check((await y()) === before, "idle: the card arrives and the list stays under the finger", `${before} → ${await y()}`);
    check(steps.some(([p, s]) => p === "opacity" && s > 0), "idle: the card fades in", JSON.stringify(steps));
    await ctx.close();
  },

  // -- W20, W47: a title without words, on the desktop's player and the phone's -------------
  async nowords() {
    for (const [name, size] of [["phone", PHONE], ["desktop", DESK]]) {
      for (const theme of ["encre", "papier", "pochette"]) {
        const { ctx, page, shot } = await open({ ...size, theme, hash: "#/playlist/" + ids.big });
        await ctx.route(pathOn("/api/lyrics/"), (r) => r.fulfill({ status: 200, contentType: "application/json", body: '{"lyrics":null}' }));
        await page.locator(".row.track").first().click({ position: { x: 150, y: 20 } });
        await page.waitForSelector("footer.player .now .t", { timeout: 30000 });
        await page.locator("footer.player .now").click();
        await page.waitForSelector(size.phone ? ".m .footer" : ".d .side");
        await still(page, { quiet: 400 });
        if (size.phone) {
          await shot(`np-${name}-${theme}`);
          const g = await page.evaluate(() => {
            const text = (sel) => {
              const n = document.querySelector(sel);
              const w = document.createTreeWalker(n, NodeFilter.SHOW_TEXT);
              const r = document.createRange();
              r.selectNodeContents(w.nextNode());
              return r.getBoundingClientRect().x;
            };
            const peek = document.querySelector(".m .peek").getBoundingClientRect();
            const door = document.querySelector(".m .fb.file").getBoundingClientRect();
            return { t: text(".m .info .t"), a: text(".m .info .a"), gap: peek.y - door.bottom, end: innerHeight - peek.bottom };
          });
          check(Math.abs(g.t - g.a) < 1, `nowords phone ${theme}: the artist starts where the title does (W31)`, `${g.t} / ${g.a}`);
          check(g.gap >= 6 && g.end >= 0, `nowords phone ${theme}: « À propos » has its own air (W32)`, JSON.stringify(g));
          await page.locator('.m .fb[aria-label="Paroles"]').click();
          await still(page);
        }
        await shot(`nowords-${name}-${theme}`);
        const r = await page.evaluate(() => ({
          said: (document.body.innerText.match(/Paroles indisponibles/g) || []).length,
          card: [...document.querySelectorAll(".player-host button")].filter((b) => /Créer une carte/.test(b.innerText)).length,
          col: !!document.querySelector(".lyrics-col"),
          menus: [...document.querySelectorAll(".d button")].filter((b) => /^Plus/.test(b.innerText.trim() || b.getAttribute("aria-label") || "")).length,
        }));
        check(r.said <= 1 && r.card === 0, `nowords ${name} ${theme}: said once, no dead button`, JSON.stringify(r));
        if (!size.phone) {
          check(!r.col, `nowords ${name} ${theme}: no empty column`);
          check(r.menus === 1, `nowords ${name} ${theme}: one overflow menu (W47)`, `${r.menus}`);
        }
        await ctx.close();
      }
    }
  },

  // -- W10: the lyric card's code is fetched at its first opening; both openings
  //    and the closing keep their transition.
  async lyriccard() {
    const { ctx, page } = await open({ ...DESK, hash: "#/playlist/" + ids.big });
    const lines = ["Une ligne", "Une autre", "Encore une"].map((text, i) => ({ text, words: text, t: i * 2, time: i * 2 }));
    await ctx.route(pathOn("/api/lyrics/"), (r) =>
      r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ lyrics: { synced: null, plain: lines.map((l) => l.text).join("\n"), lines, text: lines.map((l) => l.text).join("\n") } }) })
    );
    await page.locator(".row.track").first().click({ position: { x: 150, y: 20 } });
    await page.waitForSelector("footer.player .now .t", { timeout: 30000 });
    await page.locator("footer.player .now").click();
    const button = page.locator('.player-host button:has-text("Créer une carte")').first();
    await button.waitFor({ timeout: 30000 });
    await page.evaluate(() => {
      window.__in = [];
      const a = Element.prototype.animate;
      Element.prototype.animate = function (k, o) {
        window.__in.push(this.className + "");
        return a.call(this, k, o);
      };
    });
    const sheet = () => page.evaluate(() => window.__in.splice(0).filter((c) => c.includes("lc-sheet")).length);
    for (const n of ["first", "second"]) {
      await button.click();
      await page.waitForSelector(".lc-sheet", { timeout: 30000 });
      await still(page);
      check((await sheet()) > 0, `lyriccard: the ${n} opening has its entrance`);
      await page.keyboard.press("Escape");
      await page.waitForSelector(".lc-sheet", { state: "detached", timeout: 30000 });
      check((await sheet()) > 0, `lyriccard: the ${n} closing has its exit`);
    }
    await ctx.close();
  },

  // -- W33, W34, W46, W50: the desktop's bar, queue, sidebar and headings -------------------
  async bar() {
    const { ctx, page, shot } = await open({ ...DESK, hash: "#/playlist/" + ids.big });
    await page.locator(".row.track").nth(1).click({ position: { x: 150, y: 20 } });
    await page.waitForSelector("footer.player .now .t", { timeout: 30000 });
    await page.mouse.move(640, 300);
    await still(page);
    const bar = await page.evaluate(() => {
      const kids = [...document.querySelectorAll("footer.player .extra button:not(.max)")]
        .filter((b) => b.offsetParent && b.querySelector("svg") && !b.innerText.trim())
        .map((b) => b.getBoundingClientRect());
      return {
        sizes: [...new Set(kids.map((r) => `${Math.round(r.width)}x${Math.round(r.height)}`))],
        gaps: [...new Set(kids.slice(1).map((r, i) => Math.round(r.x - kids[i].right)).filter((g) => g < 40))],
        val: +getComputedStyle(document.querySelector(".vol-val")).opacity,
      };
    });
    check(bar.sizes.length === 1 && bar.gaps.length === 1, "bar: one size, one step (W34)", JSON.stringify(bar));
    check(bar.val === 0, "bar: the level's figure waits for the pointer (W34)", `${bar.val}`);
    if (await page.locator(".vol-wrap").isVisible()) await page.locator(".vol-wrap").hover();
    await still(page);
    check((await page.evaluate(() => +getComputedStyle(document.querySelector(".vol-val")).opacity)) === 1, "bar: and shows under it");
    await page.locator('footer.player button[aria-label="File d\'attente"]').click();
    await page.waitForSelector(".qhead");
    await still(page);
    await shot("bar");
    const q = await page.evaluate(() => {
      const r = (s) => document.querySelector(s).getBoundingClientRect();
      const a = r(".qhead .qsave");
      const b = r(".qhead .qclear");
      return { w: a.width, dy: Math.abs(a.y + a.height / 2 - b.y - b.height / 2), bg: getComputedStyle(document.querySelector(".qhead .qsave")).backgroundColor };
    });
    check(q.w <= 44 && q.dy < 1 && /rgba\(0, 0, 0, 0\)/.test(q.bg), "bar: « Enregistrer en playlist » is a quiet icon by the bin (W33)", JSON.stringify(q));
    const names = await page.evaluate(() => Math.max(...[...document.querySelectorAll(".sidebar .pl-row .pl-name")].map((n) => n.getBoundingClientRect().width)));
    check(names >= 145, "bar: a playlist's name has the sidebar's width (W46)", `${names} px`);
    const x = await page.evaluate(() => {
      const at = (n) => {
        const w = document.createTreeWalker(n, NodeFilter.SHOW_TEXT);
        const r = document.createRange();
        let t = w.nextNode();
        while (t && !t.data.trim()) t = w.nextNode();
        r.selectNodeContents(t);
        return r.getBoundingClientRect().x;
      };
      return [at(document.querySelector(".heads .h-title")), at(document.querySelector("main .row.track .t"))];
    });
    check(Math.abs(x[0] - x[1]) < 2, "bar: « Titre » heads the titles, not the sleeves (W50)", x.join(" / "));
    await ctx.close();
  },

  // -- W35: what a finger aims at is 44 px, whatever is drawn --------------------------------
  async targets() {
    const zone = (page, sel) =>
      page.evaluate((s) => {
        const n = [...document.querySelectorAll(s)].find((e) => e.offsetParent);
        if (!n) return null;
        n.scrollIntoView({ block: "center" });
        const r = n.getBoundingClientRect();
        const [cx, cy] = [r.x + r.width / 2, r.y + r.height / 2];
        const hit = (x, y) => {
          const e = document.elementFromPoint(x, y);
          return !!e && (e === n || n.contains(e));
        };
        const reach = (dx, dy) => {
          let k = 0;
          while (k < 60 && hit(cx + dx * k, cy + dy * k)) k++;
          return k;
        };
        return { w: reach(1, 0) + reach(-1, 0) - 1, h: reach(0, 1) + reach(0, -1) - 1 };
      }, sel);
    const { ctx, page, shot } = await open({ ...PHONE });
    const want = async (label, sel) => {
      const z = await zone(page, sel);
      check(z && z.w >= 43 && z.h >= 43, `targets: ${label}`, JSON.stringify(z));
    };
    await want("« Tout afficher »", ".home .see-all");
    await page.evaluate((h) => (location.hash = h), "#/playlist/" + ids.big);
    await page.locator(".row.track").first().click({ position: { x: 150, y: 20 } });
    await page.waitForSelector("footer.player .now .t", { timeout: 30000 });
    await still(page);
    await want("« Suivant » of the card", "footer.player .next");
    const artist = await zone(page, "main .row.track .a .one");
    check(artist && artist.h >= 27, "targets: a row's artist, down to the row's edge", JSON.stringify(artist));
    await page.locator("footer.player .now").click();
    await page.locator(".m .fb.file").click();
    await page.waitForSelector(".m .qhead");
    await still(page);
    await shot("queue-phone");
    const slid = await page.evaluate(() => {
      const m = document.querySelector(".m");
      return m.scrollTop + m.scrollLeft;
    });
    check(slid === 0, "targets: the player does not slide under its queue", `${slid} px`);
    await want("the queue's bin", ".m .qclear");
    await want("the queue's save", ".m .qsave");
    await page.goto("about:blank"); // the player is over the page
    await page.goto(base + "/app/#/settings/server");
    await page.waitForSelector(".check input", { timeout: 20000 });
    await still(page);
    const c = await page.evaluate(() => {
      const i = document.querySelector(".check input").getBoundingClientRect();
      return { box: i.width, label: document.querySelector(".check").getBoundingClientRect().height };
    });
    check(c.box >= 18 && c.label >= 44, "targets: « Serveur »'s boxes", JSON.stringify(c));
    await page.evaluate((h) => (location.hash = h), "#/podcast/" + ids.podcast.show);
    await page.waitForSelector(".acts .more", { timeout: 20000 });
    await still(page);
    await want("a show's « … »", ".acts .more");
    await ctx.close();
  },

  // -- W41, W48, W49: a deletion, the theme cards, a new playlist's toast ---------------------
  async dialogs() {
    for (const theme of ["encre", "papier", "pochette"]) {
      const { ctx, page, shot } = await open({ ...PHONE, theme, hash: "#/podcast/" + ids.podcast.show });
      await page.locator(".acts .more").click();
      await page.locator('.menu [role="menuitem"]:has-text("Se désabonner")').click();
      await page.waitForSelector('[role="alertdialog"]');
      await still(page);
      await shot(`dialog-danger-${theme}`);
      const bg = await page.evaluate(() => {
        const b = [...document.querySelectorAll('[role="alertdialog"] .btn')].at(-1);
        const p = document.createElement("i");
        p.style.color = "var(--btn)";
        document.body.append(p);
        return { it: getComputedStyle(b).backgroundColor, btn: getComputedStyle(p).color };
      });
      const c = await contrast(page, '[role="alertdialog"] .btn:last-child');
      check(bg.it !== bg.btn && c >= 4.5, `dialogs ${theme}: what deletes is not the colour of « Lire » (W41)`, `${JSON.stringify(bg)} ${c}:1`);
      await ctx.close();
    }
    {
      const { ctx, page, shot } = await open({ ...DESK, hash: "#/settings/appearance" });
      await page.waitForSelector(".tcard");
      await still(page);
      await shot("appearance");
      const seen = await page.evaluate(() =>
        [...document.querySelectorAll(".tcard .mock")].map((s) => {
          const c = getComputedStyle(s.firstElementChild);
          return c.backgroundColor + " " + c.backgroundImage.slice(0, 4);
        })
      );
      const want = ["rgb(21, 21, 19) none", "rgb(251, 249, 244) none", "rgb(24, 23, 26) none"];
      check(JSON.stringify(seen) === JSON.stringify(want), "dialogs: each theme's card wears its own colours (W48)", JSON.stringify(seen));
      // A class name used twice in that file laid the little screen out as a button.
      const wide = await page.evaluate(() =>
        [...document.querySelectorAll(".tcard .mock")].map((s) => +(s.firstElementChild.offsetWidth / s.offsetWidth).toFixed(2))
      );
      check(wide.length === 3 && wide.every((w) => w > 0.8), "dialogs: and is drawn as a page, not a sliver", JSON.stringify(wide));
      await ctx.close();
    }
    {
      const { ctx, page, shot } = await open({ ...PHONE, hash: "#/playlist/" + ids.big });
      await page.locator(".row.track").first().dispatchEvent("contextmenu", { clientX: 100, clientY: 300 });
      await page.locator('.menu [role="menuitem"]:has-text("Ajouter à une playlist")').click();
      await page.locator('.sheet button:has-text("Nouvelle playlist")').click();
      await page.locator(".sheet input").last().fill("Banc coquille");
      await page.keyboard.press("Enter");
      await page.waitForSelector(".toast", { timeout: 30000 });
      await still(page);
      await shot("newplaylist");
      const y = await page.evaluate(() => document.querySelector(".toast").getBoundingClientRect().y / innerHeight);
      check(y > 0.5, "dialogs: a new playlist's toast stands at the bottom, like every other (W49)", y.toFixed(2));
      await ctx.close();
    }
  },

  // -- a finger held on a title opens its menu on an iPhone ------------------------------------
  async longpress() {
    for (const apple of [true, false]) {
      const who = apple ? "iPhone" : "Android";
      const { ctx, page, shot } = await open({
        ...PHONE,
        hash: "#/playlist/" + ids.big,
        init: apple ? () => (window.GestureEvent = class {}) : null,
      });
      await page.waitForSelector(".row.track");
      await page.evaluate(() => (document.querySelector("main").scrollTop = 900));
      await still(page);
      await page.evaluate(() => {
        window.__ctx = [];
        document.addEventListener("contextmenu", (e) => window.__ctx.push(e.isTrusted), true);
      });
      const send = (type, x, y) =>
        page.evaluate(
          ({ type, x, y }) => {
            const n = (window.__t ||= document.elementFromPoint(x, y));
            const t = new Touch({ identifier: 1, target: n, clientX: x, clientY: y });
            const none = type === "touchend";
            const e = new TouchEvent(type, { bubbles: true, cancelable: true, touches: none ? [] : [t], targetTouches: none ? [] : [t], changedTouches: [t] });
            n.dispatchEvent(e);
            if (none) {
              window.__t = null;
              // What a browser does next, unless it was told not to.
              if (!e.defaultPrevented) n.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, clientX: x, clientY: y }));
            }
            return e.defaultPrevented;
          },
          { type, x, y }
        );
      const at = await page.evaluate(() => {
        // Clear of the header and of the notice at the bottom of the page.
        const r = [...document.querySelectorAll(".row.track .t")].map((n) => n.getBoundingClientRect()).find((b) => b.y > 250);
        return { x: r.x + 20, y: r.y + r.height / 2 };
      });
      // a scroll first
      await send("touchstart", at.x, at.y);
      await send("touchmove", at.x, at.y - 30);
      await page.waitForTimeout(HOLD); // past the hold: what must NOT come has no event
      check((await page.locator(".menu").count()) === 0, `longpress ${who}: a scroll opens nothing`);
      await page.evaluate(() => (window.__t.dispatchEvent(new TouchEvent("touchcancel", { bubbles: true })), (window.__t = null)));
      await send("touchstart", at.x, at.y);
      if (apple) await page.waitForSelector('.menu [role="menuitem"]', { timeout: 30000 }).catch(() => {});
      else await page.waitForTimeout(HOLD);
      const held = await page.locator('.menu [role="menuitem"]').count();
      await send("touchend", at.x, at.y);
      await still(page);
      await shot(`longpress-${apple ? "iphone" : "android"}`);
      const after = await page.evaluate(() => ({ menu: document.querySelectorAll('.menu [role="menuitem"]').length, playing: !!document.querySelector("footer.player .now .t"), ctx: window.__ctx }));
      if (apple) {
        check(held > 3 && after.menu === held, "longpress iPhone: the title's menu opens and stays", JSON.stringify(after));
        check(!after.playing && after.ctx.length === 1, "longpress iPhone: once, and the title is not played", JSON.stringify(after));
      } else check(held === 0 && after.ctx.length === 0, "longpress Android: the app adds nothing to the browser's own", JSON.stringify(after));
      const css = await page.evaluate(() => getComputedStyle(document.querySelector(".row.track")).userSelect);
      check(css === "none", `longpress ${who}: no text is selected under it`, css);
      await ctx.close();
    }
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
