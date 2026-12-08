// A list that could not load says why and offers « Réessayer » — the plain
// line alone was a dead end (Library « Indisponibles » on a 502, 2026-12).
// And it says so ONCE: six callers already put the cause in their text and drew
// their own « Réessayer », so the block showed the cause twice and two buttons
// (Releases, ReleaseShelf, Recap, three Onboarding steps; audit webcomp02-B).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { withCause } from "../src/lib/failtext.js";

const SRC = process.env.AUDIT_SRC || fileURLToPath(new URL("../src", import.meta.url));
const src = readFileSync(join(SRC, "components/LoadFailed.svelte"), "utf8");
const markup = src.slice(src.indexOf("</script>"), src.indexOf("<style>"));

function svelteFiles(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
    e.isDirectory() ? svelteFiles(join(dir, e.name)) : e.name.endsWith(".svelte") ? [join(dir, e.name)] : [],
  );
}

test("every branch that shows an error also offers Réessayer, except a verdict", () => {
  const plain = markup.match(/<p class="muted">\{notFound\}<\/p>/g) || [];
  // Only `missing` (404, no error) shows the caller's line bare; offline names
  // its cause too (« le serveur ne répond pas (réseau) »; audit webcomp02-C).
  assert.equal(plain.length, 1, "only `missing` shows the bare line");
  const retries = markup.match(/on:click=\{retry\}/g) || [];
  assert.ok(retries.length >= 5, `retry buttons: ${retries.length}`);
});

test("the cause goes after the caller's first sentence, once", () => {
  const c = "erreur du serveur (HTTP 502)";
  assert.equal(withCause("Historique indisponible.", c), `Historique indisponible : ${c}.`);
  assert.equal(withCause("Impossible de lire vos appareils et vos amis", c), `Impossible de lire vos appareils et vos amis : ${c}.`);
  assert.equal(
    withCause("Le serveur n'a pas répondu. Votre saisie est conservée.", c),
    `Le serveur n'a pas répondu : ${c}. Votre saisie est conservée.`,
  );
  assert.equal(withCause("Récap indisponible.", ""), "Récap indisponible.");
  assert.match(src, /withCause\(notFound, cause\)/);
});

test("no caller shows a second Réessayer or a second cause next to the block", () => {
  const offenders = [];
  for (const file of svelteFiles(SRC)) {
    const lines = readFileSync(file, "utf8").split("\n");
    lines.forEach((line, i) => {
      if (!line.includes("<LoadFailed")) return;
      let end = i;
      while (end < lines.length && !lines[end].includes("/>")) end++;
      const tag = lines.slice(i, end + 1).join("\n");
      if (!/\berror=/.test(tag)) return; // no error: the bare line, no button
      const where = `${file.slice(SRC.length + 1)}:${i + 1}`;
      if (/notFound=\{[^}]*failureCause/.test(tag)) offenders.push(`${where} puts the cause in its text`);
      const after = lines.slice(end + 1, end + 12).join("\n");
      if (/Réessayer/.test(after) && !/retryButton=\{false\}/.test(tag)) offenders.push(`${where} draws its own Réessayer`);
    });
  }
  assert.deepEqual(offenders, []);
});
