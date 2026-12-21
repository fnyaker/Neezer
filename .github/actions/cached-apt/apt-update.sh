#!/usr/bin/env bash
# `sudo apt-get update`, without depending on the runner image's THIRD-PARTY
# repositories.
#
# On 2026-12-20 packages.microsoft.com answered 403 (« is no longer signed »)
# and `apt-get update` exited 100: the desktop clippy job died before any of
# our packages was asked for (run 50680137161). Every package this project
# installs on a runner comes from the Ubuntu archive, so a source in
# /etc/apt/sources.list.d that FAILED to fetch, and is not an Ubuntu archive,
# is set aside by name (renamed `.disabled`, with a warning annotation) and the
# update is run once more. An Ubuntu archive that fails is still a failure.
set -euo pipefail

log="$(mktemp)"
trap 'rm -f "$log"' EXIT
if sudo apt-get update 2>&1 | tee "$log"; then
    exit 0
fi

hosts="$(sed -n 's#.*Failed to fetch https\?://\([^/]*\)/.*#\1#p' "$log" | sort -u)"
moved=0
for host in $hosts; do
    case "$host" in *ubuntu.com | *ubuntu.net) continue ;; esac
    while IFS= read -r file; do
        [[ -n "$file" ]] || continue
        echo "::warning title=apt::$host failed to fetch; setting aside the runner's $file (none of our packages comes from it)"
        sudo mv "$file" "$file.disabled"
        moved=1
    done < <(grep -l -F "$host" /etc/apt/sources.list.d/* 2>/dev/null || true)
done
if (( moved == 0 )); then
    echo "::error title=apt::apt-get update failed, and not on a third-party source of the runner"
    exit 1
fi
sudo apt-get update
