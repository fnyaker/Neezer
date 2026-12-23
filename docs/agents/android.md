# Android app

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).


**This app keeps shipping.** Since 2026-11-24 the native app (`mobile/`, `fr.neezer.mobile`) is a
SEPARATE package installed beside this one, not an update that replaces it
([mobile.md](mobile.md), *Deux apps Android*). This tree is unchanged by that release: same
`applicationId` (`org.nsupysonic.app`), same `neezer.apk` asset, same `/api/android/apk` channel,
same signing key. Its private data is readable by itself alone — Android forbids the native app to
inherit it — so the native app detects this package and tells the person to sign in there instead of
pretending to migrate anything.

`android/` is a native Kotlin app: a fullscreen WebView hosts the SPA (`<server>/app/`,
configured at first launch: URL + optional port + SSL-verify toggle for self-signed certs)
while `PlayerService` (foreground service + MediaSessionCompat) keeps the process alive in
the background and owns the media notification / lockscreen / Bluetooth controls. Audio
stays in the WebView — the native side is only a remote control + keep-alive. The bridge is
`android/app/src/main/assets/nsshim.js`, injected at document start: it REPLACES
`navigator.mediaSession` and forwards the metadata/playbackState/positionState/action-handlers
that `Player.svelte` already maintains to `window.NSNative.publish()`, and routes transport
commands back via `window.__nsNativeCmd()`. No webapp-side code is involved, so the app works
against any deployed SPA version. Build: `gradle -p android assembleRelease` (JDK 17, SDK 34 —
CI does this; no wrapper is committed). The release signing config asks for **v1, v2 and v3**
(`enableV1Signing` too, on the debug fallback as well): AGP decides v1 from the minSdk when left
to itself, so a minSdk-26 build ships v2-only — measured on v1.3.1, and `apksigner verify` hides
the fact by skipping the JAR check above minSdk 24 (ask it `--min-sdk-version 23`). v1 is what an
old installer reads; `android.yaml` fails the job without all three.

