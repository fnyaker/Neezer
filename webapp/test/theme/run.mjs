#!/usr/bin/env node
// The theme changing with the sleeve, on both players.
//
//   npx vite build --outDir /tmp/neezer-theme && DIST=/tmp/neezer-theme node test/theme/run.mjs
//
// Two covers as different as a sleeve can be (a dark green and a red) are
// served for the first two titles of the 4 000-track playlist, and one « Suivant »
// is measured: `--cover-ac` (Pochette's whole accent, hence --ac/--btn/--hrt)
// must walk between the two colours instead of jumping, the blurred ground must
// never uncover the dark page under it (the opaque base used to be dropped the
// moment a second cover arrived), and nothing may poll after the skip.
//
// `prefers-reduced-motion` is a separate context: the colour is the new one at
// the first frame. Another context boots with a stored accent and checks the
// first frame already paints it, never the designed fallback.
import { resolve } from "node:path";
import { existsSync } from "node:fs";
import { loadPlaywright, startServer, login, checker, deezerHost, pathOn } from "../harness.mjs";
import { accentFor, fromHex } from "../../src/lib/sillon.js";

const { chromium } = await loadPlaywright();
const { base, ids, stop } = await startServer(["--podcasts"]);
const { check, state } = checker();
const SHOTS = process.env.SHOTS;

const FADE = 600;
const say = (s) => console.log(s);

const WAV = (() => {
  const rate = 8000;
  const n = rate * 130;
  const h = Buffer.alloc(44);
  h.write("RIFF", 0);
  h.writeUInt32LE(36 + n, 4);
  h.write("WAVEfmt ", 8);
  h.writeUInt32LE(16, 16);
  h.writeUInt16LE(1, 20);
  h.writeUInt16LE(1, 22);
  h.writeUInt32LE(rate, 24);
  h.writeUInt32LE(rate, 28);
  h.writeUInt16LE(1, 32);
  h.writeUInt16LE(8, 34);
  h.write("data", 36);
  h.writeUInt32LE(n, 40);
  return Buffer.concat([h, Buffer.alloc(n, 128)]);
})();

const GREEN = "#0a6b3c";
const RED = "#c0182a";
const GREEN_AC = accentFor(fromHex(GREEN));
const RED_AC = accentFor(fromHex(RED));

// Real PNGs, not SVG: the app caches cover bytes as blobs and drops one
// `createImageBitmap` cannot decode (offline.js), which an SVG blob is — the
// sleeve would show its groove placeholder while the accent worked.
async function coverPngs(page) {
  const urls = await page.evaluate(([a, b]) => {
    const draw = (fill) => {
      const c = document.createElement("canvas");
      c.width = c.height = 64;
      const x = c.getContext("2d");
      x.fillStyle = fill;
      x.fillRect(0, 0, 64, 64);
      return c.toDataURL("image/png");
    };
    return [draw(a), draw(b), draw("#3a3a3a"), draw("#0f8a7a")];
  }, [GREEN, RED]);
  return urls.map((u) => Buffer.from(u.split(",")[1], "base64"));
}

const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM || (existsSync("/usr/bin/chromium") ? "/usr/bin/chromium" : undefined),
  args: ["--no-sandbox", "--autoplay-policy=no-user-gesture-required"],
});

const probe = await browser.newContext();
const probePage = await probe.newPage();
await probePage.goto(base + "/app/");
await probePage.waitForTimeout(300);
await login(probePage, base);
const payload = await probePage.evaluate(async (id) => (await fetch("/api/playlist/" + id)).json(), ids.big);
const [GREEN_PNG, RED_PNG, GREY_PNG, TEAL_PNG] = await coverPngs(probePage);
await probe.close();
const first = payload.tracks[0];
const second = payload.tracks.find((t, i) => i > 0 && t.album?.cover && t.album.cover !== first.album?.cover);
if (!first?.album?.cover || !second?.album?.cover) throw new Error("the bench playlist needs two different sleeves");
const pathOf = (u) => new URL(u, "http://x/").pathname;
const COVER = new Map([
  [pathOf(first.album.cover), GREEN_PNG],
  [pathOf(second.album.cover), RED_PNG],
  ["/api/cover/podcast-theme-bench", TEAL_PNG],
]);
// The play cache stores the art the server proxies for the TRACK id under the
// album cover's key (playcache.cacheCoverFor), and Cover prefers that blob.
for (const [track, png] of [
  [first, GREEN_PNG],
  [second, RED_PNG],
])
  for (const id of [track.deezer_id, track.id, track.uuid])
    if (id) COVER.set(`/api/cover/${id}`, png);
