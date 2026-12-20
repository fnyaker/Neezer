# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Schema 20261207, tested as an UPGRADE of a database that holds rows.

* SQLite / MySQL: the uploads that were there before 20260730 never got their
  owner (the path carries the user id WITH dashes, the column stores 32 digits).
* PostgreSQL / MySQL: ``track_analysis.style`` holds a genre name of up to 64
  characters and was ``VARCHAR(24)``.
* MySQL: ``genre_model`` blobs were ``TEXT`` (65 535 bytes) and seven foreign
  keys written inside the column list were never created.

The PostgreSQL part runs against ``NEEZER_TEST_DATABASE`` (the convention of
``tests/test_schema_external.py``) and is skipped without it. No MySQL server
here: its migration is driven with a recording cursor, and its base schema is
read as text.
"""

import importlib
import os
import sys
import tempfile
import types
import unittest
import uuid
from unittest import mock
from urllib.parse import urlparse

from neezer import db as dbmod
from neezer.db import (
    Album,
    Artist,
    Folder,
    Meta,
    Track,
    TrackAnalysis,
    User,
    db,
    init_database,
    release_database,
)

PREVIOUS = "20261204"
URI = os.environ.get("NEEZER_TEST_DATABASE", "")
LONG_STYLE = "Musique électronique expérimentale et improvisée du monde"[:64]


def _seed():
    """A user with an ownerless upload, somebody else's upload, a shared title."""
    owner = User.create(name="owner", password="x", salt="y")
    other = User.create(name="other", password="x", salt="y")
    root = Folder.create(root=True, name="Deezer", path="/a")
    artist = Artist.create(name="a")
    album = Album.create(name="b", artist=artist)

    def track(path, **more):
        return Track.create(
            disc=1, number=1, title=os.path.basename(path), duration=3,
            has_art=False, album=album, artist=artist, bitrate=1, path=path,
            last_modification=1, root_folder=root, folder=root, **more,
        )

    mine = track(f"/a/Uploads/{owner.id}/x.flac")
    theirs = track(f"/a/Uploads/{owner.id}/kept.flac", owner=other)
    shared = track("/a/Artist/Album/y.flac")
    stray = track(f"/a/Uploads/{uuid.uuid4()}/z.flac")
    TrackAnalysis.create(track=shared, style="rock", bpm=120.0)
    return owner, other, mine, theirs, shared, stray


class SqliteUpgradeTestCase(unittest.TestCase):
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

    def _owner(self, track):
        return Track.select(Track.owner).where(Track.id == track.id).tuples()[0][0]

    def test_an_upload_from_before_20260730_gets_its_owner(self):
        owner, other, mine, theirs, shared, stray = self.seeded
        init_database(self.uri)

        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
        self.assertEqual(self._owner(mine), owner.id)
        # Nothing else moves: an owner already set, a shared title, an upload
        # directory nobody's id matches.
        self.assertEqual(self._owner(theirs), other.id)
        self.assertIsNone(self._owner(shared))
        self.assertIsNone(self._owner(stray))
        self.assertEqual(Track.select().count(), 4)
        self.assertEqual(TrackAnalysis[shared.id].style, "rock")

    def test_the_migration_replays_without_changing_anything(self):
        owner, other, mine, theirs, shared, stray = self.seeded
        init_database(self.uri)
        before = list(Track.select(Track.id, Track.owner).order_by(Track.id).tuples())
        for _ in range(2):
            with db.atomic():
                dbmod.execute_sql_resource_script(
                    "schema/migration/sqlite/20261207.sql"
                )
        after = list(Track.select(Track.id, Track.owner).order_by(Track.id).tuples())
        self.assertEqual(before, after)

    def test_the_old_comparison_matched_nothing(self):
        # What 20260730 did: the path against the id as stored (no dash).
        owner = self.seeded[0]
        init_database(self.uri)
        stored = db.execute_sql("SELECT id FROM user WHERE name = 'owner'").fetchone()[0]
        self.assertEqual(stored, owner.id.hex)
        self.assertNotIn(stored, self.seeded[2].path)


