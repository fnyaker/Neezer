#!/usr/bin/env bash
# mobile/tools/pin-emulator.sh — put ONE known emulator revision in the SDK.
#
#   mobile/tools/pin-emulator.sh            # after `sdkmanager ... "emulator"`
#
# Why: sdkmanager has no revision syntax for the "emulator" package; it installs
# whatever is the latest stable on the day. On 2026-12-07 that moved to 37.3.10
# with nothing changed here, and the next runs of `master` and of PR #512 lost
# the emulator itself (the qemu process gone, `device 'emulator-5580' not
# found`) during `:feature:nowplaying` on every attempt — the green run of the
# same commit, hours earlier, drove the previous stable. A run must drive the
# emulator these suites were measured on, so the revision is pinned here and
# moving it is a reviewed change.
#
# The archive is fetched over HTTPS only and its SHA-1 (the value Google's SDK
# feed, repository2-1.xml, publishes for it) is checked BEFORE anything in the
# SDK is touched: an archive that does not match is never unpacked, and the
# step fails naming both sums. The installed emulator is replaced only once the
# new one is unpacked and its source.properties names the pinned revision.

set -euo pipefail

readonly pin_rev=37.2.12
readonly pin_zip=emulator-linux_x64-16428233.zip
readonly pin_sha1=cd7362ea55dfb86a418958138dc396e74165dd01

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
emu_dir="$sdk/emulator"

revision_of() { sed -n 's/^Pkg\.Revision=//p' "$1/source.properties" 2>/dev/null || true; }

installed=$(revision_of "$emu_dir")
if [[ "$installed" == "$pin_rev" ]]; then
    printf 'pin-emulator.sh: emulator %s already installed\n' "$pin_rev"
    exit 0
fi

work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/emulator-pin.XXXXXX")
trap 'rm -rf "$work"' EXIT

curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 --retry-delay 5 \
    -o "$work/$pin_zip" "https://dl.google.com/android/repository/$pin_zip"
got=$(sha1sum "$work/$pin_zip" | cut -d' ' -f1)
if [[ "$got" != "$pin_sha1" ]]; then
    printf 'pin-emulator.sh: %s has SHA-1 %s, expected %s (%s bytes): not installed\n' \
        "$pin_zip" "$got" "$pin_sha1" "$(stat -c %s "$work/$pin_zip")" >&2
    exit 1
fi

unzip -q "$work/$pin_zip" -d "$work/unpacked"
new="$work/unpacked/emulator"
[[ "$(revision_of "$new")" == "$pin_rev" ]] || {
    printf 'pin-emulator.sh: the archive unpacked to revision %s, not %s\n' "$(revision_of "$new")" "$pin_rev" >&2
    exit 1
}
# sdkmanager and avdmanager read the package's package.xml: keep the installed
# one (it carries the licence and the layout they expect) with its revision
# rewritten, so the SDK describes the emulator that is really there.
if [[ -f "$emu_dir/package.xml" ]]; then
    IFS=. read -r major minor micro <<<"$pin_rev"
    sed -e "s#<major>[0-9]*</major>#<major>$major</major>#" \
        -e "s#<minor>[0-9]*</minor>#<minor>$minor</minor>#" \
        -e "s#<micro>[0-9]*</micro>#<micro>$micro</micro>#" \
        "$emu_dir/package.xml" >"$new/package.xml"
fi

rm -rf "$emu_dir"
mv "$new" "$emu_dir"
printf 'pin-emulator.sh: emulator %s -> %s (%s, sha1 %s)\n' "${installed:-none}" "$pin_rev" "$pin_zip" "$pin_sha1"
