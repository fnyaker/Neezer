# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The library-wide catch-up: every archived track not yet tried (or whose try
is old enough to be worth another), through the same decision as the queue."""

import json
import logging
import threading

from peewee import fn

from ..db import Meta, Track, TrackEnrichment
from ..libjob import LibraryJob
from . import queue as _queue

logger = logging.getLogger(__name__)

CURSOR_KEY = "enrich_cursor"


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


def resume_if_interrupted(app):
    """Restart the catch-up a restart cut, as the run it was: a forced run
    resumes forced (its checkpoint is only read by a job of the same kind).
    The job is the module's live one, so ``current()`` shows it."""
    force = _checkpoint_force()
    if force is None:
        return []
    job = make_job(force=force)
    if job._checkpoint_read() is None:
        return []
    start(app, job)
    return [job]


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
    """The catch-up in flight (started here or resumed at boot), or None."""
    with _live_lock:
        live = _live
    return live[0] if live is not None and live[1].is_alive() else None


def start(app, job):
    """Run ``job`` on a thread. ONE catch-up walks the library at a time: they
    share a cursor, and two would overwrite each other's checkpoint and ask
    every track twice. A job still in flight (resumed at boot, say) is asked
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
