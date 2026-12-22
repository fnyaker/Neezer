// The tab's title, the wheel over the volume, a list's length in words.
import assert from "node:assert";
import { test } from "node:test";
import { span } from "../src/lib/format.js";
import { pageTitle } from "../src/lib/pagetitle.js";
import { wheelLevel } from "../src/lib/wheelvolume.js";

test("the tab says what plays, and the app's name when nothing does", () => {
  const track = { title: "Danse", artists: [{ name: "Cœur" }, { name: "Vent" }] };
  assert.match(pageTitle(track, true), /^Danse · Cœur/);
  assert.equal(pageTitle(track, false), "Neezer");
  assert.equal(pageTitle(null, true), "Neezer");
  assert.equal(pageTitle({ title: "Épisode 1" }, true), "Épisode 1");
});

test("a notch of the wheel is 5 %, a trackpad moves by fractions, the ends hold", () => {
  assert.equal(wheelLevel(0.5, { deltaY: -100 }), 0.55);
  assert.equal(wheelLevel(0.5, { deltaY: 10 }), 0.495);
  assert.equal(wheelLevel(0.5, { deltaY: 3, deltaMode: 1 }), 0.451);
  assert.equal(wheelLevel(0.98, { deltaY: -400 }), 1);
  assert.equal(wheelLevel(0, { deltaY: 100 }), 0);
});

test("a list's length is said, not clocked", () => {
  const plain = (s) => s.replace(/[\u202f\u00a0]/g, " ");
  assert.deepEqual(
    [0, 45, 59.7, 636, 3599, 3600, 3942, 35990, 1028067].map((s) => plain(span(s))),
    ["0 min", "45 s", "1 min", "11 min", "1 h", "1 h", "1 h 06", "10 h", "286 h"],
  );
});
