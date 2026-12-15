# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""``tools/perf_api.py --recap`` must start whatever day of the year it is.

The running year's listens are seeded over 316 days from January 1st; before
November 13th the last of them is in the future, the recap route (which counts
only what is already played) disagrees with the seed's own checks, and
``--recap`` exits 1 before it serves: the nightly bughunt and the recap,
swipe and menu benches would all be red from 2027-01-01 to 2027-11-12.

The subject is the DATE: the bench's wall-clock caps are printed, not
enforced (``--report-times``), since this runs beside the whole suite in
parallel (148.8 ms for a 100 ms cap on a loaded runner). Every count —
statements, bytes, totals — stays strict.
"""

import os
import subprocess
import sys
import textwrap
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOL = os.path.join(ROOT, "tools", "perf_api.py")

RUNNER = textwrap.dedent(
    """
    import datetime, runpy, sys
    import neezer.db, neezer.recap

    real = neezer.db.now
    FAKE = datetime.datetime({fake})
    # The whole process lives at FAKE (what the bench would see on that day).
    neezer.db.now = lambda: FAKE
    neezer.recap.now = lambda: FAKE
    sys.argv = ["perf_api.py", "--recap", "--tracks", "400", "--playlists", "3",
                "--favorites", "50", "--runs", "1",
                "--report-times"]
    runpy.run_path({tool!r}, run_name="__main__")
    """
)


class RecapSeedClockTestCase(unittest.TestCase):
    def run_on(self, fake):
        proc = subprocess.run(
            [sys.executable, "-c", RUNNER.format(fake=fake, tool=TOOL)],
            cwd=ROOT,
            capture_output=True,
            text=True,
            timeout=300,
        )
        return proc

    def test_starts_in_early_january(self):
        proc = self.run_on("2027, 1, 2, 9, 0")
        self.assertEqual(proc.returncode, 0, proc.stdout[-2500:] + proc.stderr[-1500:])
        self.assertIn("recap: all checks passed", proc.stdout)

    def test_starts_in_the_middle_of_the_year(self):
        proc = self.run_on("2027, 6, 15, 12, 0")
        self.assertEqual(proc.returncode, 0, proc.stdout[-2500:] + proc.stderr[-1500:])
        self.assertIn("recap: all checks passed", proc.stdout)

    def test_starts_late_in_the_year(self):
        proc = self.run_on("2027, 12, 8, 12, 0")
        self.assertEqual(proc.returncode, 0, proc.stdout[-2500:] + proc.stderr[-1500:])


if __name__ == "__main__":
    unittest.main()
