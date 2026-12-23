#!/usr/bin/env node
// The phone's collapsed player card, driven by a real touch stream over the
// built app (390 × 844, touch). lib/minigesture.js holds the table; this holds
// the card as a person uses it:
//
//   npm run build && node test/mini/run.mjs
//   DIST=/path/to/dist SHOTS=/tmp/mini node test/mini/run.mjs
//
//   1. a tap on the ARTIST'S NAME opens the full-screen player (never an artist page);
//   2. a swipe up opens it;
//   3. a swipe left is « Suivant », a swipe right the title BEFORE (past 3 s too,
//      where « Précédent » would restart), and neither opens
//      the player; the sleeve and the names follow the finger while it is down
//      and come back to rest;
//   4. the swipe sends exactly what the « Suivant » button sends (request paths);
//   5. play/pause still toggles, and a tap on it never opens the player.
//
// Counts and geometry, never wall-clock durations.
// Playwright through the harness: CI installs it globally (`npm root -g`), the
// app does not depend on it — a bare `import("playwright")` from here found
// nothing on the runner (run 50860705963).
import { loadPlaywright, startServer, login, checker } from "../harness.mjs";
import { mkdirSync } from "node:fs";

const { chromium } = await loadPlaywright();
const shots = process.env.SHOTS || "";
if (shots) mkdirSync(shots, { recursive: true });

// Every title answers real (silent) audio: a title that cannot play would move
// the queue on its own and blur what a gesture did.
const { base, ids, stop } = await startServer(["--audio-all", "--audio-all-seconds", "60"]);
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM || undefined,
  args: ["--no-sandbox", "--autoplay-policy=no-user-gesture-required"],
});
const { check, state } = checker();

/** A fresh phone (its own context: no cache, no prefetch carried over), signed
 *  in, playing the big playlist from its first title. */
async function openPhone() {
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    isMobile: true,
    hasTouch: true,
  });
  await ctx.route(
    (u) => u.hostname === "api.deezer.com" || u.hostname.endsWith(".dzcdn.net"),
    (r) => r.abort()
  );
  const page = await ctx.newPage();
  await login(page, base);
  await page.goto(base + "/app/");
  await page.waitForSelector("nav.mobilenav", { timeout: 30000 });
  await page.waitForSelector("footer.player", { state: "attached", timeout: 30000 });
  await page.goto(base + "/app/#/playlist/" + ids.big);
  await page.locator('button.play[aria-label="Lire"]').first().click({ force: true });
  await page.waitForFunction(
    () => document.querySelector("footer.player button.pp")?.getAttribute("aria-label") === "Pause",
    null,
    { timeout: 30000 }
  );
  await page.waitForTimeout(2500);

  const cdp = await ctx.newCDPSession(page);
  // The finger's own clock, strictly monotonic: Chromium drops a touch stamped
  // before the previous one (and Playwright's own `tap()` would be).
  let clock = 0;
  const point = (x, y) => ({ x, y, id: 1, radiusX: 6, radiusY: 6, force: 1 });
  const touch = (type, pts, ts) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: pts, timestamp: ts });
  const finger = { x: 0, y: 0 };
  const ptr = {
    async down(x, y) {
      Object.assign(finger, { x, y });
      clock = Math.max(Date.now() / 1000, clock + 0.05);
      await touch("touchStart", [point(x, y)], clock);
    },
    async move(x, y, steps = 1, ms = 16) {
      const from = { ...finger };
      for (let k = 1; k <= steps; k++) {
        clock += ms / 1000;
        Object.assign(finger, { x: from.x + ((x - from.x) * k) / steps, y: from.y + ((y - from.y) * k) / steps });
        await touch("touchMove", [point(finger.x, finger.y)], clock);
        await page.waitForTimeout(16);
      }
    },
    async up() {
      clock += 16 / 1000;
      await touch("touchEnd", [], clock);
    },
    async tap(x, y) {
      await this.down(x, y);
      await this.up();
    },
    async swipe(x, y, dx, dy, steps = 6) {
      await this.down(x, y);
      await this.move(x + dx, y + dy, steps, 16);
      await this.up();
    },
  };

  // Requests, by path with the ids folded: a skip by the button and by the swipe
  // must ask for the same KINDS of thing.
  const log = [];
  page.on("request", (r) => {
    const u = new URL(r.url());
    if (u.origin === new URL(base).origin) log.push(u.pathname.replace(/\/[0-9a-f-]{6,}(?=\/|$)/gi, "/:id").replace(/\d+/g, "N"));
  });
  // Until nothing has been asked for 1.5 s: on a loaded machine the page is
  // still starting when the skip comes, and a fixed wait then cut the skip's own
  // requests off and counted the start's (« swipe 7, button 6 »).
  async function quiet() {
    const deadline = Date.now() + 60000;
    for (let seen = -1; seen !== log.length && Date.now() < deadline; ) {
      seen = log.length;
      await page.waitForTimeout(1500);
    }
  }
  async function requestsDuring(fn) {
    await quiet();
    const from = log.length;
    await fn();
    await quiet();
    return log.slice(from).sort();
  }
  const centerOf = (sel) =>
    page.evaluate((sel) => {
      const r = document.querySelector(sel)?.getBoundingClientRect();
      return r ? { x: r.x + r.width / 2, y: r.y + r.height / 2, left: r.x, w: r.width } : null;
    }, sel);
  const title = () => page.evaluate(() => document.querySelector("footer.player .t")?.textContent || "");
  return { ctx, page, ptr, requestsDuring, centerOf, title };
}

