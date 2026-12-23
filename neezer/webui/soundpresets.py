# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The equalizer presets of an ACCOUNT, the same on every device.

A preset is a small row the client writes and reads whole: a name, ten bands,
the bass lift, the « Gain » bar, the normalisation level, a favourite mark. The
device keeps its own copy and works without this server; this is where its
changes meet the other devices'.

Contract (one request to read, one per change):

* ``GET /api/sound/presets`` -> ``{presets: [row], limit}``
* ``PUT /api/sound/presets`` with ``{rows: [row | {id, at, gone: true}]}`` ->
  the same answer, after the merge, plus ``refused: [id]``.

``row`` = ``{id, name, at, fav, eq, bands, bass, gain, gainAuto, norm, normStep}``
(``norm`` / ``normStep`` spelled as the device stores them, see ``stores.js``).

The merge, per preset and never per list:

* **the last write wins**: ``at`` is the client's clock in ms, never later than
  this server's (a device whose clock is ahead would win for ever). A client
  dates a change after the row it changes, so a late clock loses nothing.
* **a deletion is a row** (``gone``) that keeps its date: a device that still had
  the preset cannot bring it back, and only a LATER change of it does.
* a preset this account does not know, but whose name and values it already has
  under another id, is the same preset met twice (the phone and the browser
  each held « Casque » before accounts did): not added. The same name with other
  values is kept beside it under a free name: nothing is ever lost.

