# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The enrichment catch-up across a restart, the cover it saves, and the
jukebox player that cannot start — the cases an audit found."""

import json
import threading
import time
from unittest import mock

from flask import Flask

from neezer import jukebox
from neezer.db import Meta, Track
from neezer.enrich import backfill, queue as enrich_queue

from .test_lan_crypto import LanDatabaseCase


class _BackfillCase(LanDatabaseCase):
    def setUp(self):
        super().setUp()
        self.app = Flask(__name__)
        self.tracks = self.make_tracks(4)
        Track.update(last_modification=1).execute()
        backfill._live = None
        patcher = mock.patch("neezer.deezer.workload.quiet_wait")
        patcher.start()
        self.addCleanup(patcher.stop)

    def checkpoint(self, force):
        first = min(str(t.id) for t in self.tracks)
        Meta.create(
            key=backfill.CURSOR_KEY,
            value=json.dumps({"after": first, "force": force, "at": time.time()}),
        )

    def join(self, job=None):
        with backfill._live_lock:
            live = backfill._live
        if live is not None:
            live[1].join(20)
            self.assertFalse(live[1].is_alive(), "the catch-up never ended")


class ResumeTestCase(_BackfillCase):
    def test_a_forced_run_cut_by_a_restart_is_finished_forced_by_the_night(self):
        self.checkpoint(force=True)
        seen = []
        entered, release = threading.Event(), threading.Event()

        def enrich(track, force=False, **_):
            seen.append((str(track.id), force))
            entered.set()
            release.wait(20)
            return "done", "isrc", None

        with mock.patch.object(enrich_queue, "enrich_track", enrich):
            job = backfill.make_nightly_job(None)
            backfill.start(self.app, job)
            self.assertTrue(entered.wait(20), "the resumed job never worked a track")
            # What the status route must be able to show: the job in flight.
            self.assertIs(backfill.current(), job)
            release.set()
            self.join()
        self.assertTrue(job.force)
        # It went on AFTER the checkpoint: three tracks, not four.
        self.assertEqual(len(seen), 3)
        self.assertTrue(all(force for _id, force in seen))
        self.assertIsNone(backfill.current())
        self.assertIsNone(Meta.get_or_none(Meta.key == backfill.CURSOR_KEY))

    def test_a_night_asks_only_what_is_due(self):
        from datetime import timedelta

        from neezer.db import TrackEnrichment, now

        never, fresh_error, old_error, done = self.tracks
        for track, status, age in (
            (fresh_error, "error", timedelta(hours=2)),
            (old_error, "error", timedelta(days=2)),
            (done, "done", timedelta(days=400)),
        ):
            TrackEnrichment.create(track=track, status=status, method="isrc", tried=now() - age)
        seen = []
        with mock.patch.object(
            enrich_queue, "enrich_track",
            lambda track, force=False: (seen.append(track.id), ("done", "isrc", None))[1],
        ):
            job = backfill.make_nightly_job(None)
            self.assertEqual(job.snapshot()["total"], 2)
            job.run()
        self.assertEqual(set(seen), {never.id, old_error.id})
        TrackEnrichment.delete().execute()
        for track in self.tracks:
            TrackEnrichment.create(track=track, status="done", method="isrc")
        self.assertIsNone(backfill.make_nightly_job(None))

    def test_an_unreachable_musicbrainz_ends_the_night_not_the_library(self):
        self.make_tracks(26)
        Track.update(last_modification=1).execute()
        asked = []
        with mock.patch.object(
            enrich_queue, "enrich_track",
            lambda track, force=False: (asked.append(track.id), ("error", "isrc", "down"))[1],
        ):
            backfill.make_nightly_job(None).run()
        self.assertEqual(len(asked), backfill.UNREACHABLE_STREAK)

    def test_a_second_job_takes_over_instead_of_walking_beside_the_first(self):
        """The button pressed while the night's job is in flight. Counted: how
        many jobs are inside a track at once, and how often each track is
        asked."""
        inside, peak, asked = [0], [0], []
        lock = threading.Lock()
        entered, release = threading.Event(), threading.Event()

        def enrich(track, force=False, **_):
            with lock:
                inside[0] += 1
                peak[0] = max(peak[0], inside[0])
                asked.append(str(track.id))
            entered.set()
            release.wait(20)
            with lock:
                inside[0] -= 1
            return "done", "isrc", None

        with mock.patch.object(enrich_queue, "enrich_track", enrich):
            first = backfill.make_job()
            first.page_size = 2
            backfill.start(self.app, first)
            self.assertTrue(entered.wait(20))
            second = backfill.make_job()
            second.page_size = 2
            backfill.start(self.app, second)
            self.assertIs(backfill.current(), second)
            release.set()
            self.join()
        self.assertEqual(peak[0], 1)
        self.assertEqual(sorted(asked), sorted(str(t.id) for t in self.tracks))
        self.assertEqual(first.snapshot()["done"], 1)  # stopped at its row's end
        self.assertEqual(second.snapshot()["done"], 3)
        self.assertTrue(second.snapshot()["finished"])


class CoverSaveTestCase(LanDatabaseCase):
    def test_the_cover_flag_keeps_what_was_written_during_the_enrichment(self):
        track = self.make_tracks(1)[0]
        stale = Track.get(Track.id == track.id)
        Track.update(title="Renommé pendant").where(Track.id == track.id).execute()
        with mock.patch.object(enrich_queue.cover, "wanted", return_value=True), mock.patch.object(
            enrich_queue.cover, "front", return_value=b"jpeg"
        ), mock.patch("neezer.deezer.library.save_album_cover", return_value=True):
            enrich_queue._cover(stale, {"release": "mbid"}, None)
        row = Track.get(Track.id == track.id)
        self.assertTrue(row.has_art)
        self.assertEqual(row.title, "Renommé pendant")


class JukeboxTestCase(LanDatabaseCase):
    def test_a_player_that_cannot_start_ends_the_queue_instead_of_looping(self):
        tracks = self.make_tracks(3)
        box = jukebox.Jukebox("lecteur-absent %path")
        box.add(*[t.id for t in tracks])
        with mock.patch.object(jukebox, "Popen", side_effect=OSError("absent")) as popen, mock.patch.object(
            jukebox.logger, "exception"
        ):
            box.start()
            thread = box._Jukebox__thread
            thread.join(5)
            alive = thread.is_alive()
            box.terminate()
        self.assertFalse(alive, "the thread kept asking for a player that cannot start")
        self.assertEqual(popen.call_count, 3)  # each entry once
        self.assertEqual(box.position, 0)

    def test_stopping_before_anything_started_does_not_crash_the_thread(self):
        tracks = self.make_tracks(1)
        box = jukebox.Jukebox("lecteur %path")
        box.add(tracks[0].id)
        errors = []
        threading.excepthook, old = (lambda args: errors.append(args)), threading.excepthook
        try:
            proc = mock.Mock()
            proc.poll.return_value = None
            with mock.patch.object(jukebox, "Popen", return_value=proc):
                box.start()
                box._Jukebox__skip.set()
                box.clear()  # the queue emptied under the player
                box._Jukebox__thread.join(5)
                box.terminate()
        finally:
            threading.excepthook = old
        self.assertEqual(errors, [])
        self.assertFalse(box.playing)
