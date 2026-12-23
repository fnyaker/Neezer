# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The Explorer's genre tiles wear a real sleeve, each its own.

They all showed the pattern of a missing cover (reported 2026-12-22).
"""

import os
import unittest
from datetime import datetime, timedelta

from neezer import dislikes, genrepicture, listening
from neezer.db import Album, Artist, Track, TrackAnalysis

from .test_discover import _Library, count_statements

SINCE = datetime(2026, 1, 1)


class GenrePictures(_Library):
    def setUp(self):
        super().setUp()
        self._n = 0
        genrepicture.forget()
        self.addCleanup(genrepicture.forget)

    def album(self, artist, style, n=6, art=True, day=0, owner=None, other=None):
        who = Artist.get_or_none(Artist.name == artist) or Artist.create(name=artist)
        self._n += 1
        album = Album.create(name=f"{artist} {self._n}", artist=who,
                             cover_md5=f"{self._n:032x}" if art else None)
        for i in range(n):
            t = Track.create(
                disc=1, number=i + 1, title=f"{artist} {self._n}-{i}", duration=200, has_art=False,
                album=album, artist=who, bitrate=0, owner=owner,
                path=os.path.join(self.archive, f"gp-{self._n}-{i}.flac"),
                last_modification=1, root_folder=self.root, folder=self.root,
                created=SINCE + timedelta(days=day),
            )
            TrackAnalysis.create(track=t, style=other if other and i % 2 else style,
                                 style_confidence=0.9, version=5)
        return album

    def test_each_genre_gets_its_own_and_an_empty_one_none(self):
        """The narrow genre chooses first: its only album is also House's best."""
        shared = self.album("Un", "Techno")
        house = self.album("Un", "House")
        got = genrepicture.choose(["House", "Techno", "Rock"])
        self.assertEqual(got, {"Techno": shared.id, "House": house.id})
        # One album for two genres: only one of them shows it.
        genrepicture.forget()
        Album.delete().where(Album.id == house.id)
        both = genrepicture.choose(["House", "Électronique", "Techno"])
        self.assertEqual(len(set(both.values())), len(both))

    def test_the_album_that_is_that_genre_wins_over_a_mixed_one(self):
        self.album("Mélange", "Techno", n=6, other="Rock", day=0)
        pure = self.album("Pur", "Techno", n=3, day=9)
        self.assertEqual(genrepicture.choose(["Techno"])["Techno"], pure.id)

    def test_an_album_without_a_sleeve_or_somebodys_upload_is_never_one(self):
        self.album("Sans pochette", "Techno", art=False)
        self.album("Privé", "Techno", owner=self.user)
        self.assertEqual(genrepicture.choose(["Techno"]), {})

    def test_the_picture_stays_when_the_library_grows(self):
        first = self.album("Ancien", "Techno", n=24, day=0)
        self.assertEqual(genrepicture.choose(["Techno"])["Techno"], first.id)
        for i in range(5):
            self.album("Ancien", "Techno", n=12, day=10 + i)
            self.album(f"Neuf {i}", "Techno", n=30, day=10 + i)
        genrepicture.forget()
        self.assertEqual(genrepicture.choose(["Techno"])["Techno"], first.id)

    def test_the_route_draws_a_sleeve_and_never_a_disliked_artist(self):
        a, b = self.album("Aimé", "Techno", n=24), self.album("Autre", "Techno", day=3)
        for t in a.tracks:
            listening.record(self.user, t, 200)
        rows = self.client.get("/api/explorer/styles").json["styles"]
        techno = next(r for r in rows if r["name"] == "Techno")
        self.assertEqual(techno["picture"], f"/api/cover/{a.id}")
        dislikes.set_artist_disliked(self.user, True, artist=a.artist)
        self.assertEqual(
            genrepicture.choose(["Techno"], dislikes.artist_identity(self.user).rows),
            {"Techno": b.id},
        )

    def test_one_statement_a_day_and_none_for_the_next_screens(self):
        self.album("Un", "Techno")
        genrepicture.choose(["Rock"])  # the tree is read
        genrepicture.forget()
        first = count_statements(lambda: genrepicture.choose(["Techno"]))
        again = count_statements(lambda: genrepicture.choose(["Techno", "House"]))
        self.assertLessEqual(first, 2)  # the ranking, and the tree's own version check
        self.assertLessEqual(again, 1)


if __name__ == "__main__":
    unittest.main()
