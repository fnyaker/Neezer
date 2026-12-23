# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A server connected to ONE source, and it is not Deezer: the whole walk.

Search, play, like, on disk, restart with the source gone, replay, history: on a
real server process, a real configuration file and a real database, with no
Deezer account anywhere. YouTube first (what the owner asked for), then the fake
provider as a third party's would be installed: the same walk, line for line.
"""

import http.client
import json
import os
import shutil
import site
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PASSWORD = "Zx9-corbeau-lune"


class Reply:
    def __init__(self, status, headers, body):
        self.status, self.headers, self.body = status, headers, body

    @property
    def json(self):
        return json.loads(self.body)


@unittest.skipUnless(shutil.which("ffmpeg"), "needs ffmpeg")
class OneSource(unittest.TestCase):
    source = "youtube"
    least = 10_000  # bytes of a title

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.db = os.path.join(self.tmp, "neezer.db")
        self.conf = os.path.join(self.tmp, "neezer.conf")
        self.ports = os.path.join(self.tmp, "port")
        self.proc = None
        self.cookies = {}
        self.addCleanup(self.stop)

    # -- the server ---------------------------------------------------------------

    def configure(self, extra=""):
        with open(self.conf, "w") as fh:
            fh.write(
                f"[base]\ndatabase_uri = sqlite:///{self.db}\n"
                f"[webapp]\ncache_dir = {self.tmp}/cache\nmount_webui = on\nmount_api = on\n"
                f"log_level = INFO\n{extra}"
            )

    def start(self):
        if os.path.exists(self.ports):
            os.remove(self.ports)
        env = {k: v for k, v in os.environ.items()
               if not k.startswith(("DEEZER_", "NEEZER_", "SUPYSONIC_"))}
        env["HOME"] = self.tmp  # no configuration or folder of this machine
        env["PYTHONUSERBASE"] = site.getuserbase()  # but its packages
        env["PYTHONPATH"] = ROOT
        self.log = open(os.path.join(self.tmp, "log"), "a")
        self.addCleanup(self.log.close)
        self.proc = subprocess.Popen(
            [sys.executable, "-m", "tests.solo_server", self.conf, self.source, self.ports],
            cwd=ROOT, env=env, stdout=self.log, stderr=subprocess.STDOUT,
        )
        self.until(lambda: os.path.exists(self.ports), "the server did not start", 90)
        with open(self.ports) as fh:
            self.port = int(fh.read())
        self.cookies = {}
        r = self.call("POST", "/api/login", {"username": "alice", "password": PASSWORD})
        self.assertEqual(r.status, 200, r.body)

    def stop(self):
        if self.proc is not None:
            self.proc.kill()
            self.proc.wait(30)
            self.proc = None

    def until(self, what, message, seconds=30):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            got = what()
            if got:
                return got
            if self.proc is not None and self.proc.poll() is not None:
                break
            time.sleep(0.05)
        with open(os.path.join(self.tmp, "log")) as fh:
            self.fail(f"{message}\n{fh.read()[-4000:]}")

    def call(self, method, path, body=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
        headers = {"Origin": f"http://127.0.0.1:{self.port}"}
        if body is not None:
            headers["Content-Type"] = "application/json"
            body = json.dumps(body)
        if self.cookies:
            headers["Cookie"] = "; ".join(f"{k}={v}" for k, v in self.cookies.items())
        conn.request(method, path, body, headers)
        r = conn.getresponse()
        reply = Reply(r.status, r.headers, r.read())
        for line in r.headers.get_all("Set-Cookie") or []:
            key, value = line.split(";")[0].split("=", 1)
            self.cookies[key] = value
        conn.close()
        return reply

    def ok(self, method, path, body=None):
        r = self.call(method, path, body)
        self.assertIn(r.status, (200, 204, 206), f"{method} {path}: {r.body[:300]}")
        return r

    def asked(self):
        with open(self.ports + ".out") as fh:
            return fh.read().split("\n")[:-1]

    def rows(self, sql, *args):
        con = sqlite3.connect(self.db, timeout=30)
        try:
            return con.execute(sql, args).fetchall()
        finally:
            con.close()

    def path_of(self, tid):
        """Where the row's file is, once it is on disk; None before."""
        found = self.rows("SELECT path FROM track WHERE id = ?", uuid.UUID(tid).hex) or self.rows(
            "SELECT path FROM track WHERE id = ?", uuid.UUID(tid).bytes
        ) or self.rows("SELECT path FROM track WHERE id = ?", tid)
        path = found[0][0] if found else None
        return path if path and os.path.isfile(path) else None

    def walk(self, archive):
        self.start()
        place = {s["id"]: s["place"] for s in self.ok("GET", "/api/me").json["user"]["sources"]}
        self.assertEqual(place.get(self.source), "main")

        # Search: the one box, no Deezer to ask, and nobody had to be let in.
        found = self.ok("GET", "/api/search?q=daft+punk").json["tracks"]
        self.assertEqual([t["title"] for t in found], ["One More Time", "Aerodynamic", "Voyager"])
        self.assertEqual({t["source"] for t in found}, {self.source})
        first, second, third = (t["deezer_id"] for t in found)

        # Play one, like another that nobody played, download a third.
        self.assertGreater(len(self.ok("GET", f"/api/stream/{first}").body), self.least)
        self.ok("POST", "/api/listen", {"id": first, "listened": 3})
        self.ok("POST", "/api/favorite", {"id": second})
        self.assertEqual(self.ok("POST", "/api/download", {"ids": [third]}).json["queued"], 1)
        files = [
            self.until(lambda t=t: self.path_of(t), f"{t} is not on disk") for t in (first, second, third)
        ]
        for path in files:
            self.assertTrue(path.startswith(archive + os.sep), path)
        self.until(lambda: self.ok("GET", "/api/download/status").json["pending"] == 0, "still pending")
        storage = self.ok("GET", "/api/storage").json
        self.assertEqual((storage["tracks_total"], storage["tracks_archived"]), (3, 3))
        self.assertEqual(storage["archive_dir"], archive)

        # Restart with the source switched off: everything plays from the disk.
        self.ok("PUT", "/api/sources", {"enabled": {self.source: False}})
        self.stop()
        os.remove(self.ports + ".out")
        self.start()
        for tid in (first, second, third):
            self.assertGreater(len(self.ok("GET", f"/api/stream/{tid}").body), self.least)
        hits = self.ok("GET", "/api/search?q=aerodynamic").json["tracks"]
        self.assertEqual([t["deezer_id"] for t in hits], [second])
        liked = self.ok("GET", "/api/me/favorites").json
        self.assertIn(second, json.dumps(liked))
        self.assertIn(first, json.dumps(self.ok("GET", "/api/history").json))
        self.assertEqual([u for u in self.asked() if self.source in u or "deezer" in u], [])

    def titles(self, path, key="tracks"):
        return [t["title"] for t in self.ok("GET", path).json[key]]

    def test_every_screen_that_needs_no_account(self):
        """A friend's first day on a server that has this source and no other."""
        self.configure()
        self.start()

        # Invited, welcomed with the source's own artists.
        token = self.call("POST", "/api/admin/invites", {}).json["token"]
        self.cookies = {}
        r = self.call("POST", "/api/invites/redeem", {
            "token": token, "username": "elodie", "password": PASSWORD, "password_confirm": PASSWORD})
        self.assertEqual(r.status, 201, r.body)
        self.assertEqual(self.ok("GET", "/api/onboarding").json["step"], "artists")

        def feed():
            page = self.ok("GET", "/api/onboarding/artists").json
            self.assertIn(page["state"], ("ready", "building"), page)  # never « unavailable »
            return page if page["items"] else None

        page = self.until(feed, "the onboarding shows nobody")
        self.assertEqual(page["source"], self.source)
        artists = {}
        for name in ("Daft Punk", "Justice", "Air"):
            hit = self.ok("GET", "/api/onboarding/search?q=" + name.split()[0].lower()).json["items"]
            self.assertEqual([a["name"] for a in hit], [name])
            artists[name] = hit[0]["id"]
        self.ok("POST", "/api/onboarding/like", {"id": artists["Justice"]})
        near = f"/api/onboarding/related/{artists['Justice']}"
        self.until(lambda: "Daft Punk" in json.dumps(self.ok("GET", near).json), "nobody is close to them")
        # A third party's images are not in the page's policy: the server shows them.
        for a in page["items"][:5]:
            self.assertTrue(a["picture"].startswith("/api/onboarding/picture/"), a["picture"])
            self.until(lambda url=a["picture"]: self.call("GET", url).status == 200, "no portrait")
        self.ok("POST", "/api/onboarding/artists/done", {})
        self.ok("POST", "/api/onboarding/account/done", {})
        self.assertIn("Justice", json.dumps(self.ok("GET", "/api/me/artists").json))

        # Played as it is, then at less than it is.
        found = {t["title"]: t["deezer_id"] for t in self.ok("GET", "/api/search?q=daft+punk").json["tracks"]}
        one = found["One More Time"]
        self.assertGreater(len(self.ok("GET", f"/api/stream/{one}").body), self.least)
        self.until(lambda: self.path_of(one), "not on disk")
        self.assertEqual(self.ok("GET", f"/api/stream/{one}?q=OPUS_64").body[:4], b"OggS")
        self.ok("POST", "/api/listen", {"id": one, "listened": 1})

        # A playlist, by hand then from a link of the source.
        mine = self.ok("POST", "/api/playlists", {"title": "Ma liste", "tracks": [one]}).json["id"]
        self.ok("POST", f"/api/playlist/{mine}/tracks", {"tracks": [found["Voyager"]]})
        self.assertEqual(self.titles(f"/api/playlist/{mine}"), ["One More Time", "Voyager"])
        job = self.ok("POST", "/api/import/playlist", {"url": self.playlist_link}).json["id"]
        read = f"/api/import/playlist/{job}"
        self.until(lambda: self.ok("GET", read).json["state"] == "done", "the link is never read")
        self.ok("POST", read + "/save", {})
        saved = self.until(lambda: self.ok("GET", read).json.get("playlist_id"), "never saved")
        self.assertEqual(self.titles(f"/api/playlist/{saved}"), ["One More Time", "Genesis"])

        # Kept offline: queued, waited for as the app does, and taken from the disk.
        keep = [found["Aerodynamic"], found["Voyager"]]
        self.ok("POST", "/api/download", {"ids": keep})
        for tid in keep:
            self.until(lambda t=tid: self.ok("GET", f"/api/stream/{t}/ready").json["ready"], "never ready")
            self.assertGreater(len(self.ok("GET", f"/api/stream/{tid}").body), self.least)

        # The releases of who they follow, and what the source's neighbours bring.
        friend, self.cookies = self.cookies, {}
        self.ok("POST", "/api/login", {"username": "alice", "password": PASSWORD})
        self.ok("POST", "/api/releases/check", {})
        self.until(lambda: not self.ok("GET", "/api/releases/settings").json["running"], "the check never ends")
        self.assertTrue(self.ok("GET", "/api/explorer").json["enabled"])
        self.ok("GET", "/api/explorer/styles")
        # No excerpt to hear a title on: what the playlists named after the style agree on.
        def dug():
            dig = self.ok("POST", "/api/explorer/discover", {"style": "House", "level": 3}).json
            return dig if dig["state"] == "ready" else None

        lists = [p for p in self.until(dug, "the Explorer never ends")["playlists"] if not p.get("known")]
        self.assertEqual([p["title"] for p in lists], ["House 2026", "Best House music", "House of Gucci (Soundtrack)"])
        # Both hold it; the one played above is archived, and our own analysis judges it.
        self.assertIn("Nuit blanche", [t["title"] for t in lists[0]["tracks"]][:2])
        self.assertNotIn("matched", lists[0])
        self.assertEqual(self.call("GET", lists[0]["cover"]).status, 200)
        self.cookies = friend
        new = self.ok("GET", "/api/releases").json
        self.assertEqual([r["title"] for r in new["releases"]], ["Hyperdrama"])
        self.assertEqual([t["title"] for t in new["tracks"]], ["Neverender"])
        page = self.ok("GET", f"/api/album/{new['releases'][0]['deezer_id']}").json
        self.assertEqual([t["title"] for t in page["tracks"]], ["Neverender"])
        self.assertGreater(len(self.ok("GET", f"/api/stream/{page['tracks'][0]['deezer_id']}").body), self.least)

        # The stations: from the library, then, further out, a title of somebody
        # the source says is close and the library has nothing of.
        near = [t["title"] for t in self.ok("POST", "/api/flow", {"d": 0}).json["tracks"]]
        self.assertIn("One More Time", near)
        far = {t["title"]: t for t in self.ok("POST", "/api/flow", {"d": 1}).json["tracks"]}
        self.assertIn("La femme d'argent", far)
        find = far["La femme d'argent"]
        who = self.ok("GET", f"/api/artist/{find['artist']['deezer_id']}").json["artist"]
        self.assertEqual((who["name"], who["deezer_id"]), ("Air", artists["Air"]))
        cards = self.ok("GET", "/api/recommend?d=1").json["artists"]
        self.assertIn(artists["Air"], [a.get("deezer_id") for a in cards])
        self.assertGreater(len(self.ok("GET", f"/api/stream/{find['deezer_id']}").body), self.least)
        self.assertTrue(self.ok("GET", f"/api/radio/track/{one}").json["tracks"])

        # Nobody else was asked for any of it.
        self.assertEqual([u for u in self.asked() if any(o in u for o in self.others)], [])
        with open(os.path.join(self.tmp, "log")) as fh:
            self.assertNotIn("Traceback", fh.read())


