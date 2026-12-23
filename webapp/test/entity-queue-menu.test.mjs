// A card's menu queues the whole album or playlist (« Lire ensuite » /
// « Ajouter à la file »), as Spotify, Apple Music and YouTube Music do on a
// card; an artist has no set to queue. Each entry is ONE call to the bound
// operation, with the card's route id and which end of the queue.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;

const { createTrackMenus } = await import("../src/lib/trackmenu.js");

const calls = [];
const menus = createTrackMenus({
  playEntity: (kind, id) => calls.push(["play", kind, id]),
  queueEntity: (kind, id, next) => calls.push([next ? "next" : "last", kind, id]),
  flowFrom: (from) => calls.push(["flow", from]),
  downloadEntity: () => {},
});
const labels = (items) => items.filter((it) => it && it !== "divider").map((it) => it.label);
const pick = (items, label) => items.find((it) => it && it.label === label);

test("an album and a playlist card offer the two queue verbs right after « Lire »", () => {
  for (const kind of ["album", "playlist"]) {
    const items = menus.entity(kind, { id: "501", title: "Discovery" }, () => {});
    assert.deepEqual(labels(items).slice(0, 4), ["Lire", "Lire ensuite", "Ajouter à la file", "Ouvrir"]);
  }
});

test("an artist card has no set to queue", () => {
  const items = labels(menus.entity("artist", { id: "27", name: "Daft Punk" }, () => {}));
  assert.ok(!items.includes("Lire ensuite"));
  assert.ok(!items.includes("Ajouter à la file"));
});

test("each queue entry is one call, with the card's route id and the queue's end", () => {
  calls.length = 0;
  const items = menus.entity("album", { deezer_id: 302127, title: "Discovery" }, () => {});
  pick(items, "Lire ensuite").action();
  pick(items, "Ajouter à la file").action();
  assert.deepEqual(calls, [
    ["next", "album", "302127"],
    ["last", "album", "302127"],
  ]);
});

test("a menu bound without the operation does not offer it (no dead entry)", () => {
  const bare = createTrackMenus({ playEntity() {} });
  assert.ok(!labels(bare.entity("album", { id: "1" }, () => {})).includes("Lire ensuite"));
});

test("a kept album or followed artist can be let go from its card, and the entry says which", () => {
  const asked = [];
  const kept = createTrackMenus({
    entityHeart: (_kind, _id, server) => !!server,
    toggleEntityFavorite: (kind, id, on) => asked.push([kind, id, on]),
  });
  const album = { id: "9", deezer_id: "302127", title: "Discovery" };
  const artist = { id: "7", name: "Daft Punk" };
  assert.ok(labels(kept.entity("album", album, () => {})).includes("Ajouter aux favoris"));
  assert.ok(labels(kept.entity("artist", artist, () => {})).includes("Suivre"));
  pick(kept.entity("album", { ...album, starred: "2026-01-01" }, () => {}), "Retirer des favoris").action();
  pick(kept.entity("artist", { ...artist, starred: "2026-01-01" }, () => {}), "Ne plus suivre").action();
  assert.deepEqual(asked.map((x) => x[2]), [false, false]);
});

test("« Lancer en Flow » is for a playlist of the server, by its own id", () => {
  calls.length = 0;
  const id = "0b6f7f0e-1111-4222-8333-444455556666";
  pick(menus.entity("playlist", { id, title: "Ma liste" }, () => {}), "Lancer en Flow").action();
  assert.deepEqual(calls, [["flow", id]]);
  for (const [kind, item] of [["playlist", { id: "501" }], ["album", { id }], ["artist", { id }]])
    assert.ok(!labels(menus.entity(kind, item, () => {})).includes("Lancer en Flow"), kind);
});
