// A server failure in the accounts admin names which one: « Erreur du serveur.
// Réessayez. » read the same for a crash (500), a proxy with no server behind
// it (502) and a server too busy (503) — audit webcomp01, 2026-12. The body's
// own text is not shown: on these routes it is the English « server error ».
import test from "node:test";
import assert from "node:assert/strict";
import { guardMessage } from "../src/lib/adminusers.js";

test("a 5xx says its HTTP status", () => {
  assert.equal(guardMessage({ status: 502, body: { error: "server error" } }), "Erreur du serveur (HTTP 502). Réessayez.");
  assert.equal(guardMessage({ status: 500 }), "Erreur du serveur (HTTP 500). Réessayez.");
});

test("a coded refusal still wins over the status", () => {
  assert.match(guardMessage({ status: 409, body: { code: "last_admin" } }), /dernier administrateur/);
});
