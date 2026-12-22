# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The web side of the YouTube fallback (see ``deezer/youtube.py``).

``/youtube/search`` is the search screen's YouTube results (``wide=1``: its
« Chercher plus largement » button, videos too), ``/youtube/video`` turns a
pasted or shared YouTube link into its one track; a hit comes back shaped
like any track, with the UUID its row WILL have, so the player, the queue, the
favourites and the playlists take it unchanged. Nothing is created until one of
those touches it (``materialize``), and nothing is downloaded until it is
PLAYED (``stream_cold``).
"""

from __future__ import annotations

import logging
import os
import uuid

from flask import current_app, has_request_context, jsonify, request, send_file

from .. import access, linkimport
from ..db import Album, Artist, Meta, Track
from ..deezer import youtube as yt
from ..ratelimit import WindowLimiter
from ..numparse import read_int
from . import _json_object, admin_required, login_required, webapi

logger = logging.getLogger(__name__)

# One account's searches: each new query is an outbound call on the server's
# own address, the one YouTube rate-limits (and then holds for everybody).
SEARCH_PER_MINUTE = 60
MAX_QUERY = 200
_search_limiter = WindowLimiter(SEARCH_PER_MINUTE, 60)

ENABLED_KEY = "yt.enabled"
NO_RETRY_HEADER = "X-NS-Error"
YOUTUBE_UNREACHABLE = "youtube-unreachable"
YOUTUBE_DISABLED = "youtube-disabled"
YOUTUBE_DENIED = "youtube-denied"

# A client asking for less than the file holds gets a transcode; asking for
# about what it holds (128 of a 131 kbit/s file) gets the file itself. Within
# this margin a re-encode costs quality and buys nothing.
TRANSCODE_MARGIN = 16


def enabled() -> bool:
    """Installed, and not switched off by the admin (on by default)."""
    if not yt.installed():
        return False
    row = Meta.get_or_none(Meta.key == ENABLED_KEY)
    return row is None or row.value != "0"


def _archive_dir():
    return (current_app.config.get("DEEZER") or {}).get("archive_dir")


def _store():
    return getattr(current_app, "cache", None)


def _refusal(code: str, message: str, status: int = 503):
    resp = jsonify({"error": message, "code": code})
    resp.status_code = status
    resp.headers[NO_RETRY_HEADER] = code
    held, left, _why = yt.held()
    if held:
        resp.headers["Retry-After"] = str(max(1, left))
    return resp


def _disabled():
    return _refusal(YOUTUBE_DISABLED, "YouTube est désactivé sur ce serveur")


def allowed(feature) -> bool:
    """May the person behind this request use YouTube for ``feature`` (plan
    multi-provider §15)? Outside a request nobody is asking."""
    if not has_request_context():
        return True
    user = getattr(request, "webuser", None) or getattr(request, "user", None)
    return user is None or access.can(user, "youtube", feature)


def _denied():
    return _refusal(YOUTUBE_DENIED, "Vous n'avez pas accès à YouTube sur ce serveur", 403)


def _unreachable():
    return _refusal(YOUTUBE_UNREACHABLE, "YouTube est injoignable")


def play_cause(video_id):
    """Why a first play of this video would be refused right now, without
    asking YouTube: ``(code, retry_in)`` with the code the stream refuses with
    (``X-NS-Error``), or None when nothing stands in the way.

    The probe hands it to the web player, whose <audio> element cannot read a
    header: it then says the cause at once instead of reloading a stream that
    answers the same refusal four times and ends on « Titre indisponible »."""
    if not enabled():
        return YOUTUBE_DISABLED, 0
    if not allowed("stream"):
        return YOUTUBE_DENIED, 0
    held, left, _why = yt.held()
    if held:
        return YOUTUBE_UNREACHABLE, left
    left = yt.failed_recently(video_id)
    if left:
        return YOUTUBE_UNREACHABLE, left
    return None


# -- hits <-> tracks ---------------------------------------------------------------


def hit_track(hit: dict) -> dict:
    """A search hit in the API's track shape, under its future row id.

    Its artists and album carry no id: there is no page to open for them
    (the same answer ``_youtube_fields`` gives for a row)."""
    tid = str(yt.track_uuid(hit["video_id"]))
    artists = [
        {"deezer_id": "", "name": a["name"], "role": "Main"}
        for a in hit.get("artists") or []
    ] or [{"deezer_id": "", "name": "[unknown]", "role": "Main"}]
    return {
        "deezer_id": tid,
        "local": True,
        "source": "youtube",
        "youtube_id": hit["video_id"],
        "bitrate": 0,
        "title": hit["title"],
        "duration": hit.get("duration") or 0,
        "explicit": bool(hit.get("explicit")),
        "unavailable": False,
        "gain": None,
        "artist": {"deezer_id": artists[0]["deezer_id"], "name": artists[0]["name"]},
        "artists": artists,
        "display_artist": yt.display_artist(hit),
        "album": {
            "deezer_id": "",
            "title": hit.get("album") or hit["title"],
            "cover": "/api/cover/" + tid,
        },
    }


def hits_as_tracks(hits: list) -> list:
    """Hits, with a row's own answer wherever the row already exists (it may be
    archived — then it carries its real bitrate — or known to be dead)."""
    from . import _local_track

    if not hits:
        return []
    by_id = {
        str(t.id): t
        for t in Track.select(Track, Album, Artist)
        .join(Album)
        .switch(Track)
        .join(Artist)
        .where(Track.id << [yt.track_uuid(h["video_id"]) for h in hits])
    }
    out = []
    for h in hits:
        row = by_id.get(str(yt.track_uuid(h["video_id"])))
        out.append(_local_track(row) if row is not None else hit_track(h))
    return out


def known_hit(track_id) -> bool:
    """Whether this id is a YouTube search hit we still remember (no row is
    made, nobody is asked): a title, only not archived yet."""
    try:
        tid = uuid.UUID(str(track_id))
    except (ValueError, AttributeError):
        return False
    return yt.recall(tid, _store()) is not None


def materialize(track_id) -> Track | None:
    """The row behind a YouTube hit's id, created from what the search said.

    No YouTube request: an id whose hit we no longer remember is simply
    unknown (searching again brings it back)."""
    try:
        tid = uuid.UUID(str(track_id))
    except (ValueError, AttributeError):
        return None
    row = Track.get_or_none(Track.id == tid)
    if row is not None:
        return row
    if not enabled():
        return None
    archive_dir = _archive_dir()
    if not archive_dir:
        return None
    hit = yt.recall(tid, _store())
    if hit is None:
        return None
    try:
        return yt.upsert_track(hit, archive_dir)
    except Exception:
        logger.warning("Could not create the row for YouTube %s", hit["video_id"], exc_info=True)
        return None


def search_tracks(query: str, limit: int = yt.SEARCH_LIMIT) -> list:
    """For other routes (replacement candidates): hits as tracks, [] on any
    failure — a fallback that fails must not take the rest of the answer down."""
    if not enabled() or not allowed("search"):
        return []
    try:
        return hits_as_tracks(yt.search(query, limit, _store()))
    except yt.YoutubeError:
        logger.info("YouTube search failed for %r", _loggable(query), exc_info=True)
        return []


# -- routes ----------------------------------------------------------------------------


@webapi.route("/youtube/status")
@login_required
def youtube_status():
    held, left, why = yt.held()
    row = Meta.get_or_none(Meta.key == ENABLED_KEY)
    return jsonify(
        {
            "installed": yt.installed(),
            "enabled": enabled(),
            "switched_off": row is not None and row.value == "0",
            "archive": bool(_archive_dir()),
            "held": held,
            "retry_in": left,
            "reason": why or None,
            "allowed": {f: allowed(f) for f in ("search", "stream")},
        }
    )


@webapi.route("/youtube/settings", methods=["PUT"])
@login_required
@admin_required
def youtube_settings():
    data = _json_object()
    if not isinstance(data.get("enabled"), bool):
        return jsonify({"error": "enabled must be a boolean"}), 400
    value = "1" if data["enabled"] else "0"
    row = Meta.get_or_none(Meta.key == ENABLED_KEY)
    if row is None:
        Meta.create(key=ENABLED_KEY, value=value)
    elif row.value != value:
        row.value = value
        row.save()
    return youtube_status()


def _too_many(retry_in):
    resp = jsonify({"error": "Trop de recherches. Réessayez dans un instant."})
    resp.status_code = 429
    resp.headers["Retry-After"] = str(max(1, int(retry_in)))
    return resp


def _flag(name) -> bool:
    return (request.args.get(name) or "").strip().lower() in ("1", "true", "yes")


@webapi.route("/youtube/search")
@login_required
def youtube_search():
    query = (request.args.get("q") or "").strip()
    wide = _flag("wide")
    if not query:
        return jsonify({"tracks": [], "wide": True} if wide else {"tracks": []})
    if not enabled():
        return _disabled()
    if not allowed("search"):
        return _denied()
    if len(query) > MAX_QUERY:
        return jsonify({"error": "La recherche est trop longue."}), 400
    if linkimport.parse_page(query) is not None:
        # Another service's link: a URL's letters match no video. A title's own
        # words do; the rest is /api/search's to answer (pastedlink).
        from . import pastedlink

        try:
            query = pastedlink.words(query, request.webuser)
        except pastedlink.TooMany as exc:
            return _too_many(exc.retry_in)
        if not query:
            return jsonify({"tracks": [], "wide": True} if wide else {"tracks": []})
        query = query[:MAX_QUERY]
    ok, retry_in = _search_limiter.allow(str(request.webuser.id))
    if not ok:
        return _too_many(retry_in)
    try:
        limit = read_int(request.args.get("limit", yt.SEARCH_LIMIT), 1, yt.SEARCH_LIMIT)
    except (TypeError, ValueError):
        limit = yt.SEARCH_LIMIT
    try:
        hits = yt.search(query, limit, _store(), wide=wide)
    except yt.YoutubeError:
        logger.info("YouTube search failed for %r (wide: %s)", _loggable(query), wide, exc_info=True)
        return _unreachable()
    if wide:
        return jsonify({"tracks": hits_as_tracks(hits), "wide": True})
    return jsonify({"tracks": hits_as_tracks(hits)})


def _loggable(text) -> str:
    """What a person typed, safe in one log line: no line break can forge an
    entry, and a long query is cut."""
    return str(text).replace("\r", " ").replace("\n", " ")[:200]


NOT_A_VIDEO = "not-a-youtube-video"
VIDEO_GONE = "youtube-video-gone"


@webapi.route("/youtube/video")
@login_required
def youtube_video():
    """A YouTube link (or an 11-character id) as the one track it plays.

    Free when the video is already a row or a remembered hit; otherwise ONE
    metadata request (``yt.video_hit``), remembered like a search's hit, so
    playing, starring or adding it costs nothing more. Only the audio is ever
    fetched, on the first play — a clip's picture is dropped."""
    link = (request.args.get("url") or "").strip()
    if not enabled():
        return _disabled()
    if not allowed("search"):
        return _denied()
    video_id = yt.video_id_from_link(link)
    if video_id is None:
        return jsonify({"error": "Ce lien n'est pas une vidéo YouTube.", "code": NOT_A_VIDEO}), 400
    row = yt.find_track(video_id)
    hit = None if row is not None else yt.recall(yt.track_uuid(video_id), _store())
    if row is None and hit is None:
        ok, retry_in = _search_limiter.allow(str(request.webuser.id))
        if not ok:
            return _too_many(retry_in)
        try:
            hit = yt.video_hit(video_id)
        except yt.YoutubeUnavailable:
            logger.info("YouTube video %s is not available", _loggable(video_id))
            return jsonify({"error": "Cette vidéo n'est pas disponible.", "code": VIDEO_GONE}), 404
        except yt.YoutubeError:
            logger.info("YouTube lookup of %s failed", _loggable(video_id), exc_info=True)
            return _unreachable()
        yt.remember(hit, _store())
    if hit is None:
        hit = yt.hit_from_track(row)
    return jsonify({"track": hits_as_tracks([hit])[0]})


