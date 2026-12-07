# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The one-export-per-person slot is given back whatever the request was.

The slot was released only by the ``finally`` of the ZIP generator. A ``HEAD``
(a download manager probing the size, ``curl -I``) never starts that generator,
so the slot stayed taken until the server restarted and every later export of
that account answered 429.
"""

import os

from neezer.db import StarredTrack, User
from neezer.webui import export

from .test_detach_a import _AppCase


class ExportSlotTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        self.alice = User.get(User.name == "alice")
        track = self.make_track()
        # Already archived: an export must not reach for Deezer here.
        path = os.path.join(self.archive, "one.flac")
        with open(path, "wb") as f:
            f.write(b"fLaC" + b"\0" * 4096)
        track.path = path
        track.save()
        StarredTrack.create(user=self.alice, starred=track)
        self.url = "/api/export/favorites/me?fmt=flac"
        self.addCleanup(export._release_export, str(self.alice.id))

    def _held(self):
        return str(self.alice.id) in export._exports_running

    def test_a_head_request_does_not_keep_the_slot(self):
        rv = self.client.head(self.url)
        self.assertEqual(rv.status_code, 200)
        rv.close()
        self.assertFalse(self._held())
        rv = self.client.get(self.url)
        self.assertEqual(rv.status_code, 200, rv.get_json())
        self.assertTrue(rv.data)
        self.assertFalse(self._held())

    def test_a_response_closed_before_its_first_byte_gives_the_slot_back(self):
        # The client went away before the server sent anything: the generator
        # is closed without ever having run.
        rv = self.client.get(self.url, buffered=False)
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(self._held())
        rv.close()
        self.assertFalse(self._held())
        self.assertEqual(self.client.get(self.url).status_code, 200)

    def test_a_running_export_still_refuses_a_second_one(self):
        rv = self.client.get(self.url, buffered=False)
        try:
            self.assertEqual(self.client.get(self.url).status_code, 429)
            # ...and the refused request's end must not free the running one.
            self.assertTrue(self._held())
        finally:
            rv.close()

    def test_a_late_close_never_frees_the_next_export(self):
        # A's stream ended (slot released by its generator), B claimed, and
        # only then is A's response closed.
        uid = str(self.alice.id)
        first = self.client.get(self.url, buffered=False)
        b"".join(first.response)
        self.assertFalse(self._held())
        self.assertTrue(export._claim_export(uid))
        first.close()
        self.assertTrue(self._held())
