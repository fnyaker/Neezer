# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Background pre-fetching of upcoming Deezer tracks.

When a client opens an album/playlist or plays a track, the next few not-yet
archived Deezer tracks are queued and fetched ahead of time by a small pool of
worker threads, so playback of the following track starts instantly. Fetching
reuses ``ensure_archived`` (idempotent and locked per track id), so a prefetch
in flight and a live play never download the same track twice.
"""

from __future__ import annotations

import itertools
import logging
import os.path
import queue
import threading
import time

from deezerpy._circuit import breaker
from deezerpy.errors import is_transport_failure

from .workload import Priority, deezer_lane, quiet_wait, renice

logger = logging.getLogger(__name__)

# The Deezer hosts whose circuit being open means "wait, it will come back".
_OUTAGE_HOSTS = ("www.deezer.com", "api.deezer.com")


def _outage_wait() -> float:
    """Seconds until Deezer is worth asking again, or 0 if it already is.

    Retrying is only ever worth it while a circuit is open — that is the one
    case where we know the failure is temporary AND know when it ends. Without
    the wait the worker would spin (an open circuit fails instantly); without
    the zero case it would sleep on failures that a retry cannot fix.
    """
    return max(breaker.retry_after(h) for h in _OUTAGE_HOSTS)

# When Deezer stops answering, the download queue would otherwise drain in
# seconds — every entry failing instantly against the open circuit — and the
# whole backlog of "archive this because you just starred it" would be lost to a
# blip. So an item whose failure was "Deezer is not answering" is retried after
# the breaker's own cooldown instead of being thrown away.
_MAX_OUTAGE_RETRIES = 3
_MAX_OUTAGE_WAIT = 60.0


# How long the next-track worker waits for a person's own download before
# going anyway (see ``_worker``).
_NEXT_YIELD_S = 2.0


class DeezerPrefetcher:
    def __init__(
        self,
        provider,
        workers: int = 2,
        max_queue: int = 256,
        dl_workers: int = 4,
        max_download_queue: int = 5000,
        app=None,
    ):
        self.provider = provider
        # Only used to check the free-space floor after a download: the archive
        # can only cross it right after we have grown it, so that is the one
        # moment worth looking (no timer anywhere).
        self.app = app
        self._queue: queue.Queue = queue.Queue(maxsize=max_queue)
        self._seen: set = set()
        self._lock = threading.Lock()
        self._workers = []
        for _ in range(max(1, workers)):
            t = threading.Thread(target=self._worker, name="deezer-prefetch", daemon=True)
            t.start()
            self._workers.append(t)

        # Separate queue for explicit "download this playlist now" requests
        # (archive the whole thing ahead of any playback). Served by a small
        # POOL of workers so a full album/playlist downloads several tracks at
        # once instead of trickling through a single thread — each track is
        # still serialized per id by ``ensure_archived``'s per-track lock, so
        # parallel workers never fetch the same track twice.
        #
        # BOUNDED: it used to have no maxsize, and every entry means a full FLAC
        # (20-60 MB) landing on disk, so any logged-in account could loop
        # POST /api/download and fill the volume — taking the database and the
        # transcode cache down with it. Past the cap, extra ids are refused and
        # reported back to the caller instead of being queued.
        #
        # PRIORITISED, because one queue serves three different urgencies. "Play
        # this now" (a client that disconnected mid-stream), "you will hear this
        # in three minutes" and "you starred an artist, here is 400 albums" were
        # served strictly in arrival order — so pressing play during a
        # discography archive put you behind four hundred albums. Smallest first,
        # ties broken by arrival so equal priorities stay FIFO.
        self._dl_queue: queue.PriorityQueue = queue.PriorityQueue(
            maxsize=max_download_queue
        )
        self._dl_seq = itertools.count()
        for _ in range(max(1, dl_workers)):
            dl = threading.Thread(
                target=self._dl_worker, name="deezer-download", daemon=True
            )
            dl.start()
            self._workers.append(dl)

    def enqueue(self, track) -> None:
        """Queue a single Track for background archiving (best-effort)."""
        if track is None or not getattr(track, "deezer_id", None):
            return
        try:
            if os.path.isfile(track.path):
                return
        except (TypeError, ValueError):
            return
        tid = track.id
        with self._lock:
            if tid in self._seen:
                return
            self._seen.add(tid)
        try:
            self._queue.put_nowait(tid)
        except queue.Full:
            with self._lock:
                self._seen.discard(tid)

    def enqueue_many(self, tracks, limit: int) -> None:
        n = 0
        for t in tracks:
            if n >= limit:
                break
            self.enqueue(t)
            n += 1

    def _offer(self, item, priority: int) -> bool:
        """Queue one download, or refuse it when the queue is full."""
        try:
            self._dl_queue.put_nowait((int(priority), next(self._dl_seq), item))
            return True
        except queue.Full:
            logger.info("Download queue full, dropping %s", item)
            return False

    def download_ids(self, deezer_ids, priority: int = Priority.BULK) -> int:
        """Queue Deezer track ids for full background archiving.

        Returns how many were actually accepted — the caller reports that back,
        so a client that overruns the queue sees it instead of silently
        believing everything is downloading.

        `priority` says WHY, not how urgent (see ``workload.Priority``): the
        track the player is about to need goes ahead of the thousand a
        "download this playlist" queued behind it.
        """
        n = 0
        for did in deezer_ids:
            did = str(did)
            if not did:
                continue
            if not self._offer(did, priority):
                break
            n += 1
        return n

    def download_episode_ids(self, episode_ids, priority: int = Priority.BULK) -> int:
        """Queue podcast episode UUIDs for background archiving. Returns count.

        Shares the download queue with tracks; the worker tells the two apart by
        shape (a bare string is a Deezer track id, a tuple is tagged).
        """
        n = 0
        for eid in episode_ids:
            eid = str(eid)
            if not eid:
                continue
            if not self._offer(("episode", eid), priority):
                break
            n += 1
        return n

    @property
    def download_pending(self) -> int:
        return self._dl_queue.qsize()

    def _dl_worker(self) -> None:
        from ..db import PodcastEpisode, db
        from .archive import (
            ensure_archived,
            ensure_episode_archived,
            find_local_track,
            import_track,
        )

        # Archiving is never what somebody is waiting on — a stream that needs a
        # track NOW downloads it on its own thread. So this one runs behind
        # everything else the box is doing.
        renice(10)
        try:
            db.connect(reuse_if_open=True)
        except Exception:  # pragma: no cover - connection setup best-effort
            logger.debug("Download queue could not open the database", exc_info=True)

        while True:
            priority, _seq, item = self._dl_queue.get()
            try:
                if item is None:
                    return
                # Everything below a person's own tap stands down while somebody
                # is waiting on a download of their own — BULK and PREFETCH both:
                # they share one link, one Deezer session and one (often
                # mechanical) disk, and the track about to play is (b), the
                # tapped one is (a). Bounded, so a wedged foreground download
                # slows this queue rather than stopping it; at rest this worker
                # still runs flat out (quiet_wait returns at once).
                if priority >= Priority.PREFETCH:
                    quiet_wait(5.0)
                with deezer_lane(priority):
                    for attempt in range(_MAX_OUTAGE_RETRIES + 1):
                        try:
                            if isinstance(item, tuple):  # ("episode", uuid)
                                _, eid = item
                                ensure_episode_archived(self.provider, PodcastEpisode[eid])
                            else:
                                # Cheap DB lookup first (no network): if we already
                                # imported this track, reuse the row and let
                                # ensure_archived skip the audio when the file is on
                                # disk — so an already-archived track costs nothing.
                                # Only hit Deezer for metadata when it is genuinely new.
                                track = find_local_track(item) or import_track(
                                    self.provider, item
                                )
                                ensure_archived(self.provider, track)
                            break
                        except Exception as exc:
                            wait = _outage_wait() if is_transport_failure(exc) else 0.0
                            if wait <= 0.0:
                                # Either a real failure for this item, or a transport
                                # failure with no Deezer outage behind it (a podcast
                                # host that won't resolve, say). Nothing suggests a
                                # retry in a second would land differently.
                                raise  # reported on one line below
                            if attempt >= _MAX_OUTAGE_RETRIES:
                                logger.info(
                                    "Giving up on %s while Deezer is down (%s); the "
                                    "nightly sweep will pick it up", item, exc,
                                )
                                break
                            time.sleep(min(wait, _MAX_OUTAGE_WAIT))
            except Exception as exc:
                logger.info("Background download failed for %s: %s", item, exc)
            finally:
                self._check_space()
                self._dl_queue.task_done()

    def _check_space(self) -> None:
        """The archive just grew — is it now over the admin's free-space floor?

        A no-op (one dict read) unless a cleanup rule is configured.
        """
        if self.app is None:
            return
        try:
            from . import cleanup

            cleanup.maybe_run(self.app)
        except Exception:  # pragma: no cover - never break the worker loop
            logger.debug("Cleanup check failed", exc_info=True)

    def _worker(self) -> None:
        from ..db import Track, db
        from .archive import ensure_archived

        renice(10)
        try:
            db.connect(reuse_if_open=True)
        except Exception:  # pragma: no cover - connection setup best-effort
            logger.debug("Prefetch worker could not open the database", exc_info=True)

        while True:
            tid = self._queue.get()
            try:
                if tid is None:
                    return
                track = Track[tid]
                # The track that plays NEXT (b) stands down while somebody is
                # waiting on the one they tapped (a): two full downloads would
                # split the one link. Short and bounded: the next track must
                # still be there when the current one ends, and nothing but a
                # person's own download (never bulk work) delays it.
                quiet_wait(_NEXT_YIELD_S)
                with deezer_lane(Priority.PREFETCH):
                    ensure_archived(self.provider, track)
                self._check_space()
            except Exception as exc:
                logger.info("Prefetch failed for track %s: %s", tid, exc)
            finally:
                with self._lock:
                    self._seen.discard(tid)
                self._queue.task_done()
