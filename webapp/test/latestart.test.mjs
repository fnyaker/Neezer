// The last choice wins. A start that asks the network first (a radio, an album
// from its card, the Flow, the car's favourites) lands seconds later on a phone:
// it must not replace what the person chose meanwhile, and it must not start
// music after a pause. Counts and states, never clocks: the server's answers are
// held until the test lets them go.
import test from "node:test";
import assert from "node:assert/strict";

const mem = new Map();
globalThis.localStorage = {
  getItem: (k) => (mem.has(k) ? mem.get(k) : null),
  setItem: (k, v) => mem.set(k, String(v)),
  removeItem: (k) => mem.delete(k),
};
globalThis.window = { addEventListener() {}, removeEventListener() {}, location: { href: "http://x/app/", hash: "" } };
globalThis.document = { addEventListener() {}, visibilityState: "visible" };
globalThis.location = globalThis.window.location;

const held = []; // the requests on their way: { url, aborted, answer(tracks), fail() }
globalThis.fetch = (url, opts = {}) =>
  new Promise((resolve, reject) => {
    const reply = (status, body) => ({
      ok: status < 300,
      status,
      headers: { get: () => null },
      json: async () => body,
      text: async () => JSON.stringify(body),
      clone() {
        return this;
      },
    });
    const one = {
      url: String(url),
      aborted: false,
      answer: (tracks) => resolve(reply(200, { tracks })),
      fail: () => resolve(reply(500, {})),
    };
    opts.signal?.addEventListener("abort", () => {
      one.aborted = true;
      reject(new DOMException("aborted", "AbortError"));
    });
    held.push(one);
  });

const { get } = await import("svelte/store");
const { player, toasts } = await import("../src/lib/stores.js");
const actions = await import("../src/lib/actions.js");
const flow = await import("../src/lib/flow.js");
const { playFromCar } = await import("../src/lib/car.js");
const { createRadioLauncher } = await import("../src/lib/queryradio.js");
const { api } = await import("../src/lib/api.js");

const t = (id) => ({ deezer_id: id, id, title: id, duration: 200 });
const list = (...ids) => ids.map(t);
const settle = async () => {
  for (let i = 0; i < 5; i++) await new Promise((r) => setTimeout(r, 0));
};
const ids = () => get(player).queue.map((x) => x.deezer_id).join(" ");
const said = [];
toasts.push = (message) => said.push(message);

const car = {
  player,
  favorites: (opts) => api.myFavorites(opts),
  toast: (m) => said.push(m),
  isSignedIn: () => true,
};
// Every start of lib/ that awaits before it plays. `lands` is its first title.
const STARTS = [
  ["a title's radio", () => actions.startTrackRadio(t("seed")), "seed"],
  ["an artist's radio", () => actions.startArtistRadio("a1"), "late1"],
  ["an album's card", () => actions.playEntity("album", "a1"), "late1"],
  ["a playlist's card", () => actions.playEntity("playlist", "p1"), "late1"],
  ["an artist's card", () => actions.playEntity("artist", "a1"), "late1"],
  ["the Flow", () => flow.startFlow(), "late1"],
  ["the car's favourites", () => playFromCar(car, "favorites"), "late1"],
];
const LATE = ["late1", "late2", "late3"];

/** `start` pressed over a playing queue: its request, held. */
async function asking(start) {
  if (get(player).shuffle) player.toggleShuffle();
  player.playQueue(list("a", "b", "c"), 0, { kind: "album", id: "before" });
  held.length = 0;
  Promise.resolve(start()).catch(() => said.push("a screen says it failed"));
  await settle();
  said.length = 0;
  assert.equal(held.length, 1, "one request, no title yet");
  return held[0];
}

