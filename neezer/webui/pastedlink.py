# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A link pasted in the search box answers with what it names.

« Écoute ça : https://www.deezer.com/fr/track/3135556 » searched as WORDS finds
nothing: no catalogue holds a title under a URL. The box is where a link is
pasted, so ``/api/search`` answers with that title, artist, album, playlist or
show, in the shape of any other hit: every client opens, plays and queues it as
it already does, with nothing new to learn and no version to wait for.

A Spotify title is read off its public embed page (``linkimport``, which only
ever asks a service's own host for a parsed id, never the pasted URL), then
found as an import finds each line: the library, then Deezer. A link of any
other source that reads its own (``parse_link``) and can show a title
(``get_track``) answers with that title. YouTube stays the search box's own opt-in (``/api/youtube/search`` asks for the title's words).

Somebody is waiting for that page, on a request thread, for a service that owes
us nothing: the wait is bounded (``WAIT_S``, the read itself by ``READ_S``), one
title is read once at a time however many ask, a failure is remembered for
``FAILED_S``, and a person may cause ``PER_MINUTE`` waits a minute.
"""

import logging
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures import TimeoutError as WaitTimeout

from flask import current_app

from .. import access, archiver, linkimport
from ..db import Track
from ..providers.base import CATALOG, LINKS
from ..providers.errors import ProviderError
from ..ratelimit import WindowLimiter
from ..sources import LEGACY_COLUMNS
from . import sourcesearch

logger = logging.getLogger(__name__)

WAIT_S = 4.0  # what a search waits for the page
READ_S = 8.0  # the read's own end: a late page still serves the next search
FAILED_S = 60.0
PER_MINUTE = 20
READERS = 4  # pages read at once, everybody together

_limiter = WindowLimiter(PER_MINUTE, 60)
_pool = ThreadPoolExecutor(READERS, thread_name_prefix="pasted-link")

#: id -> (line, or None for a failure; when that failure is forgotten). The same
#: link searched again (a restored screen, a second device) costs no second page.
_LINES_MAX = 256
_lines: dict = {}
_reads: dict = {}  # id -> the read in flight
_lock = threading.Lock()


class TooMany(Exception):
    """This person opened too many links; ``retry_in`` seconds to wait."""

    def __init__(self, retry_in):
        super().__init__(retry_in)
        self.retry_in = retry_in


def answer(text, api, user):
    """``{kind: [card]}`` for a link in ``text``, or None when it is not one.

    An empty list means the link is understood and nothing answers to it (gone,
    or its service does not reply): never a reason to search the URL as words.
    """
    link = linkimport.parse_page(text)
    if link is None:
        return _source_title(text, user)
    if link["source"] not in ("deezer", "spotify"):
        return None
    if link["source"] == "spotify":
        # A Spotify playlist or album is an import (its own screen), not a hit.
        return {"tracks": _spotify_track(link, api, user)} if link["kind"] == "track" else None
    return _deezer_page(link, api)


def of_source(text):
    """``(source, link)`` when ``text`` is a link one of the server's own sources
    reads and can show (``get_track``), else None. No request."""
    if linkimport.find_url(text) is None:
        return None
    app = current_app._get_current_object()
    readers = [p for p in sourcesearch.chain(app) if p.has(LINKS) and p.has(CATALOG)
               and p.id not in LEGACY_COLUMNS]  # those two: their own search reads theirs
    link = linkimport.parse_source(text, readers)
    return (archiver.provider(app, link["source"]), link) if link else None


def _source_title(text, user):
    """The title a source's own link names; a list is an import, not a hit."""
    found = of_source(text)
    if found is None or found[1]["kind"] != "track":
        return None
    source, link = found
    if not archiver.is_on(current_app, source) or not access.can(user, source.id, "links"):
        return {"tracks": []}
    allowed, retry_in = _limiter.allow(str(user.id))
    if not allowed:
        raise TooMany(retry_in)
    try:
        hit = _pool.submit(source.get_track, link["id"]).result(timeout=WAIT_S)
    except (WaitTimeout, ProviderError):
        logger.info("Pasted link: %s did not say which title it is", source.id, exc_info=True)
        return {"tracks": []}
    return {"tracks": sourcesearch.as_tracks(source, [hit])}


