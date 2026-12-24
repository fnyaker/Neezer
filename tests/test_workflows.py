"""The CI steps themselves: red when what they run is, and run when it changes."""

import ast
import importlib.util
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"

spec = importlib.util.spec_from_file_location("ci_scope", ROOT / "tools" / "ci_scope.py")
ci_scope = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci_scope)

SHELL = "defaults:\n{0}  run:\n{0}    shell: bash\n"


def bare_defaults(text):
    """The levels of a workflow whose ``run`` steps have no ``pipefail``.

    GitHub's default shell is ``bash -e``; only ``shell: bash``, by its name, adds
    ``-o pipefail``, without which ``x | tee log`` is green whatever ``x`` did. And
    a job's ``defaults`` replace the workflow's instead of joining them."""
    bare = [] if f"\n{SHELL.format('')}" in text else ["the workflow"]
    at = [m.start() + 1 for m in re.finditer(r"\n    defaults:\n", text)]
    return bare + [
        f"the job of line {text.count(chr(10), 0, i) + 1}"
        for i in at
        if not text[i:].startswith("    " + SHELL.format("    "))
    ]


def tracked():
    done = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, capture_output=True, text=True)
    return set(filter(None, done.stdout.split("\0")))


def python_paths(text):
    """The paths a module builds from constants: ``join(X, "a", "b")``, ``X / "a" / "b"``."""
    for node in ast.walk(ast.parse(text)):
        parts = []
        if isinstance(node, ast.Call) and getattr(node.func, "attr", "") == "join":
            parts = node.args
        while isinstance(node, ast.BinOp) and isinstance(node.op, ast.Div):
            parts, node = [node.right, *parts], node.left
        names = [p.value for p in parts if isinstance(p, ast.Constant) and isinstance(p.value, str)]
        if names:
            yield "/".join(names)


class ShellTestCase(unittest.TestCase):
    def test_every_run_step_fails_with_the_left_of_its_pipe(self):
        """The old Android app's tests did not compile for two weeks: CI was green."""
        for path in sorted(WORKFLOWS.glob("*.yaml")):
            with self.subTest(path.name):
                text = path.read_text(encoding="utf-8")
                self.assertEqual(bare_defaults(text), [])
                self.assertNotRegex(text, r"shell: (?!bash\n)|\+o pipefail")
        self.assertEqual(bare_defaults("on: x\njobs:\n"), ["the workflow"])
        self.assertEqual(
            bare_defaults(f"on: x\n{SHELL.format('')}\njobs:\n  a:\n    defaults:\n      run:\n"),
            ["the job of line 8"],
        )

    def test_only_what_judges_nothing_may_fail_unseen(self):
        """``continue-on-error`` outside security.yaml: named here, or not there."""
        allowed = {
            ("tests.yaml", "Upload coverage"),
            ("desktop.yaml", "Why a test died (kernel log, memory pressure)"),
        }
        found = set()
        for path in WORKFLOWS.glob("*.yaml"):
            text = path.read_text(encoding="utf-8")
            if path.name != "security.yaml":
                for step in re.split(r"(?m)^ {6}- ", text)[1:]:
                    if re.search(r"(?m)^\s+continue-on-error: true", step):
                        found.add((path.name, step.splitlines()[0].removeprefix("name: ")))
                self.assertNotRegex(text, r"(?m)^    continue-on-error:")
        self.assertEqual(found, allowed)

    def test_no_script_asks_a_pipe_whether_a_text_is_there(self):
        """``dump | grep -q x`` under ``pipefail``: grep leaves at the first match, the
        writer dies of the closed pipe, and « found » reads « absent ». A check that a
        text is NOT there is then green when it is (200 times of 200, 4 000 lines)."""
        found = []
        for name in sorted(tracked()):
            if not name.endswith((".sh", ".yaml", ".yml")):
                continue
            path = ROOT / name
            text = path.read_text(encoding="utf-8") if path.is_file() else ""
            if "pipefail" not in text and "shell: bash" not in text and name != "mobile/tools/ui.sh":
                continue
            for number, line in enumerate(text.splitlines(), 1):
                code = "" if line.lstrip().startswith("#") else line
                if re.search(r"(?<!\|)\|\s*grep -[a-zA-Z]*q", code):
                    found.append(f"{name}:{number}: {line.strip()}")
        # One word, written at once by its own process.
        found = [f for f in found if "deno eval" not in f]
        self.assertEqual(found, [], "read the text whole first: grep -q … <<<\"$(…)\"")


