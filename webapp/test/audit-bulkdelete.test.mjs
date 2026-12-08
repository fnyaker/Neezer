// The « Indisponibles » bulk deletion (audit webcomp06-07): one lost status
// read is not a failed chunk, the next chunk never starts while a job runs, and
// what is reported names the real cause. Driven with a fake server and instant
// timers: counts, not times.
import { test } from "node:test";
import assert from "node:assert/strict";
import { deleteInChunks, followJobToEnd } from "../src/lib/replace.js";

// Timers that fire on the next microtask: the follow loop's backoff is real
// code, but nobody waits for it.
const instant = { setTimer: (fn) => (Promise.resolve().then(fn), 1), clearTimer: () => {} };

/** A server with ONE deletion at a time per person, like availability.py. */
function fakeServer({ lose = [], readsPerJob = 3, keep = {} } = {}) {
  const jobs = new Map();
  let running = null;
  let reads = 0;
  const st = { posts: 0, reads: 0, overlap: 0, lost: 0 };
  return {
    st,
    async deleteTracks(ids) {
      st.posts += 1;
      if (running) {
        st.overlap += 1;
        throw { status: 409, body: { error: "a deletion is already running", job: running } };
      }
      const id = "j" + st.posts;
      jobs.set(id, { ids, left: readsPerJob });
      running = id;
      return { ok: true, job: id, total: ids.length };
    },
    async readStatus(job) {
      st.reads += 1;
      reads += 1;
      if (lose.includes(reads)) {
        st.lost += 1;
        throw { status: 0, message: "network" };
      }
      const j = jobs.get(job);
      if (!j) throw { status: 404, message: "unknown job" };
      j.left -= 1;
      const done = j.left <= 0;
      if (done && running === job) running = null;
      const kept = j.ids.filter((id) => keep[id]).map((id) => ({ id, reason: keep[id] }));
      const deleted = j.ids.filter((id) => !keep[id]);
      return done
        ? { running: false, ok: true, done: j.ids.length, deleted, kept, missing: [] }
        : { running: true, done: j.ids.length - j.left, deleted: [], kept: [] };
    },
  };
}

const ids = (n) => Array.from({ length: n }, (_, i) => "t" + i);

test("one lost status read does not fail a chunk, and chunks never overlap", async () => {
  const srv = fakeServer({ lose: [2] });
  const r = await deleteInChunks(ids(400), {
    deleteTracks: srv.deleteTracks,
    readStatus: srv.readStatus,
    every: 1,
    ...instant,
  });
  assert.equal(srv.st.lost, 1);
  assert.equal(r.failed.length, 0, JSON.stringify(r.failed.slice(0, 2)));
  assert.equal(r.deleted.length, 400);
  assert.equal(srv.st.posts, 2); // one POST per chunk
  assert.equal(srv.st.overlap, 0); // never a second job while one runs
});

test("a refusal names its cause; a kept title keeps the server's reason", async () => {
  const srv = fakeServer({ keep: { t1: "inconclusive", t2: "no provider", t3: "playable" } });
  const r = await deleteInChunks(ids(5), {
    deleteTracks: srv.deleteTracks,
    readStatus: srv.readStatus,
    every: 1,
    ...instant,
  });
  assert.deepEqual(r.deleted.sort(), ["t0", "t4"]);
  assert.deepEqual(
    r.kept.map((k) => k.reason).sort(),
    ["inconclusive", "no provider", "playable"]
  );
  const offline = await deleteInChunks(ids(3), {
    deleteTracks: async () => {
      throw { status: 0, message: "network" };
    },
    readStatus: srv.readStatus,
    every: 1,
    ...instant,
  });
  assert.equal(offline.failed.length, 3);
  assert.match(offline.failed[0].cause, /réseau/);
});

test("a deletion already running is followed to its end before this chunk is sent", async () => {
  const srv = fakeServer();
  await srv.deleteTracks(["x1", "x2"]); // another tab's run, still going
  const r = await deleteInChunks(ids(3), {
    deleteTracks: srv.deleteTracks,
    readStatus: srv.readStatus,
    every: 1,
    ...instant,
  });
  assert.equal(r.failed.length, 0);
  assert.deepEqual(r.deleted.sort(), ["t0", "t1", "t2"]);
  assert.equal(srv.st.overlap, 1); // the one 409, answered by waiting, not by failing
});

test("followJobToEnd gives up on an unknown job (a restarted server), not on a lost read", async () => {
  let n = 0;
  const lost = await followJobToEnd("j", null, {
    read: async () => {
      n += 1;
      if (n === 1) throw { status: 0 };
      throw { status: 404, message: "unknown job" };
    },
    every: 1,
    ...instant,
  });
  assert.equal(n, 2);
  assert.equal(lost.lost.status, 404);
});
