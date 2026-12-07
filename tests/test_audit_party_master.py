# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The exact-seek copy a party makes of an MP3 is background work.

It was encoded at full speed (no renice), held whole in memory before it was
written (256 kbit/s: ~115 MB an hour of podcast), and when ffmpeg failed the
next guest poll — every two seconds — started the whole encode again, for as
long as the party stayed on that title.
"""

import os
import subprocess
import threading
import unittest
from unittest import mock

from neezer.webui import party as P

from . import test_party as _tp

NEED_FFMPEG = os.environ.get("NS_REQUIRE_FFMPEG") == "1"


class PartyMasterTestCase(_tp.PartyTestCase):
    def setUp(self):
        super().setUp()
        P._masters_failed.clear()
        self.addCleanup(P._masters_failed.clear)
        # The worker stays a real thread; the test waits for its END (an
        # event, not a clock) before it reads what it left.
        self.built = threading.Event()
        real = P._build_master

        def build(*args):
            try:
                real(*args)
            finally:
                self.built.set()

        patcher = mock.patch.object(P, "_build_master", build)
        patcher.start()
        self.addCleanup(patcher.stop)

    def _first_poll(self, pid, track):
        rv = self.guest.get(f"/api/party/{pid}/chunk/{track.id}/0")
        self.assertTrue(self.built.wait(120), "the copy's worker never ended")
        return rv

    def _mp3_party(self, write):
        pid = self._start()
        track = self._track(name="song.mp3", seconds=12.0, write=write)
        self.assertEqual(self._publish(pid, track).status_code, 200)
        return pid, track

    def test_a_copy_that_cannot_be_made_is_tried_once_not_every_poll(self):
        pid, track = self._mp3_party(write=False)
        runs = []

        def failing(cmd, **kw):
            runs.append(kw.get("stdout"))
            raise subprocess.CalledProcessError(1, cmd)

        with mock.patch.object(P.subprocess, "run", failing):
            codes = [self._first_poll(pid, track).status_code] + [
                self.guest.get(f"/api/party/{pid}/chunk/{track.id}/{k}").status_code
                for k in (0, 1, 0, 2, 0)
            ]
        # The first poll starts it ("preparing"); the five after it are told
        # there is nothing to wait for, and start nothing.
        self.assertEqual(codes, [503, 404, 404, 404, 404, 404])
        self.assertEqual(len(runs), 1)
        # ...and its output went to a file, not to a pipe read into memory.
        self.assertIsNot(runs[0], subprocess.PIPE)
        self.assertTrue(hasattr(runs[0], "fileno"))
        # Nothing truncated was published.
        self.assertFalse(
            [k for k in self.app.transcode_cache._files if k.startswith("partysrc-")]
        )

    def test_the_encode_is_reniced(self):
        pid, track = self._mp3_party(write=False)
        from neezer.deezer import workload

        def failing(cmd, **kw):
            raise subprocess.CalledProcessError(1, cmd)

        with mock.patch.object(P.subprocess, "run", failing), \
                mock.patch.object(workload, "renice") as renice:
            self._first_poll(pid, track)
        self.assertEqual(renice.call_count, 1)

    @unittest.skipUnless(_tp.HAVE_FFMPEG or NEED_FFMPEG, "needs ffmpeg")
    def test_a_real_mp3_gets_its_copy_and_its_chunks(self):
        pid, track = self._mp3_party(write=True)
        first = self._first_poll(pid, track)
        self.assertEqual(first.status_code, 503)
        cache = self.app.transcode_cache
        masters = [k for k in cache._files if k.startswith("partysrc-")]
        self.assertEqual(len(masters), 1)
        # 12 s at 256 kbit/s is ~380 kB: a real, whole Ogg, not a stub.
        self.assertGreater(cache._files[masters[0]].size, 100_000)
        with open(cache.get(masters[0]), "rb") as fh:
            self.assertEqual(fh.read(4), b"OggS")
        again = self.guest.get(f"/api/party/{pid}/chunk/{track.id}/0")
        self.assertEqual(again.status_code, 200)
        self.assertGreater(len(again.data), 1000)


for _name in dir(_tp.PartyTestCase):
    if _name.startswith("test"):
        setattr(PartyMasterTestCase, _name, None)
