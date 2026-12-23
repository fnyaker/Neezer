# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2025 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

import importlib
import importlib.resources
import logging
import os.path
import time

from datetime import datetime
from hashlib import sha1
from peewee import (
    AutoField,
    BigIntegerField,
    BlobField,
    BooleanField,
    CharField,
    DateTimeField,
    DeferredForeignKey,
    FixedCharField,
    FloatField,
    ForeignKeyField,
    IntegerField,
    TextField,
    UUIDField,
)
from peewee import CompositeKey, DatabaseProxy, Model, MySQLDatabase
from peewee import PostgresqlDatabase, SqliteDatabase, chunked, fn
from playhouse.db_url import parseresult_to_dict, schemes
from types import SimpleNamespace
from urllib.parse import urlparse
from uuid import UUID, uuid4

from .media_types import transcode_mimetype

logger = logging.getLogger(__name__)

SCHEMA_VERSION = "20261226"


def now():
    return datetime.now().replace(microsecond=0)


def random():
    if isinstance(db.obj, MySQLDatabase):
        return fn.rand()
    return fn.random()


def PrimaryKeyField(**kwargs):
    return UUIDField(primary_key=True, default=uuid4, **kwargs)


db = DatabaseProxy()


def write_atomic():
    """A transaction that reads and THEN writes, taking SQLite's write lock up front.

    Under SQLite's deferred ``BEGIN``, one that has read cannot take the write
    lock once somebody else wrote: « database is locked » comes back at once,
    the busy handler does not help a lock upgrade. ``BEGIN IMMEDIATE`` waits its
    turn like any write (``busy_timeout``). The other engines take their row
    locks normally, and inside a transaction this is a plain savepoint.
    """
    if isinstance(db.obj, SqliteDatabase):
        return db.atomic("IMMEDIATE")
    return db.atomic()


class _Model(Model):
    class Meta:
        database = db
        legacy_table_names = False


#: Ids of one ``IN (...)``: SQLite caps host parameters (999 by default).
_IN_CHUNK = 400


def _chunks(ids):
    """``ids`` without repeats, in slices an ``IN`` clause can hold."""
    ids = list(dict.fromkeys(i for i in ids if i is not None))
    return [ids[i : i + _IN_CHUNK] for i in range(0, len(ids), _IN_CHUNK)]


def _as_uuid(value):
    """An id as the driver gives it: a ``UUID`` on PostgreSQL, text elsewhere."""
    return value if isinstance(value, UUID) else UUID(value)


def _as_datetime(value):
    """A date as the driver gives it: SQLite keeps the text."""
    return datetime.fromisoformat(value) if isinstance(value, str) else value


def rows_by_id(model, ids):
    """``{id: row}`` of ``model`` for ``ids``, a statement per 400 of them."""
    pk = model._meta.primary_key
    return {
        row._pk: row
        for chunk in _chunks(ids)
        for row in model.select().where(pk.in_(chunk))
    }


def prime_relations(rows, model, *names):
    """Attach the ``model`` rows that the foreign keys ``names`` of ``rows``
    point at, instead of one lookup per row and key when they are read.

    Through ``__rel__``, not an assignment, which would mark the key modified
    and have a later ``save(only=dirty_fields)`` write it back. A relation that
    is already loaded is kept, and a missing row still fails where it is read.
    """
    wanted = [
        (row, name, getattr(row, f"{name}_id"))
        for row in rows
        for name in names
        if name not in row.__rel__
    ]
    found = rows_by_id(model, (pk for _row, _name, pk in wanted))
    for row, name, pk in wanted:
        if pk in found:
            row.__rel__[name] = found[pk]


class Meta(_Model):
    key = CharField(32, primary_key=True)
    value = CharField(256)


def _path_digest(path: str) -> bytes:
    """The 20 bytes a folder's or a track's path is indexed by.

    Not a signature, and not secret: the value only has to be short, unique
    enough for the ``path_hash`` unique index, and STABLE — every row already in
    an existing database carries one, so switching to SHA-256 would fail to find
    those rows and duplicate the whole library. ``usedforsecurity=False`` says
    in the hash's own terms that nothing is authenticated with it.
    """
    return sha1(  # nosemgrep: python.lang.security.insecure-hash-algorithms.insecure-hash-algorithm-sha1 -- a path's index key, not a signature; see above
        path.encode("utf-8"), usedforsecurity=False
    ).digest()


class PathMixin:
    @classmethod
    def get(cls, *args, **kwargs):
        if kwargs:
            path = kwargs.pop("path", None)
            if path:
                kwargs["_path_hash"] = _path_digest(path)
        return _Model.get.__func__(cls, *args, **kwargs)

    def __init__(self, *args, **kwargs):
        if "path" in kwargs:
            path = kwargs["path"]
            kwargs["_path_hash"] = _path_digest(path)
        _Model.__init__(self, *args, **kwargs)

    def __setattr__(self, attr, value):
        _Model.__setattr__(self, attr, value)
        if attr == "path":
            _Model.__setattr__(self, "_path_hash", _path_digest(value))


class Folder(PathMixin, _Model):
    id = AutoField()
    root = BooleanField()
    name = CharField()
    path = CharField(4096)  # unique
    _path_hash = BlobField(column_name="path_hash", unique=True)
    created = DateTimeField(default=now)
    cover_art = CharField(null=True)
    last_scan = IntegerField(default=0)

    parent = ForeignKeyField("self", null=True, backref="children")

    @classmethod
    def prime_subsonic(cls, folders, user, children=True):
        """Load what :meth:`as_subsonic_child` (and :meth:`as_subsonic_artist`,
        the only one served with ``children=False``) reads per folder for a
        whole list: 5 statements per 400 folders instead of 5 per folder.
        Returns the folders as a list. Not priming is always safe."""
        folders = list(folders)
        starred, ratings, averages, art = {}, {}, {}, {}
        for ids in _chunks(f.id for f in folders):
            starred.update(
                StarredFolder.select(StarredFolder.starred, StarredFolder.date)
                .where((StarredFolder.user == user) & StarredFolder.starred.in_(ids))
                .tuples()
            )
            if not children:
                continue
            ratings.update(
                RatingFolder.select(RatingFolder.rated, RatingFolder.rating)
                .where((RatingFolder.user == user) & RatingFolder.rated.in_(ids))
                .tuples()
            )
            averages.update(
                RatingFolder.select(
                    RatingFolder.rated, fn.avg(RatingFolder.rating, coerce=False)
                )
                .where(RatingFolder.rated.in_(ids))
                .group_by(RatingFolder.rated)
                .tuples()
            )
        if children:
            prime_relations((f for f in folders if not f.root), cls, "parent")
            for ids in _chunks(f.id for f in folders if not f.cover_art):
                for folder_id, track_id in (
                    Track.select(Track.folder, Track.id)
                    .where(Track.folder.in_(ids) & Track.has_art)
                    .tuples()
                ):
                    art.setdefault(folder_id, track_id)
        cache = {
            "starred": starred, "rating": ratings, "average": averages, "art": art,
        }
        for f in folders:
            f._subsonic_cache = cache
        return folders

    def as_subsonic_child(self, user):
        primed = getattr(self, "_subsonic_cache", None)
        if primed is None:
            self.prime_subsonic([self], user)
            primed = self._subsonic_cache
            del self._subsonic_cache  # one answer's worth: never a stale star
        info = {
            "id": str(self.id),
            "isDir": True,
            "title": self.name,
            "album": self.name,
            "created": self.created.isoformat(),
        }
        if not self.root:
            info["parent"] = str(self.parent.id)
            info["artist"] = self.parent.name
        if self.cover_art:
            info["coverArt"] = str(self.id)
        elif self.id in primed["art"]:
            info["coverArt"] = str(primed["art"][self.id])

        starred = primed["starred"].get(self.id)
        if starred is not None:
            info["starred"] = starred.isoformat()

        rating = primed["rating"].get(self.id)
        if rating is not None:
            info["userRating"] = rating

        avgRating = primed["average"].get(self.id)
        if avgRating:
            info["averageRating"] = float(avgRating)

        return info

    def as_subsonic_artist(self, user):  # "Artist" type in XSD
        info = {"id": str(self.id), "name": self.name}

        primed = getattr(self, "_subsonic_cache", None)
        if primed is None:
            row = StarredFolder.get_or_none(user=user.id, starred=self.id)
            starred = row and row.date
        else:
            starred = primed["starred"].get(self.id)
        if starred is not None:
            info["starred"] = starred.isoformat()

        return info

    def as_subsonic_directory(self, user, client):  # "Directory" type in XSD
        info = {
            "id": str(self.id),
            "name": self.name,
            "child": [
                f.as_subsonic_child(user)
                for f in Folder.prime_subsonic(
                    self.children.order_by(fn.lower(Folder.name)), user
                )
            ]
            + [
                t.as_subsonic_child(user, client)
                for t in sorted(
                    Track.prime_list(Track.visible(self.tracks, user), user),
                    key=lambda t: t.sort_key(),
                )
            ],
        }
        if not self.root:
            info["parent"] = str(self.parent.id)

        return info

    @classmethod
    def prune(cls):
        alias = cls.alias()
        query = cls.select(cls.id).where(
            ~cls.root,
            Track.select(fn.count("*")).where(Track.folder == cls.id) == 0,
            alias.select(fn.count("*")).where(alias.parent == cls.id) == 0,
        )
        total = 0
        while True:
            clone = query.clone()  # peewee caches the results, clone to force a refetch
            for f in clone:
                f.delete_instance(recursive=True)
                total += 1
            if not len(clone):
                return total

    def delete_hierarchy(self):
        if self.root:
            cond = Track.root_folder == self
        else:
            cond = Track.path.startswith(self.__hierarchy_prefix())

        return self.__delete_hierarchy(cond)

    def __hierarchy_prefix(self):
        """This folder's path WITH its separator: what is below it starts with
        that. The bare path also matched its siblings ("Discovery" took the
        rows, stars and ratings of "Discovery (Live)" with it; root "/music"
        took the folders of root "/music2")."""
        return self.path.rstrip("/" + os.sep) + os.sep

    def __delete_hierarchy(self, cond):
        # One transaction: a statement refused half-way (a foreign key) used to
        # leave the stars and ratings already deleted and the titles in place.
        with db.atomic():
            return self.__delete_hierarchy_rows(cond)

    def __delete_hierarchy_rows(self, cond):
        users = User.select(User.id).join(Track).where(cond)
        User.update(last_play=None).where(User.id.in_(users)).execute()

        tracks = Track.select(Track.id).where(cond)
        RatingTrack.delete().where(RatingTrack.rated.in_(tracks)).execute()
        StarredTrack.delete().where(StarredTrack.starred.in_(tracks)).execute()
        # This is a bulk delete, so nothing cascades for us the way it does on
        # delete_instance(recursive=True) — the credit rows have to go by hand
        # like the two above, or they'd outlive their track and keep every
        # featured artist pinned against Artist.prune() forever.
        TrackArtist.delete().where(TrackArtist.track.in_(tracks)).execute()
        # Same for these: the schemas declare no ON DELETE CASCADE for the first
        # three (the DELETE below was refused as soon as a title had been
        # analysed, tagged or put in a playlist), and MySQL keeps none of the
        # foreign keys written inline for the last three, so their rows would
        # outlive the title there.
        TrackAnalysis.delete().where(TrackAnalysis.track.in_(tracks)).execute()
        TrackTag.delete().where(TrackTag.track.in_(tracks)).execute()
        PlaylistTrack.delete().where(PlaylistTrack.track.in_(tracks)).execute()
        TrackSource.delete().where(TrackSource.track.in_(tracks)).execute()
        TrackEnrichment.delete().where(TrackEnrichment.track.in_(tracks)).execute()
        TrackNeighbor.delete().where(
            TrackNeighbor.track.in_(tracks) | TrackNeighbor.neighbor.in_(tracks)
        ).execute()

        path_cond = (Folder.id == self.id) | Folder.path.startswith(
            self.__hierarchy_prefix()
        )
        folders = Folder.select(Folder.id).where(path_cond)
        RatingFolder.delete().where(RatingFolder.rated.in_(folders)).execute()
        StarredFolder.delete().where(StarredFolder.starred.in_(folders)).execute()

        deleted_tracks = Track.delete().where(cond).execute()

        query = Folder.delete().where(path_cond)
        if isinstance(db.obj, MySQLDatabase):
            # MySQL can't propery resolve deletion order when it has several to handle
            query = query.order_by(Folder.path.desc())
        query.execute()

        return deleted_tracks


