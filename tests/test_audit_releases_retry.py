# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""releases: an error is not an answer, and a quiet tick reads the watch once.

* ``similar_artists`` failing with a plain ``ProviderError`` (a malformed
  answer: "condemns nothing") stamped the favourite's neighbourhood as read for
  a week, like a real answer. It is asked again the next day.
* Every 15-minute tick issued one ``SELECT`` per watched artist (up to 1 500)
  even when nothing was due.
"""

import datetime
import logging

from neezer import db as dbmod
from neezer import openartists, releases
from neezer.db import ArtistLink, ArtistWatch, Meta
from neezer.providers.errors import NotFound, ProviderError
from neezer.providers.fake import FakeProvider

from .test_discover import _Library


class _Statements(logging.Handler):
    """The statements peewee sends that touch ``artist_watch``."""

    def __init__(self):
        super().__init__(logging.DEBUG)
        self.seen = []

    def emit(self, record):
        sql = str(record.msg[0] if isinstance(record.msg, tuple) else record.msg)
        if "artist_watch" in sql:
            self.seen.append(sql)


class _Releases(_Library):
    def setUp(self):
        super().setUp()
        self.fake = FakeProvider(id="deezer")
        self.app.providers._providers.clear()
        self.app.providers.register(self.fake)
        self.fake.releases = {}
        self.fake.related = {"100": [{"ref": "200", "name": "Near"}]}
        self.fake.tops = {}
        ArtistLink.delete().execute()  # the library's own seed
        Meta.insert(key=releases.KEY_CLOSE, value="2").on_conflict_replace().execute()
        # The open services (MusicBrainz, ListenBrainz) are the network: off.
        Meta.insert(key=openartists.KEY_EXT, value="0").on_conflict_replace().execute()

    def run_job(self, **kw):
        return releases.run_once(self.app, stats={"pause": 0}, **kw)

    def _later(self, **delta):
        """Move every stamp back, as if that much time had passed."""
        back = datetime.timedelta(**delta)
        for row in ArtistWatch.select():
            ArtistWatch.update(
                linked=row.linked - back if row.linked else None,
                checked=row.checked - back if row.checked else None,
            ).where(
                (ArtistWatch.provider == row.provider) & (ArtistWatch.ref == row.ref)
            ).execute()


class FailedNeighbourhoodTestCase(_Releases):
    def test_an_error_is_asked_again_the_next_day_not_the_next_week(self):
        self.fake.fail = {"similar_artists": ProviderError("malformed answer", provider="deezer")}
        self.run_job()
        self.assertEqual(ArtistLink.select().count(), 0)
        self.fake.fail = None

        # Not at the next tick: an artist that errors for good costs one call a day.
        self.fake.calls.clear()
        self.run_job()
        self.assertEqual(self.fake.calls.get("similar_artists", 0), 0)

        self._later(hours=25)
        self.fake.calls.clear()
        self.run_job()
        self.assertGreaterEqual(self.fake.calls.get("similar_artists", 0), 1)
        self.assertEqual(
            [link.other_ref for link in ArtistLink.select().where(ArtistLink.artist_ref == "100")],
            ["200"],
        )

    def test_an_artist_the_provider_does_not_know_waits_its_week(self):
        self.fake.fail = {"similar_artists": NotFound("no such artist", provider="deezer")}
        self.run_job()
        self._later(hours=25)
        self.fake.calls.clear()
        self.run_job()
        self.assertEqual(self.fake.calls.get("similar_artists", 0), 0)

    def test_an_answer_waits_its_week(self):
        self.run_job()
        self._later(hours=25)
        self.fake.calls.clear()
        self.run_job()
        self.assertEqual(self.fake.calls.get("similar_artists", 0), 0)
        self._later(days=7)
        self.run_job()
        self.assertGreaterEqual(self.fake.calls.get("similar_artists", 0), 1)


class QuietTickTestCase(_Releases):
    def _quiet_tick(self):
        handler = _Statements()
        log = logging.getLogger("peewee")
        level = log.level
        log.addHandler(handler)
        log.setLevel(logging.DEBUG)
        try:
            self.run_job()
        finally:
            log.removeHandler(handler)
            log.setLevel(level)
        return handler.seen

    def test_the_statements_do_not_grow_with_the_artists_watched(self):
        self.run_job()
        few = len(self._quiet_tick())
        watched = ArtistWatch.select().count()
        self.fake.related = {"100": [{"ref": str(200 + i), "name": f"Near {i}"} for i in range(40)]}
        Meta.insert(key=releases.KEY_CLOSE, value="5").on_conflict_replace().execute()
        self.run_job(force=True)
        self.assertGreater(ArtistWatch.select().count(), watched + 2)
        many = len(self._quiet_tick())
        self.assertEqual(many, few, (few, many))
        self.assertLessEqual(few, 5)

    def test_a_renamed_artist_is_still_renamed(self):
        self.run_job()
        ArtistWatch.update(name="Old name").where(ArtistWatch.ref == "100").execute()
        self.run_job()
        self.assertNotEqual(ArtistWatch.get(ArtistWatch.ref == "100").name, "Old name")
