# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The parallel runner loses no test, and says so when a worker is lost."""

import os
import tempfile
import textwrap
import unittest
from collections import deque
from unittest import mock

from tools import partest


class UnitsTestCase(unittest.TestCase):
    def test_every_test_is_queued_once_whatever_the_timings(self):
        classes = {f"m.C{n}": [f"m.C{n}.t{i}" for i in range(n)] for n in (1, 3, 40, 200)}
        every = sorted(i for ids in classes.values() for i in ids)
        for timings in ({}, {"m.C1.t0": 500.0}, {i: 0.0 for i in every}):
            for jobs in (1, 4, 64):
                units = partest.units_of(classes, timings, jobs)
                self.assertEqual(sorted(i for _, ids in units for i in ids), every)
                costs = [cost for cost, _ in units]
                self.assertEqual(costs, sorted(costs, reverse=True))

    def test_a_long_class_is_cut_and_a_short_one_is_not(self):
        classes = {"m.Long": [f"m.Long.t{i}" for i in range(100)], "m.Short": ["m.Short.a", "m.Short.b"]}
        units = partest.units_of(classes, {}, 4)
        # 40.8 s for four workers: no unit much over a quarter of a share (2.55 s).
        self.assertLess(units[0][0], 3.0)
        self.assertIn(["m.Short.a", "m.Short.b"], [ids for _, ids in units])


class WorkerTestCase(unittest.TestCase):
    def run_worker(self, body, units):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        with open(os.path.join(tmp.name, "partest_sample.py"), "w") as fh:
            fh.write("import os, unittest\nclass T(unittest.TestCase):\n")
            fh.write(textwrap.indent(textwrap.dedent(body), "    "))
        path = os.pathsep.join([tmp.name, os.environ.get("PYTHONPATH", "")])
        queue = deque((1.0, [f"partest_sample.T.{n}" for n in unit]) for unit in units)
        with mock.patch.dict(os.environ, {"PYTHONPATH": path}):
            return partest.Worker(False).run(queue), queue

    def test_it_runs_every_unit_and_keeps_a_failure(self):
        worker, queue = self.run_worker(
            """
            def test_a(self): pass
            def test_b(self): self.fail("seen")
            def test_c(self): pass
            """,
            [["test_a"], ["test_b"], ["test_c"]],
        )
        self.assertFalse(queue)
        self.assertEqual(worker.code, 1)
        self.assertEqual(len(worker.timings), 3)
        self.assertEqual(partest.parse_counts(worker.output)[:2], (3, 1))
        self.assertIn("seen", worker.output)

    def test_a_worker_that_vanishes_is_a_failure_even_with_exit_code_0(self):
        worker, queue = self.run_worker(
            """
            def test_a(self): os._exit(0)
            def test_b(self): pass
            """,
            [["test_a"], ["test_b"]],
        )
        self.assertEqual(worker.code, 1)
        self.assertEqual(len(queue), 1)  # left for the other workers


class MemoryTmpTestCase(unittest.TestCase):
    """The temporary files go in memory only where there is memory for them."""

    def ask(self, free, env=()):
        with tempfile.TemporaryDirectory() as shm, \
                mock.patch.dict(os.environ, dict(env)), \
                mock.patch.object(partest.shutil, "disk_usage", lambda _p: mock.Mock(free=free)):
            if not env:
                os.environ.pop("TMPDIR", None)
            made = partest.memory_tmp(shm)
            return made and os.path.dirname(made) == shm

    def test_a_large_one_is_used_and_a_container_s_64_mb_is_not(self):
        self.assertTrue(self.ask(8 << 30))
        self.assertIsNone(self.ask(64 << 20))

    def test_the_caller_s_own_folder_wins(self):
        self.assertIsNone(self.ask(8 << 30, {"TMPDIR": "/var/tmp"}))

    def test_no_memory_folder_keeps_the_disk(self):
        self.assertIsNone(partest.memory_tmp("/nowhere"))


if __name__ == "__main__":
    unittest.main()
