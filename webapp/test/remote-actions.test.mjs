// « Appareils »: while this page drives another device of the same account,
// ONE action is ONE request, to the one place it concerns.
//
//   the PLAYER   what touches playback, the queue, or the sound and the
//                animations of that player: one command, nothing to the server
//   the SERVER   everything else (hearts, playlists, downloads, tags, follows,
//                the account): its own request, nothing relayed to the player
//
// The two tables below ARE that rule. A new verb of the player store, a new
// mirrored setting or a new writing call of lib/api.js that is in neither fails
// here until somebody has decided which it is.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.sessionStorage = globalThis.localStorage;
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible", hidden: false };
globalThis.location = globalThis.window.location;

const tracks = [1, 2, 3, 4, 5].map((n) => ({ id: `t${n}`, title: `T${n}`, duration: 200 }));
const seen = [];
globalThis.fetch = async (url, init = {}) => {
  const path = String(url).split("?")[0].replace("http://x", "");
  const method = (init.method || "GET").toUpperCase();
  const reply = (data) => ({ ok: true, status: 200, headers: new Headers({ "content-type": "application/json" }), json: async () => data, text: async () => JSON.stringify(data) });
  if (path === "/api/remote/state")
    return reply({
      now: Date.now(), online: true, ack: 1e9, qv: "q", sv: "s", settings,
      state: { qv: "q", index: 1, playing: true, p: 1, t: Date.now(), duration: 200, volume: 1, repeat: "off" },
    });
  if (path === "/api/remote/queue") return reply({ queue: tracks, qv: "q" });
  seen.push({ method, path, body: typeof init.body === "string" ? init.body : null });
  return reply({ seq: seen.length, playlists: [], tracks: [], ids: [] });
};

const { get } = await import("svelte/store");
const { player, seekTo } = await import("../src/lib/stores.js");
const { MIRRORED, snapshotSettings, mirroredMap } = await import("../src/lib/remote/settings.js");
const settings = snapshotSettings();
const { REBOUND } = await import("../src/lib/remote/controller.js");
const { drive, driving, comeBack } = await import("../src/lib/remote/driving.js");
const { api } = await import("../src/lib/api.js");

const cmds = () => seen.filter((r) => r.path === "/api/remote/cmd");
const settle = (ms = 5) => new Promise((r) => setTimeout(r, ms));

// -- the player ---------------------------------------------------------------------
const t = tracks[2];
const PLAYER = {
  playQueue: [tracks, 0], playTrack: [t], shufflePlay: [tracks], addToQueue: [[t]], extend: [[{ ...t, id: "n1" }]],
  autoExtend: [[{ ...t, id: "n2" }]], playNext: [[t]], removeAt: [3], move: [4, 3], clearUpcoming: [], next: [],
  skipNext: [], prev: [], jump: [2], toggle: [], play: [], pause: [], setVolume: [0.4], toggleMute: [],
  toggleShuffle: [], cycleRepeat: [],
};
// No action of a person: the store itself, and what only the engine calls (it is
// not mounted while another device is driven).
const NOBODY = new Set([
  "isLent", // a question
  "subscribe", "set", "update", "queueId", "lend", "takeBack", "starting", "resetForAccount", "setContext",
  "replaceUpcoming", "advancePaused", "follow", "halt", "setProgress", "flushSession",
]);

