# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What to play next and what to recommend, from what a person listens to and
loves, at the distance from it they asked for.

**The taste profile** (``profile``) is read from the database in a handful of
grouped statements: the person's OWN ``listen_event`` log (ACT-R activation,
``neezer/listening.py``: a listen weighs 1, a neutral change 0.5, a skip is
kept apart), every star counts more (a starred track +2.5, album +3, artist
+5), and — only for the admin of an upgraded server, until 200 events of their
own — the shared ``Track.play_count`` (``log1p``, faded by how long ago the
track was last heard). The genres follow from the served verdicts, carried up
the genre tree so that a person who plays frenchcore also leans, less, toward
hardcore.

**One person, one profile.** The shared ``Track.play_count`` is not anybody's
history: it counts every account on the server, and a guest used to inherit the
whole house's taste from it. It completes ONLY the admin's profile, and only
until that account has ``LEGACY_UNTIL`` events of its own — the upgraded server
whose only listener predates the log, and nobody else (the same rule
``releases.listened_refs`` follows).

**Candidates** each carry an estimated DISTANCE from that taste, 0 (what the
person already plays) to 1 (as far from it as the library goes):

=========================================  ===========
where it comes from                        distance
=========================================  ===========
a favourite or much played title (known)   0
an unplayed title of a loved artist        0.12
a neighbour by sound (``track_neighbor``)  0.08 - 0.45
an artist the provider lists as close      0.28 - 0.70 (less known: further)
an artist close to one of those (2nd hop)  0.50 - 0.85
their most played titles, not in library   + 0.10 (at most 0.97)
the library's unplayed titles, by genre    0.45 - 0.95 (tree distance)
the library's unplayed titles, no genre    0.75
=========================================  ===========

**The discovery level** ``d`` (0 to 1, one per person, the Flow's slider) picks
from them: a candidate weighs ``exp(-((distance - d) / 0.18)²)`` times how much
the taste backs it, times a seeded jitter (``seed``: "Rafraîchir" changes the
draw, the hour does not). The Flow keeps a share of KNOWN titles that falls
from 70 % at 0 to none at 1 (``known_share``), and a known title weighs less
the more often and the more recently it was heard (``satiation``, ``fatigue``). Never more than two titles of one artist in a
list, nothing twice (``matching.match_key``), nothing played in the last 20
minutes, no artist the person muted.

Everything is a read of what is already stored — the providers are asked by
``releases.py``'s background job, never here — so a screen costs a few indexed
statements whatever Deezer is doing, and with no embeddings, no provider and no
genre at all the library's own plays still answer.
"""

import datetime
import math
import random
import threading
import time

from . import catalogues, dislikes, genretree, listening, mix
from .db import (
    Album, Artist, ArtistLink, ArtistRelease, ArtistTop, StarredAlbum,
    StarredArtist, StarredTrack, Track, TrackAnalysis, TrackNeighbor, UserTaste,
    now,
)
from .numparse import read_float

#: The discovery level a person who never moved the slider gets.
DEFAULT_LEVEL = 0.35
#: The four named steps of the slider (the value itself is continuous).
STEPS = (("Proche", 0.0), ("Voisin", 0.25), ("Exploration", 0.5), ("Aventure", 0.75))
#: How wide a band around the level a candidate is still considered.
BAND = 0.18
#: Known share of the Flow: ``KNOWN_AT_0`` at level 0, falling as
#: ``(1 - level) ** KNOWN_CURVE`` to nothing at 1 (70 % at 0, 45 % at 0.25,
#: 38 % at the default, 25 % at 0.5, 9 % at 0.75, 0 at 1). It used to fall in a
#: straight line from 80 % to 20 %: "Aventure" still drew a known title one
#: pick in three, and the default more than one in two (tests/test_flow_discovery.py).
KNOWN_AT_0, KNOWN_CURVE = 0.7, 1.5
#: Titles of one artist per list.
PER_ARTIST = 2
#: A play this long ago weighs a third of today's.
PLAY_FADE_DAYS = 45.0
SEEDS = 30
#: A track heard less long ago than this is not offered again.
RECENT = 20 * 60
#: The profile of a person is kept this long (seconds).
PROFILE_TTL = 120
#: The library rows sampled for the genre candidates (unplayed titles): this
#: many random starting points in the index, this many rows from each.
GENRE_STARTS = 4
GENRE_RUN = 400
#: Below this many events of their own, a person's profile is completed by
#: the shared play counters (a server upgraded from before the log).
LEGACY_UNTIL = 200
#: A known title heard ``h`` hours ago weighs ``1 - a·exp(-h/τ) - b·exp(-h/τ')``
#: as much: a tenth just after, a third 3 h later, 0.8 a day later, 0.93 after
#: three days. One fast and one slow recovery, because the boredom of a title
#: heard this morning and the satiation of a title heard all week are two
#: things (Kapoor et al., "Just in time recommendations: modeling the dynamics
#: of boredom", WSDM 2015; Benson, Kumar & Tomkins, "Modeling user consumption
#: sequences", WWW 2016). It used to be a quarter for 3 h, then nothing: in a
#: ten-hour Flow a title heard at noon came back at full weight at 3 pm.
FATIGUE_FAST = (0.6, 8.0)
FATIGUE_SLOW = (0.3, 48.0)
#: A title heard this many times weighs ``1/sqrt(2)`` as much, and so on: the
#: liking for a title rises with the first hearings and then falls with
#: overexposure (the mere-exposure inverted U: Sguerra, Tran, Hennequin et al.,
#: "Ex2Vec", 2023, and "Discovery dynamics", 2022). The titles a person loops
#: no longer take every known pick (``satiation``: stronger with the level).
SATIATION_PLAYS = 10.0
SATIATION_SLOPE = 1.5
#: Known titles: the best by affinity drawn from this many.
KNOWN_POOL = 600
#: Close artists (``link_distance``): how far the least known lies beyond the
#: best known at the same place in the provider's list, the weight of a second
#: hop, the step from an artist's library titles to its catalogue ones, and
#: the obscurity of an artist whose fan count was never told.
OBSCURE_STEP = 0.20
HOP_WEIGHT = 0.7
CATALOGUE_STEP = 0.10
OBSCURE_UNKNOWN = 0.3
#: The Flow's draw inside the band: low enough that the band decides, high
#: enough that two refreshes differ.
BAND_TEMPERATURE = 0.4

_cache = {}
_cache_lock = threading.Lock()


# -- the person's level ----------------------------------------------------------


def level_of(user) -> float:
    row = UserTaste.get_or_none(UserTaste.user == user)
    return float(row.discovery) if row is not None and row.discovery is not None else DEFAULT_LEVEL


def set_level(user, value) -> float:
    value = clamp(value)
    save_taste(user, discovery=value)
    return value


def save_taste(user, **fields):
    """Write a person's ``user_taste`` row, creating it the first time (an
    update first, then an insert: the same on every engine)."""
    from .db import db

    fields["updated"] = now()
    if UserTaste.update(**fields).where(UserTaste.user == user).execute():
        return
    try:
        with db.atomic():
            UserTaste.create(user=user, **fields)
    except Exception:  # created meanwhile by another request
        UserTaste.update(**fields).where(UserTaste.user == user).execute()


def clamp(value) -> float:
    try:
        return read_float(value, 0.0, 1.0)
    except ValueError:
        raise ValueError("the discovery level is a number from 0 to 1") from None


def step_name(level) -> str:
    name = STEPS[0][0]
    for label, start in STEPS:
        if level >= start:
            name = label
    return name


# -- the taste profile ------------------------------------------------------------


class Taste:
    def __init__(self):
        self.tracks = {}  # track id -> weight
        self.artists = {}  # artist id -> weight
        self.albums = {}  # album id -> weight
        self.genres = {}  # served style -> weight (with the tree's ancestors)
        # The RAW style weight behind `genres`, before the tree lift: what the
        # Explorer's parent list needs (a leaf must climb to its parent, not be
        # counted twice through an already-lifted ancestor). Keyed by tree node
        # (or by the stored spelling when the tree does not know it); value is
        # [weight, tracks, confidence_weight, confidence_sum].
        self.style_stats = {}
        self.style_nodes = {}  # raw key -> tree node, or None for an unknown style
        self.style_total = 0.0  # weight of every weighted title, analysed or not
        self.style_known = 0.0  # weight whose verdict is a node of the tree
        self.style_unknown = 0.0  # weight whose verdict the tree does not know
        self.played = set()  # every track ever played
        self.starred_tracks = set()
        self.starred_artists = set()
        self.starred_albums = set()
        self.artist_names = {}  # artist id -> name
        self.artist_refs = {}  # artist id -> Deezer id; refs() for any source
        self.catalogues = [catalogues.LEGACY]  # whose releases, neighbours and tops are read
        self.history = listening.History()  # skips, last heard
        self.dislikes = dislikes.Dislikes()
        self.focus = None  # a style-scoped Flow: the stored spellings of its genres
        self.links_memo = {}  # provider -> _links(), read once per profile
        self.refs_memo = {}

    def refs(self, provider):
        """``{artist id: ref}`` on that source, of the artists that weigh here."""
        if provider == catalogues.LEGACY:
            return self.artist_refs
        if provider not in self.refs_memo:
            wanted = {*self.top_artists(400), *self.starred_artists}
            self.refs_memo[provider] = catalogues.artist_refs(provider, wanted)
        return self.refs_memo[provider]

    def top_artists(self, n):
        return [a for a, _ in sorted(self.artists.items(), key=lambda p: -p[1])[:n]]

    def top_genres(self, n):
        return sorted(self.genres.items(), key=lambda p: -p[1])[:n]


def _fade(when, today):
    if when is None:
        return 1.0 / 3.0
    age = max(0.0, (today - when).total_seconds() / 86400.0)
    return 1.0 / 3.0 + 2.0 / 3.0 * math.exp(-age / PLAY_FADE_DAYS)


def _visible(query, user):
    if user is None or user.admin:
        return query
    return query.where(Track.owner.is_null(True) | (Track.owner == user.id))


def _normalise(weights):
    top = max(weights.values(), default=0.0)
    if top > 0:
        for k in weights:
            weights[k] /= top


def profile(user, fresh=False) -> Taste:
    # The database is part of the key: a test (or a process that swaps its
    # database) must never read a taste built from another one's rows, even
    # when both happen to use the same user id.
    from .db import db

    key = (getattr(user, "id", None), id(getattr(db, "obj", None)))
    if not fresh:
        with _cache_lock:
            hit = _cache.get(key)
        if hit is not None and time.monotonic() - hit[0] < PROFILE_TTL:
            return hit[1]
    taste = _build(user)
    with _cache_lock:
        _cache[key] = (time.monotonic(), taste)
    return taste


#: Styles one Flow may be set to, and how long a style profile is kept.
STYLES_MAX = 6
_style_profiles = {}


def style_names(nodes):
    """Every spelling ``TrackAnalysis.style`` may hold for these genres and all
    that sit under them: the names, and the engine's family ids."""
    from .deezer.analysis import FAMILIES

    tree = genretree.get()
    names = set(nodes)
    for n in nodes:
        names.update(a for a, _h, _f in tree.down(n))
    names.update(fid for fid, label, _arch, _fn in FAMILIES if label in names)
    return names


