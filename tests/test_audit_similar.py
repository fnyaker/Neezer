# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The neighbours' rebuild across a restart, and its one-track worker.

The rebuild resumed at boot ran as a bare job: not the one the status route
shows, no ``similar_at`` at the end, the vectors left in memory, and a FORCED
run was never resumed at all. The worker that recomputes one track could end
with an id just queued behind it.
"""

import json
import os
import queue
import subprocess
import sys
import threading
import time
import types
import unittest
from unittest import mock

from flask import Flask

from neezer import similar
from neezer.db import Meta, Track

from .test_lan_crypto import LanDatabaseCase


class _Case(LanDatabaseCase):
    def setUp(self):
        super().setUp()
        self.app = Flask(__name__)
        self.tracks = self.make_tracks(4)
        Track.update(last_modification=1).execute()
        patcher = mock.patch("neezer.deezer.workload.quiet_wait")
        patcher.start()
        self.addCleanup(patcher.stop)
        self.addCleanup(similar.drop_index)

    def checkpoint(self, force):
        first = min(str(t.id) for t in self.tracks)
        Meta.create(
            key=similar.CURSOR_KEY,
            value=json.dumps({"after": first, "force": force, "at": time.time()}),
        )


class ResumeTestCase(_Case):
    def _resume(self, force):
        self.checkpoint(force)
        seen = []
        entered, release = threading.Event(), threading.Event()

        def rebuild_for(track, **_):
            seen.append(str(track.id))
            entered.set()
            release.wait(20)
            return 0

        with mock.patch.object(similar, "rebuild_for", rebuild_for), mock.patch.object(
            similar, "get_index", lambda: object()
        ):
            started = similar.resume_if_interrupted(self.app)
            self.assertEqual(len(started), 1)
            (job,) = started
            self.assertTrue(entered.wait(20), "the resumed rebuild never worked a track")
            # What the status route must be able to show: the job in flight.
            self.assertIs(similar.current(), job)
            self.assertTrue(job.snapshot()["running"])
            release.set()
            thread = similar._resumed[1]
            thread.join(20)
            self.assertFalse(thread.is_alive(), "the rebuild never ended")
        return job, seen

    def test_a_resumed_rebuild_is_the_live_job_and_finishes_like_any_other(self):
        job, seen = self._resume(force=False)
        self.assertEqual(len(seen), 3)  # after the checkpoint: three, not four
        self.assertIsNone(similar.current())
        self.assertIsNone(Meta.get_or_none(Meta.key == similar.CURSOR_KEY))
        self.assertIsNotNone(Meta.get_or_none(Meta.key == "similar_at"))
        self.assertIsNone(similar._index)

    def test_a_forced_rebuild_cut_by_a_restart_resumes_forced(self):
        job, seen = self._resume(force=True)
        self.assertTrue(job.force)
        self.assertEqual(len(seen), 3)

    def test_nothing_is_resumed_without_a_checkpoint(self):
        self.assertEqual(similar.resume_if_interrupted(self.app), [])
        self.assertIsNone(similar.current())


class WorkerExitTestCase(_Case):
    def test_an_id_queued_as_the_worker_gives_up_is_still_recomputed(self):
        track = self.tracks[0]
        real = queue.Queue()
        calls = []

        class Late:
            """The id lands exactly when the 30 s wait runs out."""

            def get(self, timeout=None):
                calls.append(timeout)
                if len(calls) == 1:
                    real.put(track.id)
                    raise queue.Empty
                return real.get_nowait()

            def empty(self):
                return real.empty()

        done = []
        with mock.patch.object(similar, "_queue", Late()), mock.patch.object(
            similar, "rebuild_for", lambda t, **_: done.append(t.id)
        ), mock.patch.object(similar, "open_connection"), mock.patch.object(
            similar, "close_connection"
        ), mock.patch("neezer.deezer.workload.renice"):
            similar._drain()
        self.assertEqual(done, [track.id])
        self.assertTrue(real.empty())
        self.assertIsNone(similar._worker)


class SharedIndexTestCase(unittest.TestCase):
    """The queue worker and a rebuild share one index: a row added by one
    between the other's scores and its ranking made the two disagree on the
    library's size, and that track's neighbours were not written."""

    def test_a_row_added_by_the_other_worker_does_not_break_a_ranking(self):
        vectors = {
            "a": [1.0, 0.0, 0.0],
            "b": [0.9, 0.1, 0.0],
            "c": [0.1, 1.0, 0.0],
            "late": [0.8, 0.2, 0.0],
        }
        tracks = {name: types.SimpleNamespace(id=name) for name in vectors}
        index = similar._Index()
        stored = {}
        spawned = []

        def other_worker():
            similar.rebuild_for(tracks["late"], symmetric=False, index=index)

        real_scores = index.scores

        def scores(vec):
            out = real_scores(vec)
            if not spawned:
                # The other thread lands here, after the scores are taken.
                thread = threading.Thread(target=other_worker, daemon=True)
                spawned.append(thread)
                thread.start()
                thread.join(1.0)
            return out

        with mock.patch(
            "neezer.deezer.embedding.common_part", lambda vec: list(vec)
        ), mock.patch(
            "neezer.deezer.embedding.load_embedding", lambda t: vectors[t.id]
        ), mock.patch.object(
            similar, "_served", lambda tid: (120.0, "rock")
        ), mock.patch.object(
            similar, "_put", lambda tid, pairs: stored.__setitem__(tid, pairs)
        ):
            for name in ("a", "b", "c"):
                index.add(name, vectors[name], 120.0, "rock")
            index.scores = scores
            written = similar.rebuild_for(tracks["a"], symmetric=False, index=index)
            spawned[0].join(10)
        self.assertFalse(spawned[0].is_alive())
        self.assertEqual(written, 2)
        self.assertEqual([n for n, _s in stored["a"]], ["b", "c"])
        self.assertIn("late", stored)


@unittest.skipIf(similar.np is None, "needs numpy")
class BlocksTestCase(unittest.TestCase):
    """The full rebuild scores the tracks in blocks (one matrix product for
    many) and must answer what scoring them one by one answers."""

    COUNT = 90

    def setUp(self):
        rng = similar.np.random.default_rng(4)
        centres = rng.standard_normal((6, 32))
        self.vectors = [
            centres[n % 6] + 0.5 * rng.standard_normal(32) for n in range(self.COUNT)
        ]
        self.tracks = [types.SimpleNamespace(id=n) for n in range(self.COUNT)]
        self.stored = {}
        for patcher in (
            mock.patch("neezer.deezer.embedding.common_part", lambda vec: vec),
            mock.patch(
                "neezer.deezer.embedding.load_embedding",
                lambda t: self.vectors[t.id],
            ),
            mock.patch.object(similar, "_served", lambda tid: (90 + tid, "rock")),
            mock.patch.object(similar, "_put", self.stored.__setitem__),
            mock.patch.object(similar, "BLOCK", 20),
        ):
            patcher.start()
            self.addCleanup(patcher.stop)
        self.index = self.build(self.COUNT)

    def build(self, count):
        index = similar._Index()
        for n in range(count):
            index.add(n, self.vectors[n], 100 + n % 7, ("rock", "jazz", None)[n % 3])
        return index

    def one_by_one(self, index, tracks):
        for track in tracks:
            similar.rebuild_for(track, symmetric=False, index=index)
        rows = dict(self.stored)
        self.stored.clear()
        return rows

    def assertSameRows(self, got, want):
        self.assertEqual(got.keys(), want.keys())
        for tid, pairs in want.items():
            self.assertEqual([n for n, _s in got[tid]], [n for n, _s in pairs])
            for (_n, a), (_m, b) in zip(got[tid], pairs):
                self.assertAlmostEqual(a, b, places=6)

    def test_two_neighbours_a_rounding_apart_keep_their_order(self):
        # The block's own last bits, put against the order: the ranking must
        # come from the product one track alone gets.
        alone = self.index.scores(self.vectors[0])
        want = similar._top(self.index, 0, alone)
        order = [r for r, _s in want]
        noisy = alone.copy()
        a, b = order[3], order[4]
        noisy[a], noisy[b] = alone[b], alone[a]
        got = similar._top(self.index, 0, noisy, block=True)
        self.assertSameRows({0: got}, {0: want})

    def test_the_same_neighbours_in_the_same_order_from_few_products(self):
        want = self.one_by_one(self.index, self.tracks)
        blocks = similar._Blocks(self.index)
        made = []
        with mock.patch.object(self.index, "scores", side_effect=AssertionError):
            for track in self.tracks:
                similar.rebuild_for(
                    track, symmetric=False, index=self.index, blocks=blocks
                )
                if not made or made[-1] is not blocks.block:
                    made.append(blocks.block)
        self.assertSameRows(self.stored, want)
        self.assertEqual([len(b) for b in made], [20, 20, 20, 20, 10])

    def test_a_block_is_bounded_by_the_library_it_is_scored_against(self):
        with mock.patch.object(similar, "BLOCK_SCORES", 3 * self.COUNT):
            blocks = similar._Blocks(self.index)
            similar.rebuild_for(
                self.tracks[0], symmetric=False, index=self.index, blocks=blocks
            )
            self.assertEqual(blocks.block.shape, (3, self.COUNT))

    def test_a_track_added_during_the_run_is_a_neighbour_of_the_next_ones(self):
        index = self.build(self.COUNT - 1)
        blocks = similar._Blocks(index)
        late = self.tracks[-1]
        self.vectors[-1] = self.vectors[5] * 1.01
        similar.rebuild_for(self.tracks[4], symmetric=False, index=index, blocks=blocks)
        similar.rebuild_for(late, symmetric=False, index=index)  # the other worker
        for track in self.tracks[5:]:
            similar.rebuild_for(track, symmetric=False, index=index, blocks=blocks)
        got = dict(self.stored)
        del got[4]
        self.stored.clear()
        self.assertSameRows(got, self.one_by_one(index, self.tracks[5:]))
        self.assertIn(late.id, [n for n, _s in got[5]])

    def test_a_vector_extracted_again_during_the_run_is_the_one_scored(self):
        blocks = similar._Blocks(self.index)
        self.vectors[7] = self.vectors[8] * 1.0
        for track in self.tracks[:9]:
            similar.rebuild_for(track, symmetric=False, index=self.index, blocks=blocks)
        got = dict(self.stored)
        self.stored.clear()
        self.assertSameRows(got, self.one_by_one(self.index, self.tracks[:9]))


class BlasThreadsTestCase(unittest.TestCase):
    """numpy reads the setting once, when it is imported: the package sets it
    before that, and never over the operator's."""

    def blas_threads(self, module, **env):
        base = {k: v for k, v in os.environ.items() if k != "OPENBLAS_NUM_THREADS"}
        code = (
            f"import sys, {module}, os; "
            "print('numpy' in sys.modules, os.environ['OPENBLAS_NUM_THREADS'])"
        )
        return subprocess.run(
            [sys.executable, "-c", code], env={**base, **env}, check=True,
            capture_output=True, text=True, cwd=os.path.dirname(os.path.dirname(__file__)),
        ).stdout.split()

    def test_one_thread_unless_the_operator_says_otherwise(self):
        self.assertEqual(self.blas_threads("neezer"), ["False", "1"])
        self.assertEqual(self.blas_threads("neezer.similar")[1], "1")
        self.assertEqual(
            self.blas_threads("neezer.similar", OPENBLAS_NUM_THREADS="3")[1], "3"
        )


if __name__ == "__main__":
    unittest.main()
