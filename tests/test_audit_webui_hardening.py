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


class ResolveTracksBatchTestCase(_TwoAccounts):
    """Adding catalogue titles the library has never seen costs one gateway
    call per 50 of them, not one each (120 titles: 3 calls, was 120)."""

    def _spy(self):
        gw = self.app.deezer.dz.gw
        gw.gain_batches = []
        single = []
        original = gw.get_track

        def get_track(sng_id):
            single.append(str(sng_id))
            return original(sng_id)

        gw.get_track = get_track
        return gw, single

    def test_120_unknown_titles_are_three_gateway_calls(self):
        gw, single = self._spy()
        refs = [str(1000 + i) for i in range(120)]
        rv = self.client.post("/api/playlists", json={"title": "File", "tracks": refs})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual([len(b) for b in gw.gain_batches], [50, 50, 20])
        self.assertEqual(single, [])
        from neezer.db import Playlist

        pl = Playlist[uuid.UUID(rv.get_json()["id"])]
        self.assertEqual([str(t.deezer_id) for t in pl.get_tracks()], refs)

    def test_an_id_the_batch_left_out_is_asked_alone(self):
        gw, single = self._spy()
        self.make_track("2001")
        refs = ["2001", "2002", "999", "2003", "2002"]
        rv = self.client.post("/api/playlists", json={"title": "File", "tracks": refs})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        # One batch for the three unknown ids (asked once each); 999 is the id
        # the gateway does not return in a list, so it falls back to one call.
        self.assertEqual(gw.gain_batches, [["2002", "999", "2003"]])
        self.assertEqual(single, ["999"])
        from neezer.db import Playlist

        pl = Playlist[uuid.UUID(rv.get_json()["id"])]
        self.assertEqual([str(t.deezer_id) for t in pl.get_tracks()], refs)

    def test_one_unknown_title_keeps_its_single_call(self):
        gw, single = self._spy()
        rv = self.client.post("/api/playlists", json={"title": "File", "tracks": ["3001"]})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual(gw.gain_batches, [])
        self.assertEqual(single, ["3001"])

    def test_a_failed_batch_falls_back_to_the_single_calls(self):
        gw, single = self._spy()

        def boom(_ids):
            raise RuntimeError("list call refused")

        gw.get_tracks_data = boom
        rv = self.client.post("/api/playlists", json={"title": "File", "tracks": ["4001", "4002"]})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual(single, ["4001", "4002"])


class VersionlessWriteTestCase(_TwoAccounts):
    """A client that sends no ``version`` (an installed older SPA) still writes
    from the rows as they are once it holds the write lock — not from a list
    read before another editor's commit."""

    def _playlist(self, n=3):
        from neezer.db import Playlist

        tracks = [self.make_track(str(i), f"T{i}") for i in range(1, n + 1)]
        rv = self.client.post(
            "/api/playlists", json={"title": "P", "tracks": [str(t.deezer_id) for t in tracks]}
        )
        return Playlist[uuid.UUID(rv.get_json()["id"])], tracks

    def _other_editor(self, action):
        """Run ``action`` at the instant the route takes the playlist's lock:
        what a commit that landed between its read and its write looks like."""
        from neezer import playlist_access as placcess

        real = placcess.bump_version
        done = []

        def bump(playlist, expected, actor):
            if not done:
                done.append(True)
                action()
            return real(playlist, expected, actor)

        return mock.patch.object(placcess, "bump_version", bump)

    def test_a_reorder_keeps_the_title_added_meanwhile(self):
        pl, (a, b, c) = self._playlist()
        late = self.make_track("9", "Late")
        with self._other_editor(lambda: pl.add(late)):
            rv = self.client.put(
                f"/api/playlist/{pl.id}/order", json={"tracks": ["3", "2", "1"]}
            )
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual([t.id for t in pl.get_tracks()], [c.id, b.id, a.id, late.id])

    def test_a_removal_by_id_hits_the_row_it_names(self):
        pl, (a, b, c) = self._playlist()
        with self._other_editor(lambda: pl.remove_at_indexes([0])):
            rv = self.client.delete(f"/api/playlist/{pl.id}/tracks", json={"tracks": ["3"]})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual([t.id for t in pl.get_tracks()], [b.id])

    def test_nothing_to_remove_is_still_a_400_and_bumps_nothing(self):
        from neezer.db import Playlist

        pl, _tracks = self._playlist()
        before = Playlist[pl.id].version
        rv = self.client.delete(f"/api/playlist/{pl.id}/tracks", json={"tracks": ["777"]})
        self.assertEqual(rv.status_code, 400)
        self.assertEqual(rv.get_json()["error"], "no tracks")
        rv = self.client.delete(f"/api/playlist/{pl.id}/tracks", json={"indexes": [42]})
        self.assertEqual(rv.status_code, 400)
        self.assertEqual(Playlist[pl.id].version, before)
        self.assertEqual(len(pl.get_tracks()), 3)
