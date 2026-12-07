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
import queue
import threading
import time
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
        import types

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


if __name__ == "__main__":
    unittest.main()
