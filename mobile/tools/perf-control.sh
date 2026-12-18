#!/usr/bin/env bash
# The perf gate's CONTROL: how fast is this host RIGHT NOW?
#
# The gate compares a run with a baseline recorded weeks earlier on another
# machine of a shared fleet; the same code measured 1 940 .. 2 901 ms (p50 of the
# cold start) across four runs, so a fixed 10 % bound failed about half the
# nights for the host, not the app. A benchmark that must be compared across
# runs carries a CONTROL measured in the same job: a thing that cannot have
# changed (the system image is pinned by its fingerprint) timed in the same
# conditions, and the app's numbers are read against it. Sources: the
# « Trusting your numbers » guide of mew (a baseline measured minutes earlier on
# the same machine beats an absolute number from last week), `cbdr` (re-measure
# the reference in the same job: stateless and machine-independent), and the
# Android Developers post « Fighting regressions with Benchmarks in CI » (a bare
# percentage threshold falls over in practice because of variance). Android's own
# CI guide also says an emulator's numbers reflect the HOST, which is exactly what
# this control measures.
#
# The control is the COLD START of the system Settings app: `am start -W`'s
# TotalTime after a `force-stop`, 11 times, the first discarded. Same code path
# class as the app's own cold start (zygote fork, dex/art load, first frame on
# SwiftShader), and nothing in this repository can change it.
#
# Usage: perf-control.sh <serial> <out.json>
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=env.sh
. "$here/env.sh"

serial="${1:?serial}"
out="${2:?output file}"
adb_dev() { "$(nz_adb)" -s "$serial" "$@"; }

package=com.android.settings
component=com.android.settings/.Settings
samples=()
for i in $(seq 0 11); do
    adb_dev shell am force-stop "$package" >/dev/null
    adb_dev shell input keyevent KEYCODE_HOME >/dev/null
    sleep 1
    ms="$(adb_dev shell am start -W -n "$component" | tr -d '\r' | sed -n 's/^TotalTime: *\([0-9]*\).*/\1/p')"
    [[ -n "$ms" ]] || { echo "perf-control.sh: no TotalTime from « am start -W » ($component)" >&2; exit 1; }
    # The first start also warms the page cache for the others: not a sample.
    [[ "$i" -eq 0 ]] || samples+=("$ms")
done
adb_dev shell am force-stop "$package" >/dev/null
adb_dev shell input keyevent KEYCODE_HOME >/dev/null

python3 - "$out" "${samples[@]}" <<'PY'
import json, statistics, sys
out, *raw = sys.argv[1:]
samples = sorted(int(v) for v in raw)
body = {
    "control": "settings-cold-start",
    "unit": "ms",
    "median_ms": statistics.median(samples),
    "samples": samples,
}
with open(out, "w") as fh:
    json.dump(body, fh)
print(f"perf_control median={body['median_ms']:.0f} ms samples={samples}")
PY
