#!/usr/bin/env node
// A playlist's own gestures, on the built SPA and a real server, as a person
// meets them: a right-click on a desktop, a long press on a phone.
//
//   · « Retirer de la playlist » from a title's menu, in the list's order and in
//     a sorted one, and « Annuler » puts it back exactly where it was;
//   · no such entry on a playlist the person only reads;
//   · a recommended title is a title: whole menu, played by a tap, its « + »
//     adds it to THIS playlist;
//   · « Mélanger l'ordre des titres »: one request, the page shows the stored
//     order, « Annuler » gives the former one back;
//   · the playlist goes on where it was left, from the page and from a card,
//     and « Depuis le début » starts it again. The way there costs one PUT;
//   · a title already there has a yellow box that still adds it;
//   · « Quitter la playlist » asks first, from the people's sheet too.
//
//   npm run build && node test/playlist/run.mjs        (SHOTS=<dir> keeps pictures)
import { mkdirSync } from "node:fs";
import { join } from "node:path";
import { checker, deezerHost, login, loadPlaywright, pathOn, silence, startServer } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer(["--member-playlist"]);
const SHOTS = process.env.SHOTS || null;
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const WAV = silence(300);
const { check, state } = checker();
const browser = await chromium.launch();
const WAIT = 60000; // a ceiling for a loaded machine, never a budget

