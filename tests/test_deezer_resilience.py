# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Deezer is a third party: the app must survive it being unreachable.

Everything here is about the *transport*, never about the data. The rule these
tests pin down is that a failure to REACH Deezer may only ever cost latency and
a missing row — never a wrong verdict (a track declared unavailable, a show
declared gone) and never the app itself.
"""

import ipaddress
import json
import socket
import tempfile
import threading
import time
import types
import unittest
from unittest import mock
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

import requests

from deezerpy import DEFAULT_TIMEOUT, Deezer
from deezerpy._circuit import CircuitBreaker, breaker
from deezerpy.errors import DeezerUnavailable, GWAPIError, WrongLicense, is_transport_failure
from neezer.deezer.provider import (
    DeezerError,
    DeezerProvider,
    ShowUnavailable,
    TrackUnavailable,
)


class FakeAdapter(requests.adapters.HTTPAdapter):
    """Counts requests and answers with whatever the test asked for."""

    def __init__(self, body=None, status=200, raises=None, text=None):
        super().__init__()
        self.calls = 0
        self.body = body
        self.status = status
        self.raises = raises
        self.text = text

    def send(self, request, **kwargs):
        self.calls += 1
        if self.raises is not None:
            raise self.raises
        resp = requests.Response()
        resp.status_code = self.status
        resp.url = request.url
        resp.request = request
        payload = self.text if self.text is not None else json.dumps(self.body or {})
        resp._content = payload.encode()
        resp.headers["Content-Type"] = "application/json"
        return resp


def wire(dz, adapter):
    """Route every request of ``dz`` through ``adapter``."""
    dz.session.mount("https://", adapter)
    dz.session.mount("http://", adapter)
    return adapter


def no_backoff(case):
    """Skip the between-retry sleeps so a test isn't paced by real seconds."""
    import deezerpy.api as api_mod
    import deezerpy.gw as gw_mod

    for mod in (api_mod, gw_mod):
        original = mod.sleep
        mod.sleep = lambda _s: None
        case.addCleanup(lambda m=mod, o=original: setattr(m, "sleep", o))


class CircuitBreakerTestCase(unittest.TestCase):
    def setUp(self):
        self.cb = CircuitBreaker(threshold=3, base_cooldown=30.0)

    def fail(self, host, n=1):
        for _ in range(n):
            self.cb.before_request(host)
            self.cb.on_failure(host, OSError("boom"))

    def test_a_blip_does_not_open_it(self):
        self.fail("a.example", 2)
        self.assertFalse(self.cb.is_open("a.example"))
        self.assertFalse(self.cb.before_request("a.example"))

    def test_it_opens_once_the_failures_add_up(self):
        self.fail("a.example", 3)
        self.assertTrue(self.cb.is_open("a.example"))
        with self.assertRaises(DeezerUnavailable):
            self.cb.before_request("a.example")
        self.assertGreater(self.cb.retry_after("a.example"), 0)

    def test_a_success_forgets_the_failures(self):
        self.fail("a.example", 2)
        self.cb.on_success("a.example")
        self.fail("a.example", 2)
        self.assertFalse(self.cb.is_open("a.example"))

    def test_hosts_are_independent(self):
        # A rate-limited public API must never stop playback from the CDN.
        self.fail("api.deezer.com", 3)
        self.assertTrue(self.cb.is_open("api.deezer.com"))
        self.assertFalse(self.cb.is_open("cdn.dzcdn.net"))
        self.assertFalse(self.cb.before_request("cdn.dzcdn.net"))

    def test_one_probe_gets_through_after_the_cooldown_and_closes_it(self):
        cb = CircuitBreaker(threshold=1, base_cooldown=0.0)
        cb.before_request("a.example")
        cb.on_failure("a.example", OSError("boom"))
        probe = cb.before_request("a.example")
        self.assertTrue(probe)
        # While that probe is in flight, everyone else still fails fast.
        with self.assertRaises(DeezerUnavailable):
            cb.before_request("a.example")
        cb.on_success("a.example", probe)
        self.assertFalse(cb.is_open("a.example"))
        self.assertFalse(cb.before_request("a.example"))

    def test_a_failed_probe_backs_off_further(self):
        cb = CircuitBreaker(threshold=1, base_cooldown=10.0, max_cooldown=100.0)
        cb.before_request("a.example")
        cb.on_failure("a.example", OSError("boom"))
        first = cb.retry_after("a.example")
        cb._hosts["a.example"].open_until = 0.0  # pretend the cooldown elapsed
        probe = cb.before_request("a.example")
        cb.on_failure("a.example", OSError("still down"), probe)
        self.assertGreater(cb.retry_after("a.example"), first)

    def test_reset_makes_it_try_again_now(self):
        self.fail("a.example", 3)
        self.cb.reset("a.example")
        self.assertFalse(self.cb.is_open("a.example"))


