# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The YouTube fallback, offline.

What it promises is mostly about what it does NOT do — ask YouTube — so most of
these count the requests: a search is one request and is not repeated, a hit
costs nothing until it is played, a prefetch never fetches, and a played track
is fetched once and then served from disk. The audio the fake download hands
over is a real Ogg Opus file written by ffmpeg, so the remux-and-serve path,
the tagging and the transcode run on the real thing.
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

from neezer import downloads
from neezer.config import DefaultConfig
from neezer.db import StarredTrack, Track, now, release_database
from neezer.deezer import youtube as yt
from neezer.managers.user import UserManager
from neezer.web import create_application

HAS_FFMPEG = shutil.which("ffmpeg") is not None

RAW = [
    {
        "videoId": "fa5IWHDbftI",
        "title": "One More Time",
        "artists": [{"name": "Daft Punk", "id": "UCRr1xG_2WIDs18a6cIiCxeA"}],
        "album": {"name": "Discovery", "id": "MPREb_7ltM34kr0mH"},
        "duration_seconds": 321,
        "isExplicit": False,
        "thumbnails": [
            {"url": "https://lh3.googleusercontent.com/x=w60-h60-l90-rj", "width": 60},
            {"url": "https://lh3.googleusercontent.com/x=w120-h120-l90-rj", "width": 120},
        ],
    },
    {
        "videoId": "AIKwmk4mnNw",
        "title": "One More Time (feat. Alida)",
        "artists": [{"name": "Robin Schulz", "id": "UCI"}, {"name": "Felix Jaehn", "id": "UCJ"}],
        "album": None,
        "duration_seconds": 200,
        "thumbnails": [],
    },
    # Not a usable hit: an id that would not survive into a URL.
    {"videoId": "../etc/passwd", "title": "evil"},
]


class FakeYTMusic:
    def __init__(self, answer=RAW, error=None):
        self.calls = []
        self.answer = answer
        self.error = error

    def search(self, query, filter=None, limit=None):
        self.calls.append((query, filter))
        if self.error:
            raise self.error
        return self.answer


def _opus(path, seconds=3, kbps=128):
    subprocess.run(
        [
            "ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi",
            "-i", f"sine=frequency=440:duration={seconds}",
            "-ac", "2", "-c:a", "libopus", "-b:a", f"{kbps}k", "-f", "ogg", "-y", path,
        ],
        check=True,
    )


