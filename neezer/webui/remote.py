# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Remote control: a link that lets whoever holds it drive one of your players.

The owner makes a link on the device that plays (the phone in the living room,
the PC on the speakers), chooses how much it grants, and hands it over — as a
URL or a QR code. Whoever opens it gets THE SAME web app, logged in as the
owner, whose player is that device: pause, skip, the queue, a search, the
animations, depending on the level. There is no second interface; the app in
the holder's hands simply drives another player (webapp/src/lib/remote/).

Four levels, each a strict superset of the one before:

- ``queue`` — the transport (play, pause, previous, next, seek, volume) and
  the queue: see it, jump anywhere in it. Nothing else.
- ``read``  — the whole app, read-only: browse and search the owner's library,
  add to the queue, choose the animations. No edit to anything that is kept —
  playlists, favourites, settings.
- ``full``  — everything the owner can do, except administration; genre
  tagging included.
- ``admin`` — the owner's full access, administration included.

What no level grants, because it would take the owner's hand off their own
player: making or cutting links, posing as the controlled player, hosting a
listen party, reporting plays. The owner can cut any link at any moment, and
the sessions it opened end on their very next request.

**The token is the capability, and the database cannot hand one out.** A link
is ``<id>.<mac>``, the mac an HMAC of the id under the app's secret key: the
row names the grant, only this process can mint or check its token, and a copy
of the table opens nothing.

**Enforcement is one table, closed by default** (``POLICY``). Every /api
endpoint is listed with the lowest level that may call it; an endpoint missing
from it is refused to every remote session, and a test fails the day a route is
added without being classified. The owner's identity is otherwise left alone —
what the holder SEES is what the owner sees (the admin's Deezer mixes, their
favourites); only what they may DO is narrowed.

**Polling, never a held connection** — the rule the listen party lives by, for
the same reason (one worker, a handful of threads). The controlled device
publishes its state when it changes and asks for commands about every 0.7 s
while somebody is driving it (every few seconds otherwise, and not at all
without a live link); the controller reads the state about once a second and
extrapolates the position in between. The live part (the state, the queue, the
commands) is in memory and rebuilt by the player after a restart; the links
are rows, so a shared link outlives one.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import re
import secrets
import threading
import time
import zlib
from collections import deque
from datetime import timedelta

from flask import current_app, jsonify, request, session

from .. import jsonbody, sessions
from ..db import RemoteLink, User, now
from ..ratelimit import RateLimiter
from ..numparse import read_float
from . import _json_object, login_required, webapi
from .party import server_ms

LEVELS = ("queue", "read", "full", "admin")
_RANK = {name: i for i, name in enumerate(LEVELS)}
NEVER = "never"

# -- lifecycle ------------------------------------------------------------------

MAX_LINKS = 24  # live links per owner
TTL_MIN = 5 * 60
TTL_MAX = 90 * 24 * 3600
CMD_TTL = 8.0  # s: a command the player picks up later than this is dropped
WAKE_TTL = 20.0  # s: at least this, for a device of the account still being woken
MAX_CMDS = 64
HOST_ONLINE = 10.0  # s since the player's last poll before it reads as offline
CONTROLLER_TTL = 20.0  # s since a controller's last read before it is gone
CHANNEL_TTL = 3600.0
MAX_CHANNELS = 256
LINK_CACHE_TTL = 2.0
TOUCH_EVERY = 60.0  # s between last_used writes for one link
MAX_BODY = 8 * 1024 * 1024  # a decompressed publish (a 5000-track queue is ~1.5 MB)
MAX_QUEUE = 5000

_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{16,24}\Z")
_TOKEN_RE = re.compile(r"\A([A-Za-z0-9_-]{16,24})\.([A-Za-z0-9_-]{24})\Z")
_DEVICE_RE = re.compile(r"\A[A-Za-z0-9_-]{8,40}\Z")
# What may stand in a URL path segment. Every id the web app puts into a
# request path comes through here, so an id is never a way to steer the
# player's own requests somewhere else ("../../api/…").
_ENTITY_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{1,64}\Z")
# Half an emoji too (a lone surrogate): no database can store it.
_CTRL_RE = re.compile(r"[\x00-\x1f\x7f\ud800-\udfff]")

_claim_limiter = RateLimiter(max_attempts=20, window=300)

