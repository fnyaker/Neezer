#!/usr/bin/env python3
"""`cargo test --workspace --locked` for `mobile/rust`, its binaries side by side.

`cargo test` runs one binary after the other: 735 s of them on CI (2026-12-22),
where the core's unit tests (250 s) and the real-server binaries (480 s) mostly
WAIT, for a timer of the player or for a bench server. Here the unit tests have
a lane, the real-server binaries two, and the audio callback tests, which
measure a deadline, run alone at the end.

NOTHING CAN GO MISSING: the list is cargo's own (`--no-run
--message-format=json`, every artifact of the test profile), every binary runs
whatever another one did, and the doc-tests follow. Each keeps its own test
threads: with 12 instead of 4 the core's audio tests miss their deadlines.

    mobile/tools/rust-tests.py [--lanes 2]     # 1 = the unit lane, plus one
"""

import argparse
import json
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

WORKSPACE = Path(__file__).resolve().parents[1] / "rust"

#: Alone, last: these measure the audio callback's deadline.
ALONE = {"nz_droid_audio", "callback", "droid-probe"}
#: Longest first, so that no lane ends on the longest one. Only an ORDER: a
#: binary that is not named here still runs, after these.
LONGEST = ["wire_playlists", "wire_trackactions", "wire_library", "wire_podcasts",
           "wire_party", "wire_playback", "wire_genres", "real_head"]


def binaries(lines):
    """The test binaries cargo built: ``(name, kind, executable, package dir)``."""
    found = []
    for line in lines:
        if not line.startswith("{"):
            continue
        message = json.loads(line)
        if message.get("reason") != "compiler-artifact" or not message.get("executable"):
            continue
        if not message["profile"]["test"]:
            continue
        target = message["target"]
        found.append((target["name"], target["kind"][0], message["executable"],
                      os.path.dirname(message["manifest_path"])))
    return found


def plan(found):
    """``(unit, server, alone)``: who runs beside whom."""
    alone = [b for b in found if b[0] in ALONE]
    rest = [b for b in found if b[0] not in ALONE]
    unit = [b for b in rest if b[1] != "test"]
    server = [b for b in rest if b[1] == "test"]
    server.sort(key=lambda b: LONGEST.index(b[0]) if b[0] in LONGEST else len(LONGEST))
    return unit, server, alone


class Runner:
    def __init__(self):
        self.lock = threading.Lock()
        self.results = []

    def run(self, binary):
        name, kind, executable, package = binary
        started = time.monotonic()
        # What cargo gives a test it runs: the package as working directory.
        done = subprocess.run([executable], cwd=package, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, check=False,
                              env={**os.environ, "CARGO_MANIFEST_DIR": package})
        spent = time.monotonic() - started
        with self.lock:
            self.results.append((name, done.returncode, spent))
            print(f"\n     Running {name} ({kind}), {spent:.1f}s", flush=True)
            sys.stdout.buffer.write(done.stdout)
            sys.stdout.flush()

    def lane(self, queue):
        while True:
            with self.lock:
                if not queue:
                    return
                binary = queue.pop(0)
            self.run(binary)

    def together(self, unit, server, lanes):
        threads = [threading.Thread(target=self.lane, args=(queue,))
                   for queue in [unit] + [server] * max(1, lanes)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    parser.add_argument("--lanes", type=int, default=2,
                        help="real-server binaries at once, beside the unit tests")
    args = parser.parse_args()

    cargo = ["cargo", "test", "--workspace", "--locked"]
    built = subprocess.run([*cargo, "--no-run", "--message-format=json-render-diagnostics"],
                           cwd=WORKSPACE, stdout=subprocess.PIPE, text=True, check=False)
    if built.returncode:
        return built.returncode
    found = binaries(built.stdout.splitlines())
    if not found:
        print("cargo named no test binary", file=sys.stderr)
        return 1

    unit, server, alone = plan(found)
    runner = Runner()
    runner.together(unit, server, args.lanes)
    runner.lane(alone)
    docs = subprocess.run([*cargo, "--doc"], cwd=WORKSPACE, check=False).returncode

    print()
    for name, code, spent in sorted(runner.results, key=lambda r: -r[2]):
        print(f"  {'ok  ' if code == 0 else 'FAIL'} {name} {spent:.1f}s")
    failed = [name for name, code, _ in runner.results if code]
    if docs:
        failed.append("doc-tests")
    # A binary that never ran is a failure, whatever stopped its lane.
    if len(runner.results) != len(found):
        failed.append(f"{len(found) - len(runner.results)} binaries never ran")
    if failed:
        print("FAILED: " + ", ".join(failed))
        return 1
    print(f"{len(found)} test binaries passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
