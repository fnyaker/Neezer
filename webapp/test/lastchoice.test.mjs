// The format an export or a share was last used with (lib/lastchoice.js).
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, localStorage, location: { href: "http://x/app/", hash: "" } };
globalThis.location = globalThis.window.location;

const account = await import("../src/lib/account.js");
const { keepChoice, lastChoice } = await import("../src/lib/lastchoice.js");

test("a choice is kept per sheet and per account, and only while it is offered", () => {
  account.switchAccount({ id: "u1", name: "a" });
  assert.equal(lastChoice("export.audio", ["mp3", "flac"], "mp3"), "mp3");
  assert.equal(keepChoice("export.audio", "flac"), "flac");
  assert.equal(lastChoice("export.audio", ["mp3", "flac"], "mp3"), "flac");
  assert.equal(lastChoice("export.audio", ["mp3"], "mp3"), "mp3"); // no longer offered
  assert.equal(lastChoice("share.clip", ["mp3", "flac"], "mp3"), "mp3"); // another sheet
  account.switchAccount({ id: "u2", name: "b" });
  assert.equal(lastChoice("export.audio", ["mp3", "flac"], "mp3"), "mp3");
});

test("a damaged store is no choice at all", () => {
  account.switchAccount({ id: "u3", name: "c" });
  keepChoice("export.audio", "flac");
  for (const k of mem.keys()) if (k.includes("ui.lastChoice")) mem.set(k, "[1");
  assert.equal(lastChoice("export.audio", ["mp3", "flac"], "mp3"), "mp3");
});