# -- the policy -----------------------------------------------------------------
#
# The lowest level that may call each endpoint (by view function), or NEVER.
# A dict splits one endpoint by method. HEAD reads as GET.
POLICY = {
    # who is here; leaving; logging in as yourself
    "login": "queue",
    "logout": "queue",
    "me": "queue",
    "app_version": "queue",
    "deezer_status": "queue",
    # who may use which provider (plan multi-provider §15)
    "access_overview": "full",
    "access_set_grants": "admin",
    "group_create": "admin",
    "group_update": "admin",
    "group_delete": "admin",
    "admin_users_list": "admin",
    "admin_user_get": "admin",
    "admin_user_patch": "admin",
    "admin_user_delete": "admin",
    # the controller's own channel
    "remote_claim": "queue",
    "remote_leave": "queue",
    "remote_state": "queue",
    "remote_queue": "queue",
    "remote_cmd": "queue",
    # the queue shows art
    "cover": "queue",
    "local_cover": "queue",
    # the owner's own hand: never lent
    # their other devices: a lent session drives the ONE player of its link
    "remote_here": NEVER,
    "remote_devices": NEVER,
    "remote_device_rename": NEVER,
    # « Diffuser »: the account's own hand; the screen's routes hold a token of
    # their own, whatever session opens them.
    "cast_links": NEVER,
    "cast_link_create": NEVER,
    "cast_link_update": NEVER,
    "cast_link_revoke": NEVER,
    "cast_pair": "queue",
    "cast_pair_poll": "queue",
    "cast_sync": "queue",
    "cast_cover": "queue",
    "cast_audio": "queue",
    "shared_probe": "queue",
    "remote_links": NEVER,
    # the device's own app update: a controller's own login updates its own
    "android_apk": NEVER,
    "android_native_apk": NEVER,
    "remote_link_create": NEVER,
    "remote_link_revoke": NEVER,
    "remote_links_revoke": NEVER,
    "remote_host_poll": NEVER,
    "remote_host_publish": NEVER,
    "party_create": NEVER,
    "party_mine": NEVER,
    "party_end": NEVER,
    "party_publish": NEVER,
    # the owner's accounts on other services: linking one, or writing into it
    "services_status": NEVER,
    "services_spotify_app": NEVER,
    "services_spotify_authorize": NEVER,
    "services_spotify_callback": NEVER,
    "services_youtube_connect": NEVER,
    "services_disconnect": NEVER,
    # Each person's own accounts: never lent (a credential, and what it imports).
    "my_accounts": NEVER,
    "my_accounts_link_deezer": NEVER,
    "my_accounts_link_source": NEVER,
    "my_accounts_unlink": NEVER,
    "my_accounts_options": NEVER,
    "my_accounts_default": NEVER,
    "my_accounts_import": NEVER,
    "my_accounts_library": NEVER,
    "my_accounts_library_set": NEVER,
    "services_export": NEVER,
    "services_export_status": NEVER,
    # The account's equalizer presets: the player's own device reads and writes
    # them; a controller sees the player's list (`fx.presets`).
    "sound_presets": NEVER,
    "sound_presets_put": NEVER,
    # the player's own reports: the controller plays nothing
    "report_listen": NEVER,
    "set_playlist_mark": NEVER,  # the driven player writes its own
    "track_construction": NEVER,
    # a party's public pages carry their own capability and ignore the session
    "party_state": "queue",
    "party_clock": "queue",
    "party_join": "queue",
    "party_leave": "queue",
    "party_cover": "queue",
    "party_chunk": "queue",
    # a public playlist link: the same — its own capability, no session. Making
    # and cutting links stays the owner's own hand, like the remote's.
    "playlist_share": NEVER,
    "playlist_share_create": NEVER,
    "playlist_share_revoke": NEVER,
    "shared_playlist": "queue",
    "shared_playlist_cover": "queue",
    "shared_playlist_stream": "queue",
    "shared_playlist_download": "queue",
    # a public TRACK link: making and cutting it is the owner's own hand; the
    # public page/stream/cover/oEmbed carry their own capability and no session.
    "track_share": NEVER,
    "track_share_create": NEVER,
    "track_share_revoke": NEVER,
    "track_shares_list": NEVER,
    "track_share_delete": NEVER,
    "shared_track_cover": "queue",
    "shared_track_stream": "queue",
    "shared_track_download": "queue",
    "oembed": "read",
    # reading the library
    "search": "read",
    "search_podcasts": "read",
    "youtube_search": "read",
    "search_one_source": "read",
    "youtube_video": "read",  # a pasted/shared link: the same cost as a search
    "import_playlist_start": "read",
    "import_playlist_status": "read",
    "youtube_status": "read",
    # which sources there are and in what order: every screen names them
    "sources_get": "read",
    "artist": "read",
    "artist_tracks": "read",
    "artist_on_deezer": "read",
    "album_on_deezer": "read",
    "album": "read",
    "playlist": "read",
    "playlist_version": "read",
    "playlist_members": "read",
    "playlists_holding": "read",  # the picker marks the lists that hold a title
    # Membership is access: a lent session may SEE who is on a playlist (the
    # collaborators sheet), but never changes who can reach it — the same
    # reasoning as remote links and public share links. Admin override included:
    # NEVER refuses even an admin controller.
    "playlist_invite": NEVER,
    "playlist_member_role": NEVER,
    "playlist_member_remove": NEVER,
    "playlist_leave": NEVER,
    "discography": "read",
    "lyrics": "read",
    "track_gain": "read",
    "track_gains": "read",  # a POST, and a read
    "flow": "read",
    "flow_next": "read",
    "explorer_settings": "admin",
    "flow_styles": "read",
    # The Explorer's own blueprint: reading the parent styles is navigation for
    # a controller; STARTING a Deezer discovery is work on the owner's server
    # (Deezer calls, previews, ffmpeg) and is never lent.
    "explorer_styles": "read",
    "explorer_discover": NEVER,
    "recommend": "read",
    "mood_mixes": "read",
    "mood_mix": "read",
    "playlist_recommendations": "read",
    "listening_history": "read",
    "recap_years": "read",
    "recap_year": "read",
    "discover_prefs": "read",
    "discover_prefs_set": "full",
    "discover_mute": "full",
    "dislike": "full",
    "my_dislikes": "read",
    "my_releases": "read",
    "releases_seen": "full",
    "releases_settings": "admin",
    "releases_settings_set": "admin",
    "releases_check": "admin",
    "track_radio": "read",
    "artist_radio": "read",
    "radio_next": "read",
    "genre_radio": "read",
    "genre_radio_next": "read",
    "my_playlists": "read",
    "my_favorite_ids": "read",
    "my_local": "read",
    "my_favorites": "read",
    "favorites_pending": "read",
    "my_artists": "read",
    "my_albums": "read",
    "podcasts": "read",
    "podcast": "read",
    "podcast_progress": "read",
    "channel_markers": "read",
    "episode_markers": "read",
    "episode_chapters": "read",
    "download_status": "read",
    "upload_usage": "read",
    "track_analysis": "read",
    "track_analyses": "read",  # a POST, and a read
    "probe_track": "read",
    "track_credits": "read",
    "person_credits": "read",
    "unavailable_tracks": "read",
    "replacement_candidates": "read",
    "replace_status": "read",
    "audio_edges": "read",
    "export_formats": "read",
    "genre_status": "read",
    "share_waveform": "read",
    # changing what is kept: the owner's own actions
    "subscribe_podcast": "full",
    "unsubscribe_podcast": "full",
    "podcast_auto_archive": "full",
    "save_podcast_progress": "full",
    "add_episode_marker": "full",
    "delete_episode_marker": "full",
    "favorite": "full",
    "favorite_entity": "full",
    "create_playlist": "full",
    # Playlist folders are the person's own organisation of their playlists:
    # the same weight as any playlist edit (a controller with `read` or `queue`
    # gets 403, like every other mutation). Folder visibility is never widened
    # by a link: the rows are the owner's own.
    "create_playlist_folder": "full",
    "edit_playlist_folder": "full",
    "delete_playlist_folder": "full",
    "reorder_playlist_folders": "full",
    "reorder_container": "full",  # serves <folder_id>/order and root/order
    "import_playlist_save": "full",
    "edit_playlist": "full",
    "delete_playlist": "full",
    "add_playlist_tracks": "full",
    "remove_playlist_tracks": "full",
    "reorder_playlist": "full",
    "shuffle_playlist": "full",
    "download": "full",
    "upload": "full",
    "delete_local": "full",
    "replace_track": "full",
    "delete_track": "full",
    "delete_tracks": "full",
    "automatch_status": "admin",
    "automatch_settings": "admin",
    "automatch_run": "admin",
    "automatch_cancel": "admin",
    "export_zip": "full",
    # the list of a playlist as a file: the same data the playlist page reads
    "services_list_file": "read",
    "share_file": "full",
    "share_clip": "full",
    "stream": "full",
    "stream_ready": "full",
    # the preload's head: the same audio the stream carries, first seconds
    "stream_head": "full",
    # tagging is the one piece of the genre studio `full` carries
    "genre_label": "full",
    "genre_bulk_preview": "full",
    "genre_bulk": "full",
    "genre_tag_create": "full",
    "genre_candidates": "full",
    "genre_labelled": "full",
    "genre_track": "full",
    "genre_references": "full",
    "genre_reference_import": "full",
    "genre_model": {"GET": "read", "PUT": "admin", "DELETE": "admin"},
    # administration
    "trigger_sync": "admin",
    "sync_status": "admin",
    "get_settings": "admin",
    "youtube_settings": "admin",
    "sources_put": "admin",
    "set_settings": "admin",
    "analysis_backfill_start": "admin",
    "analysis_backfill_status": "admin",
    "analysis_backfill_stop": "admin",
    "analysis_plan": "admin",
    "analysis_where_set": "admin",
    "analysis_todo": "admin",
    "analysis_measures": "admin",
    "analysis_embedding": "admin",
    "analysis_extractor_model": "admin",
    "analysis_schedule_set": "admin",
    "archive_migrate_start": "admin",
    "archive_migrate_status": "admin",
    "archive_covers_start": "admin",
    "archive_covers_status": "admin",
    "genre_relabel": "admin",
    "genre_sounds": "admin",
    "genre_share_export": "admin",
    "genre_share_preview": "admin",
    "genre_share_import": "admin",
    "genre_pool": "admin",
    "genre_extractor_upload": "admin",
    "genre_extractor_delete": "admin",
    "genre_extractor_test": "admin",
    "genre_extractor_test_status": "admin",
    "genre_embed_start": "admin",
    "genre_embed_status": "admin",
    "similar_rebuild_start": "admin",
    "similar_rebuild_status": "admin",
    "enrich_backfill_start": "admin",
    "enrich_backfill_status": "admin",
    "credits_backfill": "admin",
    "genre_tree": "read",
    "genre_tree_edge": "admin",
    "genre_tree_move": "admin",
    "genre_tree_undo": "admin",
    "genre_tree_reset": "admin",
    "genre_tags_defaults": "admin",
    "genre_tag_edit": "admin",
    "genre_construction": "admin",
    "genre_embeddings": "admin",
    "archive_status": "admin",
    "archive_backfill": "admin",
    "storage": "admin",
    "archive_rules": "admin",
    "set_archive_rules": "admin",
    "cleanup_preview": "admin",
    "cleanup_run": "admin",
    "flush_cache": "admin",
}

