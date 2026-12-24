// A link to the screen already shown brings it back to its top (lib/retap.js):
// re-tapping the current tab, as on iOS, Android, Spotify and Deezer. Only an
// EXACT same route counts — a link to another screen, or to the same screen
// with another query, is a navigation and keeps the router's own behaviour.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.location = globalThis.window.location;

const { routeOf, linksHere, inTab } = await import("../src/lib/retap.js");

test("the route a hash names", () => {
  assert.equal(routeOf("#/library"), "/library");
  assert.equal(routeOf("#/"), "/");
  assert.equal(routeOf(""), "/");
  assert.equal(routeOf("#"), "/");
  assert.equal(routeOf("http://x/app/#/search?q=a"), "/search?q=a");
});

test("only a link to the very route on screen is a re-tap", () => {
  assert.ok(linksHere("#/", "#/"));
  assert.ok(linksHere("#/", ""), "the home before any hash");
  assert.ok(linksHere("#/library", "#/library"));
  assert.ok(!linksHere("#/library", "#/library/playlists"), "a sub-screen: the tab navigates");
  assert.ok(!linksHere("#/search", "#/search?q=daft"), "another query is another screen");
  assert.ok(!linksHere("#/", "#/settings"));
  assert.ok(!linksHere("https://deezer.com/#/", "#/"), "an outside link is never a re-tap");
  assert.ok(!linksHere(null, "#/"));
});

test("a tab holds its own route and what is below it", () => {
  assert.ok(inTab("/search", "#/search"));
  assert.ok(inTab("/search", "#/search/daft%20punk"));
  assert.ok(inTab("/search", "#/search?q=a"));
  assert.ok(!inTab("/search", "#/searches"));
  assert.ok(!inTab("/search", "#/library"));
  assert.ok(!inTab("/search", ""));
});