class SlowMirrorTestCase(unittest.TestCase):
    """The packages' own script, with a mirror that answers and never ends."""

    def test_a_mirror_that_crawls_is_left_for_ubuntus_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = pathlib.Path(tmp)
            mirrors = home / "etc" / "apt-mirrors.txt"
            mirrors.parent.mkdir()
            mirrors.write_text("http://azure.archive.ubuntu.com/ubuntu/\tpriority:1\n")
            calls = home / "calls"
            tools = home / "bin"
            tools.mkdir()
            for name, body in {
                "sudo": 'exec "$@"',
                "apt-get": f'echo "$@" >> {calls}\n'
                f'case "$*" in *download-only*) grep -q azure {mirrors} && exec sleep 600 ;; esac\nexit 0',
            }.items():
                (tools / name).write_text(f"#!/bin/sh\n{body}\n")
                (tools / name).chmod(0o755)
            env = dict(os.environ, PATH=f"{tools}:{os.environ['PATH']}", APT_ROOT=str(mirrors.parent),
                       APT_PACKAGES="cmake clang", APT_SLOW_AFTER="1")
            script = pathlib.Path(__file__).parents[1] / ".github/actions/cached-apt/apt-install.sh"
            ran = subprocess.run([str(script), str(home / "cache")], env=env, capture_output=True, text=True)
            self.assertEqual(ran.returncode, 0, ran.stderr)
            self.assertNotIn("azure", mirrors.read_text())
            asked = calls.read_text().splitlines()
            self.assertEqual(len(asked), 3, asked)  # the crawl, the indexes, the install
            self.assertIn("--download-only", asked[0])
            self.assertEqual(asked[1], "update")
            self.assertTrue(asked[2].endswith("install -y --no-install-recommends cmake clang"), asked[2])


class EveryTestRunsTestCase(unittest.TestCase):
    def test_every_browser_bench_is_run_or_says_why_not(self):
        """35 were in no list, and several of them red with nobody to know."""
        text = (ROOT / "webapp/test/benches.mjs").read_text(encoding="utf-8")
        lists = re.search(r"(?ms)^const BENCHES = \{(.*?)^\};.*?ELSEWHERE = \{(.*?)^\};", text)
        listed, elsewhere = (re.findall(r"(?m)^  (\w+): ", part) for part in lists.groups())
        there = [p.parent.name for p in (ROOT / "webapp/test").glob("*/run.mjs")]
        self.assertEqual(sorted(listed + elsewhere), sorted(there))

    def test_every_crate_with_tests_is_tested(self):
        """The four crates behind the .wasm files had 36 tests that nothing ran."""
        runs = {}
        for name in ("webapp", "android", "desktop", "mobile", "tests"):
            text = (WORKFLOWS / f"{name}.yaml").read_text(encoding="utf-8")
            runs[name] = text
        loop = re.search(r"for crate in ([\w ]+); do\n\s+cargo test", runs["webapp"]).group(1).split()
        tested = {f"webapp/{crate}" for crate in loop} | {"android/nscore", "server/native"}
        self.assertRegex(runs["android"], r"cargo test")
        self.assertRegex(runs["tests"], r"cd server/native [^)]*cargo test")
        self.assertRegex(runs["desktop"], r"cargo (test|nextest run) .*--workspace")
        self.assertIn("mobile/tools/rust-tests.py", runs["mobile"])
        for manifest in ROOT.glob("*/*/Cargo.toml"):
            crate = manifest.parent.relative_to(ROOT).as_posix()
            if "[package]" not in manifest.read_text() or crate.startswith(("desktop/", "mobile/")):
                continue
            if any("#[test]" in f.read_text() for f in (manifest.parent / "src").rglob("*.rs")):
                self.assertIn(crate, tested)


