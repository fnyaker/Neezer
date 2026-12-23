# Animations (viz): worlds, skins, scope, projector

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).

**This file owns the canvases, not the interface's motion.** A page, a sheet, a menu, a row or the
player's chrome arrives through [transitions.md](transitions.md) (tokens, the three levels, the eco
switch and the source lint); what a visualizer, a world or an eco grade does is here.

**« Animations de l'interface » off is not eco.** It stops the interface's motion (`data-still`,
`ui.motionOff`) and leaves every canvas running: the visualizer, the worlds and the scope stop only with eco
(web and native alike, 2026-12-03). A canvas never reads `motionLevel` to decide whether to draw.

**A performance claim is measured in CPU time and decided by a COUNT, never by a wall clock.** The
`vizcore` micro-benchmarks hold the Rust ports to "measurably faster than the JavaScript they replaced".
`test/vizcore.test.mjs`'s scope test asserted `rust < js * 0.95` on `hrtime` best-of-5, and a shared CI
runner turned it red once (PR #228: Rust **49.1 µs** against JavaScript **50.7 µs** — 0.97 — on code that
reads 42 against 71 on a quiet machine): the process had been descheduled, and wall time charged that to
whichever side was measured in that window. It now times `process.cpuUsage()` (1 µs on Linux; time the
process did not run costs nothing), alternates which implementation goes first in each of seven paired
rounds, and asserts TWO things — Rust is the faster of the pair in at least **6 of 7** (a count, which a
real 0.6× win takes under any load) and the **median** pair ratio is under 0.85 (so a collapse to "1 %
faster" cannot pass on the count alone). Measured over **10 consecutive runs at loads 9.6 → 18.2** on 16
cores: 10/10 green, Rust faster **7/7** every time, median **0.59–0.66**; the absolute numbers moved
54.6 → 96.5 µs (JavaScript) and 32.5 → 57.8 µs (Rust) with the load while the ratio did not move at all.
**It is nevertheless skipped when `CI` is set** (owner decision 2026-11-24, « on vire les tests de perf
en CI »): the ratio survives a load this process imposes on itself, not a runner that deschedules it
between the two readings — the suite ran it red there with 5 of 7 rounds (run 44179476640). The body
is untouched: `npm test` without `CI` still runs it, and [testing.md](testing.md) says what a skip
means for a green check.

**Animations** (`webapp/src/lib/viz/`): a mode registry (`off`, `bars`, `pulse`, `scope`, `aurora`,
`smart` — `modes.js`), a palette whose SOURCE the user picks (cover art / the spectrum itself / fixed
schemes), which the player's strip takes too (one flat fill per bead, the theme's accent only while a
title has no sleeve) — and quality tiers that `auto`-resolve from the device. Two kinds of
scene come out of
`lib/viz/index.js`, and the host has to know which: **`gl`** — EVERY mode is the WebGL2 engine
(`scenes/gl.js`) with a policy for which WORLD it shows (`pulse`, `aurora`, `bars` and `scope` are
one fixed world each — `pulse`, `aurora`, `spectrum` and the `scope` instrument — and `smart` lets
the genre choose among all 50) — and **`2d`**, what a device with no WebGL2 gets instead
(`createFallback`): `scenes/scope.js`, the oscilloscope on a canvas, for the scope mode, and
`scenes/bars.js`, the spectrum on a canvas, for every other. `Visualizer.svelte` therefore owns TWO canvases and shows the one the
scene's `kind` asks for: a canvas has one context type for its whole life. `scene.update()` runs on
every analysis frame (~94 Hz, so a beat is never missed) and `scene.draw()` on rAF under the user's
frame cap — the two rates are separate on purpose. Réglages → Animations configures all of it around
a live preview (sticky, so it stays in view while the controls under it are moving it) and a readout
of what the engine currently believes, down to the world it chose.

**THE ANIMATIONS' CPU SIDE IS RUST TOO** (`webapp/rhythm/src/viz*.rs`, reached through
`lib/viz/core.js`). The PIXELS stay on the GPU, in the worlds' GLSL — a browser runs no other
language there, and drawing them on the CPU in any language would be tens of times slower. What the
CPU does for them is in the same crate as the analyser, instantiated a second time on the page from
the module the worklet already compiled (`loadVizCore` → `rhythmBinary`): no second download, no
second compile, a memory of its own. A core that cannot load (no WebAssembly — which also means no
analysis to draw) rejects like a chunk that could not be fetched, and the host leaves the canvas
empty.

