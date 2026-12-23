#!/usr/bin/env python3
"""Every Kotlin test that exists has run, and none skipped itself in silence.

    mobile/tools/skipped-tests.py test mobile/android         after a JVM suite
    mobile/tools/skipped-tests.py androidTest <module dir>…   after an emulator's

Gradle is green on a test that said « not today » (`assumeTrue`, `@Ignore`), on a
module whose tests it did not find (NO-SOURCE) and on a class a filter left out.
Reads the reports it wrote, against the sources: red on a class with no report, on
a skip that KNOWN does not hold, and on one of KNOWN that ran after all.
"""

import re
import sys
from html.parser import HTMLParser
from pathlib import Path

#: Skipped on CI's emulator, and why. Nothing else may be.
KNOWN = {
    "VizDeviceTest.theBarsSceneFitsInOneFrame": "a frame time; the emulator draws in software",
    "VizDeviceTest.theScopeSceneHoldsThirtyFramesASecond": "the same",
    "NowPlayingDeviceTest.theTapToSoundDelayIsMeasuredOnOneClock": "a delay; it would time the host",
    "EnduranceTest.forty_five_second_titles_keep_their_time_with_the_screen_off": "30 min, by hand",
    "PartyDeviceTest.theGuestStaysLockedForTheWholeParty": "needs a party server on the host",
    "AutoBrowseTest.the_tree_browses_and_a_playlist_plays": "needs its own seed on port 5595",
    "AutoBrowseTest.a_title_tapped_in_the_car_plays_through_the_same_player": "the same",
}
REPORTS = {
    "test": "build/test-results/*/TEST-*.xml",
    "androidTest": "build/outputs/androidTest-results/**/TEST-*.xml",
}


def classes(module, kind):
    """The class each test file holds: ``{file: names declared in it}``."""
    found = {}
    for path in sorted((module / "src").glob(f"{kind}*/**/*.kt")):
        text = path.read_text(encoding="utf-8")
        if re.search(r"(?m)^\s*@Test\b", text):
            found[path] = set(re.findall(r"(?m)^(?:open |internal )*class (\w+)", text))
    return found


class Cases(HTMLParser):
    """The `<testcase>`s of a JUnit report: ``[class, name, skipped]``. Three tags
    and two attributes: no XML parser (its entities, its bombs) is needed."""

    def __init__(self, text):
        super().__init__()
        self.found = []
        self.feed(text)
        self.close()

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "testcase":
            self.found.append([attrs["classname"].rsplit(".", 1)[-1], attrs["name"], False])
        elif tag == "skipped":
            self.found[-1][2] = True


def check(module, kind):
    """What is wrong with one module, as sentences."""
    ran, skipped = set(), set()
    for report in module.glob(REPORTS[kind]):
        for name, case, missed in Cases(report.read_text(encoding="utf-8")).found:
            ran.add(name)
            if missed:
                skipped.add(f"{name}.{case}")
    for path, names in classes(module, kind).items():
        if not names & ran:
            yield f"{path.name}: never ran"
    known = {name for name in KNOWN if kind == "androidTest" and name.split(".")[0] in ran}
    for name in sorted(skipped - known):
        yield f"{name}: skipped itself"
    for name in sorted(known - skipped):
        yield f"{name}: ran, so it leaves the list of known skips ({KNOWN[name]})"


def main(argv):
    if len(argv) < 2 or argv[0] not in REPORTS:
        print(__doc__, file=sys.stderr)
        return 2
    kind, modules = argv[0], []
    for given in map(Path, argv[1:]):
        # A whole project is its modules.
        whole = (given / "settings.gradle.kts").is_file()
        modules += sorted(s.parents[1] for s in given.glob("**/src/" + kind)) if whole else [given]
    files = sum(len(classes(m, kind)) for m in modules)
    wrong = [f"{m}: {what}" for m in modules for what in check(m, kind)]
    if not files:
        wrong.append(f"no {kind} source under {' '.join(argv[1:])}")
    for line in wrong:
        print(f"::error title=A test that did not run::{line}")
    print(f"{files} test files in {len(modules)} modules, {len(wrong)} did not run as they should")
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
