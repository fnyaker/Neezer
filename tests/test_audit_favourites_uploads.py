# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Four P3 of the server audit: the cover of an album somebody else also has a
private upload in, the heart of a playlist to import, the bulk deletion's Deezer
lane, and the upload quota of two uploads at once."""

import os
import threading
from io import BytesIO
from unittest import mock

from peewee import OperationalError
from werkzeug.datastructures import FileStorage

from deezerpy import _throttle
from deezerpy.errors import DeezerUnavailable
from neezer.db import (
    Meta, Playlist, StarredPlaylist, Track, User, close_connection, now, open_connection,
)
from neezer.deezer import accounts, ids, library, local, workload
from neezer.managers.user import UserManager

from .test_covers_store import _jpeg
from .test_detach_a import _AppCase

WAIT = 15


class _Case(_AppCase):
    def setUp(self):
        super().setUp()
        for name in ("bob", "carol"):
            UserManager.add(name, "Pa55word" + name)
        self.bob = User.get(name="bob")
        self.carol = User.get(name="carol")

    def as_user(self, name):
        client = self.app.test_client()
        rv = client.post("/api/login", json={"username": name, "password": "Pa55word" + name})
        self.assertEqual(rv.status_code, 200)
        return client


class SharedAlbumCoverTestCase(_Case):
    def _row(self, owner, name, album=None):
        root = library.get_root_folder(self.archive)
        folder = library.get_album_folder(root, name, "Album")
        album = album or local._local_album(local._local_artist("Artist"), "Album")
        return Track.create(
            title=name, artist=album.artist, album=album, path=os.path.join(folder.path, "t.mp3"),
            root_folder=root, folder=folder, disc=1, number=1, duration=1, has_art=False,
            bitrate=128, last_modification=1, owner=owner,
        )

    def test_a_private_upload_listed_first_does_not_hide_the_album(self):
        first = self._row(self.carol, "Private")
        mine = self._row(None, "Shared", first.album)
        self.assertEqual(first.album.tracks.first().id, first.id)
        library.save_album_cover(mine.folder, _jpeg())
        rv = self.as_user("bob").get(f"/api/cover/{first.album_id}")
        self.assertEqual((rv.status_code, rv.data), (200, _jpeg()))

    def test_only_what_the_caller_may_read_is_looked_at(self):
        first = self._row(self.carol, "Private")
        library.save_album_cover(first.folder, b"carol's picture")
        bob = self.as_user("bob")
        self.assertEqual(bob.get(f"/api/cover/{first.album_id}").status_code, 404)
        self._row(None, "Shared", first.album)
        self.assertNotIn(b"carol", bob.get(f"/api/cover/{first.album_id}").data)
        rv = self.as_user("carol").get(f"/api/cover/{first.album_id}")
        self.assertEqual(rv.data, b"carol's picture")


class _Playlists:
    """The provider calls behind a heart, held until the test lets them go."""

    archive_dir = None
    default_quality = "FLAC"

    def __init__(self):
        self.gate = threading.Event()
        self.entered = threading.Semaphore(0)
        self.lock = threading.Lock()
        self.asked, self.inside, self.peak = [], 0, 0
        self.lanes = set()
        self.fail = None

    def get_playlist_tracks(self, pid):
        with self.lock:
            self.asked.append(str(pid))
            self.lanes.add(_throttle.current_priority())
            self.inside += 1
            self.peak = max(self.peak, self.inside)
        self.entered.release()
        self.gate.wait(WAIT)
        with self.lock:
            self.inside -= 1
        if self.fail is not None:
            raise self.fail
        return []


class PlaylistHeartTestCase(_Case):
    def setUp(self):
        super().setUp()
        self.provider = _Playlists()
        self.provider.archive_dir = self.archive
        patch = mock.patch.object(accounts, "serving", lambda *a: (self.provider, False))
        patch.start()
        self.addCleanup(patch.stop)
        # The real background path, not the tests' synchronous one.
        self.app.testing = False
        self.client = self.as_user("bob")

    def tearDown(self):
        try:
            self.provider.gate.set()
            self._idle()  # before the database goes
        finally:
            super().tearDown()

    def _idle(self):
        from neezer.webui import favimport

        done = threading.Thread(target=favimport._queue.join, daemon=True)
        done.start()
        done.join(WAIT)
        self.assertFalse(done.is_alive(), "the imports never ended")

    def heart(self, pid, on=True, title="Liste"):
        return self.client.post(
            "/api/favorite/playlist", json={"deezer_id": str(pid), "on": on, "title": title}
        )

    def pending(self):
        return self.client.get("/api/favorites/pending").get_json()["pending"]

    def starred(self):
        return {
            s.starred_id for s in StarredPlaylist.select().where(StarredPlaylist.user == self.bob)
        }

    def test_ten_hearts_are_two_imports_at_a_time_in_the_background_lane(self):
        for pid in range(1, 11):
            self.assertEqual(self.heart(pid).status_code, 200)
        self.assertEqual(self.heart(1).status_code, 200)  # twice is once
        for _ in range(2):
            self.assertTrue(self.provider.entered.acquire(timeout=WAIT))
        self.assertEqual(len(self.pending()), 10)
        self.assertEqual({p["state"] for p in self.pending()}, {"waiting"})
        self.provider.gate.set()
        self._idle()
        self.assertEqual(self.provider.peak, 2)
        self.assertEqual(sorted(self.provider.asked, key=int), [str(n) for n in range(1, 11)])
        self.assertEqual(self.provider.lanes, {_throttle.BULK})
        self.assertEqual(self.starred(), {ids.playlist_uuid(n) for n in range(1, 11)})
        self.assertEqual(self.pending(), [])

    def test_a_busy_database_when_the_star_goes_in_does_not_lose_the_heart(self):
        create, refused = StarredPlaylist.create, []

        def busy_once(**row):
            if not refused:
                refused.append(row)
                raise OperationalError("database is locked")
            return create(**row)

        self.provider.gate.set()
        with mock.patch.object(StarredPlaylist, "create", busy_once):
            self.heart(7)
            self._idle()
        self.assertEqual(len(refused), 1)
        self.assertEqual((self.pending(), self.starred()), ([], {ids.playlist_uuid(7)}))

    def test_somebody_writing_in_the_middle_of_the_import_only_waits(self):
        """Another connection commits between the import's reads and its writes:
        SQLite refused the import at once, three times out of three."""
        from neezer.deezer.importer import DeezerImporter

        upsert, tries, wrote = DeezerImporter._upsert_tracks, [], []

        def meanwhile(importer, raw):
            tries.append(1)
            Playlist.select().count()  # the import has read

            def write():
                with self.app.app_context():
                    open_connection(reuse=True)
                    try:
                        Meta.create(key=f"meanwhile{len(tries)}", value="x")
                        wrote.append(1)
                    finally:
                        close_connection()

            other = threading.Thread(target=write, daemon=True)
            other.start()
            other.join(1.0)  # written now, or waiting for the import to end
            others.append(other)
            return upsert(importer, raw)

        others = []
        self.provider.gate.set()
        with mock.patch.object(DeezerImporter, "_upsert_tracks", meanwhile):
            self.heart(7)
            self._idle()
        for other in others:
            other.join(WAIT)
        self.assertEqual((len(tries), len(wrote)), (1, 1))
        self.assertEqual((self.pending(), self.starred()), ([], {ids.playlist_uuid(7)}))

    def test_a_failure_is_kept_with_its_cause_until_it_is_tried_again(self):
        self.provider.gate.set()
        self.provider.fail = DeezerUnavailable("down")
        self.heart(7, title="Ma liste")
        self._idle()
        self.assertEqual(
            self.pending(),
            [{"deezer_id": "7", "title": "Ma liste", "state": "failed",
              "error": "Deezer est injoignable"}],
        )
        # Nobody else's business.
        self.assertEqual(self.as_user("carol").get("/api/favorites/pending").get_json(), {"pending": []})
        self.provider.fail = None
        self.heart(7, title="Ma liste")
        self._idle()
        self.assertEqual((self.pending(), self.starred()), ([], {ids.playlist_uuid(7)}))

    def test_a_heart_taken_back_is_not_put_back_by_the_import(self):
        self.heart(7)
        self.assertTrue(self.provider.entered.acquire(timeout=WAIT))
        self.assertEqual(self.heart(7, on=False).get_json()["favorite"], False)
        self.provider.gate.set()
        self._idle()
        self.assertEqual((self.pending(), self.starred()), ([], set()))

    def test_a_restart_resumes_what_waited_and_not_what_failed(self):
        from neezer.webui import favimport

        for pid, extra in ((7, {}), (8, {"e": "Deezer est injoignable"})):
            favimport._write(
                favimport._key(self.bob.id, pid),
                {"u": str(self.bob.id), "d": str(pid), "t": "Liste", **extra},
            )
        self.provider.gate.set()
        self.assertEqual(favimport.resume(self.app), 1)
        self._idle()
        self.assertEqual(self.provider.asked, ["7"])
        self.assertEqual(self.starred(), {ids.playlist_uuid(7)})

    def test_the_queue_is_bounded_and_says_so(self):
        from neezer.webui import favimport

        with mock.patch.object(favimport, "PER_USER_MAX", 3):
            codes = [self.heart(n).status_code for n in range(1, 5)]
            self.assertEqual(codes, [200, 200, 200, 429])
        self.assertEqual(len(self.pending()), 3)

    def test_an_entry_fits_the_columns(self):
        from neezer.webui import favimport

        self.provider.gate.set()
        self.provider.fail = RuntimeError("x" * 500)
        self.heart("9" * 19, title="\N{MUSICAL NOTE}é\"\\" * 100)
        self._idle()
        self.assertEqual(self.pending()[0]["state"], "failed")
        row = Meta.get(Meta.key == favimport._key(self.bob.id, "9" * 19))
        self.assertLessEqual(len(row.key), 32)
        self.assertLessEqual(len(row.value), 256)

    def test_a_title_full_of_quotes_fits_too(self):
        from neezer.webui import favimport

        cause = "Deezer refuse cette playlist : elle est privée ou supprimée"
        entry = {"u": str(self.bob.id), "d": "9" * 18, "t": '"' * favimport.TITLE_MAX, "e": cause}
        favimport._write("favpl:x", entry)
        self.assertLessEqual(len(Meta["favpl:x"].value), 256)
        self.assertEqual(favimport._read("favpl:x")["e"], cause)



class BulkDeletionLaneTestCase(_Case):
    def test_it_asks_deezer_in_the_bulk_lane_and_waits_for_a_play(self):
        from neezer.deezer.provider import TrackUnavailable
        from neezer.webui import availability

        root = library.get_root_folder(self.archive)
        track = library.upsert_track(
            {"SNG_ID": "80", "SNG_TITLE": "Gone", "ART_ID": "1", "ART_NAME": "A",
             "ALB_ID": "2", "ALB_TITLE": "B", "DURATION": "3"}, root, "FLAC",
        )
        Track.update(unavailable=now()).execute()
        lanes = []

        def resolve(*_a, **_k):
            lanes.append((_throttle.current_priority(), workload.foreground_busy()))
            raise TrackUnavailable("gone")

        waits = []
        real = workload.quiet_wait
        job = availability._new_job("delete-many", self.bob.id)
        availability._jobs[job].update(total=1, done=0, deleted=[], kept=[], missing=[])
        with mock.patch.object(self.app.deezer, "resolve", resolve), mock.patch.object(
            workload, "quiet_wait", lambda *a: (waits.append(1), real(*a))
        ):
            worker = threading.Thread(
                target=availability._run_delete_many,
                args=(self.app, job, [("80", track.id)], self.bob.id, True),
            )
            worker.start()
            worker.join(WAIT)
        self.assertEqual(availability._jobs[job]["deleted"], ["80"])
        self.assertEqual(lanes, [(_throttle.BULK, False)])
        self.assertGreaterEqual(len(waits), 1)


class ConcurrentUploadTestCase(_Case):
    def setUp(self):
        super().setUp()
        # 250 bytes for each person.
        rv = self.client.post("/api/settings", json={"upload_quota_gb": 250 / 1024**3})
        self.assertEqual(rv.status_code, 200)
        tag = mock.Mock(
            artist="Up", albumartist=None, album="Al", genre=None, title="Song", disc=1,
            track=1, year=None, length=10.0, bitrate=128000, images=[],
        )
        patch = mock.patch.object(local, "_load_tag", lambda path: tag)
        patch.start()
        self.addCleanup(patch.stop)

    def upload(self, client, *names, size=200):
        return client.post(
            "/api/upload",
            data={"files": [(BytesIO(n[:1].encode() * size), n) for n in names]},
            content_type="multipart/form-data",
        ).get_json()

    def _held(self, first):
        """``first`` runs up to the writing of its file, and waits there."""
        writing, go, out = threading.Event(), threading.Event(), {}
        real = FileStorage.save

        def save(storage, dst, *a, **k):
            if threading.current_thread() is thread:
                writing.set()
                go.wait(WAIT)
            return real(storage, dst, *a, **k)

        def run():
            out["rv"] = first()

        thread = threading.Thread(target=run)
        patch = mock.patch.object(FileStorage, "save", save)
        patch.start()
        self.addCleanup(patch.stop)
        thread.start()
        self.assertTrue(writing.wait(WAIT))

        def finish():
            go.set()
            thread.join(WAIT)
            return out["rv"]

        return finish

    def _bytes(self, user):
        folder = os.path.join(self.archive, "Uploads", str(user.id))
        return sum(os.path.getsize(os.path.join(folder, f)) for f in os.listdir(folder) if f.endswith(".mp3"))

    def test_two_uploads_at_once_share_one_quota(self):
        one, two = self.as_user("bob"), self.as_user("bob")
        finish = self._held(lambda: self.upload(one, "a.mp3"))
        # The first is still being written: nothing of it counts on the disk.
        refused = self.upload(two, "b.mp3")
        self.assertEqual((refused["count"], refused["quota_exceeded"]), (0, True))
        # Another person's upload is not held up, nor counted with it.
        self.assertEqual(self.upload(self.as_user("carol"), "c.mp3")["count"], 1)
        self.assertEqual(finish()["count"], 1)
        self.assertLessEqual(self._bytes(self.bob), 250)

    def test_what_was_not_kept_is_given_back(self):
        bob = self.as_user("bob")
        with mock.patch.object(local, "_load_tag", lambda path: None):
            self.assertEqual(self.upload(bob, "bad.mp3")["used"], 0)
        with mock.patch.object(FileStorage, "save", side_effect=OSError("disk full")):
            self.app.config["PROPAGATE_EXCEPTIONS"] = False
            self.app.testing = False
            bob.post(
                "/api/upload", data={"files": [(BytesIO(b"x" * 200), "x.mp3")]},
                content_type="multipart/form-data",
            )
        self.assertEqual(self._bytes(self.bob), 0)
        self.assertEqual(self.upload(bob, "good.mp3")["count"], 1)
        from neezer.webui import uploadquota

        self.assertEqual(uploadquota._ledgers, {})

    def test_two_uploads_of_one_name_are_two_files(self):
        one, two = self.as_user("bob"), self.as_user("bob")
        finish = self._held(lambda: self.upload(one, "a.mp3", size=100))
        self.assertEqual(self.upload(two, "a.mp3", size=50)["count"], 1)
        self.assertEqual(finish()["count"], 1)
        self.assertEqual(self._bytes(self.bob), 150)
