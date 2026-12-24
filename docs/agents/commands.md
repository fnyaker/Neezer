# Commands: tests, benches, builds

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).


```sh
# Python tests (no network). Discovery is driven by tests/__init__.py load_tests.
python -m unittest                                   # whole suite (~55s serially)
python -m unittest tests.test_deezer                 # one module
python -m unittest tests.test_webui.SomeClass.test_x # one test
# The 2026-11 discovery/history/mood/share lots, together (all offline):
python tools/partest.py tests.test_genre_radio tests.test_history tests.test_moods \
    tests.test_playlist_recs tests.test_playlist_share
python tools/partest.py tests.test_recap tests.test_playlist_folders tests.test_playlist_collab_core
                                                     # the 2026-11 recap / folders / collaborative core lots
python tools/partest.py tests.test_invites tests.test_admin_users tests.test_onboarding \
    tests.test_onboarding_import
                                                     # invites, guarded accounts, artist onboarding, account/import
python -m unittest tests.net.suite                   # network tests (hit real services; weekly in CI)

# Same suite across processes, 3 300 tests in ~8 min on 4 busy cores. Takes the same test ids. What CI runs.
python tools/partest.py                              # whole suite
NEEZER_HOSTILE=all python -m unittest tests.test_hostile_input   # every hostile value on every route (~95 s)
python tools/partest.py -j8 tests.test_webui
python tools/partest.py --coverage && coverage combine
NS_REQUIRE_FFMPEG=1 python tools/partest.py          # fail, don't skip, if ffmpeg is missing
NS_REQUIRE_NATIVE=1 python tools/partest.py          # the same for the compiled module (native.md)

# The upgrade path on the engines production runs (PostgreSQL/MySQL). Each case
# drops EVERY table of the named database, so the name must contain "test".
pip install -e .[postgresql]                         # or .[mysql]; MySQL 8's
                                                     # caching_sha2 also needs `cryptography`
NEEZER_TEST_DATABASE=postgresql://postgres:postgres@localhost:5432/neezer_test \
    python -m unittest tests.test_schema_external
NEEZER_TEST_DATABASE=mysql://neezer:neezer@localhost:3306/neezer_test \
    python -m unittest tests.test_schema_external
NS_REQUIRE_DATABASE=1 NEEZER_TEST_DATABASE=... python -m unittest tests.test_schema_external
                                                     # fail instead of skip without a URI (what CI sets)

# Before EVERY push that touches mobile/ or desktop/ (once per clone: --install, a
# pre-push hook that refuses a tree never checked). Formats, runs the Kotlin tests in
# record mode, clippy, the server and web suites, ALL AT ONCE and to the end whatever
# fails, then puts before/after sheets of each redrawn image in build/prepush/images/: look,
# commit, run again. A script's work is never done by hand: a forgotten image costs a
# whole CI round (two in one hour on 2026-12-22).
tools/prepush.sh [--install]

# Dev install (a project .venv is expected)
pip install -e . && pip install lxml coverage        # == ci-requirements.txt

# Run the server
neezer-server                                     # serves on :5722
export FLASK_APP="neezer.web:create_application()"; flask run   # backend dev server

# Web UI (Svelte SPA)
cd webapp && npm install && npm run build            # -> neezer/webui/dist (gitignored)
cd webapp && npm run dev                             # hot reload; proxies /api -> localhost:5000
cd webapp && npm test                                # node --test: the shipped rhythm analyser on real audio, the animation core against
                                                     # its JavaScript oracles, the catalogue/skins/drivers, the genre trainers, the cover loader.
                                                     # No test framework — but run the npm install above first: the modules under
                                                     # test reach svelte/store via stores.js, and a pretest guard says so in one line.
cd webapp && node --test test/genre_station.test.mjs test/pan.test.mjs test/lyriccard.test.mjs
                                                     # the pure rules of the station context, mono/pan law and lyric card
cd webapp && npm run wasm                            # rebuild rhythm.wasm + rhythm-simd.wasm from webapp/rhythm, appcore.wasm from
                                                     # webapp/appcore and trainer.wasm + trainer-simd.wasm from webapp/trainer (Rust,
                                                     # target wasm32-unknown-unknown). All five binaries are COMMITTED; npm test
                                                     # fails if they were not built from the sources next to them.
cd webapp/appcore && cargo test --release            # the app core's own unit tests (folding, the estimators' edge cases)
cd webapp/trainer && cargo test --release            # the genre trainer's (artist folds never split an artist, a seed repeats a run)
cd webapp && node test/eval/rhythm-eval.mjs          # the analyser on 28 arranged records with ground truth (beats, kicks, tempo, drops)
cd webapp && node test/eval/family-eval.mjs          # ...which genre the live classifier names on each ([--explain <id>] rule by rule,
                                                     # [--features] the descriptors): analysed once, cached, the rules replayed in JS
cd webapp && node test/rhythm/run.mjs                # ...and end to end in headless Chromium: AudioWorklet, delivery, timing
cd webapp && node test/rhythm/run.mjs --trim -60     # ...on a (simulated) short output path: the automatic look-ahead at work
cd webapp && node test/party/run.mjs [--fmt flac]    # listen party end to end: real server, host + guest, clicks detected on what
                                                     # each one PLAYS, scored on the shared wall clock (seek, pause, skip)
cd webapp && node test/remote/run.mjs [--phone] [--shots <dir>]   # remote control end to end: real server, owner + controller
cd webapp && node test/devices/run.mjs [--shots <dir>]   # « Appareils »: PC and phone of one account, both directions, restart, cut
cd webapp && node test/devices/sync.mjs                  # what a PC changes (heart, playlist) reaches the phone in front, nothing behind
cd webapp && node test/cast/run.mjs [--shots <dir>]      # « Diffuser »: a phone drives a 1920x1080 page opened by its link, /tv code, no Opus
cd webapp && node test/scan/run.mjs [--shots <dir>]      # the QR code of /tv read off its own picture: link (signed in, out, tab open, Android page), camera, photo
                                                     # (make a link in the sheet, claim it, drive, drop the network, cut)
cd webapp && node test/onesource/run.mjs [fake] [--phone]   # a server led by YouTube alone (or fake.py), every screen: no spinner left, no broken
                                                     # picture, no word « Deezer », hearts kept, titles heard, offline, « Diffuser » (SHOTS=<dir>)
cd webapp && node test/render/run.mjs --world piano --genre frenchcore --bpm 200   # render bench: contact sheet in test/render/out/
cd webapp && node test/render/run.mjs --size 480x270   # the whole catalogue, one sheet per world, for a visual audit
cd webapp && node test/render/run.mjs --check        # every world, held to the picture contracts (headless Chromium, no GPU needed)
cd webapp && node test/render/run.mjs --strip        # the players' bar strip, photographed over the blurred cover; prints the
                                                     # share of the canvas carrying alpha, its top/bottom rows, the exact colour
                                                     # and the SwiftShader cost (--eco / --light for the other grades)
cd webapp && node test/layout/run.mjs               # the screens held to one another: first title above the mini player at 360x740, one-line actions,
                                                     # title scale, cards, Retour, contrasts in three themes, layout shift in Réglages (~3 min)
cd webapp && node test/wide/run.mjs                 # big screens: the docked player at nine windows (1280 to 3840, zooms included), one instance, sound kept
                                                     # across the threshold, title-to-action distance, Nouveautés as a grid
cd webapp && node test/ui/run.mjs                    # the lists' main-thread cost in Chromium on a 8000-track library (needs npm run build):
                                                     # open the favourites, type into them, sort, open a 4000-track playlist
cd webapp && node test/queue/run.mjs [--phone]       # the queue's editing in headless Chromium on a 4000-track queue: drag a row (mouse, or real touch
                                                     # events), drag to the far end with the list scrolling under the finger, the keyboard, clear
                                                     # (`--phone` is what CI runs)
cd webapp && node test/benches.mjs screens|audio|server|weekly|<bench> [--lanes n]   # what CI runs, one or all, red lines at the end
cd webapp && node test/theme/run.mjs                 # the sleeve change is a 600 ms walk, not a cut: accent at 60 Hz, no
                                                     # uncovered ground on one or two skips, reduced-motion;
                                                     # DIST=<dir> serves a build made elsewhere so it never replaces neezer/webui/dist
cd webapp && node test/swipe/run.mjs                # touch events with the finger's own clock: sheet, cover strip, row « lire ensuite », recap
cd webapp && node test/align/run.mjs                # left edges (panel, player, track table), counts said once, wrapped facts, toasts, a leaving notice, Papier's job cards
cd webapp && node test/glass/run.mjs                # the ONE glass ladder (3 tiers): contrast >= 4.5:1 on 57 surfaces, one
                                                     # backdrop-filter at a time, zero in eco/reduced transparency, cost per surface
cd webapp && node test/lyrics/run.mjs               # the lyrics view in its two shapes: the wide player's separated column is NOT a
                                                     # card (transparent, no frame) and its current AND past/future lines keep 4.5:1
                                                     # on the painted backdrop, over a white and a black sleeve, in the three themes;
                                                     # the narrow player's card tab and the phone's sheet keep their glass
cd webapp && node test/vizstrip/run.mjs             # the visualizer strip's real height: 56 px desktop / 44 below / 40 mobile,
                                                     # canvas fills it, no overlap with the transport, the footer or the thumbs;
                                                     # and its picture on the three themes + reduced motion + no-WebGL2: alpha 0
                                                     # outside the capsules, one theme accent inside, backdrop identical, >= 3:1
                                                     # contrast, a live custom accent, and no canvas at all in eco
cd webapp && node test/backdrop/run.mjs              # the app's ground behind all seven routes: ONE blurred sleeve, 0 backdrop-filter,
                                                     # under the content, a 640 ms fade on a skip, one cover load, eco (no image,
                                                     # data-eco), contrast over a white sleeve, and a title with NO art taking
                                                     # the ground away with no pageerror; SHOTS=<dir> for PNGs, DIST=<dir> as above
cd webapp && node test/shell/run.mjs                 # the shell as a person meets it: toasts leaving, header bands, unknown address, menu at the
                                                     # edge, recovery after a cut, first frame, touch targets, long press… (ONLY=toast,menu SHOTS=<dir> DIST=<dir>)
cd webapp && node test/volume/run.mjs                # the player bar's volume: 8 px track, 22 px thumb centred (0.00 px), 44 px
                                                     # target, 14 % click -> 0.14, keyboard/mute, 1920/1440/1280/1181/641/390
cd webapp && node test/gain/run.mjs                  # volume normalization on the graph the browser builds: the first title AND
                                                     # the one after a skip carry their own ReplayGain (-10 / -20 dB -> 0.676 /
                                                     # 2.138, i.e. 10 dB apart), off = unity, an unknown gain never invented
cd webapp && node test/mobile/run.mjs                # the phone shell at 360/390/639/640/641 px: no sideways overflow, tab bar 64 + mini
                                                     # player 64 floating 8 above it, the library tab, the full-screen player, the theme kept
                                                     # (needs npm run build; PLAYWRIGHT=/path/to/playwright-core CHROMIUM=/usr/bin/chromium)
cd webapp && node test/screens/run.mjs               # the judge's web references: the ten screens of mobile/tools/judge/reference/ at the
                                                     # emulator's own dp size (411x866 @2.625), same seeded library as the phone (needs npm run build)
cd webapp && node test/screens/run.mjs --check       # every reference is present (no browser, no build)
python mobile/tools/judge/precheck.py <evidence>     # the judge's countable checks on a mobile-journey-evidence directory: one line per
                                                     # check, `precheck: ok=<n> fail=<n>`, exit 0 whatever the result
gh run download <run-id> --name mobile-journey-evidence --dir /tmp/judge-<n>   # the artifact the judge reads (14 days)
mobile/tools/rust-tests.py [--lanes 2]                        # the core's `cargo test --workspace`, its binaries side by side (what CI runs)
ANDROID_SDK_ROOT=<sdk> mobile/tools/kotlin-local.sh          # compile + JVM tests + goldens without the NDK (~10 min; Gradle args as arguments)
gradle -p mobile/android :feature:nowplaying:recordRoborazziDebug -PskipRust   # re-record the T3 goldens committed under
                                                     # mobile/android/screenshots (verification is `-Proborazzi.test.verify=true`, what the `apk` job runs)
cd webapp && node test/player/run.mjs                # the sleep timer and the podcast speed on the audio elements the browser really plays (a fake page clock)
cd webapp && node test/flow/run.mjs                  # the Flow on a 390 px phone: one tap on « Suivant » moves ONE title, the strip's centre cover is the title playing, a next is always queued
cd webapp && node test/flowfade/run.mjs              # Flow/album left to play with the crossfade on, fast and slow link (heads): the screen names the title heard and its own length (rails + lock screen, never a head's 6 s), one tap = one title, every end and skip overlaps
cd webapp && node test/output/run.mjs                # the audio path: routed by the full-screen player, the fault simulated (the element's clock 8% fast): convicted
                                                     # in one window, DIRECT on a fresh element and a fresh context, retried at a track change, forgotten when clean
cd webapp && node test/explore/run.mjs [--phone]     # the Explore screen: front page, into a genre, play a chart, back (Deezer's answers put in by the test)
cd webapp && node test/panel/run.mjs [--desktop]     # what is under the full-screen player: the swipe up (touch events), the desktop tab
cd webapp && node test/slider/run.mjs                # the one slider: the value at once, the thumb damped, stops, keyboard, reduced motion
cd webapp && node test/eq/run.mjs                    # the equalizer card: the saturation forecast's words follow the SETTINGS (a
                                                     # boosted curve, « Plat », the switch), « Gain automatique » leaves the live
                                                     # limiter at 0, the lamp only when it works, nothing set = no limiter at all;
                                                     # no fader moves (0 px) as the words come and go, 1280 and 390; phone
                                                     # rows: a vertical swipe scrolls, a sideways drag/tap sets (SHOTS=<dir>)
cd webapp && node test/presets/run.mjs               # the presets in the account, two devices and the real server: the upgrade doubles
                                                     # nothing, a deletion stays, offline waits; one request per visit and per change;
                                                     # the card's height with 0, 3, 50 presets, the sheet at 1280/390/320 (SHOTS=<dir>)
cd webapp && node test/repeat/run.mjs               # repeat one / all on a 4 s track: an ARCHIVED file served by the real server (byte ranges,
                                                     # tools/perf_api.py --audio) and a live first-play stream, with the trim and the crossfade:
                                                     # every pass reaches its end, none jumps back from the middle, no dead air
cd webapp && node test/prefetch/run.mjs             # the next track's preload on a 16 and a 64 KB/s link (CDP): the whole-file preload never
                                                     # costs the playing track (≤ 1.10×), the HEAD case taps when the head has landed and measures
                                                     # tap → sound, the hole at the hand-over and the stream requests; HEAD=1 runs the head case alone
cd webapp && node test/prefetch/run.mjs --depth 2   # ...at depth 2 (`cache.prefetchCount`, default 1) and with a third tap 8 s after the hot one:
                                                     # what a deeper preload buys on the track after next, and what it costs in link; `--head 0`
                                                     # aborts every /head request, the control that says what the head itself buys
                                                     # (`--depth 1` and `--depth 2`, KBPS=16 then KBPS=0, are lot 6's measured table)
cd webapp && node test/skip/run.mjs                 # a crossfaded skip in a HIDDEN page whose timers are throttled (the phone behind a car
                                                     # radio): the next track must be heard at once, graph and direct paths
cd webapp && node test/gainramp/run.mjs             # what is HEARD at a pause and at a change of title, on the graph's output (one sine per
                                                     # title, a DFT per 128-frame quantum): softened pause/play are ramps (0.75 s), a skip
                                                     # mid-fade never steps a title's gain, 6 × « Suivant » = 1 stream served, no jump under a heavy
                                                     # render either; ONLY=B|C|D|E
cd webapp && node test/offline/run.mjs              # downloads kept by the Android app: an old Blob moved in byte for byte, played off
                                                     # /__nsoffline/, a new download, the Réglages list (a stand-in app; needs npm run build)
cd webapp && node test/clicks/run.mjs               # what a click costs before the screen answers (Event Timing, 4x CPU throttle): the
                                                     # nav, opening and closing the full-screen player; PHONE=1, PROFILE="<action>" for
                                                     # its heaviest functions (build with `npx vite build --minify false` to read them)
cd webapp && node test/motion/run.mjs                # the motion table (docs/agents/transitions.md) on the real app, 1440×900 and
                                                     # 390×844 × full / reduced / eco: the tokens resolve to the plan's numbers, the
                                                     # eco guard (getAnimations() empty after a .btn hover AND a .btn toggle, a
                                                     # [data-motion="status"] spinner still 1 s), the CSS expressions lib/motion.js
                                                     # emits (calc() slides, a veil's color-mix), then every lot's
                                                     # scenarios/<lot>.mjs — each file on its own page, the same requests in the
                                                     # three levels. VIEWPORT=390, FILES=home-search, ONLY=full (one level),
                                                     # SELFTEST=1 (the canary: a fetch added at full motion MUST fail the request
                                                     # check), SHOTS=<dir>, DIST=<dir>, PYTHON=<venv python>
cd webapp && node test/vizdirect/run.mjs [FADE=1]   # the animations on the DIRECT output through pauses, skips and a reopening: they
                                                     # must still hear the music (the copy's dead-track bug)
cd webapp && node test/download/run.mjs              # a playlist downloading on a shared 256 kbit/s link (LINK=bytes/s) while a track is
                                                     # launched: it must start as fast as on an idle link, play without a stall, and the downloads finish
cd webapp && node test/import/run.mjs [--phone]       # a shared playlist link: pasted into the search, read, played, kept
                                                     # (`--phone`: every action and chip on a 412 px screen — the other CI bench)
cd webapp && node test/share/run.mjs                # sharing a TRACK as a link: the sheet opens on Lien (1 GET, 0 waveform,
                                                     # 0 gain, 1 POST), a guest page with OG/oEmbed/twitter tags, 0 audio bytes
                                                     # before play, Opus stream, embed mode, 390 px, Settings revoke (needs a build)
cd webapp && node test/wire/run.mjs                 # the WIRE CONTRACTS (docs/parity/): each action's requests as the server got them
cd webapp && node test/wire/run.mjs --shard 2/4      # one CI shard: every 4th action from the 2nd (round-robin)
                                                     # match test/wire/contracts/<area>/<action>.json; --update re-records,
                                                     # --only <area>/<action> runs one. The native half: cargo test -p nz-core --test wire_<area>
cd webapp && node test/requests/run.mjs             # what playing costs in requests: a track the server refuses (Deezer off) is
                                                     # retried at a human pace, not 70 times a second; a missing cover is asked once
cd webapp && node test/fullscreen/run.mjs           # the desktop full-screen player from 641x900 to 1920x1080: every control on screen,
                                                     # inside its column, the title readable at 641-800, and the element a click at its centre lands on
                                                     # (the four browser tests above start tools/perf_api.py --serve; PYTHON=<venv python>, SHOTS=<dir> keeps pictures)
cd webapp && node test/failure/run.mjs               # an API 500/offline says its cause and offers Réessayer (one click = one request),
                                                     # menus ⋯ work from the keyboard, rows are 44 px on touch / 40 px with a mouse
cd webapp && node test/menu/run.mjs                  # the contextual menu on every surface: right-click / Shift+F10, items per surface,
                                                     # Escape + focus back, 0 request per open (16 surfaces, 1280×900 and 390×844)
cd webapp && node test/playlist/run.mjs              # a playlist's own gestures: remove from a title's menu + undo (sorted view too), suggestions
                                                     # as titles, the order shuffled for good + undo, resumed from another device; desktop and phone

cd webapp && node test/load/run.mjs                  # what each gesture COSTS (requests, KB, SQL, layouts, nodes, heap) against
                                                     # test/load/budget.json; --record rewrites it. CPU is printed, never a verdict
cd webapp && node test/recap/run.mjs                 # the recap stories: 2 requests cold / 1 warm / 0 per card, 9 cards maximum,
                                                     # share poster 1080x1350 + real PNG download, 390/360/641/1440 px, auto-advance,
                                                     # all states and privacy; needs a build (DIST=/tmp/... for one outside dist)
cd webapp && node test/onboarding/run.mjs            # invitation -> public page -> account -> artists -> account step: 1 public inspect,
                                                     # 1 redemption POST, 36 tiles, 1 search GET, 1 like POST + 2 neighbours, the
                                                     # refresh, the 3 skippable options, 390/1440, and the no-artist escape on a 0-track server
cd webapp && node test/admin/run.mjs                 # Réglages → Utilisateurs on 200 accounts and 20 invites: 1 users + 1 invites GET,
                                                     # 1 GET per search/page, 1 POST/PATCH/DELETE per mutation, the once-shown link,
                                                     # the last-admin 409, the member's 0 request + 403, 390/641/1280 geometry
cd webapp && node test/late/run.mjs [--only name]     # answers held until the person moved on: replace, radio, session, show, hearts, pending, podcasts, studio, training, worker, onboarding
cd webapp && node test/door/run.mjs [--fuzz-only]      # the full-screen player always opens: exceptions while it is built, then a seeded walk (SEEDS, STEPS, SHOTS, VERBOSE; the log names every step)
cd webapp && node test/podcast/run.mjs               # a show with chapters and transcripts: 0/1/0 chapter requests, 1 panel GET,
                                                     # 0 per segment, 200 lines, a hit seek, 1 poll per 10 s, the 100-chapter sheet,
                                                     # 390/641/1440 and the admin mark/progress card

cd webapp && npm run build && node test/bughunt/run.mjs   # LA CHASSE (plan-bughunt, B1): every screen, every element the
                                                     # accessibility tree names, classified; report in test/bughunt/out/
                                                     # (~20 min, 32 écrans ; exit 1 s'il reste un bug bloquant)
cd webapp && node test/bughunt/run.mjs --only '#/settings/apparence' --out /tmp/bh   # one screen, throwaway report
cd webapp && node test/bughunt/run.mjs --max-minutes 5 --max-clicks 100   # a smoke pass (80 % de couverture, `stopped=budget`)
cd webapp && node test/bughunt/stress.mjs             # the owner's three scenarios alone (burst, settings, session)
mobile/tools/bughunt/explore.sh --serial emulator-5580   # the NATIVE hunt (B2): boot, sign-in, the walk, the report — GitHub
                                                     # Actions only (this worker has no /dev/kvm), `bughunt.yaml` native job

# Desktop app (GPUI, desktop/): Omarchy Linux only, its own Cargo workspace
cd desktop && cargo run -p neezer-desktop            # the window (debug); Ctrl+Q quits
cd desktop && cargo build --release                  # -> target/release/{neezer-desktop,neezer-transcribe}
cd desktop && cargo test --workspace                 # the workspace suite (what CI runs)
cd desktop && cargo fmt --all --check
cd desktop && cargo clippy --workspace --all-targets -- -D warnings
cd desktop && xvfb-run -a ./target/debug/neezer-desktop --self-test-quit-after-first-frame
                                                     # headless: prints first_frame_ms=<n> after the first painted
                                                     # frame, then quits (what the desktop workflow runs)
cd desktop && cargo run -p nz-transcribe -- --version   # the linked whisper.cpp build (Vulkan included)
VULKAN_SDK=/path/to/vulkan-headers cargo build -p nz-transcribe   # whisper.cpp's CMake needs the Vulkan HEADERS,
                                                     # not only the loader (Arch: vulkan-headers + shaderc)
desktop/tools/build_engine_variants.sh --release      # the x86-64-v3 and x86-64-v4 engine children,
                                                     # `neezer-transcribe-v3` / `-v4`, beside the floor one:
                                                     # one cargo build each into target/engine-<level> with
                                                     # desktop/.cargo/engine-<level>.toml (cargo builds one
                                                     # copy of a dependency per graph). `v3`/`v4` as arguments
                                                     # to build only some of them.
cd desktop && cargo build --release && target/release/neezer-transcribe engine-program
                                                     # which engine child THIS CPU gets, one line: -v4 on
                                                     # AVX512F/CD/BW/DQ/VL, else -v3 on AVX2+FMA+F16C, else
                                                     # the floor binary
desktop/tools/check_cpu_floor.sh desktop/target/release/neezer-transcribe
                                                     # every floor at once: each binary's census, each child's
                                                     # ggml OWN objects gated at its level (v2/v3/v4), the floor
                                                     # binary transcribing under an emulated Nehalem
                                                     # (`qemu-user`; NZ_WHISPER_MODEL + NZ_WHISPER_AUDIO for
                                                     # the speech, the crate's fixtures), each child natively,
                                                     # then the dispatch under Nehalem/Haswell/Skylake-Server.
                                                     # A ggml built with -march=native SIGILLs here in a second.
cd desktop && cargo clean -p whisper-rs-sys && cargo build -p nz-transcribe
                                                     # after editing desktop/.cargo/config.toml: cargo does not
                                                     # rebuild a dependency for a build-script environment change,
                                                     # so an old target/ keeps the old instruction set once more

# Deezer CLI
neezer-cli deezer login-test                      # check the ARL works
neezer-cli deezer import <deezer-url|track|album|playlist <id>>
neezer-cli deezer sync                            # import playlists/favorites/new releases
neezer-cli deezer measure-verdicts                # our spectral code against ffmpeg's, by verdict; read-only, 15 min at most
neezer-cli audit list [-n 50]                        # the durable admin trail, newest first
neezer-cli deezer lyrics [--overwrite] [--limit N]  # archive synced lyrics for archived tracks
neezer-cli podcast chapters [--force] [--urls] [--limit N]  # extract chapters from archived podcast
                                                     # episodes (sidecar/tags, optionally publisher URL); resumable
neezer-cli podcast transcribe --episode <id>          # queue one archived episode (manual priority; repeatable)
neezer-cli podcast transcribe --all [--limit N]       # queue the backlog of marked shows (budgeted, resumable)
neezer-cli podcast transcribe --status                # queue counts, active progress, causes and budget
neezer-cli podcast transcribe --stop [--episode <id>] # stop queued/running work
neezer-cli transcribe rebuild [--limit N]             # recreate the DB index from the .transcript.json sidecars
python -m unittest tests.test_transcribe              # fake whisper.cpp, fake ffmpeg, real SQLite
NS_WHISPER=1 NS_WHISPER_BIN=/usr/local/bin/whisper-cli NS_WHISPER_MODEL=/models/ggml-small.bin \
    NS_WHISPER_AUDIO=/tmp/opencode/extrait-60s.wav \
    python -m unittest tests.test_transcribe.RealEngineTestCase   # opt-in, real engine, real speech
neezer-cli deezer analyze [--force] [--limit N] [--workers N]  # measure tempo + style for archived tracks
neezer-cli deezer bpm-audit [--limit N]             # Deezer's published BPM against the files' measured tempo, per style
python tools/tempo_eval.py --render /tmp/tempo          # the server's file tempo on the 28 arranged records + beatless tones
python tools/perf_api.py [--tracks 20000] [--serve] [--recap]   # every screen's /api route timed on a big synthetic library
python tools/perf_api.py --serve --covers cover.jpg             # the same, with a REAL cover on every album: the only way
                                                                # to measure the client's sleeve path (decoded images,
                                                                # atlas tiles, eviction) — without it /api/cover 404s
                                                     # (Deezer off): median ms, SQL statement count, bytes and gzip per route;
                                                     # the library lives in $TMPDIR/nsperf-* and is removed on every exit
                                                     # (SIGTERM included); a launch sweeps what a SIGKILLed one left;
                                                     # --recap seeds 37 000 listen events and times /api/recap/years + /<year>
                                                     # cold/warm/304 with exact totals; --onboarding seeds invitation tokens,
                                                     # a searchable artist and cached neighbours; --admin-users N --admin-invites M
                                                     # seed the accounts screen; --podcasts seeds a show with chapters and
                                                     # transcripts (external runner); --dist serves a build outside dist
python tools/perf_api.py --serve --audio-all --audio-all-seconds 180   # every track archived on ONE silent WAV: a
                                                     # client that PLAYS (mobile/tools/bughunt's « Suivant » burst) needs
                                                     # bytes and 3 min for the clock to move; --audio-all alone writes 1 s
python tools/showcase.py --serve [--port 5722]       # the README's library: 12 invented albums with generated covers,
                                                     # one real FLAC chord, LRC lyrics, styles, 5 playlists; login
                                                     # Camille / Showcase1. Never shoot the README on perf_api (« bench »,
                                                     # placeholder covers, « Deezer est désactivé »). Chromium with
                                                     # --host-resolver-rules="MAP neezer.home 127.0.0.1" so party/remote
                                                     # links read neezer.home; the desktop wide player needs ≥1800 px
neezer-cli deezer embed [--force] [--limit N]       # extract genre embeddings (needs onnxruntime)
neezer-cli deezer embed --self-test                 # check the mel front-end without a reference

# Docker (full stack: builds SPA + python image, runs entrypoint that creates admin + auto-sync)
docker compose up --build                            # web player at :5722/app, Subsonic at :5722/rest
docker build -t neezer:dev . && docker/smoke.sh neezer:dev   # what CI checks before pushing

# Transcription sidecar (docker/transcribe): no model in the image, model mounted :ro
tools/fetch-whisper-model.sh --model large-v3-turbo-q8_0 --dest ./models
tools/fetch-whisper-model.sh --model small --dest ./models   # NAS / tight RAM
docker build -t neezer-transcriber:dev docker/transcribe     # context is the sidecar dir
docker buildx build --platform linux/amd64,linux/arm64 -t neezer-transcriber:dev docker/transcribe
docker compose -f docker-compose.yml -f docker-compose.transcribe.yml up -d transcriber
docker compose -f docker-compose.yml -f docker-compose.transcribe.yml logs -f transcriber
docker compose -f docker-compose.yml -f docker-compose.transcribe.yml \
    exec transcriber python3 /app/worker.py --check          # model/binaries/token, no API call
python3 docker/transcribe/test_worker.py -v                  # fake API + fake whisper/ffmpeg, no Docker needed
                                                     # (covers claim/audio Range/chunk/complete/fail/cancel/backoff;
                                                     #  the guide is docs/podcast-media.md)
```

