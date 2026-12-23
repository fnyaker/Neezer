# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Subsonic API fixes of the server audit, each as a client meets it."""

import io
import os
import shutil
import tempfile
import zipfile
from unittest import mock

from lxml import etree

from neezer.db import (
    Album,
    Artist,
    Folder,
    Playlist,
    PlaylistTrack,
    PodcastChannel,
    PodcastEpisode,
    StarredAlbum,
    StarredArtist,
    StarredPlaylist,
    StarredTrack,
    RatingTrack,
    Track,
    User,
    now,
)

from .api.apitestbase import ApiTestBase, NS

ASSET = os.path.abspath("tests/assets/23bytes")


class _Library(ApiTestBase):
    def setUp(self):
        super().setUp()
        self.dir = tempfile.mkdtemp()
        self.alice = User.get(User.name == "alice")
        self.bob = User.get(User.name == "bob")
        self.root = Folder.create(name="Root", path=self.dir, root=True)
        self.artist = Artist.create(name="Daft Punk")
        self.album = Album.create(artist=self.artist, name="Discovery")

    def tearDown(self):
        shutil.rmtree(self.dir, ignore_errors=True)
        super().tearDown()

    def _file(self, name, folder=None):
        path = os.path.join(folder.path if folder else self.dir, name)
        shutil.copyfile(ASSET, path)
        return path

    def _track(self, title, path, folder=None, album=None, owner=None):
        return Track.create(
            title=title,
            number=1,
            disc=1,
            artist=self.artist,
            album=album or self.album,
            path=path,
            root_folder=self.root,
            folder=folder or self.root,
            duration=2,
            bitrate=320,
            last_modification=0,
            owner=owner,
        )

    def _get(self, endpoint, user="alice", password="Alic3", headers=None, **args):
        args.update({"c": "tests", "v": self.apiVersion, "u": user, "p": password})
        return self.client.get(
            f"/rest/{endpoint}.view", query_string=args, headers=headers or {}
        )

    def _as_bob(self, **args):
        return dict(args, u="bob", p="B0b")


class PlaylistTestCase(_Library):
    def test_a_starred_playlist_can_be_deleted(self):
        """Every imported playlist is starred; the star row has no cascade."""
        track = self._track("One", self._file("one.mp3"))
        playlist = Playlist.create(user=self.alice, name="Importée")
        PlaylistTrack.create(playlist=playlist, track=track, index=0)
        StarredPlaylist.create(user=self.alice, starred=playlist)
        StarredPlaylist.create(user=self.bob, starred=playlist)

        self._make_request("deletePlaylist", {"id": str(playlist.id)}, skip_post=True)

        self.assertEqual(Playlist.select().count(), 0)
        self.assertEqual(StarredPlaylist.select().count(), 0)
        self.assertEqual(PlaylistTrack.select().count(), 0)
        self.assertEqual(Track.select().count(), 1)

    def test_removing_an_index_from_an_empty_playlist(self):
        playlist = Playlist.create(user=self.alice, name="Vide")
        self._make_request(
            "updatePlaylist",
            {"playlistId": str(playlist.id), "songIndexToRemove": 0},
            skip_post=True,
        )


class LyricsTestCase(_Library):
    def test_a_row_without_a_file_is_not_a_500(self):
        """An un-archived Deezer row has a path and no file yet."""
        self._track("One More Time", os.path.join(self.dir, "not-archived.flac"))
        rv, child = self._make_request(
            "getLyrics", {"artist": "Daft Punk", "title": "One More Time"}, tag="lyrics"
        )
        self.assertIsNone(child.text)

    def test_the_text_file_next_to_a_later_row_is_still_found(self):
        self._track("One More Time", os.path.join(self.dir, "not-archived.flac"))
        path = self._file("omt.mp3")
        self._track("One More Time (edit)", path)
        with open(os.path.splitext(path)[0] + ".txt", "w") as f:
            f.write("One more time")
        rv, child = self._make_request(
            "getLyrics", {"artist": "Daft Punk", "title": "One More Time"}, tag="lyrics"
        )
        self.assertIn("One more time", child.text)

    def test_another_users_private_upload_is_not_read(self):
        path = self._file("private.mp3")
        self._track("Secret Song", path, owner=self.alice)
        with open(os.path.splitext(path)[0] + ".txt", "w") as f:
            f.write("private words")
        rv, child = self._make_request(
            "getLyrics",
            self._as_bob(artist="Daft Punk", title="Secret Song"),
            tag="lyrics",
        )
        self.assertIsNone(child.text)


