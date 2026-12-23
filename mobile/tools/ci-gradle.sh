#!/usr/bin/env bash
# mobile/tools/ci-gradle.sh — one Gradle invocation of CI, the way every job
# runs Gradle:
#
#   mobile/tools/ci-gradle.sh <tasks and flags…>
#   mobile/tools/ci-gradle.sh -p android <tasks and flags…>    the WebView app
#   mobile/tools/ci-gradle.sh --as-is <tasks and flags…>    the retry alone, with
#     the caller's directory, daemon and `GRADLE_BIN` (ci-emulator.sh)
#
# - A runner shares its IP with the fleet, and Maven Central answers `429`, and
#   sometimes `404` or `5xx` for a jar it serves the next minute, to a cold
#   resolution. That is not a red test: the SAME invocation is tried at most
#   three times, the last two through Google's mirror of Central, only when the log carries that answer
#   AS A RESOLUTION FAILURE and no test, lint or compile failure — a flaky test
#   that happened to share a log with a resolved 429 must stay red, not be
#   re-run until it passes.
# - The Gradle JVM gets the parallel collector and 6 GB on the runner's 16 GB:
#   Android's build-speed guide ("Optimize your build speed", the heap and
#   `-XX:+UseParallelGC` sections) and Bitrise's measurement of R8 under GC
#   pressure (3 GB → 4 GB took a minify build from 5 m 26 s to 3 m 02 s). The
#   checked-in `gradle.properties` stays the developer's: this is CI only.
# - Two test JVMs per module (`-Pnz.testForks=2`, read in the root build): the
#   tail of the JVM suite was one module's classes in one JVM. Robolectric's
#   download race between forks is gone with the android-all cache.
set -euo pipefail

if [[ "${1:-}" == --as-is ]]; then
    how=()
    shift
elif [[ "${1:-}" == -p ]]; then
    how=(-p "${2:?a project directory}")
    shift 2
else
    how=(-p "$(cd "$(dirname "${BASH_SOURCE[0]}")/../android" && pwd)" -Pnz.testForks=2 --no-daemon
        "-Dorg.gradle.jvmargs=-Xmx6g -XX:MaxMetaspaceSize=1g -XX:+UseParallelGC -Dfile.encoding=UTF-8")
fi
mirror=()
attempts=0
while true; do
    attempts=$((attempts + 1))
    log="${RUNNER_TEMP:-/tmp}/gradle-mobile-$$-$attempts.log"
    if "${GRADLE_BIN:-gradle}" "${how[@]}" "${mirror[@]}" "$@" 2>&1 | tee "$log"; then
        exit 0
    fi
    if ((attempts >= 3)) || ! grep -qE "status code (404|408|429|5[0-9][0-9])|Read timed out|Connection reset|Connect timed out" "$log" \
        || ! grep -qE "Could not (resolve|download|GET|HEAD)" "$log" \
        || grep -qE "There were failing tests|Compilation error|^e: |Lint found|Execution failed for task '[^']*(test|Test|lint|Lint|compile|Compile)" "$log"; then
        exit 1
    fi
    # Another server first: three tries 60 s apart at Central all met the same
    # rate-limit window (run 50732290457, 2026-12-21). Then a real wait.
    mirror=(--init-script "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/maven-mirror.init.gradle")
    wait=$((attempts == 1 ? 15 : 180))
    echo "::warning::Maven refused or dropped a dependency download; retry $attempts/2 in $wait s"
    sleep "$wait"
done
