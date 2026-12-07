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


class FailedStartTestCase(_AppCase):
    """The route marks the job running before its thread starts (no gap for the
    poll). A rebuild that failed BEFORE ``job.run()`` (the index could not be
    dropped, the connection not opened) left that flag up for ever: the poll
    never ended and every press answered « already running » (audit webcomp05)."""

    def test_a_rebuild_that_fails_before_running_ends_and_says_why(self):
        from neezer.webui import neighbors

        with mock.patch.object(similar, "drop_index", side_effect=OSError("disk full")):
            self.client.post("/api/similar/rebuild", json={})
            job = neighbors._job
            for t in __import__("threading").enumerate():
                if t.name == "similar-rebuild":
                    t.join(10)
        snap = job.snapshot()
        self.assertFalse(snap["running"])
        self.assertIn("OSError", snap["error"] or "")
        rv = self.client.get("/api/similar/rebuild")
        self.assertFalse(rv.json["running"])
