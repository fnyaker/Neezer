#!/usr/bin/env node
// The Flow (and an ordinary queue) LEFT TO PLAY with the crossfade on, on a
// phone and on a desktop, the way the two reports of 2026-12-03 used it:
//  « la pochette du son suivant charge mais revient sur la pochette actuelle,
//    puis ça suit avec un son de retard » — the screen (the strip's centre
//    cover, the title line, the backdrop) must name the title being HEARD;
//  « la transition adoucie n'a pas marché, je suis dans le Flow » — every
//    natural end overlaps the two titles, and so does every « Suivant ».
//
//   npm run build && node test/flowfade/run.mjs
//   ONLY=heads node test/flowfade/run.mjs           # the scenarios whose name has it
//   TRACE=1 …                                       # every change of screen and sound
//
// Two links. FAST: every stream answers at once. SLOW: the whole-file preload
// never lands (the background read is refused) and the element's own stream
// takes 3.5 s to its first byte, while the title's HEAD (its first six
// seconds, lib/playcache.js#prefetchHead) is on the device — a Flow title
// chosen a moment ago on a phone, the common case there.
//
// What is counted, never wall time: 50 ms samples of the screen and of the two
// <audio> elements (an element is LIVE when it advances while unpaused):
//  - wrong screen: samples where the sound has been one title for 1 s and the
//    title line, the strip's still centre cover or the backdrop names another;
//  - moves: title changes, against the taps that caused them (one tap = one
//    title);
//  - overlap: around each change, the longest run of samples with TWO live
//    elements (a crossfade), in seconds of samples; it is held to the
//    same crossfade made by the bench at the same moment (`__control`);
//  - wrong length: samples where a seek rail (mini bar, full-screen player)
//    or the media session's position state gives the title another length
//    than its own (every title here is LEN s). « la transition s'affiche
//    comme une courte piste (6 secs) qui ensuite passe à la vraie piste »
//    (2026-12-04): a « Suivant » landing on a HEAD showed the head's own six
//    seconds as the title's length until the hand-over to the stream.
import { mkdtempSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { execFileSync } from "node:child_process";
import { loadPlaywright, startServer, silence, login, checker, deezerApi, dzcdn, installSessionPrefix, still } from "../harness.mjs";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer();
const { check, state } = checker();
const LEN = 12; // s: short titles, so natural ends come quickly
// Each title's file is a few samples longer than the last, so a blob: URL
// (the whole-file preload) can be told back to its title by its size too.
const wavs = new Map(); // id -> Buffer
function wavFor(id, seconds = LEN) {
  if (seconds !== LEN) return silence(seconds);
  if (!wavs.has(id)) {
    const base = silence(LEN);
    const extra = 2 * (wavs.size + 1); // 8-bit mono: one byte a sample
    const b = Buffer.concat([base, Buffer.alloc(extra, 128)]);
    b.writeUInt32LE(b.length - 8, 4);
    b.writeUInt32LE(b.length - 44, 40);
    wavs.set(id, b);
    blobOwner.set(b.length, id);
  }
  return wavs.get(id);
}
const SKIP_FADE = 1.5; // s: the crossfade of a « Suivant »
const FLOW_DELAY = 350; // ms: the Flow's pick travels
const SLOW_MS = 3500; // ms to the first byte of a stream on the slow link
// An overlap is judged against the bench's own crossfade at the same moment
// (`__control`): half of it at least. In seconds (0.75 of 1.5, 1.8 of 3) a loaded
// machine failed it alone: 1.67 s for a fade of 3 on the desktop, 2026-12-23.
const OF_CONTROL = 0.5;
const like = (overlap, control) => overlap > 0 && overlap >= control * OF_CONTROL;
const said = (overlaps, controls) => `${overlaps.join(", ")} s for ${controls.slice(0, overlaps.length).join(", ")} s of the control`;
const ONLY = process.env.ONLY || "";

// One Ogg head per title, each a different size so a blob: URL can be told
// back to its title (the page records each blob's size).
const headDir = mkdtempSync(join(tmpdir(), "nsflowfade-"));
const heads = new Map(); // id -> Buffer
const blobOwner = new Map(); // size -> id, for heads and whole files
function headFor(id) {
  if (heads.has(id)) return heads.get(id);
  const out = join(headDir, `h${heads.size}.ogg`);
  const pad = "x".repeat(16 * (heads.size + 1));
  execFileSync("ffmpeg", ["-v", "error", "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo", "-t", "6", "-c:a", "libopus", "-b:a", "64k", "-metadata", `comment=${pad}`, out]);
  const b = readFileSync(out);
  heads.set(id, b);
  blobOwner.set(b.length, id);
  return b;
}

const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });

