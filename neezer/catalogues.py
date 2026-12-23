# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Whose catalogue the discovery screens read, and how its things are named.

The background job (``releases.py``) stores what each source with RELATED says of
the artists somebody follows: their releases, neighbours, most played titles. The
screens read those tables here for Deezer first, then for every other source,
under the ids a client can play and open: Deezer's own number, and for anybody
else the UUID the row WILL have (``ids.entity_uuid``), as a search hit's.
"""

import json
import logging
import threading
import time
import uuid
from collections import OrderedDict

from flask import current_app, has_app_context

from . import access
from .db import Artist, ArtistLink, ArtistRelease, ArtistTop, EntityRef
from .deezer import ids

logger = logging.getLogger(__name__)

LEGACY = "deezer"
MOST = 8192
#: What the tables name is listed at most this often, whoever asks for ids nobody
#: gave: an unknown one costs a dictionary read, not a scan.
INDEX_TTL = 60
_lock = threading.Lock()
_named: "OrderedDict[str, tuple]" = OrderedDict()  # uuid -> (kind, provider id, ref, picture)
_index = {}  # provider id -> (when, {uuid: (kind, provider id, ref, picture)})


def reset():
    with _lock:
        _named.clear()
        _index.clear()


def _others(user=None) -> list:
    registry = getattr(current_app, "providers", None) if has_app_context() else None
    if registry is None:
        return []
    return [
        p for p in registry.catalogues()
        if p.id != LEGACY and (user is None or access.can(user, p.id, "related"))
    ]


def sources(user=None) -> list:
    """The ids of the catalogues ``user`` may be shown, Deezer's first."""
    return [LEGACY, *(p.id for p in _others(user))]


def _keep(key, entry):
    with _lock:
        _named[key] = entry
        _named.move_to_end(key)
        while len(_named) > MOST:
            _named.popitem(last=False)


def shown(provider_id, kind, ref) -> str:
    """The id a client gets for that source's ``ref``."""
    if provider_id == LEGACY:
        return str(ref)
    key = str(ids.entity_uuid(provider_id, kind, ref))
    with _lock:
        known = _named.get(key)
    if known is None:
        _keep(key, (kind, provider_id, str(ref), None))
    return key


def _disk():
    return getattr(current_app, "cache", None) if has_app_context() else None


def listed(provider_id, kind, ref, picture=None) -> str:
    """``shown``, for what no table holds (a search, a page of the source), with
    the address of its picture: kept on disk, the id opens after a restart."""
    key = shown(provider_id, kind, ref)
    registry = getattr(current_app, "providers", None) if picture and has_app_context() else None
    provider = registry.get(provider_id) if registry is not None else None
    picture = provider.picture_url(picture) if provider is not None else None
    with _lock:
        known = _named.get(key)
    entry = (kind, provider_id, str(ref), picture if picture and len(picture) <= 512 else (known or (None,) * 4)[3])
    store = _disk()
    if store is not None and (known != entry or not store.has(_file(key))):
        _keep(key, entry)
        store.set(_file(key), json.dumps(entry).encode())
    return key


def _file(key):
    return f"named-{key}"


def _tables(provider_id) -> dict:
    """What the job stored of that source, by the id a client has of it."""
    with _lock:
        kept = _index.get(provider_id)
    if kept is not None and time.monotonic() - kept[0] < INDEX_TTL:
        return kept[1]
    found = {}
    for kind, model, ref, picture in (
        ("album", ArtistTop, ArtistTop.album_ref, ArtistTop.cover),
        ("album", ArtistRelease, ArtistRelease.ref, ArtistRelease.cover),
        ("artist", ArtistRelease, ArtistRelease.artist_ref, None),
        ("artist", ArtistTop, ArtistTop.artist_ref, None),
        ("artist", ArtistLink, ArtistLink.other_ref, ArtistLink.other_picture),
    ):
        columns = (ref,) if picture is None else (ref, picture)
        for row in model.select(*columns).where(model.provider == provider_id).distinct().tuples():
            if row[0]:
                key = str(ids.entity_uuid(provider_id, kind, row[0]))
                if picture is not None or key not in found:
                    found[key] = (kind, provider_id, row[0], row[1] if picture is not None else None)
    with _lock:
        _index[provider_id] = (time.monotonic(), found)
    return found