# -- the audio ---------------------------------------------------------------------


def stream_cold(track: Track, bitrate=None, live: bool = True):
    """The first play: fetch and archive this row's video.

    Returns None when the file is now on disk (the caller serves it), or the
    response to send: a refusal, or — ``live`` — the audio itself while yt-dlp
    is still downloading it (``ns_live`` set: the caller hands it its
    foreground mark). A request nobody is listening to (a prefetch) never costs
    a YouTube call: it is told "not yet" and the real play fetches it.
    """
    background = getattr(request, "ns_background", False)
    # `X-NS-Download: 1` is a title the person asked to KEEP: nobody waits for it
    # (it yields), but no play is coming to fetch it either.
    wanted = background and request.headers.get("X-NS-Download") == "1"
    if background and not wanted:
        resp = jsonify({"error": "not archived yet", "queued": False})
        resp.status_code = 503
        resp.headers["Retry-After"] = "60"
        return resp
    if not enabled():
        return _disabled()
    if not allowed("stream"):
        return _denied()
    archive_dir = _archive_dir()
    if not archive_dir:
        return jsonify({"error": "archive_dir not configured"}), 503
    hit = yt.recall(track.id, _store())
    if wanted:
        return _queue_download(track, archive_dir, hit)
    try:
        if not live:
            yt.ensure_archived(track, archive_dir, hit)
            return None
        fetch = yt.start_live(track, archive_dir, hit)
        state = fetch.wait_start()
        if state == "tail":
            fh = fetch.open_tail()
            if fh is not None:
                logger.info(
                    "YouTube video %s: first bytes after %.1f s, streamed as they come",
                    track.youtube_id,
                    (fetch.first_byte_at or fetch.started) - fetch.started,
                )
                return _live_response(fetch, fh, bitrate)
            # Renamed between the two looks: the download ended meanwhile, and
            # the file is served once it is published, not before.
            state = fetch.wait_start(tail=False)
        if state == "failed":
            raise fetch.error
    except yt.YoutubeUnavailable:
        logger.info("YouTube video %s is gone; marked unavailable", track.youtube_id)
        return jsonify({"error": "track unavailable", "unavailable": True}), 410
    except yt.YoutubeError as exc:
        logger.warning("YouTube fetch of %s failed: %s", track.youtube_id, exc)
        return _refusal(YOUTUBE_UNREACHABLE, "YouTube est injoignable", 502)
    return None


