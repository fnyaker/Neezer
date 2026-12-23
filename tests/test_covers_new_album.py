# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""An album announced but not out yet has its picture everywhere it is listed.

Read on the real service on 2026-12-22: a live album of 25 titles, two of them
out, answers ``cover: ""`` and four null sizes with its ``md5_image``. The watch
stored « no picture » for the release and never looked at it again, so « Nouveautés »
drew every title without one, except the two the library held.
"""

import unittest
from unittest import mock

from neezer import releases
from neezer.db import Artist, ArtistRelease, StarredArtist, User, now
from neezer.deezer import archive, ids

from .deezer_wire import TRACKS
from .test_deezer_requests import _WireCase

ARTIST, ALBUM = 700, 70000


class AnnouncedAlbumTestCase(_WireCase):
    def setUp(self):
        super().setUp()
        archive._no_art.clear()
        self.provider.dz
        artist = Artist.create(id=ids.artist_uuid(str(ARTIST)), name="Fav", deezer_id=str(ARTIST))
        StarredArtist.create(user=User.get(User.name == "alice"), starred=artist, date=now())
        self.wire.announced = {ALBUM}

    def watch(self):
        # The open services (MusicBrainz, ListenBrainz) are another network.
        with mock.patch("neezer.openartists.extend", lambda *_a, **_k: None):
            releases.run_once(self.app, force=True, stats={"pause": 0})

    def titles(self):
        tracks = self.client.get("/api/releases").json["tracks"]
        return [t for t in tracks if (t.get("release") or {}).get("deezer_id") == str(ALBUM)]

    def pictures(self, covers):
        """Every address given leads to a picture, whoever serves it."""
        for cover in covers:
            self.assertTrue(cover, covers)
            if cover.startswith("/api/"):
                answer = self.client.get(cover)
                self.assertIn(answer.status_code, (200, 302), cover)
                answer.close()

    def test_the_release_and_every_title_of_it_have_a_picture(self):
        self.watch()
        self.row(ALBUM * 100 + 3)  # two titles are out, and in the library
        self.row(ALBUM * 100 + 7)
        titles = self.titles()
        self.assertEqual(len(titles), TRACKS)
        self.assertEqual([t["title"] for t in titles if not t["album"]["cover"]], [])
        self.pictures([t["album"]["cover"] for t in titles])
        card = next(r for r in self.client.get("/api/releases").json["releases"]
                    if r["deezer_id"] == str(ALBUM))
        self.assertIn(f"{ALBUM:032x}", card["cover"])

    def test_a_row_stored_without_a_picture_heals(self):
        self.watch()
        ArtistRelease.update(cover=None).where(ArtistRelease.ref == str(ALBUM)).execute()
        # At once: the titles share ONE address, the server finds it once and keeps it.
        covers = {t["album"]["cover"] for t in self.titles()}
        self.assertEqual(len(covers), 1)
        with self.wire.measure() as m:
            self.pictures(covers)
            self.pictures(covers)
        self.assertEqual(m.labels["cdn.cover"], 1, m)
        self.assertLessEqual(m.labels["gw.song.getData"], 1, m)
        # And the next round of the watch writes the picture down.
        self.later()
        self.watch()
        row = ArtistRelease.get(ArtistRelease.ref == str(ALBUM))
        self.assertIn(f"{ALBUM:032x}", row.cover or "")

    def test_the_albums_page_gives_every_title_its_picture(self):
        for page in (f"/api/album/{ALBUM}", f"/api/album/{ALBUM}/on-deezer"):
            with self.subTest(page):
                body = self.client.get(page).json
                self.pictures([t["album"]["cover"] for t in body["tracks"]])

    def test_a_title_whose_answer_names_no_picture_takes_its_albums(self):
        real = self.wire.gw_track
        bare = ALBUM * 100 + 5
        self.wire.gw_track = lambda sid, **more: {
            **real(sid, **more), **({"ALB_PICTURE": ""} if int(sid) == bare else {})}
        body = self.client.get(f"/api/album/{ALBUM}").json
        self.pictures([t["album"]["cover"] for t in body["tracks"]])

    def test_the_search_shows_it_too(self):
        real = self.wire.api_album
        self.wire.announced = {int(real(a)["id"]) for a in range(100000, 1000000, 100)}
        self.wire.announced |= {a + i for a in list(self.wire.announced) for i in range(25)}
        albums = self.client.get("/api/search?q=zenith").json["albums"]
        self.assertTrue(albums)
        self.pictures([a["cover"] for a in albums])

    def test_a_failed_lookup_is_never_the_answer(self):
        self.watch()
        ArtistRelease.update(cover=None).where(ArtistRelease.ref == str(ALBUM)).execute()
        cover = self.titles()[0]["album"]["cover"]
        self.wire.down = True
        self.assertEqual(self.client.get(cover).status_code, 404)
        self.wire.down = False
        from deezerpy._circuit import breaker

        breaker.reset()
        self.pictures([cover])

    def test_an_album_without_a_picture_is_not_asked_for_at_every_paint(self):
        self.wire.no_art = {ALBUM}
        with self.wire.measure() as m:
            for _ in range(5):
                self.assertEqual(self.client.get(f"/api/cover/{ALBUM * 100 + 1}").status_code, 404)
        self.assertLessEqual(m.labels["gw.song.getData"], 1, m)


if __name__ == "__main__":
    unittest.main()
