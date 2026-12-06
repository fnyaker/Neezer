# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A cold first play through ``/api/stream`` is foreground work.

``workload.foreground()`` is what makes the download workers, the imports and
the sweeps stand down (``quiet_wait``). Only Subsonic's route entered it: a
first play from the web or the native player raced the bulk archive for the
link. These tests pin, with ``foreground_busy()`` read at each step:

* a cold Deezer track is marked from the fetch until the body is CLOSED, as
  FLAC and through the live Opus transcode, and on every refusal it is given
  back;
* a cold podcast episode, live or archived first, the same;
* a request nobody is looking at (``X-NS-Background``) and the head preload
  mark nothing;
* without ffmpeg, the episode transcode, a seek and the head say so (503
  ``ffmpeg-missing``) instead of dying inside the body.
"""

import unittest
import os
import shutil
from unittest import mock

from neezer import webui
from neezer.db import PodcastChannel, PodcastEpisode, User
from neezer.deezer import archive, workload

from .test_detach_a import _AppCase

BG = {"X-NS-Background": "1"}


class ColdPlayIsForegroundTestCase(_AppCase):
    def setUp(self):
        super().setUp()
        self.assertFalse(workload.foreground_busy())
        self.seen = []

    def tearDown(self):
        try:
            self.assertFalse(workload.foreground_busy(), "a foreground mark leaked")
        finally:
            super().tearDown()

    def _live(self, chunks=3, fail=None):
        def live(provider, track, on_abort=None):
            if fail is not None:
                raise fail

            def gen():
                for _ in range(chunks):
                    self.seen.append(workload.foreground_busy())
                    yield b"\0" * 2048

            return "audio/flac", gen()

        return mock.patch.object(archive, "open_live_stream", live)

    def test_a_cold_track_is_marked_until_its_body_is_sent(self):
        with self._live():
            rv = self.client.get("/api/stream/1", buffered=False)
            self.assertEqual(rv.status_code, 200)
            self.assertTrue(workload.foreground_busy(), "marked before the body is read")
            body = b"".join(rv.response)
            # Read to its last block: nobody is waiting any more.
            self.assertFalse(workload.foreground_busy())
            rv.close()
        self.assertEqual(len(body), 3 * 2048)
        self.assertEqual(self.seen, [True, True, True])
        self.assertFalse(workload.foreground_busy())

    def test_a_response_nobody_reads_or_closes_gives_the_mark_back(self):
        """A dropped response (a test client that only looks at the status)
        must not leave every sweep waiting for good."""
        with self._live():
            rv = self.client.get("/api/stream/1", buffered=False)
            self.assertTrue(workload.foreground_busy())
            del rv
        import gc

        gc.collect()
        self.assertFalse(workload.foreground_busy())

    def test_a_listener_who_leaves_gives_the_mark_back(self):
        with self._live(chunks=50):
            rv = self.client.get("/api/stream/1", buffered=False)
            next(iter(rv.response))
            self.assertTrue(workload.foreground_busy())
            rv.close()
        self.assertFalse(workload.foreground_busy())

    def test_a_refused_cold_play_gives_the_mark_back(self):
        with self._live(fail=RuntimeError("the CDN said no")):
            rv = self.client.get("/api/stream/1")
        self.assertEqual(rv.status_code, 502)
        self.assertFalse(workload.foreground_busy())
        with mock.patch.object(archive, "import_track", side_effect=RuntimeError("down")):
            rv = self.client.get("/api/stream/2")
        self.assertEqual(rv.status_code, 502)
        self.assertFalse(workload.foreground_busy())

    def test_a_prefetch_marks_nothing(self):
        with self._live():
            rv = self.client.get("/api/stream/1", headers=BG)
            self.assertEqual(rv.status_code, 503)
            rv = self.client.get("/api/stream/1?bg=1")
            self.assertEqual(rv.status_code, 503)
            rv = self.client.get("/api/stream/1/head", headers=BG)
            self.assertEqual(rv.status_code, 503)
        self.assertEqual(self.seen, [], "a prefetch never opens the live stream")
        self.assertFalse(workload.foreground_busy())

    def test_an_archived_track_marks_nothing(self):
        track = self.make_track("1")
        os.makedirs(os.path.dirname(track.path), exist_ok=True)
        shutil.copy(
            os.path.join(os.path.dirname(__file__), "assets", "formats", "silence.flac"),
            track.path,
        )
        rv = self.client.get("/api/stream/1", buffered=False)
        self.assertEqual(rv.status_code, 200)
        self.assertFalse(workload.foreground_busy())
        rv.close()

    # -- podcast episodes -------------------------------------------------

    def _episode(self):
        channel = PodcastChannel.create(
            user=User.get(User.name == "alice"), url="https://example.org/feed", title="Show"
        )
        return PodcastEpisode.create(
            channel=channel, title="Ep", stream_url="https://example.org/ep.mp3", duration=60
        )

    def test_a_cold_episode_is_marked_while_it_streams(self):
        episode = self._episode()

        def live(provider, ep, on_abort=None):
            def gen():
                self.seen.append(workload.foreground_busy())
                yield b"\0" * 1024

            return "audio/mpeg", gen()

        with mock.patch.object(archive, "open_live_episode_stream", live):
            rv = self.client.get(f"/api/stream/{episode.id}", buffered=False)
            self.assertEqual(rv.status_code, 200)
            b"".join(rv.response)
            rv.close()
        self.assertEqual(self.seen, [True])
        self.assertFalse(workload.foreground_busy())

    @unittest.skipUnless(shutil.which("ffmpeg"), "a transcode without ffmpeg is refused before the fetch")
    def test_an_episode_archived_for_a_transcode_is_marked_while_it_is_fetched(self):
        episode = self._episode()

        def fetch(provider, ep):
            self.seen.append(workload.foreground_busy())
            raise RuntimeError("host down")

        with mock.patch.object(archive, "ensure_episode_archived", fetch):
            rv = self.client.get(f"/api/stream/{episode.id}?q=OPUS_64")
            self.assertEqual(rv.status_code, 502)
            self.assertFalse(workload.foreground_busy())
            # The same path taken by nobody marks nothing.
            rv = self.client.get(f"/api/stream/{episode.id}?q=OPUS_64", headers=BG)
            self.assertEqual(rv.status_code, 502)
        self.assertEqual(self.seen, [True, False])


class NoFfmpegSaysSoTestCase(_AppCase):
    def _archived(self, sng_id="1"):
        track = self.make_track(sng_id)
        os.makedirs(os.path.dirname(track.path), exist_ok=True)
        shutil.copy(
            os.path.join(os.path.dirname(__file__), "assets", "formats", "silence.flac"),
            track.path,
        )
        return track

    def _refused(self, rv):
        self.assertEqual(rv.status_code, 503, rv.get_data()[:80])
        self.assertEqual(rv.get_json()["code"], "ffmpeg-missing")

    def test_the_episode_paths_and_the_head_name_the_cause(self):
        track = self._archived()
        channel = PodcastChannel.create(
            user=User.get(User.name == "alice"), url="https://example.org/feed", title="Show"
        )
        episode = PodcastEpisode.create(
            channel=channel, title="Ep", stream_url="https://example.org/ep.mp3",
            duration=60, path=track.path, status="completed",
        )
        cold = PodcastEpisode.create(
            channel=channel, title="Cold", stream_url="https://example.org/c.mp3", duration=60
        )
        fetched = []
        with mock.patch.object(webui, "_ffmpeg_missing", return_value=True), mock.patch.object(
            archive, "ensure_episode_archived", lambda *a: fetched.append(a)
        ):
            self._refused(self.client.get(f"/api/stream/{episode.id}?q=OPUS_64"))
            self._refused(self.client.get(f"/api/stream/{episode.id}?start=5"))
            self._refused(self.client.get(f"/api/stream/{cold.id}?q=OPUS_64"))
            self._refused(self.client.get("/api/stream/1/head"))
            # The file as it is needs no ffmpeg.
            rv = self.client.get(f"/api/stream/{episode.id}")
            self.assertEqual(rv.status_code, 200)
            rv.close()
        self.assertEqual(fetched, [], "no fetch for a transcode that cannot run")