class Artist(_Model):
    id = PrimaryKeyField()
    name = CharField()
    deezer_id = CharField(null=True)

    @classmethod
    def prime_subsonic(cls, artists, user):
        """Load what :meth:`as_subsonic_artist` reads per artist for a whole
        list: 2 statements per 400 artists instead of 2 per artist (getArtists,
        500 artists: 1 003 statements before). Returns them as a list."""
        artists = list(artists)
        albums, starred = {}, {}
        for ids in _chunks(a.id for a in artists):
            albums.update(
                Album.select(Album.artist, fn.count(Album.id))
                .where(Album.artist.in_(ids))
                .group_by(Album.artist)
                .tuples()
            )
            starred.update(
                StarredArtist.select(StarredArtist.starred, StarredArtist.date)
                .where((StarredArtist.user == user) & StarredArtist.starred.in_(ids))
                .tuples()
            )
        cache = {"albums": albums, "starred": starred}
        for a in artists:
            a._subsonic_cache = cache
        return artists

    def as_subsonic_artist(self, user):
        primed = getattr(self, "_subsonic_cache", None)
        if primed is None:
            self.prime_subsonic([self], user)
            primed = self._subsonic_cache
            del self._subsonic_cache  # one answer's worth: never a stale star
        info = {
            "id": str(self.id),
            "name": self.name,
            "albumCount": primed["albums"].get(self.id, 0),
        }

        if self.deezer_id:
            # getCoverArt fetches the artist image from Deezer on demand.
            info["coverArt"] = str(self.id)

        starred = primed["starred"].get(self.id)
        if starred is not None:
            info["starred"] = starred.isoformat()

        return info

    @classmethod
    def only_disliked(cls):
        """A row that only names an artist somebody dislikes (see ``prune``):
        no album, no title, no credit, nobody's favourite."""
        return (
            cls.id.not_in(Album.select(Album.artist))
            & cls.id.not_in(Track.select(Track.artist))
            & cls.id.not_in(TrackArtist.select(TrackArtist.artist))
            & cls.id.not_in(StarredArtist.select(StarredArtist.starred))
            & cls.deezer_id.is_null(False)
            & cls.deezer_id.in_(ArtistMute.select(ArtistMute.ref).where(ArtistMute.provider == "deezer"))
        )

    @classmethod
    def prune(cls):
        album_artists = Album.select(Album.artist)
        track_artists = Track.select(Track.artist)
        # An artist who only ever appears as a FEATURED credit is still in use;
        # without this they'd be pruned and their credits deleted with them.
        credited = TrackArtist.select(TrackArtist.artist)

        starred = StarredArtist.select(StarredArtist.starred)
        # « Je n'aime pas cet artiste » on one the library holds nothing of:
        # its row is what names it in Réglages (neezer/dislikes.py).
        disliked = ArtistMute.select(ArtistMute.ref).where(ArtistMute.provider == "deezer")

        return (
            cls.delete()
            .where(
                cls.id.not_in(album_artists),
                cls.id.not_in(track_artists),
                cls.id.not_in(credited),
                cls.id.not_in(starred),
                cls.deezer_id.is_null(True) | cls.deezer_id.not_in(disliked),
            )
            .execute()
        )


class Album(_Model):
    id = PrimaryKeyField()
    name = CharField()
    artist = ForeignKeyField(Artist, backref="albums")
    deezer_id = CharField(null=True)
    cover_md5 = CharField(null=True)
    # "YYYY", "YYYY-MM" or "YYYY-MM-DD": what is known of the release date.
    release_date = CharField(10, null=True)

    @classmethod
    def prime_subsonic(cls, albums, user):
        """Load what :meth:`as_subsonic_album` reads per album for a whole list:
        4 statements per 400 albums instead of 7 per album (getAlbumList2, 500
        albums: 3 503 statements before). Returns the albums as a list."""
        albums = list(albums)
        totals, folders, art, genres, starred = {}, {}, {}, {}, {}
        for ids in _chunks(a.id for a in albums):
            for album_id, *rest in (
                Track.visible(
                    Track.select(
                        Track.album,
                        fn.count(Track.id),
                        fn.sum(Track.duration),
                        fn.min(Track.created),
                        fn.min(Track.year),
                    ).where(Track.album.in_(ids)),
                    user,
                )
                .group_by(Track.album)
                .tuples()
            ):
                totals[album_id] = rest
            # The cover is the first title's that has one and the genres are
            # listed as met: in the order the database gives an album's titles,
            # which is the order the per-album lookups had. PostgreSQL gives none
            # to count on: its genres came out sorted, and still do.
            titles = Track.visible(
                Track.select(
                    Track.album, Track.id, Track.has_art, Track.genre,
                    Folder.id, Folder.cover_art.is_null(False),
                )
                .join(Folder, on=(Track.folder == Folder.id))
                .where(
                    Track.album.in_(ids),
                    Folder.cover_art.is_null(False)
                    | Track.has_art
                    | Track.genre.is_null(False),
                ),
                user,
            )
            if isinstance(db.obj, PostgresqlDatabase):
                titles = titles.order_by(Track.genre, Track.id)
            for album_id, track_id, has_art, genre, folder_id, folder_art in (
                titles.tuples()
            ):
                if folder_art:
                    folders.setdefault(album_id, folder_id)
                if has_art:
                    art.setdefault(album_id, track_id)
                if genre is not None:
                    genres.setdefault(album_id, {})[genre] = True
            starred.update(
                StarredAlbum.select(StarredAlbum.starred, StarredAlbum.date)
                .where((StarredAlbum.user == user) & StarredAlbum.starred.in_(ids))
                .tuples()
            )
        prime_relations(albums, Artist, "artist")
        cache = {
            "totals": totals, "folders": folders, "art": art, "genres": genres,
            "starred": starred,
        }
        for a in albums:
            a._subsonic_cache = cache
        return albums

    def as_subsonic_album(self, user):  # "AlbumID3" type in XSD
        primed = getattr(self, "_subsonic_cache", None)
        if primed is None:
            self.prime_subsonic([self], user)
            primed = self._subsonic_cache
            del self._subsonic_cache  # one answer's worth: never a stale star
        count, duration, created, year = primed["totals"].get(
            self.id, (0, None, None, None)
        )
        if created is None:
            created = self.tracks.select(fn.min(Track.created)).scalar() or now()

        info = {
            "id": str(self.id),
            "name": self.name,
            "artist": self.artist.name,
            "artistId": str(self.artist.id),
            "songCount": count,
            # int(): MySQL's SUM is a decimal, which went out as text.
            "duration": int(duration or 0),
            "created": created.isoformat(),
        }

        if self.id in primed["folders"]:
            info["coverArt"] = str(primed["folders"][self.id])
        elif self.id in primed["art"]:
            info["coverArt"] = str(primed["art"][self.id])
        elif self.cover_md5:
            # Deezer album with no local art yet: getCoverArt fetches it.
            info["coverArt"] = str(self.id)

        if year:
            info["year"] = year

        genre = ", ".join(primed["genres"].get(self.id, ()))
        if genre:
            info["genre"] = genre

        starred = primed["starred"].get(self.id)
        if starred is not None:
            info["starred"] = starred.isoformat()

        return info

    @classmethod
    def prime_years(cls, albums):
        """Load the year :meth:`sort_key` reads for a whole list (every title
        of the album counts, whoever may see it)."""
        albums = list(albums)
        years = {}
        for ids in _chunks(a.id for a in albums):
            years.update(
                Track.select(Track.album, fn.min(Track.year))
                .where(Track.album.in_(ids))
                .group_by(Track.album)
                .tuples()
            )
        for a in albums:
            a._year_cache = years.get(a.id)
        return albums

    def sort_key(self):
        if hasattr(self, "_year_cache"):
            year = self._year_cache or 9999
        else:
            year = self.tracks.select(fn.min(Track.year)).scalar() or 9999
        return f"{year}{self.name.lower()}"

    @classmethod
    def prune(cls):
        albums = Track.select(Track.album)
        StarredAlbum.delete().where(StarredAlbum.starred.not_in(albums)).execute()
        return cls.delete().where(cls.id.not_in(albums)).execute()


