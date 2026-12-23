# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The onboarding, « Mes comptes » and the auto-match on a source that is
neither Deezer nor YouTube."""

import os
from types import SimpleNamespace
from unittest import mock

from neezer import access, libraryimport as li
from neezer.db import (
    Artist, ArtistLink, EntityRef, Playlist, ProviderAccount, StarredAlbum, StarredArtist, StarredTrack,
    Track, User, now,
)
from neezer.deezer import automatch as am
from neezer.deezer import ids, onboarding_pool as pool
from neezer.providers import base
from neezer.providers.fake import SECRET, FakeProvider, tiny_wav
from neezer.webui import myaccounts
from neezer.webui import automatch as wam

from .test_archiver import ServerCase

CATALOG = {
    "t1": {"title": "One", "artists": [{"name": "Nova", "ref": "a1"}], "duration": 5,
           "album": {"name": "First", "ref": "al1"}},
    "t2": {"title": "Two", "artists": [{"name": "Nova", "ref": "a1"}], "duration": 5,
           "album": {"name": "First", "ref": "al1"}},
}
ARTISTS = {
    "a1": {"name": "Nova", "cover_url": "https://img.example/a1.jpg", "fans": 1200, "genres": ["Pop"]},
    "a2": {"name": "Orion"},
}


def artist_id(ref, source="fake"):
    return str(ids.entity_uuid(source, "artist", ref))


class _Case(ServerCase):
    def setUp(self):
        super().setUp()
        pool.reset_state()
        self.addCleanup(pool.reset_state)
        self.fakep.catalog = dict(CATALOG)
        self.fakep.artists = dict(ARTISTS)
        self.fakep.related = {"a1": [{"ref": "a2", "name": "Orion"}]}
        access.set_grants("fake", "", "*", ["all"])
        access.invalidate()

    def get(self, path, status=200):
        r = self.client.get("/api" + path)
        self.assertEqual(r.status_code, status, r.data)
        return r.get_json()

    def send(self, method, path, body=None, status=200):
        r = getattr(self.client, method)("/api" + path, json=body or {})
        self.assertEqual(r.status_code, status, r.data)
        return r.get_json()


class OnboardingTestCase(_Case):
    def setUp(self):
        super().setUp()
        User.update(onboarding_step="artists").execute()
        pool.build_now(self.app, "fake")

    def test_the_first_screen_shows_the_artists_of_the_source_that_leads(self):
        self.fakep.calls.clear()
        page = self.get("/onboarding/artists")
        self.assertEqual({i["id"] for i in page["items"]}, {artist_id("a1"), artist_id("a2")})
        self.assertEqual((page["source"], page["degraded"], page["state"]), ("fake", False, "ready"))
        state = self.get("/onboarding")
        self.assertEqual((state["feed"]["source"], state["feed"]["error"], state["fallback"]), ("fake", None, None))
        self.assertEqual(sum(self.fakep.calls.values()), 0, "a page asks nobody")

    def test_a_portrait_goes_through_the_server(self):
        items = {i["name"]: i for i in self.get("/onboarding/artists")["items"]}
        self.assertIsNone(items["Orion"]["picture"])
        url = items["Nova"]["picture"]
        self.assertEqual(url, "/api/onboarding/picture/" + artist_id("a1"))
        path, mimetype = pool.picture(self.app, artist_id("a1"))
        self.assertEqual(mimetype, "image/jpeg")
        pool.picture(self.app, artist_id("a1"), size=60)
        self.assertEqual(self.fakep.calls["fetch_artist_picture"], 1)
        with self.client.get(url) as r:
            self.assertEqual((r.status_code, r.data), (200, b"\xff\xd8fake-picture\xff\xd9"))

    def test_a_search_then_a_like_then_who_is_close(self):
        pool._loaded.clear()
        found = self.get("/onboarding/search?q=nov")
        self.assertEqual([i["name"] for i in found["items"]], ["Nova"])
        self.assertIsNone(found["error"])
        liked = self.send("post", "/onboarding/like", {"id": artist_id("a1")})
        self.assertEqual(liked["related"]["state"], "pending")
        self.assertEqual(StarredArtist.get().starred_id, ids.entity_uuid("fake", "artist", "a1"))
        ref = EntityRef.get(EntityRef.kind == "artist")
        self.assertEqual((ref.provider, ref.ref), ("fake", "a1"))
        pool._run_related(self.app, "a1", "fake")
        close = self.get(f"/onboarding/related/{artist_id('a1')}")
        self.assertEqual([(i["name"], i["id"]) for i in close["items"]], [("Orion", artist_id("a2"))])
        self.assertEqual(ArtistLink.get().provider, "fake")
        self.send("post", "/onboarding/artists/done")

    def test_a_source_that_only_knows_titles_gives_their_artists(self):
        self.fakep.artists = {}
        os.remove(pool._pool_path(self.app, "fake"))
        pool.build_now(self.app, "fake")
        self.assertEqual(self.get("/onboarding")["feed"]["error"], "empty")
        found = self.get("/onboarding/search?q=nova")
        self.assertEqual([(i["name"], i["id"]) for i in found["items"]], [("Nova", artist_id("a1"))])

    def test_down_is_said_and_the_list_held_stays(self):
        self.fakep.go_down()
        pool.build_now(self.app, "fake")
        self.assertEqual(len(self.get("/onboarding/artists")["items"]), 2)
        found = self.get("/onboarding/search?q=zz")
        self.assertEqual((found["items"], found["partial"], found["error"]), ([], True, "unreachable"))

    def test_nobody_is_shown_a_source_they_may_not_search(self):
        access.set_grants("fake", "", "*", [])
        access.invalidate()
        page = self.get("/onboarding/artists")
        self.assertEqual((page["items"], page["source"]), ([], "library"))


class AccountTestCase(_Case):
    def setUp(self):
        super().setUp()
        self.mine = FakeProvider.with_library(
            {
                "artists": [{"ref": "a1", "name": "Nova"}],
                "tracks": [dict(CATALOG["t2"], ref="t2")],
                "albums": [{"ref": "al1", "title": "First"}],
                "playlists": [{"ref": "p1", "title": "Soir"}],
            },
            id="shelf", name="Shelf", role=base.FALLBACK, catalog=CATALOG,
        )
        self.mine.albums = {"al1": {"title": "First", "tracks": ["t1", "t2"]}}
        self.mine.playlists = {"p1": {"title": "Soir", "tracks": ["t2", "t1"]}}
        self.app.providers.register(self.mine)
        myaccounts.DEEZER_LINK.clear()

    def link(self, secret=SECRET, status=200):
        return self.send("post", "/me/accounts/source/shelf", {"secret": secret}, status)

    def test_an_account_is_linked_and_its_library_comes_in(self):
        self.assertEqual([p["id"] for p in self.get("/me/accounts")["linkable"]], ["shelf"])
        account = self.link()["account"]
        self.assertEqual((account["name"], account["label"]), ("Shelf", "Alice"))
        self.assertEqual(self.get("/me/accounts")["linkable"], [])
        row = ProviderAccount.get()
        self.assertNotIn(SECRET, row.secret)
        report = li.run(self.app, row.id, kinds=li.KINDS)
        self.assertIsNone(report["error"], report)
        self.assertEqual(report["added"], {"artists": 1, "tracks": 1, "albums": 1, "playlists": 1})
        track = str(ids.entity_uuid("shelf", "track", "t2"))
        self.assertEqual(str(StarredTrack.get().starred_id), track)
        self.assertEqual(str(StarredArtist.get().starred_id), artist_id("a1", "shelf"))
        self.assertEqual(StarredAlbum.select().count(), 1)
        self.assertEqual([str(t.id) for t in Playlist.get(Playlist.name == "Soir").get_tracks()][0], track)
        # One artist, however they came in: followed, or on a title.
        self.assertEqual(Artist.select().where(Artist.name == "Nova").count(), 1)
        self.assertEqual(li.run(self.app, row.id, kinds=li.KINDS)["added"], dict.fromkeys(li.KINDS, 0))

    def test_a_refused_credential_is_not_kept(self):
        self.assertEqual(self.link("wrong", 400)["code"], "provider_refused")
        self.mine.go_down()
        self.assertEqual(self.link(status=503)["code"], "provider_unreachable")
        self.assertEqual(ProviderAccount.select().count(), 0)
        self.send("post", "/me/accounts/source/fake", {"secret": "x"}, 404)

    def test_a_source_switched_off_is_no_refusal_of_the_account(self):
        self.link()
        self.app.providers.set_enabled("shelf", False)
        self.assertEqual(self.get("/me/accounts")["linkable"], [])
        row = ProviderAccount.get()
        self.assertEqual(li.run(self.app, row.id)["reason"], "network")
        with mock.patch.object(li, "start") as start:
            li.run_due(self.app)
        self.assertEqual(start.call_count, 0)
        self.send("delete", f"/me/accounts/{row.id}")
        self.assertEqual(ProviderAccount.select().count(), 0)


class StandInTestCase(_Case):
    def test_the_file_that_was_heard_becomes_the_archive(self):
        """``decide``'s own listening is in test_audiomatch.py."""
        dead = self.row("dead", provider=None)
        Track.update(unavailable=now(), deezer_id="77").where(Track.id == dead.id).execute()
        self.app.deezer = SimpleNamespace(archive_dir=self.archive)
        self.addCleanup(setattr, self.app, "deezer", None)
        heard = os.path.join(self.archive, "won-x.wav")
        with open(heard, "wb") as fh:
            fh.write(tiny_wav())
        best = am.Candidate("fake", "t1", "One", "Nova", 5, "First", hit=dict(CATALOG["t1"], ref="t1"), path=heard)
        with mock.patch.object(am, "decide", return_value=am.Verdict("match", best=best, score=1.0)) as decide:
            out = wam.process(self.app, dead.id)
        self.assertEqual(out["status"], "match", out)
        self.assertEqual([p.id for p in decide.call_args.kwargs["others"]][0], "fake")
        row = Track.get_by_id(ids.entity_uuid("fake", "track", "t1"))
        self.assertTrue(os.path.isfile(row.path))
        self.assertFalse(os.path.exists(heard))
        self.assertEqual(self.fakep.calls["fetch"], 0)
