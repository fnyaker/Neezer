#!/usr/bin/env node
// The screens, held to one another: what a phone shows first, one action row,
// one title scale, one card, one back button, nothing that jumps.
//
//   npm run build && node test/layout/run.mjs        (DIST=… for another build)
//
// Every number is a position, a size, a contrast or a count, never a time.
import { loadPlaywright, startServer, login, checker, silence } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer([
  "--tracks", "1200", "--playlists", "12", "--favorites", "400", "--big-playlist", "600",
  "--podcasts", "--member-playlist", "--admin-users", "4", "--admin-invites", "2",
]);
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const { check, state } = checker();
const WAV = silence(200);

async function open(size, theme = "encre") {
  const phone = size[0] <= 640;
  const ctx = await browser.newContext({ viewport: { width: size[0], height: size[1] }, isMobile: phone, hasTouch: phone });
  await ctx.route((u) => /(^|\.)(dzcdn\.net|deezer\.com)$/.test(u.hostname), (r) => r.abort());
  await ctx.route(/\/api\/stream\//, (r) =>
    r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  await ctx.addInitScript((t) => localStorage.setItem("ui.theme", JSON.stringify(t)), theme);
  const page = await ctx.newPage();
  await login(page, base);
  await page.reload();
  const go = async (hash, ready) => {
    await page.goto(`${base}/app/#${hash}`);
    await page.locator(ready).first().waitFor({ timeout: 30000 });
    await page.waitForTimeout(500); // the page's entrance (200 ms) is over
  };
  return { ctx, page, go };
}

/** A step that cannot run (a selector gone) is one failed check, not the end. */
async function step(name, fn) {
  try {
    await fn();
  } catch (e) {
    check(false, `${name}: ${String(e.message).split("\n")[0]}`);
  }
}

const contrastOf = (page, selector) =>
  page.evaluate((sel) => {
    const el = [...document.querySelectorAll(sel)].find((e) => e.getClientRects().length);
    if (!el) return null;
    const cv = document.createElement("canvas").getContext("2d", { willReadFrequently: true });
    const rgba = (c) => {
      cv.clearRect(0, 0, 1, 1);
      cv.fillStyle = c;
      cv.fillRect(0, 0, 1, 1);
      const d = cv.getImageData(0, 0, 1, 1).data;
      return [d[0], d[1], d[2], d[3] / 255];
    };
    const over = (a, b) => [0, 1, 2].map((i) => a[i] * a[3] + b[i] * (1 - a[3])).concat(1);
    const chain = [];
    let alpha = 1;
    for (let e = el; e; e = e.parentElement) {
      const s = getComputedStyle(e);
      chain.push(rgba(s.backgroundColor));
      alpha *= Number(s.opacity);
    }
    const bg = chain.reverse().reduce((b, c) => over(c, b), [255, 255, 255, 1]);
    const ink = rgba(getComputedStyle(el).color);
    ink[3] *= alpha;
    const lum = (c) =>
      [0.2126, 0.7152, 0.0722].reduce((s, k, i) => {
        const v = c[i] / 255;
        return s + k * (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
      }, 0);
    const [a, b] = [lum(over(ink, bg)), lum(bg)].sort((x, y) => y - x);
    return Math.round(((a + 0.05) / (b + 0.05)) * 100) / 100;
  }, selector);

const LISTS = [
  ["library", "/library/favorites", ".row.track"],
  ["playlist", `/playlist/${ids.big}`, ".row.track"],
  ["shared playlist", `/playlist/${ids.member.id}`, ".row.track"],
  ["album", `/album/${ids.album}`, ".row.track"],
  ["show", `/podcast/${ids.podcast.show}`, ".episodes li"],
];

console.log("\n-- 360x740, something playing: the music is on the first screen");
{
  const { ctx, page, go } = await open([360, 740]);
  await go(`/playlist/${ids.small}`, ".row.track");
  await page.locator('main .btn-primary:has-text("Lire")').first().click();
  await page.locator("footer.player .now").waitFor();
  for (const [name, hash, row] of LISTS)
    await step(name, async () => {
      await go(hash, row);
      const m = await page.evaluate((sel) => {
        const box = (e) => e && e.getBoundingClientRect();
        const acts = box(document.querySelector("main .actions"));
        const first = box([...document.querySelectorAll("main " + sel)].find((e) => e.getClientRects().length));
        return { bottom: Math.round(first.top + 44), mini: Math.round(box(document.querySelector("footer.player")).top), row: acts && Math.round(acts.height) };
      }, row);
      check(m.bottom <= m.mini, `${name}: the first row is above the mini player (${m.bottom} for ${m.mini})`);
      check(m.row !== null && m.row <= 48, `${name}: the actions are one line (${m.row} px)`);
    });
  // The system's text at 130 %: still one line, no word cut in half.
  for (const [name, hash, row] of LISTS)
    await step(`${name} at 130 %`, async () => {
      await go(hash, row);
      await page.evaluate(() => {
        const row = document.querySelector("main .actions");
        const sized = [row, ...row.querySelectorAll("*")].map((e) => [e, parseFloat(getComputedStyle(e).fontSize)]);
        for (const [e, px] of sized) e.style.fontSize = `${px * 1.3}px`;
        row.style.width = `${row.clientWidth - 1}px`; // the observer measures again
      });
      await page.waitForTimeout(200);
      const m = await page.evaluate(() => {
        const row = document.querySelector("main .actions");
        const second = row.querySelector(".second");
        const word = second?.querySelector(".fit > span");
        return {
          h: Math.round(row.getBoundingClientRect().height),
          over: row.scrollWidth - row.clientWidth,
          wide: second && !word.offsetWidth ? Math.round(second.getBoundingClientRect().width) : 44,
          cut: word?.offsetWidth ? word.scrollWidth > second.clientWidth : false,
        };
      });
      check(m.h <= 48 && m.over <= 0 && m.wide === 44 && !m.cut, `${name} at 130 %: one line, whole words or a round glyph (${JSON.stringify(m)})`);
    });
  await step("show settings", async () => {
    check((await page.locator("main .tr-switch, main .auto").count()) === 0, "show: no setting stands in the page");
    await page.locator("main .actions .more").click();
    await page.getByRole("menuitem", { name: "Réglages de l'émission" }).click();
    const sheet = page.locator('[role="dialog"][aria-label="Réglages de l\'émission"]');
    await sheet.locator(".tr-switch").waitFor();
    check((await sheet.locator('[role="switch"]').count()) === 2 && (await sheet.locator("select").count()) >= 2, "show: archiving, transcription, language and catch-up are in the sheet");
    await page.keyboard.press("Escape");
    await sheet.waitFor({ state: "detached" });
  });
  await ctx.close();
}

console.log("\n-- an album being downloaded says how far, then that it is here");
{
  const { ctx, page, go } = await open([412, 915]);
  await step("download", async () => {
    await go(`/album/${ids.album}`, ".row.track");
    const total = await page.locator(".row.track").count();
    let release;
    const gate = new Promise((r) => (release = r));
    let asked = 0;
    await ctx.route(/\/api\/stream\//, async (r) => {
      if (++asked > 1) await gate;
      await r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav" } });
    });
    const button = page.locator('main .actions button[aria-label^="Télécharger l\'album"]');
    await button.click();
    await page.locator(`main .actions button[aria-label$="1 sur ${total}"]`).waitFor({ timeout: 30000 });
    check((await button.innerText()).trim() === `1/${total}`, `the button counts (« ${(await button.innerText()).trim()} »)`);
    release();
    await page.locator("main .actions .dl.done").waitFor({ timeout: 30000 });
    check(true, "then says it is downloaded");
  });
  await ctx.close();
}

console.log("\n-- 412x915: titles, tabs, back, gaps");
{
  const { ctx, page, go } = await open([412, 915]);
  await step("rows", async () => {
    await go("/library/favorites", ".row.track");
    const w = await page.evaluate(() => {
      const row = document.querySelector("main .row.track");
      return Math.round(row.querySelector(".titles").getBoundingClientRect().right - row.querySelector(".meta").getBoundingClientRect().left);
    });
    check(w >= 190, `library: a title has ${w} px of 412`);
    const gap = await page.evaluate(() => {
      const a = document.querySelector("main .counts").getBoundingClientRect().bottom;
      return Math.round(document.querySelector("main .library-nav").getBoundingClientRect().top - a);
    });
    check(gap >= 8, `library: ${gap} px between the counts and the sections`);
    check((await page.locator(".library-nav .gone").count()) === 0, "library: nothing covers the tabs");
  });
  const sizes = {};
  const PAGES = [
    ["podcasts", "/podcasts", "main h1"],
    ["genres", "/genres", "main h1"],
    ["settings", "/settings/downloads", "main h1"],
    ["library", "/library/favorites", "main h1"],
    ["import", "/import", "main h1"],
    ["recap", "/recap", "main h1"],
    ["releases", "/releases", "main h1"],
  ];
  for (const [name, hash, h1] of PAGES)
    await step(name, async () => {
      await go(hash, h1);
      sizes[name] = await page.locator(h1).first().evaluate((e) => parseFloat(getComputedStyle(e).fontSize));
    });
  check(new Set(Object.values(sizes)).size === 1, `a page's title is one size (${JSON.stringify(sizes)})`);
  for (const hash of ["/credits/Artiste%201", "/import", "/recap", "/genres", "/releases", "/releases/artists", "/releases/discovery"])
    await step(hash, async () => {
      await go(hash, ".topbar");
      check((await page.locator(".topbar .back").count()) === 1, `${hash}: Retour is in the top bar`);
      check((await page.locator('main .banner button[aria-label^="Retour"], main .head button[aria-label="Retour"]').count()) === 0, `${hash}: and nowhere else`);
    });
  await step("genres", async () => {
    await go("/genres", "main h1");
    const x = await page.locator("main h1").first().evaluate((e) => Math.round(e.getBoundingClientRect().left));
    check(x === 20, `genres: the page starts at the shell's margin (${x} px)`);
    await page.locator("nav.tabs button", { hasText: "Arbre" }).click();
    await page.locator(".card.tree").waitFor();
    const pad = await page.locator(".card.tree").evaluate((e) => parseFloat(getComputedStyle(e).paddingLeft));
    check(pad >= 14, `genres: the tree has its card's padding (${pad} px)`);
  });
  await step("sections", async () => {
    await go(`/artist/${ids.artist}`, "main h2.section-title");
    const gaps = await page.evaluate(() =>
      [...document.querySelectorAll("main h2.section-title")].map((h) => Math.round(h.nextElementSibling.getBoundingClientRect().top - h.getBoundingClientRect().bottom))
    );
    check(gaps.every((g) => g >= 10), `artist: a section's title is off its cards (${gaps})`);
  });
  await step("explorer", async () => {
    await go("/search", ".topbar");
    check((await page.locator(".topbar .here:visible").count()) === 1, "explorer: the top bar carries the page's name");
    const [t, b] = await page.evaluate(() => [document.querySelector("#explorer-styles-title"), document.querySelector(".allbtn")].map((e) => { const r = e.getBoundingClientRect(); return r.top + r.height / 2; }));
    check(Math.abs(t - b) <= 6, `explorer: the stations' door is on its title's line (${Math.round(Math.abs(t - b))} px apart)`);
  });
  await step("invite", async () => {
    await go("/settings/users", "main h1");
    await page.getByRole("button", { name: /Inviter/ }).first().click();
    await page.locator("#invite-ttl-label").waitFor();
    const g = await page.evaluate(() => Math.round(document.querySelector("#invite-ttl-label").getBoundingClientRect().top - document.querySelector(".note-wrap").getBoundingClientRect().bottom));
    check(g >= 16, `invite: ${g} px over « Durée de validité »`);
  });
  await ctx.close();
}

console.log("\n-- Réglages: one card, one switch, and nothing that moves while it loads");
for (const size of [[412, 915], [1280, 800]]) {
  const { ctx, page } = await open(size);
  // The answers land one after the other, as on a slow link.
  let n = 0;
  await ctx.route(/\/api\//, async (r) => {
    await new Promise((s) => setTimeout(s, 150 + 130 * (n++ % 6)));
    await r.continue().catch(() => {});
  });
  const radii = new Set();
  for (const tab of ["sources", "server", "account", "discovery", "playback", "viz", "downloads", "lan"])
    await step(tab, async () => {
      await page.goto("about:blank");
      await page.addInitScript(() => {
        window.__cls = 0;
        new PerformanceObserver((l) => l.getEntries().forEach((e) => (window.__cls += e.value))).observe({ type: "layout-shift", buffered: true });
      });
      await page.goto(`${base}/app/#/settings/${tab}`);
      await page.locator("main .settings .card").first().waitFor({ timeout: 30000 });
      await page.waitForLoadState("networkidle").catch(() => {});
      await page.waitForTimeout(700);
      const m = await page.evaluate(() => ({
        cls: Math.round(window.__cls * 1000) / 1000,
        radii: [...document.querySelectorAll(".settings .card")].map((e) => getComputedStyle(e).borderTopLeftRadius),
        boxes: [...document.querySelectorAll('.settings .card input[type="checkbox"]')].filter((e) => getComputedStyle(e).appearance !== "none").length,
      }));
      m.radii.forEach((r) => radii.add(r));
      check(m.cls <= 0.05, `${size[0]} ${tab}: layout shift ${m.cls}`);
      // « Tout recommencer » and a picked list qualify an action: they are not settings.
      const allowed = tab === "server" ? 2 : 0;
      check(m.boxes <= allowed, `${size[0]} ${tab}: ${m.boxes} raw checkbox(es)`);
    });
  check(radii.size === 1, `${size[0]}: every card has the same corner (${[...radii]})`);
  await ctx.close();
}

