# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""tools/ci_scope.py never leaves out what a change can break."""

import importlib.util
import os
import re
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

spec = importlib.util.spec_from_file_location(
    "ci_scope", os.path.join(ROOT, "tools", "ci_scope.py")
)
ci_scope = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci_scope)

ANDROID = ci_scope.ANDROID


def modules(scope):
    return {m for shard in scope["device"] for m in shard["modules"].split()}


class MobileScopeTestCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.graph = ci_scope.gradle_graph(ROOT)
        cls.device = ci_scope.device_modules(ROOT, cls.graph)

    def scope(self, *files):
        return ci_scope.mobile(list(files))

    def test_everything_is_the_default(self):
        self.assertGreater(len(self.device), 10)
        for files in (
            None,
            ["mobile/rust/crates/nz-core/src/lib.rs"],
            ["mobile/android/gradle/libs.versions.toml"],
            ["mobile/android/settings.gradle.kts"],
            ["mobile/tools/ci-emulator.sh"],
            ["desktop/crates/nz-api/src/lib.rs"],
            ["tools/perf_api.py"],
            [".github/workflows/mobile.yaml"],
            ["a/file/nobody/knows"],
            # One harmless file does not hide the other.
            [
                f"{ANDROID}/feature/home/src/test/A.kt",
                "a/file/nobody/knows",
                f"{ANDROID}/screenshots/home-a.png",
            ],
        ):
            with self.subTest(files=files):
                scope = ci_scope.mobile(files)
                self.assertTrue(scope["rust"])
                self.assertEqual(scope["app"], "all")
                self.assertEqual(modules(scope), self.device)

    def test_a_module_reaches_all_that_is_built_on_it(self):
        # The app holds every module: whatever changes in one, its suite runs.
        for name in self.graph:
            if name in (":testkit", ":baselineprofile"):
                continue
            path = f"{ANDROID}/{name[1:].replace(':', '/')}/src/main/A.kt"
            with self.subTest(module=name):
                scope = self.scope(path)
                self.assertFalse(scope["rust"])
                self.assertIn(":app", modules(scope))
                self.assertLessEqual({name} & self.device, modules(scope))
        self.assertEqual(
            modules(self.scope(f"{ANDROID}/bridge/build.gradle.kts")), self.device
        )
        reached = modules(self.scope(f"{ANDROID}/playback/src/main/A.kt"))
        for name, deps in self.graph.items():
            if ":playback" in deps and name in self.device:
                self.assertIn(name, reached)
        self.assertLess(len(reached), len(self.device))

    def test_no_dependency_escapes_the_reading_of_the_build_files(self):
        for name in self.graph:
            path = f"{ANDROID}/{name[1:].replace(':', '/')}/build.gradle.kts"
            code = re.sub(r"//.*", "", ci_scope.read(ROOT, path))
            with self.subTest(module=name):
                self.assertEqual(
                    len(re.findall(r"\bprojects\.|\bproject\s*\(", code)),
                    len(re.findall(r'\bproject\(\s*"(:[^"]+)"', code)),
                    "a dependency written in a form ci_scope.py does not read",
                )
                self.assertLessEqual(self.graph[name], set(self.graph))

    def test_tests_and_goldens_reach_no_further_than_themselves(self):
        self.assertEqual(
            self.scope(
                f"{ANDROID}/feature/home/src/test/A.kt",
                f"{ANDROID}/screenshots/home-a.png",
                "mobile/README.md",
            ),
            {"rust": False, "app": "all", "device": []},
        )
        only = self.scope(f"{ANDROID}/feature/lan/src/androidTest/A.kt")
        self.assertEqual(modules(only), {":feature:lan"})

    def test_a_prose_change_builds_no_app(self):
        self.assertEqual(self.scope("mobile/README.md")["app"], "none")

    def test_the_server_and_the_web_app_reach_the_suites_that_read_them(self):
        """The core's tests start the real server; Kotlin's read what is shared."""
        only_rust = {"rust": True, "app": "none", "device": []}
        only_jvm = {"rust": False, "app": "jvm", "device": []}
        self.assertEqual(self.scope("neezer/webui/browse.py"), only_rust)
        self.assertEqual(self.scope("webapp/test/wire/contracts/search/type.json"), only_rust)
        self.assertEqual(self.scope("webapp/src/app.css"), only_jvm)
        both = self.scope("neezer/db.py", "webapp/test/data/covers.json")
        self.assertEqual(both, {"rust": True, "app": "jvm", "device": []})
        kotlin = f"{ANDROID}/feature/lan/src/androidTest/A.kt"
        self.assertEqual(self.scope(kotlin, "webapp/src/app.css")["app"], "all")

    def test_the_shards_hold_every_module_once(self):
        cut = ci_scope.shards(self.device)
        names = [m for shard in cut for m in shard["modules"].split()]
        self.assertEqual(sorted(names), sorted(self.device))
        self.assertEqual(len(cut), 2)
        # A weight for a module that is gone is a rename nobody measured.
        self.assertLessEqual(set(ci_scope.DEVICE_SECONDS), self.device)


