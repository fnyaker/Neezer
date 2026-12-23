# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The upkeep nobody has to ask for, inside the nightly window.

The window itself is ``analysis.schedule_loop``; beside the analysis it runs,
one after the other on one thread, bringing the archived files to the current
format (``deezer/diskmigrate.py``) and completing their facts from MusicBrainz
(``enrich/backfill.py``). Both are resumable: a window that closes leaves their
cursor, and the next one carries on. They share one ``workload.Throttle``, asked
before EVERY row, so somebody pressing play stops them within one title.
"""

import logging
import threading
import time

logger = logging.getLogger(__name__)

#: Mostly network at one request a second and small file rewrites: the duty
#: cycle would only stretch the wait MusicBrainz already imposes.
THROTTLE = dict(duty=1.0, listen_quiet=45.0, max_load=0.75)

_lock = threading.Lock()
_thread = None
_throttle = None


def running():
    with _lock:
        return _thread is not None and _thread.is_alive()


def paused():
    """Why the upkeep waits right now (``Throttle.reason``), or None."""
    throttle = _throttle
    return throttle.reason if throttle is not None and running() else None


def _run(app, deadline, throttle):
    from ..deezer import diskmigrate
    from ..enrich import backfill, queue as enrich_queue

    try:
        with app.app_context():
            from ..db import close_connection, open_connection

            open_connection(reuse=True)
            try:
                files = diskmigrate.due()
                forced = diskmigrate.checkpoint_force()
            finally:
                close_connection()
        if files:
            diskmigrate.start(app, force=bool(forced), throttle=throttle, wait=True)
        if time.time() >= deadline or not enrich_queue.options().get("enabled"):
            return
        if backfill.current() is not None:
            return  # started by hand from an older app: it is the same work
        with app.app_context():
            open_connection(reuse=True)
            try:
                job = backfill.make_nightly_job(throttle)
            finally:
                close_connection()
        if job is not None:
            backfill.start(app, job).join()
    except Exception:
        logger.warning("Nightly upkeep failed", exc_info=True)


def start(app, deadline):
    """Run what is due until ``deadline`` (epoch seconds). False when the last
    window's run has not left yet: the caller asks again."""
    global _thread, _throttle
    from ..deezer.workload import Throttle

    with _lock:
        if _thread is not None and _thread.is_alive():
            return False
        _throttle = Throttle(stop=lambda: time.time() >= deadline, **THROTTLE)
        _thread = threading.Thread(
            target=_run, args=(app, deadline, _throttle), name="nightly-upkeep", daemon=True
        )
        _thread.start()
        return True