def style_taste(user, styles):
    """The person's taste restricted to a style: what THEY like inside it.

    ``styles`` are genre names (any level of the tree; a branch means all of it).
    The tracks, artists and albums that carry weight are kept only when their
    served genre is inside one of the branches, and the genres become the
    chosen ones — so everything downstream (the known titles, the sound
    neighbours of those, the library's unplayed titles by TREE DISTANCE from the
    style, the discovery level's band) works unchanged, only around the style
    instead of around the whole taste. A style the person never played gives an
    empty taste: the Flow then rests on the library's titles of that genre."""
    tree = genretree.get()
    nodes = []
    for name in styles or ():
        n = tree.node(str(name))
        if n is not None and n not in nodes:
            nodes.append(n)
    nodes = nodes[:STYLES_MAX]
    if not nodes:
        return profile(user)
    uid = getattr(user, "id", None)
    from .db import db

    key = (id(getattr(db, "obj", None)), uid, tuple(nodes))
    hit = _style_profiles.get(key)
    if hit is not None and time.monotonic() - hit[0] < PROFILE_TTL:
        return hit[1]
    base = profile(user)
    t = Taste()
    for field in ("played", "starred_tracks", "starred_artists", "starred_albums",
                  "history", "dislikes", "catalogues"):
        setattr(t, field, getattr(base, field))
    keep = set()
    ids = list(base.tracks)
    for i in range(0, len(ids), 500):
        for tid, style in TrackAnalysis.select(TrackAnalysis.track, TrackAnalysis.style).where(
            TrackAnalysis.track.in_(ids[i : i + 500]) & TrackAnalysis.style.is_null(False)
        ).tuples():
            if any(genretree.within(style, n) for n in nodes):
                keep.add(tid)
    t.tracks = {k: base.tracks[k] for k in keep}
    artists = set()
    albums = set()
    kept = list(keep)
    for i in range(0, len(kept), 500):
        for aid, alid in Track.select(Track.artist, Track.album).where(
            Track.id.in_(kept[i : i + 500])
        ).tuples():
            artists.add(aid)
            albums.add(alid)
    t.artists = {a: w for a, w in base.artists.items() if a in artists}
    t.albums = {a: w for a, w in base.albums.items() if a in albums}
    t.artist_names = {a: n for a, n in base.artist_names.items() if a in t.artists}
    t.artist_refs = {a: n for a, n in base.artist_refs.items() if a in t.artists}
    t.genres = {n: 1.0 for n in nodes}
    t.focus = style_names(nodes)
    for weights in (t.tracks, t.artists, t.albums):
        _normalise(weights)
    if len(_style_profiles) > 64:
        _style_profiles.clear()
    _style_profiles[key] = (time.monotonic(), t)
    return t


def invalidate(user=None):
    try:
        from .deezer import explorer

        explorer._forget_pool()
    except Exception:  # nosec B110 - nothing to forget; the caches below still clear
        pass
    _style_profiles.clear()
    with _cache_lock:
        if user is None:
            _cache.clear()
            _feedback_cache.clear()
        else:
            uid = getattr(user, "id", user)
            for cache in (_cache, _feedback_cache):
                for k in [k for k in cache if k[0] == uid]:
                    cache.pop(k, None)
    if user is None:
        # Everything forgotten (a test's new database, the explorer's settings):
        # the sessions' starts and what they served go too.
        forget_memory()


def _build(user) -> Taste:
    t = Taste()
    today = now()
    # The person's OWN listening (neezer/listening.py): ACT-R activation of
    # each title, skips kept apart.
    hist = listening.history(user, today) if user is not None else listening.History()
    t.history = hist
    t.dislikes = dislikes.load(user) if user is not None else dislikes.Dislikes()
    t.catalogues = catalogues.sources(user)
    for tid, a in hist.track.items():
        t.played.add(tid)
        t.tracks[tid] = t.tracks.get(tid, 0.0) + a
    for aid, a in hist.artist.items():
        t.artists[aid] = t.artists.get(aid, 0.0) + a
    for alid, a in hist.album.items():
        t.albums[alid] = t.albums.get(alid, 0.0) + a
    _normalise(t.tracks)
    _normalise(t.artists)
    _normalise(t.albums)
    # A server upgraded from before the log has only the shared counters. They
    # count EVERY account on the server, so only the admin's profile may use
    # them — the upgraded single-owner server — and only until that account has
    # enough events of its own. A guest's blank profile stays blank (one person,
    # one profile); `releases.listened_refs` follows the same rule.
    admin = bool(user is not None and getattr(user, "admin", False))
    legacy = max(0.0, 1.0 - hist.events / LEGACY_UNTIL) if admin else 0.0
    if legacy > 0:
        lt, la, lal = {}, {}, {}
        # Even the admin does not inherit the play counts of somebody else's
        # private upload: the shared counters may be the house's, never a
        # person's own files.
        rows = _visible(
            Track.select(Track.id, Track.artist, Track.album, Track.play_count, Track.last_play)
            .where((Track.play_count > 0) | Track.last_play.is_null(False)),
            user,
        )
        if user is not None:
            rows = rows.where(Track.owner.is_null(True) | (Track.owner == user.id))
        for tid, aid, alid, plays, last in rows.tuples():
            w = math.log1p(max(1, plays or 0)) * _fade(last, today)
            t.played.add(tid)
            lt[tid] = lt.get(tid, 0.0) + w
            la[aid] = la.get(aid, 0.0) + w
            lal[alid] = lal.get(alid, 0.0) + w
        for mine, old in ((t.tracks, lt), (t.artists, la), (t.albums, lal)):
            _normalise(old)
            for k, w in old.items():
                mine[k] = mine.get(k, 0.0) + legacy * w
    if user is not None:
        for tid, aid, alid, date in (
            Track.select(Track.id, Track.artist, Track.album, StarredTrack.date)
            .join(StarredTrack, on=(StarredTrack.starred == Track.id))
            .where(StarredTrack.user == user)
            .tuples()
        ):
            w = 2.5 * _fade(date, today)
            t.starred_tracks.add(tid)
            t.tracks[tid] = t.tracks.get(tid, 0.0) + w
            t.artists[aid] = t.artists.get(aid, 0.0) + w
            t.albums[alid] = t.albums.get(alid, 0.0) + w
        for alid, aid in (
            Album.select(Album.id, Album.artist)
            .join(StarredAlbum, on=(StarredAlbum.starred == Album.id))
            .where(StarredAlbum.user == user)
            .tuples()
        ):
            t.starred_albums.add(alid)
            t.albums[alid] = t.albums.get(alid, 0.0) + 3.0
            t.artists[aid] = t.artists.get(aid, 0.0) + 2.0
        for aid, in (
            StarredArtist.select(StarredArtist.starred).where(StarredArtist.user == user).tuples()
        ):
            t.starred_artists.add(aid)
            t.artists[aid] = t.artists.get(aid, 0.0) + 5.0
    # A title or an artist the person said they do not like is not part of
    # their taste, however often it played.
    for tid in t.dislikes.tracks | set(t.dislikes.artist_tracks):
        t.tracks.pop(tid, None)
    if t.dislikes.artists:
        for aid in t.dislikes.artists:
            t.artists.pop(aid, None)
        for (alid,) in Album.select(Album.id).where(Album.artist.in_(list(t.dislikes.artists))).tuples():
            t.albums.pop(alid, None)
    # The genres of what is loved, in ONE statement: the analysis joined to the
    # tracks that carry a weight (played, or starred by this person). The same
    # rows also keep the RAW style weights the Explorer's parent list needs.
    if t.tracks:
        q = TrackAnalysis.select(
            TrackAnalysis.track, TrackAnalysis.style, TrackAnalysis.style_confidence
        ).where(TrackAnalysis.style.is_null(False))
        tree = genretree.get()
        weighted = list(t.tracks)
        rows = []
        for i in range(0, len(weighted), 500):
            rows += list(q.where(TrackAnalysis.track.in_(weighted[i : i + 500])).tuples())
        for tid, style, conf in rows:
            w = t.tracks.get(tid)
            if not w:
                continue
            raw = (style or "").strip()
            if not raw:
                continue
            t.genres[raw] = t.genres.get(raw, 0.0) + w
            node = tree.node(raw)
            key = node or raw
            entry = t.style_stats.get(key)
            if entry is None:
                entry = t.style_stats[key] = [0.0, 0, 0.0, 0.0]
                t.style_nodes[key] = node
            entry[0] += w
            entry[1] += 1  # one analysis row per track: no double count
            try:
                c = float(conf or 0.0)
            except (TypeError, ValueError):
                c = 0.0
            if c > 0.0:
                entry[2] += w
                entry[3] += w * c
            if node is not None:
                t.style_known += w
            else:
                t.style_unknown += w
        # A person who plays frenchcore also leans, less, toward hardcore.
        lifted = dict(t.genres)
        for style, w in t.genres.items():
            node = tree.node(style)
            if node is None:
                continue
            for up, hops, firm in tree.up(node):
                if hops > 3:
                    break
                lifted[up] = lifted.get(up, 0.0) + w * firm * (0.5 ** hops)
        t.genres = lifted
    t.style_total = sum(w for w in t.tracks.values() if w > 0)
    if t.artists:
        top = t.top_artists(400)
        for aid, name, dz in Artist.select(Artist.id, Artist.name, Artist.deezer_id).where(
            Artist.id.in_(top)
        ).tuples():
            t.artist_names[aid] = name
            if dz:
                t.artist_refs[aid] = str(dz)
    for weights in (t.tracks, t.artists, t.albums, t.genres):
        _normalise(weights)
    return t


# -- the Explorer's parent styles ---------------------------------------------------
#
# "What do I actually listen to?" cannot answer with a leaf: a person who plays
# Boogie lives in Disco/funk, and a top ten made of `Boogie`, `Italo disco`,
# `Nu disco` would be the same shelf split three ways. So the RAW style weights
# (before `_build` lifts them) are each carried to their nearest MEANINGFUL
# parent — a node with two children or more, an engine family, or a root —
# merged, and only then ranked. A one-child chain of plain labels climbs past
# itself to the first node that is a real shelf (or to the family).
#
# Nothing is invented: the weights exist only for titles the person played or
# starred, and a style the tree does not know is kept under its own name rather
# than dropped or mapped to a cousin.

