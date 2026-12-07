# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Import a playlist somebody shared (Deezer, Spotify, YouTube, Apple Music).

Pasting the link reads its tracklist (``neezer.linkimport``) and matches
every line to a sound this server can play, best source first:

1. **the library** — a file already on disk (an upload, an archived track) is
   the one answer that costs nothing and can never vanish;
2. **Deezer** — the FLAC source: its ISRC when the link gave one, else a search
   on the artist and the title. A Deezer link's own tracks ARE that answer;
3. **YouTube** — the fallback, as everywhere: a YouTube link's own video, or
   one search on YouTube Music when Deezer had nothing.

A line is only matched to something that is the same song by the replacement
sheet's own rule (``availability.match_score``: same title once versions are
set aside, same main artist, no remix/live the line did not have, the length
within 15 s), or — ``sure: false`` — to something that looks very close to it
(``closeness``, the artist credited). Anything less stays unmatched: a wrong
song in a playlist is worse than a hole.

The result is TEMPORARY: it lives in this process's memory (a job, polled) and
in the page, and plays as it is — a Deezer id or a YouTube hit plays through
``/api/stream`` like a search result. Nothing is written until the user asks
to keep it (``/save``), which makes a LOCAL playlist (not created on the Deezer
account) and queues its tracks for archiving.

All of it runs on a worker thread: one search per line is minutes for a long
playlist, and must never hold a request thread.
"""

from __future__ import annotations

import logging
import secrets
import threading
import time
import uuid
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace

from flask import current_app, jsonify, request

from .. import linkimport
from ..db import Album, Artist, Playlist, Track
from ..ratelimit import WindowLimiter
from ..utils import like_term
from . import _json_object
from . import (
    _db_tracks,
    _provider,
    _track_api,
    _valid_id,
    login_required,
    webapi,
)
from ..matching import PLAUSIBLE, _artist_names, _core_title, _fold, closeness, match_score

logger = logging.getLogger(__name__)

JOBS_MAX = 32          # jobs kept in memory (oldest finished ones go first)
JOB_TTL = 3 * 3600     # s a finished import stays listenable without saving it
RUNNING_PER_USER = 2   # imports one user may have running at once
MATCH_WORKERS = 4      # searches in flight for one import (Deezer allows ~10/s)
TITLE_MAX = 200
IMPORT_HOURLY = 10     # imports one account may start per hour

_jobs: "OrderedDict[str, dict]" = OrderedDict()
hourly = WindowLimiter(IMPORT_HOURLY, 3600)
_lock = threading.Lock()


# -- jobs ---------------------------------------------------------------------------


def _prune(now: float) -> None:
    for jid in [j for j, job in _jobs.items() if job["state"] in _FINAL and now - job["updated"] > JOB_TTL]:
        _jobs.pop(jid, None)
    while len(_jobs) > JOBS_MAX:
        victim = next((j for j, job in _jobs.items() if job["state"] in _FINAL), None)
        if victim is None:
            break
        _jobs.pop(victim)


_FINAL = ("done", "error", "saved")
_RUNNING = ("reading", "matching", "saving")


def _job_for(job_id):
    """The caller's own job, or None (another user's job does not exist)."""
    with _lock:
        job = _jobs.get(str(job_id))
    if job is None or job["user_id"] != request.webuser.id:
        return None
    return job


def _update(job, **fields):
    with _lock:
        job.update(fields)
        job["updated"] = time.time()


def _snapshot(job) -> dict:
    """What a poll reads. The item list only once it is complete: a 1000-line
    import polled every second would otherwise re-send itself as it grows."""
    with _lock:
        out = {
            k: job[k]
            for k in (
                "id", "state", "source", "source_label", "kind", "url", "name", "cover",
                "total", "truncated", "done", "matched", "error", "playlist_id",
            )
        }
        # Not while saving either: the list does not change then, and a save of a
        # long import polled every 0.7 s re-sent and re-rendered it each time.
        if job["state"] in ("done", "saved"):
            out["items"] = list(job["items"])
        out["counts"] = dict(job["counts"])
    return out


# -- matching -----------------------------------------------------------------------


def _line_track(line):
    """A tracklist line in the shape ``match_score`` / ``closeness`` read."""
    artist = SimpleNamespace(name=line["artists"][0]) if line["artists"] else None
    return SimpleNamespace(title=line["title"], duration=line["duration"], artist=artist)


def _pick(line, candidates):
    """``(candidate, sure)`` — the safest of ``candidates`` for ``line``, or None."""
    if not candidates:
        return None
    probe = _line_track(line)
    if probe.artist is not None:
        scored = [(match_score(probe, c), i, c) for i, c in enumerate(candidates)]
        scored = [x for x in scored if x[0] is not None]
        if scored:
            scored.sort(key=lambda x: (-x[0], x[1]))
            return scored[0][2], True
        artist = _fold(probe.artist.name)
        near = [
            (closeness(probe, c), i, c)
            for i, c in enumerate(candidates)
            if artist and any(artist in n or n in artist for n in _artist_names(c))
        ]
        near = [x for x in near if x[0] >= PLAUSIBLE]
        if near:
            near.sort(key=lambda x: (-x[0], x[1]))
            return near[0][2], False
        return None
    # No artist given (a page that only listed titles): the same title and the
    # same length to 3 s, and never called sure.
    core = _fold(_core_title(line["title"]))
    for c in candidates:
        d0, d1 = line["duration"], c.get("duration") or 0
        if core and core == _fold(_core_title(c.get("title"))) and d0 and d1 and abs(d0 - d1) <= 3:
            return c, False
    return None


def _query(line) -> str:
    artist = line["artists"][0] if line["artists"] else ""
    return f"{artist} {_core_title(line['title']) or line['title']}".strip()


def _local_candidates(line, visible) -> list:
    """Library rows playable without asking anybody, with a title like the line's."""
    like = like_term(_core_title(line["title"]) or line["title"])
    if like is None:
        return []
    q = (
        Track.select(Track, Album, Artist)
        .join(Album)
        .switch(Track)
        .join(Artist)
        .where(
            Track.title.contains(like)
            & (
                (Track.deezer_id.is_null(True) & Track.youtube_id.is_null(True))
                | (Track.last_modification > 0)
            )
            & Track.unavailable.is_null(True)
        )
    )
    if visible is not None:
        q = q.where(visible)
    return _db_tracks(q.order_by(Track.title).limit(25))


