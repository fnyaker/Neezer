// Two promises every control of the web app keeps, read from the sources.
//
// 1. A button that flips between play and pause SAYS which one it will do.
//    The mini player, both full-screen players, every track row and every
//    podcast episode used to carry a fixed name (« Lecture/Pause », « Lire »)
//    while only the SVG glyph changed: a screen reader announced the same word
//    in both states, and the web hunt (run 46714728594) logged the press as
//    « rien ne se passe » because nothing a machine can read changed.
// 2. A copy button works on a plain-http server (a LAN address, the usual
//    self-hosted case), where `navigator.clipboard` does not exist: every copy
//    goes through `copyText` (lib/log.js), whose execCommand fallback covers
//    it, and a refused copy says so instead of doing nothing.

import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const SRC = fileURLToPath(new URL("../src", import.meta.url));

function files(dir, re) {
  const out = [];
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) out.push(...files(p, re));
    else if (re.test(name)) out.push(p);
  }
  return out;
}

/** Every `<button …>` opening tag of a Svelte file (attributes may hold `>`
 *  inside `{…}`, so braces are balanced by hand). */
export function buttonTags(code) {
  const tags = [];
  let at = 0;
  while ((at = code.indexOf("<button", at)) >= 0) {
    let depth = 0;
    let i = at + 7;
    for (; i < code.length; i++) {
      const c = code[i];
      if (c === "{") depth++;
      else if (c === "}") depth--;
      else if (c === ">" && depth === 0) break;
    }
    tags.push(code.slice(at, i + 1));
    at = i + 1;
  }
  return tags;
}

/** A tag whose click can toggle play/pause but whose name is a fixed string. */
export function fixedToggleNames(code, toggles) {
  return buttonTags(code).filter(
    (tag) => toggles.some((fn) => tag.includes(fn)) && /\saria-label="[^"]*"/.test(tag)
  );
}

const svelte = files(SRC, /\.svelte$/);

test("buttonTags balances braces holding >", () => {
  const tags = buttonTags('<button on:click={() => a > b} aria-label="x">y</button><button>z</button>');
  assert.equal(tags.length, 2);
  assert.match(tags[0], /aria-label="x">$/);
});

test("fixedToggleNames: a fixed name is caught, a state-following one passes", () => {
  const toggles = ["player.toggle()"];
  assert.equal(fixedToggleNames('<button on:click={() => player.toggle()} aria-label="Lecture/Pause">', toggles).length, 1);
  assert.equal(fixedToggleNames('<button on:click={() => player.toggle()} aria-label={$playing ? "Pause" : "Lecture"}>', toggles).length, 0);
});

test("every play/pause toggle names the action it will take", () => {
  const bad = [];
  for (const file of svelte) {
    const code = readFileSync(file, "utf8");
    // The handlers that toggle when the row/episode is the current one.
    const toggles = ["player.toggle()"];
    for (const m of code.matchAll(/function (\w+)\([^)]*\)\s*\{[^}]*player\.toggle\(\)/g)) toggles.push(m[1] + "(", "={" + m[1] + "}");
    for (const tag of fixedToggleNames(code, toggles)) bad.push(`${relative(SRC, file)}: ${tag.slice(0, 140)}`);
  }
  assert.deepEqual(bad, [], "a play/pause button with a fixed accessible name");
});

test("every copy goes through copyText (lib/log.js)", () => {
  const bad = [];
  for (const file of [...svelte, ...files(SRC, /\.m?js$/)]) {
    const rel = relative(SRC, file);
    if (rel === join("lib", "log.js") || rel === join("lib", "adminusers.js")) continue; // the helpers themselves
    if (readFileSync(file, "utf8").includes("navigator.clipboard")) bad.push(rel);
  }
  assert.deepEqual(bad, [], "navigator.clipboard used directly (no http fallback)");
});

// 3. No native confirm/prompt/alert: the Android app's WebView sets no
//    WebChromeClient, so they return false/null at once with no dialog —
//    « Nouvelle playlist », « Supprimer la playlist », « Se désabonner » did
//    nothing there. lib/dialog.js (Dialog.svelte) asks inside the app.
// A bare `confirm(` is the same call as `window.confirm(`; `.confirm(` on another object is not.
const NATIVE_DIALOG = /(?<![.\w$])(?:(?:window|globalThis|self)\.)?(?:confirm|prompt|alert)\s*\(|\b(?:window|globalThis|self)\.(?:confirm|prompt|alert)\s*\(/;
test("the native-dialog detector sees every spelling of the call", () => {
  for (const code of ["confirm('x')", "if (confirm ('x'))", "window.confirm('x')", "globalThis.alert('x')", "self.prompt('x')", "a = prompt()"])
    assert.ok(NATIVE_DIALOG.test(code), code);
  for (const code of ["dialog.confirm('x')", "await askConfirm('x')", "const alertdialog = 1", "$confirm(x)"])
    assert.ok(!NATIVE_DIALOG.test(code), code);
});
test("no native confirm, prompt or alert", () => {
  const bad = [];
  for (const file of [...svelte, ...files(SRC, /\.m?js$/)]) {
    const code = readFileSync(file, "utf8").replace(/^\s*\/\/.*$/gm, "");
    if (NATIVE_DIALOG.test(code)) bad.push(relative(SRC, file));
  }
  assert.deepEqual(bad, [], "a native dialog (silent in the Android WebView)");
});

// 4. A heart is a toggle: it carries aria-pressed (WAI-ARIA APG button pattern),
//    so a screen reader says whether the title is liked, and the bughunt sees
//    the click change something.
test("every heart/thumb toggle exposes aria-pressed", () => {
  const bad = [];
  const handlers = ["toggleFavorite(", "={toggleFav}", "toggleDislike("];
  for (const file of svelte) {
    for (const tag of buttonTags(readFileSync(file, "utf8"))) {
      if (handlers.some((h) => tag.includes(h)) && !/aria-pressed=/.test(tag)) bad.push(`${relative(SRC, file)}: ${tag.slice(0, 140)}`);
    }
  }
  assert.deepEqual(bad, [], "a heart without aria-pressed");
});

// 5. A selection drawn by a class (sel/on/active…) is also exposed to assistive
//    tech: aria-pressed / aria-checked, a selection role, or a menu trigger's
//    aria-expanded, or a name that follows the state. 48 buttons drew their
//    state for the eye only (the quality, the visualizer, shuffle, repeat…).
test("every selected-looking button exposes its state", () => {
  const bad = [];
  for (const file of svelte) {
    for (const tag of buttonTags(readFileSync(file, "utf8"))) {
      if (!/class:(sel|selected|active|on|current|picked|chosen)=\{/.test(tag)) continue;
      if (/aria-(pressed|checked|selected|current|expanded)=|role="(tab|radio|option|menuitemradio|switch)"|aria-label=\{/.test(tag)) continue;
      bad.push(`${relative(SRC, file)}: ${tag.slice(0, 140)}`);
    }
  }
  assert.deepEqual(bad, [], "a selection shown only by a class");
});
