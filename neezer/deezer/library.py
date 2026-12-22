# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Materialize Deezer entities as regular neezer DB rows.

Every Deezer track becomes a real ``Track`` row whose ``path`` points at a
deterministic location inside the Deezer archive folder (the file itself is
fetched lazily on first play). Artists, albums and the per-album folders are
upserted with deterministic ids so re-syncing never duplicates anything.
"""

from __future__ import annotations

import itertools
import json
import logging
import os
import os.path
import re
import threading
from datetime import datetime

from peewee import IntegrityError

from ..db import (
    db,
    Folder,
    Artist,
    Album,
    Track,
    TrackArtist,
    PodcastChannel,
    PodcastEpisode,
)
from .. import sources
from . import ids
from .provider import EXT_FOR_FORMAT, NOMINAL_BITRATE

logger = logging.getLogger(__name__)

DEEZER_ROOT_NAME = "Deezer"
PODCAST_DIR_NAME = "Podcasts"

# Album art is archived next to the audio as a plain sidecar so it is served
# straight from disk (like the FLAC) and survives Deezer pulling the source.
COVER_FILENAME = "cover.jpg"

_ILLEGAL = re.compile(r'[/\\:*?"<>|]')
# Control characters, NUL above all. These reach us from Deezer metadata and,
# more realistically, from the ID3/Vorbis tags of files users upload — and every
# filesystem call raises ValueError on an embedded null, so a single stray byte
# in a tag turned a perfectly good file into an unexplained import failure.
_CONTROL = re.compile(r"[\x00-\x1f\x7f]")
# Filesystems cap a single path component at 255 **bytes**, not characters: a
# 255-character CJK album title is ~765 bytes and makes os.makedirs fail with
# ENAMETOOLONG, so an ordinary release simply refused to archive. The budget is
# well under the limit to leave room for the "NN - " prefix and the extension
# that track_archive_path appends.
_MAX_COMPONENT_BYTES = 200


# -- availability -----------------------------------------------------------
# Whether a track still has a playable source. Lives here, in the DB layer,
# rather than in the web API: every path that discovers the answer — a live
# stream, the background archiver, the download queue, the CLI — must record it
# the same way, and none of them should have to import the web layer to do so.


# Called with the Track the FIRST time it is found dead (a renewed verdict is
# not news). The web layer's auto-match registers here: the DB layer must not
# import it, and every path that finds a track dead goes through this function.
UNAVAILABLE_HOOKS: list = []


def mark_unavailable(track) -> None:
    """Record that Deezer has no playable source for this track (fail-soft)."""
    if track is None:
        return
    first = getattr(track, "unavailable", None) is None
    try:
        stamp = _now()
        Track.update(unavailable=stamp).where(Track.id == track.id).execute()
        track.unavailable = stamp
    except Exception:  # bookkeeping must never break the caller
        return
    if first:
        for hook in list(UNAVAILABLE_HOOKS):
            try:
                hook(track)
            except Exception:  # an observer never breaks the verdict
                logger.debug("Unavailable hook %r failed", hook, exc_info=True)


def clear_unavailable(track) -> None:
    """Undo a verdict: the track is demonstrably playable."""
    if track is None or getattr(track, "unavailable", None) is None:
        return
    try:
        Track.update(unavailable=None).where(Track.id == track.id).execute()
        track.unavailable = None
    except Exception:
        logger.debug("Could not clear the unavailable flag on %s", track.id, exc_info=True)


def _now():
    from ..db import now

    return now()


def create_or_get(create, fetch):
    """``create()``, falling back to ``fetch()`` when someone else won the race.

    Every upsert here is a check-then-insert, and the check is NOT atomic: two
    concurrent plays of the same album (or a play racing the background sync)
    both miss the row and both insert it, so the loser gets a unique-constraint
    violation. That surfaced as a 502 on a perfectly ordinary first play, and on
    Postgres it also poisons the surrounding transaction.

    The insert therefore runs inside its own ``atomic()`` block — a real
    transaction standalone, a SAVEPOINT when we're already inside one (the
    importer) — so a violation rolls back just this statement and the winner's
    row is simply read back. `fetch` returns None when the conflict was about
    something else, in which case the original error is re-raised.
    """
    try:
        with db.atomic():
            return create()
    except IntegrityError:
        row = fetch()
        if row is None:
            raise
        return row


class ImportCache:
    """Per-run in-memory cache so a bulk import doesn't re-query shared rows.

    A playlist of thousands of tracks shares a handful of artists/albums; caching
    them turns thousands of lookups into a few.
    """

    def __init__(self):
        self.artists = {}  # deezer art_id -> Artist
        self.albums = {}   # deezer alb_id -> Album
        self.folders = {}  # path -> Folder


def _truncate_bytes(name: str, limit: int) -> str:
    """Cut `name` to at most `limit` UTF-8 bytes without splitting a character."""
    raw = name.encode("utf-8")
    if len(raw) <= limit:
        return name
    return raw[:limit].decode("utf-8", "ignore")


def sanitize(name: str) -> str:
    """Make a string safe as a single path component."""
    name = _CONTROL.sub("", _ILLEGAL.sub("_", name or ""))
    # Strip before AND after truncating: the cut can land on a space or a dot,
    # and a component ending in either is silently rewritten by Windows.
    name = _truncate_bytes(name.strip(" ."), _MAX_COMPONENT_BYTES).strip(" .")
    return name or "untitled"


def _folder_by_path(path: str) -> Folder | None:
    try:
        return Folder.get(path=path)
    except Folder.DoesNotExist:
        return None


def get_root_folder(archive_dir: str) -> Folder:
    """Return (creating if needed) the root library Folder for the archive."""
    archive_dir = os.path.abspath(os.path.expanduser(archive_dir))
    try:
        return Folder.get(path=archive_dir)
    except Folder.DoesNotExist:
        os.makedirs(archive_dir, exist_ok=True)
        return create_or_get(
            lambda: Folder.create(root=True, name=DEEZER_ROOT_NAME, path=archive_dir),
            lambda: _folder_by_path(archive_dir),
        )


def get_album_folder(root: Folder, artist_name: str, album_name: str, cache=None) -> Folder:
    path = os.path.join(root.path, sanitize(artist_name), sanitize(album_name))
    if cache is not None and path in cache.folders:
        return cache.folders[path]
    try:
        folder = Folder.get(path=path)
    except Folder.DoesNotExist:
        folder = create_or_get(
            lambda: Folder.create(
                root=False, name=sanitize(album_name), path=path, parent=root
            ),
            lambda: _folder_by_path(path),
        )
    if cache is not None:
        cache.folders[path] = folder
    return folder


METADATA_SUFFIX = ".json"


def metadata_path(track) -> str:
    """Where a track's metadata sidecar lives: next to its audio file."""
    return os.path.splitext(track.path)[0] + METADATA_SUFFIX


