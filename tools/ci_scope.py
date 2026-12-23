#!/usr/bin/env python3
# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What a pull request can break: the jobs and modules its files reach.

    python3 tools/ci_scope.py mobile|desktop|webapp       the scope of HEAD^1..HEAD
    python3 tools/ci_scope.py mobile --files a b c       of these files

Prints `key=value` lines, and appends them to $GITHUB_OUTPUT on a runner.

THE DEFAULT IS EVERYTHING. The whole suite runs on master, on a tag, at night
and by hand, and on a pull request as soon as ONE changed file is not known to
be harmless: a rule below only ever says « this file cannot reach that job »,
and says why. A file outside the workflow's own `paths` is not one of them: alone,
it would not even start the workflow. The module and crate graphs are read from
the build files, so a new dependency widens the scope by itself.
"""

import argparse
import json
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ANDROID = "mobile/android"

# Seconds of each module's suite on the emulator (run 51166333699), to cut the
# modules in two shards that end together. A module that is not here counts as
# DEVICE_DEFAULT; a wrong weight costs time, never a test.
DEVICE_SECONDS = {
    ":app": 61,
    ":car": 31,
    ":designsystem": 12,
    ":feature:audiofx": 16,
    ":feature:entity": 24,
    ":feature:lan": 110,
    ":feature:library": 49,
    ":feature:nowplaying": 41,
    ":feature:offline": 22,
    ":feature:party": 11,
    ":feature:podcasts": 19,
    ":feature:trackactions": 19,
    ":feature:viz": 17,
    ":playback": 68,
}
DEVICE_DEFAULT = 25
# Under this much of suites, a second emulator (4 min of set-up, boot and
# build) costs more than it saves.
ONE_SHARD_SECONDS = 150


def read(root, path):
    with open(os.path.join(root, path), encoding="utf-8") as f:
        return f.read()


def watched(files, workflow, root=ROOT):
    """The files that the workflow's `pull_request: paths:` names."""
    text = read(root, f".github/workflows/{workflow}.yaml")
    block = re.search(r"^  pull_request:\n    paths:\n((?:      .*\n)+)", text, re.M)
    globs = [
        re.escape(line.strip()[2:].strip("\"'"))
        .replace(r"\*\*/", "(?:.*/)?")
        .replace(r"\*\*", ".*")
        .replace(r"\*", "[^/]*")
        for line in block[1].splitlines()
        if line.strip().startswith("- ")
    ]
    return [f for f in files if any(re.fullmatch(g, f) for g in globs)]


def dependents(graph, name):
    """`name` and everything that reaches it in {node: its dependencies}."""
    found = {name}
    while True:
        more = {n for n, deps in graph.items() if deps & found} - found
        if not more:
            return found
        found |= more


def gradle_graph(root):
    """{":feature:home": {":designsystem", …}} for every module of the app."""
    settings = read(root, f"{ANDROID}/settings.gradle.kts")
    graph = {}
    for name in re.findall(r'^include\("(:[^"]+)"\)', settings, re.M):
        script = read(root, f"{ANDROID}/{name[1:].replace(':', '/')}/build.gradle.kts")
        code = re.sub(r"//.*", "", script)
        graph[name] = set(re.findall(r'project\(\s*"(:[^"]+)"', code))
    return graph


def device_modules(root, graph):
    return {
        name
        for name in graph
        if os.path.isdir(
            os.path.join(root, ANDROID, name[1:].replace(":", "/"), "src/androidTest")
        )
    }


def module_of(path, graph):
    """The Gradle module that holds `path`, or None."""
    parts = path[len(ANDROID) + 1 :].split("/")
    for depth in (2, 1):
        name = ":" + ":".join(parts[:depth])
        if name in graph and len(parts) > depth:
            return name, "/".join(parts[depth:])
    return None, ""


def shards(modules):
    """The modules as one or two emulators' lists, the longest first."""
    weight = lambda m: DEVICE_SECONDS.get(m, DEVICE_DEFAULT)
    count = 2 if sum(map(weight, modules)) > ONE_SHARD_SECONDS else 1
    bins = [[] for _ in range(count)]
    for module in sorted(modules, key=lambda m: (-weight(m), m)):
        min(bins, key=lambda b: sum(map(weight, b))).append(module)
    return [
        {"name": f"{i}/{count}", "modules": " ".join(sorted(b))}
        for i, b in enumerate(bins, 1)
        if b
    ]


# What the phone's two suites read of the rest of the repository. The Rust one
# starts the real server and holds the web app's recorded requests; the Kotlin
# one reads what both apps share: the tokens, the fonts, the vectors.
PHONE_RUST = ("neezer/", "deezerpy/", "webapp/test/wire/", "tools/wirelog.py")
PHONE_KOTLIN = (
    "webapp/src/app.css",
    "webapp/src/components/TranscriptPanel.svelte",
    "webapp/test/data/",
    "android/app/src/main/res/font/",
)


