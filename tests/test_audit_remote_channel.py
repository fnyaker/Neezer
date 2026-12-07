# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The remote channel (``neezer/webui/remote.py``), one test per finding.

* A command the player can no longer receive (older than ``CMD_TTL``) is
  dropped: the channel kept the last 64 for as long as it lived, each one
  possibly a whole queue (5.2 MB measured for 4 000 tracks, ~330 MB for 64).
* A queue is cleaned BEFORE the module's lock is taken (51 ms for 4 000 tracks
  during which no other player or controller could publish or read).
* A JSON body that is not an object is the route's refusal, never a 500 — the
  claim is reachable with no session at all.
"""

from unittest import mock

from neezer.db import User
from neezer.webui import remote as R

from .test_detach_a import _AppCase

DEVICE = "livingroom-pc-0001"


def _tracks(n):
    return [{"id": str(1000 + i), "title": f"Titre {i}"} for i in range(n)]


class _Remote(_AppCase):
    def setUp(self):
        R._reset_for_tests()
        super().setUp()
        self.uid = str(User.get(name="alice").id)

    def tearDown(self):
        R._reset_for_tests()
        super().tearDown()

    def controller(self, level="read"):
        link = self.client.post(
            "/api/remote/links", json={"level": level, "device": DEVICE}
        ).get_json()["link"]
        c = self.app.test_client()
        self.assertEqual(c.post("/api/remote/claim", json={"token": link["token"]}).status_code, 200)
        # The player is there: it polls.
        self.assertTrue(self.client.get(f"/api/remote/host/{DEVICE}/poll?since=0").get_json()["active"])
        return c

    def channel(self):
        return R._channels[(self.uid, DEVICE)]


class ExpiredCommandTestCase(_Remote):
    def test_a_command_past_its_life_is_dropped_by_the_next_one(self):
        c = self.controller()
        r = c.post("/api/remote/cmd", json={"op": "play_queue", "args": {"tracks": _tracks(50)}})
        self.assertEqual(r.status_code, 200, r.get_json())
        ch = self.channel()
        self.assertEqual(len(ch.cmds), 1)
        for cmd in ch.cmds:  # it ages past CMD_TTL without a clock in the test
            cmd["at"] -= R.CMD_TTL + 1
        self.assertEqual(c.post("/api/remote/cmd", json={"op": "pause"}).status_code, 200)
        self.assertEqual([x["op"] for x in ch.cmds], ["pause"])  # was play_queue, pause
        self.assertEqual(ch.seq, 2)  # the numbering is untouched

    def test_the_player_poll_drops_them_too(self):
        c = self.controller()
        c.post("/api/remote/cmd", json={"op": "play_queue", "args": {"tracks": _tracks(50)}})
        ch = self.channel()
        for cmd in ch.cmds:
            cmd["at"] -= R.CMD_TTL + 1
        got = self.client.get(f"/api/remote/host/{DEVICE}/poll?since=0&chan={ch.boot}").get_json()
        self.assertEqual(got["cmds"], [])
        self.assertEqual(len(ch.cmds), 0)  # was 1, for the life of the channel

    def test_a_fresh_command_still_reaches_the_player(self):
        c = self.controller()
        c.post("/api/remote/cmd", json={"op": "play_queue", "args": {"tracks": _tracks(3)}})
        ch = self.channel()
        got = self.client.get(f"/api/remote/host/{DEVICE}/poll?since=0&chan={ch.boot}").get_json()
        self.assertEqual([x["op"] for x in got["cmds"]], ["play_queue"])
        self.assertEqual(len(got["cmds"][0]["args"]["tracks"]), 3)


class LockScopeTestCase(_Remote):
    def test_a_queue_is_cleaned_outside_the_lock(self):
        c = self.controller()
        held = []
        real = R.clean_tracks

        def spy(ts, cap):
            held.append(R._lock.locked())
            return real(ts, cap)

        with mock.patch.object(R, "clean_tracks", spy):
            r = c.post("/api/remote/cmd", json={"op": "play_queue", "args": {"tracks": _tracks(40)}})
            self.assertEqual(r.status_code, 200, r.get_json())
            r = self.client.post(
                f"/api/remote/host/{DEVICE}",
                json={"state": {"index": 0}, "qv": "q1", "queue": _tracks(40)},
            )
            self.assertEqual(r.status_code, 200, r.get_json())
        self.assertEqual(held, [False, False])  # was [True, True]
        self.assertEqual(len(self.channel().queue), 40)
        self.assertEqual(self.channel().qv, "q1")

    def test_a_setting_is_still_checked_against_what_the_player_published(self):
        c = self.controller()
        self.client.post(
            f"/api/remote/host/{DEVICE}",
            json={"state": {}, "sv": "s1", "settings": {"viz.world": "nebula"}},
        )
        ok = c.post("/api/remote/cmd", json={"op": "set", "args": {"key": "viz.world", "value": "x"}})
        self.assertEqual(ok.status_code, 200, ok.get_json())
        no = c.post("/api/remote/cmd", json={"op": "set", "args": {"key": "viz.nope", "value": "x"}})
        self.assertEqual(no.status_code, 400)


class NonObjectBodyTestCase(_Remote):
    def test_a_list_or_a_string_is_never_a_500(self):
        c = self.controller()
        anonymous = self.app.test_client()
        for body in ([1], "x", 7):
            for client, url in (
                (anonymous, "/api/remote/claim"),
                (self.client, "/api/remote/links"),
                (c, "/api/remote/cmd"),
            ):
                with self.subTest(url=url, body=body):
                    r = client.post(url, json=body)
                    self.assertIn(r.status_code, (400, 404), r.get_data(as_text=True))


if __name__ == "__main__":
    import unittest

    unittest.main()
