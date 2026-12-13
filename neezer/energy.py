# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""How intense each title of the library is, 0 (the calmest) to 1, on ONE
scale for every library.

Spotify's ``energy`` is "a perceptual measure of intensity and activity…
energetic tracks feel fast, loud, and noisy. Perceptual features contributing
to this attribute include dynamic range, perceived loudness, timbre, onset
rate, and general entropy" (Web API reference). The arousal literature names
the same handful, loudness and tempo first, then the attack density and the
percussion (Gabrielsson & Lindström via Juslin & Sloboda, *Handbook of Music
and Emotion*, 2010; Laurier et al., SVR arousal regression, 2009; Panda,
Malheiro & Paiva, "Novel audio features for music emotion recognition", IEEE
TAFFC 2020, and their drum-channel features of 2025). The server measured each
of them once per file (``deezer/analysis.py``, ``track_analysis``):

==================  ==========================================  ======
what drives it      what we have, mapped 0..1 between           weight
==================  ==========================================  ======
perceived loudness  integrated LUFS, -24 .. -7                  0.25
general entropy     spectral entropy, 0.10 .. 0.70              0.25
fast                tempo when trusted, 70 .. 175 BPM;          0.20
                    a measured file with NO beat reads 0
percussion          the bass on the beat grid (``pulse``),      0.10
                    0.10 .. 0.60; no beat reads 0
timbre              spectral centroid, 700 .. 3 200 Hz          0.12
dynamic range       loudness range, 14 .. 4 LU (less = more)    0.08
==================  ==========================================  ======

The anchors are PHYSICAL and fixed, read on the arranged records of
``webapp/test/songs.mjs`` rendered and measured by the server's own analysis
(the numbers are in ``tests/test_flow_behaviour.py``): a rubato piano 0.13,
an ambient pad 0.16, a low-passed lo-fi beat 0.13 (0.36 mastered loud); at a
club master house 0.71, hardstyle 0.72, techno 0.73, frenchcore 0.91, gabber
0.97.