class Track(PathMixin, _Model):
    id = PrimaryKeyField()
    disc = IntegerField()
    number = IntegerField()
    title = CharField()
    year = IntegerField(null=True)
    genre = CharField(null=True)
    duration = IntegerField()
    has_art = BooleanField(default=False)
    deezer_id = CharField(null=True)
    # The YouTube video this row was fetched from, for the fallback source
    # (deezer/youtube.py). NULL for everything else. Such a row has no
    # deezer_id, so it is NOT an upload: it may be not yet archived.
    youtube_id = CharField(null=True)
    # "YYYY", "YYYY-MM" or "YYYY-MM-DD": what is known of the release date.
    release_date = CharField(10, null=True)
    # The tempo Deezer publishes for the track, kept apart from the measured one
    # (track_analysis.bpm). NULL when Deezer lists none.
    deezer_bpm = FloatField(null=True)

    album = ForeignKeyField(Album, backref="tracks")
    artist = ForeignKeyField(Artist, backref="tracks")

    bitrate = IntegerField()
    # ReplayGain-style track loudness gain in dB (from Deezer's GAIN), used by
    # the web player for static, per-track volume normalization. Null when
    # unknown (e.g. locally uploaded files).
    gain = FloatField(null=True)

    path = CharField(4096)  # unique
    _path_hash = BlobField(column_name="path_hash", unique=True)
    created = DateTimeField(default=now)
    last_modification = IntegerField()

    play_count = IntegerField(default=0)
    last_play = DateTimeField(null=True)

    # When we last confirmed this track cannot be played at all — Deezer has no
    # source for it any more (rights pulled, geo-blocked, delisted), or the local
    # file is gone. NULL means "playable as far as we know". A timestamp rather
    # than a flag because availability comes BACK: a verdict is re-tested once it
    # is old enough, so a track isn't condemned by one bad afternoon.
    unavailable = DateTimeField(null=True)

    root_folder = ForeignKeyField(Folder, backref="+")
    folder = ForeignKeyField(Folder, backref="tracks")

    # Who uploaded this file, for user-uploaded tracks only. NULL means "part of
    # the shared library" (everything scanned from a music folder, and every
    # Deezer-backed row) and stays visible to everyone; a non-NULL owner is
    # private to that user (and to admins). Deferred because User is declared
    # further down — it already carries a FK back to Track.
    owner = DeferredForeignKey("User", null=True, backref="+")

    @classmethod
    def visible_clause(cls, user):
        """Filter expression for the tracks ``user`` is allowed to see.

        Shared-library rows (``owner IS NULL``) plus the user's own uploads.
        Returns None for an admin, meaning "no restriction" — callers use
        ``visible()`` rather than testing this themselves.
        """
        if user is not None and getattr(user, "admin", False):
            return None
        if user is None:
            return cls.owner.is_null(True)
        return cls.owner.is_null(True) | (cls.owner == user.id)

    @classmethod
    def visible(cls, query, user):
        """Apply :meth:`visible_clause` to a select query."""
        clause = cls.visible_clause(user)
        return query if clause is None else query.where(clause)

    def readable_by(self, user) -> bool:
        """Single-row equivalent of :meth:`visible_clause`."""
        if self.owner_id is None:
            return True
        return bool(
            user is not None
            and (getattr(user, "admin", False) or user.id == self.owner_id)
        )

    @classmethod
    def prime_credits(cls, tracks):
        """Load the credit rows for a whole response in ONE query.

        ``as_subsonic_child`` reads the credits per track, which is an N+1 as
        soon as a list endpoint is involved (a 4000-track getStarred). Call this
        with the tracks about to be serialized and each one answers from a
        cache instead. Returns the tracks as a list, so a lazy query can be
        primed and iterated in one go. Not priming is always safe — a track
        that wasn't primed simply pays for its own lookup.
        """
        tracks = list(tracks)
        by_track = {}
        for ids in _chunks(t.id for t in tracks):
            for r in (
                TrackArtist.select(TrackArtist, Artist)
                .join(Artist)
                .where(TrackArtist.track << ids)
                .order_by(TrackArtist.track, TrackArtist.position)
            ):
                by_track.setdefault(r.track_id, []).append((r.artist, r.role))
        for t in tracks:
            t._credits_cache = by_track.get(t.id, [])
        return tracks

    @staticmethod
    def _marks(scope, user):
        """What people said of the titles of ``scope`` (ids, or a query of ids):
        the caller's stars, their ratings and everybody's average."""
        return {
            "starred": StarredTrack.select(StarredTrack.starred, StarredTrack.date).where(
                (StarredTrack.user == user) & (StarredTrack.starred.in_(scope))
            ),
            "rating": RatingTrack.select(RatingTrack.rated, RatingTrack.rating).where(
                (RatingTrack.user == user) & (RatingTrack.rated.in_(scope))
            ),
            "average": RatingTrack.select(
                RatingTrack.rated, fn.avg(RatingTrack.rating, coerce=False)
            )
            .where(RatingTrack.rated.in_(scope))
            .group_by(RatingTrack.rated),
        }

    @classmethod
    def prime_subsonic(cls, tracks, user):
        """Load what :meth:`as_subsonic_child` reads per row for a whole list:
        three statements per 400 titles instead of three per title. Returns the
        tracks as a list, like :meth:`prime_credits`.
        """
        tracks = list(tracks)
        cache = {"starred": {}, "rating": {}, "average": {}}
        for ids in _chunks(t.id for t in tracks):
            for name, query in cls._marks(ids, user).items():
                cache[name].update(query.tuples())
        for t in tracks:
            t._subsonic_cache = cache
        return tracks

    @classmethod
    def prime_list(cls, tracks, user):
        """Everything :meth:`as_subsonic_child` and :meth:`sort_key` read per
        title, for a whole list: credits, stars and ratings, and the rows the
        title points at (folders, album, its artist, artist). About 8 statements
        per 400 titles instead of 4 to 9 per title. Returns them as a list."""
        tracks = cls.prime_subsonic(cls.prime_credits(tracks), user)
        prime_relations(tracks, Folder, "folder", "root_folder")
        prime_relations(tracks, Album, "album")
        prime_relations(tracks, Artist, "artist")
        prime_relations({id(t.album): t.album for t in tracks}.values(), Artist, "artist")
        return tracks

    @classmethod
    def read_list(cls, query, user):
        """:meth:`prime_list` for a query of titles that are only listed: the
        same titles as :class:`ListedTrack`, in the query's order, read as tuples
        in one joined statement, plus the credits, the stars and the ratings."""
        page = None
        if query._limit is not None or query._offset is not None:
            # Chosen before the joins, which would be made for every title a
            # random page is drawn from and could change which ones a page holds.
            page = [row[0] for row in db.execute(query.select(cls.id)).fetchall()]
            if not page:
                return []
            query = cls.select().where(cls.id.in_(page))
        root = Folder.alias()
        rows = db.execute(
            query.select(
                cls.id, cls.title, cls.number, cls.path, cls.duration, cls.bitrate,
                cls.disc, cls.created, cls.year, cls.genre, cls.has_art, cls.deezer_id,
                cls.youtube_id, Folder.id, Folder.cover_art, root.path,
                Album.id, Album.name, Artist.id, Artist.name,
            )
            .switch(cls)
            .join(Folder, on=(cls.folder == Folder.id))
            .switch(cls)
            .join(root, on=(cls.root_folder == root.id))
            .switch(cls)
            .join(Album, on=(cls.album == Album.id))
            .switch(cls)
            .join(Artist, on=(cls.artist == Artist.id))
        ).fetchall()
        if not rows:
            return []
        ids = {row[0]: _as_uuid(row[0]) for row in rows}
        scope = query.select(cls.id).order_by()  # the list's own selection names the rows
        credits, shared = {}, {}

        def one(kind, pk, **fields):
            """A row many titles point at, made once."""
            found = shared.get((kind, pk))
            if found is None:
                found = shared[kind, pk] = SimpleNamespace(**fields)
            return found

        def named(kind, pk, name):
            return shared.get((kind, pk)) or one(kind, pk, id=_as_uuid(pk), name=name)

        for track, pk, name, role in db.execute(
            TrackArtist.select(TrackArtist.track, Artist.id, Artist.name, TrackArtist.role)
            .join(Artist)
            .where(TrackArtist.track.in_(scope))
            .order_by(TrackArtist.track, TrackArtist.position)
        ).fetchall():
            credits.setdefault(track, []).append((named("artist", pk, name), role))
        cache = {
            name: {ids[pk]: value for pk, value in db.execute(marks).fetchall() if pk in ids}
            for name, marks in cls._marks(scope, user).items()
        }
        cache["starred"] = {pk: _as_datetime(date) for pk, date in cache["starred"].items()}
        out = []
        for row in rows:
            t = ListedTrack()
            (
                pk, t.title, t.number, t.path, t.duration, t.bitrate, t.disc, created, t.year,
                t.genre, t.has_art, t.deezer_id, t.youtube_id, folder, cover, root_path,
                album, album_name, artist, artist_name,
            ) = row
            t.id, t.created = ids[pk], _as_datetime(created)
            t.folder = one("folder", folder, id=folder, cover_art=cover)
            t.root_folder = one("root", root_path, path=root_path)
            t.album = named("album", album, album_name)
            t.album_id = t.album.id
            t.artist = named("artist", artist, artist_name)
            t._credits_cache, t._subsonic_cache = credits.get(pk, []), cache
            out.append(t)
        if page is not None:
            place = {ids[pk]: n for n, pk in enumerate(page) if pk in ids}
            out.sort(key=lambda t: place[t.id])
        return out

    def credited_artists(self):
        """Every artist credited on this track, in Deezer's own order.

        ``Track.artist`` stays the PRIMARY artist — it owns the archive folder
        and every existing query — and this is the full credit list on top:
        the main artist plus any featured ones. Falls back to just the primary
        for tracks imported before the credits existed, or for local files.
        """
        cached = getattr(self, "_credits_cache", None)
        if cached is not None:
            return cached or [(self.artist, "Main")]
        rows = (
            TrackArtist.select(TrackArtist, Artist)
            .join(Artist)
            .where(TrackArtist.track == self.id)
            .order_by(TrackArtist.position)
        )
        out = [(r.artist, r.role) for r in rows]
        return out or [(self.artist, "Main")]

    def display_artist(self, credits=None):
        """The credit line: "A", or "A feat. B" / "A feat. B, C".

        `credits` lets a caller that already has the list pass it back in — it
        is the single most expensive thing on this row, so looking it up twice
        to serialize one track is pure waste."""
        credits = self.credited_artists() if credits is None else credits
        main = [a.name for a, role in credits if role == "Main"]
        feat = [a.name for a, role in credits if role != "Main"]
        # Nobody credited as Main (an unmapped Deezer role, a compilation): fall
        # back to the track's own primary artist rather than promoting a guest
        # and then repeating them after a "feat." with nothing to hang off.
        if not main:
            return ", ".join(feat) or self.artist.name
        return f"{', '.join(main)} feat. {', '.join(feat)}" if feat else ", ".join(main)

    def as_subsonic_child(self, user, prefs):
        credits = self.credited_artists()
        info = {
            "id": str(self.id),
            "parent": str(self.folder.id),
            "isDir": False,
            "title": self.title,
            "album": self.album.name,
            # Classic Subsonic is single-artist and every client understands
            # this field, so it keeps the primary artist. The full credit list
            # goes in the OpenSubsonic `artists`/`displayArtist` fields below,
            # which clients that don't know them simply ignore.
            "artist": self.artist.name,
            "track": self.number,
            "size": os.path.getsize(self.path) if os.path.isfile(self.path) else -1,
            "contentType": self.mimetype,
            "suffix": self.suffix(),
            "duration": self.duration,
            "bitRate": self.bitrate,
            "path": self.path[len(self.root_folder.path) + 1 :],
            "isVideo": False,
            "discNumber": self.disc,
            "created": self.created.isoformat(),
            "albumId": str(self.album.id),
            "artistId": str(self.artist.id),
            "type": "music",
            # OpenSubsonic multi-artist fields.
            "artists": [{"id": str(a.id), "name": a.name} for a, _r in credits],
            "displayArtist": self.display_artist(credits),
        }

        if self.year:
            info["year"] = self.year
        if self.genre:
            info["genre"] = self.genre
        if self.has_art:
            info["coverArt"] = str(self.id)
        elif self.folder.cover_art:
            info["coverArt"] = str(self.folder.id)
        elif self.deezer_id:
            # Deezer track not archived yet: point at the album cover, which
            # getCoverArt fetches from Deezer on demand.
            info["coverArt"] = str(self.album_id)

        primed = getattr(self, "_subsonic_cache", None)
        if primed is None:
            try:
                starred = StarredTrack[user.id, self.id]
                info["starred"] = starred.date.isoformat()
            except StarredTrack.DoesNotExist:
                pass

            try:
                rating = RatingTrack[user.id, self.id]
                info["userRating"] = rating.rating
            except RatingTrack.DoesNotExist:
                pass

            avgRating = (
                RatingTrack.select(fn.avg(RatingTrack.rating, coerce=False))
                .where(RatingTrack.rated == self)
                .scalar()
            )
            if avgRating:
                info["averageRating"] = float(avgRating)
        else:
            starred_date = primed["starred"].get(self.id)
            if starred_date is not None:
                info["starred"] = starred_date.isoformat()
            user_rating = primed["rating"].get(self.id)
            if user_rating is not None:
                info["userRating"] = user_rating
            avgRating = primed["average"].get(self.id)
            if avgRating:
                info["averageRating"] = float(avgRating)

        if (
            prefs is not None
            and prefs.format is not None
            and prefs.format != self.suffix()
        ):
            info["transcodedSuffix"] = prefs.format
            info["transcodedContentType"] = transcode_mimetype(prefs.format)

        return info

    @property
    def mimetype(self):
        # The server's own table first (media_types): a slim image has no
        # /etc/mime.types and Python's table knows neither .flac nor .ogg nor
        # .m4a, so the archive's format was announced as octet-stream.
        return transcode_mimetype(self.suffix())

    def duration_str(self):
        m, s = divmod(self.duration, 60)
        h, m = divmod(m, 60)
        ret = f"{m:02}:{s:02}"
        if h:
            ret = f"{h:02}:{ret}"
        return ret

    def suffix(self):
        return os.path.splitext(self.path)[1][1:].lower()

    def sort_key(self):
        return f"{self.album.artist.name}{self.album.name}{self.disc:02}{self.number:02}{self.title}".lower()


class ListedTrack:
    """A title of :meth:`Track.read_list`: what a list says of it and nothing
    more, written by :class:`Track`'s own methods."""

    __slots__ = (
        "id", "title", "number", "path", "duration", "bitrate", "disc", "created", "year",
        "genre", "has_art", "deezer_id", "youtube_id", "folder", "root_folder", "album",
        "album_id", "artist", "_credits_cache", "_subsonic_cache",
    )
    credited_artists = Track.credited_artists
    display_artist = Track.display_artist
    as_subsonic_child = Track.as_subsonic_child
    mimetype = Track.mimetype
    suffix = Track.suffix


class User(_Model):
    id = PrimaryKeyField()
    name = CharField(64, unique=True)
    name_key = CharField(64, null=True, unique=True)
    mail = CharField(null=True)
    # argon2id hashes (~97 chars) for new/updated passwords; legacy SHA1 hashes
    # (40 chars) are transparently rehashed on the next successful login.
    password = CharField(255)
    salt = FixedCharField(6)
    # Reversibly-encrypted password, enabling Subsonic token auth (t+s).
    password_clear = CharField(null=True)

    admin = BooleanField(default=False)
    jukebox = BooleanField(default=False)

    # Bumped whenever the account's credentials or privileges change. Web
    # sessions record the epoch they were minted with and are refused once it
    # moves on, which is what makes a signed (otherwise unrevocable) session
    # cookie die on a password change or an admin downgrade.
    session_epoch = IntegerField(default=0)

    disabled = BooleanField(default=False)
    last_login = DateTimeField(null=True)
    onboarding_step = CharField(16, default="done")
    # The LAN roster's counter, bumped on every change that touches this
    # account's trust (a friend added or removed, a scope changed). It is a
    # COLUMN and not a Meta row: Meta.key is 32 characters and
    # "lan_roster_serial:<uuid>" is 54, which is the choice the LAN plan leaves
    # to this lot (docs/agents/lan-nodes.md).
    lan_serial = IntegerField(default=0)

    lastfm_session = FixedCharField(32, null=True)
    lastfm_status = BooleanField(
        default=True
    )  # True: ok/unlinked, False: invalid session

    listenbrainz_session = FixedCharField(36, null=True)
    listenbrainz_status = BooleanField(
        default=True
    )  # True: ok/unlinked, False: invalid token

    last_play = ForeignKeyField(Track, null=True, backref="+")
    last_play_date = DateTimeField(null=True)

    def as_subsonic_user(self):
        return {
            "username": self.name,
            "email": self.mail or "",
            "scrobblingEnabled": self.lastfm_session is not None and self.lastfm_status,
            "adminRole": self.admin,
            "settingsRole": True,
            "downloadRole": True,
            "uploadRole": False,
            "playlistRole": True,
            "coverArtRole": False,
            "commentRole": False,
            "podcastRole": self.admin,
            "streamRole": True,
            "jukeboxRole": self.admin or self.jukebox,
            "shareRole": False,
        }


class Invite(_Model):
    """A single-use invitation to create one account.

    The row is the invitation's identity, never the token: only
    ``token_hash`` (SHA-256 of the token handed out once) is stored, so a copy
    of this table opens nothing. ``created_by`` and ``used_by`` are nullable
    with ON DELETE SET NULL so removing an account keeps the audit trail.
    """

    id = CharField(24, primary_key=True)
    token_hash = CharField(64, unique=True)
    created_by = ForeignKeyField(
        User, null=True, backref="+", on_delete="SET NULL", column_name="created_by"
    )
    created = DateTimeField(default=now)
    expires = DateTimeField()
    used_by = ForeignKeyField(
        User, null=True, backref="+", on_delete="SET NULL", column_name="used_by"
    )
    used_at = DateTimeField(null=True)
    revoked_at = DateTimeField(null=True)
    note = CharField(64, null=True)

    class Meta:
        table_name = "invite"


