# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Adding a source is ONE file: ``toy_source/sifflet.py`` and nothing else.

The file is installed as a package would be (a module, an entry point) beside a
server that has never heard of it, then a person uses it: found, played, liked,
downloaded, put in a playlist, played by a Subsonic app, switched off. The last
test is the count: outside its file, nothing in the server, the web player or
the native apps names it.
"""

import os
import subprocess
import unittest
from urllib.parse import urlencode

from . import test_one_source as solo

FILE = os.path.join(solo.ROOT, "tests", "toy_source", "sifflet.py")


class ToySource(solo.FakeAlone):
    source = "toy"
    test_the_walk = test_every_screen_that_needs_no_account = None

    def test_one_file_is_a_whole_source(self):
        self.configure()
        self.start()

        # Réglages → Sources shows it, first: it is made to lead.
        shown = self.ok("GET", "/api/sources").json["sources"]
        mine = next(s for s in shown if s["id"] == "sifflet")
        self.assertEqual((mine["name"], mine["place"]), ("Sifflet", "main"), shown)

        found = self.ok("GET", "/api/search?q=siffleur").json["tracks"]
        self.assertEqual([t["title"] for t in found], ["Le la", "Le mi", "Le do"])
        self.assertEqual({t["source"] for t in found}, {"sifflet"})
        la, mi, do = (t["deezer_id"] for t in found)

        whole = self.ok("GET", f"/api/stream/{la}").body
        self.assertEqual((whole[:4], len(whole)), (b"RIFF", 44 + 2 * 44100 * 4))
        self.assertEqual(self.ok("GET", f"/api/stream/{la}?q=OPUS_128").body[:4], b"OggS")
        self.ok("POST", "/api/listen", {"id": la, "listened": 2})
        self.ok("POST", "/api/favorite", {"id": mi})
        self.assertEqual(self.ok("POST", "/api/download", {"ids": [do]}).json["queued"], 1)
        for tid in (la, mi, do):
            self.until(lambda t=tid: self.path_of(t), f"{tid} is not on disk")
        kept = self.ok("POST", "/api/playlists", {"title": "Sifflets", "tracks": [la, do]}).json["id"]
        self.assertEqual(self.titles(f"/api/playlist/{kept}"), ["Le la", "Le do"])

        # Another app, through Subsonic.
        who = {"u": "alice", "p": solo.PASSWORD, "v": "1.16.1", "c": "test", "f": "json"}
        songs = self.ok("GET", "/rest/search3.view?" + urlencode({**who, "query": "Le mi"})).json
        song = songs["subsonic-response"]["searchResult3"]["song"][0]
        self.assertEqual(song["title"], "Le mi")
        self.assertGreater(len(self.ok("GET", "/rest/stream.view?" + urlencode({**who, "id": song["id"]})).body), 10_000)

        # Off, what was kept still plays.
        self.ok("PUT", "/api/sources", {"enabled": {"sifflet": False}})
        self.assertEqual(self.ok("GET", f"/api/stream/{mi}").body[:4], b"RIFF")
        with open(os.path.join(self.tmp, "log")) as fh:
            self.assertNotIn("Traceback", fh.read())
        self.assertEqual([u for u in self.asked() if "deezer" in u], [])

    def test_nothing_else_had_to_be_written(self):
        said = subprocess.run(
            ["git", "grep", "-l", "--untracked", "-i", "sifflet", "--", "neezer", "deezerpy", "webapp/src", "mobile", "desktop",
             "docker", "setup.cfg", "pyproject.toml", "config.sample", ":!*/tests/*"],
            cwd=solo.ROOT, capture_output=True, text=True)
        if said.returncode > 1:
            self.skipTest("not a git checkout")
        self.assertEqual(said.stdout.split(), [])
        with open(FILE) as fh:
            code = [line for line in fh if line.strip() and not line.lstrip().startswith(("#", '"""'))]
        self.assertLessEqual(len(code), 30, "a source got harder to write")


if __name__ == "__main__":
    unittest.main()
