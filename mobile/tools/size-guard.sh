#!/usr/bin/env bash
# mobile/tools/size-guard.sh — the ceiling the shipped library and APK may not
# cross (lot « MQ2 — la taille », docs/agents/mobile.md "Measures").
#
#   mobile/tools/size-guard.sh [--jni <dir>] [--apk-dir <dir>]
#
# `apk`'s Gradle step builds `libnz_ffi.so` for the ABIs of `NZ_ABIS` (three on
# `master` and tags, x86_64 alone on a pull request) and the universal APK plus
# one APK per ABI; this is the one place that says how big each may be. A PR
# that doubles the library — which happened once, from 9,2 MB at MB3a to 19,8 MB
# at MQ2 — passes every other check there is: it compiles, it plays, and the only
# symptom is a download nobody measures.
#
# WHY THESE NUMBERS. Each ceiling is the size MEASURED on a reference run plus
# ~5 %, so a real regression is caught and a routine a-few-bytes change is not.
# They are deliberately NOT the note's targets: see "MQ2 — la taille" for why
# 9 MB for the library cannot be reached with the features the app owes, and
# why 45 MB is a per-ABI download, not the universal APK's three ABIs in one
# file.
#
# Reference runs. 2026-11-24 (the run that cut the library by 18,2 %: 16 322 520 B
# on arm64-v8a, 21 473 481 B for its APK), then
# 2026-12-14 (`master` af4fc27): three weeks of features (lots up to #523)
# had added 5,1 % to the library and armeabi-v7a crossed by 10 424 B, none of
# it a regression (the last 22,5 KB were #522's null-tolerant decoder, cut to
# 13 KB the same day; docs/agents/mobile.md "La garde"). The measure moved,
# the rule did not: measured + ~5 %.
# 2026-12-22 (run 50974511185): eight days of parity (offline covers and gains,
# the whole genre tree, the SPA's rule for a slow link) had left `master` 4 416 B
# under armeabi-v7a's ceiling. Before the measure moved, 197 KB of code repeated
# per type went (« A generic `async fn` holds only its decoding », mobile.md).
#
# 2026-12-23 (run 51310716167, a pull request: x86_64 alone is measured, the two
# others are that growth applied to them, « ~ »): +5,2 % for the devices, the
# account's presets, the sound blocks, and WAV/AIFF/ALAC/Vorbis in the engine
# (419 KB on a host build), without which an uploaded file did not play.
#
# Artifact                        2026-12-22    2026-12-23    ceiling B
# ------------------------------  ----------    ----------    ---------
# libnz_ffi.so arm64-v8a          18 141 976    ~19 093 752   20 050 000
# libnz_ffi.so armeabi-v7a        12 777 968    ~13 448 334   14 130 000
# libnz_ffi.so x86_64             22 979 552    24 185 120    25 400 000
# app-arm64-v8a-release.apk       23 491 960    ~24 660 221   25 900 000
# app-armeabi-v7a-release.apk     18 078 827    ~18 977 892   19 930 000
# app-x86_64-release.apk          28 280 392    29 686 783    31 180 000
# app-universal-release.apk       60 132 688    ~63 123 102   66 280 000
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
jni="$repo/mobile/android/bridge/src/main/jniLibs"
apk_dir="$repo/mobile/android/app/build/outputs/apk/release"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --jni) jni="$2"; shift 2 ;;
        --jni=*) jni="${1#*=}"; shift ;;
        --apk-dir) apk_dir="$2"; shift 2 ;;
        --apk-dir=*) apk_dir="${1#*=}"; shift ;;
        -h | --help)
            sed -n '2,10p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *)
            printf 'size-guard.sh: unknown argument: %s\n' "$1" >&2
            exit 2
            ;;
    esac
done

ceiling_of() {
    case "$1" in
        libnz_ffi.so:arm64-v8a) printf '%s\n' 20050000 ;;
        libnz_ffi.so:armeabi-v7a) printf '%s\n' 14130000 ;;
        libnz_ffi.so:x86_64) printf '%s\n' 25400000 ;;
        app-arm64-v8a-release.apk) printf '%s\n' 25900000 ;;
        app-armeabi-v7a-release.apk) printf '%s\n' 19930000 ;;
        app-x86_64-release.apk) printf '%s\n' 31180000 ;;
        app-universal-release.apk) printf '%s\n' 66280000 ;;
        *) printf '' ;;
    esac
}

fail=0
checked=0

# `check <what> <path> <ceiling>`: a missing artifact is a failure of its own —
# a guard that silently passes because the file does not exist is the bug this
# script exists to avoid.
check() {
    local what="$1" path="$2" ceiling="$3" size delta
    if [[ ! -f "$path" ]]; then
        printf 'size-guard: %s absent (%s)\n' "$what" "$path" >&2
        fail=$((fail + 1))
        return
    fi
    size="$(stat -c %s "$path")"
    checked=$((checked + 1))
    if (( size > ceiling )); then
        delta=$((size - ceiling))
        printf 'size-guard: %s %s B dépasse le plafond de %s B (%+d B, %d %%)\n' \
            "$what" "$size" "$ceiling" "$delta" "$((delta * 100 / ceiling))" >&2
        fail=$((fail + 1))
    else
        printf '   %-38s %10s B  (plafond %9s B, %d %%)\n' \
            "$what" "$size" "$ceiling" "$((size * 100 / ceiling))"
    fi
}

for abi in ${NZ_ABIS:-arm64-v8a armeabi-v7a x86_64}; do
    check "libnz_ffi.so:$abi" "$jni/$abi/libnz_ffi.so" "$(ceiling_of "libnz_ffi.so:$abi")"
done

# The universal APK is ALWAYS checked: it is the file a sideloaded device
# downloads, and it exists whatever `NZ_ABIS` says. The per-ABI ones follow the
# run's set — a pull request builds x86_64 alone (mobile.yaml `env.NZ_ABIS`).
check app-universal-release.apk "$apk_dir/app-universal-release.apk" \
    "$(ceiling_of app-universal-release.apk)"
for abi in ${NZ_ABIS:-arm64-v8a armeabi-v7a x86_64}; do
    apk="app-$abi-release.apk"
    check "$apk" "$apk_dir/$apk" "$(ceiling_of "$apk")"
done

if (( checked == 0 )); then
    printf 'size-guard: nothing was measured, which is never a pass\n' >&2
    exit 1
fi
if (( fail )); then
    printf 'size-guard: %d problème(s) sur %d artefacts sous plafond (voir "MQ2 — la taille", docs/agents/mobile.md)\n' \
        "$fail" "$checked" >&2
    exit 1
fi
printf 'size-guard: %d artifacts under their ceiling\n' "$checked"
