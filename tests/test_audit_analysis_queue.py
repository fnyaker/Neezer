# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The background analysis queue, and a verdict re-decided from an old row."""

import shutil
import tempfile
import threading
import time
import unittest
from types import SimpleNamespace as NS
from unittest import mock

from neezer.db import TrackAnalysis, now
from neezer.deezer import analysis as ana
from neezer.deezer import library

from .test_deezer_stream import gw_info
from .testbase import TestBase


def _wait(cond, timeout=60.0):
    end = time.monotonic() + timeout
    while not cond():
        if time.monotonic() > end:
            return False
        time.sleep(0.01)
    return True


class QueueTestCase(unittest.TestCase):
    def setUp(self):
        self.gate = threading.Event()
        self.done = []

        def slow(track, provider=None):
            self.gate.wait(60)
            self.done.append(track.id)

        for target, value in (("analyze_track", slow), ("ffmpeg_available", lambda: True),
                              # An app another test left behind would refuse the queue.
                              ("_under_test", lambda: False)):
            p = mock.patch.object(ana, target, value)
            p.start()
            self.addCleanup(p.stop)
        self.addCleanup(lambda: _wait(lambda: not ana._inflight))
        self.addCleanup(self.gate.set)

    def test_a_library_of_archives_is_one_thread_not_one_each(self):
        before = threading.active_count()
        for i in range(300):
            ana.queue_analysis(NS(id=f"t{i}"))
        # Counted, not timed: 300 queued tracks, one of them being measured.
        self.assertLessEqual(threading.active_count() - before, 1)
        with ana._inflight_lock:
            self.assertEqual(len(ana._inflight), 300)
        self.gate.set()
        self.assertTrue(_wait(lambda: len(self.done) == 300))
        self.assertEqual(self.done, [f"t{i}" for i in range(300)])  # oldest first
        self.assertTrue(_wait(lambda: not ana._inflight))
        # The worker is gone once there is nothing left, and comes back on demand.
        self.assertTrue(_wait(lambda: ana._worker is None))
        ana.queue_analysis(NS(id="late"))
        self.assertTrue(_wait(lambda: self.done[-1:] == ["late"]))

    def test_the_queue_is_bounded(self):
        with mock.patch.object(ana, "QUEUE_MAX", 5):
            for i in range(50):
                ana.queue_analysis(NS(id=f"b{i}"))
            with ana._inflight_lock:
                # 5 waiting, and the one the worker may already have taken.
                self.assertLessEqual(len(ana._inflight), 6)
        self.gate.set()
        self.assertTrue(_wait(lambda: not ana._inflight))

    def test_a_worker_that_cannot_start_leaves_nothing_in_flight(self):
        with mock.patch.object(
            threading.Thread, "start", side_effect=RuntimeError("can't start new thread")
        ):
            ana.queue_analysis(NS(id="nostart"))
        with ana._inflight_lock:
            self.assertNotIn("nostart", ana._inflight)
            self.assertNotIn("nostart", ana._pending)
        # And the next one is not refused as "already running".
        self.gate.set()
        ana.queue_analysis(NS(id="nostart"))
        self.assertTrue(_wait(lambda: self.done == ["nostart"]))


class RedecideTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        root = library.get_root_folder(self.dir)
        self.track = library.upsert_track(gw_info("1"), root, "FLAC")
        TrackAnalysis.create(
            track=self.track, analyzed=now(), version=1, bpm=100.0,
            style="techno", style_confidence=0.5, archetype="pulse", data="{}",
        )
        self.verdict = {"style": "house", "conf": 0.9, "arch": "wave", "weights": {},
                        "source": "heuristic", "model": None, "level": None}
        p = mock.patch.object(ana, "_stored_features", lambda row, data: {"x": 1})
        p.start()
        self.addCleanup(p.stop)

    def _row(self):
        return TrackAnalysis.get(TrackAnalysis.track == self.track)

    def test_only_the_verdict_is_written(self):
        row = self._row()
        # Something else wrote a measure column without touching `analyzed`.
        TrackAnalysis.update(bpm=128.0).where(TrackAnalysis.track == self.track).execute()
        with mock.patch.object(ana, "_decide_style", lambda t, f, v: self.verdict):
            self.assertTrue(ana.redecide(row, vec=None, head_id="h"))
        got = self._row()
        self.assertEqual((got.style, got.archetype, got.decided_head), ("house", "wave", "h"))
        self.assertEqual(got.bpm, 128.0)

    def test_a_row_measured_again_meanwhile_is_left_alone(self):
        row = self._row()

        def decide(track, feats, vec):
            # The track is re-measured while this page is being re-decided.
            TrackAnalysis.update(
                analyzed=row.analyzed.replace(year=row.analyzed.year + 1), version=2,
                bpm=140.0, style="trance", data='{"new":1}',
            ).where(TrackAnalysis.track == self.track).execute()
            return self.verdict

        with mock.patch.object(ana, "_decide_style", decide):
            self.assertFalse(ana.redecide(row, vec=None, head_id="h"))
        got = self._row()
        self.assertEqual((got.version, got.bpm, got.style, got.data),
                         (2, 140.0, "trance", '{"new":1}'))


if __name__ == "__main__":
    unittest.main()
