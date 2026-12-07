# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A playlist import spends what the person was given, and only when it runs.

* A start refused because two imports are already running spent one of the
  ten starts of the hour all the same: retrying while waiting locked the
  person out for an hour.
* Matching a Spotify / Apple / YouTube link asked the SERVER's Deezer account
  line by line for somebody the admin had not lent Deezer to, and saving made
  Deezer rows through it.
"""

from neezer import access
from neezer.db import ProviderGrant, Track, User
from neezer.webui import playlist_import

from . import test_playlist_import as _tp
from .test_playlist_import import SPOTIFY_ID, sp_track, spotify_page

LINK = "https://open.spotify.com/playlist/" + SPOTIFY_ID


class _Case(_tp.ImportRouteTestCase):
    def setUp(self):
        super().setUp()
        self.pages[SPOTIFY_ID] = spotify_page([sp_track("Bella", "Maître Gims", 231000)])
        access.invalidate()
        self.addCleanup(access.invalidate)


class RefusedStartTestCase(_Case):
    def test_a_start_refused_as_already_running_costs_nothing(self):
        self.login("bob", "B0bbb")
        bob = User.get(User.name == "bob")
        # Two imports of his are running.
        for i in range(playlist_import.RUNNING_PER_USER):
            playlist_import._jobs["run%d" % i] = {
                "id": "run%d" % i, "user_id": bob.id, "state": "matching",
                "created": playlist_import.time.time(), "updated": playlist_import.time.time(),
            }
        for _ in range(playlist_import.IMPORT_HOURLY + 2):
            rv = self.client.post("/api/import/playlist", json={"url": LINK})
            self.assertEqual(rv.status_code, 429)
            self.assertEqual(rv.get_json()["code"], "import_running")
        # They finished: the next start is accepted.
        playlist_import._jobs.clear()
        rv = self.client.post("/api/import/playlist", json={"url": LINK})
        self.assertEqual(rv.status_code, 200, rv.get_json())

    def test_accepted_starts_are_still_counted(self):
        self.login("bob", "B0bbb")
        for _ in range(playlist_import.IMPORT_HOURLY):
            self.assertEqual(
                self.client.post("/api/import/playlist", json={"url": LINK}).status_code, 200
            )
        rv = self.client.post("/api/import/playlist", json={"url": LINK})
        self.assertEqual(rv.status_code, 429)
        self.assertEqual(rv.get_json()["code"], "rate_limited")


class DeniedDeezerTestCase(_Case):
    def setUp(self):
        super().setUp()
        alice = User.get(User.name == "alice")
        ProviderGrant.delete().execute()
        row = access.ensure_server_account(owner=alice)
        access.set_grants("deezer", str(row.id), "*", [f"u:{alice.id}"])
        access.invalidate()
        self.assertFalse(access.can(User.get(User.name == "bob"), "deezer", "search"))

    def test_somebody_lent_no_deezer_is_matched_without_it(self):
        self.login("bob", "B0bbb")
        jid = self.start(LINK)
        job = self.status(jid)
        self.assertEqual(job["state"], "done", job)
        self.assertEqual(self.api.queries, [])
        self.assertEqual(job["matched"], 0)

    def test_the_admin_who_holds_it_is_matched_through_it(self):
        self.login()
        job = self.status(self.start(LINK))
        self.assertEqual(job["state"], "done", job)
        self.assertNotEqual(self.api.queries, [])
        self.assertEqual(job["matched"], 1)

    def test_a_save_makes_no_deezer_row_for_somebody_lent_none(self):
        # The job is the admin's match, replayed as bob's (what a refused
        # person could otherwise only get by naming Deezer ids).
        self.login()
        jid = self.start(LINK)
        job = playlist_import._jobs[jid]
        self.assertTrue(job["items"][0]["track"])
        job["user_id"] = User.get(User.name == "bob").id
        before = Track.select().count()
        self.login("bob", "B0bbb")
        rv = self.client.post("/api/import/playlist/%s/save" % jid, json={})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertEqual(Track.select().count(), before)
        # Nothing could be kept, and the screen says the save failed.
        after = self.status(jid)
        self.assertIsNone(after["playlist_id"])
        self.assertTrue(after["error"])


for _name in dir(_tp.ImportRouteTestCase):
    if _name.startswith("test"):
        setattr(_Case, _name, None)
