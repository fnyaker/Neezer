#!/usr/bin/env bash
# `apt-get install` of $APT_PACKAGES, its packages kept in the directory $1.
#
# A cold cache meets the archive once, so the ways a mirror fails are handled:
#   - `Acquire::ForceIPv4` removes a broken IPv6 route (apt.conf(5), THE ACQUIRE
#     GROUP); `Acquire::Retries` and `Acquire::http::Timeout` retry a file that
#     stalls or truncates;
#   - a mirror that ANSWERS, but at 25 kB/s, stalls nothing. On 2026-12-24 the
#     runner's Azure mirror held `CPU floor` on `master` for its whole 80
#     minutes, inside this step. Past $APT_SLOW_AFTER seconds the runner's
#     mirror is replaced by Ubuntu's own archive, and apt goes on with the files
#     and the partial ones it already has.
set -euo pipefail
cache="$1"
root="${APT_ROOT:-/etc/apt}"
options=(
    -o Dir::Cache::archives="$cache/"
    -o APT::Keep-Downloaded-Packages=true
    -o Acquire::ForceIPv4=true
    -o Acquire::Retries=3
    -o Acquire::http::Timeout=30
)
# shellcheck disable=SC2206  # a list of names, split on purpose
packages=($APT_PACKAGES)

if ! sudo timeout "${APT_SLOW_AFTER:-600}" apt-get "${options[@]}" \
    install -y --no-install-recommends --download-only "${packages[@]}"; then
    echo "::warning title=apt::the runner's mirror failed or was too slow; going on with archive.ubuntu.com"
    while IFS= read -r file; do
        sudo sed -i 's#azure\.archive\.ubuntu\.com#archive.ubuntu.com#g' "$file"
    done < <(grep -rlF azure.archive.ubuntu.com "$root" 2>/dev/null || true)
    "$(dirname "$0")/apt-update.sh"
fi
sudo apt-get "${options[@]}" install -y --no-install-recommends "${packages[@]}"
