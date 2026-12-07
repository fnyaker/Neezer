# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: LRCLIB answering nonsense never raises, and a miss is not asked twice."""

import os
import shutil
import tempfile

from neezer.deezer import library, lyrics

from .test_deezer import raw_track
from .test_deezer_lyrics import FakeResp, FakeSession
from .testbase import TestBase


class LrclibShapeTestCase(TestBase):
    def test_an_answer_of_the_wrong_shape_is_not_an_exception(self):
        shapes = (
            {"get": FakeResp(200, ["a", "list"])},
            {"get": FakeResp(200, "a string")},
            {"get": FakeResp(404, None), "search": FakeResp(200, {"not": "a list"})},
            {"get": FakeResp(404, None), "search": FakeResp(200, ["not a dict"])},
            {"get": FakeResp(404, None), "search": FakeResp(200, [{"duration": "long"}])},
        )
        for routes in shapes:
            with self.subTest(routes=sorted(routes)):
                found, answered = lyrics._fetch("Creep", "Radiohead", "Pablo Honey", 239, FakeSession(routes))
                self.assertIsNone(found)
                self.assertFalse(answered, "nonsense was taken for LRCLIB's answer")


class TriedOnceTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.archive_dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.archive_dir, True)
        root = library.get_root_folder(self.archive_dir)
        self.track = library.upsert_track(raw_track(1), root, "FLAC")
        os.makedirs(os.path.dirname(self.track.path), exist_ok=True)
        with open(self.track.path, "wb") as fh:
            fh.write(b"\x00")

    def test_a_miss_is_not_asked_again(self):
        miss = {"get": FakeResp(404, None), "search": FakeResp(200, [])}
        first = FakeSession(miss)
        self.assertIsNone(lyrics.ensure_lyrics(None, self.track, session=first, embed=False))
        self.assertTrue(first.calls)
        self.assertTrue(lyrics.lyrics_tried(self.track))
        again = FakeSession(miss)
        self.assertIsNone(lyrics.ensure_lyrics(None, self.track, session=again, embed=False))
        self.assertEqual(again.calls, [], "LRCLIB was asked again about a track it had no lyrics for")
        # Asked for explicitly, it is searched again.
        forced = FakeSession(miss)
        lyrics.ensure_lyrics(None, self.track, session=forced, overwrite=True, embed=False)
        self.assertTrue(forced.calls)
