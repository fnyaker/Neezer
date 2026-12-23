# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The upgrade path on the engines a server really runs.

``tests/test_schema.py`` proves the shapes on SQLite, and a hand-rebuilt SQLite
file cannot tell whether a PostgreSQL or MySQL migration parses, whether its
backfill keeps the rows, or whether the boot repair's information_schema check
sees the shape. This module runs the lot against a database named by
``NEEZER_TEST_DATABASE`` (PostgreSQL or MySQL), dropping every table between
cases. The database name must contain "test"; ``NS_REQUIRE_DATABASE=1`` turns a
missing URI into a failure instead of a skip.
"""

import importlib
import os
import re
import shutil
import tempfile
import unittest

from datetime import datetime, timedelta
from urllib.parse import urlparse

from peewee import DatabaseError, IntegrityError

from neezer import db as dbmod
from neezer.db import (
    Invite,
    LanDevice,
    LanDeviceKey,
    LanFriend,
    LanFriendPlaylist,
    GenreModel,
    Meta,
    Playlist,
    PlaylistFolder,
    PlaylistMember,
    PlaylistPlacement,
    PlaylistShare,
    PodcastChannel,
    PodcastChapter,
    PodcastChapterScan,
    PodcastEpisode,
    PodcastTranscript,
    PodcastTranscriptLease,
    PodcastTranscriptSegment,
    SCHEMA_VERSION,
    Track,
    TrackAnalysis,
    TrackShare,
    TranscribeWorker,
    User,
    db,
    init_database,
    open_read_only,
    release_database,
)
from neezer.managers.user import UserManager

from .api import test_list_cost

URI = os.environ.get("NEEZER_TEST_DATABASE", "").strip()
REQUIRE_DATABASE = os.environ.get("NS_REQUIRE_DATABASE") == "1"
LOT = (
    "20261114",
    "20261115",
    "20261116",
    "20261117",
    "20261118",
    "20261121",
    "20261122",
    "20261123",
    "20261124",
    "20261125",
    "20261203",
    "20261204",
    "20261207",
    "20261220",
    "20261224",

    "20261226",
)

EXPECTED_SHAPE = {
    "audit_log": ("id", "at", "actor", "action", "target", "detail", "result"),
    "genre_model": ("id", "labels", "weights"),
    "playlist_share": ("id", "playlist_id", "user_id", "revoked"),
    "track_analysis": ("track_id", "style", "bpm"),
    "artist_link": ("fans", "source"),
    "artist_match": ("kind", "name_key", "value", "fans", "checked"),
    "playlist": (
        "version",
        "members_version",
        "last_edited_by",
        "last_edited_at",
    ),
    "sound_preset": ("user_id", "id", "name", "at", "gone", "fav", "data"),
    "playlist_folder": ("id", "user_id", "name", "position", "created"),
    "playlist_placement": ("user_id", "playlist_id", "folder_id", "position"),
    "playlist_member": ("playlist_id", "user_id", "role", "added"),
    "track_share": (
        "id",
        "track_id",
        "user_id",
        "created",
        "expires",
        "revoked",
        "last_used",
    ),
    "invite": (
        "id",
        "token_hash",
        "created_by",
        "created",
        "expires",
        "used_by",
        "used_at",
        "revoked_at",
        "note",
    ),
    "user": (
        "name_key",
        "disabled",
        "last_login",
        "onboarding_step",
        "lan_serial",
    ),
    "lan_device": (
        "id",
        "user_id",
        "pubkey",
        "name",
        "platform",
        "created",
        "last_seen",
        "not_after",
        "revoked",
    ),
    "lan_device_key": ("pubkey", "device_id", "not_after"),
    "lan_friend": ("owner_id", "friend_id", "share_all", "created"),
    "lan_friend_playlist": ("owner_id", "friend_id", "playlist_id"),
    "podcast_chapter": (
        "id",
        "episode_id",
        "idx",
        "start_ms",
        "end_ms",
        "title",
        "source",
    ),
    "podcast_chapter_scan": (
        "episode_id",
        "scanned_at",
        "source",
        "n_chapters",
        "error",
    ),
    "podcast_transcript": (
        "episode_id",
        "status",
        "language",
        "engine",
        "model",
        "engine_version",
        "duration_ms",
        "done_ms",
        "n_segments",
        "error_code",
        "error_message",
        "cancel_requested",
        "source",
        "worker_name",
        "transcript_path",
        "user_id",
        "queued_at",
        "started_at",
        "finished_at",
        "updated",
    ),
    "podcast_transcript_segment": (
        "id",
        "transcript_id",
        "idx",
        "start_ms",
        "end_ms",
        "text",
        "search_text",
    ),
    "transcribe_worker": (
        "id",
        "name",
        "kind",
        "token",
        "scopes",
        "created",
        "last_seen",
        "enabled",
        "revoked",
    ),
    "podcast_transcript_lease": (
        "episode_id",
        "worker_id",
        "lease_token_hash",
        "acquired_at",
        "expires_at",
        "heartbeat_at",
        "chunk_start_ms",
        "attempts",
        "last_error",
    ),
}

_IDENTIFIER = re.compile(r"\A[a-z0-9_]+\Z")
_CONFIG = {}


def _describe(parsed):
    return (
        f"{parsed.scheme}://{parsed.hostname or 'localhost'}"
        f":{parsed.port or ''}/{parsed.path.lstrip('/')}"
    )


def _resolve():
    if not URI:
        if REQUIRE_DATABASE:
            raise AssertionError(
                "NS_REQUIRE_DATABASE=1 but NEEZER_TEST_DATABASE is not set"
            )
        raise unittest.SkipTest(
            "NEEZER_TEST_DATABASE is not set: the PostgreSQL/MySQL upgrade path "
            "runs in the database job of tests.yaml"
        )
    parsed = urlparse(URI)
    if parsed.scheme.startswith("postgres"):
        provider, driver = "postgres", "psycopg2"
    elif parsed.scheme.startswith("mysql"):
        provider, driver = "mysql", "pymysql"
    else:
        raise AssertionError(
            "NEEZER_TEST_DATABASE must point at PostgreSQL or MySQL, "
            f"not {parsed.scheme!r}"
        )
    database = parsed.path.lstrip("/")
    if "test" not in database.lower():
        raise AssertionError(
            f"refusing to wipe {database!r}: the database name must contain 'test'"
        )
    try:
        importlib.import_module(driver)
    except ImportError as exc:
        raise AssertionError(
            f"install the {provider} extra: pip install -e .[{provider}]"
        ) from exc
    try:
        probe, _, args = dbmod._database_from_uri(URI)
        probe.connect()
        probe.close()
    except Exception as exc:
        raise AssertionError(
            f"cannot reach {_describe(parsed)}: {type(exc).__name__}: {exc}"
        ) from exc
    _CONFIG.update(provider=provider, args=args)


def setUpModule():
    _resolve()


def _identifier(name):
    if not _IDENTIFIER.fullmatch(name):
        raise AssertionError(f"unexpected identifier from the catalog: {name!r}")
    return name


def _quote(name):
    return f'"{name}"' if _CONFIG["provider"] == "postgres" else f"`{name}`"


def _tables():
    where = (
        "current_schema()" if _CONFIG["provider"] == "postgres" else "DATABASE()"
    )
    rows = db.execute_sql(
        "SELECT table_name FROM information_schema.tables "
        f"WHERE table_schema = {where}"  # nosec B608 - fixed catalog query
    )
    return {row[0].lower() for row in rows}


def _columns(table):
    where = (
        "current_schema()" if _CONFIG["provider"] == "postgres" else "DATABASE()"
    )
    rows = db.execute_sql(
        "SELECT column_name FROM information_schema.columns "
        f"WHERE table_schema = {where} AND table_name = %s",  # nosec B608
        (table,),
    )
    return {row[0].lower() for row in rows}


def _wipe():
    database, provider, _ = dbmod._database_from_uri(URI)
    database.connect()
    try:
        if provider == "postgres":
            names = [
                row[0]
                for row in database.execute_sql(
                    "SELECT tablename FROM pg_tables"
                    " WHERE schemaname = current_schema()"
                )
            ]
            for name in names:
                database.execute_sql(
                    f'DROP TABLE IF EXISTS "{_identifier(name)}" CASCADE'  # nosec B608
                )
        else:
            names = [
                row[0]
                for row in database.execute_sql(
                    "SELECT table_name FROM information_schema.tables "
                    "WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'"
                )
            ]
            database.execute_sql("SET FOREIGN_KEY_CHECKS = 0")
            try:
                for name in names:
                    database.execute_sql(
                        f"DROP TABLE IF EXISTS `{_identifier(name)}`"  # nosec B608
                    )
            finally:
                database.execute_sql("SET FOREIGN_KEY_CHECKS = 1")
    finally:
        database.close()


def _fresh():
    release_database()
    _wipe()
    init_database(URI)


def _drop_table(name):
    db.execute_sql(
        f"DROP TABLE IF EXISTS {_quote(_identifier(name))}"
        + (" CASCADE" if _CONFIG["provider"] == "postgres" else "")
    )


def _drop_column(table, column):
    if _CONFIG["provider"] == "postgres":
        db.execute_sql(
            f"ALTER TABLE {_quote(table)} DROP COLUMN IF EXISTS {_quote(column)}"
        )
    elif column in _columns(table):
        db.execute_sql(f"ALTER TABLE {_quote(table)} DROP COLUMN {_quote(column)}")


def _rewind(version):
    Meta.update(value=version).where(Meta.key == "schema_version").execute()


def _replay(date):
    provider = _CONFIG["provider"]
    name = next(
        n for n in dbmod.list_migrations(provider) if os.path.splitext(n)[0] == date
    )
    if name.endswith(".sql"):
        with db.atomic():
            dbmod.execute_sql_resource_script(f"schema/migration/{provider}/{name}")
    else:
        module = importlib.import_module(f"neezer.schema.migration.{provider}.{date}")
        module.apply(dict(_CONFIG["args"]))


def _seed_users():
    return (
        UserManager.add("Alice", "Alic3", admin=True),
        UserManager.add("bob", "B0bbb"),
    )


def _seed_show(user):
    channel = PodcastChannel.create(
        user=user, url="https://example.test/feed.xml", title="Show"
    )
    episode = PodcastEpisode.create(
        channel=channel,
        title="Episode",
        duration=3600,
        path="/srv/neezer/Podcasts/Show/episode.mp3",
        status="completed",
    )
    return channel, episode


def _assert_shape(test):
    tables = _tables()
    for table, columns in EXPECTED_SHAPE.items():
        test.assertIn(table, tables, f"{table} is missing")
        test.assertLessEqual(
            set(columns), _columns(table), f"{table} is missing columns"
        )


def _strip_to_20261113():
    for table in (
        "playlist_placement",
        "playlist_folder",
        "playlist_member",
        "podcast_transcript_lease",
        "transcribe_worker",
        "podcast_transcript_segment",
        "podcast_transcript",
        "podcast_chapter_scan",
        "podcast_chapter",
        "invite",
    ):
        _drop_table(table)
    for column in ("version", "members_version", "last_edited_by", "last_edited_at"):
        _drop_column("playlist", column)
    for column in ("name_key", "disabled", "last_login", "onboarding_step"):
        _drop_column("user", column)


def _strip_to_20261118():
    for table in ("podcast_transcript_lease", "transcribe_worker"):
        _drop_table(table)
    for column in ("source", "worker_name", "transcript_path"):
        _drop_column("podcast_transcript", column)
    for column in ("auto_transcribe", "transcribe_language"):
        _drop_column("podcast_channel", column)


def _strip_to_20261123():
    """The LAN lot (20261124) is the only thing a 20261123 server lacks."""
    for table in (
        "lan_friend_playlist",
        "lan_friend",
        "lan_device_key",
        "lan_device",
    ):
        _drop_table(table)
    _drop_column("user", "lan_serial")


def _strip_to_20261124():
    """The track-share table (20261125) is the only thing a 20261124 server lacks."""
    _drop_table("track_share")


def _seed_lan_device(alice):
    """One enrolled device with a rotated-away key."""
    device = LanDevice.create(
        id="0123456789abcdef01234567",
        user=alice,
        pubkey="a" * 64,
        name="PC du salon",
        platform="desktop",
        created=datetime(2026, 1, 1),
        last_seen=datetime(2026, 1, 2),
        not_after=datetime(2026, 2, 1),
    )
    LanDeviceKey.create(
        pubkey="b" * 64, device=device, not_after=datetime(2026, 1, 20)
    )
    LanDeviceKey.create(
        pubkey="a" * 64, device=device, not_after=datetime(2026, 2, 1)
    )
    return device


def _seed_lan(alice, bob, playlist):
    """One enrolled device, and one friendship with a playlist scope — the rows
    20261124 creates, so a replay has something to leave alone."""
    device = _seed_lan_device(alice)
    LanFriend.create(
        owner=alice, friend=bob, share_all=False, created=datetime(2026, 1, 1)
    )
    LanFriendPlaylist.create(owner=alice, friend=bob, playlist=playlist)
    return device


class _ExternalDatabaseTestCase(unittest.TestCase):
    def setUp(self):
        self.addCleanup(release_database)
        _fresh()


class FreshSchemaTestCase(_ExternalDatabaseTestCase):
    """A brand-new PostgreSQL or MySQL database is created from the base schema
    alone, with no migration, so every model column must be there."""

    def setUp(self):
        self.addCleanup(release_database)
        release_database()
        _wipe()

    def test_a_fresh_install_has_every_model_column(self):
        with self.assertNoLogs("neezer.db", level="WARNING"):
            init_database(URI)
        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        for model in (
            Invite,
            Playlist,
            PlaylistFolder,
            PlaylistMember,
            PlaylistPlacement,
            PodcastChapter,
            PodcastChapterScan,
            PodcastTranscript,
            PodcastTranscriptSegment,
            TranscribeWorker,
            PodcastTranscriptLease,
            LanDevice,
            LanDeviceKey,
            LanFriend,
            LanFriendPlaylist,
        ):
            self.assertEqual(model.select().count(), 0)


class MigrationReplayTestCase(_ExternalDatabaseTestCase):
    """_repair_skipped_migrations replays every migration since 20260808 on a
    database that skipped one, so the 20261114..20261121 lot must run twice on
    populated tables without duplicating or losing a row."""

    def test_the_lot_replays_twice_without_losing_a_row(self):
        alice, bob = _seed_users()
        playlist = Playlist.create(user=alice, name="Mix")
        folder = PlaylistFolder.create(user=alice, name="Jazz", position=0)
        PlaylistMember.create(playlist=playlist, user=alice, role="owner")
        PlaylistMember.create(playlist=playlist, user=bob, role="editor")
        PlaylistPlacement.create(
            user=alice, playlist=playlist, folder=folder, position=0
        )
        channel, episode = _seed_show(alice)
        PodcastChapter.create(
            episode=episode, idx=0, start_ms=0, end_ms=1000, source="id3"
        )
        PodcastChapterScan.create(
            episode=episode,
            scanned_at=datetime(2026, 1, 1),
            source="id3",
            n_chapters=1,
        )
        transcript = PodcastTranscript.create(
            episode=episode, status="ready", n_segments=2
        )
        PodcastTranscriptSegment.create(
            transcript=transcript,
            idx=0,
            start_ms=0,
            end_ms=1000,
            text="Bonjour",
            search_text="bonjour",
        )
        PodcastTranscriptSegment.create(
            transcript=transcript,
            idx=1,
            start_ms=1000,
            end_ms=2000,
            text="Au revoir",
            search_text="au revoir",
        )
        lan_device = _seed_lan(alice, bob, playlist)

        for _ in range(2):
            for date in LOT:
                _replay(date)

        self.assertEqual(dbmod._missing_columns(), [])
        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(Playlist.select().count(), 1)
        self.assertEqual(
            sorted((m.user_id, m.role) for m in PlaylistMember.select()),
            sorted(((alice.id, "owner"), (bob.id, "editor"))),
        )
        self.assertEqual(
            PlaylistMember.select().where(PlaylistMember.role == "owner").count(), 1
        )
        self.assertEqual(PlaylistFolder.select().count(), 1)
        self.assertEqual(PlaylistPlacement.select().count(), 1)
        self.assertEqual(PodcastChapter.select().count(), 1)
        self.assertEqual(PodcastChapterScan.select().count(), 1)
        self.assertEqual(PodcastTranscript.select().count(), 1)
        self.assertEqual(
            [
                segment.text
                for segment in PodcastTranscriptSegment.select().order_by(
                    PodcastTranscriptSegment.idx
                )
            ],
            ["Bonjour", "Au revoir"],
        )
        self.assertEqual(PodcastTranscript.get().source, "server")
        show = PodcastChannel.get(PodcastChannel.id == channel.id)
        self.assertFalse(show.auto_transcribe)
        self.assertEqual(LanDevice.select().count(), 1)
        self.assertEqual(LanDeviceKey.select().count(), 2)
        self.assertEqual(
            LanDevice.get(LanDevice.id == lan_device.id).name, "PC du salon"
        )
        self.assertEqual(LanFriend.select().count(), 1)
        self.assertEqual(LanFriendPlaylist.select().count(), 1)


class UpgradeFrom20261113TestCase(_ExternalDatabaseTestCase):
    """A 20261113 server has playlists and shows but none of the folder,
    collaboration, account or derived-data shape. Upgrading must keep every row
    and add exactly the owner memberships the backfill intends."""

    def test_an_upgraded_server_keeps_its_rows_and_gains_the_shape(self):
        alice, bob = _seed_users()
        start = datetime(2026, 1, 1, 12, 0, 0)
        playlists = [
            Playlist.create(user=alice, name="Alice one", created=start),
            Playlist.create(
                user=bob,
                name="Bob one",
                created=start + timedelta(minutes=1),
                deezer_id="1234567",
            ),
            Playlist.create(
                user=alice, name="Alice two", created=start + timedelta(minutes=2)
            ),
        ]
        before = [
            (p.id, p.user_id, p.name, p.created, p.deezer_id)
            for p in Playlist.select().order_by(Playlist.created, Playlist.id)
        ]
        users_before = {
            u.name: (u.password, u.salt, u.admin, u.mail) for u in User.select()
        }
        channel, episode = _seed_show(alice)

        _strip_to_20261113()
        _rewind("20261113")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        self.assertEqual(
            [
                (p.id, p.user_id, p.name, p.created, p.deezer_id)
                for p in Playlist.select().order_by(Playlist.created, Playlist.id)
            ],
            before,
        )
        self.assertEqual(PlaylistFolder.select().count(), 0)
        self.assertEqual(PlaylistPlacement.select().count(), 0)
        members = list(PlaylistMember.select().order_by(PlaylistMember.added))
        self.assertEqual(len(members), len(playlists))
        for member in members:
            self.assertEqual(member.role, "owner")
            self.assertEqual(member.user_id, member.playlist.user_id)
            self.assertEqual(member.added, member.playlist.created)
        self.assertTrue(
            all(p.version == 1 and p.members_version == 1 for p in Playlist.select())
        )
        again = PodcastEpisode.get(PodcastEpisode.id == episode.id)
        self.assertEqual(
            (again.title, again.path, again.status, again.channel_id),
            (
                "Episode",
                "/srv/neezer/Podcasts/Show/episode.mp3",
                "completed",
                channel.id,
            ),
        )
        for model in (
            PodcastChapter,
            PodcastChapterScan,
            PodcastTranscript,
            PodcastTranscriptSegment,
            TranscribeWorker,
            PodcastTranscriptLease,
            Invite,
        ):
            self.assertEqual(model.select().count(), 0)
        users = {u.name: u for u in User.select()}
        self.assertEqual(set(users), set(users_before))
        for user in users.values():
            self.assertEqual(
                (user.password, user.salt, user.admin, user.mail),
                users_before[user.name],
            )
            self.assertEqual(user.onboarding_step, "done")
            self.assertFalse(user.disabled)
            self.assertIsNone(user.last_login)
        self.assertEqual(users["Alice"].name_key, "alice")
        self.assertEqual(users["bob"].name_key, "bob")
        self.assertIsNotNone(UserManager.try_auth("Alice", "Alic3"))
        self.assertIsNotNone(UserManager.try_auth("bob", "B0bbb"))


class UpgradeFrom20261118TestCase(_ExternalDatabaseTestCase):
    """A 20261118 server already has folders, members, chapters and transcripts;
    20261121 is additive only and must leave every one of them untouched."""

    def test_an_upgraded_server_keeps_its_derived_rows(self):
        alice, bob = _seed_users()
        playlist = Playlist.create(
            user=alice,
            name="Shared",
            version=7,
            members_version=3,
            last_edited_by="alice",
            last_edited_at=datetime(2026, 1, 2, 3, 4, 5),
        )
        PlaylistMember.create(playlist=playlist, user=alice, role="owner")
        PlaylistMember.create(playlist=playlist, user=bob, role="editor")
        folder = PlaylistFolder.create(user=alice, name="Jazz", position=2)
        PlaylistPlacement.create(
            user=alice, playlist=playlist, folder=folder, position=4
        )
        channel, episode = _seed_show(alice)
        chapter = PodcastChapter.create(
            episode=episode,
            idx=0,
            start_ms=0,
            end_ms=1000,
            title="Intro",
            source="id3",
        )
        PodcastChapterScan.create(
            episode=episode,
            scanned_at=datetime(2026, 1, 2),
            source="id3",
            n_chapters=1,
        )
        transcript = PodcastTranscript.create(
            episode=episode,
            status="ready",
            language="fr",
            engine="whisper.cpp",
            model="ggml-small.bin",
            duration_ms=3_600_000,
            done_ms=3_600_000,
            n_segments=2,
        )
        PodcastTranscriptSegment.create(
            transcript=transcript,
            idx=0,
            start_ms=0,
            end_ms=1000,
            text="Bonjour",
            search_text="bonjour",
        )
        PodcastTranscriptSegment.create(
            transcript=transcript,
            idx=1,
            start_ms=1000,
            end_ms=2000,
            text="Au revoir",
            search_text="au revoir",
        )

        _strip_to_20261118()
        _rewind("20261118")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        again = Playlist.get(Playlist.id == playlist.id)
        self.assertEqual((again.version, again.members_version), (7, 3))
        self.assertEqual(again.last_edited_by, "alice")
        self.assertEqual(again.last_edited_at, datetime(2026, 1, 2, 3, 4, 5))
        self.assertEqual(
            {m.user_id: m.role for m in PlaylistMember.select()},
            {alice.id: "owner", bob.id: "editor"},
        )
        placement = PlaylistPlacement.get()
        self.assertEqual((placement.folder_id, placement.position), (folder.id, 4))
        stored_chapter = PodcastChapter.get(PodcastChapter.id == chapter.id)
        self.assertEqual((stored_chapter.title, stored_chapter.end_ms), ("Intro", 1000))
        stored_scan = PodcastChapterScan.get(
            PodcastChapterScan.episode == episode.id
        )
        self.assertEqual((stored_scan.n_chapters, stored_scan.source), (1, "id3"))
        moved = PodcastTranscript.get(PodcastTranscript.episode == episode.id)
        self.assertEqual(
            (
                moved.status,
                moved.language,
                moved.engine,
                moved.model,
                moved.duration_ms,
                moved.done_ms,
                moved.n_segments,
            ),
            ("ready", "fr", "whisper.cpp", "ggml-small.bin", 3_600_000, 3_600_000, 2),
        )
        self.assertEqual(moved.source, "server")
        self.assertIsNone(moved.worker_name)
        self.assertIsNone(moved.transcript_path)
        self.assertEqual(
            [
                segment.text
                for segment in PodcastTranscriptSegment.select().order_by(
                    PodcastTranscriptSegment.idx
                )
            ],
            ["Bonjour", "Au revoir"],
        )
        show = PodcastChannel.get(PodcastChannel.id == channel.id)
        self.assertFalse(show.auto_transcribe)
        self.assertIsNone(show.transcribe_language)
        self.assertEqual(TranscribeWorker.select().count(), 0)
        self.assertEqual(PodcastTranscriptLease.select().count(), 0)


class UpgradeFrom20261123TestCase(_ExternalDatabaseTestCase):
    """A 20261123 server has everything but the LAN lot: no enrolled device, no
    key registry, no friendship and no roster counter. The migration is additive
    and idempotent, and it must keep every existing row and account intact."""

    def test_an_upgraded_server_gains_the_lan_shape_and_keeps_its_rows(self):
        alice, bob = _seed_users()
        playlist = Playlist.create(user=alice, name="Mix")
        PlaylistMember.create(playlist=playlist, user=alice, role="owner")
        channel, episode = _seed_show(alice)
        users_before = {
            u.name: (u.password, u.salt, u.admin, u.mail, u.name_key)
            for u in User.select()
        }

        _strip_to_20261123()
        _rewind("20261123")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        self.assertEqual(Playlist.select().count(), 1)
        self.assertEqual(PlaylistMember.select().count(), 1)
        self.assertEqual(PodcastEpisode.select().count(), 1)
        self.assertEqual(
            {
                u.name: (u.password, u.salt, u.admin, u.mail, u.name_key)
                for u in User.select()
            },
            users_before,
        )
        # The roster counter starts at 0 for every account an upgrade carried.
        self.assertEqual([u.lan_serial for u in User.select()], [0, 0])
        for model in (LanDevice, LanDeviceKey, LanFriend, LanFriendPlaylist):
            self.assertEqual(model.select().count(), 0)
        # Replaying the lot on a database that already has it changes nothing.
        for _ in range(2):
            _replay("20261124")
        self.assertEqual(dbmod._missing_columns(), [])
        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(Playlist.select().count(), 1)
        self.assertEqual(User.select().count(), 2)


class LanKeyOnTheRealEngineTestCase(_ExternalDatabaseTestCase):
    """The LAN key lives in `Meta` and is written by an update-then-insert
    fallback (`neezer.lan._meta_set`), because PostgreSQL has no `REPLACE` and
    an `IntegrityError` inside the outer transaction poisons it there. That
    path, and the sealed seed, are exactly what a SQLite test cannot prove."""

    def test_the_sealed_seed_and_its_upsert_work_on_this_engine(self):
        from neezer import lan

        alice, bob = _seed_users()
        lan._reset_for_tests()
        try:
            first = lan.lan_key()
            stored = Meta.get(Meta.key == lan.META_SEED).value
            self.assertTrue(stored.startswith("gcm:"))
            self.assertNotIn(first.seed.hex(), stored)
            self.assertEqual(len(Meta.select().where(Meta.key == lan.META_SEED)), 1)

            # Writing the SAME row again goes through the update branch: no
            # duplicate key, no second row.
            lan.set_credential_days(7)
            lan.set_credential_days(14)
            self.assertEqual(lan.credential_days(), 14)
            self.assertEqual(
                Meta.select().where(Meta.key == lan.META_CRED_DAYS).count(), 1
            )
            lan.set_enabled(False)
            lan.set_enabled(True)
            self.assertTrue(lan.enabled())

            # A fresh process view reads the same key back (the seed survived).
            lan._reset_for_tests()
            self.assertEqual(lan.lan_key().kid, first.kid)

            # A rotation keeps the previous key, sealed, with its end date.
            rotated = lan.rotate()
            self.assertNotEqual(rotated.kid, first.kid)
            self.assertEqual(
                [key["kid"] for key in lan.status_keys()],
                [rotated.kid.hex(), first.kid.hex()],
            )
            self.assertEqual(lan.previous_key().kid, first.kid)

            # And the revocation serial is written by the same upsert.
            from neezer.lan import _bump_revocation_serial

            self.assertEqual(_bump_revocation_serial(), 1)
            self.assertEqual(_bump_revocation_serial(), 2)
            self.assertEqual(lan.revocation_serial(), 2)
        finally:
            lan._reset_for_tests()


class UniqueKeysTestCase(_ExternalDatabaseTestCase):
    """The folded name and the invitation's token hash are the two unique keys
    the account lot relies on, and each must be enforced by the engine itself."""

    def test_name_key_and_token_hash_are_unique(self):
        UserManager.add("Alice", "Alic3")
        with self.assertRaises(IntegrityError):
            User.create(name="Other", name_key="alice", password="x", salt="xxxxxx")
        Invite.create(
            id="invite-one", token_hash="a" * 64, expires=datetime(2026, 1, 1)
        )
        with self.assertRaises(IntegrityError):
            Invite.create(
                id="invite-two", token_hash="a" * 64, expires=datetime(2026, 1, 2)
            )
        self.assertEqual(User.select().count(), 1)
        self.assertEqual(Invite.select().count(), 1)


class CascadeTestCase(_ExternalDatabaseTestCase):
    """The rows the lot derives from a playlist, an episode and a transcript
    are deleted by the engine's own foreign keys, not by Python."""

    def test_derived_rows_follow_their_parents(self):
        alice, bob = _seed_users()
        playlist = Playlist.create(user=alice, name="Mix")
        folder = PlaylistFolder.create(user=alice, name="Jazz", position=0)
        PlaylistMember.create(playlist=playlist, user=alice, role="owner")
        PlaylistMember.create(playlist=playlist, user=bob, role="viewer")
        PlaylistPlacement.create(
            user=alice, playlist=playlist, folder=folder, position=0
        )

        PlaylistShare.create(id="pshare-one", playlist=playlist, user=alice)
        playlist.delete_instance()
        self.assertEqual(PlaylistMember.select().count(), 0)
        self.assertEqual(PlaylistPlacement.select().count(), 0)
        # 20261122 is a real repair on MySQL: the link goes with its playlist.
        self.assertEqual(PlaylistShare.select().count(), 0)
        self.assertEqual(PlaylistFolder.select().count(), 1)
        self.assertEqual(User.select().count(), 2)

        kept = Playlist.create(user=alice, name="Kept")
        PlaylistShare.create(id="pshare-two", playlist=kept, user=bob)
        bob.delete_instance()
        self.assertEqual(PlaylistShare.select().count(), 0)
        PlaylistPlacement.create(user=alice, playlist=kept, folder=folder, position=0)
        folder.delete_instance()
        self.assertEqual(PlaylistPlacement.select().count(), 0)
        self.assertEqual(Playlist.select().count(), 1)

        channel, episode = _seed_show(alice)
        PodcastChapter.create(
            episode=episode, idx=0, start_ms=0, end_ms=1000, source="id3"
        )
        PodcastChapterScan.create(
            episode=episode,
            scanned_at=datetime(2026, 1, 2),
            source="id3",
            n_chapters=1,
        )
        transcript = PodcastTranscript.create(episode=episode, status="ready")
        PodcastTranscriptSegment.create(
            transcript=transcript,
            idx=0,
            start_ms=0,
            end_ms=1000,
            text="Ligne",
            search_text="ligne",
        )
        transcript.delete_instance()
        self.assertEqual(PodcastTranscriptSegment.select().count(), 0)
        self.assertEqual(PodcastChapter.select().count(), 1)

        transcript = PodcastTranscript.create(episode=episode, status="ready")
        PodcastTranscriptSegment.create(
            transcript=transcript,
            idx=0,
            start_ms=0,
            end_ms=1000,
            text="Encore",
            search_text="encore",
        )
        worker = TranscribeWorker.create(
            name="Bureau", kind="client", token="encrypted", scopes="transcribe"
        )
        PodcastTranscriptLease.create(
            episode=transcript,
            worker=worker,
            lease_token_hash="b" * 64,
            expires_at=datetime(2026, 1, 2),
        )
        worker.delete_instance()
        self.assertEqual(PodcastTranscriptLease.select().count(), 0)

        episode.delete_instance()
        for model in (
            PodcastChapter,
            PodcastChapterScan,
            PodcastTranscript,
            PodcastTranscriptSegment,
        ):
            self.assertEqual(model.select().count(), 0)
        self.assertEqual(PodcastChannel.select().count(), 1)

    def test_track_shares_follow_their_track_and_account(self):
        """track_share is held by the engine's own foreign keys: a deleted track
        or account takes its public links with it (the 20261125 shape)."""
        import tempfile

        from neezer.deezer import library

        alice, bob = _seed_users()
        archive = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, archive, ignore_errors=True)
        root = library.get_root_folder(archive)
        raw = {
            "SNG_ID": "770001",
            "SNG_TITLE": "Partagée",
            "ART_NAME": "A",
            "ART_ID": "770002",
            "ALB_TITLE": "B",
            "ALB_ID": "770003",
            "DURATION": "10",
            "TRACK_NUMBER": "1",
            "DISK_NUMBER": "1",
        }
        track = library.upsert_track(raw, root)
        TrackShare.create(id="share-one", track=track, user=alice)
        self.assertEqual(TrackShare.select().count(), 1)
        track.delete_instance()
        self.assertEqual(TrackShare.select().count(), 0)

        raw["SNG_ID"] = "770004"
        raw["SNG_TITLE"] = "Encore"
        track = library.upsert_track(raw, root)
        TrackShare.create(id="share-two", track=track, user=bob)
        bob.delete_instance()
        self.assertEqual(TrackShare.select().count(), 0)
        self.assertEqual(Track.select().count(), 1)

    def test_lan_rows_follow_their_account_device_and_playlist(self):
        """The four LAN tables are held by the engine's own foreign keys: a
        deleted playlist drops the grant, a deleted device drops its keys, and a
        deleted account drops its friendships."""
        alice, bob = _seed_users()
        shared = Playlist.create(user=alice, name="Shared")
        other = Playlist.create(user=alice, name="Kept")
        LanFriend.create(owner=alice, friend=bob, share_all=False)
        LanFriendPlaylist.create(owner=alice, friend=bob, playlist=shared)
        device = _seed_lan_device(alice)
        self.assertEqual(LanDeviceKey.select().count(), 2)

        shared.delete_instance()
        self.assertEqual(LanFriendPlaylist.select().count(), 0)
        self.assertEqual(LanFriend.select().count(), 1)

        device.delete_instance()
        self.assertEqual(LanDeviceKey.select().count(), 0)

        LanFriendPlaylist.create(owner=alice, friend=bob, playlist=other)
        bob.delete_instance()
        self.assertEqual(LanFriend.select().count(), 0)
        self.assertEqual(LanFriendPlaylist.select().count(), 0)
        self.assertEqual(Playlist.select().count(), 1)


