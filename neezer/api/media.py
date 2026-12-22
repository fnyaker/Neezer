# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2022 Alban 'spl0k' Féron
#               2018-2019 Carey 'pR0Ps' Metcalfe
#
# Distributed under terms of the GNU AGPLv3 license.

import hashlib
import json
import logging
import decimal
import mediafile
import os.path
import re
import shlex
import subprocess  # nosec B404 - an argv list from the operator's config, never a shell
import zlib
from urllib.parse import quote
from functools import wraps

from flask import request, Response, send_file
from flask import current_app
from PIL import Image
from zipstream import ZipStream

from ..cache import CacheMiss
from ..db import Track, Album, Artist, Folder, PodcastEpisode, User, now
from ..covers import EXTENSIONS
from ..media_types import transcode_mimetype

from ..numparse import read_int
from . import get_entity, get_entity_id, api_routing
from .exceptions import (
    GenericError,
    NotFound,
    ServerError,
    UnsupportedParameter,
)

logger = logging.getLogger(__name__)

# Cover art comes from files users upload, so it is attacker-controlled input to
# PIL. Cap the decompressed pixel count (a "decompression bomb" is a tiny file
# that expands to gigabytes) and the requested thumbnail size.
MAX_COVER_PIXELS = 64_000_000  # 8000x8000
MAX_COVER_SIZE = 2048
# A seek offset beyond this is not a position in a track; it is the kind of
# value a bug or a fuzzer sends. Reject it instead of handing it to ffmpeg.
MAX_TIME_OFFSET = decimal.Decimal("1e9")
if Image.MAX_IMAGE_PIXELS is None or Image.MAX_IMAGE_PIXELS > MAX_COVER_PIXELS:
    Image.MAX_IMAGE_PIXELS = MAX_COVER_PIXELS


def _may_use(provider_id, feature):
    """Plan multi-provider §15: what is archived is everybody's, fetching what
    is not goes through the provider, for whoever may use it."""
    from .. import access

    user = getattr(request, "user", None)
    return user is None or access.can(user, provider_id, feature)


def _deezer_for(feature):
    """The Deezer serving this Subsonic user for ``feature`` (lot P3: their own
    account first), or None."""
    from ..deezer.accounts import serving

    provider, _anonymous = serving(
        current_app._get_current_object(), getattr(request, "user", None), feature
    )
    return provider


def _ensure_deezer_archived(res):
    """Lazily fetch+archive a Deezer-backed track's FLAC on first access.

    No-op (and no Deezer imports) when the proxy is disabled or the track is a
    regular local file already on disk.
    """
    if getattr(res, "youtube_id", None) and not getattr(res, "deezer_id", None):
        _ensure_youtube_archived(res)
        return
    if not getattr(res, "deezer_id", None) or os.path.isfile(res.path):
        return
    if getattr(current_app, "deezer", None) is None:
        raise ServerError("Deezer proxy is not enabled")
    provider = _deezer_for("stream")
    if provider is None:
        raise ServerError("You may not use Deezer on this server")
    from ..deezer import workload
    from ..deezer.archive import ensure_archived

    try:
        # A Subsonic client is a person pressing play: the bulk archiver stands
        # down for as long as this takes rather than racing it for the link.
        with workload.foreground():
            ensure_archived(provider, res)
    except Exception as e:
        logger.warning("Deezer archiving failed for track %s: %s", res.id, e)
        raise ServerError("Could not fetch track from Deezer")


def _ensure_youtube_archived(res):
    """A YouTube fallback row (deezer/youtube.py) a Subsonic client plays: the
    same one-time fetch the web player's first play does."""
    if os.path.isfile(res.path):
        return
    from ..deezer import youtube as yt
    from ..webui.youtube import enabled

    archive_dir = (current_app.config.get("DEEZER") or {}).get("archive_dir")
    if not archive_dir or not enabled():
        raise ServerError("YouTube fallback is not enabled")
    if not _may_use("youtube", "stream"):
        raise ServerError("You may not use YouTube on this server")
    from ..deezer import workload

    try:
        # Same rule as the Deezer first play: somebody is waiting on this.
        with workload.foreground():
            yt.ensure_archived(
                res, archive_dir, yt.recall(res.id, getattr(current_app, "cache", None))
            )
    except yt.YoutubeError as e:
        logger.warning("YouTube archiving failed for track %s: %s", res.id, e)
        raise ServerError("Could not fetch track from YouTube")
    fresh = type(res).get_by_id(res.id)
    res.path, res.bitrate, res.duration = fresh.path, fresh.bitrate, fresh.duration


