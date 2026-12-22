// The rules of the 2026-12 web audit that need no browser (the rest is
// test/shell/run.mjs). SRC=<other src> replays them on another tree.
import test from "node:test";
import assert from "node:assert/strict";
import { join } from "node:path";
import { readFileSync, readdirSync } from "node:fs";
import { fileURLToPath, pathToFileURL } from "node:url";
import { get } from "svelte/store";

globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {}, key: () => null, length: 0 };
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
globalThis.sessionStorage = globalThis.localStorage;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };
globalThis.indexedDB = { open() { throw new Error("no IndexedDB here"); } };

const SRC = process.env.SRC || fileURLToPath(new URL("../src", import.meta.url));
const load = (p) => import(pathToFileURL(join(SRC, p)).href);
const read = (p) => readFileSync(join(SRC, p), "utf8");
const { toasts } = await load("lib/stores.js");
const net = await load("lib/net.js");

test("the same sentence is said once, with its newest action and a fresh delay", (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const ran = [];
  const end = (n) => toasts.push("Fin de la file", "info", 6000, { label: "Relancer", run: () => ran.push(n) });
  end(1);
  t.mock.timers.tick(4000);
  end(2);
  end(3);
  assert.equal(get(toasts).length, 1, "one pill, not three");
  get(toasts)[0].action.run();
  assert.deepEqual(ran, [3], "the newest action answers");
  t.mock.timers.tick(3000);
  assert.equal(get(toasts).length, 1, "the first push's timer does not take it away");
  t.mock.timers.tick(3001);
  assert.equal(get(toasts).length, 0);
  // Another sentence, or the same one with a button this time, is another toast.
  toasts.push("a");
  toasts.push("b");
  toasts.push("a", "info", 2600, { label: "Annuler", run() {} });
  assert.equal(get(toasts).length, 3);
  t.mock.timers.tick(10000);
  assert.equal(get(toasts).length, 0);
});

test("a flapping link recovers the failed screens once per gap, never per flap", (t) => {
  t.mock.timers.enable({ apis: ["setTimeout", "Date"], now: 1_000_000 });
  const seen = [];
  const stop = net.recoveredAt.subscribe((v) => v && seen.push(v));
  net.reportOnline();
  for (let i = 0; i < 5; i++) {
    net.reportOffline();
    net.reportOnline();
    t.mock.timers.tick(1000);
  }
  assert.equal(seen.length, 1, "the first recovery is served at once");
  t.mock.timers.tick(net.RECOVER_GAP_MS);
  assert.equal(seen.length, 2, "the flaps that followed share one more");
  t.mock.timers.tick(60000);
  assert.equal(seen.length, 2);
  // Still down when the gap ends: nothing is asked.
  net.reportOffline();
  net.reportOnline();
  net.reportOffline();
  net.reportOnline();
  net.reportOffline();
  const n = seen.length;
  t.mock.timers.tick(1000);
  assert.equal(seen.length, n);
  net.reportOnline();
  stop();
});

test("no style falls back to a dark literal for a token every theme defines", () => {
  const bad = [];
  const walk = (dir) =>
    readdirSync(join(SRC, dir), { withFileTypes: true }).forEach((e) => {
      const p = join(dir, e.name);
      if (e.isDirectory()) return walk(p);
      if (/\.(svelte|css)$/.test(e.name) && !/Genre/.test(e.name) && /var\(--surface-2,/.test(read(p))) bad.push(p);
    });
  walk(".");
  assert.deepEqual(bad, []);
  assert.match(read("app.css"), /--surface-2: var\(--s2\);/);
});

test("the unopened sheets are warmed from the worker's cache, never over the link", async (t) => {
  const { warmChunks } = await load("lib/lazychunk.js");
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const run = async (controller) => {
    const asked = [];
    const win = { navigator: { serviceWorker: { controller } }, setTimeout };
    warmChunks([async () => asked.push(1), async () => (asked.push(2), Promise.reject(new Error("gone"))), async () => asked.push(3)], { win });
    for (let i = 0; i < 12; i++) {
      t.mock.timers.tick(6000);
      for (let k = 0; k < 6; k++) await Promise.resolve();
    }
    return asked;
  };
  assert.deepEqual(await run(null), []);
  assert.deepEqual(await run({}), [1, 2, 3], "one after the other, a failure stops nothing");
});

test("a party's host sheet has no clock figures, and a guest's button keeps its halo", () => {
  assert.doesNotMatch(read("components/PartySheet.svelte"), /Horloge de cet appareil/);
  // The button stands 20 px from the screen's edge: blur + spread must stay inside.
  const [, blur, spread] = read("routes/Party.svelte").match(/\.primary \{[^}]*box-shadow: 0 \d+px (\d+)px(?: (-?\d+)px)? color-mix/s);
  assert.ok(+blur + +(spread || 0) <= 20, `${blur} ${spread}`);
});
