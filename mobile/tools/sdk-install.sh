#!/usr/bin/env bash
# Install Android SDK packages, and try again when the download arrives broken.
#
#   mobile/tools/sdk-install.sh "platform-tools" "emulator" "system-images;…"
#
# Why: `sdkmanager` downloads each package once and gives up. On 2026-12-22 the
# 1 GB system image came down truncated ("Error reading Zip content from a
# SeekableByteChannel") and the emulator job was red before a single test ran.
# Every workflow installs through here, so one bad download costs a retry.
#
# It retries the INSTALL only: three attempts, then the real exit status. The
# partial archives are dropped in between, or the next attempt unzips them again.
set -euo pipefail

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
manager="$sdk/cmdline-tools/latest/bin/sdkmanager"
[[ $# -gt 0 ]] || { echo "usage: sdk-install.sh PACKAGE..." >&2; exit 2; }

# `yes` dies on a closed pipe once nothing is left to accept, and `pipefail`
# makes that the pipeline's status: the licences are what we want, not yes's.
yes | "$manager" --licenses > /dev/null || true

for attempt in 1 2 3; do
    status=0
    "$manager" "$@" || status=$?
    [[ $status -eq 0 ]] && exit 0
    echo "sdkmanager failed (exit $status), attempt $attempt of 3" >&2
    rm -rf "$sdk/.temp" "$sdk/.downloadIntermediates"
    [[ $attempt -lt 3 ]] && sleep "$((attempt * ${NZ_SDK_RETRY_S:-10}))"
done
exit "$status"
