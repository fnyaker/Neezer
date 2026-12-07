# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The public links (``playlist_share.py``, ``trackshare.py``), one class per
finding of the audit.

* ``PublicCoverTestCase`` — a visitor with no session never makes the server
  call a provider for a sleeve: an album row with no hash, a track whose file
  left the disk and a YouTube row not fetched yet answer 404 from the disk
  alone (they each cost one provider call per request).
* ``LimiterTableTestCase`` — the public limiter forgets the addresses that
  never come back (it kept every one of them for the life of the process).
* ``PrefixedPageTestCase`` — behind a path prefix, the addresses of the public
  page carry the prefix once (they carried it twice: every one was a 404).
* ``CoverWidthTestCase`` — a visitor cannot make the server keep one resized
  cover per width (1 137 entries for one track; now 2).
"""

import os
import re
import shutil
import unittest
from unittest import mock

from neezer.db import Album, Track
from neezer.webui import playlist_share, trackshare

from . import test_playlist_share, test_track_share

# Borrowed below as plain functions: importing the classes themselves would
# make the loader run their whole suites a second time from this module.
_Playlists = test_playlist_share.PlaylistShareTestCase.__dict__
_Tracks = test_track_share.TrackShareTestCase.__dict__

_NEEDS_FFMPEG = unittest.skipUnless(
    shutil.which("ffmpeg") or os.environ.get("NS_REQUIRE_FFMPEG") == "1",
    "ffmpeg is required to write a real archived file",
)


class PublicCoverTestCase(unittest.TestCase):
    # The fixtures of the playlist-link suite, without running it a second time.
    setUp = _Playlists["setUp"]
    tearDown = _Playlists["tearDown"]
    _deezer_track = _Playlists["_deezer_track"]
    _local_track = _Playlists["_local_track"]
    _playlist = _Playlists["_playlist"]
    _make_link = _Playlists["_make_link"]

    def _spy(self):
        spy = mock.MagicMock()
        spy.fetch_cover.return_value = None
        spy.archive_dir = self.archive
        self.app.deezer = spy
        return spy

    def _shared(self, *tracks):
        pl = self._playlist(self.alice)
        for t in tracks:
            pl.add(t)
        return self._make_link(self.owner, pl)["token"]

    def test_an_album_with_no_sleeve_on_disk_never_asks_the_provider(self):
        spy = self._spy()
        cold = self._deezer_track("2", archived=False)
        Album.update(cover_md5=None).where(Album.id == cold.album.id).execute()
        token = self._shared(cold)
        r = self.app.test_client().get(f"/api/shared/playlist/{token}/cover/{cold.album.id}")
        self.assertEqual(r.status_code, 404)
        self.assertEqual(spy.mock_calls, [])

    def test_an_archived_track_whose_file_is_gone_never_asks_the_provider(self):
        spy = self._spy()
        t = self._deezer_track("1", archived=True)
        Album.update(cover_md5=None).where(Album.id == t.album.id).execute()
        os.remove(t.path)
        token = self._shared(t)
        r = self.app.test_client().get(f"/api/shared/playlist/{token}/cover/1")
        self.assertEqual(r.status_code, 404)
        self.assertEqual(spy.mock_calls, [])

    def test_a_youtube_row_not_fetched_yet_never_fetches_its_thumbnail(self):
        self._spy()
        t = self._local_track("Clip")
        os.remove(t.path)
        Track.update(youtube_id="dQw4w9WgXcQ").where(Track.id == t.id).execute()
        token = self._shared(t)
        from neezer.webui import youtube

        with mock.patch.object(youtube, "cover") as thumbnail:
            r = self.app.test_client().get(f"/api/shared/playlist/{token}/cover/{t.id}")
        self.assertEqual(r.status_code, 404)
        self.assertEqual(thumbnail.call_count, 0)

    def test_a_sleeve_the_server_holds_is_still_served(self):
        from neezer.deezer import coverstore

        spy = self._spy()
        cold = self._deezer_track("2", archived=False)
        self.app.config["DEEZER"] = dict(self.app.config.get("DEEZER") or {}, archive_dir=self.archive)
        self.assertTrue(
            coverstore.save_cover(self.archive, "album", cold.album.id, test_playlist_share._jpeg())
        )
        token = self._shared(cold)
        for mid in (cold.album.id, "2"):
            r = self.app.test_client().get(f"/api/shared/playlist/{token}/cover/{mid}")
            # An unarchived Deezer TRACK id keeps its 404 (the documented rule);
            # its album's stored sleeve is served.
            self.assertEqual(r.status_code, 200 if mid != "2" else 404, mid)
            r.close()
        self.assertEqual(spy.mock_calls, [])


class LimiterTableTestCase(unittest.TestCase):
    def test_addresses_that_never_come_back_are_forgotten(self):
        limiter = playlist_share._RequestLimiter(max_requests=5, window=600)
        clock = [1000.0]
        with mock.patch.object(playlist_share.time, "monotonic", lambda: clock[0]):
            for n in range(5000):
                self.assertEqual(limiter.allow(f"1:addr-{n}"), (True, 0))
            clock[0] += 601  # every one of them is past the window
            self.assertEqual(limiter.allow("1:newcomer"), (True, 0))
            # Was 4097: the table kept every address it had ever seen.
            self.assertEqual(len(limiter._hits), 1)

    def test_a_key_inside_its_window_keeps_its_count(self):
        limiter = playlist_share._RequestLimiter(max_requests=2, window=600)
        clock = [1000.0]
        with mock.patch.object(playlist_share.time, "monotonic", lambda: clock[0]):
            limiter.allow("busy")
            limiter.allow("busy")
            for n in range(5000):
                limiter.allow(f"addr-{n}")
            allowed, retry = limiter.allow("busy")
        self.assertFalse(allowed)
        self.assertGreater(retry, 0)


class _TrackLinks(unittest.TestCase):
    setUp = _Tracks["setUp"]
    tearDown = _Tracks["tearDown"]
    _deezer_track = _Tracks["_deezer_track"]
    _make_link = _Tracks["_make_link"]


@_NEEDS_FFMPEG
class PrefixedPageTestCase(_TrackLinks):
    PREFIX = {"SCRIPT_NAME": "/neezer"}

    def test_the_page_names_each_address_with_the_prefix_once(self):
        t = self._deezer_track("101")
        token = self._make_link(self.owner, t)["token"]
        r = self.app.test_client().get(f"/t/{token}", environ_overrides=self.PREFIX)
        self.assertEqual(r.status_code, 200)
        page = r.get_data(as_text=True)
        self.assertEqual(page.count("/neezer/neezer"), 0)  # was 12
        urls = re.findall(r"http://localhost(/[^'\"?&<> ]*)", page)
        self.assertGreaterEqual(len(urls), 4, urls)
        for url in urls:
            self.assertTrue(url.startswith("/neezer/"), url)
        self.assertIn(f"http://localhost/neezer/t/{token}", page)
        self.assertIn("http://localhost/neezer/api/oembed?url=", page)
        self.assertIn(f"http://localhost/neezer/api/shared/track/{token}/stream", page)

    def test_oembed_answers_with_addresses_that_open(self):
        t = self._deezer_track("102")
        token = self._make_link(self.owner, t)["token"]
        r = self.app.test_client().get(
            "/api/oembed",
            query_string={"url": f"http://localhost/neezer/t/{token}"},
            environ_overrides=self.PREFIX,
        )
        self.assertEqual(r.status_code, 200)
        body = r.get_json()
        self.assertIn(f"http://localhost/neezer/t/{token}?embed=1", body["html"])
        self.assertEqual(
            body["thumbnail_url"],
            f"http://localhost/neezer/api/shared/track/{token}/cover?w={trackshare.OG_COVER_WIDTH}",
        )

    def test_without_a_prefix_nothing_changes(self):
        t = self._deezer_track("103")
        token = self._make_link(self.owner, t)["token"]
        page = self.app.test_client().get(f"/t/{token}").get_data(as_text=True)
        self.assertIn(f"http://localhost/t/{token}", page)
        self.assertIn("http://localhost/api/oembed?url=", page)


@_NEEDS_FFMPEG
class CoverWidthTestCase(_TrackLinks):
    def _entries(self, track):
        cache_dir = self.app.cache._cache_dir
        return sorted(
            n for n in os.listdir(cache_dir) if n.startswith(f"trackshare-cover-{track.id}-")
        )

    def test_any_width_lands_on_one_of_the_two_the_page_uses(self):
        t = self._deezer_track("110")
        token = self._make_link(self.owner, t)["token"]
        public = self.app.test_client()
        for w in ("64", "65", "200", "399", "400", "401", "640", "641", "1200", "99999", "x", "-3"):
            r = public.get(f"/api/shared/track/{token}/cover?w={w}")
            self.assertEqual(r.status_code, 200, w)
            r.close()
        # Was one entry per distinct width (64..1200: 1 137 for one track).
        self.assertEqual(
            self._entries(t),
            [
                f"trackshare-cover-{t.id}-{trackshare.PAGE_COVER_WIDTH}",
                f"trackshare-cover-{t.id}-{trackshare.OG_COVER_WIDTH}",
            ],
        )


if __name__ == "__main__":
    unittest.main()
