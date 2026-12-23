# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""ffmpeg's spectral pass against our own code, judged by the VERDICT each leads to.

Before ``analysis._spectral`` stops asking ffmpeg for the descriptors and the loudness
of a lossless file, the owner runs this on the real library (``neezer-cli deezer
measure-verdicts``). It stores nothing (the connection refuses writes), works
on one title at a time behind everything else, waits while somebody listens, and stops
at its deadline. Lossy files are a control: ``measure``'s flatness is known to read lower.
"""

from __future__ import annotations

import datetime
import json
import os
import subprocess  # nosec B404 - ffmpeg on a fixed argument list, no shell
import threading
import time

import numpy as np

from ..db import Track, TrackAnalysis, User, now
from . import analysis, embedding, measure, workload

LOSSLESS = (".flac", ".wav", ".aif", ".aiff")
#: A play that began this recently may still be fetched or transcoded.
LISTENING = 60


class _Quiet(workload.Throttle):
    """``Throttle`` reads the plays of its own process; the server's are in the database."""

    def _blocked(self):
        since = now() - datetime.timedelta(seconds=LISTENING)
        if User.select().where(User.last_play_date > since).exists():
            return "listening"
        return super()._blocked()


def pick(lossless, lossy):
    """That many measured titles of each kind, spread evenly over the library."""
    kinds = {True: [], False: []}
    query = Track.select(Track.id, Track.path).join(TrackAnalysis).order_by(Track.id)
    for ident, path in query.tuples().iterator():
        kinds[path.lower().endswith(LOSSLESS)].append((ident, path))
    out = []
    for kind, wanted in ((True, lossless), (False, lossy)):
        left = kinds[kind]
        left = left[:: max(1, len(left) // wanted)][:wanted] if wanted else []
        out += [(kind, ident) for ident, path in left if os.path.isfile(path)]
    return out


def own(path):
    """``analysis._spectral``'s dict from our own code, over the same seconds."""
    rate, channels = analysis.probe_audio(path)
    meter = measure.Meter(rate, channels)
    proc = subprocess.Popen(  # nosec B603 B607 - fixed argv, ffmpeg from PATH, no shell
        ["ffmpeg", "-v", "error", "-nostdin", "-t", str(analysis.MAX_SECONDS), "-i", path,
         "-map", "0:a:0", "-f", "f32le", "-"],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    timer = threading.Timer(analysis.FFMPEG_TIMEOUT, proc.kill)
    timer.daemon = True
    timer.start()
    try:
        while raw := proc.stdout.read(meter.block * channels * 4):
            whole = len(raw) // (4 * channels) * 4 * channels
            meter.feed(np.frombuffer(raw[:whole], "<f4").reshape(-1, channels))
    except BaseException:
        proc.kill()
        raise
    finally:
        timer.cancel()
        proc.stdout.close()
        code = proc.wait()
    if code:
        raise RuntimeError(f"ffmpeg exited {code}")
    return meter.result()


def both(ident):
    """One title: ``{"title", "ffmpeg", "own"}``, each ``{"feats", "final", "rules", "gain"}``."""
    row = TrackAnalysis.select(TrackAnalysis, Track).join(Track).where(TrackAnalysis.track == ident).get()
    track = row.track
    data = json.loads(row.data or "{}")
    vec = embedding.load_embedding(track)
    out = {"title": track.title}
    for name, take in (("ffmpeg", analysis._spectral), ("own", own)):
        feats = take(track.path)
        if feats is None:
            raise ValueError("no spectral frame")
        gain = analysis.gain_from_lufs(feats["lufs"])
        feats.update(
            bpm=row.bpm or 0.0, bpm_confidence=row.bpm_confidence or 0.0,
            pulse=float(data.get("pulse") or 0.0),
            lra=7.0 if feats["lra"] is None else feats["lra"],
        )
        out[name] = {
            "feats": feats, "gain": gain,
            "final": analysis._decide_style(track, feats, vec), "rules": analysis.classify(feats),
        }
    return out


def _gap(a, b):
    if a is None or b is None:
        return 0.0 if a is b else float("inf")
    return abs(a - b)


def compare(lossless=40, lossy=10, minutes=15.0, say=print, throttle=None):
    """Measure, say every title whose verdict differs and a summary per kind; returns
    ``{True (lossless) / False: counts}``."""
    workload.renice(19)
    deadline = time.monotonic() + minutes * 60
    throttle = throttle or _Quiet(stop=lambda: time.monotonic() > deadline)
    found = {k: {"titles": 0, "failed": 0, "by_measures": 0, "final": 0, "rules": 0,
                 "confidence": 0.0, "gain": 0.0} for k in (True, False)}
    picked = pick(lossless, lossy)
    say(f"{len(picked)} titles, {minutes:g} minutes at most. Nothing is stored.")
    for done, (kind, ident) in enumerate(picked):
        if not throttle.wait():
            say(f"Out of time after {done} titles ({throttle.waited:.0f} s of it spent giving way).")
            break
        began = time.monotonic()
        counts = found[kind]
        try:
            r = both(ident)
        except Exception as exc:
            counts["failed"] += 1
            say(f"  not measured: {ident}: {exc}")
            continue
        finally:
            throttle.spent(time.monotonic() - began)
        a, b = r["ffmpeg"], r["own"]
        counts["titles"] += 1
        counts["by_measures"] += a["final"]["source"] == "heuristic"
        counts["confidence"] = max(counts["confidence"], _gap(a["rules"][1], b["rules"][1]))
        counts["gain"] = max(counts["gain"], _gap(a["gain"], b["gain"]))
        final = a["final"]["style"] != b["final"]["style"]
        rules = a["rules"][0] != b["rules"][0]
        counts["final"] += final
        counts["rules"] += rules
        if final or rules:
            what = "VERDICT" if final else "rules only"
            say(f"  {what}: {r['title']} ({'lossless' if kind else 'lossy'}): "
                f"ffmpeg {a['rules'][0]} {a['rules'][1]:.2f}, own {b['rules'][0]} {b['rules'][1]:.2f}")
            say("    " + ", ".join(
                f"{k} {a['feats'][k]:.4g}/{b['feats'][k]:.4g}"
                for k in ("centroid", "rolloff", "flatness", "entropy", "flux_peak", "lufs", "lra")
                if a["feats"][k] is not None and b["feats"][k] is not None))
    for kind, c in found.items():
        say(f"{'Lossless' if kind else 'Lossy (control)'}: {c['titles']} compared, {c['failed']} failed; "
            f"final verdict differs on {c['final']}, the rules' own on {c['rules']} "
            f"({c['by_measures']} titles are decided by the rules); widest gap: "
            f"confidence {c['confidence']:.3f}, gain {c['gain']:.2f} dB.")
    return found
