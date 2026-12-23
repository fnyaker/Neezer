# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The size of the archive, measured behind the screens and never in front.

Sizing the archive means reading the metadata of every file it holds. It used to
be done inside ``GET /api/storage``: the first opening after a while read them
from the disk (20 000 files on a spinning disk or a network share is minutes),
the client gave up at its own deadline, and the walk it had abandoned went on and
filled the kernel's cache — so the NEXT opening answered at once. That was the
panel that « never loads one time in two ». Two openings also meant two walks
fighting for the same disk.

Here the last measure is KEPT (``Meta``), a request only ever reads it, and one
walk at a time refreshes it on a reniced thread that steps aside whenever a
person waits for a download. Until a server has measured once, the request says
how far the first walk has got.
"""

from __future__ import annotations

import json
import logging
import os
import threading
import time
import zlib

from .db import Meta, close_connection, open_connection

logger = logging.getLogger(__name__)

META_KEY = "archive_measured"

#: A kept measure older than this is refreshed when somebody looks at it.
FRESH_SECONDS = 3600
#: …and at start-up when it is older than this, so the panel is never opened on
#: a number from last month.
BOOT_FRESH_SECONDS = 24 * 3600
#: Left to the server to finish starting before the disk is touched.
BOOT_DELAY = 60.0

_lock = threading.Lock()
_state = {"running": False, "root": None, "files": 0, "bytes": 0}


def _mark(root) -> int:
    """What ties a measure to ITS folder: another archive has another size."""
    return zlib.crc32(os.path.abspath(root).encode("utf-8", "surrogatepass"))


def kept(root) -> "dict | None":
    """The last finished measure of ``root``: ``bytes``, ``files``, ``at``."""
    row = Meta.get_or_none(Meta.key == META_KEY)
    if row is None:
        return None
    try:
        data = json.loads(row.value)
        if data["root"] != _mark(root):
            return None
        return {k: max(0, int(data[k])) for k in ("bytes", "files", "at")}
    except (ValueError, TypeError, KeyError):
        return None


def _keep(root, files, size) -> None:
    value = json.dumps(
        {"root": _mark(root), "files": files, "bytes": size, "at": int(time.time())}
    )
    if not Meta.update(value=value).where(Meta.key == META_KEY).execute():
        Meta.insert(key=META_KEY, value=value).on_conflict_ignore().execute()


def _walk(root) -> "tuple[int, int]":
    from .deezer import workload

    files = size = 0
    todo = [root]
    while todo:
        if workload.foreground_busy():
            workload.quiet_wait()
        here = todo.pop()
        try:
            with os.scandir(here) as entries:
                for entry in entries:
                    try:
                        if entry.is_dir(follow_symlinks=False):
                            todo.append(entry.path)
                            continue
                        if entry.is_dir():
                            continue
                        size += entry.stat().st_size
                    except OSError:
                        continue
                    files += 1
        except OSError:
            if here == root:
                raise  # an unmounted disk is not an empty archive
            continue
        with _lock:
            _state.update(files=files, bytes=size)
    return files, size


def _measure(root) -> None:
    """One pass, on the caller's thread. The caller holds ``running``."""
    try:
        files, size = _walk(root)
        open_connection(reuse=True)
        _keep(root, files, size)
    except Exception:
        logger.warning("Could not measure the archive", exc_info=True)
    finally:
        with _lock:
            _state["running"] = False
        try:
            close_connection()
        except Exception:  # nosec B110 - the thread's own connection, going away
            pass


def refresh(root) -> bool:
    """Start a measure on its own thread. False when one is already going."""
    with _lock:
        if _state["running"]:
            return False
        _state.update(running=True, root=_mark(root), files=0, bytes=0)

    def run():
        from .deezer import workload

        workload.renice(10)
        _measure(root)

    threading.Thread(target=run, name="archive-measure", daemon=True).start()
    return True


def read(root) -> dict:
    """What the panel shows, without touching the disk; refreshes behind.

    ``measured_at`` is 0 while no measure has ever finished: ``archive_bytes``
    is then what the running one has counted so far.
    """
    last = kept(root)
    if last is None or time.time() - last["at"] > FRESH_SECONDS:
        refresh(root)
    with _lock:
        going = _state["running"] and _state["root"] == _mark(root)
        files, size = (_state["files"], _state["bytes"]) if going else (0, 0)
    if last is None:
        # It may have ended between the two reads.
        last = None if going else kept(root)
    return {
        "archive_bytes": last["bytes"] if last else size,
        "archive_files": last["files"] if last else files,
        "measured_at": last["at"] if last else 0,
        "measuring": going,
        "measuring_files": files,
    }


def measure_at_boot(app) -> None:
    """A server that has never measured (an upgrade) does it on its own, so the
    first opening of the panel already has its number."""
    from . import archiveroot

    root = archiveroot.of(app)
    if not root:
        return

    def go():
        try:
            open_connection(reuse=True)
            last = kept(root)
        except Exception:
            logger.warning("Could not read the last measure", exc_info=True)
            return
        finally:
            try:
                close_connection()
            except Exception:  # nosec B110 - this thread's own connection
                pass
        if last is None or time.time() - last["at"] > BOOT_FRESH_SECONDS:
            refresh(root)

    timer = threading.Timer(BOOT_DELAY, go)
    timer.daemon = True
    timer.start()