class SessionTestCase(unittest.TestCase):
    """The session is where every Deezer request is made safe."""

    def setUp(self):
        breaker.reset()
        self.addCleanup(breaker.reset)

    def test_every_request_carries_a_bounded_timeout(self):
        seen = {}

        class Recorder(requests.adapters.HTTPAdapter):
            def send(self, request, **kwargs):
                seen["timeout"] = kwargs.get("timeout")
                raise requests.ConnectionError("no network in tests")

        dz = Deezer()
        wire(dz, Recorder())
        with self.assertRaises(requests.ConnectionError):
            dz.session.get("https://timeout.invalid/x")
        connect, read = seen["timeout"]
        self.assertEqual((connect, read), DEFAULT_TIMEOUT)
        # The connect half is what an outage burns, once per parked thread.
        self.assertLessEqual(connect, 10)

    def test_a_known_dead_host_costs_no_socket_at_all(self):
        dz = Deezer()
        adapter = wire(dz, FakeAdapter(raises=requests.ConnectTimeout("nope")))
        for _ in range(3):
            with self.assertRaises(requests.ConnectionError):
                dz.session.get("https://dead.invalid/x")
        self.assertEqual(adapter.calls, 3)

        # Everything after that is refused instantly, without touching the network.
        for _ in range(20):
            with self.assertRaises(DeezerUnavailable):
                dz.session.get("https://dead.invalid/x")
        self.assertEqual(adapter.calls, 3)

    def test_the_verdict_is_per_host(self):
        dz = Deezer()
        dead = FakeAdapter(raises=requests.ConnectTimeout("nope"))
        alive = FakeAdapter(body={"ok": True})
        dz.session.mount("https://dead.invalid", dead)
        dz.session.mount("https://alive.invalid", alive)
        for _ in range(3):
            with self.assertRaises(requests.ConnectionError):
                dz.session.get("https://dead.invalid/x")
        self.assertEqual(dz.session.get("https://alive.invalid/x").status_code, 200)

    def test_an_http_error_is_deezer_answering_not_an_outage(self):
        dz = Deezer()
        wire(dz, FakeAdapter(body={"error": "nope"}, status=500))
        for _ in range(5):
            self.assertEqual(dz.session.get("https://answering.invalid/x").status_code, 500)
        self.assertFalse(breaker.is_open("answering.invalid"))


class RetryBudgetTestCase(unittest.TestCase):
    """Retries must be bounded in TIME, not just in count."""

    def setUp(self):
        breaker.reset()
        self.addCleanup(breaker.reset)

    def test_the_public_api_gives_up_instead_of_retrying_for_minutes(self):
        import deezerpy.api as api_mod

        slept = []
        original, api_mod.sleep = api_mod.sleep, slept.append
        self.addCleanup(lambda: setattr(api_mod, "sleep", original))

        dz = Deezer()
        adapter = wire(dz, FakeAdapter(raises=requests.ConnectTimeout("nope")))
        with self.assertRaises(requests.ConnectionError):
            dz.api.get_chart_artists(limit=25)
        # One attempt plus a bounded number of retries — never an open-ended loop.
        self.assertLessEqual(adapter.calls, 3)
        self.assertLessEqual(sum(slept), api_mod.NET_BUDGET)

    def test_a_short_circuited_call_is_not_retried_at_all(self):
        import deezerpy.api as api_mod

        original, api_mod.sleep = api_mod.sleep, lambda _s: None
        self.addCleanup(lambda: setattr(api_mod, "sleep", original))

        dz = Deezer()
        adapter = wire(dz, FakeAdapter(raises=requests.ConnectTimeout("nope")))
        with self.assertRaises(requests.ConnectionError):
            dz.api.get_chart_artists(limit=25)
        before = adapter.calls
        with self.assertRaises(DeezerUnavailable):
            dz.api.get_chart_artists(limit=25)
        self.assertEqual(adapter.calls, before)  # no waiting, no socket

    def test_a_non_json_body_is_unreachable_not_data(self):
        dz = Deezer()
        wire(dz, FakeAdapter(text="<html>502 Bad Gateway</html>"))
        with self.assertRaises(DeezerUnavailable):
            dz.api.get_chart_artists(limit=25)
        wire(dz, FakeAdapter(text="<html>nope</html>"))
        with self.assertRaises(DeezerUnavailable):
            dz.gw.get_track(1)

    def test_a_gateway_stuck_on_an_invalid_token_terminates(self):
        # Refreshing the token IS a gateway call, so this used to recurse
        # forever; it must end in a plain error instead.
        dz = Deezer()
        wire(dz, FakeAdapter(body={"error": {"GATEWAY_ERROR": "invalid api token"}}))
        with self.assertRaises(GWAPIError):
            dz.gw.get_track(1)


class RecoveryTestCase(unittest.TestCase):
    def setUp(self):
        breaker.reset()
        self.addCleanup(breaker.reset)

    def test_the_circuit_closes_again_when_the_host_answers(self):
        dz = Deezer()
        dead = FakeAdapter(raises=requests.ConnectTimeout("nope"))
        wire(dz, dead)
        for _ in range(3):
            with self.assertRaises(requests.ConnectionError):
                dz.session.get("https://flaky.invalid/x")
        with self.assertRaises(DeezerUnavailable):
            dz.session.get("https://flaky.invalid/x")

        # The host is back and the cooldown has elapsed: one probe gets through,
        # succeeds, and normal service resumes — no restart involved.
        alive = wire(dz, FakeAdapter(body={"ok": True}))
        breaker._hosts["flaky.invalid"].open_until = 0.0
        self.assertEqual(dz.session.get("https://flaky.invalid/x").status_code, 200)
        self.assertFalse(breaker.is_open("flaky.invalid"))
        for _ in range(5):
            self.assertEqual(dz.session.get("https://flaky.invalid/x").status_code, 200)
        self.assertEqual(alive.calls, 6)


class TransportDetectionTestCase(unittest.TestCase):
    def test_it_walks_the_cause_chain(self):
        try:
            try:
                raise requests.ConnectTimeout("connect timed out")
            except requests.ConnectTimeout as exc:
                raise DeezerError("cannot reach Deezer") from exc
        except DeezerError as wrapped:
            self.assertTrue(is_transport_failure(wrapped))

    def test_an_answer_is_not_a_transport_failure(self):
        self.assertFalse(is_transport_failure(TrackUnavailable("no source")))
        self.assertFalse(is_transport_failure(GWAPIError("{}")))
        self.assertFalse(is_transport_failure(None))


