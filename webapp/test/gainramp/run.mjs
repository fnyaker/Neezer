#!/usr/bin/env node
// What the listener HEARS at a change of track and at a pause, measured on the
// sound itself (2026-12-13, the person's four rules — docs/agents/playback.md):
//
//  A. the chain's order is checked by test/audiochain.test.mjs; here the
//     sound only has to come out of it;
//  B. a BURST of « Suivant » lands on the LAST title asked for: the titles in
//     between are never fetched past what is already in flight, never heard;
//  C. with the crossfade on, a title's transition gain never JUMPS — a skip
//     in the middle of a fade takes both titles on from where they are;
//  D. with « adoucir les changements manuels » on, pause and play are a ramp
//     of half that time on the transition gain (not the volume), then the
//     element pauses; off, the pause is immediate as before;
//  E. a skip fades all the same under a graph so heavy that a quantum's render
//     takes a good part of it (a phone, a busy machine), when the page's calls
//     land in the middle of one.
//
//   npm run build && node test/gainramp/run.mjs      (DIST=<dir> for another build)
//
// Every title is a sine of its own frequency, an integer number of cycles in a
// 128-frame render quantum, so a DFT over each quantum of the graph's output
// reads every title's amplitude exactly and separately, phase whatever. The
// tap is an AudioWorklet fed by the look-ahead delay (the last node before the
// destination): it measures on the audio thread, every quantum once and in
// order. (A ScriptProcessor hands its two buffers to the page's thread: when
// that one is late, a buffer is read after the next has been written in it, or
// twice, and a smooth 60 ms ramp came out as a « jump » of 0.15 to 0.37 on a
// loaded machine.) A JUMP is a change of a title's amplitude between two
// consecutive quanta (2.7 ms) larger than any ramp the player schedules can
// make: the steepest is the 60 ms anti-click one, π/2 / 22.5 quanta = 0.07.
import { loadPlaywright, startServer, login, checker, installSessionPrefix, deezerHost } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer();
const { check, state } = checker();
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });

const LEN = 40; // s
const AMP = 0.25; // two at once stay far under the limiter
const JUMP = 0.12; // per quantum, of the title's full amplitude
const K = [4, 6, 8, 10, 12, 14, 16, 18, 20]; // cycles per quantum, one per title

// The context's rate decides the frequencies (and the files are written at it,
// so nothing is resampled on the way).
const SR = await (async () => {
  const p = await browser.newPage();
  const sr = await p.evaluate(() => new AudioContext().sampleRate);
  await p.close();
  return sr;
})();
function sine(k) {
  const f = (k * SR) / 128;
  const n = SR * LEN;
  const h = Buffer.alloc(44);
  h.write("RIFF", 0);
  h.writeUInt32LE(36 + n * 2, 4);
  h.write("WAVEfmt ", 8);
  h.writeUInt32LE(16, 16);
  h.writeUInt16LE(1, 20);
  h.writeUInt16LE(1, 22);
  h.writeUInt32LE(SR, 24);
  h.writeUInt32LE(SR * 2, 28);
  h.writeUInt16LE(2, 32);
  h.writeUInt16LE(16, 34);
  h.write("data", 36);
  h.writeUInt32LE(n * 2, 40);
  const d = Buffer.alloc(n * 2);
  for (let i = 0; i < n; i++) d.writeInt16LE(Math.round(32767 * AMP * Math.sin((2 * Math.PI * f * i) / SR)), i * 2);
  return Buffer.concat([h, d]);
}
const tracks = ids.ids.slice(0, K.length);
const wav = new Map(tracks.map((id, i) => [String(id), sine(K[i])]));
const song = (id) => ({ deezer_id: id, title: "Sine " + id, duration: LEN, artist: { deezer_id: "a1", name: "Band" }, album: { deezer_id: "al1", title: "Album", cover: "" } });

