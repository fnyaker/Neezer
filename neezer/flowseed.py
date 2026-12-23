# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A Flow launched FROM a playlist or the favourites.

The list is the material: its own titles come first, chosen one at a time with
everything the Flow knows how to do (energy, styles, « plus comme ça », what
was just skipped). A title from outside is a guest, and it has to belong:

* **How close a title is to the list** (:func:`affinity`): the mean of its
  ``TOP`` best stored similarities to titles of the list, a missing one counting
  zero. One lucky neighbour is not enough, it must sit among several of them.
* **How close is close enough**: the list says so itself. Its own titles are
  measured the same way, each against the others, and a guest must do at least
  as well as the ``BELONGS`` share of them (leave-one-out). No fixed threshold
  works: stored scores sit at 0.9 throughout a dense genre and at 0.6 in a
  varied list. ``FLOOR`` only holds a list too short or too scattered to say.
* **How often**: at most one in ``gap(level)`` titles, from 1 in 12 at « Proche »
  to 1 in 4 at « Aventure » (Spotify's Smart Shuffle: one in three).

Once every title of the list was heard, the ones that sit next to it follow
(``FLOOR`` alone), then the ordinary Flow around the list's genres: a list of
three titles goes on like a radio. Only stored neighbours and library rows are
read: nothing here asks a provider, and with none within reach the titles that
are not on disk step aside.

Sources: Spotify, "Smart Shuffle" (newsroom, 2023-03-08: one suggestion for
three titles, playlists over 15); Google's answer on YouTube Music (the
playlist's own songs, then a radio based on them); Deezer's "Mix inspired by"
(similar titles only) against its Flow (the person's own first); Zamani et al.,
"An Analysis of Approaches Taken in the ACM RecSys Challenge 2018" and Ferraro
et al. 2018 (a short list needs content features: the sound neighbours here).
"""

import math
import random
import threading
import time

from . import dislikes
from .db import (
    Artist, PlaylistTrack, StarredTrack, Track, TrackAnalysis, TrackNeighbor, now,
)

#: Titles of the list whose neighbours are read: guests come from around them.
SAMPLE = 200
#: Guests measured against the whole list, the most often met first.
MEASURED = 300
#: Similarities averaged in a title's affinity.
TOP = 3
#: A guest does at least as well as this share of the list's own titles.
BELONGS = 0.5
#: Whatever the list says, a guest is never further than this.
FLOOR = 0.6
#: Genres of the list the Flow goes on around once it was all heard.
STYLES = 3
#: With styles chosen, a title further than this from them stays out.
STYLE_FIT = 0.05
#: How much more often the closest guest is drawn than the furthest.
GUEST_POWER = 4
#: Titles of a long list one choice looks at.
DRAWN = 400
TTL = 15 * 60
MAX = 64

_seeds = {}
_lock = threading.Lock()


def gap(level) -> int:
    """Titles of the list between two guests."""
    return 3 + round(8 * (1.0 - min(1.0, max(0.0, level))))


def affinity(sims, need) -> float:
    """``sims``: a title's similarities to the list, ``need`` how many count."""
    return sum(sorted(sims, reverse=True)[:need]) / need


class Seed:
    """One list, measured once per session."""

    def __init__(self, own):
        self.own = own  # {track id: (artist id, archived)} in the list's order
        self.guests = {}  # {track id: (artist id, affinity)}, best first
        self.bar = FLOOR
        self.styles = []


def _chunks(ids, n=500):
    ids = list(ids)
    for i in range(0, len(ids), n):
        yield ids[i : i + n]


def _rows(user, kind, ref):
    q = Track.select(Track.id, Track.artist, Track.last_modification)
    if kind == "favorites":
        q = q.join(StarredTrack, on=(StarredTrack.starred == Track.id)).where(
            StarredTrack.user == user.id).order_by(StarredTrack.date.desc())
    else:
        q = q.join(PlaylistTrack, on=(PlaylistTrack.track == Track.id)).where(
            PlaylistTrack.playlist == ref).order_by(PlaylistTrack.index)
    return Track.visible(q.where(Track.unavailable.is_null(True)), user).tuples()


def _measure(seed, user):
    own = seed.own
    ids = list(own)
    if len(ids) > SAMPLE:
        last = len(ids) - 1
        ids = [ids[round(i * last / (SAMPLE - 1))] for i in range(SAMPLE)]
    need = max(1, min(TOP, len(own) - 1))
    mine = {t: [] for t in ids}
    met = {}
    for part in _chunks(ids):
        for a, b, s in TrackNeighbor.select(
            TrackNeighbor.track, TrackNeighbor.neighbor, TrackNeighbor.score
        ).where(TrackNeighbor.track.in_(part)).tuples():
            if b in own:
                mine[a].append(float(s))
            else:
                met[b] = met.get(b, 0.0) + float(s)
    heard = sorted(affinity(v, need) for v in mine.values() if v)
    if len(heard) > TOP:
        # Titles with no vector say nothing about the others.
        seed.bar = max(FLOOR, heard[int(len(heard) * BELONGS)])
    best = sorted(met, key=met.get, reverse=True)[:MEASURED]
    sims = {}
    for part in _chunks(best):
        for a, b, s in TrackNeighbor.select(
            TrackNeighbor.track, TrackNeighbor.neighbor, TrackNeighbor.score
        ).where(TrackNeighbor.track.in_(part)).tuples():
            if b in own:
                sims.setdefault(a, []).append(float(s))
    close = {t: affinity(v, need) for t, v in sims.items()}
    close = _one_recording(seed, {t: v for t, v in close.items() if v >= FLOOR})
    artists = {}
    for part in _chunks(close):
        artists.update(Track.visible(
            Track.select(Track.id, Track.artist).where(
                Track.id.in_(part) & (Track.last_modification > 0)
                & Track.unavailable.is_null(True)), user).tuples())
    seed.guests = {t: (artists[t], v) for t, v in sorted(close.items(), key=lambda p: -p[1])
                   if t in artists}
    genres = {}
    for part in _chunks(ids):
        for (style,) in TrackAnalysis.select(TrackAnalysis.style).where(
            TrackAnalysis.track.in_(part) & TrackAnalysis.style.is_null(False)
        ).tuples():
            genres[style] = genres.get(style, 0) + 1
    seed.styles = sorted(genres, key=genres.get, reverse=True)[:STYLES]


def of(user, kind, ref, sid) -> Seed:
    """The list as this session measured it; ``None`` when it holds nothing."""
    from .db import db

    key = (id(getattr(db, "obj", None)), user.id, sid, kind, str(ref))
    with _lock:
        hit = _seeds.get(key)
    if hit is not None and time.monotonic() - hit[0] < TTL:
        return hit[1]
    own = {}
    for tid, artist, archived in _rows(user, kind, ref):
        own.setdefault(tid, (artist, archived > 0))
    seed = Seed(own) if own else None
    if seed is not None:
        _measure(seed, user)
    with _lock:
        if len(_seeds) >= MAX:
            for k in sorted(_seeds, key=lambda k: _seeds[k][0])[: MAX // 4]:
                _seeds.pop(k, None)
        _seeds[key] = (time.monotonic(), seed)
    return seed


def forget():
    with _lock:
        _seeds.clear()


def since_guest(seed, order) -> int:
    """Titles of the list since the last guest, from the queue's own order."""
    n = 0
    for tid in reversed(order):
        if tid not in seed.own:
            break
        n += 1
    return n


def _one_recording(seed, close):
    """``close`` without the other rows of a recording the list already holds
    (an album take and its single): they are its closest neighbours of all."""
    from .matching import match_key

    names = {}
    for part in _chunks(close):
        for tid, title, aid, artist in (
            Track.select(Track.id, Track.title, Track.artist, Artist.name)
            .join(Artist, on=(Track.artist == Artist.id)).where(Track.id.in_(part)).tuples()
        ):
            names[tid] = (match_key({"title": title, "artist": artist}), aid, artist)
    of_artists = {aid: name for _k, aid, name in names.values()}
    held = set()
    for part in _chunks([t for t, (aid, _on) in seed.own.items() if aid in of_artists]):
        for title, aid in Track.select(Track.title, Track.artist).where(Track.id.in_(part)).tuples():
            held.add(match_key({"title": title, "artist": of_artists[aid]}))
    out = {}
    for tid, v in sorted(close.items(), key=lambda p: -p[1]):
        key = names.get(tid, (None,))[0]
        if key is not None and key not in held:
            held.add(key)
            out[tid] = v
    return out


def next_titles(user, level, session, seed, n=1, exclude=(), recent=(), sid=None, rng=None,
                styles=(), away=False):
    """The next ``n`` titles of a Flow launched from ``seed`` (Cand objects,
    as ``discover.flow_next``). ``recent``: the queue in its order, the title
    playing last. ``away``: nothing outside the disk can play."""
    from . import discover as dc
    from . import energy as en
    from . import mix

    rng = rng or random.Random()  # nosec B311 - a draw for variety, not a secret
    memo = dc._memo(user, sid) if sid else dc._Memory()
    out = []
    # What was queued or heard is remembered: a long session outgrows what the
    # player sends, and a title chosen then replaced was not played.
    memo.played |= {t for t in exclude if t in seed.own} | {t for t, _o in session.heard}
    gone = set(exclude) | set(session.less) | memo.played
    tail = list(recent)
    if not _some_fit(seed, session.energy, styles):
        # Nothing in the list is of the asked styles or energy: the list is
        # what the person just chose, the settings stay for the next Flow.
        styles = ()
        session = dc.Session(session.heard, session.more, session.less)
    for _ in range(n):
        c = _one(user, level, session, seed, gone, tail, rng, styles, away, dc, en, mix)
        if c is None:
            break
        gone.add(c.track)
        tail.append(c.track)
        out.append(c)
    if out:
        memo.steps += 1
        dc._remember_served(user, out[:1])
    if len(out) == n:
        return out
    # The whole list was heard: the ordinary Flow, near its last titles and
    # inside its genres, as "plus comme ça" on them would have it.
    near = [t for t in seed.own if t not in session.less][-dc.ORIGIN_TITLES * 2:]
    onward = dc.Session(session.heard, near + session.more, session.less, session.energy)
    more = dc.flow_next(user, level, onward, n=n - len(out), exclude=gone, recent=tail[-6:],
                        sid=sid, rng=rng, styles=styles or tuple(seed.styles), local=away)
    return out + more


def _fits(energy, styles):
    """``fits(track id)``: is it of the asked energy and styles?"""
    from . import discover as dc
    from . import energy as en

    info = en.info()
    fit = dc._style_fit({x for x in (dc._node(s) for s in styles) if x}, 0.0) if styles else None

    def fits(tid):
        if energy is not None and not en.admits(info.energy.get(tid), tid in info.heavy, energy):
            return False
        return fit is None or fit(info.style.get(tid)) > STYLE_FIT

    return fits


def _some_fit(seed, energy, styles) -> bool:
    if energy is None and not styles:
        return True
    return any(map(_fits(energy, styles), seed.own))


def _one(user, level, session, seed, gone, recent, rng, styles, away, dc, en, mix):
    """The next title of the list, or a guest when one is due; None once the
    list and what sits next to it were heard."""
    info = en.info()
    fb = dc.feedback(user)
    disliked = dislikes.load(user)
    aim, band = dc._energy_aim(session, info.energy)
    fits = _fits(session.energy, styles)

    def wanted(tid):
        return tid not in gone and not disliked.out(tid) and fits(tid)

    own = [t for t, (_a, disk) in seed.own.items() if (disk or not away) and wanted(t)]
    # A guest skipped twice over is one guest less, then two.
    refused = sum(1 for t, o in session.heard if o < 0 and t not in seed.own)
    due = since_guest(seed, recent) >= gap(level) * (1 + refused)
    guests = {}
    if due or not own:
        bar = seed.bar if own else FLOOR
        guests = {t: v for t, (_a, v) in seed.guests.items() if v >= bar and wanted(t)}
    group = guests or own
    if not group:
        return None

    anchors = session.anchors()
    sims, _artists = dc.session_affinity(anchors, set(group))
    pull = {}
    for (tid, a), s in sims.items():
        pull[tid] = pull.get(tid, 0.0) + anchors[a] * s
    today = now()

    def score(tid):
        s = fb.get(tid, 1.0) * math.exp(dc.GAIN * pull.get(tid, 0.0))
        at = fb.last.get(tid)
        if at is not None:
            s *= dc.fatigue((today - at).total_seconds() / 3600.0)
        if aim is not None:
            e = info.energy.get(tid)
            s *= en.UNKNOWN if e is None else max(1e-6, math.exp(-(((e - aim) / band) ** 2)))
        return s * (guests[tid] ** GUEST_POWER if tid in guests else 1.0)

    artist = {**{t: a for t, (a, _v) in seed.guests.items()}, **{t: a for t, (a, _d) in seed.own.items()}}
    before = [mix.Item(t, 1.0, artist=artist.get(t), track=t) for t in recent[-6:] if t in artist]
    items = [mix.Item(t, score(t), artist=artist[t], track=t) for t in group]
    # The assembler compares every candidate: a long list is drawn from first.
    if len(items) > DRAWN:
        items = rng.sample(items, DRAWN)
    picked = mix.assemble(items, min(len(items), dc.PICK_DRAW), rng, cap=dc.PER_ARTIST, gap=3, fixed=before)
    if not picked:
        return None
    tid = picked[0].key
    c = dc.Cand(tid, 0.0 if tid in seed.own else 1.0 - guests[tid], 1.0,
                "Dans ta sélection" if tid in seed.own else "Proche de ta sélection",
                track=tid, artist=artist[tid])
    c.energy = info.energy.get(tid)
    return c
