# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Audit: the Deezer session under several threads, episodes without Deezer,
and the addresses a podcast fetch refuses."""

import http.server
import os
import tempfile
import threading
import time
import unittest
from unittest import mock

import requests

from neezer.deezer import provider as provider_mod
from neezer.deezer.provider import DeezerError, DeezerProvider, TrackUnavailable

WAIT = 10.0


def _provider():
    return DeezerProvider("arl", tempfile.gettempdir())


class ReloginTestCase(unittest.TestCase):
    def test_threads_failing_together_log_in_once(self):
        """An expired licence token fails every worker at the same moment."""
        p = _provider()
        old, new = object(), object()
        p._dz = old
        logins = []
        barrier = threading.Barrier(4)

        def relogin():
            logins.append(1)
            time.sleep(0.05)
            p._dz = new
            return new

        def once(sng_id, quality):
            if p._dz is old:
                try:
                    barrier.wait(1.0)
                except threading.BrokenBarrierError:
                    pass
                raise TrackUnavailable("no source (stale token)")
            return ("http://x/%s" % sng_id, "FLAC", {}, sng_id)

        p.relogin = relogin
        p._resolve_once = once
        out, errors = [], []

        def run(i):
            try:
                out.append(p.resolve(str(i)))
            except Exception as exc:  # recorded, asserted below
                errors.append(exc)

        threads = [threading.Thread(target=run, args=(i,)) for i in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(WAIT)
        self.assertEqual(errors, [])
        self.assertEqual(len(out), 4)
        self.assertEqual(len(logins), 1, "every failing thread logged in again")

    def test_a_verdict_from_the_stale_session_is_asked_again(self):
        """The attempt ran on the old session; another thread re-logged in
        while it was in flight. The new session has said nothing yet."""
        p = _provider()
        old, new = object(), object()
        p._dz = old
        asked = []

        def once(sng_id, quality):
            asked.append(p._dz)
            if len(asked) == 1:
                # ... and meanwhile the other thread's re-login completes.
                p._dz = new
                p._relogin_dz = new
                p._last_relogin = time.monotonic()
                raise TrackUnavailable("no source (stale token)")
            return ("http://x/1", "FLAC", {}, sng_id)

        p._resolve_once = once
        p.relogin = lambda: self.fail("the other thread already re-logged in")
        self.assertEqual(p.resolve("1")[0], "http://x/1")
        self.assertEqual(asked, [old, new])

    def test_a_verdict_from_the_fresh_session_is_final(self):
        p = _provider()
        new = object()
        p._dz = p._relogin_dz = new
        p._last_relogin = time.monotonic()
        p._resolve_once = mock.Mock(side_effect=TrackUnavailable("gone"))
        p.relogin = lambda: self.fail("a fresh session already said so")
        with self.assertRaises(TrackUnavailable):
            p.resolve("1")
        self.assertEqual(p._resolve_once.call_count, 1)

    def test_a_timeout_on_the_retry_is_not_a_raw_socket_error(self):
        p = _provider()
        new = object()
        p._dz = object()
        calls = []

        def once(sng_id, quality):
            calls.append(1)
            if len(calls) == 1:
                raise DeezerError("token expired")
            raise requests.Timeout("gateway timed out")

        p._resolve_once = once
        p.relogin = lambda: new
        with self.assertRaises(DeezerError) as ctx:
            p.resolve("1")
        self.assertNotIsInstance(ctx.exception, TrackUnavailable)
        self.assertIn("cannot reach Deezer", str(ctx.exception))
        self.assertEqual(len(calls), 2)


class SessionReadTestCase(unittest.TestCase):
    def test_a_session_dropped_between_the_check_and_the_return(self):
        session = object()

        class Racy(DeezerProvider):
            reads = 0

            @property
            def _dz(self):
                # First read: the session. Every later one: another thread's
                # re-login has just dropped it.
                type(self).reads += 1
                return session if type(self).reads == 1 else None

            @_dz.setter
            def _dz(self, value):
                pass

        p = Racy("arl", tempfile.gettempdir())
        Racy.reads = 0
        self.assertIs(p.dz, session)


class EpisodeWithoutDeezerTestCase(unittest.TestCase):
    def test_an_episode_is_fetched_with_deezer_down(self):
        p = _provider()
        # Deezer is down: any login attempt fails.
        p._login_retry_at = time.monotonic() + 600
        p._login_error = ("network", "connection refused")
        seen = {}

        class Resp:
            is_redirect = is_permanent_redirect = False
            headers = {}

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

            def raise_for_status(self):
                pass

            def iter_content(self, n):
                yield b"ID3\x03" + b"\x00" * 64

        class Session:
            def close(self):
                pass

        def open_validated(url, headers, timeout):
            seen["headers"] = headers
            return Session(), Resp()

        p._open_validated = open_validated
        body = b"".join(p.iter_episode("https://cdn.example.org/e.mp3"))
        self.assertTrue(body.startswith(b"ID3"))
        self.assertIn("Mozilla", seen["headers"]["User-Agent"])


class EndlessEpisodeTestCase(unittest.TestCase):
    """A real host on a socket that never ends its answer: a live radio named by
    a feed, or a hostile one. It used to fill the disk."""

    CAP = 1 << 20

    def _fetch(self, length=None):
        sent = [0]

        class Host(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                self.send_response(200)
                if length:
                    self.send_header("Content-Length", str(length))
                self.end_headers()
                try:
                    self.wfile.write(b"ID3\x03")
                    # Ends by itself well past the cap, so the old code fails
                    # the test instead of filling the disk here.
                    while sent[0] < 40 * EndlessEpisodeTestCase.CAP:
                        self.wfile.write(bytes(65536))
                        sent[0] += 65536
                except OSError:
                    pass  # the client left, as it should

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Host)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        url = f"http://127.0.0.1:{server.server_port}/e.mp3"
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(provider_mod, "MAX_EPISODE_BYTES", self.CAP, create=True), \
                mock.patch.object(provider_mod, "check_public_url", lambda u: ["127.0.0.1"]):
            with self.assertRaises(DeezerError) as caught:
                _provider().download_episode_to(url, os.path.join(tmp, "e.mp3"))
            self.assertEqual(os.listdir(tmp), [], "nothing is left behind")
        self.assertIn("more than an episode", str(caught.exception))

    def test_a_host_that_never_ends_is_cut(self):
        self._fetch()

    def test_an_announced_size_past_the_cap_is_refused(self):
        self._fetch(length=self.CAP * 50)


class PublicAddressTestCase(unittest.TestCase):
    def _check(self, address):
        with mock.patch.object(provider_mod, "resolve_addresses", lambda host, port: [address]):
            return provider_mod.check_public_url("https://feeds.example.org/e.mp3")

    def test_the_carrier_nat_and_tailscale_range_is_refused(self):
        for address in ("100.64.1.2", "100.100.100.100", "100.127.255.254"):
            with self.subTest(address=address):
                with self.assertRaises(DeezerError):
                    self._check(address)

    def test_the_usual_private_addresses_stay_refused(self):
        for address in ("127.0.0.1", "10.0.0.5", "169.254.169.254", "192.168.1.1", "::1", "fd00::1"):
            with self.subTest(address=address):
                with self.assertRaises(DeezerError):
                    self._check(address)

    def test_a_public_address_passes(self):
        self.assertEqual(self._check("93.184.216.34"), ["93.184.216.34"])
        self.assertEqual(self._check("2606:2800:220:1::1"), ["2606:2800:220:1::1"])


if __name__ == "__main__":
    unittest.main()
