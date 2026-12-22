# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""scanner: "the file is not on disk" is not always "the file was deleted".

* The provider archive is a root folder whose catalogue rows have no file yet:
  a scan of "every root" must leave them (and their stars) alone.
* A root whose volume is not mounted is an empty directory: nothing is pruned.
* One unreadable sub-directory does not end the scan, and the scan's
  callbacks run whatever happens.
* Root "/music" does not claim the files of "/music2".
* A genre tag longer than the column is cut like the other tags.
"""

import os
import shutil
import tempfile
import unittest
from unittest import mock

from neezer import db
from neezer.managers.folder import FolderManager
from neezer.scanner import Scanner


class _Base(unittest.TestCase):
    def setUp(self):
        db.init_database("sqlite:")
        self.tmp = tempfile.mkdtemp()

    def tearDown(self):
        db.release_database()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def library(self, name="folder"):
        path = os.path.join(self.tmp, name)
        shutil.copytree("tests/assets/folder", path)
        self.assertIsNotNone(FolderManager.add(name, path))
        return path

    def scan(self, *names, **kwargs):
        scanner = Scanner(**kwargs)
        for name in names:
            scanner.queue_folder(name)
        scanner.run()
        return scanner


class ArchiveRootTestCase(_Base):
    def test_a_scan_leaves_the_catalogue_rows_of_the_archive(self):
        archive = os.path.join(self.tmp, "archive")
        os.makedirs(archive)
        root = db.Folder.create(root=True, name="Deezer", path=archive)
        album_dir = os.path.join(archive, "Artist", "Album")
        folder = db.Folder.create(root=False, name="Album", path=album_dir, parent=root)
        artist = db.Artist.create(name="Artist", deezer_id="1")
        album = db.Album.create(name="Album", artist=artist, deezer_id="2")
        tracks = [
            db.Track.create(
                disc=1, number=n, title="t%d" % n, duration=3, has_art=False,
                album=album, artist=artist, bitrate=1,
                path=os.path.join(album_dir, "%02d - t.flac" % n),
                last_modification=0, root_folder=root, folder=folder,
                deezer_id=str(100 + n),
            )
            for n in (1, 2)
        ]
        user = db.User.create(name="u", password="x", salt="y")
        for track in tracks:
            db.StarredTrack.create(user=user, starred=track)
        playlist = db.Playlist.create(user=user, name="p")
        db.PlaylistTrack.create(playlist=playlist, track=tracks[1], index=0)

        self.scan("Deezer")

        self.assertEqual(db.Track.select().count(), 2)
        self.assertEqual(db.StarredTrack.select().count(), 2)
        self.assertEqual(db.PlaylistTrack.select().count(), 1)
        self.assertEqual(db.Folder.select().count(), 2)


class MissingVolumeTestCase(_Base):
    def test_an_empty_root_prunes_nothing(self):
        path = self.library()
        self.scan("folder")
        before = db.Track.select().count()
        self.assertGreater(before, 0)

        # The disk did not mount: the mount point is there, and empty.
        shutil.rmtree(path)
        os.makedirs(path)
        scanner = self.scan("folder")

        self.assertEqual(db.Track.select().count(), before)
        self.assertIn(path, scanner.stats().errors)

    def test_a_deleted_file_is_still_pruned_while_the_volume_is_there(self):
        path = self.library()
        self.scan("folder")
        track = db.Track.select().first()
        keep = os.path.join(path, "keep.txt")
        with open(keep, "w") as fh:
            fh.write("x")
        os.remove(track.path)
        self.scan("folder")
        self.assertIsNone(db.Track.get_or_none(db.Track.id == track.id))


class UnreadableDirectoryTestCase(_Base):
    def test_one_unreadable_directory_does_not_end_the_scan(self):
        path = self.library()
        os.makedirs(os.path.join(path, "lost+found"))
        real = os.scandir

        def scandir(target):
            if os.path.basename(target) == "lost+found":
                raise PermissionError(13, "Permission denied", target)
            return real(target)

        done, ended = [], []
        scanner = Scanner(on_done=lambda: done.append(1), on_folder_end=ended.append)
        scanner.queue_folder("folder")
        with mock.patch("neezer.scanner.os.scandir", scandir):
            scanner.run()

        self.assertGreater(db.Track.select().count(), 0)
        self.assertEqual(done, [1])
        self.assertEqual(len(ended), 1)
        self.assertIn(os.path.join(path, "lost+found"), scanner.stats().errors)

    def test_the_callbacks_run_when_a_scan_raises(self):
        self.library()
        done, ended = [], []
        scanner = Scanner(on_done=lambda: done.append(1), on_folder_end=ended.append)
        scanner.queue_folder("folder")
        with mock.patch.object(Scanner, "_Scanner__scan_file", side_effect=RuntimeError("boom")):
            with self.assertRaises(RuntimeError):
                scanner.run()
        self.assertEqual(done, [1])
        self.assertEqual(len(ended), 1)


class RootPrefixTestCase(_Base):
    def test_a_root_does_not_claim_the_files_of_a_longer_named_sibling(self):
        self.library("music")
        self.library("music2")
        self.scan("music", "music2")
        second = db.Folder.get(name="music2", root=True)
        mine = [t for t in db.Track.select() if t.path.startswith(second.path + os.sep)]
        self.assertTrue(mine)
        for track in mine:
            self.assertEqual(track.root_folder.id, second.id)


class LongGenreTestCase(_Base):
    def test_a_genre_longer_than_the_column_is_cut(self):
        import mutagen

        path = self.library()
        name = next(
            os.path.join(d, f) for d, _s, fs in os.walk(path) for f in fs
            if f.lower().endswith((".mp3", ".flac", ".ogg"))
        )
        audio = mutagen.File(name, easy=True)
        audio["genre"] = "g" * 400
        audio.save()
        self.scan("folder", force=True)
        track = db.Track.get(path=name)
        self.assertLessEqual(len(track.genre), 255)


if __name__ == "__main__":
    unittest.main()