class UpgradeFrom20261124TestCase(_ExternalDatabaseTestCase):
    """A 20261124 server has everything but the track-share table. The migration
    is additive and idempotent, and it must keep every existing row intact."""

    def test_an_upgraded_server_gains_track_share_and_keeps_its_rows(self):
        alice, bob = _seed_users()
        playlist = Playlist.create(user=alice, name="Mix")
        PlaylistMember.create(playlist=playlist, user=alice, role="owner")
        channel, episode = _seed_show(alice)
        users_before = {
            u.name: (u.password, u.salt, u.admin, u.mail, u.name_key)
            for u in User.select()
        }

        _strip_to_20261124()
        _rewind("20261124")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        self.assertEqual(Playlist.select().count(), 1)
        self.assertEqual(PlaylistMember.select().count(), 1)
        self.assertEqual(PodcastEpisode.select().count(), 1)
        self.assertEqual(
            {
                u.name: (u.password, u.salt, u.admin, u.mail, u.name_key)
                for u in User.select()
            },
            users_before,
        )
        self.assertEqual(TrackShare.select().count(), 0)
        # Replaying the migration on a database that already has it changes
        # nothing.
        for _ in range(2):
            _replay("20261125")
        self.assertEqual(dbmod._missing_columns(), [])
        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(Playlist.select().count(), 1)
        self.assertEqual(User.select().count(), 2)


