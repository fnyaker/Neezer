# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""One source's hits, asked on their own.

``/api/search`` answers with the library, and with the source whose page it
carries (``Provider.whole_page``: Deezer) when that one is quick enough for the
client (``wait``). Every other source is asked here, one request each, so a slow
one delays nobody's results but its own. A client learns which from ``/me``
(``sources[].search``) and never needs to know a source by name.
"""

import logging
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from concurrent.futures import wait as wait_for

from flask import current_app, jsonify, request

from .. import access, archiver, linkimport
from ..db import Album, Artist, Track
from ..numparse import read_int
from ..providers.base import SEARCH
from ..providers.errors import ProviderError
from ..ratelimit import WindowLimiter
from ..sources import LEGACY_COLUMNS
from . import login_required, webapi

logger = logging.getLogger(__name__)

# One person's searches: each new query is an outbound call on the server's own
# address, the one a source rate-limits (and then refuses to everybody).
PER_MINUTE = 60
MAX_QUERY = 200
MAX_HITS = 20
_limiter = WindowLimiter(PER_MINUTE, 60)
_NO_RETRY = "X-NS-Error"


# -- which ones ----------------------------------------------------------------------


def on_its_own(provider) -> bool:
    """Is this source asked here (rather than answered by ``/api/search``)?"""
    return SEARCH in provider.capabilities and not provider.whole_page


def chain(app) -> list:
    """Every source of sound switched on, in the order they are asked for a title:
    the one that leads, then the fallbacks as the admin ordered them (Réglages →
    Sources). One the registry does not know at all (a registry without the
    built-ins, as under test) comes after them: its own switch decides."""
    reg = getattr(app, "providers", None)
    asked, known = [], set()
    if reg is not None:
        lead = reg.main()
        asked = ([lead] if lead is not None else []) + reg.fallbacks()
        known = {p.id for p in reg.all()}
    return asked + [archiver.provider(app, pid) for pid in LEGACY_COLUMNS if pid not in known]


def searchable(app, user) -> list:
    """Those of the chain asked by themselves that ``user`` may search now."""
    return [
        p for p in chain(app)
        if on_its_own(p) and archiver.is_on(app, p) and access.can(user, p.id, "search")
    ]


# -- hits <-> tracks -------------------------------------------------------------------


def as_tracks(source, hits) -> list:
    """A source's hits in the API's track shape, under the id their row has or
    will have; a hit whose row exists answers as that row."""
    from ..deezer import ids as entity_ids
    from . import _hit_track, _local_track

    keyed = {entity_ids.entity_uuid(source.id, "track", h["ref"]): h for h in hits if h.get("ref")}
    if not keyed:
        return []
    rows = {
        t.id: t
        for t in Track.select(Track, Album, Artist)
        .join(Album).switch(Track).join(Artist)
        .where(Track.id << list(keyed))
    }
    fresh = [h for tid, h in keyed.items() if tid not in rows]
    source.remember_hits(current_app._get_current_object(), fresh)
    return [
        {**_local_track(rows[tid]), "source": source.id} if tid in rows else _hit_track(source, tid, h)
        for tid, h in keyed.items()
    ]


# -- the route ---------------------------------------------------------------------------


def refusal(source, code, message, status=503):
    """A refusal the clients read by its code, never retried in a loop."""
    code = f"{source.id}-{code}"
    resp = jsonify({"error": message, "code": code})
    resp.status_code = status
    resp.headers[_NO_RETRY] = code
    left, _why = source.resting()
    if left:
        resp.headers["Retry-After"] = str(max(1, int(left)))
    return resp


def too_many(retry_in):
    resp = jsonify({"error": "Trop de recherches. Réessaie dans un instant."})
    resp.status_code = 429
    resp.headers["Retry-After"] = str(max(1, int(retry_in)))
    return resp


def loggable(text) -> str:
    """What a person typed, safe in one log line."""
    return str(text).replace("\r", " ").replace("\n", " ")[:200]


def allowed_now(source_id) -> tuple:
    """``(True, 0)``, or ``(False, seconds)`` once this person asked it too much."""
    return _limiter.allow(f"{request.webuser.id}:{source_id}")


def answer(source):
    """The body of a search on ``source``, whatever the route it came by."""
    query = (request.args.get("q") or "").strip()
    wide = (request.args.get("wide") or "").strip().lower() in ("1", "true", "yes")

    def body(tracks):
        return jsonify({"tracks": tracks, "wide": True} if wide else {"tracks": tracks})

    if not query:
        return body([])
    if not archiver.is_on(current_app, source):
        return refusal(source, "disabled", f"{source.name} est désactivé sur ce serveur")
    if not access.can(request.webuser, source.id, "search"):
        return refusal(source, "denied", f"Tu n'as pas accès à {source.name} sur ce serveur", 403)
    if len(query) > MAX_QUERY:
        return jsonify({"error": "La recherche est trop longue."}), 400
    if linkimport.parse_page(query) is not None:
        # Another service's link: a URL's letters match nothing. A title's own
        # words do; the rest is /api/search's to answer (pastedlink).
        from . import pastedlink

        try:
            query = pastedlink.words(query, request.webuser)
        except pastedlink.TooMany as exc:
            return too_many(exc.retry_in)
        if not query:
            return body([])
        query = query[:MAX_QUERY]
    elif linkimport.find_url(query) is not None:
        from . import pastedlink

        if pastedlink.of_source(query) is not None:
            return body([])  # /api/search answers with what it names
    ok, retry_in = allowed_now(source.id)
    if not ok:
        return too_many(retry_in)
    try:
        limit = read_int(request.args.get("limit", MAX_HITS), 1, MAX_HITS)
    except (TypeError, ValueError):
        limit = MAX_HITS
    try:
        find = source.search_wide if wide and source.wide else source.search
        hits = find(query, ("track",), limit).get("tracks") or []
    except ProviderError:
        logger.info(
            "The search for %r on %s failed (wide: %s)", loggable(query), source.id, wide, exc_info=True
        )
        return refusal(source, "unreachable", f"{source.name} est injoignable")
    return body(as_tracks(source, hits))


@webapi.route("/search/source/<source_id>")
@login_required
def search_one_source(source_id):
    source = archiver.provider(current_app._get_current_object(), source_id)
    if source is None or not on_its_own(source):
        return jsonify({"error": "unknown source"}), 404
    return answer(source)


def quietly(source, query, limit=MAX_HITS) -> list:
    """For other routes (replacement candidates): hits as tracks, [] when the
    source is off, not this person's, or did not answer."""
    if not archiver.is_on(current_app, source) or not access.can(request.webuser, source.id, "search"):
        return []
    try:
        return as_tracks(source, source.search(query, ("track",), limit).get("tracks") or [])
    except ProviderError:
        logger.info("%s: the search for %r failed", source.id, loggable(query), exc_info=True)
        return []


