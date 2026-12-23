#!/usr/bin/env node
// The equalizer's card, on the screen it lives on:
//
//   npm run build && node test/eq/run.mjs
//
// A full-scale 1 kHz square for six seconds, then eight seconds of silence,
// plays through the processed path. What is pinned here:
//  - the forecast says what the SETTINGS ask of the limiter: it comes with a
//    boosted curve, stays through a silence, goes with « Plat » or the switch;
//  - « Gain automatique » makes room: nothing is announced and the limiter, read
//    on the live signal, does nothing any more; the bar's own value comes back;
//  - the lamp is lit while the limiter works and dark otherwise;
//  - a flat curve and a loud master: no limiter in the path, no lamp;
//  - the words NEVER move a fader: coming, changing or going, at 1280
//    (columns) and at 390 (rows), every fader keeps its top to the pixel;
//  - on a phone the faders are horizontal rows filled from 0 dB, and a
//    vertical swipe across them scrolls the page without touching a band.
//
// SHOTS=<dir> keeps a picture of the card with and without the warning.
import { loadPlaywright, startServer, login, checker, installSessionPrefix, deezerHost, pathOn } from "../harness.mjs";

const RATE = 48000;
const LOUD_SECONDS = 6;
const SILENT_SECONDS = 8;
const LEN = LOUD_SECONDS + SILENT_SECONDS;

// 1 kHz square at full scale for the loud part, digital silence after it.
// 16-bit PCM: Chromium plays an 8-bit file but will not route it through
// createMediaElementSource, and the meter lives behind that.
function signal() {
  const n = Math.round(RATE * LEN);
  const buf = Buffer.alloc(44 + 2 * n);
  buf.write("RIFF", 0);
  buf.writeUInt32LE(36 + 2 * n, 4);
  buf.write("WAVEfmt ", 8);
  buf.writeUInt32LE(16, 16);
  buf.writeUInt16LE(1, 20);
  buf.writeUInt16LE(1, 22);
  buf.writeUInt32LE(RATE, 24);
  buf.writeUInt32LE(RATE * 2, 28);
  buf.writeUInt16LE(2, 32);
  buf.writeUInt16LE(16, 34);
  buf.write("data", 36);
  buf.writeUInt32LE(2 * n, 40);
  const loud = Math.round(RATE * LOUD_SECONDS);
  for (let i = 0; i < n; i++) {
    const v = i < loud ? (Math.floor(i / 24) % 2 === 0 ? 32767 : -32767) : 0;
    buf.writeInt16LE(v, 44 + 2 * i);
  }
  return buf;
}

const wav = signal();
const LONG_SECONDS = 30;
const LONG_LEN = LONG_SECONDS + SILENT_SECONDS;
function longSignal() {
  const n = Math.round(RATE * LONG_LEN);
  const buf = Buffer.alloc(44 + 2 * n);
  buf.write("RIFF", 0);
  buf.writeUInt32LE(36 + 2 * n, 4);
  buf.write("WAVEfmt ", 8);
  buf.writeUInt32LE(16, 16);
  buf.writeUInt16LE(1, 20);
  buf.writeUInt16LE(1, 22);
  buf.writeUInt32LE(RATE, 24);
  buf.writeUInt32LE(RATE * 2, 28);
  buf.writeUInt16LE(2, 32);
  buf.writeUInt16LE(16, 34);
  buf.write("data", 36);
  buf.writeUInt32LE(2 * n, 40);
  const loud = Math.round(RATE * LONG_SECONDS);
  for (let i = 0; i < n; i++) {
    const v = i < loud ? Math.round(32767 * 0.99 * Math.sin((2 * Math.PI * 60 * i) / RATE)) : 0;
    buf.writeInt16LE(v, 44 + 2 * i);
  }
  return buf;
}
const wavLong = longSignal();
const { base, stop } = await startServer();
const { chromium } = await loadPlaywright();
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
const { check, state } = checker();

const song = (id, gain = null, duration = LEN) => ({
  deezer_id: id,
  title: "Song " + id,
  duration,
  gain,
  artist: { deezer_id: "a1", name: "Band" },
  album: { deezer_id: "al1", title: "Album", cover: "" },
});