class DownloadTestCase(_Library):
    def _zip_names(self, response):
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.mimetype, "application/zip")
        return sorted(zipfile.ZipFile(io.BytesIO(response.data)).namelist())

    def test_an_album_with_a_track_not_on_disk(self):
        self._track("One", self._file("one.mp3"))
        self._track("Two", os.path.join(self.dir, "not-archived.flac"))
        names = self._zip_names(self._get("download", id=str(self.album.id)))
        self.assertEqual(names, ["one.mp3"])

    def test_a_folder_download_stays_recursive(self):
        sub = Folder.create(
            name="Sub", path=os.path.join(self.dir, "Sub"), root=False, parent=self.root
        )
        os.mkdir(sub.path)
        self._track("One", self._file("one.mp3"))
        self._track("Deep", self._file("deep.mp3", sub), folder=sub)
        self.assertEqual(
            self._zip_names(self._get("download", id=str(self.root.id))), ["deep.mp3", "one.mp3"]
        )
        self.assertEqual(
            self._zip_names(self._get("download", id=str(sub.id))), ["deep.mp3"]
        )

    def test_an_album_name_outside_latin1(self):
        album = Album.create(artist=self.artist, name='日本 "live"; x')
        self._track("One", self._file("one.mp3"), album=album)
        response = self._get("download", id=str(album.id))
        self.assertEqual(self._zip_names(response), ["one.mp3"])
        header = response.headers["Content-Disposition"]
        header.encode("latin-1")  # what the WSGI server does with it
        self.assertTrue(header.startswith("attachment;"))
        self.assertIn("filename*=UTF-8''", header)


class AggregateExceptionTestCase(_Library):
    def test_a_plain_exception_becomes_a_subsonic_error(self):
        from neezer.api.exceptions import AggregateException, GenericError

        with self.request_context("/rest/star.view"):
            exc = AggregateException([ValueError("boom")])
        self.assertEqual(len(exc.exceptions), 1)
        self.assertIsInstance(exc.exceptions[0], GenericError)

    def test_a_failing_star_is_answered_as_subsonic(self):
        track = self._track("One", self._file("one.mp3"))
        with mock.patch.object(
            StarredTrack, "create", side_effect=ValueError("constraint")
        ):
            self._make_request("star", {"id": str(track.id)}, error=0, skip_post=True)


class StreamTestCase(_Library):
    def test_a_range_continuation_is_not_a_new_play(self):
        track = self._track("One", self._file("one.mp3"))
        first = self._get("stream", id=str(track.id))
        self.assertEqual(first.status_code, 200)
        self.assertEqual(Track[track.id].play_count, 1)

        seek = self._get("stream", id=str(track.id), headers={"Range": "bytes=5-"})
        self.assertEqual(seek.status_code, 206)
        self.assertEqual(Track[track.id].play_count, 1)

        # A player that asks for the file from its first byte IS a play.
        again = self._get("stream", id=str(track.id), headers={"Range": "bytes=0-"})
        self.assertEqual(again.status_code, 206)
        self.assertEqual(Track[track.id].play_count, 2)

    def test_a_negative_max_bit_rate_is_no_limit(self):
        track = self._track("One", self._file("one.mp3"))
        response = self._get("stream", id=str(track.id), maxBitRate=-5)
        self.assertEqual(response.status_code, 200)
        with open(track.path, "rb") as f:
            self.assertEqual(response.data, f.read())


class BrowseTestCase(_Library):
    def test_an_artist_without_a_name_does_not_break_the_list(self):
        nameless = Artist.create(name="")
        album = Album.create(artist=nameless, name="X")
        self._track("One", self._file("one.mp3"), album=album)
        rv, child = self._make_request("getArtists", tag="artists")
        self.assertEqual(len(child.findall(f".//{{{NS}}}artist")), 2)

    def test_indexes_without_any_root_folder(self):
        self.root.delete_instance()
        self._make_request("getIndexes", tag="indexes")
        self._make_request("getIndexes", {"ifModifiedSince": ""}, tag="indexes")


class MusicFolderFilterTestCase(_Library):
    def setUp(self):
        super().setUp()
        for n in range(3):
            self._track(f"Daft {n}", self._file(f"t{n}.mp3"))

    def test_search3_lists_each_artist_and_album_once(self):
        rv, child = self._make_request(
            "search3",
            {"query": "D", "musicFolderId": str(self.root.id)},
            tag="searchResult3",
        )
        self.assertEqual(len(child.findall(f"{{{NS}}}artist")), 1)
        self.assertEqual(len(child.findall(f"{{{NS}}}album")), 1)
        self.assertEqual(len(child.findall(f"{{{NS}}}song")), 3)

    def test_starred2_lists_each_artist_and_album_once(self):
        StarredArtist.create(user=self.alice, starred=self.artist)
        StarredAlbum.create(user=self.alice, starred=self.album)
        rv, child = self._make_request(
            "getStarred2", {"musicFolderId": str(self.root.id)}, tag="starred2"
        )
        self.assertEqual(len(child.findall(f"{{{NS}}}artist")), 1)
        self.assertEqual(len(child.findall(f"{{{NS}}}album")), 1)