async function open({ output, flow, phone, slow, heads = slow, fade, onSkip }) {
  const viewport = phone ? { width: 390, height: 844 } : { width: 1440, height: 900 };
  const ctx = await browser.newContext({ viewport, isMobile: phone, hasTouch: phone });
  await ctx.route(deezerApi, (r) => r.abort());
  await ctx.route(dzcdn, (r) => {
    const m = r.request().url().match(/cover\/0*(\d+)\//);
    const i = m ? +m[1] : 0;
    r.fulfill({
      status: 200,
      contentType: "image/svg+xml",
      body: `<svg xmlns="http://www.w3.org/2000/svg" width="250" height="250"><rect width="250" height="250" fill="hsl(${(i * 47) % 360},70%,50%)"/></svg>`,
    });
  });
  const titleOf = new Map();
  // The heads the page has been given, by id: a tap waits for the EVENT
  // « the next title's head is on the device », never for a clock.
  const served = new Set();
  // The streams the page asked for the person (not its background reads).
  const asked = [];
  await ctx.route(/\/api\/stream\//, async (r) => {
    const u = new URL(r.request().url());
    const id = decodeURIComponent(u.pathname.split("/")[3] || "");
    if (u.pathname.endsWith("/head")) {
      if (!heads) return r.fulfill({ status: 503, body: "" });
      served.add(id);
      return r.fulfill({ status: 200, body: headFor(id), headers: { "Content-Type": "audio/ogg" } });
    }
    const behind = r.request().headers()["x-ns-background"];
    if (!behind) asked.push({ title: titleOf.get(id), t: Date.now() });
    if (slow && behind) return r.abort();
    if (slow) await new Promise((res) => setTimeout(res, SLOW_MS));
    const start = +(u.searchParams.get("start") || 0);
    const body = start > 0 ? wavFor(id, Math.max(1, Math.round(LEN - start))) : wavFor(id);
    r.fulfill({ status: 200, body, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } }).catch(() => {});
  });
  await ctx.addInitScript(installSessionPrefix);
  await ctx.addInitScript(
    ({ settings, trace }) => {
      for (const [k, v] of Object.entries(settings)) localStorage.setItem(k, JSON.stringify(v));
      if (trace) localStorage.setItem("debug.logs", "1");
      const Native = window.Audio;
      window.__els = [];
      window.__Native = Native;
      window.Audio = function (...a) {
        const el = new Native(...a);
        window.__els.push(el);
        return el;
      };
      window.Audio.prototype = Native.prototype;
      // The length the lock screen is given, as the page last set it.
      window.__posDur = null;
      try {
        const ms = navigator.mediaSession;
        const set = ms.setPositionState.bind(ms);
        ms.setPositionState = (st) => {
          window.__posDur = st && st.duration ? st.duration : null;
          return set(st);
        };
      } catch {
        /* no media session */
      }
      window.__bsz = new Map();
      const make = URL.createObjectURL.bind(URL);
      URL.createObjectURL = (b) => {
        const u = make(b);
        if (b && b.size) window.__bsz.set(u, b.size);
        return u;
      };
      try {
        const j = sessionStorage.getItem("__inject");
        if (j) {
          localStorage.setItem(window.__nsPkey("player.session"), j);
          localStorage.removeItem(window.__nsPkey("player.pos"));
          sessionStorage.removeItem("__inject");
        }
      } catch {
        /* no storage */
      }
    },
    {
      trace: !!process.env.TRACE,
      settings: {
        "fade.enabled": true,
        "fade.seconds": fade,
        "fade.onSkip": onSkip,
        "fade.skipSeconds": SKIP_FADE,
        "fade.trim": false,
        "audio.output": output,
      },
    }
  );
  const page = await ctx.newPage();
  page.on("pageerror", (e) => console.log("pageerror:", e.message));
  await login(page, base);
  await page.reload();
  const pool = (await page.evaluate(async (id) => (await fetch("/api/playlist/" + id)).json(), ids.big)).tracks
    .slice(0, 80)
    .map((t, i) => ({
      ...t,
      title: "T" + i,
      duration: LEN,
      album: { ...(t.album || {}), cover: `https://cdn-images.dzcdn.net/images/cover/${String(i + 1).padStart(32, "0")}/250x250-000000-80-0-0.jpg` },
    }));
  for (const t of pool) for (const k of [t.id, t.deezer_id]) if (k != null) titleOf.set(String(k), t.title);
  // A head on the device for a title the screen has not shown yet: the one a
  // tap will reach (the Flow's order is its own, so no order is assumed).
  const headAhead = (seen) => [...served].some((id) => titleOf.has(id) && !seen.includes(titleOf.get(id)));
  let k = 0;
  await ctx.route(/\/api\/flow\/next/, async (r) => {
    const n = JSON.parse(r.request().postData() || "{}").n || 1;
    const body = JSON.stringify({ tracks: Array.from({ length: n }, () => pool[k++ % pool.length]) });
    await new Promise((res) => setTimeout(res, FLOW_DELAY));
    r.fulfill({ status: 200, contentType: "application/json", body }).catch(() => {});
  });

  if (flow) {
    await page.goto(base + "/app/#/");
    await page.locator('button.flow').first().click();
  } else {
    // An ordinary queue: forty titles known up front, restored paused.
    const session = { queue: pool.slice(0, 40), index: 0, start: 0, currentTime: 0, context: null, shuffle: false, repeat: "off", _orig: null, at: Date.now() };
    await page.evaluate((j) => sessionStorage.setItem("__inject", j), JSON.stringify(session));
    await page.reload();
    await page.waitForSelector("footer.player .pp", { timeout: 30000 });
    await still(page);
    await page.locator("footer.player .pp").click();
  }
  await page.waitForFunction(() => window.__els.some((el) => !el.paused && el.currentTime > 0), null, { timeout: 60000 });
  await page.locator('button[aria-label="Ouvrir le lecteur plein écran"]').first().click();
  await page.waitForSelector(".player-host", { timeout: 30000 });
  await still(page);

  // THE CONTROL of an overlap: the same crossfade (as many seconds, one element
  // ending while another one starts from a file on the device), made by the bench
  // with two bare elements at the very moment of the tap or of the change. What a
  // loaded machine takes from the app's overlap (a late start, late samples) it
  // takes from this one too, so the two are compared, never a number of seconds.
  await page.evaluate((b64) => {
    window.__ctl = [];
    const url = URL.createObjectURL(new Blob([Uint8Array.from(atob(b64), (c) => c.charCodeAt(0))], { type: "audio/wav" }));
    window.__control = async (seconds) => {
      const [out, inn] = [new window.__Native(url), new window.__Native(url)];
      window.__ctl = [out, inn];
      await out.play();
      return () => {
        const end = () => {
          out.pause();
          setTimeout(() => (inn.pause(), (window.__ctl = [])), 500);
        };
        setTimeout(end, seconds * 1000);
        // The new title starts behind the frame its own change paints: so does
        // this one, or a page slow to paint is a cost only the app pays.
        requestAnimationFrame(() => setTimeout(() => inn.play().catch(() => {})));
      };
    };
  }, silence(8).toString("base64"));
  // The monitor: what the screen shows and what is heard, every 50 ms.
  await page.evaluate((fade) => {
    window.__log = [];
    window.__seen = new Set();
    const last = new Map();
    setInterval(() => {
      const slides = [...document.querySelectorAll(".m .slide")];
      const strip = slides[0]?.parentElement;
      let cover = null;
      let scroll = null;
      if (strip) {
        const r = strip.getBoundingClientRect();
        const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
        cover = hit?.closest(".slide")?.querySelector("img")?.alt ?? null;
        scroll = strip.scrollLeft;
      } else {
        // The desktop view: one cover, faded on a change (the newest wins).
        const im = [...document.querySelectorAll(".cover-fade img:not(.low)")].pop();
        cover = im?.alt ?? null;
        scroll = 0;
      }
      const title = document.querySelector(".txt .t")?.textContent?.trim() ?? null;
      const bgs = [...document.querySelectorAll(".bg")];
      const bm = (bgs[bgs.length - 1]?.style.backgroundImage || "").match(/cover\/0*(\d+)\//);
      const bg = bm ? "T" + (+bm[1] - 1) : null;
      const live = [];
      for (const el of window.__els) {
        const t = el.currentTime;
        const was = last.get(el);
        if (!el.paused && el.src && was !== undefined && t > was + 0.01) {
          const src = el.src;
          live.push(src.startsWith("blob:") ? "#" + (window.__bsz.get(src) || 0) : decodeURIComponent(src.match(/stream\/([^/?]+)/)?.[1] || "?"));
        }
        last.set(el, t);
      }
      // The length every seek rail on the page gives the title (the mini bar
      // and the full-screen player), and the lock screen's.
      const lens = [...document.querySelectorAll(".seek input[type=range]")].map((r) => +r.max || 0);
      if (title) window.__seen.add(title);
      // The control's two elements (`control`), read by the same samples.
      const both = window.__ctl.filter((el) => {
        const t = el.currentTime;
        const was = last.get(el);
        last.set(el, t);
        return !el.paused && was !== undefined && t > was + 0.01;
      }).length;
      // A title that ended by itself: its control starts with the change.
      if (title && window.__title && title !== window.__title && !window.__ctl.length) window.__control(fade).then((go) => go());
      if (title) window.__title = title;
      window.__log.push({ t: Date.now(), title, cover, scroll, bg, live, ctl: both, lens, pos: window.__posDur });
    }, 50);
  }, fade);
  const heard = (src) => (src.startsWith("#") ? titleOf.get(String(blobOwner.get(+src.slice(1)))) || "blob?" : titleOf.get(src) || src);
  const read = async () => (await page.evaluate(() => window.__log.splice(0))).map((s) => ({ ...s, live: s.live.map(heard), kept: s.live.map((src) => src.startsWith("#")) }));
  // Where the title on screen stands, in seconds, as the seek rail says it (an
  // element's own clock is not the title's: a head is a six-second file).
  const at = () => page.evaluate(() => Math.max(0, ...[...document.querySelectorAll(".seek input[type=range]")].map((r) => +r.value || 0)));
  return { page, ctx, read, headAhead, at, asked };
}