#: How many parent styles the Explorer shows, and how many the scale keeps.
STYLES_TOP = 10
STYLES_SCALE_MAX = 60
#: A parent is meaningfully a parent with this many children...
PARENT_CHILDREN = 2
#: ...unless it is an engine family or a root, which stand on their own.


def lift_style(tree, node):
    """The nearest meaningful PARENT of ``node`` (see the note above).

    ``node`` itself is kept when it already is one; else its firmest parent is
    tried, and a one-child chain is climbed until it reaches a branching node, a
    family or a root. ``None`` in, ``None`` out.
    """
    cur = node
    seen = set()
    for _ in range(16):
        if cur is None or cur in seen:
            return cur
        seen.add(cur)
        kids = tree.children.get(cur, ())
        if kids and (len(kids) >= PARENT_CHILDREN or genretree.is_family(cur)):
            return cur
        parents = tree.parents.get(cur, ())
        if not parents:
            return cur
        cur = sorted(parents, key=lambda p: (-p[1], p[0]))[0][0]
    return cur


def _family_name(tree, node):
    """The engine family's display label for a node, or None."""
    from .deezer.analysis import FAMILY_LABEL

    fid = tree.family(node) if node in tree.nodes else None
    if fid is None:
        return None
    return FAMILY_LABEL.get(fid, fid)


def parent_styles(user, n=STYLES_TOP, taste=None):
    """The ``n`` parent styles this person listens to most, with the scale.

    Returns the Explorer's payload (``styles``, ``scale``, ``analysed``,
    ``unknown``, ``tracks``, ``source``, ``generated``). An account with no
    history or no analysed title gets an empty list and a ``source`` that says
    which: a library style is never presented as the person's taste.
    """
    taste = taste if taste is not None else profile(user)
    tree = genretree.get()
    merged = {}

    for key, (weight, count, conf_w, conf_sum) in taste.style_stats.items():
        node = taste.style_nodes.get(key)
        target = lift_style(tree, node) if node is not None else key
        got = merged.get(target)
        if got is None:
            got = merged[target] = {
                "weight": 0.0, "tracks": 0, "conf_w": 0.0, "conf_sum": 0.0,
            }
        got["weight"] += weight
        got["tracks"] += count
        got["conf_w"] += conf_w
        got["conf_sum"] += conf_sum

    top_weight = max((m["weight"] for m in merged.values()), default=0.0)
    total = sum(m["weight"] for m in merged.values())
    rows = []
    for name, m in merged.items():
        known = name in tree.nodes
        parents = sorted(tree.parents.get(name, ()), key=lambda p: (-p[1], p[0]))
        kids = tree.children.get(name, ())
        rows.append({
            "name": name,
            "parent": parents[0][0] if parents else None,
            "family": _family_name(tree, name) if known else None,
            "tracks": m["tracks"],
            "weight": round(m["weight"] / top_weight, 4) if top_weight > 0 else 0.0,
            "confidence": round(m["conf_sum"] / m["conf_w"], 3) if m["conf_w"] > 0 else 0.0,
            "leaf": (not known) or (not kids),
            "children": len(kids) if known else 0,
            "_raw": m["weight"],
        })
    rows.sort(key=lambda r: (-r["_raw"], -r["tracks"], r["name"]))
    scale = [
        {"name": r["name"], "weight": r["weight"],
         "share": round(r["_raw"] / total, 4) if total > 0 else 0.0}
        for r in rows[:STYLES_SCALE_MAX]
    ]
    try:
        limit = max(0, min(int(n), STYLES_TOP))
    except (TypeError, ValueError):
        limit = STYLES_TOP
    styles = rows[:limit]
    return {
        "styles": [{k: v for k, v in r.items() if k != "_raw"} for r in styles],
        "scale": scale,
        "analysed": round(
            (taste.style_known + taste.style_unknown) / taste.style_total, 3
        ) if taste.style_total > 0 else 0.0,
        "unknown": round(taste.style_unknown / taste.style_total, 3)
        if taste.style_total > 0 else 0.0,
        "tracks": sum(r["tracks"] for r in styles),
        "source": "history" if merged else ("unanalysed" if taste.style_total > 0 else "none"),
        "generated": int(time.time()),
    }


# -- candidates ----------------------------------------------------------------------


class Cand:
    __slots__ = ("key", "track", "provider", "ref", "artist", "artist_ref", "dist",
                 "rel", "why", "info", "mult", "energy", "plays", "style", "via", "mkey")

    def __init__(self, key, dist, rel, why, track=None, provider=None, ref=None,
                 artist=None, artist_ref=None, info=None):
        self.key = key
        self.track = track
        self.provider = provider
        self.ref = ref
        self.artist = artist  # local artist id, or the provider's ref
        self.artist_ref = artist_ref
        self.dist = dist
        self.rel = rel
        self.why = why
        self.info = info
        self.mult = 1.0  # what the person's dislikes leave of its score
        self.energy = None  # 0 calm .. 1 intense, when the Flow told it
        self.plays = 0  # a known title: how often the person heard it
        self.style = None  # its genre, when the source told it
        self.via = None  # the loved artist a close artist's title came through
        self.mkey = None  # matching.match_key: one recording, whatever its key


def _recent_cutoff():
    return now() - datetime.timedelta(seconds=RECENT)


def _offer(pool, cand):
    """Keep the closest reading of a candidate several sources propose."""
    have = pool.get(cand.key)
    if have is None or cand.dist < have.dist or (cand.dist == have.dist and cand.rel > have.rel):
        pool[cand.key] = cand


def _mute_ref(provider, ref):
    """What names an artist among the disliked ones: a Deezer id does; another
    source's ref could be anybody's number there, so its name answers."""
    return ref if provider == catalogues.LEGACY else None


def _key_of(provider, ref):
    """A catalogue title's key: for a source whose hits are named by the row they
    will have, that row, so an exclusion or a dislike of it is found."""
    from .deezer import ids

    return f"{provider}:{ref}" if provider == catalogues.LEGACY else ids.entity_uuid(provider, "track", ref)


def _links(taste, provider=catalogues.LEGACY):
    """The provider's close artists to the loved artists, and the close
    artists of THOSE (a second hop, stored by ``releases.py`` for the least
    known of each list): ``(first, second)``, lists of ``(other ref, name,
    picture, score, pos, source artist id, fans)``; a second-hop score is already
    multiplied by the first hop's. Two statements (more past 500 refs), once
    per profile: the titles, albums and artists of one screen share them."""
    memo = taste.links_memo
    if provider in memo:
        return memo[provider]
    memo[provider] = got = _read_links(taste, provider)
    return got


def _read_links(taste, provider):
    refs = {}
    known = taste.refs(provider)
    for aid in taste.top_artists(60):
        ref = known.get(aid)
        if ref:
            refs[ref] = aid
    if not refs:
        return [], []

    def rows(sources):
        keys = list(sources)
        for i in range(0, len(keys), 500):
            yield from ArtistLink.select(
                ArtistLink.artist_ref, ArtistLink.other_ref, ArtistLink.other_name,
                ArtistLink.other_picture, ArtistLink.score, ArtistLink.pos, ArtistLink.fans,
            ).where(
                (ArtistLink.provider == provider) & ArtistLink.artist_ref.in_(keys[i : i + 500])
            ).tuples()

    first = []
    via = {}
    for a, o, name, pic, score, pos, fans in rows(refs):
        first.append((o, name, pic, score, pos, refs[a], fans))
        if o not in refs and (o not in via or score > via[o][0]):
            via[o] = (score, refs[a])
    second = []
    if via:
        near = {r[0] for r in first} | set(refs)
        for a, o, name, pic, score, pos, fans in rows(via):
            if o in near:
                continue
            s1, src = via[a]
            second.append((o, name, pic, score * s1 * HOP_WEIGHT, pos, src, fans))
    return first, second


def obscurity(fans) -> float:
    """0 for an artist a million people follow, 0.5 at ten thousand, 1 at a
    hundred; ``OBSCURE_UNKNOWN`` when the provider did not say."""
    if not fans or fans <= 0:
        return OBSCURE_UNKNOWN
    return min(1.0, max(0.0, (6.0 - math.log10(fans)) / 4.0))


def link_distance(pos, fans, hop=1) -> float:
    """The distance of a close artist from the taste: further down the
    provider's list, less known, one hop further — each a step away."""
    base, span = (0.28, 0.22) if hop == 1 else (0.50, 0.15)
    return base + span * min(1.0, pos / 19.0) + OBSCURE_STEP * obscurity(fans)