class PodcastTestCase(_Library):
    def setUp(self):
        super().setUp()
        self.app = self._TestBase__app
        channel = PodcastChannel.create(user=self.alice, url="u", title="Show")
        self.episode = PodcastEpisode.create(channel=channel, title="E", duration=60)

    def test_newest_with_a_negative_count(self):
        # (the element is newer than the 1.12 schema the base validates with)
        response = self._get("getNewestPodcasts", count=-1)
        self.assertEqual(response.status_code, 200)
        xml = etree.fromstring(response.data)
        self.assertEqual(xml.get("status"), "ok")
        self.assertEqual(len(xml[0]), 1)

    def test_download_asks_the_same_grant_as_the_stream(self):
        """A person the grants exclude from Deezer could still make the server
        fetch an episode with its account."""
        from neezer.api import podcast

        self.app.deezer = object()
        try:
            with mock.patch.object(podcast, "queue_episode") as queue:
                with mock.patch.object(podcast, "_deezer_for", return_value=None):
                    self._make_request(
                        "downloadPodcastEpisode",
                        self._as_bob(id=str(self.episode.id)),
                        error=50,
                        skip_post=True,
                    )
                queue.assert_not_called()
                granted = object()
                with mock.patch.object(podcast, "_deezer_for", return_value=granted):
                    self._make_request(
                        "downloadPodcastEpisode",
                        self._as_bob(id=str(self.episode.id)),
                        skip_post=True,
                    )
                queue.assert_called_once_with(granted, self.episode.id)
        finally:
            del self.app.deezer

    def test_create_channel_with_deezer_down_is_a_subsonic_error(self):
        class Down:
            @property
            def dz(self):
                raise RuntimeError("cannot reach Deezer: timed out")

        self.app.deezer = Down()
        try:
            rv = self._make_request(
                "createPodcastChannel",
                {"url": "https://www.deezer.com/episode/123"},
                error=0,
                skip_post=True,
            )
            self.assertNotIn("timed out", rv.get_data(as_text=True))
        finally:
            del self.app.deezer


class PrivateUploadTestCase(_Library):
    def setUp(self):
        super().setUp()
        self.private = self._track("Secret", self._file("s.mp3"), owner=self.alice)
        User.update(last_play=self.private.id, last_play_date=now()).where(
            User.id == self.alice.id
        ).execute()

    def test_now_playing_hides_it_from_others(self):
        rv, child = self._make_request("getNowPlaying", tag="nowPlaying")
        self.assertEqual(len(child), 1)
        rv, child = self._make_request(
            "getNowPlaying", self._as_bob(), tag="nowPlaying"
        )
        self.assertEqual(len(child), 0)

    def test_others_cannot_annotate_it(self):
        tid = str(self.private.id)
        self._make_request("star", self._as_bob(id=tid), error=70, skip_post=True)
        self._make_request(
            "setRating", self._as_bob(id=tid, rating=5), error=70, skip_post=True
        )
        self._make_request("scrobble", self._as_bob(id=tid), error=70, skip_post=True)
        self.assertEqual(StarredTrack.select().count(), 0)
        self.assertEqual(RatingTrack.select().count(), 0)

    def test_the_owner_still_can(self):
        tid = str(self.private.id)
        self._make_request("star", {"id": tid}, skip_post=True)
        self._make_request("setRating", {"id": tid, "rating": 5}, skip_post=True)
        self._make_request("scrobble", {"id": tid}, skip_post=True)
        self.assertEqual(StarredTrack.select().count(), 1)


class StarredCostTestCase(_Library):
    """getStarred(2) paid the caller's star, rating and average PER TRACK
    (3 statements each) although ``Track.prime_subsonic`` loads them for a
    whole list. Counts, not times."""

    N = 40

    def _statements(self, endpoint):
        from neezer.db import db

        count = [0]
        real = db.obj.execute_sql

        def counting(*args, **kwargs):
            count[0] += 1
            return real(*args, **kwargs)

        with mock.patch.object(db.obj, "execute_sql", counting):
            response = self._get(endpoint)
        self.assertEqual(response.status_code, 200)
        return count[0], response.data

    def test_stars_and_ratings_are_loaded_once_for_the_list(self):
        for n in range(self.N):
            track = self._track(f"T{n}", self._file(f"t{n}.mp3"))
            StarredTrack.create(user=self.alice, starred=track)
            if n % 3 == 0:
                RatingTrack.create(user=self.alice, rated=track, rating=4)
                RatingTrack.create(user=self.bob, rated=track, rating=2)
        for endpoint in ("getStarred", "getStarred2"):
            statements, body = self._statements(endpoint)
            # Measured for 40 tracks: 328 statements at first, 211 with the
            # stars and ratings read together, and a fixed count since the
            # rest is too (tests/api/test_list_cost.py).
            self.assertLessEqual(statements, 22, endpoint)
            xml = etree.fromstring(body)
            songs = xml[0].findall(f"{{{NS}}}song")
            self.assertEqual(len(songs), self.N)
            self.assertTrue(all(s.get("starred") for s in songs))
            rated = [s for s in songs if s.get("userRating")]
            self.assertEqual(len(rated), len(range(0, self.N, 3)))
            self.assertEqual({s.get("userRating") for s in rated}, {"4"})
            self.assertEqual({s.get("averageRating") for s in rated}, {"3.0"})
