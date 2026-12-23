# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a style sounds like, from a source that lets nobody listen first.

Deezer's 30 s excerpts let the Explorer HEAR a title before it shows it
(``deezer/explorer.py``). Another source has the playlists people named after the
style, and what they agree on: artists that share playlists share a genre
(Baccigalupo, Plaza and Donaldson, « Uncovering Affinity of Artists to Multiple
Genres from Social Behaviour Data », ISMIR 2008), and the number of playlists that
hold a title is the usual ranking when only a playlist's name is known (RecSys
Challenge 2018). So: ``LISTS`` playlists NAMED after the style, their titles ranked
by how many hold the title, then its artist.

One search and one request per playlist for a style, whatever the level and whoever
asks, kept ``KEPT`` seconds. A title this server has archived was analysed: that
verdict decides, and no vote.
"""

import hashlib
import json
import logging
import re
import time
import unicodedata

from flask import current_app

from . import genretree, matching
from .loggable import loggable
from .providers.errors import ProviderError, ProviderUnavailable

logger = logging.getLogger(__name__)

LISTS = 6
#: The same people keep the same lists for weeks.
KEPT = 7 * 86400
#: At most this many titles of one playlist, the most agreed on.
SHOWN = 40
#: A level asks (the title in this many lists, or its artist in that many). The
#: next one takes over while fewer than ENOUGH titles pass.
AGREED = {1: (2, 3), 2: (2, 2), 3: (1, 2), 4: (0, 1), 5: (0, 0)}
ENOUGH = 10

#: Words of a playlist's title that say nothing of what is in it.
_FILLER = frozenset(
    "a all and best by classic classics essential essentials ever hit hits la le les mix music musique new of "
    "playlist song songs the time top ultimate".split()
)


def offered(provider) -> bool:
    """Whether this source can be asked for playlists by name."""
    from .providers.base import Provider

    return type(provider).search_playlists is not Provider.search_playlists


def _words(text):
    text = "".join(c for c in unicodedata.normalize("NFKD", str(text or "").lower()) if not unicodedata.combining(c))
    return re.findall(r"[a-z0-9]+", text)


def _strays(title, names):
    """How many words of ``title`` are about something else than the style, or
    None when it does not name it (« House of Gucci » has two)."""
    words = _words(title)
    for name in names:
        n = len(name)
        if any(words[i:i + n] == name for i in range(len(words) - n + 1)):
            return sum(1 for w in words if w not in name and w not in _FILLER and not w.isdigit())
    return None


def sweep(provider, style, wait=lambda: True, report=lambda lists, done, total: None):
    """``[{"id", "title", "tracks": [TrackHit]}]``, closest name first. ``wait()``
    False stops it there; ``report`` is told after each one."""
    # « Disco / funk » is a label of the tree: either word names it.
    names = [w for w in (_words(part) for part in str(style).split("/")) if w]
    if not wait():
        return []
    found = provider.search_playlists(" ".join(str(style).replace("/", " ").split()), limit=20) or []
    ranked = sorted(
        ((strays, n, p) for n, p in enumerate(found) if p.get("ref")
         for strays in [_strays(p.get("title"), names)] if strays is not None),
        key=lambda r: r[:2],
    )[:LISTS]
    out, failed = [], None
    report(out, 0, len(ranked))
    for done, (_strayed, _n, p) in enumerate(ranked, 1):
        if not wait():
            return out
        try:
            tracks = [{k: v for k, v in hit.items() if k != "offers"} for hit in provider.playlist_titles(p["ref"])]
        except ProviderError as exc:
            if getattr(exc, "retry_in", None):
                raise  # it asked to be left alone
            failed, tracks = exc, []
        if tracks:
            out.append({"id": str(p["ref"]), "title": str(p.get("title") or "")[:200], "tracks": tracks})
        report(out, done, len(ranked))
    if not out and failed is not None:
        raise ProviderUnavailable(str(failed), provider=provider.id) from failed
    return out


# -- the vote ------------------------------------------------------------------------------


def _artist(hit):
    return " ".join(_words(((hit.get("artists") or [{}])[0] or {}).get("name")))


def _title(hit):
    return matching.match_key({"title": hit.get("title"), "artist": _artist(hit)})


def _verdicts(provider_id, refs):
    """``{ref: (style, confidence)}`` of the titles this server has analysed."""
    from .db import TrackAnalysis, TrackSource

    out, refs = {}, list(refs)
    for i in range(0, len(refs), 400):
        out.update(
            (ref, (style, float(conf or 0)))
            for ref, style, conf in TrackSource.select(
                TrackSource.ref, TrackAnalysis.style, TrackAnalysis.style_confidence)
            .join(TrackAnalysis, on=(TrackAnalysis.track == TrackSource.track))
            .where((TrackSource.provider == provider_id) & TrackSource.ref.in_(refs[i:i + 400])
                   & TrackAnalysis.style.is_null(False))
            .tuples()
        )
    return out


def ranked(provider_id, style, level, lists):
    """The lists as one level shows them: ``[{"id", "title", "tracks": [(hit,
    verdict or None)]}]``, a title once, the most agreed on first."""
    from .deezer import explorer

    target = genretree.get().node(style)
    max_dist, min_conf = explorer.style_limits(level)
    by_title, by_artist = {}, {}
    for n, one in enumerate(lists):
        for hit in one["tracks"]:
            by_title.setdefault(_title(hit), set()).add(n)
            by_artist.setdefault(_artist(hit), set()).add(n)
    heard = _verdicts(provider_id, {str(h["ref"]) for one in lists for h in one["tracks"]})
    # A list that agrees with no other on anybody is about something else.
    akin = {n for named, held in by_artist.items() if named and len(held) > 1 for n in held}

    def score(n, hit):
        """None: heard here, and it is not this style."""
        verdict = heard.get(str(hit["ref"]))
        if verdict is not None and verdict[1] >= min_conf:
            node = genretree.get().node(verdict[0])
            if node is None or genretree.distance(node, target) > max_dist:
                return None
            return (9, 9, 1), (node, verdict[1])
        return (len(by_title[_title(hit)]), len(by_artist[_artist(hit)]) if _artist(hit) else 0, int(n in akin)), None

    rows = []
    seen = set()
    for n, one in enumerate(lists):
        for hit in one["tracks"]:
            got, key = score(n, hit), _title(hit)
            if got is not None and key not in seen:
                seen.add(key)
                rows.append((n, hit, *got))
    kept = rows
    for asked in range(level, max(AGREED) + 1):
        titles, artists = AGREED[asked]
        kept = [r for r in rows if r[2][2] or not artists]
        if titles or artists > 1:
            kept = [r for r in kept if (titles and r[2][0] >= titles) or r[2][1] >= artists]
        if len(kept) >= ENOUGH:
            break
    out = []
    for n, one in enumerate(lists):
        mine = sorted((r for r in kept if r[0] == n), key=lambda r: r[2][:2], reverse=True)[:SHOWN]
        if mine:
            out.append({"id": one["id"], "title": one["title"], "tracks": [(r[1], r[3]) for r in mine]})
    return out


# -- kept for everybody ----------------------------------------------------------------------


def _key(provider_id, style):
    digest = hashlib.blake2b(genretree.fold(style).encode("utf-8"), digest_size=8).hexdigest()
    return f"style-lists-{provider_id}-{digest}"


def kept(provider_id, style):
    """What the last sweep brought, or None: never asked, or too long ago."""
    store = getattr(current_app, "cache", None)
    try:
        key = _key(provider_id, style)
        if store is None or not store.has(key):
            return None
        data = json.loads(store.get_value(key))
        if data["style"] == style and 0 <= time.time() - float(data["at"]) <= KEPT:
            return data["lists"]
    except Exception:
        logger.debug("unreadable playlists of %s", loggable(style), exc_info=True)
    return None


def keep(provider_id, style, lists):
    store = getattr(current_app, "cache", None)
    if store is not None:
        store.set(_key(provider_id, style), json.dumps(
            {"at": time.time(), "style": style, "lists": lists}, separators=(",", ":")).encode("utf-8"))
