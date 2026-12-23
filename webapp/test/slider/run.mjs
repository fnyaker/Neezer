#!/usr/bin/env node
// The one slider (components/Slider.svelte) on the screen where a late value
// would be heard, Réglages › Lecture:
//
//   npm run build && node test/slider/run.mjs
//
//  - a click far away applies the value in the same event, and the thumb GLIDES
//    there: no frame draws more than a third of the rail, none goes backwards;
//  - under a drag, a slider with stops follows the hand between two of them and
//    rests on the nearest one when it is let go;
//  - the keyboard steps it, a screen reader reads it;
//  - with reduced motion the thumb is where the value is, at once;
//  - the position in the title is the same slider in the bar, the docked player and
//    the phone's: its thumb is the clock's, a drag shows its place in the times and
//    seeks ONCE, on release, and a gesture taken back seeks nothing.
//
// SHOTS=<dir> keeps a picture of the card on a desktop and on a phone.
import { mkdirSync } from "node:fs";
import { loadPlaywright, startServer, login, checker, deezerHost, silence } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { check, state } = checker();
const { base, ids, stop } = await startServer();
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const SHOTS = process.env.SHOTS || "";

const slider = (page, name) => page.locator("[data-slider]", { has: page.getByRole("slider", { name, exact: true }) });
const stored = (page, key) => page.evaluate((k) => JSON.parse(localStorage.getItem(k) || "null"), key);

/** Every drawn position of the thumb (0..1), one per frame, until `stop()`. */
async function record(loc) {
  await loc.evaluate((el) => {
    const rail = el;
    const thumb = el.querySelector(".thumb");
    const seen = (window.__seen = []);
    window.__rec = true;
    const look = () => {
      const r = rail.getBoundingClientRect();
      const t = thumb.getBoundingClientRect();
      const wide = r.width > r.height;
      // The thumb's centre travels between half a thumb from each end.
      seen.push(wide ? (t.x - r.x) / (r.width - t.width) : (r.bottom - t.y - t.height) / (r.height - t.height));
      if (window.__rec) requestAnimationFrame(look);
    };
    look();
  });
  return () =>
    loc.evaluate(() => {
      window.__rec = false;
      return window.__seen;
    });
}
/** The thumb stopped: twenty frames at one place (frames, not a clock). */
const rest = (loc) =>
  loc.evaluate(
    (el) =>
      new Promise((ok) => {
        const thumb = el.querySelector(".thumb");
        let same = 0;
        let last = null;
        const look = () => {
          const t = thumb.getBoundingClientRect();
          const at = `${t.x} ${t.y}`;
          same = at === last ? same + 1 : 0;
          last = at;
          if (same >= 20) ok();
          else requestAnimationFrame(look);
        };
        look();
      })
  );
const point = async (loc, f, reach = true) => {
  if (reach) await loc.evaluate((el) => el.scrollIntoView({ block: "center" }));
  const b = await loc.boundingBox();
  return b.width > b.height
    ? { x: b.x + 10 + f * (b.width - 20), y: b.y + b.height / 2 }
    : { x: b.x + b.width / 2, y: b.y + b.height - 10 - f * (b.height - 20) };
};

async function open({ viewport, reduced = false, touch = false }) {
  const ctx = await browser.newContext({ viewport, hasTouch: touch, reducedMotion: reduced ? "reduce" : "no-preference" });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.addInitScript(() => {
    localStorage.setItem("audio.output", JSON.stringify("graph"));
    localStorage.setItem("fx.eq.enabled", JSON.stringify(true));
    localStorage.setItem("fx.eq.bands", JSON.stringify([0, 0, 0, 0, 0, 0, 0, 0, 0, 0]));
    localStorage.setItem("fx.bass", JSON.stringify(0));
  });
  const page = await ctx.newPage();
  page.on("pageerror", (e) => check(false, "no page error", e.message));
  await login(page, base);
  await page.goto(base + "/app/#/settings/playback");
  await page.reload();
  await page.locator(".eq-card").waitFor({ timeout: 30000 });
  return { ctx, page };
}