def _ensure_episode_archived(episode):
    """Lazily fetch+archive a podcast episode's MP3 on first access."""
    # On disk first: an archived episode needs nothing from Deezer.
    if episode.path and os.path.isfile(episode.path):
        return
    if getattr(current_app, "deezer", None) is None:
        raise ServerError("Deezer proxy is not enabled")
    provider = _deezer_for("podcasts")
    if provider is None:
        raise ServerError("You may not use Deezer on this server")
    from ..deezer.archive import ensure_episode_archived

    try:
        ensure_episode_archived(provider, episode)
    except Exception as e:
        logger.warning("Deezer archiving failed for episode %s: %s", episode.id, e)
        raise ServerError("Could not fetch episode from Deezer")


def _resolve_stream_entity():
    """Resolve a stream/download id to an archived Track or PodcastEpisode.

    Tracks are tried first (the common case); a Deezer-backed track or podcast
    episode is fetched+archived here so the rest of the pipeline serves a local
    file exactly as for any other media.
    """
    uid = get_entity_id(Track, request.values["id"])
    try:
        res = Track[uid]
        if not res.readable_by(request.user):
            # Another user's private upload: same answer as a nonexistent id, so
            # the endpoint can't be used to probe what others have uploaded.
            raise NotFound("Track")
        _ensure_deezer_archived(res)
        return res
    except Track.DoesNotExist:
        pass
    try:
        episode = PodcastEpisode[uid]
    except PodcastEpisode.DoesNotExist as e:
        raise NotFound("Track") from e
    _ensure_episode_archived(episode)
    return episode


def _prefetch_next(res):
    """Queue the next not-yet-archived Deezer tracks of the same album."""
    pf = getattr(current_app, "deezer_prefetch", None)
    if pf is None or not getattr(res, "deezer_id", None):
        return
    count = int(current_app.config["DEEZER"].get("preload_count") or 2)
    siblings = (
        Track.select()
        .where(
            Track.album == res.album,
            Track.deezer_id.is_null(False),
            (Track.disc > res.disc)
            | ((Track.disc == res.disc) & (Track.number > res.number)),
        )
        .order_by(Track.disc, Track.number)
        .limit(count)
    )
    pf.enqueue_many(siblings, count)


def _popen(argv, **kwargs):
    """Start a transcoder from an argv list, never through a shell.

    ``argv`` is the operator's TRANSCODING template (``shlex.split``) with each
    per-track value substituted into one existing element. Nothing here is
    re-parsed by a shell, so a title, an album name or a path stays a single
    argument instead of becoming a command. The client-influenced parts are an
    ``int`` bitrate, a ``[a-z0-9]{1,8}`` format and a Decimal offset.
    """
    return subprocess.Popen(argv, **kwargs)  # nosec B603 - argv list from the operator's config, no shell


def prepare_transcoding_cmdline(
    base_cmdline, res, input_format, output_format, output_bitrate
):
    if not base_cmdline:
        return None
    ret = shlex.split(base_cmdline)
    ret = [
        part.replace("%srcpath", res.path)
        .replace("%srcfmt", input_format)
        .replace("%outfmt", output_format)
        .replace("%outrate", str(output_bitrate))
        .replace("%title", res.title)
        .replace("%album", res.album.name)
        .replace("%artist", res.artist.name)
        .replace("%tracknumber", str(res.number))
        .replace("%totaltracks", str(res.album.tracks.count()))
        .replace("%discnumber", str(res.disc))
        .replace("%genre", res.genre if res.genre else "")
        .replace("%year", str(res.year) if res.year else "")
        for part in ret
    ]
    return ret


def prepare_seek_cmdline(cmdline, offset):
    """Insert ffmpeg's input seek into a configured command line, or None.

    ``-ss`` only means "start reading here" before ``-i`` (after it, it decodes
    and throws away everything up to the offset). A command line that names no
    input cannot be seeked: the caller refuses the ``timeOffset`` rather than
    answering the whole track from 0.
    """
    if not cmdline or "-i" not in cmdline:
        return None
    at = cmdline.index("-i")
    return cmdline[:at] + ["-ss", f"{offset:.3f}"] + cmdline[at:]


