# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""``/api/search`` nudged by the caller's own listening (neezer/search_affinity.py):
light by default (a close neighbour is passed, the first place never), strong
with ``bias=car``; nothing added or removed; three statements a profile,
cached."""

import datetime
import os
import shutil
import tempfile
import unittest

from neezer import search_affinity
from neezer.config import DefaultConfig
from neezer.db import ListenEvent, StarredArtist, User, now, release_database
from neezer.managers.user import UserManager
from neezer.web import create_application

from .test_deezer import count_statements

RAM = {"id": 1, "name": "Ram"}
RAMONES = {"id": 2, "name": "Ramones"}
RAMMSTEIN = {"id": 500, "name": "Rammstein"}
RAMZI = {"id": 3, "name": "Ramzi"}
RAMIN = {"id": 4, "name": "Ramin"}


def _track(i, artist, title="Song"):
    return {"id": i, "title": title, "duration": 200, "artist": dict(artist),
            "album": {"id": 1000 + i, "title": "A"}}


class Api:
    artists = []
    tracks = []

    def search(self, query, limit=25, **kw):
        return {"data": list(Api.tracks)}

    def search_album(self, query, limit=25, **kw):
        return {"data": []}

    def search_artist(self, query, limit=25, **kw):
        return {"data": list(Api.artists)}

    def search_playlist(self, query, limit=25, **kw):
        return {"data": []}

    def search_podcast(self, query, limit=25, **kw):
        return {"data": []}


class Dz:
    def __init__(self):
        self.api = Api()
        self.gw = None
        self.current_user = {"id": 42, "name": "tester"}


class SearchAffinityTest(unittest.TestCase):
    def setUp(self):
        search_affinity.clear()
        self.db = tempfile.mkstemp()
        self.dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()
        db_path, cache = self.db[1], self.dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(self.WEBAPP, cache_dir=cache, mount_webui=True,
                                   mount_api=True)

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)
        UserManager.add("bob", "B0b", admin=False)
        from neezer.deezer.provider import DeezerProvider

        provider = DeezerProvider("arl", self.archive, "FLAC")
        provider._dz = Dz()
        self.app.deezer = provider
        self.app.config["DEEZER"]["archive_dir"] = self.archive
        self.client = self.app.test_client()
        self.client.post("/api/login", json={"username": "alice", "password": "Alic3"})

    def tearDown(self):
        search_affinity.clear()
        release_database()
        shutil.rmtree(self.dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.db[0])
        os.remove(self.db[1])

    def _listens(self, artist, n, username="alice", days_ago=3):
        """``n`` full listens of one title of ``artist`` by ``username``."""
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        t = library.upsert_track(
            {"SNG_ID": str(9000 + artist["id"]), "SNG_TITLE": "Heard",
             "ART_ID": str(artist["id"]), "ART_NAME": artist["name"],
             "ALB_ID": str(8000 + artist["id"]), "ALB_TITLE": "Heard Album",
             "DURATION": "200", "TRACK_NUMBER": "1", "DISK_NUMBER": "1"},
            root,
        )
        user = User.get(User.name == username)
        at = now() - datetime.timedelta(days=days_ago)
        for k in range(n):
            ListenEvent.create(user=user, track=t, at=at - datetime.timedelta(hours=k),
                               listened=200, outcome=1)
        return t

    def _artists(self, query="ram", bias=None):
        url = "/api/search?q=" + query + ("&bias=" + bias if bias else "")
        names = [a["name"] for a in self.client.get(url).get_json()["artists"]]
        search_affinity.clear()
        return names

    def test_a_close_listened_artist_rises_lightly_and_strongly_in_car(self):
        self._listens(RAMMSTEIN, 12)
        Api.artists = [RAM, RAMONES, RAMMSTEIN, RAMZI, RAMIN]
        upstream = ["Ram", "Ramones", "Rammstein", "Ramzi", "Ramin"]
        # Light: passes ONE close neighbour, never the first place.
        self.assertEqual(self._artists(), ["Ram", "Rammstein", "Ramones", "Ramzi", "Ramin"])
        # Car: first.
        self.assertEqual(self._artists(bias="car"),
                         ["Rammstein", "Ram", "Ramones", "Ramzi", "Ramin"])
        # An unknown bias is the light one; another person sees Deezer's order.
        self.assertEqual(self._artists(bias="what")[1], "Rammstein")
        self.client.post("/api/logout")
        self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
        self.assertEqual(self._artists(), upstream)
        self.assertEqual(self._artists(bias="car"), upstream)

    def test_an_exact_match_never_heard_stays_first_in_light_mode(self):
        self._listens(RAMMSTEIN, 40)
        Api.artists = [RAM, RAMMSTEIN, RAMONES]
        self.assertEqual(self._artists(), ["Ram", "Rammstein", "Ramones"])
        self.assertEqual(self._artists(bias="car"), ["Rammstein", "Ram", "Ramones"])

    def test_far_down_light_moves_less_than_car(self):
        self._listens(RAMMSTEIN, 12)
        others = [{"id": 100 + i, "name": f"Ram {i}"} for i in range(9)]
        Api.artists = others + [RAMMSTEIN]  # Deezer puts it tenth
        light = self._artists().index("Rammstein")
        car = self._artists(bias="car").index("Rammstein")
        self.assertLess(light, 9)
        self.assertGreater(light, car)
        self.assertGreater(light, 1)  # light never takes the top two from here
        self.assertLessEqual(car, 1)
        # Never filtered, never added.
        self.assertEqual(sorted(self._artists(bias="car")),
                         sorted(a["name"] for a in Api.artists))

    def test_tracks_follow_their_artist_and_a_like_counts(self):
        user = User.get(User.name == "alice")
        heard = self._listens(RAMONES, 0)  # the row only, never heard
        StarredArtist.create(user=user, starred=heard.artist)
        Api.artists = []
        Api.tracks = [_track(1, RAM), _track(2, RAMZI), _track(4, RAMIN), _track(3, RAMONES)]
        got = self.client.get("/api/search?q=ram").get_json()["tracks"]
        # A like (0.7) passes one close neighbour, fourth to third.
        self.assertEqual([t["deezer_id"] for t in got], ["1", "2", "3", "4"])
        search_affinity.clear()
        got = self.client.get("/api/search?q=ram&bias=car").get_json()["tracks"]
        # Car: the like alone (0.7 * 0.6) climbs to second, not past the first.
        self.assertEqual([t["deezer_id"] for t in got], ["1", "3", "2", "4"])

    def test_three_statements_a_profile_then_none_while_cached(self):
        self._listens(RAMMSTEIN, 5)
        Api.artists = [RAM, RAMONES, RAMMSTEIN]
        self.client.get("/api/search?q=warm")  # the login's own reads out of the way
        search_affinity.clear()
        with count_statements() as cold:
            self.client.get("/api/search?q=ram")
        with count_statements() as warm:
            self.client.get("/api/search?q=ram")
        self.assertEqual(cold["SELECT"] - warm["SELECT"], 3)
        self.assertEqual(sum(cold.values()) - sum(warm.values()), 3)

    def test_works_with_deezer_unreachable(self):
        self._listens(RAMMSTEIN, 5)
        self._listens(RAMONES, 0)
        self.app.deezer = None
        rv = self.client.get("/api/search?q=Ram&bias=car")
        self.assertEqual(rv.status_code, 200)

    def test_rerank_keeps_the_order_without_affinity(self):
        items = [{"name": str(i)} for i in range(30)]
        self.assertEqual(search_affinity.rerank(items, lambda x: 0.0, search_affinity.CAR),
                         items)


if __name__ == "__main__":
    unittest.main()
