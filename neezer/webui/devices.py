# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Appareils »: the players open on one account, and taking control of one.

Between two devices of the same account there is no link to send: each is
logged in as itself, with its normal session, and may drive the other. The
channel is the remote control's (``remote.py``): the same state, queue,
commands and acknowledgements, reached with ``device=`` instead of a lent
session. What this module adds is only how a device is FOUND and WOKEN.

**Presence costs almost nothing.** Nothing holds a connection (one worker, a
handful of threads), and a page never decides by itself how often to ask: a
device that plays, or that somebody is looking at, says « here » and the
server answers when to say it again (``next``):

- 2 minutes when the account has one device only: nobody could drive it, and
  a second one opened for the first time still finds it soon;
- 20 s when it has others, 8 s once one of them is awake too (somebody holds
  the phone the control would be taken from);
- 60 s for a phone playing screen off on a mobile link: its radio must sleep;
- 1.5 s while the list is open on another device, so that the tap which takes
  control finds the player listening;
- nothing at all once it is silent and out of sight (``away``).

A device being driven runs the remote control's own two loops instead.

The answer also carries ``rev``: how many times the OTHER devices changed what
this one shows of the account (its hearts, its playlists). A page in front of
somebody reads those again when it moves, and asks nothing otherwise.

The live part is in memory, like the channels; the table keeps the names.
"""

from __future__ import annotations

import hashlib
import threading
import time
from datetime import timedelta

from flask import jsonify, request, session

from ..db import PlayerDevice, now
from . import _json_object, login_required, webapi

KINDS = ("web", "app", "desktop")

SOLO_EVERY = 120.0
EVERY = 20.0
NEAR_EVERY = 8.0
FAR_EVERY = 60.0
LIST_EVERY = 1.5

LIST_OPEN = 8.0  # s since the last read of the list before it counts as closed
KNOWN_DAYS = 30  # a device unseen for longer no longer counts as another one
KEEP_DAYS = 90
MAX_DEVICES = 24
SEEN_EVERY = 3600.0
KNOWN_TTL = 60.0
MAX_HERE = 2048


class _Here:
    """What one device last said of itself."""

    __slots__ = ("label", "kind", "playing", "p", "duration", "track", "modes", "at", "next")

    def awake(self, t):
        return t - self.at < self.next * 2.5 + 10

    def position(self, t):
        p = self.p + (t - self.at if self.playing else 0.0)
        return min(p, self.duration) if self.duration > 0 else p


_lock = threading.Lock()
_here: dict = {}  # (uid, device) -> _Here
_lists: dict = {}  # uid -> monotonic of the last read of the list
_known: dict = {}  # uid -> (read at, {device: shown name})
_stamped: dict = {}  # (uid, device) -> monotonic of the last `seen` write
_edits: dict = {}  # uid -> {device or "": how many changes it made}

# The writes another device of the account shows: hearts, « je n'aime pas »,
# playlists and their folders.
SHOWN_ELSEWHERE = {
    "favorite", "favorite_entity", "dislike",
    "create_playlist", "edit_playlist", "delete_playlist",
    "add_playlist_tracks", "remove_playlist_tracks", "reorder_playlist",
    "create_playlist_folder", "edit_playlist_folder", "delete_playlist_folder",
    "reorder_playlist_folders", "playlist_leave",
}


@webapi.after_request
def _note_change(resp):
    name = (request.endpoint or "").rsplit(".", 1)[-1]
    if name in SHOWN_ELSEWHERE and request.method != "GET" and resp.status_code < 300:
        user = getattr(request, "webuser", None)
        if user is not None:
            with _lock:
                if len(_edits) > 4096:
                    _edits.clear()
                mine = _edits.setdefault(str(user.id), {})
                device = session.get("here") or ""
                if len(mine) > 2 * MAX_DEVICES and device not in mine:
                    device = ""
                mine[device] = mine.get(device, 0) + 1
    return resp


def rev(uid, device):
    with _lock:
        return sum(n for d, n in _edits.get(uid, {}).items() if d != device)


def _row_id(uid, device):
    return hashlib.sha256(f"{uid}\0{device}".encode()).hexdigest()


def known(uid):
    """``{device: shown name}`` of the account's devices. One query a minute."""
    t = time.monotonic()
    with _lock:
        hit = _known.get(uid)
    if hit is not None and t - hit[0] < KNOWN_TTL:
        return hit[1]
    since = now() - timedelta(days=KNOWN_DAYS)
    names = {
        r.device: r.name or r.label
        for r in PlayerDevice.select().where(
            (PlayerDevice.user == uid) & (PlayerDevice.seen > since)
        )
    }
    with _lock:
        if len(_known) > 1024:
            _known.clear()
        _known[uid] = (t, names)
    return names


def _forget_known(uid):
    with _lock:
        _known.pop(uid, None)


