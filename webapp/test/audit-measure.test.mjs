// Audit weblib02-18: the genre studio's measurer (lib/genre/measure.js) had no
// memory. A track with too little groove to summarise (the analyser answers
// "nothing"), or longer than 15 minutes, sends nothing to the server, so the
// server lists it as missing for ever — and every pass downloaded and decoded
// it again: ~4 MB and a full decode per track per pass, an hour-long mix its
// whole Opus file, to learn what the last pass already knew. The verdict is now
// kept on the device, and a duration the caller knows is checked before any
// byte is asked for.
import test, { mock } from "node:test";
import assert from "node:assert/strict";

const rows = new Map();
globalThis.localStorage = {
  getItem: (k) => (rows.has(k) ? rows.get(k) : null),
  setItem: (k, v) => rows.set(k, String(v)),
  removeItem: (k) => rows.delete(k),
};
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/", hash: "" } };

// What the server holds: id -> { seconds, summary (what the analyser will say), status }.
const library = new Map();
const streams = []; // every audio download
const posted = []; // every summary sent
globalThis.fetch = async (url, init = {}) => {
  url = String(url);
  const m = /\/stream\/([^/?]+)/.exec(url);
  if (m) {
    const id = decodeURIComponent(m[1]);
    const t = library.get(id);
    streams.push(id);
    if (t.status) return new Response("", { status: t.status });
    // The "file": its id, so the fake decoder knows what it is decoding.
    return new Response(new TextEncoder().encode(id));
  }
  if (/\/analysis\/.+\/live/.test(url)) {
    posted.push(url);
    return new Response("{}", { headers: { "Content-Type": "application/json" } });
  }
  return new Response("{}", { status: 404 });
};
globalThis.OfflineAudioContext = class {
  async decodeAudioData(buf) {
    const id = new TextDecoder().decode(buf);
    const t = library.get(id);
    return {
      duration: t.seconds,
      length: 8,
      sampleRate: 48000,
      numberOfChannels: 1,
      getChannelData: () => new Float32Array(8),
      id,
    };
  }
};
let nextSummary = null;
globalThis.Worker = class {
  postMessage(msg) {
    setTimeout(() => this.onmessage({ data: { type: "done", id: msg.id, summary: nextSummary } }), 0);
  }
  terminate() {}
};

const M = await import("../src/lib/genre/measure.js");
const { measureTrack, measureVerdict, forgetMeasureVerdicts } = M;

test("18: a track the analyser has nothing to say about is downloaded once, not at every pass", async () => {
  library.set("flat", { seconds: 200 });
  nextSummary = null;
  streams.length = 0;
  assert.equal(await measureTrack("flat", 120, null), null);
  assert.equal(streams.length, 1, "the first pass has to listen to it");
  for (let pass = 2; pass <= 5; pass++) assert.equal(await measureTrack("flat", 120, null), null, "same answer");
  console.log(`# 5 passes over a track with nothing to summarise: ${streams.length} download(s)`);
  assert.equal(streams.length, 1, "the four passes after it ask for nothing");
  assert.equal(measureVerdict("flat"), "nothing");
});

test("18: a track too long to be one genre is refused once, then without a byte", async () => {
  library.set("mix", { seconds: 3600 });
  streams.length = 0;
  await assert.rejects(measureTrack("mix", 0, null), /too long to be one genre/);
  assert.equal(streams.length, 1);
  await assert.rejects(measureTrack("mix", 0, null), /too long to be one genre/);
  await assert.rejects(measureTrack("mix", 0, null), /too long to be one genre/);
  assert.equal(streams.length, 1, "the hour of audio is not downloaded again");
  assert.equal(measureVerdict("mix"), "long");
});

test("18: a duration the caller knows is checked before anything is downloaded", async () => {
  library.set("set", { seconds: 5400 });
  streams.length = 0;
  await assert.rejects(measureTrack("set", 0, null, { duration: 5400 }), /too long to be one genre/);
  assert.equal(streams.length, 0, "not even the first time");
  // A duration under the limit, or an unknown one, changes nothing.
  library.set("ok", { seconds: 200 });
  nextSummary = { kicks: 1 };
  assert.deepEqual(await measureTrack("ok", 120, null, { duration: 200 }), { kicks: 1 });
  assert.deepEqual(await measureTrack("ok", 120, null, { duration: null }), { kicks: 1 });
  assert.equal(streams.length, 2);
});

test("18: a measure that worked is sent, and is not remembered as a verdict", async () => {
  library.set("good", { seconds: 200 });
  nextSummary = { kicks: 3 };
  posted.length = 0;
  streams.length = 0;
  assert.deepEqual(await measureTrack("good", 120, null), { kicks: 3 });
  assert.equal(posted.length, 1);
  assert.equal(measureVerdict("good"), null);
});

test("18: a failure to reach the server is never a verdict", async () => {
  library.set("down", { seconds: 200, status: 500 });
  streams.length = 0;
  await assert.rejects(measureTrack("down", 120, null), /HTTP 500/);
  await assert.rejects(measureTrack("down", 120, null), /HTTP 500/);
  assert.equal(streams.length, 2, "asked again: nothing was learnt about the track");
  assert.equal(measureVerdict("down"), null);
});

test("18: the verdicts survive a reload, are bounded, and are tested again after 30 days", async () => {
  // What a reload reads is what is in localStorage.
  const saved = JSON.parse(rows.get(M.VERDICTS_KEY));
  assert.ok(saved.some((r) => r[0] === "flat") && saved.some((r) => r[0] === "mix"));

  mock.timers.enable({ apis: ["Date"], now: Date.now() });
  try {
    library.set("flat", { seconds: 200 });
    nextSummary = null;
    streams.length = 0;
    mock.timers.tick(29 * 24 * 3600 * 1000);
    await measureTrack("flat", 120, null);
    assert.equal(streams.length, 0, "29 days later it is still known");
    mock.timers.tick(2 * 24 * 3600 * 1000);
    await measureTrack("flat", 120, null);
    assert.equal(streams.length, 1, "after 30 days it is listened to again (a new analyser may hear more)");
  } finally {
    mock.timers.reset();
  }

  nextSummary = null;
  for (let i = 0; i < M.VERDICTS_MAX + 50; i++) {
    library.set("t" + i, { seconds: 200 });
    await measureTrack("t" + i, 120, null);
  }
  const kept = JSON.parse(rows.get(M.VERDICTS_KEY));
  assert.equal(kept.length, M.VERDICTS_MAX, "bounded");
  assert.equal(measureVerdict("t0"), null, "the oldest ones went first");
  assert.equal(measureVerdict("t" + (M.VERDICTS_MAX + 49)), "nothing");
  console.log(`# ${kept.length} verdicts kept: ${rows.get(M.VERDICTS_KEY).length} bytes of localStorage`);

  forgetMeasureVerdicts();
  assert.equal(measureVerdict("mix"), null);
  assert.equal(rows.has(M.VERDICTS_KEY), false);
});
