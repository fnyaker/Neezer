// Audit (slice webcomp04): the player's bookkeeping around a change of track,
// a seek on a `?start=` slice, a recovery, a quality switch — and two gestures.
//
// These rules live inside Svelte components, where no node test could reach
// them. So each test takes the REAL function out of the component's source
// (by name, braces matched) and runs it against stand-ins for what surrounds
// it: what is asserted is the shipped code's behaviour, not a model of it.
// Every case here was written against the code before the fix and failed.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { seekPlan, seekableAt, bufferedAt, trackTimeOf, elementTimeOf } from "../src/lib/audio/seekplan.js";

const read = (name) => readFileSync(new URL(`../src/components/${name}`, import.meta.url), "utf8");
const PLAYER = read("Player.svelte");

/** The source of `function name(…) {…}` in `src` ("" when it is not there). */
function fn(src, name) {
  const m = new RegExp(`\\n  (async )?function ${name}\\(`).exec(src);
  if (!m) return "";
  const start = m.index + 1;
  let i = src.indexOf("(", start);
  let depth = 0;
  for (; i < src.length; i++) {
    if (src[i] === "(") depth++;
    else if (src[i] === ")" && --depth === 0) break;
  }
  i = src.indexOf("{", i);
  depth = 0;
  for (; i < src.length; i++) {
    if (src[i] === "{") depth++;
    else if (src[i] === "}" && --depth === 0) return src.slice(start, i + 1);
  }
  return "";
}

/** Run `names` (functions of `src`) in a scope that declares `scope` first. */
function sandbox(src, names, scope, expose) {
  const body = `${scope}\n${names.map((n) => fn(src, n)).join("\n")}\nreturn ${expose};`;
  return new Function("env", body);
}

function ranges(list) {
  return { length: list.length, start: (i) => list[i][0], end: (i) => list[i][1] };
}
function fakeEl(extra = {}) {
  const handlers = {};
  return {
    currentTime: 0,
    duration: NaN,
    readyState: 4,
    paused: false,
    volume: 1,
    muted: false,
    src: "",
    plays: 0,
    loads: 0,
    buffered: ranges([]),
    seekable: ranges([]),
    addEventListener(t, h) {
      (handlers[t] ||= new Set()).add(h);
    },
    removeEventListener(t, h) {
      handlers[t]?.delete(h);
    },
    fire(t) {
      for (const h of [...(handlers[t] || [])]) h({ target: this });
    },
    listeners: (t) => (handlers[t] ? handlers[t].size : 0),
    play() {
      this.plays++;
      this.paused = false;
      return Promise.resolve();
    },
    pause() {
      this.paused = true;
    },
    load() {
      this.loads++;
    },
    removeAttribute() {
      this.src = "";
    },
    ...extra,
  };
}

// -- WEBCOMP04-01 / 02: podcast progress ---------------------------------------

function podcastRig() {
  const saves = [];
  const run = sandbox(
    PLAYER,
    ["savePodcastProgress", "notePodcastPause"],
    `let { audio, curId, loadingTrack, cur } = env;
     let lastPodSave = 0, podWasPlaying = false, audioOffset = 0;
     const current = {}; const get = () => cur;
     const trackKey = (t) => (t ? String(t.deezer_id) : null);
     const trackTime = () => audio.currentTime;
     const saveEpisodeProgress = (...a) => env.saves.push(a);`,
    `{ save: savePodcastProgress,
       pause: typeof notePodcastPause === "function" ? notePodcastPause : null,
       set(k, v) { if (k === "cur") cur = v; if (k === "curId") curId = v; if (k === "loadingTrack") loadingTrack = v; } }`
  );
  return { saves, make: (env) => run({ ...env, saves }) };
}