{
  const { ctx, page } = await open({ viewport: { width: 1280, height: 900 } });
  const bass = slider(page, "Amplification des basses");
  const far = await point(bass, 0.9);
  await rest(bass);
  const end = await record(bass);
  await page.mouse.move(far.x, far.y);
  await page.mouse.down();
  const now = await stored(page, "fx.bass");
  await page.mouse.up();
  await rest(bass);
  const path = await end();
  const steps = path.slice(1).map((x, i) => x - path[i]);
  const worst = Math.max(...steps);
  check(Math.abs(now - 0.9) <= 0.01, "a press applies its value before any glide", String(now));
  check(Math.abs(path.at(-1) - 0.9) <= 0.01, "and the thumb ends on it", path.at(-1).toFixed(3));
  const between = path.filter((x) => x > 0.02 && x < 0.88).length;
  check(between >= 3, "going through what is between", `${between} frames`);
  check(worst < 0.34, "no frame teleports it", `${(100 * worst).toFixed(1)} % of the rail at worst`);
  check(Math.min(...steps) > -0.002, "and it never goes backwards");

  const fade = page.locator(".toggle", { hasText: "Normalisation du volume" });
  if ((await fade.getAttribute("aria-checked")) !== "true") await fade.click();
  const dur = slider(page, "Niveau de la normalisation");
  // Five notches. The hand holds between « Assez basse » (0.25) and « Normale » (0.5).
  const from = await point(dur, 0.75);
  const to = await point(dur, 0.32);
  await page.mouse.move(from.x, from.y);
  await page.mouse.down();
  await page.mouse.move((from.x + to.x) / 2, to.y);
  await page.mouse.move(to.x, to.y);
  await rest(dur);
  const where = () =>
    dur.evaluate((el) => {
      const r = el.getBoundingClientRect();
      const t = el.querySelector(".thumb").getBoundingClientRect();
      return (t.x - r.x) / (r.width - t.width);
    });
  const held = await where();
  await page.mouse.up();
  await rest(dur);
  const left = await where();
  check(Math.abs(held - 0.32) < 0.004, "under a drag the thumb is under the hand, between two stops", held.toFixed(4));
  check(Math.abs(left - 0.25) < 0.003, "let go, it rests on the nearest stop", left.toFixed(4));

  const role = page.getByRole("slider", { name: "Niveau de la normalisation", exact: true });
  await role.focus();
  await page.keyboard.press("ArrowRight");
  await rest(dur);
  check((await role.inputValue()) === "2", "an arrow goes to the next stop", await role.inputValue());
  check((await role.getAttribute("aria-valuetext")) === "Normale", "and a screen reader reads it");
  await page.keyboard.press("Home");
  await page.keyboard.press("End");
  check((await role.inputValue()) === "4", "Début and Fin reach the ends");

  const band = slider(page, "1k Hz");
  const p = await point(band, 1);
  await page.mouse.click(p.x, p.y);
  await rest(band);
  check((await stored(page, "fx.eq.bands"))[5] === 16, "an equaliser column takes its value too");
  if (SHOTS) {
    mkdirSync(SHOTS, { recursive: true });
    await page.screenshot({ path: `${SHOTS}/slider-desktop.png` });
  }
  await ctx.close();
}

{
  const { ctx, page } = await open({ viewport: { width: 390, height: 844 }, touch: true });
  const bass = slider(page, "Amplification des basses");
  const at = await point(bass, 0.4);
  await page.touchscreen.tap(at.x, at.y);
  await rest(bass);
  check(Math.abs((await stored(page, "fx.bass")) - 0.4) <= 0.01, "a tap on a phone sets it");
  if (SHOTS) {
    await page.screenshot({ path: `${SHOTS}/slider-phone.png` });
    await page.locator(".eq-card .eq").evaluate((el) => el.scrollIntoView({ block: "center" }));
    await page.screenshot({ path: `${SHOTS}/slider-phone-eq.png` });
  }
  await ctx.close();
}

{
  const { ctx, page } = await open({ viewport: { width: 1280, height: 900 }, reduced: true });
  const bass = slider(page, "Amplification des basses");
  const far = await point(bass, 0.9);
  await rest(bass);
  const end = await record(bass);
  await page.mouse.click(far.x, far.y);
  await rest(bass);
  const path = await end();
  const between = path.filter((x) => x > 0.02 && x < 0.88).length;
  check(between === 0, "with reduced motion nothing travels", `${between} frames in between`);
  await ctx.close();
}

