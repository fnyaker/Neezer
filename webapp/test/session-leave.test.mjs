// What one account asked for ends with its session (lib/account.js, api.js,
// writelane.js): not a toast, a rollback, a cached answer or a request of it may
// reach the next person signing in on the same page.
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
  };
}
globalThis.localStorage = memoryStorage();
const tab = (globalThis.sessionStorage = memoryStorage());
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };

const A = { id: "u1", name: "ada" };
const B = { id: "u2", name: "bob" };

// Every request waits here until the test answers it; an abort refuses it.
const wire = [];
globalThis.fetch = (url, opts = {}) =>
  new Promise((resolve, reject) => {
    const row = { line: (opts.method || "GET") + " " + String(url).replace(/^\/api/, ""), aborted: false };
    row.answer = (status, data) =>
      resolve({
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
    opts.signal?.addEventListener("abort", () => {
      row.aborted = true;
      reject(new DOMException("aborted", "AbortError"));
    });
    wire.push(row);
  });
const lines = () => wire.map((r) => r.line);
const find = (line) => wire.find((r) => r.line === line);
const settle = async () => {
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
};

localStorage.setItem("auth.user", JSON.stringify(A));
const account = await import("../src/lib/account.js");
const { user, toasts, shareSheet, exportSheet } = await import("../src/lib/stores.js");
const { dialogRequest, confirmDialog } = await import("../src/lib/dialog.js");
const { laneWrite } = await import("../src/lib/writelane.js");
const { api, signOut } = await import("../src/lib/api.js");
user.set(A);
user.subscribe((u) => account.switchAccount(u)); // App.svelte's reactive block

test("a sign-out ends what the account had under way, and the next person sees none of it", async () => {
  const heard = [];
  const hear = (name, p) =>
    p.then(
      () => heard.push(name + " ok"),
      () => heard.push(name + " failed")
    );
  hear("first", laneWrite("fav:1", () => api.favorite("aaaa", true)));
  await settle();
  hear("queued", laneWrite("fav:1", () => api.favorite("aaaa", false)));
  hear("read", api.myFavorites());
  await settle();
  assert.deepEqual(lines(), ["POST /favorite", "GET /me/favorites"]);
  const [write, read] = wire;
  toasts.push("Ajouté aux favoris");
  shareSheet.set({ track: { id: "x" } });
  exportSheet.set({ kind: "album", id: "x" });
  confirmDialog({ title: "Supprimer ?" });
  tab.setItem("nsOnboarding.import", "{}");
  tab.setItem("remote.driving", "{}");
  tab.setItem("other", "1");

  const told = signOut();
  await settle();
  assert.deepEqual(get(toasts), []);
  assert.equal(get(shareSheet), null);
  assert.equal(get(exportSheet), null);
  assert.equal(get(dialogRequest), null);
  assert.equal(tab.getItem("nsOnboarding.import"), null);
  assert.equal(tab.getItem("remote.driving"), null);
  assert.equal(tab.getItem("other"), "1");
  assert.equal(read.aborted, true, "a read is cut");
  assert.equal(write.aborted, false, "a write is let through");
  assert.equal(find("POST /logout"), undefined, "the sign-out waits for it");

  write.answer(500, { error: "no" });
  await settle();
  find("POST /logout").answer(200, { ok: true });
  assert.equal(await told, true);
  await settle();
  assert.deepEqual(heard, [], "nobody is told");
  assert.equal(wire.length, 3, "the tap still waiting for its turn was never sent: " + lines());

  const signingIn = api.login("bob", "x");
  await settle();
  find("POST /login").answer(200, { user: B });
  assert.equal((await signingIn).user.name, "bob");
  user.set(B);
  assert.equal(account.sessionGone(), true);
  hear("timer", api.favorite("aaaa", true));
  hear("lane", laneWrite("fav:1", () => api.favorite("aaaa", true)));
  await settle();
  assert.equal(wire.length, 4, "a timer of the first account asks nothing with the second's cookie: " + lines());
  assert.deepEqual(heard, []);
  const me = api.me();
  await settle();
  find("GET /me").answer(200, { user: B });
  assert.equal((await me).user.name, "bob");
});

test("signing in on a page an account has left always reloads it", async () => {
  // Nothing kept in the storages: the page itself remembers.
  localStorage.clear();
  tab.clear();
  account.switchAccount(null);
  localStorage.clear();
  tab.clear();
  assert.equal(account.switchAccount(A).action, "reload");
});
