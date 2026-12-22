import { startServer, login } from "../harness.mjs";
import { chromium } from "playwright";
const { base, ids, stop } = await startServer();
const browser = await chromium.launch({ args: ["--no-sandbox", "--autoplay-policy=no-user-gesture-required"] });
const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
const page = await ctx.newPage();
page.on("response", (r) => { if (r.url().includes("/stream/") || r.url().includes("probe")) console.log(r.status(), r.url().slice(-80), r.headers()["content-type"]); });
await login(page, base);
await page.goto(base + "/app/");
await page.waitForSelector("nav.mobilenav");
await page.goto(base + "/app/#/playlist/" + ids.big);
await page.locator('button.play[aria-label="Lire"]').first().click({ force: true });
for (let i = 0; i < 6; i++) { await page.waitForTimeout(1000); console.log(i, await page.evaluate(() => [document.querySelector("footer.player .t")?.textContent, document.querySelector("footer.player .a")?.textContent, document.querySelector("footer.player button.pp")?.getAttribute("aria-label")])); }
await browser.close(); stop();
