# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A publisher that does not answer is not an episode without chapters; a
construction summary that is not a number is a 400, not a crash."""

import json
import unittest
from unittest import mock

from neezer.db import PodcastChapter, PodcastChapterScan
from neezer.deezer import chapters, construction

from .test_chapters import PodcastAppTestCase as _Base


class UnreachablePublisherTestCase(_Base):
    def setUp(self):
        super().setUp()
        enabled = mock.patch.object(chapters, "_urls_enabled", lambda: True)
        enabled.start()
        self.addCleanup(enabled.stop)

    def _fetched(self):
        episode = self.episode(archived=True)
        document = [(0, None, "Intro"), (10000, None, "Sujet")]
        with mock.patch.object(chapters, "url_from_tags", lambda path: "https://pub.example/c.json"), \
                mock.patch.object(chapters, "fetch_json_chapters", lambda url: (document, None)):
            self.assertEqual(chapters.fetch_for_episode(episode.id), 2)
        return episode

    def _titles(self, episode):
        return [c.title for c in PodcastChapter.select()
                .where(PodcastChapter.episode == episode.id).order_by(PodcastChapter.idx)]

    def test_a_failed_fetch_keeps_the_chapters_fetched_before(self):
        episode = self._fetched()
        with mock.patch.object(chapters, "url_from_tags", lambda path: "https://pub.example/c.json"), \
                mock.patch.object(chapters, "fetch_json_chapters",
                                  lambda url: (None, "pub.example: timed out")):
            chapters.fetch_for_episode(episode.id)
        self.assertEqual(self._titles(episode), ["Intro", "Sujet"])
        scan = PodcastChapterScan.get(PodcastChapterScan.episode == episode.id)
        self.assertEqual((scan.source, scan.n_chapters), ("json", 2))
        self.assertIn("timed out", scan.error)

    def test_a_publisher_that_answers_with_nothing_does_clear_them(self):
        episode = self._fetched()
        with mock.patch.object(chapters, "url_from_tags", lambda path: "https://pub.example/c.json"), \
                mock.patch.object(chapters, "fetch_json_chapters", lambda url: ([], None)):
            chapters.fetch_for_episode(episode.id)
        self.assertEqual(self._titles(episode), [])


class ConstructionCleanTestCase(unittest.TestCase):
    def test_an_infinite_frame_count_is_refused_as_any_bad_value(self):
        payload = json.loads('{"n": 1e999, "features": {}}')
        with self.assertRaises(ValueError):
            construction.clean(payload)


del _Base

if __name__ == "__main__":
    unittest.main()
