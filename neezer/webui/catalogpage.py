# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The page of an album or an artist the library does not hold, from a source
that is not Deezer (whose own pages are in ``webui/__init__``).

Reached by the id a discovery screen gave (``catalogues.shown``). A release the
background job already read is answered from the database; anything else is one
question to the source. The titles are search hits: playing one makes its row.
"""

import logging
import threading
import time
import uuid

from flask import current_app, jsonify, request

from .. import access, catalogues, dislikes, hits
from ..db import Album, ArtistRelease, StarredAlbum, Track
from ..providers.base import CATALOG
from ..providers.errors import NotFound, ProviderError
from . import coldplay, sourcesearch

logger = logging.getLogger(__name__)


def _asked(kind, key):
    """``(provider, ref)`` of a page this person may open, or None."""
    return catalogues.named(request.webuser, kind, key)


def _read(provider, method, ref):
    """What the source says, or None when it does not say; ``NotFound`` goes up."""
    if not provider.has(CATALOG) or not access.can(request.webuser, provider.id, "browse"):
        return None
    try:
        return getattr(provider, method)(ref)
    except NotFound:
        raise
    except (ProviderError, NotImplementedError) as exc:
        logger.info("%s %s(%s): %s", provider.id, method, ref, exc)
        return None


def _year(date):
    return str(date or "")[:4] or None


def _artist_id(provider, artist):
    return catalogues.shown(provider.id, "artist", artist["ref"]) if artist.get("ref") else ""


def _read_album(provider, ref):
    """The album's facts and its titles as hits: the background job's, else the
    source's; None when it does not answer."""
    from .discover import _release_hits

    row = ArtistRelease.get_or_none((ArtistRelease.provider == provider.id) & (ArtistRelease.ref == ref))
    hits = _release_hits(row) if row is not None else []
    if hits:
        return {"title": row.title, "release_date": row.released, "cover_url": row.cover, "tracks": hits,
                "artists": [{"ref": row.artist_ref, "name": row.artist_name}]}
    return _read(provider, "get_album", ref)


def _unreachable(provider):
    return sourcesearch.refusal(provider, "unreachable", f"{provider.name} est injoignable", 502)


def album(key):
    """The response, or None: nobody showed this id."""
    found = _asked("album", key)
    if found is None:
        return None
    provider, ref = found
    try:
        page = _read_album(provider, ref)
    except NotFound:
        return None
    if page is None:
        return _unreachable(provider)
    tracks = sourcesearch.as_tracks(provider, page.get("tracks") or [])
    artist = next(iter(page.get("artists") or []), {})
    card = _album_card(provider, dict(page, ref=ref), None)
    return jsonify({
        "album": {
            **card,
            "release_date": page.get("release_date"),
            "artist": {"deezer_id": _artist_id(provider, artist), "name": artist.get("name") or ""},
            "nb_tracks": len(tracks),
            "is_favorite": StarredAlbum.select().where(
                (StarredAlbum.user == request.webuser) & (StarredAlbum.starred == uuid.UUID(str(key)))).exists(),
        },
        "tracks": tracks,
    })


def more_titles(row):
    """The titles of a library album its source has and the library has not, or a
    refusal; None when no source is known to have the album."""
    found = catalogues.ref_of("album", row.id, request.webuser)
    if found is None:
        return None
    try:
        page = _read_album(*found)
    except NotFound:
        return jsonify({"tracks": []})
    if page is None:
        return _unreachable(found[0])
    held = {str(t) for (t,) in Track.select(Track.id).where(Track.album == row).tuples()}
    return jsonify({"tracks": [
        t for t in sourcesearch.as_tracks(found[0], page.get("tracks") or []) if t["deezer_id"] not in held
    ]})


def star_row(kind, key, data):
    """The row a favourite of an album or an artist only its source has hangs on,
    named by what the page showed (``_stub_entity``, for Deezer); None when nobody
    showed this id or the body does not name it."""
    found = _asked(kind, key) if kind in ("album", "artist") else None
    if found is None:
        return None
    provider, ref = found

    def said(field):
        return str(data.get(field) or "").strip()[:255]

    if kind == "artist":
        name = said("title") or said("artist")
        return hits.artist_row(provider, {"artists": [{"ref": ref, "name": name}]}) if name else None
    if not said("title") or not said("artist"):
        return None
    who = _asked("artist", said("artist_id"))
    hit = {"title": said("title"), "album": {"ref": ref, "name": said("title")},
           "artists": [{"ref": who[1] if who else "", "name": said("artist")}]}
    return hits.album_row(provider, hit, hits.artist_row(provider, hit))


def _album_card(provider, a, artist):
    key = catalogues.listed(provider.id, "album", a["ref"], a.get("cover_url"))
    return {
        "deezer_id": key, "title": a.get("title") or "", "cover": f"/api/cover/{key}", "artist": artist,
        "nb_tracks": a.get("tracks_count"), "year": _year(a.get("release_date")),
        "release_date": a.get("release_date"), "record_type": a.get("kind"),
    }