// -- the position in the title --------------------------------------------------
const WAV = silence(200);
for (const [name, viewport, root, label] of [
  ["bar", { width: 1280, height: 900 }, "footer.player", "Position dans le titre"],
  ["docked", { width: 2200, height: 1000 }, ".d.docked", "Position dans le titre"],
  ["phone", { width: 390, height: 844 }, ".m", "Progression"],
]) {
  const touch = name === "phone";
  const ctx = await browser.newContext({ viewport, hasTouch: touch, isMobile: touch });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(/\/api\/stream\//, (r) =>
    r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  await ctx.addInitScript(() => {
    // Every seek the engine makes, whichever element it makes it on.
    window.__seeks = [];
    const own = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, "currentTime");
    Object.defineProperty(HTMLMediaElement.prototype, "currentTime", {
      ...own,
      set(v) {
        window.__seeks.push(v);
        own.set.call(this, v);
      },
    });
  });
  const page = await ctx.newPage();
  page.on("pageerror", (e) => check(false, "no page error", e.message));
  await login(page, base);
  await page.reload();
  await page.goto(base + "/app/#/playlist/" + ids.big);
  const row = page.locator(".row.track").nth(1);
  await row.waitFor({ timeout: 60000 });
  await row.click({ position: { x: 120, y: 20 } });
  // Beside the page the docked player replaces the bar.
  if (touch) {
    await page.waitForSelector("footer.player .now .t", { timeout: 30000 });
    await page.locator("footer.player").click({ position: { x: 4, y: 4 } });
  }
  const bar = page.locator(`${root} [data-slider]`, { has: page.getByRole("slider", { name: label, exact: true }) }).first();
  await bar.waitFor({ timeout: 30000 });
  const input = bar.locator("input");
  const clock = () => page.locator(`${root} .seek .time`).first().textContent().then((t) => t.trim());
  const secs = (t) => t.split(":").reduce((a, b) => a * 60 + +b, 0);
  await page.waitForFunction((el) => +el.max > 60 && +el.value > 1, await input.elementHandle(), { timeout: 30000 });

  // The thumb is the clock's: both read in one go, whatever the second.
  const drift = await bar.evaluate(async (el) => {
    let worst = 0;
    for (let i = 0; i < 90; i++) {
      await new Promise(requestAnimationFrame);
      const b = el.getBoundingClientRect();
      const t = el.querySelector(".thumb").getBoundingClientRect();
      const i0 = el.querySelector("input");
      worst = Math.max(worst, Math.abs((t.x - b.x) / (b.width - t.width) - +i0.value / +i0.max) * +i0.max);
    }
    return worst;
  });
  check(drift <= 1, `${name}: the thumb is where the clock is`, `${drift.toFixed(2)} s off at worst`);

  const max = +(await input.getAttribute("max"));
  const from = await point(bar, 0.2, false);
  const to = await point(bar, 0.6, false);
  await page.evaluate(() => (window.__seeks.length = 0));
  // One hand for the mouse and the finger: the touch goes through CDP.
  const cdp = touch ? await ctx.newCDPSession(page) : null;
  const finger = (type, p) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: p ? [p] : [] });
  const press = (p) => (touch ? finger("touchStart", p) : page.mouse.move(p.x, p.y).then(() => page.mouse.down()));
  const drag = (p) => (touch ? finger("touchMove", p) : page.mouse.move(p.x, p.y));
  const drop = () => (touch ? finger("touchEnd") : page.mouse.up());
  await press(from);
  for (let i = 1; i <= 10; i++) await drag({ x: from.x + ((to.x - from.x) * i) / 10, y: from.y });
  await page.waitForFunction(
    ([sel, want]) => {
      const t = document.querySelector(sel).textContent.trim().split(":").reduce((a, b) => a * 60 + +b, 0);
      return Math.abs(t - want) <= 1;
    },
    [`${root} .seek .time`, 0.6 * max],
    { timeout: 3000 }
  ).catch(() => {});
  const shown = secs(await clock());
  const during = await page.evaluate(() => window.__seeks.length);
  check(Math.abs(shown - 0.6 * max) <= 1, `${name}: the time shows where the hand is`, `${shown} s of ${max}`);
  check(during === 0, `${name}: ten moves of the hand seek nothing`, `${during}`);
  if (SHOTS) await page.screenshot({ path: `${SHOTS}/seek-${name}.png` });
  await drop();
  await page.waitForFunction(() => window.__seeks.length > 0, null, { timeout: 5000 }).catch(() => {});
  await rest(bar);
  const seeks = await page.evaluate(() => window.__seeks.slice());
  check(seeks.length === 1 && Math.abs(seeks[0] - 0.6 * max) <= 1, `${name}: let go, it seeks once`, JSON.stringify(seeks));

  if (touch) {
    // The page's own swipe must not take the finger, and a gesture taken back is none.
    check(await page.locator(".m").isVisible(), "phone: the player stays open under the drag");
    await page.evaluate(() => (window.__seeks.length = 0));
    await press(to);
    await drag({ x: from.x, y: from.y });
    await finger("touchCancel");
    await rest(bar);
    const back = secs(await clock());
    check((await page.evaluate(() => window.__seeks.length)) === 0 && Math.abs(back - 0.6 * max) < 10, "phone: a gesture taken back seeks nothing", `${back} s`);
  } else {
    await input.focus();
    await page.evaluate(() => (window.__seeks.length = 0));
    const was = +(await input.inputValue());
    await page.keyboard.press("PageUp");
    await rest(bar);
    const now = +(await input.inputValue());
    check(Math.abs(now - was - max / 10) <= 2, `${name}: a page is a tenth of the title`, `${was} → ${now}`);
  }
  await ctx.close();
}

await browser.close();
stop();
if (state.failed) {
  console.log(`\n${state.failed} check(s) failed`);
  process.exit(1);
}
console.log("\nall slider checks passed");
