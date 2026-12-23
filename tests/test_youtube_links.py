# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The wide YouTube search and a YouTube link turned into a track, offline.

Both are about asking YouTube as little as possible, so most of these count
the requests a fake YouTube Music client receives: the wide search is ONE
``filter="videos"`` request cached apart from the songs, and a link costs one
``get_song`` the first time and nothing after (nor when the video is already a
row). The audio of a video hit goes through the same first play as a song's.
"""

import os
import shutil
import unittest

from neezer.db import Track
from neezer.deezer import youtube as yt
from neezer.webui import sourcesearch
from neezer.webui import youtube as Y

from . import test_youtube

_Youtube = test_youtube.YoutubeTestCase.__dict__

_NEEDS_FFMPEG = unittest.skipUnless(
    shutil.which("ffmpeg") or os.environ.get("NS_REQUIRE_FFMPEG") == "1",
    "ffmpeg is required to archive a real file",
)

# What ytmusicapi's search(filter="videos") answers (its parse_search_result:
# the channel as the artist, no album, a 16:9 i.ytimg.com frame).
VIDEOS = [
    {
        "category": "Videos",
        "resultType": "video",
        "videoId": "VHoT4N43jK8",
        "title": "Stromae - Alors on danse (Official Video)",
        "artists": [{"name": "Stromae", "id": "UCXF0YCBWewAj3RytJUAivGA"}],
        "views": "300M",
        "duration": "3:28",
        "duration_seconds": 208,
        "isAvailable": True,
        "thumbnails": [
            {"url": "https://i.ytimg.com/vi/VHoT4N43jK8/hqdefault.jpg", "width": 480, "height": 360}
        ],
    },
    {
        "category": "Videos",
        "resultType": "video",
        "videoId": "aaaaaaaaaaa",
        "title": "Greyed out",
        "artists": [{"name": "Somebody", "id": "UC1"}],
        "duration_seconds": 100,
        "isAvailable": False,
    },
]

# What ytmusicapi's get_song(videoId) answers (the /player endpoint), cut to
# the fields read here.
PLAYER = {
    "playabilityStatus": {"status": "OK"},
    "videoDetails": {
        "videoId": "dQw4w9WgXcQ",
        "title": "Never Gonna Give You Up",
        "lengthSeconds": "213",
        "channelId": "UCuAXFkgsw1L7xaCfnd5JJOw",
        "author": "Rick Astley - Topic",
        "thumbnail": {
            "thumbnails": [
                {"url": "https://lh3.googleusercontent.com/r=w60-h60-l90-rj", "width": 60},
                {"url": "https://lh3.googleusercontent.com/r=w120-h120-l90-rj", "width": 120},
            ]
        },
    },
}
GONE = {"playabilityStatus": {"status": "ERROR", "reason": "Video unavailable"}}


class FakeYTMusic(test_youtube.FakeYTMusic):
    def __init__(self):
        super().__init__()
        self.videos = VIDEOS
        self.player = {"dQw4w9WgXcQ": PLAYER}
        self.song_calls = []

    def search(self, query, filter=None, limit=None):
        if filter == "videos":
            self.calls.append((query, filter))
            if self.error:
                raise self.error
            return self.videos
        return super().search(query, filter, limit)

    def get_song(self, videoId, signatureTimestamp=None):
        self.song_calls.append(videoId)
        if self.error:
            raise self.error
        return self.player.get(videoId, GONE)


class _Case(unittest.TestCase):
    _login = _Youtube["_login"]
    _fake_download = _Youtube["_fake_download"]
    _search = _Youtube["_search"]
    tearDown = _Youtube["tearDown"]

    def setUp(self):
        _Youtube["setUp"](self)
        self.fake = FakeYTMusic()
        sourcesearch._limiter.clear()

    def _wide(self, q="alors on danse"):
        rv = self.client.get("/api/youtube/search", query_string={"q": q, "wide": "1"})
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        body = rv.get_json()
        self.assertIs(body["wide"], True)
        return body["tracks"]

    def _video(self, url):
        return self.client.get("/api/youtube/video", query_string={"url": url})


class WideSearchTestCase(_Case):
    def test_a_wide_search_is_one_videos_request_cached_apart(self):
        self._login()
        hits = self._wide()
        self.assertEqual(self.fake.calls, [("alors on danse", "videos")])
        # The greyed-out entry cannot be played: not in the answer.
        self.assertEqual([t["youtube_id"] for t in hits], ["VHoT4N43jK8"])
        self.assertEqual(self._wide("  Alors ON danse "), hits)
        self.assertEqual(len(self.fake.calls), 1)  # the day-long cache
        # The songs search of the same words is its own request and answer.
        self._search("alors on danse")
        self.assertEqual(self.fake.calls[1], ("alors on danse", "songs"))
        self._wide()
        self._search("alors on danse")
        self.assertEqual(len(self.fake.calls), 2)

    def test_a_video_hit_is_a_track_like_a_song(self):
        self._login()
        hit = self._wide()[0]
        tid = str(yt.track_uuid("VHoT4N43jK8"))
        self.assertEqual(hit["deezer_id"], tid)
        self.assertEqual(hit["source"], "youtube")
        self.assertEqual(hit["display_artist"], "Stromae")
        self.assertEqual(hit["duration"], 208)
        # No album: the video's own title stands in, as for an album-less song.
        self.assertEqual(hit["album"]["title"], "Stromae - Alors on danse (Official Video)")
        # Remembered for the first play, nothing created by searching.
        self.assertIsNotNone(yt.recall(tid))
        self.assertEqual(yt.recall(tid)["thumb"], "https://i.ytimg.com/vi/VHoT4N43jK8/hqdefault.jpg")
        with self.app.app_context():
            self.assertEqual(Track.select().count(), 0)

    def test_the_wide_search_follows_the_same_refusals(self):
        self._login()
        with self.app.app_context():
            from neezer.db import Meta

            Meta.create(key=Y.ENABLED_KEY, value="0")
        rv = self.client.get("/api/youtube/search", query_string={"q": "x", "wide": "1"})
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-disabled")
        self.assertEqual(self.fake.calls, [])

    def test_a_failed_wide_search_holds_youtube_off(self):
        self._login()
        self.fake.error = RuntimeError("HTTP Error 429: Too Many Requests")
        rv = self.client.get("/api/youtube/search", query_string={"q": "x", "wide": "1"})
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-unreachable")
        self.assertEqual(len(self.fake.calls), 1)
        # Held: the next one, wide or not, asks nobody.
        self.fake.error = None
        rv = self.client.get("/api/youtube/search", query_string={"q": "y", "wide": "1"})
        self.assertEqual(rv.status_code, 503)
        self.assertGreaterEqual(int(rv.headers["Retry-After"]), 1)
        self.assertEqual(len(self.fake.calls), 1)

    @_NEEDS_FFMPEG
    def test_playing_a_video_hit_fetches_its_audio_once(self):
        self._fake_download()
        self._login()
        tid = self._wide()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}")
        body = rv.get_data()
        rv.close()
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(body[:4], b"OggS")
        self.assertEqual(self.downloads, ["VHoT4N43jK8"])
        self.client.get(f"/api/stream/{tid}").close()
        self.assertEqual(self.downloads, ["VHoT4N43jK8"])  # served from the archive


class LinkTestCase(_Case):
    def test_the_video_id_is_read_from_every_youtube_link_shape(self):
        vid = "dQw4w9WgXcQ"
        for link in (
            vid,
            f"https://www.youtube.com/watch?v={vid}",
            f"https://youtube.com/watch?v={vid}&list=RDdQw4w9WgXcQ&t=42s",
            f"http://m.youtube.com/watch?feature=share&v={vid}",
            f"https://music.youtube.com/watch?v={vid}&si=abc",
            f"https://youtu.be/{vid}?si=XyZ",
            f"youtu.be/{vid}",
            f"www.youtube.com/watch?v={vid}",
            f"https://www.youtube.com/shorts/{vid}",
            f"https://www.youtube.com/embed/{vid}?start=3",
            f"https://www.youtube.com/live/{vid}?feature=share",
            f"HTTPS://WWW.YOUTUBE.COM/watch?v={vid}",
        ):
            self.assertEqual(yt.video_id_from_link(link), vid, link)
        for link in (
            "",
            "dQw4w9WgXc",  # ten characters
            "https://www.youtube.com/watch?v=dQw4w9WgXc!",
            "https://www.youtube.com/playlist?list=PL123",
            "https://www.youtube.com/@RickAstleyYT",
            "https://www.youtube.com/channel/UCuAXFkgsw1L7xaCfnd5JJOw",
            f"https://evil.example/watch?v={vid}",
            f"https://youtube.com.evil.example/watch?v={vid}",
            f"https://youtube.com@evil.example/watch?v={vid}",
            f"https://user:pw@youtube.com/watch?v={vid}",
            f"https://youtube.com:8443/watch?v={vid}",
            f"javascript://youtube.com/watch?v={vid}",
            f"ftp://youtube.com/watch?v={vid}",
            f"https://youtu.be/{vid}/extra",
            f"https://www.youtube.com/watch/{vid}",
            "https://[::1/watch?v=" + vid,
            "x" * 5000,
        ):
            self.assertIsNone(yt.video_id_from_link(link), link)

    def test_a_link_costs_one_request_then_nothing(self):
        self._login()
        rv = self._video("https://youtu.be/dQw4w9WgXcQ?si=share")
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        track = rv.get_json()["track"]
        self.assertEqual(self.fake.song_calls, ["dQw4w9WgXcQ"])
        self.assertEqual(track["deezer_id"], str(yt.track_uuid("dQw4w9WgXcQ")))
        self.assertEqual(track["title"], "Never Gonna Give You Up")
        # The auto-generated channel's " - Topic" is not part of the name.
        self.assertEqual(track["display_artist"], "Rick Astley")
        self.assertEqual(track["duration"], 213)
        self.assertEqual(track["source"], "youtube")
        # The same video under another link shape: remembered, 0 requests.
        again = self._video("https://music.youtube.com/watch?v=dQw4w9WgXcQ")
        self.assertEqual(again.get_json()["track"], track)
        self.assertEqual(len(self.fake.song_calls), 1)
        # A hit a search already answered is not asked about either.
        self._wide()
        self.assertEqual(self._video("VHoT4N43jK8").status_code, 200)
        self.assertEqual(len(self.fake.song_calls), 1)

    def test_a_video_already_a_row_asks_nobody(self):
        self._login()
        with self.app.app_context():
            row = yt.upsert_track(yt.normalize_hit(VIDEOS[0]), self.archive)
            tid = str(row.id)
        yt.reset()  # nothing remembered: only the row knows it
        rv = self._video("https://www.youtube.com/watch?v=VHoT4N43jK8")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.get_json()["track"]["deezer_id"], tid)
        self.assertEqual(self.fake.song_calls, [])

    def test_a_link_that_is_not_a_video_is_refused_without_asking(self):
        self._login()
        for url in ("https://www.deezer.com/track/3135556", "https://www.youtube.com/playlist?list=PL1", ""):
            rv = self._video(url)
            self.assertEqual(rv.status_code, 400, url)
            self.assertEqual(rv.get_json()["error"], "Ce lien n'est pas une vidéo YouTube.")
            self.assertEqual(rv.get_json()["code"], "not-a-youtube-video")
        self.assertEqual(self.fake.song_calls, [])

    def test_a_gone_video_is_404_and_remembered(self):
        self._login()
        rv = self._video("https://youtu.be/xxxxxxxxxxx")
        self.assertEqual(rv.status_code, 404)
        self.assertEqual(rv.get_json()["error"], "Cette vidéo n'est pas disponible.")
        self.assertEqual(rv.get_json()["code"], "youtube-video-gone")
        self.assertEqual(self._video("xxxxxxxxxxx").status_code, 404)
        self.assertEqual(self.fake.song_calls, ["xxxxxxxxxxx"])  # asked once
        # Not a verdict on anything stored: nothing was created.
        with self.app.app_context():
            self.assertEqual(Track.select().count(), 0)

    def test_a_private_video_without_details_is_gone(self):
        self._login()
        self.fake.player["ppppppppppp"] = {
            "playabilityStatus": {"status": "LOGIN_REQUIRED", "reason": "This video is private"}
        }
        self.assertEqual(self._video("ppppppppppp").status_code, 404)

    def test_a_bot_check_holds_youtube_and_is_not_a_verdict(self):
        self._login()
        self.fake.player["bbbbbbbbbbb"] = {
            "playabilityStatus": {
                "status": "LOGIN_REQUIRED",
                "reason": "Sign in to confirm you're not a bot",
            }
        }
        rv = self._video("bbbbbbbbbbb")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-unreachable")
        self.assertTrue(yt.held()[0])
        # Held: the next link asks nobody.
        rv = self._video("dQw4w9WgXcQ")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(self.fake.song_calls, ["bbbbbbbbbbb"])

    def test_an_unreachable_youtube_is_503_not_404(self):
        self._login()
        self.fake.error = ConnectionError("Connection reset by peer")
        rv = self._video("dQw4w9WgXcQ")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-unreachable")

    def test_disabled_denied_and_signed_out(self):
        rv = self._video("dQw4w9WgXcQ")
        self.assertIn(rv.status_code, (401, 403))
        self._login()
        with self.app.app_context():
            from neezer.db import Meta

            Meta.create(key=Y.ENABLED_KEY, value="0")
        rv = self._video("dQw4w9WgXcQ")
        self.assertEqual(rv.status_code, 503)
        self.assertEqual(rv.headers["X-NS-Error"], "youtube-disabled")
        self.assertEqual(self.fake.song_calls, [])

    def test_one_account_cannot_look_up_links_without_limit(self):
        self._login()
        cap = sourcesearch.PER_MINUTE
        for n in range(cap):
            self.fake.player[f"v{n:010d}"] = {
                "videoDetails": dict(PLAYER["videoDetails"], videoId=f"v{n:010d}")
            }
        codes = [self._video(f"v{n:010d}").status_code for n in range(cap + 3)]
        self.assertEqual(codes.count(200), cap)
        self.assertEqual(codes.count(429), 3)
        self.assertEqual(len(self.fake.song_calls), cap)

    @_NEEDS_FFMPEG
    def test_a_linked_video_plays_its_audio(self):
        self._fake_download()
        self._login()
        tid = self._video("https://youtu.be/dQw4w9WgXcQ").get_json()["track"]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}")
        body = rv.get_data()
        rv.close()
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(body[:4], b"OggS")
        self.assertEqual(self.downloads, ["dQw4w9WgXcQ"])
        self.assertEqual(len(self.fake.song_calls), 1)


if __name__ == "__main__":
    unittest.main()
