# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The catalogue of a source that is not Deezer: YouTube Music's pages (in
``ytmusicapi`` 1.12's shapes), the ids its pages go by, its pictures, and the
favourite of what the library does not hold."""

import unittest
import uuid
from unittest import mock

from neezer import access, catalogues
from neezer.db import Album, Artist, EntityRef, StarredAlbum, StarredArtist
from neezer.deezer import ids, youtube as yt
from neezer.providers import ytcatalog
from neezer.providers.errors import NotFound

from .solo_server import _sleeve
from .test_archiver import ServerCase, YoutubeAdapter
from .test_source_people import CATALOG


class Store(dict):
    has = dict.__contains__
    get_value = dict.__getitem__

    def set(self, key, value):
        self[key] = value


def release(n, year="2026"):
    return {"title": f"R{n}", "browseId": f"MPREb_{n:06}", "year": year, "type": "Single", "thumbnails": []}


class Client:
    """Every release's day is in ``days``; what is asked is counted."""

    def __init__(self, singles=(), days=None, fail=None):
        self.singles, self.days, self.fail, self.asked = list(singles), days or {}, fail, []

    def get_artist(self, ref):
        self.asked.append(ref)
        if self.fail:
            raise self.fail
        return {
            "name": "Nova", "subscribers": "7.24M", "thumbnails": [],
            "songs": {"results": [{"videoId": "aaaaaaaaaaa", "title": "One", "artists": [{"name": "Nova", "id": ref}]}]},
            "singles": {"results": self.singles},
            "related": {"results": [
                {"title": "Orion", "browseId": "UCorion000000", "subscribers": "1,234"},
                {"title": "Une playlist", "browseId": "VLPL123"},
            ]},
        }

    def get_album(self, ref):
        self.asked.append(ref)
        n = ref[-6:]
        return {"title": f"R{int(n)}", "year": "2026", "artists": [{"name": "Nova", "id": "UCnova0000000"}],
                "thumbnails": [], "tracks": [{"videoId": f"song0{n}", "title": "T", "album": f"R{int(n)}",
                                              "thumbnails": None, "duration_seconds": 200}]}

    def get_song(self, vid):
        self.asked.append(vid)
        return {"microformat": {"microformatDataRenderer": {"publishDate": self.days[vid[-6:]] + "T00:00:00-08:00"}}}


NOVA = "UCnova0000000"


