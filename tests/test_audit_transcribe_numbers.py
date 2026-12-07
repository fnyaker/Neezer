# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A number that is not one (``nan``, ``inf``, ``1e999``) is the route's own
refusal in ``transcribe.py`` and ``transcribe_worker.py`` — never the 500 of an
``int(inf)`` nobody caught.
"""

import json
import unittest

from . import test_transcribe_worker, test_transcription_api

# Borrowed as plain functions: importing the classes would run their suites again.
_Api = test_transcription_api.TranscriptionApiTestCase.__dict__
_Worker = test_transcribe_worker.TranscribeWorkerTestCase.__dict__


def _borrow(source):
    return {
        name: value
        for name, value in source.items()
        if callable(value) and not name.startswith("test_") and not name.startswith("__")
    }


ApiFixtures = type("ApiFixtures", (unittest.TestCase,), _borrow(_Api))
WorkerFixtures = type("WorkerFixtures", (unittest.TestCase,), _borrow(_Worker))


class TranscriptPositionTestCase(ApiFixtures):
    def test_a_position_that_is_not_a_number_is_a_400(self):
        channel = self.channel()
        episode = self.episode(channel)
        self.long_transcript(episode, count=30)
        for raw in ("nan", "inf", "-inf", "1e999", "1e300"):
            with self.subTest(at=raw):
                r = self.client.get(
                    "/api/podcast/episode/%s/transcript?at=%s" % (episode.id, raw)
                )
                self.assertEqual(r.status_code, 400, r.get_data(as_text=True)[:200])
        ok = self.client.get("/api/podcast/episode/%s/transcript?at=12.5" % episode.id)
        self.assertEqual(ok.status_code, 200)


class WorkerChunkNumberTestCase(WorkerFixtures):
    def test_an_infinite_offset_is_a_400(self):
        episode = self.episode(duration=1200)
        self.enqueue(episode)
        _worker, token = self.make_worker()
        lease = self.claimed(token)["lease"]
        for field in ("start_ms", "duration_ms"):
            body = {"start_ms": 0, "duration_ms": 600000, "segments": []}
            raw = json.dumps(body).replace('"%s": %d' % (field, body[field]), '"%s": 1e999' % field)
            self.assertIn("1e999", raw)
            with self.subTest(field=field):
                r = self.app.test_client().post(
                    "/api/transcribe/worker/%s/chunk" % self.episode_id(lease),
                    data=raw,
                    content_type="application/json",
                    headers=self.headers(token, lease),
                )
                self.assertEqual(r.status_code, 400, r.get_data(as_text=True)[:200])


if __name__ == "__main__":
    unittest.main()