def _queue_download(track: Track, archive_dir: str, hit):
    """A download's first ask: archive the title behind everything else and say
    when to come back. What the last try ended on is answered as its cause (a
    verdict only when YouTube said the video is gone), never as « plus tard »."""
    if track.unavailable:
        return jsonify({"error": "track unavailable", "unavailable": True}), 410
    cause = play_cause(track.youtube_id)
    if cause is not None:
        code, _left = cause
        return _refusal(code, "YouTube est injoignable", 502)
    queued = yt.queue_archive(track, archive_dir, hit)
    resp = jsonify({"error": "not archived yet", "queued": queued})
    resp.status_code = 503
    resp.headers["Retry-After"] = "30" if queued else "60"
    return resp


def _live_response(fetch, fh, bitrate):
    """The video's audio while it downloads: its WebM/Opus remuxed to Ogg as
    it arrives (the codec copied, never re-encoded), or encoded to ``bitrate``
    when the client asked for clearly less than the source.

    Every player here reads Ogg/Opus and none reads WebM (the native engine's
    demuxers are Ogg, MP4, FLAC, MP3 and AAC), so the container changes on the
    way out, as it does for good once the archive is published.
    """
    from . import _mark_generated, _opus_args

    source = int(fetch.abr or 0)
    if bitrate and source and bitrate < source - TRANSCODE_MARGIN:
        codec = _opus_args(bitrate)
    else:
        codec = ["-c:a", "copy"]
    resp = current_app.response_class(
        _remux_live(fetch.tail(fh), codec), mimetype="audio/ogg"
    )
    resp.ns_live = True
    if source:
        resp.headers["X-NS-Source-Bitrate"] = str(source)
    return _mark_generated(resp)


