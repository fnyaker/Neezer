// How a session ENDS decides what this device keeps (lib/account.js).
//
// An expiry (a 401, seven days without the app) used to be read as a logout:
// the queue, the position, the recents and the podcast positions were purged.
// They now wait, unread, for the same account; a « Déconnexion », or anybody
// else signing in, still purges them. And a « Déconnexion » made offline used
// to leave the cookie alone: the next launch signed the person back in.
import test from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";

function memoryStorage() {
  const rows = new Map();
  return {
    getItem: (k) => (rows.has(k) ? rows.get(k) : null),
    setItem: (k, v) => rows.set(k, String(v)),
    removeItem: (k) => rows.delete(k),
    key: (i) => [...rows.keys()][i] ?? null,
    get length() {
      return rows.size;
    },
    clear: () => rows.clear(),
    keys: () => [...rows.keys()],
  };
}
const ls = (globalThis.localStorage = memoryStorage());
globalThis.sessionStorage = memoryStorage();
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };

const A = { id: "u1", name: "ada" };
const B = { id: "u2", name: "bob" };
const key = (u, k) => `neezer:http://srv/id:${u.id}:${k}`;
const T = (id) => ({ id: `aaaaaaaa-0000-4000-8000-00000000000${id}`, title: "T" + id });

// The server: one cookie, POST /logout drops it.
let cookie = "u1";
let up = true;
const sent = [];
const answer = (status, data) => ({
  ok: status < 300,
  status,
  statusText: "",
  headers: { get: () => null },
  json: async () => data,
  text: async () => JSON.stringify(data),
  clone() {
    return this;
  },
});
globalThis.fetch = async (url, opts = {}) => {
  const path = String(url).replace(/^\/api/, "");
  sent.push((opts.method || "GET") + " " + path);
  if (!up) throw new TypeError("Failed to fetch");
  if (path === "/logout") {
    cookie = null;
    return answer(200, { ok: true });
  }
  if (path === "/login") {
    cookie = JSON.parse(opts.body).username === "ada" ? "u1" : "u2";
    return answer(200, { user: cookie === "u1" ? A : B });
  }
  const who = cookie === "u1" ? A : cookie === "u2" ? B : null;
  return who ? answer(200, { user: who }) : answer(401, { error: "unauthorized" });
};

ls.setItem("auth.user", JSON.stringify(A));
const account = await import("../src/lib/account.js");
const { player, recent, user } = await import("../src/lib/stores.js");
const { podcastProgress, setResumePoint } = await import("../src/lib/podcastProgress.js");
const apiModule = await import("../src/lib/api.js");
const { api } = apiModule;
const { reportOnline } = await import("../src/lib/net.js");
const boot = (n) => import(`../src/lib/account.js?boot=${n}`);
const personal = (u) => ls.keys().filter((k) => k.startsWith(key(u, "")));

function listen() {
  player.playQueue([T(1), T(2), T(3)], 1, { kind: "album", id: "al" }, true);
  player.setProgress(42, 200);
  recent.set([T(1)]);
  setResumePoint("ep1", 600, 3000);
  ls.setItem("search.recent", '["orage"]');
}

test("an expired session keeps the account's queue, position, recents and podcasts", () => {
  account.switchAccount(A);
  listen();
  account.switchAccount(null); // what a 401 does
  assert.equal(account.activeOwner(), null);
  // Nothing of it is on screen while nobody is signed in…
  assert.deepEqual(get(player).queue, []);
  assert.deepEqual(get(recent), []);
  assert.deepEqual(get(podcastProgress), {});
  assert.equal(ls.getItem("auth.user"), null);
  // …and the same account finds it all.
  account.switchAccount(A);
  assert.deepEqual(get(player).queue.map((t) => t.title), ["T1", "T2", "T3"]);
  assert.equal(get(player).index, 1);
  assert.equal(get(player).currentTime, 42);
  assert.equal(get(player).playing, false);
  assert.equal(get(recent).length, 1);
  assert.equal(get(podcastProgress).ep1.t, 600);
  assert.equal(ls.getItem("search.recent"), '["orage"]');
});

