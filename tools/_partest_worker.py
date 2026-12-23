# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""One partest worker: runs the units of tests it is handed, one after the other.

Started by ``tools/partest.py`` as ``python -m tools._partest_worker <in> <out>``,
two pipe descriptors: a line in is a JSON list of test ids, a line out is
``[what each took, why each skipped one was]``. The next unit is asked for by
answering the last one, so a worker that had the short ones takes more. The end
of the input is the end of the run.
Never stdin: a program a test starts would inherit it and eat the work.
"""

from __future__ import annotations

import json
import os
import sys
import time
import unittest


class _TimingResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.timings = {}
        self._start = 0.0

    def startTest(self, test):
        self._start = time.perf_counter()
        super().startTest(test)

    def stopTest(self, test):
        self.timings[test.id()] = round(time.perf_counter() - self._start, 3)
        super().stopTest(test)


def main(argv):
    work, answers = (int(fd) for fd in argv)
    for fd in (work, answers):
        os.set_inheritable(fd, False)
    ok = True
    with os.fdopen(work) as units, os.fdopen(answers, "w") as done:
        for line in units:
            suite = unittest.TestLoader().loadTestsFromNames(json.loads(line))
            runner = unittest.TextTestRunner(resultclass=_TimingResult, verbosity=1)
            result = runner.run(suite)
            ok = ok and result.wasSuccessful()
            skips = {test.id(): reason for test, reason in result.skipped}
            done.write(json.dumps([result.timings, skips]) + "\n")
            done.flush()
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
