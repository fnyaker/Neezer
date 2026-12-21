# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The archive under awkward timing: a download that stops, a row that is old.

Every case forces the interleaving with an event rather than a clock, so the
result is the same on a slow runner.
"""

import os
import shutil
import tempfile
import threading
import types
import unittest
from pathlib import Path
from unittest import mock

from neezer.db import Track
from neezer.deezer import archive, ids, library
from neezer.deezer.provider import DeezerError

from .test_deezer_stream import FLAC, _CdnMixin, encrypt_like_deezer, gw_info
from .testbase import TestBase

CHUNK = b"x" * 1000
CHUNKS = 200


class _SlowProvider:
    """Yields a chunk each time the test lets it."""

    def __init__(self, archive_dir, fail_after=None):
        self.archive_dir = archive_dir
        self.fail_after = fail_after
        self.step = threading.Semaphore(0)
        # Released each time the producer ASKS for a chunk: the n-th ask means
        # it is past everything it does after chunk n-1 (its stop check too).
        self.asks = threading.Semaphore(0)
        self.sent = 0

    def iter_decrypted(self, url, used_id):
        for i in range(CHUNKS):
            self.asks.release()
            if not self.step.acquire(timeout=10):
                return
            if self.fail_after is not None and i >= self.fail_after:
                raise DeezerError("the CDN dropped the connection")
            self.sent += 1
            yield CHUNK

    def track_lock(self, key):
        return threading.Lock()

    def fetch_cover(self, md5):
        return None


class LiveArchiveTimingTestCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        self.track = types.SimpleNamespace(
            path=os.path.join(self.dir, "a.flac"), deezer_id="42"
        )

    def _parts(self):
        return sorted(n for n in os.listdir(self.dir) if n.endswith(".part"))

    def test_a_listener_joining_a_stopping_download_is_refused(self):
        provider = _SlowProvider(self.dir)
        in_abort = threading.Event()
        release = threading.Event()

        def on_abort():
            in_abort.set()
            release.wait(10)

        live = archive._LiveArchive(provider, self.track, "u", "FLAC", {}, "42", on_abort)
        with mock.patch.object(archive, "LIVE_REUSE_SECONDS", 0.0):
            first = live.listen()
            provider.step.release()
            self.assertEqual(next(first), CHUNK)
            # The producer checks « nobody listens » right after writing chunk
            # 1. Leaving before that check stopped it at 1 chunk, not 2 (red
            # on run 50680554094, Python 3.10): wait for its ask for chunk 2.
            self.assertTrue(provider.asks.acquire(timeout=10))
            self.assertTrue(provider.asks.acquire(timeout=10))
            first.close()  # the only listener leaves
            provider.step.release()  # the next chunk is where the producer stops
            self.assertTrue(in_abort.wait(10))
            self.assertTrue(live.stopping)
            # A reload that got hold of this download before it was stopping.
            second = live.listen()
            got = 0
            try:
                with self.assertRaises(DeezerError):
                    for data in second:
                        got += len(data)
            finally:
                release.set()
                live._thread.join(10)
        # Never a short body that ends as if the track were over: 2 of 200
        # chunks were written, none may be served to the late listener.
        self.assertEqual(got, 0)
        self.assertEqual(provider.sent, 2)

    def test_the_part_is_removed_when_the_last_listener_leaves_during_the_abort(self):
        provider = _SlowProvider(self.dir, fail_after=1)
        live = None
        reader = {}

        def on_abort():
            # The listener gives up exactly while the producer is handing the
            # track to the background queue.
            reader["gen"].close()

        live = archive._LiveArchive(provider, self.track, "u", "FLAC", {}, "42", on_abort)
        reader["gen"] = live.listen()
        provider.step.release()
        self.assertEqual(next(reader["gen"]), CHUNK)
        self.assertEqual(len(self._parts()), 1)
        provider.step.release()  # the download fails on its second chunk
        live._thread.join(10)
        self.assertTrue(live.finished)
        self.assertEqual(self._parts(), [])

    def test_a_second_listener_never_finds_the_download_started_without_its_file(self):
        provider = _SlowProvider(self.dir)
        live = archive._LiveArchive(provider, self.track, "u", "FLAC", {}, "42", None)
        outcome = {}
        real_mkdir = Path.mkdir
        racing = []

        def second_listener():
            gen = live.listen()
            try:
                outcome["first"] = next(gen)
            except Exception as exc:
                outcome["error"] = exc
            finally:
                gen.close()

        def mkdir(path, *args, **kwargs):
            # The window: _start is creating the file. Let another listener in.
            if not racing and threading.current_thread() is threading.main_thread():
                t = threading.Thread(target=second_listener, daemon=True)
                racing.append(t)
                t.start()
                t.join(0.5)
            return real_mkdir(path, *args, **kwargs)

        with mock.patch.object(Path, "mkdir", mkdir):
            first = live.listen()
            provider.step.release()
            provider.step.release()
            self.assertTrue(next(first).startswith(CHUNK))
            racing[0].join(10)
        first.close()
        for _ in range(CHUNKS):
            provider.step.release()
        live._thread.join(10)
        self.assertNotIn("error", outcome)
        self.assertTrue(outcome.get("first", b"").startswith(CHUNK))


class StaleRowTestCase(_CdnMixin, TestBase):
    def setUp(self):
        super().setUp()
        self.archive_dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.archive_dir, ignore_errors=True)
        self.provider = self._provider(self.archive_dir)
        self.provider.fetch_cover = lambda md5, size=1000: None
        self.analysed = []
        patcher = mock.patch(
            "neezer.deezer.analysis.queue_analysis",
            lambda track, provider=None: self.analysed.append(track.id),
        )
        patcher.start()
        self.addCleanup(patcher.stop)
        enrich = mock.patch("neezer.enrich.queue.queue_track", lambda *a, **k: None)
        enrich.start()
        self.addCleanup(enrich.stop)
        root = library.get_root_folder(self.archive_dir)
        self.track = library.upsert_track(gw_info("1"), root, "FLAC")
        url = self.cdn.serve("audit-ok", encrypt_like_deezer(FLAC, "1"), "chunked")
        self.provider.resolve = lambda sng_id, quality=None: (url, "FLAC", gw_info("1"), "1")

    def _row(self):
        return Track[ids.track_uuid("1")]

    def test_archiving_an_old_row_keeps_the_plays_recorded_meanwhile(self):
        # The sweep read the row; then somebody listened (a targeted UPDATE, as
        # /api/listen does); then the sweep archives its old copy of the row.
        Track.update(play_count=Track.play_count + 3).where(
            Track.id == self.track.id
        ).execute()
        archive.ensure_archived(self.provider, self.track)
        row = self._row()
        self.assertGreater(row.last_modification, 0)
        self.assertEqual(row.play_count, 3)

    def test_a_file_published_before_a_failed_finalize_is_finished_on_the_next_call(self):
        with mock.patch.object(
            library, "refresh_track_metadata", side_effect=RuntimeError("database is locked")
        ):
            with self.assertRaises(RuntimeError):
                archive.ensure_archived(self.provider, self.track)
        self.assertTrue(os.path.isfile(self.track.path))
        self.assertEqual(self._row().last_modification, 0)
        self.assertEqual(self.analysed, [])

        # Deezer is not asked again: the file is there.
        self.provider.resolve = mock.Mock(side_effect=AssertionError("no Deezer call"))
        archive.ensure_archived(self.provider, self._row())
        row = self._row()
        self.assertGreater(row.last_modification, 0)
        self.assertGreater(row.bitrate, 0)
        self.assertEqual(self.analysed, [row.id])

        # And only once: a finalised row costs nothing more.
        archive.ensure_archived(self.provider, self._row())
        self.assertEqual(self.analysed, [row.id])


if __name__ == "__main__":
    unittest.main()
