# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Folder.delete_hierarchy: a bulk delete cascades nothing by itself.

``track_analysis``, ``track_tag`` and ``playlist_track`` reference ``track``
without ON DELETE CASCADE in the three schemas (the models' ``on_delete`` is
only a declaration), so the rows have to go by hand like the stars — otherwise
removing a folder whose titles were analysed is refused by the foreign key.
And a refusal leaves nothing half-deleted: it is one transaction.
"""

import unittest
from unittest import mock

from neezer import db


class DeleteHierarchyTestCase(unittest.TestCase):
    def setUp(self):
        db.init_database("sqlite:")
        self.root = db.Folder.create(root=True, name="r", path="/m")
        self.sub = db.Folder.create(root=False, name="s", path="/m/s", parent=self.root)
        artist = db.Artist.create(name="a")
        album = db.Album.create(name="b", artist=artist)
        self.track = db.Track.create(
            disc=1, number=1, title="t", duration=3, has_art=False, album=album,
            artist=artist, bitrate=1, path="/m/s/x.flac", last_modification=1,
            root_folder=self.root, folder=self.sub,
        )
        self.user = db.User.create(name="u", password="x", salt="y")

    def tearDown(self):
        db.release_database()

    def test_a_folder_whose_titles_were_analysed_tagged_and_listed_goes(self):
        db.TrackAnalysis.create(track=self.track)
        tag = db.GenreTag.create(name="g")
        db.TrackTag.create(track=self.track, tag=tag)
        playlist = db.Playlist.create(user=self.user, name="p")
        db.PlaylistTrack.create(playlist=playlist, track=self.track, index=0)
        db.StarredTrack.create(user=self.user, starred=self.track)

        self.assertEqual(self.sub.delete_hierarchy(), 1)

        for model in (db.Track, db.TrackAnalysis, db.TrackTag, db.PlaylistTrack,
                      db.StarredTrack):
            self.assertEqual(model.select().count(), 0, model.__name__)
        self.assertEqual(db.Playlist.select().count(), 1)
        self.assertEqual(db.GenreTag.select().count(), 1)
        self.assertEqual(db.Folder.select().count(), 1)

    def test_a_refused_delete_leaves_the_stars(self):
        db.StarredTrack.create(user=self.user, starred=self.track)
        def refuse(*args, **kwargs):
            raise RuntimeError("refused")

        with mock.patch.object(db.Track, "delete", refuse):
            with self.assertRaises(RuntimeError):
                self.sub.delete_hierarchy()
        self.assertEqual(db.StarredTrack.select().count(), 1)
        self.assertEqual(db.Track.select().count(), 1)


if __name__ == "__main__":
    unittest.main()
