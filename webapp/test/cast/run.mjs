#!/usr/bin/env node
// « Diffuser »: the real app makes a link, a television-sized page that has no
// account opens it, and the phone drives it — against a real server, with the
// sound really decoded.
//
//   node test/cast/run.mjs [--shots <dir>]
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { startBench, playerOf, until, sleep, arg, PC, PHONE } from "../remote/kit.mjs";

const dir = mkdtempSync(join(tmpdir(), "nscast-"));
process.on("exit", () => rmSync(dir, { recursive: true, force: true }));
const b = await startBench({ shots: arg("shots"), env: { BENCH_DIR: dir, BENCH_SECONDS: "60", BENCH_COVERS: "1" } });
const { check, shot } = b;
const TV = { width: 1920, height: 1080 };

const play = (page, order) =>
  page.evaluate(async (order) => {
    const { api } = await import("/app/src/lib/api.js");
    const { player } = await import("/app/src/lib/stores.js");
    const { tracks } = await api.get("/me/local");
    const by = Object.fromEntries(tracks.map((t) => [t.title, t]));
    player.playQueue(order.map((x) => by[x]), 0);
  }, order);
const verb = (page, name, ...args) =>
  page.evaluate(async ({ name, args }) => (await import("/app/src/lib/stores.js")).player[name](...args), { name, args });
const heard = (page) =>
  page.evaluate(() => {
    const a = document.getElementById("audio");
    return { t: a.currentTime, paused: a.paused, src: a.currentSrc, volume: a.volume, title: document.getElementById("title").textContent };
  });
const noted = (page) =>
  page.evaluate(() => (document.body.classList.contains("noted") ? document.getElementById("note-title").textContent : ""));
const openDiffuser = async (page) => {
  if (!(await page.$("div.m"))) {
    await page.click("footer.player .now");
    await page.waitForSelector("div.m");
  }
  await page.locator('button[aria-label^="Appareils"]:visible').first().click();
  await page.waitForSelector('[role="dialog"][aria-label="Appareils"]');
  await page.click("text=Diffuser sur un écran");
  await page.waitForSelector('[role="dialog"][aria-label="Diffuser"] .qr svg');
};
/** A browser that opens the link: no session of ours, no help from us. */
async function screen(url, { viewport = TV, init = null } = {}) {
  const context = await b.browser.newContext({ viewport });
  context.setDefaultTimeout(120000);
  const page = await context.newPage();
  page.on("pageerror", (e) => b.errors.push(`screen: ${e}`));
  if (init) await page.addInitScript(init);
  const seen = b.record(page);
  await page.goto(url);
  return { context, page, seen };
}