// [time, amplitude of each title] per quantum, posted eight at a time.
const TAP = `registerProcessor("tap", class extends AudioWorkletProcessor {
  constructor({ processorOptions: { K } }) {
    super();
    const table = (f) => K.map((k) => Float32Array.from({ length: 128 }, (_, n) => f((2 * Math.PI * k * n) / 128)));
    this.cos = table(Math.cos);
    this.sin = table(Math.sin);
    this.rows = [];
  }
  process([[x]]) {
    const row = [currentTime];
    for (let i = 0; i < this.cos.length; i++) {
      let re = 0, im = 0;
      if (x) for (let n = 0; n < 128; n++) {
        re += x[n] * this.cos[i][n];
        im += x[n] * this.sin[i][n];
      }
      row.push((2 / 128) * Math.hypot(re, im));
    }
    this.rows.push(row);
    if (this.rows.length >= 8) this.port.postMessage(this.rows.splice(0));
    return true;
  }
});`;

async function open({ settings, slowMs = 0, repeat = "off" }) {
  const ctx = await browser.newContext({ viewport: { width: 1280, height: 900 }, bypassCSP: true });
  await ctx.route(deezerHost, (r) => r.abort());
  const reqs = []; // { idx, done, aborted }
  await ctx.route(/\/api\/stream\//, async (r) => {
    const u = new URL(r.request().url());
    const id = decodeURIComponent(u.pathname.split("/")[3] || "");
    // No head on the device, and the background preload stays out of the
    // count (it starts 3 s after a change, long after a burst).
    if (u.pathname.endsWith("/head") || r.request().headers()["x-ns-background"]) return r.fulfill({ status: 503, body: "" });
    const rec = { idx: tracks.findIndex((t) => String(t) === id), done: false, aborted: false };
    reqs.push(rec);
    if (slowMs) await new Promise((res) => setTimeout(res, slowMs));
    try {
      await r.fulfill({ status: 200, body: wav.get(id), headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } });
      rec.done = true;
    } catch {
      rec.aborted = true; // the page let go of it before the first byte
    }
  });
  ctx.on("requestfailed", (q) => {
    if (!/\/api\/stream\//.test(q.url())) return;
    const id = decodeURIComponent(new URL(q.url()).pathname.split("/")[3] || "");
    const r = reqs.find((x) => tracks[x.idx] !== undefined && String(tracks[x.idx]) === id && !x.aborted);
    if (r) r.aborted = true;
  });
  await ctx.addInitScript(installSessionPrefix);
  await ctx.addInitScript(
    ({ K, TAP }) => {
      try {
        const pkey = window.__nsPkey;
        const j = sessionStorage.getItem("__inject");
        if (j) {
          const { session, settings } = JSON.parse(j);
          localStorage.setItem(pkey("player.session"), JSON.stringify(session));
          localStorage.removeItem(pkey("player.pos"));
          for (const [k, v] of Object.entries(settings)) localStorage.setItem(k, JSON.stringify(v));
          sessionStorage.removeItem("__inject");
        }
      } catch {}
      // The tap: whatever the look-ahead delay sends to the destination also
      // goes through it.
      window.__q = []; // [ctxTime, amp per K...]
      window.__marks = {};
      const connect = AudioNode.prototype.connect;
      AudioNode.prototype.connect = function (dest, ...rest) {
        const r = connect.call(this, dest, ...rest);
        if (dest instanceof AudioDestinationNode && this instanceof DelayNode && !this.context.__tap) {
          const c = this.context;
          window.__ctx = c;
          c.__tap = true;
          c.audioWorklet.addModule(URL.createObjectURL(new Blob([TAP], { type: "text/javascript" }))).then(() => {
            const tap = new AudioWorkletNode(c, "tap", { processorOptions: { K } });
            tap.port.onmessage = (e) => window.__q.push(...e.data);
            connect.call(this, tap);
            connect.call(tap, c.destination); // its output is silent
          });
        }
        return r;
      };
      window.__mark = (name) => (window.__marks[name] = window.__ctx ? window.__ctx.currentTime : null);
      const Native = window.Audio;
      window.__els = [];
      window.Audio = function (...a) {
        const el = new Native(...a);
        window.__els.push(el);
        el.addEventListener("pause", () => {
          if (window.__ctx) (window.__pauses = window.__pauses || []).push(window.__ctx.currentTime);
        });
        return el;
      };
      window.Audio.prototype = Native.prototype;
    },
    { K, TAP }
  );
  const page = await ctx.newPage();
  page.on("pageerror", (e) => console.log("pageerror:", e.message));
  page.on("console", (m) => process.env.TRACE && console.log(m.text().slice(0, 200)));
  await login(page, base);
  const session = { queue: tracks.map(song), index: 0, start: 0, currentTime: 0, context: null, shuffle: false, repeat, _orig: null, at: Date.now() };
  await page.evaluate((j) => sessionStorage.setItem("__inject", j), JSON.stringify({ session, settings: { "audio.output": "graph", "fade.seconds": 6, ...settings } }));
  await page.reload();
  await page.waitForFunction(() => document.querySelector("footer.player .pp"), null, { timeout: 30000 });
  await page.waitForTimeout(400);
  await page.locator("footer.player .pp").click();
  // Playing, and through the tap.
  await page.waitForFunction((k) => window.__q.length > 200 && window.__q.slice(-50).every((r) => r[1] > 0.9 * k), AMP, { timeout: 20000 });
  return { ctx, page, reqs };
}

