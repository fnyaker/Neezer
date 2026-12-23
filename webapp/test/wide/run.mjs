#!/usr/bin/env node
// Big screens: the player docked beside the page, rows whose actions stay by
// their title, and Nouveautés as a grid shown at once.
//
//   npm run build && node test/wide/run.mjs        (DIST=… for another build)
//
// Every number is a position, a size or a count, never a time.
import { loadPlaywright, startServer, login, checker, silence, deezerHost, pathOn } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer([
  "--tracks", "1200", "--playlists", "12", "--favorites", "300", "--big-playlist", "400", "--podcasts", "--releases", "90",
]);
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const { check, state } = checker();
const WAV = silence(300);

async function step(name, fn) {
  try {
    await fn();
  } catch (e) {
    check(false, `${name}: ${String(e.message).split("\n")[0]}`);
  }
}

async function open(size, { phone = false } = {}) {
  const ctx = await browser.newContext({ viewport: { width: size[0], height: size[1] }, isMobile: phone, hasTouch: phone });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(pathOn("/api/stream/"), (r) =>
    r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  // Every media element that ever plays, and every time one stops.
  await ctx.addInitScript(() => {
    window.__media = new Set();
    window.__stops = 0;
    const play = HTMLMediaElement.prototype.play;
    HTMLMediaElement.prototype.play = function () {
      if (!window.__media.has(this)) {
        window.__media.add(this);
        for (const e of ["pause", "emptied"]) this.addEventListener(e, () => window.__stops++);
      }
      return play.call(this);
    };
  });
  const page = await ctx.newPage();
  await login(page, base);
  await page.reload();
  const go = async (hash, ready) => {
    await page.goto(`${base}/app/#${hash}`);
    await page.locator(ready).first().waitFor({ timeout: 30000 });
    await still(page, ready);
  };
  return { ctx, page, go };
}

/** Wait until `sel` has kept its box for three frames: the page has settled. */
const still = (page, sel) =>
  page.waitForFunction(
    (s) => {
      const r = document.querySelector(s)?.getBoundingClientRect();
      const at = r && `${s}|${r.x}|${r.y}|${r.width}`;
      const kept = (window.__still ||= { at: "", n: 0 });
      kept.n = at && at === kept.at ? kept.n + 1 : 0;
      kept.at = at;
      return kept.n >= 3;
    },
    sel,
    { timeout: 30000 }
  );

async function play(page, go) {
  await go("/library/favorites", "main .row.track");
  await page.locator("main .row.track .t").nth(1).click();
  await page.waitForFunction(() => [...window.__media].some((m) => !m.paused && m.currentTime > 0), null, { timeout: 30000 });
}

/** How far a person travels in a row: the title's start to its last action. */
const travel = (page) =>
  page.evaluate(() => {
    const far = [...document.querySelectorAll("main .row.track")]
      .filter((r) => r.getClientRects().length)
      .map((r) => {
        const ends = [...r.querySelectorAll(".acts button, .acts a")].map((b) => b.getBoundingClientRect()).filter((b) => b.width);
        return Math.max(...ends.map((b) => b.right)) - r.querySelector(".t").getBoundingClientRect().left;
      });
    return { rows: far.length, px: Math.round(Math.max(...far)) };
  });

const shell = (page) =>
  page.evaluate(() => {
    const host = document.querySelectorAll(".player-host");
    const box = host[0]?.getBoundingClientRect();
    const main = document.querySelector("main").getBoundingClientRect();
    return {
      hosts: host.length,
      bars: document.querySelectorAll("footer.player").length,
      columns: document.querySelectorAll(".np").length,
      dock: box ? Math.round(box.width) : 0,
      page: Math.round(main.width),
      apart: box ? Math.round(box.left - main.right) : 0,
      over: document.documentElement.scrollWidth - innerWidth,
    };
  });

// The widths people have, zoom included: 3440 at 125 % is 2752, at 150 % 2293.
const SCREENS = [
  [[1280, 720], 0], [[1440, 900], 0], [[1536, 864], 0],
  [[1920, 1080], 460], [[2560, 1080], 1280], [[2293, 960], 1147], [[2752, 1152], 1376], [[3440, 1440], 1720], [[3840, 2160], 1920],
];
const LISTS = [["library", "/library/favorites"], ["playlist", `/playlist/${ids.big}`], ["album", `/album/${ids.album}`]];

console.log("\n-- the docked player, and what a row costs the hand");
for (const [size, dock] of SCREENS)
  await step(size.join("x"), async () => {
    const at = size.join("x");
    const { ctx, page, go } = await open(size);
    await play(page, go);
    if (dock) await still(page, ".player-host").catch(() => {}); // the checks below say it is missing
    const s = await shell(page);
    check(Math.abs(s.dock - dock) <= 1, `${at}: the player takes ${dock} px (${s.dock})`);
    if (dock) {
      check(s.hosts === 1 && s.bars === 0 && s.columns === 0, `${at}: one player, no bar and no column repeating it (${JSON.stringify(s)})`);
      check(s.page >= 900 && Math.abs(s.apart) <= 1, `${at}: the page keeps ${s.page} px and touches the player (${s.apart})`);
    } else check(s.bars === 1 && s.hosts === 0, `${at}: the laptop's layout is untouched (${JSON.stringify(s)})`);
    check(s.over <= 0, `${at}: nothing scrolls sideways (${s.over})`);
    const lists = async (how) => {
      for (const [name, hash] of LISTS) {
        await go(hash, "main .row.track");
        const m = await travel(page);
        if (dock) check(m.rows && m.px <= 660, `${at}${how} ${name}: title to last action in ${m.px} px`);
        else check(m.rows && m.px <= size[0] - 232, `${at}${how} ${name}: ${m.px} px`);
      }
    };
    await lists("");
    if (dock) {
      await page.getByRole("button", { name: "Replier le lecteur" }).click();
      await page.locator(".player-host").waitFor({ state: "detached" });
      await lists(", folded,");
    }
    await ctx.close();
  });

console.log("\n-- resizing, folding and full screen while it plays");
await step("continuity", async () => {
  const { ctx, page, go } = await open([1440, 900]);
  await play(page, go);
  await page.locator("main").evaluate((m) => (m.__same = true));
  const before = await page.evaluate(() => ({
    media: window.__media.size, stops: window.__stops, src: [...window.__media].find((m) => !m.paused).src, hash: location.hash,
  }));
  const plays = async (label) => {
    const m = await page.evaluate(() => {
      const on = [...window.__media].filter((e) => !e.paused);
      return { media: window.__media.size, stops: window.__stops, src: on[0]?.src, on: on.length, hash: location.hash, same: !!document.querySelector("main").__same };
    });
    check(
      m.on === 1 && m.media === before.media && m.stops === before.stops && m.src === before.src && m.hash === before.hash && m.same,
      `${label}: same sound, never stopped, same page (${JSON.stringify(m)})`
    );
  };
  const widthIs = (w) => page.waitForFunction((v) => Math.abs((document.querySelector(".player-host")?.getBoundingClientRect().width || 0) - v) < 2, w, { timeout: 30000 });

  await page.setViewportSize({ width: 3440, height: 1440 });
  await widthIs(1720);
  await plays("1440 to 3440");
  await page.locator(".player-host .d").evaluate((d) => (d.__same = true));
  await page.setViewportSize({ width: 1920, height: 1080 });
  await widthIs(460);
  await plays("3440 to 1920");
  await page.setViewportSize({ width: 3440, height: 1440 });
  await widthIs(1720);
  await still(page, ".player-host");
  await page.locator(".player-host").getByRole("button", { name: "Plein écran" }).click();
  await widthIs(3440);
  await plays("full screen");
  await page.keyboard.press("Escape");
  await widthIs(1720);
  await plays("back beside the page");
  check(await page.locator(".player-host .d").evaluate((d) => !!d.__same), "it was the same player all along");

  await still(page, ".player-host");
  const edge = page.getByRole("separator", { name: "Largeur du lecteur" });
  const box = await edge.boundingBox();
  await page.mouse.move(box.x + 6, 300);
  await page.mouse.down();
  await page.mouse.move(box.x - 300, 300, { steps: 6 });
  await page.mouse.up();
  await widthIs(2202);
  await plays("dragged wider");
  await edge.focus();
  await page.keyboard.press("Home");
  await widthIs(460);
  await page.keyboard.press("End");
  await widthIs(2202);
  await plays("keyboard");

  await page.getByRole("button", { name: "Replier le lecteur" }).click();
  await page.locator(".player-host").waitFor({ state: "detached" });
  await page.locator("footer.player").waitFor();
  await plays("folded");
  await page.setViewportSize({ width: 1440, height: 900 });
  await plays("folded, 3440 to 1440");
  await page.setViewportSize({ width: 3440, height: 1440 });
  await page.reload();
  await page.getByRole("button", { name: "Déplier le lecteur" }).waitFor();
  check((await page.locator(".player-host").count()) === 0, "folded is kept after a reload");
  await page.getByRole("button", { name: "Déplier le lecteur" }).click();
  await widthIs(2202);
  check(true, "unfolded, it takes back the width that was chosen");
  await ctx.close();
});

await step("queue in the dock", async () => {
  const { ctx, page, go } = await open([1920, 1080]);
  await play(page, go);
  await still(page, ".player-host");
  const grip = page.locator(".player-host .qitem .grip, .player-host .qitem [aria-label^='Déplacer']").nth(1);
  const b = await grip.boundingBox();
  await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2);
  await page.mouse.down();
  const y = b.y + 70;
  await page.mouse.move(b.x, y, { steps: 5 });
  await page.waitForFunction((v) => {
    const g = document.querySelector(".ghost")?.getBoundingClientRect();
    return g && Math.abs(g.top + g.height / 2 - v) < 3;
  }, y, { timeout: 5000 }).catch(() => {});
  const g = await page.locator(".ghost").boundingBox();
  const list = await page.locator(".player-host .ql").boundingBox();
  check(Math.abs(g.y + g.height / 2 - y) < 3 && Math.abs(g.x - list.x) < 3, `a carried row is under the pointer (${Math.round(g.x)},${Math.round(g.y + g.height / 2)} for ${Math.round(list.x)},${Math.round(y)})`);
  await page.keyboard.press("Escape");
  await page.mouse.up();
  await ctx.close();
});

