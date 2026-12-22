// « 1 titre », « 8 000 titres »: the app knows how many there are.
import assert from "node:assert";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { test } from "node:test";
import { counted } from "../src/lib/format.js";

test("a count agrees with its noun, 0 and 1 singular", () => {
  const plain = (s) => s.replace(/[\u202f\u00a0]/g, " ");
  assert.deepEqual([0, 1, 2, 8000].map((n) => plain(counted(n, "titre"))), ["0 titre", "1 titre", "2 titres", "8 000 titres"]);
  assert.equal(counted(3, "autre échec", "autres échecs"), "3 autres échecs");
  assert.equal(counted(undefined, "titre"), "0 titre");
});

test("no screen writes « titre(s) »", () => {
  const src = new URL("../src/", import.meta.url).pathname;
  const found = [];
  for (const f of readdirSync(src, { recursive: true }).map(String).filter((x) => /\.(svelte|js)$/.test(x)))
    readFileSync(join(src, f), "utf8").split("\n").forEach((line, i) => {
      // A count and its noun; a log line is English and not a screen.
      if (/\} [a-zéèàç ]*[a-zé]\((?:s|x)\)/.test(line) && !/logInfo|logWarn|\b(download|cover)[a-z]*\(s\)|AudioTrack/.test(line)) found.push(`${f}:${i + 1}`);
    });
  assert.deepEqual(found, []);
});