// The quanta between two context times, and per title: the largest step, the
// first time it was above a level.
async function quanta(page) {
  return page.evaluate(() => window.__q);
}
function analyse(q, from, to) {
  const rows = q.filter((r) => r[0] >= from && r[0] <= to);
  const n = K.length;
  const steps = new Array(n).fill(0);
  const stepAt = new Array(n).fill(null);
  for (let i = 1; i < rows.length; i++)
    for (let j = 0; j < n; j++) {
      const d = Math.abs(rows[i][1 + j] - rows[i - 1][1 + j]) / AMP;
      if (d > steps[j]) {
        steps[j] = d;
        stepAt[j] = rows[i][0];
      }
    }
  const firstAbove = (j, lvl) => rows.find((r) => r[1 + j] / AMP >= lvl)?.[0] ?? null;
  const firstBelow = (j, lvl) => rows.find((r) => r[1 + j] / AMP <= lvl)?.[0] ?? null;
  const peak = (j) => rows.reduce((m, r) => Math.max(m, r[1 + j] / AMP), 0);
  // A title HEARD, not the splatter of a cut (a discontinuity puts energy in
  // every bin for one quantum): the highest level it holds for 8 quanta (22 ms).
  const held = (j, w = 8) => {
    let best = 0;
    for (let i = 0; i + w <= rows.length; i++) {
      let mn = Infinity;
      for (let k = i; k < i + w; k++) mn = Math.min(mn, rows[k][1 + j] / AMP);
      best = Math.max(best, mn);
    }
    return best;
  };
  return { rows, steps, stepAt, firstAbove, firstBelow, peak, held };
}
const f2 = (x) => (x == null ? "—" : x.toFixed(2));
const f3 = (x) => (x == null ? "—" : x.toFixed(3));

