#!/usr/bin/env node
// What a person's gesture COSTS the phone and the server, not how long it takes.
//
//   node test/load/run.mjs             (npm run build first; PYTHON=<venv python>)
//   node test/load/run.mjs --record    writes budget.json from this run
//
// How fast a screen appears says how busy the runner is. What it asks for says
// what we wrote: requests, bytes, SQL statements, layouts, style passes, nodes and
// memory held. A phone's battery and its link pay for those, on any machine.
//
// THE VERDICT IS ON COUNTS (budget.json): red above 1.5 times the recorded figure
// and above it by more than the metric's own noise (SLACK). CPU seconds are printed
// beside a fixed piece of JavaScript timed in the same page (`cpu x`: how many
// times that work the gesture cost), and never fail: they are for a person to read.
//
// The library is the bench's own: 8 000 titles, a list of 4 000.
import { readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { deezerHost, loadPlaywright, startServer, login, checker, installSessionPrefix, silence, pathOn } from "../harness.mjs";

const BUDGET = new URL("./budget.json", import.meta.url);
const record = process.argv.includes("--record");
const budget = record ? {} : JSON.parse(readFileSync(BUDGET, "utf8"));
const FACTOR = 1.5;
// What moves by itself from one run to the next, below which a rise means nothing.
// (`kb`: the warm finds the 4 000-title list in the HTTP cache or not, 620 or 1 000.)
const SLACK = { requests: 4, covers: 40, kb: 400, sql: 20, layouts: 25, styles: 60, nodes: 600, heapMb: 6 };
// The scroll's layouts and styles follow the frames drawn while its 300 covers land:
// 447 / 1 006 had been recorded on a machine at a load of 60, which drew fewer; that
// same commit, built again and run alone, does 700 to 702 / 1 464 to 1 489.
const QUIET_MS = 1200; // longer than the app's own chained timers (cover queue: 1 s)
const IDLE_MS = 8000;

// Real covers: one that nobody has is asked again 15 s and 60 s later, and landed
// in whichever gesture was being counted (110 requests for 10 at the Library).
const COVER = fileURLToPath(new URL("../../../tests/assets/cover.jpg", import.meta.url));

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer(["--load", "--covers", COVER]);
const { check, state } = checker();
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, hasTouch: true, isMobile: true });
await ctx.route(deezerHost, (r) => r.abort());
const wav = silence(60);
await ctx.route(pathOn("/api/stream/"), (r) => {
  const m = /bytes=(\d+)-(\d*)/.exec(r.request().headers()["range"] || "");
  const a = m ? +m[1] : 0;
  const b = m && m[2] ? Math.min(+m[2], wav.length - 1) : wav.length - 1;
  return r.fulfill({
    status: m ? 206 : 200,
    headers: { "content-type": "audio/wav", "accept-ranges": "bytes", ...(m ? { "content-range": `bytes ${a}-${b}/${wav.length}` } : {}) },
    body: wav.subarray(a, b + 1),
  });
});
await ctx.addInitScript(installSessionPrefix);
// The player's elements are not in the page: the one that plays says so.
await ctx.addInitScript(() => {
  const play = HTMLMediaElement.prototype.play;
  window.__els = new Set();
  HTMLMediaElement.prototype.play = function () {
    window.__els.add(this);
    return play.call(this);
  };
});
const page = await ctx.newPage();
page.on("pageerror", (e) => check(false, "no error in the page", e.message));
await login(page, base);

const cdp = await ctx.newCDPSession(page);
await cdp.send("Performance.enable");
await cdp.send("Network.enable");
let bytes = 0;
let requests = 0;
let covers = 0; // apart: as many as had time to come into view
let last = Date.now();
const flying = new Set();
cdp.on("Network.requestWillBeSent", (e) => {
  if (new URL(e.request.url).pathname.startsWith("/api/cover/")) covers++;
  else requests++;
  flying.add(e.requestId);
  last = Date.now();
});
const landed = (e) => {
  bytes += e.encodedDataLength || 0;
  flying.delete(e.requestId);
  last = Date.now();
};
// Read from this device's own copy of the build: no link, no server. The idle warm
// of the lazy sheets (lib/lazychunk.js) is 29 of them and not one byte.
cdp.on("Network.responseReceived", (e) => {
  if (e.response.serviceWorkerResponseSource === "cache-storage") requests--;
});
cdp.on("Network.loadingFinished", landed);
cdp.on("Network.loadingFailed", landed);
/** Nothing asked for QUIET_MS; a stream left open does not hold the bench. */
async function quiet() {
  const since = Date.now();
  while (Date.now() - last < QUIET_MS || (flying.size && Date.now() - since < 10000)) await page.waitForTimeout(100);
}
async function reading() {
  // Garbage is not memory held.
  await cdp.send("HeapProfiler.collectGarbage");
  const { metrics } = await cdp.send("Performance.getMetrics");
  const m = Object.fromEntries(metrics.map((x) => [x.name, x.value]));
  const server = await (await fetch(base + "/__load")).json();
  return { m, server, requests, covers, bytes };
}