class UpgradeFrom20261125TestCase(_ExternalDatabaseTestCase):
    """A 20261125 server has every close artist without its fan count. The
    column arrives empty (the next weekly read fills it) and every link stays."""

    def test_an_upgraded_server_gains_the_fan_count_and_keeps_its_links(self):
        from neezer.db import ArtistLink

        for pos in range(3):
            ArtistLink.create(provider="deezer", artist_ref="1", other_ref=str(10 + pos),
                              other_name=f"N{pos}", score=1.0 - 0.1 * pos, pos=pos,
                              fans=1000 * (pos + 1))
        _drop_column("artist_link", "fans")
        _rewind("20261125")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        rows = sorted((r.other_ref, r.other_name, r.pos, r.fans) for r in ArtistLink.select())
        self.assertEqual(rows, [("10", "N0", 0, None), ("11", "N1", 1, None), ("12", "N2", 2, None)])
        ArtistLink.update(fans=42).where(ArtistLink.other_ref == "10").execute()
        for _ in range(2):
            _replay("20261203")
        self.assertEqual(ArtistLink.get(ArtistLink.other_ref == "10").fans, 42)
        self.assertEqual(ArtistLink.select().count(), 3)


class UpgradeFrom20261203TestCase(_ExternalDatabaseTestCase):
    """A 20261203 server has Deezer's own close artists only: the open
    services' column and lookup table arrive empty, every link stays Deezer's."""

    def test_an_upgraded_server_gains_the_open_sources_and_keeps_its_links(self):
        from neezer.db import ArtistLink, ArtistMatch

        ArtistLink.create(provider="deezer", artist_ref="1", other_ref="2", other_name="B",
                          score=1.0, pos=0, fans=12)
        _drop_table("artist_match")
        _drop_column("artist_link", "source")
        _rewind("20261203")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(dbmod._missing_columns(), [])
        _assert_shape(self)
        row = ArtistLink.get(ArtistLink.other_ref == "2")
        self.assertEqual((row.fans, row.source), (12, None))
        self.assertEqual(ArtistMatch.select().count(), 0)
        ArtistMatch.create(kind="deezer", name_key="b", value="2", fans=12)
        ArtistLink.update(source="listenbrainz").execute()
        for _ in range(2):
            _replay("20261204")
        self.assertEqual(ArtistMatch.select().count(), 1)
        self.assertEqual(ArtistLink.get(ArtistLink.other_ref == "2").source, "listenbrainz")