// -- D: pause and play ----------------------------------------------------------
async function pausePlay(soft) {
  const name = soft ? "adoucis" : "non adoucis";
  const { ctx, page } = await open({ settings: { "fade.enabled": true, "fade.onSkip": soft, "fade.skipSeconds": 1.5 } });
  await page.evaluate(() => window.__mark("pause"));
  await page.locator("footer.player .pp").click();
  await page.waitForTimeout(1500);
  await page.evaluate(() => window.__mark("play"));
  await page.locator("footer.player .pp").click();
  await page.waitForTimeout(1500);
  // A rapid toggle: pause, play 0.3 s later.
  await page.evaluate(() => window.__mark("toggle"));
  await page.locator("footer.player .pp").click();
  await page.waitForTimeout(300);
  await page.locator("footer.player .pp").click();
  await page.waitForTimeout(1500);
  const m = await page.evaluate(() => ({ ...window.__marks, pauses: window.__pauses || [] }));
  const q = await quanta(page);
  const p = analyse(q, m.pause - 0.05, m.play - 0.05);
  const r = analyse(q, m.play - 0.05, m.toggle - 0.05);
  const t = analyse(q, m.toggle - 0.05, m.toggle + 1.8);
  const silentAt = p.firstBelow(0, 0.01);
  const pausedAt = m.pauses.find((x) => x >= m.pause - 0.01);
  const fullAt = r.firstAbove(0, 0.99);
  const startAt = r.firstAbove(0, 0.01);
  const toggleMin = t.rows.reduce((mn, row) => Math.min(mn, row[1] / AMP), 1);
  const togglePaused = m.pauses.some((x) => x >= m.toggle - 0.01);
  console.log(
    `   ${name}: pause → silence ${f2(silentAt - m.pause)} s, element paused ${f2(pausedAt - m.pause)} s, largest step ${f3(p.steps[0])}; ` +
      `play → sound ${f2(startAt - m.play)} s, full ${f2(fullAt - m.play)} s, largest step ${f3(r.steps[0])}; ` +
      `pause+play 0.3 s apart: lowest ${f3(toggleMin)}, element paused ${togglePaused}, largest step ${f3(t.steps[0])}`
  );
  if (soft) {
    check(p.steps[0] < JUMP, "D: a softened pause is a ramp, not a cut", `largest step ${f3(p.steps[0])} of the level per quantum (a cut is 1)`);
    check(silentAt - m.pause > 0.3 && silentAt - m.pause < 1.2 && pausedAt - m.pause < 4, "D: the gain goes to 0 over ~half the manual time (0.75 s), then the element pauses", `silent at ${f2(silentAt - m.pause)} s, paused at ${f2(pausedAt - m.pause)} s`);
    check(r.steps[0] < JUMP && fullAt - m.play > 0.3, "D: a softened play rises from 0", `full at ${f2(fullAt - m.play)} s, largest step ${f3(r.steps[0])}`);
    check(t.steps[0] < JUMP && toggleMin > 0.2 && !togglePaused, "D: a play during the pause's ramp reverses it from where it is", `lowest ${f3(toggleMin)}, largest step ${f3(t.steps[0])}`);
  } else {
    check(p.steps[0] > 0.5 && pausedAt - m.pause < 4, "D: not softened, the pause is immediate as before", `silent at ${f2(silentAt - m.pause)} s`);
  }
  await ctx.close();
}

// -- C: a skip in the middle of a crossfade ---------------------------------------
async function skipMidFade() {
  const { ctx, page } = await open({ settings: { "fade.enabled": true, "fade.onSkip": true, "fade.skipSeconds": 3 } });
  await page.evaluate(() => window.__mark("s1"));
  await page.locator("footer.player button.next").click();
  await page.waitForFunction((a) => window.__q.length && window.__q.at(-1)[2] > 0.25 * a, AMP, { timeout: 30000 });
  await page.waitForTimeout(900);
  await page.evaluate(() => window.__mark("s2"));
  await page.locator("footer.player button.next").click();
  await page.waitForTimeout(4500);
  const m = await page.evaluate(() => window.__marks);
  const q = await quanta(page);
  const a = analyse(q, m.s1 - 0.05, m.s2 + 4);
  const at = a.rows.find((r) => r[0] >= m.s2);
  console.log(
    `   skip at ${f2(m.s2 - m.s1)} s into a 3 s fade: levels then ${f3(at[1] / AMP)} / ${f3(at[2] / AMP)}; largest step per title ` +
      a.steps.slice(0, 3).map(f3).join(" / ") + `; third title full at ${f2(a.firstAbove(2, 0.99) - m.s2)} s`
  );
  check(Math.max(...a.steps) < JUMP, "C: a skip in the middle of a fade takes both titles on from where they are", `largest step ${f3(Math.max(...a.steps))} (a cut of the outgoing title is its level, ~0.5-0.9)`);
  check(a.peak(2) > 0.99, "C: the transition ends with the gain at exactly 1", `third title peaks at ${f3(a.peak(2))}`);
  await ctx.close();
}