test("01: a paused change of episode never writes the old element's position onto the next one", () => {
  const { saves, make } = podcastRig();
  // Episode A just ended on the element (60 s of 60); the sleep timer's « fin du
  // titre » made B current, paused, in ONE store update: the element is still A's.
  const a = { deezer_id: "A", podcast: true, duration: 60 };
  const b = { deezer_id: "B", podcast: true, duration: 1800 };
  const rig = make({ audio: { currentTime: 60, duration: 60 }, curId: "A", loadingTrack: false, cur: b });
  rig.save(true);
  assert.deepEqual(saves, [], "B's progress is not A's end (it was saved as B at 60/60: « Terminé »)");

  // While B loads (the element may still carry A, or nothing): still nothing.
  rig.set("curId", "B");
  rig.set("loadingTrack", true);
  rig.save(true);
  assert.deepEqual(saves, []);

  // Once the element carries B, a save is B's own.
  rig.set("loadingTrack", false);
  rig.save(true);
  assert.equal(saves.length, 1);
  assert.equal(saves[0][0], "B");
  rig.set("cur", a); // (unused: keeps the linter quiet about `a`)
});

test("02: paused on an episode, store changes are not saves — one forced save per pause", () => {
  const { saves, make } = podcastRig();
  const b = { deezer_id: "B", podcast: true, duration: 1800 };
  const rig = make({ audio: { currentTime: 300, duration: 1800 }, curId: "B", loadingTrack: false, cur: b });
  assert.ok(rig.pause, "the pause is followed as a transition (notePodcastPause)");
  rig.pause(true); // playing
  rig.pause(false); // the pause itself
  // A volume drag while paused: the statement re-runs on every `$player` change.
  for (let i = 0; i < 40; i++) rig.pause(false);
  assert.equal(saves.length, 1, "1 forced POST for the pause, not 41");
  rig.pause(true);
  rig.pause(false);
  assert.equal(saves.length, 2, "the next pause saves again");
});

// -- WEBCOMP04-03: listen reports ---------------------------------------------

test("03: a title skipped before the ladder's last rung is reported, and not charged to the one before", () => {
  const reports = [];
  let now = 1_000_000;
  const run = sandbox(
    PLAYER,
    ["trackListenState", "closeListen", "flushListen"],
    `let listenId = null, listenAccum = 0, listenMark = 0, pendingListens = [];
     const player = {}; const state = { playing: true, context: null, shuffle: false };
     const get = () => state;
     const Date = { now: () => env.now() };
     const noteSession = () => {}; const flowHeard = () => {}; const sendLeftEpisodes = () => {};
     const api = { reportListen: (p) => env.reports.push(p) };`,
    `{ flush: flushListen, close: typeof closeListen === "function" ? closeListen : null }`
  );
  const rig = run({ reports, now: () => now });
  // What Player.svelte does: the count is closed when the track changes
  // (loadTrackInner / adoptIncoming), the request leaves at the EXTRA rung.
  const change = (id) => rig.close && rig.close(id);
  const rung = (id) => rig.flush(id);

  change("A");
  rung("A"); // A's rung fires: nothing to report yet
  now += 200_000; // A is heard 200 s
  change("B"); // « Suivant »
  now += 3_000; // B is heard 3 s — its rung (15 s behind the audio) never fires:
  change("C"); // « Suivant » again; the ladder dropped B's rungs
  now += 20_000;
  rung("C"); // C's rung

  assert.deepEqual(
    reports.map((r) => [r.id, r.listened, r.next_id]),
    [["A", 200, "B"], ["B", 3, "C"]],
    "before: one report, A for 223 s with next_id C — B's skip never reached the server"
  );
  // The end of playback reports the last title, once.
  now += 30_000;
  rig.flush(null);
  rig.flush(null);
  assert.deepEqual(reports.slice(2).map((r) => [r.id, r.listened, r.next_id]), [["C", 50, null]]);
});

// -- WEBCOMP04-04: seeking on a `?start=` slice ---------------------------------

