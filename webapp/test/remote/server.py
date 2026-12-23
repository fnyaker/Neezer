"""The remote-control bench's server (webapp/test/remote/run.mjs).

A real application on a throwaway database: an admin ("owner", whose player is
driven), a second account ("friend", whose own session a claimed link must
hand back), and a library of four short WAV tracks — WAV so the bench needs no
ffmpeg. Served by werkzeug the way `flask run` would; prints
`READY <port> <json>` once it answers and serves until its stdin closes.
"""

import io
import json
import math
import os
import shutil
import struct
import signal
import sys
import tempfile
import threading
import wave

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
sys.path.insert(0, ROOT)

import mediafile  # noqa: E402
from werkzeug.serving import make_server  # noqa: E402

from neezer.config import DefaultConfig  # noqa: E402
from neezer.db import Track  # noqa: E402
from neezer.managers.user import UserManager  # noqa: E402
from neezer.web import create_application  # noqa: E402

RATE = 22050
SECONDS = int(os.environ.get("BENCH_SECONDS", "40"))


def cover(title):
    """A sleeve with a colour of its own, for the benches that are looked at."""
    from PIL import Image, ImageDraw

    hue = {"Alpha": 215, "Bravo": 350, "Charlie": 45, "Delta": 160}.get(title, 280)
    image = Image.new("HSV", (640, 640), (hue * 255 // 360, 190, 90))
    draw = ImageDraw.Draw(image)
    for i in range(7):
        r = 420 - i * 58
        draw.ellipse((420 - r, 250 - r, 420 + r, 250 + r), fill=((hue + i * 9) * 255 // 360 % 255, 200 - i * 14, 90 + i * 24))
    out = io.BytesIO()
    image.convert("RGB").save(out, "JPEG", quality=88)
    return out.getvalue()


def tone_track(path, seconds, freq, title):
    frames = bytearray()
    for i in range(int(seconds * RATE)):
        v = int(1800 * math.sin(2 * math.pi * freq * i / RATE))
        frames += struct.pack("<hh", v, v)
    with wave.open(path, "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(bytes(frames))
    mf = mediafile.MediaFile(path)
    mf.title = title
    mf.artist = "Bench"
    mf.album = "Bench"
    mf.track = 1
    if os.environ.get("BENCH_COVERS"):
        mf.images = [mediafile.Image(cover(title), type=mediafile.ImageType.front)]
    mf.save()


def main():
    # A bench that restarts the server keeps its directory: same database, same
    # sessions, an empty memory (BENCH_DIR, removed by the bench).
    keep = os.environ.get("BENCH_DIR")
    work = keep or tempfile.mkdtemp(prefix="nsremote-")
    again = os.path.exists(os.path.join(work, "db.sqlite"))
    db = os.path.join(work, "db.sqlite")
    cache = os.path.join(work, "cache")
    archive = os.path.join(work, "archive")
    os.makedirs(cache, exist_ok=True)
    os.makedirs(os.path.join(archive, "Bench", "Bench"), exist_ok=True)

    class Config(DefaultConfig):
        def __init__(self):
            super().__init__()
            self.BASE = dict(self.BASE, database_uri="sqlite:///" + db)
            self.WEBAPP = dict(self.WEBAPP, cache_dir=cache, mount_webui=True, mount_api=True)
            self.DEEZER = dict(getattr(self, "DEEZER", {}), archive_dir=archive)

    app = create_application(Config())
    with app.app_context():
        if not again:
            UserManager.add("owner", "Owner1", admin=True)
            UserManager.add("friend", "Friend1", admin=False)
        from neezer.deezer import library, local

        root = library.get_root_folder(archive)
        tracks = []
        for k, (title, freq) in enumerate((("Alpha", 220), ("Bravo", 262), ("Charlie", 330), ("Delta", 392))):
            path = os.path.join(archive, "Bench", "Bench", f"{k}-{title}.wav")
            if not again:
                tone_track(path, SECONDS, freq, title)
            t = Track.get(Track.title == title) if again else local.import_local_file(path, root)
            tracks.append({"id": str(t.id), "title": t.title})

    server = make_server("127.0.0.1", int(os.environ.get("BENCH_PORT", "0")), app, threaded=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print("READY", server.server_port, json.dumps(tracks), flush=True)
    # The bench ends the server by closing stdin, then SIGTERM as a last resort:
    # a default SIGTERM kills Python without running the `finally` below and the
    # work directory (a database and four WAVs, ~14 MB of RAM on a tmpfs) stays.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    try:
        sys.stdin.read()
    finally:
        server.shutdown()
        if not keep:
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