class UpgradeFrom20261206TestCase(_ExternalDatabaseTestCase):
    """A 20261206 server keeps genre names in a VARCHAR(24): the analysis of a
    48-character name was refused. 20261207 widens it without rewriting a row,
    and the genre model must hold what a trained head weighs (> 64 KB)."""

    def _style_width(self):
        where = (
            "current_schema()" if _CONFIG["provider"] == "postgres" else "DATABASE()"
        )
        return db.execute_sql(
            "SELECT character_maximum_length FROM information_schema.columns "
            f"WHERE table_schema = {where} AND table_name = 'track_analysis' "  # nosec B608
            "AND column_name = 'style'"
        ).fetchone()[0]

    def test_an_upgraded_server_stores_a_long_genre_and_keeps_its_rows(self):
        import tempfile

        from neezer.deezer import library

        archive = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, archive, ignore_errors=True)
        root = library.get_root_folder(archive)
        track = library.upsert_track(
            {
                "SNG_ID": "880001",
                "SNG_TITLE": "Titre",
                "ART_NAME": "A",
                "ART_ID": "880002",
                "ALB_TITLE": "B",
                "ALB_ID": "880003",
                "DURATION": "10",
                "TRACK_NUMBER": "1",
                "DISK_NUMBER": "1",
            },
            root,
        )
        TrackAnalysis.create(track=track, style="rock", bpm=120.0)
        if _CONFIG["provider"] == "postgres":
            db.execute_sql(
                "ALTER TABLE track_analysis ALTER COLUMN style TYPE VARCHAR(24)"
            )
        else:
            db.execute_sql("ALTER TABLE track_analysis MODIFY style VARCHAR(24)")
        self.assertEqual(self._style_width(), 24)
        _rewind("20261206")
        release_database()
        init_database(URI)

        self.assertEqual(Meta["schema_version"].value, SCHEMA_VERSION)
        self.assertEqual(self._style_width(), 64)
        _assert_shape(self)
        row = TrackAnalysis.get(TrackAnalysis.track == track.id)
        self.assertEqual((row.style, row.bpm), ("rock", 120.0))
        long_name = "Musique électronique expérimentale et improvisée"
        self.assertEqual(len(long_name), 48)
        row.style = long_name
        row.save()
        self.assertEqual(
            TrackAnalysis.get(TrackAnalysis.track == track.id).style, long_name
        )
        big = "A" * 130_000
        model = GenreModel.create(labels="rock,jazz", weights=big)
        self.assertEqual(len(GenreModel.get(GenreModel.id == model.id).weights), 130_000)
        for _ in range(2):
            _replay("20261207")
        self.assertEqual(self._style_width(), 64)
        self.assertEqual(TrackAnalysis.select().count(), 1)


