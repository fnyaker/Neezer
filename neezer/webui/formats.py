# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a page opened by a link is sent, for what its browser can decode.

The page says what it wants (``?q=``, ``pages/formats.js`` decides it by
measuring, never from the browser's name) and this module answers from the
archived file: **Opus** first, **AAC** for a browser that has no Opus in Ogg
(Safari before 18.4, old televisions), **MP3** when it has neither, and the
archived **FLAC** when the page measured a link that carries it.

Opus is encoded as it is sent (``trackshare.opus_answer``). AAC and MP3 are
finished files: MP4 keeps its index apart from the sound and the browsers that
need these formats are the ones that insist on byte ranges, so a whole title is
encoded once, kept in the transcode cache, and the page asks ``ready=1`` until
it is there. Two encodes at a time at most, behind everything a person listens
to; the title that follows is asked for before it is needed, so only a first
title ever waits (a 4-minute one takes 3 to 4 s of one core).
"""

from __future__ import annotations

import logging
import os
import re
import subprocess  # nosec B404 - ffmpeg, a fixed binary in an argument list, no shell
import threading
from concurrent.futures import ThreadPoolExecutor

from flask import current_app, jsonify, request, send_file

from . import readable, webapi

logger = logging.getLogger(__name__)

WORKERS = 2
MAX_WAITING = 12
TIMEOUT = 600.0
RATES = {"AAC": (96, 128, 192, 256), "MP3": (128, 192, 320)}
_KINDS = {
    "AAC": ("m4a", "audio/mp4", ["-c:a", "aac", "-movflags", "+faststart", "-f", "ipod"]),
    "MP3": ("mp3", "audio/mpeg", ["-c:a", "libmp3lame", "-id3v2_version", "3", "-f", "mp3"]),
}
_WANT_RE = re.compile(r"\A(AAC|MP3)_([0-9]{2,3})\Z")

PROBE_BYTES = 192 * 1024

_pool = ThreadPoolExecutor(max_workers=WORKERS, thread_name_prefix="formats")
_lock = threading.Lock()
_building: set = set()
_failed: set = set()


def wanted(raw):
    """``("AAC", 128)`` for ``AAC_128``, or None for anything else. The rate is
    snapped to one this module encodes, so a visitor cannot fill the cache."""
    m = _WANT_RE.match(str(raw or "").upper())
    if m is None:
        return None
    kind, rate = m.group(1), int(m.group(2))
    return kind, min(RATES[kind], key=lambda r: (abs(r - rate), r))


def key_for(track, kind, rate):
    return f"track-{track.id}-{kind.lower()}{rate}.{_KINDS[kind][0]}"


def _encode(cache, key, path, kind, rate, behind, visitor=False):
    from ..deezer import workload

    if behind:
        workload.quiet_wait()
    try:
        with cache.set_fileobj(key) as f:
            proc = subprocess.Popen(  # nosec B603 B607 - "ffmpeg" from the PATH, as everywhere; an argument list, no shell
                [
                    "ffmpeg", "-v", "0", "-nostdin", "-y", "-i", path,
                    "-map", "0:a:0", "-map_metadata", "-1", "-vn", "-ac", "2",
                    "-b:a", f"{rate}k", *_KINDS[kind][2], f.name,
                ],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            if behind or visitor:
                workload.renice_child(proc.pid)
            try:
                code = proc.wait(TIMEOUT)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
                raise
            if code != 0 or not os.path.getsize(f.name):
                raise RuntimeError(f"ffmpeg exit {code}")
    except Exception:
        logger.warning("%s of %s failed", kind, path, exc_info=True)
        with _lock:
            if len(_failed) > 512:
                _failed.clear()
            _failed.add(key)
    finally:
        with _lock:
            _building.discard(key)


def prepare(track, kind, rate, behind=False, visitor=False):
    """``"ready"``, ``"failed"``, or ``"wait"`` while it is being encoded. A
    failure is said once, then tried again when asked again. ``behind``: nobody
    waits for it; ``visitor``: somebody does, who comes after the accounts."""
    cache = current_app.transcode_cache
    key = key_for(track, kind, rate)
    if cache.has(key):
        return "ready"
    with _lock:
        if key in _failed:
            _failed.discard(key)
            return "failed"
        if key in _building or len(_building) >= MAX_WAITING:
            return "wait"
        _building.add(key)
    _pool.submit(_encode, cache, key, track.path, kind, rate, behind, visitor)
    return "wait"


def answer(track, kind, rate, visitor=False):
    """The finished file, or 503 while it is being made."""
    said = prepare(track, kind, rate, visitor=visitor)
    if said == "ready":
        return send_file(
            current_app.transcode_cache.get(key_for(track, kind, rate)),
            mimetype=_KINDS[kind][1],
            conditional=True,
        )
    resp = jsonify({"error": "preparing" if said == "wait" else "transcode failed"})
    resp.status_code = 503 if said == "wait" else 502
    if said == "wait":
        resp.headers["Retry-After"] = "1"
    return resp


def shared_answer(track):
    """What a shared title or playlist answers to ``?q=AAC_128``, ``?q=FLAC``
    (and ``&ready=1``), or None: Opus, the caller's own answer. A visitor's
    encode is reniced."""
    raw = (request.args.get("q") or "").upper()
    if raw == "FLAC" and readable.as_it_is(track):
        return send_file(track.path, mimetype=track.mimetype, conditional=True)
    want = wanted(raw)
    if want is None:
        return None
    if request.args.get("ready") == "1":
        return jsonify({"ready": prepare(track, *want, visitor=True)})
    return answer(track, *want, visitor=True)


_NOISE = os.urandom(PROBE_BYTES)  # nothing on the way can shrink it


@webapi.route("/shared/probe")
def shared_probe():
    """192 kB that mean nothing: how fast this link carries them says whether a
    page may ask for the archived file. Rate limited like a public page."""
    from .trackshare import _no_store, _page_limiter

    allowed, retry = _page_limiter.allow(f"probe:{request.remote_addr or ''}")
    if not allowed:
        resp = _no_store(jsonify({"error": "too many requests"}))
        resp.status_code = 429
        resp.headers["Retry-After"] = str(retry)
        return resp
    resp = current_app.response_class(_NOISE, mimetype="application/octet-stream")
    return _no_store(resp)
