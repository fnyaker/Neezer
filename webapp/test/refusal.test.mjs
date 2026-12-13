import test from "node:test";
import assert from "node:assert/strict";
import { providerRefusal } from "../src/lib/refusal.js";

test("a switched-off or unreachable Deezer is named, never a verdict", () => {
  assert.equal(
    providerRefusal({ available: true, reason: "unknown", cause: "deezer-disabled" }),
    "Deezer est désactivé sur le serveur"
  );
  assert.equal(
    providerRefusal({ available: true, reason: "unknown", cause: "deezer-unreachable" }),
    "Deezer est injoignable depuis le serveur"
  );
});

test("no cause, an unknown cause or a real verdict leaves recovery as it was", () => {
  assert.equal(providerRefusal({ available: true, reason: "unknown" }), null); // an older server
  assert.equal(providerRefusal({ available: true, reason: null }), null);
  assert.equal(providerRefusal({ available: true, cause: "youtube-disabled" }), null);
  assert.equal(providerRefusal({ available: false, reason: "unavailable", cause: "deezer-disabled" }), null);
  assert.equal(providerRefusal(null), null);
  assert.equal(providerRefusal("deezer-disabled"), null);
});

test("a YouTube refusal names YouTube, for that title only", async () => {
  const { youtubeRefusal } = await import("../src/lib/refusal.js");
  assert.equal(
    youtubeRefusal({ available: true, reason: "unknown", cause: "youtube-unreachable", retry_in: 59 }),
    "YouTube est injoignable depuis le serveur"
  );
  assert.equal(youtubeRefusal({ available: true, cause: "youtube-disabled" }), "YouTube est désactivé sur le serveur");
  assert.equal(youtubeRefusal({ available: true, cause: "youtube-denied" }), "YouTube n'est pas autorisé pour ce compte");
  assert.equal(youtubeRefusal({ available: true, cause: "deezer-disabled" }), null);
  assert.equal(youtubeRefusal({ available: true, reason: "unknown" }), null);
  assert.equal(youtubeRefusal({ available: false, cause: "youtube-unreachable" }), null);
  assert.equal(youtubeRefusal(null), null);
});