class SubsonicListsTestCase(test_list_cost.ListCostTestCase):
    """What the Subsonic lists answer and cost, on this engine: ``getStarred``
    never answered on PostgreSQL once a folder was starred, and averages went
    out as text there."""

    def database_uri(self, path):
        release_database()
        _wipe()
        return URI


class RepairPathTestCase(_ExternalDatabaseTestCase):
    """A database marked current but missing a table or a column is repaired at
    boot: this is the shape check that reads information_schema, and the replays
    must not duplicate an owner membership nor remove an editor."""

    def test_a_missing_shape_is_repaired_without_touching_rows(self):
        alice, bob = _seed_users()
        playlist = Playlist.create(user=alice, name="Mix")
        folder = PlaylistFolder.create(user=alice, name="Jazz", position=0)
        PlaylistMember.create(playlist=playlist, user=alice, role="owner")
        PlaylistMember.create(playlist=playlist, user=bob, role="editor")
        PlaylistPlacement.create(
            user=alice, playlist=playlist, folder=folder, position=1
        )
        _drop_table("invite")
        _drop_table("podcast_transcript_lease")
        _drop_table("lan_device_key")
        _drop_table("lan_friend_playlist")
        _drop_column("podcast_transcript", "worker_name")
        _drop_column("user", "name_key")
        _drop_column("user", "lan_serial")
        _drop_column("artist_link", "fans")
        _drop_column("artist_link", "source")
        _drop_table("artist_match")

        release_database()
        init_database(URI)

        self.assertEqual(dbmod._missing_columns(), [])
        self.assertIn("fans", _columns("artist_link"))
        self.assertIn("source", _columns("artist_link"))
        self.assertIn("artist_match", _tables())
        self.assertEqual(Invite.select().count(), 0)
        self.assertEqual(PodcastTranscriptLease.select().count(), 0)
        self.assertEqual(LanDeviceKey.select().count(), 0)
        self.assertEqual(LanFriendPlaylist.select().count(), 0)
        self.assertIn("worker_name", _columns("podcast_transcript"))
        self.assertIn("lan_serial", _columns("user"))
        self.assertEqual(
            {m.user_id: m.role for m in PlaylistMember.select()},
            {alice.id: "owner", bob.id: "editor"},
        )
        self.assertEqual(PlaylistMember.select().count(), 2)
        self.assertEqual(PlaylistPlacement.select().count(), 1)
        self.assertEqual(User.get(User.name == "Alice").name_key, "alice")
        self.assertIsNotNone(UserManager.try_auth("Alice", "Alic3"))


