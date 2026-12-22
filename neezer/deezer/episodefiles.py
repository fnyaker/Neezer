# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Which file on disk belongs to which podcast episode.

The archive name of an episode is made of its show, its day and its title, and
those three are not an identity: a daily show publishes twice under one title,
two shows share a name, two titles differ by a character no file name can hold
or by case alone on a case-insensitive disk. The second one used to be renamed
over the first, whose row then played the other's audio for good.

So a download is staged under a name nobody serves, and its real name is chosen
when it is PUBLISHED, under one lock: the usual name when it is free, the same
name with the episode's id otherwise. A name is taken when another row claims it
or when anything is there, and it is reserved by creating it exclusively, which
the filesystem itself answers for (case, Unicode form, another process).

Existing archives keep the paths they have. ``heal_shared_files`` parts the rows
an older version left on one file; it deletes no file.
"""

from __future__ import annotations

import logging
import os
import os.path
import threading
import unicodedata
from uuid import uuid4

from ..db import (
    PodcastChapter,
    PodcastChapterScan,
    PodcastEpisode,
    close_connection,
    open_connection,
)
from . import library

logger = logging.getLogger(__name__)

#: One gunicorn worker serves the app, so one lock orders every publication; the
#: exclusive creation covers what runs elsewhere (the CLI).
_publish_lock = threading.Lock()

#: How far a file's measured length may be from the row's and still be its own.
SAME_DURATION_S = 2


def _base_path(archive_dir, episode) -> str:
    return library.episode_archive_path(
        archive_dir, episode.channel.title, episode.publish_date, episode.title
    )


def _own_stem(base, episode) -> str:
    return f"{os.path.splitext(base)[0]} [{library.sanitize(str(episode.deezer_id or episode.id))}]"


def _fold(path) -> str:
    return unicodedata.normalize("NFC", str(path)).casefold()


def _claimed(path, episode) -> bool:
    """Whether another episode's row holds ``path``."""
    return (
        PodcastEpisode.select()
        .where((PodcastEpisode.path == path) & (PodcastEpisode.id != episode.id))
        .exists()
    )


def _has_twin(archive_dir, episode, base) -> bool:
    """Whether another episode would have been given the same file name."""
    query = PodcastEpisode.select().where(PodcastEpisode.id != episode.id)
    if episode.publish_date is None:
        query = query.where(PodcastEpisode.publish_date.is_null(True))
    else:
        day = episode.publish_date.replace(hour=0, minute=0, second=0, microsecond=0)
        query = query.where(
            PodcastEpisode.publish_date.between(
                day, day.replace(hour=23, minute=59, second=59, microsecond=999999)
            )
        )
    wanted = _fold(base)
    return any(_fold(_base_path(archive_dir, other)) == wanted for other in query)


def current_file(episode) -> "str | None":
    """The episode's file as its row says NOW: ``episode`` may have been read
    before another fetch of the same episode finished."""
    if episode.path and os.path.isfile(episode.path):
        return episode.path
    row = (
        PodcastEpisode.select(PodcastEpisode.path)
        .where(PodcastEpisode.id == episode.id)
        .tuples()
        .first()
    )
    path = row[0] if row else None
    return path if path and os.path.isfile(path) else None


def adoptable(archive_dir, episode) -> "str | None":
    """A file already on disk that is this episode's with no row saying so (a
    restart between the rename and the row, a restored database), or None.

    The name carrying the id can only be ours. The usual name is ours when no
    other episode, archived or not, has the same one: otherwise it is left
    alone, and the episode is fetched again under its own name."""
    base = _base_path(archive_dir, episode)

    def usable(path):
        try:
            return os.path.isfile(path) and os.path.getsize(path) > 0
        except OSError:
            return False

    own = _own_stem(base, episode) + ".mp3"
    if usable(own) and not _claimed(own, episode):
        return own
    if usable(base) and not _claimed(base, episode) and not _has_twin(archive_dir, episode, base):
        return base
    return None


def staging_path(archive_dir, episode) -> str:
    """Where a download is written before it has a name: same folder (the
    rename must stay on one filesystem), hidden from every scan."""
    folder = os.path.dirname(_base_path(archive_dir, episode))
    return os.path.join(folder, f".{uuid4().hex}.stage.part")


def _candidates(base, episode):
    yield base
    stem = _own_stem(base, episode)
    yield stem + ".mp3"
    n = 0
    while True:
        n += 1
        yield f"{stem} ({n}).mp3"


