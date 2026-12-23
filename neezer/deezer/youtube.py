# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""YouTube as a FALLBACK source: for a track Deezer does not have.

Never a second catalogue. It is reached only by a person asking for it: the
search screen's YouTube results, its « Chercher plus largement sur YouTube »
button (``search(wide=True)``: videos, not only songs), the "search YouTube
too" button of a dead track's replacement sheet, and a YouTube link pasted
into the search or shared to the app (``video_hit``). Every design choice
below is about calling YouTube as little as possible:

- **Searching is ONE request** to YouTube Music's own API (``ytmusicapi``,
  ``filter="songs"``: title, artists, album, duration and square art in one
  answer, ~0.9 s), kept a day per query — empty answers too. yt-dlp is never
  used to search.
- **A hit costs nothing until it is played.** Its metadata is remembered on the
  server (``remember`` / ``recall``) under the UUID the row WILL have
  (``ids.youtube_track_uuid``), so playing, starring or adding it to a playlist
  creates the row from what the search already said — no second request.
- **The audio is fetched once, on the first play, and archived for good**
  (``ensure_archived``: one yt-dlp extraction + one download, ~2 s for a
  five-minute track). While it is a fallback nothing prefetches it and nothing
  archives it on its own (``archiver.automatic``); the cleanup never deletes it (it only ever considers rows with a ``deezer_id``),
  so YouTube is never asked about the same track twice.
- **The original stream is KEPT, not converted.** YouTube has no lossless
  audio: its best is Opus at ~130-160 kbit/s (format 251). It is remuxed into an
  Ogg ``.opus`` file with ``-c copy`` — not one sample re-encoded — and served
  as is; only a client asking for LESS than that gets a transcode. Turning it
  into FLAC would store five times the bytes of exactly the same sound.

