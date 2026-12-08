# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Three answers the web screens read wrong (audit webcomp02, 2026-12).

- Renaming a genre tag to a name another tag already wears hit the UNIQUE
  constraint: a 500 « server error » instead of the route's own refusal.
- The bulk preview cuts a list at ``BULK_MAX`` and counted every id past the
  cut as « pas encore dans la bibliothèque »: a 4 000-track playlist of
  library tracks answered ``missing: 3000``.
- Adding a friend already in the list answered ``all: false`` even when
  everything was shared with them, so the row flipped until the next read.
"""

import uuid

from neezer.db import GenreTag, LanFriend

from . import test_webui as _tw
from .test_lan_routes import LanRouteCase


class TagRenameTestCase(_tw.GenreStudioTestCase):
    def test_a_name_another_tag_wears_is_refused_not_a_500(self):
        self._login()
        self._tag("Hardtekk", "hard")
        other = self._tag("Schranz", "hard")
        rv = self.client.patch("/api/genre/tags/%d" % other["id"], json={"name": "Hardtekk"})
        self.assertEqual(rv.status_code, 409, rv.data)
        self.assertEqual(rv.json["code"], "name-taken")
        self.assertEqual(GenreTag.get(GenreTag.id == other["id"]).name, "Schranz")
        # The tag's own name, unchanged or recased, is not a collision.
        same = self.client.patch("/api/genre/tags/%d" % other["id"], json={"name": "Schranz"})
        self.assertEqual(same.status_code, 200, same.data)


class BulkCapTestCase(_tw.GenreStudioTestCase):
    def test_ids_past_the_cap_are_cut_not_missing(self):
        from neezer.webui import genre as wg

        self._login()
        tag = self._tag("Hardtekk", "hard")
        first, late = self._measured("8701"), self._measured("8702")
        filler = [str(uuid.uuid4()) for _ in range(wg.BULK_MAX + 99)]
        ids = [first.deezer_id] + filler[: wg.BULK_MAX + 50] + [late.deezer_id]
        rv = self.client.post("/api/genre/bulk/preview", json={"tag": tag["id"], "tracks": ids})
        self.assertEqual(rv.status_code, 200, rv.data)
        counts = rv.json["counts"]
        self.assertEqual(counts["tracks"], 1)
        # Within the cap: the first track found, 999 unknown ids.
        self.assertEqual(counts["missing"], wg.BULK_MAX - 1)
        # Past it: 51 unknown ids and the late library track, said apart.
        self.assertEqual(counts["truncated"], 52)


class FriendAgainTestCase(LanRouteCase):
    def test_adding_a_friend_again_answers_what_is_stored(self):
        self.assertEqual(self.alice_client.post("/api/lan/friends", json={"name": "bob"}).status_code, 200)
        self.assertTrue(
            self.alice_client.patch(f"/api/lan/friends/{self.bob.id}", json={"all": True}).get_json()["all"]
        )
        again = self.alice_client.post("/api/lan/friends", json={"name": "bob"})
        self.assertEqual(again.status_code, 200)
        self.assertTrue(again.get_json()["all"])
        self.assertEqual(LanFriend.select().count(), 1)


def load_tests(loader, tests, pattern):
    # Only this file's own tests: the base classes' tests already run in theirs.
    import unittest

    suite = unittest.TestSuite()
    for cls in (TagRenameTestCase, BulkCapTestCase, FriendAgainTestCase):
        for name in sorted(vars(cls)):
            if name.startswith("test"):
                suite.addTest(cls(name))
    return suite