for (const [name, start, first] of STARTS) {
  test(`${name}: an answer nothing superseded plays`, async () => {
    const asked = await asking(start);
    asked.answer(list(...LATE));
    await settle();
    assert.equal(get(player).queue[0].deezer_id, first);
    assert.equal(get(player).playing, true);
  });

  test(`${name}: a title tapped meanwhile stays, and the request is dropped`, async () => {
    const asked = await asking(start);
    player.playQueue(list("tapped"), 0, { kind: "album", id: "x" });
    assert.equal(asked.aborted, true, "the bytes nobody waits for are not downloaded");
    asked.answer(list(...LATE));
    await settle();
    assert.equal(ids(), "tapped");
    assert.deepEqual(said, [], "and nothing is said about it");
  });

  for (const [verb, go, index] of [
    ["a skip", () => player.skipNext(), 1],
    ["a row of the queue", () => player.jump(2), 2],
    ["« Précédent »", () => player.prev(), 0],
  ])
    test(`${name}: ${verb} meanwhile stays`, async () => {
      const asked = await asking(start);
      go();
      asked.answer(list(...LATE));
      await settle();
      assert.equal(ids(), "a b c");
      assert.equal(get(player).index, index);
    });

  test(`${name}: a failure nobody waits for is not said`, async () => {
    const asked = await asking(start);
    player.shufflePlay(list("tapped"));
    asked.fail();
    await settle();
    assert.deepEqual(said, []);
  });

  for (const [how, pause] of [
    ["the button", () => player.toggle()],
    ["a headset, a call or the lock screen", () => player.pause()],
    ["the sleep timer", () => player.advancePaused()],
  ])
    test(`${name}: paused meanwhile by ${how}, it lands paused and « Lecture » starts it`, async () => {
      const asked = await asking(start);
      // Every state the audio owner could act on, not only the last one.
      const played = [];
      pause();
      const stop = player.subscribe((s) => played.push(s.playing));
      asked.answer(list(...LATE));
      await settle();
      stop();
      assert.equal(get(player).queue[0].deezer_id, first, "the answer is there");
      assert.ok(!played.includes(true), "no music after a pause");
      player.toggle();
      assert.equal(get(player).playing, true);
    });

  test(`${name}: paused then resumed, it plays`, async () => {
    const asked = await asking(start);
    player.pause();
    player.play();
    asked.answer(list(...LATE));
    await settle();
    assert.equal(get(player).queue[0].deezer_id, first);
    assert.equal(get(player).playing, true);
  });
}

test("two starts: only the second lands, whichever answers first", async () => {
  const one = await asking(() => actions.playEntity("album", "one"));
  actions.playEntity("album", "two");
  await settle();
  const two = held[1];
  assert.equal(one.aborted, true);
  two.answer(list("two1"));
  await settle();
  one.answer(list("one1"));
  await settle();
  assert.equal(ids(), "two1");
});

test("a start asked while paused plays: the pause was before it", async () => {
  player.playQueue(list("a"), 0, null);
  player.pause();
  held.length = 0;
  actions.playEntity("album", "x");
  await settle();
  held[0].answer(list("late1"));
  await settle();
  assert.equal(get(player).playing, true);
});

test("the queue going on or ending by itself is nobody's choice", async () => {
  for (const itself of [() => player.next(), () => player.follow(2), () => player.halt(), () => player.autoExtend(list("z"))]) {
    const asked = await asking(() => actions.startArtistRadio("a1"));
    itself();
    asked.answer(list(...LATE));
    await settle();
    assert.equal(get(player).queue[0].deezer_id, "late1");
    assert.equal(get(player).playing, true, "the awaited radio still starts");
  }
});

test("a pause while the end of the queue is refilled is not undone by the refill", () => {
  player.playQueue(list("a"), 0, null);
  player.pause();
  player.autoExtend(list("b"));
  assert.equal(get(player).index, 1);
  assert.equal(get(player).playing, false);
});

test("the Flow that plays goes on when another Flow is asked and then given up", async () => {
  flow.startFlow();
  await settle();
  held.pop().answer(list("f1", "f2", "f3"));
  await settle();
  const live = get(player).context.id;
  flow.startFlow();
  await settle();
  player.skipNext();
  held.pop().answer(list(...LATE));
  await settle();
  assert.equal(get(flow.flowSession).sid, live, "its session is still the one the controls steer");
});

test("a search's radio that had nothing to play at once obeys the same rule", async () => {
  const launcher = createRadioLauncher({
    play: (tracks, start, context) => player.playQueue(tracks, start, context),
    extend: (tracks) => player.extend(tracks),
    radioNext: (seed, opts, request) => api.radioNext(seed, opts, request),
    state: () => get(player),
    starting: () => player.starting(),
  });
  // Only an artist answers the search: the radio waits for its first titles.
  const results = { artists: [{ id: "9", deezer_id: "9", name: "Zed" }], tracks: [], albums: [], playlists: [] };
  const launch = () => launcher.launch("zed", results);
  let asked = await asking(launch);
  player.skipNext();
  assert.equal(asked.aborted, true);
  await settle();
  assert.equal(ids(), "a b c");
  asked = await asking(launch);
  player.pause();
  asked.answer(list(...LATE));
  await settle();
  assert.equal(ids(), LATE.join(" "));
  assert.equal(get(player).playing, false);
});
