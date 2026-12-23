# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The library-wide catch-up: every archived track not yet tried (or whose try
is old enough to be worth another), through the same decision as the queue."""

import json
import logging
import threading

from peewee import JOIN, fn

from ..db import Meta, Track, TrackEnrichment, now
from ..libjob import LibraryJob
from . import queue as _queue

logger = logging.getLogger(__name__)

CURSOR_KEY = "enrich_cursor"
#: Failed asks in a row that mean the service, not the titles.
UNREACHABLE_STREAK = 5


def _archived():
    return (Track.last_modification > 0) & Track.unavailable.is_null(True)


def make_job(force=False):
    def work(track):
        status, method, reason = _queue.enrich_track(track, force=force)
        # A track MusicBrainz does not know is an answer, not a failure; only a
        # failed ask is, and it is named by its cause.
        return reason if status == "error" else None

    return LibraryJob(
        "enrich", Track.select().where(_archived()), work,
        cursor_key=CURSOR_KEY, force=force,
    )


def run(app, job):
    from ..db import close_connection, open_connection

    with app.app_context():
        try:
            open_connection(reuse=True)
            job.run()
        except Exception as exc:
            logger.warning("Enrichment catch-up crashed", exc_info=True)
            job.crash(exc)
        finally:
            try:
                close_connection()
            except Exception:
                logger.debug("enrich: closing the connection failed", exc_info=True)


def _checkpoint_force():
    """The ``force`` of the run a checkpoint was left by, or None without one."""
    row = Meta.get_or_none(Meta.key == CURSOR_KEY)
    if row is None:
        return None
    try:
        return bool(json.loads(row.value).get("force"))
    except (ValueError, TypeError, AttributeError):
        return None


def _due():
    """Never tried, or tried long enough ago to be worth another ask: the rule
    of ``queue._fresh`` in SQL, so a night on a finished library reads nothing."""
    at = now()
    retry = (
        TrackEnrichment.track.is_null(True)
        | ((TrackEnrichment.status == "error") & (TrackEnrichment.tried <= at - _queue.ERROR_RETRY))
        | ((TrackEnrichment.status == "nomatch") & (TrackEnrichment.tried <= at - _queue.NOMATCH_RETRY))
    )
    return (
        Track.select(Track)
        .join(TrackEnrichment, JOIN.LEFT_OUTER, on=(TrackEnrichment.track == Track.id))
        .where(_archived() & retry)
    )


def make_nightly_job(throttle):
    """What a night has to ask, or None. A forced run left half-way (asked from
    an older app, cut by a restart) is finished as the run it was."""
    forced = _checkpoint_force()
    if forced:
        job = make_job(force=True)
        if job._checkpoint_read() is None:
            forced = False  # too old to be worth resuming
    if not forced:
        job = make_job()
        job.query = _due()
    job.throttle = throttle
    job.work = _until_unreachable(job)
    count = job.query.count()
    if not count:
        return None
    job._stats["total"] = count
    return job


def _until_unreachable(job):
    """MusicBrainz out of reach is no verdict on the titles: after a few in a row
    the night ends there instead of marking the whole library as failed."""
    work = job.work
    streak = 0

    def one(track):
        nonlocal streak
        reason = work(track)
        streak = streak + 1 if reason else 0
        if streak >= UNREACHABLE_STREAK:
            job.stop()
        return reason

    return one


def total():
    return Track.select().where(_archived()).count()


def coverage():
    """How the archived library stands: counts by status, and by method for
    what was found, plus the tracks never tried."""
    q = (
        TrackEnrichment.select(
            TrackEnrichment.status, TrackEnrichment.method, fn.COUNT(TrackEnrichment.track)
        )
        .group_by(TrackEnrichment.status, TrackEnrichment.method)
        .tuples()
    )
    status, found = {}, {}
    for st, method, n in q:
        status[st] = status.get(st, 0) + n
        if st == "done":
            found[method] = found.get(method, 0) + n
    tried = sum(status.values())
    return {
        "status": status, "found": found, "tried": tried,
        "untried": max(0, total() - tried),
    }


_live_lock = threading.Lock()
_live = None  # (job, thread) of the catch-up in flight


def current():
    """The catch-up in flight (asked by hand or the night's), or None."""
    with _live_lock:
        live = _live
    return live[0] if live is not None and live[1].is_alive() else None


def last():
    """The catch-up in flight, else the last one of this server's life, or None."""
    with _live_lock:
        return _live[0] if _live is not None else None


def start(app, job):
    """Run ``job`` on a thread. ONE catch-up walks the library at a time: they
    share a cursor, and two would overwrite each other's checkpoint and ask
    every track twice. A job still in flight (the night's, say) is asked
    to stop at the end of its page, and this one takes over from its cursor."""
    global _live

    def target(previous):
        if previous is not None and previous[1].is_alive():
            previous[0].stop()
            previous[1].join()
        run(app, job)

    with _live_lock:
        thread = threading.Thread(
            target=target, args=(_live,), name="enrich-backfill", daemon=True
        )
        _live = (job, thread)
        thread.start()
    return thread
