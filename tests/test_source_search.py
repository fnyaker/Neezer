# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The search: the library first, and each source's hits by themselves
(``neezer/webui/sourcesearch.py``)."""

import threading
import unittest
from collections import Counter
from unittest import mock

from neezer import access
from neezer.db import Track
from neezer.providers.errors import ProviderHeld
from neezer.providers.youtube import YoutubeAdapter
from neezer.webui import sourcesearch

from . import test_archiver

WAIT = 30.0


class SlowApi:
    """Deezer's public API, answering when it is let."""

    def __init__(self):
        self.gate = threading.Event()
        self.calls = Counter()

    def _ask(self, kind, row):
        self.calls[kind] += 1
        self.gate.wait(WAIT)
        return {"data": [row]}

    def search(self, q, limit):
        return self._ask("track", {"id": 1, "title": "Deezer's", "artist": {"id": 2, "name": "D"}})

    def search_album(self, q, limit):
        return self._ask("album", {"id": 3, "title": "An album"})

    def search_artist(self, q, limit):
        return self._ask("artist", {"id": 2, "name": "D"})

    def search_playlist(self, q, limit):
        return self._ask("playlist", {"id": 4, "title": "A playlist"})

    def search_podcast(self, q, limit):
        return self._ask("podcast", {"id": 5, "title": "A show"})


class SourceSearchCase(test_archiver.ServerCase):
    def setUp(self):
        super().setUp()
        sourcesearch._limiter.clear()
        self.fakep.catalog["s1"] = {"title": "Alone at sea", "artists": [{"name": "Nobody"}], "duration": 61}
        with self.app.app_context():
            access.set_grants("fake", "", "*", ["all"])

    def ask(self, source="fake", q="alone", **more):
        return self.client.get(f"/api/search/source/{source}", query_string={"q": q, **more})

    # -- any source, by its interface -------------------------------------------------

    def test_a_source_answers_with_the_card_every_client_knows(self):
        [hit] = self.ask().get_json()["tracks"]
        self.assertEqual((hit["title"], hit["display_artist"], hit["source"]), ("Alone at sea", "Nobody", "fake"))
        self.assertEqual(self.fakep.calls["search"], 1)
        # The library's search says where to ask, and asks nobody for a client
        # that does it itself.
        body = self.client.get("/api/search", query_string={"q": "alone", "lead": "0"}).get_json()
        self.assertEqual(body["tracks"], [])
        self.assertEqual(self.fakep.calls["search"], 1)
        [me] = [s for s in self.client.get("/api/me").get_json()["user"]["sources"] if s["id"] == "fake"]
        self.assertEqual((me["search"], me["wide"], me["place"]), (True, False, "main"))

    def test_why_it_does_not_answer_is_said_and_nobody_is_asked(self):
        self.assertEqual(self.ask("nobody").status_code, 404)
        self.assertEqual(self.ask("deezer").status_code, 404)  # /api/search carries it
        self.fakep.go_down()
        rv = self.ask()
        self.assertEqual((rv.status_code, rv.headers["X-NS-Error"]), (503, "fake-unreachable"))
        self.fakep.fail = ProviderHeld("a captcha", retry_in=60)
        self.assertEqual(self.ask().status_code, 503)
        self.fakep.come_back()
        asked = self.fakep.calls["search"]
        with self.app.app_context():
            access.set_grants("fake", "", "*", [])
        rv = self.ask()
        self.assertEqual((rv.status_code, rv.headers["X-NS-Error"]), (403, "fake-denied"))
        self.app.providers.set_enabled("fake", False)
        rv = self.ask()
        self.assertEqual((rv.status_code, rv.headers["X-NS-Error"]), (503, "fake-disabled"))
        self.assertEqual(self.ask(q="").get_json(), {"tracks": []})
        self.assertEqual(self.fakep.calls["search"], asked)

    def test_one_person_cannot_make_the_server_ask_without_end(self):
        with mock.patch.object(sourcesearch, "_limiter", sourcesearch.WindowLimiter(2, 60)):
            codes = [self.ask(q=f"q{i}").status_code for i in range(3)]
        self.assertEqual(codes, [200, 200, 429])
        self.assertEqual(self.fakep.calls["search"], 2)

    def test_youtube_answers_the_same_at_both_doors(self):
        self.app.providers.register(YoutubeAdapter())
        first = self.client.get("/api/youtube/search", query_string={"q": "one more time"}).get_json()
        self.assertEqual(self.ask("youtube", "one more time").get_json(), first)
        self.assertEqual(len(first["tracks"]), 2)
        self.assertEqual(len(self.fake.calls), 1)  # kept a day, whichever door

    # -- the source whose page /api/search carries ----------------------------------------

    def with_deezer(self):
        api = SlowApi()
        self.addCleanup(api.gate.set)
        p = mock.patch("neezer.webui._dz_api", lambda: api)
        p.start()
        self.addCleanup(p.stop)
        self.row("lib")
        Track.update(title="alone in the library").execute()
        return api

    def test_a_slow_one_does_not_hold_the_library_and_is_asked_once(self):
        api = self.with_deezer()
        ask = lambda **q: self.client.get("/api/search", query_string={"q": "alone", **q}).get_json()
        first = ask(wait="0")
        self.assertTrue(first["pending"])
        self.assertEqual([t["title"] for t in first["tracks"]], ["alone in the library"])
        self.assertEqual(first["albums"], [])
        api.gate.set()
        whole = ask()
        self.assertNotIn("pending", whole)
        self.assertEqual([t["title"] for t in whole["tracks"]], ["alone in the library", "Deezer's"])
        self.assertEqual([len(whole[k]) for k in ("albums", "artists", "playlists", "podcasts")], [1] * 4)
        self.assertEqual(set(api.calls.values()), {1})  # five questions, once each
        # Quick enough: one answer, whole, as for a client that does not say.
        self.assertEqual(ask(wait="4000"), whole)
        self.assertEqual(set(api.calls.values()), {2})


if __name__ == "__main__":
    unittest.main()
