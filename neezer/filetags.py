# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Facts a file carries in its own tags, read with mutagen.

Every key is optional and the function never raises: a missing, unreadable or
oddly tagged file just yields fewer facts.
"""

import logging
import re
from types import SimpleNamespace

logger = logging.getLogger(__name__)

KEYS = ("isrc", "date", "composer", "lyricist", "producer", "label", "bpm", "genre")

# Easy-style keys (FLAC / Ogg Vorbis comments, Opus) and their facts.
_VORBIS = {
    "isrc": ("isrc",),
    "date": ("date", "originaldate", "year"),
    "composer": ("composer",),
    "lyricist": ("lyricist", "author"),
    "producer": ("producer",),
    "label": ("label", "organization", "publisher"),
    "bpm": ("bpm", "tempo"),
    "genre": ("genre",),
}
_ID3 = {
    "isrc": ("TSRC",),
    "date": ("TDRC", "TDOR", "TYER"),
    "composer": ("TCOM",),
    "lyricist": ("TEXT",),
    "label": ("TPUB",),
    "bpm": ("TBPM",),
    "genre": ("TCON",),
}
_MP4 = {
    "date": ("\xa9day",),
    "composer": ("\xa9wrt",),
    "bpm": ("tmpo",),
    "genre": ("\xa9gen",),
    "label": ("----:com.apple.iTunes:LABEL",),
    "isrc": ("----:com.apple.iTunes:ISRC",),
    "producer": ("----:com.apple.iTunes:PRODUCER",),
}

_DATE = re.compile(r"^(\d{4})(?:-(\d{2})(?:-(\d{2}))?)?")


def _text(value):
    if isinstance(value, (list, tuple)):
        value = value[0] if value else None
    if value is None:
        return None
    if isinstance(value, bytes):
        value = value.decode("utf-8", "replace")
    if hasattr(value, "FrameID"):  # an ID3 frame
        return _text(list(value.text))
    text = str(value).replace("\x00", "").strip()
    return text or None


def _clean_date(raw):
    m = _DATE.match(raw or "")
    if not m:
        return None
    y, mo, d = m.groups()
    if mo and not 1 <= int(mo) <= 12:
        return y
    if d and not 1 <= int(d) <= 31:
        return f"{y}-{mo}"
    return "-".join(p for p in (y, mo, d) if p)


def _clean_bpm(raw):
    try:
        v = float(str(raw).replace(",", "."))
    except (TypeError, ValueError):
        return None
    return round(v, 2) if 20 <= v <= 400 else None


def _clean_isrc(raw):
    s = re.sub(r"[\s-]", "", raw or "").upper()
    return s if re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}\d{7}", s) else None


def read_file_facts(path):
    """``{isrc, date, composer, lyricist, producer, label, bpm, genre}`` — only
    the keys the file actually carries."""
    try:
        import mutagen

        f = mutagen.File(path)
    except Exception:
        logger.debug("filetags: cannot read %s", path, exc_info=True)
        return {}
    if f is None or f.tags is None:
        return {}
    tags = f.tags
    if hasattr(tags, "getall"):
        table, get = _ID3, lambda k: tags.get(k)
    elif type(tags).__name__ == "MP4Tags":
        table, get = _MP4, lambda k: tags.get(k)
    else:  # Vorbis comments: case-insensitive keys
        table, get = _VORBIS, lambda k: tags.get(k)
    out = {}
    for fact, keys in table.items():
        for key in keys:
            try:
                raw = _text(get(key))
            except Exception:
                raw = None
            if not raw:
                continue
            if fact == "date":
                raw = _clean_date(raw)
            elif fact == "bpm":
                raw = _clean_bpm(raw)
            elif fact == "isrc":
                raw = _clean_isrc(raw)
            if raw:
                out[fact] = raw
                break
    return out


_ADTS_RATES = (96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)


def _adts_audio(path):
    """``(seconds, bits per second)`` of a bare AAC stream, or None. Its frames are
    counted: nothing in the file says how long it is, and mutagen's guess from the
    first ones is 33.1 s for 30.0 s at a variable rate."""
    with open(path, "rb") as fh:
        head = fh.read(10)
        at = 0
        if head[:3] == b"ID3" and len(head) == 10:
            at = 10 + sum((b & 0x7F) << shift for b, shift in zip(head[6:], (21, 14, 7, 0), strict=True))
        fh.seek(at)
        seconds, size, frames, rest = 0.0, 0, 0, b""
        while True:
            read = fh.read(1 << 20)
            block = rest + read
            pos = 0
            while pos + 7 <= len(block):
                if block[pos] != 0xFF or block[pos + 1] & 0xF6 != 0xF0:
                    pos = -1
                    break
                rate = (block[pos + 2] >> 2) & 15
                length = (block[pos + 3] & 3) << 11 | block[pos + 4] << 3 | block[pos + 5] >> 5
                if length < 7 or rate >= len(_ADTS_RATES):
                    pos = -1
                    break
                if pos + length > len(block):
                    break
                seconds += 1024 * ((block[pos + 6] & 3) + 1) / _ADTS_RATES[rate]
                size, frames, pos = size + length, frames + 1, pos + length
            # What follows the last frame is an old tag, or the cut end of the file.
            if pos < 0 or not read:
                break
            rest = block[pos:]
    return (seconds, int(size * 8 / seconds)) if frames >= 2 else None


def load_tags(path):
    """The file's tags and length: ``mediafile``'s, which refuses a bare AAC stream;
    that one's are its ID3 tag's, when it has one. None when it is no audio."""
    import mediafile

    try:
        return mediafile.MediaFile(path)
    except mediafile.UnreadableFileError:
        if not str(path).lower().endswith(".aac"):
            return None
    found = _adts_audio(path)
    if found is None:
        return None
    said = {}
    try:
        from mutagen.easyid3 import EasyID3

        said = EasyID3(path)
    except Exception:
        logger.debug("filetags: no ID3 tag in %s", path)
    first = {k: (said.get(k) or [None])[0] for k in ("artist", "albumartist", "album", "title", "genre")}
    number = {k: int(m.group()) if (m := re.match(r"\d+", (said.get(k) or [""])[0])) else None
              for k in ("discnumber", "tracknumber", "date")}
    return SimpleNamespace(
        **first, disc=number["discnumber"], track=number["tracknumber"], year=number["date"],
        length=found[0], bitrate=found[1], images=[],
    )
