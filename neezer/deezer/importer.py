# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Import Deezer library + recommendations into neezer rows (Deezer -> Subsonic).

Everything is materialized as regular DB rows so the existing Subsonic
endpoints expose it unchanged:
  * Deezer playlists  -> neezer Playlist + PlaylistTrack
  * (the account's favourites are imported by neezer/libraryimport.py,
    which remembers what it took so a star removed here never comes back)
  * New releases/Flow -> synthetic "Deezer · ..." playlists

Writes go straight to the DB (not through the REST endpoints), so importing
never echoes back to Deezer through the Phase 3 push hooks.
"""

from __future__ import annotations

import logging
import os.path
from datetime import timedelta
from uuid import uuid4, uuid5

from peewee import fn

from ..db import (
    Playlist,
    PlaylistMember,
    PlaylistTrack,
    PodcastChannel,
    Track,
    User,
    now,
    write_atomic,
)
from ..loggable import loggable
from ..playlist_access import bump_version
from . import ids, library

logger = logging.getLogger(__name__)

# How many track ids to resolve per gateway call when fetching favorites.
_FAV_CHUNK = 200

# How long a "this show is gone from Deezer" verdict stands before the sync
# re-tests it. Shows come back (a licensing gap, a feed migration), so the
# channel is kept local in the meantime rather than condemned.
GONE_RECHECK = timedelta(days=7)


class DeezerImporter:
    def __init__(self, provider, sync_user_name: str, progress=None):
        self.provider = provider
        self.user = User.get(name=sync_user_name)  # raises User.DoesNotExist
        self.root = library.get_root_folder(provider.archive_dir)
        # Optional callback(str) for human-facing progress (e.g. click.echo).
        self._progress = progress or (lambda *_a: None)
        # Shared across the whole run so artists/albums/folders are looked up once.
        self.cache = library.ImportCache()

    # -- helpers ---------------------------------------------------------

    def _upsert_tracks(self, raw_tracks) -> list[Track]:
        out = []
        for t in raw_tracks:
            if not t or not t.get("SNG_ID") or str(t.get("SNG_ID")) == "0":
                continue
            out.append(
                library.upsert_track(
                    t, self.root, self.provider.default_quality, cache=self.cache
                )
            )
        return out

    def _own_playlist_id(self, local_id):
        """The id this import writes under: another account's playlist is never
        merged into, adopted or deleted. The second importer of one Deezer
        playlist gets a per-account id (the same rule as ``libraryimport``)."""
        existing = Playlist.get_or_none(Playlist.id == local_id)
        if existing is None or existing.user_id == self.user.id:
            return local_id
        derived = uuid5(local_id, str(self.user.id))
        existing = Playlist.get_or_none(Playlist.id == derived)
        if existing is None or existing.user_id == self.user.id:
            return derived
        return uuid4()

    def _materialize_playlist(
        self, local_id, name, deezer_id, raw_tracks, comment=None, merge=False
    ):
        """Create/refresh a neezer Playlist mirroring an ordered track list.

        Done in a single transaction with a bulk PlaylistTrack insert, so a
        thousand-track playlist is one commit instead of thousands of fsyncs.

        ``merge`` keeps an existing local playlist as it is (name, comment and
        every track in place) and only appends the tracks it does not hold yet:
        once the account is imported, the local playlist is the one that counts.

        The playlist is always the importing account's: its ``owner`` member row
        is written with the playlist, so the list and the collaborators sheet
        agree from the first sync, and a foreign row under the same id is left
        untouched.
        """
        local_id = self._own_playlist_id(local_id)
        dz = str(deezer_id) if deezer_id else None
        with write_atomic():
            if merge:
                existing = Playlist.get_or_none(Playlist.id == local_id)
                if existing is not None:
                    return self._merge_playlist(existing, raw_tracks)
            # Collapse split-brain duplicates: stray rows of THIS account pointing
            # at the same Deezer playlist under a different (e.g. client-generated)
            # id, from before client-created playlists adopted the canonical uuid5
            # id. Another account's row is never this account's to delete.
            if dz:
                for stray in Playlist.select().where(
                    (Playlist.deezer_id == dz)
                    & (Playlist.id != local_id)
                    & (Playlist.user == self.user.id)
                ):
                    stray.delete_instance(recursive=True)

            # For a real Deezer playlist (the synthetic recommendation lists have
            # no deezer_id and are meant to refresh wholesale), snapshot the
            # tracks it currently holds. Deezer sometimes stops returning a track
            # that went *unavailable* (rights pulled, geo-blocked) — in the
            # response that's indistinguishable from a real removal — and a blind
            # mirror would drop it. We keep any vanished track we've already
            # archived on disk, so a downloaded track is never lost from your
            # playlist just because Deezer hid the source.
            old_tracks = []
            if dz:
                try:
                    old_tracks = Playlist[local_id].get_tracks()
                except Playlist.DoesNotExist:
                    old_tracks = []

            tracks = self._upsert_tracks(raw_tracks)
            new_ids = {t.id for t in tracks}
            preserved = [
                ot
                for ot in old_tracks
                if ot.id not in new_ids and ot.deezer_id and os.path.isfile(ot.path)
            ]
            if preserved:
                logger.info(
                    "Playlist %s: keeping %d archived track(s) Deezer no longer returns",
                    loggable(name),
                    len(preserved),
                )

            try:
                playlist = Playlist[local_id]
                playlist.name = name
                playlist.comment = comment
                playlist.deezer_id = dz
                playlist.clear()
                playlist.save()
                replaced = True
            except Playlist.DoesNotExist:
                playlist = Playlist.create(
                    id=local_id, user=self.user, name=name, comment=comment, deezer_id=dz
                )
                PlaylistMember.create(
                    playlist=playlist,
                    user=self.user,
                    role="owner",
                    added=playlist.created,
                )
                replaced = False

            # Deezer's current order first, then the preserved-but-vanished
            # archived tracks appended (their original slot is unknown once
            # Deezer drops them).
            final = tracks + preserved
            rows = [
                {
                    "id": uuid4(),
                    "playlist": playlist.id,
                    "track": t.id,
                    "index": i,
                }
                for i, t in enumerate(final)
            ]
            if rows:
                PlaylistTrack.insert_many(rows).execute()
            if replaced:
                bump_version(playlist, None, self.user)
        return playlist, len(final)

    def _merge_playlist(self, playlist, raw_tracks):
        """Append the tracks ``playlist`` lacks, in Deezer's order; touch nothing else."""
        tracks = self._upsert_tracks(raw_tracks)
        have = {
            r.track_id
            for r in PlaylistTrack.select(PlaylistTrack.track).where(
                PlaylistTrack.playlist == playlist.id
            )
        }
        last = (
            PlaylistTrack.select(fn.MAX(PlaylistTrack.index))
            .where(PlaylistTrack.playlist == playlist.id)
            .scalar()
        )
        index = -1 if last is None else last
        rows = []
        for t in tracks:
            if t.id in have:
                continue
            have.add(t.id)
            index += 1
            rows.append(
                {"id": uuid4(), "playlist": playlist.id, "track": t.id, "index": index}
            )
        if rows:
            PlaylistTrack.insert_many(rows).execute()
            bump_version(playlist, None, self.user)
        return playlist, len(have)

    # -- playlists -------------------------------------------------------

    def sync_playlists(self) -> int:
        self._progress("Fetching your Deezer playlists...")
        playlists = self.provider.dz.gw.get_user_playlists(
            self.provider.user_id, limit=1000
        )
        self._progress(f"  {len(playlists)} playlist(s) found")
        count = 0
        for pl in playlists:
            did = pl["id"]
            try:
                raw = self.provider.dz.gw.get_playlist_tracks(did)
                _, n = self._materialize_playlist(
                    ids.playlist_uuid(did),
                    pl.get("title", "Playlist"),
                    did,
                    raw,
                    comment=pl.get("description") or None,
                    merge=True,
                )
                self._progress(f"  • {pl.get('title', 'Playlist')} ({n} tracks)")
                count += 1
            except Exception as exc:  # one bad playlist shouldn't abort the sync
                logger.warning("Failed to import Deezer playlist %s: %s", did, exc)
                self._progress(f"  ! playlist {did} failed: {exc}")
        return count

    # -- podcasts --------------------------------------------------------

    def sync_podcasts(self, episode_limit=30) -> int:
        """Import/refresh subscribed podcasts + their recent episodes.

        Subscriptions are the local PodcastChannel rows only (added via
        createPodcastChannel / CLI / web UI); the Deezer account is not read.
        Audio is still fetched on demand.
        """
        from .archive import import_show
        from .provider import ShowUnavailable

        show_ids = []
        seen = set()

        def _add(sid):
            sid = str(sid or "")
            if sid and sid not in seen:
                seen.add(sid)
                show_ids.append(sid)

        for channel in PodcastChannel.select().where(
            (PodcastChannel.user == self.user) & (PodcastChannel.subscribed == True)  # noqa: E712
        ):
            # A show Deezer has dropped is left alone until the verdict ages out
            # — no point asking every night for something we keep locally anyway.
            if channel.gone is not None and (now() - channel.gone) < GONE_RECHECK:
                continue
            _add(channel.deezer_id)

        if show_ids:
            self._progress(f"Refreshing {len(show_ids)} podcast(s)...")
        count = 0
        for sid in show_ids:
            try:
                channel = import_show(
                    self.provider, self.user, sid, episode_limit=episode_limit
                )
                # It answered: whatever we thought before, this show is alive.
                if channel.gone is not None:
                    channel.gone = None
                    channel.save(only=[PodcastChannel.gone])
                self._progress(f"  • {channel.title}")
                count += 1
            except ShowUnavailable as exc:
                # Deezer no longer has the show AT ALL. Everything archived stays
                # exactly where it is and keeps working — the channel simply
                # becomes local, and we stop asking Deezer about it.
                channel = PodcastChannel.get_or_none(
                    (PodcastChannel.deezer_id == str(sid))
                    & (PodcastChannel.user == self.user)
                )
                if channel is not None:
                    first = channel.gone is None
                    # Stamped again on every confirmation: a stamp left at the
                    # first verdict was older than GONE_RECHECK for ever after,
                    # and the show was asked at every sync.
                    channel.gone = now()
                    channel.save(only=[PodcastChannel.gone])
                    if first:
                        logger.info("Podcast %s is gone from Deezer; kept locally", sid)
                self._progress(f"  • podcast {sid} is gone from Deezer (kept locally)")
            except Exception as exc:  # one bad show shouldn't abort the sync
                logger.warning("Failed to refresh podcast %s: %s", sid, exc)
                self._progress(f"  ! podcast {sid} failed: {exc}")
        return count

    # -- orchestration ---------------------------------------------------

    def sync(self, cfg: dict) -> dict:
        """The scheduled refresh: subscribed podcasts only."""
        out = {}
        if cfg.get("sync_podcasts"):
            out["podcasts"] = self.sync_podcasts(int(cfg.get("podcast_episodes") or 30))
        return out
