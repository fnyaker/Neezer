# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The spectral measures, written out (numpy), as the twin of ``webapp/measure`` (Rust).

``analysis._spectral`` asks ffmpeg's ``aspectralstats`` for these numbers. A
browser cannot run that filter, so the client needs the same numbers computed by
code we own, and "the same" has to be demonstrated rather than hoped for. This
module is the reference for that code: the definitions below were recovered from
ffmpeg's output frame by frame (see docs/agents/analysis-genre.md (Analysis on the client PC)) and agree with
it to rounding (entropy was recovered from 99 real tracks: see below).

Definitions (a frame is 2048 samples of ONE channel, Hann window, hop 1024, at the
source's own rate; the magnitude spectrum is |rfft|/2048 over the first 1024 bins,
Nyquist excluded; f[k] = k·rate/2048):

- centroid  Σ f·m / Σ m                      spread  sqrt(Σ (f-centroid)²·m / Σ m)
- flatness  exp(mean ln m) / mean m          rolloff f[first k with cumsum(m) ≥ 0.85·Σ m]
- flux      ‖m − m_previous_frame‖₂ (the first frame against zeros)
- entropy   −Σ m·log2(m) / log2(1024) over the RAW magnitudes (not normalised to a
            probability: it exceeds 1 on loud broadband frames)

Known difference: on band-limited LOSSY material (mp3/ogg cut at 16 kHz) the quietest
bins are float32 rounding noise inside ffmpeg, so its flatness reads higher than any
other FFT's (3-6x on such files); on the lossless library it was measured at a median
ratio of 0.99, worst 0.80, over 99 real tracks (none of this moves a verdict: the rules'
fuzzy bands are wider).