def _count_media_response(view):
    @wraps(view)
    def wrapped(*args, **kwargs):
        from ..deezer import workload

        background = (
            request.headers.get("X-NS-Background") == "1"
            or request.values.get("bg") == "1"
        )
        return workload.counted_response(
            view(*args, **kwargs), background=background
        )

    return wrapped


def _cached_transcode(cache, key, mimetype):
    """The cached transcode as a range-capable file, or None when it is not there."""
    try:
        return send_file(cache.get(key), mimetype=mimetype, conditional=True)
    except CacheMiss:
        return None


@api_routing("/stream")
@_count_media_response
def stream_media():
    res = _resolve_stream_entity()

    time_offset = 0
    if "timeOffset" in request.values:
        try:
            # Decimal, not float: it cannot silently become nan/inf, and
            # `is_finite()` states the check instead of hiding it in math.
            time_offset = decimal.Decimal(request.values["timeOffset"])
        except (TypeError, ValueError, decimal.InvalidOperation):
            raise GenericError("Invalid timeOffset")
        if (
            not time_offset.is_finite()
            or time_offset < 0
            or time_offset > MAX_TIME_OFFSET
        ):
            raise GenericError("Invalid timeOffset")
    if "size" in request.values:
        raise UnsupportedParameter("size")

    maxBitRate, request_format, estimateContentLength = map(
        request.values.get, ("maxBitRate", "format", "estimateContentLength")
    )
    if request_format:
        request_format = request_format.lower()
        # The format becomes part of the transcode cache filename, so constrain
        # it to a safe charset (no path separators / dots) to prevent traversal.
        if not re.fullmatch(r"[a-z0-9]{1,8}", request_format):
            raise GenericError("Invalid format")

    src_suffix = res.suffix()
    dst_suffix = res.suffix()
    dst_bitrate = res.bitrate
    dst_mimetype = res.mimetype

    config = current_app.config["TRANSCODING"]
    prefs = request.client

    using_default_format = False
    if request_format:
        dst_suffix = src_suffix if request_format == "raw" else request_format
    elif prefs.format:
        dst_suffix = prefs.format
    else:
        using_default_format = True
        dst_suffix = src_suffix

    if prefs.bitrate and prefs.bitrate < dst_bitrate:
        dst_bitrate = prefs.bitrate

    if maxBitRate:
        # 0 is "no limit"; a negative value is taken as that too (it reached
        # ffmpeg as "-b:a -5k" and the body came back empty).
        maxBitRate = read_int(maxBitRate, 0, 1_000_000)

        if dst_bitrate > maxBitRate and maxBitRate != 0:
            dst_bitrate = maxBitRate
            if using_default_format:
                dst_suffix = config.get("default_transcode_target") or dst_suffix

    # Find new mimetype if we're changing formats. A transcode target is a
    # closed set, so it is answered from our table: asking `mimetypes` here
    # made an Opus/ogg stream `application/octet-stream` in an image without
    # /etc/mime.types (see media_types.py).
    if dst_suffix != src_suffix:
        dst_mimetype = transcode_mimetype(dst_suffix)

    if dst_suffix != src_suffix or dst_bitrate != res.bitrate:
        # Requires transcoding
        cache = current_app.transcode_cache
        cache_key = f"{res.id}-{dst_bitrate}.{dst_suffix}"

        response = (
            None if time_offset else _cached_transcode(cache, cache_key, dst_mimetype)
        )
        if response is None:
            transcoder = config.get(f"transcoder_{src_suffix}_{dst_suffix}")
            decoder = config.get("decoder_" + src_suffix) or config.get("decoder")
            encoder = config.get("encoder_" + dst_suffix) or config.get("encoder")
            if not transcoder and (not decoder or not encoder):
                transcoder = config.get("transcoder")
                if not transcoder:
                    message = "No way to transcode from {} to {}".format(
                        src_suffix, dst_suffix
                    )
                    logger.info(message)
                    raise GenericError(message)

            transcoder, decoder, encoder = (
                prepare_transcoding_cmdline(x, res, src_suffix, dst_suffix, dst_bitrate)
                for x in (transcoder, decoder, encoder)
            )
            if time_offset:
                transcoder = prepare_seek_cmdline(transcoder, time_offset)
                decoder = prepare_seek_cmdline(decoder, time_offset)
                if transcoder is None and decoder is None:
                    raise UnsupportedParameter("timeOffset")
            try:
                # stderr is sent to /dev/null: an unread, inherited stderr can
                # fill its pipe buffer under a chatty transcoder and deadlock
                # the worker (it blocks writing stderr while we block reading
                # stdout) — a source of "random freezes" under load.
                if transcoder:
                    dec_proc = None
                    proc = _popen(
                        transcoder, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
                    )
                else:
                    dec_proc = _popen(
                        decoder, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
                    )
                    proc = _popen(
                        encoder,
                        stdin=dec_proc.stdout,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.DEVNULL,
                    )
            except OSError:
                raise ServerError("Error while running the transcoding process")

            if estimateContentLength == "true":
                remaining = max(0, int(res.duration or 0) - int(time_offset))
                estimate = dst_bitrate * 1000 * remaining // 8
            else:
                estimate = None

            def transcode():
                while True:
                    data = proc.stdout.read(8192)
                    if not data:
                        break
                    yield data

            def kill_processes():
                if dec_proc is not None:
                    dec_proc.kill()
                proc.kill()

            def handle_transcoding():
                try:
                    sent = 0
                    for data in transcode():
                        sent += len(data)
                        yield data
                except (Exception, SystemExit, KeyboardInterrupt):
                    # Make sure child processes are always killed
                    kill_processes()
                    raise
                except GeneratorExit:
                    # Try to transcode/send more data if we're close to the end.
                    # The calling code have to support this as yielding more data
                    # after a GeneratorExit would normally raise a RuntimeError.
                    # Hopefully this generator is only used by the cache which
                    # handles this.
                    if estimate and sent >= estimate * 0.95:
                        yield from transcode()
                    else:
                        kill_processes()
                        raise
                finally:
                    if dec_proc is not None:
                        dec_proc.stdout.close()
                        dec_proc.wait()
                    proc.stdout.close()
                    proc.wait()
                if proc.returncode != 0 or (
                    dec_proc is not None and dec_proc.returncode != 0
                ):
                    # The cache publishes what a generator completed: a transcoder
                    # that died halfway used to leave a truncated file cached for
                    # good, which every later play then served as the whole track.
                    logger.warning("Transcoding %s failed; nothing cached", res.id)
                    raise ServerError("The transcoding process failed")

            logger.info(
                "Transcoding track {0.id} for user {1.id}. Source: {2} at {0.bitrate}kbps. Dest: {3} at {4}kbps".format(
                    res, request.user, src_suffix, dst_suffix, dst_bitrate
                )
            )
            response = Response(
                handle_transcoding()
                if time_offset
                else cache.set_generated(cache_key, handle_transcoding),
                mimetype=dst_mimetype,
            )
            if time_offset:
                response.headers["X-NS-Start"] = f"{time_offset:.3f}"
            response.headers["Accept-Ranges"] = "none"
            response.headers["Cache-Control"] = "no-store"
            if estimate is not None:
                response.headers.add("Content-Length", estimate)
    elif time_offset:
        raise UnsupportedParameter("timeOffset")
    else:
        response = send_file(res.path, mimetype=dst_mimetype, conditional=True)

    # Play bookkeeping + album prefetch only apply to real Tracks; podcast
    # episodes aren't part of the play-history / last_play FK model. A seek is
    # not a new play and must not count twice.
    if isinstance(res, Track) and not time_offset and _starts_a_play():
        Track.update(
            play_count=Track.play_count + 1,
            last_play=now(),
        ).where(Track.id == res.id).execute()

        User.update(
            last_play=res.id,
            last_play_date=now(),
        ).where(User.id == request.user.id).execute()

        _prefetch_next(res)

    return response


