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


class OpenSettingsTestCase(unittest.TestCase):
    """The nightly `settings` scenario failed « Réglages » introuvable on every
    run while the crawler reached that page: on a freshly restarted app the old
    loop pressed BACK on a home still painting (leaving the app) and judged a
    tap by the very next dump. These are the dumps it saw, in order."""

    @staticmethod
    def word(text, clickable=True):
        node = mock.Mock(visible=True, clickable=clickable)
        return mock.Mock(word=text, n=node)

    def dump(self, *words, ok=True, settings=False):
        wraps = [self.word(w) for w in words]
        if settings:
            wraps.append(self.word("Chercher un réglage…", clickable=True))
        return mock.Mock(ok=ok, app_wraps=wraps, name="x", texts=[], textual=9)

    def run_open(self, dumps):
        explore = load()
        walker = mock.Mock()
        walker.dump.side_effect = list(dumps) + [dumps[-1]] * 40
        walker.settle.side_effect = lambda dump: dump
        walker.tap_point.return_value = (1, 1)
        with mock.patch.object(explore.time, "sleep"):
            return explore.open_settings(walker), walker

    def test_a_shell_still_painting_is_waited_for_not_backed_out_of(self):
        launcher = self.dump(ok=True)  # no node of the app
        painting = self.dump("Accueil")  # the tab bar is not drawn yet
        shell = self.dump("Accueil", "Réglages")
        late = self.dump("Accueil", "Réglages")  # the tap has not landed yet
        page = self.dump(settings=True)
        opened, walker = self.run_open([launcher, painting, shell, late, late, page])
        self.assertTrue(opened)
        walker.start_app.assert_called_once()  # the launcher: back into the app
        walker.adb.tap.assert_called_once()  # one tap, given the time to land

    def test_the_full_screen_player_is_left_with_back(self):
        player = self.dump("Ouvrir la file", "Pause")
        shell = self.dump("Accueil", "Réglages")
        page = self.dump(settings=True)
        opened, walker = self.run_open([player, shell, page])
        self.assertTrue(opened)
        walker.adb.key.assert_called_once_with("BACK")


class StartAppTestCase(unittest.TestCase):
    """Run 50680349210: after the walker's force-stop killed a playback, the app
    opened the system's battery-exemption screen over its own start; every dump
    read no name of the app and the `settings` scenario FAILed « Réglages »
    introuvable (hors de l'application). A person declines it and goes on."""

    def walker_with(self, dumps):
        explore = load()
        adb = mock.Mock()
        adb.launcher.return_value = "fr.neezer.mobile/.app.MainActivity"
        walker = explore.Walker.__new__(explore.Walker)
        walker.adb = adb
        walker.tree = walker.tree_screen = None
        walker.dialogs = []
        walker.dump = mock.Mock(side_effect=list(dumps) + [dumps[-1]] * 40)
        return walker

    @staticmethod
    def screen(textual, foreign=()):
        return mock.Mock(ok=True, textual=textual, foreign=tuple(foreign))

    def test_the_battery_exemption_over_the_start_is_declined(self):
        dialog = self.screen(0, ["com.android.settings"])
        home = self.screen(9)
        walker = self.walker_with([dialog, dialog, home])
        self.assertTrue(walker.start_app())
        walker.adb.key.assert_called_with("BACK")
        self.assertEqual(walker.dialogs[0], "com.android.settings")

    def test_another_app_is_not_backed_out_of(self):
        other = self.screen(0, ["com.example.maps"])
        walker = self.walker_with([other])
        self.assertFalse(walker.start_app())
        walker.adb.key.assert_not_called()

    def test_a_dialog_that_stays_is_answered_twice_at_most(self):
        dialog = self.screen(0, ["com.android.settings"])
        walker = self.walker_with([dialog])
        self.assertFalse(walker.start_app())
        self.assertEqual(walker.adb.key.call_count, 2)


class RoutesGuardTestCase(unittest.TestCase):
    """`expected-routes.txt` against `NavGraph.kt` (plan §9.9), in the suite CI
    runs: the guard existed only as a command nobody ran, and `Podcasts` stayed
    declared for weeks after #489 turned it into a tab without a route — the
    walker's own `--self-test` exited 2 the whole time."""

    def test_every_route_is_declared_and_every_declared_route_exists(self):
        explore = load()
        found, declared = explore.check_routes(quiet=True)
        self.assertEqual(found, declared)

    def test_the_self_test_passes(self):
        self.assertEqual(load().self_test(), 0)


class SeverityTestCase(unittest.TestCase):
    """Run 50680349210's false `bloquant`s: the page title « Lecture & son »
    (a text, no click of its own) read as the play button's verb."""

    def severity(self, name, label):
        explore = load()
        walker = explore.Walker.__new__(explore.Walker)
        walker.rows = []
        walker.screens = []
        screen = mock.Mock(hash="h", elements=0)
        screen.name = "Lecture & son"
        row = walker.row(screen, "sig", name, "nothing", "d", 10, None, None, label)
        return row["severity"]

    def test_a_title_that_starts_like_a_verb_is_minor(self):
        self.assertEqual(self.severity("Lecture & son", "node « Lecture & son »"), "mineur")

    def test_a_verb_named_control_that_does_nothing_still_blocks(self):
        self.assertEqual(self.severity("Lecture", "button « Lecture »"), "bloquant")