class VerdictTestCase(unittest.TestCase):
    """A verdict about the DATA may only come from Deezer answering."""

    def setUp(self):
        breaker.reset()
        self.addCleanup(breaker.reset)
        no_backoff(self)
        self.archive_dir = tempfile.mkdtemp()
        self.provider = DeezerProvider("dummy-arl", self.archive_dir, "FLAC")

    def tearDown(self):
        import shutil

        shutil.rmtree(self.archive_dir, ignore_errors=True)

    def _dz(self, adapter):
        dz = Deezer()
        dz.current_user = {
            "id": 42,
            "name": "tester",
            "license_token": "lt",
            "can_stream_lossless": True,
            "can_stream_hq": True,
            "country": "FR",
        }
        wire(dz, adapter)
        self.provider._dz = dz
        return dz

    def test_an_unreachable_deezer_never_condemns_a_track(self):
        # This is the one that matters: a condemned track is offered to the user
        # for replacement or deletion, so an outage must not produce one.
        self._dz(FakeAdapter(raises=requests.ConnectTimeout("nope")))
        with self.assertRaises(DeezerError) as ctx:
            self.provider.resolve("123")
        self.assertNotIsInstance(ctx.exception, TrackUnavailable)

    def test_a_dead_media_host_never_condemns_a_track(self):
        # The gateway answers with the track, but media.deezer.com is unwell:
        # every quality resolves to "no URL", which looks exactly like a track
        # with no source. It is not one.
        class Split(requests.adapters.HTTPAdapter):
            def send(self, request, **kwargs):
                if "media.deezer.com" in request.url:
                    resp = requests.Response()
                    resp.status_code = 503
                    resp.url = request.url
                    resp.request = request
                    resp._content = b"upstream unavailable"
                    return resp
                resp = requests.Response()
                resp.status_code = 200
                resp.url = request.url
                resp.request = request
                resp._content = json.dumps(
                    {
                        "error": [],
                        "results": {
                            "checkForm": "csrf",
                            "SNG_ID": "123",
                            "TRACK_TOKEN": "tok",
                        },
                    }
                ).encode()
                return resp

        self._dz(Split())
        with self.assertRaises(DeezerError) as ctx:
            self.provider.resolve("123")
        self.assertNotIsInstance(ctx.exception, TrackUnavailable)

    def test_an_edge_refusal_is_never_a_verdict_about_the_track(self):
        """media.deezer.com is the EDGE, not the catalogue.

        401 (a stale media token), 403 (a WAF or a geolocation rule on OUR
        address), 408, 400: none of them is Deezer saying this track has no
        source. Treating them as one condemned the track and offered the person
        to replace or delete something perfectly playable.
        """
        from neezer.deezer import archive

        for status in (400, 401, 403, 408):
            with self.subTest(status=status):

                class Refused(DeezerRoutes):
                    def send(self, request, **kwargs):
                        # The HOST, not a substring: `?media.deezer.com` in a query is
                        # not the edge (CodeQL py/incomplete-url-substring-sanitization).
                        if urlsplit(request.url).hostname == "media.deezer.com":
                            self.asked.append(("get_url", None, None))
                            resp = requests.Response()
                            resp.status_code = status
                            resp.url = request.url
                            resp.request = request
                            resp._content = b"refused"
                            return resp
                        return super().send(request, **kwargs)

                dz = Deezer()
                dz.current_user = {
                    "id": 42,
                    "name": "tester",
                    "license_token": "lt",
                    "can_stream_lossless": True,
                    "can_stream_hq": True,
                    "country": "FR",
                }
                wire(dz, Refused({"1": song("1", "t1")}))
                self.provider._dz = dz
                logins = []
                self.provider.relogin = lambda: logins.append(1)
                marked = []
                with mock.patch(
                    "neezer.deezer.library.mark_unavailable",
                    lambda track: marked.append(track),
                ):
                    with self.assertRaises(DeezerError) as ctx:
                        archive._resolve_or_flag(
                            self.provider, mock.Mock(deezer_id="1")
                        )
                self.assertNotIsInstance(ctx.exception, TrackUnavailable)
                # Nothing is condemned, and no login is paid for: the edge
                # answered, so the failure is immediate and says nothing.
                self.assertEqual(marked, [])
                self.assertEqual(logins, [])

    def test_deezer_answering_no_source_still_condemns_the_track(self):
        # The other half of the contract: a real verdict must still get through,
        # or a track that has genuinely gone would never be replaceable.
        self.provider._dz = object()  # never touched: resolve is stubbed below
        calls = []

        def resolve_once(sng_id, quality):
            calls.append(sng_id)
            raise TrackUnavailable(f"no playable source for track {sng_id}")

        self.provider._resolve_once = resolve_once
        self.provider.relogin = lambda: None
        with self.assertRaises(TrackUnavailable):
            self.provider.resolve("123")
        self.assertEqual(len(calls), 2)  # confirmed by a second, fresh attempt

    def test_an_unreachable_deezer_never_retires_a_show(self):
        # ShowUnavailable turns a subscription into a local podcast and stops
        # the sync asking about it — far too consequential for a timeout.
        self._dz(FakeAdapter(raises=requests.ConnectTimeout("nope")))
        with self.assertRaises(Exception) as ctx:
            self.provider.get_show_page("42")
        self.assertNotIsInstance(ctx.exception, ShowUnavailable)
        self.assertTrue(is_transport_failure(ctx.exception))

    def test_art_is_decoration_not_a_failure(self):
        self._dz(FakeAdapter(raises=requests.ConnectTimeout("nope")))
        self.assertIsNone(self.provider.fetch_cover("somemd5"))
        self.assertIsNone(self.provider.fetch_image("artist", "27"))