say(`« ${first.title} » (${GREEN} → ${GREEN_AC}) → « ${second.title} » (${RED} → ${RED_AC})`);

async function context({ width, height, phone, reduced, eco }) {
  const ctx = await browser.newContext({
    viewport: { width, height },
    deviceScaleFactor: phone ? 2 : 1,
    isMobile: phone,
    hasTouch: phone,
    reducedMotion: reduced ? "reduce" : "no-preference",
  });
  await ctx.route(deezerHost, (r) => r.abort());
  await ctx.route(
    pathOn("/api/stream/"),
    (r) => r.fulfill({ status: 200, body: WAV, headers: { "Content-Type": "audio/wav", "Accept-Ranges": "none" } })
  );
  await ctx.route(pathOn("/api/cover/"), (r) => {
    const png = COVER.get(new URL(r.request().url()).pathname) || GREY_PNG;
    r.fulfill({ status: 200, contentType: "image/png", body: png });
  });
  await ctx.addInitScript((eco) => {
    try {
      localStorage.setItem("ui.theme", JSON.stringify("pochette"));
      localStorage.setItem("viz.eco", eco ? "true" : "false");
    } catch {
      /* no storage */
    }
  }, !!eco);
  return ctx;
}

async function openPlayer(ctx, { phone }) {
  const page = await ctx.newPage();
  page.on("pageerror", (e) => say("pageerror: " + e.message));
  await page.goto(base + "/app/");
  await login(page, base);
  await page.goto(base + "/app/");
  await page.waitForTimeout(600);
  await page.goto(base + "/app/#/playlist/" + ids.big);
  await page.waitForSelector(".row.track", { timeout: 60000 });
  await page.waitForTimeout(600);
  await page.locator(".row.track .titles").first().click();
  await page.waitForTimeout(1200);
  if (phone) {
    await page.locator("footer.player").click({ position: { x: 4, y: 4 } });
    await page.locator(".m").waitFor({ state: "visible", timeout: 20000 });
  } else {
    await page.locator('button[aria-label="Plein écran"]').first().click();
    await page.waitForSelector(".d .controls .pp", { timeout: 20000 });
  }
  await page.waitForTimeout(1400);
  return page;
}

