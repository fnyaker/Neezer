# Tests: philosophy and suites

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).


**A TEST EXISTS TO SAY HOW THE THING BEHAVES IN REAL CONDITIONS.** Not to say that there is a test.
Three perfect frames of a sound nobody has ever recorded prove nothing, because no sound is perfect
— so a test that draws its input is testing its own drawing, and the bar is: understand the music,
then simulate it the way it is actually made. This applies to everything in this repository, and
every claim a test makes should be a MEASURED number written down next to the assertion.

`webapp/npm test` (node --test, no dependency to install) is the SPA's suite. Its audio half drives
the **shipped binary** (`test/rhythm.test.mjs`) — real audio, pushed in the worklet's own 128-sample
quanta, through the whole Rust chain — because every fault listed above passed a suite that drove one
module at a time with material chosen to suit it. `test/eval/rhythm-eval.mjs` asks the broader
question on 28 arranged records (`test/songs.mjs`: an intro with no kick, a build whose snares
accelerate, the silence before a hardcore drop, a breakdown with no drums, a waltz, a live drummer
drifting a percent either side of the click) in four scenarios, cold and seeded; `test/rhythm/run.mjs`
asks it through the AudioWorklet and the engine's delivery in headless Chromium. Its animation half (see **How the animations are
tested** in [animations.md](animations.md)) pins what can be decided without a GPU — the catalogue, the skins, the shader contracts,
the drivers' musical time — and leaves the pixels to the render bench (`test/render/run.mjs
--check`), which is not part of `npm test` because it needs a browser. Run it after touching a world.

`test/synth.mjs` is the instrument: it writes **samples**, not spectra, and analyses them with an
iterative radix-2 FFT and a Hann window scaled exactly as `AnalyserNode.getFloatFrequencyData`
scales it. Drawn spectra have no leakage, no phase, no intermodulation and only the harmonics
somebody remembered to draw, and every one of those absences hid a fault: a lead's filter transient,
a hat's skirt, a pad beating against itself. Every source is the production recipe for the sound it
names — a pitched sine swept and driven into a waveshaper and a clipper, three detuned saws through
a moving low-pass and a **24 dB/octave** mix low-cut (the order is the part that matters: a lead's
low end is a filter transient, not a fundamental, and 6 dB/octave does not remove a transient), a
kick sub layer that outlasts the punch, a real lookahead limiter, rolls shortened to fit their
subdivision, a reverse bass modelled as the sidechained note it is rather than a gated one.

Three rules hold it together, and each was bought:
- **Keep it physical.** Every knob corresponds to something a producer does. A test that only passes
  because the generator is unrealistic is worse than no test — and when the instrument is wrong, fix
  the instrument FIRST: making the hi-hat a real hi-hat did not stop it being convicted, which is
  what turned a mystery into a stated fault in the feature extractor, where the fix belonged.
- **Never move the material to make the code pass.** If the two are genuinely inseparable, say so in
  the test with the measured evidence and assert the layer that *does* resolve it.
- **Score both ends on the same window.** A detection belongs to the kick it is nearest to and is
  scored only if that kick is inside the window. Scoring detections over one interval and ground
  truth over another invents faults at the seam — two of the three outliers in the whole suite were
  a kick rendered at exactly 30.000 s being dropped from the ground truth while its perfectly good
  detection at 30.016 s stayed. For the same reason the bench never analyses past the music: a
  window straddling the end of the buffer is a step function, and the FFT of a step is broadband
  splatter weighted to the bottom, which the kick detector convicts and is right to.

Renders and analyses are memoised per options object, which is what keeps the suite at ~30 s.

All proxy/web tests run offline with mocks: `tests/test_deezer.py` (mock provider),
`tests/test_webui.py` (`MockGW` + `MockApi` cover every `/api` route), `tests/test_detach_guard.py`
(the spy client: what the app may ask Deezer), `tests/test_deezer_resilience.py` (a fake HTTP
adapter that times out / answers garbage, pinning the rules above: the breaker opens and stops
costing sockets, retries stay inside their budget, and no transport failure ever condemns a track or
a show). Note that its circuit breaker is a process-wide singleton — reset it in `setUp` when a test
trips it. `tests/test_deezer_stream.py` runs the audio path for real, where every other test replaced
the download with one writing zeros (which the archive then kept as a FLAC): the key and the cipher
against vectors from Node's md5 and OpenSSL's bf-cbc, the body over a loopback HTTP connection that
delivers it in pieces aligned with nothing — Content-Length and chunked, cut short, refused, and
gated to prove the first block is handed on before the rest has even been sent — through
`open_live_stream` and `/api/stream` to a tagged archive. `tests/net/` hits real services and is
CI-only.
`tests/test_webui.py::GenreStudioTestCase` covers the studio's API without onnxruntime (which is
the normal install): the vectors it reads are written by `struct`, so the whole tagging/training/
shipping path is exercised on a stock server. It also covers the extractor's upload/delete round
trip and that the operator's `embed_model` is never deleted. Its "a head that does not fit is
refused" test deliberately logs a traceback — that is the refusal working.
`tests/test_remote.py` pins the remote control's grant: every `/api` endpoint classified (a new route
fails it until it is), each level reaching exactly its endpoints and commands, no level reaching the
links or the host's side, a cut / an expiry / the owner's new password ending the lent sessions on
their next request, the controller's own account handed back, stale commands dropped, ids that
could steer a request path refused, a decompression bomb refused. `webapp/test/remote.test.mjs`
drives two real player stores (stores.js imported twice) and requires the controlled one to end up
where the controller's tap showed it, for every transport and queue button.
`tests/test_party.py` pins the listen party's capability model (only what the host plays is
reachable, a guest never learns another's listener id) and cuts real noise audio with ffmpeg to
check every chunk lands at zero lag and every seam's overlap is sample-identical (skipped without
ffmpeg). `webapp/test/latency.test.mjs` pins the output clock on contexts modelled on what Chromium
measured (bursty `currentTime`, a timestamp that repeats, a mapping that steps and drifts), the
element model, the automatic look-ahead's rule and the DelayNode's ramps on a recording
AudioContext. `webapp/test/party.test.mjs` drives the guest scheduler in virtual time against a recording
AudioContext (`test/partymock.mjs` replays the automation the way the audio thread does) and asserts
on what is AUDIBLE at each server instant: seams, re-anchors, pause/resume without replay, predicted
handovers, crossfades, late chunks, mapping steps, repeat-one, skips to the announced next / mid-fade
/ through a loading state, rewinds, and a seeded walk through all of them asserting that only the
host's track is ever audible once the guest has heard of a move; the host's rules against a model
of what Player.svelte's store and element really do on a skip and a handover; and the clock estimator under
simulated asymmetric, heavy-tailed queueing and 60 ppm skew, held to the measured numbers.
Add a test alongside these when touching the proxy or `/api`.

**What makes a Python test worth keeping** — each rule below replaced a test that passed while
the code under it was broken:
- **Wait on the event, never on the clock.** The watcher tests wait for a processing pass to
  finish with nothing pending (`_settle`), the cache tests move a fake clock, the daemon test waits
  for its socket. A fixed sleep is both too long and, on a loaded CI machine, too short — and an
  assertion that something did NOT happen is only meaningful once the thing that could have done
  it has run. Wait on what the code really does, not on what you expect it to fetch:
  `webapp/test/flowfade/run.mjs` first waited for "the head of title n+1 served", but the player
  may prefetch n+2 first, and three taps then measured 9 moves. It now waits until any head has
  been served for a title the screen has not shown yet (`headAhead`): 46 of 46 checks pass, three runs in a row.
- **Count, don't time.** "The import is fast" is a statement budget (`count_statements` in
  `tests/test_deezer.py`), not `elapsed < 15`: exact, machine-independent, and an N+1 query moves
  it by thousands. The time bound it replaced could not see a re-sync rewriting every row.
- **Pin the clock a value is derived from — a cache key's day, a decaying weight's age — and write
  that instant as a literal.** Both flavours bit on the night of 2026-11-16. `tests/test_moods.py`
  cached its catalog per (person, day) while `DAY = moods.now().date().isoformat()` was read once at
  import and the route resolved "today" itself: CI run 43983638806 started at 23:57:23 UTC,
  imported the module on 16 November and failed at 00:00:58 with `Counter({'SELECT': 2})` — one
  login read plus the rebuild — and the ids assertion behind it would have compared yesterday's
  day-seeded draw with today's. `tests/test_explorer_styles.py` compared a star's weight with a
  play's at exactly 2.5 while `listening.activation` fades a play by `(hours + 1) ** -0.5`: one
  second of `setUp` spent on a loaded runner gives `(1 + 1/3600) ** -0.5 = 0.9998611400395998`.
  Both fixtures now pin every clock the value reads (and stamp the star's date, whose model default
  is the wall clock) to one literal instant, so the gap is zero by construction; a guard test
  (`assertEqual(moods.now(), FROZEN)`) fails the moment a pin is removed — at any hour, where the
  count only moved once a day. The counts stay exact: a route that rescans moves them to 2 and 5,
  asserted against that mutation.
- **Attribute a job's calls to the thread that ran it, and keep the promise global.** A test that
  counts "what this import asked" cannot read one flat list: the app boots background workers
  (`neezer/web.py:93` starts `credits-resume`, asleep for 45 s), a `partest` batch outlives that
  delay, and the guard's class-wide `DeezerProvider.dz` patch makes a worker left behind by an
  earlier test report into the current spy. `tests/test_detach_guard.py` then saw
  `gw.get_tracks_data` in a window where the import had only read its lists
  (`trackcredits._Backfill._answers` → `provider.get_tracks` → `gw.get_tracks_data`), reproduced by
  starting that worker inside the window — the call arrives on another thread — and confirmed by
  the same CI job logging "Credits backfill crashed … Cannot use uninitialized Proxy"
  (run 43990956743): the worker outliving its database. The cure is attribution, never a wider
  allowance: the job's own calls (its thread — `libraryimport.run` is synchronous) are held to
  `LIBRARY_READS`, and the promise the test exists for, no worker reads the ACCOUNT, is asserted
  for every thread over the whole window. A real account read added on purpose outside the job —
  from another thread, or one the job never makes — still fails it.

  `_MAX_OUTAGE_RETRIES + 1`): write the literal. And keep a test's own timeout below the cap it is
  checking, or "it waited the cap out" passes as "it did not wait".
- **Real ffmpeg, physical answers** (`tests/test_ffmpeg_integration.py`): the command lines run
  against a real ffmpeg on lavfi-generated signals whose answer is known (a 1/80-scale 1 kHz sine is
  −41.07 LUFS; kicks at 174 BPM read 174). Transcripts of stderr pin the parsing; only this pins that
  the command still means what the parser assumes — it is how the untrimmed trailing silence was
  found. It is also where the phantom tempo of a held note was recorded, as an `expectedFailure`
  with its numbers, until the attack gate fixed it — now it pins the gate from both sides: held
  tones and a chord measure no tempo, a kick train mastered flat (tail at −2.2 dB) keeps its 150.
- **A canonical id already owned by another account** (`tests/test_playlist_collab_edges.py`):
  the second importer must get a derived id and leave the first row's tracks, members and version
  untouched; the same suite pins the 60/h creation and 30/10 min member-write limits.
- **Playwright routing bypasses Chromium's HTTP cache** (`webapp/test/recap/run.mjs`): a
  304/revalidation bench must run without `page.route` interceptors, and `request.headers()`
  hides `If-None-Match` where `allHeaders()` shows it. Count covers **by the URL the screen's
  payload names**, never globally: the shell's playlist thumbnails otherwise inflate the number.
- **A bench that checks a seek must answer byte ranges** (`webapp/test/podcast/run.mjs`): a
  `/api/stream` fulfilled with one 200 body and `Accept-Ranges: none` let the player read 10:00
  for a tick, then reset to 0:00 when the metadata landed. Answering 206 with `Content-Range`
  kept `currentTime` at 10:00 and advancing — the same contract the real server serves. A seek
  assertion on a whole-body stub measures the stub, not the player.
- **Real chapter fixtures** (`tests/test_chapters.py`): ffmpeg writes a 1 h MP3 carrying ID3
  `CHAP`/`CTOC` and an M4A carrying `chpl`; the mutagen extractor is measured on both (0.25 ms per
  file) instead of trusting a hand-built tag dict. The same suite pins that a corrupt tag, a
  symlinked sidecar outside `Podcasts/` and a hostile chapter URL all answer `none`, never a 500.
- **The engine production runs cannot be rehearsed on SQLite** (`tests/test_schema_external.py`):
  the SQLite suite rebuilds database files with `sqlite3`; it never parses a PostgreSQL or MySQL
  migration, never measures its backfill, and never reads the shape through `information_schema`.
  The external module boots a real PostgreSQL 16 and MySQL 8, replays `20261114..20261121` twice
  on populated tables, upgrades seeded `20261113` and `20261118` databases, and drops the shape to
  exercise the boot repair. It drops every table between cases and refuses a database whose name
  lacks "test". Measured: 7 tests in 0.88 s on PostgreSQL 18.6 locally; the MySQL leg is CI's
  proof. `NS_REQUIRE_DATABASE=1` turns an absent URI into a failure, so the database job can never
  pass by skipping.
- **Check the test by breaking the code.** Every test added for these rules was run against a
  deliberate mutation of the line it guards; a test that survives its mutant is decoration.
- **Isolate optional providers.** A test that builds a source order or a list must switch off the
  optional providers it did not mean to include. The YouTube extra is installed on some machines
  and in the image, not in the minimal CI job, so its presence silently changed a fallback rank
  (`tests.test_source_order`).
- **Tests that write files write them in their own temp directory**: `tests/assets/folder` is
  scanned by several modules, from several processes under `partest`.
- **A test's fixtures carry no more privilege than the test needs, and no fixture credential
  travels in a payload.** The fake `whisper-cli`/`ffmpeg` are `0o700`: the test runs them as the
  user that wrote them, so the group and the world never reach them (CodeQL
  `py/overly-permissive-file`).
  Every account `tools/perf_api.py` seeds takes one published fixture password
  (`BENCH_PASSWORD`, the `bench` login every bench already types), and **no credential travels in
  the READY payload**: that line goes down a pipe, and CI keeps what a pipe carried (CodeQL
  `py/clear-text-logging-sensitive-data`). A bench that creates the account itself makes the
  password up per run instead of reading one out of a payload (`webapp/test/onboarding/run.mjs`
  fills the invite form with `randomUUID()`). And a fake that decides which requests it answers
  matches the URL's HOST, never a substring — `urlsplit(url).hostname == "media.deezer.com"`,
  because `?media.deezer.com` in a query is not the edge (CodeQL
  `py/incomplete-url-substring-sanitization`).
- **A bench that writes in the temporary directory removes it, and proves it does.** On most
  machines `/tmp` is a tmpfs — a leftover is RAM, not disk. On 2026-11-16 hundreds of `nsperf-*`
  libraries from `tools/perf_api.py` (5 MB for a small seed, 2.3 GB at 20 000 tracks) filled a
  shared tmpfs to 19 GB of 24 until the user quota answered EDQUOT for everyone: the tool deleted
  its directory only when it reached the end of its own code, and every browser bench stops it
  with SIGTERM. It now removes the library on every exit it can catch (`atexit` for a return, an
  exception and `sys.exit`; handlers for SIGTERM, SIGINT and SIGHUP) and writes an `owner` file
  naming its pid. SIGKILL cannot be caught, so each launch sweeps the `nsperf-*` directories whose
  owner is gone — never one a living process holds (a serving bench keeps its SQLite database open:
  **4 fds** measured on an idle one, and the 60 s grace on a directory with no owner file covers a
  peer between its `mkdtemp` and its own owner file). Launchers therefore stop a bench with SIGTERM
  and keep SIGKILL as the fallback (`stopServer` in `webapp/test/harness.mjs`, the desktop benches'
  `Drop`), and a bench that spawns its own temporary file — `webapp/test/requests/run.mjs`'s WAV —
  removes that too. Measured 2026-11-17: **20 of 20 SIGTERM launches left 0 directories, 20 of 20
  SIGKILL launches left exactly one and the launch after each left 0**, and a bench kept alive while
  another started kept its library and kept answering `200 /api/version`. `tests/test_perf_api_leaks.py`
  (7 tests, 4.1 s) pins all of it, each of its three safety rules checked against its own mutation.

## A timing benchmark is skipped where the machine is shared, never deleted

**A BOUND MEASURED ON A SHARED RUNNER MEASURES THE RUNNER** (owner decision, 2026-11-24: « on vire
les tests de perf en CI »). Six of the suites' timing tests failed only that way, and every one of
them passed on a rerun of the SAME commit — the proof that it was the machine: `theBarsSceneFitsIn
OneFrame` p95 **16.91 ms** against 16.7 on attempt 1 of run 45248683801, `theScopeSceneHoldsThirtyFramesASecond`
**33.67** then **40.40 ms** against 33.4, the 200 MiB loopback fetch **36 MB/s** against 40,
`a_guest_hears_the_host_within_a_millisecond` **−1 650 ms** (the host's own descheduling, not the
code), the vizcore scope `5 of 7` rounds, and `theTapToSoundDelayIsMeasuredOnOneClock` "trial 11
never rendered a sample". Each now declares itself skipped where the hardware is shared: `CI` set
(GitHub sets it everywhere) in `webapp/test/vizcore.test.mjs`, `desktop/crates/nz-lan/tests/fetch.rs`
and `desktop/crates/nz-party/src/tests/end_to_end.rs`; the software rasteriser / generic emulator
fingerprint in `VizDeviceTest` and `NowPlayingDeviceTest`.

The BODY is never touched and no assertion is removed: `npm test` without `CI`, `cargo test` on a
workstation and a real phone still run every one of them, and a skip is printed, not silent. This is
the one place a green check does not mean "measured"; the number that replaces it is the run on
dedicated hardware that the area note records. Skipping is for timing comparisons only — a
functional test that happens to be slow still runs on CI.

Better than a skip: say it in counts. The 200 MiB fetch is now `a_big_fetch_moves_each_byte_once` (passes over
the disk, packet size, packets a system call), asserted on CI too; only its ratio to bare QUIC is skipped there.

A test that drives a bench for SOMETHING ELSE switches the bench's clock caps to a printout, never
its counts: `tests/test_perf_api_recap_clock.py` checks the seed's date and passes `--report-times`
to `perf_api.py --recap` (red at **148.8 ms** for the 100 ms `/api/recap/years` cap beside the
3 000-test parallel suite, PR #527); statements, bytes and totals stay asserted.

## No absolute time decides a verdict (owner, 2026-12-22)

« Arrête de mettre des tests aussi limite sur le temps, ça cause que des soucis. » Two reds of one day:
a menu's blur read **84.7 ms for a limit of 80** on CI and **4 ms** here, and a healthy
`Rust (fmt, clippy, tests)` was killed by its own **25 min** limit (ten of them an apt mirror at
112 KB/s). In this order:

1. **A count or an event**, when what is meant is « it does less work » or « it did not wait »: requests
   for a stream, statements, rows built, a `threading.Event`, a mocked clock.
2. **A ratio to a control measured in the same run**, taken in turn with it, on the median, with a wide
   margin: the menu against the same menu without its blur (×2), a queue operation against one pass over
   the same 4 000 rows (3.8 measured, 40 allowed; one that copies the rows reads 20.7 for 3).
3. **The fastest of several tries**, when a regression is a wait that comes EVERY time (a debounce, a
   backoff, a first retransmission): load is in some tries only.
4. **A guard against a hang**: 2 to 3 times the slowest run measured, jobs included. It says « stuck ».

What is sampled is measured in the samples' own time: `flowfade` counted 50 ms samples and read a 3 s fade
as 1.7 s on a page that sampled every 80 ms. And every one of these still fails once on the bug put back.

**`Throttle.wait` reads the machine's load, and the suite IS the load**: at 12 on four cores the
transcription tests had used 9 s of CPU in 506 s. `tests/__init__.py` answers 0 for the load average.

**The page says when it is at rest: `harness.mjs#still`** (2026-12-23). No API answer or screen code
under way, no finite animation, no element added or re-classed for 120 ms and 4 painted frames. It
replaces a fixed wait AFTER the wait for the thing itself; a cover is left out (refused by the bench,
it is retried for minutes). What must NOT happen keeps a window (`{ quiet }`, or the gesture's own
time). `shell` went from 245 to 163 s on the same loaded machine; the 30 s a theme `glass` spent
waiting for a button a phone does not have were found by reading its notes.

