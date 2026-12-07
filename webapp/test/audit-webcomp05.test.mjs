// Audit lot webcomp05 (2026-12): the export downloads that a refusal turned
// into a page of JSON (lib/download.js), and the source-level guards of the
// component fixes checked in headless Chromium (the numbers are in the PR):
// the similar-neighbours poll, the share sheet's link per track, the remote
// sheet's re-read, the row's double-click, the replace sheet's confirmation.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { startDownload, readRefusal } from "../src/lib/download.js";

const SRC = process.env.SRC ? new URL("file://" + process.env.SRC.replace(/\/?$/, "/")) : new URL("../src/", import.meta.url);
const read = (p) => readFileSync(new URL(p, SRC), "utf8");
const script = (src) => src.slice(0, src.indexOf("</script>", src.lastIndexOf("<script")));

// A document with just what startDownload touches.
function fakeDoc() {
  const frames = [];
  const doc = {
    body: {
      appendChild(el) {
        el.srcAtInsert = el.src;
        frames.push(el);
        el.isConnected = true;
      },
    },
    createElement() {
      const listeners = {};
      return {
        style: {},
        setAttribute() {},
        addEventListener(t, f) {
          listeners[t] = f;
        },
        removeEventListener(t) {
          delete listeners[t];
        },
        remove() {
          this.isConnected = false;
        },
        fire(t) {
          listeners[t]?.();
        },
        get listening() {
          return !!listeners.load;
        },
      };
    },
  };
  return { doc, frames };
}

const docWith = (text, status) => ({
  contentDocument: { URL: "http://x/api/export", body: { textContent: text } },
  contentWindow: { performance: { getEntriesByType: () => [{ responseStatus: status }] } },
});

test("a refusal's JSON becomes an error with its status and the server's words", () => {
  const e = readRefusal(docWith('{"error":"un export est déjà en cours","code":"export_running"}', 429));
  assert.equal(e.status, 429);
  assert.equal(e.message, "un export est déjà en cours");
  assert.equal(e.code, "export_running");
});

test("the browser's own error page (not ours, unreadable) is the network", () => {
  const frame = {
    get contentDocument() {
      throw new Error("SecurityError");
    },
  };
  const e = readRefusal(frame);
  assert.equal(e.status, 0);
  assert.equal(e.offline, true);
});

test("Firefox's JSON viewer text still yields the object", () => {
  const e = readRefusal(docWith('JSON Raw Data Headers {"error":"not found"}', 404));
  assert.equal(e.message, "not found");
  assert.equal(e.status, 404);
});

test("startDownload loads the URL in a frame, never the page, and reports a refusal once", () => {
  const { doc, frames } = fakeDoc();
  const got = [];
  startDownload("/api/export/playlist/1?fmt=mp3", { doc, onRefused: (e) => got.push(e), keepMs: 1e9 });
  assert.equal(frames.length, 1);
  assert.equal(frames[0].srcAtInsert, "/api/export/playlist/1?fmt=mp3", "src is set before insertion");
  Object.assign(frames[0], docWith('{"error":"export already running"}', 429));
  frames[0].fire("load");
  frames[0].fire("load");
  assert.equal(got.length, 1);
  assert.equal(got[0].status, 429);
  assert.equal(frames[0].listening, false);
});

test("a download (no document, no load) reports nothing; cancel drops the frame", async () => {
  const { doc, frames } = fakeDoc();
  const got = [];
  const d = startDownload("/api/x", { doc, onRefused: (e) => got.push(e), keepMs: 1e9 });
  d.cancel();
  await new Promise((r) => setTimeout(r, 5));
  assert.equal(got.length, 0);
  assert.equal(frames[0].isConnected, false);
});

test("an initial about:blank load is not taken for the answer", () => {
  const { doc, frames } = fakeDoc();
  const got = [];
  const d = startDownload("/api/x", { doc, onRefused: (e) => got.push(e), keepMs: 1e9 });
  frames[0].contentDocument = { URL: "about:blank", body: { textContent: "" } };
  frames[0].fire("load");
  assert.equal(got.length, 0);
  assert.equal(frames[0].listening, true);
  d.cancel();
});

test("no export sheet navigates the app to an /api URL any more", () => {
  for (const f of ["components/TranscriptExportSheet.svelte", "components/ExportSheet.svelte"]) {
    const src = script(read(f));
    assert.doesNotMatch(src, /location\.href\s*=/, `${f}: location.href replaces the app on a refusal`);
    assert.match(src, /startDownload\(/, `${f}: goes through lib/download.js`);
    assert.match(src, /onRefused/, `${f}: says why a download was refused`);
  }
});
