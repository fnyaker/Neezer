// One voice on every screen: the app says « tu », its counts agree, one word is
// spelled one way, and no component brings its own palette.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const SRC = fileURLToPath(new URL("../src", import.meta.url));
const files = (dir) =>
  readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
    e.isDirectory() ? files(join(dir, e.name)) : /\.(svelte|js)$/.test(e.name) ? [join(dir, e.name)] : []
  );

/** The source without its comments, line numbers kept. */
function said(code) {
  const blank = (m) => m.replace(/[^\n]/g, " ");
  return code
    .replace(/<!--[\s\S]*?-->/g, blank)
    .replace(/\/\*[\s\S]*?\*\//g, blank)
    .replace(/(^|\s)\/\/.*$/gm, blank);
}
const lines = (test) =>
  files(SRC).flatMap((f) =>
    said(readFileSync(f, "utf8"))
      .split("\n")
      .flatMap((l, i) => (test(l, relative(SRC, f)) ? [`${relative(SRC, f)}:${i + 1}: ${l.trim().slice(0, 140)}`] : []))
  );

// Read by somebody who was sent a link: a guest of a listening party, of a
// shared title or playlist, or of somebody's player. « Vous » is right there.
const STRANGERS = new Set(["routes/Party.svelte", "routes/RemoteClaim.svelte", "routes/SharedPlaylist.svelte", "lib/audio/publicchain.js"]);
const SENT = /Créez votre compte Neezer avec ce lien/; // the invitation's own text
// Second person plural verbs; the words in -ez that are not one.
const NOT_VERBS = /^(chez|assez|nez|rez|rendez)$/i;
const vouvoie = (l) =>
  /(^|[^\p{L}])(vous|votre|vos|vôtres?)(?![\p{L}])/iu.test(l) ||
  [...l.matchAll(/(?<![\p{L}_$.])\p{L}{2,}ez(?![\p{L}_$(])/gu)].some((m) => !NOT_VERBS.test(m[0]));

test("the app says « tu »", () => {
  assert.ok(vouvoie('toasts.push("réessayez")') && vouvoie("<p>Votre compte</p>") && !vouvoie("chez Deezer, assez"));
  assert.deepEqual(lines((l, f) => !STRANGERS.has(f) && !SENT.test(l) && vouvoie(l)), []);
});

test("a count agrees with its word, never « titre(s) »", () => {
  assert.deepEqual(lines((l) => /\p{L}*[éèêàçûîô]\p{L}*\((s|e|es|x)\)|(titre|fichier|disponible|partage|album|playlist|artiste|tempo|ligne)\((s|x)\)/u.test(l)), []);
});

test("« hors ligne » has one spelling and the listening party a French name", () => {
  assert.deepEqual(lines((l) => /hors-ligne/i.test(l)), []);
  assert.deepEqual(lines((l) => /Listen party/i.test(l)), []);
});

test("the remote control wears the theme", () => {
  for (const name of ["RemoteSheet", "RemoteHostChip"]) {
    const css = said(readFileSync(join(SRC, "components", `${name}.svelte`), "utf8")).split("<style>")[1];
    const literal = [...css.matchAll(/#[0-9a-f]{3,8}\b|rgba?\([^)]*\)/gi)].map((m) => m[0]).filter((c) => {
      // Black shadows and veils, and the white sheet a QR code needs.
      return !/^rgba\((0, 0, 0|8, 6, 12)/.test(c) && !/^#(fff|eee|fafafa)$/i.test(c);
    });
    assert.deepEqual(literal, [], name);
  }
});
