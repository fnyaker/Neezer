# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Every genre's average vector, kept from one opening to the next.

A prototype is the mean of the vectors of the tracks tagged with a genre, each a
file next to its sound. The whole table used to be rebuilt from the disk as soon
as the last reading was FIVE SECONDS old, inside the request that opens « Donner
un genre » : 1 500 tagged tracks were 1 500 files read for every single track the
sheet was opened on (1 to 1.6 s on a fast SSD, a minute on a disk that seeks),
and one tag applied threw everything away again.

What is held here: a genre is read again only when ITS tracks changed — one tag
moves one genre. The table is written next to the extractor's model, so a restart
reads nothing either, and a request that would have to read many files is served
the table in hand while a reniced thread brings it up to date.
"""

from __future__ import annotations

import base64
import hashlib
import json
import logging
import math
import os
import struct
import tempfile
import threading
import time

logger = logging.getLogger(__name__)

#: How long the list of tagged tracks (one query) is not asked for again.
TTL = 5.0
#: The most files a request reads itself: one genre after a tag, not a library.
INLINE_FILES = 64
FILE_NAME = "genre-prototypes.json"
BOOT_DELAY = 90.0

_lock = threading.Lock()  # guards the three below; never held over a disk read
_genres: "dict[str, tuple[str, int, list]]" = {}  # name -> (signature, n, centroid)
_touched: "set[str]" = set()  # tracks whose vector was rewritten since
_view = {"at": 0.0, "data": None, "matrix": None}
_work = threading.Lock()  # one reading of the vectors at a time
_loaded_from = None


def _tracks() -> "dict[str, list[tuple[str, str]]]":
    """{genre: [(track id, what identifies its vector)]}, from the database."""
    from peewee import JOIN

    from ..db import GenreTag, Track, TrackAnalysis, TrackTag

    rows = (
        TrackTag.select(GenreTag.name, Track.id, Track.path, TrackAnalysis.embed_version)
        .join(Track)
        .switch(TrackTag)
        .join(GenreTag)
        .switch(Track)
        .join(TrackAnalysis, JOIN.LEFT_OUTER, on=(TrackAnalysis.track == Track.id))
        .tuples()
    )
    out: dict = {}
    for name, tid, path, version in rows:
        out.setdefault(name, []).append((str(tid), f"{tid}|{version or 0}|{path}"))
    return out


def _signature(tracks) -> str:
    digest = hashlib.sha256()
    for _tid, mark in sorted(tracks):
        digest.update(mark.encode("utf-8", "surrogatepass") + b"\n")
    return digest.hexdigest()[:24]


def _unit(vec):
    n = math.sqrt(sum(v * v for v in vec))
    return None if n <= 1e-9 else [v / n for v in vec]


def _average(track_ids, gate=None):
    """``(n, centroid or None)`` over the tracks that have a usable vector."""
    from ..db import Track
    from . import embedding as emb

    try:
        import numpy as np
    except ImportError:
        np = None
    total, n = None, 0
    for i in range(0, len(track_ids), 200):
        for track in Track.select().where(Track.id.in_(track_ids[i : i + 200])):
            if gate is not None:
                gate()
            vec = emb.common_part(emb.load_embedding(track))
            if vec is None:
                continue
            # Unit vectors: a loud track must not pull the prototype by its
            # magnitude, which is no genre signal.
            if np is not None:
                u = np.asarray(vec, dtype=np.float64)
                length = float(np.linalg.norm(u))
                if length <= 1e-9:
                    continue
                total = u / length if total is None else total + u / length
            else:
                u = _unit(vec)
                if u is None:
                    continue
                total = u if total is None else [a + b for a, b in zip(total, u)]
            n += 1
    if total is None:
        return 0, None
    return n, _unit(total.tolist() if np is not None else total)


# -- the copy on the disk ----------------------------------------------------


def _file():
    from . import embedding as emb

    dirs = emb.model_dirs()
    return os.path.join(dirs[0], FILE_NAME) if dirs else None


def _load() -> None:
    """Once per place: what the last process had worked out."""
    global _loaded_from
    path = _file()
    with _lock:
        if path is None or path == _loaded_from:
            return
        _loaded_from = path
    try:
        with open(path, encoding="utf-8") as fp:
            stored = json.load(fp)["genres"]
        got = {}
        for name, (sig, n, blob) in stored.items():
            raw = base64.b64decode(blob)
            got[name] = (sig, int(n), list(struct.unpack(f"<{len(raw) // 4}f", raw)) or None)
    except FileNotFoundError:
        return
    except Exception:
        logger.warning("genre: the kept prototypes are unreadable, reading again", exc_info=True)
        return
    with _lock:
        for name, entry in got.items():
            _genres.setdefault(name, entry)


def _store() -> None:
    path = _file()
    if path is None:
        return
    with _lock:
        genres = dict(_genres)
    body = {
        name: [sig, n, base64.b64encode(struct.pack(f"<{len(c or ())}f", *(c or ()))).decode()]
        for name, (sig, n, c) in genres.items()
    }
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=os.path.dirname(path), suffix=".part")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fp:
                json.dump({"genres": body}, fp)
            os.replace(tmp, path)
        except BaseException:
            os.unlink(tmp)
            raise
    except OSError:
        logger.debug("genre: could not keep the prototypes", exc_info=True)


# -- the table ----------------------------------------------------------------


def _publish(names) -> None:
    """The view served from now on: the genres that still have a tagged track."""
    with _lock:
        for gone in [name for name in _genres if name not in names]:
            del _genres[gone]
        data = {
            name: {"centroid": c, "n": n} for name, (_s, n, c) in _genres.items() if c is not None
        }
        _view.update(at=time.monotonic(), data=data or None, matrix=None)


def _stale(tracks):
    """The genres to read again, and what their signature will be."""
    out = {}
    with _lock:
        for name, rows in tracks.items():
            sig = _signature(rows)
            held = _genres.get(name)
            if held is None or held[0] != sig or any(tid in _touched for tid, _m in rows):
                out[name] = sig
    return out


def _read(tracks, stale, gate=None) -> None:
    for name, sig in stale.items():
        ids = [tid for tid, _m in tracks[name]]
        with _lock:
            _touched.difference_update(ids)
        n, centroid = _average(ids, gate)
        with _lock:
            _genres[name] = (sig, n, centroid)
    with _lock:
        # An untagged track's vector moves no prototype.
        _touched.intersection_update(tid for rows in tracks.values() for tid, _m in rows)
    _publish(tracks)
    if stale:
        _store()


def table(wait=True):
    """``{genre: {centroid, n}}``, or None when there is nothing to say.

    ``wait=False`` is a request's: past ``INLINE_FILES`` files to read, it is
    given the table in hand (None the very first time) and the reading happens
    behind."""
    with _lock:
        if _view["at"] > 0 and time.monotonic() - _view["at"] < TTL:
            return _view["data"]
    _load()
    tracks = _tracks()
    stale = _stale(tracks)
    if not wait and sum(len(tracks[name]) for name in stale) > INLINE_FILES:
        _publish(tracks)
        _behind()
        with _lock:
            return _view["data"]
    if not stale:
        _publish(tracks)
    elif _work.acquire(blocking=wait):
        try:
            # Another thread may have read them while this one queued.
            _read(tracks, _stale(tracks))
        finally:
            _work.release()
    with _lock:
        return _view["data"]


def similarities(u, wait=True):
    """[(genre, cosine)] of a unit vector against every prototype, or None."""
    data = table(wait)
    if not data:
        return None
    try:
        import numpy as np
    except ImportError:
        np = None
    if np is None:
        return [
            (name, sum(a * b for a, b in zip(row["centroid"], u)))
            for name, row in data.items()
            if len(row["centroid"]) == len(u)
        ]
    with _lock:
        matrix = _view["matrix"] if _view["data"] is data else None
    if matrix is None:
        by_width: dict = {}
        for name, row in data.items():
            by_width.setdefault(len(row["centroid"]), []).append(name)
        matrix = {
            width: (names, np.asarray([data[n]["centroid"] for n in names]))
            for width, names in by_width.items()
        }
        with _lock:
            if _view["data"] is data:
                _view["matrix"] = matrix
    names, rows = matrix.get(len(u), ((), None))
    if not names:
        return None
    return list(zip(names, (float(v) for v in rows @ np.asarray(u))))


def look_again() -> None:
    """A tag changed: the next reader asks which genre, and reads that one."""
    with _lock:
        _view["at"] = 0.0


def touched(track_id) -> None:
    """This track's vector was written again (``embedding.save_embedding``)."""
    with _lock:
        _touched.add(str(track_id))
        _view["at"] = 0.0


def _bring_up_to_date() -> None:
    from ..db import close_connection, open_connection
    from . import workload

    def gate():
        if workload.foreground_busy():
            workload.quiet_wait()

    try:
        workload.renice(10)
        open_connection(reuse=True)
        _load()
        tracks = _tracks()
        _read(tracks, _stale(tracks), gate)
    except Exception:
        logger.warning("genre: could not refresh the prototypes", exc_info=True)
    finally:
        _work.release()
        try:
            close_connection()
        except Exception:  # nosec B110 - the thread's own connection, going away
            pass


def _behind() -> bool:
    """Start the reading on its own thread; False when one is going."""
    if not _work.acquire(blocking=False):
        return False
    try:
        threading.Thread(target=_bring_up_to_date, name="genre-prototypes", daemon=True).start()
    except BaseException:
        _work.release()
        raise
    return True


def warm_at_boot() -> None:
    """The first opening after a restart or an upgrade finds its table ready."""
    timer = threading.Timer(BOOT_DELAY, _behind)
    timer.daemon = True
    timer.start()
