# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a whole track sounds like — measured once, on the server.

WHY THIS EXISTS. The web player's animation engine needs a tempo and a style.
Both are properties of the WHOLE piece, and a detector that has to work them out
live spends the first fifteen seconds of every track converging — through
exactly the part (the intro) that is least representative of it. Worse, it pays
that cost again on every device, on every play. So the same reasoning that puts
the loudness on the server puts these here: the audio does not change, so the
answer does not either. Measure once, keep it, serve it.

What stays on the client is what genuinely is per-moment: the beat PHASE (which
has to be locked to the audio clock of the thing actually playing), the kick, the
onsets, the transients. The client keeps its live tracker for those, and takes
the global answers from here — a served BPM means its tempo search starts locked
instead of hunting.

HOW IT MEASURES, and why it needs nothing new installed:

- The TEMPO is Deezer's own, when Deezer has one. Its public API publishes a
  ``bpm`` per track: exact, free, and already right for most of the library.
  Anything else (a local upload, a track Deezer has no figure for) is measured
  from a low-passed envelope — one ffmpeg pass, then an autocorrelation over a
  handful of windows in plain Python.
- The DESCRIPTORS come from ffmpeg's own ``aspectralstats`` and ``ebur128``
  filters: spectral centroid, spread, flatness, entropy, rolloff and flux per
  frame, plus integrated loudness and loudness range for the whole file. That is
  a second pass and no Python dependency at all — no numpy, no model, nothing to
  install on a self-hosted server that did not already need ffmpeg to transcode.

EVERY MEASURE IT CLASSIFIES ON IS PHYSICAL OR SCALE-FREE — beats per minute,
hertz, decibels, ratios in 0..1. That is deliberate: the client's live classifier
works on its own normalized feature scales, and the two must not be expected to
agree on a threshold. They are independent readings, and where this one exists it
is the authority; the client's is what covers a track nobody has measured yet.
"""

from __future__ import annotations

import json
import logging
import math
import os
import re
import shutil
import subprocess  # nosec B404 - ffmpeg, a fixed argv list, never a shell
import threading
import time
import unicodedata
import uuid
from collections import OrderedDict, deque
from itertools import accumulate

from concurrent.futures import ThreadPoolExecutor

from ..db import GenreTag, Track, TrackAnalysis, now

logger = logging.getLogger(__name__)

# Bump to re-measure everything: a stored row whose version is older is stale,
# so `deezer analyze` (and the Étiquetage button) measure it again rather than
# skip it. Bump it whenever a stored verdict would come out differently today.
#   2  the published tempo's octave is cross-checked against the file, and
#      bpm_source records where the TEMPO came from rather than the style.
#   3  music with no attacks in it (a held note, a drone, a pad) measures no
#      tempo instead of a confident phantom one — see _attack_rate.
#   4  the beat folds are taken by exact phase (a four-on-the-floor kick read
#      a grid share of 0.06 and trance was doubled to 280), the hard families
#      are written on the scales these measures have, and a verdict's
#      confidence is backed by how much its rules actually found.
#   5  the tempo is BEAT-TRACKED (beats.py, Mixxx's analyser) and Deezer's
#      figure only witnesses its octave; the envelope estimator read 154 for
#      a 150 BPM record and the wrong octave on half the non-club records.
ANALYSIS_VERSION = 5

# Never analyse more than this much of a file. Ten minutes is far more than any
# verdict needs, and it is what stops a two-hour DJ set costing two hours of
# decoding.
MAX_SECONDS = 600
# One ffmpeg run must not be able to spin forever on a broken file.
FFMPEG_TIMEOUT = 300
# How sure a trained head has to be before it overrides the rules. Below this
# the track is simply unlike anything it was taught, and a confident-sounding
# wrong label is worse than the honest general answer.
#
# The number this is compared against is the head's POST-temperature
# confidence, not its raw softmax: the studio fits a temperature on held-out
# folds and the server divides the logits by it before the softmax (see
# deezer/genre.py). That is deliberate and it is what makes this threshold
# mean the same thing for a head trained today and one trained after another
# ten tags — an uncalibrated softmax on a few hundred examples drifts upward as
# the model fits harder, and a fixed threshold would quietly accept more of its
# mistakes over time.
MODEL_MIN_CONFIDENCE = 0.45
# ...and it must also be clear of the runner-up by this much. A head that puts
# 0.6 on "uptempo" and 0.55 on "frenchcore" has not decided anything; one that
# puts 0.5 and 0.02 has. Requiring both is what stops a confident-sounding wrong
# label from the top-probability threshold alone, and it is cheap — the
# probabilities are already computed.
MODEL_MIN_MARGIN = 0.12
# Analysis is background work with no deadline: one at a time keeps it from
# competing with streaming for the box.
_slot = threading.BoundedSemaphore(1)
_inflight: set[str] = set()
_inflight_lock = threading.Lock()
# What `queue_analysis` was handed and has not measured yet, oldest first, and
# the ONE thread that works through it. A thread per archived track, each
# parked on `_slot`, was an unbounded fan-out: a discography of 3000 titles
# archives far faster than one reniced analysis runs, and left thousands of
# threads waiting. Bounded: past QUEUE_MAX a track is simply not queued — the
# nightly window measures whatever is still unmeasured.
QUEUE_MAX = 2000
_pending: OrderedDict = OrderedDict()
_worker = None


def ffmpeg_available() -> bool:
    return shutil.which("ffmpeg") is not None


# --- fuzzy helpers ---------------------------------------------------------
def _in_range(x, lo, hi, w=None):
    if w is None:
        w = (hi - lo) * 0.45
    if lo <= x <= hi:
        return 1.0
    if x < lo:
        return max(0.0, 1 - (lo - x) / w)
    return max(0.0, 1 - (x - hi) / w)


def _above(x, t, w):
    return max(0.0, min(1.0, (x - t) / w))


def _below(x, t, w):
    return max(0.0, min(1.0, (t - x) / w))


def _median(xs):
    if not xs:
        return 0.0
    s = sorted(xs)
    n = len(s)
    return s[n // 2] if n % 2 else (s[n // 2 - 1] + s[n // 2]) / 2


def _pct(xs, q):
    if not xs:
        return 0.0
    s = sorted(xs)
    i = max(0, min(len(s) - 1, int(round(q * (len(s) - 1)))))
    return s[i]


# --- pass 1: spectral descriptors + loudness -------------------------------
_STAT = re.compile(
    r"lavfi\.aspectralstats\.(?:\d+\.)?([a-z_]+)=(-?[\d.]+(?:[eE][-+]?\d+)?|nan|inf|-inf)"
)
_LUFS = re.compile(r"^\s*I:\s*(-?[\d.]+)\s*LUFS", re.M)
_LRA = re.compile(r"^\s*LRA:\s*(-?[\d.]+)\s*LU", re.M)
# ebur128 prints the INTEGRATED loudness and the loudness range on every
# per-frame line as well, not only in the Summary block it emits at EOF. The
# last such line therefore carries the same two numbers the Summary would have
# — which is what makes a run that died during the EOF flush still usable.
_EBUR_RUNNING = re.compile(
    r"\bI:\s*(-?[\d.]+)\s*LUFS\s+LRA:\s*(-?[\d.]+)\s*LU"
)
# ...and those same lines are pure telemetry, one per 100 ms, so they must
# never be what an error message ends up quoting.
_EBUR_PROGRESS = re.compile(r"^\[Parsed_\w+ @ 0x[0-9a-f]+\]\s*t:\s*[\d.]")

# The descriptors worth keeping. aspectralstats prints more; collecting only
# these keeps a ten-minute track to a few tens of thousands of floats.
_WANTED = ("centroid", "spread", "flatness", "entropy", "rolloff", "flux")


# Lines that are never the reason a run failed: the banner, the build flags,
# and the stream inventory ffmpeg prints on the way in.
_FFMPEG_NOISE = (
    "ffmpeg version", "built with", "configuration:", "lib", "Input #",
    "Output #", "Stream mapping:", "Stream #", "Metadata:", "Duration:",
    "encoder", "Press [q]", "Side data:",
)


def ffmpeg_tail(err: str, lines: int = 3) -> str:
    """The last few meaningful lines of an ffmpeg run, for an error message.

    ffmpeg ALWAYS says what went wrong — "Invalid data found when processing
    input", "moov atom not found", "Output file #0 does not contain any
    stream", "No such filter: 'aspectralstats'". Throwing that away and
    reporting the exit code instead is what turned every kind of broken file
    into one indistinguishable "analysis failed", so the tail is kept and only
    the banner is dropped.
    """
    out = []
    for line in (err or "").splitlines():
        line = line.strip()
        if not line or line.startswith(_FFMPEG_NOISE):
            continue
        # A filter's per-frame readout is telemetry, and there are hundreds of
        # them: keeping the last three lines verbatim buried the one line that
        # actually said what happened under two ebur128 progress dumps.
        if _EBUR_PROGRESS.match(line):
            continue
        out.append(line)
    return " | ".join(out[-lines:])[:400]


# A crashed run is only worth keeping if it got far enough to mean something.
# One aspectralstats frame is ~93 ms at this rate, so this is about six seconds
# — enough for the medians below to describe the track rather than its intro.
MIN_SALVAGE_FRAMES = 64


def _spectral_cmd(path, loudness=True):
    """The one-decode measurement, with or without the loudness meter.

    ebur128 rides the same decode as the spectral stats because the audio only
    has to be read once. It is also the part that can be dropped: `lra` has a
    default and `lufs` is optional, while without aspectralstats there is no
    verdict at all. So the fallback keeps the essential filter and loses the
    one that has somewhere to fall back to.
    """
    graph = "aspectralstats=win_size=2048,ametadata=mode=print:file=-"
    if loudness:
        # ebur128 passes the audio through, so both measurements ride one
        # decode. Its summary goes to stderr; the per-frame stats go to stdout.
        graph = "ebur128=peak=none," + graph
    return [
        "ffmpeg", "-nostats", "-v", "info",
        # -t BEFORE -i, so the limit stops the demuxer and the filter graph
        # gets an ordinary end of stream. As an output option it trims after
        # the graph instead, which is both more decoding and a stranger state
        # to leave the graph in.
        "-t", str(MAX_SECONDS), "-i", path,
        "-map", "0:a:0",
        # Output options: ffmpeg applies them AFTER the -af graph, so what is
        # measured is the SOURCE signal — its own rate, every channel (the
        # stats come per channel, `aspectralstats.1.*`, `.2.*`, and _STAT pools
        # them). Measured on white noise at 44.1 kHz: centroid 11 kHz, rolloff
        # 18.7 kHz, both above this output's Nyquist. Every stored verdict
        # came out of this pipeline; resampling INSIDE the graph would be
        # cheaper but move every descriptor the classifier's Hz thresholds
        # read, so it would be an ANALYSIS_VERSION change, not a tidy-up. ebur128 needs the source
        # channels regardless (BS.1770 loudness is summed per channel).
        "-ac", "1", "-ar", "22050",
        "-af", graph,
        "-f", "null", "-",
    ]


def _parse_spectral(out, err):
    """The measurement itself, from whatever the run managed to print."""
    series = {k: [] for k in _WANTED}
    for name, raw in _STAT.findall(out):
        if name not in series:
            continue
        try:
            v = float(raw)
        except ValueError:
            continue
        if math.isfinite(v):
            series[name].append(v)
    if not series["centroid"]:
        return None

    # The Summary block first, since it is the authoritative one — then the
    # last running line, which carries the same two figures and is all there is
    # when the process died before it could print the summary.
    lufs = _LUFS.search(err)
    lra = _LRA.search(err)
    running = None
    if lufs is None or lra is None:
        for running in _EBUR_RUNNING.finditer(err):
            pass  # the LAST one: the integrated value over the whole stream

    def _num(m, group, fallback_group):
        if m is not None:
            return float(m.group(1))
        if running is not None:
            return float(running.group(fallback_group))
        return None

    flux = series["flux"]
    med_flux = _median(flux)
    return {
        "centroid": _median(series["centroid"]),
        "spread": _median(series["spread"]),
        "flatness": _median(series["flatness"]),
        "flatness_hi": _pct(series["flatness"], 0.9),
        "entropy": _median(series["entropy"]),
        "rolloff": _median(series["rolloff"]),
        # Scale-free: how much the busiest frames stand out from the typical
        # one. The absolute flux depends on the master's level; this does not.
        "flux_peak": (_pct(flux, 0.9) / med_flux) if med_flux > 1e-9 else 1.0,
        "lufs": _num(lufs, 1, 1),
        # Loudness range, in LU. This is the single best "how squashed is this"
        # axis there is: a limitered hardcore master sits near 3, a live string
        # quartet near 15, and no normalization of ours is involved.
        "lra": _num(lra, 1, 2),
        "frames": len(series["centroid"]),
    }


def _loudness_cmd(path):
    """One ebur128 decode and nothing else.

    The cheap way to get back a loudness that a spectral run lost: no stats, no
    tempo, no embedding, so it costs a fraction of a full analysis and leaves
    every other stored measure alone.
    """
    return [
        "ffmpeg", "-nostats", "-v", "info",
        "-t", str(MAX_SECONDS), "-i", path,
        "-map", "0:a:0",
        "-af", "ebur128=peak=none",
        "-f", "null", "-",
    ]


def parse_loudness(err):
    """``(lufs, lra)`` from an ebur128 log — the Summary block, or the last
    running line when the process died before printing it. ``(None, None)``
    when the meter read nothing (silence prints ``-inf``, which no regex here
    matches: a silent file has no loudness to level, and no gain either)."""
    lufs = _LUFS.search(err or "")
    lra = _LRA.search(err or "")
    if lufs is not None and lra is not None:
        return float(lufs.group(1)), float(lra.group(1))
    running = None
    for running in _EBUR_RUNNING.finditer(err or ""):
        pass  # the LAST one: the integrated value over the whole stream
    if running is not None:
        return float(running.group(1)), float(running.group(2))
    return (float(lufs.group(1)) if lufs is not None else None), None


def measure_loudness(path):
    """``(lufs, lra)`` of a file, one ebur128 decode. Never a spectral pass.

    Raises ``RuntimeError`` when ffmpeg failed and read nothing, with its own
    last words, so a repair can say why instead of counting a failure.
    """
    proc = subprocess.run(  # nosec B603 - fixed argv, the media path is one element, no shell
        _loudness_cmd(path), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        timeout=FFMPEG_TIMEOUT, check=False,
    )
    err = proc.stderr.decode("utf-8", "replace")
    lufs, lra = parse_loudness(err)
    if lufs is None and proc.returncode != 0:
        raise RuntimeError(
            f"loudness pass: ffmpeg exited {proc.returncode}: "
            f"{ffmpeg_tail(err) or 'no output'}"
        )
    return lufs, lra


def _fill_loudness(feats, path):
    """Give a spectral run the loudness only the meter was missing.

    A build that trips ffmpeg's filtergraph abort, or one without ebur128 at
    all, leaves ``lufs`` at None while every other descriptor is real. Storing
    that as final is how a track ends with no ReplayGain FOREVER: its analysis
    is current, so neither the backfill nor the regain pass ever looks again
    (`Track.gain` stays null and both clients log "gain none"). One ebur128
    decode here keeps a lost meter from becoming a missing gain.
    """
    if feats.get("lufs") is not None:
        return feats
    try:
        lufs, lra = measure_loudness(path)
    except Exception as exc:  # the loudness is optional; the verdict is not
        logger.info("analysis: loudness alone failed for %s: %s", path, exc)
        return feats
    if lufs is not None:
        feats["lufs"] = lufs
        if lra is not None:
            feats["lra"] = lra
    return feats


def _spectral(path):
    """Whole-file spectral descriptors and loudness, in one decode.

    ROBUST TO FFMPEG ABORTING ON ITS OWN BUG, on purpose. Some builds trip
    `av_assert0(best_input >= 0)` in the CLI's filtergraph scheduler
    (ffmpeg_filter.c) while flushing at end of stream — the process dies of
    SIGABRT having already measured the ENTIRE track and printed every frame
    of it. Treating that as a failed measurement threw away a complete one and
    reported "analysis failed" for a file that is in perfect health, so what
    counts is whether there is a measurement, not how the process ended.
    """
    proc = subprocess.run(  # nosec B603 - fixed argv, the media path is one element, no shell
        _spectral_cmd(path), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        timeout=FFMPEG_TIMEOUT, check=False,
    )
    out = proc.stdout.decode("utf-8", "replace")
    err = proc.stderr.decode("utf-8", "replace")
    feats = _parse_spectral(out, err)

    if proc.returncode == 0:
        if feats is None:
            # ffmpeg succeeded and still produced nothing to measure: the file
            # is shorter than one analysis window, or it decoded to silence, or
            # this build has no aspectralstats. Its own words say which.
            raise ValueError(
                "ffmpeg produced no spectral frames "
                f"({ffmpeg_tail(err) or 'file too short, or not decodable audio'})"
            )
        return _fill_loudness(feats, path)

    # It did not exit cleanly. Did it measure the track anyway?
    if feats is not None and feats["frames"] >= MIN_SALVAGE_FRAMES:
        logger.info(
            "analysis: ffmpeg exited %s on %s after measuring %s frames "
            "(%s) — keeping the measurement",
            proc.returncode, path, feats["frames"], ffmpeg_tail(err, lines=1),
        )
        return _fill_loudness(feats, path)

    # Killed by a signal with nothing usable: give it one more go without the
    # loudness meter, which is the part that can be dropped and the part the
    # abort happens inside. A verdict with a defaulted loudness range beats no
    # verdict at all.
    if proc.returncode < 0:
        logger.info(
            "analysis: ffmpeg died of signal %s on %s; retrying without ebur128",
            -proc.returncode, path,
        )
        retry = subprocess.run(  # nosec B603 - fixed argv, the media path is one element, no shell
            _spectral_cmd(path, loudness=False),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=FFMPEG_TIMEOUT, check=False,
        )
        feats = _parse_spectral(
            retry.stdout.decode("utf-8", "replace"),
            retry.stderr.decode("utf-8", "replace"),
        )
        if feats is not None and (
            retry.returncode == 0 or feats["frames"] >= MIN_SALVAGE_FRAMES
        ):
            return _fill_loudness(feats, path)

    raise RuntimeError(
        f"ffmpeg exited {proc.returncode}: {ffmpeg_tail(err) or 'no output'}"
    )


# --- pass 2: tempo from a low-band envelope --------------------------------
ENV_HZ = 100  # the onset grid, in samples per second
_SR = 1000  # the decoded envelope's sample rate


#: The ffmpeg output options of the low band.
LOW_BAND_OUTPUT = (
    "-map", "0:a:0", "-t", str(MAX_SECONDS), "-af", "lowpass=f=170",
    "-ac", "1", "-ar", str(_SR), "-f", "u8",
)


def _low_band(path):
    """The low band's bytes, from a decode of its own."""
    cmd = [
        # -v error, not -v 0: silencing ffmpeg entirely meant a failure here
        # arrived as a bare CalledProcessError with nothing in it to read.
        "ffmpeg", "-v", "error", "-i", path, *LOW_BAND_OUTPUT, "pipe:1",
    ]
    proc = subprocess.run(  # nosec B603 - fixed argv, the media path is one element, no shell
        cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        timeout=FFMPEG_TIMEOUT, check=False,
    )
    err = proc.stderr.decode("utf-8", "replace")
    if proc.returncode != 0:
        raise RuntimeError(
            f"ffmpeg exited {proc.returncode}: {ffmpeg_tail(err) or 'no output'}"
        )
    if not proc.stdout:
        raise ValueError(f"no audio decoded ({ffmpeg_tail(err) or 'empty output'})")
    return proc.stdout


