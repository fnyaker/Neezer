# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""``POST /api/genre/embeddings`` reads its batch in one statement, not one
per id (it was a ``SELECT`` per id: 200 for a full batch, and the studio pages
its whole training set through this route)."""

from .test_deezer import count_statements
from .test_detach_a import _AppCase


class EmbeddingsCostTestCase(_AppCase):
    def _selects(self, ids):
        with count_statements() as counts:
            rv = self.client.post("/api/genre/embeddings", json={"ids": ids})
        self.assertEqual(rv.status_code, 200, rv.get_data(as_text=True))
        return counts["SELECT"], rv.get_json()

    def test_the_cost_does_not_grow_with_the_batch(self):
        tracks = [self.make_track(str(1000 + i), "T%d" % i) for i in range(40)]
        # Both spellings of an id, a stranger and rubbish, like a real batch.
        few = [str(tracks[0].id), "1001"]
        many = [str(t.id) for t in tracks[:20]] + [str(1020 + i) for i in range(20)]
        many += ["999999999", "not-an-id", ""]
        small, _ = self._selects(few)
        large, body = self._selects(many)
        self.assertEqual(large, small)
        self.assertEqual(body["embeddings"], {})
        self.assertEqual(body["stale"], 0)
