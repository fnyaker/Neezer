// A YouTube title sent by a remote control (the owner's report: « j'ai donné le
// lien de télécommande à un ami… le son YouTube ne voulait pas se charger »).
//
//   - the hit crosses the wire as a YouTube title: `source`, `youtube_id` and
//     `bitrate` were dropped by slimTrack, so the owner's player got an
//     anonymous row (no « YT » chip, no real bitrate, a catalogue prefetch);
//   - when the owner's player gives up on a title, the person driving it is
//     TOLD (host.js publishes the fault; the controller's half is in
//     remote-youtube-controller.test.mjs) — before, the tap seemed to do
//     nothing on the phone that made it.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
const storage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.localStorage = storage;
globalThis.sessionStorage = storage;
globalThis.window = { addEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible", hidden: false };
globalThis.location = globalThis.window.location;

const posted = [];
const json = (data, status = 200) => ({ ok: status < 400, status, json: async () => data });
globalThis.fetch = async (url, init = {}) => {
  const path = String(url);
  if (/\/api\/remote\/host\/[^/]+\/poll/.test(path))
    return json({ active: true, chan: "c1", has_state: posted.length > 0, cmds: [], seq: 0, controllers: [{ name: "ami" }] });
  if (init.method === "POST" && /\/api\/remote\/host\//.test(path)) {
    posted.push(JSON.parse(init.body));
    return json({ active: true });
  }
  return json({}, 404);
};

const { get } = await import("svelte/store");
const S = await import("../src/lib/stores.js");
const C = await import("../src/lib/remote/commands.js");
const host = await import("../src/lib/remote/host.js");

// A YouTube search hit exactly as /api/youtube/search shapes it (webui/youtube.py#hit_track).
const TID = "6971766f-1b56-5cac-aec9-0b0a3adf6618";
const hit = {
  deezer_id: TID,
  local: true,
  source: "youtube",
  youtube_id: "fa5IWHDbftI",
  bitrate: 0,
  title: "One More Time",
  duration: 321,
  explicit: false,
  unavailable: false,
  gain: null,
  artist: { deezer_id: "", name: "Daft Punk" },
  artists: [{ deezer_id: "", name: "Daft Punk", role: "Main" }],
  display_artist: "Daft Punk",
  album: { deezer_id: "", title: "Discovery", cover: "/api/cover/" + TID },
};

test("a YouTube hit crosses the wire as a YouTube title", () => {
  const cmd = C.commandFor("playTrack", [hit, null], { queue: [], index: -1 });
  assert.equal(cmd.op, "play_queue");
  // As JSON, the way the server hands it to the controlled player.
  const wire = JSON.parse(JSON.stringify(cmd));
  const t = wire.args.tracks[0];
  assert.equal(t.id, TID);
  assert.equal(t.source, "youtube", "the owner's player must know it is YouTube");
  assert.equal(t.youtube_id, "fa5IWHDbftI");
  assert.equal(t.bitrate, 0);
  assert.equal(t.local, true);
  // …and the controlled player's store holds it as such.
  const seen = [];
  const env = {
    player: { playQueue: (tracks, start) => seen.push({ tracks, start }) },
    seekTo: { set() {} },
    state: () => ({ queue: [], index: -1, duration: 0 }),
    settings: new Map(),
    read: () => null,
  };
  assert.equal(C.runCommand(wire, env), "play_queue 1@0");
  assert.equal(seen[0].tracks[0].source, "youtube");
});

test("a catalogue title carries no YouTube field", () => {
  const t = C.slimTrack({ id: "u1", deezer_id: "3135556", title: "Get Lucky", duration: 248 });
  assert.equal(t.source, undefined);
  assert.equal(t.youtube_id, undefined);
});

const until = async (ok) => {
  for (let i = 0; i < 1000 && !ok(); i++) await new Promise((r) => setTimeout(r, 2));
  return ok();
};

test("the title the player gave up on is published, while it is news", async () => {
  S.player.set({ ...get(S.player), queue: [hit], index: 0, playing: true, currentTime: 0, duration: 321 });
  host.startRemoteHost();
  assert.ok(await until(() => posted.length >= 1), "the first publish never left");
  assert.equal(posted.at(-1).state.fault, null, "nothing failed yet");
  assert.equal(posted.at(-1).state.track.source, "youtube");
  const before = posted.length;
  S.notePlaybackFault("YouTube est injoignable depuis le serveur : titre passé");
  assert.ok(await until(() => posted.length > before), "a fault was not published");
  assert.deepEqual(posted.at(-1).state.fault, {
    n: 1,
    text: "YouTube est injoignable depuis le serveur : titre passé",
  });
});

test.after(() => host.stopRemoteHost());