async function sample(page, { twice }) {
  const requests = [];
  const onReq = (r) => {
    if (r.url().includes("/api/")) requests.push({ at: Date.now(), url: r.url().replace(base, "") });
  };
  page.on("request", onReq);
  const out = await page.evaluate(
    async ({ twice, fade }) => {
      const rows = [];
      const gaps = [];
      const canvas = document.createElement("canvas");
      canvas.width = canvas.height = 1;
      const ix = canvas.getContext("2d", { willReadFrequently: true });
      const toRgb = (css) => {
        ix.fillStyle = "#000000";
        ix.fillStyle = css;
        ix.clearRect(0, 0, 1, 1);
        ix.fillRect(0, 0, 1, 1);
        const d = ix.getImageData(0, 0, 1, 1).data;
        return [d[0], d[1], d[2]];
      };
      let long = 0;
      let observer;
      let clicked = false;
      try {
        observer = new PerformanceObserver((list) => {
          for (const e of list.getEntries()) long += e.duration;
        });
        observer.observe({ type: "longtask", buffered: false });
      } catch {
        /* no longtask */
      }
      const next = () => {
        const b = [...document.querySelectorAll(".d button, .m button")].find(
          (x) => x.getAttribute("aria-label") === "Suivant"
        );
        b?.click();
      };
      const t0 = performance.now();
      let last = t0;
      next();
      const loop = () => {
        const now = performance.now();
        gaps.push(now - last);
        last = now;
        const raw = getComputedStyle(document.documentElement).getPropertyValue("--cover-ac").trim();
        const blurred = [...document.querySelectorAll(".d .bg, .m .bg")].filter((e) => {
          const cs = getComputedStyle(e);
          return cs.backgroundImage !== "none" && (cs.filter || "").includes("blur");
        }).length;
        rows.push({
          t: +(now - t0).toFixed(1),
          ac: toRgb(raw),
          raw,
          blurred,
          op: [...document.querySelectorAll(".d .bg, .m .bg")].map((e) => +getComputedStyle(e).opacity),
        });
        if (twice && !clicked && now - t0 >= 240) {
          clicked = true;
          next();
        }
        if (now - t0 < fade + 900) requestAnimationFrame(loop);
      };
      requestAnimationFrame(loop);
      await new Promise((r) => setTimeout(r, fade + 1000));
      observer?.disconnect();
      return { rows, gaps: gaps.slice(2), long };
    },
    { twice, fade: FADE }
  );
  page.off("request", onReq);
  return { ...out, requests };
}

const countBackdrop = () => {
  const root = document.querySelector(".d") || document.querySelector(".m");
  if (!root) return { layers: 0, blurred: 0, glow: 0, glowBlur: 0, glowImage: 0 };
  const bgs = [...root.querySelectorAll(".bg")];
  const glows = [...root.querySelectorAll(".glow")];
  return {
    layers: bgs.length,
    blurred: bgs.filter((e) => {
      const cs = getComputedStyle(e);
      return cs.backgroundImage !== "none" && (cs.filter || "").includes("blur");
    }).length,
    glow: glows.length,
    glowBlur: glows.filter((e) => (getComputedStyle(e).filter || "").includes("blur")).length,
    glowImage: glows.filter((e) => getComputedStyle(e).backgroundImage !== "none").length,
  };
};

const readAccent = () => {
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = 1;
  const ix = canvas.getContext("2d", { willReadFrequently: true });
  const css = getComputedStyle(document.documentElement).getPropertyValue("--cover-ac").trim();
  ix.fillStyle = "#000000";
  ix.fillStyle = css;
  ix.clearRect(0, 0, 1, 1);
  ix.fillRect(0, 0, 1, 1);
  const d = ix.getImageData(0, 0, 1, 1).data;
  return [d[0], d[1], d[2]];
};
const rgb = (v) => {
  if (Array.isArray(v)) return v;
  const s = String(v ?? "").trim();
  if (s.startsWith("#")) return fromHex(s);
  const m = s.match(/-?\d+(\.\d+)?/g);
  return m ? m.slice(0, 3).map(Number) : null;
};
const dist3 = (a, b) => Math.hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]);
const near = (a, b, e = 3) => !!a && !!b && dist3(a, b) <= e;

