#!/usr/bin/env node
// The QR code a television shows (/tv), read off the picture of the page itself,
// then followed the ways a person has: another app's camera (signed in, signed
// out, a tab already open, the Android page that offers the app), and the
// camera or a photo inside « Diffuser ».
//
//   node test/scan/run.mjs [--shots <dir>]
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { startBench, until, arg, PC, PHONE } from "../remote/kit.mjs";

const jsQR = createRequire(import.meta.url).resolve("jsqr");
const dir = mkdtempSync(join(tmpdir(), "nsscan-"));
process.on("exit", () => rmSync(dir, { recursive: true, force: true }));
const b = await startBench({ shots: arg("shots"), env: { BENCH_DIR: dir, BENCH_SECONDS: "30" } });
const { check, shot } = b;
const ANDROID = "Mozilla/5.0 (Linux; Android 16; Pixel 9) AppleWebKit/537.36 Chrome/150.0.0.0 Mobile Safari/537.36";

/** A television on /tv: its picture, and what a phone's camera reads in it. */
async function television() {
  const page = await b.browser.newPage({ viewport: { width: 1280, height: 720 } });
  page.on("pageerror", (e) => b.errors.push(`tv: ${e}`));
  await page.goto(b.origin + "/tv");
  await page.waitForFunction(() => document.querySelector("#qr svg") && document.getElementById("code-text").textContent.length === 7);
  await page.waitForTimeout(500);
  const png = (await page.screenshot()).toString("base64");
  const reader = await b.browser.newPage();
  await reader.addScriptTag({ path: jsQR });
  const link = await reader.evaluate(async (png) => {
    const img = await createImageBitmap(await (await fetch(`data:image/png;base64,${png}`)).blob());
    const g = Object.assign(document.createElement("canvas"), { width: img.width, height: img.height }).getContext("2d");
    g.drawImage(img, 0, 0);
    return jsQR(g.getImageData(0, 0, img.width, img.height).data, img.width, img.height)?.data;
  }, png);
  await reader.close();
  return {
    page,
    png,
    link,
    linked: () => until(() => page.evaluate(() => document.getElementById("note-title").textContent === "Prêt à diffuser")),
  };
}
const connected = (page) => until(() => page.locator('[role="dialog"][aria-label="Diffuser"] .state.ok').count());
/** The screen is cut, so that the next one starts from nothing. */
async function done(page, tv) {
  await page.click('[role="dialog"][aria-label="Diffuser"] >> text=Arrêter');
  await page.waitForSelector('[role="dialog"][aria-label="Diffuser"]', { state: "detached" });
  await tv.page.close();
}
async function openDiffuser(page) {
  await page.evaluate(async () => (await import("/app/src/lib/stores.js")).screenSheet.set({}));
  await page.waitForSelector("#screen-code");
}
/** The camera films `png`, a little askew, as a hand holds a phone. */
const films = (page, png) =>
  page.evaluate(async (png) => {
    const img = await createImageBitmap(await (await fetch(`data:image/png;base64,${png}`)).blob());
    const c = Object.assign(document.createElement("canvas"), { width: 1280, height: 720 });
    const g = c.getContext("2d");
    window.cameras = [];
    const draw = () => {
      g.fillStyle = "#333";
      g.fillRect(0, 0, 1280, 720);
      g.setTransform(1.15, 0.12, -0.12, 1.15, 40, -130);
      g.drawImage(img, 0, 0);
      g.setTransform(1, 0, 0, 1, 0, 0);
    };
    setInterval(draw, 50);
    draw();
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: { getUserMedia: async () => (window.cameras.push(c.captureStream(20)), window.cameras.at(-1)) },
    });
  }, png);

