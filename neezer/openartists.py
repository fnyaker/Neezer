# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Close artists from the open music services, found again on Deezer.

Deezer's own "related artists" are ordered by popularity as much as by
closeness, so they keep pointing at the same well-known names. Two open
services answer the same question from what their listeners actually play:

* **ListenBrainz** (``labs.api.listenbrainz.org/similar-artists``, no key):
  artists heard in the same listening sessions, from MusicBrainz ids. The
  artist's id comes from a MusicBrainz search on its name (exact name only).
* **Last.fm** (``artist.getSimilar``), only when an API key was given in
  Réglages (``rel.lastfm``) or in the config file (``[lastfm] api_key``).

Each name they return is looked up on Deezer (``search``, artists, exact name;
the most followed homonym wins) and stored as an ordinary ``artist_link`` row
with its ``source``, so the Flow, the recommendations and the tops read them
like Deezer's own (``discover._links``). The ``PER_SOURCE`` least known
matches of each list have their most played titles read (``artist_top``).

The house rules (``releases.py``) hold: it runs only inside the weekly pass
over each artist's neighbourhood, on the releases thread (reniced, a pause and
a ``quiet_wait`` between calls), never in a request. MusicBrainz is asked at
most once a second with a named User-Agent (``enrich/http.py``). A service that
does not answer stops the external part of this pass — never a verdict: what
was not asked is asked next week, Deezer's own links stay. A name or an id
looked up is kept 30 days (``artist_match``), found or not.
"""

import datetime
import logging
import re
import unicodedata

from .db import ArtistLink, ArtistMatch, Meta, now

logger = logging.getLogger(__name__)

KEY_EXT = "rel.ext"
KEY_LASTFM = "rel.lastfm"
SOURCES = ("listenbrainz", "lastfm")
MB_URL = "https://musicbrainz.org/ws/2/artist"
LB_URL = "https://labs.api.listenbrainz.org/similar-artists/json"
#: The algorithm ListenBrainz's own artist radio uses.
LB_ALGORITHM = "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
LASTFM_URL = "https://ws.audioscrobbler.com/2.0/"
#: Names read from each list, names looked up on Deezer per list and per week,
#: and the least known matches whose titles are read.
READ = 30
LOOKUPS = 12
PER_SOURCE = 5
#: How long an id or a match (found or not) is trusted.
MATCH_TTL = datetime.timedelta(days=30)
#: MusicBrainz's search score an exact name must also reach.
MB_SCORE = 90
#: Tries of one call a service asks to wait for (503/429), and the longest
#: wait still worth taking in the pass (the client sleeps it).
TRIES = 3
RETRY_WAIT = 30.0

_last_error = {"at": None, "cause": None}


class Quiet(Exception):
    """A service did not answer, or asked for quiet: the rest waits a week."""


# -- settings ----------------------------------------------------------------------


def enabled() -> bool:
    row = Meta.get_or_none(Meta.key == KEY_EXT)
    return row is None or row.value != "0"


def lastfm_key(app=None):
    """The key set in Réglages, else the config file's ``[lastfm] api_key``."""
    row = Meta.get_or_none(Meta.key == KEY_LASTFM)
    if row is not None and row.value:
        return row.value
    if app is None:
        try:
            from flask import current_app

            app = current_app._get_current_object()
        except RuntimeError:  # no app here: only the stored key counts
            return None
    try:
        return (app.config.get("LASTFM") or {}).get("api_key") or None
    except Exception:  # an app without the section
        return None


def save_settings(values):
    """``ext`` (bool) and ``lastfm_key`` (32 hex characters, "" forgets it)."""
    from .releases import _meta_put

    if "ext" in values:
        _meta_put(KEY_EXT, "1" if bool(values["ext"]) else "0")
    if "lastfm_key" in values:
        key = str(values["lastfm_key"] or "").strip().lower()
        if key and not re.fullmatch(r"[0-9a-f]{32}", key):
            raise ValueError("a Last.fm API key is 32 hexadecimal characters")
        if key:
            _meta_put(KEY_LASTFM, key)
        else:
            Meta.delete().where(Meta.key == KEY_LASTFM).execute()


def status(app=None) -> dict:
    counts = {s: 0 for s in SOURCES}
    for source, n in _source_counts():
        if source in counts:
            counts[source] = n
    return {
        "ext": enabled(),
        "lastfm": bool(lastfm_key(app)),
        "found": counts,
        "ext_error": _last_error["cause"],
        "ext_error_at": _last_error["at"].isoformat() if _last_error["at"] else None,
    }


