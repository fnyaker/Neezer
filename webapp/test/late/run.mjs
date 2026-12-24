#!/usr/bin/env node
// A late answer belongs to what it was asked for (lib/topup.js, ReplaceSheet,
// Show, the hearts, Podcasts, the genre studio, the onboarding, the measuring
// Worker). Every request under test is HELD here and answered once the person
// has moved on, which is what a phone on a slow link does by itself.
//   DIST=/path/to/dist node test/late/run.mjs [--only name] ; SHOTS=<dir>
import { join } from "node:path";
import { loadPlaywright, startServer, login, checker, silence, pathOn, deezerHost, COVER_JPG } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer(
  "--tracks 400 --playlists 3 --favorites 20 --big-playlist 60 --podcasts".split(" ")
);
const { check, state } = checker();
const browser = await chromium.launch({ args: ["--no-sandbox", "--autoplay-policy=no-user-gesture-required"] });
const only = process.argv.includes("--only") ? process.argv[process.argv.indexOf("--only") + 1] : null;
const WAV = silence(300);
const J = (body, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
const DESKTOP = { width: 1280, height: 900 };
const PHONE = { width: 412, height: 915 };

async function open(vp = DESKTOP) {
  const phone = vp === PHONE;
  const ctx = await browser.newContext({ viewport: vp, isMobile: phone, hasTouch: phone, serviceWorkers: "block" });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(pathOn("/api/stream/"), (r) => r.fulfill({ status: 200, contentType: "audio/wav", body: WAV }));
  const page = await ctx.newPage();
  page.on("pageerror", (e) => check(false, "no page error", e.message));
  await login(page, base);
  await page.reload();
  await page.waitForSelector("nav, .sidebar", { state: "attached", timeout: 30000 });
  const go = (hash) => page.evaluate((h) => (location.hash = h), hash);
  // Requests matching are kept; `answer(i, body, status)` lets the i-th go.
  const hold = async (method, test) => {
    const held = [];
    await page.route(
      (u) => u.pathname.startsWith("/api/") && test(u.pathname),
      (r) => (method.split("|").includes(r.request().method()) ? void held.push(r) : r.fallback())
    );
    return {
      held,
      arrived: async (n = 1) => {
        for (let i = 0; i < 200 && held.length < n; i++) await page.waitForTimeout(50);
        return held.length >= n;
      },
      answer: (i, body = {}, status = 200) => held[i].fulfill(J(body, status)),
    };
  };
  const shot = (name) =>
    process.env.SHOTS ? page.screenshot({ path: join(process.env.SHOTS, `${name}-${phone ? "phone" : "desktop"}.png`) }) : null;
  const toast = async () => (await page.locator(".toast").allTextContents()).join(" | ");
  return { ctx, page, go, hold, shot, toast };
}

const song = (id) => ({ id, title: "Titre " + id, artist: "A", album: "B", duration: 200, scores: [] });

const cases = {
  // Titles whose album names no picture (one just announced): the server is asked
  // for theirs, and what it could not give is asked again, twice, then left alone.
  async covers() {
    const { ctx, page, shot } = await open();
    const asked = new Map();
    const titles = new Set();
    let up = false;
    await page.route(
      (u) => u.pathname === "/api/me/favorites",
      async (r) => {
        const res = await r.fetch();
        const body = await res.json();
        for (const t of body.tracks) {
          t.album.cover = null;
          titles.add(`/api/cover/${t.id}`);
        }
        await r.fulfill({ response: res, json: body });
      }
    );
    await page.route(
      (u) => u.pathname.startsWith("/api/cover/"),
      (r) => {
        const path = new URL(r.request().url()).pathname;
        asked.set(path, (asked.get(path) || 0) + 1);
        return up ? r.fulfill({ contentType: "image/jpeg", body: COVER_JPG }) : r.fulfill({ status: 404 });
      }
    );
    // From the first request on: counted later, those already away made it negative.
    const flying = new Set();
    page.on("request", (r) => r.resourceType() !== "eventsource" && flying.add(r));
    for (const end of ["requestfinished", "requestfailed"]) page.on(end, (r) => flying.delete(r));
    await page.clock.install();
    // A second at a time, once every answer is in: a jump of twenty would time
    // out what is under way, and a link that « comes back » asks for all again.
    const pass = async (seconds, enough = async () => false) => {
      for (let i = 0; i < seconds && !(await enough()); i++) {
        await page.clock.runFor(1000);
        for (let k = 0; k < 200 && flying.size; k++) await page.waitForTimeout(10);
        flying.clear(); // the end of an image taken off the screen is not always told
      }
    };
    // Straight to the list: the home shows some of the same titles.
    await page.goto("about:blank");
    asked.clear();
    await page.goto(base + "/app/#/library/favorites");
    await page.locator("main .row .thumb").first().waitFor();
    const first = page.locator("main .row .thumb").first();
    await first.locator(".ph").waitFor({ timeout: 15000 }).catch(() => {});
    // The empty tile may be there before its request has left.
    for (let i = 0; i < 300 && !asked.size; i++) await page.waitForTimeout(50);
    const once = asked.size;
    check(once > 0, "covers: a title without an address asks the server for its picture", `${once} asked`);
    // The sidebar shows a playlist by its first title's picture: two places, two requests.
    const lists = await page.evaluate(() => fetch("/api/me/playlists").then((r) => r.text()));
    const again = [...asked].filter(([path, n]) => n > (lists.includes(path) ? 2 : 1));
    check(!again.length, "covers: once for each place", JSON.stringify(again));
    await shot("covers-none");
    up = true;
    // Its next turn comes after 15 s, or after 60 more if this one had just gone.
    await pass(80, async () => (await first.locator("img.loaded").count()) > 0);
    check(await first.locator("img.loaded").count(), "covers: a picture that failed is asked again and shown");
    up = false;
    // Off the page first: its own retries still ran between a clear and a reload.
    await page.goto("about:blank");
    asked.clear();
    await page.goto(base + "/app/#/library/favorites");
    await page.locator("main .row .thumb").first().waitFor();
    await pass(240);
    const most = Math.max(0, ...[...asked].filter(([path]) => titles.has(path)).map(([, n]) => n));
    check(most === 3, "covers: four minutes without a picture cost three requests, no more", `${most}`);
    await ctx.close();
  },

  // An artist the library does not hold is the provider's own answer, passed on:
  // a record named twice, artists without an id. One key for two rows killed the page.
  async twice() {
    const { ctx, page, go, shot } = await open();
    const record = (id) => ({ deezer_id: id, title: "Disque " + id, cover: null, year: "2024", record_type: "album" });
    await page.route(pathOn("/api/artist/4242"), (r) =>
      r.fulfill(
        J({
          artist: { deezer_id: "4242", name: "Artiste double" },
          top: [],
          albums: [record("1"), record("2"), record("1")],
          related: [{ name: "Sans identité" }, { name: "Sans identité non plus" }],
        })
      )
    );
    await page.route((u) => u.pathname.startsWith("/api/artist/4242/"), (r) => r.fulfill(J({}, 503)));
    await go("/artist/4242");
    await page.getByText("Disque 2").first().waitFor({ timeout: 15000 }).catch(() => {});
    const shown = await page.locator("main .grid .card, main .grid a").allTextContents();
    check(shown.filter((x) => x.includes("Disque")).length >= 3, "twice: the page shows every record", shown.join(" | ").slice(0, 200));
    check(await page.getByText("Sans identité non plus").count(), "twice: and the artists without an id");
    await shot("twice");
    await ctx.close();
  },

  // Favoris is a set like a playlist: the same button, the same menu.
  async sets() {
    for (const vp of [DESKTOP, PHONE]) {
      const { ctx, page, go, shot } = await open(vp);
      const where = vp === PHONE ? "phone" : "desktop";
      const streams = [];
      page.on("request", (r) => r.url().includes("/api/stream/") && streams.push(r.url()));
      const button = page.locator("main .actions .dl");
      const menu = () => page.getByRole("menuitem").allTextContents().then((all) => all.map((x) => x.trim()));
      const done = () => page.locator("main .actions .dl.done").waitFor({ timeout: 60000 });
      const menus = [];
      for (const hash of ["/library/favorites", "/playlist/" + ids.small]) {
        await go(hash);
        await page.locator("main .row").first().waitFor();
        await button.click();
        // A playlist with a favourite in it is already here in part: its menu opens.
        const rest = page.getByRole("menuitem", { name: "Télécharger le reste" });
        await page.waitForTimeout(300);
        if (await rest.count()) await rest.click();
        await done();
        await page.waitForTimeout(400);
        await button.click();
        await page.getByRole("menuitem").first().waitFor();
        await page.waitForTimeout(300);
        menus.push(await menu());
        await shot("sets-" + (menus.length === 1 ? "favorites" : "playlist"));
        if (menus.length < 2) await page.keyboard.press("Escape");
      }
      check(
        menus[0].join() === menus[1].join() && menus[0].length === 7,
        `sets (${where}): the favourites have the menu of a playlist`,
        menus[0].join(" | ")
      );
      streams.length = 0;
      await page.getByRole("menuitem", { name: "Retélécharger en Opus 128" }).click();
      const total = await page.evaluate((id) => fetch("/api/playlist/" + id).then((x) => x.json()).then((x) => x.tracks.length), ids.small);
      for (let i = 0; i < 200 && streams.length < total; i++) await page.waitForTimeout(50);
      check(
        streams.length === total && streams.every((u) => u.includes("OPUS_128")),
        `sets (${where}): every title is fetched again in the quality chosen`,
        `${streams.length} of ${total}, ${streams[0]}`
      );
      await done();
      await button.click();
      await page.getByRole("menuitem", { name: "Retirer des téléchargements" }).click();
      await page.locator("main .actions .dl:not(.done)").waitFor();
      check(true, `sets (${where}): removed, the button downloads again`);
      await ctx.close();
    }
  },

  async replace() {
    const { ctx, page, go, hold, toast } = await open();
    const open1 = async (i) => {
      await page.locator(".row").nth(i).click({ button: "right" });
      await page.getByText("Remplacer le titre…").click();
      await page.waitForSelector(".hidden-input", { state: "attached" });
    };
    await go("/playlist/" + ids.big);
    await page.waitForSelector(".row");
    const upload = await hold("POST", (p) => p === "/api/upload");
    const swap = await hold("POST", (p) => /replace/.test(p));
    await open1(0);
    const rows = (await page.evaluate((id) => fetch("/api/playlist/" + id).then((r) => r.json()), ids.big)).tracks;
    const [first, second] = [rows[0].title, rows[1].title];
    await page.locator(".hidden-input").setInputFiles({ name: "x.wav", mimeType: "audio/wav", buffer: silence(1) });
    await upload.arrived();
    await page.locator("button.close[aria-label=Fermer]").first().click();
    await page.waitForTimeout(500);
    await open1(1);
    await upload.answer(0, { count: 1, imported: [{ id: "11111111-1111-1111-1111-111111111111", title: "Mon fichier" }] });
    check(await swap.arrived(), "replace: the swap goes on once its sheet is closed");
    const sent = swap.held[0] ? swap.held[0].request().url() + " " + (swap.held[0].request().postData() || "") : "";
    check(sent.includes(rows[0].id) && !sent.includes(rows[1].id), "replace: the uploaded file replaces the track it was chosen for", `${first} / ${second}`);
    if (swap.held[0]) await swap.answer(0, { error: "boom" }, 500);
    await page.waitForTimeout(500);
    check((await toast()).includes(first), "replace: the end is said with that track's name", await toast());
    check(await page.locator(".hidden-input").count(), "replace: the other track's sheet stays open");
    await ctx.close();
  },

  async radio() {
    const { ctx, page, go, hold } = await open();
    await go("/playlist/" + ids.big);
    await page.waitForSelector(".row");
    const refill = await hold("GET|POST", (p) => p.startsWith("/api/radio/"));
    const rows = (await page.evaluate((id) => fetch("/api/playlist/" + id).then((r) => r.json()), ids.big)).tracks;
    await page.locator(".row").nth(0).click({ button: "right" });
    await page.getByText("Lancer la radio").click();
    await refill.arrived();
    // The radio starts on two titles, so its refill leaves at once.
    await refill.answer(0, { tracks: [rows[10]] });
    check(await refill.arrived(2), "radio: it asks for what comes next");
    // Another queue: the last title of the playlist, so nothing hides a refill.
    await page.locator(".row").nth(3).locator(".titles").click();
    await page.waitForTimeout(800);
    const alien = { ...rows[50], id: "22222222-2222-2222-2222-222222222222", title: "Intrus de la radio" };
    for (let i = 1; i < refill.held.length; i++) await refill.answer(i, { tracks: [alien] }).catch(() => {});
    await page.waitForTimeout(1200);
    const at = await page.evaluate(() => {
      const kept = Object.keys(localStorage).find((k) => k.endsWith("player.session"));
      const s = JSON.parse(localStorage[kept]);
      return { n: s.queue.length, now: s.queue[s.index]?.id, alien: s.queue.some((t) => /Intrus/.test(t.title)) };
    });
    check(at.now === rows[3].id && at.n > 3 && !at.alien, "radio: a refill for a queue left behind is not appended to the new one", JSON.stringify(at));
    await ctx.close();
  },

  async session() {
    const { ctx, page, go } = await open();
    await go("/playlist/" + ids.big);
    await page.waitForSelector(".row");
    await page.locator(".row").nth(3).locator(".titles").click();
    await page.waitForTimeout(1500);
    const kept = () =>
      page.evaluate(() => {
        const k = Object.keys(localStorage).find((x) => x.endsWith("player.session"));
        const q = k ? JSON.parse(localStorage[k]) : null;
        return q ? q.queue.length + "@" + q.index : null;
      });
    const before = await kept();
    const signIn = async () => {
      await page.locator("input[autocomplete=username]").fill("bench");
      await page.locator("input[type=password]").fill("Bench1");
      await page.locator("button[type=submit]").click();
      await page.waitForSelector(".sidebar", { state: "attached", timeout: 30000 });
      await page.waitForTimeout(1000);
    };
    // The server forgets the session: the next request is a 401.
    // (Nothing in flight meanwhile: an answer would hand the cookie back.)
    const dead = (r) => r.abort();
    await page.route(pathOn("/api/"), dead);
    await page.waitForTimeout(800);
    await ctx.clearCookies();
    await page.unrouteAll({ behavior: "ignoreErrors" });
    await page.reload();
    await page.waitForSelector("input[type=password]", { timeout: 30000 });
    check(!(await page.locator(".np, .player .title, .miniplayer").count()), "session: nothing of the account on the sign-in screen");
    await signIn();
    check((await kept()) === before && before === "60@3", "session: an expiry gives the queue back to the same account", `${before} -> ${await kept()}`);
    // « Déconnexion » without a network.
    await page.route(pathOn("/api/"), dead);
    await page.locator("button[aria-label='Se déconnecter']").first().click();
    await page.waitForSelector("input[type=password]", { timeout: 30000 });
    check((await kept()) === null, "session: « Déconnexion » clears the queue, offline too");
    await page.unrouteAll({ behavior: "ignoreErrors" });
    await page.reload();
    await page.waitForTimeout(3000);
    check(await page.locator("input[type=password]").count(), "session: an offline « Déconnexion » holds at the next launch");
    await signIn();
    check(await page.locator(".sidebar").count(), "session: signing in again works");
    await ctx.close();
  },

  // One person leaves, another signs in on the same page (lib/account.js#duringSession).
  async account() {
    const { ctx, page, go, hold, shot, toast } = await open();
    const other = { id: "00000000-0000-4000-8000-0000000000b0", name: "autre" };
    const signInAsOther = async () => {
      // The bench has one account: the server's answer is given another name.
      const renamed = async (r) => {
        const res = await r.fetch();
        const body = await res.json().catch(() => null);
        if (body?.user) Object.assign(body.user, other);
        await r.fulfill({ response: res, json: body });
      };
      await page.route(pathOn("/api/login"), renamed);
      await page.route((u) => u.pathname === "/api/me", renamed);
      await page.locator("input[autocomplete=username]").fill("bench");
      await page.locator("input[type=password]").fill("Bench1");
      const loaded = page.waitForEvent("load", { timeout: 30000 });
      await page.locator("button[type=submit]").click();
      await loaded;
      await page.waitForSelector(".sidebar", { state: "attached", timeout: 30000 });
    };
    const signedOut = () => page.waitForSelector("input[type=password]", { timeout: 30000 });

    // A heart on its way, then « Déconnexion ».
    await go("/library/favorites");
    const hearts = await hold("POST", (p) => p === "/api/favorite");
    const heart = page.locator("main .row").nth(1).locator("button.fav");
    await heart.click();
    await hearts.arrived();
    await page.evaluate(() => sessionStorage.setItem("nsOnboarding.import", "{}"));
    await page.locator("button[aria-label='Se déconnecter']").first().click();
    await signedOut();
    await hearts.answer(0, { error: "refusé" }, 500);
    await page.waitForTimeout(600);
    await shot("account-left");
    check((await toast()) === "", "account: the answer of a heart left behind says nothing on the sign-in screen", await toast());
    check((await page.evaluate(() => sessionStorage.getItem("nsOnboarding.import"))) === null, "account: the onboarding under way leaves with its account");

    // An import followed when the session expires; its address starts one by itself.
    await signInAsOther();
    let started = 0;
    let over = false;
    await page.route(
      (u) => u.pathname.startsWith("/api/import/playlist"),
      (r) => {
        if (r.request().method() === "POST") return started++, r.fulfill(J({ id: "job1" }));
        return over ? r.fulfill(J({ error: "unauthorized" }, 401)) : r.fulfill(J({ state: "matching", done: 1, total: 9 }));
      }
    );
    await go("/import/" + encodeURIComponent("https://www.deezer.com/playlist/123"));
    for (let i = 0; i < 200 && !started; i++) await page.waitForTimeout(50);
    check(started === 1, "account: the address of an import starts it", `${started}`);
    over = true;
    await signedOut();
    other.id = "00000000-0000-4000-8000-0000000000b1";
    other.name = "encore";
    await signInAsOther();
    await page.waitForTimeout(1000);
    check(started === 1, "account: the next person does not start the import of the one before", `${started} started`);
    check((await page.evaluate(() => location.hash)) === "#/", "account: they start on the home", await page.evaluate(() => location.hash));
    await shot("account-next");
    await ctx.close();
  },

  // Explorer opened from the menu: a mouse types at once, a phone keeps its keyboard down.
  async explorer() {
    for (const vp of [DESKTOP, PHONE]) {
      const { ctx, page, go, shot } = await open(vp);
      await go("/search");
      await page.locator("input[type=search]").waitFor();
      await page.waitForTimeout(300);
      const typing = await page.evaluate(() => document.activeElement?.type === "search");
      check(typing === (vp === DESKTOP), `explorer: ${vp === PHONE ? "a phone is shown the landing, not its keyboard" : "a mouse finds the box focused"}`, `focused: ${typing}`);
      await shot("explorer");
      await ctx.close();
    }
  },

  // Explorer from another tab is found as it was left; tapped again, its styles.
  async explorerTab() {
    for (const vp of [DESKTOP, PHONE]) {
      const { ctx, page, go, shot } = await open(vp);
      const on = vp === PHONE ? "phone" : "desktop";
      let asked = 0;
      await page.route((u) => u.pathname === "/api/search", (r) => {
        asked++;
        return r.fulfill(J({ artists: [], albums: [], playlists: [], podcasts: [], tracks: Array.from({ length: 40 }, (_, i) => song("t" + i)) }));
      });
      const tab = (label) => page.locator(vp === PHONE ? "nav.mobilenav a" : ".nav a", { hasText: label }).first().click();
      const box = page.locator("input[type=search]");
      const top = () => page.evaluate(() => document.querySelector("main").scrollTop);
      const row = page.getByText("Titre t0", { exact: true }).first();
      await tab("Explorer");
      await box.fill("daft");
      await row.waitFor();
      await page.waitForTimeout(1000); // the sources' own beat, so what follows is counted alone
      await page.evaluate(() => document.querySelector("main").scrollTo({ top: 300, behavior: "instant" }));
      await page.waitForTimeout(200);
      const [left, spent] = [await top(), asked];
      await tab("Biblio");
      await box.waitFor({ state: "detached" });
      await tab("Explorer");
      await box.waitFor();
      await page.waitForTimeout(900);
      check((await box.inputValue()) === "daft" && (await row.count()) > 0, `explorer tab ${on}: found as it was left`, await box.inputValue());
      check(left > 0 && Math.abs((await top()) - left) < 3, `explorer tab ${on}: at the same place`, `${left} -> ${await top()}`);
      check(asked === spent, `explorer tab ${on}: nothing asked again`, `${spent} -> ${asked}`);
      await shot("explorer-back");
      await tab("Explorer");
      await page.waitForTimeout(700);
      check((await box.inputValue()) === "" && !(await row.count()) && (await top()) === 0, `explorer tab ${on}: tapped again, the styles`, `${await box.inputValue()} ${await top()}`);
      check(await page.getByText("daft", { exact: true }).count(), `explorer tab ${on}: the term is kept in the recents`);
      await shot("explorer-home");
      // A linked search is the same tab: its second tap goes home too.
      await go("/search/justice");
      await row.waitFor();
      await tab("Explorer");
      await page.waitForTimeout(700);
      check((await box.inputValue()) === "" && !(await row.count()), `explorer tab ${on}: a linked search too`, await box.inputValue());
      if (vp === DESKTOP) {
        await box.fill("daft");
        await row.waitFor();
        await tab("Biblio");
        await box.waitFor({ state: "detached" });
        await page.keyboard.press("Control+k");
        await box.waitFor();
        check((await box.inputValue()) === "", "explorer tab desktop: Ctrl+K still opens an empty box", await box.inputValue());
      }
      await ctx.close();
    }
  },

  // The server is slow to find an artist's neighbours: six requests over 57 s.
  async onboardingNeighbours() {
    const { ctx, page, go, shot } = await open(PHONE);
    const items = Array.from({ length: 12 }, (_, i) => ({ id: "a" + i, deezer_id: "a" + i, name: "Artiste " + i, genres: [], liked: false }));
    const near = [0, 1].map((i) => ({ id: "n" + i, deezer_id: "n" + i, name: "Voisin " + i, genres: [], liked: false }));
    const me = await page.evaluate(() => fetch("/api/me").then((r) => r.json()));
    await page.route((u) => u.pathname === "/api/me", (r) => r.fulfill(J({ ...me, user: { ...me.user, onboarding: "artists" } })));
    await page.route((u) => u.pathname === "/api/onboarding", (r) => r.fulfill(J({ step: "artists", liked: 0, feed: { state: "ready", building: false, ready: true } })));
    await page.route((u) => u.pathname === "/api/onboarding/artists", (r) => r.fulfill(J({ items, next: null, state: "ready", building: false })));
    let asked = 0;
    let other = 0;
    let found = false;
    await page.route((u) => /^\/api\/onboarding\/artists\/.+/.test(u.pathname), (r) => {
      if (r.request().method() !== "GET") return r.fulfill(J({ liked: true, related: { state: "pending", items: [] } }));
      if (!r.request().url().includes("/a0/")) other++;
      else asked++;
      return r.fulfill(J(found ? { state: "ready", items: near } : { state: "pending", items: [] }));
    });
    await go("/onboarding/artists");
    await page.reload();
    await page.locator('[data-index="0"]').waitFor();
    await page.clock.install();
    await page.locator('[data-index="0"]').click();
    const pass = async (seconds) => {
      for (let i = 0; i < seconds; i++) {
        await page.clock.runFor(1000);
        await page.waitForTimeout(15);
      }
    };
    await pass(5);
    await page.locator('[data-index="1"]').click();
    check((await page.locator('[data-index="1"]').getAttribute("aria-pressed")) === "true", "onboarding: the screen answers while it waits");
    // Two seconds on: its poll is armed, and the tap back ends it.
    await pass(2);
    await page.locator('[data-index="1"]').click();
    const others = other;
    await pass(18);
    check(other === others, "onboarding: an artist taken back is not asked about any more", `${other - others} more`);
    found = true;
    const before = asked;
    await pass(35);
    check(await page.getByText("Voisin 0").count(), "onboarding: neighbours found after 30 s still come in", `${asked} requests`);
    check(before <= 6, "onboarding: waiting longer asks no more", `${before} requests in 25 s`);
    await shot("onboarding-neighbours");
    found = false;
    await page.getByRole("button", { name: /Artiste 4/ }).click();
    await pass(62);
    const retry = page.getByRole("button", { name: "Réessayer" });
    check((await retry.count()) === 1, "onboarding: nothing after a minute is said, with « Réessayer »", `${await retry.count()} shown`);
    await retry.first().scrollIntoViewIfNeeded({ timeout: 2000 }).catch(() => {});
    await shot("onboarding-gave-up");
    await ctx.close();
  },

  async show() {
    const { ctx, page, go, hold, toast } = await open();
    const a = ids.podcast.show;
    const real = await page.evaluate((id) => fetch("/api/podcast/" + id).then((r) => r.json()), a);
    const b = "33333333-3333-3333-3333-333333333333";
    await page.route(
      (u) => u.pathname === "/api/podcast/" + b,
      (r) => r.fulfill(J({ ...real, id: b, title: "L'autre émission", auto_archive: false }))
    );
    const toggle = await hold("PUT", (p) => /auto/.test(p));
    const post = await hold("POST", (p) => /auto/.test(p));
    await go("/podcast/" + a);
    // The show's switches live in its settings sheet, behind « … ».
    const settings = async () => {
      await page.getByRole("button", { name: "Plus d'actions", exact: true }).first().click();
      await page.getByRole("menuitem", { name: "Réglages de l'émission" }).click();
    };
    const sw = page.getByRole("switch", { name: /Archiver les nouveaux/ });
    await settings();
    await sw.click();
    check((await sw.getAttribute("aria-checked")) === "true", "show: the switch answers at once");
    await page.waitForTimeout(400);
    await go("/podcast/" + b);
    await page.getByRole("heading", { name: "L'autre émission" }).waitFor();
    const h = toggle.held.length ? toggle : post;
    await h.answer(0, { error: "boom" }, 500);
    await page.waitForTimeout(600);
    check(await page.getByRole("heading", { name: "L'autre émission" }).count(), "show: a refusal does not bring the previous show back", await toast());
    check(!(await sw.count()), "show: the sheet of the show left is gone");
    await settings();
    check(!(await sw.isDisabled()), "show: this show's own switch is free");
    await ctx.close();
  },

  async hearts() {
    for (const kind of ["album", "artist", "playlist"]) {
      const { ctx, page, go, hold, toast, shot } = await open(kind === "album" ? PHONE : DESKTOP);
      const pair = {
        album: [ids.album, String(+ids.album + 1)],
        artist: [ids.artist, String(+ids.artist + 1)],
        playlist: [ids.big, ids.small],
      }[kind];
      const fav = await hold("POST", (p) => /favorite/.test(p));
      await page.route((u) => /favorite/.test(u.pathname), (r) => (r.request().method() === "DELETE" ? void fav.held.push(r) : r.fallback()));
      if (kind === "playlist")
        // Somebody else's: one's own has no heart.
        await page.route(
          (u) => /^\/api\/playlist\/[^/]+$/.test(u.pathname),
          async (r) => {
            const got = await r.fetch();
            const j = await got.json();
            await r.fulfill(J({ ...j, playlist: { ...j.playlist, editable: false, mine: false, owned: false, role: "viewer" } }));
          }
        );
      await go(`/${kind}/${pair[0]}`);
      const heart = page.locator("button.btn-icon[aria-label='Favori'], button.btn-icon[aria-label='Suivre']").first();
      await heart.waitFor();
      await page.waitForTimeout(800);
      const was = await heart.getAttribute("aria-pressed");
      await heart.click();
      await page.waitForTimeout(150);
      const not = was === "true" ? "false" : "true";
      check((await heart.getAttribute("aria-pressed")) === not, `hearts: ${kind} answers before the network`);
      await go(`/${kind}/${pair[1]}`);
      await page.waitForTimeout(1200);
      const other = await heart.getAttribute("aria-pressed");
      await fav.arrived();
      await fav.answer(0, {});
      await page.waitForTimeout(500);
      check((await heart.getAttribute("aria-pressed")) === other, `hearts: ${kind}, the answer leaves the next page alone`);
      await heart.click();
      await fav.arrived(2);
      await fav.answer(1, { error: "boom" }, 500);
      await page.waitForTimeout(400);
      check((await heart.getAttribute("aria-pressed")) === other, `hearts: ${kind}, a refusal undoes the tap`);
      check(/n'a pas pu être mis à jour : /.test(await toast()), `hearts: ${kind}, the cause is said`, await toast());
      await shot("heart-refused-" + kind);
      await ctx.close();
    }
  },

  // A playlist the server imports first (neezer/webui/favimport.py).
  async pending() {
    for (const vp of [DESKTOP, PHONE]) {
      const w = vp.width;
      const { ctx, page, go, shot, toast } = await open(vp);
      const real = await page.evaluate((id) => fetch("/api/playlist/" + id).then((r) => r.json()), ids.small);
      const theirs = { ...real, playlist: { ...real.playlist, id: "4242", title: "Liste de Deezer", editable: false, role: "viewer", is_favorite: false } };
      await page.route((u) => u.pathname === "/api/playlist/4242", (r) => r.fulfill(J(theirs)));
      const taps = [];
      await page.route((u) => u.pathname === "/api/favorite/playlist", (r) => {
        taps.push(r.request().postDataJSON());
        return r.fulfill(J(taps.at(-1).on ? { ok: true, favorite: true, pending: true } : { ok: true, favorite: false }));
      });
      let asked = 0;
      let rows = [{ deezer_id: "4242", title: "Liste de Deezer", state: "waiting", error: null }];
      await page.route((u) => u.pathname === "/api/favorites/pending", (r) => (asked++, r.fulfill(J({ pending: rows }))));
      await page.waitForTimeout(4000);
      check(asked === 0, `pending ${w}: nothing is asked without a pending heart`);
      await go("/playlist/4242");
      const heart = page.locator("button.btn-icon[aria-label='Favori']").first();
      const lit = () => heart.getAttribute("aria-pressed");
      await heart.click();
      await page.waitForTimeout(400);
      check((await lit()) === "true", `pending ${w}: lit at once`);
      await shot("heart-importing");
      await page.reload();
      await heart.waitFor();
      await page.waitForTimeout(1000);
      check((await lit()) === "true", `pending ${w}: still lit after a reload, the server saying no`);
      await page.waitForTimeout(3500);
      check(asked >= 1 && asked <= 3, `pending ${w}: asked because the device remembers it`, String(asked));
      rows = [{ ...rows[0], state: "failed", error: "Deezer est injoignable" }];
      await page.getByText("Réessayer", { exact: true }).waitFor({ timeout: 20000 });
      check((await lit()) === "false", `pending ${w}: a failure puts it out`);
      check(/« Liste de Deezer » n'a pas pu être ajoutée à tes favoris : Deezer est injoignable/.test(await toast()), `pending ${w}: with its cause`, await toast());
      await shot("heart-import-failed");
      let before = asked;
      await page.waitForTimeout(6000);
      check(asked === before, `pending ${w}: then nothing more is asked`);
      await page.getByText("Réessayer", { exact: true }).click();
      await page.waitForTimeout(300);
      check((await lit()) === "true" && taps.length === 2 && taps[1].title === "Liste de Deezer", `pending ${w}: « Réessayer » puts it again`);
      rows = [];
      await page.getByText("est dans tes favoris").waitFor({ timeout: 30000 });
      check((await lit()) === "true", `pending ${w}: imported, it stays lit`);
      await ctx.close();
    }
  },

  async podcasts() {
    for (const vp of [DESKTOP, PHONE]) {
      const { ctx, page, go, hold, shot, toast } = await open(vp);
      const w = vp.width;
      const sub = await hold("POST", (p) => p.startsWith("/api/podcast"));
      await go("/podcasts");
      const field = page.getByPlaceholder("Nom du podcast ou lien Deezer…");
      await field.fill("https://www.deezer.com/fr/show/42");
      await field.press("Enter");
      await field.press("Enter");
      await sub.arrived();
      await page.waitForTimeout(500);
      check(sub.held.length === 1, `podcasts ${w}: one subscription for two presses`, String(sub.held.length));
      check(await page.locator("form[aria-busy=true] [role=status]").count(), `podcasts ${w}: it says it is at work`);
      const over = await page.evaluate(() => document.documentElement.scrollWidth - innerWidth);
      check(over <= 1, `podcasts ${w}: no overflow`);
      await shot("podcast-adding");
      await go("/search");
      await page.waitForTimeout(500);
      await sub.answer(0, { id: ids.podcast.show, title: "X" });
      await page.waitForTimeout(700);
      check((await page.evaluate(() => location.hash)).startsWith("#/search"), `podcasts ${w}: the answer does not pull the person away`);
      await go("/podcasts");
      await field.fill("https://www.deezer.com/fr/show/43");
      await field.press("Enter");
      await sub.arrived(2);
      await sub.answer(1, { error: "boom" }, 500);
      await page.waitForTimeout(500);
      check(/n'a pas pu être ajouté : /.test(await toast()), `podcasts ${w}: the cause of a refusal`, await toast());
      check(!(await page.locator("form[aria-busy=true]").count()) && (await field.inputValue()).includes("43"), `podcasts ${w}: the link is kept to try again`);
      await ctx.close();
    }
  },

  async studio() {
    const { ctx, page, go, hold } = await open();
    const list = await hold("GET", (p) => p === "/api/genre/candidates");
    await go("/genres");
    await list.arrived();
    await page.getByRole("tab", { name: "Là où le modèle hésite" }).click();
    await page.waitForTimeout(400);
    check(list.held.length === 2 && list.held[1].request().url().includes("sort=active"), "studio: another order chosen during a load is asked", String(list.held.length));
    if (list.held[1]) await list.answer(1, { candidates: ["n1", "n2", "n3"].map(song) });
    await page.waitForTimeout(300);
    await list.answer(0, { candidates: [song("vieux")] });
    await page.waitForTimeout(500);
    const cand = () => page.locator(".candidate").first().textContent();
    check((await cand()).includes("Titre n1"), "studio: the older list does not land on the order shown", (await cand()).trim().slice(0, 40));
    await ctx.close();
  },

  async label() {
    const { ctx, page, go, hold, toast, shot } = await open();
    const lab = await hold("POST", (p) => p === "/api/genre/label");
    await page.route((u) => u.pathname === "/api/genre/candidates", (r) => r.fulfill(J({ candidates: ["n1", "n2", "n3"].map(song) })));
    await go("/genres");
    const cand = () => page.locator(".candidate").first().textContent();
    await page.locator("button.tab", { hasText: "Étiquetage" }).click();
    await page.locator(".candidate").first().waitFor();
    await page.locator(".candidate").first().hover();
    // A refused label.
    await page.keyboard.press("1");
    await lab.arrived();
    check((await cand()).includes("Titre n2"), "studio: a label moves on at once");
    await lab.answer(0, { error: "boom" }, 500);
    await page.waitForTimeout(700);
    check((await cand()).includes("Titre n2"), "studio: a refusal moves nothing under the finger");
    check((await toast()).includes("Titre n1"), "studio: the refusal names the title", await toast());
    await shot("studio-refused");
    await page.keyboard.press("s");
    await page.waitForTimeout(300);
    check((await cand()).includes("Titre n1"), "studio: the refused title is met again");
    // « Annuler » while the label travels.
    await page.keyboard.press("1");
    await lab.arrived(2);
    await page.keyboard.press("z");
    await page.waitForTimeout(500);
    check(lab.held.length === 2, "studio: « Annuler » waits for the label it undoes", String(lab.held.length));
    await lab.answer(1, {});
    check(await lab.arrived(3), "studio: and leaves after it");
    check(lab.held[2]?.request().postDataJSON().tag === null, "studio: it clears the label");
    await ctx.close();
  },

  async training() {
    const { ctx, page, go, hold } = await open();
    const rows = Array.from({ length: 900 }, (_, i) => ({ id: "t" + i, title: "T" + i, artist: "A" + i, tag: { id: i % 2, name: i % 2 ? "Rock" : "Jazz" } }));
    const st = await page.evaluate(() => fetch("/api/genre/status").then((r) => r.json()));
    await page.route((u) => u.pathname === "/api/genre/status", (r) => r.fulfill(J({ ...st, labelled: 900, tags: [{ id: 0, name: "Jazz" }, { id: 1, name: "Rock" }], counts: { Rock: 450, Jazz: 450 } })));
    await page.route((u) => u.pathname === "/api/genre/labelled", (r) => r.fulfill(J({ labelled: rows })));
    const vec = await hold("POST", (p) => p === "/api/genre/embeddings");
    await go("/genres");
    await page.locator("button.tab", { hasText: "Modèle" }).click();
    await page.getByRole("button", { name: "Entraîner", exact: true }).click();
    check(await vec.arrived(), "training: it reads the vectors");
    await go("/library");
    await page.waitForTimeout(500);
    await vec.answer(0, { embeddings: {}, extras: {} });
    await page.waitForTimeout(1500);
    check(vec.held.length === 1, "training: leaving the studio stops the downloads", `${vec.held.length} batch(es) asked`);
    await ctx.close();
  },

  async worker() {
    const { ctx, page, go } = await open();
    let scripts = 0;
    await page.route((u) => /\/assets\/worker-.*\.js$/.test(u.pathname), (r) => (scripts++, r.abort()));
    const url = base + "/api/stream/x";
    const tracks = Array.from({ length: 6 }, (_, i) => ({ id: "m" + i, title: "Mesure " + i, url, rate: 48000, channels: 1, need: { measure: true, embed: false } }));
    const plan = await page.evaluate(() => fetch("/api/analysis/plan").then((r) => r.json()));
    await page.route((u) => u.pathname === "/api/analysis/plan", (r) => r.fulfill(J({ ...plan, todo: 6, unmeasured: 6, stale_measure: 0, where: "client" })));
    await page.route((u) => u.pathname === "/api/analysis/todo", (r) => r.fulfill(J({ version: 1, spectral_seconds: 30, tempo_seconds: 30, tracks, next: null })));
    await go("/genres");
    await page.locator("button.tab", { hasText: "Bibliothèque" }).click();
    await page.locator("button.st-btn.primary").first().click();
    let ended = false;
    for (let i = 0; i < 240 && !ended; i++) {
      await page.waitForTimeout(250);
      ended = (await page.getByText("Mesure impossible sur ce navigateur").count()) > 0;
    }
    check(ended, "worker: a measuring thread that cannot load ends the job with its cause", `${scripts} script load(s)`);
    if (!ended) {
      await page.getByRole("button", { name: /Arrêter/ }).click();
      await page.waitForTimeout(1500);
      check(!(await page.getByRole("button", { name: /Arrêter/ }).count()), "worker: « Arrêter » stops it");
    }
    await ctx.close();
  },

  // Réglages: the reads of an opening land after what was saved meanwhile.
  async settings() {
    const { ctx, page, go, hold, shot } = await open();
    const body = (hint, quota = 5) => ({ upload_quota_gb: quota, public_download: true, deezer: { enabled: true, arl_set: true, arl_source: "database", arl_hint: hint } });
    const reads = await hold("GET", (p) => p === "/api/settings");
    const saves = await hold("POST", (p) => p === "/api/settings");
    const tests = await hold("GET", (p) => p === "/api/deezer/status");
    const access = await hold("GET", (p) => p === "/api/access");
    await go("/settings/sources");
    await reads.arrived();
    await reads.answer(0, body("…old1"));
    // Two impatient « Réessayer »: the second read would land over a grant.
    await access.arrived();
    await access.answer(0, { error: "boom" }, 500);
    const again = page.locator("p[role=alert]", { hasText: "lire les accès" }).getByRole("button", { name: "Réessayer" });
    await again.click();
    await again.click();
    await page.waitForTimeout(300);
    check(access.held.length === 2, "settings: two « Réessayer » are one read of the accesses", String(access.held.length));
    for (let i = 1; i < access.held.length; i++) await access.answer(i, { me: "u", admin: true, providers: [], groups: [], users: [] });
    await tests.arrived();
    const opening = tests.held.length - 1;
    await page.locator("input[type=password], input[placeholder*=ARL i]").first().fill("a".repeat(64));
    await page.getByRole("button", { name: /Enregistrer|Vérifier/ }).first().click();
    check(await saves.arrived(), "settings: the ARL leaves");
    await saves.answer(0, body("…new2"));
    check(await tests.arrived(opening + 2), "settings: the new ARL is tested");
    await tests.answer(opening + 1, { ok: true, account: "Nouveau", admin: true });
    await page.getByText("Connecté — Nouveau").waitFor();
    await tests.answer(opening, { ok: false, reason: "arl", admin: true });
    await page.waitForTimeout(500);
    check(await page.getByText("Connecté — Nouveau").count(), "settings: the opening's verdict does not cover the new one");
    await shot("settings-arl");
    // Serveur reads the same settings again; the quota is saved before it lands.
    await go("/settings/server");
    check(await reads.arrived(2), "settings: Serveur reads them again");
    const quota = page.locator(".quota-row input").first();
    await quota.fill("40");
    await reads.answer(1, body("…old1"));
    await page.waitForTimeout(500);
    check((await quota.inputValue()) === "40", "settings: a quota being typed stays", await quota.inputValue());
    await ctx.close();
  },

  async onboarding() {
    const { ctx, page, go } = await open();
    const running = { running: true, state: "running", linked: true };
    const options = { imports: [], deezer: { available: true, can_link: true, account: running }, youtube: { available: false, reason: "absent" } };
    const me = await page.evaluate(() => fetch("/api/me").then((r) => r.json()));
    await page.route((u) => u.pathname === "/api/me", (r) => r.fulfill(J({ ...me, user: { ...me.user, onboarding: "account" } })));
    await page.route((u) => u.pathname === "/api/onboarding", (r) => r.fulfill(J({ step: "account", liked: 5 })));
    const held = [];
    let asked = 0;
    let holding = false;
    await page.route(
      (u) => u.pathname === "/api/onboarding/account/options",
      (r) => (asked++, holding ? void held.push(r) : r.fulfill(J(options)))
    );
    await go("/onboarding/accounts");
    await page.reload();
    await page.waitForSelector(".account");
    for (let i = 0; i < 100 && asked < 2; i++) await page.waitForTimeout(100);
    check(asked >= 2, "onboarding: a running import is followed");
    holding = true;
    for (let i = 0; i < 100 && !held.length; i++) await page.waitForTimeout(50);
    await go("/onboarding/artists");
    await page.waitForSelector(".account", { state: "detached" });
    holding = false;
    await held[0].fulfill(J(options));
    const before = asked;
    await page.waitForTimeout(5000);
    check(asked === before, "onboarding: the import's poll ends with the step", `${asked - before} request(s) in 5 s afterwards`);
    await ctx.close();
  },

  // A heart tapped while the list is read again: the answer left
  // before it and says the opposite.
  async onboardingHearts() {
    for (const vp of [PHONE, DESKTOP]) {
      const { ctx, page, go, hold, shot } = await open(vp);
      const items = Array.from({ length: 12 }, (_, i) => ({ id: "a" + i, deezer_id: "a" + i, name: "Artiste " + i, genres: [], liked: i === 0 }));
      const me = await page.evaluate(() => fetch("/api/me").then((r) => r.json()));
      await page.route((u) => u.pathname === "/api/me", (r) => r.fulfill(J({ ...me, user: { ...me.user, onboarding: "artists" } })));
      const feed = { state: "ready", building: false, ready: true };
      await page.route((u) => u.pathname === "/api/onboarding", (r) => r.fulfill(J({ step: "artists", liked: 1, feed })));
      await page.route((u) => u.pathname === "/api/onboarding/artists", (r) =>
        r.request().method() === "GET" ? r.fulfill(J({ items, next: null, state: "ready", building: false })) : r.fallback()
      );
      await page.route((u) => /^\/api\/onboarding\/artists\/.+/.test(u.pathname), (r) =>
        r.fulfill(J({ liked: r.request().method() !== "DELETE", related: { state: "none", items: [] } }))
      );
      await go("/onboarding/artists");
      await page.reload();
      const tile = (i) => page.locator(`[data-index="${i}"]`);
      const pressed = (i) => tile(i).getAttribute("aria-pressed");
      const count = async () => (await page.locator(".count").first().textContent()).trim();
await tile(0).waitFor();
      await page.waitForFunction(() => Object.keys(sessionStorage).some((k) => sessionStorage.getItem(k).includes("Artiste 11")));
      // The next visit paints the kept tiles while the list is read again.
      const list = await hold("GET", (p) => p === "/api/onboarding/artists");
      await page.reload();
      await list.arrived();
      await tile(1).waitFor();
      for (const i of [1, 2, 0]) await tile(i).click();
      await page.waitForTimeout(500);
      await list.answer(0, { items, next: null, state: "ready", building: false });
      await page.waitForTimeout(500);
      check((await pressed(0)) === "false", "onboarding: an artist removed during the read stays removed", await pressed(0));
      check((await pressed(1)) === "true" && (await pressed(2)) === "true", "onboarding: the ones kept stay kept");
      check((await count()).startsWith("2 "), "onboarding: the count follows the taps", await count());
      await shot("onboarding-hearts");
      await ctx.close();
    }
  },
};

for (const [name, run] of Object.entries(cases)) {
  if (only && only !== name) continue;
  try {
    await run();
  } catch (e) {
    check(false, `${name}: ran to its end`, String(e?.message || e).slice(0, 400));
  }
}
await browser.close();
await stop();
console.log(`${state.checked - state.failed}/${state.checked} ok`);
process.exit(state.failed ? 1 : 0);
