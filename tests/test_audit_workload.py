# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: the foreground marker for every first play, and the next-track
prefetch standing down for a tapped track.

``workload.foreground()`` had one caller (the Subsonic route), so the web and
native players' cold first play never made a background download wait. The
helper tested here is what their routes enter; ``background=True`` is the same
route taken by a prefetch, which must mark nothing.
"""

import threading
import time
import unittest
from unittest import mock

from neezer.deezer import prefetch, workload

WAIT = 10.0


class ForegroundHelperTestCase(unittest.TestCase):
    def test_a_persons_request_marks_the_foreground(self):
        self.assertFalse(workload.foreground_busy())
        with workload.foreground(background=False):
            self.assertTrue(workload.foreground_busy())
        self.assertFalse(workload.foreground_busy())

    def test_a_background_request_marks_nothing(self):
        with workload.foreground(background=True):
            self.assertFalse(workload.foreground_busy(), "a prefetch held the machine as a person")
            with mock.patch.object(workload._fg_cond, "wait") as wait:
                workload.quiet_wait(5.0)
            wait.assert_not_called()
        self.assertFalse(workload.foreground_busy())

    def test_a_background_block_inside_a_persons_one_releases_nothing(self):
        with workload.foreground():
            with workload.foreground(background=True):
                pass
            self.assertTrue(workload.foreground_busy())
        self.assertFalse(workload.foreground_busy())

    def test_an_exception_releases_it(self):
        with self.assertRaises(RuntimeError):
            with workload.foreground(background=False):
                raise RuntimeError("the download failed")
        self.assertFalse(workload.foreground_busy())


class NextTrackYieldsTestCase(unittest.TestCase):
    """The real ``_worker`` (the queue ``enqueue`` feeds), archiving recorded."""

    def setUp(self):
        self.calls = []
        self.cond = threading.Condition()
        test = self

        class Row:
            deezer_id = "next"
            path = "/nonexistent/next.flac"
            id = "tid"

        class Rows:
            def __getitem__(self, key):
                return Row()

        def ensure_archived(provider, track):
            with test.cond:
                test.calls.append(track.id)
                test.cond.notify_all()

        for target, fake in (
            ("neezer.deezer.archive.ensure_archived", ensure_archived),
            ("neezer.db.Track", Rows()),
        ):
            p = mock.patch(target, fake)
            p.start()
            self.addCleanup(p.stop)
        p = mock.patch.object(prefetch, "renice", lambda delta=10: None)
        p.start()
        self.addCleanup(p.stop)
        self.row = Row()

    def _prefetcher(self):
        pf = prefetch.DeezerPrefetcher(provider=object(), workers=1, dl_workers=1)

        def stop():
            pf._queue.put(None)
            pf._dl_queue.put((99, 10**9, None))

        self.addCleanup(stop)
        return pf

    def _until_called(self, within):
        deadline = time.monotonic() + within
        with self.cond:
            while not self.calls:
                left = deadline - time.monotonic()
                if left <= 0:
                    return False
                self.cond.wait(min(left, 0.05))
        return True

    def test_the_next_track_waits_for_the_tapped_one(self):
        pf = self._prefetcher()
        release = threading.Event()
        entered = threading.Event()

        def person_waiting():
            with workload.foreground():
                entered.set()
                release.wait(WAIT)

        t = threading.Thread(target=person_waiting)
        t.start()
        try:
            self.assertTrue(entered.wait(WAIT))
            with mock.patch.object(prefetch, "_NEXT_YIELD_S", WAIT, create=True):
                pf.enqueue(self.row)
                time.sleep(0.4)
                self.assertEqual(
                    self.calls, [], "the next track's download started next to the tapped one"
                )
                release.set()
                t.join(WAIT)
                self.assertTrue(self._until_called(WAIT), "the next track never downloaded")
        finally:
            release.set()
            t.join(WAIT)

    def test_the_wait_is_short_and_bounded(self):
        """A wedged foreground download must not cost the next track."""
        self.assertLessEqual(prefetch._NEXT_YIELD_S, 2.0)
        pf = self._prefetcher()
        with mock.patch.object(prefetch, "_NEXT_YIELD_S", 0.2):
            with workload.foreground():
                pf.enqueue(self.row)
                self.assertTrue(self._until_called(WAIT), "the next track waited for ever")

    def test_bulk_work_never_delays_the_next_track(self):
        """Nobody waiting: a BULK download in flight is not a reason to wait."""
        gate = threading.Event()
        started = threading.Event()

        def slow_bulk(provider, did):
            started.set()
            gate.wait(WAIT)
            raise RuntimeError("stop here")

        with mock.patch("neezer.deezer.archive.import_track", slow_bulk), mock.patch(
            "neezer.deezer.archive.find_local_track", lambda did: None
        ), mock.patch.object(prefetch, "_NEXT_YIELD_S", 6 * WAIT):
            # Yielding to the bulk download would now last six times the wait.
            # Made in here: the workers bind `import_track` as they start.
            pf = self._prefetcher()
            pf.download_ids(["bulk"], workload.Priority.BULK)
            try:
                self.assertTrue(started.wait(WAIT))
                pf.enqueue(self.row)
                self.assertTrue(self._until_called(WAIT), "bulk work delayed the next track")
            finally:
                gate.set()


if __name__ == "__main__":
    unittest.main()