def _source_counts():
    from peewee import fn

    return (
        ArtistLink.select(ArtistLink.source, fn.COUNT(ArtistLink.other_ref))
        .where(ArtistLink.source.is_null(False))
        .group_by(ArtistLink.source)
        .tuples()
    )


def _fail(cause):
    _last_error["at"] = now()
    _last_error["cause"] = cause
    raise Quiet(cause)


def _ok():
    _last_error["at"] = None
    _last_error["cause"] = None


# -- names ---------------------------------------------------------------------------


def name_key(name) -> str:
    """``"Beyoncé"`` and ``"BEYONCE"`` are one name; ``"The Prodigy"`` and
    ``"Prodigy"`` too. Punctuation and spaces do not count."""
    text = unicodedata.normalize("NFKD", str(name or "")).casefold()
    text = "".join(ch for ch in text if not unicodedata.combining(ch))
    text = re.sub(r"^the\s+", "", text.strip())
    text = text.replace("&", "and")
    return re.sub(r"[\W_]+", "", text)[:191]


def _cached(kind, key):
    """``(found, value, fans)`` when looked up less than ``MATCH_TTL`` ago."""
    row = ArtistMatch.get_or_none((ArtistMatch.kind == kind) & (ArtistMatch.name_key == key))
    if row is None or row.checked < now() - MATCH_TTL:
        return None
    return row.value, row.fans


def _remember(kind, key, value, fans=None):
    from .db import db

    with db.atomic():
        ArtistMatch.delete().where((ArtistMatch.kind == kind) & (ArtistMatch.name_key == key)).execute()
        ArtistMatch.insert(kind=kind, name_key=key, value=value, fans=fans, checked=now()).execute()


# -- the services ----------------------------------------------------------------------


def _get(http, url, params, none_on=()):
    """The decoded JSON; None for a 404 or a status in ``none_on`` (the
    service answered: nothing to find); ``Quiet`` for anything else."""
    from .enrich.http import HttpError, Unavailable

    host = _host(url)
    for attempt in range(TRIES):
        try:
            return http.get_json(url, params=params)
        except Unavailable as exc:
            # MusicBrainz answers 503 to a whole address over its rate, a
            # shared one included: wait what it asks (the client holds the
            # host that long) and try again, a few times, before skipping
            # this week's pass
            if attempt + 1 < TRIES and (exc.retry_after or 0) <= RETRY_WAIT:
                continue
            _fail(f"{SERVICE.get(host, host)} ne répond pas ou demande d'attendre")
        except HttpError as exc:
            _http_error(host, exc, none_on)
            return None
        except Exception as exc:  # network, TLS, bad JSON: not a verdict
            _fail(f"{SERVICE.get(host, host)} : réponse illisible ({type(exc).__name__})")


def _http_error(host, exc, none_on):
    """A status in ``none_on`` is an answer (nothing to find); any other is ``Quiet``."""
    status = getattr(exc, "status", 0)
    if status in none_on:
        return
    if host == "ws.audioscrobbler.com" and status in (401, 403):
        _fail("Last.fm refuse la clé API")
    _fail(f"{SERVICE.get(host, host)} a répondu une erreur {status}")


#: How a host is named to the person reading Réglages.
SERVICE = {
    "musicbrainz.org": "MusicBrainz",
    "labs.api.listenbrainz.org": "ListenBrainz",
    "ws.audioscrobbler.com": "Last.fm",
}
_client = None


def _http():
    """One client for the whole process: its pacing (MusicBrainz: one call a
    second) holds across artists and passes."""
    global _client
    if _client is None:
        from .enrich.http import Http

        _client = Http()
    return _client


def _host(url):
    from urllib.parse import urlsplit

    return urlsplit(url).hostname or url


def mbid_of(http, name):
    """The MusicBrainz id of the artist named exactly ``name``, or None."""
    key = name_key(name)
    if not key:
        return None
    hit = _cached("mbid", key)
    if hit is not None:
        return hit[0]
    quoted = str(name).replace("\\", " ").replace('"', " ")
    data = _get(http, MB_URL, {"query": f'artist:"{quoted}"', "fmt": "json", "limit": 5},
                none_on=(400,)) or {}
    best = None
    for a in data.get("artists") or []:
        if not isinstance(a, dict):
            continue
        try:
            score = int(a.get("score") or 0)
        except (TypeError, ValueError):
            score = 0
        if score >= MB_SCORE and name_key(a.get("name")) == key and a.get("id"):
            best = str(a["id"])[:36]
            break
    _remember("mbid", key, best)
    return best