INVITE_POLICY = {
    "admin_invites_list": "admin",
    "admin_invite_create": "admin",
    "admin_invite_revoke": "admin",
    "admin_invite_renew": "admin",
    "invite_inspect": NEVER,
    "invite_redeem": NEVER,
}


def required_level(endpoint, method):
    """The lowest level that may call ``endpoint`` with ``method``, or None.

    Policy is keyed by the VIEW FUNCTION name, whatever blueprint serves it:
    an endpoint added outside ``webapi`` (the Explorer's own blueprint) must be
    narrowed like the rest. The prefix is therefore dropped, not required.
    """
    if not endpoint:
        return None
    key = endpoint.rsplit(".", 1)[-1]
    rule = POLICY.get(key)
    if isinstance(rule, dict):
        rule = rule.get("GET" if method == "HEAD" else method)
    if rule is None or rule == NEVER:
        return None
    return rule


def allows(level, need):
    return need is not None and level in _RANK and _RANK[level] >= _RANK[need]


# -- tokens ----------------------------------------------------------------------


def _mac(link_id: str) -> str:
    key = current_app.secret_key
    if isinstance(key, str):
        key = key.encode()
    digest = hmac.new(key, b"ns-remote-link:" + link_id.encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode()[:24]


def token_for(link_id: str) -> str:
    return f"{link_id}.{_mac(link_id)}"


def _parse_token(token):
    if not isinstance(token, str):
        return None
    m = _TOKEN_RE.match(token.strip())
    if not m:
        return None
    link_id, mac = m.groups()
    return link_id if hmac.compare_digest(mac, _mac(link_id)) else None


# -- live links -------------------------------------------------------------------

_cache_lock = threading.Lock()
_link_cache: dict = {}  # id -> (fetched at, row or None)
_device_cache: dict = {}  # (uid, device) -> (fetched at, [rows])
_touched: dict = {}  # id -> monotonic of the last last_used write


def _alive(row) -> bool:
    if row is None or row.revoked is not None:
        return False
    return row.expires is None or row.expires > now()


def live_link(link_id):
    """The link row if it still grants anything, else None. Cached briefly:
    every request of a remote session asks, and a cut drops the cache."""
    t = time.monotonic()
    with _cache_lock:
        hit = _link_cache.get(link_id)
    if hit is not None and t - hit[0] < LINK_CACHE_TTL:
        row = hit[1]
    else:
        row = RemoteLink.get_or_none(RemoteLink.id == link_id)
        with _cache_lock:
            if len(_link_cache) > 4096:
                _link_cache.clear()
            _link_cache[link_id] = (t, row)
    if not _alive(row):
        return None
    from ..db import User

    if User.select(User.disabled).where(User.id == row.user_id).scalar():
        return None
    return row


def _device_links(uid: str, device: str):
    """The owner's live links onto one device (cached like live_link)."""
    t = time.monotonic()
    key = (uid, device)
    with _cache_lock:
        hit = _device_cache.get(key)
    if hit is not None and t - hit[0] < LINK_CACHE_TTL:
        rows = hit[1]
    else:
        rows = list(
            RemoteLink.select().where(
                (RemoteLink.user == uid)
                & (RemoteLink.device == device)
                & RemoteLink.revoked.is_null(True)
            )
        )
        with _cache_lock:
            if len(_device_cache) > 1024:
                _device_cache.clear()
            _device_cache[key] = (t, rows)
    return [r for r in rows if _alive(r)]


def _forget(link_ids=(), device_key=None):
    with _cache_lock:
        for lid in link_ids:
            _link_cache.pop(lid, None)
        if device_key is not None:
            _device_cache.pop(device_key, None)


def _touch(row):
    t = time.monotonic()
    with _cache_lock:
        if t - _touched.get(row.id, -1e9) < TOUCH_EVERY:
            return
        _touched[row.id] = t
    try:
        RemoteLink.update(last_used=now()).where(RemoteLink.id == row.id).execute()
    except Exception:  # pragma: no cover  # nosec B110 - a timestamp is never worth a failure
        pass


# -- the session ------------------------------------------------------------------


def _end_remote_session():
    """Drop the remote grant from this session, and give back the account the
    browser was logged into before it claimed one. Returns that account's
    public identity, or None."""
    prev = session.get("rc_prev")
    replayed = sessions.ended(sessions.sid_of(session))
    sessions.end(session)
    session.clear()
    if replayed or not isinstance(prev, dict) or not prev.get("uid"):
        return None
    if sessions.ended(prev.get("sid")):
        return None
    user = User.get_or_none(User.id == prev["uid"])
    if user is None or prev.get("epoch", 0) != (user.session_epoch or 0):
        return None
    session["uid"] = str(user.id)
    session["epoch"] = user.session_epoch or 0
    if prev.get("sid"):
        session["sid"] = prev["sid"]
    session.permanent = True
    return {"name": user.name, "admin": user.admin}


def enforce_remote_scope():
    """Narrow every ``/api/*`` request made with a lent session.

    Installed ONCE on the application (``neezer/web.py``), not on the ``webapi``
    blueprint: the Explorer serves /api from another blueprint and used to slip
    past this guard entirely (a queue controller read the owner's styles and
    started Deezer work; a revoked link kept answering). The policy key is the
    view function name without its blueprint prefix.
    """
    if not request.path.startswith("/api/"):
        return None
    link_id = session.get("rc")
    if not link_id:
        return None
    endpoint = (request.endpoint or "").rsplit(".", 1)[-1]
    # Claiming another link or logging in replaces this session; neither may be
    # held hostage by the one it replaces.
    if endpoint in ("remote_claim", "login"):
        return None
    link = live_link(link_id)
    if link is None or str(link.user_id) != str(session.get("uid")):
        restored = _end_remote_session()
        return jsonify({"error": "remote ended", "restored": restored}), 401
    request.rc = link
    need = required_level(request.endpoint, request.method)
    if not allows(link.level, need):
        return jsonify({"error": "not allowed", "level": link.level}), 403
    _touch(link)
    return None


def describe(link) -> dict:
    """What a controller is told about its grant (also on /api/me)."""
    owner = User.get_or_none(User.id == link.user_id)
    return {
        "level": link.level,
        "owner": owner.name if owner else "",
        "device": link.device_name or "",
        "label": link.label or "",
        "expires": link.expires.isoformat() if link.expires else None,
    }


# -- sanitising what crosses ------------------------------------------------------


def _text(v, n=300):
    if not isinstance(v, str):
        return None
    return _CTRL_RE.sub("", v)[:n]


def _num(v, lo, hi, default=None):
    try:
        return read_float(v, lo, hi)
    except ValueError:
        return default


def _int(v, lo, hi, default=None):
    f = _num(v, lo, hi)
    return default if f is None else int(f)


def _clean(v, depth=0):
    """Bounded, inert JSON: short strings, finite numbers, small containers.

    Every key named like an id must be something a URL path can carry
    (``_ENTITY_ID_RE``) or it is dropped, since the web app builds request
    paths from them.
    """
    if v is None or isinstance(v, bool):
        return v
    if isinstance(v, (int, float)):
        return v if v == v and abs(v) < 1e15 else None
    if isinstance(v, str):
        return _CTRL_RE.sub("", v)[:600]
    if depth >= 4:
        return None
    if isinstance(v, list):
        return [_clean(x, depth + 1) for x in v[:40]]
    if isinstance(v, dict):
        out = {}
        for k, x in list(v.items())[:48]:
            if not isinstance(k, str) or len(k) > 40:
                continue
            if k in ("id", "deezer_id") or k.endswith("_id"):
                if x is not None and not (isinstance(x, str) and _ENTITY_ID_RE.match(x)):
                    if isinstance(x, int) and not isinstance(x, bool) and x >= 0:
                        x = str(x)
                    else:
                        continue
            out[k] = _clean(x, depth + 1)
        return out
    return None


def clean_track(t):
    """A track as the queue carries it, or None when it cannot be played."""
    if not isinstance(t, dict):
        return None
    tid = t.get("deezer_id") or t.get("id")
    if isinstance(tid, int) and not isinstance(tid, bool):
        tid = str(tid)
    if not isinstance(tid, str) or not _ENTITY_ID_RE.match(tid):
        return None
    out = _clean(t)
    out["deezer_id"] = tid
    if not isinstance(out.get("duration", 0), (int, float)):
        out["duration"] = 0  # a screen's player computes with it
    return out


def clean_tracks(ts, cap):
    if not isinstance(ts, list):
        return []
    out = []
    for t in ts[:cap]:
        c = clean_track(t)
        if c is not None:
            out.append(c)
    return out


def _clean_context(c):
    if not isinstance(c, dict):
        return None
    out = _clean({k: c.get(k) for k in ("kind", "id", "title") if k in c})
    return out or None


def _clean_state(s):
    s = s if isinstance(s, dict) else {}
    repeat = s.get("repeat")
    return {
        "index": _int(s.get("index"), -1, MAX_QUEUE * 4, -1),
        "playing": bool(s.get("playing")),
        "p": _num(s.get("p"), 0, 86400 * 2, 0.0),
        "duration": _num(s.get("duration"), 0, 86400 * 2, 0.0),
        "volume": _num(s.get("volume"), 0, 1, 1.0),
        "muted": bool(s.get("muted")),
        "shuffle": bool(s.get("shuffle")),
        "repeat": repeat if repeat in ("off", "all", "one") else "off",
        "status": _text(s.get("status"), 40) or "",
        "track": clean_track(s.get("track")),
        "context": _clean_context(s.get("context")),
        "fault": _clean_fault(s.get("fault")),
    }


def _clean_fault(f):
    """The title the player last gave up on, and the sentence it said: a
    controller has no toast of its own for it (``host.js#recentFault``)."""
    if not isinstance(f, dict):
        return None
    n = _int(f.get("n"), 0, 2**31, 0)
    text = _text(f.get("text"), 200)
    return {"n": n, "text": text} if n and text else None


# -- the live channel ------------------------------------------------------------


class _Channel:
    """One controlled player: what it last published and what it is asked."""

    def __init__(self, uid, device):
        self.uid = uid
        self.device = device
        # Changes whenever the channel is rebuilt (a restart, an eviction), so
        # the player can tell its published state is gone and send it again.
        self.boot = secrets.token_urlsafe(6)
        self.state = None
        self.queue = []
        self.qv = ""
        self.settings = {}
        self.sv = ""
        self.cmds = deque(maxlen=MAX_CMDS)
        self.seq = 0
        self.ack = 0
        self.host_seen = 0.0
        # `state` was written from what the device said of itself (devices.py),
        # before its player published anything here.
        self.seeded = False
        self.controllers = {}  # cid -> {"link", "seen", "own"}
        self.released = set()  # the account's own drivers the player let go
        self.touched = time.monotonic()

    def online(self, t):
        return self.host_seen > 0 and t - self.host_seen < HOST_ONLINE

    def live_controllers(self, t):
        for cid, c in list(self.controllers.items()):
            if t - c["seen"] > CONTROLLER_TTL:
                del self.controllers[cid]
        return self.controllers


_lock = threading.Lock()
_channels: dict = {}  # (uid, device) -> _Channel


def _drop_expired(ch, t):
    """Under _lock. Forget the commands the player can no longer receive.

    A command older than ``CMD_TTL`` is never delivered, yet the deque only
    dropped by count: 64 dead commands stayed for the life of the channel, each
    possibly a whole queue (5.2 MB measured for 4 000 tracks)."""
    while ch.cmds and t - ch.cmds[0]["at"] >= ch.cmds[0]["ttl"]:
        ch.cmds.popleft()


def _channel(uid, device, create=True):
    """Under _lock."""
    t = time.monotonic()
    key = (uid, device)
    ch = _channels.get(key)
    if ch is None:
        if not create:
            return None
        for k, c in list(_channels.items()):
            if t - c.touched > CHANNEL_TTL:
                del _channels[k]
        if len(_channels) >= MAX_CHANNELS:
            oldest = min(_channels, key=lambda k: _channels[k].touched)
            del _channels[oldest]
        ch = _channels[key] = _Channel(uid, device)
    ch.touched = t
    return ch


def _read_json_body():
    """The request's JSON, gzip-compressed or not, bounded after inflation."""
    data = request.get_data(cache=False)
    if (request.headers.get("Content-Encoding") or "").lower() == "gzip":
        d = zlib.decompressobj(16 + zlib.MAX_WBITS)
        try:
            data = d.decompress(data, MAX_BODY)
        except zlib.error:
            return None
        if d.unconsumed_tail:
            return None
    if len(data) > MAX_BODY:
        return None
    try:
        return jsonbody.loads(data or b"null")
    except (ValueError, UnicodeDecodeError):
        return None


def _controller_view(ch, t, links):
    by_id = {r.id: r for r in links}
    out = []
    for cid, c in ch.live_controllers(t).items():
        if c.get("own"):
            out.append({"link": cid, "level": "admin", "label": c["own"], "own": True})
            continue
        r = by_id.get(c["link"])
        if r is None:
            continue
        out.append({"link": r.id, "level": r.level, "label": r.label or ""})
    return out


# -- the account's own devices ------------------------------------------------------


class _Own:
    """The grant one of the account's own devices drives another with: nothing
    was lent, so nothing is narrowed. Shaped like a ``RemoteLink`` row."""

    level = "admin"
    label = ""

    def __init__(self, uid, device, name, me, my_name):
        self.user_id = uid
        self.device = device
        self.device_name = name
        self.id = f"own:{me}"
        self.own = my_name


def _drivers(ch, t):
    """Under _lock. The account's own devices driving this player now."""
    return [c["own"] for c in ch.live_controllers(t).values() if c.get("own")]


def driven(uid, device):
    """Whether one of the account's own devices drives this player."""
    with _lock:
        ch = _channels.get((uid, device))
        return ch is not None and bool(_drivers(ch, time.monotonic()))


def driver_name(uid, device, but=None):
    """Who drives this player (never ``but``, the one that asks), or None."""
    t = time.monotonic()
    with _lock:
        ch = _channels.get((uid, device))
        if ch is None:
            return None
        for cid, c in ch.live_controllers(t).items():
            if cid != f"own:{but}":
                return c.get("own") or "un lien"
    return None


def _seed(ch, h, t):
    """Under _lock. The player is not publishing here (yet): the driver sees
    what the device last said of itself — its title, at the position it has
    now — until the player answers with its whole queue."""
    if h.track is None:
        ch.queue, ch.qv = [], "here"
    else:
        ch.queue = [h.track]
        ch.qv = "here." + str(h.track["deezer_id"])
    ch.state = _clean_state(
        {
            "index": 0 if h.track else -1,
            "playing": h.playing,
            "p": h.position(t),
            "duration": h.duration,
            "track": h.track,
            **h.modes,
        }
    )
    ch.state["qv"] = ch.qv
    ch.state["t"] = server_ms()
    ch.seeded = True


# -- the owner's hand -----------------------------------------------------------


def _link_json(row, t=None):
    t = time.monotonic() if t is None else t
    with _lock:
        ch = _channels.get((str(row.user_id), row.device))
        online = (
            sum(1 for c in ch.live_controllers(t).values() if c["link"] == row.id)
            if ch
            else 0
        )
    return {
        "id": row.id,
        "token": token_for(row.id),
        "level": row.level,
        "label": row.label or "",
        "device": row.device,
        "device_name": row.device_name or "",
        "created": row.created.isoformat() if row.created else None,
        "expires": row.expires.isoformat() if row.expires else None,
        "last_used": row.last_used.isoformat() if row.last_used else None,
        "controllers": online,
    }


@webapi.route("/remote/links")
@login_required
def remote_links():
    device = request.args.get("device")
    q = RemoteLink.select().where(
        (RemoteLink.user == request.webuser) & RemoteLink.revoked.is_null(True)
    )
    if device:
        q = q.where(RemoteLink.device == device)
    t = time.monotonic()
    rows = [r for r in q.order_by(RemoteLink.created.desc()) if _alive(r)]
    return jsonify({"links": [_link_json(r, t) for r in rows], "levels": list(LEVELS)})


@webapi.route("/remote/links", methods=["POST"])
@login_required
def remote_link_create():
    user = request.webuser
    data = _json_object()
    level = data.get("level")
    if level not in LEVELS:
        return jsonify({"error": "unknown level"}), 400
    if level == "admin" and not user.admin:
        return jsonify({"error": "only an administrator can lend administration"}), 403
    device = data.get("device")
    if not isinstance(device, str) or not _DEVICE_RE.match(device):
        return jsonify({"error": "invalid device"}), 400
    ttl = data.get("ttl")
    expires = None
    if ttl is not None:
        seconds = _int(ttl, 0, TTL_MAX)
        if seconds is None or seconds < TTL_MIN:
            return jsonify({"error": "invalid duration"}), 400
        expires = now() + timedelta(seconds=seconds)
    live = [
        r
        for r in RemoteLink.select().where(
            (RemoteLink.user == user) & RemoteLink.revoked.is_null(True)
        )
        if _alive(r)
    ]
    if len(live) >= MAX_LINKS:
        return jsonify({"error": "too many links — cut one first"}), 409
    row = RemoteLink.create(
        id=secrets.token_urlsafe(12),
        user=user,
        level=level,
        device=device,
        device_name=_text(data.get("device_name"), 64) or None,
        label=_text(data.get("label"), 64) or None,
        created=now(),
        expires=expires,
    )
    _forget(device_key=(str(user.id), device))
    return jsonify({"link": _link_json(row)})


def _revoke(rows):
    stamp = now()
    ids = [r.id for r in rows]
    if not ids:
        return 0
    RemoteLink.update(revoked=stamp).where(RemoteLink.id.in_(ids)).execute()
    keys = {(str(r.user_id), r.device) for r in rows}
    for k in keys:
        _forget(ids, device_key=k)
    _forget(ids)
    with _lock:
        for k in keys:
            ch = _channels.get(k)
            if ch is None:
                continue
            for cid, c in list(ch.controllers.items()):
                if c["link"] in ids:
                    del ch.controllers[cid]
            ch.cmds = deque((c for c in ch.cmds if c["link"] not in ids), maxlen=MAX_CMDS)
    return len(ids)


@webapi.route("/remote/links/<link_id>", methods=["DELETE"])
@login_required
def remote_link_revoke(link_id):
    if not _ID_RE.match(link_id or ""):
        return jsonify({"error": "not found"}), 404
    row = RemoteLink.get_or_none(
        (RemoteLink.id == link_id) & (RemoteLink.user == request.webuser)
    )
    if row is None:
        return jsonify({"error": "not found"}), 404
    return jsonify({"revoked": _revoke([row]) if row.revoked is None else 0})


@webapi.route("/remote/links", methods=["DELETE"])
@login_required
def remote_links_revoke():
    """Cut everything — on one device, or everywhere."""
    q = RemoteLink.select().where(
        (RemoteLink.user == request.webuser) & RemoteLink.revoked.is_null(True)
    )
    device = request.args.get("device")
    if device:
        q = q.where(RemoteLink.device == device)
    # `own=1`: only the account's own devices, the links that were lent stay.
    n = 0 if request.args.get("own") == "1" else _revoke(list(q))
    # And the account's own devices: whoever holds this player takes it back.
    uid = str(request.webuser.id)
    with _lock:
        for (u, d), ch in _channels.items():
            if u != uid or (device and d != device):
                continue
            for cid, c in list(ch.controllers.items()):
                if c.get("own"):
                    del ch.controllers[cid]
                    ch.released.add(cid)
                    n += 1
            if ch.released:
                ch.cmds = deque((c for c in ch.cmds if c["link"] not in ch.released), maxlen=MAX_CMDS)
    return jsonify({"revoked": n})


# -- the controlled player ---------------------------------------------------------


@webapi.route("/remote/host/<device>/poll")
@login_required
def remote_host_poll(device):
    if not _DEVICE_RE.match(device or ""):
        return jsonify({"error": "invalid device"}), 400
    uid = str(request.webuser.id)
    links = _device_links(uid, device)
    if not links and not driven(uid, device):
        with _lock:
            ch = _channels.get((uid, device))
            # Kept a moment for a driver the player let go: it has to be told.
            if ch is not None and not ch.released:
                del _channels[(uid, device)]
        return jsonify({"active": False})
    since = _int(request.args.get("since"), 0, 1e12, 0)
    t = time.monotonic()
    with _lock:
        ch = _channel(uid, device)
        ch.host_seen = t
        reset = request.args.get("chan") != ch.boot
        if reset:
            # A player that has not seen this channel yet (it is new, or the
            # server restarted under it) still gets what was asked of it in the
            # last few seconds — that is exactly a command sent while it was
            # reconnecting.
            since = 0
        _drop_expired(ch, t)
        cmds = [
            {k: c[k] for k in ("seq", "op", "args", "link")}
            for c in ch.cmds
            if c["seq"] > since and t - c["at"] < c["ttl"]
        ]
        return jsonify(
            {
                "active": True,
                "chan": ch.boot,
                "reset": reset,
                "seq": ch.seq,
                "cmds": cmds,
                "controllers": _controller_view(ch, t, links),
                "has_state": ch.state is not None and not ch.seeded,
            }
        )


@webapi.route("/remote/host/<device>", methods=["POST"])
@login_required
def remote_host_publish(device):
    if not _DEVICE_RE.match(device or ""):
        return jsonify({"error": "invalid device"}), 400
    uid = str(request.webuser.id)
    if not _device_links(uid, device) and not driven(uid, device):
        return jsonify({"active": False})
    body = _read_json_body()
    if not isinstance(body, dict):
        return jsonify({"error": "invalid body"}), 400
    state = _clean_state(body.get("state"))
    qv = _text(body.get("qv"), 40) or ""
    sv = _text(body.get("sv"), 40) or ""
    queue = body.get("queue")
    settings = body.get("settings")
    # Cleaned before the lock (51 ms for a 4 000-track queue): the lock is the
    # module's, shared by every player and every controller.
    if isinstance(queue, list):
        queue = clean_tracks(queue, MAX_QUEUE)
    if isinstance(settings, dict):
        settings = {
            k: _clean(v)
            for k, v in list(settings.items())[:160]
            if isinstance(k, str) and 0 < len(k) <= 40
        }
    t = time.monotonic()
    with _lock:
        ch = _channel(uid, device)
        ch.host_seen = t
        ch.seeded = False
        if isinstance(queue, list):
            ch.queue = queue
            ch.qv = qv
        if isinstance(settings, dict):
            ch.settings = settings
            ch.sv = sv
        state["qv"] = ch.qv
        state["t"] = server_ms()
        ch.state = state
        ack = _int(body.get("ack"), 0, 1e12, 0)
        ch.ack = max(ch.ack, min(ack, ch.seq))
        return jsonify(
            {
                "active": True,
                "chan": ch.boot,
                # What this channel lacks (after a restart it has neither):
                # the player sends it with its next publish.
                "need_queue": ch.qv != qv,
                "need_settings": ch.sv != sv,
            }
        )


# -- the controller -----------------------------------------------------------------


@webapi.route("/remote/claim", methods=["POST"])
def remote_claim():
    ip = request.remote_addr or "?"
    throttled = not current_app.testing
    if throttled and _claim_limiter.is_blocked(ip):
        return jsonify({"error": "too many attempts, try again later"}), 429
    token = _json_object().get("token")
    link_id = _parse_token(token)
    link = live_link(link_id) if link_id else None
    owner = User.get_or_none(User.id == link.user_id) if link else None
    if link is None or owner is None:
        if throttled:
            _claim_limiter.record_failure(ip)
        return jsonify({"error": "this link is no longer valid"}), 404
    # Keep the account this browser was logged into, to give it back on leave.
    if session.get("rc"):
        prev = session.get("rc_prev")
    elif session.get("uid"):
        prev = {
            "uid": session["uid"],
            "epoch": session.get("epoch", 0),
            "sid": sessions.sid_of(session),
        }
    else:
        prev = None
    session.clear()
    session["uid"] = str(owner.id)
    session["epoch"] = owner.session_epoch or 0
    sessions.start(session)
    session["rc"] = link.id
    session["rc_cid"] = secrets.token_urlsafe(9)
    if prev:
        session["rc_prev"] = prev
    session.permanent = True
    _touch(link)
    return jsonify(
        {
            "remote": describe(link),
            "user": {"name": owner.name, "admin": owner.admin},
        }
    )


@webapi.route("/remote/leave", methods=["POST"])
def remote_leave():
    if session.get("rc"):
        return jsonify({"ok": True, "restored": _end_remote_session()})
    # One of the account's own devices stops driving another.
    uid = session.get("uid")
    data = _json_object()
    if uid and isinstance(data.get("device"), str):
        from . import cast

        cast.leave(str(uid), data["device"], f"own:{data.get('from')}")
        with _lock:
            ch = _channels.get((str(uid), data["device"]))
            if ch is not None:
                ch.controllers.pop(f"own:{data.get('from')}", None)
    return jsonify({"ok": True, "restored": None})


def _grant(args):
    """What this request may drive, or None: the player of the link it was
    lent, whatever else it names; else, with a normal session, the ``device``
    of its own account it names, driven ``from`` another."""
    link = getattr(request, "rc", None)
    if link is not None:
        return link
    device, me = args.get("device"), args.get("from")
    if not all(isinstance(x, str) and _DEVICE_RE.match(x) for x in (device, me)):
        return None
    if device == me:
        return None
    from . import cast, devices

    uid = str(request.webuser.id)
    names = devices.known(uid)
    if device.startswith(cast.PREFIX):
        return cast.grant(device, me, names.get(me) or "un autre appareil")
    if device not in names:
        return None
    return _Own(uid, device, names[device], me, names.get(me) or "un autre appareil")


def _attend(ch, link, t):
    """Under _lock. This controller is there. False when the player let it go."""
    own = getattr(link, "own", None)
    cid = link.id if own else (session.get("rc_cid") or "anon")
    if own and cid in ch.released:
        return False
    ch.controllers[cid] = {"link": link.id, "seen": t, "own": own}
    return True


def _released():
    return jsonify({"error": "released"}), 410


@webapi.route("/remote/state")
@login_required
def remote_state():
    link = _grant(request.args)
    if link is None:
        return jsonify({"error": "not a remote session"}), 404
    from . import cast, devices

    if getattr(link, "screen", False):
        return jsonify(cast.state(link, request.args.get("sv")))
    own = getattr(link, "own", None)
    said = devices.here(link.user_id, link.device) if own else None
    t = time.monotonic()
    with _lock:
        ch = _channel(str(link.user_id), link.device)
        if own and request.args.get("attach") == "1":
            ch.released.discard(link.id)
        if not _attend(ch, link, t):
            return _released()
        if said is not None and not ch.online(t):
            _seed(ch, said, t)
        out = {
            "remote": {
                "level": link.level,
                "label": link.label or "",
                "device": link.device_name or "",
            },
            "online": ch.online(t) or said is not None,
            # The player has not answered itself yet: what is shown is what it
            # last said, and a command waits for it.
            "waking": said is not None and not ch.online(t),
            "state": ch.state,
            "qv": ch.qv,
            "sv": ch.sv,
            "ack": ch.ack,
            "seq": ch.seq,
            "now": server_ms(),
        }
        if request.args.get("sv") != ch.sv:
            out["settings"] = ch.settings
    return jsonify(out)


@webapi.route("/remote/queue")
@login_required
def remote_queue():
    link = _grant(request.args)
    if link is None:
        return jsonify({"error": "not a remote session"}), 404
    if getattr(link, "screen", False):
        from . import cast

        return jsonify(cast.queue(link))
    with _lock:
        ch = _channel(str(link.user_id), link.device)
        return jsonify({"qv": ch.qv, "queue": ch.queue})


# Each command, the level that may send it, and how its arguments are read.
def _a_none(a, ch):
    return {}


def _a_seek(a, ch):
    t = _num(a.get("t"), 0, 86400 * 2)
    return None if t is None else {"t": t}


def _a_index(a, ch):
    i = _int(a.get("i"), 0, MAX_QUEUE * 4)
    tid = a.get("id")
    if i is None or not (isinstance(tid, str) and _ENTITY_ID_RE.match(tid)):
        return None
    return {"i": i, "id": tid}


def _a_move(a, ch):
    args = _a_index(a, ch)
    to = _int(a.get("to"), 0, MAX_QUEUE * 4)
    if args is None or to is None:
        return None
    args["to"] = to
    return args


def _a_volume(a, ch):
    v = _num(a.get("v"), 0, 1)
    return None if v is None else {"v": v}


def _a_tracks(cap):
    def read(a, ch):
        tracks = clean_tracks(a.get("tracks"), cap)
        if not tracks:
            return None
        out = {"tracks": tracks}
        if "start" in a:
            out["start"] = _int(a.get("start"), 0, cap, 0)
        if "context" in a:
            out["context"] = _clean_context(a.get("context"))
        if a.get("at") is not None:  # a playlist gone on with where it was left
            out["at"] = _num(a.get("at"), 0, 86400, 0)
        return out

    return read


def _a_set(a, ch):
    key = a.get("key")
    # Only a setting the player published is one it has: nothing else can be
    # written through here, whatever the key.
    if not isinstance(key, str) or key not in ch.settings:
        return None
    value = _clean(a.get("value"))
    if len(json.dumps(value)) > 4096:
        return None
    return {"key": key, "value": value}


OPS = {
    "play": ("queue", _a_none),
    "pause": ("queue", _a_none),
    "toggle": ("queue", _a_none),
    "next": ("queue", _a_none),
    "prev": ("queue", _a_none),
    "seek": ("queue", _a_seek),
    "jump": ("queue", _a_index),
    "volume": ("queue", _a_volume),
    "mute": ("queue", _a_none),
    "shuffle": ("read", _a_none),
    "repeat": ("read", _a_none),
    "remove": ("read", _a_index),
    "move": ("read", _a_move),
    "clear": ("read", _a_none),
    "add": ("read", _a_tracks(2000)),
    "play_next": ("read", _a_tracks(2000)),
    "play_queue": ("read", _a_tracks(MAX_QUEUE)),
    "shuffle_play": ("read", _a_tracks(MAX_QUEUE)),
    "set": ("read", _a_set),
}

# The device's settings a read-only controller may still change: the pictures.
READ_SETTING_PREFIXES = ("viz.",)


def op_level(op, args=None):
    """The level a command needs (a setting outside the animations needs full)."""
    if op not in OPS:
        return None
    need = OPS[op][0]
    if op == "set":
        key = (args or {}).get("key") or ""
        if not key.startswith(READ_SETTING_PREFIXES):
            need = "full"
    return need


@webapi.route("/remote/cmd", methods=["POST"])
@login_required
def remote_cmd():
    data = _json_object()
    link = _grant(data)
    if link is None:
        return jsonify({"error": "not a remote session"}), 404
    op = data.get("op")
    raw = data.get("args") if isinstance(data.get("args"), dict) else {}
    if not isinstance(op, str) or op not in OPS:
        return jsonify({"error": "unknown command"}), 400
    # Only `set` reads the channel (the settings the player published): every
    # other command — a whole queue included — is cleaned before the lock, so
    # one big queue never holds up the other players and controllers.
    args = OPS[op][1](raw, None) if op != "set" else None
    from . import cast, devices

    if getattr(link, "screen", False):
        args = raw if op == "set" else args
        done = cast.command(link, op, args) if args is not None else None
        return jsonify(done) if done else (jsonify({"error": "invalid arguments"}), 400)

    own = getattr(link, "own", None)
    said = devices.here(link.user_id, link.device) if own else None
    t = time.monotonic()
    with _lock:
        ch = _channel(str(link.user_id), link.device)
        if op == "set":
            args = _a_set(raw, ch)
        if args is None:
            return jsonify({"error": "invalid arguments"}), 400
        if not allows(link.level, op_level(op, args)):
            return jsonify({"error": "not allowed", "level": link.level}), 403
        ttl = CMD_TTL
        if not ch.online(t):
            # A device of the account that said « here » is on its way.
            if said is None:
                return jsonify({"error": "player offline"}), 409
            ttl = max(WAKE_TTL, said.next + 5)
        if not _attend(ch, link, t):
            return _released()
        ch.seq += 1
        _drop_expired(ch, t)
        ch.cmds.append(
            {"seq": ch.seq, "op": op, "args": args, "link": link.id, "at": t, "ttl": ttl}
        )
        return jsonify({"seq": ch.seq})


def _reset_for_tests():
    from . import cast, devices

    devices._reset_for_tests()
    cast._reset_for_tests()
    with _lock:
        _channels.clear()
    with _cache_lock:
        _link_cache.clear()
        _device_cache.clear()
        _touched.clear()
    with _claim_limiter._lock:
        _claim_limiter._fails.clear()