for (const [label, size, phone] of [
  ["bureau 1280", { width: 1280, height: 800, phone: false }, false],
  ["téléphone 390", { width: 390, height: 844, phone: true }, true],
]) {
  const ctx = await context({ ...size, reduced: false });
  const page = await openPlayer(ctx, { phone });

  const rest = await page.evaluate(countBackdrop);
  check(rest.layers === 1 && rest.blurred === 1, `${label} : UNE image de fond floutée au repos`, JSON.stringify(rest));
  check(rest.glowBlur === 0 && rest.glowImage === 0, `${label} : le halo n'est ni une image ni un flou`, JSON.stringify(rest));

  const start = await page.evaluate(readAccent);
  const run = await sample(page, { twice: false });
  await page.waitForTimeout(FADE + 300);
  const end = await page.evaluate(readAccent);
  const { rows, gaps, long, requests } = run;

  check(near(start, fromHex(GREEN_AC), 4), `${label} : l'accent part de la pochette en cours`, `${start} pour ${GREEN_AC}`);
  check(near(end, fromHex(RED_AC), 4), `${label} : l'accent arrive sur la nouvelle pochette`, `${end} pour ${RED_AC}`);

  const firstChanged = rows.find((r) => !near(rgb(r.ac), start, 2));
  const settled = rows.find(
    (r) => near(rgb(r.ac), end, 2) && rows.slice(rows.indexOf(r)).every((x) => near(rgb(x.ac), end, 3))
  );
  // Halfway on the walk's own clock: it starts when the sleeve is decoded, not at the click.
  const half = firstChanged && settled ? (firstChanged.t + settled.t) / 2 : Infinity;
  const mid = rows.find((r) => r.t >= half);
  const midColour = mid ? rgb(mid.ac) : null;
  check(
    settled && settled.t >= 450 && settled.t <= 900,
    `${label} : la couleur est posée ${FADE} ms après le clic (${Math.round(settled?.t || 0)} ms mesurés)`,
    `premier mouvement ${firstChanged?.t} ms, posé ${settled?.t} ms`
  );
  check(
    !!midColour && !near(midColour, start, 12) && !near(midColour, end, 12),
    `${label} : à mi-course la couleur est ENTRE les deux (pas un saut)`,
    `milieu ${midColour}`
  );
  const total = dist3(start || [0, 0, 0], end || [0, 0, 0]);
  const jump = rows.reduce((m, r, i) => (i ? Math.max(m, dist3(rgb(r.ac), rgb(rows[i - 1].ac))) : m), 0);
  check(jump < total * 0.6, `${label} : aucun saut d'un cadre à l'autre (${jump.toFixed(1)} sur ${total.toFixed(1)})`, "");

  const hole = rows.filter((r) => Math.max(...r.op, 0) < 0.99);
  check(
    hole.length === 0,
    `${label} : le fond ne découvre jamais la page (${rows.length} cadres)`,
    hole.slice(0, 3).map((r) => `${r.t}ms ${r.op}`).join(" ; ")
  );
  const maxLayers = Math.max(...rows.map((r) => r.op.length));
  const maxBlurred = Math.max(...rows.map((r) => r.blurred));
  check(maxLayers <= 2, `${label} : au plus 2 couches de fond (${maxLayers} montées)`, "");
  check(
    maxBlurred <= 2 && maxBlurred >= 2,
    `${label} : DEUX images floutées pendant le fondu (${maxBlurred} au plus)`,
    rows.map((r) => r.blurred).join("")
  );
  check(rows.at(-1)?.blurred === 1, `${label} : le fond revient à une seule image`, `${rows.at(-1)?.blurred}`);
  const gap = Math.max(...gaps);
  check(gap < 250, `${label} : aucun gel de l'interface (${gap.toFixed(1)} ms max)`, `longtasks ${long.toFixed(1)} ms`);
  say(
    `${label} : accent ${start} → ${end}, posé à ${Math.round(settled?.t || 0)} ms, milieu ${midColour}, ` +
      `cadres ${rows.length}, couches ≤ ${maxLayers}, floutées ≤ ${maxBlurred}, ` +
      `pas max ${gap.toFixed(1)} ms, longtask ${long.toFixed(1)} ms`
  );

  const mine = [pathOf(first.album.cover), pathOf(second.album.cover)];
  const covers = requests.filter((r) => mine.includes(pathOf(r.url))).length;
  const tail = requests.filter((r) => r.at > Date.now() - 700);
  check(
    covers <= 6,
    `${label} : ${covers} requête(s) pour les deux pochettes du saut (fond, manche et rangées de la file)`,
    requests.map((r) => r.url).join(" ; ")
  );
  check(
    tail.length === 0,
    `${label} : plus aucune requête une fois posé (${tail.length} en fin de fenêtre)`,
    tail.map((r) => r.url).join(" ; ")
  );

  if (SHOTS) await page.screenshot({ path: resolve(SHOTS, `theme-${phone ? "phone" : "desktop"}.png`) });
  await ctx.close();

  const rapid = await context({ ...size, reduced: false });
  const rapidPage = await openPlayer(rapid, { phone });
  if (SHOTS) {
    await rapidPage.evaluate(() => {
      const b = [...document.querySelectorAll(".d button, .m button")].find((x) => x.getAttribute("aria-label") === "Suivant");
      b?.click();
    });
    await rapidPage.waitForTimeout(300);
    await rapidPage.screenshot({ path: resolve(SHOTS, `theme-${phone ? "phone" : "desktop"}-mid.png`) });
    await rapidPage.waitForTimeout(800);
  }
  const twice = await sample(rapidPage, { twice: true });
  const deepest = Math.min(...twice.rows.map((r) => Math.max(...r.op, 0)));
  check(
    deepest >= 0.9,
    `${label} : deux sauts rapprochés ne découvrent pas le fond (${(100 - deepest * 100).toFixed(1)} % au pire)`,
    twice.rows
      .filter((r) => Math.max(...r.op, 0) < 0.99)
      .slice(0, 3)
      .map((r) => `${r.t}ms ${r.op}`)
      .join(" ; ")
  );
  check(
    Math.max(...twice.rows.map((r) => r.op.length)) <= 2,
    `${label} : la rafale reste bornée à 2 couches`,
    `${Math.max(...twice.rows.map((r) => r.op.length))}`
  );
  check(
    Math.max(...twice.rows.map((r) => r.blurred)) <= 2,
    `${label} : la rafale ne floute jamais plus de 2 images`,
    `${Math.max(...twice.rows.map((r) => r.blurred))}`
  );
  await rapid.close();
}