def refresh_track_metadata(track, info: dict) -> None:
    """Fill the Track row in from an authoritative ``song.getData`` payload.

    Rows are often created from a playlist or album listing, which carries a
    subset of the fields. Once the audio is archived the row IS the metadata —
    Deezer may never answer about this track again — so archiving is the moment
    to take everything the richer payload has.

    Only ever upgrades: a field Deezer omitted keeps whatever the row already
    had, so re-archiving through a thin payload cannot erase good data.
    """
    f = normalize_track(info)
    if f["title"] and f["title"] != "[unknown]":
        track.title = f["title"]
    if f["duration"]:
        track.duration = f["duration"]
    if f["number"]:
        track.number = f["number"]
    if f["disc"]:
        track.disc = f["disc"]
    if f["year"]:
        track.year = f["year"]
    # The gain is not Deezer's to give any more: it is measured from the file.
    track.release_date = better_date(track.release_date, f["release_date"])
    if f["cover_md5"] and track.album is not None and not track.album.cover_md5:
        track.album.cover_md5 = f["cover_md5"]
        track.album.save(only=[Album.cover_md5])
    if track.album is not None:
        newer = better_date(track.album.release_date, f["release_date"])
        if newer != track.album.release_date:
            track.album.release_date = newer
            track.album.save(only=[Album.release_date])
    # `_sync_credits` is a no-op on an empty list, which is exactly right here:
    # a payload without ARTISTS must not wipe a known "A feat. B".
    try:
        _sync_credits(track, f["credits"], track.artist)
    except Exception:  # a credit list is never worth failing an archive over
        logger.debug("Could not refresh credits for %s", track.deezer_id, exc_info=True)


# The fields worth keeping on disk. Deliberately a whitelist rather than the
# whole gateway response: that payload also carries stream tokens and per-session
# URLs, which are credentials with no business being written to a file that
# outlives them.
_KEEP_FIELDS = (
    "SNG_ID",
    "SNG_TITLE",
    "VERSION",
    "ART_ID",
    "ART_NAME",
    "ARTISTS",
    "ALB_ID",
    "ALB_TITLE",
    "ALB_PICTURE",
    "ART_PICTURE",
    "DURATION",
    "TRACK_NUMBER",
    "DISK_NUMBER",
    "PHYSICAL_RELEASE_DATE",
    "DIGITAL_RELEASE_DATE",
    "ISRC",
    "EXPLICIT_LYRICS",
    "COPYRIGHT",
    # Everybody else on the record (author, composer, producer…) and who
    # released it: the credits panel reads them from here, offline.
    "SNG_CONTRIBUTORS",
    "LABEL_NAME",
)


