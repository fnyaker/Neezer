# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A whole server on one source, in a process of its own (test_one_source.py).

``python -m tests.solo_server <config file> <source> <port file>``: the real
``create_application`` on a real configuration file, no test mode, no Deezer.
Only the network is replaced: the YouTube Music client and yt-dlp answer from
here with real Ogg Opus, ``fake`` is the provider of ``providers/fake.py``
installed as a third party's would be, ``toy`` is ``toy_source/sifflet.py`` in a
package of its own, and any other outbound request fails and
is written to ``<port file>.out``, so a test can say who was asked.
"""

import datetime
import os
import shutil
import subprocess
import sys
from urllib.parse import urlsplit

VIDEOS = {"dafaaaaaaa1": "One More Time", "dafaaaaaaa2": "Aerodynamic", "dafaaaaaaa3": "Voyager"}
# The playlists a style's name finds, and what each holds.
NAMED_AFTER = ("{} of Gucci (Soundtrack)", "{} 2026", "Best {} music")
AGREEING = (["airaaaaaaa1"], ["dafaaaaaaa1", "jusaaaaaaa2", "autaaaaaaa1"], ["jusaaaaaaa1", "autaaaaaaa1"])
TODAY = datetime.date.today().isoformat()
# YouTube Music's side: artists, albums (title, artist, day) and titles (title, artist, album).
PEOPLE = {
    "UCdaftpunk00": "Daft Punk", "UCjustice000": "Justice", "UCair0000000": "Air",
    **{f"UCautre{n:05}": f"Artiste {n}" for n in range(1, 98)},  # a chart, long enough to be taken
}
#: Close to somebody and in no chart. The first screen draws 36 artists of the
#: chart: when everybody close was among them, a like had nobody to bring.
CLOSE = {f"UCproche{n:04}": f"Voisin {n}" for n in range(1, 4)}
PEOPLE.update(CLOSE)
ALBUMS = {
    "MPREb_disco": ("Discovery", "UCdaftpunk00", "2001-03-12"),
    "MPREb_hyper": ("Hyperdrama", "UCjustice000", TODAY),
    "MPREb_cross": ("Cross", "UCjustice000", "2007-06-11"),
    "MPREb_moon0": ("Moon Safari", "UCair0000000", "1998-01-16"),
    "MPREb_nuit0": ("Nuit", "UCautre00001", "2003-02-01"),
}
SONGS = {
    **{vid: (title, "UCdaftpunk00", "MPREb_disco") for vid, title in VIDEOS.items()},
    "jusaaaaaaa1": ("Genesis", "UCjustice000", "MPREb_cross"),
    "jusaaaaaaa2": ("Neverender", "UCjustice000", "MPREb_hyper"),
    "airaaaaaaa1": ("La femme d'argent", "UCair0000000", "MPREb_moon0"),
    "autaaaaaaa1": ("Nuit blanche", "UCautre00001", "MPREb_nuit0"),  # nobody plays it: only the Explorer finds it
}


def _sleeve(key):
    """An image of its own for each title and artist, as a source has."""
    import io
    import zlib

    from PIL import Image

    out, n = io.BytesIO(), zlib.crc32(str(key).encode())
    Image.linear_gradient("L").resize((400, 400)).convert("RGB").point(
        [int(40 + v * (((n >> s) & 127) + 60) / 255) for s in (0, 8, 16) for v in range(256)]
    ).save(out, "JPEG")
    return out.getvalue()


def _youtube(tell):
    from neezer.deezer import youtube as yt

    def image(key, size=226):
        return [{"url": f"https://yt3.googleusercontent.com/{key}=w{size}-h{size}-l90-rj", "width": size, "height": size}]

    def person(ref):
        return {"id": ref, "name": PEOPLE[ref]}

    def song(vid, **more):
        title, who, album = SONGS[vid]
        return {
            "videoId": vid, "title": title, "artists": [person(who)],
            "album": {"name": ALBUMS[album][0], "id": album}, "thumbnails": image(album), **more,
        }

    class Client:
        """ytmusicapi 1.12's answers, field for field (read on the real one)."""

        def search(self, query, filter=None, limit=None, **_kw):
            tell(f"youtube:search {filter} {query}")
            words = query.lower().split()
            if filter == "playlists":
                return [{"browseId": f"VLPLstyle{n:05}", "title": name.format(query.title()), "resultType": "playlist",
                         "category": "Playlists", "author": "Quelqu'un", "itemCount": None, "thumbnails": image(f"pl{n}")}
                        for n, name in enumerate(NAMED_AFTER)]
            if filter == "artists":
                return [
                    {"browseId": ref, "artist": name, "title": name, "thumbnails": image(ref)}
                    for ref, name in PEOPLE.items() if any(w in name.lower() for w in words)
                ]
            found = [v for v, (title, who, _a) in SONGS.items()
                     if any(w in f"{title} {PEOPLE[who]}".lower() for w in words)]
            return [song(v, duration_seconds=3) for v in found or list(VIDEOS)]

        def get_charts(self, country="ZZ"):
            tell(f"youtube:charts {country}")
            return {"artists": [
                {"title": name, "browseId": ref, "subscribers": "7.24M", "rank": str(n), "thumbnails": image(ref)}
                for n, (ref, name) in enumerate(PEOPLE.items(), 1) if ref not in CLOSE
            ]}

        def get_artist(self, ref):
            tell(f"youtube:artist {ref}")
            mine = {a: v for a, v in ALBUMS.items() if v[1] == ref}
            return {
                "name": PEOPLE[ref], "subscribers": "7.24M", "thumbnails": image(ref, 1080),
                "songs": {"browseId": "VLOLAK", "results": [song(v) for v in SONGS if SONGS[v][1] == ref]},
                "albums": {"browseId": None, "results": [
                    {"title": t, "artists": [], "browseId": a, "thumbnails": image(a), "year": day[:4]}
                    for a, (t, _w, day) in mine.items()]},
                "singles": {"browseId": None, "results": []},
                "related": {"browseId": None, "results": [
                    {"title": name, "browseId": other, "subscribers": "8.66M", "thumbnails": image(other)}
                    for other, name in [*CLOSE.items(), *list(PEOPLE.items())[:9]] if other != ref]},
            }

        def get_album(self, ref):
            tell(f"youtube:album {ref}")
            title, who, day = ALBUMS[ref]
            return {
                "title": title, "type": "Album", "thumbnails": image(ref, 544), "year": day[:4],
                "artists": [person(who)],
                "tracks": [dict(song(v, duration_seconds=3, isAvailable=True), album=title, thumbnails=None)
                           for v in SONGS if SONGS[v][2] == ref],
            }

        def get_song(self, vid):
            tell(f"youtube:song {vid}")
            title, who, album = SONGS[vid]
            return {
                "playabilityStatus": {"status": "OK"},
                "videoDetails": {"videoId": vid, "title": title, "author": PEOPLE[who], "channelId": who,
                                 "lengthSeconds": "3", "thumbnail": {"thumbnails": image(album)}},
                "microformat": {"microformatDataRenderer": {"publishDate": ALBUMS[album][2] + "T09:00:32-08:00"}},
            }

        def get_playlist(self, ref, limit=None):
            tell(f"youtube:playlist {ref}")
            if ref.startswith("VLPLstyle"):
                held = AGREEING[int(ref[-5:])]
                return {"title": ref, "trackCount": len(held), "thumbnails": image(ref), "tracks": [
                    song(v, duration_seconds=3, isAvailable=True, videoType="MUSIC_VIDEO_TYPE_ATV") for v in held]}
            return {"title": "French touch", "trackCount": 2, "thumbnails": image(ref),
                    "tracks": [song(v, duration_seconds=3, isAvailable=True) for v in ("dafaaaaaaa1", "jusaaaaaaa1")]}

    def download(video_id, workdir):
        tell(f"youtube:download {video_id}")
        out = os.path.join(workdir, f"{video_id}.opus")
        subprocess.run(
            ["ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
             "-ac", "2", "-c:a", "libopus", "-b:a", "128k", "-f", "ogg", "-y", out],
            check=True,
        )
        return out

    client = Client()
    yt.installed = lambda: True
    yt._client = lambda: client
    yt._download = download