{
  const ctx = await context({ width: 1280, height: 800, phone: false, reduced: true });
  const page = await openPlayer(ctx, { phone: false });
  const before = await page.evaluate(readAccent);
  const motion = await page.evaluate(() => ({
    rootTransition: getComputedStyle(document.documentElement).transitionProperty,
    bgAnimation: getComputedStyle(document.querySelector(".d .bg")).animationName,
  }));
  const { rows } = await sample(page, { twice: false });
  const firstFrame = rows.find((r) => r.t > 16) || rows[0];
  check(motion.rootTransition === "none", "reduced motion : aucune transition sur --cover-ac", motion.rootTransition);
  check(motion.bgAnimation === "none", "reduced motion : aucune animation de fond", motion.bgAnimation);
  check(
    !near(rgb(firstFrame.ac), before, 2),
    "reduced motion : la couleur est la nouvelle dès le premier cadre",
    `${before} → ${firstFrame.ac} à ${firstFrame.t} ms`
  );
  const hole = rows.filter((r) => Math.max(...r.op, 0) < 0.99);
  check(hole.length === 0, "reduced motion : le fond reste opaque", `${hole.length}`);
  await ctx.close();
}

// Eco mode: a flat theme ground. No blurred image, no filter, no image fade.
for (const [label, size, phone] of [
  ["éco bureau 1280", { width: 1280, height: 800, phone: false }, false],
  ["éco téléphone 390", { width: 390, height: 844, phone: true }, true],
]) {
  const ctx = await context({ ...size, reduced: false, eco: true });
  const page = await openPlayer(ctx, { phone });
  const flat = await page.evaluate(() => {
    const root = document.querySelector(".d") || document.querySelector(".m");
    const canvas = document.createElement("canvas");
    canvas.width = canvas.height = 1;
    const ix = canvas.getContext("2d", { willReadFrequently: true });
    const toRgb = (css) => {
      ix.fillStyle = "#000000";
      ix.fillStyle = css;
      ix.clearRect(0, 0, 1, 1);
      ix.fillRect(0, 0, 1, 1);
      const d = ix.getImageData(0, 0, 1, 1).data;
      return [d[0], d[1], d[2]];
    };
    const bgs = [...root.querySelectorAll(".bg")];
    const glows = [...root.querySelectorAll(".glow")];
    const filtered = [...root.querySelectorAll("*")].filter((e) => (getComputedStyle(e).filter || "").includes("blur")).length;
    const animated = [...root.querySelectorAll(".bg")].filter((e) => getComputedStyle(e).animationName !== "none").length;
    return {
      bgs: bgs.length,
      glows: glows.length,
      filtered,
      animated,
      ground: toRgb(getComputedStyle(root).backgroundColor),
      theme: toRgb(getComputedStyle(document.documentElement).getPropertyValue("--bg").trim()),
    };
  });
  check(flat.bgs === 0, `${label} : aucune image de fond`, `${flat.bgs}`);
  check(flat.glows === 0, `${label} : aucun halo`, `${flat.glows}`);
  check(flat.filtered === 0, `${label} : aucun filter: blur dans le lecteur`, `${flat.filtered}`);
  check(flat.animated === 0, `${label} : aucun fondu d'image`, `${flat.animated}`);
  check(
    !!flat.ground && !!flat.theme && flat.ground.join() === flat.theme.join(),
    `${label} : fond plat du thème`,
    `${flat.ground} / ${flat.theme}`
  );
  const before = await page.evaluate(readAccent);
  await page.evaluate(() => {
    const b = [...document.querySelectorAll(".d button, .m button")].find((x) => x.getAttribute("aria-label") === "Suivant");
    b?.click();
  });
  await page.waitForTimeout(500);
  const after = await page.evaluate(() => {
    const root = document.querySelector(".d") || document.querySelector(".m");
    return {
      bgs: root.querySelectorAll(".bg").length,
      filtered: [...root.querySelectorAll("*")].filter((e) => (getComputedStyle(e).filter || "").includes("blur")).length,
      accent: getComputedStyle(document.documentElement).getPropertyValue("--cover-ac").trim(),
    };
  });
  check(after.bgs === 0 && after.filtered === 0, `${label} : toujours rien après un saut`, JSON.stringify(after));
  check(after.accent !== "", `${label} : l'accent Pochette vit encore (${before} → ${after.accent.slice(0, 22)})`, "");
  if (SHOTS) await page.screenshot({ path: resolve(SHOTS, `theme-eco-${phone ? "phone" : "desktop"}.png`) });
  await ctx.close();
}