**A duration's control runs at the same moment.** `flowfade` compares each overlap to the same
crossfade made by the bench with two bare `<audio>` as the title changes (at least half of it): on a
loaded machine a 3 s fade read 1.9 s, and the control 2.0. « At once » is the SOURCE (the head on the
device, or one request), never seconds. `glass` counts what a blur costs (`OPENINGS`: one blurring
surface, its share of the screen, 1 layout an opening, nothing kept after the close) where a ratio of
times read ×2.16 for 2 on a runner that paints with its CPU.

**A wire test starts the server's seed alone** (`perf_api.py --runs 0`, no timing of 27 routes: 2.2 s
to 1.1 s a start) and asks for its warm at once (`Bench::warm_at_once`, that ONE warm; the app's 10 s
stay for the next, or it lands inside what is measured). `wire_playlists` 185 to 54-64 s,
`wire_trackactions` 87 to 29-33 s. A seeded folder copied per test was measured and dropped: the
seed is 0.05 s and the account's password 0.2 s, the rest is Python and the application starting,
which a copy starts too.

## Measure what the app costs, not when a screen appears (2026-12-22)

A duration on a shared runner says how busy the runner is. The load the app creates is the same everywhere,
and it is what drains a phone. Three meters, one rule: **counts decide, CPU is printed beside a control of
the same run**.

