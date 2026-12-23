# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The YouTube routes (``neezer/webui/youtube.py``), one test per finding.

* A transcode generated as it is sent says so (no byte range, not cacheable),
  like every other generated stream: the client believed it could seek in it.
* One account cannot make the server query YouTube without limit: a search
  is refused past ``sourcesearch.PER_MINUTE``, and a query longer than
  ``MAX_QUERY`` characters is not a search.
"""

import os
import shutil
import unittest

from neezer.db import Track
from neezer.webui import sourcesearch

from . import test_youtube

# Borrowed as plain functions: importing the class would run its suite again.
_Youtube = test_youtube.YoutubeTestCase.__dict__

_NEEDS_FFMPEG = unittest.skipUnless(
    shutil.which("ffmpeg") or os.environ.get("NS_REQUIRE_FFMPEG") == "1",
    "ffmpeg is required to archive and transcode a real file",
)


class _Case(unittest.TestCase):
    setUp = _Youtube["setUp"]
    tearDown = _Youtube["tearDown"]
    _login = _Youtube["_login"]
    _fake_download = _Youtube["_fake_download"]
    _search = _Youtube["_search"]


@_NEEDS_FFMPEG
class GeneratedStreamTestCase(_Case):
    def test_a_cold_transcode_says_it_cannot_be_ranged_or_kept(self):
        self._fake_download(kbps=128)
        self._login()
        tid = self._search()[0]["deezer_id"]
        self.client.get(f"/api/stream/{tid}").close()  # archived
        with self.app.app_context():
            source = Track.get_by_id(tid).bitrate
        self.assertGreater(source, 64 + 16)  # or OPUS_64 below is not a transcode
        cold = self.client.get(f"/api/stream/{tid}", query_string={"q": "OPUS_64"})
        body = cold.get_data()
        cold.close()
        self.assertEqual(body[:4], b"OggS")
        self.assertEqual(cold.headers.get("Accept-Ranges"), "none")  # was absent
        self.assertEqual(cold.headers.get("Cache-Control"), "no-store")
        # The second request is the finished file: a length and byte ranges.
        warm = self.client.get(
            f"/api/stream/{tid}", query_string={"q": "OPUS_64"}, headers={"Range": "bytes=0-99"}
        )
        self.assertEqual(warm.status_code, 206)
        self.assertEqual(len(warm.get_data()), 100)
        warm.close()


class SearchBoundTestCase(_Case):
    def setUp(self):
        _Youtube["setUp"](self)
        sourcesearch._limiter.clear()

    def test_one_account_cannot_search_without_limit(self):
        self._login()
        cap = sourcesearch.PER_MINUTE
        codes = [
            self.client.get("/api/youtube/search", query_string={"q": f"titre {n}"}).status_code
            for n in range(cap + 5)
        ]
        self.assertEqual(codes.count(200), cap)  # was cap + 5: no bound at all
        self.assertEqual(codes.count(429), 5)
        self.assertEqual(len(self.fake.calls), cap)  # YouTube was asked `cap` times, not cap + 5
        refused = self.client.get("/api/youtube/search", query_string={"q": "encore"})
        self.assertEqual(refused.status_code, 429)
        self.assertGreaterEqual(int(refused.headers["Retry-After"]), 1)
        self.assertTrue(refused.get_json()["error"])
        # An empty query costs nothing and is never refused.
        self.assertEqual(self.client.get("/api/youtube/search?q=").status_code, 200)

    def test_a_query_no_person_types_is_not_sent_to_youtube(self):
        self._login()
        r = self.client.get("/api/youtube/search", query_string={"q": "a" * 5000})
        self.assertEqual(r.status_code, 400)
        self.assertEqual(self.fake.calls, [])  # was 1 call carrying 5 000 characters
        self._search("b" * 200)  # the longest query accepted
        self.assertEqual(len(self.fake.calls), 1)


if __name__ == "__main__":
    unittest.main()