def entry(user, key):
    """``(kind, provider, ref, picture)`` behind an id a screen gave, also before a
    restart; or None."""
    try:
        key = str(uuid.UUID(str(key)))
    except ValueError:
        return None
    others = {p.id: p for p in _others(user)}
    if not others:
        return None
    with _lock:
        hit = _named.get(key)
    if hit is None:
        store = _disk()
        if store is not None and store.has(_file(key)):
            try:
                hit = tuple(json.loads(store.get_value(_file(key))))
            except Exception:
                logger.debug("unreadable: %s", key, exc_info=True)
    if hit is None or hit[3] is None:
        hit = next((t[key] for t in map(_tables, others) if key in t), hit)
    if hit is None or len(hit) != 4 or hit[1] not in others:
        return None
    _keep(key, hit)
    # The tables and an older server's files were not held to the source's hosts.
    provider = others[hit[1]]
    return hit[0], provider, hit[2], provider.picture_url(hit[3])


def named(user, kind, key):
    """``(provider, ref)`` of an album or an artist, or None."""
    hit = entry(user, key)
    return hit[1:3] if hit is not None and hit[0] == kind else None


def known(kind, rows, user=None) -> set:
    """Among library ids, those the source that leads knows under a ref of its own."""
    others = [p.id for p in _others(user)]
    rows, out = [r if isinstance(r, uuid.UUID) else uuid.UUID(str(r)) for r in rows] if others else [], set()
    for i in range(0, len(rows), 400):
        out.update(e for (e,) in EntityRef.select(EntityRef.entity).where(
            (EntityRef.kind == kind) & EntityRef.provider.in_(others) & EntityRef.entity.in_(rows[i : i + 400])
        ).tuples())
    return {str(x) for x in out}


def ref_of(kind, row_id, user=None):
    """``(provider, ref)`` of a library album or artist, at the source that leads."""
    others = {p.id: p for p in _others(user)}
    if not others:
        return None
    link = EntityRef.get_or_none(
        (EntityRef.kind == kind) & (EntityRef.entity == row_id) & EntityRef.provider.in_(list(others))
    )
    return (others[link.provider], link.ref) if link is not None else None


def remember(provider_id, hits) -> None:
    """These titles are on a screen: a play, a like or their cover find them."""
    if provider_id == LEGACY or not hits or not has_app_context():
        return
    provider = current_app.providers.get(provider_id)
    if provider is not None:
        provider.remember_hits(current_app._get_current_object(), hits)


def library_artists(provider_id, refs) -> dict:
    """``{ref: artist id}`` of those the library already holds."""
    refs, out = list(refs), {}
    for i in range(0, len(refs), 500):
        some = refs[i : i + 500]
        if provider_id == LEGACY:
            out.update({
                str(dz): aid
                for aid, dz in Artist.select(Artist.id, Artist.deezer_id)
                .where(Artist.deezer_id.in_(some)).tuples()
            })
            continue
        by_uuid = {ids.entity_uuid(provider_id, "artist", r): r for r in some}
        for (aid,) in Artist.select(Artist.id).where(Artist.id.in_(list(by_uuid))).tuples():
            out[by_uuid[aid]] = aid
        out.update(
            EntityRef.select(EntityRef.ref, EntityRef.entity)
            .where((EntityRef.kind == "artist") & (EntityRef.provider == provider_id) & EntityRef.ref.in_(some))
            .tuples()
        )
    return out


def artist_refs(provider_id, artist_ids) -> dict:
    """``{artist id: ref}`` of library artists that source knows."""
    wanted, out = list(artist_ids), {}
    for i in range(0, len(wanted), 500):
        out.update(
            EntityRef.select(EntityRef.entity, EntityRef.ref)
            .where((EntityRef.kind == "artist") & (EntityRef.provider == provider_id)
                   & EntityRef.entity.in_(wanted[i : i + 500]))
            .tuples()
        )
    return out