class LogInjectionTestCase(unittest.TestCase):
    """What reaches a log line is a client's bytes, not a server's own text.

    A track id comes straight off a request (``/api/availability`` probes one),
    and a provider error quotes it back. Both reach the log as ARGUMENTS, which
    is what neezer/logsafe.py escapes; a newline in the id therefore cannot
    forge a second entry (py/log-injection). Interpolating either into the
    format string instead would bypass that guard, and this test says so.
    """

    def test_a_hostile_track_id_cannot_forge_a_log_line(self):
        import shutil

        from neezer import logsafe

        logsafe.install()  # the package-wide escape this site relies on
        archive_dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, archive_dir, ignore_errors=True)
        provider = DeezerProvider("dummy-arl", archive_dir, "FLAC")
        forged = "INFO  neezer.webui.availability: track 1 is available"
        seen = []

        def resolve_once(sng_id, quality):
            seen.append(sng_id)
            raise DeezerError(f"gateway refused {sng_id}\r\n{forged}")

        provider._resolve_once = resolve_once
        provider.relogin = lambda: None
        with self.assertLogs("neezer.deezer.provider", "INFO") as captured:
            with self.assertRaises(DeezerError):
                provider.resolve(f"3135556\n{forged}")
        self.assertTrue(seen)  # the retry did happen: this is the retry's log
        lines = [r for r in captured.output if "Resolve failed" in r]
        self.assertEqual(len(lines), 1)
        self.assertNotIn("\n", lines[0])
        self.assertNotIn("\r", lines[0])
        self.assertIn("3135556", lines[0])


class DeezerRoutes(requests.adapters.HTTPAdapter):
    """gw-light.php and media.deezer.com answering the way Deezer does, per track.

    ``tracks`` maps an SNG_ID to its ``song.getData`` results (or to a gateway
    error payload); ``media`` maps ``(track token, format)`` to a URL, or to
    "geo" for Deezer's geo-blocking error. Anything absent is Deezer answering
    that there is nothing in that format. Every question asked is recorded.
    """

    def __init__(self, tracks, media=None):
        super().__init__()
        self.tracks = tracks
        self.media = media or {}
        self.asked = []

    def send(self, request, **kwargs):
        body = json.loads(request.body or b"{}")
        if "media.deezer.com" in request.url:
            token = body["track_tokens"][0]
            fmt = body["media"][0]["formats"][0]["format"]
            self.asked.append(("get_url", token, fmt))
            answer = self.media.get((token, fmt))
            if answer == "geo":
                data = [{"errors": [{"code": 2002, "message": "Geolocation"}]}]
            elif answer:
                data = [{"media": [{"sources": [{"url": answer}]}]}]
            else:
                data = [{}]
            payload = {"data": data}
        else:
            method = dict(p.split("=", 1) for p in urlsplit(request.url).query.split("&"))["method"]
            if method == "deezer.getUserData":
                payload = {"error": [], "results": {"checkForm": "csrf"}}
            else:
                self.asked.append((method, str(body["SNG_ID"])))
                results = self.tracks[str(body["SNG_ID"])]
                payload = results if "error" in results else {"error": [], "results": results}
        resp = requests.Response()
        resp.status_code = 200
        resp.url = request.url
        resp.request = request
        resp.headers["Content-Type"] = "application/json"
        resp._content = json.dumps(payload).encode()
        return resp


def song(sid, token, **extra):
    return dict({"SNG_ID": sid, "SNG_TITLE": f"Song {sid}", "TRACK_TOKEN": token}, **extra)


