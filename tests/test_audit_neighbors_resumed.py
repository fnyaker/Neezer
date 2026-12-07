# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A similar-rebuild resumed at boot was started by nobody's click: the status
route showed « not running » and the button started a second one on top.
"""

from unittest import mock

from neezer import similar

from .test_detach_a import _AppCase


class _Resumed:
    def snapshot(self):
        return {"running": True, "done": 3, "total": 9}


class ResumedRebuildTestCase(_AppCase):
    def test_the_status_shows_the_rebuild_a_restart_resumed(self):
        with mock.patch.object(similar, "current", return_value=_Resumed()):
            rv = self.client.get("/api/similar/rebuild")
        self.assertEqual(rv.status_code, 200)
        self.assertTrue(rv.json["running"])
        self.assertEqual(rv.json["done"], 3)

    def test_the_button_does_not_start_a_second_one(self):
        with mock.patch.object(similar, "current", return_value=_Resumed()), mock.patch.object(
            similar, "rebuild_job"
        ) as started:
            rv = self.client.post("/api/similar/rebuild", json={})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(started.call_count, 0)
        self.assertTrue(rv.json["running"])