def _low_envelope(path, raw=None):
    """``(odf, attacks_per_minute)`` for the low band, from one decode.

    ffmpeg low-passes and decimates to 1 kHz unsigned 8-bit; the per-frame peak
    is then a ``max``/``min`` over a ten-byte slice, which is a C loop, and its
    positive steps are the 100 Hz onset function the tempo is read from. The
    same bytes also say whether anything in the band ever STRIKES
    (``_attack_rate``), which the onset function cannot: see there.
    """
    if raw is None:
        raw = _low_band(path)
    per = _SR // ENV_HZ
    env = []
    for i in range(0, len(raw) - per + 1, per):
        chunk = raw[i : i + per]
        env.append(max(max(chunk) - 128, 128 - min(chunk)))
    # Positive difference: an onset is energy ARRIVING, not energy present.
    odf = [0.0] * len(env)
    for i in range(1, len(env)):
        d = env[i] - env[i - 1]
        if d > 0:
            odf[i] = float(d)
    return odf, _attack_rate(raw)


# What counts as something STRIKING in the low band: its power (smoothed over a
# 60 ms triangle) rising by ATTACK_RISE_DB within 30 ms, no more than 40 dB
# under the track's loudest moment, at most one per 100 ms.
#
# The rise is deliberately small, because the music this player is pointed at
# is limitered flat: a hardstyle kick's distorted tail sits a few dB under its
# own attack, so the low band barely steps when the next one lands. Measured on
# kick trains at 150 BPM whose tail holds at a fraction of the attack: a 3 dB
# rise finds them down to a tail of -6 dB and loses them from -4.2 dB, 1 dB
# finds them down to -1.9 dB. Steady material stays at 0 either way: held tones
# (40-220 Hz), a held three-note chord and a slow swell show no rise of 0.5 dB.
ATTACK_RISE_DB = 1.0
# Below this many a minute there is no beat to measure, only a phantom.
# Measured: held tones, a chord and a whale song 0-1 a minute; the sparsest
# eval record WITH a beat (drum & bass) 99.7; real music with drums above 100.
# A pad of detuned saws is the one steady-looking sound that passes (84 a
# minute): its voices really do cancel and come back, and what is left of it
# is the old estimator's own confidence (0.23), not a phantom from a flat line.
MIN_ATTACKS_PER_MINUTE = 40.0


