// The back arrows trusted `history.length > 1`, which counts the tab's whole
// history: a deep link opened from a message or a search engine went BACK OUT
// of the app instead of to its parent screen (audit webcomp01-07, 2026-12).
// nav.js now stamps each entry with how many of the app's entries lie behind it.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

// A tab whose history already holds a page from another site.
const stack = [{ state: null, hash: "#outside" }];
let at = 0;
const listeners = {};
globalThis.window = {
  addEventListener: (ev, fn) => (listeners[ev] ||= []).push(fn),
  removeEventListener() {},
  history: {
    get length() {
      return stack.length;
    },
    get state() {
      return stack[at].state;
    },
    replaceState(state) {
      stack[at].state = state;
    },
    back() {
      at -= 1;
      for (const fn of listeners.popstate || []) fn();
    },
  },
};
function open(hash) {
  stack.splice(at + 1);
  stack.push({ state: null, hash });
  at = stack.length - 1;
  for (const fn of listeners.hashchange || []) fn();
}

const { canGoBack } = await import("../src/lib/nav.js");

test("the entry the app was opened on has nothing of the app behind it", () => {
  open("#/album/1"); // the deep link
  assert.equal(window.history.length, 2, "history.length says there is a page behind");
  assert.equal(canGoBack(), false, "but it is not the app's");
});

test("a screen opened from inside the app goes back to it", () => {
  open("#/artist/2");
  assert.equal(canGoBack(), true);
  window.history.back();
  assert.equal(canGoBack(), false, "back on the first entry");
  open("#/playlist/3");
  assert.equal(canGoBack(), true, "a push from the first entry is one deep");
});

test("a reload keeps the depth: it lives in history.state", () => {
  assert.equal(stack[at].state.nsDepth, 1);
});

test("no back arrow reads history.length any more", () => {
  for (const f of ["components/BackButton.svelte", "routes/ReleaseShelf.svelte"]) {
    const src = readFileSync(new URL(`../src/${f}`, import.meta.url), "utf8");
    assert.doesNotMatch(src, /history\.length/, f);
    assert.match(src, /canGoBack\(\)/, f);
  }
});
