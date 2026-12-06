# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: the local scan never prunes on an absent volume, an MP3 without an
ID3 header is tagged, archive rules refuse non-finite numbers, and a show
Deezer keeps confirming as gone is not asked every night."""

import os
import shutil
import subprocess
import tempfile
import unittest
from datetime import timedelta

from mutagen.id3 import ID3

from neezer.db import PodcastChannel, Track, now
from neezer.deezer import ids, library, local, metadata, rules
from neezer.deezer.provider import ShowUnavailable

from . import test_podcast as _tp
from .testbase import TestBase

HAS_FFMPEG = bool(shutil.which("ffmpeg"))


def make_audio(path, kind="flac"):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    codec = ["-c:a", "libmp3lame"] if kind == "mp3" else []
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=d=1", *codec, path],
        check=True,
    )


@unittest.skipUnless(HAS_FFMPEG or os.environ.get("NS_REQUIRE_FFMPEG") == "1", "ffmpeg not installed")
class LocalScanVolumeTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.archive = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.archive, True)
        self.files = [
            os.path.join(self.archive, "Uploads", "u1", name) for name in ("a.flac", "b.flac")
        ]
        for path in self.files:
            make_audio(path)
        self.assertEqual(local.scan_local(self.archive)["added"], 2)

    def _rows(self):
        return Track.select().where(Track.deezer_id.is_null()).count()

    def test_an_emptied_mount_point_prunes_nothing(self):
        """The disk did not mount: the directory is there, and empty."""
        for name in os.listdir(self.archive):
            shutil.rmtree(os.path.join(self.archive, name))
        self.assertEqual(local.scan_local(self.archive), {"added": 0, "removed": 0})
        self.assertEqual(self._rows(), 2)

    def test_a_missing_archive_prunes_nothing(self):
        shutil.rmtree(self.archive)
        try:
            out = local.scan_local(self.archive)
        finally:
            os.makedirs(self.archive, exist_ok=True)
        self.assertEqual(out["removed"], 0)
        self.assertEqual(self._rows(), 2)

    @unittest.skipIf(os.name == "nt" or (hasattr(os, "geteuid") and os.geteuid() == 0), "root reads everything")
    def test_an_unreadable_directory_prunes_nothing(self):
        folder = os.path.dirname(self.files[0])
        os.chmod(folder, 0)
        try:
            out = local.scan_local(self.archive)
        finally:
            os.chmod(folder, 0o700)
        self.assertEqual(out["removed"], 0)
        self.assertEqual(self._rows(), 2)

    def test_a_file_really_deleted_is_still_pruned(self):
        os.remove(self.files[0])
        self.assertEqual(local.scan_local(self.archive), {"added": 0, "removed": 1})
        self.assertEqual(self._rows(), 1)

    def test_a_row_outside_the_archive_is_not_this_scans_to_prune(self):
        elsewhere = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, elsewhere, True)
        outside = os.path.join(elsewhere, "c.flac")
        make_audio(outside)
        root = library.get_root_folder(self.archive)
        self.assertIsNotNone(local.import_local_file(outside, root))
        os.remove(outside)
        self.assertEqual(local.scan_local(self.archive)["removed"], 0)
        self.assertEqual(self._rows(), 3)


@unittest.skipUnless(HAS_FFMPEG or os.environ.get("NS_REQUIRE_FFMPEG") == "1", "ffmpeg not installed")
class HeaderlessMp3TestCase(unittest.TestCase):
    def test_an_mp3_without_an_id3_header_is_tagged(self):
        folder = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, folder, True)
        path = os.path.join(folder, "raw.mp3")
        make_audio(path, "mp3")
        # What Deezer's MP3 stream is: frames, no ID3v2 block in front.
        ID3(path).delete()
        with open(path, "rb") as fh:
            self.assertNotEqual(fh.read(3), b"ID3")
        meta = metadata.meta_from_gw(
            {"SNG_TITLE": "Raw", "ART_NAME": "Artist", "ALB_TITLE": "Album", "TRACK_NUMBER": 3}
        )
        metadata.tag_file(path, meta, None)
        self.assertEqual(str(ID3(path)["TIT2"]), "Raw")
        self.assertEqual(str(ID3(path)["TALB"]), "Album")


class RulesNumbersTestCase(unittest.TestCase):
    def test_infinity_and_nan_are_junk(self):
        ints = sorted(rules._INTS)
        floats = sorted(rules._FLOATS)
        self.assertTrue(ints and floats)
        for raw in ("1e999", "inf", "-inf", "nan"):
            with self.subTest(raw=raw):
                self.assertIsNone(rules._coerce(ints[0], raw))
                self.assertIsNone(rules._coerce(floats[0], raw))
        self.assertEqual(rules._coerce(ints[0], "12"), 12)
        self.assertEqual(rules._coerce(floats[0], "2.5"), 2.5)


class GoneShowTestCase(_tp.PodcastApiTestCase):
    def test_a_show_confirmed_gone_again_is_not_asked_every_night(self):
        from neezer.deezer.importer import GONE_RECHECK, DeezerImporter

        self._create_channel()
        cid = ids.show_uuid("1002156761")
        # The first verdict has aged out: the show is asked again...
        stale = now() - GONE_RECHECK - timedelta(days=1)
        PodcastChannel.update(gone=stale).where(PodcastChannel.id == cid).execute()
        asked = []

        def gone(*a, **k):
            asked.append(a)
            raise ShowUnavailable("no such show")

        self.provider.get_show_page = gone
        self.provider.get_show_episodes = gone
        self.provider.favorite_show_ids = []
        importer = DeezerImporter(self.provider, "alice")
        importer.sync_podcasts(episode_limit=30)
        self.assertEqual(len(asked), 1)
        # ... Deezer confirms, and that is good for another GONE_RECHECK.
        self.assertGreater(PodcastChannel[cid].gone, stale + GONE_RECHECK)
        importer.sync_podcasts(episode_limit=30)
        self.assertEqual(len(asked), 1, "a show confirmed gone was asked again the next night")


# Only the test above runs here: the inherited ones already ran in test_podcast.
for _name in dir(_tp.PodcastApiTestCase):
    if _name.startswith("test_"):
        setattr(GoneShowTestCase, _name, None)
del _tp, _name

if __name__ == "__main__":
    unittest.main()
