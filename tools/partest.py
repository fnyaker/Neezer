#!/usr/bin/env python3
# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Run the unittest suite across several processes.

    python tools/partest.py                 # all of it, one worker per core
    python tools/partest.py -j8             # pick the worker count
    python tools/partest.py tests.test_webui tests.test_deezer
    python tools/partest.py --coverage      # under coverage; then: coverage combine

Two decisions shape this:

**Processes, not threads.** ``neezer.db`` keeps the peewee database on a
module global and every test case rebinds it to its own temporary SQLite file in
setUp, so two test cases sharing an interpreter would fight over it. One
interpreter per batch is the only safe split — and it also means a segfault
takes out one batch instead of the whole run.

**Exactly `-j` processes, which take their work from one queue** — not one
process per test class. Importing Flask, peewee and neezer costs a second or two
of CPU *per interpreter*, and the suite has hundreds of test classes: a process
each burned more CPU on imports than it saved in parallelism (measured: 310s of
CPU for a 185s suite, and barely 1.8x). Paying that cost `-j` times instead is
what makes the difference.

The queue is longest-first, by the per-test timings recorded in
``.partest-timings.json`` (a test never timed counts as 0.4 s). It used to be
dealt out in `-j` fixed batches before the start: without timings, or with those
of another machine, one worker then ran alone at the end (measured on CI,
2026-12-22: 347 s against 243 s for the lightest). Now a wrong estimate costs at
most the length of one unit.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import select
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from collections import deque
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TIMINGS = os.path.join(ROOT, ".partest-timings.json")
# Running this as a script puts tools/ on sys.path, not the repo root, so
# `partest.py tests.test_webui` couldn't import its own targets. (The no-target
# path never noticed: discover() puts top_level_dir on the path itself.)
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)
# What we assume a test costs before we've ever timed it.
DEFAULT_TEST_SECONDS = 0.4


def collect(targets):
    """({TestCase class -> [test ids]}, [ids that failed to import])."""
    loader = unittest.TestLoader()
    if targets:
        suite = loader.loadTestsFromNames(targets)
    else:
        suite = loader.discover(start_dir=os.path.join(ROOT, "tests"), top_level_dir=ROOT)

    classes: dict[str, list[str]] = {}
    errors: list[str] = []

    def walk(s):
        for item in s:
            if isinstance(item, unittest.TestSuite):
                walk(item)
                continue
            # A module that fails to import is loaded as a _FailedTest; keep it
            # so the run reports the import error instead of silently skipping.
            if type(item).__name__ == "_FailedTest":
                errors.append(item.id())
                continue
            cls = type(item)
            classes.setdefault(f"{cls.__module__}.{cls.__qualname__}", []).append(item.id())

    walk(suite)
    return classes, errors