async function run(width, height, phone) {
  const tag = phone ? "phone" : "desktop";
  let ctx, page;
  const seen = []; // what is written to a playlist
  // A device of its own: nothing of what another one keeps.
  const device = async () => {
    await ctx?.close();
    ctx = await browser.newContext(
      phone
        ? { viewport: { width, height }, deviceScaleFactor: 2, isMobile: true, hasTouch: true }
        : { viewport: { width, height } }
    );
    ctx.setDefaultTimeout(WAIT);
    await ctx.route(deezerHost, (r) => r.abort());
    // An archived file, as the server sends it: by ranges, so it can be sought.
    await ctx.route(pathOn("/api/stream/"), (r) => {
      const from = +(/bytes=(\d+)/.exec(r.request().headers().range || "")?.[1] || 0);
      r.fulfill({
        status: 206,
        body: WAV.subarray(from),
        headers: {
          "Content-Type": "audio/wav",
          "Accept-Ranges": "bytes",
          "Content-Range": `bytes ${from}-${WAV.length - 1}/${WAV.length}`,
        },
      });
    });
    // The player's elements are never in the page: they are met as they are made.
    await ctx.addInitScript(() => {
      const Native = window.Audio;
      window.__els = [];
      window.Audio = function (...a) {
        const el = new Native(...a);
        window.__els.push(el);
        return el;
      };
      window.Audio.prototype = Native.prototype;
    });
    page = await ctx.newPage();
    page.on("pageerror", (e) => check(false, `${tag}: no page error`, e.message));
    page.on("request", (r) => {
      const u = new URL(r.url());
      if (u.pathname.startsWith("/api/playlist/") && r.method() !== "GET")
        seen.push({ method: r.method(), what: u.pathname.split("/").pop(), body: r.postDataJSON() });
    });
    await login(page, base);
  };
  await device();

  const api = (path, method = "GET", body = null) =>
    page.evaluate(
      async ([p, m, b]) => {
        const r = await fetch("/api" + p, {
          method: m,
          headers: { "Content-Type": "application/json" },
          body: b ? JSON.stringify(b) : undefined,
        });
        return r.json();
      },
      [path, method, body]
    );
  // Titles told apart by their name, which is what the page shows.
  const every = (await api("/playlist/" + ids.big)).tracks;
  const all = [...new Map(every.map((t) => [t.title, t])).values()];
  const make = async (name, tracks) => {
    const r = await api("/playlists", "POST", { title: name, tracks: tracks.map((t) => t.id) });
    return r.id || r.playlist?.id;
  };
  const stored = async (id) => (await api("/playlist/" + id)).tracks.map((t) => t.title);

  // The suggestions are the server's own business: the bench gives it some.
  const suggested = all.slice(40, 46);
  await ctx.route(/\/api\/playlist\/[^/]+\/recommendations/, (r) =>
    r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ tracks: suggested }) })
  );
  const writes = (what) => seen.filter((r) => r.what === what);

  const open = async (id) => {
    await page.goto("about:blank");
    await page.goto(`${base}/app/#/playlist/${id}`);
    await page.locator("main .actions .btn-primary").first().waitFor();
    await page.locator("main .vrow .titles").first().waitFor();
  };
  const row = (title) => page.locator("main .vrow", { has: page.getByText(title, { exact: true }) }).first();
  const menuOf = async (title) => {
    // The WebView's long press arrives as the same event as a right-click.
    if (phone) await row(title).locator(".track").dispatchEvent("contextmenu", { clientX: 120, clientY: 300 });
    else await row(title).locator(".titles").click({ button: "right" });
    await page.locator(".menu[role=menu]").waitFor();
    return page.locator(".menu[role=menu] [role=menuitem]").allInnerTexts();
  };
  const pick = async (label) => {
    await page.getByRole("menuitem", { name: label, exact: true }).click();
    await page.locator(".menu[role=menu]").waitFor({ state: "detached" });
  };
  const shown = () => page.locator("main .list:not(.recs .list) .vrow .t").allInnerTexts().then((l) => l.map((t) => t.trim()));
  const until = async (fn, what) => {
    const end = Date.now() + WAIT;
    for (;;) {
      const v = await fn();
      if (v || Date.now() > end) return check(!!v, `${tag}: ${what}`);
      await page.waitForTimeout(100);
    }
  };
  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
  const undo = () => page.getByRole("button", { name: "Annuler", exact: true }).last().click();
  const shot = (name) => SHOTS && page.screenshot({ path: join(SHOTS, `${tag}-${name}.png`) });

  // -- « Retirer de la playlist » ---------------------------------------------
  const titles = all.slice(0, 8);
  const names = titles.map((t) => t.title);
  const mine = await make(`Voiture ${tag}`, titles);
  await open(mine);
  const items = await menuOf(names[2]);
  check(items.includes("Retirer de la playlist"), `${tag}: a title's menu takes it out of the playlist`, items.join(" / "));
  await shot("menu");
  await pick("Retirer de la playlist");
  await until(async () => same(await stored(mine), names.filter((_, i) => i !== 2)), "the title left the stored list");
  check(!(await shown()).includes(names[2]), `${tag}: and the page`);
  await undo();
  await until(async () => same(await stored(mine), names), "« Annuler » puts it back at its place");
  await until(async () => same(await shown(), names), "on the page too");

  // A sorted view: the row is the same title, its place is the list's own.
  await page.locator("main .toolbar select, main .toolbar [aria-haspopup]").first().waitFor();
  const sort = page.locator("main .toolbar select").first();
  if (await sort.count()) {
    await sort.selectOption("title");
    const sorted = await shown();
    await menuOf(sorted[0]);
    await pick("Retirer de la playlist");
    await until(async () => same(await stored(mine), names.filter((n) => n !== sorted[0])), "in a sorted view, that very title leaves");
    await undo();
    await until(async () => same(await stored(mine), names), "and comes back to its place in the list");
    await sort.selectOption("default");
  }

  // -- a recommended title is a title -----------------------------------------
  const rec = suggested[1].title;
  await row(rec).scrollIntoViewIfNeeded();
  await shot("suggestions");
  const recMenu = await menuOf(rec);
  const whole = ["Lire ensuite", "Ajouter à la file", "Ajouter à une playlist…", "Télécharger", "Partager…", "Lancer la radio", "Aller à l'album"];
  check(whole.every((x) => recMenu.includes(x)) && !recMenu.includes("Retirer de la playlist"), `${tag}: a suggestion has the whole menu`, recMenu.join(" / "));
  await page.keyboard.press("Escape");
  await page.locator(".menu[role=menu]").waitFor({ state: "detached" });
  await row(rec).locator(".meta .t").click();
  await until(() => page.locator("main .recs .track.active", { hasText: rec }).count(), "a tap on a suggestion plays it");
  await row(suggested[2].title).getByRole("button", { name: "Ajouter à la playlist" }).click();
  await until(async () => (await stored(mine)).at(-1) === suggested[2].title, "its « + » adds it to this playlist");
  check((await page.locator("main .recs .vrow").count()) === suggested.length - 1, `${tag}: and it leaves the suggestions`);

  // -- adding: a title already there has a yellow box, and it still adds -------
  const box = (el) =>
    el.evaluate((e) => {
      const probe = document.createElement("i");
      const read = (v) => ((probe.style.color = `var(${v})`), getComputedStyle(probe).color);
      document.body.append(probe);
      const [have, accent] = [read("--have"), read("--ac")];
      probe.remove();
      // The box settles at the end of its transition.
      const bg = getComputedStyle(e).backgroundColor;
      return bg === have ? "yellow" : bg === accent ? "accent" : "plain";
    });
  const held = (await stored(mine)).filter((t) => t === names[0]).length;
  await menuOf(names[0]);
  await pick("Ajouter à une playlist…");
  const picker = page.getByRole("dialog", { name: "Ajouter à une playlist" });
  await picker.getByLabel("Filtrer les playlists").fill(`Voiture ${tag}`);
  const target = picker.getByRole("checkbox").first();
  await until(async () => (await box(target.locator(".box"))) === "yellow", "the picker's box is yellow on a list that holds the title");
  await shot("picker-held");
  check((await target.getAttribute("aria-checked")) === "false" && (await target.isEnabled()), `${tag}: and can still be ticked`);
  await target.click();
  await until(async () => (await box(target.locator(".box"))) === "accent", "ticked, it is the accent's");
  await until(async () => (await stored(mine)).filter((t) => t === names[0]).length === held + 1, "the title is there once more");
  await picker.getByRole("button", { name: "Terminé" }).click();

  await open(mine);
  if (phone) {
    await page.locator("main .actions .more").first().click();
    await pick("Ajouter des titres");
  } else await page.locator("main .actions").getByRole("button", { name: "Ajouter des titres" }).click();
  const adding = page.getByRole("dialog", { name: "Ajouter des titres" });
  // Search asks the catalogue, out of reach here: it answers the list's own title.
  const rows = (await (await page.request.get(`${base}/api/playlist/${mine}`)).json()).tracks;
  await page.route(pathOn("/api/search"), (r) => r.fulfill({ json: { tracks: rows.filter((t) => t.title === names[1]) } }));
  await adding.getByLabel("Rechercher un titre").fill(names[1]);
  const known = adding.getByRole("checkbox", { name: `Ajouter « ${names[1]} » (déjà dans la playlist)`, exact: true }).first();
  await known.waitFor();
  check((await box(known)) === "yellow" && (await known.isEnabled()), `${tag}: « Ajouter des titres » shows it the same way`);
  await shot("add-held");
  await known.click();
  await until(async () => (await stored(mine)).filter((t) => t === names[1]).length === 2, "and adds it again");
  await page.keyboard.press("Escape");
  await adding.waitFor({ state: "detached" });

  // -- the order shuffled for good --------------------------------------------
  const before = await stored(mine);
  await page.locator("main .actions .more").first().click();
  await pick("Mélanger l'ordre des titres");
  await until(async () => !same(await stored(mine), before), "the stored order is another one");
  await until(async () => same(await shown().then((l) => l.slice(0, before.length)), await stored(mine)), "the page shows it");
  check(writes("shuffle").length === 1 && writes("order").length === 0, `${tag}: one request`, `${writes("shuffle").length}`);
  await shot("shuffled");
  await undo();
  await until(async () => same(await stored(mine), before), "« Annuler » gives the exact order back");
  await until(async () => same(await shown().then((l) => l.slice(0, before.length)), before), "on the page too");

  // -- where it was left -------------------------------------------------------
  const played = () => page.evaluate(() => {
    const el = window.__els.find((a) => a.src && !a.paused);
    return el ? el.currentTime : -1;
  });
  const car = await make(`Trajet ${tag}`, titles);
  await open(car);
  check((await page.getByText("Depuis le début").count()) === 0, `${tag}: no line on a playlist never begun`);
  await row(names[3]).locator(".meta .t").click();
  await until(async () => (await played()) >= 0, "a title of the playlist plays");
  await page.evaluate(() => {
    const el = window.__els.find((a) => a.src && !a.paused);
    el.currentTime = 95;
  });
  await until(async () => (await played()) > 95, "it is well into it");
  seen.length = 0;
  await page.keyboard.press("Escape");
  await page.locator("main .actions .btn-primary").first().click();
  await until(() => writes("resume").length === 1, "a pause that lasts says where, in one request");
  const said = writes("resume")[0]?.body;
  check(said?.id === titles[3].id && said?.place === 3 && said?.position >= 95, `${tag}: that title, that place, that second`, JSON.stringify(said));

  await device();
  await open(car);
  const line = page.locator("main .left");
  await line.waitFor();
  check((await line.innerText()).includes(names[3]), `${tag}: the page says where it goes on`, (await line.innerText()).replace(/\n/g, " · "));
  check(/Reprendre/.test(await page.locator("main .actions .btn-primary").first().innerText()), `${tag}: on a button that says so`);
  await shot("resume");
  await page.locator("main .actions .btn-primary").first().click();
  await until(() => page.locator("main .list .track.active", { hasText: names[3] }).count(), "« Reprendre » plays that title");
  await until(async () => (await page.evaluate(() => {
    const k = Object.keys(localStorage).find((x) => /player\.pos/.test(x));
    return k ? JSON.parse(localStorage.getItem(k)).t : -1;
  })) >= 95, "from that second");
  await shot("resumed");
  await page.getByRole("button", { name: "Depuis le début" }).click();
  await until(() => page.locator("main .list .track.active", { hasText: names[0] }).count(), "« Depuis le début » is one tap away");

  // -- a shared list: leaving it asks first, wherever it is asked from ---------
  await open(ids.member.id);
  await page.locator(".members-stack").click();
  const people = page.getByRole("dialog", { name: "Collaborateurs" });
  await people.waitFor();
  await shot("people");
  const cut = await people.locator(".nm").evaluateAll((els) => els.filter((e) => e.scrollWidth > e.clientWidth).map((e) => e.textContent));
  check(!cut.length, `${tag}: every collaborator's name is whole`, cut.join(", "));
  const wrote = seen.length;
  await people.getByRole("button", { name: "Quitter la playlist" }).click();
  const ask = page.getByRole("alertdialog");
  await ask.waitFor();
  await page.keyboard.press("Escape");
  await ask.waitFor({ state: "detached" });
  check(seen.length === wrote && (await people.isVisible()), `${tag}: « Quitter » asks first, and Échap answers the question alone`);
  await page.keyboard.press("Escape");
  await people.waitFor({ state: "detached" });
  // « A feat. B » stands on one line: the finger's padding under a name had
  // pushed what follows it 9 px down.
  const off = await page.locator("main .list .anames, main .anames").evaluateAll((els) => {
    const box = (n) => { const r = document.createRange(); r.selectNodeContents(n); return r.getBoundingClientRect(); };
    return els.filter((e) => e.querySelector(".sep")).map((e) => Math.abs(box(e.querySelector(".one")).bottom - box(e.querySelector(".sep")).bottom));
  });
  check(off.length > 0 && off.every((d) => d < 1.5), `${tag}: « feat. » stands on the artist's own line`, off.join(", "));

  // -- a playlist the person only reads ---------------------------------------
  await ctx.route(new RegExp(`/api/playlist/${mine}$`), async (r) => {
    const res = await r.fetch();
    const body = await res.json();
    Object.assign(body.playlist, { editable: false, can_manage: false, role: "viewer" });
    await r.fulfill({ response: res, json: body });
  });
  await open(mine);
  const reader = await menuOf(before[2]);
  check(reader.includes("Lire ensuite") && !reader.includes("Retirer de la playlist"), `${tag}: nothing to take out of a list one only reads`);
  await page.keyboard.press("Escape");
  await page.locator("main .actions .more").first().click();
  const more = await page.locator(".menu[role=menu] [role=menuitem]").allInnerTexts();
  check(!more.includes("Mélanger l'ordre des titres"), `${tag}: nor an order to change`);
  await ctx.close();
}

try {
  await run(1280, 900, false);
  await run(390, 844, true);
} finally {
  await browser.close();
  await stop();
}
console.log(state.failed ? `\n${state.failed} check(s) FAILED` : `\nall ${state.checked} playlist checks passed`);
process.exit(state.failed ? 1 : 0);