- **Web**: `webapp/test/load/run.mjs` (in `benches.mjs`), nine gestures on a phone viewport over 8 000
  tracks. Requests, covers, KB, SQL statements, layouts, style passes, nodes and heap against
  `test/load/budget.json`: red over 1.5 × AND over a floor. Requests and SQL were the same number in five
  runs once three things were set apart: covers (as many as had time to come into view), the server's own
  jobs (they start 45 to 180 s after the boot: `background_sql`), and the warm that follows the opening
  (measured whole, as a gesture of its own). Real covers: one nobody has is asked again 15 s and 60 s
  later, in the middle of another gesture. A gesture that costs more on purpose: `--record`, and say why.
  A file the service worker reads from its own cache is not a request (the idle warm of the lazy sheets
  is 29 of them). Record on a quiet machine: a busy one draws fewer frames, so fewer layouts (447 for 700).
- **Server**: `tools/perf_api.py --serve --load` answers `GET /__load` (`tools/loadmeter.py`): requests,
  bytes, statements, CPU seconds, memory, disk. Read twice, subtracted.
- **Native**: `mobile/tools/load.py` prints CPU seconds, PSS, bytes read and written, frames drawn and
  late ones, for the home at rest and for the walk through the tabs, inside `release-journey.sh`. No
  verdict: the budget is written once ten runs have shown the spread.

