# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""« Diffuser » (neezer/webui/cast.py): a link that makes a player.

What must hold: whoever holds the link plays what the account's device tells
it, and reaches nothing else; the queue is the server's, so it goes on without
the phone and across a restart; a cut link, a new password and a disabled
account end it at once; the listens are the driver's, as long as they really
lasted; and a browser with no Opus gets an AAC, an MP3 at the very last.
"""

import io
import json
import os
import shutil
import subprocess
import tempfile
import time
import unittest
from unittest import mock

from neezer.db import CastLink, Folder, ListenEvent, Track, User
from neezer.webui import cast as C
from neezer.webui import formats as F
from neezer.webui import remote as R

from . import test_remote

PHONE = "alice-phone-0001"
RID = "screen-page-one"
HAS_FFMPEG = shutil.which("ffmpeg")


class Endless(io.RawIOBase):
    """A body that would never end, up to 32 MB."""

    read_so_far = 0

    def readable(self):
        return True

    def tell(self):  # the test client measures what it sends
        return 0

    def seek(self, *_args):
        return 0

    def readinto(self, b):
        n = min(len(b), 32 * 1024 * 1024 - self.read_so_far)
        b[:n] = b" " * n
        self.read_so_far += n
        return n


def chunked(body):
    """What a chunked request is to the app: a stream, and no length."""
    return {
        "input_stream": body,
        "environ_overrides": {"HTTP_TRANSFER_ENCODING": "chunked", "wsgi.input_terminated": True},
    }


class CastTestCase(unittest.TestCase):
    _Remote = test_remote.RemoteTestCase
    _login = _Remote._login
    _link = _Remote._link
    _controller = _Remote._controller

    def setUp(self):
        test_remote.RemoteTestCase.setUp(self)
        self.music = tempfile.mkdtemp()
        self.tv = self.app.test_client()

    def tearDown(self):
        test_remote.RemoteTestCase.tearDown(self)
        shutil.rmtree(self.music, ignore_errors=True)

    # -- fixtures ---------------------------------------------------------------

    def _track(self, title, owner=None, seconds=3):
        from neezer.deezer import local

        path = os.path.join(self.music, f"{title}.flac")
        subprocess.run(
            ["ffmpeg", "-v", "0", "-y", "-f", "lavfi", "-i", f"sine=440:duration={seconds}",
             "-metadata", f"title={title}", "-metadata", "artist=Bench", path],
            check=True,
        )
        root = Folder.get_or_none(Folder.path == self.music) or Folder.create(
            root=True, name="m", path=self.music
        )
        return local.import_local_file(path, root, owner=owner)

    def _rows(self, n=3):
        return [
            {"deezer_id": str(900 + i), "title": f"T{i}", "artist": "Bench", "duration": 200}
            for i in range(n)
        ]

    def _create(self, client=None, **fields):
        r = (client or self.owner).post("/api/cast/links", json=fields)
        self.assertEqual(r.status_code, 201, r.get_json())
        return r.get_json()

    def _token(self, link):
        return link["path"].rsplit("/", 1)[-1]

    def _cmd(self, link, op, client=None, **args):
        r = (client or self.owner).post(
            "/api/remote/cmd",
            json={"op": op, "args": args, "device": link["device"], "from": PHONE},
        )
        return r

    def _play(self, link, tracks, start=0):
        r = self._cmd(link, "play_queue", tracks=tracks, start=start)
        self.assertEqual(r.status_code, 200, r.get_json())

    def _state(self, link, client=None):
        return (client or self.owner).get(
            f"/api/remote/state?device={link['device']}&from={PHONE}"
        )

    def _sync(self, link, rid=RID, client=None, **said):
        return (client or self.tv).post(
            f"/api/cast/{self._token(link)}/sync", json={"rid": rid, **said}
        )

    # -- driving it ---------------------------------------------------------------

    def test_the_screen_plays_what_it_is_told(self):
        link = self._create()
        self.assertEqual((link["name"], link["online"]), ("Écran", False))
        r = self._sync(link).get_json()
        self.assertIsNone(r["title"])
        state = self._state(link).get_json()
        self.assertTrue(state["online"])
        self.assertEqual(state["settings"], {"player.quality": "OPUS_320"})
        self._play(link, self._rows(), start=1)
        r = self._sync(link).get_json()
        self.assertEqual((r["title"]["title"], r["playing"], r["wait"]), ("T1", True, C.DRIVEN_EVERY))
        self._sync(link, n=r["n"], j=r["j"], p=12, d=200, s="playing")
        state = self._state(link).get_json()["state"]
        self.assertAlmostEqual(state["p"], 12, delta=5)
        self.assertEqual((state["index"], state["track"]["deezer_id"]), (1, "901"))
        q = self.owner.get(f"/api/remote/queue?device={link['device']}&from={PHONE}").get_json()
        self.assertEqual([t["deezer_id"] for t in q["queue"]], ["900", "901", "902"])
        # The commands are the remote control's own, and answered at once.
        seq = self._cmd(link, "seek", t=60).get_json()["seq"]
        state = self._state(link).get_json()
        self.assertEqual((state["ack"], state["state"]["p"]), (seq, 60))
        j = r["j"]
        r = self._sync(link, n=r["n"], j=j, p=15, s="playing").get_json()
        self.assertEqual((r["p"], r["j"]), (60, j + 1))  # its own word was the past
        self._cmd(link, "volume", v=0.4)
        self.assertEqual(self._sync(link).get_json()["vol"], 0.4)
        self._cmd(link, "mute")
        self.assertEqual(self._sync(link).get_json()["vol"], 0)

    def test_what_a_driver_sends_never_breaks_the_screen(self):
        link = self._create()
        for bad in ("abc", [1], {"a": 1}, None, True, 10**400):
            self._play(link, [{"deezer_id": "5", "title": {"a": 1}, "duration": bad}])
            r = self._sync(link)
            self.assertEqual(r.status_code, 200, bad)
            self.assertEqual(self.owner.get("/api/cast/links").status_code, 200)
        # Half an emoji is text no database can store.
        r = self.owner.patch(f"/api/cast/links/{link['id']}", json={"name": "Salon\ud83d"})
        self.assertEqual((r.status_code, r.get_json()["name"]), (200, "Salon"))

    def test_a_link_that_opens_nothing_leaves_the_table(self):
        kept, cut, old = self._create(), self._create(), self._create()
        self.owner.delete(f"/api/cast/links/{cut['id']}")
        CastLink.update(expires=C.now()).where(CastLink.id == old["id"]).execute()
        self.assertEqual(C.purge(), 2)
        self.assertEqual([r.id for r in CastLink.select()], [kept["id"]])
        for gone in (cut, old):
            self.assertEqual(self._sync(gone).status_code, 410)

    def test_making_links_has_a_pace(self):
        statuses = []
        for _ in range(61):
            r = self.owner.post("/api/cast/links", json={})
            statuses.append(r.status_code)
            if r.status_code == 201:
                self.owner.delete(f"/api/cast/links/{r.get_json()['id']}")
        self.assertEqual((set(statuses[:60]), statuses[60]), ({201}, 429))
        self.assertIn("Retry-After", r.headers)

    def test_a_stranger_sends_no_more_than_a_few_kilobytes(self):
        link = self._create()
        for path in (f"/api/cast/{self._token(link)}/sync", "/api/cast/pair/poll"):
            body = Endless()
            r = self.tv.post(path, content_type="application/json", **chunked(body))
            self.assertIn(r.status_code, (400, 410), path)
            self.assertLessEqual(body.read_so_far, C.MAX_BODY, path)

    def test_the_queue_goes_on_without_the_phone(self):
        link = self._create()
        self._play(link, self._rows(2))
        r = self._sync(link).get_json()
        r = self._sync(link, n=r["n"], j=r["j"], p=200, s="playing", e="end").get_json()
        self.assertEqual(r["title"]["title"], "T1")
        # The same « it ended », said twice: only once.
        again = self._sync(link, n=r["n"] - 1, j=r["j"], p=200, e="end").get_json()
        self.assertEqual(again["n"], r["n"])
        r = self._sync(link, n=r["n"], j=r["j"], p=200, e="end").get_json()
        self.assertEqual((r["title"]["title"], r["playing"]), ("T1", False))

    def test_a_restart_resumes(self):
        link = self._create()
        self._play(link, self._rows(), start=2)
        self._cmd(link, "seek", t=42)
        n = self._sync(link).get_json()["n"]
        with C._lock:
            C._screens.clear()
        # A second page does not take the seat of the one that comes back.
        self.assertTrue(self._sync(link, rid="another-page").get_json()["busy"])
        r = self._sync(link).get_json()
        self.assertEqual((r["title"]["title"], r["p"], r["n"]), ("T2", 42, n))

    def test_titles_that_will_not_play_are_passed_then_it_stops(self):
        link = self._create()
        self._play(link, self._rows(9))
        r = self._sync(link).get_json()
        for _ in range(C.MAX_FAILS):
            r = self._sync(link, n=r["n"], j=r["j"], p=0, e="fail").get_json()
        self.assertFalse(r["playing"])
        self.assertIn("illisible", self._state(link).get_json()["state"]["fault"]["text"])

    def test_the_pace_follows_who_is_there(self):
        link = self._create()
        self._play(link, self._rows())
        self.assertEqual(self._sync(link).get_json()["wait"], C.DRIVEN_EVERY)
        self.owner.post("/api/remote/leave", json={"device": link["device"], "from": PHONE})
        self.assertEqual(self._sync(link).get_json()["wait"], C.PLAYING_EVERY)
        self._cmd(link, "pause")
        self.owner.post("/api/remote/leave", json={"device": link["device"], "from": PHONE})
        self.assertEqual(self._sync(link).get_json()["wait"], C.PLAYING_EVERY)
        C._screens[link["id"]].touched -= C.IDLE_AFTER + 1
        self.assertEqual(self._sync(link).get_json()["wait"], C.IDLE_EVERY)
        # Its owner opens the list: the tap that follows is close.
        self.owner.get("/api/cast/links")
        self.assertEqual(self._sync(link).get_json()["wait"], C.DRIVEN_EVERY)

    def test_a_quiet_title_still_follows_the_volume(self):
        self.assertEqual(C._amp(None), 1.0)
        self.assertTrue(all(0 < C._amp(g / 2) <= 1 for g in range(-80, 80)))
        self.assertLess(min(C._amp(-60.0), C._amp(60.0)), 0.5)

    def test_the_remote_of_the_television_only_pauses(self):
        link = self._create()
        self._play(link, self._rows())
        r = self._sync(link).get_json()
        r = self._sync(link, n=r["n"], j=r["j"], p=3, key="toggle").get_json()
        self.assertFalse(r["playing"])
        r = self._sync(link, n=r["n"], j=r["j"], p=3, key="next").get_json()
        self.assertEqual((r["title"]["title"], r["playing"]), ("T0", False))

    def test_one_page_at_a_time(self):
        link = self._create()
        self._play(link, self._rows())
        self._sync(link)
        self.assertEqual(self._sync(link, rid="another-page").get_json(), {"busy": True, "wait": 5})
        self._sync(link, bye=1)
        self.assertEqual(self._sync(link, rid="another-page").get_json()["title"]["title"], "T0")

    # -- what the link gives --------------------------------------------------------

    def test_the_link_says_nothing_but_what_plays(self):
        link = self._create()
        self._play(link, self._rows())
        said = self._sync(link).get_json()
        self.assertTrue(said["title"].pop("m"))  # random: "T1" is in one of a few hundred
        text = json.dumps(said)
        for secret in ("900", "901", "T1", "T2", "alice", str(User.get(User.name == "alice").id)):
            self.assertNotIn(secret, text)
        self.owner.patch(f"/api/cast/links/{link['id']}", json={"view": "next"})
        r = self._sync(link).get_json()
        self.assertEqual([x["title"] for x in r["next"]], ["T1", "T2"])

    def test_only_the_shown_titles_resolve(self):
        link = self._create()
        self._play(link, self._rows(9))
        base = f"/api/cast/{self._token(link)}"
        m = [C_m(self.app, link, t) for t in self._rows(9)]
        with self.app.app_context():
            s = C._screens[link["id"]]
            t = time.monotonic()
            reach = lambda: set(C._reach(s, t))  # noqa: E731
            self.assertEqual(reach(), {m[0]})
            s.view = "next"
            self.assertEqual(reach(), set(m[: 1 + C.SHOWN_NEXT]))
            s.view = "title"
            s.player.anchor(175, t, True)
            self.assertEqual(reach(), {m[0], m[1]})
        for bad in (m[5], "900", "x" * 16, "..%2f..%2fetc", C_m(self.app, {"id": "other"}, self._rows()[0])):
            for what in ("cover", "audio"):
                self.assertEqual(self.tv.get(f"{base}/{what}/{bad}").status_code, 404, (what, bad))

    def test_the_token_is_the_only_key(self):
        link = self._create()
        token = self._token(link)
        other = self._create()
        forged = token[:-1] + ("A" if token[-1] != "A" else "B")
        mixed = other["id"] + "." + token.split(".")[1]
        for bad in (forged, mixed, link["id"], "x", token + "x"):
            r = self.tv.post(f"/api/cast/{bad}/sync", json={"rid": RID})
            self.assertEqual((r.status_code, r.get_json()), (410, {"error": "gone"}), bad)
        # It opens no session: nothing of the account answers.
        self._sync(link)
        self.assertEqual(self.tv.get("/api/me").status_code, 401)
        self.assertEqual(self._state(link, client=self.tv).status_code, 401)
        # Hostile bodies are only refused.
        for body in (b"", b"[]", b"{", b'{"rid": 5}', b'{"rid": "' + b"a" * 9000 + b'"}'):
            r = self.tv.post(f"/api/cast/{token}/sync", data=body)
            self.assertEqual(r.status_code, 400, body[:20])
        r = self._sync(link, n="x", j=[], p={}, d="NaN", s=4, e=[], key={})
        self.assertEqual(r.status_code, 200)

    def test_another_account_reaches_nothing(self):
        link = self._create()
        bob = self._login("bob", "B0bbb")
        self.assertEqual(self._state(link, client=bob).status_code, 404)
        self.assertEqual(self._cmd(link, "play", client=bob).status_code, 404)
        self.assertEqual(bob.patch(f"/api/cast/links/{link['id']}", json={"view": "next"}).status_code, 404)
        self.assertEqual(bob.delete(f"/api/cast/links/{link['id']}").status_code, 404)
        self.assertEqual(bob.get("/api/cast/links").get_json(), {"links": []})
        # Nor does a remote-control link the owner lent.
        lent, _ = self._controller("admin")
        self.assertEqual(lent.get("/api/cast/links").status_code, 403)

    def test_a_cut_link_a_new_password_and_a_disabled_account_end_it(self):
        link = self._create()
        self._play(link, self._rows())
        m = self._sync(link).get_json()["title"]["m"]
        self.assertEqual(self.owner.delete(f"/api/cast/links/{link['id']}").status_code, 204)
        self.assertEqual(self._sync(link).status_code, 410)
        self.assertEqual(self.tv.get(f"/api/cast/{self._token(link)}/audio/{m}").status_code, 410)
        self.assertEqual(self._cmd(link, "play").status_code, 404)
        link = self._create()
        self.assertEqual(self._sync(link).status_code, 200)
        User.update(session_epoch=5).where(User.name == "alice").execute()
        self.assertEqual(self._sync(link).status_code, 410)
        User.update(session_epoch=0, disabled=True).where(User.name == "alice").execute()
        self.assertEqual(self._sync(link).status_code, 410)
        User.update(disabled=False).where(User.name == "alice").execute()
        self.assertEqual(self._sync(link).status_code, 200)
        CastLink.update(expires=CastLink.created).execute()
        self.assertEqual(self._sync(link).status_code, 410)

    def test_the_owner_sets_it(self):
        link = self._create(name="Salon", view="animation", quality="FLAC")
        self.assertEqual((link["name"], link["view"], link["quality"]), ("Salon", "animation", "FLAC"))
        r = self.owner.patch(f"/api/cast/links/{link['id']}", json={"name": " Cuisine ", "quality": "OPUS_128"})
        self.assertEqual((r.get_json()["name"], r.get_json()["quality"]), ("Cuisine", "OPUS_128"))
        for bad in ({"view": "x"}, {"quality": "MP3"}, {"view": []}):
            self.assertEqual(self.owner.patch(f"/api/cast/links/{link['id']}", json=bad).status_code, 400)
        # The quality is also a setting of the player that is driven.
        self.assertEqual(self._cmd(link, "set", key="player.quality", value="OPUS_64").status_code, 200)
        self.assertEqual(self._sync(link).get_json()["q"], "OPUS_64")
        self.assertEqual(self._cmd(link, "set", key="player.quality", value="WAV").status_code, 400)
        self.assertEqual(self._cmd(link, "set", key="audio.eq", value=1).status_code, 400)
        # It is offered with the account's other players, and no device may take its name.
        listed = self.owner.get(f"/api/remote/devices?device={PHONE}").get_json()
        self.assertEqual([s["name"] for s in listed["screens"]], ["Cuisine"])
        r = self.owner.post("/api/remote/here", json={"device": link["device"]})
        self.assertEqual(r.status_code, 400)
        for _ in range(C.MAX_LINKS - 1):
            self._create()
        self.assertEqual(self.owner.post("/api/cast/links", json={}).status_code, 409)

    # -- a television's code ------------------------------------------------------------

    def test_a_code_names_a_screen(self):
        r = self.tv.post("/api/cast/pair").get_json()
        self.assertEqual(len(r["code"]), C.CODE_LENGTH)
        said = {"code": r["code"], "secret": r["secret"]}
        self.assertEqual(self.tv.post("/api/cast/pair/poll", json=said).get_json(), {"token": None})
        self.assertEqual(self.tv.post("/api/cast/pair/poll", json={**said, "secret": "x"}).status_code, 410)
        for secret in ("\ud800", 7, None, ["x"]):
            told = self.tv.post("/api/cast/pair/poll", json={**said, "secret": secret})
            self.assertEqual(told.status_code, 410, repr(secret))
        self.assertEqual(self.owner.post("/api/cast/links", json={"code": "AAAAAA"}).status_code, 404)
        typed = r["code"][:3].lower() + " " + r["code"][3:].lower()
        link = self._create(code=typed)
        token = self.tv.post("/api/cast/pair/poll", json=said).get_json()["token"]
        self.assertEqual(token, self._token(link))
        # Once: neither the code nor the answer serves twice.
        self.assertEqual(self.tv.post("/api/cast/pair/poll", json=said).status_code, 410)
        self.assertEqual(self.owner.post("/api/cast/links", json={"code": typed}).status_code, 404)

    def test_codes_are_not_guessed(self):
        for _ in range(20):
            self.owner.post("/api/cast/links", json={"code": "ZZZZZZ"})
        self.assertEqual(self.owner.post("/api/cast/links", json={"code": "ZZZZZZ"}).status_code, 429)

    # -- the pages ---------------------------------------------------------------------

    def test_the_pages_open_without_an_account(self):
        link = self._create()
        r = self.tv.get(link["path"])
        self.assertEqual(r.status_code, 200)
        page = r.get_data(as_text=True)
        self.assertIn(f"/api/cast/{self._token(link)}", page)
        self.assertNotIn("alice", page)
        self.assertIn("script-src 'self'", r.headers["Content-Security-Policy"])
        self.assertEqual(r.headers["Cache-Control"], "no-store")
        self.assertEqual(self.tv.get("/cast/nope").status_code, 404)
        self.assertIn("qrcode.js", self.tv.get("/tv").get_data(as_text=True))

    def test_the_link_of_a_television_hands_over(self):
        phone = {"User-Agent": "Mozilla/5.0 (Linux; Android 16; Pixel 9) Chrome/150.0 Mobile"}
        r = self.tv.get("/ecran/abc234")
        self.assertEqual(r.status_code, 200)
        self.assertIn("0;url=../app/#/?ecran=ABC234", r.get_data(as_text=True))
        self.assertIn("User-Agent", r.headers["Vary"])
        # On Android a tap opens the app, and the browser follows on its own without it.
        r = self.tv.get("/ecran/abc234", headers=phone)
        page = r.get_data(as_text=True)
        self.assertNotIn("http-equiv=refresh", page)
        self.assertIn("href='/app/#/?ecran=ABC234'", page)
        self.assertIn("intent://ecran/ABC234#Intent;scheme=neezer;package=fr.neezer.mobile;", page)
        self.assertIn("S.browser_fallback_url=http%3A%2F%2Flocalhost%2Fapp%2F%23%2F%3Fecran%3DABC234;end", page)
        self.assertEqual(r.headers["Cache-Control"], "no-store")
        # Under a path prefix, it stays under it.
        page = self.tv.get("/ecran/ABC234", headers=phone, environ_overrides={"SCRIPT_NAME": "/musique"}).get_data(as_text=True)
        self.assertIn("href='/musique/app/#/?ecran=ABC234'", page)
        self.assertIn("%2Fmusique%2Fapp%2F", page)
        for bad in ("ABC23", "ABC2345", "ABC23'", "ABC23%0A", "<script>"):
            self.assertEqual(self.tv.get(f"/ecran/{bad}", headers=phone).status_code, 404, bad)

    # -- the sound -----------------------------------------------------------------------

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_each_format_is_real(self):
        t = self._track("Alpha")
        link = self._create(quality="OPUS_128")
        self._play(link, [{"deezer_id": str(t.id), "title": "Alpha", "duration": 3}])
        m = self._sync(link).get_json()["title"]["m"]
        base = f"/api/cast/{self._token(link)}/audio/{m}"
        r = self.tv.get(base + "?q=OPUS_320")  # more than what was chosen
        self.assertEqual((r.status_code, r.data[:4]), (200, b"OggS"))
        self.assertLess(len(r.data), 90_000)
        self.assertEqual(self.tv.get(base + "?q=FLAC").data[:4], b"OggS")
        self.assertEqual(self.tv.get(base + "?q=OPUS_128&start=1").headers["X-NS-Start"], "1.000")
        for q, mime, mark in (("AAC_128", "audio/mp4", b"ftyp"), ("MP3_192", "audio/mpeg", b"")):
            self.assertIn(self.tv.get(base + f"?q={q}").status_code, (200, 503))
            self._until(lambda q=q: self.tv.get(base + f"?q={q}&ready=1").get_json()["ready"] == "ready")
            r = self.tv.get(base + f"?q={q}", headers={"Range": "bytes=0-99"})
            self.assertEqual((r.status_code, r.mimetype), (206, mime))
            self.assertIn(mark, r.data)
        self.owner.patch(f"/api/cast/links/{link['id']}", json={"quality": "FLAC"})
        self.assertEqual(self.tv.get(base + "?q=FLAC").data[:4], b"fLaC")

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_a_private_upload_of_another_is_not_played(self):
        t = self._track("Bravo", owner=User.get(User.name == "alice"))
        bob = self._login("bob", "B0bbb")
        link = self._create(client=bob)
        r = self._cmd(link, "play_queue", client=bob, tracks=[{"deezer_id": str(t.id), "title": "x"}])
        self.assertEqual(r.status_code, 200)
        m = self._sync(link).get_json()["title"]["m"]
        base = f"/api/cast/{self._token(link)}"
        self.assertGreaterEqual(self.tv.get(f"{base}/audio/{m}?q=OPUS_128").status_code, 400)
        self.assertEqual(self.tv.get(f"{base}/audio/{m}?q=AAC_128&ready=1").status_code, 404)
        self.assertEqual(self.tv.get(f"{base}/cover/{m}").status_code, 404)

    def _until(self, check, tries=600):
        for _ in range(tries):
            if check():
                return
            time.sleep(0.1)
        self.fail("never happened")

    @unittest.skipUnless(HAS_FFMPEG, "needs ffmpeg")
    def test_the_listen_is_the_drivers_and_no_longer_than_it_lasted(self):
        t = self._track("Charlie", seconds=300)
        link = self._create()
        row = {"deezer_id": str(t.id), "title": "Charlie", "duration": 300}
        self._play(link, [row, *self._rows()])
        clock = [time.monotonic()]
        with mock.patch.object(C.time, "monotonic", lambda: clock[0]):
            r = self._sync(link).get_json()
            say = {"n": r["n"], "j": r["j"], "s": "playing"}
            for p in range(0, 45, 5):
                self._sync(link, p=p, **say)
                clock[0] += 5
            self._sync(link, p=290, **say)  # a leap is not a listen
            self.assertEqual(ListenEvent.select().count(), 0)
            self.assertEqual(self._cmd(link, "next").status_code, 200)
        event = ListenEvent.get()
        self.assertEqual((event.user.name, event.track_id), ("alice", t.id))
        self.assertTrue(38 <= event.listened <= 48, event.listened)
        self.assertEqual(Track.get_by_id(t.id).play_count, 1)


def C_m(app, link, track):
    with app.app_context():
        return C._m(link["id"], track)


class FormatsTestCase(unittest.TestCase):
    def test_what_may_be_asked(self):
        self.assertEqual(F.wanted("aac_128"), ("AAC", 128))
        self.assertEqual(F.wanted("AAC_999"), ("AAC", 256))
        self.assertEqual(F.wanted("MP3_320"), ("MP3", 320))
        for raw in ("OPUS_128", "FLAC", "AAC", "AAC_1", "", None, "AAC_128;x"):
            self.assertIsNone(F.wanted(raw), raw)


if __name__ == "__main__":
    unittest.main()