let failure = null;
try {
  const { page: phone, context } = await b.openApp("owner", "Owner1", PHONE);

  // -- the phone's own camera app: it opens the link -------------------------------
  let tv = await television();
  check("the television's QR code is its short link", new RegExp(`^${b.origin}/ecran/[A-Z0-9]{6}$`).test(tv.link), tv.link);
  const fresh = await context.newPage();
  await fresh.goto(tv.link);
  let r = await tv.linked();
  check("the scanned link reaches the television", !!r.value, `${r.ms} ms`);
  check("… and « Diffuser » says so", !!(await connected(fresh)).value);
  check("… on a clean address", (await fresh.evaluate(() => location.hash)) === "#/", await fresh.evaluate(() => location.hash));
  await shot(fresh, "1-link");
  await done(fresh, tv);
  await fresh.close();

  tv = await television();
  await phone.evaluate((h) => (location.hash = h), `#/?ecran=${tv.link.slice(-6)}`);
  r = await tv.linked();
  check("a tab already open follows it too", !!r.value, `${r.ms} ms`);
  await connected(phone);
  await done(phone, tv);

  tv = await television();
  const stranger = await b.browser.newContext({ viewport: PHONE, isMobile: true, hasTouch: true, userAgent: ANDROID });
  await stranger.route("**/app/app/**", (x) => x.fulfill({ contentType: "text/javascript", body: "" }));
  const out = await stranger.newPage();
  await out.goto(tv.link);
  const app = await out.locator("text=Ouvrir dans l'application").getAttribute("href");
  check("Android offers the app", app.startsWith(`intent://ecran/${tv.link.slice(-6)}#Intent;`), app);
  await shot(out, "2-android");
  await out.click("text=Continuer dans le navigateur");
  await out.fill("#login-name", "owner");
  await out.fill("#login-password", "Owner1");
  await out.keyboard.press("Enter");
  r = await tv.linked();
  check("signed out: the television is reached once signed in", !!r.value, `${r.ms} ms`);
  await connected(out);
  await done(out, tv);
  await stranger.close();

  // -- the camera inside the app ---------------------------------------------------------
  tv = await television();
  await openDiffuser(phone);
  await shot(phone, "3-diffuser-phone");
  await phone.evaluate(() =>
    Object.defineProperty(navigator, "mediaDevices", {
      configurable: true,
      value: { getUserMedia: () => Promise.reject(new DOMException("", "NotAllowedError")) },
    })
  );
  await phone.click("text=Scanner le code");
  await phone.waitForSelector("text=Caméra refusée");
  check("a refused camera says why", true);
  await shot(phone, "4-refused");
  // Another QR code first: it is named, and the camera goes on.
  const other = await b.browser.newPage({ viewport: { width: 1280, height: 720 } });
  await other.goto(b.origin + "/tv");
  await other.addScriptTag({ url: "/app/screen/qrcode.js" });
  await other.evaluate(() => {
    const qr = qrcode(0, "M");
    qr.addData("https://example.org/autre");
    qr.make();
    document.body.innerHTML = `<div style="background:#fff;width:440px;margin:120px auto">${qr.createSvgTag({ scalable: true })}</div>`;
  });
  await films(phone, (await other.screenshot()).toString("base64"));
  await other.close();
  await phone.click("text=Réessayer");
  await phone.waitForSelector("text=Ce n'est pas le code d'un écran");
  check("another QR code is named, and the scan goes on", !!(await phone.$(".scan video.ready")));
  await shot(phone, "5-other");
  await phone.click('.scan [aria-label="Fermer"]');
  await phone.waitForSelector(".scan", { state: "detached" });
  const off = () => phone.evaluate(() => window.cameras.every((s) => s.getTracks().every((t) => t.readyState === "ended")));
  check("closed, the camera is off", await off());

  await films(phone, tv.png);
  await phone.click("text=Scanner le code");
  r = await tv.linked();
  check("the camera reads the television", !!r.value, `${r.ms} ms`);
  await phone.waitForSelector(".scan", { state: "detached" });
  check("… and goes off", await off());
  await connected(phone);
  await done(phone, tv);

  // -- a page in plain http has no camera: a photo --------------------------------------------
  tv = await television();
  const plain = await context.newPage();
  await plain.addInitScript(() => Object.defineProperty(navigator, "mediaDevices", { value: undefined }));
  await plain.goto(b.app);
  await plain.waitForSelector("footer.player", { state: "attached" });
  await openDiffuser(plain);
  const file = join(dir, "tele.png");
  writeFileSync(file, Buffer.from(tv.png, "base64"));
  const [chooser] = await Promise.all([plain.waitForEvent("filechooser", { timeout: 20000 }), plain.click("text=Scanner le code")]);
  await chooser.setFiles(file);
  r = await tv.linked();
  check("in plain http, a photo reads it", !!r.value, `${r.ms} ms`);
  await connected(plain);
  await done(plain, tv);
  await plain.close();

  // -- a computer ------------------------------------------------------------------------------
  tv = await television();
  const { page: pc } = await b.openApp("owner", "Owner1", PC);
  await openDiffuser(pc);
  await shot(pc, "6-diffuser-pc");
  await films(pc, tv.png);
  await pc.evaluate(() => {
    const real = navigator.mediaDevices.getUserMedia;
    navigator.mediaDevices.getUserMedia = () => new Promise((ok) => (window.allow = () => ok(real())));
  });
  await pc.click("text=Scanner le code");
  await pc.waitForFunction(() => window.allow);
  await shot(pc, "7-scan-pc");
  await pc.evaluate(() => window.allow());
  r = await tv.linked();
  check("a computer's camera reads it", !!r.value, `${r.ms} ms`);
  await connected(pc);
  await done(pc, tv);
} catch (e) {
  failure = e;
}
await b.end(failure);
