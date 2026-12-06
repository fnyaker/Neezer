# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The cleanup never takes what was just archived, and orders the same on
every database."""

import os
import time
import unittest
from datetime import timedelta
from unittest import mock

from neezer.db import Track, now
from neezer.deezer import cleanup

from .test_archive_rules import CleanupTestCase as _Base


class FreshArchiveTestCase(_Base):
    def _archived_at(self, track, seconds_ago):
        Track.update(last_modification=int(time.time()) - seconds_ago).where(
            Track.id == track.id
        ).execute()

    def test_a_file_archived_minutes_ago_is_not_a_candidate(self):
        """Never reported as played yet: it is being played, or is next."""
        self._enable(clean_stale_days=0)
        fresh = self._track("1")
        self._archived_at(fresh, 300)
        old = self._track("2")
        self._archived_at(old, 3 * 24 * 3600)
        self.assertEqual([t.id for t, _ in cleanup.candidates(self.app)], [old.id])

    def test_a_run_short_of_space_leaves_the_fresh_file_on_disk(self):
        self._enable(clean_stale_days=0, clean_min_free_gb=10**9)  # always short
        fresh = self._track("1")
        self._archived_at(fresh, 300)
        old = self._track("2")
        self._archived_at(old, 3 * 24 * 3600)
        stats = cleanup.run(self.app)
        self.assertEqual(stats["deleted"], 1)
        self.assertTrue(os.path.isfile(fresh.path))
        self.assertFalse(os.path.isfile(old.path))

    def test_never_played_goes_first_whatever_the_database_does_with_null(self):
        self._enable()
        played = self._track("1", played=now() - timedelta(days=400), plays=0)
        never = self._track("2", played=None, plays=0)
        for order in ("oldest_play", "least_played"):
            self._enable(clean_order=order)
            got = [t.id for t, _ in cleanup.candidates(self.app)]
            self.assertEqual(got, [never.id, played.id], order)
        # The order is written in the statement, not left to the engine's
        # default (PostgreSQL sorts NULL last in ascending order).
        seen = []
        database = Track._meta.database.obj
        real = database.execute_sql

        def spy(sql, *a, **k):
            seen.append(sql)
            return real(sql, *a, **k)

        with mock.patch.object(database, "execute_sql", spy):
            cleanup.candidates(self.app)
        ordered = [q for q in seen if "ORDER BY" in q and "last_play" in q]
        self.assertTrue(ordered)
        self.assertIn("CASE", ordered[0].split("ORDER BY", 1)[1])


# The inherited cases are CleanupTestCase's own; they run in their module.
for _name in [n for n in dir(_Base) if n.startswith("test_")]:
    setattr(FreshArchiveTestCase, _name, None)
del _Base


if __name__ == "__main__":
    unittest.main()
