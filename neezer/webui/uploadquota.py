# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""How much each person's uploads take, shared by their uploads in flight.

Every request measured the folder when it began and then counted alone: two of
them started together each had the whole quota for itself. The count is now one
per person for as long as an upload of theirs runs, read from the disk by the
first and dropped with the last (the disk stays the truth), and a file's size is
taken from it BEFORE it is written. Nothing is held while bytes are received or
saved.

In process memory: the server is one gunicorn worker with threads.
"""

from __future__ import annotations

import threading

_lock = threading.Lock()
_ledgers: dict = {}


class Ledger:
    """One person's bytes, disk and reservations. Used as a context manager."""

    def __init__(self, user_id):
        self.key = str(user_id)
        self._refs = 0
        self._mutex = threading.Lock()
        self._used = None

    def reserve(self, size, limit) -> bool:
        """Take ``size`` bytes; False (nothing taken) past ``limit``."""
        with self._mutex:
            if self._used + size > limit:
                return False
            self._used += size
            return True

    def adjust(self, delta) -> None:
        with self._mutex:
            self._used = max(0, self._used + delta)

    @property
    def used(self) -> int:
        with self._mutex:
            return self._used


class open_ledger:
    """``with open_ledger(user_id, measure) as ledger``: ``measure()`` reads the
    disk, and is called only when nothing of this person's is in flight."""

    def __init__(self, user_id, measure):
        self._key = str(user_id)
        self._measure = measure

    def __enter__(self) -> Ledger:
        with _lock:
            ledger = _ledgers.setdefault(self._key, Ledger(self._key))
            ledger._refs += 1
        self._ledger = ledger
        try:
            with ledger._mutex:
                if ledger._used is None:
                    ledger._used = self._measure()
        except BaseException:
            self.__exit__()
            raise
        return ledger

    def __exit__(self, *_exc):
        with _lock:
            self._ledger._refs -= 1
            if self._ledger._refs == 0:
                _ledgers.pop(self._key, None)
        return False
