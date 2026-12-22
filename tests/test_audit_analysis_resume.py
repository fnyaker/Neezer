# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A restart resumes the library work it cut, never the work somebody stopped.

A stopped analysis (the button, or the end of the nightly window) keeps its
cursor on purpose, for the next run; the boot took any cursor for a cut run and
started the job again, by day and with no deadline."""

import json
import threading
import unittest
from unittest import mock

from neezer.db import Meta, Track
from neezer.deezer import analysis as ana
from neezer.deezer import embedding as emb
from neezer.deezer import library
from neezer.webui import analysis as wa
from neezer.webui import genre as wg

from .test_covers_store import _raw_track
from .test_detach_a import _AppCase


class _Gate:
    """The throttle: lets ``n`` tracks through, then says the job is over."""

    def __init__(self, n):
        self.left = n

    def wait(self):
        self.left -= 1
        return self.left >= 0

    def spent(self, _seconds):
        pass


class Cut(BaseException):
    """The process taken away."""


class ResumeTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        root = library.get_root_folder(self.archive)
        for n in range(1, 7):
            library.upsert_track(_raw_track(n, alb=n), root, "FLAC")
        Track.update(last_modification=1).execute()
        self.measured = []
        for target, name, value in (
            (ana, "PAGE_SIZE", 2),
            (ana, "ffmpeg_available", lambda: True),
            (ana, "analyze_track_verbose", self._measure),
            (emb, "why_unavailable", lambda: None),
            (emb, "session_error", lambda: None),
            (emb, "embed_file_verbose", self._embed),
            (emb, "save_embedding", lambda *a: True),
            (ana.os.path, "isfile", lambda p: True),
            (wa, "RESUME_DELAY", 0),
            (wg, "RESUME_DELAY", 0),
        ):
            patch = mock.patch.object(target, name, value)
            patch.start()
            self.addCleanup(patch.stop)
        self.cut_at = None

    def _count(self, what):
        self.measured.append(str(what))
        if self.cut_at is not None and len(self.measured) >= self.cut_at:
            raise Cut()

    def _measure(self, track, provider=None, force=False):
        self._count(track.id)
        return object(), None

    def _embed(self, path):
        self._count(path)
        return [0.0], None

    def resumed(self):
        """What a boot starts again: ``(analysis, embedding)``."""
        started, embedded = [], []
        with mock.patch.object(wa, "start_job", lambda app, **k: started.append(k["force"])), \
             mock.patch.object(wg, "_run_embed", lambda app, force: embedded.append(force)):
            wa.resume_if_interrupted(self.app)
            wg.resume_if_interrupted(self.app)
            for thread in threading.enumerate():
                if thread.name in ("analysis-resume", "genre-embed-resume"):
                    thread.join(15)
        wg._embed_job["running"] = False
        return started, embedded

    def test_a_stopped_analysis_waits_for_somebody_to_start_it(self):
        self.assertTrue(ana.backfill(workers=1, throttle=_Gate(3))["stopped"])
        self.assertIsNotNone(Meta.get_or_none(Meta.key == ana.ANALYSIS_CURSOR_KEY))
        self.assertEqual(self.resumed(), ([], []))
        # The button and the next window go on from the same place.
        self.measured.clear()
        ana.backfill(workers=1)
        self.assertEqual(len(self.measured), 4)

    def test_a_stopped_embedding_too(self):
        self.assertTrue(ana.backfill_embeddings(workers=1, throttle=_Gate(3))["stopped"])
        self.assertIsNotNone(Meta.get_or_none(Meta.key == ana.EMBED_CURSOR_KEY))
        self.assertEqual(self.resumed(), ([], []))

    def test_what_a_restart_cut_is_resumed(self):
        self.cut_at = 4
        with self.assertRaises(Cut):
            ana.backfill(workers=1, force=True)
        self.measured.clear()
        with self.assertRaises(Cut):
            ana.backfill_embeddings(workers=1)
        self.assertEqual(self.resumed(), ([True], [False]))

    def test_stopped_then_started_then_cut_is_resumed(self):
        ana.backfill(workers=1, throttle=_Gate(3))
        self.measured.clear()
        self.cut_at = 1  # before one more page is complete
        with self.assertRaises(Cut):
            ana.backfill(workers=1)
        self.assertEqual(self.resumed(), ([False], []))

    def test_a_cursor_of_the_version_before_is_still_one(self):
        ana.backfill(workers=1, throttle=_Gate(3))
        row = Meta.get(Meta.key == ana.ANALYSIS_CURSOR_KEY)
        state = json.loads(row.value)
        state.pop("stopped", None)
        Meta.update(value=json.dumps(state)).where(Meta.key == row.key).execute()
        self.assertEqual(self.resumed(), ([False], []))


if __name__ == "__main__":
    unittest.main()
