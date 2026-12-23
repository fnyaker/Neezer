# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Stockage serveur » answers from kept numbers (``neezer/storagemeter.py``).

The owner's panel « never loaded one time in two »: the request walked the
archive. What is held here is a COUNT — files looked at on the request's own
thread — never a time: a CI disk is as fast as it wants to be.
"""

import json
import os
import shutil
import tempfile
import threading
import unittest
from contextlib import contextmanager
from datetime import timedelta
from unittest.mock import patch

from neezer import storagemeter
from neezer.db import Meta, Track, now
from neezer.deezer import cleanup, library

from .testbase import TestBase

FILES = 600


@contextmanager
def looked_at():
    """Every directory read and every stat(), by the thread that asked."""
    seen = {"request": 0, "behind": 0}
    me = threading.get_ident()

    def counting(real):
        def call(*a, **kw):
            seen["request" if threading.get_ident() == me else "behind"] += 1
            return real(*a, **kw)

        return call

    with patch.object(os, "scandir", counting(os.scandir)), patch.object(
        os.path, "getsize", counting(os.path.getsize)
    ):
        yield seen


class StorageMeterCase(TestBase):
    __with_webui__ = True

    def setUp(self):
        super().setUp()
        self.archive = tempfile.mkdtemp(prefix="ns-meter-")
        self.app = self._TestBase__app
        self.app.config["DEEZER"]["archive_dir"] = self.archive
        self.client = self.app.test_client()
        self.client.post("/api/login", json={"username": "alice", "password": "Alic3"})
        self.addCleanup(self._settle)

    def _settle(self):
        self.wait()
        shutil.rmtree(self.archive, ignore_errors=True)

    @staticmethod
    def wait():
        for t in threading.enumerate():
            if t.name == "archive-measure":
                t.join()

    def fill(self, count=FILES, size=10):
        for i in range(count):
            here = os.path.join(self.archive, f"artist {i // 20}")
            os.makedirs(here, exist_ok=True)
            with open(os.path.join(here, f"{i}.flac"), "wb") as f:
                f.write(b"x" * size)

    def get(self):
        rv = self.client.get("/api/storage")
        self.assertEqual(rv.status_code, 200)
        return rv.get_json()

    def test_the_request_reads_no_file(self):
        self.fill()
        with looked_at() as seen:
            self.get()
            self.wait()
        self.assertEqual(seen["request"], 0)
        self.assertGreaterEqual(seen["behind"], FILES // 20)
        body = self.get()
        self.assertEqual(body["archive_bytes"], FILES * 10)
        self.assertEqual(body["archive_files"], FILES)
        self.assertGreater(body["measured_at"], 0)
        self.assertFalse(body["measuring"])

    def test_a_disk_that_does_not_answer_never_holds_the_panel(self):
        """The walk is stuck on its first folder: the panel still answers, says
        it is measuring, and a second opening starts no second walk."""
        self.fill(40)
        go = threading.Event()
        self.addCleanup(go.set)
        real, walks = os.scandir, []

        def stuck(path="."):
            if str(path) == self.archive:
                walks.append(path)
                go.wait()
            return real(path)

        with patch.object(os, "scandir", stuck):
            first, second = self.get(), self.get()
            go.set()
            self.wait()
        for body in (first, second):
            self.assertTrue(body["measuring"])
            self.assertEqual(body["measured_at"], 0)
            self.assertGreater(body["disk_total"], 0)
        self.assertEqual(len(walks), 1)
        self.assertEqual(self.get()["archive_bytes"], 400)

    def test_an_old_measure_is_shown_while_it_is_refreshed(self):
        self.fill(20)
        self.get()
        self.wait()
        row = Meta[storagemeter.META_KEY]
        kept = json.loads(row.value)
        row.value = json.dumps({**kept, "at": kept["at"] - 2 * storagemeter.FRESH_SECONDS})
        row.save()
        self.fill(60)
        self.assertEqual(self.get()["archive_bytes"], 200)
        self.wait()
        self.assertEqual(self.get()["archive_bytes"], 600)

    def test_the_measure_of_another_folder_is_not_shown(self):
        self.fill(20)
        self.get()
        self.wait()
        self.assertIsNone(storagemeter.kept(self.archive + "-moved"))
        self.assertLessEqual(len(Meta[storagemeter.META_KEY].value), 256)

    def test_an_unmounted_disk_keeps_the_last_number(self):
        self.fill(20)
        self.get()
        self.wait()
        away = self.archive + "-away"
        os.rename(self.archive, away)
        try:
            storagemeter.refresh(self.archive)
            self.wait()
            self.assertEqual(storagemeter.kept(self.archive)["bytes"], 200)
        finally:
            os.rename(away, self.archive)

    def test_the_cleanup_preview_looks_only_at_what_it_lists(self):
        root = library.get_root_folder(self.archive)
        for i in range(300):
            track = library.upsert_track(
                {"SNG_ID": str(i + 1), "SNG_TITLE": f"T{i}", "ART_ID": "1", "ART_NAME": "A",
                 "ALB_ID": "1", "ALB_TITLE": "B", "DURATION": "10", "TRACK_NUMBER": str(i + 1)},
                root, "FLAC",
            )
            os.makedirs(os.path.dirname(track.path), exist_ok=True)
            with open(track.path, "wb") as f:
                f.write(b"x" * 100)
        Track.update(
            last_modification=1, last_play=now() - timedelta(days=900), bitrate=1000
        ).execute()
        for need in (0, 10**12):
            for order in ("oldest_play", "largest"):
                with self.subTest(need=need, order=order):
                    rules = {**cleanup.rules.load(self.app), "clean_on": True,
                             "clean_min_free_gb": 1, "clean_order": order}
                    with patch.object(cleanup.rules, "load", lambda _app: rules), patch.object(
                        cleanup, "deficit", lambda *_a: need
                    ), looked_at() as seen:
                        body = cleanup.preview(self.app)
                    self.assertEqual(seen["request"], 50)
                    self.assertEqual(body["eligible"], 300)
                    self.assertEqual(len(body["tracks"]), 50)
                    self.assertEqual(body["tracks"][0]["bytes"], 100)


if __name__ == "__main__":
    unittest.main()
