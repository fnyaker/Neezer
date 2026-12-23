# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Donner un genre » reads one vector, not the library's (``deezer/prototypes.py``).

The owner: « the genre panel of the track being played takes ages, for every
track, as if the model ran again each time ». The request read every tagged
track's vector whenever the last reading was five seconds old. Files are counted
here, on the request's thread and behind it; no time is asserted.
"""

import os
import shutil
import tempfile
import threading
import unittest
from unittest.mock import patch

from neezer.db import GenreTag, TrackAnalysis, TrackTag
from neezer.deezer import embedding as emb
from neezer.deezer import genre as gen
from neezer.deezer import library, prototypes

from .testbase import TestBase

TRACKS = 240
GENRES = 8


class PrototypesTestCase(TestBase):
    __with_webui__ = True

    def setUp(self):
        super().setUp()
        self.archive = tempfile.mkdtemp(prefix="ns-proto-")
        self.addCleanup(shutil.rmtree, self.archive, ignore_errors=True)
        self.app = self._TestBase__app
        self.app.config["DEEZER"]["archive_dir"] = self.archive
        self.client.post("/api/login", json={"username": "alice", "password": "Alic3"})
        self.restart()
        root = library.get_root_folder(self.archive)
        gen.seed_default_tags()
        self.tags = list(GenreTag.select().order_by(GenreTag.id).limit(GENRES))
        self.tracks = []
        # One transaction: 720 commits were most of this file's 68 s.
        with GenreTag._meta.database.atomic():
            for i in range(TRACKS):
                track = library.upsert_track(
                    {"SNG_ID": str(i + 1), "SNG_TITLE": f"T{i}", "ART_ID": "1", "ART_NAME": "A",
                     "ALB_ID": "1", "ALB_TITLE": "B", "DURATION": "10", "TRACK_NUMBER": str(i + 1)},
                    root, "FLAC",
                )
                os.makedirs(os.path.dirname(emb.sidecar_path(track)), exist_ok=True)
                self.vector(track, i % GENRES)
                TrackAnalysis.create(track=track, embed_version=emb.EMBED_VERSION)
                TrackTag.create(track=track, tag=self.tags[i % GENRES])
                self.tracks.append(track)
        # Popped: left there, it was the « current app » of the worker's next tests.
        context = self.app.app_context()
        context.push()
        self.addCleanup(context.pop)

    @staticmethod
    def vector(track, axis):
        vec = [0.0] * emb.EMBED_DIM
        vec[axis] = 1.0
        assert emb.save_embedding(track, vec)

    @staticmethod
    def restart():
        """What a new process starts with: nothing in memory."""
        prototypes._genres.clear()
        prototypes._touched.clear()
        prototypes._loaded_from = None
        prototypes._view.update(at=0.0, data=None, matrix=None)

    @staticmethod
    def wait():
        for t in threading.enumerate():
            if t.name == "genre-prototypes":
                t.join()

    def open(self, track):
        """The sheet's answer, and the vectors read: (by the request, behind)."""
        me, seen, real = threading.get_ident(), [0, 0], emb.load_embedding

        def counting(t):
            seen[threading.get_ident() != me] += 1
            return real(t)

        with patch.object(emb, "load_embedding", counting):
            body = self.client.get(f"/api/genre/track/{track.id}").get_json()
            self.wait()
        return body, seen

    def later(self):
        """More than the old table's five seconds have gone by."""
        prototypes._view["at"] = 0.0

    def test_no_opening_reads_the_library(self):
        _body, seen = self.open(self.tracks[0])
        self.assertEqual(seen, [1, TRACKS])  # the very first: read behind
        for i in (0, 1, 5):
            self.later()
            body, seen = self.open(self.tracks[i])
            self.assertEqual(seen, [1, 0])
            self.assertEqual(body["scores"][0][0], self.tags[i].name)

    def test_a_restart_reads_nothing_again(self):
        gen.centroids()
        self.restart()
        body, seen = self.open(self.tracks[3])
        self.assertEqual(seen, [1, 0])
        self.assertEqual(body["scores"][0][0], self.tags[3].name)

    def test_one_tag_moves_one_genre(self):
        before = gen.centroids()
        moved = self.tracks[0]
        self.client.post("/api/genre/label", json={"track": str(moved.id), "tag": self.tags[1].id})
        _body, seen = self.open(moved)
        self.assertEqual(seen, [1 + 2 * (TRACKS // GENRES), 0])  # the left and the joined genre
        after = gen.centroids()
        self.assertEqual(after[self.tags[0].name]["n"], TRACKS // GENRES - 1)
        self.assertEqual(after[self.tags[1].name]["n"], TRACKS // GENRES + 1)
        self.assertGreater(after[self.tags[1].name]["centroid"][0], 0.0)
        self.assertEqual(before[self.tags[2].name], after[self.tags[2].name])

    def test_a_vector_written_again_is_read_again(self):
        gen.centroids()
        for i in range(0, TRACKS, GENRES):
            self.vector(self.tracks[i], 100)
        self.assertAlmostEqual(gen.centroids()[self.tags[0].name]["centroid"][100], 1.0)

    def test_a_deleted_genre_leaves_the_table(self):
        gen.centroids()
        self.client.delete(f"/api/genre/tags/{self.tags[4].id}")
        self.assertNotIn(self.tags[4].name, gen.centroids())

    def test_without_numpy_the_table_is_the_same(self):
        want = gen.centroids()
        self.restart()
        os.remove(prototypes._file())
        with patch.dict("sys.modules", {"numpy": None}):
            got = gen.centroids()
        self.assertEqual({k: v["n"] for k, v in got.items()}, {k: v["n"] for k, v in want.items()})
        for name in want:
            for a, b in zip(got[name]["centroid"], want[name]["centroid"]):
                self.assertAlmostEqual(a, b)

    def test_a_broken_copy_is_read_over(self):
        gen.centroids()
        with open(prototypes._file(), "w") as fp:
            fp.write("{ not json")
        self.restart()
        self.assertEqual(len(gen.centroids()), GENRES)


if __name__ == "__main__":
    unittest.main()