- `viz_motion.rs` is the MUSICAL READING (`lib/viz/musical.js` is now its face: the same `m`, the
  same `stamp` / `count` / `genre` objects for its whole life, refreshed in place after every
  analysis frame). `viz_scene.rs` is the GL scene's arithmetic: the spectrum resampled onto the
  texture's 128 texels and max-held between pictures, its release in beats, the band shares, the
  history row per sixteenth, the clocks extrapolated to the instant of the picture, and the whole
  uniform block — packed at `glsl.js#MUSIC_OFFSET`, handed over BY NAME once (`SceneCore`), so the
  layout still lives in one place. It also holds the rig's CROSSOVER (`uPump`): three ways —
  20-160 Hz, 160 Hz-2 kHz, 2-16 kHz, the power the analyser reads off the FAST spectrum (`ways` in
  the frame, carried to the projector held over the frames its throttle drops) — each against its
  own recent loud level, thrown out at once and falling back with a cone's mass. The `soundsystem`
  world's subs, mids and horns each move on their own part of the music: they used to share one
  slow swell (the mix's balance), with the kick added to the mids to make them move at all, and
  read off the energy bands (whose low end is a 170 ms window) the subs peaked a quarter of a beat
  after the kick. Pinned in `vizcore.test.mjs` on a kick and an offbeat hat: the subs and the horns
  peak half a beat apart. A picture is asked for in two halves, `prepare` (the clocks and
  the spectrum, which the drivers read) and `pack` (the block, once they have run). `viz_scope.rs`
  is the oscilloscope's trigger, per-column min/max and auto-range; `viz_bars.rs` the canvas bars'
  levelling. The scope's wave buffer holds ONE window of `size` per channel, the right after the
  left, whatever its capacity: a live Scope's window shrinks (the max over its subscribers), and
  reading the right at the capacity froze it on stale samples (a silent channel drew a 0.6 trace).
- What stays in JavaScript is everything that is not arithmetic — which world, the dissolve, the
  flash policy, the resolution governor, the WebGL calls — and the worlds' DRIVERS: a few lines
  each, and crossing into the core and back costs what they do.
- **Every object is a HANDLE** (a 1-based slot; 0 means none), and nothing allocates once built,
  so the page's typed-array views on the core's memory stay valid from frame to frame — they are
  re-made only when a grow replaces the buffer (`viewer`). A FREED object's views must never be
  written again, since its memory goes back to the allocator: every core class no-ops after `free`
  (`SceneCore` hands out scratch arrays), and a scene is boxed so the table growing never moves one.
- **The crossing is the cost, so it is written for V8.** Measured on the reading: the arithmetic is
  0.25 µs in Rust against 1.23 µs in JavaScript, but copying the result back into `m` through a loop
  over a list of key names (`st[ORDER[k]] = …`, a keyed store — V8's slow path) cost 0.8-1.5 µs and
  made the port SLOWER than what it replaced. Every store names its field, every slot index is a
  constant resolved once from the layout the binary publishes, and the reading is now 0.60 µs a frame
  all in. The same measurement found two costs in the JavaScript around it: the governor's median
  was `Array.from(intervals).sort(cmp)` on every picture without a GPU timer (Firefox, Safari) — the
  most expensive line of the draw — and is now a sort in place; and a closure plus six views were
  allocated per stage per picture. The scene went from 765 to 502 µs of CPU per second of music
  (94 frames, 60 pictures). `exp`/`pow` are kept out of line (`util::exp64` / `pow64`) so LTO does
  not paste a libm routine into every call site.
- **The JavaScript each port replaced is kept as its ORACLE** (`test/reference/`: `scope.js`,
  `bars.js`, `musical.js`, `gl.js`; the bars oracle's drawing follows the app's current picture,
  its levelling is unchanged) and `test/vizcore.test.mjs`
  runs both side by side on the analyser's own reading of real records: the reading field by field
  (25 302 frames, identical to the bit), the scene's block, spectrum texture and history row picture
  by picture (9 517 pictures over three worlds, two layouts and 60/144 Hz: 0 of 1 065 904 floats
  differ), the scope's every drawn point at every tier, the bars' too — and each Rust version has to
  be measurably faster. Change a rule in Rust, and the oracle is where the old behaviour is written
  down.

**The oscilloscope** (the `scope` instrument world, `lib/viz/worlds/scope.js`; `lib/viz/scenes/scope.js`
is its canvas twin for a device without WebGL2) is the one scene that draws the music rather than
something *about* it, and that changes what "good" means: a scope is only worth looking at if it is
STABLE and HONEST. Four things carry that, and each was measured.

- **IT IS TRIGGERED.** Drawing the newest N samples every frame makes the waveform slide sideways at
  the difference between the frame rate and the music's own period — unreadable within a second.
  Each frame hunts backwards for the last rising zero crossing and starts its window there.
  Measured on a sustained tone, the trace moves **0.007 px a frame triggered against 86.5 px
  free-running**.
- **The trigger is LOW-PASSED** (one pole at 320 Hz), which is what makes it lock to the music
  instead of to the cymbals: a bright master's raw zero crossings are dominated by a top end that
  has no stable period at all. Same idea as a scope's HF-reject coupling. The gate is a Schmitt one
  whose hysteresis scales with the trigger signal's own weight, so it is not a number that suits one
  master.
- **ONE TIMEBASE FOR BOTH CHANNELS.** The trigger runs on the mono sum and its offset is applied to
  both traces, because the whole point of two traces is reading one against the other — a
  hard-panned stab, a mono bass under a stereo lead, a phase problem. Two independent triggers would
  slide the channels against each other and destroy the only thing they are there to show.
- **The tap is PER CHANNEL, and it had to be new.** An `AnalyserNode` downmixes to mono before it
  measures anything, so the engine's two existing analysers cannot answer this at all.
  `graph.js#requestScope` adds a `ChannelSplitter` after the output with one analyser per channel,
  read with `getFloatTimeDomainData`. It taps BEFORE the look-ahead delay like the others (both
  screens must draw the same instant), it is **refcounted and built on demand** — two analysers copy
  every render quantum into their ring buffers whether or not anyone reads them — and a mono source
  is up-mixed rather than left with a dead second output, so it shows two identical traces, which is
  what a real scope with both probes on one signal shows.

**On the GPU it is an INSTRUMENT, not a world**: it is not in the catalogue and no genre can land on
it (`worlds/index.js#INSTRUMENTS`), only the scope mode. `viz_scope.rs` computes the trace; its two
channels' `[lo, hi]` columns go up as an RG32F data texture (`def.data` → `renderer.dataTexture`,
sampler `uData`, uploaded straight from the core's memory) and are drawn as instanced capsule
segments — one per column and one joining it to the next — blended by MAX, so a joint is not twice
as bright as the stroke (`particles.blendMax`; and `exact`: every instance is a piece of one trace,
so the tier's particle share does not apply). The phosphor is the feedback target decaying on a
time constant, and the face — graticule, trigger marker, the G / D channel glyphs — is signed
distance fields in the world's fragment. Measured under SwiftShader at the high tier it costs what
its neighbours do (665 ms a picture against spectrum's 527 and aurora's 2 211 — software GL, so only
the ratios mean anything).

**PRECISION is the quality setting; the TIMEBASE is not.** Every tier shows the same ~42 ms slice,
because eight times as much waveform at ultra would not be more precision, it would be an unreadable
picture. What the tier moves (`scope` in `quality.js`) is how much of that slice survives to the
screen: the trigger's search room (25 ms → 250 ms, and more of it is strictly more stable — it is
what still finds an edge under a held pad), the column ceiling (**256 / 512 / 2048 / 4044** columns
measured on a 4K-wide lane), per-column **min/max** instead of peak-preserving decimation, and the
sub-sample trigger. That last one is where the trap was: `exact` takes min/max over the whole samples
in each column, and `ceil()` rounded the fractional trigger straight back off, so `fine` did nothing
until the column's **fractional ends** were read by interpolation too. That is now the entire
difference between the tiers that interpolate the trigger and the tiers that do not — **1.03 px of
frame-to-frame drift against 0.007 px**, a factor of 158 — and it closes the hairline gap between one
column and the next for free.

Everything else follows the house rules. The **auto-range compresses rather than normalises**
(`gain = (target/ref)^0.6`): raising a quiet passage to full height would throw away the one thing a
waveform is best at showing, so 20 dB down draws at 40% of the loud part instead of 10% — visibly
quieter, never a dead line. It is **shared between the channels**, or a mix that is louder on one
side would look centred. And its reference is deliberately **not the peak**: a peak envelope is a
scale set by the loudest instant and held there, which measured out at a reference of 0.85 while most
windows held 0.09 and drew the trace at six per cent of its lane — honest, unreadable. A **slow
attack** (0.35 s) fixes it with the envelope that already existed: a 0.15 s kick can only pull it
part of the way up, so the scale lands on what the music spends its time at (measured, 0.53 of full
deflection on average) and the transients clip to the rails, which is what a scope does and what they
should look like. The phosphor is a **time constant**, and the stroke alphas are multiplied by the
wash they settle against (steady state is `alpha/wash` on a trace that redraws in the same place), so
persistence and exposure are identical at a 30 fps cap and at 144. The two lanes take the **free
strips around the artwork** — above and below it, or beside it — the same answer aurora gives its
ribbons and for the same reason.

**The beam does not dim with the tier, and that is the one place this scene parts company with the
others.** Their `preset.glow` is a brightness ladder (0.45 at low against 1.25 at ultra) because what
it scales is atmosphere; here it would scale the SIGNAL, and at 0.45 with no post pass behind it
(`POST.low` is null) the trace was very nearly invisible. So `glow` is read as the halo budget it
really is — the part the bloom duplicates anyway — floored, and the core and the graticule are the
same at every tier. The beam does get **wider as the columns get coarser** (by the square root of the
ratio): the same alpha laid along 256 long diagonal segments puts far less ink on any one pixel than
along 1548 short ones, so a low tier drew a trace that was there and could not be seen — and a coarse
trace *should* read as a fatter, softer beam, which is exactly what a scope with less resolution
looks like.

**The face is an instrument, not a poster.** The graticule is desaturated to 0.22 of the palette's
saturation (it was 0.5, and on the player it read as a magenta web competing with the trace), with a
one-pixel bezel, tick marks at the frame's half lines, a trigger LED that lights with the lock, and a
colour dot beside the G / D label (0.20 of the lane's short side, was 0.16). The phosphor is a 45 ms
time constant (was 70): the trace reads as a line rather than a ribbon, and a passage that changes
fast still shows its history without turning into a ball of wool. The halo is 3.4 core widths (was
5.5), the body 1.6 (was 2.3), the core 1.55 (was 1.25). The canvas twin draws the same face and the
same beam. Measured on the render bench at 640x360: the drop's mean 0.117 -> 0.095, detail 0.111
unchanged; on the phone layout 1% of the light sits behind the cover.

**Two settings, in Réglages → Animations, shown when the scope is the scene on either screen**:
the **orientation** (two bands stacked, or two columns side by side) and how the **two channels are
coloured** (the palette's two ends, one hue, or the hue walking along the trace exactly as it walks
across the bars). Both are a LEAN on the palette SOURCE the user already picked, never a replacement,
and both are pushed into the live scene rather than rebuilding it — flipping the orientation should
move the lanes, not restart a trigger lock and an auto-range that took a second to settle.

**The raw samples are not an analysis LEVEL, they are orthogonal to all three.** A scope wants the
waveform and none of the ladder; a smart scene wants the whole ladder and no waveform. So
`subscribeFrames(fn, level, { wave: samples })` asks for them per subscriber and the engine takes the
largest window anyone wants, exactly as it takes the deepest level — two scopes on screen share one
splitter. On the projector the window crosses the channel **whole**, as Int16: a waveform reduced
before it crosses is one the projector cannot trigger. It is strictly opt-in and sized by the VIEWER
(`wv` on its hello), so a projector on any other scene still costs the ~800 bytes a frame it always
did and one on the scope costs up to 32 kB — a memcpy inside one browser process. A viewer that does
not ask is sent nothing; a publisher that cannot answer leaves the projector's scope with no probe on
it, drawing its graticule and a flat line, which is the truth rather than a broken picture.

**THE ANIMATIONS ARE SHADERS, AND THAT WAS THE WHOLE FIX** (`lib/viz/gl/`, `lib/viz/scenes/gl.js`).
They used to be 2D-canvas scenes — additive strokes over a translucent wash — and every one of them
looked like what it was: hairlines on black, eight-bit trails you could count, a bloom bolted on
after the fact on a second canvas. No amount of care inside the scenes could fix that, because the
medium was the ceiling. Every full-screen animation except the oscilloscope is now a fragment
shader, drawn by one WebGL2 engine in four files:

- `gl/renderer.js` — one context per CANVAS (not per scene: a mode change must not recompile the
  shaders it already has), **HDR** render targets (RGBA16F; RGBA8 with the scene scaled by
  `uHeadroom` where float targets are missing, so the bloom and the tone map still see values above
  one), a program cache, and the four things a device WILL do to it: lose the context (prevented,
  then every object rebuilt on restore and programs recompiled lazily from their source — a world
  never knows), lack float targets, compile slowly (`KHR_parallel_shader_compile`, polled, so a first
  switch to a world is never a frozen frame) and be too slow (`EXT_disjoint_timer_query_webgl2`: the
  GPU's own time per frame, because timing the JavaScript that issues the calls measures nothing).
- `gl/glsl.js` — the **Music block**: one std140 uniform block carrying the whole musical state, the
  palette and the frame, uploaded ONCE per frame however many programs read it. Its layout is
  declared once (`MUSIC_SLOTS`) and generates both the GLSL and the JS offsets, because a writer and
  a reader that disagree by one vec4 do not fail — they silently feed every world the wrong numbers.
  **There is no wall-clock time in it.** A world's clocks are beats, bars and phrases (`uClock`), so
  "no constant that should be musical" is a property of the interface rather than a rule to police;
  the one thing that needs seconds, the film grain, lives in the post pass. Also here: the library
  chunks a world pulls in by name (`uses`: noise, fbm, sdf, voronoi, caustics, `crowd` — the person seen from behind that lasers and stage share — …, with dependencies),
  and the assembly of a world's fragment and particle programs.
- `gl/postfx.js` — what runs after a world has drawn: the **dissolve** between two worlds, the
  **bloom** (the Jimenez/CoD 13-tap downsample with a Karis average on the first step and a tent on
  the way up — the filter that does not shimmer when a bright line moves), the **AgX** tone map
  (a hot neon rolls toward white THROUGH its own hue instead of clipping to a flat cyan blob — in
  scenes built of emissive light that is the difference between lit and clipped), a radial
  chromatic fringe that swells for an instant on an impact, and triangular dither plus grain (an
  8-bit output cannot hold a smooth dark gradient). Deliberately **no vignette**: darkening the
  edges would undo the rule that a picture fills a beamer.
- `scenes/gl.js` — the musical reading turned into uniforms, and the POLICY: which world, dressed
  how. `update` reads the music at analysis rate; `draw` extrapolates the clocks to the instant of
  the frame and computes every envelope from event STAMPS at that instant, so motion is as smooth
  at the projector's 45 Hz of analysis as at 94. A **dynamic resolution governor** steers on the
  GPU time (or the frame interval when there is no timer) between the tier's floor and ceiling.
  **Flashes are the engine's, not the worlds'**: a world calls `flash(power)`, and this file
  decides — never more than three onsets a second whatever the music does (the WCAG general-flash
  threshold, and on a projector in a room full of people the line between a style and a medical
  risk), scaled by the user's setting (`vizFlash`: off / soft / full, one setting for both
  screens), and none at all under `prefers-reduced-motion`. The one exception is **`unleashed`
  ("Débridé")**, for people who are not photosensitive and want the real thing: it is a different
  POLICY rather than a brighter "full" — the worlds only ask for a flash on a drop, once a minute,
  so lifting the cap alone changes nothing — and the engine runs the strobe a lighting desk would
  (`strobePower`: every main kick at the peak of the track, harder on a big kick, the snares of a
  build accelerating into the drop, nothing in a breakdown), up to ten a second. It is only ever
  set through `components/FlashWarning.svelte`, a warning with a box to tick (what it does, who it
  endangers — including people who do not know it — what to do, and the projector's audience,
  who accepted nothing); `vizFlashAck` records the acceptance and `stores.js#flashLevel` plays a
  stored `unleashed` without one as `full`, so the warning is a condition, not a formality.
  `prefers-reduced-motion` still wins over it. `musical.test.mjs` pins it: 27 flashes for the 26
  main kicks of a 200 BPM drop, none in the breakdown.

**A world is one file** (`lib/viz/worlds/<id>.js`), fetched the first time it is on screen:
`{ id, uses, feedback?, params, look, fragment, particles?, create() }`. `params` become `P_NAME`
defines (sixteen at most, packed into four vec4s) that a skin may override; `look` is the world's
grade (exposure, bloom, threshold, saturation), blended during a dissolve; `particles` is a
STATELESS instanced sprite (`particle(id, …)` computes everything from its index and the music, so
thousands cost nothing on the CPU); `create()` returns the DRIVER — the few lines of JavaScript that
integrate what a shader cannot (a camera's travel, a stepped rotation, a runner's stride) into eight
floats of `state` and a ring of eight `(birth, power, a, b)` events (`worlds/kit.js`). The rules,
each of which a world broke once:

- **A phase is integrated, never a clock times a speed that changes.** `phase += speed * dt` in
  the driver; `uClock.x * speed` jumped on every frame where the speed moved (a drop, a breakdown
  fade): rain 0.443 per frame, lasers 1.79, slices 5.69 → 0.024 / 0.059 / 0.003. A long clock
  wraps at the period its shader is exactly periodic in (microwave 945, pixels 1 472 with its
  hashes keyed to it, warehouse's noise by `mod` on whole rows) — float32 lost the grooves of the
  vinyl after 47 s and the warehouse normals after ~4 h. A threshold on an eased value is crossed
  by blending, never by an `if` (stage, shatter: 1.78 in one frame → 0.17). A drop stamp starts
  as « no drop yet », not -1e9 ago, or a world opened after a drop flashes. No shake above
  ~15 Hz: a 60 Hz screen cannot show 24–31 Hz.
- **The driver gets seconds; it must spend beats.** `dt / m.beat`, `m.overBeats(n)`,
  `m.ease(v, target, beats, dt)`. Events are stamped in beats and aged in the shader against
  `uClock.x`. The two deliberate exceptions are perceptual, not musical: a flash's decay, and a
  temporal average's time constant (aurora's denoise is 160 ms at any frame rate — a blend of 0.28
  PER FRAME was a 60 ms average at 60 fps and a 25 ms one at 144; 60 ms itself left the jittered
  slices as a speckle over the whole sky).
- **Feedback is a time constant, not a per-frame factor**, for the same reason. The feedback worlds
  (`flow`, `ink`, `aurora`) get their dt from the driver.
- **Anti-alias against the real footprint, in pixels.** `uFrame.w` is one pixel in p-space. A line's
  width is its screen width at every depth, and where lines pack tighter than the pixels can hold
  they fade into their average light instead of shimmering. The footprint is the WHOLE gradient:
  `horizon`'s road lines run almost flat toward the horizon at the sides, and there it is the
  vertical change in x that decides how many a pixel covers — reading one axis drew a band of
  coloured moiré under the sun. `pixels` only draws its aperture grille where a virtual pixel is
  big enough to carry one; a mask finer than the screen's own pixels is moiré, not texture.
- **Draw on the frame, around the artwork.** p-space is y −1..1 and x −aspect..aspect; `uHole` is the
  artwork's centre and half extents, **measured from the DOM** (`Visualizer.svelte`'s `occluder`,
  through `lib/viz/geometry.js`), and `clearOfHole` dims what falls under it. It is the artwork's
  OWN box (`hx/hy/ahw/ahh`), not the frame-centred one geometry.js grows for the scope's polar
  primitives: the mobile cover sits above the middle, and the grown box centred every world 7% of
  the frame below the cover it was framing. A world puts its motif in the band the artwork leaves
  free (the pixel runner stands on a ground line under the cover; horizon's floor and storm's lake
  start there and the synthwave sun rises from behind it; the spectrum runs one row of capsules in
  the band below it and one in the band above) and fills a 16:9 beamer to all four edges. A world CENTRED on the
  artwork (galaxy, kaleido) dims under it harder than the house third and lifts what is outside: the
  core is hidden by definition, so the light goes to the arms that are seen. On a PHONE the cover
  spans nearly the width, so "beside the artwork" is off the screen: a world whose subject would sit
  behind it moves its camera instead (the night drive's horizon drops to the cover's bottom edge so
  the car ahead is under it, the warehouse's hall vanishes in its top half, the lasers' stage and the
  rock stage's deck stand under it), and a world that scatters things beside the cover scatters them
  above and below it when there is no room at the sides (ink's drops, neon's slots). `run.mjs
  --phone` for every world after touching one — two of these were only found by looking.
- **A long clock wraps at a period its shader is exactly periodic in.** Uniforms are float32: the
  wobble's LFO phase reached 3.4e4 in ten minutes at 250 BPM, which a few hours on is a visible
  stutter. It now wraps at 200π (both its oscillators close there); the night drive at a multiple of
  its lamp and dash spacing; the pixel runner's ground, skyline and stars each at their own.
- **A spring is substepped against its own period.** The `slices` jump was a stiff spring integrated
  in fixed 1/60 s steps; at 250 BPM its period is 84 ms, past where semi-implicit Euler is stable,
  and the position ran to −Infinity in seven seconds — a black world for the rest of the night.
- **Never name a variable after a GLSL built-in.** `float all = …` compiles, and the `all(…)` three
  lines later does not; the world renders black. Tested — and it has caught `round`, `step` and
  `all` since.
- **Nothing oscillates faster than a frame can show.** Rain's pane "shivered" on the kick at 80
  radians a beat — faster than any refresh rate — which aliased into jitter; it is one thump now.
  And nothing moves at a speed the thing it depicts never has: the record turns a revolution a
  bar (32 rpm at 128 BPM, a real 33), not every two beats (a blur at 180).

**The catalogue: 50 worlds on eleven shelves** (`worlds/catalogue.js` — names and blurbs, no shader,
so naming a world costs nothing; `worlds/index.js` — one LITERAL `import()` per world, so each is its
own chunk: a session of techno never downloads the rawstyle forge).

| shelf | worlds |
|---|---|
| Hard | `forge` (rawstyle's hammer — the pitched, overdriven kick rawpvc makes: a shaded anvil struck on the kick, spark fountains skittering across a lit floor, the anthem as gold satin), `cymatics` (frenchcore, melodic but hammering: a Chladni plate struck under the artwork — the lead's pitch picks the mode, a held note holds it and a change morphs the sand; main kicks send a shock front that throws the grains, a roll makes them chatter, the drop blows the sand off and lands it on a new figure; grains on brushed steel), `shatter` (a pane of glass in front of a hardcore stage — the strike sits at the edge of the artwork or near a beamer's edge, long radial cracks and short straight chords, powder at the impact, the venue's LED tubes, strobes and crowd refracted by every shard), `lasers` (laser fans in smoke over a crowd whose hands go up on the drop, flame columns on big kicks, a liquid sky in the breakdown), `bounce` (a soft matte orb squashed on the kick, a ring of spectrum capsules round it, on a seamless studio cove), `saw` (a spinning blade and sawtooth lasers — zaag, literally), `stairs` (a raymarched helix whose steps light with the arpeggio), `pingpong` (a neon rally: glass paddles that glide to meet the ball on the beat, one bounce on the far half), `soundsystem` (a speaker wall whose cones pump), `static` (the artwork's own signal torn apart: bands, pixel-sort streaks, chroma-error blocks), `microwave` (the buzzing kick as the oven it sounds like: the cavity seen through the door's perforated screen, the lamp surging on the kick, the standing wave's hot spots hopping on every main kick, a VFD timer counting the phrase down to "End" — and a SHAPE switch, `dish`, for what is cooking: Deutscher Krach's gilt plate throwing arcs, zaag's circular saw biting on every main kick (drawn as its swept ring once it turns faster than a frame can show, instead of aliasing), uptempo's popcorn popping on the kicks and the rolls), `fireworks` (shells aimed at the NEXT beat, in a real show's colours turned to the palette, over a skyline and water that catch every burst) |
| Techno & machines | `tunnel` (a panelled corridor lit only by its ring fixtures, a light running down it on every beat, a polished floor mirroring the ceiling), `warehouse` (concrete pillars, sodium lamps, moving heads sweeping the haze and pooling on a wet floor, strobes that are flashes), `ridges` (Unknown Pleasures), `lattice` (a cone-marched chrome space frame carrying a current), `circuit` |
| Trance & psy | `hyperspace` (three parallax layers, a 3D fbm tunnel with dust lanes, photon gates and a camera bank on the drop), `kaleido` (line-art KIFS), `galaxy`, `flow` |
| Bass & breaks | `wobble` (the LFO's own shape, with its wake and current crackling along it), `chrome` (a liquid-metal mass in a studio — a raymarched drop with orbiting beads, two long softboxes, a hard horizon), `slices` |
| Urbain | `vinyl`, `halo` (the spectrum as a breathing crown round the artwork, its echoes going out through smoke the 808 pushes aside), `nightdrive` (the wet motorway behind a car whose brake lights flare on the kick), `neon` (a wet street under ten real neon signs — a heart, a martini, a bolt, a moon, notes… — laid out on slots the artwork never hides) |
| Pop & groove | `bokeh` (lens bokeh in a luminous room, with glitter the one thing in focus), `discoball`, `silk`, `artwork` (the cover's own colours), `plasma` (a plasma globe — a white electrode, filaments that twist and strike the glass, a vortex on the drop) |
| Rock & metal | `stage` (the band backlit against an LED wall showing the artwork, beams on a lighting desk's cues, the crowd), `inferno`, `storm` (a cloud deck lit from below by the last light, over a lake that mirrors every strike) |
| Calme | `nebula`, `aurora`, `piano` (for piano music: a keyboard of light with the tune rising above it as a piano roll READ FROM THE SPECTRUM — a key sounds when its band is a peak, the local maximum a semitone either side and clear of the bands two and a half out, so one note lights one key and a drum lights none — the chord's pitch classes as columns of light round the melody's register), `ocean`, `cathedral` (a Gothic rose of pointed lancets and leaded glass, down a nave of fluted columns), `ink`, `rain` (every drop a lens refracting the city), `fireflies` (a meadow whose fireflies fall into step on the drop) |
| Monde | `carnival` (polyrhythm as rings of beads, under festoons of bulbs chasing the beat), `tropics` |
| Rétro | `horizon` (the banded sun over a true ground plane), `pixels` (a CRT raster, a runner on a real gait, a brick equaliser whose caps fall under gravity) |
| Classiques | `pulse` (six weighted colour fields under a glass height, one softbox reflection and a broad beat wave), `spectrum` — also the fixed `pulse` and `bars` modes |

**Two worlds rebuilt after the 2026-11 visual audit.** `plasma` is a plasma globe, not a lava lamp: a glass sphere with a white electrode, nine filaments that twist and strike the glass, a black table and a softbox reflection. `blobs` is the arc count (4-10; the low tier draws 0.55×), `heat` and `speed` keep their meaning. `chrome` is a raymarched liquid-metal mass with 2-5 orbiting beads in a studio — two long softboxes, a hard horizon, two colour bands and a black floor; `spikes` is now the DROP burst (separation and stretch, not literal spikes), and `march` is the march budget (× `uQual.x` × 0.7, about 22-60 steps). Both put their subject in the free band under the cover on a phone (plasma 7%, chrome 10% of the light behind the cover), and both pass the bench contracts: plasma mean 0.152 / detail 0.038 / tempo ×1.29, chrome mean 0.228 / detail 0.031 / tempo ×1.30. The four-view run costs 2.0 → 3.4 s for plasma and 4.2 → 5.8 s for chrome on SwiftShader; the bench's per-frame timer reads 0 before and after on this machine, so those seconds include compilation and warm-up, not a per-frame cost.

**The hardcore pane** (`shatter`, same audit). The impact is at the edge of the artwork, or at 64-75% of the beamer's half-extent — never centred — and the break is 11 + 8 × `shards` radial cracks (hardcore: 19) with short straight chords, crushed powder at the strike and great slabs at the edge. The venue behind it is a dark hall with LED tubes, five discrete strobes, a truss and the crowd's shoulders, and every shard refracts its own part of it with red/blue dispersion that only grows on a hit; the fracture edge is a dark line plus a lit lip, and the pane's one travelling softbox reflection is visible at rest. The breakdown's mean is 0.098 (it was 0.057; the drop is 0.282), so the hall and the fracture edges stay legible, and the `--check` contracts hold (cover 13%, tempo ×2.28). The four-view `--tempo` run costs 10.8 s against the old shatter's 10.6 s. `shards` still separates gabber's few long slabs from speedcore's crushed star; `jag`, `spin`, `flash`, `burst` and `leds` keep their meaning.

**`pulse` and `hyperspace` after the same audit.** `pulse` is a six-field mesh gradient under a glass height: the fields sit at irregular angles and radii (not a ring), are compact `g³` patches whose hue and value are mixed separately, and leave a small constant floor so each owns its region; each field is a dome whose slope feeds the normal, three wide standing waves fold the sheet, one softbox reflection swells and travels on the main kick, and a broad lobed crest crosses the picture. `ca: 0`, and the colour is never displaced (a displacement draws the field boundary as the forbidden glass rim). `hyperspace` is a projected star field in three parallax layers, a 3D fbm tunnel with dust lanes, photon gates, a hot core and a camera bank on the drop; its fringe is the engine's impact `ca`, never at rest. Bench (techno 128, high, 640x360): pulse mean 0.288 / detail 0.015 / motion 0.011 / tempo ×1.84 / phone cover 16%; hyperspace mean 0.268 / detail 0.036 / tempo ×1.69 / cover 14%. Both pass `--check`. The bench's governor renders at about 45% under SwiftShader, so the contact sheet is a floor for what a real GPU shows.

**THE HOUSE STYLE IS TODAY'S, NOT 2005's.** Premium twenty years ago is dated now, and the user said
so about the default mode in so many words: the bars "look like Windows XP". They were glass tubes —
a rim light down each edge, a specular stripe, a hot top, hairline peak caps hanging above, a
mirror-polished floor — and every one of those is a desktop-theme idea from that era. The rules that
replaced them, for any world:

- **Shape over sheen.** A bar is a fully rounded capsule, mirrored about its axis as ONE shape (two
  rounded bars meeting in the middle drew a dark pinch along the axis) and a DOT at rest; a sphere is
  matte under one big soft key light with a broad highlight and a thin rim, never a pin-point
  specular over a reflected studio. No glass rims, no specular stripes, no mirror floors: a soft
  contact shadow and colour bleeding onto a seamless cove say "object on a floor" better.
- **Colour as fields, not lines.** `pulse` was caustic folds lit by lobes and read as a purple web;
  it is now a mesh gradient (six band fields that BLEND by weight rather than add up) under liquid
  glass — a beat is a ripple that refracts the colour, shades like a lens and catches one highlight.
- **No resting chromatic fringe.** The lens split is an impact (a big kick, a drop) and nothing at
  rest (`scenes/gl.js`): a permanent red/cyan edge on every thin line was the cheapest-looking thing
  in the catalogue. Worlds built of thin light (`spectrum`, `pulse`, `bounce`, `aurora`) set `ca: 0`.
- **Level is information here too.** The spectrum's zone gains keep every register alive, but its
  heights are also scaled by the track's dynamics, so a breakdown is a row of small capsules instead
  of the drop renormalised to the same height.
- **The strip renders at full resolution** (`scenes/gl.js#gq`): it is 40-64 px tall, cheaper than any
  full-screen world at its floor, and its capsules are a few pixels wide — a governed scale smeared
  every edge into the next (eco drops every other grade but keeps this one). The canvas twin
  (`scenes/bars.js`) draws the same capsules with flat fills (no gradient object and no `shadowBlur`
  per bar in the fallback's loop).

**THE BAR ROW IS SILLON'S (the 2026-11 visual pass).** The picture is no longer a row of evenly
spaced thin sticks. It is one groove: thick fully-rounded capsules mirrored about the axis, at a
CONSTANT pitch of **16 CSS px in the strip** and **20.5 px full screen** (24 beads at a 390 px strip,
33 at 520, 70 at a 1440 px frame, capped by the tier — the low tier draws 40 beads rather than
thinner ones). The bass end is wider than the treble, a loud band swells, and the low register is
the subject: the sub's cone (`uPump.x`) and the kick fatten the first bands and add a broad light
behind the left end. At rest the row BREATHES — one cycle per bar, in beats (`uClock.x`), a slow
wave travelling along the bands; `prefers-reduced-motion` holds it still. The colour is the palette's
own low→high walk across the row, a pale hot core on the axis and the band's colour through a warm
gel at the tips (no second palette); the cover source's fallback is the Sillon lemon's own hue (73.8°, full
saturation), so a track with no artwork draws the accent rather than an arbitrary violet. (The row's
colour is the SLEEVE's own zones since the second round below, when the palette source is the cover;
the low→high walk is what remains with no artwork or another source.) The tint is pinned by
`viz.test.mjs` (the strip 24 / 33, full 31 / 70, low 40).

**THE ROW IS THE SLEEVE'S, AND THERE IS NOTHING BEHIND IT (the same pass, second round).** Two things
the reader named outright, and both were structural.

- **No field, no frame.** Full screen laid a deep palette-tinted room behind the row — a `fillRect` on
  the canvas, `uPalBg` plus a wide spill in the shader — and that rectangle WAS the rectangle that
  looked posed on the artwork. Both paths now CLEAR their canvas in every layout and the world writes
  colour AND alpha (`emitA`): the row is the only thing the scene draws, and the page's own backdrop
  (its one blurred cover layer; the projector's page) is what it sits on. `scenes/gl.js` takes the
  transparent grade from the WORLD's own `look.transparent`, so a world that writes coverage asks for
  it, and a dissolve carries alpha with colour — an opaque world arriving over the row stays opaque
  until it is alone. The engine's bloom is the only halo full screen: the world paints no spill, no
  frosted plate and no border, and the visualizer adds no blur, filter or image layer of its own
  anywhere. The PLAYER'S STRIP has neither a bloom nor a post pass, and one colour from the theme
  (see *THE STRIP IS THE THEME'S* below).
- **Its colours are the artwork's, band by band.** The row is as wide as the sleeve, so it is coloured
  by the sleeve. `lib/coverpalette.js` — the app's ONE decoder, shared with the blurred backdrop —
  decodes the cover once (64 px, bounded cache); its 3×3 `cells` are read COLUMN BY COLUMN, taking the
  most SATURATED cell of each, because a column mean mixes a blue sky over an amber field into olive —
  a colour that is nowhere in the artwork and sits wrong on the blurred copy of it. `palette.js#setZones`
  resamples the three anchors to **7 stops** in HSL, with the same saturation floor `setCover` applies
  and a value band (0.5-0.72) so a black corner is a deeper bead rather than an invisible one.
  `colourAt(x)` walks them and BOTH consumers use it: the canvas row (`scenes/bars.js`) and the GL world
  (`worlds/spectrum.js`). On the GPU it is `uZone[7]` + `uZoneOK` — PER-PROGRAM uniforms set once a
  picture, not a slot in the Music block, so there is no wasm rebuild and no layout two sides must
  agree on; the world converts the sRGB stops to linear and normalises their luminance to the 0.26 the
  block's own palette uses. There is deliberately **no tempo drift on a zoned row**: the drift exists
  so a one-colour palette does not sit still, and rotating the sleeve's colours away from the sleeve
  behind them drew a violet row on a blue cover (measured: 53° of drift over one arrangement).
- **With no artwork, or a palette source that is not the cover** (Néon, Braise, Glace, Monochrome,
  Spectre), the row draws its low→high walk, which the parity oracle (`test/reference/bars.js`) pins
  against the Rust levelling, picture by picture.

Measured on this machine, and the numbers the rules are worth: the canvas row's SLEEVE walk (the
full-screen row, or a strip whose host hands no accent) at **520×56** costs **0.205 ms a frame**
(0.195 before the zone walk: the lookup is +0.010 ms), **0.383 ms** at
**1280×56** with 72 beads, and **0.151 ms** at the phone's 390×40; **eco takes those to 0.051,
0.098 and 0.046 ms** — a 4× saving on the fallback, where the old code ignored the flag (0.415 /
0.149). The zone code adds **2.0 kB minified / 0.93 kB gzipped** to the palette module (main bundle)
and 216 / 114 B to util.js; the GL side adds **28 floats per bound program per picture** and no wasm
change. `--check` on the spectrum over the RAW canvas (640×360, no backdrop): **mean 0.162, clip 0 %,
detail 0.071, cover 0 %, tempo ×1.54** — the transparent row puts **0 %** of its light behind the
artwork on the phone, against 13-23 % for the worlds that paint a field (the two rows sit in the free
bands by construction). The whole check sweep is green on 49 of 50 worlds; `wobble` reads **30 %** of
its light behind the cover, which it does identically at `HEAD` (measured in a clean worktree:
mean 0.208, cover 30 % — a pre-existing contract failure of that world, not of the bars).

**THE STRIP IS THE PALETTE'S, AND IT HAS NO BACKGROUND.** (2026-11: no background, and the theme's
accent for everything. 2026-12-22, `lib/viz/row.js` and its port `VizRow.kt`: the accent made « Pochette » a lie —
on the Pochette theme it is `--tx`, so the bars were WHITE on every sleeve. The strip now takes the
palette's own colours, moved in luminance only as far as 3:1 against the scrim asks (`legible`), and the accent only
while « Pochette » has no sleeve, easing between the two; a black-and-white sleeve gives silver. The
accent figures below hold for a title with no sleeve.) In 2026-11 the person named
both halves of what was left: a rectangle of background behind the row, and a salmon→red walk across
it taken from the sleeve. Both were structural, and the pixel probe said which:

- **The bloom was the rectangle.** The spectrum writes a STRAIGHT colour across its whole canvas —
  the contract a transparent world has, one colour and one coverage — with alpha 0 outside its
  capsules. The engine's bloom sampled `.rgb` only, so it bloomed a full-frame field of colour, and
  `FINAL_FS` turned that bloom's luminance into ALPHA in the transparent branch. Measured on the real
  player at 520×56: **100 % of the strip canvas carried a non-zero alpha on Encre** (edge rows
  520/520 pixels, corners alpha 3-7/255, tinted by the sleeve), against **9.8 % on Papier** — only
  its capsules, every edge row 0 — whose bloom was already off; that A/B is what proved the cause.
  The prefilter now weights each tap by the world's
  coverage (`PREFILTER_FS`: `t.rgb * t.a`), so no bloom can ever smear colour a world wrote where it
  draws nothing, and the STRIP turns the bloom off outright (`gl.js#look`). After: **9.0 % of the
  canvas carries alpha** (the capsules), the top and bottom rows are exactly 0, and the composited
  strip is byte-identical to its backdrop on **91 %** of its area.
- **The canvas fallback had two veils.** `post.js`'s bloom is a second canvas blended `screen` over
  the page, and its grain is a div over the whole host. With WebGL2 disabled, the composited strip
  differed from its backdrop on **96.5 % of its pixels on Encre and 100 % on Papier** (mean 25-28
  code values); with the bloom hidden 34.8 %, with the grain hidden 88.6 %, with both hidden
  **11.5 %** (the capsules) and every edge row identical. `Visualizer.svelte` now leaves `posting`
  false for `layout === "strip"` (as eco already did), so the strip is a cleared canvas with no
  layer over it.
- **One colour, from the theme, live.** `Visualizer.svelte` resolves `--ac-text` through a 1 × 1
  canvas — so any CSS form, `var()`, `color-mix()` or a custom accent written inline on `<html>`,
  arrives as sRGB bytes — and hands it to the live scene as `solid`; a MutationObserver on
  `data-theme` AND `style` repaints it without a rebuild. On the GPU it rides `uSolid`/`uSolidOK`,
  per-program uniforms like the zones (no block change, no wasm), and the final pass PRINTS this
  layout (`uPost2.y = 2`): no AgX (it would walk the accent off the theme), no grain, no impact
  lift, no bloom. The canvas twin draws ONE flat fill per capsule; the full-screen row keeps the
  sleeve's seven zones. The music moves only the SHAPE.
  Measured on the canvas at full coverage (alpha ≥ 254), per theme: **#d2ff3c / #14130f / #f4f1f5 —
  the theme's `--ac-text` exactly, a 0-1/255 spread** (the two-value spread is the canvas'
  un-premultiply rounding on the last anti-aliased rim); 33 capsules at a 15.8 px pitch on the
  520 px strip, 22 on the phone's 346, 8-11 px wide. The composited contrast against each theme's
  own scrim — the person's pixels, host opacity included, against the backdrop of the same frame:
  **9.6:1 (Encre), 8.9:1 (Papier), 10.1:1 (Pochette)**, 8.7/8.9:1 on the phone, and
  10.03/9.31:1 on the 2D fallback. Reduced motion: the same picture and the same values (the
  breath holds). Eco: no canvas in the player at all (`effectiveMode` is "off"), and the scene's eco
  grade is the same flat row.
- **Cost.** The canvas row at 520×56 went from **0.219 to 0.051 ms a frame** (Papier 0.189 →
  0.036; eco 0.064/0.060 → 0.033/0.032): one fill per bead, no `colourAt` lookup, no second and
  third fill, measured best of three over 300 draws on a real 2D canvas. The GL strip's frame
  cadence is unchanged: **60 fps, median 16.7 ms, p95 16.7-16.8**, no frame over 20 ms, at
  1280×900 (520×56) and 390×844 (346×40), on the GL path and with WebGL2 disabled. The main chunk
  grows **717 B (224 B gzipped)** for the accent reader and its observer (the reader is one 1×1
  canvas and one `getImageData` per theme change), the `gl` chunk **2.3 kB (1.0 kB gzipped)** for
  the flat grade and the coverage-weighted prefilter, and the `spectrum` chunk **874 B** of shader;
  no dependency and no wasm.

**Eco is a GRADE of the scene, not a scene.** The app already means "no animation at all" by eco mode
(`effectiveMode` returns `off`, no canvas anywhere), and that is the cheapest picture there is. The
scenes still carry the grade for the paths that can draw one (a preview, a projector, a host that has
not caught up): `eco` zeroes the worlds' `glow`/`trail` parameters, turns the engine's bloom, film
grain and lens fringe off, drops the render scale to 0.55 (the strip keeps its full resolution — its
beads are a few pixels wide) and makes the canvas row ONE flat fill per bead, with no inner gradient,
no axis core and no peak ghost. The strip is that already, so eco changes nothing in its picture.
Nothing about the music changes; the finish does.

**Papier's strip is ink.** The player's scrim is the theme's `--bg`, so on Papier the strip sits on
cream: `legible(rgb, light)` takes the sleeve's colour DOWN to a luminance of 0.16 there (3:1 or
better), and up to 0.2 on the dark themes. A full-screen row stays light: its screen is a dark field
on every theme.

**The row stands on each bar's own recent past, not on a level** (2026-12-22, `viz_bars.rs`). The old
levelling divided a zone by its mean, then multiplied everything by the loudness: a limited master
has a flat mean and no dynamics left, so every bar sat at the same height (« beaucoup trop aplaties »),
and the native surface multiplied by a mean of those bars a SECOND time. Now: height = (band − recent mean)
/ recent spread, mean and spread per bar and zone (τ 1.2 and 1.6 s), and the passage's loudness counts
against its own recent peak only (so a breakdown is lower than the drop, and a quiet album is not a
flat one). Measured on a real loop, 20 bars, mean of each bar's standard deviation over time:
plain **0.061 → 0.186**, −24 dB **0.052 → 0.205**, through a hard limiter **0.045 → 0.174**; spread
across the row 0.091 → 0.164, 0.078 → 0.140, 0.081 → 0.175. `loud` is INSIDE the core's output: a
renderer that multiplies by a level again flattens the row again.

**« Intensité » is the height of the row** (`rowGain`: 0.3 at 0, exactly 1 at the shipped 0.7, 1.3 at
1), for the bars and the strip's beam alike. Before, it reached no bar on the web.

**An effect that is offered shows in the player** (`modes.js#inStrip`): the oscilloscope drew only as a
full-bleed ground on the web and nowhere on native. It has its own strip (`scope.js#drawStrip`,
`VizDraw.scopeStrip`): the triggered signal as one beam on a cleared canvas, no glass, no phosphor.

**The strip no longer draws an afterglow, and that is also a saving.** The peak ghost was a dark
patch around short bars over a light backdrop and read as a 2005 sticker; the full row keeps its
afterglow, the strip is one clean object. Moving the history loop below the strip branch removed
**8 texture taps per pixel** from the strip (183k fewer taps a frame at 520×44, 1.65M at dpr 3).
Measured on the real full-screen player in headless Chromium (SwiftShader): **60 fps at 1440×900 and
at 390×844**, median frame **16.7 ms**, p95 **16.8 ms**, with the strip canvas at 520×44 and 346×40
(the desktop strip is now 56 px where the window is ≥880 px tall — `DesktopNowPlaying`'s
`--viz-strip-h`, 44 below that and 40 on the phone; re-measured on the same player with the taller
strip: **60 fps at 1440×900 and at 641×900, median 16.7 ms, p95 16.7 ms**, the strip canvas at
**520×56**, and the fullscreen bench re-ran every one of its eleven window sizes, **641×900 and the
Flow included**, with every control still on screen and clickable). The bench photographs the strip
on Papier's cream scrim with `--strip --light`; the default `--strip` keeps Encre's dark one.
`--light` only changes the STRIP: the full scene is a transparent row over the page's own backdrop on
every theme.
- **Light things; don't outline them.** `stairs` was neon wireframe slabs round a black void,
  every edge flashed on the kick — a 2000s screensaver. Its slabs are matte stone now, LIT by the
  column they turn round (diffuse falling off with distance, a hemisphere ambient, a soft sheen), the
  sounding step glowing from its tread, the kick pulsing the column and so the light on every slab;
  the edge is a hairline bevel.
- **Accents stay in the family.** The palette's complement (`uPalAcc`) at full strength on a grid
  (soundsystem's cabinet seams on every kick) drew a green wireframe over a purple scene; an accent
  is mixed toward the lamps' own colour and kept to a hairline.
- **A lens is round, and what is in focus is a point.** `bokeh` drew hexagonal apertures with a hard
  rim, a red/blue fringe and four-point star glints on the glitter — a 2000s lens flare. Its discs
  are round by default (`blades` is a skin's choice), softer the further out of focus the layer is,
  with a gentle rim and no fringe; the glitter is a pixel-sized point with a faint halo.

**A world is machinery; a SKIN is what one genre does with it** (`lib/viz/skins.js`). 226 rows, one
per genre, each naming its world, how its palette leans (`hue` / `sat` / `light`, applied by
`palette.js#setSkin` on top of the source the user picked, never replacing it), its `speed` and
`energy`, and a bag of world parameters. The bag carries two kinds of parameter and only one of them
is worth the table's length: a SCALING one (`sparks`, `shards`, `count`) says how much of the motif
there is; a SHAPE one changes what the motif IS — `kaleido`'s `mirror` 0 is a pinwheel (goa) and
`web` 1 a web (darkpsy, forest), `wobble`'s `wave` is the LFO's shape (sine / square / saw: melodic
dubstep, riddim, brostep), `lasers`' `raw` goes from euphoric sweeps to raw red fire, `slices`' `axis`
turns bands into falling columns (jungle), `tunnel`'s `sides` / `twist` / `dash` make a hexagon, a
helix or strobing rings (EBM, peaktime), `vinyl`'s `rpm` turns a 78 faster than a 33 (swing). The
anchor rows (techno, house, ambient, pop, hardstyle, rock, electronic) override almost nothing: they
ARE the default each world was written around. `skinFor(name, archetype)` normalises whatever it is
handed (an id, a French label, a hand-typed tag with spaces, accents or hyphens) through `ALIASES`
and falls back to the archetype's anchor, which is the same world `catalogue.worldFor` names. A
**pinned** world (`vizWorld` / `vizScreenWorld`, one per screen) keeps the playing genre's colours,
and its parameters only when that genre lives on the pinned world.

**The studio's vocabulary is the same vocabulary** (`analysis.EXTRA_GENRES` + `known_genres()`). The
live classifier honestly separates ~54 families, so a *tag* is where a sub-genre name comes from —
and a label the studio offers that the animation cannot resolve is a track somebody tagged carefully
and then watched get animated generically. The two lists are written in different languages; a test
reads the Python one and requires every label to reach a row of its own, not the archetype floor.
The ANALYSER has to hear them too: a tag or the trained head's verdict is served under the label's
own name ("Schranz", "Deutscher Krach"), and the look, the bar model and the tempo band were keyed by
family id only — so a track the model named "Gabber" had its bar read the generic way and no genre
look, and a word-by-word guess gave "Garage rock" UK garage's tempo and "Drumfunk" funk's.
`style.js#genreOf` now resolves every name once to `{ family, band, groove }` (`GENRE_ALIASES`: a
sub-genre's own band where it is written at a tempo of its own — hitech, hard house, nu metal, doom
—, null where the name spans octaves, and a groove only where it builds its beat unlike its family),
and `familyLook`, `grooveOf` and `tempoRangeFor` all read it. `viz.test.mjs` holds every studio label
to being known BY NAME, never from a word in it. A chosen genre (tag or model) sets the groove even
where it has no band.

**Nothing hard-switches.** style.rs refuses to rename the dominant family until a challenger has led
by a clear margin for a second and a half, and a change of world is a **dissolve**: the new world is
fetched and compiled while the old one keeps playing, and only once it is READY does a noise-edged
burn carry the new picture through the old over one bar (`DISSOLVE_FS`) — so a first visit to a world
is never a black frame. A second change while the first is still dissolving drops the one that was
leaving: three worlds on screen is not a crossfade, and it is three times the work.

**`lib/viz/geometry.js`** is what is left of the canvas-era geometry: it measures the occluder for
`uHole`, and it is the primitives the oscilloscope is drawn on (`place(angle, radial)`, where radial 1
is the frame's own edge rather than a circle inscribed in it, and the expanding `ringRx/ringRy`).
**`place` returns ONE shared array**, reused on every call so a 94 Hz loop makes no garbage: a caller
holding two results at once holds the same array twice, and the segment between them collapses to a
point with no error anywhere. Read the first point's numbers out before asking for the second.

**`lib/viz/post.js` is the CANVAS scenes' post pass** (the scope's bloom and grain) — the GL engine
has its own. What it learned still stands: the bloom is a second, small canvas over the first,
blended by CSS (the obvious build, reading the scene canvas and upscaling on the CPU side, measured
45–52 ms a frame against 0.26 ms for the scene); every `ctx.filter` runs on a small buffer, because
a filter applies over the area drawn INTO; and it times its own first frames and steps down a level
at a time. `webapp/test/post.test.mjs` pins it.

**How the animations are tested — two places, because only one of them has a GPU.**

- **`webapp/test/render/run.mjs`, the render bench** (not part of `npm test`: it needs a browser).
  It starts the Vite dev server, opens `test/render/bench.html` in headless Chromium (Playwright on
  SwiftShader, so no GPU is needed), drives each world through a synthetic arrangement
  (`music.mjs`: intro, builds, drops, a breakdown, at any BPM and genre) and writes a contact sheet
  per world to `test/render/out/` (git-ignored) — the only honest way to review a shader is to look
  at it. `--check` holds every world to the contracts: all four edges carry light in the drop; the
  drop is neither black nor washed out and almost nothing clips; the drop and the breakdown are
  measurably different pictures; on the phone layout under a centred cover, less than a quarter of
  the light sits behind it; and the picture moves materially more over the same two seconds at 180
  BPM than at 90 (`--tempo`). That last one is read three ways and the strongest counts — frame to
  frame on 24×14 blocks (grain and dither cancel; a fast world saturates), over the whole window (a
  calm world's slow drift only shows there) and pixel by pixel (a sea's small waves average out of
  every block) — because a single pair of frames right on a kick measures the kick's envelope, and
  most worlds scored ~1.0 on it. A clock in seconds scores ~1.0 on all three. Feedback worlds are
  warmed for ten seconds before they are judged: they are their own history. The dev server runs
  with no watcher and no hot reload: editing a world during a sweep used to reload the bench page
  under it, and every world after that "crashed" with `window.bench` undefined. By default a world
  runs on its OWN defaults (`fixed`), which is what the contracts are about; `--skin` pins it the
  way the smart engine does, so it wears `--genre`'s skin — the only way to see a shape switch
  (`tunnel` as ebm's helix, as peaktime's dashes) before a user does. `--pscale 2` renders the phone
  layout at twice the size, to read detail. `--strip` photographs the players' bar strip instead
  (`--size` sets it, default `390x40` — the phone's; `1280x56` is the desktop's — at `--pscale`
  density, default 3, over the blurred cover under its scrim, because a transparent layout can only
  be judged on what it sits on; `--light` puts it on Papier's cream scrim). The strip
  shot walks the SLEEVE's palette by default (`--palette cover`): `--cover striped` swaps the neutral
  fixture for a sleeve whose left, middle and right are nothing alike, which is the one picture that
  answers "does the row follow the artwork under it?" — and the report line prints the three anchors
  the decoder found and the seven stops the row walked. `--eco` photographs the scene's energy-saving
  grade, `--bars2d` times the canvas fallback on a real 2D canvas (520×56, best of three passes, with
  and without eco), and `--nograin` turns the post pass's film grain off, to tell a world's own noise
  from the grain laid over every world.
- **`webapp/test/viz.test.mjs` and `musical.test.mjs`** (node, in `npm test`) pin everything that can
  be decided without a GPU and that a GPU would only ever report as a black screen: the loader, the
  catalogue and the skins agree; every classifier family resolves by id AND by French label, and
  every studio sub-genre to a row of its own; every skin names a real world with parameters that
  world declares, and every world is some genre's picture; neighbours sharing a world (goa/darkpsy,
  dubstep/brostep, gabber/speedcore…) differ on a SHAPE switch; every `P_` define and every uniform a
  shader names is one the engine declares, and no variable shadows a GLSL built-in; the engine
  exposes no seconds clock. Then every world's DRIVER is run at 90 and 180 BPM over the same wall
  clock — measured 1.82x (flow) to 2.31x (forge) as far; a rate in seconds scores 1.00 — for ten
  minutes at 60 and at 250 BPM with quarter-second hitches (no NaN, no state past 1e4), and must
  stamp its events in beats near now. It found both faults above the day it was written: the
  diverging spring and the unbounded clocks. The oscilloscope's own tests (the trace against real
  samples) are unchanged and live there too. Both load the animation core from the shipped binary
  (`vizCoreFromBytes`): the reading every driver is handed is the Rust one.

  What the bars' two rounds added to that file: the palette WALKS the sleeve's zones and only when
  the source is the cover (and a grey band borrows the sleeve's hue), the decoder's zones are the
  colours the artwork CONTAINS (the most saturated cell of each column, never the muddy mean), the
  canvas row takes its colour per bead from `colourAt` and keeps the old low→high walk with no
  artwork, eco draws ONE flat fill per bead with no field behind it, and the GL engine hands the world
  the seven `uZone` vec4s, `uZoneOK = 0` with no palette, the transparent grade for the spectrum and
  the eco zeroes (bloom, grain, fringe, the `trail` param). The strip's third round pinned the other
  half: with `solid` the canvas row is ONE fill per bead in exactly that colour (and follows a
  `setOptions({ solid })` live), the strip keeps the sleeve walk only when no accent is handed; the GL
  engine reports `bloom: 0`, `grain: 0`, `ca: 0`, `lift: 0`, `flat: true` for the strip (and still a
  bloom full screen), hands the world `uSolidOK = 1` and the accent's sRGB bytes, and the two shader
  rules the band depended on are asserted at the source (`PREFILTER_FS` weights by coverage,
  `FINAL_FS` returns the flat colour before AgX).

**No constant that should be musical** (`lib/viz/musical.js`) is still the layer every driver reads:
`m.overBeats(n)` is a lifetime, `m.perBeat(n)` a rate, `m.ease(v, target, beats, dt)` a smoothing,
and the shape of the moment comes off `m.drive` / `m.weight` / `m.build` / `m.breakdown` /
`m.dropped`, plus the stamps (`m.stamp.main`, `.snare`, `.drop`, …) a driver turns into events. The
old canvas scenes had to be policed into it by a stopwatch test; the shaders cannot break it, and
the drivers are held to it by the test above.

**ANALYSIS AND RENDERING ARE DIFFERENT THINGS, and `lib/viz/bridge.js` is the line between them.**
The sound is analysed ONCE, in the tab that has the audio — one beat tracker, one classifier — so
the genre, the tempo and the grid are decided once and both screens agree by construction. What
crosses the channel is that analysis. What each side does with it is its own business: the player
and the projector pick their own scene (`vizMode` / `vizScreenMode`), their own quality tier and
their own frame rate, and neither waits for the other. The player can sit on "Aucune" while the
projector runs, which is a supported arrangement and now has a button for it.

The level the analysis runs AT is the only thing that must be shared, and it is **the most demanding
of the two**: the viewer announces what its scene needs (`lv` on its hello, re-announced when the
projector's mode changes), `host.js` subscribes at that level, and the engine's own
`recomputeLevel` maxes it with whatever this tab wants — so the rule falls out of machinery that
already existed.

**Why the two screens used to drift apart** — it was never a clock problem, it was a sampling one.
The engine runs at ~94 Hz and the channel publishes at 45, so a beat, which is true on exactly ONE
analysis frame, had a better than even chance of landing in a frame the throttle dropped: the
projector was missing about half of every track's beats, kicks and downbeats. Continuous values can
be sampled; **events have to be latched**. `beat`, `downbeat`, `kickHit`, the style kick's `hit` and
the peak `onset` are accumulated across the dropped frames and cleared once sent. `kickHit` was also
simply absent from the payload, so every animation that fires on a kick never fired at all on the
second screen — which was every animation built on the kick. `webapp/test/bridge.test.mjs` pins both halves:
no event lost to the throttle, and no event reported twice.

**The projector window** (`routes/Viz.svelte`, `lib/viz/bridge.js`, `lib/viz/host.js`) is the same
SPA on `#/viz`, opened in a second tab to be dragged onto a beamer. It plays **nothing**: a second
`<audio>` would be a second stream, a second decode and a second playhead drifting out of sync with
the room within a minute. The playing tab publishes its analysis frames over a BroadcastChannel
(~800 bytes at 45 Hz — the melodic channel, the dynamics gate and the `look` vector are in there
too; without them the projector ran the same scenes with no quiet passages, no melody layer and the
neutral default look, which is most of why the second screen looked more generic than the player it
mirrors) and the projector renders them — one decode, one analysis, one timeline. A
live viewer is also what tells the engine to keep running while the player tab is hidden. That
window never writes the playback session back (`DISPLAY_ONLY` in `stores.js`): its snapshot is
frozen at the moment it opened, and writing it would roll the real player's position back to then.

Three things keep that link alive, and each fixes a way it used to die:
- the engine's **upgrade to the audio-thread clock is retried**, not attempted once. An AudioWorklet
  needs an AudioContext, and the context only exists once something wired the player's element into
  the graph — which normally happens *after* a projector window has subscribed. Giving up on the
  first look left the engine on rAF for the session, and rAF stops in a hidden tab: the projector
  froze the moment the player went behind it.
- liveness is a **transport heartbeat**, not the frames. A paused player sends no frames and is
  still very much there, and the viewer's own ping is a `setInterval` in a window browsers throttle
  to once a minute — so the timeout is generous (90 s), a closing window says goodbye, and a
  re-woken one re-announces at once.
- **more than one tab can publish.** Leaving the app open twice is ordinary, and both tabs answered
  a projector's hello, so it showed whichever landed last — for an idle second tab, "nothing
  playing" over the top of a tab that was playing. Every message carries its sender and the
  projector follows ONE: it prefers a tab reporting playback and only lets another take over once
  that one goes quiet.

**Animations stop when the music does.** `Visualizer.svelte` takes a `paused` prop: it keeps drawing
through a 600 ms fade so the scene winds down rather than freezing, then stops the loop, drops its
engine subscription and clears the canvas. The projector learns the transport state from the
heartbeat and does the same.

**Reloading from scratch** (`lib/hardreload.js`, `components/HardReload.svelte`, Réglages →
*Recharger l'application*). After a GPU crash Chromium refuses WebGL to the page, the visualizer falls
back to the 2D canvas for good (bars for every mode, the scope for the scope) and nothing inside the
document can undo it. The button forgets what the DEVICE learnt (verdicts, silence bounds, the
convicted audio outputs, the learnt look-ahead), unregisters the service worker, empties Cache
Storage (only the shell lives there) and reloads past every cache; settings, the session and
IndexedDB (downloads, offline copies) are kept. `lib/viz/glstatus.js` records a refused context and
the animation settings then show the button with what happened.

**Eco mode** (`ecoMode` in stores.js, `EcoToggle.svelte`) is the switch above all of them: no
animation anywhere on the device — the visualizer, the backdrop's crossfades and the live lyric line
— without destroying the setup underneath, so turning it off restores exactly what was there. It
lives in the full-screen player footers next to the quality chip: one tap away, and taking no place
in the transport row. `effectiveMode` returns `"off"` for it, and **"off" means no canvas anywhere**,
the settings preview included — a preview that kept a canvas alive to show what was just switched
off would be precisely the waste the setting exists to stop.

## The bars: an empty band is not « at its usual height »

A bar shows how far its band stands from its own recent past, so a band that holds NOTHING equals its past
and stood at a third of the row: one 6 kHz tone lit the bass end more (3.26) than the treble (2.21). Any
« relative to itself » measure needs its own floor (`viz_bars.rs#EMPTY`, 0.06 of the analyser's range).
After touching `viz_bars.rs`, `viz_scope.rs` or the bands: `npm run wasm`, then `node webapp/rhythm/oracle.mjs`,
which writes what the shipped binary draws for `desktop/crates/nz-viz` to match (1.8e-7 apart on 2026-12-23).
