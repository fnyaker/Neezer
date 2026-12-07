// Audit WEBLIB01-10: the measuring Worker kept its ONNX session under the
// extractor's URL, and that URL is a constant (`/api/analysis/extractor/model`).
// An extractor replaced from the studio was therefore never fetched again by a
// page that had already embedded once: every later vector was computed with the
// PREVIOUS network and stored as the current one. The session is now kept under
// what the server says of the file (url, name, size, version) and released when
// that changes.
import test from "node:test";
import assert from "node:assert/strict";
import { modelKey, sessionKeeper } from "../src/lib/analysis/embed.js";

const URL_ = "/api/analysis/extractor/model";

test("the key names the file, not just its address", () => {
  const a = modelKey({ url: URL_, name: "discogs-effnet.onnx", size: 18_366_619, version: 3 });
  const same = modelKey({ url: URL_, name: "discogs-effnet.onnx", size: 18_366_619, version: 3 });
  const other = modelKey({ url: URL_, name: "other.onnx", size: 21_000_000, version: 3 });
  const resized = modelKey({ url: URL_, name: "discogs-effnet.onnx", size: 18_366_620, version: 3 });
  const bumped = modelKey({ url: URL_, name: "discogs-effnet.onnx", size: 18_366_619, version: 4 });
  assert.equal(a, same);
  assert.notEqual(a, other);
  assert.notEqual(a, resized);
  assert.notEqual(a, bumped);
  // An older server names only the url and the version: still a usable key.
  assert.equal(modelKey({ url: URL_, version: 3 }), modelKey({ url: URL_, version: 3 }));
});

test("one download per model, and a replaced model is fetched again (1 load before the fix)", async () => {
  const loads = [];
  const released = [];
  const keep = sessionKeeper(
    async (model) => {
      loads.push(model.key);
      return { of: model.key };
    },
    async (held) => released.push(held.of)
  );
  const first = { url: URL_, key: modelKey({ url: URL_, name: "a.onnx", size: 10, version: 3 }) };
  const second = { url: URL_, key: modelKey({ url: URL_, name: "b.onnx", size: 12, version: 3 }) };
  const s1 = await keep(first);
  assert.equal(await keep(first), s1);
  assert.equal(loads.length, 1, "the same model is loaded once for a whole library");
  const s2 = await keep(second);
  assert.equal(s2.of, second.key, "the vector is computed with the model the server has NOW");
  assert.equal(loads.length, 2);
  assert.deepEqual(released, [first.key], "the previous session is released");
  // A job from a page that sends no key (an older page talking to this Worker).
  assert.equal((await keep({ url: URL_ })).of, undefined);
  assert.equal(loads.length, 3);
});

test("a model that failed to load is asked again, not remembered", async () => {
  let n = 0;
  const keep = sessionKeeper(async () => {
    if (++n === 1) throw new Error("network");
    return { n };
  });
  await assert.rejects(keep({ url: URL_, key: "k" }), /network/);
  assert.equal((await keep({ url: URL_, key: "k" })).n, 2);
});
