# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""``mobile/tools/rust-tests.py`` runs what ``cargo test`` runs, and says so.

A fake ``cargo`` names three binaries and a doc-test run: what is held is that
each runs once, that a red one does not stop the others, and that the verdict
is red whichever of them is.
"""

import json
import os
import subprocess
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RUNNER = os.path.join(ROOT, "mobile", "tools", "rust-tests.py")

CARGO = """#!/bin/sh
case "$*" in
  *--no-run*) cat "$FAKE/messages" ;;
  *--doc*) echo doc >> "$FAKE/ran"; exit "${DOC_CODE:-0}" ;;
esac
"""


class RustRunnerTestCase(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.dir = folder.name
        self._script("cargo", CARGO)

    def _script(self, name, text):
        path = os.path.join(self.dir, name)
        with open(path, "w") as f:
            f.write(text)
        os.chmod(path, 0o755)
        return path

    def _run(self, codes, **env):
        lines = ["   Compiling nothing", '{"reason":"build-script-executed"}']
        for (name, kind), code in codes.items():
            path = self._script(name, f'#!/bin/sh\necho {name} >> "$FAKE/ran"\nexit {code}\n')
            lines.append(json.dumps({
                "reason": "compiler-artifact",
                "executable": path,
                "profile": {"test": True},
                "manifest_path": os.path.join(self.dir, "Cargo.toml"),
                "target": {"name": name, "kind": [kind]},
            }))
        with open(os.path.join(self.dir, "messages"), "w") as f:
            f.write("\n".join(lines) + "\n")
        done = subprocess.run(
            [sys.executable, RUNNER],
            env={**os.environ, "FAKE": self.dir,
                 "PATH": self.dir + os.pathsep + os.environ["PATH"], **env},
            capture_output=True, text=True, check=False,
        )
        with open(os.path.join(self.dir, "ran")) as f:
            return done, f.read().split()

    def test_every_binary_runs_once_and_the_callback_last(self):
        done, ran = self._run({
            ("callback", "test"): 0, ("nz_core", "lib"): 0, ("wire_x", "test"): 0,
        })
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        self.assertEqual(sorted(ran), ["callback", "doc", "nz_core", "wire_x"])
        self.assertEqual(ran[-2:], ["callback", "doc"])

    def test_a_red_binary_is_named_and_stops_nothing(self):
        done, ran = self._run({
            ("nz_core", "lib"): 101, ("wire_x", "test"): 0, ("callback", "test"): 0,
        })
        self.assertEqual(done.returncode, 1)
        self.assertIn("FAILED: nz_core", done.stdout)
        self.assertEqual(sorted(ran), ["callback", "doc", "nz_core", "wire_x"])

    def test_a_red_doc_test_is_red(self):
        done, _ran = self._run({("nz_core", "lib"): 0}, DOC_CODE="101")
        self.assertEqual(done.returncode, 1)
        self.assertIn("doc-tests", done.stdout)


if __name__ == "__main__":
    unittest.main()
