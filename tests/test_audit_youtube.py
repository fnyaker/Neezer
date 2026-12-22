# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: what yt-dlp's wording means (checked against yt-dlp 2026.12.6,
``extractor/youtube/_video.py``), the row a download writes back, and the
per-video locks."""

import gc
import os
import queue
import threading
import unittest
import unittest.mock

from neezer.db import Track
from neezer.deezer import youtube as yt

from . import test_youtube as _ty

AGE_GATE = (
    "ERROR: [youtube] abc: Sign in to confirm your age. This video may be inappropriate "
    "for some users. Use --cookies-from-browser or --cookies for the authentication."
)
RATE_LIMITED = (
    "ERROR: [youtube] abc: Video unavailable. This content isn't available, try again later. "
    "The current session has been rate-limited by YouTube for up to an hour. It is recommended "
    "to use `-t sleep` to add a delay between video requests to avoid exceeding the rate limit."
)
BOT_CHECK = "ERROR: [youtube] abc: Sign in to confirm you're not a bot. Use --cookies"


class ClassifyTestCase(unittest.TestCase):
    def setUp(self):
        yt.reset()
        self.addCleanup(yt.reset)

    def _held(self):
        try:
            yt._check_held()
        except yt.YoutubeError:
            return True
        return False

    def test_an_age_gate_is_about_one_video(self):
        err = yt._classify(RuntimeError(AGE_GATE))
        self.assertNotIsInstance(err, yt.YoutubeUnavailable)
        self.assertFalse(self._held(), "one age-restricted video stopped every YouTube play")

    def test_a_rate_limit_is_not_a_verdict_about_the_video(self):
        err = yt._classify(RuntimeError(RATE_LIMITED))
        self.assertNotIsInstance(err, yt.YoutubeUnavailable)
        self.assertTrue(self._held(), "a rate limit must be waited out")

    def test_the_bot_check_still_holds_and_gone_is_still_gone(self):
        self.assertNotIsInstance(yt._classify(RuntimeError(BOT_CHECK)), yt.YoutubeUnavailable)
        self.assertTrue(self._held())
        yt.reset()
        gone = yt._classify(RuntimeError("ERROR: [youtube] x: Video unavailable"))
        self.assertIsInstance(gone, yt.YoutubeUnavailable)
        self.assertFalse(self._held())


class TrackLocksTestCase(unittest.TestCase):
    def test_a_lock_nobody_holds_is_not_kept(self):
        for i in range(200):
            with yt._lock_for(f"video{i:06d}"):
                pass
        gc.collect()
        self.assertLess(len(yt._track_locks), 5)

    def test_the_same_video_gets_the_same_lock_while_held(self):
        a = yt._lock_for("samevideo01")
        self.assertIs(yt._lock_for("samevideo01"), a)


class DownloadWritesBackTestCase(_ty.YoutubeTestCase):
    @unittest.skipUnless(_ty.HAS_FFMPEG, "needs ffmpeg")
    def test_an_edit_made_during_the_download_survives_it(self):
        self._login()
        tid = self._search()[0]["deezer_id"]

        def download(video_id, workdir):
            # The admin corrects the title while the audio is still coming.
            Track.update(title="Corrected", gain=-7.5).where(Track.id == tid).execute()
            out = os.path.join(workdir, f"{video_id}.opus")
            _ty._opus(out, kbps=128)
            return out

        p = unittest.mock.patch.object(yt, "_download", download)
        p.start()
        self.addCleanup(p.stop)
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 200)
        rv.close()
        with self.app.app_context():
            row = Track.get_by_id(tid)
            self.assertTrue(os.path.isfile(row.path))
            self.assertEqual(row.title, "Corrected")
            self.assertAlmostEqual(row.gain, -7.5)


class ForegroundSlotTestCase(_ty.YoutubeTestCase):
    """Two downloads at once, and the background may hold only one of them: a
    title tapped while the server fetches others starts at once."""

    WAIT = 15

    def setUp(self):
        super().setUp()
        self._login()
        self.gate = threading.Event()
        self.started = queue.Queue()
        self.addCleanup(self.gate.set)

        def download(video_id, workdir):
            self.started.put(video_id)
            self.gate.wait(self.WAIT)
            raise yt.YoutubeError("the test ends here")

        p = unittest.mock.patch.object(yt, "_download", download)
        p.start()
        self.addCleanup(p.stop)
        self.threads = []

    def _go(self, work, *args, **kwargs):
        def run():
            with self.app.app_context():
                try:
                    work(*args, **kwargs)
                except yt.YoutubeError:
                    pass

        thread = threading.Thread(target=run)
        thread.start()
        self.threads.append(thread)

    def _end(self):
        self.gate.set()
        for thread in self.threads:
            thread.join(self.WAIT)

    def _started(self, timeout):
        try:
            return self.started.get(timeout=timeout)
        except queue.Empty:
            return None

    def _row(self):
        tid = self._search()[0]["deezer_id"]
        with self.app.app_context():
            return yt.upsert_track(yt.recall(tid, None), self.archive)

    def test_a_tap_starts_while_two_background_downloads_are_asked_for(self):
        track = self._row()
        for vid in ("backgrou001", "backgrou002"):
            self._go(yt.download_audio, vid, self.archive)
        self.assertIsNotNone(self._started(self.WAIT))
        self.assertIsNone(self._started(0.5), "both slots went to the background")
        self._go(yt.ensure_archived, track, self.archive)
        self.assertEqual(self._started(3), track.youtube_id)
        self._end()

    def test_a_tap_on_a_title_whose_background_turn_has_not_come(self):
        track = self._row()
        self._go(yt.download_audio, "backgrou001", self.archive)
        self.assertEqual(self._started(self.WAIT), "backgrou001")
        self._go(yt.ensure_archived, track, self.archive, background=True)
        self.assertIsNone(self._started(0.5))
        self._go(yt.ensure_archived, track, self.archive)
        self.assertEqual(self._started(3), track.youtube_id)
        self._end()


# Only the tests above run here: the inherited ones already ran in test_youtube.
for _name in dir(_ty.YoutubeTestCase):
    if _name.startswith("test_"):
        setattr(DownloadWritesBackTestCase, _name, None)
        setattr(ForegroundSlotTestCase, _name, None)
del _name

if __name__ == "__main__":
    unittest.main()