def _albums(provider, ref, me):
    return [_album_card(provider, a, me) for a in _read(provider, "get_artist_albums", ref) or [] if a.get("ref")]


def more_albums(row):
    """The albums of a library artist its source has and the library has not."""
    found = catalogues.ref_of("artist", row.id, request.webuser)
    if found is None:
        return None
    try:
        cards = _albums(*found, {"deezer_id": str(row.id), "name": row.name})
    except NotFound:
        cards = []
    ids = {uuid.UUID(c["deezer_id"]) for c in cards}
    held = {str(a) for (a,) in Album.select(Album.id).where(Album.id.in_(list(ids))).tuples()} if ids else ()
    return jsonify({"albums": [c for c in cards if c["deezer_id"] not in held]})


def picture(provider, artist):
    """A portrait's address: the server shows it, the page's policy allows
    nobody else's images."""
    if not artist.get("cover_url"):
        return None
    return "/api/cover/" + catalogues.listed(provider.id, "artist", artist["ref"], artist["cover_url"])


#: « Titres », « Lire » and « Radio » of an artist nothing here is by.
TITLES = 40


def titles(key):
    """The artist's best known titles, at the source that leads: a list, or None
    (nobody showed this id, or it does not answer)."""
    found = _asked("artist", key)
    return _top(*found) if found is not None else None


def _top(provider, ref):
    try:
        return sourcesearch.as_tracks(provider, provider.artist_top(ref, TITLES))
    except (ProviderError, NotImplementedError) as exc:
        logger.info("%s artist_top(%s): %s", provider.id, ref, exc)
        return None


#: Pictures asked at once: a wall of artists is not a storm at their source.
_slots = threading.BoundedSemaphore(3)
_none = {}  # uuid -> until when its source has no picture of it


def portraits(rows) -> set:
    """Among library artists (their ids), those whose portrait the source that
    leads can give. No statement on a server led by Deezer."""
    return catalogues.known("artist", rows, request.webuser)


def cover(key, user):
    """The picture of an album or an artist its source has, asked once; None when
    nobody showed this id or there is none."""
    try:
        key = str(uuid.UUID(key))
    except ValueError:  # not an id of ours: an error to PostgreSQL's own type
        return None
    if _none.get(key, 0) > time.monotonic():
        return None
    hit = catalogues.entry(user, key)
    if hit is None:  # a library row, under an id that is not the source's
        found = catalogues.ref_of("artist", key, user)
        hit = ("artist", *found, None) if found else None
    if hit is None:
        return None
    kind, provider, ref, url = hit
    name = f"named-cover-{key}"
    cache = current_app.cache
    if not cache.has(name):
        if not _slots.acquire(timeout=2):
            return None  # asked again by the tile
        try:
            data = provider.fetch_album_cover(ref, url) if kind == "album" else provider.fetch_artist_picture(ref)
        except (ProviderError, NotImplementedError) as exc:
            logger.debug("no picture for %s:%s: %s", provider.id, ref, exc)
            data = None
        finally:
            _slots.release()
        if not data or data[:2] not in coldplay.IMAGES:
            if len(_none) > 4096:
                _none.clear()
            _none[key] = time.monotonic() + 600
            return None
        cache.set(name, data)
    return coldplay.image(cache.get(name))


def artist(key):
    """The response, or None: nobody showed this id."""
    found = _asked("artist", key)
    if found is None:
        return None
    provider, ref = found
    try:
        page = _read(provider, "get_artist", ref)
    except NotFound:
        return None
    if page is None:
        return _unreachable(provider)
    me = {"deezer_id": str(key), "name": page.get("name") or ""}
    try:
        albums = _albums(provider, ref, me)
    except NotFound:
        albums = []
    favorite, disliked = dislikes.artist_state(
        request.webuser, name=me["name"], entity=uuid.UUID(str(key)))
    return jsonify({
        "artist": {**me, "picture": picture(provider, dict(page, ref=ref)), "nb_fan": page.get("fans"),
                   "is_favorite": favorite, "is_disliked": disliked},
        "bio": None,
        "top": (_top(provider, ref) or [])[:15],
        "albums": albums,
        "related": [],
    })


#: The groups of the artist page, by what the source says a release is.
TABS = {"single": "single", "ep": "ep"}


def discography(key):
    """The releases by group, or None: nobody showed this id. A source keeps
    the page it just gave, so this asks it nothing more."""
    found = _asked("artist", key)
    if found is None:
        return None
    try:
        cards = _albums(*found, None)
    except NotFound:
        cards = []
    for card in cards:
        del card["artist"]  # the page says whose they are
    cards.sort(key=lambda c: str(c["release_date"] or c["year"] or ""), reverse=True)
    groups = {"all": cards} if cards else {}
    for card in cards:
        groups.setdefault(TABS.get(card["record_type"], "album"), []).append(card)
    return jsonify({"discography": groups})
