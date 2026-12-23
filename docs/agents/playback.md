# Playback: crossfade, output path, app core, list performance

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).

**A seek is answered by the server, or explicitly deferred** (`lib/audio/seekplan.js`, `Player.svelte`,
`neezer/webui/__init__.py`). A finished file (archived FLAC, cached Opus, upload, episode) answers a
byte `Range` with 206; the player seeks it directly. A source that is on disk but has to be encoded
answers `?start=<seconds>` with a 200 (`Accept-Ranges: none`, no length, `X-NS-Start`): the element
starts at 0 = that offset, so the page must NOT set `currentTime` or use `el.duration`; the bar reads
`offset + currentTime` and the track's own duration. `GET /api/stream/<id>/ready?q=` says which of the
three it is — `{ready, ranges, bytes, cached, offset, streaming}` — and the page chooses: reload the
bare URL and seek, reload with `start`, or keep the sound and poll (1 s, 1.5 s while `streaming`).
`seekableAt` only accepts a range whose END is finite: Chromium reports `[0, Infinity]` for a generated
stream, and treating that as a real range made every chase "land" without ever asking the server, so
the seek restarted the stream from 0. A direct seek that comes back to the start is chased after 4 s.
Measured: FLAC 80 % seek = 1 request, 930 836 B, TTFB 2.9 ms, Chromium lands at 240.24 s / 300;
Opus `?start=240` = 1 116 423 B, TTFB 98 ms, exact sample (silence 1.000 s at `-ss 119`, none at
`-ss 121`). A seek is watched only until it **lands** (`seekVerdict`: landed / lost / waiting, then
`watchSeek` disarms): leaving the watch on `timeupdate` made a position 4 s later look like a missed
seek and chase the OLD target — the "it jumps back to where I clicked 10–20 s ago" report. One chase
maximum if it never lands, then the bar is the real position; a new seek and `onEnded` cancel the
watch. `test/native/run.mjs` B3: seek 0.92 s, playback reaches 6.16 s, **0 `/ready` after landing**.
The server contract is in [server.md](server.md); the native player's seek uses the same plan, and its
own held path is in [android.md](android.md).

**A transport action the person takes always wins.** Play, pause, next, previous and seek are applied
at once, even while the player is recovering from a refused resume, switching source or chasing a
stream. Those internal states may gate the *automatic* transport, never the person's command, and each
recovery/switch/chase handler is cancelled when a newer action lands — `recoverPlayback` used to stay
true forever after a source that never answered, leaving the icon on “playing” and every pause/play
press with no effect. The first load gets a grace (a slow start is not a failure), no skip waits on a
timer, and a pause is effective in under 500 ms in every state, measured by
`docs/repro/e2e_transport_repro.py`. A visible `playbackStatus` says “reprise”, “changement de
qualité” or “buffering”, so silence never looks like playing.

**What is saved or reported about a track is read while the ELEMENT carries that track, and closed
at the track change itself** (`Player.svelte`). During a change of track — a paused one included,
the sleep timer's « fin du titre » — `current` is already the next title while the element still
holds the one that ended: `savePodcastProgress` wrote that position onto the next episode
(measured in Chromium: a `finished: true` POST for an episode never played; 0 now), so it returns
unless `trackKey(cur) === curId` and no load is running. The listen is closed synchronously at the
change (`closeListen`), and only its request waits for the ladder's last rung: closed at the rung, a
title skipped before it was charged to the one before and never reported (A heard 200 s, B skipped
after 3 s, then C: reported as A 223 s; now A 200 s and B 3 s). An episode LEFT in the middle
(« Suivant », another title, an error) keeps its place the same way (`leaveLoadedEpisode`, read before
`curId` moves; `podcastProgress.js#leaveEpisode`/`sendLeftEpisodes`): on the device at once, one POST
behind the new title with the listen, nothing if the server already has it; it lost up to 15 s
before (contract `playback/leave-episode`, replayed by the native core). A pause is followed as a TRANSITION (`notePodcastPause`), never as a `$:` on the
store: that statement re-runs on every `$player` update, and a volume drag on a paused episode was
25 forced POSTs (0 now). A load that was superseded is recognised by its token (`loadToken`,
checked after every await), never by comparing track ids — a duplicate in the queue carries the
same id.

**On a `?start=` slice the element's time is not the track's.** Every write to
`audio.currentTime`, and every range read, goes through `elementTime(t)` (track time minus
`audioOffset`). A target BEHIND the slice's start is decided before `seekPlan`, which reads the
element's ranges in element time: there it is just a small number the slice has buffered, so the
seek went « direct » and landed on the slice's start — it is chased from the server instead. A
slice reopened at `pos` by a recovery reports `pos` at its first `timeupdate`: progress counts only
past `recoverFloor = pos + 0.25`, or a broken slice was reloaded every 0.8 s for ever.

**Deezer off or out passes an unarchived title at once, and a queue of them stops.** `<audio>` cannot
read the stream's `X-NS-Error`, so the probe (`/api/track/<id>/probe`) carries it as `cause`
(`deezer-disabled`, `deezer-unreachable`), still `available: true` — never a verdict. On a cause,
`Player.svelte#passRefused` skips without a reload, one toast per run, and stops after
`PROVIDER_SKIPS_MAX` = 10 titles with « Deezer est désactivé sur le serveur : lecture arrêtée » (the
native rule, nz-core `player/fault.rs`). Measured on `perf_api --serve` (Deezer off, the 4 000-title
playlist, nothing archived): stop in **1.15 s, 20 stream requests, 10 probes, 2 toasts**; the old
code had not stopped after 60 s (54 stream requests, a toast every ~5 s).

**A prefetch of the next track steps aside; it never trickles.** The next track's preload
(`lib/playcache.js#prefetchTrack`, through `lib/offline.js#fetchYielding`) must never take the link
from the track being played. While a watched element wants it (`lib/netyield.js#playerWantsLink` —
the prefetch's own hold does not count, since it holds the link itself), no request is started, and
mid-body the request is ABORTED and resumed with `Range: bytes=<received>-` once the element lets
go; a body the server cannot resume is restarted from zero, never read at 4 KB/s. The trickle was
measured and rejected at 16 KB/s (CDP, 150 ms, 40 s tracks): 4 KB/s is 27 % of the link, and it still
cost the playing track — a next at 1 s took 29.5 s against 20.9 s without the preload, a next at
14 s took 87.7 s against 25.9 s, with four watchdog reloads. With abort + Range (2026-11-26, median
of 3): 16 KB/s cold 20.8 s against 20.9 s (0.995 ×), hot 26.7 s against 25.5 s (1.047 ×), no reload,
blob incomplete at the tap (22 KB of 320 KB in 14 s) so the tap streams as before; 64 KB/s cold
3.9 s against 3.9 s, hot 0.3 s against 4.2 s with the whole blob on the device and **0** stream
request at the tap; LAN 0.3 s, 0 request. The preload starts 3 s after a track change
(`PREFETCH_DELAY`): starting early costs nothing now that it steps aside. The download path keeps
its own trickle for a live transcode (it cannot restart cheaply), and `fetchYielding`'s defaults are
that path byte for byte (`node test/download/run.mjs` unchanged).

**A tap on a track whose head is on the device makes a sound at once** (`playcache.js#prefetchHead`,
`Player.svelte#startHeadHandover`, `GET /api/stream/<id>/head`). The head is the track's first six
seconds, Opus 64 kb/s, as ONE FINISHED file — ~48 KB on real music, a length and byte ranges, unlike
the stream a cold track gets. The preload asks for it FIRST, before the whole file (`runPrefetch`),
because it is what the next tap costs: 48 KB is 0.75 s of a 64 KB/s link where the whole FLAC is
20–60 MB and cannot arrive at all. `resolveSource` uses it only when nothing better is on the device
(a download or a complete blob wins) and not on the app's own player (a blob plays in the page, and
the native side would see a six-second track); a crossfade's incoming never takes it either — the
head is for a tap that starts from silence. The player then opens the full stream on the idle
element at the point the head ends (`?start=5.7`, so its own zero is that moment and `audioOffset`
carries it) and swaps in the way a quality switch does, before the head runs out: the head's own
`ended` is never the end of the track. Every way out is covered — no swap in 8 s keeps the head to
its end and continues on the same offset; a seek past the head leaves it at once; a new track
cancels it. The element being loaded is declared to `netyield#needLink`, because it is paused until
the swap and `elementWants` would otherwise say no: a preload must step aside for the person's own
next sound. The same holds for EVERY paused element loaded for the person's own action — a skip's
or a crossfade's incoming, a recovery — each declared with `needLink(el, true)` and given back with
`needLink(el, false)`. Measured (2026-11-26, `node test/prefetch/run.mjs`, median of 3, 40 s noise tracks on a
FLAC archive, CDP 150 ms): at 16 KB/s the head of the next track lands **33.4 s** into the current
one — the playing element keeps the link until its own file is comfortably ahead, which rule 1
demands — and the tap then sounds in **0.2 s** against **4.5 s** streaming, with the hand-over
opening **20 ms** of no audible element and no `waiting` over 100 ms; at 64 KB/s and on LAN the
whole-file preload already wins (**0.3 s**, 0 stream request at the tap) and the head is unused. A
source opened at an offset carries only what is LEFT of the track, so `shownDuration` keeps the
track's own length on the bar and in the media session.

