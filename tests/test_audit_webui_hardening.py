# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a client says is not trusted: the `/api` routes of the web player.

One class per finding of the audit of ``neezer/webui/__init__.py``:

* ``StubEntityTestCase`` — a favourite of an album the library does not hold
  hangs on a stub made from the request; that stub never renames a row the
  library already has, and a script cannot fill the tables with them.
* ``PlayContextTestCase`` — "playing archives the album" only follows a
  context that is a container, for somebody who may stream from Deezer.
* ``HostileInputTestCase`` — a body that is not an object, a number that is
  not finite, an id that is not one: a 400/404, never a 500.
* ``MyLocalTestCase`` — « Mes fichiers » holds an 8 000-title library whole,
  and says so when its bound cuts.
"""

import time
import uuid
from unittest import mock

from neezer import access
from neezer.db import (
    Album,
    Artist,
    Folder,
    PodcastProgress,
    ProviderGrant,
    StarredAlbum,
    Track,
    User,
)
from neezer.deezer import backfill, ids, library, rules
from neezer.managers.user import UserManager

from .test_deezer import count_statements
from .test_detach_a import _AppCase


class _TwoAccounts(_AppCase):
    def setUp(self):
        super().setUp()
        UserManager.add("bob", "B0bb")
        self.alice = User.get(User.name == "alice")
        self.bob = User.get(User.name == "bob")
        self.bob_client = self.app.test_client()
        rv = self.bob_client.post("/api/login", json={"username": "bob", "password": "B0bb"})
        self.assertEqual(rv.status_code, 200)


class StubEntityTestCase(_TwoAccounts):
    def setUp(self):
        super().setUp()
        from neezer import webui

        webui._LIMITERS.pop("favorite-stub", None)

    def test_a_stub_never_renames_an_artist_the_library_holds(self):
        library.upsert_artist("27", "Daft Punk")
        rv = self.bob_client.post(
            "/api/favorite/album",
            json={"deezer_id": "99999999", "title": "x", "artist": "Pwned", "artist_id": "27"},
        )
        self.assertEqual(rv.status_code, 200, rv.get_json())
        artist = Artist.get(Artist.id == ids.artist_uuid("27"))
        self.assertEqual(artist.name, "Daft Punk")
        # The stub hangs on the artist the library has, and the star is there.
        album = Album.get(Album.deezer_id == "99999999")
        self.assertEqual(album.artist_id, artist.id)
        self.assertTrue(
            StarredAlbum.select()
            .where(StarredAlbum.user == self.bob.id, StarredAlbum.starred == album.id)
            .exists()
        )

    def test_an_unknown_artist_is_still_named_by_the_page(self):
        rv = self.bob_client.post(
            "/api/favorite/album",
            json={"deezer_id": "600", "title": "Album", "artist": "Artist", "artist_id": "500"},
        )
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual(Artist.get(Artist.id == ids.artist_uuid("500")).name, "Artist")
        self.assertEqual(Album.get(Album.deezer_id == "600").name, "Album")

    def test_stubs_are_bounded_per_account(self):
        from neezer import webui

        self.assertEqual(webui.FAVORITE_STUBS_PER_HOUR, 300)
        with mock.patch.object(webui, "FAVORITE_STUBS_PER_HOUR", 3):
            webui._LIMITERS.pop("favorite-stub", None)
            codes = [
                self.bob_client.post(
                    "/api/favorite/album",
                    json={"deezer_id": str(7000 + i), "title": "T", "artist": "A", "artist_id": "500"},
                ).status_code
                for i in range(5)
            ]
            # A star of something the library HOLDS is never refused.
            again = self.bob_client.post("/api/favorite/album", json={"deezer_id": "7000"})
            # Somebody else has their own window.
            other = self.client.post(
                "/api/favorite/album",
                json={"deezer_id": "7100", "title": "T", "artist": "A", "artist_id": "500"},
            )
        webui._LIMITERS.pop("favorite-stub", None)
        self.assertEqual(codes, [200, 200, 200, 429, 429])
        self.assertEqual(again.status_code, 200)
        self.assertEqual(other.status_code, 200)
        self.assertEqual(Album.select().where(Album.deezer_id << ["7003", "7004"]).count(), 0)


class PlayContextTestCase(_TwoAccounts):
    def setUp(self):
        super().setUp()
        backfill._recent_contexts.clear()
        rules.invalidate()
        self._ttl = rules.CACHE_TTL
        rules.CACHE_TTL = 0
        rules.save({"on_play_context": True})
        access.invalidate()

    def tearDown(self):
        rules.CACHE_TTL = self._ttl
        rules.invalidate()
        access.invalidate()
        super().tearDown()

    def _wait(self):
        for _ in range(100):
            if self.app.deezer_prefetch.ids:
                break
            time.sleep(0.02)
        return list(self.app.deezer_prefetch.ids)

    def _listen(self, client, context):
        return client.post(
            "/api/listen", json={"deezer_id": "1", "listened": 200, "context": context}
        )

    def test_somebody_who_may_stream_archives_the_album_they_play(self):
        rv = self._listen(self.bob_client, {"kind": "album", "id": "10"})
        self.assertEqual(rv.status_code, 204)
        self.assertEqual(self._wait(), ["1", "2", "3", "4", "5"])

    def test_somebody_denied_deezer_archives_nothing(self):
        ProviderGrant.delete().execute()
        row = access.ensure_server_account(owner=self.alice)
        access.set_grants("deezer", str(row.id), "*", [f"u:{self.alice.id}"])
        access.invalidate()
        self.assertFalse(access.can(self.bob, "deezer", "stream"))
        with mock.patch.object(backfill, "archive_play_context") as archive:
            rv = self._listen(self.bob_client, {"kind": "playlist", "id": "1313621735"})
            self.assertEqual(rv.status_code, 204)
            archive.assert_not_called()
            # The admin, who holds the account, still does.
            self._listen(self.client, {"kind": "album", "id": "10"})
            self.assertEqual(archive.call_count, 1)

    def test_a_context_that_is_not_one_is_ignored_not_a_500(self):
        with mock.patch.object(backfill, "archive_play_context") as archive:
            for context in ("x", ["album", "10"], 7, {"kind": "album", "id": "１０"},
                            {"kind": "album", "id": "../10"}, {"kind": "album"}, None):
                rv = self._listen(self.bob_client, context)
                self.assertEqual(rv.status_code, 204, context)
            archive.assert_not_called()

    def test_the_archiver_itself_refuses_what_is_not_a_container(self):
        app, dz = self.app, self.app.deezer
        self.assertIsNone(backfill.archive_play_context(app, dz, "x"))
        self.assertIsNone(backfill.archive_play_context(app, dz, ["album", "10"]))
        # Unicode digits are digits for str.isdigit(), not for Deezer.
        self.assertIsNone(backfill.archive_play_context(app, dz, {"kind": "album", "id": "１０"}))
        self.assertEqual(self.app.deezer_prefetch.ids, [])
