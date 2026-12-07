# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A head that cannot be used is found out once, not once per track; and the
cover store is not walked on every status poll."""

import json
import os
import shutil
import tempfile
import unittest
from unittest import mock

from neezer.db import GenreModel
from neezer.deezer import coverstore
from neezer.deezer import genre as gen

from .testbase import TestBase


class UnusableHeadTestCase(TestBase):
    def setUp(self):
        super().setUp()
        gen.invalidate()
        self.addCleanup(gen.invalidate)

    def test_a_head_that_will_not_parse_is_decoded_and_logged_once(self):
        GenreModel.create(
            labels=json.dumps(["a", "b"]), weights="AAAA", dim=4, active=True,
        )
        decodes = []
        real = gen._decode_f16

        def counting(blob):
            decodes.append(1)
            return real(blob)

        with mock.patch.object(gen, "_decode_f16", counting), \
                self.assertLogs("neezer.deezer.genre", "WARNING") as logs:
            for _ in range(50):  # fifty tracks of one re-decide pass
                self.assertIsNone(gen.active_head())
        self.assertEqual(len(decodes), 1)
        self.assertEqual(len(logs.records), 1)

    def test_no_head_is_one_query_not_one_per_track(self):
        database = GenreModel._meta.database.obj
        real = database.execute_sql
        seen = []

        def spy(sql, *a, **k):
            seen.append(sql)
            return real(sql, *a, **k)

        with mock.patch.object(database, "execute_sql", spy):
            for _ in range(50):
                self.assertIsNone(gen.active_head())
        self.assertEqual(len(seen), 1)

    def test_a_new_head_is_seen_at_once_after_invalidate(self):
        self.assertIsNone(gen.active_head())
        GenreModel.create(
            labels=json.dumps(["a", "b"]), weights="AAAA", dim=4, active=True,
        )
        gen.invalidate()
        with self.assertLogs("neezer.deezer.genre", "WARNING"):
            gen.active_head()


class CoverStatsTestCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, ignore_errors=True)
        coverstore._stats_memo.clear()
        self.addCleanup(coverstore._stats_memo.clear)

    def test_the_store_is_walked_once_for_many_polls_and_again_after_a_write(self):
        walks = []
        real = os.walk

        def walk(top, *a, **k):
            walks.append(top)
            return real(top, *a, **k)

        key = "0b0e5a5c-0000-4000-8000-000000000001"
        with mock.patch.object(coverstore.os, "walk", walk):
            self.assertEqual(coverstore._store_stats_cached(self.dir), {"files": 0, "bytes": 0})
            for _ in range(20):
                coverstore._store_stats_cached(self.dir)
            self.assertEqual(len(walks), 1)
            self.assertIsNotNone(coverstore.save_cover(self.dir, "album", key, b"x" * 10))
            self.assertEqual(coverstore._store_stats_cached(self.dir), {"files": 1, "bytes": 10})
            self.assertEqual(len(walks), 2)


if __name__ == "__main__":
    unittest.main()
