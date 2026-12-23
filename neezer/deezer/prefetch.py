# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What Deezer puts in the download queue (``neezer/downloads.py``).

The next tracks of what somebody opened or plays, the tracks and episodes asked
for by id, and everything a like or a sweep archives. Fetching reuses
``ensure_archived`` (idempotent and locked per track id), so a job in flight and
a live play never download the same track twice.
"""

from __future__ import annotations

import logging
import os.path

from deezerpy._circuit import breaker
from deezerpy.errors import is_transport_failure

from .. import downloads
from .workload import Priority, deezer_lane

logger = logging.getLogger(__name__)

LANE = "deezer"
EPISODES = "episode"

# The Deezer hosts whose circuit being open means "wait, it will come back".
_OUTAGE_HOSTS = ("www.deezer.com", "api.deezer.com")


def _outage_wait() -> float:
    """Seconds until Deezer is worth asking again, or 0 if it already is.

    Retrying is only ever worth it while a circuit is open — that is the one
    case where we know the failure is temporary AND know when it ends. Without
    the wait the queue would spin (an open circuit fails instantly); without
    the zero case it would wait on failures that a retry cannot fix.
    """
    return max(breaker.retry_after(h) for h in _OUTAGE_HOSTS)


def _outage(exc) -> float:
    return _outage_wait() if is_transport_failure(exc) else 0.0


# How long the next track waits for a person's own download before going anyway:
# it must still be there when the current one ends.
_NEXT_YIELD_S = 2.0


def queue_episode(line, provider, episode_id, priority=Priority.BULK) -> bool:
    """One podcast episode, from its own host. ``provider()`` when its turn comes."""
    eid = str(episode_id)

    def run(order):
        from ..db import PodcastEpisode
        from .archive import ensure_episode_archived

        with deezer_lane(order):
            ensure_episode_archived(provider(), PodcastEpisode[eid])

    return line.submit(EPISODES, eid, run, priority, outage=_outage)


class DeezerPrefetcher:
    def __init__(self, provider, workers=2, dl_workers=4, limit=downloads.LIMIT, app=None):
        self.provider = provider
        self.app = app
        # The app's own line; one apart for a prefetcher that has no app (tests).
        self.queue = downloads.of(app) if app is not None else downloads.Downloads(
            dl_workers, workers, limit
        )

    def _live(self):
        """The provider of the moment: an ARL saved while titles wait replaces it."""
        return getattr(self.app, "deezer", None) or self.provider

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

        def run(priority):
            from ..db import Track
            from .archive import ensure_archived

            with deezer_lane(priority):
                ensure_archived(self._live(), Track[tid])

        self.queue.submit(
            LANE, track.deezer_id, run, Priority.PREFETCH, patience=_NEXT_YIELD_S, outage=_outage
        )

    def enqueue_many(self, tracks, limit: int) -> None:
        n = 0
        for t in tracks:
            if n >= limit:
                break
            self.enqueue(t)
            n += 1

    def download_ids(self, deezer_ids, priority: int = Priority.BULK) -> int:
        """Queue Deezer track ids for full background archiving.

        Returns how many were actually accepted — the caller reports that back,
        so a client that overruns the queue sees it instead of silently
        believing everything is downloading.

        `priority` says WHY, not how urgent (see ``workload.Priority``): the
        track the player is about to need goes ahead of the thousand a
        "download this playlist" queued behind it.
        """
        return self._all(deezer_ids, lambda did: self.queue.submit(
            LANE, did, lambda order: self._track(did, order), priority, outage=_outage
        ))

    def download_episode_ids(self, episode_ids, priority: int = Priority.BULK) -> int:
        """Queue podcast episode UUIDs for background archiving. Returns count."""
        return self._all(
            episode_ids, lambda eid: queue_episode(self.queue, self._live, eid, priority)
        )

    @staticmethod
    def _all(refs, submit) -> int:
        n = 0
        for ref in filter(None, map(str, refs)):
            if not submit(ref):
                break
            n += 1
        return n

    def _track(self, did, priority):
        from .archive import ensure_archived, find_local_track, import_track

        provider = self._live()
        with deezer_lane(priority):
            # The row first (no network): Deezer is asked for the metadata of a
            # title that is genuinely new only.
            ensure_archived(provider, find_local_track(did) or import_track(provider, did))

    @property
    def download_pending(self) -> int:
        return self.queue.waiting()
