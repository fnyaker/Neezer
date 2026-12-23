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

test("the neighbours rebuild follows its job through lib/jobpoll.js and says a lost read", () => {
  const src = script(read("components/SimilarRebuild.svelte"));
  assert.match(src, /pollJob\(\{/);
  assert.match(src, /onDestroy\(\(\) => poll\.stop\(\)\)/, "a read landing after destroy arms nothing");
  assert.doesNotMatch(src, /catch \{\s*job = null;/, "one failed read must not hide the running job");
  assert.match(src, /failureCause\(e\)/);
  assert.match(read("components/SimilarRebuild.svelte"), /on:click=\{\(\) => poll\.now\(\)\}>Réessayer/);
});

test("the share sheet writes a link only for the track it was asked for", () => {
  const src = script(read("components/ShareSheet.svelte"));
  for (const fn of ["loadLink", "createLink", "revokeLink", "shareLink"]) {
    const body = src.slice(src.indexOf(`async function ${fn}(`), src.indexOf("\n  }\n", src.indexOf(`async function ${fn}(`)));
    assert.match(body, /const mine = initSeq;/, `${fn}: captures the generation`);
    assert.match(body, /mine !== initSeq/, `${fn}: drops a late answer`);
  }
});

test("a share whose activation lapsed keeps the file and offers a fresh tap", () => {
  const src = script(read("components/ShareSheet.svelte"));
  const sf = src.slice(src.indexOf("async function shareFile("), src.indexOf("async function share()"));
  assert.match(sf, /NotAllowedError[\s\S]*ready = \{ key: shareUrl, file \}/);
  assert.doesNotMatch(src, /e\.name === "AbortError" \|\| e\.name === "NotAllowedError"/, "NotAllowedError is not a cancel");
  assert.match(read("components/ShareSheet.svelte"), /Partager le fichier prêt/);
});

test("the remote sheet reads one list at a time, keeps only the newest answer, and says a failure", () => {
  const full = read("components/RemoteSheet.svelte");
  const src = script(full);
  const load = src.slice(src.indexOf("async function load("), src.indexOf("function retryLoad("));
  assert.match(load, /if \(reading\) return;/);
  assert.match(load, /if \(mine !== gen\) return;/);
  assert.match(load, /loadError = e/);
  for (const fn of ["create", "cut", "cutEverything"]) {
    const body = src.slice(src.indexOf(`async function ${fn}(`), src.indexOf("\n  }\n", src.indexOf(`async function ${fn}(`)));
    assert.match(body, /gen\+\+/, `${fn}: voids an older read`);
  }
  assert.match(full, /\{:else if loadError && !links\.length\}\s*<LoadFailed/);
  assert.match(full, /\{#if links\.length \|\| loadError\}/, "« Tout couper » stays when the list is unknown");
});

test("a row's double-click plays only from its empty parts", () => {
  const src = read("components/TrackRow.svelte");
  assert.match(src, /on:dblclick=\{onDblClick\}/);
  assert.match(script(src), /closest\?\.\("button, a, input, \.titles"\)\) return;/);
  // The widths under a finger are the table's (app.css), and no row rule sets
  // them back to the mouse's: two 44 px targets and their gap need 92.
  assert.match(read("app.css"), /\(pointer: coarse\) \{\s*:root \{\s*--track-play-col: 44px;\s*--track-acts-col: 92px;/);
  assert.doesNotMatch(src, /--(track-)?(play|acts)-col:/);
});

test("the replace sheet says a failed search with its cause and never stays armed to delete", () => {
  const full = read("components/ReplaceSheet.svelte");
  const src = script(full);
  assert.match(full, /\{:else if loadError\}\s*<div class="pad">\s*<LoadFailed/);
  const teardown = src.slice(src.indexOf("function teardown("), src.indexOf("onDestroy(teardown)"));
  assert.match(teardown, /confirming = false;/);
  const load = src.slice(src.indexOf("async function load("), src.indexOf("function submitSearch("));
  assert.match(load, /confirming = false;/);
});

test("cards that could not read their list say why and offer Réessayer", () => {
  assert.match(read("components/ServicesSettings.svelte"), /\{#if !\$services && loadError\}\s*<LoadFailed/);
  assert.match(read("components/SharedLinks.svelte"), /<LoadFailed inline error=\{failed\}/);
  assert.match(read("components/Sidebar.svelte"), /\{:else if !\$playlists && \$playlistsError\}/);
  assert.match(read("components/TranscribeSettings.svelte"), /n'ont pas pu être lus : \{failureCause\(/);
});

test("a big list is archived in lots the server accepts, and the toast says what was refused", () => {
  const src = read("lib/actions.js");
  assert.match(src, /const LOT = 2000;/);
  assert.match(src, /dropped \+= r\?\.dropped/);
  // The favourites used to send every id at once: past 2 000 the server refused
  // the rest and the toast said nothing of it.
  for (const f of ["components/TrackBrowser.svelte", "routes/Library.svelte"]) {
    assert.match(script(read(f)), /archiveTracks\(/, f);
    assert.doesNotMatch(script(read(f)), /api\.download\(/, f);
  }
});

test("a setting changed while another is saving is queued, not dropped", () => {
  const src = script(read("components/TranscribeSettings.svelte"));
  assert.doesNotMatch(src, /if \(!data \|\| busy\) return;/);
  assert.match(src, /chain = chain\.then\(\(\) => send\(key, value, previous\)\)/);
});

test("the slice's failure toasts carry failureCause, not e.message or a bare « Échec »", () => {
  for (const f of ["SourceOrder", "TopBar", "ServicesSettings", "RemoteSheet", "ReplaceSheet"]) {
    const src = script(read(`components/${f}.svelte`));
    assert.doesNotMatch(src, /toasts\.push\(e\?\.message \|\|/, `${f}: raw e.message`);
    assert.doesNotMatch(src, /"Échec"\)/, `${f}: bare Échec`);
    assert.doesNotMatch(src, /ne répond pas, réessa(yez|ie)/, `${f}: a cause-less verdict`);
  }
});

test("the server's Spotify application is in « Serveur », not in the personal « Compte »", () => {
  const page = read("routes/Settings.svelte");
  const at = (tab) => page.indexOf(`{#if tab === "${tab}"}`);
  const card = page.indexOf("<SpotifyApp");
  const block = page.lastIndexOf('{#if tab === "', card);
  assert.ok(card > 0);
  assert.equal(block, page.lastIndexOf('{#if tab === "server"}', card));
  assert.ok(at("account") >= 0);
  assert.match(page, /\{#if \$user\?\.admin && CAN_ADMIN\}\s*<SpotifyApp/);
  assert.doesNotMatch(read("components/ServicesSettings.svelte"), /client_id|setSpotifyApp/);
});
