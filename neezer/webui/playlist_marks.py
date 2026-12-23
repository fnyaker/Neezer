# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Where each person stopped in each playlist, and the order of its titles.

**The bookmark.** One row per person and playlist (``PlaylistMark``): the title
to go on with, its place in the list this person sees, and the second within it.
It is written by what is sent already, plus one request when the music stops:

* ``POST /api/listen`` (sent at every change of title) moves it to the title
  that follows, at 0 s (:func:`advance`): no request of its own, and an older
  app keeps it too;
* ``PUT /api/playlist/<id>/resume`` ``{id, place, position, age}`` when the
  person pauses, leaves the playlist for something else or closes the app.
  ``age`` is how many seconds ago it was true: a device that was offline sends
  it late, and the latest wins whatever its clock says. The answer is the
  bookmark that holds, the caller's or a later one.

The page (``GET /api/playlist/<id>``) carries it as ``resume``
``{id, place, position, at}``, beside the list. Where it falls in the list is decided by whoever
holds the list (``webapp/src/lib/resume.js``, ``nz-core/playlist/resume.rs``):
the copy of the title nearest to ``place``, else the title now at ``place``,
else (past the end) the playlist was heard through and starts again.

**The order.** ``POST /api/playlist/<id>/shuffle`` ``{version}`` draws a new
stored order here and answers ``{version, order, undo}``: ``order[i]`` is the old
place of the title now at ``i``, so 8 000 titles cost one short request and
40 KB of numbers instead of a list of ids. ``{version, undo}`` puts the exact
former order back: the draw is made again from its seed and inverted.
"""

from __future__ import annotations

import datetime
import random
import uuid

import peewee
from flask import jsonify, request

from .. import playlist_access as placcess
from ..db import PlaylistMark, PlaylistTrack, Track, db, now
from ..deezer import ids
from ..numparse import read_float, read_int
from . import (
    PLAYLIST_BODY_METADATA,
    PLAYLIST_MAX_ORDER,
    _playlist_body,
    _playlist_conflict,
    _playlist_expected,
    _playlist_guard,
    _resolve_db_playlist,
    _valid_id,
    _visible_playlist_count,
    _visible_playlist_rows,
    login_required,
    webapi,
)

#: A position is a second of a title: a day is more than any file holds.
MAX_POSITION = 86400
#: A device offline for longer than this has nothing left to say.
MAX_AGE = 400 * 86400
#: This close to its end a title was heard through.
DONE_TAIL = 15
#: A ``/listen`` sent behind the next title does not take back the second a
#: pause says of it, whichever of the two arrives first.
SETTLE = datetime.timedelta(seconds=60)


def track_uuid(raw):
    """The row a client-supplied track id names, or None."""
    if raw is None or isinstance(raw, bool):
        return None
    text = str(raw)
    if _valid_id(text):
        return ids.track_uuid(text)
    try:
        return uuid.UUID(text)
    except ValueError:
        return None


def payload(mark):
    """``resume`` of a page, or None."""
    if mark is None:
        return None
    return {
        "id": str(mark.track_id) if mark.track_id else None,
        "place": mark.place,
        "position": mark.position,
        "at": int(mark.updated.timestamp() * 1000),
    }


def of(user, playlist):
    return PlaylistMark.get_or_none(
        (PlaylistMark.user == user) & (PlaylistMark.playlist == playlist)
    )


def write(user, playlist, track_id, place, position, at):
    """Keep this bookmark unless a later one is there; returns what holds."""
    mine = (PlaylistMark.user == user) & (PlaylistMark.playlist == playlist)
    fields = {"track": track_id, "place": place, "position": position, "updated": at}
    # A ``/listen`` waits for the link to be free: the start of this very title,
    # told after the second heard in it, is not later than it.
    start = (PlaylistMark.track == track_id) & (PlaylistMark.position == 0)
    older = (PlaylistMark.updated <= at) | (start & (PlaylistMark.updated <= at + SETTLE))
    moved = PlaylistMark.update(**fields).where(mine & older).execute()
    if not moved and of(user, playlist) is None:
        try:
            with db.atomic():
                PlaylistMark.create(user=user, playlist=playlist, **fields)
        except peewee.IntegrityError:  # another device's came in between
            PlaylistMark.update(**fields).where(mine & older).execute()
    return of(user, playlist)


def forget(user, playlist):
    PlaylistMark.delete().where(
        (PlaylistMark.user == user) & (PlaylistMark.playlist == playlist)
    ).execute()


def _seen(playlist, user):
    """The rows of the list this person sees, to be narrowed: a bookmark costs a
    few indexed reads at every change of title, never the whole list."""
    return Track.visible(
        PlaylistTrack.select(PlaylistTrack.index, PlaylistTrack.track)
        .join(Track, on=(PlaylistTrack.track == Track.id))
        .where(PlaylistTrack.playlist == playlist.id),
        user,
    )


def _places(seen, track_id):
    """Every place of a title in the list this person sees."""
    if track_id is None:
        return []
    copies = [index for index, _ in seen.where(PlaylistTrack.track == track_id).tuples()]
    return [seen.where(PlaylistTrack.index < index).count() for index in copies]


def advance(user, left, listened, data):
    """The bookmark a ``/listen`` moves: the next title of the playlist, or its end.

    Shuffled listening has no place in the list, and never touches it.
    """
    context = data.get("context")
    if (
        not isinstance(context, dict)
        or context.get("kind") != "playlist"
        or data.get("shuffle")
    ):
        return
    playlist = _resolve_db_playlist(context.get("id"))
    if playlist is None or placcess.role_for(playlist, user) is None:
        return
    seen = _seen(playlist, user)
    mark = of(user, playlist)
    near = mark.place if mark is not None else 0
    following = track_uuid(data.get("next_id"))
    places = _places(seen, following)
    if places:
        # The next copy of a title held twice, else the nearest one.
        place = min(places, key=lambda i: (i < near, abs(i - near)))
        if (
            mark is not None and mark.track_id == following and mark.position
            and now() - mark.updated < SETTLE
        ):
            return
        write(user, playlist, following, place, 0, now())
    elif left is not None and listened >= (left.duration or 0) - DONE_TAIL:
        last = seen.order_by(PlaylistTrack.index.desc()).tuples().first()
        if last is not None and last[1] == left.id:
            write(user, playlist, None, _visible_playlist_count(playlist, user), 0, now())


@webapi.route("/playlist/<playlist_id>/resume", methods=["PUT"])
@login_required
def set_playlist_mark(playlist_id):
    """Write the caller's own bookmark; whoever may read the list has one."""
    playlist, _role, error = _playlist_guard(playlist_id, "read")
    if error:
        return error
    data, error = _playlist_body(PLAYLIST_BODY_METADATA)
    if error:
        return error
    try:
        place = read_int(data.get("place"), 0, PLAYLIST_MAX_ORDER * 10)
        position = int(read_float(data.get("position") or 0))
        age = float(read_float(data.get("age") or 0))
    except (TypeError, ValueError, OverflowError):
        return jsonify({"error": "invalid position"}), 400
    if not 0 <= position <= MAX_POSITION or not 0 <= age <= MAX_AGE:
        return jsonify({"error": "invalid position"}), 400
    track_id = track_uuid(data.get("id"))
    if data.get("id") is not None and track_id is None:
        return jsonify({"error": "invalid id"}), 400
    # The caller names a place in its QUEUE, which other titles may have moved.
    # One queued among the list's own is not in it: its place is all it says.
    places = _places(_seen(playlist, request.webuser), track_id)
    held = bool(places)
    if held:
        place = min(places, key=lambda i: abs(i - place))
    at = now() - datetime.timedelta(seconds=int(age))
    mark = write(
        request.webuser, playlist, track_id if held else None, place, position if held else 0, at
    )
    return jsonify({"resume": payload(mark)})