console.log("\n-- Nouveautés: the releases, at once");
for (const [size, columns, phone] of [[[390, 844], 2, true], [[1440, 900], 5], [[1920, 1080], 6], [[3440, 1440], 7]])
  await step(`Nouveautés ${size[0]}`, async () => {
    const at = size[0];
    const { ctx, page, go } = await open(size, { phone });
    if (!phone) await play(page, go);
    await go("/releases", ".release");
    const m = await page.evaluate(() => {
      const cards = [...document.querySelectorAll(".release")];
      const top = cards[0].getBoundingClientRect().top;
      const c = cards[0];
      return {
        first: Math.round(top),
        columns: cards.filter((e) => Math.abs(e.getBoundingClientRect().top - top) < 2).length,
        mounted: cards.length,
        said: Number(document.querySelector(".all .count").textContent),
        parts: [".sleeve img, .sleeve .cover", ".play", ".title a", ".who", ".what", ".titles"].filter((s) => !c.querySelector(s)),
        play: getComputedStyle(c.querySelector(".play")).opacity,
        hidden: [...document.querySelectorAll("main button")].filter((b) => /^(Afficher|Replier)$/.test(b.textContent.trim())).length,
        cut: cards.slice(0, 12).filter((e) => { const w = e.querySelector(".what"); return w.scrollWidth > w.clientWidth; }).length,
      };
    });
    check(m.hidden === 0 && m.said >= 90, `${at}: no button to show them, ${m.said} releases`);
    check(m.first < size[1] * 0.6, `${at}: the first card is on the first screen (${m.first})`);
    check(phone ? m.columns === columns : m.columns >= columns, `${at}: ${m.columns} columns`);
    check(m.mounted <= 72, `${at}: ${m.mounted} cards mounted of ${m.said}`);
    check(!m.parts.length && !m.cut, `${at}: a card says everything, its date whole (${m.parts} ${m.cut})`);
    if (phone) check(m.play === "1", "a finger sees the play button without a hover");
    // The titles open under the row of their card, and no hole is left in it.
    await page.locator(".release button.titles").first().click();
    await page.locator(".opened .row.track").first().waitFor();
    const o = await page.evaluate(() => {
      const cards = [...document.querySelectorAll(".release")].map((e) => e.getBoundingClientRect());
      const panel = document.querySelector(".opened").getBoundingClientRect();
      const own = document.querySelector(".release.open").getBoundingClientRect();
      return { row: cards.filter((c) => Math.abs(c.top - own.top) < 2).length, under: panel.top >= own.bottom, wide: Math.round(panel.width), grid: Math.round(document.querySelector(".releases").getBoundingClientRect().width) };
    });
    check(o.row === m.columns && o.under && Math.abs(o.wide - o.grid) <= 1, `${at}: its titles are under the whole row (${JSON.stringify(o)})`);
    if (!phone) {
      const src = await page.evaluate(() => [...window.__media].find((e) => !e.paused)?.src);
      await page.locator(".release").nth(2).hover();
      await page.locator(".release").nth(2).locator(".play").click();
      await page.waitForFunction((s) => [...window.__media].some((e) => !e.paused && e.src !== s), src, { timeout: 30000 });
      check(true, `${at}: a card's play button plays it`);
    }
    await ctx.close();
  });

await browser.close();
await stop();
console.log(state.failed ? `\n${state.failed} check(s) failed` : "\nall good");
process.exit(state.failed ? 1 : 0);
