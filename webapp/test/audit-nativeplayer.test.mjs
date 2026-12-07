// Audit WEBLIB01-12: a `blob:` source on the app's player (what the play cache
// hands it offline) plays on an inner <audio>, but `load()` still sends `clear`
// to the app and waits for its echo. The echo used to be dropped by the web
// gate of `_onState`, so 1.5 s after EVERY blob load the element declared the
// app « out of step » (and `probe()` could not be answered either): Player
// re-attached the title every ~3 s, and a paused one switched the app's player
// off for a day. Measured before the fix: 1 nsdesync per load, probe rejected.
import test from "node:test";
import assert from "node:assert/strict";

const store = new Map();
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => store.set(k, String(v)),
  removeItem: (k) => store.delete(k),
};
globalThis.window = { addEventListener() {}, location: { href: "http://srv/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;
class FakeAudio extends EventTarget {
  constructor() {
    super();
    this.paused = true;
  }
  load() {}
  play() {
    this.paused = false;
    return Promise.resolve();
  }
  pause() {
    this.paused = true;
  }
  removeAttribute() {}
}
globalThis.Audio = FakeAudio;

const N = await import("../src/lib/audio/nativeplayer.js");

// The app: answers each command with a state that has seen it (NativeAudio.kt's
// `send(null)` after `clear`/`state`), or stays silent when `answers` is false.
// Ids never repeat, as in the app: a late answer to a released player must not
// be read as one about the next test's.
let next = 1;
function app({ version = 12, answers = true } = {}) {
  const sent = [];
  window.NSNative = {
    bridgeVersion: () => version,
    nativeAudio: () => true,
    naCreate: () => next++,
    naCmd: (id, json) => {
      const m = JSON.parse(json);
      sent.push(m.op);
      if (answers)
        setTimeout(() => window.__nsAudio?.(id, { c: m.c, pc: m.c, tc: m.c, st: 1, p: true, t: 0 }), 5);
    },
  };
  N.resetNativeAudio();
  return sent;
}
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

for (const version of [12, 6]) {
  test(`a blob on the app's player (bridge ${version}): the app's echo of « clear » is heard, no desync`, async () => {
    const sent = app({ version });
    const el = N.createNativeElement();
    const said = [];
    el.addEventListener("nsdesync", () => said.push(el.desyncReason));
    el.src = "blob:http://srv/1234";
    el.load();
    await el.play();
    await wait(1700);
    assert.deepEqual(sent, ["clear"], "one command for a blob load");
    assert.deepEqual(said, [], "0 nsdesync 1.7 s after the load (1 before the fix)");
    // The probe Player.svelte runs before it re-attaches a title is answerable too.
    await assert.doesNotReject(el.probe(300));
    el.release();
  });
}

test("a blob on an app that really stopped answering is still reported", async () => {
  app({ answers: false });
  const el = N.createNativeElement();
  const said = [];
  el.addEventListener("nsdesync", () => said.push(el.desyncReason));
  el.src = "blob:http://srv/5678";
  el.load();
  await wait(1700);
  assert.deepEqual(said, ["no answer to clear"]);
  await assert.rejects(el.probe(100), /did not answer/);
  el.release();
});

test("an app error while a blob plays does not end the page's own playback", async () => {
  app();
  const el = N.createNativeElement();
  let errors = 0;
  el.addEventListener("error", () => errors++);
  el.src = "blob:http://srv/9";
  el.load();
  await el.play();
  window.__nsAudio(el._id, { ev: "error", code: 2, msg: "late error about the previous title", c: 0 });
  await wait(20);
  assert.equal(errors, 0);
  el.release();
});
