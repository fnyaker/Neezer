// `format.js#duration` and the native `nzDuration` (designsystem/Media.kt) write
// the same thing; `DurationTest.kt` holds the same cases on the JVM.
import test from "node:test";
import assert from "node:assert/strict";
import { duration, timeEnd } from "../src/lib/format.js";

test("a duration reads m:ss, then h:mm:ss past an hour", () => {
  assert.equal(duration(0), "0:00");
  assert.equal(duration(187), "3:07");
  assert.equal(duration(3599), "59:59");
  assert.equal(duration(3600), "1:00:00");
  assert.equal(duration(5525), "1:32:05");
  assert.equal(duration(36001), "10:00:01");
});

test("a negative or missing duration is 0:00, never a minus sign", () => {
  assert.equal(duration(-5), "0:00");
  assert.equal(duration(undefined), "0:00");
  assert.equal(duration(null), "0:00");
  assert.equal(duration(NaN), "0:00");
});

test("the end of a progress bar: the length, or what is left, and both ends add up", () => {
  assert.equal(timeEnd(60.9, 234.6, false), "3:54");
  assert.equal(timeEnd(60.9, 234.6, true), "-2:54");
  assert.equal(timeEnd(234.9, 234.6, true), "-0:00");
  assert.equal(timeEnd(3, 0, true), "0:00", "an unknown length has nothing left to say");
});
