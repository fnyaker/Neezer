# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Model-level fixes of the server audit: a folder's hierarchy is matched on
its path PLUS the separator, a raw file's Content-Type comes from the server's
own table, and an empty playlist can be asked to drop an index."""

import os
import tempfile
import unittest
import mimetypes
from unittest import mock

from neezer import db as dbmod
from neezer.db import (
    Album,
    Artist,
    Folder,
    Playlist,
    PodcastChannel,
    PodcastEpisode,
    StarredTrack,
    Track,
    User,
    init_database,
    release_database,
)
from neezer.managers.user import UserManager


class _Database(unittest.TestCase):
    def setUp(self):
        self.file = tempfile.mkstemp(suffix=".db")
        init_database("sqlite:///" + self.file[1])
        UserManager.add("alice", "Alic3", admin=True)
        self.alice = User.get(User.name == "alice")
        self.artist = Artist.create(name="Daft Punk")
        self.album = Album.create(name="Discovery", artist=self.artist)

    def tearDown(self):
        release_database()
        os.close(self.file[0])
        for suffix in ("", "-wal", "-shm"):
            try:
                os.remove(self.file[1] + suffix)
            except OSError:
                pass

    def _track(self, path, root, folder):
        return Track.create(
            disc=1,
            number=1,
            title=os.path.basename(path),
            duration=1,
            album=self.album,
            artist=self.artist,
            bitrate=1,
            path=path,
            last_modification=0,
            root_folder=root,
            folder=folder,
        )


class DeleteHierarchyTestCase(_Database):
    def test_a_sibling_with_the_same_prefix_survives(self):
        sep = os.sep
        root = Folder.create(root=True, name="Music", path=f"{sep}music")
        gone = Folder.create(
            root=False, name="Discovery", path=f"{sep}music{sep}Discovery", parent=root
        )
        sub = Folder.create(
            root=False,
            name="CD1",
            path=f"{sep}music{sep}Discovery{sep}CD1",
            parent=gone,
        )
        live = Folder.create(
            root=False,
            name="Discovery (Live)",
            path=f"{sep}music{sep}Discovery (Live)",
            parent=root,
        )
        self._track(f"{sep}music{sep}Discovery{sep}a.flac", root, gone)
        self._track(f"{sep}music{sep}Discovery{sep}CD1{sep}b.flac", root, sub)
        kept = self._track(f"{sep}music{sep}Discovery (Live){sep}c.flac", root, live)
        StarredTrack.create(user=self.alice, starred=kept)

        self.assertEqual(gone.delete_hierarchy(), 2)

        self.assertEqual([t.id for t in Track.select()], [kept.id])
        self.assertEqual(StarredTrack.select().count(), 1)
        self.assertEqual(
            sorted(f.name for f in Folder.select()), ["Discovery (Live)", "Music"]
        )

    def test_removing_a_root_leaves_the_other_root(self):
        sep = os.sep
        root = Folder.create(root=True, name="Music", path=f"{sep}music")
        other = Folder.create(root=True, name="Music 2", path=f"{sep}music2")
        child = Folder.create(
            root=False, name="A", path=f"{sep}music2{sep}A", parent=other
        )
        self._track(f"{sep}music{sep}a.flac", root, root)
        kept = self._track(f"{sep}music2{sep}A{sep}b.flac", other, child)

        self.assertEqual(root.delete_hierarchy(), 1)

        self.assertEqual([t.id for t in Track.select()], [kept.id])
        self.assertEqual(sorted(f.name for f in Folder.select()), ["A", "Music 2"])


class RawMimetypeTestCase(_Database):
    """The image has no /etc/mime.types and Python's own table knows neither
    .flac nor .ogg nor .m4a: the archive's format went out as octet-stream."""

    def _no_host_table(self):
        return mock.patch.object(
            mimetypes, "guess_type", lambda *a, **k: (None, None)
        )

    def test_track(self):
        root = Folder.create(root=True, name="Music", path="/music")
        expected = {
            "flac": "audio/flac",
            "mp3": "audio/mpeg",
            "ogg": "audio/ogg",
            "opus": "audio/ogg",
            "m4a": "audio/mp4",
            "wav": "audio/wav",
            "aac": "audio/aac",
        }
        with self._no_host_table():
            for suffix, mime in expected.items():
                track = self._track(f"/music/a.{suffix}", root, root)
                self.assertEqual(track.mimetype, mime, suffix)
                self.assertEqual(
                    track.as_subsonic_child(self.alice, None)["contentType"], mime
                )

    def test_an_unknown_suffix_still_asks_the_host(self):
        root = Folder.create(root=True, name="Music", path="/music")
        track = self._track("/music/a.weirdextension", root, root)
        self.assertEqual(track.mimetype, "application/octet-stream")

    def test_podcast_episode(self):
        channel = PodcastChannel.create(user=self.alice, url="u", title="Show")
        episode = PodcastEpisode.create(
            channel=channel, title="E", duration=1, path="/pod/e.m4a"
        )
        with self._no_host_table():
            self.assertEqual(episode.mimetype, "audio/mp4")
        self.assertEqual(
            PodcastEpisode(channel=channel, title="E").mimetype, "audio/mpeg"
        )


class EmptyPlaylistTestCase(_Database):
    def test_remove_at_indexes_on_an_empty_playlist(self):
        playlist = Playlist.create(user=self.alice, name="Vide")
        playlist.remove_at_indexes([-1])
        playlist.remove_at_indexes([0])


if __name__ == "__main__":
    unittest.main()