{
  const ctx = await context({ width: 1280, height: 800, phone: false, reduced: false });
  await ctx.addInitScript(() => {
    try {
      localStorage.setItem("ui.coverAc", JSON.stringify("#123456"));
    } catch {
      /* no storage */
    }
    window.__firstFrames = [];
    const read = () => {
      const canvas = document.createElement("canvas");
      canvas.width = canvas.height = 1;
      const ix = canvas.getContext("2d");
      ix.fillStyle = "#000000";
      ix.fillStyle = getComputedStyle(document.documentElement).getPropertyValue("--cover-ac").trim();
      ix.fillRect(0, 0, 1, 1);
      const d = ix.getImageData(0, 0, 1, 1).data;
      window.__firstFrames.push([d[0], d[1], d[2]]);
    };
    requestAnimationFrame(() => {
      read();
      requestAnimationFrame(read);
    });
  });
  const page = await ctx.newPage();
  await page.goto(base + "/app/");
  await page.waitForTimeout(200);
  const early = await page.evaluate(() => window.__firstFrames);
  check(near(early[0], fromHex("#123456"), 1), "démarrage : la première image peint l'accent mémorisé", early[0]);
  check(near(early[1], fromHex("#123456"), 1), "démarrage : aucune transition depuis le repli", early[1]);
  await ctx.close();
}

await browser.close();
stop();
console.log(state.failed ? `\n${state.failed} check(s) failed` : "\nall theme checks passed");
process.exit(state.failed ? 1 : 0);