Frames of all channels are pooled, then medians / the 90th percentile are taken,
exactly as ``analysis._parse_spectral`` does.
"""

from __future__ import annotations

import math

import numpy as np

WIN = 2048
HOP = 1024
ROLLOFF = 0.85
SERIES = ("centroid", "spread", "flatness", "rolloff", "flux", "entropy")


def _hann():
    return np.hanning(WIN)


def frame_stats(x, rate):
    """Per-frame descriptors of one channel: dict of arrays, ffmpeg's framing
    (the first frame is half silence, as ffmpeg's is). The transform runs in
    FLOAT32 like ffmpeg's: its rounding noise is what the geometric mean of the
    quietest bins (flatness) is made of on band-limited material, so a double
    precision transform reads systematically flatter-looking-less than ffmpeg."""
    x = np.asarray(x, dtype=np.float32)
    if len(x) < WIN // 2:
        return None
    st, _last = _frames(np.concatenate([np.zeros(HOP, np.float32), x]), rate, None)
    return st


def _frames(padded, rate, last):
    """``(descriptors or None, last magnitudes)`` of every whole frame of ``padded``;
    ``last`` is the magnitudes of the frame before it (None: silence)."""
    frames = np.lib.stride_tricks.sliding_window_view(padded, WIN)[::HOP]
    frames = frames * _hann().astype(np.float32)
    mag32 = np.abs(np.fft.rfft(frames, axis=1))[:, : WIN // 2] / np.float32(WIN)
    mag = mag32.astype(np.float64)
    f = np.arange(WIN // 2) * (rate / WIN)
    s = mag.sum(axis=1)
    ok = s > 0
    mag, s = mag[ok], s[ok]
    if len(mag) == 0:
        return None, last
    centroid = (mag * f).sum(axis=1) / s
    spread = np.sqrt((mag * (f[None, :] - centroid[:, None]) ** 2).sum(axis=1) / s)
    flat = np.exp(np.mean(np.log(mag + 1e-30), axis=1)) / mag.mean(axis=1)
    cum = np.cumsum(mag, axis=1)
    k = (cum < ROLLOFF * s[:, None]).sum(axis=1)
    rolloff = f[np.minimum(k, len(f) - 1)]
    prev = np.vstack([np.zeros(mag.shape[1]) if last is None else last, mag[:-1]])
    flux = np.sqrt(((mag - prev) ** 2).sum(axis=1))
    # ffmpeg's "entropy" is NOT a probability entropy: it is -sum(m*log2(m)) over the
    # RAW magnitudes (m = |X|/2048, not divided by their sum), over log2(1024). It
    # exceeds 1 on loud broadband frames. Matches to 2e-5 frame by frame.
    ent = -(mag * np.log2(np.where(mag > 0, mag, 1.0))).sum(axis=1) / np.log2(mag.shape[1])
    return {"centroid": centroid, "spread": spread, "flatness": flat, "rolloff": rolloff,
            "flux": flux, "entropy": ent}, mag[-1]


def _pct(xs, q):
    """``analysis._pct``: the nearest-rank value, not an interpolation."""
    if len(xs) == 0:
        return 0.0
    s = np.sort(np.asarray(xs))
    return float(s[max(0, min(len(s) - 1, int(round(q * (len(s) - 1)))))])


def summarize(series):
    """The pooled series (name -> list of per-frame values) as ``_parse_spectral``'s dict."""
    def med(v):
        return float(np.median(v)) if len(v) else 0.0

    flux = np.asarray(series["flux"])
    mflux = med(flux)
    return {
        "centroid": med(series["centroid"]),
        "spread": med(series["spread"]),
        "flatness": med(series["flatness"]),
        "flatness_hi": _pct(series["flatness"], 0.9),
        "entropy": med(series["entropy"]),
        "rolloff": med(series["rolloff"]),
        "flux_peak": (_pct(flux, 0.9) / mflux) if mflux > 1e-9 else 1.0,
        "frames": int(len(series["centroid"])),
    }


def measure(channels, rate):
    """``channels``: a list of 1-D float arrays at ``rate``. Returns the summary."""
    pooled = {k: [] for k in SERIES}
    for ch in channels:
        st = frame_stats(ch, rate)
        if st is None:
            continue
        for k in pooled:
            pooled[k].extend(st[k].tolist())
    if not pooled["centroid"]:
        return None
    return summarize(pooled)


# --- the loudness, twin of webapp/measure/src/loudness.rs --------------------------

#: Past this many seconds the K-weighting has forgotten a sample (its slowest pole,
#: the 38 Hz high-pass, is down to 1e-25).
_MEMORY = 0.25


def _k_response(rate, size):
    """BS.1770's two biquads at ``rate``, as the ``size``-point spectrum to multiply by."""
    z = np.exp(-2j * np.pi * np.arange(size // 2 + 1) / size)
    k, q = math.tan(math.pi * 1681.974450955533 / rate), 0.7071752369554196
    vh = 10 ** (3.999843853973347 / 20)
    vb = vh ** 0.4996667741545416
    shelf = ((vh + vb * k / q + k * k) + 2 * (k * k - vh) * z + (vh - vb * k / q + k * k) * z * z) / (
        (1 + k / q + k * k) + 2 * (k * k - 1) * z + (1 - k / q + k * k) * z * z)
    k, q = math.tan(math.pi * 38.13547087602444 / rate), 0.5003270373238773
    a0 = 1 + k / q + k * k
    return shelf * (1 - 2 * z + z * z) / (1 + 2 * (k * k - 1) / a0 * z + (1 - k / q + k * k) / a0 * z * z)


def channel_weight(i, count):
    """``ebur128``'s: 0 for the LFE, 1.41 for a surround, in FLAC's channel orders."""
    if 6 <= count <= 8 and i == 3:
        return 0.0
    first = {4: 2, 5: 3, 6: 4, 7: 4, 8: 4}.get(count)
    return 1.41 if first is not None and i >= first else 1.0


def _lufs(power):
    return -0.691 + 10 * np.log10(power)


def _gated(energy, blocks):
    """The powers of the windows of ``blocks`` tenths of a second above -70 LUFS."""
    if len(energy) < blocks:
        return np.zeros(0)
    power = np.lib.stride_tricks.sliding_window_view(energy, blocks).mean(axis=1)
    return power[power > 10 ** ((-70 + 0.691) / 10)]


def loudness(energy):
    """``(LUFS, LRA)`` from the weighted power of every 100 ms, or ``(None, None)``."""
    energy = np.asarray(energy)
    power = _gated(energy, 4)
    if not len(power):
        return None, None
    kept = power[_lufs(power) > _lufs(power.mean()) - 10]
    integrated = float(_lufs((kept if len(kept) else power).mean()))
    power = _gated(energy, 30)
    if not len(power):
        return integrated, 0.0
    levels = np.sort(_lufs(power))
    levels = levels[levels > _lufs(power.mean()) - 20]
    if len(levels) < 2:
        return integrated, 0.0
    at = [int(math.floor(q * (len(levels) - 1) + 0.5)) for q in (0.10, 0.95)]
    return integrated, float(levels[at[1]] - levels[at[0]])


class Meter:
    """The descriptors AND the loudness of a file fed piece by piece, two seconds of
    working arrays at a time whatever its length: ``measure``'s numbers to the bit."""

    def __init__(self, rate, channels):
        self.rate, self.channels = rate, channels
        self.step = round(rate * 0.1)
        self.block = self.step * 20
        self.memory = int(rate * _MEMORY)
        self.size = 2 ** math.ceil(math.log2(self.memory + self.block))
        self.response = _k_response(rate, self.size)
        self.weights = [channel_weight(c, channels) for c in range(channels)]
        self.waiting = np.zeros((0, channels), np.float32)
        self.before = np.zeros((self.memory, channels), np.float32)
        self.energy = []
        self.tails = [np.zeros(HOP, np.float32)] * channels
        self.last = [None] * channels
        self.series = [{k: [] for k in SERIES} for _ in range(channels)]

    def feed(self, samples):
        """``samples``: float32, one row per instant, one column per channel."""
        self.waiting = np.concatenate([self.waiting, samples])
        while len(self.waiting) >= self.block:
            self._take(self.waiting[: self.block])
            self.waiting = self.waiting[self.block :]

    def _take(self, x):
        for c in range(self.channels):
            buf = np.concatenate([self.tails[c], x[:, c]])
            if len(buf) >= WIN:
                st, self.last[c] = _frames(buf, self.rate, self.last[c])
                for k in SERIES if st else ():
                    self.series[c][k].extend(st[k].tolist())
                buf = buf[((len(buf) - WIN) // HOP + 1) * HOP :]
            self.tails[c] = buf
        whole = len(x) // self.step * self.step
        heard = np.concatenate([self.before, x[:whole]])
        if whole:
            y = np.fft.irfft(np.fft.rfft(heard, self.size, axis=0) * self.response[:, None],
                             self.size, axis=0)[self.memory : len(heard)]
            self.energy.extend(((y * y).reshape(-1, self.step, self.channels).mean(axis=1)
                                @ self.weights).tolist())
        self.before = heard[-self.memory :]

    def result(self):
        """``analysis._spectral``'s dict, or None without a single frame. Ends the meter."""
        self._take(self.waiting)
        pooled = {k: [v for one in self.series for v in one[k]] for k in SERIES}
        if not pooled["centroid"]:
            return None
        lufs, lra = loudness(self.energy)
        return {**summarize(pooled), "lufs": lufs, "lra": lra}
