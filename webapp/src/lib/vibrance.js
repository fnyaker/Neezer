// Dull sleeves get their colour back; a sleeve that has it is left alone.
//
// Vibrance, not saturation: photo tools push the pale colours and spare the
// strong ones (darktable's `velvia`, Lightroom's « Vibrance »). Here the push is
// a power law on the chroma, so it is large where there is little colour, fades
// as colour grows, and is EXACTLY nothing from STRONG up: those covers come out
// to the byte as before. Measured and applied in Oklch (Ottosson, 2020), where
// the same number looks as colourful on a yellow as on a blue and where pushing
// it moves neither the hue nor the lightness; what leaves sRGB gives chroma back
// (CSS Color 4's gamut mapping).
//
// GREY STAYS GREY. Under GREY the hue is the JPEG's noise (Material's `Score`
// throws those colours out too, `CUTOFF_CHROMA`): a black and white sleeve gets a
// neutral ground, and a silver accent (`lib/sillon.js#accentFor`).
//
// Ported number for number to the native app (`NzCoverColor`); both are held by
// test/data/vibrance.json (`node test/data/vibrance.mjs` rewrites it).

/** From this chroma up, nothing is touched. */
export const STRONG = 0.12;
/** The power law: 1 would leave everything, 0 would bring everything to STRONG. */
export const PULL = 0.2;
/** The most a colour is multiplied by. */
export const BOOST_MAX = 3.6;
/** No hue of its own under the first, a full push from the second. */
export const GREY = 0.008;
export const COLOURED = 0.02;
/** Between the two: what still tells a pale colour from a grey (`color.js`). */
export const PALE = 0.014;

/**
 * Under this lightness a chroma is read as it will be once the app has lifted the
 * colour to be seen: brightening multiplies both, so a night photo's violet is
 * stronger than its raw number says.
 */
export const LIT = 0.6;

const lin = (v) => {
  const c = Math.max(0, Math.min(255, v)) / 255;
  return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
};
const gam = (c) => 255 * (c <= 0.0031308 ? 12.92 * c : 1.055 * Math.pow(c, 1 / 2.4) - 0.055);

/** sRGB bytes → Oklab [L, a, b]. */
export function oklab(rgb) {
  const r = lin(rgb[0]);
  const g = lin(rgb[1]);
  const b = lin(rgb[2]);
  const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
  const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
  const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
  return [
    0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
    1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
    0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
  ];
}

// Oklab → LINEAR sRGB, unclamped: what the gamut test reads.
function linear(L, a, b) {
  const l = Math.pow(L + 0.3963377774 * a + 0.2158037573 * b, 3);
  const m = Math.pow(L - 0.1055613458 * a - 0.0638541728 * b, 3);
  const s = Math.pow(L - 0.0894841775 * a - 1.291485548 * b, 3);
  return [
    4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
    -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
    -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s,
  ];
}

export const chromaOf = (rgb) => {
  const [, a, b] = oklab(rgb);
  return Math.hypot(a, b);
};

/** The same, as lifted (LIT); a grey stays a grey, however dark. */
export function litChroma(rgb) {
  const [L, a, b] = oklab(rgb);
  return lit(L, Math.hypot(a, b));
}
const lit = (L, c) => (c > GREY && L < LIT ? (c * LIT) / Math.max(L, 0.05) : c);

/** How much a colour (or a picture) of this chroma is multiplied by: 1…BOOST_MAX. */
export function boostFor(chroma) {
  if (!(chroma > GREY) || chroma >= STRONG) return 1;
  const t = Math.min(1, (chroma - GREY) / (COLOURED - GREY));
  const push = Math.min(BOOST_MAX, Math.pow(STRONG / chroma, 1 - PULL));
  return 1 + (push - 1) * t * t * (3 - 2 * t);
}

/** The same colour, more itself: its hue and lightness kept, its chroma pushed. */
export function vivify(rgb) {
  const [L, a, b] = oklab(rgb);
  const k = boostFor(lit(L, Math.hypot(a, b)));
  if (k === 1) return rgb;
  const fits = (n) => linear(L, a * n, b * n).every((v) => v >= -1e-4 && v <= 1.0001);
  let n = k;
  if (!fits(k)) {
    let lo = 1;
    let hi = k;
    for (let i = 0; i < 12; i++) {
      const mid = (lo + hi) / 2;
      if (fits(mid)) lo = mid;
      else hi = mid;
    }
    n = lo;
  }
  return linear(L, a * n, b * n).map((v) => Math.round(gam(Math.max(0, Math.min(1, v)))));
}

/**
 * The `saturate()` a whole blurred sleeve is multiplied by. Read on its most
 * colourful QUARTER: a neon sign on a black sleeve is a colourful sleeve, whatever
 * the average of its black says.
 * @param {number[]} chromas `litChroma`, one per opaque pixel; sorted in place
 */
export function pictureBoost(chromas) {
  const n = chromas.length;
  if (!n) return 1;
  chromas.sort((x, y) => y - x);
  const top = Math.max(1, Math.floor(n / 4));
  let sum = 0;
  for (let i = 0; i < top; i++) sum += chromas[i];
  return boostFor(sum / top);
}