The project's subagents are declared in `opencode.json`, with their prompts under
`.opencode/prompts/` (`docs/agents/orchestration.md` is the routing guide):

```sh
opencode debug agents                        # what OpenCode loaded: ids, modes, permissions
opencode debug config                        # which config files are in effect
python -m unittest tests.test_agent_docs     # config, prompts and area notes stay in sync
```

Note: the upstream `tests/` are unittest-based; there is no pytest config.
`tests/__init__.py` makes the suite fast in two test-only ways, each guarded by a test: it swaps
argon2 for cheap parameters (hashing was half the wall clock; `tests.managers.test_manager_user`
pins the production defaults), and it compiles each distinct werkzeug URL builder once per process
instead of once per rule per app (~95% of every `create_application`; `tests.test_harness` checks
every rule's URLs against a fresh werkzeug compilation). CI runs ten workflows:
### CI: the Actions cache budget is a hard constraint

Measured 2026-11-18: `gh api /repos/fnyaker/Neezer/actions/caches` → **30 entries, 16.9 GB**, for the
**10 GB** GitHub allows per repository. Past the limit GitHub evicts in LRU order, so a run that asks
for its cache often finds it gone: that is where `mobile`'s 8-minute Rust rebuilds, the 29-minute
`Arch package` and `desktop.yaml`'s variance came from, not from the workflows' own logic. Every
cache experiment run in that state measures eviction.

The rule, then: **the number of entries and their size are part of the design.** Two jobs that build
the same thing share one entry (`shared-key`), and a job that only reads a cache should not write a
second copy of it.

- **Only `master` saves a desktop Rust cache** (`save-if`): an entry a pull request saves is readable by
  that pull request alone, and each was up to 1.9 GB. The key no longer names the CPU: ggml's instruction
  set is pinned, and `check_cpu_baseline.py` reads the restored objects.
- `desktop.yaml`'s `build` and `release.yaml`'s `binaries` share one release entry
  (`shared-key: desktop-release`) instead of keeping 1.35 GB each.

- `tests.yaml` — three jobs, not a version matrix: **image** (Python 3.13, what the Docker image
  ships, with numpy, the compiled module, `NS_REQUIRE_FFMPEG=1`, `NS_REQUIRE_NATIVE=1`, under coverage, and the image's OWN ffmpeg binary —
  the job reads the pinned `FROM mwader/static-ffmpeg…` line out of the Dockerfile and copies
  `/ffmpeg` from it) and **minimal** (Python 3.10, the oldest `setup.cfg` accepts, bare install),
  both via `tools/partest.py`, packed by the previous run's timings (Actions cache) — and
  **database** (`matrix`: PostgreSQL 16 and MySQL 8.4 service containers, the engine's extra
  installed, `NS_REQUIRE_DATABASE=1` and `tests/test_schema_external.py`). A test that needs
  ffmpeg or numpy must RUN in the image job — a skip there is the suite testing less than it
  claims.
- `webapp.yaml` — `test`, `build` (uploads the dist and `measure.wasm`), then from that artifact
  `wire-contracts` (2 shards of `test/wire/run.mjs --jobs 3`) and `benches` (`node test/benches.mjs
  screens --lanes 2`, `node test/benches.mjs audio`: one after the other, they are heard). A bench is
  added in `test/benches.mjs`, never as a step. `weekly` is its third group (Mondays, or by hand). Its runner puts the red lines together at the end.
- `desktop.yaml` — the GPUI workspace in **independent jobs** (`fmt`, `clippy`, `test`, `floor`,
  `build`, `audit`, no `needs` between them): the workflow lasts its LONGEST job, never the sum, so
  work that shares nothing with the suite gets its own job rather than a place at the end of
  another. **`build` (release binaries) runs on `master`, dispatch and `release.yaml`, never on a
  PR** (median 1092 s, the longest job: the workflow was its own longest job's duration), and
  **`audit` runs on a PR only when it changes a `desktop/…/Cargo.{toml,lock}`** — the advisory-DB
  update of 2026-11-23 turned 5 PRs red in 57 min without a dependency change; `security.yaml`'s
  `cargo-audit` covers `master`, dispatch and a weekly run. Two measured rules:
  - **Install the system packages from a cache of their `.deb` files**
    (`.github/actions/cached-apt`, `Dir::Cache::archives` — apt-get(8), FILES). The same 116 MB came
    down at **87 and 120 kB/s** in two jobs and **12.4 MB/s** in a third of run 44278965583, so
    `System dependencies` was the workflow's critical path — **median 22.2 / 20.4 / 16.4 min** per
    job over 8 successful runs — for a package set that never changes. Same run, same mirror: what
    varied was the CONNECTION, so the point is not to depend on it. The list still lives in the
    workflow that installs it (release.yaml keeps its own): the action hashes it as the cache key (and NOT the runner
    image: in run 44309607752 the four jobs reported three different `ImageVersion`s, so an
    image-keyed cache would never be shared), and its cold path forces IPv4 and retries a stalled
    fetch (`Acquire::ForceIPv4`, `Acquire::Retries`, `Acquire::http::Timeout`). Two traps, both
    measured and both fatal to the cache: apt creates `archives/partial/` and `archives/lock` as
    ROOT, so caching the directory made every save die on `tar: … Permission denied` — the path is
    the glob `apt-archives/*.deb`; and the archive served the same 116 MB at 20.8 MB/s to one job
    and 90.9 kB/s to another of the same run, which is the connection, not the mirror.
  - **The CPU-floor proof is its own job** (`floor`). The two engine children plus
    `check_cpu_floor.sh` were the tail of `cargo test + window` (medians **5.83 + 4.15 min**) and
    share nothing with the suite but the target directory. Moved, not lightened: same steps, same
    binaries, same assertions. Its Rust cache has its own key on purpose — the two jobs hold
    different artifacts (`target/engine-v3`, `-v4`), and one shared entry would be overwritten by
    whichever job finished last.
- `mobile.yaml` — the Rust core (`mobile/rust`), then a **graph, not a line** (2026-11-30): `native`
  builds `libnz_ffi.so` and the UniFFI Kotlin once (a cache hit skips the build) and uploads
  `neezer-mobile-native`; `apk` (release + R8 only), `jvm` (`testDebugUnitTest`, goldens), `lint` and
  `instrumented` (every `connectedDebugAndroidTest`, its own emulator, `ci-emulator.sh --phase
  instrumented`) all start from it AT ONCE; `emulator` (`--phase smoke`: the release APK's walk and
  journey) follows `apk`. Before: one 22.6 min `apk` (one Gradle invocation, 18 min) then a 17.4 min
  `emulator`, **40 min** (run 46404401412). Every Gradle call goes through `mobile/tools/ci-gradle.sh`
  (the `429` retry: three tries, 120 s then 300 s apart, because three tries 60 s apart all met one
  rate-limit window on run 50732290457; `-Xmx6g -XX:+UseParallelGC` on CI only), and the JVM job keeps Robolectric's
  android-all jars in `actions/cache` (`~/.m2/repository/org/robolectric`). Measured on the first run
  of the graph (46411999134): **20.4 min** end to end, `native` 4.0, `apk` 5.3, `lint` 4.2, `jvm` 11.6
  (its last ~4 min one module's classes in one JVM → two test JVMs per module on CI,
  `-Pnz.testForks=2`), `emulator` 6.2, `instrumented` 16.3 → split on two emulators by measured
  weight (`:feature:lan` + `:app` / the rest, `NZ_INSTRUMENTED_ONLY` / `_EXCEPT`).
  **`cancel-in-progress` is for pull requests only** (`${{ github.event_name == 'pull_request' }}`),
  and that is a bug fix, not a preference: it was unconditional, so every push to `master` killed the
  run in flight — and **a cancelled run never reaches its cache's post-save step**, which is exactly
  why run 44278965693 logged `Cache not found for input keys: mobile-apk-…` and recompiled 8 min of
  Rust. A push to `master` is the commit a release comes from: it runs to the end.
  **Every job is bounded in time** (2 to 3 times the slowest run measured: a limit is for a hang): without a ceiling a stuck emulator held
  4 vCPU to GitHub's 6 h. The five app-link probes are skipped on a PR — 5 × ~14.4 s, all
  `opened=0` until MB2's `resolve_link` — and still run on `master` and tags.
  The rest of this workflow's cost is not in this file: the repository's Actions cache budget is
  exceeded (30 entries, **16.9 GB for the 10 GB** GitHub allows, `gh api /repos/…/actions/caches`),
  so entries are evicted in LRU order and a run that asks for its cache often finds it gone. That is
  the next lot, and it is where the 8-minute Rust rebuilds and the 29-minute Arch rebuilds come from.
- `docker.yaml` — a PR builds amd64 only (no QEMU) and runs `docker/smoke.sh` on it; master and
  `v*` tags smoke-test amd64, then build and push both architectures. **ffmpeg in the image is a
  static build** (one file, no shared library): the apt layer that installed Debian's package was
  172 MB of the 281 MB compressed image, for a server that only needs audio. The smoke test checks every filter and
  encoder the app drives BY NAME and writes-then-reads every format it serves; bump the pin (it is
  the multi-arch index digest) and those two lists are what to re-check.
- `network.yaml` — `tests/net` (real third-party services), weekly and on demand.
- `android.yaml` — the native app APK, uploaded as a run artifact / attached to `v*` releases as
  the one asset `neezer.apk` (a release that carried the pre-rebrand `nsupysonic.apk` fails the
  job). `testReleaseUnitTest` and **`lintDebug`** both run before the build: `assembleRelease`
  only runs `lintVitalRelease`, which ignores an error-level check such as AndroidX's
  `UnsafeOptInUsageError` (a missing `@OptIn(UnstableApi::class)` on a declaration using a
  `@UnstableApi` symbol compiles and ships), so the job asks for the full debug lint explicitly.
  Its three Gradle invocations each get 3 attempts, retried only on a `429` from Maven, and the
  job is bounded at 45 min like `mobile.yaml`'s `apk`.
  The job then refuses to publish an APK it cannot vouch for: `unzip -t` (a truncated file is not
  an APK), `apksigner verify --min-sdk-version 23` must report the **v1, v2 and v3** schemes —
  without `--min-sdk-version` apksigner skips the JAR check whenever the APK's own minSdk is 24 or
  more and reports `v1 scheme: false` even on a v1-signed file —, `zipalign -c -p 4` (an unaligned
  stored entry is the other way an APK opens as "not a valid application"), `aapt2 dump badging`
  must say `org.nsupysonic.app` with a versionCode above 0, and after the upload the asset is
  downloaded again and `cmp`-ed against the built file.
- `release.yaml` — **the same `concurrency` block as the other workflows** (three runs had waited
  3464, 2167 and 2103 s behind superseded PR runs); tags and `master` are never cancelled. On a
  `v*` tag, attaches `docker-compose.yml` (image pinned to the tag's version, since the checked-in file follows `:latest`) and `.env.example` to the GitHub release; `android.yaml` attaches the APK to the same one, and whichever runs first creates the release. The five desktop packages are built in parallel from ONE release build (`binaries`); the **Arch job compiles its own on purpose** (`makepkg` on Arch, P1) and that build was the workflow's critical path — **median 21.47 min, max 36.53 min** over 8 successful runs, from scratch every time. It is cached now: `Swatinem/rust-cache` carries `desktop/packaging/arch/src/target` (the PKGBUILD's `CARGO_TARGET_DIR`, the same path on every run), and its prefix names the `rustc` `pacman -Syu` installed (not the runner's CPU: two attempts of run 44302526625 landed on two EPYC models, so a CPU-keyed entry matched neither — 29.12 then 28.1 min, both cold; the floor stays in the prefix, and `check_cpu_floor.sh` runs on the binary extracted from the package before anything is attached). It saves only the dependencies — which is what a fresh checkout can reuse — and rebuilds the workspace's own crates.
- `judge.yaml` — **removed on 2026-12-08** at the owner's request. Its verdict came from an agent (`Coder-Claude`) that an orchestrator, now gone, sent the task to, so a `ui` PR could never pass. The `mobile-journey-evidence` artifact, `rubric.md` and `precheck.py` stay, for a review by hand.
- `security.yaml` — advisory scanners side by side (CodeQL, Semgrep, Bandit, Trivy over every lockfile + Dockerfile, Gitleaks over the history); each job is `continue-on-error`, so a finding never gates a merge. SARIF goes to the Security tab. `cargo-audit` is the exception: on `master`, dispatch and weekly, and **not** `continue-on-error` (it never runs on a PR, so its red blocks no merge and must stay visible).

- **Le clippy de la CI est plus récent que celui du conteneur** (1.99 contre 1.97 le 2026-12-08).
  - Le lint `chunks_exact_to_as_chunks` est passé en CI alors qu'il était absent en local.
  - Avant de pousser du Rust, lancer `rustup toolchain install stable --profile minimal -c clippy`, puis `cargo +stable clippy ... -- -D warnings`.
- **Formatage du Rust mobile** : utiliser `cargo fmt -p nz-core -p nz-ffi -- --check`, jamais `cargo fmt --all` dans `mobile/rust`. `--all` reformate aussi les crates voisines (webapp, `android/nscore`), qui ont leurs propres règles.
- **Dépendances Rust inutilisées** : `cargo install cargo-machete --locked`, puis `cargo-machete desktop` et `cargo-machete mobile`. L'outil ne lit que le texte, donc vérifier chaque ligne par un grep du nom dans la crate. Restent signalées EXPRÈS (2026-12-21) :
  - `nz-viz-gl` en entier : talon de MB22 ;
  - `appcore`, `symphonia`, `symphonia-adapter-libopus` et `rubato` de `neezer-desktop` : reliés pour D15b ;
  - `rhythm` dans `nz-core` et `nz-analysis` : crate du web liée en natif.
- **Disque de la session** : `mobile/rust/target` monte à 40 Go (dont 14 Go d'`incremental`), `desktop/target` à 15 Go. Lancer les deux `cargo test --workspace` en même temps a rempli le quota (« No space left on device », puis un `ld` en Bus error). Supprimer `target/debug/incremental` libère sans rien casser. Une suite complète se lance seule, avec `CARGO_INCREMENTAL=0` (2026-12-21).
- **Tests Kotlin du mode voiture et des palettes** : un test JVM qui touche `android.graphics.Color` doit tourner sous Robolectric (`@RunWith(RobolectricTestRunner::class)`). Le stub JVM simple lève « Method parseColor … not mocked » (`CarStyleFollowTest`, 2026-12-08).

## Audit complet, lot 5 (suite) et lots 6 et 8 (2026-12-08)

- **Un banc qui sème des dates relatives à « aujourd'hui » se teste à date simulée** (cf. `test_perf_api_recap_clock`) : sinon il passe un jour et échoue le suivant.

## A target dir shared by two worktrees can test the other one's code (2026-12-22)

Cargo hashes a path crate by its place IN the workspace, so two worktrees share file names in one
`CARGO_TARGET_DIR` and the older sources read as fresh: a `nz-remote` run executed a test that only
existed in another tree. Touch the crates' sources before a run whose result counts, and look for one
of your own test names in the output.
