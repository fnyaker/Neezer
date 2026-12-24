# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2017-2022 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

import mutagen
import os
import shutil
import tempfile
import threading
import time
import unittest

from hashlib import sha1

from neezer import watcher as watcher_module
from neezer.db import init_database, release_database, Track, Artist, Folder
from neezer.managers.folder import FolderManager
from neezer.watcher import NeezerWatcher

from ..testbase import TestConfig

# How long a test waits for the watcher before calling it broken. Generous on
# purpose: a healthy watcher answers in ~0.3 s, and this is only ever reached
# when it never will — so a loaded CI machine costs nothing, where the fixed
# sleep this replaced was both 5x too long and, under load, too short.
SETTLE_TIMEOUT = 15

# The files _settle() writes to know what watchdog has handed over so far.
MARK = ".settled-"


class WatcherTestConfig(TestConfig):
    # The debounce the queue applies before scanning. Events for one path that
    # land inside it are merged (add+rename, add+delete...), which is what half
    # of these tests pin; everything a test does to the disk takes
    # milliseconds, so 0.2 s merges it exactly as 0.5 s did.
    DAEMON = {"wait_delay": 0.2, "log_file": "/dev/null", "log_level": "DEBUG"}

    def __init__(self, db_uri, extensions=None):
        super().__init__(False, False)
        self.BASE["database_uri"] = db_uri
        self.BASE["scanner_extensions"] = extensions


class WatcherTestBase(unittest.TestCase):
    EXTENSIONS = None

    def setUp(self):
        self.__db = tempfile.mkstemp()
        dburi = "sqlite:///" + self.__db[1]
        init_database(dburi)

        # What _settle() waits on: the marks watchdog has handed over, and the
        # queue's processing passes (each opens a scanner BEFORE it takes its
        # first path, and ends with a prune()).
        self.__marks = 0
        self.__seen = set()
        self.__opened = 0
        self.__closed = 0
        self.__cond = threading.Condition()
        test = self

        class CountingScanner(watcher_module.Scanner):
            def __init__(self, *args, **kwargs):
                with test._WatcherTestBase__cond:
                    test._WatcherTestBase__opened += 1
                super().__init__(*args, **kwargs)

            def prune(self):
                try:
                    return super().prune()
                finally:
                    with test._WatcherTestBase__cond:
                        test._WatcherTestBase__closed += 1
                        test._WatcherTestBase__cond.notify_all()

        class MarkingHandler(watcher_module.NeezerWatcherEventHandler):
            def dispatch(self, event):
                name = os.path.basename(event.src_path)
                if not name.startswith(MARK):
                    super().dispatch(event)
                    return
                with test._WatcherTestBase__cond:
                    test._WatcherTestBase__seen.add(name)
                    test._WatcherTestBase__cond.notify_all()

        for name, double in (("Scanner", CountingScanner), ("NeezerWatcherEventHandler", MarkingHandler)):
            self.addCleanup(setattr, watcher_module, name, getattr(watcher_module, name))
            setattr(watcher_module, name, double)

        self.__watcher = NeezerWatcher(WatcherTestConfig(dburi, self.EXTENSIONS))

    def tearDown(self):
        release_database()
        os.close(self.__db[0])
        os.remove(self.__db[1])

    def _start(self):
        # No settling time needed: watchdog creates the inotify watches inside
        # Observer.start() (on_thread_start runs before the thread does), so an
        # event from here on is queued by the kernel even if no thread is
        # reading yet.
        self.__watcher.start()

    def _stop(self):
        self.__watcher.stop()

    def _wait_queued(self):
        """Wait until watchdog has handed the event to the queue (``pending``),
        without letting a processing pass run: the delay stays unelapsed."""
        deadline = time.monotonic() + SETTLE_TIMEOUT
        with self.__cond:
            while not self.__watcher.pending:
                if time.monotonic() >= deadline:
                    self.fail(f"watchdog queued nothing within {SETTLE_TIMEOUT}s")
                self.__cond.wait(0.01)

    def _is_alive(self):
        return self.__watcher.running

    def _settle(self):
        """Wait until the watcher has processed what the disk just told it.

        A mark is written after the step in every watched folder (each has its
        own thread, and its events come in order): once watchdog hands the
        marks over, every event of the step is in the queue or already taken.
        Then nothing pending and no pass open means all of it was processed.

        Waiting for "one more pass" was not that: on a loaded machine a late
        event of the PREVIOUS step made that pass, and the assertion ran before
        the watcher had heard of this one.
        """
        deadline = time.monotonic() + SETTLE_TIMEOUT
        marks = []
        for folder in Folder.select().where(Folder.root):
            self.__marks += 1
            marks.append(os.path.join(folder.path, f"{MARK}{self.__marks}"))
        names = {os.path.basename(mark) for mark in marks}
        for mark in marks:
            with open(mark, "w"):
                pass
        with self.__cond:
            # In this order: a path leaves ``pending`` after its pass has opened.
            while names - self.__seen or self.__watcher.pending or self.__opened != self.__closed:
                left = deadline - time.monotonic()
                if left <= 0:
                    self.fail(
                        f"the watcher was not done within {SETTLE_TIMEOUT}s (marks not "
                        f"seen: {sorted(names - self.__seen)}, {self.__watcher.pending} path(s) still pending)"
                    )
                self.__cond.wait(min(left, 0.05))
        for mark in marks:
            os.unlink(mark)


