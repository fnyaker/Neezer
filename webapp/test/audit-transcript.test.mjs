// The transcript panel's page while listening (audit webcomp06-05): a page is
// 200 lines (~20 min), and once the voice is past its last line the panel must
// turn to the page that holds it instead of keeping that line « current » for
// the rest of the episode.
import test from "node:test";
import assert from "node:assert/strict";
import { pageTurnAt, segmentAt } from "../src/lib/transcript.js";

const seg = (start, end) => ({ start, end, text: "x" });
// Page 2 of 3: lines 200..399, from 1200 s to 2400 s.
const page2 = Array.from({ length: 200 }, (_, i) => seg(1200 + i * 6, 1200 + i * 6 + 5));
const total = 600;

test("inside the page: no turn, and the line is the one being heard", () => {
  assert.equal(pageTurnAt(page2, 200, total, 1500), null);
  assert.equal(segmentAt(page2, 1500), 50);
  // between two lines of the page, or a short pause after the last one
  assert.equal(pageTurnAt(page2, 200, total, 2395.5), null);
  assert.equal(pageTurnAt(page2, 200, total, 2394 + 5 + 1.5), null);
});

test("past the last line with more lines after it: turn to where the voice is", () => {
  assert.equal(pageTurnAt(page2, 200, total, 2410), 2410);
});

test("before the first line of a later page (a seek back): turn back", () => {
  assert.equal(pageTurnAt(page2, 200, total, 600), 600);
  // the first page has nothing before it to turn to
  const page1 = page2.map((s) => seg(s.start - 1200, s.end - 1200));
  assert.equal(pageTurnAt(page1, 0, total, 0.5), null);
});

test("the last page never turns forward, and an empty or broken page never turns", () => {
  assert.equal(pageTurnAt(page2, 400, total, 99999), null);
  assert.equal(pageTurnAt([], 0, total, 50), null);
  assert.equal(pageTurnAt(page2, 200, total, NaN), null);
});