class YoutubeCatalogueTestCase(unittest.TestCase):
    def setUp(self):
        yt.reset()
        self.addCleanup(yt.reset)

    def ask(self, client):
        patch = mock.patch.object(yt, "_client", lambda: client)
        patch.start()
        self.addCleanup(patch.stop)
        return client

    def test_one_request_answers_who_they_are_their_titles_and_who_is_close(self):
        client = self.ask(Client([release(1)]))
        self.assertEqual(ytcatalog.artist(NOVA)["fans"], 7240000)
        self.assertEqual([a["name"] for a in ytcatalog.similar(NOVA, 20)], ["Orion"])
        self.assertEqual(ytcatalog.similar(NOVA, 20)[0]["fans"], 1234)
        self.assertEqual([h["title"] for h in ytcatalog.top(NOVA, 5)], ["One"])
        self.assertEqual([r["kind"] for r in ytcatalog.albums(NOVA)], ["single"])
        self.assertEqual(client.asked, [NOVA])

    def test_a_release_is_dated_once_and_the_first_too_old_ends_the_list(self):
        rows = [release(1), release(2), release(3), release(4)]
        days = {"000001": "2026-12-20", "000002": "2026-12-01", "000003": "2026-03-01", "000004": "2026-02-01"}
        client, store = self.ask(Client(rows, days)), Store()
        got = ytcatalog.releases(NOVA, "2026-10-01", 50, store)
        self.assertEqual([(r["title"], r["release_date"]) for r in got], [("R1", "2026-12-20"), ("R2", "2026-12-01")])
        # The artist, then two requests for each of the three looked at; never the fourth.
        self.assertEqual(len(client.asked), 1 + 2 * 3)
        ytcatalog.reset()
        client.asked.clear()
        ytcatalog.releases(NOVA, "2026-10-01", 50, store)
        self.assertEqual(client.asked, [NOVA])  # another day: the dates are kept

    def test_a_first_look_at_somebody_prolific_is_bounded_and_goes_on(self):
        rows = [release(n) for n in range(1, 13)]
        client, store = self.ask(Client(rows, {f"{n:06}": "2026-12-20" for n in range(1, 13)})), Store()
        self.assertEqual(len(ytcatalog.releases(NOVA, "2026-10-01", 50, store)), ytcatalog.DATED)
        self.assertEqual(len(client.asked), 1 + 2 * ytcatalog.DATED)
        self.assertEqual(len(ytcatalog.releases(NOVA, "2026-10-01", 50, store)), 12)

    def test_a_page_that_does_not_exist_holds_nobody_off_and_a_refusal_does(self):
        for said in (KeyError("musicImmersiveHeaderRenderer"), Exception("Server returned HTTP 404: Not Found.")):
            yt.reset()
            self.ask(Client(fail=said))
            with self.assertRaises(NotFound):
                ytcatalog.artist(NOVA)
            self.assertFalse(yt.held()[0])
        self.ask(Client(fail=Exception("Server returned HTTP 429: Too Many Requests.")))
        with self.assertRaises(yt.YoutubeError):
            ytcatalog.artist(NOVA)
        self.assertTrue(yt.held()[0])

    def test_a_ref_that_is_none_of_theirs_is_not_sent(self):
        client = self.ask(Client())
        for ref in ("", "27", "../x", "MPREb_abcdef"):
            with self.assertRaises(NotFound):
                ytcatalog.artist(ref)
        self.assertEqual(client.asked, [])