def _register(uid, device, label, kind):
    """The device's row: made on its first « here », stamped once an hour."""
    t = time.monotonic()
    with _lock:
        if t - _stamped.get((uid, device), -1e9) < SEEN_EVERY:
            return
        if len(_stamped) > 4096:
            _stamped.clear()
        _stamped[(uid, device)] = t
    key = _row_id(uid, device)
    done = (
        PlayerDevice.update(label=label, kind=kind, seen=now())
        .where(PlayerDevice.id == key)
        .execute()
    )
    if not done:
        PlayerDevice.insert(
            id=key, user=uid, device=device, label=label, kind=kind, seen=now()
        ).on_conflict_ignore().execute()
        rows = list(
            PlayerDevice.select(PlayerDevice.id, PlayerDevice.seen)
            .where(PlayerDevice.user == uid)
            .order_by(PlayerDevice.seen.desc())
        )
        limit = now() - timedelta(days=KEEP_DAYS)
        gone = [r.id for i, r in enumerate(rows) if i >= MAX_DEVICES or r.seen < limit]
        if gone:
            PlayerDevice.delete().where(PlayerDevice.id.in_(gone)).execute()
    _forget_known(uid)


def here(uid, device):
    """What this device last said, while it can still be woken; else None."""
    t = time.monotonic()
    with _lock:
        h = _here.get((uid, device))
        return h if h is not None and h.awake(t) else None


def forget(uid, device):
    """The device signed out, or left: it is no longer offered."""
    with _lock:
        _here.pop((uid, device), None)


@webapi.route("/remote/here", methods=["POST"])
@login_required
def remote_here():
    from . import cast
    from . import remote as R

    data = _json_object()
    device = data.get("device")
    if (
        not isinstance(device, str)
        or not R._DEVICE_RE.match(device)
        or device.startswith(cast.PREFIX)
    ):
        return jsonify({"error": "invalid device"}), 400
    uid = str(request.webuser.id)
    if data.get("away"):
        forget(uid, device)
        return jsonify({"next": 0, "driven": False})
    kind = data.get("kind") if data.get("kind") in KINDS else "web"
    label = R._text(data.get("label"), 64) or "Appareil"
    _register(uid, device, label, kind)
    if session.get("here") != device:
        session["here"] = device  # signing out forgets it at once
    others = [d for d in known(uid) if d != device]
    h = _Here()
    h.label, h.kind = label, kind
    h.playing = bool(data.get("playing"))
    h.p = R._num(data.get("p"), 0, 86400 * 2, 0.0)
    h.duration = R._num(data.get("duration"), 0, 86400 * 2, 0.0)
    h.track = R.clean_track(data.get("track"))
    h.modes = {k: data.get(k) for k in ("volume", "muted", "shuffle", "repeat")}
    h.at = t = time.monotonic()
    with _lock:
        if t - _lists.get(uid, -1e9) < LIST_OPEN:
            h.next = LIST_EVERY
        elif not others:
            h.next = SOLO_EVERY
        elif data.get("far"):
            h.next = FAR_EVERY
        else:
            near = any(d in others and v.awake(t) for (u, d), v in _here.items() if u == uid)
            h.next = NEAR_EVERY if near else EVERY
        if len(_here) >= MAX_HERE:
            for k in [k for k, v in _here.items() if not v.awake(t)] or [next(iter(_here))]:
                del _here[k]
        _here[(uid, device)] = h
    return jsonify({"next": h.next, "driven": R.driven(uid, device), "rev": rev(uid, device)})


@webapi.route("/remote/devices")
@login_required
def remote_devices():
    """The other players awake on this account. Read every few seconds while
    the list is on screen, and only then."""
    from . import cast
    from . import remote as R

    uid = str(request.webuser.id)
    mine = request.args.get("device")
    names = known(uid)
    t = time.monotonic()
    with _lock:
        if len(_lists) > 1024:
            _lists.clear()
        _lists[uid] = t
        live = [(d, h) for (u, d), h in _here.items() if u == uid and d != mine and h.awake(t)]
    out = [
        {
            "device": d,
            "name": names.get(d) or h.label,
            "kind": h.kind,
            "playing": h.playing,
            "track": h.track,
            "p": round(h.position(t), 2),
            "duration": h.duration,
            "driver": R.driver_name(uid, d, but=mine),
        }
        for d, h in live
    ]
    out.sort(key=lambda x: (not x["playing"], x["name"].casefold(), x["device"]))
    return jsonify(
        {"devices": out, "name": names.get(mine), "screens": cast.links_of(request.webuser)}
    )


@webapi.route("/remote/devices/<device>", methods=["PATCH"])
@login_required
def remote_device_rename(device):
    from . import remote as R

    name = R._text(_json_object().get("name"), 40)
    name = name.strip() if name else ""
    uid = str(request.webuser.id)
    # An empty name gives the device its own back.
    done = (
        PlayerDevice.update(name=name or None)
        .where(PlayerDevice.id == _row_id(uid, device), PlayerDevice.user == uid)
        .execute()
    )
    if not done and not PlayerDevice.select().where(
        PlayerDevice.id == _row_id(uid, device)
    ).exists():
        return jsonify({"error": "not found"}), 404
    _forget_known(uid)
    return jsonify({"name": known(uid).get(device)})


def _reset_for_tests():
    with _lock:
        _here.clear()
        _lists.clear()
        _known.clear()
        _stamped.clear()
        _edits.clear()
