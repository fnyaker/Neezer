// Audit (slice weblib03): the CONTROLLED side of a remote control
// (lib/remote/host.js) on a slow uplink.
//
//   10  the player publishes a position line {p, at} and, from then on, only
//       publishes again when the position leaves that line by more than 1.5 s
//       (a seek). The line was dated when the ANSWER came back while `p` was
//       read before the request left: a round trip longer than 1.5 s was read
//       back as a seek, which published again, round after round — a 250 kB
//       upload loop on exactly the link that can least afford it.
//
// The clock is the test's own (Date.now), the wire is `fetch`: a publish takes
// 2 s, during which the track plays 2 s. Counts, not times.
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

let now = Date.now();
const realNow = Date.now;
Date.now = () => now;

const ROUND_TRIP_MS = 2000;
let position = 30;
let publishes = 0;
let down = false;
let polls = 0;
const json = (data, status = 200) => ({ ok: status < 400, status, json: async () => data });
globalThis.fetch = async (url, init = {}) => {
  const path = String(url);
  if (/\/api\/remote\/host\/[^/]+\/poll/.test(path)) {
    polls += 1;
    return json({ active: true, chan: "c1", has_state: publishes > 0, cmds: [], seq: 0, controllers: [{ name: "ami" }] });
  }
  if (init.method === "POST" && /\/api\/remote\/host\//.test(path)) {
    publishes += 1;
    if (down) return json({}, 503);
    // The upload takes two seconds; the music does not wait for it.
    now += ROUND_TRIP_MS;
    position += ROUND_TRIP_MS / 1000;
    return json({ active: true });
  }
  return json({}, 404);
};

const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const host = await import("../src/lib/remote/host.js");

const until = async (ok) => {
  for (let i = 0; i < 1000 && !ok(); i++) await new Promise((r) => setTimeout(r, 2));
  return ok();
};

test("10: a slow publish is not read back as a seek (no publish loop)", async () => {
  player.set({
    ...get(player),
    queue: [{ id: "t1", title: "T1", duration: 200 }],
    index: 0,
    playing: true,
    currentTime: position,
    duration: 200,
  });
  host.startRemoteHost();
  assert.ok(await until(() => publishes >= 1), "the first publish never left");
  // The store's shape settled; what follows is plain progress, four times a
  // second, at the position the audio really is.
  await new Promise((r) => setTimeout(r, 200));
  const settled = publishes;
  for (let i = 0; i < 6; i++) {
    now += 250;
    position += 0.25;
    player.setProgress(position, 200);
    // Longer than the 80 ms the host waits before publishing a seek.
    await new Promise((r) => setTimeout(r, 120));
  }
  assert.equal(publishes - settled, 0, "plain progress after a slow publish was published as a seek");
});

test("10: a real seek is still published", async () => {
  const before = publishes;
  position += 40;
  player.setProgress(position, 200);
  assert.ok(await until(() => publishes > before), "a 40 s jump was not published");
});

test("a seek whose publish fails waits for the poll, not for the next tick", async () => {
  down = true;
  const before = publishes;
  position += 40;
  player.setProgress(position, 200);
  assert.ok(await until(() => publishes > before), "the seek was not tried");
  // The poll may try again, once a period; the ticks may not.
  await new Promise((r) => setTimeout(r, 20));
  const tried = publishes;
  const asked = polls;
  for (let i = 0; i < 4; i++) {
    now += 250;
    position += 0.25;
    player.setProgress(position, 200);
    await new Promise((r) => setTimeout(r, 100));
  }
  assert.ok(publishes - tried <= polls - asked, `${publishes - tried} tries for ${polls - asked} polls`);
  down = false;
  assert.ok(await until(() => publishes > tried), "the poll never published it");
});

test.after(() => {
  host.stopRemoteHost();
  Date.now = realNow;
});