**Depth 2 wins no tap the window does not already win, and the head is worth its 47 KB**
(`node test/prefetch/run.mjs --depth 1|2`, 2026-11-27, median of 3, the same 40 s noise tracks on a
FLAC archive, CDP 150 ms, three taps per run: cold at 1 s, hot at 14 s, and a third 8 s after the
hot one landed). Two depths × three links:

| link | depth | cold (1 s) | hot (14 s) | preloaded | 3rd tap (+8 s) | on the device |
|---|---|---|---|---|---|---|
| LAN | 1 | 0.3 s | 0.3 s, 0 req | 360 KB | 0.3 s | blob |
| LAN | 2 | 0.3 s | 0.3 s, 0 req | 673 KB | 0.3 s | 2 blobs |
| 16 KB/s | 1 | 21.0 s | 26.9 s, 1 req | 23 KB | 23.1 s | nothing |
| 16 KB/s | 2 | 20.7 s | 26.7 s, 1 req | 22 KB | 19.4 s | nothing |
| 64 KB/s | 1 | 3.9 s | 0.3 s, 0 req | 360 KB | 0.2 s | head |
| 64 KB/s | 2 | 3.9 s | 0.3 s, 0 req | 509 KB | 0.3 s | blob |

On a slow link the depth changes nothing — the link, not the window, is the limit, and the track
after next is never reached before the tap — and the third tap streams as the second did. On LAN
depth 2 does hold two whole tracks (673 KB against 360 KB), yet depth 1 answers the third tap in
0.3 s too, from the head the re-armed window fetched during the 8 s between the two taps; at
64 KB/s depth 1's head answers it in 0.2 s, faster than depth 2's complete blob. **Recommendation:
keep depth 1**, the default (`cache.prefetchCount`): depth 2 spends up to **313 KB more per track
played** and has not won a single tap in these traces.

The head, measured at the SAME tap moment with and without it (`--head 0` aborts every
`/api/stream/<id>/head`; the full preload still runs): at 16 KB/s a tap sounds in **0.2 s** on the
head against **4.5 s** without it, the hand-over opens **20 ms** with no `waiting` over 100 ms and
continues on `?start=`; on LAN both are 0.3 s because the whole blob wins and the head is unused.
The measured head is **47 KB**. Six seconds are therefore enough and a longer one buys nothing:
each extra second costs 8 KB (half a second of a 16 KB/s link), there is no hole left to remove,
and a longer head arrives *later* — the playing element keeps the link until its own file is ahead
(33.3 s here), so the extra seconds delay the moment a tap could use it.

**THE ORDER OF THE CHAIN** (`lib/audio/graph.js`, the person's rule of 2026-12-13, the same contract as
the native engine): `source → LEVEL (normalization × « Gain » × volume, one gain per source) → transition
fade (per source) → Σ → [10 EQ bands + bass shelf → its compressor] → output → [mono/balance] →
[LIMITER] → look-ahead (a delay) → destination`. Brackets: in the path only while it can do something.
- **One factor, applied once.** Normalization, the « Gain » bar (or the automatic gain) and the volume are
  scalars: `levelFor()` multiplies them in the linear domain and one GainNode per source carries the
  product (`mixer.rs#Playing::sync_level` on the phone). It ramps in LINEAR gain: a linear ramp's error is
  a triangle whose slope is bounded by the step, a dB ramp's steepest point is at the loud end, where it is
  heard. τ 10 ms when the volume moved (a slider drag never steps, the ear hears the finger), 50 ms
  otherwise, 20 ms linear on the phone. Honest saving: a multiplication is nearly free; what costs is a
  filter or a compressor that does nothing, and those leave the path (next point).
