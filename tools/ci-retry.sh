#!/usr/bin/env bash
# One download of CI, tried again when the network or its server fails:
#
#   tools/ci-retry.sh npm ci --no-audit --no-fund
#   tools/ci-retry.sh curl -o file https://…
#
# Three attempts, 10 s then 30 s apart, then the real exit status. It exists so
# that a mirror having a bad minute does not paint a pull request red.
#
# NEVER A TEST. It only takes the commands listed below, which fetch things: a
# test, a lint or a build that is red once is red. Crates do not go through here
# (`CARGO_NET_RETRY` in each workflow: cargo retries the download alone, never the
# build after it), nor Maven (`mobile/tools/ci-gradle.sh` reads the log), nor the
# Android SDK (`mobile/tools/sdk-install.sh` also drops the broken archives).
set -euo pipefail

case "${1:-} ${2:-}" in
    "curl "*) shift; set -- curl --fail --silent --show-error --location "$@" ;;
    "docker create" | "docker pull" | "npm ci" | "npm install" | "npx playwright") ;;
    "rustup toolchain" | "rustup target" | "cargo install" | "cargo fetch") ;;
    "flatpak --user" | "sudo apt-get") ;;
    *) echo "ci-retry.sh: « ${*:-nothing} » does not only download: it is never retried" >&2; exit 2 ;;
esac

for wait in 10 30 0; do
    status=0
    "$@" || status=$?
    [[ $status -eq 0 ]] && exit 0
    [[ $wait -eq 0 ]] && break
    # Standard error: `$(ci-retry.sh docker create …)` reads the other one.
    echo "::warning title=Download::« $* » failed (exit $status), again in $wait s" >&2
    sleep "${NZ_RETRY_S:-$wait}"
done
exit "$status"