class ResolveTestCase(unittest.TestCase):
    """Which source a track is played from — and when Deezer has said there is none.

    The real client, the real quality ladder and the real FALLBACK handling,
    with only the two HTTP endpoints answered locally. A wrong turn here is
    either a track played at the wrong quality, a track decrypted with another
    track's key, or — the costly one — a playable track condemned.
    """

    def setUp(self):
        breaker.reset()
        self.addCleanup(breaker.reset)
        no_backoff(self)
        # The shared rate limiter paces real traffic; it is not what is tested.
        patcher = mock.patch("deezerpy.gw.limiter", types.SimpleNamespace(acquire=lambda: None))
        patcher.start()
        self.addCleanup(patcher.stop)
        self.archive_dir = tempfile.mkdtemp()
        self.provider = DeezerProvider("dummy-arl", self.archive_dir, "FLAC")
        self.relogins = 0

    def tearDown(self):
        import shutil

        shutil.rmtree(self.archive_dir, ignore_errors=True)

    def _deezer(self, tracks, media=None, lossless=True):
        dz = Deezer()
        dz.current_user = {
            "id": 42,
            "name": "tester",
            "license_token": "lt",
            "can_stream_lossless": lossless,
            "can_stream_hq": True,
            "country": "FR",
        }
        self.routes = wire(dz, DeezerRoutes(tracks, media))
        self.provider._dz = dz
        return dz

    def _session_is_fresh(self):
        """A re-login just happened: whatever this session answers is final."""
        self.provider._last_relogin = time.monotonic()

    def _media_asked(self):
        return [a[1:] for a in self.routes.asked if a[0] == "get_url"]

    def test_the_best_format_the_account_may_stream(self):
        self._deezer({"1": song("1", "t1")}, {("t1", "FLAC"): "https://cdn/1.flac"})
        self.assertEqual(self.provider.resolve("1")[:2], ("https://cdn/1.flac", "FLAC"))
        # A listener who chose 128 kbps is never handed the FLAC.
        self._deezer({"1": song("1", "t1")}, {("t1", "FLAC"): "https://cdn/1.flac", ("t1", "MP3_128"): "https://cdn/1.mp3"})
        self.assertEqual(self.provider.resolve("1", quality="MP3_128")[:2], ("https://cdn/1.mp3", "MP3_128"))
        self.assertEqual(self._media_asked(), [("t1", "MP3_128")])

    def test_an_account_without_lossless_gets_the_mp3_without_asking_for_flac(self):
        dz = self._deezer({"1": song("1", "t1")}, {("t1", "MP3_320"): "https://cdn/1.mp3"}, lossless=False)
        url, fmt, _info, used = self.provider.resolve("1")
        self.assertEqual((url, fmt, used), ("https://cdn/1.mp3", "MP3_320", "1"))
        self.assertEqual(self._media_asked(), [("t1", "MP3_320")])
        with self.assertRaises(WrongLicense) as ctx:
            dz.get_track_url("t1", "FLAC")
        self.assertEqual(ctx.exception.format, "FLAC")

    def test_a_format_with_no_source_falls_through_to_the_next(self):
        self._deezer({"1": song("1", "t1")}, {("t1", "MP3_128"): "https://cdn/1.mp3"})
        self.assertEqual(self.provider.resolve("1")[1], "MP3_128")
        self.assertEqual(self._media_asked(), [("t1", "FLAC"), ("t1", "MP3_320"), ("t1", "MP3_128")])

    def test_a_track_with_no_source_is_played_as_its_fallback_version(self):
        """Deezer points a track it cannot serve at another version of it; that
        version's id is what the stream is encrypted for."""
        tracks = {"1": song("1", "t1", FALLBACK={"SNG_ID": "2"}), "2": song("2", "t2")}
        self._deezer(tracks, {("t2", "FLAC"): "https://cdn/2.flac"})
        url, fmt, info, used = self.provider.resolve("1")
        self.assertEqual((url, fmt, used, info["SNG_TITLE"]), ("https://cdn/2.flac", "FLAC", "2", "Song 2"))
        self.assertEqual(self.relogins, 0)

    def test_a_version_the_gateway_substitutes_is_played_with_its_own_id(self):
        # The gateway can answer song.getData with an error and a FALLBACK
        # payload; the client re-asks for that id, and what comes back is the
        # other version's data — the id the stream is encrypted for.
        tracks = {
            "1": {"error": {"DATA_ERROR": "gone"}, "payload": {"FALLBACK": {"SNG_ID": "2"}}, "results": {}},
            "2": song("2", "t2"),
        }
        self._deezer(tracks, {("t2", "FLAC"): "https://cdn/2.flac"})
        url, _fmt, _info, used = self.provider.resolve("1")
        self.assertEqual((url, used), ("https://cdn/2.flac", "2"))

    def test_a_fallback_to_itself_is_not_followed(self):
        self._deezer({"1": song("1", "t1", FALLBACK={"SNG_ID": "1"})})
        self._session_is_fresh()
        with self.assertRaises(TrackUnavailable):
            self.provider.resolve("1")
        self.assertEqual([a for a in self.routes.asked if a[0] == "song.getData"], [("song.getData", "1")])

    def test_a_first_play_asks_for_the_track_once(self):
        # A track with no row yet: the row is made from song.getData, and the
        # stream resolved a few milliseconds later from the same answer — it was
        # asked twice, a gateway round trip of the time to the first note.
        self._deezer({"1": song("1", "t1")}, {("t1", "FLAC"): "https://cdn/1.flac"})
        self.provider.get_track_info("1")
        url, _fmt, _info, _used = self.provider.resolve("1")
        self.assertEqual(url, "https://cdn/1.flac")
        self.assertEqual([a for a in self.routes.asked if a[0] == "song.getData"], [("song.getData", "1")])
        # The answer's token belongs to that session: a new one asks again.
        self._deezer({"1": song("1", "t2")}, {("t2", "FLAC"): "https://cdn/2.flac"})
        url, _fmt, _info, _used = self.provider.resolve("1")
        self.assertEqual(url, "https://cdn/2.flac")

    def test_what_deezer_answers_is_a_verdict(self):
        cases = {
            "no source in any format": ({"1": song("1", "t1")}, {}),
            "blocked in this country": (
                {"1": song("1", "t1")},
                {("t1", f): "geo" for f in ("FLAC", "MP3_320", "MP3_128")},
            ),
            "no stream token at all": ({"1": {"SNG_ID": "1", "SNG_TITLE": "x"}}, {}),
        }
        for name, (tracks, media) in cases.items():
            with self.subTest(name):
                self._deezer(tracks, media)
                self._session_is_fresh()
                with self.assertRaises(TrackUnavailable):
                    self.provider.resolve("1")
        self.assertEqual(self._media_asked(), [])  # without a token there is nothing to ask

    def test_a_verdict_nobody_could_confirm_is_not_a_verdict(self):
        """An expired licence token makes every format come back empty, which
        looks exactly like a track with no source; only a fresh session can say
        which it is. If that session cannot even be opened, nothing was
        confirmed — and a condemned track is offered for deletion."""
        self._deezer({"1": song("1", "t1")})

        def relogin():
            self.relogins += 1
            raise DeezerUnavailable("auth.deezer.com is not answering")

        self.provider.relogin = relogin
        with self.assertRaises(DeezerError) as ctx:
            self.provider.resolve("1")
        self.assertNotIsInstance(ctx.exception, TrackUnavailable)
        self.assertEqual(self.relogins, 1)
        # A login that failed opens no trust window: the next play asks again.
        with self.assertRaises(DeezerError):
            self.provider.resolve("1")
        self.assertEqual(self.relogins, 2)

    def test_a_failed_relogin_surfaces_what_went_wrong_first(self):
        self._deezer({"1": {"error": {"DATA_ERROR": "song not found"}, "results": {}}})
        self.provider.relogin = lambda: (_ for _ in ()).throw(DeezerUnavailable("down"))
        with self.assertRaises(GWAPIError) as ctx:
            self.provider.resolve("1")
        self.assertIn("DATA_ERROR", str(ctx.exception))


