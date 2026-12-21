import test from "node:test";
import assert from "node:assert/strict";
import { reveal } from "../src/lib/reveal.js";

test("a hidden password is a password field offering « Afficher »", () => {
  assert.deepEqual(reveal(false), { type: "password", label: "Afficher", aria: "Afficher le mot de passe" });
});

test("a shown password is a text field offering « Masquer »", () => {
  assert.deepEqual(reveal(true), { type: "text", label: "Masquer", aria: "Masquer le mot de passe" });
});
