#!/usr/bin/env bash
# Compiles (and tests) the Kotlin of mobile/android on a machine without the NDK.
#
#   ANDROID_SDK_ROOT=<sdk> mobile/tools/kotlin-local.sh [gradle args]
#   (default: testDebugUnitTest -Proborazzi.test.verify=true --continue)
#
# Without it a Kotlin error is only seen by CI, 15 min per round. It builds the
# host library, generates the UniFFI Kotlin as `mobile/rust/build-android.sh`
# does, and runs Gradle with `-PskipRust`: nothing is cross-compiled, so no APK.
#
# `rustls-platform-verifier`'s AAR comes from a GitHub Maven archive. Where the
# network refuses it, an EMPTY AAR stands in, through an init script outside the
# repository: no JVM test touches that class (only `ReleaseTlsTrustTest`, an
# emulator one). Never ship what this script builds.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${ANDROID_SDK_ROOT:?set it to an SDK with platforms;android-36 and build-tools;36.0.0}"
export ANDROID_HOME="$ANDROID_SDK_ROOT"
target="${CARGO_TARGET_DIR:-$root/mobile/rust/target}"
out="$root/mobile/android/bridge/build/generated/uniffi"

# Two checkouts may share one CARGO_TARGET_DIR, where their crates have the SAME
# hashes: cargo then takes the other one's library for a fresh build of this one
# (Kotlin compiled against functions this tree does not have). So this tree's
# sources are made newer than any build, and the bindings are read from a copy
# taken as soon as the build ends, before another checkout writes over it.
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
(
    cd "$root/mobile/rust"
    find "$root/mobile/rust/crates" "$root/desktop/crates" "$root/webapp" \
        \( -name node_modules -o -name target \) -prune -o -name '*.rs' -exec touch {} +
    cargo build --locked -p nz-ffi
    cp "$target/debug/libnz_ffi.so" "$work/"
    mkdir -p "$out"
    cargo run --quiet --locked -p nz-bindgen -- generate \
        --library "$work/libnz_ffi.so" \
        --language kotlin --no-format --config uniffi.toml --out-dir "$out"
)

args=(-PskipRust "$@")
[ $# -gt 0 ] || args+=(testDebugUnitTest -Proborazzi.test.verify=true --continue)

version="$(grep -A1 '^name = "rustls-platform-verifier-android"$' "$root/mobile/rust/Cargo.lock" |
    sed -n 's/^version = "\(.*\)"$/\1/p')"
name="rustls-platform-verifier"
archive="https://github.com/rustls/$name/raw/maven-archive/android-release-support/maven"
if ! curl -fsSLo /dev/null "$archive/org/rustls/$name/$version/$name-$version.pom"; then
    echo "kotlin-local.sh: $name $version is out of reach, an empty AAR stands in" >&2
    stub="$work/stub"
    mkdir "$stub"
    python3 - "$stub" "$name" "$version" <<'PY'
import io, pathlib, sys, zipfile

root, name, version = sys.argv[1:]
place = pathlib.Path(root, "m2/org/rustls", name, version)
place.mkdir(parents=True)
classes = io.BytesIO()
zipfile.ZipFile(classes, "w").close()
with zipfile.ZipFile(place / f"{name}-{version}.aar", "w") as aar:
    aar.writestr("AndroidManifest.xml", '<manifest package="org.rustls.platformverifier"/>')
    aar.writestr("classes.jar", classes.getvalue())
    aar.writestr("R.txt", "")
(place / f"{name}-{version}.pom").write_text(
    '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
    f"<groupId>org.rustls</groupId><artifactId>{name}</artifactId>"
    f"<version>{version}</version><packaging>aar</packaging></project>"
)
pathlib.Path(root, "stub.init.gradle.kts").write_text(f"""
settingsEvaluated {{
    val repos = dependencyResolutionManagement.repositories
    repos.removeIf {{ it is MavenArtifactRepository && it.url.toString().contains("github.com") }}
    repos.maven {{ url = uri("file://{root}/m2"); content {{ includeGroup("org.rustls") }} }}
}}
""")
PY
    args=(--init-script "$stub/stub.init.gradle.kts" "${args[@]}")
fi

"$root/mobile/tools/ci-gradle.sh" "${args[@]}"