def listenbrainz_similar(http, mbid):
    """``[name]`` closest first, from ListenBrainz's session-based similarity."""
    data = _get(http, LB_URL, {"artist_mbids": mbid, "algorithm": LB_ALGORITHM})
    if not isinstance(data, list):
        return []
    rows = [r for r in data if isinstance(r, dict) and r.get("name")]
    rows.sort(key=lambda r: -float(r.get("score") or 0))
    return [str(r["name"])[:255] for r in rows[:READ]]


def lastfm_similar(http, key, name):
    data = _get(http, LASTFM_URL, {"method": "artist.getsimilar", "artist": name, "api_key": key,
                                   "format": "json", "limit": READ, "autocorrect": 1})
    if not isinstance(data, dict):
        return []
    if data.get("error"):
        if int(data.get("error") or 0) in (10, 26):  # invalid or suspended key
            _fail("Last.fm refuse la clé API")
        return []
    rows = ((data.get("similarartists") or {}).get("artist")) or []
    return [str(r["name"])[:255] for r in rows if isinstance(r, dict) and r.get("name")][:READ]


def deezer_match(provider, name, stats):
    """``(ref, fans)`` of the Deezer artist named exactly ``name``, or None."""
    from . import releases

    key = name_key(name)
    if not key:
        return None
    hit = _cached("deezer", key)
    if hit is not None:
        return (hit[0], hit[1]) if hit[0] else None
    releases._pause(stats)
    got = releases._ask(provider, "search", name, stats, kinds=("artist",), limit=5)
    if got is None:
        return None
    best = None
    for a in (got or {}).get("artists") or []:
        if name_key(a.get("name")) != key or not a.get("ref"):
            continue
        fans = releases._fans(a)
        if best is None or (fans or 0) > (best[1] or 0):
            best = (str(a["ref"])[:128], fans)
    _remember("deezer", key, best[0] if best else None, best[1] if best else None)
    return best


# -- one artist ----------------------------------------------------------------------------


def extend(app, provider, ref, name, deezer_others, force, stats, http=None):
    """The open services' close artists of ``(ref, name)``, found on Deezer and
    stored as ``artist_link`` rows of their source; the titles of the least
    known read. Raises ``Quiet`` when a service does not answer."""
    from . import releases

    if not enabled() or not name or provider.id != "deezer":
        return
    http = http or _http()
    known = {name_key(name)} | {name_key(o.get("name")) for o in deezer_others}
    lists = []
    mbid = mbid_of(http, name)
    if mbid:
        lists.append(("listenbrainz", listenbrainz_similar(http, mbid)))
    key = lastfm_key(app)
    if key:
        lists.append(("lastfm", lastfm_similar(http, key, name)))
    _ok()
    taken = {str(o.get("ref") or "") for o in deezer_others} | {ref}
    for source, names in lists:
        found = []
        looked = 0
        for pos, other in enumerate(names):
            k = name_key(other)
            if not k or k in known:
                continue
            known.add(k)
            cached = _cached("deezer", k)
            if cached is None:
                if looked >= LOOKUPS:
                    continue
                looked += 1
            match = deezer_match(provider, other, stats)
            if not match or match[0] in taken:
                continue
            taken.add(match[0])
            found.append({"ref": match[0], "name": other, "fans": match[1], "pos": pos})
        _store(source, ref, found, len(names))
        stats["similar_" + source] = stats.get("similar_" + source, 0) + len(found)
        for o in releases._least_known(found, PER_SOURCE):
            releases._tops_of(provider, o, force, stats)


def _store(source, ref, found, total):
    from .db import db

    rows = [
        {
            "provider": "deezer",
            "artist_ref": ref,
            "other_ref": o["ref"],
            "other_name": o["name"],
            "other_picture": None,
            "score": round(1.0 - 0.6 * o["pos"] / max(1, max(total, READ) - 1), 4),
            "pos": min(19, o["pos"]),
            "fetched": now(),
            "fans": o["fans"],
            "source": source,
        }
        for o in found
    ]
    with db.atomic():
        ArtistLink.delete().where(
            (ArtistLink.provider == "deezer") & (ArtistLink.artist_ref == ref)
            & (ArtistLink.source == source)
        ).execute()
        if rows:
            ArtistLink.insert_many(rows).on_conflict_ignore().execute()