# -- the source /api/search carries, when it is slow ---------------------------------------


class Late:
    """The calls a client did not wait for, kept until it comes back for them:
    the second request reads their answer, it never asks again."""

    KEEP = 30.0
    MOST = 64

    def __init__(self):
        self._lock = threading.Lock()
        self._kept = {}  # key -> (until, futures)

    def start(self, key, calls):
        with self._lock:
            until, futures = self._kept.pop(key, (0.0, None))
            if futures is not None and time.monotonic() < until:
                return futures
        # A pool per search, as ever: the calls of one never wait for another's.
        pool = ThreadPoolExecutor(max_workers=len(calls), thread_name_prefix="search")
        futures = [pool.submit(fn) for fn in calls]
        pool.shutdown(wait=False)
        return futures

    def wait(self, key, futures, seconds) -> bool:
        """True when they all answered in time; else they are kept."""
        if seconds is None or not wait_for(futures, timeout=max(0.0, seconds)).not_done:
            return True
        now = time.monotonic()
        with self._lock:
            self._kept = {k: v for k, v in self._kept.items() if v[0] > now}
            while len(self._kept) >= self.MOST:
                self._kept.pop(next(iter(self._kept)))
            self._kept[key] = (now + self.KEEP, futures)
        return False


late = Late()