def save_track_metadata(track, info: dict) -> str | None:
    """Write a ``<track>.json`` sidecar describing the archived track.

    The audio carries tags, and tags carry most of this — but not Deezer ids,
    not contributor roles, not the album picture hash. Without them a database
    restored from an old backup could never map the files back to what they are.
    So the archive describes itself: audio, cover.jpg, .lrc lyrics, and this.

    Overwritten on each archive (the newest payload is the best one we have),
    and written atomically so a crash cannot leave half a file behind.
    """
    if not track.path:
        return None
    payload = {
        "deezer_id": track.deezer_id,
        "title": track.title,
        "artist": track.artist.name if track.artist else None,
        "artist_deezer_id": track.artist.deezer_id if track.artist else None,
        "album": track.album.name if track.album else None,
        "album_deezer_id": track.album.deezer_id if track.album else None,
        "cover_md5": track.album.cover_md5 if track.album else None,
        "disc": track.disc,
        "number": track.number,
        "year": track.year,
        "duration": track.duration,
        "credits": [
            {"deezer_id": aid, "name": name, "role": role}
            for aid, name, role in _credits(info)
        ],
        "gw": {k: info[k] for k in _KEEP_FIELDS if k in info},
    }
    path = metadata_path(track)
    with _sidecar_lock(path):
        # The facts block is written by other sources (tags, MusicBrainz…) and is
        # not part of the Deezer payload: a rewrite must carry it over.
        previous = read_track_metadata(track)
        if previous and isinstance(previous.get("facts"), dict):
            payload["facts"] = previous["facts"]
        return path if _write_sidecar(path, payload) else None


def deezer_facts(track, info: dict) -> dict:
    """The facts Deezer states with certainty, for the sidecar's ``facts`` block.

    Deterministic catalogue data only (the oldest release date, the ISRC, the
    label, the published tempo when it is known): anything a source of
    ``tags`` says outranks it, see ``FACT_SOURCES``.
    """
    facts = {
        "release_date": release_date_of(info),
        "isrc": (info.get("ISRC") or "").strip() or None,
        "label": (info.get("LABEL_NAME") or "").strip() or None,
    }
    bpm = getattr(track, "deezer_bpm", None)
    if bpm:
        facts["deezer_bpm"] = bpm
    return {k: v for k, v in facts.items() if v}


# A sidecar is read, changed and written back by several threads (the archive
# finalize, the lyrics pass, the enrich and tag passes): one lock per file for
# the whole read-modify-write, or the slower writer drops the other's fact.
# Striped, so the table never grows with the library.
_SIDECAR_LOCKS = tuple(threading.RLock() for _ in range(64))


def _sidecar_lock(path: str):
    return _SIDECAR_LOCKS[hash(path) % len(_SIDECAR_LOCKS)]


_SIDECAR_SEQ = itertools.count()


def _write_sidecar(path: str, payload: dict) -> bool:
    """Atomic write (tmp + replace): an exception never leaves a cut file."""
    # A temp name of this writer's own: two threads sharing ``<path>.part``
    # wrote into each other and published a mix of both (invalid JSON).
    # A counter, not the thread id alone: CPython hands a finished thread's id
    # to the next one, so two writers in a row shared a name.
    tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.{next(_SIDECAR_SEQ)}.part"
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(payload, fh, ensure_ascii=False, indent=1, default=str)
        os.replace(tmp, path)
    except (OSError, TypeError, ValueError):
        try:
            os.remove(tmp)
        except OSError:
            pass
        return False
    return True


# Which source wins when two disagree on a fact; later in the tuple = weaker.
FACT_SOURCES = ("tags", "deezer", "musicbrainz", "acoustid")


def _rank(source) -> int:
    try:
        return FACT_SOURCES.index(source)
    except ValueError:
        return len(FACT_SOURCES)


def update_track_facts(
    track, facts: dict, source: str, *, override: bool = False
) -> bool:
    """Merge ``facts`` into the sidecar's ``facts`` block as ``{value, source}``.

    A fact is never overwritten by a weaker source (``FACT_SOURCES`` order)
    unless ``override`` says so; the same source refreshes its own value.
    Empty values are ignored. Returns True when the file changed.
    """
    if not track.path or not facts:
        return False
    with _sidecar_lock(metadata_path(track)):
        data = read_track_metadata(track) or {}
        block = data.get("facts")
        if not isinstance(block, dict):
            block = {}
        changed = False
        for key, value in facts.items():
            if value is None or value == "":
                continue
            current = block.get(key)
            if (
                isinstance(current, dict)
                and not override
                and _rank(current.get("source")) < _rank(source)
            ):
                continue
            new = {"value": value, "source": source}
            if current != new:
                block[key] = new
                changed = True
        if not changed:
            return False
        data["facts"] = block
        return _write_sidecar(metadata_path(track), data)


