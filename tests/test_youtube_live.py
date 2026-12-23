# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A YouTube first play is heard while yt-dlp downloads it (#518).

The first play used to send nothing until the whole download, the remux, the
tags and the thumbnail were done: 10 to 40 s of silence on a slow fetch, long
enough for a reverse proxy to answer its own 502 and for a friend driving the
player from the remote to see a tap that did nothing.

The stand-in below writes the way yt-dlp's HTTP downloader does
(``downloader/http.py``): one ``<file>.part`` written block after block, a
progress hook called after each block with ``tmpfilename`` and the format's
``info_dict``, a guaranteed ``finished`` call, then the rename and the
``FFmpegExtractAudio`` remux to ``.opus``. The audio is a real WebM/Opus file
written by ffmpeg, so the remux on the way out runs on the real thing.
Assertions are on events (the first bytes left before the download ended) and
counts (one download), not on clocks; the times are printed for the PR.
"""

import os
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest import mock

from neezer.db import Track
from neezer.deezer import youtube as yt

from . import test_youtube as _ty

VIDEO = "fa5IWHDbftI"


def _webm(seconds=20, kbps=128) -> bytes:
    """What YouTube's format 251 is: Opus in WebM."""
    return subprocess.run(
        [
            "ffmpeg", "-v", "error", "-nostdin", "-f", "lavfi",
            "-i", f"sine=frequency=440:duration={seconds}",
            "-ac", "2", "-c:a", "libopus", "-b:a", f"{kbps}k", "-f", "webm", "pipe:1",
        ],
        check=True,
        capture_output=True,
    ).stdout


def _decoded_seconds(body: bytes) -> float:
    """How much audio an Ogg body really holds, decoded by ffmpeg."""
    pcm = subprocess.run(
        ["ffmpeg", "-v", "error", "-nostdin", "-i", "pipe:0", "-f", "s16le",
         "-ac", "2", "-ar", "48000", "pipe:1"],
        input=body,
        check=True,
        capture_output=True,
    ).stdout
    return len(pcm) / (48000 * 2 * 2)


class BroadcastTestCase(unittest.TestCase):
    """A broadcast on air has no end: it is refused before a byte is fetched.
    The stand-in applies ``match_filter`` where yt-dlp does (``process_info``:
    a refused video is returned without having been downloaded)."""

    def download(self, info):
        fetched = []

        class YoutubeDL:
            def __init__(self, opts):
                self.opts = opts

            def __enter__(self):
                return self

            def __exit__(self, *_exc):
                return False

            def extract_info(self, url, download):
                refuse = self.opts.get("match_filter") or (lambda *_a, **_k: None)
                if refuse(info, incomplete=False) is None:
                    path = os.path.join(workdir, f"{VIDEO}.opus")
                    with open(path, "wb") as fh:
                        fh.write(b"OggS")
                    fetched.append(path)
                    return dict(info, requested_downloads=[{"filepath": path}])
                return info

        with tempfile.TemporaryDirectory() as workdir, mock.patch.dict(
            sys.modules, {"yt_dlp": types.SimpleNamespace(YoutubeDL=YoutubeDL)}
        ):
            try:
                yt._download(VIDEO, workdir)
            except yt.YoutubeError as exc:
                return fetched, exc
        return fetched, None

    def test_a_broadcast_on_air_is_refused_and_its_recording_is_not(self):
        fetched, refused = self.download({"id": VIDEO, "is_live": True, "live_status": "is_live"})
        self.assertEqual(fetched, [])
        self.assertIn("live", str(refused))
        fetched, refused = self.download({"id": VIDEO, "is_live": False, "live_status": "was_live"})
        self.assertEqual((len(fetched), refused), (1, None))


