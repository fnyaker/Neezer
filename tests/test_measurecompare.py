# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""``neezer-cli deezer measure-verdicts``: run beside a live server, so what is held
here is that it cannot write, gives way, stops, and does notice another verdict."""

import hashlib
import importlib.util
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

from peewee import DatabaseError

from neezer.db import (
    Album, Artist, Folder, Meta, Track, TrackAnalysis, User, db, init_database, now,
    open_read_only, release_database,
)
from neezer.managers.user import UserManager

HAVE = bool(shutil.which("ffmpeg")) and importlib.util.find_spec("numpy") is not None
if not shutil.which("ffmpeg") and os.environ.get("NS_REQUIRE_FFMPEG") == "1":  # pragma: no cover
    raise RuntimeError("NS_REQUIRE_FFMPEG=1 but ffmpeg is not on PATH")

KICK = "0.7*sin(2*PI*55*t)*exp(-9*mod(t\\,0.4))+0.1*random(0)"
FILES = {"un.flac": KICK, "deux.flac": "0.2*sin(2*PI*220*t)+0.01*random(0)", "trois.mp3": KICK}


class _Case(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        self.file = os.path.join(self.dir, "neezer.db")
        self.uri = "sqlite:///" + self.file
        init_database(self.uri)
        self.addCleanup(release_database)

    def reopen(self):
        release_database()
        open_read_only(self.uri)


class ReadOnlyTestCase(_Case):
    def test_the_engine_refuses_every_write(self):
        UserManager.add("alice", "Alic3")
        self.reopen()
        self.assertEqual(User.select().count(), 1)
        for write in (
            lambda: User.update(mail="x").execute(),
            lambda: Meta.create(key="x", value="y"),
            lambda: User.delete().execute(),
            lambda: db.execute_sql("DROP TABLE meta"),
        ):
            with self.assertRaises(DatabaseError):
                write()

    def test_nothing_is_created_and_nothing_migrated(self):
        with self.assertRaisesRegex(RuntimeError, "no database"):
            open_read_only(self.uri + "-absent")
        self.assertFalse(os.path.exists(self.file + "-absent"))
        Meta.update(value="20200101").where(Meta.key == "schema_version").execute()
        release_database()
        with self.assertRaisesRegex(RuntimeError, "20200101"):
            open_read_only(self.uri)


@unittest.skipUnless(HAVE, "needs numpy and ffmpeg")
class CompareTestCase(_Case):
    def setUp(self):
        super().setUp()
        from neezer.deezer import measurecompare

        self.mc = measurecompare
        niced = mock.patch.object(measurecompare.workload, "renice")
        self.renice = niced.start()
        self.addCleanup(niced.stop)
        folder = Folder.create(root=True, name="r", path=self.dir)
        artist = Artist.create(name="Artiste")
        album = Album.create(name="Album", artist=artist)
        for n, (name, expr) in enumerate(FILES.items(), 1):
            path = os.path.join(self.dir, name)
            subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
                            f"aevalsrc='{expr}|{expr}':s=44100:d=12", path], check=True, timeout=60)
            track = Track.create(
                disc=1, number=n, title=name, duration=12, has_art=False, album=album, artist=artist,
                bitrate=1000, path=path, last_modification=1, root_folder=folder, folder=folder,
            )
            TrackAnalysis.create(track=track, version=1, bpm=150.0, bpm_confidence=0.9, data='{"pulse":0.3}')
        self.said = []

    def quiet(self, **kw):
        return self.mc._Quiet(duty=1, max_load=1e9, **kw)

    def compare(self, *args, **kw):
        kw.setdefault("throttle", self.quiet())
        return self.mc.compare(*args, say=self.said.append, **kw)

    def test_the_two_paths_agree_on_lossless_and_nothing_is_written(self):
        def files():
            found = {}
            for name in sorted(os.listdir(self.dir)):
                if not name.endswith(("-shm", "-wal")):
                    with open(os.path.join(self.dir, name), "rb") as fp:
                        found[name] = hashlib.sha256(fp.read()).hexdigest()
            return found

        self.reopen()
        before = files()
        found = self.compare(10, 10)
        release_database()
        self.assertEqual(files(), before)
        self.renice.assert_called_once_with(19)
        lossless, lossy = found[True], found[False]
        self.assertEqual((lossless["titles"], lossless["failed"]), (2, 0), self.said)
        self.assertEqual((lossless["final"], lossless["rules"]), (0, 0), self.said)
        self.assertLessEqual(lossless["gain"], 0.06)
        self.assertLess(lossless["confidence"], 0.02)
        self.assertEqual((lossy["titles"], lossy["failed"]), (1, 0), self.said)

    def test_another_verdict_is_seen_and_said(self):
        real = self.mc.own

        def wrong(path):
            return {**real(path), "flatness": 0.9, "centroid": 15000.0, "rolloff": 20000.0,
                    "entropy": 3.0, "lufs": -30.0, "lra": 25.0}

        with mock.patch.object(self.mc, "own", wrong):
            found = self.compare(2, 0)
        self.assertEqual((found[True]["titles"], found[True]["final"]), (2, 2), self.said)
        self.assertGreater(found[True]["gain"], 5)
        self.assertTrue(any("VERDICT: un.flac" in line for line in self.said), self.said)

    def test_a_broken_file_is_counted_and_does_not_stop_the_rest(self):
        with open(os.path.join(self.dir, "un.flac"), "wb") as fp:
            fp.write(b"not audio")
        found = self.compare(2, 0)
        self.assertEqual((found[True]["titles"], found[True]["failed"]), (1, 1), self.said)

    def test_it_waits_while_somebody_listens_and_stops_at_its_deadline(self):
        UserManager.add("alice", "Alic3")
        User.update(last_play_date=now()).execute()
        waits = []
        throttle = self.quiet(sleep=waits.append, stop=lambda: len(waits) >= 3)
        with mock.patch.object(self.mc, "both", side_effect=AssertionError("measured")):
            found = self.compare(2, 2, throttle=throttle)
        self.assertEqual(len(waits), 3)
        self.assertEqual(found[True]["titles"] + found[True]["failed"], 0)
        self.assertTrue(any("Out of time" in line for line in self.said))

    def test_the_command_as_the_owner_types_it(self):
        release_database()
        conf = os.path.join(self.dir, "neezer.conf")
        with open(conf, "w") as fp:
            fp.write(f"[base]\ndatabase_uri = {self.uri}\n")
        run = subprocess.run(
            [sys.executable, "-m", "neezer.cli", "deezer", "measure-verdicts",
             "--titles", "1", "--lossy", "0", "--minutes", "0.1"],
            env={**os.environ, "NEEZER_CONFIG": conf}, capture_output=True, text=True, timeout=300,
        )
        self.assertIn("1 titles, 0.1 minutes at most. Nothing is stored.", run.stdout, run.stderr)
        self.assertIn("Lossless:", run.stdout, run.stderr)


if __name__ == "__main__":
    unittest.main()
