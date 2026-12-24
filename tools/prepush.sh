#!/usr/bin/env bash
# Everything a push needs and a script can do, in one command:
#
#   tools/prepush.sh             on a committed tree, before `git push`
#   tools/prepush.sh --install   once per clone: the pre-push hook below
#
# Only what the change touches runs, compared with origin/master:
# 1. Rust: formats both workspaces, then clippy with the CI's own flags.
#    Server: the Python suite. Web: the unit tests and the build.
# 2. When the phone app changed: runs every Kotlin test in RECORD mode, so the
#    reference images are redrawn by the run that checks everything else.
# 3. Lists what it rewrote, with before/after sheets of the images in
#    `build/prepush/images/`: LOOK at them, commit, and run it again (Gradle's cache
#    makes the second run short).
# 4. Nothing rewritten and every test green: the tree is stamped, and the hook
#    lets it through. The hook refuses a tree without a stamp.
#
# Why: on 2026-12-22 one push went out with a badly formatted file, then another
# with stale images. Each restarts the whole CI, ten workflows, for what this
# finds before the push.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
stamps="$(git rev-parse --path-format=absolute --git-common-dir)/nz-prepush"
key() { git rev-parse "$1:mobile" "$1:desktop" | sha256sum | cut -c1-40; }

case "${1:-}" in
    --install) git config core.hooksPath .githooks; echo "prepush: hook installed"; exit 0 ;;
    --check)
        rev="${2:?a commit}"
        # A tree that master already holds was checked by master's own run.
        git diff --quiet origin/master "$rev" -- mobile desktop && exit 0
        [ -e "$stamps/$(key "$rev")" ] && exit 0
        echo "prepush: this tree was never checked. Run tools/prepush.sh first." >&2
        exit 1 ;;
    "") ;;
    *) echo "usage: tools/prepush.sh [--install | --check <commit>]" >&2; exit 2 ;;
esac

if ! git diff --quiet HEAD -- mobile desktop || [ -n "$(git ls-files -o --exclude-standard mobile desktop)" ]; then
    echo "prepush: commit mobile/ and desktop/ first, the stamp is for a commit." >&2
    exit 2
fi

# Never `--all` in mobile: it would format the crates it borrows from desktop.
(cd mobile/rust && cargo fmt -p nz-core -p nz-ffi -p nz-droid-audio -p nz-viz-gl -p nz-bindgen)
(cd desktop && cargo fmt)
(cd server/native && cargo fmt)

touched() { ! git diff --quiet origin/master -- "$@"; }
rust=(mobile/rust desktop/crates webapp/appcore webapp/rhythm)
# Everything at once, and to the end whatever fails: ONE run says all there is
# to fix (a push that fails in CI says one thing at a time, half an hour apart).
logs=build/prepush/logs; rm -rf "$logs"; mkdir -p "$logs"
names=() pids=()
go() { local n="$1"; shift; ( "$@" ) > "$logs/$n.log" 2>&1 & pids+=($!); names+=("$n"); }
# measure.wasm is never committed: the one lying here may be of another branch.
web() { cd webapp && node measure/build.mjs && npm test && npm run build; }
# With clippy, the guards that read the sources: a second each, and they were found out by CI.
clippy() {
    cd mobile/rust && cargo clippy --workspace --all-targets --locked -- -D warnings \
        && cargo test --locked -p nz-core --test decode_guard --test borrow_guard
}
native() { cd server/native && cargo clippy --locked --all-targets -- -D warnings && cargo test --locked --no-default-features; }
touched neezer deezerpy tests && go server python tools/partest.py
touched webapp && go web web
touched "${rust[@]}" && go clippy clippy
touched server/native && go native native
touched mobile "${rust[@]}" && go android mobile/tools/kotlin-local.sh \
    testDebugUnitTest -Proborazzi.test.record=true --continue
red=0
for i in "${!pids[@]}"; do
    if wait "${pids[$i]}"; then echo "prepush: ${names[$i]} ok"; else
        red=1; echo "prepush: ${names[$i]} FAILED, $logs/${names[$i]}.log"
        grep -E "^not ok|^(FAIL|ERROR)|FAILED$|^e: |^error" "$logs/${names[$i]}.log" | sort -u | head -20 || true
    fi
done

# A redrawn image nobody could tell from the old one (no channel moves by more
# than 4 of 255: rounding of the glass) is put back, never committed.
git diff --name-only -- mobile/android/screenshots | while IFS= read -r png; do
    git show "HEAD:$png" | python3 -c '
import sys
from PIL import Image, ImageChops
a, b = Image.open(sys.stdin.buffer).convert("RGB"), Image.open(sys.argv[1]).convert("RGB")
sys.exit(a.size != b.size or max(top for _, top in ImageChops.difference(a, b).getextrema()) > 4)
' "$png" && git checkout -q -- "$png"
done || true

changed="$(git status --porcelain -- mobile desktop | cut -c4-)"
if [ -z "$changed" ] && [ $red = 0 ]; then
    mkdir -p "$stamps"; touch "$stamps/$(key HEAD)"
    echo "prepush: ready to push."
    exit 0
fi
[ -n "$changed" ] || exit 1
echo "prepush: rewritten, to look at and commit:"; echo "$changed"
out=build/prepush/images; rm -rf "$out"; mkdir -p "$out"
while IFS= read -r png; do
    case "$png" in *.png) ;; *) continue ;; esac
    git show "HEAD:$png" > "$out/before.png" 2>/dev/null || cp "$png" "$out/before.png"
    python3 - "$out/before.png" "$png" "$out/$(basename "$png")" <<'PY'
import sys
from PIL import Image
a, b = (Image.open(p).convert("RGB") for p in sys.argv[1:3])
sheet = Image.new("RGB", (a.width + b.width + 16, max(a.height, b.height)), (200, 0, 0))
sheet.paste(a, (0, 0)); sheet.paste(b, (a.width + 16, 0)); sheet.save(sys.argv[3])
PY
done <<< "$changed"
rm -f "$out/before.png"
exit 1