class YoutubeTestCase(unittest.TestCase):
    def setUp(self):
        yt.reset()
        self.fd, self.db_path = tempfile.mkstemp()
        self.cache = tempfile.mkdtemp()
        self.archive = tempfile.mkdtemp()
        db_path, cache, archive = self.db_path, self.cache, self.archive

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri="sqlite:///" + db_path)
                self.WEBAPP = dict(self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True)
                self.DEEZER = dict(getattr(self, "DEEZER", {}), archive_dir=archive, enabled=False)

        self.app = create_application(Config())
        self.app.deezer = None
        UserManager.add("alice", "Alic3", admin=True)
        UserManager.add("bob", "B0bb", admin=False)
        self.client = self.app.test_client()

        self.fake = FakeYTMusic()
        p = mock.patch.object(yt, "_client", lambda: self.fake)
        p.start()
        self.addCleanup(p.stop)
        p = mock.patch.object(yt, "installed", lambda: True)
        p.start()
        self.addCleanup(p.stop)
        # The art is Google's CDN: never reached from a test.
        self.thumbs = []
        p = mock.patch.object(yt, "fetch_thumbnail", lambda url: self.thumbs.append(url) or None)
        p.start()
        self.addCleanup(p.stop)
        # The whole-track analysis a new archive queues runs on a thread of its
        # own, past the end of the test; it has its own tests.
        p = mock.patch("neezer.deezer.analysis.queue_analysis", lambda *a, **k: None)
        p.start()
        self.addCleanup(p.stop)
        self.downloads = []

    def tearDown(self):
        release_database()
        yt.reset()
        shutil.rmtree(self.cache, ignore_errors=True)
        shutil.rmtree(self.archive, ignore_errors=True)
        os.close(self.fd)
        os.remove(self.db_path)

    def _login(self, who="alice", pw="Alic3"):
        rv = self.client.post("/api/login", json={"username": who, "password": pw})
        self.assertEqual(rv.status_code, 200)

    def _fake_download(self, kbps=128, error=None):
        def download(video_id, workdir):
            self.downloads.append(video_id)
            if error is not None:
                raise error
            out = os.path.join(workdir, f"{video_id}.opus")
            _opus(out, kbps=kbps)
            return out

        p = mock.patch.object(yt, "_download", download)
        p.start()
        self.addCleanup(p.stop)

    def _search(self, q="daft punk one more time"):
        rv = self.client.get("/api/youtube/search", query_string={"q": q})
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        return rv.get_json()["tracks"]

    # -- searching ------------------------------------------------------------

    def test_a_search_is_one_request_and_is_not_repeated(self):
        self._login()
        first = self._search()
        self.assertEqual(self.fake.calls, [("daft punk one more time", "songs")])
        # The same words, spaced and cased differently: the cached answer.
        again = self._search("  Daft PUNK one more   time ")
        self.assertEqual(len(self.fake.calls), 1)
        self.assertEqual(first, again)
        # The unusable id never made it into an answer.
        self.assertEqual([t["youtube_id"] for t in first], ["fa5IWHDbftI", "AIKwmk4mnNw"])

    def test_an_empty_answer_is_remembered_too(self):
        self._login()
        self.fake.answer = []
        self.assertEqual(self._search("nothing at all"), [])
        self.assertEqual(self._search("nothing at all"), [])
        self.assertEqual(len(self.fake.calls), 1)

    def test_a_hit_is_shaped_like_a_track_under_its_future_id(self):
        self._login()
        hit = self._search()[0]
        tid = str(yt.track_uuid("fa5IWHDbftI"))
        self.assertEqual(hit["deezer_id"], tid)
        self.assertEqual(hit["source"], "youtube")
        self.assertEqual(hit["bitrate"], 0)
        self.assertEqual(hit["duration"], 321)
        self.assertEqual(hit["album"]["title"], "Discovery")
        self.assertEqual(hit["album"]["cover"], "/api/cover/" + tid)
        # No page to open behind these names: no ids for the SPA to link.
        self.assertEqual(hit["album"]["deezer_id"], "")
        self.assertEqual({a["deezer_id"] for a in hit["artists"]}, {""})
        two = self._search()[1]
        self.assertEqual(two["display_artist"], "Robin Schulz, Felix Jaehn")
        # No album: its own title stands in.
        self.assertEqual(two["album"]["title"], "One More Time (feat. Alida)")
        # Nothing was created by searching.
        with self.app.app_context():
            self.assertEqual(Track.select().count(), 0)

    def test_the_art_is_asked_for_square_and_large(self):
        self.assertEqual(
            yt.normalize_hit(RAW[0])["thumb"], "https://lh3.googleusercontent.com/x=w544-h544-l90-rj"
        )

    def test_a_refusal_leaves_youtube_alone(self):
        self._login()
        self.fake.error = RuntimeError("HTTP Error 429: Too Many Requests")
        rv = self.client.get("/api/youtube/search", query_string={"q": "a"})
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-unreachable")
        # The next search does not even ask.
        rv = self.client.get("/api/youtube/search", query_string={"q": "b"})
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(len(self.fake.calls), 1)
        held, left, _ = yt.held()
        self.assertTrue(held)
        self.assertGreater(left, 600)
        self.assertGreater(int(rv.headers["Retry-After"]), 600)

    def test_the_admin_switch_turns_it_off_for_everyone(self):
        self._login()
        rv = self.client.put("/api/youtube/settings", json={"enabled": False})
        self.assertEqual(rv.get_json()["enabled"], False)
        self.client.post("/api/logout")
        self._login("bob", "B0bb")
        rv = self.client.get("/api/youtube/search", query_string={"q": "a"})
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-disabled")
        self.assertEqual(self.fake.calls, [])
        # A guest cannot switch it back.
        self.assertEqual(
            self.client.put("/api/youtube/settings", json={"enabled": True}).status_code, 403
        )

    # -- playing --------------------------------------------------------------

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_a_first_play_fetches_once_then_plays_from_disk(self):
        self._fake_download(kbps=128)
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.mimetype, "audio/ogg")
        self.assertEqual(rv.get_data()[:4], b"OggS")
        rv.close()
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])
        with self.app.app_context():
            row = Track.get_by_id(tid)
            self.assertEqual(row.youtube_id, "fa5IWHDbftI")
            self.assertIsNone(row.deezer_id)
            self.assertTrue(os.path.isfile(row.path))
            self.assertIn(os.sep + "YouTube" + os.sep, row.path)
            self.assertTrue(row.path.endswith("One More Time [fa5IWHDbftI].opus"))
            self.assertGreater(row.last_modification, 0)
            # The file's real rate, not the asked-for one (a 3 s sine at 128k
            # comes out somewhat under it: Opus VBR on a pure tone).
            self.assertTrue(40 <= row.bitrate <= 200, row.bitrate)
            sidecar = os.path.splitext(row.path)[0] + ".json"
            with open(sidecar) as fh:
                self.assertIn('"video_id": "fa5IWHDbftI"', fh.read())
            from mutagen.oggopus import OggOpus

            tags = OggOpus(row.path)
            self.assertEqual(tags["title"], ["One More Time"])
            self.assertEqual(tags["album"], ["Discovery"])
        # Again: from disk, no second fetch.
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 200)
        rv.close()
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_the_file_is_served_as_is_unless_less_is_asked(self):
        self._fake_download(kbps=128)
        self._login()
        tid = self._search()[0]["deezer_id"]
        self.client.get(f"/api/stream/{tid}").close()
        with self.app.app_context():
            row = Track.get_by_id(tid)
            size, source = os.path.getsize(row.path), row.bitrate
        # About what it holds, or more: the file itself, byte for byte.
        for q in ("OPUS_320", "OPUS_128", ""):
            rv = self.client.get(f"/api/stream/{tid}", query_string={"q": q} if q else {})
            body = rv.get_data()
            rv.close()
            self.assertEqual(len(body), size, q)
            self.assertEqual(rv.headers["X-NS-Source-Bitrate"], str(source))
        # Less: a transcode, smaller than the file.
        rv = self.client.get(f"/api/stream/{tid}", query_string={"q": "OPUS_64"})
        body = rv.get_data()
        rv.close()
        self.assertGreater(source, 64 + 16)  # or the case below is not a transcode
        self.assertNotIn("X-NS-Source-Bitrate", rv.headers)
        self.assertLess(len(body), size)
        self.assertEqual(body[:4], b"OggS")

    def test_a_prefetch_never_asks_youtube(self):
        self._fake_download()
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}", headers={"X-NS-Background": "1"})
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(self.downloads, [])

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_a_download_of_a_cold_title_has_it_archived_behind_everything_else(self):
        # What the native app sends for « Télécharger »: background AND wanted.
        # A prefetch is told "not yet" and nothing is fetched; a download is told
        # "queued", the server archives it at bulk priority, and the next ask
        # gets the file. Before: 503 "queued": false for ever, and the title
        # ended « le serveur n'a pas pu préparer ce titre ».
        self._fake_download()
        self._login()
        tid = self._search()[0]["deezer_id"]
        wanted = {"X-NS-Background": "1", "X-NS-Download": "1"}
        rv = self.client.get(f"/api/stream/{tid}", headers=wanted)
        self.assertEqual(rv.status_code, 503)
        self.assertTrue(rv.get_json()["queued"])
        self.assertTrue(int(rv.headers["Retry-After"]) >= 1)
        # Asked again while it is queued or running: still ONE download.
        self.client.get(f"/api/stream/{tid}", headers=wanted).close()
        self.assertTrue(downloads.of(self.app).wait(30))
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])
        rv = self.client.get(f"/api/stream/{tid}", query_string={"q": "OPUS_320"}, headers=wanted)
        body = rv.get_data()
        rv.close()
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(body[:4], b"OggS")
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_a_download_waits_for_the_person_in_front_of_the_app(self):
        from neezer.deezer import workload

        self._fake_download()
        self._login()
        tid = self._search()[0]["deezer_id"]
        seen = []
        real = workload.quiet_wait
        with mock.patch.object(workload, "quiet_wait", lambda *a, **k: seen.append(1) or real(0)):
            self.client.get(
                f"/api/stream/{tid}", headers={"X-NS-Background": "1", "X-NS-Download": "1"}
            ).close()
            self.assertTrue(downloads.of(self.app).wait(30))
        self.assertTrue(seen)

    def test_a_download_that_youtube_refuses_says_why_and_is_not_asked_in_a_loop(self):
        self._fake_download(error=RuntimeError("Unable to download webpage: timed out"))
        self._login()
        tid = self._search()[0]["deezer_id"]
        wanted = {"X-NS-Background": "1", "X-NS-Download": "1"}
        self.client.get(f"/api/stream/{tid}", headers=wanted).close()
        self.assertTrue(downloads.of(self.app).wait(30))
        rv = self.client.get(f"/api/stream/{tid}", headers=wanted)
        self.assertEqual(rv.status_code, 502)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-unreachable")
        self.assertEqual(len(self.downloads), 1)
        with self.app.app_context():
            self.assertIsNone(Track.get_by_id(tid).unavailable)

    def test_a_download_of_a_video_that_is_gone_is_a_verdict(self):
        self._fake_download(error=RuntimeError("ERROR: [youtube] x: Video unavailable"))
        self._login()
        tid = self._search()[0]["deezer_id"]
        wanted = {"X-NS-Background": "1", "X-NS-Download": "1"}
        self.client.get(f"/api/stream/{tid}", headers=wanted).close()
        self.assertTrue(downloads.of(self.app).wait(30))
        rv = self.client.get(f"/api/stream/{tid}", headers=wanted)
        self.assertEqual(rv.status_code, 410)

    def test_youtube_saying_gone_is_a_verdict(self):
        self._fake_download(error=RuntimeError("ERROR: [youtube] x: Video unavailable"))
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 410)
        with self.app.app_context():
            self.assertIsNotNone(Track.get_by_id(tid).unavailable)

    def test_not_reaching_youtube_is_not_a_verdict(self):
        self._fake_download(error=RuntimeError("Unable to download webpage: timed out"))
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 502)
        with self.app.app_context():
            self.assertIsNone(Track.get_by_id(tid).unavailable)
        # ...and the next play does not hammer it.
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 502)
        self.assertEqual(len(self.downloads), 1)
        # The probe says "unknown", never "dead", names the hold, and asks nobody.
        rv = self.client.get(f"/api/track/{tid}/probe")
        body = rv.get_json()
        self.assertEqual((body["available"], body["reason"]), (True, "unknown"))
        self.assertEqual(body["cause"], "youtube-unreachable")
        self.assertEqual(len(self.downloads), 1)

    def test_an_id_nobody_searched_for_is_unknown(self):
        self._login()
        rv = self.client.get(f"/api/stream/{yt.track_uuid('zzzzzzzzzzz')}")
        self.assertEqual(rv.status_code, 400)
        with self.app.app_context():
            self.assertEqual(Track.select().count(), 0)

    def test_a_restart_still_knows_what_was_on_screen(self):
        self._login()
        tid = self._search()[0]["deezer_id"]
        with yt._lock:
            yt._hits.clear()  # the process's memory, gone
        rv = self.client.post("/api/favorite", json={"deezer_id": tid, "on": True})
        self.assertEqual(rv.status_code, 200)
        with self.app.app_context():
            self.assertEqual(Track.get_by_id(tid).title, "One More Time")

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_a_search_answered_from_its_cache_still_plays(self):
        # #518: the 24 h search cache answered without re-remembering its hits.
        # Once the 4 096-entry memory and the disk copy had both let a hit go,
        # the title on screen streamed as « unknown id », 400.
        self._fake_download(kbps=128)
        self._login()
        tid = self._search()[0]["deezer_id"]
        with yt._lock:
            yt._hits.clear()
        # The disk copy goes the way the cache's own LRU lets it go (`delete`
        # refuses a file still inside its minimum time).
        cache, key = self.app.cache, yt._hit_key(tid)
        with cache._lock:
            os.remove(cache._filepath(key))
            cache._size -= cache._files.pop(key).size
        self.assertIsNone(yt.recall(tid, cache), "both copies are gone")
        again = self._search()  # the same words: the cached answer
        self.assertEqual(len(self.fake.calls), 1, "the cache answered, YouTube was not asked")
        self.assertEqual(again[0]["deezer_id"], tid)
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 200, rv.headers)
        self.assertEqual(rv.get_data()[:4], b"OggS")
        rv.close()
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])
        # And a restart after that (memory gone again) still finds it on disk.
        with yt._lock:
            yt._hits.clear()
        self.assertIsNotNone(yt.recall(tid, self.app.cache))

    # -- the rest of the app --------------------------------------------------

    def test_starring_or_adding_a_hit_makes_the_row_and_downloads_nothing(self):
        self._fake_download()
        self._login()
        tid, tid2 = [t["deezer_id"] for t in self._search()]
        rv = self.client.post("/api/favorite", json={"deezer_id": tid, "on": True})
        self.assertEqual(rv.status_code, 200)
        # What every playlist edit resolves its track ids through.
        from neezer import webui

        with self.app.test_request_context():
            from flask import request

            request.webuser = None
            rows = webui._resolve_tracks(None, [tid2])
        self.assertEqual([str(r.id) for r in rows], [tid2])
        with self.app.app_context():
            self.assertEqual(StarredTrack.select().count(), 1)
            self.assertEqual(Track.get_by_id(tid2).youtube_id, "AIKwmk4mnNw")
        self.assertEqual(self.downloads, [])
        favs = self.client.get("/api/me/favorites").get_json()["tracks"]
        self.assertEqual([(f["deezer_id"], f["source"]) for f in favs], [(tid, "youtube")])

    def test_the_two_serializers_agree_on_a_youtube_row(self):
        from neezer import webui

        self._login()
        tid = self._search()[0]["deezer_id"]
        self.client.post("/api/favorite", json={"deezer_id": tid, "on": True})
        with self.app.test_request_context():
            from neezer.db import Album, Artist

            q = (
                Track.select(Track, Album, Artist).join(Album).switch(Track).join(Artist)
                .where(Track.id == tid)
            )
            fast, slow = webui._db_tracks(q), webui._db_tracks(list(q))
        self.assertEqual(fast, slow)
        self.assertEqual(fast[0]["source"], "youtube")
        self.assertEqual(fast[0]["album"]["cover"], "/api/cover/" + tid)

    def test_an_unarchived_row_is_not_a_local_search_result_or_an_upload(self):
        self._login()
        tid = self._search()[0]["deezer_id"]
        self.client.post("/api/favorite", json={"deezer_id": tid, "on": True})
        rv = self.client.get("/api/search", query_string={"q": "One More"})
        self.assertEqual(rv.get_json()["tracks"], [])
        self.assertEqual(self.client.get("/api/me/local").get_json()["tracks"], [])

    def test_the_local_scan_keeps_unarchived_rows_and_skips_the_staging(self):
        from neezer.deezer import local

        self._login()
        tid = self._search()[0]["deezer_id"]
        self.client.post("/api/favorite", json={"deezer_id": tid, "on": True})
        staging = os.path.join(self.archive, yt.STAGING_DIR, "x")
        os.makedirs(staging)
        with open(os.path.join(staging, "half.opus"), "wb") as fh:
            fh.write(b"OggS" + b"\0" * 64)
        with self.app.app_context():
            result = local.scan_local(self.archive)
            self.assertEqual(result, {"added": 0, "removed": 0})
            self.assertIsNotNone(Track.get_or_none(Track.id == tid))

    def _dead_hit(self):
        """The first hit, starred (so it has a row) and flagged dead."""
        self._login()
        tid = self._search()[0]["deezer_id"]
        self.client.post("/api/favorite", json={"deezer_id": tid, "on": True})
        with self.app.app_context():
            Track.update(unavailable=now()).where(Track.id == tid).execute()
        self.fake.calls.clear()
        yt.reset()
        return tid

    @staticmethod
    def _raw(vid, title, artist="Daft Punk", seconds=321):
        return {"videoId": vid, "title": title, "artists": [{"name": artist, "id": "x"}],
                "album": None, "duration_seconds": seconds, "thumbnails": []}

    def test_with_nothing_found_youtube_is_asked_and_its_five_closest_shown(self):
        tid = self._dead_hit()
        self.fake.answer = [
            self._raw("aaaaaaaaaa1", "Something Else"),
            self._raw("aaaaaaaaaa2", "One More Time", "A Cover Band", 300),
            self._raw("aaaaaaaaaa3", "One More Time (Live)", seconds=340),
            self._raw("aaaaaaaaaa4", "One More Time"),
            self._raw("aaaaaaaaaa5", "Another One", "Nobody", 100),
            self._raw("aaaaaaaaaa6", "One More Time", seconds=380),
            self._raw("aaaaaaaaaa7", "Harder Better"),
        ]
        rv = self.client.get(f"/api/replace/candidates/{tid}")
        body = rv.get_json()
        self.assertTrue(body["youtube_auto"])
        self.assertEqual(len(self.fake.calls), 1)  # one search, not one per row
        # closeness, measured: 4 1.000 (same everything), 3 0.968 (Live, 19 s
        # longer), 6 0.902 (59 s longer), 2 0.665 (another artist), 7 0.538
        # (another title, same artist); 1 (0.533) and 5 (0.150) do not make it.
        vids = [str(yt.track_uuid("aaaaaaaaaa" + n)) for n in "43627"]
        self.assertEqual([c["deezer_id"] for c in body["candidates"]], vids)

    def test_with_something_found_youtube_is_not_asked(self):
        tid = self._dead_hit()
        found = {"deezer_id": "777", "title": "One More Time", "duration": 321,
                 "artists": [{"name": "Daft Punk"}], "album": {"title": "Discovery"}}
        with mock.patch("neezer.webui.availability._local_search_tracks", lambda q, n: [found]):
            body = self.client.get(f"/api/replace/candidates/{tid}").get_json()
            self.assertEqual(self.fake.calls, [])
            self.assertFalse(body["youtube_auto"])
            # …unless the sheet asks for it.
            self.client.get(f"/api/replace/candidates/{tid}", query_string={"youtube": "1"})
        self.assertEqual(len(self.fake.calls), 1)

    def test_an_unrelated_result_does_not_count_as_found(self):
        """The artist's OTHER songs come back for any query naming them: that
        is not Deezer having found the song, so YouTube is still asked."""
        tid = self._dead_hit()
        other = {"deezer_id": "778", "title": "Harder Better Faster Stronger", "duration": 224,
                 "artists": [{"name": "Daft Punk"}], "album": {"title": "Discovery"}}
        with mock.patch("neezer.webui.availability._local_search_tracks", lambda q, n: [other]):
            body = self.client.get(f"/api/replace/candidates/{tid}").get_json()
        self.assertTrue(body["youtube_auto"])
        self.assertEqual(len(self.fake.calls), 1)

    def test_a_typed_query_keeps_youtubes_own_order(self):
        """What somebody typed is what the results must be close to — not the
        dead track, which may be another song entirely."""
        tid = self._dead_hit()
        self.fake.answer = [
            self._raw("cccccccccc1", "Get Lucky", "Daft Punk", 248),
            self._raw("cccccccccc2", "One More Time"),  # the dead track's twin
        ]
        body = self.client.get(f"/api/replace/candidates/{tid}", query_string={"q": "get lucky"}).get_json()
        self.assertEqual([c["deezer_id"] for c in body["candidates"]],
                         [str(yt.track_uuid("cccccccccc1")), str(yt.track_uuid("cccccccccc2"))])

    def test_the_search_box_query_is_the_one_asked(self):
        tid = self._dead_hit()
        self.client.get(f"/api/replace/candidates/{tid}", query_string={"q": "  daft   punk  live "})
        self.assertEqual(self.fake.calls[0][0], "daft punk live")
        long = "x" * 500
        self.client.get(f"/api/replace/candidates/{tid}", query_string={"q": long})
        self.assertLessEqual(len(self.fake.calls[-1][0]), 200)

    def test_one_click_suggestions_fall_back_to_youtube_only_when_safe(self):
        tid = self._dead_hit()
        self.fake.answer = [
            self._raw("bbbbbbbbbb1", "One More Time (Remix)"),
            self._raw("bbbbbbbbbb2", "One More Time", seconds=323),
        ]
        body = self.client.get(f"/api/replace/candidates/{tid}?best=2").get_json()
        self.assertTrue(body["youtube"])
        self.assertEqual([c["deezer_id"] for c in body["candidates"]],
                         [str(yt.track_uuid("bbbbbbbbbb2"))])

    def test_the_cover_of_a_hit_comes_from_its_thumbnail_once(self):
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/cover/{tid}")
        self.assertEqual(rv.status_code, 404)  # the fake CDN has nothing
        self.assertEqual(self.thumbs, ["https://lh3.googleusercontent.com/x=w544-h544-l90-rj"])

    # -- a first play that fails, as the players see it --------------------------

    def test_a_failed_fetch_is_not_asked_again_by_every_reload(self):
        """yt-dlp failing on ONE video (an extraction YouTube changed, a format
        it no longer offers) holds nobody else's plays — but the web player
        reloads a broken stream four times and a native one three: each reload
        was a whole new extraction against YouTube, the storm that ends in a
        bot check for the server's address. The failure is remembered a minute
        for that video and answered at once."""
        self._fake_download(error=RuntimeError("ERROR: [youtube] fa5IWHDbftI: Requested format is not available"))
        self._login()
        tid = self._search()[0]["deezer_id"]
        for _ in range(4):
            rv = self.client.get(f"/api/stream/{tid}")
            self.assertEqual(rv.status_code, 502)
            self.assertEqual(rv.headers["X-NS-Error"], "youtube-unreachable")
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])  # measured before: 4
        self.assertFalse(yt.held()[0], "one video's failure holds nobody else's")
        with self.app.app_context():
            self.assertIsNone(Track.get_by_id(tid).unavailable, "not a verdict")
        # A minute later it is asked again.
        with mock.patch.object(yt.time, "monotonic", lambda: yt.time.time() + 10**9):
            self.client.get(f"/api/stream/{tid}").close()
        self.assertEqual(len(self.downloads), 2)

    def test_the_probe_names_why_youtube_cannot_play_it(self):
        """The <audio> element cannot read `X-NS-Error`: the probe is how the
        web player learns the cause, as it does for Deezer. Before, it only ever
        said "unknown", and the player reloaded a stream that 502'd at once
        until it gave up on « Titre indisponible » — the wrong cause, and on a
        remote control, no cause at all."""
        self._fake_download(error=RuntimeError("Unable to download webpage: timed out"))
        self._login()
        tid = self._search()[0]["deezer_id"]
        # Nothing tried yet: nothing to say.
        self.assertEqual(
            self.client.get(f"/api/track/{tid}/probe").get_json(),
            {"available": True, "reason": "unknown"},
        )
        self.assertEqual(self.client.get(f"/api/stream/{tid}").status_code, 502)
        body = self.client.get(f"/api/track/{tid}/probe").get_json()
        self.assertEqual(body["available"], True)  # never a verdict
        self.assertEqual(body["cause"], "youtube-unreachable")
        self.assertGreater(body["retry_in"], 0)
        self.assertEqual(len(self.downloads), 1)  # the probe asks nobody
        # Switched off by the admin: said as such.
        self.client.put("/api/youtube/settings", json={"enabled": False})
        self.assertEqual(
            self.client.get(f"/api/track/{tid}/probe").get_json()["cause"], "youtube-disabled"
        )

    def test_a_hit_not_played_yet_is_a_known_title_to_ready_and_head(self):
        """`/ready` and `/head` answered 400 « invalid id » for a hit with no
        row yet — a 4xx, which the native players read as a verdict on the
        title and SKIP (nz-core player/fault.rs). It is a title that is not
        archived yet, and they say so, without making a row or asking anyone."""
        self._fake_download()
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}/ready")
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        self.assertEqual(rv.get_json()["ready"], False)
        self.assertEqual(rv.get_json()["offset"], False)
        rv = self.client.get(f"/api/stream/{tid}/head")
        self.assertEqual(rv.status_code, 503)
        self.assertIn("Retry-After", rv.headers)
        with self.app.app_context():
            self.assertEqual(Track.select().count(), 0)
        self.assertEqual(self.downloads, [])
        # An id nobody searched for stays unknown.
        other = yt.track_uuid("zzzzzzzzzzz")
        self.assertEqual(self.client.get(f"/api/stream/{other}/ready").status_code, 400)
        self.assertEqual(self.client.get(f"/api/stream/{other}/head").status_code, 400)

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_a_hit_sent_by_a_remote_control_plays_on_the_owners_player(self):
        """The owner's report: a friend holding the remote link picks a YouTube
        result; the owner's player is the one that fetches it. The hit crosses
        as a command, keeps what marks it as YouTube, and the owner's stream
        of it plays — no second search, one download."""
        from neezer.webui import remote as R

        R._reset_for_tests()
        self.addCleanup(R._reset_for_tests)
        self._fake_download()
        self._login()
        device = "livingroom-pc-0001"
        rv = self.client.post("/api/remote/links", json={"level": "read", "device": device})
        token = rv.get_json()["link"]["token"]
        self.client.get(f"/api/remote/host/{device}/poll?since=0")
        friend = self.app.test_client()
        self.assertEqual(friend.post("/api/remote/claim", json={"token": token}).status_code, 200)
        rv = friend.get("/api/youtube/search", query_string={"q": "daft punk one more time"})
        self.assertEqual(rv.status_code, 200)
        hit = rv.get_json()["tracks"][0]
        # What commands.js#slimTrack puts on the wire for it.
        slim = {k: hit[k] for k in ("title", "duration", "local", "display_artist", "source",
                                    "youtube_id", "bitrate")}
        slim.update(id=hit["deezer_id"], deezer_id=hit["deezer_id"], album=hit["album"])
        rv = friend.post("/api/remote/cmd", json={"op": "play_queue",
                                                    "args": {"tracks": [slim], "start": 0}})
        self.assertEqual(rv.status_code, 200, rv.get_json())
        cmd = self.client.get(f"/api/remote/host/{device}/poll?since=0").get_json()["cmds"][0]
        sent = cmd["args"]["tracks"][0]
        self.assertEqual((sent["source"], sent["youtube_id"]), ("youtube", "fa5IWHDbftI"))
        # The owner's player streams the id it was handed.
        rv = self.client.get(f"/api/stream/{sent['id']}")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_data()[:4], b"OggS")
        rv.close()
        self.assertEqual(self.downloads, ["fa5IWHDbftI"])
        self.assertEqual(len(self.fake.calls), 1)


if __name__ == "__main__":
    unittest.main()