class PathsTestCase(unittest.TestCase):
    """A file that a suite reads starts the workflow that runs the suite."""

    #: workflow: (the sources that read, the paths they read without a literal)
    SUITES = {
        "tests": (r"tests/.*\.py|docker/transcribe/test_worker\.py", ()),
        "webapp": (r"webapp/test/.*\.m?js|webapp/src/.*\.(js|svelte)", ()),
        "mobile": (
            r"mobile/rust/.*\.rs|mobile/android/.*/src/(test|androidTest)/.*\.kt",
            ("neezer/web.py", "webapp/test/wire/contracts/search/type.json"),
        ),
        "desktop": (r"desktop/.*\.rs", ("neezer/webui/__init__.py",)),
    }
    #: Paths a test only NAMES, never opens.
    NAMES = {"tests/test_ci_scope.py", "tests/test_workflows.py"}
    #: Run by the first job of the three workflows whose files it reads.
    CLIENTS = "tests/test_client_names.py"

    @classmethod
    def setUpClass(cls):
        cls.files = tracked()
        if not cls.files:
            raise unittest.SkipTest("not a git checkout")

    def read_by(self, sources):
        """{a file of the repository: a source that holds its path}"""
        found = {}
        for name in sorted(self.files):
            path = ROOT / name
            if name in self.NAMES | {self.CLIENTS} or not re.fullmatch(sources, name) or not path.is_file():
                continue
            text = path.read_text(encoding="utf-8")
            text = re.sub(r"(?m)^\s*(//|#|\*).*", "", text)
            literals = set(re.findall(r"""["'`]((?:[\w.@-]+/)+[\w.@-]+)["'`]""", text))
            if name.endswith(".py"):
                literals.update(python_paths(path.read_text(encoding="utf-8")))
            for literal in literals:
                for base in (ROOT, path.parent):
                    try:
                        seen = (base / literal).resolve().relative_to(ROOT).as_posix()
                    except ValueError:
                        continue
                    if seen in self.files:
                        found.setdefault(seen, name)
        return found

    def test_what_a_suite_reads_starts_it(self):
        for workflow, (sources, also) in self.SUITES.items():
            read = {**self.read_by(sources), **dict.fromkeys(also, "its server")}
            with self.subTest(workflow):
                self.assertGreater(len(read), 5)
                deaf = set(read) - set(ci_scope.watched(read, workflow))
                self.assertEqual({f: read[f] for f in deaf}, {})

    def test_the_clients_names_are_read_where_they_change(self):
        for name in ("webapp", "mobile", "desktop"):
            text = (WORKFLOWS / f"{name}.yaml").read_text(encoding="utf-8")
            self.assertIn("python3 tests/test_client_names.py", text, name)

    def test_a_crate_starts_every_workspace_that_builds_it(self):
        for workflow, top in (("mobile", "mobile/rust"), ("desktop", "desktop")):
            seen, todo = set(), [f for f in self.files if re.fullmatch(top + r"/(.*/)?Cargo\.toml", f)]
            while todo:
                manifest = todo.pop()
                if manifest in seen or manifest not in self.files:
                    continue
                seen.add(manifest)
                text = re.sub(r"(?m)^\s*#.*", "", (ROOT / manifest).read_text(encoding="utf-8"))
                for path in re.findall(r'\bpath\s*=\s*"([^"]+)"', text):
                    there = (ROOT / manifest).parent.joinpath(path, "Cargo.toml").resolve()
                    todo.append(there.relative_to(ROOT).as_posix())
            sources = [m.replace("Cargo.toml", "src/lib.rs") for m in seen]
            with self.subTest(workflow):
                self.assertGreater(len(seen), 12)
                self.assertEqual(sorted(set(sources) - set(ci_scope.watched(sources, workflow))), [])

    def test_a_push_and_a_pull_request_are_started_by_the_same_files(self):
        for path in sorted(WORKFLOWS.glob("*.yaml")):
            text = path.read_text(encoding="utf-8")
            blocks = re.findall(r"(?m)^    paths:\n((?:      .*\n|\n)+)", text)
            lists = {tuple(re.findall(r"(?m)^      - (.+)$", block)) for block in blocks}
            with self.subTest(path.name):
                self.assertLessEqual(len(lists), 1)


if __name__ == "__main__":
    unittest.main()
