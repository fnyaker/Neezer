"""One answer for the same question asked twice in a row, or at the same time.

A page of the catalogue is read again within seconds all the time: the album is
opened, then archived because it was starred; a search is run again when the
person comes back to it; two devices open the same playlist together. Each of
those was a full round trip for an answer the server had just been given.

``Memo.read`` keeps a parsed answer for a few seconds and lets concurrent
identical reads share ONE request. Three rules:

- **Only an answer is kept.** A failure is handed to the callers that were
  waiting on that very request, and forgotten: the next one asks again.
- **Nobody waits on somebody less urgent.** A caller joins a request in flight
  only when that request's lane is at least as urgent as its own; a person's tap
  never queues behind a background job's place in the limiter.
- **Every caller gets its own copy**, so what one of them does to it is its own.
"""

import json
import threading
from collections import OrderedDict
from time import monotonic

from deezerpy._throttle import current_priority

MAX_ENTRIES = 256
MAX_BYTES = 4 * 1024 * 1024
#: A longer list is not kept: copying it would cost more than it saves.
MAX_ROWS = 500
#: How long a caller waits on another's request before sending its own. Above
#: the network budget of one call, so it only ends a wait that went wrong.
JOIN_WAIT = 30.0


class _Flight:
    __slots__ = ("lane", "done", "body", "error")

    def __init__(self, lane):
        self.lane = lane
        self.done = threading.Event()
        self.body = None
        self.error = None


def _rows(result):
    data = result.get("data") if isinstance(result, dict) else None
    return len(data) if isinstance(data, list) else 0


class Memo:
    def __init__(self):
        self._lock = threading.Lock()
        self._kept = OrderedDict()  # key -> (until, body)
        self._bytes = 0
        self._flights = {}

    def read(self, key, ttl, fetch):
        """``fetch()``'s answer, or the one given to the same ``key`` less than
        ``ttl`` seconds ago."""
        lane = current_priority()
        with self._lock:
            hit = self._kept.get(key)
            if hit is not None:
                if monotonic() < hit[0]:
                    return json.loads(hit[1])
                self._drop(key)
            flight = self._flights.get(key)
            joined = flight is not None and flight.lane <= lane
            if not joined:
                flight = self._flights[key] = _Flight(lane)
        if joined:
            flight.done.wait(JOIN_WAIT)
            if flight.error is not None:
                raise flight.error
            if flight.body is not None:
                return json.loads(flight.body)
            return fetch()
        try:
            result = fetch()
            if _rows(result) <= MAX_ROWS:
                try:
                    flight.body = json.dumps(result)
                except (TypeError, ValueError):  # not a decoded answer: not kept
                    return result
                self._keep(key, ttl, flight.body)
            return result
        except Exception as exc:
            flight.error = exc
            raise
        finally:
            with self._lock:
                if self._flights.get(key) is flight:
                    del self._flights[key]
            flight.done.set()

    def sweep(self):
        """Let go of what is past its time."""
        with self._lock:
            self._sweep()

    def _sweep(self):
        """Under the lock."""
        at = monotonic()
        for key in [k for k, (until, _body) in self._kept.items() if until <= at]:
            self._drop(key)

    def _keep(self, key, ttl, body):
        with self._lock:
            self._sweep()
            self._drop(key)
            self._kept[key] = (monotonic() + ttl, body)
            self._bytes += len(body)
            while len(self._kept) > MAX_ENTRIES or self._bytes > MAX_BYTES:
                self._drop(next(iter(self._kept)))

    def _drop(self, key):
        """Under the lock."""
        old = self._kept.pop(key, None)
        if old is not None:
            self._bytes -= len(old[1])