class _Matcher:
    """The network half of matching, shared by an import's worker threads."""

    def __init__(self, api, yt_on, store, dead):
        self.api = api
        self.yt_on = yt_on
        self.store = store
        self.dead = dead
        self.deezer_down = False
        self.yt_down = False

    def deezer(self, line):
        if self.api is None or self.deezer_down:
            return None
        from deezerpy.errors import is_transport_failure

        if line.get("isrc"):
            # Its own try: Deezer not knowing an ISRC is an error answer (800),
            # and it must leave the title search to be tried, not skip it.
            try:
                raw = self.api.get_track_by_ISRC(line["isrc"])
            except Exception as exc:
                if is_transport_failure(exc):
                    self.deezer_down = True
                    logger.info("Import: Deezer unreachable for %r", line["title"], exc_info=True)
                    return None
                raw = None
            cand = _track_api(raw) if isinstance(raw, dict) else None
            # An ISRC names one recording; the title is only checked loosely
            # (a store may spell it its own way).
            if cand and cand["deezer_id"] not in self.dead and closeness(_line_track(line), cand) >= 0.6:
                return cand, True
        try:
            seen, found = set(), None
            for query in (_query(line), _core_title(line["title"])):
                if not query or query in seen:
                    continue
                seen.add(query)
                res = self.api.search(query, limit=15) or {}
                cands = [c for c in (_track_api(r) for r in res.get("data") or []) if c]
                cands = [c for c in cands if c["deezer_id"] not in self.dead]
                found = _pick(line, cands)
                if found:
                    return found
        except Exception as exc:
            if is_transport_failure(exc):
                self.deezer_down = True  # stop paying the timeout on every line
            logger.info("Import: Deezer search failed for %r", line["title"], exc_info=True)
        return None

    def youtube(self, line):
        from ..deezer import youtube as yt
        from .youtube import hit_track

        own = line.get("yt")
        if own is not None:
            # A YouTube link's own video: kept as the fallback, no request.
            yt.remember(own, self.store)
            return hit_track(own), True
        if not self.yt_on or self.yt_down:
            return None
        try:
            hits = yt.search(_query(line), store=self.store)
        except yt.YoutubeError:
            self.yt_down = True  # held or unreachable: leave it alone for this import
            return None
        return _pick(line, [hit_track(h) for h in hits])

    def network(self, line):
        """``(track, via, sure)`` for a line the library did not have."""
        raw = line.get("raw")
        if raw is not None:  # a Deezer link: the line IS a Deezer track
            cand = _track_api(raw)
            if cand and cand["deezer_id"] not in self.dead:
                return cand, "deezer", True
        got = self.deezer(line)
        if got:
            return got[0], "deezer", got[1]
        got = self.youtube(line)
        if got:
            return got[0], "youtube", got[1]
        return None, None, False