function trace(name, log, lines = []) {
  if (!process.env.TRACE) return;
  let prev = "";
  for (const s of log) {
    const k = `${s.title} cover=${s.cover} bg=${s.bg} heard=${s.live.join("+")}`;
    if (k !== prev) console.log("  ", name, s.t % 100000, k);
    prev = k;
  }
  for (const l of lines) console.log("   LOG", l[0] % 100000, l[1], l[2]);
}

// The numbers a scenario is judged on (see the header).
function judge(log) {
  const wrong = { title: 0, cover: 0, bg: 0 };
  const what = [];
  let steady = 0;
  for (let i = 20; i < log.length; i++) {
    const s = log[i];
    // The same single title heard for the last second: the screen has had
    // every chance to say it.
    // (and the title line unchanged for that second: a tap's own answer time
    // — 0.1 s for a crossfade to take over — is not a wrong screen)
    let ok = s.live.length === 1;
    for (let j = i - 20; ok && j < i; j++) ok = log[j].live.length === 1 && log[j].live[0] === s.live[0] && log[j].title === s.title;
    if (!ok) continue;
    steady++;
    const h = s.live[0];
    // The strip is judged once it has been still for 400 ms.
    let still = true;
    for (let j = i - 8; still && j < i; j++) still = log[j].scroll === s.scroll && log[j].title === s.title;
    const bad = { title: s.title !== h, cover: still && s.cover !== h, bg: !!s.bg && s.bg !== h };
    for (const k of Object.keys(bad)) if (bad[k]) wrong[k]++;
    if ((bad.title || bad.cover || bad.bg) && what.length < 4) what.push(`heard ${h}: title ${s.title} cover ${s.cover} bg ${s.bg}`);
  }
  const changes = [];
  for (let i = 1; i < log.length; i++) if (log[i].title && log[i - 1].title && log[i].title !== log[i - 1].title) changes.push(i);
  const run = (i, two) => {
    // In the samples' own time: a loaded page samples every 80 ms, not every 50,
    // and a count of samples then read a 3 s fade as 1.7 s.
    let best = 0;
    let since = null;
    for (let j = Math.max(0, i - 80); j < Math.min(log.length, i + 80); j++) {
      if (!two(log[j])) since = null;
      else best = Math.max(best, log[j].t - (since ??= log[j].t));
    }
    return +(best / 1000).toFixed(2);
  };
  const overlaps = changes.map((i) => run(i, (s) => s.live.length > 1));
  const controls = changes.map((i) => run(i, (s) => s.ctl > 1));
  // From each change to the first sample that HEARS the new title.
  // `from`: the device (a head, a whole file: a blob) or the link; null = never
  // heard. The seconds are printed and never judged.
  const firsts = changes.map((i) => {
    let j = i;
    while (j < log.length && !log[j].live.includes(log[i].title)) j++;
    if (j === log.length) return { title: log[i].title, from: null, t: Infinity, wait: "never" };
    const at = log[j].live.indexOf(log[i].title);
    return { title: log[i].title, from: log[j].kept[at] ? "device" : "link", t: log[j].t, wait: +((log[j].t - log[i].t) / 1000).toFixed(2) };
  });
  const waits = firsts.map((f) => f.wait);
  // Every sample, steady or not: a length is never transient. 0 is « not
  // known yet » (a rail with no max), anything else must be the title's own.
  const offLen = (d) => d > 0 && Math.abs(d - LEN) > 0.5;
  const lens = { rail: 0, session: 0, seen: new Set() };
  for (const s of log) {
    const bad = (s.lens || []).filter(offLen);
    if (bad.length) lens.rail++;
    if (s.pos != null && offLen(s.pos)) lens.session++;
    for (const d of [...bad, ...(s.pos != null && offLen(s.pos) ? [s.pos] : [])]) lens.seen.add(+d.toFixed(2));
  }
  return { steady, wrong, what, moves: changes.length, overlaps, controls, firsts, waits, lens, seq: changes.map((i) => log[i].title) };
}