def _starts_a_play():
    """Is this request the start of a listen? A player seeking or resuming in
    a raw file or a cached transcode sends ``Range: bytes=N-``: that is the
    same play going on, like a ``timeOffset`` seek, and counted as a new one
    each time (five seeks, six plays — it feeds the cleanup policy). The
    request for the first byte, with or without a Range, is the play."""
    if request.method != "GET":
        return False
    ranges = request.range
    if ranges is None or ranges.units != "bytes" or not ranges.ranges:
        return True
    return ranges.ranges[0][0] == 0


def _attachment(filename):
    """``Content-Disposition`` for ``filename``: an ASCII fallback in quotes
    and the real name RFC 5987-encoded (every current client reads the
    second)."""
    plain = "".join(
        c for c in filename if c.isascii() and c.isprintable() and c not in '"\\;'
    ).strip()
    return "attachment; filename=\"{}\"; filename*=UTF-8''{}".format(
        plain or "download.zip", quote(filename, safe="")
    )


def _zip_tracks(z, tracks):
    """Add the files of ``tracks`` that are on disk, de-duplicating names."""
    seen = set()
    for track in tracks:
        # A catalogue row not archived yet has a path and no file: add_path
        # raises on it, and one such track failed the whole download.
        if not track.path or not os.path.isfile(track.path):
            continue
        filename = os.path.basename(track.path)
        name, ext = os.path.splitext(filename)
        index = 0
        while filename in seen:
            index += 1
            filename = f"{name} ({index})"
            if ext:
                filename += ext
        z.add_path(track.path, filename)
        seen.add(filename)