// -- the server -----------------------------------------------------------------------
// By what they concern, so that a new one finds its line.
const SERVER = `
  hearts:     favorite favoriteEntity dislike dislikeArtist
  playlists:  createPlaylist editPlaylist deletePlaylist addToPlaylist removeFromPlaylist removePlaylistIndexes
              reorderPlaylist shufflePlaylist playlistResume createPlaylistFolder renamePlaylistFolder deletePlaylistFolder reorderPlaylistFolders
              reorderPlaylistContainer invitePlaylistMember setPlaylistMemberRole removePlaylistMember leavePlaylist
              importPlaylist importSave exportToService
  shares:     createPlaylistShare revokePlaylistShare createTrackShare revokeTrackShare revokeTrackShareById
  library:    download upload sync replaceTrack deleteTrack deleteTracks releasesSeen saveReleasesSettings releasesCheck
  podcasts:   subscribePodcast unsubscribePodcast setPodcastAutoArchive savePodcastProgress addMarker deleteMarker
              saveTranscribeSettings setShowTranscribe startEpisodeTranscript stopEpisodeTranscript deleteEpisodeTranscript
  choices:    flowPick setFlowEnergy setDiscoverLevel radioNext genreRadioNext explorer trackGains trackAnalyses reportListen
  tags:       genreLabel genreTagCreate genreTagEdit genreTagDelete genreDefaults genreBulkPreview genreBulk
              genreTreeCut genreTreeMove genreTreeEdge genreTreeUndo genreTreeReset genreEmbeddings genreEmbed genreModelPut
              genreModelDelete genreSharePreview genreShareImport genreRelabelStart genreReferenceImport
              genreExtractorUpload genreExtractorDelete genreExtractorTest
  account:    login logout linkDeezer linkSource unlinkAccount setAccountAuto setDefaultAccount importAccount setAccountItems
              setSources setSpotifyApp connectYoutube disconnectService onboardingLike onboardingUnlike
              onboardingArtistsDone onboardingFeedRetry onboardingAccountLink onboardingAccountImport
              onboardingAccountDone inviteInspect inviteRedeem soundPresetsPut
  admin:      setGrants createGroup updateGroup deleteGroup adminUserPatch adminUserDelete adminInviteCreate
              adminInviteRevoke adminInviteRenew setSettings archiveBackfill setArchiveRules runCleanup
              flushCache automatchSettings automatchRun automatchCancel analysisBackfill analysisEmbedding
              analysisMeasures analysisWhere analysisBackfillStop analysisSchedule analysisLive similarRebuild
              creditsBackfill
  sessions:   remoteCreate remoteRevoke remoteRevokeDevice remoteTakeBack remoteRename remoteClaim remoteLeave castCreate castSet castCut
              partyStart partyEnd partyPublish
`
  .split(/\s+/)
  .filter((w) => w && !w.endsWith(":"));

const LIST = { kind: "playlist", id: "p" };

test("taking control reads the other player and tells it nothing", async () => {
  player.shufflePlay([{ id: "mine", title: "Mine" }], LIST);
  player.pause();
  assert.equal(await drive({ device: "device-of-mine-1", name: "PC", kind: "web" }), true);
  for (let i = 0; i < 500 && get(player).queue.length !== tracks.length; i++) await settle(2);
  assert.equal(get(player).queue.length, tracks.length, "the other player's queue is on screen");
  assert.deepEqual(cmds(), []);
  assert.ok(get(driving));
});

test("every verb of the player store is classified", () => {
  const verbs = Object.keys(player).filter((k) => typeof player[k] === "function");
  assert.deepEqual(
    verbs.filter((v) => !(v in PLAYER) && !NOBODY.has(v)),
    [],
    "decide whether it concerns the player (PLAYER) or nobody (NOBODY)"
  );
  assert.deepEqual([...REBOUND].sort(), Object.keys(PLAYER).sort());
});

for (const [verb, args] of Object.entries(PLAYER))
  test(`${verb}: one command to the player, nothing to the server`, async () => {
    player.update((s) => ({ ...s, queue: tracks, index: 1 }));
    seen.length = 0;
    player[verb](...args);
    await settle(verb === "setVolume" ? 170 : 5); // a slider's burst is one command
    assert.deepEqual(seen.map((r) => `${r.method} ${r.path}`), ["POST /api/remote/cmd"]);
    const c = JSON.parse(seen[0].body);
    assert.equal(c.device, "device-of-mine-1");
    assert.match(c.from, /^[A-Za-z0-9_-]{8,40}$/);
  });