// -- B: a burst of « Suivant » -------------------------------------------------------
async function burst({ slowMs, fade, n = 6, gap = 150 }) {
  const settings = fade
    ? { "fade.enabled": true, "fade.onSkip": true, "fade.skipSeconds": 1.5 }
    : { "fade.enabled": true, "fade.onSkip": false };
  const { ctx, page, reqs } = await open({ settings, slowMs });
  reqs.length = 0;
  await page.evaluate(() => window.__mark("b0"));
  for (let i = 0; i < n; i++) {
    await page.evaluate(() => document.querySelector("footer.player button.next").click());
    if (i < n - 1) await page.waitForTimeout(gap);
  }
  // The control of « as soon as »: a timer of the page armed at the last tap. A
  // machine that is late is late for both, so the ORDER is judged, not seconds.
  await page.evaluate((ms) => (window.__mark("bN"), setTimeout(() => window.__mark("late"), ms)), (slowMs || 790) * 1.9);
  const last = n; // index of the title asked for
  await page.waitForFunction(({ a, l }) => window.__q.length && window.__q.at(-1)[1 + l] >= 0.99 * a, { a: AMP, l: last }, { timeout: 30000 }).catch(() => {});
  await page.waitForFunction(() => window.__marks.late !== undefined, null, { timeout: 30000 });
  await page.waitForTimeout(500);
  const m = await page.evaluate(() => window.__marks);
  const q = await quanta(page);
  const a = analyse(q, m.b0, m.bN + 30);
  const heardAt = a.firstAbove(last, 0.05);
  const fullAt = a.firstAbove(last, 0.99);
  const between = [];
  for (let j = 1; j < last; j++) between.push(a.held(j));
  const started = reqs.length;
  const finished = reqs.filter((r) => r.done && !r.aborted).length;
  const forLast = reqs.filter((r) => r.idx === last).length;
  const inBetween = reqs.filter((r) => r.idx > 0 && r.idx < last && r.done && !r.aborted).length;
  const label = `${slowMs ? `lien lent (${slowMs} ms au premier octet)` : "lien rapide"}, ${fade ? "fondu" : "coupe"}`;
  console.log(
    `   ${label}: ${n} × « Suivant » en ${f2(m.bN - m.b0)} s → ${started} requêtes de flux (${finished} servies, ${inBetween} pour des titres intermédiaires, ${forLast} pour le dernier); ` +
      `dernier titre entendu ${f2(heardAt - m.bN)} s, à plein ${f2(fullAt - m.bN)} s après le dernier appui; ` +
      `niveau tenu des titres intermédiaires ${between.map(f2).join(" ")}; plus grand saut par titre ${a.steps.slice(0, last + 1).map(f2).join(" ")}`
  );
  // On a failure too: which title, when, and whether its level came back (a hole
  // in the element's sound) or not (a cut).
  if (process.env.TRACE || (fade && Math.max(...a.steps) >= JUMP)) {
    const j = a.steps.indexOf(Math.max(...a.steps));
    const at = a.stepAt[j];
    console.log(`   saut max: titre ${j} à ${f3(at - m.b0)} s`);
    for (const r of a.rows.filter((r) => Math.abs(r[0] - at) < 0.02)) console.log("     ", f3(r[0] - m.b0), r.slice(1, last + 2).map((x) => f2(x / AMP)).join(" "));
  }
  return { label, started, finished, inBetween, forLast, inTime: heardAt < m.late, heard: heardAt - m.bN, full: fullAt - m.bN, between, steps: a.steps, ctx };
}

