# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: what a re-import may and may not write over a stored row, and the
sidecar under several writers."""

import os
import shutil
import tempfile
import threading
from datetime import datetime

from neezer.db import PodcastEpisode, Track, User
from neezer.deezer import library

from .test_deezer import count_statements, raw_track
from .testbase import TestBase


class UpsertTrackTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.archive_dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.archive_dir, True)
        self.root = library.get_root_folder(self.archive_dir)

    def test_a_reimport_keeps_the_measured_gain(self):
        raw = raw_track(1, "Loud")
        raw["GAIN"] = "-8.4"
        t = library.upsert_track(raw, self.root, "FLAC")
        # The analysis measured the file: gain = LUFS - 0.4.
        Track.update(gain=-9.7).where(Track.id == t.id).execute()
        with count_statements() as counts:
            again = library.upsert_track(raw, self.root, "FLAC")
        self.assertAlmostEqual(Track[t.id].gain, -9.7)
        self.assertAlmostEqual(again.gain, -9.7)
        self.assertEqual(counts["UPDATE"], 0)

    def test_a_row_without_a_gain_takes_deezers(self):
        t = library.upsert_track(raw_track(1, "Loud"), self.root, "FLAC")
        self.assertIsNone(t.gain)
        raw = raw_track(1, "Loud")
        raw["GAIN"] = "-8.4"
        library.upsert_track(raw, self.root, "FLAC")
        self.assertAlmostEqual(Track[t.id].gain, -8.4)

    def test_a_thin_listing_blanks_nothing(self):
        raw = raw_track(1, "Song", num=7, disc=2, dur=215)
        raw["PHYSICAL_RELEASE_DATE"] = "1998-05-04"
        t = library.upsert_track(raw, self.root, "FLAC")
        self.assertEqual((t.year, t.number, t.disc, t.duration), (1998, 7, 2, 215))
        thin = raw_track(1, "Song")
        for key in ("DURATION", "TRACK_NUMBER", "DISK_NUMBER"):
            del thin[key]
        library.upsert_track(thin, self.root, "FLAC")
        t = Track[t.id]
        self.assertEqual((t.year, t.number, t.disc, t.duration), (1998, 7, 2, 215))

    def test_an_unchanged_reimport_rewrites_no_credit(self):
        raw = raw_track(1, "Duet")
        raw["ARTISTS"] = [
            {"ART_ID": "1", "ART_NAME": "Artist", "ROLE_ID": "0"},
            {"ART_ID": "2", "ART_NAME": "Guest", "ROLE_ID": "5"},
        ]
        t = library.upsert_track(raw, self.root, "FLAC")
        before = t.display_artist()
        with count_statements() as counts:
            library.upsert_track(raw, self.root, "FLAC")
        self.assertEqual(counts["DELETE"], 0)
        self.assertEqual(counts["INSERT"], 0)
        self.assertEqual(Track[t.id].display_artist(), before)
        # A changed list is still written.
        raw["ARTISTS"].append({"ART_ID": "3", "ART_NAME": "Third", "ROLE_ID": "5"})
        library.upsert_track(raw, self.root, "FLAC")
        self.assertIn("Third", Track[t.id].display_artist())


class UpsertEpisodeTestCase(TestBase):
    def setUp(self):
        super().setUp()
        user = User.get()
        self.channel = library.upsert_channel(
            user, {"show_id": "77", "title": "Show", "description": "d", "cover_md5": "m"}
        )

    def _ep(self, **over):
        ep = {
            "episode_id": "900",
            "title": "Ep 1",
            "description": "about",
            "duration": 1800,
            "stream_url": "https://cdn.example.org/900.mp3",
            "image_md5": "img",
            "publish_date": datetime(2026, 6, 28, 8, 0),
            "available": True,
        }
        ep.update(over)
        return ep

    def test_an_entry_without_a_url_keeps_the_episode_playable(self):
        e = library.upsert_episode(self.channel, self._ep())
        library.upsert_episode(self.channel, self._ep(stream_url=None, duration=0, publish_date=None))
        e = PodcastEpisode[e.id]
        self.assertEqual(e.stream_url, "https://cdn.example.org/900.mp3")
        self.assertEqual(e.duration, 1800)
        self.assertEqual(e.publish_date, datetime(2026, 6, 28, 8, 0))

    def test_an_unchanged_refresh_writes_nothing(self):
        library.upsert_episode(self.channel, self._ep())
        with count_statements() as counts:
            library.upsert_episode(self.channel, self._ep())
        self.assertEqual(counts["UPDATE"], 0)

    def test_an_archive_finishing_meanwhile_is_not_put_back(self):
        e = library.upsert_episode(self.channel, self._ep())
        real_get = type(PodcastEpisode).__getitem__

        def get_then_archive(cls, key):
            row = real_get(cls, key)
            # ... the BULK queue publishes the audio right after this read.
            PodcastEpisode.update(path="/archive/900.mp3", bitrate=128).where(
                PodcastEpisode.id == key
            ).execute()
            return row

        type(PodcastEpisode).__getitem__ = get_then_archive
        try:
            library.upsert_episode(self.channel, self._ep(title="Ep 1 (edited)"))
        finally:
            type(PodcastEpisode).__getitem__ = real_get
        e = PodcastEpisode[e.id]
        self.assertEqual(e.title, "Ep 1 (edited)")
        self.assertEqual(e.path, "/archive/900.mp3")
        self.assertEqual(e.bitrate, 128)


class SidecarWritersTestCase(TestBase):
    def setUp(self):
        super().setUp()
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)

        class Row:
            path = os.path.join(self.dir, "01 - Song.flac")

        self.track = Row()

    def test_two_writers_never_share_a_temp_file(self):
        path = library.metadata_path(self.track)
        names = []
        real_open = open

        def spy(name, *args, **kwargs):
            names.append(name)
            return real_open(name, *args, **kwargs)

        results = []

        def write(i):
            results.append(library._write_sidecar(path, {"n": i}))

        import builtins

        builtins_open = builtins.open
        builtins.open = spy
        try:
            threads = [threading.Thread(target=write, args=(i,)) for i in range(2)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(10)
        finally:
            builtins.open = builtins_open
        temps = [n for n in names if str(n).endswith(".part")]
        self.assertEqual(len(temps), 2)
        self.assertEqual(len(set(temps)), 2, "two writers wrote into the same temp file")
        self.assertEqual(results, [True, True])
        self.assertEqual([n for n in os.listdir(self.dir) if n.endswith(".part")], [])

    def test_concurrent_facts_are_all_kept(self):
        """Read-modify-write: the slower writer used to drop the other's fact."""
        n = 24
        start = threading.Barrier(n)

        def add(i):
            start.wait(10)
            library.update_track_facts(self.track, {f"fact{i}": i + 1}, "tags")

        threads = [threading.Thread(target=add, args=(i,)) for i in range(n)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(10)
        facts = (library.read_track_metadata(self.track) or {}).get("facts") or {}
        self.assertEqual(sorted(facts), sorted(f"fact{i}" for i in range(n)))


if __name__ == "__main__":
    import unittest

    unittest.main()