def add_sidecar_fields(track, fields: dict) -> bool:
    """Complete the sidecar's ``gw`` block with ``fields`` (whitelisted, see
    ``_KEEP_FIELDS``) learnt after the archive was written — the credits of a
    track archived before they were kept. Returns True when the file changed.
    """
    if not track.path:
        return False
    with _sidecar_lock(metadata_path(track)):
        data = read_track_metadata(track)
        if data is None:
            return False
        gw = data.get("gw") if isinstance(data.get("gw"), dict) else {}
        new = {**gw, **{k: v for k, v in fields.items() if k in _KEEP_FIELDS}}
        if new == gw:
            return False
        data["gw"] = new
        return _write_sidecar(metadata_path(track), data)


def read_track_facts(track) -> dict:
    """``{key: {value, source}}`` from the sidecar; empty when there is none."""
    if not track.path:
        return {}
    data = read_track_metadata(track)
    block = data.get("facts") if data else None
    return block if isinstance(block, dict) else {}


def read_track_metadata(track) -> dict | None:
    """The sidecar back, or None when there isn't one (or it is unreadable)."""
    try:
        with open(metadata_path(track), encoding="utf-8") as fh:
            data = json.load(fh)
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def save_album_cover(folder: Folder, data: bytes) -> str | None:
    """Persist album art as a ``cover.jpg`` sidecar in the album folder.

    Mirrors how the audio is archived: the image lands on disk next to the
    tracks and the ``Folder.cover_art`` marker is set, so every cover endpoint
    (Subsonic ``getCoverArt`` and the web ``/api/cover``) serves it locally with
    no Deezer call — it keeps showing even once Deezer drops the source.

    Idempotent (writes the file at most once); returns the cover path or None.
    """
    if not data or folder is None:
        return None
    path = os.path.join(folder.path, COVER_FILENAME)
    try:
        os.makedirs(folder.path, exist_ok=True)
        if not os.path.isfile(path):
            tmp = f"{path}.part"
            with open(tmp, "wb") as fh:
                fh.write(data)
            os.replace(tmp, path)
    except OSError:
        return None
    if folder.cover_art != COVER_FILENAME:
        folder.cover_art = COVER_FILENAME
        folder.save(only=[Folder.cover_art])
    return path


def folder_is_shared(folder, album) -> bool:
    """Whether ``folder`` also holds titles of ANOTHER Deezer album than this
    Deezer ``album``: an artist's two editions of one name go to one folder, and
    its single ``cover.jpg`` is only the first one's."""
    if folder is None or album is None or not album.deezer_id:
        return False
    return (
        Track.select()
        .where(
            (Track.folder == folder)
            & (Track.album != album)
            & Track.deezer_id.is_null(False)
        )
        .exists()
    )


def album_cover_file(album, tracks=None) -> str | None:
    """On-disk ``cover.jpg`` path for an archived album, or None if not present.

    Looks the album's tracks up for a folder carrying a cover marker (set by
    ``save_album_cover``) and returns the file only if it really exists.
    ``tracks`` narrows the search to the titles a caller may read. A folder two
    Deezer albums share answers nothing: its picture may be the other's, and
    each has its own in the store or in its files.
    """
    track = (
        (album.tracks if tracks is None else tracks)
        .join(Folder, on=Track.folder)
        .where(Folder.cover_art.is_null(False))
        .first()
    )
    if track is None or folder_is_shared(track.folder, album):
        return None
    path = os.path.join(track.folder.path, track.folder.cover_art)
    return path if os.path.isfile(path) else None


def _parse_gain(raw):
    """Deezer's per-track ReplayGain (``GAIN``) arrives as a string in dB, e.g.
    ``"-8.4"``. Return it as a float, or None when absent/unparseable."""
    if raw in (None, ""):
        return None
    try:
        return float(raw)
    except (TypeError, ValueError):
        return None


# Deezer's ROLE_ID on a track credit. Anything we don't recognise is treated as
# a featured credit rather than dropped — better an extra name than a lost one.
_ROLES = {"0": "Main", "5": "Featured"}


def _credits(t: dict) -> list[tuple[str, str, str]]:
    """``[(deezer artist id, name, role)]`` for a gateway track, in label order.

    The gateway's ``ARTISTS`` is the full credit list — main artist plus any
    features — but it is only present on some calls (album/playlist song lists,
    the track page; NOT the trimmed favourites payload).

    An empty result means "Deezer told us nothing", never "this track has one
    artist" — and that distinction is the whole point: ``_sync_credits`` writes
    nothing on empty, so re-importing a track through favourites can't replace
    a known "A feat. B" with a lonely A. A track with no credit rows reads its
    primary artist instead (``Track.credited_artists``), which is what every
    row imported before this feature existed does.
    """
    raw = t.get("ARTISTS")
    if not isinstance(raw, list) or not raw:
        return []

    def order(entry):
        try:
            return int(entry.get("ARTISTS_SONGS_ORDER") or 0)
        except (TypeError, ValueError):
            return 0

    out, seen = [], set()
    for entry in sorted((e for e in raw if isinstance(e, dict)), key=order):
        aid = str(entry.get("ART_ID") or "")
        name = entry.get("ART_NAME", "") or ""
        if not aid or not name or aid in seen:
            continue  # Deezer repeats an artist that holds two roles
        seen.add(aid)
        out.append((aid, name, _ROLES.get(str(entry.get("ROLE_ID")), "Featured")))
    return out