def mobile(files, root=ROOT):
    """`rust`: the Rust job; `app`: "all", "jvm" (its suite alone) or "none";
    `device`: the shards of instrumented suites."""
    graph = gradle_graph(root)
    device = device_modules(root, graph)
    rust, reached = files is None, set(device) if files is None else set()
    app = "all" if files is None else "none"
    for path in files or []:
        if path.startswith(PHONE_RUST):
            rust = True
            continue
        if path.startswith(PHONE_KOTLIN):
            app = "jvm" if app == "none" else app
            continue
        name, inside = (
            module_of(path, graph) if path.startswith(ANDROID + "/") else (None, "")
        )
        if path.startswith("mobile/") and path.endswith(".md"):
            continue  # prose: nothing builds it
        app = "all"
        if path.startswith(f"{ANDROID}/screenshots/"):
            continue  # the goldens of the JVM suites, which always run
        if name is None:
            rust, reached = True, set(device)  # Rust, a tool, a workflow, unknown
            break
        # No crate of the Rust workspace reads a module of the app.
        if inside.startswith("src/test/"):
            continue  # JVM tests only
        if inside.startswith("src/androidTest/"):
            reached |= {name}
        else:
            reached |= dependents(graph, name)
    return {"rust": rust, "app": app, "device": shards(reached & device)}


def cargo_graph(root):
    """{crate directory: the crate directories it depends on} for desktop/."""
    graph = {}
    for base, dirs, names in os.walk(os.path.join(root, "desktop")):
        dirs[:] = [d for d in dirs if d not in ("target", "node_modules", ".git")]
        if "Cargo.toml" not in names:
            continue
        here = os.path.relpath(base, root)
        text = re.sub(r"^\s*#.*", "", read(root, f"{here}/Cargo.toml"), flags=re.M)
        if "[package]" in text:
            graph[here] = {
                os.path.normpath(os.path.join(here, p))
                for p in re.findall(r'\bpath\s*=\s*"([^"]+)"', text)
            }
    return graph


ENGINE = "desktop/crates/nz-transcribe"
# What the Python server is to the desktop: something its tests start.
SERVER = ("neezer/", "tools/perf_api.py")


def desktop(files, root=ROOT):
    """`rust`: fmt and clippy; `floor`: the engine children on old CPUs."""
    graph = cargo_graph(root)
    engine, todo = set(), [ENGINE]
    while todo:
        crate = todo.pop()
        if crate not in engine:
            engine.add(crate)
            todo += graph.get(crate, ())
    crates = set(graph).union(*graph.values())
    rust = floor = files is None
    for path in files or []:
        if path.startswith(SERVER) or path.endswith(".md"):
            continue
        rust = True
        crate = max(
            (c for c in crates if path.startswith(c + "/")), key=len, default=None
        )
        # The floor builds the transcription engine alone: a crate the engine
        # does not depend on is not in it. The lock file, `.cargo` and the
        # tools belong to no crate, so they count.
        floor |= crate is None or crate in engine
    return {"rust": rust, "floor": floor}


SPA_READS = "neezer/deezer/analysis.py"


def webapp(files, root=ROOT):
    """`spa`: what only the SPA can break; `benches`: test/benches.mjs's groups.

    A change to the Python server alone reaches the page through its answers:
    the benches marked `server` play, search and count against the real one.
    viz.test.mjs opens the one file of it that the SPA's own suite reads."""
    server = lambda f: f.startswith(("neezer/", "deezerpy/")) and f != SPA_READS
    if os.environ.get("GITHUB_EVENT_NAME") == "schedule":
        return {"spa": False, "benches": ["weekly"]}
    spa = files is None or not all(map(server, files))
    return {"spa": spa, "benches": ["screens", "audio"] if spa else ["server"]}


WORKFLOWS = {"mobile": mobile, "desktop": desktop, "webapp": webapp}


def changed(event, root=ROOT):
    """The files of a pull request, None (= everything) for anything else.

    The merge commit's first parent is the base: `fetch-depth: 2` is enough.
    `--no-renames`: a file that moved is also a file its old place lost."""
    if event != "pull_request":
        return None
    git = ["git", "-C", root, "diff", "--name-only", "--no-renames", "-z"]
    done = subprocess.run([*git, "HEAD^1", "HEAD"], capture_output=True, text=True)
    files = [f for f in done.stdout.split("\0") if f]
    if done.returncode or not files:
        print(f"no diff, so everything runs: {done.stderr.strip()}", file=sys.stderr)
        return None
    return files


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("workflow", choices=WORKFLOWS)
    parser.add_argument("--files", nargs="+")
    args = parser.parse_args(argv)
    files = args.files or changed(os.environ.get("GITHUB_EVENT_NAME", "pull_request"))
    if files:
        # Started, and by none of these files? Then nobody knows by what.
        files = watched(files, args.workflow) or None
    scope = WORKFLOWS[args.workflow](files)
    lines = [f"{key}={json.dumps(value)}" for key, value in scope.items()]
    print("\n".join(lines))
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
            out.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
