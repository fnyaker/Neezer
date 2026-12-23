# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2023 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

from datetime import timedelta
from flask import request
from peewee import fn, JOIN

from ..db import (
    Folder,
    Artist,
    Album,
    Track,
    StarredFolder,
    StarredArtist,
    StarredAlbum,
    StarredTrack,
    RatingFolder,
    User,
)
from ..db import now, random, rows_by_id

from ..numparse import read_int
from . import api_routing, get_root_folder
from .exceptions import GenericError

# Client-supplied list sizes are clamped: `getRandomSongs?size=1000000000`
# turned one request into a full-library dump (LIMIT 1000000000). 500 is well
# above what any real client asks for.
MAX_LIST_SIZE = 500
MAX_OFFSET = 10**6


def _bounded(value, default, maximum=MAX_LIST_SIZE):
    """Clamp a client-supplied size/offset; non-numeric input still raises
    ValueError, which the blueprint turns into a Subsonic error as before."""
    return read_int(value or default, 0, maximum)


def _primed_stars(query):
    """The starred titles of ``query``, with all a listing reads per title.

    getStarred(2) serializes every favourite the user has — thousands of rows
    for a heavy user — so nothing may be looked up per row (4 000 favourites and
    500 albums: 22 548 statements before).
    """
    ids = [row[0] for row in query.tuples()]
    rows = Track.read_list(Track.select().where(Track.id.in_(query)), request.user)
    rows = {track.id: track for track in rows}
    return [rows[i] for i in ids if i in rows]


def _starred_rows(model, query):
    """The rows a query of stars points at, in the query's own order."""
    ids = [star.starred_id for star in query]
    rows = rows_by_id(model, ids)
    return [rows[i] for i in ids if i in rows]


@api_routing("/getRandomSongs")
def rand_songs():
    size = request.values.get("size", "10")
    genre, fromYear, toYear, musicFolderId = map(
        request.values.get, ("genre", "fromYear", "toYear", "musicFolderId")
    )

    size = _bounded(size, 10)
    fromYear = read_int(fromYear) if fromYear else None
    toYear = read_int(toYear) if toYear else None
    root = get_root_folder(musicFolderId)

    query = Track.visible(Track.select(), request.user)
    if fromYear:
        query = query.where(Track.year >= fromYear)
    if toYear:
        query = query.where(Track.year <= toYear)
    if genre:
        query = query.where(Track.genre == genre)
    if root:
        query = query.where(Track.root_folder == root)

    return request.formatter(
        "randomSongs",
        {
            "song": [
                t.as_subsonic_child(request.user, request.client)
                for t in Track.read_list(
                    query.order_by(random()).limit(size), request.user
                )
            ]
        },
    )


@api_routing("/getAlbumList")
def album_list():
    ltype = request.values["type"]

    size, offset, mfid = map(request.values.get, ("size", "offset", "musicFolderId"))
    size = _bounded(size, 10)
    offset = _bounded(offset, 0, MAX_OFFSET)
    root = get_root_folder(mfid)

    query = Folder.select().join(Track, on=Track.folder).switch().group_by(Folder.id)
    if root is not None:
        query = query.where(Track.root_folder == root)

    if ltype == "random":
        return request.formatter(
            "albumList",
            {
                "album": [
                    f.as_subsonic_child(request.user)
                    for f in Folder.prime_subsonic(
                        query.order_by(random()).limit(size), request.user
                    )
                ]
            },
        )
    elif ltype == "newest":
        query = query.order_by(Folder.created.desc())
    elif ltype == "highest":
        query = query.join(RatingFolder, JOIN.LEFT_OUTER).order_by(
            fn.avg(RatingFolder.rating).desc()
        )
    elif ltype == "frequent":
        query = query.order_by(fn.avg(Track.play_count).desc())
    elif ltype == "recent":
        query = query.where(Track.last_play.is_null(False)).order_by(
            fn.max(Track.last_play).desc()
        )
    elif ltype == "starred":
        query = query.join(StarredFolder).where(StarredFolder.user == request.user)
    elif ltype == "alphabeticalByName":
        query = query.order_by(Folder.name)
    elif ltype == "alphabeticalByArtist":
        parent = Folder.alias()
        query = (
            query.join(parent)
            .group_by_extend(parent.id)
            .order_by(parent.name, Folder.name)
        )
    elif ltype == "byYear":
        startyear = read_int(request.values["fromYear"])
        endyear = read_int(request.values["toYear"])
        query = query.where(
            Track.year.between(min(startyear, endyear), max(startyear, endyear))
        )
        order = fn.min(Track.year)
        if endyear < startyear:
            order = order.desc()
        query = query.order_by(order)
    elif ltype == "byGenre":
        genre = request.values["genre"]
        query = query.where(Track.genre == genre)
    else:
        raise GenericError("Unknown search type")

    return request.formatter(
        "albumList",
        {
            "album": [
                f.as_subsonic_child(request.user)
                for f in Folder.prime_subsonic(
                    query.limit(size).offset(offset), request.user
                )
            ]
        },
    )


