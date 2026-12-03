# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic API server.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Close artists from the open services, found again on Deezer
(neezer/openartists.py, run by releases.py's weekly pass).

The services are a fake HTTP session: what it is asked is counted, what it
answers is set per test. Deezer is the FakeProvider, its artist search set per
test too."""

import datetime
import json
import unittest

from neezer import db as dbmod
from neezer import openartists, releases
from neezer.db import ArtistLink, ArtistMatch, ArtistTop, ArtistWatch, Meta
from neezer.enrich.http import Http
from neezer.providers.fake import FakeProvider

from .test_discover import _Library


class _Resp:
    def __init__(self, status, body):
        self.status_code = status
        self._body = body
        self.headers = {}

    def json(self):
        return self._body


class _Session:
    """``answers``: host -> callable(params) -> (status, body)."""

    def __init__(self, answers):
        self.answers = answers
        self.asked = []

    def request(self, method, url, headers=None, timeout=None, params=None, **kw):
        from urllib.parse import urlsplit

        host = urlsplit(url).hostname
        self.asked.append((host, dict(params or {})))
        assert headers and headers["User-Agent"].startswith("Neezer/"), "a named client"
        return _Resp(*self.answers[host](params or {}))


MBID = "91d8e441-73a6-48a6-aed1-2bef4da87799"


def mb_ok(params):
    return 200, {"artists": [
        {"id": "00000000-0000-0000-0000-000000000000", "name": "Fav Tribute", "score": 100},
        {"id": MBID, "name": "Fav", "score": 100},
    ]}


def lb_ok(params):
    assert params["artist_mbids"] == MBID
    return 200, [
        {"artist_mbid": "a", "name": "Near", "score": 300},          # Deezer lists it already
        {"artist_mbid": "b", "name": "Basement Crew", "score": 250},
        {"artist_mbid": "c", "name": "Nobody On Deezer", "score": 200},
        {"artist_mbid": "d", "name": "Déjà Vu Collective", "score": 150},
    ]


class OpenArtistsTestCase(_Library):
    def setUp(self):
        super().setUp()
        self.fake = FakeProvider(id="deezer")
        self.app.providers._providers.clear()
        self.app.providers.register(self.fake)
        self.fake.related = {"100": [{"ref": "200", "name": "Near", "fans": 900_000}]}
        self.fake.tops = {r: [{"ref": f"t{r}", "title": f"hit {r}", "artists": [{"name": r}], "duration": 200}]
                          for r in ("200", "8101", "8102", "8103")}
        self.found = {
            "basementcrew": [{"ref": "8101", "name": "Basement Crew", "fans": 1_200},
                             {"ref": "8102", "name": "basement crew", "fans": 40}],
            "dejavucollective": [{"ref": "8103", "name": "Deja Vu Collective", "fans": 300}],
        }
        self.searched = []

        def search(query, kinds=("track",), limit=20):
            self.searched.append(query)
            return {"tracks": [], "albums": [], "playlists": [],
                    "artists": self.found.get(openartists.name_key(query), [])}

        self.fake.search = search
        self.session = _Session({"musicbrainz.org": mb_ok, "labs.api.listenbrainz.org": lb_ok})
        openartists._client = Http(session=self.session, sleep=lambda s: None)
        self.addCleanup(setattr, openartists, "_client", None)
        openartists._ok()

    def run_job(self, **kw):
        return releases.run_once(self.app, stats={"pause": 0}, **kw)

    def test_listenbrainz_names_found_on_deezer_become_close_artists(self):
        stats = self.run_job()
        rows = {r.other_ref: r for r in ArtistLink.select().where(ArtistLink.source == "listenbrainz")}
        # "Near" was Deezer's own; "Nobody On Deezer" has no exact match; the
        # most followed homonym wins; an accent or a capital is the same name
        self.assertEqual(set(rows), {"8101", "8103"})
        self.assertEqual(rows["8101"].artist_ref, "100")
        self.assertEqual((rows["8101"].fans, rows["8103"].fans), (1_200, 300))
        self.assertLess(rows["8101"].pos, rows["8103"].pos)
        self.assertEqual(stats["similar_listenbrainz"], 2)
        # their most played titles are read like any close artist's
        self.assertEqual({t.artist_ref for t in ArtistTop.select()} >= {"8101", "8103"}, True)
        # the MusicBrainz call names the artist exactly; one call per service
        hosts = [h for h, _p in self.session.asked]
        self.assertEqual(hosts, ["musicbrainz.org", "labs.api.listenbrainz.org"])
        self.assertEqual(self.session.asked[0][1]["query"], 'artist:"Fav"')
        self.assertEqual(sorted(self.searched), ["Basement Crew", "Déjà Vu Collective", "Nobody On Deezer"])
        # the Flow reads them like Deezer's own links
        from neezer import discover

        first, _second = discover._links(discover.profile(self.user, fresh=True))
        self.assertIn("8101", {o for o, *_ in first})

    def test_nothing_is_asked_twice_in_a_week_and_ids_are_kept_a_month(self):
        self.run_job()
        self.session.asked.clear()
        self.searched.clear()
        self.run_job()
        self.assertEqual(self.session.asked, [])  # the artist was read this week
        ArtistWatch.update(linked=dbmod.now() - datetime.timedelta(days=8)).execute()
        self.run_job()
        # a week later: the similar list again, not the id nor the names (30 days)
        self.assertEqual([h for h, _p in self.session.asked], ["labs.api.listenbrainz.org"])
        self.assertEqual(self.searched, [])
        # Deezer's own refresh leaves the open services' rows alone
        self.assertEqual(ArtistLink.select().where(ArtistLink.source == "listenbrainz").count(), 2)
        self.assertEqual(ArtistMatch.select().where(ArtistMatch.kind == "deezer").count(), 3)

    def test_a_service_down_is_no_verdict_and_says_why(self):
        self.session.answers["labs.api.listenbrainz.org"] = lambda p: (503, {})
        stats = self.run_job()
        # Deezer's own neighbourhood is stored as ever
        self.assertEqual(ArtistLink.select().where(ArtistLink.source.is_null(True)).count(), 1)
        self.assertEqual(ArtistLink.select().where(ArtistLink.source.is_null(False)).count(), 0)
        self.assertIn("ListenBrainz", stats["open_quiet"])
        # asked three times (openartists.TRIES), then left for next week
        self.assertEqual([h for h, _p in self.session.asked].count("labs.api.listenbrainz.org"), openartists.TRIES)
        st = self.client.get("/api/releases/settings").json
        self.assertEqual(st["ext_error"], "ListenBrainz ne répond pas ou demande d'attendre")
        self.assertEqual(self.searched, [])  # no name was judged
        # the next week it works and the cause is gone
        self.session.answers["labs.api.listenbrainz.org"] = lb_ok
        ArtistWatch.update(linked=dbmod.now() - datetime.timedelta(days=8)).execute()
        self.run_job()
        self.assertEqual(ArtistLink.select().where(ArtistLink.source == "listenbrainz").count(), 2)
        self.assertIsNone(self.client.get("/api/releases/settings").json["ext_error"])

    def test_a_service_asking_to_wait_once_is_asked_again(self):
        # MusicBrainz answers 503 to an address over its rate (a shared one
        # too): measured from a cloud host, 3 runs in 4 met one. One wait is
        # no reason to skip the week.
        answers = [(503, {}), None]

        def mb_once_busy(params):
            return answers.pop(0) or mb_ok(params)

        self.session.answers["musicbrainz.org"] = mb_once_busy
        self.run_job()
        hosts = [h for h, _p in self.session.asked]
        self.assertEqual(hosts, ["musicbrainz.org", "musicbrainz.org", "labs.api.listenbrainz.org"])
        self.assertEqual(ArtistLink.select().where(ArtistLink.source == "listenbrainz").count(), 2)
        self.assertIsNone(self.client.get("/api/releases/settings").json["ext_error"])

    def test_switched_off_asks_no_open_service(self):
        r = self.client.put("/api/releases/settings", json={"ext": False})
        self.assertFalse(r.json["ext"])
        self.run_job()
        self.assertEqual(self.session.asked, [])
        self.assertEqual(ArtistLink.select().count(), 1)  # Deezer's own link

    def test_lastfm_is_asked_only_with_a_key_and_the_key_never_leaves(self):
        asked = []

        def lastfm(params):
            asked.append(params)
            return 200, {"similarartists": {"artist": [{"name": "Basement Crew", "match": "1"},
                                                       {"name": "Déjà Vu Collective", "match": "0.5"}]}}

        self.session.answers["ws.audioscrobbler.com"] = lastfm
        self.session.answers["labs.api.listenbrainz.org"] = lambda p: (200, [])
        self.run_job()
        self.assertEqual(asked, [])
        key = "0123456789abcdef0123456789abcdef"
        self.assertEqual(self.client.put("/api/releases/settings", json={"lastfm_key": "nope"}).status_code, 400)
        r = self.client.put("/api/releases/settings", json={"lastfm_key": key.upper()})
        self.assertTrue(r.json["lastfm"])
        self.assertNotIn(key, json.dumps(r.json).lower())
        self.assertEqual(Meta.get(Meta.key == openartists.KEY_LASTFM).value, key)
        self.run_job(force=True)
        self.assertEqual(asked[0]["api_key"], key)
        self.assertEqual(asked[0]["artist"], "Fav")
        self.assertEqual(ArtistLink.select().where(ArtistLink.source == "lastfm").count(), 2)
        # a refused key says so
        self.session.answers["ws.audioscrobbler.com"] = lambda p: (403, {"error": 10})
        self.run_job(force=True)
        self.assertEqual(self.client.get("/api/releases/settings").json["ext_error"], "Last.fm refuse la clé API")
        # forgotten
        self.assertFalse(self.client.put("/api/releases/settings", json={"lastfm_key": ""}).json["lastfm"])

    def test_a_guest_cannot_read_or_set_it(self):
        from neezer.managers.user import UserManager

        UserManager.add("bob", "B0bpass", admin=False)
        guest = self.app.test_client()
        guest.post("/api/login", json={"username": "bob", "password": "B0bpass"})
        r = guest.put("/api/releases/settings", json={"lastfm_key": "0" * 32, "ext": False})
        self.assertEqual(r.status_code, 403)
        self.assertIsNone(Meta.get_or_none(Meta.key == openartists.KEY_LASTFM))
        self.assertTrue(openartists.enabled())


class NameKeyTestCase(_Library):
    def test_one_name_whatever_its_spelling(self):
        k = openartists.name_key
        self.assertEqual(k("Beyoncé"), k("BEYONCE"))
        self.assertEqual(k("The Prodigy"), k("prodigy"))
        self.assertEqual(k("Simon & Garfunkel"), k("Simon and Garfunkel"))
        self.assertNotEqual(k("Angerfist"), k("Angerfist Tribute"))
        self.assertEqual(k(None), "")


class UpgradeTestCase(unittest.TestCase):
    """A 20261203 server (SQLite) boots with its links untouched."""

    def test_a_20261203_server_gains_the_open_sources(self):
        import importlib
        import os
        import sqlite3
        import tempfile

        from neezer.db import init_database, release_database

        fd, path = tempfile.mkstemp()
        os.close(fd)
        self.addCleanup(os.remove, path)
        uri = "sqlite:///" + path
        init_database(uri)
        ArtistLink.create(provider="deezer", artist_ref="1", other_ref="2", other_name="B",
                          score=1.0, pos=0, fans=3)
        release_database()
        conn = sqlite3.connect(path)
        conn.execute("ALTER TABLE artist_link DROP COLUMN source")
        conn.execute("DROP TABLE artist_match")
        conn.execute("UPDATE meta SET value = '20261203' WHERE key = 'schema_version'")
        conn.commit()
        conn.close()
        init_database(uri)
        self.addCleanup(release_database)
        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
        row = ArtistLink.get(ArtistLink.other_ref == "2")
        self.assertEqual((row.fans, row.source), (3, None))
        ArtistMatch.create(kind="mbid", name_key="b", value=None)
        release_database()
        importlib.import_module("neezer.schema.migration.sqlite.20261204").apply({"database": path})
        init_database(uri)
        self.assertEqual(ArtistMatch.select().count(), 1)

