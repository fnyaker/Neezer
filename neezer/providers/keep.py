# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Archiving a provider's title through its interface alone.

``base.Provider.archive`` and ``queue_archive`` land here unless a provider has
a path of its own (Deezer's download pool, YouTube's queue): ``offers`` says
what it can deliver, ``fetch`` brings the best of it, and the file is published
under the row's own path. So a provider that only implements AUDIO is archived
on a like, by the nightly sweep and by « Télécharger » with nothing to write.
"""

import logging
import os
import queue
import re
import threading
import time
from itertools import count
from uuid import uuid4

from .. import sources
from ..db import Track, TrackSource, db
from . import quality
from .errors import Gone, NotFound, ProviderUnavailable

logger = logging.getLogger(__name__)

QUEUE_MAX = 512  # titles waiting at once, per process: past it the caller is told
IDLE_SECONDS = 60

_EXT = re.compile(r"\A[a-z0-9]{1,5}\Z")

_guard = threading.Lock()
_locks: dict = {}  # "provider:ref" -> [lock, users]
_jobs: "queue.PriorityQueue" = queue.PriorityQueue()
_seq = count()
_pending: dict = {}  # (provider id, ref) -> the priority it waits at
_changed = threading.Condition()
_worker = None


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


def archive(app, provider, track, ref):  # noqa: ARG001 - the shape of Provider.archive
    """Bring ``track``'s file on disk from ``provider``. Idempotent. A provider
    error goes to the caller as it is: only ``Gone`` is a verdict."""
    if track.path and os.path.isfile(track.path):
        return
    with _Exclusive(f"{provider.id}:{ref}"):
        row = Track.get_by_id(track.id)  # another thread may have just done it
        if os.path.isfile(row.path):
            return
        try:
            offer = quality.best(provider.offers(ref))
        except Gone:
            sources.mark_gone(row, provider.id)  # this source only, never the title
            raise
        if offer is None:
            raise ProviderUnavailable(f"{provider.id} offers nothing for {ref}", provider=provider.id)
        ext = str(offer.get("fmt") or "").lower()
        dest = os.path.splitext(row.path)[0] + "." + (ext if _EXT.match(ext) else "bin")
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        # Under a name nobody serves until it is whole and is audio.
        staged = f"{dest}.{uuid4().hex}.part"
        try:
            try:
                provider.fetch(ref, offer, staged)
            except Gone:
                sources.mark_gone(row, provider.id)
                raise
            note = quality.from_file(staged)
            if note is None:
                raise ProviderUnavailable(f"{provider.id} sent no audio for {ref}", provider=provider.id)
            os.replace(staged, dest)
        finally:
            if os.path.exists(staged):
                os.remove(staged)
        row.path = dest
        row.bitrate = note.bitrate
        row.last_modification = int(time.time())
        row.unavailable = None
        row.save(only=[Track.path, Track.bitrate, Track.last_modification, Track.unavailable])


def track_of(provider_id, ref):
    """The row ``provider_id`` delivers as ``ref``, or None."""
    return (
        Track.select()
        .join(TrackSource, on=(TrackSource.track == Track.id))
        .where((TrackSource.provider == provider_id) & (TrackSource.ref == str(ref)))
        .first()
    )


def enqueue(app, provider, refs, priority) -> int:
    """Queue ``refs`` for archiving behind whoever is listening. How many were
    accepted: always the first ones, the rest found the queue full."""
    global _worker
    accepted = 0
    with _changed:
        for ref in refs:
            key = (provider.id, str(ref))
            waiting = _pending.get(key)
            if waiting is None and len(_pending) >= QUEUE_MAX:
                break
            if waiting is None or waiting > int(priority):
                _pending[key] = int(priority)
                _jobs.put((int(priority), next(_seq), app, provider, str(ref)))
            accepted += 1
        if _pending and (_worker is None or not _worker.is_alive()):
            _worker = threading.Thread(target=_run, name="provider-archive", daemon=True)
            _worker.start()
    return accepted


def pending(provider_id) -> int:
    with _changed:
        return sum(1 for pid, _ref in _pending if pid == provider_id)


def wait(timeout=30.0) -> bool:
    """Until the queue is empty (tests)."""
    with _changed:
        return _changed.wait_for(lambda: not _pending, timeout)


def _run():
    global _worker
    from ..deezer import workload

    workload.renice(10)
    while True:
        try:
            _priority, _n, app, provider, ref = _jobs.get(timeout=IDLE_SECONDS)
        except queue.Empty:
            with _changed:
                if _jobs.empty():
                    _worker = None
                    return
            continue
        with _changed:
            if (provider.id, ref) not in _pending:
                continue  # asked again sooner, and done since
        try:
            workload.quiet_wait(5.0)
            db.connect(reuse_if_open=True)
            track = track_of(provider.id, ref)
            if track is not None:
                provider.archive(app, track, ref)
        except NotFound as exc:
            logger.info("%s no longer has %s: %s", provider.id, ref, exc)
        except Exception as exc:
            logger.info("Background archive of %s:%s failed: %s", provider.id, ref, exc)
        finally:
            try:
                db.close()
            except Exception:
                logger.debug("closing the archive worker's connection failed", exc_info=True)
            with _changed:
                _pending.pop((provider.id, ref), None)
                _changed.notify_all()