class PodcastDnsTestCase(unittest.TestCase):
    """``check_public_url`` resolves a name before requests is involved.

    ``socket.getaddrinfo`` has no timeout of its own, so this is the one DNS
    lookup in the app that isn't already covered by a connect timeout — and it
    runs once per redirect hop, on a hostname a third-party feed chose.
    """

    def setUp(self):
        from neezer.deezer import provider as provider_mod

        self.mod = provider_mod
        provider_mod._resolve_cache.clear()
        self.addCleanup(provider_mod._resolve_cache.clear)
        # A fifth of a second proves the deadline exists as well as five would.
        original = provider_mod.RESOLVE_TIMEOUT
        provider_mod.RESOLVE_TIMEOUT = 0.2
        self.addCleanup(setattr, provider_mod, "RESOLVE_TIMEOUT", original)
        self.gate = threading.Event()
        self.addCleanup(self.gate.set)  # never leave a worker blocked
        self.lookups = []
        self.answered = []  # lookups the resolver ended up answering

    def stall(self, forever=True):
        """Make every lookup block until the test lets it through."""

        def getaddrinfo(host, port, *a, **kw):
            self.lookups.append(host)
            self.gate.wait(60 if forever else 0)
            self.answered.append(host)
            return [(2, 1, 6, "", ("93.184.216.34", port))]

        original = socket.getaddrinfo
        socket.getaddrinfo = getaddrinfo
        self.addCleanup(setattr, socket, "getaddrinfo", original)

    def test_a_stalled_resolver_does_not_park_the_caller(self):
        self.stall()
        with self.assertRaises(DeezerError):
            self.mod.check_public_url("https://stalled.example/ep.mp3")
        # Bounded by RESOLVE_TIMEOUT, not by the system resolver's 20s+: the
        # caller is back and the resolver is still stuck.
        self.assertEqual(self.lookups, ["stalled.example"])
        self.assertEqual(self.answered, [])

    def test_the_next_caller_does_not_pay_the_same_timeout_again(self):
        self.stall()
        with self.assertRaises(DeezerError):
            self.mod.check_public_url("https://stalled.example/ep.mp3")
        # Paying it again would now take longer than the gate holds the resolver.
        self.mod.RESOLVE_TIMEOUT = 120
        for _ in range(5):
            with self.assertRaises(DeezerError):
                self.mod.check_public_url("https://stalled.example/other.mp3")
        self.assertEqual(self.answered, [], "a caller waited for the resolver")
        self.assertEqual(len(self.lookups), 1)  # remembered, not re-asked

    def test_a_redirect_chain_resolves_each_host_once(self):
        self.gate.set()  # answer immediately
        self.stall()
        for _ in range(6):  # MAX_EPISODE_REDIRECTS + 1 hops on the same host
            self.mod.check_public_url("https://cdn.example/ep.mp3")
        self.assertEqual(self.lookups, ["cdn.example"])

    def test_a_timeout_reads_as_a_transport_failure_not_a_verdict(self):
        self.stall()
        try:
            self.mod.check_public_url("https://stalled.example/ep.mp3")
        except DeezerError as exc:
            self.assertTrue(is_transport_failure(exc))
        else:
            self.fail("expected a DeezerError")

    def test_stuck_lookups_free_their_slots_when_they_end(self):
        # Fill every resolver slot with a lookup that never answers...
        self.stall()
        workers = [
            threading.Thread(
                target=lambda i=i: self._swallow(f"stuck{i}.example"), daemon=True
            )
            for i in range(self.mod._RESOLVE_WORKERS)
        ]
        for w in workers:
            w.start()
        for w in workers:
            w.join(5)

        # ...and a further caller is refused rather than joining the pile-up.
        with self.assertRaises(DeezerError):
            self.mod.resolve_addresses("waiting.example", 443)
        self.assertNotIn("waiting.example", self.lookups)
        self.assertEqual(self.answered, [], "the caller waited for a slot to come back")

        # Once the stuck lookups finally end, their slots come back: no leak.
        self.gate.set()
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            try:
                self.assertEqual(
                    self.mod.resolve_addresses("free.example", 443), ["93.184.216.34"]
                )
                return
            except DeezerError:
                time.sleep(0.05)
                self.mod._resolve_cache.clear()
        self.fail("resolver slots were never released")

    def _swallow(self, host):
        try:
            self.mod.resolve_addresses(host, 443)
        except DeezerError:
            pass

    def test_a_private_address_is_still_refused(self):
        # The deadline is a speed fix; it must not have loosened the SSRF guard.
        self.gate.set()

        def getaddrinfo(host, port, *a, **kw):
            return [(2, 1, 6, "", ("127.0.0.1", port))]

        original = socket.getaddrinfo
        socket.getaddrinfo = getaddrinfo
        self.addCleanup(setattr, socket, "getaddrinfo", original)
        with self.assertRaises(DeezerError):
            self.mod.check_public_url("https://sneaky.example/ep.mp3")


class _Recorder(BaseHTTPRequestHandler):
    """A real HTTP server that writes down who actually reached it."""

    protocol_version = "HTTP/1.1"

    def do_GET(self):  # noqa: N802 - BaseHTTPRequestHandler's naming
        self.server.hits.append({"path": self.path, "host": self.headers.get("Host")})
        body = b"AUDIO"
        self.send_response(200)
        self.send_header("Content-Type", "audio/mpeg")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):  # keep the test output clean
        pass