class AuditLog(_Model):
    """One administrative action, durably: who, what, on whom, and how it ended.

    Deliberately plain text and no foreign key: deleting an account must not
    erase the trace of who deleted it. No secret, token or password ever lands
    here — the detail is a short human phrase (``admin=true``, ``uploads=3``).
    """

    at = DateTimeField(default=now)
    actor = CharField(null=True, max_length=64)
    action = CharField(max_length=64)
    target = CharField(null=True, max_length=128)
    detail = CharField(null=True, max_length=200)
    result = CharField(max_length=16, default="ok")

    class Meta:
        table_name = "audit_log"


class ClientPrefs(_Model):
    user = ForeignKeyField(User, backref="clients")
    client_name = CharField(32)
    format = CharField(8, null=True)
    bitrate = IntegerField(null=True)

    class Meta:
        primary_key = CompositeKey("user", "client_name")


def _make_starred_model(target_model):
    class Starred(_Model):
        user = ForeignKeyField(User, backref="+")
        starred = ForeignKeyField(target_model, backref="+")
        date = DateTimeField(default=now)

        class Meta:
            primary_key = CompositeKey("user", "starred")
            table_name = "starred_" + target_model._meta.table_name

    return Starred


StarredFolder = _make_starred_model(Folder)
StarredArtist = _make_starred_model(Artist)
StarredAlbum = _make_starred_model(Album)
StarredTrack = _make_starred_model(Track)


def _make_rating_model(target_model):
    class Rating(_Model):
        user = ForeignKeyField(User, backref="+")
        rated = ForeignKeyField(target_model, backref="+")
        rating = IntegerField()  # min=1, max=5

        class Meta:
            primary_key = CompositeKey("user", "rated")
            table_name = "rating_" + target_model._meta.table_name

    return Rating


RatingFolder = _make_rating_model(Folder)
RatingTrack = _make_rating_model(Track)


class TrackAnalysis(_Model):
    """What a whole track sounds like, measured once and kept.

    The web player's animation engine needs two things it cannot work out from
    three seconds of audio: the track's TEMPO and its STYLE. Both are properties
    of the whole piece, so both belong here rather than in a detector that has
    to converge live while the intro plays — the client keeps doing the things
    that genuinely are per-moment (beat phase, kicks, transients) and takes the
    global answers from this row.

    Measured once per file, exactly like the loudness: the audio does not change,
    so neither does the answer. ``version`` is what forces a re-measure when the
    analysis itself improves.
    """

    track = ForeignKeyField(Track, primary_key=True, backref="analysis",
                            on_delete="CASCADE")
    version = IntegerField(default=0)
    analyzed = DateTimeField(default=now)
    # Beats per minute over the whole track, and how much to trust it.
    bpm = FloatField(null=True)
    bpm_confidence = FloatField(default=0)
    # Where it came from: Deezer publishes a bpm for its own catalogue, which is
    # exact and free; anything else we measure ourselves.
    bpm_source = CharField(16, null=True)
    # The verdict, and the family it belongs to.
    # A genre NAME: a studio tag or a model label (48), a file's own genre (64).
    style = CharField(64, null=True)
    style_confidence = FloatField(default=0)
    archetype = CharField(16, null=True)
    # Which generation of the pipeline produced each stage of this row, so the
    # library can be asked "what is out of date, and at which step" in one SQL
    # count instead of reading files: ``version`` is the measurement
    # (ANALYSIS_VERSION), ``embed_version`` the stored vector's layout
    # (EMBED_VERSION, 0 = none / not stamped yet) and ``decided_head`` the genre
    # head the verdict was last decided under ("none" for no head).
    embed_version = IntegerField(default=0)
    decided_head = CharField(40, null=True)
    # Everything else — the descriptors, the archetype mix, the loudness — as
    # JSON, so a later refinement adds a measurement without a migration.
    data = TextField(null=True)


class GenreTag(_Model):
    """A genre label the owner of this server invented.

    Deliberately NOT a fixed taxonomy. The whole point of the tagging studio is
    that "frenchcore", "hardtekk", "zaag" and "pieep" are distinctions this
    library cares about and no published genre list draws — so the vocabulary is
    the user's, and the model is trained to it.
    """

    # AutoField, not this module's PrimaryKeyField: that one is a UUID, and a
    # vocabulary of a dozen rows the API addresses as /genre/tags/<int:id> wants
    # a small integer. The schema says INTEGER too.
    id = AutoField()
    name = CharField(48, unique=True)
    color = CharField(16, null=True)
    # Which of the renderer's five archetypes this genre should drive. A name
    # the user invented means nothing to the animation engine, so they say once
    # what it looks like; null falls back to whatever the heuristic decides.
    archetype = CharField(16, null=True)
    created = DateTimeField(default=now)


class TrackTag(_Model):
    """One manual label: this track is that genre.

    Global rather than per-user, and admin-only to write: there is ONE model
    trained from these, so two users disagreeing about what counts as hardtekk
    would be training it against itself.
    """

    track = ForeignKeyField(Track, backref="tags", on_delete="CASCADE")
    tag = ForeignKeyField(GenreTag, backref="tracks", on_delete="CASCADE")
    created = DateTimeField(default=now)

    class Meta:
        primary_key = CompositeKey("track", "tag")


class GenreParent(_Model):
    """``child`` sits under ``parent``. A genre may have several parents and
    each link says how firmly (``weight``: 1 = a sub-genre outright, less =
    related), which a strict tree could not. Cycles are refused by
    ``neezer.genretree``, not by the table."""

    child = ForeignKeyField(GenreTag, column_name="child", object_id_name="child_id", backref="parents", on_delete="CASCADE")
    parent = ForeignKeyField(GenreTag, column_name="parent", object_id_name="parent_id", backref="children", on_delete="CASCADE")
    weight = FloatField(default=1.0)

    class Meta:
        table_name = "genre_parent"
        primary_key = CompositeKey("child", "parent")


class GenreAlias(_Model):
    """A name another service uses (folded: lowercase, no accents) hung on a
    node, so third-party genres land in the tree instead of becoming one more
    tag."""

    name = CharField(48, primary_key=True)
    genre = ForeignKeyField(GenreTag, column_name="genre", object_id_name="genre_id", backref="aliases", on_delete="CASCADE")

    class Meta:
        table_name = "genre_alias"


class GenreModel(_Model):
    """A classification head trained in the browser and shipped here.

    Only the HEAD: a matrix from the frozen extractor's 1280-dimensional
    embedding to the user's own labels. That is a few tens of kilobytes and a
    dot product to evaluate, which is why the server needs no ML framework to
    use it — and why training it needs no WebAssembly.
    """

    id = AutoField()  # an integer, like the schema — see GenreTag above
    version = IntegerField(default=1)
    created = DateTimeField(default=now)
    active = BooleanField(default=True)
    # "linear" or "mlp". A linear head is enough for genres that are far
    # apart; genres that sound alike need a hidden layer, and that is what the
    # studio's deep training produces.
    kind = CharField(16, default="linear")
    hidden = IntegerField(default=0)
    # The label order the weight matrix is written in.
    labels = TextField()
    # base64 float16: the weight matrix then the bias, row-major.
    weights = TextField()
    # How it scored when it was trained, as JSON — shown in the studio so the
    # user can see whether their tagging is enough yet.
    metrics = TextField(null=True)
    dim = IntegerField(default=1280)


class TrackArtist(_Model):
    """One credited artist on a track — the multi-artist ("feat.") link.

    Deezer hands out a full credit list per track (the gateway's ``ARTISTS``:
    an ordered list with a role per entry), but a Track can only point at one
    artist. This carries the rest without disturbing that: ``Track.artist``
    remains the primary, so archive paths, browse queries and the classic
    Subsonic ``artist`` field are all untouched.

    `role` is Deezer's ("Main" / "Featured"); `position` is its own ordering,
    kept so the credit line reads the way the label wrote it.
    """

    track = ForeignKeyField(Track, backref="artist_credits", on_delete="CASCADE")
    artist = ForeignKeyField(Artist, backref="track_credits")
    role = CharField(32, default="Main")
    position = IntegerField(default=0)

    class Meta:
        primary_key = CompositeKey("track", "artist")
        table_name = "track_artist"


class ChatMessage(_Model):
    id = PrimaryKeyField()
    user = ForeignKeyField(User, backref="+")
    time = IntegerField(default=lambda: int(time.time()))
    message = CharField(512)

    def responsize(self):
        return {
            "username": self.user.name,
            "time": self.time * 1000,
            "message": self.message,
        }


class Playlist(_Model):
    id = PrimaryKeyField()
    user = ForeignKeyField(User, backref="playlists")
    name = CharField()
    comment = CharField(null=True)
    public = BooleanField(default=False)
    created = DateTimeField(default=now)
    deezer_id = CharField(null=True)
    # Optimistic concurrency (collaborative playlists). `version` guards the
    # tracks and the metadata; `members_version` guards who is on the playlist,
    # so an invite never invalidates a reorder that is in flight.
    version = IntegerField(default=1)
    members_version = IntegerField(default=1)
    # A NAME snapshot, not a user id: it survives the account being deleted and
    # is what the playlist page shows next to "modifié par".
    last_edited_by = CharField(null=True)
    last_edited_at = DateTimeField(null=True)

    def as_subsonic_playlist(self, user, counts=None):
        if counts is None:
            counts = self.__track_counts(user)
        tracks, duration = counts
        info = {
            "id": str(self.id),
            "name": (
                self.name
                if self.user.id == user.id
                else f"[{self.user.name}] {self.name}"
            ),
            "owner": self.user.name,
            "public": self.public,
            "songCount": tracks,
            "duration": int(duration or 0),
            "created": self.created.isoformat(),
        }
        if self.comment:
            info["comment"] = self.comment
        if self.deezer_id:
            info["coverArt"] = str(self.id)
        return info

    def __track_counts(self, user):
        """``(visible rows, their total duration)`` for the caller."""
        counts = self.__tracks_query(fn.count("*"), fn.sum(Track.duration))
        visible = Track.visible_clause(user)
        if visible is not None:
            counts = counts.where(visible)
        return counts.scalar(as_tuple=True)

    def get_tracks(self):
        return [t for t in self.__tracks_query().order_by(PlaylistTrack.index)]

    def __tracks_query(self, *fields):
        return (
            Track.select(*fields)
            .join(PlaylistTrack)
            .where(PlaylistTrack.playlist == self)
        )

    def clear(self):
        PlaylistTrack.delete().where(PlaylistTrack.playlist == self).execute()

    def add(self, track):
        if isinstance(track, UUID):
            tid = track
        elif isinstance(track, Track):
            tid = track.id
        elif isinstance(track, str):
            tid = UUID(track)

        index = (
            PlaylistTrack.select(fn.max(PlaylistTrack.index))
            .where(PlaylistTrack.playlist == self)
            .scalar()
        )
        index = 0 if index is None else index + 1
        PlaylistTrack.create(playlist=self, track=tid, index=index)

    def add_many(self, tracks, batch=300, at=None):
        """Append many tracks after one ``MAX(index)``, ``batch`` rows per INSERT.

        ``add`` re-reads the last index for every title — two round-trips each,
        so a 2 000-title request paid 4 000 of them, past a second on a network
        database. Here the last index is read once and the rows are written 300
        at a time; the caller's transaction is what makes the block atomic.
        ``at`` puts them before the row that has this stored index instead (a
        removal undone). Returns how many rows were written.
        """
        ids = []
        for track in tracks:
            if isinstance(track, UUID):
                ids.append(track)
            elif isinstance(track, Track):
                ids.append(track.id)
            else:
                ids.append(UUID(str(track)))
        if not ids:
            return 0
        index = (
            PlaylistTrack.select(fn.max(PlaylistTrack.index))
            .where(PlaylistTrack.playlist == self)
            .scalar()
        )
        start = 0 if index is None else index + 1
        if at is not None and at < start:
            PlaylistTrack.update({PlaylistTrack.index: PlaylistTrack.index + len(ids)}).where(
                PlaylistTrack.playlist == self, PlaylistTrack.index >= at
            ).execute()
            start = at
        fields = (PlaylistTrack.playlist, PlaylistTrack.track, PlaylistTrack.index)
        rows = [
            (self.id, tid, start + offset) for offset, tid in enumerate(ids)
        ]
        for i in range(0, len(rows), batch):
            PlaylistTrack.insert_many(rows[i : i + batch], fields=fields).execute()
        return len(rows)

    def remove_at_indexes(self, indexes):
        max_index, count = (
            PlaylistTrack.select(fn.max(PlaylistTrack.index), fn.count("*"))
            .where(PlaylistTrack.playlist == self)
            .scalar(as_tuple=True)
        )
        if not count:
            return  # an empty playlist: max_index is None, nothing to remove
        should_reindex = count != max_index + 1

        if should_reindex:
            query = (
                PlaylistTrack.select(PlaylistTrack.id)
                .where(PlaylistTrack.playlist == self)
                .order_by(PlaylistTrack.index)
            )
            for i, t in zip(range(count), query):
                t.index = i
                t.save(only=(PlaylistTrack.index,))

        for i in sorted(set(indexes), reverse=True):
            if i < 0:
                continue
            PlaylistTrack.delete().where(
                PlaylistTrack.playlist == self, PlaylistTrack.index == i
            ).execute()
            PlaylistTrack.update({PlaylistTrack.index: PlaylistTrack.index - 1}).where(
                PlaylistTrack.playlist == self, PlaylistTrack.index > i
            ).execute()


