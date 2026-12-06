# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The share sheet's files (``neezer/webui/share.py``), one class per finding.

* ``FailedCutTestCase`` — an ffmpeg run that fails, or that the deadline kills,
  is never published in the cache as the finished file (it was: 0 bytes, then
  served on every later request).
* ``WholeFileTestCase`` — "the whole file" is the whole file, whatever length
  the row announces (it was cut at ``duration + 5`` s).
* ``MissingFileTestCase`` — a row whose file is gone answers 404, not a 500
  and not an empty download; a ``read`` remote session never makes the server
  archive a title.
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

from neezer.cache import Cache
from neezer.db import Track
from neezer.deezer import archive
from neezer.webui import remote as R
from neezer.webui import share

from .test_detach_a import _AppCase

_NEEDS_FFMPEG = unittest.skipUnless(
    shutil.which("ffmpeg") or os.environ.get("NS_REQUIRE_FFMPEG") == "1",
    "ffmpeg is required to cut a real file",
)


def _tone(path, seconds):
    subprocess.run(  # a real file: the cut must be measured on real audio
        [
            "ffmpeg", "-v", "0", "-f", "lavfi", "-i",
            f"sine=frequency=440:duration={seconds}", "-ac", "2", "-y", path,
        ],
        check=True,
        timeout=60,
    )


def _duration(path):
    import mutagen

    return mutagen.File(path).info.length


@_NEEDS_FFMPEG
class FailedCutTestCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.cache = Cache(os.path.join(self.dir, "cache"), 10**8)

    def tearDown(self):
        shutil.rmtree(self.dir, ignore_errors=True)

    def _publish(self, key, path, length=10):
        for _ in self.cache.set_generated(
            key, lambda: share._clip_generator(path, 0, length, share._FORMATS["mp3"][0])
        ):
            pass

    def test_a_failed_run_is_never_published(self):
        bad = os.path.join(self.dir, "bad.flac")
        with open(bad, "wb") as fh:
            fh.write(b"not audio at all" * 100)
        with self.assertRaises(share.CutFailed):
            self._publish("share-x-full.mp3", bad)
        self.assertFalse(self.cache.has("share-x-full.mp3"))
        # Nothing is left behind either: the partial is removed with the failure.
        self.assertEqual([n for n in os.listdir(self.cache._cache_dir) if n.endswith(".part")], [])

    def test_a_run_the_deadline_killed_is_never_published(self):
        good = os.path.join(self.dir, "good.flac")
        _tone(good, 3)
        with mock.patch.object(share, "FFMPEG_TIMEOUT", -1):
            with self.assertRaises(share.CutFailed):
                self._publish("share-y-full.mp3", good)
        self.assertFalse(self.cache.has("share-y-full.mp3"))

    def test_a_good_run_is_published(self):
        good = os.path.join(self.dir, "good.flac")
        _tone(good, 3)
        self._publish("share-z-full.mp3", good)
        self.assertTrue(self.cache.has("share-z-full.mp3"))
        self.assertGreater(os.path.getsize(self.cache.get("share-z-full.mp3")), 1000)


class _WithFile(_AppCase):
    def archived(self, sng_id, seconds=None):
        t = self.make_track(sng_id)
        os.makedirs(os.path.dirname(t.path), exist_ok=True)
        if seconds:
            _tone(t.path, seconds)
        Track.update(last_modification=1700000000).where(Track.id == t.id).execute()
        return t


@_NEEDS_FFMPEG
class WholeFileTestCase(_WithFile):
    def test_the_whole_file_is_not_cut_at_the_announced_length(self):
        t = self.archived("7", seconds=9)
        # The catalogue says 1 s; the file holds 9. The old cut kept 1 + 5 = 6 s.
        Track.update(duration=1).where(Track.id == t.id).execute()
        r = self.client.get(f"/api/share/file/{t.id}?fmt=mp3")
        self.assertEqual(r.status_code, 200, r.get_data()[:200])
        out = os.path.join(self._dir, "whole.mp3")
        with open(out, "wb") as fh:
            fh.write(r.get_data())
        self.assertAlmostEqual(_duration(out), 9.0, delta=0.3)


class MissingFileTestCase(_WithFile):
    def _gone(self, sng_id="9"):
        """A row that names a file nobody can fetch again: no Deezer id."""
        t = self.archived(sng_id)
        Track.update(deezer_id=None).where(Track.id == t.id).execute()
        return t

    def test_a_row_whose_file_is_gone_is_a_404_everywhere(self):
        t = self._gone()
        for url in (
            f"/api/share/file/{t.id}",
            f"/api/share/file/{t.id}?fmt=mp3",
            f"/api/share/clip/{t.id}?start=0&end=5&fmt=mp3",
            f"/api/share/waveform/{t.id}",
        ):
            r = self.client.get(url)
            self.assertEqual(r.status_code, 404, url)
        self.assertFalse(self.app.transcode_cache.has(f"share-{t.id}-full.mp3"))

    def test_a_read_controller_never_makes_the_server_archive(self):
        R._reset_for_tests()
        t = self.make_track("11")  # a Deezer row, not on disk
        link = self.client.post(
            "/api/remote/links", json={"level": "read", "device": "livingroom-pc-0001"}
        ).get_json()["link"]
        controller = self.app.test_client()
        self.assertEqual(
            controller.post("/api/remote/claim", json={"token": link["token"]}).status_code, 200
        )
        with mock.patch.object(archive, "ensure_archived") as fetch, mock.patch.object(
            archive, "import_track"
        ) as imported:
            r = controller.get(f"/api/share/waveform/{t.deezer_id}")
            self.assertEqual(r.status_code, 409, r.get_json())
            # A title the library has never seen is not imported for it either.
            r = controller.get("/api/share/waveform/424242")
            self.assertEqual(r.status_code, 409, r.get_json())
        self.assertEqual(fetch.call_count, 0)
        self.assertEqual(imported.call_count, 0)
        R._reset_for_tests()
