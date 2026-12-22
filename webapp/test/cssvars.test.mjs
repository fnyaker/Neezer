// A colour token nobody defines falls back to the literal written beside it, and
// those literals date from the dark-only app: on Papier the MusicBrainz and
// credits cards of Réglages were ink text on #1b1d21, unreadable. A token is
// defined for a component when app.css / mobile.css, the component itself or a
// script sets it; another screen's own block does not count (that is how the
// studio looked right while Réglages did not).
import assert from "node:assert";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";

const SRC = new URL("../src/", import.meta.url).pathname;
const files = readdirSync(SRC, { recursive: true }).map(String).filter((f) => /\.(svelte|css|js)$/.test(f));
const text = Object.fromEntries(files.map((f) => [f, readFileSync(join(SRC, f), "utf8")]));
const defined = (body) => [...body.matchAll(/(--[\w-]+)["'`]?\s*[:=,]/g)].filter((m) => !/var\(\s*$/.test(body.slice(0, m.index))).map((m) => m[1]);
const shared = new Set(files.filter((f) => /^[\w-]+\.css$/.test(f) || f.endsWith(".js")).flatMap((f) => defined(text[f])));

test("every colour token with a literal fallback is defined where it is used", () => {
  const orphans = [];
  for (const f of files) {
    if (f.endsWith(".js")) continue;
    const own = new Set(defined(text[f]));
    for (const [, name] of text[f].matchAll(/var\(\s*(--[\w-]+)\s*,\s*(?:#|rgb|hsl)/g)) if (!shared.has(name) && !own.has(name)) orphans.push(`${f} ${name}`);
  }
  assert.deepEqual([...new Set(orphans)].sort(), []);
});