class AddressPinningTestCase(unittest.TestCase):
    """The address that was validated is the address that gets connected to.

    Checking the *name* can never be enough: the guard resolves it, and then the
    HTTP client resolves it again. A resolver that answers differently the second
    time (DNS rebinding) walks straight through a name-based check.
    """

    def setUp(self):
        from neezer.deezer import provider as provider_mod

        self.mod = provider_mod
        provider_mod._resolve_cache.clear()
        self.addCleanup(provider_mod._resolve_cache.clear)
        self.provider = provider_mod.DeezerProvider("arl", tempfile.mkdtemp(), "FLAC")
        self.provider._dz = types.SimpleNamespace(http_headers={"User-Agent": "test"})
        breaker.reset()
        self.addCleanup(breaker.reset)

    def serve(self, address, port=0):
        server = ThreadingHTTPServer((address, port), _Recorder)
        server.hits = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server

    def pin_to(self, addresses):
        """Have the guard approve exactly ``addresses``, whatever DNS says."""
        real = self.mod.check_public_url
        self.mod.check_public_url = lambda url: list(addresses)
        self.addCleanup(setattr, self.mod, "check_public_url", real)

    def allow_loopback(self):
        """Keep the public-address rule out of the way.

        These tests are about the pin, not the classification (SsrfGuardTestCase
        owns that) — and every address a test can actually bind to is loopback,
        which the real guard refuses by design.
        """
        real = self.mod.check_public_url

        def permissive(url):
            parts = urlsplit(url)
            return self.mod.resolve_addresses(parts.hostname, self.mod.url_port(parts))

        self.mod.check_public_url = permissive
        self.addCleanup(setattr, self.mod, "check_public_url", real)
        return real

    def rebind(self, first, later):
        """A resolver that answers ``first`` once, then ``later`` for ever.

        A NAME resolver: an address passed back in resolves to itself, exactly
        as the real one does. That is not a detail — ``create_connection`` calls
        ``getaddrinfo`` even when handed a literal IP, and a stub that rebound
        *that* too would report a failure the code does not have (and, worse,
        would keep reporting success once the code was fixed).
        """
        answers = []

        def getaddrinfo(host, port, *a, **kw):
            try:
                ipaddress.ip_address(host)
            except ValueError:
                pass
            else:
                return [(2, 1, 6, "", (host, port))]
            answers.append(host)
            address = first if len(answers) == 1 else later
            return [(2, 1, 6, "", (address, port))]

        original = socket.getaddrinfo
        socket.getaddrinfo = getaddrinfo
        self.addCleanup(setattr, socket, "getaddrinfo", original)
        return answers

    def test_a_rebinding_resolver_cannot_move_the_connection(self):
        legitimate = self.serve("127.0.0.1")
        port = legitimate.server_address[1]
        try:
            rebound = self.serve("127.0.0.2", port)
        except OSError as exc:  # pragma: no cover - depends on the host's stack
            self.skipTest(f"cannot bind a second loopback address: {exc}")

        self.allow_loopback()
        lookups = self.rebind("127.0.0.1", "127.0.0.2")

        body = b"".join(
            self.provider.iter_episode(f"http://podcast.test:{port}/ep.mp3")
        )

        self.assertEqual(body, b"AUDIO")
        # The name was looked up ONCE, by the guard. Nothing resolved it again.
        self.assertEqual(lookups, ["podcast.test"])
        # The address the guard approved is the one that served us...
        self.assertEqual(len(legitimate.hits), 1)
        # ...and the address DNS switched to afterwards was never contacted.
        self.assertEqual(rebound.hits, [])

    def test_the_host_header_still_names_the_real_site(self):
        # Addressing by IP must not turn into asking a CDN for the wrong site.
        server = self.serve("127.0.0.1")
        port = server.server_address[1]
        self.allow_loopback()
        self.rebind("127.0.0.1", "127.0.0.1")

        b"".join(self.provider.iter_episode(f"http://podcast.test:{port}/ep.mp3"))
        self.assertEqual(server.hits[0]["host"], f"podcast.test:{port}")
        self.assertEqual(server.hits[0]["path"], "/ep.mp3")

    def test_it_still_fails_over_between_a_host_addresses(self):
        # Pinning gives up create_connection()'s walk over every address, so the
        # walk is done here instead: a dead first address must not lose the fetch.
        server = self.serve("127.0.0.1")
        port = server.server_address[1]
        self.pin_to(["127.0.0.3", "127.0.0.1"])  # nothing is listening on .3

        body = b"".join(
            self.provider.iter_episode(f"http://podcast.test:{port}/ep.mp3")
        )
        self.assertEqual(body, b"AUDIO")
        self.assertEqual(len(server.hits), 1)

    def test_https_keeps_sni_and_certificate_checking_on_the_real_name(self):
        # The pin moves the TCP connection only. If it moved the TLS identity
        # too, an attacker's certificate for the IP would be accepted.
        from requests.models import PreparedRequest

        adapter = self.mod._PinnedAddressAdapter("93.184.216.34")
        request = PreparedRequest()
        request.prepare(method="GET", url="https://cdn.podcast.test/ep.mp3")
        host_params, pool_kwargs = adapter.build_connection_pool_key_attributes(
            request, True, None
        )
        self.assertEqual(host_params["host"], "93.184.216.34")
        self.assertEqual(pool_kwargs["server_hostname"], "cdn.podcast.test")

    def test_plain_http_does_not_get_a_tls_only_option(self):
        from requests.models import PreparedRequest

        adapter = self.mod._PinnedAddressAdapter("93.184.216.34")
        request = PreparedRequest()
        request.prepare(method="GET", url="http://cdn.podcast.test/ep.mp3")
        host_params, pool_kwargs = adapter.build_connection_pool_key_attributes(
            request, True, None
        )
        self.assertEqual(host_params["host"], "93.184.216.34")
        self.assertNotIn("server_hostname", pool_kwargs)


