# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

import base64
import glob
import io
import os
import shutil
import struct
import tempfile
import threading
import time
import unittest
import zipfile
from unittest import mock

from neezer import webui as _webui
from neezer.config import DefaultConfig
from neezer.db import Meta, Playlist, StarredTrack, Track, User, now, release_database
from neezer.managers.user import UserManager
from neezer.web import create_application


def _numpy():
    """numpy, or None.

    It is not a dependency of the server: it arrives with the optional
    embedding extra, alongside onnxruntime. The tests that need it say so and
    skip rather than failing a stock checkout.
    """
    try:
        import numpy
    except Exception:
        return None
    return numpy


def raw_track(sid, title="T", art=("1", "Artist"), alb=("10", "Album"), pic="md5c"):
    return {
        "SNG_ID": str(sid),
        "SNG_TITLE": title,
        "ART_ID": art[0],
        "ART_NAME": art[1],
        "ALB_ID": alb[0],
        "ALB_TITLE": alb[1],
        "ALB_PICTURE": pic,
        "DURATION": 200,
        "TRACK_NUMBER": 1,
        "DISK_NUMBER": 1,
        "EXPLICIT_LYRICS": "0",
        "GAIN": "-7.0",
    }


class MockGW:
    def __init__(self):
        # Which albums the archiver actually walked — how the artist-scope
        # tests tell "one release" from "the whole discography".
        self.taken_albums = []
        self.fav_checksum = "cs1"

    # -- flow / mix / reco ----------------------------------------------

    def get_track_mix(self, sng_id, start_with_input_track=True):
        return {"data": [raw_track(sng_id, "Seed"), raw_track(5, "Mix")]}

    # -- lyrics / discography / playlist page ----------------------------

    def get_track_lyrics(self, sng_id):
        return {
            "LYRICS_TEXT": "line one\nline two",
            "LYRICS_SYNC_JSON": [
                {"milliseconds": "0", "line": "line one"},
                {"milliseconds": "2500", "line": "line two"},
            ],
            "LYRICS_COPYRIGHTS": "(c) test",
        }

    def get_artist_discography_tabs(self, art_id, limit=100):
        return {
            # "10" appears twice: gw does that (album + deluxe entry), and the
            # archiver must not walk it twice.
            "all": [
                {"id": "10", "title": "Bar", "md5_image": "cp",
                 "release_date": "2020-01-01", "record_type": "album", "nb_song": 12},
                {"id": "11", "title": "Baz", "md5_image": "cp",
                 "release_date": "2021-01-01", "record_type": "single", "nb_song": 2},
                {"id": "10", "title": "Bar", "md5_image": "cp",
                 "release_date": "2020-01-01", "record_type": "album", "nb_song": 12},
            ],
            "album": [
                {"id": "10", "title": "Bar", "md5_image": "cp",
                 "release_date": "2020-01-01", "record_type": "album", "nb_song": 12}
            ],
        }

    def get_playlist_page(self, playlist_id):
        return {
            "DATA": {
                "PLAYLIST_ID": str(playlist_id),
                "TITLE": "My PL",
                "DESCRIPTION": "desc",
                "PLAYLIST_PICTURE": "pp",
                "PICTURE_TYPE": "playlist",
                "NB_SONG": 2,
                "DURATION": 400,
                "PARENT_USERNAME": "tester",
            },
            "SONGS": {"data": [raw_track(1, "A"), raw_track(2, "B")]},
        }

    # -- my library ------------------------------------------------------

    def get_user_playlists(self, user_id, limit=25):
        return [
            {"id": "77", "title": "P", "md5_image": "pp",
             "picture_type": "playlist", "nb_tracks": 3}
        ]

    def get_user_favorite_ids(self, checksum=None, limit=10000, start=0):
        return {"data": [{"SNG_ID": "1"}, {"SNG_ID": "2"}], "checksum": self.fav_checksum}

    # -- entity favorites / playlist CRUD --------------------------------

    def search(self, query, index=0, limit=10, **kw):
        return {
            "ARTIST": {"data": [{"ART_ID": "9", "ART_NAME": "Foo", "ART_PICTURE": "ap"}]},
            "ALBUM": {"data": [{"ALB_ID": "10", "ALB_TITLE": "Bar", "ALB_PICTURE": "cp"}]},
            "TRACK": {"data": [raw_track(1, "A")]},
        }

    def get_artist_page(self, art_id):
        return {
            "DATA": {"ART_ID": str(art_id), "ART_NAME": "Foo", "ART_PICTURE": "ap"},
            "TOP": {"data": [raw_track(1, "A")]},
            "ALBUMS": {"data": [{"ALB_ID": "10", "ALB_TITLE": "Bar", "ALB_PICTURE": "cp"}]},
            "RELATED_ARTISTS": {"data": [{"ART_ID": "8", "ART_NAME": "Rel"}]},
        }

    def get_album_page(self, alb_id):
        return {
            "DATA": {"ALB_ID": str(alb_id), "ALB_TITLE": "Bar", "ALB_PICTURE": "cp"},
            "SONGS": {"data": [raw_track(1, "A")]},  # page = first batch only
        }

    def get_album_tracks(self, alb_id):
        # full tracklist (more than the page batch)
        self.taken_albums.append(str(alb_id))
        return [raw_track(i, f"T{i}") for i in range(1, 6)]

    def get_playlist_tracks(self, playlist_id):
        return [raw_track(i, f"T{i}") for i in range(1, 6)]

    def get_track(self, sng_id):
        return raw_track(sng_id, "A")

    def get_tracks_data(self, sng_ids):
        # Records the batch, and answers about every id but 999 — the stand-in
        # for a track the gateway simply doesn't return (a dead id), which the
        # caller has to survive without walking off the end of the answer.
        self.gain_batches = getattr(self, "gain_batches", [])
        self.gain_batches.append([str(i) for i in sng_ids])
        return [raw_track(i, f"T{i}") for i in sng_ids if str(i) != "999"]


def apk_zip(marker: bytes = b""):
    """A release APK as Android publishes one: a zip whose AndroidManifest.xml
    is BINARY XML (the real header) and big enough to be a build at all."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as archive:
        archive.writestr("AndroidManifest.xml", b"\x03\x00\x08\x00" + b"\x00" * 60)
        archive.writestr("classes.dex", marker + b"\x00" * (64 * 1024))
    return buf.getvalue()


def api_track(i=1):
    return {
        "id": i,
        "title": "A",
        "duration": 200,
        "explicit_lyrics": False,
        "artist": {"id": 1, "name": "Artist", "picture_medium": "p"},
        "contributors": [
            {"id": 1, "name": "Artist", "role": "Main"},
            {"id": 2, "name": "Guest", "role": "Featured"},
        ],
        "album": {"id": 10, "title": "Album", "cover_medium": "https://img/c.jpg"},
    }


class MockApi:
    """Stub of the public api.deezer.com client (search + charts)."""

    def search(self, query, limit=25, **kw):
        return {"data": [api_track(1)]}

    def search_album(self, query, limit=25, **kw):
        return {"data": [{"id": 10, "title": "Bar", "cover_medium": "https://img/a.jpg",
                          "artist": {"id": 1, "name": "Artist"}, "nb_tracks": 12}]}

    def search_artist(self, query, limit=25, **kw):
        return {"data": [{"id": 9, "name": "Foo", "picture_medium": "https://img/ar.jpg",
                          "nb_fan": 1000}]}

    def search_playlist(self, query, limit=25, **kw):
        return {"data": [{"id": 77, "title": "P", "picture_medium": "https://img/p.jpg",
                          "nb_tracks": 3, "user": {"id": 5, "name": "owner"}}]}

    def search_podcast(self, query, limit=25, **kw):
        return {"data": []}

    def get_editorial_releases(self, limit=25, **kw):
        return self.search_album("", limit)

    def get_chart_artists(self, genre_id=0, limit=25, **kw):
        return self.search_artist("", limit)

    def get_chart_playlists(self, genre_id=0, limit=25, **kw):
        return self.search_playlist("", limit)

    # -- explore -------------------------------------------------------
    # `calls` records what was asked, so a test can tell a cached answer from a
    # fresh one; `fail` makes every explore call raise (Deezer not answering).
    calls = []
    fail = False

    def _explore(self, name, *a, **kw):
        MockApi.calls.append((name, a, tuple(sorted(kw))))
        if MockApi.fail:
            raise RuntimeError("Deezer is down")

    def get_chart_tracks(self, genre_id=0, limit=10, **kw):
        self._explore("tracks", genre_id)
        return {"data": [api_track(i) for i in range(1, 4)]}

    def get_chart_albums(self, genre_id=0, limit=10, **kw):
        self._explore("albums", genre_id)
        return self.search_album("", limit)

    def get_genres(self, index=0, limit=10, **kw):
        self._explore("genres")
        return {"data": [
            {"id": 0, "name": "All", "picture_medium": "https://img/g0.jpg"},
            {"id": 132, "name": "Pop", "picture_medium": "https://img/g132.jpg"},
            {"id": 116, "name": "Rap/Hip Hop", "picture_medium": "https://img/g116.jpg"},
        ]}

    def get_genre(self, genre_id=0):
        self._explore("genre", genre_id)
        return {"id": int(genre_id), "name": "Pop", "picture_medium": "https://img/g132.jpg"}

    def get_countries_charts(self):
        self._explore("countries")
        return [{"id": 1, "title": "Top France", "picture_medium": "https://img/fr.jpg", "nb_tracks": 100}]

    def get_artist(self, artist_id):
        return {"id": int(artist_id) if str(artist_id).isdigit() else artist_id,
                "name": "Foo", "picture_medium": "https://img/ar.jpg", "nb_fan": 1000}

    def get_artist_top(self, artist_id, limit=15, **kw):
        return {"data": [api_track(i) for i in range(1, min(limit, 15) + 1)]}

    def get_artist_albums(self, artist_id, limit=50, **kw):
        # Deezer's real entries here carry neither `nb_tracks` nor `artist`
        # (the album's own page does): the server must not invent either.
        return {"data": [{"id": 10, "title": "Bar", "cover_medium": "https://img/a.jpg",
                          "release_date": "2020-01-01", "record_type": "album"}]}

    def get_artist_related(self, artist_id, limit=20, **kw):
        return {"data": [{"id": 8, "name": "Rel", "picture_medium": "https://img/r.jpg"}]}

    def get_artist_radio(self, artist_id, limit=40, **kw):
        return {"data": [api_track(1), api_track(2)]}


class MockPrefetch:
    download_pending = 0

    def __init__(self):
        self.ids = []
        self.episode_ids = []
        self.priorities = []

    def download_ids(self, ids, priority=None):
        ids = list(ids)
        self.ids += ids
        self.priorities += [priority] * len(ids)
        return len(ids)

    def download_episode_ids(self, ids, priority=None):
        ids = list(ids)
        self.episode_ids += ids
        return len(ids)

    def enqueue(self, track):
        pass


class MockDz:
    def __init__(self):
        self.gw = MockGW()
        self.api = MockApi()
        self.current_user = {"id": 42, "name": "tester"}


class WebUITestCase(unittest.TestCase):
    def setUp(self):
        # Process memory a previous test may have left: first-play lyrics, and the
        # albums said to have no art (their ids are the same in every test).
        from deezerpy._circuit import breaker
        from neezer.deezer import archive as _archive
        from neezer.deezer import lyrics as _lyrics

        _lyrics._cold.clear()
        _archive._no_art.clear()
        breaker.reset()  # a Deezer host that a test before could not reach
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()

        db_path = self.__db[1]
        cache = self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True)

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)

        from neezer.deezer.provider import DeezerProvider

        provider = DeezerProvider("arl", self.archive, "FLAC")
        provider._dz = MockDz()
        self.app.deezer = provider
        self.app.deezer_prefetch = MockPrefetch()
        self.app.config["DEEZER"]["archive_dir"] = self.archive

        self.client = self.app.test_client()

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _login(self):
        return self.client.post(
            "/api/login", json={"username": "alice", "password": "Alic3"}
        )

    # -- auth ------------------------------------------------------------

    def test_me_requires_login(self):
        self.assertEqual(self.client.get("/api/me").status_code, 401)

    def test_login_logout(self):
        rv = self._login()
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json()["user"]["name"], "alice")

        self.assertEqual(self.client.get("/api/me").status_code, 200)

        self.client.post("/api/logout")
        self.assertEqual(self.client.get("/api/me").status_code, 401)

    def test_login_bad_credentials(self):
        rv = self.client.post(
            "/api/login", json={"username": "alice", "password": "wrong"}
        )
        self.assertEqual(rv.status_code, 401)

    def test_sync_requires_login(self):
        self.assertEqual(self.client.post("/api/sync").status_code, 401)
        self.assertEqual(self.client.get("/api/sync/status").status_code, 401)

    def test_sync_admin_not_forbidden(self):
        # admin_required must see the logged-in admin (it reads request.webuser,
        # which only login_required sets) — never a blanket 403.
        self._login()
        rv = self.client.get("/api/sync/status")
        self.assertEqual(rv.status_code, 200)
        self.assertIn("running", rv.get_json())
        # No sync_user configured in tests: auth passes, the config check 503s.
        rv = self.client.post("/api/sync")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.get_json()["error"], "no sync user configured")

    # -- discovery -------------------------------------------------------

    def test_search(self):
        self._login()
        data = self.client.get("/api/search?q=foo").get_json()
        self.assertEqual(data["artists"][0]["name"], "Foo")
        self.assertEqual(data["albums"][0]["title"], "Bar")
        self.assertEqual(data["tracks"][0]["deezer_id"], "1")
        self.assertEqual(data["playlists"][0]["title"], "P")
        # public API returns ready-to-use image URLs
        self.assertTrue(data["albums"][0]["cover"].startswith("https://"))

    def test_search_answers_a_pasted_link_with_what_it_names(self):
        self._login()

        def ask(q):
            return self.client.get("/api/search", query_string={"q": q}).get_json()

        with mock.patch.object(MockApi, "get_track", lambda s, i: api_track(int(i)), create=True), mock.patch.object(
            MockApi, "search", side_effect=AssertionError("a link is not words")
        ):
            data = ask("Écoute ça : https://www.deezer.com/fr/track/7?utm_source=x")
            self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["7"])
            self.assertEqual((data["albums"], data["artists"], data["playlists"]), ([], [], []))
            self.assertEqual([a["deezer_id"] for a in ask("https://www.deezer.com/artist/9")["artists"]], ["9"])
        # Gone, or Deezer not answering: nothing found, never a failed search.
        with mock.patch.object(MockApi, "get_track", side_effect=RuntimeError("no data"), create=True):
            rv = self.client.get("/api/search", query_string={"q": "https://www.deezer.com/track/8"})
            self.assertEqual((rv.status_code, rv.get_json()["tracks"]), (200, []))

    SPOTIFY = "https://open.spotify.com/intl-fr/track/%s?si=abc"

    def _pasted(self):
        """The pasted-link module with nothing read, and left that way."""
        from neezer.webui import pastedlink

        def clean():
            for read in list(pastedlink._reads.values()):
                read.result(timeout=10)
            pastedlink._lines.clear()
            pastedlink._limiter.clear()

        clean()
        self.addCleanup(clean)
        return pastedlink

    def _ask(self, ident, route="/api/search"):
        return self.client.get(route, query_string={"q": self.SPOTIFY % ident})

    def test_search_finds_the_title_of_a_spotify_link(self):
        from neezer import linkimport

        self._login()
        self._pasted()
        hit = dict(api_track(5), title="Cut To The Feeling", duration=208, artist={"id": 3, "name": "Carly Rae Jepsen"})
        page = {"tracks": [linkimport.entry("Cut To The Feeling", ["Carly Rae Jepsen"], None, 208)]}
        with mock.patch.object(linkimport, "read_spotify", return_value=page) as read, mock.patch.object(
            MockApi, "search", lambda s, q, limit=25, **kw: {"data": [api_track(1), hit]}
        ):
            for _ in range(2):
                data = self._ask("11dFghVXANMlKmJXsNCbNl").get_json()
                self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["5"])
            self.assertEqual(read.call_count, 1, "the same link costs one page")
            # The YouTube fallback searches the title's words, never the URL's.
            with mock.patch("neezer.deezer.youtube.search", return_value=[]) as yt, mock.patch(
                "neezer.deezer.youtube.installed", return_value=True
            ):
                self.assertEqual(self._ask("11dFghVXANMlKmJXsNCbNl", "/api/youtube/search").status_code, 200)
            self.assertEqual(yt.call_args[0][0], "Carly Rae Jepsen Cut To The Feeling")
            self.assertEqual(read.call_count, 1)

    def test_a_spotify_failure_is_an_empty_answer_and_not_asked_again_at_once(self):
        from neezer import linkimport

        self._login()
        pasted = self._pasted()
        with mock.patch.object(
            linkimport, "read_spotify", side_effect=linkimport.LinkError("Spotify ne répond pas")
        ) as read:
            for _ in range(3):
                rv = self._ask("1" * 22)
                self.assertEqual((rv.status_code, rv.get_json()["tracks"]), (200, []))
            self.assertEqual(read.call_count, 1)
            with mock.patch.object(pasted.time, "monotonic", return_value=time.monotonic() + pasted.FAILED_S + 1):
                self._ask("1" * 22)
            self.assertEqual(read.call_count, 2, "a failure is not a verdict")

    def test_a_slow_spotify_is_waited_for_once_and_briefly(self):
        from neezer import linkimport

        self._login()
        pasted = self._pasted()
        release, page = threading.Event(), {"tracks": [linkimport.entry("Artist 1 song", ["Artist"], None, 200)]}
        self.addCleanup(release.set)

        def slow(session, link, seconds=None):
            release.wait(10)
            return page

        with mock.patch.object(linkimport, "read_spotify", side_effect=slow) as read, mock.patch.object(
            pasted, "WAIT_S", 0.05
        ):
            # Never released while these are answered: the search does not wait
            # for the page, and a second one does not wait or read at all.
            for _ in range(3):
                self.assertEqual(self._ask("2" * 22).get_json()["tracks"], [])
            self.assertEqual(read.call_count, 1)
            self.assertEqual(len(pasted._reads), 1)
            # The readers are all busy: one more link is answered, not queued.
            for n in "345":
                self._ask(n * 22)
            self.assertEqual(len(pasted._reads), pasted.READERS)
            self.assertEqual(self._ask("6" * 22).status_code, 200)
            self.assertEqual(read.call_count, pasted.READERS)
            # Words are searched as ever meanwhile.
            self.assertTrue(self.client.get("/api/search?q=foo").get_json()["tracks"])
            reads = list(pasted._reads.values())
            release.set()
            for r in reads:
                r.result(timeout=10)
        self.assertEqual(pasted._lines["2" * 22][0]["title"], "Artist 1 song", "the late page serves the next search")
        self.assertEqual(pasted._reads, {})

    def test_one_account_cannot_hammer_spotify(self):
        from neezer import linkimport

        self._login()
        pasted = self._pasted()
        with mock.patch.object(
            linkimport, "read_spotify", side_effect=linkimport.LinkError("non")
        ) as read, mock.patch("neezer.deezer.youtube.installed", return_value=True):
            for n in range(pasted.PER_MINUTE):
                self.assertEqual(self._ask(f"{n:022d}").status_code, 200)
            for route in ("/api/search", "/api/youtube/search"):
                rv = self._ask("x" * 22, route)
                self.assertEqual(rv.status_code, 429)
                self.assertGreater(int(rv.headers["Retry-After"]), 0)
            self.assertEqual(read.call_count, pasted.PER_MINUTE)
            self.assertEqual(self._ask(f"{0:022d}").status_code, 200, "what is known costs nothing")

    def test_artist_page(self):
        self._login()
        data = self.client.get("/api/artist/9").get_json()
        self.assertEqual(data["artist"]["name"], "Foo")
        # An artist the library does not hold: Deezer's facts, no shelves.
        self.assertEqual(data["top"], [])
        self.assertTrue(data["albums"])
        self.assertEqual(data["related"], [])
        # Deezer's /artist/{id}/albums entries name no artist: an empty id (no
        # page to open), never the text "None" a client would try to open.
        for album in data["albums"]:
            self.assertNotEqual(album["artist"]["deezer_id"], "None")

    def test_favorite_toggle(self):
        self._login()
        rv = self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self.assertEqual(rv.status_code, 200)

        alice = User.get(name="alice")
        self.assertEqual(
            StarredTrack.select().where(StarredTrack.user == alice).count(), 1
        )

        self.client.post("/api/favorite", json={"deezer_id": "1", "on": False})
        self.assertEqual(
            StarredTrack.select().where(StarredTrack.user == alice).count(), 0
        )

    # -- flow / radio / reco --------------------------------------------

    def test_flow(self):
        self._login()
        # From the library now (tests/test_detach_f.py): nothing archived, nothing to play.
        self.assertEqual(self.client.get("/api/flow").get_json(), {"tracks": []})

    def test_track_radio(self):
        self._login()
        data = self.client.get("/api/radio/track/3135556").get_json()
        self.assertEqual(data, {"tracks": []})  # unknown to the library

    def test_track_radio_deezer_error_no_500(self):
        self._login()
        prov = self.app.deezer
        orig = prov.get_track_mix
        prov.get_track_mix = lambda *a, **k: (_ for _ in ()).throw(RuntimeError("boom"))
        try:
            rv = self.client.get("/api/radio/track/3135556")
        finally:
            prov.get_track_mix = orig
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json()["tracks"], [])

    # -- credits ---------------------------------------------------------

    def _credits_setup(self, payload=None, fail=False):
        from neezer.webui import credits

        with credits._lock:
            credits._cache.clear()
        gw = self.app.deezer._dz.gw
        gw.credit_calls = []
        payload = payload if payload is not None else {
            "SNG_ID": "3135556",
            "ISRC": "GBDUW0000059",
            "PHYSICAL_RELEASE_DATE": "2001-03-12",
            "COPYRIGHT": "(P) 2001 Some Label",
            "ALB_TITLE": "Discovery",
            "SNG_CONTRIBUTORS": {
                "composer": ["Thomas Bangalter", "Guy-Manuel de Homem-Christo"],
                "author": ["Thomas Bangalter"],
                "main_artist": ["Artist"],
                "producer": ["Daft Punk"],
                "sound_designer": ["Zed"],
                "publisher": ["Warner Chappell"],
            },
        }

        def get_track(sng_id):
            gw.credit_calls.append(str(sng_id))
            if fail:
                raise RuntimeError("Deezer is down")
            return dict(payload)

        gw.get_track = get_track
        return gw

    def test_credits_in_the_order_of_a_sleeve(self):
        self._credits_setup()
        self._login()
        data = self.client.get("/api/track/3135556/credits").get_json()
        self.assertEqual(
            [c["label"] for c in data["credits"]],
            ["Artiste principal", "Auteur", "Compositeur", "Producteur", "Éditeur", "Sound designer"],
            "known roles in a sleeve's order, an unknown one under its own name, last",
        )
        by = {c["role"]: [p["name"] for p in c["people"]] for c in data["credits"]}
        self.assertEqual(by["composer"], ["Thomas Bangalter", "Guy-Manuel de Homem-Christo"])
        self.assertEqual(
            data["info"],
            {"isrc": "GBDUW0000059", "released": "2001-03-12", "copyright": "(P) 2001 Some Label", "album": "Discovery"},
        )

    def test_credits_are_asked_once(self):
        gw = self._credits_setup()
        self._login()
        self.client.get("/api/track/3135556/credits")
        self.client.get("/api/track/3135556/credits")
        self.assertEqual(gw.credit_calls, ["3135556"], "the second visit costs Deezer nothing")

    def test_an_archived_track_keeps_its_credits_on_disk(self):
        from neezer.deezer import library
        from neezer.webui import credits

        gw = self._credits_setup()
        self._login()
        with self.app.app_context():
            root = library.get_root_folder(self.archive)
            t = library.upsert_track(
                {"SNG_ID": "555", "SNG_TITLE": "Song", "ART_ID": "1", "ART_NAME": "A",
                 "ALB_ID": "10", "ALB_TITLE": "Alb", "ALB_PICTURE": "c", "DURATION": 100,
                 "TRACK_NUMBER": 1, "DISK_NUMBER": 1}, root, "FLAC")
            os.makedirs(os.path.dirname(t.path), exist_ok=True)
            with open(t.path, "wb") as fh:
                fh.write(b"\x00")
        # Not on disk yet: Deezer is asked (once), as before.
        os.remove(t.path)
        self.client.get("/api/track/555/credits")
        self.assertEqual(gw.credit_calls, ["555"])
        # Archived with its payload: from then on the file alone answers.
        with self.app.app_context():
            with open(t.path, "wb") as fh:
                fh.write(b"\x00")
            library.save_track_metadata(t, gw.get_track("555"))
        first = self.client.get("/api/track/555/credits").get_json()
        self.assertTrue(any(c["role"] == "composer" for c in first["credits"]))
        # Forget everything in memory and let Deezer fail: the file answers.
        with credits._lock:
            credits._cache.clear()
        self._credits_setup(fail=True)
        again = self.client.get("/api/track/555/credits").get_json()
        self.assertEqual(again, first, "read back from the sidecar, no Deezer involved")
        self.assertEqual(self.app.deezer._dz.gw.credit_calls, [])

    def test_credits_survive_a_deezer_outage(self):
        gw = self._credits_setup(fail=True)
        self._login()
        rv = self.client.get("/api/track/3135556/credits")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json(), {"credits": [], "info": {}})
        self.assertEqual(gw.credit_calls, ["3135556"])

    def test_credits_of_an_import_without_them_still_name_the_performers(self):
        from neezer.deezer import library

        self._credits_setup(fail=True)
        self._login()
        with self.app.app_context():
            root = library.get_root_folder(self.archive)
            library.upsert_track(
                {"SNG_ID": "777", "SNG_TITLE": "Song", "ART_ID": "1", "ART_NAME": "Main One",
                 "ALB_ID": "10", "ALB_TITLE": "Alb", "ALB_PICTURE": "c", "DURATION": 100,
                 "TRACK_NUMBER": 1, "DISK_NUMBER": 1}, root, "FLAC")
        data = self.client.get("/api/track/777/credits").get_json()
        main = [c for c in data["credits"] if c["role"] == "main_artist"]
        self.assertEqual([p["name"] for p in main[0]["people"]], ["Main One"])
        self.assertEqual(main[0]["people"][0]["deezer_id"], "1", "and links to the artist")

    def test_credits_refuse_ids_and_bound_what_deezer_sends(self):
        self._credits_setup(payload={
            "SNG_CONTRIBUTORS": {
                "composer": ["N%d" % i for i in range(500)] + [{"nested": 1}, None, 7],
                "author": "One Person",
                "junk": {"a": 1},
                "x" * 500: ["Long role"],
                "": ["No role"],
            },
            "ISRC": "x" * 5000,
        })
        self._login()
        for bad in ("abc", "1%2E2", "9" * 30 + "x"):
            self.assertEqual(self.client.get("/api/track/%s/credits" % bad).status_code, 404, bad)
        data = self.client.get("/api/track/3135556/credits").get_json()
        by = {c["role"]: c for c in data["credits"]}
        self.assertLessEqual(len(by["composer"]["people"]), 40)
        self.assertEqual([p["name"] for p in by["author"]["people"]], ["One Person"])
        self.assertNotIn("junk", by)
        self.assertLessEqual(len(data["info"]["isrc"]), 160)
        self.assertTrue(all(len(c["label"]) <= 160 for c in data["credits"]))

    def test_credits_need_a_login(self):
        self._credits_setup()
        self.assertEqual(self.client.get("/api/track/3135556/credits").status_code, 401)

    # -- lyrics / playlist / discography --------------------------------

    def test_lyrics(self):
        # Deezer is no lyrics source: an id with no row answers null, and the
        # gateway is never asked.
        self._login()
        data = self.client.get("/api/lyrics/3256388531").get_json()
        self.assertIsNone(data["lyrics"])

    def test_lyrics_archived_sidecar(self):
        # An archived track with a .lrc sidecar is served from disk (source
        # "archive"), not re-fetched live from Deezer.
        from neezer.deezer import library, lyrics as dz_lyrics

        self._login()
        with self.app.app_context():
            root = library.get_root_folder(self.archive)
            t = library.upsert_track(
                {"SNG_ID": "555", "SNG_TITLE": "Song", "ART_ID": "1", "ART_NAME": "A",
                 "ALB_ID": "10", "ALB_TITLE": "Alb", "ALB_PICTURE": "c", "DURATION": 100,
                 "TRACK_NUMBER": 1, "DISK_NUMBER": 1}, root, "FLAC")
            os.makedirs(os.path.dirname(t.path), exist_ok=True)
            with open(t.path, "wb") as fh:
                fh.write(b"\x00")
            dz_lyrics.write_sidecar(
                t, {"synced": [{"time": 7000, "text": "archived line"}], "text": "archived line"}
            )
        data = self.client.get("/api/lyrics/555").get_json()
        self.assertEqual(data["lyrics"]["source"], "archive")
        self.assertEqual(data["lyrics"]["synced"][0]["text"], "archived line")

    def _row_with_gain(self, sid, gain):
        from neezer.deezer import library

        with self.app.app_context():
            root = library.get_root_folder(self.archive)
            row = library.upsert_track(raw_track(sid, "T%s" % sid), root, "FLAC")
            row.gain = gain
            row.save()

    def test_track_gain(self):
        # The gain comes from the row alone: no row, no gain, and no Deezer call.
        self._login()
        self.assertIsNone(self.client.get("/api/gain/5").get_json()["gain"])
        self._row_with_gain(5, -7.0)
        self.assertAlmostEqual(self.client.get("/api/gain/5").get_json()["gain"], -7.0)
        self.assertIsNone(self.client.get("/api/gain/not-a-number").get_json()["gain"])

    def test_track_gains_batch(self):
        self._login()
        self._row_with_gain(5, -7.0)
        self._row_with_gain(6, -7.0)
        gw = self.app.deezer.dz.gw
        gw.gain_batches = []
        data = self.client.post(
            "/api/gains", json={"ids": ["5", "6", 5, "not-a-number", "999"]}
        ).get_json()
        self.assertAlmostEqual(data["gains"]["5"], -7.0)
        self.assertAlmostEqual(data["gains"]["6"], -7.0)
        self.assertIsNone(data["gains"]["999"])
        self.assertNotIn("not-a-number", data["gains"])
        self.assertEqual(gw.gain_batches, [])  # database only

    def test_track_gains_batch_rejects_junk(self):
        self._login()
        self.assertEqual(self.client.post("/api/gains", json={}).get_json(), {"gains": {}})
        self.assertEqual(
            self.client.post("/api/gains", json={"ids": []}).get_json(), {"gains": {}}
        )
        self.assertEqual(self.client.post("/api/gains", json={"ids": "5"}).status_code, 400)

    def test_track_gains_batch_prefers_the_db_row(self):
        # A known gain is answered from the database — no Deezer call at all, so
        # an outage costs nothing and a primed window is free.
        from neezer.deezer import library

        self._login()
        gw = self.app.deezer.dz.gw
        with self.app.app_context():
            root = library.get_root_folder(self.archive)
            row = library.upsert_track(raw_track(5, "Known"), root, "FLAC")
            row.gain = -3.25
            row.save()
        gw.gain_batches = []
        data = self.client.post("/api/gains", json={"ids": ["5"]}).get_json()
        self.assertAlmostEqual(data["gains"]["5"], -3.25)
        self.assertEqual(gw.gain_batches, [])

    def test_browse_tracks_carry_gain(self):
        # The gain travels in the track objects the player queues, so normalization
        # has it without an extra request.
        self._login()
        tracks = self.client.get("/api/album/302127").get_json()["tracks"]
        self.assertTrue(all(t["gain"] == -7.0 for t in tracks))

    def test_playlist_page(self):
        self._login()
        data = self.client.get("/api/playlist/7371445944").get_json()
        self.assertEqual(data["playlist"]["title"], "My PL")
        # full tracklist (via playlist.getSongs), not just the page's first batch
        self.assertEqual(len(data["tracks"]), 5)

    def test_album_page(self):
        self._login()
        data = self.client.get("/api/album/302127").get_json()
        self.assertEqual(data["album"]["title"], "Bar")
        self.assertEqual(len(data["tracks"]), 5)
        # No favorite flag on the gw page -> not a favorite (never null/undefined).
        self.assertFalse(data["album"]["is_favorite"])

    def test_album_is_favorite(self):
        # When the gw album page reports the account already favorited it, the
        # detail response surfaces is_favorite so the UI shows the right heart.
        self._login()
        gw = self.app.deezer.dz.gw
        orig = gw.get_album_page

        def fav_page(alb_id):
            page = orig(alb_id)
            page["DATA"]["FAVORITE_STATUS"] = True
            return page

        gw.get_album_page = fav_page
        try:
            data = self.client.get("/api/album/302127").get_json()
        finally:
            gw.get_album_page = orig
        self.assertFalse(data["album"]["is_favorite"])  # the account's flag is not read

    def test_album_is_favorite_comes_from_the_database(self):
        self._login()
        self.client.post(
            "/api/favorite/album",
            json={"deezer_id": "302127", "on": True, "title": "Bar", "artist": "Foo"},
        )
        data = self.client.get("/api/album/302127").get_json()
        self.assertTrue(data["album"]["is_favorite"])

    def test_discography(self):
        self._login()
        data = self.client.get("/api/artist/9/discography").get_json()
        self.assertIn("album", data["discography"])
        self.assertEqual(data["discography"]["album"][0]["title"], "Bar")

    def test_artist_tracks(self):
        self._login()
        data = self.client.get("/api/artist/9/tracks").get_json()
        self.assertTrue(data["tracks"])
        self.assertEqual(data["tracks"][0]["deezer_id"], "1")

    # -- my library -----------------------------------------------------

    def test_my_playlists(self):
        self._login()
        self.client.post("/api/playlists", json={"title": "Mine"})
        data = self.client.get("/api/me/playlists").get_json()
        titles = [p["title"] for p in data["playlists"]]
        self.assertIn("Mine", titles)
        self.assertTrue(all("id" in p for p in data["playlists"]))

    def test_my_favorites(self):
        # The list is the database's: a star is read back without asking Deezer.
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        MockApi.calls.clear()
        data = self.client.get("/api/me/favorites").get_json()
        t = data["tracks"][0]
        self.assertEqual(t["deezer_id"], "1")
        self.assertEqual(t["title"], "Archived Song")
        self.assertEqual(MockApi.calls, [], "no public-API call")

    def test_favorite_ids(self):
        self._login()
        # Read from the database only: nothing is starred yet, whatever Deezer's
        # own favourites hold.
        data = self.client.get("/api/me/favorite-ids").get_json()
        self.assertEqual(data["ids"], [])
        self.assertEqual((data["albums"], data["artists"], data["playlists"]), ([], [], []))
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        data = self.client.get("/api/me/favorite-ids").get_json()
        self.assertEqual(data["ids"], ["1"])

    def test_favorite_ids_are_the_databases_alone(self):
        self._login()
        self.client.post("/api/favorite", json={"deezer_id": "3", "on": True})
        ids = set(self.client.get("/api/me/favorite-ids").get_json()["ids"])
        self.assertEqual(ids, {"3"})  # Deezer's live favourites ("1", "2") are not read

    # -- local (non-Deezer) tracks --------------------------------------------

    def _make_local_track(self, title="My Local Song"):
        from neezer.deezer import library, local

        root = library.get_root_folder(self.archive)
        d = os.path.join(self.archive, "Local Band", "Demo")
        os.makedirs(d, exist_ok=True)
        path = os.path.join(d, title.replace(" ", "_") + ".mp3")
        with open(path, "wb") as fh:
            fh.write(b"localaudio")

        class FakeTag:
            artist = "Local Band"
            albumartist = None
            album = "Demo"
            genre = "Indie"
            title = None
            disc = 1
            track = 1
            year = None
            length = 180.0
            bitrate = 320000
            images = []

        FakeTag.title = title
        orig = local._load_tag
        local._load_tag = lambda p: FakeTag() if p == path else None
        try:
            return local.import_local_file(path, root)
        finally:
            local._load_tag = orig

    def test_search_includes_local_tracks(self):
        self._login()
        t = self._make_local_track("My Local Song")
        data = self.client.get("/api/search?q=Local").get_json()
        match = [x for x in data["tracks"] if x["title"] == "My Local Song"]
        self.assertEqual(len(match), 1)
        self.assertTrue(match[0]["local"])
        self.assertEqual(match[0]["deezer_id"], str(t.id))
        self.assertEqual(match[0]["artist"]["name"], "Local Band")

    # -- archive completeness & storage ----------------------------------

    def test_backfill_archives_what_playback_never_touched(self):
        """Favorites and playlist tracks must not stay hostage to Deezer until
        someone happens to press play on them."""
        from neezer.deezer import backfill

        fav = self._make_deezer_track(sng_id="70", title="Fav", archived=False)
        inpl = self._make_deezer_track(sng_id="71", title="In playlist", archived=False)
        already = self._make_deezer_track(sng_id="72", title="Done", archived=True)
        user = User.get(User.name == "alice")
        StarredTrack.create(user=user, starred=fav)
        StarredTrack.create(user=user, starred=already)
        pl = Playlist.create(user=user, name="Mix")
        from neezer.db import PlaylistTrack

        PlaylistTrack.create(playlist=pl, track=inpl, index=0)

        tracks, episodes = backfill.collect(user.id, True, "all")
        ids = {t.deezer_id for t in tracks}
        self.assertIn("70", ids)
        self.assertIn("71", ids)
        # Already on disk: never re-fetched.
        self.assertNotIn("72", ids)

        archived = []
        from neezer.deezer import archive as archive_mod

        orig = archive_mod.ensure_archived
        archive_mod.ensure_archived = lambda prov, t: archived.append(t.deezer_id)
        try:
            stats = backfill.run(self.app.deezer, tracks, episodes)
        finally:
            archive_mod.ensure_archived = orig
        self.assertEqual(set(archived), ids)
        self.assertEqual(stats["archived"], len(tracks))

    def test_backfill_counts_dead_tracks_apart_from_failures(self):
        from neezer.deezer import archive as archive_mod
        from neezer.deezer import backfill
        from neezer.deezer.provider import TrackUnavailable

        gone = self._make_deezer_track(sng_id="73", title="Gone", archived=False)
        orig = archive_mod.ensure_archived

        def boom(prov, t):
            raise TrackUnavailable("no source")

        archive_mod.ensure_archived = boom
        try:
            stats = backfill.run(self.app.deezer, [gone], [])
        finally:
            archive_mod.ensure_archived = orig
        self.assertEqual(stats["unavailable"], 1)
        self.assertEqual(stats["failed"], 0)

    def test_only_one_sweep_runs_at_a_time(self):
        """The nightly sync and the button share one lock. Two sweeps would
        fetch the same missing tracks twice and fight over one Deezer session."""
        from neezer.deezer import backfill

        user = User.get(User.name == "alice")
        self.assertFalse(backfill.is_sweeping())
        self.assertTrue(backfill._sweep_lock.acquire(blocking=False))
        try:
            self.assertTrue(backfill.is_sweeping())
            self.assertTrue(backfill.sweep_for(self.app.deezer, user).get("skipped"))
            # And the endpoint says so instead of starting a doomed thread.
            self._login()
            body = self.client.post(
                "/api/archive/backfill", json={"scope": "all"}
            ).get_json()
            self.assertTrue(body.get("busy"))
        finally:
            backfill._sweep_lock.release()
        self.assertFalse(backfill.is_sweeping())

    def test_the_backfill_button_runs_behind_everything_else(self):
        """The button's thread is background work like the nightly sweep it
        shares a lock with: reniced, and its Deezer calls in the bulk lane."""
        from deezerpy import _throttle
        from neezer.deezer import backfill

        seen = []

        def sweep_for(provider, user, scope, on_event=None, on_total=None, app=None):
            seen.append((os.nice(0), _throttle.current_priority()))
            return dict(backfill.IDLE)

        self._login()
        with mock.patch.object(backfill, "sweep_for", sweep_for):
            rv = self.client.post("/api/archive/backfill", json={"scope": "all"})
            self.assertEqual(rv.status_code, 200)
            deadline = time.monotonic() + 60
            while not seen and time.monotonic() < deadline:
                time.sleep(0.01)
        self.assertTrue(seen, "the button never started its sweep")
        nice, lane = seen[0]
        self.assertGreaterEqual(nice, 10, f"the backfill thread ran at nice {nice}")
        self.assertEqual(lane, _throttle.BULK)

    def test_backfill_is_admin_only(self):
        self._login()
        self.assertEqual(
            self.client.post("/api/archive/backfill", json={"scope": "nope"}).status_code,
            400,
        )
        rv = self.client.post("/api/archive/backfill", json={"scope": "favorites"})
        self.assertIn(rv.status_code, (200, 503))

    def test_backfill_with_deezer_off_names_the_cause_in_french(self):
        """No source to fetch from: the shared refusal (French sentence, code and
        X-NS-Error), so Réglages toasts the cause instead of an English body,
        and the SPA does not retry a bare 503."""
        saved = self.app.deezer
        self.app.deezer = None
        self.app.providers.set_enabled("fake", False)  # nor any other to lead
        try:
            self._login()
            rv = self.client.post("/api/archive/backfill", json={"scope": "all"})
        finally:
            self.app.deezer = saved
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers.get("X-NS-Error"), "deezer-disabled")
        self.assertEqual(rv.get_json()["error"], "Deezer est désactivé sur le serveur")

    def test_storage_reports_disk_and_caches(self):
        self._login()
        body = self.client.get("/api/storage").get_json()
        self.assertEqual(body["archive_dir"], self.archive)
        self.assertGreater(body["disk_total"], 0)
        self.assertIn("cache_bytes", body)
        self.assertIn("transcode_bytes", body)

    def test_flushing_the_cache_never_touches_the_archive(self):
        """The one guarantee that matters here: derived files go, archived audio
        stays. Anything else would silently destroy the library."""
        track = self._make_deezer_track(sng_id="80", title="Precious", archived=True)
        self.app.cache.set("some-cover", b"x" * 128)
        self.assertTrue(self.app.cache.has("some-cover"))

        self._login()
        rv = self.client.post("/api/cache/flush")
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(self.app.cache.has("some-cover"))
        self.assertTrue(os.path.isfile(track.path))

    # -- unavailable tracks & replacement --------------------------------

    def test_probe_says_available_for_an_archived_track(self):
        """The whole point of archiving: once the audio is on disk, the track is
        ours. Deezer can delist it and it still plays — so the probe must never
        even ask, and must clear any earlier verdict."""
        from neezer.db import Track

        t = self._make_deezer_track(sng_id="42", title="Kept", archived=True)
        Track.update(unavailable=now()).where(Track.id == t.id).execute()

        self._login()
        body = self.client.get("/api/track/42/probe").get_json()
        self.assertTrue(body["available"])
        self.assertIsNone(Track.get(Track.id == t.id).unavailable)

    def test_probe_marks_a_dead_track_and_lists_it(self):
        from neezer.db import Track
        from neezer.deezer.provider import TrackUnavailable

        t = self._make_deezer_track(sng_id="43", title="Gone", archived=False)
        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = lambda *a, **k: (_ for _ in ()).throw(
            TrackUnavailable("no playable source")
        )
        try:
            self._login()
            body = self.client.get("/api/track/43/probe").get_json()
        finally:
            provider.resolve = orig
        self.assertFalse(body["available"])
        self.assertEqual(body["reason"], "unavailable")
        self.assertIsNotNone(Track.get(Track.id == t.id).unavailable)

        # …and it shows up in the list the library's "indisponibles" tab reads.
        listing = self.client.get("/api/unavailable").get_json()["tracks"]
        self.assertIn("Gone", [x["title"] for x in listing])
        self.assertTrue(listing[0]["unavailable"])

    def test_probe_stays_neutral_when_deezer_is_merely_unreachable(self):
        """A network failure says nothing about the track. Reporting it as dead
        would condemn a whole library during one bad minute."""
        from neezer.db import Track
        from neezer.deezer.provider import DeezerError

        t = self._make_deezer_track(sng_id="44", title="Fine", archived=False)
        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = lambda *a, **k: (_ for _ in ()).throw(
            DeezerError("Deezer unreachable")
        )
        try:
            self._login()
            body = self.client.get("/api/track/44/probe").get_json()
        finally:
            provider.resolve = orig
        self.assertTrue(body["available"])
        self.assertIsNone(Track.get(Track.id == t.id).unavailable)
        # A plain DeezerError is no transport failure: no provider-wide cause.
        self.assertNotIn("cause", body)

    def test_probe_names_the_cause_when_deezer_cannot_be_reached(self):
        """Deezer not answering at all is what the stream itself refuses with
        (`X-NS-Error: deezer-unreachable`): the probe says so, still without a
        verdict, so the web player passes the title at once instead of reloading
        a stream that will fail the same way."""
        import requests
        from neezer.db import Track

        t = self._make_deezer_track(sng_id="45", title="Later", archived=False)
        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = lambda *a, **k: (_ for _ in ()).throw(
            requests.exceptions.ConnectionError("no route to host")
        )
        try:
            self._login()
            body = self.client.get("/api/track/45/probe").get_json()
        finally:
            provider.resolve = orig
        self.assertTrue(body["available"])
        self.assertEqual(body["cause"], "deezer-unreachable")
        self.assertIsNone(Track.get(Track.id == t.id).unavailable)

    def test_probe_names_the_cause_when_deezer_is_switched_off(self):
        """The proxy switched off: an unarchived title cannot stream, an archived
        one still plays (no cause), and neither gets a verdict."""
        from neezer.db import Track

        cold = self._make_deezer_track(sng_id="46", title="Cold", archived=False)
        self._make_deezer_track(sng_id="47", title="Kept", archived=True)
        saved = self.app.deezer
        self.app.deezer = None
        try:
            self._login()
            body = self.client.get("/api/track/46/probe").get_json()
            kept = self.client.get("/api/track/47/probe").get_json()
        finally:
            self.app.deezer = saved
        self.assertTrue(body["available"])
        self.assertEqual(body["cause"], "deezer-disabled")
        self.assertIsNone(Track.get(Track.id == cold.id).unavailable)
        self.assertTrue(kept["available"])
        self.assertNotIn("cause", kept)

    def test_track_lists_carry_the_unavailable_flag(self):
        from neezer.db import Track

        t = self._make_deezer_track(sng_id="45", title="Dead", archived=False)
        Track.update(unavailable=now()).where(Track.id == t.id).execute()

        self._login()
        # A gateway-sourced list (favorites) gets the flag from a batched lookup.
        flagged = _webui.flag_unavailable(
            [{"deezer_id": "45", "title": "Dead"}, {"deezer_id": "999", "title": "Ok"}]
        )
        self.assertTrue(flagged[0].get("unavailable"))
        self.assertIsNone(flagged[1].get("unavailable"))

    def test_replace_rewrites_playlists_and_favorites(self):
        from neezer.db import Playlist, PlaylistTrack, StarredTrack, Track

        dead = self._make_deezer_track(sng_id="50", title="Dead One", archived=False)
        alive = self._make_deezer_track(sng_id="51", title="Live One", archived=True)
        user = User.get(User.name == "alice")
        pl = Playlist.create(user=user, name="Mix")
        PlaylistTrack.create(playlist=pl, track=dead, index=0)
        StarredTrack.create(user=user, starred=dead)

        self._login()
        rv = self.client.post("/api/replace", json={"from": "50", "to": "51"})
        self.assertEqual(rv.status_code, 200)
        job = rv.get_json()["job"]

        # The worker is a thread: wait for it, then check what it did.
        deadline = time.time() + 60
        status = None
        while time.time() < deadline:
            status = self.client.get("/api/replace/status/" + job).get_json()
            if not status["running"]:
                break
            time.sleep(0.05)
        self.assertIsNotNone(status)
        self.assertFalse(status["running"])
        self.assertTrue(status["ok"], status)

        rows = list(PlaylistTrack.select().where(PlaylistTrack.playlist == pl.id))
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0].track_id, alive.id)
        self.assertEqual(rows[0].index, 0)  # same position, not appended
        self.assertIsNone(StarredTrack.get_or_none(StarredTrack.starred == dead.id))
        self.assertIsNotNone(StarredTrack.get_or_none(StarredTrack.starred == alive.id))

    def test_a_replaced_dead_track_leaves_the_unavailable_list(self):
        """The bug: replacing fixed the playlists but left the corpse in the
        database, still flagged — so it sat in "Titres indisponibles" for ever,
        with nothing left to replace. The user did the work and the app kept
        asking."""
        from neezer.db import Playlist, PlaylistTrack, Track

        dead = self._make_deezer_track(sng_id="52", title="Dead Two", archived=False)
        alive = self._make_deezer_track(sng_id="53", title="Live Two", archived=True)
        Track.update(unavailable=now()).where(Track.id == dead.id).execute()
        user = User.get(User.name == "alice")
        pl = Playlist.create(user=user, name="Mix")
        PlaylistTrack.create(playlist=pl, track=dead, index=0)

        self._login()
        self.assertIn("Dead Two", [
            t["title"] for t in self.client.get("/api/unavailable").get_json()["tracks"]
        ])

        job = self.client.post(
            "/api/replace", json={"from": "52", "to": "53"}
        ).get_json()["job"]
        self.assertTrue(self._await_job(job)["ok"])

        self.assertNotIn("Dead Two", [
            t["title"] for t in self.client.get("/api/unavailable").get_json()["tracks"]
        ])
        self.assertIsNone(Track.get_or_none(Track.id == dead.id))
        self.assertIsNotNone(Track.get_or_none(Track.id == alive.id))

    def test_replacing_a_live_track_keeps_it(self):
        """/api/replace takes ANY source, not only dead ones. Swapping a track
        you simply prefer differently must not delete the original."""
        from neezer.db import Playlist, PlaylistTrack, Track

        old = self._make_deezer_track(sng_id="54", title="Fine One", archived=True)
        new = self._make_deezer_track(sng_id="55", title="Other One", archived=True)
        user = User.get(User.name == "alice")
        pl = Playlist.create(user=user, name="Mix")
        PlaylistTrack.create(playlist=pl, track=old, index=0)

        self._login()
        job = self.client.post(
            "/api/replace", json={"from": "54", "to": "55"}
        ).get_json()["job"]
        self.assertTrue(self._await_job(job)["ok"])
        self.assertIsNotNone(Track.get_or_none(Track.id == old.id))

    def test_a_dead_track_someone_else_still_uses_is_kept(self):
        """A guest's replacement only rewrites their own lists. Dropping the row
        would empty a playlist belonging to somebody who never asked."""
        from neezer.db import Playlist, PlaylistTrack, Track

        dead = self._make_deezer_track(sng_id="56", title="Shared Dead", archived=False)
        alive = self._make_deezer_track(sng_id="57", title="Stand In", archived=True)
        Track.update(unavailable=now()).where(Track.id == dead.id).execute()
        alice = User.get(User.name == "alice")
        UserManager.add("bob", "B0b")
        bob = User.get(User.name == "bob")
        mine = Playlist.create(user=bob, name="Bob's")
        theirs = Playlist.create(user=alice, name="Alice's")
        PlaylistTrack.create(playlist=mine, track=dead, index=0)
        PlaylistTrack.create(playlist=theirs, track=dead, index=0)

        self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
        job = self.client.post(
            "/api/replace", json={"from": "56", "to": "57"}
        ).get_json()["job"]
        self.assertTrue(self._await_job(job)["ok"])

        self.assertIsNotNone(Track.get_or_none(Track.id == dead.id))
        # Bob's list was fixed; Alice's was left alone.
        self.assertEqual(
            [r.track_id for r in PlaylistTrack.select().where(PlaylistTrack.playlist == mine.id)],
            [alive.id],
        )
        self.assertEqual(
            [r.track_id for r in PlaylistTrack.select().where(PlaylistTrack.playlist == theirs.id)],
            [dead.id],
        )

    # -- deleting an unavailable track ------------------------------------
    # "Unavailable" means neither Deezer nor the disk has it. Every one of these
    # is about the server REFUSING to delete something that still exists
    # somewhere — the feature is only safe because of what it won't do.

    def _await_job(self, job):
        deadline = time.time() + 60
        status = None
        while time.time() < deadline:
            status = self.client.get("/api/replace/status/" + job).get_json()
            if not status["running"]:
                return status
            time.sleep(0.05)
        return status

    def _dead(self, provider):
        from neezer.deezer.provider import TrackUnavailable

        return lambda *a, **k: (_ for _ in ()).throw(TrackUnavailable("no source"))

    def test_deleting_a_truly_gone_track_removes_it_everywhere(self):
        from neezer.db import Playlist, PlaylistTrack, StarredTrack, Track

        dead = self._make_deezer_track(sng_id="60", title="Gone", archived=False)
        keep = self._make_deezer_track(sng_id="61", title="Kept", archived=True)
        user = User.get(User.name == "alice")
        pl = Playlist.create(user=user, name="Mix")
        PlaylistTrack.create(playlist=pl, track=dead, index=0)
        PlaylistTrack.create(playlist=pl, track=keep, index=1)
        StarredTrack.create(user=user, starred=dead, date=now())

        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = self._dead(provider)
        try:
            self._login()
            rv = self.client.delete("/api/track/60")
            self.assertEqual(rv.status_code, 200, rv.get_json())
            status = self._await_job(rv.get_json()["job"])
        finally:
            provider.resolve = orig

        self.assertTrue(status["ok"], status)
        self.assertIsNone(Track.get_or_none(Track.id == dead.id))
        self.assertIsNone(StarredTrack.get_or_none(StarredTrack.starred == dead.id))
        # The rest of the playlist survives, and closes its gap.
        rows = list(PlaylistTrack.select().where(PlaylistTrack.playlist == pl.id))
        self.assertEqual([(r.track_id, r.index) for r in rows], [(keep.id, 0)])

    def test_an_archived_track_is_never_deletable(self):
        """The whole promise of archiving: it plays forever, whatever Deezer
        does. Deezer saying "gone" must not be enough to erase it."""
        from neezer.db import Track

        track = self._make_deezer_track(sng_id="62", title="Safe", archived=True)
        Track.update(unavailable=now()).where(Track.id == track.id).execute()

        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = self._dead(provider)
        try:
            self._login()
            rv = self.client.delete("/api/track/62")
        finally:
            provider.resolve = orig

        self.assertEqual(rv.status_code, 409)
        self.assertEqual(rv.get_json()["reason"], "archived")
        self.assertIsNotNone(Track.get_or_none(Track.id == track.id))
        # …and the stale verdict is cleared on the way out.
        self.assertIsNone(Track.get(Track.id == track.id).unavailable)

    def test_a_playable_track_is_never_deletable(self):
        from neezer.db import Track

        track = self._make_deezer_track(sng_id="63", title="Alive", archived=False)
        Track.update(unavailable=now()).where(Track.id == track.id).execute()

        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = lambda *a, **k: {"url": "https://example/audio"}
        try:
            self._login()
            rv = self.client.delete("/api/track/63")
        finally:
            provider.resolve = orig

        self.assertEqual(rv.status_code, 409)
        self.assertEqual(rv.get_json()["reason"], "playable")
        self.assertIsNotNone(Track.get_or_none(Track.id == track.id))
        # A stale verdict on a track that plays is cleared, not left to rot.
        self.assertIsNone(Track.get(Track.id == track.id).unavailable)

    def test_an_inconclusive_answer_never_authorises_a_deletion(self):
        """A network blip is not a verdict. Deleting on one would turn a bad
        minute into permanent data loss."""
        from neezer.db import Track
        from neezer.deezer.provider import DeezerError

        track = self._make_deezer_track(sng_id="64", title="Maybe", archived=False)
        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = lambda *a, **k: (_ for _ in ()).throw(DeezerError("down"))
        try:
            self._login()
            rv = self.client.delete("/api/track/64")
        finally:
            provider.resolve = orig
        self.assertEqual(rv.status_code, 409)
        self.assertEqual(rv.get_json()["reason"], "inconclusive")
        self.assertIsNotNone(Track.get_or_none(Track.id == track.id))

    def test_a_local_upload_with_no_file_left_is_deletable(self):
        """Nothing else in the world has a copy, and there is no file: it is
        genuinely gone, and no Deezer call can say otherwise."""
        from neezer.db import Track

        track = self._make_deezer_track(sng_id="65", title="Lost", archived=False)
        Track.update(deezer_id=None).where(Track.id == track.id).execute()

        self._login()
        rv = self.client.delete("/api/track/" + str(track.id))
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertTrue(self._await_job(rv.get_json()["job"])["ok"])
        self.assertIsNone(Track.get_or_none(Track.id == track.id))

    def test_deleting_an_unknown_track_is_a_404(self):
        self._login()
        self.assertEqual(self.client.delete("/api/track/999999").status_code, 404)

    def test_a_selection_is_deleted_track_by_track_with_the_same_checks(self):
        """Ticking several tracks is not a way round the re-check: the one that
        is gone goes, the archived one and the playable one stay — each with
        its reason — in one job."""
        from neezer.db import Track
        from neezer.deezer.provider import TrackUnavailable

        gone = self._make_deezer_track(sng_id="80", title="Gone", archived=False)
        safe = self._make_deezer_track(sng_id="81", title="Safe", archived=True)
        alive = self._make_deezer_track(sng_id="82", title="Alive", archived=False)
        Track.update(unavailable=now()).execute()

        def resolve(track_id, *a, **k):
            if str(track_id) == "80":
                raise TrackUnavailable("no source")
            return {"url": "https://example/audio"}

        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = resolve
        try:
            self._login()
            rv = self.client.post(
                "/api/tracks/delete", json={"ids": ["80", "81", "82", "999999", "80"]}
            )
            self.assertEqual(rv.status_code, 200, rv.get_json())
            self.assertEqual(rv.get_json()["total"], 3)
            status = self._await_job(rv.get_json()["job"])
        finally:
            provider.resolve = orig

        self.assertTrue(status["ok"], status)
        self.assertEqual((status["done"], status["deleted"]), (3, ["80"]))
        self.assertEqual(
            sorted((k["id"], k["reason"]) for k in status["kept"]),
            [("81", "archived"), ("82", "playable")],
        )
        self.assertEqual(status["missing"], ["999999"])
        self.assertIsNone(Track.get_or_none(Track.id == gone.id))
        self.assertIsNotNone(Track.get_or_none(Track.id == safe.id))
        self.assertIsNotNone(Track.get_or_none(Track.id == alive.id))

    def test_selection_deletes_are_bounded(self):
        """Each job is a thread making up to 200 Deezer calls outside the
        request pool: one running per user, two per server, or a loop on the
        route is hundreds of threads hammering Deezer."""
        import threading as th

        from neezer.db import Track

        self._make_deezer_track(sng_id="90", title="Gone", archived=False)
        Track.update(unavailable=now()).execute()
        UserManager.add("bob", "B0b")
        UserManager.add("carol", "C4rol")
        gate = th.Event()
        entered = th.Semaphore(0)

        def resolve(*a, **k):
            entered.release()
            gate.wait(5)
            return {"url": "https://example/audio"}

        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = resolve
        clients = {name: self.app.test_client() for name in ("alice", "bob", "carol")}
        for name, pw in (("alice", "Alic3"), ("bob", "B0b"), ("carol", "C4rol")):
            clients[name].post("/api/login", json={"username": name, "password": pw})
        post = lambda who: clients[who].post("/api/tracks/delete", json={"ids": ["90"]})
        try:
            first = post("alice")
            self.assertEqual(first.status_code, 200, first.get_json())
            self.assertTrue(entered.acquire(timeout=5))  # its worker is inside Deezer
            again = post("alice")
            self.assertEqual(again.status_code, 409)
            self.assertEqual(again.get_json()["job"], first.get_json()["job"])
            self.assertEqual(post("bob").status_code, 200)
            self.assertTrue(entered.acquire(timeout=5))
            self.assertEqual(post("carol").status_code, 429)
        finally:
            gate.set()
            provider.resolve = orig
        deadline = time.time() + 30
        while time.time() < deadline and post("carol").status_code != 200:
            time.sleep(0.05)
        # Once the others finish, the slot is free again.
        self.assertLess(time.time(), deadline)

    # -- the auto-match ------------------------------------------------------
    # decide() — the listening — is tested by ear in tests/test_audiomatch.py.
    # Here it is a stub, so these run without numpy: what is pinned is WHEN it
    # runs, what a match does to the library, and who may start it.

    def _automatch(self, verdict_for):
        """Patch the listening; returns the module and the tracks it was asked about."""
        from neezer.webui import automatch as wam

        asked = []
        orig_decide, orig_avail = wam.am.decide, wam.audiomatch.available

        def decide(provider, track, archive_dir, **kw):
            asked.append(str(track.deezer_id))
            return verdict_for(track)

        wam.am.decide = decide
        wam.audiomatch.available = lambda: True
        self.addCleanup(setattr, wam.am, "decide", orig_decide)
        self.addCleanup(setattr, wam.audiomatch, "available", orig_avail)
        wam.drain(self.app)  # nothing from an earlier test
        return wam, asked

    def _match(self, target):
        from neezer.deezer.automatch import Candidate, Verdict

        c = Candidate("local", str(target.id), target.title, "Archived Artist", 200, "Best of")
        return Verdict("match", best=c, score=0.9993)

    def test_a_track_found_dead_is_matched_once_and_replaced_everywhere(self):
        from neezer.db import Playlist, PlaylistTrack, StarredTrack, Track
        from neezer.deezer import library

        dead = self._make_deezer_track(sng_id="95", title="Song", archived=False)
        alive = self._make_deezer_track(sng_id="96", title="Song", archived=True)
        alice = User.get(User.name == "alice")
        pl = Playlist.create(user=alice, name="Mix")
        PlaylistTrack.create(playlist=pl, track=dead, index=0)
        StarredTrack.create(user=alice, starred=dead, date=now())
        wam, asked = self._automatch(lambda t: self._match(alive))

        with self.app.app_context():
            library.mark_unavailable(Track.get_by_id(dead.id))
            library.mark_unavailable(Track.get_by_id(dead.id))  # a renewed verdict is not news
            outs = wam.drain(self.app)

        self.assertEqual(asked, ["95"])
        self.assertEqual([o["status"] for o in outs], ["match"])
        self.assertEqual(
            [r.track_id for r in PlaylistTrack.select().where(PlaylistTrack.playlist == pl.id)],
            [alive.id],
        )
        self.assertIsNotNone(StarredTrack.get_or_none(StarredTrack.starred == alive.id))
        # Nothing references the dead row any more: it is retired.
        self.assertIsNone(Track.get_or_none(Track.id == dead.id))
        self._login()
        recent = self.client.get("/api/automatch").get_json()["recent"]
        self.assertEqual(recent[0]["by"]["id"], "96")
        self.assertEqual(recent[0]["score"], 0.9993)

    def test_a_renewed_verdict_is_not_listened_to_again(self):
        """The probe re-confirms a dead track every week; each one is not a
        fresh reason to download candidates (the admin's run is the retry)."""
        from neezer.db import Track
        from neezer.deezer import library
        from neezer.deezer.automatch import Verdict

        dead = self._make_deezer_track(sng_id="104", title="Song", archived=False)
        wam, asked = self._automatch(lambda t: Verdict("no_match", "closest 90.0 %"))
        with self.app.app_context():
            library.mark_unavailable(Track.get_by_id(dead.id))
            wam.drain(self.app)
            library.mark_unavailable(Track.get_by_id(dead.id))
            wam.drain(self.app)
        self.assertEqual(asked, ["104"])

    def test_switched_off_the_auto_match_listens_to_nothing(self):
        from neezer.db import Track
        from neezer.deezer import library

        dead = self._make_deezer_track(sng_id="97", title="Song", archived=False)
        wam, asked = self._automatch(lambda t: self.fail("must not be asked"))
        self._login()
        rv = self.client.put("/api/automatch/settings", json={"enabled": False})
        self.assertEqual(rv.get_json()["enabled"], False)
        with self.app.app_context():
            library.mark_unavailable(Track.get_by_id(dead.id))
            self.assertEqual(wam.drain(self.app), [])
        self.assertEqual(self.client.put("/api/automatch/settings", json={"enabled": "no"}).status_code, 400)

    def test_the_auto_match_is_the_admins(self):
        UserManager.add("bob", "B0b")
        self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
        for method, url in (("get", "/api/automatch"), ("put", "/api/automatch/settings"),
                            ("post", "/api/automatch/run"), ("post", "/api/automatch/cancel")):
            rv = getattr(self.client, method)(url, json={"enabled": True})
            self.assertEqual(rv.status_code, 403, url)

    def test_the_admins_run_reports_every_track_by_cause(self):
        from neezer.db import Track
        from neezer.deezer.automatch import Verdict

        alive = self._make_deezer_track(sng_id="98", title="Song", archived=True)
        self._make_deezer_track(sng_id="99", title="Song", archived=False)
        self._make_deezer_track(sng_id="100", title="Other", archived=False)
        self._make_deezer_track(sng_id="101", title="Third", archived=False)
        Track.update(unavailable=now()).where(Track.deezer_id.in_(["99", "100", "101"])).execute()
        verdicts = {
            "99": self._match(alive),
            "100": Verdict("no_reference", "Deezer serves no preview for it"),
            "101": Verdict("no_match", "closest 97.3 % (deezer:5)", score=0.973),
        }
        self._automatch(lambda t: verdicts[str(t.deezer_id)])
        self._login()
        rv = self.client.post("/api/automatch/run?sync=1")
        self.assertEqual(rv.status_code, 200, rv.get_json())
        last = self.client.get("/api/automatch").get_json()["last"]
        self.assertEqual((last["total"], last["done"]), (3, 3))
        self.assertEqual(last["counts"], {"match": 1, "no_reference": 1, "no_match": 1})
        self.assertEqual(last["replaced"][0]["track"]["id"], "99")
        self.assertEqual(
            last["reasons"], {"Deezer serves no preview for it": 1, "below 99 %": 1}
        )
        self.assertEqual(sorted(f["track"]["id"] for f in last["failures"]), ["100", "101"])

    def test_deezer_unreachable_stops_the_run_without_deciding(self):
        from neezer.db import Track
        from deezerpy.errors import DeezerUnavailable

        for sid in ("102", "103"):
            self._make_deezer_track(sng_id=sid, title="Song", archived=False)
        Track.update(unavailable=now()).where(Track.deezer_id.in_(["102", "103"])).execute()

        def down(track):
            raise DeezerUnavailable("api.deezer.com is not answering")

        self._automatch(down)
        self._login()
        self.client.post("/api/automatch/run?sync=1")
        last = self.client.get("/api/automatch").get_json()["last"]
        self.assertEqual(last["done"], 0)
        self.assertIn("unreachable", last["stopped"])
        self.assertEqual(Track.select().where(Track.unavailable.is_null(False)).count(), 2)

    def test_a_selection_delete_rejects_nonsense(self):
        self._login()
        post = lambda ids: self.client.post("/api/tracks/delete", json={"ids": ids})
        self.assertEqual(post([]).status_code, 400)
        self.assertEqual(post("80").status_code, 400)
        self.assertEqual(post(["1"] * 201).status_code, 400)
        self.assertEqual(post(["../etc", "not-a-uuid"]).status_code, 404)

    def test_one_click_suggestions_are_only_the_same_recording(self):
        """`best` is what the library offers inline, to be applied in one
        click without listening: same song, same artist, same version, same
        length. A remix, a cover or a live take is left to the sheet."""
        from types import SimpleNamespace as NS
        from neezer.webui.availability import match_score

        dead = NS(title="Halo (Remastered)", duration=261, artist=NS(name="Beyoncé"))

        def cand(title, artist="Beyonce", duration=262, **kw):
            return {"title": title, "duration": duration,
                    "artists": [{"name": artist}], **kw}

        same = match_score(dead, cand("Halo"))
        self.assertIsNotNone(same)
        self.assertIsNotNone(match_score(dead, cand("HALO", display_artist="Beyoncé, Jay-Z", artist="Jay-Z")))
        self.assertIsNone(match_score(dead, cand("Halo (Remix)")))
        self.assertIsNone(match_score(dead, cand("Halo - Live")))
        self.assertIsNone(match_score(dead, cand("Halo", artist="Some Cover Band")))
        self.assertIsNone(match_score(dead, cand("Halo", duration=300)))
        self.assertIsNone(match_score(dead, cand("Halo Again")))
        # A cut's label is tolerated when the length agrees to 3 s (YouTube
        # Music calls Stromae's 3:27 album take "Alors on danse (Radio Edit)"),
        # never when it does not, and a remix never.
        self.assertIsNotNone(match_score(dead, cand("Halo (Radio Edit)", duration=263)))
        self.assertIsNone(match_score(dead, cand("Halo (Radio Edit)", duration=230)))
        self.assertIsNone(match_score(dead, cand("Halo (Remix)", duration=261)))
        # YouTube is judged like the rest; WHEN it is asked is the route's
        # (only when nothing from Deezer or the disk is safe).
        self.assertIsNotNone(match_score(dead, cand("Halo", source="youtube")))
        # Closer in length ranks higher; a file on disk wins a tie.
        self.assertGreater(same, match_score(dead, cand("Halo", duration=272)))
        self.assertGreater(match_score(dead, cand("Halo", local=True)), same)

    def test_best_candidates_keep_only_safe_matches(self):
        from neezer.db import Track

        dead = self._make_deezer_track(sng_id="60", title="Song", archived=False)
        Track.update(unavailable=now()).where(Track.id == dead.id).execute()
        # Another pressing already on disk: found by its title (the "<artist>
        # <title>" query matches no single field), and first — it can never
        # vanish again.
        self._make_deezer_track(sng_id="66", title="Song", archived=True)

        def hit(sng_id, title, artist="Archived Artist", duration=200):
            return {"id": int(sng_id), "title": title, "duration": duration,
                    "artist": {"id": 500, "name": artist},
                    "album": {"id": 600, "title": "Album", "cover_medium": ""}}

        api = self.app.deezer.dz.api
        orig = api.search
        api.search = lambda *a, **k: {"data": [
            hit("60", "Song"), hit("62", "Song (Remix)"), hit("63", "Song", "Other"),
            hit("64", "Song", duration=230), hit("61", "Song"), hit("65", "Song", duration=204),
        ]}
        try:
            self._login()
            body = self.client.get("/api/replace/candidates/60?best=2").get_json()
        finally:
            api.search = orig
        # Never itself, never the remix / the other artist / 30 s longer; the
        # one on disk, then the exact length; the one 4 s off is third.
        self.assertEqual([c["deezer_id"] for c in body["candidates"]], ["66", "61"])

    # What a deletion or a replacement does to the admin's REAL Deezer account.
    # Nothing else in the app writes to a third party on the user's behalf, and
    # these calls ran in no test: a wrong id here edits somebody's playlists.

    def _dead_everywhere(self, sng_id, deezer_playlist="777"):
        from neezer.db import Playlist, PlaylistTrack, StarredTrack

        dead = self._make_deezer_track(sng_id=sng_id, title="Gone", archived=False)
        alice = User.get(User.name == "alice")
        mirrored = Playlist.create(user=alice, name="On Deezer", deezer_id=deezer_playlist)
        local = Playlist.create(user=alice, name="Here only")
        PlaylistTrack.create(playlist=mirrored, track=dead, index=0)
        PlaylistTrack.create(playlist=local, track=dead, index=0)
        StarredTrack.create(user=alice, starred=dead, date=now())
        return dead

    def _delete(self, sng_id):
        provider = self.app.deezer
        orig = provider.resolve
        provider.resolve = self._dead(provider)
        try:
            rv = self.client.delete(f"/api/track/{sng_id}")
            self.assertEqual(rv.status_code, 200, rv.get_json())
            return self._await_job(rv.get_json()["job"])
        finally:
            provider.resolve = orig

    def test_an_admins_deletion_stays_on_the_server(self):
        from neezer.db import Track

        gw = self.app.deezer._dz.gw
        dead = self._dead_everywhere("70")
        self._login()
        self.assertTrue(self._delete("70")["ok"])
        self.assertIsNone(Track.get_or_none(Track.id == dead.id))

    def test_a_users_deletion_only_touches_their_own_lists(self):
        """Anyone may clear a dead track out of their own lists; the shared
        library row, other people's lists and the admin's Deezer account are
        not theirs."""
        from neezer.db import Playlist, PlaylistTrack, StarredTrack, Track

        gw = self.app.deezer._dz.gw
        dead = self._dead_everywhere("73")
        UserManager.add("bob", "B0b")
        bob = User.get(User.name == "bob")
        theirs = Playlist.create(user=bob, name="Bob's")
        PlaylistTrack.create(playlist=theirs, track=dead, index=0)
        StarredTrack.create(user=bob, starred=dead, date=now())

        self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
        self.assertTrue(self._delete("73")["ok"])

        self.assertIsNotNone(Track.get_or_none(Track.id == dead.id))
        holders = {
            row.playlist.name
            for row in PlaylistTrack.select().where(PlaylistTrack.track == dead.id)
        }
        self.assertEqual(holders, {"On Deezer", "Here only"})
        stars = {s.user.name for s in StarredTrack.select().where(StarredTrack.starred == dead.id)}
        self.assertEqual(stars, {"alice"})

    def test_an_admins_replacement_stays_on_the_server(self):
        gw = self.app.deezer._dz.gw
        self._dead_everywhere("74", deezer_playlist="888")
        self._make_deezer_track(sng_id="75", title="Alive", archived=True)
        self._login()
        rv = self.client.post("/api/replace", json={"from": "74", "to": "75"})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertTrue(self._await_job(rv.get_json()["job"])["ok"])

    def test_replace_rejects_nonsense(self):
        self._login()
        self.assertEqual(
            self.client.post("/api/replace", json={"from": "1", "to": "1"}).status_code,
            400,
        )
        self.assertEqual(
            self.client.post("/api/replace", json={"from": "", "to": "2"}).status_code,
            400,
        )
        # A source we've never heard of isn't replaceable.
        self.assertEqual(
            self.client.post(
                "/api/replace", json={"from": "987654321", "to": "2"}
            ).status_code,
            404,
        )

    def test_replacement_candidates_exclude_the_dead_ones(self):
        from neezer.db import Track

        dead = self._make_deezer_track(sng_id="60", title="Song", archived=False)
        other = self._make_deezer_track(sng_id="61", title="Song", archived=True)
        Track.update(unavailable=now()).where(Track.id == dead.id).execute()

        self._login()
        body = self.client.get("/api/replace/candidates/60").get_json()
        ids = [c["deezer_id"] for c in body["candidates"]]
        self.assertNotIn("60", ids)  # never itself
        self.assertIn("Archived Artist Song", body["query"])

    def _make_deezer_track(self, sng_id="1", title="Archived Song", archived=True):
        """Create a DB row for a Deezer track (deezer_id set). When `archived`,
        also drop a file at its archive path so it's playable without Deezer."""
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        t = library.upsert_track(
            {
                "SNG_ID": sng_id,
                "SNG_TITLE": title,
                "ART_NAME": "Archived Artist",
                "ART_ID": "500",
                "ALB_TITLE": "Archived Album",
                "ALB_ID": "600",
                "DURATION": "200",
                "TRACK_NUMBER": "1",
                "DISK_NUMBER": "1",
            },
            root,
        )
        if archived:
            os.makedirs(os.path.dirname(t.path), exist_ok=True)
            with open(t.path, "wb") as fh:
                fh.write(b"flacdata")
            # What archive._finalize_archive stamps: "on disk" is this column.
            t.last_modification = 1700000000
            t.save()
        return t

    def test_search_includes_archived_deezer_tracks(self):
        # A downloaded (archived) Deezer track must be findable locally — even
        # if Deezer vanishes — and must not be listed twice alongside the live
        # Deezer search hit for the same id.
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        data = self.client.get("/api/search?q=Archived").get_json()
        match = [x for x in data["tracks"] if x["deezer_id"] == "1"]
        self.assertEqual(len(match), 1)  # deduped against MockApi.search (id 1)
        self.assertEqual(match[0]["title"], "Archived Song")
        self.assertFalse(match[0].get("local"))  # a Deezer track, not an upload

    def test_search_excludes_unarchived_deezer_tracks(self):
        # An imported-but-not-yet-archived row has no file on disk, so it can't
        # play without Deezer — keep it out of the local (offline) results.
        self._login()
        self._make_deezer_track(sng_id="42", title="Ghost Only", archived=False)
        data = self.client.get("/api/search?q=Ghost").get_json()
        self.assertFalse(any(x["deezer_id"] == "42" for x in data["tracks"]))

    def test_archived_matches_are_not_hidden_behind_imported_ones(self):
        # The local search used to over-fetch 5 x limit rows sorted by title and
        # stat() each: 200 imported "Aaa…" rows sorting before the one archived
        # "Zzz…" match left it out of the results entirely.
        self._login()
        for i in range(210):
            self._make_deezer_track(sng_id=str(10000 + i), title=f"Common A{i:03d}", archived=False)
        self._make_deezer_track(sng_id="99", title="Common Zed", archived=True)
        data = self.client.get("/api/search?q=Common&limit=10").get_json()
        local = [x for x in data["tracks"] if x["deezer_id"] == "99"]
        self.assertEqual([x["title"] for x in local], ["Common Zed"])

    def test_the_searches_are_asked_side_by_side(self):
        # Five public-API searches one after the other were the sum of five
        # round trips. Each of these waits for the other three at a barrier: it
        # only lets them through if they are in flight at the same time.
        import threading

        api = self.app.deezer.dz.api
        barrier = threading.Barrier(4, timeout=5)
        for name in ("search", "search_album", "search_artist", "search_playlist"):
            original = getattr(api, name)

            def waiting(*a, _original=original, **kw):
                barrier.wait()
                return _original(*a, **kw)

            setattr(api, name, waiting)
        self._login()
        data = self.client.get("/api/search?q=Foo").get_json()
        self.assertFalse(barrier.broken)
        self.assertEqual([a["deezer_id"] for a in data["artists"]], ["9"])
        self.assertEqual([p["deezer_id"] for p in data["playlists"]], ["77"])
        self.assertIn("1", [t["deezer_id"] for t in data["tracks"]])

    def test_a_dead_track_is_flagged_in_the_search_results(self):
        from neezer.deezer import ids

        self._login()
        t = self._make_deezer_track(sng_id="1", title="Gone Song", archived=False)
        Track.update(unavailable=now()).where(Track.id == ids.track_uuid("1")).execute()
        data = self.client.get("/api/search?q=Whatever").get_json()
        hit = [x for x in data["tracks"] if x["deezer_id"] == "1"]
        self.assertTrue(hit and hit[0].get("unavailable"), t)

    def _make_feat_track(self, sng_id="7", title="Feat Song"):
        """An archived DB track credited to a main artist plus a guest."""
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        t = library.upsert_track(
            {
                "SNG_ID": sng_id,
                "SNG_TITLE": title,
                "ART_NAME": "Main Act",
                "ART_ID": "500",
                "ALB_TITLE": "Archived Album",
                "ALB_ID": "600",
                "DURATION": "200",
                "TRACK_NUMBER": "1",
                "DISK_NUMBER": "1",
                "ARTISTS": [
                    {"ART_ID": "500", "ART_NAME": "Main Act", "ROLE_ID": "0",
                     "ARTISTS_SONGS_ORDER": "0"},
                    {"ART_ID": "501", "ART_NAME": "Guest Act", "ROLE_ID": "5",
                     "ARTISTS_SONGS_ORDER": "1"},
                ],
            },
            root,
        )
        os.makedirs(os.path.dirname(t.path), exist_ok=True)
        with open(t.path, "wb") as fh:
            fh.write(b"flacdata")
        t.last_modification = 1700000000  # stamped, as a real archive is
        t.save()
        return t

    def test_db_track_exposes_credits(self):
        self._login()
        self._make_feat_track(sng_id="7", title="Feat Song")
        data = self.client.get("/api/search?q=Feat Song").get_json()
        hit = [x for x in data["tracks"] if x["deezer_id"] == "7"][0]
        # The classic field still names the primary — archive paths, Subsonic
        # clients and the old UI all read it.
        self.assertEqual(hit["artist"]["name"], "Main Act")
        self.assertEqual([a["name"] for a in hit["artists"]], ["Main Act", "Guest Act"])
        self.assertEqual(hit["display_artist"], "Main Act feat. Guest Act")

    def test_db_track_without_credits_falls_back_to_primary(self):
        # Rows imported before credits existed have no TrackArtist rows at all;
        # they must still serialize a usable one-entry list.
        self._login()
        self._make_deezer_track(sng_id="8", title="Plain Song", archived=True)
        data = self.client.get("/api/search?q=Plain Song").get_json()
        hit = [x for x in data["tracks"] if x["deezer_id"] == "8"][0]
        self.assertEqual(hit["artists"],
                         [{"deezer_id": "500", "name": "Archived Artist", "role": "Main"}])
        self.assertEqual(hit["display_artist"], "Archived Artist")

    def test_credits_are_not_an_n_plus_one(self):
        # Serializing a LIST must resolve every credit in one batched query.
        # A per-row lookup is what turns a 4000-track favourites page into a
        # multi-second wait, so guard it with a test rather than a comment.
        from neezer import webui

        self._login()
        for i in range(6):
            self._make_feat_track(sng_id=str(100 + i), title=f"Batch Song {i}")

        calls = []
        original = webui._db_credits
        webui._db_credits = lambda t: (calls.append(t.id), original(t))[1]
        try:
            data = self.client.get("/api/search?q=Batch Song").get_json()
        finally:
            webui._db_credits = original

        hits = [x for x in data["tracks"] if x["title"].startswith("Batch Song")]
        self.assertEqual(len(hits), 6)
        self.assertTrue(all(h["display_artist"] == "Main Act feat. Guest Act" for h in hits))
        self.assertEqual(calls, [])  # batched, never per-row

    def _deezer_down(self):
        """Simulate a Deezer outage: the provider stays set but every call fails,
        so routes must fall back to the local DB (the 'Deezer disappeared' case)."""

        class Boom:
            def __getattr__(self, _name):
                def f(*a, **k):
                    raise RuntimeError("deezer unreachable")

                return f

        self.app.deezer._dz = Boom()

    def _deezer_login_fails(self, reason="network"):
        """Simulate the harder outage: not "a call failed" but "we cannot even
        log in". Reading ``provider.dz`` then RAISES, which is what several
        routes used to do outside their try block — turning a Deezer outage into
        a 500 and skipping the local fallback sitting two lines below."""
        from deezerpy._circuit import breaker

        provider = self.app.deezer
        provider._dz = None
        breaker.reset()
        self.addCleanup(breaker.reset)
        if reason == "network":
            provider._login_error = ("network", "connection reset")
        else:
            provider._login_error = ("arl", "Deezer rejected the ARL")
        provider._login_retry_at = float("inf")  # in backoff: no login attempted

    def test_search_still_answers_when_deezer_cannot_be_reached(self):
        # The local hits are on disk and owe Deezer nothing; they must come back
        # whatever Deezer is doing.
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        self._deezer_login_fails()
        rv = self.client.get("/api/search?q=Archived")
        self.assertEqual(rv.status_code, 200)
        data = rv.get_json()
        self.assertIn("1", [t["deezer_id"] for t in data["tracks"]])
        # The artists and albums come from the library too: those holding a
        # title on disk, matched by name.
        self.assertEqual([a["title"] for a in data["albums"]], ["Archived Album"])
        self.assertEqual([a["name"] for a in data["artists"]], ["Archived Artist"])
        self.assertTrue(data["artists"][0]["id"])

    def test_the_library_search_lists_only_what_plays_from_disk(self):
        # An album whose titles are only imported (nothing on disk) cannot be
        # played while Deezer is out: it is not offered.
        self._login()
        self._make_deezer_track(sng_id="42", title="Ghost Only", archived=False)
        self._deezer_login_fails()
        data = self.client.get("/api/search?q=Archived").get_json()
        self.assertEqual(data["albums"], [])
        self.assertEqual(data["artists"], [])

    def test_artist_pages_fall_back_to_the_library_when_login_fails(self):
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        self._deezer_login_fails()
        rv = self.client.get("/api/artist/500")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json()["artist"]["name"], "Archived Artist")
        rv = self.client.get("/api/artist/500/tracks")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual([t["deezer_id"] for t in rv.get_json()["tracks"]], ["1"])

    def test_discovery_rows_go_quiet_instead_of_failing(self):
        self._login()
        self._deezer_login_fails()
        for path in ("/api/radio/artist/500", "/api/search/podcasts?q=x"):
            rv = self.client.get(path)
            self.assertEqual(rv.status_code, 200, path)

    def test_the_status_endpoint_says_unreachable_not_bad_credential(self):
        self._login()
        self._deezer_login_fails()
        body = self.client.get("/api/deezer/status").get_json()
        self.assertFalse(body["ok"])
        self.assertEqual(body["reason"], "network")
        self.assertGreater(body["retry_in"], 0)

    def test_a_rejected_arl_is_still_reported_as_a_rejected_arl(self):
        # The other half: an outage must not mask a credential that really died,
        # or the admin never learns they have to paste a new ARL.
        self._login()
        self._deezer_login_fails(reason="arl")
        body = self.client.get("/api/deezer/status").get_json()
        self.assertFalse(body["ok"])
        self.assertEqual(body["reason"], "arl")

    def test_a_manual_sync_says_so_instead_of_pretending_to_run(self):
        self._login()
        cfg = self.app.config["DEEZER"]
        previous = cfg.get("sync_user")
        cfg["sync_user"] = "alice"
        # The DEEZER config dict outlives this app instance, so put it back.
        self.addCleanup(cfg.__setitem__, "sync_user", previous)
        self._deezer_login_fails()
        rv = self.client.post("/api/sync")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.get_json()["reason"], "network")

    def _deezer_not_answering(self):
        """Every call fails the way a dead link does (a connection error), as
        opposed to ``_deezer_down``'s arbitrary error, which could be Deezer
        answering something unexpected."""
        import requests

        class Silent:  # dz, dz.gw, dz.api… all the way down, then refused
            def __getattr__(self, _name):
                return self

            def __call__(self, *a, **k):
                raise requests.ConnectionError("connection refused")

        dz = Silent()
        self.app.deezer._dz = dz

    def _assert_unreachable(self, rv):
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers.get("X-NS-Error"), "deezer-unreachable")
        self.assertEqual(rv.get_json()["code"], "deezer-unreachable")
        self.assertTrue(rv.headers.get("Retry-After"))

    def test_a_page_only_deezer_has_says_deezer_is_unreachable_not_missing(self):
        # It said "not found" (and the client retried a 503 three times): the
        # album exists, the server just could not ask. The code tells the
        # client the server already did the trying.
        self._login()
        self._deezer_not_answering()
        for path in (
            "/api/album/600",
            "/api/playlist/123",
            "/api/artist/500",
            "/api/artist/500/tracks",
        ):
            with self.subTest(path):
                self._assert_unreachable(self.client.get(path))

    def test_a_known_outage_answers_at_once_with_the_same_code(self):
        self._login()
        self._deezer_login_fails()
        for path in ("/api/album/600", "/api/artist/500"):
            with self.subTest(path):
                rv = self.client.get(path)
                self._assert_unreachable(rv)
                self.assertLessEqual(rv.get_json()["retry_in"], 3600)  # never Infinity

    def test_deezer_answering_no_is_still_not_found(self):
        self._login()
        self._deezer_down()  # an error that is not a transport failure
        rv = self.client.get("/api/album/600")
        self.assertEqual(rv.status_code, 404)
        self.assertIsNone(rv.headers.get("X-NS-Error"))

    def test_a_disabled_proxy_has_its_own_code(self):
        self._login()
        self.app.deezer = None
        rv = self.client.get("/api/album/600")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers.get("X-NS-Error"), "deezer-disabled")

    def test_album_offline_from_db(self):
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        self._deezer_down()
        rv = self.client.get("/api/album/600")  # ALB_ID from _make_deezer_track
        self.assertEqual(rv.status_code, 200)
        data = rv.get_json()
        self.assertEqual(data["album"]["title"], "Archived Album")
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["1"])

    def test_artist_offline_from_db(self):
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        self._deezer_down()
        rv = self.client.get("/api/artist/500")  # ART_ID from _make_deezer_track
        self.assertEqual(rv.status_code, 200)
        data = rv.get_json()
        self.assertEqual(data["artist"]["name"], "Archived Artist")
        self.assertIn("600", [a["deezer_id"] for a in data["albums"]])

    def test_favorites_offline_from_db(self):
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        # Star it while "online" (goes through the DB either way).
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self._deezer_down()
        rv = self.client.get("/api/me/favorites")
        self.assertEqual(rv.status_code, 200)  # must not 500 on a Deezer outage
        self.assertIn("1", [t["deezer_id"] for t in rv.get_json()["tracks"]])
        ids = self.client.get("/api/me/favorite-ids").get_json()["ids"]
        self.assertIn("1", ids)

    def test_favorite_known_track_offline(self):
        self._login()
        self._make_deezer_track(sng_id="1", title="Archived Song", archived=True)
        self._deezer_down()
        rv = self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.get_json()["favorite"])

    def test_cover_by_deezer_id_from_archive(self):
        # /api/cover/<deezer_id> resolves the archived track and serves its cover
        # same-origin (so the web player can cache it offline). Pre-seed the cover
        # cache to exercise routing + serving without a real embedded image.
        self._login()
        t = self._make_deezer_track(sng_id="1", archived=True)
        with self.app.app_context():
            self.app.cache.set(f"localcover-{t.id}", b"JPEGDATA")
        rv = self.client.get("/api/cover/1")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"JPEGDATA")

    def test_cover_cdn_fallback_when_not_archived(self):
        # A track that isn't archived yet: /api/cover proxies the art from
        # Deezer (cached on disk) instead of 404ing, so the player always has
        # a same-origin artwork URL for the OS media notification.
        self._login()
        fetches = []

        def fake_fetch_cover(md5, size=1000):
            fetches.append(md5)
            return b"CDNJPEG"

        self.app.deezer.fetch_cover = fake_fetch_cover
        rv = self.client.get("/api/cover/1")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"CDNJPEG")
        self.assertEqual(fetches, ["md5c"])  # ALB_PICTURE from the track info

        # Second hit is served from the cache — no new CDN fetch.
        rv = self.client.get("/api/cover/1")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"CDNJPEG")
        self.assertEqual(fetches, ["md5c"])

    def test_cover_unknown_id_404(self):
        self._login()
        # The CDN fallback finds no art for it either.
        self.app.deezer.fetch_cover = lambda md5, size=1000: None
        self.assertEqual(self.client.get("/api/cover/999999").status_code, 404)

    def test_a_cover_we_already_fetched_is_served_from_our_disk(self):
        """Art on our disk is ours to serve — the 302 is for what we do NOT
        hold. The album path never read the cover cache, so a sleeve the Subsonic
        side had already fetched was still handed to the device as a third-party
        address (and, on a network that blocks *.dzcdn.net, never painted)."""
        self._login()
        t = self._make_deezer_track(sng_id="1", archived=False)
        t.album.cover_md5 = "md5cover"
        t.album.save()
        with self.app.app_context():
            self.app.cache.set(f"{t.album.id}-deezer-cover", b"CACHEDJPEG")
        self.app.deezer.fetch_cover = mock.Mock(side_effect=AssertionError("Deezer was called"))
        rv = self.client.get("/api/cover/" + str(t.album.id))
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"CACHEDJPEG")

    def test_an_album_that_lost_its_art_hash_finds_its_cover_again(self):
        """A row with no ``cover_md5`` (imported from a payload without
        ``ALB_PICTURE``) used to 404 every time, on every client. The provider
        is asked once, its answer written on the album, and the sleeve loads."""
        from neezer.db import Album

        self._login()
        t = self._make_deezer_track(sng_id="1", archived=False)
        self.assertIsNone(t.album.cover_md5)
        self.app.deezer.get_album = lambda alb_id: {"ALB_PICTURE": "repaired"}
        self.app.deezer.fetch_cover = (
            lambda md5, size=1000: b"REPAIRED" if md5 == "repaired" else None
        )
        rv = self.client.get("/api/cover/" + str(t.album.id))
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"REPAIRED")
        self.assertEqual(Album[t.album.id].cover_md5, "repaired")

    def test_an_album_with_a_hash_still_answers_the_cdn_without_asking_deezer(self):
        """Deezer switched off or down is not a verdict on the sleeve: a row
        that names a hash is answered with the CDN 302 and NO provider call, so
        the device's own route to the CDN still paints it."""
        self._login()
        t = self._make_deezer_track(sng_id="1", archived=False)
        t.album.cover_md5 = "md5cover"
        t.album.save()
        self.app.deezer.fetch_cover = mock.Mock(side_effect=AssertionError("Deezer was called"))
        rv = self.client.get("/api/cover/" + str(t.album.id))
        self.assertEqual(rv.status_code, 302)
        self.assertIn("md5cover", rv.headers["Location"])

    def test_a_page_s_fetch_is_given_the_bytes_the_csp_keeps_it_from_following(self):
        """`connect-src 'self'` refuses the CDN to a script: a 302 there lost the
        cover of a downloaded title and the lock screen's, without a word."""
        self._login()
        t = self._make_deezer_track(sng_id="1", archived=False)
        t.album.cover_md5 = "md5cover"
        t.album.save()
        self.app.deezer.fetch_cover = mock.Mock(return_value=b"PICTURE")
        for _ in range(2):
            rv = self.client.get(f"/api/cover/{t.album.id}", headers={"Sec-Fetch-Dest": "empty"})
            self.assertEqual((rv.status_code, rv.get_data()), (200, b"PICTURE"))
        self.app.deezer.fetch_cover.assert_called_once()  # kept: the second is ours
        rv = self.client.get(f"/api/cover/{t.album.id}", headers={"Sec-Fetch-Dest": "image"})
        self.assertEqual(rv.get_data(), b"PICTURE")

    def test_an_artist_cover_is_fetched_once_then_served_from_our_disk(self):
        """The fetched bytes had no reader: every paint of a screenful of
        portraits asked Deezer (and its shared, priority-throttled limiter)
        again. One fetch, then 0 — what makes a shelf of sleeves cost one
        request each instead of one per paint."""
        from neezer.deezer import ids

        self._login()
        self._make_deezer_track(sng_id="1", archived=False)  # artist 500
        calls = []

        def fake_fetch_image(kind, deezer_id, size="xl"):
            calls.append((kind, deezer_id))
            return b"ARTISTJPEG"

        self.app.deezer.fetch_image = fake_fetch_image
        url = "/api/cover/" + str(ids.artist_uuid("500"))
        for _ in range(3):
            rv = self.client.get(url)
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.get_data(), b"ARTISTJPEG")
        self.assertEqual(calls, [("artist", "500")])

    def _wipe_the_cache(self):
        """An empty cache, same archive: what a prune or a restart leaves."""
        from neezer.cache import Cache

        fresh = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, fresh, True)
        with self.app.app_context():
            self.app.cache = Cache(fresh, 10 * 1024 * 1024)

    def test_a_fetched_cover_survives_a_cache_wipe_with_zero_provider_calls(self):
        """The sleeve lives in the ARCHIVE, not in the cache: a prune or a
        restart must cost one stat, never a provider call. Measured: 1 request
        for the first paint, 0 after the wipe (it was 1 again on master, where
        the bytes lived only in ``cache_dir``)."""
        from neezer.deezer import ids

        self._login()
        self._make_deezer_track(sng_id="1", archived=False)  # artist 500
        calls = []

        def fake_fetch_image(kind, deezer_id, size="xl"):
            calls.append((kind, deezer_id))
            return b"ARTISTJPEG"

        self.app.deezer.fetch_image = fake_fetch_image
        url = "/api/cover/" + str(ids.artist_uuid("500"))
        rv = self.client.get(url)
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(calls, [("artist", "500")])

        stored = os.path.join(
            self.archive, "Covers", "artist", f"{ids.artist_uuid('500')}.jpg"
        )
        with open(stored, "rb") as fh:
            self.assertEqual(fh.read(), b"ARTISTJPEG")

        self._wipe_the_cache()
        self.app.deezer.fetch_image = mock.Mock(
            side_effect=AssertionError("Deezer was called")
        )
        rv = self.client.get(url)
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"ARTISTJPEG")

    def test_a_track_cover_is_stored_as_its_album_and_survives_a_cache_wipe(self):
        """A track id (several Subsonic clients ask with those) resolves to its
        album's sleeve, and the file is the same one the album writes — one copy
        per sleeve, kept with the sounds."""
        from neezer.deezer import ids

        self._login()
        t = self._make_deezer_track(sng_id="1", archived=False)
        calls = []

        def fake_fetch_cover(md5, size=1000):
            calls.append(md5)
            return b"ALBUMJPEG"

        self.app.deezer.fetch_cover = fake_fetch_cover
        rv = self.client.get("/api/cover/1")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"ALBUMJPEG")
        self.assertEqual(calls, ["md5c"])  # the track's ALB_PICTURE

        stored = os.path.join(
            self.archive, "Covers", "album", f"{ids.album_uuid('600')}.jpg"
        )
        with open(stored, "rb") as fh:
            self.assertEqual(fh.read(), b"ALBUMJPEG")

        self._wipe_the_cache()
        self.app.deezer.fetch_cover = mock.Mock(
            side_effect=AssertionError("Deezer was called")
        )
        rv = self.client.get("/api/cover/1")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"ALBUMJPEG")
        # ... and the album's own endpoint reads the same file.
        rv = self.client.get("/api/cover/" + str(t.album_id))
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data(), b"ALBUMJPEG")

    def test_a_stored_cover_is_served_with_deezer_switched_off(self):
        """Deezer optional to the app running: art this server holds is served
        at full speed with no provider at all — a disabled proxy or an outage
        is never a reason to blank a sleeve that is on our disk."""
        from neezer.deezer import coverstore, ids

        self._login()
        self._make_deezer_track(sng_id="1", archived=False)
        artist = ids.artist_uuid("500")
        self.assertTrue(coverstore.save_cover(self.archive, "artist", artist, b"ARTISTJPEG"))

        with mock.patch.object(_webui, "_provider", lambda: None):
            rv = self.client.get("/api/cover/" + str(artist))
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.get_data(), b"ARTISTJPEG")

    def test_the_cover_store_status_is_admin_only(self):
        """The background pass says what it did and why anything failed (rule
        2): the admin route answers it, and nobody else can even ask."""
        self._login_guest()
        self.assertEqual(self.client.get("/api/archive/covers").status_code, 403)
        self.assertEqual(
            self.client.post("/api/archive/covers", json={}).status_code, 403
        )

        self.client.post("/api/login", json={"username": "alice", "password": "Alic3"})
        rv = self.client.get("/api/archive/covers")
        self.assertEqual(rv.status_code, 200)
        data = rv.get_json()
        self.assertIn("store", data)
        self.assertIn("counts", data)
        self.assertIn("failure_reasons", data)
        self.assertEqual(data["store"], {"files": 0, "bytes": 0})

    def test_stream_local_track_by_uuid(self):
        self._login()
        t = self._make_local_track()
        rv = self.client.get("/api/stream/" + str(t.id))
        self.assertEqual(rv.status_code, 200)

    # -- the head: a track's first seconds as a finished file ----------------

    def _need_ffmpeg(self):
        import shutil

        if not shutil.which("ffmpeg"):
            if os.environ.get("NS_REQUIRE_FFMPEG") == "1":  # pragma: no cover
                raise RuntimeError("NS_REQUIRE_FFMPEG=1 but ffmpeg is not on PATH")
            self.skipTest("ffmpeg not installed")

    def _archived_real_flac(self, sng_id="1", seconds=8):
        """A Deezer track whose archive is real audio: the head is a transcode."""
        import subprocess

        t = self._make_deezer_track(sng_id=sng_id)
        # White noise, not silence: Opus compresses digital silence to nothing,
        # and this test is about the head's real size on real music.
        subprocess.run(
            [
                "ffmpeg", "-v", "0", "-y",
                "-f", "lavfi", "-i", "anoisesrc=colour=white:amplitude=0.3:r=8000",
                "-t", str(seconds), "-c:a", "flac", t.path,
            ],
            check=True,
        )
        return t

    def test_stream_head_is_a_finished_opus_file(self):
        """The preload's head: 6 s of Opus, a real file (length + byte ranges),
        encoded once and then served from the cache."""
        import tempfile
        from unittest import mock

        from neezer import webui as webui_mod
        from neezer.webui import HEAD_KBPS, HEAD_SECONDS

        self._need_ffmpeg()
        self._login()
        t = self._archived_real_flac(seconds=8)

        real = webui_mod._opus_generator
        calls = []

        def counting(*a, **kw):
            calls.append(a)
            return real(*a, **kw)

        with mock.patch.object(webui_mod, "_opus_generator", counting):
            rv = self.client.get("/api/stream/1/head")
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.mimetype, "audio/ogg")
            body = rv.get_data()
            # A finished file, not a stream generated as it is sent.
            self.assertEqual(rv.headers.get("Accept-Ranges"), "bytes")
            self.assertEqual(int(rv.headers["Content-Length"]), len(body))
            self.assertTrue(body.startswith(b"OggS"))
            # 6 s at 64 kbit/s is 48 KB: nowhere near a whole FLAC.
            self.assertLess(len(body), 200 * 1024)
            self.assertGreater(len(body), 8 * 1024)

            # The length is exactly the head's, so the client can hand over at
            # a known point: the file ends where HEAD_SECONDS says it does.
            import mediafile

            with tempfile.NamedTemporaryFile(suffix=".opus") as fh:
                fh.write(body)
                fh.flush()
                self.assertAlmostEqual(
                    mediafile.MediaFile(fh.name).length, HEAD_SECONDS, delta=0.2
                )

            # A byte range is answered like any other finished file.
            part = self.client.get("/api/stream/1/head", headers={"Range": "bytes=0-99"})
            self.assertEqual(part.status_code, 206)
            self.assertEqual(len(part.get_data()), 100)

            # Asked again: served from the cache, never encoded twice.
            again = self.client.get("/api/stream/1/head")
            self.assertEqual(again.status_code, 200)
            self.assertEqual(again.get_data(), body)
        self.assertEqual(len(calls), 1, "one encode for three answers")
        self.assertEqual(calls[0][1:], (HEAD_KBPS, HEAD_SECONDS))
        with self.app.app_context():
            self.assertTrue(
                self.app.transcode_cache.has(
                    f"head-{t.id}-opus{HEAD_KBPS}-{HEAD_SECONDS}.ogg"
                )
            )

    def test_stream_head_refuses_a_cold_track(self):
        """Nothing on disk: 503 + Retry-After and NO ffmpeg — the full preload
        that follows is what queues the archive."""
        from unittest import mock

        from neezer import webui as webui_mod

        self._login()
        self._make_deezer_track(sng_id="1", archived=False)
        with mock.patch.object(
            webui_mod, "_opus_generator", side_effect=AssertionError("ffmpeg on a missing file")
        ):
            rv = self.client.get("/api/stream/1/head")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers.get("Retry-After"), "30")
        self.assertFalse(rv.get_json()["head"])

    def test_stream_head_requires_login(self):
        self.assertEqual(self.client.get("/api/stream/1/head").status_code, 401)

    def test_upload_imports_audio(self):
        from io import BytesIO

        from neezer.deezer import local

        self._login()

        class FakeTag:
            artist = "Up Artist"
            albumartist = None
            album = "Up Album"
            genre = "Pop"
            title = "Uploaded Song"
            disc = 1
            track = 1
            year = None
            length = 200.0
            bitrate = 256000
            images = []

        from neezer.deezer import analysis as ana

        queued = []
        orig = local._load_tag
        orig_queue = ana.queue_analysis
        local._load_tag = lambda p: FakeTag()
        ana.queue_analysis = lambda track, provider=None: queued.append(track.title)
        try:
            rv = self.client.post(
                "/api/upload",
                data={"files": (BytesIO(b"audiobytes"), "song.mp3")},
                content_type="multipart/form-data",
            )
        finally:
            local._load_tag = orig
            ana.queue_analysis = orig_queue
        self.assertEqual(rv.status_code, 200)
        j = rv.get_json()
        self.assertEqual(j["count"], 1)
        # Measured as it lands, so its tempo and genre are the server's answer
        # by its first play.
        self.assertEqual(queued, ["Uploaded Song"])
        self.assertTrue(j["imported"][0]["local"])
        self.assertEqual(j["imported"][0]["title"], "Uploaded Song")
        # it lands in /me/local
        locals_ = self.client.get("/api/me/local").get_json()["tracks"]
        self.assertTrue(any(t["title"] == "Uploaded Song" for t in locals_))

    def test_upload_accepts_a_cyrillic_filename(self):
        """End to end: a name with no Latin characters at all used to come back
        from secure_filename as just "mp3", losing the extension, so the file was
        rejected as an unsupported format — non-Latin libraries couldn't upload."""
        import os
        from io import BytesIO

        from neezer.deezer import local

        self._login()

        class FakeTag:
            artist = "Артист"
            albumartist = None
            album = "Альбом"
            genre = "Pop"
            title = "Песня"
            disc = 1
            track = 1
            year = None
            length = 200.0
            bitrate = 256000
            images = []

        orig = local._load_tag
        local._load_tag = lambda p: FakeTag()
        try:
            rv = self.client.post(
                "/api/upload",
                data={"files": (BytesIO(b"audiobytes"), "Песня.mp3")},
                content_type="multipart/form-data",
            )
        finally:
            local._load_tag = orig
        self.assertEqual(rv.status_code, 200)
        j = rv.get_json()
        self.assertEqual(j["skipped"], [])
        self.assertEqual(j["count"], 1)
        self.assertEqual(j["imported"][0]["title"], "Песня")
        # the file really landed on disk, under the user's upload folder, with
        # its own name intact
        found = [
            os.path.join(d, f)
            for d, _s, fs in os.walk(os.path.join(self.archive, "Uploads"))
            for f in fs
        ]
        self.assertEqual([os.path.basename(x) for x in found], ["Песня.mp3"])

    def test_upload_rejects_non_audio(self):
        from io import BytesIO

        self._login()
        rv = self.client.post(
            "/api/upload",
            data={"files": (BytesIO(b"hello"), "notes.txt")},
            content_type="multipart/form-data",
        )
        self.assertEqual(rv.status_code, 200)
        j = rv.get_json()
        self.assertEqual(j["count"], 0)
        self.assertEqual(j["skipped"], ["notes.txt"])

    # -- upload quota (non-admin cap) ------------------------------------

    def _login_guest(self):
        UserManager.add("bob", "B0bpass", admin=False)
        return self.client.post(
            "/api/login", json={"username": "bob", "password": "B0bpass"}
        )

    def _upload_bytes(self, blobs):
        """POST N files whose import always succeeds (patched tag reader)."""
        from io import BytesIO

        from neezer.deezer import local

        class FakeTag:
            artist = "Up"
            albumartist = None
            album = "Al"
            genre = None
            title = "Song"
            disc = 1
            track = 1
            year = None
            length = 10.0
            bitrate = 128000
            images = []

        orig = local._load_tag
        local._load_tag = lambda p: FakeTag()
        try:
            data = {
                "files": [(BytesIO(b), f"song{i}.mp3") for i, b in enumerate(blobs)]
            }
            return self.client.post(
                "/api/upload", data=data, content_type="multipart/form-data"
            )
        finally:
            local._load_tag = orig

    def test_settings_quota_admin_only(self):
        # A guest can neither read nor change the server settings.
        self._login_guest()
        self.assertEqual(self.client.get("/api/settings").status_code, 403)
        self.assertEqual(
            self.client.post("/api/settings", json={"upload_quota_gb": 1}).status_code,
            403,
        )
        self.client.post("/api/logout")
        # The admin can read the default and set a new value that round-trips.
        self._login()
        self.assertEqual(self.client.get("/api/settings").status_code, 200)
        rv = self.client.post("/api/settings", json={"upload_quota_gb": 3})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json()["upload_quota_gb"], 3)
        self.assertEqual(
            self.client.get("/api/settings").get_json()["upload_quota_gb"], 3
        )
        # Garbage is rejected.
        self.assertEqual(
            self.client.post("/api/settings", json={"upload_quota_gb": -1}).status_code,
            400,
        )
        self.assertEqual(
            self.client.post(
                "/api/settings", json={"upload_quota_gb": "nope"}
            ).status_code,
            400,
        )

    # -- Deezer credential (ARL) -----------------------------------------

    def test_settings_never_leaks_the_arl(self):
        self._login()
        dz = self.client.get("/api/settings").get_json()["deezer"]
        self.assertTrue(dz["arl_set"])
        self.assertEqual(dz["arl_hint"], "…")  # short test ARL, still masked
        self.assertNotIn("arl", dz)
        self.assertNotIn("arl", str(dz).replace("arl_set", "").replace("arl_hint", "")
                         .replace("arl_source", ""))

    def test_set_arl_rejects_malformed(self):
        from neezer.db import Meta

        self._login()
        for bad in ["short", "x" * 40 + "\nCookie: evil", "with space " * 5]:
            rv = self.client.post("/api/settings", json={"deezer_arl": bad})
            self.assertEqual(rv.status_code, 400, bad)
        self.assertIsNone(Meta.get_or_none(Meta.key == "deezer_arl"))

    def test_set_arl_rejects_one_deezer_refuses(self):
        """A dead credential must never be stored: it would take the proxy out."""
        import neezer.deezer as dzmod
        from neezer.db import Meta

        class Refusing(dzmod.DeezerProvider):
            def check_login(self, force=False):
                return {"ok": False, "reason": "arl", "detail": "nope", "account": None}

        orig = dzmod.DeezerProvider
        dzmod.DeezerProvider = Refusing
        try:
            self._login()
            rv = self.client.post("/api/settings", json={"deezer_arl": "a" * 64})
            self.assertEqual(rv.status_code, 400)
            self.assertEqual(rv.get_json()["reason"], "arl")
        finally:
            dzmod.DeezerProvider = orig
        self.assertIsNone(Meta.get_or_none(Meta.key == "deezer_arl"))

    def test_set_arl_stores_and_overrides_the_config(self):
        import neezer.deezer as dzmod
        from neezer.db import Meta, ProviderAccount

        class Accepting(dzmod.DeezerProvider):
            def check_login(self, force=False):
                return {"ok": True, "reason": None, "detail": None, "account": "tester"}

        orig = dzmod.DeezerProvider
        dzmod.DeezerProvider = Accepting
        try:
            self._login()
            rv = self.client.post("/api/settings", json={"deezer_arl": "b" * 64})
            self.assertEqual(rv.status_code, 200)
            dz = rv.get_json()["deezer"]
            self.assertEqual(dz["arl_source"], "database")
            self.assertEqual(dz["arl_hint"], "…bbbb")
            self.assertIsNone(Meta.get_or_none(Meta.key == "deezer_arl"))
            row = ProviderAccount.get(
                ProviderAccount.provider == "deezer",
                ProviderAccount.mode == "server",
            )
            self.assertTrue(row.secret.startswith("server-arl:gcm:"))
            self.assertNotIn("b" * 64, row.secret)
            # The stored one wins when a provider is rebuilt.
            self.assertEqual(dzmod.stored_arl(), "b" * 64)
            self.app.config["DEEZER"]["enabled"] = True
            self.assertEqual(dzmod.get_provider(self.app.config).arl, "b" * 64)
            # …and clearing it falls back to the configured credential.
            rv = self.client.post("/api/settings", json={"deezer_arl": ""})
            self.assertEqual(rv.status_code, 200)
            self.assertIsNone(dzmod.stored_arl())
            self.assertIsNone(
                ProviderAccount.get(
                    ProviderAccount.provider == "deezer",
                    ProviderAccount.mode == "server",
                ).secret
            )
        finally:
            dzmod.DeezerProvider = orig

    def test_a_legacy_plaintext_arl_is_migrated_on_read(self):
        import neezer.deezer as dzmod
        from neezer.db import Meta, ProviderAccount

        Meta.create(key="deezer_arl", value="d" * 64)
        self.assertEqual(dzmod.stored_arl(), "d" * 64)
        self.assertIsNone(Meta.get_or_none(Meta.key == "deezer_arl"))
        row = ProviderAccount.get(
            ProviderAccount.provider == "deezer", ProviderAccount.mode == "server"
        )
        self.assertTrue(row.secret.startswith("server-arl:gcm:"))
        self.assertNotIn("d" * 64, row.secret)
        self.assertEqual(dzmod.stored_arl(), "d" * 64)
        self.assertEqual(Meta.select().where(Meta.key == "deezer_arl").count(), 0)

    def test_an_unreadable_stored_arl_is_ignored_not_raised(self):
        import neezer.deezer as dzmod
        from neezer.db import ProviderAccount

        dzmod.store_arl("e" * 64)
        row = ProviderAccount.get(
            ProviderAccount.provider == "deezer", ProviderAccount.mode == "server"
        )
        row.secret = "server-arl:gcm:AAAA"
        row.save()
        self.assertIsNone(dzmod.stored_arl())

        dzmod.store_arl("f" * 64)
        with mock.patch("neezer.managers.user._password_key", return_value=b"\x00" * 32):
            self.assertIsNone(dzmod.stored_arl())

    def test_deezer_status_reports_a_dead_arl(self):
        self._login()
        rv = self.client.get("/api/deezer/status")
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.get_json()["ok"])

        provider = self.app.deezer
        orig = provider.check_login
        provider.check_login = lambda force=False: {
            "ok": False, "reason": "arl", "detail": "expired", "account": None
        }
        try:
            body = self.client.get("/api/deezer/status").get_json()
            self.assertFalse(body["ok"])
            self.assertEqual(body["reason"], "arl")
            self.assertTrue(body["admin"])
            self.assertIn("Réglages", body["message"])
            # A network failure is NOT reported as a broken credential.
            provider.check_login = lambda force=False: {
                "ok": False, "reason": "network", "detail": "boom", "account": None
            }
            body = self.client.get("/api/deezer/status").get_json()
            self.assertEqual(body["reason"], "network")
            self.assertNotIn("Réglages", body["message"])
        finally:
            provider.check_login = orig

    def test_version_endpoint(self):
        rv = self.client.get("/api/version")  # no login required
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.headers["Cache-Control"], "no-store")
        body = rv.get_json()
        self.assertIn("build", body)
        self.assertIn("android", body)
        # Nothing is claimed about the Android app unless the server declares it.
        self.assertIsNone(body["android"]["version"])
        self.assertTrue(body["android"]["url"].startswith("https://"))

        self.app.config["WEBAPP"]["android_version"] = "1.4.0"
        self.app.config["WEBAPP"]["android_url"] = "javascript:alert(1)"
        body = self.client.get("/api/version").get_json()
        self.assertEqual(body["android"]["version"], "1.4.0")
        # A non-http(s) link never reaches the client (it lands in an <a>).
        self.assertTrue(body["android"]["url"].startswith("https://"))

    def test_android_apk(self):
        from neezer.webui import androidapk

        cfg = self.app.config["WEBAPP"]
        self.assertEqual(self.client.get("/api/android/apk").status_code, 401)
        self._login()
        # Nothing declared: no update, and nothing is fetched.
        with mock.patch.object(androidapk.requests, "get") as get:
            self.assertEqual(self.client.get("/api/android/apk").status_code, 404)
            get.assert_not_called()
        self.assertFalse(self.client.get("/api/version").get_json()["android"]["apk"])

        apk = os.path.join(cfg["cache_dir"], "t.apk")
        with open(apk, "wb") as fh:
            fh.write(apk_zip())
        with open(apk, "rb") as fh:
            body = fh.read()

        class Resp:
            def __init__(self, url, data, code=200, length=None):
                self.url, self._data, self.status_code = url, data, code
                self.headers = {
                    "Content-Length": str(len(data) if length is None else length)
                }

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def raise_for_status(self):
                if self.status_code >= 400:
                    raise androidapk.requests.HTTPError(str(self.status_code))

            def iter_content(self, n):
                yield self._data

        cfg["android_version"] = "v1.4.0"
        cfg["android_url"] = None
        self.assertTrue(self.client.get("/api/version").get_json()["android"]["apk"])
        asset = "https://objects.githubusercontent.com/x"

        def fetched():
            """Ask for the APK; wait for the worker the 202 points at."""
            rv = self.client.get("/api/android/apk")
            if rv.status_code == 202:
                job = androidapk.apk_job(cfg)
                job["thread"].join(10)
                rv.close()
                rv = self.client.get("/api/android/apk")
            return rv

        try:
            # A GitHub error page is not an APK: refused, nothing kept. The first
            # call starts the fetch and answers at once; the cause comes after.
            androidapk._apk_jobs.clear()
            with mock.patch.object(androidapk.requests, "get",
                                   return_value=Resp(asset, b"<html>")) as get:
                rv = self.client.get("/api/android/apk")
                # A worker that fails instantly may already be "failed" on the
                # very first answer; either way the cause arrives at once.
                if rv.status_code == 202:
                    self.assertTrue(int(rv.headers["Retry-After"]) >= 1)
                    self.assertEqual(rv.get_json()["state"], "fetching")
                    androidapk.apk_job(cfg)["thread"].join(10)
                    rv.close()
                    rv = self.client.get("/api/android/apk")
                self.assertEqual(rv.status_code, 502)
                self.assertEqual(rv.get_json()["state"], "failed")
                rv.close()
            self.assertEqual(
                get.call_args[0][0],
                "https://github.com/fnyaker/Neezer/releases/download/v1.4.0/neezer.apk",
            )
            # A redirect off GitHub is refused too.
            androidapk._apk_jobs.clear()
            with mock.patch.object(androidapk.requests, "get",
                                   return_value=Resp("https://evil.example/a", body)):
                self.assertEqual(fetched().status_code, 502)
            # The real thing: fetched once, then served from the cache.
            androidapk._apk_jobs.clear()
            with mock.patch.object(androidapk.requests, "get",
                                   return_value=Resp(asset, body)) as get:
                for _ in range(2):
                    rv = fetched()
                    self.assertEqual(rv.status_code, 200)
                    self.assertEqual(rv.data, body)
                    self.assertEqual(rv.mimetype, androidapk.APK_MIME)
                    self.assertEqual(rv.headers["X-NS-Version"], "v1.4.0")
                    rv.close()
                self.assertEqual(get.call_count, 1)
            # A fork's release link names its own repository; anything else none.
            cfg["android_url"] = "https://github.com/someone/fork/releases/latest"
            self.assertIn("/someone/fork/", androidapk.apk_source(cfg)[1])
            cfg["android_url"] = "https://example.com/app.apk"
            self.assertIsNone(androidapk.apk_source(cfg))
            # A version that is not a tag never reaches a URL.
            cfg["android_url"] = None
            cfg["android_version"] = "../../x"
            self.assertIsNone(androidapk.apk_source(cfg))
            # An operator's own build is served as is, without asking anyone.
            cfg["android_version"] = "v1.4.0"
            cfg["android_apk"] = apk
            with mock.patch.object(androidapk.requests, "get") as get:
                rv = self.client.get("/api/android/apk")
                self.assertEqual(rv.data, body)
                rv.close()
                get.assert_not_called()
            # …but a file that is not an APK is refused, never served.
            with open(apk, "wb") as fh:
                fh.write(b"PK\x03\x04 pas une application")
            with mock.patch.object(androidapk.requests, "get") as get:
                rv = self.client.get("/api/android/apk")
                self.assertEqual(rv.status_code, 502)
                self.assertIn("APK", rv.get_json()["error"])
                rv.close()
                get.assert_not_called()
        finally:
            androidapk._apk_jobs.clear()
            cfg["android_version"] = None
            cfg["android_url"] = None
            cfg["android_apk"] = None
            os.remove(apk)

    def test_android_version_declares_the_two_channels_separately(self):
        """The WebView object keeps its exact shape, and `native` is added beside
        it. An old server has no `native`: that is what the native app reads as
        "mise à jour indisponible"."""
        from neezer.webui import androidapk

        cfg = self.app.config["WEBAPP"]
        self._login()
        body = self.client.get("/api/version").get_json()["android"]
        self.assertIsNone(body["version"])
        self.assertFalse(body["apk"])
        self.assertIsNone(body["native"]["version"])
        self.assertFalse(body["native"]["apk"])
        self.assertEqual(body["native"]["abis"], list(androidapk.NATIVE_ABIS))

        apk = os.path.join(cfg["cache_dir"], "native-local.apk")
        with open(apk, "wb") as fh:
            fh.write(apk_zip())
        try:
            cfg["android_version"] = "1.6.2"
            cfg["android_native_version"] = "1.6.3"
            cfg["android_native_apk"] = apk
            body = self.client.get("/api/version").get_json()["android"]
            # The WebView channel is untouched by the native one.
            self.assertEqual(body["version"], "1.6.2")
            self.assertEqual(body["native"]["version"], "1.6.3")
            self.assertTrue(body["native"]["apk"])
            # A native version alone never makes the WebView channel claim one,
            # and a WebView version alone never makes the native channel claim
            # one (that is the case tested at the top).
            cfg["android_version"] = None
            cfg["android_native_version"] = None
            body = self.client.get("/api/version").get_json()["android"]
            self.assertIsNone(body["version"])
            self.assertFalse(body["apk"])
            self.assertIsNone(body["native"]["version"])
            self.assertFalse(body["native"]["apk"])
        finally:
            cfg["android_version"] = None
            cfg["android_native_version"] = None
            cfg["android_native_apk"] = None
            os.remove(apk)

    def test_android_native_apk_is_its_own_channel(self):
        """`/api/android/native-apk` serves the native APK and never the WebView
        one, picks the device's split, and says "unavailable" on a channel the
        server does not publish."""
        from neezer.webui import androidapk

        cfg = self.app.config["WEBAPP"]
        self.assertEqual(self.client.get("/api/android/native-apk").status_code, 401)
        self._login()
        # A WebView version is declared, but no native one: the native route
        # must NOT fall back to neezer.apk.
        cfg["android_version"] = "1.6.2"
        cfg["android_url"] = None
        with mock.patch.object(androidapk.requests, "get") as get:
            rv = self.client.get("/api/android/native-apk?abi=arm64-v8a")
            self.assertEqual(rv.status_code, 404)
            self.assertIn("native", rv.get_json()["error"])
            get.assert_not_called()
        self.assertFalse(self.client.get("/api/version").get_json()["android"]["native"]["apk"])

        apk = os.path.join(cfg["cache_dir"], "native.t.apk")
        with open(apk, "wb") as fh:
            fh.write(apk_zip())
        with open(apk, "rb") as fh:
            body = fh.read()

        class Resp:
            def __init__(self, url, data, code=200):
                self.url, self._data, self.status_code = url, data, code
                self.headers = {"Content-Length": str(len(data))}

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def raise_for_status(self):
                if self.status_code >= 400:
                    error = androidapk.requests.HTTPError(str(self.status_code))
                    error.response = self
                    raise error

            def iter_content(self, n):
                yield self._data

        cfg["android_native_version"] = "v1.6.3"
        cfg["android_native_apk"] = apk
        try:
            # The operator's own universal build answers every ABI.
            with mock.patch.object(androidapk.requests, "get") as get:
                for abi in ("arm64-v8a", "", "made-up-abi"):
                    rv = self.client.get(f"/api/android/native-apk?abi={abi}")
                    self.assertEqual(rv.status_code, 200, abi)
                    self.assertEqual(rv.data, body)
                    self.assertEqual(rv.headers["X-NS-Version"], "v1.6.3")
                    self.assertEqual(rv.mimetype, androidapk.APK_MIME)
                    rv.close()
                get.assert_not_called()

            cfg["android_native_apk"] = None
            asset = "https://objects.githubusercontent.com/native"
            # A split is asked for by name; the universal one when the device's
            # ABI is not one of ours.
            for abi, wanted in (
                ("arm64-v8a", "neezer-native-arm64-v8a.apk"),
                ("x86_64", "neezer-native-x86_64.apk"),
                ("mips", "neezer-native.apk"),
            ):
                androidapk._apk_jobs.clear()
                with mock.patch.object(androidapk.requests, "get",
                                       return_value=Resp(asset, body)) as get:
                    rv = self.client.get(f"/api/android/native-apk?abi={abi}")
                    if rv.status_code == 202:
                        androidapk.native_apk_job(cfg, abi)["thread"].join(10)
                        rv.close()
                        rv = self.client.get(f"/api/android/native-apk?abi={abi}")
                    self.assertEqual(rv.status_code, 200, abi)
                    self.assertEqual(rv.data, body)
                    self.assertEqual(
                        get.call_args[0][0],
                        "https://github.com/fnyaker/Neezer/releases/download/"
                        f"v1.6.3/{wanted}",
                    )
                    rv.close()

            # A release without splits answers 404 for the split: the universal
            # APK is fetched instead, once. (The universal file cached by the
            # `mips` probe above would otherwise answer this ABI at once — which
            # is the behaviour proved right after this block.)
            for stale in glob.glob(
                os.path.join(cfg["cache_dir"], "android", "neezer-native-*.apk")
            ):
                os.remove(stale)
            androidapk._apk_jobs.clear()
            with mock.patch.object(
                androidapk.requests,
                "get",
                side_effect=[Resp(asset, b"missing", code=404), Resp(asset, body)],
            ) as get:
                rv = self.client.get("/api/android/native-apk?abi=arm64-v8a")
                if rv.status_code == 202:
                    androidapk.native_apk_job(cfg, "arm64-v8a")["thread"].join(10)
                    rv.close()
                    rv = self.client.get("/api/android/native-apk?abi=arm64-v8a")
                self.assertEqual(rv.status_code, 200)
                self.assertEqual(rv.data, body)
                urls = [call[0][0] for call in get.call_args_list]
                self.assertTrue(urls[0].endswith("neezer-native-arm64-v8a.apk"))
                self.assertTrue(urls[-1].endswith("neezer-native.apk"))
                rv.close()

            # The two families never delete each other's cache entry.
            self.assertFalse(
                androidapk.WEBVIEW.owns_cache_entry("neezer-native-v1.6.3-arm64-v8a.apk")
            )
            self.assertFalse(
                androidapk.NATIVE.owns_cache_entry("neezer-v1.6.2.apk")
            )
            self.assertTrue(androidapk.WEBVIEW.owns_cache_entry("neezer-v1.6.2.apk"))
            self.assertTrue(
                androidapk.NATIVE.owns_cache_entry("neezer-native-v1.6.3-x86_64.apk")
            )
        finally:
            androidapk._apk_jobs.clear()
            cfg["android_version"] = None
            cfg["android_native_version"] = None
            cfg["android_native_apk"] = None
            os.remove(apk)

    def test_a_corrupt_cached_apk_is_fetched_again(self):
        """The reported bug: a file already in the cache was served for ever,
        whatever it contained, so a partial or corrupted download reached the
        phone and the app answered "Le fichier reçu n'est pas une application
        valide". A cache entry is checked before every serve; a bad one is
        dropped and fetched again."""
        from neezer.webui import androidapk

        cfg = self.app.config["WEBAPP"]
        self._login()
        cfg["android_version"] = "v1.4.0"
        cfg["android_url"] = None
        cfg["android_apk"] = None
        dest = androidapk._cache_path(cfg, "v1.4.0")
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        with open(dest, "wb") as fh:
            fh.write(apk_zip()[:20000])
        body = apk_zip(b"fresh")

        class Resp:
            def __init__(self, data):
                self.url = "https://objects.githubusercontent.com/x"
                self.status_code = 200
                self.headers = {"Content-Length": str(len(data))}
                self._data = data

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def raise_for_status(self):
                pass

            def iter_content(self, n):
                yield self._data

        androidapk._apk_jobs.clear()
        try:
            with mock.patch.object(
                androidapk.requests, "get", return_value=Resp(body)
            ) as get:
                rv = self.client.get("/api/android/apk")
                self.assertEqual(rv.status_code, 202)
                rv.close()
                androidapk.apk_job(cfg)["thread"].join(10)
                served = self.client.get("/api/android/apk")
                self.assertEqual(served.status_code, 200)
                self.assertEqual(served.data, body)
                served.close()
                self.assertEqual(get.call_count, 1)
        finally:
            androidapk._apk_jobs.clear()
            cfg["android_version"] = None
            cfg["android_apk"] = None
            if os.path.exists(dest):
                os.remove(dest)

    def test_a_truncated_download_is_never_published(self):
        """A body short of what it announced, or half a zip with the length it
        claims, stays in `.part` and disappears: the app is told the fetch
        failed instead of receiving a broken APK."""
        from neezer.webui import androidapk

        cfg = self.app.config["WEBAPP"]
        self._login()
        cfg["android_version"] = "v1.4.0"
        cfg["android_url"] = None
        cfg["android_apk"] = None
        body = apk_zip()
        folder = os.path.dirname(androidapk._cache_path(cfg, "v1.4.0"))
        dest = androidapk._cache_path(cfg, "v1.4.0")

        class Resp:
            def __init__(self, data, length):
                self.url = "https://objects.githubusercontent.com/x"
                self.status_code = 200
                self.headers = {"Content-Length": str(length)}
                self._data = data

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def raise_for_status(self):
                pass

            def iter_content(self, n):
                yield self._data

        def fetched():
            rv = self.client.get("/api/android/apk")
            if rv.status_code == 202:
                androidapk.apk_job(cfg)["thread"].join(10)
                rv.close()
                rv = self.client.get("/api/android/apk")
            return rv

        try:
            for data, length in ((body, len(body) + 4096), (body[: len(body) // 2], None)):
                androidapk._apk_jobs.clear()
                with mock.patch.object(
                    androidapk.requests,
                    "get",
                    return_value=Resp(data, len(data) if length is None else length),
                ):
                    rv = fetched()
                    self.assertEqual(rv.status_code, 502)
                    self.assertEqual(rv.get_json()["state"], "failed")
                    rv.close()
                self.assertFalse(os.path.exists(dest), "a broken download was published")
                self.assertEqual(
                    [n for n in os.listdir(folder) if n.endswith(".part")], []
                )
        finally:
            androidapk._apk_jobs.clear()
            cfg["android_version"] = None

    def test_a_zip_without_android_manifest_is_refused(self):
        """A zip is not an APK: the manifest must be there, and be Android's
        binary XML. A GitHub page zipped up (or a truncated manifest) never
        reaches the phone."""
        from neezer.webui import androidapk

        cache = self.app.config["WEBAPP"]["cache_dir"]
        for payload in (b"", b"x" * 64):
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as archive:
                archive.writestr("AndroidManifest.xml", payload)
                archive.writestr("classes.dex", b"\x00" * (64 * 1024))
            path = os.path.join(cache, "plain.apk")
            with open(path, "wb") as fh:
                fh.write(buf.getvalue())
            try:
                self.assertIsNotNone(androidapk._apk_problem(path))
            finally:
                os.remove(path)
        path = os.path.join(cache, "no-manifest.apk")
        with open(path, "wb") as fh:
            fh.write(b"PK\x03\x04" + b"\x00" * (64 * 1024))
        try:
            self.assertIsNotNone(androidapk._apk_problem(path))
            self.assertIsNotNone(androidapk._apk_problem(path, deep=True))
        finally:
            os.remove(path)
        path = os.path.join(cache, "real.apk")
        with open(path, "wb") as fh:
            fh.write(apk_zip())
        try:
            self.assertIsNone(androidapk._apk_problem(path))
            self.assertIsNone(androidapk._apk_problem(path, deep=True))
        finally:
            os.remove(path)

    def test_two_devices_share_one_apk_download(self):
        """The first tap starts the fetch and answers at once; a second device
        arriving during it is told to come back instead of queueing behind a
        global lock, and the file is served as soon as it is there."""
        from neezer.webui import androidapk

        cfg = self.app.config["WEBAPP"]
        body = apk_zip()
        gate, fetched = threading.Event(), threading.Event()

        class SlowResp:
            def __init__(self, url, data):
                self.url, self._data = url, data
                self.status_code = 200
                self.headers = {"Content-Length": str(len(data))}

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def raise_for_status(self):
                pass

            def iter_content(self, n):
                gate.wait(60)
                fetched.set()
                yield self._data

        self._login()
        cfg["android_version"] = "v1.4.0"
        cfg["android_url"] = None
        cfg["android_apk"] = None
        androidapk._apk_jobs.clear()
        asset = "https://objects.githubusercontent.com/x"
        try:
            with mock.patch.object(
                androidapk.requests, "get", return_value=SlowResp(asset, body)
            ) as get:
                first = self.client.get("/api/android/apk")
                self.assertFalse(fetched.is_set(), "the first client waited for the download")
                second = self.client.get("/api/android/apk")
                self.assertFalse(fetched.is_set(), "the second client waited for the download")
                gate.set()
                self.assertEqual(first.status_code, 202, first.get_data(as_text=True))
                self.assertEqual(first.get_json()["state"], "fetching")
                self.assertEqual(second.status_code, 202)
                self.assertGreaterEqual(int(second.headers["Retry-After"]), 1)
                androidapk.apk_job(cfg)["thread"].join(30)
                self.assertEqual(get.call_count, 1, "two devices, one download")
                served = self.client.get("/api/android/apk")
                self.assertEqual(served.status_code, 200)
                self.assertEqual(served.data, body)
                self.assertEqual(served.headers["X-NS-Version"], "v1.4.0")
                served.close()
            self.assertEqual(get.call_count, 1)
        finally:
            gate.set()
            androidapk._apk_jobs.clear()
            cfg["android_version"] = None
            cfg["android_url"] = None

    def test_android_apk_does_not_retry_the_pre_rebrand_name(self):
        """The workflow publishes `neezer.apk` only; a 404 on it is a failure,
        never a second request under the old `nsupysonic.apk` name."""
        from neezer.webui import androidapk

        cache = tempfile.mkdtemp()
        cfg = {
            "cache_dir": cache,
            "android_version": "v1.4.0",
            "android_url": None,
            "android_apk": None,
        }
        calls = []

        def fake(url, dest, channel=None):
            calls.append(url)
            response = androidapk.requests.Response()
            response.status_code = 404
            raise androidapk.requests.HTTPError("404", response=response)

        try:
            with mock.patch.object(androidapk, "_download", side_effect=fake):
                with self.assertRaises(androidapk.requests.HTTPError):
                    androidapk.fetch_apk(cfg)
            self.assertEqual(
                calls,
                [
                    "https://github.com/fnyaker/Neezer/releases/download/v1.4.0/neezer.apk",
                ],
            )
        finally:
            shutil.rmtree(cache, ignore_errors=True)

    def test_upload_quota_blocks_guest(self):
        # ~250 byte budget for non-admins.
        self._login()
        self.client.post(
            "/api/settings", json={"upload_quota_gb": 250 / 1024**3}
        )
        self.client.post("/api/logout")

        self._login_guest()
        rv = self._upload_bytes([b"x" * 100, b"x" * 100, b"x" * 100])
        self.assertEqual(rv.status_code, 200)
        j = rv.get_json()
        # Two fit under the cap, the third is refused (not saved).
        self.assertEqual(j["count"], 2)
        self.assertTrue(j["quota_exceeded"])
        self.assertEqual(len(j["skipped"]), 1)
        self.assertLessEqual(j["used"], j["quota"])

        # Usage endpoint reflects the two accepted files for this guest.
        usage = self.client.get("/api/upload/usage").get_json()
        self.assertFalse(usage["unlimited"])
        self.assertEqual(usage["used"], 200)
        self.assertEqual(usage["quota"], j["quota"])

        # A further upload that would exceed the remaining room is blocked too.
        rv = self._upload_bytes([b"x" * 100])
        self.assertEqual(rv.get_json()["count"], 0)
        self.assertTrue(rv.get_json()["quota_exceeded"])

    def test_upload_quota_admin_unlimited(self):
        # Even with a tiny cap set, the admin uploads without limit.
        self._login()
        self.client.post("/api/settings", json={"upload_quota_gb": 250 / 1024**3})
        rv = self._upload_bytes([b"x" * 100, b"x" * 100, b"x" * 100])
        j = rv.get_json()
        self.assertEqual(j["count"], 3)
        self.assertNotIn("quota_exceeded", j)  # unlimited: no quota bookkeeping
        usage = self.client.get("/api/upload/usage").get_json()
        self.assertTrue(usage["unlimited"])

    def test_favorite_local_track_stars_locally(self):
        from neezer.db import StarredTrack

        self._login()
        t = self._make_local_track()
        rv = self.client.post("/api/favorite", json={"deezer_id": str(t.id), "on": True})
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.get_json()["local"])
        self.assertEqual(
            StarredTrack.select().where(StarredTrack.starred == t.id).count(), 1
        )
        # The local star shows up in the favorites endpoints too.
        ids = self.client.get("/api/me/favorite-ids").get_json()["ids"]
        self.assertIn(str(t.id), ids)
        favs = self.client.get("/api/me/favorites").get_json()["tracks"]
        self.assertTrue(any(x.get("local") and x["deezer_id"] == str(t.id) for x in favs))

    def test_listen_never_reports_to_deezer(self):
        # Even with the old switch on, a play is counted here and goes nowhere.
        self._login()
        rv = self.client.post(
            "/api/listen",
            json={"deezer_id": "1", "listened": 42, "next_id": "2",
                  "context": {"kind": "flow"}, "shuffle": True},
        )
        self.assertEqual(rv.status_code, 204)

    def test_listen_invalid_id(self):
        self._login()
        rv = self.client.post("/api/listen", json={"deezer_id": "abc"})
        self.assertEqual(rv.status_code, 400)

    def test_a_guest_cannot_report_a_listen_on_someone_elses_upload(self):
        from neezer.db import ListenEvent, Track, User

        self._login()
        t = self._make_local_track("Private Play")
        Track.update(owner=User.get(User.name == "alice").id).where(
            Track.id == t.id).execute()
        self.client.post("/api/logout")
        UserManager.add("bob", "B0bpass", admin=False)
        self.client.post("/api/login", json={"username": "bob", "password": "B0bpass"})
        before = ListenEvent.select().count()
        rv = self.client.post("/api/listen", json={"deezer_id": str(t.id), "listened": 200})
        self.assertEqual(rv.status_code, 404)
        self.assertEqual(ListenEvent.select().count(), before)

    def test_search_playlists(self):
        self._login()
        data = self.client.get("/api/search?q=foo").get_json()
        self.assertIn("playlists", data)

    # -- entity favorites -----------------------------------------------

    def test_favorite_album(self):
        self._login()
        rv = self.client.post(
            "/api/favorite/album",
            json={"deezer_id": "10", "on": True, "title": "Bar", "artist": "Foo"},
        )
        self.assertEqual(rv.status_code, 200)
        ids = self.client.get("/api/me/favorite-ids").get_json()
        self.assertEqual(ids["albums"], ["10"])

    def test_favorite_artist_toggle_off(self):
        self._login()
        body = {"deezer_id": "9", "title": "Foo"}
        self.client.post("/api/favorite/artist", json=dict(body, on=True))
        self.assertEqual(self.client.get("/api/me/favorite-ids").get_json()["artists"], ["9"])
        self.client.post("/api/favorite/artist", json=dict(body, on=False))
        self.assertEqual(self.client.get("/api/me/favorite-ids").get_json()["artists"], [])

    def test_favorite_unknown_kind(self):
        self._login()
        rv = self.client.post("/api/favorite/wat", json={"deezer_id": "1"})
        self.assertEqual(rv.status_code, 400)

    # -- playlist CRUD (DB-backed, Deezer-mirrored) ---------------------

    def _create_playlist(self, title="New", tracks=None):
        return self.client.post(
            "/api/playlists", json={"title": title, "tracks": tracks or []}
        ).get_json()

    def test_create_playlist(self):
        self._login()
        body = self._create_playlist("New", ["1", "2"])
        self.assertIn("id", body)  # the Playlist UUID
        self.assertIsNone(body["deezer_id"])  # a local playlist
        data = self.client.get("/api/playlist/" + body["id"]).get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["1", "2"])

    def test_create_playlist_requires_title(self):
        self._login()
        rv = self.client.post("/api/playlists", json={"title": "  "})
        self.assertEqual(rv.status_code, 400)

    def test_add_remove_playlist_tracks(self):
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.client.post(f"/api/playlist/{pid}/tracks", json={"tracks": ["1", "2"]})
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["1", "2"])
        self.assertTrue(data["playlist"]["editable"])
        # remove one by its id
        self.client.delete(f"/api/playlist/{pid}/tracks", json={"tracks": ["1"]})
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["2"])

    # -- archiving is event-driven ---------------------------------------
    # "Something became mine" is the trigger; there is deliberately no timer
    # anywhere. These pin the events down one by one, because a silently
    # unhooked one only shows up the day Deezer removes the track.

    def test_starring_a_track_archives_it(self):
        self._login()
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self.assertEqual(self.app.deezer_prefetch.ids, ["1"])

    def test_unstarring_archives_nothing(self):
        self._login()
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self.app.deezer_prefetch.ids.clear()
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": False})
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_an_already_archived_track_is_not_queued_again(self):
        """Otherwise every star would cost a pointless trip through the download
        queue, and re-starring a 4000-track library would flood it."""
        self._login()
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        track = Track.get(Track.deezer_id == "1")
        os.makedirs(os.path.dirname(track.path), exist_ok=True)
        with open(track.path, "wb") as fh:
            fh.write(b"flac")

        self.app.deezer_prefetch.ids.clear()
        self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_creating_a_playlist_archives_its_tracks(self):
        self._login()
        self._create_playlist("PL", ["1", "2"])
        self.assertEqual(sorted(self.app.deezer_prefetch.ids), ["1", "2"])

    def test_adding_tracks_to_a_playlist_archives_them(self):
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.app.deezer_prefetch.ids.clear()
        self.client.post(f"/api/playlist/{pid}/tracks", json={"tracks": ["1", "2"]})
        self.assertEqual(sorted(self.app.deezer_prefetch.ids), ["1", "2"])

    def test_removing_tracks_from_a_playlist_archives_nothing(self):
        self._login()
        pid = self._create_playlist("PL", ["1", "2"])["id"]
        self.app.deezer_prefetch.ids.clear()
        self.client.delete(f"/api/playlist/{pid}/tracks", json={"indexes": [0]})
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_favoriting_an_album_archives_the_whole_album(self):
        from neezer.deezer import backfill

        thread = backfill.archive_entity(self.app, self.app.deezer, "album", "10")
        thread.join(timeout=5)
        # MockGW's full tracklist, not the 1-track album *page*.
        self.assertEqual(
            self.app.deezer_prefetch.ids, ["1", "2", "3", "4", "5"]
        )

    def test_favoriting_a_playlist_archives_the_whole_playlist(self):
        from neezer.deezer import backfill

        thread = backfill.archive_entity(self.app, self.app.deezer, "playlist", "77")
        thread.join(timeout=5)
        self.assertEqual(self.app.deezer_prefetch.ids, ["1", "2", "3", "4", "5"])

    def test_favoriting_an_artist_archives_nothing_by_default(self):
        """A whole discography per heart is the person's choice (an imported
        account follows dozens of artists at once), not a default."""
        from neezer.deezer import backfill, rules

        rules.invalidate()
        self.assertFalse(rules.load(self.app)["on_fav_artist"])
        self.assertIsNone(backfill.archive_entity(self.app, self.app.deezer, "artist", "9"))
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_favoriting_an_artist_archives_the_whole_discography(self):
        """Every track of every official release — and each one only once, even
        though gw lists the same record under several tabs/editions. (Off by
        default since starring an artist means following it: switched on.)"""
        from neezer.deezer import backfill, rules

        rules.save({"on_fav_artist": True})
        thread = backfill.archive_entity(self.app, self.app.deezer, "artist", "9")
        thread.join(timeout=5)
        # Albums 10 and 11 (10 listed twice), 5 tracks each, same ids: one pass.
        self.assertEqual(self.app.deezer_prefetch.ids, ["1", "2", "3", "4", "5"])

    def test_an_unreadable_release_does_not_abort_the_discography(self):
        from neezer.deezer import backfill, rules

        rules.save({"on_fav_artist": True})
        real = self.app.deezer.get_album_tracks

        def flaky(alb_id):
            if str(alb_id) == "10":
                raise RuntimeError("gw hiccup")
            return real(alb_id)

        self.app.deezer.get_album_tracks = flaky
        from neezer.deezer import rules

        rules.save({"on_fav_artist": True})
        thread = backfill.archive_entity(self.app, self.app.deezer, "artist", "9")
        thread.join(timeout=5)
        # Album 11 still got archived.
        self.assertEqual(self.app.deezer_prefetch.ids, ["1", "2", "3", "4", "5"])

    def test_a_full_queue_is_waited_out_not_dropped(self):
        """The queue holds a few thousand entries and a discography can be
        larger. The overflow must wait for room, never vanish."""
        from neezer.deezer import backfill

        accepted = []
        room = [2]  # the queue takes 2 ids, then 2 more, …

        def picky(ids, priority=None):
            ids = list(ids)[: room[0]]
            accepted.extend(ids)
            return len(ids)

        self.app.deezer_prefetch.download_ids = picky
        original_delay = backfill.QUEUE_RETRY_DELAY
        backfill.QUEUE_RETRY_DELAY = 0
        try:
            n = backfill._queue_all(self.app, ["1", "2", "3", "4", "5"], "test")
        finally:
            backfill.QUEUE_RETRY_DELAY = original_delay
        self.assertEqual(n, 5)
        self.assertEqual(accepted, ["1", "2", "3", "4", "5"])

    def test_a_full_queue_stops_waiting_when_archiving_is_turned_off(self):
        """Otherwise the feeder thread would spin forever on a switch its owner
        has already flipped."""
        from neezer.deezer import backfill

        self.app.deezer_prefetch.download_ids = lambda ids, priority=None: 0
        self.app.config["DEEZER"]["archive_library"] = False
        try:
            self.assertEqual(backfill._queue_all(self.app, ["1", "2"], "test"), 0)
        finally:
            self.app.config["DEEZER"]["archive_library"] = True

    def test_the_favorite_endpoint_triggers_the_entity_archive(self):
        from neezer.deezer import backfill

        calls = []
        original = backfill.archive_entity
        backfill.archive_entity = lambda app, prov, kind, did: calls.append((kind, did))
        try:
            self._login()
            self.client.post("/api/favorite/album", json={"deezer_id": "10", "on": True, "title": "Bar", "artist": "Foo"})
            self.client.post("/api/favorite/playlist", json={"deezer_id": "7", "on": True})
            self.client.post("/api/favorite/artist", json={"deezer_id": "9", "on": True, "title": "Foo"})
            # …and unfavoriting must not queue a download.
            self.client.post("/api/favorite/album", json={"deezer_id": "10", "on": False})
        finally:
            backfill.archive_entity = original
        self.assertEqual(
            calls, [("album", "10"), ("playlist", "7"), ("artist", "9")]
        )

    def test_archiving_can_be_turned_off_entirely(self):
        """`archive_library = no` must silence the events too, not just the
        nightly sweep — otherwise the setting is a lie."""
        self._login()
        self.app.config["DEEZER"]["archive_library"] = False
        try:
            self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
            self._create_playlist("PL", ["2"])
        finally:
            self.app.config["DEEZER"]["archive_library"] = True
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_remove_playlist_track_by_index(self):
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.client.post(f"/api/playlist/{pid}/tracks", json={"tracks": ["1", "2", "3"]})
        self.client.delete(f"/api/playlist/{pid}/tracks", json={"indexes": [1]})
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["1", "3"])

    def test_remove_playlist_bad_indexes_400(self):
        # A non-numeric index must 400, not 500 (int() ValueError).
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.client.post(f"/api/playlist/{pid}/tracks", json={"tracks": ["1"]})
        rv = self.client.delete(f"/api/playlist/{pid}/tracks", json={"indexes": ["x"]})
        self.assertEqual(rv.status_code, 400)

    def test_edit_playlist_non_string_title_is_refused(self):
        # A wrong type is a 400, never a 500 (.strip() AttributeError) and never
        # a silently ignored value: the JSON contract says str (§5.2).
        self._login()
        pid = self._create_playlist("Keep")["id"]
        rv = self.client.patch(f"/api/playlist/{pid}", json={"title": 123})
        self.assertEqual(rv.status_code, 400)
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual(data["playlist"]["title"], "Keep")  # unchanged

    def test_playlist_mixes_local_and_deezer(self):
        self._login()
        loc = self._make_local_track("Mixtape")
        pid = self._create_playlist("Mix")["id"]
        self.client.post(
            f"/api/playlist/{pid}/tracks", json={"tracks": [str(loc.id), "1"]}
        )
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        uids = [t["deezer_id"] for t in data["tracks"]]
        self.assertIn(str(loc.id), uids)  # local file present (uid == UUID)
        self.assertIn("1", uids)  # Deezer track present
        self.assertTrue(any(t.get("local") for t in data["tracks"]))

    def test_reorder_playlist(self):
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.client.post(
            f"/api/playlist/{pid}/tracks", json={"tracks": ["1", "2", "3"]}
        )
        rv = self.client.put(
            f"/api/playlist/{pid}/order", json={"tracks": ["3", "1", "2"]}
        )
        self.assertEqual(rv.status_code, 200)
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["3", "1", "2"])

    def test_reorder_playlist_keeps_duplicates(self):
        # A playlist may hold the same track twice; a reorder must keep BOTH
        # occurrences (they used to be collapsed into one).
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.client.post(
            f"/api/playlist/{pid}/tracks", json={"tracks": ["1", "2", "1"]}
        )
        rv = self.client.put(
            f"/api/playlist/{pid}/order", json={"tracks": ["1", "1", "2"]}
        )
        self.assertEqual(rv.status_code, 200)
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["1", "1", "2"])

    def test_reorder_playlist_keeps_omitted_tracks(self):
        # Tracks the client forgot to list survive, appended at the end.
        self._login()
        pid = self._create_playlist("PL")["id"]
        self.client.post(
            f"/api/playlist/{pid}/tracks", json={"tracks": ["1", "2", "3"]}
        )
        rv = self.client.put(f"/api/playlist/{pid}/order", json={"tracks": ["2"]})
        self.assertEqual(rv.status_code, 200)
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual([t["deezer_id"] for t in data["tracks"]], ["2", "1", "3"])

    def test_rename_playlist(self):
        self._login()
        pid = self._create_playlist("Old")["id"]
        rv = self.client.patch(
            f"/api/playlist/{pid}", json={"title": "Renamed", "description": "hey"}
        )
        self.assertEqual(rv.status_code, 200)
        data = self.client.get(f"/api/playlist/{pid}").get_json()
        self.assertEqual(data["playlist"]["title"], "Renamed")
        self.assertEqual(data["playlist"]["description"], "hey")

    def test_delete_playlist(self):
        self._login()
        body = self._create_playlist("PL", ["1"])
        rv = self.client.delete(f"/api/playlist/{body['id']}")
        self.assertEqual(rv.status_code, 200)
        from neezer.db import Playlist

        self.assertEqual(Playlist.select().count(), 0)

    # -- Flow customization ---------------------------------------------

    # -- download (pre-archive) -----------------------------------------

    def test_download(self):
        self._login()
        rv = self.client.post("/api/download", json={"ids": ["1", "2", "bad"]})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json()["queued"], 2)  # "bad" rejected
        self.assertEqual(self.app.deezer_prefetch.ids, ["1", "2"])

    # -- podcast progress & markers --------------------------------------

    def _make_episode(self, duration=1800, with_file=False, deezer_id="555"):
        from neezer.db import PodcastChannel, PodcastEpisode

        alice = User.get(name="alice")
        channel = PodcastChannel.create(
            user=alice, url="https://feed.example/x", title="Mon Show", deezer_id="99"
        )
        path = None
        if with_file:
            d = os.path.join(self.archive, "Podcasts", "Mon Show")
            os.makedirs(d, exist_ok=True)
            path = os.path.join(d, "ep.mp3")
            with open(path, "wb") as fh:
                fh.write(b"episodeaudio")
        episode = PodcastEpisode.create(
            channel=channel,
            title="Episode 1",
            duration=duration,
            deezer_id=deezer_id,
            path=path,
            status="completed" if with_file else "new",
        )
        return channel, episode

    def test_podcast_progress_roundtrip(self):
        from neezer.db import PodcastEpisode

        self._login()
        _, ep = self._make_episode()
        rv = self.client.post(
            "/api/podcast/progress",
            json={"episode_id": str(ep.id), "position": 300, "duration": 1800},
        )
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(rv.get_json()["finished"])

        data = self.client.get("/api/podcast/progress").get_json()["progress"]
        self.assertEqual(data[str(ep.id)]["position"], 300)
        self.assertEqual(data[str(ep.id)]["duration"], 1800)
        self.assertFalse(data[str(ep.id)]["finished"])
        # Admin position mirrors into the legacy offset; nothing goes to Deezer.
        self.assertEqual(PodcastEpisode[ep.id].play_offset, 300)
        gw = self.app.deezer.dz.gw

        # A later save overwrites (upsert, no duplicate rows).
        self.client.post(
            "/api/podcast/progress",
            json={"episode_id": str(ep.id), "position": 400, "duration": 1800},
        )
        data = self.client.get("/api/podcast/progress").get_json()["progress"]
        self.assertEqual(data[str(ep.id)]["position"], 400)

    def test_podcast_progress_finish_near_end(self):
        from neezer.db import PodcastEpisode

        self._login()
        _, ep = self._make_episode(duration=1000)
        rv = self.client.post(
            "/api/podcast/progress",
            json={"episode_id": str(ep.id), "position": 995, "duration": 1000},
        )
        self.assertTrue(rv.get_json()["finished"])
        data = self.client.get("/api/podcast/progress").get_json()["progress"]
        self.assertTrue(data[str(ep.id)]["finished"])
        # A finished episode clears the legacy resume offset.
        self.assertEqual(PodcastEpisode[ep.id].play_offset, 0)

    def test_podcast_progress_invalid(self):
        self._login()
        rv = self.client.post(
            "/api/podcast/progress", json={"episode_id": "junk", "position": 10}
        )
        self.assertEqual(rv.status_code, 404)
        _, ep = self._make_episode()
        rv = self.client.post(
            "/api/podcast/progress",
            json={"episode_id": str(ep.id), "position": "NaN"},
        )
        self.assertEqual(rv.status_code, 400)
        rv = self.client.post(
            "/api/podcast/progress",
            json={"episode_id": str(ep.id), "position": -5},
        )
        self.assertEqual(rv.status_code, 400)

    def test_podcast_markers_crud(self):
        self._login()
        channel, ep = self._make_episode()
        rv = self.client.post(
            "/api/podcast/episode/" + str(ep.id) + "/markers",
            json={"position": 125, "label": "Passage intéressant"},
        )
        self.assertEqual(rv.status_code, 200)
        marker = rv.get_json()["marker"]
        self.assertEqual(marker["position"], 125)
        self.assertEqual(marker["label"], "Passage intéressant")

        # Unlabelled marker; list comes back ordered by position.
        self.client.post(
            "/api/podcast/episode/" + str(ep.id) + "/markers", json={"position": 42}
        )
        lst = self.client.get(
            "/api/podcast/episode/" + str(ep.id) + "/markers"
        ).get_json()["markers"]
        self.assertEqual([m["position"] for m in lst], [42, 125])

        # The whole-show endpoint groups them by episode.
        grouped = self.client.get(
            "/api/podcast/" + str(channel.id) + "/markers"
        ).get_json()["markers"]
        self.assertEqual(len(grouped[str(ep.id)]), 2)

        rv = self.client.delete("/api/podcast/marker/" + marker["id"])
        self.assertEqual(rv.status_code, 204)
        lst = self.client.get(
            "/api/podcast/episode/" + str(ep.id) + "/markers"
        ).get_json()["markers"]
        self.assertEqual([m["position"] for m in lst], [42])

    def test_podcast_markers_are_private(self):
        self._login()
        _, ep = self._make_episode()
        rv = self.client.post(
            "/api/podcast/episode/" + str(ep.id) + "/markers", json={"position": 60}
        )
        mid = rv.get_json()["marker"]["id"]

        UserManager.add("carol", "C4rol", admin=False)
        self.client.post("/api/logout")
        self.client.post("/api/login", json={"username": "carol", "password": "C4rol"})
        # Another user sees no markers on the same episode…
        lst = self.client.get(
            "/api/podcast/episode/" + str(ep.id) + "/markers"
        ).get_json()["markers"]
        self.assertEqual(lst, [])
        # …and cannot delete someone else's marker.
        self.assertEqual(
            self.client.delete("/api/podcast/marker/" + mid).status_code, 404
        )

    def test_podcast_marker_from_an_older_native_app_is_stored_in_seconds(self):
        # The native apps up to v1.6.30 sent milliseconds: 10:00 as 600000.
        self._login()
        _, ep = self._make_episode(duration=1800)
        url = "/api/podcast/episode/" + str(ep.id) + "/markers"
        old_app = self.client.post(url, json={"position": 600000}).get_json()
        self.assertEqual(old_app["marker"]["position"], 600)
        # A seconds value is kept, even the last second of the episode…
        self.assertEqual(
            self.client.post(url, json={"position": 1800}).get_json()["marker"][
                "position"
            ],
            1800,
        )
        # …and a value that still would not fit once divided is not guessed at.
        self.assertEqual(
            self.client.post(url, json={"position": 5000000}).get_json()["marker"][
                "position"
            ],
            5000000,
        )
        # An episode of unknown length gives nothing to compare against.
        _, unknown = self._make_episode(duration=0, deezer_id="556")
        rv = self.client.post(
            "/api/podcast/episode/" + str(unknown.id) + "/markers",
            json={"position": 600000},
        )
        self.assertEqual(rv.get_json()["marker"]["position"], 600000)

    def test_podcast_marker_invalid(self):
        self._login()
        _, ep = self._make_episode()
        rv = self.client.post(
            "/api/podcast/episode/" + str(ep.id) + "/markers", json={"position": -1}
        )
        self.assertEqual(rv.status_code, 400)
        rv = self.client.post(
            "/api/podcast/episode/deadbeef/markers", json={"position": 3}
        )
        self.assertEqual(rv.status_code, 404)

    # -- sharing ----------------------------------------------------------

    def test_share_requires_login(self):
        self.assertEqual(self.client.get("/api/share/file/1").status_code, 401)
        self.assertEqual(self.client.get("/api/share/waveform/1").status_code, 401)

    def test_share_file_local_track(self):
        self._login()
        t = self._make_local_track("Shared Song")
        rv = self.client.get("/api/share/file/" + str(t.id))
        self.assertEqual(rv.status_code, 200)
        disp = rv.headers.get("Content-Disposition", "")
        self.assertIn("attachment", disp)
        self.assertIn("Local Band - Shared Song.mp3", disp)
        self.assertEqual(rv.data, b"localaudio")

    def test_share_file_unknown_404(self):
        self._login()
        rv = self.client.get("/api/share/file/00000000-0000-0000-0000-000000000000")
        self.assertEqual(rv.status_code, 404)

    def test_share_waveform(self):
        from neezer.webui import share

        self._login()
        t = self._make_local_track("Wave Song")
        calls = []
        orig_avail, orig_peaks = share._ffmpeg_available, share._audio_peaks

        def fake_peaks(path, buckets):
            calls.append((path, buckets))
            return [0.5] * buckets

        share._ffmpeg_available = lambda: True
        share._audio_peaks = fake_peaks
        try:
            rv = self.client.get("/api/share/waveform/" + str(t.id))
            self.assertEqual(rv.status_code, 200)
            data = rv.get_json()
            self.assertEqual(data["duration"], 180)
            self.assertEqual(len(data["peaks"]), 400)  # 180s * 2 < min bucket floor
            # Second call is served from the cache — no re-decode.
            rv = self.client.get("/api/share/waveform/" + str(t.id))
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(len(calls), 1)
        finally:
            share._ffmpeg_available = orig_avail
            share._audio_peaks = orig_peaks

    def test_share_clip_validation(self):
        self._login()
        t = self._make_local_track("Clip Song")
        base = "/api/share/clip/" + str(t.id)
        self.assertEqual(self.client.get(base).status_code, 400)  # no range
        self.assertEqual(self.client.get(base + "?start=20&end=10").status_code, 400)
        self.assertEqual(self.client.get(base + "?start=-3&end=10").status_code, 400)
        self.assertEqual(self.client.get(base + "?start=0&end=9000").status_code, 400)
        self.assertEqual(
            self.client.get(base + "?start=0&end=10&fmt=wav").status_code, 400
        )
        # Start past the end of the track.
        self.assertEqual(self.client.get(base + "?start=500&end=520").status_code, 400)

    def test_share_clip(self):
        from neezer.webui import share

        self._login()
        t = self._make_local_track("Clip Song")
        calls = []
        orig_avail, orig_gen = share._ffmpeg_available, share._clip_generator

        def fake_gen(path, start, length, codec_args):
            calls.append((start, length))
            yield b"clipdata"

        share._ffmpeg_available = lambda: True
        share._clip_generator = fake_gen
        try:
            rv = self.client.get(
                "/api/share/clip/" + str(t.id) + "?start=10&end=25&fmt=mp3"
            )
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.data, b"clipdata")
            disp = rv.headers.get("Content-Disposition", "")
            self.assertIn("attachment", disp)
            self.assertIn("0m10s-0m25s", disp)
            self.assertEqual(calls, [(10.0, 15.0)])
            # Cached: the same selection doesn't re-run ffmpeg.
            rv = self.client.get(
                "/api/share/clip/" + str(t.id) + "?start=10&end=25&fmt=mp3"
            )
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.data, b"clipdata")
            self.assertEqual(len(calls), 1)

            # AAC/m4a is offered too: distinct cache key, .m4a download name.
            rv = self.client.get(
                "/api/share/clip/" + str(t.id) + "?start=10&end=25&fmt=m4a"
            )
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.headers.get("Content-Type"), "audio/mp4")
            self.assertIn(".m4a", rv.headers.get("Content-Disposition", ""))
            self.assertEqual(len(calls), 2)  # a different format re-ran ffmpeg
        finally:
            share._ffmpeg_available = orig_avail
            share._clip_generator = orig_gen

    # -- SPA serving ----------------------------------------------------

    def test_spa_served(self):
        # Without a build -> friendly 503 notice, not a 404. With one (a
        # developer who ran `npm run build`, or the Docker image) -> the shell,
        # uncached so a redeploy is picked up.
        from neezer.webui import spa

        rv = self.client.get("/app/")
        if spa._has_build():
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.headers["Cache-Control"], "no-cache")
        else:
            self.assertEqual(rv.status_code, 503)
            self.assertIn(b"not built", rv.data)

    # -- hardening -------------------------------------------------------

    def test_upload_name_keeps_non_latin_scripts(self):
        """secure_filename ASCII-folds, which erased a whole non-Latin name and
        took the extension with it — the file was then rejected as an
        unsupported format. Names must survive; paths must still be safe."""
        from neezer.webui import _safe_upload_name

        self.assertEqual(_safe_upload_name("Песня.mp3"), ("Песня.mp3", "mp3"))
        self.assertEqual(_safe_upload_name("曲.flac"), ("曲.flac", "flac"))
        self.assertEqual(
            _safe_upload_name("Chanson française.mp3"), ("Chanson française.mp3", "mp3")
        )
        # …while still being a single, safe path component
        self.assertEqual(_safe_upload_name("../../etc/passwd.mp3"), ("passwd.mp3", "mp3"))
        self.assertEqual(_safe_upload_name("..\\..\\x.mp3"), ("x.mp3", "mp3"))
        self.assertEqual(_safe_upload_name(".hidden.flac"), ("hidden.flac", "flac"))
        self.assertEqual(_safe_upload_name("a\x00b.mp3"), ("a_b.mp3", "mp3"))
        self.assertEqual(_safe_upload_name("noext"), ("", ""))
        name, _ = _safe_upload_name("a" * 400 + ".opus")
        self.assertLessEqual(len(name.encode("utf-8")), 190)

    def test_archive_path_sanitizer_is_filesystem_safe(self):
        """Path components come from Deezer metadata and from uploaded files'
        own tags, so they must survive a NUL and an over-long name."""
        from neezer.deezer.library import sanitize

        self.assertEqual(sanitize("a\x00b"), "ab")  # NUL would raise on every fs call
        self.assertEqual(sanitize(".."), "untitled")
        self.assertEqual(sanitize("../../etc"), "_.._etc")
        self.assertEqual(sanitize("a/b"), "a_b")
        self.assertEqual(sanitize("nul."), "nul")  # Windows drops trailing dots
        # 255 CJK characters is ~765 bytes: over every filesystem's limit.
        long_cjk = sanitize("曲" * 300)
        self.assertLessEqual(len(long_cjk.encode("utf-8")), 200)
        self.assertTrue(long_cjk.startswith("曲"))
        # and the cut never splits a multi-byte character
        long_cjk.encode("utf-8").decode("utf-8")

    def test_download_batch_is_capped_and_deduped(self):
        from neezer.webui import _DOWNLOAD_BATCH_MAX

        self._login()
        queued = []
        self.app.deezer_prefetch.download_ids = (
            lambda ids, priority=None: queued.extend(ids) or len(ids)
        )

        # duplicates collapse
        rv = self.client.post("/api/download", json={"ids": ["1", "1", "2"]})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(queued, ["1", "2"])

        # an oversized batch is capped rather than queueing a full FLAC download
        # per entry (the queue behind this is unbounded)
        queued.clear()
        huge = [str(i) for i in range(_DOWNLOAD_BATCH_MAX + 500)]
        rv = self.client.post("/api/download", json={"ids": huge})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(len(queued), _DOWNLOAD_BATCH_MAX)

        # junk is still rejected
        queued.clear()
        self.assertEqual(
            self.client.post("/api/download", json={"ids": ["abc", "../x"]}).status_code,
            400,
        )
        self.assertEqual(
            self.client.post("/api/download", json={"ids": "not-a-list"}).status_code, 400
        )

    # -- priority: a person waiting outranks every background job ---------

    def test_download_reason_decides_the_queue_priority(self):
        """The client says WHY it wants a track, never how urgent it is."""
        from neezer.deezer.workload import Priority

        self._login()
        pf = self.app.deezer_prefetch
        self.client.post("/api/download", json={"ids": ["1"], "why": "prefetch"})
        self.assertEqual(pf.priorities, [Priority.PREFETCH])
        # No reason, or a reason nobody defined, is bulk — so nothing can claim
        # the front of the queue by accident (or on purpose).
        pf.priorities.clear()
        self.client.post("/api/download", json={"ids": ["2"]})
        self.client.post("/api/download", json={"ids": ["3"], "why": "URGENT!!"})
        self.assertEqual(pf.priorities, [Priority.BULK, Priority.BULK])

    def test_a_background_request_never_takes_the_last_threads(self):
        """Over its share of the pool a background request is refused, not
        queued — one that waits is still holding the thread it was meant not to
        hold."""
        from neezer.deezer import workload

        self._login()
        held = []
        try:
            # Take every background slot, as a run of prefetches would.
            while workload.admit_background():
                held.append(True)
            self.assertTrue(held)
            rv = self.client.get("/api/me", headers={"X-NS-Background": "1"})
            self.assertEqual(rv.status_code, 503)
            self.assertEqual(rv.headers.get("Retry-After"), "5")
            # …while the person in front of the app is not gated at all.
            self.assertEqual(self.client.get("/api/me").status_code, 200)
        finally:
            for _ in held:
                workload.release_background()
        # The slot is given back once the request is over, so the next one fits.
        self.assertEqual(
            self.client.get("/api/me", headers={"X-NS-Background": "1"}).status_code, 200
        )

    def test_a_prefetch_stream_queues_instead_of_downloading_inline(self):
        """A prefetch of a not-yet-archived track must never be what downloads a
        FLAC on a request thread: nobody is waiting for those bytes."""
        from neezer.deezer.workload import Priority

        self._login()
        pf = self.app.deezer_prefetch
        pf.ids.clear()
        pf.priorities.clear()
        rv = self.client.get(
            "/api/stream/1?q=OPUS_320", headers={"X-NS-Background": "1"}
        )
        self.assertEqual(rv.status_code, 503)
        self.assertTrue(rv.get_json()["queued"])
        self.assertEqual(pf.ids, ["1"])
        self.assertEqual(pf.priorities, [Priority.PREFETCH])

    def test_a_cold_track_in_opus_streams_as_it_downloads_then_comes_from_the_cache(self):
        # It used to archive the whole FLAC before its first byte went out.
        import shutil
        from unittest import mock

        from neezer.deezer import archive

        if not shutil.which("ffmpeg"):
            if os.environ.get("NS_REQUIRE_FFMPEG") == "1":  # pragma: no cover
                raise RuntimeError("NS_REQUIRE_FFMPEG=1 but ffmpeg is not on PATH")
            self.skipTest("ffmpeg not installed")
        with open(os.path.join(os.path.dirname(__file__), "assets", "formats", "silence.flac"), "rb") as fh:
            flac = fh.read()
        opened = []

        def live(provider, track, on_abort=None):
            opened.append(track.deezer_id)

            def gen():
                for i in range(0, len(flac), 2048):
                    yield flac[i : i + 2048]

            return "audio/flac", gen()

        self._login()
        with mock.patch.object(archive, "open_live_stream", live), mock.patch.object(
            archive, "ensure_archived", side_effect=AssertionError("waited for the whole file")
        ):
            rv = self.client.get("/api/stream/1?q=OPUS_64")
            self.assertEqual(rv.status_code, 200)
            self.assertEqual(rv.mimetype, "audio/ogg")
            body = rv.get_data()
        self.assertEqual(opened, ["1"])
        self.assertTrue(body.startswith(b"OggS"))
        from neezer.deezer import ids

        key = f"deezer-{ids.track_uuid('1')}-opus64.ogg"
        self.assertTrue(self.app.transcode_cache.has(key), "a complete transcode is kept")

    # -- bulk ZIP export -------------------------------------------------

    def _playlist_with_local_track(self, title="Export Me"):
        from neezer.db import Playlist

        t = self._make_local_track(title)
        from neezer.db import User

        pl = Playlist.create(user=User.get(name="alice"), name="Ma sélection")
        pl.add(t)
        pl.save()
        return pl, t

    def test_export_requires_login(self):
        self.assertEqual(self.client.get("/api/export/favorites/me").status_code, 401)
        self.assertEqual(self.client.get("/api/export/formats").status_code, 401)

    def test_export_formats_lists_flac_without_ffmpeg(self):
        from neezer.webui import export

        self._login()
        orig = export._ffmpeg_available
        export._ffmpeg_available = lambda: False
        try:
            body = self.client.get("/api/export/formats").get_json()
        finally:
            export._ffmpeg_available = orig
        ids = [f["id"] for f in body["formats"]]
        self.assertEqual(ids, ["flac"])  # only the no-re-encode format survives
        self.assertEqual(body["default"], "flac")

    def test_export_playlist_zip(self):
        import io
        import zipfile

        self._login()
        pl, _t = self._playlist_with_local_track("Export Me")
        rv = self.client.get("/api/export/playlist/%s?fmt=flac" % pl.id)
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.mimetype, "application/zip")
        self.assertIn("attachment", rv.headers["Content-Disposition"])

        z = zipfile.ZipFile(io.BytesIO(rv.data))
        self.assertIsNone(z.testzip())  # a valid, complete archive
        names = z.namelist()
        # `fmt=flac` means "copy the original, don't transcode", so the entry
        # keeps the SOURCE file's extension — this fixture's track is an mp3.
        # Naming every copied file .flac produced archives players refused to
        # open (and podcasts, which are mp3, made that obvious).
        self.assertIn("001 - Local Band - Export Me.mp3", names)
        self.assertIn("Ma sélection.m3u", names)
        self.assertEqual(z.read("001 - Local Band - Export Me.mp3"), b"localaudio")
        self.assertNotIn("_erreurs.txt", names)

    def test_export_rejects_bad_kind_and_format(self):
        self._login()
        self.assertEqual(self.client.get("/api/export/bogus/1").status_code, 400)
        self.assertEqual(
            self.client.get("/api/export/favorites/me?fmt=wav").status_code, 400
        )

    def test_export_unknown_playlist_404(self):
        self._login()
        rv = self.client.get(
            "/api/export/playlist/00000000-0000-0000-0000-000000000000?fmt=flac"
        )
        self.assertEqual(rv.status_code, 404)

    def test_export_empty_favorites_404(self):
        self._login()
        self.assertEqual(
            self.client.get("/api/export/favorites/me?fmt=flac").status_code, 404
        )

    def test_export_filename_is_sanitised(self):
        from neezer.webui.export import _safe

        # path separators, traversal, and the trailing dot Windows drops
        self.assertEqual(_safe("../../etc/passwd"), "_.._etc_passwd")
        self.assertEqual(_safe(".."), "sans-titre")  # nothing left -> fallback
        self.assertEqual(_safe("nul."), "nul")
        self.assertEqual(_safe(""), "sans-titre")
        self.assertEqual(_safe("a" * 400), "a" * 120)

    def test_export_skips_a_failing_track_instead_of_aborting(self):
        import io
        import zipfile

        from neezer.webui import export

        self._login()
        pl, _t = self._playlist_with_local_track("Export Me")
        orig = export._media_file
        export._media_file = lambda mid: (None, None, ("boom", 502))
        try:
            rv = self.client.get("/api/export/playlist/%s?fmt=flac" % pl.id)
            self.assertEqual(rv.status_code, 200)
            z = zipfile.ZipFile(io.BytesIO(rv.data))
            self.assertIsNone(z.testzip())
            self.assertIn("_erreurs.txt", z.namelist())
        finally:
            export._media_file = orig

    # -- export as Opus: the same per-channel ceiling as the stream ----------
    # ``_media_file`` archives a track before handing its path over, so the
    # export only ever re-encodes a FINISHED file: the header says how many
    # channels there are, and libopus takes 256 kbit/s per channel.

    def _need_ffmpeg(self):
        if shutil.which("ffmpeg"):
            return
        if os.environ.get("NS_REQUIRE_FFMPEG") == "1":  # pragma: no cover
            raise RuntimeError("NS_REQUIRE_FFMPEG=1 but ffmpeg is not on PATH")
        self.skipTest("ffmpeg not installed")

    def _playlist_with_audio(self, title, audio, ext):
        """A playlist holding one track whose file is REAL audio."""
        from neezer.db import Playlist, User

        track = self._make_local_track(title)
        path = os.path.splitext(track.path)[0] + "." + ext
        with open(path, "wb") as fh:
            fh.write(audio)
        os.remove(track.path)
        track.path = path
        track.save()
        pl = Playlist.create(user=User.get(name="alice"), name="Ma sélection")
        pl.add(track)
        pl.save()
        return pl

    def _opus_entry(self, playlist):
        """``(name, bytes)`` of the one entry, or ``(None, _erreurs.txt)``."""
        rv = self.client.get("/api/export/playlist/%s?fmt=opus_320" % playlist.id)
        self.assertEqual(rv.status_code, 200)
        z = zipfile.ZipFile(io.BytesIO(rv.data))
        self.assertIsNone(z.testzip())  # a valid, complete archive
        names = z.namelist()
        if "_erreurs.txt" in names:
            return None, z.read("_erreurs.txt")
        name = next(n for n in names if n.startswith("001 - "))
        return name, z.read(name)

    def test_export_opus_320_of_a_mono_track_is_not_a_failure(self):
        """It used to name a mono title in ``_erreurs.txt`` and ship no file.

        libopus refuses more than 256 kbit/s PER CHANNEL, so "Opus 320" of a mono
        track never started — while the same request on a stereo track was fine.
        """
        import mutagen.oggopus

        from .test_deezer_stream import decoded_seconds, mono_flac

        self._need_ffmpeg()
        self._login()
        pl = self._playlist_with_audio("Mono Cut", mono_flac(self.archive), "flac")
        name, body = self._opus_entry(pl)
        self.assertIsNotNone(name, body)
        self.assertTrue(name.endswith(".opus"), name)
        out = os.path.join(self.archive, "exported-mono.opus")
        with open(out, "wb") as fh:
            fh.write(body)
        info = mutagen.oggopus.OggOpus(out).info
        self.assertEqual(info.channels, 1)  # the source's layout, no upmix invented
        self.assertAlmostEqual(info.length, 10.0, delta=0.02)
        # Complete, not truncated: no ffprobe in the image, ffmpeg decodes it all.
        self.assertAlmostEqual(decoded_seconds(body), 10.0, delta=0.05)
        # Measured 241 kbit/s: the 256k libopus accepts on ONE channel. A 320k
        # mono encode would read ~300 and is exactly what the encoder refuses.
        rate = len(body) * 8 / info.length
        self.assertGreater(rate, 200_000)
        self.assertLess(rate, 270_000)

    def test_export_opus_320_of_a_stereo_track_stays_320(self):
        import mutagen.oggopus

        from .test_deezer_stream import decoded_seconds, music_flac

        self._need_ffmpeg()
        self._login()
        pl = self._playlist_with_audio("Stereo Cut", music_flac(self.archive), "flac")
        name, body = self._opus_entry(pl)
        self.assertIsNotNone(name, body)
        out = os.path.join(self.archive, "exported-stereo.opus")
        with open(out, "wb") as fh:
            fh.write(body)
        info = mutagen.oggopus.OggOpus(out).info
        self.assertEqual(info.channels, 2)
        self.assertAlmostEqual(decoded_seconds(body), 10.0, delta=0.05)
        # Measured 301 kbit/s for the 320k target; a blanket 256 clamp reads 240.
        rate = len(body) * 8 / info.length
        self.assertGreater(rate, 280_000)
        self.assertLess(rate, 360_000)

    def test_export_slot_is_released_after_the_download(self):
        self._login()
        pl, _t = self._playlist_with_local_track("Export Me")
        url = "/api/export/playlist/%s?fmt=flac" % pl.id
        self.assertEqual(self.client.get(url).status_code, 200)
        # A second export must not be refused because the first held the slot.
        self.assertEqual(self.client.get(url).status_code, 200)




class WebUIGuestTestCase(unittest.TestCase):
    """Non-admin users are guests: Deezer is just a content source. No owner
    playlists / favorites / recommendations / Flow, no telemetry, and no writes
    to the shared Deezer account. Their own favorites are private + local."""

    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()
        db_path = self.__db[1]
        cache = self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(
                    self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True
                )

        self.app = create_application(Config())
        UserManager.add("bob", "B0bbb", admin=False)

        from neezer.deezer.provider import DeezerProvider

        provider = DeezerProvider("arl", self.archive, "FLAC")
        provider._dz = MockDz()
        self.app.deezer = provider
        self.app.deezer_prefetch = MockPrefetch()
        self.app.config["DEEZER"]["archive_dir"] = self.archive
        # Telemetry enabled, to prove guests still never feed it.

        self.client = self.app.test_client()

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _login(self):
        return self.client.post(
            "/api/login", json={"username": "bob", "password": "B0bbb"}
        )

    def test_login_marks_non_admin(self):
        self.assertFalse(self._login().get_json()["user"]["admin"])

    def test_no_personalized_discovery(self):
        self._login()
        self.assertEqual(self.client.get("/api/flow").get_json(), {"tracks": []})

    def test_no_owner_playlists(self):
        self._login()
        # Folders ride in the same answer (a private organisation of the
        # owner's playlists), so a guest gets two empty arrays, not an error.
        self.assertEqual(
            self.client.get("/api/me/playlists").get_json(),
            {"playlists": [], "folders": []},
        )

    def test_telemetry_suppressed(self):
        self._login()
        rv = self.client.post("/api/listen", json={"deezer_id": "1", "listened": 30})
        self.assertEqual(rv.status_code, 204)

    def test_favorite_is_local_only(self):
        self._login()
        rv = self.client.post("/api/favorite", json={"deezer_id": "1", "on": True})
        self.assertEqual(rv.status_code, 200)

        bob = User.get(name="bob")
        self.assertEqual(
            StarredTrack.select().where(StarredTrack.user == bob).count(), 1
        )
        # ...but it shows in the guest's own (local) favorites + heart-state ids.
        favs = self.client.get("/api/me/favorites").get_json()["tracks"]
        self.assertEqual(favs[0]["deezer_id"], "1")
        self.assertIn("1", self.client.get("/api/me/favorite-ids").get_json()["ids"])

    def test_account_writes_forbidden(self):
        """A guest creates their OWN playlist; nothing reaches the Deezer
        account, and somebody else's private playlist stays invisible."""
        self._login()
        rv = self.client.post("/api/playlists", json={"title": "X"})
        # Creation is open to every account (Subsonic always allowed it); the
        # admin-only web rule was the anomaly. The creator becomes the owner.
        self.assertEqual(rv.status_code, 200)
        pid = rv.get_json()["id"]
        mine = self.client.get(f"/api/playlist/{pid}").get_json()["playlist"]
        self.assertEqual((mine["role"], mine["editable"], mine["can_manage"]), ("owner", True, True))
        # Another account's private playlist is a 404, never a 403.
        with self.app.app_context():
            from neezer.db import Playlist
            from neezer.managers.user import UserManager

            alice = UserManager.add("carol", "C@r0l")
            theirs = Playlist.create(user=alice, name="Carol private")
        hidden = self.client.get(f"/api/playlist/{theirs.id}")
        self.assertEqual(hidden.status_code, 404)
        # nothing reached the Deezer account

    def test_a_guest_stars_an_album_for_themselves(self):
        self._login()
        rv = self.client.post(
            "/api/favorite/album",
            json={"deezer_id": "10", "on": True, "title": "Bar", "artist": "Foo"},
        )
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(self.client.get("/api/me/favorite-ids").get_json()["albums"], ["10"])
        # …and archives nothing: that is the admin's.
        self.assertEqual(self.app.deezer_prefetch.ids, [])

    def test_browsing_still_works(self):
        self._login()
        self.assertEqual(self.client.get("/api/album/302127").status_code, 200)
        self.assertEqual(self.client.get("/api/radio/track/3").status_code, 200)
        self.assertEqual(self.client.get("/api/search?q=foo").status_code, 200)

    def test_sync_forbidden_for_guests(self):
        self._login()
        self.assertEqual(self.client.post("/api/sync").status_code, 403)
        self.assertEqual(self.client.get("/api/sync/status").status_code, 403)


class MultiArtistTestCase(unittest.TestCase):
    """Multi-artist ("feat.") credits, from the three serializers to the wire."""

    def test_credit_list_from_gateway(self):
        from neezer.webui import _credit_list

        # No ARTISTS (the trimmed favourites payload): the primary artist alone.
        # A serializer must ALWAYS hand the UI something to render, which is why
        # this falls back where library._credits deliberately doesn't.
        self.assertEqual(
            _credit_list(raw_track(1)),
            [{"deezer_id": "1", "name": "Artist", "role": "Main"}],
        )
        # A full list: label order (ARTISTS_SONGS_ORDER), ROLE_ID 0/5 mapped.
        raw = raw_track(1)
        raw["ARTISTS"] = [
            {"ART_ID": "3", "ART_NAME": "C", "ROLE_ID": "5", "ARTISTS_SONGS_ORDER": "2"},
            {"ART_ID": "1", "ART_NAME": "A", "ROLE_ID": "0", "ARTISTS_SONGS_ORDER": "0"},
            {"ART_ID": "2", "ART_NAME": "B", "ROLE_ID": "5", "ARTISTS_SONGS_ORDER": "1"},
        ]
        self.assertEqual([c["name"] for c in _credit_list(raw)], ["A", "B", "C"])
        self.assertEqual([c["role"] for c in _credit_list(raw)], ["Main", "Featured", "Featured"])
        # Hostile shapes never crash and never invent an id.
        self.assertEqual(_credit_list({}), [])
        self.assertEqual(_credit_list({"ARTISTS": [None, 5, {"ART_NAME": "no id"}]}), [])

    def test_display_artist_line(self):
        from neezer.webui import _display_artist

        main = {"deezer_id": "1", "name": "A", "role": "Main"}
        feat = {"deezer_id": "2", "name": "B", "role": "Featured"}
        feat2 = {"deezer_id": "3", "name": "C", "role": "Featured"}
        self.assertEqual(_display_artist([main]), "A")
        self.assertEqual(_display_artist([main, feat]), "A feat. B")
        self.assertEqual(_display_artist([main, feat, feat2]), "A feat. B, C")
        self.assertEqual(_display_artist([main, dict(main, deezer_id="9", name="A2")]), "A, A2")
        # No Main at all (an unmapped ROLE_ID): list everyone rather than
        # promoting the first name and then repeating it after a "feat.".
        self.assertEqual(_display_artist([feat, feat2]), "B, C")
        self.assertEqual(_display_artist([], "Fallback"), "Fallback")

    def test_gateway_track_carries_credits(self):
        from neezer.webui import _track

        raw = raw_track(1)
        raw["ARTISTS"] = [
            {"ART_ID": "1", "ART_NAME": "A", "ROLE_ID": "0", "ARTISTS_SONGS_ORDER": "0"},
            {"ART_ID": "2", "ART_NAME": "B", "ROLE_ID": "5", "ARTISTS_SONGS_ORDER": "1"},
        ]
        out = _track(raw)
        # The classic single-artist field is untouched — every existing caller
        # (and every old cached client payload) keeps working.
        self.assertEqual(out["artist"], {"deezer_id": "1", "name": "Artist"})
        self.assertEqual([a["name"] for a in out["artists"]], ["A", "B"])
        self.assertEqual(out["display_artist"], "A feat. B")

    def test_public_api_track_maps_contributors(self):
        from neezer.webui import _track_api

        out = _track_api(api_track(1))
        self.assertEqual([a["name"] for a in out["artists"]], ["Artist", "Guest"])
        self.assertEqual(out["display_artist"], "Artist feat. Guest")
        # A track with no contributors still exposes its single artist.
        bare = api_track(2)
        bare.pop("contributors")
        self.assertEqual(_track_api(bare)["artists"],
                         [{"deezer_id": "1", "name": "Artist", "role": "Main"}])
        self.assertEqual(_track_api(bare)["display_artist"], "Artist")


class AudioEdgesTestCase(unittest.TestCase):
    """Where a file's audio starts and stops (neezer/webui/edges.py).

    The detection itself is ffmpeg's; what is worth pinning here is everything
    around it — that a missing file is an answer rather than an error, that the
    caps keep a pathological measurement from cutting into real music, and that
    the result is only computed once per file.
    """

    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()

        db_path = self.__db[1]
        cache = self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(
                    self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True
                )

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)
        self.client = self.app.test_client()

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _login(self):
        return self.client.post(
            "/api/login", json={"username": "alice", "password": "Alic3"}
        )

    def _track(self, name="song.flac", write=True):
        from neezer.deezer import library, local

        root = library.get_root_folder(self.archive)
        d = os.path.join(self.archive, "Band", "Album")
        os.makedirs(d, exist_ok=True)
        path = os.path.join(d, name)
        if write:
            with open(path, "wb") as fh:
                fh.write(b"audio")

        class FakeTag:
            artist = "Band"
            albumartist = None
            album = "Album"
            genre = None
            title = "Song"
            disc = 1
            track = 1
            year = None
            length = 210.0
            bitrate = 320000
            images = []

        orig = local._load_tag
        local._load_tag = lambda p: FakeTag() if p == path else None
        try:
            return local.import_local_file(path, root)
        finally:
            local._load_tag = orig

    # -- the pure helpers ------------------------------------------------

    def test_edges_from_intervals(self):
        from neezer.webui.edges import _edges

        # Silence at the head that ends, and a silence with no end (EOF).
        self.assertEqual(_edges([[0.0, 1.6], [4.6, None]], 7.0), (1.6, 4.6))
        # Nothing detected: the whole file is the audio.
        self.assertEqual(_edges([], 210.0), (0.0, 210.0))
        # A silence that does not start at 0 is a gap inside the track, not a
        # lead-in, and must not move the start.
        self.assertEqual(_edges([[30.0, 32.0]], 210.0), (0.0, 210.0))

    def test_edges_never_trim_more_than_the_cap(self):
        from neezer.webui.edges import _edges

        # A track opening on 90 s of near-silence is a hidden-track arrangement:
        # jumping into it is not a trim, so it plays whole.
        self.assertEqual(_edges([[0.0, 90.0]], 300.0), (0.0, 300.0))
        self.assertEqual(_edges([[10.0, None]], 300.0), (0.0, 300.0))
        # A beat of silence at either end is what the trim is for.
        self.assertEqual(_edges([[0.0, 9.0], [292.0, None]], 300.0), (9.0, 292.0))

    def test_a_quiet_stretch_is_music_not_an_edge(self):
        """A trim was heard as a skip in the middle of a song: a quiet outro
        of a quarter of a minute is part of it. Past 10 s, at either end, the
        whole file plays; and a gap inside the track never moves either bound."""
        from neezer.webui.edges import _edges

        self.assertEqual(_edges([[0.0, 11.0]], 300.0), (0.0, 300.0))
        self.assertEqual(_edges([[285.0, None]], 300.0), (0.0, 300.0))
        self.assertEqual(_edges([[120.0, 135.0]], 300.0), (0.0, 300.0))
        self.assertEqual(_edges([[120.0, 135.0], [296.0, 300.0]], 300.0), (0.0, 296.0))

    def test_edges_all_silence_is_not_a_zero_length_track(self):
        from neezer.webui.edges import _edges

        self.assertEqual(_edges([[0.0, None]], 210.0), (0.0, 210.0))

    def test_threshold_is_clamped(self):
        from neezer.webui.edges import (
            DEFAULT_THRESHOLD,
            MAX_THRESHOLD,
            MIN_THRESHOLD,
            _clamp_threshold,
        )

        self.assertEqual(_clamp_threshold("-45"), -45.0)
        self.assertEqual(_clamp_threshold("-500"), MIN_THRESHOLD)
        self.assertEqual(_clamp_threshold("0"), MAX_THRESHOLD)
        self.assertEqual(_clamp_threshold("nonsense"), DEFAULT_THRESHOLD)
        self.assertEqual(_clamp_threshold(None), DEFAULT_THRESHOLD)

    # -- the route -------------------------------------------------------

    def test_requires_login(self):
        self.assertEqual(self.client.get("/api/audio/edges/1").status_code, 401)

    def test_unknown_id_is_not_ready(self):
        self._login()
        rv = self.client.get("/api/audio/edges/424242")
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(rv.get_json()["ready"])

    def test_missing_file_is_not_ready(self):
        """Never an error: the player just skips trimming for that track."""
        self._login()
        t = self._track()
        os.remove(t.path)
        rv = self.client.get(f"/api/audio/edges/{t.id}")
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(rv.get_json()["ready"])

    def test_measures_and_caches(self):
        from neezer.webui import edges

        self._login()
        t = self._track()
        calls = []

        def fake_detect(path, threshold):
            calls.append((path, threshold))
            return [[0.0, 2.5], [195.0, None]], 200.0

        orig_detect, orig_have = edges._detect, edges._ffmpeg_available
        edges._detect = fake_detect
        edges._ffmpeg_available = lambda: True
        try:
            rv = self.client.get(f"/api/audio/edges/{t.id}?db=-45")
            data = rv.get_json()
            self.assertTrue(data["ready"])
            self.assertEqual(data["start"], 2.5)
            self.assertEqual(data["end"], 195.0)
            self.assertEqual(data["duration"], 200.0)
            self.assertEqual(data["threshold"], -45.0)
            # Second call for the same file + threshold is served from the cache
            # — a full decode per play would be unaffordable.
            again = self.client.get(f"/api/audio/edges/{t.id}?db=-45").get_json()
            self.assertEqual(again["start"], 2.5)
            self.assertEqual(len(calls), 1)
            # A different threshold is a different measurement.
            self.client.get(f"/api/audio/edges/{t.id}?db=-60")
            self.assertEqual(len(calls), 2)
            self.assertEqual(calls[1][1], -60.0)
        finally:
            edges._detect, edges._ffmpeg_available = orig_detect, orig_have

    def test_detection_failure_is_not_ready(self):
        from neezer.webui import edges

        self._login()
        t = self._track()

        def boom(path, threshold):
            raise RuntimeError("ffmpeg exited 1")

        orig_detect, orig_have = edges._detect, edges._ffmpeg_available
        edges._detect = boom
        edges._ffmpeg_available = lambda: True
        try:
            rv = self.client.get(f"/api/audio/edges/{t.id}")
            self.assertEqual(rv.status_code, 200)
            self.assertFalse(rv.get_json()["ready"])
        finally:
            edges._detect, edges._ffmpeg_available = orig_detect, orig_have

    def test_without_ffmpeg_is_not_ready(self):
        from neezer.webui import edges

        self._login()
        t = self._track()
        orig = edges._ffmpeg_available
        edges._ffmpeg_available = lambda: False
        try:
            self.assertFalse(
                self.client.get(f"/api/audio/edges/{t.id}").get_json()["ready"]
            )
        finally:
            edges._ffmpeg_available = orig

    def test_never_archives_to_answer(self):
        """Asking about the next track must not start a download.

        The player asks minutes ahead of playing something; if that triggered an
        archive the answer would arrive long after it was needed and the request
        would hold an HTTP thread the whole time.
        """
        from neezer.deezer import archive

        self._login()
        called = []
        orig = archive.ensure_archived
        archive.ensure_archived = lambda *a, **k: called.append(a)
        try:
            rv = self.client.get("/api/audio/edges/987654")
            self.assertEqual(rv.status_code, 200)
            self.assertFalse(rv.get_json()["ready"])
            self.assertEqual(called, [])
        finally:
            archive.ensure_archived = orig


class TrackAnalysisTestCase(unittest.TestCase):
    """Whole-track analysis (neezer/deezer/analysis.py + /api/analyses).

    The ffmpeg passes are not exercised here — that is what an integration run
    is for. What is pinned is everything AROUND them: that a verdict is served
    when there is one and plainly absent when there is not, that asking can
    never be what starts a measurement, and that the classifier stays on its
    simplex and puts obvious material in the obvious family.
    """

    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()

        db_path = self.__db[1]
        cache = self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(
                    self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True
                )

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)
        self.client = self.app.test_client()

    def tearDown(self):
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _login(self):
        return self.client.post(
            "/api/login", json={"username": "alice", "password": "Alic3"}
        )

    def _deezer_track(self, sid="424242"):
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        return library.upsert_track(raw_track(sid), root)

    # -- the classifier ---------------------------------------------------

    def _features(self, **kw):
        base = dict(
            bpm=0.0, bpm_confidence=0.0, pulse=0.0, centroid=1800.0, spread=1500.0,
            rolloff=5000.0, flatness=0.3, flatness_hi=0.45, entropy=0.6,
            flux_peak=2.0, lra=8.0, lufs=-12.0,
        )
        base.update(kw)
        return base

    def test_classify_stays_on_the_simplex(self):
        from neezer.deezer.analysis import ARCHETYPES, classify

        _style, conf, _arch, weights = classify(self._features(bpm=128, bpm_confidence=0.9,
                                                              pulse=0.8))
        self.assertTrue(0 <= conf <= 1)
        self.assertEqual(set(weights), set(ARCHETYPES))
        self.assertAlmostEqual(sum(weights.values()), 1.0, places=3)

    def test_classify_fast_squashed_and_noisy_reads_as_hard(self):
        from neezer.deezer.analysis import classify

        style, conf, arch, weights = classify(
            self._features(bpm=200, bpm_confidence=0.9, pulse=0.9, flatness=0.5,
                           flatness_hi=0.7, lra=3.5, entropy=0.8, centroid=2600)
        )
        self.assertEqual(arch, "hard", f"got {style} ({weights})")
        self.assertGreater(conf, 0.2)

    def test_classify_tonal_dynamic_and_pulseless_reads_as_sustained(self):
        from neezer.deezer.analysis import classify

        style, _conf, arch, weights = classify(
            self._features(bpm=0, bpm_confidence=0.0, pulse=0.02, flatness=0.12,
                           flatness_hi=0.2, lra=14.0, centroid=1400, flux_peak=1.4)
        )
        self.assertEqual(arch, "sustain", f"got {style} ({weights})")

    def test_classify_survives_a_missing_measure(self):
        """A descriptor ffmpeg did not report must not break the verdict."""
        from neezer.deezer.analysis import classify

        broken = self._features(bpm=130, bpm_confidence=0.8, pulse=0.7)
        del broken["rolloff"]
        style, conf, _arch, weights = classify(broken)
        self.assertTrue(style is None or isinstance(style, str))
        self.assertTrue(0 <= conf <= 1)
        if weights:
            self.assertAlmostEqual(sum(weights.values()), 1.0, places=3)

    def test_tempo_prior_is_a_plateau_not_a_bell(self):
        """The roll-off must not quietly halve the fast genres."""
        from neezer.deezer.analysis import _prior

        self.assertEqual(_prior(120), 1.0)
        self.assertEqual(_prior(195), 1.0)
        # 200 BPM must not be penalised against its own half.
        self.assertGreaterEqual(_prior(200), _prior(100))
        # ...but something far outside the range still is.
        self.assertLess(_prior(400), 0.6)

    # -- the endpoint ------------------------------------------------------

    def test_requires_login(self):
        self.assertEqual(self.client.get("/api/analysis/1").status_code, 401)
        self.assertEqual(self.client.post("/api/analyses", json={"ids": []}).status_code, 401)

    def test_unmeasured_track_is_plainly_absent(self):
        self._login()
        t = self._deezer_track()
        rv = self.client.get(f"/api/analysis/{t.deezer_id}")
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(rv.get_json()["ready"])
        rv = self.client.post("/api/analyses", json={"ids": [t.deezer_id]})
        self.assertEqual(rv.get_json()["analyses"], {})

    def test_serves_a_stored_verdict(self):
        from neezer.db import TrackAnalysis

        self._login()
        t = self._deezer_track()
        TrackAnalysis.create(
            track=t, version=1, bpm=174.0, bpm_confidence=0.95, bpm_source="deezer",
            style="frenchcore", style_confidence=0.7, archetype="hard",
            data='{"archetypes":{"hard":0.8,"groove":0.2},"lra":3.4,"pulse":0.9}',
        )
        one = self.client.get(f"/api/analysis/{t.deezer_id}").get_json()
        self.assertTrue(one["ready"])
        self.assertEqual(one["bpm"], 174.0)
        self.assertEqual(one["style"], "frenchcore")
        self.assertEqual(one["styleLabel"], "Frenchcore")
        self.assertEqual(one["archetype"], "hard")
        self.assertEqual(one["archetypes"]["hard"], 0.8)
        self.assertEqual(one["bpmSource"], "deezer")

        batch = self.client.post(
            "/api/analyses", json={"ids": [t.deezer_id, "999888"]}
        ).get_json()["analyses"]
        self.assertEqual(list(batch), [str(t.deezer_id)])
        self.assertEqual(batch[str(t.deezer_id)]["bpm"], 174.0)

    # -- local files: the same road as Deezer's, by their UUID ---------------

    def _local_track(self, genre=None, owner=None):
        from neezer.db import Album, Artist, Track
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        artist = Artist.create(name="Me")
        album = Album.create(name="Mine", artist=artist)
        # Not written: nothing here may start a background measurement.
        path = os.path.join(self.archive, "mine.flac")
        return Track.create(
            disc=1, number=1, title="Mine", duration=200, genre=genre, album=album,
            artist=artist, bitrate=900, path=path, last_modification=1,
            root_folder=root, folder=root, owner=owner,
        )

    def test_a_local_file_is_answered_by_its_uuid(self):
        """An upload's id is its row's UUID. The batch used to accept Deezer's
        numeric ids only, so a local file never had a verdict — measured,
        tagged in the studio, or carrying its own genre tag."""
        from neezer.db import TrackAnalysis

        self._login()
        t = self._local_track()
        TrackAnalysis.create(
            track=t, version=1, bpm=200.0, bpm_confidence=0.9, bpm_source="measured",
            style="uptempo", style_confidence=0.6, archetype="hard", data="{}",
        )
        uid = str(t.id)
        one = self.client.get(f"/api/analysis/{uid}").get_json()
        self.assertTrue(one["ready"])
        self.assertEqual(one["style"], "uptempo")
        batch = self.client.post("/api/analyses", json={"ids": [uid]}).get_json()
        self.assertEqual(batch["analyses"][uid]["bpm"], 200.0)
        # Junk is not an id, and never reaches the database.
        rv = self.client.post("/api/analyses", json={"ids": ["not-a-uuid", "1' OR 1"]})
        self.assertEqual(rv.get_json()["analyses"], {})

    def test_a_studio_tag_on_an_upload_is_served(self):
        from neezer.db import GenreTag, TrackTag

        self._login()
        t = self._local_track(genre="Techno")
        tag = GenreTag.create(name="Frenchcore", color="#f00", archetype="hard")
        TrackTag.create(track=t, tag=tag)
        uid = str(t.id)
        got = self.client.post("/api/analyses", json={"ids": [uid]}).get_json()["analyses"][uid]
        # The studio tag outranks the genre the file carries.
        self.assertEqual((got["style"], got["styleSource"]), ("Frenchcore", "tag"))

    def test_a_local_files_own_genre_tag_is_its_genre(self):
        """What the owner wrote into the file is served, under the name the
        vocabulary knows it by, before anything has measured it."""
        self._login()
        t = self._local_track(genre="frenchcore; hardcore")
        uid = str(t.id)
        got = self.client.post("/api/analyses", json={"ids": [uid]}).get_json()["analyses"][uid]
        self.assertEqual(got["style"], "Frenchcore")
        self.assertEqual(got["styleSource"], "file")
        self.assertEqual(got["archetype"], "hard")
        one = self.client.get(f"/api/analysis/{uid}").get_json()
        self.assertEqual((one["ready"], one["style"]), (True, "Frenchcore"))

    def test_a_meaningless_file_genre_is_no_genre(self):
        self._login()
        t = self._local_track(genre="Other")
        uid = str(t.id)
        got = self.client.post("/api/analyses", json={"ids": [uid]}).get_json()
        self.assertEqual(got["analyses"], {})

    def test_a_genre_written_into_an_archive_is_served(self):
        """An archive is no longer tagged with Deezer's broad album genre
        ("Dance"), so a genre in a Deezer row's tags is somebody's own."""
        from neezer.deezer import analysis as ana

        t = self._deezer_track()
        t.genre = "Dance"
        self.assertIsNotNone(ana.file_genre(t))  # served, not refused as Deezer's

    def test_someone_elses_upload_is_not_answered(self):
        from neezer.db import User

        UserManager.add("bob", "B0b", admin=False)
        bob = User.get(name="bob")
        t = self._local_track(genre="Frenchcore", owner=self._other_owner())
        self.client.post("/api/login", json={"username": "bob", "password": "B0b"})
        uid = str(t.id)
        self.assertEqual(
            self.client.post("/api/analyses", json={"ids": [uid]}).get_json()["analyses"], {}
        )
        self.assertFalse(self.client.get(f"/api/analysis/{uid}").get_json()["ready"])
        self.assertIsNotNone(bob)

    def _other_owner(self):
        from neezer.db import User

        UserManager.add("carol", "C4rol", admin=False)
        return User.get(name="carol")

    def test_batch_rejects_a_non_list(self):
        self._login()
        rv = self.client.post("/api/analyses", json={"ids": "nope"})
        self.assertEqual(rv.status_code, 400)

    def test_asking_never_waits_on_a_measurement(self):
        """A request must never be what runs a three-second ffmpeg pass.

        The player asks about tracks it is ABOUT to play; an answer that arrives
        a minute later is no answer, and the request would hold a thread for the
        whole of it. Queuing one on a background thread is fine and is the point
        of `pending` — but `analyze_track` itself is never called on the request
        thread, and with nothing to gain by measuring (no head, no extractor) it
        is not queued at all.
        """
        import neezer.webui.analysis as web_ana  # noqa: F401
        from neezer.deezer import analysis as ana

        self._login()
        t = self._deezer_track()
        called = []
        orig_analyze, orig_queue = ana.analyze_track, ana.queue_analysis
        orig_req = ana.request_analysis
        ana.analyze_track = lambda *a, **k: called.append("analyze")
        ana.queue_analysis = lambda *a, **k: called.append("queue")
        # "Nothing to gain by measuring" — the server says so, and no job is
        # started. `analyze_track` is the one thing that must never run here.
        ana.request_analysis = lambda *a, **k: False
        try:
            self.client.get(f"/api/analysis/{t.deezer_id}")
            body = self.client.post(
                "/api/analyses", json={"ids": [t.deezer_id]}
            ).json
        finally:
            ana.analyze_track, ana.queue_analysis = orig_analyze, orig_queue
            ana.request_analysis = orig_req
        self.assertEqual(called, [])
        self.assertEqual(body["pending"], [])

    def test_a_measurable_track_is_queued_and_named_pending(self):
        """The server says "ask again", without measuring during the request."""
        from neezer.deezer import analysis as ana

        self._login()
        t = self._deezer_track()
        asked = []
        orig_req = ana.request_analysis
        ana.request_analysis = lambda *a, **k: (asked.append(a[0]) or True)
        try:
            body = self.client.post(
                "/api/analyses", json={"ids": [t.deezer_id]}
            ).json
        finally:
            ana.request_analysis = orig_req
        self.assertNotIn(t.deezer_id, body["analyses"])
        self.assertEqual(body["pending"], [t.deezer_id])
        self.assertEqual(len(asked), 1)
        self.assertEqual(str(asked[0].deezer_id), str(t.deezer_id))

    def test_request_analysis_measures_without_a_head(self):
        """The player runs no classifier of its own any more, so the server's
        measurement is the only genre and tempo a track gets: a client's ask is
        accepted with no head and no extractor — only ffmpeg and a file count."""
        from neezer.deezer import analysis as ana

        t = self._deezer_track()
        t.path = __file__
        queued = []
        orig_ff, orig_queue = ana.ffmpeg_available, ana.queue_analysis
        ana.ffmpeg_available = lambda: True
        ana.queue_analysis = lambda track, provider=None: (
            queued.append(track.id), ana._inflight.add(str(track.id))
        )
        try:
            self.assertTrue(ana.request_analysis(t))
            self.assertEqual(queued, [t.id])
            ana.ffmpeg_available = lambda: False
            ana._inflight.discard(str(t.id))
            self.assertFalse(ana.request_analysis(t))
        finally:
            ana.ffmpeg_available, ana.queue_analysis = orig_ff, orig_queue
            ana._inflight.discard(str(t.id))

    def test_request_analysis_dedupes_and_reports_acceptance(self):
        """Two asks while the first is in flight start ONE job, and both are
        told yes — the client's second poll is not a reason to redo the work."""
        from neezer.deezer import analysis as ana

        t = self._deezer_track()
        t.path = __file__
        started = []
        orig_thread = ana.threading.Thread
        orig_queue = ana.queue_analysis
        orig_ff = ana.ffmpeg_available

        class FakeThread:
            def __init__(self, *a, **k):
                started.append(k.get("name"))

            def start(self):
                pass

        # The real queue_analysis marks the id in flight (that is what makes the
        # dedupe work) and starts a worker thread; this keeps both, minus the job.
        def fake_queue(track, provider=None):
            ana._inflight.add(str(track.id))
            FakeThread(name="dz-analysis").start()

        ana.ffmpeg_available = lambda: True
        ana.queue_analysis = fake_queue
        ana.threading.Thread = FakeThread
        try:
            self.assertTrue(ana.request_analysis(t))
            self.assertEqual(len(started), 1)
            self.assertIn(str(t.id), ana._inflight)
            # Second ask while the first is in flight: accepted, not doubled.
            self.assertTrue(ana.request_analysis(t))
            self.assertEqual(len(started), 1)
        finally:
            ana.ffmpeg_available = orig_ff
            ana.threading.Thread = orig_thread
            ana.queue_analysis = orig_queue
            ana._inflight.discard(str(t.id))

    def test_analysis_skips_a_track_with_no_file(self):
        from neezer.deezer import analysis as ana

        t = self._deezer_track()
        self.assertIsNone(ana.analyze_track(t))

    def test_deezer_bpm_is_used_and_bounded(self):
        from neezer.deezer import analysis as ana

        t = self._deezer_track()

        class Prov:
            def __init__(self, bpm):
                self.bpm = bpm
                self.dz = self

            @property
            def api(self):
                return self

            def available(self):
                return True

            def get_track(self, sid):
                return {"bpm": self.bpm}

        def forget():  # the answer is kept in the row: start each ask afresh
            t.deezer_bpm = None
            ana._hints.clear()

        self.assertEqual(ana._deezer_bpm(Prov(174), t), 174.0)
        self.assertEqual(t.deezer_bpm, 174.0)
        # Deezer reports 0 for tracks it has no figure for; that is not a tempo.
        forget()
        self.assertIsNone(ana._deezer_bpm(Prov(0), t))
        self.assertEqual(t.deezer_bpm, 0.0)  # asked, and has none
        forget()
        self.assertIsNone(ana._deezer_bpm(Prov(9999), t))
        forget()
        self.assertIsNone(ana._deezer_bpm(None, t))

    def test_deezer_bpm_survives_an_outage(self):
        """A Deezer failure means "measure it yourself", never an exception."""
        from neezer.deezer import analysis as ana

        t = self._deezer_track()

        class Dead:
            dz = None

            def available(self):
                raise RuntimeError("boom")

        self.assertIsNone(ana._deezer_bpm(Dead(), t))

    # -- the published tempo, before there is a file ---------------------

    class _TempoProvider:
        """Enough of DeezerProvider for the published-tempo lookup."""

        def __init__(self, bpm=None, up=True):
            self.bpm = bpm
            self.up = up
            self.asked = []
            self.dz = self
            self.api = self

        def available(self):
            return self.up

        def get_track(self, sid):
            self.asked.append(str(sid))
            return {"bpm": self.bpm}

    def _fresh_hints(self):
        from neezer.deezer import analysis as ana

        self._drain()
        with ana._hint_lock:
            ana._hints.clear()
            ana._hint_queue.clear()
            ana._hint_queued.clear()

    def _drain(self):
        """Wait for the background lookup to finish (it is one daemon thread)."""
        from neezer.deezer import analysis as ana

        deadline = time.monotonic() + 60
        while ana._hint_worker is not None and time.monotonic() < deadline:
            time.sleep(0.005)
        self.assertIsNone(ana._hint_worker, "the tempo lookup never finished")

    def _ask(self, *ids):
        return self.client.post("/api/analyses", json={"ids": list(ids)}).get_json()

    def test_first_play_serves_the_published_tempo(self):
        """No file, no verdict — but Deezer's figure needs neither.

        The first ask never waits on Deezer: it names the track in `pending`,
        the lookup runs in the background, and the next poll is served the
        published bpm as a PROVISIONAL verdict. One lookup, however many polls.
        """
        self._fresh_hints()
        self._login()
        t = self._deezer_track()
        prov = self._TempoProvider(bpm=174)
        self.app.deezer = prov
        try:
            first = self._ask(t.deezer_id)
            self.assertEqual(first["analyses"], {})
            self.assertEqual(first["pending"], [str(t.deezer_id)])
            self._drain()
            second = self._ask(t.deezer_id)
            got = second["analyses"][str(t.deezer_id)]
            self.assertEqual(got["bpm"], 174.0)
            self.assertTrue(got["provisional"])
            self.assertEqual(got["bpmSource"], "deezer")
            self.assertIsNone(got["style"])
            self.assertLess(got["bpmConfidence"], 0.95)
            self.assertNotIn(str(t.deezer_id), second["pending"])
            self._ask(t.deezer_id)
            self.assertEqual(prov.asked, [str(t.deezer_id)])
            # The single-track endpoint serves the same thing.
            one = self.client.get(f"/api/analysis/{t.deezer_id}").get_json()
            self.assertTrue(one["ready"])
            self.assertTrue(one["provisional"])
            self.assertEqual(one["bpm"], 174.0)
        finally:
            self.app.deezer = None
            self._fresh_hints()

    def test_a_measured_verdict_outranks_the_published_tempo(self):
        from neezer.db import TrackAnalysis

        self._fresh_hints()
        self._login()
        t = self._deezer_track()
        TrackAnalysis.create(
            track=t, version=2, bpm=200.0, bpm_confidence=0.8,
            bpm_source="deezer+octave", style="frenchcore", style_confidence=0.7,
            archetype="hard", data="{}",
        )
        prov = self._TempoProvider(bpm=100)
        self.app.deezer = prov
        try:
            got = self._ask(t.deezer_id)["analyses"][str(t.deezer_id)]
            self.assertEqual(got["bpm"], 200.0)
            self.assertNotIn("provisional", got)
            self._drain()
            self.assertEqual(prov.asked, [])
        finally:
            self.app.deezer = None

    def test_no_published_figure_is_an_answer_and_an_outage_is_not(self):
        """Deezer's 0 is remembered for a day; an outage for two minutes.

        Neither is served as a tempo, and neither is an exception. A track
        Deezer has no figure for is not looked up again on the next poll; one
        it could not be asked about is, once the retry window has passed.
        """
        from neezer.deezer import analysis as ana

        self._fresh_hints()
        self._login()
        t = self._deezer_track("515151")
        u = self._deezer_track("525252")
        none = self._TempoProvider(bpm=0)
        self.app.deezer = none
        try:
            self._ask(t.deezer_id)
            self._drain()
            again = self._ask(t.deezer_id)
            self.assertEqual(again["analyses"], {})
            self.assertEqual(again["pending"], [])
            self.assertEqual(none.asked, [str(t.deezer_id)])
            with ana._hint_lock:
                self.assertGreater(ana._hints[str(t.deezer_id)][0] - time.monotonic(),
                                   ana.HINT_RETRY * 10)

            down = self._TempoProvider(bpm=140, up=False)
            self.app.deezer = down
            self._ask(u.deezer_id)
            self._drain()
            again = self._ask(u.deezer_id)
            self.assertEqual(again["analyses"], {})
            self.assertEqual(down.asked, [])  # the breaker said no: nobody was called
            with ana._hint_lock:
                left = ana._hints[str(u.deezer_id)][0] - time.monotonic()
            self.assertLessEqual(left, ana.HINT_RETRY)
        finally:
            self.app.deezer = None
            self._fresh_hints()

    def test_published_tempo_only_for_known_tracks_and_a_few_at_a_time(self):
        """Not a way to make the server fetch arbitrary ids, nor many at once."""
        from neezer.webui import analysis as web_ana

        self._fresh_hints()
        self._login()
        tracks = [self._deezer_track(str(600000 + i)) for i in range(12)]
        prov = self._TempoProvider(bpm=128)
        self.app.deezer = prov
        try:
            body = self._ask("777777", *[t.deezer_id for t in tracks])
            self._drain()
            self.assertNotIn("777777", prov.asked)  # no row: never looked up
            self.assertNotIn("777777", body["pending"])
            self.assertLessEqual(len(prov.asked), web_ana.TEMPO_HINT_MAX)
            # ...and in play order: the track about to play is looked up first.
            self.assertEqual(prov.asked[0], str(tracks[0].deezer_id))
        finally:
            self.app.deezer = None
            self._fresh_hints()

    def test_the_measurement_reuses_the_first_plays_lookup(self):
        """The archive's analysis takes the figure the first play already got."""
        from neezer.deezer import analysis as ana

        self._fresh_hints()
        self._login()
        t = self._deezer_track()
        self.app.deezer = self._TempoProvider(bpm=150)
        try:
            self._ask(t.deezer_id)
            self._drain()
        finally:
            self.app.deezer = None

        class Refuses:
            def available(self):
                raise AssertionError("Deezer asked twice for the same figure")

        self.assertEqual(ana._deezer_bpm(Refuses(), t), 150.0)
        self._fresh_hints()

    def test_bpm_audit_counts_how_deezer_relates_to_the_file(self):
        """The audit's arithmetic, on a library whose answers are known.

        The measurement is stubbed (the ffmpeg pass is not what is pinned
        here); what is pinned is the classification and the bookkeeping: the
        hardcore case — Deezer listing half the file's tempo — is named as
        such, a file too unsure to judge is counted apart rather than as a
        disagreement, and a track Deezer has no figure for is neither.
        """
        from neezer.deezer import analysis as ana

        cases = {
            # deezer id: (Deezer's figure, the file's reading, its confidence)
            "700001": (100.0, 200.4, 0.8),   # frenchcore listed at half
            "700002": (128.0, 127.9, 0.9),   # house: exact
            "700003": (87.0, 174.2, 0.7),    # dnb listed at half
            "700004": (140.0, 139.0, 0.1),   # the file cannot tell
            "700005": (0, 120.0, 0.9),       # Deezer has no figure
            "700006": (150.0, 100.1, 0.8),   # 3:2
        }
        by_path = {}
        for i, (sid, (_dz, file_bpm, conf)) in enumerate(cases.items()):
            t = self._deezer_track(sid)
            path = os.path.join(self.archive, f"{sid}.flac")
            with open(path, "wb") as f:
                f.write(b"fLaC")
            t.path = path
            t.last_modification = 1
            t.play_count = 100 - i
            t.save()
            by_path[path] = (file_bpm, conf, 0.5)

        class Prov(self._TempoProvider):
            def get_track(self, sid):
                self.asked.append(str(sid))
                return {"bpm": cases[str(sid)][0]}

        orig_measure, orig_ff = ana._measure_tempo, ana.ffmpeg_available
        ana._measure_tempo = lambda path: by_path[path]
        ana.ffmpeg_available = lambda: True
        try:
            s = ana.audit_published_tempo(Prov(), limit=10)
        finally:
            ana._measure_tempo, ana.ffmpeg_available = orig_measure, orig_ff
        self.assertIsNone(s["error"])
        self.assertEqual(s["scanned"], 6)
        self.assertEqual(s["published"], 5)
        self.assertEqual(s["none"], 1)
        self.assertEqual(s["unsure"], 1)
        self.assertEqual((s["agree"], s["half"], s["triplet"], s["other"]), (1, 2, 1, 0))
        self.assertEqual(
            sorted((d["deezer"], d["relation"]) for d in s["disagree"]),
            [(87.0, "half"), (100.0, "half"), (150.0, "triplet")],
        )
        # Nothing written: an audit is not a re-measure.
        from neezer.db import TrackAnalysis

        self.assertEqual(TrackAnalysis.select().count(), 0)
        # ...and without Deezer there is nothing to audit, which it says.
        self.assertIsNotNone(ana.audit_published_tempo(None)["error"])

    def test_a_running_job_is_pending_whatever_the_server_could_start(self):
        """The archiver's own job is worth coming back for.

        A first play is archived, and the archive queues the analysis. A server
        with no head and no extractor would refuse to START a job for a client,
        but one already running is still the verdict that client is waiting on.
        """
        from neezer.deezer import analysis as ana

        t = self._deezer_track()
        orig_ff = ana.ffmpeg_available
        ana.ffmpeg_available = lambda: False
        ana._inflight.add(str(t.id))
        try:
            self.assertTrue(ana.request_analysis(t))
        finally:
            ana.ffmpeg_available = orig_ff
            ana._inflight.discard(str(t.id))

    # -- the backfill job --------------------------------------------------

    def test_analysis_backfill_requires_login(self):
        self.assertEqual(self.client.get("/api/analysis/backfill").status_code, 401)
        self.assertEqual(
            self.client.post("/api/analysis/backfill", json={}).status_code, 401
        )

    def test_analysis_workers_are_clamped_and_persisted(self):
        from neezer.webui import analysis as wa

        from neezer.deezer.analysis import auto_workers

        self._login()
        # 0 is the default and it MEANS something: "size it from the machine".
        # Nobody should have to be told how many cores their server has to get
        # more than one of them used.
        self.assertEqual(wa._workers(), 0)
        self.assertEqual(wa._set_workers(99), wa.ANALYSIS_WORKERS_MAX)
        self.assertEqual(wa._workers(), wa.ANALYSIS_WORKERS_MAX)
        self.assertEqual(wa._set_workers(0), 0)
        body = self.client.get("/api/analysis/backfill").json
        self.assertEqual(body["workers_setting"], 0)
        # …and the studio is told what auto resolved to, rather than showing 0.
        self.assertEqual(body["workers_auto"], auto_workers(0))
        self.assertGreaterEqual(body["workers_auto"], 1)
        self.assertIn("running", body)

    def test_backfill_runs_several_workers(self):
        """The parallel loop: several tracks analysed at once, each thread using
        the database on its own."""
        from neezer.db import Track
        from neezer.deezer import analysis as ana

        for i in range(3):
            t = self._deezer_track(str(500 + i))
            t.last_modification = 1
            t.save()
        # The query must see them before the loop; if it does not, the failure is
        # in the fixture, not in the parallelism.
        self.assertEqual(
            Track.select().where(Track.last_modification > 0).count(), 3
        )

        seen = []

        def fake_analyze(track, provider=None, force=False):
            seen.append(str(track.id))
            return object(), None  # (row, reason) — a truthy "row"

        original_analyze = ana.analyze_track_verbose
        original_isfile = ana.os.path.isfile
        original_ffmpeg = ana.ffmpeg_available
        ana.analyze_track_verbose = fake_analyze
        ana.os.path.isfile = lambda p: True  # the fixture has no real audio
        ana.ffmpeg_available = lambda: True  # CI has no ffmpeg either
        try:
            stats = ana.backfill(workers=2)
        finally:
            ana.analyze_track_verbose = original_analyze
            ana.os.path.isfile = original_isfile
            ana.ffmpeg_available = original_ffmpeg
        self.assertEqual(stats["scanned"], 3, stats)
        self.assertEqual(stats["done"], 3, stats)
        self.assertEqual(len(seen), 3, stats)
        self.assertIsNone(stats["error"])

    def test_a_failed_track_reports_why_and_which(self):
        """"analysis failed" is not a bug report.

        The whole job used to surface one filename and the word "failed", so a
        corrupt archive, a file deleted under us and an ffmpeg without
        aspectralstats all looked identical from the app — and the only place
        the reason existed was the container log. The run must carry the cause
        of every failure and the name of every track it happened to.
        """
        from neezer.db import Track
        from neezer.deezer import analysis as ana

        for i in range(3):
            t = self._deezer_track(str(900 + i))
            t.last_modification = 1
            t.save()
        self.assertEqual(Track.select().where(Track.last_modification > 0).count(), 3)

        calls = []

        def flaky(track, provider=None, force=False):
            calls.append(str(track.id))
            if len(calls) == 1:
                return None, "spectral pass: ffmpeg exited 1: Invalid data found"
            if len(calls) == 2:
                return None, "spectral pass: ffmpeg exited 1: Invalid data found"
            return object(), None

        orig = (ana.analyze_track_verbose, ana.os.path.isfile, ana.ffmpeg_available)
        ana.analyze_track_verbose = flaky
        ana.os.path.isfile = lambda p: True
        ana.ffmpeg_available = lambda: True
        try:
            stats = ana.backfill(workers=1)
        finally:
            (ana.analyze_track_verbose, ana.os.path.isfile,
             ana.ffmpeg_available) = orig

        self.assertEqual(stats["failed"], 2, stats)
        self.assertEqual(stats["done"], 1, stats)
        # Every failure is named, with the reason it gave.
        self.assertEqual(len(stats["failures"]), 2, stats)
        for f in stats["failures"]:
            self.assertIn("Invalid data found", f["reason"])
            self.assertTrue(f["track"])
        # The reasons are tallied, so the one-line summary can name the cause
        # that dominates the run instead of whichever file came first.
        self.assertEqual(
            stats["failure_reasons"],
            {"spectral pass: ffmpeg exited 1: Invalid data found": 2},
            stats,
        )
        # ...and the summary itself says a cause, not just a count.
        self.assertIn("Invalid data found", stats["error"])
        self.assertIn("2", stats["error"])

    def test_the_failure_sample_is_bounded(self):
        """A library-wide breakage must not make the status payload unbounded."""
        from neezer.deezer import analysis as ana

        stats = {"failed": 0, "failures": [], "failure_reasons": {}}

        class FakeTrack:
            path = "/archive/x.flac"
            id = "fake"
            title = "x"

        for _ in range(ana.FAILURE_SAMPLE_MAX + 25):
            stats["failed"] += 1
            ana._record_failure(stats, FakeTrack(), "spectral pass: boom")

        self.assertEqual(len(stats["failures"]), ana.FAILURE_SAMPLE_MAX)
        # The tally, unlike the sample, counts every one of them.
        self.assertEqual(
            stats["failure_reasons"]["spectral pass: boom"],
            ana.FAILURE_SAMPLE_MAX + 25,
        )

    def test_a_missing_file_says_so_rather_than_failing_blankly(self):
        """The DB says archived and the disk disagrees: its own sentence.

        It is the one failure that is not about the audio at all, and reporting
        it as "analysis failed" sent the operator hunting for a decoder bug.
        """
        from neezer.deezer import analysis as ana

        t = self._deezer_track("950")
        row, reason = ana.analyze_track_verbose(t)
        self.assertIsNone(row)
        self.assertIn("missing", reason)
        # The legacy one-value entry point still behaves exactly as it did.
        self.assertIsNone(ana.analyze_track(t))

    def test_a_broken_file_reports_what_ffmpeg_actually_said(self):
        """The whole chain, from ffmpeg's stderr to the line the operator reads.

        This is the regression that made the analysis undebuggable: ffmpeg says
        exactly what is wrong with a file, `_spectral` had that text in hand and
        raised "ffmpeg exited 1" instead, `analyze_track` turned that into None,
        and the job turned None into "<file>: analysis failed". Four layers,
        each dropping a little more, and nothing left at the end to act on.
        """
        from neezer.deezer import analysis as ana

        stderr = (
            b"ffmpeg version 6.1.1 Copyright (c) 2000-2023\n"
            b"  built with gcc 13\n"
            b"configuration: --enable-gpl\n"
            b"Input #0, flac, from '/archive/a/b/02 - Steal Your Heart.flac':\n"
            b"  Duration: 00:03:21.03, bitrate: 912 kb/s\n"
            b"[flac @ 0x5581] Invalid data found when processing input\n"
        )

        class FakeProc:
            returncode = 1
            stdout = b""

        FakeProc.stderr = stderr
        t = self._deezer_track("960")
        orig = (ana.subprocess.run, ana.os.path.isfile, ana.ffmpeg_available)
        ana.subprocess.run = lambda *a, **k: FakeProc()
        ana.os.path.isfile = lambda p: True
        ana.ffmpeg_available = lambda: True
        try:
            row, reason = ana.analyze_track_verbose(t)
        finally:
            ana.subprocess.run, ana.os.path.isfile, ana.ffmpeg_available = orig

        self.assertIsNone(row)
        # The stage, and then ffmpeg's own words.
        self.assertTrue(reason.startswith("spectral pass:"), reason)
        self.assertIn("Invalid data found when processing input", reason)
        # The banner is not the reason and must not crowd out the one that is.
        self.assertNotIn("ffmpeg version", reason)

    # -- ffmpeg aborting on its own bug ------------------------------------
    @staticmethod
    def _aspectralstats(n):
        """n frames of aspectralstats metadata, as ametadata prints them."""
        return "".join(
            f"lavfi.aspectralstats.centroid={1200 + (i % 97)}\n"
            f"lavfi.aspectralstats.spread={800 + (i % 51)}\n"
            f"lavfi.aspectralstats.flatness=0.{100 + (i % 800):03d}\n"
            f"lavfi.aspectralstats.entropy=0.{500 + (i % 400):03d}\n"
            f"lavfi.aspectralstats.rolloff={4000 + (i % 300)}\n"
            f"lavfi.aspectralstats.flux=0.{10 + (i % 80):03d}\n"
            for i in range(n)
        ).encode()

    @staticmethod
    def _ebur128_abort():
        """stderr of a run that measured the whole track and then aborted.

        Verbatim in shape from a real one: ebur128's per-frame readout right
        to the end of the file, then ffmpeg's own assertion as it flushes.
        """
        progress = "".join(
            f"[Parsed_ebur128_0 @ 0x75e4ac003340] t: {t / 10:.6f} TARGET:-23 "
            f"LUFS M: -39.8 S: -32.3 I: -10.3 LUFS LRA: 9.5 LU\n"
            for t in range(1900, 1913)
        )
        return (
            "ffmpeg version 7.1 Copyright (c) 2000-2024\n"
            "  built with gcc 14\n"
            "Input #0, flac, from '/archive/x/02 - Steal Your Heart.flac':\n"
            "  Duration: 00:03:11.20, bitrate: 913 kb/s\n"
            + progress
            + "Assertion best_input >= 0 failed at "
              "src/fftools/ffmpeg_filter.c:2122\n"
        ).encode()

    def test_ffmpeg_aborting_at_eof_does_not_lose_the_measurement(self):
        """SIGABRT after measuring the whole track is not a failed measurement.

        Some ffmpeg builds trip `av_assert0(best_input >= 0)` in the CLI's
        filtergraph scheduler while flushing at end of stream. The process dies
        having already printed every frame of a perfectly healthy file, and
        judging the run by its exit code threw a COMPLETE measurement away and
        called the track broken.
        """
        from neezer.deezer import analysis as ana

        class Aborted:
            returncode = -6  # SIGABRT

        Aborted.stdout = self._aspectralstats(2050)
        Aborted.stderr = self._ebur128_abort()

        runs = []
        orig = ana.subprocess.run
        ana.subprocess.run = lambda cmd, **k: (runs.append(cmd), Aborted())[1]
        try:
            feats = ana._spectral("/archive/x/02 - Steal Your Heart.flac")
        finally:
            ana.subprocess.run = orig

        self.assertEqual(feats["frames"], 2050)
        # ebur128 prints the integrated loudness and the range on every line,
        # so the figures the missing Summary would have carried are still there.
        self.assertEqual(feats["lufs"], -10.3)
        self.assertEqual(feats["lra"], 9.5)
        # And it cost ONE decode: a salvage that re-read the file would undo
        # the reason both measurements share a pass in the first place.
        self.assertEqual(len(runs), 1)

    def test_a_crash_with_nothing_measured_retries_without_the_loudness_meter(self):
        """Keep the filter there is no verdict without; measure the loudness alone.

        The retry is what saves the verdict, but the meter it drops carries the
        ReplayGain — this is the exact path that used to leave a track with
        `gain none` for good (`tests/test_gain_repair.py`). One ebur128-only
        pass brings the loudness back, and that is the whole extra cost.
        """
        from neezer.deezer import analysis as ana

        class Aborted:
            returncode = -6
            stdout = b""

        Aborted.stderr = self._ebur128_abort()

        class Retried:
            returncode = 0
            stderr = b""

        Retried.stdout = self._aspectralstats(900)

        class Loudness:
            returncode = 0
            stdout = b""
            stderr = b"    I:          -10.3 LUFS\n    LRA:         9.5 LU\n"

        runs = []

        def fake(cmd, **k):
            runs.append(cmd)
            if len(runs) == 1:
                return Aborted()
            return Retried() if len(runs) == 2 else Loudness()

        orig = ana.subprocess.run
        ana.subprocess.run = fake
        try:
            feats = ana._spectral("/archive/x/y.flac")
        finally:
            ana.subprocess.run = orig

        self.assertEqual(len(runs), 3)
        self.assertIn("ebur128", " ".join(runs[0]))
        self.assertIn("aspectralstats", " ".join(runs[0]))
        self.assertNotIn("ebur128", " ".join(runs[1]))
        self.assertIn("aspectralstats", " ".join(runs[1]))
        self.assertIn("ebur128", " ".join(runs[2]))
        self.assertNotIn("aspectralstats", " ".join(runs[2]))
        self.assertEqual(feats["frames"], 900)
        self.assertEqual(feats["lufs"], -10.3)
        self.assertEqual(feats["lra"], 9.5)

    def test_a_crash_that_measured_almost_nothing_is_still_a_failure(self):
        """Salvage is for a run that finished the track, not one that died early.

        Two frames is an intro, and medians taken over it would describe
        nothing. A verdict built from that is worse than no verdict.
        """
        from neezer.deezer import analysis as ana

        class Aborted:
            returncode = -6

        Aborted.stdout = self._aspectralstats(3)
        Aborted.stderr = self._ebur128_abort()

        orig = ana.subprocess.run
        ana.subprocess.run = lambda cmd, **k: Aborted()
        try:
            with self.assertRaises(RuntimeError) as caught:
                ana._spectral("/archive/x/y.flac")
        finally:
            ana.subprocess.run = orig

        # ...and it still says exactly what happened.
        self.assertIn("Assertion best_input", str(caught.exception))
        self.assertIn("-6", str(caught.exception))

    def test_a_clean_run_reads_the_summary_not_the_running_line(self):
        """The Summary block is authoritative where it exists."""
        from neezer.deezer import analysis as ana

        class Ok:
            returncode = 0

        Ok.stdout = self._aspectralstats(500)
        Ok.stderr = (
            "[Parsed_ebur128_0 @ 0x1] t: 10.000000 TARGET:-23 LUFS "
            "M: -20.0 S: -20.0 I: -9.9 LUFS LRA: 1.1 LU\n"
            "[Parsed_ebur128_0 @ 0x1] Summary:\n"
            "\n"
            "  Integrated loudness:\n"
            "    I:          -7.5 LUFS\n"
            "    Threshold:  -17.6 LUFS\n"
            "\n"
            "  Loudness range:\n"
            "    LRA:         4.2 LU\n"
        ).encode()

        orig = ana.subprocess.run
        ana.subprocess.run = lambda cmd, **k: Ok()
        try:
            feats = ana._spectral("/archive/x/y.flac")
        finally:
            ana.subprocess.run = orig

        self.assertEqual(feats["lufs"], -7.5)
        self.assertEqual(feats["lra"], 4.2)

    def test_the_read_limit_stops_the_demuxer_not_the_output(self):
        """`-t` before `-i` ends the input cleanly instead of trimming after
        the filter graph — less decoding, and an ordinary end of stream for
        the filters to flush from."""
        from neezer.deezer import analysis as ana

        cmd = ana._spectral_cmd("/archive/x/y.flac")
        self.assertLess(cmd.index("-t"), cmd.index("-i"))
        self.assertEqual(cmd[cmd.index("-t") + 1], str(ana.MAX_SECONDS))

    def test_ffmpeg_tail_keeps_the_error_and_drops_the_banner(self):
        """ffmpeg always says what went wrong; the banner never does."""
        from neezer.deezer import analysis as ana

        err = (
            "ffmpeg version 6.1 Copyright (c) 2000-2023\n"
            "  built with gcc 13\n"
            "  libavutil      58. 29.100\n"
            "configuration: --enable-gpl\n"
            "Input #0, flac, from '/archive/x.flac':\n"
            "  Duration: 00:03:21.00, bitrate: 900 kb/s\n"
            "[flac @ 0x55] Invalid data found when processing input\n"
        )
        tail = ana.ffmpeg_tail(err)
        self.assertIn("Invalid data found when processing input", tail)
        self.assertNotIn("ffmpeg version", tail)
        self.assertNotIn("configuration", tail)
        # Bounded: a runaway stderr must not become the status payload.
        self.assertLessEqual(len(ana.ffmpeg_tail("x" * 5000)), 400)
        self.assertEqual(ana.ffmpeg_tail(""), "")
        self.assertEqual(ana.ffmpeg_tail(None), "")

        # A filter's per-frame readout is telemetry, and ebur128 prints one
        # every 100 ms — keeping the last lines verbatim buried the assertion
        # that actually explained the crash under two progress dumps.
        tail = ana.ffmpeg_tail(self._ebur128_abort().decode())
        self.assertIn("Assertion best_input >= 0", tail)
        self.assertNotIn("TARGET:-23", tail)

    def test_a_killed_backfill_resumes_where_it_stopped(self):
        """A library job runs for hours on a thread inside the web server. A
        restart, a worker recycle or an OOM must cost the page it was on, not
        the hundred thousand tracks it had already measured."""
        from neezer.db import Meta, Track
        from neezer.deezer import analysis as ana

        for i in range(6):
            t = self._deezer_track(str(600 + i))
            t.last_modification = 1
            t.save()

        seen = []
        original_page = ana.PAGE_SIZE
        original_analyze = ana.analyze_track_verbose
        original_isfile = ana.os.path.isfile
        original_ffmpeg = ana.ffmpeg_available
        ana.PAGE_SIZE = 2
        ana.os.path.isfile = lambda p: True
        ana.ffmpeg_available = lambda: True

        class Stop(BaseException):
            pass

        def die_after_one_page(track, provider=None, force=False):
            seen.append(str(track.id))
            if len(seen) >= 3:  # mid-way through the second page
                # A BaseException, because this stands in for the process being
                # taken away — not for a track that failed to measure, which the
                # job already survives on its own.
                raise Stop()
            return object(), None

        try:
            ana.analyze_track_verbose = die_after_one_page
            with self.assertRaises(Stop):
                ana.backfill(workers=1)
            # The cursor names the end of the page that COMPLETED, so the page
            # it died in is replayed rather than skipped.
            self.assertIsNotNone(Meta.get_or_none(Meta.key == ana.ANALYSIS_CURSOR_KEY))
            first_page = list(seen)

            resumed = []
            ana.analyze_track_verbose = lambda track, provider=None, force=False: (
                resumed.append(str(track.id)) or (object(), None)
            )
            stats = ana.backfill(workers=1)
        finally:
            ana.PAGE_SIZE = original_page
            ana.analyze_track_verbose = original_analyze
            ana.os.path.isfile = original_isfile
            ana.ffmpeg_available = original_ffmpeg

        order = [
            str(t.id)
            for t in Track.select()
            .where(Track.last_modification > 0)
            .order_by(Track.id)
        ]
        self.assertEqual(first_page[:2], order[:2])
        # It picked up at the page it died in, and finished the library.
        self.assertEqual(resumed, order[2:])
        self.assertEqual(stats["done"], len(order) - 2)
        # A completed run leaves nothing to resume from.
        self.assertIsNone(Meta.get_or_none(Meta.key == ana.ANALYSIS_CURSOR_KEY))

    def test_a_checkpoint_from_a_different_run_is_not_resumed(self):
        """"Re-measure everything" and "measure what is missing" are different
        runs: resuming one from the other's cursor would silently skip the front
        of the library."""
        from neezer.deezer import analysis as ana

        self.assertIsNone(ana._checkpoint_read(ana.ANALYSIS_CURSOR_KEY, force=False))
        marker = self._deezer_track("777")
        ana._checkpoint_write(ana.ANALYSIS_CURSOR_KEY, marker.id, force=True)
        self.assertEqual(
            ana._checkpoint_read(ana.ANALYSIS_CURSOR_KEY, force=True), marker.id
        )
        self.assertIsNone(ana._checkpoint_read(ana.ANALYSIS_CURSOR_KEY, force=False))
        ana._checkpoint_clear(ana.ANALYSIS_CURSOR_KEY)
        self.assertIsNone(ana._checkpoint_read(ana.ANALYSIS_CURSOR_KEY, force=True))

    def test_the_analysis_worker_reports_progress_and_finishes(self):
        from neezer.deezer import analysis as ana
        from neezer.webui import analysis as wa

        self._login()

        def fake_backfill(provider=None, force=False, limit=None, workers=1, on_stats=None,
                          throttle=None):
            stats = {"scanned": 0, "done": 0, "skipped": 0, "failed": 0, "error": None}
            for _ in range(3):
                stats["scanned"] += 1
                stats["done"] += 1
                if on_stats:
                    on_stats(stats)
            return stats

        original = ana.backfill
        ana.backfill = fake_backfill
        try:
            with wa._analysis_lock:
                wa._analysis_job.update(
                    running=True, started=now().isoformat(), total=3,
                    scanned=0, done=0, skipped=0, failed=0, error=None,
                    force=False, workers=2,
                )
            wa._run_analysis(self.app, False, 2, None)
        finally:
            ana.backfill = original

        job = self.client.get("/api/analysis/backfill").json
        self.assertFalse(job["running"])
        self.assertEqual(job["done"], 3)
        self.assertEqual(job["scanned"], 3)
        self.assertIsNotNone(job["finished"])
        self.assertIsNone(job["error"])

    # -- versions per track, the plan, the nightly window ------------------

    def _stamped(self, n, **row):
        from neezer.db import TrackAnalysis
        from neezer.deezer import analysis as ana

        t = self._deezer_track(str(n))
        t.last_modification = 1
        t.save()
        fields = dict(version=ana.ANALYSIS_VERSION, embed_version=0, decided_head=None)
        fields.update(row)
        TrackAnalysis.create(track=t, analyzed=now(), **fields)
        return t

    def test_the_plan_counts_what_is_out_of_date_at_each_step(self):
        from neezer.deezer import analysis as ana
        from neezer.deezer import embedding as emb
        from neezer.webui import analysis as wa

        self._login()
        head = ana.current_head_id()
        self._stamped(1, embed_version=emb.EMBED_VERSION, decided_head=head)  # current
        self._stamped(2, version=ana.ANALYSIS_VERSION - 1,
                      embed_version=emb.EMBED_VERSION, decided_head=head)  # old measure
        self._stamped(3, embed_version=emb.EMBED_VERSION, decided_head="old-head")
        t = self._deezer_track("4")  # archived, never measured
        t.last_modification = 1
        t.save()
        with mock.patch.object(emb, "why_unavailable", lambda: None):
            p = wa.plan()
        self.assertEqual(p["total"], 4)
        self.assertEqual(p["unmeasured"], 1)
        self.assertEqual(p["stale_measure"], 1)
        self.assertEqual(p["stale_decide"], 1)
        self.assertEqual(p["current"], 1)
        self.assertEqual(p["todo"], 3)
        body = self.client.get("/api/analysis/plan").json
        self.assertIn("schedule", body)

    def test_a_row_says_which_head_decided_it_and_a_new_head_restamps(self):
        from neezer.db import TrackAnalysis
        from neezer.deezer import analysis as ana

        t = self._stamped(5)
        ana.reapply_head()
        self.assertEqual(
            TrackAnalysis.get(TrackAnalysis.track == t).decided_head, ana.current_head_id()
        )

    def test_the_nightly_window_runs_once_a_day_and_joins_a_restart(self):
        from datetime import datetime

        from neezer.webui import analysis as wa

        s = {"enabled": True, "at": "03:00", "hours": 6}
        day = lambda h, m=0, d=1: datetime(2026, 11, d, h, m)
        self.assertIsNone(wa.window_due(s, day(2, 59), None))        # not yet
        self.assertIsNotNone(wa.window_due(s, day(3, 0), None))      # opens
        self.assertIsNotNone(wa.window_due(s, day(7, 30), None))     # restart inside
        self.assertIsNone(wa.window_due(s, day(9, 0), None))         # closed
        self.assertIsNone(wa.window_due(s, day(4, 0), "2026-11-01")) # already ran
        self.assertIsNotNone(wa.window_due(s, day(4, 0), "2026-10-31"))
        self.assertIsNone(wa.window_due({**s, "enabled": False}, day(4, 0), None))
        # A window across midnight belongs to the day it OPENED on.
        late = {"enabled": True, "at": "23:00", "hours": 6}
        self.assertIsNotNone(wa.window_due(late, day(2, 0, d=2), None))
        self.assertIsNone(wa.window_due(late, day(2, 0, d=2), "2026-11-01"))

    def test_the_schedule_is_validated_and_persisted(self):
        self._login()
        r = self.client.put("/api/analysis/schedule",
                            json={"enabled": False, "at": "99:99", "hours": 500})
        self.assertEqual(r.status_code, 200)
        got = r.json["schedule"]
        self.assertFalse(got["enabled"])
        self.assertEqual(got["at"], "03:00")  # unparseable falls back
        self.assertEqual(got["hours"], 23)
        self.assertEqual(self.client.get("/api/analysis/plan").json["schedule"], got)

    def test_stop_cancels_the_running_job_and_a_stopped_walk_keeps_its_cursor(self):
        from neezer.db import Meta
        from neezer.deezer import analysis as ana
        from neezer.webui import analysis as wa

        self._login()
        with wa._analysis_lock:
            wa._analysis_job.update(running=True, cancel=False)
        self.assertTrue(self.client.post("/api/analysis/backfill/stop").json["cancel"])
        with wa._analysis_lock:
            wa._analysis_job.update(running=False, cancel=False)

        for i in range(4):
            t = self._deezer_track(str(700 + i))
            t.last_modification = 1
            t.save()

        class Gate:
            """Lets one track through, then says the window closed."""
            def __init__(self):
                self.n = 0
            def wait(self):
                self.n += 1
                return self.n <= 1
            def spent(self, _):
                pass

        orig = (ana.PAGE_SIZE, ana.analyze_track_verbose, ana.os.path.isfile,
                ana.ffmpeg_available)
        ana.PAGE_SIZE = 2
        ana.analyze_track_verbose = lambda *a, **k: (object(), None)
        ana.os.path.isfile = lambda p: True
        ana.ffmpeg_available = lambda: True
        try:
            stats = ana.backfill(workers=1, throttle=Gate())
        finally:
            (ana.PAGE_SIZE, ana.analyze_track_verbose, ana.os.path.isfile,
             ana.ffmpeg_available) = orig
        self.assertTrue(stats.get("stopped"))
        self.assertEqual(stats["done"], 1)
        # Stopped inside the FIRST page: no checkpoint, so nothing is skipped on resume.
        self.assertIsNone(Meta.get_or_none(Meta.key == ana.ANALYSIS_CURSOR_KEY))


class GenreStudioTestCase(unittest.TestCase):
    """The tagging studio's API (neezer/webui/genre.py + deezer/genre.py).

    The extractor itself is not exercised — it needs onnxruntime and a
    third-party model this repository deliberately does not ship. What is pinned
    is everything the studio actually depends on: that writes are the admin's
    alone, that a vector can be read back WITHOUT the optional dependency that
    produced it, that asking for vectors can never start an extraction, and
    above all that a head the browser trained arrives and evaluates to the same
    answer here — an encoding that drifts by one offset would not fail, it would
    quietly classify everything wrong.
    """

    def setUp(self):
        self.__db = tempfile.mkstemp()
        self.__dir = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()

        db_path = self.__db[1]
        cache = self.__dir

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(
                    self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True
                )

        self.app = create_application(Config())
        UserManager.add("alice", "Alic3", admin=True)
        UserManager.add("bob", "B0bbb", admin=False)
        self.client = self.app.test_client()
        from neezer.deezer import genre as gen
        from neezer.webui import genre as wg

        gen.invalidate()
        # The prototype is cached module-globally too, and it reads embeddings
        # off disk — so a cache left over from another test's database would be
        # read back against THIS one's tracks.
        gen.invalidate_centroids()
        # Job state is module-global: reset it so tests never inherit a run.
        with wg._embed_lock:
            wg._embed_job.update(
                running=False, started=None, finished=None, force=False,
                total=0, scanned=0, done=0, skipped=0, failed=0, error=None,
            )
        with wg._extractor_lock:
            wg._extractor_job.update(
                running=False, started=None, ok=None, result=None,
                progress=[], error=None,
            )
        # Storing or disabling a head starts a re-application of the library on
        # a thread; here it is recorded instead, and the tests that are about it
        # drive the worker themselves.
        self.relabels = []
        self._spawn = wg._spawn
        wg._spawn = lambda fn, *args: self.relabels.append(args)
        with wg._relabel_lock:
            wg._relabel_job.update(running=False, again=False, error=None)
        # Mark the engine vocabulary as already seeded so the tests that predate
        # it start from an empty studio. The seeding tests clear this row.
        Meta.create(key=gen.SEED_META_KEY, value=gen.seed_signature())

    def tearDown(self):
        from neezer.deezer import genre as gen
        from neezer.webui import genre as wg

        wg._spawn = self._spawn
        with wg._relabel_lock:
            wg._relabel_job.update(running=False, again=False)
        gen.invalidate()
        gen.invalidate_centroids()
        release_database()
        shutil.rmtree(self.__dir, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _login(self, who="alice", pw="Alic3"):
        return self.client.post("/api/login", json={"username": who, "password": pw})

    def _track(self, sid="424242", archived=True):
        from neezer.deezer import library

        root = library.get_root_folder(self.archive)
        t = library.upsert_track(raw_track(sid, title="T" + sid), root)
        if archived:
            # The studio only ever sees archived rows; last_modification is what
            # marks one as being on disk.
            t.last_modification = 1
            t.play_count = int(sid) % 97
            t.save()
        return t

    def _tag(self, name, archetype=None):
        r = self.client.post(
            "/api/genre/tags", json={"name": name, "archetype": archetype}
        )
        self.assertEqual(r.status_code, 200, r.data)
        return r.json

    def _store_embedding(self, track, vec):
        from neezer.deezer import embedding as emb

        os.makedirs(os.path.dirname(track.path), exist_ok=True)
        with open(track.path, "wb") as fp:
            fp.write(b"\0")
        self.assertTrue(emb.save_embedding(track, vec))

    # -- access ------------------------------------------------------------

    def test_requires_login(self):
        for path in ("/api/genre/status", "/api/genre/candidates", "/api/genre/model"):
            self.assertEqual(self.client.get(path).status_code, 401, path)
        self.assertEqual(
            self.client.post("/api/genre/tags", json={"name": "x"}).status_code, 401
        )

    def test_writes_are_the_admin_s_alone(self):
        """One library, one model: two people tagging it would train it against
        itself."""
        self._login("bob", "B0bbb")
        self.assertEqual(
            self.client.post("/api/genre/tags", json={"name": "zaag"}).status_code, 403
        )
        self.assertEqual(self.client.get("/api/genre/candidates").status_code, 403)
        self.assertEqual(
            self.client.put("/api/genre/model", json={}).status_code, 403
        )
        self.assertEqual(
            self.client.post("/api/genre/tags/defaults").status_code, 403
        )
        # ...but the label list is readable, because the player shows it.
        self.assertEqual(self.client.get("/api/genre/model").status_code, 200)
        self.assertEqual(self.client.get("/api/genre/status").status_code, 200)

    # -- the vocabulary ----------------------------------------------------

    def test_tag_crud(self):
        self._login()
        tag = self._tag("hardtekk", "hard")
        self.assertEqual(tag["name"], "hardtekk")
        self.assertEqual(tag["archetype"], "hard")
        # Creating the same name again is idempotent, not a duplicate.
        self.assertEqual(self._tag("hardtekk")["id"], tag["id"])

        r = self.client.patch(
            f"/api/genre/tags/{tag['id']}", json={"name": "hardtekk DE", "color": "#f00"}
        )
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json["name"], "hardtekk DE")
        self.assertEqual(r.json["color"], "#f00")

        self.assertEqual(
            self.client.patch(
                f"/api/genre/tags/{tag['id']}", json={"archetype": "banana"}
            ).status_code,
            400,
        )
        self.assertEqual(
            self.client.patch("/api/genre/tags/99999", json={"name": "x"}).status_code,
            404,
        )

    def _clear_seed_flag(self):
        from neezer.deezer import genre as gen

        Meta.delete().where(Meta.key == gen.SEED_META_KEY).execute()

    def test_the_engine_s_genres_are_seeded_on_first_visit(self):
        from neezer.deezer import analysis as ana

        self._clear_seed_flag()
        self._login()
        body = self.client.get("/api/genre/status").json
        by_name = {t["name"]: t for t in body["tags"]}
        expected = ana.known_genres()
        self.assertEqual(len(by_name), len(expected))
        for label, archetype in expected:
            self.assertIn(label, by_name)
            self.assertEqual(by_name[label]["archetype"], archetype)
            self.assertTrue(by_name[label]["color"])
        # The hardcore/tribe and dance additions are part of the engine's set.
        for label in (
            "Hardcore", "Tribe", "Speedcore", "Indus", "Rawstyle", "Hard techno",
            "Dance / EDM", "Drum & bass", "Dubstep", "Disco / funk", "Psytrance",
            "Phonk", "Hard pingpong", "German party",
        ):
            self.assertIn(label, by_name)
        # Idempotent: a second visit changes nothing.
        again = self.client.get("/api/genre/status").json
        self.assertEqual(len(again["tags"]), len(expected))

    def test_a_deleted_seeded_genre_does_not_come_back(self):
        self._clear_seed_flag()
        self._login()
        first = self.client.get("/api/genre/status").json["tags"][0]
        self.client.delete(f"/api/genre/tags/{first['id']}")
        names = [t["name"] for t in self.client.get("/api/genre/status").json["tags"]]
        self.assertNotIn(first["name"], names)

    def test_the_defaults_endpoint_only_adds_what_is_missing(self):
        self._clear_seed_flag()
        self._login()
        first = self.client.get("/api/genre/status").json["tags"][0]
        self.client.delete(f"/api/genre/tags/{first['id']}")
        r = self.client.post("/api/genre/tags/defaults")
        self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual(r.json["created"], 1)
        names = [t["name"] for t in self.client.get("/api/genre/status").json["tags"]]
        self.assertIn(first["name"], names)
        # Running it again adds nothing (and never duplicates).
        self.assertEqual(self.client.post("/api/genre/tags/defaults").json["created"], 0)

    def test_a_grown_engine_vocabulary_is_re_seeded(self):
        """A release that adds families must reach an existing install without
        the admin having to retype anything."""
        from neezer.deezer import analysis as ana
        from neezer.deezer import genre as gen

        # Pretend the last seed ran when the engine knew one genre fewer.
        row = Meta.get(Meta.key == gen.SEED_META_KEY)
        row.value = str(len(ana.known_genres()) - 1)
        row.save()
        self._login()
        body = self.client.get("/api/genre/status").json
        self.assertEqual(len(body["tags"]), len(ana.known_genres()))

    def test_a_guest_does_not_seed_the_vocabulary(self):
        self._clear_seed_flag()
        self._login("bob", "B0bbb")
        self.assertEqual(self.client.get("/api/genre/status").json["tags"], [])
        # ...and the admin still gets them afterwards.
        self._login()
        self.assertTrue(self.client.get("/api/genre/status").json["tags"])

    def test_deleting_a_tag_takes_its_labels_with_it(self):
        from neezer.db import TrackTag

        self._login()
        tag = self._tag("zaag")
        track = self._track("1001")
        self.client.post(
            "/api/genre/label", json={"track": track.deezer_id, "tag": tag["id"]}
        )
        self.assertEqual(TrackTag.select().count(), 1)
        self.assertEqual(
            self.client.delete(f"/api/genre/tags/{tag['id']}").status_code, 200
        )
        self.assertEqual(TrackTag.select().count(), 0)

    # -- labelling ---------------------------------------------------------

    def test_one_tag_per_track(self):
        """Re-labelling REPLACES. A track that is two genres at once teaches the
        head that the two describe the same sound."""
        from neezer.db import TrackTag

        self._login()
        a = self._tag("frenchcore")
        b = self._tag("uptempo")
        track = self._track("1002")
        for tag in (a, b):
            r = self.client.post(
                "/api/genre/label", json={"track": track.deezer_id, "tag": tag["id"]}
            )
            self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual(TrackTag.select().count(), 1)
        self.assertEqual(TrackTag.get().tag.name, "uptempo")

        # An explicit null clears it.
        r = self.client.post(
            "/api/genre/label", json={"track": track.deezer_id, "tag": None}
        )
        self.assertEqual(r.status_code, 200)
        self.assertIsNone(r.json["tag"])
        self.assertEqual(TrackTag.select().count(), 0)

    def test_a_manual_tag_outranks_the_measured_genre(self):
        """The tag button's whole point: an instant, correct genre.

        A hand-applied label is the only signal here that is not a guess, so it
        is served even when nothing has measured the track — the player gets the
        right genre at the first request rather than after the next backfill.
        """
        from neezer.deezer import analysis as ana

        self._login()
        tag = self._tag("techno", "groove")
        track = self._track("1020")
        self.client.post(
            "/api/genre/label", json={"track": track.deezer_id, "tag": tag["id"]}
        )
        body = self.client.post(
            "/api/analyses", json={"ids": [track.deezer_id]}
        ).json
        got = body["analyses"][track.deezer_id]
        self.assertEqual(got["style"], "techno")
        self.assertEqual(got["styleSource"], "tag")
        self.assertEqual(got["archetype"], "groove")
        # Nothing has measured it, so there is no tempo to claim...
        self.assertIsNone(got["bpm"])
        self.assertFalse(got["analysed"])
        # ...and nothing is queued for it either: the answer is already here.
        self.assertEqual(body["pending"], [])

    def test_a_tag_also_wins_inside_the_stored_verdict(self):
        """Tagging a track rewrites the verdict the analysis stores, so the two
        paths never disagree about the same track."""
        from neezer.db import TrackAnalysis
        from neezer.deezer import analysis as ana

        self._login()
        tag = self._tag("tekk", "hard")
        track = self._track("1021", archived=True)
        # The fixture writes a stub file, not audio; the passes are faked.
        os.makedirs(os.path.dirname(track.path), exist_ok=True)
        with open(track.path, "wb") as fp:
            fp.write(b"audio")
        feats = dict(
            bpm=0.0, bpm_confidence=0.0, pulse=0.0, centroid=1800.0, spread=1500.0,
            rolloff=5000.0, flatness=0.3, flatness_hi=0.45, entropy=0.6,
            flux_peak=2.0, lra=8.0, lufs=-12.0,
        )
        orig_ff = ana.ffmpeg_available
        orig_meas = ana._measure_tempo
        orig_spec = ana._spectral
        ana.ffmpeg_available = lambda: True
        ana._measure_tempo = lambda path: (174.0, 0.9, 0.8)
        ana._spectral = lambda path: dict(feats)
        try:
            ana.analyze_track(track)
            row = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
            self.assertIsNotNone(row)
            self.assertNotEqual(row.style, "tekk")

            self.client.post(
                "/api/genre/label", json={"track": track.deezer_id, "tag": tag["id"]}
            )
            ana.analyze_track(track, force=True)
            row = TrackAnalysis.get(TrackAnalysis.track == track)
            self.assertEqual(row.style, "tekk")
            self.assertEqual(row.style_confidence, 1.0)
            self.assertEqual(row.archetype, "hard")

            # Clearing the tag lets the measurement speak again.
            self.client.post(
                "/api/genre/label", json={"track": track.deezer_id, "tag": None}
            )
            ana.analyze_track(track, force=True)
            row = TrackAnalysis.get(TrackAnalysis.track == track)
            self.assertNotEqual(row.style, "tekk")
        finally:
            ana.ffmpeg_available = orig_ff
            ana._measure_tempo = orig_meas
            ana._spectral = orig_spec

    def test_labelling_rejects_what_it_cannot_resolve(self):
        self._login()
        tag = self._tag("krach")
        track = self._track("1003")
        self.assertEqual(
            self.client.post(
                "/api/genre/label", json={"track": "999999999", "tag": tag["id"]}
            ).status_code,
            404,
        )
        self.assertEqual(
            self.client.post(
                "/api/genre/label", json={"track": track.deezer_id, "tag": 99999}
            ).status_code,
            404,
        )
        # A path-shaped id must not resolve to anything either.
        self.assertEqual(
            self.client.post(
                "/api/genre/label", json={"track": "../../etc/passwd", "tag": tag["id"]}
            ).status_code,
            404,
        )

    # -- vectors -----------------------------------------------------------

    def test_a_v1_vector_still_reads_back(self):
        """A mean-only sidecar from before the aggregation changed is readable.

        The archive is the user's; changing how NEW vectors are built must not
        turn an old one into an unreadable file. It is simply not what a current
        head expects, which `vector_is_current` is what says.
        """
        from neezer.deezer import embedding as emb

        track = self._track("1030")
        os.makedirs(os.path.dirname(track.path), exist_ok=True)
        legacy = [((i % 13) - 6) / 6 for i in range(emb.LEGACY_EMBED_DIM)]
        with open(emb.sidecar_path(track), "wb") as fp:
            fp.write(emb._pack_f16(legacy))
        back = emb.load_embedding(track)
        self.assertEqual(len(back), emb.LEGACY_EMBED_DIM)
        self.assertFalse(emb.vector_is_current(back))
        self.assertEqual(emb.embedding_version(track), 1)

        # A v2 one reads back and is not current any more (the extractor
        # re-does it when it can); a v3 one is the current width, and says so.
        self.assertTrue(emb.save_embedding(track, [0.1] * 2560))
        self.assertEqual(emb.embedding_version(track), 2)
        self.assertEqual(len(emb.load_embedding(track)), 2560)
        self.assertFalse(emb.vector_is_current(emb.load_embedding(track)))
        self.assertTrue(emb.save_embedding(track, [0.1] * emb.EMBED_DIM))
        self.assertEqual(emb.embedding_version(track), 3)
        self.assertTrue(emb.vector_is_current(emb.load_embedding(track)))
        # Nothing else is a vector at all.
        with open(emb.sidecar_path(track), "wb") as fp:
            fp.write(b"\x00" * 64)
        self.assertIsNone(emb.load_embedding(track))
        self.assertEqual(emb.embedding_version(track), 0)

    def test_the_front_end_costs_the_same_for_a_minute_and_for_an_hour(self):
        """Only the patches that get embedded are transformed.

        The old front-end built the whole file's spectrogram and then kept a
        sixtieth of it, so both the cost AND the peak memory scaled with the
        length of the track — and numpy's rfft returns complex128 whatever it is
        fed, which put an hour-long DJ set near a gigabyte of temporaries for
        sixty patches of output. A library has hour-long sets in it and this
        runs alongside a music server.
        """
        from neezer.deezer import embedding as emb

        one_minute = emb.patch_offsets(emb.SAMPLE_RATE * 60)
        one_hour = emb.patch_offsets(emb.SAMPLE_RATE * 3600)
        self.assertEqual(len(one_hour), emb.MAX_PATCHES)
        self.assertLessEqual(len(one_minute), emb.MAX_PATCHES)
        # Every patch is a real, complete window inside the file...
        for n, offsets in ((60, one_minute), (3600, one_hour)):
            total = emb.SAMPLE_RATE * n
            self.assertTrue(all(0 <= o and o + emb.PATCH_SAMPLES <= total for o in offsets))
            self.assertEqual(offsets, sorted(set(offsets)))
        # ...and they are spread over the whole track, not taken from the front:
        # an intro is the least representative part of a piece, which is the
        # entire reason this is measured over the whole file.
        self.assertGreater(one_hour[-1], emb.SAMPLE_RATE * 3000)
        # A file too short to hold one patch has nothing to say.
        self.assertEqual(emb.patch_offsets(emb.PATCH_SAMPLES - 1), [])

    def test_a_model_that_would_not_load_is_tried_again_later(self):
        """A failure here used to be permanent for the life of the process: one
        load that did not come off and every track from then on reported "the
        model could not be loaded", with nothing wrong any more. A run that has
        already measured ten thousand tracks must not end on a bad second."""
        from neezer.deezer import embedding as emb

        emb.reset_session()
        try:
            self.assertIsNone(emb._load_session())  # no model file here
            first = emb.session_error()
            self.assertTrue(first)
            calls = []
            original = emb.model_path
            emb.model_path = lambda: calls.append(1) or None
            try:
                # Inside the cooldown it answers from memory: a backfill asking
                # per track must not stat the disk a hundred thousand times.
                emb._load_session()
                self.assertEqual(calls, [])
                # Past it, it looks again — which is how uploading the model
                # fixes a running server.
                emb._session_retry_at = 0.0
                emb._load_session()
                self.assertEqual(len(calls), 1)
            finally:
                emb.model_path = original
        finally:
            emb.reset_session()

    def test_a_v1_vector_is_not_offered_as_training_data(self):
        """A head is trained on ONE flat matrix. Mixing a 1280-wide row into a
        2560-wide set would misalign every column after the first half and
        silently train on noise — so the stale row is counted, not padded."""
        from neezer.deezer import embedding as emb

        self._login()
        fresh = self._track("1031")
        legacy = self._track("1032")
        older = self._track("1033")
        self._store_embedding(fresh, [0.2] * emb.EMBED_DIM)
        self._store_embedding(older, [0.2] * 2560)
        os.makedirs(os.path.dirname(legacy.path), exist_ok=True)
        with open(emb.sidecar_path(legacy), "wb") as fp:
            fp.write(emb._pack_f16([0.2] * emb.LEGACY_EMBED_DIM))
        body = self.client.post(
            "/api/genre/embeddings",
            json={"ids": [fresh.deezer_id, legacy.deezer_id, older.deezer_id]},
        ).json
        # v3 and v2 are served at their own widths (a v3 row's prefix IS its v2
        # vector, so the studio can train on either); v1 is counted.
        self.assertEqual(list(body["embeddings"]), [fresh.deezer_id, older.deezer_id])
        self.assertEqual(len(base64.b64decode(body["embeddings"][fresh.deezer_id])), 3840 * 2)
        self.assertEqual(len(base64.b64decode(body["embeddings"][older.deezer_id])), 2560 * 2)
        self.assertEqual(body["stale"], 1)
        self.assertEqual(body["dim"], emb.EMBED_DIM)

    def test_the_aggregation_keeps_the_spread_it_was_given(self):
        """mean + std, and NOT mean alone: two tracks with the same average
        patch but a different spread must not come out identical."""
        numpy = _numpy()
        if numpy is None:
            self.skipTest("numpy is not installed (it comes with the extractor)")
        from neezer.deezer import embedding as emb

        dim = emb.MODEL_DIM
        steady = emb._aggregate(
            numpy.stack([numpy.ones(dim), numpy.ones(dim), numpy.ones(dim)])
        )
        wild = emb._aggregate(
            numpy.stack([
                numpy.ones(dim),
                numpy.r_[numpy.ones(dim // 2), -numpy.ones(dim - dim // 2)],
                numpy.r_[numpy.ones(dim // 2), -numpy.ones(dim - dim // 2)],
            ])
        )
        self.assertEqual(len(steady), emb.EMBED_DIM)
        # The second block IS the standard deviation: zero for a track that
        # never moves, and clearly not zero for one that does.
        self.assertLess(float(numpy.linalg.norm(steady[dim : 2 * dim])), 1e-6)
        self.assertGreater(float(numpy.linalg.norm(wild[dim : 2 * dim])), 0.1)
        self.assertLess(float(numpy.dot(steady, wild)), 0.99)

    def test_the_aggregation_is_a_unit_vector(self):
        """Everything downstream is a dot product, so the v2 part has to be on
        the unit sphere whichever way the patches went — and the loud block
        weighs exactly what the mean block does, so neither outvotes the other."""
        numpy = _numpy()
        if numpy is None:
            self.skipTest("numpy is not installed (it comes with the extractor)")
        from neezer.deezer import embedding as emb

        rng = numpy.random.default_rng(7)
        d = emb.MODEL_DIM
        for n in (1, 2, 60):
            v = emb._aggregate(
                rng.standard_normal((n, d)).astype(numpy.float32),
                list(rng.standard_normal(n) * 6 - 12),
            )
            self.assertAlmostEqual(float(numpy.linalg.norm(v[: 2 * d])), 1.0, places=5)
            self.assertAlmostEqual(
                float(numpy.linalg.norm(v[2 * d :])), float(numpy.linalg.norm(v[:d])), places=5
            )

    def test_v3_begins_with_v2_and_adds_the_loud_half(self):
        """Two loud patches on one axis, two quiet ones on another. Worked by
        hand: mean (e0+e1)/2 and std (e0+e1)/2 after the v2 normalisation, and
        the loud block e0 at the mean block's norm, 1/sqrt(2)."""
        numpy = _numpy()
        if numpy is None:
            self.skipTest("numpy is not installed (it comes with the extractor)")
        from neezer.deezer import embedding as emb

        d = emb.MODEL_DIM
        e0, e1 = numpy.zeros(d), numpy.zeros(d)
        e0[0], e1[1] = 1.0, 1.0
        v = emb._aggregate(numpy.stack([e0, e1, e0, e1]), [-6.0, -20.0, -7.0, -21.0])
        self.assertEqual(len(v), 3840)
        for i, want in ((0, 0.5), (1, 0.5), (d, 0.5), (d + 1, 0.5), (2 * d, 0.70711), (2 * d + 1, 0.0)):
            self.assertAlmostEqual(float(v[i]), want, places=5, msg=i)
        self.assertAlmostEqual(float(numpy.abs(v).sum()), 2 + 0.70711, places=4)
        # Without levels the loud block is the whole mean again.
        flat = emb._aggregate(numpy.stack([e0, e1, e0, e1]))
        self.assertAlmostEqual(float(flat[2 * d]), 0.5, places=5)
        self.assertAlmostEqual(float(flat[2 * d + 1]), 0.5, places=5)
        with self.assertRaises(ValueError):
            emb._aggregate(numpy.stack([e0, e1]), [-6.0])
        # The loud half is rank-based: at or above the median, ties together.
        self.assertEqual(emb.loud_half([-6, -20, -7, -21]), [0, 2])
        self.assertEqual(emb.loud_half([-9, -9, -9]), [0, 1, 2])
        self.assertEqual(emb.loud_half([-3]), [0])

    def test_the_loud_half_is_the_drops(self):
        """An arranged track, made the way one is: an intro of kick and hats, a
        drop (kick, a sidechained sub bass, a detuned saw lead), a breakdown of
        pad alone, the second drop, a kick-only outro — the whole mix through
        one limiter, so every section peaks at the same ceiling and only its
        DENSITY sets its level. Run through the extractor's own front-end (the
        model replaced by one that answers each patch with its own index), the
        loud block must be exactly the patches that sit in the drops.

        Measured: the drops' patches read -6.4..-6.0 dB RMS, the intro
        -9.8..-9.0, the breakdown -17.7, the outro -9.9..-9.4 — three decibels
        between a drop and a kick-only intro under the same limiter, which is
        why the half is chosen by RANK and not by a threshold in dB."""
        numpy = _numpy()
        if numpy is None:
            self.skipTest("numpy is not installed (it comes with the extractor)")
        from neezer.deezer import embedding as emb

        sr = emb.SAMPLE_RATE
        beat = 60.0 / 128
        sections = [("intro", 45.0), ("drop", 45.0), ("breakdown", 30.0), ("drop", 45.0), ("outro", 15.0)]
        total = int(sum(s for _n, s in sections) * sr)
        t = numpy.arange(total) / sr
        rng = numpy.random.default_rng(3)
        mix = numpy.zeros(total)
        kt = numpy.arange(int(0.35 * sr)) / sr
        # A kick: a sine swept 160 -> 48 Hz, driven.
        freq = 48 + 112 * numpy.exp(-kt / 0.03)
        kick = numpy.tanh(3 * numpy.sin(2 * numpy.pi * numpy.cumsum(freq) / sr)) * numpy.exp(-kt / 0.12)
        ht = numpy.arange(int(0.05 * sr)) / sr
        hat = numpy.diff(rng.standard_normal(len(ht) + 1)) * numpy.exp(-ht / 0.012) * 0.25

        def place(sample, at):
            i = int(at * sr)
            n = min(len(sample), total - i)
            if n > 0:
                mix[i : i + n] += sample[:n]

        spans = []
        start = 0.0
        for name, secs in sections:
            end = start + secs
            spans.append((name, start, end))
            b = start
            while b < end - 1e-6:
                if name != "breakdown":
                    place(kick, b)
                if name in ("intro", "drop"):
                    place(hat, b + beat / 2)
                b += beat
            seg = (t >= start) & (t < end)
            if name == "drop":
                # The sub ducks under each kick (the sidechain), the lead is
                # three detuned saws.
                phase = ((t - start) % beat) / beat
                duck = numpy.clip(phase * 4, 0, 1)
                bass = 0.5 * numpy.sin(2 * numpy.pi * 55 * t) * duck
                lead = sum(((t * f) % 1.0) * 2 - 1 for f in (440, 441.7, 438.2)) * 0.12
                mix[seg] += (bass + lead)[seg]
            if name == "breakdown":
                pad = sum(numpy.sin(2 * numpy.pi * f * t) for f in (220, 277.2, 329.6)) * 0.08
                mix[seg] += pad[seg]
            start = end
        # One limiter over the whole master: a ceiling, not a per-section gain.
        mix = numpy.tanh(1.5 * mix) * 0.9
        samples = mix.astype(numpy.float32)

        offsets = emb.patch_offsets(len(samples))

        def section_of(off):
            mid = (off + emb.PATCH_SAMPLES / 2) / sr
            return next(n for n, a, b in spans if a <= mid < b)

        def straddles(off):
            a, b = off / sr, (off + emb.PATCH_SAMPLES) / sr
            return any(a < edge < b for _n, x, y in spans for edge in (x, y))

        seen = {}

        def model(patches):
            seen["n"] = len(patches)
            rows = numpy.zeros((len(patches), emb.MODEL_DIM), dtype=numpy.float32)
            rows[numpy.arange(len(patches)), numpy.arange(len(patches))] = 1.0
            return rows

        saved = emb.available, emb._decode, emb._run
        emb.available = lambda: True
        emb._decode = lambda path, seconds=None, start=None: samples
        emb._run = model
        try:
            with tempfile.NamedTemporaryFile(suffix=".flac") as fp:
                vec, reason = emb.embed_file_verbose(fp.name)
        finally:
            emb.available, emb._decode, emb._run = saved
        self.assertIsNone(reason)
        self.assertEqual(seen["n"], len(offsets))
        loud = {i for i in range(len(offsets)) if vec[2 * emb.MODEL_DIM + i] > 1e-6}
        drops = {i for i, o in enumerate(offsets) if section_of(o) == "drop" and not straddles(o)}
        others = {i for i, o in enumerate(offsets) if section_of(o) != "drop" and not straddles(o)}
        self.assertTrue(drops and others)
        self.assertEqual(drops - loud, set(), "every patch inside a drop is in the loud half")
        self.assertEqual(loud & others, set(), "no intro, breakdown or outro patch is")

    def test_a_vector_reads_back_without_the_extractor(self):
        """The optional dependency EXTRACTS; it must not be needed to READ.

        An archive copied from a server that had onnxruntime is still a perfectly
        good training set on one that does not.
        """
        from neezer.deezer import embedding as emb

        track = self._track("1004")
        vec = [((i % 19) - 9) / 9 for i in range(emb.EMBED_DIM)]
        self._store_embedding(track, vec)
        back = emb.load_embedding(track)
        self.assertIsNotNone(back)
        self.assertEqual(len(back), emb.EMBED_DIM)
        for got, want in zip(back, vec):
            self.assertAlmostEqual(got, want, places=2)

    def test_a_truncated_sidecar_is_no_vector_at_all(self):
        from neezer.deezer import embedding as emb

        track = self._track("1005")
        self._store_embedding(track, [0.5] * emb.EMBED_DIM)
        with open(emb.sidecar_path(track), "wb") as fp:
            fp.write(b"\x00\x3c" * 12)
        self.assertIsNone(emb.load_embedding(track))

    def test_embeddings_endpoint_never_extracts(self):
        """It hands over what is already measured, and nothing else. A call that
        could start forty ffmpeg passes would answer tomorrow."""
        from neezer.deezer import embedding as emb

        self._login()
        have = self._track("1006")
        missing = self._track("1007")
        self._store_embedding(have, [0.25] * emb.EMBED_DIM)
        r = self.client.post(
            "/api/genre/embeddings",
            json={"ids": [have.deezer_id, missing.deezer_id, "nonsense"]},
        )
        self.assertEqual(r.status_code, 200)
        self.assertEqual(list(r.json["embeddings"]), [have.deezer_id])
        self.assertIsNone(emb.load_embedding(missing))

    def test_embeddings_batch_is_capped(self):
        from neezer.webui.genre import EMBED_BATCH_MAX

        self._login()
        r = self.client.post(
            "/api/genre/embeddings", json={"ids": [str(i) for i in range(500)]}
        )
        self.assertEqual(r.status_code, 200)
        self.assertLessEqual(len(r.json["embeddings"]), EMBED_BATCH_MAX)
        self.assertEqual(
            self.client.post(
                "/api/genre/embeddings", json={"ids": "not-a-list"}
            ).status_code,
            400,
        )

    def test_a_malformed_id_never_reaches_the_database(self):
        """On Postgres a bad UUID in a WHERE is a DataError that poisons the
        whole transaction, not a query that returns nothing. SQLite is forgiving
        enough to hide that, so the guard is pinned here rather than trusted."""
        from neezer.webui.genre import _resolve

        self._login()
        for bad in ("", "not-a-uuid", "../../etc/passwd", "'; DROP TABLE track;--",
                    "9" * 400, None, {"a": 1}):
            self.assertIsNone(_resolve(bad), bad)
        # A well-formed but unknown UUID is simply absent, not an error.
        self.assertIsNone(_resolve("00000000-0000-0000-0000-000000000000"))
        # ...and a real one still resolves, both ways round.
        track = self._track("1011")
        self.assertEqual(_resolve(track.deezer_id).id, track.id)
        self.assertEqual(_resolve(str(track.id)).id, track.id)

    def test_candidates_are_bounded(self):
        """Whether a track has a vector is a file on disk, so every row looked
        at costs a stat. The scan must stop on its own."""
        from neezer.webui import genre as gweb

        self._login()
        self._track("1012")
        body = self.client.get("/api/genre/candidates").json
        self.assertIn("labelled", body)
        self.assertIn("truncated", body)
        self.assertFalse(body["truncated"])
        self.assertGreater(gweb.CANDIDATE_SCAN_MAX, gweb.CANDIDATE_MAX)

    def test_labelled_is_the_whole_training_set_in_one_statement(self):
        """Every tag, not the 500 newest, and not two statements a row.

        The studio trains on exactly this list. Capped at 500, a studio past
        that trained on a silently truncated set; each row also read its artist
        and album back lazily. The count is the same for 3 tags and for 510.
        """
        from neezer.db import GenreTag, TrackTag
        from .test_deezer import count_statements

        self._login()
        tag = GenreTag.create(name="Frenchcore", archetype="hard")

        def labelled():
            with count_statements() as counts:
                body = self.client.get("/api/genre/labelled").json
            return body["labelled"], counts["SELECT"]

        for i in range(3):
            TrackTag.create(track=self._track(str(7000 + i)), tag=tag)
        rows, few = labelled()
        self.assertEqual(len(rows), 3)
        for i in range(3, 510):
            TrackTag.create(track=self._track(str(7000 + i)), tag=tag)
        rows, many = labelled()
        self.assertEqual(len(rows), 510)
        self.assertEqual(many, few)
        # What the artist folds group by, on every row.
        self.assertTrue(all(r["artist_id"] for r in rows))
        self.assertEqual(rows[0]["tag"]["name"], "Frenchcore")
        self.assertEqual(rows[0]["artist"], "Artist")

    def test_candidates_stop_once_the_page_is_full(self):
        """In play-count order the answer IS the first `limit` rows.

        Looking at the other thousands cost a sidecar read and a run of the
        head — a few million multiply-adds in plain Python — per row, for rows
        that were then thrown away. That is what made this endpoint take a
        minute on a real library.
        """
        from neezer.deezer import embedding as emb
        from neezer.webui import genre as gweb

        self._login()
        gweb.invalidate_predictions()
        for i in range(8):
            self._store_embedding(self._track(str(2400 + i)), [0.1] * emb.EMBED_DIM)

        reads = []
        original = emb.load_embedding
        emb.load_embedding = lambda t: reads.append(str(t.id)) or original(t)
        try:
            body = self.client.get("/api/genre/candidates?limit=3").json
            self.assertEqual(len(body["candidates"]), 3)
            self.assertEqual(len(reads), 3, "read a vector for a row it did not return")
            # …and the SECOND request pays nothing at all: the opinion of a
            # model about a vector does not change until one of them does.
            reads.clear()
            body = self.client.get("/api/genre/candidates?limit=3").json
            self.assertEqual(len(body["candidates"]), 3)
            self.assertEqual(reads, [])
        finally:
            emb.load_embedding = original
            gweb.invalidate_predictions()

    def test_the_status_never_waits_for_the_model_to_load(self):
        """Loading a 40 MB ONNX graph is seconds. Doing it on the thread serving
        the studio's first request is what made the page take a minute."""
        from neezer.deezer import embedding as emb

        self._login()
        blocking = []
        original = emb.session_error
        emb.session_error = lambda: blocking.append(1) or None
        try:
            body = self.client.get("/api/genre/status").json
        finally:
            emb.session_error = original
        self.assertEqual(blocking, [], "the status blocked on a model load")
        self.assertIn(body["extractor"]["session_state"], ("ok", "error", "checking"))

    def test_candidates_skip_what_is_already_labelled(self):
        from neezer.deezer import embedding as emb

        self._login()
        tag = self._tag("pieep")
        a = self._track("1008")
        b = self._track("1009")
        for t in (a, b):
            self._store_embedding(t, [0.1] * emb.EMBED_DIM)
        ids = {c["deezer_id"] for c in self.client.get("/api/genre/candidates").json["candidates"]}
        self.assertEqual(ids, {a.deezer_id, b.deezer_id})
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tag["id"]})
        ids = {c["deezer_id"] for c in self.client.get("/api/genre/candidates").json["candidates"]}
        self.assertEqual(ids, {b.deezer_id})

    # -- the prototype classifier ------------------------------------------

    def test_prototype_names_the_nearest_labelled_genre(self):
        """With no head at all, a single label per genre is enough to say
        something — which is the whole reason the prototype exists."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        self._login()
        tek = self._tag("techno")
        rap = self._tag("rap")
        a = self._track("2001")
        b = self._track("2002")
        # Two clearly different directions, so "nearest" is not a coin toss.
        self._store_embedding(a, self._vec(emb.EMBED_DIM, 0, 1.0))
        self._store_embedding(b, self._vec(emb.EMBED_DIM, 1, 1.0))
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tek["id"]})
        self.client.post("/api/genre/label", json={"track": b.deezer_id, "tag": rap["id"]})

        self.assertEqual(gen.prototype_predict(self._vec(emb.EMBED_DIM, 0, 1.0))[0], "techno")
        self.assertEqual(gen.prototype_predict(self._vec(emb.EMBED_DIM, 1, 1.0))[0], "rap")

    def test_candidates_carry_the_vocabulary_ranked_for_them(self):
        """The studio orders its genres by THIS list, not by name: the nearest
        prototype first, for every genre that has one."""
        from neezer.deezer import embedding as emb

        self._login()
        names = ("techno", "rap", "jazz")
        for axis, name in enumerate(names):
            tag = self._tag(name)
            t = self._track(str(2101 + axis))
            self._store_embedding(t, self._vec(emb.EMBED_DIM, axis, 1.0))
            self.client.post("/api/genre/label", json={"track": t.deezer_id, "tag": tag["id"]})
        c = self._track("2199")
        # Mostly rap, a little jazz, nothing of techno.
        v = self._vec(emb.EMBED_DIM, 1, 1.0)
        v[2] = 0.35
        self._store_embedding(c, v)
        rows = self.client.get("/api/genre/candidates").json["candidates"]
        row = next(r for r in rows if r["deezer_id"] == c.deezer_id)
        order = [r[0] for r in row["scores"]]
        self.assertEqual(order, ["rap", "jazz", "techno"])
        # [label, score, head, proto]: no head yet, so only the prototype speaks
        # and its shares add up to one.
        self.assertTrue(all(r[2] is None for r in row["scores"]))
        self.assertAlmostEqual(sum(r[3] for r in row["scores"]), 1.0, places=2)

    def test_the_tag_sheet_reads_one_track(self):
        """The sheet opened from a track's menu gets its tag and its ranking in
        one small answer, not the whole labelled set."""
        from neezer.deezer import embedding as emb

        self._login()
        tek = self._tag("techno")
        rap = self._tag("rap")
        a = self._track("2201")
        b = self._track("2202")
        self._store_embedding(a, self._vec(emb.EMBED_DIM, 0, 1.0))
        self._store_embedding(b, self._vec(emb.EMBED_DIM, 1, 1.0))
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tek["id"]})
        self.client.post("/api/genre/label", json={"track": b.deezer_id, "tag": rap["id"]})
        body = self.client.get(f"/api/genre/track/{b.deezer_id}").json
        self.assertEqual(body["tag"]["name"], "rap")
        self.assertEqual(body["scores"][0][0], "rap")
        # By local id too, and hostile ids are a 404, never a 500.
        self.assertEqual(self.client.get(f"/api/genre/track/{a.id}").json["tag"]["name"], "techno")
        for bad in ("nope", "1%27%20OR%201=1", "0" * 40):
            self.assertEqual(self.client.get(f"/api/genre/track/{bad}").status_code, 404)

    def test_the_ranking_blends_the_head_and_the_prototypes(self):
        from neezer.deezer import genre as gen

        guess = ("a", 0.6, {"a": 0.6, "b": 0.4}, 0.2)
        protos = [("b", 0.90), ("a", 0.80), ("c", 0.79)]
        rows = gen.rank_scores(guess, protos)
        by = {r[0]: r for r in rows}
        # The head knows a and b; c only has a prototype, so it trails both.
        self.assertEqual([r[0] for r in rows][-1], "c")
        self.assertIsNone(by["c"][2])
        self.assertEqual(by["a"][2], 0.6)
        # Scores order, they stay in 0..1.
        self.assertTrue(all(0 <= r[1] <= 1 for r in rows))
        self.assertEqual(gen.rank_scores(None, None), [])

    def test_prototype_says_nothing_before_anything_is_labelled(self):
        """None, not a guess: a studio with no labels has no opinion, and an
        empty prototype must not be confused with one that happens to be far."""
        from neezer.deezer import genre as gen

        self._login()
        self.assertIsNone(gen.centroids())
        self.assertIsNone(gen.prototype_predict([0.5] * 1280))

    def test_prototype_ignores_magnitude(self):
        """Two copies of the same direction are the same genre whether they are
        loud or quiet — the embedding's length is not the signal."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        self._login()
        tag = self._tag("hardtekk")
        a = self._track("2011")
        self._store_embedding(a, self._vec(emb.EMBED_DIM, 3, 0.01))
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tag["id"]})

        # Same direction, a hundred times larger: still the same genre.
        label, sim = gen.prototype_predict(self._vec(emb.EMBED_DIM, 3, 1.0))
        self.assertEqual(label, "hardtekk")
        self.assertAlmostEqual(sim, 1.0, places=3)

    def test_a_v1_vector_is_never_compared_to_a_v2_centroid(self):
        """The regression that 500'd the studio: prototype_predict walked the
        centroid and indexed the query vector with its length. A v1 sidecar is a
        legitimate return from load_embedding, so the two widths really do meet.
        The answer is "no opinion", not a crash and not a silent mis-index."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        self._login()
        tag = self._tag("techno")
        a = self._track("2051")
        self._store_embedding(a, self._vec(emb.EMBED_DIM, 0, 1.0))
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tag["id"]})
        gen.invalidate_centroids()

        # Same genre, but a v1-width query: not comparable, so None.
        self.assertIsNone(gen.prototype_predict(self._vec(emb.LEGACY_EMBED_DIM, 0, 1.0)))
        # The matching width still answers.
        label, sim = gen.prototype_predict(self._vec(emb.EMBED_DIM, 0, 1.0))
        self.assertEqual(label, "techno")
        self.assertAlmostEqual(sim, 1.0, places=3)

    def test_a_v1_candidate_does_not_break_the_candidates_endpoint(self):
        """The end-to-end version of the crash: a library whose sidecars have not
        all been re-extracted yet still has v1-width vectors, and those meet a
        v2 centroid table. This request used to answer 500."""
        from neezer.deezer import embedding as emb

        self._login()
        tag = self._tag("techno")
        labelled_v2 = self._track("2061")
        v1_candidate = self._track("2062")
        self._store_embedding(labelled_v2, self._vec(emb.EMBED_DIM, 0, 1.0))
        self._store_embedding(v1_candidate, self._vec(emb.LEGACY_EMBED_DIM, 1, 1.0))
        self.client.post(
            "/api/genre/label",
            json={"track": labelled_v2.deezer_id, "tag": tag["id"]},
        )

        for url in (
            "/api/genre/candidates?limit=40",
            "/api/genre/candidates?limit=40&sort=active",
        ):
            r = self.client.get(url)
            self.assertEqual(r.status_code, 200, (url, r.data[:400]))
            self.assertTrue(r.json["candidates"], url)
            # The v1 candidate has no same-width prototype to be scored against,
            # so it carries none — but it is still offered for tagging.
            legacy = [c for c in r.json["candidates"] if c["deezer_id"] == v1_candidate.deezer_id]
            self.assertEqual(len(legacy), 1, url)
            self.assertNotIn("prototype", legacy[0])

    def test_a_half_re_extracted_library_keeps_one_prototype_table(self):
        """Re-extracting a library to v3 takes hours. Meanwhile a genre's
        examples are some v2, some v3, and so are the candidates — and they all
        share the v2 part, so the prototypes must keep speaking, whichever width
        each side happens to be."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        self._login()
        a, b = self._track("2071"), self._track("2072")
        self._store_embedding(a, self._vec(2560, 0, 1.0))  # still v2
        self._store_embedding(b, self._vec(emb.EMBED_DIM, 1, 1.0))  # already v3
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": self._tag("techno")["id"]})
        self.client.post("/api/genre/label", json={"track": b.deezer_id, "tag": self._tag("rap")["id"]})
        gen.invalidate_centroids()
        self.assertEqual(gen.prototype_predict(self._vec(emb.EMBED_DIM, 0, 1.0))[0], "techno")
        self.assertEqual(gen.prototype_predict(self._vec(2560, 1, 1.0))[0], "rap")
        # The loud block is not part of the comparison: a v3 query whose prefix
        # says techno is techno whatever its loud half says.
        q = self._vec(emb.EMBED_DIM, 0, 1.0)
        q[2560 + 1] = 5.0
        self.assertEqual(gen.prototype_predict(q)[0], "techno")

    def test_a_second_label_on_a_genre_moves_its_prototype(self):
        """The cache keys on the labelled SET. Adding a second track under a
        genre that already exists changes no name, so a name-only key would
        serve a stale centroid — the bug this pins."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        self._login()
        tag = self._tag("techno")
        a = self._track("2031")
        b = self._track("2032")
        self._store_embedding(a, self._vec(emb.EMBED_DIM, 0, 1.0))
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tag["id"]})
        gen.invalidate_centroids()
        first = gen.centroids()["techno"]["centroid"]
        self.assertEqual(first[0], 1.0)

        # A second techno on another axis must pull the prototype towards it.
        self._store_embedding(b, self._vec(emb.EMBED_DIM, 1, 1.0))
        self.client.post("/api/genre/label", json={"track": b.deezer_id, "tag": tag["id"]})
        gen.invalidate_centroids()
        second = gen.centroids()["techno"]["centroid"]
        self.assertEqual(gen.centroids()["techno"]["n"], 2)
        self.assertLess(second[0], first[0])
        self.assertGreater(second[1], 0.0)

    def test_prototype_is_offered_but_never_relabels_a_track(self):
        """The prototype has no confidence to gate on, so the analysis must not
        use it. With no head to speak, the track keeps its measured style."""
        from neezer.deezer import analysis as an
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen
        from neezer.db import TrackAnalysis
        import json as _json

        self._login()
        tag = self._tag("frenchcore")
        a = self._track("2021")
        b = self._track("2022")
        self._store_embedding(a, self._vec(emb.EMBED_DIM, 0, 1.0))
        self._store_embedding(b, self._vec(emb.EMBED_DIM, 0, 1.0))
        self.client.post("/api/genre/label", json={"track": a.deezer_id, "tag": tag["id"]})

        # b is unlabelled and is the nearest thing to the frenchcore prototype.
        self.assertEqual(
            gen.prototype_predict(self._vec(emb.EMBED_DIM, 0, 1.0))[0], "frenchcore"
        )
        # ...and yet, with no head loaded, the served payload must not call it
        # frenchcore: only a tag or a gated head may name a genre.
        row = TrackAnalysis(track=b, version=an.ANALYSIS_VERSION)
        row.style = "unknown"
        row.style_confidence = 0.0
        row.data = _json.dumps({"source": "heuristic", "style": "unknown"})
        row.save()
        payload = an.payload_for(row, None)
        self.assertNotEqual(payload.get("style"), "frenchcore")

    # -- ordering the queue -------------------------------------------------

    def test_uncertainty_ordering_prefers_the_undecided_tracks(self):
        """The active-learning claim, pinned: a track the head cannot decide
        comes before one it is sure of, even when the sure one is played more."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        self._login()
        # A head that likes axis 0 for "techno" and axis 1 for "rap".
        self._head(("techno", "rap"), emb.EMBED_DIM)
        # Certain: straight down axis 0, a big lead for techno.
        sure = self._track("3001")
        # Torn: equal on both axes, so the top two probabilities are ~equal and
        # the margin is ~0. This is the example worth labelling.
        torn = self._track("3002")
        self._store_embedding(sure, self._vec(emb.EMBED_DIM, 0, 1.0))
        torn_vec = self._vec(emb.EMBED_DIM, 0, 1.0)
        torn_vec[1] = 1.0
        self._store_embedding(torn, torn_vec)
        # The SURE track is the most played, so the play-count order would put it
        # first. Only the uncertainty order can rank the torn one ahead.
        sure.play_count = 50
        sure.save()
        torn.play_count = 1
        torn.save()
        gen.invalidate()

        body = self.client.get("/api/genre/candidates?sort=active").json
        self.assertEqual(body["sort"], "active")
        rows = {c["deezer_id"]: c for c in body["candidates"]}
        self.assertGreater(rows["3002"]["uncertainty"], rows["3001"]["uncertainty"])
        # Torn comes first despite being twenty-five times less played.
        self.assertEqual(body["candidates"][0]["deezer_id"], "3002")

    def test_uncertainty_is_reported_on_every_candidate(self):
        """The studio's readout reads this field, so it must always be there —
        including when there is no head, where nothing is decided yet."""
        from neezer.deezer import embedding as emb

        self._login()
        for i in range(3):
            t = self._track(str(3200 + i))
            self._store_embedding(t, [0.2] * emb.EMBED_DIM)
        body = self.client.get("/api/genre/candidates?sort=active").json
        for c in body["candidates"]:
            self.assertIn("uncertainty", c)
            self.assertIsInstance(c["uncertainty"], float)

    def test_default_order_is_still_by_plays(self):
        """The new ordering is opt-in: an existing studio's queue must not
        silently reorder under it."""
        from neezer.deezer import embedding as emb

        self._login()
        a = self._track("3011")
        self._store_embedding(a, [0.1] * emb.EMBED_DIM)
        body = self.client.get("/api/genre/candidates").json
        self.assertEqual(body["sort"], "plays")

    def test_active_order_is_drawn_from_a_wider_window(self):
        """An uncertainty ranking over the top of the play-count order would
        only ever re-rank the music that least needs tagging."""
        from neezer.webui import genre as gweb

        self.assertGreater(gweb.CANDIDATE_SCAN_ACTIVE, gweb.CANDIDATE_SCAN_MAX)

    def test_uncertainty_order_keeps_a_random_reserve(self):
        """Uncertainty alone walks the same borderline cluster for ever; the
        reserve is what keeps the studio looking at genres it has not seen."""
        from neezer.deezer import embedding as emb

        self._login()
        for i in range(20):
            t = self._track(str(3100 + i))
            self._store_embedding(t, [0.1] * emb.EMBED_DIM)
        body = self.client.get("/api/genre/candidates?limit=10&sort=active").json
        self.assertEqual(len(body["candidates"]), 10)
        # The reserve is a fifth of the page, so the tail must not be simply the
        # most-uncertain ten: some rows have to come from beyond the cut.
        ids = [c["deezer_id"] for c in body["candidates"]]
        self.assertEqual(len(set(ids)), 10)

    # -- the head ----------------------------------------------------------

    @staticmethod
    def _vec(dim, axis, scale=1.0):
        """A one-hot embedding on `axis`, scaled. Simple enough that "nearest
        prototype" and "which axis the head likes" are not a matter of opinion."""
        out = [0.0] * dim
        out[axis] = scale
        return out

    def _head(self, labels, dim):
        """A head that recognises one axis per label, and is SURE of it."""
        rows = []
        for i in range(len(labels)):
            row = [0.0] * dim
            row[i % dim] = 4.0
            rows.append(row)
        r = self._put_linear(labels, rows, [0.0] * len(labels), dim)
        self.assertEqual(r.status_code, 200, r.data)
        return r.json

    @staticmethod
    def _encode(values):
        """What the browser's encodeHead() produces: flat float16, base64."""
        return base64.b64encode(
            struct.pack(f"<{len(values)}e", *[float(v) for v in values])
        ).decode("ascii")

    def _put_linear(self, labels, rows, biases, dim):
        flat = [v for row in rows for v in row] + list(biases)
        return self.client.put(
            "/api/genre/model",
            json={
                "labels": labels,
                "weights": self._encode(flat),
                "dim": dim,
                "kind": "linear",
                "metrics": {"balanced": 0.9},
            },
        )

    def test_a_linear_head_round_trips_and_classifies(self):
        """The browser trains it, the server must reach the same verdict."""
        from neezer.deezer import genre as gen

        self._login()
        dim = 4
        # Two genres, each recognising one axis.
        r = self._put_linear(
            ["techno", "zaag"], [[4, 0, 0, 0], [0, 4, 0, 0]], [0, 0], dim
        )
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        self.assertEqual(gen.predict([1, 0, 0, 0])[0], "techno")
        self.assertEqual(gen.predict([0, 1, 0, 0])[0], "zaag")
        label, conf, dist, margin = gen.predict([1, 0, 0, 0])
        self.assertGreater(conf, 0.9)
        self.assertAlmostEqual(sum(dist.values()), 1.0, places=3)
        # The margin is what separates "this is that genre" from "this is one of
        # two": on a head that is sure, it is nearly the confidence itself.
        self.assertGreater(margin, 0.8)
        # A tie is the case the margin exists for: the head is 0.5 confident and
        # has decided nothing. A threshold on confidence alone would act on it.
        tie = gen.predict([0.5, 0.5, 0, 0])
        self.assertAlmostEqual(tie[1], 0.5, places=2)
        self.assertAlmostEqual(tie[3], 0.0, places=2)
        # A vector of the wrong width is not a guess, it is a mistake.
        self.assertIsNone(gen.predict([1, 0, 0]))

    def test_a_temperature_from_the_metrics_flattens_the_confidence(self):
        """The studio fits a temperature on held-out folds and ships it in the
        metrics. The server must apply it, because the number it feeds the gate
        is the whole reason the scalar exists — and it must NOT change which
        label wins, which is the safety argument for applying it at all."""
        from neezer.deezer import genre as gen

        self._login()
        dim = 4
        # A head that is very sure of "techno" on the first axis.
        labels, weights, biases = ["techno", "zaag"], [[4, 0, 0, 0], [0, 4, 0, 0]], [0, 0]
        base = {
            "labels": labels,
            "weights": self._encode([v for r in weights for v in r] + biases),
            "dim": dim,
            "kind": "linear",
        }
        r = self.client.put("/api/genre/model", json={**base, "metrics": {"balanced": 0.9}})
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        hot_label, hot_conf, _dist, _margin = gen.predict([1, 0, 0, 0])

        # The same weights, now carrying a fitted temperature of 4.
        r = self.client.put(
            "/api/genre/model",
            json={**base, "metrics": {"balanced": 0.9, "temperature": 4.0}},
        )
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        cool_label, cool_conf, dist, margin = gen.predict([1, 0, 0, 0])

        # Same verdict, quieter claim — which is the point of the scalar.
        self.assertEqual(cool_label, hot_label)
        self.assertLess(cool_conf, hot_conf)
        self.assertAlmostEqual(sum(dist.values()), 1.0, places=3)
        self.assertLess(margin, 0.5)

    def test_an_absurd_temperature_is_ignored_rather_than_obeyed(self):
        """A hand-written or corrupted metrics blob must not be able to make
        the head report anything it likes. Outside the sane range, T is 1."""
        from neezer.deezer import genre as gen

        self._login()
        dim = 2
        base = {
            "labels": ["a", "b"],
            "weights": self._encode([2, 0, 0, 2, 0, 0]),
            "dim": dim,
            "kind": "linear",
        }
        r = self.client.put("/api/genre/model", json={**base, "metrics": {"temperature": 1e9}})
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        # Unflattened, an argmax of 2-vs-0 is essentially certain.
        _label, conf, _dist, _margin = gen.predict([1, 0])
        self.assertGreater(conf, 0.8)

    def test_an_mlp_head_round_trips_and_its_relu_fires(self):
        """An MLP is the same wire format with two more blocks; the relu has to
        be real, or the hidden layer is just another linear map."""
        from neezer.deezer import genre as gen

        self._login()
        dim, hidden = 2, 2
        # Hidden unit 0 fires on +x, unit 1 on -x. Only a relu can tell those
        # apart with a single output weight each.
        w1 = [[3, 0], [-3, 0]]
        b1 = [0, 0]
        w2 = [[2, 0], [0, 2]]
        b2 = [0, 0]
        flat = (
            [v for row in w1 for v in row] + b1 + [v for row in w2 for v in row] + b2
        )
        r = self.client.put(
            "/api/genre/model",
            json={
                "labels": ["up", "down"],
                "weights": self._encode(flat),
                "dim": dim,
                "kind": "mlp",
                "hidden": hidden,
            },
        )
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        self.assertEqual(gen.predict([1, 0])[0], "up")
        self.assertEqual(gen.predict([-1, 0])[0], "down")

    def test_a_two_layer_mlp_round_trips(self):
        """Two hidden layers are the same wire format with one more block."""
        from neezer.deezer import genre as gen

        self._login()
        dim, hidden = 2, 2
        w1 = [[2, 0], [0, 2]]
        b1 = [0, 0]
        w2 = [[2, 0], [0, 2]]
        b2 = [0, 0]
        w3 = [[2, 0], [0, 2]]
        b3 = [0, 0]
        flat = (
            [v for row in w1 for v in row] + b1
            + [v for row in w2 for v in row] + b2
            + [v for row in w3 for v in row] + b3
        )
        r = self.client.put(
            "/api/genre/model",
            json={
                "labels": ["up", "down"],
                "weights": self._encode(flat),
                "dim": dim,
                "kind": "mlp2",
                "hidden": hidden,
            },
        )
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        self.assertEqual(gen.predict([1, 0])[0], "up")
        self.assertEqual(gen.predict([0, 1])[0], "down")
        # One block short is refused, not stored as something that cannot read.
        short = flat[:-1]
        r = self.client.put(
            "/api/genre/model",
            json={
                "labels": ["up", "down"],
                "weights": self._encode(short),
                "dim": dim,
                "kind": "mlp2",
                "hidden": hidden,
            },
        )
        self.assertEqual(r.status_code, 400)

    def test_a_head_that_does_not_fit_is_refused_and_not_stored(self):
        """Weights, labels and dim must agree. A head stored but unreadable
        would silently do nothing for ever."""
        from neezer.db import GenreModel

        self._login()
        # One value short of 2x4 + 2.
        r = self.client.put(
            "/api/genre/model",
            json={
                "labels": ["a", "b"],
                "weights": self._encode([1] * 9),
                "dim": 4,
                "kind": "linear",
            },
        )
        self.assertEqual(r.status_code, 400)
        self.assertEqual(GenreModel.select().count(), 0)

    def test_the_head_endpoint_validates_its_input(self):
        self._login()
        bad = [
            {"labels": ["only-one"], "weights": self._encode([1]), "dim": 1},
            {"labels": ["a", "b"], "weights": "", "dim": 4},
            {"labels": ["a", "b"], "weights": self._encode([1] * 10), "dim": 0},
            {"labels": ["a", "b"], "weights": self._encode([1] * 10), "dim": 99999},
            {
                "labels": ["a", "b"],
                "weights": self._encode([1] * 10),
                "dim": 4,
                "kind": "transformer",
            },
            {
                "labels": ["a", "b"],
                "weights": self._encode([1] * 10),
                "dim": 4,
                "kind": "mlp",
                "hidden": 0,
            },
        ]
        for payload in bad:
            r = self.client.put("/api/genre/model", json=payload)
            self.assertEqual(r.status_code, 400, payload)

    def test_an_oversized_head_is_refused_before_it_is_parsed(self):
        from neezer.webui.genre import MODEL_MAX_BYTES

        self._login()
        r = self.client.put(
            "/api/genre/model",
            json={
                "labels": ["a", "b"],
                "weights": "A" * (MODEL_MAX_BYTES + 4),
                "dim": 4,
            },
        )
        self.assertEqual(r.status_code, 413)

    def test_a_new_head_retires_the_old_one(self):
        from neezer.db import GenreModel
        from neezer.deezer import genre as gen

        self._login()
        self._put_linear(["a", "b"], [[1, 0], [0, 1]], [0, 0], 2)
        self._put_linear(["c", "d"], [[1, 0], [0, 1]], [0, 0], 2)
        self.assertEqual(GenreModel.select().where(GenreModel.active == True).count(), 1)  # noqa: E712
        gen.invalidate()
        self.assertEqual(gen.active_head()["labels"], ["c", "d"])

        self.assertEqual(self.client.delete("/api/genre/model").status_code, 200)
        gen.invalidate()
        self.assertIsNone(gen.active_head())
        self.assertFalse(self.client.get("/api/genre/model").json["ready"])

    def test_a_refused_head_leaves_the_working_one_active(self):
        """The old head was switched off BEFORE the new one was checked, so a
        refused upload left the server with no model at all."""
        from neezer.deezer import genre as gen

        self._login()
        self._put_linear(["a", "b"], [[1, 0], [0, 1]], [0, 0], 2)
        r = self.client.put(
            "/api/genre/model",
            json={"labels": ["c", "d"], "weights": self._encode([1] * 5), "dim": 2, "kind": "linear"},
        )
        self.assertEqual(r.status_code, 400)
        gen.invalidate()
        self.assertEqual(gen.active_head()["labels"], ["a", "b"])

    # -- re-applying a head to the library, from what is stored ---------------

    MEASURES = {
        "centroid": 2400.0, "rolloff": 6100.0, "spread": 2900.0, "flatness": 0.05,
        "entropy": 0.41, "fluxPeak": 3.2, "lufs": -7.5, "lra": 4.0, "pulse": 0.62,
    }

    def _measured(self, sid, vec=None, style="electronic", source="heuristic"):
        """An archived track with a stored verdict (and optionally a vector), as
        a finished analysis leaves it."""
        import json as _json

        from neezer.db import TrackAnalysis
        from neezer.deezer import analysis as ana

        t = self._track(sid)
        if vec is not None:
            self._store_embedding(t, vec)
        TrackAnalysis.create(
            track=t, version=ana.ANALYSIS_VERSION, bpm=150.0, bpm_confidence=0.95,
            bpm_source="deezer", style=style, style_confidence=0.3, archetype="groove",
            data=_json.dumps({**self.MEASURES, "archetypes": {}, "styleSource": source}),
        )
        return t

    def _row(self, track):
        import json as _json

        from neezer.db import TrackAnalysis

        row = TrackAnalysis.get(TrackAnalysis.track == track)
        return row, _json.loads(row.data)

    def test_a_stored_head_reaches_the_whole_library_without_measuring(self):
        """A head's verdict was frozen at measure time: a model trained today
        reached only what was archived after it. Storing one now re-decides
        every stored verdict from the stored measures and vectors — and never
        decodes a file to do it."""
        from neezer.deezer import analysis as ana
        from neezer.deezer import embedding as emb
        from neezer.webui import genre as wg

        self._login()
        dim = emb.EMBED_DIM
        a = self._measured("8101", self._vec(dim, 0))
        b = self._measured("8102", self._vec(dim, 1))
        plain = self._measured("8103")  # no vector: stays with the rules
        gen_before = self.client.post("/api/analyses", json={"ids": []}).json["gen"]

        def no_ffmpeg(*_a, **_k):
            raise AssertionError("re-applying a head must not measure anything")

        spectral, ana._spectral = ana._spectral, no_ffmpeg
        try:
            self._head(["Frenchcore", "Techno"], dim)
            self.assertEqual(len(self.relabels), 1, "storing a head must start the re-application")
            wg._run_relabel(self.app)
        finally:
            ana._spectral = spectral

        row, data = self._row(a)
        self.assertEqual((row.style, data["styleSource"]), ("Frenchcore", "model"))
        row, data = self._row(b)
        self.assertEqual((row.style, data["styleSource"]), ("Techno", "model"))
        heuristic = ana.classify({**ana._stored_features(row, self.MEASURES)})[0]
        row, data = self._row(plain)
        self.assertEqual((row.style, data["styleSource"]), (heuristic, "heuristic"))
        job = self.client.get("/api/genre/relabel").json
        self.assertEqual((job["scanned"], job["changed"], job["model"]), (3, 3, 2))
        self.assertFalse(job["running"])
        # Every device drops the verdicts it kept: the generation moved.
        ana._gen_cache.update(at=0.0)
        self.assertEqual(
            self.client.post("/api/analyses", json={"ids": []}).json["gen"], gen_before + 1
        )

        # Disabling the head gives every verdict back to the rules.
        self.assertEqual(self.client.delete("/api/genre/model").status_code, 200)
        self.assertEqual(len(self.relabels), 2)
        wg._run_relabel(self.app)
        for t in (a, b):
            row, data = self._row(t)
            self.assertEqual((row.style, data["styleSource"]), (heuristic, "heuristic"))

    def test_a_head_unsure_between_siblings_speaks_for_their_family(self):
        """Rawstyle 0.45, Rawphase 0.40: 85% sure it is raw, unsure only which
        raw. The label gate (margin 0.05 < 0.12) sent that to the heuristic, the
        weakest source there is; the family it is sure of is served instead."""
        import math

        from neezer.deezer import analysis as ana
        from neezer.deezer import genre as gen

        self._login()
        labels = ["Rawstyle", "Rawphase", "Techno"]
        logits = [math.log(0.45), math.log(0.40), math.log(0.15)]
        flat = logits + [0.0, 0.0, 0.0]  # a 1-wide head: W is the logits, b zero

        def put(metrics):
            r = self.client.put(
                "/api/genre/model",
                json={"labels": labels, "weights": self._encode(flat), "dim": 1,
                      "kind": "linear", "metrics": metrics},
            )
            self.assertEqual(r.status_code, 200, r.data)
            gen.invalidate()

        put({})
        self.assertIsNone(gen.decide([1.0], ana.MODEL_MIN_CONFIDENCE, ana.MODEL_MIN_MARGIN))
        put({"families": {"Rawstyle": "rawstyle", "Rawphase": "rawstyle", "Techno": "techno"}})
        verdict = gen.decide([1.0], ana.MODEL_MIN_CONFIDENCE, ana.MODEL_MIN_MARGIN)
        self.assertEqual((verdict["style"], verdict["level"]), ("rawstyle", "family"))
        self.assertAlmostEqual(verdict["conf"], 0.85, places=2)
        # A family the server does not know votes for nothing.
        put({"families": {"Rawstyle": "made-up", "Rawphase": "made-up"}})
        self.assertIsNone(gen.decide([1.0], ana.MODEL_MIN_CONFIDENCE, ana.MODEL_MIN_MARGIN))

    # -- a whole album / playlist / artist at once ---------------------------------

    def _bulk_head(self, labels, logits_on_axis, families=None):
        """A full-width head whose logits, on the one-hot vector e_k, are
        ``logits_on_axis[k]`` (a list per label)."""
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        dim = emb.EMBED_DIM
        rows = [[0.0] * dim for _ in labels]
        for k, per_label in enumerate(logits_on_axis):
            for j, v in enumerate(per_label):
                rows[j][k] = v
        r = self.client.put(
            "/api/genre/model",
            json={"labels": labels, "weights": self._encode([v for r in rows for v in r] + [0.0] * len(labels)),
                  "dim": dim, "kind": "linear", "metrics": {"families": families or {}}},
        )
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()

    def test_bulk_tagging_is_the_admin_s_and_checks_what_it_is_given(self):
        self._login("bob", "B0bbb")
        self.assertEqual(self.client.post("/api/genre/bulk/preview", json={"tracks": [], "tag": 1}).status_code, 403)
        self.assertEqual(self.client.post("/api/genre/bulk", json={"tracks": [], "tag": 1}).status_code, 403)
        self._login()
        tag = self._tag("Frenchcore", "hard")
        self.assertEqual(self.client.post("/api/genre/bulk/preview", json={"tracks": ["1"], "tag": 999}).status_code, 404)
        self.assertEqual(self.client.post("/api/genre/bulk/preview", json={"tracks": "1", "tag": tag["id"]}).status_code, 400)
        # Applying is always to what was reviewed: an explicit list.
        self.assertEqual(self.client.post("/api/genre/bulk", json={"artist": "1", "tag": tag["id"]}).status_code, 400)

    def test_a_bulk_preview_leaves_the_disagreements_out(self):
        """An album of five: one already wears the tag, one wears another, the
        model is sure one is something else, two agree — and two ids are not
        tracks of this library at all."""
        from neezer.deezer import embedding as emb

        from .test_deezer import count_statements

        self._login()
        french = self._tag("Frenchcore", "hard")
        techno = self._tag("Techno", "groove")
        self._bulk_head(["Frenchcore", "Techno"], [[6.0, -6.0], [-6.0, 6.0]])
        same, other, heard, ok1, ok2 = (self._track(str(8500 + i)) for i in range(5))
        for t in (same, other, ok1, ok2):
            self._store_embedding(t, self._vec(emb.EMBED_DIM, 0))
        self._store_embedding(heard, self._vec(emb.EMBED_DIM, 1))
        self.client.post("/api/genre/label", json={"track": same.deezer_id, "tag": french["id"]})
        self.client.post("/api/genre/label", json={"track": other.deezer_id, "tag": techno["id"]})
        ids = [t.deezer_id for t in (same, other, heard, ok1, ok2)] + ["777777777", "not-an-id"]
        with count_statements() as stmts:
            body = self.client.post("/api/genre/bulk/preview", json={"tracks": ids, "tag": french["id"]}).json
        rows = {r["deezer_id"]: r for r in body["tracks"]}
        self.assertEqual([r["deezer_id"] for r in body["tracks"]], ids[:5], "in the order given")
        self.assertTrue(rows[same.deezer_id].get("same"))
        self.assertIsNone(rows[same.deezer_id]["disagree"])
        self.assertEqual((rows[other.deezer_id]["disagree"], rows[other.deezer_id]["current"]), ("tag", "Techno"))
        self.assertEqual(rows[heard.deezer_id]["disagree"], "model")
        self.assertEqual(rows[heard.deezer_id]["model"]["label"], "Techno")
        for t in (ok1, ok2):
            self.assertIsNone(rows[t.deezer_id]["disagree"])
        self.assertEqual(
            {k: body["counts"][k] for k in ("tracks", "missing", "same", "other_tag", "model")},
            {"tracks": 5, "missing": 2, "same": 1, "other_tag": 1, "model": 1},
        )
        # Not a statement per track: the tracks, their tags and the head, joined.
        self.assertLessEqual(sum(stmts.values()), 8, stmts)
        # A head that never learnt the tag has an opinion, not a disagreement.
        hardtekk = self._tag("Hardtekk", "hard")
        body = self.client.post("/api/genre/bulk/preview", json={"tracks": [heard.deezer_id], "tag": hardtekk["id"]}).json
        self.assertIsNone(body["tracks"][0]["disagree"])
        self.assertEqual(body["tracks"][0]["model"]["label"], "Techno")
        self.assertFalse(body["model"]["knows"])

    def test_a_head_sure_only_of_the_family_agrees_with_a_sibling(self):
        """Rawstyle 0.45 / Rawphase 0.40: the head serves the FAMILY. Tagging the
        record Rawphase is not a disagreement with that; tagging it Techno is."""
        import math

        from neezer.deezer import embedding as emb

        self._login()
        self._bulk_head(
            ["Rawphase", "Rawstyle", "Techno"],
            [[math.log(0.40), math.log(0.45), math.log(0.15)]],
            families={"Rawstyle": "rawstyle", "Rawphase": "rawstyle", "Techno": "techno"},
        )
        t = self._track("8510")
        self._store_embedding(t, self._vec(emb.EMBED_DIM, 0))
        for name, want in (("Rawphase", None), ("Techno", "model")):
            tag = self._tag(name, "hard")
            row = self.client.post("/api/genre/bulk/preview", json={"tracks": [t.deezer_id], "tag": tag["id"]}).json["tracks"][0]
            self.assertEqual(row["model"]["level"], "family")
            self.assertEqual(row["disagree"], want, name)

    def test_a_bulk_tag_applies_to_what_was_kept_and_re_decides_it(self):
        from neezer.db import TrackTag
        from neezer.deezer import analysis as ana
        from neezer.webui import genre as wg

        self._login()
        french = self._tag("Frenchcore", "hard")
        techno = self._tag("Techno", "groove")
        a, b, kept_out = self._measured("8520"), self._measured("8521"), self._measured("8522")
        self.client.post("/api/genre/label", json={"track": b.deezer_id, "tag": techno["id"]})
        self.client.post("/api/genre/label", json={"track": kept_out.deezer_id, "tag": techno["id"]})
        gen_before = self.client.post("/api/analyses", json={"ids": []}).json["gen"]
        r = self.client.post("/api/genre/bulk", json={"tracks": [a.deezer_id, str(b.id), "404404404"], "tag": french["id"]})
        self.assertEqual((r.status_code, r.json["applied"], r.json["missing"]), (200, 2, 1))
        tags = sorted((str(tt.track_id), tt.tag_id) for tt in TrackTag.select())
        self.assertEqual(
            tags,
            sorted([(str(a.id), french["id"]), (str(b.id), french["id"]), (str(kept_out.id), techno["id"])]),
            "one tag per track (b's Techno is replaced, not joined); the one left out keeps its own",
        )
        # The verdicts move on the worker, and the devices are told.
        self.assertEqual(len(self.relabels), 1)
        wg._run_redecide(*self.relabels[0])
        for t in (a, b):
            row, data = self._row(t)
            self.assertEqual((row.style, data["styleSource"]), ("Frenchcore", "tag"))
        ana._gen_cache.update(at=0.0)
        self.assertEqual(self.client.post("/api/analyses", json={"ids": []}).json["gen"], gen_before + 1)

    def test_an_artist_scope_is_every_library_track_of_that_artist(self):
        from neezer.deezer import library

        self._login()
        tag = self._tag("Frenchcore", "hard")
        root = library.get_root_folder(self.archive)
        mine = [library.upsert_track(raw_track(str(8530 + i), art=("77", "Dr. Peacock")), root) for i in range(3)]
        library.upsert_track(raw_track("8539", art=("78", "Someone Else")), root)
        body = self.client.post("/api/genre/bulk/preview", json={"artist": "77", "tag": tag["id"]}).json
        self.assertEqual(sorted(r["deezer_id"] for r in body["tracks"]), sorted(t.deezer_id for t in mine))
        body = self.client.post("/api/genre/bulk/preview", json={"artist": "../x", "tag": tag["id"]}).json
        self.assertEqual(body["tracks"], [])

    # -- well-known recordings per genre ---------------------------------------------

    @staticmethod
    def _hit(i, title, artist, contributors=(), title_short=None):
        """A result as api.deezer.com/search returns one."""
        return {
            "id": i, "title": title, "title_short": title_short or title, "duration": 200,
            "artist": {"id": 1000 + i, "name": artist},
            "contributors": [{"id": 2000 + k, "name": n, "role": "Main"} for k, n in enumerate(contributors)],
            "album": {"id": 3000 + i, "title": "Album", "cover_medium": "https://img/c.jpg"},
        }

    def test_a_reference_is_that_artist_and_that_title_or_nothing(self):
        """A search for "Jolene" answers with covers and karaoke first more often
        than not. Only the recording itself may be offered — and when Deezer
        does not carry it, nothing is, rather than the nearest thing."""
        from neezer.deezer import references as refs

        h = self._hit
        jolene = [
            h(1, "Jolene (Karaoke Version)", "Karaoke Stars"),
            h(2, "Jolene", "Jolene Tribute Band"),
            h(3, "Jolene (Live)", "Dolly Parton"),
            h(4, "Jolene", "Dolly Parton"),
        ]
        self.assertEqual(refs.match("Dolly Parton", "Jolene", jolene)["id"], 4, "the studio take")
        self.assertEqual(refs.match("Dolly Parton", "Jolene", jolene[:3])["id"], 3, "a live take beats no take")
        self.assertIsNone(refs.match("Dolly Parton", "Jolene", jolene[:2]), "never a cover")
        # A duo credited to one name, accents folded, the second name a contributor.
        ipanema = [h(5, "The Girl From Ipanema", "Stan Getz", ("Stan Getz", "Joao Gilberto"))]
        self.assertEqual(refs.match("Stan Getz & João Gilberto", "The Girl from Ipanema", ipanema)["id"], 5)
        self.assertEqual(refs.first_artist("Stan Getz & João Gilberto"), "Stan Getz")
        # A title fragment starts a word: a classical title's edition-long tail is
        # allowed, a word that merely contains it is not.
        satie = [h(6, "Gymnopédies: No. 1, Lent et douloureux", "Erik Satie")]
        self.assertEqual(refs.match("Erik Satie", "Gymnopédie", satie)["id"], 6)
        self.assertIsNone(refs.match("Hans Zimmer", "Time", [h(7, "Sometimes", "Hans Zimmer")]))
        # "Snoop Dogg" is who "Snoop Doggy Dogg" became.
        self.assertIsNotNone(refs.match("Snoop Dogg", "Gin and Juice", [h(8, "Gin and Juice", "Snoop Doggy Dogg")]))
        self.assertIsNone(refs.match("Snoop Dogg", "Gin and Juice", [h(9, "Gin and Juice", "The Gourds")]))

    def test_every_reference_list_names_a_genre_of_the_studio(self):
        """A list filed under a name the vocabulary does not have would never be
        shown — so the keys are held to it, and each list to being a list."""
        from neezer.deezer import analysis as ana
        from neezer.deezer import references as refs

        labels = {name for name, _arch in ana.known_genres()}
        for genre, pairs in refs.REFERENCES.items():
            self.assertIn(genre, labels, genre)
            self.assertTrue(pairs, genre)
            self.assertEqual(len(set(pairs)), len(pairs), genre)
            for artist, title in pairs:
                self.assertTrue(refs.fold(artist) and refs.fold(title), (genre, artist, title))
        for genre, names in refs.SCENE_ARTISTS.items():
            self.assertIn(genre, labels, genre)
            self.assertTrue(names, genre)
        # The scenes nobody has written a canon for have no track list: an
        # invented one would be worse than none. (Their artists may be offered.)
        # Frenchcore is the exception: its sub-genre list is hand-written from
        # published essentials (subgenre_tracks.py), not from a canon.
        # Deutscher Krach has a list now: the scene's own label's releases (subgenre_tracks.py).
        for genre in ("Pieep", "Hardtekk", "Zaag", "Uptempo"):
            self.assertNotIn(genre, refs.REFERENCES, genre)

    def _with_catalogue(self, tracks=None, artists=None, fail=False):
        """A provider whose public API answers from these search results."""
        from neezer.deezer.provider import DeezerProvider

        class Api(MockApi):
            calls = []

            def advanced_search(self, artist="", track="", limit=25, **kw):
                self.calls.append((artist, track))
                if fail:
                    raise ConnectionError("unreachable")
                return {"data": [t for t in (tracks or []) if t["artist"]["name"] == artist]}

            def search_artist(self, query, limit=25, **kw):
                if fail:
                    raise ConnectionError("unreachable")
                return {"data": list(artists or [])}

        dz = MockDz()
        dz.api = Api()
        provider = DeezerProvider("arl", self.archive, "FLAC")
        provider._dz = dz
        self.app.deezer = provider
        self.app.deezer_prefetch = MockPrefetch()
        self.app.config["DEEZER"]["archive_dir"] = self.archive
        from neezer.webui import genre as wg

        wg._ref_cache.clear()
        return dz.api

    def test_the_studio_shows_a_genre_s_references_as_deezer_has_them(self):
        from neezer.deezer import references as refs

        self._login("bob", "B0bbb")
        self.assertEqual(self.client.get("/api/genre/references").status_code, 403)
        self._login()
        body = self.client.get("/api/genre/references").json
        self.assertIn("Techno", body["genres"])
        self.assertIn("Frenchcore", body["genres"], "listed for its scene's artists")
        self.assertFalse(self.client.get("/api/genre/references?genre=Pieep").json["listed"])

        h = self._hit
        api = self._with_catalogue(
            tracks=[h(11, "The Bells", "Jeff Mills"), h(12, "Energy Flash (Live)", "Joey Beltram")],
            artists=[{"id": 55, "name": "Sefano"}, {"id": 56, "name": "Sefa", "picture_medium": "p"}],
        )
        body = self.client.get("/api/genre/references?genre=Techno").json
        self.assertFalse(body["offline"])
        got = {r["title"]: r["match"] for r in body["tracks"]}
        self.assertEqual(got["The Bells"]["deezer_id"], "11")
        self.assertEqual(got["Energy Flash"]["deezer_id"], "12")
        self.assertIsNone(got["Born Slippy"], "not carried: not replaced")
        self.assertEqual(len(api.calls), len(refs.REFERENCES["Techno"]))
        # A day's cache: asking again searches nothing.
        self.client.get("/api/genre/references?genre=Techno")
        self.assertEqual(len(api.calls), len(refs.REFERENCES["Techno"]))
        # A scene's artists: that name, not the nearest one.
        body = self.client.get("/api/genre/references?genre=Frenchcore").json
        # Its hand-written sub-genre list is searched too, and none of it is in the stub catalogue.
        self.assertEqual(len(body["tracks"]), len(refs.REFERENCES["Frenchcore"]))
        self.assertTrue(all(r["match"] is None for r in body["tracks"]))
        self.assertEqual({a["name"]: (a["match"] or {}).get("deezer_id") for a in body["artists"]},
                         {"Dr. Peacock": None, "Sefa": "56"})

    def test_an_unreachable_deezer_leaves_the_list_unchecked_and_uncached(self):
        api = self._with_catalogue(fail=True)
        self._login()
        body = self.client.get("/api/genre/references?genre=Techno").json
        self.assertTrue(body["offline"])
        self.assertTrue(all(r["match"] is None for r in body["tracks"]))
        n = len(api.calls)
        self.client.get("/api/genre/references?genre=Techno")
        self.assertGreater(len(api.calls), n, "a failed lookup is asked again, not remembered")

    def test_importing_a_reference_brings_it_in_tagged(self):
        from neezer.db import TrackTag

        self._with_catalogue()
        self._login()
        tag = self._tag("Techno", "groove")
        for bad in ("", "12a", "../1"):
            self.assertEqual(
                self.client.post("/api/genre/references/import", json={"deezer_id": bad, "tag": tag["id"]}).status_code, 400
            )
        self.assertEqual(
            self.client.post("/api/genre/references/import", json={"deezer_id": "4242", "tag": 999}).status_code, 404
        )
        r = self.client.post("/api/genre/references/import", json={"deezer_id": "4242", "tag": tag["id"]})
        self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual((r.json["track"]["deezer_id"], r.json["tag"]["name"], r.json["queued"]), ("4242", "Techno", True))
        self.assertEqual(self.app.deezer_prefetch.ids, ["4242"], "queued for the archive, where it gets its vector")
        self.assertEqual([tt.tag.name for tt in TrackTag.select()], ["Techno"])
        # Already in the library: no Deezer needed at all.
        self.app.deezer = None
        again = self.client.post("/api/genre/references/import", json={"deezer_id": "4242", "tag": tag["id"]})
        self.assertEqual(again.status_code, 200)

    def test_a_default_sound_is_tagged_once_and_never_overwrites_a_tag(self):
        """The defaults are ADDED to the tags: a recording Deezer carries gets its
        sub-genre, a track already wearing a tag keeps it (one tag per track), and
        a recording Deezer does not carry (artist AND title) is not invented."""
        from neezer.db import GenreTag, TrackTag
        from neezer.webui import genre as wg

        api = self._with_catalogue(tracks=[self._hit(11, "The Bells", "Jeff Mills")])
        self._login()
        self._tag("Techno", "groove")
        self._tag("Hardtekk", "hard")
        with self.app.app_context():
            provider = self.app.deezer
            techno = GenreTag.get(GenreTag.name == "Techno")
            hardtek = GenreTag.get(GenreTag.name == "Hardtekk")
            got = wg._tag_default_sound(api, provider, "Jeff Mills", "The Bells", techno)
            self.assertEqual(got[0], "tagged")
            self.assertEqual(wg._tag_default_sound(api, provider, "Jeff Mills", "The Bells", hardtek), ("kept", got[1]))
            self.assertEqual(wg._tag_default_sound(api, provider, "Jeff Mills", "Nowhere Man", hardtek), ("not_found", None))
        self.assertEqual([tt.tag.name for tt in TrackTag.select()], ["Techno"])

    def _run_default_sounds(self, lists):
        """One whole run over these lists, on a thread of its own as in
        production (the worker renices the thread it runs on)."""
        import threading
        from unittest import mock

        from neezer.deezer import references as refs
        from neezer.webui import genre as wg

        sounds = [(g, a, t) for g, ps in lists.items() for a, t in ps]
        with mock.patch.object(refs, "default_sounds", return_value=sounds):
            wg._sounds_job.update(running=True, stopped=False, retry_at=0.0)
            t = threading.Thread(target=wg._run_sounds, args=(self.app,))
            t.start()
            t.join(timeout=10)
            self.assertFalse(t.is_alive())
            return wg._sounds_json(), wg._sounds_signature()

    def test_the_default_sounds_cover_every_major_genre_with_twenty(self):
        """The run once read only the sub-genre lists, so the engine's own
        families (Techno, Rock, Hip-hop…) got the two or three curated
        examples. Frenchcore, Uptempo and the other scenes with no canon
        written down stay short on purpose (references.py)."""
        from neezer.deezer import major_tracks, references as refs

        counts = {}
        for genre, _a, _t in refs.default_sounds():
            counts[genre] = counts.get(genre, 0) + 1
        short = {g: counts.get(g, 0) for g in major_tracks.MAJOR_TRACKS if counts.get(g, 0) < 20}
        self.assertEqual(short, {})
        keys = [(refs.fold(a), refs.fold(t)) for _g, a, t in refs.default_sounds()]
        self.assertEqual(len(keys), len(set(keys)), "a recording is a default sound of one genre only")

    def test_a_default_sounds_run_counts_what_it_did_and_remembers_it(self):
        from neezer.db import Meta, TrackTag
        from neezer.webui import genre as wg

        self._with_catalogue(tracks=[self._hit(11, "The Bells", "Jeff Mills")])
        self._login()
        self._tag("Techno", "groove")
        job, sig = self._run_default_sounds({
            "Techno": (("Jeff Mills", "The Bells"), ("Jeff Mills", "Nowhere Man")),
            # A tag the admin deleted: counted as failed, and NOT taken for Deezer being down.
            "Gone": (("A", "B"),) * 6,
        })
        self.assertEqual(
            {k: job[k] for k in ("running", "stopped", "total", "done", "tagged", "kept", "not_found", "failed")},
            {"running": False, "stopped": False, "total": 8, "done": 8, "tagged": 1, "kept": 0, "not_found": 1, "failed": 6},
        )
        self.assertEqual([tt.tag.name for tt in TrackTag.select()], ["Techno"])
        self.assertEqual(Meta.get(Meta.key == wg.SOUNDS_META_KEY).value, sig, "a finished run is not repeated")

    def test_a_default_sounds_run_stops_when_deezer_does_not_answer(self):
        from neezer.db import Meta, TrackTag
        from neezer.webui import genre as wg

        self._with_catalogue(fail=True)
        self._login()
        self._tag("Techno", "groove")
        job, _sig = self._run_default_sounds({"Techno": tuple(("Jeff Mills", "T%d" % i) for i in range(20))})
        self.assertTrue(job["stopped"])
        self.assertEqual((job["done"], job["failed"]), (5, 5), "five failures in a row, then it stops")
        self.assertEqual(TrackTag.select().count(), 0)
        self.assertIsNone(Meta.get_or_none(Meta.key == wg.SOUNDS_META_KEY), "an interrupted run is tried again later")

    def test_removing_a_tag_gives_the_verdict_back(self):
        """A tag removed left the row naming the tag's genre with source "tag" —
        served as somebody's choice, by nobody, for ever."""
        from neezer.deezer import analysis as ana

        self._login()
        tag = self._tag("Hardtekk", "hard")
        t = self._measured("8201")
        self.client.post("/api/genre/label", json={"track": t.deezer_id, "tag": tag["id"]})
        row, data = self._row(t)
        self.assertEqual((row.style, data["styleSource"]), ("Hardtekk", "tag"))
        self.client.post("/api/genre/label", json={"track": t.deezer_id, "tag": None})
        row, data = self._row(t)
        self.assertEqual(data["styleSource"], "heuristic")
        self.assertEqual(row.style, ana.classify(ana._stored_features(row, self.MEASURES))[0])

    # -- how a track is BUILT, next to the embedding -----------------------------

    # The studio's standardisation for the contract tests; the SAME numbers are in
    # webapp/test/construction.test.mjs, which pins the block the browser builds.
    CX_MEAN = [0.3, 150, 0.1, 0.4, 0.2, 0.1, 0.05, 0.3, 0.5, 0.1, 0.6, 0.33, 0.33, 0.33]
    CX_STD = [0.4, 40, 0.2, 0.2, 0.2, 0.1, 0.05, 0.2, 0.3, 0.1, 0.3, 0.2, 0.2, 0.2]

    def _cx_inputs(self, embed, scale=0.3):
        from neezer.deezer import construction as cx

        return {"embed": embed, "extras": list(cx.EXTRAS), "mean": self.CX_MEAN,
                "std": self.CX_STD, "scale": scale}

    def test_assemble_matches_the_studio(self):
        """The head was trained on the block construction.js#extrasBlock builds;
        the server must rebuild it number for number, or every verdict it gives
        is computed on inputs the head never saw — and nothing would fail."""
        from neezer.deezer import construction as cx
        from neezer.deezer import genre as gen

        head = {"dim": 4 + 15, "inputs": self._cx_inputs(4)}
        summary = {"n": 5000, "features": {"kickF0": 180, "piep": 0.9, "tail": 0.3,
                                           "four": 0.95, "roll": 0.2}}
        x = gen.assemble(head, [1, 2, 3, 4], cx.raw_extras(150, summary))
        want = [
            0.01644607074558735, 0.22499999403953552, 1.2000000476837158, -0.15000000596046448,
            0, 0, 0, 0, 0, 0.30000001192092896, 0.3499999940395355, 0, 0, 0, 0,
        ]
        self.assertEqual(x[:4], [1, 2, 3, 4])
        self.assertEqual(len(x), 19)
        for got, w in zip(x[4:], want):
            self.assertAlmostEqual(got, w, places=6)
        bare = gen.assemble(head, [1, 2, 3, 4], cx.raw_extras(150, None))
        want_bare = [0.01644607074558735] + [0] * 13 + [0.30000001192092896]
        for got, w in zip(bare[4:], want_bare):
            self.assertAlmostEqual(got, w, places=6)
        # Clipped at four standard deviations, like the studio.
        loud = gen.assemble(head, [0] * 4, {"piep": 3.0, "kickF0": -1e6})
        self.assertAlmostEqual(loud[6], 1.2)
        self.assertAlmostEqual(loud[5], -1.2)
        # The wrong width is refused; a v3 vector's v2 prefix is read.
        self.assertIsNone(gen.assemble(head, [1, 2, 3], {}))
        self.assertEqual(gen.assemble({"dim": 2560, "inputs": None}, list(range(3840)), None),
                         list(range(2560)))

    def test_a_head_s_inputs_must_add_up(self):
        import json

        from neezer.deezer import genre as gen

        good = self._cx_inputs(4)
        self.assertIsNotNone(gen._inputs(json.dumps({"inputs": good}), 19))
        self.assertIsNone(gen._inputs(json.dumps({}), 19), "no inputs: a plain head")
        for bad, dim in (
            (good, 20),  # one column too many
            ({**good, "extras": good["extras"][:-1]}, 18),  # names and numbers disagree
            ({**good, "extras": ["tempo"] * 14}, 19),  # the same input twice
            ({**good, "extras": ["tempo", "loudness"] + good["extras"][2:]}, 19),
            ({**good, "scale": 0}, 19),
            ({**good, "scale": "inf"}, 19),
            ({**good, "mean": good["mean"][:-1] + ["x"]}, 19),
            ({**good, "embed": 0}, 15),
        ):
            self.assertIsNone(gen._inputs(json.dumps({"inputs": bad}), dim), bad)

    def test_a_head_whose_inputs_do_not_add_up_is_refused(self):
        """Stored, it would be read as a head over a wider embedding nobody has,
        and silently decide nothing for ever."""
        self._login()
        dim = 4 + 15
        rows = [[0.0] * dim, [0.0] * dim]
        r = self.client.put(
            "/api/genre/model",
            json={"labels": ["a", "b"], "weights": self._encode([v for r in rows for v in r] + [0, 0]),
                  "dim": dim, "kind": "linear",
                  "metrics": {"inputs": {**self._cx_inputs(4), "embed": 5}}},
        )
        self.assertEqual(r.status_code, 400)
        self.assertIn("inputs", r.json["error"])
        self.assertIsNone(self.client.get("/api/genre/model").json.get("labels"))

    def test_construction_summaries_are_cleaned(self):
        from neezer.deezer import construction as cx

        for bad in (None, [], {"n": 0, "features": {"piep": 1}}, {"n": "x", "features": {}},
                    {"n": 10, "features": []}, {"n": 10, "features": {"unknown": 1}},
                    {"n": 10, "features": {"piep": "loud"}},
                    {"n": 10, "features": {"piep": float("nan")}}):
            with self.assertRaises(ValueError, msg=repr(bad)):
                cx.clean(bad)
        n, f = cx.clean({"n": 10**9, "features": {"kickF0": 1e9, "piep": -7, "other": 3}})
        self.assertEqual(n, 30000, "one post counts for one play's worth at most")
        self.assertEqual(f, {"kickF0": 2000.0, "piep": -1.0})

    def _cx_post(self, ident, n, features):
        return self.client.post(f"/api/analysis/{ident}/live",
                                json={"n": n, "features": features})

    def test_the_player_s_summary_is_kept_beside_the_audio(self):
        import json as _json

        from neezer.deezer import construction as cx

        self.assertEqual(self._cx_post("1", 3000, {"piep": 1}).status_code, 401)
        self._login("bob", "B0bbb")
        t = self._track("8301")
        self._store_embedding(t, [0.1] * 4)  # any file: the audio is on disk
        for ident in ("999999999", "not-a-track", "..%2F..%2Fetc"):
            self.assertEqual(self._cx_post(ident, 3000, {"piep": 1}).status_code, 404, ident)
        self.assertEqual(self._cx_post(t.deezer_id, 3000, {"nope": 1}).status_code, 400)
        r = self._cx_post(t.deezer_id, 3000, {"piep": 1.0, "four": 0.9})
        self.assertEqual((r.status_code, r.json["n"]), (200, 3000))
        self.assertTrue(cx.sidecar_path(t).startswith(os.path.splitext(t.path)[0]))
        # A mean weighted by frames: a second play of equal length meets it halfway.
        self._cx_post(str(t.id), 3000, {"piep": 0.0})
        self.assertEqual(cx.load(t), {"n": 6000, "features": {"piep": 0.5, "four": 0.9}})
        # Once the stored weight is capped, no single post moves it more than a
        # third of the way, however many frames it claims.
        with open(cx.sidecar_path(t), "w") as fp:
            _json.dump({"v": 1, "n": 60000, "features": {"piep": 0.0}}, fp)
        self._cx_post(t.deezer_id, 10**9, {"piep": 1.0})
        self.assertAlmostEqual(cx.load(t)["features"]["piep"], 0.33333, places=5)
        # A track nobody archived keeps nothing (there is nothing to keep it by).
        u = self._track("8302", archived=False)
        r = self._cx_post(u.deezer_id, 3000, {"piep": 1})
        self.assertEqual((r.status_code, r.json["stored"]), (202, False))
        self.assertIsNone(cx.load(u))

    def test_a_private_upload_takes_no_summary_from_another_user(self):
        from neezer.db import User

        t = self._track("8303")
        t.owner = User.get(User.name == "alice")
        t.save()
        self._login("bob", "B0bbb")
        self.assertEqual(self._cx_post(str(t.id), 3000, {"piep": 1}).status_code, 404)

    def test_a_head_reading_construction_decides_by_it(self):
        """Two tracks with the SAME embedding — the pair the extractor cannot
        tell apart — and a head that reads the piep: one is Pieep, the other
        Techno, and a summary arriving from the player re-decides the row."""
        from neezer.deezer import analysis as ana
        from neezer.deezer import embedding as emb
        from neezer.deezer import genre as gen

        from .test_deezer import count_statements

        self._login()
        embed = emb.EMBED_DIM
        dim = embed + 15
        vec = self._vec(embed, 0)
        piep = self._measured("8401", vec)
        plain = self._measured("8402", vec)
        # Logits: +8·(piep column) for Pieep, −8· for Techno; the embedding votes
        # for neither.
        col = embed + 2
        w = [[0.0] * dim, [0.0] * dim]
        w[0][col], w[1][col] = 8.0, -8.0
        mean, std = list(self.CX_MEAN), list(self.CX_STD)
        mean[2], std[2] = 0.5, 0.25
        r = self.client.put(
            "/api/genre/model",
            json={"labels": ["Pieep", "Techno"], "weights": self._encode(w[0] + w[1] + [0, 0]),
                  "dim": dim, "kind": "linear",
                  "metrics": {"inputs": {**self._cx_inputs(embed), "mean": mean, "std": std}}},
        )
        self.assertEqual(r.status_code, 200, r.data)
        gen.invalidate()
        self.assertTrue(gen.reads_extras())
        self._cx_post(piep.deezer_id, 3000, {"piep": 0.95})
        self._cx_post(plain.deezer_id, 3000, {"piep": 0.0})
        row, data = self._row(piep)
        self.assertEqual((row.style, data["styleSource"]), ("Pieep", "model"))
        row, data = self._row(plain)
        self.assertEqual((row.style, data["styleSource"]), ("Techno", "model"))
        # Without a summary the head reads the flag instead, and keeps quiet here.
        self.assertIsNone(gen.decide(vec, ana.MODEL_MIN_CONFIDENCE, ana.MODEL_MIN_MARGIN, {}))
        # The studio sees what it needs to measure the rest, in one statement.
        blank = self._measured("8403", vec)
        tag = self._tag("Pieep", "hard")
        for t in (piep, blank):
            self.client.post("/api/genre/label", json={"track": t.deezer_id, "tag": tag["id"]})
        with count_statements() as stmts:
            body = self.client.get("/api/genre/construction").json
        self.assertEqual((body["labelled"], body["measured"]), (2, 1))
        self.assertEqual(body["missing"], [{"id": blank.deezer_id, "bpm": 150.0}])
        self.assertLessEqual(sum(stmts.values()), 4, stmts)
        # And the vectors it trains on carry the same extras.
        ex = self.client.post("/api/genre/embeddings", json={"ids": [piep.deezer_id]}).json["extras"]
        self.assertEqual(ex[piep.deezer_id]["bpm"], 150.0)
        self.assertEqual(ex[piep.deezer_id]["live"], {"piep": 0.95})
        # The candidate list reads them too (the tempo JOINED, not asked per row).
        hard, soft = self._measured("8404", vec), self._measured("8405", vec)
        self._cx_post(hard.deezer_id, 3000, {"piep": 0.95})
        self._cx_post(soft.deezer_id, 3000, {"piep": 0.0})
        cands = self.client.get("/api/genre/candidates?limit=10").json["candidates"]
        guess = {c["deezer_id"]: c.get("predicted") for c in cands}
        self.assertEqual(guess[hard.deezer_id], "Pieep")
        self.assertEqual(guess[soft.deezer_id], "Techno")

    def test_predict_is_none_without_a_model(self):
        """No head is not an error — the heuristic classifier keeps its job."""
        from neezer.deezer import genre as gen

        self.assertIsNone(gen.active_head())
        self.assertIsNone(gen.predict([1, 2, 3]))

    def test_archetype_comes_from_the_user_s_own_tag(self):
        from neezer.deezer import genre as gen

        self._login()
        self._tag("brutal death", "rock")
        self.assertEqual(gen.archetype_for("brutal death"), "rock")
        self.assertIsNone(gen.archetype_for("a genre nobody named"))
        self.assertIsNone(gen.archetype_for(None))

    def test_status_reports_what_the_studio_needs(self):
        from neezer.deezer import embedding as emb

        self._login()
        self._tag("techno", "groove")
        track = self._track("1010")
        self._store_embedding(track, [0.3] * emb.EMBED_DIM)
        self.client.post(
            "/api/genre/label",
            json={"track": track.deezer_id, "tag": self._tag("techno")["id"]},
        )
        body = self.client.get("/api/genre/status").json
        self.assertEqual(body["labelled"], 1)
        self.assertEqual(body["counts"]["techno"], 1)
        self.assertEqual([t["name"] for t in body["tags"]], ["techno"])
        self.assertIsNone(body["model"])
        self.assertIn("available", body["extractor"])
        self.assertIn("onnxruntime", body["extractor"])
        self.assertIn("uploadable", body["extractor"])
        # The studio points at the exact export the front-end needs.
        self.assertIn("bsdynamic-1.onnx", body["extractor"]["model_url"])
        # Without onnxruntime it must say so rather than pretending.
        if not body["extractor"]["available"]:
            self.assertTrue(body["extractor"]["reason"])

    def test_the_dynamic_export_is_required(self):
        """The front-end feeds a variable number of patches, so the "-bs64"
        export (fixed batch of 64) must be refused with a sentence that says so
        — that is the exact mistake a "how do I get the model?" leads to."""
        from neezer.deezer import embedding as emb

        # The dynamic export: symbolic batch, 128 frames, 96 mel bands.
        self.assertIsNone(emb._input_problem(["n", 128, 96]))
        self.assertIsNone(emb._input_problem([None, 128, 96]))
        self.assertIsNone(emb._input_problem(["n", "p", 96]))
        # A non-positive leading axis is a dynamic sentinel, not a batch size.
        self.assertIsNone(emb._input_problem([-1, 128, 96]))
        problem = emb._input_problem([64, 128, 96])
        self.assertIn("fixed batch", problem)
        self.assertIn(emb.MODEL_FILENAME, problem)
        self.assertIn("expects", emb._input_problem(["n", 128, 64]))

    # -- the extractor -----------------------------------------------------

    def _upload_extractor(self, name="model.onnx", data=b"pretend-onnx"):
        # The bytes are no model: with the `onnxruntime` extra installed they are
        # rightly refused. What is tested here is the storing, on any machine.
        with mock.patch(
            "neezer.deezer.embedding.validate_model", return_value=(True, None)
        ):
            return self.client.post(
                "/api/genre/extractor",
                data={"files": (io.BytesIO(data), name)},
                content_type="multipart/form-data",
            )

    def test_extractor_writes_are_the_admin_s_alone(self):
        self._login("bob", "B0bbb")
        self.assertEqual(self._upload_extractor().status_code, 403)
        self.assertEqual(
            self.client.delete("/api/genre/extractor").status_code, 403
        )
        self.assertEqual(
            self.client.post("/api/genre/extractor/test").status_code, 403
        )

    def test_extractor_upload_and_delete_round_trip(self):
        from neezer.deezer import embedding as emb

        self._login()
        with self.app.app_context():
            self.assertIsNone(emb.model_path())

        r = self._upload_extractor()
        self.assertEqual(r.status_code, 200, r.data)
        body = r.json["extractor"]
        self.assertIsNotNone(body["model"])
        self.assertEqual(body["model"]["source"], "models")
        with self.app.app_context():
            path = emb.model_path()
            self.assertIsNotNone(path)
            self.assertEqual(os.path.basename(path), emb.MODEL_FILENAME)
            self.assertTrue(os.path.isfile(path))

        # The status endpoint the studio reads agrees.
        status = self.client.get("/api/genre/status").json["extractor"]
        self.assertIsNotNone(status["model"])
        self.assertEqual(status["model"]["filename"], emb.MODEL_FILENAME)

        r = self.client.delete("/api/genre/extractor")
        self.assertEqual(r.status_code, 200, r.data)
        with self.app.app_context():
            self.assertIsNone(emb.model_path())

    def test_the_model_is_found_from_a_thread_with_no_app_context(self):
        """Flask's application context is THREAD-LOCAL, and almost everything
        that loads this model runs off the request thread: the status probe, the
        analysis pool, a resumed backfill. Such a thread asking `current_app`
        gets nothing, so the models directory came back empty and the studio
        reported "the model is present but will not load: no model file" about a
        file whose size it was printing in the same response.
        """
        import threading

        from neezer.deezer import embedding as emb

        self._login()
        self.assertEqual(self._upload_extractor().status_code, 200)
        emb.reset_session()

        # The probe runs on the REQUEST thread, which has the context...
        probe = self.client.get("/api/genre/status").json["extractor"]
        self.assertIsNotNone(probe["model"], "the card lost the file it just stored")
        self.assertNotEqual(
            probe["session_error"],
            "no model file",
            "the status contradicted itself about a file it can see",
        )

        # ...and everything else does not. Whatever this answers, it must not be
        # that the file is missing: it is right there.
        seen = {}

        def off_thread():
            seen["path"] = emb.model_path()
            seen["error"] = emb.session_error()

        t = threading.Thread(target=off_thread)
        t.start()
        t.join(30)
        self.assertIsNotNone(seen["path"], "a background thread could not find the model")
        self.assertTrue(os.path.isfile(seen["path"]))
        if seen["error"]:
            # Without onnxruntime the load fails, and that is a fine answer —
            # "there is no file" is not.
            self.assertNotIn("no model file", seen["error"])
        emb.reset_session()

    def test_extractor_upload_replaces_the_previous_one(self):
        from neezer.deezer import embedding as emb

        self._login()
        self.assertEqual(self._upload_extractor(data=b"first").status_code, 200)
        with self.app.app_context():
            first = emb.model_path()
        self.assertEqual(self._upload_extractor(data=b"second").status_code, 200)
        with self.app.app_context():
            second = emb.model_path()
            models = os.path.dirname(second)
            onnx = [f for f in os.listdir(models) if f.endswith(".onnx")]
        self.assertEqual(first, second)
        self.assertEqual(len(onnx), 1)

    def test_extractor_rejects_a_non_onnx_file(self):
        from neezer.deezer import embedding as emb

        self._login()
        r = self._upload_extractor(name="model.bin")
        self.assertEqual(r.status_code, 400)
        with self.app.app_context():
            self.assertIsNone(emb.model_path())

    def test_configured_model_is_never_deleted(self):
        from neezer.deezer import embedding as emb

        cache = self.app.config["WEBAPP"]["cache_dir"]
        path = os.path.join(cache, "my-own.onnx")
        with open(path, "wb") as fp:
            fp.write(b"x")
        # Replace the section rather than mutating it: DefaultConfig.DEEZER is a
        # class attribute shared by every config instance in the process.
        self.app.config["DEEZER"] = dict(
            self.app.config["DEEZER"], embed_model=path
        )
        self._login()
        with self.app.app_context():
            self.assertEqual(emb.model_path(), path)
            info = emb.model_info()
        self.assertEqual(info["source"], "config")
        self.assertEqual(
            self.client.delete("/api/genre/extractor").status_code, 404
        )
        self.assertTrue(os.path.isfile(path))

    def test_extractor_self_test_needs_the_extractor(self):
        self._login()
        r = self.client.post("/api/genre/extractor/test")
        self.assertEqual(r.status_code, 400)
        self.assertIn("error", r.json)
        # The poll endpoint answers a stable shape even before a run.
        body = self.client.get("/api/genre/extractor/test").json
        self.assertIn("running", body)

    # -- the embedding backfill --------------------------------------------

    def test_embed_endpoints_are_the_admin_s_alone(self):
        self._login("bob", "B0bbb")
        self.assertEqual(self.client.post("/api/genre/embed").status_code, 403)
        self.assertEqual(self.client.get("/api/genre/embed").status_code, 403)

    def test_embed_refuses_without_the_extractor(self):
        from neezer.deezer import embedding as emb

        self._login()
        if emb.why_unavailable():
            r = self.client.post("/api/genre/embed")
            self.assertEqual(r.status_code, 400)
            self.assertIn("error", r.json)
        # The status endpoint always answers a stable shape.
        body = self.client.get("/api/genre/embed").json
        self.assertIn("running", body)
        self.assertIn("total", body)
        self.assertIn("done", body)

    def test_the_embed_backfill_reports_a_reason(self):
        """A run that cannot measure anything must say WHY in one sentence,
        not report thousands of per-track failures."""
        from neezer.deezer import embedding as emb
        from neezer.deezer.analysis import backfill_embeddings

        if emb.why_unavailable():
            stats = backfill_embeddings()
            self.assertEqual(stats["scanned"], 0)
            self.assertTrue(stats["error"])
        # The per-file path carries its own reason too.
        vec, reason = emb.embed_file_verbose("/no/such/file.mp3")
        self.assertIsNone(vec)
        self.assertTrue(reason)
        with self.app.app_context():
            err = emb.session_error()
        self.assertTrue(err is None or isinstance(err, str))

    def test_the_embed_worker_reports_progress_and_finishes(self):
        """The job is a worker, not a request: it must fill the counters as it
        goes and always come back to not-running, even on failure."""
        from neezer.deezer import analysis as ana
        from neezer.webui import genre as wg

        self._login()

        def fake_backfill(force=False, on_stats=None, workers=None):
            stats = {"scanned": 0, "done": 0, "skipped": 0, "failed": 0}
            for _ in range(3):
                stats["scanned"] += 1
                stats["done"] += 1
                if on_stats:
                    on_stats(stats)
            return stats

        original = ana.backfill_embeddings
        ana.backfill_embeddings = fake_backfill
        try:
            with wg._embed_lock:
                wg._embed_job.update(
                    running=True, started=now().isoformat(), total=3,
                    scanned=0, done=0, skipped=0, failed=0, error=None,
                )
            wg._run_embed(self.app, False)
        finally:
            ana.backfill_embeddings = original

        job = self.client.get("/api/genre/embed").json
        self.assertFalse(job["running"])
        self.assertEqual(job["done"], 3)
        self.assertEqual(job["scanned"], 3)
        self.assertIsNotNone(job["finished"])
        self.assertIsNone(job["error"])


if __name__ == "__main__":
    unittest.main()
