# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The silence threshold of ``/api/audio/edges`` is a whole number of dB.

It was a free float in the cache key: ``?db=-45.0001``, ``-45.0002``… were as
many cache misses, each one a whole-file ffmpeg decode in a request thread.
"""

import os
from unittest import mock

from neezer.webui import edges

from .test_detach_a import _AppCase


class EdgesThresholdTestCase(_AppCase):
    def test_the_threshold_is_clamped_and_whole(self):
        self.assertEqual(edges._clamp_threshold("-45.2"), -45.0)
        self.assertEqual(edges._clamp_threshold("-44.6"), -45.0)
        self.assertEqual(edges._clamp_threshold("-1000"), edges.MIN_THRESHOLD)
        self.assertEqual(edges._clamp_threshold("0"), edges.MAX_THRESHOLD)
        for raw in ("nan", "inf", "-inf", "x", None):
            self.assertIn(
                edges._clamp_threshold(raw),
                (edges.DEFAULT_THRESHOLD, edges.MIN_THRESHOLD, edges.MAX_THRESHOLD),
            )

    def test_neighbouring_thresholds_measure_the_file_once(self):
        track = self.make_track()
        path = os.path.join(self.archive, "one.flac")
        with open(path, "wb") as f:
            f.write(b"fLaC" + b"\0" * 1024)
        track.path = path
        track.save()
        runs = []

        def detect(p, threshold):
            runs.append(threshold)
            return [], 200.0

        with mock.patch.object(edges, "_ffmpeg_available", return_value=True), \
                mock.patch.object(edges, "_detect", side_effect=detect):
            for i in range(50):
                rv = self.client.get(
                    "/api/audio/edges/%s?db=%s" % (track.id, -45.0 + i / 1000.0)
                )
                self.assertEqual(rv.status_code, 200)
                self.assertEqual(rv.get_json()["threshold"], -45.0)
                rv.close()
        # 50 requests, 50 distinct floats: one decode.
        self.assertEqual(runs, [-45.0])
