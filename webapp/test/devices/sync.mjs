#!/usr/bin/env node
// Two devices of one account: what one changes on the SERVER, the other shows —
// in the foreground at once, in the background not at all until it comes back.
//
//   node test/devices/sync.mjs [--shots <dir>]
import { startBench, until, sleep, arg, PC, PHONE } from "../remote/kit.mjs";

const b = await startBench({ shots: arg("shots") });
const { check } = b;
const call = (page, name, ...args) =>
  page.evaluate(async ({ name, args }) => (await import("/app/src/lib/api.js")).api[name](...args), { name, args });
const hide = (page, is) =>
  page.evaluate((is) => {
    Object.defineProperty(document, "hidden", { configurable: true, get: () => is });
    Object.defineProperty(document, "visibilityState", { configurable: true, get: () => (is ? "hidden" : "visible") });
    document.dispatchEvent(new Event("visibilitychange"));
  }, is);
const hearts = (page) =>
  page.evaluate(async () => {
    const { favorites } = await import("/app/src/lib/stores.js");
    let s;
    favorites.subscribe((v) => (s = v))();
    return [...s];
  });
const names = (page) =>
  page.evaluate(async () => {
    const { playlists } = await import("/app/src/lib/stores.js");
    let s;
    playlists.subscribe((v) => (s = v))();
    return (s || []).map((p) => `${p.title}/${p.nb_tracks}`);
  });
const LONG = 26000; // three times the pace of two devices awake (8 s), and room for a loaded machine

let failure = null;
try {
  const { page: pc } = await b.openApp("owner", "Owner1", PC);
  const { page: phone } = await b.openApp("owner", "Owner1", PHONE);
  await phone.evaluate(() => (location.hash = "#/library"));
  await until(async () => (await names(phone)) && true);
  await sleep(6000); // both have said they are here
  const [alpha, bravo] = b.tracks;
  const seen = b.record(phone);

  await call(pc, "favorite", alpha.id, true);
  let r = await until(async () => (await hearts(phone)).includes(alpha.id), { timeout: LONG });
  check("a heart on the PC shows on the phone in front of its owner", !!r.value, `${r.ms} ms`);

  const playlist = await call(pc, "createPlaylist", "Route", [alpha.id]);
  r = await until(async () => (await names(phone)).includes("Route/1"), { timeout: LONG });
  check("a playlist made on the PC shows in the phone's list", !!r.value, `${r.ms} ms`);

  await phone.evaluate((id) => (location.hash = `#/playlist/${id}`), playlist.id);
  await phone.waitForSelector("text=Alpha");
  await call(pc, "addToPlaylist", playlist.id, [bravo.id]);
  r = await until(async () => await phone.$("main >> text=Bravo"), { timeout: LONG });
  check("a title added on the PC shows on the phone's open playlist", !!r.value, `${r.ms} ms`);

  await hide(phone, true);
  await sleep(6500); // silent and out of sight: its last word is said
  seen.length = 0;
  await call(pc, "favorite", bravo.id, true);
  await call(pc, "addToPlaylist", playlist.id, [b.tracks[2].id]);
  await sleep(12000);
  check("in the background the phone asks nothing", seen.length === 0, seen.map((x) => x.path).join(", "));
  await hide(phone, false);
  r = await until(async () => (await phone.$("main >> text=Charlie")) && (await hearts(phone)).includes(bravo.id), { timeout: LONG });
  check("back in front, it shows both changes", !!r.value, `${r.ms} ms, ${seen.map((x) => x.path.replace(playlist.id, "<id>")).join(", ")}`);

  await sleep(9000);
  seen.length = 0;
  await sleep(20000);
  const extra = seen.filter((x) => x.path !== "/api/remote/here");
  check("nothing changes: nothing is read again", extra.length === 0, extra.map((x) => x.path).join(", "));
} catch (e) {
  failure = e;
}
await b.end(failure);
