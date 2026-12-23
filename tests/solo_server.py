# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A whole server on one source, in a process of its own (test_one_source.py).

``python -m tests.solo_server <config file> <source> <port file>``: the real
``create_application`` on a real configuration file, no test mode, no Deezer.
Only the network is replaced: the YouTube Music client and yt-dlp answer from
here with real Ogg Opus, ``fake`` is the provider of ``providers/fake.py``
installed as a third party's would be, and any other outbound request fails and
is written to ``<port file>.out``, so a test can say who was asked.
"""

import os
import subprocess
import sys

VIDEOS = {"dafaaaaaaa1": "One More Time", "dafaaaaaaa2": "Aerodynamic", "dafaaaaaaa3": "Voyager"}


def _youtube(tell):
    from neezer.deezer import youtube as yt

    class Client:
        def search(self, query, filter=None, limit=None, **_kw):
            tell(f"youtube:search {query}")
            return [
                {
                    "videoId": vid, "title": title, "duration_seconds": 3,
                    "artists": [{"name": "Daft Punk", "id": "UCdaft"}],
                    "album": {"name": "Discovery", "id": "MPREb_disco"}, "thumbnails": [],
                }
                for vid, title in VIDEOS.items()
            ]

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
    yt.fetch_thumbnail = lambda url: None


def _fake():
    from neezer.deezer import youtube as yt
    from neezer.providers.fake import FakeProvider
    from neezer.providers.registry import Registry

    yt.installed = lambda: False
    catalog = {
        ref: {"title": title, "artists": [{"name": "Daft Punk", "ref": "a1"}], "duration": 1,
              "album": {"name": "Discovery", "ref": "al1"}}
        for ref, title in VIDEOS.items()
    }
    Registry.load_entry_points = lambda self: self.register(FakeProvider(catalog=catalog))


def main(config, source, port_file):
    import requests

    out = open(port_file + ".out", "a", buffering=1)

    def tell(line):
        out.write(line + "\n")

    def send(self, req, **_kw):
        tell(req.url)
        raise requests.ConnectionError("no network in this test")

    requests.adapters.HTTPAdapter.send = send
    {"youtube": lambda: _youtube(tell), "fake": _fake}[source]()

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
