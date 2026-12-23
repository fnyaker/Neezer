# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A server connected to ONE source, and it is not Deezer: the whole walk.

Search, play, like, on disk, restart with the source gone, replay, history: on a
real server process, a real configuration file and a real database, with no
Deezer account anywhere. YouTube first (what the owner asked for), then the fake
provider as a third party's would be installed, as far as it can go today.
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


class YoutubeAlone(OneSource):
    def walk(self, archive):
        self.start()
        place = {s["id"]: s["place"] for s in self.ok("GET", "/api/me").json["user"]["sources"]}
        self.assertEqual(place.get("youtube"), "main")

        # Search: the one box, no Deezer to ask.
        found = self.ok("GET", "/api/search?q=daft+punk").json["tracks"]
        self.assertEqual([t["title"] for t in found], ["One More Time", "Aerodynamic", "Voyager"])
        self.assertEqual({t["source"] for t in found}, {"youtube"})
        first, second, third = (t["deezer_id"] for t in found)

        # Play one, like another that nobody played, download a third.
        self.assertGreater(len(self.ok("GET", f"/api/stream/{first}").body), 10_000)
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

        # Restart with YouTube switched off: everything plays from the disk.
        self.ok("PUT", "/api/youtube/settings", {"enabled": False})
        self.stop()
        os.remove(self.ports + ".out")
        self.start()
        for tid in (first, second, third):
            self.assertGreater(len(self.ok("GET", f"/api/stream/{tid}").body), 10_000)
        hits = self.ok("GET", "/api/search?q=aerodynamic").json["tracks"]
        self.assertEqual([t["deezer_id"] for t in hits], [second])
        liked = self.ok("GET", "/api/me/favorites").json
        self.assertIn(second, json.dumps(liked))
        self.assertIn(first, json.dumps(self.ok("GET", "/api/history").json))
        self.assertEqual([u for u in self.asked() if "youtube" in u or "deezer" in u], [])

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
    """The provider of a third party, alone. What it cannot do yet is asserted
    too: the day a later lot gives it, the line falls and says so."""

    source = "fake"

    def add_row(self, archive, ref, title):
        """The row a search hit will become with the search lot (nothing turns
        the hit of an unknown provider into a row yet)."""
        code = (
            "import sys, uuid\n"
            "from neezer.db import *\n"
            "from neezer.db import init_database\n"
            "from neezer import sources\n"
            "from neezer.deezer import ids, library\n"
            "db, root, ref, title = sys.argv[1:]\n"
            "init_database('sqlite:///' + db)\n"
            "open_connection(reuse=True)\n"
            "folder = library.get_root_folder(root)\n"
            "artist, _ = Artist.get_or_create(name='Daft Punk')\n"
            "album, _ = Album.get_or_create(name='Discovery', artist=artist)\n"
            "t = Track.create(id=ids.entity_uuid('fake', 'track', ref), disc=1, number=1, title=title,\n"
            "    duration=1, has_art=False, album=album, artist=artist, bitrate=0, path=root + '/fake/' + ref + '.wav',\n"
            "    created=now(), last_modification=0, root_folder=folder, folder=folder)\n"
            "sources.attach(t, 'fake', ref)\n"
        )
        subprocess.run([sys.executable, "-c", code, self.db, archive, ref, title],
                       cwd=ROOT, check=True, timeout=60)

    def test_the_walk(self):
        self.configure()
        self.start()
        archive = os.path.join(self.tmp, "archive")
        place = {s["id"]: s["place"] for s in self.ok("GET", "/api/me").json["user"]["sources"]}
        self.assertEqual(place.get("fake"), "main")
        # A third party's provider serves nobody until an admin says who.
        self.assertEqual(self.ok("GET", "/api/search?q=daft+punk").json["tracks"], [])
        for feature in ("search", "stream"):
            self.ok("PUT", "/api/access/grants",
                    {"provider": "fake", "account": "", "feature": feature, "subjects": ["all"]})
        found = self.ok("GET", "/api/search?q=daft+punk").json["tracks"]
        self.assertEqual(len(found), 3)
        self.assertEqual({t["source"] for t in found}, {"fake"})
        first, second = found[0]["deezer_id"], found[1]["deezer_id"]

        # Lot 4's: a hit of an unknown provider is not a row yet.
        self.assertIn(self.call("GET", f"/api/stream/{first}").status, (400, 404))
        self.add_row(archive, "dafaaaaaaa1", "One More Time")
        self.add_row(archive, "dafaaaaaaa2", "Aerodynamic")

        # A like and a download bring the file, through the interface alone.
        self.ok("POST", "/api/favorite", {"id": first})
        self.assertEqual(self.ok("POST", "/api/download", {"ids": [second]}).json["queued"], 1)
        for tid in (first, second):
            path = self.until(lambda t=tid: self.path_of(t), f"{tid} is not on disk")
            self.assertTrue(path.startswith(archive + os.sep), path)
        self.ok("GET", f"/api/stream/{first}")
        self.ok("POST", "/api/listen", {"id": first, "listened": 1})
        storage = self.ok("GET", "/api/storage").json
        self.assertEqual((storage["tracks_total"], storage["tracks_archived"]), (2, 2))

        self.stop()
        self.start()
        for tid in (first, second):
            self.ok("GET", f"/api/stream/{tid}")
        self.assertIn(first, json.dumps(self.ok("GET", "/api/history").json))
        self.assertIn(first, json.dumps(self.ok("GET", "/api/me/favorites").json))
        self.assertEqual([u for u in self.asked() if "deezer" in u], [])


del OneSource
if __name__ == "__main__":
    unittest.main()