def _fake(tell):
    from neezer.deezer import youtube as yt
    from neezer.providers import fake as fake_module
    from neezer.providers.fake import FakeProvider
    from neezer.providers.registry import Registry

    # What a lossless source sends, and what every client decodes.
    flac = subprocess.run(
        ["ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
         "-ac", "2", "-f", "flac", "pipe:1"], check=True, stdout=subprocess.PIPE).stdout
    fake_module.tiny_wav = lambda: flac

    class Told(FakeProvider):
        def _enter(self, method, ref=None):
            tell(f"fake:{method} {ref or ''}")
            super()._enter(method, ref)

        def search_playlists(self, query, limit=20):
            self._enter("search_playlists")
            return [{"ref": f"style{n}", "title": name.format(query.title())} for n, name in enumerate(NAMED_AFTER)]

        def fetch_cover(self, ref, size=1000):
            super().fetch_cover(ref, size)
            return _sleeve(self._track(ref)["album"]["ref"])

        def fetch_album_cover(self, ref, url=None):
            super().fetch_album_cover(ref, url)
            return _sleeve(ref)

        def fetch_artist_picture(self, ref):
            super().fetch_artist_picture(ref)
            return _sleeve(ref)

    yt.installed = lambda: False
    daft, justice = {"name": "Daft Punk", "ref": "a1"}, {"name": "Justice", "ref": "a2"}
    air = {"name": "Air", "ref": "a3"}
    more = [{"name": f"Artiste {n}", "ref": f"b{n}"} for n in range(1, 13)]

    def title(name, who, album, number):
        return {"title": name, "artists": [who], "duration": 3, "number": number,
                "album": {"name": album, "ref": f"al-{album}"}}

    catalog = {
        ref: title(name, daft, "Discovery", n) for n, (ref, name) in enumerate(VIDEOS.items(), 1)
    }
    catalog["j1"] = title("Genesis", justice, "Cross", 1)
    catalog["j2"] = title("Neverender", justice, "Hyperdrama", 1)
    catalog["n1"] = title("Nuit blanche", more[0], "Nuit", 1)
    catalog["r1"] = title("La femme d'argent", air, "Moon Safari", 1)
    mine = {"jusaaaaaaa1": "j1", "jusaaaaaaa2": "j2", "airaaaaaaa1": "r1", "autaaaaaaa1": "n1"}
    fake = Told(catalog=catalog, offers={ref: [dict(fake_module.DEFAULT_OFFER, fmt="flac")] for ref in catalog})
    fake.artists = {ref: dict(a, cover_url=f"https://img.example/{ref}.jpg") for ref, a in ((x["ref"], x) for x in (daft, justice, air, *more))}
    fake.playlists = {"mix": {"title": "French touch", "tracks": ["dafaaaaaaa1", "j1"]}}
    fake.playlists.update((f"style{n}", {"title": "", "tracks": [mine.get(v, v) for v in held]})
                          for n, held in enumerate(AGREEING))
    fake.links = {"https://fake.example/p/mix": {"provider": "fake", "kind": "playlist", "ref": "mix"}}
    fake.related = {"a1": [justice], "a2": [daft, air]}
    fake.tops = {"a1": [dict(catalog["dafaaaaaaa1"], ref="dafaaaaaaa1")], "a2": [dict(catalog["j1"], ref="j1")],
                 "a3": [dict(catalog["r1"], ref="r1")]}
    fake.releases = {"a2": [{"ref": "al-Hyperdrama", "title": "Hyperdrama", "release_date": TODAY,
                             "kind": "album", "tracks_count": 1}]}
    fake.albums = {
        f"al-{name}": {"title": name, "artists": [who], "tracks": tracks}
        for name, who, tracks in (("Hyperdrama", justice, ["j2"]), ("Discovery", daft, list(VIDEOS)),
                                  ("Cross", justice, ["j1"]), ("Moon Safari", air, ["r1"]))
    }
    Registry.load_entry_points = lambda self: self.register(fake)


