# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a client can play as it is, so that every upload is heard.

A person uploads any format (``local.AUDIO_EXTS``); a browser reads some and the
native engine reads some more. ``/stream`` sends the file itself only when the
client asking reads it, and Opus 320 otherwise, asked for the original or not.
The native apps say what they read beyond the common set in ``X-NS-Reads``
(``nz_api::READS``); an older app or a browser says nothing and is not sent it.
"""

import os

from flask import request

from ..db import Track

#: Read by every browser and by the native engine.
COMMON = frozenset({"flac", "mp3", "ogg", "oga", "opus", "webm", "m4a", "mp4", "aac", "wav"})
_SAME = {"aif": "aiff", "aifc": "aiff"}
HEADER = "X-NS-Reads"
FALLBACK = 320


def kind(track) -> str:
    """The file's format: its suffix, or the codec where one container has two."""
    path = str(getattr(track, "path", "") or "")
    suffix = os.path.splitext(path)[1][1:].lower()
    if suffix in ("m4a", "mp4") and not track.deezer_id:
        import mutagen
        from mutagen.mp4 import MP4

        try:
            if MP4(path).info.codec.startswith("alac"):
                return "alac"
        except (mutagen.MutagenError, OSError):
            pass
    return _SAME.get(suffix, suffix)


def as_it_is(track) -> bool:
    found = kind(track)
    if found in COMMON:
        return True
    return found in {x.strip().lower() for x in request.headers.get(HEADER, "").split(",")}


def rung(track, bitrate):
    """The Opus rate to answer with; None: the file."""
    if bitrate or not isinstance(track, Track) or not os.path.isfile(track.path) or as_it_is(track):
        return bitrate
    return FALLBACK