def _remux_live(source, codec):
    """ffmpeg between a growing WebM (``source``, fed to its stdin by a thread
    of its own) and the listener (its stdout, as it comes): the same shape as
    the Deezer first play's ``_opus_live_generator``.

    The listener leaving kills ffmpeg; the feeder's next write then fails and
    it closes the tail. The download itself is not this generator's: it goes
    on and archives the file. A source that fails (the fetch broke, stalled)
    ends ffmpeg's input early, and this raises so the body is CUT rather than
    ended as if complete — the player then retries and meets the remembered
    failure (``X-NS-Error: youtube-unreachable``).
    """
    import subprocess  # nosec B404 - ffmpeg, a fixed binary in an argument list, no shell
    import threading

    # Packets out as soon as they are muxed, in 100 ms Ogg pages (the Deezer
    # live path measured 0.77 s -> 0.26 s to its first page with these).
    cmd = [
        "ffmpeg", "-v", "0", "-i", "pipe:0",
        "-map", "0:a:0", *codec,
        "-vn", "-flush_packets", "1", "-page_duration", "100000",
        "-f", "ogg", "pipe:1",
    ]
    proc = subprocess.Popen(  # nosec B603 - "ffmpeg", an argument list, no shell
        cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
    )
    state = {"finished": False}

    def feed():
        try:
            for chunk in source:
                proc.stdin.write(chunk)
            state["finished"] = True
        except (BrokenPipeError, ValueError, OSError):
            pass  # ffmpeg is gone: the listener left
        except yt.YoutubeError as exc:
            logger.warning("YouTube live stream cut: %s", exc)
        except Exception:
            logger.warning("YouTube live stream failed", exc_info=True)
        finally:
            source.close()
            try:
                proc.stdin.close()
            except OSError:
                pass

    feeder = threading.Thread(target=feed, name="youtube-live-feed", daemon=True)
    feeder.start()
    complete = False
    try:
        while True:
            data = proc.stdout.read1(65536)
            if not data:
                break
            yield data
        feeder.join()
        complete = proc.wait() == 0 and state["finished"]
    except GeneratorExit:
        proc.kill()
        raise
    finally:
        proc.stdout.close()
        proc.wait()
    if not complete:
        raise RuntimeError("YouTube live stream cut short")