def drawn(seed, count):
    """The old place of each title once ``seed`` has been drawn."""
    order = list(range(count))
    random.Random(seed).shuffle(order)  # nosec B311 - an order to listen in, not a secret
    return order


@webapi.route("/playlist/<playlist_id>/shuffle", methods=["POST"])
@login_required
def shuffle_playlist(playlist_id):
    """Shuffle the stored order for good, or put back the one a draw replaced.

    Owner, editor or admin, on the version they saw. Only the rows the caller
    sees change places: somebody else's private upload keeps the slot it had.
    """
    playlist, _role, error = _playlist_guard(playlist_id, "edit")
    if error:
        return error
    data, error = _playlist_body(PLAYLIST_BODY_METADATA)
    if error:
        return error
    expected, error = _playlist_expected(data, "version")
    if error:
        return error
    if expected is None:
        return jsonify({"error": "invalid version"}), 400
    undo = data.get("undo")
    if undo is not None and (isinstance(undo, bool) or not isinstance(undo, int) or undo < 0):
        return jsonify({"error": "invalid undo"}), 400
    fields = (PlaylistTrack.playlist, PlaylistTrack.track, PlaylistTrack.index)
    try:
        with db.atomic():
            version = placcess.bump_version(playlist, expected, request.webuser)
            # Read after the CAS took the row's lock, like every other write.
            visible = _visible_playlist_rows(playlist, request.webuser)
            count = len(visible)
            if undo is None:
                seed = random.SystemRandom().getrandbits(48)
                order = drawn(seed, count)
                while len({row[2] for row in visible}) > 1 and all(
                    visible[old][2] == row[2] for old, row in zip(order, visible)
                ):  # two titles, or the one draw that changes nothing
                    seed = random.SystemRandom().getrandbits(48)
                    order = drawn(seed, count)
            else:
                seed = None
                order = [0] * count
                for place, old in enumerate(drawn(undo, count)):
                    order[old] = place
            slots = dict(
                PlaylistTrack.select(PlaylistTrack.id, PlaylistTrack.track)
                .where(PlaylistTrack.playlist == playlist.id)
                .order_by(PlaylistTrack.index)
                .tuples()
            )
            for row, old in zip(visible, order):
                slots[row[0]] = visible[old][2]
            rows = [(playlist.id, track, i) for i, track in enumerate(slots.values())]
            PlaylistTrack.delete().where(PlaylistTrack.playlist == playlist.id).execute()
            for i in range(0, len(rows), 300):
                PlaylistTrack.insert_many(rows[i : i + 300], fields=fields).execute()
            # The person drew a new order to hear it from its first title.
            if undo is None:
                forget(request.webuser, playlist)
    except placcess.VersionConflict as exc:
        return _playlist_conflict(exc.playlist, "content")
    out = {"ok": True, "version": version, "order": order}
    if seed is not None:
        out["undo"] = seed
    return jsonify(out)
