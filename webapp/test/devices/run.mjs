#!/usr/bin/env node
// « Appareils »: two devices of ONE account, each the real app in its own
// browser context, against a real server.
//
//   node test/devices/run.mjs [--shots <dir>]
//
// The PC plays; the phone takes control in one tap and must show what the PC
// plays without sending it anything; it drives it, a heart goes to the server
// alone, a network cut and a server restart heal by themselves, and letting go
// gives the phone its own queue back. Then the other way round. Needs a browser,
// so it is not part of `npm test`.

import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { startBench, playerOf, until, sleep, arg, PC, PHONE } from "../remote/kit.mjs";

const dir = mkdtempSync(join(tmpdir(), "nsdevices-"));
process.on("exit", () => rmSync(dir, { recursive: true, force: true }));
const b = await startBench({ shots: arg("shots"), env: { BENCH_DIR: dir, BENCH_SECONDS: "120" } });
const { check, shot } = b;

const play = (page, order) =>
  page.evaluate(async (order) => {
    const { api } = await import("/app/src/lib/api.js");
    const { player } = await import("/app/src/lib/stores.js");
    const { tracks } = await api.get("/me/local");
    const by = Object.fromEntries(tracks.map((t) => [t.title, t]));
    player.playQueue(order.map((x) => by[x]), 0);
  }, order);
const cmds = (seen) => seen.filter((r) => r.path === "/api/remote/cmd").map((r) => JSON.parse(r.body).op);
const openDevices = async (page) => {
  await page.locator('button[aria-label^="Appareils"]:visible').first().click();
  await page.waitForSelector('[role="dialog"][aria-label="Appareils"]');
};
const openPlayer = async (page) => {
  if (await page.$("div.m")) return;
  await page.click("footer.player .now");
  await page.waitForSelector("div.m");
};

