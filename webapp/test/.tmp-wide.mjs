// Throwaway look at the wide YouTube search button (not committed).
import { loadPlaywright, startServer, stopServer, login } from "./harness.mjs";
const OUT = process.env.SHOTS;
const pw = await loadPlaywright();
const srv = await startServer();
const base = srv.base;
const hit = (id, title, artist, extra = {}) => ({
  deezer_id: "00000000-0000-4000-8000-" + id.padStart(12, "0"), local: true, source: "youtube", youtube_id: id.padEnd(11, "x"),
  bitrate: 0, title, duration: 208, explicit: false, unavailable: false, gain: null,
  artist: { deezer_id: "", name: artist }, artists: [{ deezer_id: "", name: artist, role: "Main" }],
  display_artist: artist, album: { deezer_id: "", title, cover: "/api/cover/none" }, ...extra,
});
const counts = { songs: 0, wide: 0, video: 0, search: 0 };
let failWide = process.env.FAIL === "1";
const browser = await pw.chromium.launch({ executablePath: process.env.CHROMIUM || undefined });
for (const [name, vp] of [["phone", { width: 390, height: 844 }], ["desktop", { width: 1440, height: 900 }], ["narrow", { width: 641, height: 900 }]]) {
  const ctx = await browser.newContext({ viewport: vp, deviceScaleFactor: 1 });
  const page = await ctx.newPage();
  page.on("pageerror", (e) => console.log("PAGEERR", e.message));
  page.on("console", (m) => m.type() === "error" && console.log("CONSOLE", m.text()));
  await login(page, base);
  const addYt = async (route) => {
    const r = await route.fetch();
    const j = await r.json();
    const src = [{ id: "local", name: "Fichier local", place: "main", rank: 0 }, { id: "youtube", name: "YouTube", place: "fallback", rank: 1 }];
    if (j.user) j.user.sources = src; else j.sources = src;
    await route.fulfill({ response: r, json: j });
  };
  await page.route("**/api/me", addYt);
  await page.route("**/api/search?**", (route) => { counts.search++; return route.continue(); });
  await page.route("**/api/youtube/search?**", async (route) => {
    const u = new URL(route.request().url());
    if (u.searchParams.get("wide") === "1") {
      counts.wide++;
      await new Promise((r) => setTimeout(r, 700));
      if (failWide) return route.fulfill({ status: 503, headers: { "X-NS-Error": "youtube-unreachable" }, json: { error: "YouTube est injoignable", code: "youtube-unreachable" } });
      return route.fulfill({ json: { wide: true, tracks: [
        hit("1", "Stromae - Alors on danse (Official Video)", "StromaeVEVO"),
        hit("2", "Alors on danse (Live à Montréal)", "Stromae"),
        hit("3", "Alors on danse (Radio Edit)", "Stromae"), // already above
        hit("4", "Tuto danse : alors on danse", "Danse Académie"),
      ] } });
    }
    counts.songs++;
    return route.fulfill({ json: { tracks: [hit("3", "Alors on danse (Radio Edit)", "Stromae")] } });
  });
  await page.route("**/api/youtube/video?**", (route) => { counts.video++; return route.fulfill({ json: { track: hit("9", "Never Gonna Give You Up", "Rick Astley") } }); });
  await page.goto(base + "/app/#/search");
  await page.reload();
  await page.locator("input[type=search]").fill("alors on danse stromae");
  await page.locator("input[type=search]").press("Enter");
  const btn = page.getByRole("button", { name: /Chercher plus largement sur YouTube/ });
  await btn.waitFor({ timeout: 15000 }).catch(async (e) => { await page.screenshot({ path: `${OUT}/${name}-fail.png` }); console.log("FAIL", await page.evaluate(() => fetch("/api/youtube/search?q=alors%20on%20danse%20stromae").then(async (r) => r.status + " " + (await r.text()).slice(0, 120))), await page.evaluate(async () => { const out = []; for (const s of document.querySelectorAll("script[src]")) { const t = await fetch(s.src).then((r) => r.text()); out.push(s.src + ":" + t.includes("Chercher plus largement")); } return out.join(" ") + " html:" + document.body.innerText.slice(0, 1200); }), JSON.stringify(counts), await page.evaluate(() => [...document.querySelectorAll(".sources .chip")].map((c) => c.textContent.trim() + ":" + c.getAttribute("aria-pressed")).join(",") + " / " + [...document.querySelectorAll(".ytstatus")].map((x) => x.textContent).join("|")), await page.evaluate(() => fetch("/api/me").then((r) => r.json()).then((j) => JSON.stringify(j).slice(0, 600)))); throw e; });
  await page.waitForTimeout(400);
  await page.screenshot({ path: `${OUT}/${name}-1-offer.png`, fullPage: false });
  const t0 = Date.now();
  await btn.click();
  await page.waitForTimeout(80);
  const busy = await btn.getAttribute("aria-busy").catch(() => "gone");
  await page.screenshot({ path: `${OUT}/${name}-2-busy.png` });
  await page.getByRole("heading", { name: "Vidéos YouTube" }).waitFor({ timeout: 5000 });
  const settled = Date.now() - t0;
  await page.waitForTimeout(400);
  await page.screenshot({ path: `${OUT}/${name}-3-section.png`, fullPage: true });
  const rows = await page.locator(".widesec .row, .widesec [role=row], .widesec li").count();
  // Double tap guard already passed; change query -> reset.
  await page.fill("input[type=search]", "https://youtu.be/dQw4w9WgXcQ");
  await page.locator("input[type=search]").dispatchEvent("input");
  await page.getByText("Never Gonna Give You Up").first().waitFor({ timeout: 5000 });
  await page.waitForTimeout(400);
  const sectionGone = (await page.getByRole("heading", { name: "Vidéos YouTube" }).count()) === 0;
  const offerOnLink = await page.getByRole("button", { name: /Chercher plus largement/ }).count();
  await page.screenshot({ path: `${OUT}/${name}-4-link.png` });
  console.log(name, JSON.stringify({ busy, settled, rows, sectionGone, offerOnLink, counts }));
  await ctx.close();
}
await browser.close();
stopServer(srv);
