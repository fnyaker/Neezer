// Audit WEBLIB01-11: the client analysis run and a failure that is NOT the
// track's — the measuring thread that cannot start on this browser, the
// extractor that does not load. Each track still downloaded its whole FLAC
// (and, for the extractor, the model again) to fail the same way: on a
// 60-track todo, 60 downloads and 60 measure attempts for 60 identical lines.
// The same cause N times in a row now ends that part of the work, and says so.
import test from "node:test";
import assert from "node:assert/strict";
import { createRunner, SAME_MEASURE_FAILURES, SAME_EMBED_FAILURES } from "../src/lib/analysis/runner.js";

const T = (id, need) => ({ id, title: "t" + id, url: "/api/stream/" + id, rate: 44100, channels: 2, ...(need ? { need } : {}) });
const ids = (n, p = "t") => Array.from({ length: n }, (_, i) => p + i);
function world({ tracks, extractor = null }) {
  const count = { downloads: 0, measures: 0, embeds: 0, posted: [], vectors: [] };
  let asked = false;
  const d = {
    api: {
      analysisPlan: async () => ({ unmeasured: tracks.length, stale_measure: 0 }),
      analysisTodo: async () => {
        if (asked) return { tracks: [], next: null, version: 7 };
        asked = true;
        return { tracks, next: null, version: 7, spectral_seconds: 600, tempo_seconds: 1200, extractor };
      },
      analysisMeasures: async (id, body) => (count.posted.push([id, !!body.embedding]), { ok: true }),
      analysisEmbedding: async (id) => (count.vectors.push(id), { ok: true }),
    },
    fetchBlocks: async () => (count.downloads++, new Uint8Array(1)),
    decode: async () => ({ channels: [new Float32Array(1)], mono44: new Float32Array(1) }),
    measure: async () => (count.measures++, { spectral: { centroid: 1 }, tempo: null }),
  };
  return { d, count };
}

test("a measuring thread that cannot work stops the run instead of failing every track", async () => {
  const { d, count } = world({ tracks: ids(60).map((id) => T(id)) });
  d.measure = async () => {
    count.measures++;
    throw new Error("measure.wasm: HTTP 404");
  };
  const r = createRunner(d);
  await r.run();
  const s = r.state();
  assert.equal(count.downloads, SAME_MEASURE_FAILURES, `${SAME_MEASURE_FAILURES} FLACs downloaded, not 60`);
  assert.equal(count.measures, SAME_MEASURE_FAILURES);
  assert.equal(s.failed, SAME_MEASURE_FAILURES);
  assert.match(s.error, /measure\.wasm: HTTP 404/, "the run ends with the cause");
  assert.equal(s.running, false);
});

test("different causes, or a success in between, are the tracks' own: the run goes on", async () => {
  const { d, count } = world({ tracks: ids(30).map((id) => T(id)) });
  let n = 0;
  d.measure = async () => {
    n++;
    if (n % 5 === 0) return { spectral: { centroid: 1 }, tempo: null }; // one in five is fine
    throw new Error(n % 2 ? "silence" : "silence"); // the same words, but never 5 in a row
  };
  const r = createRunner(d);
  await r.run();
  const s = r.state();
  assert.equal(s.error, null);
  assert.equal(count.downloads, 30);
  assert.equal(s.done, 6);
  assert.equal(s.failed, 24);
});

test("an extractor that does not load is given up on; the measures go on", async () => {
  const both = { measure: true, embed: true };
  const only = { measure: false, embed: true };
  const tracks = [...ids(10, "m").map((id) => T(id, both)), ...ids(10, "v").map((id) => T(id, only))];
  const { d, count } = world({ tracks, extractor: { url: "/api/analysis/extractor/model", version: 3 } });
  d.embed = async () => {
    count.embeds++;
    throw new Error("no available backend found");
  };
  const r = createRunner(d);
  await r.run();
  const s = r.state();
  assert.equal(count.embeds, SAME_EMBED_FAILURES, `the model is tried ${SAME_EMBED_FAILURES} times, not 20`);
  assert.equal(count.posted.length, 10, "the ten measures are all sent");
  assert.equal(count.downloads, 10, "a title that only lacked its vector is not downloaded for nothing (20 before)");
  assert.equal(s.failed, 20);
  assert.equal(s.error, null);
  assert.match(s.failures[0].reason, /empreinte.*no available backend/);
  assert.match(s.failures.at(-1).reason, /empreinte.*no available backend/, "each line still says why");
});
