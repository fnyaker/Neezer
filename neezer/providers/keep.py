# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Archiving a provider's title through its interface alone.

``base.Provider.archive`` and ``queue_archive`` land here unless a provider has
a pipeline of its own (Deezer's FLAC, YouTube's videos): ``offers`` says
what it can deliver, ``fetch`` brings the best of it, and the file is published
under the row's own path. So a provider that only implements AUDIO is archived
on a like, by the nightly sweep and by « Télécharger » with nothing to write.
"""

import logging
import os
import re
import shutil
import threading
import time
from uuid import uuid4

from .. import downloads, sources
from ..db import Track, TrackSource, db
from ..deezer import library
from ..livefile import LiveFile
from . import quality
from .errors import Gone, NotFound, ProviderHeld, ProviderUnavailable

logger = logging.getLogger(__name__)

_EXT = re.compile(r"\A[a-z0-9]{1,5}\Z")

_guard = threading.Lock()
_locks: dict = {}  # "provider:ref" -> [lock, users]


class _Exclusive:
    """One archive at a time per title, whoever asks."""

    def __init__(self, key):
        self.key = key

    def __enter__(self):
        with _guard:
            entry = _locks.setdefault(self.key, [threading.Lock(), 0])
            entry[1] += 1
        entry[0].acquire()

    def __exit__(self, *exc):
        with _guard:
            entry = _locks[self.key]
            entry[0].release()
            entry[1] -= 1
            if not entry[1]:
                del _locks[self.key]


# How long a title's failure is answered from memory: a player reloads a broken
# stream several times, and each reload was a whole new question to the source.
FAIL_SECONDS = 60
_FAILED_MOST = 1024
_failed: dict = {}  # "provider:ref" -> until (monotonic)
_live: dict = {}  # "provider:ref" -> LiveArchive

#: What a player can read from its first byte while the rest is still coming.
#: MP4 is not: its index may be at the end.
TAILABLE = frozenset({"flac", "mp3", "aac", "opus", "ogg", "wav", "webm"})


def failed_recently(provider, ref) -> int:
    """Seconds left before a title that just failed is worth asking for again."""
    with _guard:
        until = _failed.get(f"{provider.id}:{ref}", 0.0)
    return max(0, int(until - time.monotonic() + 0.999))


def _remember_failure(provider, ref):
    now = time.monotonic()
    with _guard:
        for key in [k for k, until in _failed.items() if until <= now]:
            del _failed[key]
        while len(_failed) >= _FAILED_MOST:
            _failed.pop(next(iter(_failed)))
        _failed[f"{provider.id}:{ref}"] = now + FAIL_SECONDS


def archive(app, provider, track, ref):  # noqa: ARG001 - the shape of Provider.archive
    """Bring ``track``'s file on disk from ``provider``. Idempotent. A provider
    error goes to the caller as it is: only ``Gone`` is a verdict."""
    _bring(provider, track, str(ref), provider.fetch)


def adopt(provider, track, ref, path):
    """The same from a file already fetched, which is moved."""
    _bring(provider, track, str(ref), lambda _ref, _offer, staged: shutil.move(path, staged))


def _bring(provider, track, ref, write):
    """``write(ref, offer, path)`` the title, then publish it under its row."""
    if track.path and os.path.isfile(track.path):
        return
    with _Exclusive(f"{provider.id}:{ref}"):
        row = Track.get_by_id(track.id)  # another thread may have just done it
        if os.path.isfile(row.path):
            return
        try:
            _write(provider, row, ref, write)
        except Gone:
            sources.mark_gone(row, provider.id)  # this source only, never the title
            raise
        except Exception:
            _remember_failure(provider, ref)
            raise
        with _guard:
            _failed.pop(f"{provider.id}:{ref}", None)


def _write(provider, row, ref, write):
    offer = quality.best(provider.offers(ref))
    if offer is None:
        raise ProviderUnavailable(f"{provider.id} offers nothing for {ref}", provider=provider.id)
    ext = str(offer.get("fmt") or "").lower()
    dest = os.path.splitext(row.path)[0] + "." + (ext if _EXT.match(ext) else "bin")
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    # Under a name nobody serves until it is whole and is audio.
    staged = f"{dest}.{uuid4().hex}.part"
    try:
        write(ref, offer, staged)
        note = quality.from_file(staged)
        if note is None:
            raise ProviderUnavailable(f"{provider.id} sent no audio for {ref}", provider=provider.id)
        dest = library.published_path(dest, row.id)
        os.replace(staged, dest)
    finally:
        if os.path.exists(staged):
            os.remove(staged)
    row.path = dest
    row.bitrate = note.bitrate
    row.last_modification = int(time.time())
    row.unavailable = None
    row.save(only=[Track.path, Track.bitrate, Track.last_modification, Track.unavailable])
    _keep_cover(provider, row, ref)


def _keep_cover(provider, row, ref):
    """The album's art beside its files, asked once per album: shown for good,
    whatever becomes of the source. Never a reason to lose the title."""
    folder = row.folder
    if os.path.dirname(row.path) != folder.path or os.path.isfile(
        os.path.join(folder.path, library.COVER_FILENAME)
    ):
        return
    try:
        library.save_album_cover(folder, provider.fetch_cover(ref))
    except Exception:
        logger.debug("no cover kept for %s:%s", provider.id, ref, exc_info=True)


class LiveArchive(LiveFile):
    """A title's first play: its archive, written from ``open_stream`` as the
    bytes come, so that it is heard from the first of them."""

    def __init__(self, provider):
        super().__init__()
        self._provider = provider

    def write(self, ref, offer, path):
        try:
            blocks = self._provider.open_stream(ref, offer)
        except NotImplementedError:
            # A source that only knows how to fetch: heard once it is there.
            self._provider.fetch(ref, offer, path)
            return
        with open(path, "wb", buffering=0) as fh:
            with self.cond:
                self.part, self.fmt = path, str(offer.get("fmt") or "").lower()
                self.tailable = self.fmt in TAILABLE
                self.abr = int(offer.get("bitrate") or 0)
            size = 0
            for block in blocks:
                fh.write(block)
                size += len(block)
                with self.cond:
                    self.downloaded = size
                    if self.first_byte_at is None:
                        self.first_byte_at = time.monotonic()
                    self.cond.notify_all()
        with self.cond:
            self.total = size
            self.cond.notify_all()


def start_live(provider, track, ref) -> LiveArchive:
    """The live archive of this title: the running one, or a new one on a thread
    of its own (a listener who leaves does not stop it)."""
    ref = str(ref)
    key = f"{provider.id}:{ref}"
    with _guard:
        live = _live.get(key)
        if live is not None:
            return live
        live = _live[key] = LiveArchive(provider)

    def run():
        # The row is saved on this thread: it needs a connection of its own.
        error = None
        try:
            db.connect(reuse_if_open=True)
            _bring(provider, track, ref, live.write)
        except BaseException as exc:  # noqa: BLE001 - handed to the listeners
            error = exc
        finally:
            with _guard:
                _live.pop(key, None)
            live.finish(error)
            try:
                db.close()
            except Exception:  # nosec B110 - the thread is ending either way
                pass

    threading.Thread(target=run, name=f"live-{provider.id}", daemon=True).start()
    return live


def track_of(provider_id, ref):
    """The row ``provider_id`` delivers as ``ref``, or None."""
    return (
        Track.select()
        .join(TrackSource, on=(TrackSource.track == Track.id))
        .where((TrackSource.provider == provider_id) & (TrackSource.ref == str(ref)))
        .first()
    )


def _outage(exc) -> float:
    """The source is not answering, or not answering us: when to ask again."""
    return float(exc.retry_in or 0) if isinstance(exc, ProviderUnavailable | ProviderHeld) else 0.0


def enqueue(app, provider, refs, priority) -> int:
    """Queue ``refs`` for archiving. How many were accepted: always the first
    ones, the rest found the queue full."""

    def fetch(ref):
        track = track_of(provider.id, ref)
        if track is None:
            return
        try:
            provider.archive(app, track, ref)
        except NotFound as exc:
            logger.info("%s no longer has %s: %s", provider.id, ref, exc)

    line, accepted = downloads.of(app), 0
    for ref in refs:
        if not line.submit(
            provider.id, ref, lambda _priority, ref=str(ref): fetch(ref), priority,
            seats=provider.archive_seats, outage=_outage,
        ):
            break
        accepted += 1
    return accepted
