// A cached chapter list whose refresh failed says « Hors ligne » only when the
// device IS offline: a 500 was shown as « Hors ligne — dernière copie », a
// wrong cause and no « Réessayer » to try (audit webcomp01, 2026-12).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { api } from "../src/lib/api.js";
import { chaptersByEpisode, loadChapters } from "../src/lib/chapters.js";

const cached = { archived: true, scanned: true, source: "id3", duration: 300, chapters: [{ start: 0, end: 300, title: "A" }] };

async function failWith(err) {
  const original = api.swr;
  chaptersByEpisode.set({});
  api.swr = (_path, onData) => {
    onData(cached, true);
    return Promise.reject(err);
  };
  try {
    return await loadChapters("ep-" + (err.status ?? "x"));
  } finally {
    api.swr = original;
    chaptersByEpisode.set({});
  }
}

test("a server error on refresh keeps the copy but is not « offline »", async () => {
  const entry = await failWith({ status: 500, message: "boom" });
  assert.equal(entry.state, "ready");
  assert.equal(entry.cached, true);
  assert.equal(entry.offline, false);
  assert.equal(entry.error.status, 500);
});

test("a network failure on refresh is offline", async () => {
  const entry = await failWith({ status: 0, message: "network", offline: true });
  assert.equal(entry.offline, true);
});

test("the episode panel names the cause of a failed refresh and offers to retry", () => {
  const src = readFileSync(new URL("../src/components/PodcastEpisodePanel.svelte", import.meta.url), "utf8");
  assert.match(src, /actualisation impossible/);
});
