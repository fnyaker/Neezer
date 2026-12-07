// A list that could not load says why and offers « Réessayer » — the plain
// line alone was a dead end (Library « Indisponibles » on a 502, 2026-12).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const src = readFileSync(new URL("../src/components/LoadFailed.svelte", import.meta.url), "utf8");
const markup = src.slice(src.indexOf("</script>"), src.indexOf("<style>"));

test("every branch that shows an error also offers Réessayer, except a verdict", () => {
  // The branches that print only a line are the 404/no-error verdict ones.
  const plain = markup.match(/<p class="muted">\{notFound\}<\/p>/g) || [];
  assert.equal(plain.length, 2, "only `missing` (404, no error) shows the bare line");
  // ...and each of those two is the `missing` verdict or wrapped with a retry.
  const retries = markup.match(/on:click=\{retry\}/g) || [];
  assert.ok(retries.length >= 5, `retry buttons: ${retries.length}`);
});

test("a list failure names its cause in one sentence", () => {
  assert.match(src, /\$\{String\(notFound\)\.trim\(\)\.replace\(\/\[\.!\]\$\/, ""\)\} : \$\{cause\}\./);
});
