# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A resumable job over a whole table, for the library-wide background work.

Same shape as the analysis walk (``deezer/analysis.py#_walk_library``): keyset
pagination by primary key, a cursor checkpointed in ``Meta`` after every page,
a bounded ledger of failures that names their causes, and a ``snapshot()`` a
status route can copy while the worker thread is still appending to it.
``analysis.py`` is deliberately not migrated onto this.
"""

import copy
import json
import logging
import os
import threading
import time

from .db import Meta

logger = logging.getLogger(__name__)

PAGE_SIZE = 200
#: How long a checkpoint is worth resuming from; past this, start over.
RESUME_MAX_AGE = 7 * 24 * 3600
#: Failures remembered one by one; the tally of causes is complete.
FAILURE_SAMPLE_MAX = 40


class LibraryJob:
    """``work_fn(row)`` returns None on success or a reason string for a failure
    (raising is a failure too, with the exception as the reason).

    ``select_query`` is a peewee query on one model; rows are walked in primary
    key order. ``cursor_key`` is the ``Meta`` key (32 characters at most).
    """

    def __init__(self, name, select_query, work_fn, *, cursor_key, force=False,
                 page_size=PAGE_SIZE, page_start=None, page_done=None, throttle=None):
        if len(cursor_key) > 32:
            raise ValueError("cursor_key must fit Meta.key (32 characters)")
        self.name = name
        self.query = select_query
        self.work = work_fn
        self.cursor_key = cursor_key
        self.force = bool(force)
        self.page_size = page_size
        # Called with the page's rows before the first is worked: the place to ask
        # the database once for what each of them needs, instead of once a row.
        self.page_start = page_start
        # Called with the page's rows once they are all worked and BEFORE its
        # checkpoint: the place for work batched across rows (one network call
        # for a page), so a restart never skips what was only queued.
        self.page_done = page_done
        # A ``workload.Throttle`` asked before EACH row: a job that runs by
        # itself gives way within one title, and leaves when its window closes.
        self.throttle = throttle
        self._lock = threading.Lock()
        self._stats = {
            "name": name, "running": False, "done": 0, "failed": 0,
            "failures": [], "failure_reasons": {}, "error": None,
            "finished": False,
        }
        self._stop = False

    # -- state ----------------------------------------------------------

    def snapshot(self):
        """A copy safe to serialise while the job is running."""
        with self._lock:
            return copy.deepcopy(self._stats)

    def stop(self):
        self._stop = True

    def _record_failure(self, row, reason):
        reason = str(reason or "failed")
        path = getattr(row, "path", None)
        name = os.path.basename(path) if path else str(getattr(row, "id", "?"))
        with self._lock:
            st = self._stats
            st["failed"] += 1
            tally = st["failure_reasons"]
            tally[reason] = tally.get(reason, 0) + 1
            if len(st["failures"]) < FAILURE_SAMPLE_MAX:
                st["failures"].append({
                    "id": str(getattr(row, "id", "")), "track": name, "reason": reason,
                })
            top, count = max(tally.items(), key=lambda kv: kv[1])
            st["error"] = (
                f"{name}: {reason}" if st["failed"] <= 1
                else f"{st['failed']} failed, {count}x: {top}"
            )

    def fail(self, row, reason):
        """A row the work counted as done turned out to fail (its batched part
        did, in ``page_done``)."""
        with self._lock:
            if self._stats["done"] > 0:
                self._stats["done"] -= 1
        self._record_failure(row, reason)

    def crash(self, exc):
        """The run itself failed, not a row: say so with its cause, and that it
        is over. For ``run`` and for whoever marked the job running before its
        thread got here (a failure on the way left it « running » for ever)."""
        with self._lock:
            self._stats["error"] = (f"{type(exc).__name__}: {exc}").strip(": ")[:500]
            self._stats["running"] = False

    # -- checkpoint -----------------------------------------------------

    def _pk(self):
        return self.query.model._meta.primary_key

    def _checkpoint_read(self):
        row = Meta.get_or_none(Meta.key == self.cursor_key)
        if row is None:
            return None
        try:
            state = json.loads(row.value)
            if bool(state.get("force")) != self.force:
                return None
            if time.time() - float(state.get("at") or 0) > RESUME_MAX_AGE:
                return None
            return self._pk().python_value(state["after"])
        except (ValueError, TypeError, KeyError, AttributeError):
            return None

    def _checkpoint_write(self, after):
        payload = json.dumps(
            {"after": str(after), "force": self.force, "at": time.time()}
        )
        row = Meta.get_or_none(Meta.key == self.cursor_key)
        if row is None:
            Meta.create(key=self.cursor_key, value=payload)
        else:
            row.value = payload
            row.save()

    def _checkpoint_clear(self):
        Meta.delete().where(Meta.key == self.cursor_key).execute()

    # -- run ------------------------------------------------------------

    def run(self, limit=None):
        """Walk the table. Returns the final snapshot. A ``limit`` or ``stop()``
        ends the run early and keeps the cursor so the next run resumes."""
        from .deezer.workload import quiet_wait, renice

        renice(12)  # for the life of this thread: a job thread, never a request
        with self._lock:
            self._stats["running"] = True
        try:
            pk = self._pk()
            after = self._checkpoint_read()
            if after is not None:
                logger.info("%s: resuming after %s", self.name, after)
            while True:
                query = self.query
                if after is not None:
                    query = query.where(pk > after)
                rows = list(query.order_by(pk).limit(self.page_size))
                if not rows:
                    self._checkpoint_clear()
                    with self._lock:
                        self._stats["finished"] = True
                    return self.snapshot()
                if self.page_start is not None and not self._stop:
                    self.page_start(rows)
                worked = []
                for row in rows:
                    if self._stop or (self.throttle is not None and not self.throttle.wait()):
                        self._stop = True
                        break
                    began = time.monotonic()
                    try:
                        reason = self.work(row)
                    except Exception as exc:  # one bad row never ends the job
                        logger.debug("%s: %s failed", self.name, row, exc_info=True)
                        reason = f"{type(exc).__name__}: {exc}"
                    if reason:
                        self._record_failure(row, reason)
                    else:
                        with self._lock:
                            self._stats["done"] += 1
                    worked.append(row)
                    if self.throttle is not None:
                        self.throttle.spent(time.monotonic() - began)
                if worked:
                    if self.page_done is not None:
                        self.page_done(worked)
                    after = getattr(worked[-1], pk.name)
                    self._checkpoint_write(after)
                if self._stop or (limit is not None and self._stats["done"] >= limit):
                    return self.snapshot()
                quiet_wait(1.0)  # yield to a foreground archive between pages
        except Exception as exc:
            self.crash(exc)
            raise
        finally:
            with self._lock:
                self._stats["running"] = False


def resume_if_interrupted(app, jobs):
    """Start, on a daemon thread, every job of ``jobs`` (``{cursor_key: factory}``)
    whose checkpoint is still fresh. ``factory()`` returns a ``LibraryJob``."""
    started = []
    for key, factory in jobs.items():
        job = factory()
        if job._checkpoint_read() is None:
            continue

        def target(job=job):
            with app.app_context():
                try:
                    job.run()
                except Exception as exc:
                    logger.warning("%s crashed", job.name, exc_info=True)
                    job.crash(exc)

        t = threading.Thread(target=target, name=f"job-{job.name}", daemon=True)
        t.start()
        started.append(job)
    return started