## CI tests what ships

Owner, 2026-11-25 (« revérifie entièrement les workflows, je ne veux plus voir ce genre de
soucis »): two regressions in a row shipped in v1.6.5/v1.6.6 with every job green — R8 stripped the
TLS verifier, then a crash at the first cover render — because the artifact a person installs was
built and never RUN in the form it ships. The rule below is now the bar for every workflow, and the
table is the inventory it is held to: for each workflow, what a person downloads and what CI actually
does with that same file.

**A shipped artifact is tested in its shipped form.** The APK, the image, the binaries and the
packages are launched and walked as a person gets them (release / minified / signed, the real image,
the installed package), through the first user path, never only built; a `v*` tag may not publish an
artifact in a form CI never ran.

| Workflow | What ships | What the workflow does on the shipped form |
|---|---|---|
| `tests` | the Python server (inside the image and the packages) | `tools/partest.py` on two Python versions (image + minimal), and the migrations replayed on a real PostgreSQL 16 and MySQL 8 (`NS_REQUIRE_DATABASE=1`, so an absent engine fails instead of skipping). Providers' real endpoints are the weekly `network` run. |
| `webapp` | the SPA build (`neezer/webui/dist`, bundled into the server and the image) | `npm test` (node, the shipped WebAssembly analyser) then `npm run build` — the dist the server serves. The `build` job uploads that dist once, and `wire contracts k/2` (`test/wire/run.mjs --shard k/2 --jobs 3`) and `benches screens/audio` (`test/benches.mjs`, the list and its groups are in it) all start from it, through `.github/actions/spa-bench` (Playwright, the image's static ffmpeg). Before: seven builds a run and 91 machine minutes. |
| `docker` | `ghcr.io/fnyaker/neezer` (amd64 + arm64) | builds amd64 and runs `docker/smoke.sh` (boot, admin bootstrap, `/app/` serves the SPA, a real `/rest/ping` login, a wrong password refused); then **pulls the published tag back (linux/amd64) and re-runs the same smoke**, so the manifest a person pulls is proven, not a lookalike. |
| `android` | `neezer.apk` (the WebView app) | release-variant unit tests, lint, the structural verify (signature v1/v2/v3, 4-byte alignment, package id), and now **the release APK installed and driven on a headless emulator**: setup screen → point it at `tools/perf_api.py` over the emulator's `10.0.2.2` bridge → « Se connecter » → MainActivity → the WebView fetches the SPA (a `/app/*.js` request in the server's log), empty crash buffer. The bench server is plain HTTP: this app carries no verifier of its own, so the TLS path is `mobile`'s. |
| `desktop` | the four release binaries (packaged by `release`) | fmt, clippy, `cargo test --workspace`, the **debug window** under Xvfb + lavapipe, the **release binary's window** (`--self-test-quit-after-first-frame`), and the CPU floors on the engine children those binaries run. |
| `mobile` | `neezer-native*.apk` (minified release, signed with the stable key) | the Rust and JVM suites, **`release-journey.sh` on the signed-in minified APK** (eight doors, car-mode settings, empty crash buffer), the **general R8 `-keep` check** (every module's rule, unrenamed in `mapping.txt` and present in the shipped dex), and the instrumented suite on the debug build with **the bench servers its `assumeTrue` gates need** (tone server on 4711, bench on 5610), so 8 tests measure instead of skip. |
| `bughunt` | nothing (the harness) | `webapp/test/bughunt/run.mjs` on the built SPA and the bench server, plus `mobile/tools/bughunt/explore.sh` on the **release APK of the last green `mobile.yaml`** (downloaded, never rebuilt). A report, never a gate: `workflow_dispatch` and a nightly `schedule`, no `pull_request`; the artifact is uploaded `if: always()`. |
| `release` | the Arch, deb, rpm, AppImage and Flatpak packages, the four binaries, `docker-compose.yml` | each package is **installed and its app started** under Xvfb (deb/rpm/AppImage/Flatpak already, Arch now via `pacman -U` + lavapipe); the binaries' CPU floors and dispatch run on the packaged files; the docker image is `docker.yaml`'s. |
| `network` | nothing | `tests/net` against the real third-party services — Last.fm, ListenBrainz, LRCLIB, and Deezer/YouTube link imports — on a weekly cron, once, as a red run instead of a `continue-on-error` nobody read. |
| `security` | nothing | CodeQL, Semgrep, Bandit, Trivy, Gitleaks — every job `continue-on-error`, so its check can be green with findings: the finding is read and fixed, the check is never trusted as the answer. `cargo-audit` is the exception (never `continue-on-error`). |

The browser benches of `benches.mjs`'s `weekly` group run on Mondays (`webapp.yaml`'s schedule); those of its
`ELSEWHERE` are run by hand on the area a change touches ([commands.md](commands.md)). The bughunt walker has its nightly workflow: a report to read, not a gate.

