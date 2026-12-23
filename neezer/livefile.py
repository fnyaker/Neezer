# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A file heard while it is being written: one download, any number of readers.

The first play of a title is its archive: the download writes the file once, on a
thread of its own, and whoever listens follows it. A listener who leaves cancels
nothing, a second one joins. An open descriptor survives the rename that
publishes the file (POSIX), so a reader never notices the end.
"""

import os
import threading
import time

from .providers.errors import ProviderUnavailable

STALL_SECONDS = 30  # a file that has not grown for this long is given up by its readers
BLOCK = 65536


class LiveFile:
    #: What a reader raises when the bytes stop: its body is cut, never ended as
    #: if it were whole.
    Cut = ProviderUnavailable

    def __init__(self):
        self.cond = threading.Condition()
        self.part = None  # the file being written
        self.fmt = ""  # what it holds ("webm", "flac"...)
        self.tailable = False  # it reads from its first byte on, unfinished
        self.abr = 0  # the source's kbit/s, as it says
        self.downloaded = 0
        self.total = None  # the final size, once the last byte is there
        self.done = False
        self.error = None
        self.started = time.monotonic()
        self.first_byte_at = None

    def finish(self, error=None) -> None:
        with self.cond:
            self.done = True
            self.error = error
            self.cond.notify_all()

    def wait_start(self, timeout=None, tail=True) -> str:
        """Block until there is something to answer with: ``"tail"`` (bytes are
        there and more come: ``open_tail``), ``"done"`` (the file is archived),
        ``"failed"`` (``error``), or ``"waiting"`` when ``timeout`` passed first.
        ``tail=False`` waits for the end."""
        deadline = None if timeout is None else time.monotonic() + timeout
        with self.cond:
            while True:
                if self.done:
                    return "failed" if self.error is not None else "done"
                if tail and self.tailable and self.part and self.downloaded > 0:
                    return "tail"
                left = None if deadline is None else deadline - time.monotonic()
                if left is not None and left <= 0:
                    return "waiting"
                self.cond.wait(left if left is not None else 1.0)

    def open_tail(self):
        """The file, opened from its first byte, or None when it is already gone
        (published in between)."""
        with self.cond:
            path = self.part
        try:
            return open(path, "rb", buffering=0)  # noqa: SIM115 - the tail owns it
        except (OSError, TypeError):
            return None

    def tail(self, fh, stall=STALL_SECONDS):
        """Every byte, as it is written; ends with the last. Raises ``Cut`` when
        the download failed, was restarted under its reader or went silent."""
        pos = 0
        quiet_since = time.monotonic()
        try:
            while True:
                data = fh.read(BLOCK)
                if data:
                    pos += len(data)
                    quiet_since = time.monotonic()
                    yield data
                    continue
                with self.cond:
                    if self.total is not None and pos >= self.total:
                        return
                    if self.done and self.error is not None:
                        raise self.Cut(f"the download failed: {self.error}")
                    if self.done and self.total is None:
                        raise self.Cut("the download ended without its last byte")
                    try:
                        size = os.fstat(fh.fileno()).st_size
                    except OSError:
                        size = pos
                    if size < pos:
                        raise self.Cut("the download was restarted under its reader")
                    if size > pos:
                        continue
                    if time.monotonic() - quiet_since > stall:
                        raise self.Cut(f"the download stalled for {stall} s")
                    self.cond.wait(0.5)
        finally:
            fh.close()