_FULL_DATE = re.compile(r"^(\d{4})-(\d{2})-(\d{2})$")


def valid_release_date(raw):
    """``"AAAA-MM-JJ"`` when ``raw`` is a real calendar-looking date, else None.

    Deezer sends ``0000-00-00`` for "unknown", and sometimes a month or a day of
    zero; none of those is a date.
    """
    m = _FULL_DATE.match(str(raw or "").strip())
    if not m:
        return None
    y, mo, d = (int(g) for g in m.groups())
    if y < 1 or not 1 <= mo <= 12 or not 1 <= d <= 31:
        return None
    return m.group(0)


def release_date_of(t: dict):
    """The OLDEST valid date among the physical and the digital release.

    A digital reissue of 2015 of an album pressed in 1998 is a record of 1998:
    ``PHYSICAL`` is not always the older of the two, nor always present.
    """
    dates = [
        d
        for d in (
            valid_release_date(t.get("PHYSICAL_RELEASE_DATE")),
            valid_release_date(t.get("DIGITAL_RELEASE_DATE")),
        )
        if d
    ]
    return min(dates) if dates else None


def better_date(current, candidate):
    """The date to keep: only ever an improvement (present, and older)."""
    if not candidate:
        return current
    if not current or candidate < current:
        return candidate
    return current


def normalize_track(t: dict) -> dict:
    """Flatten a gateway track dict (song.getData / playlist / album list)."""
    title = t.get("SNG_TITLE", "")
    version = t.get("VERSION") or ""
    if version and version not in title:
        title = f"{title} {version}".strip()
    release_date = release_date_of(t)
    year = int(release_date[:4]) if release_date else None
    return {
        "release_date": release_date,
        "gain": _parse_gain(t.get("GAIN")),
        "sng_id": str(t.get("SNG_ID")),
        "title": title or "[unknown]",
        "artist": t.get("ART_NAME", "") or "[unknown]",
        "art_id": str(t.get("ART_ID")),
        "credits": _credits(t),
        "album": t.get("ALB_TITLE", "") or "[non-album tracks]",
        "alb_id": str(t.get("ALB_ID")),
        "cover_md5": t.get("ALB_PICTURE", "") or None,
        "duration": int(t.get("DURATION") or 0),
        "number": int(t.get("TRACK_NUMBER") or 0),
        "disc": int(t.get("DISK_NUMBER") or 0),
        "year": year,
    }


def upsert_artist(art_id, name: str, cache=None) -> Artist:
    key = str(art_id)
    if cache is not None and key in cache.artists:
        return cache.artists[key]
    aid = ids.artist_uuid(art_id)
    try:
        artist = Artist[aid]
        if name and artist.name != name:
            artist.name = name
            artist.save(only=[Artist.name])
    except Artist.DoesNotExist:
        artist = create_or_get(
            lambda: Artist.create(id=aid, name=name or "[unknown]", deezer_id=key),
            lambda: Artist.get_or_none(Artist.id == aid),
        )
        sources.attach_entity("artist", "deezer", key, aid)
    if cache is not None:
        cache.artists[key] = artist
    return artist


def _improve_album_date(album: Album, release_date) -> None:
    """Give an album the oldest release date any of its tracks carries."""
    newer = better_date(album.release_date, release_date)
    if newer != album.release_date:
        album.release_date = newer
        album.save(only=[Album.release_date])


def upsert_album(
    alb_id, name: str, artist: Artist, cover_md5, cache=None, release_date=None
) -> Album:
    key = str(alb_id)
    if cache is not None and key in cache.albums:
        album = cache.albums[key]
        _improve_album_date(album, release_date)
        return album
    aid = ids.album_uuid(alb_id)
    try:
        album = Album[aid]
        if cover_md5 and not album.cover_md5:
            album.cover_md5 = cover_md5
            album.save(only=[Album.cover_md5])
        _improve_album_date(album, release_date)
    except Album.DoesNotExist:
        album = create_or_get(
            lambda: Album.create(
                id=aid,
                name=name or "[non-album tracks]",
                artist=artist,
                deezer_id=key,
                cover_md5=cover_md5,
                release_date=release_date,
            ),
            lambda: Album.get_or_none(Album.id == aid),
        )
        sources.attach_entity("album", "deezer", key, aid)
    if cache is not None:
        cache.albums[key] = album
    return album