**Trust boundaries** (audit NS-19). "Verify SSL" unticked is **trust on first use**, never
trust-all (`Ssl.kt`): the setup screen learns the certificate with a handshake it refuses (nothing is
sent), shows its SHA-256 and pins it (`Prefs.pinFor`, per origin); the WebView pins on its first
`onReceivedSslError` if setup could not; afterwards a chain the system accepts OR that exact leaf
passes, a different one is "le certificat a changé", and re-saving the settings re-pins. Another
host is never relaxed. `Prefs.originOf` is the ONE definition of "our server" (scheme, host, port)
for the navigation guard, the shim, the bridge, the pin and the native fetches. `NSNative` answers
only while the top frame is the server's (`onServerPage`, raised by `loadServer` before the page
exists — the shim calls it at document start, before `onPageStarted` arrives). The manifest must
allow cleartext (a LAN server's host is unknown at build time), so http is narrowed in code to the
configured server: `shouldInterceptRequest` for the page, `Net.get` for native fetches — which also
follows redirects by hand so the session cookie only ever goes to the server. Mixed content is
never allowed; backup and device transfer exclude everything (`data_extraction_rules.xml`).

**Surviving a long background stay.** Everything the app *is* — the audio, the queue, the UI —
lives in the WebView's renderer process, which Android may kill whenever nobody is looking at it;
the app process itself is only safe while the foreground service is up (it isn't, once playback
wound down or the paused notification was swiped away). A killed renderer leaves a WebView that
can only ever show a blank page again, which is why "paused in the background too long" used to
mean "restart the app". So MainActivity **rebuilds** the WebView (`rebuildWebView`, on the screen
`doUpdateVisitedHistory` last saw) instead of restarting the activity, and does it **when the user
comes back**, never in the background — a background reload can fail (off the home LAN) and park
the app on an error screen, and the renderer it builds is just as killable. `onRenderProcessGone`
therefore only flags `pendingRebuild` (and drops the now-dead media notification); `onResume`
rebuilds it, retries a load that failed while we were away, and — after a long absence, and only
while nothing is playing — pings the page and rebuilds it if it doesn't answer, which is the one
thing that catches a renderer wedged rather than killed. The SPA persists its session, so a
rebuilt page comes back on the same track at the same position. Having actually caught Android
doing it is also the only moment the app offers the battery-optimization exemption
(`offerBatteryExemptionOnce`, once ever) — the setup screen keeps the same button.

**Updating itself from the server** (`Updater.kt`, `neezer/webui/androidapk.py`, `lib/appversion.js`). The app
fetches its update from ITS server, never from a page it sends the user to: `GET /api/android/apk` (login) serves
`[webapp] android_apk` (an operator's own build) or the GitHub release asset `neezer.apk` of the declared
`android_version` on the repository `android_url` points at, downloaded once into `<cache_dir>/android/` (only
https to GitHub's hosts, a zip or nothing, 200 MB cap). `/api/version`'s `android.apk` says it can.
`/api/version` also carries `android.native`, the OTHER app's channel (`fr.neezer.mobile`); this app
never reads it, and the server never serves the native APK on `/api/android/apk`. The native side
checks the APK BEFORE asking Android — same package, higher versionCode, signed with the installed key (lineage
included) — so the page can say "signature différente" (a CI build without the signing secrets has a throwaway key)
instead of an installer error; then the "install unknown apps" permission (settings opened, resumed on return) and
the system installer (ACTION_VIEW on a FileProvider uri). `NSNative.bridgeVersion()` (2) is what the page may ask of
an APK: an older one answers nothing and keeps the "Télécharger" link. Progress: `window.__nsUpdate({state,…})`.
**Nothing reaches the installer on trust**: the route answers `200` only with an APK (`application/vnd.android.package-archive`)
and `202 + Retry-After` while its one worker fetches — the app waits that out instead of saving the `{"state":"fetching"}`
JSON as an APK, which is the "Le fichier reçu n'est pas une application valide" (reason `invalid`) the first tap after a
release used to get. Both ends refuse a body shorter than its `Content-Length` and a file that is not a zip carrying
Android's **binary** `AndroidManifest.xml` (`ApkArchive`, above a 64 KiB floor): the server validates on publish (every
member's CRC, `testzip`) and again on every serve (the central directory only), and deletes + re-fetches a cached file that
fails instead of serving it for ever. The page names the cause — `preparing`, `truncated`, `archive`, `invalid`, `package`,
`signature`, `permission` — and every one but the signature keeps the "Réessayer" action.
This is the delivery channel for the native audio work.

**The native audio core** (`android/nscore`, Rust, `NsCore.kt`; lot N2 of the native-audio plan). The `rhythm`
crate — the analyser the web app runs in its AudioWorklet — compiled for the device, plus `dsp.rs`: the output chain
graph.js builds from Web Audio nodes (ReplayGain ramped, the equal-power fade on its quarter circle, the ten peaking
bands at Q 1.1 and the 120 Hz low shelf, the BiquadFilterNode formulas, and the bass lift's two DynamicsCompressorNodes — its compressor and the limiter after it — on Web Audio's soft-knee curve with its makeup gain, linked across channels; a chain with nothing on multiplies by the gain and nothing else).
Reached over JNI written against the C ABI (`jni.rs`: NewStringUTF and NewDirectByteBuffer at their jni.h slots, every
other argument a primitive); each object is a handle whose buffers are handed to Kotlin ONCE as direct ByteBuffers, and
0 is a no-op everywhere. `node test/compare.mjs` (after `cargo build --release`) drives the host build through those
very entry points from a desktop JVM (`NsCoreCheck.java`) and holds it to rhythm.wasm on six arranged records: no event
on a different frame, every field within 1e-3 of its value (measured: under 1.2e-5 — libm rounds differently in the last
bit, so equality is not the contract). `nscore/build-android.sh` builds arm64-v8a, armeabi-v7a and x86_64 with the
NDK's clang (16 KB pages) into `app/src/main/jniLibs/` (git-ignored; android.yaml runs it before Gradle). Optional:
an APK without it has `NsCore.available` false. `NSNative.nativeCore()` reports it (bridge version 3).

**The native player** (`NativeAudio.kt`, `lib/audio/nativeplayer.js`; lot N3). Réglages → Audio → *Lecteur de
l'application* (`audio.native.choice`, offered from bridge version 4; ON by default from bridge 6, where the app's player carries
the EQ, the bass lift and the animations too; `null` = the app decides, an old `audio.native` true carries over) makes the page's audio elements
Media3/ExoPlayer players in the app's process. Player.svelte is unchanged in logic: `makeEl` gets a
`NativeAudioElement`, the HTMLMediaElement subset it uses (src/load/play/pause/currentTime/volume/playbackRate/
buffered/the events), so the queue, the crossfade on the volumes, the party host and the timekeeper all read it as an
element; the setting changing hands the elements over like leaving Web Audio does (`stale` in Player.svelte), and the
plan is direct with `why: "native"`. The wire is `NSNative.naCreate(pageToken)` / `naCmd(id, json)` and
`window.__nsAudio(id, state)`; every command carries a sequence number the state echoes, and a field is adopted only from
a state that has seen the last command that could change it (a tick in flight must not undo a pause or a seek).
`currentTime` is interpolated between the 250 ms ticks and never steps back by less than 50 ms. Sources are the server's
URLs only, fetched by `ServerDataSource` through `Net` (Range, cookie, pin); one audio focus request for every player (a
crossfade plays two); players belong to the document that made them (a new token releases the old document's,
`pagehide` and the WebView's death release them). A `blob:` source (an IndexedDB download, until N4) plays on a real
`<audio>` inside the element — so `Player.svelte#resolveSource` never hands the app's player the page's prefetch-cache
blob while online (nor a head, which it never prefetches there): a skip to a prefetched title played in a page
`<audio>` the screen going off kills (`test/native/run.mjs` « skip … on one player », 67/70 → 70/70). Offline the
cached blob is still played, it is then the only copy.

**Effects and animations on the native player** (`NativeAnalysis.kt`, lot N5, bridge version 6). Each player's PCM
goes through `NsProcessor`, a Media3 `BaseAudioProcessor` in its `DefaultAudioSink` (16-bit, before Sonic): the Rust
chain with the EQ and the bass lift (`NSNative.naFx`, sent by `nativeplayer.js#sendFx` on every change of the three
stores), then a copy to ONE rhythm analyser — the player told to play last. Its frames go to the page in batches
(≤ 16 or 40 ms, base64) through `window.__nsFrames`, each stamped with the MEDIA time its audio starts at;
`engine.js` (`startNative`, `rh.native`) drives it with the worklet's own messages through `NSNative.naAnalysis` and
holds each frame until the element's `currentTime` (minus the trim) reaches it — ExoPlayer's position already counts
the output path. A frame 3 s ahead of the clock or 1 s behind it is a seek's leftover and dropped. Nothing passes
through the chain while there is no effect and no view (a copy, bit for bit). The normalization still rides on the
element's volume; the oscilloscope has no waveform on this path. `test/nativeanalysis.test.mjs` plays the app with
the shipped rhythm.wasm on an arranged record.

**Behind a locked screen, and seeking a stream with no length** (bridge version 7). With the sound in the app, the
page is SILENT to Chromium, and a hidden silent page is throttled then frozen: a track's `ended` reached it only once
the phone was unlocked, so nothing played after the first track. While the page is hidden, `Player.svelte#updateNativeNext`
names the next ten tracks of the queue (`NativeAudioElement#setNext` → op `next`: each one's URL — the server's, or a
download the app keeps —, its trimmed start, its volume, its key and what the notification shows); the player told to
play last goes on to each by itself at its end (`NativeAudio.kt#advance`, the notification updated from `meta`), and
every state carries `k` until the next source, so a page that heard nothing while frozen still learns it. The element
then dispatches `nsadvance` and nothing else until `onNativeAdvance` jumps the queue to that track and `loadTrack`
ADOPTS the source where it has reached (no reload, no seek). Visible, nothing is named, and repeat one, the sleep timer's
end of track and a page download only it can read end the list. And a first play (or the first at an Opus quality) is
generated as it is sent — no length, no ranges — so ExoPlayer has no seek map and the page waited for a `seekable` that
never came: the bar moved, the sound did not. The player's buffer now holds a whole track (32 MB, so the stream is read
to its end and the server keeps its copy), the state says `sc` (the element is seekable everywhere) and a seek there is
HELD (`chase`: the position reported is the target) until the stream has been read whole, then the same URL is opened
again — a file with ranges now — at the target, muted until it lands; 60 s or four reopenings and it gives up.
`test/nativeplayer.test.mjs` and `node test/native/run.mjs` (the page frozen through two track ends; a seek on a stream
with no seek map) pin both.

**The app owns the track changes while its activity is stopped** (bridge version 8). Bridge 7 still failed on a phone,
because a hidden WebView was assumed to be THROTTLED, not FROZEN: Chromium holds a hidden silent page's timers to once a second,
then once a minute after five minutes (developer.chrome.com, "timer throttling in Chrome 88"), and every event the app
sends it still runs. So the page heard the app's `timeupdate`s, began a crossfade or a trimmed ending itself, cleared
the list while arming it, and stalled in its own throttled steps; and the list was only named at the instant the page
was hidden — an IndexedDB read per track on a page about to stop running. Now: the list is kept up to date while the
page is VISIBLE too, per element (a quality switch or a crossfade hands the track to a player that was told nothing),
and is kept while a crossfade is only being armed; each entry carries where its audio ends (`e`, the silence trim; the
bounds of the next `EDGES_AHEAD` tracks are asked once per session) and the current track's (`end`). `MainActivity`
tells `NativeAudio` when it starts and stops (`setForeground`); only while it is stopped does a player follow the list
(`followsList`) — at its file's end, or at the trim, timed on its own clock (`checkTrim`: the 250 ms tick, then a timed
last stretch; measured in the bench 5.486-5.495 s for a trim at 5.5) — and every state says `bg`. The page reads it
(`appInBackground`) and starts no transition of its own then (`nativeOwnsTransition`: no crossfade — an armed one is
dropped — and no trimmed ending), so behind a locked screen tracks cut at their trim with no overlap, and in front of it
nothing changed. `node test/native/run.mjs` drives it on a hidden page whose timers and frames are held but whose
events run, crossfade and trim on (`--old` runs that scenario as bridge 7: the page crossfaded by itself, the app never
advanced).

**Bridge 10: the list outlives the page** (`Player.svelte#updateNativeNext`, `nativeplayer.js`,
`NativeAudio.kt`). The bridge-8 lease was ten titles: if the renderer was actually frozen (not just
throttled) for longer, the app consumed it and stopped at the next end with no page to ask. Now the
page names **32 titles while visible and up to 200 compact entries when the activity stops**
(`MainActivity.onStop` calls `window.__nsAppBackground` **before** the players are told the activity
stopped, `onStart` calls `window.__nsAppForeground`; `visibilitychange` does too); each is
`{url, at, e, v, k, meta}` with full metadata for the first 8 and shortened titles for the rest.
`MAX_NEXT` is 256 and `MAX_AUDIO_CMD` 128 KiB (a 39-entry bench command measured 8 132 bytes; 200
entries stay under the cap). When the app is stopped and **at most 4 remain**, `NativeAudio` asks
the page once every 30 s through `window.__nsNeedNext(id)`; the page re-names the list (`setNext`
with `force`, because the signature may not have changed). A frozen page simply queues the request;
the long list already covers hours.

The app also **retries a network failure itself** while the activity is stopped: a Media3
`ERROR_CODE_IO_*` (except `FILE_NOT_FOUND`, cleartext refused and 4xx; a 5xx is retried) is
re-opened after 2 s, 5 s and 10 s, cancelled by the first page command, and only then becomes the
page's `error`. A decode error or a refused source keeps the fail-fast path. **A title that cannot be
played costs that title, not the list**: while the activity is stopped a NON-retryable failure (a
4xx, a decode error, a refused source) consumes the entry and starts the next one
(`NativeRouting.fault`), at most three titles in a row (`FAULT_SKIPS_MAX`) so a server answering
404 to everything cannot burn the 200-entry list in a second; a run of them, an empty list, or
`repeat=one` still stalls. It is reported as a `fault` string ON the advancing state, never as an
`error` event — an `error` would hand the whole app's player to the page's for a day
(`noteNativeFault`) for one bad file, which behind a locked screen is the silence the skip exists
to avoid. At the end of a list
with nothing after it (or a repeat-one end) `STATE_ENDED` calls `PlayerService.stalled()`: the
session and notification go **paused**, for the same reason the page's own `ended` would have
paused them, instead of leaving a "playing" card over silence. `NativeRoutingTest` holds the
policy (background + next -> advance, background + empty -> stall, foreground -> the page decides,
repeat one -> no loop) and `node test/native/run.mjs` freezes a queue, fails its fifth title and
checks the page lands on the last one the app played.

The page also no longer loses the app's list during a load: `updateNativeNext` keeps the previous
list while a load/switch/chase is in flight and while an advance waits to be adopted. A burst of
`k` changes (the page was frozen) is coalesced into **one `nsadvance`** (25 ms, the last key) and
`onNativeAdvance` jumps straight to that key, ignoring the intermediates; a stale duplicate is
ignored (`lastAdvanceKey`). `repeat=one` is executed by the app (`seekTo(curAt)`, play) and
`repeat=all` names a list that wraps to `HINT_AHEAD` instead of stopping at the queue turn. When
the activity goes to the background the Flow asks for a **batch of 10** titles
(`flow.js#prefetchAhead`) because its own queue holds at most the next one; a frozen page past
that batch still stops (the Flow cannot invent a title; documented limit).

The renderer is kept out of the "waived when not visible" bucket while the app is playing and the
activity is stopped (`setRendererPriorityPolicy(IMPORTANT, false)`). A renderer death no longer
releases the native player: `disposeWebView(releaseAudio = false)` keeps the audio and the
notification, the page is rebuilt on return, and its first `naCreate` (new PAGE token) releases the
old slots. `releaseAll()` is only for `onDestroy`/finishing.
**The 4 Hz tick is not sent while the activity is stopped** (`NativeRouting.tickToPage`): four
states a second through `evaluateJavascript` into a frozen renderer queue up until the phone is
unlocked — eight hours of playback was ~115 000 states, and `onResume`'s `pingPage` then had to
compete with the renderer draining them (a page that answers late is REBUILT). A frozen page reads
none of them and a throttled one interpolates the position from the last state it knows; the trimmed
end is timed on the app's own clock (`checkTrim`) either way, and the download gate is refreshed by
the tick without the page.

**Compatibility (bridge 10).** A new SPA facing an older APK (`bridgeVersion() < 10`) sends the ten
entries it always did and never relies on the refill hook: sending 200 entries to the 32 KiB
`MAX_AUDIO_CMD` of an older APK would make it drop the whole command. A new APK facing an older
SPA has no `__nsNeedNext` and does not wait for an answer; the old ten entries remain. The audio
and notification behaviour is unchanged for both old pairs; the long-background fix needs both
halves. `test/native/run.mjs` freezes a 40-title queue and advances 36 times with no page, then
checks the page catches up on the last one and the refill was asked exactly once; the unit test
sends 200 entries, asserts the bridge-9 cap of ten, repeat flags and the 128 KiB ceiling.

**Bridge 11: the player answers, and the page can put it back in step** (`nativeplayer.js`,
`Player.svelte#resyncNative`, `NativeAudio.kt`). A source/transport command (`src`, `clear`, `play`,
`pause`, `seek`) must be echoed by a state that has seen it within **1.5 s** (`ACK_OPS`); past that,
the element fires `nsdesync` with the op that went unanswered, and the page runs ONE recovery path:
adopt the track the app is actually on if its `k` differs; otherwise `probe()` (op `state`, or `rate`
before bridge 11, so every APK ≥ 4 answers) and re-assert position/transport/list; a probe that stays
silent builds a **new player**; a second failure calls `noteNativeFault` and hands the sound to the
page's own `<audio>`. An advance (`k`) that was announced but not adopted is re-announced by the next
state and reported after **3 s**; `_fire` no longer swallows `error`, `nsneednext`, `nsbackground` or
`nsforeground` behind an unadopted advance; an app `error` (including `no player` for a slot the app
lost) is handled before the source-sequence gate, not discarded as stale; `dropAdvance` forgets the
key so the same advance can be announced again; a command to a slot that no longer exists answers
`no player`. Measured in `test/native/run.mjs` B1 (two dead slots): **3.03 s** of silence, one new
player created, no `<audio>` fallback, the next skip works in 1.07 s. The `volume` setter ignores a
non-finite store value and the four reactive blocks that drive the element go through `Player.svelte#guard`,
so a JS exception can no longer abort Svelte's flush and freeze every control (the "full-screen
player won't close" symptom). No timer was added to the recovery path: it is triggered by an ack, an
advance, a tick mismatch, the playback watchdog, or an error.

**A state carries the command it has APPLIED, not the one it received** (`NativeAudio.kt` `pc`/`tc`,
`nativeplayer.js`). A skip used to micro-pause: `start()` called `prepare()` before setting
`playWhenReady = true`, so ExoPlayer emitted a synchronous `BUFFERING` state with `p=false` under the
sequence number of the `play` the page had **already sent**. The page adopted it as an app-made pause,
armed its 300 ms pause mirror, and when the renderer was busy after a skip (queue re-naming, gain,
art) the real play arrived too late: the mirror paused the store, the pause command reached ExoPlayer,
then the next state resumed it — a fraction-of-a-second cut after every skip. States now report `pc`
(the last **applied** transport command) and `tc` (position), the element gates `p`/`t`/`seeked`/`ENDED`
on them, and `start()` sets `playWhenReady` before preparing. Measured in `test/native/run.mjs` B4:
**0 pause commands**, store stays playing, the sound runs 1.25 → 2.24 s through the state; a real
`AUDIOFOCUS_LOSS_TRANSIENT` still pauses. `onElPause` also ignores a pause while a load is in flight.
An old APK without `pc`/`tc` falls back to `c` (the old behaviour); the fix needs bridge 11.

**Bridge 12: the analysis leaves the playback thread, and the output is measured**
(`NativeAnalysis.kt`, `NativeAudio.kt`, `nativeplayer.js`). Three things kept the "the sound cuts for a
few milliseconds" report alive through two fixes that only touched commands:

- **The analyser ran between two AudioTrack writes.** `NsProcessor.queueInput` (ExoPlayer's playback
  thread) called `NativeAnalysis.feed`, which did a per-sample Kotlin de-interleave, the Rust FFT push,
  and every 40 ms a JSON + base64 batch (~13 KB) — all inside the sink's slack. It now only **copies**
  the PCM and posts it to an `ns-analysis` thread this class owns; the handle work is ordered there
  with the frames. The hand-off is bounded (`MAX_PENDING` 8, a pool of buffers): a backlog drops
  analysis frames, never a frame of sound. Same reason the web path uses an AudioWorklet.
- **The sink buffer was Media3's default.** 4× the platform minimum, clamped to 250..750 ms, which
  lands on the **250 ms floor** on most phones — the margin a normal-priority playback thread has to
  survive the WebView, a GC or a decoder burst. `NativeSink` asks for **500 ms..1 s** (the range Media3
  itself moved to, "a fixed 500 ms buffer, less device dependent"). The only cost is audio already
  written when a pause or a seek flushes the sink, which is silent.
- **The rebuffer threshold was 5 s.** `setBufferDurationsMs(..., 1 s, 500 ms)`: a slow start is not a
  failure, but a source feeding at about realtime used to reach 5 s of buffer, play it down over the
  next 5 s, then wait 5 s again — the reported "every five seconds, a few milliseconds of play/pause".
  Half a second turns a refill into a blink. The 30 min / 32 MB source targets are untouched: they are
  for seeking, not for this.

**And the output now says what it did** (bridge 12). Every state carries `un` (AudioTrack underruns
the sink reported — the audio thread starved), `br` (rebuffers after a READY state — the source
starved) and `bb`/`bs` (the AudioTrack buffer Media3 really created, ms and Hz);
`nativeplayer.js` logs a change into the client journal ("sortie de l'application : N
sous-alimentation(s), M reprise(s) de buffer, AudioTrack 500 ms"). This is the measurement that was
missing: the two need opposite fixes, and no APK before 12 could tell them apart. `NativeSinkTest`
holds the buffer numbers on the JVM (default floor 48 000 B = 250 ms at 48 kHz stereo, NativeSink
96 000 B = 500 ms, capped at 192 000 B = 1 s); `nativeplayer.test.mjs` holds the counters and the old
APK's silence about them.

**Mono and balance in the native player** (`PanAudio.kt`, `PanProcessor`, after `NsProcessor` in the
same `DefaultAudioSink`; bridge 11). 16-bit stereo in, **same format out** (no AudioTrack reopen, no
gap, no click): mono is `0.5·(L+R)`, balance follows the W3C StereoPannerNode law exactly like
`lib/audio/pan.js` (the mono `cos/sin((p+1)π/4)` and both stereo branches), matrices interpolated in
32-frame blocks (12 ms balance, 48 ms mono). The Rust analyser reads the signal **before** the stage,
so the animations keep the stereo. `fx` carries `mono` and `balance`; an APK below 11 ignores them and
`nativePanAvailable()` is false, so the card stays disabled. `PanAudioTest` holds the laws, levels,
the ramp (no step above 6 LSB/frame) and the 16-bit-stereo gate. The card enables itself on a bridge-11
APK with `plan.why === "native"`; the web graph remains the path on PC and on the direct output.

**Next / previous — and play / pause / seek — from a media button, with the page asleep** (`PlayerService` -> `PlayerService.nativeSkip` / `nativeTransport` -> `NativeAudio.skip` / `transport`).
The notification, a headset or the lock screen used to send `next` / `prev` to the PAGE (`commandSink` -> `evaluateJavascript`): with the
activity stopped that page is throttled (timers once a minute after five minutes) or frozen, with the activity gone `commandSink` is null
and the command vanished — "after a while in the background I can no longer skip". Media3's model is the opposite: the player that owns
the playlist answers the command, whoever asks. So while the activity is stopped the app's player does it itself, from the list the page
named (bridge 7/8): next = `advance(next.first())`, previous = restart the track past 3 s, else back to the one this player went through
(`trail`, up to 20, the track left returns to the front of the list); each tells the page (`adv`, `onAdvance`) so it adopts the change when
it wakes. **Play, pause and seek the same way** (`NativeAudio.transport`, `NativeRouting.transport`): they used to reach the page only, so
a pause pressed on the lock screen, a headset or the car card queued in a frozen renderer until the phone was unlocked while the
MediaSession and the notification kept saying "playing" over silence. `PlayerService` asks its own player first and marks the session
paused/playing/seeked itself (`markTransport`), so the card answers even when nobody publishes; the player's next state carries the change
(`p`, `t`, an explicit `seeked`) and the page adopts it as it does the advance — including the one corner where the app paused a title the
page had not adopted yet (it absorbs the single stale `play()` the page's store would send, then delivers the pause). Not ours to do (the
page is shown, no list, no player — the setting off — nothing before) -> the command goes to the page as before. The list is only what the
page named (bridge 10: 32 visible / 200 in the background; an older APK still ten): past it the app cannot know the next track, and a
skip goes to the page (or restarts the current title when `repeat=one`). Sources: developer.chrome.com "Timer throttling
in Chrome 88" and the Page Lifecycle API (frozen pages run no timers), Media3 `MediaSession` / `MediaController` docs (commands go to the
session's player). Unit-untestable (ExoPlayer): the build is CI's `android` workflow, the logic is read against `advance`;
`NativeRoutingTest` holds the routing and `node test/native/run.mjs` drives a headset pause/seek/play behind a throttled page and the
visible fallback.

**When the app's player fails** (lot N6, `nativeplayer.js#noteNativeFault`, `Player.svelte#fallBackToPage`): a player
error (MEDIA_ERR_DECODE, i.e. ExoPlayer's decoder or audio-track codes, or `naCreate` refusing) is recorded in
`audio.native.fault` BEFORE the element's error fires, so `nativeAudioWanted` is already false and the playing track moves
to a page `<audio>` at the position it reached instead of being retried on the same player. A network error is not a fault.
It holds for a day and for that app version only (an update tries again); Réglages says so under the switch, which still
shows the setting, with *Réessayer maintenant*. `node test/native/run.mjs` drives both (bridge 6 default, a code 3 fault).

**Downloads in the app's storage** (`OfflineStore.kt`, `lib/nativeoffline.js`, `lib/offline.js`; lot N4, bridge
version 5). On an APK that has it, a download's AUDIO is a file in `filesDir/offline`, fetched by the app itself
(`Net`: cookie, pin, `Accept-Encoding: identity`), named by a hash of the page's key — no key names a path — and
published only once the whole body is there (an empty or short body is an error, the `.part` dropped). The page keeps
what it LISTS (the `meta` record, now `native: true`, and the cover) in IndexedDB and plays the file from
`<origin>/__nsoffline/<key>`, which `MainActivity.intercept` answers from disk with byte ranges — for the WebView and
for the requests the service worker passes on (`ServiceWorkerController`) — and which the native player reads straight
off the disk (`NativeAudio`'s `localFile`). The WebView applies a request's `Range` ITSELF to what
`shouldInterceptRequest` returns (it reads `available()` as the whole size and skips the start), so the
body is the file from byte 0, cut at the range's end (`RangeBody`, `RangeBodyTest` models Chromium's
loader): a stream already positioned at the start was skipped twice, and every read past the first
broke a download on the page's own `<audio>`. The Blobs an older APK left in IndexedDB move over ONCE at launch
(`offline.js#moveDownloadsToApp`): 768 KiB pieces as base64 through `offPut` (each must start where the last ended),
`offCommit` checked against the Blob's size, and only then the IndexedDB copy is deleted; a refusal leaves the page's
copy exactly as it was, and nothing moves with less than the Blob + 64 MB free. At launch a file no record lists is
dropped and a record whose file is gone is forgotten. `test/nativeoffline.test.mjs` (the logic) and
`node test/offline/run.mjs` (Chromium: the move byte for byte, the play off `/__nsoffline/`, a new download, the
Réglages list at two widths) pin it.
**The app's own player holds the link too** (`YieldGate.holdPlayer`, `LinkNeed`): the page's lease is renewed by a
`setInterval` and the element's events, and behind a locked screen both stop — it expired after 45 s and the downloads
went back to full speed against the stream `NativeAudio` was reading, the very thing rule 1 forbids. The player that
pulls the stream is in the app's process, so it keeps a second, UNTIMED hold, decided from ExoPlayer's own buffer with
the page's thresholds (15 s to take it, 30 s to let go, resolved once per source, on every state and every 250 ms tick)
and released on pause, release or when the source is a download on disk. The two holds are independent: the page saying
"I am done", or dying, releases only its own, and the player letting go does not cut the page's. `YieldGateTest` holds
it (a 10-minute simulated lock stays yielding, the page's 0 does not cut it, the player letting go does not cut the
page's).

**Naming the audio output** (`AudioRoute`): a fault measured on the processed path sends ONE
CONNECTION of an output direct (see *Where the sound goes* in [playback.md](playback.md)), and a WebView cannot see what it
plays to, so the activity lists AudioManager's output devices (no permission needed; a Bluetooth
device's product name is its advertised name), ranks them the way Android routes media — Bluetooth
(A2DP, LE, hearing aid), USB, wired, HDMI, speaker — and pushes `{kind, name, conn}` to
`window.__nsAudioRoute` on every change (`registerAudioDeviceCallback`); the page reads the first one
through `NSNative.audioRoute()`. `conn` changes whenever the chosen device does (the radio gone and
back is two changes), prefixed with the process's start time so a stored verdict never matches a
later process's connection by accident. The name is reduced to printable characters before it
reaches a page. An older APK reports nothing: verdicts are then per page's own guess of the output
(the latency its context reports) and live until their retry.

**The car mode's triggers** (`CarTrigger`, `CarMotion`, `CarBootReceiver`; lot E and the
visibility/position lot — native only, no bridge change). The overlay's visibility is ONE formula,
in `CarVisibility`: **GPS first**. When the GPS trigger is on and the usage access granted, the
overlay exists only while a configured navigation app is really in front — Bluetooth no longer
keeps it over YouTube or the launcher (the old `gps || bluetooth` was the reported leak). The GPS
trigger off means Bluetooth alone decides (the documented mode, the platform cannot tell a car
radio from a headset); the GPS trigger on with no usable access — no usage grant, or no app watched,
`CarPrefs.gpsWatching` being that one definition — cannot see anything, so Bluetooth is the only
signal left and the settings' access row explains it. `manual` is NOT in the
formula: a tile or settings start shows the card once, then the first answer saying no navigation
app is in front takes it down (the close button and the notification remain the explicit way out).
A `DriveState` carries the foreground package, so the service applies that app's own position and
switches when Maps → Waze. `CarForegroundTest` and `CarVisibilityTest` hold the formula on the
JVM.

The foreground decision is `CarForegroundTracker` (pure, same test): `UsageStatsManager.queryEvents`
every second, the LAST meaningful `ACTIVITY_RESUMED` winning and staying sticky (a navigation app
guiding for ten minutes emits no new event), plus a one-off 6 h seed at start that skips the system
chrome. `queryEvents` returns null while locked (the previous state is kept) and needs usage access
(without it the trigger stays off, no crash). Transients: `com.android.systemui` and the permission
controllers are drawn OVER the map and are ignored outright — opening the notification shade must
not hide the card, and closing it emits no new event. Our own screens, the launcher and a real app
schedule the hide at `event + GRACE_MS` (2 s) and the 1 s poll lands it at **2.0–3.0 s**; coming
back inside the grace cancels it, and a real departure (YouTube, Messages) hides. The service and
the seed both skip system events, so no shade event can become "the last foreground app".
**No path keeps the card over a non-GPS app while the GPS trigger is usable**: `shouldDetach` no
longer asks `manual`, and `ACTION_REFRESH` attaches through `shouldAttach` (visible, not
suppressed, not dismissed, not attached) — once. The settings screen's `onPause` calls
`CarModeService.settingsClosed` (the same ACTION_REFRESH), the trigger reclassifies our own
package and hides, and the navigation app's resume reattaches; returning within the grace is no
longer left hidden. The only deliberate exceptions are the two explicit modes above (Bluetooth
alone, or both triggers off = a manual card until closed).

The screen being off skips the usage query; Bluetooth sinks are
`AudioManager.getDevices(GET_DEVICES_OUTPUTS)` and `registerAudioDeviceCallback` (no permission; a
headset counts like a car radio, hence the switch). Speed: fused location 1 Hz high accuracy plus
`lastLocation` only when younger than 30 s; after 3 s without a live fused callback the platform
GPS takes over for good. `Location.getSpeed() * 3.6`; 5 km/h and above is moving at once, below it
the answer stays "moving" for 5 s (the red light), and an UNKNOWN speed — no fix, a fix without
speed, 5 s of silence, no location permission — is always "moving" (no crash, keyboard stays
restricted). Listener on the main thread, `start`/`stop` idempotent; `CarMotionTest` (JVM) holds
the 5 km/h / 5 s thresholds.

**Only while the car is really there** (`CarWatch`, `CarBootReceiver`, `CarWakeReceiver`,
`CarWatchJobService`, `CarBluetoothReceiver`, `CarLifecycle`). `BOOT_COMPLETED` and
`MY_PACKAGE_REPLACED` (permission `RECEIVE_BOOT_COMPLETED`, receiver `exported="false"` — the
system still delivers these protected broadcasts) and `MainActivity.onResume`
(`CarModeService.startIfEnabled`) no longer start the service: they ARM `CarWatch` — the persisted
15-minute `JobScheduler` job, no notification and no service, Android owns the schedule — then look
ONCE on a worker thread. `activeNow` reads the last meaningful `ACTIVITY_RESUMED` of the trigger's
own six-hour seed and the audio outputs, and the service starts only when `CarVisibility.wanted`
says a trigger really wants it (a configured navigation app in front, or the Bluetooth trigger with
a sink). No notification exists at boot, on a resume, or in a pocket. `CarLifecycle.endsWithTheDrive`
stops everything on the first drive state that says the drive is over (the answer is known, nothing
visible, no card attached, no manual start, no settings screen), and the notification goes with the
card. `CarBluetoothReceiver` catches the car radio connecting (A2DP, headset, ACL — the Bluetooth
broadcasts a manifest receiver still receives, with `BLUETOOTH_CONNECT`): a connect looks and arms
the ladder, a disconnect only looks, and a running mode ends through the same rule. `watch` also arms
a bounded ladder (`CarLifecycle.LADDER_MS`: 10 s, 60 s, 5 min) of `CarWakeReceiver` alarms
(`ELAPSED_REALTIME`, never a wakeup), one look each: that catches a navigation app opened a moment
after the app, or reopened after a phone call, without polling — a rung found with the screen off
arms nothing. Past its last rung the ladder keeps going **once a minute while the app's music plays,
the phone charges and the screen is on** (`CarLifecycle.SUSTAIN_MS`; the process is already alive
for the player, and each rung is one `queryEvents`), which is the “music in the car, then Maps at
minute 7” flow; it stops with the music or the screen. “Arrêter” (the notification's action, and the
tile) is the person's own answer: it
disarms the job and the ladder until their next event (the app opening, the radio connecting, a
boot). A manual start is unchanged — the tile and the settings pass `manual`, which keeps the
service and its notification until the person stops it, and `manual` is still not a visibility
source (the card goes when no navigation app is in front). `CarPrefs.gpsWatching` is the one
definition of “the GPS trigger can see something” (switch on, an app watched, the access granted).

**The limits, assumed.** Android has no third-party callback for “an app came to the foreground”
(`UsageStatsManager.registerAppUsageObserver` and its siblings are `@SystemApi`, behind
`OBSERVE_APP_USAGE`), and `ACTION_SCREEN_ON` / `ACTION_USER_PRESENT` / `ACTION_POWER_CONNECTED` are
not on the implicit-broadcast exception list (developer.android.com, *Implicit broadcast
exceptions*), so a manifest receiver cannot see them. What is left is Bluetooth, USB and boot;
everything else falls to the 15-minute job, which is `setPeriodic`'s platform minimum — a navigation
app opened with none of those events is therefore noticed in **≤ 15 min**, and `queryEvents` returns
null while the device is locked, so nothing is seen then either. The sustain rung above shortens that
to **≤ 1 min** while the app is playing in a charging car. That job is the least visible
mechanism Android offers: it wakes the process, reads one window and stops, with no notification and
no service — against the permanent foreground service this replaced, which was the reported
notification. Android 12+ allows the boot/update broadcasts as background FGS starts
(developer.android.com, "Exemptions from background start restrictions"), and SYSTEM_ALERT_WINDOW —
already required to draw — is another exemption, which is what a Bluetooth-triggered start relies
on. Both services return `START_STICKY`, and `onStartCommand(null)` is handled: the car service
re-arms the trigger (no manual flag, no stale dismissal), the player stops when it has neither a
client nor a state, so no zombie notification survives. A refused background start
(`ForegroundServiceStartNotAllowedException`, or the Android 14 while-in-use `SecurityException`
for the location/microphone types) is caught: a plain `startService` is tried, then a notification
with a “Démarrer” action is posted — a notification action is an allowed start — never a crash.
Android 10+ requires a foreground service reading location while its activity is not visible to
declare the `location` type (`developer.android.com/develop/sensors-and-location/location/permissions`):
the car service declares `FOREGROUND_SERVICE_LOCATION`, `specialUse|location` (plus `microphone`
once the mic grant exists) and starts it with all of them, or the speed stays unknown while Maps
is in front. The `location`/`microphone` types are while-in-use: on Android 14 a service created
from the background (a boot/update start included) is refused those bits at `startForeground`, so
`goForeground` falls back to `specialUse` — the overlay still comes up, the speed stays unknown
until the person opens the app again; a tile/notification start (a user action) keeps them. This
lot adds no dependency: `play-services-location` is lot A's.
**The car's sleeves are real covers, not only grooves** (`CarCoverView`, `CarCovers`; no bridge
change). The overlay, the playlist tiles and the settings rows draw the album/playlist image when
one exists and keep the deterministic Sillon grooves as the placeholder (and as the final answer on
failure). The loader is one daemon thread, an in-memory `LruCache` sized to 1/16 of the heap
(3–8 MB), and a `filesDir/car-covers` disk cache whose file name is the SHA-256 of the URL — never a
path built from the URL. A tile asks at its own dp size; the decode is bounded by
`BitmapFactory.inSampleSize` and the encoded body by 4 MB; the disk directory by 24 MB / 300 files,
trimmed oldest-first at most once a minute. MINI, FULL and ULTRA ask for the same URL and share one
transfer (`CoverFanout`; a request from a newer track wins, the older answer is dropped by
generation). The session cookie is read only for the configured origin and `Net` enforces the same
rule again on every redirect; a failed URL is remembered for 60 s so a repaint never retries it.
**A cover URL is attacker-influenced, so it may only make the device fetch the configured origin or
Deezer's image CDN** (`*.dzcdn.net`, HTTPS only): `Net.get` takes an optional `allow` predicate,
asked on the first URL and on every `Location` before a socket is opened, and `CarCovers` passes
`coverAllowed`. A URL with userinfo, a private/loopback/link-local IP literal (`127.0.0.1`, `10/8`,
`172.16/12`, `192.168/16`, `169.254/16`, `[::1]`, `fc00::/7`, `fe80::/10`), another host, or
cleartext off the configured server is refused; the cookie still goes only to the configured origin
and the disk name is still the URL's SHA-256, never a path. A
closed settings screen cancels its queued loads before any of them opens a connection, and the
settings list fetches at most 12 sleeves (the pinned rows first): opening a 500-playlist catalogue
never fans out 500 requests. The request policy is one transfer per distinct URL: a panel page is
at most six cold GETs (zero once the process-wide read or the disk has them), and the fanout holds
ten simultaneous callers on a single transfer (`CarCoverCacheTest`). The disk bound is held by
a test too: ten 3 MB files under a 24 MB budget evict the two oldest; the file name is 64 hex
characters, never a host or a slash. The memory hit is a synchronous `LruCache` lookup that hands the
bitmap to the view's `invalidate()` in the same frame; no device was available for a frame-time
measure in this lot.

**The car overlay is a foreground service, not a second player** (bridge version 9, unchanged in
bridge 10; `CarModeService`,
`CarOverlayRoot`, `CarTileService`). It binds the same `PlayerService` (BIND_AUTO_CREATE), reads
`state()` and registers `onState`, and sends `transport(cmd, value)` — the MediaSession's own routing,
native skip first. The overlay is `TYPE_APPLICATION_OVERLAY`, `FLAG_NOT_FOCUSABLE
| FLAG_NOT_TOUCH_MODAL`. **The window is exactly the painted surface**: FULL/MINI are
`screen − 16 dp` wide at `x=8 dp`, bottom 92 dp; ULTRA is exactly 76 × 76 dp at `x=14 dp`,
bottom 104 dp (`WindowManager` interprets positive x/y under `END`/`BOTTOM` as distance from that
edge). No transparent side padding and no margin inside the window: those bands still receive
touches and used to swallow the GPS app's taps (a 90 × 180 dp window for a 76 dp button). **The
place is the person's**: a slot is stored per (navigation app, size) in `CarPrefs` — x from the
START edge and distance to the bottom, in dp (`CarPlacement`/`CarPositions`, pure and JVM-tested).
Defaults are the prototype's: FULL/MINI 8/92, ULTRA 76 × 76 at 14 from the END and 104 from the
bottom. FULL's transport row carries a 44 dp move handle in the prototype's empty 64 px balance
slot (tap + drag, light `CLOCK_TICK` haptic); ULTRA accepts a long press + drag on the disc, and a
long press that never moves still shrinks to MINI. Each delta goes through
`WindowManager.updateViewLayout`, clamped to the status bar / navigation bar / cutout insets,
re-clamped after layout, rotation and size change; release writes the slot for the app in front.
Measured in dp: 411 × 891 → FULL 395 × 286 at (8, 92), top 513, bounds x 0–16 / bottom 48–581;
ULTRA at x=321 (14 from the end), bottom 104, top 711, bounds x 0–335 / bottom 48–791. 360 × 640 →
FULL 344 wide at (8, 92), top 262; ULTRA x=270, top 460. `CarSettingsActivity`'s Position card
explains the gesture and resets all apps or one, immediately and with a toast (no dialog).
No size asks
for `FLAG_BLUR_BEHIND` (2026-12-14): Android blurs « the whole screen behind the window » with it,
and with it the bar and the card stopped Waze from taking any touch on a Pixel while the never-blurred
round button did not (mobile.md, « la carte ne bloque plus Waze »). The window alpha is 1: Android 12's
untrusted-touch cap applies to a window that lets a touch PASS THROUGH it, and this one is touchable
and sized to the card, so nothing passes. The person's 40–80 % opacity (default 62) is the card
FILL's alpha, `CarOverlayRoot.setCardOpacity`, as in the prototype's `rgba(14,14,12,glass)`:
titles (26 sp), labels (19 sp) and the lemon play button stay at 100 %. The toast is a separate
`FLAG_NOT_TOUCHABLE` overlay window at top 206 dp, 16 dp sides, alpha 0.8 (the highest value Android
12 lets a pass-through window use), so it never moves or widens the card. The service is
`specialUse|location|microphone`: `specialUse` keeps the overlay above the navigation app,
`location` keeps the speed updates coming once the activity is behind Maps, `microphone` keeps the
search keyboard's voice input alive; each bit is only requested when its grant exists, and a refused
union falls back to `specialUse` rather than dropping the overlay. Auto-start needs a configured
server, a trigger on, overlay access and usable notifications; the tile or the settings screen starts
it by hand. **There is one door to the settings**: the notification's Réglages action is a
`PendingIntent.getService` with `ACTION_OPEN_SETTINGS`, the SPA bridge calls
`CarModeService.openSettings(context)`, and the playlist ghost tile goes through
`CarHost.openSettings()`; all three lead to the same `openSettingsNow()`, which detaches the overlay
before launching the activity (with no service alive the helper launches it directly, since nothing
draws). The return path is `CarSettingsActivity.onPause` (when finishing) → `CarModeService.settingsClosed` →
`ACTION_REFRESH`: it clears the suppression, `CarTrigger.refresh()` reclassifies our own package and
hides, and the navigation app's `ACTIVITY_RESUMED` reattaches — through `CarVisibility.shouldAttach`
(visible, not suppressed, not dismissed, not attached), so one window, never two, and no
stuck-hidden card when the return happens inside the 2 s grace. `MainActivity` owns the `jsSink` into
the SPA (`__nsCarPlay` / `__nsCarFav`). `PlayerService.evalJs(js, onResult)` carries the page's
boolean answer back (false when no WebView/never our origin): `launch()` changes the screen and toasts
"Lecture : X" (or "Playlist lancée : X" for a playlist) only on true, and otherwise shows "Ouvre Neezer pour lancer la musique" on the current
screen — no bridge change, the callbacks are the existing hooks' return values.

**Linking the Deezer account from the app** (`DeezerLoginActivity`): there is no email/password
endpoint left that a server could call — Deezer's web one (`ajax/action.php` + reCAPTCHA) answers
403 since 2024, and the mobile gateway (`mobile_userAuth`, which *does* return an ARL) needs keys
extracted from Deezer's own binaries. So the only remaining path to an ARL is a real browser
session, and the app provides one: a throwaway WebView loads **Deezer's own login page**, the user
signs in there, and the `arl` cookie Deezer sets is read out of the jar and handed back through
`window.__nsDeezerArl` to `Réglages → Compte Deezer`, which saves it via `/api/settings` (already
validating + probing it). **The password never reaches the app or the server**; only the ARL
crosses back, and only to a page served by the configured server (`MainActivity.deliverArl` checks
the origin). That WebView gets **no `NSNative` bridge**. The Deezer jar is wiped on entry (so the
ARL is always the account just typed) and again on success (no second copy left on the device) —
scoped to `deezer.com`, never `removeAllCookies()`, which would log the user out of their own
server. Cookie arrival is polled (~600 ms, only while the screen is up): Deezer's login is an XHR,
so no navigation fires and there is no cookie-change callback to hook. Google/Apple SSO is refused
inside any WebView — email + password is the supported route. SPA side: `lib/nativeDeezer.js`.

**Car mode, the page side and the pinned playlists** (bridge 9, unchanged in bridge 10; lots A–E; SPA: `lib/car.js`,
`CarPlaylistsView.kt`, `CarSettingsActivity.kt`). The overlay is native and the WebView still owns
the queue, so the two sides meet at exactly two hooks, installed once by `App.svelte` (never on a
party/remote page): `window.__nsCarPlay(kind, id, title, payload)` launches a Flow (`startFlow`), a
track from its JSON (`player.playQueue`, context `track`), an entity (`playEntity(kind, id)`), or
the starred tracks (`favorites`: it reads `/api/me/favorites` then
`player.playQueue(tracks, 0, {kind:"favorites", id:"favorites"})` — still the one player, no second
engine) — and returns a boolean the service can report. `window.__nsCarFav()`
exists only while a track is current: it toggles that track's favourite and returns the optimistic
new state synchronously. `NSNative.carAvailable()` gates the SPA's settings card and the playlist
page's “Épingler pour la voiture” action (`NSNative.carPin`); an older APK has neither method and the
entries simply do not exist, while a newer APK facing an older SPA finds no hook and must say so.
`carPin` accepts two arities (the WebView bridge resolves an overload by argument count): the old
`(id, title)` and `(id, title, nbTracks)`. `lib/car.js` passes the count when the playlist page has
it (`data.playlist.nb_tracks`), so the tile says "42 titres" before the first `/api/me/playlists`
read; a page without a count still calls the two-argument form. The list is **capped at 24 pins**
(`CarPins.MAX_PINS`, the one gate in `CarPrefs.pin`): any page of the same origin can call `carPin`,
and the whole list is rewritten on every pin, so an unbounded list would grow without limit. An id
already pinned is updated in place at its rank (title/count) and still accepted at the ceiling; a
new 25th answers `false` — the SPA's own "Impossible d'épingler" — and the settings' pin action
says the reason. `CarPinsTest` holds the boundary on the JVM. `openCarSettings()` answers a real
boolean (`true` only when the launch was accepted); `lib/car.js` requires `=== true`, so an APK
from before the return value is reported as "Réglages indisponibles" by the new SPA instead of a
silent success. Older SPA + newer APK: the extra return value is ignored, and the two-argument
`carPin` overload is still there — no bridge version bump.
The playlist panel shows a built-in “Favoris” tile first, then `CarPrefs.pins`, six 84 dp tiles to
a page. “Mon Flow” is no longer one of its tiles: the `flow` launch kind stays in the bridge for an
older page, but nothing in the car surfaces it. The Favoris tile is not a playlist — it is never in
`CarPrefs.pins`, and cannot be removed or reordered — and its count is the length of the light
`/api/me/favorite-ids` `ids` array (track stars only), read with the same cookie on the same worker
as the catalogue; a 401, an offline read or a server without the route leaves the count unknown
(“tes titres aimés”) without touching the other tiles, and `/api/me/favorites` is never fetched
just for a counter (measured on the 8 000-track bench: 15 ms / 45 KB for 4 000 stars on the light
route, against 99 ms / 2 MB for the full one). Its catalogue is
`/api/me/playlists` read natively by `CarPlaylistSource` through `Net` with the WebView's cookie
(401 = session absent, not “server down”), and a failed read falls back to the pinned titles the
device remembers. The JSON stays additive for the car: `folders`, `folder_id`, `position`, `role`
and `owner` are ignored, and the catalogue keeps reading the `playlists` array. The endpoint is built from the **server root**: `Prefs.baseUrl()` may carry the
SPA's `/app` path (a person pastes the player's address) and the route never lives under it, while a
reverse-proxied prefix is kept (`https://host/musique/app/` → `https://host/musique/api/me/playlists`);
`Prefs.isServerUrl` still holds it to the one origin definition. If the jar has no cookie yet (the
tile can open the settings before the page ever loaded), one `CookieManager.flush()` and a second
read happen off the UI, then the request is still made without a cookie: its 401 or its login-page
HTML is more informative than "server down". The states are kept apart — session absente (401),
hors ligne, délai dépassé, certificat refusé, serveur en erreur (403/5xx), réponse inattendue (HTML)
— and every failure is retryable; the pinned rows are always announced as local ("épinglées").
A successful read is cached 60 s process-wide (`CarPlaylistSource.fresh`, covers and star count
included): the overlay is destroyed and recreated on every drop/reattach, and a fresh cache means
returning from the settings does not cost a second request; a 401 forgets it. A catalogue read made
by the settings screen alone keeps the last known count instead of erasing it; a panel that finds a
cached list with no count re-reads rather than showing “tes titres aimés” for a minute. The panel
labels a cache-served list
"catalogue mémorisé", so a stale list never passes for a live one. `CarSettingsActivity` seeds
its rows from that same cache on open (instant covers, no request), then re-reads on `onResume`
when the last attempt failed or the last success is older than 60 s, at most once every 2 s; a 401
there also forgets the process cache. Tapping a tile calls
`CarHost.launch` only — the service changes to the player and shows the single "Lecture : X" / "Playlist lancée : X" toast
when `__nsCarPlay` returned true, so the panel no longer adds its own "Playlist lancée". The built-in
Favoris tile launches the `favorites` kind (`LAUNCH_KINDS` on the service, `KINDS` in `lib/car.js`):
its read is asynchronous, so the PAGE owns the wording — “Chargement des favoris…” then “Lecture
des favoris”, or “Aucun favori pour l'instant”, “Session absente” on a 401, “Hors ligne : favoris
indisponibles”. The service stays silent for `favorites` on success (no “Playlist lancée” before a
queue exists) and only says “Ouvre Neezer pour lancer tes favoris” when the page refused
synchronously (older SPA without the path, signed out). Removing the synthetic Flow tile is not a
library cleanup: playlists named “Deezer · Flow” in `/api/me/playlists` stay ordinary rows,
pin-able and playable like any other — there is no reliable automatic flag to tell them from a
person's own playlist of the same name, so the app never deletes or hides a server row on a name
match.
The native search (`CarSearchView`) waits **700 ms** after the last key and needs **2 characters**
before calling `/api/search` (one call fans out to five provider searches), cancels the previous
`HttpURLConnection` on a new keypress or detach, and lets a late answer from an older generation be
dropped. Its suggestion strip is `WRAP_CONTENT` (GONE when empty), so a 640 dp screen fits the ABC +
passenger keyboard: 532 dp panel + 92 dp bottom margin with three results, 16 dp of headroom.
`CarSettingsActivity` is the full-screen Réglages → Mode voiture (manifest
`android:exported="false"`; reached only through `CarModeService.openSettings`, which hides the
overlay first), asks overlay, usage-access, location, Bluetooth and microphone through
`CarPermissions`, and never shows a confirmation dialog. Its **Position** card explains the drag
gesture and resets the saved slots — all apps, or one row per navigation app that has one —
immediately, with a toast. `webapp/test/car.test.mjs` drives the hooks
with injected player functions
(launch kinds, no session, remote, the favourite hook appearing/disappearing, the asynchronous
favourites launch and its empty/401/offline answers); `npm test` 455 and
`npm run build` pass. The Kotlin side is built by CI's `android` workflow; `assembleDebug`,
`lintDebug` and `testDebugUnitTest` also pass locally with JDK 17/SDK 34.

## Audit complet, lot 5 (suite) et lots 6 et 8 (2026-12-08)

- **`Net.get` lève une `HttpStatusException` typée** pour que Media3 classe un 4xx comme verdict (pas de nouvel essai) et non comme panne réseau.
- **Toute URL construite depuis `baseUrl()` passe par `CarPlaylistSource.apiUrlFor`** (retire `/app`) : sinon la voiture interroge une route de la SPA.

**The page tells the car mode which way a swipe goes** (`NSNative.setSwipeInverted`, optional: the page calls it only
where it exists). Left is the next title by default; the retired `invertSwipe` key is never read, because a person
turned it on to get exactly that.
