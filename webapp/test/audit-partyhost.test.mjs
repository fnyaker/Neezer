// Audit (slice weblib03): hosting a listen party (lib/party/host.js), run for
// real under node — the player is a fake element that plays, the server is
// `fetch`, the tab lock is a small Web Locks.
//
//   06  a publish that never arrived was said again at every look at the
//       player (four POSTs a second, for as long as the server answered 5xx).
//       It is said again after 0.5 s, 1 s, 2 s, 4 s, then every 5 s.
//   07  a second tab of the same account shows « animée depuis un autre
//       onglet » and waited there for ever: when the tab that published
//       closed, nobody published. It now takes the party over.
//   08  « the party this browser was hosting » is remembered device-wide, and
//       the server re-creates a party under any id nobody holds for whoever
//       asks. The next account to log in on the same browser resumed the
//       previous account's party — hosting, unasked, under its link. The
//       entry now says whose it is, and another account's is dropped.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { appCoreFromBytes } from "../src/lib/appcore/core.js";

appCoreFromBytes(readFileSync(new URL("../src/lib/appcore/appcore.wasm", import.meta.url)));

const mem = new Map();
const storage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.localStorage = storage;
globalThis.sessionStorage = storage;
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/app/", hash: "", origin: "http://x" } };
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible", hidden: false };
globalThis.location = globalThis.window.location;
mem.set("auth.user", JSON.stringify({ name: "ada" }));

// Web Locks, the part the host uses: one holder per name, `ifAvailable`, a
// queue, and a signal that abandons a queued request.
const held = new Map(); // name -> [{ run }]
const locks = {
  request(name, options, cb) {
    if (typeof options === "function") [cb, options] = [options, {}];
    return new Promise((resolve, reject) => {
      const grant = () => {
        held.set(name, true);
        Promise.resolve(cb({ name }))
          .then(resolve, reject)
          .finally(() => {
            held.delete(name);
            const next = (waiting.get(name) || []).shift();
            if (next) next();
          });
      };
      if (!held.has(name)) return grant();
      if (options.ifAvailable) return Promise.resolve(cb(null)).then(resolve, reject);
      const list = waiting.get(name) || [];
      waiting.set(name, list);
      list.push(grant);
      if (options.signal)
        options.signal.addEventListener("abort", () => {
          const at = list.indexOf(grant);
          if (at >= 0) list.splice(at, 1);
          reject(Object.assign(new Error("aborted"), { name: "AbortError" }));
        });
    });
  },
};
const waiting = new Map();
Object.defineProperty(globalThis, "navigator", { value: { locks, onLine: true }, configurable: true });

const wire = { publishes: [], fail: false, heartbeats: 0, starts: [] };
const answer = (data, status = 200) => ({
  ok: status < 400,
  status,
  headers: { get: () => "application/json" },
  json: async () => data,
  text: async () => JSON.stringify(data),
});
globalThis.fetch = async (url, init = {}) => {
  const path = String(url);
  if (/\/party\/p1\/clock/.test(path)) {
    const t = performance.now();
    return answer({ t1: t, t2: t });
  }
  if (/\/party\/p1\/state/.test(path)) {
    const body = JSON.parse(init.body);
    if (body.hb) wire.heartbeats += 1;
    else wire.publishes.push(performance.now());
    return wire.fail ? answer({ error: "bad gateway" }, 502) : answer({ id: "p1", listeners: [] });
  }
  if (/\/party\/mine/.test(path)) return answer({ party: null });
  if (/\/party$/.test(path) && init.method === "POST") {
    const body = JSON.parse(init.body || "{}");
    wire.starts.push(body);
    return answer({ id: body.resume || "p1", listeners: [] });
  }
  if (init.method === "DELETE") return answer({});
  return answer({}, 404);
};

const { get } = await import("svelte/store");
const { player } = await import("../src/lib/stores.js");
const { bindPartySource, partyHost, maybeResumeHosting, HOST_KEY } = await import("../src/lib/party/hostbridge.js");
const { activeOwner } = await import("../src/lib/account.js");
const host = await import("../src/lib/party/host.js");
const { publishRetryDelay } = await import("../src/lib/party/hostrules.js");

// A player that plays: one track, its element's clock running.
const t0 = performance.now();
const el = {
  paused: false,
  ended: false,
  readyState: 4,
  get currentTime() {
    return 10 + (performance.now() - t0) / 1000;
  },
};
bindPartySource({ element: () => el, loaded: () => "t1", plan: () => null, xfading: () => 0 });
player.set({ ...get(player), queue: [{ id: "t1", title: "T1", duration: 600 }], index: 0, playing: true });

const until = async (ok, ms = 4000) => {
  for (let i = 0; i < ms / 5 && !ok(); i++) await new Promise((r) => setTimeout(r, 5));
  return ok();
};

