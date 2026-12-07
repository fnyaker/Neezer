// Audit weblib02-20: a genre name is server data (a provider's genre, a label
// somebody typed in the studio), and the genre tables are plain objects: the
// word "constructor" found `Object.prototype.constructor` in them, and every
// reader of that genre threw — the look, the tempo range, the analysis profile.
import test from "node:test";
import assert from "node:assert/strict";

import { genreOf, grooveOf, familyLook, tempoRangeFor, profileOf } from "../src/lib/audio/style.js";

const NAMES = ["constructor", "Constructor", "Hard Constructor", "con-structor", "__proto__", "toString", "valueOf", "hasOwnProperty"];

test("20: a genre named after an object's own machinery is just an unknown genre", () => {
  for (const name of NAMES) {
    assert.equal(genreOf(name), null, `genreOf(${JSON.stringify(name)})`);
    assert.doesNotThrow(() => grooveOf(name));
    assert.doesNotThrow(() => familyLook(name));
    assert.doesNotThrow(() => tempoRangeFor(name));
    assert.deepEqual(profileOf(name), profileOf("no such genre at all"), "the generic analysis profile");
  }
});

test("20: the word is skipped, the rest of the name still reads", () => {
  assert.equal(genreOf("constructor techno")?.family, genreOf("techno").family);
  assert.equal(genreOf("techno").by, "name");
});