test("another account signing in after the expiry finds nothing, and the page reloads", () => {
  globalThis.sessionStorage.clear(); // the tab was closed meanwhile
  account.switchAccount(null);
  globalThis.sessionStorage.clear();
  const seen = [];
  const stop = [player.subscribe((s) => seen.push(s.queue.length)), recent.subscribe((r) => seen.push(r.length))];
  const out = account.switchAccount(B);
  stop.forEach((f) => f());
  assert.ok(seen.every((n) => n === 0), "not one state of the first account was published");
  assert.equal(out.action, "reload", "what the modules hold in memory goes too");
  assert.equal(out.purged, "http://srv/id:u1");
  assert.deepEqual(personal(A).filter((k) => /session|pos|recent|podcast/.test(k)), []);
  assert.equal(ls.getItem("search.recent"), null);
});

test("a device left signed out by an expiry: the next launch as somebody else purges it", async () => {
  ls.clear();
  ls.setItem("auth.last", "http://srv/id:u1");
  ls.setItem(key(A, "recent.tracks"), "[1]");
  ls.setItem("flow.styles", '["Techno"]');
  ls.setItem("auth.user", JSON.stringify(B)); // an invitation redeemed on another page
  const m = await boot("other");
  assert.equal(m.purgedAtBoot(), "http://srv/id:u1");
  assert.equal(ls.getItem(key(A, "recent.tracks")), null);
  assert.equal(ls.getItem("flow.styles"), null);
  assert.equal(m.activeOwner(), "http://srv/id:u2");
});

test("« Déconnexion » purges at once, and a 401 landing meanwhile changes nothing", async () => {
  ls.clear();
  cookie = "u1";
  account.switchAccount(A);
  user.set(A);
  listen();
  const stop = user.subscribe((u) => account.switchAccount(u)); // App.svelte's reactive block
  const told = apiModule.signOut();
  assert.equal(get(user), null, "at once, not after the round trip");
  assert.deepEqual(personal(A).filter((k) => /session|pos|recent|podcast/.test(k)), []);
  assert.equal(await told, true);
  stop();
  assert.equal(cookie, null);
});

test("a « Déconnexion » offline is not undone by the next launch", async () => {
  ls.clear();
  cookie = "u1";
  account.switchAccount(A);
  user.set(A);
  up = false;
  await apiModule.signOut();
  account.switchAccount(null);
  sent.length = 0;
  // Relaunched, still no network: nothing is asked in that account's name.
  await assert.rejects(api.me(), (e) => e.status === 0);
  assert.deepEqual(sent.filter((l) => !l.endsWith("/logout")), []);
  up = true;
  reportOnline();
  await assert.rejects(api.me(), (e) => e.status === 401);
  assert.equal(cookie, null, "the server was told first");
  const before = sent.indexOf("POST /logout");
  assert.ok(before >= 0 && before < sent.indexOf("GET /me"));
});

test("an answer already on its way does not hand the session back", async () => {
  ls.clear();
  cookie = "u1";
  account.switchAccount(A);
  await apiModule.signOut();
  account.switchAccount(null);
  // A cover asked before the sign-out lands after it and renews the cookie.
  cookie = "u1";
  await assert.rejects(api.me(), (e) => e.status === 401);
  assert.equal(cookie, null, "told again");
  // Signing in is not mistaken for it.
  await api.login("ada", "x");
  assert.equal((await api.me()).user.name, A.name);
});

test("a sign-in after an offline « Déconnexion » is not undone by it", async () => {
  ls.clear();
  cookie = "u1";
  account.switchAccount(A);
  up = false;
  await apiModule.signOut();
  up = true;
  sent.length = 0;
  const r = await api.login("bob", "x");
  assert.equal(r.user.id, "u2");
  assert.equal((await api.me()).user.id, "u2");
  assert.equal(sent.filter((l) => l.endsWith("/logout")).length, 1);
  assert.ok(sent.indexOf("POST /logout") < sent.indexOf("POST /login"));
});

test("another tab still open on the account that left purges too", () => {
  ls.clear();
  account.switchAccount(A);
  listen();
  ls.setItem("auth.left", JSON.stringify({ owner: "http://srv/id:u1", told: true })); // the other tab
  const out = account.switchAccount(null);
  assert.equal(out.purged, "http://srv/id:u1");
  assert.deepEqual(personal(A).filter((k) => /session|pos|recent|podcast/.test(k)), []);
});