console.log("\n-- 1280x800: the users' table reads whole");
{
  const { ctx, page, go } = await open([1280, 800], "papier");
  await step("users", async () => {
    await go("/settings/users", "thead th");
    const cut = await page.evaluate(() => [...document.querySelectorAll("thead th")].filter((t) => t.scrollWidth > t.clientWidth + 1).map((t) => t.textContent));
    check(!cut.length, `no heading is cut (${cut})`);
  });
  await ctx.close();
}

for (const theme of ["encre", "papier", "pochette"]) {
  console.log(`\n-- contrast, ${theme}`);
  const { ctx, page, go } = await open([1280, 800], theme);
  await step("contrast", async () => {
    await go("/settings/sources", ".settings .src .q");
    await page.waitForTimeout(400);
    for (const [name, sel] of [["quality label", ".settings .src .q"], ["lossless label", ".settings .src .q.ll"], ["ARL state", ".settings .arl-src"], ["refusal", ".settings .src .st.warn"]]) {
      const c = await contrastOf(page, sel);
      if (c !== null) check(c >= 4.5, `${name}: ${c}:1`);
    }
    await go("/library/favorites", ".row.track");
    const feat = await page.evaluate(() => {
      const s = [...document.querySelectorAll(".row.track .sep")].find((e) => e.textContent.includes("feat"));
      if (s) s.dataset.feat = "1";
      return !!s;
    });
    if (feat) check((await contrastOf(page, "[data-feat]")) >= 4.5, `« feat. »: ${await contrastOf(page, "[data-feat]")}:1`);
    await go("/genres", "main h1");
    // The count is drawn only once something is tagged: the same element, put there.
    const c = await page.evaluate(() => {
      const tab = document.querySelector("nav.tabs .tab");
      const cls = [...tab.classList].find((x) => x.startsWith("svelte-"));
      const p = document.createElement("span");
      p.className = `pill ${cls} probe`;
      p.textContent = "12";
      tab.append(p);
      return true;
    });
    if (c) check((await contrastOf(page, ".pill.probe")) >= 4.5, `genres counter: ${await contrastOf(page, ".pill.probe")}:1`);
  });
  await ctx.close();
}

await browser.close();
await stop();
console.log(state.failed ? `\n${state.failed} check(s) failed` : "\nall good");
process.exit(state.failed ? 1 : 0);
