# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Deezer switched off: a Subsonic client gets everything that is on disk.

An archived episode was refused (« Deezer proxy is not enabled ») before anybody
looked at its file, and a stored sleeve was a 404.
"""

import os
import shutil
import tempfile

from neezer.db import Album, Artist, Folder, PodcastChannel, PodcastEpisode, Track, User, now
from neezer.deezer import coverstore, ids, library

from .api.apitestbase import ApiTestBase
from .test_covers_store import _jpeg

SOUND = "tests/assets/folder/silence.mp3"


class SubsonicWithoutDeezerTestCase(ApiTestBase):
    def setUp(self):
        super().setUp(apiVersion="1.16.0")
        self.dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        app = self.client.application
        app.deezer = None
        app.config["DEEZER"] = dict(app.config["DEEZER"], archive_dir=self.dir)
        user = User.get(name="alice")
        self.show = PodcastChannel.create(
            id=ids.show_uuid("1"), user=user, title="Show", deezer_id="1", url="https://x.example/1",
            cover_art_md5="abc",
        )
        self.episode = self._episode("10")
        folder = os.path.join(self.dir, "Podcasts", "Show")
        os.makedirs(folder)
        self.episode.path = os.path.join(folder, "e.mp3")
        self.episode.status = "completed"
        self.episode.save()
        shutil.copyfile(SOUND, self.episode.path)
        with open(SOUND, "rb") as fh:
            self.sound = fh.read()

    def _episode(self, eid):
        return PodcastEpisode.create(
            id=ids.episode_uuid(eid), channel=self.show, deezer_id=eid, title=f"E{eid}",
            duration=1, publish_date=now(),
        )

    def _track(self, on_disk):
        root = library.get_root_folder(self.dir)
        artist = Artist.create(name="A", deezer_id="1")
        album = Album.create(id=ids.album_uuid("2"), name="B", artist=artist, deezer_id="2")
        path = os.path.join(self.dir, "t.mp3")
        if on_disk:
            shutil.copyfile(SOUND, path)
        return Track.create(
            title="T", artist=artist, album=album, path=path, root_folder=root, folder=root,
            deezer_id="3", disc=1, number=1, duration=1, has_art=False, bitrate=128,
            last_modification=1,
        )

    def _get(self, endpoint, **args):
        return self.client.get(
            f"/rest/{endpoint}.view",
            query_string={"u": "alice", "p": "Alic3", "c": "t", "v": "1.16.0", **args},
        )

    def assertRefused(self, rv, *words):
        self.assertIn(b'status="failed"', rv.data)
        for word in words:
            self.assertIn(word, rv.data)

    def test_an_archived_episode_plays_and_downloads(self):
        for endpoint in ("stream", "download"):
            with self.subTest(endpoint):
                rv = self._get(endpoint, id=str(self.episode.id))
                self.assertEqual(rv.status_code, 200)
                self.assertEqual(rv.data, self.sound)

    def test_asking_for_an_episode_already_there_is_not_an_error(self):
        self._make_request("downloadPodcastEpisode", {"id": str(self.episode.id)})

    def test_an_episode_that_is_not_there_says_deezer_is_off(self):
        other = self._episode("11")
        for endpoint in ("stream", "download", "downloadPodcastEpisode"):
            with self.subTest(endpoint):
                self.assertRefused(self._get(endpoint, id=str(other.id)), b"Deezer")

    def test_tracks_the_same(self):
        track = self._track(on_disk=True)
        for endpoint in ("stream", "download"):
            self.assertEqual(self._get(endpoint, id=str(track.id)).data, self.sound)
        os.remove(track.path)
        for endpoint in ("stream", "download"):
            with self.subTest(endpoint):
                self.assertRefused(self._get(endpoint, id=str(track.id)), b"Deezer")

    def test_stored_sleeves_are_served(self):
        track = self._track(on_disk=False)
        coverstore.save_cover(self.dir, "album", track.album_id, _jpeg())
        coverstore.save_cover(self.dir, "show", self.show.id, _jpeg())
        # The show and its episodes, by the ids getPodcasts hands out.
        rv, child = self._make_request("getPodcasts", tag="podcasts")
        named = [c.get("coverArt") for c in child.iter() if c.get("coverArt")]
        self.assertEqual(len(named), 2)
        for eid in [str(track.album_id), str(self.show.id), *named]:
            with self.subTest(eid):
                rv = self._get("getCoverArt", id=eid)
                self.assertEqual((rv.status_code, rv.mimetype), (200, "image/jpeg"))
                self.assertEqual(rv.data, _jpeg())