StarredPlaylist = _make_starred_model(Playlist)


class PlaylistTrack(_Model):
    id = PrimaryKeyField()
    playlist = ForeignKeyField(Playlist, backref="+")
    track = ForeignKeyField(Track, backref="+")
    index = IntegerField()


class PlaylistMark(_Model):
    """Where one person stopped in one playlist (neezer/webui/playlist_marks.py).

    ``track`` is the title to go on with, ``place`` its position in the list
    that person sees, ``position`` the second within it. A title that leaves the
    library leaves its place behind, and that is what the resume then uses.
    """

    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    playlist = ForeignKeyField(Playlist, backref="+", on_delete="CASCADE")
    track = ForeignKeyField(Track, null=True, backref="+", on_delete="SET NULL")
    place = IntegerField(default=0)
    position = IntegerField(default=0)
    updated = DateTimeField(default=now)

    class Meta:
        primary_key = CompositeKey("user", "playlist")


class PlaylistShare(_Model):
    """A public read-only link to one playlist.

    Whoever holds the link — no account, no session — sees the playlist and can
    play the tracks that are already archived on the server; nothing else. The
    row is the capability's IDENTITY, never the capability itself: the token
    handed out is ``id`` plus an HMAC of it under the app's secret key (see
    neezer/webui/playlist_share.py), so a copy of this table opens nothing and
    a secret change kills every link. One live link per playlist is enough;
    ``revoked`` stamps the owner's cut, which the next public request honours.
    """

    id = CharField(24, primary_key=True)
    playlist = ForeignKeyField(Playlist, backref="+", on_delete="CASCADE")
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    created = DateTimeField(default=now)
    expires = DateTimeField(null=True)
    revoked = DateTimeField(null=True)
    last_used = DateTimeField(null=True)

    class Meta:
        table_name = "playlist_share"


class TrackShare(_Model):
    """A public read-only link to ONE track.

    The holder — no account, no session — gets a page and an Opus stream for
    that track only. The row is the capability's IDENTITY, never the capability
    itself: the token handed out is ``id`` plus an HMAC of it under the app's
    secret key (see neezer/webui/trackshare.py), so a copy of this table opens
    nothing and a secret change kills every link. One live link per track is
    enough; ``revoked`` stamps the owner's cut, which the next public request
    honours. ``last_used`` is written at most once a minute per link.
    """

    id = CharField(24, primary_key=True)
    track = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    created = DateTimeField(default=now)
    expires = DateTimeField(null=True)
    revoked = DateTimeField(null=True)
    last_used = DateTimeField(null=True)

    class Meta:
        table_name = "track_share"
        indexes = ((("user", "revoked"), False),)


class PlaylistMember(_Model):
    """One person's role on one playlist. The owner also has a row (backfilled
    on upgrade, inserted by the web/Subsonic create paths); authorization trusts
    ``Playlist.user_id`` first and a synthesized owner row for playlists created
    elsewhere, so a missing owner row can never lock an owner out.

    Roles are ``owner`` | ``editor`` | ``viewer``; the role matrix itself lives
    in ``neezer/playlist_access.py``, never in the Subsonic serializer.
    """

    playlist = ForeignKeyField(Playlist, backref="+", on_delete="CASCADE")
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    role = CharField(8, default="viewer")
    added = DateTimeField(default=now)

    class Meta:
        table_name = "playlist_member"
        primary_key = CompositeKey("playlist", "user")


class PlaylistFolder(_Model):
    """A private, per-person folder that groups playlists (never tracks).

    One level in v1: no parent. ``position`` orders the folders of one person;
    ties are broken by ``created`` then ``id``, so a concurrent create can never
    make the list ambiguous. The model deliberately does not set an index on
    ``position``: ``(user, position)`` is declared in the three schema files and
    in the ``20261114`` migration, like the hand-tuned ones.
    """

    id = PrimaryKeyField()
    user = ForeignKeyField(User, backref="playlist_folders", on_delete="CASCADE")
    name = CharField()
    position = IntegerField(default=0)
    created = DateTimeField(default=now)


class PlaylistPlacement(_Model):
    """Where one person filed one playlist, and in what order.

    Keyed by ``(user, playlist)``: a playlist has ONE folder per person, and two
    people file the same imported playlist independently. ``folder`` NULL means
    the unfiled root, whose order is stored the same way. No row at all means
    "never ordered" (sorted after the ordered rows, by creation date) — which is
    how every playlist starts, so the upgrade needs no data backfill.
    """

    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    playlist = ForeignKeyField(Playlist, backref="+", on_delete="CASCADE")
    folder = ForeignKeyField(
        PlaylistFolder, null=True, backref="+", on_delete="CASCADE"
    )
    position = IntegerField(default=0)

    class Meta:
        primary_key = CompositeKey("user", "playlist")


class Discovery(_Model):
    """A track the background explorer found on the provider for a genre the
    engine knows, listened to for thirty seconds and VERIFIED to sound like it.

    Deliberately not a ``Track``: nothing is downloaded or archived for it. It
    becomes a library track only when somebody plays or likes it (the ordinary
    archive-on-play path), unless the operator switched "archive everything" on.
    ``state`` is ``new`` (offered by the Flow and the radios) or ``rejected``
    (looked at and not what was searched for — kept so it is never fetched again).
    """

    id = AutoField()
    deezer_id = CharField(20, unique=True)
    state = CharField(10, default="new", index=True)
    # The genre that was searched for, and what the analysis made of the preview.
    target = CharField(48)
    style = CharField(48, null=True)
    confidence = FloatField(default=0)
    bpm = FloatField(null=True)
    found = DateTimeField(default=now)
    # What the Flow needs to offer it (title, artist, album, cover, duration), JSON.
    payload = TextField(null=True)


class TrackNeighbor(_Model):
    """The tracks that sound closest to ``track``, best first, so a radio or a
    "similar" shelf is one indexed read (neezer/similar.py fills it)."""

    track = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    neighbor = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    score = FloatField()
    rank = IntegerField()

    class Meta:
        primary_key = CompositeKey("track", "neighbor")
        indexes = ((("track", "rank"), False),)


class TrackEnrichment(_Model):
    """What was tried to complete a track's facts from outside Deezer, and how
    it ended, so a lookup is not repeated for nothing."""

    track = ForeignKeyField(Track, primary_key=True, backref="+",
                            on_delete="CASCADE")
    status = CharField(16)
    method = CharField(16)
    mbid = CharField(36, null=True)
    tried = DateTimeField(default=now)
    error = CharField(255, null=True)


class RadioStation(_Model):
    id = PrimaryKeyField()
    stream_url = CharField()
    name = CharField()
    homepage_url = CharField(null=True)
    created = DateTimeField(default=now)

    def as_subsonic_station(self):
        info = {
            "id": str(self.id),
            "streamUrl": self.stream_url,
            "name": self.name,
        }
        if self.homepage_url:  # an XML attribute has no null
            info["homePageUrl"] = self.homepage_url
        return info


class PodcastChannel(_Model):
    id = PrimaryKeyField()
    user = ForeignKeyField(User, backref="podcast_channels")
    deezer_id = CharField(null=True)
    url = CharField(4096)
    title = CharField(null=True)
    description = CharField(4096, null=True)
    cover_art_md5 = CharField(null=True)
    created = DateTimeField(default=now)
    last_fetched = DateTimeField(null=True)
    error_message = CharField(null=True)
    # False once you unsubscribe from a show you have archived episodes of. The
    # subscription stops (no more syncing, gone from the subscribed list) but
    # everything already downloaded stays yours and stays playable — an archive
    # is never destroyed on our side, whatever Deezer does with the show.
    subscribed = BooleanField(default=True)
    # When Deezer stopped serving this show at all (the whole thing delisted,
    # not one episode). The channel becomes LOCAL: everything archived stays
    # listed, playable and editable, served entirely from disk, and the sync
    # stops asking Deezer about it. A timestamp, not a flag, for the same reason
    # as Track.unavailable — a show can come back, so the verdict expires.
    gone = DateTimeField(null=True)
    # Archive every NEW episode as the subscription refresh finds it (the
    # show's own switch, off by default: a daily show is a lot of disk).
    auto_archive = BooleanField(default=False)
    # Transcribe every NEW archived episode of this show (``neezer/transcribe``),
    # also off by default: an hour of audio is hours of CPU on a small server.
    # ``transcribe_language`` overrides the global language; NULL means auto.
    auto_transcribe = BooleanField(default=False)
    transcribe_language = CharField(8, null=True)

    @staticmethod
    def episodes_of(channels):
        """``{channel id: its episodes, newest first}``, each episode knowing
        its show: a statement per 400 shows, not one per show and episode."""
        shows = {channel.id: channel for channel in channels}
        found = {cid: [] for cid in shows}
        for chunk in _chunks(shows):
            for episode in (
                PodcastEpisode.select()
                .where(PodcastEpisode.channel.in_(chunk))
                .order_by(
                    PodcastEpisode.publish_date.desc(), PodcastEpisode.created.desc()
                )
            ):
                episode.__rel__["channel"] = shows[episode.channel_id]
                found[episode.channel_id].append(episode)
        return found

    def as_subsonic_channel(
        self, user, prefs=None, include_episodes=True, episodes=None
    ):
        """``episodes``: this show's, when a list already read them."""
        info = {
            "id": str(self.id),
            "url": self.url,
            "title": self.title or "",
            "status": "error" if self.error_message else "completed",
        }
        if self.description:
            info["description"] = self.description
        if self.cover_art_md5:
            info["coverArt"] = str(self.id)
        if self.error_message:
            info["errorMessage"] = self.error_message
        if include_episodes:
            if episodes is None:
                episodes = self.episodes_of([self])[self.id]
            info["episode"] = [e.as_subsonic_episode(user, prefs) for e in episodes]
        return info


class PodcastEpisode(_Model):
    id = PrimaryKeyField()
    channel = ForeignKeyField(PodcastChannel, backref="episodes")
    deezer_id = CharField(null=True)
    title = CharField()
    description = CharField(4096, null=True)
    duration = IntegerField(default=0)
    publish_date = DateTimeField(null=True)
    stream_url = CharField(4096, null=True)  # EPISODE_DIRECT_STREAM_URL
    image_md5 = CharField(null=True)
    path = CharField(4096, null=True)  # NULL until archived on first play/download
    bitrate = IntegerField(null=True)
    status = CharField(16, default="new")  # new|downloading|completed|error
    play_offset = IntegerField(default=0)  # seconds, mirrors Deezer bookmarks
    created = DateTimeField(default=now)

    def suffix(self):
        if self.path:
            return os.path.splitext(self.path)[1][1:].lower()
        return "mp3"

    @property
    def mimetype(self):
        if self.path:
            return transcode_mimetype(self.suffix())
        return "audio/mpeg"

    def as_subsonic_episode(self, user, prefs=None):
        suffix = self.suffix()
        size = (
            os.path.getsize(self.path)
            if self.path and os.path.isfile(self.path)
            else -1
        )
        info = {
            "id": str(self.id),
            "streamId": str(self.id),
            "channelId": str(self.channel_id),
            "isDir": False,
            "title": self.title,
            "album": self.channel.title or "",
            "artist": self.channel.title or "",
            "status": self.status,
            "type": "podcast",
            "isVideo": False,
            "suffix": suffix,
            "contentType": self.mimetype,
            "size": size,
            "duration": self.duration,
        }
        if self.bitrate:
            info["bitRate"] = self.bitrate
        if self.description:
            info["description"] = self.description
        if self.publish_date:
            info["publishDate"] = self.publish_date.isoformat()
        if self.created:
            info["created"] = self.created.isoformat()
        if self.play_offset:
            info["bookmarkPosition"] = self.play_offset * 1000
        if self.image_md5 or self.channel.cover_art_md5:
            info["coverArt"] = str(self.id)

        if prefs is not None and prefs.format is not None and prefs.format != suffix:
            info["transcodedSuffix"] = prefs.format
            info["transcodedContentType"] = transcode_mimetype(prefs.format)
        return info


class PodcastChapter(_Model):
    """One chapter an episode carries in its own file, as one source stated it
    (``neezer/deezer/chapters.py``): sidecar, ID3, MP4 or Deezer JSON.

    ``idx`` is the 0-based display order; the unique indexes on
    ``(episode, idx)`` and ``(episode, start_ms)`` make a re-scan idempotent and
    refuse two chapters starting at the same millisecond.
    """

    id = PrimaryKeyField()
    episode = ForeignKeyField(PodcastEpisode, backref="chapters", on_delete="CASCADE")
    idx = IntegerField()
    start_ms = IntegerField()
    end_ms = IntegerField(null=True)
    title = CharField(300, null=True)
    source = CharField(8)  # sidecar|id3|mp4|json

    class Meta:
        indexes = ((("episode", "idx"), True), (("episode", "start_ms"), True))


