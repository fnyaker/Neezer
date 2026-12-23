# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Schema 20261220, tested as an UPGRADE of a database that holds rows.

Podcast markers are stored in seconds, but the native apps (desktop and
Android) sent milliseconds: a marker placed at 10:00 on a phone was stored as
600000. The migration divides such a row by 1000, and only when the episode's
duration is known, the stored value lies past its end, and the divided value
lands inside it. Nothing else moves.

The PostgreSQL and MySQL parts run against ``NEEZER_TEST_DATABASE`` (the
convention of ``tests/test_schema_external.py``) and are skipped without it.
"""

import os
import tempfile
import unittest
from urllib.parse import urlparse

from neezer import db as dbmod
from neezer.db import (
    Meta,
    PodcastChannel,
    PodcastEpisode,
    PodcastMarker,
    User,
    db,
    init_database,
    release_database,
)

PREVIOUS = "20261207"
URI = os.environ.get("NEEZER_TEST_DATABASE", "")


def _seed():
    """An hour-long episode, an episode of unknown length, and their markers.

    Returns ``{name: (marker id, position expected after the upgrade)}``."""
    user = User.create(name="owner", password="x", salt="y")
    channel = PodcastChannel.create(user=user, url="https://example.test/f", title="Show")
    hour = PodcastEpisode.create(channel=channel, title="Hour", duration=3600)
    unknown = PodcastEpisode.create(channel=channel, title="Unknown", duration=0)

    def marker(episode, position):
        return PodcastMarker.create(user=user, episode=episode, position=position).id

    return {
        # 10:00 sent in milliseconds by a phone.
        "phone": (marker(hour, 600000), 600),
        # 10:00.999: the floor, not the rounding.
        "floor": (marker(hour, 600999), 600),
        # The very end, in milliseconds.
        "end": (marker(hour, 3600000), 3600),
        # A correct marker (12:34) from the web app.
        "seconds": (marker(hour, 754), 754),
        # A correct marker on the last second.
        "last": (marker(hour, 3600), 3600),
        # Divided it would still lie past the end (4000 > 3600): not a marker
        # in milliseconds of this episode, left alone.
        "too_far": (marker(hour, 4000000), 4000000),
        # No duration to judge against: left alone.
        "unknown": (marker(unknown, 600000), 600000),
    }


def _positions(seeded):
    return {
        name: PodcastMarker.get_by_id(mid).position for name, (mid, _) in seeded.items()
    }


def _expected(seeded):
    return {name: want for name, (_, want) in seeded.items()}


class _UpgradeMixin:
    provider = None

    def _boot(self):
        init_database(self.uri)

    def test_a_marker_in_milliseconds_is_brought_back_to_seconds(self):
        self._boot()
        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
        self.assertEqual(_positions(self.seeded), _expected(self.seeded))
        self.assertEqual(PodcastMarker.select().count(), len(self.seeded))
        self.assertEqual(PodcastEpisode[self._hour()].duration, 3600)

    def test_the_migration_replays_without_changing_anything(self):
        self._boot()
        for _ in range(2):
            with db.atomic():
                dbmod.execute_sql_resource_script(
                    f"schema/migration/{self.provider}/20261220.sql"
                )
        self.assertEqual(_positions(self.seeded), _expected(self.seeded))

    def test_the_repair_path_does_not_replay_it(self):
        # A web marker past an episode whose declared duration is too short:
        # after the upgrade it is a seconds value, and the boot repair (which
        # replays every idempotent migration when a column is missing) must
        # not divide it.
        self._boot()
        hour = self._hour()
        PodcastEpisode.update(duration=30).where(PodcastEpisode.id == hour).execute()
        late = PodcastMarker.create(
            user=User.get(User.name == "owner"), episode=hour, position=2000
        ).id
        release_database()
        self._drop_a_column()
        self._boot()
        self.assertEqual(dbmod._missing_columns(), [])
        self.assertEqual(PodcastMarker.get_by_id(late).position, 2000)

    def _hour(self):
        return PodcastEpisode.get(PodcastEpisode.title == "Hour").id


class SqliteUpgradeTestCase(_UpgradeMixin, unittest.TestCase):
    provider = "sqlite"

    def setUp(self):
        self.file = tempfile.mkstemp(suffix=".db")
        self.uri = "sqlite:///" + self.file[1]
        init_database(self.uri)
        self.seeded = _seed()
        Meta.update(value=PREVIOUS).where(Meta.key == "schema_version").execute()
        release_database()

    def tearDown(self):
        release_database()
        os.close(self.file[0])
        for suffix in ("", "-wal", "-shm"):
            try:
                os.remove(self.file[1] + suffix)
            except OSError:
                pass

    def _drop_a_column(self):
        import sqlite3

        conn = sqlite3.connect(self.file[1])
        conn.execute("ALTER TABLE provider_account DROP COLUMN options")
        conn.commit()
        conn.close()

    def test_the_previous_build_leaves_the_bug_in_place(self):
        # The same boot by a 20261207 build: the phone's marker still reads
        # as 6 days 22 h. What changes it is this migration, nothing else.
        from unittest import mock

        with mock.patch.object(dbmod, "SCHEMA_VERSION", PREVIOUS):
            init_database(self.uri)
        self.assertEqual(PodcastMarker.get_by_id(self.seeded["phone"][0]).position, 600000)


class _ExternalMixin(_UpgradeMixin):
    def setUp(self):
        if "test" not in urlparse(URI).path.lower():
            raise AssertionError("the database name must contain 'test'")
        self.uri = URI
        self.addCleanup(release_database)
        self._wipe()
        init_database(URI)
        self.seeded = _seed()
        Meta.update(value=PREVIOUS).where(Meta.key == "schema_version").execute()
        release_database()

    def _raw(self, *statements):
        database, _, _ = dbmod._database_from_uri(URI)
        database.connect()
        try:
            for statement in statements:
                database.execute_sql(statement)
        finally:
            database.close()

    def _drop_a_column(self):
        self._raw("ALTER TABLE provider_account DROP COLUMN options")


@unittest.skipUnless(
    urlparse(URI).scheme.startswith("postgres"),
    "NEEZER_TEST_DATABASE is not a PostgreSQL URI",
)
class PostgresUpgradeTestCase(_ExternalMixin, unittest.TestCase):
    provider = "postgres"

    def _wipe(self):
        database, _, _ = dbmod._database_from_uri(URI)
        database.connect()
        try:
            for (name,) in database.execute_sql(
                "SELECT tablename FROM pg_tables WHERE schemaname = current_schema()"
            ).fetchall():
                database.execute_sql(f'DROP TABLE IF EXISTS "{name}" CASCADE')  # nosec B608
        finally:
            database.close()


@unittest.skipUnless(
    urlparse(URI).scheme.startswith("mysql"),
    "NEEZER_TEST_DATABASE is not a MySQL URI",
)
class MysqlUpgradeTestCase(_ExternalMixin, unittest.TestCase):
    provider = "mysql"

    def _wipe(self):
        database, _, _ = dbmod._database_from_uri(URI)
        database.connect()
        try:
            database.execute_sql("SET FOREIGN_KEY_CHECKS = 0")
            for (name,) in database.execute_sql(
                "SELECT table_name FROM information_schema.tables"
                " WHERE table_schema = DATABASE()"
            ).fetchall():
                database.execute_sql(f"DROP TABLE IF EXISTS `{name}`")  # nosec B608
            database.execute_sql("SET FOREIGN_KEY_CHECKS = 1")
        finally:
            database.close()


class MigrationTextTestCase(unittest.TestCase):
    """What no SQLite run can see: MySQL's "/" is a decimal division, and an
    INTEGER column rounds 600.999 up to 601."""

    def _statements(self, provider):
        return dbmod.split_sql_script(
            dbmod.get_resource_text(f"schema/migration/{provider}/20261220.sql")
        )

    def test_each_engine_runs_one_update(self):
        for provider in ("sqlite", "postgres", "mysql"):
            statements = self._statements(provider)
            self.assertEqual(len(statements), 1, provider)
            self.assertTrue(statements[0].startswith("UPDATE podcast_marker"), provider)

    def test_mysql_divides_as_integers(self):
        statement = self._statements("mysql")[0]
        self.assertIn("position DIV 1000", statement)
        self.assertNotIn("/", statement)


if __name__ == "__main__":
    unittest.main()
