#!/usr/bin/env bash
# The test of `desktop/tools/glslc/glslc` (the wrapper that compiles ggml's
# shaders with `rte.glsl` guarded — read its header for the why).
#
#   desktop/tools/glslc/check.sh                 # the wrapper's logic, with a fake glslc
#   desktop/tools/glslc/check.sh <shaders-dir>   # + the real glslc on ggml's own shader
#
# `<shaders-dir>` is whisper-rs-sys's `whisper.cpp/ggml/src/ggml-vulkan/vulkan-shaders`
# (after `cargo fetch`, under `$CARGO_HOME/registry/src/*/whisper-rs-sys-*`). With it,
# the shader that broke the v1.6.28–v1.6.30 Arch packages (`set_rows_f32_i32_rte`:
# copy_to_quant.comp, SET_ROWS, RTE16, -O) is compiled twice by the system's glslc:
# straight (the result is printed — it fails on glslang >= 16.7.0) and through the
# wrapper (it MUST succeed). The Arch job runs it before its 30-minute build, so a
# toolchain that drops a shader fails here in seconds and says which one and why.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
wrapper="$here/glslc"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fail() { echo "glslc check: FAIL: $*" >&2; exit 1; }

# --- the wrapper's logic, against a fake compiler that records what it got ---
mkdir -p "$work/fake" "$work/shaders" "$work/tests" "$work/out"
cat >"$work/fake/glslc" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$@" >>"$FAKE_LOG"
for a in "$@"; do case "$a" in *.comp) cat "$a" >>"$FAKE_LOG.src"; d="$(dirname "$a")"; [ -f "$d/rte.glsl" ] && cat "$d/rte.glsl" >>"$FAKE_LOG.rte";; esac; done
exit 0
EOF
chmod +x "$work/fake/glslc"
printf '#if RTE16\nspirv_execution_mode(capabilities = [4467], 4462, 16);\n#endif\n' >"$work/shaders/rte.glsl"
printf '#include "rte.glsl"\nvoid main() {}\n' >"$work/shaders/a.comp"
printf 'void main() {}\n' >"$work/tests/t.comp"

export FAKE_LOG="$work/log"
# 1. A feature test (no rte.glsl beside it, output on stdout) passes through untouched.
PATH="$work/fake:$PATH" "$wrapper" -o - -fshader-stage=compute --target-env=vulkan1.3 "$work/tests/t.comp"
grep -qx "$work/tests/t.comp" "$FAKE_LOG" || fail "the feature test's input was rewritten"
[ ! -e "$FAKE_LOG.rte" ] || fail "a directory without rte.glsl was copied"
: >"$FAKE_LOG"

# 2. A shader beside rte.glsl is compiled from the guarded copy, every other argument kept.
PATH="$work/fake:$PATH" "$wrapper" -fshader-stage=compute --target-env=vulkan1.2 \
    "$work/shaders/a.comp" -o "$work/out/a.spv" -O -MD -MF "$work/out/a.d" -DRTE16=1 -DSET_ROWS=1
mirror="$(ls -d "$work"/out/nz-shaders-*)"
grep -qx "$mirror/a.comp" "$FAKE_LOG" || fail "the input does not point at the guarded copy"
for kept in -fshader-stage=compute --target-env=vulkan1.2 -o "$work/out/a.spv" -O -MD -MF \
    "$work/out/a.d" -DRTE16=1 -DSET_ROWS=1; do
    grep -qxF -- "$kept" "$FAKE_LOG" || fail "argument lost: $kept"
done
grep -q '#ifndef NZ_RTE_GLSL_ONCE' "$mirror/rte.glsl" || fail "the copy's rte.glsl has no guard"
[ "$(grep -c spirv_execution_mode "$mirror/rte.glsl")" = 1 ] || fail "the copy's rte.glsl changed its body"
grep -q NZ_RTE_GLSL_ONCE "$work/shaders/rte.glsl" && fail "the SOURCE rte.glsl was modified"

# 3. Thirty-two concurrent compiles (vulkan-shaders-gen's parallelism) share one copy.
rm -rf "$work"/out/nz-shaders-*
for i in $(seq 32); do
    PATH="$work/fake:$PATH" "$wrapper" -fshader-stage=compute "$work/shaders/a.comp" \
        -o "$work/out/a$i.spv" &
done
wait
[ "$(ls -d "$work"/out/nz-shaders-* | wc -l)" = 1 ] || fail "concurrent compiles left several copies"
[ -f "$(ls -d "$work"/out/nz-shaders-*)/.complete" ] || fail "the shared copy is incomplete"

# 4. The wrapper never finds itself as the real compiler.
mkdir -p "$work/tools"
ln -s "$(command -v dirname)" "$work/tools/dirname"
if PATH="$here:$work/tools" NZ_GLSLC_REAL="" VULKAN_SDK="" "$BASH" "$wrapper" -o - "$work/tests/t.comp" \
    2>"$work/self.err"; then
    fail "with only itself on the PATH the wrapper should refuse"
fi
grep -q "aucun glslc réel" "$work/self.err" || { cat "$work/self.err" >&2; fail "the self-call was not refused for the right reason"; }
echo "glslc check: wrapper logic ok (pass-through, guarded copy, 32 concurrent compiles, no self-call)"

# --- the real compiler on ggml's own shader -----------------------------------
[ $# -ge 1 ] || exit 0
shaders="$1"
[ -f "$shaders/copy_to_quant.comp" ] || fail "no copy_to_quant.comp in $shaders"
command -v glslc >/dev/null || fail "no glslc on the PATH"
echo "glslc: $(glslc --version 2>&1 | head -n 3 | tr '\n' ' ')"
set_rows_rte=(-fshader-stage=compute --target-env=vulkan1.2 -O
    -DSET_ROWS=1 -DDATA_A_F32=1 -DB_TYPE=uint -DB_SIZE=32 -DD_TYPE=float -DFLOAT_TYPE=float
    -DRTE16=1)
mkdir -p "$work/real"
if glslc "$shaders/copy_to_quant.comp" -o "$work/real/straight.spv" "${set_rows_rte[@]}" \
    2>"$work/real/straight.err"; then
    echo "set_rows_f32_i32_rte, straight: compiles (this glslang keeps one RoundingModeRTE)"
else
    echo "set_rows_f32_i32_rte, straight: FAILS, as expected on glslang >= 16.7.0:"
    sed 's/^/    /' "$work/real/straight.err"
fi
"$wrapper" "$shaders/copy_to_quant.comp" -o "$work/real/wrapped.spv" "${set_rows_rte[@]}" \
    2>"$work/real/wrapped.err" || { cat "$work/real/wrapped.err" >&2; fail "set_rows_f32_i32_rte does not compile through the wrapper"; }
[ ! -s "$work/real/wrapped.err" ] || { cat "$work/real/wrapped.err" >&2; fail "glslc wrote to stderr through the wrapper (vulkan-shaders-gen drops such a shader)"; }
[ -s "$work/real/wrapped.spv" ] || fail "no SPIR-V written through the wrapper"
echo "set_rows_f32_i32_rte through the wrapper: compiles, $(wc -c <"$work/real/wrapped.spv") bytes of SPIR-V"