It used to be the RANK of the mean of six ranks in the library ("Énergique is
the louder, denser fifth of THIS library"). In a library that is mostly hard
dance, the calm 30 % of it is house and techno, and "Calme" played exactly
that (measured: 66 of 72 picks; ``tests/test_flow_behaviour.py``). A rank is
kept for the mood mixes (``ranks``), whose bands are documented as relative.

**Heavy** is said apart, and a calm notch never plays it: a trusted beat at
115 BPM or more with the bass on the grid (``pulse`` >= 0.3), or a club-loud
master (> -10 LUFS) with a beat of 95 BPM or more, or a verdict of the ``hard``
archetype. Measured: every four-on-the-floor record (house, techno, trance,
hardstyle, the hardcore family) is heavy, left unmastered (techno at -16 LUFS,
energy 0.50) as much as mastered; no lo-fi, piano or ambient one is. The
broken beats (dnb read at half time, dubstep, trap) are not, and are kept out
of a calm notch by their energy once mastered (dnb at -7 LUFS: 0.68). A
lo-fi beat at 80 BPM is not heavy; a techno record is, however quiet its
master.

**A title nobody measured has NO energy** (None), and a calm notch never takes
it: "unknown" used to weigh 0.3, more than a lo-fi title two notches off.

The whole map is built from one read of ``track_analysis`` and kept in memory;
it is rebuilt in a background thread when it is older than ``TTL`` (the stale
one answers meanwhile), so no click waits for it after the first. It reads
stored numbers only: no audio is decoded, so a change of this model needs no
re-measuring of the library.
"""

import bisect
import json
import logging
import math
import threading
import time

from .db import Track, TrackAnalysis

logger = logging.getLogger(__name__)

#: (key, low anchor, high anchor, weight). "bpm" is the column, "pulse" the
#: grid share the tempo pass stores.
FEATURES = (
    ("lufs", -24.0, -7.0, 0.25),
    ("entropy", 0.10, 0.70, 0.25),
    ("bpm", 70.0, 175.0, 0.20),
    ("pulse", 0.10, 0.60, 0.10),
    ("centroid", 700.0, 3200.0, 0.12),
    ("lra", 14.0, 4.0, 0.08),
)
#: Below this confidence the measured tempo is not used.
BPM_TRUSTED = 0.3
#: An energy needs at least this share of the weights measured.
MIN_WEIGHT = 0.5
#: Heavy: a trusted beat this fast with this much of the bass on the grid, or
#: a master this loud with a beat at least ``HEAVY_LOUD_BPM`` (a loud ballad
#: at 70 is not heavy).
HEAVY_BPM = 115.0
HEAVY_PULSE = 0.3
HEAVY_LUFS = -10.0
HEAVY_LOUD_BPM = 95.0
#: How long a map is served before a rebuild is started.
TTL = 600

_lock = threading.Lock()
_state = {"at": 0.0, "map": None, "info": None, "ranks": None, "building": False}


def _ranks(values):
    """``{key: rank in 0..1}`` (mid-rank for ties)."""
    if not values:
        return {}
    ordered = sorted(values.values())
    n = len(ordered)
    if n == 1:
        return {k: 0.5 for k in values}
    out = {}
    for k, v in values.items():
        lo = bisect.bisect_left(ordered, v)
        hi = bisect.bisect_right(ordered, v) - 1
        out[k] = ((lo + hi) / 2.0) / (n - 1)
    return out


def _num(v):
    try:
        v = float(v)
    except (TypeError, ValueError):
        return None
    return v if math.isfinite(v) else None


def _scale(v, lo, hi):
    return min(1.0, max(0.0, (v - lo) / (hi - lo)))


def estimate(bpm, conf, data, archetype=None):
    """``(energy or None, heavy)`` of one stored analysis."""
    d = data
    if isinstance(d, (str, bytes)):
        try:
            d = json.loads(d)
        except (TypeError, ValueError):
            d = None
    if not isinstance(d, dict):
        d = {}
    bpm = _num(bpm)
    trusted = bpm if bpm and bpm > 0 and (_num(conf) or 0.0) >= BPM_TRUSTED else None
    # A file the analysis went through (its spectrum is there) and found no
    # beat in: the tempo pass's attack gate saw nothing strike. That is not a
    # missing measure, it is the calmest answer there is.
    measured = _num(d.get("centroid")) is not None
    no_beat = measured and (bpm is None or bpm <= 0)
    pulse = _num(d.get("pulse"))
    values = {
        "lufs": _num(d.get("lufs")),
        "entropy": _num(d.get("entropy")),
        "bpm": trusted if trusted is not None else (0.0 if no_beat else None),
        "pulse": 0.0 if no_beat else pulse,
        "centroid": _num(d.get("centroid")),
        "lra": _num(d.get("lra")),
    }
    total = weight = 0.0
    for name, lo, hi, w in FEATURES:
        v = values[name]
        if v is None:
            continue
        if name in ("bpm", "pulse") and v == 0.0 and no_beat:
            part = 0.0
        else:
            part = _scale(v, lo, hi)
        total += w * part
        weight += w
    e = round(total / weight, 4) if weight >= MIN_WEIGHT else None
    lufs = values["lufs"]
    heavy = bool(
        archetype == "hard"
        or (trusted is not None and trusted >= HEAVY_BPM and (pulse or 0.0) >= HEAVY_PULSE)
        or (trusted is not None and trusted >= HEAVY_LOUD_BPM and lufs is not None and lufs > HEAVY_LUFS)
    )
    return e, heavy


class Info:
    """What the Flow reads per title: ``energy`` {track: 0..1}, ``heavy``
    {track}, ``style`` {track: served genre}, ``artist_style`` {artist: the
    genre most of its measured titles carry}."""

    __slots__ = ("energy", "heavy", "style", "artist_style")

    def __init__(self):
        self.energy = {}
        self.heavy = set()
        self.style = {}
        self.artist_style = {}


def compute_info(rows):
    """``Info`` from ``[(track, bpm, conf, data[, style, archetype, artist])]``."""
    info = Info()
    per_artist = {}
    for row in rows:
        tid, bpm, conf, data = row[:4]
        style = row[4] if len(row) > 4 else None
        arch = row[5] if len(row) > 5 else None
        artist = row[6] if len(row) > 6 else None
        e, heavy = estimate(bpm, conf, data, arch)
        if e is not None:
            info.energy[tid] = e
        if heavy:
            info.heavy.add(tid)
        if style:
            info.style[tid] = style
            if artist is not None:
                counts = per_artist.setdefault(artist, {})
                counts[style] = counts.get(style, 0) + 1
    for artist, counts in per_artist.items():
        info.artist_style[artist] = max(counts.items(), key=lambda p: (p[1], p[0]))[0]
    return info


def compute(rows):
    """``{track id: energy}`` from ``[(track, bpm, bpm_confidence, data)]``."""
    return compute_info(rows).energy


def _build():
    rows = (
        TrackAnalysis.select(TrackAnalysis.track, TrackAnalysis.bpm,
                             TrackAnalysis.bpm_confidence, TrackAnalysis.data,
                             TrackAnalysis.style, TrackAnalysis.archetype, Track.artist)
        .join(Track, on=(TrackAnalysis.track == Track.id))
        .tuples()
    )
    return compute_info(rows)


def _store(info):
    with _lock:
        _state.update(at=time.monotonic(), map=info.energy, info=info, ranks=None)


def _rebuild_in_background():
    from .db import close_connection, open_connection

    def run():
        try:
            open_connection()
            _store(_build())
        except Exception:
            logger.warning("energy: rebuild failed", exc_info=True)
        finally:
            with _lock:
                _state["building"] = False
            try:
                close_connection()
            except Exception:  # nosec B110 - the thread is ending either way
                pass

    threading.Thread(target=run, name="energy-map", daemon=True).start()


def info() -> Info:
    """The map, built here the first time, then refreshed in the background."""
    with _lock:
        got, at, building = _state["info"], _state["at"], _state["building"]
        stale = got is not None and time.monotonic() - at > TTL and not building
        if stale:
            _state["building"] = True
    if got is None:
        got = _build()
        _store(got)
        return got
    if stale:
        _rebuild_in_background()
    return got


def energies():
    """``{track: energy}`` on the absolute scale."""
    return info().energy


def ranks():
    """``{track: rank of its energy in the library}``: the mood mixes' scale,
    relative on purpose (moods.py)."""
    m = info().energy
    with _lock:
        got = _state["ranks"]
        if got is not None and _state["map"] is m:
            return got
    got = _ranks(m)
    with _lock:
        if _state["map"] is m:
            _state["ranks"] = got
    return got


def invalidate():
    with _lock:
        _state.update(at=0.0, map=None, info=None, ranks=None)


#: The notches the Flow starts from: (name, energy aimed at; None is "any").
STEPS = (
    ("Libre", None),
    ("Très calme", 0.1),
    ("Calme", 0.3),
    ("Modéré", 0.5),
    ("Énergique", 0.7),
    ("Intense", 0.9),
)
#: A title this far from the aim weighs e^-1 as much: about one notch
#: (0.2 apart) is e^-2.8, so a notch means that notch.
BAND = 0.12
#: A title with no energy measured weighs this much when a notch above the
#: calm ones is asked (a calm notch never takes it: ``admits``).
UNKNOWN = 0.05
#: A notch up to here is a CALM one: nothing heavy, nothing unmeasured, and
#: nothing more than ``CALM_ABOVE`` above the aim (Très calme <= 0.22, Calme
#: <= 0.42: a loud lo-fi master at 0.36 is Calme, not Très calme).
CALM_UPTO = 0.35
CALM_ABOVE = 0.12
#: Any other notch takes nothing further than this from its aim.
WINDOW = 0.25


def admits(e, heavy, target) -> bool:
    """May a title of energy ``e`` (None: never measured) play when
    ``target`` is asked? The notch is a promise, not a preference."""
    if target is None:
        return True
    if target <= CALM_UPTO:
        return e is not None and not heavy and e <= target + CALM_ABOVE
    return e is None or abs(e - target) <= WINDOW


def fit(e, target) -> float:
    """How well an energy matches the aim (1 on it, never quite 0)."""
    if target is None:
        return 1.0
    if e is None:
        return UNKNOWN
    x = (e - target) / BAND
    return max(1e-12, math.exp(-x * x))


def step_name(target) -> str:
    if target is None:
        return STEPS[0][0]
    return min(STEPS[1:], key=lambda s: abs(s[1] - target))[0]