class WatcherTestCase(WatcherTestBase):
    def setUp(self):
        super().setUp()
        self.__dir = tempfile.mkdtemp()
        FolderManager.add("Folder", self.__dir)
        self._start()

    def tearDown(self):
        self._stop()
        shutil.rmtree(self.__dir)
        super().tearDown()

    @staticmethod
    def _tempname():
        with tempfile.NamedTemporaryFile() as f:
            return os.path.basename(f.name)

    def _temppath(self, suffix, depth=0):
        if depth > 0:
            dirpath = os.path.join(
                self.__dir, *(self._tempname() for _ in range(depth))
            )
            os.makedirs(dirpath)
        else:
            dirpath = self.__dir
        return os.path.join(dirpath, self._tempname() + suffix)

    def _addfile(self, depth=0):
        path = self._temppath(".mp3", depth)
        shutil.copyfile("tests/assets/folder/silence.mp3", path)
        return path

    def _addcover(self, suffix=None, depth=0):
        suffix = ".jpg" if suffix is None else (suffix + ".jpg")
        path = self._temppath(suffix, depth)
        shutil.copyfile("tests/assets/cover.jpg", path)
        return path


class AudioWatcherTestCase(WatcherTestCase):
    def assertTrackCountEqual(self, expected):
        self.assertEqual(Track.select().count(), expected)

    def test_add(self):
        self._addfile()
        self.assertTrackCountEqual(0)
        self._settle()
        self.assertTrackCountEqual(1)

    def test_add_nowait_stop(self):
        self._addfile()
        # Stop only once watchdog has queued the file (still inside wait_delay):
        # stop() must flush what is queued, not what the scheduler got to.
        self._wait_queued()
        self._stop()
        self.assertTrackCountEqual(1)

    def test_add_multiple(self):
        self._addfile()
        self._addfile()
        self._addfile()
        self.assertTrackCountEqual(0)
        self._settle()

        self.assertEqual(Track.select().count(), 3)
        self.assertEqual(Artist.select().count(), 1)

    def test_change(self):
        path = self._addfile()
        self._settle()

        trackid = None
        self.assertEqual(Track.select().count(), 1)
        self.assertEqual(Artist.select().where(Artist.name == "Some artist").count(), 1)
        trackid = Track.select().first().id

        tags = mutagen.File(path, easy=True)
        tags["artist"] = "Renamed"
        tags.save()
        # The scanner compares WHOLE seconds of mtime (int(st_mtime) against
        # Track.last_modification), so an edit landing in the same second as
        # the scan that registered the file reads as unchanged. With the
        # production debounce (5 s) that cannot happen; in a test that settles
        # in 0.3 s it can, so say explicitly that the edit is later — which is
        # what a real edit is — instead of sleeping across a second boundary.
        later = os.stat(path).st_mtime_ns + 2_000_000_000
        os.utime(path, ns=(later, later))
        self._settle()

        self.assertEqual(Track.select().count(), 1)
        self.assertEqual(Artist.select().where(Artist.name == "Some artist").count(), 0)
        self.assertEqual(Artist.select().where(Artist.name == "Renamed").count(), 1)
        self.assertEqual(Track.select().first().id, trackid)

    def test_rename(self):
        path = self._addfile()
        self._settle()

        trackid = None
        self.assertEqual(Track.select().count(), 1)
        trackid = Track.select().first().id

        newpath = self._temppath(".mp3")
        shutil.move(path, newpath)
        self._settle()

        track = Track.select().first()
        self.assertIsNotNone(track)
        self.assertNotEqual(track.path, path)
        self.assertEqual(track.path, newpath)
        self.assertEqual(
            track._path_hash, memoryview(sha1(newpath.encode("utf-8")).digest())
        )
        self.assertEqual(track.id, trackid)

    def test_move_in(self):
        filename = self._tempname() + ".mp3"
        initialpath = os.path.join(tempfile.gettempdir(), filename)
        shutil.copyfile("tests/assets/folder/silence.mp3", initialpath)
        shutil.move(initialpath, self._temppath(".mp3"))
        self._settle()
        self.assertTrackCountEqual(1)

    def test_move_out(self):
        initialpath = self._addfile()
        self._settle()
        self.assertTrackCountEqual(1)

        newpath = os.path.join(tempfile.gettempdir(), os.path.basename(initialpath))
        shutil.move(initialpath, newpath)
        self._settle()
        self.assertTrackCountEqual(0)

        os.unlink(newpath)

    def test_delete(self):
        path = self._addfile()
        self._settle()
        self.assertTrackCountEqual(1)

        os.unlink(path)
        self._settle()
        self.assertTrackCountEqual(0)

    def test_add_delete(self):
        path = self._addfile()
        os.unlink(path)
        self._settle()
        self.assertTrackCountEqual(0)

    def test_add_rename(self):
        path = self._addfile()
        shutil.move(path, self._temppath(".mp3"))
        self._settle()
        self.assertTrackCountEqual(1)

    def test_a_rename_the_watcher_hears_of_too_late(self):
        # The first name is gone when its turn comes: the second must still land.
        path = self._addfile()
        hidden = path + ".aside"
        os.rename(path, hidden)
        self._settle()
        Track.delete().execute()
        newpath = self._temppath(".mp3")
        os.rename(hidden, newpath)
        self._settle()
        self.assertEqual(Track.get().path, newpath)

    def test_rename_delete(self):
        path = self._addfile()
        self._settle()
        self.assertTrackCountEqual(1)

        newpath = self._temppath(".mp3")
        shutil.move(path, newpath)
        os.unlink(newpath)
        self._settle()
        self.assertTrackCountEqual(0)

    def test_add_rename_delete(self):
        path = self._addfile()
        newpath = self._temppath(".mp3")
        shutil.move(path, newpath)
        os.unlink(newpath)
        self._settle()
        self.assertTrackCountEqual(0)

    def test_rename_rename(self):
        path = self._addfile()
        self._settle()
        self.assertTrackCountEqual(1)

        newpath = self._temppath(".mp3")
        finalpath = self._temppath(".mp3")
        shutil.move(path, newpath)
        shutil.move(newpath, finalpath)
        self._settle()
        self.assertTrackCountEqual(1)


