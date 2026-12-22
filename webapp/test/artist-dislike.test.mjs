// « Je n'aime pas cet artiste »: optimistic, one write, « Annuler », rolled back
// with the cause; a generated queue loses what is ahead of the artist.
import test, { beforeEach } from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";

const rows = new Map();
globalThis.localStorage = {
  getItem: (k) => (rows.has(k) ? rows.get(k) : null),
  setItem: (k, v) => rows.set(k, String(v)),
  removeItem: (k) => rows.delete(k),
  key: (i) => [...rows.keys()][i] ?? null,
  get length() {
    return rows.size;
  },
};
globalThis.sessionStorage = globalThis.localStorage;
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { hash: "", origin: "http://srv" } };
globalThis.location = globalThis.window.location;
globalThis.document = { addEventListener() {}, removeEventListener() {}, visibilityState: "visible" };
globalThis.indexedDB = { open() { throw new Error("no IndexedDB here"); } };

const json = (status, body) => ({
  ok: status < 300,
  status,
  statusText: "",
  headers: { get: () => null },
  json: async () => body,
  text: async () => JSON.stringify(body),
  clone() {
    return this;
  },
});
let sent = [];
let answer = () => json(200, {});
globalThis.fetch = (url, opts = {}) => {
  const m = opts.method || "GET";
  if (m !== "GET") sent.push([m, String(url).replace(/^.*\/api/, ""), JSON.parse(opts.body || "{}")]);
  return Promise.resolve(answer(m, String(url)));
};

const { toggleArtistDislike, toggleEntityFavorite, watchEntityHeart, buildEntityMenu, loadFavorites } = await import(
  "../src/lib/actions.js"
);
const { toasts, dislikedArtists, player } = await import("../src/lib/stores.js");
const { reportOnline } = await import("../src/lib/net.js");
reportOnline();

const ROW = "aaaaaaaa-1111-4111-8111-111111111111";
const A = { id: ROW, deezer_id: "42", name: "Ascenseur" };
const ok = (over = {}) => (m) =>
  json(200, { ok: true, disliked: m === "POST", keys: ["42", ROW, "twin"], ...over });
const t = (n, artist) => ({ id: `0000000${n}-1111-4111-8111-111111111111`, title: "t" + n, artist });

beforeEach(() => {
  sent = [];
  answer = ok();
  dislikedArtists.set(new Set());
  toasts.set?.([]);
});

test("on at the tap, one write by the Deezer id, every id of the artist is marked", async () => {
  const done = toggleArtistDislike(A);
  assert.ok(get(dislikedArtists).has("42") && get(dislikedArtists).has(ROW), "before the answer");
  await done;
  assert.deepEqual(sent, [["POST", "/discover/mute", { name: "Ascenseur", provider: "deezer", id: "42" }]]);
  assert.ok(get(dislikedArtists).has("twin"));
  const last = get(toasts).at(-1);
  assert.equal(last.message, "Cet artiste ne sera plus proposé");
  assert.equal(last.action.label, "Annuler");
  await last.action.run();
  assert.deepEqual(sent[1], ["DELETE", "/discover/mute", { provider: "deezer", id: "42" }]);
  assert.equal(get(dislikedArtists).size, 0);
});

test("a follow the dislike ended goes dark, and « Annuler » lights it again", async () => {
  answer = ok({ unfollowed: true });
  const hearts = [];
  const stop = watchEntityHeart((kind, id, on) => id === ROW && hearts.push([kind, on]));
  await toggleArtistDislike(A);
  await get(toasts).at(-1).action.run();
  stop();
  assert.deepEqual(hearts, [["artist", false], ["artist", true]]);
  assert.equal(sent[1][2].follow, true);
});

test("a refusal is rolled back and says why", async () => {
  answer = () => json(502, { error: "boom" });
  await toggleArtistDislike(A);
  assert.equal(get(dislikedArtists).size, 0);
  const last = get(toasts).at(-1);
  assert.equal(last.kind, "error");
  assert.match(last.message, /^L'artiste n'a pas pu être écarté : .*502/);
});

test("following the artist takes the dislike back", async () => {
  await toggleArtistDislike(A);
  answer = () => json(200, { ok: true, favorite: true, undisliked: ["42", ROW, "twin"] });
  await toggleEntityFavorite("artist", ROW, true, { title: A.name });
  assert.equal(get(dislikedArtists).size, 0);
});

test("the Flow loses the artist's titles ahead and the one playing; an album keeps them", async () => {
  const other = { id: "bbbbbbbb-1111-4111-8111-111111111111", name: "B" };
  const queue = [t(1, { deezer_id: "42" }), t(2, other), t(3, { deezer_id: "42" }), t(4, other)];
  player.playQueue(queue, 0, { kind: "album", id: "x" });
  await toggleArtistDislike(A);
  assert.equal(get(player).queue.length, 4);
  assert.equal(get(player).index, 0);
  dislikedArtists.set(new Set());
  player.playQueue(queue, 0, { kind: "flow", id: "s" });
  await toggleArtistDislike(A);
  const s = get(player);
  assert.deepEqual(s.queue.map((x) => x.title), ["t1", "t2", "t4"]);
  assert.equal(s.queue[s.index].title, "t2");
  assert.equal(get(toasts).at(-1).message, "Titre passé, cet artiste ne sera plus proposé");
  // The radio the person started ON the artist plays on.
  dislikedArtists.set(new Set());
  player.playQueue(queue, 0, { kind: "artist-radio", id: ROW });
  await toggleArtistDislike(A);
  assert.equal(get(player).queue.length, 4);
  assert.equal(get(player).index, 0);
});

test("an artist's card carries it, in the title's words once it is on", async () => {
  const labels = () => buildEntityMenu("artist", A, () => {}).map((x) => x.label);
  assert.ok(labels().includes("Je n'aime pas cet artiste"));
  answer = () => json(200, { ids: [], disliked: [], disliked_artists: [ROW, "42"] });
  await loadFavorites(true);
  assert.ok(labels().includes("Retirer de « Je n'aime pas »"));
  assert.ok(!buildEntityMenu("album", A, () => {}).some((x) => /aime pas/.test(x.label)));
});