// The same playlist waits here, paused and shuffled: what its page's buttons do is
// decided on the player being driven, never from this one.
test("a playlist's buttons say the same thing whatever waits here", async () => {
  const pressed = async (press) => {
    seen.length = 0;
    press();
    await settle();
    return seen.map((r) => JSON.parse(r.body)).map((c) => [c.op, c.args.start, c.args.at, c.args.context]);
  };
  assert.deepEqual(await pressed(() => player.shufflePlay(tracks, LIST)), [["shuffle_play", undefined, undefined, LIST]]);
  assert.deepEqual(await pressed(() => player.playQueue(tracks, 0, LIST)), [["play_queue", 0, undefined, LIST]]);
  assert.deepEqual(await pressed(() => player.playQueue(tracks, 0, LIST, false, 0)), [["play_queue", 0, 0, LIST]]);
  assert.deepEqual(await pressed(() => player.playQueue(tracks, 3, LIST, false, 42)), [["play_queue", 3, 42, LIST]]);
});

test("a drag of the seek bar is one command", async () => {
  seen.length = 0;
  for (let i = 0; i < 20; i++) seekTo.set(10 + i);
  await settle(170);
  assert.deepEqual(seen.map((r) => JSON.parse(r.body).op), ["seek"]);
  assert.equal(JSON.parse(seen[0].body).args.t, 29);
});

test("each setting of the player's sound and animations is one command, and is not written here", async () => {
  const stores = mirroredMap();
  for (let i = 0; i < 500 && !cmds().length; i++) {
    // The settings of that player arrive with its first state.
    seen.length = 0;
    stores.get("fx.bass").set(3);
    await settle(3);
  }
  const before = JSON.stringify([...mem].filter(([k]) => MIRRORED.includes(k)));
  for (const [key, store] of stores) {
    const v = get(store);
    const other = typeof v === "boolean" ? !v : typeof v === "number" ? v + 1 : typeof v === "string" ? v + "x" : Array.isArray(v) ? [...v, 1] : { ...v, x: 1 };
    seen.length = 0;
    store.set(other);
    await settle(1);
    assert.deepEqual(seen.map((r) => [r.path, JSON.parse(r.body).op, JSON.parse(r.body).args.key]), [["/api/remote/cmd", "set", key]], key);
  }
  assert.equal(JSON.stringify([...mem].filter(([k]) => MIRRORED.includes(k))), before);
});

test("every call that writes is classified, and none of them is relayed to the player", async () => {
  const missing = [];
  const some = () => {}; // an argument that is a callback for the calls that take one
  for (const name of Object.keys(api)) {
    if (typeof api[name] !== "function") continue;
    seen.length = 0;
    try {
      await Promise.race([Promise.resolve(api[name]("1", some, some)).catch(() => {}), settle(20)]);
    } catch {
      /* the arguments mean nothing to it: what it sent is what counts */
    }
    if (!seen.some((r) => r.method !== "GET")) continue;
    if (!SERVER.includes(name)) missing.push(name);
    assert.deepEqual(cmds(), [], `${name} reached the player`);
    assert.ok(seen.length <= 1, `${name}: ${seen.length} requests`);
  }
  assert.deepEqual(missing, [], "decide whether it goes to the server (SERVER) or is a command");
  assert.deepEqual(SERVER.filter((n) => !(n in api)), [], "gone from lib/api.js");
});

test("letting go gives this device its own queue and settings back", async () => {
  player.update((s) => ({ ...s, queue: tracks, index: 1 }));
  const undo = player.clearUpcoming();
  await settle();
  comeBack();
  assert.equal(get(driving), null);
  assert.deepEqual(get(player).queue.map((x) => x.id), ["mine"]);
  assert.equal(get(player).playing, false);
  assert.notEqual(get(mirroredMap().get("fx.bass")), 3);
  seen.length = 0;
  await undo(); // « Annuler » of the other player's queue, tapped too late
  assert.deepEqual(get(player).queue.map((x) => x.id), ["mine"], "not grafted onto this one");
  player.toggle();
  await settle();
  assert.deepEqual(cmds(), [], "its verbs are its own again");
});
