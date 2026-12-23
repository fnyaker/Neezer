# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""YouTube Music's catalogue: the pages, the neighbours, the releases of a server
that YouTube leads (``Registry.catalogues``; behind another source, nothing here
is called).

One request, ``get_artist``, says who an artist is, their albums, singles, five
most played titles and neighbours: it is kept an hour, so the watcher's questions
about one artist cost one. YouTube Music gives a release's YEAR only; its day is
the publication date of its first title (``get_song``: microformat), asked once
per release and kept on disk.
"""

import json
import logging
import re
import threading
import time
from collections import OrderedDict

from ..deezer import youtube as yt
from .errors import NotFound, ProviderUnavailable

logger = logging.getLogger(__name__)

PAGE_TTL = 3600
PAGES = 256
#: Releases dated per artist and round, at two requests each: a first look at
#: somebody very prolific goes on at the next round.
DATED = 8

_ARTIST = re.compile(r"\A(UC|MPLAUC)[A-Za-z0-9_-]{10,60}\Z")
_ALBUM = re.compile(r"\AMPREb_[A-Za-z0-9_-]{4,60}\Z")
_COUNT = re.compile(r"\A([\d.,]+)\s*([KMB])?", re.I)
_KINDS = {"single": "single", "ep": "ep"}

_lock = threading.Lock()
_pages: "OrderedDict[tuple, tuple]" = OrderedDict()


def reset():
    with _lock:
        _pages.clear()


def _page(key, ask):
    """The answer of ``ask``, kept an hour."""
    with _lock:
        got = _pages.get(key)
        if got is not None and time.monotonic() - got[0] < PAGE_TTL:
            _pages.move_to_end(key)
            return got[1]
    yt._check_held()
    try:
        page = ask(yt._client())
    except (KeyError, IndexError, TypeError, AttributeError) as exc:
        # It answered, with a page that is not what was asked for (a channel
        # that is no artist): the parser finds none of its parts.
        logger.info("YouTube Music: no such page %s", key, exc_info=True)
        raise NotFound(key[1], provider="youtube") from exc
    except Exception as exc:
        said = str(exc)
        if "HTTP 404" in said or "HTTP 400" in said:
            raise NotFound(key[1], provider="youtube") from exc
        yt._hold_for(exc)
        raise yt.YoutubeError(f"YouTube Music: {exc}") from exc
    if not isinstance(page, dict):
        raise ProviderUnavailable("YouTube Music answered nothing", provider="youtube")
    with _lock:
        _pages[key] = (time.monotonic(), page)
        while len(_pages) > PAGES:
            _pages.popitem(last=False)
    return page


def _artist_page(ref):
    ref = str(ref or "")
    if not _ARTIST.match(ref):
        raise NotFound(ref, provider="youtube")
    return _page(("artist", ref), lambda c: c.get_artist(ref))


def _album_page(ref):
    ref = str(ref or "")
    if not _ALBUM.match(ref):
        raise NotFound(ref, provider="youtube")
    return _page(("album", ref), lambda c: c.get_album(ref))


def _results(page, section):
    part = page.get(section)
    rows = part.get("results") if isinstance(part, dict) else None
    return [r for r in rows or () if isinstance(r, dict)]


def _fans(text):
    found = _COUNT.match(str(text or "").strip())
    if not found:
        return None
    try:
        n = float(found[1].replace(",", ""))
    except ValueError:
        return None
    return int(n * {"K": 1e3, "M": 1e6, "B": 1e9}.get((found[2] or "").upper(), 1))


def _people(rows):
    return [{"ref": str(a.get("id") or ""), "name": str(a["name"])} for a in rows or ()
            if isinstance(a, dict) and a.get("name")]


def _release(raw, section):
    ref = str(raw.get("browseId") or "")
    if not _ALBUM.match(ref) or not raw.get("title"):
        return None
    kind = _KINDS.get(str(raw.get("type") or "").lower(), "album" if section == "albums" else "single")
    year = str(raw.get("year") or "")[:4]
    return {
        "ref": ref, "title": str(raw["title"]), "kind": kind, "cover_url": yt._best_thumb(raw.get("thumbnails")),
        "release_date": year if year.isdigit() else None, "tracks_count": None,
    }


def artist(ref):
    page = _artist_page(ref)
    return {
        "ref": str(ref), "name": str(page.get("name") or ""), "fans": _fans(page.get("subscribers")),
        "cover_url": yt._best_thumb(page.get("thumbnails")),
    }


def albums(ref):
    """The albums then the singles. The page shows ten of each; the rest is one
    request more, only when there is a rest."""
    page, out = _artist_page(ref), []
    for section in ("albums", "singles"):
        rows, part = _results(page, section), page.get(section) or {}
        if len(rows) >= 10 and part.get("browseId") and part.get("params"):
            whole = _page((section, str(ref)), lambda c, p=part: {
                "results": c.get_artist_albums(p["browseId"], p["params"])})
            rows = [r for r in whole["results"] if isinstance(r, dict)] or rows
        out += [r for r in (_release(raw, section) for raw in rows) if r]
    return list({r["ref"]: r for r in out}.values())


def similar(ref, limit):
    return [
        {"ref": str(r["browseId"]), "name": str(r.get("title") or ""), "fans": _fans(r.get("subscribers")),
         "cover_url": yt._best_thumb(r.get("thumbnails"))}
        for r in _results(_artist_page(ref), "related")
        if _ARTIST.match(str(r.get("browseId") or "")) and r.get("title")
    ][:limit]


def top(ref, limit):
    return [h for h in map(yt.normalize_hit, _results(_artist_page(ref), "songs")) if h][:limit]


def album(ref, store=None):
    """The album and its titles, as ``normalize_hit`` gives them."""
    page = _album_page(ref)
    title, cover = str(page.get("title") or ""), page.get("thumbnails")
    people = _people(page.get("artists"))
    hits = []
    for raw in page.get("tracks") or ():
        if not isinstance(raw, dict):
            continue
        hit = yt.normalize_hit(dict(
            raw, album={"name": title, "id": str(ref)}, thumbnails=cover,
            artists=raw.get("artists") or page.get("artists"),
        ))
        if hit is not None:
            hits.append(hit)
    year = str(page.get("year") or "")[:4]
    return {
        "ref": str(ref), "title": title, "artists": people, "cover_url": yt._best_thumb(cover),
        "release_date": _kept_day(ref, store) or (year if year.isdigit() else None), "hits": hits,
    }


# -- the playlists people named after a style (``neezer/stylelists.py``) ---------------------

#: What an artist or a label put online. The rest is somebody's upload: its
#: « artist » is their channel's name (measured on « Disco / funk »: 200 of 200).
_OFFICIAL = {"MUSIC_VIDEO_TYPE_ATV", "MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC"}
_LIST = re.compile(r"\A(VL)?[A-Za-z0-9_-]{10,64}\Z")


def playlists(query, limit=20):
    page = _page(("playlists", str(query)), lambda c: {"results": c.search(query, filter="playlists", limit=limit)})
    return [
        {"ref": str(r["browseId"]), "title": str(r.get("title") or ""), "cover_url": yt._best_thumb(r.get("thumbnails"))}
        for r in page["results"] or ()
        if isinstance(r, dict) and _LIST.match(str(r.get("browseId") or ""))
    ][:limit]


def playlist_titles(ref):
    """Its first page (a hundred titles). The limit is under a page's size: at a
    hundred, one entry the client cannot read costs a second request."""
    if not _LIST.match(str(ref or "")):
        raise NotFound(ref, provider="youtube")
    page = _page(("list", str(ref)), lambda c: c.get_playlist(ref, limit=50))
    return [h for h in (
        yt.normalize_hit(t) for t in page.get("tracks") or ()
        if isinstance(t, dict) and t.get("videoType") in _OFFICIAL
    ) if h]


# -- a release's day --------------------------------------------------------------------


def _kept_day(ref, store):
    try:
        key = f"yt-day-{ref}"
        return json.loads(store.get_value(key)) if store is not None and store.has(key) else None
    except Exception:
        return None


def _day(ref, store):
    """The day a release came out, or None when YouTube does not say it (yet: an
    album announced has no title to play)."""
    known = _kept_day(ref, store)
    if known:
        return known
    first = next((h["video_id"] for h in album(ref, store)["hits"]), None)
    if first is None:
        return None
    page = _page(("song", first), lambda c: c.get_song(first))
    said = ((page.get("microformat") or {}).get("microformatDataRenderer") or {}).get("publishDate")
    day = str(said or "")[:10]
    if not re.match(r"\A\d{4}-\d\d-\d\d\Z", day):
        return None
    if store is not None:
        store.set(f"yt-day-{ref}", json.dumps(day).encode())
    return day


def releases(ref, since, limit, store=None, wait=None):
    """What an artist put out from ``since`` on, newest first, each with its day.
    A section lists its newest first: the first one too old ends it."""
    page, out, left = _artist_page(ref), [], DATED
    for section in ("singles", "albums"):
        for raw in _results(page, section):
            row = _release(raw, section)
            if row is None:
                continue
            if (row["release_date"] or "9999") < since[:4]:
                break
            if _kept_day(row["ref"], store) is None:
                if not left:
                    break
                left -= 1
                if wait is not None:
                    wait()
            try:
                day = _day(row["ref"], store)
            except NotFound:
                continue
            if day is None:
                continue
            if day < since:
                break
            out.append(dict(row, release_date=day))
    return sorted(out, key=lambda r: r["release_date"], reverse=True)[:limit]
