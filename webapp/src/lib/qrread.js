// Reading a QR code out of a picture. The decoder (jsQR, 45 kB) is fetched with
// the first scan: `BarcodeDetector` is missing from Firefox, Safari and Chromium
// on Linux and Windows, and two decoders would be two behaviours to hold.
let decoder = null;
export const loadDecoder = () =>
  (decoder ||= import("jsqr").then(
    (m) => m.default.default || m.default,
    (e) => {
      decoder = null;
      throw e;
    }
  ));

/** The square in the middle of a `w`×`h` picture, and the side it is read at. */
export function middle(w, h, most) {
  const side = Math.min(w, h);
  return { x: (w - side) / 2, y: (h - side) / 2, side, out: Math.max(1, Math.round(Math.min(side, most))) };
}

/** What the QR code in `source` says (a video or a bitmap), or null. */
export function readFrame(decode, source, w, h, canvas, most = 560) {
  if (!w || !h) return null;
  const { x, y, side, out } = middle(w, h, most);
  if (canvas.width !== out) canvas.width = canvas.height = out;
  const g = canvas.getContext("2d", { willReadFrequently: true });
  g.drawImage(source, x, y, side, side, 0, 0, out, out);
  return decode(g.getImageData(0, 0, out, out).data, out, out, { inversionAttempts: "dontInvert" })?.data || null;
}

/** A photo, whole: tried at two sizes, a small code in a big picture first. */
export async function readPhoto(file) {
  const [decode, bitmap] = await Promise.all([loadDecoder(), createImageBitmap(file)]);
  const canvas = document.createElement("canvas");
  try {
    for (const most of [1400, 700]) {
      const k = Math.min(1, most / Math.max(bitmap.width, bitmap.height));
      const w = (canvas.width = Math.round(bitmap.width * k));
      const h = (canvas.height = Math.round(bitmap.height * k));
      const g = canvas.getContext("2d", { willReadFrequently: true });
      g.drawImage(bitmap, 0, 0, w, h);
      const said = decode(g.getImageData(0, 0, w, h).data, w, h)?.data;
      if (said) return said;
    }
    return null;
  } finally {
    bitmap.close();
  }
}

/**
 * How this browser can scan: "live", "photo" (a page in plain http has no
 * camera, a phone can still take a picture), or null. The old Android shell
 * grants neither.
 */
export function scanWay(win = window) {
  if (win.NSNative) return null;
  if (win.navigator.mediaDevices?.getUserMedia) return "live";
  return win.matchMedia?.("(pointer: coarse)").matches ? "photo" : null;
}

/** Why the camera did not open, by the error `getUserMedia` gave. */
export function cameraProblem(e) {
  switch (e?.name) {
    case "NotAllowedError":
    case "SecurityError":
      return "Caméra refusée : autorise-la pour ce site dans ton navigateur.";
    case "NotFoundError":
    case "OverconstrainedError":
      return "Aucune caméra sur cet appareil.";
    case "NotReadableError":
    case "AbortError":
      return "La caméra est déjà utilisée par une autre application.";
    default:
      return "La caméra ne répond pas.";
  }
}