- **A stubbed cover is a real picture (`harness.mjs#COVER_JPG`), never one pixel**: 1 × 1 is the server saying
  « being fetched », so `Cover.svelte` asks again, and `recap` counted those as 4 covers too many during the share.
- **Loopback is measured like any link**: a public page is sent the archived FLAC there. A bench about the Opus path
  installs `harness.mjs#dataSaver`.
- **A bench that reads "the playing element" during a crossfade follows the one furthest along.** Two elements play
  through a fade; `test/repeat/run.mjs` took the first in creation order and read every other repeat-all pass of a
  one-title queue as a jump back from 2 s. It now takes the max `currentTime` and expects a pass every `end − fade`
  seconds when repeat-all fades a title into itself (36/37 → 37/37, the product was right).

## A red step looks red (2026-12-23)

The old Android app's unit tests had not compiled from 8 to 23 December and no check said so
(`gradle … | tee log`). `tests/test_workflows.py` now holds each way a failure was found to hide:

- **`shell: bash`, by its name, in every workflow's `defaults`**: GitHub's own default has no `pipefail`.
  A job's `defaults.run` REPLACES the workflow's, so a job that sets `working-directory` repeats it.
- **Never `dump | grep -q x`** under `pipefail`: grep leaves at the first match, the writer dies of the
  closed pipe, « found » reads « absent » (200 times of 200 on a 4 000-line screen), and a check that a
  text is NOT there is green when it is. `grep -q x <<<"$(dump)"`; `ui.sh#shows` for a forbidden text.