function seekRig(el, { offset }) {
  const calls = { safeSeek: [], chase: [], progress: [], streamReady: 0 };
  const run = sandbox(
    PLAYER,
    ["trackTime", "elementTime", "performSeek", "startSeekChase", "reloadForChase", "cancelSeekChase"],
    `let audio = env.el, audioOffset = env.offset, curId = "A", curIsHead = false, curIsBlob = false;
     let chase = null, chasing = false, trimmedId = null, lastKnownTime = 0, seekWatch = null;
     const { seekPlan, seekableAt, trackTimeOf, elementTimeOf, calls } = env;
     const HEAD_SECONDS = 6, SEEK_WAIT_MS = 1000;
     const state = { duration: 600, playing: true };
     const player = { setProgress: (t, d) => calls.progress.push(t) };
     const current = {}; const online = {};
     const get = (s) => (s === player ? state : s === current ? { deezer_id: "A" } : true);
     const $current = { deezer_id: "A" };
     const cancelCrossfade = () => {}, cancelHeadHandover = () => {}, cancelPendingSeek = () => {};
     const cancelSeekWatch = () => {}, setBlobUrl = () => {}, isNativeEl = () => false;
     const startPlayback = () => audio.play();
     const sourceUrl = (t, at) => "/api/stream/A" + (at > 0.05 ? "?start=" + at : "");
     const safeSeek = (t) => { calls.safeSeek.push(t); audio.currentTime = elementTime(t); };
     const watchSeek = () => {}, seekOnceLoaded = () => {}, pollReady = () => {};
     const setTimeout = () => 0, clearTimeout = () => {};`,
    `{ performSeek, reloadForChase, chase: () => chase, offset: () => audioOffset, chasing: () => chasing }`
  );
  return { calls, ...run({ el, offset, calls, seekPlan, seekableAt, trackTimeOf, elementTimeOf }) };
}

test("04a: a seek BEHIND the start of a slice asks for a new source instead of landing on the slice's start", () => {
  // A stream opened at 4:00 (`?start=240`), one minute heard: the element holds
  // [0, 70] of ITS time. The person drags back to 0:30.
  const el = fakeEl({ currentTime: 60, buffered: ranges([[0, 70]]), seekable: ranges([]) });
  const rig = seekRig(el, { offset: 240 });
  rig.performSeek(30);
  assert.deepEqual(rig.calls.safeSeek, [], "no direct seek: 30 is not inside this element (it landed at 4:00)");
  assert.equal(el.currentTime, 60, "the sound goes on where it is meanwhile");
  assert.ok(rig.chase(), "a chase is on");
  assert.equal(rig.chase().hold, true, "…held until the new source is in");
  assert.equal(rig.chase().t, 30);
});

test("04a: a seek AHEAD on a slice is planned in the element's own time", () => {
  const el = fakeEl({ currentTime: 10, buffered: ranges([[0, 70]]), seekable: ranges([]), duration: Infinity });
  const rig = seekRig(el, { offset: 240 });
  rig.performSeek(280); // 40 s into the slice: buffered
  assert.deepEqual(rig.calls.safeSeek, [280]);
  assert.equal(el.currentTime, 40);
});

test("04b: a chase started on a slice lands at the target once the whole file replaces it", () => {
  // Slice at 4:00, target 5:00 past what is buffered: chase. The file finished
  // meanwhile: /ready says « ready », the bare URL is loaded (offset 0).
  const el = fakeEl({ currentTime: 10, buffered: ranges([[0, 20]]), seekable: ranges([]), duration: Infinity, readyState: 4 });
  const rig = seekRig(el, { offset: 240 });
  rig.performSeek(300);
  const mine = rig.chase();
  assert.ok(mine, "the target is not reachable in the slice: a chase");
  rig.reloadForChase(mine, 0);
  assert.equal(rig.offset(), 0);
  el.seekable = ranges([[0, 600]]);
  el.fire("canplay");
  assert.equal(el.currentTime, 300, "5:00 of the track (it landed at 1:00: the old offset too early)");
  assert.equal(rig.chase(), null);
});

test("04c: a held chase answered « ready » lands and PLAYS instead of staying paused until the 90 s cap", () => {
  const el = fakeEl({ currentTime: 10, buffered: ranges([[0, 20]]), seekable: ranges([]), duration: Infinity });
  const rig = seekRig(el, { offset: 240 });
  rig.performSeek(30);
  const mine = rig.chase();
  assert.equal(mine.hold, true);
  // While the OLD slice is still the source, nothing may land (that is the hold).
  el.seekable = ranges([[0, 600]]);
  el.fire("timeupdate");
  assert.equal(el.currentTime, 10);
  rig.reloadForChase(mine, 0); // pauses, loads the whole file
  assert.equal(el.paused, true);
  el.fire("canplay");
  assert.equal(el.currentTime, 30);
  assert.equal(el.paused, false, "it plays again");
  assert.equal(rig.chasing(), false);
});

