# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Search results nudged by what the person listens to.

The search's lists come in text-relevance order (Deezer's own rank, then the
library's). This module re-orders WITHIN each list, never adds or removes an
item, by a position-preserving blend::

    score(i) = 1 / log2(i + 2)  +  w * affinity(item)

The first term is the DCG position discount (Järvelin & Kekäläinen 2002): the
gap between the first two places (0.37) is wide, the gaps further down are
narrow, so the upstream order dominates at the top and the person's taste
breaks the near-ties below. It is Elasticsearch's ``function_score`` with
``boost_mode: sum`` and a capped (``max_boost``) saturating function, applied
to a rank instead of a BM25 score. Spotify re-ranks its search the same way
(a candidate list scored again with the user's features; personalisation
helps "known intent" searches most: Lalmas et al., 2018), and the strength
can follow the query's situation (NLP4MusA 2026: personalisation strength by
query type) — hence two weights:

* ``LIGHT`` 0.15 (the default): an artist listened to a lot passes ONE close
  neighbour in the top three and never the first place (0.15 < 0.37), so an
  exact match for something never heard still comes first.
* ``CAR`` 0.6 (``bias=car``): a driver types three letters; what they listen
  to reaches the first place from the top four.

``affinity`` is in [0, 1]: per artist, track and album, from the person's own
``listen_event`` rows of the last year (a listen 1, a neutral play 0.5, a
skip nothing), each title faded by how long ago it was last heard
``(1 + days/30) ^ -0.5`` and saturated ``1 - exp(-x / K)``; a like (starred
artist, album or title) is at least ``STARRED``. Three indexed statements
(~0.1 s for a 20 000-event year, read while Deezer answers), cached per
person for ``TTL`` seconds; nothing here calls the network.
"""

import datetime
import math
import threading
import time
import unicodedata

from peewee import JOIN, SQL, Case, fn

from .db import (
    Album, Artist, ListenEvent, StarredAlbum, StarredArtist, StarredTrack, Track, now,
)

#: Weight of the affinity term: the default, and the car mode's.
LIGHT = 0.15
CAR = 0.6
#: A liked artist / album / title is at least this close to the person.
STARRED = 0.7
#: Saturation constants: this much recent listening makes 63 % of an affinity.
ARTIST_K = 4.0
ALBUM_K = 3.0
TRACK_K = 2.0
#: How far back, and how many distinct titles at most (the most recent).
DAYS = 365
MAX_TITLES = 5000
#: A person's profile is read again after this many seconds.
TTL = 300.0
_MAX_USERS = 256

_cache = {}
_lock = threading.Lock()


def weight(bias) -> float:
    """The affinity weight a ``bias`` query parameter asks for."""
    return CAR if str(bias or "").strip().lower() == "car" else LIGHT


def _name_key(name):
    text = unicodedata.normalize("NFKD", str(name or "")).casefold()
    return "".join(c for c in text if not unicodedata.combining(c)).strip()


class Profile:
    """One person's affinities, keyed by Deezer id and by artist name (an
    upload or a YouTube title has no Deezer id)."""

    def __init__(self):
        self.artist = {}  # deezer id or "n:" + name -> affinity
        self.album = {}
        self.track = {}

    def artist_aff(self, deezer_id=None, name=None):
        a = self.artist.get(str(deezer_id)) if deezer_id else None
        b = self.artist.get("n:" + _name_key(name)) if name else None
        return max(a or 0.0, b or 0.0)


def _saturate(raw, k):
    return 1.0 - math.exp(-raw / k)


def build(user, today=None) -> Profile:
    """Read ``user``'s profile: three statements (the listens grouped per
    title, the liked titles, the liked artists and albums)."""
    p = Profile()
    if user is None:
        return p
    today = today or now()
    since = today - datetime.timedelta(days=DAYS)
    heard = fn.SUM(Case(None, [(ListenEvent.outcome > 0, 2)], 1))
    last = fn.MAX(ListenEvent.at)
    rows = (
        ListenEvent.select(Track.deezer_id, Artist.deezer_id, Artist.name,
                           Album.deezer_id, heard, last)
        .join(Track, on=(ListenEvent.track == Track.id))
        .join(Artist, on=(Track.artist == Artist.id))
        .switch(Track)
        .join(Album, on=(Track.album == Album.id))
        .where((ListenEvent.user == user) & (ListenEvent.at >= since)
               & (ListenEvent.outcome >= 0))
        .group_by(Track.id, Track.deezer_id, Artist.deezer_id, Artist.name, Album.deezer_id)
        .order_by(last.desc())
        .limit(MAX_TITLES)
        .tuples()
    )
    artist_raw, album_raw, track_raw = {}, {}, {}
    for tid, aid, aname, alid, halves, at in rows:
        if isinstance(at, str):  # SQLite hands an aggregate back as text
            try:
                at = datetime.datetime.fromisoformat(at)
            except ValueError:
                at = today
        days = max(0.0, (today - (at or today)).total_seconds() / 86400.0)
        # MySQL and MariaDB add up in Decimal, which takes no float.
        x = int(halves or 0) / 2.0 * (1.0 + days / 30.0) ** -0.5
        if tid:
            track_raw[str(tid)] = track_raw.get(str(tid), 0.0) + x
        if alid:
            album_raw[str(alid)] = album_raw.get(str(alid), 0.0) + x
        for key in ((str(aid),) if aid else ()) + ("n:" + _name_key(aname),):
            artist_raw[key] = artist_raw.get(key, 0.0) + x
    p.track = {k: _saturate(v, TRACK_K) for k, v in track_raw.items()}
    p.album = {k: _saturate(v, ALBUM_K) for k, v in album_raw.items()}
    p.artist = {k: _saturate(v, ARTIST_K) for k, v in artist_raw.items()}

    def floor(table, key):
        if key:
            table[key] = max(table.get(key, 0.0), STARRED)

    for tid, aid, aname in (
        StarredTrack.select(Track.deezer_id, Artist.deezer_id, Artist.name)
        .join(Track, on=(StarredTrack.starred == Track.id))
        .join(Artist, on=(Track.artist == Artist.id))
        .where(StarredTrack.user == user)
        .tuples()
    ):
        floor(p.track, str(tid) if tid else None)
        # A liked title says something of its artist too, less than a like of it.
        for key in ((str(aid),) if aid else ()) + ("n:" + _name_key(aname),):
            p.artist[key] = max(p.artist.get(key, 0.0), STARRED / 2)
    # The liked artists and the liked albums' artists, in one statement.
    liked_artists = StarredArtist.select(
        StarredArtist.starred.alias("aid"), SQL("NULL").alias("alid")
    ).where(StarredArtist.user == user)
    liked_albums = (
        StarredAlbum.select(Album.artist.alias("aid"), Album.id.alias("alid"))
        .join(Album, on=(StarredAlbum.starred == Album.id))
        .where(StarredAlbum.user == user)
    )
    union = (liked_artists | liked_albums).alias("liked")
    for aid, aname, alid in (
        Artist.select(Artist.deezer_id, Artist.name, Album.deezer_id)
        .join(union, on=(Artist.id == union.c.aid))
        .join(Album, JOIN.LEFT_OUTER, on=(Album.id == union.c.alid))
        .tuples()
    ):
        if alid:  # a liked album: the album, and its artist a little
            floor(p.album, str(alid))
            for key in ((str(aid),) if aid else ()) + ("n:" + _name_key(aname),):
                p.artist[key] = max(p.artist.get(key, 0.0), STARRED / 2)
        else:
            floor(p.artist, str(aid) if aid else None)
            floor(p.artist, "n:" + _name_key(aname))
    return p


def profile(user) -> Profile:
    """``build(user)``, kept ``TTL`` seconds per person."""
    if user is None:
        return Profile()
    key = str(getattr(user, "id", user))
    clock = time.monotonic()
    with _lock:
        hit = _cache.get(key)
        if hit and clock - hit[0] < TTL:
            return hit[1]
    p = build(user)
    with _lock:
        if len(_cache) >= _MAX_USERS:
            _cache.pop(min(_cache, key=lambda k: _cache[k][0]))
        _cache[key] = (clock, p)
    return p


def clear():
    with _lock:
        _cache.clear()


def _artists_of(item):
    out = []
    for a in (item.get("artists") or []) + [item.get("artist") or {}]:
        if isinstance(a, dict):
            out.append((a.get("deezer_id"), a.get("name")))
    return out


def track_affinity(p, t):
    best = p.track.get(str(t.get("deezer_id") or ""), 0.0)
    for did, name in _artists_of(t):
        best = max(best, p.artist_aff(did, name))
    alb = t.get("album") or {}
    if alb.get("deezer_id"):
        best = max(best, p.album.get(str(alb["deezer_id"]), 0.0))
    return best


def album_affinity(p, a):
    best = p.album.get(str(a.get("deezer_id") or ""), 0.0)
    art = a.get("artist") or {}
    return max(best, p.artist_aff(art.get("deezer_id"), art.get("name")))


def artist_affinity(p, a):
    return p.artist_aff(a.get("deezer_id"), a.get("name"))


def rerank(items, affinity, w):
    """``items`` re-ordered by ``1/log2(i+2) + w * affinity(item)``; ties keep
    the upstream order. Same items, same count."""
    if not items or w <= 0:
        return items
    scored = []
    for i, x in enumerate(items):
        try:
            a = min(1.0, max(0.0, float(affinity(x)))) if isinstance(x, dict) else 0.0
        except Exception:
            a = 0.0
        scored.append((-(1.0 / math.log2(i + 2) + w * a), i, x))
    scored.sort(key=lambda s: (s[0], s[1]))
    return [x for _, _, x in scored]


def apply(result, user, bias=None):
    """Re-rank the tracks, artists and albums of a search ``result`` (a dict
    of lists) in place for ``user``; returns ``result``. A person with no
    history gets the upstream order unchanged."""
    p = profile(user)
    if not (p.artist or p.album or p.track):
        return result
    w = weight(bias)
    for key, fn_ in (("tracks", track_affinity), ("artists", artist_affinity),
                     ("albums", album_affinity)):
        if result.get(key):
            result[key] = rerank(result[key], lambda x, f=fn_: f(p, x), w)
    return result