def _public_line(line) -> dict:
    return {k: line[k] for k in ("title", "artists", "album", "duration")}


#: "Whatever the server has": what a caller that names no provider gets (a
#: test driving the worker). The routes always name the PERSON's (or None).
_SERVER = object()


def _deezer_for(user, feature):
    """The Deezer ``user`` may use for ``feature`` (their own account, the
    server's, one lent to them), or None — resolved in the request, because
    the worker has nobody to ask about. The matcher and the save used the
    server's account for anybody, whatever the grants said."""
    from ..deezer import accounts as dz_accounts

    return dz_accounts.serving(current_app._get_current_object(), user, feature)[0]


def _run_import(app, job, link, user_id, admin, provider=_SERVER):
    from ..db import close_connection, open_connection

    try:
        with app.app_context():
            open_connection(reuse=True)
            try:
                _do_import(app, job, link, user_id, admin, provider)
            finally:
                close_connection()
    except linkimport.LinkError as exc:
        _update(job, state="error", error=str(exc))
    except Exception as exc:
        logger.warning("Playlist import failed for %s", job.get("url"), exc_info=True)
        _update(job, state="error", error=f"L'import a échoué ({type(exc).__name__})")


def _session():
    from deezerpy import _Session

    return _Session()


def _do_import(app, job, link, user_id, admin, provider=_SERVER):
    from . import youtube as ytweb

    if provider is _SERVER:
        provider = getattr(app, "deezer", None)
    api = None
    if provider is not None and (getattr(provider, "available", None) is None or provider.available()):
        try:
            api = provider.dz.api
        except Exception:
            logger.info("Import: Deezer client unavailable", exc_info=True)

    session = _session()
    try:
        if link["kind"] == "short":
            link = linkimport.resolve_short(session, link)
        source = link["source"]
        if source == "deezer":
            if api is None:
                raise linkimport.LinkError(
                    "Deezer est injoignable" if provider is not None else "Deezer n'est pas configuré sur ce serveur"
                )
            playlist = linkimport.read_deezer(api, link)
        elif source == "spotify":
            playlist = linkimport.read_spotify(session, link)
        elif source == "apple":
            playlist = linkimport.read_apple(session, link)
        else:
            if not ytweb.enabled():
                raise linkimport.LinkError("YouTube est désactivé sur ce serveur")
            playlist = linkimport.read_youtube(link)
    finally:
        session.close()

    lines = playlist["tracks"]
    if not lines:
        raise linkimport.LinkError("Cette playlist est vide")
    _update(
        job,
        state="matching",
        kind=link["kind"],
        name=playlist["name"],
        cover=playlist["cover"],
        total=len(lines),
        truncated=playlist["truncated"],
    )

    visible = None if admin else (Track.owner.is_null(True) | (Track.owner == user_id))
    results = [None] * len(lines)
    rest = []
    for i, line in enumerate(lines):
        got = _pick(line, _local_candidates(line, visible))
        if got:
            results[i] = (got[0], "local", got[1])
            _progress(job, "local")
        else:
            rest.append(i)

    dead = {
        str(d)
        for (d,) in Track.select(Track.deezer_id)
        .where(Track.unavailable.is_null(False) & Track.deezer_id.is_null(False))
        .tuples()
    }
    matcher = _Matcher(api, ytweb.enabled(), getattr(app, "cache", None), dead)

    def one(i):
        try:
            from ..deezer import workload

            with workload.deezer_lane(workload.Priority.BULK):
                got = matcher.network(lines[i])
        except Exception:
            logger.info("Import: matching failed for %r", lines[i]["title"], exc_info=True)
            got = (None, None, False)
        results[i] = got
        _progress(job, got[1])

    if rest:
        with ThreadPoolExecutor(MATCH_WORKERS, thread_name_prefix="playlist-import") as pool:
            list(pool.map(one, rest))

    items = []
    for i, line in enumerate(lines):
        track, via, sure = results[i] or (None, None, False)
        items.append({"line": _public_line(line), "track": track, "via": via, "sure": bool(sure)})
    notes = []
    if matcher.deezer_down:
        notes.append("Deezer ne répondait pas : certains titres n'ont pas pu être cherchés")
    _update(job, state="done", items=items, error=" · ".join(notes) or None)


def _progress(job, via):
    with _lock:
        job["done"] += 1
        if via:
            job["matched"] += 1
            job["counts"][via] = job["counts"].get(via, 0) + 1
        job["updated"] = time.time()


# -- saving -------------------------------------------------------------------------