class PodcastChapterScan(_Model):
    """What the last chapter scan of one episode found — including that it found
    nothing. Without this row every show open would re-read the file looking for
    chapters that do not exist."""

    episode = ForeignKeyField(PodcastEpisode, primary_key=True, on_delete="CASCADE")
    scanned_at = DateTimeField()
    source = CharField(8)  # sidecar|id3|mp4|json|none
    n_chapters = IntegerField(default=0)
    # Truncated cause, never shown raw to a client.
    error = CharField(200, null=True)


class PodcastTranscript(_Model):
    """The speech-to-text state of one archived episode (``neezer/transcribe``).

    Derived text only: deleting this row never touches the audio. ``n_segments``
    is the page count's ``total`` (maintained per chunk), so a transcript page
    costs the row plus one page, never a COUNT over thousands of segments.
    ``error_code`` is a stable machine token; ``error_message`` a short cause.
    """

    episode = ForeignKeyField(
        PodcastEpisode, primary_key=True, backref="transcript", on_delete="CASCADE"
    )
    status = CharField(10)  # queued|running|ready|error|stopped
    language = CharField(8, null=True)
    engine = CharField(16, null=True)  # "whisper.cpp"
    model = CharField(64, null=True)  # basename only, never the path
    engine_version = CharField(32, null=True)
    duration_ms = IntegerField(default=0)
    done_ms = IntegerField(default=0)
    n_segments = IntegerField(default=0)
    error_code = CharField(24, null=True)
    error_message = CharField(300, null=True)
    cancel_requested = BooleanField(default=False)
    # Where the text came from: ``server`` (the inline runner or the sidecar
    # container) or ``client`` (an enrolled device). ``worker_name`` is the
    # device's display name after the fact; ``transcript_path`` is the canonical
    # sidecar on the data disk. Neither is a client-supplied value.
    source = CharField(8, default="server")
    worker_name = CharField(64, null=True)
    transcript_path = CharField(4096, null=True)
    user = ForeignKeyField(User, null=True, backref="+", on_delete="SET NULL")
    queued_at = DateTimeField(null=True)
    started_at = DateTimeField(null=True)
    finished_at = DateTimeField(null=True)
    updated = DateTimeField(default=now)

    class Meta:
        indexes = ((("status",), False),)


class PodcastTranscriptSegment(_Model):
    """One timed line of a transcript. ``search_text`` is the casefolded,
    accent-folded copy of ``text`` computed once in Python at insert, so a search
    is one indexed ``contains`` and never a full table scan."""

    id = AutoField()
    transcript = ForeignKeyField(
        PodcastTranscript,
        backref="segments",
        column_name="transcript_id",
        on_delete="CASCADE",
    )
    idx = IntegerField()
    start_ms = IntegerField()
    end_ms = IntegerField()
    text = TextField()
    search_text = TextField()

    class Meta:
        indexes = ((("transcript", "idx"), True), (("transcript", "start_ms"), False))


class TranscribeWorker(_Model):
    """A device allowed to claim transcripts (``neezer/transcribe``).

    ``token`` is the device's credential, encrypted at rest like every other
    capability here; it is never returned by a read and never logged. A worker
    is ``server`` (the sidecar container) or ``client`` (a person's machine);
    revoking stamps ``revoked`` and every later claim or heartbeat answers 403.
    """

    id = PrimaryKeyField()
    name = CharField(64)
    kind = CharField(8)  # server|client
    token = TextField()
    scopes = CharField(32, default="transcribe")
    created = DateTimeField(default=now)
    last_seen = DateTimeField(null=True)
    enabled = BooleanField(default=True)
    revoked = DateTimeField(null=True)


class PodcastTranscriptLease(_Model):
    """The right to work one transcript, held by an external worker.

    The row is per episode: it carries who holds it, when it expires, and how
    many attempts it took, so an expired lease is requeued (three times, then
    ``error lease_lost``) without touching the text already stored. Only the
    SHA-256 of the token is kept — the server compares a hash, it never needs
    the token itself.
    """

    episode = ForeignKeyField(
        PodcastTranscript,
        primary_key=True,
        backref="+",
        column_name="episode_id",
        on_delete="CASCADE",
    )
    worker = ForeignKeyField(TranscribeWorker, backref="leases", on_delete="CASCADE")
    lease_token_hash = CharField(64)
    acquired_at = DateTimeField(default=now)
    expires_at = DateTimeField()
    heartbeat_at = DateTimeField(default=now)
    chunk_start_ms = IntegerField(default=0)
    attempts = IntegerField(default=0)
    last_error = CharField(200, null=True)

    class Meta:
        indexes = ((("expires_at",), False), (("worker",), False))


class PodcastProgress(_Model):
    """Per-user playback position of a podcast episode, so an episode resumes
    where that user left it on ANY device. ``finished`` marks a fully-heard
    episode (the position is kept for reference but no resume is offered)."""

    user = ForeignKeyField(User, backref="+")
    episode = ForeignKeyField(PodcastEpisode, backref="progresses")
    position = IntegerField(default=0)  # seconds
    duration = IntegerField(default=0)  # seconds, as known at save time
    finished = BooleanField(default=False)
    updated = DateTimeField(default=now)

    class Meta:
        primary_key = CompositeKey("user", "episode")


class PodcastMarker(_Model):
    """A user-placed bookmark inside a podcast episode (a position + label)."""

    id = PrimaryKeyField()
    user = ForeignKeyField(User, backref="+")
    episode = ForeignKeyField(PodcastEpisode, backref="markers")
    position = IntegerField()  # seconds
    label = CharField(256, null=True)
    created = DateTimeField(default=now)

    def responsize(self):
        return {
            "id": str(self.id),
            "episode_id": str(self.episode_id),
            "position": self.position,
            "label": self.label or "",
            "created": self.created.isoformat(),
        }


class RemoteLink(_Model):
    """A link that lets whoever holds it drive one of its owner's players.

    The row is the capability's identity, never the capability itself: the
    token handed out is ``id`` plus an HMAC of it under the app's secret key
    (see neezer/webui/remote.py), so a copy of this table opens nothing.
    ``device`` is the player being driven — the device the owner made the link
    on — and ``level`` what the holder may do with it (queue / read / full /
    admin). A link ends when it is revoked (the owner's "cut") or expires; the
    sessions it opened end with it, on their very next request.
    """

    id = CharField(24, primary_key=True)
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    level = CharField(8)
    device = CharField(40)
    device_name = CharField(64, null=True)
    label = CharField(64, null=True)
    created = DateTimeField(default=now)
    expires = DateTimeField(null=True)
    revoked = DateTimeField(null=True)
    last_used = DateTimeField(null=True)

    class Meta:
        table_name = "remote_link"


class PlayerDevice(_Model):
    """A player of an account: the browser on the PC, the phone's app.

    What the « Appareils » list names (neezer/webui/devices.py): ``device`` is
    the random id each app keeps for itself, ``label`` what it calls itself
    ("Windows · Chrome"), ``name`` what its owner chose instead. Whether it is
    awake and what it plays is live state, in memory only. The key is
    a digest of (user, device), so an upsert needs no engine-specific
    statement."""

    id = CharField(64, primary_key=True)
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    device = CharField(40)
    name = CharField(64, null=True)
    label = CharField(64)
    kind = CharField(8)
    seen = DateTimeField(default=now)

    class Meta:
        table_name = "player_device"


class CastLink(_Model):
    """« Diffuser »: a link that MAKES a player of whatever opens it.

    The reverse of ``RemoteLink``: the holder gets no session and no library,
    only what is being played on it (neezer/webui/cast.py). The row is the
    capability's identity, never the capability: the token is ``id`` plus an
    HMAC of it under the app's secret key, so a copy of this table opens
    nothing. ``view`` is what the screen shows, ``quality`` what it is sent."""

    id = CharField(24, primary_key=True)
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    name = CharField(64, null=True)
    view = CharField(12)
    quality = CharField(12)
    created = DateTimeField(default=now)
    expires = DateTimeField(null=True)
    revoked = DateTimeField(null=True)
    last_used = DateTimeField(null=True)

    class Meta:
        table_name = "cast_link"


class SoundPreset(_Model):
    """One equalizer preset of an account (neezer/webui/soundpresets.py).

    ``id`` is the device's own (unique within one account), ``at`` the client's
    clock in ms at the last change (the last write wins), ``data`` the settings
    in JSON. ``gone``: deleted, kept so that another device does not bring the
    preset back.
    """

    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    id = CharField(40)
    name = CharField(80)
    at = BigIntegerField()
    gone = BooleanField(default=False)
    fav = BooleanField(default=False)
    data = TextField()

    class Meta:
        table_name = "sound_preset"
        primary_key = CompositeKey("user", "id")


class ServiceLink(_Model):
    """A user's own account on another streaming service, for exporting
    playlists to it (neezer/services, neezer/webui/services.py).

    ``data`` is the credential (OAuth tokens, or the browser headers YouTube
    Music takes), ENCRYPTED with the server secret like ``User.password_clear``:
    a copy of the table is a copy of nobody's account. ``account`` is only the
    name the service gave the account, to show which one is linked.
    """

    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    service = CharField(16)
    account = CharField(128, null=True)
    data = TextField()
    updated = DateTimeField(default=now)

    class Meta:
        table_name = "service_link"
        primary_key = CompositeKey("user", "service")


class TrackSource(_Model):
    """One provider's record of a track: which provider can deliver which
    ``ref`` (see neezer/sources.py). ``deezer_id`` / ``youtube_id`` stay on
    the track and are written alongside. ``unavailable`` is a verdict about
    THIS source only, set from a provider's answer, never from a failure."""

    track = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    provider = CharField(16)
    ref = CharField(128)
    quality = IntegerField(null=True)
    fmt = CharField(8, null=True)
    bitrate = IntegerField(null=True)
    added = DateTimeField(default=now)
    seen = DateTimeField(null=True)
    unavailable = DateTimeField(null=True)

    class Meta:
        table_name = "track_source"
        primary_key = CompositeKey("provider", "ref")


class EntityRef(_Model):
    """A provider's id for an album, artist, playlist or show, and the UUID of
    the row it maps to. No foreign key: an orphan is harmless."""

    kind = CharField(8)
    provider = CharField(16)
    ref = CharField(128)
    entity = UUIDField()

    class Meta:
        table_name = "entity_ref"
        primary_key = CompositeKey("kind", "provider", "ref")


class ProviderAccount(_Model):
    """A provider's credentials (``user`` null: the server's own account).
    ``secret`` is never returned by the API, logged or written to a sidecar."""

    id = PrimaryKeyField()
    provider = CharField(16)
    user = ForeignKeyField(User, null=True, backref="+", on_delete="CASCADE")
    label = CharField(64, null=True)
    secret = TextField(null=True)
    # How it was signed in (``server``: the server's ARL, encrypted in this
    # row's secret; ``arl``, ``browser``, ``headers``…).
    mode = CharField(16, null=True)
    # JSON: what is imported from the account automatically (lot P2), and how
    # the last import went. Never a secret.
    options = TextField(null=True)
    status = CharField(12)
    checked = DateTimeField(null=True)
    created = DateTimeField(default=now)

    class Meta:
        table_name = "provider_account"


class UserGroup(_Model):
    """A group of people the admin names ("Proches"), to lend an account to
    several of them at once (plan multi-provider §15)."""

    id = PrimaryKeyField()
    name = CharField(64, unique=True)
    created = DateTimeField(default=now)

    class Meta:
        table_name = "user_group"


class UserGroupMember(_Model):
    group = ForeignKeyField(UserGroup, backref="+", on_delete="CASCADE")
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")

    class Meta:
        table_name = "user_group_member"
        primary_key = CompositeKey("group", "user")


class ProviderGrant(_Model):
    """Who may use an account (``account``: its id as text; "" is the
    provider's anonymous use) for a feature (``*``: the whole account, which a
    row naming a feature overrides). ``subject``: ``all``, ``g:<group id>`` or
    ``u:<user id>``. Read through neezer/access.py, never directly."""

    provider = CharField(16)
    account = CharField(36)
    feature = CharField(16)
    subject = CharField(40)

    class Meta:
        table_name = "provider_grant"
        primary_key = CompositeKey("provider", "account", "feature", "subject")


class LibraryItem(_Model):
    """An item of an account's library (a favourite artist, a playlist…) as
    seen by the import (lot P2): each is imported ONCE — after that the local
    library is the one that counts, so a star removed here stays removed — and
    one its holder unticked (``excluded``) is never imported. ``account`` is
    the ``provider_account`` id as text; the rows go with the account."""

    account = CharField(36)
    kind = CharField(12)
    ref = CharField(64)
    excluded = BooleanField(default=False)

    class Meta:
        table_name = "library_item"
        primary_key = CompositeKey("account", "kind", "ref")


