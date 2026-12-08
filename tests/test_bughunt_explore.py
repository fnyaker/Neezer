# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""mobile/tools/bughunt/explore.py: a failing scenario must fail the run.

The nightly `bughunt.yaml` native job only sees the exit code of explore.sh,
which only sees explore.py's: a scenario whose verdict is FAIL (the burst that
is designed to reproduce a crash) used to exit 0 and leave the job green.
"""

import importlib.util
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

EXPLORE = (
    Path(__file__).resolve().parent.parent / "mobile" / "tools" / "bughunt" / "explore.py"
)


def load():
    spec = importlib.util.spec_from_file_location("bughunt_explore", EXPLORE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ScenarioExitCodeTestCase(unittest.TestCase):
    def run_scenario(self, verdict):
        explore = load()
        fake_adb = mock.Mock()
        fake_adb.device_description.return_value = {
            "model": "x", "sdk": "35", "density": "420"}
        result = {"name": "n", "verdict": verdict, "numbers": "", "evidence": ""}
        with tempfile.TemporaryDirectory() as out, \
                mock.patch.object(explore, "Adb", return_value=fake_adb), \
                mock.patch.object(explore, "Walker"), \
                mock.patch.object(explore, "load_precheck"), \
                mock.patch.object(explore, "scenario_burst", return_value=result), \
                mock.patch.object(explore, "read_routes", return_value=([], [])), \
                mock.patch.dict(os.environ, {"NEEZER_HEAD_SHA": "abc"}):
            return explore.main(
                ["--serial", "emulator-1", "--out", out, "--scenario", "burst"])

    def test_a_failing_scenario_exits_non_zero(self):
        self.assertEqual(self.run_scenario("FAIL"), 1)

    def test_a_passing_scenario_exits_zero(self):
        self.assertEqual(self.run_scenario("PASS"), 0)


class NewRunTestCase(unittest.TestCase):
    def test_a_reused_out_dir_does_not_keep_the_old_head(self):
        explore = load()
        with tempfile.TemporaryDirectory() as out:
            out = Path(out)
            first = explore.new_run(out, "aaa")
            first["scenarios"] = {"burst": {"verdict": "PASS"}}
            explore.save_run(first, out)
            same = explore.new_run(out, "aaa")
            self.assertEqual(same["head"], "aaa")
            self.assertIn("burst", same["scenarios"])  # chained calls accumulate
            other = explore.new_run(out, "bbb")
            self.assertEqual(other["head"], "bbb")
            self.assertEqual(other["scenarios"], {})


if __name__ == "__main__":
    unittest.main()
