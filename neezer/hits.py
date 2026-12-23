# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A search hit, from the moment it is on a screen to its row.

A hit is shown under the id its row WILL have (``ids.entity_uuid``), and nothing
is written until somebody plays, likes, adds or downloads it. What the search
said is remembered here, in memory and in the server's cache (a restart does not
lose what was on screen), so making the row asks nobody.

Every source's hits, YouTube's included, become rows through ``upsert``; a source
that keeps its own memory says so in ``Provider.recall_hit``.
"""

import json
import logging
import os
import re
import threading
from collections import OrderedDict

from peewee import IntegrityError

from . import archiveroot, sources
from .db import Album, Artist, EntityRef, Folder, Track, db
from .deezer import ids, library
from .providers.base import RELATED

logger = logging.getLogger(__name__)

MOST = 4096  # remembered in memory; the disk keeps more
_TEXT = 255
_PLAIN_REF = re.compile(r"\A[A-Za-z0-9_-]{1,64}\Z")

_lock = threading.Lock()
_kept: "OrderedDict[str, dict]" = OrderedDict()


# -- the memory --------------------------------------------------------------------------


def _key(provider, tid) -> str:
    return f"hit-{provider.id}-{tid}"


def _named(value) -> dict:
    value = value if isinstance(value, dict) else {}
    return {"ref": str(value.get("ref") or "")[:128], "name": str(value.get("name") or "")[:_TEXT]}


def _count(value) -> int:
    try:
        return max(0, int(value or 0))
    except (TypeError, ValueError):
        return 0


def clean(provider, hit) -> dict | None:
    """What a provider (or our own disk) said, held to what a row can take."""
    if not isinstance(hit, dict) or not hit.get("ref"):
        return None
    artists = [_named(a) for a in hit.get("artists") or [] if isinstance(a, dict) and a.get("name")]
    return {
        "ref": str(hit["ref"])[:128],
        "title": str(hit.get("title") or hit["ref"])[:_TEXT],
        "artists": artists[:8],
        "album": _named(hit.get("album")),
        "duration": _count(hit.get("duration")),
        "number": _count(hit.get("number")),
        "disc": _count(hit.get("disc")),
        "release_date": str(hit.get("release_date") or "")[:10],
        "explicit": bool(hit.get("explicit")),
        "cover_url": provider.picture_url(hit.get("cover_url")),
    }


def remember(app, provider, hits) -> None:
    store = getattr(app, "cache", None)
    for hit in filter(None, (clean(provider, h) for h in hits)):
        key = _key(provider, ids.entity_uuid(provider.id, "track", hit["ref"]))
        with _lock:
            known = _kept.get(key) == hit
            _kept[key] = hit
            _kept.move_to_end(key)
            while len(_kept) > MOST:
                _kept.popitem(last=False)
        if store is None or (known and store.has(key)):
            continue
        try:
            store.set(key, json.dumps(hit).encode("utf-8"))
        except Exception:  # a full disk is not a failed search
            logger.debug("could not keep the hit %s", key, exc_info=True)


def recall(app, provider, tid) -> dict | None:
    """The hit ``provider`` showed under this row id, if it is still known."""
    key = _key(provider, tid)
    with _lock:
        hit = _kept.get(key)
    if hit is not None:
        return hit
    store = getattr(app, "cache", None)
    try:
        if store is None or not store.has(key):
            return None
        hit = clean(provider, json.loads(store.get_value(key)))
    except Exception:
        return None
    if hit is None or str(ids.entity_uuid(provider.id, "track", hit["ref"])) != str(tid):
        return None
    with _lock:
        _kept[key] = hit
    return hit


# -- the row -------------------------------------------------------------------------------


def _known_as(kind, provider, ref, row):
    """By this ref the source is asked what it has of a library artist or album
    (its releases, its neighbours, the titles missing here). ``provider`` may be
    the class (``youtube.upsert_track``)."""
    if ref and RELATED in provider.capabilities:
        sources.attach_entity(kind, provider.id, ref, row.id)


def artist_row(provider, hit) -> Artist:
    first = (hit.get("artists") or [{}])[0]
    name = first.get("name") or "[unknown]"
    aid = ids.entity_uuid(provider.id, "artist", first.get("ref") or name)
    row = Artist.get_or_none(Artist.id == aid)
    if row is not None:
        _known_as("artist", provider, first.get("ref"), row)
        return row
    if first.get("ref"):
        # One the library already knows under this ref (a followed artist
        # imported from the source's account, matched to another row).
        known = (
            Artist.select()
            .join(EntityRef, on=(EntityRef.entity == Artist.id))
            .where(
                (EntityRef.kind == "artist")
                & (EntityRef.provider == provider.id)
                & (EntityRef.ref == str(first["ref"]))
            )
            .first()
        )
        if known is not None:
            return known
    row = library.create_or_get(
        lambda: Artist.create(id=aid, name=name, deezer_id=None),
        lambda: Artist.get_or_none(Artist.id == aid),
    )
    _known_as("artist", provider, first.get("ref"), row)
    return row


def album_row(provider, hit, artist) -> Album:
    album = hit.get("album") or {}
    name = album.get("name") or hit["title"]
    aid = ids.entity_uuid(provider.id, "album", album.get("ref") or f"{artist.id}/{name}")
    row = Album.get_or_none(Album.id == aid) or library.create_or_get(
        lambda: Album.create(id=aid, name=name, artist=artist, deezer_id=None, cover_md5=None),
        lambda: Album.get_or_none(Album.id == aid),
    )
    _known_as("album", provider, album.get("ref"), row)
    return row


def _folder(root, provider, artist, album) -> Folder:
    name = library.sanitize(album.name)
    path = os.path.join(root.path, library.sanitize(provider.name or provider.id),
                        library.sanitize(artist.name), name)
    row = Folder.get_or_none(Folder.path == path)
    if row is not None:
        return row
    return library.create_or_get(
        lambda: Folder.create(root=False, name=name, path=path, parent=root),
        lambda: Folder.get_or_none(Folder.path == path),
    )


def _year(hit):
    year = str(hit.get("release_date") or "")[:4]
    return int(year) if year.isascii() and year.isdigit() and year != "0000" else None


def upsert(provider, hit, root_dir) -> Track:
    """The row for a hit, made once; nothing is downloaded and nobody is asked."""
    ref = str(hit["ref"])
    tid = ids.entity_uuid(provider.id, "track", ref)
    row = Track.get_or_none(Track.id == tid)
    if row is not None:
        return row
    root = library.get_root_folder(root_dir)
    artist = artist_row(provider, hit)
    album = album_row(provider, hit, artist)
    folder = _folder(root, provider, artist, album)
    # The real extension comes with the file (keep.py, youtube.py).
    ext = str((provider.ceiling or {}).get("fmt") or "audio")
    tag = ref if _PLAIN_REF.match(ref) else tid.hex[:12]
    column = sources.LEGACY_COLUMNS.get(provider.id)
    try:
        with db.atomic():
            track = Track.create(
                id=tid,
                disc=hit.get("disc") or 1,
                number=hit.get("number") or 1,
                title=hit["title"],
                year=_year(hit),
                genre=None,
                duration=hit.get("duration") or 0,
                has_art=False,
                album=album,
                artist=artist,
                bitrate=0,  # known once the file is here
                gain=None,
                path=os.path.join(folder.path, f"{library.sanitize(hit['title'])} [{tag}].{ext}"),
                last_modification=0,  # "not archived"
                root_folder=root,
                folder=folder,
                **({column: ref} if column else {}),
            )
            sources.attach_new(track, provider.id, ref)
            return track
    except IntegrityError:
        row = Track.get_or_none(Track.id == tid)
        if row is None:
            raise
        return row


def materialize(app, provider, tid) -> Track | None:
    """The row behind a hit's id, made from what the search said; None when it is
    no longer remembered (searching again brings it back)."""
    hit = provider.recall_hit(app, tid)
    root = archiveroot.of(app) if hit is not None else None
    if not root:
        return None
    try:
        return upsert(provider, hit, root)
    except Exception:
        logger.warning("could not make the row of %s:%s", provider.id, hit["ref"], exc_info=True)
        return None
