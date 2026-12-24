import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";

import { screenCode } from "../src/lib/screencode.js";
import { cameraProblem, middle, readFrame, scanWay } from "../src/lib/qrread.js";

const require = createRequire(import.meta.url);
const jsQR = require("jsqr");
const qrcode = require("qrcode-generator");

test("only a television's link names a screen", () => {
  assert.equal(screenCode("https://h/ecran/abc234"), "ABC234");
  assert.equal(screenCode("https://h/musique/ecran/ABC234"), "ABC234");
  // What a /tv page opened before the update still draws.
  assert.equal(screenCode("https://h/app/#/?ecran=ABC234"), "ABC234");
  assert.equal(screenCode("#/?ecran=ABC234&x=1"), "ABC234");
  for (const no of ["ABC234", "https://h/ecran/ABC2345", "https://h/ecran/ABC", "https://h/party/ABC234", "", null, undefined])
    assert.equal(screenCode(no), null, String(no));
});

test("App.svelte reads the browser's address, not its route store", () => {
  // `location` there is `lib/router.js`'s store: `.hash` was undefined, and the
  // scanned link opened the app and did nothing.
  const app = readFileSync(new URL("../src/App.svelte", import.meta.url), "utf8");
  assert.doesNotMatch(app, /(?<!window\.)\blocation\.(hash|href|pathname|search|origin)/);
});

/** A picture of `text` as a QR code, off centre and smaller than the frame. */
function picture(text, w, h) {
  const qr = qrcode(0, "M");
  qr.addData(text);
  qr.make();
  const n = qr.getModuleCount();
  const cell = Math.floor((Math.min(w, h) * 0.5) / n);
  const px = new Uint8ClampedArray(w * h * 4).fill(255);
  const at = [Math.floor((w - n * cell) / 2) + 11, Math.floor((h - n * cell) / 2) - 7];
  for (let y = 0; y < n * cell; y++)
    for (let x = 0; x < n * cell; x++)
      if (qr.isDark(Math.floor(y / cell), Math.floor(x / cell)))
        px.fill(20, ((at[1] + y) * w + at[0] + x) * 4, ((at[1] + y) * w + at[0] + x) * 4 + 3);
  return px;
}
const canvasOf = (px, w) => ({
  width: 0,
  height: 0,
  getContext: () => {
    let from;
    return {
      drawImage: (_s, x, y) => (from = { x, y }),
      getImageData: (_x, _y, cw, ch) => {
        const data = new Uint8ClampedArray(cw * ch * 4);
        for (let r = 0; r < ch; r++) {
          const start = ((from.y + r) * w + from.x) * 4;
          data.set(px.subarray(start, start + cw * 4), r * cw * 4);
        }
        return { data };
      },
    };
  },
});

test("a frame is read in its middle square, and a frame with nothing says nothing", () => {
  const link = "https://neezer.example/ecran/ABC234";
  const [w, h] = [800, 560];
  assert.deepEqual(middle(w, h, 560), { x: 120, y: 0, side: 560, out: 560 });
  assert.equal(readFrame(jsQR, null, w, h, canvasOf(picture(link, w, h), w)), link);
  assert.equal(readFrame(jsQR, null, w, h, canvasOf(new Uint8ClampedArray(w * h * 4).fill(255), w)), null);
  assert.equal(readFrame(jsQR, null, 0, 0, null), null, "a video with no frame yet");
});

test("each browser gets the way it has, and a camera that will not open says why", () => {
  const win = (o, coarse) => ({ navigator: o, matchMedia: () => ({ matches: coarse }) });
  assert.equal(scanWay(win({ mediaDevices: { getUserMedia() {} } }, true)), "live");
  assert.equal(scanWay(win({}, true)), "photo", "a phone on a page in plain http");
  assert.equal(scanWay(win({}, false)), null, "a computer on a page in plain http");
  assert.equal(scanWay({ ...win({ mediaDevices: { getUserMedia() {} } }, true), NSNative: {} }), null);
  assert.match(cameraProblem({ name: "NotAllowedError" }), /autorise-la/);
  assert.match(cameraProblem({ name: "NotFoundError" }), /Aucune caméra/);
  assert.match(cameraProblem({ name: "NotReadableError" }), /déjà utilisée/);
  assert.match(cameraProblem(null), /ne répond pas/);
});
