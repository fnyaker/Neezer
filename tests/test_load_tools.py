# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The instruments that say what the apps cost read what they claim to."""

import importlib.util
import io
import json
import os
import unittest
from contextlib import redirect_stdout
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def load(path):
    name = os.path.splitext(os.path.basename(path))[0]
    spec = importlib.util.spec_from_file_location(name, os.path.join(ROOT, path))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class PhoneLoadTestCase(unittest.TestCase):
    STAT = "4711 (fr.neezer (x)) S 1 2 3 4 5 6 7 8 9 10 250 50 0 0 20 0 60 0 9 9\n"
    MEMINFO = (
        " App Summary\n                       Pss(KB)\n"
        "           TOTAL PSS:   153,600            TOTAL RSS:   230,000\n"
    )
    GFX = "Stats since: 1ns\nTotal frames rendered: 1200\nJanky frames: 30 (2.50%)\n"

    def setUp(self):
        self.load = load("mobile/tools/load.py")

    def test_it_reads_what_android_prints(self):
        self.assertEqual(self.load.parse_stat(self.STAT), 3.0)
        self.assertEqual(self.load.parse_meminfo(self.MEMINFO), 153600)
        self.assertEqual(self.load.parse_gfxinfo(self.GFX), (1200, 30))
        self.assertEqual(
            self.load.parse_io("rchar: 2048\nwchar: 1024\nsyscr: 5\n"), (2048, 1024)
        )

    def test_a_refusal_is_said_and_a_restart_is_not_a_negative_cost(self):
        before = {"pid": "1", "cpu_s": 1.0, "frames": 10, "read": None}
        after = {"pid": "1", "cpu_s": 1.5, "frames": 70, "read": 4096}
        said = self.load.line("repos", before, after)
        self.assertIn("cpu_s=0.50", said)
        self.assertIn("frames=60", said)
        self.assertIn("read_kb=n/a", said)
        self.assertIn("frames=n/a", self.load.line("x", {**before, "pid": "9"}, after))
        self.assertIn("pss_mb=n/a", self.load.line("x", {}, {}))

    def test_without_a_device_it_says_so_and_does_not_fail(self):
        out = io.StringIO()
        with redirect_stdout(out), mock.patch("sys.stderr", io.StringIO()):
            for step in ("start", "stop"):
                self.load.main(["--adb", "/nowhere/adb", "--serial", "t", step, "vide"])
        self.assertIn('load window="vide" cpu_s=n/a', out.getvalue())


class ServerLoadTestCase(unittest.TestCase):
    def test_it_counts_requests_bytes_and_statements(self):
        import peewee

        original = peewee.Database.execute_sql
        self.addCleanup(setattr, peewee.Database, "execute_sql", original)
        database = peewee.SqliteDatabase(":memory:")
        self.addCleanup(database.close)

        def app(environ, start_response):
            database.execute_sql("SELECT 1")
            database.execute_sql("SELECT 2")
            start_response("200 OK", [])
            return [b"abc", b"de"]

        meter = load("tools/loadmeter.py").LoadMeter(app)

        def get(path):
            return b"".join(meter({"PATH_INFO": path}, lambda *_: None))

        first = json.loads(get("/__load"))
        self.assertEqual(get("/api/x"), b"abcde")
        self.assertEqual(get("/api/cover/x"), b"abcde")
        database.execute_sql("SELECT 3")  # a job of the server's own
        second = json.loads(get("/__load"))
        self.assertEqual(
            [second[k] - first[k] for k in ("requests", "bytes_out", "sql", "covers_sql", "background_sql")],
            [2, 10, 4, 2, 1],
        )
        self.assertGreater(second["rss_kb"], 1000)
        self.assertGreaterEqual(second["cpu_s"], first["cpu_s"])


if __name__ == "__main__":
    unittest.main()