def _rows_for(provider, ids, user_id, admin) -> list:
    """Track rows for the kept items, in order. Same rules as adding to a
    playlist: a UUID is a library row (someone else's upload is refused) or a
    remembered YouTube hit, a number a Deezer track whose row is made now."""
    from ..deezer import archive, ids as dz_ids, library
    from . import _ensure_track_row
    from . import youtube as ytweb

    ids = [str(sid) for sid in ids]
    wanted = []
    for sid in ids:
        try:
            wanted.append(uuid.UUID(sid))
        except ValueError:
            if _valid_id(sid):
                wanted.append(dz_ids.track_uuid(sid))
    local = {}
    for i in range(0, len(wanted), 400):
        for row in Track.select().where(Track.id.in_(wanted[i : i + 400])):
            local[row.id] = row

    root, cache, out = None, library.ImportCache(), []
    for sid in ids:
        try:
            tid = uuid.UUID(sid)
        except ValueError:
            tid = None
        if tid is not None:
            row = local.get(tid)
            if row is None:
                row = ytweb.materialize(sid)
            elif row.owner_id is not None and not admin and row.owner_id != user_id:
                row = None
            if row is not None:
                out.append(row)
            continue
        if not _valid_id(sid):
            continue
        row = local.get(dz_ids.track_uuid(sid))
        if row is None and provider is not None:
            try:
                if root is None:
                    root = library.get_root_folder(provider.archive_dir)
                row = _ensure_track_row(provider, sid, root, cache)
            except Exception:
                logger.warning("Import: could not create the row for Deezer %s", sid, exc_info=True)
        if row is not None:
            out.append(row)
    return out


def _run_save(app, job, ids, title, user_id, admin, provider=_SERVER):
    from ..db import PlaylistMember, User, close_connection, db, open_connection
    from ..deezer import backfill

    try:
        with app.app_context():
            open_connection(reuse=True)
            try:
                if provider is _SERVER:
                    provider = getattr(app, "deezer", None)
                rows = _rows_for(provider, ids, user_id, admin)
                if not rows:
                    raise RuntimeError("no playable track")
                with db.atomic():
                    pl = Playlist.create(user=User[user_id], name=title, comment=_comment(job))
                    PlaylistMember.create(
                        playlist=pl, user=User[user_id], role="owner", added=pl.created
                    )
                    pl.add_many(rows)
                if admin:
                    try:
                        backfill.archive_tracks(app, rows, event="on_playlist_add")
                    except Exception:
                        logger.info("Import: archiving the saved playlist failed", exc_info=True)
                _update(job, state="saved", playlist_id=str(pl.id), saved=len(rows))
            finally:
                close_connection()
    except Exception as exc:
        logger.warning("Saving imported playlist failed", exc_info=True)
        _update(job, state="done", error=f"L'enregistrement a échoué ({type(exc).__name__})")


def _comment(job) -> str:
    return f"Importée depuis {job['source_label']}"[:255]


# -- routes -------------------------------------------------------------------------


def _start(target, args, name):
    app = args[0]

    def work():
        if not app.testing:
            try:
                from ..deezer import workload

                workload.renice()
            except Exception:
                logger.debug("Import: renice failed", exc_info=True)
        target(*args)

    worker = threading.Thread(target=work, name=name, daemon=True)
    worker.start()
    if app.testing:
        worker.join()  # tests read the outcome straight after the request


def start_link(text, user):
    """Start reading + matching a pasted link, as ``user``. ``(status,
    payload)``: the job's id, or the cause in words (``missing_url``,
    ``invalid_link``, ``deezer_unavailable``, ``import_running``). Only the
    parsed id of a link is ever fetched, never the pasted text
    (``linkimport``)."""
    if not isinstance(text, str) or not text.strip():
        return 400, {"error": "missing url", "code": "missing_url"}
    link = linkimport.parse(text)
    if link is None:
        return 400, {
            "error": "Lien non reconnu : colle le lien d'une playlist Deezer, Spotify, YouTube ou Apple Music",
            "code": "invalid_link",
        }
    if link["source"] == "deezer":
        provider = _provider()
        if provider is None:
            return 400, {
                "error": "Deezer n'est pas configuré sur ce serveur",
                "code": "deezer_unavailable",
            }
    else:
        # Another service's link is matched against the library, YouTube and —
        # only for somebody who may search it — Deezer.
        provider = _deezer_for(user, "search")

    now = time.time()
    with _lock:
        _prune(now)
        running = sum(1 for j in _jobs.values() if j["user_id"] == user.id and j["state"] in _RUNNING)
        if running >= RUNNING_PER_USER:
            return 429, {
                "error": "Un import est déjà en cours, attends qu'il finisse",
                "code": "import_running",
            }
        # Counted only now: a start refused just above spent one of the hour's
        # ten, and retrying while two imports ran locked the person out.
        allowed, retry_after = hourly.allow(f"u:{user.id}")
        if not allowed:
            return 429, {
                "error": "Trop d'imports lancés : réessaie dans un moment.",
                "code": "rate_limited",
                "retry_in": retry_after,
            }
        jid = secrets.token_urlsafe(12)
        job = {
            "id": jid,
            "user_id": user.id,
            "state": "reading",
            "source": link["source"],
            "source_label": linkimport.LABELS[link["source"]],
            "kind": link["kind"],
            "url": linkimport.find_url(text),
            "name": None,
            "cover": None,
            "total": 0,
            "truncated": False,
            "done": 0,
            "matched": 0,
            "counts": {},
            "items": [],
            "error": None,
            "playlist_id": None,
            "created": now,
            "updated": now,
        }
        _jobs[jid] = job
    app = current_app._get_current_object()
    args = (app, job, link, user.id, bool(user.admin), provider)
    _start(_run_import, args, "playlist-import")
    return 200, {"id": jid}