class DesktopScopeTestCase(unittest.TestCase):
    def scope(self, *files):
        scope = ci_scope.desktop(list(files))
        return scope["rust"], scope["floor"]

    def test_the_server_alone_moves_no_rust_line(self):
        self.assertEqual(
            self.scope("neezer/webui/browse.py", "tools/perf_api.py"), (False, False)
        )
        self.assertEqual(
            self.scope("neezer/webui/browse.py", "desktop/app/src/main.rs"),
            (True, False),
        )

    def test_the_floor_follows_the_engine(self):
        engine = ci_scope.cargo_graph(ROOT)
        self.assertIn(ci_scope.ENGINE, engine)
        for path in (
            "desktop/crates/nz-transcribe/src/lib.rs",
            "desktop/Cargo.lock",
            "desktop/Cargo.toml",
            "desktop/.cargo/config.toml",
            "desktop/tools/check_cpu_floor.sh",
            ".github/workflows/desktop.yaml",
            ".github/actions/cached-apt/action.yml",
            "a/file/nobody/knows",
        ):
            with self.subTest(path=path):
                self.assertEqual(self.scope(path), (True, True))
        self.assertEqual(self.scope("webapp/rhythm/src/lib.rs"), (True, False))
        self.assertEqual(ci_scope.desktop(None), {"rust": True, "floor": True})


class WebappScopeTestCase(unittest.TestCase):
    def test_the_server_alone_runs_the_benches_it_can_break(self):
        everything = {"spa": True, "benches": ["screens", "audio"]}
        server = {"spa": False, "benches": ["server"]}
        self.assertEqual(ci_scope.webapp(["neezer/db.py", "deezerpy/api.py"]), server)
        for files in (
            None,
            ["neezer/db.py", "webapp/src/App.svelte"],
            [ci_scope.SPA_READS],
            ["tools/perf_api.py"],
        ):
            with self.subTest(files=files):
                self.assertEqual(ci_scope.webapp(files), everything)
        with mock.patch.dict(os.environ, GITHUB_EVENT_NAME="schedule"):
            self.assertEqual(ci_scope.webapp(None), {"spa": False, "benches": ["weekly"]})


class WatchedFilesTestCase(unittest.TestCase):
    def test_only_the_workflows_own_paths_count(self):
        files = [
            "webapp/src/App.svelte",
            "mobile/android/gradle.properties",
            "desktop/crates/nz-api/src/lib.rs",
            "tests/test_webui.py",
            "docs/agents/mobile.md",
            "tools/perf_api.py",
            ".github/actions/cached-apt/action.yml",
        ]
        self.assertEqual(
            ci_scope.watched(files, "mobile"), [files[1], files[2], files[5], files[6]]
        )
        self.assertEqual(
            ci_scope.watched(files, "desktop"), [files[2], files[5], files[6]]
        )


class ChangedFilesTestCase(unittest.TestCase):
    def git(self, *args):
        subprocess.run(
            ["git", "-c", "user.name=t", "-c", "user.email=t@t", *args],
            cwd=self.repo,
            check=True,
            capture_output=True,
        )

    def test_a_move_counts_at_both_ends_and_no_diff_is_everything(self):
        with tempfile.TemporaryDirectory() as self.repo:
            self.git("init", "-q")
            with open(os.path.join(self.repo, "old"), "w") as f:
                f.write("the same words\n" * 20)
            self.git("add", ".")
            self.git("commit", "-qm", "a")
            # No parent: git fails, and nobody knows what changed.
            self.assertIsNone(ci_scope.changed("pull_request", self.repo))
            self.git("mv", "old", "new é")
            self.git("commit", "-qm", "b")
            self.assertEqual(
                sorted(ci_scope.changed("pull_request", self.repo)), ["new é", "old"]
            )
            for event in ("push", "schedule", "workflow_dispatch"):
                self.assertIsNone(ci_scope.changed(event, self.repo))


if __name__ == "__main__":
    unittest.main()
