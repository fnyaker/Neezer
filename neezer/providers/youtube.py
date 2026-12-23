# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""YouTube behind the provider interface: the FALLBACK, never a second catalogue
beside a source made to lead; the main source of a server that has no other
(``leads_alone``).

Nothing here adds a request. ``search`` is the one YouTube Music request
``deezer.youtube.search`` already makes (kept a day, empty answers too),
``offers`` answers from what YouTube always sends (Opus ~133k) and asks nobody,
and the audio is downloaded only by ``fetch`` / ``open_stream``, i.e. on a play.
The module's own rules stay where they are: serialised downloads, the hold
after a network failure (a minute) or a refusal (fifteen), and the rule that
only YouTube answering that a video is gone may call it gone.

The admin's switch (``yt.enabled`` in ``Meta``, Réglages → *Source de secours :
YouTube*) is the provider's own switch: it keeps commanding ``enabled()``.
"""

import os
import re
import shutil
import tempfile
import time
from urllib.parse import parse_qs, urlsplit

from flask import current_app, has_app_context

from .. import archiveroot
from ..deezer import youtube as yt
from . import base, quality, ytcatalog
from .errors import Gone, ProviderAuth, ProviderError, ProviderHeld, ProviderUnavailable

ID = "youtube"
ENABLED_KEY = "yt.enabled"  # the same key as webui/youtube.py#ENABLED_KEY
SWITCH_CACHE = 1.0
CHUNK = 64 * 1024

# What format 251 is, and what a hit promises before anything is downloaded.
OPUS_OFFER = {"fmt": "opus", "bitrate": 133, "lossless": False}
_PLAYLIST = re.compile(r"\A[A-Za-z0-9_-]{10,64}\Z")
_HOSTS = {"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com"}


def hit_from_youtube(raw: dict) -> dict:
    """A ``youtube.normalize_hit`` dict as a TrackHit."""
    hit = {
        "ref": raw["video_id"],
        "title": raw.get("title") or raw["video_id"],
        "artists": [{"ref": a.get("id") or "", "name": a.get("name") or ""} for a in raw.get("artists") or []],
        "album": {"ref": raw.get("album_id") or "", "name": raw.get("album") or ""},
        "duration": int(raw.get("duration") or 0),
        "explicit": bool(raw.get("explicit")),
        "offers": [YoutubeAdapter._offer()],
    }
    if raw.get("thumb"):
        hit["cover_url"] = raw["thumb"]
    return hit


def youtube_from_hit(hit: dict) -> dict:
    """The inverse of ``hit_from_youtube``: a TrackHit back as the dict
    ``youtube.upsert_track`` takes."""
    album = hit.get("album") or {}
    return {
        "video_id": hit["ref"],
        "title": hit.get("title") or hit["ref"],
        "artists": [{"id": a.get("ref") or "", "name": a.get("name") or ""} for a in hit.get("artists") or []],
        "album": album.get("name") or None,
        "album_id": album.get("ref") or None,
        "duration": int(hit.get("duration") or 0),
        "explicit": bool(hit.get("explicit")),
        "thumb": hit.get("cover_url"),
    }


def _thumb(raw):
    return yt._best_thumb(raw.get("thumbnails")) if isinstance(raw, dict) else None


class YoutubeAdapter(base.Provider):
    id = ID
    name = "YouTube"
    image_hosts = yt.IMAGE_HOSTS
    role = base.FALLBACK
    leads_alone = True
    anonymous_key = "acc.boot"  # everybody's since before the grants existed
    capabilities = frozenset(
        {base.SEARCH, base.AUDIO, base.CATALOG, base.LINKS, base.RELATED, base.LIBRARY}
    )
    requires_credentials = True  # needs the optional extra to be installed
    features = {
        "search": {"auth": "none"},
        "stream": {"auth": "none"},
        "browse": {"auth": "none"},
        "links": {"auth": "none"},
        "related": {"auth": "none"},
        "my_tracks": {"auth": "account"},
        "my_albums": {"auth": "account"},
        "my_artists": {"auth": "account"},
        "my_playlists": {"auth": "account"},
    }
    auth_modes = (
        {
            "id": "headers",
            "label": "En-têtes d'un onglet YouTube Music connecté",
            "help": "Copiés depuis les outils de développement du navigateur, dans "
            "Réglages → Compte → Services de streaming : la même liaison sert à l'export.",
        },
    )
    trust = {}  # a video's title says little: the file's own tags win
    # Its best audio stream (itag 251): Opus, about 130-160 kbit/s, archived
    # as it comes.
    ceiling = {"fmt": "opus", "bitrate": 160}

    def setup_hint(self):
        return "Non installé sur ce serveur (pip install 'neezer[youtube]', déjà inclus dans l'image Docker)."

    def resting(self):
        is_held, left, why = yt.held()
        return (max(1, int(left)), why or "") if is_held else (0, "")

    def __init__(self):
        self._switch = (0.0, None)

    # -- the admin's switch -----------------------------------------------------

    def switch(self):
        """``yt.enabled`` (on by default) once the optional extra is installed."""
        if not yt.installed():
            return False
        at, value = self._switch
        now = time.monotonic()
        if now - at < SWITCH_CACHE:
            return value
        try:
            from ..db import Meta

            row = Meta.get_or_none(Meta.key == ENABLED_KEY)
            value = row is None or row.value != "0"
        except Exception:
            value = True  # no database to ask (a tool): the default
        self._switch = (now, value)
        return value

    def toggle(self, on):
        from ..db import Meta

        row = Meta.get_or_none(Meta.key == ENABLED_KEY)
        if row is None:
            Meta.create(key=ENABLED_KEY, value="1" if on else "0")
        else:
            row.value = "1" if on else "0"
            row.save()
        self._switch = (0.0, None)
        return True

    # -- common -----------------------------------------------------------------

    def configured(self):
        return yt.installed()

    def available(self):
        if not yt.installed() or self.switch() is False:
            return False
        return not yt.held()[0]

    def health(self, force=False):
        if not yt.installed():
            return base.health(base.HEALTH_NETWORK, detail="neezer[youtube] is not installed")
        is_held, left, why = yt.held()
        if is_held:
            return base.health(base.HEALTH_NETWORK, retry_in=left, detail=why)
        return base.health()

    # -- errors -----------------------------------------------------------------

    def _error(self, exc, ref=None):
        """YouTube's exceptions as provider errors. ``Gone`` only when YouTube
        ANSWERED that the video cannot be played."""
        if isinstance(exc, yt.YoutubeUnavailable):
            return Gone(ref or "", provider=ID)
        is_held, left, why = yt.held()
        if isinstance(exc, yt.YoutubeHeld) or is_held:
            return ProviderHeld(why or str(exc), provider=ID, retry_in=left or None)
        return ProviderUnavailable(str(exc), provider=ID)

    def _check(self, ref):
        ref = str(ref or "")
        if not yt.valid_video_id(ref):
            raise ProviderError(f"not a YouTube video id: {ref[:40]!r}", provider=ID)
        return ref

    # -- SEARCH -----------------------------------------------------------------

    wide = True  # every video, not only the songs

    def search(self, query, kinds=("track",), limit=20):
        return self._search(query, kinds, limit)

    def search_wide(self, query, kinds=("track",), limit=20):
        return self._search(query, kinds, limit, wide=True)

    def _search(self, query, kinds, limit, **how):
        out = {"tracks": [], "albums": [], "artists": [], "playlists": []}
        if "track" not in kinds:
            return out
        try:
            # The answer is kept in the server's cache, so a hit can still be
            # played after a restart.
            hits = yt.search(query, limit=limit, store=self._store(), **how)
        except yt.YoutubeError as exc:
            raise self._error(exc) from exc
        out["tracks"] = [hit_from_youtube(h) for h in hits]
        return out

    # -- CATALOG, RELATED (``ytcatalog``: only when YouTube leads) -------------------

    def _ask(self, fn, *args):
        try:
            return fn(*args)
        except yt.YoutubeError as exc:
            raise self._error(exc, args[0]) from exc

    def get_track(self, ref):
        return hit_from_youtube(self._ask(yt.video_hit, self._check(ref)))

    def get_artist(self, ref):
        return self._ask(ytcatalog.artist, ref)

    def get_artist_albums(self, ref):
        return self._ask(ytcatalog.albums, ref)

    def get_album(self, ref):
        page = self._ask(ytcatalog.album, ref, self._store())
        tracks = [dict(hit_from_youtube(h), number=n, release_date=page["release_date"])
                  for n, h in enumerate(page.pop("hits"), 1)]
        return dict(page, tracks=tracks)

    def get_playlist(self, ref):
        from .. import linkimport

        try:
            raw = linkimport.youtube_playlist(ref)
        except linkimport.LinkError as exc:
            raise ProviderUnavailable(str(exc), provider=ID) from exc
        hits = [h for h in (yt.normalize_hit(t) for t in raw.get("tracks") or []) if h]
        return {"ref": ref, "title": raw.get("title"), "cover_url": _thumb(raw), "tracks": [hit_from_youtube(h) for h in hits]}

    def search_playlists(self, query, limit=20):
        return self._ask(ytcatalog.playlists, query, limit)

    def playlist_titles(self, ref):
        return [hit_from_youtube(h) for h in self._ask(ytcatalog.playlist_titles, ref)]

    def similar_artists(self, ref, limit=20):
        return self._ask(ytcatalog.similar, ref, limit)

    def artist_top(self, ref, limit=5):
        return [hit_from_youtube(h) for h in self._ask(ytcatalog.top, ref, limit)]

    def artist_releases(self, ref, limit=50):
        import datetime

        from .. import releases
        from ..db import now
        from ..deezer import workload

        since = (now().date() - datetime.timedelta(days=releases.settings()["window"])).isoformat()
        return self._ask(ytcatalog.releases, ref, since, limit, self._store(), lambda: workload.quiet_wait(1.0))

    def fetch_album_cover(self, ref, url=None):
        return yt.fetch_thumbnail(url or self.get_album(ref).get("cover_url"))

    def fetch_artist_picture(self, ref):
        return yt.fetch_thumbnail(self.get_artist(ref)["cover_url"])

    # -- LIBRARY ----------------------------------------------------------------

    def _library_call(self, fn, *args, **kwargs):
        from ..services import ytmusic

        try:
            return fn(*args, **kwargs) or []
        except ytmusic.ServiceError as exc:
            raise ProviderAuth(str(exc), provider=ID) from exc
        except Exception as exc:
            if ytmusic._is_auth_failure(exc):
                raise ProviderAuth("YouTube Music refuse cette session", provider=ID) from exc
            raise ProviderUnavailable(str(exc) or exc.__class__.__name__, provider=ID) from exc

    def library(self, kind, account=None):
        """The YouTube Music account's own library, read only. ``account`` is
        a ``services.ytmusic.Client`` (the person's pasted headers); there is
        no server account to fall back on."""
        if account is None:
            raise ProviderAuth("no YouTube Music account", provider=ID)
        try:
            ytm = account.ytm
        except Exception as exc:
            raise ProviderAuth(str(exc), provider=ID) from exc
        if kind == "tracks":
            found = self._library_call(ytm.get_liked_songs, limit=5000)
            for raw in (found.get("tracks") if isinstance(found, dict) else found) or []:
                hit = yt.normalize_hit(raw)
                if hit is not None:
                    yield hit_from_youtube(hit)
        elif kind == "artists":
            for raw in self._library_call(ytm.get_library_subscriptions, limit=None):
                ref = str((raw or {}).get("browseId") or "")
                if ref:
                    yield {"ref": ref, "name": str(raw.get("artist") or "")[:255], "cover_url": _thumb(raw)}
        elif kind == "albums":
            for raw in self._library_call(ytm.get_library_albums, limit=None):
                ref = str((raw or {}).get("browseId") or "")
                if not ref:
                    continue
                artists = raw.get("artists") or []
                yield {
                    "ref": ref,
                    "title": str(raw.get("title") or "")[:255],
                    "artists": [
                        {"ref": str(a.get("id") or ""), "name": str(a.get("name") or "")[:255]}
                        for a in artists if isinstance(a, dict) and a.get("name")
                    ][:8],
                    "cover_url": _thumb(raw),
                }
        elif kind == "playlists":
            for raw in self._library_call(ytm.get_library_playlists, limit=None):
                ref = str((raw or {}).get("playlistId") or "")
                if not ref or ref == "LM":  # "Liked music" is the liked songs
                    continue
                try:
                    count = int(str(raw.get("count") or "0").replace(",", "").split()[0])
                except (ValueError, IndexError):
                    count = 0
                yield {
                    "ref": ref,
                    "title": str(raw.get("title") or "Playlist")[:255],
                    "description": str(raw.get("description") or "")[:500],
                    "tracks_count": count,
                    "cover_url": _thumb(raw),
                }

    def library_album(self, ref, account):
        """One of the account's saved albums, every track, as TrackHits (the
        album's own name and id on each, which a playlist entry may lack)."""
        found = self._library_call(account.ytm.get_album, str(ref))
        if not isinstance(found, dict):
            return
        title = str(found.get("title") or "")[:255] or None
        for raw in found.get("tracks") or []:
            if isinstance(raw, dict) and not isinstance(raw.get("album"), dict):
                raw = dict(raw, album={"name": title, "id": str(ref)})
            hit = yt.normalize_hit(raw)
            if hit is not None:
                yield hit_from_youtube(hit)

    def library_playlist(self, ref, account):
        """One of the account's playlists, every track, as TrackHits."""
        found = self._library_call(account.ytm.get_playlist, str(ref), limit=None)
        for raw in (found.get("tracks") if isinstance(found, dict) else []) or []:
            hit = yt.normalize_hit(raw)
            if hit is not None:
                yield hit_from_youtube(hit)

    # -- AUDIO ------------------------------------------------------------------

    @staticmethod
    def _offer():
        offer = dict(OPUS_OFFER)
        offer["quality"] = quality.from_offer(offer).cls
        return offer

    def offers(self, ref):
        self._check(ref)
        return [self._offer()]  # nobody is asked: the file tells the rest

    def _download(self, ref, workdir):
        try:
            return yt.download_audio(ref, workdir)
        except yt.YoutubeError as exc:
            raise self._error(exc, ref) from exc

    def fetch(self, ref, offer, dest):
        ref = self._check(ref)
        dest = os.fspath(dest)
        parent = os.path.dirname(dest) or "."
        os.makedirs(parent, exist_ok=True)
        workdir = tempfile.mkdtemp(prefix=f"{ref}.", dir=parent)
        try:
            produced = self._download(ref, workdir)
            with open(produced, "rb") as fh:
                if not yt.looks_like_audio(fh.read(16)):
                    raise ProviderUnavailable("YouTube sent something that is not audio", provider=ID)
            os.replace(produced, dest)
        finally:
            shutil.rmtree(workdir, ignore_errors=True)

    def open_stream(self, ref, offer):
        ref = self._check(ref)
        workdir = tempfile.mkdtemp(prefix=f"{ref}.")
        try:
            produced = self._download(ref, workdir)
            with open(produced, "rb") as fh:
                while True:
                    chunk = fh.read(CHUNK)
                    if not chunk:
                        break
                    yield chunk
        finally:
            shutil.rmtree(workdir, ignore_errors=True)

    def fetch_cover(self, ref, size=1000):
        ref = self._check(ref)
        hit = yt.recall(yt.track_uuid(ref), self._store())
        data = yt.fetch_thumbnail((hit or {}).get("thumb") or f"https://i.ytimg.com/vi/{ref}/hqdefault.jpg")
        if not data:
            raise ProviderError(f"no cover for {ref}", provider=ID)
        return data

    def cover_key(self, tid, ref):
        return f"yt-cover-{ref}"

    # -- a hit is kept by the search itself (``youtube.remember``) ------------------

    @staticmethod
    def _store():
        return getattr(current_app, "cache", None) if has_app_context() else None

    def remember_hits(self, app, hits):
        for hit in hits:  # one that no search showed: a link's own video
            if yt.recall(yt.track_uuid(hit["ref"])) is None:
                yt.remember(youtube_from_hit(hit), getattr(app, "cache", None))

    def recall_hit(self, app, tid):
        hit = yt.recall(tid, getattr(app, "cache", None))
        return hit_from_youtube(hit) if hit is not None else None

    # -- the first play --------------------------------------------------------------

    def first_play(self, app, track, ref):
        return yt.start_live(track, self._root(app), yt.recall(track.id, getattr(app, "cache", None)))

    def failed_recently(self, ref):
        return yt.failed_recently(ref)

    def as_error(self, exc, ref=None):
        return self._error(exc, ref) if isinstance(exc, yt.YoutubeError) else super().as_error(exc, ref)

    # -- the archive: one video at a time ----------------------------------------

    def _root(self, app):
        root = archiveroot.of(app)
        if self.switch() is False or not root:
            raise ProviderUnavailable("YouTube is off, or there is no archive folder", provider=ID)
        return root

    def archive(self, app, track, ref):
        root = self._root(app)
        hit = yt.recall(track.id, getattr(app, "cache", None))
        try:
            yt.ensure_archived(track, root, hit, background=True)
        except yt.YoutubeError as exc:
            raise self._error(exc, ref) from exc

    def adopt(self, app, track, ref, path):
        with open(path, "rb") as fh:
            m4a = fh.read(8)[4:] == b"ftyp"  # YouTube had no Opus for this one
        named = os.path.splitext(path)[0] + (".m4a" if m4a else ".opus")
        os.replace(path, named)
        try:
            hit = yt.recall(track.id, getattr(app, "cache", None))
            yt.ensure_archived(track, self._root(app), hit, produced=named)
        except yt.YoutubeError as exc:
            raise self._error(exc, ref) from exc
        finally:
            if os.path.exists(named):
                os.remove(named)

    def queue_archive(self, app, refs, priority):
        root = self._root(app)
        store = getattr(app, "cache", None)
        accepted = 0
        for ref in refs:
            track = yt.find_track(ref)
            if track is not None and not os.path.isfile(track.path):
                if not yt.queue_archive(app, track, root, yt.recall(track.id, store), priority=priority):
                    break
            accepted += 1
        return accepted

    # -- LINKS ------------------------------------------------------------------

    def parse_link(self, url):
        try:
            parts = urlsplit(str(url or "").strip())
        except ValueError:
            return None
        if parts.scheme.lower() not in ("http", "https"):
            return None
        host = (parts.hostname or "").lower()
        query = parse_qs(parts.query)
        if host == "youtu.be":
            vid = parts.path.strip("/")
            return {"provider": ID, "kind": "track", "ref": vid} if yt.valid_video_id(vid) else None
        if host not in _HOSTS:
            return None
        vid = (query.get("v") or [""])[0]
        if yt.valid_video_id(vid):
            return {"provider": ID, "kind": "track", "ref": vid}
        lid = (query.get("list") or [""])[0]
        if _PLAYLIST.match(lid):
            return {"provider": ID, "kind": "playlist", "ref": lid}
        return None
