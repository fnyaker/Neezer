#!/usr/bin/env bash
# mobile/tools/ci-gradle.sh — one Gradle invocation of mobile.yaml, the way every
# job of it runs Gradle:
#
#   mobile/tools/ci-gradle.sh <tasks and flags…>
#
# - A runner shares its IP with the fleet, and Maven Central answers
#   `429 Too Many Requests` to a cold Robolectric runtime download (measured
#   twice on 2026-11-24, `nativeruntime-dist-compat`). That is not a red test:
#   the SAME invocation is tried at most three times (120 s, then 300 s
#   apart), only when the log
#   carries that 429 AS A RESOLUTION FAILURE and no test, lint or compile
#   failure — a flaky test that happened to share a log with a resolved 429 must
#   stay red, not be re-run until it passes.
# - The Gradle JVM gets the parallel collector and 6 GB on the runner's 16 GB:
#   Android's build-speed guide ("Optimize your build speed", the heap and
#   `-XX:+UseParallelGC` sections) and Bitrise's measurement of R8 under GC
#   pressure (3 GB → 4 GB took a minify build from 5 m 26 s to 3 m 02 s). The
#   checked-in `gradle.properties` stays the developer's: this is CI only.
# - Two test JVMs per module (`-Pnz.testForks=2`, read in the root build): the
#   tail of the JVM suite was one module's classes in one JVM. Robolectric's
#   download race between forks is gone with the android-all cache.
set -euo pipefail

project="$(cd "$(dirname "${BASH_SOURCE[0]}")/../android" && pwd)"
jvm="-Xmx6g -XX:MaxMetaspaceSize=1g -XX:+UseParallelGC -Dfile.encoding=UTF-8"
attempts=0
while true; do
    attempts=$((attempts + 1))
    log="${RUNNER_TEMP:-/tmp}/gradle-mobile-$$-$attempts.log"
    if gradle -p "$project" "-Dorg.gradle.jvmargs=$jvm" -Pnz.testForks=2 --no-daemon "$@" 2>&1 | tee "$log"; then
        exit 0
    fi
    if ((attempts >= 3)) || ! grep -q "status code 429" "$log" \
        || ! grep -qE "Could not (resolve|download|GET|HEAD)" "$log" \
        || grep -qE "There were failing tests|Compilation error|^e: |Lint found|Execution failed for task '[^']*(test|Test|lint|Lint|compile|Compile)" "$log"; then
        exit 1
    fi
    # A growing wait: three tries 60 s apart all met the same rate-limit window
    # (run 50732290457, 2026-12-21: three 429s on the plugin jars, about 3 min
    # apart). 120 s then 300 s cost at most ~5 min more than before, inside the
    # `apk` job's 45 min (p90 24.9).
    wait=$((attempts == 1 ? 120 : 300))
    echo "::warning::Maven Central rate-limited a dependency download; retry $attempts/2 in $wait s"
    sleep "$wait"
done