def _toy(package):
    """What ``pip install`` leaves of a package of one module and one entry point."""
    shutil.copy(os.path.join(os.path.dirname(__file__), "toy_source", "sifflet.py"), os.path.join(package, "sifflet.py"))
    info = os.path.join(package, "neezer_sifflet-1.0.dist-info")
    os.makedirs(info, exist_ok=True)
    for name, text in (
        ("METADATA", "Metadata-Version: 2.1\nName: neezer-sifflet\nVersion: 1.0\n"),
        ("entry_points.txt", "[neezer.providers]\nsifflet = sifflet:Sifflet\n"),
    ):
        with open(os.path.join(info, name), "w") as fh:
            fh.write(text)
    sys.path.insert(0, package)


def main(config, source, port_file):
    import requests

    out = open(port_file + ".out", "a", buffering=1)

    def tell(line):
        out.write(line + "\n")

    def send(self, req, **_kw):
        host = urlsplit(req.url).hostname or ""
        if source == "youtube" and host.endswith(("googleusercontent.com", "ytimg.com")):
            said = requests.Response()
            said._content_consumed = True
            said.status_code, said._content = 200, _sleeve(urlsplit(req.url).path.split("=")[0])
            said.headers["Content-Type"], said.url, said.request = "image/jpeg", req.url, req
            return said
        tell(req.url)
        raise requests.ConnectionError("no network in this test")

    requests.adapters.HTTPAdapter.send = send
    {"youtube": lambda: _youtube(tell), "fake": lambda: _fake(tell), "toy": lambda: _toy(os.path.dirname(port_file))}[source]()

    from werkzeug.serving import make_server

    from neezer.config import IniConfig
    from neezer.db import User, close_connection
    from neezer.managers.user import UserManager
    from neezer.web import create_application

    app = create_application(IniConfig([config]))
    if not User.select().exists():
        UserManager.add("alice", "Zx9-corbeau-lune", admin=True)
    close_connection()  # requests have their own; this thread only serves
    server = make_server("127.0.0.1", 0, app, threaded=True)
    with open(port_file + ".tmp", "w") as fh:
        fh.write(str(server.port))
    os.replace(port_file + ".tmp", port_file)
    server.serve_forever()


if __name__ == "__main__":
    main(*sys.argv[1:])
