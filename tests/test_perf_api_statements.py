# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""``perf_api.count_statements`` counts what THIS request ran, not the process.

The recap bench asserts « 2 statements cold » for ``/api/recap/years``. The
counter used to patch ``peewee.Database.execute_sql`` for every thread, so a
statement a background worker of the app ran during the window was charged to
the route: on a loaded CI runner (Python 3.10 job, PR #515) the bench read 3
under all three simulated dates while it reads 2 on an idle machine. The Flask
test client runs a request in the calling thread, so counting that thread alone
is exactly « the statements of this request ».
"""

import importlib.util
import os
import threading
import unittest

from peewee import SqliteDatabase

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOL = os.path.join(ROOT, "tools", "perf_api.py")


def load_tool():
    spec = importlib.util.spec_from_file_location("perf_api_under_test", TOOL)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class CountStatementsTestCase(unittest.TestCase):
    def test_a_statement_from_another_thread_is_not_charged(self):
        tool = load_tool()
        db = SqliteDatabase(":memory:", check_same_thread=False)
        db.connect()
        started = threading.Event()
        go = threading.Event()

        def background():
            started.set()
            go.wait(5)
            db.execute_sql("SELECT 2")

        worker = threading.Thread(target=background)
        worker.start()
        started.wait(5)
        with tool.count_statements() as counts:
            db.execute_sql("SELECT 1")
            go.set()
            worker.join(5)
        self.assertFalse(worker.is_alive())
        # One statement ran in this thread, one in the worker, both inside the window.
        self.assertEqual(sum(counts.values()), 1, dict(counts))


if __name__ == "__main__":
    unittest.main()
