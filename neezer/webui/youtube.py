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
those touches it (``neezer/hits.py``), and nothing is downloaded until it is
PLAYED (``coldplay.py``).
"""

from __future__ import annotations

import logging
import os

from flask import current_app, has_request_context, jsonify, request, send_file

from .. import access, archiver, archiveroot
from ..db import Album, Artist, Meta, Track
from ..deezer import youtube as yt
from ..loggable import loggable
from . import _json_object, admin_required, coldplay, login_required, sourcesearch, webapi

logger = logging.getLogger(__name__)

ENABLED_KEY = "yt.enabled"

def enabled() -> bool:
    """Installed, and not switched off by the admin (on by default)."""
    if not yt.installed():
        return False
    row = Meta.get_or_none(Meta.key == ENABLED_KEY)
    return row is None or row.value != "0"


def _archive_dir():
    return archiveroot.of(current_app)


def _source():
    return archiver.provider(current_app._get_current_object(), "youtube")


def _store():
    return getattr(current_app, "cache", None)


def allowed(feature) -> bool:
    """May the person behind this request use YouTube for ``feature`` (plan
    multi-provider §15)? Outside a request nobody is asking."""
    if not has_request_context():
        return True
    user = getattr(request, "webuser", None) or getattr(request, "user", None)
    return user is None or access.can(user, "youtube", feature)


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
    _source().toggle(data["enabled"])  # what the registry reads, at once
    return youtube_status()


@webapi.route("/youtube/search")
@login_required
def youtube_search():
    """``/api/search/source/youtube`` under its first name (older clients)."""
    return sourcesearch.answer(_source())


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
        return sourcesearch.refusal(_source(), "disabled", "YouTube est désactivé sur ce serveur")
    if not allowed("search"):
        return sourcesearch.refusal(_source(), "denied", "Tu n'as pas accès à YouTube sur ce serveur", 403)
    video_id = yt.video_id_from_link(link)
    if video_id is None:
        return jsonify({"error": "Ce lien n'est pas une vidéo YouTube.", "code": NOT_A_VIDEO}), 400
    row = yt.find_track(video_id)
    hit = None if row is not None else yt.recall(yt.track_uuid(video_id), _store())
    if row is None and hit is None:
        ok, retry_in = sourcesearch.allowed_now("youtube")
        if not ok:
            return sourcesearch.too_many(retry_in)
        try:
            hit = yt.video_hit(video_id)
        except yt.YoutubeUnavailable:
            logger.info("YouTube video %s is not available", loggable(video_id))
            return jsonify({"error": "Cette vidéo n'est pas disponible.", "code": VIDEO_GONE}), 404
        except yt.YoutubeError:
            logger.info("YouTube lookup of %s failed", loggable(video_id), exc_info=True)
            return sourcesearch.refusal(_source(), "unreachable", "YouTube est injoignable")
        yt.remember(hit, _store())
    if hit is None:
        hit = yt.hit_from_track(row)
    return jsonify({"track": hits_as_tracks([hit])[0]})


# -- the audio ---------------------------------------------------------------------


def serve(track: Track, bitrate):
    """An archived YouTube file: as it is, unless the client asked for LESS."""
    from . import _mark_generated, _opus_generator

    source = int(track.bitrate or 0)
    if bitrate and source and bitrate < source - coldplay.TRANSCODE_MARGIN:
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