test("04c: a chase back to the very start plays the file from 0", () => {
  const el = fakeEl({ currentTime: 10, buffered: ranges([[0, 20]]), seekable: ranges([]), duration: Infinity });
  const rig = seekRig(el, { offset: 240 });
  rig.performSeek(0);
  const mine = rig.chase();
  rig.reloadForChase(mine, mine.t); // the server's « offset » answer, at 0
  assert.equal(rig.chase(), null, "the chase is over");
  assert.equal(el.paused, false, "and the title plays (it stayed paused: nothing was left to land it)");
  assert.equal(rig.offset(), 0);
});

// -- WEBCOMP04-07: the recovery budget on a slice --------------------------------

test("07: on a slice, the reload's own first timeupdate does not refill the recovery budget", () => {
  const el = fakeEl({ currentTime: 10 });
  const line = /\n\s*(if \(recoverAttempts && trackTime\(\) > [^\n]+\) recoverAttempts = 0;)/.exec(PLAYER);
  assert.ok(line, "onTime's budget reset is where it was");
  const run = new Function(
    "env",
    `let audio = env.el, audioOffset = 240, curId = "A", curIsBlob = false, curBlobUrl = null;
     let switching = false, recovering = false, loadingTrack = false, netWaiting = false;
     let recoverAttempts = 0, recoverFloor = 0, recoverDeadline = null, recoverCleanup = null;
     let lastPos = 249, lastKnownTime = 0, lastAdvance = 0;
     const RECOVER_MAX = 4, RECOVER_DEADLINE_MS = 15000;
     const navigator = { onLine: true };
     const current = {}, online = {}, player = {};
     const get = (s) => (s === current ? { deezer_id: "A" } : s === player ? { playing: true, currentTime: 0 } : true);
     const { trackTimeOf, seekableAt } = env;
     const probeCurrent = () => {}, failCurrentTrack = () => { env.failed = true; }, cancelSeekWatch = () => {};
     const setPlaybackStatus = () => {};
     const sourceUrl = (t, at) => "/api/stream/A?start=" + at;
     const setTimeout = () => 0, clearTimeout = () => {};
     ${fn(PLAYER, "trackTime")}
     ${fn(PLAYER, "recoverPlayback")}
     return {
       recover() { recovering = false; recoverPlayback(); },
       onTime() { ${line[1]} },
       attempts: () => recoverAttempts, offset: () => audioOffset,
     };`
  );
  const env = { el, trackTimeOf, seekableAt, failed: false };
  const rig = run(env);
  // The slice (opened at 240) wedges at 250 of the track. Attempt 1 reopens it AT 250…
  rig.recover();
  assert.equal(rig.attempts(), 1);
  assert.equal(rig.offset(), 250);
  // …and the new source's first timeupdate arrives at element time 0 = track
  // time 250 > lastPos (249, the watchdog's last sample): that is not progress.
  el.currentTime = 0;
  rig.onTime();
  assert.equal(rig.attempts(), 1, "the budget is kept (it went back to 0: attempt « 1 of 4 » for ever, a reload every 0.8 s)");
  // Four failed attempts are then the end of it.
  for (let i = 0; i < 3; i++) {
    rig.recover();
    el.currentTime = 0;
    rig.onTime();
  }
  assert.equal(rig.attempts(), 4);
  rig.recover();
  assert.equal(env.failed, true, "the fifth call gives the title up");
});

test("07: real progress after a recovery on a slice still refills the budget", () => {
  const el = fakeEl({ currentTime: 10 });
  const line = /\n\s*(if \(recoverAttempts && trackTime\(\) > [^\n]+\) recoverAttempts = 0;)/.exec(PLAYER);
  const run = new Function(
    "env",
    `let audio = env.el, audioOffset = 240, recoverAttempts = 1, recoverFloor = 250.25, lastPos = 249;
     const { trackTimeOf } = env;
     ${fn(PLAYER, "trackTime")}
     return { onTime() { ${line[1]} }, attempts: () => recoverAttempts, at(o) { audioOffset = o; } };`
  );
  const rig = run({ el, trackTimeOf });
  rig.at(250);
  el.currentTime = 1; // one second of sound after the reload
  rig.onTime();
  assert.equal(rig.attempts(), 0);
});