# -- recommendations and releases (neezer/discover.py, neezer/releases.py)
#
# What a provider says about artists is kept under the provider's own refs, not
# as Artist rows: the library prunes an artist with no track, and a related
# artist nobody has a track of would be pruned the next scan.


class ArtistWatch(_Model):
    """An artist whose releases the background job checks (a favourite, or an
    artist very close to one), and when it last asked."""

    provider = CharField(16)
    ref = CharField(128)
    name = CharField(255)
    picture = CharField(512, null=True)
    checked = DateTimeField(null=True)
    linked = DateTimeField(null=True)
    added = DateTimeField(default=now)

    class Meta:
        table_name = "artist_watch"
        primary_key = CompositeKey("provider", "ref")


class ArtistRelease(_Model):
    """A release a watched artist put out, as its provider lists it."""

    provider = CharField(16)
    ref = CharField(128)
    artist_ref = CharField(128)
    artist_name = CharField(255)
    title = CharField(255)
    cover = CharField(512, null=True)
    kind = CharField(12, null=True)
    released = CharField(10, null=True)
    nb_tracks = IntegerField(null=True)
    # The release's titles (JSON list, ``releases.release_tracks``), fetched
    # once by the watcher when it finds the release, so the home can list new
    # TITLES from the database alone. NULL: not fetched (yet).
    tracks = TextField(null=True)
    found = DateTimeField(default=now)

    class Meta:
        table_name = "artist_release"
        primary_key = CompositeKey("provider", "ref")


class ArtistLink(_Model):
    """``other`` is listed by the provider as close to ``artist``."""

    provider = CharField(16)
    artist_ref = CharField(128)
    other_ref = CharField(128)
    other_name = CharField(255)
    other_picture = CharField(512, null=True)
    score = FloatField()
    pos = IntegerField()
    fetched = DateTimeField(default=now)
    #: How many fans the provider counts for ``other`` (None: not told).
    fans = IntegerField(null=True)
    #: Who listed it: None for the provider itself, else the open service the
    #: name came from, found again on the provider (``neezer/openartists.py``).
    source = CharField(16, null=True)

    class Meta:
        table_name = "artist_link"
        primary_key = CompositeKey("provider", "artist_ref", "other_ref")


class ArtistMatch(_Model):
    """A name or an id looked up on a service (``neezer/openartists.py``):
    ``kind`` "mbid" (MusicBrainz id of an artist name) or "deezer" (the Deezer
    artist of a name), ``value`` None when nothing matched. Trusted 30 days."""

    kind = CharField(16)
    name_key = CharField(191)
    value = CharField(128, null=True)
    fans = IntegerField(null=True)
    checked = DateTimeField(default=now)

    class Meta:
        table_name = "artist_match"
        primary_key = CompositeKey("kind", "name_key")


class ArtistTop(_Model):
    """One of an artist's most played titles on its provider: what discovery
    offers of an artist the library has nothing of."""

    provider = CharField(16)
    ref = CharField(128)
    artist_ref = CharField(128)
    artist_name = CharField(255)
    title = CharField(255)
    album_ref = CharField(128, null=True)
    album_title = CharField(255, null=True)
    cover = CharField(512, null=True)
    duration = IntegerField(default=0)
    pos = IntegerField()
    fetched = DateTimeField(default=now)

    class Meta:
        table_name = "artist_top"
        primary_key = CompositeKey("provider", "ref")


class UserTaste(_Model):
    """A person's discovery level (0 = what they know, 1 = far from it) and
    when they last looked at their releases."""

    user = ForeignKeyField(User, primary_key=True, backref="+", on_delete="CASCADE")
    discovery = FloatField(default=0.35)
    releases_seen = DateTimeField(null=True)
    updated = DateTimeField(null=True)
    # The Flow's starting energy (0 calm .. 1 intense), None for "any".
    energy = FloatField(null=True)

    class Meta:
        table_name = "user_taste"


class ArtistMute(_Model):
    """An artist a person does not want recommended (``provider`` "local" and
    the row's UUID for an artist only the library knows)."""

    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    provider = CharField(16)
    ref = CharField(128)
    created = DateTimeField(default=now)

    class Meta:
        table_name = "artist_mute"
        primary_key = CompositeKey("user", "provider", "ref")


class TrackDislike(_Model):
    """A title a person does not want to hear again: it and the titles that
    sound almost the same leave their Flow, radios and mixes
    (neezer/dislikes.py). What they play themselves is never touched."""

    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    track = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    created = DateTimeField(default=now)

    class Meta:
        table_name = "track_dislike"
        primary_key = CompositeKey("user", "track")


class ListenEvent(_Model):
    """One track change in a person's listening: how long the track played and
    what that says (``outcome`` 1 a listen, 0 neither, -1 a skip). The taste
    profile, the radios and the releases read a person's OWN history from it
    (neezer/listening.py), where ``Track.play_count`` counts everybody."""

    id = AutoField()
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    track = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    at = DateTimeField(default=now)
    listened = IntegerField(default=0)
    outcome = IntegerField(default=0)
    source = CharField(16, null=True)

    class Meta:
        table_name = "listen_event"
        indexes = ((("user", "at"), False), (("user", "track"), False))


class TrackCredit(_Model):
    """One person credited on a track under one role (composer, author,
    producer…), as one source states it (neezer/trackcredits.py). The
    performers live in ``TrackArtist``; this is everybody else on the sleeve,
    kept so the credits panel and a person's own credits page are database
    reads, with Deezer away. ``name_key`` is the folded name a page is asked by.
    """

    id = AutoField()
    track = ForeignKeyField(Track, backref="+", on_delete="CASCADE")
    source = CharField(16)
    role = CharField(40)
    name = CharField(160)
    name_key = CharField(160)
    position = IntegerField(default=0)

    class Meta:
        table_name = "track_credit"
        indexes = ((("track", "source"), False), (("name_key",), False))


class LanDevice(_Model):
    """One device enrolled against this server's LAN key (schema ``20261124``).

    The row's ``id`` is also the credential's 12-byte ``device_id`` (24 hex
    characters, random). ``pubkey`` is the CURRENT Ed25519 key; a renewal rotates
    it and every key the device ever held stays in ``lan_device_key`` with its
    own expiry, so a later revocation can name the ones a peer may still be
    presented. ``not_after`` is when the current credential stops being valid;
    nothing here is ever deleted — revoking stamps ``revoked`` and the row stays
    on the person's screen.
    """

    id = CharField(24, primary_key=True)
    user = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    pubkey = CharField(64, unique=True)
    name = CharField(64)
    platform = CharField(16)
    created = DateTimeField(default=now)
    last_seen = DateTimeField(default=now)
    not_after = DateTimeField()
    revoked = DateTimeField(null=True)

    class Meta:
        table_name = "lan_device"
        indexes = ((("user",), False),)


class LanDeviceKey(_Model):
    """Every Ed25519 key one enrolled device ever presented, with the expiry of
    the credential that named it. The revocation list is built from here: a
    revoked device must be refused by every peer for as long as ANY of its keys
    can still be presented, not only the current one."""

    pubkey = CharField(64, primary_key=True)
    device = ForeignKeyField(LanDevice, backref="+", on_delete="CASCADE")
    not_after = DateTimeField()

    class Meta:
        table_name = "lan_device_key"
        indexes = ((("device",), False),)


class LanFriend(_Model):
    """One trusted friendship: ``owner`` shares with ``friend``.

    One row per direction, deliberately: two friends who share with each other
    each have their own scope, and ``trusted_by`` on a roster is the other
    direction's rows. ``share_all`` means everything the owner has locally;
    otherwise ``lan_friend_playlist`` lists the playlists they may take.
    """

    owner = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    friend = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    share_all = BooleanField(default=False)
    created = DateTimeField(default=now)

    class Meta:
        table_name = "lan_friend"
        primary_key = CompositeKey("owner", "friend")


class LanFriendPlaylist(_Model):
    """One playlist ``owner`` lets ``friend`` fetch (when ``share_all`` is off).
    Deleting the playlist drops the grant; deleting either account does too."""

    owner = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    friend = ForeignKeyField(User, backref="+", on_delete="CASCADE")
    playlist = ForeignKeyField(Playlist, backref="+", on_delete="CASCADE")

    class Meta:
        table_name = "lan_friend_playlist"
        primary_key = CompositeKey("owner", "friend", "playlist")


def get_resource_text(respath):
    return importlib.resources.files(__package__).joinpath(respath).read_text("utf-8")


def list_migrations(provider):
    return (
        e.name
        for e in importlib.resources.files(__package__)
        .joinpath(f"schema/migration/{provider}")
        .iterdir()
    )


def split_sql_script(sql):
    """The statements of a schema script, comment lines dropped.

    The comment lines go BEFORE the split on ";": a ";" inside a comment
    ("…from the path; everything else stays NULL") otherwise cut the comment in
    two, and its second half ran as SQL — a syntax error that failed the
    upgrade of every database old enough to still need that migration. And a
    comment is never skipped as a whole chunk, which would silently drop the
    statement it heads (a CREATE right after a comment)."""
    kept = "\n".join(
        line for line in sql.splitlines() if not line.strip().startswith("--")
    )
    return [s.strip() for s in kept.split(";") if s.strip()]


def execute_sql_resource_script(respath):
    for statement in split_sql_script(get_resource_text(respath)):
        db.execute_sql(statement)


def _database_from_uri(database_uri):
    """Build a peewee Database instance (and its provider name) from a URI.

    Returns ``(database, provider, args)`` without binding the global proxy, so
    the same logic can serve both ``init_database`` and the SQLite->Postgres/
    MySQL migration (which needs two independent connections at once). ``args``
    is the raw connection kwargs dict, needed by the ``.py`` migrations.
    """
    uri = urlparse(database_uri)
    args = parseresult_to_dict(uri)
    if uri.scheme.startswith("mysql"):
        args.setdefault("charset", "utf8mb4")
        args.setdefault("binary_prefix", True)

    if uri.scheme.startswith("mysql"):
        provider = "mysql"
    elif uri.scheme.startswith("postgres"):
        provider = "postgres"
    elif uri.scheme.startswith("sqlite"):
        provider = "sqlite"
        # WAL + relaxed sync make writes (bulk Deezer imports) and concurrent
        # readers (web + prefetch worker) much faster while staying crash-safe.
        args["pragmas"] = {
            "foreign_keys": 1,
            "journal_mode": "wal",
            "synchronous": "normal",
            "cache_size": -16000,  # ~16 MB page cache
            "busy_timeout": 5000,  # wait up to 5s on a locked db instead of erroring
        }
    else:
        raise RuntimeError(f"Unsupported database: {uri.scheme}")

    db_class = schemes.get(uri.scheme)
    return db_class(**args), provider, args


def init_database(database_uri):
    database, provider, args = _database_from_uri(database_uri)
    db.initialize(database)
    db.connect()

    # Check if we should create the tables
    if not db.table_exists("meta"):
        with db.atomic():
            execute_sql_resource_script(f"schema/{provider}.sql")
            Meta.create(key="schema_version", value=SCHEMA_VERSION)

    # Check for schema changes
    version = Meta["schema_version"]
    if version.value < SCHEMA_VERSION:
        args.pop("pragmas", ())
        migrations = sorted(list_migrations(provider))
        for migration in migrations:
            if migration[0] in ("_", "."):
                continue

            date, ext = os.path.splitext(migration)
            if date <= version.value:
                continue

            # The version is recorded after EACH migration, not once at the end
            # of the chain: a failure (or a stop) in migration N+1 used to leave
            # the old version, the next boot replayed 1..N, and the ones older
            # than IDEMPOTENT_SINCE cannot be replayed ("duplicate column
            # name") — the server no longer booted. In the migration's own
            # transaction where the engine has transactional DDL (SQLite,
            # PostgreSQL); MySQL commits each DDL statement on its own, and a
            # ``.py`` migration runs on its own connection: for those the
            # idempotent replay stays the safety net.
            if ext == ".sql":
                with db.atomic():
                    execute_sql_resource_script(
                        f"schema/migration/{provider}/{migration}"
                    )
                    _record_schema_version(date)
            elif ext == ".py":
                m = importlib.import_module(
                    f".schema.migration.{provider}.{date}", __package__
                )
                m.apply(args.copy())
                _record_schema_version(date)

        _record_schema_version(SCHEMA_VERSION)

    _repair_skipped_migrations(provider, args)
    _warn_interrupted_copy()


