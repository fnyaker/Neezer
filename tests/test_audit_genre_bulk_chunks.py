# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A bulk tag writes its rows in pieces an old SQLite accepts.

SQLite before 3.32 binds at most 999 parameters in a statement. The bulk tag
sent every row (3 parameters each) in ONE insert: past 333 tracks it was
« too many SQL variables », a 500, and nothing tagged. The connection's own
limit is lowered here to the old build's, which is the same refusal.
"""

import sqlite3
import unittest

from neezer.db import TrackTag, db

from . import test_webui as _tw

OLD_SQLITE_VARIABLES = 999


@unittest.skipUnless(
    hasattr(sqlite3.Connection, "setlimit"), "needs sqlite3.Connection.setlimit (3.11+)"
)
class BulkTagChunksTestCase(_tw.GenreStudioTestCase):
    def test_four_hundred_tracks_are_tagged_under_the_old_limit(self):
        self._login()
        tag = self._tag("Frenchcore", "hard")
        tracks = [self._track(str(870000 + i)) for i in range(400)]
        conn = db.connection()
        previous = conn.setlimit(sqlite3.SQLITE_LIMIT_VARIABLE_NUMBER, OLD_SQLITE_VARIABLES)
        try:
            rv = self.client.post(
                "/api/genre/bulk",
                json={"tracks": [str(t.id) for t in tracks], "tag": tag["id"]},
            )
        finally:
            conn.setlimit(sqlite3.SQLITE_LIMIT_VARIABLE_NUMBER, previous)
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        self.assertEqual(rv.json["applied"], 400)
        self.assertEqual(TrackTag.select().where(TrackTag.tag == tag["id"]).count(), 400)


for _name in dir(_tw.GenreStudioTestCase):
    if _name.startswith("test"):
        setattr(BulkTagChunksTestCase, _name, None)