@api_routing("/getAlbumList2")
def album_list_id3():
    ltype = request.values["type"]

    size, offset, mfid = map(request.values.get, ("size", "offset", "musicFolderId"))
    size = _bounded(size, 10)
    offset = _bounded(offset, 0, MAX_OFFSET)
    root = get_root_folder(mfid)

    query = Album.select().join(Track).group_by(Album.id)
    clause = Track.visible_clause(request.user)
    if clause is not None:
        query = query.where(clause)
    if root is not None:
        query = query.where(Track.root_folder == root)

    if ltype == "random":
        return request.formatter(
            "albumList2",
            {
                "album": [
                    a.as_subsonic_album(request.user)
                    for a in Album.prime_subsonic(
                        query.order_by(random()).limit(size), request.user
                    )
                ]
            },
        )
    elif ltype == "newest":
        query = query.order_by(fn.min(Track.created).desc())
    elif ltype == "frequent":
        query = query.order_by(fn.avg(Track.play_count).desc())
    elif ltype == "recent":
        query = query.where(Track.last_play.is_null(False)).order_by(
            fn.max(Track.last_play).desc()
        )
    elif ltype == "starred":
        query = (
            query.switch().join(StarredAlbum).where(StarredAlbum.user == request.user)
        )
    elif ltype == "alphabeticalByName":
        query = query.order_by(Album.name)
    elif ltype == "alphabeticalByArtist":
        query = (
            query.switch()
            .join(Artist)
            .group_by_extend(Artist.id)
            .order_by(Artist.name, Album.name)
        )
    elif ltype == "byYear":
        startyear = read_int(request.values["fromYear"])
        endyear = read_int(request.values["toYear"])
        query = query.having(
            fn.min(Track.year).between(min(startyear, endyear), max(startyear, endyear))
        )
        order = fn.min(Track.year)
        if endyear < startyear:
            order = order.desc()
        query = query.order_by(order)
    elif ltype == "byGenre":
        genre = request.values["genre"]
        query = query.where(Track.genre == genre)
    else:
        raise GenericError("Unknown search type")

    return request.formatter(
        "albumList2",
        {
            "album": [
                a.as_subsonic_album(request.user)
                for a in Album.prime_subsonic(
                    query.limit(size).offset(offset), request.user
                )
            ]
        },
    )


@api_routing("/getSongsByGenre")
def songs_by_genre():
    genre = request.values["genre"]

    count, offset, mfid = map(request.values.get, ("count", "offset", "musicFolderId"))
    count = _bounded(count, 10)
    offset = _bounded(offset, 0, MAX_OFFSET)
    root = get_root_folder(mfid)

    query = Track.visible(Track.select().where(Track.genre == genre), request.user)
    if root is not None:
        query = query.where(Track.root_folder == root)
    return request.formatter(
        "songsByGenre",
        {
            "song": [
                t.as_subsonic_child(request.user, request.client)
                for t in Track.read_list(
                    query.limit(count).offset(offset), request.user
                )
            ]
        },
    )


@api_routing("/getNowPlaying")
def now_playing():
    query = User.select().where(
        User.last_play.is_null(False),
        User.last_play_date > now() - timedelta(minutes=3),
    )

    return request.formatter(
        "nowPlaying",
        {
            "entry": [
                {
                    **u.last_play.as_subsonic_child(request.user, request.client),
                    "username": u.name,
                    # An xs:int in the Subsonic schema (it went out as "0.0").
                    "minutesAgo": (now() - u.last_play_date).seconds // 60,
                    "playerId": 0,
                }
                for u in query
                # Somebody else's private upload is not shown (stream and
                # search already refuse it).
                if u.last_play.readable_by(request.user)
            ]
        },
    )


@api_routing("/getStarred")
def get_starred():
    mfid = request.values.get("musicFolderId")
    root = get_root_folder(mfid)

    folders = (
        StarredFolder.select(StarredFolder.starred)
        .join(Folder)
        .join(Track, on=Track.folder)
        .where(StarredFolder.user == request.user)
        # Both: PostgreSQL refuses to select the star's own key otherwise.
        .group_by(Folder.id, StarredFolder.starred)
    )
    if root is not None:
        folders = folders.where(Folder.path.startswith(root.path))

    arq = folders.having(fn.count(Track.id) == 0)
    alq = folders.having(fn.count(Track.id) > 0)
    trq = (
        StarredTrack.select(StarredTrack.starred)
        .join(Track)
        .where(StarredTrack.user == request.user)
    )

    if root is not None:
        trq = trq.where(Track.root_folder == root)

    return request.formatter(
        "starred",
        {
            "artist": [
                f.as_subsonic_artist(request.user)
                for f in Folder.prime_subsonic(
                    _starred_rows(Folder, arq), request.user, children=False
                )
            ],
            "album": [
                f.as_subsonic_child(request.user)
                for f in Folder.prime_subsonic(_starred_rows(Folder, alq), request.user)
            ],
            "song": [
                t.as_subsonic_child(request.user, request.client)
                for t in _primed_stars(trq)
            ],
        },
    )


@api_routing("/getStarred2")
def get_starred_id3():
    mfid = request.values.get("musicFolderId")
    root = get_root_folder(mfid)

    arq = (
        StarredArtist.select(StarredArtist.starred)
        .join(Artist)
        .where(StarredArtist.user == request.user)
    )
    alq = (
        StarredAlbum.select(StarredAlbum.starred)
        .join(Album)
        .where(StarredAlbum.user == request.user)
    )
    trq = (
        StarredTrack.select(StarredTrack.starred)
        .join(Track)
        .where(StarredTrack.user == request.user)
    )

    if root is not None:
        # distinct(): one row per star, not one per track of the artist/album.
        arq = arq.join(Track).where(Track.root_folder == root).distinct()
        alq = alq.join(Track).where(Track.root_folder == root).distinct()
        trq = trq.where(Track.root_folder == root)

    return request.formatter(
        "starred2",
        {
            "artist": [
                a.as_subsonic_artist(request.user)
                for a in Artist.prime_subsonic(
                    _starred_rows(Artist, arq), request.user
                )
            ],
            "album": [
                a.as_subsonic_album(request.user)
                for a in Album.prime_subsonic(_starred_rows(Album, alq), request.user)
            ],
            "song": [
                t.as_subsonic_child(request.user, request.client)
                for t in _primed_stars(trq)
            ],
        },
    )
