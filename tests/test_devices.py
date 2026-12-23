# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Appareils » (neezer/webui/devices.py): the players of one account.

What must hold: a device is offered only while it can answer; taking control
sends it nothing and shows what IT plays; only the account's own session
reaches it, never another account's nor a lent one; the player can take itself
back; signing out, a new password and a disabled account end it at once; and
the server, not the page, decides how often anybody asks.
"""

import unittest

from neezer.db import PlayerDevice, User
from neezer.managers.user import UserManager
from neezer.webui import devices as D
from neezer.webui import remote as R

from . import test_remote

PC = "living-room-pc-01"
PHONE = "alice-phone-0001"
TRACK = {"id": "11", "title": "Bravo", "display_artist": "Bench", "duration": 200}


class DevicesTestCase(unittest.TestCase):
    # The fixture of test_remote, without running its tests again.
    _Remote = test_remote.RemoteTestCase
    setUp = _Remote.setUp
    tearDown = _Remote.tearDown
    _login = _Remote._login
    _link = _Remote._link
    _controller = _Remote._controller

    def _here(self, device, client=None, **extra):
        body = {"device": device, "label": f"label {device}", "kind": "web", **extra}
        r = (client or self.owner).post("/api/remote/here", json=body)
        self.assertEqual(r.status_code, 200, r.get_json())
        return r.get_json()

    def _both(self):
        self._here(PHONE, playing=False)
        return self._here(PC, playing=True, p=30, duration=200, track=TRACK)

    def _list(self, me, client=None):
        r = (client or self.owner).get(f"/api/remote/devices?device={me}")
        self.assertEqual(r.status_code, 200)
        return r.get_json()["devices"]

    def _state(self, device=PC, me=PHONE, client=None, **q):
        extra = "".join(f"&{k}={v}" for k, v in q.items())
        return (client or self.owner).get(f"/api/remote/state?device={device}&from={me}{extra}")

    def _cmd(self, op, device=PC, me=PHONE, client=None, **args):
        return (client or self.owner).post(
            "/api/remote/cmd", json={"op": op, "args": args, "device": device, "from": me}
        )

    def _poll(self, device=PC, chan="", since=0):
        return self.owner.get(
            f"/api/remote/host/{device}/poll?since={since}&chan={chan}"
        ).get_json()

    # -- how often --------------------------------------------------------------

    def test_the_server_decides_how_often_a_device_speaks(self):
        self.assertEqual(self._here(PC, playing=True)["next"], D.SOLO_EVERY)
        self.assertEqual(self._here(PHONE)["next"], D.NEAR_EVERY)
        self.assertEqual(self._here(PC, playing=True)["next"], D.NEAR_EVERY)
        self.assertEqual(self._here(PHONE, playing=True, far=True)["next"], D.FAR_EVERY)
        self._list(PHONE)  # the list is on screen: the tap that follows is near
        self.assertEqual(self._here(PC, playing=True)["next"], D.LIST_EVERY)
        with D._lock:
            for uid in D._lists:
                D._lists[uid] -= D.LIST_OPEN + 1
        self._here(PHONE, away=True)  # nobody else is awake
        self.assertEqual(self._here(PC, playing=True)["next"], D.EVERY)
        self.assertEqual(self._here(PC, away=True)["next"], 0)

    def test_presence_writes_one_row_an_hour(self):
        for _ in range(5):
            self._here(PC, playing=True)
        self.assertEqual(PlayerDevice.select().count(), 1)
        self.assertEqual(len(D._stamped), 1)

    # -- the list ---------------------------------------------------------------

    def test_the_list_says_who_is_awake_and_what_plays(self):
        self._both()
        (pc,) = self._list(PHONE)
        self.assertEqual((pc["device"], pc["name"], pc["playing"]), (PC, f"label {PC}", True))
        self.assertEqual(pc["track"]["title"], "Bravo")
        self.assertGreaterEqual(pc["p"], 30)
        self.assertEqual([d["device"] for d in self._list(PC)], [PHONE])
        self._here(PC, away=True)
        self.assertEqual(self._list(PHONE), [])

    def test_a_device_that_stopped_speaking_is_no_longer_offered(self):
        self._both()
        with D._lock:
            for (_, d), h in D._here.items():
                if d == PC:
                    h.at -= h.next * 2.5 + 11
        self.assertEqual(self._list(PHONE), [])
        self.assertEqual(self._cmd("pause").status_code, 409)

    def test_a_name_is_chosen_and_given_back(self):
        self._both()
        r = self.owner.patch(f"/api/remote/devices/{PC}", json={"name": "  Salon \x00"})
        self.assertEqual(r.get_json()["name"], "Salon")
        self.assertEqual(self._list(PHONE)[0]["name"], "Salon")
        self._here(PC, playing=True)  # speaking again does not undo it
        self.assertEqual(self._list(PHONE)[0]["name"], "Salon")
        r = self.owner.patch(f"/api/remote/devices/{PC}", json={"name": ""})
        self.assertEqual(r.get_json()["name"], f"label {PC}")
        r = self.owner.patch("/api/remote/devices/nobody-at-all", json={"name": "x"})
        self.assertEqual(r.status_code, 404)

    def test_devices_are_bounded(self):
        for i in range(D.MAX_DEVICES + 5):
            self._here(f"device-number-{i:03d}")
        self.assertEqual(PlayerDevice.select().count(), D.MAX_DEVICES)

    # -- taking control -----------------------------------------------------------

    def test_taking_control_shows_the_player_and_sends_it_nothing(self):
        self._both()
        st = self._state(attach=1).get_json()
        self.assertTrue(st["online"])
        self.assertEqual(st["state"]["track"]["title"], "Bravo")
        self.assertTrue(st["state"]["playing"])
        self.assertGreaterEqual(st["state"]["p"], 30)
        q = self.owner.get(f"/api/remote/queue?device={PC}&from={PHONE}").get_json()
        self.assertEqual([t["title"] for t in q["queue"]], ["Bravo"])
        self.assertEqual(q["qv"], st["state"]["qv"])
        # The player learns it at its next word, and finds NO command waiting.
        self.assertTrue(self._here(PC, playing=True, track=TRACK)["driven"])
        p = self._poll()
        self.assertTrue(p["active"])
        self.assertEqual(p["cmds"], [])
        self.assertFalse(p["has_state"], "what the server guessed is not its state")
        self.assertEqual(p["controllers"][0]["label"], f"label {PHONE}")
        self.assertTrue(p["controllers"][0]["own"])

    def test_the_whole_queue_replaces_the_first_title(self):
        self._both()
        self._state(attach=1)
        p = self._poll()
        tracks = [dict(TRACK, id=str(i), title=f"T{i}") for i in range(1, 6)]
        r = self.owner.post(
            f"/api/remote/host/{PC}",
            json={
                "chan": p["chan"], "qv": "a.1", "sv": "a.0", "queue": tracks,
                "settings": {"fx.bass": 0.5}, "ack": 0,
                "state": {"index": 3, "playing": True, "p": 12, "shuffle": True, "repeat": "all"},
            },
        ).get_json()
        self.assertTrue(r["active"])
        st = self._state().get_json()
        self.assertEqual((st["state"]["index"], st["state"]["repeat"]), (3, "all"))
        self.assertTrue(st["state"]["shuffle"])
        self.assertEqual(st["settings"], {"fx.bass": 0.5})
        self.assertTrue(self._poll(chan=p["chan"])["has_state"])

    def test_a_command_waits_for_a_player_being_woken(self):
        self._both()
        self._state(attach=1)
        self.assertEqual(self._cmd("pause").status_code, 200)
        with R._lock:
            for ch in R._channels.values():
                for c in ch.cmds:
                    c["at"] -= R.CMD_TTL + 2  # a link's command would be gone
        self.assertEqual([c["op"] for c in self._poll()["cmds"]], ["pause"])

    def test_own_devices_may_send_every_command(self):
        self._both()
        self._state(attach=1)
        self._poll()
        for op, args in (
            ("clear", {}), ("shuffle", {}), ("volume", {"v": 0.3}),
            ("play_queue", {"tracks": [TRACK], "start": 0}),
        ):
            self.assertEqual(self._cmd(op, **args).status_code, 200, op)

    def test_the_player_takes_itself_back(self):
        self._both()
        self._state(attach=1)
        self._poll()
        r = self.owner.delete(f"/api/remote/links?device={PC}").get_json()
        self.assertEqual(r["revoked"], 1)
        r = self._state()
        self.assertEqual((r.status_code, r.get_json()["error"]), (410, "released"))
        self.assertEqual(self._cmd("pause").status_code, 410)
        self.assertFalse(self._poll()["active"])
        self.assertEqual(self._state().status_code, 410, "told even after the player left")
        # Choosing it again in the list is a new decision.
        self.assertEqual(self._state(attach=1).status_code, 200)

    def test_taking_back_from_ones_own_device_keeps_the_links(self):
        self._both()
        link = self._link("full", device=PC)
        self._state(attach=1)
        self._poll()
        r = self.owner.delete(f"/api/remote/links?device={PC}&own=1").get_json()
        self.assertEqual(r["revoked"], 1)
        ids = [x["id"] for x in self.owner.get("/api/remote/links").get_json()["links"]]
        self.assertIn(link["id"], ids)
        self.assertEqual(self._state().status_code, 410)

    def test_what_is_shown_before_the_player_answers_says_so(self):
        self._both()
        self.assertTrue(self._state(attach=1).get_json()["waking"])
        p = self._poll()
        self.owner.post(
            f"/api/remote/host/{PC}",
            json={"chan": p["chan"], "qv": "a", "sv": "a", "queue": [TRACK], "state": {"index": 0}},
        )
        self.assertFalse(self._state().get_json()["waking"])

    def test_leaving_ends_it(self):
        self._both()
        self._state(attach=1)
        self.owner.post("/api/remote/leave", json={"device": PC, "from": PHONE})
        self.assertFalse(self._here(PC, playing=True)["driven"])
        self.assertFalse(self._poll()["active"])

    def test_the_list_names_who_drives(self):
        self._both()
        self._state(attach=1)
        self._here("tablet-of-alice-1")
        by = {d["device"]: d["driver"] for d in self._list("tablet-of-alice-1")}
        self.assertEqual(by[PC], f"label {PHONE}")
        self.assertIsNone(self._list(PHONE)[-1]["driver"], "never the one that asks")

    # -- who may --------------------------------------------------------------------

    def test_another_account_reaches_nothing(self):
        self._both()
        bob = self._login("bob", "B0bbb")
        self._here("bobs-own-phone-1", client=bob)
        self.assertEqual(self._list("bobs-own-phone-1", client=bob), [])
        r = self._state(me="bobs-own-phone-1", client=bob)
        self.assertEqual(r.status_code, 404)
        self.assertEqual(self._cmd("pause", me="bobs-own-phone-1", client=bob).status_code, 404)
        r = bob.patch(f"/api/remote/devices/{PC}", json={"name": "Pwned"})
        self.assertEqual(r.status_code, 404)
        # The same device id under two accounts is two devices.
        self._here(PC, client=bob, playing=False)
        self.assertEqual(self._list(PHONE)[0]["track"]["title"], "Bravo")

    def test_a_lent_session_sees_no_device_and_drives_only_its_link(self):
        self._both()
        for level in R.LEVELS:
            c, _ = self._controller(level)
            self.assertEqual(c.get(f"/api/remote/devices?device={PHONE}").status_code, 403)
            self.assertEqual(c.post("/api/remote/here", json={"device": PC}).status_code, 403)
            self.assertEqual(
                c.patch(f"/api/remote/devices/{PC}", json={"name": "x"}).status_code, 403
            )
            # `device` is ignored: the link's own player answers (offline here).
            st = c.get(f"/api/remote/state?device={PC}&from={PHONE}").get_json()
            self.assertFalse(st["online"])
            self.assertIsNone(st["state"])

    def test_junk_ids_open_no_channel(self):
        self._both()
        n = len(R._channels)
        for dev in ("../../api", "x", "unknown-device-1", ""):
            self.assertEqual(self._state(device=dev).status_code, 404, dev)
        self.assertEqual(self._state(device=PC, me=PC).status_code, 404)
        self.assertEqual(self.owner.post("/api/remote/here", json={"device": "é"}).status_code, 400)
        self.assertEqual(self.owner.post("/api/remote/here", json=[1]).status_code, 400)
        self.assertEqual(len(R._channels), n)
        r = self._here(PC, playing=True, p="nan", duration="x", track={"id": "../../api"})
        self.assertIn("next", r)
        self.assertIsNone(self._list(PHONE)[0]["track"])

    def test_signing_out_ends_it_at_once(self):
        other = self._login("alice", "Alic3")
        self._here(PHONE)
        self._here(PC, client=other, playing=True, track=TRACK)
        self.assertEqual(len(self._list(PHONE)), 1)
        other.post("/api/logout")
        self.assertEqual(self._list(PHONE), [])
        self.assertEqual(other.post("/api/remote/here", json={"device": PC}).status_code, 401)

    def test_a_new_password_and_a_disabled_account_end_it(self):
        for end in ("password", "disabled"):
            with self.subTest(end):
                client = self._login("alice", "Alic3" if end == "password" else "N3w")
                self._here(PHONE, client=client)
                self._here(PC, client=client, playing=True)
                self.assertEqual(self._state(client=client, attach=1).status_code, 200)
                if end == "password":
                    UserManager.change_password2("alice", "N3w")
                else:
                    User.update(disabled=True).where(User.name == "alice").execute()
                self.assertEqual(self._state(client=client).status_code, 401)
                self.assertEqual(self._cmd("pause", client=client).status_code, 401)

    def test_a_device_that_never_says_here_is_driven_by_links_as_before(self):
        self._link("full")
        r = self.owner.get(f"/api/remote/host/{'livingroom-pc-0001'}/poll?since=0")
        self.assertTrue(r.get_json()["active"])

    # -- what one changes, the other shows ----------------------------------------

    def test_a_change_made_elsewhere_moves_rev(self):
        phone = self._login("alice", "Alic3")
        rev = self._here(PC)["rev"]
        self.assertEqual(self._here(PHONE, client=phone)["rev"], 0)
        r = self.owner.post("/api/playlists", json={"title": "Route", "tracks": []})
        self.assertLess(r.status_code, 300)
        self.assertEqual(self._here(PHONE, client=phone)["rev"], 1)
        # Not for the one that did it, nor for reads, refusals and other accounts.
        self.assertEqual(self._here(PC)["rev"], rev)
        self.owner.get("/api/me/playlists")
        self.owner.post("/api/playlists", json={"title": 5})
        bob = self._login("bob", "B0bbb")
        self.assertEqual(self._here("bobs-tablet-001", client=bob)["rev"], 0)
        self.assertEqual(self._here(PHONE, client=phone)["rev"], 1)


if __name__ == "__main__":
    unittest.main()
