#!/usr/bin/env python3
# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""What the app costs the phone over a window: CPU, memory, files, frames.

    load.py --serial emulator-5580 start
    …the gestures…
    load.py --serial emulator-5580 stop « name of the window »

Prints one line, `load window=… cpu_s=… pss_mb=… read_kb=… written_kb=… frames=…
janky=…`, and never fails the caller: a figure the device refuses is `n/a`. The
COUNTS (frames drawn while nothing moves, bytes) compare from one run to the
next; the CPU seconds are the runner's as much as the app's and are only read
beside the frames of the same window.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile

PACKAGE = "fr.neezer.mobile"


def parse_stat(text):
    """utime + stime of /proc/<pid>/stat, in seconds (USER_HZ is 100 on Android)."""
    fields = text.rpartition(")")[2].split()
    return (int(fields[11]) + int(fields[12])) / 100 if len(fields) > 12 else None


def _number(pattern, text):
    found = re.search(pattern, text, re.M)
    return int(found[1].replace(",", "")) if found else None


def parse_io(text):
    """Bytes the process moved, the page cache included (`rchar`, `wchar`)."""
    return _number(r"^rchar:\s*(\d+)", text), _number(r"^wchar:\s*(\d+)", text)


def parse_meminfo(text):
    return _number(r"TOTAL PSS:\s*([\d,]+)", text) or _number(
        r"^\s*TOTAL\s+([\d,]+)", text
    )


def parse_gfxinfo(text):
    """Frames since the process started, and the late ones among them."""
    return (
        _number(r"^Total frames rendered:\s*(\d+)", text),
        _number(r"^Janky frames:\s*(\d+)", text),
    )


def reading(shell):
    pid = shell("pidof", PACKAGE).split()
    if not pid:
        return {}
    pid = pid[0]
    read, written = parse_io(shell("su", "0", "cat", f"/proc/{pid}/io"))
    frames, janky = parse_gfxinfo(shell("dumpsys", "gfxinfo", PACKAGE))
    return {
        "pid": pid,
        "cpu_s": parse_stat(shell("cat", f"/proc/{pid}/stat")),
        "pss_kb": parse_meminfo(shell("dumpsys", "meminfo", "-s", PACKAGE)),
        "read": read,
        "written": written,
        "frames": frames,
        "janky": janky,
    }


def line(name, before, after):
    """The window's own cost; a restarted app has no « before »."""
    same = before.get("pid") is not None and before.get("pid") == after.get("pid")

    def spent(key, unit=1, digits=0):
        a, b = before.get(key), after.get(key)
        if not same or a is None or b is None:
            return "n/a"
        return f"{(b - a) / unit:.{digits}f}"

    pss = after.get("pss_kb")
    return (
        f'load window="{name}" cpu_s={spent("cpu_s", digits=2)} '
        f"pss_mb={'n/a' if pss is None else round(pss / 1024)} "
        f"read_kb={spent('read', 1024)} written_kb={spent('written', 1024)} "
        f"frames={spent('frames')} janky={spent('janky')}"
    )


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("step", choices=("start", "stop"))
    parser.add_argument("name", nargs="?", default="")
    args = parser.parse_args(argv)

    def shell(*command):
        try:
            return subprocess.run(
                [args.adb, "-s", args.serial, "shell", *command],
                capture_output=True,
                text=True,
                timeout=30,
            ).stdout
        except (OSError, subprocess.TimeoutExpired) as why:
            print(f"load.py: {command[0]}: {why}", file=sys.stderr)
            return ""

    kept = os.path.join(tempfile.gettempdir(), f"nz-load-{args.serial}.json")
    now = reading(shell)
    if args.step == "stop":
        try:
            with open(kept, encoding="utf-8") as f:
                before = json.load(f)
        except (OSError, ValueError):
            before = {}
        print(line(args.name, before, now), flush=True)
    # The end of a window is the start of the next.
    with open(kept, "w", encoding="utf-8") as f:
        json.dump(now, f)


if __name__ == "__main__":
    main()