// -- WEBCOMP04-08 / 10: the quality switch ---------------------------------------

function switchRig({ offset = 0 } = {}) {
  const old = fakeEl({ currentTime: 20 });
  const incoming = fakeEl({ paused: true });
  const needs = [];
  const run = sandbox(
    PLAYER,
    ["trackTime", "cancelSwitch", "switchQuality"],
    `let audio = env.old, els = [env.old, env.incoming], audioOffset = env.offset;
     let switching = false, switchCleanup = null, renewCleanup = null, curQ = "OPUS_320", chase = null;
     const { trackTimeOf, bufferedAt } = env;
     const current = {}, online = {}, player = {};
     const cur = { deezer_id: "A" };
     const get = (s) => (s === current ? cur : s === player ? { playing: true } : true);
     const trackKey = (t) => String(t.deezer_id), trackRef = trackKey;
     const api = { streamUrl: (id, q) => "/api/stream/" + id + "?q=" + q };
     const cancelSeekChase = () => {}, registerSource = () => {}, setElementGain = () => {}, gainFor = () => null;
     const resumeAudio = () => {};
     // A skip's retiring title (none here) and the level an element starts at.
     const forceRetired = () => {}, syncElementVolume = () => {};
     const toasts = { push: () => {} };
     const needLink = (el, on = true) => env.needs.push([el === env.incoming ? "incoming" : "other", on]);
     const setTimeout = () => 0, clearTimeout = () => {};`,
    `{ switchQuality, cancelSwitch, audio: () => audio, offset: () => audioOffset, time: () => trackTime(),
       switching: () => switching }`
  );
  return { old, incoming, needs, ...run({ old, incoming, offset, needs, trackTimeOf, bufferedAt }) };
}

test("08: the slice's offset holds until the swap — and survives a cancelled switch", () => {
  // A Flow title after its head: the playing source is `?start=5.7`.
  const rig = switchRig({ offset: 5.7 });
  rig.switchQuality("OPUS_64");
  assert.equal(rig.offset(), 5.7, "the OLD source is still the one heard");
  assert.ok(Math.abs(rig.time() - 25.7) < 1e-9, "the bar reads 25.7 s, not 20");
  rig.cancelSwitch(); // a pause during the preload
  assert.equal(rig.switching(), false);
  assert.equal(rig.offset(), 5.7, "kept: the slice goes on playing (it was 0 for the rest of the title)");
  assert.equal(rig.audio(), rig.old);
});

test("08: the swap aims at where the title IS, not where it was when the switch began", () => {
  const rig = switchRig({ offset: 5.7 });
  rig.switchQuality("OPUS_64");
  rig.incoming.fire("loadedmetadata");
  assert.ok(Math.abs(rig.incoming.currentTime - 25.7) < 1e-9, "track time, on the whole file");
  // The preload takes 3 s; the old element went on playing.
  rig.old.currentTime = 23;
  rig.incoming.buffered = ranges([[25.7, 60]]);
  rig.incoming.fire("canplay");
  assert.equal(rig.audio(), rig.incoming);
  assert.ok(Math.abs(rig.incoming.currentTime - 28.7) < 1e-9, "no 3 s heard twice");
  assert.equal(rig.offset(), 0, "the new source is the whole file");
});

test("10: the element a quality switch preloads holds the link until it is promoted or dropped", () => {
  const rig = switchRig();
  rig.switchQuality("OPUS_64");
  assert.deepEqual(rig.needs, [["incoming", true]], "paused, so netyield cannot see it wanting: the player says so");
  rig.incoming.buffered = ranges([[0, 60]]);
  rig.incoming.fire("canplay");
  assert.deepEqual(rig.needs.at(-1), ["incoming", false], "released at the swap");

  const other = switchRig();
  other.switchQuality("OPUS_64");
  other.cancelSwitch();
  assert.deepEqual(other.needs, [["incoming", true], ["incoming", false]], "…and when it is cancelled");
});