def _deezer_page(link, api):
    from . import _album_api, _artist_api, _playlist_api, _podcast_card, _track_api

    readers = {
        "track": ("tracks", "get_track", _track_api),
        "album": ("albums", "get_album", _album_api),
        "artist": ("artists", "get_artist", _artist_api),
        "playlist": ("playlists", "get_playlist", _playlist_api),
        "show": ("podcasts", "get_podcast", _podcast_card),
    }
    into, method, card = readers[link["kind"]]
    if api is None:
        return {into: []}
    try:
        got = card(getattr(api, method)(link["id"]))
    except Exception:
        logger.info("Pasted link: Deezer %s, id %d not read", into, int(link["id"]), exc_info=True)
        got = None
    return {into: [got] if got else []}


def words(text, user):
    """What to search for a Spotify title's link: « artist title », or None when
    ``text`` is not one or its page did not answer."""
    link = linkimport.parse_page(text)
    if link is None or link["source"] != "spotify" or link["kind"] != "track":
        return None
    line = _spotify_line(link, user)
    return " ".join([*line["artists"][:1], line["title"]]) if line else None


def _keep(ident, line):
    """Under ``_lock``. A failure never replaces a title that was read."""
    if line is None and (_lines.get(ident) or (None,))[0] is not None:
        return
    _lines.pop(ident, None)
    while len(_lines) >= _LINES_MAX:
        _lines.pop(next(iter(_lines)))
    _lines[ident] = (line, None if line else time.monotonic() + FAILED_S)


def _read(link):
    """On a reader's thread: one page, its line kept for whoever asks next."""
    from .playlist_import import _session

    line = None
    try:
        session = _session()
        try:
            tracks = linkimport.read_spotify(session, link, seconds=READ_S)["tracks"]
        finally:
            session.close()
        line = tracks[0] if tracks else None
    except linkimport.LinkError as exc:
        logger.info("Pasted link: Spotify %s not read: %s", link["id"], exc)
    except Exception:
        logger.warning("Pasted link: Spotify %s not read", link["id"], exc_info=True)
    with _lock:
        _keep(link["id"], line)
        _reads.pop(link["id"], None)
    return line


def _spotify_line(link, user):
    """The title behind ``link``, or None when Spotify does not say in time."""
    ident = link["id"]
    with _lock:
        kept = _lines.get(ident)
        if kept is not None and (kept[1] is None or time.monotonic() < kept[1]):
            return kept[0]
        # Whatever waits is counted, a wait on somebody else's read included:
        # it holds a request thread just the same.
        allowed, retry_in = _limiter.allow(str(user.id))
        if not allowed:
            raise TooMany(retry_in)
        read = _reads.get(ident)
        if read is None:
            if len(_reads) >= READERS:
                logger.info("Pasted link: %d pages being read already", READERS)
                return None
            read = _reads[ident] = _pool.submit(_read, link)
    try:
        return read.result(timeout=WAIT_S)
    except WaitTimeout:
        with _lock:
            _keep(ident, None)  # the page may still land, and then replaces this
        return None


def _spotify_track(link, api, user):
    from .playlist_import import Matcher, _local_candidates, _pick

    line = _spotify_line(link, user)
    if line is None:
        return []
    visible = None if user.admin else (Track.owner.is_null(True) | (Track.owner == user.id))
    got = _pick(line, _local_candidates(line, visible))
    if got:
        return [got[0]]
    track, _via, _sure = Matcher.of(current_app._get_current_object(), (), api).network(line)
    return [track] if track else []