- **A stage that cannot act is not in the path** (`lib/audio/stretch.js`, `tone.rs`). A band at 0 dB, the
  shelf and compressor at bass 0, the limiter while nothing raises the level (no boost, no positive
  gain, no bass, no balance): absent. A stage enters behind a closed gate for 20 ms (its filters settle,
  the look-ahead fills), then crosses in 40 ms with complementary linear gains; it leaves the same way, 1 s after
  the last band came to 0 so a drag across 0 dB rebuilds nothing. With everything at 0 the samples that
  come out are the ones that went in (`audiochain.test.mjs`, `nz-audio/tests/vectors.rs`).
  Measured, old chain against new (web: Chromium's offline render of 120 s, median of five, in units of a bare
  source → destination; phone: release build, the callback's own CPU clock, two runs on a loaded machine):

  | settings | web, old → new | phone, old → new | sound, old against new (web) |
  |---|---|---|---|
  | nothing | 18.9 → 1.5 | 14-19 → 13-17 ns/frame, bit-identical | −90 dB |
  | normalisation + volume | 16.2 → 1.9 | 60-62 → 18-28 | −90 dB |
  | 3 bands up | 18.7 → 7.3 | 59-62 → 27-29 | −83 dB |
  | ten bands, bass, everything | 21.0 → 19.7 | 151-193 → 98-104 | −78 dB |

  The saving is the ten filters and two compressors that did nothing. With everything on there is almost nothing left
  to save on the web. On the phone the old chain also played 0.28 dB louder: its idle limiter's make-up.
- **The bass lift is one more filter of the same cascade**, not a second equalizer. It cannot be folded
  INTO a band: a peaking band is a second-order section centred on its frequency, the lift a shelf that
  is flat under 60 Hz; the product of the two is of order four and no single section equals it. What is
  merged is the pass over the samples.
- **An element nothing routes** (the pure path, the direct path, the app's old player) carries the volume on
  its own `volume`; a routed one plays at 1 (Chromium applies the element's volume before the source node,
  the spec does not say so and iOS ignores it outright:
  [Apple, *iOS-specific considerations*](https://developer.apple.com/library/archive/documentation/AudioVideo/Conceptual/Using_HTML5_Audio_Video/Device-SpecificConsiderations/Device-SpecificConsiderations.html)).
  Anything that starts an element calls `syncElementVolume(el)` instead of copying another element's volume.
- **The limiter is the last stage that can change a level**, after the balance, which can RAISE a sample (the
  W3C stereo law folds the far channel into the near one: +6 dB at a hard pan). One limiter: the balance used
  to need its own. The meter's tap is what enters it.
- **The limiter is the identity up to full scale** (`loudness.js#LIMITER`: threshold 0 dB, knee 0, 20:1,
  2 ms / 60 ms; the same table in `nz-audio/src/dynamics.rs`). It stood at −0.5 dB. A finished master
  touches 0 dBFS, so with NO effect that changes a level (an animation open is enough to wire the graph)
  it cut every peak by up to 0.5 dB, and `DynamicsCompressorNode`'s automatic make-up,
  `(1/curve(1))^0.6`, raised everything else by 0.285 dB. Measured in Chromium on a −8 LUFS master with no
  gain: residual against the input **−40.2 dB** (worst block −33.2) at −0.5 dB, **−152 dB** (float
  rounding) at 0 dB. What passes full scale now is what WE raised, or a lossy decode's overshoot (below).
  +3 dB of drive leaves at +0.99 dBFS for +0.90 before: the device clips that remainder, 26 dB under the
  sound against 22 dB for no limiter at all.
- **A decoded Opus/MP3 passes full scale on its own.** Float decodes of masters peaking at 0 dBFS: −5.6 LUFS
  +2.1…+3.5 dB, −8 LUFS +1.8…+2.7, −12.3 +1.0…+1.6, −17 none. The platforms know it: Spotify asks for −1 dBTP
  (−2 for loud masters) and caps a positive gain 1 dB under full scale outside « Fort », where a limiter works
  (−1 dB, 5 ms / 100 ms); of 60 000 tracks measured by Archimago (2025), 44 % pass +0.1 dBTP, worst +5.9.
  So the limiter moving a little on a loud title with the graph wired is the truth, not over-sensitivity.
- Sources for the order: foobar2000's guidance to put the limiter at the END of the DSP chain because
  earlier DSPs can push peaks over 0 dBFS ([hydrogenaudio](https://hydrogenaudio.org/index.php/topic,77154.0.html),
  [ReplayGain applied before DSPs](https://hydrogenaudio.org/index.php/topic,113491.0.html)); Media3's
  `DefaultAudioSink` runs the user's processors before its own chain and applies `setVolume` at the
  sink ([DefaultAudioProcessorChain](https://developer.android.com/reference/androidx/media3/exoplayer/audio/DefaultAudioSink.DefaultAudioProcessorChain)).
`test/audiochain.test.mjs` walks the built graph (a spec-faithful stand-in, `test/fakeaudio.mjs`) from
the source to the destination and pins this list node by node, with the balance on too (red on master:
the volume was no node and the balance's wet path ended on the panner).

**The same sound on the web and on the phone.** The engine used to have its own compressor (another knee, a
one-pole detector, no look-ahead). `nz-audio/src/dynamics.rs` is now the algorithm all three browser engines
carry (`dynamics_compressor.cc`: exponential knee, adaptive release every 32 frames, sine warp, 6 ms of
look-ahead, make-up), and `tone.rs` the same biquads. `webapp/test/vectors/sound.json` holds the parameter
table and Chromium's own output for a fixed input, written by `test/soundvectors/run.mjs`:
`nz-audio/tests/vectors.rs` must match it under −50 dB, and `test/norm.test.mjs` reads the same table, so one
side changed alone fails.

**The normalisation has FIVE notches and a switch** (−16 / −14.5 / −13 / −11.5 / −10 LUFS). The two in-betweens
are stored and sent as their LOWER neighbour plus a step (`fx.normalize` + `fx.normalizeStep`, the party's
`norm` + `normStep`, a preset's `norm` + `normStep`): a client that does not know them plays the neighbour,
1.5 dB away, never « off » (`loudness.js#splitNorm`, `Normalization::split`). A step counts only beside its own
neighbour, so a level written by an older client wins over a stale step.

**THE TRANSITION GAIN NEVER JUMPS** (`graph.js#fadeElement`, `#setFade`, `#valueAt`,
`Player.svelte#retireElement`, `#cancelCrossfade`). The person's rule, 2026-12-13: with the crossfade on,
a title's transition gain is either ramping smoothly or at 1 after a finished transition. Three causes
broke it, each measured on the sound:
- **A skip in the middle of a fade CUT the outgoing title and SNAPPED the incoming one to 1**
  (`cancelCrossfade`: `stopElement(x.old)`, `setFade(audio, 1)`): a step of 0.68 and 0.34 of full level
  in one 128-frame quantum. Now the outgoing title is RETIRED — down from where it is to 0 over
  `SKIP_FADE × level`, then stopped, reset to 1 (silent and empty: the gain an idle element carries),
  its blob URL let go — and the incoming one keeps its envelope: taken up to 1 from where it is when the
  player stays on it, left where it is when the next transition starts from it (a skip, a pause). Whoever
  needs the retiring element waits for `retired(el)` (≤ one SKIP_FADE: `armCrossfade`,
  `startHeadHandover`); a quality switch cuts it short (`forceRetired`).
- **A ramp re-armed from `param.value`**, which is the last RENDERED quantum's value, already behind
  `currentTime`. The graph now keeps the curve it scheduled and computes the value at the re-arm time
  the way the spec interpolates a value curve (Web Audio §1.6.3, linear between points) — `valueAt` —
  where the new curve then starts. A param moved by automation it does not model
  (`setTargetAtTime`, a linear ramp) is `forget`-ten and read from `value` as before.
- **A value curve is ALONE on its param's timeline** (`graph.js#fadeParam`, 2026-12-22): clear from 0,
  then the curve, never a `setValueAtTime` (nor `cancelAndHoldAtTime`, which leaves one) at its start.
  `currentTime` names the quantum being rendered; an event that lands after the gain was computed in it
  is late, and Chrome 158 moves a late SET to the next quantum but not a late CURVE
  ([`ClampNewEventsToCurrentTime`](https://github.com/chromium/chromium/blob/main/third_party/blink/renderer/modules/webaudio/audio_param_handler.cc)):
  the set ends up after the curve and wins. The leaving title held its level through the whole fade then
  was cut, the incoming one stayed silent then jumped. The heavier the render (a phone), the likelier:
  40 « Suivant » under a loaded graph, a jump of 0.72 to 0.99 in 7 runs of 8, now 0 of 10, ≤ 0.071
  (part E). A tap that measures on the page's thread (a ScriptProcessor) invents jumps of its own when
  the page is late (0.37 seen, the same 23 ms delivered twice): measure in an AudioWorklet.
- **`setFade` is the one instantaneous write, and on an AUDIBLE element** (playing, buffered) a value
  other than the one it has becomes a 60 ms ramp (`GUARD_RAMP`). On a paused, empty or loading element
  it lands at once — nothing is heard moving.
- **`fadeDone` waits for the audio thread's `ended`, the timer is a net at the fade + 0.25 s.** Racing
  the timer at the fade's own length cut ramps short: the "playback" latency hint renders in bursts, so
  60 ms of wall clock passed with part of the ramp rendered and the retired title was cut at 0.38.
  For a title LEAVING the air only (`retireElement`, `fadeDone(..., { audioClock: true })`), the net goes
  by the AUDIO clock (2026-12-14): fired while the context runs and `currentTime` is short of the ramp's
  end, it waits for what is left, at most 1.5 s more. One CI run in ~16 had cut a title fading out from
  0.675 at 0.529. **Never for a wait a person is behind**: the same rule applied to every `fadeDone` held a
  « Suivant » (it awaits its soft ramp) up to fade + 5 s on a lagging CI context, the next tap replaced it,
  and `test/flowfade/run.mjs` counted 2 moves for 3 taps. A tap plays NOW; a late click on an overloaded
  machine is the lesser harm. `test/audiochain.test.mjs` « a lagging audio thread » holds the clock still
  and checks both sides, and the cap.
Measured (`node test/gainramp/run.mjs`, 44.1 kHz, one sine per title, largest change of a title's level
between two 2.9 ms quanta; a cut is its level, the steepest ramp the player schedules is ~0.07): a skip
1.5 s into a 3 s fade **0.681 → 0.055-0.056** (two runs); six « Suivant » 150 ms apart on a fast link **0.959 → 0.073-0.076**,
and the titles in between, which used to sound at FULL level (1.03) for a moment each, now hold
0.12-0.34 on their way (they were ready before the next press; on a slow link 0.00) in and out. `test/audiochain.test.mjs` samples the param 1 ms at a time across
interruptions: a 60 ms ramp interrupted twice, a 3 s fade turned round, `setFade(1)` on an audible
element at 0.4 — largest step 1.000 on master (a ramp re-armed from a stale `value` started from it),
≤ 0.026 now.

**Pause and play are softened with the manual changes** (`Player.svelte#softPause`, `#rampUp`,
`#rampIfParked`, `#manualFadeSeconds`). With « Adoucir les changements manuels » on (`fade.onSkip`,
under the crossfade), a pause takes the TRANSITION gain — never the person's volume — down to 0 over
HALF the manual-change time (1.5 s → 0.75 s; « coupe douce » → 30 ms), THEN pauses the element; a play
sets the paused element's gain to 0 and ramps it up from its `playing` event (or first `timeupdate`,
whichever comes first). A play during the pause's ramp reverses it from where it is (the element never
paused), a pause during a play's ramp the same; each ramp takes `d × (level left)`. Every pause goes
through the store's `playing` → the transport block (button, lock screen, remote, party, sleep timer),
so all of them are softened alike; the store, the icon and the listen count pause at once, only the
last 0.75 s of sound is still on its way out (equal-power: half the level 0.5 s in, silent at 0.75 s —
the « pause in under 500 ms » rule is the person's command taking effect, and it does at once; the
person ASKED for this tail, and only with the setting on). A skip pressed during that ramp lets it finish before replacing the
source. Not softened: setting off (unchanged, measured 0.05 s to the element's pause), the app's own
player (its volume crosses the bridge), and the DIRECT path in a hidden page (timer-stepped volumes
could hold the pause for a minute) — those pause at once. A pause during a crossfade retires the
outgoing title over the same time. Measured (`test/gainramp/run.mjs`): pause → silent 0.83 s, element
paused 0.81 s, largest step **0.006-0.012** (master: 0.904, paused 0.05 s); play → full 0.69 s, step 0.006;
pause then play 0.3 s later → lowest level 0.74-0.81, never paused, step 0.007.

**A burst of « Suivant » lands on the last title** (`loadToken`, `armCrossfade`'s `xfade !== mine`,
`cancelCrossfade`'s arming branch). Checked on the web after the native report of 2026-12-13 (« ça
charge plein de titres entre deux »): six presses 150 ms apart, a 1.5 s link to the first byte — 6
stream requests started, **1 served** (the last title's; the five others aborted before their first
byte), **0** audible quanta of the titles in between, the last one heard **1.61-1.71 s** after the last
press (0.1-0.2 s over the link), with or without the fade; on a fast link 0.13 s. Master did the same with
the requests; what it got wrong was what was heard (see the transition gain above). No debounce: the
first press of a burst is still the one that plays at once.

**Native: the start never waits for gains or bounds, and that is exactly why a burst needs its own guard**
(`nz-core/src/player`, wire-checked against the web in `nz-core/tests/wire_playback.rs`). A tap sends
`GET /api/stream/<id>` with no `q` (FLAC, the web's default) at once; the bounds of the current and the next title
(`?db=-45`) follow beside it, current first, and the gains are asked async (`Job::Gains`, `GAIN_LATE_GRACE_S` 2 s
late grace, only the unknown ids of the moved window). Why: the old start blocked on those round trips and sent the
preload stream before the tapped one. Number: first sound **31–41 ms** after the tap with **1** request before it,
against 90 ms. The round trips were also the only thing that absorbed a burst of taps, so any « don't wait »
change needs a burst test: `BURST_SETTLE_S` = 0.3 s makes a manual start of a different title within 300 ms of the
previous one wait up to 300 ms, a newer tap cancelling it; a lone tap or the first of a burst never waits (Android's
double-tap timeout). `skip::a_burst_of_next_plays_only_the_last_row_asked`: **0** titles fetched or heard in
between, the last one audible **715 ms** after the last tap (was 1 068 ms; 2 820 ms on the
reported bug); without the guard, 8 taps 120 ms apart opened and played **6** titles in between.

**Native: a start that asks the network first runs OFF the player's worker, and the last choice wins** (`Player::ask`,
`Player::choice`, compared under the machine's lock; a seek is not a choice). Why: a radio, an album or the Flow held the
worker for its whole round trip, so a title tapped meanwhile was silent, then lost its queue to the late answer. Number:
that tap sounds in **41–53 ms** with the answer still held (`player::tests::latest`). A next title whose loudness or bounds
are being asked is built when they land, at the latest `PRELOAD_HOLD_S` (10 s) before the end.

**A pause is an action too (native and web): a start answered after it is installed PAUSED** (`Machine::held`; web
`stores.js` `held`), so « Lecture » plays it at once with no new request; a fault or the end of the queue is not a pause.
On the web every `await` before a play goes through `player.starting()` (`signal`, `current()`, `play()`), never
`playQueue`; the engine's own moves are `next` / `follow` / `halt`, which are nobody's choice (`test/latestart.test.mjs`).

**Native: the next voice opens from the warm copy, or `PRELOAD_LEAD_S` (20 s) + the crossfade before the end —
never at the start of the current title.** Why: the web's incoming element loads about fade + 4 s before the end; an
early network voice was a full stream request competing with the tapped one. Number: « Suivant » onto a preloaded
title sounds **170–218 µs** after the tap with **0** stream requests (`playback/next`);
`preload::the_next_voice_waits_for_the_end_of_the_row_or_its_copy`.

**Benching the web player.** Its audio elements are not in the DOM: wait on `window.__nsAudioPath()`. A long FLAC
keeps the media request open, so the page never goes quiet: serve a 40 s file. The server log's order is the order
of the answers, not of the requests. In a Rust test, build `tokio::time::sleep` inside the runtime
(`async { sleep(..).await }`), or the worker thread panics.

**Crossfade + silence trimming** (`components/Player.svelte`, `lib/edges.js`,
`neezer/webui/edges.py`). Two ideas that need each other: masters carry a beat of digital silence
at each end, and a crossfade that ignores them fades one track's silence into another's — the gap it
was meant to remove. The server measures the bounds once per (file, threshold) with ffmpeg's
`silencedetect` and caches them; it **never archives to answer**, so asking about the next track can
never start a download, and a file that is not on disk simply answers `ready:false` and plays
untrimmed. A trailing silence is one that runs to EOF — and current ffmpeg CLOSES it at the flush
(`silence_end` equal to the stream's end, measured on 6.1 across mp3/ogg/opus/m4a/flac), where older
builds left it open; reading only the open form meant the tail was never trimmed on any recent
ffmpeg, so both caches are versioned (`edges3-` server-side, `audio.edges.v3` on the device) and a
fix to the measurement must bump them again. **A trim is for the EDGES and nothing else**: at most
10 s at either end (`MAX_EDGE_TRIM`; it was 30, and a quiet 15-s outro was cut — heard as a skip in
the middle of the song), never past a decode that stopped short of the container's `Duration`, and
the player drops bounds measured on a file whose length is not the track's (`Player.svelte#edgesFor`,
`EDGE_LENGTH_SLACK`). The handover happens at the **start** of the fade, not its end: the incoming element
becomes `audio` and the queue advances there and then, so the seek bar and the lock screen name the
track you are beginning to hear. A manual skip is not an overlap — it gets a 60 ms ramp, long enough
to kill the click of a cut mid-waveform and short enough to be inaudible as a delay. Crossfading
needs the Web Audio graph, so like the effects it is off by default (see the note in `graph.js`
about a suspended AudioContext silencing a backgrounded tab) — except on the direct path (below),
where the same equal-power curve runs on the two elements' volumes.
**No skip waits on a timer.** A backgrounded WebView fires timers as little as once a minute, and a
crossfaded skip used to start its overlap on a `setTimeout(0)` and its softened cut on a 60 ms one:
"next" on a car radio sat on the old track for anything up to that minute (measured with timers on
20 s boundaries: 2-17 s, now 0.15 s — `test/skip/run.mjs`). A skip's overlap starts synchronously,
the short ramp's wait follows the fade's own clock (`graph.js#fadeDone`: an `ended` from the audio
thread for a routed element; a hidden page snaps a direct ramp under 0.3 s, which nothing could step
anyway), and every crossfade deadline (start, give-up, end) is also checked on `timeupdate`
(`xfadeTick`), which the media pipeline fires whatever the page's timers do.
**The fade is measured in TRACK time, a head is not the track, and the two elements stay two**
(`Player.svelte#trackLength`, `maybeCrossfade`, `armCrossfade`, `giveUpCrossfade`, `startHeadHandover`;
`test/flowfade/run.mjs`). Reported 2026-12-03 in the Flow, where the next title is always fresh, so a tap mostly
lands on its HEAD (six seconds, `lib/playcache.js`): (1) the head's hand-over mapped the head element onto the
idle one, leaving `els` with the SAME element twice — from the first hand-over on there was no idle element: no
crossfade at all (natural or skipped) and no further hand-over (the next head ran out into a gap); (2) the head
element's `duration` (6) was read as the title's length, so the next fade was "due" at once — the tapped title
faded into the one after it within a second, on the element the hand-over was loading, and the sound ran one
title behind the screen. No fade is armed while `curIsHead` or a hand-over runs, a `?start=` slice adds its
offset back, a skip's overlap may start on the head (capped at 2 s so the hand-over, which needs the outgoing
element, still opens the stream before the head ends), and a skip whose title is not playable after
`SKIP_READY_MS` cuts ONTO the element already loading it instead of requesting the stream a second time.
Measured (3.5 s to a stream's first byte, heads on the device, fade 3 s, skip 1.5 s; old → new): a « Suivant »
heard after 3.15 / 3.65 / 6.55 s with ≤ 0.2 s of overlap → 0.1 s with 1.45 s; 3 taps moved 4-5 titles → 3; 83 of
185 steady samples where the screen named another title than the one heard → 0; with no head 6.6 s → 3.55 s;
graph and direct, phone and desktop, Flow and album the same.

**The length the person sees is the TRACK's, never the element's while it plays a head or a slice**
(`Player.svelte#shownDuration`, which feeds `player.setProgress`, so every rail — mini bar, full-screen
phone and desktop — the lock screen's `setPositionState` and the Flow's "time left"). Reported 2026-12-04:
« la transition s'affiche comme une courte piste (6 secs) qui ensuite passe à la vraie piste ». A « Suivant »
overlapped (or cut) onto a title whose head was on the device adopted the head element, `audioOffset` 0, and
`shownDuration` fell through to `audio.duration`: the head's own `HEAD_SECONDS` = 6, until the hand-over to
the `?start=` stream ~5.7 s later restored the track's length. The sound was right; the rail ran a 6-s title
to its end and then grew. While `curIsHead`, the shown length is `$current.duration`, as `trackLength()`
already did for the fade's deadline. `test/flowfade/run.mjs` samples every `.seek` rail's `max` and the last
`setPositionState` duration every 50 ms in all seven scenarios: old code, the five with heads (graph and
direct, overlapped and plain cut, Flow and album, phone and desktop) each showed **334-336 rail / 350-351
session samples of 12-s titles as 6.01 s** over three taps (~5.6 s per tap); fixed, 0 / 0 in all seven. Any new source that holds only part of a track (a head, a slice, a preview) must say so
to `shownDuration` before its first `timeupdate`.

**Behind a locked screen the app's next-list is a LEASE, not the queue** (`Player.svelte#updateNativeNext`,
`nativeplayer.js`, `android/…/NativeAudio.kt`). The page names what follows and the app follows it while its activity is stopped;
bridge 10 names **32 titles visible and up to 200 compact entries when the activity stops**, and asks the page for more
(`window.__nsNeedNext`) once at most every 30 s when four remain. This matters because the native player made the page silent to
Chromium: an audible page is the one the Page Lifecycle API does not freeze, so the page may stop running entirely and cannot
re-name the list — the old ten-title lease then ended in silence until the app was reopened (`test/native/run.mjs` freezes a
40-title queue through 36 ends). The app also retries an IO failure by itself while stopped (2/5/10 s, three times; a 4xx or a
decode error still fails fast), keeps the renderer important while it owns the sound, survives the renderer death without releasing
its player, and marks the session paused when the list really ends instead of leaving a "playing" notification. **A title that cannot
be played costs that title, not the list**: a non-retryable failure while the activity is stopped consumes the entry and starts the
next one (three in a row at most), reported as a `fault` on the advancing state so the page never records a player fault for one bad
file. And the player that streams holds the link for the downloads itself (`YieldGate.holdPlayer`, 15 s to take it / 30 s to let go
on its own buffer), because the page's lease is renewed by timers a locked screen stops. `repeat=one` is
restarted by the app; `repeat=all` wraps to the hint length; the Flow pre-chooses a batch of ten when the activity stops (past it,
a frozen page still stops). Old APKs keep the ten-entry behaviour; old SPAs have no refill hook and are never sent a list they
would drop whole (32 KiB `MAX_AUDIO_CMD`).

**WHERE THE SOUND GOES: DIRECT OR PROCESSED** (`lib/audio/output.js`, `lib/audio/timekeeper.js`,
`graph.js`, `Player.svelte#renewElements`, `android/…/AudioRoute.kt`). Played through a Bluetooth car
radio (a Kenwood on AAC), the music "sounded sped up, as if pieces were being cut out", and switching
the rhythm analysis or the automatic latency off changed nothing. Nothing COULD: the full-screen
player's animation had routed the element through `createMediaElementSource`, which is one-way for
the element's whole life, and the analyser's `addModule` had moved the context's rendering onto the
AudioWorklet thread for the context's whole life. On Android that thread hands the device its audio
through a FIFO, and an A2DP sink pulls in bursts large and irregular enough that the FIFO can be
padded with silence and then drop what arrives late (Chromium 40133762 — AudioWorklet + `latencyHint:
"playback"` on Android; and the "Bluetooth + WebAudio + background = stutter" every metering PWA has
filed). The browser's own media pipeline — what every other music app uses — has none of it. **And it
comes and goes**: the same phone on the same radio, reconnected, played cleanly again. So the route
is a policy, `audio.output`, and in its default it is MEASURED rather than assumed:

- **auto** (default): processed everywhere, Bluetooth included — and DIRECT the moment the timekeeper
  measures the processed path losing audio, for as long as the fault can be expected to last: THIS
  connection of this output (`audio.glitchRoutes[routeKey]`, whose `conn` the Android app changes every
  time the output comes back), until a retry. The retry happens at a TRACK CHANGE (`retryIfDue` in
  `loadTrack`: the source is being replaced anyway, so routing the element then is inaudible) 15 min
  later, then 30, 60… up to 4 h while the fault keeps coming back (each retry that finds it costs one
  eight-second window of it); six clean windows in a row on the processed path forget it
  (`noteGoodWindow`), and a new connection starts clean. The context that lost the audio is never
  used again (`requestContextReset`: closed once no routed element plays through it, the engine
  starting over on a fresh one — the state a reconnection cured when it was reported). Réglages →
  Audio says which path, why, and when the next try is, with "Réessayer maintenant".
- **direct**: nothing is ever routed. The normalization and the crossfade ride on `element.volume`
  (the gain can only turn a track DOWN — volume stops at 1 — and the fade is stepped by a 25 ms timer
  AND by every `timeupdate`, since a background WebView may throttle timers: coarser, never stalled);
  the EQ and the bass lift are off; the animations read a COPY (`captureStream()` → a
  MediaStreamAudioSourceNode on `analysisBus`, never toward the destination), rebuilt on every track
  (a MediaStreamAudioSourceNode is bound to one track) and let go when the engine stops, at which
  point the context is SUSPENDED — a phone in a car with its screen off has one stream open, the
  element's. The copy's timing is the context's, not the element's, so the animations are only as
  close as the two output latencies are (no look-ahead: nothing audible goes through the delay).
  Auto uses the same machinery while a fault is being corrected.
- **graph**: always processed, as before; a measured fault is only reported (a toast, the log).

**The first track of a session is normalized like the next one** (`Player.svelte#loadTrackInner`,
`graph.js#setElementGain`). `setTrackGain` used to write through `currentEl`, which is only set at the
first `play()`, so the ReplayGain of track 1 was lost and only track 2 onward was normalized (measured
in the probe: track 1 peak 0 vs +7.3 dBFS on track 2 with normalization high). Every handover now names
its own element (`setElementGain(audio, gainFor(track))`, and the same in `moveSourceToFresh`,
`switchQuality`, `handOverToFresh`, `adoptIncoming` and the late catch-ups); `graph.js` already keeps
`pendingGain` for an element that is not wired yet and applies it before its first audible frame, on the
graph node, on the direct path's volume and for the native element. No ramp is needed on the first
track: the gain lands when the strip is built, at the head of playback. `test/nativegain.test.mjs` pins
the equal volume of the first two elements and the trap that was removed.

**A level the person changes mid-track moves THAT track; a gain that merely arrives late does not.**
`graph.js` re-applies `normalization` to the node it has, so the SPA has always honoured the first
case; the native engine could not, because the loudness is copied onto the voice when it is built
(`mixer.rs#Playing::loudness`) and nothing heard a later one. `nz-audio` now has
`Engine::set_current_loudness(id, loudness)` (`MixerCmd::SetCurrentLoudness`): it is called ONLY for
a deliberate level change — `Player.svelte#onNormalizationChange`, "the one mid-track change the
[static-gain] rule doesn't apply to: the user asked for it" — and is a no-op when `id` is not the
voice playing, so a call that races a track change never lands on the next title. A gain that arrives
on its own waits for the next voice; that is what `GAIN_LATE_GRACE` (2 s) protects in the web player.
Measured on the phone's queue: **−10.40 dB** at High for a 0 LUFS track (`docs/agents/mobile.md`,
*Tests and emulation*).

**The log says what the handover got, so "it is not levelled" is answerable.** Every track start writes
one line (`logInfo("load")`, diagnostics on): `gain -10.0 dB (normalisation medium) for <track uuid>`.
`gain none` means the track has no measured loudness at all — `Track.gain` is null on the server and no
client can invent it (that is the DATA answer, and the only fix is a measurement); a number with a flat
library means the LEVEL (`normalisation off`, or a level the person did not expect). `test/gain/run.mjs`
pins both lines on the shipped graph, with the numbers the graph must hold (0.676 for −10 dB at medium).
A `gain none` that is *not* the level is now repaired on the server: a current verdict whose loudness was
lost (ffmpeg aborting inside ebur128, retried without the meter) is measured again by the nightly window
(`analysis.repair_loudness`, one decode per track — [server.md](server.md), *Gain and lyrics no longer
come from Deezer*), and `tests/test_gain_repair.py` pins it (master: gain stays null; fixed: −4.1 dB → `gain
-4.1 dB` at the client).


Leaving the graph needs a NEW element: the idle one is replaced at once, the playing one hands its
track over to a fresh one at the position it has reached (seek at metadata and again at `canplay`,
measured 3.78 s landed for 3.79 s expected), and where that cannot land (a live first-play stream
that cannot seek) the next track's load does it, since its new source goes onto a fresh element
anyway. A failed mid-song hand-over is not retried on the same track (each try is a stream request).

**Mono and left/right balance are for the EARS, never for the analysers** (`lib/audio/pan.js`,
`graph.js`). The processed chain is `… → output → [GainNode(channelCount 1, explicit) →
StereoPannerNode] → limiter, when it can act → look-ahead → destination` (*The order of the chain*); the stage is inserted only while `audio.mono` is on or
`audio.balance` ≠ 0, and the default graph connects `output` STRAIGHT to the look-ahead (0 extra
nodes, 0 added latency). `output → analysisBus → analyserLo/Hi / scope / rhythm` is wired BEFORE the
stage, so the rhythm analyser, the stereo scope and the visualizer keep the ORIGINAL stereo signal —
a mono fold would erase the two channels the scope exists to draw. Mono is the W3C speaker down-mix
`0.5·(L+R)`; balance is the W3C stereo-panner law (for a mono source, the equal-power
`cos/sin((b+1)·π/4)`, centre 1/√2 per side, −3.01 dB, deliberately not made up: a √2
make-up would lift a hard pan into the limiter). A live change ramps `pan` (τ 12 ms) and
enters/leaves the stage through a ~48 ms dry/wet fade whose complementary gains sum to 1; the mono
channel-count change happens while the wet path is silent, so nothing clicks and a throttled timer
never leaves silence. The settings are `audio.mono` / `audio.balance` in localStorage (pan.js, not
stores.js). Direct playback and the Android app's player have no graph to insert the stage into: the
card disables its controls and says « Disponible en lecture traitée. ». A remote control does not
mirror these two keys — they are a property of the output that actually plays — so the card is not
shown there.

The **timekeeper** watches the playing element once a second, in windows of 8 s of uninterrupted
playback (a seek, a stall, a track change or an implausible tick starts a new one), against four
clocks: the element's own position (a routed element is pulled by the context: dropped frames make
it run FAST, padded silence slow — healthy is a few hundred ppm plus a render burst of quantization,
0.25% worst on the model of what Chromium measured; "sped up" is a few percent), the context's clock,
how fast the output timestamp's mapping moves (healthy: one 21.6 ms burst step now and then, 2.4 ms/s
worst; padded-then-dropped gaps: 13-31 ms/s; the bar is 10), and `AudioContext.playbackStats`
underruns where Chrome has them (1% of the time). A window past 4% pace, 3% underrun or 25 ms/s is a
verdict on its own — the simulated fault in `test/output/run.mjs` was convicted 5.2 s after it began;
a milder one needs a second bad window in a row, so one bad moment on a loaded phone is not a
verdict. On the direct path a verdict while the animations copy the sound stops the copy for the
session. Every bad window (and one good one a minute) goes to the diagnostic log;
`window.__nsAudioPath()` says which path the music takes, why, and which context (`serial`).
`test/output.test.mjs` pins the policy (the connection scope, the doubling, the clearing), the
detector on healthy and broken readings, and the volume envelopes; `test/output/run.mjs` drives the
whole thing in Chromium.

**The equalizer's meter lives only while its card does** (`lib/audio/saturation.js`,
`components/AudioEffects.svelte`). The tap is refcounted and free when nobody listens; the subscription
starts when the card intersects (`rootMargin: 160px`) in a visible page and stops when it scrolls away, when
the tab is hidden, and on unmount. **It moves at the display's rate, whatever it is**: one reading per
`requestAnimationFrame` (web) or `withInfiniteAnimationFrameMillis` (native), no timer, no 60 assumed. The
movement is written in dB per SECOND (`createBallistics`, `FxGauge.kt`, the same numbers): attack at once,
fall 40 dB/s, a mark held 1 s on the highest value then falling 20 dB in 1.7 s (IEC 60268-18), so 60, 90 and
144 Hz draw the same curve (test). Bars and marks are CSS custom properties written only when they moved by
0.2 % of the scale, never Svelte state; the figures change at 4 Hz.
**The lamp is lit by the limiter's own gain** (`DynamicsCompressorNode.reduction`, ≥ 0.1 dB), held 250 ms,
up in 90 ms, down in 320 (the motion tokens), no glow in eco. It used to be computed as peak before − peak after over one window while the
node delays the sound by 6 ms: a transient inside the first window and not yet in the second read as a
reduction nothing had done. Its state is its accessible name, no live region.
Presets: built-ins are code and refuse « Mettre à jour »; a user preset carries the ten bands, the bass lift,
the « Gain » bar and « Gain automatique » (`eqpresets.js`, `presets.rs`); one saved before the gain is 0 dB and
leaves the automatic switch where it is.

**LA PRÉVISION DE SATURATION** (`lib/audio/forecast.js` = `nz-audio/src/forecast.rs`, held to the same numbers
by `webapp/test/vectors/forecast.json`). Whether the limiter will work is COMPUTED from the settings: no title is
played through the chain, nothing is fitted on songs. In ten lines:
1. `u(f) = |H(f)|`, the product of every filter in the path (bands and shelf): the combined curve, two
   neighbours at +6 dB are one bump of +8, not +12.
2. `S(f)`, the share of the energy at `f`: the published average spectrum of recorded music (Pestana et al., AES 135,
   2013), so +6 dB at 62 Hz costs what the lows hold and +6 dB at 16 kHz next to nothing.
3. The energy's lift is `ΔE = 10·log ∫S·u²`; the peak can never rise by more than `G∞ = 20·log max u`.
4. The peak is between the two. Split the curve at a height `t`: what is under `t` is at most the title's own
   waveform `t` times as high (its peak: `t`), what is over it comes back as a band-limited noise of energy
   `∫S·(u−t)₊²`.
5. The highest peak of such a noise over its r.m.s., on a four-minute title, is Rice's: `κ = 10·log(2·ln(2·f₀·T))`,
   14.2 dB with `f₀` the spectrum's r.m.s. frequency.
6. In units of the title's own peak: `lift(u) = min over t of [ t + k·‖(u−t)₊‖ ]`, `k = 10^((κ − crest)/20)`,
   `crest = peak − r.m.s.` of the title, which its measured loudness gives (a master peaks at 0 dBFS).
7. That minimum is a NORM of `u` (Peetre's K-functional between L∞ and L²), so by construction: flat = 0 dB; raising
   one band by x dB raises it by x at most; cutting never raises it; it is continuous; `ΔE ≤ lift ≤ G∞`.
8. Peak at the limiter = 0 dBFS + normalization + gain + volume + `lift`, then the bass compressor's own static curve.
9. Over 0 dBFS with the ENERGY's lift alone: « Saturation probable ». With `lift` only: « Risque de saturation ».
10. « Gain automatique » = minus what is over, never more: it moves when a setting or the title does, never
   during a title by itself.

The formula was CHECKED afterwards on 14 signals (9 decoded masters, 5 synthetic) × 46 curves, against the true
peak of the filtered signal: median error −0.13 dB, |error| 0.77 dB median, 5–95 % from −3.3 to +3.0, worst
under-announcement −7.7 dB (a synthetic brick wall, +12 dB at 16 kHz). With each title's OWN measured spectrum:
0.72 dB median, so no spectrum is stored on the server. `max(curve)`, what AutoEq (`preamp = −(max + 0.2)`) and
VLC-style « réduire le préampli d'autant » do, is safe and wrong the other way: +3.9 dB median, +15.9 worst, i.e. a
gain of −10 for one band moved a little. Equalizer APO's analysis panel shows the same peak of the curve;
Poweramp and JRiver leave a limiter to it; Wavelet follows AutoEq's preamp.
With the automatic gain the limiter may still touch the few peaks the forecast missed: it stays, and the
lamp and the figures stay the measured truth.

**« Gain »** (`fx.gain`, −20…+20 dB by 0.5; 0 = not there). The range is VLC's preamp and Equalizer APO's use;
foobar2000's ReplayGain preamp and Poweramp's preamp are ±12…±20 too. It is also what replaced the old banner
(« Risque de saturation, le limiteur réduit de… », its baseline, its 900 ms gesture and its 160 ms hold): the words
are about the SETTINGS and the title, so they do not blink with the music and nothing comes and goes under
the faders.

**The ten faders are columns on a wide screen with a mouse, rows on a phone** (`AudioEffects.svelte`;
`@media (max-width: 720px), (pointer: coarse)` — the owner asked for horizontal EQ sliders on mobile, see
webapp.md), both the app's one slider (`Slider.svelte`, webapp.md): a 6 px rail, a 20 px thumb, a 44 px hit
area, filled from 0 dB, with the measured band level as a 30 % tint in the rail (its own −60..0 dBFS scale,
never read as a gain). `test/eq/run.mjs` measures the geometry at both widths.

**THE APP CORE IS RUST TOO** (`webapp/appcore`, compiled to `src/lib/appcore/appcore.wasm`, reached
through `lib/appcore/core.js`). The interface's own logic — not the DOM, the logic — where the
JavaScript allocated as it went, on the main thread, in the paths that must not stutter:

- **`sync.rs`: every time-sync estimator the app has.** The listen party's NTP clock
  (`party/clock.js#ClockEstimator`), the host's line (`party/anchor.js#AnchorFit`), the guest's
  audio-clock bridge (`party/engine.js#makeClockBridge`) and the output clock the animations, the
  lyric line and the party host share (`audio/latency.js`). Each did its robust statistics the
  obvious way — a median was `[...xs].sort()`, an estimate built and dropped four to six arrays — many
  times a second, in the one subsystem where a collection pause is a late chunk. Now fixed rings,
  nothing allocated once built: an estimate 16.3 → 1.4 µs, the host's add-and-read 1.13 → 0.19 µs.
  What stays in JavaScript is the READING (only the browser can call `getOutputTimestamp()`) and, for
  the output clock, a mirror of its outputs refreshed after each reading, so the dozens of reads a
  second never cross into the module. The timeline's one-line arithmetic (`party/timeline.js`) and the
  engine's Web Audio orchestration stay JavaScript on purpose: a call into wasm costs more than
  `t.p + (S - t.t) / 1000` does, and nodes can only be scheduled from JavaScript.
- **`tracks.rs` + `fold.rs`: the track lists' search and sort** (`lib/tracklist.js`, used by
  `TrackBrowser.svelte` and `Playlist.svelte`). The lists lowercased every title, credit and album of
  every row on EVERY keystroke (12 000+ strings on a 4 000-track favourites page) and again inside the
  sort comparator — and the answer was wrong for a French library: a code-unit comparison put "Éric"
  after "Zazie", and "beyonce" did not find "Beyoncé". Now a list is indexed once when it changes
  (reconcile.js keeps its identity when it did not): every field FOLDED — case and accents dropped,
  ligatures spelled out, typographic quotes made plain — into one buffer, each sort order computed on
  first use and kept, a keystroke one pass over folded bytes. Measured on 4 000 tracks: a keystroke
  0.46 → 0.11 ms, a keystroke under a sort 0.62 → 0.20 ms, for a 2.3 ms build paid once. The
  unfiltered, unsorted view never touches the core — it is the list itself, the same array — and a
  page without WebAssembly still filters and sorts the old way (`tracklist.js#fallback`).

How it is loaded and shipped: **a separate module from the analyser**, on purpose — that one is
200 KB and loads when an animation needs it, this one is 63 KB (23 KB gzipped) and a party guest with
every animation off, or anybody searching their favourites, needs it at once. `main.js` fetches it
once the first screen has painted; hosting and joining a party await it (`routes/Party.svelte` loads
it on the landing screen, since the tap that joins must create the AudioContext synchronously, and a
session started without it starts its clocks a moment later); the output clock simply takes no
reading until it is in, which is what "no mapping yet" always meant. Every object is a HANDLE freed
by `free()`, with a FinalizationRegistry behind it for a handle whose owner was collected unfreed.
No dependencies, `build.rs` stamps a hash of `src/*.rs`, the binary is committed and
`test/appcore.test.mjs` fails when it is stale — the rhythm crate's rules exactly. That test holds
each estimator to its JavaScript ORACLE (`test/reference/sync.js`) number for number on the traces
it exists for (heavy-tailed asymmetric queueing between clocks 60 ppm apart, a device that slept, an
element read from a jittery timer through seeks and stalls, a context rendering in bursts whose
mapping steps and drifts), the index to a model of what folding means (Unicode's own decomposition,
marks stripped) on every sort, direction and query, and both to being faster. `party.test.mjs` and
`latency.test.mjs` run on the Rust; `test/party/run.mjs` and `test/rhythm/run.mjs` were re-run on it
(guest heard −1.1 / +0.1 / +0.1 / −0.3 ms from the host steady / after a seek / a pause / a skip;
frames −0.7..+0.6 ms against the output clock, 100% on time).

**What a big list costs the main thread is measured in a browser too** (`webapp/test/ui/run.mjs`,
long-task time under a 4x CPU throttle, median of five rounds). Two causes came out of it that no
language change would have touched:

- **The window's rows are keyed by POSITION** (`TrackList.svelte`), not by track. Every keystroke of a
  search (and every sort) handed the window a different track at each position, so all ~30 visible
  rows were destroyed and rebuilt — DOM, five store subscriptions, a cover and an artist line each —
  and that, not the filtering, was the keystroke. Recycled, a row just gets a new `track`: `Cover`
  already resets on a new source, and `TrackRow` drops a gesture begun on the previous track so a
  swipe can never commit on the wrong one. Ten letters typed into 4 000 favourites: **470 → 55 ms**.
- **The offline cache stores the response's TEXT** (`apicache.js`). IndexedDB structured-clones what
  it is given, synchronously, and a 4 000-track list is 4 000 nested objects — cloned on every visit.
  The text comes from a `clone()` of the response, read after the caller has its data: `res.json()`
  parses straight from the bytes, and putting `text()` + `JSON.parse` on the critical path measured
  WORSE than the clone it replaced. Records an older build wrote as objects still read. Opening the
  favourites: **315 → 154 ms**; the playlist 304 → 216; a sort 97 → 52.

**Why the DOM stays Svelte.** "As much Rust as possible" stops at the DOM, deliberately: a Rust UI
framework reaches the DOM through JavaScript glue on every node it touches, so it cannot render a list
or a player faster than Svelte's compiled DOM calls — measured frameworks land level with it at best —
and it would put a few hundred kilobytes of wasm in front of the first paint that the code-splitting
work above took out. Rust goes where it wins: arithmetic over many values, state that must not
allocate, work that must be identical everywhere.

- **The transport effect never restarts an ENDED element.** Between the element's `pause` and `ended` events a
  microtask runs the transport effect with the store still "playing" and the element paused; it used to `play()`
  the finished track, whose late `play` event (`onElPlay` → `player.play()`) undid the sleep timer's
  `advancePaused` — « À la fin du titre » then played the next title. `endPending()` holds the restart until
  `onEnded` has run for that track (`endSeenFor`); after it, a press on play at the queue's end restarts as
  before. Measured: `test/player/run.mjs` 23/24 → 24/24 (red on master, now in `webapp.yaml` benches).
- **A sleep timer that stopped the music comes back on the next play**, for 5 min (`SLEEP_REARM_MS`; Pocket Casts'
  « Auto Restart Sleep Timer »). The first play spends the offer; any choice, « Désactiver » included, clears it.
  One rule in two places: `sleep.js#offerRearm` and `Machine::rearm_sleep`, inside the command's ONE lock.
- **« Vider la file » hands back its own undo** (`player.clearUpcoming()` returns it, the toast runs it): exact restore
  while nothing touched the queue, the cleared rows after an edit, nothing once another queue plays.


**The output chain's order, and the transition gain (the owner's contract, 2026-12-13; web and native
the same).** Decoded source → loudness normalisation (per source) → the person's volume → the tone
(EQ, bass lift and its compressor, mono/balance) → the safety limiter LAST, right before the output. The
crossfade/skip/pause gain is a TRANSITION gain per source, upstream of all that; it either ramps from
where it is or rests at exactly 1, never steps (a skip during a crossfade, a queue replaced: the voice heard
leaves on the 60 ms cut; a seek is not a transition and stays sample-exact). A burst of next/prev/taps resolves to the LAST row asked: nothing
in between is fetched beyond what was already in flight, decoded or heard. With « Adoucir les
changements manuels » a pause rides the transition gain to 0 over half the skip fade and then pauses (the
session says paused at once), a play rides it back from 0, a toggle mid-ramp reverses from the current
value; the volume is never touched; without the setting a pause is what it was. Native numbers and the
mechanisms: [mobile.md](mobile.md) (*Lecture : l'ordre de la chaîne…*).

## A bench that checks a seek serves byte ranges (2026-12-21)

With `Accept-Ranges: none` the player can only chase the position, and « a tap on a lyric line
plays from it » fails for a reason that is not the app's (`webapp/test/lyrics/run.mjs`).

## A refill belongs to the queue it was asked for (2026-12-22)

- `lib/topup.js` (the radio's refill) compares `player.queueId()` before and after the `await`: it moves when a
  queue is installed or cleared, not when it is edited, stepped through or refilled (`starting()`'s counter does
  move on a skip, so it is not the queue's identity). Without it a radio's answer landing after « Lire » on a
  playlist was appended to it (61 titles for 60), and « Vider la file » filled up again. The in-flight flag and
  the 5 s floor are per queue; the `exhausted` guard stays (it is what ended a request every 250 ms).