const SHOTS = process.env.SHOTS || "";
async function open({
  bands,
  bass = 0,
  normalize = "off",
  gain = null,
  tracks = 1,
  body = wav,
  duration = LEN,
  viewport = { width: 1280, height: 900 },
  touch = false,
}) {
  // The desktop shell starts the playback (its footer player); a phone size
  // is set once the title plays, before Réglages opens.
  const ctx = await browser.newContext({
    viewport: { width: 1280, height: 900 },
    ...(touch ? { hasTouch: true } : {}),
  });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(pathOn("/api/stream/"), (r) =>
    r.fulfill({ status: 200, body, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  await ctx.addInitScript(installSessionPrefix);
  await ctx.addInitScript(() => {
    const j = sessionStorage.getItem("__inject");
    if (!j) return;
    localStorage.setItem(window.__nsPkey("player.session"), j);
    localStorage.removeItem(window.__nsPkey("player.pos"));
    sessionStorage.removeItem("__inject");
  });
  await ctx.addInitScript(
    ([bands, bass, normalize]) => {
      localStorage.setItem("audio.output", JSON.stringify("graph"));
      localStorage.setItem("fx.eq.enabled", JSON.stringify(true));
      localStorage.setItem("fx.eq.bands", JSON.stringify(bands));
      localStorage.setItem("fx.bass", JSON.stringify(bass));
      localStorage.setItem("fx.normalize", JSON.stringify(normalize));
    },
    [bands, bass, normalize]
  );
  const page = await ctx.newPage();
  page.on("pageerror", (e) => console.log("pageerror:", e.message));
  await login(page, base);
  await page.goto(base + "/app/#/");
  await page.evaluate(
    (j) => sessionStorage.setItem("__inject", j),
    JSON.stringify({
      queue: Array.from({ length: tracks }, (_, i) => song("s" + (i + 1), gain, duration)),
      index: 0,
      start: 0,
      currentTime: 0,
      context: null,
      shuffle: false,
      repeat: "off",
      _orig: null,
      at: Date.now(),
    })
  );
  await page.reload();
  await page.waitForFunction(
    () => (document.querySelector("footer.player")?.innerText || "").includes("Song s1"),
    null,
    { timeout: 30000 }
  );
  await page.locator("footer.player .pp").first().click();
  await page.waitForFunction(
    () => /0:0[1-9]/.test(document.querySelector("footer.player")?.innerText || ""),
    null,
    { timeout: 30000 }
  );
  if (viewport.width !== 1280 || viewport.height !== 900) await page.setViewportSize(viewport);
  // Hash routing: the page (and the audio graph) stays alive.
  await page.evaluate(() => {
    location.hash = "#/settings/playback";
  });
  await page.locator(".eq-card").waitFor({ timeout: 30000 });
  // The meter only runs while its card is on screen (IntersectionObserver).
  await page.locator(".eq-card").scrollIntoViewIfNeeded();
  await page.waitForTimeout(300);
  return { ctx, page };
}

/** A preset, from its sheet; the sheet closes, the page has not moved. */
async function usePreset(page, name) {
  await page.locator(".eq-card .pnow").evaluate((el) => el.click());
  await page.locator(".sheet .pick", { hasText: name }).click();
  await page.locator(".sheet footer .btn-primary").click();
  await page.locator(".sheet").waitFor({ state: "detached" });
}
const riskText = (page) => page.locator(".eq-card .risk").innerText().then((t) => t.trim());
const riskIs = (page, want) =>
  page
    .waitForFunction((w) => (document.querySelector(".eq-card .risk")?.innerText || "").trim() === w, want, { timeout: 8000 })
    .then(() => true, () => false);
const gainText = (page) => page.locator(".eq-card .preamp .s-val").innerText();
const lampLit = (page) => page.evaluate(() => !!document.querySelector(".eq-card .lamp.on"));
// Out, once what is still in the pipe has been heard (a lamp stuck on fails).
const lampOut = (page) =>
  page
    .waitForFunction(() => !document.querySelector(".eq-card .lamp.on"), null, { timeout: 8000 })
    .then(() => true, () => false);
const path = (page) => page.evaluate(() => window.__nsAudioPath());
const autoGain = (page) => page.locator(".eq-card .preamp .toggle").click();
// Waits on the reading itself: false when it never came.
const readingIs = async (page, ok) => {
  for (let i = 0; i < 60; i++) {
    const m = await meterOf(page);
    if (ok(m)) return m;
    await page.waitForTimeout(250);
  }
  return false;
};
const meterOf = (page) =>
  page.evaluate(() => {
    const t = document.querySelector(".eq-card .meter-read")?.innerText || "";
    // null when the reading is absent or unreadable: a missing meter must not
    // read as « the limiter reduces 0 dB ».
    const n = (re) => {
      const v = Number((t.match(re) || [])[1]?.replace(",", ".").replace("\u2212", "-"));
      return Number.isFinite(v) ? v : null;
    };
    return {
      peak: n(/Pic\s+([\d,.\u2212-]+) dB/),
      reduction: n(/Limiteur\s+([\d,.\u2212-]+) dB/),
    };
  });
async function bandPoint(page, i, db) {
  return page.evaluate(
    ([i, db]) => {
      const f = document.querySelectorAll(".eq-card .eq .fader")[i];
      const r = f.getBoundingClientRect();
      const p = (db + 16) / 32;
      // A column on a desktop, a row on a phone (the CSS decides).
      return r.width > r.height
        ? { x: r.left + 10 + p * (r.width - 20), y: r.top + r.height / 2 }
        : { x: r.left + r.width / 2, y: r.bottom - 10 - p * (r.height - 20) };
    },
    [i, db]
  );
}
async function clickBand(page, i, db, { scroll = true } = {}) {
  if (scroll) await page.locator(".eq-card").scrollIntoViewIfNeeded();
  const pt = await bandPoint(page, i, db);
  await page.mouse.click(pt.x, pt.y);
}
async function setVolume(page, v) {
  await page.evaluate((v) => {
    const el = document.querySelector(".vol input");
    el.value = String(v);
    el.dispatchEvent(new Event("input", { bubbles: true }));
  }, v);
}
const clock = (page) =>
  page.evaluate(() => {
    const [mm, ss] = (document.querySelector("footer.player")?.innerText.match(/\d+:\d+/g)?.[0] || "0:00")
      .split(":")
      .map(Number);
    return mm * 60 + ss;
  });

// -- 1. a boosted curve: announced from the setting, not from the last peak ----
{
  const bands = [16, 16, 16, 16, 16, 16, 16, 16, 16, 16];
  const { ctx, page } = await open({ bands });
  check(await riskIs(page, "Saturation probable"), "a +16 dB curve is announced", await riskText(page));
  check(!!(await readingIs(page, (m) => m.reduction > 0)), "and the limiter does work");
  check(await lampLit(page), "its lamp is lit");
  await page.waitForFunction(
    (floor) => {
      const [mm, ss] = (document.querySelector("footer.player")?.innerText.match(/\d+:\d+/g)?.[0] || "0:00")
        .split(":")
        .map(Number);
      return mm * 60 + ss >= floor;
    },
    LOUD_SECONDS + 1,
    { timeout: 20000 }
  );
  check((await clock(page)) >= LOUD_SECONDS + 1, "the loud part is over");
  check(await lampOut(page), "the lamp is out in the silence");
  check((await riskText(page)) === "Saturation probable", "the setting is still what it is");
  await usePreset(page, "Plat");
  check(await riskIs(page, ""), "« Plat » takes it away");
  await ctx.close();
}

// -- 2. a quiet title raised by the normalisation, then « Gain automatique » ---
{
  const { ctx, page } = await open({
    bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
    normalize: "high",
    gain: -18,
    body: wavLong,
    duration: LONG_LEN,
  });
  // +7.6 dB on a full-scale file.
  const hot = await readingIs(page, (m) => m.reduction > 3);
  check(!!hot, "the limiter works on this title", `${hot && hot.reduction} dB`);
  check((await riskText(page)) === "Saturation probable", "and the card says so");
  await autoGain(page);
  check(await riskIs(page, ""), "« Gain automatique »: nothing left to announce");
  const calm = await readingIs(page, (m) => m.reduction === 0 && m.peak !== null && m.peak <= 0.1);
  check(!!calm, "the peak is back at full scale, the limiter at rest", JSON.stringify(calm));
  check((await gainText(page)) === "−7,6 dB", "by what it took", await gainText(page));
  check(await lampOut(page), "the lamp is out");
  check(await page.locator(".eq-card .preamp input[type=range]").isDisabled(), "the bar waits meanwhile");
  await autoGain(page);
  check((await gainText(page)) === "0,0 dB", "and comes back to its own value", await gainText(page));
  // The sound follows its ramp: read now, the meter still says « automatique »,
  // and the wait below took that for the bar's own three decibels.
  await readingIs(page, (m) => m.peak >= hot.peak - 0.3);
  // The bar itself, by the keyboard: half a decibel a step.
  await page.locator(".eq-card .preamp input[type=range]").focus();
  for (let i = 0; i < 6; i++) await page.keyboard.press("ArrowLeft");
  check((await gainText(page)) === "−3,0 dB", "six steps down are −3 dB", await gainText(page));
  // The value it settles on: just after the switch the meter still reads the automatic one.
  const less = await readingIs(page, (m) => Math.abs(hot.peak - m.peak - 3) <= 0.3);
  check(!!less && Math.abs(hot.peak - less.peak - 3) <= 0.3, "and the sound went down by as much", `${hot.peak} → ${less.peak} dBFS`);
  await setVolume(page, 0.14);
  const quiet = await readingIs(page, (m) => m.peak !== null && m.reduction === 0);
  check(!!quiet, "at 14 % the limiter no longer reduces anything", JSON.stringify(quiet));
  check(await riskIs(page, ""), "and nothing is announced: the volume counts");
  await ctx.close();
}

// -- 3. nothing set: the untouched sound ----------------------------------------
{
  const bands = [16, 16, 16, 16, 16, 16, 16, 16, 16, 16];
  const { ctx, page } = await open({ bands });
  check(await riskIs(page, "Saturation probable"), "announced while the equalizer is on");
  await page.locator(".eq-card .toggle").first().click();
  check(await riskIs(page, ""), "switching the equalizer off takes it away at once");
  await page.waitForFunction(() => {
    const s = window.__nsAudioPath().stages;
    return s && !s.bands.length && !s.bass && !s.limiter;
  }, null, { timeout: 8000 });
  check(true, "and its bands and the limiter leave the path", JSON.stringify((await path(page)).stages));
  const m = await meterOf(page);
  check(m.reduction === 0 && !(await lampLit(page)), "no reduction, no lamp", JSON.stringify(m));
  await ctx.close();
}

{
  const bands = [6, 5, 4, 2, 0, 0, 0, -1, -2, -3];
  const { ctx, page } = await open({ bands });
  const geometry = () =>
    page.evaluate(() => {
      const box = (el) => {
        const b = el.getBoundingClientRect();
        return { x: b.x, y: b.y, w: b.width, h: b.height, cx: b.x + b.width / 2, cy: b.y + b.height / 2 };
      };
      const bands = JSON.parse(localStorage.getItem("fx.eq.bands") || "[]");
      const rows = [...document.querySelectorAll(".eq-card .eq .band")].map((band, i) => {
        const fader = box(band.querySelector(".fader"));
        const track = box(band.querySelector(".fader .rail"));
        const thumb = box(band.querySelector(".fader .thumb"));
        const p = (bands[i] + 16) / 32;
        const row = fader.w > fader.h;
        const fill = box(band.querySelector(".fader .fill"));
        const zero = track.x + track.w / 2;
        return {
          i,
          row,
          fader,
          track,
          thumb,
          axis: row ? Math.abs(thumb.cy - track.cy) : Math.abs(thumb.cx - track.cx),
          value: row
            ? // A row's rail reaches the card's edges, its thumb half its width less.
              Math.abs(thumb.cx - (track.x + thumb.w / 2 + p * (track.w - thumb.w)))
            : Math.abs(thumb.cy - (track.y + (1 - p) * track.h)),
          thinner: row ? track.h < thumb.h : track.w < thumb.w,
          // A row fills from its 0 dB mark to the thumb (a boost right, a cut left).
          fromZero: !row
            ? 0
            : bands[i] === 0
              ? fill.w
              : bands[i] > 0
                ? Math.abs(fill.x - zero) + Math.abs(fill.x + fill.w - thumb.cx)
                : Math.abs(fill.x + fill.w - zero) + Math.abs(fill.x - thumb.cx),
        };
      });
      const volTrack = box(document.querySelector(".vol .rail"));
      const volThumb = box(document.querySelector(".vol .thumb"));
      const volInput = document.querySelector(".vol input").value;
      return {
        rows,
        vol: {
          axis: Math.abs(volThumb.cy - volTrack.cy),
          value: Math.abs(volThumb.x - (volTrack.x + Number(volInput) * (volTrack.w - volThumb.w))),
          hit: box(document.querySelector(".vol")),
        },
        scrollW: document.documentElement.scrollWidth,
        innerW: window.innerWidth,
        vw: window.innerWidth,
      };
    });
  const report = async (label, rows) => {
    const g = await geometry();
    check(
      g.rows.every((r) => r.row === rows),
      `${label}: the faders are ${rows ? "horizontal rows" : "vertical columns"}`,
      `${g.rows.filter((r) => r.row).length}/10 rows`
    );
    if (rows) {
      const worstFill = Math.max(...g.rows.map((r) => r.fromZero));
      check(worstFill <= 1, `${label}: every row is filled from 0 dB to its thumb`, `${worstFill.toFixed(2)} px off`);
    }
    const worstAxis = Math.max(...g.rows.map((r) => r.axis));
    const worstValue = Math.max(...g.rows.map((r) => r.value));
    const minHit = Math.min(...g.rows.map((r) => Math.min(r.fader.w, r.fader.h)));
    const thinner = g.rows.every((r) => r.thinner);
    console.log(
      `    ${label}: thumb axis off by ${worstAxis.toFixed(2)} px, value off by ${worstValue.toFixed(2)} px, ` +
        `fader ${g.rows[0].fader.w}×${g.rows[0].fader.h} px, volume hit ${g.vol.hit.w.toFixed(0)}×${g.vol.hit.h} px, ` +
        `scroll ${g.scrollW}/${g.innerW}`
    );
    check(worstAxis <= 0.6, `${label}: every thumb is centred on its track`, `${worstAxis.toFixed(2)} px`);
    check(worstValue <= 0.8, `${label}: every thumb sits on its band's value`, `${worstValue.toFixed(2)} px`);
    check(minHit >= 44, `${label}: every fader is a 44 px target`, `${minHit.toFixed(0)} px`);
    check(thinner, `${label}: the track is thinner than the thumb`);
    check(g.vol.axis <= 0.6 && g.vol.value <= 0.8, `${label}: the volume knob is centred and on its value`);
    check(g.vol.hit.h >= 44, `${label}: the volume row is a 44 px target`, `${g.vol.hit.h} px`);
    check(g.scrollW <= g.innerW, `${label}: no horizontal overflow`, `${g.scrollW}/${g.innerW}`);
  };
  await page.locator(".eq-card").scrollIntoViewIfNeeded();
  await setVolume(page, 0.72);
  await page.waitForTimeout(400);
  await report("1280", false);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.locator(".eq-card").scrollIntoViewIfNeeded();
  await page.waitForTimeout(400);
  await report("390", true);
  await page.locator("div.vol").scrollIntoViewIfNeeded();
  const volBox = await page.locator("div.vol").boundingBox();
  await page.mouse.click(volBox.x + 10 + 0.14 * (volBox.width - 20), volBox.y + volBox.height / 2);
  const volPct = await page.evaluate(
    () => document.querySelector("div.vol").parentElement.querySelector(".val").textContent
  );
  check(volPct === "14%", "clicking the volume track sets that level", volPct);
  await ctx.close();
}

// -- 6. the words never move a fader, on a desktop and on a phone ----------
// The faders' tops are read against the card (document layout, not the
// viewport, so a scroll anchoring cannot hide a shift): before they come,
// on every sample while they show, and after « Plat » took it away.
for (const vp of [
  { label: "1280", viewport: { width: 1280, height: 900 } },
  { label: "390", viewport: { width: 390, height: 844 }, touch: true },
]) {
  const { ctx, page } = await open({
    bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
    body: wavLong, // 30 s of a loud 60 Hz: still playing when the band is raised
    duration: LONG_LEN,
    viewport: vp.viewport,
    touch: vp.touch,
  });
  const tops = () =>
    page.evaluate(() => {
      const card = document.querySelector(".eq-card").getBoundingClientRect().top;
      return [...document.querySelectorAll(".eq-card .eq .fader")].map((f) =>
        Math.round((f.getBoundingClientRect().top - card) * 100) / 100
      );
    });
  const shot = async (name) => {
    if (!SHOTS) return;
    const { mkdirSync } = await import("node:fs");
    mkdirSync(SHOTS, { recursive: true });
    await page.screenshot({ path: `${SHOTS}/eq-${vp.label}-${name}.png` });
  };
  await page.locator(".eq-card .eq").scrollIntoViewIfNeeded();
  await page.waitForTimeout(600);
  check((await riskText(page)) === "", `${vp.label}: a flat curve announces nothing`);
  const before = await tops();
  await shot("calm");
  // A row brought to mid-screen first: on a phone the mini player covers the bottom.
  const centre = (sel, i = 0) =>
    page.evaluate(([sel, i]) => document.querySelectorAll(sel)[i].scrollIntoView({ block: "center" }), [sel, i]);
  // Raise the 62 Hz band to +16 by pointer, as a person would (a mouse
  // click): the 60 Hz tone takes all of it, so the limiter's work is new.
  await centre(".eq-card .eq .band", 1);
  await clickBand(page, 1, 16, { scroll: false });
  const raised = await page.evaluate(() => JSON.parse(localStorage.getItem("fx.eq.bands") || "[]"));
  check(raised[1] === 16, `${vp.label}: a click puts the 62 Hz band at +16 dB`, raised.join(" "));
  check(await riskIs(page, "Saturation probable"), `${vp.label}: it is announced`);
  const samples = [];
  const texts = new Set();
  for (let k = 0; k < 20; k++) {
    samples.push(await tops());
    texts.add(await riskText(page));
    await page.waitForTimeout(100);
  }
  await shot("warn");
  await usePreset(page, "Plat");
  check(await riskIs(page, ""), `${vp.label}: « Plat » takes it away`);
  const after = await tops();
  const all = [before, ...samples, after];
  const moved = Math.max(...all.flatMap((t) => t.map((v, i) => Math.abs(v - before[i]))));
  const distinct = new Set(all.map((t) => t[0])).size;
  console.log(
    `    ${vp.label}: first fader top ${before[0]} px before, ${samples[0][0]} px with the words ` +
      `(${texts.size} text(s) over ${samples.length} samples), ${after[0]} px after`
  );
  check(distinct === 1, `${vp.label}: the first fader's top is the same before, during and after`, `${distinct} distinct value(s)`);
  check(moved === 0, `${vp.label}: no fader moves at all`, `${moved} px at worst`);
  await ctx.close();
}

// -- 7. a phone: a vertical swipe over the rows scrolls, a sideways one sets --
{
  const { ctx, page } = await open({
    bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
    viewport: { width: 390, height: 844 },
    touch: true,
  });
  const cdp = await ctx.newCDPSession(page);
  const touch = async (type, x, y) =>
    cdp.send("Input.dispatchTouchEvent", {
      type,
      touchPoints: type === "touchEnd" ? [] : [{ x, y, id: 1 }],
    });
  const swipe = async (from, to, steps = 12) => {
    await touch("touchStart", from.x, from.y);
    for (let k = 1; k <= steps; k++) {
      await touch("touchMove", from.x + ((to.x - from.x) * k) / steps, from.y + ((to.y - from.y) * k) / steps);
      await page.waitForTimeout(16);
    }
    await touch("touchEnd");
    await page.waitForTimeout(200);
  };
  const bandsNow = () => page.evaluate(() => JSON.parse(localStorage.getItem("fx.eq.bands") || "[]"));
  const scrollTop = () =>
    page.evaluate(() => {
      const el = document.querySelector(".eq-card");
      let n = el.parentElement;
      while (n && n.scrollHeight <= n.clientHeight) n = n.parentElement;
      return (n || document.scrollingElement).scrollTop;
    });
  await page.locator(".eq-card .eq .band").nth(2).scrollIntoViewIfNeeded();
  await page.waitForTimeout(300);
  const start = await bandPoint(page, 4, 6);
  check(
    await page.evaluate(([x, y]) => !!document.elementFromPoint(x, y)?.closest(".fader"), [start.x, start.y]),
    "the swipe starts on a row's slider"
  );
  const top0 = await scrollTop();
  await swipe(start, { x: start.x, y: start.y - 260 });
  const top1 = await scrollTop();
  check(top1 !== top0, "a vertical swipe across the rows scrolls the page", `scrollTop ${top0} → ${top1}`);
  check((await bandsNow()).every((g) => g === 0), "and leaves every band where it was", (await bandsNow()).join(" "));
  await page.evaluate(() => document.querySelectorAll(".eq-card .eq .band")[3].scrollIntoView({ block: "center" }));
  await page.waitForTimeout(300);
  const a = await bandPoint(page, 3, 0);
  const b = await bandPoint(page, 3, 8);
  await swipe(a, b);
  const now = await bandsNow();
  check(now[3] === 8 && now.filter((g, i) => i !== 3).every((g) => g === 0), "a sideways drag on a row sets that band", now.join(" "));
  const t = await bandPoint(page, 6, -6);
  await touch("touchStart", t.x, t.y);
  await touch("touchEnd");
  await page.waitForTimeout(200);
  check((await bandsNow())[6] === -6, "a tap on a row sets the band there", String((await bandsNow())[6]));
  await ctx.close();
}

await browser.close();
stop();
if (state.failed) {
  console.log(`\n${state.failed} check(s) failed`);
  process.exit(1);
}
console.log("\nall equalizer checks passed");