@api_routing("/download")
@_count_media_response
def download_media():
    id = request.values["id"]

    try:
        uid = get_entity_id(Track, id)
    except GenericError:
        uid = None
    try:
        fid = get_entity_id(Folder, id)
    except GenericError:
        fid = None

    if uid is None and fid is None:
        raise GenericError("Invalid ID")

    if uid is not None:
        try:
            rv = Track[uid]
            if not rv.readable_by(request.user):
                raise NotFound("Track")
            _ensure_deezer_archived(rv)
            return send_file(rv.path, mimetype=rv.mimetype, conditional=True)
        except Track.DoesNotExist:
            try:  # Podcast episode -> single file
                episode = PodcastEpisode[uid]
                _ensure_episode_archived(episode)
                return send_file(
                    episode.path, mimetype=episode.mimetype, conditional=True
                )
            except PodcastEpisode.DoesNotExist:
                pass
            try:  # Album -> stream zipped tracks
                rv = Album[uid]
            except Album.DoesNotExist as e:
                raise NotFound("Track or Album") from e
    else:
        try:  # Folder -> stream zipped tracks, non recursive
            rv = Folder[fid]
        except Folder.DoesNotExist as e:
            raise NotFound("Folder") from e

    # Stream a zip of multiple files to the client
    z = ZipStream(sized=True)
    if isinstance(rv, Folder):
        # Zip the folder's *tracks*, not its directory tree. `add_path(recurse)`
        # shipped every file living under the folder — other users' private
        # uploads, stray .txt/.log/.conf files, anything an admin happened to
        # keep next to the music — to any logged-in account.
        prefix = rv.path.rstrip(os.sep) + os.sep
        _zip_tracks(
            z,
            Track.visible(
                Track.select().where(Track.path.startswith(prefix)), request.user
            ),
        )

        cover_path = _cover_from_collection(rv, extract=False, user=request.user)
        if cover_path:
            z.add_path(cover_path)
    else:
        # Add tracks + cover art to the zip, preventing potential naming collisions
        _zip_tracks(z, Track.visible(rv.tracks, request.user))

        cover_path = _cover_from_collection(rv, extract=False, user=request.user)
        if cover_path:
            z.add_path(cover_path)

    if not z:
        raise GenericError("Nothing to download")

    resp = Response(z, mimetype="application/zip")
    # Quoted and RFC 5987-encoded: a name outside latin-1 could not be sent at
    # all, and a quote or a ";" in it broke the header.
    resp.headers["Content-Disposition"] = _attachment(f"{rv.name}.zip")
    resp.headers["Content-Length"] = len(z)
    return resp


def _cover_from_track(obj):
    """Extract and return a path to a track's cover art

    Returns None if no cover art is available.
    """
    cache = current_app.cache
    cache_key = f"{obj.id}-cover"
    try:
        return cache.get(cache_key)
    except CacheMiss:
        try:
            art = mediafile.MediaFile(obj.path).art
        except (mediafile.UnreadableFileError, OSError):
            return None
        if not art:
            return None
        return cache.set(cache_key, art)


