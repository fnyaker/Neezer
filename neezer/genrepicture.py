# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A real picture for a genre: the sleeve of an album that stands for it.

The Explorer's tiles all wore the pattern a missing sleeve gets (reported
2026-12-22). Every album the library has analysed titles of votes for its genres
and the ones above them; a tile gets the sleeve of an album that is mostly that
genre, by an artist the library holds a lot of in it.

* **Nothing leaves the server**: the candidates are read from the analysis in one
  statement, and only albums whose sleeve is already known are candidates.
* **Distinct**: no two tiles share an album, nor an artist while another one is
  left. A genre with nothing left keeps the pattern: a picture seen twice names
  neither.
* **Stable**: what ranks an album is counted in coarse steps that saturate, and the
  oldest wins a tie, so a title added tonight does not change tomorrow's screen.
* Shared titles only: somebody's private upload never shows on another account.
"""

from __future__ import annotations

import threading
import time

from peewee import Case, fn

from . import genretree
from .db import Album, Track, TrackAnalysis

#: The ranking is the library's, not a screen's: once a day is enough.
TTL = 86400
#: Sleeves kept per genre: enough for every tile to find one of its own.
KEEP = 24
#: Titles of the genre past which an album stands for it no better.
ALBUM_FULL = 6
#: The same for an artist, by steps.
ARTIST_STEP, ARTIST_FULL = 8, 24
#: What one step up the tree leaves of a title's vote.
LIFT = 0.5
#: Under this share of the genre an album is of another one.
SHARE_MIN = 0.25

_lock = threading.Lock()
_ranked = (0.0, None, {})


def forget():
    """Drop the ranking (tests, or a library rebuilt from scratch)."""
    global _ranked
    with _lock:
        _ranked = (0.0, None, {})


def _candidates():
    """``{genre: [(album id, artist id), …]}``, best first."""
    from .deezer.analysis import FAMILY_LABEL

    tree = genretree.get()
    rows = (
        TrackAnalysis.select(
            TrackAnalysis.style, Track.album, Album.artist, Album.cover_md5,
            fn.COUNT(Track.id), fn.MIN(Track.created),
            fn.MAX(Case(None, ((Track.has_art, 1),), 0)),
        )
        .join(Track, on=(TrackAnalysis.track == Track.id))
        .join(Album, on=(Track.album == Album.id))
        .where(TrackAnalysis.style.is_null(False) & Track.owner.is_null(True)
               & (Track.last_modification > 0))
        .group_by(TrackAnalysis.style, Track.album, Album.artist, Album.cover_md5)
        .tuples()
    )
    albums, votes, by_artist = {}, {}, {}
    for style, album, artist, md5, n, since, art in rows:
        have = albums.setdefault(album, [0, since, artist, False])
        have[0] += n
        have[1] = min(have[1], since)
        have[3] = have[3] or bool(art) or bool(md5 and set(str(md5)) != {"0"})
        node = tree.node(style) or tree.node(FAMILY_LABEL.get(style, style))
        if node is None:
            continue
        for name, hops, firm in [(node, 0, 1.0), *tree.up(node)]:
            share = n * firm * LIFT ** hops
            votes.setdefault(name, {}).setdefault(album, [0.0, 0])
            votes[name][album][0] += share
            votes[name][album][1] += n
            key = (name, artist)
            by_artist[key] = by_artist.get(key, 0) + n
    out = {}
    for name, got in votes.items():
        ranked = []
        for album, (share, n) in got.items():
            total, since, artist, pictured = albums[album]
            if not pictured or share / total < SHARE_MIN:
                continue
            ranked.append((
                -round(4 * share / total),
                -(min(by_artist[(name, artist)], ARTIST_FULL) // ARTIST_STEP),
                -min(n, ALBUM_FULL), since, str(album), album, artist,
            ))
        ranked.sort(key=lambda r: r[:5])
        out[name] = [(r[5], r[6]) for r in ranked[:KEEP]]
    return out


def _read():
    global _ranked
    version = genretree.version()
    with _lock:
        at, seen, got = _ranked
    if seen == version and time.monotonic() - at < TTL:
        return got
    got = _candidates()
    with _lock:
        _ranked = (time.monotonic(), version, got)
    return got


def choose(names, unwanted=()):
    """``{genre: album id}`` for the genres of one screen, all different.

    ``unwanted``: the artists the person dislikes, never put on a tile. The genre
    with the fewest sleeves chooses first, or a wide one would take its only one.
    """
    ranked = _read()
    unwanted = set(unwanted)
    left = {
        name: [c for c in ranked.get(name, ()) if c[1] not in unwanted]
        for name in dict.fromkeys(names)
    }
    out, albums, artists = {}, set(), set()
    for name in sorted(left, key=lambda k: (len(left[k]), k)):
        free = [c for c in left[name] if c[0] not in albums]
        if not free:
            continue
        pick = next((c for c in free if c[1] not in artists), free[0])
        out[name] = pick[0]
        albums.add(pick[0])
        artists.add(pick[1])
    return out
