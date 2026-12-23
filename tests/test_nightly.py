# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The upkeep the night does by itself: what starts it, what stops it, and what
it does not do twice."""

import time
from datetime import datetime, timedelta
from unittest import mock

from flask import Flask

from neezer.db import CastLink, Meta, Track, User
from neezer.deezer import diskmigrate
from neezer.deezer.workload import Throttle
from neezer.enrich import backfill, queue as enrich_queue
from neezer.libjob import LibraryJob
from neezer.webui import analysis, nightly

from .test_lan_crypto import LanDatabaseCase

NIGHT = datetime(2026, 11, 1, 3, 30)


class NightCase(LanDatabaseCase):
    def setUp(self):
        super().setUp()
        self.app = Flask(__name__)
        self.tracks = self.make_tracks(4)
        Track.update(last_modification=1, deezer_id="1").execute()
        backfill._live = None
        diskmigrate._job = None
        nightly._thread = None
        self.addCleanup(setattr, diskmigrate, "_job", None)
        for name in ("neezer.deezer.workload.quiet_wait",):
            patcher = mock.patch(name)
            patcher.start()
            self.addCleanup(patcher.stop)

    def night(self, deadline=None):
        """One whole window; the titles each part was given."""
        files, facts = [], []
        with mock.patch.object(
            diskmigrate, "migrate_track", lambda track, provider: files.append(track.id)
        ), mock.patch.object(
            enrich_queue, "enrich_track",
            lambda track, force=False: (facts.append(track.id), ("done", "isrc", None))[1],
        ), mock.patch.dict(enrich_queue._options, {"enabled": True}), mock.patch.object(
            nightly, "THROTTLE", {"duty": 1.0, "listen_quiet": 0, "max_load": 1e9}
        ):
            self.assertTrue(nightly.start(self.app, deadline or time.time() + 3600))
            nightly._thread.join()
        return files, facts


class UpkeepTest(NightCase):
    def test_one_night_does_both_and_the_next_does_not_reopen_the_files(self):
        files, facts = self.night()
        self.assertEqual((len(files), len(facts)), (4, 4))
        self.assertFalse(diskmigrate.due())
        # The state line survives the restart that forgets the job.
        diskmigrate._job = None
        self.assertEqual(diskmigrate.status()["done"], 4)
        files, _facts = self.night()
        self.assertEqual(files, [])

    def test_a_new_format_or_an_old_failure_is_due_again(self):
        self.night()
        with mock.patch.object(diskmigrate, "FORMAT", diskmigrate.FORMAT + 1):
            self.assertTrue(diskmigrate.due())
        diskmigrate._write_stamp({"done": 3, "failed": 1})
        self.assertFalse(diskmigrate.due())
        with mock.patch.object(diskmigrate.time, "time", return_value=time.time() + diskmigrate.RETRY_AFTER + 1):
            self.assertTrue(diskmigrate.due())

    def test_a_closed_window_starts_nothing_and_leaves_the_work_due(self):
        self.assertEqual(self.night(deadline=time.time() - 1), ([], []))
        self.assertTrue(diskmigrate.due())


class RowGateTest(NightCase):
    def test_a_window_that_closes_stops_at_the_row_and_the_next_carries_on(self):
        seen = []

        def job(limit):
            throttle = Throttle(duty=1.0, listen_quiet=0, max_load=1e9, stop=lambda: len(seen) >= limit)
            return LibraryJob(
                "gate", Track.select(), lambda track: seen.append(track.id),
                cursor_key="gate", throttle=throttle,
            )

        self.assertFalse(job(3).run()["finished"])
        self.assertEqual(len(seen), 3)
        self.assertTrue(job(99).run()["finished"])
        self.assertEqual(sorted(seen), sorted(t.id for t in self.tracks))
        self.assertIsNone(Meta.get_or_none(Meta.key == "gate"))


class TickTest(NightCase):
    def tick(self, fired, at, todo=0):
        with mock.patch.object(nightly, "start", return_value=True) as upkeep, mock.patch.object(
            analysis, "plan", return_value={"todo": todo, "total": 4}
        ), mock.patch.object(analysis, "start_job", return_value=True) as job, mock.patch(
            "neezer.lan.expire_devices", return_value=0
        ) as devices:
            analysis.nightly_tick(self.app, fired, at)
        return upkeep.call_count, job.call_count, devices.call_count

    def test_each_part_runs_once_a_night(self):
        fired = {}
        self.assertEqual(self.tick(fired, NIGHT.replace(hour=1)), (0, 0, 1))
        self.assertEqual(self.tick(fired, NIGHT, todo=2), (1, 1, 0))
        self.assertEqual(self.tick(fired, NIGHT + timedelta(minutes=1), todo=2), (0, 0, 0))
        self.assertEqual(self.tick(fired, NIGHT + timedelta(days=1), todo=2), (1, 1, 1))

    def test_the_upkeep_does_not_wait_for_an_analysis_to_be_due(self):
        self.assertEqual(self.tick({}, NIGHT, todo=0), (1, 0, 1))

    def test_it_forgets_the_screens_that_open_nothing(self):
        for name, ago in (("a", None), ("b", NIGHT)):
            CastLink.create(id=name, user=User.select().first(), view="title", quality="FLAC",
                            created=NIGHT, revoked=ago)
        self.tick({}, NIGHT)
        self.assertEqual([r.id for r in CastLink.select()], ["a"])

    def test_the_window_off_still_retires_expired_devices(self):
        Meta.create(key=analysis._SCHEDULE_KEY, value='{"enabled": false, "at": "03:00", "hours": 6}')
        self.assertEqual(self.tick({}, NIGHT, todo=2), (0, 0, 1))