def _cover_from_collection(obj, extract=True, user=None):
    """Get a path to cover art from a collection (Album, Folder)

    If `extract` is True, will fall back to extracting cover art from tracks
    Returns None if no cover art is available.
    """
    cover_path = None

    if isinstance(obj, Folder) and obj.cover_art:
        # `cover_art` is a file NAME the scanner (or a Deezer sidecar) wrote in
        # this folder, never a path. Reducing it to its basename keeps a
        # hand-edited or restored row from turning /getCoverArt into an
        # arbitrary-file read.
        name = os.path.basename(obj.cover_art)
        if name not in ("", os.curdir, os.pardir):
            cover_path = os.path.join(obj.path, name)

    elif isinstance(obj, Album):
        tracks = Track.visible(obj.tracks, user)
        track_with_folder_cover = (
            tracks.join(Folder, on=Track.folder)
            .where(Folder.cover_art.is_null(False))
            .first()
        )
        if track_with_folder_cover is not None and not _shared_cover(
            track_with_folder_cover.folder, obj
        ):
            cover_path = _cover_from_collection(track_with_folder_cover.folder)

        if not cover_path and extract:
            track_with_embedded = tracks.where(Track.has_art).first()
            if track_with_embedded is not None:
                cover_path = _cover_from_track(track_with_embedded)

    if not cover_path or not os.path.isfile(cover_path):
        return None
    return cover_path


def _shared_cover(folder, album):
    """See ``deezer/library.folder_is_shared``; no Deezer import for a library
    that has nothing from it."""
    if not album.deezer_id:
        return False
    from ..deezer.library import folder_is_shared

    return folder_is_shared(folder, album)


def _provider_cover_roots():
    """Where art served by the provider may live: the archive and the cache."""
    roots = []
    for section, key in (("DEEZER", "archive_dir"), ("WEBAPP", "cache_dir")):
        value = (current_app.config.get(section) or {}).get(key)
        if value:
            roots.append(os.path.realpath(value))
    return roots


def _confined_file(path, roots):
    """The resolved path of a regular file inside one of ``roots``, or None.

    ``deezer_cover_path`` answers with a sidecar cover from the archive or with
    art it just cached. Normalising the path and checking it against those two
    directories is what keeps the endpoint serving only art this server wrote.
    """
    if not path:
        return None
    real = os.path.realpath(path)
    for root in roots:
        if real.startswith(root + os.sep) and os.path.isfile(real):
            return real
    return None


def _get_cover_path(eid):
    try:
        fid = get_entity_id(Folder, eid)
    except GenericError:
        fid = None
    try:
        uid = get_entity_id(Track, eid)
    except GenericError:
        uid = None

    if not fid and not uid:
        raise GenericError("Invalid ID")

    if fid:
        try:
            return _cover_from_collection(Folder[fid])
        except Folder.DoesNotExist:
            pass
    elif uid:
        try:
            track = Track[uid]
        except Track.DoesNotExist:
            track = None
        if track is not None:
            if not track.readable_by(request.user):
                raise NotFound("Entity")
            return _cover_from_track(track)

        try:
            album = Album[uid]
        except Album.DoesNotExist:
            album = None
        if album is not None:
            if Track.visible(album.tracks, request.user).first() is None:
                raise NotFound("Entity")
            return _cover_from_collection(album, user=request.user)

    raise NotFound("Entity")