def _attack_rate(raw):
    """How often the low band strikes, per minute, from the 1 kHz u8 stream.

    The onset function above is the PEAK of each 10 ms block, and a steady note
    whose period does not fit the block grid gives a peak that ripples with its
    phase: positive steps, perfectly periodic, and an autocorrelation that
    normalises by the window's own energy turns a ripple of any size into a
    confident beat. Measured: 40 Hz -> 200 BPM at 0.48, 82 Hz -> 240 at 0.79, a
    held three-note chord -> 231 at 0.50. Drum-less music was given a phantom
    tempo, which the player then took as its anchor.

    So this asks the question the peak cannot answer — does anything ever
    ARRIVE? — on the POWER, smoothed below the band's lowest periods: squaring
    has no harmonics to fold back under 20 Hz (rectifying does), and two 30 ms
    boxcars take a note's own ripple 44 dB down and a chord's 27 Hz beating 27
    dB. A held note then reads as flat, which is what it is.
    """
    sq = [(b - 128) * (b - 128) for b in raw]
    w = 30
    if len(sq) < 2 * w + 10:
        return 0.0
    acc = list(accumulate(sq, initial=0))
    once = [(acc[i + w] - acc[i]) / w for i in range(len(sq) - w + 1)]
    acc = list(accumulate(once, initial=0))
    power = [(acc[i + w] - acc[i]) / w for i in range(0, len(once) - w + 1, _SR // ENV_HZ)]
    top = max(power)
    if top <= 0:
        return 0.0
    floor = top * 1e-5
    db = [10 * math.log10(p + floor) for p in power]
    live = 10 * math.log10(top) - 40.0
    span = 3  # 30 ms at 100 Hz
    count = 0
    last = -(10**9)
    for i in range(span, len(db)):
        if db[i] < live or i - last < 10:
            continue
        if db[i] - min(db[i - span : i]) >= ATTACK_RISE_DB:
            count += 1
            last = i
    return count / (len(db) / ENV_HZ / 60.0)


MIN_BPM, MAX_BPM = 55, 300
HARMONICS = 3


def _smooth(xs, sigma=2.0):
    r = max(1, int(math.ceil(sigma * 2.5)))
    k = [math.exp(-(i * i) / (2 * sigma * sigma)) for i in range(-r, r + 1)]
    tot = sum(k)
    k = [v / tot for v in k]
    n = len(xs)
    out = [0.0] * n
    for i in range(n):
        acc = 0.0
        for j in range(-r, r + 1):
            x = i + j
            if 0 <= x < n:
                acc += xs[x] * k[j + r]
        out[i] = acc
    return out


def _window_tempo(win):
    """Best lag for one window of the onset function, and how clear it was."""
    n = len(win)
    mean = sum(win) / n
    energy = sum((v - mean) ** 2 for v in win)
    if energy < 1e-9:
        return None
    lag_min = int(60 * ENV_HZ / MAX_BPM)
    lag_max = int(60 * ENV_HZ / MIN_BPM)
    acf_max = min(n - 200, lag_max * HARMONICS)
    if acf_max <= lag_min:
        return None
    acf = [0.0] * (acf_max + 2)
    for lag in range(lag_min, acf_max + 1):
        s = 0.0
        for i in range(lag, n):
            s += (win[i] - mean) * (win[i - lag] - mean)
        acf[lag] = s / energy

    weight = 1.0 + sum(1.0 / h for h in range(2, HARMONICS + 1))
    best = best_lag = 0.0
    second = 0.0
    for lag in range(lag_min, min(lag_max, acf_max) + 1):
        s = acf[lag]
        for h in range(2, HARMONICS + 1):
            x = lag * h
            if x > acf_max:
                break
            s += acf[x] / h
        s /= weight
        s *= _prior(60 * ENV_HZ / lag)
        if s > best:
            second, best, best_lag = best, s, lag
        elif s > second:
            second = s
    if not best_lag:
        return None
    margin = max(0.0, (best - second) / (best + 1e-9)) if second > 0 else 1.0
    return best_lag, max(0.0, min(1.0, best * 2.2)) * (0.35 + 0.65 * margin)


PRIOR_LO, PRIOR_HI, PRIOR_SIGMA = 90.0, 200.0, 0.55


def _prior(bpm):
    """A plateau over the tempi a beat grid is normally written in.

    Deliberately not a bell on 120: the roll-off keeps a 300 BPM reading from
    being invented out of noise, while a bell would spend its slope halving
    every fast track — which is most of what this server is pointed at.
    """
    if bpm < PRIOR_LO:
        d = math.log(bpm / PRIOR_LO)
    elif bpm > PRIOR_HI:
        d = math.log(bpm / PRIOR_HI)
    else:
        return 1.0
    return math.exp(-(d * d) / (2 * PRIOR_SIGMA * PRIOR_SIGMA))


# FOLDING A TRACK ONTO ITS BEAT. Both statistics below fold the onset function
# at the beat period, and both used to fold the WHOLE track modulo the period
# rounded to a whole number of 10 ms frames. A beat is almost never a whole
# number of frames — 132 BPM is 45.45 — so the fold slid half a frame per beat
# and, a few hundred beats in, every beat had landed in every bin: measured on
# the arranged records, a four-on-the-floor techno kick scored a grid share of
# 0.06, and the octave check read the smeared fold as "full between the beats"
# and doubled trance and psytrance to 280 and 292. So the fold is by exact
# PHASE (fractional period), and it is taken over windows of a few seconds
# and averaged, which also forgives a period good to a whole BPM but not to
# the thousandth — the tempo votes are bucketed to whole BPMs.
FOLD_WINDOW = 8 * ENV_HZ


def _fold_windows(odf):
    n = len(odf)
    if n <= FOLD_WINDOW:
        return [(0, n)]
    count = max(1, min(12, n // FOLD_WINDOW))
    return [(int(i * (n - FOLD_WINDOW) / max(1, count - 1)), FOLD_WINDOW) for i in range(count)]


def _phase_fold(odf, start, length, period, bins):
    fold = [0.0] * bins
    total = 0.0
    inv = 1.0 / period
    for i in range(start, start + length):
        v = odf[i]
        fold[int(((i * inv) % 1.0) * bins) % bins] += v
        total += v
    return fold, total


def _fold_half_ratio(odf, period):
    """How strong the half-period position is, relative to the strongest one."""
    bins = max(4, int(round(period)))
    w = max(1, int(round(0.03 * ENV_HZ * bins / period)))
    num = den = 0.0
    for start, length in _fold_windows(odf):
        fold, total = _phase_fold(odf, start, length, period, bins)
        if total < 1e-6:
            continue
        around = lambda c: sum(fold[(c + j) % bins] for j in range(-w, w + 1))  # noqa: E731
        p0 = max(range(bins), key=lambda k: fold[k])
        a = around(p0)
        if a > 1e-9:
            num += around(p0 + bins // 2) / a * total
            den += total
    return num / den if den > 1e-9 else -1.0


def _grid_share(odf, period):
    """How concentrated the bass onsets are on the beat grid, 0..1."""
    bins = max(4, int(round(period)))
    w = max(2, int(round(bins * 0.05)))
    baseline = min(1.0, (2 * w + 1) / bins)
    num = den = 0.0
    for start, length in _fold_windows(odf):
        fold, total = _phase_fold(odf, start, length, period, bins)
        if total < 1e-6:
            continue
        best = max(sum(fold[(k + j) % bins] for j in range(-w, w + 1)) for k in range(bins))
        share = ((best / total) - baseline) / max(1e-6, 1 - baseline) * 1.25
        num += max(0.0, min(1.0, share)) * total
        den += total
    return num / den if den > 1e-9 else 0.0


#: The beat tracker's salience (beats.py `_salience`: on-beat onsets against
#: those a quarter of a beat away) under which there is no beat to serve.
#: Measured: twenty real masters from this library read 1.16 (a dense hard
#: techno) to 3.3, the eval's records 1.33 (dubstep) to 29; the ambient pads
#: 1.07 and a detuned-saw pad 1.01. The margin is thin on both sides, and
#: stated: a phantom tempo here is caught again by the player, whose locked
#: grid only counts as present where the music folds onto it.
MIN_BEAT_SALIENCE = 1.12


def _measure_tempo(path, decoded=None):
    """(bpm, confidence, grid_share) measured from the file itself.

    ``(None, 0.0, 0.0)`` when nothing in the low band strikes often enough to
    carry a beat at all (``_attack_rate``): no tempo is better than a phantom.

    The tempo is the BEAT TRACKER's (beats.py: Mixxx's analyser, ported) when
    numpy is there — exact to the hundredth on a record made to a click, where
    the envelope estimator below read 154 for 150. Without numpy the envelope
    estimator still answers, as it always did. ``decoded``: ``onedecode``'s.
    """
    odf, attacks = _low_envelope(path, decoded.low if decoded else None)
    if attacks < MIN_ATTACKS_PER_MINUTE:
        return None, 0.0, 0.0
    from . import beats

    if beats.available():
        r = beats.analyse(path, detected=decoded.detected() if decoded else None)
        if r is None or r["salience"] < MIN_BEAT_SALIENCE:
            return None, 0.0, 0.0
        bpm = r["bpm"]
        if not (MIN_BPM <= bpm <= MAX_BPM):
            return None, 0.0, 0.0
        smooth = _smooth(odf)
        grid = _grid_share(smooth, 60 * ENV_HZ / bpm) if len(smooth) >= 8 * ENV_HZ else 0.0
        _remember_witness(path, r["alternation"])
        return round(bpm, 3), round(r["confidence"], 3), round(grid, 3)
    return _measure_tempo_envelope(odf)


def _measure_tempo_envelope(odf):
    """The envelope estimator: the fallback when numpy is not installed."""
    odf = _smooth(odf)
    n = len(odf)
    win = 8 * ENV_HZ
    if n < win:
        return None, 0.0, 0.0
    # Vote across windows spread over the track rather than one long
    # autocorrelation: it is far cheaper, and a track that changes tempo or has
    # a long ambient intro gets outvoted rather than averaged into nonsense.
    starts = []
    count = max(1, min(8, n // win))
    for i in range(count):
        starts.append(int(i * (n - win) / max(1, count - 1)) if count > 1 else 0)
    votes = {}
    conf_sum = 0.0
    for st in starts:
        r = _window_tempo(odf[st : st + win])
        if not r:
            continue
        lag, conf = r
        # Bucket by BPM to the nearest whole number, so windows that agree
        # within the grid's own resolution count as the same vote.
        key = round(60 * ENV_HZ / lag)
        v = votes.setdefault(key, [0.0, 0])
        v[0] += conf
        v[1] += 1
        conf_sum += conf
    if not votes:
        return None, 0.0, 0.0
    bpm = max(votes.items(), key=lambda kv: kv[1][0])[0]
    period = 60 * ENV_HZ / bpm

    # The octave, arbitrated by the bass: when it fills the gap between beats
    # as strongly as the beats, the period is half of this. The converse — the
    # bass skipping every other beat, so the period is double — is NOT asked:
    # a rock, pop or boom-bap kick on one and three does exactly that at the
    # right tempo, with the snare on two and four where a bass-only envelope
    # cannot see it (measured, both arranged rock records halved the moment
    # the fold below stopped smearing — a smeared fold had kept that branch
    # from ever firing).
    half = _fold_half_ratio(odf, period)
    if half >= 0.72 and 60 / (period / 2 / ENV_HZ) <= MAX_BPM:
        period /= 2
    bpm = 60 * ENV_HZ / period
    agree = votes[max(votes, key=lambda k: votes[k][0])][1] / max(1, len(starts))
    conf = min(1.0, (conf_sum / max(1, len(starts))) * agree * 1.4)
    return round(bpm, 2), round(conf, 3), round(_grid_share(odf, period), 3)


# --- the classifier ---------------------------------------------------------
# Same ids as the client's, so a verdict from either side prints the same label.
# The weights, however, are written against PHYSICAL measures — hertz, decibels,
# beats per minute — because that is what this side actually has.
FAMILIES = [
    ("ambient", "Ambient", "sustain", lambda f: (
        _below(f["pulse"], 0.3, 0.3) * _below(f["flux_peak"], 2.2, 1.2)
        * _below(f["centroid"], 2600, 1400))),
    ("strings", "Cordes / classique", "sustain", lambda f: (
        _below(f["flatness"], 0.26, 0.2) * _above(f["lra"], 8.5, 5)
        * _below(f["pulse"], 0.4, 0.3) * _in_range(f["centroid"], 500, 2600, 1400))),
    ("jazz", "Jazz / acoustique", "voice", lambda f: (
        _in_range(f["bpm"], 80, 165, 45) * _below(f["flatness"], 0.42, 0.25)
        * _above(f["lra"], 6.5, 4) * _below(f["pulse"], 0.55, 0.3))),
    ("vocalPop", "Pop / chanson", "voice", lambda f: (
        _in_range(f["bpm"], 84, 138, 32) * _in_range(f["lra"], 4, 9.5, 4)
        * _below(f["flatness"], 0.46, 0.25) * _in_range(f["centroid"], 900, 3200, 1400))),
    ("rnb", "R&B / soul", "voice", lambda f: (
        _in_range(f["bpm"], 60, 100, 25) * _below(f["flatness"], 0.42, 0.25)
        * _in_range(f["lra"], 4, 10, 4))),
    ("hiphop", "Hip-hop", "groove", lambda f: (
        _in_range(f["bpm"], 70, 105, 22) * _above(f["pulse"], 0.35, 0.3)
        * _below(f["centroid"], 2600, 1200))),
    ("house", "House", "groove", lambda f: (
        _in_range(f["bpm"], 116, 128, 12) * _above(f["pulse"], 0.45, 0.3)
        * _below(f["flatness"], 0.42, 0.22))),
    ("techno", "Techno", "groove", lambda f: (
        _in_range(f["bpm"], 125, 150, 16) * _above(f["pulse"], 0.5, 0.3)
        * _in_range(f["flatness"], 0.2, 0.5, 0.2))),
    ("trance", "Trance", "groove", lambda f: (
        _in_range(f["bpm"], 132, 145, 12) * _above(f["pulse"], 0.45, 0.3)
        * _above(f["rolloff"], 6500, 2500) * _below(f["flatness"], 0.45, 0.22))),
    ("dance", "Dance / EDM", "groove", lambda f: (
        _in_range(f["bpm"], 118, 136, 10) * _above(f["pulse"], 0.5, 0.3)
        * _above(f["rolloff"], 6000, 3000) * _below(f["flatness"], 0.5, 0.25))),
    ("dnb", "Drum & bass", "groove", lambda f: (
        _in_range(f["bpm"], 160, 182, 10) * _in_range(f["pulse"], 0.25, 0.7, 0.25)
        * _below(f["flatness"], 0.5, 0.2) * _above(f["flux_peak"], 1.5, 0.8))),
    ("dubstep", "Dubstep", "groove", lambda f: (
        _in_range(f["bpm"], 136, 148, 8) * _below(f["pulse"], 0.55, 0.3)
        * _below(f["centroid"], 2200, 1400) * _below(f["lra"], 8, 3))),
    ("disco", "Disco / funk", "groove", lambda f: (
        _in_range(f["bpm"], 106, 124, 10) * _above(f["pulse"], 0.45, 0.3)
        * _below(f["flatness"], 0.42, 0.22) * _in_range(f["lra"], 5, 12, 4))),
    ("psytrance", "Psytrance", "groove", lambda f: (
        _in_range(f["bpm"], 138, 152, 10) * _above(f["pulse"], 0.55, 0.3)
        * _in_range(f["flatness"], 0.25, 0.55, 0.2) * _above(f["rolloff"], 6500, 3000))),
    # --- the hard end ------------------------------------------------------
    # Written against what this side's measures actually read on the arranged
    # records (tools/tempo_eval.py renders them): whole-file flatness sits at
    # 0.01-0.34 and the old rules asked for 0.4-0.75, so every hard family was
    # unreachable and a 205 BPM Krach record came out as jazz. What separates
    # these genres is how their KICK is built — the live analyser measures that
    # on every kick (webapp/rhythm/src/style.rs); a whole-file average cannot,
    # so these rules only say what a file can: the tempo band, and whether the
    # kick is CLEAN (a pitched, tonal kick: spectral entropy 0.32-0.45) or
    # NOISY (distorted until it is noise: 0.59-0.78). The subgenre past that is
    # the live reading's to settle, and the client lets a confident one
    # override a heuristic verdict from here.
    ("hardstyle", "Hardstyle", "hard", lambda f: (
        _in_range(f["bpm"], 145, 162, 12) * _below(f["entropy"], 0.5, 0.15))),
    ("hardtekk", "Hardtekk", "hard", lambda f: (
        0.6 * _in_range(f["bpm"], 138, 172, 14) * _below(f["entropy"], 0.55, 0.15))),
    ("zaag", "Zaag", "hard", lambda f: (
        _in_range(f["bpm"], 150, 200, 20) * _above(f["entropy"], 0.55, 0.1)
        * _above(f["flatness"], 0.2, 0.08))),
    ("frenchcore", "Frenchcore", "hard", lambda f: (
        _in_range(f["bpm"], 190, 230, 15) * _below(f["entropy"], 0.5, 0.15))),
    ("uptempo", "Uptempo", "hard", lambda f: (
        _in_range(f["bpm"], 195, 290, 25) * _above(f["entropy"], 0.6, 0.1)
        * _above(f["flatness"], 0.2, 0.08))),
    # DEUTSCHER KRACH is uptempo's kick under a euphoric, sung party track: the
    # kick's noise with a tonal lead over it, so between frenchcore's clean mix
    # and uptempo's noise wall. It used to be written as a noise wall
    # (flatness over 0.55, entropy over 0.75) — the opposite of the genre.
    ("krach", "Deutscher Krach", "hard", lambda f: (
        _in_range(f["bpm"], 195, 235, 15) * _in_range(f["entropy"], 0.48, 0.62, 0.08))),
    # PIEEP is tekk built on the piep kick — a squeak on the kick's attack,
    # which only the live analyser can hear. From a whole file it is hardtekk's
    # tempo and nothing more, so it never claims more than a guess here.
    ("pieep", "Pieep", "hard", lambda f: (
        0.4 * _in_range(f["bpm"], 150, 195, 20) * _below(f["entropy"], 0.5, 0.15))),
    ("hardcore", "Hardcore", "hard", lambda f: (
        _in_range(f["bpm"], 163, 195, 10) * _in_range(f["entropy"], 0.35, 0.6, 0.1)
        * _above(f["pulse"], 0.15, 0.2))),
    ("tribecore", "Tribe", "hard", lambda f: (
        0.5 * _in_range(f["bpm"], 150, 190, 20) * _above(f["entropy"], 0.55, 0.2)
        * _above(f["flux_peak"], 1.4, 0.8))),
    ("speedcore", "Speedcore", "hard", lambda f: (
        _in_range(f["bpm"], 240, 300, 22) * _above(f["entropy"], 0.5, 0.15))),
    ("industrial", "Indus", "hard", lambda f: (
        0.5 * _in_range(f["bpm"], 140, 185, 22) * _above(f["flatness"], 0.22, 0.08)
        * _above(f["entropy"], 0.6, 0.15))),
    ("rawstyle", "Rawstyle", "hard", lambda f: (
        _in_range(f["bpm"], 148, 163, 10) * _above(f["entropy"], 0.5, 0.15))),
    ("hardtechno", "Hard techno", "hard", lambda f: (
        _in_range(f["bpm"], 138, 162, 12) * _above(f["pulse"], 0.55, 0.3)
        * _in_range(f["flatness"], 0.3, 0.6, 0.2) * _below(f["lra"], 6, 3))),
    ("rock", "Rock", "rock", lambda f: (
        _in_range(f["bpm"], 95, 170, 35) * _in_range(f["flatness"], 0.28, 0.62, 0.2)
        * _in_range(f["lra"], 5, 11, 4) * _below(f["pulse"], 0.55, 0.3))),
    ("metal", "Metal", "rock", lambda f: (
        _in_range(f["bpm"], 130, 220, 45) * _above(f["flatness"], 0.42, 0.22)
        * _below(f["lra"], 7, 3.5) * _below(f["pulse"], 0.6, 0.3))),
    ("brutal", "Death / brutal", "rock", lambda f: (
        _in_range(f["bpm"], 200, 300, 40) * _above(f["flatness"], 0.55, 0.2)
        * _below(f["lra"], 5, 2.5) * _below(f["pulse"], 0.6, 0.3))),
    # --- urbain / global ----------------------------------------------------
    ("rap", "Rap", "voice", lambda f: (
        _in_range(f["bpm"], 80, 105, 18) * _above(f["pulse"], 0.35, 0.3)
        * _below(f["flatness"], 0.4, 0.22) * _in_range(f["centroid"], 700, 2600, 1200))),
    ("trap", "Trap", "groove", lambda f: (
        _in_range(f["bpm"], 128, 152, 12) * _below(f["pulse"], 0.68, 0.3)
        * _below(f["centroid"], 2400, 1200) * _below(f["lra"], 7, 3))),
    ("reggaeton", "Reggaeton", "groove", lambda f: (
        _in_range(f["bpm"], 86, 104, 10) * _above(f["pulse"], 0.45, 0.3)
        * _below(f["flatness"], 0.45, 0.22) * _below(f["centroid"], 2800, 1400))),
    ("afrohouse", "Afro house", "groove", lambda f: (
        _in_range(f["bpm"], 116, 126, 8) * _above(f["pulse"], 0.5, 0.3)
        * _below(f["flatness"], 0.42, 0.22) * _above(f["flux_peak"], 1.3, 0.6))),
    ("amapiano", "Amapiano", "groove", lambda f: (
        _in_range(f["bpm"], 106, 120, 8) * _above(f["pulse"], 0.45, 0.3)
        * _below(f["centroid"], 2400, 1200) * _below(f["lra"], 7, 3))),
    ("garage", "UK garage", "groove", lambda f: (
        _in_range(f["bpm"], 126, 140, 8) * _in_range(f["pulse"], 0.3, 0.7, 0.25)
        * _above(f["flux_peak"], 1.4, 0.6) * _below(f["flatness"], 0.45, 0.22))),
    ("breakbeat", "Breakbeat", "groove", lambda f: (
        _in_range(f["bpm"], 125, 152, 10) * _in_range(f["pulse"], 0.3, 0.7, 0.25)
        * _above(f["flux_peak"], 1.5, 0.7) * _below(f["flatness"], 0.5, 0.2))),
    ("dancehall", "Dancehall", "groove", lambda f: (
        _in_range(f["bpm"], 88, 112, 10) * _above(f["pulse"], 0.45, 0.3)
        * _below(f["flatness"], 0.42, 0.22) * _below(f["centroid"], 2600, 1300))),
    ("reggae", "Reggae", "groove", lambda f: (
        _in_range(f["bpm"], 58, 92, 12) * _below(f["flatness"], 0.42, 0.22)
        * _in_range(f["centroid"], 700, 2800, 1300) * _below(f["lra"], 8, 3))),
    # --- house / downtempo --------------------------------------------------
    ("synthwave", "Synthwave", "groove", lambda f: (
        _in_range(f["bpm"], 98, 122, 10) * _above(f["pulse"], 0.4, 0.3)
        * _below(f["flatness"], 0.4, 0.2) * _in_range(f["centroid"], 1200, 3200, 1400))),
    ("funk", "Funk", "groove", lambda f: (
        _in_range(f["bpm"], 95, 125, 12) * _above(f["pulse"], 0.45, 0.3)
        * _below(f["flatness"], 0.42, 0.2) * _above(f["flux_peak"], 1.4, 0.6))),
    ("lofi", "Lo-fi", "sustain", lambda f: (
        _in_range(f["bpm"], 68, 98, 12) * _below(f["pulse"], 0.5, 0.3)
        * _below(f["centroid"], 2200, 1200) * _below(f["lra"], 7, 3))),
    # --- voix / racines -----------------------------------------------------
    ("pop", "Pop", "voice", lambda f: (
        _in_range(f["bpm"], 88, 132, 14) * _above(f["pulse"], 0.4, 0.3)
        * _below(f["flatness"], 0.42, 0.22) * _in_range(f["centroid"], 1000, 3400, 1300))),
    ("soul", "Soul", "voice", lambda f: (
        _in_range(f["bpm"], 58, 102, 16) * _below(f["flatness"], 0.4, 0.2)
        * _in_range(f["centroid"], 700, 2800, 1300) * _in_range(f["lra"], 5, 12, 4))),
    ("blues", "Blues", "voice", lambda f: (
        _in_range(f["bpm"], 58, 122, 18) * _below(f["flatness"], 0.42, 0.22)
        * _in_range(f["lra"], 6, 14, 4) * _in_range(f["centroid"], 700, 3000, 1300))),
    ("country", "Country", "voice", lambda f: (
        _in_range(f["bpm"], 78, 142, 20) * _below(f["flatness"], 0.4, 0.2)
        * _in_range(f["lra"], 6, 14, 4) * _in_range(f["centroid"], 900, 3200, 1300))),
    ("folk", "Folk", "voice", lambda f: (
        _in_range(f["bpm"], 78, 132, 18) * _below(f["flatness"], 0.35, 0.2)
        * _below(f["pulse"], 0.5, 0.3) * _in_range(f["lra"], 7, 15, 4))),
    # --- rock ---------------------------------------------------------------
    ("punk", "Punk", "rock", lambda f: (
        _in_range(f["bpm"], 140, 205, 20) * _above(f["flatness"], 0.4, 0.22)
        * _below(f["lra"], 7, 3) * _below(f["pulse"], 0.6, 0.3))),
    ("indie", "Indie", "rock", lambda f: (
        _in_range(f["bpm"], 98, 152, 18) * _in_range(f["flatness"], 0.3, 0.6, 0.2)
        * _in_range(f["lra"], 5, 11, 4) * _below(f["pulse"], 0.55, 0.3))),
    ("hardrock", "Hard rock", "rock", lambda f: (
        _in_range(f["bpm"], 98, 152, 18) * _above(f["flatness"], 0.4, 0.22)
        * _in_range(f["lra"], 4, 9, 3) * _below(f["pulse"], 0.6, 0.3))),
    # --- scène / party ------------------------------------------------------
    ("phonk", "Phonk", "groove", lambda f: (
        _in_range(f["bpm"], 128, 168, 14) * _below(f["pulse"], 0.72, 0.3)
        * _below(f["centroid"], 2600, 1300) * _below(f["lra"], 7, 3)
        * _above(f["flux_peak"], 1.3, 0.6))),
    ("hardpingpong", "Hard pingpong", "hard", lambda f: (
        _in_range(f["bpm"], 155, 200, 18) * _above(f["pulse"], 0.5, 0.3)
        * _above(f["flatness"], 0.4, 0.22) * _below(f["lra"], 6, 3)
        * _above(f["flux_peak"], 1.5, 0.7))),
    ("germanparty", "German party", "hard", lambda f: (
        _in_range(f["bpm"], 148, 185, 16) * _above(f["pulse"], 0.45, 0.3)
        * _in_range(f["flatness"], 0.38, 0.68, 0.2) * _below(f["lra"], 6.5, 3))),
    # The catch-all: clearly machine-made and clearly rhythmic, nothing more
    # specific fitting. Weak on purpose — it should only ever win by default.
    ("electronic", "Électronique", "groove", lambda f: (
        0.3 * _above(f["pulse"], 0.3, 0.3) * _above(f["bpm"], 100, 40))),
]

ARCHETYPES = ("sustain", "voice", "groove", "hard", "rock")
# --- the wider catalogue ----------------------------------------------------
# The families above are what a heuristic on six descriptors can honestly
# SEPARATE. They are not what a listener calls their music: nobody has a shelf
# labelled "hard", they have gabber and frenchcore and speedcore, and those three
# want three different pictures (webapp/src/lib/viz/skins.js dresses every name
# below differently).
#
# So the studio's vocabulary is deliberately wider than the detector's. Nothing
# here is ever GUESSED — `classify` only ever returns a FAMILIES id — but every
# one of them can be tagged by hand and then predicted by the trained head,
# which is exactly the mechanism that can tell hardtekk from frenchcore when a
# heuristic cannot.
#
# The labels are chosen so the animation engine resolves them: it lowercases and
# strips everything but letters and digits before looking a name up, so "Boom
# bap" and "boombap" are the same genre. `webapp/test/viz.test.mjs` reads this
# list and fails if any of them stops resolving.
EXTRA_GENRES = [
    # --- techno & machine ---------------------------------------------------
    ("Minimal", "groove"), ("Detroit", "groove"), ("Acid techno", "groove"),
    ("Schranz", "hard"), ("Industrial techno", "hard"), ("Peaktime", "groove"),
    ("EBM", "groove"), ("IDM", "groove"), ("Glitch", "groove"),
    ("Experimental", "sustain"), ("Noise", "hard"),
    # --- house & disco ------------------------------------------------------
    ("Deep house", "groove"), ("Tech house", "groove"), ("Prog house", "groove"),
    ("Melodic house", "groove"), ("Bigroom", "hard"), ("Electro house", "groove"),
    ("French house", "groove"), ("Ghetto house", "groove"), ("Gqom", "groove"),
    ("Italo disco", "voice"), ("Nu disco", "groove"), ("Boogie", "voice"),
    ("Eurodance", "voice"), ("Hard house", "hard"), ("Hardbass", "hard"),
    ("Jumpstyle", "hard"),
    # --- garage & breaks ----------------------------------------------------
    ("Two step", "groove"), ("Speed garage", "groove"),
    ("Bassline", "hard"), ("Big beat", "groove"), ("Nu breaks", "groove"),
    ("Jersey club", "groove"), ("Moombahton", "groove"), ("Glitch hop", "groove"),
    # --- drum & bass --------------------------------------------------------
    ("Liquid DnB", "groove"), ("Neurofunk", "hard"), ("Jump up", "hard"),
    ("Jungle", "groove"), ("Darkstep", "hard"), ("Drumfunk", "groove"),
    # --- bass ---------------------------------------------------------------
    ("Brostep", "hard"), ("Riddim", "hard"), ("Melodic dubstep", "sustain"),
    ("Future bass", "voice"), ("Trap EDM", "hard"), ("Hard trap", "hard"),
    # --- trance & psy -------------------------------------------------------
    ("Uplifting trance", "sustain"), ("Prog trance", "groove"),
    ("Vocal trance", "voice"), ("Hard trance", "hard"), ("Goa", "groove"),
    ("Full on", "hard"), ("Darkpsy", "hard"), ("Hitech", "hard"),
    ("Forest", "groove"), ("Psydub", "sustain"),
    # --- hard ---------------------------------------------------------------
    ("Gabber", "hard"), ("UK hardcore", "hard"), ("Happy hardcore", "voice"),
    ("Terrorcore", "hard"), ("Extratone", "hard"), ("Hardtek", "hard"),
    ("Acidcore", "hard"), ("Raggatek", "hard"), ("Industrial hardcore", "hard"),
    ("Crossbreed", "hard"), ("Doomcore", "hard"), ("Breakcore", "hard"),
    ("Lolicore", "hard"), ("Makina", "hard"), ("Euphoric hardstyle", "hard"),
    ("Rawphase", "hard"), ("Tekk", "hard"), ("Bouncy", "hard"),
    # --- urban --------------------------------------------------------------
    ("Boom bap", "groove"), ("Drill", "groove"), ("UK drill", "groove"),
    ("Cloud rap", "voice"), ("Emo rap", "voice"), ("G funk", "groove"),
    ("Lofi hiphop", "sustain"), ("Grime", "groove"), ("Dembow", "groove"),
    ("Afrobeats", "voice"), ("Afroswing", "voice"),
    # --- rock & metal -------------------------------------------------------
    ("Garage rock", "rock"), ("Psych rock", "rock"), ("Prog rock", "rock"),
    ("Hardcore punk", "rock"), ("Post punk", "rock"), ("Pop punk", "rock"),
    ("Ska punk", "rock"), ("Ska", "voice"), ("Grunge", "rock"), ("Emo", "rock"),
    ("Shoegaze", "sustain"), ("Heavy metal", "rock"), ("Thrash", "rock"),
    ("Death metal", "rock"), ("Black metal", "rock"), ("Doom", "rock"),
    ("Sludge", "rock"), ("Metalcore", "rock"), ("Deathcore", "rock"),
    ("Djent", "rock"), ("Nu metal", "rock"), ("Power metal", "rock"),
    ("Symphonic metal", "sustain"),
    # --- pop & vocal --------------------------------------------------------
    ("Synthpop", "voice"), ("Dream pop", "sustain"), ("Hyperpop", "voice"),
    ("K-pop", "voice"), ("J-pop", "voice"), ("City pop", "voice"),
    ("Vaporwave", "sustain"), ("Future funk", "groove"), ("Latin pop", "voice"),
    ("Chanson", "voice"), ("Schlager", "voice"), ("Neo soul", "voice"),
    ("Motown", "voice"), ("Gospel", "voice"),
    # --- chill & downtempo --------------------------------------------------
    ("Chillhop", "sustain"), ("Downtempo", "sustain"), ("Trip hop", "groove"),
    ("Chillout", "sustain"), ("Dub", "groove"), ("Dub techno", "groove"),
    ("Retrowave", "voice"), ("Outrun", "groove"), ("Darksynth", "hard"),
    ("Darkwave", "sustain"), ("Coldwave", "sustain"), ("Gothic", "sustain"),
    ("Witch house", "groove"),
    # --- still --------------------------------------------------------------
    ("Dark ambient", "sustain"), ("Drone", "sustain"), ("New age", "sustain"),
    ("Minimalism", "sustain"),
    # --- played -------------------------------------------------------------
    ("Bebop", "voice"), ("Swing", "voice"), ("Big band", "voice"),
    ("Smooth jazz", "voice"), ("Jazz fusion", "voice"), ("Delta blues", "voice"),
    ("Bluegrass", "voice"), ("Singer songwriter", "voice"), ("Celtic", "voice"),
    ("Flamenco", "voice"), ("Tango", "voice"), ("Salsa", "voice"),
    ("Cumbia", "voice"), ("Samba", "voice"), ("Bossa nova", "voice"),
    ("Rocksteady", "groove"), ("Afrobeat", "groove"), ("Highlife", "voice"),
    ("Kizomba", "voice"), ("Bollywood", "voice"), ("Arabic", "voice"),
    # --- classical ----------------------------------------------------------
    ("Classical", "sustain"), ("Orchestral", "sustain"), ("Opera", "voice"),
    ("Choral", "voice"), ("Baroque", "sustain"), ("Romantic", "sustain"),
    ("Piano", "sustain"), ("Film score", "sustain"), ("Soundtrack", "sustain"),
    # --- other --------------------------------------------------------------
    ("Chiptune", "groove"), ("Eightbit", "groove"),
]


FAMILY_LABEL = {fid: label for fid, label, _a, _w in FAMILIES}


def known_genres():
    """``[(label, archetype), ...]`` — the vocabulary the studio offers.

    The families the heuristic can guess come first, so tagging starts by
    confirming a guess; the wider catalogue follows, so a sub-genre a heuristic
    could never separate is still one keystroke away instead of being retyped by
    hand. Nothing in the second half is ever returned by `classify`.

    Deduplicated on the label, family first. The studio keys its tags by name,
    so a label appearing in both lists seeds ONE tag — and the caller counting
    what it asked for against what it got is then quietly off by one, which is
    exactly how a stray "UK garage" in both halves was found.
    """
    out = []
    seen = set()
    for label, arch in [(l, a) for _fid, l, a, _fn in FAMILIES] + list(EXTRA_GENRES):
        if label in seen:
            continue
        seen.add(label)
        out.append((label, arch))
    return out


#: The catch-all family, and the specific rules' summed weight that counts as
#: full evidence (the live classifier's EVIDENCE_FULL, style.rs).
FALLBACK = "electronic"
EVIDENCE_FULL = 0.25


def classify(features):
    """(style, confidence, archetype, weights) from whole-file measures."""
    f = dict(features)
    # A track with no tempo cannot be judged by any of the tempo-driven
    # families; let the two that do not need one carry it rather than scoring
    # them all off a BPM of zero.
    tempo_trust = 0.0 if not f.get("bpm") else max(0.25, min(1.0, f.get("bpm_confidence", 0.5) * 1.6))
    raw = {}
    total = 0.0
    specific = 0.0
    for fid, _label, _arch, fn in FAMILIES:
        try:
            w = max(0.0, float(fn(f)))
        except Exception:  # a missing measure must never break the verdict
            w = 0.0
        if fid not in ("ambient", "strings"):
            w *= tempo_trust
        raw[fid] = w
        total += w
        if fid != FALLBACK:
            specific += w
    if total < 1e-6:
        return None, 0.0, None, {}
    for k in raw:
        raw[k] /= total

    arche = dict.fromkeys(ARCHETYPES, 0.0)
    for fid, _label, arch, _fn in FAMILIES:
        arche[arch] += raw[fid]

    ranked = sorted(raw.items(), key=lambda kv: kv[1], reverse=True)
    top_id, top = ranked[0]
    second = ranked[1][1] if len(ranked) > 1 else 0.0
    conf = max(0.0, min(1.0, top * 2.4 * (0.45 + 0.55 * ((top - second) / top if top else 0))))
    # A share is only as good as what it is a share OF: where no rule really
    # fits, every family reads next to nothing and normalising hands all of it
    # to whichever reads least nothing — "jazz (1.00)" on a hardcore record. So
    # the confidence is capped by how much the specific rules found at all (the
    # catch-all is no evidence of anything), as the live classifier's is.
    backed = max(0.0, min(1.0, (specific - 0.05) / (EVIDENCE_FULL - 0.05)))
    conf *= backed
    arch = next(a for fid, _l, a, _w in FAMILIES if fid == top_id)
    return top_id, round(conf, 3), arch, {k: round(v, 4) for k, v in arche.items()}


# --- the job ----------------------------------------------------------------
def published_bpm(provider, deezer_id):
    """``(bpm, answered)``: Deezer's own figure for one of its tracks.

    Its public API publishes a bpm per track. Where it has one it is exact and
    free, which beats anything we could measure — and it is the same reasoning
    that takes the loudness from Deezer's GAIN rather than metering the file.

    ``answered`` says whether Deezer was actually asked and replied: a track it
    has no figure for (it reports 0) is an answer, an outage is not — and the
    two are cached for very different lengths of time (see ``tempo_hints``).
    """
    if not deezer_id or provider is None:
        return None, False
    try:
        if not provider.available():
            return None, False
        data = provider.dz.api.get_track(str(deezer_id))
    except Exception:
        return None, False
    try:
        bpm = float((data or {}).get("bpm") or 0)
    except (TypeError, ValueError):
        return None, True
    return (bpm if MIN_BPM <= bpm <= MAX_BPM else None), True


def remember_published(deezer_id, bpm, track=None):
    """Keep what Deezer answered about a track's tempo: in the row, for good.

    ``Track.deezer_bpm`` is the durable copy (0 = "Deezer was asked and has no
    figure", NULL = never asked), and an archived track also carries it in its
    sidecar's ``facts``, so it is the last time anyone asks. Never raises: this
    is a by-product of an analysis or a hint, not a condition for either.
    """
    value = float(bpm) if bpm else 0.0
    try:
        if track is None:
            track = Track.get_or_none(Track.deezer_id == str(deezer_id))
        if track is None:
            return
        if track.deezer_bpm is None:
            Track.update(deezer_bpm=value).where(
                Track.id == track.id, Track.deezer_bpm.is_null(True)
            ).execute()
            track.deezer_bpm = value
        if value and track.path and os.path.isfile(track.path):
            from . import library

            library.update_track_facts(track, {"deezer_bpm": value}, "deezer")
    except Exception:
        logger.debug("analysis: could not keep Deezer's tempo", exc_info=True)


def deezer_bpm_for(provider, track):
    """``(bpm or None, answered)``: Deezer's published tempo for a track.

    The row is read FIRST: once Deezer has answered, nobody asks again, and the
    answer outlives the process. Then the hint cache; only then Deezer itself.
    """
    if track is None or not track.deezer_id:
        return None, True
    if track.deezer_bpm is not None:
        return (track.deezer_bpm or None), True
    key = str(track.deezer_id)
    with _hint_lock:
        hit = _hints.get(key)
    if hit is not None and hit[2] and hit[0] > time.monotonic():
        remember_published(key, hit[1], track)
        return hit[1], True
    bpm, answered = published_bpm(provider, key)
    if answered:
        remember_published(key, bpm, track)
    return bpm, answered


def _deezer_bpm(provider, track):
    """Deezer's figure for an archived track, or None.

    The row's own copy comes first (see ``deezer_bpm_for``), then the answer the
    first play's hint already fetched, and only then Deezer.
    """
    return deezer_bpm_for(provider, track)[0]


# --- the published tempo, before there is a file -------------------------------
# Everything above measures the ARCHIVED file, so the one play it can never help
# is the first: the file is being written by that very play, and the player asks
# about the track before a byte of it is on disk. That is also the play where a
# tempo matters most — nothing has been heard yet, and a cold tracker spends the
# intro hunting. Deezer's own figure needs no file. So a track the player asks
# about with no verdict gets its published bpm looked up in the BACKGROUND and
# kept in memory, and it is served as a PROVISIONAL verdict — the tempo alone,
# flagged as such — until the measured one replaces it.
#
# It is served RAW. The file is what reconciles Deezer's octave
# (``_reconcile_octave``) and there is no file yet; the client's tracker applies
# the same one-sided rule live — a served tempo may be doubled by the kicks,
# never halved (webapp/rhythm/src/tempo.rs) — so a hardcore track published at
# half its tempo is corrected by the music within seconds instead of being
# animated at half speed for the length of the track.
#: A published figure does not change; an answer is good for a day.
HINT_TTL = 24 * 3600
#: ...but a lookup that could not reach Deezer is retried soon: an outage says
#: nothing about the track.
HINT_RETRY = 120
#: Entries kept, and ids waiting. The player asks about the next few tracks,
#: so these bound what a burst of requests can make the server fetch.
HINT_MAX = 4096
HINT_QUEUE_MAX = 32
# deezer id -> (expires at, bpm or None, answered)
_hints: "OrderedDict[str, tuple]" = OrderedDict()
_hint_queue: deque = deque()
_hint_queued: set[str] = set()
_hint_lock = threading.Lock()
_hint_worker = None


def tempo_hints(ids, provider):
    """``({id: bpm}, waiting)`` for tracks that have no verdict yet. Never blocks.

    The published figures already in hand come back at once; the ones not
    looked up yet are queued for ONE background worker (one request at a time:
    the public API is shared with search and the recommendations) and come back
    in ``waiting``, so the client knows to ask again in a moment.
    """
    known, waiting = {}, []
    if provider is None:
        return known, waiting
    t = time.monotonic()
    global _hint_worker
    ids = [str(i) for i in ids]
    # What Deezer already told us is in the rows: no hint is fetched twice, ever.
    stored = {}
    if ids:
        try:
            stored = {
                str(r.deezer_id): r.deezer_bpm
                for r in Track.select(Track.deezer_id, Track.deezer_bpm).where(
                    Track.deezer_id.in_(ids), Track.deezer_bpm.is_null(False)
                )
            }
        except Exception:
            logger.debug("analysis: could not read the stored tempos", exc_info=True)
    with _hint_lock:
        for ident in ids:
            if ident in stored:
                if stored[ident]:
                    known[ident] = stored[ident]
                continue
            key = str(ident)
            hit = _hints.get(key)
            if hit is not None and hit[0] > t:
                _hints.move_to_end(key)
                if hit[1]:
                    known[key] = hit[1]
                continue
            if key in _hint_queued:
                waiting.append(key)
                continue
            if len(_hint_queue) >= HINT_QUEUE_MAX:
                continue
            _hint_queue.append(key)
            _hint_queued.add(key)
            waiting.append(key)
        if _hint_queue and _hint_worker is None:
            _hint_worker = threading.Thread(
                target=_drain_hints, args=(provider,), name="dz-tempo", daemon=True
            )
            _hint_worker.start()
    return known, waiting


def _drain_hints(provider):
    global _hint_worker
    while True:
        with _hint_lock:
            if not _hint_queue:
                # Cleared under the same lock producers check it with, so an id
                # queued after this point starts a new worker rather than
                # waiting for one that is already on its way out.
                _hint_worker = None
                return
            key = _hint_queue.popleft()
        try:
            bpm, answered = published_bpm(provider, key)
        except Exception:
            bpm, answered = None, False
        if answered:
            remember_published(key, bpm)
        with _hint_lock:
            _hint_queued.discard(key)
            _hints[key] = (
                time.monotonic() + (HINT_TTL if answered else HINT_RETRY), bpm, answered
            )
            _hints.move_to_end(key)
            while len(_hints) > HINT_MAX:
                _hints.popitem(last=False)


def provisional_payload(bpm):
    """What the API serves for a track known only by its published tempo.

    The same shape as ``payload_for``, so the client reads it with the same
    code; ``provisional`` is what tells it to keep asking for the real one.
    Confidence is below a measured verdict's 0.95: the octave is unchecked.
    """
    return {
        "bpm": bpm,
        "bpmConfidence": 0.8,
        "bpmSource": "deezer",
        "style": None,
        "styleLabel": "",
        "styleConfidence": 0,
        "archetype": None,
        "archetypes": {},
        "styleSource": None,
        "embedded": False,
        "pulse": 0,
        "lufs": None,
        "lra": None,
        "version": 0,
        "analysed": False,
        "provisional": True,
    }


# How far two readings may differ and still be the same tempo. Six per cent is
# about a beat of drift across a bar, which is where two figures stop being one
# tempo measured twice.
_SAME = 0.06
# ...and how sure the file has to be before it may move Deezer's octave. High:
# Deezer is right far more often than not, and the cost of moving a correct
# figure is a whole track animated at the wrong speed.
_OCTAVE_CONF = 0.55


def _reconcile_octave(published, measured, measured_conf, published_conf, source):
    """Keep Deezer's figure, but let the file decide its OCTAVE.

    Deezer publishes a bpm per track and it is exact for most of the library —
    which is why it is taken outright. The exception is the half of this
    catalogue the rest of the world does not index well: a frenchcore or uptempo
    track at 200 BPM is very often published at 100, and that figure is then
    served to every client, seeded into the live tracker as an anchor, and used
    to pick the genre. One wrong number, everywhere.

    The file is already being measured in the same pass, so the check is free.
    It is deliberately one-sided and narrow: the measurement may only move the
    published figure by exactly one octave, only upward (the measurement's own
    prior leans low, so it halving a correct figure says nothing), and only when
    it is confident. Everything else keeps Deezer's number, including its
    precision — this returns the published value doubled, not the measured one,
    because Deezer's two decimal places are better than an eight-second window's.
    """
    if not published or not measured or measured_conf < _OCTAVE_CONF:
        return published, published_conf, source
    ratio = measured / published
    if abs(ratio - 2) < 2 * _SAME and 2 * published <= MAX_BPM:
        # The file says twice what was published, and means it.
        return round(published * 2, 2), min(published_conf, 0.8), "deezer+octave"
    return published, published_conf, source


# The tracker's alternation reading per file, for the reconciliation that
# follows the measurement in the same analysis (kept apart so _measure_tempo's
# (bpm, confidence, grid) contract is unchanged). Bounded; taken once.
_witness_lock = threading.Lock()
_witness = OrderedDict()


def _remember_witness(path, alternation):
    with _witness_lock:
        _witness[path] = alternation
        while len(_witness) > 64:
            _witness.popitem(last=False)


def _take_witness(path):
    with _witness_lock:
        return _witness.pop(path, None)


def _tracker() -> bool:
    from . import beats

    return beats.available()


#: Alternate beats this unequal in the bass mean the track's beat is every
#: OTHER tracked one (see beats.py `alternation`): measured, a one-drop
#: tracked at double time 0.21; every hard-dance record 0.93-1.00; the
#: kick-on-one-and-three records it must never halve (boom bap, pop, piano
#: rag) 0.33-0.41 — and those agree with Deezer anyway.
HALF_ALTERNATION = 0.3
#: How sure the tracker must be (the share of the track its constant tempo
#: was taken from) to be served over a published figure it disagrees with.
TRACKED_CONF = 0.5


def _reconcile_tracked(published, measured, conf, alternation=None):
    """The beat tracker's tempo, with Deezer's figure as a witness of OCTAVE
    only. (bpm, confidence, source).

    The tracker is the authority on the tempo — it is exact where Deezer's
    figure is rounded or simply wrong — and it can be wrong only one way the
    signal cannot settle: the octave of a genre whose half-time and full-time
    readings fold alike (dnb at 87 or 174, double-kick metal at 90 or 180).
    So: Deezer at TWICE the tracked tempo moves it up an octave; Deezer at
    HALF is Deezer's own well-known listing of hardcore and is ignored —
    unless alternate tracked beats are clearly unequal in the bass, which is a
    half-time groove tracked at double time (a one-drop), and both witnesses
    then agree; any other disagreement goes to the tracker when it is sure,
    to Deezer when it is not.
    """
    if not published:
        return measured, conf, "measured"
    r = published / measured
    if abs(r - 1) < _SAME:
        return measured, max(conf, 0.9), "measured"
    if abs(r / 2 - 1) < _SAME and measured * 2 <= MAX_BPM:
        return round(measured * 2, 3), max(conf, 0.85), "measured+octave"
    if abs(r * 2 - 1) < _SAME:
        if alternation is not None and alternation < HALF_ALTERNATION and measured / 2 >= MIN_BPM:
            return round(measured / 2, 3), max(conf, 0.85), "measured+octave"
        return measured, conf, "measured"
    if conf >= TRACKED_CONF:
        return measured, conf, "measured"
    return published, 0.8, "deezer"


# --- is Deezer's figure right? ---------------------------------------------------
#: Below this the file's own measurement is not a witness either way.
AUDIT_MIN_CONF = 0.3


def tempo_relation(published, measured):
    """How Deezer's figure relates to the file's: ``agree``, ``half`` (Deezer
    lists half the file's tempo — the hardcore case), ``double``, ``triplet``
    (3:2 either way) or ``other``."""
    r = measured / published
    for name, k in (("agree", 1.0), ("half", 2.0), ("double", 0.5),
                    ("triplet", 1.5), ("triplet", 2 / 3)):
        if abs(r / k - 1) < _SAME:
            return name
    return "other"


def audit_published_tempo(provider, limit=200, progress=None):
    """Deezer's published tempo against the one measured from each archived file.

    "Are Deezer's BPMs right?" has one useful answer, and it is about THIS
    library: the catalogue is uneven — a figure that is exact for house can sit
    an octave low for a whole genre (a 200 BPM frenchcore track is very often
    listed at 100) — and what the player does with it depends on which. So
    this walks the most-played archived tracks, asks Deezer for its figure,
    measures the file, and counts how the two relate, per stored style.

    The measurement is a witness, not a referee: its own octave can be wrong,
    which is why a low-confidence reading is counted apart (``unsure``) and
    every disagreement is listed for a person to listen to.
    """
    say = progress or (lambda *_: None)
    stats = {
        "scanned": 0, "published": 0, "none": 0, "unsure": 0,
        "agree": 0, "half": 0, "double": 0, "triplet": 0, "other": 0,
        "by_style": {}, "disagree": [],
        "error": None,
    }
    if provider is None:
        stats["error"] = "the Deezer proxy is disabled: there is no published figure to check"
        return stats
    if not ffmpeg_available():
        stats["error"] = "ffmpeg is not installed (the file's tempo is measured with it)"
        return stats
    query = (
        Track.select()
        .where(Track.deezer_id.is_null(False), Track.last_modification > 0)
        .order_by(Track.play_count.desc(), Track.id)
        .limit(max(1, int(limit)) * 2)
    )
    for track in query:
        if stats["scanned"] >= limit:
            break
        if not track.path or not os.path.isfile(track.path):
            continue
        stats["scanned"] += 1
        bpm, answered = deezer_bpm_for(provider, track)
        if not answered:
            stats["error"] = "Deezer could not be reached; the audit stopped early"
            stats["scanned"] -= 1
            break
        if not bpm:
            stats["none"] += 1
            continue
        stats["published"] += 1
        try:
            measured, conf, _grid = _measure_tempo(track.path)
        except Exception as exc:
            logger.debug("bpm audit: measuring %s failed: %s", track.path, exc)
            measured, conf = 0.0, 0.0
        if not measured or conf < AUDIT_MIN_CONF:
            stats["unsure"] += 1
            continue
        rel = tempo_relation(bpm, measured)
        stats[rel] += 1
        row = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
        style = (row.style if row is not None else None) or "?"
        per = stats["by_style"].setdefault(style, {"agree": 0, "total": 0})
        per["total"] += 1
        per["agree"] += rel == "agree"
        if rel != "agree":
            stats["disagree"].append({
                "track": f"{track.artist.name} - {track.title}",
                "style": style, "deezer": bpm, "file": measured,
                "confidence": conf, "relation": rel,
            })
        if stats["scanned"] % 10 == 0:
            say(f"  {stats['scanned']} checked...")
    return stats


_STREAM_LINE = re.compile(r"Stream #\d+:\d+[^:]*: Audio: [^,]+, (\d+) Hz, ([^,]+)")
_CHANNELS = {"mono": 1, "stereo": 2, "2.1": 3, "quad": 4, "4.0": 4, "5.0": 5, "5.1": 6,
             "6.1": 7, "7.1": 8}


def probe_audio(path):
    """``(sample rate, channels)`` of the first audio stream, read from ffmpeg's
    own banner — the image ships ffmpeg alone, no ffprobe. ``ValueError`` with
    ffmpeg's words when there is no audio stream to read."""
    proc = subprocess.run(  # nosec B603 B607 - fixed argv, ffmpeg from PATH, no shell
        ["ffmpeg", "-hide_banner", "-nostdin", "-i", path],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=60, check=False,
    )
    err = proc.stderr.decode("utf-8", "replace")
    m = _STREAM_LINE.search(err)
    if not m:
        raise ValueError(ffmpeg_tail(err) or "no audio stream")
    layout = m.group(2).strip()
    channels = _CHANNELS.get(layout.split("(")[0])
    if channels is None:
        n = re.match(r"(\d+) channels", layout)
        channels = int(n.group(1)) if n else 2
    return int(m.group(1)), channels


def analyze_file(path, with_embedding=True):
    """Measure an audio file that is NOT a library track (a 30 s preview): the
    same spectral pass, tempo and extractor as ``analyze_track_verbose`` and the
    same decision, but nothing is stored. Returns ``{"bpm", "bpm_confidence",
    "verdict", "feats"}`` or raises. Used by the explorer to check that what it
    found on Deezer sounds like the genre it was looking for."""
    if not ffmpeg_available():
        raise RuntimeError("ffmpeg is not installed")
    feats = _spectral(path)
    from . import embedding as emb, onedecode

    decoded = onedecode.measure(path, samples=with_embedding and emb.available())
    bpm, conf, pulse = None, 0.0, 0.0
    try:
        measured, mconf, pulse = _measure_tempo(path, decoded)
        if measured:
            bpm, conf = measured, mconf
    except Exception:
        logger.debug("analysis: tempo pass failed for %s", path, exc_info=True)
    vec = None
    if with_embedding:
        try:
            if emb.available():
                vec, _why = emb.embed_file_verbose(path, decoded and decoded.samples)
        except Exception:
            logger.debug("analysis: embedding failed for %s", path, exc_info=True)
    feats.update(
        bpm=bpm or 0.0, bpm_confidence=conf, pulse=pulse,
        lra=feats.get("lra") if feats.get("lra") is not None else 7.0,
        lufs=feats.get("lufs"),
    )
    verdict = _decide_style(None, feats, vec)
    return {"bpm": bpm, "bpm_confidence": conf, "verdict": verdict, "feats": feats,
            "embedded": vec is not None}


def analyze_track(track: Track, provider=None, force: bool = False):
    """Measure one archived track and store the verdict. Returns the row."""
    return analyze_track_verbose(track, provider, force=force)[0]


def analyze_track_verbose(track: Track, provider=None, force: bool = False):
    """``(row, reason)`` — exactly one of which is set.

    Same contract as ``embedding.embed_file_verbose``, and it exists for the
    same reason: "analysis failed" is not a sentence anybody can act on. A
    file deleted from under us, an archive that was written truncated, an
    ffmpeg build without ``aspectralstats`` and a database that refused the
    write are four different problems with four different fixes, and they all
    used to arrive as the same word. The reason names the STAGE and repeats
    what the stage itself said, so the operator reads a cause rather than a
    verdict.
    """
    if track is None:
        return None, "no track"
    if not track.path:
        return None, "the track has no file path (it was never archived)"
    if not os.path.isfile(track.path):
        # The DB says archived, the disk disagrees. Worth its own sentence:
        # it is the one failure that is not about the audio at all.
        return None, f"file missing from the archive ({track.path})"
    if not ffmpeg_available():
        return None, "ffmpeg is not installed (analysis decodes audio with it)"
    existing = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
    if existing and not force and existing.version >= ANALYSIS_VERSION:
        return existing, None

    t0 = time.monotonic()
    try:
        feats = _spectral(track.path)
    except subprocess.TimeoutExpired:
        logger.warning(
            "analysis: spectral pass timed out after %ss for %s",
            FFMPEG_TIMEOUT, track.path,
        )
        return None, f"spectral pass: timed out after {FFMPEG_TIMEOUT}s"
    except Exception as exc:
        logger.warning(
            "analysis: spectral pass failed for %s: %s", track.path, exc, exc_info=True
        )
        return None, f"spectral pass: {exc}"

    # The tempo, then the embedding (when this server can make one: it rides the same
    # decode budget), then the one decision both paths share.
    from . import embedding as emb, onedecode

    decoded = onedecode.measure(
        track.path, samples=emb.available() and not emb.has_current(track)
    )
    measured, conf, pulse = None, 0.0, 0.0
    alternation = None
    try:
        measured, conf, pulse = _measure_tempo(track.path, decoded)
        alternation = _take_witness(track.path)
    except Exception as exc:
        # Not fatal: a track with no tempo is still worth a style verdict.
        logger.warning(
            "analysis: tempo pass failed for %s: %s", track.path, exc, exc_info=True
        )
    vec = None
    try:
        if emb.available():
            vec = emb.ensure_embedding(track, decoded and decoded.samples)
    except Exception as exc:
        logger.warning(
            "analysis: embedding failed for %s: %s", track.path, exc, exc_info=True
        )
    return _store_verdict(
        track, existing, provider, feats, (measured, conf, pulse, alternation),
        _tracker(), vec, t0,
    )


def _store_verdict(track, existing, provider, feats, tempo, tracked, vec, t0, origin="server"):
    """Everything after the measuring, shared by the server's own pass and by the
    measures a client (the admin's browser, webapp/measure) sends: reconcile the tracked
    tempo with Deezer's figure, decide the style (tag, head, rules) and store the row.
    ``tempo`` is ``(measured bpm or None, confidence, pulse, alternation or None)``."""
    measured, conf, pulse, alternation = tempo
    bpm = _deezer_bpm(provider, track)
    # Where the TEMPO came from, which is not where the style came from. One
    # variable used to carry both, and since the style is decided later it
    # simply overwrote this: every row in the table says its bpm came from the
    # "heuristic", whatever actually produced it.
    bpm_source = "deezer" if bpm else None
    bpm_conf = 0.95 if bpm else 0.0
    try:
        if measured and tracked:
            bpm, bpm_conf, bpm_source = _reconcile_tracked(bpm, measured, conf, alternation)
        elif not bpm and measured:
            bpm, bpm_conf, bpm_source = measured, conf, "measured"
        elif bpm and measured:
            bpm, bpm_conf, bpm_source = _reconcile_octave(
                bpm, measured, conf, bpm_conf, bpm_source
            )
    except Exception as exc:
        logger.warning(
            "analysis: tempo reconcile failed for %s: %s", track.path, exc, exc_info=True
        )

    feats.update(
        bpm=bpm or 0.0,
        bpm_confidence=bpm_conf,
        pulse=pulse,
        # Defaults keep the classifier honest when ebur128 said nothing.
        lra=feats.get("lra") if feats.get("lra") is not None else 7.0,
        lufs=feats.get("lufs"),
    )
    try:
        verdict = _decide_style(track, feats, vec)
    except Exception as exc:
        logger.warning(
            "analysis: classify failed for %s: %s", track.path, exc, exc_info=True
        )
        return None, f"classify: {exc}"
    style, style_conf, arch = verdict["style"], verdict["conf"], verdict["arch"]
    weights, source, model_dist = verdict["weights"], verdict["source"], verdict["model"]

    payload = {
        "centroid": round(feats["centroid"], 1),
        "rolloff": round(feats["rolloff"], 1),
        "spread": round(feats["spread"], 1),
        "flatness": round(feats["flatness"], 4),
        "entropy": round(feats["entropy"], 4),
        "fluxPeak": round(feats["flux_peak"], 3),
        "lufs": round(feats["lufs"], 2) if feats["lufs"] is not None else None,
        "lra": round(feats["lra"], 2),
        "pulse": pulse,
        "archetypes": weights,
        "styleSource": source,
        "model": model_dist,
        "embedded": vec is not None,
        "took": round(time.monotonic() - t0, 2),
    }
    if origin != "server":
        payload["measuredBy"] = origin
    if verdict["level"]:
        payload["styleLevel"] = verdict["level"]
    row = existing or TrackAnalysis(track=track)
    row.version = ANALYSIS_VERSION
    row.embed_version = _embed_stamp(vec)
    row.decided_head = current_head_id()
    row.analyzed = now()
    row.bpm = bpm
    row.bpm_confidence = bpm_conf
    row.bpm_source = bpm_source
    row.style = style
    row.style_confidence = style_conf
    row.archetype = arch
    row.data = json.dumps(payload, separators=(",", ":"))
    try:
        row.save(force_insert=existing is None)
    except Exception as exc:
        logger.warning(
            "analysis: storing the verdict failed for %s: %s",
            track.path, exc, exc_info=True,
        )
        return None, f"database: {exc}"
    apply_measured_gain(track, feats.get("lufs"))
    logger.info(
        "analysed %s: %s bpm (%s), %s (%.2f) in %.1fs",
        track.path, bpm, bpm_source, style, style_conf, payload["took"],
    )
    return row, None


def gate_tempo(attacks, tracker, grid):
    """``(bpm, confidence, pulse, alternation)`` from what a client's tracker measured
    (webapp/measure: ``tempo.rs`` and ``lowband.rs``), through the very gates
    ``_measure_tempo`` puts on the server's own: too few bass attacks a minute, too
    little salience or a tempo out of range mean no tempo at all. ``(None, 0, 0, None)``
    then. The reconciliation with Deezer's figure is `_store_verdict`'s, as for the server."""
    none = (None, 0.0, 0.0, None)
    if not tracker or attacks is None or attacks < MIN_ATTACKS_PER_MINUTE:
        return none
    if tracker.get("salience", 0.0) < MIN_BEAT_SALIENCE:
        return none
    bpm = tracker.get("bpm")
    if not bpm or not (MIN_BPM <= bpm <= MAX_BPM):
        return none
    return (round(float(bpm), 3), round(float(tracker.get("confidence", 0.0)), 3),
            round(float(grid or 0.0), 3), tracker.get("alternation"))


def analyze_from_client(track, spectral, tempo, provider=None, vec=None, force=False):
    """Store the verdict of measures taken by a client: ``spectral`` is
    ``_parse_spectral``'s dict, ``tempo`` is ``gate_tempo``'s tuple. Returns
    ``(row, reason)`` like ``analyze_track_verbose``; the decision (tag, head, rules) is
    the server's, from these numbers, so a client never classifies anything."""
    if track is None or not track.path or not os.path.isfile(track.path):
        return None, "file missing from the archive"
    existing = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
    if vec is not None:
        from . import embedding as emb

        if not emb.save_embedding(track, vec):
            vec = None  # not stored: do not decide on a vector the next read will not find
    if existing and not force and existing.version >= ANALYSIS_VERSION:
        if vec is not None:
            store_client_embedding(existing, vec)
        return existing, None
    feats = dict(spectral)
    return _store_verdict(track, existing, provider, feats, tempo, True, vec,
                          time.monotonic(), origin="client")


def decode_client_vector(payload):
    """A client's embedding -> the vector, or raises ``ValueError`` saying why.

    ``payload`` is ``{"version": EMBED_VERSION, "data": <base64 of EMBED_DIM float16>}``,
    the sidecar's own layout, so what is stored is byte for byte what was sent."""
    import base64
    import binascii
    import struct

    from . import embedding as emb

    if not isinstance(payload, dict):
        raise ValueError("embedding must be an object")
    if payload.get("version") != emb.EMBED_VERSION:
        raise ValueError(f"embedding version {payload.get('version')!r}, this server's is {emb.EMBED_VERSION}")
    data = payload.get("data")
    if not isinstance(data, str) or len(data) > 4 * emb.EMBED_DIM:
        raise ValueError("embedding data is missing or too long")
    try:
        raw = base64.b64decode(data, validate=True)
    except (binascii.Error, ValueError):
        raise ValueError("embedding data is not base64")
    if len(raw) != emb.EMBED_DIM * 2:
        raise ValueError(f"embedding is {len(raw) // 2} wide, expected {emb.EMBED_DIM}")
    vec = list(struct.unpack(f"<{emb.EMBED_DIM}e", raw))
    if any(v != v or v in (float("inf"), float("-inf")) for v in vec):
        raise ValueError("embedding holds a non-finite number")
    return vec


def store_client_embedding(row, vec):
    """A client's vector for a track whose measures are already stored: the stamp
    says so, and the style is decided again from the vector (no audio read).
    Returns True when the style changed."""
    from . import embedding as emb

    if not emb.save_embedding(row.track, vec):
        return False
    TrackAnalysis.update(embed_version=emb.EMBED_VERSION).where(
        TrackAnalysis.track == row.track_id
    ).execute()
    row.embed_version = emb.EMBED_VERSION
    return redecide(row, vec=vec)


#: ``Track.gain`` is what the player reads as the track's loudness (it applies
#: ``-(gain + 18.4)``). Measured integrated loudness maps onto it as
#: ``gain = lufs + offset``. Theoretical value: Deezer's reference is 18.4 and
#: the measure targets -18 LUFS, hence -0.4 dB. ``tools/gain_calibrate.py`` gives
#: the median on a real library.
GAIN_FROM_LUFS_OFFSET = -0.4


def gain_from_lufs(lufs):
    """The ``Track.gain`` value for a measured integrated loudness, or None."""
    try:
        v = float(lufs)
    except (TypeError, ValueError):
        return None
    if v != v or v in (float("inf"), float("-inf")) or not -70.0 < v < 5.0:
        return None  # ebur128 reads -inf on silence: no loudness, no gain
    return round(v + GAIN_FROM_LUFS_OFFSET, 2)


def apply_measured_gain(track, lufs):
    """Store the measured gain on the row (an archive or an upload alike)."""
    gain = gain_from_lufs(lufs)
    if gain is None:
        return False
    try:
        Track.update(gain=gain).where(Track.id == track.id).execute()
    except Exception:
        logger.debug("analysis: could not store the gain", exc_info=True)
        return False
    track.gain = gain
    return True


def regain_from_analyses(page_size=500):
    """The gain of every analysed track, from the stored measure: no ffmpeg.

    A quick pass over ``TrackAnalysis.data`` (the ``lufs`` it carries); returns
    how many rows changed.
    """
    changed = 0
    after = None
    while True:
        q = TrackAnalysis.select(TrackAnalysis.track, TrackAnalysis.data)
        if after is not None:
            q = q.where(TrackAnalysis.track > after)
        rows = list(q.order_by(TrackAnalysis.track).limit(page_size))
        if not rows:
            return changed
        after = rows[-1].track_id
        for r in rows:
            try:
                lufs = (json.loads(r.data or "{}") or {}).get("lufs")
            except ValueError:
                continue
            gain = gain_from_lufs(lufs)
            if gain is None:
                continue
            changed += Track.update(gain=gain).where(
                Track.id == r.track_id, (Track.gain.is_null()) | (Track.gain != gain)
            ).execute()


def _lost_loudness(track, row) -> bool:
    """A current verdict whose loudness never landed.

    Two ways in: the meter was dropped on an ffmpeg abort, or the row predates
    the gain being measured from the file. Either way ``Track.gain`` is null
    and the row's ``lufs`` is null, and the row is CURRENT, so nothing would
    ever measure it again."""
    if track.gain is not None:
        return False
    try:
        data = json.loads(row.data or "{}") or {}
    except ValueError:
        return False
    return data.get("lufs") is None


def repair_loudness(track, row):
    """Measure the loudness alone and write it where a spectral run lost it.

    Returns None when the gain is now there, or the reason it is not. It writes
    the ``lufs`` back into the stored measure too, so the next pass sees a track
    that is finished and does not decode it again; a silent file has no
    loudness to find and says so."""
    lufs, lra = measure_loudness(track.path)
    if gain_from_lufs(lufs) is None:
        return "no loudness (silent, or nothing measurable)"
    try:
        data = json.loads(row.data or "{}") or {}
    except ValueError:
        data = {}
    data["lufs"] = round(lufs, 2)
    if lra is not None:
        data["lra"] = round(lra, 2)
    row.data = json.dumps(data, separators=(",", ":"))
    row.save(only=[TrackAnalysis.data])
    apply_measured_gain(track, lufs)
    return None


_FAMILY_ARCH = {fid: arch for fid, _label, arch, _fn in FAMILIES}


def current_head_id() -> str:
    """The id of the genre head deciding verdicts now ("none" for no head): the
    value ``TrackAnalysis.decided_head`` is stamped with."""
    from . import genre as gen

    try:
        head = gen.active_head()
    except Exception:
        return "none"
    return str(head["id"]) if head else "none"


def _embed_stamp(vec) -> int:
    """``TrackAnalysis.embed_version`` for a vector: this generation's number
    when it is the current layout, else 0 (none, or an older width)."""
    from . import embedding as emb

    return emb.EMBED_VERSION if emb.vector_is_current(vec) else 0


def _decide_style(track, feats, vec):
    """A track's style from its measures, its embedding and its tag:
    ``{style, conf, arch, weights, source, model, level}``.

    One decision, three sources in order of authority — and the ONE place that
    order is written, shared by the analysis (which measures first) and by
    ``redecide`` (which re-reads what was measured when a head or a tag moves).
    """
    style, style_conf, arch, weights = classify(feats)
    out = {"style": style, "conf": style_conf, "arch": arch, "weights": weights,
           "source": "heuristic", "model": None, "level": None}
    # A label the user applied by hand is the strongest signal there is, and the
    # ONLY one that is not a guess: it is a person saying what this track is. It
    # is applied before the head, so tagging a track also makes it a better
    # training example rather than being argued with by the model it trained.
    tag = manual_tag(track)
    if tag is not None:
        out.update(style=tag.name, conf=1.0, source="tag")
        if tag.archetype in ARCHETYPES:
            out["arch"] = tag.archetype
        return out
    # Next, the genre a LOCAL file's owner wrote into its tags (file_genre):
    # a person's answer too, only not given here.
    written = file_genre(track)
    if written is not None:
        out.update(style=written[0], conf=1.0, source="file")
        if written[1] in ARCHETYPES:
            out["arch"] = written[1]
        return out
    # Failing that, a head trained on the user's OWN vocabulary outranks the
    # heuristic, and should: the rules encode what genres tend to look like in
    # general, while the head was taught what they look like in THIS library. It
    # only speaks when it is reasonably sure — of a label, or failing that of the
    # label's FAMILY (genre.decide) — so an unfamiliar track still falls through
    # to the rules rather than being forced into the nearest label.
    if vec is None:
        return out
    try:
        from . import genre as gen

        extra = None
        if gen.reads_extras():
            # How the track is built, and its tempo, for a head that reads them.
            from . import construction as cx

            extra = cx.raw_extras(feats.get("bpm"), cx.load(track))
        verdict = gen.decide(vec, MODEL_MIN_CONFIDENCE, MODEL_MIN_MARGIN, extra)
    except Exception as exc:
        logger.warning(
            "analysis: genre head failed for %s: %s", getattr(track, "path", track), exc, exc_info=True
        )
        return out
    if verdict:
        if verdict["level"] in ("family", "ancestor"):
            fam_arch = _FAMILY_ARCH.get(verdict["style"]) or gen.archetype_for(verdict["style"])
        else:
            fam_arch = gen.archetype_for(verdict["style"])
        out.update(style=verdict["style"], conf=verdict["conf"], source="model",
                   model=verdict["dist"], level=verdict["level"], arch=fam_arch or out["arch"])
    return out


def _stored_features(row, data):
    """The measures ``classify`` reads, back out of a stored verdict — so the
    decision can be taken again without decoding the file. None for a row too
    old to carry them (it will be re-measured by the backfill anyway)."""
    try:
        return {
            "centroid": float(data["centroid"]),
            "rolloff": float(data["rolloff"]),
            "spread": float(data.get("spread") or 0.0),
            "flatness": float(data["flatness"]),
            "entropy": float(data["entropy"]),
            "flux_peak": float(data["fluxPeak"]),
            "lufs": data.get("lufs"),
            "lra": float(data["lra"]) if data.get("lra") is not None else 7.0,
            "pulse": float(data.get("pulse") or 0.0),
            "bpm": float(row.bpm or 0.0),
            "bpm_confidence": float(row.bpm_confidence or 0.0),
        }
    except (KeyError, TypeError, ValueError):
        return None


def redecide(row, vec=False, head_id=None):
    """Take a stored row's style decision again, from what is stored: the
    measures in its data, the track's current tag, the ACTIVE head on the
    track's stored vector. No ffmpeg, no decode. Returns True when it changed.

    ``vec``: the vector if the caller has it, None for none, or False (the
    default) to read the sidecar when a head is active.
    """
    def stamp_only():
        # Nothing to decide FROM (no stored measures): say it was looked at, or
        # the row would count as out of date for ever.
        stamp = head_id if head_id is not None else current_head_id()
        if row.decided_head != stamp:
            row.decided_head = stamp
            TrackAnalysis.update(decided_head=stamp).where(
                TrackAnalysis.track == row.track_id
            ).execute()
        return False

    try:
        data = json.loads(row.data) if row.data else {}
    except (TypeError, ValueError):
        return stamp_only()
    feats = _stored_features(row, data)
    if feats is None:
        return stamp_only()
    track = row.track
    if vec is False:
        vec = None
        from . import genre as gen

        if gen.active_head() is not None:
            from . import embedding as emb

            vec = emb.load_embedding(track)
    try:
        v = _decide_style(track, feats, vec)
    except Exception:
        logger.warning("analysis: re-deciding %s failed", row.track_id, exc_info=True)
        return False
    same = (
        row.style == v["style"]
        and row.archetype == v["arch"]
        and abs((row.style_confidence or 0.0) - (v["conf"] or 0.0)) < 1e-4
        and data.get("styleSource", "heuristic") == v["source"]
        and data.get("styleLevel") == v["level"]
    )
    stamp = head_id if head_id is not None else current_head_id()
    if same:
        if row.decided_head != stamp:
            # Nothing moved, but the row now says it was decided under THIS head
            # — so the library can tell "up to date" from "never looked at".
            row.decided_head = stamp
            TrackAnalysis.update(decided_head=stamp).where(
                TrackAnalysis.track == row.track_id
            ).execute()
        return False
    row.decided_head = stamp
    row.style, row.style_confidence, row.archetype = v["style"], v["conf"], v["arch"]
    data.update(archetypes=v["weights"], styleSource=v["source"], model=v["model"])
    if v["level"]:
        data["styleLevel"] = v["level"]
    else:
        data.pop("styleLevel", None)
    row.data = json.dumps(data, separators=(",", ":"))
    # The row may have been read a while ago (reapply_head holds a page of
    # them). One measured again since then has decided its own style under the
    # current head, from newer measures: leave it alone rather than write this
    # page's copy of `data` back over it.
    fresh = (
        TrackAnalysis.select(TrackAnalysis.analyzed)
        .where(TrackAnalysis.track == row.track_id)
        .tuples()
        .first()
    )
    if fresh is None or fresh[0] != row.analyzed:
        return False
    # And only the verdict's own columns: never the measure (version, bpm…).
    row.save(only=[
        TrackAnalysis.style, TrackAnalysis.style_confidence, TrackAnalysis.archetype,
        TrackAnalysis.data, TrackAnalysis.decided_head,
    ])
    return True


def reapply_head(on_stats=None, should_stop=None, page_size=None):
    """Re-decide every measured track's style under the head that is active
    NOW (or under none), from what is stored. Returns the stats.

    A head's verdict used to be frozen at the moment a track was measured, so a
    model trained today only reached tracks archived after it — the rest took
    "Reclasser tout", which re-runs ffmpeg over the whole library for an answer
    that needs none of it: the measures and the vector are already on disk, and
    the head is a few matrix products. Measured: 2 ms a track for a linear head,
    52 ms for a two-layer one in plain Python, well under a millisecond with
    numpy — a whole library in seconds to minutes, not hours.
    """
    from ..db import TrackAnalysis

    stats = {"total": TrackAnalysis.select().count(), "scanned": 0, "changed": 0,
             "model": 0, "family": 0, "tag": 0, "file": 0, "heuristic": 0}
    size = page_size or PAGE_SIZE
    last = None
    head_id = current_head_id()
    while True:
        if should_stop and should_stop():
            break
        q = TrackAnalysis.select().order_by(TrackAnalysis.track)
        if last is not None:
            q = q.where(TrackAnalysis.track > last)
        page = list(q.limit(size))
        if not page:
            break
        for row in page:
            if redecide(row, head_id=head_id):
                stats["changed"] += 1
            try:
                data = json.loads(row.data or "{}")
            except (TypeError, ValueError):
                data = {}
            source = data.get("styleSource", "heuristic")
            key = "family" if (source == "model" and data.get("styleLevel") in ("family", "ancestor")) else source
            if key in stats:
                stats[key] += 1
            stats["scanned"] += 1
        last = page[-1].track_id
        if on_stats:
            on_stats(dict(stats))
    return stats


#: Meta keys (Meta.key is 32 characters): the verdicts' generation, and the
#: head the library was last re-decided under.
VERDICT_GEN_KEY = "genre_gen"
RELABEL_HEAD_KEY = "genre_relabeled"
_gen_cache = {"at": 0.0, "value": 0}


def verdict_generation():
    """A number that moves whenever stored verdicts moved wholesale (a new head
    re-applied to the library). The player keeps verdicts on the device and
    never re-asks a track it has one for; this is what tells it to drop them."""
    t = time.monotonic()
    if t - _gen_cache["at"] < 5.0:
        return _gen_cache["value"]
    from ..db import Meta

    try:
        row = Meta.get_or_none(Meta.key == VERDICT_GEN_KEY)
        value = int(row.value) if row is not None else 0
    except (TypeError, ValueError):
        value = 0
    _gen_cache.update(at=t, value=value)
    return value


def bump_verdict_generation():
    from ..db import Meta

    value = verdict_generation() + 1
    row = Meta.get_or_none(Meta.key == VERDICT_GEN_KEY)
    if row is None:
        Meta.create(key=VERDICT_GEN_KEY, value=str(value))
    else:
        row.value = str(value)
        row.save()
    _gen_cache.update(at=time.monotonic(), value=value)
    return value


def relabeled_head():
    """The head id ("none" for no head) the library was last re-decided under,
    or None if it never was."""
    from ..db import Meta

    row = Meta.get_or_none(Meta.key == RELABEL_HEAD_KEY)
    return row.value if row is not None else None


def mark_relabeled(head_id):
    from ..db import Meta

    value = str(head_id)
    row = Meta.get_or_none(Meta.key == RELABEL_HEAD_KEY)
    if row is None:
        Meta.create(key=RELABEL_HEAD_KEY, value=value)
    else:
        row.value = value
        row.save()


# A file's own genre tag that says nothing: not worth serving as a genre.
_JUNK_GENRES = {
    "", "other", "others", "unknown", "misc", "miscellaneous", "genre", "none",
    "various", "na", "undefined", "default", "music", "audio", "autre", "divers",
    "inconnu",
}


def _fold_genre(name):
    text = unicodedata.normalize("NFKD", str(name or ""))
    return "".join(c for c in text.lower() if c.isalnum())


def file_genre(track):
    """``(label, archetype)`` from the genre written in a file's own tags, or None.

    A file somebody uploaded carries the genre its owner gave it, and that is a
    person's answer, not a guess — it used to be read into ``Track.genre`` and
    then ignored by everything that serves a genre. It applies to every file
    whose ``Track.genre`` comes from tags somebody wrote: an archive is no longer
    tagged with Deezer's broad album genre ("Dance"), so a Deezer row carries one
    only if its owner gave it. The first of several ("A; B", "A/B")
    is taken, and it is matched against the studio's tags and the engine's
    vocabulary (case, accents and punctuation folded) so it comes back under
    the name the player knows; a genre nobody knows is served under its own.
    """
    if track is None:
        return None
    raw = getattr(track, "genre", None)
    if not raw:
        return None
    first = re.split(r"[;,/|\\]|\x00", str(raw))[0].strip()[:64]
    key = _fold_genre(first)
    if key in _JUNK_GENRES or len(key) < 2:
        return None
    try:
        for t in GenreTag.select(GenreTag.name, GenreTag.archetype):
            if _fold_genre(t.name) == key:
                return t.name, t.archetype
    except Exception:
        logger.debug("analysis: could not read the studio's tags", exc_info=True)
    for label, arch in known_genres():
        if _fold_genre(label) == key:
            return label, arch
    for fid, label, arch, _fn in FAMILIES:
        if _fold_genre(fid) == key:
            return label, arch
    return first, None


def payload_for(row, tag=None, from_file=None):
    """What the API serves for one track.

    ``tag`` is the track's manual label, when it has one. A hand-applied genre
    outranks anything a head or the rules produced — the user said so — so it is
    served in place of the measured style rather than next to it, and its label
    is the tag's own name (a label the user invented has no entry in
    ``FAMILY_LABEL``).

    ``from_file`` is ``file_genre``'s answer for a local file: the genre its
    owner wrote into it. Below a studio tag (the admin's choice, made here) and
    above anything measured.
    """
    if row is None and tag is None and from_file is None:
        return None
    if tag is None and from_file is not None:
        label, arch = from_file
        return {
            "bpm": row.bpm if row is not None else None,
            "bpmConfidence": row.bpm_confidence if row is not None else 0,
            "bpmSource": row.bpm_source if row is not None else None,
            "style": label,
            "styleLabel": label,
            "styleConfidence": 1.0,
            "archetype": arch,
            "archetypes": {},
            "styleSource": "file",
            "embedded": False,
            "pulse": 0,
            "lufs": None,
            "lra": None,
            "version": row.version if row is not None else 0,
            "analysed": row is not None,
        }
    if tag is not None:
        return {
            "bpm": row.bpm if row is not None else None,
            "bpmConfidence": row.bpm_confidence if row is not None else 0,
            "bpmSource": row.bpm_source if row is not None else None,
            "style": tag.name,
            "styleLabel": tag.name,
            "styleConfidence": 1.0,
            "archetype": tag.archetype,
            "archetypes": {},
            "styleSource": "tag",
            "embedded": False,
            "pulse": 0,
            "lufs": None,
            "lra": None,
            "version": row.version if row is not None else 0,
            "analysed": row is not None,
        }
    try:
        data = json.loads(row.data) if row.data else {}
    except (TypeError, ValueError):
        data = {}
    return {
        "bpm": row.bpm,
        "bpmConfidence": row.bpm_confidence,
        "bpmSource": row.bpm_source,
        "style": row.style,
        "styleLabel": FAMILY_LABEL.get(row.style or "", ""),
        "styleConfidence": row.style_confidence,
        "archetype": row.archetype,
        "archetypes": data.get("archetypes") or {},
        # Where the style came from: the user's own trained head, or the rules.
        "styleSource": data.get("styleSource", "heuristic"),
        "embedded": bool(data.get("embedded")),
        "pulse": data.get("pulse", 0),
        "lufs": data.get("lufs"),
        "lra": data.get("lra"),
        "version": row.version,
        "analysed": True,
    }


def manual_tag(track):
    """The track's hand-applied genre, or None.

    One tag per track (see webui/genre.py::genre_label), so this is a single
    row rather than a list to arbitrate.
    """
    if track is None:
        return None
    try:
        from ..db import TrackTag

        row = (
            TrackTag.select(TrackTag, GenreTag)
            .join(GenreTag)
            .where(TrackTag.track == track)
            .first()
        )
        return row.tag if row is not None else None
    except Exception:
        logger.debug("analysis: could not read the manual tag", exc_info=True)
        return None


def request_analysis(track: Track, provider=None) -> bool:
    """Queue a measurement because a CLIENT asked, rather than the archiver.

    Same daemon-thread-and-semaphore job as ``queue_analysis``, gated only on
    being ABLE to measure (ffmpeg and a file on disk): the player no longer
    classifies anything itself, so whatever this measures is all it will get.

    Returns whether the job was accepted, so the caller can tell the client to
    come back for the answer. A refused request is not an error: it means this
    server has nothing to add, and the client keeps its own reading.
    """
    if track is None:
        return False
    key = str(track.id)
    # A job already running is worth coming back for whoever started it — the
    # archiver queues one at the end of every first play, and that is exactly
    # the verdict a player hearing the track for the first time is waiting on.
    with _inflight_lock:
        if key in _inflight:
            return True
    if not ffmpeg_available():
        return False
    if not track.path or not os.path.isfile(track.path):
        return False
    # No longer gated on a head or the extractor: the player runs no
    # classifier of its own any more, so the server's measurement — its rules,
    # its tempo — is the only genre and the only tempo a track will ever get.
    queue_analysis(track, provider)
    with _inflight_lock:
        return key in _inflight



def _under_test() -> bool:
    try:
        from flask import current_app, has_app_context

        return bool(has_app_context() and current_app.testing)
    except Exception:
        return False


def queue_analysis(track: Track, provider=None):
    """Measure a track in the background. Never blocks, never raises.

    Archiving is what makes a track ours, and this is a consequence of it — so
    it is queued there, exactly like the lyrics and the cover. It runs on a
    single worker thread over a bounded queue: the analysis has no deadline
    and must never be the reason a download, a stream or a shutdown waits.
    """
    if not track or not ffmpeg_available():
        return
    if _under_test():
        # Nothing starts in the background under app.testing (the automatch
        # rule): a job outliving its test decoded files of the next one and
        # held CPU and the analysis slot while other tests ran.
        return
    global _worker
    key = str(track.id)
    with _inflight_lock:
        if key in _inflight:
            return
        if len(_pending) >= QUEUE_MAX:
            logger.debug("analysis: queue full, %s is left to the nightly window", key)
            return
        _inflight.add(key)
        _pending[key] = (track, provider)
        if _worker is not None:
            return
        worker = threading.Thread(target=_drain_queue, name="dz-analysis", daemon=True)
        try:
            worker.start()
        except RuntimeError:
            # "can't start new thread": the track must not stay "in flight"
            # for a job that does not exist.
            _inflight.discard(key)
            _pending.pop(key, None)
            logger.warning("analysis: could not start the worker for %s", key, exc_info=True)
            return
        _worker = worker


def _drain_queue():
    """The one background analysis thread: lives while there is work."""
    global _worker
    # Behind everything else, for the life of this thread — and so for the
    # ffmpeg it forks, which inherits the thread's niceness. A track is queued
    # at the end of a FIRST PLAY, which is exactly when the same box is
    # transcoding that play (and the next one's prefetch) for a listener.
    from .workload import renice

    renice(12)
    while True:
        with _inflight_lock:
            if not _pending:
                # Decided under the lock that queues: a track queued after
                # this starts a new worker, never waits on a dead one.
                _worker = None
                return
            key, (track, provider) = _pending.popitem(last=False)
        try:
            with _slot:
                analyze_track(track, provider)
        except Exception:
            logger.warning("analysis: background job failed for %s", key, exc_info=True)
        finally:
            with _inflight_lock:
                _inflight.discard(key)


# -- running something over the whole library --------------------------------
# Both backfills below walk every archived track. On a real library that is six
# figures of rows and hours of ffmpeg, which makes three things non-negotiable.
#
# NEVER MATERIALISE THE LIBRARY. `list(Track.select())` built every Track object
# in the database before the first measurement ran — gigabytes of Python for a
# job whose working set is one track. An `iterator()` fixes the memory and
# replaces it with a cursor that has to stay open for the whole run.
#
# SO: KEYSET PAGINATION. A short query per page, ordered by primary key, each
# page starting after the last id of the one before. The cursor is a plain
# value — which is the second reason for it.
#
# BECAUSE A LIBRARY JOB MUST SURVIVE THE PROCESS. It runs on a thread inside the
# web server; a container restart, a worker recycle or an OOM kills it mid-run,
# and re-reading a hundred thousand already-measured tracks to get back to where
# it was is not a resume, it is a punishment. The cursor is written to `Meta`
# after every page and cleared at the end, so the next start picks it up.
PAGE_SIZE = 200
#: How long a checkpoint is worth resuming from. Past this the library has
#: probably changed enough that starting over is the honest answer.
RESUME_MAX_AGE = 7 * 24 * 3600


def _checkpoint_read(key, force, interrupted=False):
    """The id to resume after, or None to start from the beginning.

    ``interrupted``: only when something CUT that run (a restart). One that was
    stopped, by its admin or by the end of its window, keeps its place for the
    next run somebody asks for, and is not started again by a boot."""
    from ..db import Meta

    row = Meta.get_or_none(Meta.key == key)
    if row is None:
        return None
    try:
        state = json.loads(row.value)
        if bool(state.get("force")) != bool(force):
            return None  # a different run: "re-measure everything" is not this one
        if interrupted and state.get("stopped"):
            return None
        if time.time() - float(state.get("at") or 0) > RESUME_MAX_AGE:
            return None
        return uuid.UUID(state["after"])
    except (ValueError, TypeError, KeyError, AttributeError):
        return None


def _checkpoint_write(key, after, force, stopped=False):
    from ..db import Meta

    state = {"after": str(after), "force": bool(force), "at": time.time()}
    if stopped:
        state["stopped"] = True
    payload = json.dumps(state)
    row = Meta.get_or_none(Meta.key == key)
    if row is None:
        Meta.create(key=key, value=payload)
    else:
        row.value = payload
        row.save()


def _checkpoint_clear(key):
    from ..db import Meta

    Meta.delete().where(Meta.key == key).execute()


def _archived_pages(after=None):
    """Archived tracks in primary-key order, one bounded page at a time."""
    while True:
        query = Track.select().where(Track.last_modification > 0)
        if after is not None:
            query = query.where(Track.id > after)
        rows = list(query.order_by(Track.id).limit(PAGE_SIZE))
        if not rows:
            return
        yield rows
        after = rows[-1].id


def auto_workers(requested=None) -> int:
    """How many tracks to measure at once.

    Asked of the machine, not of the operator: nobody knows how many cores a VM
    has better than the VM does, and a server that sat at one core while eight
    were idle was slow for no reason at all. Half of them, so the other half
    keeps streaming, transcoding and answering the database. An explicit number
    still wins — the studio offers one — but 0 or None means "work it out".
    """
    from .workload import cpu_workers

    try:
        n = int(requested or 0)
    except (TypeError, ValueError):
        n = 0
    return max(1, min(16, n)) if n > 0 else cpu_workers()


def _walk_library(work, workers, stats, report, key, force, limit=None):
    """Run `work(track)` over the whole archive, in parallel, resumably.

    `work` returns nothing and updates `stats` itself (it is the only thing that
    knows what "done" means for its job).
    """
    from ..db import close_connection, open_connection
    from .workload import renice

    workers = auto_workers(workers)
    after = _checkpoint_read(key, force)
    if after is not None:
        logger.info("%s: resuming after track %s", key, after)
        # Running again: from here a restart is an interruption, whatever the
        # last run ended on.
        _checkpoint_write(key, after, force)
    # Hours of ffmpeg and inference must never take a time slice from the thread
    # serving a stream. Called only from a job thread or the CLI, never from a
    # request thread — a renice is for the life of the thread.
    renice(12)

    def guarded(track):
        # Peewee connections are thread-local and the pool's threads are not the
        # caller's: each takes its own and gives it back, or the run leaks one
        # connection per worker.
        open_connection(reuse=True)
        try:
            work(track)
        finally:
            close_connection()

    pool = (
        ThreadPoolExecutor(
            max_workers=workers,
            thread_name_prefix="dz-batch",
            initializer=lambda: renice(12),
        )
        if workers > 1
        else None
    )
    try:
        for page in _archived_pages(after):
            if pool is None:
                for track in page:
                    work(track)
                    if stats.get("stopped"):
                        break
            else:
                list(pool.map(guarded, page))
            if stats.get("stopped"):
                # Cancelled, or the window closed, part-way through a page: the
                # cursor stays where the last COMPLETE page ended, so the next
                # run re-walks this page (cheap — the finished tracks are
                # current and skipped) instead of losing the rest of it.
                if after is not None:
                    _checkpoint_write(key, after, force, stopped=True)
                return
            after = page[-1].id
            # Partial by request: keep the cursor so the next run resumes.
            enough = limit is not None and stats["done"] >= limit
            _checkpoint_write(key, after, force, stopped=enough)
            if enough:
                return
        _checkpoint_clear(key)
    finally:
        if pool is not None:
            pool.shutdown(wait=True)


ANALYSIS_CURSOR_KEY = "analysis_cursor"
EMBED_CURSOR_KEY = "embed_cursor"

# How many individual failures a run remembers. A library-wide job can fail on
# thousands of tracks, and a list that long is neither shippable in a status
# poll nor readable — but ONE filename with no reason (which is what this used
# to report) is not a bug report either. Enough to see the pattern and name the
# files, bounded so the job never grows without limit.
FAILURE_SAMPLE_MAX = 40


def _record_failure(stats, track, reason):
    """Remember one failed track, with the reason, under the caller's lock.

    The counters say HOW MANY failed; this is what says which, and why. The
    reasons are tallied as they arrive so the one-line summary names the cause
    that actually dominates the run rather than whichever file happened to be
    first — a hundred tracks failing on a missing ffmpeg filter and one failing
    on a truncated file is one problem, not a hundred and one.
    """
    reason = str(reason or "analysis failed")
    name = os.path.basename(track.path) if track is not None and track.path else "?"
    tally = stats.setdefault("failure_reasons", {})
    tally[reason] = tally.get(reason, 0) + 1
    sample = stats.setdefault("failures", [])
    if len(sample) < FAILURE_SAMPLE_MAX:
        sample.append({
            "track": name,
            "path": (track.path if track is not None else None),
            "id": (str(track.id) if track is not None else None),
            "title": (track.title if track is not None else None),
            "reason": reason,
        })
    top, count = max(tally.items(), key=lambda kv: kv[1])
    n = stats.get("failed", 0)
    # One line, and it has to hold up alone: it is what a toast shows.
    stats["error"] = (
        f"{name}: {reason}" if n <= 1
        else f"{n} tracks failed, {count}x: {top}"
    )


def backfill(provider=None, force=False, limit=None, progress=None, on_stats=None,
             workers=None, throttle=None):
    """Measure every archived track that has no current verdict, and repair the
    loudness of the ones whose verdict is current but whose gain is still null.

    The safety net for what the archive event cannot see: tracks archived before
    this existed, and anything measured by an older version of the analysis. A
    current measure that lost its loudness (an ffmpeg abort dropped the ebur128
    meter, and the retry without it stored ``lufs: null``) is not skipped: its
    loudness is measured alone, one cheap decode, because nothing else would
    ever give that track a gain again.

    `workers` runs that many tracks at once; None sizes it from the machine.
    Each one is one to three ffmpeg passes plus (optionally) the extractor, so it
    is the box's CPU and disk that bound it, not Python. Above one the Deezer
    client is left out on purpose — its session is not meant to be hammered from
    several threads, and a locally measured tempo is a fine substitute.
    `on_stats` reports the running counters after every track.
    """
    say = progress or (lambda *_: None)
    report = on_stats or (lambda *_: None)
    if not ffmpeg_available():
        say("ffmpeg not found; nothing to do.")
        return {
            "scanned": 0, "done": 0, "skipped": 0, "failed": 0, "repaired": 0,
            "error": "ffmpeg is not installed (analysis decodes audio with it)",
            "failures": [], "failure_reasons": {},
        }
    workers = auto_workers(workers)
    if workers > 1:
        provider = None
    try:
        # Rows measured before the gain came from the measure: no ffmpeg needed.
        regain_from_analyses()
    except Exception:
        logger.warning("analysis: regain pass failed", exc_info=True)

    stats = {"scanned": 0, "done": 0, "skipped": 0, "failed": 0, "repaired": 0,
             "error": None, "workers": workers, "failures": [],
             "failure_reasons": {}}
    lock = threading.Lock()

    def work(track):
        with lock:
            if limit is not None and stats["done"] >= limit:
                return
            stats["scanned"] += 1
        if not track.path or not os.path.isfile(track.path):
            with lock:
                stats["skipped"] += 1
                report(stats)
            return
        existing = TrackAnalysis.get_or_none(TrackAnalysis.track == track)
        if existing and not force and existing.version >= ANALYSIS_VERSION:
            if not _lost_loudness(track, existing):
                with lock:
                    stats["skipped"] += 1
                    report(stats)
                return
            # A current measure that lost its loudness: repair the loudness
            # ALONE, one ebur128 decode, instead of re-analysing the track. This
            # is the only way such a row ever gets a gain — its version is
            # current, so nothing else looks at it again.
            if throttle is not None and not throttle.wait():
                with lock:
                    stats["stopped"] = True
                return
            t_unit = time.monotonic()
            try:
                reason = repair_loudness(track, existing)
            except Exception as exc:
                reason = str(exc) or type(exc).__name__
            with lock:
                if reason is None:
                    stats["done"] += 1
                    stats["repaired"] += 1
                    if stats["repaired"] % 25 == 0:
                        say(f"  {stats['repaired']} loudness repaired...")
                else:
                    stats["failed"] += 1
                    _record_failure(stats, track, reason)
                report(stats)
            if throttle is not None:
                throttle.spent(time.monotonic() - t_unit)
            return
        if throttle is not None and not throttle.wait():
            with lock:
                stats["stopped"] = True
            return
        t_unit = time.monotonic()
        try:
            row, reason = analyze_track_verbose(track, provider, force=force)
        except Exception as exc:
            # analyze_track_verbose is meant to convert everything into a
            # reason; anything that still escapes is a bug in it, and it still
            # must not reach the operator as a blank.
            logger.warning(
                "analysis: unhandled failure for %s: %s", track.path, exc, exc_info=True
            )
            row, reason = None, f"unhandled: {exc!r}"
        with lock:
            if row is None:
                stats["failed"] += 1
                _record_failure(stats, track, reason)
                say(f"  FAILED {os.path.basename(track.path)}: {reason}")
            else:
                stats["done"] += 1
                if stats["done"] % 25 == 0:
                    say(f"  {stats['done']} analysed...")
            report(stats)
        if throttle is not None:
            throttle.spent(time.monotonic() - t_unit)

    _walk_library(work, workers, stats, report, ANALYSIS_CURSOR_KEY, force, limit)
    return stats


def backfill_embeddings(force=False, limit=None, progress=None, on_stats=None,
                        workers=None, throttle=None):
    """Extract the frozen vector for every archived track that lacks one.

    Separate from `backfill` because it has a different cost profile and a
    different prerequisite: it needs onnxruntime and the model file, and it is
    the slow one. Running it is how a library becomes taggable.

    `on_stats` is called after every track with the running counters, so the web
    UI can show progress without this function knowing anything about it.
    """
    from . import embedding as emb

    say = progress or (lambda *_: None)
    report = on_stats or (lambda *_: None)
    why = emb.why_unavailable()
    if why:
        say(f"Extractor unavailable: {why}")
        return {"scanned": 0, "done": 0, "skipped": 0, "failed": 0, "error": why,
                "failures": [], "failure_reasons": {}}
    # One check up front. A model that cannot load would otherwise be reported as
    # thousands of per-track failures, which tells the operator nothing.
    load_err = emb.session_error()
    if load_err:
        say(f"Extractor unusable: {load_err}")
        return {"scanned": 0, "done": 0, "skipped": 0, "failed": 0,
                "error": load_err, "failures": [], "failure_reasons": {}}

    workers = auto_workers(workers)
    stats = {"scanned": 0, "done": 0, "skipped": 0, "failed": 0, "error": None,
             "workers": workers, "failures": [], "failure_reasons": {}}
    lock = threading.Lock()

    def work(track):
        with lock:
            if limit is not None and stats["done"] >= limit:
                return
            stats["scanned"] += 1
        if not track.path or not os.path.isfile(track.path):
            with lock:
                stats["skipped"] += 1
                report(stats)
            return
        if not force and emb.vector_is_current(emb.load_embedding(track)):
            # Already the current layout; make the row SAY so (rows written
            # before the stamp existed read 0 and would count as out of date).
            TrackAnalysis.update(embed_version=emb.EMBED_VERSION).where(
                (TrackAnalysis.track == track.id)
                & (TrackAnalysis.embed_version < emb.EMBED_VERSION)
            ).execute()
            with lock:
                stats["skipped"] += 1
                report(stats)
            return
        if throttle is not None and not throttle.wait():
            with lock:
                stats["stopped"] = True
            return
        t_unit = time.monotonic()
        vec, reason = emb.embed_file_verbose(track.path)
        ok = vec is not None and emb.save_embedding(track, vec)
        if throttle is not None:
            throttle.spent(time.monotonic() - t_unit)
        if ok:
            TrackAnalysis.update(embed_version=emb.EMBED_VERSION).where(
                TrackAnalysis.track == track.id
            ).execute()
        with lock:
            if not ok:
                stats["failed"] += 1
                # The ledger tallies reasons, so the summary names the cause
                # that dominates the run — which is what the old "keep the LAST
                # reason" rule was reaching for, without losing the others.
                _record_failure(
                    stats, track, reason or "the vector could not be stored"
                )
            else:
                stats["done"] += 1
                # The vector is new: its neighbours are computed behind
                # everything else, never in the way of the next extraction.
                from .. import similar

                similar.queue_track(track.id)
                if stats["done"] % 20 == 0:
                    say(f"  {stats['done']} embedded...")
            report(stats)

    _walk_library(work, workers, stats, report, EMBED_CURSOR_KEY, force, limit)
    return stats
