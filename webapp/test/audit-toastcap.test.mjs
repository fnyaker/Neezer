// A burst of failures (a lost network under a 200-title action) stacked one
// toast per item with no limit: the pile covered the player and kept growing.
// The stack keeps at most TOAST_MAX (motion M4: a screen never holds more than
// a handful), dropping the oldest plain toast first so an « Annuler » or a
// « Réessayer » still on screen is not the one lost (audit webcomp05, 2026-12).
import test from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";

globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {}, key: () => null, length: 0 };
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
globalThis.sessionStorage = globalThis.localStorage;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };
globalThis.indexedDB = { open() { throw new Error("no IndexedDB here"); } };

const { toasts, TOAST_MAX } = await import("../src/lib/stores.js");

test("the stack never holds more than TOAST_MAX", () => {
  for (let i = 0; i < 40; i++) toasts.push(`échec ${i}`, "error", 60000);
  const list = get(toasts);
  assert.equal(list.length, TOAST_MAX);
  assert.equal(list.at(-1).message, "échec 39", "the newest stays");
  for (const t of list) toasts.dismiss(t.id);
});

test("a toast with an action outlives plain ones pushed after it", () => {
  toasts.push("Titre retiré", "info", 60000, { label: "Annuler", run() {} });
  for (let i = 0; i < 10; i++) toasts.push(`info ${i}`, "info", 60000);
  const list = get(toasts);
  assert.equal(list.length, TOAST_MAX);
  assert.ok(list.some((t) => t.action), "the undo is still there");
  for (const t of list) toasts.dismiss(t.id);
});