def track_candidates(user, taste, rng, with_catalog=True):
    """Every candidate title for this person, each with its distance."""
    pool = {}
    cutoff = _recent_cutoff()
    names = taste.artist_names

    def fresh(q):
        return _visible(
            q.where(
                (Track.last_modification > 0)
                & Track.unavailable.is_null(True)
                & (Track.last_play.is_null(True) | (Track.last_play < cutoff))
            ),
            user,
        )

    hist = taste.history
    today = now()

    def liked(tid, w):
        """A known title's weight: the square root of its affinity (the
        loops no longer outweigh the rest twentyfold), less what the person
        skips, less how often it was heard, less how recently."""
        w = math.sqrt(max(0.0, w)) * (1.0 - 0.8 * hist.skip_ratio(tid))
        last = hist.last.get(tid)
        if last is not None:
            w *= fatigue((today - last).total_seconds() / 3600.0)
        return w

    # Known: the titles the taste rests on.
    disliked = taste.dislikes
    top = [p for p in sorted(taste.tracks.items(), key=lambda p: -p[1])
           if not disliked.out(p[0])][:KNOWN_POOL]
    if top:
        wanted = [k for k, _ in top if not hist.rejected(k)]
        for i in range(0, len(wanted), 500):
            for tid, aid in fresh(Track.select(Track.id, Track.artist).where(
                Track.id.in_(wanted[i : i + 500])
            )).tuples():
                c = Cand(tid, 0.0, liked(tid, taste.tracks.get(tid, 0.0)), "Tu l'aimes",
                         track=tid, artist=aid)
                c.plays = hist.plays.get(tid, 0)
                _offer(pool, c)
        top = top[:300]

    # Neighbours by sound of the seeds.
    seeds = [k for k, _ in top[:SEEDS]]
    if seeds:
        near = {}
        for seed, nid, score, aid in (
            TrackNeighbor.select(TrackNeighbor.track, TrackNeighbor.neighbor,
                                 TrackNeighbor.score, Track.artist)
            .join(Track, on=(TrackNeighbor.neighbor == Track.id))
            .where(TrackNeighbor.track.in_(seeds))
            .tuples()
        ):
            if nid in taste.played:
                continue
            w = taste.tracks.get(seed, 0.0) * score
            got = near.get(nid)
            if got is None or score > got[0]:
                near[nid] = (score, aid, seed, (got[3] if got else 0.0) + w)
            else:
                near[nid] = (got[0], got[1], got[2], got[3] + w)
        if near:
            ok = {r[0] for r in fresh(Track.select(Track.id).where(Track.id.in_(list(near)))).tuples()}
            for nid, (score, aid, seed, w) in near.items():
                if nid not in ok:
                    continue
                dist = min(0.45, 0.08 + 1.1 * max(0.0, 1.0 - score))
                if taste.artists.get(aid, 0.0) == 0.0:
                    dist = min(0.5, dist + 0.12)
                _offer(pool, Cand(nid, dist, min(1.0, w), "Proche par le son", track=nid, artist=aid))

    # Unplayed titles of the loved artists.
    loved = taste.top_artists(25)
    if loved:
        for tid, aid in _sampled(fresh(
            Track.select(Track.id, Track.artist).where(Track.artist.in_(loved))
        ), rng, 400, taste.played):
            name = names.get(aid)
            _offer(pool, Cand(tid, 0.12, taste.artists.get(aid, 0.0),
                              f"De {name}" if name else "Un artiste que tu aimes",
                              track=tid, artist=aid))

    # The provider's close artists and theirs: their titles in the library,
    # and their most played ones that are not. The less known an artist and
    # the further away, the further its distance — what "Aventure" draws.
    for source in taste.catalogues:
        first, second = _links(taste, source)
        if not (first or second):
            continue
        by_ref = {}
        for hop, group in ((1, first), (2, second)):
            for o, name, _pic, score, pos, src, fans in group:
                if disliked.artist_out(_mute_ref(source, o), name):
                    continue
                w = score * taste.artists.get(src, 0.0)
                dist = link_distance(pos, fans, hop)
                got = by_ref.get(o)
                if got is None or dist < got[0]:
                    src_name = names.get(src, "")
                    why = (f"Proche de {src_name}" if hop == 1 else f"Dans la lignée de {src_name}").strip()
                    by_ref[o] = (dist, max(w, got[1] if got else 0.0), name, src, why)
        keys = list(by_ref)
        local = catalogues.library_artists(source, keys)
        if local:
            back = {aid: ref for ref, aid in local.items()}
            for tid, aid in _sampled(fresh(
                Track.select(Track.id, Track.artist).where(Track.artist.in_(list(back)))
            ), rng, 600, taste.played):
                dist, w, _name, src, why = by_ref[back[aid]]
                c = Cand(tid, dist, w, why, track=tid, artist=aid)
                c.via = src
                _offer(pool, c)
        if with_catalog:
            remote = [r for r in keys if r not in local]
            for i in range(0, len(remote), 500):
                for prov, ref, aref, aname, title, alref, altitle, cover, dur, pos in (
                    ArtistTop.select(
                        ArtistTop.provider, ArtistTop.ref, ArtistTop.artist_ref, ArtistTop.artist_name,
                        ArtistTop.title, ArtistTop.album_ref, ArtistTop.album_title, ArtistTop.cover,
                        ArtistTop.duration, ArtistTop.pos,
                    )
                    .where((ArtistTop.provider == source) & ArtistTop.artist_ref.in_(remote[i : i + 500]))
                    .tuples()
                ):
                    dist, w, _name, src, why = by_ref[aref]
                    c = Cand(
                        _key_of(prov, ref), min(0.97, dist + CATALOGUE_STEP + 0.01 * pos), w, why,
                        provider=prov, ref=ref, artist=aref, artist_ref=aref,
                        info={"title": title, "artist": aname, "album_ref": alref,
                              "album": altitle, "cover": cover, "duration": dur},
                    )
                    c.via = src
                    _offer(pool, c)

    # The library's unplayed titles, by how far their genre is from the taste.
    genres = taste.top_genres(6)
    styles = {}
    rows = _sample_unplayed(fresh, taste, rng)
    if taste.focus:
        # A style-scoped Flow: the random sample of the whole library holds few
        # titles of a small genre, so its own unplayed titles are drawn too.
        have = {r[0] for r in rows}
        extra = _sampled(
            fresh(
                Track.select(Track.id, Track.artist, TrackAnalysis.style)
                .join(TrackAnalysis, on=(TrackAnalysis.track == Track.id))
                .where(TrackAnalysis.style.in_(list(taste.focus)))
            ),
            rng, GENRE_STARTS * GENRE_RUN, taste.played | have,
        )
        rows = rows + extra
    for tid, aid, style in rows:
        if tid in pool or hist.rejected(tid):
            continue
        _offer(pool, _genre_cand(tid, aid, style, genres, styles))
    if with_catalog and getattr(user, "admin", False):
        # Playing a find archives it through the account: the owner's, like the
        # rest of the catalogue discovery (guests are content-only).
        _offer_discoveries(pool, genres, styles)
    if disliked:
        apply_dislikes(pool, disliked)
    return pool


def _genre_cand(tid, aid, style, genres, styles):
    """An unplayed library title, at the distance of its genre from the
    taste's (``styles`` memoises that distance per genre)."""
    if style is None:
        return Cand(tid, 0.75, 0.2, "Au hasard de ta bibliothèque", track=tid, artist=aid)
    g = styles.get(style)
    if g is None:
        if genres:
            g = min(genretree.distance(style, s) + 0.4 * (1.0 - w) for s, w in genres)
            g = min(1.0, g)
        else:
            g = 0.6
        styles[style] = g
    c = Cand(tid, 0.45 + 0.5 * g, max(0.1, 1.0 - g), f"Un peu de {style}", track=tid, artist=aid)
    c.style = style
    return c


def _offer_discoveries(pool, genres, styles):
    """The explorer's finds (neezer/deezer/explorer.py): titles of a genre
    the engine knows, verified on their preview, that the library does not hold.
    Offered like the library's unplayed titles, by how far their genre is from
    the taste — playing one archives it, as any play does."""
    try:
        from .deezer import explorer

        rows = explorer.pool_rows()
    except Exception:  # best effort: a missing table or a bad row is no reason to fail a Flow
        return
    for dz_id, style, info in rows:
        key = f"deezer:{dz_id}"
        if key in pool:
            continue
        g = styles.get(style)
        if g is None:
            g = min(1.0, min(genretree.distance(style, s) + 0.4 * (1.0 - w) for s, w in genres)) if genres else 0.6
            styles[style] = g
        c = Cand(key, 0.45 + 0.5 * g, max(0.1, 1.0 - g), f"Une découverte : {style}",
                 provider="deezer", ref=dz_id, artist=info.get("artist_ref") or None,
                 artist_ref=info.get("artist_ref") or None, info=info)
        c.style = style
        _offer(pool, c)


def apply_dislikes(pool, disliked):
    """Out of ``pool``: what the person dislikes and what sounds almost the
    same; the farther neighbours keep a share of their score (dislikes.py)."""
    for key, c in list(pool.items()):
        if c.track is not None:
            f = disliked.factor(c.track)
        else:
            gone = str(c.ref) in disliked.deezer if c.provider == catalogues.LEGACY else disliked.out(c.key)
            f = 0.0 if gone or disliked.artist_out(
                _mute_ref(c.provider, c.artist_ref), (c.info or {}).get("artist")
            ) else 1.0
        if f <= 0.0:
            pool.pop(key, None)
        else:
            c.mult = f


def _sample_unplayed(fresh, taste, rng):
    """A random sample of the library's unheard titles, with their genre:
    ``GENRE_STARTS`` random points in the primary-key index, ``GENRE_RUN``
    rows from each — O(log n) per point on every engine, and a new sample on
    every draw (a bare LIMIT read the same rows every time)."""
    import uuid

    seen = set()
    rows = []
    for _ in range(GENRE_STARTS):
        start = uuid.UUID(int=rng.getrandbits(128), version=4)
        got = list(
            fresh(
                Track.select(Track.id, Track.artist, TrackAnalysis.style)
                .join(TrackAnalysis, peewee_left(), on=(TrackAnalysis.track == Track.id))
                .where(Track.id >= start)
            ).order_by(Track.id).limit(GENRE_RUN).tuples()
        )
        if len(got) < GENRE_RUN:  # wrapped past the end: the start of the index
            got += list(
                fresh(
                    Track.select(Track.id, Track.artist, TrackAnalysis.style)
                    .join(TrackAnalysis, peewee_left(), on=(TrackAnalysis.track == Track.id))
                    .where(Track.id < start)
                ).order_by(Track.id).limit(GENRE_RUN - len(got)).tuples()
            )
        for r in got:
            if r[0] not in seen and r[0] not in taste.played:
                seen.add(r[0])
                rows.append(r)
    rng.shuffle(rows)
    return rows


def _sampled(query, rng, k, skip):
    """At most ``k`` rows of ``query`` (two columns, the id first) the person
    has not heard, drawn with ``rng`` so a seed repeats the draw."""
    rows = [r for r in query.order_by(Track.id).limit(4000).tuples() if r[0] not in skip]
    return rows if len(rows) <= k else rng.sample(rows, k)


def peewee_left():
    from peewee import JOIN

    return JOIN.LEFT_OUTER


def _fit(cand, level):
    x = (cand.dist - level) / BAND
    return math.exp(-x * x)


def _artist_key(c):
    return c.artist if c.artist is not None else c.key


