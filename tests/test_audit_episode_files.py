# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""One file per podcast episode, one picture per show and per album.

Two episodes with the same show, day and title had the same archive name: the
second was renamed over the first, whose row then played the wrong audio.
"""

import os
import shutil
import struct
import tempfile
import threading
import unittest
import wave
from pathlib import Path
from unittest import mock

from neezer.cache import Cache
from neezer.db import Album, PodcastEpisode, Track, User
from neezer.deezer import archive, ids, library

from .test_podcast import MockProvider, episode_obj, show_data
from .testbase import TestBase


class Provider(MockProvider):
    """Every URL is its own audio, and its own size."""

    gate = None

    @staticmethod
    def audio(url):
        return url.encode() * (100 + 40 * int(url[-1]))

    def iter_episode(self, url):
        self.streamed.append(url)
        data = self.audio(url)
        yield data[:100]
        if self.gate is not None:
            self.gate.wait(20)
        yield data[100:]

    def download_episode_to(self, url, dest):
        # As the real one: a ``.part`` of its own, then the rename.
        dest = Path(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.with_name(dest.name + ".part")
        try:
            with open(tmp, "wb") as fh:
                for chunk in self.iter_episode(url):
                    fh.write(chunk)
            tmp.replace(dest)
        except BaseException:
            tmp.unlink()
            raise

    def fetch_cover(self, md5):
        return f"cover {md5}".encode()


def url(n):
    return f"https://host.example/{n}"


def read(path):
    with open(path, "rb") as fh:
        return fh.read()


def files_under(root):
    return sorted(
        os.path.join(d, f) for d, _s, fs in os.walk(root) for f in fs if f.endswith((".mp3", ".part"))
    )


class _Base(TestBase):
    def setUp(self):
        super().setUp()
        self.dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        self.user = User.get(name="alice")

    def shows(self, *shows):
        """``shows``: ``(show id, name, [(episode id, title)])``."""
        self.provider = Provider(
            self.dir,
            {
                sid: (
                    dict(show_data(sid, name), SHOW_ART_MD5=f"art{sid}"),
                    [episode_obj(eid, title, url=url(eid)) for eid, title in eps],
                )
                for sid, name, eps in shows
            },
        )
        for sid, _name, _eps in shows:
            archive.import_show(self.provider, self.user, sid)

    def two(self):
        self.shows(("100", "Le journal", [(1, "Journal"), (2, "Journal")]))
        return self.ep(1), self.ep(2)

    def ep(self, eid):
        return PodcastEpisode[ids.episode_uuid(str(eid))]

    def live(self, episode):
        _mime, gen = archive.open_live_episode_stream(self.provider, episode)
        return b"".join(gen)

    def assertEachItsOwn(self, *eids):
        paths = set()
        for eid in eids:
            row = self.ep(eid)
            self.assertEqual(row.status, "completed")
            self.assertEqual(read(row.path), Provider.audio(url(eid)), f"episode {eid} plays another")
            paths.add(os.path.realpath(row.path))
        self.assertEqual(len(paths), len(eids))
        self.assertEqual(files_under(self.dir), sorted(paths))  # and no partial left


class PublishTestCase(_Base):
    def test_two_episodes_of_one_name_keep_their_own_audio(self):
        one, two = self.two()
        archive.ensure_episode_archived(self.provider, one)
        first = self.ep(1).path
        archive.ensure_episode_archived(self.provider, two)
        self.assertEachItsOwn(1, 2)
        # The name every existing archive uses is unchanged for the first.
        self.assertEqual(
            first,
            library.episode_archive_path(self.dir, "Le journal", one.publish_date, "Journal"),
        )
        self.assertIn("[2]", os.path.basename(self.ep(2).path))

    def test_a_live_play_sends_and_keeps_its_own_episode(self):
        one, two = self.two()
        self.assertEqual(self.live(one), Provider.audio(url(1)))
        self.assertEqual(self.live(two), Provider.audio(url(2)))
        self.assertEachItsOwn(1, 2)
        # Played again from a row read before the archive: the file, no fetch.
        self.assertEqual(self.live(two), Provider.audio(url(2)))
        self.assertEqual(len(self.provider.streamed), 2)

    def test_two_shows_of_one_name(self):
        self.shows(("100", "Info", [(1, "Matin")]), ("200", "Info", [(2, "Matin")]))
        archive.ensure_episode_archived(self.provider, self.ep(1))
        archive.ensure_episode_archived(self.provider, self.ep(2))
        self.assertEachItsOwn(1, 2)

    def test_two_archivings_at_once(self):
        # Three episodes, by both ways, all downloading before any publishes.
        self.shows(("100", "Le journal", [(n, "Journal") for n in (1, 2, 3)]))
        rows = [self.ep(n) for n in (1, 2, 3)]
        self.provider.gate = threading.Barrier(3)
        failures = []

        def go(row, live):
            from neezer.db import close_connection, open_connection

            open_connection(reuse=True)
            try:
                if live:
                    self.live(row)
                else:
                    archive.ensure_episode_archived(self.provider, row)
            except Exception as exc:
                failures.append(exc)
            finally:
                close_connection()

        threads = [
            threading.Thread(target=go, args=(row, n == 1)) for n, row in enumerate(rows)
        ]
        for t in threads:
            t.start()
        for t in threads:
            t.join(30)
        self.assertEqual(failures, [])
        self.assertEachItsOwn(1, 2, 3)

    def test_a_disk_that_ignores_case(self):
        self.shows(("100", "Show", [(1, "Hello"), (2, "HELLO")]))
        archive.ensure_episode_archived(self.provider, self.ep(1))
        # This disk minds the case: make the calls that look at it not to.
        real_open, real_isfile = os.open, os.path.isfile

        def there(path):
            path = str(path)
            folder = os.path.dirname(path)
            names = os.listdir(folder) if os.path.isdir(folder) else []
            for name in names:
                if name.casefold() == os.path.basename(path).casefold():
                    return os.path.join(folder, name)
            return path

        with mock.patch("os.open", lambda p, *a, **k: real_open(there(p), *a, **k)), \
             mock.patch("os.path.isfile", lambda p: real_isfile(there(p))):
            archive.ensure_episode_archived(self.provider, self.ep(2))
        self.assertEachItsOwn(1, 2)

    def test_a_file_nobody_claims_is_never_overwritten(self):
        one, two = self.two()
        base = library.episode_archive_path(self.dir, "Le journal", one.publish_date, "Journal")
        os.makedirs(os.path.dirname(base))
        with open(base, "wb") as fh:
            fh.write(b"whose?")
        archive.ensure_episode_archived(self.provider, one)
        self.assertEqual(read(base), b"whose?")
        self.assertEqual(read(self.ep(1).path), Provider.audio(url(1)))

    def test_a_restart_between_the_rename_and_the_row_costs_no_download(self):
        self.shows(("100", "Show", [(1, "Alone")]))
        archive.ensure_episode_archived(self.provider, self.ep(1))
        path = self.ep(1).path
        PodcastEpisode.update(path=None, status="downloading").execute()
        archive.ensure_episode_archived(self.provider, self.ep(1))
        self.assertEqual(self.ep(1).path, path)
        self.assertEqual(len(self.provider.streamed), 1)

    def test_a_failed_download_leaves_nothing(self):
        one, _two = self.two()
        with mock.patch.object(self.provider, "iter_episode", side_effect=OSError("cut")):
            with self.assertRaises(OSError):
                archive.ensure_episode_archived(self.provider, one)
        self.assertEqual(self.ep(1).status, "error")
        self.assertEqual(files_under(self.dir), [])


class HealTestCase(_Base):
    """An upgraded database: rows an older version left on one file."""

    def shared(self, content, *rows):
        """``rows``: ``(episode id, duration, recorded bitrate)``."""
        path = library.episode_archive_path(
            self.dir, "Le journal", self.ep(rows[0][0]).publish_date, "Journal"
        )
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as fh:
            fh.write(content)
        for eid, duration, bitrate in rows:
            PodcastEpisode.update(
                path=path, duration=duration, bitrate=bitrate, status="completed"
            ).where(PodcastEpisode.id == ids.episode_uuid(str(eid))).execute()
        return path

    def heal(self, cache=None):
        from neezer.deezer import episodefiles

        return episodefiles.heal_shared_files(cache)

    def test_the_last_one_fetched_owns_the_file(self):
        self.two()
        data = b"x" * (128 * 1000 // 8 * 60)  # 60 s at 128 kbit/s: the second's
        path = self.shared(data, (1, 90, 128), (2, 60, 128))
        cache = Cache(os.path.join(self.dir, "cache"), 10**7)
        for n in (1, 2):
            cache.set(f"episode-{self.ep(n).id}-opus64.ogg", b"wrong")
        self.assertEqual(self.heal(cache), {"healed": 1, "unknown": 0})
        self.assertEqual((self.ep(1).path, self.ep(1).status), (None, "new"))
        self.assertEqual(self.ep(2).path, path)
        self.assertEqual(read(path), data)
        # Used seconds ago, so protected from a prune: still dropped, being wrong.
        self.assertFalse(cache.has(f"episode-{self.ep(1).id}-opus64.ogg"))
        self.assertTrue(cache.has(f"episode-{self.ep(2).id}-opus64.ogg"))
        self.assertEqual(self.heal(cache), {"healed": 0, "unknown": 0})
        # And the next play fetches the right audio, under its own name.
        archive.ensure_episode_archived(self.provider, self.ep(1))
        self.assertEqual(read(self.ep(1).path), Provider.audio(url(1)))
        self.assertEqual(read(path), data)

    def test_the_measured_length_decides_when_the_bitrate_cannot(self):
        self.two()
        sound = os.path.join(self.dir, "a.wav")
        with wave.open(sound, "wb") as fh:
            fh.setnchannels(1)
            fh.setsampwidth(2)
            fh.setframerate(8000)
            fh.writeframes(struct.pack("<h", 0) * 8000 * 12)
        path = self.shared(read(sound), (1, 12, 320), (2, 40, 320))
        self.assertEqual(self.heal(), {"healed": 1, "unknown": 0})
        self.assertEqual(self.ep(1).path, path)
        self.assertIsNone(self.ep(2).path)

    def test_when_nothing_tells_nothing_is_touched(self):
        self.two()
        path = self.shared(b"not audio", (1, 60, 1), (2, 60, 1))
        self.assertEqual(self.heal(), {"healed": 0, "unknown": 1})
        self.assertEqual([self.ep(1).path, self.ep(2).path], [path, path])


class SleeveTestCase(_Base):
    def test_two_shows_of_one_name_keep_their_faces(self):
        self.shows(("100", "Info", [(1, "A")]), ("200", "Info", [(2, "B")]))
        for n in (1, 2):
            archive.ensure_episode_archived(self.provider, self.ep(n))
        cache = Cache(os.path.join(self.dir, "cache"), 10**7)
        for sid in ("100", "200"):
            path = archive.deezer_cover_path(None, cache, str(ids.show_uuid(sid)), self.dir)
            self.assertEqual(read(path), f"cover art{sid}".encode())

    def _track(self, sid, alb, title="T"):
        root = library.get_root_folder(self.dir)
        return library.upsert_track(
            {
                "SNG_ID": str(sid), "SNG_TITLE": title, "ART_ID": "1", "ART_NAME": "Artist",
                "ALB_ID": str(alb), "ALB_TITLE": "Same name", "ALB_PICTURE": f"md5{alb}",
                "DURATION": "30", "TRACK_NUMBER": "1", "DISK_NUMBER": "1",
            },
            root,
            "FLAC",
        )

    def _archive(self, track, fmt="FLAC"):
        info = {"ALB_PICTURE": f"md5{Album[track.album_id].deezer_id}", "SNG_ID": track.deezer_id}
        self.provider.download_to = lambda u, s, dest: Path(dest).write_bytes(u.encode())
        with mock.patch.object(
            archive, "_resolve_or_flag", lambda p, t: (f"audio {t.deezer_id}", fmt, info, t.deezer_id)
        ), mock.patch.object(archive, "tag_file"), mock.patch.object(
            library, "refresh_track_metadata"
        ), mock.patch("neezer.deezer.analysis.queue_analysis"), mock.patch(
            "neezer.deezer.lyrics.ensure_lyrics"
        ):
            archive.ensure_archived(self.provider, track)
        return Track[track.id]

    def test_two_albums_in_one_folder_keep_their_sleeves(self):
        self.shows()
        a, b = self._track(1, 10), self._track(2, 20)
        self.assertEqual(a.folder_id, b.folder_id)
        self._archive(a)
        self._archive(b)
        cache = Cache(os.path.join(self.dir, "cache"), 10**7)
        for t in (a, b):
            path = archive.deezer_cover_path(None, cache, str(t.album_id), self.dir)
            self.assertEqual(read(path), f"cover md5{Album[t.album_id].deezer_id}".encode())
        # One album alone in its folder keeps its cover.jpg beside the sound.
        Track.delete().where(Track.id == b.id).execute()
        self.assertTrue(library.album_cover_file(Album[a.album_id]).endswith("cover.jpg"))

    def test_a_title_found_as_mp3_lands_on_nobodys_file(self):
        self.shows()
        track = self._track(1, 10, "Song")
        taken = os.path.splitext(track.path)[0] + ".mp3"
        os.makedirs(os.path.dirname(taken))
        with open(taken, "wb") as fh:
            fh.write(b"a person's file")
        track = self._archive(track, "MP3_320")
        self.assertEqual(read(taken), b"a person's file")
        self.assertEqual(read(track.path), b"audio 1")
        self.assertTrue(track.path.endswith("Song (1).mp3"))


if __name__ == "__main__":
    unittest.main()
