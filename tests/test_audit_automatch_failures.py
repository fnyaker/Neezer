# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""An auto-match failure names its track.

A failure the job caught (an exception that is not Deezer being down) went
into the report as ``{"status": "error", "reason": …}`` with no ``track``: the
panel keyed its rows on ``track.id``, two such rows broke « Voir le détail »,
and the admin could not tell which title failed (audit webcomp01, 2026-12).
"""

import unittest

from neezer.db import Track
from neezer.db import now

from . import test_webui as _tw


class FailureTrackTestCase(_tw.WebUITestCase):
    def test_a_caught_failure_carries_its_track(self):
        for sid, title in (("201", "Lost"), ("202", "Gone")):
            self._make_deezer_track(sng_id=sid, title=title, archived=False)
        Track.update(unavailable=now()).where(Track.deezer_id.in_(["201", "202"])).execute()

        def broken(track):
            raise ValueError("a decoder that fell over")

        self._automatch(broken)
        self._login()
        self.client.post("/api/automatch/run?sync=1")
        last = self.client.get("/api/automatch").get_json()["last"]
        self.assertEqual(last["counts"], {"error": 2})
        self.assertEqual(sorted(f["track"]["id"] for f in last["failures"]), ["201", "202"])
        self.assertEqual(sorted(f["track"]["title"] for f in last["failures"]), ["Gone", "Lost"])


def load_tests(loader, tests, pattern):
    # Only this file's own test: the base class's tests run in test_webui.
    suite = unittest.TestSuite()
    suite.addTest(FailureTrackTestCase("test_a_caught_failure_carries_its_track"))
    return suite