def pick(pool, level, n, rng, known_share=0.0, exclude=()):
    """``n`` candidates: ``known_share`` of them known (distance 0), the rest
    drawn by how close their distance is to ``level``, then assembled
    (``mix.assemble``: a draw proportional to the score, MMR over the last
    titles, ``PER_ARTIST`` titles of an artist, never two within three).

    A small library may hold too little at the asked distance: a candidate far
    from the level keeps a tiny score, so the band is filled first, then the
    nearest distances, and only then more known titles."""
    exclude = set(exclude)
    known = [c for c in pool.values() if c.dist == 0.0 and c.key not in exclude]
    other = [c for c in pool.values() if c.dist > 0.0 and c.key not in exclude]
    n_known = min(len(known), int(round(n * known_share)))

    def item(c, score):
        return mix.Item(c.key, score * c.mult, artist=_artist_key(c), track=c.track, payload=c)

    def near(c):
        return math.exp(-8.0 * abs(c.dist - level))

    deduped = _one_per_title(other)
    # The band first (its caps relaxed to twice before anything else), then
    # the nearest distances, then — a thin library — anything at all.
    in_band = [c for c in deduped if _fit(c, level) * (0.35 + 0.65 * c.rel) > 1e-3]
    # The set once, not once per candidate: 3 500 candidates with 1 500 in the
    # band cost 103 ms here on every Flow batch (0.09 ms now).
    band = set(in_band)
    rest = [c for c in deduped if c not in band]
    want = n - n_known
    others = mix.assemble(
        [item(c, _fit(c, level) * (0.35 + 0.65 * c.rel)) for c in in_band],
        want, rng, temperature=BAND_TEMPERATURE, cap=PER_ARTIST, gap=3, relax=False,
    )
    if len(others) < want and rest:
        others += mix.assemble(
            [item(c, near(c) * (0.35 + 0.65 * c.rel)) for c in rest],
            want - len(others), rng, temperature=BAND_TEMPERATURE, cap=PER_ARTIST, gap=3,
            fixed=others, relax=False,
        )
    if len(others) < want:
        taken = {it.key for it in others}
        left = [c for c in deduped if c.key not in taken]
        others += mix.assemble([item(c, near(c) + 1e-9) for c in left], want - len(others),
                               rng, cap=PER_ARTIST, fixed=others)
    chosen_other = [it.payload for it in others]
    taken_artists = {}
    for c in chosen_other:
        taken_artists[_artist_key(c)] = taken_artists.get(_artist_key(c), 0) + 1
    want_known = n - len(chosen_other) if len(chosen_other) < n - n_known else n_known
    kn = mix.assemble(
        [item(c, known_score(c, level)) for c in known], want_known, rng,
        temperature=0.8, cap=PER_ARTIST + 1, gap=2,
    )
    chosen_known = [it.payload for it in kn]
    # Known titles spread evenly through the list.
    out = []
    k = len(chosen_known)
    total = k + len(chosen_other)
    ki = oi = 0
    for i in range(total):
        due = (i + 1) * k // total > i * k // total if total else False
        if ki < k and (due or oi >= len(chosen_other)):
            out.append(chosen_known[ki])
            ki += 1
        else:
            out.append(chosen_other[oi])
            oi += 1
    return out


def _one_per_title(cands):
    """A catalogue title listed under two close artists is one candidate."""
    seen = {}
    for c in cands:
        k = _title_key(c) or c.key
        have = seen.get(k)
        if have is None or c.dist < have.dist:
            seen[k] = c
    return list(seen.values())


def _title_key(c):
    return c.info and ("t:" + (c.info.get("artist") or "").lower() + "|" + (c.info.get("title") or "").lower())


def known_share(level) -> float:
    return KNOWN_AT_0 * max(0.0, 1.0 - level) ** KNOWN_CURVE


def fatigue(hours) -> float:
    """What is left of a known title's weight ``hours`` after it was heard."""
    h = max(0.0, hours)
    (a, ta), (b, tb) = FATIGUE_FAST, FATIGUE_SLOW
    return max(0.05, 1.0 - a * math.exp(-h / ta) - b * math.exp(-h / tb))


def satiation(plays, level) -> float:
    """What is left of a known title's weight after ``plays`` hearings, at
    the discovery level ``level``: ``(1 + plays/10) ** -(0.5 + 1.5·level)``.
    Asking for discovery is asking to be spared the loops: at 0 a title heard
    40 times weighs 0.45 of a new favourite, at the default 0.19, at
    "Aventure" 0.07 — the titles heard a few times, half-forgotten, take their
    place among the known picks."""
    return (1.0 + max(0, plays) / SATIATION_PLAYS) ** -(0.5 + SATIATION_SLOPE * level)


def known_score(c, level) -> float:
    """A known candidate's draw weight in the known share."""
    return (0.05 + c.rel) * satiation(c.plays, level)


def flow(user, level, n=40, seed=None, exclude=(), skipped=(), styles=()):
    """The Flow: ``exclude`` is what the queue already holds, ``skipped`` what
    this session skipped (their artists weigh half for the rest of it).
    ``styles``: genres to stay around (``style_taste``)."""
    taste = style_taste(user, styles) if styles else profile(user)
    rng = random.Random(f"{getattr(user, 'id', '')}:{seed}")  # nosec B311 - a seeded draw so a suggestion repeats, not a secret
    pool = track_candidates(user, taste, rng)
    _dedupe_library(pool)
    fb = feedback(user)
    for c in pool.values():
        c.mult *= feedback_of(c, fb)
    if skipped:
        gone = set(skipped)
        artists = {
            a for (a,) in Track.select(Track.artist).where(Track.id.in_(list(gone))).tuples()
        }
        for c in list(pool.values()):
            if c.key in gone:
                pool.pop(c.key, None)
            elif c.artist in artists:
                c.rel *= 0.5
    return pick(pool, level, n, rng, known_share(level), exclude)


def _dedupe_library(pool):
    """Two library rows of one recording (an album take and a single) are one
    candidate: the closer reading stays."""
    from .matching import match_key

    for c in pool.values():
        if c.track is None and c.info and c.mkey is None:
            c.mkey = match_key({"title": c.info.get("title") or "", "artist": c.info.get("artist") or ""})
    ids = [c.track for c in pool.values() if c.track is not None]
    if not ids:
        return
    keys = {}
    for i in range(0, len(ids), 500):
        chunk = ids[i : i + 500]
        for tid, title, aname in (
            Track.select(Track.id, Track.title, Artist.name)
            .join(Artist, on=(Track.artist == Artist.id))
            .where(Track.id.in_(chunk))
            .tuples()
        ):
            keys[tid] = match_key({"title": title, "artist": aname})
    best = {}
    for c in list(pool.values()):
        if c.track is None:
            continue
        k = keys.get(c.track)
        if k is None:
            continue
        c.mkey = k
        have = best.get(k)
        if have is None:
            best[k] = c
            continue
        keep, drop = (have, c) if have.dist <= c.dist else (c, have)
        best[k] = keep
        pool.pop(drop.key, None)


# -- the Flow, one title at a time ---------------------------------------------------
#
# The Flow used to hand the player forty titles at once; whatever the person
# then said or did only reached the NEXT forty. Now the player asks for ONE
# title, about twenty seconds before the end of the one playing, and sends
# everything the session has said so far (design and sources:
# /mnt/project-files/algos/flow-personnalise.md):
#
# * what was heard and for how long: a listen (listening.outcome: half the
#   track or 4 min) is a positive anchor, a skip (< 30 s) a negative one —
#   implicit, so weaker than a button (Hanna 2017; Brost et al. 2019);
# * "plus comme ça" / "moins comme ça": explicit anchors, the positive
#   stronger than the negative (Rocchio: beta 0.75 > gamma 0.15; Pandora's
#   thumbs up "more songs similar to this", thumbs down "narrows the DNA");
# * the energy aimed at (energy.py), a notch the person chose and moves.
#
# Each anchor fades the further back it is (``SESSION_FADE``), so the Flow
# turns little by little and a single skip does not swing it. A candidate's
# score is multiplied by ``exp(GAIN * sum(weight * similarity))`` over the
# anchors, similarity from the stored sound neighbours (or the same artist).
# The candidate pool is the Flow's own (``track_candidates``), kept per
# session for ``SESSION_TTL`` so a pick costs a handful of statements.

#: Anchor weights: listened through, skipped, "plus comme ça", "moins comme ça".
HEARD_W, SKIP_W, MORE_W, LESS_W = 0.4, -0.35, 1.0, -0.75
#: Each implicit anchor fades by this per title back; each explicit one by
#: ``EXPLICIT_FADE`` per press back (a button is meant for longer).
SESSION_FADE = 0.85
EXPLICIT_FADE = 0.9
GAIN = 1.5
MULT_MIN, MULT_MAX = 0.05, 20.0
#: An anchor's artist counts as this similar when no neighbour is stored.
SAME_ARTIST_SIM = 0.5
#: Drawn before the order is taken (the first is played, the second kept).
PICK_DRAW = 8
SESSION_TTL = 15 * 60
SESSION_MAX = 64
#: With no notch chosen, this many titles heard through set a soft aim at
#: their mean energy, this much wider than a notch's.
IMPLICIT_AFTER = 3
IMPLICIT_WIDEN = 1.6
#: The discovery band is this much wider while an energy notch is asked.
AIMED_BAND_WIDEN = 2.0
#: Skips IN A ROW are a session going wrong, not titles disliked one by one
#: (Spotify's sequential skip challenge, WSDM Cup 2019; Meggetto et al.,
#: "On skipping behaviour types in music streaming sessions", CIKM 2021): from
#: the second, each widens the distance band by this much, up to STREAK_MAX,
#: and weighs the streak's skips as much more, so the Flow looks further away
#: instead of circling the same corner. One title heard through ends it.
STREAK_WIDEN = 0.5
STREAK_MAX = 3.0

#: A title heard (the person's log) less long ago is not the Flow's next, as
#: long as this many candidates are left without it: a working day of Flow
#: plays nothing twice (measured: 63 repeats in 10 h at the default level
#: before, 0 since; tests/test_flow_discovery.py).
REPEAT_HOURS = 12
REPEAT_KEEP = 12

_sessions = {}
_sessions_lock = threading.Lock()


class Session:
    """What one Flow session said: ``heard`` [(track id, outcome)] oldest
    first, ``more`` / ``less`` [track id] oldest first, ``energy`` the aim
    (None: any)."""

    def __init__(self, heard=(), more=(), less=(), energy=None):
        self.heard = list(heard)
        self.more = list(more)
        self.less = list(less)
        self.energy = energy

    def skip_streak(self):
        """Skips in a row at the end of what was heard."""
        n = 0
        for _tid, outcome in reversed(self.heard):
            if outcome >= 0:
                break
            n += 1
        return n

    def anchors(self):
        """``{track id: weight}``."""
        out = {}
        streak = self.skip_streak()
        louder = min(STREAK_MAX, 1.0 + STREAK_WIDEN * max(0, streak - 1))
        for i, (tid, outcome) in enumerate(reversed(self.heard)):
            w = HEARD_W if outcome > 0 else SKIP_W if outcome < 0 else 0.0
            if i < streak:
                w *= louder
            if w:
                out[tid] = out.get(tid, 0.0) + w * SESSION_FADE ** i
        for ids, base in ((self.more, MORE_W), (self.less, LESS_W)):
            for j, tid in enumerate(reversed(ids)):
                out[tid] = out.get(tid, 0.0) + base * EXPLICIT_FADE ** j
        return out