def snapshot(job_id, user_id):
    """A job of ``user_id``, as a poll reads it, or None (somebody else's job
    does not exist)."""
    with _lock:
        job = _jobs.get(str(job_id))
    if job is None or job["user_id"] != user_id:
        return None
    return _snapshot(job)


def newest_running(user_id):
    """The caller's newest import still running, in the shape a poll reads
    (no items, no link), or None."""
    with _lock:
        live = [
            j for j in _jobs.values() if j["user_id"] == user_id and j["state"] in _RUNNING
        ]
        if not live:
            return None
        job = max(live, key=lambda j: j["created"])
        return {
            "id": job["id"],
            "state": job["state"],
            "source": job["source"],
            "source_label": job["source_label"],
            "kind": job["kind"],
            "name": job["name"],
            "total": job["total"],
            "truncated": job["truncated"],
            "done": job["done"],
            "matched": job["matched"],
            "error": job["error"],
            "counts": dict(job["counts"]),
        }


@webapi.route("/import/playlist", methods=["POST"])
@login_required
def import_playlist_start():
    """Start reading + matching a shared link. ``{url}`` → ``{id}`` (a job)."""
    data = request.get_json(silent=True)
    text = data.get("url") if isinstance(data, dict) else None
    status, payload = start_link(text, request.webuser)
    response = jsonify(payload)
    response.status_code = status
    if status == 429:
        response.headers["Retry-After"] = "5"
    return response


@webapi.route("/import/playlist/<job_id>")
@login_required
def import_playlist_status(job_id):
    job = _job_for(job_id)
    if job is None:
        return jsonify({"error": "not found"}), 404
    return jsonify(_snapshot(job))


@webapi.route("/import/playlist/<job_id>/save", methods=["POST"])
@login_required
def import_playlist_save(job_id):
    """Keep an import as a local playlist. ``{title?, keep?: [item index]}``
    (every matched line when ``keep`` is absent)."""
    job = _job_for(job_id)
    if job is None:
        return jsonify({"error": "not found"}), 404
    data = _json_object()
    with _lock:
        if job["state"] != "done":
            return jsonify({"error": "not ready", "state": job["state"]}), 409
        items = job["items"]
        keep = data.get("keep")
        if keep is None:
            picked = [it for it in items if it["track"]]
        elif isinstance(keep, list):
            idx = []
            for k in keep[: len(items)]:
                if isinstance(k, int) and not isinstance(k, bool) and 0 <= k < len(items) and k not in idx:
                    idx.append(k)
            picked = [items[k] for k in idx if items[k]["track"]]
        else:
            return jsonify({"error": "bad keep"}), 400
        if not picked:
            return jsonify({"error": "Aucun titre à enregistrer"}), 400
        title = data.get("title")
        title = " ".join(title.split())[:TITLE_MAX] if isinstance(title, str) else ""
        title = title or (job["name"] or "Playlist importée")[:TITLE_MAX]
        ids = [it["track"]["deezer_id"] for it in picked]
        job["state"] = "saving"
        job["error"] = None
        job["updated"] = time.time()
    user = request.webuser
    app = current_app._get_current_object()
    # A Deezer row is made (and later archived) through the account this
    # person may stream with, like adding a title to a playlist — or not made.
    args = (app, job, ids, title, user.id, bool(user.admin), _deezer_for(user, "stream"))
    _start(_run_save, args, "playlist-import-save")
    return jsonify({"ok": True})
