# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The circuit breaker backs off on a failed PROBE only, and a body cut
mid-transfer is a transport failure like a reset before the first byte."""

import unittest
from unittest import mock

import requests

from deezerpy import _Session
from deezerpy._circuit import CircuitBreaker
from deezerpy.errors import is_transport_failure


class StragglersTestCase(unittest.TestCase):
    def test_in_flight_failures_do_not_multiply_the_cooldown(self):
        """Eight requests in flight when the host blips: the third failure
        opens the circuit for 15 s; the five that follow were started BEFORE
        it opened and used to double it each (15, 30, 60, 120, 240, 300 s)."""
        cb = CircuitBreaker(threshold=3, base_cooldown=15.0, max_cooldown=300.0)
        for _ in range(8):
            cb.on_failure("www.deezer.com", OSError("timed out"), False)
        self.assertTrue(cb.is_open("www.deezer.com"))
        self.assertLessEqual(cb.retry_after("www.deezer.com"), 15.0)

    def test_a_failed_probe_still_doubles(self):
        cb = CircuitBreaker(threshold=1, base_cooldown=10.0, max_cooldown=100.0)
        cb.on_failure("a.example", OSError("boom"))
        cb._hosts["a.example"].open_until = 1e-9  # the cooldown elapsed
        probe = cb.before_request("a.example")
        self.assertTrue(probe)
        cb.on_failure("a.example", OSError("still down"), probe)
        self.assertGreater(cb.retry_after("a.example"), 15.0)
        self.assertLessEqual(cb.retry_after("a.example"), 20.0)


class CutBodyTestCase(unittest.TestCase):
    def test_it_is_a_transport_failure(self):
        for cls in (
            requests.exceptions.ChunkedEncodingError,
            requests.exceptions.ContentDecodingError,
        ):
            self.assertTrue(is_transport_failure(cls("reset")), cls.__name__)
            try:
                try:
                    raise cls("reset")
                except cls as exc:
                    raise RuntimeError("wrapped") from exc
            except RuntimeError as wrapped:
                self.assertTrue(is_transport_failure(wrapped))

    def test_the_session_counts_it_as_a_failure(self):
        import deezerpy

        session = _Session()
        cut = requests.exceptions.ChunkedEncodingError("reset mid-body")
        with mock.patch.object(deezerpy, "breaker") as breaker:
            breaker.before_request.return_value = False
            with mock.patch.object(requests.Session, "request", side_effect=cut):
                with self.assertRaises(requests.exceptions.ChunkedEncodingError):
                    session.request("GET", "https://www.deezer.com/x")
        breaker.on_failure.assert_called_once()
        breaker.on_success.assert_not_called()

    def test_the_gateway_retries_it_once(self):
        from deezerpy import gw as gwmod

        calls = []

        class FakeResponse:
            def json(self):
                return {"error": [], "results": {"checkForm": "t"}}

        class FakeSession:
            def post(self, *a, **k):
                calls.append(1)
                if len(calls) == 1:
                    raise requests.exceptions.ChunkedEncodingError("reset")
                return FakeResponse()

        gw = gwmod.GW(FakeSession(), {})
        with mock.patch.object(gwmod, "sleep", lambda s: None):
            out = gw.api_call("deezer.getUserData")
        self.assertEqual(out, {"checkForm": "t"})
        self.assertEqual(len(calls), 2)


if __name__ == "__main__":
    unittest.main()
