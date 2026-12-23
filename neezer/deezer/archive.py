# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Fetch-and-archive a Deezer track on demand, plus helpers to import metadata.

``ensure_archived`` is the streaming seam: when a Deezer-backed Track has no
file yet, it resolves a playable URL, stream-decrypts the (preferably FLAC)
audio into the track's archive path, tags it, and updates the row. Once on
disk the track behaves like any other local file (transcoding, caching, cover
extraction all work unchanged).
"""

from __future__ import annotations

import logging
import os
import os.path
import re
import shutil
import threading
import time
from pathlib import Path
from uuid import uuid4

from ..cache import CacheMiss
from ..db import Album, Track, PodcastChannel, PodcastEpisode
from ..db import db as _database
from ..livefile import LiveFile
from . import episodefiles, ids, library
from .metadata import meta_from_gw, tag_file
from .provider import EXT_FOR_FORMAT, NOMINAL_BITRATE, DeezerError

logger = logging.getLogger(__name__)

# Audio mimetype for an archived file, by extension (FLAC normally; MP3 when
# Deezer had no lossless source for the track).
_MIME_FOR_EXT = {".flac": "audio/flac", ".mp3": "audio/mpeg"}


def _mime_for_path(path) -> str:
    return _MIME_FOR_EXT.get(os.path.splitext(str(path))[1].lower(), "audio/flac")


def _fixed_ext_path(track: Track, fmt: str) -> str:
    """The archive path's extension was guessed at import time; correct it to
    match the format actually obtained (e.g. FLAC unavailable -> MP3), under a
    name nothing else holds."""
    ext = EXT_FOR_FORMAT.get(fmt, ".mp3")
    base, cur_ext = os.path.splitext(track.path)
    if cur_ext.lower() == ext:
        return track.path
    return library.published_path(base + ext, track.id)


_LINK_RE = re.compile(
    r"(?:deezer\.com|deezer\.page\.link|dzr\.page\.link)/(?:[a-z]{2}/)?"
    r"(track|album|playlist|artist|show|episode)/(\d+)"
)


def parse_deezer_ref(ref: str):
    """Parse a Deezer URL or ``type:id`` / ``type id`` into ``(type, id)``."""
    ref = str(ref).strip()
    m = _LINK_RE.search(ref)
    if m:
        return m.group(1), m.group(2)
    m = re.fullmatch(r"(track|album|playlist|artist|show|episode)[ :/](\d+)", ref)
    if m:
        return m.group(1), m.group(2)
    if ref.isdigit():
        return "track", ref
    raise ValueError(f"unrecognized Deezer reference: {ref!r}")


def _bitrate_for(path: str, fmt: str, duration: int) -> int:
    try:
        size = os.path.getsize(path)
        if duration > 0:
            return max(1, int(size * 8 / duration / 1000))
    except OSError:
        pass
    return NOMINAL_BITRATE.get(fmt, 320)


def ensure_archived(provider, track: Track) -> None:
    """Fetch + decrypt + tag the FLAC for `track` into its archive path.

    Idempotent and serialized per Deezer track id, so concurrent plays and the
    preloader never download the same track twice.
    """
    if not track.deezer_id:
        return
    if os.path.isfile(track.path):
        _stamp_published(provider, track)
        return
    # Somebody is hearing it for the first time right now, and that very
    # download becomes the archive: wait for it instead of fetching the same
    # FLAC again beside it (a heart pressed during a first play did). Before
    # the lock, which that download takes to publish.
    live = _live_lookup(_live_key(provider, track))
    if live is not None and live.running:
        live.wait_done()

    with provider.track_lock(track.deezer_id):
        if os.path.isfile(track.path):
            return

        url, fmt, info, used_id = _resolve_or_flag(provider, track)
        track.path = _fixed_ext_path(track, fmt)

        logger.info("Archiving Deezer track %s (%s) -> %s", track.deezer_id, fmt, track.path)
        # Downloaded and tagged under a name nobody serves, THEN published: see
        # _tag_archive for why the tags may never be written on the real path.
        dest = Path(track.path)
        staged = dest.with_name(f"{dest.name}.{uuid4().hex}.stage.part")
        dest.parent.mkdir(parents=True, exist_ok=True)
        try:
            provider.download_to(url, used_id, staged)
            cover = _tag_archive(provider, staged, info, dest.suffix)
            os.replace(staged, dest)
        finally:
            _safe_unlink(staged)
        _finalize_archive(provider, track, fmt, info, cover)


def _stamp_published(provider, track: Track) -> None:
    """Finish a row whose file was published but whose finalize never ran.

    The file is renamed onto its archive path BEFORE the row is written. A
    database error or a restart in between left ``last_modification`` at 0 for
    good: every later call found the file and returned, so the track played but
    was never counted as archived, never analysed, never a cleanup candidate.
    This needs nothing from Deezer — a file on disk is what archived means —
    and costs one attribute read for every row that was finalised normally.
    """
    if track.last_modification:
        return
    with provider.track_lock(track.deezer_id):
        if not os.path.isfile(track.path):
            return
        fmt = "FLAC" if str(track.path).lower().endswith(".flac") else "MP3_320"
        bitrate = _bitrate_for(track.path, fmt, track.duration or 0)
        stamp = int(time.time())
        # Targeted, and only while the row still says "not archived": a
        # finalize that ran meanwhile (this instance is just stale) wins.
        changed = (
            Track.update(bitrate=bitrate, last_modification=stamp, unavailable=None)
            .where((Track.id == track.id) & (Track.last_modification == 0))
            .execute()
        )
    if not changed:
        return
    logger.info("Finished the archive row of %s (file was already on disk)", track.path)
    try:
        from . import analysis as analysis_mod

        analysis_mod.queue_analysis(track, provider)
    except Exception as exc:  # analysis is never a condition for archiving
        logger.warning("Queueing analysis failed for %s: %s", track.path, exc)


def _resolve_or_flag(provider, track: Track):
    """``provider.resolve`` that records the verdict on the way through.

    EVERY path that fetches audio goes through here — a live stream, the
    background archiver, the download queue, the CLI — so a track Deezer has
    dropped is flagged whoever noticed, not only when someone happened to press
    play on it. Conversely a resolve that succeeds clears a stale verdict.

    Only ``TrackUnavailable`` counts: it is the one error that means "Deezer
    answered, and the answer is that there is nothing to play". Network and
    session failures pass through untouched.
    """
    from .provider import TrackUnavailable

    try:
        resolved = provider.resolve(track.deezer_id)
    except TrackUnavailable:
        logger.info("Deezer has no source for track %s; flagging it", track.deezer_id)
        library.mark_unavailable(track)
        raise
    library.clear_unavailable(track)
    return resolved


def _tag_archive(provider, path, info: dict, suffix: str) -> bytes | None:
    """Tag a downloaded file that is NOT yet at its archive path; returns the cover.

    Tagging rewrites the file in place (mutagen moves the audio along to make
    room for a 1000 px cover), and once a file is at its archive path it is
    being served: ``/api/stream`` and Subsonic's stream send it, the silence
    measurement reads it (and caches its answer for good). Tagged after the
    rename, any of them reading in that window got a file half moved. So the
    file is tagged under its staging name and published complete.
    """
    meta = meta_from_gw(info)
    cover = provider.fetch_cover(meta.get("md5_image"))
    try:
        tag_file(Path(path), meta, cover, suffix)
    except Exception as exc:  # tagging must never break playback
        logger.warning("Tagging failed for %s: %s", path, exc)
    return cover


def _finalize_archive(provider, track: Track, fmt: str, info: dict, cover=None) -> None:
    """Tag the freshly-archived file, and archive everything ELSE about it.

    Archiving the audio is only half the promise. A track is "unavailable" when
    neither Deezer nor the disk has it — so once the audio is on disk, nothing
    about that track may still depend on Deezer being reachable: the tags, the
    cover, the lyrics, the loudness, and the database row all get filled in here,
    from the authoritative ``song.getData`` payload.

    That payload is richer than whatever dict the row was first created from (a
    playlist or album listing carries a subset), so the row is REFRESHED from it
    rather than only having its bitrate stamped.
    """
    # `cover` is what _tag_archive fetched for the tags, before publication.
    if cover:
        # Archive the art on disk too (a cover.jpg sidecar) so it is served
        # locally, exactly like the audio, even if Deezer later drops the album.
        try:
            library.save_album_cover(track.folder, cover)
            if library.folder_is_shared(track.folder, track.album):
                # The folder's one cover.jpg may be the other album's.
                from . import coverstore

                coverstore.save_cover(
                    provider.archive_dir, "album", track.album_id, cover
                )
        except Exception as exc:
            logger.warning("Saving cover sidecar failed for %s: %s", track.path, exc)

    # Refresh the row from the authoritative payload: title/version, credited
    # artists, disc & track number, release date, duration. The row may have
    # been created from a playlist listing, which carries a thinner subset — and
    # once Deezer drops the track, whatever is in the row IS the metadata.
    library.refresh_track_metadata(track, info)

    track.bitrate = _bitrate_for(track.path, fmt, track.duration)
    track.has_art = bool(cover)
    track.last_modification = int(time.time())
    # The audio is now ON DISK, which is the whole point of archiving: from here
    # on this track plays without Deezer, forever, whatever Deezer does with it
    # afterwards. So any earlier "unavailable" verdict is void by construction.
    track.unavailable = None
    # Only what was assigned above (and by refresh_track_metadata): the row may
    # have been read hours ago by a sweep, and a whole-row save wrote its stale
    # play_count / last_play back over what /api/listen recorded meanwhile.
    track.save(only=track.dirty_fields)

    # Measure what the whole track sounds like — its tempo and its style — so
    # the player's animation engine is handed them instead of spending the first
    # fifteen seconds of every play working them out. Queued on its own daemon
    # thread: it has no deadline and must never be why an archive waits.
    try:
        from . import analysis as analysis_mod

        analysis_mod.queue_analysis(track, provider)
    except Exception as exc:  # analysis is never a condition for archiving
        logger.warning("Queueing analysis failed for %s: %s", track.path, exc)

    # And a metadata sidecar, so the archive describes itself: the tags cannot
    # hold Deezer ids or contributor roles, and a database restored from an old
    # backup would otherwise have no way back to them.
    try:
        library.save_track_metadata(track, info)
        library.update_track_facts(track, library.deezer_facts(track, info), "deezer")
    except Exception as exc:
        logger.debug("Saving the metadata sidecar failed for %s: %s", track.path, exc)
    # And who wrote, composed and produced it, in the database: the credits
    # panel and each person's credits page read them there.
    if "SNG_CONTRIBUTORS" in info:
        try:
            from .. import trackcredits

            trackcredits.store(track.id, info["SNG_CONTRIBUTORS"], "deezer")
        except Exception:
            logger.debug("Storing the credits failed for %s", track.path, exc_info=True)

    # MusicBrainz completes what Deezer does not state, later and politely: a
    # queue entry here, never a wait.
    try:
        from ..enrich import queue as enrich_queue

        enrich_queue.queue_track(track.id)
    except Exception:
        logger.debug("Queueing enrichment failed for %s", track.path, exc_info=True)

    # Archive lyrics alongside the audio (a .lrc sidecar + embedded plain text).
    # On the archive hot path we only consult Deezer (already logged in for the
    # audio) — the public LRCLIB gap-fill happens lazily on first view / via the
    # `deezer lyrics` backfill, so bulk archiving never fans out to a second
    # service. Best-effort: a lyrics miss must never break the archive.
    try:
        from . import lyrics as lyrics_mod

        lyrics_mod.ensure_lyrics(provider, track, allow_lrclib=False)
    except Exception as exc:
        logger.debug("Archiving lyrics failed for %s: %s", track.path, exc)


def ensure_episode_archived(provider, episode: PodcastEpisode) -> None:
    """Fetch a podcast episode's MP3 into its archive path (idempotent).

    Same contract as ``ensure_archived`` but for spoken-word episodes: the
    source is an external MP3 (no FLAC, no Blowfish), archived once then served
    locally. Serialized per Deezer episode id. The file gets its name when it is
    published, never over another episode's (``episodefiles``).
    """
    if episode.path and os.path.isfile(episode.path):
        return

    with provider.track_lock(f"ep:{episode.deezer_id}"):
        if _episode_on_disk(provider, episode):
            return

        staged = episodefiles.staging_path(provider.archive_dir, episode)
        episode.status = "downloading"
        episode.save(only=[PodcastEpisode.status])
        logger.info("Archiving Deezer episode %s", episode.deezer_id)
        try:
            url = provider.resolve_episode(episode)
            provider.download_episode_to(url, staged)
            path = episodefiles.publish(provider.archive_dir, episode, staged)
        except Exception:
            episode.status = "error"
            episode.save(only=[PodcastEpisode.status])
            raise
        finally:
            _safe_unlink(staged)

        _finalize_episode(episode, path, provider)


def _episode_on_disk(provider, episode: PodcastEpisode) -> "str | None":
    """The file this episode already has, or None: what its row says now (the
    caller's may be stale), else a file of its own no row was written for.
    Called under the episode's lock."""
    path = episodefiles.current_file(episode)
    if path:
        episode.path = path
        return path
    path = episodefiles.adoptable(provider.archive_dir, episode)
    if path:
        _finalize_episode(episode, path, provider)
    return path


def open_live_episode_stream(provider, episode: PodcastEpisode, on_abort=None):
    """Stream-first playback for a not-yet-archived podcast episode.

    The episode counterpart of ``open_live_stream``, and for podcasts it is not
    an optimisation but the difference between working and not: an hour-long
    show is tens of megabytes, and archiving it in full before sending the first
    byte meant a long episode simply never started. Resolving the URL is a row
    lookup, so this returns almost immediately and the listener hears audio as
    it arrives, while every chunk is teed to the archive.

    Returns ``(mimetype, generator)``. Like the track version, the first live
    play is not seekable (no Content-Length) and a client that disconnects early
    drops the partial and falls back to ``on_abort`` for background archiving.
    """
    url = provider.resolve_episode(episode)
    mimetype = episode.mimetype or "audio/mpeg"

    def generate():
        # Archived in the gap between resolve and first read? Serve from disk:
        # THIS episode's file, never whatever sits under the usual name.
        ready = episodefiles.current_file(episode)
        if not ready and episodefiles.adoptable(provider.archive_dir, episode):
            with provider.track_lock(f"ep:{episode.deezer_id}"):
                ready = _episode_on_disk(provider, episode)
        if ready:
            yield from _read_file(ready)
            return

        tmp = Path(episodefiles.staging_path(provider.archive_dir, episode))
        complete = False
        try:
            tmp.parent.mkdir(parents=True, exist_ok=True)
            with open(tmp, "wb") as fh:
                for chunk in provider.iter_episode(url):
                    fh.write(chunk)
                    yield chunk
            complete = True
        finally:
            try:
                if complete:
                    with provider.track_lock(f"ep:{episode.deezer_id}"):
                        if not episodefiles.current_file(episode):
                            path = episodefiles.publish(
                                provider.archive_dir, episode, tmp
                            )
                            _finalize_episode(episode, path)
                elif on_abort is not None and not episodefiles.current_file(episode):
                    on_abort()
            except Exception:
                logger.warning(
                    "Live episode archive finalize failed for %s",
                    episode.deezer_id,
                    exc_info=True,
                )
            finally:
                _safe_unlink(tmp)

    return mimetype, generate()


def _finalize_episode(episode: PodcastEpisode, path: str, provider=None) -> None:
    """Publish an episode's archive on the row (shared by both fetch paths)."""
    episode.path = path
    episode.bitrate = _bitrate_for(path, "MP3_128", episode.duration)
    episode.status = "completed"
    # Targeted: the row can be hours old (the sweep), and the feed refresh may
    # have rewritten its title, dates or play offset since.
    episode.save(
        only=[PodcastEpisode.path, PodcastEpisode.bitrate, PodcastEpisode.status]
    )
    # A file read, off the play path: the chapters the episode itself carries.
    try:
        from . import chapters

        chapters.ensure(episode)
    except Exception:
        logger.debug("Could not read the chapters of episode %s", episode.deezer_id, exc_info=True)
    # Archive the show's art alongside its audio. Once the episodes are local the
    # picture has to be too, or a show that leaves Deezer keeps its episodes and
    # loses its face. Best-effort, once per show.
    if provider is not None:
        try:
            channel = episode.channel
            from . import coverstore

            root = provider.archive_dir
            if not (
                library.show_cover_file(root, channel)
                or coverstore.local_cover(root, "show", channel.id)
            ):
                md5 = channel.cover_art_md5 or episode.image_md5
                if md5:
                    art = provider.fetch_cover(md5)
                    if art and library.show_name_is_shared(channel):
                        coverstore.save_cover(root, "show", channel.id, art)
                    elif art:
                        library.save_show_cover(root, channel, art)
        except Exception as exc:
            logger.debug("Could not archive show art: %s", exc)
    # A new episode of a show marked auto_transcribe joins the queue. This is a
    # row write and a wake-up, never the engine: a transcription error must not
    # fail the archive, and archiving must not wait for one.
    try:
        from ..transcribe import auto_enqueue

        auto_enqueue(episode)
    except Exception:
        logger.debug(
            "Could not queue the transcript of episode %s",
            episode.deezer_id,
            exc_info=True,
        )


def find_local_episode(episode_id) -> PodcastEpisode | None:
    """The already-imported PodcastEpisode for a Deezer episode id, or None."""
    try:
        return PodcastEpisode[ids.episode_uuid(episode_id)]
    except PodcastEpisode.DoesNotExist:
        return None


def import_show(provider, user, show_id, episode_limit=None) -> PodcastChannel:
    """Import a Deezer show + its episodes (metadata only) as rows.

    ``episode_limit`` caps how many recent episodes to import (None = all).
    """
    page = provider.get_show_page(show_id, nb=episode_limit or 200)
    channel = library.upsert_channel(user, library.normalize_show(page["DATA"]))
    if episode_limit:
        raw_eps = page.get("EPISODES", {}).get("data", [])[:episode_limit]
    else:
        raw_eps = provider.get_show_episodes(show_id)
    for raw in raw_eps:
        library.upsert_episode(channel, library.normalize_episode(raw))
    return channel


#: How long an abandoned download keeps going, at full speed, so a seek reload of
#: the SAME track can join it instead of starting over. The player's chase reads
#: `/ready` at ~600 ms and then every second, so 1 s covers the reload; after
#: that nobody is coming back and the producer stops at its next chunk.
LIVE_REUSE_SECONDS = 1.0

LIVE_PUBLISH_WAIT = 5.0

LIVE_STALL_SECONDS = 130.0

_LIVE_CHUNK = 65536

_live_lock = threading.Lock()

_live_downloads: dict = {}


def _live_key(provider, track) -> tuple:
    """One live download per (archive, track): a seek reload joins the running one."""
    return (
        str(getattr(provider, "archive_dir", None) or ""),
        str(getattr(track, "deezer_id", None) or track.path),
    )


def _live_lookup(key):
    with _live_lock:
        live = _live_downloads.get(key)
    if live is None:
        return None
    if live.stopping or (live.finished and not live.published):
        with _live_lock:
            if _live_downloads.get(key) is live:
                del _live_downloads[key]
        return None
    return live


def _live_register(key, live):
    """``live``, or the download that was already running for that key."""
    with _live_lock:
        running = _live_downloads.get(key)
        if running is not None and (running.running or running.published):
            return running
        _live_downloads[key] = live
        return live


def _live_release(key, live) -> None:
    with _live_lock:
        if _live_downloads.get(key) is live:
            del _live_downloads[key]


def _read_file(path):
    with open(path, "rb") as fh:
        yield from iter(lambda: fh.read(_LIVE_CHUNK), b"")


class _LiveArchive(LiveFile):
    """One track's live download, independent of who is reading it.

    ``open_live_stream`` used to write the fetched bytes to disk and yield them
    from the same generator: the yield blocks on the client's socket, so a
    browser that had buffered enough stopped reading and the download stopped
    with it — the archive stayed a ``.part`` and ``/ready`` said ``streaming``
    for as long as the tab held the response. A seek then waited for a download
    paced by playback, sometimes minutes.

    Here the producer is a thread of its own. It writes the decrypted bytes to
    a ``.part`` at link speed whatever the listener does, then tags a COPY and
    renames it onto the archive path (readers keep reading the raw file and
    never see a half-tagged one), and finalises the row. Readers tail that
    ``.part``, each from the byte it needs. When the last reader leaves the
    download keeps going for ``LIVE_REUSE_SECONDS`` so a seek reload of the same
    track joins it instead of downloading it again; after that it stops at its
    next chunk and hands what is left to ``on_abort`` (the background queue, at
    BULK: the person already moved on).

    That stop, the tags and the row are what it adds to a ``livefile.LiveFile``,
    which is how any other caller hears it (``DeezerAdapter.first_play``).
    """

    Cut = DeezerError

    def __init__(self, provider, track, url, fmt, info, used_id, on_abort):
        super().__init__()
        self.provider = provider
        self.track = track
        self.url = url
        self.quality = fmt
        self.abr = NOMINAL_BITRATE.get(fmt, 0)
        self.info = info
        self.used_id = used_id
        self.on_abort = on_abort
        self.dest = Path(track.path)
        self.mimetype = _mime_for_path(self.dest)
        self.fmt = self.dest.suffix.lstrip(".").lower()
        self.tmp = self.part = self.dest.with_name(f"{self.dest.name}.{uuid4().hex}.part")
        self.published = False
        self._key = _live_key(provider, track)
        self.tailable = True
        self._started = False
        self._stopping = False
        self._thread = None
        self._readers = 0
        self._abandoned_at = None
        self._decayed = False
        self._abort_called = False
        self._tmp_unlinked = False

    @property
    def running(self) -> bool:
        with self.cond:
            return self._started and not self.done and not self._stopping

    @property
    def stopping(self) -> bool:
        with self.cond:
            return self._stopping

    @property
    def finished(self) -> bool:
        with self.cond:
            return self.done

    def wait_done(self) -> None:
        """Until this download ends, published or not. It always does: it stops
        ``LIVE_REUSE_SECONDS`` after its last listener left, and a source that
        goes silent runs into the read timeout."""
        with self.cond:
            while self._started and not self.done:
                self.cond.wait(1.0)

    def listen(self):
        """A response body: what this track sounds like, from its first byte."""
        return self._read()

    # -- as any LiveFile ----------------------------------------------------------

    def wait_start(self, timeout=None, tail=True) -> str:
        if not self.dest.is_file():
            self._start()
        elif not self.running:
            return "done"
        state = super().wait_start(timeout, tail)
        if state == "done" and not self.dest.is_file():
            with self.cond:
                self.error = self.error or DeezerError(
                    f"the live stream of {self.track.deezer_id} ended"
                )
            return "failed"
        return state

    def open_tail(self):
        """A reader that is counted: the last one leaving is what stops the rest."""
        return self.listen()

    def tail(self, fh, stall=None):  # noqa: ARG002 - its own patience, below
        yield from fh

    def _read(self):
        self._enter()
        try:
            if self.dest.is_file():
                yield from _read_file(self.dest)
                return
            self._start()
            # A download that is stopping (nobody listened for
            # LIVE_REUSE_SECONDS) will never write the rest of the file: a
            # listener that joins it now must be told so. Tailing the partial
            # and ending normally made a short stream look like a whole track.
            self._raise_if_cut()
            with self.cond:
                downloading = self.total is None and not self.done
            if not downloading:
                self._wait_published(LIVE_PUBLISH_WAIT)
                if self.dest.is_file():
                    yield from _read_file(self.dest)
                    return
                with self.cond:
                    done = self.done
                    error = self.error
                if done:
                    raise error or DeezerError(
                        f"the live stream of {self.track.deezer_id} ended"
                    )
            try:
                fh = open(self.tmp, "rb", buffering=0)  # noqa: SIM115 - the tail closes it
            except FileNotFoundError:
                if self.dest.is_file():
                    yield from _read_file(self.dest)
                    return
                raise DeezerError(
                    f"the live stream of {self.track.deezer_id} is gone"
                ) from None
            try:
                yield from super().tail(fh, LIVE_STALL_SECONDS)
            except DeezerError as cut:
                raise (self.error or cut) from None
            # Heard to the end, tagged and in its place: the next play, asked
            # when this one ends, is served from the disk.
            with self.cond:
                while not self.done:
                    self.cond.wait(0.5)
        finally:
            self._leave()

    def _raise_if_cut(self):
        """Refuse to pass a stopped download off as the whole track."""
        with self.cond:
            cut = self._stopping and self.total is None
        if cut and not self.dest.is_file():
            raise DeezerError(
                f"the live stream of {self.track.deezer_id} was stopped"
            )

    def _enter(self):
        with self.cond:
            self._readers += 1
            self._abandoned_at = None

    def _leave(self):
        with self.cond:
            self._readers -= 1
            idle = self._readers <= 0
            done = self.done
            if idle and not done:
                self._abandoned_at = time.monotonic()
        if idle and done:
            self._unlink_tmp()

    def _start(self):
        with self.cond:
            if self._started:
                return
            # Created BEFORE the download is marked started, under the lock: a
            # second listener arriving in between skipped this and found no
            # file to tail ("the live stream is gone").
            self.dest.parent.mkdir(parents=True, exist_ok=True)
            open(self.tmp, "wb").close()
            self._started = True
        self._thread = threading.Thread(
            target=self._produce, name="live-archive", daemon=True
        )
        self._thread.start()

    def _stop_wanted(self) -> bool:
        """True once nobody has listened for ``LIVE_REUSE_SECONDS``.

        The last listener leaving is usually a SKIP, and the next track must get
        the link — but a seek reload of the same track can land a moment later
        (the player asks at ~600 ms, then every second). So an abandoned
        producer keeps full speed for ``LIVE_REUSE_SECONDS`` (enough for a reload
        to join and clear it), then stops at its next chunk: the rest of the
        file goes to the background queue at BULK (see ``_abort``). An orphan
        must never keep taking the link from the track the person moved on to.
        """
        # Decided and recorded in ONE critical section: a listener that enters
        # after the decision sees ``_stopping`` (and is refused), one that
        # entered before it cancels the decision. Split in two, a reload could
        # slip in between and tail a download that was about to stop.
        with self.cond:
            abandoned = self._abandoned_at
            if self._readers > 0 or abandoned is None:
                return False
            if (time.monotonic() - abandoned) <= LIVE_REUSE_SECONDS:
                return False
            self._stopping = True
            return True

    def _wait_published(self, timeout: float) -> None:
        """Wait (bounded) for a download that is finished to be published."""
        deadline = time.monotonic() + timeout
        with self.cond:
            while not (self.published or self.done):
                left = deadline - time.monotonic()
                if left <= 0:
                    return
                self.cond.wait(min(left, 0.25))

    def _decay(self):
        if self._decayed:
            return
        self._decayed = True
        try:
            from . import workload

            workload.renice()
        except Exception:
            logger.debug("Could not deprioritise the orphan download", exc_info=True)

    def _produce(self):
        try:
            _database.connect(reuse_if_open=True)
        except Exception:
            logger.debug("Download thread could not open the database", exc_info=True)
        stopped = False
        try:
            self.dest.parent.mkdir(parents=True, exist_ok=True)
            stream = self.provider.iter_decrypted(self.url, self.used_id)
            closer = getattr(stream, "close", None)
            try:
                with open(self.tmp, "wb") as fh:
                    for chunk in stream:
                        fh.write(chunk)
                        fh.flush()
                        with self.cond:
                            self.downloaded += len(chunk)
                            if self.first_byte_at is None:
                                self.first_byte_at = time.monotonic()
                            self.cond.notify_all()
                        if self._stop_wanted():
                            stopped = True
                            self._decay()
                            break
            finally:
                if closer is not None:
                    closer()
            with self.cond:
                if not stopped:
                    self.total = self.downloaded
                self.cond.notify_all()
            if not stopped:
                self._publish()
        except Exception as exc:
            with self.cond:
                self.error = exc
            logger.warning("Live download of %s failed: %s", self.track.deezer_id, exc)
        finally:
            if not self.published and not self.dest.is_file():
                self._abort()
            # ``idle`` is read in the section that sets ``_done``: sampled
            # before ``_abort`` (a queue write), a last listener leaving in
            # between saw "not done" and this thread saw "not idle", and the
            # ``.part`` stayed on disk for good.
            with self.cond:
                self.done = True
                idle = self._readers <= 0
                self.cond.notify_all()
            _live_release(self._key, self)
            try:
                _database.close()
            except Exception:  # nosec B110 - the download's outcome is already recorded; a close that fails says nothing
                pass
            if idle:
                self._unlink_tmp()

    def _abort(self):
        if self._abort_called or self.on_abort is None:
            return
        self._abort_called = True
        try:
            self.on_abort()
        except Exception:
            logger.debug("Live archive on_abort failed", exc_info=True)

    def _publish(self):
        stage = self.dest.with_name(f"{self.dest.name}.{uuid4().hex}.stage.part")
        cover = None
        try:
            with self.provider.track_lock(self.track.deezer_id):
                if self.dest.is_file():
                    return
                shutil.copyfile(self.tmp, stage)
                cover = _tag_archive(self.provider, stage, self.info, self.dest.suffix)
                os.replace(stage, self.dest)
                with self.cond:
                    self.published = True
                    self.cond.notify_all()
                _finalize_archive(self.provider, self.track, self.quality, self.info, cover)
        except Exception:
            logger.warning(
                "Live archive finalize failed for %s",
                self.track.deezer_id,
                exc_info=True,
            )
        finally:
            _safe_unlink(stage)

    def _unlink_tmp(self):
        with self.cond:
            if self._tmp_unlinked:
                return
            self._tmp_unlinked = True
        _safe_unlink(self.tmp)


def open_live_stream(provider, track: Track, on_abort=None):
    """Stream-first playback for a cold (not-yet-archived) track.

    Resolves the source synchronously (fast — just URL/token calls), then returns
    ``(mimetype, generator)``. The download itself runs on its own thread and is
    shared by every listener of that track: the generator tails the growing
    ``.part`` and never paces the fetch, so the archive completes in download
    time whatever the client does (see ``_LiveArchive``). On completion the file
    is tagged and published atomically, so the very next play is served from
    disk — seekable, transcodable.

    The generator still hands its first block to the caller's first ``next()``,
    so a source that refuses (no stream, not audio, empty) is that route's 502
    rather than a response dying half-sent. A listener that leaves does not stop
    the download at once: it runs ``LIVE_REUSE_SECONDS`` more so a seek reload of
    the same track reuses it, and only then stops at its next chunk and calls
    ``on_abort`` (the background queue takes the rest, at BULK).
    """
    live = live_archive(provider, track, on_abort)
    if live is None:
        return _mime_for_path(track.path), _read_file(track.path)
    return live.mimetype, live.listen()


def live_archive(provider, track: Track, on_abort=None):
    """The live download of ``track``: the running one, or one resolved now that
    starts with its first listener. None when the file is already there."""
    key = _live_key(provider, track)
    existing = _live_lookup(key)
    if existing is not None:
        return existing
    if os.path.isfile(track.path):
        return None
    url, fmt, info, used_id = _resolve_or_flag(provider, track)
    track.path = _fixed_ext_path(track, fmt)
    return _live_register(
        key, _LiveArchive(provider, track, url, fmt, info, used_id, on_abort)
    )


def _safe_unlink(path) -> None:
    try:
        Path(path).unlink()
    except OSError:
        pass


# -- metadata import (Deezer -> neezer rows) --------------------------


def find_local_track(sng_id) -> Track | None:
    """The already-imported Track for a Deezer id, looked up in the DB with no
    network call. Returns None if it was never imported.

    Track ids are a deterministic uuid5 of the Deezer id, so this is a direct
    primary-key lookup — it lets streaming serve archived audio even when Deezer
    is unreachable.
    """
    try:
        return Track[ids.track_uuid(sng_id)]
    except Track.DoesNotExist:
        return None


def import_track(provider, sng_id) -> Track:
    root = library.get_root_folder(provider.archive_dir)
    info = provider.get_track_info(sng_id)
    return library.upsert_track(info, root, provider.default_quality)


def import_album(provider, alb_id) -> list[Track]:
    root = library.get_root_folder(provider.archive_dir)
    tracks = provider.get_album_tracks(alb_id)
    return [library.upsert_track(t, root, provider.default_quality) for t in tracks]


def import_playlist_tracks(provider, playlist_id) -> list[Track]:
    """Import every track of a Deezer playlist (rows only, no ordering)."""
    root = library.get_root_folder(provider.archive_dir)
    tracks = provider.get_playlist_tracks(playlist_id)
    return [library.upsert_track(t, root, provider.default_quality) for t in tracks]


# -- cover art fallback for not-yet-archived Deezer entities -------------


#: How long "this album has no picture", once Deezer has ANSWERED it, is taken
#: as the answer: every paint of its card asked again. Never kept for a failure.
NO_ART_TTL = 3600.0
_no_art: dict = {}


def said_no_art(album_id) -> bool:
    until = _no_art.get(str(album_id))
    return until is not None and time.monotonic() < until


def remember_no_art(album_id) -> None:
    if len(_no_art) >= 4096:
        _no_art.clear()
    _no_art[str(album_id)] = time.monotonic() + NO_ART_TTL


def cover_md5(album, provider):
    """The album's art hash, repaired from the provider when the row has none.

    An album imported from an answer that carried no ``ALB_PICTURE`` — a row
    older than the column, a payload the gateway trimmed — had no way back to
    its sleeve: every cover request answered 404, on every client, for the life
    of the row, while the album itself was perfectly fine. One provider call,
    written once, is what makes those sleeves load again.

    A failed call is NOT a verdict about the album: the row is left exactly as
    it was and the next request asks again. An ANSWER without a picture is taken
    as such for ``NO_ART_TTL``: nothing cached it, so every paint asked again.
    """
    md5 = str(album.cover_md5 or "").strip()
    if md5 and set(md5) != {"0"}:
        return md5
    if not album.deezer_id:
        return None
    get_album = getattr(provider, "get_album", None)
    if get_album is None or said_no_art(album.id):
        return None
    try:
        page = get_album(album.deezer_id) or {}
    except Exception:  # a provider failure says nothing about this album
        logger.debug("Album art lookup failed", exc_info=True)
        return None
    page = page if isinstance(page, dict) else {}
    found = str(page.get("ALB_PICTURE") or "").strip()
    if not found or set(found) == {"0"}:
        if page:
            remember_no_art(album.id)
        return None
    album.cover_md5 = found
    album.save(only=[Album.cover_md5])
    return found


def deezer_cover_path(provider, cache, eid: str, archive_dir: str | None = None):
    """The cover path for a Deezer entity id: the archive store, else fetch once.

    Resolves the id to an Album/Track (cover via md5 CDN), or an Artist/Playlist
    /Show (image via Deezer's public image endpoint). Ids are type-namespaced
    uuid5, so only one lookup matches; a numeric track id resolves to its album.

    What this server already holds is read from the ARCHIVE, not from the cache:
    a prune or a restart must not cost the sleeve its bytes. The order is a rule:
    the archived ``cover.jpg`` (album, show) → the store (``Covers/<kind>/``) →
    the legacy cache entry, promoted into the store on the way out → and only
    then the provider, whose answer is stored before it is returned.
    ``provider`` may be None (Deezer switched off): art already on disk is still
    served, at full speed — an outage or a disabled proxy is never a reason to
    blank a sleeve the server holds. ``archive_dir`` lets the caller name the
    store when there is no provider object to ask.
    """
    from . import coverstore

    found = coverstore.target(eid)
    if found is None:
        return None
    kind, key, row = found
    archive_dir = archive_dir or getattr(provider, "archive_dir", None)

    if kind == "album":
        # Prefer the archived cover.jpg sidecar (served straight from disk, no
        # Deezer call) and only fall back to the store, then to Deezer.
        # Nobody is named here: the folder of a private upload is not looked at.
        local = library.album_cover_file(row, Track.visible(row.tracks, None))
        if local:
            return local
    elif kind == "show":
        # Archived art first: a show Deezer has dropped keeps its face, exactly
        # like an album keeps its cover.jpg.
        channel = getattr(row, "channel", row)
        local = library.show_cover_file(archive_dir, channel)
        if local:
            return local

    stored = coverstore.local_cover(archive_dir, kind, key)
    if stored:
        return stored

    # Entries written before the store existed. Promoting on the way out means
    # an upgraded server fills the store as its shelves are painted, without
    # waiting for the background pass — and without a provider call.
    cached = f"{eid}-deezer-cover"
    try:
        if cache.has(cached):
            promoted = coverstore.save_cover(archive_dir, kind, key, cache.get_value(cached))
            return promoted or cache.get(cached)
    except CacheMiss:  # pruned between the two calls: fetch it again
        pass

    if provider is None:  # nothing stored, nothing cached, nobody to ask
        if kind == "show":  # an episode without its own picture has its show's
            channel = getattr(row, "channel", row)
            return coverstore.local_cover(
                archive_dir, kind, channel.id
            ) or library.show_cover_file(archive_dir, channel, shared=True)
        return None
    data = coverstore.fetch_for(provider, kind, row, eid)
    if not data:
        return None
    return coverstore.save_cover(archive_dir, kind, key, data) or cache.set(cached, data)