class SumsTestCase(_ExternalDatabaseTestCase):
    """MySQL and MariaDB add integers up in Decimal, which refuses a float: the
    search never knew what its person listens to, the genre explorer stopped."""

    def test_what_is_added_up_is_a_number_python_can_use(self):
        from neezer import search_affinity
        from neezer.db import Album, Artist, Folder, ListenEvent, now
        from neezer.deezer import explorer

        alice, _bob = _seed_users()
        artist = Artist.create(name="A", deezer_id="5")
        album = Album.create(name="B", artist=artist, deezer_id="6")
        folder = Folder.create(root=True, name="m", path="/m")
        track = Track.create(
            disc=1, number=1, title="T", duration=60, album=album, artist=artist, bitrate=320,
            path="/m/t.flac", last_modification=1, root_folder=folder, folder=folder,
            deezer_id="7", play_count=3,
        )
        TrackAnalysis.create(track=track, style="techno", style_confidence=0.9)
        for _ in range(3):
            ListenEvent.create(user=alice, track=track, at=now(), listened=60, outcome=1)
        self.assertGreater(search_affinity.build(alice).track["7"], 0)
        taste, _have = explorer._library_profile()
        self.assertEqual(list(taste.values()), [7.0])


class ReadOnlyTestCase(_ExternalDatabaseTestCase):
    def test_the_engine_refuses_every_write(self):
        init_database(URI)
        UserManager.add("alice", "Alic3")
        release_database()
        open_read_only(URI)
        self.addCleanup(release_database)
        for again in range(2):  # and on a connection opened later
            self.assertEqual(User.select().count(), 1)
            with self.assertRaises(DatabaseError):
                User.update(mail="x").execute()
            db.close()
            db.connect()