const { page, ptr, centerOf, title } = await openPhone();
const fullOpen = async () => (await page.locator(".m").count()) > 0;
const slideX = () =>
  page.evaluate(() => {
    const el = document.querySelector("footer.player .follow");
    return el ? new DOMMatrixReadOnly(getComputedStyle(el).transform).m41 : null;
  });
async function closeFull() {
  if (!(await fullOpen())) return;
  await page.keyboard.press("Escape");
  await page.locator(".m").waitFor({ state: "detached", timeout: 30000 }).catch(() => {});
  // The key restored focus to the card's button; a finger would not have.
  await page.evaluate(() => document.activeElement?.blur?.());
  await page.waitForTimeout(300);
}
const shot = async (name) => shots && page.screenshot({ path: `${shots}/${name}.png` });

await shot("01-card-rest");

// -- 1. a tap on the artist's name ----------------------------------------------
{
  const a = await centerOf("footer.player .a");
  const hash0 = await page.evaluate(() => location.hash);
  await ptr.tap(a.left + 6, a.y);
  await page.locator(".m").waitFor({ state: "visible", timeout: 30000 }).catch(() => {});
  const opened = await fullOpen();
  const hash1 = await page.evaluate(() => location.hash);
  check(opened, "a tap on the artist's name opens the full-screen player");
  check(!/artist/.test(hash1), "…and never the artist page", `${hash0} -> ${hash1}`);
  await page.waitForTimeout(500);
  await shot("02-name-tap-opens-full-player");
  await closeFull();
}

// -- 2. a swipe up ----------------------------------------------------------------
{
  const c = await centerOf("footer.player .info");
  await ptr.down(c.x, c.y);
  await ptr.move(c.x, c.y - 40, 4, 16);
  await ptr.up();
  await page.locator(".m").waitFor({ state: "visible", timeout: 30000 }).catch(() => {});
  check(await fullOpen(), "a 40 px swipe up opens the full-screen player");
  await closeFull();
}

