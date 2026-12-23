# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A public link that is cut stops the stream it already opened
(neezer/webui/cutoff.py), over a real connection and a slow reader."""

import http.client
import os
import shutil
import threading
import unittest
from unittest import mock

from werkzeug.serving import make_server

from neezer.deezer import workload
from neezer.webui import cutoff

from . import test_cast, test_playlist_share, test_track_share

SIZE = 48 * 1024 * 1024  # sparse, and far above what the sockets hold
_Playlists = test_playlist_share._PlaylistShareBase.__dict__
_Tracks = test_track_share._TrackShareBase.__dict__


class _Reading:
    """Reads the start of ``path``, does ``then``, reads what still comes."""

    def _read(self, path, then):
        server = make_server("127.0.0.1", 0, self.app, threaded=True)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=60)
        try:
            conn.request("GET", path)
            answer = conn.getresponse()
            self.assertEqual(answer.status, 200)
            got = len(answer.read(65536))
            then()
            try:
                while chunk := answer.read(1 << 20):
                    got += len(chunk)
            except (http.client.IncompleteRead, ConnectionError):
                pass
            return got
        finally:
            conn.close()
            server.shutdown()
            thread.join()
            server.server_close()

    def _stops(self, path, cut):
        with mock.patch.object(cutoff, "EVERY", 0):
            self.assertEqual(self._read(path, lambda: None), SIZE)
            self.assertLess(self._read(path, cut), SIZE)


class SharedTrackTestCase(_Reading, unittest.TestCase):
    setUp = _Tracks["setUp"]
    tearDown = _Tracks["tearDown"]
    _local_track = _Tracks["_local_track"]
    _make_link = _Tracks["_make_link"]

    @unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg")
    def test_a_revoked_title_stops(self):
        track = self._local_track("Alpha")
        os.truncate(track.path, SIZE)
        token = self._make_link(self.owner, track)["token"]

        # Whoever listens through a link keeps the night's jobs aside too.
        with mock.patch.object(workload, "_last_listen", 0.0):
            throttle = workload.Throttle(max_load=1e9)
            self.assertIsNone(throttle._blocked())
            self.app.test_client().get(f"/api/shared/track/{token}/stream?q=FLAC").close()
            self.assertEqual(throttle._blocked(), "listening")

        def cut():
            r = self.owner.delete(f"/api/track/{track.id}/share")
            self.assertLess(r.status_code, 300)

        self._stops(f"/api/shared/track/{token}/stream?q=FLAC", cut)


class SharedPlaylistTestCase(_Reading, unittest.TestCase):
    setUp = _Playlists["setUp"]
    tearDown = _Playlists["tearDown"]
    _deezer_track = _Playlists["_deezer_track"]
    _playlist = _Playlists["_playlist"]
    _make_link = _Playlists["_make_link"]

    def test_a_revoked_playlist_stops(self):
        track = self._deezer_track("7")
        os.truncate(track.path, SIZE)
        playlist = self._playlist(self.alice)
        playlist.add(track)
        playlist.save()
        for query in ("", "?q=FLAC"):
            token = self._make_link(self.owner, playlist)["token"]

            def cut():
                r = self.owner.delete(f"/api/playlist/{playlist.id}/share")
                self.assertLess(r.status_code, 300)

            with self.subTest(query=query):
                self._stops(f"/api/shared/playlist/{token}/stream/{track.id}{query}", cut)


@unittest.skipUnless(test_cast.HAS_FFMPEG, "needs ffmpeg")
class ScreenTestCase(_Reading, unittest.TestCase):
    _Cast = test_cast.CastTestCase
    _Remote = _Cast._Remote
    _login, _link, _controller = _Cast._login, _Cast._link, _Cast._controller
    setUp, tearDown = _Cast.setUp, _Cast.tearDown
    _track, _create, _token = _Cast._track, _Cast._create, _Cast._token
    _cmd, _play, _sync = _Cast._cmd, _Cast._play, _Cast._sync

    def test_a_cut_screen_stops_and_so_does_a_new_password(self):
        track = self._track("Alpha")
        os.truncate(track.path, SIZE)

        def path(link):
            self._play(link, [{"deezer_id": str(track.id), "title": "Alpha", "duration": 3}])
            m = self._sync(link).get_json()["title"]["m"]
            return f"/api/cast/{self._token(link)}/audio/{m}?q=FLAC"

        link = self._create(quality="FLAC")
        self._stops(
            path(link),
            lambda: self.assertEqual(self.owner.delete(f"/api/cast/links/{link['id']}").status_code, 204),
        )
        from neezer.db import User

        other = self._create(quality="FLAC")
        self._stops(
            path(other),
            lambda: User.update(session_epoch=User.session_epoch + 1).execute(),
        )


if __name__ == "__main__":
    unittest.main()
