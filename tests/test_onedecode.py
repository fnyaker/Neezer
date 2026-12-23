# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""One ffmpeg for the low band, the beats and the embedding: the same bytes as
their three separate decodes, and those decodes again whenever it cannot."""

import importlib.util
import os
import shutil
import subprocess
import tempfile
import threading
import unittest
from unittest import mock

from neezer.deezer import analysis, beats, embedding, onedecode

HAVE = bool(shutil.which("ffmpeg")) and importlib.util.find_spec("numpy") is not None
if not shutil.which("ffmpeg") and os.environ.get("NS_REQUIRE_FFMPEG") == "1":
    raise RuntimeError("NS_REQUIRE_FFMPEG=1 but ffmpeg is not on PATH")
KICK = "0.7*sin(2*PI*55*t)*exp(-9*mod(t\\,0.4))"
DRONE = "0.3*sin(2*PI*55*t)+0.1*sin(2*PI*441*t)"


@unittest.skipUnless(HAVE and os.name == "posix", "needs numpy, ffmpeg and POSIX pipes")
class OneDecodeTestCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)

    def file(self, name, expr=KICK, rate=44100, seconds=20, *options):
        path = os.path.join(self.dir, name)
        subprocess.run(
            ["ffmpeg", "-v", "error", "-nostdin", "-y", "-f", "lavfi", "-i",
             f"aevalsrc='{expr}|0.2*random(0)+{expr}':s={rate}:d={seconds}",
             *options, path],
            check=True, timeout=120,
        )
        return path

    def assertSameSignals(self, path):
        decoded = onedecode.measure(path)
        self.assertIsNotNone(decoded, path)
        self.assertEqual(decoded.low, analysis._low_band(path))
        self.assertEqual(
            decoded.samples.tobytes(), embedding._decode(path).tobytes()
        )
        own = beats.detection_function(beats._decode(path))
        for shared, alone in zip(decoded.detected(), own, strict=True):
            self.assertEqual(shared.tobytes(), alone.tobytes())

    def test_the_three_signals_are_the_bytes_of_the_separate_decodes(self):
        for args in (
            ("a.flac",),
            ("b.flac", KICK, 48000, 20, "-ac", "1"),
            ("c.flac", KICK, 96000, 12, "-sample_fmt", "s32"),
            ("d.mp3", KICK, 44100, 20, "-b:a", "128k"),
            ("e.opus", KICK, 48000, 20),
        ):
            with self.subTest(file=args[0]):
                self.assertSameSignals(self.file(*args))

    def test_a_file_cut_short_gives_what_the_separate_decodes_give(self):
        path = self.file("cut.flac")
        os.truncate(path, os.path.getsize(path) * 2 // 3)
        self.assertSameSignals(path)

    def test_a_file_past_the_hold_is_analysed_as_it_comes(self):
        with mock.patch.object(onedecode, "HOLD", 300_000):
            self.assertSameSignals(self.file("long.flac"))

    def test_one_ffmpeg_and_the_same_tempo(self):
        path = self.file("k.flac", seconds=40)
        alone = analysis._measure_tempo(path)
        started = []
        real = subprocess.Popen.__init__

        def init(this, args, *a, **k):
            started.append(args)
            real(this, args, *a, **k)

        with mock.patch.object(subprocess.Popen, "__init__", init):
            decoded = onedecode.measure(path)
            self.assertEqual(analysis._measure_tempo(path, decoded), alone)
        self.assertEqual(len(started), 1)
        self.assertAlmostEqual(alone[0], 150, delta=0.5)

    def test_nothing_looks_for_beats_where_nothing_strikes(self):
        path = self.file("drone.flac", DRONE.replace("|", "+"))
        with mock.patch.object(
            beats, "detection_function", side_effect=AssertionError
        ):
            decoded = onedecode.measure(path, samples=False)
            self.assertIsNone(decoded.samples)
            self.assertEqual(
                analysis._measure_tempo(path, decoded), (None, 0.0, 0.0)
            )

    def test_what_it_cannot_decode_is_left_to_each_measure(self):
        junk = os.path.join(self.dir, "junk.flac")
        with open(junk, "wb") as fp:
            fp.write(b"not audio" * 999)
        self.assertIsNone(onedecode.measure(junk))
        with self.assertRaisesRegex(RuntimeError, "ffmpeg exited"):
            analysis._measure_tempo(junk, onedecode.measure(junk))
        good = self.file("good.flac")
        with mock.patch.object(subprocess, "Popen", side_effect=OSError):
            self.assertIsNone(onedecode.measure(good))

    @unittest.skipUnless(os.path.isdir("/proc/self/fd"), "needs /proc")
    def test_an_ffmpeg_that_hangs_or_a_failed_pass_leaves_nothing_behind(self):
        good = self.file("good.flac", seconds=60)
        before = len(os.listdir("/proc/self/fd")), threading.active_count()
        with mock.patch.object(onedecode, "HOLD", 1), mock.patch.object(
            beats, "detection_function", side_effect=ValueError
        ):
            self.assertIsNone(onedecode.measure(good))
        with mock.patch.object(analysis, "FFMPEG_TIMEOUT", 0):
            onedecode.measure(good)
        timers = [t for t in threading.enumerate() if isinstance(t, threading.Timer)]
        for timer in timers:
            timer.join(20)
        self.assertEqual(
            (len(os.listdir("/proc/self/fd")), threading.active_count()), before
        )


if __name__ == "__main__":
    unittest.main()
