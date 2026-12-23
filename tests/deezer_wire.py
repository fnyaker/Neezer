# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Every request the server sends to Deezer, counted where it leaves.

``Wire`` stands at the one boundary all of them cross — the ``requests``
transport adapter — and answers as Deezer does, from a synthetic catalogue, with
no network. Above it everything is the real thing: ``deezerpy``, the session,
the breaker, the limiter's lanes, the provider, the routes and the jobs. So a
count here is a count of requests, whatever layer made them, and a duplicate
nobody meant to send shows up like any other.

    wire = Wire()
    with wire.installed():
        with wire.measure() as m:
            client.get("/api/album/70001")
        m.labels        # Counter({"gw.deezer.pageAlbum": 1, "gw.song.getListByAlbum": 1})

A label is ``gw.<method>``, ``api.<path with ids as N>``, ``media.get_url``,
``cdn.cover``, ``cdn.audio``, ``cdn.preview``. Album ``A`` holds tracks
``A*100+1 .. A*100+TRACKS``, by artist ``A // 100``.
"""

import contextlib
import io
import json
import random
import re
import threading
import time
from collections import Counter
from pathlib import Path
from unittest import mock
from urllib.parse import parse_qs, urlsplit

import requests
from Crypto.Cipher import Blowfish

from deezerpy._circuit import breaker
from deezerpy._throttle import current_priority, limiter
from neezer.deezer.provider import blowfish_key

ASSETS = Path(__file__).parent / "assets"
FLAC = (ASSETS / "formats" / "silence.flac").read_bytes()
COVER = (ASSETS / "cover.jpg").read_bytes()
IV = bytes(range(8))

DEEZER_HOSTS = ("deezer.com", "dzcdn.net")
TRACKS = 12


def encrypt(plain, track_id):
    key, out = blowfish_key(track_id), bytearray()
    for offset in range(0, len(plain), 2048):
        block = plain[offset : offset + 2048]
        if offset % 6144 == 0 and len(block) == 2048:
            block = Blowfish.new(key, Blowfish.MODE_CBC, IV).encrypt(block)
        out += block
    return bytes(out)


class Measure:
    """What left during one action."""

    def __init__(self):
        self.calls = []

    @property
    def total(self):
        return len(self.calls)

    @property
    def labels(self):
        return Counter(c["label"] for c in self.calls)

    @property
    def repeated(self):
        """``{resource: times}`` of what was asked more than once."""
        return {k: n for k, n in Counter(c["key"] for c in self.calls).items() if n > 1}

    @property
    def bytes(self):
        return sum(c["bytes"] for c in self.calls)

    def __repr__(self):
        return f"{self.total} {dict(sorted(self.labels.items()))}"


class Wire:
    def __init__(self):
        self.lock = threading.Lock()
        self.calls = []
        self.open = []  # the measures being taken
        self.delay = 0.0  # seconds every answer takes (to make calls overlap)
        self.down = False  # Deezer does not answer at all
        self.quota = False  # the public API answers "Quota limit exceeded"
        self.arl_dead = False  # the credential is refused
        self.dead_tracks = set()  # ids with no source left
        self.formats = {"FLAC", "MP3_320", "MP3_128"}
        self.no_art = set()  # album ids with no picture
        # Album ids announced but not out yet: the public API leaves the picture's
        # addresses out (``cover: ""``, four nulls) and names its hash alone.
        self.announced = set()
        self.favourites = {"tracks": [], "albums": [], "artists": [], "playlists": []}
        self.others = []  # requests to anybody else (never answered)

    # -- installing ----------------------------------------------------------

    @contextlib.contextmanager
    def installed(self):
        breaker.reset()
        limiter.clear()
        wire = self

        def send(_adapter, request, **kwargs):
            return wire.send(request, **kwargs)

        with mock.patch.object(requests.adapters.HTTPAdapter, "send", send), \
                mock.patch.object(limiter, "max_calls", 10**9), \
                mock.patch("deezerpy.api.sleep", lambda _s: None), \
                mock.patch("deezerpy.gw.sleep", lambda _s: None):
            try:
                yield self
            finally:
                breaker.reset()
                limiter.clear()

    @contextlib.contextmanager
    def measure(self):
        m = Measure()
        with self.lock:
            self.open.append(m)
        try:
            yield m
        finally:
            with self.lock:
                self.open.remove(m)

    # -- answering -------------------------------------------------------------

    def send(self, request, **_kwargs):
        url = urlsplit(request.url)
        host = (url.hostname or "").lower()
        if not host.endswith(DEEZER_HOSTS):
            with self.lock:
                self.others.append(request.url)
            raise requests.ConnectionError(f"no network in tests: {host}")
        query = {k: v[0] for k, v in parse_qs(url.query).items()}
        body = json.loads(request.body) if request.body else {}
        label, key, answer = self.route(host, url.path, query, body)
        call = {"label": label, "key": key, "lane": current_priority(), "bytes": 0,
                "thread": threading.current_thread().name}
        with self.lock:
            self.calls.append(call)
            for m in self.open:
                m.calls.append(call)
        if self.delay:
            time.sleep(self.delay)
        if self.down:
            raise requests.ConnectTimeout(f"{host} does not answer")
        content = answer()
        kind = "application/octet-stream"
        if not isinstance(content, bytes):
            content, kind = json.dumps(content).encode(), "application/json"
        elif content is COVER:
            kind = "image/jpeg"
        call["bytes"] = len(content)
        response = requests.Response()
        response.status_code = 200
        response.url = request.url
        response.request = request
        response.headers["Content-Type"] = kind
        response.raw = io.BytesIO(content)
        return response

    def route(self, host, path, query, body):
        if path.endswith("/gw-light.php"):
            method = query.get("method", "?")
            return (f"gw.{method}", f"gw.{method} {json.dumps(body, sort_keys=True)}",
                    lambda: {"error": [], "results": self.gw(method, body)})
        if host == "media.deezer.com":
            asked = [f["format"] for m in body.get("media", []) for f in m["formats"]]
            tokens = body.get("track_tokens", [])
            return ("media.get_url", f"media {tokens} {asked}", lambda: self.media(tokens, asked))
        if host == "api.deezer.com":
            shape = re.sub(r"\d+", "N", path.strip("/"))
            if path.endswith("/image"):
                return f"api.{shape}", f"api {path}", lambda: COVER
            return (f"api.{shape}", f"api {path} {json.dumps(query, sort_keys=True)}",
                    lambda: self.api(path.strip("/"), query))
        if path.startswith("/images/"):
            return "cdn.cover", f"cover {path}", lambda: COVER
        if path.startswith("/preview/"):
            return "cdn.preview", f"preview {path}", lambda: b"ID3" + bytes(20000)
        ident = path.rsplit("/", 1)[-1]
        return "cdn.audio", f"audio {ident}", lambda: encrypt(FLAC, ident)

    # -- the catalogue -----------------------------------------------------------

    @staticmethod
    def album_of(track):
        return int(track) // 100

    def gw_track(self, sid, **more):
        sid = int(sid)
        alb = self.album_of(sid)
        return {
            "SNG_ID": str(sid), "SNG_TITLE": f"Title {sid}", "ART_ID": str(alb // 100),
            "ART_NAME": f"Artist {alb // 100}", "ALB_ID": str(alb), "ALB_TITLE": f"Album {alb}",
            "ALB_PICTURE": "" if alb in self.no_art else f"{alb:032x}",
            "DURATION": "200", "TRACK_NUMBER": str(sid % 100), "DISK_NUMBER": "1",
            "FILESIZE_FLAC": str(len(FLAC)), "FILESIZE_MP3_320": "9", "FILESIZE_MP3_128": "9",
            "TRACK_TOKEN": f"t{sid}", "GAIN": "-8.0", "EXPLICIT_LYRICS": "0",
            "SNG_CONTRIBUTORS": {"composer": [f"Composer {alb}"]},
            "ARTISTS": [{"ART_ID": str(alb // 100), "ART_NAME": f"Artist {alb // 100}"}], **more,
        }

    def album_tracks(self, alb):
        return [int(alb) * 100 + i for i in range(1, TRACKS + 1)]

    def gw(self, method, a):
        user = {
            "USER_ID": 0 if self.arl_dead else 42, "BLOG_NAME": "tester", "LOVEDTRACKS_ID": "9",
            "MULTI_ACCOUNT": {"ENABLED": False, "IS_SUB_ACCOUNT": False},
            "OPTIONS": {"license_token": "L", "web_hq": True, "mobile_hq": True, "web_lossless": True,
                        "mobile_lossless": True, "license_country": "FR"},
            "SETTING": {"global": {"language": "fr"}},
        }
        if method == "deezer.getUserData":
            return {"USER": user, "checkForm": "csrf"}
        if method == "song.getData":
            return self.gw_track(a["SNG_ID"])
        if method == "song.getListData":
            return {"data": [self.gw_track(i) for i in a["SNG_IDS"]]}
        if method == "song.getListByAlbum":
            return {"data": [self.gw_track(i) for i in self.album_tracks(a["ALB_ID"])]}
        if method in ("deezer.pageAlbum", "album.getData"):
            data = self.gw_track(int(a["ALB_ID"]) * 100 + 1)
            return {"DATA": data, "SONGS": {"data": []}} if method == "deezer.pageAlbum" else data
        if method == "deezer.pagePlaylist":
            return {"DATA": {"PLAYLIST_ID": a["PLAYLIST_ID"], "TITLE": "List", "NB_SONG": 24},
                    "SONGS": {"data": []}}
        if method == "playlist.getSongs":
            base = int(a["PLAYLIST_ID"])
            return {"data": [self.gw_track(i) for alb in (base * 10, base * 10 + 1)
                             for i in self.album_tracks(alb)]}
        if method == "artist.getData":
            return {"ART_ID": a["ART_ID"], "ART_NAME": f"Artist {a['ART_ID']}", "NB_FAN": 5}
        if method == "album.getDiscography":
            art = int(a["ART_ID"])
            return {"total": 6, "data": [
                {**self.gw_track((art * 100 + i) * 100 + 1), "TYPE": "1", "ROLE_ID": 0,
                 "ARTISTS_ALBUMS_IS_OFFICIAL": True, "RANK": 1, "NB_FAN": 1, "COPYRIGHT": "",
                 "NUMBER_TRACK": TRACKS, "NUMBER_DISK": 1, "UPC": "",
                 "ORIGINAL_RELEASE_DATE": "2020-01-01", "PHYSICAL_RELEASE_DATE": "2020-01-01",
                 "DIGITAL_RELEASE_DATE": "2020-01-01", "GENRE_ID": 1,
                 "EXPLICIT_ALBUM_CONTENT": {"EXPLICIT_LYRICS_STATUS": 0}}
                for i in range(6)]}
        if method == "deezer.pageShow":
            start, nb = int(a.get("start") or 0), int(a.get("nb") or 40)
            total = 450
            return {"DATA": {"SHOW_ID": a["show_id"], "SHOW_NAME": f"Show {a['show_id']}",
                             "SHOW_DESCRIPTION": "", "SHOW_ART_MD5": "ab" * 16},
                    "EPISODES": {"total": total, "data": [
                        {"EPISODE_ID": str(int(a["show_id"]) * 1000 + i), "EPISODE_TITLE": f"E{i}",
                         "DURATION": "60", "EPISODE_DIRECT_STREAM_URL": "https://pod.example/x.mp3",
                         "SHOW_ID": a["show_id"]}
                        for i in range(start, min(total, start + nb))]}}
        if method == "song.getFavoriteIds":
            return {"data": [{"SNG_ID": str(i)} for i in self.favourites["tracks"]]}
        if method == "deezer.pageProfile":
            tab = a["tab"]
            rows = {
                "playlists": [{"PLAYLIST_ID": str(p), "TITLE": f"P{p}", "NB_SONG": 24, "STATUS": 0,
                               "PLAYLIST_PICTURE": "", "PICTURE_TYPE": "playlist", "DATE_ADD": "",
                               "PARENT_USER_ID": "42", "PARENT_USERNAME": "tester",
                               "COLLAB_KEY": "", "TYPE": "0", "CHECKSUM": "c"}
                              for p in self.favourites["playlists"]],
                "albums": [self.gw_track(int(x) * 100 + 1) for x in self.favourites["albums"]],
                "artists": [{"ART_ID": str(x), "ART_NAME": f"Artist {x}", "ART_PICTURE": "cd" * 16}
                            for x in self.favourites["artists"]],
            }[tab]
            return {"DATA": {"USER": user}, "TAB": {tab: {"data": rows}}}
        raise AssertionError(f"gateway method the fake does not know: {method}")

    def media(self, tokens, asked):
        out = []
        for token in tokens:
            sid = token[1:]
            fmt = next((f for f in asked if f in self.formats), None)
            if int(sid) in self.dead_tracks or fmt is None:
                out.append({"errors": [{"code": 2000, "message": "none"}]})
                continue
            out.append({"media": [{"format": fmt, "sources": [
                {"url": f"https://e-cdns-proxy-1.dzcdn.net/mobile/1/{sid}"}]}]})
        return {"data": out}

    def api_track(self, sid):
        sid = int(sid)
        alb = self.album_of(sid)
        art = f"https://e-cdns-images.dzcdn.net/images/cover/{alb:032x}/500x500-000000-80-0-0.jpg"
        covers = {"cover_medium": art, "cover_big": art, "cover_xl": art}
        if alb in self.announced:
            covers = {"cover": "", "cover_small": None, **dict.fromkeys(covers)}
        return {"id": sid, "title": f"Title {sid}", "duration": 200, "type": "track", "bpm": 120.0,
                "md5_image": f"{alb:032x}",
                "preview": f"https://cdnt-preview.dzcdn.net/preview/{sid}.mp3", "readable": True,
                "artist": {"id": alb // 100, "name": f"Artist {alb // 100}"},
                "album": {"id": alb, "title": f"Album {alb}", "md5_image": f"{alb:032x}", **covers}}

    def api_artist(self, art):
        art = int(art)
        pic = f"https://e-cdns-images.dzcdn.net/images/artist/{art:032x}/500x500-000000-80-0-0.jpg"
        return {"id": art, "name": f"Artist {art}", "nb_fan": 1000 + art % 997, "type": "artist",
                "picture_medium": pic, "picture_big": pic, "picture_xl": pic}

    def api_album(self, alb):
        t = self.api_track(int(alb) * 100 + 1)
        return {**t["album"], "artist": t["artist"], "nb_tracks": TRACKS, "record_type": "album",
                "release_date": time.strftime("%Y-%m-%d"), "type": "album"}

    def api(self, path, q):
        if self.quota:
            return {"error": {"type": "Exception", "message": "Quota limit exceeded", "code": 4}}
        limit = int(q.get("limit") or 25)
        limit = 100 if limit < 0 else limit
        parts = path.split("/")
        if parts[0] == "search":
            kind = parts[1] if len(parts) > 1 else "track"
            seed = random.Random(q.get("q")).randrange(1000, 9000)
            make = {"track": lambda i: self.api_track((seed * 100 + i) * 100 + 1),
                    "album": lambda i: self.api_album(seed * 100 + i),
                    "artist": lambda i: self.api_artist(seed + i),
                    "playlist": lambda i: {"id": seed + i, "title": f"List {i}", "nb_tracks": 24,
                                           "user": {"name": "x"}},
                    "podcast": lambda i: {"id": seed + i, "title": f"Pod {i}"}}[kind]
            return {"data": [make(i) for i in range(min(limit, 25))], "total": 25}
        if parts[0] == "genre":
            return {"data": [{"id": i, "name": n, "type": "genre"} for i, n in enumerate(
                ("Tous", "Pop", "Rap/Hip Hop", "Rock", "Dance", "R&B", "Alternative", "Electro",
                 "Folk", "Reggae", "Jazz", "Classique", "Metal", "Soul & Funk", "Blues"))]}
        if parts[0] == "chart":
            return {"data": [self.api_artist(3000 + i) for i in range(min(limit, 100))]}
        if parts[0] == "editorial":
            base = 4000 + int(parts[1]) * 10
            return {"tracks": {"data": [self.api_track((base + i) * 10000 + 101) for i in range(10)]},
                    "albums": {"data": [self.api_album((base + i) * 100) for i in range(10)]}}
        ident, sub = parts[1], "/".join(parts[2:])
        if parts[0] == "artist":
            if sub == "top":
                rows = [self.api_track(int(ident) * 10000 + 101 + i) for i in range(min(limit, 50))]
            elif sub == "albums":
                rows = [self.api_album(int(ident) * 100 + i) for i in range(6)]
            elif sub == "related":
                rows = [self.api_artist(int(ident) * 7 % 5000 + 5000 + i) for i in range(min(limit, 20))]
            else:
                return self.api_artist(ident)
            return {"data": rows, "total": len(rows)}
        if parts[0] == "album":
            tracks = [self.api_track(i) for i in self.album_tracks(ident)]
            for t in tracks:
                del t["album"]  # an album's own tracklist does not name it
            return {"data": tracks} if sub == "tracks" else {**self.api_album(ident), "tracks": {"data": tracks}}
        if parts[0] == "playlist":
            tracks = [self.api_track(i) for i in self.album_tracks(int(ident) * 10)]
            return {"data": tracks} if sub == "tracks" else {"id": int(ident), "title": "L", "nb_tracks": 12}
        if parts[0] == "track":
            return self.api_track(ident)
        raise AssertionError(f"public API path the fake does not know: {path}")
