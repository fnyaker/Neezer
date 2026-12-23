# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The one queue of everything fetched to disk in the background.

Deezer's tracks, YouTube's videos, any other provider's titles and podcast
episodes wait in the same line (one per app: ``of(app)``), so the order means the
same thing for all of them: what a person asked for, then what they are about to
hear, then the rest (``workload.Priority``), arrival order between equals.

A job belongs to a *lane* (the provider it asks). A lane may allow fewer jobs at
once than the queue has places, and an outage holds that lane only: the others
go on. Threads start with the first job and leave when nothing is left to do.
"""

from __future__ import annotations

import logging
import threading
import time
from collections import deque

from .deezer import workload
from .deezer.workload import Priority

logger = logging.getLogger(__name__)

# Every entry is a whole file on disk: without a bound, any account could fill
# the volume, the database's included, by asking in a loop.
LIMIT = 5000
# How long a job waits for a person's own download before going anyway: a wedged
# one slows this queue, it never stops it.
PATIENCE = 5.0
# ...looked at this often, so that a person's job never waits out the patience of
# a job that is only standing aside.
_YIELD_STEP = 0.5
# « The source is not answering » is tried again when it may be back, instead of
# draining the whole line in seconds against a closed door.
OUTAGE_RETRIES = 3
OUTAGE_WAIT_MAX = 60.0
IDLE_SECONDS = 60.0


class _Job:
    __slots__ = ("key", "outage", "patience", "priority", "run", "seat", "seats", "seq", "tries")

    def __init__(self, key, run, priority, seq, seats, patience, outage):
        self.key = key
        self.run = run
        self.priority = priority
        self.seq = seq
        self.seats = seats
        self.patience = patience
        self.outage = outage
        self.tries = 0
        self.seat = None


class Downloads:
    """``workers`` places for any job, and ``ahead`` more that only take the next
    title (``Priority.PREFETCH``): a discography being archived never delays it."""

    def __init__(self, workers=4, ahead=0, limit=LIMIT, app=None):
        self.app = app
        self.limit = limit
        self._cond = threading.Condition()
        self._places = {"any": max(1, workers), "ahead": max(0, ahead)}
        self._taken = {"any": 0, "ahead": 0}
        self._lines: dict = {}  # (priority, lane) -> deque of jobs, replaced ones included
        self._waiting: dict = {}  # (lane, ref) -> job
        self._running: dict = {}
        self._held: dict = {}  # lane -> when it may be asked again
        self._seq = 0
        self._threads = 0
        self._idle = 0
        self._stopped = False

    # -- asking ---------------------------------------------------------------

    def resize(self, workers, ahead):
        with self._cond:
            self._places = {"any": max(1, workers), "ahead": max(0, ahead)}
            self._start()
            self._cond.notify_all()

    def submit(self, lane, ref, run, priority=Priority.BULK, *, seats=None, patience=PATIENCE, outage=None):
        """Queue ``run(priority)``. ``False`` when it is refused: ``limit`` jobs at
        least as urgent are already waiting. One job per ``(lane, ref)``: asked
        again it is kept once, at the more urgent of the two.

        ``seats``: how many jobs of this lane may run at once (``None``: as many
        as there are places). ``outage(exc)``: seconds until the source is worth
        asking again, 0 when the failure is this job's own.
        """
        key, priority = (lane, str(ref)), int(priority)
        with self._cond:
            if self._stopped:
                return False
            running = self._running.get(key)
            if running is not None:
                # Under way already; still standing aside, it stops doing so.
                running.priority = min(running.priority, priority)
                self._cond.notify_all()
                return True
            known = self._waiting.get(key)
            if known is not None and known.priority <= priority:
                return True
            if known is None and self._ahead_of(priority) >= self.limit:
                logger.info("The download queue is full, %s is refused", key)
                return False
            self._seq += 1
            job = _Job(key, run, priority, self._seq, seats, patience, outage)
            self._waiting[key] = job
            self._lines.setdefault((priority, lane), deque()).append(job)
            self._start()
            self._cond.notify()
        return True

    def _ahead_of(self, priority):
        if len(self._waiting) < self.limit:
            return len(self._waiting)
        return sum(1 for j in self._waiting.values() if j.priority <= priority)

    # -- looking ----------------------------------------------------------------

    def refs(self, lane) -> set:
        """What this lane has queued or running."""
        with self._cond:
            return {r for held in (self._waiting, self._running) for l, r in held if l == lane}

    def waiting(self, lane=None) -> int:
        """How many have not started."""
        with self._cond:
            return sum(1 for l, _r in self._waiting if lane in (None, l))

    def pending(self) -> int:
        """How many are not finished, the running ones included."""
        with self._cond:
            return len(self._waiting) + len(self._running)

    def wait(self, timeout=30.0) -> bool:
        """Until everything is done (tests)."""
        with self._cond:
            return self._cond.wait_for(lambda: not self._waiting and not self._running, timeout)

    def stop(self):
        """Forget what waits and let the threads go (tests)."""
        with self._cond:
            self._stopped = True
            self._waiting.clear()
            self._lines.clear()
            self._cond.notify_all()

    # -- working ----------------------------------------------------------------

    def _start(self):
        room = sum(self._places.values()) - self._threads
        for _ in range(min(room, len(self._waiting) - self._idle)):
            self._threads += 1
            threading.Thread(target=self._work, name="download", daemon=True).start()

    def _seat_for(self, priority):
        if priority == Priority.PREFETCH and self._taken["ahead"] < self._places["ahead"]:
            return "ahead"
        return "any" if self._taken["any"] < self._places["any"] else None

    def _next(self):
        """The most urgent job that may run now, taken; else None and how long
        until a held lane opens."""
        now, opens, best, line_of = time.monotonic(), None, None, None
        for where in list(self._lines):
            line, lane = self._lines[where], where[1]
            while line and self._waiting.get(line[0].key) is not line[0]:
                line.popleft()  # asked again since, more urgently
            if not line:
                del self._lines[where]
                continue
            job = line[0]
            if self._held.get(lane, 0) > now:
                opens = min(opens or self._held[lane], self._held[lane])
                continue
            if job.seats and sum(1 for l, _r in self._running if l == lane) >= job.seats:
                continue
            if self._seat_for(job.priority) is None:
                continue
            if best is None or (job.priority, job.seq) < (best.priority, best.seq):
                best, line_of = job, line
        if best is None:
            return None, None if opens is None else opens - now
        line_of.popleft()
        del self._waiting[best.key]
        self._running[best.key] = best
        best.seat = self._seat_for(best.priority)
        self._taken[best.seat] += 1
        return best, None

    def _leave(self, job, again=False):
        """Give the place back; ``again`` puts the job back at the head of its line."""
        with self._cond:
            self._taken[job.seat] -= 1
            del self._running[job.key]
            if again and not self._stopped:
                self._waiting[job.key] = job
                self._lines.setdefault((job.priority, job.key[0]), deque()).appendleft(job)
            self._cond.notify_all()

    def _work(self):
        # Nobody ever waits on these threads: a play that needs a title now
        # downloads it on its own.
        workload.renice(10)
        while True:
            with self._cond:
                deadline = time.monotonic() + IDLE_SECONDS
                while True:
                    job, opens = (None, None) if self._stopped else self._next()
                    if job is not None:
                        break
                    left = deadline - time.monotonic()
                    if self._stopped or (left <= 0 and not self._waiting):
                        self._threads -= 1
                        return
                    self._idle += 1
                    self._cond.wait(max(0.01, min(IDLE_SECONDS if left <= 0 else left, opens or IDLE_SECONDS)))
                    self._idle -= 1
            if self._stand_aside(job):
                self._do(job)

    def _stand_aside(self, job) -> bool:
        """Everything but a person's own request waits while somebody waits on a
        download of theirs: one link, one session, one disk. False when a more
        urgent job took this one's place."""
        while job.priority > Priority.USER and job.patience > 0:
            step = min(_YIELD_STEP, job.patience)
            workload.quiet_wait(step)
            if not workload.foreground_busy():
                break
            job.patience -= step
            with self._cond:
                full = self._taken["any"] >= self._places["any"]
                sooner = any(j.priority < job.priority for j in self._waiting.values())
            if job.seat == "any" and full and sooner:
                self._leave(job, again=True)
                return False
        return True

    def _do(self, job):
        from .db import close_connection, open_connection

        again = False
        try:
            try:
                open_connection(reuse=True)
            except Exception:
                logger.debug("the download thread could not open the database", exc_info=True)
            job.run(job.priority)
        except Exception as exc:
            wait = job.outage(exc) if job.outage else 0
            again = bool(wait and wait > 0 and job.tries < OUTAGE_RETRIES)
            if again:
                job.tries += 1
                self._hold(job.key[0], min(wait, OUTAGE_WAIT_MAX))
            else:
                logger.info("Background download of %s:%s failed: %s", *job.key, exc)
        finally:
            self._check_space()
            try:
                close_connection()
            except Exception:
                logger.debug("closing the download thread's connection failed", exc_info=True)
            self._leave(job, again)

    def _hold(self, lane, seconds):
        with self._cond:
            self._held[lane] = time.monotonic() + seconds

    def _check_space(self):
        """The archive just grew: over the admin's free-space floor? One dict read
        unless a cleanup rule is set, and the only moment worth looking."""
        if self.app is None:
            return
        try:
            from .deezer import cleanup

            cleanup.maybe_run(self.app)
        except Exception:
            logger.debug("Cleanup check failed", exc_info=True)


_guard = threading.Lock()


def _sizes(app):
    conf = app.config.get("DEEZER") or {}  # where these two settings have always lived
    workers = int(conf.get("download_workers") or 4)
    ahead = int(conf.get("preload_count") or 2)
    return min(max(1, workers), 8), min(max(1, ahead), 4)


def of(app) -> Downloads:
    """This app's queue."""
    app = getattr(app, "_get_current_object", lambda: app)()  # it is read from threads
    with _guard:
        queue = getattr(app, "downloads", None)
        if queue is None:
            queue = app.downloads = Downloads(*_sizes(app), app=app)
        return queue


def configure(app) -> Downloads:
    """The same queue, with the places the configuration now asks for."""
    queue = of(app)
    queue.resize(*_sizes(queue.app))
    return queue
