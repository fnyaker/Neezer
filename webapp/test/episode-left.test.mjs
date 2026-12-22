// An episode left in the middle (« Suivant », another title, an error) keeps
// its place: on the device at once, on the server behind the next title's load.
// The native core's rule is the same one (nz-core `Reports::podcast_left`).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;
mem.set("auth.user", JSON.stringify({ id: "u1", name: "ada" }));

let posts = [];
let fail = false;
const { api } = await import("../src/lib/api.js");
api.savePodcastProgress = async (id, t, d, done) => {
  posts.push([id, t, d, done]);
  if (fail) throw new Error("offline");
  return {};
};
const lib = await import("../src/lib/podcastProgress.js");
const { getEpisodeProgress, saveEpisodeProgress, markEpisodeFinished } = lib;
const leave = (...a) => lib.leaveEpisode(...a);
const sent = () => {
  const out = posts;
  posts = [];
  return out;
};

test("the place is on the device at once, on the server only behind the next title", () => {
  leave("a", 600.4, 3600);
  assert.equal(getEpisodeProgress("a").t, 600.4);
  assert.deepEqual(sent(), [], "the skip waits for no request");
  lib.sendLeftEpisodes();
  assert.deepEqual(sent(), [["a", 600, 3600, false]]);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent(), [], "once");
});

test("two episodes skipped before the first rung are both told", () => {
  leave("b1", 100, 3600);
  leave("b2", 200, 3600);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent().map((p) => p[0]), ["b1", "b2"]);
});

test("a pause already said the same position: nothing again, not even a fresh date", () => {
  saveEpisodeProgress("c", 300, 3600, true);
  sent();
  const before = getEpisodeProgress("c");
  leave("c", 300.4, 3600);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent(), []);
  assert.equal(getEpisodeProgress("c"), before);
});

test("a position only the device has is told, however little it moved", async () => {
  saveEpisodeProgress("d", 100, 3600); // told
  saveEpisodeProgress("d", 105, 3600); // the 15 s throttle: the device only
  assert.deepEqual(sent().map((p) => p[1]), [100]);
  leave("d", 105.3, 3600);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent().map((p) => p[1]), [105]);

  fail = true;
  saveEpisodeProgress("d", 400, 3600, true); // the pause, on a dead link
  await new Promise((r) => setImmediate(r));
  fail = false;
  sent();
  leave("d", 400, 3600);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent().map((p) => p[1]), [400]);
});

test("below 8 s is an accident; within 15 s of the end is heard", () => {
  leave("e", 7.9, 3600);
  assert.equal(getEpisodeProgress("e"), null);
  leave("f", 3586, 3600);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent(), [["f", 3600, 3600, true]]);
  markEpisodeFinished("f", 3600);
  sent();
  leave("f", 3590, 3600);
  lib.sendLeftEpisodes();
  assert.deepEqual(sent(), [], "already said heard");
});

// -- the player's side: what is read from the element, and when ----------------

const PLAYER = readFileSync(new URL("../src/components/Player.svelte", import.meta.url), "utf8");
function body(name) {
  const at = PLAYER.indexOf(`function ${name}(`);
  assert.ok(at >= 0, `${name} exists`);
  return PLAYER.slice(at, PLAYER.indexOf("\n  }\n", at) + 4);
}
function rig(env) {
  const calls = [];
  new Function(
    "env", "calls",
    `let { audio, loadedEpisode, lastKnownTime = 0, audioOffset = 0, chasing = false } = env;
     const activeOwner = () => "u1";
     const trackTime = () => audio.currentTime + audioOffset;
     const leaveEpisode = (...a) => calls.push(a);
     ${body("leaveLoadedEpisode")}
     leaveLoadedEpisode(env.next, !!env.advanced);
     leaveLoadedEpisode("later", false);`
  )(env, calls);
  return calls;
}
const ep = { id: "A", duration: 3600, owner: "u1" };

test("the player says where the element is, once per episode loaded", () => {
  const playing = { currentTime: 600, duration: 3500 };
  assert.deepEqual(rig({ audio: playing, loadedEpisode: ep, next: "B" }), [["A", 600, 3500]]);
  assert.deepEqual(rig({ audio: playing, loadedEpisode: null, next: "B" }), [], "a song has no place");
  assert.deepEqual(rig({ audio: playing, loadedEpisode: ep, next: "A" }), [], "a reload is not a leave");
  const theirs = { ...ep, owner: "u2" };
  assert.deepEqual(rig({ audio: playing, loadedEpisode: theirs, next: "B" }), [], "never on another account");
});

test("a slice counts from its offset, and its own length is not the episode's", () => {
  const slice = { currentTime: 10, duration: 1600 };
  assert.deepEqual(rig({ audio: slice, audioOffset: 2000, loadedEpisode: ep, next: "B" }), [["A", 2010, 3600]]);
});

test("an element emptied by an error, or chasing a seek, says the last known place", () => {
  const dead = { currentTime: 0, duration: NaN };
  assert.deepEqual(rig({ audio: dead, lastKnownTime: 900, loadedEpisode: ep, next: "B" }), [["A", 900, 3600]]);
  const old = { currentTime: 50, duration: Infinity };
  assert.deepEqual(rig({ audio: old, lastKnownTime: 900, chasing: true, loadedEpisode: ep, next: "B" }), [["A", 900, 3600]]);
});

test("an episode that ended, or that the app went past by itself, was already said heard", () => {
  // Listed 1 h, 60 s of file: its end is « Terminé », never « resume at 1:00 ».
  const over = { currentTime: 60, duration: 60, ended: true };
  assert.deepEqual(rig({ audio: over, loadedEpisode: ep, next: "B" }), []);
  assert.deepEqual(rig({ audio: { currentTime: 30, duration: 200 }, loadedEpisode: ep, next: "B", advanced: true }), []);
});

test("it is read before the change of title touches the element's id and offset", () => {
  const load = body("loadTrackInner");
  const at = load.indexOf("leaveLoadedEpisode(");
  assert.ok(at > 0 && at < load.indexOf("curId = trackKey(track)") && at < load.indexOf("audioOffset = 0"));
  assert.ok(body("flushListen").includes("sendLeftEpisodes()"), "sent with the listen, behind the audio");
});