def open_read_only(database_uri):
    """Bind the models to an existing database whose every write the ENGINE refuses:
    for a tool run beside the server. No table created, no migration run."""
    database, provider, args = _database_from_uri(database_uri)
    args.pop("pragmas", None)
    name = args.pop("database")
    if provider == "sqlite":
        if not os.path.isfile(name):  # connecting would create it
            raise RuntimeError(f"no database at {name}")
        args["pragmas"] = {"query_only": 1, "busy_timeout": 5000}
    elif provider == "postgres":
        asked = "-c default_transaction_read_only=on"
        args["options"] = f"{args.get('options', '')} {asked}".strip()
    else:
        args["init_command"] = "SET SESSION TRANSACTION READ ONLY"
    database.init(name, **args)
    db.initialize(database)
    db.connect()
    found = Meta["schema_version"].value if db.table_exists("meta") else "none"
    if found != SCHEMA_VERSION:
        release_database()
        raise RuntimeError(
            f"the database's schema is {found}, this version's is {SCHEMA_VERSION}: start the server first"
        )


def _record_schema_version(value):
    Meta.update(value=value).where(Meta.key == "schema_version").execute()


# Every migration from this date on is idempotent (tests/test_schema.py), so a
# migration a database skipped can still be applied late.
IDEMPOTENT_SINCE = "20260808"
# The ones that change data rather than shape run late only when the column they
# fill was missing too: the database never went through them.
DATA_MIGRATIONS = {
    "20261029": ("podcast_channel", "auto_archive"),
    # Markers in milliseconds divided by 1000. Its column is never missing on
    # its own, so the repair never replays it: a later marker placed past an
    # episode's (too short) declared duration must not be divided.
    "20261220": ("podcast_marker", "position"),
}


def _missing_columns():
    """``(table, column)`` the models expect and the database lacks."""
    models = _migration_order()
    if isinstance(db.obj, SqliteDatabase):
        have = {}
        for model in models:
            table = model._meta.table_name
            cols = {c.name for c in db.get_columns(table)}
            if cols:
                have[table] = cols
    else:
        # One query for the whole schema: one per table cost 270 ms of boot on
        # PostgreSQL.
        where = "current_schema()" if isinstance(db.obj, PostgresqlDatabase) else "DATABASE()"
        have = {}
        for table, column in db.execute_sql(
            "SELECT table_name, column_name FROM information_schema.columns "
            f"WHERE table_schema = {where}"  # nosec B608 - a fixed function name
        ):
            have.setdefault(table.lower(), set()).add(column.lower())
    missing = []
    for model in models:
        table = model._meta.table_name
        if table not in have:
            missing.append((table, None))
            continue
        missing.extend(
            (table, f.column_name)
            for f in model._meta.sorted_fields
            if f.column_name.lower() not in have[table]
        )
    return missing


def _repair_skipped_migrations(provider, args):
    """A migration is applied once, when the stored version is older than its
    date. A database that a build from another branch moved past a migration
    merged later never gets it (P2's ``provider_account.options`` went missing
    that way, and every account page answered 500). The shape the models expect
    is checked at each boot, and the idempotent migrations run again if any part
    of it is absent."""
    missing = _missing_columns()
    if not missing:
        return
    logger.warning("database schema incomplete, applying skipped migrations: %s", missing)
    args.pop("pragmas", ())
    for migration in sorted(list_migrations(provider)):
        if migration[0] in ("_", "."):
            continue
        date, ext = os.path.splitext(migration)
        if date < IDEMPOTENT_SINCE:
            continue
        if date in DATA_MIGRATIONS and DATA_MIGRATIONS[date] not in missing:
            continue
        if ext == ".sql":
            with db.atomic():
                execute_sql_resource_script(f"schema/migration/{provider}/{migration}")
        elif ext == ".py":
            m = importlib.import_module(f".schema.migration.{provider}.{date}", __package__)
            m.apply(args.copy())
    still = _missing_columns()
    if still:
        logger.error("database schema still incomplete after the repair: %s", still)


def release_database():
    if db.obj is not None:
        db.close()
    db.initialize(None)


# Models in foreign-key-safe insertion order (parents before children). ``meta``
# is intentionally excluded: the destination already holds the correct
# schema_version after ``init_database`` runs its create/migrate step.
def _migration_order():
    return [
        Folder,
        Artist,
        Album,
        Track,
        TrackAnalysis,  # after Track: it references it
        TrackArtist,  # after Track and Artist: it references both
        GenreTag,
        GenreParent,
        GenreAlias,
        TrackTag,  # after Track and GenreTag: it references both
        GenreModel,
        User,
        Invite,
        AuditLog,
        ClientPrefs,
        StarredFolder,
        StarredArtist,
        StarredAlbum,
        StarredTrack,
        RatingFolder,
        RatingTrack,
        ChatMessage,
        Playlist,
        StarredPlaylist,  # after Playlist and User
        PlaylistTrack,
        PlaylistMark,  # after Playlist, User and Track: it references them
        PlaylistShare,  # after Playlist and User: it references both
        TrackShare,  # after Track and User: it references both
        PlaylistMember,  # after Playlist and User: it references both
        PlaylistFolder,  # after User
        PlaylistPlacement,  # after Playlist, User and PlaylistFolder
        TrackNeighbor,  # after Track
        Discovery,
        TrackEnrichment,  # after Track
        RadioStation,
        PodcastChannel,
        PodcastEpisode,
        PodcastChapter,  # after PodcastEpisode
        PodcastChapterScan,  # after PodcastEpisode
        PodcastTranscript,  # after PodcastEpisode and User
        PodcastTranscriptSegment,  # after PodcastTranscript
        TranscribeWorker,
        PodcastTranscriptLease,  # after PodcastTranscript and TranscribeWorker
        PodcastProgress,
        PodcastMarker,
        RemoteLink,  # after User: it references it
        PlayerDevice,  # after User: it references it
        CastLink,  # after User: it references it
        SoundPreset,  # after User
        ServiceLink,  # after User: it references it
        TrackSource,  # after Track
        EntityRef,
        ProviderAccount,  # after User
        UserGroup,
        UserGroupMember,  # after UserGroup and User
        ProviderGrant,
        LibraryItem,
        ArtistWatch,
        ArtistRelease,
        ArtistLink,
        ArtistTop,
        ArtistMatch,
        UserTaste,  # after User
        ArtistMute,  # after User
        ListenEvent,  # after User and Track
        TrackCredit,  # after Track
        LanDevice,  # after User
        LanDeviceKey,  # after LanDevice
        LanFriend,  # after User
        LanFriendPlaylist,  # after LanFriend's two accounts and Playlist
        TrackDislike,  # after User and Track
    ]


def _reset_postgres_sequences():
    """After copying rows with explicit ids, advance Postgres identity columns
    so future inserts don't collide: every table whose key is generated by the
    database (``folder``, ``genre_tag``, ``listen_event``…)."""
    if not isinstance(db.obj, PostgresqlDatabase):
        return
    for model in _migration_order():
        pk = model._meta.primary_key
        if not isinstance(pk, AutoField):
            continue
        seq = db.execute_sql(
            "SELECT pg_get_serial_sequence(%s, %s)",
            ('"' + model._meta.table_name + '"', pk.column_name),
        ).fetchone()[0]
        if seq is None:
            continue
        top = model.select(fn.MAX(pk)).scalar() or 1
        db.execute_sql("SELECT setval(%s, %s)", (seq, top))


# Where a copy into this database stands, in ``meta``. Written "running"
# before the first row and "done" after the last one: each table is committed
# on its own, so without it a copy that stopped half-way looked like a
# finished one to the next run ("there are users"), which then booted on the
# partial database and let the entrypoint rename the SQLite file away.
COPY_STATE_KEY = "db_copy"
COPY_RUNNING = "running"
COPY_DONE = "done"
# ``meta`` rows that belong to the destination's own life, never copied: its
# schema_version (its own ``init_database`` wrote the right one) and the marker.
_META_NOT_COPIED = frozenset(("schema_version", COPY_STATE_KEY))


def _meta_put(key, value):
    """Set one ``meta`` row. Read-then-write, not "update, insert if no row
    changed": MySQL reports 0 changed rows for an identical value."""
    if Meta.get_or_none(Meta.key == key) is None:
        Meta.create(key=key, value=value)
    else:
        Meta.update(value=value).where(Meta.key == key).execute()


def _copy_state():
    row = Meta.get_or_none(Meta.key == COPY_STATE_KEY)
    return row.value if row is not None else None


def _warn_interrupted_copy():
    if _copy_state() == COPY_RUNNING:
        logger.error(
            "this database holds a copy that did not finish (meta %s=%s): run "
            "'neezer-cli db migrate-to' again from the source database, it "
            "redoes the copy",
            COPY_STATE_KEY,
            COPY_RUNNING,
        )


def _empty_copied_tables():
    """Remove what an interrupted copy left, children before parents."""
    # The two references that go against the copy order, and a folder's parent.
    Track.update(owner=None).where(Track.owner.is_null(False)).execute()
    User.update(last_play=None).where(User.last_play.is_null(False)).execute()
    Folder.update(parent=None).where(Folder.parent.is_null(False)).execute()
    for model in reversed(_migration_order()):
        model.delete().execute()


def _copy_meta(source_db):
    """The source's ``meta`` rows: the server secrets (every copied
    ``password_clear``, ARL and worker token is sealed with them), every value
    set in Réglages, the one-time flags and cursors that describe the copied
    rows. The source wins over a value the destination already holds — the
    copied rows were written under the source's; a key only the destination
    has is left alone."""
    with source_db.bind_ctx([Meta]):
        rows = [(m.key, m.value) for m in Meta.select()]
    with db.atomic():
        for key, value in rows:
            if key not in _META_NOT_COPIED:
                _meta_put(key, value)


def migrate_database(
    source_uri, dest_uri, *, progress=None, batch_size=200, skip_if_populated=False
):
    """Copy all data from one database to another (e.g. SQLite -> Postgres).

    The source is first brought to the current schema, as a boot on it would
    (a new image and a new DATABASE_URI often arrive together). The destination
    schema is created/migrated to the current version; the copy then refuses to
    run unless the destination is still empty, so it is safe to invoke
    unconditionally. A destination that holds an INTERRUPTED copy (see
    ``COPY_STATE_KEY``) is emptied and copied again, whatever
    ``skip_if_populated`` says. ``progress`` is an optional callable
    ``(table_name, row_count)`` invoked once per table. With
    ``skip_if_populated`` a non-empty destination returns ``None`` instead of
    raising (handy for an idempotent boot-time migration). Otherwise returns a
    dict of ``{table_name: rows_copied}`` (the model tables; ``meta`` travels
    too and is not listed).
    """
    if urlparse(source_uri).geturl() == urlparse(dest_uri).geturl():
        raise RuntimeError("source and destination databases are identical")

    source_db, source_provider, source_args = _database_from_uri(source_uri)
    source_file = source_args.get("database")
    if (
        source_provider == "sqlite"
        and source_file
        and source_file != ":memory:"
        and not os.path.exists(source_file)
    ):
        # Connecting would CREATE it, and an empty source "copies" nothing.
        raise RuntimeError(f"source database not found: {source_file}")
    init_database(source_uri)
    release_database()
    source_db.connect()

    # Bind the global proxy (and therefore every model) to the destination and
    # ensure its schema exists. Reads from the source name ``source_db``.
    init_database(dest_uri)

    try:
        interrupted = _copy_state() == COPY_RUNNING
        if not interrupted and (User.select().count() or Folder.select().count()):
            if skip_if_populated:
                return None
            raise RuntimeError(
                "destination database already contains data; refusing to "
                "overwrite it (drop it first to re-run the migration)"
            )
        if interrupted:
            logger.warning(
                "the destination holds an interrupted copy: emptying it and "
                "copying again"
            )
            with db.atomic():
                _empty_copied_tables()
        _meta_put(COPY_STATE_KEY, COPY_RUNNING)

        copied = {}
        # ``track.owner`` points at ``user``, which is copied later: the rows go
        # in without it and get it back once the users are there (the foreign
        # key refused the row, and with it the whole copy, for any library
        # holding one private upload).
        owners = {}
        for model in _migration_order():
            table = model._meta.table_name
            query = model.select()
            # Self-referential FK: insert parents (lower ids) first.
            if model is Folder:
                query = query.order_by(Folder.id)
            count = 0
            with db.atomic():
                # Streamed: a table is never held whole in memory (the
                # transcript segments alone are over a million rows).
                for batch in chunked(query.bind(source_db).iterator(), batch_size):
                    rows = [dict(inst.__data__) for inst in batch]
                    if model is Track:
                        for row in rows:
                            if row.get("owner") is not None:
                                owners.setdefault(row["owner"], []).append(row["id"])
                                row["owner"] = None
                    model.insert_many(rows).execute()
                    count += len(rows)
                if model is User:
                    for owner, track_ids in owners.items():
                        for ids in chunked(track_ids, batch_size):
                            Track.update(owner=owner).where(
                                Track.id.in_(ids)
                            ).execute()
            copied[table] = count
            if progress:
                progress(table, count)

        _reset_postgres_sequences()
        _copy_meta(source_db)
        # Last: only now is this database a complete copy.
        _meta_put(COPY_STATE_KEY, COPY_DONE)
        return copied
    finally:
        source_db.close()


def open_connection(reuse=False):
    return db.connect(reuse)


def close_connection():
    db.close()
