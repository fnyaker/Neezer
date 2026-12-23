#!/usr/bin/env node
// The door of the full-screen player: whatever happened before, a tap on the
// bar's title opens it, and closing gives the bar back.
//
//   npm run build && node test/door/run.mjs
//   DIST=/path/to/dist SEEDS=1,2,3 STEPS=60 node test/door/run.mjs --fuzz-only
//
// First the sequence that killed the door: ONE exception while the player was
// being opened left the flag on "open" with nothing on screen, and every later
// tap set the same flag again, which announces nothing.
//
// Then a seeded random walk over the real app and server (open, close by each way,
// races inside the transitions, skips, menus, sheets, rotation, a hidden page,
// a lost network, awkward tracks) with ONE invariant after every step. The seed
// replays the walk; the log names every step taken before a failure. An
// uncaught exception on the way is a finding too.
import { loadPlaywright, startServer, silence, login, checker, deezerHost, pathOn } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { check, state } = checker();
const WAV = silence(60);
const SEEDS = (process.env.SEEDS || "1,2").split(",").map(Number);
const STEPS = +(process.env.STEPS || 12);
// The three ways the player paints: the light bars, no animation at all, the full scene.
const MODES = [{ "viz.eco": true }, { "viz.mode": "bars" }, { "viz.mode": "off" }, {}];
const T = 20000; // how long an event is waited for on a loaded machine, never a budget

const { base, ids, stop } = process.env.SERVED ? { ...JSON.parse(process.env.SERVED), stop() {} } : await startServer(["--podcasts"]);
if (process.env.VERBOSE) console.log(JSON.stringify({ base, ids }));
for (const s of ["SIGINT", "SIGTERM"]) process.on(s, () => process.exit(130));
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM || undefined,
  args: ["--no-sandbox", "--autoplay-policy=no-user-gesture-required"],
});

