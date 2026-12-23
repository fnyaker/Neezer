# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The optional compiled half of the server (``server/native``, in Rust).

The image ships it; ``pip install`` does not. Without it every function here
runs, or tells its caller to run, the Python code: the same bytes, more CPU.
``NEEZER_NATIVE=0`` switches it off. See docs/agents/native.md.
"""

import gzip as _gzip
import importlib
import logging
import os

logger = logging.getLogger(__name__)

#: The interface this file was written for: a module of another number is refused.
ABI = 2

#: The columns ``tracks_json`` reads, in order. A list query that selects
#: something else (``webui._row_columns``) is answered in Python.
ROW_FIELDS = (
    "id", "deezer_id", "title", "duration", "unavailable", "gain", "youtube_id",
    "bitrate", "release_date", "artist_id", "artist_deezer_id", "artist_name",
    "album_id", "album_deezer_id", "album_name", "album_cover_md5", "path",
    "last_modification",
)
CREDIT_FIELDS = ("track_id", "deezer_id", "artist_id", "name", "role")


def _load():
    """``(module or None, state, detail)``."""
    if os.environ.get("NEEZER_NATIVE", "").strip() == "0":
        return None, "off", "NEEZER_NATIVE=0"
    try:
        module = importlib.import_module("neezer_native")
    except ModuleNotFoundError:
        return None, "absent", "not installed"
    except Exception as exc:  # a binary for another machine or C library
        # The words of the loader name files of this machine: the log's, not a page's.
        logger.warning("native module: %s: %s", type(exc).__name__, exc)
        return None, "refused", "compilé pour un autre système"
    found = getattr(module, "ABI", None)
    if found != ABI:
        return None, "refused", f"interface {found}, {ABI} attendue"
    if tuple(module.ROW_FIELDS) != ROW_FIELDS or tuple(module.CREDIT_FIELDS) != CREDIT_FIELDS:
        return None, "refused", "il lit d’autres colonnes"
    return module, "active", f"interface {ABI}"


_module, _state, _detail = _load()
# A panic is no Exception: caught by name, so that it costs a fallback and not a request.
_ERRORS = (Exception, _module.PanicException) if _module else (Exception,)
_told = set()


def announce() -> None:
    """One line at start-up: which half answers, and why."""
    level = logging.WARNING if _state == "refused" else logging.INFO
    logger.log(level, "native module: %s (%s)", _state, _detail)


def status() -> dict:
    return {"state": _state, "detail": _detail}


def _failed(name, exc) -> None:
    """Loud once per function: a list it refuses is refused at every visit."""
    level = logging.DEBUG if name in _told else logging.WARNING
    _told.add(name)
    logger.log(level, "native %s refused its input, Python answers: %r", name, exc)


def tracks_json(rows: list, credits: list):
    """The JSON array of ``webui._row_dicts(rows, credits)`` as bytes, or None
    when the caller must build it itself."""
    if _module is None:
        return None
    try:
        return _module.tracks_json(rows, credits)
    except _ERRORS as exc:
        _failed("tracks_json", exc)
        return None


def onsets(samples: bytes, units: bytes, mags: bytes):
    """One chunk of ``beats.detection_function`` (see there), or None when the
    caller must compute it itself."""
    if _module is None:
        return None
    try:
        return _module.onsets(samples, units, mags)
    except _ERRORS as exc:
        _failed("onsets", exc)
        return None


def gzip(data: bytes, level: int = 6) -> bytes:
    if _module is not None:
        try:
            return _module.gzip(data, level)
        except _ERRORS as exc:
            _failed("gzip", exc)
    return _gzip.compress(data, compresslevel=level)
