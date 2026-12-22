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
from ..db import now, random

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
    """Starred-track rows with their tracks' credits already loaded.

    getStarred(2) serializes every favourite the user has — thousands of rows
    for a heavy user — so the per-track credits lookup has to be batched.
    """
    rows = list(query)
    tracks = [r.starred for r in rows]
    Track.prime_credits(tracks)
    # The caller's star, rating and the average: three statements for the
    # list instead of three per track (40 favourites: 328 -> 211 statements).
    Track.prime_subsonic(tracks, request.user)
    return rows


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
                for t in Track.prime_credits(query.order_by(random()).limit(size))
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
                    for f in query.order_by(random()).limit(size)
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
                for f in query.limit(size).offset(offset)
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
                    for a in query.order_by(random()).limit(size)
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
                for a in query.limit(size).offset(offset)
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
                for t in Track.prime_credits(query.limit(count).offset(offset))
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
        .group_by(Folder)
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
            "artist": [sf.starred.as_subsonic_artist(request.user) for sf in arq],
            "album": [sf.starred.as_subsonic_child(request.user) for sf in alq],
            "song": [
                st.starred.as_subsonic_child(request.user, request.client)
                for st in _primed_stars(trq)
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
            "artist": [sa.starred.as_subsonic_artist(request.user) for sa in arq],
            "album": [sa.starred.as_subsonic_album(request.user) for sa in alq],
            "song": [
                st.starred.as_subsonic_child(request.user, request.client)
                for st in _primed_stars(trq)
            ],
        },
    )