@unittest.skipUnless(
    urlparse(URI).scheme.startswith("postgres"),
    "NEEZER_TEST_DATABASE is not a PostgreSQL URI",
)
class PostgresUpgradeTestCase(unittest.TestCase):
    def setUp(self):
        if "test" not in urlparse(URI).path.lower():
            raise AssertionError("the database name must contain 'test'")
        self.addCleanup(release_database)
        self._wipe()
        init_database(URI)
        self.seeded = _seed()
        # The database as 20261204 left it.
        db.execute_sql("ALTER TABLE track_analysis ALTER COLUMN style TYPE VARCHAR(24)")
        Meta.update(value=PREVIOUS).where(Meta.key == "schema_version").execute()
        release_database()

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

    def _style_length(self):
        return db.execute_sql(
            "SELECT character_maximum_length FROM information_schema.columns"
            " WHERE table_name = 'track_analysis' AND column_name = 'style'"
        ).fetchone()[0]

    def test_the_old_column_refused_a_long_genre_name(self):
        shared = self.seeded[4]
        database, _, _ = dbmod._database_from_uri(URI)
        database.connect()
        try:
            with self.assertRaises(Exception) as caught:
                database.execute_sql(
                    "UPDATE track_analysis SET style = %s WHERE track_id = %s",
                    (LONG_STYLE, str(shared.id)),
                )
            self.assertIn("character varying(24)", str(caught.exception))
        finally:
            database.close()

    def test_an_upgraded_database_stores_it_and_keeps_its_rows(self):
        owner, other, mine, theirs, shared, stray = self.seeded
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
        self.assertEqual(self._style_length(), 64)
        self.assertEqual(TrackAnalysis[shared.id].style, "rock")
        self.assertEqual(TrackAnalysis[shared.id].bpm, 120.0)
        TrackAnalysis.update(style=LONG_STYLE).where(
            TrackAnalysis.track == shared.id
        ).execute()
        self.assertEqual(TrackAnalysis[shared.id].style, LONG_STYLE)
        self.assertEqual(Track.select().count(), 4)
        self.assertEqual(User.select().count(), 2)
        self.assertEqual(Track[theirs.id].owner_id, other.id)

    def test_the_migration_replays_without_changing_anything(self):
        init_database(URI)
        for _ in range(2):
            with db.atomic():
                dbmod.execute_sql_resource_script(
                    "schema/migration/postgres/20261207.sql"
                )
        self.assertEqual(self._style_length(), 64)
        self.assertEqual(TrackAnalysis.select().count(), 1)


class _Cursor:
    """Records what the MySQL migration sends, and answers the catalogue."""

    def __init__(self, columns, constraints, refuse=()):
        self.columns = columns
        self.constraints = set(constraints)
        self.refuse = refuse
        self.sent = []
        self._row = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def execute(self, sql, args=None):
        if "information_schema.columns" in sql:
            self._row = self.columns.get(tuple(args))
            return
        if "information_schema.table_constraints" in sql:
            self._row = (1 if args[1] in self.constraints else 0,)
            return
        if any(word in sql for word in self.refuse):
            raise RuntimeError("errno 150: foreign key constraint is incorrectly formed")
        self.sent.append(sql)

    def fetchone(self):
        return self._row


class _Connection:
    def __init__(self, cursor):
        self._cursor = cursor
        self.commits = self.rollbacks = 0
        self.closed = False

    def cursor(self):
        return self._cursor

    def commit(self):
        self.commits += 1

    def rollback(self):
        self.rollbacks += 1

    def close(self):
        self.closed = True


OLD_COLUMNS = {
    ("genre_model", "labels"): ("text", 65535),
    ("genre_model", "weights"): ("text", 65535),
    ("genre_model", "metrics"): ("text", 65535),
    ("track_analysis", "style"): ("varchar", 24),
}
NEW_COLUMNS = {
    ("genre_model", "labels"): ("mediumtext", 16777215),
    ("genre_model", "weights"): ("longtext", 4294967295),
    ("genre_model", "metrics"): ("longtext", 4294967295),
    ("track_analysis", "style"): ("varchar", 64),
}


