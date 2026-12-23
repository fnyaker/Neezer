# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The compiled half (``neezer/native.py``, ``server/native``) answers what the
Python half answers, byte for byte, and its absence costs nothing but CPU.

Without the module the comparisons skip; NS_REQUIRE_NATIVE=1 (CI's image job)
makes that an error, so a green run cannot be one that quietly fell back.
"""

import gzip
import hashlib
import json
import os
import re
import subprocess  # nosec B404 - this interpreter, on a fixed script
import sys
import types
import unittest
from unittest import mock

from neezer import native, webui
from neezer.db import Album, Artist, Track

from tests.test_webui_lists import ListsTestCase as ListsBase, count_statements

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ACTIVE = native.status()["state"] == "active"
if not ACTIVE and os.environ.get("NS_REQUIRE_NATIVE") == "1":  # pragma: no cover
    raise RuntimeError(f"NS_REQUIRE_NATIVE=1 but the module is {native.status()}")

A, B, C, D = ("0123456789abcdef0123456789abcde" + c for c in "0123")
DASHED = "00112233-4455-6677-8899-aabbccddeeff"

ROW = dict(
    id=A, deezer_id="3135556", title="Titre", duration=200, unavailable=0, gain=-7.5,
    youtube_id=None, bitrate=1411, release_date="2020-01-02", artist_id=B,
    artist_deezer_id="27", artist_name="Artiste", album_id=C, album_deezer_id="302127",
    album_name="Album", album_cover_md5="ab", path="/m/a.flac", last_modification=1700000000,
)
LOCAL = dict(deezer_id=None, artist_deezer_id=None, album_deezer_id=None)
YOUTUBE = dict(LOCAL, youtube_id="dQw4w9WgXcQ")

TEXTS = (
    "", "Édith", 'dit "oui" \\ non/oui', "\x00\x01\x1f\x7f\x80\x9f\b\f\n\r\t",
    "🎵 \u2028\u2029\ufeff\uffff", "a" * 5000, "</script><b>&",
)
GAINS = (None, 0, 0.0, -0.0, 3, 1e-7, 1e16, 1e22, 0.1 + 0.2, -12.34, 5e-324, 1.7976931348623157e308)
PATHS = (
    None, "", "/m/a", "/m/a.", "/m/.flac", "/m/..flac", "/m/...a.b", "/m/a.b/c", "/m/a.b.OPUS",
    "a.Mp3", "/m/a.we\"ird", "/m/a.flac/", "/m/a b.x y",
)


def rows(**changes):
    return [tuple({**ROW, **changes}.values())]


def shapes():
    """``(name, rows, credits)`` for every shape a row can take."""
    kinds = {"deezer": {}, "local": LOCAL, "youtube": YOUTUBE}
    for kind, base in kinds.items():
        yield kind, rows(**base), []
        for column in ("title", "artist_name", "album_name", "release_date"):
            for value in (None, *TEXTS):
                if (kind, column, value) == ("deezer", "artist_name", None):
                    continue  # no such row: Python itself has no answer for it
                yield f"{kind} {column} {value!r:.40}", rows(**{**base, column: value}), []
        for gain in GAINS:
            yield f"{kind} gain {gain}", rows(**base, gain=gain), []
        for bitrate in (None, 0, 320, 133, -1):
            for suffix in (*webui._QUALITY_NAMES, "xyz"):
                for modified in (0, 1700000000):
                    yield (
                        f"{kind} {suffix} {bitrate} {modified}",
                        rows(**base, path="/m/t." + suffix, bitrate=bitrate, last_modification=modified),
                        [],
                    )
        for path in PATHS:
            yield f"{kind} path {path}", rows(**base, path=path), []
        for duration, gone in ((None, 1), (0, True), (86400, False)):
            yield f"{kind} {duration} {gone}", rows(**base, duration=duration, unavailable=gone), []
        # PostgreSQL gives a UUID its dashes.
        yield f"{kind} dashed", rows(**base, id=DASHED, artist_id=DASHED, album_id=DASHED), []
    yield "youtube, an empty id", rows(**LOCAL, youtube_id=""), []
    yield "deezer, a video too", rows(youtube_id="dQw4w9WgXcQ"), []
    for value in (None, ""):
        yield f"provider ids {value!r}", rows(artist_deezer_id=value, album_deezer_id=value), []
    yield "an empty deezer id", rows(deezer_id=""), []
    roles = ("Main", "Featured", None, "main")
    for first in roles:
        for second in (*roles, "-"):
            for names in (("X", "Y é"), ("", ""), ("", "Y")):
                credits = [(A, "1", B, names[0], first)]
                if second != "-":
                    credits.append((A, None, D, names[1], second))
                yield f"credits {first} {second} {names}", rows(), credits
                yield "credits, no name on the row", rows(artist_name=None), credits
    yield "credits of another row", rows(), [(B, "1", C, "X", "Main")]
    yield "credits of a local row", rows(**LOCAL), [(A, "1", B, "X", "Main")]
    yield "nothing", [], []
    many = [rows(id=f"{n:032x}", title=f"Titre {n}", gain=n / 7)[0] for n in range(4000)]
    yield "4000 rows", many, [(f"{n:032x}", str(n), B, f"N{n}", "Main") for n in range(4000)]


def in_python(rows, credits):
    """What ``jsonify`` writes for the list."""
    return json.dumps(webui._row_dicts(rows, credits), sort_keys=True, separators=(",", ":")).encode()


class OutputTestCase(unittest.TestCase):
    #: ``native.ABI`` and what ``_row_dicts`` prints for every shape. A module already
    #: installed prints the old thing for ever: only another ABI sends it away.
    PINNED = (2, "5a60454b6fca3703")

    def test_a_list_that_reads_differently_has_another_abi(self):
        printed = hashlib.sha256()
        for _name, listed, credits in shapes():
            printed.update(in_python(listed, credits))
        self.assertEqual((native.ABI, printed.hexdigest()[:16]), self.PINNED, "raise ABI, then pin this")


@unittest.skipUnless(ACTIVE, "the compiled module is not installed")
class SameBytesTestCase(unittest.TestCase):
    def test_every_shape_of_a_row(self):
        seen = 0
        for name, listed, credits in shapes():
            with self.subTest(name):
                # Not None: a refusal would make the comparison mean nothing.
                self.assertEqual(native.tracks_json(listed, credits), in_python(listed, credits))
            seen += 1
        self.assertGreater(seen, 700)

    def test_what_it_does_not_know_is_refused_not_guessed(self):
        odd = {
            "a lone surrogate": rows(title="\ud800"),
            "a decimal": rows(gain=__import__("decimal").Decimal("1.5")),
            "not a number": rows(gain=float("nan")),
            "an infinity": rows(gain=float("inf")),
            "a boolean gain": rows(gain=True),
            "a duration as text": rows(duration="200"),
            "a duration past 64 bits": rows(duration=2**70),
            "bytes": rows(title=b"x"),
            "no id": rows(id=None),
            "a narrower row": [rows()[0][:-1]],
            "a wider row": [rows()[0] + (1,)],
            "not a row": [None],
            "a suffix Python lowers": rows(path="/m/a.\u0130"),
        }
        with self.assertLogs("neezer.native", "DEBUG"):
            for name, listed in odd.items():
                with self.subTest(name):
                    self.assertIsNone(native.tracks_json(listed, []))
            self.assertIsNone(native.tracks_json(rows(), [(A, "1", B, None, "Main")]))
            self.assertIsNone(native.tracks_json(rows(), [(A, "1", B)]))

    def test_onsets_refuse_a_state_that_is_not_one(self):
        units, mags = bytes(4 * 513 * 8), bytes(513 * 8)
        self.assertEqual([len(b) for b in native.onsets(bytes(4 * 1024), units, mags)], [8, 8, 8, len(units), len(mags)])
        self.assertEqual([len(b) for b in native.onsets(b"", units, mags)], [0, 0, 0, len(units), len(mags)])
        with self.assertLogs("neezer.native", "DEBUG"):
            for bad in ((b"abc", units, mags), (b"", units[:-8], mags), (b"", units, b""), (None, units, mags)):
                self.assertIsNone(native.onsets(*bad))

    def test_gzip_is_the_same_text_at_the_same_size(self):
        listed = in_python([rows(id=f"{n:032x}", title=f"Titre {n * 7919}")[0] for n in range(2000)], [])
        for data in (b"", b"a", os.urandom(100_000), listed):
            packed = native.gzip(data)
            self.assertEqual(gzip.decompress(packed), data)
        self.assertLess(len(packed), 1.1 * len(gzip.compress(listed, 6)))


class LoadingTestCase(unittest.TestCase):
    def setUp(self):
        # A run with NEEZER_NATIVE=0 tests the loading all the same.
        env = mock.patch.dict(os.environ)
        env.start()
        self.addCleanup(env.stop)
        os.environ.pop("NEEZER_NATIVE", None)

    def load(self, module=None, **env):
        with mock.patch.dict(os.environ, env), mock.patch.dict(sys.modules, {"neezer_native": module}):
            return native._load()

    def test_a_module_of_another_interface_is_refused(self):
        good = dict(ABI=native.ABI, ROW_FIELDS=list(native.ROW_FIELDS), CREDIT_FIELDS=list(native.CREDIT_FIELDS))
        module = types.SimpleNamespace(**good)
        self.assertEqual(self.load(module)[:2], (module, "active"))
        for change in (
            {"ABI": native.ABI + 1},
            {"ROW_FIELDS": good["ROW_FIELDS"][::-1]},
            {"CREDIT_FIELDS": []},
        ):
            self.assertEqual(self.load(types.SimpleNamespace(**{**good, **change}))[:2], (None, "refused"))
        self.assertEqual(self.load(types.SimpleNamespace())[:2], (None, "refused"))

    def test_absent_broken_and_switched_off(self):
        with mock.patch.object(native.importlib, "import_module", side_effect=ModuleNotFoundError):
            self.assertEqual(native._load()[:2], (None, "absent"))
        with mock.patch.object(native.importlib, "import_module", side_effect=ImportError("GLIBC_2.99")):
            # The loader's own words may name a path: in the log, never on the page.
            with self.assertLogs("neezer.native", "WARNING") as said:
                self.assertEqual(native._load(), (None, "refused", "compilé pour un autre système"))
        self.assertIn("GLIBC_2.99", said.output[0])
        self.assertEqual(self.load(types.SimpleNamespace(), NEEZER_NATIVE="0")[:2], (None, "off"))

    def test_the_server_starts_with_it_switched_off(self):
        run = subprocess.run(  # nosec B603 - this interpreter, on a fixed script
            [sys.executable, "-c", "from neezer import native, web; print(native.status()['state'], native.gzip(b'x')[:2])"],
            env={**os.environ, "NEEZER_NATIVE": "0"}, cwd=ROOT, capture_output=True, text=True, timeout=120,
        )
        self.assertEqual(run.stdout.split(None, 1)[0], "off", run.stderr)

    def test_the_columns_are_the_ones_the_list_query_selects(self):
        """A column added, dropped or moved in ``_row_columns`` changes
        ROW_FIELDS, tracks.rs and ABI with it."""
        prefix = {Track: "", Artist: "artist_", Album: "album_"}
        names = []
        for column in webui._row_columns():
            while not hasattr(column, "model"):  # a cast, an `IS NOT NULL`
                column = getattr(column, "node", None) or getattr(column, "lhs", None) or column.args[0]
            names.append(prefix[column.model] + column.name)
        self.assertEqual(tuple(names), native.ROW_FIELDS)

    def test_the_image_is_built_with_the_pinned_rust(self):
        def read(*path):
            with open(os.path.join(ROOT, *path), encoding="utf-8") as f:
                return f.read()

        pinned = re.search(r'channel = "([\d.]+)"', read("server", "native", "rust-toolchain.toml"))[1]
        self.assertIn(f"rust:{pinned}-slim AS nativebuilder", read("Dockerfile"))


class RoutesTestCase(ListsBase):
    """The two lists it serves, asked with it and without it."""

    # The base's own tests run in their own module.
    for _name in [n for n in dir(ListsBase) if n.startswith("test_")]:
        locals()[_name] = None
    del _name

    def setUp(self):
        super().setUp()
        self._login()
        with self.app.app_context():
            Track.update(youtube_id="dQw4w9WgXcQ", bitrate=133).where(Track.id == self.tracks[3].id).execute()
        self.urls = ("/api/me/favorites", f"/api/playlist/{self.big.id}")

    def ask(self, url, module, **headers):
        with mock.patch.object(native, "_module", module), count_statements() as counts:
            rv = self.client.get(url, headers=headers)
        return rv, dict(counts)

    def test_same_answer_same_tag_same_statements(self):
        for url in self.urls:
            for headers in ({}, {"Accept-Encoding": "gzip"}):
                with self.subTest(url, headers=headers):
                    python, asked = self.ask(url, None, **headers)
                    self.assertEqual(python.status_code, 200)
                    self.assertGreater(len(json.loads(self.body(python))["tracks"]), 4)
                    compiled, asked_too = self.ask(url, native._module, **headers)
                    self.assertEqual(self.body(compiled), self.body(python))
                    self.assertEqual(asked_too, asked)
                    for name in ("Content-Type", "ETag", "Cache-Control", "Vary", "Content-Encoding"):
                        self.assertEqual(compiled.headers.get(name), python.headers.get(name))
                    # A copy kept from before an upgrade is still good after it.
                    again, _ = self.ask(url, native._module, **{"If-None-Match": python.headers["ETag"]})
                    self.assertEqual(again.status_code, 304)

    def body(self, rv):
        data = rv.get_data()
        return gzip.decompress(data) if rv.headers.get("Content-Encoding") == "gzip" else data

    def test_a_module_that_fails_costs_nothing_but_time(self):
        def broken(*_args):
            raise ValueError("no")

        module = types.SimpleNamespace(tracks_json=broken, gzip=broken)
        for url in self.urls:
            expected = self.body(self.ask(url, None)[0])
            with mock.patch.object(native, "_told", set()), self.assertLogs("neezer.native", "WARNING"):
                rv, _ = self.ask(url, module, **{"Accept-Encoding": "gzip"})
            self.assertEqual((rv.status_code, self.body(rv)), (200, expected))

    def test_only_the_admin_reads_its_state(self):
        rv = self.client.get("/api/settings")
        self.assertEqual(rv.get_json()["native"], native.status())


del ListsBase

if __name__ == "__main__":
    unittest.main()