- **A test that skips itself is green.** `partest.py` prints every reason, and its `--allow-skip` list on
  the image's job is exact; `mobile/tools/skipped-tests.py` reads Gradle's reports after each Kotlin
  suite (a class with no report, a skip outside `KNOWN`, a `KNOWN` one that ran). Seven instrumented
  tests skip on every CI run: they are named there.
- **What nobody runs is red unseen.** Every `webapp/test/*/run.mjs` is in a group of `benches.mjs` or in
  its `ELSEWHERE` with a reason (35 were in no list); every crate with a `#[test]` is tested (36 tests
  behind the .wasm files never ran, nor `test_measure.py`'s three parities with the server).
- **What a suite reads starts it**: the test looks for the paths in each suite's sources and in the
  crates' manifests, and compares them with the workflow's `paths`.
- `continue-on-error` is `security.yaml`'s, and two steps' that judge nothing.

## A pull request runs what it can break, `master` and tags run everything (2026-12-22)

`tools/ci_scope.py mobile|desktop|webapp` reads the pull request's diff and the build files' own module graph
and prints which costly jobs run (job `scope` of the three workflows).

- **Everything is the default**: a push, a tag, a dispatch, a diff that cannot be read, a file the
  script does not know. Only a file it can place narrows a run (`tests/test_ci_scope.py`).
- `mobile`: the Rust suite when Rust can change; the instrumented tests of the modules that depend on
  what moved, on one or two emulators balanced by measured seconds (`DEVICE_SECONDS`: a wrong number
  costs balance, never a test). The JVM suite, the lint, the APK and `release-journey.sh` run for any file of the app; a file of
  the Python server alone runs the Rust suite (its `real_*` tests start that server), a token or a vector
  shared with the web app the JVM suite. Before, neither started the workflow at all.
- `webapp`: the server alone runs the build and the benches marked `server`, which hold its answers.
- `desktop`: fmt and clippy when Rust moved; the CPU floor when `nz-transcribe` or what it links did.
- Replayed on the last 120 pull requests: the floor is skipped in 56 of 66 (23 min each), mobile's Rust
  suite in 21 of 98 (16 min each).

**A module's test inputs are its own goldens.** `mobile/android/screenshots` as one input folder made one
redrawn image re-run 18 modules. Each module names its prefixes (`val goldens` in its build file) and
`ScreenGoldenRule` refuses an image outside them, which Gradle would otherwise not see change.

**A long wait is proven on a virtual clock, once.** The 60 s of LAN grace are `LanActivityTest`'s (JVM);
on the emulator `LanCaptureTest` proves the wiring with 5 s, twice, instead of 2 min of a held device.

**The Python suite's temporary files are in memory** (`partest.memory_tmp`, a `/dev/shm` with 3 GB free, a
caller's `TMPDIR` wins): each test commits to a SQLite file it then deletes. 34 → 29 s on 230 tests. A
fixture of hundreds of rows is written in one transaction (`test_genre_prototypes`: 68 → 10 s).

**A list is tested with 0, 1, 85 and 4 000 rows, duplicates and nulls** (`ListKeysTest`): `LazyColumn`
throws on a repeated key and the app dies. Keys come from `nzItems` or `ListWindow.itemKey(index)`; the
Gradle task `checkListKeys` refuses any other that is not a place. **An animation is compared with its own silent frame**
(`VizSurfaceTest`, `viz.test.mjs`): « it did not crash » passed on an oscilloscope that drew nothing.

## The runner image is not ours to fail on (2026-12-20)

Every `apt-get update` on a GitHub runner goes through `.github/actions/cached-apt/apt-update.sh`
(the action itself, and the three release jobs that install their own list). On 2026-12-20
`packages.microsoft.com`, a source the image ships, answered 403 and the desktop clippy job died
before any of our packages was asked for. Our packages all come from the Ubuntu archive, so a
third-party source that fails to fetch is set aside by name (a warning annotation says which) and
the update runs once more; an Ubuntu archive that fails stays a failure. A new workflow step that
needs `apt-get` calls the script, never a bare `sudo apt-get update`.
`apt-install.sh`, beside it, leaves the runner's mirror for `archive.ubuntu.com` past 10 minutes: at 25 kB/s it stalled
nothing, so no timeout of apt's fired, and `CPU floor` spent its 80 minutes there (`master`, 2026-12-24).

**The image ships `ffmpeg` alone, never `ffprobe`** (the Dockerfile leaves its 141 MB out: the server
never calls it), and `Python 3.13 (image)` runs the suite there. A Python test that inspects an
encoded file reads it with **mutagen** (the server's tag library: codec, bitrate, length, ID3 frames,
APIC cover, Ogg Opus) — four share tests called `ffprobe` and failed there on 2026-12-21 while every
dev machine had it. A browser bench may use `ffprobe`: `.github/actions/image-ffmpeg` copies it from
the same static image.

**A download that fails is asked again, a test never is.** `tools/ci-retry.sh CMD…` (3 attempts) takes only
commands that fetch (npm ci, rustup, docker pull, curl, apt-get…) and refuses any other;
`mobile/tools/ci-gradle.sh` retries a Maven 404/408/429/5xx or a dropped connection, and nothing once a
test, the lint or a compiler spoke; `CARGO_NET_RETRY` does it for crates. `release.yaml`'s jobs that check
out an older tag keep their own `curl --retry`: that tag has no such script.

## A « 0 request » window opens after the player's own timers (2026-12-21)

A change of UPCOMING title arms timers in `Player.svelte`: 3 s later the next title's stream,
`/api/gains` and `/api/analyses`, 4 s later `POST /api/download {why: "prefetch"}`, whose 503 (Deezer
off) triggers `GET /api/deezer/status`. A « no request for 250 ms » wait passes before they fire:
`test/menu/run.mjs` blamed 3-5 of its 32 menus for them, a different set each run. Wait for the
chain's LAST event (the prefetch's answer, armed before the click), never filter those routes out: a
menu made to send `/api/gains` must still fail 32 of 32. And a seed dated inside the year leaves a
« 30 derniers jours » card empty at the year's end: report the listens the check needs, now.
An exit's length is read off `element.animate()`, not timed (200 ms fails, 90/140 pass, any load).