const table = [];
async function cost(name, act, window = null) {
  await quiet();
  const a = await reading();
  await act();
  if (window) await page.waitForTimeout(window);
  else await quiet();
  const b = await reading();
  table.push({
    name,
    requests: b.requests - a.requests,
    covers: b.covers - a.covers,
    kb: Math.round((b.bytes - a.bytes) / 1024),
    sql: b.server.sql - b.server.covers_sql - (a.server.sql - a.server.covers_sql),
    layouts: b.m.LayoutCount - a.m.LayoutCount,
    styles: b.m.RecalcStyleCount - a.m.RecalcStyleCount,
    nodes: b.m.Nodes,
    heapMb: +(b.m.JSHeapUsedSize / 2 ** 20).toFixed(1),
    cpu: b.m.TaskDuration - a.m.TaskDuration,
    script: b.m.ScriptDuration - a.m.ScriptDuration,
    serverCpu: b.server.cpu_s - a.server.cpu_s,
  });
}

const go = (hash, ready) => async () => {
  await page.evaluate((h) => (location.hash = h), hash);
  await page.waitForSelector(ready);
};
await cost("ouvrir l'app", async () => {
  await page.reload();
  await page.waitForSelector("nav.mobilenav");
});
await quiet();
// The app's own background work (the playlists' warm: 10 s after the boot, then one
// every 1.5 s) is counted here, once and whole, and is over before the screens are.
await cost("le travail de fond de l'ouverture", async () => {
  await page.waitForTimeout(12000);
  const since = Date.now();
  while (Date.now() - last < 6000 && Date.now() - since < 120000) await page.waitForTimeout(200);
});
await cost("au repos", async () => {}, IDLE_MS);
await cost("bibliothèque", go("#/library", "main h1, main h2"));
await cost("playlist de 4 000 titres", go(`#/playlist/${ids.big}`, ".row.track"));
await cost("la faire défiler", async () => {
  for (let i = 1; i <= 20; i++) {
    // Until it is there: a page still laying out its height swallows a scroll,
    // and a gesture that did nothing was recorded as free.
    await page.waitForFunction((y) => {
      const main = document.querySelector("main"); // the page itself never scrolls
      main.scrollTo(0, y);
      return main.scrollTop >= y - 1;
    }, i * 900);
    await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
  }
});
// Not the search: its answer is Deezer's, reached or not by the machine that runs this.
await cost("album", go(`#/album/${ids.album}`, ".row.track"));
await cost("lire un titre", async () => {
  await page.locator(".row.track").first().click();
  await page.waitForFunction(() => [...window.__els].some((a) => !a.paused && a.currentTime > 0));
});
await cost("écouter, l'app ouverte", async () => {}, IDLE_MS);

// The control: the same arithmetic on every machine, in the same page.
const unit = await page.evaluate(() => {
  const at = performance.now();
  let x = 1;
  for (let i = 0; i < 5e7; i++) x = (x * 1103515245 + 12345) & 0x7fffffff;
  return x === -1 ? 0 : (performance.now() - at) / 1000;
});

const COUNTS = Object.keys(SLACK);
const pad = (v, n) => String(v).padStart(n);
console.log(`\n${"".padEnd(36)}${COUNTS.map((k) => pad(k, 9)).join("")}${pad("cpu x", 8)}${pad("script x", 10)}${pad("server s", 10)}`);
for (const r of table)
  console.log(
    r.name.padEnd(36) + COUNTS.map((k) => pad(r[k], 9)).join("") +
      pad((r.cpu / unit).toFixed(1), 8) + pad((r.script / unit).toFixed(1), 10) + pad(r.serverCpu.toFixed(2), 10)
  );
console.log(`(cpu x: times a fixed piece of work that took ${unit.toFixed(3)} s here)\n`);

if (record) {
  const kept = Object.fromEntries(table.map((r) => [r.name, Object.fromEntries(COUNTS.map((k) => [k, r[k]]))]));
  writeFileSync(BUDGET, JSON.stringify(kept, null, 2) + "\n");
  console.log("budget.json written");
} else {
  check(table.length === Object.keys(budget).length, "every gesture of the budget was measured");
  for (const r of table) {
    const over = COUNTS.filter((k) => r[k] > Math.max(budget[r.name][k] * FACTOR, budget[r.name][k] + SLACK[k]));
    check(!over.length, `${r.name}: within its budget`, over.map((k) => `${k} ${r[k]} for ${budget[r.name][k]}`).join(", "));
  }
}
await browser.close();
stop();
process.exit(state.failed ? 1 : 0);