def _session_pool(user, level, sid, rng, styles=()):
    key = (getattr(user, "id", None), sid, round(level, 2), tuple(styles or ()))
    with _sessions_lock:
        hit = _sessions.get(key)
    if hit is not None and time.monotonic() - hit[0] < SESSION_TTL:
        return hit[1]
    taste = style_taste(user, styles) if styles else profile(user)
    pool = track_candidates(user, taste, rng)
    _dedupe_library(pool)
    with _sessions_lock:
        if len(_sessions) >= SESSION_MAX:
            for k, _v in sorted(_sessions.items(), key=lambda p: p[1][0])[: SESSION_MAX // 4]:
                _sessions.pop(k, None)
        _sessions[key] = (time.monotonic(), pool)
    return pool


def forget_sessions(user=None):
    with _sessions_lock:
        if user is None:
            _sessions.clear()
        else:
            for k in [k for k in _sessions if k[0] == getattr(user, "id", user)]:
                _sessions.pop(k, None)


def session_affinity(anchors, cand_ids):
    """``({(candidate, anchor): similarity}, {anchor: artist})``: the stored
    neighbours in both directions (one statement) and the anchors' artists
    (one more), for what has no neighbour stored."""
    if not anchors or not cand_ids:
        return {}, {}
    ids = list(anchors)
    sims = {}
    for a, b, score in (
        TrackNeighbor.select(TrackNeighbor.track, TrackNeighbor.neighbor, TrackNeighbor.score)
        .where(TrackNeighbor.track.in_(ids) | TrackNeighbor.neighbor.in_(ids))
        .tuples()
    ):
        anchor, other = (a, b) if a in anchors else (b, a)
        if other not in cand_ids:
            continue
        k = (other, anchor)
        if float(score) > sims.get(k, 0.0):
            sims[k] = float(score)
    artist_of = dict(Track.select(Track.id, Track.artist).where(Track.id.in_(ids)).tuples())
    return sims, artist_of


# -- what this person did with each title: a bounded per-title weight ---------------
#
# A title skipped at its start says "not this", one heard to its end "this,
# again", for THIS person; each event moves the title's weight a little and the
# sum is capped both ways, so a few events orient the Flow and no run of them
# can empty it (a title never falls under FEEDBACK_MIN, never rises over
# FEEDBACK_MAX). Implicit feedback is noisy — a skip is close to a "thumbs down"
# (Pandora: skip embeddings sit at cosine 0.82 from "down", 0.16 from "up",
# "Negative Feedback for Music Personalization", 2024) but a liked title is
# skipped too when it was just heard elsewhere (Meggetto et al., SIGIR 2023) —
# hence small, decaying steps rather than a verdict: a multiplicative weight
# ``exp(step · Σ value · 2^(-age/half-life))`` (the exponential-weights update,
# Littlestone & Warmuth 1994; Freund & Schapire's Hedge), squashed by tanh into
# [MIN, MAX] so it saturates instead of being clipped. How early the skip came
# matters most: most skips come within the first seconds (Lamere, "The Skip",
# Music Machinery 2014; Montecchio et al., "The skipping behavior of users of
# music streaming services", ISMIR 2019), so the start weighs a full step and a
# skip past the first sixth less than half.

#: Events read: this far back, the newest ``listening.MAX_ROWS``.
FEEDBACK_DAYS = 180
#: An event this old weighs half.
FEEDBACK_HALF_LIFE = 60.0
#: One full-weight event moves a title by about a tenth.
FEEDBACK_STEP = 0.1
FEEDBACK_MIN, FEEDBACK_MAX = 0.6, 1.5
#: Under this share of the title (or ``listening.SKIP_UNDER`` seconds) a skip
#: is "at the start"; from this share on, it was heard to its end.
EARLY_SHARE = 0.15
END_SHARE = 0.9

_feedback_cache = {}


def event_value(listened, duration) -> float:
    """What one play says: +1 heard to its end, +0.4 a listen, -1 a skip at
    the start, -0.4 left before the middle, 0 otherwise."""
    listened = max(0, int(listened or 0))
    duration = max(0, int(duration or 0))
    if duration > 0:
        share = min(1.0, listened / duration)
        if share >= END_SHARE:
            return 1.0
        if duration <= listening.SKIP_UNDER:
            return -1.0 if share < listening.LISTEN_SHARE else 0.0
        if listened < listening.SKIP_UNDER or share < EARLY_SHARE:
            return -1.0
        if share < listening.LISTEN_SHARE and listened < listening.LISTEN_SECONDS:
            return -0.4
        return 0.4
    if listened < listening.SKIP_UNDER:
        return -1.0
    return 0.4 if listened >= listening.LISTEN_SECONDS else 0.0


def feedback_weight(score) -> float:
    """``exp(tanh-squashed step · score)``: 1 at 0, never past the caps."""
    x = FEEDBACK_STEP * score
    if x >= 0:
        hi = math.log(FEEDBACK_MAX)
        return math.exp(hi * math.tanh(x / hi))
    lo = -math.log(FEEDBACK_MIN)
    return math.exp(-lo * math.tanh(-x / lo))


class Feedback(dict):
    """``{track: weight}`` (1 when absent), and ``last`` {track: when it last
    played, skips included}."""

    def __init__(self):
        super().__init__()
        self.last = {}


def feedback_of(c, fb) -> float:
    """A candidate's feedback weight. The end of a title heard twice says more
    than the end of one heard forty times: a known title's rise is divided
    like its satiation (``1 + plays/SATIATION_PLAYS``), or the person's loops
    took the cap and came back (measured on the ten-hour day: loops 6 -> 15 %
    of picks; tests/test_flow_discovery.py)."""
    if c.track is None:
        return 1.0
    f = fb.get(c.track, 1.0)
    if f > 1.0 and c.dist == 0.0:
        f = 1.0 + (f - 1.0) / (1.0 + max(0, c.plays) / SATIATION_PLAYS)
    return f


def feedback(user, fresh=False) -> Feedback:
    """This person's per-title weights, one statement, kept ``PROFILE_TTL``."""
    from .db import ListenEvent, db

    key = (getattr(user, "id", None), id(getattr(db, "obj", None)))
    if not fresh:
        with _cache_lock:
            hit = _feedback_cache.get(key)
        if hit is not None and time.monotonic() - hit[0] < PROFILE_TTL:
            return hit[1]
    out = Feedback()
    if user is not None:
        today = now()
        since = today - datetime.timedelta(days=FEEDBACK_DAYS)
        scores = {}
        for tid, at, listened, duration in (
            ListenEvent.select(ListenEvent.track, ListenEvent.at, ListenEvent.listened, Track.duration)
            .join(Track, on=(ListenEvent.track == Track.id))
            .where((ListenEvent.user == user) & (ListenEvent.at >= since))
            .order_by(ListenEvent.at.desc())
            .limit(listening.MAX_ROWS)
            .tuples()
        ):
            if tid not in out.last or at > out.last[tid]:
                out.last[tid] = at
            v = event_value(listened, duration)
            if v:
                age = max(0.0, (today - at).total_seconds() / 86400.0)
                scores[tid] = scores.get(tid, 0.0) + v * 0.5 ** (age / FEEDBACK_HALF_LIFE)
        for tid, sc in scores.items():
            w = feedback_weight(sc)
            if abs(w - 1.0) > 1e-9:
                out[tid] = w
    with _cache_lock:
        if len(_feedback_cache) > 256:
            _feedback_cache.clear()
        _feedback_cache[key] = (time.monotonic(), out)
    return out


# -- a session's memory: where it started, what it played ----------------------------
#
# Left to play on its own, a Flow that follows what was just heard is a random
# walk on the sound graph: each title heard through pulls its neighbours up,
# the next pulls ITS neighbours, and two hours later a techno session plays
# lo-fi (measured: 21-62 of 100 titles at genre distance 1 from where it
# started; tests/test_flow_behaviour.py). The cure in the literature is the
# restart: the walk keeps returning to its seed (random walk with restart,
# Tong, Faloutsos & Pan, ICDM 2006; van Niedek & de Vries, "Random walk with
# restart for automatic playlist continuation", RecSys Challenge 2018), as the
# radio already does (radio.build: anchored on its seed). Here the seed is the
# STYLE the session started in — the styles it was set to, else the genre of
# its first titles heard through — and every candidate weighs
# ``exp(-(max(0, d - slack) / DRIFT_SIGMA)²)``, ``d`` its genre's tree distance
# to the start. The slack grows a little with every title (a long session may
# wander to the next genre so it never runs dry) and with skips in a row; a
# strong turn only comes from the person: "plus comme ça" adds the title's
# genre to the start.
#
# The session also remembers what it served, per person, for REPEAT_HOURS: the
# players send their last 40 heard and a new session starts with an empty
# queue, and neither a title skipped (not a listen: the 12 h rule never saw it)
# nor a catalogue title (no row until it is archived) was in what the server
# could read — both came back (measured: 2-17 of 100).

#: The genre slack at the start, its growth per title, its cap.
DRIFT_SLACK = 0.15
DRIFT_GROW = 0.0015
DRIFT_SLACK_MAX = 0.35
DRIFT_SIGMA = 0.12
#: The distance taken for a title whose genre is unknown.
DRIFT_UNKNOWN = 0.3
#: Each skip in a row after the first widens the slack this much, up to the max.
DRIFT_STREAK = 0.1
DRIFT_STREAK_MAX = 0.3
#: The start is the genre of this many first titles heard through.
ORIGIN_TITLES = 2
#: A candidate under this share of the best one's score is not drawn at all.
RELEVANCE_FLOOR = 1e-3
#: Served keys kept per person, and how many people / sessions are remembered.
SERVED_MAX = 2000
MEMORY_MAX = 256
MEMORY_TTL = 6 * 3600
#: With a notch asked, fewer candidates than this at that energy and the
#: library's own titles at that energy are drawn into the pool (this many).
TOP_UP_UNDER = 40
TOP_UP_SAMPLE = 300

_memory = {}
_served = {}
_memory_lock = threading.Lock()


class _Memory:
    __slots__ = ("origin", "provisional", "origin_energy", "steps", "at", "played")

    def __init__(self):
        self.origin = None  # tree nodes (or raw genres) the session started in
        self.provisional = True  # from the first title PICKED, until one is heard
        self.origin_energy = None
        self.steps = 0
        self.played = set()  # a Flow launched from a list (flowseed): never twice
        self.at = time.monotonic()


def _memo(user, sid):
    from .db import db

    key = (id(getattr(db, "obj", None)), getattr(user, "id", None), sid)
    with _memory_lock:
        got = _memory.get(key)
        if got is None or time.monotonic() - got.at > MEMORY_TTL:
            if len(_memory) >= MEMORY_MAX:
                for k, _v in sorted(_memory.items(), key=lambda p: p[1].at)[: MEMORY_MAX // 4]:
                    _memory.pop(k, None)
            got = _memory[key] = _Memory()
        got.at = time.monotonic()
        return got


def _served_log(user):
    from .db import db

    key = (id(getattr(db, "obj", None)), getattr(user, "id", None))
    with _memory_lock:
        log = _served.get(key)
        if log is None:
            if len(_served) >= MEMORY_MAX:
                _served.pop(next(iter(_served)), None)
            log = _served[key] = {}
        return log


def forget_memory():
    """Forget every session's start and what was served (tests, a reset)."""
    with _memory_lock:
        _memory.clear()
        _served.clear()


def _served_ages(user):
    """``{key or match key: seconds since it was served}`` for this person,
    the last REPEAT_HOURS."""
    log = _served_log(user)
    t = time.monotonic()
    horizon = REPEAT_HOURS * 3600
    with _memory_lock:
        for k in [k for k, at in log.items() if t - at > horizon]:
            log.pop(k, None)
        return {k: t - at for k, at in log.items()}


def _remember_served(user, cands):
    log = _served_log(user)
    at = time.monotonic()
    with _memory_lock:
        for c in cands:
            for k in (c.key, c.mkey):
                if k is not None:
                    log.pop(k, None)
                    log[k] = at
        while len(log) > SERVED_MAX:
            log.pop(next(iter(log)), None)


def _node(style):
    """A genre as the tree knows it (an engine family id included), else None."""
    if not style:
        return None
    from .deezer.analysis import FAMILY_LABEL

    tree = genretree.get()
    return tree.node(style) or tree.node(FAMILY_LABEL.get(style, style))


def _origin(session, styles, memo, info):
    """The tree nodes the session started in (empty: not known yet)."""
    if styles:
        nodes = {n for n in (_node(s) for s in styles) if n}
    else:
        if memo.origin is None or memo.provisional:
            through = [t for t, o in session.heard if o > 0][:ORIGIN_TITLES]
            got = {n for n in (_node(info.style.get(t)) for t in through) if n}
            if got:
                memo.origin, memo.provisional = got, False
        nodes = set(memo.origin or ())
    # "Plus comme ça" is the person turning the Flow: that genre joins the start.
    for t in session.more:
        n = _node(info.style.get(t))
        if n:
            nodes.add(n)
    return nodes


def _cand_style(c, info):
    if c.style:
        return c.style
    if c.track is not None:
        return info.style.get(c.track)
    if c.via is not None:
        return info.artist_style.get(c.via)
    return None


def _style_fit(origin, slack):
    """``fit(cand)``: 1 within ``slack`` of the start's genres, falling as a
    Gaussian of width ``DRIFT_SIGMA`` past it (see the section above)."""
    if not origin:
        return None
    tree = genretree.get()
    tables = [tree.distances(o) for o in origin]
    memo = {}

    def distance(style):
        d = memo.get(style)
        if d is None:
            n = _node(style)
            if n is None:
                d = DRIFT_UNKNOWN
            elif n in origin:
                d = 0.0
            else:
                d = min(t.get(n, 1.0) for t in tables)
            memo[style] = d
        return d

    def fit(style):
        d = DRIFT_UNKNOWN if style is None else distance(style)
        x = max(0.0, d - slack) / DRIFT_SIGMA
        return math.exp(-x * x)

    return fit


def _offer_aimed(pool, user, taste, aim, rng, info, skip):
    """Library titles at the asked energy, drawn into the session's pool: the
    pool samples the library at random, and a calm corner of a loud library
    may hold too few of them (one statement)."""
    from . import energy as en

    ids = [t for t, e in info.energy.items()
           if t not in pool and t not in skip and en.admits(e, t in info.heavy, aim)]
    if not ids:
        return 0
    if len(ids) > TOP_UP_SAMPLE:
        ids = rng.sample(ids, TOP_UP_SAMPLE)
    cutoff = _recent_cutoff()
    rows = _visible(
        Track.select(Track.id, Track.artist).where(
            Track.id.in_(ids) & (Track.last_modification > 0) & Track.unavailable.is_null(True)
            & (Track.last_play.is_null(True) | (Track.last_play < cutoff))
        ),
        user,
    ).tuples()
    hist = taste.history
    genres = taste.top_genres(6)
    styles = {}
    added = 0
    for tid, aid in rows:
        if hist.rejected(tid) or taste.dislikes.out(tid):
            continue
        w = taste.tracks.get(tid)
        if w:
            c = Cand(tid, 0.0, math.sqrt(w), "Tu l'aimes", track=tid, artist=aid)
            c.plays = hist.plays.get(tid, 0)
        else:
            c = _genre_cand(tid, aid, info.style.get(tid), genres, styles)
        if tid not in pool:
            pool[tid] = c
            added += 1
    return added


def _asked_energy(session, energies):
    """The energy "plus comme ça" asked for: the pressed titles' own, the
    newest weighing most (``EXPLICIT_FADE`` per press back); None when none
    of them is measured."""
    total = weight = 0.0
    for j, tid in enumerate(reversed(session.more[-8:])):
        e = energies.get(tid)
        if e is not None:
            w = EXPLICIT_FADE ** j
            total += w * e
            weight += w
    return total / weight if weight else None


def _energy_aim(session, energies, origin_energy=None):
    """The aim and the band it is held to: the notch, else — once enough was
    heard through — a softer aim at what was, half of it the energy the
    session STARTED at (so the aim does not wander with the titles either).

    "Plus comme ça" moves that start: the energy of the titles pressed takes
    its place, as the pressed title's genre joins the start (``_origin``).
    The start's energy is the mean of the first titles heard through, i.e. of
    what the draw happened to offer right after the press: one bridge title
    there (a house neighbour of a lo-fi title, energy 0.75 against 0.31) set
    it at 0.61 for good and the band (0.19) then held lo-fi at x0.1 — a tenth
    of the sessions played 1 calm title in 30 after a press on a calm one
    (tests/test_flow_behaviour.py, DriftTestCase). An explicit signal outranks
    the implicit ones it is mixed with (Rocchio; Jawaheer, Szomszor &
    Kostkova, HetRec 2010; Hu, Koren & Volinsky, ICDM 2008: implicit feedback
    is a preference at low confidence)."""
    from . import energy as en

    if session.energy is not None:
        return session.energy, en.BAND
    asked = _asked_energy(session, energies)
    anchor = asked if asked is not None else origin_energy
    liked = [energies.get(t) for t, o in session.heard if o > 0]
    liked = [e for e in liked if e is not None]
    if len(liked) >= IMPLICIT_AFTER:
        recent = liked[-8:]
        aim = sum(recent) / len(recent)
        if anchor is not None:
            aim = 0.5 * (aim + anchor)
        return aim, en.BAND * IMPLICIT_WIDEN
    return None, en.BAND


def flow_next(user, level, session, n=1, exclude=(), recent=(), sid=None, rng=None, styles=(),
              local=False):
    """The next ``n`` titles of a Flow session (Cand objects, each with
    ``energy`` set): the first to queue, the rest held in reserve.
    ``local``: library titles only."""
    from . import energy as en

    rng = rng or random.Random()  # nosec B311 - a draw for variety, not a secret
    pool = _session_pool(user, level, sid or "-", rng, styles)
    taste = profile(user)
    fb = feedback(user)
    # Without a session id (an older player) nothing is remembered between
    # calls: the start is read from what it sends.
    memo = _memo(user, sid) if sid else _Memory()
    info = en.info()
    energies = info.energy
    exclude = set(exclude)
    for tid, _o in session.heard:
        exclude.add(tid)
    exclude |= set(session.less)
    # "Plus comme ça": its own neighbours join the pool, at their distance.
    if session.more:
        # ``_visible`` as every other source of candidates: the neighbour
        # table is built without owners, so a neighbour can be somebody
        # else's private upload — its title and cover were sent to a person
        # who may not see it (and could not play it).
        neighbours = _visible(
            TrackNeighbor.select(TrackNeighbor.track, TrackNeighbor.neighbor,
                                 TrackNeighbor.score, Track.artist)
            .join(Track, on=(TrackNeighbor.neighbor == Track.id))
            .where(TrackNeighbor.track.in_(session.more[-8:]) & (TrackNeighbor.rank < 25)
                   & Track.unavailable.is_null(True) & (Track.last_modification > 0)),
            user,
        )
        for a, nid, score, aid in neighbours.tuples():
            if nid in exclude:
                continue
            dist = min(0.45, 0.08 + 1.1 * max(0.0, 1.0 - float(score)))
            got = pool.get(nid)
            if got is not None and got.dist <= dist:
                continue
            # kept in the session's pool, at the distance the person just
            # asked for: it stays a candidate for what follows
            pool[nid] = Cand(nid, dist, max(0.6, got.rel if got else 0.0),
                             "Comme ce que tu as aimé", track=nid, artist=aid)

    if memo.origin_energy is None:
        through = [energies.get(t) for t, o in session.heard if o > 0][:IMPLICIT_AFTER]
        through = [e for e in through if e is not None]
        if len(through) >= IMPLICIT_AFTER:
            memo.origin_energy = sum(through) / len(through)
    aim, band = _energy_aim(session, energies, memo.origin_energy)
    # A notch is a promise (energy.admits): a calm one takes nothing heavy,
    # nothing unmeasured and nothing above it; the others nothing far from it.
    notch = session.energy is not None

    def energy_of(c):
        return energies.get(c.track) if c.track is not None else None

    def admitted(c):
        return not notch or en.admits(energy_of(c), c.track in info.heavy, aim)

    # Nothing heard in the last REPEAT_HOURS — from the person's own log, skips
    # included (``feedback().last``), and what this server served them (a
    # catalogue title has no row to log) — as long as REPEAT_KEEP candidates
    # are left without it: a library too small for the rule brings back the
    # longest unheard first (falling back to everything replayed the last ones
    # in a loop: 27 of 100 on the bench).
    today = now()
    last = taste.history.last
    served = _served_ages(user)
    horizon = REPEAT_HOURS * 3600.0

    def age(c):
        """Seconds since this person last heard or was served it (inf: never)."""
        best = math.inf
        if c.track is not None:
            at = fb.last.get(c.track) or last.get(c.track)
            if at is not None:
                best = max(0.0, (today - at).total_seconds())
        for k in (c.key, c.mkey):
            if k is not None and k in served:
                best = min(best, served[k])
        return best

    def unrepeated(group):
        ages = {k: age(c) for k, c in group.items()}
        fresh = {k: c for k, c in group.items() if ages[k] >= horizon}
        if len(fresh) >= REPEAT_KEEP:
            return fresh
        # Too few left: the longest unheard come back first, never the last ones.
        older = sorted((k for k in group if k not in fresh), key=lambda k: -ages[k])
        for k in older[: REPEAT_KEEP - len(fresh)]:
            fresh[k] = group[k]
        return fresh

    def candidates():
        return {k: c for k, c in pool.items()
                if k not in exclude and c.track not in exclude and admitted(c)
                and (c.track is not None or not local)}

    cands = candidates()
    if notch and len(unrepeated(cands)) < TOP_UP_UNDER:
        if _offer_aimed(pool, user, taste, aim, rng, info, exclude):
            _dedupe_library(pool)
            cands = candidates()
    if notch and not cands and aim > en.CALM_UPTO:
        # Nothing at all near a lively notch: the closest still answer.
        notch = False
        cands = candidates()
    cands = unrepeated(cands)
    disliked = taste.dislikes
    if disliked:
        apply_dislikes(cands, disliked)
    if not cands:
        # A calm notch with nothing calm left says so rather than play techno.
        return []
    anchors = session.anchors()
    mult = {}
    if anchors:
        track_ids = {c.track for c in cands.values() if c.track is not None}
        sims, artist_of = session_affinity(anchors, track_ids)
        anchor_artists = {}
        for a, w in anchors.items():
            ar = artist_of.get(a)
            if ar is not None:
                anchor_artists[ar] = anchor_artists.get(ar, 0.0) + w
        for c in cands.values():
            aff = 0.0
            if c.track is not None:
                for a, w in anchors.items():
                    s = sims.get((c.track, a))
                    if s:
                        aff += w * s
            w_art = anchor_artists.get(c.artist)
            if w_art:
                aff += w_art * SAME_ARTIST_SIM
            if aff:
                mult[c.key] = min(MULT_MAX, max(MULT_MIN, math.exp(GAIN * aff)))

    def e_fit(c):
        e = energy_of(c)
        if aim is None:
            return 1.0
        if e is None:
            return en.UNKNOWN
        x = (e - aim) / band
        return max(1e-12, math.exp(-x * x))

    # A notch asked for this session outweighs the standing discovery level:
    # with an energy aimed at, the distance band is twice as wide (Flow
    # Moods plays only what passes the mood, from the Flow's candidates).
    widen = AIMED_BAND_WIDEN if aim is not None else 1.0
    streak = session.skip_streak()
    widen *= min(STREAK_MAX, 1.0 + STREAK_WIDEN * max(0, streak - 1))

    origin = _origin(session, styles, memo, info)
    steps = max(memo.steps, len(session.heard))
    slack = min(DRIFT_SLACK_MAX, DRIFT_SLACK + DRIFT_GROW * steps)
    slack += min(DRIFT_STREAK_MAX, DRIFT_STREAK * max(0, streak - 1))
    style_fit = _style_fit(origin, slack)

    def base(c):
        if c.dist == 0.0:
            return known_score(c, level)
        x = (c.dist - level) / (BAND * widen)
        return math.exp(-x * x) * (0.35 + 0.65 * c.rel)

    def steered(c):
        return base(c) * c.mult * mult.get(c.key, 1.0) * e_fit(c)

    def score(c):
        s = steered(c) * feedback_of(c, fb)
        if style_fit is not None:
            s *= style_fit(_cand_style(c, info))
        return max(1e-300, s)

    # Known titles keep their share of the Flow (known_share), times how much
    # of each group the session and the notch leave standing: with "Intense"
    # asked of a person who plays calm records, their own titles mostly drop
    # out instead of taking half the picks. The start's genre and the
    # per-title feedback choose INSIDE a group, not between them: counted in
    # the share, a Flow kept near its start ran out of new titles near it
    # first and its known share rose from 38 to 50 % (the ten-hour day).
    share = known_share(level)
    known = [c for c in cands.values() if c.dist == 0.0]
    other = _one_per_title([c for c in cands.values() if c.dist > 0.0])

    def kept(group):
        b = sum(base(c) for c in group)
        return sum(steered(c) for c in group) / b if b > 0 else 0.0

    wk = share * kept(known) if known else 0.0
    wo = (1.0 - share) * kept(other) if other else 0.0
    group = known if wk + wo > 0 and rng.random() * (wk + wo) < wk else (other or known)

    fixed = []
    if recent:
        rows = dict(Track.select(Track.id, Track.artist).where(Track.id.in_(list(recent)[-6:])).tuples())
        fixed = [mix.Item(t, 1.0, artist=rows.get(t), track=t) for t in list(recent)[-6:] if t in rows]

    def chosen(cs, want, before):
        items = [mix.Item(c.key, score(c), artist=_artist_key(c), track=c.track, payload=c) for c in cs]
        # What weighs next to nothing is not a candidate: the assembler's artist
        # gap would otherwise reach past the last near titles for one of them (a
        # far favourite, measured: 1-3 lo-fi titles in 100 of a techno session).
        top = max((it.score for it in items), default=0.0)
        items = [it for it in items if it.score >= top * RELEVANCE_FLOOR]
        return mix.assemble(items, max(want, min(PICK_DRAW, len(items))), rng,
                            temperature=BAND_TEMPERATURE, cap=PER_ARTIST, gap=3, fixed=before)[:want]

    picked = chosen(group, n, fixed)
    if len(picked) < n:
        # The group drawn has run dry (a person with three known titles left):
        # the reserve comes from the other one, not from nowhere.
        picked += chosen(other if group is known else known, n - len(picked), fixed + picked)
    out = [it.payload for it in picked]
    for c in out:
        c.energy = energy_of(c)
    if out:
        memo.steps += 1
        if memo.origin is None and not styles:
            n0 = _node(_cand_style(out[0], info))
            if n0:
                memo.origin = {n0}  # provisional: the first title heard replaces it
        _remember_served(user, out[:1])
    return out


# -- albums and artists ------------------------------------------------------------


def album_candidates(user, taste, level, rng, n=12, pool=None):
    """Albums at the person's distance: library albums they have not played,
    ranked by the titles of theirs the track candidates found, then the recent
    releases of artists close to what they love."""
    if pool is None:
        pool = track_candidates(user, taste, rng, with_catalog=False)
    by_album = {}
    track_ids = [c.track for c in pool.values() if c.track is not None and c.dist > 0]
    album_of = {}
    for i in range(0, len(track_ids), 500):
        for tid, alid in Track.select(Track.id, Track.album).where(
            Track.id.in_(track_ids[i : i + 500])
        ).tuples():
            album_of[tid] = alid
    for c in pool.values():
        alid = album_of.get(c.track)
        if alid is None or alid in taste.albums or alid in taste.starred_albums:
            continue
        s = _fit(c, level) * (0.35 + 0.65 * c.rel)
        got = by_album.get(alid)
        by_album[alid] = (s + (got[0] if got else 0.0), c.why, c.dist)
    if by_album and taste.dislikes.artists:
        # A title of somebody else on a disliked artist's record is no reason
        # to offer the record.
        for (alid,) in Album.select(Album.id).where(
            Album.artist.in_(list(taste.dislikes.artists))
        ).tuples():
            by_album.pop(alid, None)
    out = []
    for alid, (s, why, dist) in by_album.items():
        out.append((s * (0.7 + 0.6 * rng.random()), ("local", alid), why, dist))
    # Releases of the provider's close artists (never a favourite's: those are
    # the "Nouveautés" shelf), not in the library.
    for source in taste.catalogues:
        links, _second = _links(taste, source)
        if not links:
            continue
        by_ref = {}
        for o, name, pic, score, pos, src, fans in links:
            if taste.dislikes.artist_out(_mute_ref(source, o), name):
                continue
            dist = 0.07 + link_distance(pos, fans)
            if o not in by_ref or dist < by_ref[o][0]:
                by_ref[o] = (dist, score * taste.artists.get(src, 0.0), taste.artist_names.get(src, ""))
        known = taste.refs(source)
        fav_refs = {known.get(a) for a in taste.starred_artists}
        for prov, ref, aref, title, cover, released, kind in (
            ArtistRelease.select(
                ArtistRelease.provider, ArtistRelease.ref, ArtistRelease.artist_ref,
                ArtistRelease.title, ArtistRelease.cover, ArtistRelease.released, ArtistRelease.kind,
            )
            .where((ArtistRelease.provider == source) & ArtistRelease.artist_ref.in_(list(by_ref)))
            .tuples()
        ):
            if aref in fav_refs:
                continue
            dist, w, src = by_ref[aref]
            fake = Cand("", dist, w, "")
            s = _fit(fake, level) * (0.35 + 0.65 * w) * 1.2
            out.append((s * (0.7 + 0.6 * rng.random()), (prov, ref), f"Proche de {src}".strip(), dist))
    out.sort(key=lambda p: -p[0])
    return out[: n * 2]


def artist_candidates(user, taste, level, rng, n=12, pool=None):
    """Artists to discover: the provider's close artists the person neither
    starred nor plays, and library artists they never played whose titles sit
    at their distance."""
    out = {}
    played_refs = {(p, r) for p in taste.catalogues for r in taste.refs(p).values()}
    for source, (o, name, pic, score, pos, src, fans) in (
        (p, link) for p in taste.catalogues for link in _links(taste, p)[0]
    ):
        if (source, o) in played_refs or taste.dislikes.artist_out(_mute_ref(source, o), name):
            continue
        dist = 0.02 + link_distance(pos, fans)
        w = score * taste.artists.get(src, 0.0)
        s = _fit(Cand("", dist, w, ""), level) * (0.35 + 0.65 * w)
        got = out.get((source, o))
        srcname = taste.artist_names.get(src, "")
        if got is None:
            out[(source, o)] = [s, name, pic, f"Proche de {srcname}".strip(), dist, 1]
        else:
            got[0] += s * 0.5  # close to several loved artists: a stronger lead
            got[5] += 1
            if got[5] == 2:
                got[3] = f"{got[3]} et {srcname}" if srcname else got[3]
    if pool is None:
        pool = track_candidates(user, taste, rng, with_catalog=False)
    local = {}
    for c in pool.values():
        if c.track is None or c.dist == 0 or c.artist in taste.artists:
            continue
        s = _fit(c, level) * (0.35 + 0.65 * c.rel)
        got = local.get(c.artist)
        local[c.artist] = (s + (got[0] if got else 0.0), c.why if got is None else got[1], c.dist)
    if local:
        rows = {
            aid: (name, dz)
            for aid, name, dz in Artist.select(Artist.id, Artist.name, Artist.deezer_id)
            .where(Artist.id.in_(list(local)))
            .tuples()
        }
        for aid, (s, why, dist) in local.items():
            if aid not in rows:
                continue
            name, dz = rows[aid]
            if dz and ((catalogues.LEGACY, str(dz)) in out or (catalogues.LEGACY, str(dz)) in played_refs):
                continue
            if aid in taste.dislikes.artists:
                continue
            out[("local", aid)] = [s, name, None, why, dist, 1]
    ranked = sorted(out.items(), key=lambda p: -p[1][0] * (0.75 + 0.5 * rng.random()))
    return ranked[:n]
