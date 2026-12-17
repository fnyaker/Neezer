# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the AGPLv3 license.

"""A file the server holds at LESS than the quality asked is served as it is.

Asking for Opus 320 of a 128 kbit/s import must never re-encode it upwards (a
bigger file with nothing more in it, and a transcode the phone waits for): only
a quality BELOW the file's own is worth an encode. The audio is a real MP3 and
the checks are on the bytes, like the YouTube equivalent in ``test_youtube``.
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from io import BytesIO

from neezer.db import Track

from .test_detach_a import _AppCase

FFMPEG = shutil.which("ffmpeg")


class ServedAsIsTestCase(_AppCase):
    def setUp(self):
        if not FFMPEG:
            if os.environ.get("NS_REQUIRE_FFMPEG") == "1":
                raise RuntimeError("NS_REQUIRE_FFMPEG=1 but ffmpeg is not on PATH")
            raise unittest.SkipTest("ffmpeg not installed")
        super().setUp()
        work = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, work, True)
        source = os.path.join(work, "song.mp3")
        subprocess.run(
            [
                FFMPEG, "-v", "0", "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
                "-metadata", "title=Imported", "-metadata", "artist=Me",
                "-c:a", "libmp3lame", "-b:a", "128k", source, "-y",
            ],
            check=True,
        )
        with open(source, "rb") as fh:
            self.original = fh.read()
        rv = self.client.post(
            "/api/upload",
            data={"files": (BytesIO(self.original), "song.mp3")},
            content_type="multipart/form-data",
        )
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        self.track = Track.get(Track.title == "Imported")
        self.assertIsNone(self.track.deezer_id)
        with open(self.track.path, "rb") as fh:
            self.stored = fh.read()

    def _stream(self, q, **kwargs):
        rv = self.client.get(f"/api/stream/{self.track.id}", query_string={"q": q}, **kwargs)
        body = rv.get_data()
        rv.close()
        return rv, body

    def test_a_lossy_import_is_served_as_it_is_for_a_higher_quality(self):
        self.assertTrue(100 <= int(self.track.bitrate or 0) <= 140, self.track.bitrate)
        for q in ("OPUS_320", "OPUS_128"):
            for headers in ({}, {"X-NS-Background": "1", "X-NS-Download": "1"}):
                rv, body = self._stream(q, headers=headers)
                self.assertEqual(rv.status_code, 200, (q, headers))
                self.assertEqual(body, self.stored, (q, headers))
                self.assertEqual(rv.headers["Accept-Ranges"], "bytes")
                self.assertEqual(rv.headers["X-NS-Source-Bitrate"], str(self.track.bitrate))

    def test_only_a_lower_quality_is_encoded(self):
        rv, body = self._stream("OPUS_64")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(body[:4], b"OggS")
        self.assertLess(len(body), len(self.stored))
        self.assertNotIn("X-NS-Source-Bitrate", rv.headers)