// -- E: skips under a heavy render ---------------------------------------------------
async function heavyRender({ n = 40, gap = 230 }) {
  const { ctx, page } = await open({ settings: { "fade.enabled": true, "fade.onSkip": true, "fade.skipSeconds": 0.5 }, repeat: "all" });
  await page.evaluate(() => {
    const c = window.__ctx;
    const mute = c.createGain();
    mute.gain.value = 0;
    mute.connect(c.destination);
    for (let i = 0; i < 120; i++) {
      const o = c.createOscillator();
      const f = c.createBiquadFilter();
      f.frequency.setValueAtTime(100, 0);
      f.frequency.linearRampToValueAtTime(9000, 1000); // its coefficients, sample by sample
      o.connect(f);
      f.connect(mute);
      o.start();
    }
    window.__mark("e0");
  });
  for (let i = 0; i < n; i++) {
    await page.evaluate(() => document.querySelector("footer.player button.next").click());
    await page.waitForTimeout(gap + ((i * 97) % 500)); // in the middle of a fade, or after it
  }
  await page.waitForTimeout(800);
  const m = await page.evaluate(() => window.__marks);
  const a = analyse(await quanta(page), m.e0, Infinity);
  let jumps = 0;
  for (let i = 1; i < a.rows.length; i++) if (a.rows[i].slice(1).some((x, j) => Math.abs(x - a.rows[i - 1][1 + j]) / AMP >= JUMP)) jumps++;
  console.log(`   ${n} × « Suivant » sous un rendu chargé: ${jumps} quanta avec un saut, le plus grand ${f3(Math.max(...a.steps))}`);
  check(jumps === 0, "E: a fade scheduled in the middle of a quantum is heard as a fade", `largest step ${f3(Math.max(...a.steps))}`);
  await ctx.close();
}

console.log(`context ${SR} Hz, titles at ${K.map((k) => Math.round((k * SR) / 128)).join(", ")} Hz`);
// ONLY=B (or C, D, E) runs one part.
const ONLY = process.env.ONLY || "BCDE";
if (ONLY.includes("D")) {
  console.log("D — pause / lecture");
  await pausePlay(true);
  await pausePlay(false);
}
if (ONLY.includes("C")) {
  console.log("C — un « Suivant » au milieu d'un fondu");
  await skipMidFade();
}
if (ONLY.includes("E")) {
  console.log("E — « Suivant » sous un rendu chargé");
  await heavyRender({});
}
if (ONLY.includes("B")) console.log("B — une rafale de « Suivant »");
for (const o of !ONLY.includes("B") ? [] : [
  { slowMs: 1500, fade: true },
  { slowMs: 1500, fade: false },
  { slowMs: 0, fade: true },
  { slowMs: 0, fade: false },
]) {
  const r = await burst(o);
  check(r.forLast === 1, `B (${r.label}): the title asked for last is fetched once`, `${r.forLast} request(s)`);
  check(r.started <= 7, `B (${r.label}): bounded requests — one per press at most`, `${r.started} started, ${r.finished} served`);
  if (o.slowMs) {
    check(r.inBetween === 0, `B (${r.label}): no title in between is fetched past what was in flight`, `${r.inBetween} served`);
    check(Math.max(...r.between) < 0.02, `B (${r.label}): no title in between is heard`, `peaks ${r.between.map(f2).join(" ")}`);
    check(r.inTime, `B (${r.label}): the last title sounds as soon as its stream does`, `${f2(r.heard)} s for a ${o.slowMs / 1000} s link`);
  } else {
    // Well before a stream of the slow link would have answered.
    check(r.inTime, `B (${r.label}): the last title sounds at once`, `${f2(r.heard)} s`);
  }
  if (o.fade) check(Math.max(...r.steps) < JUMP, `B (${r.label}): through the whole burst, no title's gain jumps`, `largest step ${f3(Math.max(...r.steps))}`);
  await r.ctx.close();
}

await browser.close();
await stop();
console.log(`${state.checked - state.failed}/${state.checked} checks`);
process.exit(state.failed ? 1 : 0);