test("06: the delay before saying a line again doubles, up to 5 s", () => {
  assert.deepEqual([1, 2, 3, 4, 5, 6, 40].map(publishRetryDelay), [500, 1000, 2000, 4000, 5000, 5000, 5000]);
});

test("07: a second tab waits for the tab that publishes, then takes the party over", async () => {
  // "The other tab" holds the lock.
  let closeOtherTab;
  locks.request("neezer-party-host", () => new Promise((r) => (closeOtherTab = r)));
  await host.startParty();
  assert.equal(get(partyHost).elsewhere, true);
  await new Promise((r) => setTimeout(r, 400));
  assert.equal(wire.publishes.length, 0, "the tab that does not hold the party published");
  closeOtherTab();
  assert.ok(await until(() => get(partyHost) && get(partyHost).elsewhere === false), "still « ailleurs » after the other tab went");
  assert.ok(await until(() => wire.publishes.length >= 1), "nobody publishes the party any more");
});

test("06: a server that answers 502 is not asked four times a second", async () => {
  assert.ok(await until(() => wire.publishes.length >= 1));
  wire.fail = true;
  // A seek: the line must be said again, and that publish fails.
  const before = wire.publishes.length;
  const base = performance.now();
  Object.defineProperty(el, "currentTime", { get: () => 200 + (performance.now() - base) / 1000 });
  assert.ok(await until(() => wire.publishes.length > before), "the seek was not published");
  const first = wire.publishes.length;
  // 1.6 s of looks at the player (one every 250 ms): the retries come at
  // +0.5 s and +1.5 s. At every look it was 6 or more.
  await new Promise((r) => setTimeout(r, 1600));
  const retries = wire.publishes.length - first;
  assert.ok(retries >= 1, "the line that never arrived was never said again");
  assert.ok(retries <= 3, `${retries} publishes in 1.6 s against a failing server`);
  // The server is back: the line arrives, and the retries stop.
  wire.fail = false;
  assert.ok(await until(() => wire.publishes.length > first + retries, 6000), "never said again once the server was back");
  const settled = wire.publishes.length;
  await new Promise((r) => setTimeout(r, 700));
  assert.ok(wire.publishes.length - settled <= 1, "still re-publishing after a success");
});

test("07: ending the party lets the lock go", async () => {
  await host.endParty();
  assert.equal(get(partyHost), null);
  assert.equal(held.has("neezer-party-host"), false);
});

test("07: a tab that ends its party while waiting stops waiting", async () => {
  let closeOtherTab;
  locks.request("neezer-party-host", () => new Promise((r) => (closeOtherTab = r)));
  await host.startParty();
  assert.equal(get(partyHost).elsewhere, true);
  await host.endParty();
  assert.equal((waiting.get("neezer-party-host") || []).length, 0, "still queued for the lock after ending");
  const n = wire.publishes.length;
  closeOtherTab();
  await new Promise((r) => setTimeout(r, 400));
  assert.equal(wire.publishes.length, n);
  assert.equal(held.has("neezer-party-host"), false);
});

const OTHERS = "aB3dE5fG7hI9jK1lM3nO5pQ7"; // a party id, 24 characters
test("08: the party is remembered with the account that hosts it", async () => {
  await host.startParty();
  const entry = JSON.parse(mem.get(HOST_KEY));
  assert.equal(entry.id, "p1");
  assert.equal(entry.owner, activeOwner());
  assert.ok(entry.owner);
  await host.endParty();
  assert.equal(mem.has(HOST_KEY), false);
});

test("08: a party another account was hosting on this browser is never resumed", async () => {
  mem.set(HOST_KEY, JSON.stringify({ id: OTHERS, at: Date.now(), owner: "http://x/bob" }));
  wire.starts.length = 0;
  await maybeResumeHosting();
  assert.deepEqual(wire.starts, [], "this account took over the previous account's party link");
  assert.equal(get(partyHost), null);
  assert.equal(mem.has(HOST_KEY), false, "the other account's entry is left for the next launch");
});

test("08: this account's own party is resumed after a reload", async () => {
  mem.set(HOST_KEY, JSON.stringify({ id: OTHERS, at: Date.now(), owner: activeOwner() }));
  wire.starts.length = 0;
  await maybeResumeHosting();
  assert.deepEqual(wire.starts, [{ resume: OTHERS }]);
  assert.equal(get(partyHost).id, OTHERS);
  await host.endParty();
});

test("08: an entry written by the previous build (no owner) is still resumed", async () => {
  mem.set(HOST_KEY, JSON.stringify({ id: OTHERS, at: Date.now() }));
  wire.starts.length = 0;
  await maybeResumeHosting();
  assert.deepEqual(wire.starts, [{ resume: OTHERS }]);
  await host.endParty();
});
