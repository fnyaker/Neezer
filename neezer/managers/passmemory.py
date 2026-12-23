# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A password argon2 has JUST accepted, for the Subsonic ``p=`` path alone.

Those clients send the password with every request, each cover included, and a
verification is 64 MB and ~140 ms of CPU. What is kept for five minutes is a
fact, « this password opens this stored hash », under
scrypt(user id | stored hash | password, salt: a random key of this process),
~2 ms: cheap for a request, still slow for who would guess from a memory dump.

* The stored hash is the one the request itself read: a password changed, in any
  worker or by hand in the database, is another key, so nothing to invalidate.
* The time runs from the verification, never from the last use.
* A refusal is never kept: a wrong password costs argon2 every time.
* It says nothing about the ACCOUNT: disabled, deleted, its rights and the rate
  limiter are still read by whoever calls.
* A forked worker starts with its own key and nothing kept.
"""

import hashlib
import os
import secrets
import threading
import time
from collections import OrderedDict

KEPT = 300.0
MOST = 256
_WAIT = 10.0  # for another request's verification of the same password


class PassMemory:
    def __init__(self):
        self._forget()

    def _forget(self):
        self._key = secrets.token_bytes(32)
        self._lock = threading.Lock()
        self._until = OrderedDict()  # digest -> when it ends
        self._checking = {}  # digest -> the Event of who verifies it

    def _digest(self, *fields):
        said = b""
        for field in fields:
            raw = field.encode("utf-8", "surrogatepass")
            said += len(raw).to_bytes(8, "big") + raw
        return hashlib.scrypt(said, salt=self._key, n=1024, r=8, p=1, dklen=32)

    def _known(self, digest):
        """Under the lock."""
        until = self._until.get(digest)
        if until is None:
            return False
        if time.monotonic() >= until:
            del self._until[digest]
            return False
        self._until.move_to_end(digest)
        return True

    def accepts(self, user_id, stored, password, verify):
        """Whether ``password`` opens ``stored``: remembered, or ``verify()``.

        The first requests of a phone come together: one verifies, the others
        wait. When it refused, each verifies for itself."""
        digest = self._digest(str(user_id), stored, password)
        with self._lock:
            if self._known(digest):
                return True
            other = self._checking.get(digest)
            if other is None:
                mine = self._checking[digest] = threading.Event()
        if other is not None:
            other.wait(_WAIT)
            with self._lock:
                if self._known(digest):
                    return True
            return verify()
        began = time.monotonic()
        try:
            accepted = verify()
            if accepted:
                self._keep(digest, began + KEPT)
            return accepted
        finally:
            with self._lock:
                self._checking.pop(digest, None)
            mine.set()

    def _keep(self, digest, until):
        now = time.monotonic()
        with self._lock:
            for old in [d for d, end in self._until.items() if end <= now]:
                del self._until[old]
            self._until[digest] = until
            self._until.move_to_end(digest)
            while len(self._until) > MOST:
                self._until.popitem(last=False)


memory = PassMemory()
if hasattr(os, "register_at_fork"):
    os.register_at_fork(after_in_child=memory._forget)
