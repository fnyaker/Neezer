# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The SQLite -> PostgreSQL/MySQL copy and the migration runner, as an upgrade.

SQLite -> SQLite runs the engine-agnostic logic offline (as tests/test_dbmigrate.py
does). What each test pins:

* the ``meta`` table travels: the server secrets that seal every copied
  ``password_clear`` / ARL, and every value set in Réglages (it was left behind,
  so every Subsonic client was refused after the move);
* a copy that stopped half-way is redone at the next run, never declared
  complete (it used to boot on the partial database and rename the SQLite file);
* a private upload (``track.owner``) no longer makes the whole copy fail;
* a source that is behind on the schema is brought up to date first;
* the migration runner records the version after EACH migration.
"""

import hashlib
import os
import tempfile
import unittest
from unittest import mock

from neezer import db as dbmod
from neezer import utils
from neezer.db import (
    Album,
    Artist,
    Folder,
    Meta,
    Playlist,
    PlaylistTrack,
    StarredTrack,
    Track,
    User,
    init_database,
    migrate_database,
    release_database,
)
from neezer.managers.user import UserManager


def _forget_keys():
    """What a new process knows about the server secrets: nothing."""
    utils.__dict__["__key_cache"].clear()


class _TwoDatabases(unittest.TestCase):
    def setUp(self):
        self.src = tempfile.mkstemp(suffix=".db")
        self.dst = tempfile.mkstemp(suffix=".db")
        self.src_uri = "sqlite:///" + self.src[1]
        self.dst_uri = "sqlite:///" + self.dst[1]
        _forget_keys()

    def tearDown(self):
        release_database()
        _forget_keys()
        for fd, path in (self.src, self.dst):
            os.close(fd)
            for suffix in ("", "-wal", "-shm"):
                try:
                    os.remove(path + suffix)
                except OSError:
                    pass

    def _seed(self, owner=False):
        init_database(self.src_uri)
        root = Folder.create(root=True, name="Music", path="/music")
        artist = Artist.create(name="The Artist")
        album = Album.create(name="The Album", artist=artist)
        UserManager.add("alice", "Alic3", admin=True)
        alice = User.get(User.name == "alice")
        track = Track.create(
            disc=1,
            number=1,
            title="Song",
            duration=180,
            album=album,
            artist=artist,
            bitrate=1411,
            path="/music/song.flac",
            last_modification=0,
            root_folder=root,
            folder=root,
            owner=alice if owner else None,
        )
        playlist = Playlist.create(user=alice, name="Fav")
        PlaylistTrack.create(playlist=playlist, track=track, index=0)
        StarredTrack.create(user=alice, starred=track)
        return alice, track


class MetaTravelsTestCase(_TwoDatabases):
    def test_secrets_and_settings_are_copied(self):
        self._seed()
        secret = utils.get_secret_key("password_secret")
        Meta.create(key="ui.some_setting", value="42")
        release_database()
        _forget_keys()

        copied = migrate_database(self.src_uri, self.dst_uri)

        # The destination is now bound: same key, same setting.
        self.assertEqual(utils.get_secret_key("password_secret"), secret)
        self.assertEqual(Meta["ui.some_setting"].value, "42")
        # ...and its own schema_version, written by its own init.
        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
        # The report keeps listing the copied model tables only.
        self.assertNotIn("meta", copied)

    def test_subsonic_token_auth_still_works_after_the_copy(self):
        self._seed()
        release_database()
        _forget_keys()

        migrate_database(self.src_uri, self.dst_uri)
        _forget_keys()  # the server that boots on the new database

        salt = "c19b2d"
        token = hashlib.md5(("Alic3" + salt).encode("utf-8")).hexdigest()
        self.assertIsNotNone(UserManager.try_auth_token("alice", token, salt))

    def test_the_source_wins_over_a_value_the_destination_made_up(self):
        """The destination booted once, empty, and minted its own secret: the
        copied rows are sealed with the SOURCE's, so the source's is the truth.
        A key only the destination has is left alone."""
        self._seed()
        secret = utils.get_secret_key("password_secret")
        release_database()
        _forget_keys()

        init_database(self.dst_uri)
        other = utils.get_secret_key("password_secret")
        Meta.create(key="only.here", value="kept")
        release_database()
        _forget_keys()
        self.assertNotEqual(other, secret)

        migrate_database(self.src_uri, self.dst_uri)

        self.assertEqual(utils.get_secret_key("password_secret"), secret)
        self.assertEqual(Meta["only.here"].value, "kept")

    def test_the_source_schema_version_is_not_copied(self):
        self._seed()
        Meta.update(value="20200101").where(Meta.key == "schema_version").execute()
        # (a version in the past with every table present: nothing to replay
        # would be wrong, so put it back before the copy reads the source)
        Meta.update(value=dbmod.SCHEMA_VERSION).where(
            Meta.key == "schema_version"
        ).execute()
        Meta.create(key="x.marker", value="1")
        release_database()

        migrate_database(self.src_uri, self.dst_uri)
        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)
        self.assertEqual(Meta["x.marker"].value, "1")


class InterruptedCopyTestCase(_TwoDatabases):
    def _interrupt_after(self, table):
        def progress(name, count):
            if name == table:
                raise KeyboardInterrupt("container stopped")

        with self.assertRaises(KeyboardInterrupt):
            migrate_database(self.src_uri, self.dst_uri, progress=progress)
        release_database()

    def test_an_interrupted_copy_is_redone_not_declared_complete(self):
        self._seed()
        release_database()
        self._interrupt_after("user")

        # What the entrypoint runs at the next boot.
        copied = migrate_database(self.src_uri, self.dst_uri, skip_if_populated=True)

        self.assertIsNotNone(copied, "a partial copy was taken for a finished one")
        self.assertEqual(copied["playlist"], 1)
        self.assertEqual(User.select().count(), 1)
        self.assertEqual(Playlist.select().count(), 1)
        self.assertEqual(PlaylistTrack.select().count(), 1)
        self.assertEqual(StarredTrack.select().count(), 1)
        self.assertEqual(Track.select().count(), 1)

    def test_an_interrupted_copy_is_redone_without_the_flag_too(self):
        self._seed()
        release_database()
        self._interrupt_after("starred_track")

        copied = migrate_database(self.src_uri, self.dst_uri)
        self.assertEqual(copied["playlist_track"], 1)
        self.assertEqual(StarredTrack.select().count(), 1)

    def test_a_finished_copy_is_still_skipped(self):
        self._seed()
        release_database()
        migrate_database(self.src_uri, self.dst_uri)
        release_database()

        self.assertIsNone(
            migrate_database(self.src_uri, self.dst_uri, skip_if_populated=True)
        )
        release_database()
        with self.assertRaises(RuntimeError):
            migrate_database(self.src_uri, self.dst_uri)

    def test_a_destination_populated_by_other_means_boots_as_before(self):
        """A real install that never saw a copy (or was copied by an older
        release): users, no marker. It is skipped, never emptied."""
        self._seed()
        release_database()
        init_database(self.dst_uri)
        UserManager.add("carol", "Car0l", admin=True)
        release_database()

        self.assertIsNone(
            migrate_database(self.src_uri, self.dst_uri, skip_if_populated=True)
        )
        self.assertEqual([u.name for u in User.select()], ["carol"])
        release_database()
        with self.assertRaises(RuntimeError):
            migrate_database(self.src_uri, self.dst_uri)
        self.assertEqual([u.name for u in User.select()], ["carol"])

    def test_the_marker_does_not_stop_the_server_from_booting(self):
        self._seed()
        release_database()
        migrate_database(self.src_uri, self.dst_uri)
        release_database()
        init_database(self.dst_uri)
        self.assertEqual(User.select().count(), 1)


class CopyShapesTestCase(_TwoDatabases):
    def test_a_private_upload_keeps_its_owner(self):
        """``track.owner`` points at ``user``, copied AFTER ``track``: the row
        was refused by the foreign key and the whole copy failed."""
        alice, track = self._seed(owner=True)
        release_database()

        copied = migrate_database(self.src_uri, self.dst_uri)

        self.assertEqual(copied["track"], 1)
        self.assertEqual(Track.get().owner_id, alice.id)

    def test_a_source_behind_on_the_schema_is_upgraded_first(self):
        """New image and new DATABASE_URI in one go: the SQLite file is one
        release behind. It is migrated like a boot would, then copied."""
        self._seed()
        dbmod.db.execute_sql("ALTER TABLE artist_link DROP COLUMN source")
        release_database()

        copied = migrate_database(self.src_uri, self.dst_uri)
        self.assertEqual(copied["track"], 1)

    def test_rows_are_streamed_in_batches(self):
        self._seed()
        for n in range(25):
            Artist.create(name=f"Artist {n}")
        release_database()

        copied = migrate_database(self.src_uri, self.dst_uri, batch_size=10)
        self.assertEqual(copied["artist"], 26)
        self.assertEqual(Artist.select().count(), 26)


class VersionPerMigrationTestCase(unittest.TestCase):
    """``schema_version`` was written once, after the whole chain: a failure in
    migration N+1 replayed 1..N at the next boot, and the ones older than
    IDEMPOTENT_SINCE cannot be replayed (``duplicate column name``)."""

    def setUp(self):
        self.file = tempfile.mkstemp(suffix=".db")
        self.uri = "sqlite:///" + self.file[1]

    def tearDown(self):
        release_database()
        os.close(self.file[0])
        for suffix in ("", "-wal", "-shm"):
            try:
                os.remove(self.file[1] + suffix)
            except OSError:
                pass

    def _rewind(self, version):
        init_database(self.uri)
        Meta.update(value=version).where(Meta.key == "schema_version").execute()
        release_database()

    def test_a_failure_keeps_what_was_applied(self):
        # 20261123.sql, 20261124.py, 20261125.sql apply; 20261203.py fails.
        self._rewind("20261122")
        real_import = dbmod.importlib.import_module

        def failing(name, package=None):
            if name.endswith(".20261203"):
                raise RuntimeError("disk full")
            return real_import(name, package)

        with mock.patch.object(dbmod.importlib, "import_module", failing):
            with self.assertRaises(RuntimeError):
                init_database(self.uri)

        self.assertEqual(Meta["schema_version"].value, "20261125")
        release_database()

        # The next boot resumes at the one that failed, replaying nothing.
        ran = []
        real_sql = dbmod.execute_sql_resource_script

        def recording_sql(path):
            ran.append(os.path.basename(path))
            return real_sql(path)

        def recording_import(name, package=None):
            if ".schema.migration." in name:
                ran.append(name.rsplit(".", 1)[-1] + ".py")
            return real_import(name, package)

        with mock.patch.object(dbmod, "execute_sql_resource_script", recording_sql):
            with mock.patch.object(dbmod.importlib, "import_module", recording_import):
                init_database(self.uri)

        self.assertEqual(ran, [
            "20261203.py", "20261204.py", "20261207.sql", "20261220.sql", "20261224.sql",
            "20261225.sql", "20261226.sql",
        ])
        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)

    def test_a_full_chain_ends_on_the_current_version(self):
        self._rewind("20261122")
        init_database(self.uri)
        self.assertEqual(Meta["schema_version"].value, dbmod.SCHEMA_VERSION)


if __name__ == "__main__":
    unittest.main()
