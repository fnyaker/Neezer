# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A history page that asks for no summary does not pay for one.

The 30-day summary does not depend on the cursor, yet every « load more » ran
its statements again. ``?summary=0`` skips them; a client that says nothing
(every app already installed) still gets the summary on every page.
"""

import datetime

from neezer import db as dbmod

from .test_deezer import count_statements
from .test_history import _HistoryCase


class HistorySummaryCostTestCase(_HistoryCase):
    def setUp(self):
        super().setUp()
        now = dbmod.now()
        for i in range(30):
            self._event(self.tracks["A1"], now - datetime.timedelta(minutes=i))

    def _selects(self, url):
        with count_statements() as counts:
            rv = self.client.get(url)
        self.assertEqual(rv.status_code, 200)
        return counts["SELECT"], rv.get_json()

    def test_a_page_without_summary_saves_its_statements(self):
        with_summary, full = self._selects("/api/history?limit=10")
        without, page = self._selects("/api/history?limit=10&summary=0")
        self.assertEqual(full["summary"]["listens"], 30)
        self.assertIsNone(page["summary"])
        self.assertEqual(page["events"], full["events"])
        self.assertEqual(page["next"], full["next"])
        # Measured: the summary is 5 of the page's SELECTs (three aggregates,
        # the top titles' rows and their credits).
        self.assertEqual(with_summary - without, 5)

    def test_a_client_that_says_nothing_keeps_the_summary_on_every_page(self):
        _, first = self._selects("/api/history?limit=10")
        cursor = first["next"]
        _, second = self._selects(
            "/api/history?limit=10&before=%s&before_id=%s"
            % (cursor["before"], cursor["before_id"])
        )
        self.assertEqual(second["summary"]["listens"], 30)
