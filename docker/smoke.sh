#!/usr/bin/env bash
# Smoke test of a built image: what a container must be able to do before it is
# worth publishing. The Docker workflow runs it on every build; it runs just as
# well locally:
#
#   docker build -t neezer:dev . && docker/smoke.sh neezer:dev
#
# A build that succeeds proves the Dockerfile ran. It says nothing about whether
# ffmpeg still has the filters the analysis drives, whether the SPA made it into
# the package, whether the entrypoint still bootstraps the admin, or whether the
# server answers at all — each of which a green build has shipped broken before
# in some project, and none of which a user can see until they pull it.
set -euo pipefail

IMAGE="${1:?usage: docker/smoke.sh IMAGE}"
# Seconds to wait for a boot. Under QEMU (the arm64 image on an amd64 runner,
# DOCKER_DEFAULT_PLATFORM=linux/arm64) a boot is several times slower.
BOOT_WAIT="${SMOKE_BOOT_WAIT:-60}"

fail() { echo "SMOKE FAIL: $*" >&2; exit 1; }
step() { echo "== $*"; }
inside() { docker run --rm --entrypoint "$1" "$IMAGE" "${@:2}"; }

step "runs as the unprivileged user"
[ "$(inside id -u)" = "1000" ] || fail "the container does not run as uid 1000"

step "ffmpeg has every filter and encoder the app drives"
filters="$(inside ffmpeg -hide_banner -filters)"
# analysis.py (aspectralstats, ebur128, ametadata, lowpass) and edges.py
# (silencedetect); aresample is what every -ar conversion inserts.
for f in aspectralstats ebur128 ametadata lowpass silencedetect aresample; do
    grep -qw "$f" <<<"$filters" || fail "ffmpeg lacks the $f filter"
done
encoders="$(inside ffmpeg -hide_banner -encoders)"
# default.conf transcodes to Opus; FLAC for the party and exports; MP3 and AAC
# for exports and the share sheet.
for e in libopus flac libmp3lame aac; do
    grep -qw "$e" <<<"$encoders" || fail "ffmpeg lacks the $e encoder"
done
# Listing an encoder is not writing a file somebody can play back: every format
# the app hands out, written with the app's own muxer options, then read again.
inside sh -euc '
    cd /tmp
    make() { ffmpeg -v error -nostdin -f lavfi -i "sine=frequency=440:duration=1" "$@"; }
    make -c:a libopus -b:a 64k -vbr on -f ogg -y t.opus
    make -c:a flac -sample_fmt s16 -f flac -y t.flac
    make -c:a libmp3lame -b:a 320k -f mp3 -y t.mp3
    make -c:a aac -b:a 256k -movflags +frag_keyframe+empty_moov -f mp4 -y t.m4a
    for f in t.opus t.flac t.mp3 t.m4a; do
        ffmpeg -v error -nostdin -i "$f" -f null - || { echo "cannot read back $f" >&2; exit 1; }
    done
' || fail "ffmpeg cannot write and read back the formats the app serves"

step "the YouTube fallback has its JavaScript runtime"
# yt-dlp solves YouTube's player challenges in Deno; without it a first play
# of a YouTube track fails for some videos only, which is the worst way to fail.
inside deno eval 'console.log(6 * 7)' | grep -qx 42 || fail "deno does not run"

step "the Python side is complete, and the build tools are gone"
docker run --rm -i --entrypoint python "$IMAGE" - <<'EOF' || fail "python checks"
import importlib.util
import os

import gunicorn, numpy, onnxruntime, psycopg2  # noqa: F401 - the extras
import neezer.web  # noqa: F401 - the app itself
import neezer.webui as webui

dist = os.path.join(os.path.dirname(webui.__file__), "dist")
assert os.path.isfile(os.path.join(dist, "index.html")), "the SPA is not installed"
wasm = [n for _r, _d, files in os.walk(dist) for n in files if n.endswith(".wasm")]
assert any(n.startswith("rhythm") for n in wasm), f"no rhythm analyser in {wasm}"

from neezer.deezer import embedding
assert embedding.available(), "the embedding extractor reports itself unavailable"

from neezer.deezer import youtube
assert youtube.installed(), "the YouTube fallback reports itself unavailable"

from neezer import native
assert native.status()["state"] == "active", f"the compiled module: {native.status()}"
assert native.tracks_json([], []) == b"[]" and native.gzip(b"x")[:2] == b"\x1f\x8b"

for tool in ("pip", "setuptools", "wheel"):
    assert importlib.util.find_spec(tool) is None, f"{tool} is still in the venv"
print("python: ok")
EOF

