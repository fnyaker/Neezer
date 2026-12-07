# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The default sounds start by themselves, once.

The note and the code's own comment say the run starts "on the first admin
visit after the lists change". Nothing called it: the function the note names
did not exist, the done flag and the retry clock were written and never read,
and no client has a button — a fresh studio had no example in any sub-genre.
"""

import time
from unittest import mock

from neezer.db import Meta

from . import test_webui as _tw


class DefaultSoundsStartTestCase(_tw.GenreStudioTestCase):
    def setUp(self):
        super().setUp()
        from neezer.webui import genre as wg

        self.wg = wg
        with wg._sounds_lock:
            wg._sounds_job.update(running=False, stopped=False, retry_at=0.0, finished=None)
        self.started = []
        patcher = mock.patch.object(wg, "_spawn_sounds", self.started.append)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.addCleanup(lambda: wg._sounds_job.update(running=False, retry_at=0.0))
        # A server, not a test bench: the automatic start is what is tested.
        self.app.testing = False
        self._with_catalogue(tracks=[self._hit(11, "The Bells", "Jeff Mills")])
        self._login()

    def _visit(self):
        self.assertEqual(self.client.get("/api/genre/status").status_code, 200)

    def _finish(self, complete=True):
        if complete:
            self.wg._mark_sounds_done(self.wg._sounds_signature())
        with self.wg._sounds_lock:
            self.wg._sounds_job.update(running=False)

    def test_the_first_admin_visit_starts_one_run(self):
        self._visit()
        self.assertEqual(len(self.started), 1)
        # Still running: the visits that follow start nothing.
        self._visit()
        self._visit()
        self.assertEqual(len(self.started), 1)
        self.assertTrue(self.client.get("/api/genre/sounds").json["running"])

    def test_a_finished_run_is_not_started_again_until_the_lists_change(self):
        self._visit()
        self._finish()
        self._visit()
        self.assertEqual(len(self.started), 1)
        # The lists changed (another signature was recorded).
        Meta.update(value="0:0").where(Meta.key == self.wg.SOUNDS_META_KEY).execute()
        self._visit()
        self.assertEqual(len(self.started), 2)

    def test_a_stopped_run_waits_its_ten_minutes(self):
        self._visit()
        self._finish(complete=False)
        with self.wg._sounds_lock:
            self.wg._sounds_job.update(stopped=True, retry_at=time.monotonic() + self.wg.SOUNDS_RETRY_S)
        self._visit()
        self.assertEqual(len(self.started), 1)
        with self.wg._sounds_lock:
            self.wg._sounds_job.update(retry_at=time.monotonic() - 1)
        self._visit()
        self.assertEqual(len(self.started), 2)

    def test_somebody_who_is_not_an_admin_starts_nothing(self):
        from neezer.managers.user import UserManager

        UserManager.add("zed", "Z3dzed", admin=False)
        other = self.app.test_client()
        other.post("/api/login", json={"username": "zed", "password": "Z3dzed"})
        other.get("/api/genre/status")
        self.assertEqual(self.started, [])

    def test_a_server_without_deezer_starts_nothing(self):
        self.app.deezer = None
        self._visit()
        self.assertEqual(self.started, [])

    def test_the_run_stands_down_for_somebody_waiting(self):
        from neezer.deezer import workload

        waits = []
        pairs = {"Techno": (("Jeff Mills", "The Bells"), ("Robert Hood", "Minus"))}
        self._tag("Techno", "groove")
        with mock.patch.object(workload, "quiet_wait", lambda *a, **k: waits.append(1)):
            self._run_default_sounds(pairs)
        # Once before each pair.
        self.assertEqual(len(waits), 2)


for _name in dir(_tw.GenreStudioTestCase):
    if _name.startswith("test"):
        setattr(DefaultSoundsStartTestCase, _name, None)