class ConfiguredExtensionsTestCase(WatcherTestCase):
    """With ``scanner_extensions`` set, files are followed at any depth."""

    EXTENSIONS = "mp3 flac"

    def test_a_file_in_an_album_folder(self):
        self._addfile(depth=2)
        self._settle()
        self.assertEqual(Track.select().count(), 1)

    def test_a_download_renamed_to_its_final_name(self):
        path = self._temppath(".MP3", depth=2)
        part = path + ".part"
        shutil.copyfile("tests/assets/folder/silence.mp3", part)
        self._settle()
        self.assertEqual(Track.select().count(), 0)
        os.rename(part, path)
        self._settle()
        self.assertEqual(Track.get().path, path)

    def test_another_kind_of_file_is_not_a_track(self):
        shutil.copyfile("tests/assets/folder/silence.mp3", self._temppath(".txt", depth=1))
        self._settle()
        self.assertEqual(Track.select().count(), 0)


class CoverWatcherTestCase(WatcherTestCase):
    def test_add_file_then_cover(self):
        self._addfile()
        path = self._addcover()
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, os.path.basename(path))

    def test_add_cover_then_file(self):
        path = self._addcover()
        self._addfile()
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, os.path.basename(path))

    def test_remove_cover(self):
        self._addfile()
        path = self._addcover()
        self._settle()

        os.unlink(path)
        self._settle()

        self.assertIsNone(Folder.select().first().cover_art)

    def test_naming_add_good(self):
        self._addcover()
        self._settle()
        good = os.path.basename(self._addcover("cover"))
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, good)

    def test_naming_add_bad(self):
        good = os.path.basename(self._addcover("cover"))
        self._settle()
        self._addcover()
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, good)

    def test_naming_remove_good(self):
        bad = self._addcover()
        good = self._addcover("cover")
        self._settle()
        os.unlink(good)
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, os.path.basename(bad))

    def test_naming_remove_bad(self):
        bad = self._addcover()
        good = self._addcover("cover")
        self._settle()
        os.unlink(bad)
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, os.path.basename(good))

    def test_rename(self):
        path = self._addcover()
        self._settle()
        newpath = self._temppath(".jpg")
        shutil.move(path, newpath)
        self._settle()

        self.assertEqual(Folder.select().first().cover_art, os.path.basename(newpath))

    def test_add_to_folder_without_track(self):
        path = self._addcover(depth=1)
        self._settle()

        self.assertFalse(
            Folder.select().where(Folder.cover_art == os.path.basename(path)).exists()
        )

    def test_remove_from_folder_without_track(self):
        # A cover whose folder was never registered (no track in it): removing
        # it has nothing to update, and must not take the watcher down — an
        # exception in its thread is only logged, so without the liveness check
        # this test passed with the watcher dead.
        path = self._addcover(depth=1)
        self._settle()
        os.unlink(path)
        self._settle()

        self.assertTrue(self._is_alive())
        self.assertFalse(Folder.select().where(Folder.cover_art.is_null(False)).exists())
        # Still working, not merely still running.
        self._addfile()
        self._settle()
        self.assertEqual(Track.select().count(), 1)

    def test_add_track_to_empty_folder(self):
        path = self._addfile(1)
        self._settle()

        self.assertTrue(self._is_alive())
        track = Track.get()
        self.assertEqual(track.path, path)
        # The intermediate folder was created and the track filed under it.
        self.assertEqual(track.folder.path, os.path.dirname(path))
        self.assertFalse(track.folder.root)


if __name__ == "__main__":
    unittest.main()