// -- 3. left = next, right = previous -------------------------------------------
{
  const t0 = await title();
  const c = await centerOf("footer.player .info");
  await ptr.down(c.x, c.y);
  await ptr.move(c.x - 50, c.y, 5, 16);
  // Chromium hands continuous moves over on the next frame: two frames, then read.
  await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
  const held = await slideX();
  check(Math.abs(held - -(50 - 10)) <= 2, "the sleeve and the names follow the finger 1:1 past the slop", `x = ${held?.toFixed(1)} for 50 px of finger`);
  await ptr.move(c.x - 90, c.y, 3, 16);
  await shot("03-swipe-left-held");
  await ptr.up();
  await page.waitForTimeout(500);
  const t1 = await title();
  check(t1 && t1 !== t0, "a swipe left plays the next title", `${t0} -> ${t1}`);
  check(!(await fullOpen()), "…and does not open the player");
  check(Math.abs(await slideX()) < 0.5, "…and the content is back at rest", `x = ${(await slideX())?.toFixed(2)}`);
  await shot("04-after-swipe-left");

  // PAST 3 s, where the « Précédent » button restarts the title: the swipe
  // still goes back one, as the cover strip does (MobileNowPlaying#onSettled).
  await page.waitForTimeout(3600);
  const c2 = await centerOf("footer.player .info");
  await ptr.down(c2.x, c2.y);
  await ptr.move(c2.x + 90, c2.y, 6, 16);
  await ptr.up();
  await page.waitForTimeout(500);
  const t2 = await title();
  check(t2 === t0, "a swipe right past 3 s goes back to the title before", `${t1} -> ${t2}`);
  check(!(await fullOpen()), "…and does not open the player");

  const t3 = await title();
  const b3 = await centerOf("footer.player button.next");
  await ptr.tap(b3.x, b3.y);
  await page.waitForTimeout(400);
  check((await title()) !== t3, "« Suivant » still skips");

  // A slow, short sideways drag changes nothing.
  const t4 = await title();
  const c3 = await centerOf("footer.player .info");
  await ptr.down(c3.x, c3.y);
  await ptr.move(c3.x - 40, c3.y, 10, 60);
  await ptr.up();
  await page.waitForTimeout(500);
  check((await title()) === t4 && !(await fullOpen()), "a slow 40 px drag changes nothing and opens nothing");
}

// -- 5. play/pause --------------------------------------------------------------
{
  const label = () => page.locator("footer.player button.pp").getAttribute("aria-label");
  const l0 = await label();
  const pp = await centerOf("footer.player button.pp");
  await ptr.tap(pp.x, pp.y);
  await page.waitForTimeout(300);
  const l1 = await label();
  check(l0 !== l1, "play/pause toggles", `${l0} -> ${l1}`);
  check(!(await fullOpen()), "…and does not open the player");
  await ptr.tap(pp.x, pp.y);
  await page.waitForTimeout(300);
  check((await label()) === l0, "…and toggles back");
}

await shot("05-end");

// -- 4. the swipe sends what « Suivant » sends ----------------------------------
// Two fresh phones from the same start (no cache, no prefetch carried over):
// one skips with the button, the other with a swipe. The sleeves are left out
// (the page's own, asked for by what is on screen), and so
// is what an idle page warms (its playlists, its downloads).
{
  const kinds = (list) => list.filter((p) => /^\/api\/(stream|listen|audio|analyses|gains|lyrics)\b/.test(p));
  const a = await openPhone();
  const btn = await a.requestsDuring(async () => {
    const b = await a.centerOf("footer.player button.next");
    await a.ptr.tap(b.x, b.y);
  });
  const ta = await a.title();
  await a.ctx.close();
  const b = await openPhone();
  const swp = await b.requestsDuring(async () => {
    const c = await b.centerOf("footer.player .info");
    await b.ptr.swipe(c.x, c.y, -90, 0);
  });
  const tb = await b.title();
  await b.ctx.close();
  console.log(`requests: button ${btn.length} [${btn.join(", ")}]`);
  console.log(`requests: swipe  ${swp.length} [${swp.join(", ")}]`);
  check(ta === tb, "the swipe lands on the title the button lands on", `${ta} / ${tb}`);
  check(
    kinds(swp).join() === kinds(btn).join(),
    "a swipe sends what « Suivant » sends",
    `player requests: swipe ${kinds(swp).length}, button ${kinds(btn).length}`
  );
}

await browser.close();
stop();
console.log(`\n${state.checked - state.failed}/${state.checked} checks passed`);
process.exit(state.failed ? 1 : 0);
