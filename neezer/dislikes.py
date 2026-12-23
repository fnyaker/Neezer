# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The titles a person does not want to hear, and what that says about the
titles that sound like them.

"Je n'aime pas" is a statement about RECOMMENDATIONS, as Deezer's "Ne pas
recommander ce titre" and Spotify's "Exclure de votre profil de goût" are
(support.deezer.com, "How to Customize Your Music Recommendations"; Tom's
Guide, 2025): the title leaves the Flow, the radios and the mixes, and is still
there when the person searches for it, opens its album or plays a playlist.

What it does to the other titles follows Rocchio's relevance feedback (the
query moves away from the centroid of what was judged not relevant, with a
weight below the positive one: alpha 1, beta 0.75, gamma 0.15 in the textbook
setting, Manning et al. ch. 9) and Pandora's thumbs down ("narrows the DNA" of
the station rather than banning a style):

* **excluded**: the title itself, every other row of the same recording (a
  single and its album take, ``matching.match_key``) and the titles that sound
  ALMOST THE SAME — a stored sound neighbour (``track_neighbor``) at
  ``VERY_CLOSE`` or more AND among the very first of either list;
* **pushed down**: the rest of its first ``PUSH_RANK`` neighbours, the nearest
  to ``FLOOR`` of its score, the farther less. Pushed, not removed: a radio
  seeded right next to them still reaches them, which is "only when the
  context really asks for it";
* nothing else: an artist is disliked on its own (``ArtistMute``), from its page
  or offered once several of its titles were disliked (Deezer does the same).