def _track_path(root: Folder, artist: str, album: str, number: int, title: str, ext: str):
    fname = f"{int(number or 0):02d} - {sanitize(title)}{ext}"
    return os.path.join(root.path, sanitize(artist), sanitize(album), fname)


def published_path(path: str, tid) -> str:
    """``path`` when nothing holds it, else its first free ``(n)`` form: for the
    archive name of a title whose format turned out not to be the one its row
    was named for. The renamed file must land neither on another row's file nor
    on one a person put there."""
    base, ext = os.path.splitext(path)
    candidate = path
    n = 0
    while True:
        row = Track.get_or_none(path=candidate)
        if (row is None or row.id == tid) and not os.path.exists(candidate):
            return candidate
        n += 1
        candidate = f"{base} ({n}){ext}"


def _unique_path(path: str, tid) -> str:
    """Avoid path_hash collisions between distinct Deezer tracks."""
    base, ext = os.path.splitext(path)
    candidate = path
    n = 0
    while True:
        try:
            existing = Track.get(path=candidate)
        except Track.DoesNotExist:
            return candidate
        if existing.id == tid:
            return candidate
        n += 1
        candidate = f"{base} ({n}){ext}"


def upsert_track(t: dict, root: Folder, default_quality: str = "FLAC", cache=None) -> Track:
    """Create or update the neezer Track row for a Deezer track dict."""
    f = normalize_track(t)
    tid = ids.track_uuid(f["sng_id"])
    artist = upsert_artist(f["art_id"], f["artist"], cache=cache)
    album = upsert_album(
        f["alb_id"], f["album"], artist, f["cover_md5"], cache=cache,
        release_date=f["release_date"],
    )
    folder = get_album_folder(root, f["artist"], f["album"], cache=cache)

    try:
        track = Track[tid]
        # Refresh the mutable metadata, and write only the columns whose value
        # actually CHANGED. A plain save() rewrote every column of every row on
        # every sync — measured, re-syncing an unchanged 2000-track playlist
        # issued 2001 UPDATEs — and a full-row write is also a lost update: an
        # archive finishing between the read above and that save had its
        # path/bitrate/last_modification put back to the values read here, and
        # the track read as not archived again.
        fresh = {
            "title": f["title"],
            "artist": artist,
            "album": album,
            "deezer_id": f["sng_id"],
        }
        # A thin listing (no dates, no duration, no position) says nothing
        # about them: a stored value is never blanked by an absent one, as in
        # ``refresh_track_metadata``.
        for name in ("disc", "number", "duration", "year"):
            if f[name]:
                fresh[name] = f[name]
        # Deezer's gain is only the provisional value of a row that has none:
        # ``Track.gain`` is MEASURED from the file (analysis), and a listing
        # that re-upserts the row must not put Deezer's number back over it.
        if f["gain"] is not None and track.gain is None:
            fresh["gain"] = f["gain"]
        newer = better_date(track.release_date, f["release_date"])
        if newer != track.release_date:
            fresh["release_date"] = newer
        _sync_credits(track, f["credits"], artist, cache=cache)
        changed = [
            name
            for name, value in fresh.items()
            if (
                getattr(track, name + "_id") != value.id
                if name in ("artist", "album")
                else getattr(track, name) != value
            )
        ]
        # Assigned whatever changed, so the returned row carries the objects
        # (callers read track.artist without paying a query for it).
        for name, value in fresh.items():
            setattr(track, name, value)
        if changed:
            track.save(only=[Track._meta.fields[name] for name in changed])
        return track
    except Track.DoesNotExist:
        ext = EXT_FOR_FORMAT.get(default_quality, ".flac")
        base_path = _track_path(
            root, f["artist"], f["album"], f["number"], f["title"], ext
        )
        track = None
        last_exc = None
        # Retried: `_unique_path` picks a free path, but between picking it and
        # inserting, a concurrent import can take it. Re-running the search then
        # sees the winner's row and moves on to the next "(n)" suffix.
        for _attempt in range(4):
            path = _unique_path(base_path, tid)
            try:
                with db.atomic():
                    track = Track.create(
                        id=tid,
                        deezer_id=f["sng_id"],
                        disc=f["disc"],
                        number=f["number"],
                        title=f["title"],
                        year=f["year"],
                        release_date=f["release_date"],
                        genre=None,
                        duration=f["duration"],
                        has_art=False,
                        album=album,
                        artist=artist,
                        bitrate=NOMINAL_BITRATE.get(default_quality, 320),
                        gain=f["gain"],
                        path=path,
                        last_modification=0,
                        root_folder=root,
                        folder=folder,
                    )
                break
            except IntegrityError as exc:
                last_exc = exc
                # Someone else inserted this very track meanwhile: use theirs.
                track = Track.get_or_none(Track.id == tid)
                if track is not None:
                    break
                # Otherwise it was the *path* that got taken — loop and pick the
                # next free one.
        if track is None:
            raise last_exc
        sources.attach_new(track, "deezer", f["sng_id"])
        _sync_credits(track, f["credits"], artist, cache=cache)
        return track


