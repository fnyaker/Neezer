#!/usr/bin/env bash
# The two wheels of the compiled module, for any Linux of 2014 or later:
#
#   server/native/wheels.sh OUT [ARCH...]     x86_64 and aarch64 by default
#
# zig is the linker: one machine makes both, against an old enough C library.
set -euo pipefail
out="$(realpath -m "${1:?usage: wheels.sh OUT [ARCH...]}")"
shift
[ $# -gt 0 ] || set -- x86_64 aarch64
cd "$(dirname "$0")"
# The version alone: read as a file, it also asks for rustfmt and clippy, which
# rustup then failed to add to CI's minimal toolchain.
RUSTUP_TOOLCHAIN="$(sed -n 's/^channel = "\(.*\)"$/\1/p' rust-toolchain.toml)"
export RUSTUP_TOOLCHAIN
python -m pip install --quiet maturin==1.17.0 ziglang==0.17.1
for arch in "$@"; do
    rustup target add "$arch-unknown-linux-gnu"
    python -m maturin build --release --locked --zig \
        --target "$arch-unknown-linux-gnu" --compatibility manylinux2014 --out "$out"
done