step "the server still loads without its compiled module"
docker run --rm -i -e NEEZER_NATIVE=0 --entrypoint python "$IMAGE" - <<'EOF' || fail "NEEZER_NATIVE=0"
import neezer.web  # noqa: F401
from neezer import native

assert native.status()["state"] == "off", native.status()
assert native.gzip(b"x")[:2] == b"\x1f\x8b"
EOF

step "boots, bootstraps the admin, serves the SPA and the Subsonic API"
password="smoke-$RANDOM$RANDOM$RANDOM"
cid="$(docker run -d -p 127.0.0.1::5722 \
    -e DATABASE_URI=sqlite:////data/db/smoke.db \
    -e NEEZER_ADMIN_USER=smoke \
    -e NEEZER_ADMIN_PASSWORD="$password" \
    "$IMAGE")"
cid2=""
cleanup() {
    status=$?
    if [ "$status" -ne 0 ]; then
        echo "---- container log (last 60 lines) ----" >&2
        docker logs --tail 60 "$cid" >&2 || true
        if [ -n "$cid2" ]; then
            echo "---- restarted container log (last 60 lines) ----" >&2
            docker logs --tail 60 "$cid2" >&2 || true
        fi
    fi
    [ -z "$cid2" ] || docker rm -f "$cid2" >/dev/null 2>&1 || true
    docker rm -fv "$cid" >/dev/null 2>&1 || true
}
trap cleanup EXIT

mapping="$(docker port "$cid" 5722/tcp)"
port="$(sed -n '1s/.*://p' <<<"$mapping")"
[ -n "$port" ] || fail "no host port was published: $mapping"
base="http://127.0.0.1:$port"
for _ in $(seq 1 "$BOOT_WAIT"); do
    if curl -fsS -o /dev/null "$base/app/" 2>/dev/null; then
        break
    fi
    [ "$(docker inspect -f '{{.State.Running}}' "$cid")" = "true" ] \
        || fail "the container exited during startup"
    sleep 1
done

# Output is captured before it is searched, never piped into `grep -q`: grep
# exits at its first match, the writer then dies of SIGPIPE, and pipefail
# turns a match into a failure.
page="$(curl -fsS "$base/app/")" || fail "/app/ did not answer"
grep -qi "<html" <<<"$page" || fail "/app/ does not serve the SPA"

ping="$(curl -fsS "$base/rest/ping.view?u=smoke&p=$password&c=smoke&v=1.16.0&f=json")"
grep -q '"status": *"ok"' <<<"$ping" || fail "the admin cannot log in: $ping"

refused="$(curl -fsS "$base/rest/ping.view?u=smoke&p=wrong&c=smoke&v=1.16.0&f=json")"
grep -q '"status": *"failed"' <<<"$refused" || fail "a wrong password was accepted: $refused"

logs="$(docker logs "$cid" 2>&1)"
grep -q "Created admin user 'smoke'" <<<"$logs" \
    || fail "the entrypoint did not report creating the admin"

step "healthy"

# UPGRADING JUST WORKS. A server whose compose file or .env still carries the
# documented placeholder password (and whose real password was changed in the
# UI long ago) must start again on its existing /data, not restart-loop: the
# placeholder is refused only when it would CREATE the account.
step "an existing server whose environment still says 'changeme' starts again"
docker stop "$cid" >/dev/null
cid2="$(docker run -d -p 127.0.0.1::5722 --volumes-from "$cid" \
    -e DATABASE_URI=sqlite:////data/db/smoke.db \
    -e NEEZER_ADMIN_USER=smoke \
    -e NEEZER_ADMIN_PASSWORD=changeme \
    "$IMAGE")"
port2="$(sed -n '1s/.*://p' <<<"$(docker port "$cid2" 5722/tcp)")"
[ -n "$port2" ] || fail "no host port was published for the restarted container"
for _ in $(seq 1 "$BOOT_WAIT"); do
    curl -fsS -o /dev/null "http://127.0.0.1:$port2/app/" 2>/dev/null && break
    [ "$(docker inspect -f '{{.State.Running}}' "$cid2")" = "true" ] \
        || fail "the restarted container exited: the placeholder password locked out an existing server"
    sleep 1
done
ping2="$(curl -fsS "http://127.0.0.1:$port2/rest/ping.view?u=smoke&p=$password&c=smoke&v=1.16.0&f=json")"
grep -q '"status": *"ok"' <<<"$ping2" || fail "the existing admin lost its password on restart: $ping2"
logs2="$(docker logs "$cid2" 2>&1)"
grep -q "placeholder" <<<"$logs2" || fail "the entrypoint did not warn about the placeholder password"
step "upgrade path ok"