A disliked ARTIST takes every title it is the MAIN artist of out of the same
places. A title of somebody else it is only featured on stays: that is what
Spotify's "Don't play this artist" does (Spotify Community moderators; Fortune,
2019; Android Authority), and Deezer's "Don't recommend this artist" speaks of
the artist's own songs. One artist, one identity: a Deezer id, the row that
carries it, a row ``entity_ref`` maps to it, and a row with NO Deezer id under
the same name (a person's own files) are the same artist for every write,
removal and filter (``_Identity``); two rows with two Deezer ids never are.

Every read is the database, three statements at most for the titles and five
for the artists (one when none is disliked); the answer is kept per
person for ``TTL`` seconds and dropped when the person changes their list.
"""

import threading
import time
import uuid

from peewee import JOIN, fn

from .db import (
    Artist, ArtistLink, ArtistMute, ArtistRelease, ArtistTop, EntityRef, StarredArtist, Track,
    TrackDislike, TrackNeighbor, User, now,
)

#: A neighbour at least this similar and among the first ``VERY_CLOSE_RANK``
#: of either title's list is the same thing to the ear: excluded with it.
VERY_CLOSE = 0.9
VERY_CLOSE_RANK = 3
#: The disliked title's first ``PUSH_RANK`` neighbours at ``NEAR`` or more
#: are pushed down; the nearest keeps ``FLOOR`` of its score.
NEAR = 0.75
PUSH_RANK = 20
FLOOR = 0.3
#: The dislikes read for one person at most (the newest).
MAX = 2000
#: How long a person's list is kept in memory.
TTL = 120
#: Disliking this many titles of one artist offers to mute the artist.
ARTIST_HINT = 3

_cache = {}
# Bumped by ``invalidate``: a list built from a read made BEFORE the person
# changed their dislikes must not be stored after it (it was, and served for
# ``TTL``: the title just disliked came back for two minutes).
_generation = {}
_lock = threading.Lock()


class Dislikes:
    """``tracks`` disliked, ``excluded`` (them, their other rows and their
    nearly identical neighbours), ``factor`` for the pushed-down neighbours,
    ``deezer`` the Deezer ids of all excluded rows (catalogue candidates).
    ``artists`` holds every row of the disliked artists, ``artist_refs`` their
    Deezer ids, ``artist_names`` the names of those without one, and
    ``artist_tracks`` their titles (``{track id: artist id}``): kept apart from
    ``excluded``, because a radio started ON the artist plays them."""

    def __init__(self):
        self.tracks = set()
        self.excluded = set()
        self.factors = {}
        self.deezer = set()
        self.artists = set()
        self.artist_refs = set()
        self.artist_names = set()
        self.artist_tracks = {}

    def __bool__(self):
        return bool(self.tracks or self.artists or self.artist_refs)

    def out(self, tid) -> bool:
        """A title the app never picks: disliked, or by a disliked artist."""
        return tid in self.excluded or tid in self.artist_tracks

    def artist_out(self, ref, name=None) -> bool:
        """The same for a catalogue artist: its Deezer id, or its name when the
        disliked row has none."""
        return _names_one(ref, name, self.artist_refs, self.artist_names)

    def factor(self, tid) -> float:
        """0 for an excluded title, else what its score is multiplied by."""
        if self.out(tid):
            return 0.0
        return self.factors.get(tid, 1.0)


def _fold(name) -> str:
    return " ".join(str(name or "").split()).casefold()


def _names_one(ref, name, refs, names) -> bool:
    return str(ref) in refs or (bool(names) and bool(name) and _fold(name) in names)


class _Identity:
    """Every row, reference and name of the artists behind ``pairs``
    (``(provider, ref)`` as ``artist_mute`` stores them): three statements,
    none without a pair."""

    def __init__(self, pairs):
        from .deezer import ids as dz_ids

        self.rows = {}  # artist id -> (name, deezer id or None)
        self.refs = {r for p, r in pairs if p == "deezer"}
        self.names = set()
        wanted = {dz_ids.artist_uuid(r) for r in self.refs}
        others = {}
        for p, r in pairs:
            if p == "local":
                try:
                    wanted.add(uuid.UUID(r))
                except ValueError:
                    continue
            else:
                others.setdefault(p, set()).add(r)
        for provider, refs in others.items():
            wanted.update(
                e for (e,) in EntityRef.select(EntityRef.entity)
                .where((EntityRef.kind == "artist") & (EntityRef.provider == provider)
                       & EntityRef.ref.in_(list(refs)))
                .tuples()
            )
        if not wanted:
            return
        self._add(Artist.id.in_(list(wanted)) | Artist.deezer_id.in_(list(self.refs or {""})))
        self.refs.update(str(dz) for _n, dz in self.rows.values() if dz)
        linked = {n for n, dz in self.rows.values() if dz and n}
        alone = {n for n, dz in self.rows.values() if not dz and n}
        self.names = {_fold(n) for n in alone}
        # The twins by name: a row without a Deezer id, on either side.
        cond = None
        if linked:
            cond = Artist.deezer_id.is_null(True) & _named(linked)
        if alone:
            cond = _named(alone) if cond is None else cond | _named(alone)
        if cond is not None:
            self._add(cond)
            self.refs.update(str(dz) for _n, dz in self.rows.values() if dz)

    def _add(self, cond):
        for aid, name, dz in Artist.select(Artist.id, Artist.name, Artist.deezer_id).where(cond).tuples():
            self.rows[aid] = (name, str(dz) if dz else None)

    def pairs(self, given=()):
        """``{provider: refs}``: every way ``artist_mute`` may name them."""
        out = {"deezer": set(self.refs), "local": {str(a) for a in self.rows}}
        for p, r in given:
            out.setdefault(p, set()).add(r)
        if self.rows:
            for p, r in (
                EntityRef.select(EntityRef.provider, EntityRef.ref)
                .where((EntityRef.kind == "artist") & EntityRef.entity.in_(list(self.rows)))
                .tuples()
            ):
                out.setdefault(p, set()).add(r)
        return out

    def holds(self, provider, ref, entity=None, name=None) -> bool:
        return (provider == "deezer" and _names_one(ref, name, self.refs, self.names)) \
            or entity in {str(a) for a in self.rows}

    def keys(self):
        """Every id a client may hold for them."""
        return sorted(self.refs | {str(a) for a in self.rows})


def _named(names):
    return Artist.name.in_(list(names)) | fn.LOWER(Artist.name).in_([n.lower() for n in names])


def _mutes(user):
    return _mutes_and(user, TrackDislike.select(TrackDislike.track).where(TrackDislike.user == user))[0]


def _mutes_and(user, question):
    """The artists ``user`` dislikes, newest first, and whether ``question``
    (a query) finds a row: ONE statement, so asking about artists costs nothing
    to somebody who dislikes none."""
    rows = list(
        User.select(ArtistMute.provider, ArtistMute.ref, fn.EXISTS(question))
        .join(ArtistMute, JOIN.LEFT_OUTER, on=(ArtistMute.user == User.id))
        .where(User.id == user)
        .order_by(ArtistMute.created.desc(), ArtistMute.provider, ArtistMute.ref)
        .limit(MAX)
        .tuples()
    )
    return [(str(p), str(r)) for p, r, _yes in rows if p is not None], bool(rows and rows[0][2])


def artist_state(user, artist=None, ref=None, name=None, entity=None):
    """``(followed, disliked)`` for an artist page: its row, or the Deezer id
    and name of one the library does not hold (from another source, ``entity``: the
    id its row will have). One statement unless the person
    dislikes some artist."""
    from .deezer import ids as dz_ids

    entity = artist.id if artist is not None else entity or dz_ids.artist_uuid(ref)
    pairs, follows = _mutes_and(
        user,
        StarredArtist.select(StarredArtist.starred)
        .where((StarredArtist.user == user) & (StarredArtist.starred == entity)),
    )
    if not pairs:
        return follows, False
    who = _Identity(pairs)
    if artist is not None:
        return follows, artist.id in who.rows
    return follows, _names_one(ref, name, who.refs, who.names)


def rank_factor(rank) -> float:
    """``FLOOR`` for the disliked title's nearest kept neighbour, rising
    linearly to 1 at ``PUSH_RANK``. By rank, not by score: how similar the
    stored scores are depends on the genre (a dense one sits at 0.9
    throughout), the order does not."""
    if rank >= PUSH_RANK:
        return 1.0
    return FLOOR + (1.0 - FLOOR) * max(0, rank) / PUSH_RANK


def load(user, fresh=False) -> Dislikes:
    key = getattr(user, "id", None)
    if key is None:
        return Dislikes()
    if not fresh:
        with _lock:
            hit = _cache.get(key)
        if hit is not None and time.monotonic() - hit[0] < TTL:
            return hit[1]
    with _lock:
        generation = _generation.get(key, 0)
    d = _build(user)
    with _lock:
        if _generation.get(key, 0) == generation:
            if len(_cache) > 512:
                _cache.clear()
            _cache[key] = (time.monotonic(), d)
    return d


def invalidate(user):
    key = getattr(user, "id", user)
    with _lock:
        if len(_generation) > 4096:
            # Forgetting the counters is only safe with the lists they guard.
            _generation.clear()
            _cache.clear()
        _generation[key] = _generation.get(key, 0) + 1
        _cache.pop(key, None)


def _build(user) -> Dislikes:
    from .matching import match_key

    d = Dislikes()
    pairs, titles = _mutes_and(
        user, TrackDislike.select(TrackDislike.track).where(TrackDislike.user == user)
    )
    if pairs:
        who = _Identity(pairs)
        d.artists, d.artist_refs, d.artist_names = set(who.rows), who.refs, who.names
        if d.artists:
            for tid, aid, dz in (
                Track.select(Track.id, Track.artist, Track.deezer_id)
                .where(Track.artist.in_(list(d.artists)))
                .tuples()
            ):
                d.artist_tracks[tid] = aid
                if dz:
                    d.deezer.add(str(dz))
    if not titles:
        return d
    rows = list(
        Track.select(Track.id, Track.artist, Track.title, Track.deezer_id, Artist.name)
        .join(TrackDislike, on=(TrackDislike.track == Track.id))
        .switch(Track)
        .join(Artist, on=(Track.artist == Artist.id))
        .where(TrackDislike.user == user)
        .order_by(TrackDislike.created.desc())
        .limit(MAX)
        .tuples()
    )
    if not rows:
        return d
    keys = set()
    artists = set()
    for tid, aid, title, dz, aname in rows:
        d.tracks.add(tid)
        d.excluded.add(tid)
        if dz:
            d.deezer.add(str(dz))
        artists.add(aid)
        keys.add(match_key({"title": title, "artist": aname}))
    # The other rows of the same recordings: same artist, same key.
    for tid, title, dz, aname in (
        Track.select(Track.id, Track.title, Track.deezer_id, Artist.name)
        .join(Artist, on=(Track.artist == Artist.id))
        .where(Track.artist.in_(list(artists)) & Track.id.not_in(list(d.tracks)))
        .tuples()
    ):
        if match_key({"title": title, "artist": aname}) in keys:
            d.excluded.add(tid)
            if dz:
                d.deezer.add(str(dz))
    # The sound neighbours, in one statement: the disliked title's own list
    # (pushed down by rank), and the lists that hold it (only to find the
    # titles whose very nearest it is).
    ids = list(d.tracks)
    for a, b, score, rank in (
        TrackNeighbor.select(TrackNeighbor.track, TrackNeighbor.neighbor,
                             TrackNeighbor.score, TrackNeighbor.rank)
        .where(TrackNeighbor.score >= NEAR)
        .where((TrackNeighbor.track.in_(ids) & (TrackNeighbor.rank < PUSH_RANK))
               | (TrackNeighbor.neighbor.in_(ids) & (TrackNeighbor.rank < VERY_CLOSE_RANK)))
        .tuples()
    ):
        own = a in d.tracks
        other = b if own else a
        if other in d.tracks:
            continue
        if float(score) >= VERY_CLOSE and rank < VERY_CLOSE_RANK:
            d.excluded.add(other)
            continue
        if own:
            f = rank_factor(rank)
            if f < d.factors.get(other, 1.0):
                d.factors[other] = f
    for tid in d.excluded:
        d.factors.pop(tid, None)
    if len(d.excluded) > len(d.tracks):
        for tid, dz in (
            Track.select(Track.id, Track.deezer_id)
            .where(Track.id.in_(list(d.excluded - d.tracks)) & Track.deezer_id.is_null(False))
            .tuples()
        ):
            d.deezer.add(str(dz))
    return d


def ids(user):
    """The disliked titles of ``user``, newest first."""
    return [
        tid for (tid,) in TrackDislike.select(TrackDislike.track)
        .where(TrackDislike.user == user)
        .order_by(TrackDislike.created.desc())
        .tuples()
    ]


def set_disliked(user, track, on) -> dict:
    """Add (``on``) or remove a dislike. Returns ``{"disliked": on}`` and, when
    the person now dislikes ``ARTIST_HINT`` titles of this artist, the artist
    to offer muting."""
    if on:
        TrackDislike.insert(user=user, track=track, created=now()).on_conflict_ignore().execute()
    else:
        TrackDislike.delete().where(
            (TrackDislike.user == user) & (TrackDislike.track == track)
        ).execute()
    invalidate(user)
    out = {"disliked": bool(on)}
    if on and track.artist_id is not None:
        n = (
            TrackDislike.select()
            .join(Track, on=(TrackDislike.track == Track.id))
            .where((TrackDislike.user == user) & (Track.artist == track.artist_id))
            .count()
        )
        if n >= ARTIST_HINT:
            ar = Artist.get_or_none(Artist.id == track.artist_id)
            if ar is not None and ar.id not in load(user).artists:
                provider, ref = _pair(ar)
                out["artist_hint"] = {"provider": provider, "id": ref, "name": ar.name, "count": n}
    return out


# -- the artists -------------------------------------------------------------------


def _pair(artist):
    return ("deezer", str(artist.deezer_id)) if artist.deezer_id else ("local", str(artist.id))


def set_artist_disliked(user, on, artist=None, pair=None, follow=False) -> dict:
    """Dislike an artist (its row, or the ``(provider, ref)`` of one the library
    does not hold), or take it back, under every name it goes by. Following and
    disliking an artist exclude each other: a dislike ends the follow and says
    so (``unfollowed``), and the undo of that dislike gives it back
    (``follow``). ``keys``: every id a client may know the artist by."""
    pair = _pair(artist) if artist is not None else pair
    who = _Identity([pair])
    _delete_mutes(user, who.pairs([pair]))
    out = {"disliked": bool(on), "keys": sorted({pair[1], *who.keys()})}
    rows = list(who.rows)
    if on:
        ArtistMute.insert(user=user, provider=pair[0], ref=pair[1], created=now()) \
            .on_conflict_ignore().execute()
        if rows and StarredArtist.delete().where(
            (StarredArtist.user == user) & StarredArtist.starred.in_(rows)
        ).execute():
            out["unfollowed"] = True
    elif follow and artist is not None:
        StarredArtist.insert(user=user, starred=artist, date=now()).on_conflict_ignore().execute()
    invalidate(user)
    return out


def _delete_mutes(user, pairs):
    cond = None
    for provider, refs in pairs.items():
        if refs:
            part = (ArtistMute.provider == provider) & ArtistMute.ref.in_(list(refs))
            cond = part if cond is None else cond | part
    if cond is not None:
        ArtistMute.delete().where((ArtistMute.user == user) & cond).execute()


def followed(user, artist):
    """The person follows this artist: they no longer dislike it. The ids a
    client may know it by when they did, else None."""
    if artist.id not in artist_identity(user).rows:
        return None
    pair = _pair(artist)
    who = _Identity([pair])
    _delete_mutes(user, who.pairs([pair]))
    invalidate(user)
    return who.keys()


def artist_identity(user) -> _Identity:
    """The disliked artists alone, for a screen that lists artists."""
    return _Identity(_mutes(user))


def artist_keys(user):
    """Every id a client may hold for the artists ``user`` dislikes."""
    pairs = _mutes(user)
    return sorted({r for _p, r in pairs} | set(_Identity(pairs).keys())) if pairs else []


def artists(user):
    """The disliked artists, newest first, each once: ``id`` (its row, None for
    one the library does not hold), ``deezer_id``, ``name``, ``picture``. Six
    statements at most, whatever the count."""
    pairs = _mutes(user)
    if not pairs:
        return []
    who = _Identity(pairs)
    by_ref = {dz: aid for aid, (_n, dz) in who.rows.items() if dz}
    names, pictures = {}, {}
    bare = [r for p, r in pairs if p == "deezer" and r not in by_ref]
    if bare:
        for ref, name, pic in (
            ArtistLink.select(ArtistLink.other_ref, ArtistLink.other_name, ArtistLink.other_picture)
            .where((ArtistLink.provider == "deezer") & ArtistLink.other_ref.in_(bare)).tuples()
        ):
            names.setdefault(ref, name)
            pictures.setdefault(ref, pic)
        for model in (ArtistTop, ArtistRelease):
            left = [r for r in bare if r not in names]
            if left:
                for ref, name in (
                    model.select(model.artist_ref, model.artist_name)
                    .where((model.provider == "deezer") & model.artist_ref.in_(left))
                    .distinct().tuples()
                ):
                    names.setdefault(ref, name)
    out, seen = [], set()
    for provider, ref in pairs:
        aid = None
        if provider == "deezer":
            aid = by_ref.get(ref)
        elif provider == "local":
            try:
                aid = uuid.UUID(ref)
            except ValueError:
                continue
        if aid is not None and aid not in who.rows:
            continue  # the row is gone with its last file: nothing left to dislike
        if aid is None and provider != "deezer":
            continue
        name, dz = who.rows[aid] if aid is not None else (names.get(ref) or "Artiste inconnu", ref)
        # A Deezer id beside the same name without one is a single artist.
        key = dz or str(aid)
        if key in seen:
            continue
        seen.add(key)
        out.append({
            "id": str(aid) if aid is not None else None,
            "deezer_id": dz or "",
            "name": name,
            "picture": f"/api/cover/{aid}" if aid is not None and dz else pictures.get(ref),
        })
    return out
