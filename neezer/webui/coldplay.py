# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The first play of a title no file holds yet, whatever its source.

``/api/stream`` lands here for every row that is not Deezer's. Deezer's is the same
``LiveFile`` (``deezer/archive.live_archive``, its adapter's ``first_play``), but
the route opens it itself: it is asked with the account of the person who plays,
which this interface does not carry, and its Opus is kept in the transcode cache.
The play IS the archive: the source
writes the file once and the listener follows it (``livefile.LiveFile``), so a
title is heard from its first bytes and served from the disk for good.

What a source refuses with is one contract for all of them, in ``X-NS-Error``:
``<id>-disabled``, ``<id>-denied``, ``<id>-unreachable``. None is a verdict about
the title; only a source ANSWERING that it is gone is (410).
"""

import logging
import mimetypes

from flask import current_app, has_request_context, jsonify, request, send_file

from .. import access, archiver, archiveroot
from ..deezer.workload import Priority
from ..providers.errors import NotFound, ProviderError
from . import sourcesearch

logger = logging.getLogger(__name__)

# A client asking for less than the source holds gets a transcode; asking for
# about what it holds (128 of a 131 kbit/s stream) gets it as it is. Within this
# margin a re-encode costs quality and buys nothing.
TRANSCODE_MARGIN = 16
IMAGES = {b"\xff\xd8": "image/jpeg", b"\x89P": "image/png", b"RI": "image/webp"}


def _app():
    return current_app._get_current_object()


def source_of(track):
    """``(source, ref)`` of the title, or ``(None, None)``: an upload. The row
    answers by itself for the sources that have a column of their own."""
    owner = archiver.owners([track]).get(track.id)
    source = archiver.provider(_app(), owner[0]) if owner else None
    return (source, owner[1]) if source is not None else (None, None)


def allowed(source, feature) -> bool:
    """May the person behind this request use it? Outside a request nobody asks."""
    if not has_request_context():
        return True
    user = getattr(request, "webuser", None) or getattr(request, "user", None)
    return user is None or access.can(user, source.id, feature)


def _shut(source):
    if not archiver.is_on(_app(), source):
        return f"{source.id}-disabled"
    return None if allowed(source, "stream") else f"{source.id}-denied"


def refused(source):
    """The response to whoever may not have a title fetched from it, or None."""
    code = _shut(source)
    return _refuse(source, None, code) if code else None


def cause(source, ref):
    """Why a first play would be refused right now, without asking the source:
    ``(code, retry_in)`` with the code the stream refuses with, or None.

    The probe hands it to the web player, whose <audio> element cannot read a
    header: it then says the cause at once instead of reloading a stream that
    answers the same refusal four times and ends on « Titre indisponible »."""
    if shut := _shut(source):
        return shut, 0
    left = int(source.resting()[0] or 0) or source.failed_recently(ref)
    return (f"{source.id}-unreachable", left) if left else None


def fetchable(user, track):
    """``(provider id, ref)`` of a title with no file, when ``user`` may have it
    fetched now; None for an upload, a source off or not theirs."""
    source, ref = source_of(track)
    if source is None or not archiver.is_on(_app(), source) or not access.can(user, source.id, "stream"):
        return None
    return source.id, ref


def _refuse(source, ref, code, status=None):
    kind = code[len(source.id) + 1:]
    message, usual = {
        "disabled": (f"{source.name} est désactivé sur ce serveur", 503),
        "denied": (f"Tu n'as pas accès à {source.name} sur ce serveur", 403),
        "unreachable": (f"{source.name} est injoignable", 502),
    }[kind]
    resp = sourcesearch.refusal(source, kind, message, status or usual)
    left = source.failed_recently(ref) if kind == "unreachable" else 0
    if left and "Retry-After" not in resp.headers:
        resp.headers["Retry-After"] = str(left)
    return resp


def _later(queued, seconds):
    resp = jsonify({"error": "not archived yet", "queued": queued})
    resp.status_code = 503
    resp.headers["Retry-After"] = str(seconds)
    return resp


def _gone():
    return jsonify({"error": "track unavailable", "unavailable": True}), 410


def first_play(source, track, ref, bitrate=None, live=True):
    """Fetch and archive this row's title. None when the file is on disk (the
    caller serves it), or the response to send: a refusal, or — ``live`` — the
    audio itself while it is still coming (``ns_live`` set: the caller hands it
    its foreground mark)."""
    if getattr(request, "ns_background", False):
        return _nobody_listens(source, track, ref)
    why = cause(source, ref)
    if why is not None and not why[0].endswith("-unreachable"):
        return _refuse(source, ref, why[0])
    if not archiveroot.of(_app()):
        return jsonify({"error": "archive_dir not configured"}), 503
    if why is not None:
        return _refuse(source, ref, why[0])
    try:
        heard = begin(source, track, ref, live)
    except ProviderError as exc:
        if isinstance(exc, NotFound):
            logger.info("%s no longer has %s", source.id, ref)
            return _gone()
        logger.warning("the fetch of %s:%s failed: %s", source.id, ref, exc)
        return _refuse(source, ref, f"{source.id}-unreachable")
    return _as_it_comes(*heard, bitrate) if heard is not None else None


def begin(source, track, ref, live=True):
    """Fetch the title and wait for something to answer with: ``(fetch, file)``
    while it is still coming (``live``), None once it is on disk. Raises a
    provider error. Whoever asks for a title that is already coming joins it."""
    try:
        fetch = source.first_play(_app(), track, ref)
        if fetch.wait_start(tail=live) == "tail":
            fh = fetch.open_tail()
            if fh is not None:
                logger.info(
                    "%s:%s: first bytes after %.1f s, streamed as they come",
                    source.id, ref, (fetch.first_byte_at or fetch.started) - fetch.started,
                )
                return fetch, fh
            # Published between the two looks: served from the disk.
        if fetch.wait_start(tail=False) == "failed":
            raise fetch.error
    except Exception as exc:
        raise source.as_error(exc, ref) from exc
    return None


def _nobody_listens(source, track, ref):
    """A request nobody waits for. The next title is queued ahead of the rest when
    its source may be asked unasked (``archiver.automatic``: the one that leads);
    a fallback is told « not yet » and the real play fetches it. ``X-NS-Download:
    1`` is a title the person asked to KEEP: no play is coming, so it is queued
    behind everything, and what its last try ended on is answered as its cause."""
    wanted = request.headers.get("X-NS-Download") == "1"
    if not wanted and not archiver.automatic(_app(), source.id):
        return _later(False, 60)
    if track.unavailable:
        return _gone()
    why = cause(source, ref)
    if why is not None:
        return _refuse(source, ref, why[0], 502 if wanted else None)
    try:
        order = Priority.BULK if wanted else Priority.PREFETCH
        queued = bool(source.queue_archive(_app(), [ref], order))
    except ProviderError as exc:
        logger.info("%s:%s could not be queued: %s", source.id, ref, exc)
        queued = False
    return _later(queued, 30 if queued else 60)


def for_subsonic(track, live):
    """The first play of a Subsonic client: the audio while it downloads
    (``live``: it asks for the title as it is), or None once it is on disk, or for
    an upload. Raises a provider error, a refusal included."""
    source, ref = source_of(track)
    if source is None:
        return None
    why = cause(source, ref)
    if why is not None:
        raise ProviderError(why[0], provider=source.id)
    heard = begin(source, track, ref, live)
    return _as_it_comes(*heard, None) if heard is not None else None


def _as_it_comes(fetch, fh, bitrate):
    """The audio while it downloads: as it is, encoded to ``bitrate`` when the
    client asked for clearly less, and WebM remuxed to Ogg (the codec copied),
    since no native engine here reads WebM."""
    from . import _mark_generated, _opus_args

    held = int(fetch.abr or 0)
    codec = None
    if bitrate and held and bitrate < held - TRANSCODE_MARGIN:
        codec = _opus_args(bitrate)
    elif fetch.fmt == "webm":
        codec = ["-c:a", "copy"]
    if codec is None:
        body = fetch.tail(fh)
        kind = {"opus": "audio/ogg", "ogg": "audio/ogg", "flac": "audio/flac", "wav": "audio/wav"}.get(fetch.fmt)
        kind = kind or mimetypes.guess_type(f"x.{fetch.fmt}")[0] or "application/octet-stream"
    else:
        body, kind = _remux_live(fetch.tail(fh), codec, fetch.Cut), "audio/ogg"
    resp = current_app.response_class(body, mimetype=kind)
    resp.ns_live = True
    if held:
        resp.headers["X-NS-Source-Bitrate"] = str(held)
    return _mark_generated(resp)


def _remux_live(source, codec, source_cut):
    """ffmpeg between a growing WebM (``source``, fed to its stdin by a thread
    of its own) and the listener (its stdout, as it comes): the same shape as
    the Deezer first play's ``_opus_live_generator``.

    The listener leaving kills ffmpeg; the feeder's next write then fails and
    it closes the tail. The download itself is not this generator's: it goes
    on and archives the file. A source that fails (the fetch broke, stalled)
    ends ffmpeg's input early, and this raises so the body is CUT rather than
    ended as if complete — the player then retries and meets the remembered
    failure (``X-NS-Error: <id>-unreachable``).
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
        except source_cut as exc:
            logger.warning("live stream cut: %s", exc)
        except Exception:
            logger.warning("live stream failed", exc_info=True)
        finally:
            source.close()
            try:
                proc.stdin.close()
            except OSError:
                pass

    feeder = threading.Thread(target=feed, name="live-feed", daemon=True)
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
        raise RuntimeError("live stream cut short")


def cover(track, tid):
    """Art for a title that has no file yet: what its source shows, fetched once
    and kept. None when there is nothing to show."""
    app = _app()
    if track is not None:
        source, ref = source_of(track)
    else:
        source = archiver.hit_source(app, tid)
        ref = source.recall_hit(app, tid)["ref"] if source is not None else None
    if source is None or source.whole_page or not source.has("audio"):
        return None
    key = source.cover_key(tid, ref)
    cache = app.cache
    if not cache.has(key):
        if not archiver.is_on(app, source):
            return None
        try:
            data = source.fetch_cover(ref)
        except (ProviderError, NotImplementedError) as exc:
            logger.debug("no cover for %s:%s: %s", source.id, ref, exc)
            return None
        if not data or data[:2] not in IMAGES:
            return None
        cache.set(key, data)
    return image(cache.get(key))


def image(path):
    with open(path, "rb") as fh:
        kind = IMAGES.get(fh.read(2), "image/jpeg")
    return send_file(path, mimetype=kind, conditional=True)