def units_of(classes, timings, jobs):
    """The queue: [(estimated seconds, [test ids])], longest first.

    Whole classes are kept together where they are short — their tests share
    fixtures and warm the same caches. A class longer than a quarter of a
    worker's share is cut: that is always correct, since setUpClass runs again
    for each unit, and it is what bounds the time a worker spends alone at the
    end of the run.
    """

    def cost(ids):
        return sum(timings.get(i, DEFAULT_TEST_SECONDS) for i in ids)

    costs = {name: cost(ids) for name, ids in classes.items()}
    limit = sum(costs.values()) / jobs / 4 if jobs > 1 else float("inf")
    units = []
    for name, ids in classes.items():
        parts = 1
        if costs[name] > limit:
            parts = min(int(costs[name] // limit) + 1, len(ids))
        size = -(-len(ids) // parts)
        for i in range(0, len(ids), size):
            units.append((cost(ids[i : i + size]), ids[i : i + size]))
    units.sort(reverse=True, key=lambda u: u[0])
    return units


class Worker:
    """One interpreter, fed from the shared queue by the thread that calls run()."""

    def __init__(self, coverage):
        self.tests = 0
        self.timings = {}
        self.skips = {}
        self.code = None
        self.output = ""
        self.seconds = 0.0
        self._coverage = coverage

    def run(self, queue):
        cmd = [sys.executable]
        env = {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"}
        if self._coverage:
            # -p keeps one data file per process; the caller runs `coverage combine`.
            cmd += ["-m", "coverage", "run", "-p"]
            # The interpreter's own line events instead of a trace function
            # called on every line: same lines reported, far less CPU. Python
            # 3.12 and later have it; a caller's own choice wins.
            if sys.version_info >= (3, 12):
                env.setdefault("COVERAGE_CORE", "sysmon")
        work_out, work_in = os.pipe()
        done_out, done_in = os.pipe()
        cmd += ["-m", "tools._partest_worker", str(work_out), str(done_in)]
        t0 = time.time()
        lost = False
        # A file, not a pipe: nobody has to drain it, and a process a test left
        # behind cannot hold the run open by holding the other end.
        with tempfile.TemporaryFile() as log:
            proc = subprocess.Popen(
                cmd,
                cwd=ROOT,
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=log,
                stderr=subprocess.STDOUT,
                pass_fds=(work_out, done_in),
            )
            os.close(work_out)
            os.close(done_in)
            with os.fdopen(work_in, "w") as work, os.fdopen(done_out, "rb", 0) as done:
                while proc.poll() is None:
                    try:
                        _, ids = queue.popleft()
                    except IndexError:
                        break
                    self.tests += len(ids)
                    try:
                        work.write(json.dumps(ids) + "\n")
                        work.flush()
                        answer = self._answer(proc, done)
                    except BrokenPipeError:
                        answer = None
                    if answer is None:
                        lost = True
                        break
                    self.timings.update(answer[0])
                    self.skips.update(answer[1])
                try:
                    work.close()
                except BrokenPipeError:
                    pass
            # Gone in the middle of a unit is a failure, whatever the exit code.
            self.code = proc.wait() or int(lost)
            log.seek(0)
            self.output = log.read().decode(errors="replace")
        self.seconds = time.time() - t0
        return self

    @staticmethod
    def _answer(proc, done):
        """``[timings, skips]`` of the unit just sent, or None if the worker died on it."""
        line = b""
        while not line.endswith(b"\n"):
            ready, _, _ = select.select([done], [], [], 0.5)
            if ready:
                chunk = done.read(65536)
                if not chunk:
                    return None
                line += chunk
            elif proc.poll() is not None:
                return None
        return json.loads(line)


def memory_tmp(shm="/dev/shm"):
    """A folder in memory for the run's temporary files, or None to keep the disk.

    Every test case makes its own SQLite database and cache, commits, and throws
    them away: thousands of small writes a disk has no reason to see. Only on a
    real one (a container's default is 64 MB), and never over a caller's TMPDIR.
    """
    if os.environ.get("TMPDIR") or not os.access(shm, os.W_OK):
        return None
    try:
        if shutil.disk_usage(shm).free < 3 << 30:
            return None
        return tempfile.mkdtemp(prefix="ns-partest-", dir=shm)
    except OSError:
        return None


def parse_counts(output):
    """(tests, failures, errors, skipped) from a unittest tail."""
    tests = fails = errs = skips = 0
    for line in output.splitlines():
        if line.startswith("Ran ") and " test" in line:
            try:
                tests += int(line.split()[1])
            except (IndexError, ValueError):
                pass
        elif line.startswith("FAILED (") or line.startswith("OK ("):
            body = line[line.index("(") + 1 : line.rindex(")")]
            for part in body.split(","):
                key, _, val = part.strip().partition("=")
                try:
                    n = int(val)
                except ValueError:
                    continue
                if key == "failures":
                    fails += n
                elif key == "errors":
                    errs += n
                elif key in ("skipped", "skip"):
                    skips += n
    return tests, fails, errs, skips


#: What unittest prints after a unit where everything passed.
_GREEN = re.compile(r"-{70}\nRan \d+ tests? in [\d.]+s\n\nOK(?: \([^)]*\))?\n")


def main():
    ap = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    ap.add_argument("targets", nargs="*", help="test ids to run (default: the whole suite)")
    ap.add_argument("-j", "--jobs", type=int, default=0, help="workers (default: one per core)")
    ap.add_argument("--coverage", action="store_true", help="run under `coverage run -p`")
    ap.add_argument("-q", "--quiet", action="store_true", help="summary and failures only")
    ap.add_argument(
        "--allow-skip", action="append", default=[], metavar="REGEX",
        help="only skips whose reason matches one of these are green (default: any)",
    )
    args = ap.parse_args()

    classes, import_errors = collect(args.targets)
    if not classes:
        print("no tests found")
        for eid in import_errors:
            print(f"  could not import: {eid}")
        return 1

    try:
        with open(TIMINGS) as fh:
            timings = json.load(fh)
    except (OSError, ValueError):
        timings = {}
        print("(no timings yet — this run orders by test count and records them)")

    jobs = max(1, args.jobs or (os.cpu_count() or 4))
    units = units_of(classes, timings, jobs)
    jobs = min(jobs, len(units))
    queue = deque(units)
    total_tests = sum(len(ids) for ids in classes.values())
    print(f"{total_tests} tests across {jobs} workers\n")

    memory = memory_tmp()
    if memory:
        os.environ["TMPDIR"] = memory  # the workers inherit it
    t0 = time.time()
    # One thread per worker, each blocking on its subprocess: the work is in the
    # children, so these threads only wait.
    try:
        with ThreadPoolExecutor(max_workers=jobs) as pool:
            futures = [pool.submit(Worker(args.coverage).run, queue) for _ in range(jobs)]
            workers = [fut.result() for fut in futures]
    finally:
        if memory:
            del os.environ["TMPDIR"]
            shutil.rmtree(memory, ignore_errors=True)
    for index, worker in enumerate(workers):
        timings.update(worker.timings)
        if not args.quiet:
            mark = "ok  " if worker.code == 0 else "FAIL"
            print(
                f"  {mark} worker {index + 1}: {worker.tests:3d} tests, "
                f"{worker.seconds:6.1f}s"
            )
    wall = time.time() - t0

    try:
        with open(TIMINGS, "w") as fh:
            json.dump(timings, fh, indent=0, sort_keys=True)
    except OSError:
        pass

    ran = fails = errs = skips = 0
    bad = []
    for index, worker in enumerate(workers):
        t, f, e, s = parse_counts(worker.output)
        ran += t
        fails += f
        errs += e
        skips += s
        if worker.code != 0:
            bad.append((index, worker.output))

    if bad:
        print("\n" + "=" * 70)
        for index, output in bad:
            print(f"\n---- worker {index + 1} ----")
            print(_GREEN.sub("", output).strip())
    for eid in import_errors:
        print(f"\n---- could not import: {eid} ----")

    # Every worker died: what is left in the queue was never run.
    left = sum(len(ids) for _, ids in queue)
    if left:
        print(f"\n{left} tests were never run: no worker was left to run them")

    slowest = max((worker.seconds for worker in workers), default=0.0)
    print(f"\nRan {ran} tests in {wall:.1f}s (slowest worker {slowest:.1f}s)")
    if skips:
        print(f"skipped {skips}")
    why = {}
    for worker in workers:
        for test, reason in worker.skips.items():
            why.setdefault(reason, []).append(test)
    unexpected = []
    for reason, tests in sorted(why.items()):
        known = any(re.search(allowed, reason) for allowed in args.allow_skip)
        unexpected += [] if known or not args.allow_skip else tests
        print(f"  {len(tests):4d}  {reason}")
        if args.allow_skip and not known:
            print("        NOT ALLOWED: " + ", ".join(sorted(tests)))
    ok = not bad and not import_errors and not left and not unexpected
    print("OK" if ok else f"FAILED (failures={fails}, errors={errs + len(import_errors)})")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
