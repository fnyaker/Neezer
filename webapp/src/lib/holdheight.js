// How tall a late block was the last time this device drew it (Hold.svelte).
// A phone and a desktop lay the same card out differently: one height each.
const KEY = "ui.held";

const slot = (name) => `${name}@${typeof innerWidth === "number" && innerWidth <= 640 ? "p" : "d"}`;

/** The first time on a device: [phone, desktop] px, measured on a small server
 *  (`ui.held` after test/layout has read Réglages): a new Hold is written here, and a
 *  card whose content changes is measured again. */
const FIRST = {
  "s.order": [243, 145], "s.dz": [193, 97], "s.accounts": [34, 34], "s.access": [1583, 1024], "s.groups": [78, 78],
  "s.rules": [516, 494], "s.clean": [49, 48], "s.store": [228, 147], "s.archive": [92, 41], "s.transcribe": [711, 590],
  "s.services": [128, 128], "s.spotify": [180, 132], "s.links": [74, 74], "s.disliked": [31, 31], "s.rel": [533, 323], "s.disc": [141, 90],
  "s.quota": [44, 44], "s.public": [56, 56], "s.night": [408, 408],
};

function read() {
  try {
    return JSON.parse(localStorage.getItem(KEY)) || {};
  } catch {
    return {};
  }
}

export function heldHeight(name) {
  const h = read()[slot(name)];
  const [phone, desktop] = FIRST[name] || [96, 96];
  return h > 0 && h < 6000 ? h : slot(name).endsWith("@p") ? phone : desktop;
}

export function holdHeight(name, h) {
  const all = read();
  if (all[slot(name)] === h) return;
  try {
    localStorage.setItem(KEY, JSON.stringify({ ...all, [slot(name)]: h }));
  } catch {
    /* a full or closed store: the default height serves */
  }
}