def serve(track: Track, bitrate):
    """An archived YouTube file: as it is, unless the client asked for LESS."""
    from . import _mark_generated, _opus_generator

    source = int(track.bitrate or 0)
    if bitrate and source and bitrate < source - TRANSCODE_MARGIN:
        cache = current_app.transcode_cache
        key = f"youtube-{track.id}-opus{bitrate}.ogg"
        if cache.has(key):
            return send_file(cache.get(key), mimetype="audio/ogg", conditional=True)
        # Generated as it is sent: no length and no byte range, and it says so
        # (the finished file, on the next request, is the one that seeks).
        return _mark_generated(
            current_app.response_class(
                cache.set_generated(key, lambda: _opus_generator(track.path, bitrate)),
                mimetype="audio/ogg",
            )
        )
    ext = os.path.splitext(track.path)[1].lower()
    mimetype = "audio/mp4" if ext in (".m4a", ".mp4") else "audio/ogg"
    resp = send_file(track.path, mimetype=mimetype, conditional=True)
    resp.headers["X-NS-Source-Bitrate"] = str(source)
    return resp


def cover(track: Track | None, tid):
    """Art for a YouTube track that has no file yet: the search's thumbnail,
    fetched once and kept. None when there is nothing to show."""
    hit = yt.recall(tid, _store())
    if hit is None and track is None:
        return None
    video_id = (hit or {}).get("video_id") or (track.youtube_id if track else None)
    if not yt.valid_video_id(video_id):
        return None
    cache = current_app.cache
    key = f"yt-cover-{video_id}"
    if cache.has(key):
        return send_file(cache.get(key), mimetype="image/jpeg", conditional=True)
    if not enabled():
        return None
    url = (hit or {}).get("thumb") or f"https://i.ytimg.com/vi/{video_id}/hqdefault.jpg"
    data = yt.fetch_thumbnail(url)
    if not data:
        return None
    return send_file(cache.set(key, data), mimetype="image/jpeg", conditional=True)

