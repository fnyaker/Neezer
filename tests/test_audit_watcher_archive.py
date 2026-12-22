# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The folder watcher (neezer-daemon) and the provider archive.

The watcher schedules every root folder, the archive included, and called the
scanner's per-file methods directly, past the guard of the full scan: the disk
cleanup removed the audio of a title, and the daemon then deleted its row with
its favourites, playlist entries and history. Everything here goes through real
file events on a real watcher.
"""

import os
import shutil
import tempfile

import mutagen

from neezer.db import (
    Album,
    Artist,
    Folder,
    Playlist,
    PlaylistTrack,
    StarredTrack,
    Track,
    User,
)
from neezer.deezer import library
from neezer.managers.folder import FolderManager
from neezer.managers.user import UserManager

from .base.test_watcher import WatcherTestBase

SOUND = "tests/assets/folder/silence.mp3"


class ArchiveWatcherTestCase(WatcherTestBase):
    def setUp(self):
        super().setUp()
        self.dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        self.archive = os.path.join(self.dir, "archive")
        self.mine = os.path.join(self.dir, "mine")
        os.makedirs(self.mine)
        self.root = library.get_root_folder(self.archive)
        FolderManager.add("Mine", self.mine)
        self.user = UserManager.add("alice", "Alic3")
        self.artist = Artist.create(name="Provider artist", deezer_id="1")
        self.album = Album.create(name="Provider album", artist=self.artist, deezer_id="2")
        self.folder = library.get_album_folder(self.root, "Provider artist", "Provider album")
        os.makedirs(self.folder.path, exist_ok=True)

    def tearDown(self):
        self._stop()
        super().tearDown()

    def provider_track(self, name="01 - Song.mp3", on_disk=True, **ids):
        path = os.path.join(self.folder.path, name)
        if on_disk:
            shutil.copyfile(SOUND, path)
        track = Track.create(
            title="Provider title", artist=self.artist, album=self.album, path=path,
            root_folder=self.root, folder=self.folder, disc=1, number=1, duration=1,
            has_art=False, bitrate=320, last_modification=1, **(ids or {"deezer_id": "3"}),
        )
        StarredTrack.create(user=self.user, starred=track)
        playlist = Playlist.create(user=self.user, name="p")
        PlaylistTrack.create(playlist=playlist, track=track, index=0)
        return track

    def assertKept(self, track):
        row = Track.get_or_none(Track.id == track.id)
        self.assertIsNotNone(row, "the watcher deleted a provider row")
        self.assertEqual((row.title, row.path, row.album_id),
                         ("Provider title", track.path, self.album.id))
        self.assertEqual(StarredTrack.select().count(), 1)
        self.assertEqual(PlaylistTrack.select().count(), 1)

    # -- the provider's own files ------------------------------------------

    def test_the_audio_the_cleanup_removes_leaves_the_row(self):
        track = self.provider_track()
        self._start()
        os.remove(track.path)
        self._settle()
        self.assertKept(track)

    def test_a_youtube_row_is_kept_too(self):
        track = self.provider_track(youtube_id="abcdefghijk")
        self._start()
        os.remove(track.path)
        self._settle()
        self.assertKept(track)

    def test_an_archived_file_moved_away_leaves_the_row(self):
        track = self.provider_track()
        self._start()
        # Out of every watched folder: one "deleted" event, nothing else.
        shutil.move(track.path, os.path.join(self.dir, "elsewhere.mp3"))
        self._settle()
        self.assertKept(track)

    def test_a_file_renamed_over_an_archived_one_keeps_the_provider_row(self):
        track = self.provider_track()
        other = os.path.join(self.mine, "own.mp3")
        self._start()
        shutil.copyfile(SOUND, other)
        self._settle()
        os.replace(other, track.path)
        self._settle()
        self.assertKept(track)

    def test_a_rewritten_archive_file_does_not_rewrite_its_row(self):
        # Embedding the lyrics saves the tags again: a later mtime than the row's.
        track = self.provider_track()
        self._start()
        tags = mutagen.File(track.path, easy=True)
        tags["title"] = "From the tags"
        tags.save()
        self._settle()
        self.assertKept(track)

    def test_an_unreadable_archive_file_does_not_delete_its_row(self):
        track = self.provider_track()
        self._start()
        with open(track.path, "wb") as fh:
            fh.write(b"not audio")
        self._settle()
        self.assertKept(track)

    def test_a_download_published_in_another_format_makes_no_second_row(self):
        track = self.provider_track(name="02 - Lossless.flac", on_disk=False)
        self._start()
        final = os.path.join(self.folder.path, "02 - Lossless.mp3")
        part = final + ".0123.part"
        shutil.copyfile(SOUND, part)
        os.replace(part, final)
        self._settle()
        self.assertEqual(Track.select().count(), 1)
        self.assertKept(track)

    def test_an_episode_and_a_staged_file_are_nobodys_track(self):
        show = os.path.join(self.archive, "Podcasts", "Show")
        staging = os.path.join(self.archive, ".youtube-staging")
        os.makedirs(show)
        os.makedirs(staging)
        self._start()
        shutil.copyfile(SOUND, os.path.join(show, "2026-01-01 - Episode.mp3"))
        shutil.copyfile(SOUND, os.path.join(staging, "video.mp3"))
        self._settle()
        self.assertEqual(Track.select().count(), 0)

    # -- a person's files, under the archive and elsewhere -------------------

    def test_a_local_file_under_the_archive_is_still_followed(self):
        self._start()
        path = os.path.join(self.archive, "own.mp3")
        shutil.copyfile(SOUND, path)
        self._settle()
        track = Track.get(path=path)
        self.assertIsNone(track.owner)

        moved = os.path.join(self.archive, "renamed.mp3")
        os.rename(path, moved)
        self._settle()
        self.assertEqual(Track.get().id, track.id)
        self.assertEqual(Track.get().path, moved)

        os.remove(moved)
        self._settle()
        self.assertEqual(Track.select().count(), 0)

    def test_a_file_in_someones_uploads_stays_private(self):
        uploads = os.path.join(self.archive, "Uploads", str(self.user.id))
        os.makedirs(uploads)
        self._start()
        path = os.path.join(uploads, "own.mp3")
        shutil.copyfile(SOUND, path)
        self._settle()
        self.assertEqual(Track.get(path=path).owner_id, self.user.id)
        os.remove(path)
        self._settle()
        self.assertEqual(Track.select().count(), 0)

    def test_a_persons_own_folder_is_followed_as_before(self):
        self._start()
        path = os.path.join(self.mine, "own.mp3")
        shutil.copyfile(SOUND, path)
        self._settle()
        self.assertEqual(Track.select().count(), 1)
        os.remove(path)
        self._settle()
        self.assertEqual(Track.select().count(), 0)
