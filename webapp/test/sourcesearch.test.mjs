// lib/sourcesearch.js: which sources a search asks by themselves, and by which
// door, without ever writing one's name.
import { test } from "node:test";
import assert from "node:assert/strict";
import { api } from "../src/lib/api.js";
import { askSource, askWider, askedFor, askedSources, searchable, sourceFailure, widens } from "../src/lib/sourcesearch.js";

const deezer = { id: "deezer", name: "Deezer", search: false, wide: false };
const youtube = { id: "youtube", name: "YouTube", search: true, wide: true };
const qobuz = { id: "qobuz", name: "Qobuz", search: true, wide: false };
const all = () => true;
const ids = (list) => list.map((s) => s.id);

test("the source that leads, then the first fallback, each by itself", () => {
  assert.deepEqual(ids(askedSources(deezer, [youtube, qobuz], all)), ["youtube"]);
  assert.deepEqual(ids(askedSources(qobuz, [youtube], all)), ["qobuz", "youtube"]);
  assert.deepEqual(ids(askedSources(youtube, [], all)), ["youtube"]);
  assert.deepEqual(askedSources(deezer, [], all), []);
  assert.deepEqual(askedSources(null, [], all), []);
  // Not this person's: neither a request nor a chip, and the next one is asked.
  assert.deepEqual(ids(askedSources(qobuz, [youtube], (id) => id !== "qobuz")), ["youtube"]);
  assert.deepEqual(ids(askedSources(deezer, [youtube, qobuz], (id) => id !== "youtube")), ["qobuz"]);
});

test("a server that predates the words had YouTube only", () => {
  assert.equal(searchable({ id: "youtube" }), true);
  assert.equal(widens({ id: "youtube" }), true);
  assert.equal(searchable({ id: "deezer" }), false);
  assert.equal(searchable(null), false);
});

test("one request per question, at the door the server has", async () => {
  const asked = [];
  const real = globalThis.fetch;
  globalThis.fetch = async (url) => {
    asked.push(String(url));
    return new Response(JSON.stringify({ tracks: [{ title: "t" }], track: { title: "v" } }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    });
  };
  try {
    assert.equal((await askSource(qobuz, "a b")).length, 1);
    await askWider(youtube, "a b");
    await askSource({ id: "youtube", name: "YouTube" }, "a b");
    await askWider({ id: "youtube", name: "YouTube" }, "a b");
    assert.deepEqual(await askSource(youtube, "https://youtu.be/fa5IWHDbftI?si=who-shared-it"), [{ title: "v" }]);
    await api.search("a b", { lead: false, wait: 800 });
  } finally {
    globalThis.fetch = real;
  }
  assert.deepEqual(asked.map((u) => u.replace(/^.*\/api/, "")), [
    "/search/source/qobuz?q=a%20b",
    "/search/source/youtube?q=a%20b&wide=1",
    "/youtube/search?q=a%20b",
    "/youtube/search?wide=1&q=a%20b",
    "/youtube/video?url=" + encodeURIComponent("https://youtu.be/fa5IWHDbftI"),
    "/search?q=a%20b&lead=0&wait=800",
  ]);
});

test("a failure names the source it is about", () => {
  assert.match(sourceFailure({ status: 503 }, qobuz, "x"), /^Qobuz ne répond pas/);
  assert.match(sourceFailure({ status: 403 }, qobuz, "x"), /Qobuz/);
  assert.equal(sourceFailure({ status: 0 }, qobuz, "x"), "x");
});

test("a video link is asked of the source it belongs to, and of no other", () => {
  assert.deepEqual(askedFor([qobuz, youtube], "https://youtu.be/fa5IWHDbftI"), [youtube]);
  assert.deepEqual(askedFor([qobuz, youtube], "a b"), [qobuz, youtube]);
  assert.deepEqual(askedFor([qobuz], "https://youtu.be/fa5IWHDbftI"), [qobuz], "its source is off: nothing changes");
});