let failure = null;
try {
  const { page: pc } = await b.openApp("owner", "Owner1", PC, {
    userAgent: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36",
  });
  const { page: phone, context: phoneCtx } = await b.openApp("owner", "Owner1", PHONE, {
    userAgent: "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36",
  });
  // The phone has its own queue, paused somewhere.
  await play(phone, ["Charlie", "Delta"]);
  await until(async () => (await playerOf(phone)).t > 1);
  await phone.evaluate(async () => (await import("/app/src/lib/stores.js")).player.pause());
  const own = await playerOf(phone);
  await play(pc, ["Alpha", "Bravo", "Charlie", "Delta"]);
  await until(async () => (await playerOf(pc)).t > 1);
  await pc.evaluate(async () => (await import("/app/src/lib/stores.js")).player.cycleRepeat());

  // -- taking control: phone → PC -------------------------------------------------
  const sent = b.record(phone);
  await openPlayer(phone);
  await openDevices(phone);
  const row = phone.locator(".dev", { hasText: "Windows · Chrome" });
  const listed = await until(async () => /Alpha/.test(await row.textContent()), { timeout: 60000 });
  check("the phone lists the PC and what it plays", !!listed.value, `${listed.ms} ms`);
  await shot(phone, "1-phone-devices");
  let t0 = Date.now();
  await row.locator("button.pick").click();
  let r = await until(async () => (await playerOf(phone)).title === "Alpha");
  check("one tap: the phone shows the PC's title", !!r.value, `${Date.now() - t0} ms`);
  const near = await playerOf(phone);
  const truth = await playerOf(pc);
  check("…at the PC's position, playing", near.playing && Math.abs(near.t - truth.t) < 1.5, `${near.t.toFixed(1)} / ${truth.t.toFixed(1)} s`);
  r = await until(async () => (await playerOf(phone)).queue.length === 4, { timeout: 60000 });
  check("…then its whole queue, once the PC has answered", !!r.value, `${Date.now() - t0} ms`);
  const st = await playerOf(phone);
  check("…and its modes", st.repeat === "all" && truth.repeat === "all", st.repeat);
  await sleep(1500);
  check("taking control sent the PC no command", cmds(sent).length === 0, JSON.stringify(cmds(sent)));
  const still = await playerOf(pc);
  check("…and the PC never stopped", still.playing && still.title === "Alpha" && still.t > truth.t);
  const chip = await until(async () => await pc.textContent(".chip .l1"));
  check("the PC says it is driven, by whom", /Android/.test(chip.value || ""), chip.value || "");
  await shot(phone, "2-phone-driving");
  await shot(pc, "3-pc-driven");

  // -- one action, the fewest requests ----------------------------------------------
  sent.length = 0;
  t0 = Date.now();
  await phone.locator('div.m button[aria-label="Suivant"]').click();
  r = await until(async () => (await playerOf(pc)).title === "Bravo");
  check("« Suivant » on the phone moves the PC", !!r.value, `${Date.now() - t0} ms`);
  check("…with one command", cmds(sent).join() === "next", cmds(sent).join());
  sent.length = 0;
  await phone.evaluate(async () => {
    const { toggleFavorite } = await import("/app/src/lib/actions.js");
    const { player } = await import("/app/src/lib/stores.js");
    let s;
    player.subscribe((v) => (s = v))();
    await toggleFavorite(s.queue[s.index]);
  });
  const writes = sent.filter((x) => x.method !== "GET" && !/\/(remote\/here|analyses)$/.test(x.path));
  check("a heart is ONE request, to the server, none to the player", writes.length === 1 && !cmds(sent).length, writes.map((x) => `${x.method} ${x.path}`).join(", "));

  // -- cuts -----------------------------------------------------------------------------
  await phoneCtx.setOffline(true);
  r = await until(async () => /Reconnexion/.test((await phone.textContent(".pill .l2")) || ""), { timeout: 60000 });
  check("the phone's network drops: it says so", !!r.value);
  await pc.evaluate(async () => (await import("/app/src/lib/stores.js")).player.jump(3));
  await sleep(500);
  t0 = Date.now();
  await phoneCtx.setOffline(false);
  r = await until(async () => (await playerOf(phone)).title === "Delta", { timeout: 60000 });
  check("…and it comes back with what changed meanwhile", !!r.value, `${Date.now() - t0} ms`);

  t0 = Date.now();
  await b.restartServer(1500);
  r = await until(
    async () => {
      await phone.evaluate(async () => (await import("/app/src/lib/stores.js")).player.jump(0));
      return (await playerOf(pc)).index === 0;
    },
    { timeout: 60000, every: 1500 }
  );
  check("the server restarts: the phone drives the PC again by itself", !!r.value, `${Date.now() - t0} ms`);

  // -- a reload keeps driving, letting go gives the queue back ----------------------------
  await phone.reload();
  await phone.waitForSelector("footer.player", { state: "attached", timeout: 60000 });
  r = await until(async () => (await playerOf(phone)).queue.length === 4 && (await phone.$(".pill")), { timeout: 60000 });
  check("a reload of the phone goes on driving", !!r.value, `${r.ms} ms`);
  await phone.click(".pill .quit");
  r = await until(async () => (await playerOf(phone)).title === own.title);
  const back = await playerOf(phone);
  check(
    "« Quitter »: the phone has its own queue again, where it was, paused",
    !!r.value && back.queue.join() === own.queue.join() && Math.abs(back.t - own.t) < 2.5 && !back.playing && back.repeat === own.repeat,
    `${back.title} at ${back.t.toFixed(1)} s (was ${own.t.toFixed(1)})`
  );
  check("…and the PC plays on", (await playerOf(pc)).playing);
  await phone.evaluate(async () => (await import("/app/src/lib/stores.js")).player.play());
  const t1 = (await playerOf(phone)).t;
  r = await until(async () => (await playerOf(phone)).t > t1 + 0.5);
  check("…and its own sound works again", !!r.value);

  // -- the other way: PC → phone, then the phone takes itself back ----------------------------
  const sentPc = b.record(pc);
  await openDevices(pc);
  const row2 = pc.locator(".dev", { hasText: "Android" });
  await until(async () => /Charlie/.test(await row2.textContent()), { timeout: 60000 });
  await shot(pc, "4-pc-devices");
  const pcOwn = await playerOf(pc);
  t0 = Date.now();
  await row2.locator("button.pick").click();
  r = await until(async () => (await playerOf(pc)).title === "Charlie");
  check("the PC takes the phone: the phone's title comes to the PC", !!r.value, `${Date.now() - t0} ms`);
  const phoneState = await playerOf(phone);
  check("…the phone's stays its own", phoneState.title === "Charlie" && phoneState.playing && /^Charlie,Delta/.test(phoneState.queue.join()), JSON.stringify(phoneState));
  check("…no command was sent", cmds(sentPc).length === 0);
  r = await until(async () => await phone.$(".chip .cut"), { timeout: 60000 });
  await shot(pc, "5-pc-driving");
  await shot(phone, "6-phone-driven");
  await phone.click(".chip .cut");
  r = await until(async () => (await playerOf(pc)).queue.length === pcOwn.queue.length && !(await pc.$(".pill")));
  check("« Reprendre » on the phone ends it, and the PC has its own queue", !!r.value, `${r.ms} ms`);
  check("…paused: nothing starts by itself", !(await playerOf(pc)).playing);
} catch (e) {
  failure = e;
}
await b.end(failure);