A failure to reach YouTube is never a verdict about the video (the same rule as
Deezer's): only YouTube ANSWERING that a video is gone raises
``YoutubeUnavailable``. And a YouTube that refuses us (rate limit, bot check)
is left alone for a while (``_hold``), instead of being asked again by every
play.
"""

from __future__ import annotations

import contextlib
import itertools
import json
import logging
import os
import os.path
import queue
import re
import shutil
import tempfile
import threading
import time
import weakref
from collections import OrderedDict

from peewee import IntegrityError

from .. import sources
from ..db import Album, Artist, EntityRef, Folder, Track, db
from . import ids, library

logger = logging.getLogger(__name__)

# Where YouTube archives live, under the archive directory: kept apart from the
# Deezer tree so a person browsing the folders sees where a file came from.
DIR_NAME = "YouTube"
# Downloads are staged in a dot-directory: the local scanner skips those, so a
# half-written file is never imported as somebody's upload.
STAGING_DIR = ".youtube-staging"

# A video id is eleven characters of base64url. Anything else never reaches a
# URL we build.
_VIDEO_ID_RE = re.compile(r"\A[A-Za-z0-9_-]{11}\Z")

SEARCH_TTL = 24 * 3600          # a query's answer, positive or empty
SEARCH_CACHE_MAX = 256          # queries kept in memory
HIT_CACHE_MAX = 4096            # hits remembered in memory (the disk keeps more)
SEARCH_LIMIT = 20

# How long YouTube is left alone after it refused or could not be reached.
# Refusals (HTTP 429, "confirm you're not a bot") are a statement about US, and
# asking again at once is how a short block becomes a long one.
HOLD_TRANSPORT = 60
HOLD_REFUSED = 15 * 60
# How long ONE video's failed fetch is answered from memory. The players reload
# a broken stream (the web player four times, a native one three): each reload
# was a whole new extraction against YouTube for an answer that had not changed.
FAIL_TTL = 60
FAILED_MAX = 1024

# At most this many downloads at once, whatever the number of listeners.
_download_slots = threading.BoundedSemaphore(2)
# ...of which the background (titles kept offline, the auto-match's candidates)
# holds at most this many, so that a title tapped now always finds one free.
_background_slots = threading.BoundedSemaphore(1)

_lock = threading.Lock()
_search_cache: "OrderedDict[str, tuple[float, list]]" = OrderedDict()
_hits: "OrderedDict[str, dict]" = OrderedDict()
# Weak values: a lock lives as long as somebody holds or waits on it. A plain
# dict kept one per video id ever asked for, for the life of the process.
_track_locks: "weakref.WeakValueDictionary[str, threading.Lock]" = weakref.WeakValueDictionary()
_held_until = 0.0
_held_reason = ""
_ytmusic = None
# video id -> (monotonic deadline, message): fetches that failed without a verdict.
_failed: "OrderedDict[str, tuple[float, str]]" = OrderedDict()


class YoutubeError(Exception):
    """YouTube could not be asked, or did not answer usefully. No verdict."""


class YoutubeUnavailable(YoutubeError):
    """YouTube ANSWERED that this video cannot be played (removed, private,
    blocked). The one error allowed to condemn a track."""


class YoutubeHeld(YoutubeError):
    """We are leaving YouTube alone for a while; nothing was asked."""


# -- installation & health -----------------------------------------------------


def installed() -> bool:
    """Whether the optional dependencies are there (``neezer[youtube]``)."""
    try:
        import yt_dlp  # noqa: F401
        import ytmusicapi  # noqa: F401
    except ImportError:
        return False
    return True


def held() -> tuple[bool, int, str]:
    """``(held, seconds left, why)``: whether YouTube is being left alone."""
    left = _held_until - time.monotonic()
    return (left > 0, max(0, int(left)), _held_reason if left > 0 else "")


def _hold(seconds: int, reason: str) -> None:
    global _held_until, _held_reason
    with _lock:
        until = time.monotonic() + seconds
        if until > _held_until:
            _held_until, _held_reason = until, reason
    logger.warning("YouTube left alone for %d s: %s", seconds, reason)


def _check_held() -> None:
    h, left, why = held()
    if h:
        raise YoutubeHeld(f"YouTube paused for {left} s ({why})")


def failed_recently(video_id) -> int:
    """Seconds left on this video's last failed fetch (0: none to recall)."""
    with _lock:
        hit = _failed.get(str(video_id))
    if hit is None:
        return 0
    left = hit[0] - time.monotonic()
    return max(1, int(left)) if left > 0 else 0


def _remember_failure(video_id: str, message: str) -> None:
    with _lock:
        _failed[video_id] = (time.monotonic() + FAIL_TTL, message[:300])
        _failed.move_to_end(video_id)
        while len(_failed) > FAILED_MAX:
            _failed.popitem(last=False)


def _forget_failure(video_id: str) -> None:
    with _lock:
        _failed.pop(video_id, None)


def _check_failed(video_id: str) -> None:
    with _lock:
        hit = _failed.get(video_id)
    if hit is not None and hit[0] > time.monotonic():
        raise YoutubeError(f"YouTube fetch of {video_id} failed moments ago: {hit[1]}")


def reset() -> None:
    """Forget every cache and hold (tests)."""
    global _held_until, _held_reason, _ytmusic
    with _lock:
        _search_cache.clear()
        _hits.clear()
        _failed.clear()
        _live.clear()
        _held_until, _held_reason = 0.0, ""
        _ytmusic = None


def valid_video_id(value) -> bool:
    return bool(_VIDEO_ID_RE.fullmatch(str(value or "")))


# -- search ----------------------------------------------------------------------


def _client():
    """One YouTube Music client for the process, on a session that has a
    timeout and the per-host breaker (ytmusicapi's own default is 30 s)."""
    global _ytmusic
    if _ytmusic is None:
        from deezerpy import _Session
        from ytmusicapi import YTMusic

        _ytmusic = YTMusic(requests_session=_Session())
    return _ytmusic


def _norm_query(query: str) -> str:
    return " ".join((query or "").lower().split())[:200]


def _best_thumb(thumbs) -> str | None:
    """The largest square art, asked at 544 px (Google's image server scales on
    the URL; the search answers with a 120 px variant)."""
    if not thumbs:
        return None
    best = max(
        (t for t in thumbs if isinstance(t, dict) and t.get("url")),
        key=lambda t: (t.get("width") or 0),
        default=None,
    )
    if best is None:
        return None
    url = str(best["url"])
    if not url.startswith("https://"):
        return None
    return re.sub(r"=w\d+-h\d+", "=w544-h544", url)


def normalize_hit(raw: dict) -> dict | None:
    """A YouTube Music search entry -> the few fields we keep. None if unusable.

    A song (``filter="songs"``) and a video (``filter="videos"``, the wide
    search) come back in the same shape from ``ytmusicapi`` (its
    ``parse_search_result``: ``videoId``, ``title``, ``artists`` — for a video,
    the channel —, ``duration_seconds``, ``thumbnails``); a video has no album
    and no explicit badge, and its art is a 16:9 ``i.ytimg.com`` frame. An
    entry YouTube Music greys out (``isAvailable: False``) cannot be played."""
    if not isinstance(raw, dict):
        return None
    vid = raw.get("videoId")
    if not valid_video_id(vid):
        return None
    if raw.get("isAvailable") is False:
        return None
    artists = [
        {"id": str(a.get("id") or ""), "name": str(a.get("name") or "")[:255]}
        for a in raw.get("artists") or []
        if isinstance(a, dict) and a.get("name")
    ][:8]
    album = raw.get("album") if isinstance(raw.get("album"), dict) else {}
    try:
        duration = int(raw.get("duration_seconds") or 0)
    except (TypeError, ValueError):
        duration = 0
    return {
        "video_id": vid,
        "title": str(raw.get("title") or "")[:255] or vid,
        "artists": artists,
        "album": str(album.get("name") or "")[:255] or None,
        "album_id": str(album.get("id") or "")[:64] or None,
        "duration": max(0, duration),
        "explicit": bool(raw.get("isExplicit")),
        "thumb": _best_thumb(raw.get("thumbnails")),
    }


def search(query: str, limit: int = SEARCH_LIMIT, store=None, wide: bool = False) -> list[dict]:
    """Songs matching ``query``: one request, cached a day (misses too).

    ``wide``: the search screen's « Chercher plus largement » — the same ONE
    request with ``filter="videos"`` (every upload: clips, lives, a channel's
    own copy), cached apart from the songs under the same rules. Only the
    audio of a video is ever fetched, so a video hit plays like a song.

    Raises ``YoutubeError`` when YouTube could not be asked — the caller shows
    that, rather than an empty list that would read as "nothing on YouTube".
    """
    norm = _norm_query(query)
    if not norm:
        return []
    key = ("videos\u0000" + norm) if wide else norm
    shown = _cached(key, limit, store)
    if shown is not None:
        return shown
    _check_held()
    try:
        raw = _client().search(norm, filter="videos" if wide else "songs", limit=SEARCH_LIMIT) or []
    except Exception as exc:
        _hold_for(exc)
        raise YoutubeError(f"YouTube search failed: {exc}") from exc
    hits = [h for h in (normalize_hit(r) for r in raw) if h is not None]
    _store_answer(key, hits)
    for h in hits:
        remember(h, store)
    return list(hits[:limit])


def _cached(key: str, limit: int, store) -> list[dict] | None:
    """A fresh cached answer for ``key`` (None: ask YouTube)."""
    now = time.monotonic()
    with _lock:
        cached = _search_cache.get(key)
        fresh = cached is not None and now - cached[0] < SEARCH_TTL
        if not fresh:
            return None
        _search_cache.move_to_end(key)
        shown = list(cached[1][:limit])
        # What goes on screen must stay playable: the hit memory (4 096
        # entries) and its disk copy may both have let these go while the
        # search answer (a day) did not — the title then streamed as an
        # unknown id, 400 (#518). Only a hit the memory lost is written
        # again, so a warm repeat of a search costs no disk write.
        lost = [h for h in shown if str(track_uuid(h["video_id"])) not in _hits]
        for h in shown:
            tid = str(track_uuid(h["video_id"]))
            if tid in _hits:
                _hits.move_to_end(tid)
    for h in lost:
        remember(h, store)
    return shown


def _store_answer(key: str, hits: list) -> None:
    with _lock:
        _search_cache[key] = (time.monotonic(), hits)
        while len(_search_cache) > SEARCH_CACHE_MAX:
            _search_cache.popitem(last=False)


# -- a link somebody shared or pasted ------------------------------------------

# The hosts a YouTube video link is written on (www., m. and music. are the
# same site; youtu.be is its short link). Anything else is not a video link.
_LINK_HOSTS = {"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com"}
_SHORT_HOSTS = {"youtu.be", "www.youtu.be"}
# /shorts/<id>, /embed/<id>, /live/<id> and the old /v/<id>: the id is the
# path's second segment.
_PATH_KINDS = {"shorts", "embed", "live", "v"}
MAX_LINK = 2048


def video_id_from_link(text) -> str | None:
    """The video id a YouTube link (or a bare 11-character id) names, or None.

    Read with ``urllib.parse`` (never a regex over the whole string), so a host
    hidden after a ``user@`` or in the query is not mistaken for YouTube's:
    ``https://youtube.com@evil.example/watch?v=…`` is evil.example's link."""
    from urllib.parse import parse_qs, urlsplit

    text = str(text or "").strip()
    if not text or len(text) > MAX_LINK:
        return None
    if valid_video_id(text):
        return text
    if "://" not in text:
        text = "https://" + text
    try:
        parts = urlsplit(text)
        host = (parts.hostname or "").lower()
        port = parts.port
    except ValueError:
        return None
    if parts.scheme.lower() not in ("http", "https") or parts.username or parts.password:
        return None
    if port not in (None, 80, 443):
        return None
    segments = [p for p in parts.path.split("/") if p]
    if host in _SHORT_HOSTS:
        vid = segments[0] if len(segments) == 1 else None
    elif host in _LINK_HOSTS:
        if segments == ["watch"]:
            values = parse_qs(parts.query).get("v") or []
            vid = values[0] if values else None
        elif len(segments) == 2 and segments[0] in _PATH_KINDS:
            vid = segments[1]
        else:
            vid = None
    else:
        return None
    return vid if valid_video_id(vid) else None


def _clean_author(name: str) -> str:
    """A channel's name as the person's: YouTube's auto-generated channels are
    "<Artist> - Topic", and a label's are "<Artist>VEVO"."""
    name = (name or "").strip()
    if name.endswith(" - Topic"):
        name = name[: -len(" - Topic")].strip()
    if len(name) > 4 and name.endswith("VEVO"):
        name = name[:-4].strip()
    return name


def video_hit(video_id: str) -> dict:
    """One video's metadata, from ONE request to YouTube Music's ``player``
    endpoint (``ytmusicapi`` ``get_song``: ``videoDetails`` holds the title,
    the channel, ``lengthSeconds`` and the art). Nothing is downloaded.

    Raises ``YoutubeUnavailable`` when YouTube answered that the video cannot
    be had (``playabilityStatus`` ERROR, "Video unavailable", private, removed,
    with no details), ``YoutubeError`` when it could not be asked (a refusal
    holds YouTube off like a search's). An answer about this video is kept a
    day like a search's, a "gone" one too."""
    if not valid_video_id(video_id):
        raise YoutubeUnavailable(f"not a video id: {video_id!r}")
    key = "video\u0000" + video_id
    with _lock:
        cached = _search_cache.get(key)
        if cached is not None and time.monotonic() - cached[0] < SEARCH_TTL:
            _search_cache.move_to_end(key)
            if not cached[1]:
                raise YoutubeUnavailable(f"YouTube video {video_id} is not available")
            return cached[1][0]
    _check_held()
    try:
        answer = _client().get_song(video_id) or {}
    except Exception as exc:
        _hold_for(exc)
        raise YoutubeError(f"YouTube video lookup failed: {exc}") from exc
    hit = _hit_from_player(video_id, answer)
    if hit is None:
        status = answer.get("playabilityStatus") if isinstance(answer, dict) else None
        status = status if isinstance(status, dict) else {}
        reason = str(status.get("reason") or "")
        if str(status.get("status") or "").upper() == "ERROR":
            _store_answer(key, [])
            raise YoutubeUnavailable(f"YouTube video {video_id}: {reason or 'unavailable'}")
        err = _classify(Exception(reason or "no details for this video"))
        if isinstance(err, YoutubeUnavailable):
            _store_answer(key, [])
        raise err
    _store_answer(key, [hit])
    return hit


def _hit_from_player(video_id: str, answer) -> dict | None:
    """``get_song``'s ``videoDetails`` as a hit, or None when it says nothing."""
    if not isinstance(answer, dict):
        return None
    details = answer.get("videoDetails")
    if not isinstance(details, dict) or details.get("videoId") != video_id:
        return None
    title = str(details.get("title") or "").strip()
    if not title:
        return None
    author = _clean_author(str(details.get("author") or ""))
    thumb = details.get("thumbnail") if isinstance(details.get("thumbnail"), dict) else {}
    return normalize_hit(
        {
            "videoId": video_id,
            "title": title,
            "artists": [{"name": author, "id": str(details.get("channelId") or "")[:64]}]
            if author
            else [],
            "duration_seconds": details.get("lengthSeconds"),
            "thumbnails": thumb.get("thumbnails"),
        }
    )


def _hold_for(exc: Exception) -> None:
    """Back off after a failure: long for a refusal, short for the network."""
    text = str(exc).lower()
    if (
        "429" in text
        or "too many requests" in text
        or "not a bot" in text
        or "sign in to confirm" in text
    ):
        _hold(HOLD_REFUSED, "YouTube refused the request")
    else:
        _hold(HOLD_TRANSPORT, "YouTube could not be reached")


# -- hits: what a search said, kept until it is played ----------------------------


def track_uuid(video_id: str):
    return ids.youtube_track_uuid(video_id)


def _hit_key(tid) -> str:
    return f"yt-hit-{tid}"


def remember(hit: dict, store=None) -> None:
    """Keep a hit's metadata under its future row id (memory, and ``store`` —
    the app's disk cache — so a restart does not lose what was on screen)."""
    tid = str(track_uuid(hit["video_id"]))
    with _lock:
        _hits[tid] = hit
        _hits.move_to_end(tid)
        while len(_hits) > HIT_CACHE_MAX:
            _hits.popitem(last=False)
    if store is not None:
        try:
            store.set(_hit_key(tid), json.dumps(hit).encode("utf-8"))
        except Exception:  # pragma: no cover - a full disk is not a failed search
            logger.debug("Could not persist YouTube hit %s", tid, exc_info=True)


def recall(tid, store=None) -> dict | None:
    """The hit a search returned under this row id, if we still know it."""
    tid = str(tid)
    with _lock:
        hit = _hits.get(tid)
    if hit is not None:
        return hit
    if store is None:
        return None
    try:
        if not store.has(_hit_key(tid)):
            return None
        hit = normalize_stored(json.loads(store.get_value(_hit_key(tid))))
    except Exception:
        return None
    if hit is None or str(track_uuid(hit["video_id"])) != tid:
        return None
    with _lock:
        _hits[tid] = hit
    return hit


def normalize_stored(data) -> dict | None:
    """A hit read back from disk, checked field by field like a new one."""
    if not isinstance(data, dict) or not valid_video_id(data.get("video_id")):
        return None
    thumb = data.get("thumb")
    return {
        "video_id": data["video_id"],
        "title": str(data.get("title") or data["video_id"])[:255],
        "artists": [
            {"id": str(a.get("id") or ""), "name": str(a.get("name") or "")[:255]}
            for a in data.get("artists") or []
            if isinstance(a, dict) and a.get("name")
        ][:8],
        "album": (str(data["album"])[:255] if data.get("album") else None),
        "album_id": (str(data["album_id"])[:64] if data.get("album_id") else None),
        "duration": max(0, int(data.get("duration") or 0)),
        "explicit": bool(data.get("explicit")),
        "thumb": thumb if isinstance(thumb, str) and thumb.startswith("https://") else None,
    }


# -- rows ----------------------------------------------------------------------------


def _artist_row(hit: dict) -> Artist:
    first = (hit.get("artists") or [{}])[0]
    name = first.get("name") or "[unknown]"
    key = first.get("id") or name
    aid = ids.youtube_artist_uuid(key)
    row = Artist.get_or_none(Artist.id == aid)
    if row is not None:
        return row
    if first.get("id"):
        # An artist the library already maps this channel to (a followed
        # artist imported from YouTube Music, matched to its Deezer row).
        mapped = (
            Artist.select()
            .join(EntityRef, on=(EntityRef.entity == Artist.id))
            .where(
                (EntityRef.kind == "artist")
                & (EntityRef.provider == "youtube")
                & (EntityRef.ref == str(first["id"]))
            )
            .first()
        )
        if mapped is not None:
            return mapped
    return library.create_or_get(
        lambda: Artist.create(id=aid, name=name, deezer_id=None),
        lambda: Artist.get_or_none(Artist.id == aid),
    )


def _album_row(hit: dict, artist: Artist) -> Album:
    name = hit.get("album") or hit["title"]
    key = hit.get("album_id") or f"{artist.id}/{name}"
    aid = ids.youtube_album_uuid(key)
    row = Album.get_or_none(Album.id == aid)
    if row is not None:
        return row
    return library.create_or_get(
        lambda: Album.create(
            id=aid, name=name, artist=artist, deezer_id=None, cover_md5=None
        ),
        lambda: Album.get_or_none(Album.id == aid),
    )


def _folder(root: Folder, artist_name: str, album_name: str) -> Folder:
    path = os.path.join(
        root.path, DIR_NAME, library.sanitize(artist_name), library.sanitize(album_name)
    )
    row = Folder.get_or_none(Folder.path == path)
    if row is not None:
        return row
    return library.create_or_get(
        lambda: Folder.create(
            root=False, name=library.sanitize(album_name), path=path, parent=root
        ),
        lambda: Folder.get_or_none(Folder.path == path),
    )


def display_artist(hit: dict) -> str:
    names = [a["name"] for a in hit.get("artists") or [] if a.get("name")]
    return ", ".join(names) or "[unknown]"


def upsert_track(hit: dict, archive_dir: str) -> Track:
    """The row for a hit (created once; nothing is downloaded here)."""
    tid = track_uuid(hit["video_id"])
    row = Track.get_or_none(Track.id == tid)
    if row is not None:
        return row
    root = library.get_root_folder(archive_dir)
    artist = _artist_row(hit)
    album = _album_row(hit, artist)
    folder = _folder(root, artist.name, album.name)
    fname = f"{library.sanitize(hit['title'])} [{hit['video_id']}].opus"
    path = os.path.join(folder.path, fname)
    try:
        with db.atomic():
            track = Track.create(
                id=tid,
                deezer_id=None,
                youtube_id=hit["video_id"],
                disc=1,
                number=1,
                title=hit["title"],
                year=None,
                genre=None,
                duration=hit.get("duration") or 0,
                has_art=False,
                album=album,
                artist=artist,
                bitrate=0,  # known once the file is here
                gain=None,
                path=path,
                last_modification=0,  # "not archived", like a Deezer row
                root_folder=root,
                folder=folder,
            )
            sources.attach_new(track, "youtube", hit["video_id"])
            return track
    except IntegrityError:
        row = Track.get_or_none(Track.id == tid)
        if row is None:
            raise
        return row


def find_track(video_id: str) -> Track | None:
    if not valid_video_id(video_id):
        return None
    return Track.get_or_none(Track.id == track_uuid(video_id))


# -- the audio ---------------------------------------------------------------------


def _lock_for(key: str) -> threading.Lock:
    with _lock:
        lk = _track_locks.get(key)
        if lk is None:
            lk = _track_locks[key] = threading.Lock()
        return lk


# yt-dlp words its errors for people; these are the ones that mean the video
# itself cannot be played — never the network, never a refusal of US.
_GONE_MARKERS = (
    "video unavailable",
    "this video is not available",
    "this video has been removed",
    "private video",
    "this video is private",
    "account associated with this video has been terminated",
    "not made this video available in your country",
    "blocked it in your country",
    "copyright",
)


def _classify(exc: Exception) -> YoutubeError:
    text = str(exc).lower()
    # An age gate ("Sign in to confirm your age") is about THAT video: it must
    # not be read as the bot check below, which holds every YouTube play of
    # everybody for HOLD_REFUSED. Nor is it a verdict: an account could play it.
    if "confirm your age" in text or "age-restricted" in text or "inappropriate for some users" in text:
        return YoutubeError(str(exc))
    # yt-dlp words a session rate limit as "Video unavailable. This content
    # isn't available, try again later. The current session has been
    # rate-limited by YouTube…": a refusal of US, to be tested before the
    # markers below, which would condemn the track for it.
    if "rate-limited" in text or "try again later" in text:
        _hold(HOLD_REFUSED, "YouTube refused the download")
        return YoutubeError(str(exc))
    if (
        "429" in text
        or "too many requests" in text
        or "not a bot" in text
        or "sign in to confirm" in text
    ):
        _hold(HOLD_REFUSED, "YouTube refused the download")
        return YoutubeError(str(exc))
    if any(m in text for m in _GONE_MARKERS):
        return YoutubeUnavailable(str(exc))
    if any(
        m in text
        for m in ("timed out", "connection", "unable to download", "network", "resolve")
    ):
        _hold(HOLD_TRANSPORT, "YouTube could not be reached")
    return YoutubeError(str(exc))


def looks_like_audio(head: bytes) -> bool:
    """An Ogg page or an MP4/M4A box: what the remux can produce."""
    return head[:4] == b"OggS" or head[4:8] == b"ftyp"


# The progress hook of the download running on THIS thread (a live first play,
# see ``LiveFetch``): read by ``_download`` rather than passed to it, so a
# caller (or a test's stand-in) that knows nothing of it is unchanged.
_tls = threading.local()


def progress_hook():
    """The live fetch's hook for the download on this thread, or None."""
    return getattr(_tls, "progress", None)


def _download(video_id: str, workdir: str) -> str:
    """One extraction + one download; returns the remuxed file's path."""
    from yt_dlp import YoutubeDL

    opts = {
        # Opus (251/250) first; AAC only when YouTube has no Opus for it.
        "format": "bestaudio[acodec=opus]/bestaudio[ext=m4a]/bestaudio",
        "outtmpl": os.path.join(workdir, "%(id)s.%(ext)s"),
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "socket_timeout": 15,
        "retries": 2,
        "fragment_retries": 2,
        "cachedir": False,
        "js_runtimes": {"deno": {}, "node": {}, "quickjs": {}},
        # "best": keep the codec YouTube sent and only change the container —
        # webm/Opus becomes an Ogg .opus, not one sample re-encoded.
        "postprocessors": [{"key": "FFmpegExtractAudio", "preferredcodec": "best"}],
    }
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg:
        opts["ffmpeg_location"] = ffmpeg
    hook = progress_hook()
    if hook is not None:
        # yt-dlp calls it after every block it writes to ``<file>.part``
        # (``downloader/http.py``: 'downloading' with ``tmpfilename``, then one
        # guaranteed 'finished'): what lets a first play be heard while the
        # rest is still arriving. ``noprogress`` only silences the console bar.
        opts["progress_hooks"] = [hook]
    with YoutubeDL(opts) as ydl:
        info = ydl.extract_info(
            f"https://music.youtube.com/watch?v={video_id}", download=True
        )
    for req in (info or {}).get("requested_downloads") or []:
        fp = req.get("filepath")
        if fp and os.path.isfile(fp):
            return fp
    for fn in os.listdir(workdir):
        if fn.startswith(video_id) and not fn.endswith((".part", ".ytdl")):
            return os.path.join(workdir, fn)
    raise YoutubeError("yt-dlp produced no file")


def download_audio(video_id: str, workdir: str) -> str:
    """The audio of a video into ``workdir``, for the auto-match to LISTEN to.

    Same download, same slots, same holds as a first play — but nothing is
    archived and no row is touched: a candidate the comparison rejects leaves
    nothing behind. The one it accepts is handed to ``ensure_archived``
    (``produced=``) so it is not downloaded twice.
    """
    if not valid_video_id(video_id):
        raise YoutubeError("not a YouTube video id")
    _check_held()
    # Nobody waits on a candidate being compared: the background's slot.
    with _background_slots, _download_slots:
        try:
            return _download(video_id, workdir)
        except YoutubeError:
            raise
        except Exception as exc:
            raise _classify(exc) from exc


def fetch_thumbnail(url: str | None) -> bytes | None:
    """The square art (Google's image CDN, not YouTube's API). Best-effort."""
    if not url or not url.startswith("https://"):
        return None
    try:
        from deezerpy import _Session

        with _Session() as s:
            r = s.get(url, timeout=(5, 10))
        if r.status_code == 200 and r.content[:3] == b"\xff\xd8\xff":
            return r.content[: 4 * 1024 * 1024]
        if r.status_code == 200 and r.content[:8] == b"\x89PNG\r\n\x1a\n":
            return _to_jpeg(r.content)
    except Exception:
        logger.debug("YouTube art fetch failed for %s", url, exc_info=True)
    return None


def _to_jpeg(data: bytes) -> bytes | None:
    try:
        from io import BytesIO

        from PIL import Image

        out = BytesIO()
        Image.open(BytesIO(data)).convert("RGB").save(out, "JPEG", quality=90)
        return out.getvalue()
    except Exception:
        return None


def tag_file(path: str, hit: dict, cover: bytes | None) -> None:
    """Title, artists, album and the art, in the container's own tag format."""
    import base64

    names = [a["name"] for a in hit.get("artists") or [] if a.get("name")]
    album = hit.get("album") or hit["title"]
    if path.endswith((".opus", ".ogg")):
        from mutagen.flac import Picture
        from mutagen.oggopus import OggOpus

        audio = OggOpus(path)
        audio["title"] = hit["title"]
        if names:
            audio["artist"] = names
            audio["albumartist"] = names[0]
        audio["album"] = album
        audio["comment"] = f"https://music.youtube.com/watch?v={hit['video_id']}"
        if cover:
            pic = Picture()
            pic.type, pic.mime, pic.data = 3, "image/jpeg", cover
            audio["metadata_block_picture"] = [
                base64.b64encode(pic.write()).decode("ascii")
            ]
        audio.save()
        return
    if path.endswith((".m4a", ".mp4")):
        from mutagen.mp4 import MP4, MP4Cover

        audio = MP4(path)
        audio["\xa9nam"] = hit["title"]
        if names:
            audio["\xa9ART"] = names
            audio["aART"] = names[0]
        audio["\xa9alb"] = album
        if cover:
            audio["covr"] = [MP4Cover(cover, imageformat=MP4Cover.FORMAT_JPEG)]
        audio.save()


def _probe(path: str) -> tuple[int, int]:
    """(duration s, bitrate kbit/s) of the archived file."""
    try:
        import mutagen

        f = mutagen.File(path)
        duration = int(getattr(f.info, "length", 0) or 0)
    except Exception:
        duration = 0
    try:
        size = os.path.getsize(path)
    except OSError:
        size = 0
    bitrate = int(size * 8 / duration / 1000) if duration > 0 and size else 0
    return duration, bitrate


def save_metadata(track: Track, hit: dict) -> None:
    """A ``<track>.json`` sidecar: where the file came from, readable without
    the database. A whitelist — nothing of yt-dlp's (signed URLs) ever lands."""
    data = {
        "source": "youtube",
        "video_id": hit["video_id"],
        "title": hit["title"],
        "artists": [a["name"] for a in hit.get("artists") or []],
        "album": hit.get("album"),
        "album_id": hit.get("album_id"),
        "url": f"https://music.youtube.com/watch?v={hit['video_id']}",
    }
    with open(library.metadata_path(track), "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=1)


def hit_from_track(track: Track) -> dict:
    """What we know about a row's video without asking anyone."""
    return {
        "video_id": track.youtube_id,
        "title": track.title,
        "artists": [{"id": "", "name": track.artist.name}],
        "album": track.album.name,
        "album_id": None,
        "duration": track.duration or 0,
        "explicit": False,
        "thumb": None,
    }


def ensure_archived(
    track: Track,
    archive_dir: str,
    hit: dict | None = None,
    produced: str | None = None,
    background: bool = False,
) -> Track:
    """Download, tag and publish the audio of a YouTube row. Idempotent.

    Serialized per video: two listeners pressing play at once cost ONE
    download. Raises ``YoutubeUnavailable`` (and records it) only when YouTube
    answered that the video is gone. ``background`` is for a caller nobody
    waits on: it leaves a download slot free for a person.
    """
    # Taken BEFORE the video's own lock: held the other way round, a tap on this
    # very video would wait for a job that itself waits for its turn.
    with _background_slots if background else contextlib.nullcontext():
        return _ensure_archived(track, archive_dir, hit, produced)


def _ensure_archived(track, archive_dir, hit, produced) -> Track:
    vid = track.youtube_id
    if not valid_video_id(vid):
        raise YoutubeError("not a YouTube track")
    if os.path.isfile(track.path):
        return track
    with _lock_for(vid):
        track = Track.get_by_id(track.id)  # another thread may have just done it
        if os.path.isfile(track.path):
            return track
        if not (produced and os.path.isfile(produced)):
            # A file already in hand needs nothing from YouTube.
            _check_held()
            _check_failed(vid)
        hit = hit or hit_from_track(track)
        staging = os.path.join(archive_dir, STAGING_DIR)
        os.makedirs(staging, exist_ok=True)
        workdir = tempfile.mkdtemp(prefix=f"{vid}.", dir=staging)
        try:
            if produced and os.path.isfile(produced):
                # Already downloaded (the auto-match listened to it): moved in,
                # tagged and published like a download of our own.
                moved = os.path.join(workdir, os.path.basename(produced))
                shutil.move(produced, moved)
                produced = moved
            else:
                produced = None
            with contextlib.nullcontext() if produced else _download_slots:
                logger.info("Archiving YouTube video %s", vid)
                try:
                    if produced is None:
                        produced = _download(vid, workdir)
                except YoutubeError as exc:
                    _remember_failure(vid, str(exc))
                    raise
                except Exception as exc:
                    err = _classify(exc)
                    if isinstance(err, YoutubeUnavailable):
                        logger.info("YouTube has no playable source for %s", vid)
                        library.mark_unavailable(track)
                    else:
                        _remember_failure(vid, str(exc))
                    raise err from exc
            with open(produced, "rb") as fh:
                head = fh.read(16)
            if not looks_like_audio(head):
                _remember_failure(vid, "not audio")
                raise YoutubeError("YouTube sent something that is not audio")
            cover = fetch_thumbnail(hit.get("thumb"))
            try:
                tag_file(produced, hit, cover)
            except Exception as exc:  # tags never stop the music
                logger.warning("Tagging %s failed: %s", produced, exc)
            ext = os.path.splitext(produced)[1].lower() or ".opus"
            dest = library.published_path(os.path.splitext(track.path)[0] + ext, track.id)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            os.replace(produced, dest)  # same filesystem: atomic
        finally:
            shutil.rmtree(workdir, ignore_errors=True)

        duration, bitrate = _probe(dest)
        if cover:
            try:
                library.save_album_cover(track.folder, cover)
            except Exception:
                logger.debug("Cover sidecar failed for %s", dest, exc_info=True)
        _forget_failure(vid)
        track.path = dest
        track.duration = duration or track.duration
        track.bitrate = bitrate
        track.has_art = bool(cover)
        track.last_modification = int(time.time())
        track.unavailable = None
        # Only what this download decided: the row was read before a download
        # that lasts seconds to minutes, and a whole-row save put back whatever
        # was edited meanwhile (a title, a re-link, a measured gain).
        track.save(
            only=[
                Track.path,
                Track.duration,
                Track.bitrate,
                Track.has_art,
                Track.last_modification,
                Track.unavailable,
            ]
        )
        try:
            save_metadata(track, hit)
        except Exception:
            logger.debug("Metadata sidecar failed for %s", dest, exc_info=True)
        try:
            from . import analysis as analysis_mod

            analysis_mod.queue_analysis(track, None)
        except Exception:
            logger.debug("Queueing analysis failed for %s", dest, exc_info=True)
        return track


# -- a title somebody asked to KEEP, fetched behind everything else ----------------
#
# A download on a phone is a background request (CLAUDE.md rule 1) that is still
# WANTED: unlike a prefetch (the next track, which a real play fetches anyway), no
# play is coming, so refusing it with « pas encore » for ever left every
# never-played YouTube title « le serveur n'a pas pu préparer ce titre ». The
# client names the difference (`X-NS-Download: 1`); the title is archived here,
# one at a time, reniced, after the person in front of the app (`quiet_wait`),
# and the client's next ask finds the file.

# Titles waiting at once: a playlist of 4 000 YouTube titles asks one by one and
# never fills this; past it the answer is « plus tard », not a growing queue.
BULK_QUEUE_MAX = 512
# Smallest priority first (``workload.Priority``: the next title goes before a
# playlist's five hundred), first come first served between equals.
_bulk_jobs: "queue.PriorityQueue[tuple]" = queue.PriorityQueue()
_bulk_seq = itertools.count()
_bulk_pending: "dict[str, int]" = {}  # video -> the priority it waits at
_bulk_cond = threading.Condition()
_bulk_thread: "threading.Thread | None" = None


def bulk_pending() -> int:
    """Titles waiting in the background queue, the one downloading included."""
    with _bulk_cond:
        return len(_bulk_pending)


def queue_archive(
    track: Track, archive_dir: str, hit: dict | None = None, priority: int | None = None
) -> bool:
    """Archive this row's video in the background, behind every person's play.

    ``True`` when it is queued or already running (one download per video, whoever
    asks and however often), ``False`` when the queue is full and the caller
    must ask again later.
    """
    global _bulk_thread
    from . import workload

    vid = track.youtube_id
    if not valid_video_id(vid):
        raise YoutubeError("not a YouTube track")
    order = workload.Priority.BULK if priority is None else int(priority)
    with _bulk_cond:
        waiting = _bulk_pending.get(vid)
        if waiting is not None and waiting <= order:
            return True
        if waiting is None and len(_bulk_pending) >= BULK_QUEUE_MAX:
            return False
        # Asked again, sooner (the next title of a list being downloaded): a
        # second entry in front, and the first one finds nothing left to do.
        _bulk_pending[vid] = order
        _bulk_jobs.put((order, next(_bulk_seq), track, archive_dir, hit))
        if _bulk_thread is None or not _bulk_thread.is_alive():
            _bulk_thread = threading.Thread(target=_bulk_run, name="youtube-bulk", daemon=True)
            _bulk_thread.start()
    return True


def wait_bulk(timeout: float = 30.0) -> bool:
    """Block until the background queue is empty (tests, shutdown)."""
    with _bulk_cond:
        return _bulk_cond.wait_for(lambda: not _bulk_pending, timeout)


def _bulk_run() -> None:
    global _bulk_thread
    from . import workload

    workload.renice()
    while True:
        try:
            _order, _n, track, archive_dir, hit = _bulk_jobs.get(timeout=60)
        except queue.Empty:
            with _bulk_cond:
                # A job queued between the timeout and this lock is not lost.
                if _bulk_jobs.empty():
                    _bulk_thread = None
                    return
            continue
        vid = track.youtube_id
        with _bulk_cond:
            if vid not in _bulk_pending:
                continue
        try:
            # The person in front of the app comes first: wait out their play.
            workload.quiet_wait()
            try:
                db.connect(reuse_if_open=True)
            except Exception:  # nosec B110 - the default connection is used instead  # pragma: no cover
                pass
            ensure_archived(track, archive_dir, hit, background=True)
        except YoutubeError as exc:
            # Remembered (`failed_recently`) or marked unavailable by
            # `ensure_archived`: the client's next ask is answered with the cause.
            logger.info("YouTube background archive of %s failed: %s", vid, exc)
        except Exception:
            logger.warning("YouTube background archive of %s crashed", vid, exc_info=True)
        finally:
            try:
                db.close()
            except Exception:  # nosec B110 - the thread goes on either way  # pragma: no cover
                pass
            with _bulk_cond:
                _bulk_pending.pop(vid, None)
                _bulk_cond.notify_all()


# -- a first play, heard while it downloads ---------------------------------------

# A live fetch whose file has not grown for this long is given up by its readers
# (the download itself goes on, bounded by yt-dlp's own socket timeout).
LIVE_STALL_SECONDS = 30
# Bytes a tail reads at once: the block yt-dlp writes is of the same order.
LIVE_BLOCK = 65536

_live: "dict[str, LiveFetch]" = {}


class LiveFetch:
    """One video's first play while yt-dlp downloads it: what a listener tails.

    The first play used to send nothing until the whole download, the remux,
    the tags and the thumbnail were done — 10 to 40 s of silence on a slow
    fetch, long enough for a reverse proxy to give up (#518). yt-dlp writes the
    audio to ``<file>.part`` sequentially (``downloader/http.py``: ``stream.write``
    per block, ``'ab'`` across its 10 MiB range chunks, renamed only at the
    end) and reports each block to a progress hook. When the format is
    WebM/Opus — YouTube's 251/250, which the format selector asks for first — a
    reader opens that file and follows it while it grows; an open descriptor
    survives the rename and the staging cleanup (POSIX). Anything else (an
    AAC fallback) is served once archived, as before.

    The download is ``ensure_archived`` itself, on a thread of its own: the
    archive is written once, whoever listens, and a listener who leaves does
    not cancel it. A second listener of the same video joins this fetch.
    """

    def __init__(self, video_id: str):
        self.video_id = video_id
        self.cond = threading.Condition()
        self.part: str | None = None  # the file yt-dlp is writing
        self.opus = False  # WebM/Opus: tailable and remuxable to Ogg as is
        self.abr = 0  # the source's kbit/s, as YouTube states it
        self.downloaded = 0
        self.total: int | None = None  # the download's final size, once finished
        self.done = False  # ensure_archived returned or raised
        self.error: BaseException | None = None
        self.started = time.monotonic()
        self.first_byte_at: float | None = None

    def progress(self, d: dict) -> None:
        """yt-dlp's progress hook (``YoutubeDL.py``, *progress_hooks*)."""
        status = d.get("status")
        info = d.get("info_dict") or {}
        with self.cond:
            if status == "downloading":
                tmp = d.get("tmpfilename")
                if tmp and tmp != "-" and self.part is None:
                    self.part = tmp
                    self.opus = (
                        str(info.get("acodec") or "").lower() == "opus"
                        and str(info.get("ext") or "").lower() == "webm"
                    )
                    try:
                        self.abr = int(float(info.get("abr") or 0))
                    except (TypeError, ValueError):
                        self.abr = 0
                self.downloaded = int(d.get("downloaded_bytes") or 0)
                if self.downloaded and self.first_byte_at is None:
                    self.first_byte_at = time.monotonic()
            elif status == "finished":
                self.total = int(d.get("total_bytes") or d.get("downloaded_bytes") or 0)
            self.cond.notify_all()

    def _finish(self, error: BaseException | None) -> None:
        with self.cond:
            self.done = True
            self.error = error
            self.cond.notify_all()
        with _lock:
            if _live.get(self.video_id) is self:
                del _live[self.video_id]

    def wait_start(self, timeout: float | None = None, tail: bool = True) -> str:
        """Block until there is something to answer with.

        ``"tail"``: Opus bytes are on disk and growing — open them with
        ``open_tail``. ``"done"``: the file is archived (or the format is not
        tailable and it finished). ``"failed"``: see ``error``. ``"waiting"``:
        ``timeout`` passed first. ``tail=False`` waits for the end only (the
        ``.part`` was renamed before a reader could open it).
        """
        deadline = None if timeout is None else time.monotonic() + timeout
        with self.cond:
            while True:
                if self.done:
                    return "failed" if self.error is not None else "done"
                if tail and self.opus and self.part and self.downloaded > 0:
                    return "tail"
                left = None if deadline is None else deadline - time.monotonic()
                if left is not None and left <= 0:
                    return "waiting"
                self.cond.wait(left if left is not None else 1.0)

    def open_tail(self):
        """The ``.part`` file, opened for reading from its first byte, or None
        when it is already gone (the download finished in between)."""
        with self.cond:
            path = self.part
        try:
            return open(path, "rb", buffering=0)  # noqa: SIM115 - the tail owns it
        except (OSError, TypeError):
            return None

    def tail(self, fh, stall: float = LIVE_STALL_SECONDS):
        """Every byte of the download, as it is written; ends with the last.

        Raises ``YoutubeError`` when the fetch failed, the file was rewritten
        under it (yt-dlp restarting a chunk from zero) or nothing came for
        ``stall`` seconds: the listener's body is then cut, and its player's
        retry meets the failure the module remembers (``FAIL_TTL``).
        """
        pos = 0
        quiet_since = time.monotonic()
        try:
            while True:
                data = fh.read(LIVE_BLOCK)
                if data:
                    pos += len(data)
                    quiet_since = time.monotonic()
                    yield data
                    continue
                with self.cond:
                    if self.total is not None and pos >= self.total:
                        return
                    if self.done and self.error is not None:
                        raise YoutubeError(f"YouTube fetch failed: {self.error}")
                    if self.done and self.total is None:
                        raise YoutubeError("YouTube fetch ended without its last byte")
                    try:
                        size = os.fstat(fh.fileno()).st_size
                    except OSError:
                        size = pos
                    if size < pos:
                        raise YoutubeError("the download was restarted under its reader")
                    if size > pos:
                        continue
                    if time.monotonic() - quiet_since > stall:
                        raise YoutubeError(f"YouTube fetch stalled for {stall} s")
                    self.cond.wait(0.5)
        finally:
            fh.close()


def live_fetch(video_id: str) -> LiveFetch | None:
    """The first play of ``video_id`` being fetched right now, if any."""
    with _lock:
        return _live.get(video_id)


def start_live(track: Track, archive_dir: str, hit: dict | None = None) -> LiveFetch:
    """The live fetch of this row's video: the running one, or a new one.

    The checks a first play makes before asking YouTube (held, failed a moment
    ago) are made here, on the caller's thread, so a refusal is answered at
    once instead of after a thread start.
    """
    vid = track.youtube_id
    if not valid_video_id(vid):
        raise YoutubeError("not a YouTube track")
    with _lock:
        live = _live.get(vid)
        if live is not None:
            return live
    _check_held()
    _check_failed(vid)
    with _lock:
        live = _live.get(vid)
        if live is not None:
            return live
        live = _live[vid] = LiveFetch(vid)

    def run():
        # The row is saved on this thread: it needs a connection of its own.
        try:
            db.connect(reuse_if_open=True)
        except Exception:  # nosec B110 - the default connection is used instead  # pragma: no cover
            pass
        _tls.progress = live.progress
        error = None
        try:
            ensure_archived(track, archive_dir, hit)
        except BaseException as exc:  # noqa: BLE001 - handed to the listeners
            error = exc
        finally:
            _tls.progress = None
            live._finish(error)
            try:
                db.close()
            except Exception:  # nosec B110 - the thread is ending either way  # pragma: no cover
                pass

    threading.Thread(target=run, name=f"youtube-live-{vid}", daemon=True).start()
    return live

