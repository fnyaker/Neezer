// A keyed {#each} whose key comes twice kills the page (src/lib/keyed.js).
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { keyed } from "../src/lib/keyed.js";

const SRC = fileURLToPath(new URL("../src", import.meta.url));

test("a repeat is numbered, the first keeps its key and nothing is dropped", () => {
  const keys = (list) => keyed(list, (x) => x).map((r) => r.rowKey);
  assert.deepEqual(keys(["a", "b", "a", "a"]), ["a", "b", "a#1", "a#2"]);
  assert.deepEqual(keys(["a", "a#1", "a"]), ["a", "a#1", "a#2"]);
  assert.deepEqual(keys([undefined, null, ""]), ["", "#1", "#2"]);
  assert.deepEqual(keyed(null, (x) => x), []);
});

/** Every keyed block of a file: its list, the row's name, the index's, the key. */
function blocks(text) {
  const out = [];
  for (const [, body] of text.matchAll(/\{#each ((?:[^{}]|\{(?:[^{}]|\{[^{}]*\})*\})*)\}/g)) {
    if (!body.endsWith(")")) continue;
    let depth = 0;
    let at = body.length;
    do depth += { ")": 1, "(": -1 }[body[--at]] || 0;
    while (depth);
    const m = body.slice(0, at).trim().match(/^([\s\S]*) as ([\s\S]+?)(?:,\s*(\w+))?$/);
    if (m) out.push({ list: m[1], row: m[2], index: m[3], key: body.slice(at + 1, -1) });
  }
  return out;
}

/** Unique by construction: the row's own id, a place, or a constant's entry. */
function safe({ list, index, key }) {
  if (/^keyed\(/.test(list)) return key === "rowKey";
  if (/^[A-Z][A-Z_]*$/.test(list) || /^(\[|Array\()/.test(list)) return true;
  if (index && (key === index || new RegExp(`\\+ ${index}$`).test(key))) return true;
  return /^(String\()?(\w+\.kind \+ ":" \+ )?\w+(\.tag)?\.(id|key|user_id)\)?$/.test(key);
}

/** The rest, each with the reason it cannot repeat. */
const YEARS = "one entry a year, the server groups by it";
const BUTTONS = "the labels of one page's buttons, written in the code";
const REASONS = {
  "components/AccountPicker.svelte: kinds (k)": "a fixed list",
  "components/MyAccounts.svelte: a.kinds (k)": "a fixed list",
  "components/ShowSettings.svelte: choices (count)": "a fixed list",
  "components/Slider.svelte: stops (d)": "a slider's stops, each value once",
  "components/RecapHomeCard.svelte: tiles (i)": "places",
  "components/RecapStory.svelte: visible (i)": "places",
  "components/RecapStory.svelte: ids (id)": "the slides' names",
  "components/RecapSlide.svelte: bars (bar.month)": "twelve months",
  "routes/Recap.svelte: chips (chip.year)": YEARS,
  "routes/Recap.svelte: years (chip.year)": YEARS,
  "components/CollectionActions.svelte: shown.filter((x) => !x.compact) (x.key || x.label)": BUTTONS,
  "components/CollectionActions.svelte: shown.filter((x) => x.compact) (x.key || x.label)": BUTTONS,
};

test("no block is keyed by what its rows say of themselves", () => {
  const files = readdirSync(SRC, { recursive: true }).filter((f) => f.endsWith(".svelte"));
  let seen = 0;
  const bare = files.flatMap((file) =>
    blocks(readFileSync(join(SRC, file), "utf8")).flatMap((b) => {
      seen++;
      const line = `${file}: ${b.list} (${b.key})`;
      return safe(b) || REASONS[line] ? [] : [line];
    })
  );
  assert.ok(seen > 100, `blocks read: ${seen}`);
  assert.deepEqual(bare, [], "use keyed() (src/lib/keyed.js)");
});
