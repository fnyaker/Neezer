// The frame index.html paints before the bundle (audit W9): its colours are
// app.css's, written twice because the stylesheet is what it does not wait for.
import test from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";

const read = (p) => readFileSync(new URL(p, import.meta.url), "utf8");
const html = read("../index.html");
const css = read("../src/app.css");

const token = (block, name) => block.match(new RegExp(`--${name}:\\s*([^;]+);`))?.[1].trim().toLowerCase();

test("the boot frame wears the three themes' own colours", () => {
  const sheet = (id) => css.slice(css.indexOf(`[data-theme="${id}"] {`)).split("}")[0];
  const boot = (id) =>
    id === "encre" ? html.match(/#boot \{([^}]*)\}/)[1] : html.match(new RegExp(`\\[data-theme="${id}"\\] #boot \\{([^}]*)\\}`))[1];
  for (const id of ["encre", "papier", "pochette"])
    for (const [mine, theirs] of [["b-s1", "s1"], ["b-ln", "ln"], ["b-on", "onac"], ["b-ac", "ac"]]) {
      const got = token(boot(id), mine) ?? token(boot("encre"), mine);
      assert.equal(got, token(sheet(id), theirs), `${id} --${theirs}`);
    }
});

test("nothing in it needs a script, and the CSP refuses inline ones", () => {
  assert.doesNotMatch(html, /<script(?![^>]*\bsrc=)[^>]*>/);
  assert.match(html, /<div id="boot" aria-hidden="true">[\s\S]*<div id="app">/);
});

test("the built page puts the stylesheet after the frame, where the worker still finds it", (t) => {
  const url = new URL("../../neezer/webui/dist/index.html", import.meta.url);
  // `npm run build` comes after `npm test`: CI's build job runs this file again.
  if (!existsSync(url) && !process.env.NS_REQUIRE_BUILD) return t.skip("no build");
  const built = readFileSync(url, "utf8");
  const at = built.search(/<link rel="stylesheet"[^>]*href="\/app\/assets\/[^"]+\.css"/);
  assert.ok(at > built.indexOf('<div id="boot"') && at < built.indexOf('<div id="app"'), "stylesheet between the frame and the app");
});