function rng(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** The queue: ordinary titles, and the ones a server or an old device really holds. */
function awkward(rows) {
  const [a, b, c, d, e, f, g, h, i, j] = rows;
  return [
    a,
    { ...b, album: null },
    { ...c, artist: null, artists: null, contributors: null },
    { ...d, album: { ...d.album, cover: null }, duration: null },
    a,
    { id: e.id, title: e.title },
    { ...f, title: null },
    { id: "0b6c5b54-0d3c-4d0c-9d6b-3c3f3c0f1a11", title: "Un épisode", podcast: true, duration: 60, album: { title: "Une émission" }, chapter_count: 2 },
    { deezer_id: g.deezer_id || "3000042", title: "Hors bibliothèque", artist: { name: "Quelqu'un" } },
    { ...h, artists: [], contributors: [] },
    { ...i, source: "youtube", album: undefined },
    j,
  ];
}

export async function openApp({ phone, queue = null, storage = {} }) {
  const ctx = await browser.newContext({
    viewport: phone ? { width: 390, height: 844 } : { width: 1440, height: 900 },
    deviceScaleFactor: 1,
    isMobile: phone,
    hasTouch: phone,
    serviceWorkers: "block",
  });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(pathOn("/api/stream/"), (r) =>
    r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  const page = await ctx.newPage();
  const errors = [];
  page.on("pageerror", (e) => errors.push(`${e.message} @ ${(e.stack || "").split("\n").slice(1, 4).join(" < ").replace(/\s+/g, " ")}`));
  page.on("console", (m) => {
    if (m.type() === "error" && !/Failed to load resource|net::ERR/.test(m.text())) errors.push("console: " + m.text().slice(0, 400));
  });
  await login(page, base);
  const rows = (await page.evaluate(async (id) => (await fetch("/api/playlist/" + id)).json(), ids.big)).tracks.slice(0, 30);
  const session = { queue: queue ? queue(rows) : awkward(rows), index: 0, currentTime: 0, context: null };
  await page.evaluate(
    ([s, extra]) => {
      const uid = sessionStorage.getItem("__uid");
      localStorage.setItem(`neezer:${location.origin}/id:${uid}:player.session`, JSON.stringify(s));
      localStorage.removeItem(`neezer:${location.origin}/id:${uid}:player.pos`);
      for (const [k, v] of Object.entries(extra)) localStorage.setItem(k, JSON.stringify(v));
    },
    [session, storage]
  );
  await page.goto(base + "/app/#/playlist/" + ids.big);
  await page.reload();
  await page.waitForSelector("footer.player .now:not([disabled])", { timeout: 60000 });
  await page.evaluate(() => {
    window.__ev = [];
    window.__first = navigation.currentEntry.index;
    for (const n of ["pointerdown", "pointerup", "pointercancel", "click"])
      addEventListener(n, (e) => window.__ev.push(`${n}@${e.target.className?.baseVal ?? e.target.className ?? e.target.nodeName}(${Math.round(e.clientX)},${Math.round(e.clientY)})${e.defaultPrevented ? "!" : ""}`), true);
  });
  const cdp = await ctx.newCDPSession(page);
  let clock = 0;
  const touch = (type, pts) => {
    clock = Math.max(Date.now() / 1000, clock + 0.012);
    return cdp.send("Input.dispatchTouchEvent", { type, touchPoints: pts.map(([x, y]) => ({ x, y, id: 1 })), timestamp: clock });
  };
  return { ctx, page, errors, touch, phone };
}

/** What the person sees of the player: "open", "closed", or what is wrong. */
export const look = (want) => {
  const said = (s) => (want === undefined ? s : s === want);
  const host = document.querySelector(".player-host");
  if (!host) return said("closed");
  const r = host.getBoundingClientRect();
  const inside = Math.abs(r.top) < 2 && Math.abs(r.left) < 2 && r.width >= innerWidth - 2 && r.height >= innerHeight - 2;
  const hit = document.elementFromPoint(innerWidth / 2, innerHeight - 30);
  if (inside && !host.inert && +getComputedStyle(host).opacity > 0.99 && host.querySelector(".m, .d") && hit && host.contains(hit)) return said("open");
  return said(`host top=${Math.round(r.top)} h=${Math.round(r.height)} inert=${host.inert} opacity=${getComputedStyle(host).opacity} hit=${hit?.className}`);
};
const seen = (page, want) => page.waitForFunction(look, want, { timeout: T }).then(() => true, () => false);

export async function pressTitle(app) {
  const p = await app.page.evaluate(() => {
    const r = document.querySelector("footer.player .t")?.getBoundingClientRect() || document.querySelector("footer.player .now")?.getBoundingClientRect();
    return r ? [r.x + Math.min(10, r.width / 2), r.y + r.height / 2] : null;
  });
  if (!p) return "no title in the bar";
  if (app.phone) {
    await app.touch("touchStart", [p]);
    await app.touch("touchEnd", []);
  } else await app.page.mouse.click(...p);
  return "";
}

async function clearLayers(page) {
  // A menu or a sheet opened by the step is the person's own: close it first.
  for (let k = 0; k < 6; k++) {
    if (!(await page.evaluate(() => document.querySelector('[role="menu"], [role="dialog"]:not([aria-hidden="true"]), .menu, .player-host') !== null))) return;
    await page.keyboard.press("Escape");
    await page.waitForTimeout(120);
    }
}

/** The flag as the toasts' box shows it, and where the last events landed. */
const diagnose = async () =>
  `frames=${await Promise.race([new Promise((r) => requestAnimationFrame(() => r("alive"))), new Promise((r) => setTimeout(() => r("STOPPED"), 3000))])} heard=${(window.__ev || []).length} flag=${!document.querySelector(".toasts")?.classList.contains("page")} events=${(window.__ev || []).slice(-8).join(",")}`;

/** The invariant. "" when it holds. */
export async function door(app) {
  const { page } = app;
  await clearLayers(page);
  if (!(await seen(page, "closed"))) return "does not close: " + (await page.evaluate(look));
  // A person taps again: one lost tap is told apart from a dead door below.
  let bad = "";
  for (let k = 0; k < 3; k++) {
    const p = await pressTitle(app);
    if (p) return p;
    if (await seen(page, "open")) {
      // The browser may keep one click for itself (a tap that stops a fling):
      // said, not failed. A dead door is one that no tap opens.
      if (bad) console.log(`   note: TAP LOST, opened at tap ${k + 1}: ${bad}`);
      return "";
    }
    bad += (await page.evaluate(look)) + " " + (await page.evaluate(diagnose)) + "; ";
  }
  return "DOES NOT OPEN: " + bad;
}

const steps = {
  async open({ app }) { await pressTitle(app); },
  async openClose({ app, r }) {
    for (let k = 0, n = 1 + Math.floor(r() * 4); k < n; k++) {
      await pressTitle(app);
      await app.page.waitForTimeout(r() * 500);
      await app.page.keyboard.press("Escape");
      await app.page.waitForTimeout(r() * 350);
    }
  },
  async reduce({ app }) { await app.page.locator('.player-host button[aria-label="Réduire"]').click({ timeout: 1500 }).catch(() => {}); },
  async drag({ app, r }) {
    if (!app.phone) return;
    const x = 40 + r() * 300, y = 90 + r() * 500, dy = -300 + r() * 700, dx = -80 + r() * 160, n = 2 + Math.floor(r() * 8);
    await app.touch("touchStart", [[x, y]]);
    for (let k = 1; k <= n; k++) { await app.touch("touchMove", [[x + (dx * k) / n, y + (dy * k) / n]]); await app.page.waitForTimeout(8 + r() * 20); }
    const end = r();
    if (end < 0.25) await app.touch("touchCancel", []);
    else if (end < 0.35) { await app.page.keyboard.press("Escape"); await app.touch("touchEnd", []); }
    else await app.touch("touchEnd", []);
  },
  async barSwipe({ app, r }) {
    if (!app.phone) return;
    const b = await app.page.evaluate(() => { const q = document.querySelector("footer.player .info")?.getBoundingClientRect(); return q ? [q.x + q.width / 2, q.y + q.height / 2] : null; });
    if (!b) return;
    const [dx, dy] = [[-90, 0], [90, 0], [0, -70], [0, 40], [-20, -5]][Math.floor(r() * 5)];
    await app.touch("touchStart", [b]);
    for (let k = 1; k <= 5; k++) await app.touch("touchMove", [[b[0] + (dx * k) / 5, b[1] + (dy * k) / 5]]);
    await app.touch(r() < 0.3 ? "touchCancel" : "touchEnd", []);
  },
  async skip({ app, r }) {
    for (let k = 0, n = 1 + Math.floor(r() * 4); k < n; k++) {
      await app.page.locator(`${(await app.page.locator(".player-host").count()) ? ".player-host " : "footer.player "}button[aria-label="${r() < 0.75 ? "Suivant" : "Précédent"}"]`).first().click({ timeout: 1500 }).catch(() => {});
      await app.page.waitForTimeout(r() * 120);
    }
  },
  async play({ app }) { await app.page.locator(".player-host .pp, footer.player .pp").first().click({ timeout: 1500 }).catch(() => {}); },
  async insidePanel({ app, r }) {
    const names = ["Paroles", "File d'attente", "À propos du titre", "À propos de l'épisode", "Aléatoire", "Répéter", "Favori", "Plus d'options"];
    const n = names[Math.floor(r() * names.length)];
    await app.page.locator(`.player-host button[aria-label="${n}"]`).first().click({ timeout: 1500 }).catch(() => {});
    if (r() < 0.5) await app.page.waitForTimeout(r() * 400);
  },
  async anyButton({ app, r }) {
    // Any control on screen but the ones that leave the session.
    await app.page.evaluate((x) => {
      const root = document.querySelector(".player-host") || document.querySelector("footer.player");
      const all = [...root.querySelectorAll("button:not([disabled])")].filter((b) => b.getClientRects().length && !b.closest("[inert]"));
      all[Math.floor(x * all.length)]?.click();
    }, r());
    await app.page.waitForTimeout(r() * 300);
  },
  async artist({ app }) { await app.page.locator(".player-host .info .a .one").first().click({ timeout: 1500 }).catch(() => {}); },
  async navigate({ app, r }) {
    const to = ["#/", "#/library", "#/search", "#/settings", "#/playlist/" + ids.big][Math.floor(r() * 5)];
    await app.page.evaluate((h) => (location.hash = h), to);
  },
  // Never past the walk's own first page: the sign-in is another document.
  async back({ app }) { await app.page.evaluate(() => navigation.currentEntry.index > window.__first && history.back()); },
  async rotate({ app, r }) {
    const sizes = app.phone ? [[390, 844], [844, 390]] : [[1440, 900], [600, 900], [1700, 950], [800, 600]];
    const [width, height] = sizes[Math.floor(r() * sizes.length)];
    await app.page.setViewportSize({ width, height });
    if (r() < 0.5) await app.page.waitForTimeout(r() * 300);
  },
  async hide({ app, r }) {
    const set = (v) => app.page.evaluate((v) => {
      Object.defineProperty(document, "hidden", { configurable: true, get: () => v });
      Object.defineProperty(document, "visibilityState", { configurable: true, get: () => (v ? "hidden" : "visible") });
      document.dispatchEvent(new Event("visibilitychange"));
    }, v);
    await set(true);
    await app.page.waitForTimeout(r() * 300);
    await set(false);
  },
  async offline({ app, r }) {
    await app.ctx.setOffline(true);
    if (r() < 0.6) await pressTitle(app);
    await app.page.waitForTimeout(r() * 600);
    await app.ctx.setOffline(false);
  },
  async media({ app, r }) { await app.page.emulateMedia({ reducedMotion: r() < 0.5 ? "reduce" : "no-preference" }); },
  async escape({ app }) { await app.page.keyboard.press("Escape"); },
};

async function fuzz(seed, phone) {
  const r = rng(seed * 2 + (phone ? 1 : 0));
  const app = await openApp({ phone, storage: MODES[seed % MODES.length] });
  const names = Object.keys(steps);
  const log = [];
  let bad = "";
  let seenErrors = 0;
  for (let k = 0; k < STEPS && !bad; k++) {
    const burst = 1 + Math.floor(r() * 3);
    for (let b = 0; b < burst; b++) {
      const n = names[Math.floor(r() * names.length)];
      log.push(n);
      await steps[n]({ app, r });
    }
    log.push("|");
    bad = await door(app);
    if (process.env.VERBOSE) console.log(`   [${seed}${phone ? "p" : "d"} ${k}] ${log.slice(-burst - 1).join(" ")} ${bad}`);
    if (app.errors.length > seenErrors) {
      for (const e of app.errors.slice(seenErrors)) console.log(`   [${seed}${phone ? "p" : "d"} step ${k}] ${e}  title=${await app.page.evaluate(() => document.querySelector("footer.player .t")?.textContent)}`);
      seenErrors = app.errors.length;
    }
  }
  const where = `seed ${seed} ${phone ? "phone" : "desktop"}`;
  if (bad && process.env.SHOTS) await app.page.screenshot({ path: `${process.env.SHOTS}/door-${seed}${phone ? "p" : "d"}.png` });
  check(!bad, `${where}: the title opens the player after every step`, bad ? `${bad} after ${log.slice(-14).join(" ")}` : `${log.filter((x) => x === "|").length} rounds`);
  check(!app.errors.length, `${where}: no uncaught exception`, `${app.errors.length}`);
  await app.ctx.close();
}

/** Throw while the next `n` elements carrying one of `classes` are created. */
const breakNext = (app, classes, n) =>
  app.page.evaluate(
    ([classes, n]) => {
      window.__thrown = 0;
      const maybe = (names) => {
        if (window.__thrown >= n || !classes.some((c) => names.includes(c))) return;
        window.__thrown++;
        throw new Error("injected");
      };
      const clone = Node.prototype.cloneNode;
      Node.prototype.cloneNode = function (...a) {
        const node = clone.apply(this, a);
        maybe([...((node.nodeType === 11 ? node.firstElementChild : node)?.classList || [])]);
        return node;
      };
      // An element with `class:` directives is cloned bare and named afterwards.
      const named = Object.getOwnPropertyDescriptor(Element.prototype, "className");
      Object.defineProperty(Element.prototype, "className", {
        ...named,
        set(v) {
          maybe(String(v).split(/\s+/));
          named.set.call(this, v);
        },
      });
    },
    [classes, n]
  );
const thrown = (app, n) => app.page.waitForFunction((n) => window.__thrown >= n, n, { timeout: T }).then(() => true, () => false);

async function broken(phone) {
  const where = phone ? "phone" : "desktop";
  const ordinary = (rows) => rows.slice(0, 8);
  const storage = { "viz.mode": "off" };
  for (const [what, classes, n] of [
    ["one exception while the view is built", ["m", "d"], 1],
    ["the rebuilt view fails too", ["m", "d"], 2],
    ["an exception outside the view's own boundary", ["player-host"], 1],
  ]) {
    const app = await openApp({ phone, queue: ordinary, storage });
    await breakNext(app, classes, n);
    await pressTitle(app);
    check(await thrown(app, n), `${where}, ${what}: it was thrown`);
    // The opening may repair itself; otherwise the very next tap must open.
    const settled = await app.page.evaluate(() => new Promise((r) => setTimeout(() => r(!!document.querySelector(".player-host:not([inert]) :is(.m, .d)")), 1000)));
    if (!settled) await pressTitle(app);
    const opened = await seen(app.page, "open");
    check(opened, `${where}, ${what}: ${settled ? "the player opens by itself" : "the next tap opens the player"}`, await app.page.evaluate(look));
    if (n === 1 && classes[0] === "m") check(settled, `${where}, ${what}: no second tap needed`);
    if (opened) {
      const bad = await door(app);
      check(!bad, `${where}, ${what}: it closes and opens again`, bad);
    }
    await app.ctx.close();
  }

  // The natural exception found on the way: an artist whose similar artists
  // hold the same one twice, or one with no id.
  const app = await openApp({ phone, queue: ordinary, storage });
  await app.ctx.route((u) => /^\/api\/artist\/[^/]+$/.test(u.pathname), async (r) => {
    const answer = await r.fetch();
    const body = await answer.json().catch(() => ({}));
    const twice = { id: "aa", name: "Deux fois" };
    await r.fulfill({ json: { ...body, artist: body.artist || { id: "bb", name: "Quelqu'un" }, related: [twice, twice, { name: "Sans id" }, { name: "Sans id" }] } });
  });
  await pressTitle(app);
  await seen(app.page, "open");
  await app.page.evaluate(() => (document.querySelector(".peek") || [...document.querySelectorAll(".d .tabs button")].find((b) => /propos/.test(b.textContent)))?.click());
  const shelf = await app.page.waitForFunction(() => document.querySelectorAll(".more .about .shelf > *").length === 4, null, { timeout: T }).then(() => true, () => false);
  check(shelf && !app.errors.length, `${where}: similar artists held twice are drawn, no exception`, app.errors[0]?.slice(0, 120) || "");
  await app.ctx.close();
}

if (!process.argv.includes("--fuzz-only")) for (const phone of [true, false]) await broken(phone);
for (const seed of SEEDS)
  for (const phone of [true, false]) await fuzz(seed, phone);

await browser.close();
stop();
console.log(`\n${state.checked - state.failed}/${state.checked} checks passed`);
process.exit(state.failed ? 1 : 0);
