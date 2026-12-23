#!/usr/bin/env node
// The two public links that play (a title, a playlist) in browsers that decode
// different things: Opus when they can, what they have left when they cannot.
//
//   node test/cast/shared.mjs [--shots <dir>]
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { startBench, until, arg, PC, PHONE } from "../remote/kit.mjs";

const dir = mkdtempSync(join(tmpdir(), "nsshared-"));
process.on("exit", () => rmSync(dir, { recursive: true, force: true }));
const b = await startBench({ shots: arg("shots"), env: { BENCH_DIR: dir, BENCH_SECONDS: "60", BENCH_COVERS: "1" } });
const { check, shot } = b;

/** A browser that says it has no Opus nor FLAC, and does not: such a file fails. */
const noOpus = () => {
  const can = HTMLMediaElement.prototype.canPlayType;
  HTMLMediaElement.prototype.canPlayType = function (t) {
    return /ogg|opus|flac/.test(t) ? "" : can.call(this, t);
  };
  Object.defineProperty(navigator, "mediaCapabilities", { value: undefined });
};
async function guest(url, init, viewport) {
  const context = await b.browser.newContext({ viewport });
  context.setDefaultTimeout(120000);
  const page = await context.newPage();
  page.on("pageerror", (e) => b.errors.push(`guest: ${e}`));
  if (init) await page.addInitScript(init);
  await page.goto(url);
  return page;
}
const heard = (page) =>
  page.evaluate(() => {
    const a = document.querySelector("audio");
    return a ? { t: a.currentTime, src: a.currentSrc || a.src, paused: a.paused } : { t: 0, src: "" };
  });

let failure = null;
try {
  const { page: owner } = await b.openApp("owner", "Owner1", PC);
  const links = await owner.evaluate(async () => {
    const { api } = await import("/app/src/lib/api.js");
    const { tracks } = await api.get("/me/local");
    const track = await api.createTrackShare(tracks[0].id);
    const list = await api.createPlaylist("À partager", tracks.slice(0, 3).map((t) => t.id));
    const playlist = await api.createPlaylistShare(list.id);
    return { track, playlist };
  });
  const path = (l) => new URL(l.link.url, b.origin).pathname;
  const token = path(links.playlist).split("/").pop();

  for (const [what, init, wanted] of [
    ["with Opus", null, /^(?!.*[?&]q=(AAC|MP3))/],
    ["without Opus", noOpus, /q=(AAC|MP3)/],
  ]) {
    const page = await guest(b.origin + path(links.track), init, PHONE);
    await page.click("#play");
    const r = await until(async () => (await heard(page)).t > 1, { timeout: 90000 });
    const h = await heard(page);
    check(`shared title, ${what}`, !!r.value && wanted.test(h.src), `${r.ms} ms, ${h.src.split("/").pop()}`);
    await shot(page, `title-${init ? "no-" : ""}opus`);
    await page.context().close();

    const list = await guest(`${b.app}#/shared/playlist/${token}`, init, PHONE);
    await list.click(".btn-primary.big");
    const s = await until(async () => (await heard(list)).t > 1, { timeout: 90000 });
    const k = await heard(list);
    check(`shared playlist, ${what}`, !!s.value && wanted.test(k.src), `${s.ms} ms, ${k.src.split("/").pop()}`);
    await shot(list, `playlist-${init ? "no-" : ""}opus`);
    await list.context().close();
  }
} catch (e) {
  failure = e;
}
await b.end(failure);