class AvailabilityTestCase(unittest.TestCase):
    def setUp(self):
        breaker.reset()
        self.addCleanup(breaker.reset)
        self.archive_dir = tempfile.mkdtemp()
        self.provider = DeezerProvider("dummy-arl", self.archive_dir, "FLAC")

    def tearDown(self):
        import shutil

        shutil.rmtree(self.archive_dir, ignore_errors=True)

    def test_a_fresh_provider_is_willing_to_try(self):
        self.assertTrue(self.provider.available())
        self.assertIsNone(self.provider.outage())

    def test_a_failed_login_is_not_retried_on_every_request(self):
        attempts = []

        def boom(self_, arl, child=0):
            attempts.append(arl)
            raise OSError("connection reset")

        original, Deezer.login_via_arl = Deezer.login_via_arl, boom
        self.addCleanup(lambda: setattr(Deezer, "login_via_arl", original))

        for _ in range(10):
            with self.assertRaises(DeezerError):
                _ = self.provider.dz
        self.assertEqual(len(attempts), 1)
        self.assertFalse(self.provider.available())
        self.assertGreater(self.provider.outage()["retry_in"], 0)

    def test_the_status_check_answers_instantly_during_an_outage(self):
        def boom(self_, arl, child=0):
            raise OSError("connection reset")

        original, Deezer.login_via_arl = Deezer.login_via_arl, boom
        self.addCleanup(lambda: setattr(Deezer, "login_via_arl", original))

        first = self.provider.check_login(force=True)
        self.assertFalse(first["ok"])
        self.assertEqual(first["reason"], "network")

        # A second poll must not attempt a second login.
        calls = []
        Deezer.login_via_arl = lambda self_, arl, child=0: calls.append(arl) or False
        again = self.provider.check_login()
        self.assertFalse(again["ok"])
        self.assertEqual(again["reason"], "network")
        self.assertEqual(calls, [])

    def test_an_open_circuit_is_never_reported_as_a_dead_credential(self):
        breaker.reset()
        for _ in range(5):
            try:
                breaker.before_request("www.deezer.com")
            except DeezerUnavailable:
                break
            breaker.on_failure("www.deezer.com", requests.ConnectTimeout("nope"))
        self.provider._login_error = ("arl", "stale verdict from an hour ago")
        status = self.provider.check_login()
        self.assertFalse(status["ok"])
        self.assertEqual(status["reason"], "network")

    def test_it_recovers_on_its_own_once_deezer_comes_back(self):
        """No restart, no admin action: the app must come back by itself."""
        no_backoff(self)
        attempts = []
        healthy = {"now": False}

        def login(self_, arl, child=0):
            attempts.append(arl)
            if not healthy["now"]:
                raise OSError("connection reset")
            self_.current_user = {"id": 42, "name": "tester"}
            return True

        original, Deezer.login_via_arl = Deezer.login_via_arl, login
        self.addCleanup(lambda: setattr(Deezer, "login_via_arl", original))

        for _ in range(5):
            with self.assertRaises(DeezerError):
                _ = self.provider.dz
        self.assertEqual(len(attempts), 1)  # the backoff held the other four
        self.assertFalse(self.provider.available())

        # Deezer is back, and so is the moment we said we would look again.
        healthy["now"] = True
        self.provider._login_retry_at = 0.0
        self.assertTrue(self.provider.available())
        self.assertEqual(self.provider.dz.current_user["name"], "tester")
        self.assertEqual(len(attempts), 2)
        self.assertTrue(self.provider.check_login()["ok"])

    def test_a_new_arl_gets_a_real_attempt(self):
        self.provider._login_error = ("arl", "rejected")
        self.provider._login_retry_at = float("inf")
        self.provider.set_arl(" fresh ")
        self.assertEqual(self.provider.arl, "fresh")
        self.assertTrue(self.provider.available())


if __name__ == "__main__":
    unittest.main()


class GatewayListTestCase(unittest.TestCase):
    """``song.getListData`` leaves out a track Deezer no longer has."""

    def _gw(self, rows):
        from deezerpy.gw import GW

        gw = GW(None, {})
        gw.api_call = lambda method, args=None, **kw: (
            {"data": rows} if method == "song.getListData" else {"data": [{"SNG_ID": "1"}, {"SNG_ID": "2"}, {"SNG_ID": "3"}]}
        )
        return gw

    def test_a_missing_row_leaves_a_hole_not_a_shift(self):
        # Mapped by position, the row after the hole went to the wrong id and
        # the last one walked off the end of the list: an IndexError that took
        # the whole favourites list, and the nightly favourites sync, down.
        gw = self._gw([{"SNG_ID": "1", "SNG_TITLE": "one"}, {"SNG_ID": "3", "SNG_TITLE": "three"}])
        rows = gw.get_tracks(["1", "2", "3"])
        self.assertEqual([(r["SNG_ID"], r["SNG_TITLE"]) for r in rows], [("1", "one"), (0, ""), ("3", "three")])

    def test_a_full_answer_is_read_in_order(self):
        gw = self._gw([{"SNG_ID": "1"}, {"SNG_ID": "2"}])
        self.assertEqual([r["SNG_ID"] for r in gw.get_tracks(["1", 0, "2"])], ["1", 0, "2"])
