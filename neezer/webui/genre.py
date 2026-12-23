# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The tagging studio's API: your genre vocabulary, your labels, your model.

The shape of the feature, because it is not the obvious one: the big audio model
is FROZEN and only ever turns a track into a vector (see
``neezer/deezer/embedding.py``). What the studio trains — in the browser, in
milliseconds, with no framework — is a small head from those vectors to the
user's own genre names. This module hands the browser the vectors and the
labels, takes the trained head back, and serves it to the analysis.

Writes are admin-only, deliberately: there is ONE model trained from these
labels, so two users disagreeing about what counts as hardtekk would be training
it against itself.
"""

from __future__ import annotations

import json
import logging
import os
import random as _random
import threading
import time

from uuid import UUID

from flask import current_app, jsonify, request
from peewee import JOIN, IntegrityError

from ..db import (
    Album,
    Artist,
    GenreModel,
    GenreTag,
    Track,
    TrackAnalysis,
    TrackTag,
    db,
    now,
)
from ..loggable import loggable
from ..numparse import read_int
from . import _json_object
from . import _is_admin, _valid_id, admin_required, login_required, webapi

logger = logging.getLogger(__name__)

EMBED_BATCH_MAX = 200
CANDIDATE_MAX = 100
# How many archived rows one candidates request will look at. Generous enough
# that a normal library fills the page on the first pass, small enough that a
# pathological one cannot turn the request into a table scan.
CANDIDATE_SCAN_MAX = 4000
# The window the uncertainty ranking looks at. Wider on purpose: the most
# INFORMATIVE examples are not the most PLAYED ones, so a ranking drawn from the
# top of the play-count order would only ever re-rank the music that least needs
# tagging. Still bounded — this is a scroll position, not a table walk.
CANDIDATE_SCAN_ACTIVE = 12000
#: How long ONE candidates request may spend building its pool. A ranking over
#: the rows it could afford inside a second and a half is a good ranking; a page
#: that never arrives is not one at all.
CANDIDATE_BUDGET = 1.5
#: A track with no vector costs a disk read to discover that, so the miss is
#: remembered too — but only briefly, because the backfill is out there creating
#: exactly these files while the studio is open.
CANDIDATE_MISS_TTL = 120.0
_PRED_CACHE_MAX = 30000
# A head for a 1280-d extractor and fifty genres is ~130 KB of base64. A big
# two-layer MLP (2x512) is ~2.5 MB. Eight megabytes is far past anything
# legitimate and stops a bad request from being a memory problem.
MODEL_MAX_BYTES = 8 * 1024 * 1024
METRICS_MAX_BYTES = 2 * 1024 * 1024  # a 226-genre confusion matrix is ~0.3 MB
ARCHETYPES = ("sustain", "voice", "groove", "hard", "rock")

# -- the extractor's self-test job -------------------------------------------
# Verifying a freshly uploaded model means decoding several of the operator's
# own tracks and comparing halves — far too slow to hold a request thread, so it
# runs in a worker and the studio polls it, exactly like the archive sweep.
_extractor_lock = threading.Lock()
_extractor_job = {
    "running": False,
    "started": None,
    "ok": None,
    "result": None,
    "progress": [],
    "error": None,
}
EXTRACTOR_TEST_TRACKS = 6
EXTRACTOR_TEST_LOG_MAX = 12


def _extractor_status() -> dict:
    """What the studio needs to know about the extractor."""
    from ..deezer import embedding as emb

    usable = emb.available() and bool(emb.model_path())
    # A model that is present but will not load (a wrong file, an input the
    # front-end cannot feed) is the one failure that otherwise shows up as
    # thousands of per-track failures, so the studio says so up front. But it
    # asks WITHOUT waiting: loading a 40 MB ONNX graph is seconds, and doing it
    # on the thread serving this request is what made the studio's first visit
    # take most of a minute to paint. The probe reports what is known and loads
    # in the background; the page shows "vérification…" and asks again.
    probe = emb.session_probe() if usable else {"state": "ok", "error": None}
    # A loader's own message quotes a path or the runtime's internals, and it is
    # already in the server log: the page only needs to know what to do.
    session_error = None
    if probe.get("error"):
        session_error = (
            "the model could not be loaded; see the server log"
            if emb.model_path()
            else "no model file; upload it in the genre studio or set [deezer] embed_model"
        )
    return {
        "available": usable,
        "reason": emb.why_unavailable(),
        "dim": emb.EMBED_DIM,
        "version": emb.EMBED_VERSION,
        "onnxruntime": emb.onnxruntime_available(),
        "model": emb.model_info(),
        "uploadable": emb.can_write_model(),
        "session_state": probe["state"],
        "session_error": session_error,
        # Where to get the exact export the front-end needs, so the studio never
        # has to say "find the model file yourself".
        "model_url": emb.MODEL_URL,
    }


#: What an extractor upload may be refused for, in the words the studio shows.
#: Only these constants are echoed: a loader's message may quote a path or the
#: runtime's internals, and it stays in the server log.
_EXTRACTOR_REFUSALS = (
    "the extractor must be a .onnx file",
    "no writable models directory is configured",
    "file too large",
    "empty file",
    "the model exposes no input",
)


def _extractor_refusal(err) -> str:
    for message in _EXTRACTOR_REFUSALS:
        if err == message:
            return message
    if err and err.startswith("this model expects "):
        return "the model expects a different input shape"
    return "the extractor could not be installed"


def _extractor_job_json() -> dict:
    with _extractor_lock:
        return dict(_extractor_job)


def _reset_extractor_job() -> None:
    """Forget a previous verdict when the model it judged is replaced or gone."""
    with _extractor_lock:
        if _extractor_job["running"]:
            return
        _extractor_job.update(
            started=None, ok=None, result=None, progress=[], error=None
        )


# -- the embedding backfill job ----------------------------------------------
# The slow one: every archived track without a vector is decoded and run through
# the model — minutes on a small library, hours on a large one. So it is a
# worker the studio polls, exactly like the extractor's self-test and the
# archive sweep, and for the same reason: a request must never be what starts a
# long decode, because the answer would arrive long after it mattered while
# holding a thread.
_embed_lock = threading.Lock()
_embed_job = {
    "running": False,
    "started": None,
    "finished": None,
    "force": False,
    "workers": 1,
    "total": 0,
    "scanned": 0,
    "done": 0,
    "skipped": 0,
    "failed": 0,
    "error": None,
    # Which tracks failed and why — see webui/analysis.py for why a counter on
    # its own is not a report anybody can act on.
    "failures": [],
    "failure_reasons": {},
}


def _embed_job_json() -> dict:
    from .analysis import _job_snapshot

    with _embed_lock:
        return _job_snapshot(_embed_job)


def _run_embed(app, force, workers=None):
    """Worker: measure every archived track that still lacks a vector."""
    from ..db import close_connection, open_connection
    from ..deezer.analysis import backfill_embeddings

    with app.app_context():
        try:
            open_connection(reuse=True)

            from .analysis import _job_snapshot

            def on_stats(stats):
                # Copied on the way in: the ledger belongs to the worker
                # threads, and a status poll must not iterate it live.
                snap = _job_snapshot(stats)
                with _embed_lock:
                    _embed_job.update(snap)

            stats = backfill_embeddings(force=force, workers=workers, on_stats=on_stats)
            snap = _job_snapshot(stats)
            with _embed_lock:
                _embed_job.update(snap)
        except Exception as exc:
            logger.warning("Embedding backfill crashed", exc_info=True)
            with _embed_lock:
                _embed_job["error"] = str(exc)
        finally:
            with _embed_lock:
                _embed_job["running"] = False
                _embed_job["finished"] = now().isoformat()
            # Vectors that did not exist when the studio last asked do now, and
            # the ones that did may have been re-extracted. Every opinion the
            # candidate list is holding was formed before that.
            invalidate_predictions()
            try:
                close_connection()
            except Exception:  # nosec B110 - closing a worker's connection must not mask its outcome
                pass


#: Let the server finish coming up before a library job takes the disk.
RESUME_DELAY = 60


def resume_if_interrupted(app):
    """Pick the embedding run back up after a restart that cut it short.

    Same reasoning as the analysis backfill: extracting a vector for a real
    library is hours of decoding, and an operator who pressed the button once
    should not have to discover that a container restart quietly ended it.
    """
    from ..deezer.analysis import EMBED_CURSOR_KEY, _checkpoint_read

    def start():
        import time

        time.sleep(RESUME_DELAY)
        with app.app_context():
            from ..db import close_connection, open_connection
            from ..deezer import embedding as emb

            try:
                open_connection(reuse=True)
                if emb.why_unavailable():
                    return  # nothing to resume WITH
                plain = _checkpoint_read(EMBED_CURSOR_KEY, force=False, interrupted=True)
                forced = _checkpoint_read(EMBED_CURSOR_KEY, force=True, interrupted=True)
                if plain is None and forced is None:
                    return
                force = plain is None
                total = Track.select().where(Track.last_modification > 0).count()
            except Exception:
                logger.debug("Could not read the embedding checkpoint", exc_info=True)
                return
            finally:
                try:
                    close_connection()
                except Exception:  # nosec B110 - closing a probe's connection must not mask the outcome
                    pass
        with _embed_lock:
            if _embed_job["running"]:
                return
            _embed_job.update(
                running=True, started=now().isoformat(), finished=None, force=force,
                total=total, scanned=0, done=0, skipped=0, failed=0, error=None,
                failures=[], failure_reasons={},
            )
        logger.info("Resuming the interrupted embedding backfill")
        _run_embed(app, force)

    threading.Thread(target=start, name="genre-embed-resume", daemon=True).start()


# -- re-applying the head to the whole library ---------------------------------
# A verdict was frozen at the moment a track was measured, so a head trained
# today reached only what was archived after it; everything else needed the full
# re-measure (hours of ffmpeg) for an answer that needs none of it. So storing a
# head — or disabling it — re-decides every stored verdict from what is stored
# (analysis.reapply_head): the measures, the vector, the tag. Seconds to minutes.
_relabel_lock = threading.Lock()
_relabel_job = {
    "running": False,
    "again": False,
    "started": None,
    "finished": None,
    "total": 0,
    "scanned": 0,
    "changed": 0,
    "model": 0,
    "family": 0,
    "tag": 0,
    "heuristic": 0,
    "error": None,
}


def _relabel_json() -> dict:
    with _relabel_lock:
        return {k: v for k, v in _relabel_job.items() if k != "again"}


def _spawn(fn, *args):
    """Where the re-application's thread is started (a seam: the tests drive the
    worker synchronously, like every other job here)."""
    threading.Thread(target=fn, args=args, name="genre-relabel", daemon=True).start()


def start_relabel(app) -> bool:
    """Re-decide the library under the head active now. A run already going is
    told to start over once it is through (a newer head just arrived), rather
    than two runs racing over the same rows."""
    with _relabel_lock:
        if _relabel_job["running"]:
            _relabel_job["again"] = True
            return False
        _relabel_job.update(
            running=True, again=False, started=now().isoformat(), finished=None,
            total=0, scanned=0, changed=0, model=0, family=0, tag=0, heuristic=0,
            error=None,
        )
    _spawn(_run_relabel, app)
    return True


def _run_relabel(app):
    from ..db import close_connection, open_connection
    from ..deezer import analysis as ana
    from ..deezer import genre as gen
    from ..deezer.workload import renice

    renice(12)
    with app.app_context():
        try:
            open_connection(reuse=True)
            while True:
                gen.invalidate()
                head = gen.active_head()
                head_id = head["id"] if head else "none"

                def on_stats(stats):
                    with _relabel_lock:
                        _relabel_job.update(stats)

                def should_stop():
                    with _relabel_lock:
                        return _relabel_job["again"]

                stats = ana.reapply_head(on_stats=on_stats, should_stop=should_stop)
                with _relabel_lock:
                    again = _relabel_job["again"]
                    _relabel_job["again"] = False
                    _relabel_job.update(stats)
                if again:
                    continue
                ana.mark_relabeled(head_id)
                if stats.get("changed"):
                    # Devices keep verdicts and never re-ask one they have:
                    # this is what tells them the library's answers moved.
                    ana.bump_verdict_generation()
                break
        except Exception as exc:
            logger.warning("Re-applying the genre head crashed", exc_info=True)
            with _relabel_lock:
                _relabel_job["error"] = str(exc)
        finally:
            with _relabel_lock:
                _relabel_job["running"] = False
                _relabel_job["finished"] = now().isoformat()
            invalidate_predictions()
            try:
                close_connection()
            except Exception:  # nosec B110 - closing a worker's connection must not mask its outcome
                pass


def relabel_if_stale(app):
    """On boot: if the library was never re-decided under the head active now
    (a run cut short by a restart, or a head stored by an older version), do it."""

    def start():
        import time

        time.sleep(RESUME_DELAY)
        with app.app_context():
            from ..db import close_connection, open_connection
            from ..deezer import analysis as ana
            from ..deezer import genre as gen

            try:
                open_connection(reuse=True)
                head = gen.active_head()
                want = str(head["id"]) if head else "none"
                done = ana.relabeled_head()
                # Never re-decided and no head: nothing to change.
                stale = done != want and not (done is None and want == "none")
            except Exception:
                logger.debug("Could not read the relabel mark", exc_info=True)
                return
            finally:
                try:
                    close_connection()
                except Exception:  # nosec B110 - closing a probe's connection must not mask the outcome
                    pass
        if stale:
            logger.info("Re-applying the genre head to the library")
            start_relabel(app)

    threading.Thread(target=start, name="genre-relabel-resume", daemon=True).start()


@webapi.route("/genre/relabel", methods=["GET", "POST"])
@login_required
@admin_required
def genre_relabel():
    """The re-application's progress; POST starts one (the studio's button,
    for after tags were changed in bulk)."""
    if request.method == "POST":
        start_relabel(current_app._get_current_object())
    return jsonify(_relabel_json())


# -- what the model thinks of a track, remembered ----------------------------
# Running a trained head over one embedding is a few million multiply-adds in
# plain Python, and the vector it runs on is a file on a disk. On a library of
# any size, doing both for every scanned row on every request is what turned the
# studio's candidate list into a minute of waiting. Neither answer changes until
# the model or the labels do, so neither is paid twice.
_pred_lock = threading.Lock()
_pred_state = {"key": None, "rows": {}}


def _prediction_cache(gen, label_count: int) -> dict:
    """The per-track opinion cache for the CURRENT model, cleared when it moves."""
    head = gen.active_head()
    key = (
        head.get("version") if head else None,
        head.get("kind") if head else None,
        len(head.get("labels") or ()) if head else 0,
        label_count,  # the prototypes move with every new label
    )
    with _pred_lock:
        if _pred_state["key"] != key:
            _pred_state["key"] = key
            _pred_state["rows"] = {}
        return _pred_state["rows"]


def invalidate_predictions() -> None:
    """Forget every cached opinion (a fresh extraction changed the vectors)."""
    with _pred_lock:
        _pred_state["key"] = None
        _pred_state["rows"] = {}


def _candidate_row(track, emb, gen, cache):
    """One candidate row, or None when the track has no vector to judge it by."""
    hit = cache.get(track.id)
    if isinstance(hit, float):  # a remembered miss
        if time.monotonic() - hit < CANDIDATE_MISS_TTL:
            return None
        hit = None
    if hit is None:
        vec = emb.load_embedding(track)
        if vec is None:
            if len(cache) < _PRED_CACHE_MAX:
                cache[track.id] = time.monotonic()
            return None
        # The head is only one of two opinions once labels exist. The prototype
        # needs no training, so it is the only one with something to say while a
        # genre is still one or two examples old — see deezer/genre.py.
        extra = _extras(track, _served_bpm(track)) if gen.reads_extras() else None
        hit = (gen.predict(vec, extra), gen.prototype_scores(vec, wait=False))
        if len(cache) < _PRED_CACHE_MAX:
            cache[track.id] = hit
    guess, protos = hit
    row = _track_json(track, guess)
    if protos:
        row["prototype"] = {"label": protos[0][0], "similarity": protos[0][1]}
    row["scores"] = _scores_json(guess, protos)
    # top1 − top2 already says how decided the head is. With no head nothing is
    # "decided", so everything is equally worth a look and the play count is
    # free to break the tie.
    margin = (guess[3] if len(guess) > 3 else 1.0) if guess else 0.0
    row["uncertainty"] = round(max(0.0, 1.0 - margin), 4)
    return row


#: How many ranked genres a candidate carries. The studio shows the first nine
#: on keys and orders the rest of the vocabulary after them; past this the
#: shares are noise (a few thousandths) and the vocabulary's own order follows.
SCORES_MAX = 24


def _scores_json(guess, protos):
    """The vocabulary ranked for one track: [[label, score, head, proto]]."""
    from ..deezer import genre as gen

    # ``?last=`` is the genre the person chose last: its tree neighbours rise.
    last = (request.args.get("last") or "").strip()[:48] or None
    return [list(r) for r in gen.rank_scores(guess, protos, SCORES_MAX, last=last)]


def _served_bpm(track):
    """The served tempo the candidate scan JOINED onto the row (``served``),
    None when the track has no verdict yet."""
    served = getattr(track, "served", None)
    return served.bpm if served is not None else None


def _extras(track, bpm):
    """The track's served tempo and construction summary, as the head reads
    them next to the embedding (deezer/construction.py)."""
    from ..deezer import construction as cx

    return cx.raw_extras(bpm, cx.load(track))


def _resolve(ident):
    """A Track from either a Deezer numeric id or a local UUID."""
    from ..deezer import ids as dz_ids

    if ident is None:
        return None
    ident = str(ident)
    try:
        if _valid_id(ident):
            return Track.get_or_none(Track.id == dz_ids.track_uuid(ident))
        return Track.get_or_none(Track.id == UUID(ident))
    except (ValueError, AttributeError, TypeError):
        # Not an id at all. Rejected before it reaches the database, because on
        # Postgres a malformed UUID in a WHERE is a DataError that poisons the
        # whole transaction — not a query that returns nothing.
        return None
    except Exception:
        logger.warning("genre: could not resolve %s", loggable(ident), exc_info=True)
        return None


def _resolve_many(idents) -> dict:
    """``{ident: Track}`` for the ids of ``idents`` that name a row — what
    ``_resolve`` answers for each, in one statement per ``_IN_CHUNK`` ids
    instead of one per id (200 for a full batch of embeddings)."""
    from ..deezer import ids as dz_ids

    wanted = {}
    for ident in idents:
        try:
            wanted[ident] = dz_ids.track_uuid(ident) if _valid_id(ident) else UUID(ident)
        except (ValueError, AttributeError, TypeError):
            continue
    uuids = list(dict.fromkeys(wanted.values()))
    found = {}
    for i in range(0, len(uuids), _IN_CHUNK):
        for track in Track.select().where(Track.id.in_(uuids[i : i + _IN_CHUNK])):
            found[track.id] = track
    return {ident: found[u] for ident, u in wanted.items() if u in found}


def _tag_json(t):
    return {"id": t.id, "name": t.name, "color": t.color, "archetype": t.archetype}


def _track_json(t, prediction=None):
    out = {
        "id": str(t.id),
        "deezer_id": t.deezer_id,
        "title": t.title,
        "artist": t.artist.name if t.artist else "",
        "album": t.album.name if t.album else "",
        "duration": t.duration,
        "play_count": t.play_count,
        # Deezer's published tempo, kept in the row (0 = Deezer has none): the
        # studio shows it, and reading it costs no query of its own.
        "deezer_bpm": getattr(t, "deezer_bpm", None) or None,
        "bpm_source": "deezer" if getattr(t, "deezer_bpm", None) else None,
    }
    if prediction:
        out["predicted"] = prediction[0]
        out["confidence"] = prediction[1]
        # top1 − top2: what tells "this is that genre" from "this is somewhere
        # between three". The studio can show it, and the analysis gates on it.
        out["margin"] = prediction[3] if len(prediction) > 3 else None
    return out


@webapi.route("/genre/status")
@login_required
def genre_status():
    """Everything the studio needs to know before it shows anything."""
    from ..deezer import genre as gen

    if _is_admin():
        # First admin visit: hand the studio the engine's own genres as tags, so
        # tagging starts by CONFIRMING a guess rather than typing a vocabulary.
        # One-time — see seed_default_tags.
        gen.seed_default_tags()
        # ...and, once, their default sounds (a background run; see below).
        start_sounds_if_due(current_app._get_current_object())

    from peewee import fn

    head = gen.active_head()
    labelled = TrackTag.select().count()
    # ONE grouped query, not one per tag. The studio seeds fifty-odd genres on
    # its first visit, so the old loop opened fifty round trips before the page
    # could paint anything — and it grew every time somebody added a genre.
    counts = {t.name: 0 for t in GenreTag.select(GenreTag.name)}
    grouped = (
        TrackTag.select(GenreTag.name, fn.COUNT(TrackTag.track).alias("n"))
        .join(GenreTag)
        .group_by(GenreTag.name)
    )
    for row in grouped:
        counts[row.tag.name] = row.n
    model = (
        GenreModel.select()
        .where(GenreModel.active == True)  # noqa: E712
        .order_by(GenreModel.created.desc())
        .first()
    )
    return jsonify(
        {
            "extractor": _extractor_status(),
            "tags": [_tag_json(t) for t in GenreTag.select().order_by(GenreTag.name)],
            "counts": counts,
            "labelled": labelled,
            "model": None
            if model is None
            else {
                "version": model.version,
                "created": model.created.isoformat(),
                "labels": json.loads(model.labels),
                "metrics": json.loads(model.metrics) if model.metrics else {},
                "usable": head is not None,
            },
            "archetypes": list(ARCHETYPES),
        }
    )


# -- the extractor itself ---------------------------------------------------
# The big frozen model is a third-party artefact with its own licence, so it is
# never vendored and never fetched for you. What the studio CAN do is take a
# copy the operator obtained themselves: upload it here and it lands in the
# cache's models directory, where both the server and `deezer embed` find it.


@webapi.route("/genre/extractor", methods=["POST"])
@login_required
@admin_required
def genre_extractor_upload():
    """Install an uploaded ONNX extractor (admin only, one file at a time)."""
    from ..deezer import embedding as emb

    files = request.files.getlist("files") or request.files.getlist("file")
    if not files:
        return jsonify({"error": "no file"}), 400
    onnx = [f for f in files if (f.filename or "").lower().endswith(".onnx")]
    if not onnx:
        return jsonify({"error": "the extractor must be a .onnx file"}), 400
    if len(onnx) > 1:
        return jsonify({"error": "upload one .onnx file at a time"}), 400
    path, err = emb.store_model(onnx[0].stream, onnx[0].filename)
    if err:
        refusal = _extractor_refusal(err)
        logger.info("Extractor upload refused: %s", refusal)
        return jsonify({"error": refusal}), 400
    _reset_extractor_job()
    logger.info("Extractor installed by %s: %s", request.webuser.name, path)
    return jsonify({"ok": True, "extractor": _extractor_status()})


@webapi.route("/genre/extractor", methods=["DELETE"])
@login_required
@admin_required
def genre_extractor_delete():
    from ..deezer import embedding as emb

    if not emb.delete_model():
        return jsonify({"error": "no uploaded extractor to remove"}), 404
    _reset_extractor_job()
    logger.info("Extractor removed by %s", request.webuser.name)
    return jsonify({"ok": True, "extractor": _extractor_status()})


@webapi.route("/genre/extractor/test", methods=["POST"])
@login_required
@admin_required
def genre_extractor_test():
    """Start the self-test on real tracks.

    An uploaded model that merely *loads* proves nothing: the whole failure mode
    this guards against is a front-end/model mismatch that produces healthy
    numbers which mean nothing. Two halves of the same track must embed closer
    together than two different tracks do."""
    from ..deezer import embedding as emb

    why = emb.why_unavailable()
    if why:
        return jsonify({"error": why}), 400
    with _extractor_lock:
        if _extractor_job["running"]:
            return jsonify({"ok": True, "running": True})
        _extractor_job.update(
            running=True,
            started=now().isoformat(),
            ok=None,
            result=None,
            progress=[],
            error=None,
        )
    app = current_app._get_current_object()
    threading.Thread(
        target=_run_extractor_test, args=(app,), name="extractor-self-test", daemon=True
    ).start()
    return jsonify({"ok": True, "running": True})


@webapi.route("/genre/extractor/test")
@login_required
@admin_required
def genre_extractor_test_status():
    return jsonify(_extractor_job_json())


def _run_extractor_test(app):
    """Worker: embed halves of a few real tracks and judge the margin."""
    from ..db import close_connection, open_connection

    with app.app_context():
        try:
            open_connection(reuse=True)
            from ..deezer import embedding as emb

            # Long enough to embed two spans, and the music this library actually
            # plays: the first six rows of a table are a poor sample (intros,
            # skits, a broken import) and would make the test fail for the wrong
            # reason.
            paths = [
                t.path
                for t in Track.select()
                .where((Track.last_modification > 0) & (Track.duration >= 90))
                .order_by(Track.play_count.desc())
                .limit(EXTRACTOR_TEST_TRACKS)
                if t.path
            ]

            def say(line):
                with _extractor_lock:
                    log = _extractor_job["progress"]
                    log.append(str(line))
                    del log[:-EXTRACTOR_TEST_LOG_MAX]

            result = emb.self_test(paths, progress=say)
            with _extractor_lock:
                _extractor_job["ok"] = bool(result.get("ok"))
                _extractor_job["result"] = result
        except Exception as exc:
            logger.warning("Extractor self-test crashed", exc_info=True)
            with _extractor_lock:
                _extractor_job["ok"] = False
                _extractor_job["error"] = str(exc)
        finally:
            with _extractor_lock:
                _extractor_job["running"] = False
            try:
                close_connection()
            except Exception:  # nosec B110 - closing a worker's connection must not mask its outcome
                pass


@webapi.route("/genre/embed", methods=["POST"])
@login_required
@admin_required
def genre_embed_start():
    """Measure every archived track that has no embedding yet.

    Admin-only and idempotent: tracks that already have a vector are skipped, so
    pressing the button again only picks up what has been archived since. The
    work runs in a worker and the studio polls ``/genre/embed``."""
    from ..deezer import embedding as emb

    why = emb.why_unavailable()
    if why:
        return jsonify({"error": why}), 400
    from ..deezer.analysis import auto_workers

    data = _json_object()
    raw_force = data.get("force", request.args.get("force"))
    force = raw_force is True or str(raw_force).strip().lower() in ("1", "true", "yes", "on")
    try:
        workers = read_int(data.get("workers") or 0)
    except (TypeError, ValueError):
        workers = 0
    workers = auto_workers(workers)
    with _embed_lock:
        if _embed_job["running"]:
            # Snapshot, not a spread of the live dict: the ledger inside
            # it is a container the worker threads keep appending to.
            from .analysis import _job_snapshot

            return jsonify({"ok": True, **_job_snapshot(_embed_job)})
        _embed_job.update(
            running=True,
            started=now().isoformat(),
            finished=None,
            force=force,
            workers=workers,
            total=Track.select().where(Track.last_modification > 0).count(),
            scanned=0,
            done=0,
            skipped=0,
            failed=0,
            error=None,
            failures=[],
            failure_reasons={},
        )
    app = current_app._get_current_object()
    threading.Thread(
        target=_run_embed, args=(app, force, workers), name="genre-embed", daemon=True
    ).start()
    return jsonify({"ok": True, **_embed_job_json()})


@webapi.route("/genre/embed")
@login_required
@admin_required
def genre_embed_status():
    return jsonify(_embed_job_json())


@webapi.route("/genre/tags/defaults", methods=["POST"])
@login_required
@admin_required
def genre_tags_defaults():
    """Fill in any engine genre the vocabulary is missing.

    The same set is seeded automatically on the first admin visit; this is the
    way back after deleting one (it only ADDS — it never edits or removes)."""
    from ..deezer import genre as gen

    created = gen.seed_default_tags(force=True)
    return jsonify({"created": created})


def _tree_changed(drop=None):
    """A tag appeared, was renamed or went: the tree's nodes are the tags' names,
    so its version moves (a deleted tag's children first rise to its parents)."""
    from .. import genretree

    try:
        if drop is not None:
            genretree.remove_node(drop)
        else:
            genretree.bump()
    except Exception:
        logger.warning("genre: could not update the tree", exc_info=True)


@webapi.route("/genre/tags", methods=["POST"])
@login_required
@admin_required
def genre_tag_create():
    data = _json_object()
    name, color, arch = (
        v if isinstance(v, str) else None for v in map(data.get, ("name", "color", "archetype"))
    )
    name = (name or "").strip()[:48]
    if not name:
        return jsonify({"error": "name required"}), 400
    if data.get("archetype") is not None and arch not in ARCHETYPES:
        return jsonify({"error": "unknown archetype"}), 400
    tag = GenreTag.get_or_none(GenreTag.name == name)
    if tag is None:
        tag = GenreTag.create(name=name, color=(color or "")[:16] or None, archetype=arch)
        _tree_changed()
    return jsonify(_tag_json(tag))


def _tag_track_ids(tag) -> list:
    return [
        tid for (tid,) in TrackTag.select(TrackTag.track).where(TrackTag.tag == tag).tuples()
    ]


def _retagged(ids) -> None:
    """The tag of ``ids`` went or changed its name: the prototypes and cached
    predictions are stale, and the stored verdicts are re-decided on a worker
    (which tells the devices when one moved) — the bulk tag's own path."""
    _forget_centroids()
    invalidate_predictions()
    if ids:
        _spawn(_run_redecide, current_app._get_current_object(), ids)


@webapi.route("/genre/tags/<int:tag_id>", methods=["PATCH", "DELETE"])
@login_required
@admin_required
def genre_tag_edit(tag_id):
    tag = _tag_by_id(tag_id)
    if tag is None:
        return jsonify({"error": "not found"}), 404
    if request.method == "DELETE":
        # The labels go with it; the trained model does not, because it stays
        # valid for whatever it was trained on until a new one replaces it.
        # The verdicts that wore it are decided again: a row left naming a
        # dead tag with the source "tag" was a choice nobody made, for ever,
        # and no style-based list found its node any more.
        ids = _tag_track_ids(tag)
        TrackTag.delete().where(TrackTag.tag == tag).execute()
        _tree_changed(drop=tag.name)
        tag.delete_instance()
        _retagged(ids)
        return jsonify({"deleted": True})
    data = _json_object()
    if "name" in data:
        name = (data.get("name") or "").strip()[:48]
        if not name:
            return jsonify({"error": "name required"}), 400
        # Another tag's name is the route's refusal, not the UNIQUE
        # constraint's 500 (MySQL's collation also folds case here).
        taken = GenreTag.get_or_none((GenreTag.name == name) & (GenreTag.id != tag.id))
        if taken is not None:
            return jsonify({"error": "Un autre genre porte déjà ce nom.", "code": "name-taken"}), 409
        tag.name = name
    if "color" in data:
        tag.color = data.get("color") or None
    if "archetype" in data:
        arch = data.get("archetype")
        if arch is not None and arch not in ARCHETYPES:
            return jsonify({"error": "unknown archetype"}), 400
        tag.archetype = arch
    old_name = GenreTag.get(GenreTag.id == tag.id).name
    renamed = "name" in data and tag.name != old_name
    try:
        with db.atomic():
            tag.save()
    except IntegrityError:
        # Taken between the check and the write.
        return jsonify({"error": "Un autre genre porte déjà ce nom.", "code": "name-taken"}), 409
    if "name" in data:
        _tree_changed()
    if renamed:
        # Its tracks' verdicts store the NAME: they follow it.
        _retagged(_tag_track_ids(tag))
    return jsonify(_tag_json(tag))


# --- the genre tree ----------------------------------------------------------
# neezer/genretree.py holds the tree and answers from memory; these routes
# serve it and let the admin edit it. Every write moves its version, re-decides
# the verdicts on a worker and tells the devices — exactly like a tag or a head.


def _tree_json():
    from .. import genretree

    tree = genretree.get()
    tags = {t.name: t for t in GenreTag.select()}
    names = sorted(set(tree.nodes) | set(tags))
    nodes = []
    for n in names:
        t = tags.get(n)
        nodes.append({
            "id": t.id if t else None,
            "name": n,
            "color": t.color if t else None,
            "archetype": t.archetype if t else None,
            "family": tree.family(n) if n in tree.nodes else None,
        })
    edges = [
        {"child": c, "parent": p, "weight": w}
        for c in sorted(tree.parents)
        for p, w in sorted(tree.parents[c])
    ]
    return {
        "version": tree.version,
        "default": tree.virtual,
        "can_undo": genretree.can_undo() if not tree.virtual else False,
        "nodes": nodes,
        "edges": edges,
        "roots": [n for n in names if not tree.parents.get(n)],
    }


@webapi.route("/genre/tree")
@login_required
def genre_tree():
    """Every genre and the links between them: ``nodes`` (tag id, colour,
    archetype and engine family when it has one), ``edges`` (child, parent,
    weight), ``roots``. The version rides in ``X-NS-Tree``; the body carries a
    validator like every JSON GET, so an unchanged tree is an empty 304."""
    from .. import genretree

    if _is_admin() and genretree.get().virtual:
        # The tree is written the first time the admin looks at it (it adds the
        # shelves as tags, which the vocabulary's own seed leaves alone).
        from ..deezer import genre as gen

        gen.seed_default_tags()
        genretree.seed_tree()
    resp = jsonify(_tree_json())
    resp.headers["X-NS-Tree"] = str(genretree.version())
    return resp


def _after_tree_write():
    """The verdicts follow the tree: devices told, library re-decided."""
    from ..deezer import genre as gen

    _tell_devices()
    if gen.active_head() is not None:
        start_relabel(current_app._get_current_object())


def _tree_answer(extra=None):
    out = _tree_json()
    if extra:
        out.update(extra)
    return jsonify(out)


def _tag_by_id(raw):
    """The tag of this id; None for an unknown one and for anything that is no
    id (a name, a number no column holds)."""
    try:
        return GenreTag.get_or_none(GenreTag.id == read_int(raw))
    except ValueError:
        return None


def _tree_names(data, *keys):
    out = []
    for k in keys:
        v = data.get(k)
        if isinstance(v, int) and not isinstance(v, bool):
            tag = _tag_by_id(v)
            v = tag.name if tag else None
        elif isinstance(v, str):
            v = v.strip()[:48] or None
        else:
            v = None
        out.append(v)
    return out


def _tree_write(fn, *args, **kwargs):
    from .. import genretree

    try:
        fn(*args, **kwargs)
    except genretree.CycleError:
        return jsonify({"error": "cycle"}), 409
    except KeyError:
        return jsonify({"error": "unknown genre"}), 404
    except ValueError:
        return jsonify({"error": "invalid request"}), 400
    _after_tree_write()
    return _tree_answer()


@webapi.route("/genre/tree/edge", methods=["POST", "PATCH", "DELETE"])
@login_required
@admin_required
def genre_tree_edge():
    """POST puts ``child`` under ``parent`` (``weight`` 0..1, default 1) in
    addition to the parents it has; PATCH changes the weight of an existing link;
    DELETE cuts it. 409 when the link would make a genre its own ancestor."""
    from .. import genretree

    data = _json_object()
    child, parent = _tree_names(data, "child", "parent")
    if not child or not parent:
        return jsonify({"error": "child and parent required"}), 400
    if request.method == "DELETE":
        return _tree_write(genretree.remove_parent, child, parent)
    weight = data.get("weight", 1.0)
    if request.method == "PATCH":
        tree = genretree.get()
        if parent not in dict(tree.parents.get(child, ())):
            return jsonify({"error": "no such link"}), 404
    return _tree_write(genretree.add_parent, child, parent, weight)


@webapi.route("/genre/tree/move", methods=["POST"])
@login_required
@admin_required
def genre_tree_move():
    """Move ``child`` under ``parent`` (null: make it a root), out of
    ``old_parent`` when given, else out of every parent it had."""
    from .. import genretree

    data = _json_object()
    child, parent, old = _tree_names(data, "child", "parent", "old_parent")
    if not child or (parent is None and data.get("parent") is not None):
        return jsonify({"error": "child required"}), 400
    return _tree_write(genretree.move, child, parent, data.get("weight", 1.0), old)


@webapi.route("/genre/tree/undo", methods=["POST"])
@login_required
@admin_required
def genre_tree_undo():
    from .. import genretree

    if not genretree.undo():
        return jsonify({"error": "nothing to undo"}), 409
    _after_tree_write()
    return _tree_answer()


@webapi.route("/genre/tree/reset", methods=["POST"])
@login_required
@admin_required
def genre_tree_reset():
    """Back to the default tree. Tags and the labels on tracks are untouched."""
    from .. import genretree

    genretree.reset_tree()
    _after_tree_write()
    return _tree_answer()


@webapi.route("/genre/label", methods=["POST"])
@login_required
@admin_required
def genre_label():
    """Label one track, or clear its label. One tag per track, on purpose.

    A track that is "frenchcore AND uptempo" teaches the head that those two
    labels describe the same sound, which is the opposite of what tagging it was
    for. If a track genuinely sits between two genres, it is better left out.
    """
    data = _json_object()
    track = _resolve(data.get("track"))
    if track is None:
        return jsonify({"error": "unknown track"}), 404
    TrackTag.delete().where(TrackTag.track == track).execute()
    raw = data.get("tag")
    if raw in (None, "", 0):
        # The prototype is a running average over the labelled set, so a label
        # removed has to leave it, not linger for the length of a TTL.
        _forget_centroids()
        _redecide(track)
        _tell_devices()
        return jsonify({"track": str(track.id), "tag": None})
    tag = _tag_by_id(raw) or GenreTag.get_or_none(
        GenreTag.name == str(raw)
    )
    if tag is None:
        return jsonify({"error": "unknown tag"}), 404
    TrackTag.create(track=track, tag=tag)
    # This one label just moved a genre's prototype, and the very next page the
    # admin sees is the candidate list — showing them a prediction that ignores
    # the label they just applied would be worse than showing none.
    _forget_centroids()
    _redecide(track)
    _tell_devices()
    return jsonify({"track": str(track.id), "tag": _tag_json(tag)})


def _redecide(track):
    """The track's stored verdict, decided again now its tag changed. A tag
    REMOVED used to leave the row naming the tag's genre with the source "tag"
    — served as a choice somebody made, by nobody, for ever."""
    from ..db import TrackAnalysis
    from ..deezer import analysis as ana

    try:
        row = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
        if row is not None:
            ana.redecide(row)
    except Exception:
        logger.debug("genre: could not re-decide %s", track.id, exc_info=True)


def _tell_devices():
    """Move the verdicts' generation: every device drops the verdicts it kept
    and asks again (lib/analysis.js). A label set in the studio, or on another
    device, otherwise reached a player only once its cached copy expired — a
    day later — and a miss cached before the tag never reached it at all."""
    from ..deezer import analysis as ana

    try:
        ana.bump_verdict_generation()
    except Exception:
        logger.debug("genre: could not move the verdict generation", exc_info=True)


def _forget_centroids():
    from ..deezer import genre as gen

    try:
        gen.invalidate_centroids()
    except Exception:
        logger.debug("genre: could not drop the prototype cache", exc_info=True)


@webapi.route("/genre/candidates")
@login_required
@admin_required
def genre_candidates():
    """Tracks worth tagging next, with what the model currently thinks.

    Ordered by play count by default: the labels that matter most are the ones on
    music this library actually listens to. Each row carries the model's current
    guess so tagging is mostly CONFIRMING — which is the difference between
    labelling two hundred tracks and giving up after twenty.

    ``?sort=active`` orders by UNCERTAINTY instead, which is the active-learning
    argument: an example the model is already sure about teaches it almost
    nothing, however often it has been played, so a labelling budget spent on the
    most-played tracks first is a budget spent on the easiest ones. The score is
    ``(1 - margin) * sqrt(1 + play_count)`` rather than margin alone — a pure
    uncertainty ranking would walk straight past the music that matters to this
    library, and the square root keeps familiarity in the ranking without letting
    one heavily-played weak case monopolise the top.

    Both orders keep a small RANDOM reserve at the end. Uncertainty sampling on
    its own interrogates the same borderline cluster for ever and never looks at
    a genre it has not seen; the reserve is the documented cold-start fix, and it
    is taken from the same bounded scan so it costs nothing extra.
    """
    from ..deezer import embedding as emb
    from ..deezer import genre as gen

    try:
        limit = read_int(request.args.get("limit", 40), 1, CANDIDATE_MAX)
    except (TypeError, ValueError):
        limit = 40
    by_uncertainty = str(request.args.get("sort") or "") in ("active", "uncertainty")
    # The scan window is the whole cost of this endpoint when a head exists: each
    # row is looked at, and a prediction is a dot product over 1280 floats. A
    # larger pool is what makes an uncertainty ranking mean anything — the best
    # fifty examples are not in the first four hundred by play count — so the
    # window is wider than the default path needs, and never unbounded.
    scan = CANDIDATE_SCAN_ACTIVE if by_uncertainty else CANDIDATE_SCAN_MAX
    labelled = {tt.track_id for tt in TrackTag.select(TrackTag.track)}
    rows = []
    scanned = 0
    deadline = time.monotonic() + CANDIDATE_BUDGET
    out_of_time = False
    cache = _prediction_cache(gen, len(labelled))
    query = (
        # Artist and album are JOINED, not walked. Reading `track.artist.name`
        # off a bare Track row is a second SELECT, and `track.album.name` a
        # third, so a four-thousand-row scan opened eight thousand round trips
        # before it had looked at a single vector.
        Track.select(Track, Artist, Album, TrackAnalysis.bpm)
        .join(Artist, on=(Track.artist == Artist.id))
        .switch(Track)
        .join(Album, on=(Track.album == Album.id))
        # The served tempo, for a head that reads it next to the vector.
        .switch(Track)
        .join(
            TrackAnalysis,
            JOIN.LEFT_OUTER,
            on=(TrackAnalysis.track == Track.id),
            attr="served",
        )
        .where(Track.last_modification > 0)
        .order_by(Track.play_count.desc(), Track.created.desc())
        # Bounded: whether a track HAS a vector is a file on disk, not a column,
        # so filling the list costs one stat per row looked at. Without a cap, a
        # library whose vectors are still being extracted — every library on its
        # first day — pays a full table walk on every request.
        .limit(scan)
    )
    for track in query:
        scanned += 1
        if track.id in labelled:
            continue
        row = _candidate_row(track, emb, gen, cache)
        if row is None:
            continue
        rows.append(row)
        # In play-count order the answer IS the first `limit` rows, so there is
        # nothing to gain from looking at the other three thousand — and a great
        # deal to lose: reading a sidecar off a spinning disk and running the
        # head over it in plain Python is milliseconds each, which is how this
        # endpoint came to take a minute.
        if not by_uncertainty and len(rows) >= limit:
            break
        # The uncertainty order genuinely needs a pool, so it gets a CLOCK
        # instead of a row count. A ranking over the two thousand rows we could
        # afford is a good ranking; a page that never arrives is not.
        if time.monotonic() > deadline:
            out_of_time = True
            break

    truncated = len(rows) > limit or out_of_time
    if not by_uncertainty:
        rows = rows[:limit]
    else:
        import math as _math

        # A random reserve, drawn from the rows we already have, so the studio
        # keeps some coverage of genres the head is confident it has never seen.
        reserve = max(1, limit // 5)
        scored = sorted(
            rows,
            key=lambda r: (r.get("uncertainty") or 0.0)
            * _math.sqrt(1 + (r.get("play_count") or 0)),
            reverse=True,
        )
        head_rows = scored[: max(0, limit - reserve)]
        rest = scored[len(head_rows) :]
        # Fisher-Yates over the remainder, so the reserve is genuinely random
        # rather than "the least-played of the uncertain".
        for i in range(len(rest) - 1, 0, -1):
            j = int(_math.floor((i + 1) * _random.random()))  # nosec B311 - a Fisher-Yates draw for variety, not a secret
            rest[i], rest[j] = rest[j], rest[i]
        rows = head_rows + rest[:reserve]

    return jsonify(
        {
            "candidates": rows,
            "labelled": len(labelled),
            "sort": "active" if by_uncertainty else "plays",
            # True when the scan stopped on its own cap rather than on the list
            # being full: there may be more, we just did not look further.
            "truncated": scanned >= scan and truncated,
        }
    )


@webapi.route("/genre/track/<ident>")
@login_required
@admin_required
def genre_track(ident):
    """One track's tag and the vocabulary ranked for it — what the tag sheet
    opened from a track's menu needs, without reading the whole labelled set
    to find one row (it used to fetch every tag in the library for that)."""
    from ..deezer import embedding as emb
    from ..deezer import genre as gen

    track = _resolve(ident)
    if track is None:
        return jsonify({"error": "unknown track"}), 404
    tt = TrackTag.select(TrackTag, GenreTag).join(GenreTag).where(TrackTag.track == track).first()
    scores = []
    try:
        vec = emb.load_embedding(track)
        if vec is not None:
            extra = None
            if gen.reads_extras():
                served = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
                extra = _extras(track, served.bpm if served is not None else None)
            scores = _scores_json(gen.predict(vec, extra), gen.prototype_scores(vec, wait=False))
    except Exception:
        # The ranking is a convenience; the sheet still tags without it.
        logger.debug("genre: could not rank %s", track.id, exc_info=True)
    return jsonify(
        {
            "track": str(track.id),
            "tag": _tag_json(tt.tag) if tt is not None else None,
            "scores": scores,
        }
    )


@webapi.route("/genre/labelled")
@login_required
@admin_required
def genre_labelled():
    """Everything tagged so far, newest first: the studio's training set.

    ALL of it. This was capped at the 500 most recent tags, so a studio past
    that trained on a silently truncated set — the older tags, often the ones
    that took the most care, simply stopped counting. And every row lazily read
    its artist and its album back (two statements a row); they are joined now,
    so the whole set is one statement whatever its size.

    ``artist_id`` is what the trainer's artist folds group by: two tracks off
    one album must be held out together, or the held-out score measures
    recognising the album.
    """
    out = []
    query = (
        TrackTag.select(TrackTag, Track, GenreTag, Artist, Album)
        .join(Track)
        .join(Artist, on=(Track.artist == Artist.id))
        .switch(Track)
        .join(Album, on=(Track.album == Album.id))
        .switch(TrackTag)
        .join(GenreTag)
        .order_by(TrackTag.created.desc())
    )
    for tt in query:
        row = _track_json(tt.track)
        row["artist_id"] = str(tt.track.artist_id) if tt.track.artist_id else None
        row["tag"] = _tag_json(tt.tag)
        out.append(row)
    return jsonify({"labelled": out})


#: The unlabelled pool the studio's self-training reads (lib/genre/core.js,
#: `pseudo`): the most a request may ask for, and how far the scan may look.
POOL_MAX = 2000
POOL_SCAN_MAX = 12000


@webapi.route("/genre/pool")
@login_required
@admin_required
def genre_pool():
    """Untagged tracks that HAVE a vector, most played first: what the studio's
    self-training learns from where its head is sure (the vectors themselves
    come through /genre/embeddings, which serves only the current widths).

    Whether a track has a vector is a file on disk, so the scan is bounded in
    rows and in time like the candidates' — a library still being measured
    answers with what it has."""
    from ..deezer import embedding as emb

    try:
        limit = read_int(request.args.get("limit", 600), 1, POOL_MAX)
    except (TypeError, ValueError):
        limit = 600
    labelled = {tt.track_id for tt in TrackTag.select(TrackTag.track)}
    out = []
    scanned = 0
    deadline = time.monotonic() + CANDIDATE_BUDGET
    query = (
        Track.select(Track.id, Track.deezer_id, Track.path)
        .where(Track.last_modification > 0)
        .order_by(Track.play_count.desc(), Track.created.desc())
        .limit(POOL_SCAN_MAX)
    )
    for track in query:
        scanned += 1
        if track.id in labelled:
            continue
        path = emb.sidecar_path(track)
        if path and os.path.exists(path):
            out.append(str(track.deezer_id or track.id))
            if len(out) >= limit:
                break
        if time.monotonic() > deadline:
            break
    return jsonify({"ids": out, "scanned": scanned})


# -- a whole album, playlist or artist at once --------------------------------------
#
# Tagging one track at a time is right for the tracks that need a decision and
# tedious for the ones that do not: a Frenchcore album is Frenchcore from its
# first track to its last, nearly always. "Nearly" is the part that matters —
# the intro, the collab with a hardstyle producer, the ballad at the end of a
# metal record — and a bulk tag that silently labels those too teaches the head
# exactly the confusion it is meant to learn out of. So a bulk tag is two
# steps: a PREVIEW that says, for every track in scope, what it already wears
# and what the model thinks, with the disagreements unticked; then the tag is
# applied to the tracks the admin kept.

#: How many tracks one bulk request may name (an artist's whole library, a
#: long playlist). Beyond that it is not a review anybody will read.
BULK_MAX = 1000
#: The model's opinion is a vector read and a head evaluation per track; past
#: this much time the rest of the preview goes out without one.
BULK_PREVIEW_BUDGET = 3.0
_IN_CHUNK = 400
#: Rows per multi-row insert (3 bound parameters each, 999 on an old SQLite).
_INSERT_CHUNK = 300


def _bulk_tracks(data):
    """The Track rows a bulk request names, in its order, how many of the ids
    within the cap are not in the library, and how many were past the cap. ``tracks``: ids as the SPA holds them
    (a Deezer numeric id or a local UUID); ``artist``: every library row whose
    main artist that is (a Deezer id or the local UUID)."""
    from ..deezer import ids as dz_ids

    if data.get("artist") not in (None, ""):
        ident = str(data["artist"])
        if _valid_id(ident):
            cond = Artist.deezer_id == ident
        else:
            try:
                cond = Artist.id == UUID(ident)
            except (ValueError, AttributeError, TypeError):
                return [], 0, 0
        rows = list(
            Track.select(Track, Artist, Album)
            .join(Artist, on=(Track.artist == Artist.id))
            .switch(Track)
            .join(Album, on=(Track.album == Album.id))
            .where(cond)
            .order_by(Album.name, Track.disc, Track.number)
            .limit(BULK_MAX)
        )
        return rows, 0, 0
    raw = data.get("tracks")
    if not isinstance(raw, list):
        raise ValueError("tracks must be a list")
    unique = list(dict.fromkeys(str(v) for v in raw))
    wanted = []
    for x in unique[:BULK_MAX]:
        try:
            wanted.append(dz_ids.track_uuid(x) if _valid_id(x) else UUID(x))
        except (ValueError, AttributeError, TypeError):
            continue
    found = {}
    for i in range(0, len(wanted), _IN_CHUNK):
        part = wanted[i : i + _IN_CHUNK]
        for t in (
            Track.select(Track, Artist, Album)
            .join(Artist, on=(Track.artist == Artist.id))
            .switch(Track)
            .join(Album, on=(Track.album == Album.id))
            .where(Track.id.in_(part))
        ):
            found[t.id] = t
    rows = [found[u] for u in wanted if u in found]
    # ``missing``: ids within the cap the library does not hold. The ones past
    # the cap are ``truncated``, said apart: counted as missing, a 4 000-track
    # playlist of library tracks read « 3000 pas encore dans la bibliothèque ».
    missing = min(len(unique), BULK_MAX) - len(rows)
    return rows, max(0, missing), max(0, len(unique) - BULK_MAX)


def _bulk_tag(data):
    raw = data.get("tag")
    if raw in (None, ""):
        return None
    return _tag_by_id(raw) or GenreTag.get_or_none(GenreTag.name == str(raw))


def _current_tags(rows):
    out = {}
    ids = [t.id for t in rows]
    for i in range(0, len(ids), _IN_CHUNK):
        for tt in (
            TrackTag.select(TrackTag, GenreTag)
            .join(GenreTag)
            .where(TrackTag.track.in_(ids[i : i + _IN_CHUNK]))
        ):
            out[tt.track_id] = tt.tag
    return out


def _served_bpms(rows):
    out = {}
    ids = [t.id for t in rows]
    for i in range(0, len(ids), _IN_CHUNK):
        for row in TrackAnalysis.select(TrackAnalysis.track, TrackAnalysis.bpm).where(
            TrackAnalysis.track.in_(ids[i : i + _IN_CHUNK])
        ):
            out[row.track_id] = row.bpm
    return out


@webapi.route("/genre/bulk/preview", methods=["POST"])
@login_required
@admin_required
def genre_bulk_preview():
    """What tagging these tracks would do, track by track, before it does it.

    Each row says whether the track already wears a tag (another one is a
    disagreement: applying would overwrite a decision somebody made) and what
    the head thinks. The head's opinion is a DISAGREEMENT only when it is past
    the gate the analysis acts on and the head knows the tag being applied —
    a head that never learnt Hardtekk is confidently something else on every
    Hardtekk track, and flagging all of them would bury the ones that matter.
    Where the head and the tag are siblings (rawstyle / rawphase) and the head
    is sure only of the family, the family is compared.
    """
    from ..deezer import analysis as ana
    from ..deezer import embedding as emb
    from ..deezer import genre as gen

    data = _json_object()
    tag = _bulk_tag(data)
    if tag is None:
        return jsonify({"error": "unknown tag"}), 404
    try:
        rows, missing, truncated = _bulk_tracks(data)
    except ValueError:
        # The only refusal here is a body whose "tracks" is not a list; the
        # message is this server's own, never the exception's text.
        return jsonify({"error": "tracks must be a list"}), 400
    current = _current_tags(rows)
    head = gen.active_head()
    knows = bool(head) and tag.name in head["labels"]
    family = None
    if head:
        from .. import genretree

        family = genretree.family_of(tag.name) or head.get("families", {}).get(tag.name)
    bpms = _served_bpms(rows) if head and head.get("inputs") else {}
    deadline = time.monotonic() + BULK_PREVIEW_BUDGET
    out = []
    counts = {"tracks": len(rows), "missing": missing, "truncated": truncated, "same": 0, "other_tag": 0,
              "model": 0, "no_vector": 0, "unjudged": 0}
    for t in rows:
        row = _track_json(t)
        have = current.get(t.id)
        row["current"] = have.name if have else None
        reason = None
        if have is not None and have.id == tag.id:
            counts["same"] += 1
            row["same"] = True
        elif have is not None:
            reason = "tag"
        opinion = None
        if head is not None:
            if time.monotonic() > deadline:
                counts["unjudged"] += 1
            else:
                vec = emb.load_embedding(t)
                if vec is None:
                    counts["no_vector"] += 1
                else:
                    extra = _extras(t, bpms.get(t.id)) if head.get("inputs") else None
                    opinion = gen.decide(vec, ana.MODEL_MIN_CONFIDENCE, ana.MODEL_MIN_MARGIN, extra)
        if opinion:
            row["model"] = {"label": opinion["style"], "conf": opinion["conf"],
                            "level": opinion.get("level") or "label"}
            if knows and reason is None:
                if row["model"]["level"] == "family":
                    differs = not family or opinion["style"] != family
                elif row["model"]["level"] == "ancestor":
                    from .. import genretree

                    differs = not genretree.within(tag.name, opinion["style"])
                else:
                    differs = opinion["style"] != tag.name
                if differs:
                    reason = "model"
        if reason:
            counts["other_tag" if reason == "tag" else "model"] += 1
        row["disagree"] = reason
        out.append(row)
    return jsonify({"tag": _tag_json(tag), "tracks": out, "counts": counts,
                    "model": {"active": bool(head), "knows": knows}})


@webapi.route("/genre/bulk", methods=["POST"])
@login_required
@admin_required
def genre_bulk():
    """Tag the tracks the admin kept after the preview. One tag per track, as
    everywhere: a track wearing another tag is re-tagged only when it is listed
    (the preview leaves those unticked). The verdicts are re-decided on a
    worker — hundreds of rows through the head is not a request's work — and
    the devices told once it is done."""
    from ..db import db

    data = _json_object()
    tag = _bulk_tag(data)
    if tag is None:
        return jsonify({"error": "unknown tag"}), 404
    if data.get("artist") not in (None, ""):
        # Applying is always to an explicit list: what was reviewed is what is
        # tagged, never "whatever the artist's rows are by now".
        return jsonify({"error": "tracks must be listed"}), 400
    try:
        rows, missing, truncated = _bulk_tracks(data)
    except ValueError:
        # The only refusal here is a body whose "tracks" is not a list; the
        # message is this server's own, never the exception's text.
        return jsonify({"error": "tracks must be a list"}), 400
    ids = [t.id for t in rows]
    with db.atomic():
        for i in range(0, len(ids), _IN_CHUNK):
            TrackTag.delete().where(TrackTag.track.in_(ids[i : i + _IN_CHUNK])).execute()
        # In pieces: three parameters a row, and an SQLite before 3.32 binds
        # 999 a statement (one insert of 400 rows was a 500, nothing tagged).
        for i in range(0, len(ids), _INSERT_CHUNK):
            TrackTag.insert_many(
                [
                    {"track": tid, "tag": tag.id, "created": now()}
                    for tid in ids[i : i + _INSERT_CHUNK]
                ]
            ).execute()
    _forget_centroids()
    invalidate_predictions()
    if ids:
        _spawn(_run_redecide, current_app._get_current_object(), ids)
    return jsonify({"tag": _tag_json(tag), "applied": len(ids), "missing": missing, "truncated": truncated})


def _run_redecide(app, ids):
    """Re-decide the verdicts of tracks whose tag just changed, then tell the
    devices (the generation) if any moved."""
    from ..db import close_connection, open_connection
    from ..deezer import analysis as ana

    with app.app_context():
        try:
            open_connection(reuse=True)
            changed = 0
            for i in range(0, len(ids), _IN_CHUNK):
                for row in TrackAnalysis.select(TrackAnalysis, Track).join(Track).where(
                    TrackAnalysis.track.in_(ids[i : i + _IN_CHUNK])
                ):
                    # A tag decides the verdict by itself: no vector to read.
                    changed += bool(ana.redecide(row, vec=None))
            if changed:
                ana.bump_verdict_generation()
        except Exception:
            logger.warning("genre: re-deciding a bulk tag failed", exc_info=True)
        finally:
            try:
                close_connection()
            except Exception:  # nosec B110 - closing a worker's connection must not mask its outcome
                pass


# -- well-known recordings per genre (deezer/references.py) ------------------------

#: A genre's lookups, kept a day: the catalogue does not move faster than that,
#: and the list is a handful of searches per genre.
REFERENCE_TTL = 24 * 3600.0
_ref_cache: dict = {}
_ref_lock = threading.Lock()


def _reference_lookup(dzapi, genre):
    """[(artist, title, hit or None)], [artist hits], complete?"""
    from ..deezer import references as refs

    complete = True
    tracks = []
    for artist, title in refs.REFERENCES.get(genre, ()):
        try:
            found = (dzapi.advanced_search(artist=refs.first_artist(artist), track=title, limit=10) or {}).get("data") or []
            hit = refs.match(artist, title, found)
        except Exception:
            logger.info("genre: reference lookup failed for %s - %s", artist, title, exc_info=True)
            hit, complete = None, False
        tracks.append((artist, title, hit))
    artists = []
    for name in refs.SCENE_ARTISTS.get(genre, ()):
        try:
            found = (dzapi.search_artist(name, limit=5) or {}).get("data") or []
        except Exception:
            found, complete = [], False
        # The name itself, not the nearest one: "Sefa" must not become "Sefano".
        same = [a for a in found if isinstance(a, dict) and refs.fold(a.get("name")) == refs.fold(name)]
        artists.append((name, same[0] if same else None))
    return tracks, artists, complete


@webapi.route("/genre/references")
@login_required
@admin_required
def genre_references():
    """A genre's well-known recordings, each looked up on Deezer now — or,
    without ``genre``, which genres have a list at all.

    A reference is offered only when Deezer's own catalogue has THAT artist and
    THAT title (references.match); one it does not carry is listed as not found
    rather than swapped for whatever the search returned. With Deezer out of
    reach the list still comes back, unchecked (``offline``), and is not cached.
    """
    from ..deezer import references as refs
    from . import _artist_api, _dz_api, _track_api

    genre = str(request.args.get("genre") or "")
    if not genre:
        return jsonify({"genres": refs.genres_with_references()})
    if genre not in refs.REFERENCES and genre not in refs.SCENE_ARTISTS:
        return jsonify({"genre": genre, "tracks": [], "artists": [], "listed": False})
    now_t = time.monotonic()
    with _ref_lock:
        hit = _ref_cache.get(genre)
    if hit and now_t - hit[0] < REFERENCE_TTL:
        tracks, artists, complete = hit[1]
    else:
        dzapi = _dz_api()
        if dzapi is None:
            tracks = [(a, t, None) for a, t in refs.REFERENCES.get(genre, ())]
            artists = [(n, None) for n in refs.SCENE_ARTISTS.get(genre, ())]
            complete = False
        else:
            tracks, artists, complete = _reference_lookup(dzapi, genre)
            if complete:
                with _ref_lock:
                    _ref_cache[genre] = (now_t, (tracks, artists, complete))
    # Which of them this library already has, and what they wear.
    ids = [str(h["id"]) for _a, _t, h in tracks if h]
    have = {}
    if ids:
        from ..deezer import ids as dz_ids

        uuids = [dz_ids.track_uuid(i) for i in ids]
        rows = list(Track.select(Track.id, Track.deezer_id).where(Track.id.in_(uuids)))
        tags = _current_tags(rows)
        for t in rows:
            tag = tags.get(t.id)
            have[str(t.deezer_id)] = tag.name if tag else ""
    out = []
    for artist, title, h in tracks:
        row = {"artist": artist, "title": title, "match": _track_api(h) if h else None}
        if h and str(h["id"]) in have:
            row["in_library"] = True
            row["tag"] = have[str(h["id"])] or None
        out.append(row)
    return jsonify({
        "genre": genre,
        "listed": True,
        "offline": not complete,
        "tracks": out,
        "artists": [{"name": n, "match": _artist_api(a) if a else None} for n, a in artists],
    })


@webapi.route("/genre/references/import", methods=["POST"])
@login_required
@admin_required
def genre_reference_import():
    """Bring one reference into the library and tag it: the Track row is made
    from Deezer's own record, the tag applied, and the audio queued for the
    archive — where it gets the vector that makes it a training example."""
    from ..deezer import library
    from ..deezer.workload import Priority
    from . import _dz_live, _ensure_track_row

    data = _json_object()
    did = str(data.get("deezer_id") or "")
    if not _valid_id(did):
        return jsonify({"error": "a Deezer track id is required"}), 400
    tag = _bulk_tag(data)
    if tag is None:
        return jsonify({"error": "unknown tag"}), 404
    track = _resolve(did)
    if track is None:
        provider = _dz_live()
        if provider is None:
            return jsonify({"error": "Deezer is out of reach"}), 503
        try:
            root = library.get_root_folder(provider.archive_dir)
            track = _ensure_track_row(provider, did, root, library.ImportCache())
        except Exception:
            logger.warning("genre: could not import reference %s", did, exc_info=True)
            return jsonify({"error": "the track could not be imported"}), 502
    TrackTag.delete().where(TrackTag.track == track).execute()
    TrackTag.create(track=track, tag=tag)
    _forget_centroids()
    _redecide(track)
    queued = False
    pf = getattr(current_app, "deezer_prefetch", None)
    if pf is not None and not track.last_modification:
        queued = bool(pf.download_ids([did], priority=Priority.USER))
    return jsonify({"track": _track_json(track), "tag": _tag_json(tag), "queued": queued})


# -- the default sounds ---------------------------------------------------------
# The default sounds (references.default_sounds: the sub-genres' lists, the major
# genres' and the curated ones) are ADDED to the tags, once: each one
# Deezer carries is brought in and tagged with its sub-genre, unless the track
# already wears a tag. One tag per track, so a sound someone chose (or an earlier
# default) is never overwritten. Nothing is downloaded here: a tagged row is
# archived when it is played or by the labelled backfill, like any other. Runs on
# the first admin visit after the lists change; the user can tag more on top.
SOUNDS_META_KEY = "genre_sounds_seeded"
SOUNDS_MAX_FAILS = 5  # consecutive failures that mean Deezer is not answering
SOUNDS_RETRY_S = 600.0  # after a stopped run, wait this long before trying again
_sounds_lock = threading.Lock()
_sounds_job = {
    "running": False, "stopped": False, "retry_at": 0.0, "finished": None,
    "total": 0, "done": 0, "tagged": 0, "kept": 0, "not_found": 0, "failed": 0,
}


def _sounds_signature():
    from ..deezer import references as refs

    sounds = refs.default_sounds()
    return "%d:%d" % (len({g for g, _a, _t in sounds}), len(sounds))


def _sounds_json():
    with _sounds_lock:
        return {k: v for k, v in _sounds_job.items() if k != "retry_at"}


def _tag_default_sound(dzapi, provider, artist, title, tag):
    """Bring one default recording in and tag it. Returns ``(outcome, track
    id)``: "tagged", "kept" (the track already wears a tag) or "not_found"
    (Deezer does not carry THAT artist and THAT title). A Deezer failure
    raises, so the caller can tell it apart. The verdict is NOT re-decided
    here: the run does it in one pass at the end, as the bulk tag does."""
    from ..deezer import library
    from ..deezer import references as refs
    from . import _ensure_track_row

    found = (dzapi.advanced_search(artist=refs.first_artist(artist), track=title, limit=10) or {}).get("data") or []
    hit = refs.match(artist, title, found)
    if hit is None:
        return "not_found", None
    track = _resolve(hit["id"])
    if track is None:
        root = library.get_root_folder(provider.archive_dir)
        track = _ensure_track_row(provider, str(hit["id"]), root, library.ImportCache())
    if TrackTag.select().where(TrackTag.track == track).exists():
        return "kept", track.id
    TrackTag.create(track=track, tag=tag)
    return "tagged", track.id


def _run_sounds(app):
    from ..db import close_connection, open_connection
    from ..deezer import references as refs
    from ..deezer import workload
    from ..deezer.workload import renice
    from . import _dz_api, _dz_live

    renice(12)
    with app.app_context():
        complete = False
        tagged_ids = []
        try:
            open_connection(reuse=True)
            dzapi, provider = _dz_api(), _dz_live()
            if dzapi is None or provider is None:
                with _sounds_lock:
                    _sounds_job["stopped"] = True
                    _sounds_job["retry_at"] = time.monotonic() + SOUNDS_RETRY_S
                return
            tags = {t.name: t for t in GenreTag.select()}
            pairs = refs.default_sounds()
            with _sounds_lock:
                _sounds_job.update(total=len(pairs), done=0, tagged=0, kept=0, not_found=0, failed=0, stopped=False)
            fails = 0
            for genre, artist, title in pairs:
                # ~1 090 Deezer searches: they stand down while somebody is
                # waiting on a track (rule 1), bounded so they never stall.
                workload.quiet_wait()
                tag = tags.get(genre)
                if tag is None:
                    # A tag the admin deleted: nothing to add to, and nothing to
                    # do with Deezer answering or not.
                    with _sounds_lock:
                        _sounds_job["done"] += 1
                        _sounds_job["failed"] += 1
                    continue
                try:
                    outcome, track_id = _tag_default_sound(dzapi, provider, artist, title, tag)
                    fails = 0
                except Exception:
                    logger.info("genre: default sound %s - %s failed", artist, title, exc_info=True)
                    outcome, track_id = "failed", None
                    fails += 1
                if outcome == "tagged":
                    tagged_ids.append(track_id)
                with _sounds_lock:
                    _sounds_job["done"] += 1
                    _sounds_job[outcome] += 1
                    if fails >= SOUNDS_MAX_FAILS:
                        # Deezer is not answering: stop, and do not record the run as done.
                        _sounds_job["stopped"] = True
                        _sounds_job["retry_at"] = time.monotonic() + SOUNDS_RETRY_S
                        return
            complete = True
        except Exception:
            logger.warning("genre: default sounds crashed", exc_info=True)
        finally:
            if complete:
                _mark_sounds_done(_sounds_signature())
            if tagged_ids:
                # What the bulk tag does after applying: the prototypes and the
                # cached opinions are stale, and the verdicts are re-decided in
                # one pass that tells the devices (the generation) if any moved.
                _forget_centroids()
                invalidate_predictions()
                _run_redecide(app, tagged_ids)
            with _sounds_lock:
                _sounds_job["running"] = False
                _sounds_job["finished"] = now().isoformat()
            try:
                close_connection()
            except Exception:  # nosec B110 - closing a worker's connection must not mask its outcome
                pass


def _mark_sounds_done(signature):
    try:
        from ..db import Meta

        row = Meta.get_or_none(Meta.key == SOUNDS_META_KEY)
        if row is None:
            Meta.create(key=SOUNDS_META_KEY, value=signature)
        else:
            row.value = signature
            row.save()
    except Exception:
        logger.debug("genre: could not store the default-sounds flag", exc_info=True)


def _spawn_sounds(app):
    """Where the run's thread is started (a seam, like ``_spawn``)."""
    threading.Thread(target=_run_sounds, args=(app,), name="genre-default-sounds", daemon=True).start()


def start_sounds(app) -> bool:
    with _sounds_lock:
        if _sounds_job["running"]:
            return False
        _sounds_job.update(running=True, stopped=False, finished=None)
    _spawn_sounds(app)
    return True


def start_sounds_if_due(app) -> bool:
    """Start the default sounds when they are due: nothing running, no stopped
    run still waiting its ten minutes, a Deezer to ask, and lists that are not
    the ones the last COMPLETE run recorded. Called on an admin's visit to the
    studio; it costs that visit one ``Meta`` read.

    Nothing called this: the done flag and the retry clock were written and
    never read, and a fresh studio had no example in any sub-genre. A test
    bench (``app.testing``) starts nothing by itself: its database is gone
    before a stray worker would be through.
    """
    if app.testing or getattr(app, "deezer", None) is None:
        return False
    with _sounds_lock:
        if _sounds_job["running"] or time.monotonic() < _sounds_job["retry_at"]:
            return False
    try:
        from ..db import Meta

        row = Meta.get_or_none(Meta.key == SOUNDS_META_KEY)
        if row is not None and row.value == _sounds_signature():
            return False
    except Exception:
        logger.debug("genre: could not read the default-sounds flag", exc_info=True)
        return False
    return start_sounds(app)


@webapi.route("/genre/sounds", methods=["GET", "POST"])
@login_required
@admin_required
def genre_sounds():
    """The default sounds' progress; POST starts a run (the studio's button)."""
    if request.method == "POST":
        start_sounds(current_app._get_current_object())
    return jsonify(_sounds_json())


@webapi.route("/genre/construction")
@login_required
@admin_required
def genre_construction():
    """Which tagged tracks carry a construction summary (deezer/construction.py),
    and which do not — with their served tempo, which the studio's measurer
    seeds the analyser with, as the player does."""
    import os

    from ..deezer import construction as cx

    # One statement: the tags, their tracks and the served tempo, joined.
    tagged = list(
        TrackTag.select(TrackTag, Track, TrackAnalysis.bpm)
        .join(Track)
        .join(
            TrackAnalysis,
            JOIN.LEFT_OUTER,
            on=(TrackAnalysis.track == Track.id),
            attr="served",
        )
    )
    measured = 0
    missing = []
    for tt in tagged:
        t = tt.track
        if not t.path or not os.path.isfile(t.path):
            continue
        p = cx.sidecar_path(t)
        if p and os.path.isfile(p):
            measured += 1
        else:
            missing.append({"id": t.deezer_id or str(t.id), "bpm": _served_bpm(t)})
    return jsonify({"labelled": len(tagged), "measured": measured, "missing": missing})


@webapi.route("/genre/embeddings", methods=["POST"])
@login_required
@admin_required
def genre_embeddings():
    """The training set: one base64 float16 vector per requested track.

    Only tracks that already HAVE a vector: this endpoint never extracts. The
    studio asks for hundreds at once and an answer that had to decode hundreds
    of files would arrive tomorrow.

    Only vectors at the CURRENT width are served, and the rest are counted in
    ``stale``. A head is trained on one flat matrix: mixing v1 (mean-only) and
    v2 (mean+std) rows would misalign every column after the first 1280 and
    silently train on noise. A stale row is a row whose extractor has not been
    re-run since the aggregation changed, which the studio already offers as a
    button — so the honest answer is "not yet", not a padded vector.
    """
    from ..deezer import construction as cx
    from ..deezer import embedding as emb

    data = _json_object()
    raw = data.get("ids") or []
    if not isinstance(raw, list):
        return jsonify({"error": "ids must be a list"}), 400
    out = {}
    tracks = {}
    stale = 0
    idents = list(dict.fromkeys(str(x) for x in raw))[:EMBED_BATCH_MAX]
    resolved = _resolve_many(idents)
    for ident in idents:
        track = resolved.get(ident)
        if track is None:
            continue
        vec = emb.load_embedding(track)
        if vec is None:
            continue
        # v3 and v2 are both served, each at its own width: the studio trains
        # on one width (a v3 row's prefix IS its v2 vector). A v1 row lives in
        # another space and is counted, not served.
        if len(vec) not in emb.HEAD_DIMS:
            stale += 1
            continue
        out[ident] = emb.encode_embedding(vec)
        tracks[ident] = track
    # What the head can read next to each vector: the served tempo (one query
    # for the batch) and the construction summary the player measured.
    bpms = {}
    if tracks:
        for row in TrackAnalysis.select(TrackAnalysis.track, TrackAnalysis.bpm).where(
            TrackAnalysis.track.in_([t.id for t in tracks.values()])
        ):
            bpms[row.track_id] = row.bpm
    extras = {}
    for ident, track in tracks.items():
        summary = cx.load(track)
        extras[ident] = {
            "bpm": bpms.get(track.id),
            "live": summary["features"] if summary else None,
        }
    return jsonify({"embeddings": out, "dim": emb.EMBED_DIM, "stale": stale, "extras": extras})


@webapi.route("/genre/model", methods=["GET", "PUT", "DELETE"])
@login_required
def genre_model():
    from ..deezer import genre as gen

    if request.method == "GET":
        head = gen.active_head()
        if head is None:
            return jsonify({"ready": False})
        return jsonify(
            {"ready": True, "labels": head["labels"], "dim": head["dim"],
             "kind": head["kind"], "hidden": head["hidden"],
             "version": head["version"]}
        )

    # GET is readable by anyone logged in (the player needs the label list);
    # changing the model is an admin act.
    if not _is_admin():
        return jsonify({"error": "forbidden"}), 403

    if request.method == "DELETE":
        GenreModel.update(active=False).where(GenreModel.active == True).execute()  # noqa: E712
        gen.invalidate()
        # Every verdict the head gave goes back to the rules, now.
        start_relabel(current_app._get_current_object())
        return jsonify({"deleted": True, "relabel": _relabel_json()})

    result, status = store_head(_json_object())
    if status != 200:
        return jsonify(result), status
    # The new head reaches the whole library from what is already measured.
    start_relabel(current_app._get_current_object())
    return jsonify({**result, "relabel": _relabel_json()})


def store_head(data):
    """Store a head as the active one, or refuse it: ``(json, status)``. Shared
    by the studio's PUT and a shared model file's import (genreshare.py). The
    caller starts the relabel."""
    from ..deezer import genre as gen

    labels = data.get("labels")
    weights = data.get("weights")
    try:
        dim = read_int(data.get("dim") or 0)
        hidden = read_int(data.get("hidden") or 0)
    except ValueError:
        return {"error": "bad dimensions"}, 400
    if not isinstance(labels, list) or len(labels) < 2:
        return {"error": "at least two labels are needed"}, 400
    if not isinstance(weights, str) or not weights:
        return {"error": "weights required"}, 400
    if len(weights) > MODEL_MAX_BYTES:
        return {"error": "weights too large"}, 413
    if dim <= 0 or dim > 8192:
        return {"error": "bad dim"}, 400

    kind = str(data.get("kind") or "linear").lower()
    if kind not in ("linear", "mlp", "mlp2"):
        return {"error": "unknown kind"}, 400
    if kind in ("mlp", "mlp2") and not (1 <= hidden <= 2048):
        return {"error": "bad hidden size"}, 400

    # Bounded like the weights: a shared model file is someone else's text, and
    # the request limit alone is the upload limit (a gigabyte by default).
    metrics = json.dumps(data.get("metrics") or {})
    if len(metrics) > METRICS_MAX_BYTES:
        return {"error": "metrics too large"}, 413

    row = GenreModel.create(
        version=(GenreModel.select().count() + 1),
        kind=kind,
        hidden=hidden,
        labels=json.dumps([str(x)[:48] for x in labels]),
        weights=weights,
        metrics=metrics,
        dim=dim,
        active=True,
    )
    gen.invalidate()
    # Refuse to keep a head that cannot be read back: a model stored but
    # unusable would silently do nothing for ever. Checked BEFORE the previous
    # head is retired — the other order left a refused upload with no model at
    # all, the working one switched off on the way to finding out.
    head = gen.active_head()
    problem = None
    if head is None or head["id"] != row.id:
        problem = "weights do not match the labels and dim given"
    elif isinstance(data.get("metrics"), dict) and "inputs" in data["metrics"] and not head["inputs"]:
        # A head over the embedding AND extras whose description does not add up
        # would be read as a head over a wider embedding nobody has: never used.
        problem = "the inputs described do not add up to the head's width"
    if problem:
        row.delete_instance()
        gen.invalidate()
        return {"error": problem}, 400
    GenreModel.update(active=False).where(GenreModel.id != row.id).execute()
    gen.invalidate()
    return {"stored": True, "version": row.version}, 200
