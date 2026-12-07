# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A Deezer playlist one account holds stays a Deezer playlist for the others.

Starring (or importing) a Deezer playlist makes a PRIVATE row owned by that
account. Before this slice that row answered for the Deezer id to everybody:
the page, the search hit and the heart of every other account became a 404.

* the page asked by its NUMERIC id falls through to the Deezer page for an
  account that may not read the row; a UUID keeps the 404;
* a search hit only carries the ``id`` of a row the caller may open;
* the heart imports the caller's own copy instead of answering 404;
* the caller's own copy wins over another account's canonical row;
* a member of a shared playlist may star it (same authority as reading it).
"""

from neezer.db import Playlist, PlaylistMember, StarredPlaylist
from neezer.deezer import ids

from .test_playlist_collab_edges import _EdgesCase


class ForeignDeezerPlaylistTestCase(_EdgesCase):
    def _bob_stars(self, deezer_id="77"):
        rv = self.bob_client.post(
            "/api/favorite/playlist", json={"deezer_id": deezer_id, "title": "Top"}
        )
        self.assertEqual(rv.status_code, 200, rv.get_json())
        row = Playlist.get(Playlist.id == ids.playlist_uuid(deezer_id))
        self.assertEqual(row.user_id, self.bob.id)
        self.assertFalse(row.public)
        return row

    def test_the_numeric_page_is_the_deezer_page_for_another_account(self):
        row = self._bob_stars()
        # Bob reads his row.
        mine = self.bob_client.get("/api/playlist/77").get_json()
        self.assertEqual(mine["playlist"]["id"], str(row.id))
        self.assertEqual(mine["playlist"]["role"], "owner")
        # Chloe gets what she got before Bob starred it: the Deezer page.
        rv = self.chloe_client.get("/api/playlist/77")
        self.assertEqual(rv.status_code, 200, rv.get_json())
        page = rv.get_json()["playlist"]
        self.assertFalse(page["editable"])
        self.assertNotIn("role", page)
        self.assertNotEqual(page.get("id"), str(row.id))
        self.assertEqual(str(page["deezer_id"]), "77")

    def test_the_uuid_of_a_foreign_row_stays_a_404_everywhere(self):
        row = self._bob_stars()
        c = self.chloe_client
        self.assertEqual(c.get(f"/api/playlist/{row.id}").status_code, 404)
        # The guard routes keep their 404, by UUID and by the numeric id.
        for ref in (str(row.id), "77"):
            self.assertEqual(
                c.patch(f"/api/playlist/{ref}", json={"title": "Mine"}).status_code, 404
            )
            self.assertEqual(c.delete(f"/api/playlist/{ref}").status_code, 404)
            self.assertEqual(
                c.post(f"/api/playlist/{ref}/tracks", json={"tracks": ["1"]}).status_code, 404
            )
        self.assertEqual(Playlist.get(Playlist.id == row.id).name, "Top")

    def test_a_search_hit_only_names_a_row_the_caller_may_open(self):
        row = self._bob_stars()
        hit = self.bob_client.get("/api/search?q=top").get_json()["playlists"][0]
        self.assertEqual(hit.get("id"), str(row.id))
        hit = self.chloe_client.get("/api/search?q=top").get_json()["playlists"][0]
        self.assertEqual(str(hit["deezer_id"]), "77")
        self.assertNotIn("id", hit)
        # The admin may open every row.
        hit = self.client.get("/api/search?q=top").get_json()["playlists"][0]
        self.assertEqual(hit.get("id"), str(row.id))
        # A member, and anybody once it is public.
        PlaylistMember.create(playlist=row, user=self.dave, role="viewer")
        hit = self.dave_client.get("/api/search?q=top").get_json()["playlists"][0]
        self.assertEqual(hit.get("id"), str(row.id))
        Playlist.update(public=True).where(Playlist.id == row.id).execute()
        hit = self.chloe_client.get("/api/search?q=top").get_json()["playlists"][0]
        self.assertEqual(hit.get("id"), str(row.id))

    def test_the_heart_gives_the_other_account_its_own_copy(self):
        row = self._bob_stars()
        rv = self.chloe_client.post(
            "/api/favorite/playlist", json={"deezer_id": "77", "title": "Top"}
        )
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertTrue(rv.get_json()["favorite"])
        own = Playlist.get((Playlist.deezer_id == "77") & (Playlist.user == self.chloe.id))
        self.assertNotEqual(own.id, row.id)
        self.assertTrue(
            StarredPlaylist.select()
            .where(StarredPlaylist.user == self.chloe.id, StarredPlaylist.starred == own.id)
            .exists()
        )
        # Bob's row and star are untouched, and nobody starred the other's row.
        self.assertEqual(StarredPlaylist.select().where(StarredPlaylist.starred == row.id).count(), 1)
        # Her page by the numeric id is now HER copy (not Bob's canonical row).
        page = self.chloe_client.get("/api/playlist/77").get_json()["playlist"]
        self.assertEqual(page["id"], str(own.id))
        self.assertEqual(page["role"], "owner")
        self.assertTrue(page["is_favorite"])
        # And the search hit opens it.
        hit = self.chloe_client.get("/api/search?q=top").get_json()["playlists"][0]
        self.assertEqual(hit.get("id"), str(own.id))
        # Unstarring by the numeric id acts on her copy.
        rv = self.chloe_client.post("/api/favorite/playlist", json={"deezer_id": "77", "on": False})
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(
            StarredPlaylist.select().where(StarredPlaylist.user == self.chloe.id).exists()
        )
        self.assertEqual(StarredPlaylist.select().where(StarredPlaylist.starred == row.id).count(), 1)

    def test_unstarring_a_foreign_row_is_a_quiet_no(self):
        row = self._bob_stars()
        rv = self.chloe_client.post("/api/favorite/playlist", json={"deezer_id": "77", "on": False})
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(rv.get_json()["favorite"])
        rv = self.chloe_client.post("/api/favorite/playlist", json={"id": str(row.id)})
        self.assertEqual(rv.status_code, 404)
        self.assertEqual(StarredPlaylist.select().where(StarredPlaylist.starred == row.id).count(), 1)

    def test_a_member_of_a_shared_playlist_may_star_it(self):
        pl = self._playlist(self.bob, "Shared")
        PlaylistMember.create(playlist=pl, user=self.dave, role="viewer")
        rv = self.dave_client.post("/api/favorite/playlist", json={"id": str(pl.id)})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertTrue(
            StarredPlaylist.select()
            .where(StarredPlaylist.user == self.dave.id, StarredPlaylist.starred == pl.id)
            .exists()
        )
        # Somebody who is nothing to it still learns nothing.
        rv = self.erin_client.post("/api/favorite/playlist", json={"id": str(pl.id)})
        self.assertEqual(rv.status_code, 404)