class MysqlMigrationTestCase(unittest.TestCase):
    """No MySQL server here: the statements are read, not executed."""

    def _run(self, columns, constraints=(), refuse=()):
        cursor = _Cursor(columns, constraints, refuse)
        connection = _Connection(cursor)
        fake = types.ModuleType("pymysql")
        fake.connect = lambda **args: connection
        name = "neezer.schema.migration.mysql.20261207"
        with mock.patch.dict(sys.modules, {"pymysql": fake, "MySQLdb": None}):
            sys.modules.pop(name, None)
            try:
                importlib.import_module(name).apply({})
            finally:
                sys.modules.pop(name, None)
        return cursor, connection

    def test_an_old_database_is_widened_backfilled_and_constrained(self):
        cursor, connection = self._run(OLD_COLUMNS)
        sent = cursor.sent
        self.assertIn("ALTER TABLE `genre_model` MODIFY `weights` LONGTEXT NOT NULL", sent)
        self.assertIn("ALTER TABLE `genre_model` MODIFY `metrics` LONGTEXT", sent)
        self.assertIn("ALTER TABLE `genre_model` MODIFY `labels` MEDIUMTEXT NOT NULL", sent)
        self.assertIn("ALTER TABLE track_analysis MODIFY style VARCHAR(64)", sent)
        self.assertEqual(sum(s.startswith("UPDATE track JOIN") for s in sent), 1)
        added = [s for s in sent if "ADD CONSTRAINT" in s]
        self.assertEqual(len(added), 9)
        for statement in added:
            self.assertIn("ON DELETE CASCADE", statement)
        # The orphans go before each constraint, never after.
        for index, statement in enumerate(sent):
            if "ADD CONSTRAINT" in statement:
                self.assertTrue(sent[index - 1].startswith("DELETE FROM"), sent[index - 1])
        # A NULL provider_account.user_id is the shared account: it stays.
        self.assertIn(
            "DELETE FROM `provider_account` WHERE `user_id` IS NOT NULL"
            " AND `user_id` NOT IN (SELECT id FROM `user`)",
            sent,
        )
        self.assertTrue(connection.closed)
        self.assertEqual(connection.rollbacks, 0)

    def test_a_migrated_database_is_left_alone(self):
        mod = importlib.import_module  # the names, read from the module itself
        with mock.patch.dict(sys.modules, {"pymysql": types.ModuleType("pymysql"), "MySQLdb": None}):
            sys.modules.pop("neezer.schema.migration.mysql.20261207", None)
            names = [fk[3] for fk in mod("neezer.schema.migration.mysql.20261207").FOREIGN_KEYS]
            sys.modules.pop("neezer.schema.migration.mysql.20261207", None)
        cursor, _ = self._run(NEW_COLUMNS, constraints=names)
        # Only the backfill, which fills nothing twice (owner_id IS NULL).
        self.assertEqual(len(cursor.sent), 1)
        self.assertIn("track.owner_id IS NULL", cursor.sent[0])

    def test_a_constraint_that_cannot_be_added_does_not_stop_the_boot(self):
        with self.assertLogs("neezer.schema.migration.mysql.20261207", "WARNING") as logs:
            cursor, connection = self._run(
                OLD_COLUMNS, refuse=("remote_link_user_fk",)
            )
        self.assertEqual(connection.rollbacks, 1)
        self.assertEqual(len(logs.output), 1)
        self.assertIn("remote_link_user_fk", logs.output[0])
        self.assertEqual(sum("ADD CONSTRAINT" in s for s in cursor.sent), 8)
        self.assertTrue(connection.closed)

    def test_the_backfill_rebuilds_the_dashed_id(self):
        # Checked on SQLite, which stores the id the same way (32 digits): the
        # MySQL expression gives the form the upload directory is named with.
        user_id = uuid.uuid4()
        h = user_id.hex
        rebuilt = "-".join((h[0:8], h[8:12], h[12:16], h[16:20], h[20:]))
        self.assertEqual(rebuilt, str(user_id))
        cursor, _ = self._run(NEW_COLUMNS)
        for start, length in ((1, 8), (9, 4), (13, 4), (17, 4)):
            self.assertIn(f"SUBSTRING(u.id, {start}, {length})", cursor.sent[0])
        self.assertIn("SUBSTRING(u.id, 21)", cursor.sent[0])


class BaseSchemaTestCase(unittest.TestCase):
    def _read(self, engine):
        path = os.path.join(os.path.dirname(dbmod.__file__), "schema", f"{engine}.sql")
        with open(path, encoding="utf-8") as fh:
            return fh.read()

    def _table(self, sql, name):
        start = sql.index(f"CREATE TABLE IF NOT EXISTS {name} (")
        return sql[start:sql.index(";", start)]

    def test_style_is_64_wide_in_every_base_schema(self):
        for engine in ("sqlite", "postgres", "mysql"):
            table = self._table(self._read(engine), "track_analysis")
            self.assertIn("style VARCHAR(64)", table, engine)

    def test_mysql_keeps_a_model_larger_than_64_kb(self):
        table = self._table(self._read("mysql"), "genre_model")
        self.assertIn("weights LONGTEXT NOT NULL", table)
        self.assertIn("metrics LONGTEXT", table)
        self.assertIn("labels MEDIUMTEXT NOT NULL", table)

    def test_mysql_declares_no_foreign_key_inside_a_column(self):
        # "col TYPE REFERENCES t(id) ON DELETE CASCADE" is parsed and dropped by
        # MySQL: every cascade has to be a CONSTRAINT ... FOREIGN KEY clause.
        for line in self._read("mysql").splitlines():
            line = line.strip()
            if "ON DELETE" in line and "REFERENCES" in line:
                self.assertRegex(
                    line, r"^(CONSTRAINT \w+ )?FOREIGN KEY", line
                )


if __name__ == "__main__":
    unittest.main()