def publish(archive_dir, episode, staged) -> str:
    """Give ``staged`` its archive name and the row its path; returns the path.

    Never over anything: when another fetch of this episode won meanwhile, its
    file is kept and ``staged`` dropped."""
    with _publish_lock:
        existing = current_file(episode)
        if existing:
            os.unlink(staged)
            episode.path = existing
            return existing
        for path in _candidates(_base_path(archive_dir, episode), episode):
            if _claimed(path, episode):
                continue
            try:
                os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o644))
            except FileExistsError:
                continue
            try:
                os.replace(staged, path)
            except BaseException:
                os.unlink(path)  # our own empty reservation
                raise
            break
        episode.path = path
        # Claimed before the lock is given back.
        episode.save(only=[PodcastEpisode.path])
        return path


# -- archives written before names were unique ---------------------------------


def _measured_duration(path) -> "float | None":
    try:
        import mutagen

        info = getattr(mutagen.File(path), "info", None)
        return float(info.length) if info is not None and info.length else None
    except Exception:
        logger.debug("Could not measure %s", path, exc_info=True)
        return None


def _owner_of(path, rows):
    """The one row the file belongs to, or None when nothing tells.

    The audio on disk is the LAST one fetched, and finalising it wrote the
    bitrate computed from that very file (its size over the row's duration): the
    row whose stored bitrate still gives the file's size is the owner. When that
    does not single one out, the file's measured length does. Two rows that
    agree on both are most likely one recording published twice."""
    from .archive import _bitrate_for

    timed = [row for row in rows if (row.duration or 0) > 0]
    same = [r for r in timed if r.bitrate == _bitrate_for(path, "MP3_128", r.duration)]
    if len(same) == 1:
        return same[0]
    measured = _measured_duration(path)
    if measured is None:
        return None
    near = [r for r in (same or timed) if abs(r.duration - measured) <= SAME_DURATION_S]
    return near[0] if len(near) == 1 else None


def _shared_files():
    """``[(path, [episodes])]`` for every file more than one row holds. Paths
    differing by case are one file only where the disk says so."""
    groups = {}
    for eid, path in (
        PodcastEpisode.select(PodcastEpisode.id, PodcastEpisode.path)
        .where(PodcastEpisode.path.is_null(False))
        .tuples()
    ):
        groups.setdefault(_fold(path), []).append((eid, path))
    for members in groups.values():
        if len(members) < 2:
            continue
        files = {}
        for eid, path in members:
            try:
                st = os.stat(path)
            except OSError:
                continue  # not on disk: fetched again under a name of its own
            files.setdefault((st.st_dev, st.st_ino), []).append((eid, path))
        for same in files.values():
            if len(same) > 1:
                yield same[0][1], [PodcastEpisode[eid] for eid, _path in same]


def heal_shared_files(cache=None) -> dict:
    """Part the episodes that hold one file: the owner keeps it, the others go
    back to "not archived" and are fetched again. No file is deleted."""
    out = {"healed": 0, "unknown": 0}
    for path, rows in list(_shared_files()):
        owner = _owner_of(path, rows)
        if owner is None:
            out["unknown"] += 1
            logger.warning(
                "Podcast file %s is held by %d episodes and nothing tells whose it is: left as is",
                path, len(rows),
            )
            continue
        for row in rows:
            if row.id == owner.id:
                continue
            changed = (
                PodcastEpisode.update(path=None, bitrate=None, status="new")
                .where((PodcastEpisode.id == row.id) & (PodcastEpisode.path == row.path))
                .execute()
            )
            if not changed:
                continue
            # What was derived from the other episode's audio.
            PodcastChapter.delete().where(PodcastChapter.episode == row.id).execute()
            PodcastChapterScan.delete().where(PodcastChapterScan.episode == row.id).execute()
            if cache is not None:
                cache.discard((f"episode-{row.id}-", f"{row.id}-"))
            out["healed"] += 1
            logger.info(
                "Podcast episode %s held the audio of %s: it will be fetched again",
                row.deezer_id, owner.deezer_id,
            )
    return out


def start_healing(app) -> threading.Thread:
    """One background pass per start: a single query when there is nothing to do."""

    def run():
        from . import workload

        workload.renice()
        with app.app_context():
            try:
                open_connection(reuse=True)
                workload.quiet_wait(30.0)
                heal_shared_files(app.transcode_cache)
            except Exception:
                logger.warning("Could not check the podcast archive", exc_info=True)
            finally:
                close_connection()

    thread = threading.Thread(target=run, name="episode-files", daemon=True)
    thread.start()
    return thread