## A log that is read in slices keeps its seam (2026-12-20)

A bench that empties its sample log (`read()` = `splice(0)`) and then acts loses any change that
happens before the next sample: it belongs to neither slice. `flowfade` counted « 2 moves for 3
taps (T7→T9) » on CI (run 50687389958) because the first « Suivant » followed the read by a few ms
and the title changed ~40 ms later, inside the 50 ms sampling gap. The slice after an action starts
with the last sample of the slice before it. Proved by slowing the sampler to 400 ms: the old count
fails every time (2 for 3), the new one passes.

## Audit complet, lot 5 (suite) et lots 6 et 8 (2026-12-08)

- **« publish » est le seul job qui écrit une release** (mobile, android, release), après emulator/instrumented ; l'image est poussée sous `ci-<sha>`, smokée amd64 + arm64, puis copiée par manifeste. Tout `path =` de `mobile/rust` doit figurer dans la clé du cache natif (`test_workflows`).
- **Une fixture qui écrit `app.config["DEEZER"][...]` modifie `DefaultConfig.DEEZER`** (dict de classe) pour tout le worker partest : copier la section dans `Config.__init__`. Mesuré : l'`archive_dir` d'un dossier temporaire supprimé survivait à un seul test.
- **ffmpeg 6.1 veut plus de 256 Ko de FLAC en pipe avant la première page Ogg** : les tests Opus en direct se déclenchent à 640 Ko.
- **Un banc enregistre `process.on("exit", stop)` dans `startServer` lui-même** : nettoyer à la dernière ligne seulement fuit le serveur au premier échec.
- **Compter ce qu'un banc a vérifié** (`state.checked`) et échouer à zéro.
- **Une sonde qui n'enregistre qu'à la reprise lit 0 quand la reprise ne vient jamais** : replier l'intervalle ouvert à la lecture.
- **Mesurer les restes temporaires** en lançant le module avec `TMPDIR` sur un dossier vide ; SQLite WAL laisse `-wal`/`-shm` tant que la base n'est pas relâchée.

## A fake server logs a request BEFORE it answers (2026-12-21)

