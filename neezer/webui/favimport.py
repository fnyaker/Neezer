# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Hearts put on a Deezer playlist this server does not hold yet.

The playlist has to be imported before anything can be starred. Each such heart
used to start a thread of its own, unbounded, whose failure only reached the
log: the heart was lit on the screen and gone at the next load, with no word
about it.

Here: a few workers, one entry per person and playlist, a bounded queue, and
every entry in ``Meta`` until it is done, so a restart resumes it and a failure
stays, with its cause, until the person takes the heart back or tries again.
"""

from __future__ import annotations

import hashlib
import json
import logging
import queue
import threading

from flask import jsonify, request
from peewee import OperationalError

from ..db import Meta, StarredPlaylist, User, close_connection, now, open_connection
from . import _log_deezer_failure, login_required, webapi

logger = logging.getLogger(__name__)

WORKERS = 2
#: Waiting imports, for one person and for the server. Past it the route answers
#: 429 instead of promising something it queued nowhere.
PER_USER_MAX = 50
QUEUE_MAX = 500

KEY_PREFIX = "favpl:"
#: ``Meta.value`` holds 256 characters, JSON included.
VALUE_MAX = 256
TITLE_MAX = 80

#: The library is written by one import at a time: two at once lock each other
#: out of SQLite. The listing, which is the long part, is fetched outside.
_write_lock = threading.Lock()
#: Somebody else's write can still be in the way.
WRITE_TRIES = 3

_lock = threading.Lock()
_queue: queue.Queue = queue.Queue()
_threads: list = []
_waiting: dict = {}  # key -> user id, queued or running


class Full(Exception):
    """No room for one more import."""


def _key(user_id, deezer_id) -> str:
    digest = hashlib.sha256(f"{user_id}|{deezer_id}".encode()).hexdigest()
    return KEY_PREFIX + digest[: 32 - len(KEY_PREFIX)]


def _write(key, entry) -> None:
    def dump():
        return json.dumps(entry, ensure_ascii=False, separators=(",", ":"))

    # A quote takes two characters once written: PostgreSQL refuses the 257th.
    while len(value := dump()) > VALUE_MAX and entry.get("t"):
        entry = {**entry, "t": entry["t"][:-8]}
    if not Meta.update(value=value).where(Meta.key == key).execute():
        if Meta.get_or_none(Meta.key == key) is None:
            Meta.create(key=key, value=value)


def _read(key) -> "dict | None":
    row = Meta.get_or_none(Meta.key == key)
    try:
        entry = json.loads(row.value) if row is not None else None
    except ValueError:
        return None
    return entry if isinstance(entry, dict) and entry.get("u") and entry.get("d") else None


def _entries():
    for (key,) in Meta.select(Meta.key).where(Meta.key.startswith(KEY_PREFIX)).tuples():
        entry = _read(key)
        if entry is not None:
            yield key, entry


def request_import(app, user_id, deezer_id, title) -> None:
    """Queue the import behind this heart; raises ``Full`` when there is no room."""
    key = _key(user_id, deezer_id)
    with _lock:
        queued = key in _waiting
        if not queued:
            mine = sum(1 for uid in _waiting.values() if uid == str(user_id))
            if mine >= PER_USER_MAX or len(_waiting) >= QUEUE_MAX:
                raise Full()
            _waiting[key] = str(user_id)
    try:
        # Written even when queued: the heart may have been taken back and put
        # again before its turn.
        _write(key, {"u": str(user_id), "d": str(deezer_id), "t": (title or "")[:TITLE_MAX]})
    except BaseException:
        if not queued:
            with _lock:
                _waiting.pop(key, None)
        raise
    if not queued:
        _enqueue(app, key)


def cancel(user_id, deezer_id) -> None:
    """The heart was taken back: the import it waits for has no more reason."""
    Meta.delete().where(Meta.key == _key(user_id, deezer_id)).execute()


def _enqueue(app, key) -> None:
    with _lock:
        while len(_threads) < WORKERS:
            thread = threading.Thread(
                target=_worker, name=f"favorite-import-{len(_threads)}", daemon=True
            )
            _threads.append(thread)
            thread.start()
    _queue.put((app, key))


def _worker() -> None:
    from ..deezer import workload

    # Behind every tap, on the server's CPU and in the Deezer lanes alike.
    workload.renice()
    while True:
        app, key = _queue.get()
        try:
            workload.quiet_wait(30.0)
            with app.app_context():
                open_connection(reuse=True)
                try:
                    # Again when the heart was taken back and put once more
                    # while this ran.
                    while True:
                        run(app, key)
                        with _lock:
                            entry = _read(key)
                            if entry is None or entry.get("e"):
                                _waiting.pop(key, None)
                                break
                finally:
                    close_connection()
        except Exception:
            logger.warning("Favourite import worker failed", exc_info=True)
        finally:
            with _lock:
                _waiting.pop(key, None)
            _queue.task_done()


def run(app, key) -> bool:
    """Import and star one entry; True when done, the cause kept otherwise."""
    entry = _read(key)
    if entry is None:
        return False  # taken back while it waited
    try:
        user = User.get_or_none(User.id == entry["u"])
        if user is not None:
            star_when_there(app, user, entry["d"], entry.get("t"), still=lambda: _read(key))
    except Exception as exc:
        _log_deezer_failure("import of favourited playlist %s failed", entry["d"], exc=exc)
        if _read(key) is not None:
            _write(key, {**entry, "e": _cause(exc)})
        return False
    Meta.delete().where(Meta.key == key).execute()
    return True


class NoAccount(Exception):
    """Nothing here may ask Deezer for this person any more."""


def _cause(exc) -> str:
    """The cause as the person reads it (French, like every message shown)."""
    from deezerpy.errors import DeezerError, is_transport_failure

    from ..deezer.provider import DeezerError as ProviderError

    if isinstance(exc, NoAccount):
        return "Aucun compte Deezer ne peut importer cette playlist"
    if is_transport_failure(exc):
        return "Deezer est injoignable"
    if isinstance(exc, (DeezerError, ProviderError)):
        return "Deezer refuse cette playlist : elle est privée ou supprimée"
    if isinstance(exc, OperationalError):
        return "La base de données était occupée"
    return f"Import impossible ({type(exc).__name__})"


def star_when_there(app, user, deezer_id, title, provider=None, still=None) -> None:
    """Import the playlist into the library, then star it for ``user``.
    ``still`` says whether the heart is still wanted once it is there."""
    from ..deezer import accounts
    from ..deezer import ids as dz_ids
    from ..deezer.importer import DeezerImporter

    if provider is None:
        provider, _anonymous = accounts.serving(app, user, "stream")
        if provider is None:
            raise NoAccount()
    raw = provider.get_playlist_tracks(deezer_id)
    if not title:
        page = provider.dz.gw.get_playlist_page(deezer_id)
        title = ((page or {}).get("DATA") or {}).get("TITLE") or "Playlist"
    for left in reversed(range(WRITE_TRIES)):
        if still is not None and not still():
            return
        try:
            with _write_lock:
                row, _ = DeezerImporter(provider, user.name)._materialize_playlist(
                    dz_ids.playlist_uuid(deezer_id), title, deezer_id, raw
                )
                if still is not None and not still():
                    return
                # The star is a write like the rows it follows: left outside, a
                # busy database lost the heart of a playlist just imported.
                if not StarredPlaylist.select().where(
                    StarredPlaylist.user == user, StarredPlaylist.starred == row
                ).exists():
                    StarredPlaylist.create(user=user, starred=row, date=now())
            return
        except OperationalError:
            if not left:
                raise
            logger.debug("Favourite import: the database is busy, once more")


def resume(app) -> int:
    """Queue again what a restart cut; what had failed waits for the person."""
    count = 0
    for key, entry in list(_entries()):
        if entry.get("e"):
            continue
        with _lock:
            if key in _waiting:
                continue
            _waiting[key] = str(entry["u"])
        _enqueue(app, key)
        count += 1
    return count


def resume_later(app, delay=45) -> None:
    """``resume`` once the server is up, on a thread of its own."""

    def go():
        import time

        time.sleep(delay)
        with app.app_context():
            try:
                open_connection(reuse=True)
                resume(app)
            except Exception:
                logger.warning("Could not resume the favourite imports", exc_info=True)
            finally:
                close_connection()

    threading.Thread(target=go, name="favorite-import-resume", daemon=True).start()


@webapi.route("/favorites/pending")
@login_required
def favorites_pending():
    """The caller's hearts still waiting for their playlist, or that failed."""
    mine = str(request.webuser.id)
    out = [
        {
            "deezer_id": entry["d"],
            "title": entry.get("t") or None,
            "state": "failed" if entry.get("e") else "waiting",
            "error": entry.get("e"),
        }
        for _key_, entry in _entries()
        if entry["u"] == mine
    ]
    return jsonify({"pending": out})
