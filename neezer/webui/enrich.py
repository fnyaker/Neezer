# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The button that completes the library's facts from MusicBrainz.

Admin-only, a worker and a poll, like the other library jobs: nothing here holds
a request, and nothing here reaches MusicBrainz — the worker does, at its pace.
"""

import threading

from flask import current_app, jsonify, request

from ..db import now
from ..enrich import backfill, queue as enrich_queue
from . import _json_object
from . import admin_required, login_required, webapi

def _truthy(value):
    return str(value).strip().lower() in ("1", "true", "yes", "on")


_lock = threading.Lock()
_job = None
_started = None


def _snapshot():
    with _lock:
        job, started = _job, _started
    if job is None or not job.snapshot()["running"]:
        # A catch-up resumed at boot was not started by this route: it is the
        # live one all the same, and the screen must say it is running.
        job = backfill.current() or job
    snap = job.snapshot() if job is not None else {"running": False}
    snap["started"] = started
    snap["coverage"] = backfill.coverage()
    opts = enrich_queue.options()
    snap["enabled"] = bool(opts.get("enabled"))
    from ..enrich import acoustid

    snap["acoustid"] = acoustid.available(opts.get("acoustid_key"))
    return snap


@webapi.route("/enrich/backfill", methods=["POST"])
@login_required
@admin_required
def enrich_backfill_start():
    global _job, _started
    data = _json_object()
    force = _truthy(data.get("force")) or _truthy(request.args.get("force"))
    with _lock:
        live = backfill.current()
        if live is not None and live.snapshot()["running"]:
            _job = live
        elif _job is None or not _job.snapshot()["running"]:
            _job = backfill.make_job(force=force)
            _started = now().isoformat()
            # Running from the first poll: the thread is only inside run() a
            # moment later and the poll must not see a gap.
            _job._stats["running"] = True
            _job._stats["total"] = backfill.total()
            backfill.start(current_app._get_current_object(), _job)
    return jsonify({"ok": True, **_snapshot()})


@webapi.route("/enrich/backfill")
@login_required
@admin_required
def enrich_backfill_status():
    return jsonify(_snapshot())
