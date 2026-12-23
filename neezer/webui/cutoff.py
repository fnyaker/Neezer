# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A public link that is cut stops the stream it already opened.

The link is read again while the body goes out: an answer started before the cut
went on to its last byte, minutes of music for a slow reader, hours for a live
one. The body is then cut, never ended as if it were whole.

Whoever listens through a link is a person listening: the night's jobs stand
aside for them (``workload.Throttle``) as they do for the app's own player.
"""

import time

from flask import current_app

from ..db import close_connection, open_connection
from ..deezer import workload
from ..livefile import LiveFile

#: Seconds between two looks at the link, per stream: one indexed row.
EVERY = 2.0


class _Guarded:
    # A class, not a generator: closing a generator that never started (a HEAD)
    # would leave the file under it open.
    def __init__(self, app, body, alive):
        self.app, self.body, self.alive = app, body, alive
        self.chunks = iter(body)
        self.checked = time.monotonic()

    def __iter__(self):
        return self

    def __next__(self):
        chunk = next(self.chunks)
        if time.monotonic() - self.checked >= EVERY:
            self.checked = time.monotonic()
            if not self._alive():
                raise LiveFile.Cut("the link was cut")
            workload.touch_listening()
        return chunk

    def _alive(self):
        with self.app.app_context():
            opened = open_connection(True)
            try:
                return bool(self.alive())
            finally:
                if opened:
                    close_connection()

    def close(self):
        close = getattr(self.body, "close", None)
        if close is not None:
            close()


def guarded(answer, alive):
    """``answer``, a public link's audio, cut once ``alive()`` says no."""
    resp = current_app.make_response(answer)
    if resp.status_code in (200, 206) and (resp.is_streamed or resp.direct_passthrough):
        workload.touch_listening()
        resp.response = _Guarded(current_app._get_current_object(), resp.response, alive)
    return resp
