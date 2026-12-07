// Audit (slice weblib04): the oscilloscope core's state view (lib/viz/core.js).
//
//   02  ScopeCore.state() read the scope's `[gain, locked, …]` through a view
//       cached on the memory buffer alone. In the Rust core that state is an
//       array INSIDE the Scope, and the scopes live unboxed in a growable
//       table (rhythm/src/viz.rs `scopes: Vec<Option<Scope>>`): a fifth live
//       scope (preview + player + projector + a mode change's overlap) grows
//       the table, every Scope moves, and the old view kept reading where the
//       first one used to be — a stale gain and a lock LED that never changes.
//       The memory did not grow, so the buffer check never fired. The pointer
//       the core hands back each call is the truth; the view follows it.
import { readFileSync } from "node:fs";
import test from "node:test";
import assert from "node:assert/strict";
import { vizCoreFromBytes, ScopeCore, BarsCore } from "../src/lib/viz/core.js";

const core = vizCoreFromBytes(readFileSync(new URL("../src/lib/audio/rhythm.wasm", import.meta.url)));
const SR = 48000;

function tone(size, amp) {
  const left = new Float32Array(size);
  for (let i = 0; i < size; i++) left[i] = amp * Math.sin((2 * Math.PI * 110 * i) / SR);
  return { left, right: left.slice(), size, sampleRate: SR };
}

const fresh = (sc) => core.f32(core.x.viz_scope_state(sc.h), core.x.viz_scope_state_len());

test("02: a scope's state is read where it lives after the scope table grows", () => {
  // Room enough up front (allocated through the core's own allocator, then
  // freed) that nothing below grows the memory: what is under test is the
  // table moving its scopes INSIDE the same buffer.
  const pad = [];
  for (let i = 0; i < 200; i++) pad.push(new BarsCore(core));
  for (const b of pad) b.free();
  const first = new ScopeCore(core);
  first.config({ search: 40, exact: true, fine: true });
  first.cols(512);
  for (let i = 0; i < 20; i++) first.update(tone(4096, 0.8), 1 / 94);
  first.state(); // the view is taken here
  const buf = core.memory.buffer;
  // Four more scopes: the table grows past its first capacity and moves them.
  const others = [];
  for (let i = 0; i < 8; i++) others.push(new ScopeCore(core));
  // A much quieter signal now: the auto-range's gain must climb.
  for (let i = 0; i < 200; i++) first.update(tone(4096, 0.05), 1 / 94);
  const want = fresh(first);
  const got = first.state();
  assert.ok(core.memory.buffer === buf, "the memory grew: this case is not the one under test");
  assert.equal(got.gain, want[0], `state() reads gain ${got.gain}, the scope holds ${want[0]}`);
  assert.equal(got.locked, want[1]);
  for (const o of others) o.free();
  first.free();
});
