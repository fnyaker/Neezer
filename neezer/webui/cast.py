# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Diffuser »: a link that MAKES a player of whatever opens it.

A television, a projector, a friend's laptop: anything with a browser opens the
link and becomes a player the account drives. It has no account, no library and
no queue of its own; it only plays what it is told and says where it is. The
driving side is the remote control's, unchanged (``remote.py``: the same state,
queue and commands, for the device ``cast-<id>``); this module is the player
that answers it.

**The queue lives here**, not in the phone (``castplayer.py``): the phone may
sleep, close or lose its link and the music goes on, as with a Google Cast
receiver. It is copied to the disk cache, so a restart of the server resumes.

**What the link gives** is what is being played, and nothing else:

- the token is ``<id>.<mac>``, the mac an HMAC under the app's secret key of
  the id AND the owner's session epoch: a copy of the table opens nothing, and
  a password change closes every screen;
- the page never sees an id of ours. A title is ``m``, an HMAC of the link and
  the title, looked up only among the title playing, the one before it (its
  last seconds), the next ones WHEN the driver shows them, and the very next
  one in the last half minute. Nothing else resolves, whatever is sent;
- the row, its expiry and its owner are read again on every request;
- one page per link: a second one waits for the first to leave.

**Quiet.** No clock, no chunks, no held connection: one small POST a second
while somebody drives, one every 5 s while it plays alone, 15 s once paused.

A listen is written by the server, to the account that drives, and never
longer than what the server's own clock saw pass.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import threading
import time
from datetime import timedelta

from flask import current_app, jsonify, request, send_file
from werkzeug.datastructures import ImmutableMultiDict
from werkzeug.exceptions import RequestEntityTooLarge

from .. import archiver
from ..db import CastLink, User, now
from ..providers.errors import ProviderError
from . import _json_object, login_required, webapi
from .castplayer import CastPlayer
from .playlist_share import _RequestLimiter

logger = logging.getLogger(__name__)

PREFIX = "cast-"
MAX_LINKS = 8
TTL = 30 * 24 * 3600
VIEWS = ("title", "next", "animation")
QUALITIES = ("FLAC", "OPUS_320", "OPUS_256", "OPUS_192", "OPUS_128", "OPUS_64")
SHOWN_NEXT = 4  # titles named by the « next » view
PRELOAD = 30.0  # s before the end, the next title may be fetched

DRIVEN_EVERY = 1.0
PLAYING_EVERY = 5.0
IDLE_EVERY = 15.0
WATCHED = 10.0  # s: the list asks every 2 or 3
IDLE_AFTER = 600.0  # s without a command before a silent screen slows down
DRIVER_SEEN = 12.0
SAVE_EVERY = 20.0
MAX_FAILS = 4  # titles in a row that would not play, before it stops

_DOMAIN = b"ns-cast-link:"
_TOKEN_RE = re.compile(r"\A([A-Za-z0-9_-]{16,24})\.([A-Za-z0-9_-]{24})\Z")
_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{16,24}\Z")
_RID_RE = re.compile(r"\A[A-Za-z0-9_-]{8,40}\Z")
_M_RE = re.compile(r"\A[A-Za-z0-9_-]{16}\Z")

_sync_limiter = _RequestLimiter(max_requests=1500, window=600)
_media_limiter = _RequestLimiter(max_requests=600, window=600)
_pair_limiter = _RequestLimiter(max_requests=30, window=600)
_poll_limiter = _RequestLimiter(max_requests=700, window=600)
_code_limiter = _RequestLimiter(max_requests=20, window=600)
_create_limiter = _RequestLimiter(max_requests=60, window=3600)


# -- the link ---------------------------------------------------------------------