@api_routing("/getCoverArt")
def cover_art():
    cache = current_app.cache

    eid = request.values["id"]
    try:
        cover_path = _get_cover_path(eid)
    except NotFound:
        cover_path = None

    if not cover_path:
        from ..deezer.archive import deezer_cover_path

        # With Deezer off too: what this server stored is served from its disk.
        cover_path = _confined_file(
            deezer_cover_path(
                getattr(current_app, "deezer", None),
                cache,
                eid,
                (current_app.config.get("DEEZER") or {}).get("archive_dir"),
            ),
            _provider_cover_roots(),
        )

    if not cover_path:
        raise NotFound("Cover art")

    size = request.values.get("size")
    if size:
        # Clamp: an unbounded size is a memory/CPU amplifier on the resize path
        # (and every real client asks for a thumbnail, not a 100k-pixel image).
        size = read_int(size, 1, MAX_COVER_SIZE)
    else:
        # If the cover was extracted from a track it won't have an accurate
        # extension for Flask to derive the mimetype from - derive it from the
        # contents instead.
        mimetype = None
        if os.path.splitext(cover_path)[1].lower() not in EXTENSIONS:
            with Image.open(cover_path) as im:
                mimetype = f"image/{im.format.lower()}"
        return send_file(cover_path, mimetype=mimetype)

    with Image.open(cover_path) as im:
        mimetype = f"image/{im.format.lower()}"
        if size > im.width and size > im.height:
            return send_file(cover_path, mimetype=mimetype)

        cache_key = f"{eid}-cover-{size}"
        try:
            return send_file(cache.get(cache_key), mimetype=mimetype)
        except CacheMiss:
            im.thumbnail([size, size], Image.Resampling.LANCZOS)
            with cache.set_fileobj(cache_key) as fp:
                im.save(fp, im.format)
            return send_file(cache.get(cache_key), mimetype=mimetype)


def lyrics_response_for_track(track, lyrics):
    return request.formatter(
        "lyrics",
        {"artist": track.album.artist.name, "title": track.title, "value": lyrics},
    )


#: Rows opened looking for lyrics: an empty or one-letter title matches the
#: whole library, and each row is a file parsed in the request thread.
_LYRICS_ROWS = 50


@api_routing("/getLyrics")
def lyrics():
    artist = request.values["artist"]
    title = request.values["title"]

    query = Track.visible(
        Track.select()
        .join(Artist)
        .where(Track.title.contains(title), Artist.name.contains(artist)),
        request.user,
    ).limit(_LYRICS_ROWS)
    for track in query:
        # A catalogue row not archived yet has a path and no file; a file that
        # cannot be parsed has no lyrics either. Neither is an error (it was a
        # 500, and the online fallback below was never reached).
        if not track.path or not os.path.isfile(track.path):
            continue
        # Read from track metadata
        try:
            lyrics = mediafile.MediaFile(track.path).lyrics
        except (mediafile.UnreadableFileError, OSError):
            lyrics = None
        if lyrics is not None:
            lyrics = lyrics.replace("\x00", "").strip()
            if lyrics:
                logger.debug("Found lyrics in file metadata: " + track.path)
                return lyrics_response_for_track(track, lyrics)

        # Look for a text file with the same name of the track
        lyrics_path = os.path.splitext(track.path)[0] + ".txt"
        if os.path.exists(lyrics_path):
            logger.debug("Found lyrics file: " + lyrics_path)

            try:
                with open(lyrics_path) as f:
                    lyrics = f.read()
            except UnicodeError:
                # Lyrics file couldn't be decoded. Rather than displaying an error, try
                # with the potential next files or return no lyrics. Log it anyway.
                logger.warning("Unsupported encoding for lyrics file " + lyrics_path)
                continue

            return lyrics_response_for_track(track, lyrics)

    if not current_app.config["WEBAPP"]["online_lyrics"]:
        return request.formatter("lyrics", {})

    # Create a stable, unique, filesystem-compatible identifier for the artist+title
    unique = hashlib.md5(
        json.dumps([x.lower() for x in (artist, title)]).encode("utf-8"),
        usedforsecurity=False,
    ).hexdigest()
    cache_key = f"lyrics-{unique}"

    lyrics = {}
    try:
        lyrics = json.loads(
            zlib.decompress(current_app.cache.get_value(cache_key)).decode("utf-8")
        )
    except (CacheMiss, zlib.error, TypeError, ValueError):
        # LRCLIB (https + JSON) instead of the old ChartLyrics endpoint, which
        # was fetched over plain http and parsed as XML — an on-path attacker
        # could answer with an entity-expansion bomb, and the result was then
        # CACHED, making the poisoning persistent. LRCLIB is the same source the
        # Deezer archiver already uses, so this drops a whole parser (and a
        # cleartext dependency) instead of trying to harden it.
        from ..deezer.lyrics import fetch_lrclib

        found = fetch_lrclib(title, artist)
        if found and found.get("text"):
            lyrics = {"artist": artist, "title": title, "value": found["text"]}
            current_app.cache.set(
                cache_key, zlib.compress(json.dumps(lyrics).encode("utf-8"), 9)
            )

    return request.formatter("lyrics", lyrics)