/** The taps' verdicts as one; `between` adds what the screen said, not its moves. */
function merged(taps, between) {
  const all = [...taps, ...between];
  const sum = (f) => all.reduce((n, j) => n + f(j), 0);
  return {
    steady: sum((j) => j.steady),
    wrong: { title: sum((j) => j.wrong.title), cover: sum((j) => j.wrong.cover), bg: sum((j) => j.wrong.bg) },
    what: all.flatMap((j) => j.what).slice(0, 4),
    moves: taps.reduce((n, j) => n + j.moves, 0),
    each: taps.map((j) => j.moves),
    overlaps: taps.flatMap((j) => j.overlaps),
    controls: taps.flatMap((j) => j.controls),
    waits: taps.flatMap((j) => j.waits),
    firsts: taps.flatMap((j) => j.firsts),
    lens: { rail: sum((j) => j.lens.rail), session: sum((j) => j.lens.session), seen: new Set(all.flatMap((j) => [...j.lens.seen])) },
    seq: taps.flatMap((j) => j.seq),
  };
}

async function scenario(name, opts) {
  if (ONLY && !name.includes(ONLY)) return;
  const { page, ctx, read, headAhead, at, asked } = await open(opts);
  // Before a tap: the title after the one on screen has its head on the
  // device (a head served for a title not shown yet — the Flow plays T5 then
  // T7, so « T(n+1) » was the wrong title and the wait ran out while titles
  // ended on their own: 9 moves for 3 taps).
  // A tap right after a natural end on the slow link could land before it —
  // run 1 of 3 on 2026-12-04: « heard after 3.6 s », the no-head path, which
  // is the designed answer to a tap with nothing on the device, not this
  // scenario's question.
  const fade = opts.fade;
  const nextHead = async () => {
    if (opts.heads === false || !opts.slow) return true;
    return headAhead(await page.evaluate(() => [...window.__seen]));
  };
  // …and the title is clear of its own ends: its opening crossfade is over and
  // its last one more than 1.5 s away. A tap used to be sent on a clock alone;
  // on a loaded runner the title ended by itself at that very moment, and the
  // scenario counted its move too (« 4 moves for 3 taps », flow/fast/graph).
  const clear = async () => {
    const t = await at();
    return t >= fade + 0.5 && t <= LEN - fade - 1.5;
  };
  const ready = async () => {
    const deadline = Date.now() + 40000;
    while (Date.now() < deadline) {
      if ((await nextHead()) && (await clear())) return;
      await page.waitForTimeout(100);
    }
  };
  // The samples until `n` titles have ended by themselves and only the next one
  // is heard, for a second: the events, with room for a slow machine.
  const ends = async (n) => {
    const log = [];
    const deadline = Date.now() + (n * LEN + 30) * 1000;
    while (Date.now() < deadline) {
      await page.waitForTimeout(500);
      log.push(...(await read()));
      const changes = log.filter((s, i) => i && s.title && log[i - 1].title && s.title !== log[i - 1].title);
      const alone = log.slice(-20);
      if (changes.length >= n && alone.every((s) => s.live.length === 1 && s.live[0] === s.title)) break;
    }
    return log;
  };
  // Natural ends: each title is LEN s, the fade `fade` s.
  const NAT = 2;
  // (and the last of them finished, so the first tap does not cut it short)
  const nl = await ends(NAT);
  const nat = judge(nl);
  trace(name, nl);
  // « Suivant », well apart and well before the next natural end: 7 s, so
  // the next title's head has had its turn on the link (after the hand-over
  // of the one playing) and a tap finds it on the device.
  //
  // Each tap is judged on its own samples, from the two seconds before it
  // (`ready`: no change of title in them) to 8 s after it: the next natural
  // end is 9 s after the change it causes. What plays between two of these
  // slices is judged too, for everything but the moves: no tap caused them.
  // A slice always starts with samples of the slice before it: `read()`
  // empties the log, and a change before the page's next 50 ms sample then
  // belonged to neither (run 50687389958: « 2 moves for 3 taps (T7→T9) »).
  const TAPS = 3;
  const SEAM = 40;
  const sl = [];
  const tapped = [];
  const between = [];
  let kept = nl.slice(-SEAM);
  for (let i = 0; i < TAPS; i++) {
    await ready();
    const before = [...kept, ...(await read())];
    between.push(judge(before));
    const from = before.slice(-SEAM);
    await page.evaluate(async (s) => (window.__go = await window.__control(s)), SKIP_FADE);
    await page.evaluate(() =>
      document.querySelector('.player-host button[aria-label="Suivant"]').addEventListener("click", () => window.__go(), { capture: true, once: true })
    );
    const before0 = asked.length;
    const t0 = Date.now(); // the page's clock is this machine's
    await page.locator('.player-host button[aria-label="Suivant"]').first().click();
    await page.waitForTimeout(7000);
    const log = [...from, ...(await read())];
    const mine = log.filter((s) => s.t <= t0 + 8000);
    kept = [...mine.slice(-SEAM), ...log.slice(mine.length)];
    const j = judge(mine);
    // How many streams the tapped title took until it was heard.
    for (const f of j.firsts) f.asks = asked.slice(before0).filter((a) => a.title === f.title && a.t <= f.t).length;
    tapped.push(j);
    sl.push(...mine);
  }
  const tap = merged(tapped, between);
  // …and the natural end after them: a skip onto a head must not leave the
  // player unable to crossfade (it did: the head's hand-over put the same
  // element in the pool twice, so there was no idle element to fade in on).
  const after = judge([...kept, ...(await ends(1))]);
  // The title's length, on every rail and on the lock screen, across the
  // natural ends, the taps and the end after them. Before the fix (2026-12-04)
  // every scenario with heads failed on its three taps, the plain cut too:
  // 334-336 rail / 350-351 session samples shown as 6.01 s (~5.6 s a tap);
  // fixed, 0 / 0 in all seven.
  const lenOf = (j) => `${j.lens.rail} rail / ${j.lens.session} session samples of ${LEN} s titles shown as ${[...j.lens.seen].join(", ") || "-"} s`;
  for (const [what, j] of [["natural ends", nat], ["« Suivant »", tap], ["after the taps", after]])
    check(j.lens.rail + j.lens.session === 0, `${name}: ${what} — every rail and the lock screen give the title its own length`, lenOf(j));
  trace(name, sl, await page.evaluate(() => JSON.parse(localStorage.getItem("debug.log.buffer") || "[]").filter((l) => /load|audio/.test(l[1]))));
  const fmt = (j) => `${j.wrong.title}/${j.wrong.cover}/${j.wrong.bg} of ${j.steady}${j.what.length ? " — " + j.what.join("; ") : ""}`;
  console.log(`${name}: natural ${nat.seq.join("→")} overlaps ${nat.overlaps.join(", ")} s; taps ${tap.seq.join("→")} overlaps ${tap.overlaps.join(", ")} s, heard after ${tap.waits.join(", ")} s`);
  check(nat.wrong.title + nat.wrong.cover + nat.wrong.bg === 0, `${name}: natural ends — the screen names the title heard (title/cover/backdrop wrong)`, fmt(nat));
  const natOv = nat.overlaps.slice(0, NAT); // a later one may straddle the first tap
  check(nat.moves >= NAT && natOv.every((o, i) => like(o, nat.controls[i])), `${name}: every natural end is a crossfade`, said(natOv, nat.controls));
  check(tap.each.every((n) => n === 1), `${name}: one « Suivant » moves one title`, `${tap.each.join(", ")} moves for ${TAPS} taps (${tap.seq.join("→")})`);
  check(after.moves >= 1 && like(after.overlaps[0], after.controls[0]), `${name}: after the taps, the natural end is still a crossfade`, said(after.overlaps.slice(0, 1), after.controls));
  const how = tap.firsts.map((f) => `${f.title} from ${f.from || "nothing"}, ${f.asks} asked, ${f.wait} s`).join("; ");
  if (opts.heads === false) {
    // Nothing on the device: the new title sounds from the link's first answer,
    // and never waits for a second one.
    check(tap.firsts.every((f) => f.from && f.asks <= 1), `${name}: a « Suivant » is heard from the first stream it asks for`, how);
    await ctx.close();
    return;
  }
  check(tap.wrong.title + tap.wrong.cover + tap.wrong.bg === 0, `${name}: « Suivant » — the screen names the title heard (title/cover/backdrop wrong)`, fmt(tap));
  // « At once » is « from the device » where the link is slow (its head is
  // there: `ready`), and « from the one stream asked » where it is not.
  check(
    tap.firsts.every((f) => (opts.slow ? f.from === "device" : f.from && f.asks <= 1)),
    `${name}: a « Suivant » is heard at once${opts.slow ? ", from the device" : ""}`,
    how
  );
  if (opts.onSkip)
    check(tap.overlaps.length === TAPS && tap.overlaps.every((o, i) => like(o, tap.controls[i])), `${name}: every « Suivant » overlaps the two titles`, said(tap.overlaps, tap.controls));
  await ctx.close();
}

const phone = true;
await scenario("flow/fast/graph/phone", { output: "graph", flow: true, phone, slow: false, fade: 3, onSkip: true });
await scenario("flow/heads/graph/phone", { output: "graph", flow: true, phone, slow: true, fade: 3, onSkip: true });
await scenario("flow/heads-noskipfade/graph/phone", { output: "graph", flow: true, phone, slow: true, fade: 3, onSkip: false });
await scenario("flow/heads/direct/phone", { output: "direct", flow: true, phone, slow: true, fade: 3, onSkip: true });
await scenario("flow/nohead/graph/phone", { output: "graph", flow: true, phone, slow: true, heads: false, fade: 3, onSkip: true });
await scenario("album/heads/graph/phone", { output: "graph", flow: false, phone, slow: true, fade: 3, onSkip: true });
await scenario("flow/heads/graph/desktop", { output: "graph", flow: true, phone: false, slow: true, fade: 3, onSkip: true });
await browser.close();
stop();
process.exit(state.failed ? 1 : 0);
