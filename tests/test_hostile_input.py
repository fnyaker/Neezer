# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""No route answers 500 to what a client can send (``tests/hostile.py``).

About 13 000 requests: every key of the 408 routes with four values drawn with
the route's name as seed, so a failure is the same at every run.
``NEEZER_HOSTILE=all python -m unittest tests.test_hostile_input`` tries every
value on every key (27 000). ``test_schema_external`` walks a real engine.
"""

import json
import logging
import os
import unittest
from unittest import mock

from flask import Flask, request

from neezer import jsonbody

from . import hostile, no_network

DRAWN = None if os.environ.get("NEEZER_HOSTILE") == "all" else 4


def walk(case, bench, routes):
    """Every one of ``routes`` in turn, then what they answered 500 to."""
    logging.disable(logging.CRITICAL)
    case.addCleanup(logging.disable, logging.NOTSET)
    for route in routes:
        route.learn()
        route.attack(hostile.seeded(route.name, DRAWN) if DRAWN else None)
    said = [f"{name}: {what} -> {why}" for name, bad in bench.bad.items() for what, why in bad[:3]]
    case.assertEqual(said, [], "\n".join(said))


class EveryRouteTestCase(unittest.TestCase):
    PARTS = 4

    def _part(self, n):
        no_network(self)
        bench = hostile.Bench()
        self.addCleanup(bench.close)
        routes = bench.routes()
        self.assertGreater(len(routes), 400)
        walk(self, bench, routes[n :: self.PARTS])

    def test_part_1(self):
        self._part(0)

    def test_part_2(self):
        self._part(1)

    def test_part_3(self):
        self._part(2)

    def test_part_4(self):
        self._part(3)

    def test_a_stranger_s_endless_body_is_never_read_far(self):
        bench = hostile.Bench()
        self.addCleanup(bench.close)
        for route in bench.routes():
            if route.method != "GET":
                self.assertLessEqual(route.drink(bench.anonymous), jsonbody.STRANGER_MAX, route.name)
        favorite = next(r for r in bench.routes() if r.name == "POST /api/favorite")
        self.assertLessEqual(favorite.drink(bench.alice), jsonbody.PERSON_MAX)

    def test_a_nul_in_an_address(self):
        bench = hostile.Bench()
        self.addCleanup(bench.close)
        for path, status in (("/api/cover/a%00b", 404), ("/api/search?q=a%00", 400), ("/api/search?q=a&q=%00", 400)):
            self.assertEqual(bench.alice.get(path).status_code, status, path)

    def test_what_the_walk_learns(self):
        """The walk is worth what it finds out: keys, nested ones, good ids."""
        bench = hostile.Bench()
        self.addCleanup(bench.close)
        routes = {r.name: r for r in bench.routes()}
        for name, keys in (
            ("PUT /api/playlist/<playlist_id>/resume", {("id",), ("place",), ("position",), ("age",)}),
            ("PUT /api/sound/presets", {("rows",)}),
        ):
            routes[name].learn()
            self.assertLessEqual(keys, set(routes[name].body), name)
        rename = routes["GET /rest/updatePlaylist"]
        rename.learn()
        self.assertLessEqual({"playlistId", "name", "comment"}, set(rename.args))


class JsonBodyTestCase(unittest.TestCase):
    def test_text_no_database_stores_is_taken_out_and_the_rest_kept(self):
        for sent, kept in (
            (r'{"a\u0000": ["x\ud83d", 1, null]}', {"a": ["x", 1, None]}),
            (r'"\ud83d\ude00"', "\U0001f600"),
            ('"é\\\\u0000"', "é\\u0000"),
            (b'"\xed\xa0\x80x"', "x"),
            ('"\U0001f600"'.encode("utf-16"), "\U0001f600"),
        ):
            self.assertEqual(jsonbody.loads(sent), kept, sent)
        with self.assertRaises(ValueError):
            jsonbody.loads("[" * 200000)

    def test_a_route_s_own_limit_is_kept(self):
        app = Flask("x")
        app.secret_key = "x"
        app.request_class = jsonbody.BodyRequest
        body = json.dumps("x" * 100).encode()
        for own, status in ((None, 200), (50, 413)):
            with app.test_request_context("/", method="POST", data=body, content_type="application/json"):
                if own:
                    request.max_content_length = own
                with mock.patch.object(jsonbody, "STRANGER_MAX", 200):
                    try:
                        self.assertEqual(request.get_json(), "x" * 100)
                        said = 200
                    except Exception as exc:
                        said = exc.code
                self.assertEqual(said, status)


if __name__ == "__main__":
    unittest.main()
