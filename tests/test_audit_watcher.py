# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The folder watcher keeps scanning.

Its queue thread ended on the first file that raised, and nothing restarted
it; a path whose delay elapsed while the thread was pruning was never woken
for; and removing a folder dropped the pending files of a sibling whose name
starts the same.
"""

import threading
import unittest
from unittest import mock

from neezer import watcher

WAIT = 10.0


class _Scanner:
    """What the queue asks of a scanner, recorded."""

    def __init__(self, box):
        self.box = box

    def scan_file(self, path):
        self.box["asked"].append(path)
        if path in self.box["broken"]:
            self.box["broken"].discard(path)
            self.box["raised"].set()
            raise RuntimeError("database is locked")
        self.box["scanned"].append(path)
        self.box["done"].set()

    def prune(self):
        self.box["pruned"].set()
        self.box["let_prune"].wait(WAIT)


class _Base(unittest.TestCase):
    DELAY = 0.2

    def setUp(self):
        self.box = {
            "asked": [],
            "scanned": [],
            "broken": set(),
            "raised": threading.Event(),
            "done": threading.Event(),
            "pruned": threading.Event(),
            "let_prune": threading.Event(),
        }
        self.box["let_prune"].set()
        for name, value in (
            ("Scanner", lambda: _Scanner(self.box)),
            ("open_connection", lambda *a, **k: None),
            ("close_connection", lambda *a, **k: None),
        ):
            patch = mock.patch.object(watcher, name, value)
            patch.start()
            self.addCleanup(patch.stop)
        self.queue = watcher.ScannerProcessingQueue(self.DELAY)
        self.queue.daemon = True
        self.queue.start()
        self.addCleanup(self._stop)

    def _stop(self):
        self.box["let_prune"].set()
        if self.queue.is_alive():
            self.queue.stop()
            self.queue.join(WAIT)


class WatcherQueueTestCase(_Base):
    def test_a_file_that_raises_does_not_end_the_watching(self):
        self.box["broken"].add("/music/bad.mp3")
        self.queue.put("/music/bad.mp3", watcher.OP_SCAN)
        self.assertTrue(self.box["raised"].wait(WAIT), "the bad file was never tried")
        self.queue.put("/music/good.mp3", watcher.OP_SCAN)
        self.assertTrue(self.box["done"].wait(WAIT), "nothing is scanned any more")
        self.assertEqual(self.box["scanned"], ["/music/good.mp3"])
        self.assertTrue(self.queue.is_alive())

    def test_a_path_due_while_the_thread_prunes_is_still_scanned(self):
        self.box["let_prune"].clear()
        self.queue.put("/music/a.mp3", watcher.OP_SCAN)
        self.assertTrue(self.box["pruned"].wait(WAIT), "the first pass never pruned")
        self.box["done"].clear()
        self.queue.put("/music/b.mp3", watcher.OP_SCAN)
        # The debounce is a clock by nature: let b's delay elapse while the
        # thread is busy pruning, which is exactly when the wake-up was lost.
        self.assertFalse(self.box["done"].wait(self.DELAY * 3))
        self.box["let_prune"].set()
        self.assertTrue(self.box["done"].wait(WAIT), "b.mp3 was left in the queue")
        self.assertEqual(self.box["scanned"], ["/music/a.mp3", "/music/b.mp3"])
        self.assertEqual(self.queue.pending, 0)


class UnscheduleTestCase(_Base):
    DELAY = 3600  # nothing is processed: the test reads the queue

    def test_removing_a_folder_keeps_its_siblings_files(self):
        for path in (
            "/music/rock/a.mp3",
            "/music/rock/sub/b.mp3",
            "/music/rock2/c.mp3",
            "/music/rockabilly.mp3",
        ):
            self.queue.put(path, watcher.OP_SCAN)
        self.assertEqual(self.queue.pending, 4)
        self.queue.unschedule_paths("/music/rock")
        self.assertEqual(self.queue.pending, 2)
        self.queue.unschedule_paths("/music/rock2/")
        self.assertEqual(self.queue.pending, 1)


if __name__ == "__main__":
    unittest.main()