let failure = null;
try {
  const { page: phone } = await b.openApp("owner", "Owner1", PHONE);
  await play(phone, ["Alpha", "Bravo", "Charlie", "Delta"]);
  await until(async () => (await playerOf(phone)).t > 1);
  await openDiffuser(phone);
  await shot(phone, "1-phone-diffuser");
  const link = await phone.evaluate(async () => {
    const { api } = await import("/app/src/lib/api.js");
    return (await api.castLinks()).links[0];
  });
  const url = b.origin + link.path;

  // -- the screen opens ---------------------------------------------------------------
  const tv = await screen(url);
  let r = await until(async () => (await noted(tv.page)) === "Prêt à diffuser");
  check("the link makes a screen that waits for its first title", !!r.value);
  await shot(tv.page, "2-tv-ready");
  r = await until(() => phone.$("text=Écran connecté"));
  check("the phone sees it", !!r.value, `${r.ms} ms`);
  await shot(phone, "3-phone-connected");
  await phone.click("text=Y lancer ma file");
  r = await until(async () => (await heard(tv.page)).t > 1 && (await heard(tv.page)).title === "Alpha");
  check("one tap: the phone's queue plays there", !!r.value, `${r.ms} ms`);
  check("…in Opus, and the page never sees an id", /q=OPUS_320/.test((await heard(tv.page)).src) && !tv.seen.some((x) => /[0-9a-f]{8}-[0-9a-f]{4}/.test(x.path)));
  const p = await playerOf(phone);
  check("the phone shows the screen's own state", p.queue.length === 4 && p.playing, p.queue.join(", "));
  await sleep(2500);
  await shot(phone, "4-phone-driving");
  await shot(tv.page, "5-tv-title");

  // -- driving it -------------------------------------------------------------------------
  let t0 = Date.now();
  await verb(phone, "skipNext");
  r = await until(async () => (await heard(tv.page)).title === "Bravo" && (await heard(tv.page)).t > 0.2);
  check("« Suivant »", !!r.value, `${Date.now() - t0} ms`);
  await phone.evaluate(async () => (await import("/app/src/lib/stores.js")).seekTo.set(40));
  r = await until(async () => {
    const at = await tv.page.evaluate(() => document.getElementById("cur").textContent);
    return /^0:4\d$/.test(at) && !(await heard(tv.page)).paused;
  });
  check("a seek lands, before the file is whole or after", !!r.value, `${r.ms} ms`);
  await verb(phone, "setVolume", 0.3);
  r = await until(async () => (await heard(tv.page)).volume < 0.31);
  check("the volume follows", !!r.value, `${(await heard(tv.page)).volume} / ${(await playerOf(phone)).volume}`);
  await verb(phone, "setVolume", 1);
  await verb(phone, "pause");
  r = await until(async () => (await heard(tv.page)).paused);
  check("pause", !!r.value, `${r.ms} ms`);
  await verb(phone, "play");
  await until(async () => !(await heard(tv.page)).paused);
  for (const [view, name] of [["next", "6-tv-next"], ["animation", "7-tv-animation"]]) {
    await phone.evaluate(async ({ id, view }) => (await import("/app/src/lib/api.js")).api.castSet(id, { view }), { id: link.id, view });
    r = await until(() => tv.page.$(`body[data-view=${view}]`));
    check(`the driver chooses what it shows: ${view}`, !!r.value);
    await sleep(2500);
    await shot(tv.page, name);
  }
  // The remote control of the television: its « pause » key, seen by the phone.
  await tv.page.keyboard.press("Enter");
  r = await until(async () => !(await playerOf(phone)).playing);
  check("OK on the television's remote pauses, and the phone shows it", !!r.value, `${r.ms} ms`);
  await tv.page.keyboard.press("Enter");
  await until(async () => (await playerOf(phone)).playing);

  // -- on its own, and how quiet it is --------------------------------------------------------
  await phone.click(".pill .quit");
  r = await until(async () => (await playerOf(phone)).queue.length === 4 && !(await playerOf(phone)).playing);
  check("letting go gives the phone its own queue back, paused", !!r.value);
  r = await until(async () => (await heard(tv.page)).title === "Charlie", { timeout: 90000 });
  check("the screen goes on to the next title by itself", !!r.value);
  await sleep(14000);
  tv.seen.length = 0;
  await sleep(20000);
  check("alone, it asks 4 times in 20 s at most", tv.seen.length <= 6, tv.seen.map((x) => x.path.split("/").pop()).join(", "));

  // -- outages ---------------------------------------------------------------------------------
  await tv.context.setOffline(true);
  r = await until(() => tv.page.$("body.lost"));
  check("a lost network is said, and the sound goes on", !!r.value && !(await heard(tv.page)).paused);
  await tv.context.setOffline(false);
  r = await until(async () => !(await tv.page.$("body.lost")));
  check("…and it comes back alone", !!r.value, `${r.ms} ms`);
  const before = await heard(tv.page);
  await b.restartServer(1500);
  r = await until(async () => {
    const h = await heard(tv.page);
    return !h.paused && !(await tv.page.$("body.lost")) && h.title && (h.title !== before.title || h.t > before.t + 3);
  }, { timeout: 90000 });
  check("a restarted server finds the queue where it was", !!r.value, (await heard(tv.page)).title);

  // -- a second page, then the link is cut -------------------------------------------------------
  const other = await screen(url, { viewport: PC });
  r = await until(async () => /déjà ouverte/.test(await noted(other.page)));
  check("a second page waits its turn", !!r.value);
  await other.context.close();
  await phone.evaluate(async (id) => (await import("/app/src/lib/api.js")).api.castCut(id), link.id);
  r = await until(async () => /terminée/.test(await noted(tv.page)));
  check("a cut link stops it", !!r.value && (await heard(tv.page)).paused, `${r.ms} ms`);
  await shot(tv.page, "8-tv-over");
  await tv.context.close();

  // -- a television with no camera, and a browser with no Opus --------------------------------------
  const old = await screen(b.origin + "/tv", {
    init: () => {
      const can = HTMLMediaElement.prototype.canPlayType;
      HTMLMediaElement.prototype.canPlayType = function (t) {
        return /ogg|opus|flac/.test(t) ? "" : can.call(this, t);
      };
      Object.defineProperty(navigator, "mediaCapabilities", { value: undefined });
    },
  });
  const code = await old.page.waitForFunction(() => {
    const t = document.getElementById("code-text").textContent;
    return document.querySelector("#qr svg") && t.length === 7 && t;
  });
  await shot(old.page, "9-tv-code");
  await openDiffuser(phone);
  await phone.fill("#screen-code", await code.jsonValue());
  await phone.click('[aria-label="Relier cet écran"]');
  r = await until(async () => (await noted(old.page)) === "Prêt à diffuser");
  check("the code typed on the phone opens the screen", !!r.value, `${r.ms} ms`);
  await until(() => phone.$("text=Écran connecté"));
  await phone.click("text=Y lancer ma file");
  // This Chromium has no AAC: it says so, fails for real, and MP3 is what is left.
  const aac = await old.page.evaluate(() => !!document.createElement("audio").canPlayType("audio/mp4; codecs=\"mp4a.40.2\""));
  r = await until(async () => (await heard(old.page)).t > 1, { timeout: 90000 });
  check(`no Opus: it is sent ${aac ? "AAC" : "MP3"}`, new RegExp(aac ? "q=AAC_256" : "q=MP3_320").test((await heard(old.page)).src), `${r.ms} ms`);
  await old.page.setViewportSize(PHONE);
  await sleep(800);
  await shot(old.page, "10-phone-as-screen");
  await old.context.close();
} catch (e) {
  failure = e;
}
await b.end(failure);