class PagesTestCase(ServerCase):
    def setUp(self):
        super().setUp()
        catalogues.reset()
        self.addCleanup(catalogues.reset)
        self.fakep.catalog = dict(CATALOG)
        self.fakep.artists = {"a1": {"name": "Nova", "cover_url": "https://img.example/a1.jpg"}}
        self.fakep.albums = {"al1": {"title": "First", "artists": [{"name": "Nova", "ref": "a1"}], "tracks": ["t1", "t2"]}}
        self.fakep.tops = {"a1": [dict(CATALOG["t1"], ref="t1")]}
        self.fakep.fetch_album_cover = lambda ref, url=None: _sleeve(ref)
        access.set_grants("fake", "", "*", ["all"])
        access.invalidate()

    def id_of(self, kind, ref):
        return str(ids.entity_uuid("fake", kind, ref))

    def shown(self):
        """A search puts the ids of its artist and its album on a screen."""
        track = self.client.get("/api/search/source/fake?q=one").get_json()["tracks"][0]
        self.assertEqual(track["album"]["deezer_id"], self.id_of("album", "al1"))
        self.assertEqual(track["artist"]["deezer_id"], self.id_of("artist", "a1"))
        return track

    def test_an_id_shown_opens_its_page_and_its_picture_after_a_restart(self):
        self.shown()
        catalogues.reset()
        page = self.client.get("/api/album/" + self.id_of("album", "al1")).get_json()
        self.assertEqual([t["title"] for t in page["tracks"]], ["One", "Two"])
        for _ in range(2):
            self.assertEqual(self.client.get(page["album"]["cover"]).data[:2], b"\xff\xd8")

    def test_ids_nobody_gave_never_scan_twice(self):
        with mock.patch.object(catalogues, "_tables", wraps=catalogues._tables) as read, \
                mock.patch.object(catalogues.ArtistTop, "select", wraps=catalogues.ArtistTop.select) as scan:
            for _ in range(50):
                self.assertEqual(self.client.get(f"/api/album/{uuid.uuid4()}").status_code, 404)
        self.assertGreaterEqual(read.call_count, 50)
        self.assertEqual(scan.call_count, 2)  # one listing of the two kinds, for fifty questions

    def test_the_heart_of_what_only_the_source_has(self):
        self.shown()
        album, artist = self.id_of("album", "al1"), self.id_of("artist", "a1")
        r = self.client.post("/api/favorite/album", json={
            "id": album, "on": True, "title": "First", "artist": "Nova", "artist_id": artist})
        self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual(StarredAlbum.select().count(), 1)
        self.assertEqual(str(Album.get().id), album)
        r = self.client.post("/api/favorite/artist", json={"id": artist, "on": True, "title": "Nova"})
        self.assertEqual(r.status_code, 200, r.data)
        self.assertEqual(str(StarredArtist.get().starred_id), artist)
        self.assertEqual(Artist.get().name, "Nova")
        self.assertEqual({(e.kind, e.ref) for e in EntityRef.select()}, {("album", "al1"), ("artist", "a1")})
        # Its row holds no title: the page still lists the source's, the heart on.
        page = self.client.get("/api/album/" + album).get_json()
        self.assertEqual((len(page["tracks"]), page["album"]["is_favorite"]), (2, True))
        titles = self.client.get(f"/api/artist/{artist}/tracks").get_json()["tracks"]
        self.assertEqual([t["title"] for t in titles], ["One"])
        me = self.client.get("/api/me/artists").get_json()["artists"][0]
        self.assertEqual(me["picture"], f"/api/cover/{artist}")

    def test_an_id_nobody_was_shown_makes_no_row(self):
        r = self.client.post("/api/favorite/artist", json={"id": str(uuid.uuid4()), "on": True, "title": "X"})
        self.assertEqual((r.status_code, Artist.select().count()), (404, 0))

    def test_the_releases_of_an_artist_not_here_by_group(self):
        self.shown()
        artist = self.id_of("artist", "a1")
        said = self.client.get(f"/api/artist/{artist}/discography").get_json()["discography"]
        page = self.client.get(f"/api/artist/{artist}").get_json()["albums"]
        self.assertTrue(page)
        self.assertEqual({a["deezer_id"] for a in said["all"]}, {a["deezer_id"] for a in page})
        self.assertEqual(len(said["all"]), sum(len(v) for k, v in said.items() if k != "all"))
        self.assertEqual(self.client.get(f"/api/artist/{uuid.uuid4()}/discography").status_code, 404)

    def test_an_artist_not_here_plays(self):
        self.shown()
        artist = self.id_of("artist", "a1")
        for path in (f"/api/artist/{artist}/tracks", f"/api/radio/artist/{artist}"):
            self.assertEqual([t["title"] for t in self.client.get(path).get_json()["tracks"]], ["One"], path)

    def test_a_youtube_title_ties_its_artist_and_album_to_their_refs(self):
        """It crashed for a new artist: this upsert hands over the class."""
        hit = yt.normalize_hit({
            "videoId": "aaaaaaaaaaa", "title": "One", "artists": [{"name": "Nova", "id": NOVA}],
            "album": {"name": "First", "id": "MPREb_000001"}, "duration_seconds": 200,
        })
        yt.upsert_track(hit, self.archive)
        self.assertEqual(
            {(e.kind, e.provider, e.ref) for e in EntityRef.select().where(EntityRef.provider == "youtube")
             if e.kind in ("album", "artist")},
            {("artist", "youtube", NOVA), ("album", "youtube", "MPREb_000001")},
        )

    def test_youtube_behind_another_source_is_no_catalogue(self):
        reg = self.app.providers
        self.assertEqual([p.id for p in reg.catalogues()], ["fake"])
        reg.register(YoutubeAdapter())
        self.assertEqual([p.id for p in reg.catalogues()], ["fake"])
        reg.set_enabled("fake", False)
        self.assertEqual([p.id for p in reg.catalogues()], ["youtube"])


if __name__ == "__main__":
    unittest.main()