Bounded: ``MAX_PRESETS`` live rows, ``MAX_GONE`` deletions (the oldest go), one
body of ``MAX_BODY``, and every value clamped to what the sound chain accepts.
"""

import json
import re
import time

import peewee
from flask import jsonify, request

from ..db import SoundPreset, db
from ..numparse import read_float, read_int
from . import login_required, webapi

MAX_PRESETS = 200
MAX_GONE = 400
MAX_ROWS = MAX_PRESETS + MAX_GONE
MAX_BODY = 256 * 1024
MAX_NAME = 40
BANDS = 10
BAND_MAX_DB = 16.0
GAIN_MAX_DB = 20.0
_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{1,40}\Z")
_NORMS = ("off", "low", "medium", "high")
_STEPS = ("", "low", "low-medium", "medium", "medium-high", "high")


def _number(value, low, high, default=0.0):
    if not isinstance(value, (int, float)):
        return default
    try:
        return round(read_float(value, low, high), 3)
    except ValueError:
        return default


def _name(value):
    text = value if isinstance(value, str) else ""
    text = "".join(c if c.isprintable() else " " for c in text)
    return " ".join(text.split())[:MAX_NAME].strip() or "Sans nom"


def _when(value, limit):
    """The client's date of a change, never in this server's future."""
    if not isinstance(value, (int, float)):
        return 0
    try:
        return read_int(value, 0, limit)
    except ValueError:
        return 0


def _values(row):
    """What the row sounds like, clamped. ``None`` when it has no curve."""
    bands = row.get("bands")
    if not isinstance(bands, list) or len(bands) != BANDS:
        return None
    norm = row.get("norm")
    step = row.get("normStep")
    out = {
        "eq": row.get("eq") is not False,
        "bands": [_number(b, -BAND_MAX_DB, BAND_MAX_DB) for b in bands],
        "bass": _number(row.get("bass"), 0.0, 1.0),
        "norm": norm if norm in _NORMS else "off",
        "normStep": step if step in _STEPS else "",
    }
    # Absent from a preset saved before the bar: its absence is a value (the
    # automatic gain stays as it is), so it stays absent.
    if row.get("gain") is not None:
        out["gain"] = _number(row["gain"], -GAIN_MAX_DB, GAIN_MAX_DB)
    if row.get("gainAuto") is not None:
        out["gainAuto"] = row["gainAuto"] is True
    return out


def _same_sound(a, b):
    def shape(values):
        return {**values, "gain": values.get("gain", 0.0), "gainAuto": values.get("gainAuto", False)}

    return shape(a) == shape(b)


class _Known:
    """One stored row, its text read once."""

    __slots__ = ("id", "name", "at", "gone", "fav", "values")

    def __init__(self, id, name, at, gone, fav, values):
        self.id, self.name, self.at = id, name, at
        self.gone, self.fav, self.values = gone, fav, values

    @classmethod
    def of(cls, row):
        try:
            values = _values(json.loads(row.data)) if row.data else None
        except (ValueError, AttributeError):
            values = None
        # A text this build cannot read is a preset nobody can play.
        return cls(row.id, row.name, row.at, row.gone or values is None, row.fav, values)

    def json(self):
        return {"id": self.id, "name": self.name, "at": self.at, "fav": bool(self.fav), **self.values}


def _free_name(name, taken):
    if name.casefold() not in taken:
        return name
    for n in range(2, MAX_PRESETS + 3):
        tail = f" {n}"
        other = name[: MAX_NAME - len(tail)].rstrip() + tail
        if other.casefold() not in taken:
            return other
    return name


def merge(known, rows, limit_at):
    """The rows of ``rows`` that change ``known`` (a dict by id, updated in
    place). Pure: what to write, and the ids there was no room for."""
    changed, refused = {}, []
    live = sum(1 for k in known.values() if not k.gone)
    for row in rows:
        if not isinstance(row, dict):
            continue
        pid = row.get("id")
        if not isinstance(pid, str):
            continue
        if not _ID_RE.match(pid):
            refused.append(pid[:MAX_NAME])
            continue
        at = _when(row.get("at"), limit_at)
        was = known.get(pid)
        if was is not None and at <= was.at:
            continue
        if row.get("gone") is True:
            # Remembered even when nobody here knew it: the device that has it
            # may not have sent it yet.
            new = _Known(pid, was.name if was else "", at, True, False, None)
            live -= bool(was and not was.gone)
        else:
            values = _values(row)
            if values is None:
                # Said, so that the device keeps what this account cannot hold.
                refused.append(pid)
                continue
            name = _name(row.get("name"))
            others = [k for k in known.values() if not k.gone and k.id != pid]
            if was is None and any(
                k.name.casefold() == name.casefold() and _same_sound(k.values, values) for k in others
            ):
                continue
            if was is None or was.gone:
                if live >= MAX_PRESETS:
                    refused.append(pid)
                    continue
                live += 1
            new = _Known(pid, _free_name(name, {k.name.casefold() for k in others}), at, False,
                         row.get("fav") is True, values)
        known[pid] = changed[pid] = new
    return list(changed.values()), refused


def _load(user):
    return {row.id: _Known.of(row) for row in SoundPreset.select().where(SoundPreset.user == user)}


def _answer(known, **extra):
    live = sorted((k for k in known.values() if not k.gone), key=lambda k: (k.name.casefold(), k.id))
    return jsonify({"presets": [k.json() for k in live], "limit": MAX_PRESETS, **extra})


def _write(user, row):
    """Update, else insert: no engine-specific upsert (PostgreSQL has no
    REPLACE, MySQL no ON CONFLICT). The date is in the condition, so of two
    devices writing at once the later change stays."""
    data = json.dumps(row.values, separators=(",", ":")) if row.values else ""
    fields = {"name": row.name, "at": row.at, "gone": row.gone, "fav": row.fav, "data": data}
    mine = (SoundPreset.user == user) & (SoundPreset.id == row.id)
    if SoundPreset.update(**fields).where(mine & (SoundPreset.at < row.at)).execute():
        return
    if SoundPreset.select().where(mine).exists():
        return
    try:
        with db.atomic():
            SoundPreset.insert(user=user, id=row.id, **fields).execute()
    except peewee.IntegrityError:
        # The other device inserted it in between.
        SoundPreset.update(**fields).where(mine & (SoundPreset.at < row.at)).execute()


@webapi.route("/sound/presets")
@login_required
def sound_presets():
    return _answer(_load(request.webuser))


@webapi.route("/sound/presets", methods=["PUT"])
@login_required
def sound_presets_put():
    request.max_content_length = MAX_BODY  # a chunked body says no length
    body = request.get_json(silent=True)
    rows = body.get("rows") if isinstance(body, dict) else None
    if not isinstance(rows, list) or len(rows) > MAX_ROWS:
        return jsonify({"error": "invalid body"}), 400
    user = request.webuser
    known = _load(user)
    changed, refused = merge(known, rows, int(time.time() * 1000))
    if changed:
        with db.atomic():
            for row in changed:
                _write(user, row)
            gone = sorted((k for k in known.values() if k.gone), key=lambda k: -k.at)[MAX_GONE:]
            if gone:
                SoundPreset.delete().where(
                    (SoundPreset.user == user) & (SoundPreset.id << [k.id for k in gone])
                ).execute()
        known = _load(user)
    return _answer(known, refused=refused)