class YoutubeAlone(OneSource):
    """What the owner will run once Deezer is gone. ``ytmusicapi`` answers from
    ``solo_server`` in its own shapes, ``yt-dlp`` gives real Opus."""

    playlist_link = "https://music.youtube.com/playlist?list=PLfrenchtouch00"
    others = ("deezer", "fake")

    def test_the_walk_with_no_archive_folder_configured(self):
        self.configure()
        self.walk(os.path.join(self.tmp, "archive"))

    def test_the_walk_with_the_folder_named(self):
        archive = os.path.join(self.tmp, "music")
        self.configure()
        with open(self.conf) as fh:
            text = fh.read()
        with open(self.conf, "w") as fh:
            fh.write(text.replace("[webapp]", f"archive_dir = {archive}\n[webapp]", 1))
        os.mkdir(archive)
        self.walk(archive)

    def test_a_folder_named_by_an_old_deezer_section_still_is_the_folder(self):
        archive = os.path.join(self.tmp, "old music")
        os.mkdir(archive)
        self.configure(f"[deezer]\narchive_dir = {archive}\n")
        self.walk(archive)

    def test_a_configuration_that_loses_its_deezer_section_keeps_its_archive(self):
        """The subscription ends, the [deezer] section goes: the files stay
        where they are and the next ones join them."""
        archive = os.path.join(self.tmp, "old music")
        os.mkdir(archive)
        self.configure(f"[deezer]\narchive_dir = {archive}\n")
        self.start()
        found = self.ok("GET", "/api/search?q=daft+punk").json["tracks"]
        first, second = found[0]["deezer_id"], found[1]["deezer_id"]
        self.ok("GET", f"/api/stream/{first}")
        before = self.until(lambda: self.path_of(first), "not on disk")
        self.stop()
        self.configure()
        self.start()
        self.assertEqual(self.ok("GET", "/api/storage").json["archive_dir"], archive)
        self.assertEqual(self.path_of(first), before)
        self.ok("GET", f"/api/stream/{first}")
        self.ok("POST", "/api/favorite", {"id": second})
        after = self.until(lambda: self.path_of(second), "not on disk")
        self.assertTrue(after.startswith(archive + os.sep), after)
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "archive")))

    def test_the_jobs_of_the_archive_run_without_deezer(self):
        self.configure()
        self.start()
        self.assertEqual(self.ok("POST", "/api/sync").status, 200)
        self.until(lambda: not self.ok("GET", "/api/sync/status").json["running"], "sync never ends")
        self.assertIn(self.call("POST", "/api/archive/backfill", {}).status, (200, 202))
        with open(os.path.join(self.tmp, "log")) as fh:
            self.assertNotIn("unreachable", fh.read())  # nothing to wait for
        self.assertEqual([u for u in self.asked() if "deezer" in u], [])


class FakeAlone(OneSource):
    """The provider of a third party, alone, installed as its package would be:
    the same walk, through the interface and nothing else."""

    source = "fake"
    playlist_link = "https://fake.example/p/mix"
    others = ("deezer", "youtube")

    def test_the_walk(self):
        self.configure()
        self.walk(os.path.join(self.tmp, "archive"))


del OneSource
if __name__ == "__main__":
    unittest.main()
