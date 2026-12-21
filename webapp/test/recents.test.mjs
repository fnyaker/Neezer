// « Récents »: forgetting one term keeps the others in their order, whatever
// its casing or its spaces (lib/recents.js, the search page's long press).
import test from "node:test";
import assert from "node:assert/strict";
import { withoutTerm } from "../src/lib/recents.js";

test("one term goes, the others keep their order", () => {
  assert.deepEqual(withoutTerm(["Justice", "Air", "Daft Punk"], "Air"), ["Justice", "Daft Punk"]);
});

test("casing and spaces do not matter", () => {
  assert.deepEqual(withoutTerm(["Justice", "Daft Punk"], "  daft punk "), ["Justice"]);
});

test("an unknown term or a broken list change nothing", () => {
  const list = ["Justice"];
  assert.deepEqual(withoutTerm(list, "Moderat"), list);
  assert.deepEqual(withoutTerm(null, "x"), []);
});
