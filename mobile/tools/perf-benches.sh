#!/usr/bin/env bash
# Runs the gate's benches, and re-runs ONE bench when the Macrobenchmark library
# itself tripped on a race, never because the app was slow.
#
# The race (run 50287818427, 2026-12-18): before every cold iteration the
# library drops the shader cache with a broadcast to the app's
# `ProfileInstallReceiver`, which STARTS the app's process, then force-stops
# it. On a slow host the force-stop of the previous process took 500 ms, the
# broadcast's new process came up in between, and the library's own check threw
# « Package fr.neezer.mobile must not be running prior to cold start! » on the
# first iteration of `startupColdWithoutProfile`: no number at all, a red job for
# nothing the app did (the same code passed on the two other hosts).
#
# Only that exact signature, only when it is the ONLY failure, and only the test
# that carries it is re-run (once). A bench that fails any other way, or fails
# again, stays red. The first run's reports are kept next to the second's: both
# runs write the same `*-benchmarkData.json`, and the gate pools every file.
#
# Usage: perf-benches.sh <serial> <classes,comma,separated> <work dir>
set -uo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=env.sh
. "$here/env.sh"

serial="${1:?serial}"
benches="${2:?classes}"
work="${3:?work dir}"
outputs="${NZ_PERF_OUTPUTS:-$here/../android/baselineprofile/build/outputs}"
signature='must not be running prior to cold start'

run() { # <class filter> <log>
    ANDROID_SERIAL="$serial" "${NZ_PERF_GRADLE:-nz_gradle_android}" \
        :baselineprofile:connectedBenchmarkReleaseAndroidTest \
        -PskipRust --no-daemon \
        "-Pandroid.testInstrumentationRunnerArguments.class=$1" 2>&1 | tee "$2"
    return "${PIPESTATUS[0]}"
}

# The one test whose line says FAILED, as Class#method; empty unless exactly one.
single_failure() { # <log>
    local lines
    lines="$(sed -n 's/\x1b\[[0-9;]*m//g; s/^[0-9T:.Z-]* *\(fr\.neezer[^ ]*\) > \([A-Za-z0-9_]*\)\[.*\] FAILED.*$/\1#\2/p' "$1")"
    [[ -n "$lines" && "$(wc -l <<<"$lines")" -eq 1 ]] && printf '%s\n' "$lines"
}

mkdir -p "$work"
if run "$benches" "$work/benches-1.log"; then
    exit 0
fi

failed="$(single_failure "$work/benches-1.log")"
if [[ -z "$failed" ]] || ! grep -q "$signature" "$work/benches-1.log"; then
    echo "perf-benches: the benches failed, and not by the library's cold-start race: no retry"
    exit 1
fi

echo "::warning title=Perf gate::$failed hit the Macrobenchmark cold-start race ($signature); running that test once more"
mkdir -p "$work/first-run"
n=0
while IFS= read -r -d '' f; do
    n=$((n + 1))
    cp "$f" "$work/first-run/run1-$n-first-benchmarkData.json"
done < <(find "$outputs" -name '*-benchmarkData.json' -print0)

run "$failed" "$work/benches-2.log" || exit 1

# The second run replaced the report: put the first one's back beside it.
dest="$(dirname "$(find "$outputs" -name '*-benchmarkData.json' -print -quit)")"
for f in "$work"/first-run/*-first-benchmarkData.json; do
    cp "$f" "$dest/"
done
