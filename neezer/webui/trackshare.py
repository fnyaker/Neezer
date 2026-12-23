# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Public links to ONE track, with a player and a rich preview.

The owner of a track asks the share sheet for a link; whoever holds it — no
account, no session — gets a small public page, the cover, and an Opus stream
of that one track. The page is rendered by the server (not the SPA) because a
messaging app's preview bot does not run JavaScript, and because a shared link
must stay cheap on a slow phone: one HTML response, one cover, and **no audio
byte until the play button is pressed**.

The link is a capability, and the rules are the ones a public audio surface
needs (W3C TAG *Good Practices for Capability URLs*, OWASP's signed-URL and
token-revocation guidance):

- **The token is the capability, and the database cannot hand one out.** It is
  ``<id>.<mac>``, the mac an HMAC of the id under the app's secret key with a
  domain prefix — the same shape as ``playlist_share.py`` and ``remote.py``. The
  row names the grant; a copy of the table opens nothing, and a secret change
  kills every link.
- **One track, and nothing else.** The row names the track; no route accepts a
  media id from the visitor, so a link can never reach a sibling track.
- **Revocation is immediate.** Rows are never cached; every public answer is
  ``Cache-Control: no-store``, ``X-Robots-Tag: noindex`` and
  ``Referrer-Policy: no-referrer``. A disabled owner kills their links too.
- **The public side never asks a provider.** The audio is archived when the
  owner creates the link (their own foreground action); the public stream only
  reads the file on disk, and answers 409 if it is gone. The stream is **Opus
  only** (128 kbit/s by default) — never the archived FLAC, never an MP3 served
  straight from Deezer.
- **A page is cheap.** The HTML is a few kB, the cover is resized to 400 px,
  and the audio element has ``preload="none"``: a recipient who does not press
  play downloads zero audio bytes.
- **Rate limited per token and client IP**, because a leaked link is still a
  public endpoint.

The public page and its preview tags follow the Open Graph protocol (``og:type
music.song``, ``og:audio``, ``og:image``), oEmbed 1.0 (a ``rich`` answer with an
iframe), and the Twitter player card's ``twitter:player`` fields; the pages that
started this shape are Spotify's and SoundCloud's oEmbed/track embeds and
Bandcamp's track embeds.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import html
import logging
import os
import re
import secrets
import shutil
import string
import threading
import time
import uuid
from datetime import timedelta
from io import BytesIO
from urllib.parse import quote, urlsplit

from flask import current_app, jsonify, make_response, request, send_file

from ..db import Album, Artist, Track, TrackShare, User, now
from ..numparse import read_int
from ..providers.errors import ProviderError
from . import _may_access_track, coldplay, login_required, webapi
from .playlist_share import _RequestLimiter

logger = logging.getLogger(__name__)

TTL_MIN = 3600  # s: the shortest link one may ask for
TTL_DEFAULT = 30 * 24 * 3600  # s: a month, the share sheet's own lifetime
TTL_MAX = 30 * 24 * 3600  # s: a month at most
TOUCH_EVERY = 60.0  # s between last_used writes for one link

_DOMAIN = b"ns-track-share:"
_TOKEN_RE = re.compile(r"\A([A-Za-z0-9_-]{16,24})\.([A-Za-z0-9_-]{24})\Z")

# The public player asks for Opus; 128 kbit/s stereo is the phone-on-a-train
# compromise (the app's own "standard, light" choice). A caller may ask for a
# lower or higher one, never a lossless source.
_BITRATES = {64, 128, 192, 320}
_DEFAULT_BITRATE = 128

# A page's own cover is small; the preview's is the 640 px one most platforms
# crop to a card. Both are generated from the archived art.
PAGE_COVER_WIDTH = 400
OG_COVER_WIDTH = 640


# -- tokens ----------------------------------------------------------------------


