# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Tagging of archived Deezer files (FLAC / MP3) with mutagen.

Adapted from the DeeSync ``deezer_gateway`` helper: builds a tag dict from a
raw ``song.getData`` gateway response and writes it (plus embedded cover) into
the downloaded file.
"""

from __future__ import annotations

from pathlib import Path

from mutagen.flac import FLAC, Picture
from mutagen.id3 import (
    APIC,
    ID3,
    TALB,
    TDRC,
    TIT2,
    TPE1,
    TPE2,
    TPOS,
    TRCK,
    TSRC,
    USLT,
)
from mutagen.id3 import error as ID3Error

from .library import release_date_of


def meta_from_gw(info: dict) -> dict:
    """Build a tagging dict from a ``song.getData`` gateway response."""
    artists = [a["ART_NAME"] for a in (info.get("ARTISTS") or []) if a.get("ART_NAME")]
    if not artists:
        artists = [info.get("ART_NAME", "")]
    title = info.get("SNG_TITLE", "")
    version = info.get("VERSION") or ""
    if version and version not in title:
        title = f"{title} {version}".strip()
    # The oldest real date: a digital reissue must not date the record.
    date = release_date_of(info)
    return {
        "title": title,
        "artists": artists,
        "album": info.get("ALB_TITLE", ""),
        "albumartist": info.get("ART_NAME", ""),
        "tracknumber": info.get("TRACK_NUMBER"),
        "discnumber": info.get("DISK_NUMBER"),
        "date": date,
        "isrc": info.get("ISRC"),
        "md5_image": info.get("ALB_PICTURE", ""),
    }


def tag_file(path: Path, meta: dict, cover: bytes | None, suffix: str | None = None) -> None:
    """Write tags + embedded cover into a FLAC or MP3 file.

    The format is read from the name, or from `suffix` for a file still under a
    temporary one (archive._tag_archive)."""
    path = Path(path)
    if (suffix or path.suffix).lower() == ".flac":
        audio = FLAC(path)
        audio.delete()
        audio["title"] = meta["title"]
        audio["artist"] = meta["artists"]
        audio["album"] = meta["album"]
        audio["albumartist"] = meta["albumartist"]
        if meta.get("tracknumber"):
            audio["tracknumber"] = str(meta["tracknumber"])
        if meta.get("discnumber"):
            audio["discnumber"] = str(meta["discnumber"])
        if meta.get("date"):
            audio["date"] = meta["date"]
        if meta.get("isrc"):
            audio["isrc"] = meta["isrc"]
        if cover:
            pic = Picture()
            pic.type = 3  # front cover
            pic.mime = "image/jpeg"
            pic.data = cover
            audio.clear_pictures()
            audio.add_picture(pic)
        audio.save()
        return

    # MP3 / ID3
    try:
        audio = ID3(path)
        audio.delete()
    except ID3Error:
        # No ID3 header at all (Deezer's raw MP3 stream starts with a frame
        # sync): there is no tag to delete, and ``delete()`` on a tag that was
        # never loaded has no file to work on — it raised, and the archive was
        # published untagged.
        audio = ID3()
    audio.add(TIT2(encoding=3, text=meta["title"]))
    audio.add(TPE1(encoding=3, text=meta["artists"]))
    audio.add(TALB(encoding=3, text=meta["album"]))
    audio.add(TPE2(encoding=3, text=meta["albumartist"]))
    if meta.get("tracknumber"):
        audio.add(TRCK(encoding=3, text=str(meta["tracknumber"])))
    if meta.get("discnumber"):
        audio.add(TPOS(encoding=3, text=str(meta["discnumber"])))
    if meta.get("date"):
        audio.add(TDRC(encoding=3, text=str(meta["date"])))
    if meta.get("isrc"):
        audio.add(TSRC(encoding=3, text=meta["isrc"]))
    if cover:
        audio.add(APIC(encoding=3, mime="image/jpeg", type=3, desc="Cover", data=cover))
    audio.save(path)


def embed_lyrics(path: Path, text: str) -> None:
    """Embed plain (unsynced) lyrics into a FLAC/MP3 file's tags in place.

    This is the portable half of lyrics archiving: the ``.lrc`` sidecar carries
    the synced timing for our own player, while the embedded text lets ordinary
    Subsonic clients (and any tag-reading player) surface the words straight
    from the file, offline. Only the lyrics field is touched — every other tag
    is preserved.
    """
    path = Path(path)
    if not text or not path.is_file():
        return
    suffix = path.suffix.lower()
    if suffix == ".flac":
        audio = FLAC(path)
        audio["lyrics"] = text
        audio["unsyncedlyrics"] = text
        audio.save()
    elif suffix == ".mp3":
        try:
            audio = ID3(path)
        except ID3Error:
            audio = ID3()
        audio.delall("USLT")
        audio.add(USLT(encoding=3, lang="eng", desc="", text=text))
        audio.save(path)
