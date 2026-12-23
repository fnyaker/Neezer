// public/screen/formats.js, the page script that decides what a browser with no
// account is sent. Run as the browser runs it: a classic script, on a window.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const SOURCE = readFileSync(new URL("../public/screen/formats.js", import.meta.url), "utf8");

/** A browser that says it plays `types`; `bps` is what the probe measures. */
function browser(types, { bps = 0, store = {}, connection, coarse = false } = {}) {
  let now = 1000;
  class XHR {
    open() {}
    send() {
      this.readyState = 2;
      this.onreadystatechange();
      const bytes = 192 * 1024;
      now += bps ? (bytes * 8000) / bps : 0;
      this.status = bps ? 200 : 503;
      this.response = { byteLength: bytes };
      this.onload();
    }
  }
  const window = {
    localStorage: { getItem: (k) => store[k] ?? null, setItem: (k, v) => (store[k] = v) },
    navigator: { connection },
    matchMedia: () => ({ matches: coarse }),
    innerWidth: coarse ? 390 : 1920,
  };
  vm.runInNewContext(SOURCE, { window, XMLHttpRequest: XHR, Date: { now: () => now } });
  const F = window.NzFormats;
  F.init({ canPlayType: (t) => (types.some((k) => t.includes(k)) ? "maybe" : "") });
  return F;
}
const ALL = ["opus", "mp4", "mpeg", "flac"];

test("Opus first, then AAC, MP3 at the very last", () => {
  assert.equal(browser(ALL).pick("OPUS_128"), "OPUS_128");
  assert.equal(browser(["mp4", "mpeg"]).pick("OPUS_320"), "AAC_256");
  assert.equal(browser(["mpeg"]).pick("OPUS_128"), "MP3_192");
  assert.equal(browser([]).pick("OPUS_128"), "MP3_192", "one last try");
  assert.equal(browser([]).pick("OPUS_128", { MP3: 1 }), null);
});

test("the archived file only where it is allowed AND the link was measured to carry it", () => {
  assert.equal(browser(ALL).pick("FLAC"), "OPUS_320", "not measured");
  const slow = browser(ALL, { bps: 2e6 });
  slow.measure("/probe");
  assert.equal(slow.pick("FLAC"), "OPUS_320");
  const fast = browser(ALL, { bps: 30e6 });
  fast.measure("/probe");
  assert.equal(fast.pick("FLAC"), "FLAC");
  assert.equal(fast.pick("OPUS_128"), "OPUS_128", "not above what was chosen");
  fast.slow();
  assert.equal(fast.pick("FLAC"), "OPUS_320", "it stalled");
  const deaf = browser(["opus"], { bps: 30e6 });
  deaf.measure("/probe");
  assert.equal(deaf.pick("FLAC"), "OPUS_320");
});

test("what really happened outweighs what the browser says, and is remembered", () => {
  const store = {};
  const liar = browser(ALL, { store });
  liar.failed("OPUS_128");
  assert.equal(liar.pick("OPUS_128"), "AAC_128");
  assert.equal(browser(ALL, { store }).pick("OPUS_128"), "AAC_128");
  // One title that fails where the format plays is that title's fault.
  const fine = browser(ALL);
  fine.played("OPUS_128");
  fine.failed("OPUS_128");
  assert.equal(fine.pick("OPUS_128"), "OPUS_128");
  assert.equal(fine.pick("OPUS_128", { OPUS: 1 }), "AAC_128", "skipped for this one");
});

test("nobody's mobile data is spent on a measure", () => {
  assert.equal(browser(ALL, { connection: { type: "cellular", effectiveType: "4g" } }).mayMeasure(), false);
  assert.equal(browser(ALL, { connection: { saveData: true } }).mayMeasure(), false);
  assert.equal(browser(ALL, { connection: { effectiveType: "3g" } }).mayMeasure(), false);
  assert.equal(browser(ALL, { coarse: true }).mayMeasure(), false, "a phone that says nothing");
  assert.equal(browser(ALL, { connection: { effectiveType: "4g" } }).mayMeasure(), true);
  assert.equal(browser(ALL).mayMeasure(), true);
});

test("the pages of a screen run on a 2016 television: no syntax past ES5", () => {
  for (const f of ["formats.js", "cast.js"]) {
    const s = readFileSync(new URL(`../public/screen/${f}`, import.meta.url), "utf8").replace(/\/\*[\s\S]*?\*\//g, "");
    assert.doesNotMatch(s, /=>|`|\b(const|let|class|async|await)\s|\bfetch\(|\.\.\.[a-z]|\?\./, f);
  }
});