def _sync_credits(track, credits, primary, cache=None):
    """Replace this track's credit rows with `credits` (main artist + features).

    Rewritten wholesale rather than merged: a re-sync is the only thing that
    ever changes them, the list is a handful of rows, and diffing would risk
    leaving a stale credit behind after a label corrects one.

    Nothing is written when Deezer gave us no credit list (see ``_credits``) —
    that would otherwise wipe good data from an earlier, richer response with
    the trimmed one from a favourites payload.
    """
    if not credits:
        return
    rows = []
    for position, (art_id, name, role) in enumerate(credits):
        a = upsert_artist(art_id, name, cache=cache)
        rows.append(
            {"track": track.id, "artist": a.id, "role": role, "position": position}
        )
    # The primary artist must always be credited, even if Deezer left them out
    # of ARTISTS — the UI reads this list, and a track with no main artist
    # would render blank.
    if not any(r["artist"] == primary.id for r in rows):
        rows.insert(0, {"track": track.id, "artist": primary.id, "role": "Main", "position": -1})
    # Delete + insert as one unit, and shrug off a lost race: two imports of the
    # same track can interleave their delete and insert, and the loser then
    # collides on the (track, artist) key. The winner wrote the same rows we
    # were about to write, so there is nothing to recover — and a credit list is
    # never worth failing a play over.
    # Nothing to write when the rows are already these: a re-sync of an
    # unchanged library used to DELETE + INSERT the credits of every track.
    have = sorted(
        TrackArtist.select(TrackArtist.artist, TrackArtist.role, TrackArtist.position)
        .where(TrackArtist.track == track.id)
        .tuples()
    )
    if have == sorted((r["artist"], r["role"], r["position"]) for r in rows):
        return
    try:
        with db.atomic():
            TrackArtist.delete().where(TrackArtist.track == track.id).execute()
            TrackArtist.insert_many(rows).execute()
    except IntegrityError:
        pass


# -- podcasts (shows / episodes) -----------------------------------------

_DESC_MAX = 4096


def _trunc(s, limit=_DESC_MAX):
    if s and len(s) > limit:
        return s[:limit]
    return s or None


def podcast_root_path(archive_dir: str) -> str:
    base = os.path.abspath(os.path.expanduser(archive_dir))
    return os.path.join(base, PODCAST_DIR_NAME)


def episode_archive_path(archive_dir, channel_title, publish_date, title) -> str:
    """Deterministic ``<archive>/Podcasts/<Show>/<YYYY-MM-DD - Title>.mp3`` path."""
    datestr = publish_date.strftime("%Y-%m-%d") if publish_date else "0000-00-00"
    fname = f"{datestr} - {sanitize(title)}.mp3"
    return os.path.join(
        podcast_root_path(archive_dir), sanitize(channel_title or "Podcast"), fname
    )


def show_name_is_shared(channel) -> bool:
    """Whether another show's folder has the same name: two different shows with
    one title, whose single ``cover.jpg`` is only the first one's."""
    wanted = sanitize(channel.title or "Podcast").casefold()
    return any(
        sanitize(title or "Podcast").casefold() == wanted
        for (title,) in PodcastChannel.select(PodcastChannel.title)
        .where(PodcastChannel.id != channel.id)
        .tuples()
    )


def save_show_cover(archive_dir: str, channel, data: bytes) -> "str | None":
    """Persist a show's art as ``cover.jpg`` inside its episode folder.

    Same reasoning as album art: once the audio is local, the picture must be
    too, or a show that leaves Deezer keeps its episodes and loses its face.
    Idempotent; returns the path or None.
    """
    if not data or channel is None:
        return None
    folder = os.path.join(
        podcast_root_path(archive_dir), sanitize(channel.title or "Podcast")
    )
    path = os.path.join(folder, COVER_FILENAME)
    try:
        os.makedirs(folder, exist_ok=True)
        if not os.path.isfile(path):
            tmp = f"{path}.part"
            with open(tmp, "wb") as fh:
                fh.write(data)
            os.replace(tmp, path)
    except OSError:
        return None
    return path


