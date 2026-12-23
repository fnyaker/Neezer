# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A shared link matched against whatever sources the server has: the first one
that can, in the admin's order, and a source reads its own links
(``webui/playlist_import.py``, ``linkimport.parse_source``)."""

from unittest import mock

from neezer import access, linkimport
from neezer.db import Playlist, ProviderGrant, Track
from neezer.deezer import ids
from neezer.providers import base
from neezer.providers.errors import NotFound, ProviderUnavailable
from neezer.providers.fake import FakeProvider
from neezer.webui import pastedlink, playlist_import

from .test_archiver import ServerCase

SPOTIFY = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"
BELLA = {"title": "Bella", "artists": [{"name": "Gims", "ref": "a1"}], "duration": 231,
         "album": {"name": "Un", "ref": "al1"}}


def tid(source, ref):
    return str(ids.entity_uuid(source, "track", ref))


class SourceImportTestCase(ServerCase):
    def setUp(self):
        super().setUp()
        self.fakep.catalog = {"b1": BELLA, "p1": dict(BELLA, title="Papaoutai", duration=232)}
        self.fakep.links = {
            "https://fake.example/l/1": {"provider": "fake", "kind": "playlist", "ref": "l1"},
            "https://fake.example/t/b1": {"provider": "fake", "kind": "track", "ref": "b1"},
        }
        self.fakep.playlists = {"l1": {"title": "La mienne", "tracks": ["b1", "p1"]}}
        self.second = FakeProvider(id="second", name="Second", role=base.FALLBACK, catalog={"z": dict(BELLA, title="Zou")})
        self.app.providers.register(self.second)
        self.app.providers.set_order(["fake", "second"])
        for pid in ("fake", "second"):
            access.set_grants(pid, "", "*", ["all"])
        access.invalidate()
        for limiter in (playlist_import.hourly, pastedlink._limiter):
            limiter.clear()
        playlist_import._jobs.clear()
        self.addCleanup(playlist_import._jobs.clear)

    def read(self, url, lines=()):
        page = {"name": "P", "cover": None, "truncated": False,
                "tracks": [linkimport.entry(title, ["Gims"], None, 231) for title in lines]}
        with mock.patch.object(linkimport, "read_spotify", return_value=page):
            r = self.client.post("/api/import/playlist", json={"url": url})
        self.assertEqual(r.status_code, 200, r.data)
        return self.client.get("/api/import/playlist/" + r.get_json()["id"]).get_json()

    def test_the_first_source_that_can_the_next_only_for_what_it_had_not(self):
        job = self.read(SPOTIFY, ["Bella", "Zou", "Nope"])
        self.assertEqual([i["via"] for i in job["items"]], ["fake", "second", None])
        self.assertEqual(job["counts"], {"fake": 1, "second": 1})
        self.assertEqual(job["items"][0]["track"]["deezer_id"], tid("fake", "b1"))
        # The one that leads: « artist title », then the title alone. A fallback once.
        self.assertEqual((self.fakep.calls["search"], self.second.calls["search"]), (5, 2))
        self.assertEqual(Track.select().count(), 0, "matching writes nothing")

    def test_the_order_is_the_admins(self):
        self.second.catalog["b2"] = BELLA
        self.second.role = base.MAIN
        self.app.providers.set_order(["second", "fake"])
        self.assertEqual(self.read(SPOTIFY, ["Bella"])["items"][0]["via"], "second")
        self.assertEqual(self.fakep.calls["search"], 0)

    def test_a_source_that_is_down_is_left_alone_and_said(self):
        self.fakep.go_down()
        with mock.patch.object(playlist_import, "MATCH_WORKERS", 1):
            job = self.read(SPOTIFY, ["Bella", "Zou", "Encore"])
        self.assertEqual(self.fakep.calls["search"], 1)
        self.assertEqual([i["via"] for i in job["items"]], [None, "second", None])
        self.assertIn("Fake ne répondait pas", job["error"])

    def test_an_isrc_costs_no_search(self):
        line = linkimport.entry("Bella", ["Gims"], None, 231, "FRZ111300001")
        page = {"name": "P", "cover": None, "truncated": False, "tracks": [line]}
        self.fakep.track_by_isrc = lambda isrc: dict(BELLA, ref="b1") if isrc == "FRZ111300001" else None
        with mock.patch.object(linkimport, "read_spotify", return_value=page):
            jid = self.client.post("/api/import/playlist", json={"url": SPOTIFY}).get_json()["id"]
        job = self.client.get("/api/import/playlist/" + jid).get_json()
        self.assertEqual((job["items"][0]["via"], job["items"][0]["sure"]), ("fake", True))
        self.assertEqual(self.fakep.calls["search"], 0)

    def test_somebody_refused_a_source_is_matched_without_it(self):
        ProviderGrant.delete().where(ProviderGrant.provider == "fake").execute()
        access.bump()
        self.assertIsNone(self.read(SPOTIFY, ["Bella"])["items"][0]["track"])
        self.assertEqual(self.fakep.calls["search"], 0)

    def test_a_sources_own_link_is_read_matched_and_kept(self):
        job = self.read("Écoute : https://fake.example/l/1")
        self.assertEqual((job["state"], job["name"], job["source"], job["source_label"]),
                         ("done", "La mienne", "fake", "Fake"))
        self.assertEqual([i["track"]["deezer_id"] for i in job["items"]], [tid("fake", "b1"), tid("fake", "p1")])
        self.assertEqual(self.fakep.calls["search"], 0, "a link's titles are their own answer")
        r = self.client.post(f"/api/import/playlist/{job['id']}/save", json={})
        self.assertEqual(r.status_code, 200, r.data)
        saved = self.client.get("/api/import/playlist/" + job["id"]).get_json()
        self.assertEqual(saved["state"], "saved", saved)
        self.assertEqual([t.title for t in Playlist[saved["playlist_id"]].get_tracks()], ["Bella", "Papaoutai"])

    def test_a_link_it_cannot_read_says_why(self):
        for fail, said in ((ProviderUnavailable("x"), "Fake est injoignable"), (NotFound("l1"), "introuvable sur Fake")):
            self.fakep.fail = {"get_playlist": fail}
            job = self.read("https://fake.example/l/1")
            self.assertEqual(job["state"], "error")
            self.assertIn(said, job["error"])
        r = self.client.post("/api/import/playlist", json={"url": "https://nobody.example/x"})
        self.assertEqual(r.status_code, 400)
        self.assertIn("Spotify, YouTube, Fake, Second ou Apple Music", r.get_json()["error"])

    def test_the_search_box_answers_with_the_title_a_link_names(self):
        found = self.client.get("/api/search", query_string={"q": "https://fake.example/t/b1"}).get_json()
        self.assertEqual([t["deezer_id"] for t in found["tracks"]], [tid("fake", "b1")])
        # The same words sent to the source by itself are no words: nobody is asked.
        r = self.client.get("/api/search/source/fake", query_string={"q": "https://fake.example/t/b1"})
        self.assertEqual(r.get_json()["tracks"], [])
        self.assertEqual(self.fakep.calls["search"], 0)