A hand-written HTTP fake that pushes its hit into the log after `write_all` races its own test: the
client reads the answer, the call returns, and the assertion on `server.routes()` sees the log still
empty. `party::tests::the_party_costs_the_pages_requests_and_never_more` failed that way in CI (run
50700675522, `routes = []` right after `party.leave()`'s DELETE) on a commit that touched no Rust.
Every fake in `nz-core` now logs first (`lan/harness.rs` learned it on 2026-11-25, `party/tests.rs`
on 2026-12-21). A new fake does the same; never a sleep in the test.

## Parity is proven on the wire, never by reading code (2026-12-21)

The owner's rule: the native app sends the server what the SPA sends, the web being the reference.
A code-reading inventory said SAME for `/me/playlists` after a create; the first wire contract
(`playlists/create`) failed at once, because the native GET carried no `If-None-Match` and the
browser's did. So a parity claim is a CONTRACT:

- `tools/perf_api.py --serve --request-log FILE` (`tools/wirelog.py`) writes one line per request
  as the SERVER received it: method, path, query (secrets masked), the JSON body's sorted keys,
  `X-NS-Background`/`Priority`/`Range`/`If-None-Match`, status. Values are never logged.
- `webapp/test/wire/run.mjs` drives the real SPA (a click, a typed name, never a hand-made fetch)
  and records `webapp/test/wire/contracts/<area>/<action>.json`; `nz-core/tests/wire_<area>.rs`
  does the same action through the Rust core and calls `Bench::assert_wire(mark, "<area>/<action>")`.
- One normaliser on both sides (`normalize.mjs`, `common/mod.rs#id_shape`, pinned by
  `test/wire.test.mjs` and `tests/wire_shape.rs`): UUIDs and long hex become `{id}` anywhere, a
  number of 3+ digits only in the PATH — `offset=100` stays literal, or a paging difference hides.
- Both halves use the same seed (`--tracks 12 --playlists 2 --favorites 4 --big-playlist 6`).
- A contract test that passes on its first run proves nothing: break the native side once (or run
  the old code) and see it fail. The transport tests in `nz-api/tests/deadlines.rs` failed 3 of 5
  on the old client and hung on the fourth; the fifth (body stall) passes on both by design.
- **A test about cost counts the work, or compares two neighbours in time.** Rust, four red at a load of 14 to
  27 with nothing broken: count stream frames, bytes allocated or sound rendered; else `CLOCK_THREAD_CPUTIME_ID`,
  or alternate the two cases and compare the FASTEST of each (a busy machine only adds). The desktop queue's
  8 ms budget hid a real cost: a paint cloned the 4 000 rows (332 KB, 3.4 ms; now 12 KB, 0.09 ms, as for 40).
- **A test directory carries the process id**: two runs of one shared target deleted each other's files.
- **Playwright's `networkidle` is useless after a hash navigation**: it is a load state, reached
  once per document, so after the first page it returns at once (measured < 70 ms after a click,
  with the edit list's covers still in flight: 6 to 10 setup lines leaked into three contracts).
  The recorder waits on `quiet()` instead (no request of the page in flight for 1.5 s, from
  Playwright's request events) and, before each action, on the end of the SPA's offline warm
  (`warmPlaylists`, 10 s after the list): contracts describe a warmed app, which is why `open`'s
  page GET revalidates. The recorder cuts those 10 s to nothing, during the boot only (36 → 27 s and
  55 → 45 s for two actions on the same loaded machine). A cover the seed cannot give is asked again
  15 s and 60 s later by its tile (`?r=`): not part of any action, so never compared.
- Two requests a screen sends in the same tick reach the server in either order (1 run in 4 for
  the Library's `/me/favorites` and `/upload/usage`). A contract is a sequence, so the recorder
  holds one in the browser over CDP `Fetch` (`holdUntil`); `page.route` would switch the page's
  HTTP cache off and erase every `If-None-Match`.
- **A refusal is forced, never waited for** (2026-12-21, lot 1b). `perf_api.py --fault-file FILE`
  (only with `--serve --request-log`; `tools/wirelog.py#Faults`, the file emptied at start) answers
  the next request of an exact method + path with a given status, `before` the app runs (a 403 that
  changed nothing) or `after` it (a 503 on a write that LANDED — the case a client cannot know),
  once, and logs it with `"fault"`. Both halves use the same rule (`ctx.fault(rule)` in an action,
  `Bench::fault(method, path, status, after)`), so web and native meet the same refusal. A rule
  for another method or path never fires (`tests/test_wirelog.py::FaultTest`).
- **What another device does is done OUTSIDE the page** — Playwright's `page.request` (it shares
  the cookie, not the HTTP cache), natively `common::raw_client`. A `fetch` from the page that
  PATCHes or DELETEs `/api/playlist/<id>` makes the browser drop its cached copy of that URL, so
  the page's next GET carries no `If-None-Match` and the contract records a cold read the person
  would never cause (measured: `remove-conflict` recorded its resync GET without `If-None-Match`
  until the setup moved to `page.request`).
- A test under tokio's paused clock that talks to a socket server pauses AFTER the server holds the
  request (`after_receipt`): paused from the start, the idle client jumps to its 30 s deadline
  before the server thread has even accepted, and every test reads « 0 requests ».
- **`unordered: true` on a contract** (lot z5): a screen that fires several reads in one tick (the
  home: 7 cold, 4 reopened) logs them in the order their ANSWERS leave the threaded bench server;
  both halves compare the sorted lines (`sortedLines` in `run.mjs`, `common/mod.rs`). The order
  between lanes is then NOT proven. A contract that holds a cursor needs a fixed-clock seed
  (`perf_api.py --history-events N`, listens dated 2025-06-01).
- **A failure contract forces a 500, never a 503** (lot z6): the web retries a GET 4× on 502/503/504 and
  native 3×, so the two sequences cannot match on a 503 (`podcasts/open-show-failed`).
- **A fault cannot carry `Retry-After`** (`tools/wirelog.py#Faults` has no header): a 429 retry-once path
  has no contract and is proven on the JVM only, until the fault rule can send the header.
- **A cold contract clears the browser cache first**: CDP `Network.clearBrowserCache` before
  recording (`actions/search.mjs`); otherwise every line carries `If-None-Match` from the boot
  while a fresh device has none (nz-api validators live in memory).

## A fake of a core list keeps its sort, as the core does (2026-12-21)

`nz_core::lists` applies the last sort again on every filter. The Kotlin `FakeRows` did not, and hid
that « Ordre d'origine » never reached the core: the rows stayed sorted while edit mode sent their
indexes. A fake answers as the real object does, or the reset it hides ships.

## A bench that touches rows needs sound, and the page a person sees (2026-12-22)

`test/swipe` had been red for weeks outside CI (« no free point on the first row ») and hid nothing: with no
`/api/stream` route every track failed, and the toasts and the « proxy désactivé » notice stood over the rows. Serve
`silence()`, close the notice, then touch. `--recap` alone also makes the SERVER exit when its wall-clock caps are
missed (109 ms for 100 on a loaded machine): a bench that only wants the seed adds `--report-times`.

**A visible sentence is a selector somewhere.** Before changing one, grep `webapp/test` (`wire/actions` included, and
the escaped form `\(s\)`), `tests/` and the Kotlin tests for the old wording, then run the actions concerned:
`node test/wire/run.mjs --only area/action`. The real plurals of 2026-12-22 left three library actions waiting for
« téléchargé(s) », seen only by CI.

## No test leaves the machine

`tests/__init__.py` stops every `requests` call to another host. 27 tests asked MusicBrainz, LRCLIB or Deezer for
real, unseen while the refusal came at once; on 2026-12-23 MusicBrainz answered « wait », each slept its 30 s and a
worker stood still for 15 minutes. Give the code a fake; a test that walks through everything calls
`no_network(self)`, meets a dead network at once. The circuit breaker belongs to the process: each test starts with it closed (`_forget_who_is_away`). `.test` hosts pass: a test resolves them to its own server.

**A page's fake clock moves one second at a time, answers in between** (`late/run.mjs` `pass`): a jump of 16 s timed
out the requests under way on a loaded runner. **A patch of `window.setTimeout` is switched off by a flag, never
put back**: restoring it removes whatever was patched over it (the wire bench lost its 6 s toasts that way).
