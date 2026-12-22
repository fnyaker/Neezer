# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A library job that dies says so, with its cause.

A row that fails was recorded; the run itself failing (the database going away
between two pages, the connection refused at the start) left no cause, and a job
marked running before its thread started stayed « running » for ever."""

import threading
import unittest
from unittest import mock

from peewee import OperationalError

from neezer import libjob, similar, trackcredits
from neezer.db import Album, Artist, Meta, Track
from neezer.deezer import coverstore, diskmigrate, library
from neezer.enrich import backfill

from .test_detach_a import _AppCase

GONE = OperationalError("the database went away")
CAUSE = "OperationalError: the database went away"


class CrashTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        root = library.get_root_folder(self.archive)
        artist = Artist.create(name="A")
        album = Album.create(name="B", artist=artist)
        for n in range(3):
            Track.create(
                title=f"T{n}", artist=artist, album=album, path=f"{self.archive}/{n}.flac",
                root_folder=root, folder=root, disc=1, number=n, duration=1, has_art=False,
                bitrate=1, last_modification=1,
            )

    def assertCrashed(self, snap):
        self.assertFalse(snap["running"])
        self.assertFalse(snap["finished"])
        self.assertEqual(snap["error"], CAUSE)

    def test_the_run_keeps_its_cause_and_its_cursor(self):
        seen = []

        def page_done(_rows):
            if len(seen) == 2:
                raise GONE

        job = libjob.LibraryJob(
            "t", Track.select(), lambda t: seen.append(t.id), cursor_key="test_crash",
            page_size=1, page_done=page_done,
        )
        with self.assertRaises(OperationalError):
            job.run()
        self.assertCrashed(job.snapshot())
        self.assertIsNotNone(Meta.get_or_none(Meta.key == "test_crash"))
        again = libjob.LibraryJob(
            "t", Track.select(), lambda t: seen.append(t.id), cursor_key="test_crash"
        ).run()
        self.assertEqual((again["done"], again["error"], again["finished"]), (2, None, True))

    def _refused(self, module):
        """No connection for the job's thread."""
        name = "neezer.db.open_connection"
        if hasattr(module, "open_connection"):
            name = f"{module.__name__}.open_connection"
        return mock.patch(name, side_effect=GONE)

    def test_a_job_whose_thread_never_got_to_the_library(self):
        app = self.app
        for module in (diskmigrate, coverstore, trackcredits, similar, backfill):
            with self.subTest(module.__name__), self._refused(module):
                if module in (similar, backfill):
                    job = (similar.rebuild_job if module is similar else module.make_job)()
                    job._stats["running"] = True  # as the route does
                    run = similar.run_rebuild if module is similar else backfill.run
                    try:
                        run(app, job)
                    except OperationalError:
                        self.fail("the thread died of it")
                    self.assertCrashed(job.snapshot())
                    continue
                self.assertTrue(module.start(app))
                job = module._job
                job = getattr(job, "job", job)
                for thread in threading.enumerate():
                    if thread.name in ("disk-migrate", "covers-store", "credits-backfill"):
                        thread.join(15)
                self.assertCrashed(job.snapshot())

    def test_a_resumed_job_too(self):
        job = libjob.LibraryJob(
            "t", Track.select(), lambda t: None, cursor_key="test_crash", page_size=1
        )
        job.run(limit=1)
        with mock.patch.object(libjob.LibraryJob, "_checkpoint_write", side_effect=GONE):
            (job,) = libjob.resume_if_interrupted(
                self.app,
                {"k": lambda: libjob.LibraryJob("t", Track.select(), lambda t: None, cursor_key="test_crash")},
            )
            for thread in threading.enumerate():
                if thread.name == "job-t":
                    thread.join(15)
        self.assertCrashed(job.snapshot())


if __name__ == "__main__":
    unittest.main()
