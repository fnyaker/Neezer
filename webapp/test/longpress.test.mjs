// The iPhone long press (lib/longpress.js), on a fake document: what fires it,
// what cancels it, and that no menu surface is left out.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { installLongPress, needsLongPress, HOLD, HOLD_SELECTOR } from "../src/lib/longpress.js";

const SRC = fileURLToPath(new URL("../src", import.meta.url));

class Ev {
  constructor(type, init = {}) {
    Object.assign(this, { type, cancelable: true, defaultPrevented: false, stopped: false }, init);
  }
  preventDefault() {
    this.defaultPrevented = true;
  }
  stopPropagation() {
    this.stopped = true;
  }
}

function bench({ apple = true, consume = true } = {}) {
  const on = {};
  const doc = {
    addEventListener: (t, f) => (on[t] = f),
    removeEventListener: (t) => delete on[t],
  };
  const win = { navigator: { maxTouchPoints: 5 }, MouseEvent: Ev };
  if (apple) win.GestureEvent = class {};
  const opened = [];
  const row = {
    isConnected: true,
    closest: (s) => (s === HOLD_SELECTOR ? row : null),
    contains: () => true,
    dispatchEvent(e) {
      opened.push([e.type, e.clientX, e.clientY]);
      if (consume) e.preventDefault();
      return !e.defaultPrevented;
    },
  };
  const text = { ...row, closest: () => null };
  const stop = installLongPress(doc, win);
  const send = (type, touches = [], extra = {}) => {
    const e = new Ev(type, { target: row, touches: touches.map(([x, y]) => ({ clientX: x, clientY: y })), ...extra });
    on[type]?.(e);
    return e;
  };
  return { on, opened, row, text, send, stop };
}

const timers = (t) => t.mock.timers.enable({ apis: ["setTimeout"] });

test("held still for HOLD.MS: one contextmenu at the finger, and no click after it", (t) => {
  timers(t);
  const b = bench();
  b.send("touchstart", [[100, 200]]);
  t.mock.timers.tick(HOLD.MS - 1);
  assert.equal(b.opened.length, 0);
  t.mock.timers.tick(1);
  assert.deepEqual(b.opened, [["contextmenu", 100, 200]]);
  const move = b.send("touchmove", [[140, 200]]);
  assert.ok(move.defaultPrevented && move.stopped, "the row under the menu does not swipe");
  assert.ok(b.send("touchend").defaultPrevented, "the synthesised click is dropped");
  b.stop();
});

test("a tap, a scroll, a drag, a second finger or a system cancel opens nothing", (t) => {
  timers(t);
  const b = bench();
  const cases = {
    tap: () => b.send("touchend"),
    scroll: () => b.send("touchmove", [[100, 200 + HOLD.SLOP + 1]]),
    drag: () => b.send("touchmove", [[100 + HOLD.SLOP + 1, 200]]),
    fling: () => b.send("scroll"),
    second: () => b.send("touchstart", [[100, 200], [150, 200]]),
    cancel: () => b.send("touchcancel"),
  };
  for (const [name, act] of Object.entries(cases)) {
    b.send("touchstart", [[100, 200]]);
    t.mock.timers.tick(100);
    const e = act();
    t.mock.timers.tick(2000);
    assert.equal(b.opened.length, 0, name);
    assert.equal(e.defaultPrevented, false, `${name}: the browser keeps its own gesture`);
  }
  b.send("touchstart", [[100, 200]]);
  b.send("touchmove", [[104, 203]]);
  t.mock.timers.tick(HOLD.MS);
  assert.equal(b.opened.length, 1, "a finger that trembles still holds");
});

test("a browser that sends contextmenu itself opens the menu once", (t) => {
  timers(t);
  const b = bench();
  b.send("touchstart", [[1, 1]]);
  t.mock.timers.tick(400);
  const first = b.send("contextmenu", [], { isTrusted: true });
  t.mock.timers.tick(1000);
  assert.equal(b.opened.length, 0, "its own came first: ours never fires");
  assert.equal(first.stopped, false);
  b.send("touchstart", [[1, 1]]);
  t.mock.timers.tick(HOLD.MS);
  const late = b.send("contextmenu", [], { isTrusted: true });
  assert.ok(late.stopped && late.defaultPrevented, "one that comes after ours is dropped");
  assert.equal(b.opened.length, 1);
});

test("Android and the desktop install nothing", () => {
  const b = bench({ apple: false });
  assert.deepEqual(Object.keys(b.on), []);
  assert.equal(needsLongPress({ GestureEvent: 1, navigator: { maxTouchPoints: 0 } }), false, "a Mac has no touch screen");
});

test("text with no menu, and a press nobody consumed, stay the browser's", (t) => {
  timers(t);
  const b = bench({ consume: false });
  b.send("touchstart", [[1, 1]], { target: b.text });
  t.mock.timers.tick(1000);
  assert.equal(b.opened.length, 0);
  b.send("touchstart", [[1, 1]]);
  t.mock.timers.tick(1000);
  assert.equal(b.opened.length, 1);
  assert.equal(b.send("touchend").defaultPrevented, false);
});

test("every surface with a menu can be held", () => {
  const missing = [];
  const walk = (dir) =>
    readdirSync(dir, { withFileTypes: true }).forEach((e) => {
      const p = join(dir, e.name);
      if (e.isDirectory()) return walk(p);
      if (!e.name.endsWith(".svelte") || e.name === "ContextMenu.svelte") return;
      const s = readFileSync(p, "utf8");
      for (const m of s.matchAll(/on:contextmenu/g)) {
        // The element's own attributes: from its "<name" to the handler, to its closing bracket.
        const tag = s.slice(0, m.index).split(/<[a-z]/i).at(-1);
        const rest = s.slice(m.index).split(/\n\s*>|>\n/)[0];
        if (!/data-hold|aria-haspopup=/.test(tag + rest)) missing.push(p.slice(SRC.length + 1));
      }
    });
  walk(SRC);
  assert.deepEqual(missing, []);
});