def show_cover_file(archive_dir: str, channel, shared=False) -> "str | None":
    """The archived ``cover.jpg`` for a show, if we have one. The picture of a
    folder two shows share is returned only when asked for (``shared``)."""
    if channel is None or not archive_dir:
        return None
    path = os.path.join(
        podcast_root_path(archive_dir),
        sanitize(channel.title or "Podcast"),
        COVER_FILENAME,
    )
    if not os.path.isfile(path) or (not shared and show_name_is_shared(channel)):
        return None
    return path


def normalize_show(data: dict) -> dict:
    """Flatten a gateway ``deezer.pageShow`` ``DATA`` (show) object."""
    return {
        "show_id": str(data.get("SHOW_ID")),
        "title": data.get("SHOW_NAME") or "[unknown podcast]",
        "description": _trunc(data.get("SHOW_DESCRIPTION")),
        "cover_md5": data.get("SHOW_ART_MD5") or None,
    }


def normalize_episode(ep: dict) -> dict:
    """Flatten a gateway show-page episode object."""
    ts = ep.get("EPISODE_PUBLISHED_TS")
    try:
        ts = int(ts)
    except (TypeError, ValueError):
        ts = 0
    return {
        "episode_id": str(ep.get("EPISODE_ID")),
        "title": ep.get("EPISODE_TITLE") or "[untitled episode]",
        "description": _trunc(ep.get("EPISODE_DESCRIPTION")),
        "duration": int(ep.get("DURATION") or 0),
        "stream_url": ep.get("EPISODE_DIRECT_STREAM_URL") or None,
        "image_md5": ep.get("EPISODE_IMAGE_MD5") or ep.get("SHOW_ART_MD5") or None,
        "publish_date": datetime.fromtimestamp(ts) if ts else None,
        "available": bool(ep.get("AVAILABLE", True)),
    }


def show_url(show_id) -> str:
    return f"https://www.deezer.com/show/{show_id}"


def upsert_channel(user, show: dict, url=None) -> PodcastChannel:
    """Create or refresh the PodcastChannel row for a normalized show dict."""
    cid = ids.show_uuid(show["show_id"])
    url = url or show_url(show["show_id"])
    try:
        channel = PodcastChannel[cid]
        channel.title = show["title"]
        channel.description = show["description"]
        channel.cover_art_md5 = show["cover_md5"]
        channel.deezer_id = show["show_id"]
        channel.url = url
        channel.error_message = None
        channel.last_fetched = now_dt()
        # Only what was set here: a whole-row save puts back every column read
        # above over whatever another thread wrote meanwhile.
        channel.save(
            only=[
                PodcastChannel.title,
                PodcastChannel.description,
                PodcastChannel.cover_art_md5,
                PodcastChannel.deezer_id,
                PodcastChannel.url,
                PodcastChannel.error_message,
                PodcastChannel.last_fetched,
            ]
        )
    except PodcastChannel.DoesNotExist:
        channel = create_or_get(
            lambda: PodcastChannel.create(
                id=cid,
                user=user,
                deezer_id=show["show_id"],
                url=url,
                title=show["title"],
                description=show["description"],
                cover_art_md5=show["cover_md5"],
                last_fetched=now_dt(),
            ),
            lambda: PodcastChannel.get_or_none(PodcastChannel.id == cid),
        )
        sources.attach_entity("show", "deezer", show["show_id"], cid)
    return channel


def upsert_episode(channel: PodcastChannel, ep: dict) -> PodcastEpisode:
    """Create or refresh a PodcastEpisode row (metadata only; audio on demand)."""
    eid = ids.episode_uuid(ep["episode_id"])
    try:
        episode = PodcastEpisode[eid]
        # Refresh mutable metadata; keep path/status/bitrate/play_offset: only
        # the columns that CHANGED are written (an archive finishing between
        # the read above and a whole-row save had its path/status put back),
        # and what an entry leaves out (no direct URL, no duration, no date)
        # never blanks what is stored — the episode would stop being playable.
        changed = []
        for name, keep_stored in (
            ("title", False),
            ("description", False),
            ("image_md5", False),
            ("duration", True),
            ("stream_url", True),
            ("publish_date", True),
        ):
            value = ep[name]
            if keep_stored and not value:
                continue
            if getattr(episode, name) != value:
                setattr(episode, name, value)
                changed.append(getattr(PodcastEpisode, name))
        if changed:
            episode.save(only=changed)
        return episode
    except PodcastEpisode.DoesNotExist:
        return create_or_get(
            lambda: PodcastEpisode.create(
                id=eid,
                channel=channel,
                deezer_id=ep["episode_id"],
                title=ep["title"],
                description=ep["description"],
                duration=ep["duration"],
                publish_date=ep["publish_date"],
                stream_url=ep["stream_url"],
                image_md5=ep["image_md5"],
                status="new",
            ),
            lambda: PodcastEpisode.get_or_none(PodcastEpisode.id == eid),
        )


def now_dt():
    from ..db import now

    return now()