def _mac(data: str) -> str:
    key = current_app.secret_key
    if isinstance(key, str):
        key = key.encode()
    digest = hmac.new(key, _DOMAIN + data.encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode()


def token_for(row, epoch) -> str:
    return f"{row.id}.{_mac(f'{row.id}:{epoch or 0}')[:24]}"


def _alive(row):
    return row is not None and row.revoked is None and (row.expires is None or row.expires > now())


def live(token):
    """``(row, owner)`` of a token that still opens a screen, else None. Never
    cached: a link that was cut is dead on the next request."""
    m = _TOKEN_RE.match(token.strip()) if isinstance(token, str) else None
    if m is None:
        return None
    row = CastLink.get_or_none(CastLink.id == m.group(1))
    if not _alive(row):
        return None
    owner = User.get_or_none(User.id == row.user_id)
    if owner is None or owner.disabled:
        return None
    if not hmac.compare_digest(token.strip(), token_for(row, owner.session_epoch)):
        return None
    return row, owner


def purge():
    """The links that open nothing any more: how many. A cut one answers « gone »
    without its row, and nothing lists it."""
    return CastLink.delete().where(
        CastLink.revoked.is_null(False) | (CastLink.expires <= now())
    ).execute()


def _own_link(link_id):
    if not _ID_RE.match(link_id):  # a NUL in it is an error to PostgreSQL
        return None
    row = CastLink.get_or_none((CastLink.id == link_id) & (CastLink.user == request.webuser.id))
    return row if _alive(row) else None


# -- the screen --------------------------------------------------------------------


class _Screen:
    """The live side of one link: its player, and the page that plays it."""

    def __init__(self, row):
        self.id = row.id
        self.uid = str(row.user_id)
        self.view, self.quality = row.view, row.quality
        self.player = CastPlayer()
        self.boot = secrets.token_urlsafe(4)
        self.previous = None
        self.rid = None  # the page that has the seat
        self.seen = 0.0
        self.said = ""
        self.wait = PLAYING_EVERY
        self.drivers = {}  # cid -> monotonic of its last read
        self.touched = time.monotonic()  # last command, or the page's opening
        self.watched = -WATCHED  # last time its owner's list showed it
        self.seq = 0
        self.fails = 0
        self.fault = None
        self.fault_n = 0
        # What was heard of the title that plays, on this server's clock.
        self.heard, self.last_p, self.last_t = 0.0, None, 0.0
        self.saved = 0.0
        self.fetched = 0  # the run whose next title was asked for
        self.stamped = 0.0

    def open(self, t):
        return self.rid is not None and t - self.seen < self.wait * 2.5 + 6

    def driven(self, t):
        return t - self.watched < WATCHED or any(
            t - at < DRIVER_SEEN for at in self.drivers.values()
        )


_lock = threading.RLock()
_screens: dict = {}  # link id -> _Screen


def _cache_key(link_id):
    return f"cast-{link_id}.json"


def _screen(row):
    """Under _lock. The link's screen, read back from the disk after a restart."""
    s = _screens.get(row.id)
    if s is None:
        s = _screens[row.id] = _Screen(row)
        cache = current_app.cache
        try:
            if cache.has(_cache_key(row.id)):
                kept = json.loads(cache.get_value(_cache_key(row.id)))
                rid = kept.pop("rid", None)
                s.player.load(kept)
                # The page that had the seat is on its way back to it.
                if isinstance(rid, str):
                    s.rid, s.seen = rid, time.monotonic()
        except Exception:
            logger.debug("cast: could not read %s back", row.id, exc_info=True)
    s.view, s.quality = row.view, row.quality
    return s


def _save(s, t):
    """Under _lock."""
    s.saved = t
    try:
        current_app.cache.set(_cache_key(s.id), json.dumps({**s.player.dump(t), "rid": s.rid}).encode())
    except Exception:
        logger.debug("cast: could not save %s", s.id, exc_info=True)


def _drop(link_id):
    with _lock:
        s = _screens.pop(link_id, None)
    try:
        if current_app.cache.has(_cache_key(link_id)):
            current_app.cache.delete(_cache_key(link_id))
    except Exception:
        logger.debug("cast: could not forget %s", link_id, exc_info=True)
    return s


class _Change:
    """Around anything that may start another title: what was heard of the one
    that leaves is handed back, to be written outside the lock."""

    def __init__(self, s):
        self.s, self.run, self.track, self.listen = s, s.player.run, s.player.track, None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        s = self.s
        if s.player.run == self.run:
            return
        if self.track is not None and s.heard >= 1:
            context = s.player.context or {}
            self.listen = (self.track, int(s.heard), context.get("kind"))
        s.previous = self.track
        s.heard, s.last_p = 0.0, None


def _write_listen(user, listen):
    if listen is None:
        return
    from . import _count_play
    from .refs import resolve_track

    track, heard, kind = listen
    _count_play(user, resolve_track(track["deezer_id"]), heard, kind)


# -- the driving side: what remote.py hands over for a « cast- » device -------------


class Grant:
    """One of the account's devices driving a screen. Shaped like remote.py's
    own grants, so its routes read it without knowing."""

    level = "admin"
    label = ""

    def __init__(self, row, me, my_name):
        self.row = row
        self.user_id = str(row.user_id)
        self.device = PREFIX + row.id
        self.device_name = row.name or "Écran"
        self.id = f"own:{me}"
        self.own = my_name
        self.screen = True


def grant(device, me, my_name):
    row = _own_link(device[len(PREFIX):])
    return Grant(row, me, my_name) if row is not None else None


def _qv(s):
    return f"{s.boot}.{s.player.queued}"


def _settings(row):
    return {"player.quality": row.quality}


def state(g, sv):
    """``GET /remote/state`` for a screen."""
    from .remote import server_ms

    t = time.monotonic()
    with _lock:
        s = _screen(g.row)
        s.drivers[g.id] = t
        p = s.player
        out = {
            "remote": {"level": "admin", "label": "", "device": g.device_name},
            "screen": True,
            "online": s.open(t),
            "waking": False,
            "state": {
                "index": p.index,
                "playing": p.playing,
                "p": p.position(t),
                "duration": p.length(),
                "volume": p.volume,
                "muted": p.muted,
                "shuffle": p.shuffle,
                "repeat": p.repeat,
                "status": "loading" if p.playing and not p.moving and s.open(t) else "",
                "blocked": s.said == "blocked",
                "track": p.track,
                "context": p.context,
                "fault": s.fault,
                "qv": _qv(s),
                "t": server_ms(),
            },
            "qv": _qv(s),
            "sv": s.quality,
            "ack": s.seq,
            "seq": s.seq,
            "now": server_ms(),
        }
    if sv != out["sv"]:
        out["settings"] = _settings(g.row)
    return out


def queue(g):
    with _lock:
        s = _screen(g.row)
        return {"qv": _qv(s), "queue": s.player.queue}


def command(g, op, args):
    """Runs one command at once: the player is here. ``args`` were vetted by
    remote.py; a setting is the quality or nothing."""
    t = time.monotonic()
    if op == "set":
        if args.get("key") != "player.quality" or args.get("value") not in QUALITIES:
            return None
        CastLink.update(quality=args["value"]).where(CastLink.id == g.row.id).execute()
        g.row.quality = args["value"]
    with _lock:
        s = _screen(g.row)
        s.drivers[g.id] = s.touched = t
        s.seq += 1
        with _Change(s) as change:
            if op != "set":
                s.player.command(op, args, t)
        if change.run != s.player.run:
            s.fails = 0
        if op != "volume" or t - s.saved > SAVE_EVERY:
            _save(s, t)
        seq = s.seq
    _write_listen(request.webuser, change.listen)
    return {"seq": seq}


def leave(uid, device, cid):
    if not device.startswith(PREFIX):
        return
    with _lock:
        s = _screens.get(device[len(PREFIX):])
        if s is not None and s.uid == uid:
            s.drivers.pop(cid, None)


# -- the owner's links --------------------------------------------------------------


def _name(track, key, field):
    """The rows of the app carry an object, older ones a plain name."""
    value = track.get(key)
    if isinstance(value, dict):
        value = value.get(field)
    return value if isinstance(value, str) else ""


def _artist(track):
    said = track.get("display_artist")
    return said if isinstance(said, str) and said else _name(track, "artist", "name")


def _link_json(row, epoch, t=None):
    t = time.monotonic() if t is None else t
    token = token_for(row, epoch)
    with _lock:
        s = _screen(row)
        p = s.player
        return {
            "id": row.id,
            "device": PREFIX + row.id,
            "name": row.name or "Écran",
            "view": row.view,
            "quality": row.quality,
            "path": f"{request.script_root.rstrip('/')}/cast/{token}",
            "expires": row.expires.isoformat() if row.expires else None,
            "online": s.open(t),
            "playing": p.playing,
            "track": p.track,
            "p": round(p.position(t), 2),
            "duration": p.length(),
        }


def links_of(user):
    rows = CastLink.select().where(
        (CastLink.user == user.id) & CastLink.revoked.is_null(True)
    ).order_by(CastLink.created)
    rows = [r for r in rows if _alive(r)]
    # The person has the list in hand: the title that follows must not wait for
    # the slow question of a silent screen.
    t = time.monotonic()
    with _lock:
        for r in rows:
            if r.id in _screens:
                _screens[r.id].watched = t
    return [_link_json(r, user.session_epoch) for r in rows]


def _choices(data):
    """``(fields, error)`` of what the owner sets on a link."""
    from .remote import _text

    out = {}
    if "view" in data:
        if data["view"] not in VIEWS:
            return None, (jsonify({"error": "unknown view"}), 400)
        out["view"] = data["view"]
    if "quality" in data:
        if data["quality"] not in QUALITIES:
            return None, (jsonify({"error": "unknown quality"}), 400)
        out["quality"] = data["quality"]
    if "name" in data:
        name = _text(data["name"], 40)
        out["name"] = name.strip() or None if name else None
    return out, None


@webapi.route("/cast/links")
@login_required
def cast_links():
    return jsonify({"links": links_of(request.webuser)})


@webapi.route("/cast/links", methods=["POST"])
@login_required
def cast_link_create():
    """A new screen; with ``code``, the one that shows this code opens it."""
    refused = _over(_create_limiter, str(request.webuser.id))
    if refused:
        return refused
    data = _json_object()
    fields, err = _choices(data)
    if err:
        return err
    waiting = None
    if "code" in data:
        allowed, _ = _code_limiter.allow(str(request.webuser.id))
        if not allowed:
            return jsonify({"error": "too many requests"}), 429
        waiting = _waiting(data.get("code"))
        if waiting is None:
            return jsonify({"error": "unknown code"}), 404
    rows = [
        r
        for r in CastLink.select()
        .where((CastLink.user == request.webuser.id) & CastLink.revoked.is_null(True))
        .order_by(CastLink.created)
        if _alive(r)
    ]
    if len(rows) >= MAX_LINKS:
        return jsonify({"error": "too many screens", "max": MAX_LINKS}), 409
    if "name" not in fields:
        taken = {r.name for r in rows}
        names = ("Écran" if n == 1 else f"Écran {n}" for n in range(1, MAX_LINKS + 2))
        fields["name"] = next(n for n in names if n not in taken)
    fields.setdefault("view", "title")
    fields.setdefault("quality", "OPUS_320")
    row = CastLink.create(
        id=secrets.token_urlsafe(16),
        user=request.webuser.id,
        created=now(),
        expires=now() + timedelta(seconds=TTL),
        **fields,
    )
    if waiting is not None:
        waiting["token"] = token_for(row, request.webuser.session_epoch)
    return jsonify(_link_json(row, request.webuser.session_epoch)), 201


@webapi.route("/cast/links/<link_id>", methods=["PATCH"])
@login_required
def cast_link_update(link_id):
    row = _own_link(link_id)
    if row is None:
        return jsonify({"error": "not found"}), 404
    fields, err = _choices(_json_object())
    if err:
        return err
    if fields:
        CastLink.update(**fields).where(CastLink.id == row.id).execute()
        row = CastLink.get_by_id(row.id)
    return jsonify(_link_json(row, request.webuser.session_epoch))


@webapi.route("/cast/links/<link_id>", methods=["DELETE"])
@login_required
def cast_link_revoke(link_id):
    row = _own_link(link_id)
    if row is None:
        return jsonify({"error": "not found"}), 404
    CastLink.update(revoked=now()).where(CastLink.id == row.id).execute()
    with _lock:
        s = _screens.get(row.id)
        listen = None
        if s is not None and s.player.track is not None and s.heard >= 1:
            listen = (s.player.track, int(s.heard), (s.player.context or {}).get("kind"))
    _drop(row.id)
    _write_listen(request.webuser, listen)
    return "", 204


# -- a screen that asks to be driven: a short address and a code ---------------------
#
# The flow of RFC 8628 (a device with no keyboard): the television opens /tv,
# shows a code, and the phone, which is logged in, says « this one ».

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # none that read alike
CODE_LENGTH = 6
CODE_TTL = 600.0
MAX_CODES = 256
#: Bytes of a body anybody may send without an account.
MAX_BODY = 4096
_codes: dict = {}  # code -> {"secret", "at", "token"}


def _waiting(code):
    if not isinstance(code, str):
        return None
    code = re.sub(r"[^A-Z0-9]", "", code.upper()[:16])
    with _lock:
        w = _codes.get(code)
        return w if w and time.monotonic() - w["at"] < CODE_TTL and "token" not in w else None


@webapi.route("/cast/pair", methods=["POST"])
def cast_pair():
    refused = _over(_pair_limiter, request.remote_addr or "")
    if refused:
        return refused
    t = time.monotonic()
    with _lock:
        for k in [k for k, w in _codes.items() if t - w["at"] > CODE_TTL]:
            del _codes[k]
        if len(_codes) >= MAX_CODES:
            return _quiet(jsonify({"error": "busy"})), 503
        code = next(
            c
            for c in iter(lambda: "".join(secrets.choice(CODE_ALPHABET) for _ in range(CODE_LENGTH)), None)
            if c not in _codes
        )
        secret = secrets.token_urlsafe(18)
        _codes[code] = {"secret": secret, "at": t}
    return _quiet(jsonify({"code": code, "secret": secret, "ttl": int(CODE_TTL)}))


@webapi.route("/cast/pair/poll", methods=["POST"])
def cast_pair_poll():
    refused = _over(_poll_limiter, request.remote_addr or "")
    if refused:
        return refused
    request.max_content_length = MAX_BODY
    data = _json_object()
    code, secret = data.get("code"), data.get("secret")
    with _lock:
        w = _codes.get(code) if isinstance(code, str) else None
        if (
            w is None
            or not isinstance(secret, str)
            or not hmac.compare_digest(w["secret"].encode(), secret.encode("utf-8", "replace"))
            or time.monotonic() - w["at"] > CODE_TTL
        ):
            return _quiet(jsonify({"error": "expired"})), 410
        token = w.get("token")
        if token:
            del _codes[code]
    return _quiet(jsonify({"token": token}))


# -- the screen's own routes ------------------------------------------------------------


def _quiet(resp):
    resp.headers["Cache-Control"] = "no-store"
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    resp.headers["Referrer-Policy"] = "no-referrer"
    return resp


def _over(limiter, key):
    allowed, retry = limiter.allow(key)
    if allowed:
        return None
    resp = _quiet(jsonify({"error": "too many requests"}))
    resp.status_code = 429
    resp.headers["Retry-After"] = str(retry)
    return resp


def _gone():
    return _quiet(jsonify({"error": "gone"})), 410


def _m(link_id, track):
    return _mac(f"media:{link_id}:{track['deezer_id']}")[:16]


def _reach(s, t):
    """Under _lock. The titles this link reaches now, by their ``m``."""
    p = s.player
    rows = [p.track, s.previous]
    if s.view == "next":
        rows += p.upcoming(SHOWN_NEXT)
    elif p.length() and p.length() - p.position(t) < PRELOAD + 10:
        rows += p.upcoming(1)
    return {_m(s.id, x): x for x in rows if x}


def _row_of(track, owner):
    from .refs import resolve_track

    request.webuser = owner
    try:
        return resolve_track(track["deezer_id"])
    except Exception:
        logger.debug("cast: %s has no row", track.get("deezer_id"), exc_info=True)
        return None


def _amp(gain):
    """The public page's loudness (« Élevée »), as a factor of the element's
    own volume: a television only ever needs turning down."""
    from . import trackshare as T

    if gain is None or T.NORM_DEFAULT == "off":
        return 1.0
    db = -(gain + T.RG_REFERENCE) + T.NORM_OFFSET[T.NORM_DEFAULT]
    # Never above 1: an element cannot be louder than its file, and a quiet
    # title's factor (3.98 measured) kept « 30 % » at full volume.
    return round(10 ** (max(T.GAIN_MIN_DB, min(0.0, db)) / 20), 4)


def _describe(s, track, first=False, owner=None):
    out = {
        "m": _m(s.id, track),
        "title": _name(track, "title", ""),
        "artist": _artist(track),
        "album": _name(track, "album", "title"),
        "duration": float(track.get("duration") or 0),
    }
    if first:
        out["amp"] = _amp(getattr(_row_of(track, owner), "gain", None))
    return out


def _hear(s, p, t, playing):
    """Under _lock. Counts what was heard since the last word, never more than
    the time that passed here."""
    if playing and s.last_p is not None:
        s.heard += max(0.0, min(p - s.last_p, t - s.last_t + 1.0))
    s.last_p, s.last_t = (p if playing else None), t


@webapi.route("/cast/<token>/sync", methods=["POST"])
def cast_sync(token):
    """The page says where it is; the answer is everything it shows and does."""
    from .remote import _int, _num

    hit = live(token)
    if hit is None:
        return _gone()
    row, owner = hit
    refused = _over(_sync_limiter, f"{row.id}:{request.remote_addr or ''}")
    if refused:
        return refused
    # sendBeacon posts text/plain: read it whatever it is called.
    request.max_content_length = MAX_BODY  # a chunked body says no length
    try:
        data = request.get_json(silent=True, force=True)
    except RequestEntityTooLarge:
        data = None
    data = data if isinstance(data, dict) else {}
    rid = data.get("rid")
    if not isinstance(rid, str) or not _RID_RE.match(rid):
        return _quiet(jsonify({"error": "invalid"})), 400
    t = time.monotonic()
    with _lock:
        s = _screen(row)
        p = s.player
        if data.get("bye"):
            if s.rid == rid:
                p.anchor(p.position(t), t, False)
                s.rid = None
                _save(s, t)
            return _quiet(jsonify({}))
        if s.rid != rid and s.open(t):
            return _quiet(jsonify({"busy": True, "wait": 5}))
        new = s.rid != rid
        if new:
            s.touched = t
        s.rid, s.seen = rid, t
        s.said = data.get("s") if data.get("s") in ("playing", "loading", "blocked") else ""
        with _Change(s) as change:
            n = _int(data.get("n"), 0, 2**31)
            if n == p.run and p.track is not None:
                at = _num(data.get("p"), 0, 86400 * 2)
                if at is not None and _int(data.get("j"), 0, 2**31) == p.jumped:
                    _hear(s, at, t, s.said == "playing")
                    p.anchor(at, t, s.said == "playing")
                    p.duration = _num(data.get("d"), 0, 86400 * 2, 0.0) or p.duration
                    if at > 5:
                        s.fails = 0
                if data.get("key") == "toggle":
                    p.command("toggle", {}, t)
                if data.get("e") == "end":
                    p.ended(t)
                elif data.get("e") == "fail":
                    _failed(s, t)
        if new or change.run != p.run or t - s.saved > SAVE_EVERY and p.playing:
            _save(s, t)
        if s.driven(t):
            s.wait = DRIVEN_EVERY
        elif p.playing or t - s.touched < IDLE_AFTER:
            s.wait = PLAYING_EVERY
        else:
            s.wait = IDLE_EVERY
        track = p.track
        out = {
            "n": p.run,
            "j": p.jumped,
            "p": round(p.position(t), 3),
            "playing": p.playing,
            "vol": 0 if p.muted else p.volume,
            "view": s.view,
            "q": s.quality,
            "wait": s.wait,
            "title": _describe(s, track, n != p.run, owner) if track else None,
            "next": [_describe(s, x) for x in p.upcoming(SHOWN_NEXT)] if s.view == "next" else [],
        }
        then = None
        if track and p.playing and p.length() - p.position(t) < PRELOAD:
            then = next(iter([track] if p.repeat == "one" else p.upcoming(1)), None)
            out["then"] = _m(s.id, then) if then else None
            if s.fetched == p.run:
                then = None
            s.fetched = p.run
        stamp = t - s.stamped > 60
        if stamp:
            s.stamped = t
    _write_listen(owner, change.listen)
    if then:
        local = _row_of(then, owner)
        if not _on_disk(local):
            _fetch(_source(then, owner), soon=True)
    if stamp:
        CastLink.update(last_used=now()).where(CastLink.id == row.id).execute()
    return _quiet(jsonify(out))


def _failed(s, t):
    """Under _lock. The title would not play there in any format."""
    p = s.player
    s.fails += 1
    s.fault_n += 1
    s.fault = {"n": s.fault_n, "text": f"« {p.track.get('title') or 'Ce titre'} » est illisible sur cet écran"}
    if s.fails >= MAX_FAILS or not p.advance(t):
        p.command("pause", {}, t)


def _asked(token, m):
    """``(row, owner, track)`` of a media this link reaches, or the refusal."""
    hit = live(token)
    if hit is None:
        return None, _gone()
    row, owner = hit
    refused = _over(_media_limiter, f"{row.id}:{request.remote_addr or ''}")
    if refused:
        return None, refused
    with _lock:
        track = _reach(_screen(row), time.monotonic()).get(m) if _M_RE.match(m) else None
    if track is None:
        return None, (_quiet(jsonify({"error": "not found"})), 404)
    request.webuser = owner  # what the owner may play is what is played
    return (row, owner, track), None


@webapi.route("/cast/<token>/cover/<m>")
def cast_cover(token, m):
    from . import cover_response
    from .trackshare import OG_COVER_WIDTH, _cover_path

    hit, err = _asked(token, m)
    if err:
        return err
    _, owner, track = hit
    row = _row_of(track, owner)
    path = _cover_path(row, OG_COVER_WIDTH) if row is not None else None
    if path:
        return _quiet(send_file(path, mimetype="image/jpeg", conditional=True))
    resp = current_app.make_response(cover_response(str(track["deezer_id"])))
    if resp.status_code in (301, 302):
        # The provider's address holds its id of the album: not for this page.
        return _quiet(jsonify({"error": "no cover"})), 404
    return _quiet(resp)


@webapi.route("/cast/<token>/audio/<m>")
def cast_audio(token, m):
    """The title, in the format the page measured it can play. ``ready=1``
    prepares an AAC or MP3 file and says when it is there."""
    from . import formats, stream
    from .cutoff import guarded

    hit, err = _asked(token, m)
    if err:
        return err

    def open_still():
        return live(token) is not None

    row, owner, track = hit
    raw = (request.args.get("q") or "").upper()
    want = formats.wanted(raw)
    local = _row_of(track, owner)
    pair = None if _on_disk(local) else _source(track, owner)
    if pair and not _streams(pair):
        return _on_its_way(_fetch(pair))
    if want is None and request.args.get("ready") == "1":
        # Why an element refused: the format, or the title?
        ok = _on_disk(local) or pair
        return _quiet(jsonify({"ready": "ready" if ok else "failed"}))
    if want is None:
        # Never above what the driver chose, whatever the page asks for.
        q = _capped(raw, row.quality)
        if q != "FLAC" and _on_disk(local):
            # Opus for certain: the app's own route sends a small import as it
            # is, whatever it is made of.
            from . import _start_offset
            from .trackshare import opus_answer

            start, refused = _start_offset()
            if refused is not None:
                return refused
            return _quiet(guarded(opus_answer(local, _rank(q), start), open_still))
        args = {"q": q}
        if request.args.get("start"):
            args["start"] = request.args["start"]
        # The app's own stream route, as its owner: the same archive, cache,
        # first play while it downloads, and rights.
        request.args = ImmutableMultiDict(args)
        return _quiet(guarded(stream.__wrapped__(track["deezer_id"]), open_still))
    if not _on_disk(local):
        return _on_its_way(_fetch(pair))
    if request.args.get("ready") == "1":
        with _lock:
            now_playing = _screen(row).player.track
        behind = now_playing is None or _m(row.id, now_playing) != m
        return _quiet(jsonify({"ready": formats.prepare(local, *want, behind=behind)}))
    return _quiet(guarded(formats.answer(local, *want), open_still))


def _rank(q):
    return 1000 if q == "FLAC" else int(q.split("_")[1])


def _capped(q, chosen):
    if q not in QUALITIES:
        q = "OPUS_128"
    if q == "FLAC" and chosen != "FLAC":
        return chosen
    return q if _rank(q) <= _rank(chosen) else chosen


def _on_disk(track):
    return bool(track is not None and track.path and os.path.isfile(track.path)
                and (track.last_modification or 0) > 0)


def _source(track, owner):
    """``(provider id, ref)`` of who can bring this title for its owner now, or
    None. The rows, the rights and the switches are « Télécharger »'s own."""
    from .. import sources
    from . import _download_pairs, _source_refusal

    request.webuser = owner
    pair = next(iter(_download_pairs([track["deezer_id"]])), None)
    if pair is None or _source_refusal(pair[0]) is not None:
        return None
    local = _row_of(track, owner)
    gone = local is not None and any(
        s["provider"] == pair[0] and s["unavailable"] for s in sources.for_track(local)
    )
    return None if gone else pair


def _streams(pair):
    """Whether the app's stream route plays this title while it arrives: it does
    for the two sources that have a column of their own."""
    from .. import sources

    return pair[0] in sources.LEGACY_COLUMNS


def _fetch(pair, soon=False):
    """Puts a title that is not on the disk on its way: ``soon``, the one that
    follows (what an automatic pass may ask, no more); else somebody waits for
    it (an AAC or MP3 needs the whole file)."""
    from .. import archiver
    from ..deezer.workload import Priority
    from ..providers.errors import ProviderError

    app = current_app._get_current_object()
    if pair is None or (soon and not archiver.automatic(app, pair[0])):
        return "failed"
    try:
        archiver.queue_refs(app, [pair], Priority.PREFETCH if soon else Priority.USER)
    except ProviderError as exc:
        logger.info("cast: %s cannot be asked: %s", pair[0], exc)
        return "failed"
    return "wait"


def _on_its_way(said):
    if said == "failed":
        return _quiet(jsonify({"ready": said, "error": "unavailable"})), 404
    resp = _quiet(jsonify({"ready": "wait"}))
    resp.status_code = 200 if request.args.get("ready") == "1" else 503
    return resp


def _reset_for_tests():
    with _lock:
        _screens.clear()
        _codes.clear()
    for limiter in (
        _sync_limiter, _media_limiter, _pair_limiter, _poll_limiter, _code_limiter, _create_limiter,
    ):
        limiter.clear()