@unittest.skipUnless(_ty.HAS_FFMPEG, "needs ffmpeg")
class LiveFirstPlayTestCase(_ty.YoutubeTestCase):
    SECONDS = 20
    BLOCK = 16384
    DELAY = 0.1  # per block: a 20 s title arrives in about 2 s

    def setUp(self):
        super().setUp()
        self.data = _webm(self.SECONDS)
        self.download_ended = threading.Event()
        self.started_at = None
        self.ended_at = None

    def _slow_download(self, fail_at=None, gate=None):
        def download(video_id, workdir):
            self.downloads.append(video_id)
            self.started_at = time.monotonic()
            hook = yt.progress_hook()
            part = os.path.join(workdir, f"{video_id}.webm.part")
            info = {"acodec": "opus", "ext": "webm", "abr": 128, "format_id": "251"}
            with open(part, "wb") as fh:
                for at in range(0, len(self.data), self.BLOCK):
                    if fail_at is not None and at >= fail_at:
                        raise Exception("HTTP Error 403: Forbidden")
                    block = self.data[at : at + self.BLOCK]
                    fh.write(block)
                    fh.flush()
                    if hook is not None:
                        hook({
                            "status": "downloading",
                            "tmpfilename": part,
                            "filename": part[: -len(".part")],
                            "downloaded_bytes": at + len(block),
                            "total_bytes": len(self.data),
                            "info_dict": info,
                        })
                    if gate is not None and at == 0:
                        gate.wait(10)
                    time.sleep(self.DELAY)
            if hook is not None:
                hook({
                    "status": "finished",
                    "filename": part[: -len(".part")],
                    "downloaded_bytes": len(self.data),
                    "total_bytes": len(self.data),
                    "info_dict": info,
                })
            self.ended_at = time.monotonic()
            self.download_ended.set()
            webm = part[: -len(".part")]
            os.replace(part, webm)
            out = os.path.join(workdir, f"{video_id}.opus")
            subprocess.run(
                ["ffmpeg", "-v", "error", "-nostdin", "-i", webm, "-c:a", "copy",
                 "-f", "ogg", "-y", out],
                check=True,
            )
            os.remove(webm)
            return out

        p = _ty.mock.patch.object(yt, "_download", download)
        p.start()
        self.addCleanup(p.stop)

    def _wait_archived(self, live):
        with live.cond:
            while not live.done:
                live.cond.wait(1.0)

    def test_the_first_bytes_leave_before_the_download_ends(self):
        self._slow_download()
        self._login()
        tid = self._search()[0]["deezer_id"]
        asked = time.monotonic()
        rv = self.client.get(f"/api/stream/{tid}", buffered=False)
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.mimetype, "audio/ogg")
        self.assertEqual(rv.headers.get("Accept-Ranges"), "none")
        self.assertIsNone(rv.headers.get("Content-Length"))
        live = yt.live_fetch(VIDEO)
        self.assertIsNotNone(live, "the fetch is running")
        chunks = iter(rv.response)
        first = next(chunks)
        first_at = time.monotonic()
        self.assertFalse(
            self.download_ended.is_set(), "the first bytes left before the download ended"
        )
        self.assertEqual(first[:4], b"OggS", "Ogg on the way out, never WebM")
        body = first + b"".join(chunks)
        rv.close()
        self._wait_archived(live)
        seconds = _decoded_seconds(body)
        print(
            f"\nMEASURE live first play: first bytes {first_at - asked:.2f} s after the "
            f"ask, download {self.ended_at - self.started_at:.2f} s, body {len(body)} B "
            f"= {seconds:.2f} s of audio"
        )
        self.assertAlmostEqual(seconds, self.SECONDS, delta=0.1)
        self.assertEqual(self.downloads, [VIDEO], "one download")
        with self.app.app_context():
            row = Track.get_by_id(tid)
            self.assertTrue(os.path.isfile(row.path), "archived once, for good")
            self.assertTrue(row.path.endswith(".opus"))
        # The next play is the file on disk, with a length and byte ranges.
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.headers.get("Accept-Ranges"), "bytes")
        rv.close()
        self.assertEqual(self.downloads, [VIDEO])

    def test_a_second_listener_joins_the_running_fetch(self):
        gate = threading.Event()
        self._slow_download(gate=gate)
        self._login()
        tid = self._search()[0]["deezer_id"]
        one = self.client.get(f"/api/stream/{tid}", buffered=False)
        live = yt.live_fetch(VIDEO)
        two = self.client.get(f"/api/stream/{tid}", buffered=False)
        self.assertIs(yt.live_fetch(VIDEO), live, "the same fetch")
        gate.set()
        bodies = [b"".join(rv.response) for rv in (one, two)]
        for rv in (one, two):
            rv.close()
        self._wait_archived(live)
        self.assertEqual(self.downloads, [VIDEO], "two listeners, one download")
        for body in bodies:
            self.assertAlmostEqual(_decoded_seconds(body), self.SECONDS, delta=0.1)

    def test_a_fetch_that_breaks_cuts_the_body_and_the_retry_is_told_why(self):
        self._slow_download(fail_at=len(self.data) // 2)
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}", buffered=False)
        self.assertEqual(rv.status_code, 200)
        live = yt.live_fetch(VIDEO)
        got = []
        with self.assertRaises(RuntimeError, msg="a cut, never an end that looks complete"):
            for chunk in rv.response:
                got.append(chunk)
        rv.close()
        self._wait_archived(live)
        self.assertTrue(got, "the first half was heard")
        # The player's retry: the failure is remembered, answered at once with
        # its cause, and YouTube is not asked again.
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 502)
        self.assertEqual(rv.headers.get("X-NS-Error"), "youtube-unreachable")
        self.assertEqual(self.downloads, [VIDEO])
        with self.app.app_context():
            self.assertFalse(os.path.isfile(Track.get_by_id(tid).path), "nothing half-archived")

    def test_a_part_renamed_before_it_is_opened_waits_for_the_published_file(self):
        # The download ends between the route's two looks: the `.part` is
        # already renamed when the reader opens it. The route must wait for the
        # archive to be published, not serve a path that does not exist yet.
        publish = threading.Event()

        def download(video_id, workdir):
            self.downloads.append(video_id)
            hook = yt.progress_hook()
            part = os.path.join(workdir, f"{video_id}.webm.part")
            webm = part[: -len(".part")]
            with open(webm, "wb") as fh:  # written AND renamed before any hook
                fh.write(self.data)
            info = {"acodec": "opus", "ext": "webm", "abr": 128}
            hook({"status": "downloading", "tmpfilename": part, "filename": webm,
                  "downloaded_bytes": len(self.data), "total_bytes": len(self.data),
                  "info_dict": info})
            hook({"status": "finished", "filename": webm, "downloaded_bytes": len(self.data),
                  "total_bytes": len(self.data), "info_dict": info})
            publish.wait(10)  # the remux and the tags are slow
            out = os.path.join(workdir, f"{video_id}.opus")
            subprocess.run(
                ["ffmpeg", "-v", "error", "-nostdin", "-i", webm, "-c:a", "copy",
                 "-f", "ogg", "-y", out],
                check=True,
            )
            return out

        p = _ty.mock.patch.object(yt, "_download", download)
        p.start()
        self.addCleanup(p.stop)
        self._login()
        tid = self._search()[0]["deezer_id"]
        threading.Timer(0.3, publish.set).start()
        rv = self.client.get(f"/api/stream/{tid}")
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(rv.headers.get("Accept-Ranges"), "bytes", "the published file")
        self.assertAlmostEqual(_decoded_seconds(rv.get_data()), self.SECONDS, delta=0.1)
        rv.close()
        self.assertEqual(self.downloads, [VIDEO])

    def test_less_asked_than_the_source_is_encoded_down_on_the_way(self):
        self._slow_download()
        self._login()
        tid = self._search()[0]["deezer_id"]
        rv = self.client.get(f"/api/stream/{tid}?q=OPUS_64", buffered=False)
        self.assertEqual(rv.status_code, 200)
        live = yt.live_fetch(VIDEO)
        body = b"".join(rv.response)
        rv.close()
        self._wait_archived(live)
        seconds = _decoded_seconds(body)
        kbps = len(body) * 8 / seconds / 1000
        print(f"\nMEASURE live OPUS_64 of a 128 kbit/s source: {kbps:.0f} kbit/s")
        self.assertLess(kbps, 100, "re-encoded to what was asked")
        self.assertAlmostEqual(seconds, self.SECONDS, delta=0.1)


# Only the tests above run here: the inherited ones already ran in test_youtube.
for _name in dir(_ty.YoutubeTestCase):
    if _name.startswith("test_"):
        setattr(LiveFirstPlayTestCase, _name, None)
del _name

if __name__ == "__main__":
    unittest.main()
