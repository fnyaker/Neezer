# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""One decode of a file for the three measures that read its samples.

The low band (the tempo's gate), the beat tracker and the embedding each ran
their own ffmpeg over the whole file, so a FLAC was decoded three times to be
resampled three ways. Here one ffmpeg writes the three signals, each output with
the options its own pass gives it, so the samples are the same bytes.

It only ever REPLACES those passes: whatever goes wrong here gives ``None``, and
each measure then decodes for itself, with its own way of failing.
"""

import logging
import os
import subprocess  # nosec B404 - ffmpeg, a fixed argv list, never a shell
import threading
from collections import deque
from itertools import chain
from types import SimpleNamespace

from . import analysis, beats, embedding

logger = logging.getLogger(__name__)

#: Beat samples held until the low band has said whether there is a beat to
#: look for: 6 minutes, 64 MB. A longer file is analysed as it is decoded.
HOLD = 64 * 1024 * 1024


def _drained(waiting):
    while waiting:
        yield waiting.popleft()


def measure(path, samples=True):
    """``low`` (the low band's bytes), ``detected()`` (the beat tracker's
    detection function, to be called once) and ``samples`` (what the embedding
    reads, None when not asked for) of ``path``, or None.

    The embedding's signal is held whole, as its own pass holds it; the beat
    one up to ``HOLD``.
    """
    # Passing the pipes on is POSIX only; without numpy there is no tracker.
    if os.name != "posix" or not beats.available():
        return None
    outputs = [analysis.LOW_BAND_OUTPUT, beats.output(beats.MAX_SECONDS)]
    if samples:
        outputs.append(embedding.OUTPUT)
    cmd = ["ffmpeg", "-v", "error", "-nostdin", "-i", path]
    pipes = []
    proc = None
    try:
        for args in outputs:
            pipes.append(os.pipe())
            cmd += [*args, f"pipe:{pipes[-1][1]}"]
        proc = subprocess.Popen(  # nosec B603 - fixed argv, the media path is one element, no shell
            cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, pass_fds=[w for _r, w in pipes],
        )
    except OSError as exc:
        logger.debug("onedecode: ffmpeg did not start: %s", exc)
    finally:
        for _r, w in pipes:
            os.close(w)
    readers = [os.fdopen(r, "rb") for r, _w in pipes]
    if proc is None:
        for reader in readers:
            reader.close()
        return None

    # The other outputs are drained aside: ffmpeg writes them in step, and one
    # full pipe would stop the three.
    held = {}
    threads = [
        threading.Thread(
            target=lambda n=n: held.__setitem__(n, readers[n].read()), daemon=True
        )
        for n in range(len(readers))
        if n != 1
    ]
    timer = threading.Timer(analysis.FFMPEG_TIMEOUT, proc.kill)
    timer.daemon = True
    timer.start()
    detected = None
    try:
        for thread in threads:
            thread.start()
        chunks = beats.chunks_of(readers[1])
        waiting = deque()
        size = 0
        for chunk in chunks:
            waiting.append(chunk)
            size += chunk.nbytes
            if size >= HOLD:
                found = beats.detection_function(chain(_drained(waiting), chunks))
                detected = lambda: found
                break
        else:
            detected = lambda: beats.detection_function(_drained(waiting))
    except Exception:
        logger.debug("onedecode: %s", path, exc_info=True)
        proc.kill()
    finally:
        if detected is None:
            proc.kill()
        for thread in threads:
            thread.join()
        code = proc.wait()
        timer.cancel()
        for reader in readers:
            reader.close()
    if code != 0 or detected is None or not held.get(0) or (samples and not held.get(2)):
        return None
    return SimpleNamespace(
        low=held[0],
        detected=detected,
        samples=embedding.as_samples(held[2]) if samples else None,
    )