def _mac(share_id: str) -> str:
    key = current_app.secret_key
    if isinstance(key, str):
        key = key.encode()
    digest = hmac.new(key, _DOMAIN + share_id.encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode()[:24]


def token_for(share_id: str) -> str:
    return f"{share_id}.{_mac(share_id)}"


def _parse_token(token):
    """The share id a token names, or None when it is not one this process
    minted (malformed, or a forged mac)."""
    if not isinstance(token, str):
        return None
    m = _TOKEN_RE.match(token.strip())
    if not m:
        return None
    share_id, mac = m.groups()
    return share_id if hmac.compare_digest(mac, _mac(share_id)) else None


# -- live rows --------------------------------------------------------------------


def _alive(row) -> bool:
    if row is None or row.revoked is not None:
        return False
    return row.expires is None or row.expires > now()


def _live_row(share_id):
    """The share row if it still grants anything, else None. Deliberately not
    cached: a revocation must be dead on the very next public request."""
    row = TrackShare.get_or_none(TrackShare.id == share_id)
    if not _alive(row):
        return None
    if User.select(User.disabled).where(User.id == row.user_id).scalar():
        return None
    return row


_touched: dict = {}
_touched_lock = threading.Lock()


def _touch_used(row):
    """Best-effort ``last_used`` stamp, throttled so a busy link does not write
    once per request."""
    t = time.monotonic()
    with _touched_lock:
        if t - _touched.get(row.id, -1e9) < TOUCH_EVERY:
            return
        _touched[row.id] = t
    try:
        TrackShare.update(last_used=now()).where(TrackShare.id == row.id).execute()
    except Exception:  # a timestamp is never worth failing the request over
        logger.debug("Could not stamp last_used on %s", row.id, exc_info=True)


def _no_store(resp):
    """A public answer must be un-cacheable everywhere (revocation is immediate)
    and invisible to crawlers."""
    resp.headers["Cache-Control"] = "no-store"
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    resp.headers["Referrer-Policy"] = "no-referrer"
    return resp


def _share_path(share_id: str) -> str:
    """The short link path, under whatever prefix the app is mounted at."""
    return f"{request.script_root.rstrip('/')}/t/{token_for(share_id)}"


def _absolute(path: str) -> str:
    """``path`` — which already carries the mount prefix (``script_root``) — as
    an absolute address. ``url_root`` holds the prefix too: joining on it named
    every address of the page ``/prefix/prefix/…``, a 404 behind a sub-path."""
    return request.host_url.rstrip("/") + path


def _link_values(share_id, created, expires, last_used) -> dict:
    return {
        "id": share_id,
        "token": token_for(share_id),
        "url": _share_path(share_id),
        "created": created.isoformat() if created else None,
        "expires": expires.isoformat() if expires else None,
        "last_used": last_used.isoformat() if last_used else None,
    }


def _link_payload(row) -> dict:
    return _link_values(row.id, row.created, row.expires, row.last_used)


# -- limiters ----------------------------------------------------------------------


# A page, its data and its cover are cheap; the audio is the expensive one and
# gets the tighter window. Both are per token+client, like the playlist link.
_page_limiter = _RequestLimiter(max_requests=240, window=600)
_stream_limiter = _RequestLimiter(max_requests=120, window=600)
# A download is a whole encode: a few per link and address is what a person
# keeping a title needs; a script pulling it in a loop is not.
_download_limiter = _RequestLimiter(max_requests=12, window=600)


def _limited(limiter, share):
    allowed, retry = limiter.allow(f"{share.id}:{request.remote_addr or ''}")
    if allowed:
        return None
    out = _no_store(jsonify({"error": "too many requests"}))
    out.status_code = 429
    out.headers["Retry-After"] = str(retry)
    return out


def _clear_limiters():
    """Used by the tests: a process-wide window would otherwise leak between
    cases."""
    _page_limiter.clear()
    _stream_limiter.clear()
    _download_limiter.clear()


# -- owner side --------------------------------------------------------------------


def _owned_track(mid):
    """``(track, error)`` for the owner side; an episode is not a track here and
    a private upload of somebody else reads as not found."""
    from .share import _resolve_media

    track, episode = _resolve_media(mid)
    if episode is not None or track is None:
        return None, (jsonify({"error": "not found"}), 404)
    if not _may_access_track(track):
        return None, (jsonify({"error": "not found"}), 404)
    return track, None


def _live_for(track, user):
    return (
        TrackShare.select()
        .where(
            TrackShare.track == track,
            TrackShare.user == user,
            TrackShare.revoked.is_null(True),
        )
        .order_by(TrackShare.created.desc())
        .first()
    )


def _ttl_from_body():
    """``(ttl, error)``: absent means the sheet's own month; explicit null means
    no expiry; anything else is a bounded number of seconds."""
    data = request.get_json(silent=True)
    if data is None:
        data = {}
    if not isinstance(data, dict):
        return None, (jsonify({"error": "invalid body"}), 400)
    if "ttl" not in data:
        return TTL_DEFAULT, None
    if data["ttl"] is None:
        return None, None
    try:
        ttl = read_int(data["ttl"])
    except (TypeError, ValueError):
        return None, (jsonify({"error": "ttl must be a number of seconds"}), 400)
    if not TTL_MIN <= ttl <= TTL_MAX:
        return (
            None,
            (
                jsonify(
                    {"error": f"ttl must be between {TTL_MIN} and {TTL_MAX} seconds"}
                ),
                400,
            ),
        )
    return ttl, None


def _archive_for_share(track, mid):
    """Make sure the audio is on disk before a public link names it.

    The owner's own action is foreground work (Priority.USER), exactly like the
    file-share sheet's on-demand archive; nothing in the public routes ever
    calls a provider. A YouTube fallback row goes through its own one-time
    fetch. ``(track, error)``: the row is refreshed after the fetch because
    archiving may have changed its path.
    """
    if track.path and os.path.isfile(track.path):
        return track, None

    if track.deezer_id:
        from .share import _media_file

        path, meta, err = _media_file(mid)
        if err:
            return None, err
        if not (path and os.path.isfile(path)):
            return None, (jsonify({"error": "not archived"}), 409)
        try:
            track = Track[uuid.UUID(str(meta["key"]))]
        except (KeyError, ValueError, Track.DoesNotExist):
            return None, (jsonify({"error": "not found"}), 404)
        return track, None

    source, ref = coldplay.source_of(track)
    if source is not None:
        try:
            if coldplay.cause(source, ref) is None:
                coldplay.begin(source, track, ref, live=False)
        except ProviderError:
            logger.warning("share: the fetch of %s failed", track.id, exc_info=True)
        track = Track.get_or_none(Track.id == track.id)
        if track is not None and track.path and os.path.isfile(track.path):
            return track, None
        return None, (jsonify({"error": "not archived"}), 409)

    # A local upload whose file is gone: never invent one.
    return None, (jsonify({"error": "not archived"}), 409)


@webapi.route("/track/<mid>/share")
@login_required
def track_share(mid):
    """The caller's live public link for this track, or ``link: null``."""
    track, error = _owned_track(mid)
    if error:
        return error
    row = _live_for(track, request.webuser)
    if not _alive(row):
        return jsonify({"link": None})
    return jsonify({"link": _link_payload(row)})


@webapi.route("/track/<mid>/share", methods=["POST"])
@login_required
def track_share_create(mid):
    """Create the public link (``ttl`` seconds, 3600..30 days; absent = a month,
    null = forever), or hand back the live link that already exists — one per
    track is enough. The track is archived here, on the owner's action."""
    track, error = _owned_track(mid)
    if error:
        return error
    ttl, error = _ttl_from_body()
    if error:
        return error

    row = _live_for(track, request.webuser)
    if _alive(row):
        # The link is live but its file may have been moved or cleaned: the
        # owner's own retry re-archives it rather than handing back a page that
        # cannot play. A failing provider is the same 502/503 as a first mint.
        if not (track.path and os.path.isfile(track.path)):
            track, error = _archive_for_share(track, mid)
            if error:
                return error
        return jsonify({"link": _link_payload(row)})

    track, error = _archive_for_share(track, mid)
    if error:
        return error

    expires = now() + timedelta(seconds=ttl) if ttl else None
    row = TrackShare.create(
        id=secrets.token_urlsafe(12),
        track=track,
        user=request.webuser,
        expires=expires,
    )
    return jsonify({"link": _link_payload(row)})


@webapi.route("/track/<mid>/share", methods=["DELETE"])
@login_required
def track_share_revoke(mid):
    """Revoke every live link for this track. Dead on the next request."""
    track, error = _owned_track(mid)
    if error:
        return error
    n = (
        TrackShare.update(revoked=now())
        .where(
            TrackShare.track == track,
            TrackShare.user == request.webuser,
            TrackShare.revoked.is_null(True),
        )
        .execute()
    )
    return jsonify({"revoked": n})


@webapi.route("/track-shares")
@login_required
def track_shares_list():
    """Every live link the caller holds, newest first. Reads the rows as tuples
    (one SELECT, no per-row artist/album hydration) and never shows somebody
    else's grant."""
    rows = list(
        TrackShare.select(
            TrackShare.id,
            TrackShare.created,
            TrackShare.expires,
            TrackShare.last_used,
            Track.id.alias("track_id"),
            Track.title,
            Artist.name.alias("artist"),
            Album.name.alias("album"),
        )
        .join(Track)
        .switch(TrackShare)
        .join(Artist, on=(Track.artist == Artist.id))
        .switch(Track)
        .join(Album, on=(Track.album == Album.id))
        .where(
            TrackShare.user == request.webuser,
            TrackShare.revoked.is_null(True),
        )
        .order_by(TrackShare.created.desc())
        .tuples()
    )
    links = []
    for sid, created, expires, last_used, tid, title, artist, album in rows:
        if expires is not None and expires <= now():
            continue
        payload = _link_values(sid, created, expires, last_used)
        payload["track"] = {
            "id": str(tid),
            "title": title,
            "artist": artist,
            "album": album,
            "cover": f"{request.script_root.rstrip('/')}/api/cover/{tid}",
        }
        links.append(payload)
    return jsonify({"links": links})


@webapi.route("/track-shares/<sid>", methods=["DELETE"])
@login_required
def track_share_delete(sid):
    """Revoke one of the caller's links. Somebody else's reads as not found."""
    row = TrackShare.get_or_none(TrackShare.id == sid)
    if row is None or row.user_id != request.webuser.id:
        return jsonify({"error": "not found"}), 404
    if row.revoked is None:
        TrackShare.update(revoked=now()).where(TrackShare.id == row.id).execute()
    return jsonify({"revoked": 1})


# -- public side -------------------------------------------------------------------


def _public_share(token):
    share_id = _parse_token(token)
    return _live_row(share_id) if share_id else None


def _public_track(share):
    return Track.get_or_none(Track.id == share.track_id)


def _cover_original(track):
    """The archived cover's bytes: the cache first, then the embedded image,
    then a cover file in the track's folder. Never a provider call."""
    cache = current_app.cache
    key = f"localcover-{track.id}"
    if cache.has(key):
        try:
            with open(cache.get(key), "rb") as fh:
                return fh.read()
        except OSError:
            pass
    try:
        import mediafile

        mf = mediafile.MediaFile(track.path)
        if mf.images:
            data = mf.images[0].data
            cache.set(key, data)
            return data
    except Exception:  # nosec B110 - "no cover" is the 404 below
        pass
    try:
        from ..covers import find_cover_in_folder

        found = find_cover_in_folder(os.path.dirname(track.path))
        if found:
            with open(os.path.join(os.path.dirname(track.path), found.name), "rb") as fh:
                data = fh.read()
            cache.set(key, data)
            return data
    except Exception:  # nosec B110 - "no cover" is the 404 below
        pass
    try:
        from ..deezer import library

        found = library.album_cover_file(track.album) if track.album else None
        if found and os.path.isfile(found):
            with open(found, "rb") as fh:
                data = fh.read()
            cache.set(key, data)
            return data
    except Exception:  # nosec B110 - "no cover" is the 404 below
        pass
    return None


def _cover_available(track):
    """Whether the page can offer art, without a query or a read of the file.

    ``has_art`` is stamped when the archive writes the cover (embedded art) or
    the folder's ``cover.jpg``; the cache carries the bytes for an already
    served track. A cover that is only in the album folder and absent from both
    is not worth an extra SELECT on every public page request: the page falls
    back to its groove, and the cover route still serves the file if a client
    asks for it.
    """
    if current_app.cache.has(f"localcover-{track.id}"):
        return True
    return bool(getattr(track, "has_art", False))


def _cover_path(track, width):
    """A resized JPEG of the archived cover, cached by (track, width)."""
    # Two widths exist (the page's and the preview's): any other request is
    # snapped to one of them, so a visitor cannot make the cache keep a resized
    # file per width (64..1200 was 1 137 entries for one track).
    try:
        width = int(width)
    except (TypeError, ValueError):
        width = PAGE_COVER_WIDTH
    width = OG_COVER_WIDTH if width > PAGE_COVER_WIDTH else PAGE_COVER_WIDTH
    cache = current_app.cache
    key = f"trackshare-cover-{track.id}-{width}"
    if cache.has(key):
        return cache.get(key)
    data = _cover_original(track)
    if not data:
        return None
    try:
        from PIL import Image

        image = Image.open(BytesIO(data))
        image = image.convert("RGB")
        if image.width > width:
            image.thumbnail((width, width), Image.LANCZOS)
        out = BytesIO()
        image.save(out, "JPEG", quality=82, optimize=True)
        return cache.set(key, out.getvalue())
    except Exception:
        logger.warning("share: cover resize failed for %s", track.id, exc_info=True)
        return None


def _requested_bitrate():
    raw = (request.args.get("q") or "").upper()
    if raw.startswith("OPUS_"):
        try:
            value = int(raw[5:])
        except ValueError:
            value = _DEFAULT_BITRATE
        return value if value in _BITRATES else _DEFAULT_BITRATE
    return _DEFAULT_BITRATE


@webapi.route("/shared/track/<token>/cover")
def shared_track_cover(token):
    """The track's own cover, resized for the page or the preview. No id is
    accepted from the visitor: the token names the one track."""
    share = _public_share(token)
    if share is None:
        return _no_store(jsonify({"error": "not found"})), 404
    limited = _limited(_page_limiter, share)
    if limited is not None:
        return limited
    track = _public_track(share)
    if track is None:
        return _no_store(jsonify({"error": "not found"})), 404
    try:
        width = read_int(request.args.get("w") or PAGE_COVER_WIDTH)
    except (TypeError, ValueError):
        width = PAGE_COVER_WIDTH
    path = _cover_path(track, width)
    if path is None:
        return _no_store(jsonify({"error": "not found"})), 404
    _touch_used(share)
    resp = send_file(path, mimetype="image/jpeg", conditional=True)
    resp.headers["Cache-Control"] = "private, max-age=3600"
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    resp.headers["Referrer-Policy"] = "no-referrer"
    return resp


def opus_answer(track, bitrate, start=None):
    """The archived file as Opus, the one answer every public player gets: a
    cached transcode is a real file (length, byte ranges); a cold one is encoded
    as it is sent and cached for the next request; ``start`` (seconds) answers a
    seek the cold stream cannot range into by encoding from there — the app's
    own seek slice (``X-NS-Start``), never a replay from 0."""
    from . import (
        _clamped_offset,
        _mark_generated,
        _opus_generator,
        _slice_response,
        _transcode_key,
    )

    if start:
        resp = _slice_response(track.path, _clamped_offset(start, track.duration), bitrate)
        resp.headers["X-Robots-Tag"] = "noindex, nofollow"
        return resp
    cache = current_app.transcode_cache
    key = _transcode_key(track, bitrate)
    if cache.has(key):
        resp = send_file(cache.get(key), mimetype="audio/ogg", conditional=True)
        resp.headers["Cache-Control"] = "no-store"
        resp.headers["X-Robots-Tag"] = "noindex, nofollow"
        return resp
    path = track.path
    resp = current_app.response_class(
        cache.set_generated(key, lambda: _opus_generator(path, bitrate)),
        mimetype="audio/ogg",
    )
    _mark_generated(resp)
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    return resp


@webapi.route("/shared/track/<token>/stream")
def shared_track_stream(token):
    """The archived audio as Opus, never an MP3 straight from Deezer, never a
    provider call. ``?start=`` is a seek into a stream that is still being
    encoded. ``?q=`` is what the page measured it can play instead: AAC, MP3 as
    a last resort, or the archived FLAC on a fast link (``formats.py``)."""
    share = _public_share(token)
    if share is None:
        return _no_store(jsonify({"error": "not found"})), 404
    allowed, retry = _stream_limiter.allow(f"{share.id}:{request.remote_addr or ''}")
    if not allowed:
        resp = _no_store(jsonify({"error": "too many requests"}))
        resp.status_code = 429
        resp.headers["Retry-After"] = str(retry)
        return resp
    from . import _start_offset

    start, refused = _start_offset()
    if refused is not None:
        return _no_store(refused[0]), refused[1]
    track = _public_track(share)
    if track is None:
        return _no_store(jsonify({"error": "not found"})), 404
    if not (track.path and os.path.isfile(track.path)):
        resp = _no_store(jsonify({"error": "not ready"}))
        resp.status_code = 409
        return resp
    if not shutil.which("ffmpeg"):
        resp = _no_store(jsonify({"error": "transcoder unavailable"}))
        resp.status_code = 503
        return resp
    _touch_used(share)
    from .cutoff import guarded
    from .formats import shared_answer

    other = shared_answer(track)
    if other is None:
        return guarded(
            opus_answer(track, _requested_bitrate(), start), lambda: _public_share(token)
        )
    return _no_store(guarded(other, lambda: _public_share(token)))


@webapi.route("/shared/track/<token>/download", methods=["GET", "HEAD"])
def shared_track_download(token):
    """The title as a tagged MP3 320 (``Artiste - Titre.mp3``), from the archived
    file only — the rules are ``share.public_download``'s."""
    from .share import public_download

    share = _public_share(token)
    if share is None:
        return _no_store(jsonify({"error": "not found"})), 404
    track = _public_track(share)
    if track is None:
        return _no_store(jsonify({"error": "not found"})), 404
    _touch_used(share)
    return public_download(
        track,
        _download_limiter,
        f"t:{share.id}:{request.remote_addr or ''}",
        cover=_cover_path(track, OG_COVER_WIDTH) if track.path and os.path.isfile(track.path) else None,
    )


# -- oEmbed ------------------------------------------------------------------------


_OEMBED_IFRAME = string.Template(
    "<iframe width=\"$width\" height=\"$height\" src=\"$src\""
    " title=\"$title\" loading=\"lazy\" frameborder=\"0\""
    " allow=\"autoplay; encrypted-media\"></iframe>"
)


def _token_from_url(raw):
    """The share token a submitted oEmbed URL names, or None.

    Only OUR page shape is accepted (``…/t/<token>`` or ``…/app/t/<token>``),
    with no query or fragment: the endpoint must never become a fetcher for an
    arbitrary URL.
    """
    try:
        parts = urlsplit(raw)
    except (TypeError, ValueError):
        return None
    if parts.scheme not in ("http", "https") and parts.scheme:
        return None
    if parts.query or parts.fragment:
        return None
    path = parts.path.rstrip("/")
    marker = "/t/"
    at = path.rfind(marker)
    if at < 0:
        return None
    return path[at + len(marker) :]


@webapi.route("/oembed")
def oembed():
    """oEmbed 1.0 discovery endpoint for a live track page.

    A consumer posts the page URL; the answer is a ``rich`` embed pointing at
    the compact player. The URL is parsed, never fetched."""
    if (request.args.get("format") or "json") != "json":
        return jsonify({"error": "unsupported format"}), 501
    token = _token_from_url(request.args.get("url") or "")
    share = _public_share(token) if token else None
    if share is None:
        return _no_store(jsonify({"error": "not found"})), 404
    track = _public_track(share)
    if track is None:
        return _no_store(jsonify({"error": "not found"})), 404

    page_url = _absolute(_share_path(share.id))
    embed_url = page_url + "?embed=1"
    title = _track_title(track)
    artist = _artist_name(track)
    try:
        width = read_int(request.args.get("maxwidth") or 480, 280, 960)
        height = read_int(request.args.get("maxheight") or 180, 120, 320)
    except (TypeError, ValueError):
        width, height = 480, 180
    payload = {
        "version": "1.0",
        "type": "rich",
        "provider_name": "Neezer",
        "provider_url": request.url_root.rstrip("/"),
        "title": title,
        "author_name": artist,
        "width": width,
        "height": height,
        "html": _render(
            _OEMBED_IFRAME, width=width, height=height, src=embed_url, title=title
        ),
    }
    if _cover_available(track):
        cover = _absolute(
            f"{request.script_root.rstrip('/')}/api/shared/track/{token_for(share.id)}/cover"
            f"?w={OG_COVER_WIDTH}"
        )
        payload["thumbnail_url"] = cover
        payload["thumbnail_width"] = OG_COVER_WIDTH
        payload["thumbnail_height"] = OG_COVER_WIDTH
    resp = _no_store(jsonify(payload))
    resp.headers["Access-Control-Allow-Origin"] = "*"
    return resp


# -- the page ----------------------------------------------------------------------


def _track_title(track):
    return _CONTROL_CHARS.sub("", track.title or "Titre").strip()


def _artist_name(track):
    try:
        return _CONTROL_CHARS.sub("", track.artist.name or "").strip()
    except Exception:
        return ""


def _album_name(track):
    try:
        return _CONTROL_CHARS.sub("", track.album.name or "").strip()
    except Exception:
        return ""


def _mmss(seconds):
    try:
        seconds = int(seconds or 0)
    except (TypeError, ValueError):
        seconds = 0
    m, s = divmod(seconds, 60)
    h, m = divmod(m, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


#: The C0 controls and DEL. A provider row may carry them; a page, a meta
#: attribute or a tag must not, so every displayed name goes through this.
_CONTROL_CHARS = re.compile(r"[\x00-\x1f\x7f]")


class _Markup(str):
    """A fragment THIS MODULE built and already escaped.

    ``_render`` escapes every value it is handed, and a ``_Markup`` is the only
    value it inserts as is. Because ``_render`` is the only place one is made,
    the escaping rule of this file is one sentence: a value reaches the page
    escaped because it went through ``_render``, never because a call site
    remembered to call ``html.escape``.
    """


def _render(template, /, **values):
    """Fill ``template`` once, escaping every value.

    ``string.Template.substitute`` inserts each named value exactly once — so a
    title holding ``$home`` stays a title — and each one is HTML-escaped here,
    quotes included, unless it is markup ``_render`` itself produced.
    """
    return _Markup(
        template.substitute(
            {
                name: value
                if isinstance(value, _Markup)
                else html.escape(str(value), quote=True)
                for name, value in values.items()
            }
        )
    )


# One page for a live link and one for a dead one, each filled by ``_render``:
# a value reaches the markup ONCE, escaped at that boundary, so a
# client-chosen title can never inject markup. No inline script is emitted
# without the response's own nonce, and no third-party resource is allowed by
# the CSP.
#
# THE PLAYER (2026-12, the owner relaying a friend who received a link): a
# person with no account opens this on a phone, on a mobile link, and wants to
# hear it at a sensible level, set the volume, and keep the file. So the page
# is the app's minimal player, in one response:
#
# - the cover big, on the app's ground — the sleeve blurred, tinted with its
#   own dominant colour and held to the app's brightness band
#   (``lib/coverpalette.js#analyse`` and ``lib/color.js#levelFactor``, ported
#   below and computed HERE once per track, so the colour is in the first paint
#   and nothing changes when the image lands);
# - play/pause, a seek bar with its times (a seek the cold, still-encoding
#   stream cannot range into reloads it at ``?start=``, the app's seek slice),
#   the volume with mute, the loudness level, and « Télécharger »;
# - the SAME loudness model as the app (``webapp/src/lib/audio/loudness.js``,
#   constants pinned by ``tests/test_track_share.py``): a static gain per track
#   from ``Track.gain``, « Élevée » by default, none when the loudness is
#   unknown; normalisation and volume are two GainNodes before the brick-wall
#   limiter (playback.md's chain order), because ``HTMLMediaElement.volume`` is
#   read-only on iOS (Apple, *iOS-specific considerations*); the graph is built
#   on the first press of play, inside the gesture an AudioContext needs;
# - the level, the volume and the mute live in this device's ``localStorage``
#   (``neezer.public.*``), shared with the public playlist page;
# - Media Session metadata and actions (lock screen, headset keys), the
#   keyboard (space/k, arrows, m), discreet transitions on every change of
#   state, and a failure that says WHY (the page asks its own route with a HEAD)
#   with « Réessayer ».
#
# Still zero audio bytes until play (``preload="none"``, ``data-src``).

#: The loudness model of ``webapp/src/lib/audio/loudness.js``, by value (the
#: page has no bundler); ``tests/test_track_share.py`` pins the two equal.
RG_REFERENCE = 18.4
NORM_OFFSET = {"off": 0, "low": 2, "medium": 5, "high": 8}
GAIN_MIN_DB = -24
GAIN_MAX_DB = 12
NORM_DEFAULT = "high"
NORM_LABELS = {"off": "Désactivée", "low": "Faible", "medium": "Moyenne", "high": "Élevée"}

_HEAD = (
    "<!doctype html><html lang=fr><head><meta charset=utf-8>"
    "<meta name=viewport content='width=device-width,initial-scale=1,viewport-fit=cover'>"
)

_PAGE = string.Template(
    _HEAD
    + "<title>$page_title</title>"
    "<meta name=description content='$desc'>"
    "<link rel=canonical href='$page_url'>"
    "<meta name=theme-color content='#0c0c0b'>"
    "<meta name=robots content='noindex,nofollow'>"
    "<meta property='og:type' content='music.song'>"
    "<meta property='og:title' content='$og_title'>"
    "<meta property='og:description' content='$desc'>"
    "<meta property='og:url' content='$page_url'>"
    "<meta property='og:site_name' content='Neezer'>"
    "<meta property='og:locale' content='fr_FR'>"
    "$image_tags"
    "<meta property='music:duration' content='$duration_s'>"
    "$audio_tags"
    "<meta name='twitter:card' content='summary_large_image'>"
    "<meta name='twitter:title' content='$og_title'>"
    "<meta name='twitter:description' content='$desc'>"
    "$twitter_image"
    "<meta name='twitter:player' content='$embed_url'>"
    "<meta name='twitter:player:width' content='480'>"
    "<meta name='twitter:player:height' content='180'>"
    "<link rel=alternate type='application/json+oembed' href='$oembed_url'>"
    "<style>$style</style>"
    "</head><body class='$body_class' style='$palette'>"
    "$background<div class=scrim></div>"
    "<main class=card>$body</main>"
    "$icons"
    "<script nonce='$nonce' src='$formats'></script>"
    "<script nonce='$nonce'>$script</script>"
    "</body></html>"
)

_DEAD_PAGE = string.Template(
    _HEAD
    + "<title>Lien expiré · Neezer</title>"
    "<meta name=robots content='noindex,nofollow'>"
    "<meta name=theme-color content='#0c0c0b'>"
    "<meta property='og:title' content='Lien expiré · Neezer'>"
    "<meta property='og:description' content='Ce lien de partage n’est plus valide.'>"
    "<style>$style</style>"
    "</head><body class='dead'>"
    "<main class=card>"
    "<span class=brand><span class=disc></span>Neezer</span>"
    "<span class=deadmark></span>"
    "<h1>Ce lien n’est plus valide.</h1>"
    "<p>Révoqué ou expiré.</p>"
    "</main></body></html>"
)

_STYLE = """
:root{--bg:#0c0c0b;--s1:#151513;--s2:#1e1e1b;--ln:rgba(241,239,232,.13);--tx:#f1efe8;
--dim:#a8a59a;--ac:#d2ff3c;--onac:#0c0c0b;--tint:rgba(58,42,85,.7);--lvl:1;
--e:cubic-bezier(.2,0,0,1);--f:.18s}
*{box-sizing:border-box}
html{height:100%;background:var(--bg)}
body{margin:0;min-height:100%;min-height:100dvh;color:var(--tx);
font:16px/1.4 ui-sans-serif,system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;
display:grid;place-items:center;-webkit-tap-highlight-color:transparent;
padding:max(28px,env(safe-area-inset-top)) 16px max(28px,env(safe-area-inset-bottom))}
button,a{font:inherit;color:inherit}
.bg,.scrim{position:fixed;inset:0;z-index:0;pointer-events:none}
.bg{overflow:hidden}
.bg i{position:absolute;inset:0;background:center/cover;
filter:blur(44px) saturate(1.3) brightness(var(--lvl));transform:scale(1.14);
animation:in .6s var(--e) backwards}
.bg:after{content:"";position:absolute;inset:0;
background:radial-gradient(90% 70% at 50% 0%,var(--tint),transparent)}
.scrim{background:radial-gradient(125% 100% at 50% 40%,transparent 32%,rgba(12,12,11,.62)),
linear-gradient(180deg,rgba(12,12,11,.72),rgba(12,12,11,.66) 55%,rgba(12,12,11,.84))}
@keyframes in{from{opacity:0}}
@keyframes spin{to{transform:rotate(1turn)}}
.card{position:relative;z-index:1;width:min(860px,100%);display:grid;
grid-template-columns:minmax(0,300px) minmax(0,1fr);gap:32px;align-items:center;
padding:28px;border-radius:30px;background:rgba(24,24,22,.58);
border:1px solid rgba(241,239,232,.1);
box-shadow:inset 0 1px 0 rgba(255,255,255,.07),0 1px 2px rgba(0,0,0,.26),0 18px 44px rgba(0,0,0,.46);
-webkit-backdrop-filter:blur(26px) saturate(1.4);backdrop-filter:blur(26px) saturate(1.4);
animation:in .35s var(--e) backwards}
.art{position:relative;aspect-ratio:1;border-radius:20px;overflow:hidden;
background:linear-gradient(145deg,#2a2a26,#151513);box-shadow:0 18px 44px rgba(0,0,0,.5);
display:grid;place-items:center}
.art img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover;display:block}
.groove{width:62%;aspect-ratio:1;border-radius:50%;border:2px solid rgba(255,255,255,.16);
box-shadow:inset 0 0 0 16px rgba(255,255,255,.035),inset 0 0 0 32px rgba(255,255,255,.025);
display:grid;place-items:center}
.groove:after{content:"";width:24%;aspect-ratio:1;border-radius:50%;background:var(--ac);opacity:.75}
.side{min-width:0}
.brand{display:inline-flex;align-items:center;gap:9px;font-size:.84rem;font-weight:650;
color:var(--dim);margin:0 0 18px}
.disc{width:18px;height:18px;border-radius:50%;border:2px solid var(--ac);display:grid;place-items:center}
.disc:after{content:"";width:4px;height:4px;border-radius:50%;background:var(--ac)}
h1{margin:0;font-size:clamp(1.55rem,1rem + 2.6vw,2.5rem);line-height:1.06;
letter-spacing:-.03em;font-weight:760;overflow-wrap:anywhere}
h1 a{text-decoration:none}
.who{margin:10px 0 0;font-size:1.02rem;font-weight:600;overflow-wrap:anywhere}
.alb{margin:3px 0 0;font-size:.9rem;color:var(--dim);overflow-wrap:anywhere}
.row1{display:flex;align-items:center;gap:16px;margin-top:26px}
.play{flex:none;position:relative;width:60px;height:60px;border-radius:50%;border:0;
background:var(--ac);color:var(--onac);display:grid;place-items:center;cursor:pointer;
box-shadow:0 10px 26px rgba(210,255,60,.2);transition:transform var(--f) var(--e),filter var(--f)}
.play:hover{filter:brightness(1.06)}
.play:active{transform:scale(.95)}
.play svg{grid-area:1/1;width:24px;height:24px;transition:opacity var(--f),transform var(--f) var(--e)}
.play .ip{margin-left:3px}
.play .pz,.play[data-s=on] .ip{opacity:0;transform:scale(.55)}
.play[data-s=on] .pz{opacity:1;transform:none}
.play:after{content:"";position:absolute;inset:-6px;border-radius:50%;
border:2px solid transparent;border-top-color:var(--ac);opacity:0;
transition:opacity .25s;animation:spin .8s linear infinite}
.play.busy:after{opacity:1}
.seekw{flex:1;min-width:0}
.times{display:flex;justify-content:space-between;margin-top:1px;font-size:.78rem;
color:var(--dim);font-variant-numeric:tabular-nums}
input[type=range]{-webkit-appearance:none;appearance:none;display:block;width:100%;
height:30px;margin:0;background:none;cursor:pointer;--p:0%;touch-action:none}
input[type=range]:focus{outline:0}
input[type=range]::-webkit-slider-runnable-track{height:4px;border-radius:4px;
background:linear-gradient(90deg,var(--ac) var(--p),rgba(241,239,232,.17) var(--p))}
input[type=range]::-webkit-slider-thumb{-webkit-appearance:none;width:14px;height:14px;
margin-top:-5px;border-radius:50%;background:var(--tx);border:0;
box-shadow:0 1px 4px rgba(0,0,0,.45);transition:transform var(--f) var(--e)}
input[type=range]:active::-webkit-slider-thumb{transform:scale(1.3)}
input[type=range]:focus-visible::-webkit-slider-thumb{box-shadow:0 0 0 4px rgba(210,255,60,.35)}
input[type=range]::-moz-range-track{height:4px;border-radius:4px;background:rgba(241,239,232,.17)}
input[type=range]::-moz-range-progress{height:4px;border-radius:4px;background:var(--ac)}
input[type=range]::-moz-range-thumb{width:14px;height:14px;border:0;border-radius:50%;background:var(--tx)}
#vol{--p:100%}
.row2{display:flex;align-items:center;gap:4px;margin-top:14px}
.ib,.chip{flex:none;height:44px;border:0;border-radius:999px;cursor:pointer;
display:inline-flex;align-items:center;justify-content:center;gap:8px;
background:transparent;transition:background var(--f),color var(--f),opacity var(--f)}
.ib{width:44px;color:var(--tx)}
.ib:hover,.chip:hover{background:rgba(241,239,232,.09)}
.ib svg,.chip svg{width:20px;height:20px;flex:none}
.ib .vo,.ib[data-m="1"] .vn{display:none}
.ib[data-m="1"] .vo{display:block}
#vol{flex:0 1 150px;min-width:64px;margin-right:auto}
.chip{padding:0 15px;font-size:.86rem;font-weight:620;text-decoration:none;
border:1px solid var(--ln);background:rgba(241,239,232,.045)}
.chip.busy{opacity:.6;pointer-events:none}
.chip .ok{display:none}
.chip.done .ok{display:block}
.chip.done .dn{display:none}
button:focus-visible,a:focus-visible{outline:2px solid var(--ac);outline-offset:2px}
.lvl{position:relative;flex:none}
.menu{position:absolute;right:0;bottom:calc(100% + 8px);z-index:3;min-width:212px;
padding:6px;border-radius:18px;background:rgba(30,30,27,.94);
border:1px solid rgba(241,239,232,.12);box-shadow:0 18px 44px rgba(0,0,0,.5);
-webkit-backdrop-filter:blur(20px);backdrop-filter:blur(20px);
opacity:0;visibility:hidden;transform:translateY(6px) scale(.98);transform-origin:100% 100%;
transition:opacity var(--f),transform var(--f) var(--e),visibility 0s var(--f)}
.menu.open{opacity:1;visibility:visible;transform:none;transition-delay:0s}
.mh{margin:6px 12px 6px;font-size:.72rem;letter-spacing:.08em;text-transform:uppercase;color:var(--dim)}
.menu button{display:flex;width:100%;height:44px;align-items:center;justify-content:space-between;
padding:0 12px;border:0;border-radius:12px;background:none;cursor:pointer;font-size:.92rem;text-align:left}
.menu button:hover,.menu button:focus-visible{background:rgba(241,239,232,.08);outline:0}
.menu svg{width:18px;height:18px;color:var(--ac);opacity:0;transition:opacity var(--f)}
.menu [aria-checked=true] svg{opacity:1}
.toast{position:fixed;z-index:5;left:50%;bottom:max(18px,env(safe-area-inset-bottom));
display:flex;align-items:center;gap:12px;max-width:calc(100% - 24px);
padding:8px 8px 8px 16px;border-radius:999px;background:rgba(30,30,27,.95);
border:1px solid rgba(241,239,232,.12);box-shadow:0 12px 32px rgba(0,0,0,.5);
font-size:.88rem;opacity:0;visibility:hidden;transform:translate(-50%,8px);
transition:opacity .22s,transform .22s var(--e),visibility 0s .22s}
.toast.on{opacity:1;visibility:visible;transform:translate(-50%,0);transition-delay:0s}
.toast button{height:36px;padding:0 14px;border:0;border-radius:999px;background:var(--ac);
color:var(--onac);font-weight:650;cursor:pointer}
.toast button[hidden]{display:none}
.toast:not(:has(button:not([hidden]))){padding-right:16px}
body.embed{padding:8px;place-items:stretch}
body.embed .card{grid-template-columns:112px minmax(0,1fr);gap:14px;padding:12px 14px;
border-radius:20px;align-items:center}
body.embed{overflow:hidden}
body.embed .card{max-width:680px;justify-self:center}
body.embed .art{border-radius:13px;width:auto;margin:0}
body.embed .brand,body.embed .alb,body.embed .dl,body.embed .chip span{display:none}
body.embed h1{font-size:1.04rem;line-height:1.2;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
body.embed .who{margin-top:2px;font-size:.84rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
body.embed .row1{margin-top:6px;gap:12px}
body.embed .play{width:46px;height:46px}
body.embed .play svg{width:19px;height:19px}
body.embed .row2{margin-top:0}
body.embed .ib,body.embed .chip{height:38px}
body.embed .ib{width:38px}
body.embed .chip{width:38px;padding:0}
body.embed .menu{bottom:calc(100% + 6px);max-height:calc(100vh - 66px);overflow:auto}
.dead .card,.gone{display:block;max-width:420px;text-align:center;padding:36px 28px}
.dead p,.gone p{margin:8px 0 0;color:var(--dim)}
.dead .brand{margin-bottom:26px}
.deadmark{display:block;width:60px;height:60px;margin:0 auto 18px;border-radius:50%;
background:var(--s2);border:1px solid var(--ln);position:relative}
.deadmark:before,.deadmark:after{content:"";position:absolute;left:18px;right:18px;top:29px;
height:2px;border-radius:2px;background:var(--dim);transform:rotate(45deg)}
.deadmark:after{transform:rotate(-45deg)}
.dead h1,.gone h1{font-size:1.4rem}
@media(max-width:640px){body{padding:max(16px,env(safe-area-inset-top)) 16px max(16px,env(safe-area-inset-bottom))}
.card{grid-template-columns:1fr;gap:20px;padding:18px 18px 14px;border-radius:26px}
.art{border-radius:16px;width:clamp(150px,calc(100vh - 424px),100%);
width:clamp(150px,calc(100dvh - 424px),100%);margin:0 auto}
.brand{margin-bottom:12px}.row1{margin-top:18px}
.row2{gap:8px;margin-top:10px}#vol{flex:1 1 auto;margin-right:4px}}
@media(max-width:520px){.dl span{display:none}.dl{width:44px;padding:0}}
@media(pointer:coarse){input[type=range]{height:44px}.times{margin-top:-6px}}
@media(prefers-reduced-motion:reduce){*,:after{animation:none!important;transition:none!important}}
"""

# The dead page's own sheet: the ground, the card and the mark — not the
# player's 9 kB it will never draw.
_DEAD_STYLE = """
:root{--bg:#0c0c0b;--s2:#1e1e1b;--ln:rgba(241,239,232,.13);--tx:#f1efe8;--dim:#a8a59a;--ac:#d2ff3c}
*{box-sizing:border-box}
html{height:100%;background:radial-gradient(90% 70% at 50% 0%,rgba(58,42,85,.5),var(--bg))}
body{margin:0;min-height:100%;min-height:100dvh;color:var(--tx);display:grid;place-items:center;padding:24px 16px;
font:16px/1.4 ui-sans-serif,system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
@keyframes in{from{opacity:0;transform:translateY(6px)}}
.card{width:min(420px,100%);text-align:center;padding:36px 28px;border-radius:30px;
background:rgba(24,24,22,.6);border:1px solid rgba(241,239,232,.1);
box-shadow:inset 0 1px 0 rgba(255,255,255,.07),0 18px 44px rgba(0,0,0,.46);animation:in .35s cubic-bezier(.2,0,0,1) backwards}
.brand{display:inline-flex;align-items:center;gap:9px;font-size:.84rem;font-weight:650;color:var(--dim);margin:0 0 26px}
.disc{width:18px;height:18px;border-radius:50%;border:2px solid var(--ac);display:grid;place-items:center}
.disc:after{content:"";width:4px;height:4px;border-radius:50%;background:var(--ac)}
.deadmark{display:block;width:60px;height:60px;margin:0 auto 18px;border-radius:50%;
background:var(--s2);border:1px solid var(--ln);position:relative}
.deadmark:before,.deadmark:after{content:"";position:absolute;left:18px;right:18px;top:29px;
height:2px;border-radius:2px;background:var(--dim);transform:rotate(45deg)}
.deadmark:after{transform:rotate(-45deg)}
h1{margin:0;font-size:1.4rem;line-height:1.15;letter-spacing:-.02em}
p{margin:8px 0 0;color:var(--dim)}
@media(prefers-reduced-motion:reduce){.card{animation:none}}
"""

_ICONS = (
    "<svg width=0 height=0 style='position:absolute' aria-hidden='true'>"
    "<symbol id=i-p viewBox='0 0 24 24'><path d='M6 3l14 9-14 9z' fill='currentColor'/></symbol>"
    "<symbol id=i-z viewBox='0 0 24 24'><rect x='6' y='4' width='4' height='16' rx='1' fill='currentColor'/>"
    "<rect x='14' y='4' width='4' height='16' rx='1' fill='currentColor'/></symbol>"
    "<symbol id=i-v viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2'"
    " stroke-linecap='round'><path d='M11 5 6 9H2v6h4l5 4z' fill='currentColor' stroke='none'/>"
    "<path d='M15.5 8.5a5 5 0 0 1 0 7M19 5a10 10 0 0 1 0 14'/></symbol>"
    "<symbol id=i-m viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2'"
    " stroke-linecap='round'><path d='M11 5 6 9H2v6h4l5 4z' fill='currentColor' stroke='none'/>"
    "<path d='m22 9-6 6m0-6 6 6'/></symbol>"
    "<symbol id=i-g viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2'"
    " stroke-linecap='round'><path d='m12 14 4-4M3.3 19a10 10 0 1 1 17.4 0'/></symbol>"
    "<symbol id=i-d viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2'"
    " stroke-linecap='round' stroke-linejoin='round'><path d='M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4'/>"
    "<path d='m7 10 5 5 5-5M12 15V3'/></symbol>"
    "<symbol id=i-c viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2.4'"
    " stroke-linecap='round' stroke-linejoin='round'><path d='M20 6 9 17l-5-5'/></symbol>"
    "</svg>"
)

_SCRIPT = """
(function(){
var d=document,$=function(i){return d.getElementById(i)},a=$('a'),b=$('play'),sk=$('seek'),
cu=$('cur'),du=$('dur'),mu=$('mute'),vo=$('vol'),nb=$('norm'),nl=$('nl'),me=$('menu'),
dl=$('dl'),to=$('toast'),tt=$('tt'),rt=$('retry'),
F=window.NzFormats,q='',skip={},from=0,rdy='',
src=a.getAttribute('data-src'),total=+a.getAttribute('data-duration')||0,
gv=a.getAttribute('data-gain'),gain=gv===null||gv===''?null:+gv,N=__NORM__,
P='neezer.public.',started=false,off=0,pend=0,drag=false,ctx=null,ng=null,vg=null,
AC=window.AudioContext||window.webkitAudioContext,ms=navigator.mediaSession,tmr=0,pos=0;
function get(k,f){try{var v=localStorage.getItem(P+k);return v===null?f:v}catch(e){return f}}
function put(k,v){try{localStorage.setItem(P+k,String(v))}catch(e){}}
var level=get('norm',N.def),vol=+get('volume',1),muted=get('muted','0')==='1';
if(!(level in N.o))level=N.def;if(!(vol>=0&&vol<=1))vol=1;
function fmt(s){s=Math.max(0,Math.floor(s||0));var m=Math.floor(s/60),x=s%60,h=Math.floor(m/60);
return h?h+':'+(m%60<10?'0':'')+m%60+':'+(x<10?'0':'')+x:m+':'+(x<10?'0':'')+x}
function fill(el){el.style.setProperty('--p',(el.value-el.min)/(el.max-el.min)*100+'%')}
function ndb(){if(level==='off'||gain===null||!isFinite(gain))return 0;
return Math.max(N.min,Math.min(N.max,-(gain+N.ref)+N.o[level]))}
function apply(snap){var n=Math.pow(10,ndb()/20),v=muted?0:vol;
if(ctx){var t=ctx.currentTime;if(snap){ng.gain.value=n;vg.gain.value=v}else{
ng.gain.setTargetAtTime(n,t,.01);vg.gain.setTargetAtTime(v,t,.01)}a.volume=1}
else{try{a.volume=Math.min(1,v*n)}catch(e){}}
mu.setAttribute('data-m',muted||!vol?'1':'0');mu.setAttribute('aria-label',muted?'Rétablir le son':'Couper le son');
vo.value=Math.round((muted?0:vol)*100);fill(vo);nl.textContent=N.l[level];
nb.setAttribute('aria-label','Normalisation : '+N.l[level]);
var it=me.querySelectorAll('button');for(var i=0;i<it.length;i++)
it[i].setAttribute('aria-checked',it[i].getAttribute('data-l')===level?'true':'false')}
function graph(){if(ctx||!AC)return;try{var c=new AC(),s=c.createMediaElementSource(a),
g1=c.createGain(),g2=c.createGain(),l=c.createDynamicsCompressor();
l.threshold.value=0;l.knee.value=0;l.ratio.value=20;l.attack.value=.002;l.release.value=.06;
s.connect(g1);g1.connect(g2);g2.connect(l);l.connect(c.destination);ctx=c;ng=g1;vg=g2;apply(true)}
catch(e){ctx=null}}
function wake(){if(ctx&&ctx.state!=='running'){try{ctx.resume()}catch(e){}}}
function now(){return started?off+(a.currentTime||0):pend}
function paint(){var t=now();if(!drag){cu.textContent=fmt(t);
sk.value=total?Math.min(1000,Math.round(1000*t/total)):0;fill(sk)}
if(ms&&ms.setPositionState&&total&&Date.now()-pos>900){pos=Date.now();
try{ms.setPositionState({duration:total,position:Math.min(t,total),playbackRate:1})}catch(e){}}}
function busy(on){b.classList.toggle('busy',!!on)}
function state(){var on=started&&!a.paused;b.setAttribute('data-s',on?'on':'off');
b.setAttribute('aria-label',on?'Mettre en pause':'Lire');if(ms)ms.playbackState=on?'playing':'paused'}
function say(text,retry){clearTimeout(tmr);tt.textContent=text;rt.hidden=!retry;to.classList.add('on');
if(!retry)tmr=setTimeout(hush,4200)}
function hush(){to.classList.remove('on')}
function why(r){var s=r.status,w=+r.headers.get('Retry-After')||0;
if(s===404)return['Ce lien n’est plus valide.',0];
if(s===403)return['Le téléchargement est désactivé sur ce serveur.',0];
if(s===409)return['Ce titre n’est plus sur le serveur.',0];
if(s===429)return['Trop de demandes depuis cette connexion. Réessayez dans '+Math.max(1,Math.ceil(w/60))+' min.',1];
if(s===503)return['Le serveur est occupé. Réessayez dans un instant.',1];
if(r.ok)return['Ce navigateur ne sait pas lire ce titre. Téléchargez-le pour l’écouter.',0];
return['Lecture impossible pour l’instant.',1]}
function ask(url,then){if(!window.fetch){then(['Lecture impossible pour l’instant.',1]);return}
fetch(url,{method:'HEAD',cache:'no-store'}).then(function(r){then(r.ok?null:why(r),r)},
function(){then(['Pas de connexion au serveur.',1])})}
function fail(){if(!started)return;busy(false);started=false;pend=now();state();
ask(a.currentSrc||src,function(w,r){if(!w&&r&&F){started=true;other(pend);return}if(!w)w=r?why(r):['Lecture impossible pour l’instant.',1];say(w[0],w[1])})}
function best(){if(!F)return'';var f=F.pick('FLAC',skip);return f==='FLAC'?f:F.pick('OPUS_128',skip)||''}
function prep(f,then){var x=new XMLHttpRequest();x.open('GET',src+'?q='+f+'&ready=1');
x.onload=x.onerror=function(){var r='';try{r=JSON.parse(x.responseText).ready}catch(e){}
if(r==='ready')rdy=f;then(r)};x.send()}
function wait(f,at,n){prep(f,function(r){if(!started||q!==f)return;if(r==='ready'){use(f,at);play()}
else if(r==='failed'||n>90)other(at);else setTimeout(function(){wait(f,at,n+1)},1000)})}
function use(f,at){off=0;from=at>.5?at:0;a.src=src+'?q='+f;a.load()}
function other(at){if(F)F.failed(q);skip[F?F.kind(q):'']=1;if(F&&best()){load(at);play();return true}
busy(false);started=false;state();say('Ce navigateur ne sait pas lire ce titre. Téléchargez-le pour l’écouter.',0)}
function load(at){started=true;q=best();if(F&&F.whole(q)&&rdy!==q){off=at;a.removeAttribute('src');wait(q,at,0);return}
if(q==='FLAC'||(F&&F.whole(q))){use(q,at);return}
off=at>.5?at:0;a.src=src+(off?'?start='+off.toFixed(2):'');a.load()}
function toggle(){if(!src)return;graph();wake();if(started&&!a.paused){a.pause();return}
hush();if(!started)load(pend);play()}
function play(){busy(true);if(!a.getAttribute('src'))return;var p=a.play();if(p&&p.catch)p.catch(function(e){
if(e&&e.name==='NotAllowedError'){busy(false);state()}})}
function seekable(r){var s=isFinite(a.duration)?a.seekable:a.buffered;for(var i=0;i<s.length;i++)if(s.start(i)<=r&&r<=s.end(i))return true;return false}
function seek(T){T=Math.max(0,total?Math.min(T,total-.25):T);if(!started){pend=T;paint();return}
var r=T-off,go=!a.paused;if(r>=0&&seekable(r))a.currentTime=r;else{load(T);if(go){busy(true);a.play().catch(function(){})}}paint()}
b.addEventListener('click',toggle);
a.addEventListener('playing',function(){busy(false);state()});
a.addEventListener('play',function(){wake();state()});
a.addEventListener('pause',function(){busy(false);state()});
a.addEventListener('waiting',function(){busy(true)});
a.addEventListener('timeupdate',function(){if(F&&a.currentTime>1)F.played(q||'OPUS');paint()});
a.addEventListener('loadedmetadata',function(){if(from){try{a.currentTime=from}catch(e){}from=0}});
a.addEventListener('ended',function(){started=false;pend=0;off=0;busy(false);state();paint()});
a.addEventListener('error',fail);
sk.addEventListener('input',function(){drag=true;fill(sk);cu.textContent=fmt(sk.value*total/1000)});
sk.addEventListener('change',function(){drag=false;seek(sk.value*total/1000)});
vo.addEventListener('input',function(){vol=vo.value/100;muted=false;apply()});
vo.addEventListener('change',function(){put('volume',vol);put('muted',0)});
mu.addEventListener('click',function(){if(!vol){vol=.5;muted=false}else muted=!muted;
apply();put('muted',muted?1:0);put('volume',vol)});
function menu(open){me.classList.toggle('open',open);nb.setAttribute('aria-expanded',open?'true':'false');
if(open){var c=me.querySelector('[aria-checked=true]');if(c)c.focus()}}
nb.addEventListener('click',function(e){e.stopPropagation();menu(!me.classList.contains('open'))});
me.addEventListener('click',function(e){var t=e.target.closest('button');if(!t)return;
level=t.getAttribute('data-l');put('norm',level);apply();menu(false);nb.focus()});
d.addEventListener('click',function(e){if(!me.contains(e.target))menu(false)});
me.addEventListener('keydown',function(e){var it=[].slice.call(me.querySelectorAll('button')),
i=it.indexOf(d.activeElement);if(e.key==='ArrowDown'||e.key==='ArrowUp'){e.preventDefault();
it[(i+(e.key==='ArrowDown'?1:it.length-1))%it.length].focus()}});
rt.addEventListener('click',function(){hush();toggle()});
if(dl)dl.addEventListener('click',function(e){if(dl.getAttribute('data-go')){dl.removeAttribute('data-go');return}
e.preventDefault();dl.classList.add('busy');ask(dl.href,function(w){dl.classList.remove('busy');
if(w){say(w[0],0);return}dl.setAttribute('data-go','1');dl.click();dl.classList.add('done');
setTimeout(function(){dl.classList.remove('done')},2600)})});
d.addEventListener('keydown',function(e){if(e.ctrlKey||e.metaKey||e.altKey)return;
var g=e.target.tagName,k=e.key,rng=g==='INPUT';
if(k==='Escape'){menu(false);return}
if((k===' '||k==='k')&&g!=='BUTTON'&&g!=='A'){e.preventDefault();toggle()}
else if(!rng&&(k==='ArrowLeft'||k==='ArrowRight')&&!me.classList.contains('open')){e.preventDefault();seek(now()+(k==='ArrowLeft'?-5:5))}
else if(!rng&&(k==='ArrowUp'||k==='ArrowDown')&&!me.classList.contains('open')){e.preventDefault();
vol=Math.max(0,Math.min(1,Math.round(vol*20+(k==='ArrowUp'?1:-1))/20));muted=false;apply();put('volume',vol)}
else if(k==='m'){mu.click()}});
d.addEventListener('visibilitychange',function(){if(!d.hidden&&started&&!a.paused)wake()});
if(ms){try{ms.metadata=new MediaMetadata({title:a.getAttribute('data-title')||'',
artist:a.getAttribute('data-artist')||'',album:a.getAttribute('data-album')||'',
artwork:a.getAttribute('data-cover')?[{src:a.getAttribute('data-cover'),sizes:'400x400',type:'image/jpeg'}]:[]})}catch(e){}
var H={play:toggle,pause:toggle,seekto:function(e){seek(e.seekTime)},
seekbackward:function(e){seek(now()-(e.seekOffset||10))},seekforward:function(e){seek(now()+(e.seekOffset||10))}};
for(var h in H){try{ms.setActionHandler(h,H[h])}catch(e){}}}
apply(true);paint();
if(F&&src){F.init(a);window.addEventListener('load',function(){setTimeout(function(){
if(F.mayMeasure())F.measure(src.replace(/[/]track[/].*$/,'/probe'));
var f=F.pick('OPUS_128',{});if(F.whole(f))prep(f,function(){})},300)})}
})();
"""


def _norm_json():
    """The loudness model, as the literal the page's script reads."""
    import json

    return json.dumps(
        {
            "ref": RG_REFERENCE,
            "o": NORM_OFFSET,
            "min": GAIN_MIN_DB,
            "max": GAIN_MAX_DB,
            "def": NORM_DEFAULT,
            "l": NORM_LABELS,
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


# One line each: every line of the sheet and of the script ends where a join
# is safe (a declaration's ``;``/``}``, a list's ``,``), so the page is not
# paying for its own indentation.
_STYLE = _STYLE.replace("\n", "")
_DEAD_STYLE = _DEAD_STYLE.replace("\n", "")
_SCRIPT = _SCRIPT.replace("\n", "").replace("__NORM__", _norm_json())


_ART = string.Template(
    "<img src='$src' alt='' width='$w' height='$h' decoding='async' fetchpriority='high'>"
)
_GROOVE = "<span class=groove aria-hidden='true'></span>"
_ARTIST_LINE = string.Template("<p class=who>$artist</p>")
_ALBUM_LINE = string.Template("<p class=alb>$album</p>")
_EMBED_TITLE = string.Template("<a href='$href' target=_blank rel=noopener>$title</a>")
_IMAGE_TAGS = string.Template(
    "<meta property='og:image' content='$src'>"
    "<meta property='og:image:secure_url' content='$src'>"
    "<meta property='og:image:type' content='image/jpeg'>"
    "<meta property='og:image:width' content='$w'>"
    "<meta property='og:image:height' content='$w'>"
    "<meta property='og:image:alt' content='Pochette du titre'>"
)
_TWITTER_IMAGE = string.Template("<meta name='twitter:image' content='$src'>")
_AUDIO_TAGS = string.Template(
    "<meta property='og:audio' content='$src'>"
    "<meta property='og:audio:type' content='audio/ogg'>"
    "<meta property='og:audio:secure_url' content='$src'>"
)
_BACKGROUND = string.Template(
    "<div class=bg aria-hidden='true'><i style=\"background-image:url('$src')\"></i></div>"
)
_NO_STREAM = (
    "<div class=gone><span class=deadmark></span>"
    "<h1>Ce titre n’est pas disponible pour l’instant.</h1></div>"
)
_DOWNLOAD = string.Template(
    "<a id=dl class='chip dl' href='$href' download aria-label='Télécharger'>"
    "<svg class=dn><use href='#i-d'/></svg><svg class=ok><use href='#i-c'/></svg>"
    "<span>Télécharger</span></a>"
)
_LEVEL_ITEM = string.Template(
    "<button type=button role=menuitemradio data-l='$level' aria-checked='$checked'>"
    "$label<svg><use href='#i-c'/></svg></button>"
)

# The card: every value it shows is a ``$name`` filled by ``_render``, and the
# markup itself carries no value. Newlines are kept out of it — a test asserts
# the exact byte budget and the page stays one cheap response.
_BODY = string.Template(
    "<div class=art>$art</div>"
    "<div class=side>"
    "<span class=brand><span class=disc></span>Neezer</span>"
    "<h1>$title</h1>$artist$album"
    "<div class=row1>"
    "<button id=play class=play type=button aria-label='Lire' data-s=off>"
    "<svg class=ip aria-hidden='true'><use href='#i-p'/></svg>"
    "<svg class=pz aria-hidden='true'><use href='#i-z'/></svg></button>"
    "<div class=seekw>"
    "<input id=seek type=range min=0 max=1000 step=1 value=0 aria-label='Position'>"
    "<div class=times><span id=cur>0:00</span><span id=dur>$duration</span></div>"
    "</div></div>"
    "<div class=row2>"
    "<button id=mute class=ib type=button aria-label='Couper le son' data-m=0>"
    "<svg class=vn aria-hidden='true'><use href='#i-v'/></svg>"
    "<svg class=vo aria-hidden='true'><use href='#i-m'/></svg></button>"
    "<input id=vol type=range min=0 max=100 step=1 value=100 aria-label='Volume'>"
    "<div class=lvl>"
    "<button id=norm class=chip type=button aria-haspopup=menu aria-expanded=false"
    " aria-controls=menu aria-label='Normalisation : $level_label'>"
    "<svg aria-hidden='true'><use href='#i-g'/></svg><span id=nl>$level_label</span></button>"
    "<div id=menu class=menu role=menu aria-label='Normalisation'>"
    "<p class=mh aria-hidden='true'>Normalisation</p>$levels</div>"
    "</div>"
    "$download"
    "</div></div>"
    "<div id=toast class=toast role=status aria-live=polite><span id=tt></span>"
    "<button id=retry type=button hidden>Réessayer</button></div>"
    "<audio id=a preload=none data-src='$stream' data-duration='$seconds' data-gain='$gain'"
    " data-title='$title' data-artist='$artist_name' data-album='$album_name'"
    " data-cover='$cover'></audio>"
)


def _gain_value(track):
    """``Track.gain`` as the page's attribute: the loudness in dB, or an empty
    string when it was never measured (the page then normalises nothing)."""
    try:
        value = float(track.gain)
    except (TypeError, ValueError):
        return ""
    import math

    return f"{value:.2f}" if math.isfinite(value) else ""


def _page_body(track, share, embed=False):
    from .share import public_download_enabled

    token = token_for(share.id)
    base = f"{request.script_root.rstrip('/')}/api/shared/track/{token}"
    cover = f"{base}/cover?w={PAGE_COVER_WIDTH}"
    title = _track_title(track)
    artist = _artist_name(track)
    album = _album_name(track)
    has_cover = _cover_available(track)
    art = (
        _render(_ART, src=cover, w=PAGE_COVER_WIDTH, h=PAGE_COVER_WIDTH)
        if has_cover
        else _GROOVE
    )
    label = NORM_LABELS[NORM_DEFAULT]
    levels = _Markup(
        "".join(
            _render(
                _LEVEL_ITEM,
                level=level,
                checked="true" if level == NORM_DEFAULT else "false",
                label=NORM_LABELS[level],
            )
            for level in NORM_OFFSET
        )
    )
    download = (
        _render(_DOWNLOAD, href=f"{base}/download")
        if (not embed and public_download_enabled())
        else ""
    )
    shown_title = (
        _render(_EMBED_TITLE, href=_share_path(share.id), title=title) if embed else title
    )
    return _render(
        _BODY,
        art=art,
        title=shown_title,
        artist=_render(_ARTIST_LINE, artist=artist) if artist else "",
        album=_render(_ALBUM_LINE, album=album) if album else "",
        duration=_mmss(track.duration),
        stream=f"{base}/stream",
        seconds=int(track.duration or 0),
        gain=_gain_value(track),
        level_label=label,
        levels=levels,
        download=download,
        artist_name=artist,
        album_name=album,
        cover=cover if has_cover else "",
    )


# -- the sleeve's colours (lib/coverpalette.js#analyse, lib/color.js) -------------

_PALETTE_SIZE = 64
_ALPHA_MIN = 200
LEVEL_LOW, LEVEL_HIGH, LEVEL_MIN, LEVEL_MAX = 64, 120, 0.65, 1.5


def _level_factor(rgb):
    """``lib/color.js#levelFactor``: a white sleeve is pulled down so the ground
    never becomes a wash, a black one lifted so it is not a hole."""
    lum = 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]
    if not lum > 0:
        return LEVEL_MAX
    if lum < LEVEL_LOW:
        return min(LEVEL_MAX, max(1.0, LEVEL_LOW / lum))
    if lum > LEVEL_HIGH:
        return min(1.0, max(LEVEL_MIN, LEVEL_HIGH / lum))
    return 1.0


def analyse_palette(pixels):
    """``lib/coverpalette.js#analyse``'s ``dominant`` and ``average`` for an
    iterable of (r, g, b) pixels: the 4-bit histogram's most present bucket
    (its own mean, so the quantisation groups and never decides the colour),
    and the mean of every pixel. None for an empty image."""
    hist = {}
    tr = tg = tb = n = 0
    for px in pixels:
        if len(px) > 3 and px[3] < _ALPHA_MIN:
            continue
        r, g, b = px[0], px[1], px[2]
        tr += r
        tg += g
        tb += b
        n += 1
        key = ((r >> 4) << 8) | ((g >> 4) << 4) | (b >> 4)
        acc = hist.get(key)
        if acc is None:
            hist[key] = [r, g, b, 1]
        else:
            acc[0] += r
            acc[1] += g
            acc[2] += b
            acc[3] += 1
    if not n:
        return None
    best = max(hist.values(), key=lambda acc: acc[3])
    dominant = tuple(round(best[i] / best[3]) for i in range(3))
    average = (round(tr / n), round(tg / n), round(tb / n))
    return {"dominant": dominant, "average": average, "level": _level_factor(average)}


def _palette_style(track):
    """The ground's two inputs as inline CSS custom properties — the sleeve's
    dominant colour (``--tint``) and its level (``--lvl``) — computed once per
    track from the page's own cover and cached, or "" with no art."""
    if not _cover_available(track):
        return ""
    cache = current_app.cache
    key = f"trackshare-palette-{track.id}"
    if cache.has(key):
        try:
            return cache.get_value(key).decode()
        except Exception:  # an unreadable entry is recomputed below
            logger.debug("palette cache entry unreadable for %s", track.id, exc_info=True)
    path = _cover_path(track, PAGE_COVER_WIDTH)
    if not path:
        return ""
    try:
        from PIL import Image

        with Image.open(path) as image:
            small = image.convert("RGB").resize((_PALETTE_SIZE, _PALETTE_SIZE), Image.BILINEAR)
            pixels = getattr(small, "get_flattened_data", None) or small.getdata
            found = analyse_palette(pixels())
    except Exception:
        logger.debug("share: palette failed for %s", track.id, exc_info=True)
        return ""
    if not found:
        return ""
    r, g, b = found["dominant"]
    style = f"--tint:rgba({r},{g},{b},.55);--lvl:{found['level']:.2f}"
    cache.set(key, style.encode())
    return style


def track_page(token):
    """The public page: ``(response, status)``. A malformed, forged, revoked or
    expired token gets the SAME calm page and status — no oracle."""
    share = _public_share(token)
    if share is None:
        resp = make_response(_render(_DEAD_PAGE, style=_Markup(_DEAD_STYLE)))
        resp.headers["Content-Type"] = "text/html; charset=utf-8"
        return _public_headers(resp, nonce=None, embed=False), 404

    allowed, retry = _page_limiter.allow(f"{share.id}:{request.remote_addr or ''}")
    if not allowed:
        resp = make_response(_render(_DEAD_PAGE, style=_Markup(_DEAD_STYLE)))
        resp.status_code = 429
        resp.headers["Retry-After"] = str(retry)
        resp.headers["Content-Type"] = "text/html; charset=utf-8"
        return _public_headers(resp, nonce=None, embed=False), 429

    track = _public_track(share)
    if track is None:
        resp = make_response(_render(_DEAD_PAGE, style=_Markup(_DEAD_STYLE)))
        resp.headers["Content-Type"] = "text/html; charset=utf-8"
        return _public_headers(resp, nonce=None, embed=False), 404

    embed = request.args.get("embed") == "1"
    nonce = secrets.token_urlsafe(18)
    page_url = _absolute(_share_path(share.id))
    embed_url = page_url + "?embed=1"
    title = _track_title(track)
    artist = _artist_name(track)
    og_title = f"{title} — {artist}" if artist else title
    desc = (
        f"Écoutez « {title} » de {artist} dans le navigateur, sans compte."
        if artist
        else f"Écoutez « {title} » dans le navigateur, sans compte."
    )
    token_url = token_for(share.id)
    cover = _absolute(
        f"{request.script_root.rstrip('/')}/api/shared/track/{token_url}/cover"
        f"?w={OG_COVER_WIDTH}"
    )
    has_cover = _cover_available(track)
    image_tags = ""
    twitter_image = ""
    if has_cover:
        image_tags = _render(_IMAGE_TAGS, src=cover, w=OG_COVER_WIDTH)
        twitter_image = _render(_TWITTER_IMAGE, src=cover)
    stream_url = _absolute(
        f"{request.script_root.rstrip('/')}/api/shared/track/{token_url}/stream"
    )
    streamable = bool(track.path and os.path.isfile(track.path))
    audio_tags = _render(_AUDIO_TAGS, src=stream_url) if streamable else ""
    oembed_url = _absolute(f"{request.script_root.rstrip('/')}/api/oembed") + "?url=" + quote(page_url, safe="")
    # The ground is the page's OWN cover (the same URL as the art: one image
    # request), not the 640 px preview card.
    page_cover = (
        f"{request.script_root.rstrip('/')}/api/shared/track/{token_url}/cover"
        f"?w={PAGE_COVER_WIDTH}"
    )
    background = _render(_BACKGROUND, src=page_cover) if has_cover else ""
    if not streamable:
        body_class = "dead"
    else:
        body_class = "embed" if embed else ("hasart" if has_cover else "")
    body = _page_body(track, share, embed=embed) if streamable else _Markup(_NO_STREAM)
    palette = _palette_style(track) if has_cover else ""
    page = _render(
        _PAGE,
        page_title=f"{og_title} · Neezer",
        desc=desc,
        page_url=page_url,
        og_title=og_title,
        image_tags=image_tags,
        duration_s=int(track.duration or 0),
        audio_tags=audio_tags,
        twitter_image=twitter_image,
        embed_url=embed_url,
        oembed_url=oembed_url,
        style=_Markup(_STYLE),
        body_class=body_class,
        palette=palette,
        background=background,
        body=body,
        icons=_Markup(_ICONS if streamable else ""),
        nonce=nonce,
        formats=f"{request.script_root.rstrip('/')}/app/screen/formats.js",
        script=_Markup(_SCRIPT),
    )
    _touch_used(share)
    resp = make_response(page)
    resp.headers["Content-Type"] = "text/html; charset=utf-8"
    return _public_headers(resp, nonce=nonce, embed=embed), 200


def _public_headers(resp, *, nonce, embed):
    resp.headers["Cache-Control"] = "no-store"
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    resp.headers["Referrer-Policy"] = "no-referrer"
    # The same strict policy for every public page: no third-party resource,
    # no inline script without THIS response's nonce, no framing except the
    # compact player an oEmbed consumer embeds.
    script = f"script-src 'nonce-{nonce}'" if nonce else "script-src 'none'"
    frame = "frame-ancestors *" if embed else "frame-ancestors 'none'"
    resp.headers["Content-Security-Policy"] = (
        "default-src 'none'; "
        f"{script}; "
        "style-src 'unsafe-inline'; "
        "img-src 'self' data:; "
        "media-src 'self'; "
        # 'self' only: the page asks its own stream/download routes WHY a play
        # or a download failed (a HEAD), never another origin.
        "connect-src 'self'; "
        "object-src 'none'; "
        "base-uri 'none'; "
        "form-action 'none'; "
        f"{frame}"
    )
    # The compact player is the ONE page an oEmbed consumer may frame; the full
    # page keeps the app's SAMEORIGIN. Modern browsers read frame-ancestors, and
    # the legacy header is set to match for the ones that do not.
    resp.headers["X-Frame-Options"] = "ALLOWALL" if embed else "SAMEORIGIN"
    return resp