test("05 / 06 / 10 / 11: what a load does first, and what a skip's incoming element says", () => {
  const load = fn(PLAYER, "loadTrackInner");
  assert.ok(load, "loadTrackInner is where it was");
  // 05: a quality switch still preloading belongs to the title that leaves.
  const firstAwait = load.indexOf("await ");
  assert.ok(/\n\s*cancelSwitch\(\);/.test(load.slice(0, firstAwait)), "cancelSwitch() before the load's first await");
  // 06: a title that resumes past its head does not start on the head.
  assert.match(load, /resolveSource\(track, curQ, \{ head: resumeAt < HEAD_SECONDS - 0\.5 \}\)/);
  // 11: superseded is said by the token (A → B → A leaves the id equal).
  assert.ok(!/if \(curId !== trackKey\(track\)\) \{\s*if \(src\.blob\)/.test(load), "not by the id");
  assert.match(load, /if \(token !== loadToken\) \{\s*if \(src\.blob\)/);
  // 10: a skip's incoming element is declared to netyield while it is paused.
  const arm = fn(PLAYER, "armCrossfade");
  assert.match(arm, /if \(skip\) needLink\(incoming, true\);/);
  assert.match(fn(PLAYER, "cancelCrossfade"), /if \(x\.skip\) needLink\(x\.el, false\);/);
  assert.match(fn(PLAYER, "adoptIncoming"), /if \(x\.skip\) needLink\(el, false\);/);
  // 11: an emptied queue stops the head's hand-over and reports the last title.
  const down = fn(PLAYER, "teardownAudio");
  assert.match(down, /cancelHeadHandover\(\);/);
  assert.match(down, /flushListen\(null\);/);
  assert.match(down, /loadToken\+\+;/);
});

// -- WEBCOMP04-13: the queue's drag ----------------------------------------------

function dragRig({ items, idx, drag }) {
  const moves = [];
  const run = sandbox(
    read("QueueList.svelte"),
    ["onUp"],
    `let { items, idx, drag } = env; let cancelled = false;
     const stop = () => { drag = null; };
     const player = { move: (a, b) => env.moves.push([a, b]) };`,
    `{ onUp, set(k, v) { if (k === "idx") idx = v; if (k === "items") items = v; } }`
  );
  return { moves, ...run({ items, idx, drag, moves }) };
}

test("13: a row dropped after the queue moved under it moves nothing", () => {
  const q = ["a", "b", "c", "d", "e"].map((id) => ({ id }));
  // The « next up » row (index 1) is carried down to 3 while title 0 plays…
  const rig = dragRig({ items: q, idx: 0, drag: { from: 1, to: 3, item: q[1] } });
  // …and title 0 ends before the release: the dragged row is now the one PLAYING.
  rig.set("idx", 1);
  rig.onUp();
  assert.deepEqual(rig.moves, [], "it moved the playing title to 3 — c and d fell behind the playhead, unheard");

  // A remote edit removed a row above: the index names the neighbour now.
  const edited = dragRig({ items: q, idx: 0, drag: { from: 3, to: 4, item: q[3] } });
  edited.set("items", [q[0], q[2], q[3], q[4]]);
  edited.onUp();
  assert.deepEqual(edited.moves, []);
});

test("13: an ordinary drop still moves the row", () => {
  const q = ["a", "b", "c", "d", "e"].map((id) => ({ id }));
  const rig = dragRig({ items: q, idx: 0, drag: { from: 1, to: 3, item: q[1] } });
  rig.onUp();
  assert.deepEqual(rig.moves, [[1, 3]]);
});

// -- WEBCOMP04-14: the Récap's swipe ---------------------------------------------

test("14: touching the card while a won swipe settles finishes the turn instead of dropping it", () => {
  const src = read("RecapStory.svelte");
  const card = { style: { transform: "" }, clientWidth: 300, classList: { contains: () => true } };
  const run = sandbox(
    src,
    ["writeCard", "finishSettle", "settleCard", "onPointerDown"],
    `let cancelSettle = null, holding = false, dragX = 0, cardEl = env.card, swipe = null, reduce = false;
     let index = 0, settleAfter = null;
     const $ecoMode = false;
     const rootEl = { querySelector: () => env.card };
     const vt = { reset() {}, sample() {} };
     const eventTime = () => 0;
     const window = { addEventListener() {} };
     const onPointerMove = () => {};
     // lib/gesture.js#settle as it is: the animation runs on frames, and its
     // cancel only stops them — \`done\` is NOT called.
     const settle = (o) => { env.running = o; return () => { env.cancelled = true; }; };
     const go = (d) => { index += d; };`,
    `{ settleCard, onPointerDown, writeCard, index: () => index }`
  );
  const env = { card, running: null, cancelled: false };
  const rig = run(env);
  // The swipe to the left was won: the card settles out, and the turn is its `done`.
  rig.writeCard(-140);
  rig.settleCard(-300, -900, 0.82, () => {
    rig.writeCard(0);
    // (cardEl = null; go(1) in the component)
    env.turned = true;
  });
  env.running.apply(-220); // a frame of the settle
  assert.equal(card.style.transform, "translateX(-220px)");
  // A finger comes down 100 ms later.
  rig.onPointerDown({ pointerType: "touch", target: {}, clientX: 10, clientY: 10, pointerId: 1 });
  assert.equal(env.cancelled, true, "the animation stops");
  assert.equal(env.turned, true, "…and the turn it stood for happens (it was lost)");
  assert.equal(card.style.transform, "", "the card is not left shifted sideways");
});

// -- WEBCOMP04-12: the collaborators sheet ---------------------------------------

test("12: while one change travels, no other row offers a control that would be ignored", () => {
  const src = read("PlaylistMembersSheet.svelte");
  // setRole/removeMember return at once while `busy`: a control left enabled
  // then showed a role that was never sent.
  assert.match(fn(src, "setRole"), /if \(!managed \|\| busy \|\|/);
  assert.match(fn(src, "removeMember"), /if \(!managed \|\| busy\)/);
  const row = src.slice(src.indexOf("{#snippet personRow"), src.indexOf("{/snippet}"));
  const disabled = [...row.matchAll(/disabled=\{([^}]+)\}/g)].map((m) => m[1]);
  assert.equal(disabled.length, 2, "the role select and the remove button");
  for (const d of disabled) assert.equal(d, "!!busy || !$online");
  assert.ok(!/attendront le réseau/.test(src), "offline nothing is queued: the sheet does not say it is");
});

// -- WEBCOMP04-P1: what the app is told about a downloaded title ------------------

test("P1: a download the PAGE keeps is not read from IndexedDB just to name its stream URL", async () => {
  let reads = 0;
  const run = sandbox(
    PLAYER,
    ["hintUrl"],
    `const window = { location: { href: "http://h/app/" } };
     const trackKey = (t) => String(t.deezer_id), trackRef = trackKey;
     const isDownloaded = () => true;
     const nativeHas = (k) => env.native.has(k);
     const getObjectURL = async (k) => { env.reads(); return env.native.has(k) ? "/__nsoffline/" + k : "blob:x"; };
     const URL = Object.assign(function (u, b) { return new globalThis.URL(u, b); }, { revokeObjectURL() {} });
     const online = {}, quality = {};
     const get = (s) => (s === online ? true : "OPUS_128");
     const api = { streamUrl: (id) => "/api/stream/" + id };`,
    `{ hintUrl }`
  );
  const rig = run({ native: new Set(["n1"]), reads: () => reads++ });
  // 200 titles downloaded by the page (blobs the app cannot read):
  for (let i = 0; i < 200; i++) {
    assert.equal(await rig.hintUrl({ deezer_id: "p" + i }), "http://h/api/stream/p" + i);
  }
  assert.equal(reads, 0, "0 record read (it was 200 × two IndexedDB reads and an object URL made to be revoked)");
  // A file the app keeps is still named by the app's own URL.
  assert.equal(await rig.hintUrl({ deezer_id: "n1" }), "http://h/__nsoffline/n1");
  assert.equal(reads, 1);
});
