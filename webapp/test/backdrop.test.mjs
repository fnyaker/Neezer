// The full-screen backdrop (lib/backdrop.js): a cover that fails to load, and
// the ONE blurred image at rest / TWO during a crossfade the app is held to.
//
// A CDN image that fails is worth retrying: the Deezer image CDN drops
// requests. A blob: that fails is not — its bytes are already in the page, so
// whatever refused it (a page policy, a revoked URL) refuses it again, and the
// two retries cost 1.2 s + 2.4 s of the PREVIOUS track's backdrop. That was
// every track change on the Android app while the CSP refused blob: images.
import test from "node:test";
import assert from "node:assert/strict";

globalThis.window = { addEventListener() {}, location: { href: "http://x/" } };
globalThis.localStorage = { getItem: () => null, setItem() {}, removeItem() {} };

// An <img> preloader that refuses blob: URLs and anything named "dead".
const requested = [];
globalThis.Image = class {
  constructor() {
    this.onload = this.onerror = null;
    this.complete = false;
    this.naturalWidth = 0;
  }
  removeAttribute() {}
  set src(u) {
    requested.push(u);
    setTimeout(() => {
      const ok = !u.startsWith("blob:") && !u.includes("dead");
      this.complete = true;
      this.naturalWidth = ok ? 500 : 0;
      (ok ? this.onload : this.onerror)?.();
    }, 1);
  }
};

const { createBackdrop } = await import("../src/lib/backdrop.js");
const { get } = await import("svelte/store");
/** The player: mounts each layer (`use:entering`) and ends its fade when told to. */
function player(bg, { fades = true } = {}) {
  const mounted = new Map(); // id -> node
  const off = bg.subscribe((layers) => {
    for (const { id } of layers) {
      if (mounted.has(id)) continue;
      const node = new EventTarget();
      node.isConnected = true;
      node.getAnimations = () => (fades ? [{}] : []);
      mounted.set(id, node);
      bg.entering(node, id);
    }
  });
  return { off, end: (id = get(bg).at(-1).id) => mounted.get(id).dispatchEvent(new Event("animationend")) };
}
const names = (bg) => get(bg).map((l) => l.url.match(/(\w+)\.jpg/)[1]);
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

test("a refused blob: goes straight to the same-origin copy", async () => {
  const bg = createBackdrop();
  requested.length = 0;
  bg.set("blob:http://x/1f11969a", "/api/cover/689582032");
  for (let i = 0; i < 500 && !get(bg).length; i++) await wait(10); // painted, however busy the machine
  assert.deepEqual(requested, ["blob:http://x/1f11969a", "/api/cover/689582032"]);
  const top = get(bg).at(-1);
  assert.equal(top.src, "/api/cover/689582032");
  assert.equal(top.url, "blob:http://x/1f11969a", "painted on behalf of the cover the track wants");
  bg.destroy();
});

test("a failing CDN image is still retried before falling back", async () => {
  const bg = createBackdrop();
  requested.length = 0;
  bg.set("https://cdn/dead/500x500.jpg", "/api/cover/1");
  await wait(50);
  assert.deepEqual(requested, ["https://cdn/dead/500x500.jpg"], "the retry waits its back-off");
  bg.destroy();
});

test("the base stays until the incoming cover SAYS it is opaque, however late", async () => {
  const bg = createBackdrop();
  const { end } = player(bg);
  bg.set("https://cdn/cover/a.jpg");
  await wait(15);
  end();
  bg.set("https://cdn/cover/b.jpg");
  await wait(900); // a fade that started late: past the 720 ms the old timer gave it
  assert.deepEqual(names(bg), ["a", "b"]);
  end(get(bg)[0].id); // the base's own late event is not the incoming one's
  assert.deepEqual(names(bg), ["a", "b"]);
  end();
  assert.deepEqual(names(bg), ["b"]);
  bg.destroy();
});

test("a skip during a fade queues the cover instead of stacking a third layer", async () => {
  const bg = createBackdrop();
  const { end } = player(bg);
  for (const c of ["a", "b", "c"]) {
    bg.set(`https://cdn/cover/${c}.jpg`);
    await wait(15);
  }
  assert.deepEqual(names(bg), ["a", "b"], "the outgoing and the incoming cover, and nothing else");
  end();
  assert.deepEqual(names(bg), ["b", "c"], "once B is opaque, A goes and the cover that waited is painted");
  end();
  assert.deepEqual(names(bg), ["c"]);
  bg.destroy();
});

test("a burst never mounts more than two layers and settles on the newest", async () => {
  const bg = createBackdrop();
  const { end } = player(bg);
  for (const c of ["a", "b", "c", "d", "e"]) {
    bg.set(`https://cdn/cover/${c}.jpg`);
    await wait(10);
    assert.ok(get(bg).length <= 2, `two blurred images at most (${names(bg)})`);
  }
  end();
  end();
  assert.deepEqual(names(bg), ["e"]);
  bg.destroy();
});

test("a cover that waited is forgotten when the person goes back", async () => {
  const bg = createBackdrop();
  const { end } = player(bg);
  for (const c of ["a", "b", "c"]) {
    bg.set(`https://cdn/cover/${c}.jpg`);
    await wait(15);
  }
  bg.set("https://cdn/cover/b.jpg"); // « précédent » while B still fades in
  end();
  assert.deepEqual(names(bg), ["b"], "C belongs to a title that is gone");
  bg.destroy();
});

test("with no fade (reduced motion) the new cover replaces the old one at once", async () => {
  const bg = createBackdrop();
  player(bg, { fades: false });
  bg.set("https://cdn/cover/a.jpg");
  await wait(5);
  bg.set("https://cdn/cover/b.jpg");
  await wait(15);
  assert.deepEqual(names(bg), ["b"]);
  bg.destroy();
});

test("the same art through the offline cache is one fade, not two", async () => {
  const bg = createBackdrop();
  requested.length = 0;
  bg.set("https://cdn/cover/a.jpg", "/api/cover/track-a");
  await wait(20);
  const painted = get(bg).length;
  bg.set("blob:http://x/abc", "/api/cover/track-a");
  await wait(30);
  assert.equal(painted, 1);
  assert.equal(get(bg).length, 1, "the blob is the same cover: no second fade");
  assert.deepEqual(requested, ["https://cdn/cover/a.jpg"], "and no extra request");
  bg.destroy();
});

test("nothing moves once its owner is gone", async () => {
  const bg = createBackdrop();
  const { end } = player(bg);
  bg.set("https://cdn/cover/a.jpg");
  await wait(5);
  bg.set("https://cdn/cover/b.jpg");
  await wait(5);
  bg.destroy();
  const after = get(bg);
  end();
  assert.equal(get(bg), after);
});
