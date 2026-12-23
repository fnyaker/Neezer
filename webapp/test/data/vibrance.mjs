// Writes vibrance.json, the table both apps are held to (vibrance.test.mjs here,
// CoverColorTest on Android):  node test/data/vibrance.mjs
import { writeFileSync } from "node:fs";
import { boostFor, chromaOf, litChroma, pictureBoost, vivify } from "../../src/lib/vibrance.js";
import { accentFor } from "../../src/lib/sillon.js";

const COLOURS = [
  [160, 149, 130], [185, 173, 155], [200, 182, 181], [111, 127, 142], [141, 121, 96],
  [127, 130, 107], [112, 123, 146], [145, 126, 116], [240, 201, 207], [219, 222, 228],
  [58, 70, 62], [30, 24, 34], [250, 236, 214], [128, 128, 128], [0, 0, 0], [255, 255, 255],
  [16, 15, 17], [240, 24, 36], [233, 29, 156], [29, 115, 255], [31, 157, 85], [60, 40, 90],
  [210, 255, 60], [23, 232, 255], [245, 180, 0],
];
const round = (v) => +v.toFixed(6);
const PICTURES = [
  [[185, 173, 155], [163, 152, 133], [201, 191, 176], [170, 160, 140]],
  [[17, 17, 17], [238, 238, 238], [34, 34, 34], [90, 90, 90]],
  [[10, 6, 20], [10, 6, 20], [10, 6, 20], [255, 31, 168]],
  [[242, 241, 239], [242, 241, 239], [240, 238, 236], [212, 33, 43], [242, 241, 239], [241, 240, 238], [242, 241, 239], [242, 241, 239]],
  [[230, 211, 232], [207, 227, 238], [233, 234, 208], [240, 201, 207]],
];
const table = {
  boosts: [0, 0.004, 0.008, 0.011, 0.014, 0.02, 0.03, 0.05, 0.08, 0.11, 0.1199, 0.12, 0.2, 0.3].map((c) => [c, round(boostFor(c))]),
  colours: COLOURS.map((rgb) => ({ rgb, chroma: round(chromaOf(rgb)), out: vivify(rgb), accent: accentFor(vivify(rgb)) })),
  pictures: PICTURES.map((pixels) => ({ pixels, boost: round(pictureBoost(pixels.map(litChroma))) })),
};
const lines = (list) => "[\n" + list.map((x) => "  " + JSON.stringify(x)).join(",\n") + "\n ]";
writeFileSync(
  new URL("./vibrance.json", import.meta.url),
  `{"boosts": ${lines(table.boosts)},\n "colours": ${lines(table.colours)},\n "pictures": ${lines(table.pictures)}}\n`
);