class HostileIdTestCase(_ExternalDatabaseTestCase):
    """SQLite takes any text for an id; PostgreSQL refuses what its uuid type
    cannot read, and a NUL anywhere: each was a 500 anybody signed in could ask for."""

    def test_an_id_no_column_can_hold_is_not_found(self):
        from neezer.config import DefaultConfig
        from neezer.web import create_application

        folder = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, folder, ignore_errors=True)
        release_database()

        class Config(DefaultConfig):
            TESTING = True

            def __init__(self):
                super().__init__()
                self.BASE = dict(self.BASE, database_uri=URI)
                self.WEBAPP = dict(self.WEBAPP, cache_dir=folder)

        app = create_application(Config())
        UserManager.add("alice", "Alic3")
        client = app.test_client()
        client.post("/api/login", json={"username": "alice", "password": "Alic3"})
        for bad in ("-1", "a%00b", "%F0%9F%98%80", "9" * 400):
            for method, path in (
                ("GET", "/api/cover/"), ("PATCH", "/api/cast/links/"), ("DELETE", "/api/cast/links/"),
            ):
                r = client.open(path + bad, method=method, json={"name": "x"})
                self.assertEqual(r.status_code, 404, (method, path, bad))

    def test_no_route_breaks_on_what_a_client_can_send(self):
        """The walk of ``test_hostile_input`` where a NUL, a text too long and an
        id that is no uuid are errors: eight 500s that SQLite never showed."""
        from . import hostile
        from .test_hostile_input import walk

        if _CONFIG["provider"] != "postgres":
            self.skipTest("the rows are put back with PostgreSQL's own statements")
        release_database()
        bench = hostile.Bench(URI)
        self.addCleanup(bench.close)
        walk(self, bench, bench.routes())


if __name__ == "__main__":
    unittest.main()
