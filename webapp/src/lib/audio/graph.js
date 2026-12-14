// The player's Web Audio graph: the analyser taps the visualizer engine reads,
// and an optional DSP chain (10-band EQ, bass enhancement, volume
// normalization, safety limiter) plus the per-source gains a CROSSFADE needs.
// Streams are same-origin (/api/stream), so the element isn't CORS-tainted and
// the analysers can read its samples.
//
// createMediaElementSource can only run ONCE per element and re-routes its
// output through the AudioContext, so once wired an element's audio flows
// through the graph. That's why we wire LAZILY and only when something actually
// needs it — a visualizer view is open, OR the user enabled an effect, OR
// crossfade is on. When nothing needs it we keep a PURE audio path: an
// AudioContext gets suspended while a tab is backgrounded, which would silently
// cut background playback, so the default (nothing enabled) never touches Web
// Audio at all.
//
// The chain is (the ORDER is the person's own rule, identical in the native
// app's engine — see docs/agents/playback.md, « the order of the chain »):
//
//   elA → srcA → normA → fadeA ─┐
//   elB → srcB → normB → fadeB ─┼→ input → volume → eq[0..9] → bass → bassComp
//   preview → normP → fadeP ───────────────┘ (after `volume`: the share sheet's
//                                             element keeps its own volume)
//                                                              │
//                                                              ├→ satPre  (the EQ's meter —
//                                                              ↓            see saturation.js)
//                                                          limiter → output ─┬→ [mono gain → panner → limiter] → lookahead → destination
//                                                                             ├→ analysisBus → analyserLo/Hi
//                                                                             └→ analysisBus → scope, rhythm
//
//  1. LEVEL first: the track's loudness normalization (`norm`, per source) and
//     the person's volume (`volume`, shared — their slider, mute and the sleep
//     timer's fade). Both are plain linear gains, so between themselves their
//     order changes nothing; what matters is that they come BEFORE anything
//     that is not linear. The volume used to be the element's own `volume`,
//     which Chromium applies before the MediaElementAudioSourceNode but the
//     spec does not promise (and iOS ignores outright): a node says it.
//  2. TONE after the level: the ten EQ bands, then the bass shelf and the
//     compressor that tames it. The compressor's threshold is absolute, so it
//     must see the level the listener chose: a bass lift on a track turned
//     down is not a bass lift that needs taming. The EQ before the shelf: both
//     are linear filters (their order is free), the compressor belongs right
//     after the boost it exists for.
//  3. The LIMITER last. Nothing after it may raise a sample: `output`, the
//     look-ahead (a delay) and the analysis taps only copy or delay. The one
//     stage that can raise one — the balance, whose W3C stereo law folds the
//     far channel INTO the near one (R + L·sin, up to +6 dB at a hard pan) — is
//     inserted only while engaged and carries its own limiter at its end, so
//     the last node the ear path crosses before the destination is always a
//     limiter. The analysers keep reading `output` (post-limiter, pre-balance:
//     the original stereo image, see pan.js).
//
// The crossfade's `fade` gain is PER SOURCE and upstream of everything shared:
// the transition envelope of one track, never the person's level.
//
// Three things about that shape are load-bearing:
//
//  - the normalization gain is PER SOURCE, not shared. A crossfade has two
//    tracks audible at once and each carries its own ReplayGain, so one shared
//    node could only ever be right for one of them — the overlap would step the
//    other track's level. The fade gain is a second, separate node on purpose:
//    normalization and the fade envelope are scheduled independently (a level
//    change ramps over 50 ms; a fade runs for seconds), and multiplying them
//    into one node means every level change would have to re-derive the
//    fade's whole scheduled curve.
//  - the analysers tap BEFORE the look-ahead delay. That delay is what lets
//    the animation engine see the audio slightly before the listener hears it,
//    which is the whole point of it (see setLookahead).
//  - the mono/balance stage (`lib/audio/pan.js`) sits AFTER `output` and BEFORE
//    the look-ahead, and the analysers tap `output` ITSELF: the rhythm
//    analyser, the stereo scope and the visualizer must keep the ORIGINAL
//    stereo signal. A mono fold would erase exactly the two different channels
//    the scope exists to draw, and a balance would move the image the
//    animation is reading. The stage is bypassed by a direct connection when
//    mono is off and balance is 0 — no extra node, no extra latency, no extra
//    CPU on the default path — and entering or leaving it crosses a ~30 ms
//    dry/wet fade so a setting changed mid-song never clicks (`applyPan`).
//
// THE DIRECT PATH (lib/audio/output.js decides when): no element is routed at
// all. The browser's media pipeline plays it, and what the graph would have
// done is done without touching the sound on its way out:
//
//   elA ──────────────────────────────→ the system's media output
//    └ captureStream() → capA ─┐
//   elB ─→ … the same ─ capB ──┼→ analysisBus → analysers, scope, rhythm tap
//                   outputNode ┘               (nothing reaches destination)
//
//  - the normalization and the fade envelope ride on element.volume (the
//    `vols` strips below): the same equal-power curve, driven from a timer, and
//    a gain that can only go DOWN, since volume stops at 1;
//  - the analysis reads a COPY of the sound (a MediaStream the element tees
//    off its own renderer), so an animation that stutters costs a picture,
//    never a piece of the music;
//  - the context is suspended whenever nothing is analysing, so a phone in a
//    car with its screen off has exactly one audio stream open: the element's.
// Elements routed before the path went direct keep playing through the graph
// until the player hands them over to fresh ones (Player.svelte#renewElements):
// a routed element cannot be taken back out.

import {
  eqEnabled,
  eqBands,
  bassBoost,
  normalization,
  crossfadeEnabled,
  vizLookahead,
  vizLookaheadMode,
} from "../stores.js";
import { directOutput } from "./output.js";
import { CENTRE_EPS, clampBalance, panSettings } from "./pan.js";

let ctx = null;
// How many contexts this page has built: a new number is a fresh context.
let ctxSerial = 0;
let analyserLo = null; // fine frequency resolution — the low end
let analyserHi = null; // fine TIME resolution — transients and the high end

// The DSP nodes, built once with the context.
let inputNode = null; // every source sums here
// The person's level (volume × mute × sleep fade), shared: after the sources'
// normalization, before the tone stage. See the chain above.
let volumeNode = null;
let volumeLevel = null; // the level last scheduled on it
let outputNode = null;
// What every reader of the sound taps: the processed output, and on the direct
// path the captured copies of the elements.
let analysisBus = null;
let lookaheadNode = null; // DelayNode, 0 s unless the user asks for compensation
// The mono/balance stage (lib/audio/pan.js): output → panGain → panNode →
// look-ahead while either setting is on, and a direct output → look-ahead
// otherwise. `panDry` carries the sound only during the ~30 ms dry/wet fade
// that enters or leaves the stage (and during the channel-count change of the
// mono switch), then it is disconnected. The analysers tap `outputNode`, BEFORE
// all of this: they keep the original stereo signal.
let panGain = null; // the mono down-mix (channelCount 1) and the wet gain
let panNode = null; // StereoPannerNode (the balance), when the browser has one
let panDry = null; // the dry branch of entering/leaving the stage
// The stage's own safety limiter, the last node of the wet path: the balance
// can raise a sample the main limiter already let through (see the chain).
let panLimiter = null;
let panStageOn = false; // steady state: the sound goes through panGain/panNode
let panDirectLive = false; // outputNode → lookaheadNode is the active path
let panDryLive = false; // outputNode → panDry → lookaheadNode is connected
let panWetLive = false; // outputNode → panGain → panNode → lookaheadNode is connected
let panMonoSet = false; // the channelCount currently set on panGain
let panSerial = 0; // invalidates a transition's deferred cleanup
// The dry/wet fade's time constant. 6 ms settles in ~36 ms: long enough to hide
// the junction of two paths, short enough that a hand on the switch does not
// hear a fade. Both gains start at complementary values and share the
// constant, so they sum to exactly 1 through the whole transition — no +6 dB
// overlap and no notch in the middle.
const PAN_FADE_TAU = 0.006;
let eqFilters = [];
let bassNode = null;
// Two-stage protection for the bass lift:
//  1) bassComp — a gentle, soft-knee compressor whose amount tracks the boost.
//     It does ~90% of the taming, smoothly and (near-)inaudibly, so the low end
//     stays controlled instead of ballooning.
//  2) limiterNode — a true brick-wall AFTER it, as a last-resort safety that
//     only nips the rare peak the compressor let through, so nothing clips.
let bassComp = null;
let limiterNode = null;

// The equalizer's own meter tap (lib/audio/saturation.js): an analyser AFTER
// the EQ, the bass shelf and its compressor and BEFORE the safety limiter. It
// answers a different question from the two analysers below — what the user's
// settings have done to the signal, and how much the limiter has to catch —
// and must not move them: they read what the listener HEARS, after the limiter.
// Refcounted and built on demand, like the scope: a session that never opens
// the equalizer's meter pays nothing.
let satPre = null;
let satRefs = 0;

// createMediaElementSource may only run ONCE per element, so each wired element
// keeps its strip of the graph here: { source, norm, fade, gainDb }. The player
// keeps two <audio> elements (for gapless quality switching and crossfades) and
// the share sheet adds a preview one, so this Map holds three entries at most —
// and an entry is dropped explicitly (releasePreview) rather than by GC, since
// a source node must be disconnected when its element is discarded.
const strips = new Map();

// Whichever <audio> element is currently active, and whether any visualizer
// view actually needs the analysers yet. `analyserWanted` is sticky (once a
// view has asked, every later element is routed, so re-opening the player never
// re-routes a playing element); `analysisActive` is whether the engine is
// running right now, which is what the direct path's capture follows.
let currentEl = null;
let analyserWanted = false;
let analysisActive = false;
// The direct path is in force (lib/audio/output.js#directOutput).
let direct = false;

// Fixed graphic-EQ centre frequencies (Hz), low→high. 10 bands.
const EQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
// Per-band gain range (dB).
const EQ_MIN_DB = -16;
const EQ_MAX_DB = 16;

// Analyser sizes. The old graph had ONE 512-point analyser: at 48 kHz that is a
// 93 Hz bin, so every log-spaced bar below ~400 Hz landed on the same two or
// three bins and the low end rendered as flat groups of identical bars. The fix
// is two analysers rather than one compromise:
//  - LO: 8192 points → 5.9 Hz bins (a semitone at 100 Hz is 6 Hz), 170 ms
//    window. Bass is slow, so the window length costs nothing there.
//  - HI: 2048 points → 23 Hz bins, 43 ms window. Fast enough for transients,
//    which is what the mids/highs and the onset detector need.
const FFT_LO = 8192;
const FFT_HI = 2048;
// The equalizer meter's own analyser. 4096 points → 11.7 Hz bins and an 85 ms
// window at 48 kHz: fine enough for octave bands down to 31 Hz, and half the
// FFT cost of the visualizer's fine analyser. The meter reads its POST peak
// from analyserLo (8192 points) and compares the most recent 4096 samples of
// each, so both sides of the limiter are judged on the same 85 ms of audio.
const SAT_FFT = 4096;
// Where the readers stop trusting LO and start trusting HI. Below it LO's
// resolution is what matters; above it HI's speed is.
export const SPLIT_HZ = 420;

// Current effect settings, mirrored from the stores (see the subscriptions at
// the bottom of this file). Defaults are neutral / off.
const fx = {
  eq: false,
  bands: new Array(10).fill(0),
  bass: 0,
  norm: "off",
  crossfade: false,
  lookahead: 0,
  lookaheadAuto: true,
  // The audible output's mono fold and left/right balance (lib/audio/pan.js).
  // Off and centred by default: the stage then has no node in the path at all.
  mono: false,
  balance: 0,
};

// IMPORTANT: Deezer's GAIN is the track's *loudness*, NOT the gain to apply.
// The ReplayGain adjustment that normalizes it to Deezer's reference is
// -(GAIN + 18.4) — the exact transform deemix uses for its ReplayGain tags.
// null when unknown → that track isn't normalized (we never invent a gain).
const RG_REFERENCE = 18.4; // Deezer's reference loudness offset (dB)

// Volume normalization is STATIC: we take the track's ReplayGain adjustment and
// apply it as a fixed gain for the whole track — no compression, nothing moving
// during playback. The level shifts the overall target loudness; "off" disables
// it entirely.
//
// The offsets are deliberately hot: the ReplayGain adjustment turns LOUD tracks
// DOWN (their adjustment is negative) and quiet tracks up from an already-low
// peak, so raising the target reference does NOT push peaks toward clipping —
// and the brick-wall limiter at the end of the chain catches whatever transient
// slips through. That lets us land noticeably louder without saturation:
//   low ≈ -16 LUFS · medium ≈ -13 LUFS · high ≈ -10 LUFS (Spotify-loud).
const NORM_OFFSET = { off: 0, low: 2, medium: 5, high: 8 }; // dB
const GAIN_MIN_DB = -24;
const GAIN_MAX_DB = 12;

const dbToGain = (db) => Math.pow(10, db / 20);

// The linear gain to apply for a track's ReplayGain at the current level. 1.0
// (0 dB, no change) when normalization is off or the track's gain is unknown.
function normLinearFor(gainDb) {
  if (fx.norm === "off" || gainDb == null) return 1;
  const replayGain = -(gainDb + RG_REFERENCE); // Deezer loudness → RG adjust
  const db = Math.max(
    GAIN_MIN_DB,
    Math.min(GAIN_MAX_DB, replayGain + (NORM_OFFSET[fx.norm] || 0))
  );
  return dbToGain(db);
}

function effectsOn() {
  return (
    (fx.norm && fx.norm !== "off") ||
    (fx.eq && fx.bands.some((g) => Math.abs(g) > 0.01)) ||
    fx.bass > 0.01 ||
    fx.crossfade ||
    // Mono and balance are heard only through the graph, so they route the
    // element exactly like an effect does. Off/centre costs nothing.
    fx.mono ||
    Math.abs(fx.balance) > CENTRE_EPS
  );
}

// The furthest the analysis can run ahead of the speakers (ms).
export const LOOKAHEAD_MAX = 300;

// THE AUTOMATIC LOOK-AHEAD (vizLookaheadMode "auto", the default). The
// analysis needs ~45 ms of audio past an event before it is sure of it, and
// what it has is the output latency: a frame reaches the page that much before
// its audio reaches the listener. Bluetooth gives it hundreds of milliseconds;
// a desktop's short output path can give it less than it needs, and then a
// kick is drawn a picture or two after it is heard. The engine measures how
// early its frames really arrive and asks for exactly the delay that makes up
// the difference (engine.js#tuneLookahead) — using the latency the OS reports,
// so nobody has to guess a number.
//
// Moving a DelayNode's delay resamples what is in it: a pitch glide. So an
// automatic change is a slow linear ramp, AUTO_RATE seconds of delay per
// second — 0.3% of speed, five cents, where a trained ear starts to hear a
// pitch change at five to ten. A 30 ms correction takes ten seconds and is
// heard as nothing. A change the listener makes by hand still takes a quarter
// of a second: they asked for it. The last automatic value is remembered per
// device, and a new graph starts on it before any audio flows through it.
const AUTO_RATE = 0.003;
export const AUTO_LOOKAHEAD_MAX = 150; // ms
const LEARNED_KEY = "viz.lookahead.learned";
let autoLead = (() => {
  try {
    const v = parseFloat(localStorage.getItem(LEARNED_KEY));
    return Number.isFinite(v) ? Math.max(0, Math.min(AUTO_LOOKAHEAD_MAX, v)) / 1000 : 0;
  } catch {
    return 0;
  }
})();
let scheduledLead = null; // seconds: what the delay is on its way to
let leadSettlesAt = 0; // performance.now() when that ramp lands

// The interval of the setValueCurveAtTime we last scheduled on a param.
//
// This exists because of a spec rule with teeth: setValueCurveAtTime(T, D)
// THROWS NotSupportedError when any automation method is called at a time
// inside [T, T+D). And cancelScheduledValues(t) only drops events whose time is
// at or after `t` — a curve that started BEFORE `t` has an event time before
// `t`, so it survives the cancel with its interval still straddling `t`.
// Scheduling the next fade at `t` then lands inside the live curve and throws.
// Remembering where the curve starts is what lets us cancel it for real.
//
// It also remembers the curve ITSELF (and the last value set), so the value a
// param has at any time is known exactly — `valueAt`. `param.value` is not
// that: it is the value of the last quantum the audio thread RENDERED, a few
// milliseconds behind `currentTime`, so a fade re-armed from it started from a
// value the envelope had already left (a step of up to 8 % on the 60 ms skip
// ramp). A transition gain is never allowed to jump (docs/agents/playback.md,
// « the transition gain never jumps »).
const runningCurves = new WeakMap();
// param -> { v, t }: the last value set on a param by setAt.
const setValues = new WeakMap();

/**
 * The value our own automation gives `param` at time `t` (seconds, the
 * context's clock), computed the way the spec interpolates a value curve
 * (Web Audio §1.6.3, setValueCurveAtTime: linear between the points). Falls
 * back to `param.value` for a param we scheduled nothing on. Exported for the
 * tests.
 */
export function valueAt(param, t) {
  const c = runningCurves.get(param);
  if (c && c.curve) {
    const v = c.curve;
    const n = v.length;
    if (t >= c.end || n < 2) return v[n - 1];
    if (t <= c.start) return v[0];
    const k = ((n - 1) * (t - c.start)) / (c.end - c.start);
    const i = Math.min(n - 2, Math.floor(k));
    return v[i] + (v[i + 1] - v[i]) * (k - i);
  }
  const set = setValues.get(param);
  if (set && set.t <= t + 1e-9) return set.v;
  return param.value;
}

// Cancel whatever automation is scheduled on a param and hold it where it
// audibly IS. cancelScheduledValues alone is not enough: per spec it misses a
// setValueCurveAtTime already running (a crossfade in flight), which would keep
// running to its end. cancelAndHoldAtTime is the call that stops it; older
// engines lack it, and there the curve has to be cancelled from its own start.
function holdParam(param, t) {
  // Where the envelope IS at `t`, by our own record: the hold must land there.
  const v = valueAt(param, t);
  if (typeof param.cancelAndHoldAtTime === "function") {
    try {
      param.cancelAndHoldAtTime(t);
      runningCurves.delete(param);
      setValues.set(param, { v, t });
      return;
    } catch {
      /* fall through */
    }
  }
  const curve = runningCurves.get(param);
  // Cancel from the curve's start, not from `t`: only a cancel time at or
  // before the curve's event time actually removes it. This is the whole reason
  // interrupting a fade used to throw instead of re-arming.
  const from = curve && curve.start <= t && t < curve.end ? curve.start : t;
  param.cancelScheduledValues(from);
  setAt(param, v, t);
  runningCurves.delete(param);
}

// setValueAtTime that cannot throw. After the hold above, nothing should be
// left over `t` — but engines disagree on what cancelAndHoldAtTime leaves
// behind a curve it interrupts, and one of them (the Android WebView, Chrome
// 154) left the REST of the curve, restarted at the cancel time: a 60 ms skip
// ramp interrupted 9 ms in became a 50.7 ms curve starting exactly at `t`, and
// the next setValueAtTime(1, t) threw NotSupportedError. That throw landed
// inside the player's track load, which then never finished — no gain snap, no
// "done loading", the seek bar ignoring the new track. So whatever an engine
// leaves, the timeline is cleared and the value set: cancelScheduledValues(0)
// removes every event, a curve in flight included, and the param is then at
// `v` from `t`, which is what the caller asked for.
function setAt(param, v, t) {
  try {
    param.setValueAtTime(v, t);
  } catch {
    clearParam(param);
    param.setValueAtTime(v, t);
  }
  setValues.set(param, { v, t });
}

// The param is now moved by automation `valueAt` does not model (a
// setTargetAtTime, a linear ramp): its record no longer describes it, and the
// next hold reads `param.value` instead.
function forget(param) {
  runningCurves.delete(param);
  setValues.delete(param);
}

function clearParam(param) {
  param.cancelScheduledValues(0);
  runningCurves.delete(param);
  setValues.delete(param);
}

// Schedule the equal-power ramp on a gain param and remember its interval.
function scheduleFadeCurve(param, from, to, t, seconds) {
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const curve = equalPowerCurve(from, to);
      param.setValueCurveAtTime(curve, t, seconds);
      runningCurves.set(param, { start: t, end: t + seconds, curve });
      return;
    } catch {
      // Something an engine left on the timeline is in the way. Clear it and
      // try once more from where the fade starts: a curve lost is a cut, and a
      // cut mid-waveform is the click this fade exists to avoid.
      if (attempt === 0) {
        clearParam(param);
        setAt(param, from, t);
      }
    }
  }
  // A scheduling quirk must never cost the fade — or the track. Land the end
  // value instead and forget the curve; the gain is still correct, just not
  // curved.
  setAt(param, to, t);
  runningCurves.delete(param);
}

// Re-arm one gain param: hold where it is, then ramp to `to`. Exported so the
// interruption path can be driven from Node with a spec-faithful mock param.
export function fadeParam(param, from, to, t, seconds) {
  holdParam(param, t);
  if (seconds <= 0.01) {
    setAt(param, to, t);
    return;
  }
  setAt(param, from, t);
  scheduleFadeCurve(param, from, to, t, seconds);
}

// Hold a param at `v` from `t`, whatever is scheduled on it. Exported for the
// same reason as fadeParam.
export function setParam(param, v, t) {
  holdParam(param, t);
  setAt(param, v, t);
}

// The brick-wall safety limiter: threshold just below 0 dBFS, high ratio, fast
// attack. It only nips the rare peak the stages before it let through, so it
// stays essentially inaudible while still guaranteeing nothing saturates.
// Transparent below threshold, so it never touches normal, already-normalized
// audio.
function makeLimiter(c) {
  const l = c.createDynamicsCompressor();
  l.threshold.value = -0.5;
  l.knee.value = 0;
  l.ratio.value = 20;
  l.attack.value = 0.002;
  l.release.value = 0.06;
  return l;
}

// Build the shared graph once. Returns false if Web Audio is unavailable.
function ensureGraph() {
  if (ctx) return true;
  const AC = window.AudioContext || window.webkitAudioContext;
  if (!AC) return false;
  try {
    // latencyHint "playback": the context renders with larger internal buffers,
    // which is what makes the graph glitch-proof under CPU load (scrolling, the
    // visualizer canvas, GC). The default "interactive" hint uses the smallest
    // buffers and audibly underruns (sub-100ms dropouts) on busy main threads —
    // and for music playback the extra output latency is imperceptible.
    ctx = new AC({ latencyHint: "playback" });
    ctxSerial++;
    inputNode = ctx.createGain();
    volumeNode = ctx.createGain();
    volumeNode.gain.value = baseVolume;
    volumeLevel = baseVolume;
    outputNode = ctx.createGain();

    eqFilters = EQ_FREQS.map((f) => {
      const b = ctx.createBiquadFilter();
      b.type = "peaking";
      b.frequency.value = f;
      b.Q.value = 1.1;
      b.gain.value = 0;
      return b;
    });

    bassNode = ctx.createBiquadFilter();
    bassNode.type = "lowshelf";
    bassNode.frequency.value = 120;
    bassNode.gain.value = 0;

    // Stage 1 — gentle, soft-knee compressor that carries most of the bass
    // taming. Its params are set from the boost amount in applyEffects; neutral
    // (ratio 1) when there's no boost, so it's inaudible on normal audio.
    bassComp = ctx.createDynamicsCompressor();
    bassComp.threshold.value = 0;
    bassComp.knee.value = 30; // wide, soft knee → smooth, not pumping
    bassComp.ratio.value = 1;
    bassComp.attack.value = 0.012;
    bassComp.release.value = 0.22;

    // Stage 2 — true brick-wall safety limiter AFTER the compressor: threshold
    // just below 0 dBFS, high ratio, fast attack. It only nips the rare peak the
    // compressor let through, so it stays essentially inaudible while still
    // guaranteeing nothing saturates. Transparent below threshold, so it never
    // touches normal, already-normalized audio.
    limiterNode = makeLimiter(ctx);

    // Smoothing stays at 0 on BOTH analysers: the readers run their own
    // attack/release envelopes per band, and the onset detector needs raw,
    // unsmoothed frames — the analyser's own IIR would smear exactly the
    // transients it is looking for.
    analyserLo = ctx.createAnalyser();
    analyserLo.fftSize = FFT_LO;
    analyserLo.smoothingTimeConstant = 0;
    analyserLo.minDecibels = -100;
    analyserLo.maxDecibels = -10;
    analyserHi = ctx.createAnalyser();
    analyserHi.fftSize = FFT_HI;
    analyserHi.smoothingTimeConstant = 0;
    analyserHi.minDecibels = -100;
    analyserHi.maxDecibels = -10;

    // The look-ahead delay. maxDelayTime is fixed at construction, so reserve
    // the whole adjustable range up front. It starts where it should be, at
    // once, when nothing is playing yet — nothing has flowed through it, so
    // there is nothing to glide. Built under a track that is already playing
    // (a visualizer opened mid-song), it starts at zero and ramps: a delay line
    // switched in full would be that many milliseconds of silence.
    lookaheadNode = ctx.createDelay(LOOKAHEAD_MAX / 1000);
    scheduledLead = currentEl && !currentEl.paused ? 0 : wantedLead();
    lookaheadNode.delayTime.value = scheduledLead;
    leadSettlesAt = 0;

    // Wire the fixed chain (sources attach to inputNode in wireAudio).
    inputNode.connect(volumeNode);
    let node = volumeNode;
    for (const b of eqFilters) {
      node.connect(b);
      node = b;
    }
    node.connect(bassNode);
    node = bassNode;
    node.connect(bassComp);
    node = bassComp;
    node.connect(limiterNode);
    node = limiterNode;
    node.connect(outputNode);
    outputNode.connect(lookaheadNode);
    // The mono/balance stage. `outputNode → lookaheadNode` above is the
    // BYPASS: the stage's nodes are built here but not inserted unless the
    // persisted setting asks for them (`applyPan(true)` below wires it before
    // the first sample, so a fresh graph never starts in the wrong mode).
    // `analysisBus` taps outputNode, so none of these nodes is visible to the
    // analysers, the scope or the rhythm tap.
    panGain = ctx.createGain();
    panGain.gain.value = 1;
    panGain.channelInterpretation = "speakers"; // the 0.5·(L+R) down-mix rule
    panNode = typeof ctx.createStereoPanner === "function" ? ctx.createStereoPanner() : null;
    if (panNode) panNode.pan.value = clampBalance(fx.balance);
    panDry = ctx.createGain();
    panDry.gain.value = 1;
    panLimiter = makeLimiter(ctx);
    panStageOn = false;
    panDirectLive = true;
    panDryLive = false;
    panWetLive = false;
    panMonoSet = false;
    panSerial++;
    lookaheadNode.connect(ctx.destination);
    analysisBus = ctx.createGain();
    outputNode.connect(analysisBus);
    analysisBus.connect(analyserLo);
    analysisBus.connect(analyserHi);

    applyEffects();
    applyPan(true);
    // A context rebuilt under a scope that is still on screen (resetContext)
    // gets its tap back.
    if (scopeRefs > 0 && !scopeAnL) buildScope();
    // Same for the equalizer's meter (saturation.js): a meter still open when
    // the graph was rebuilt.
    if (satRefs > 0) buildSaturationTap();
    return true;
  } catch {
    ctx = null;
    analysisBus = null;
    volumeNode = null;
    panGain = panNode = panDry = panLimiter = null;
    panStageOn = panDirectLive = panDryLive = panWetLive = panMonoSet = false;
    panSerial++;
    return false;
  }
}

// Push the current fx settings onto the live nodes (ramped so changes don't
// click). Safe to call before the graph exists (it no-ops).
function applyEffects() {
  if (!ctx) return;
  const t = ctx.currentTime;
  const bands = fx.eq ? fx.bands : new Array(10).fill(0);
  eqFilters.forEach((b, i) => {
    const g = Math.max(EQ_MIN_DB, Math.min(EQ_MAX_DB, +bands[i] || 0));
    b.gain.setTargetAtTime(g, t, 0.02);
  });

  const bass = Math.max(0, Math.min(1, +fx.bass || 0));
  const bassDb = bass * 12; // low-shelf lift, 0..+12 dB
  bassNode.gain.setTargetAtTime(bassDb, t, 0.02);
  // Stage-1 compressor scales with the boost: more lift → lower threshold and a
  // higher ratio, so it does most of the taming. At bass 0 it's neutral
  // (threshold 0, ratio 1) and inaudible.
  if (bass > 0.001) {
    bassComp.threshold.setTargetAtTime(-6 - bass * 14, t, 0.05); // 0→-6, 1→-20 dB
    bassComp.ratio.setTargetAtTime(2 + bass * 4, t, 0.05); // 0→2, 1→6
  } else {
    bassComp.threshold.setTargetAtTime(0, t, 0.05);
    bassComp.ratio.setTargetAtTime(1, t, 0.05);
  }

  applyLookahead();

  // Static normalization gain on every wired source. Ramp here: this path runs
  // on a LEVEL change (or an EQ/bass tweak) that happens mid-track, where an
  // instant jump would click. A track HANDOVER snaps instead — see setTrackGain.
  for (const el of strips.keys()) applyNorm(el, false);
  applyDirectVolumes();
}

// --- mono and balance (lib/audio/pan.js) -----------------------------------
//
// The stage is two nodes in steady state — a GainNode whose channelCount=1
// down-mixes 0.5·(L+R) when mono is on, and a StereoPannerNode for the balance —
// plus a third, `panDry`, which only exists during the crossfade that enters or
// leaves the stage. The stage is bypassed by `outputNode → lookaheadNode` when
// mono is off and balance is 0, so the default path has no extra node and no
// extra latency; the analysers keep reading `outputNode`, i.e. the ORIGINAL
// stereo signal (see the file header).
//
// A live change must not click. A gain cannot be ramped through the down-mix
// itself (channelCount is not automatable), so the structural changes are made
// behind a dry/wet crossfade: both paths carry the same sound with
// complementary gains (1-e^-t/τ and e^-t/τ, same τ, sum exactly 1), the change
// is made while the wet path is silent, and the dry branch is then dropped.
// `panDry` is never the only path for a deferred step: if a backgrounded page
// throttles the cleanup timer, the sound is already coming out of the correct
// branch and only an extra node waits to be disconnected.

// Run `fn` after roughly `seconds` of AUDIO-clock time, falling back to a
// timer. A timer alone is what a backgrounded WebView throttles (playback.md:
// "no skip waits on a timer"), so the audio clock is the primary here too.
function afterAudio(seconds, fn) {
  const context = ctx;
  if (!context) return;
  let done = false;
  let node = null;
  let mute = null;
  const run = () => {
    if (done) return;
    done = true;
    clearTimeout(timer);
    try {
      node?.disconnect();
      mute?.disconnect();
    } catch {
      /* already gone */
    }
    fn();
  };
  const timer = setTimeout(run, Math.max(0, seconds * 1000) + 120);
  try {
    node = context.createConstantSource();
    mute = context.createGain();
    mute.gain.value = 0;
    node.connect(mute);
    mute.connect(context.destination);
    node.onended = run;
    const t = context.currentTime;
    node.start(t);
    node.stop(t + Math.max(0.001, seconds));
  } catch {
    /* the timer alone, then */
  }
}

// The crossfade is ~99.97% done after 8 time constants; the deferred call only
// disconnects a node whose gain is already inaudible.
function afterPanFade(token, fn) {
  afterAudio(PAN_FADE_TAU * 8, () => {
    if (token === panSerial) fn(token);
  });
}

// Hold a parameter where it actually is, then approach `to` exponentially.
// `setTargetAtTime` never jumps and, used from complementary starts with the
// same τ, keeps two gains summing to 1.
function rampPan(param, to, t, tau = PAN_FADE_TAU) {
  holdParam(param, t);
  param.setTargetAtTime(to, t, tau);
  forget(param);
}

function connectDirect() {
  if (panDirectLive) return;
  outputNode.connect(lookaheadNode);
  panDirectLive = true;
}

function disconnectDirect() {
  if (!panDirectLive) return;
  try {
    outputNode.disconnect(lookaheadNode);
  } catch {
    /* already gone */
  }
  panDirectLive = false;
}

function connectDry() {
  if (panDryLive || !panDry) return;
  outputNode.connect(panDry);
  panDry.connect(lookaheadNode);
  panDryLive = true;
}

function disconnectDry() {
  if (!panDryLive || !panDry) return;
  panDryLive = false;
  try {
    outputNode.disconnect(panDry);
  } catch {
    /* already gone */
  }
  try {
    panDry.disconnect(lookaheadNode);
  } catch {
    /* already gone */
  }
}

function connectWet() {
  if (panWetLive || !panGain) return;
  outputNode.connect(panGain);
  // The wet path ends on its own limiter: the balance can raise a sample.
  const last = panLimiter || lookaheadNode;
  if (panNode) {
    panGain.connect(panNode);
    panNode.connect(last);
  } else {
    // No StereoPannerNode in this engine: mono still works, balance cannot.
    panGain.connect(last);
  }
  if (panLimiter) panLimiter.connect(lookaheadNode);
  panWetLive = true;
}

function disconnectWet() {
  if (!panWetLive || !panGain) return;
  panWetLive = false;
  try {
    outputNode.disconnect(panGain);
  } catch {
    /* already gone */
  }
  try {
    panGain.disconnect();
  } catch {
    /* already gone */
  }
  if (panNode) {
    try {
      panNode.disconnect();
    } catch {
      /* already gone */
    }
  }
  if (panLimiter) {
    try {
      panLimiter.disconnect(lookaheadNode);
    } catch {
      /* already gone */
    }
  }
}

// channelCount is not automatable, so it is only ever changed while the wet
// path is silent. `max` when mono is off keeps a mono source mono (the panner
// then uses its mono law) instead of up-mixing it and doubling it at a hard
// pan; `explicit` 1 is the spec's down-mix (0.5·(L+R)).
function setMonoChannel(on) {
  on = !!on;
  if (!panGain || panMonoSet === on) return;
  try {
    if (on) {
      panGain.channelCount = 1;
      panGain.channelCountMode = "explicit";
    } else {
      panGain.channelCount = 2;
      panGain.channelCountMode = "max";
    }
    panMonoSet = on;
  } catch {
    /* an engine that refused the count keeps the previous one */
  }
}

// The enter fade is over: the wet path carries the sound, the dry branch is
// already inaudible. Drop it.
function finishPanStage(token) {
  if (token !== panSerial || !panStageOn || !panDry) return;
  const t = ctx ? ctx.currentTime : 0;
  panDry.gain.cancelScheduledValues(t);
  setAt(panDry.gain, 0, t);
  disconnectDry();
}

// The leave fade is over: the dry branch carries the sound, the wet path is
// silent. Put the bypass back and let both stage nodes go.
function finishPanLeave(token) {
  if (token !== panSerial) return;
  const t = ctx ? ctx.currentTime : 0;
  if (panGain) {
    panGain.gain.cancelScheduledValues(t);
    setAt(panGain.gain, 0, t);
  }
  disconnectWet();
  if (panDry) {
    panDry.gain.cancelScheduledValues(t);
    setAt(panDry.gain, 1, t);
  }
  connectDirect();
  disconnectDry();
}

function enterPanStage(snap) {
  const t = ctx.currentTime;
  const token = ++panSerial;
  const wasDry = panDryLive;
  const wasWet = panWetLive;

  // The channel count is only touchable while the wet path is silent: a fresh
  // connection (gain 0), a snapped rebuild (muted in the same task), or the
  // dance in rewireMono. A fade being reversed keeps its count until then.
  if (!wasWet) setMonoChannel(fx.mono);
  if (panNode) {
    panNode.pan.cancelScheduledValues(t);
    setAt(panNode.pan, clampBalance(fx.balance), t);
  }
  disconnectDirect();
  if (!wasDry) {
    // The dry branch joins at unity: it is exactly the sound already playing.
    panDry.gain.cancelScheduledValues(t);
    setAt(panDry.gain, 1, t);
    connectDry();
  }
  if (!wasWet) {
    // The wet branch joins silent, its pan already in place.
    panGain.gain.cancelScheduledValues(t);
    setAt(panGain.gain, 0, t);
    connectWet();
  }
  panStageOn = true;

  if (snap) {
    panDry.gain.cancelScheduledValues(t);
    setAt(panDry.gain, 0, t);
    panGain.gain.cancelScheduledValues(t);
    setAt(panGain.gain, 0, t);
    setMonoChannel(fx.mono);
    setAt(panGain.gain, 1, t);
    finishPanStage(token);
    return;
  }
  if (wasWet && panMonoSet !== !!fx.mono) {
    // Reversing a leave fade while the mono switch moved too: the
    // channel-count dance owns the transition (it overwrites these ramps and
    // takes a fresh token).
    rewireMono();
    return;
  }
  rampPan(panDry.gain, 0, t);
  rampPan(panGain.gain, 1, t);
  afterPanFade(token, finishPanStage);
}

function leavePanStage(snap) {
  const t = ctx.currentTime;
  const token = ++panSerial;
  if (!panWetLive) {
    // Nothing is going through the stage; just restore the bypass.
    panStageOn = false;
    connectDirect();
    disconnectDry();
    return;
  }
  disconnectDirect();
  if (!panDryLive) {
    panDry.gain.cancelScheduledValues(t);
    setAt(panDry.gain, 0, t);
    connectDry();
  }
  panStageOn = false;

  if (snap) {
    panGain.gain.cancelScheduledValues(t);
    setAt(panGain.gain, 0, t);
    panDry.gain.cancelScheduledValues(t);
    setAt(panDry.gain, 1, t);
    finishPanLeave(token);
    return;
  }
  rampPan(panGain.gain, 0, t);
  rampPan(panDry.gain, 1, t);
  afterPanFade(token, finishPanLeave);
}

// Mono was toggled while the stage is live: leave through the dry branch,
// change the channel count while the wet one is silent, come back. The sound
// keeps playing the dry branch throughout if a timer is ever throttled.
function rewireMono() {
  const token = ++panSerial;
  const t = ctx.currentTime;
  if (!panWetLive) {
    setMonoChannel(fx.mono);
    return;
  }
  disconnectDirect();
  if (!panDryLive) {
    panDry.gain.cancelScheduledValues(t);
    setAt(panDry.gain, 0, t);
    connectDry();
  }
  rampPan(panGain.gain, 0, t);
  rampPan(panDry.gain, 1, t);
  afterPanFade(token, () => {
    if (token !== panSerial || !ctx || !panStageOn) return;
    setMonoChannel(fx.mono);
    const t2 = ctx.currentTime;
    rampPan(panDry.gain, 0, t2);
    rampPan(panGain.gain, 1, t2);
    afterPanFade(token, finishPanStage);
  });
}

/**
 * Apply the persisted mono/balance setting to the live graph. Safe before the
 * graph exists (it no-ops). `snap` is for a graph that is being built — nothing
 * has flowed through it yet, so the stage can be wired without a crossfade.
 */
function applyPan(snap = false) {
  if (!ctx || !panGain) return;
  const t = ctx.currentTime;
  const want = fx.mono || Math.abs(fx.balance) > CENTRE_EPS;
  if (panNode) {
    if (snap) setParam(panNode.pan, clampBalance(fx.balance), t);
    else rampPan(panNode.pan, clampBalance(fx.balance), t, 0.012);
  }
  if (snap) {
    if (want) {
      if (!panStageOn) enterPanStage(true);
      else setMonoChannel(fx.mono);
    } else if (panStageOn) {
      leavePanStage(true);
    } else {
      disconnectDry();
      disconnectWet();
      connectDirect();
    }
    return;
  }
  if (want) {
    if (!panStageOn) enterPanStage(false);
    else if (panMonoSet !== !!fx.mono) rewireMono();
  } else if (panStageOn) {
    leavePanStage(false);
  }
}

// Push a source's normalization gain onto its live node. `snap` sets it
// instantly; a ramp smooths it over ~0.2 s.
//
//  - HANDOVER (snap=true): the incoming source is still buffering — silent — so
//    the value is in place before its first audible sample. This is the whole
//    fix for the "normalization bleeds onto the seam" bug: a ramp would carry the
//    PREVIOUS track's gain into the first ~200 ms of the new one (very audible
//    when the next track plays instantly from the prefetch cache).
//  - MID-TRACK (snap=false): a level change or a late gain backfill on the
//    track that's already audible — ramp so it doesn't click.
function applyNorm(el, snap) {
  const strip = strips.get(el);
  if (!ctx || !strip) return;
  const t = ctx.currentTime;
  const g = normLinearFor(strip.gainDb);
  strip.norm.gain.cancelScheduledValues(t);
  if (snap) strip.norm.gain.setValueAtTime(g, t);
  else strip.norm.gain.setTargetAtTime(g, t, 0.05);
}

// Remember a source's ReplayGain even when it isn't wired yet, so the value is
// already right the moment the graph is built under it.
const pendingGain = new WeakMap();

// Set a specific element's ReplayGain (dB, or null/undefined when unknown).
export function setElementGain(el, db, snap = true) {
  if (!el) return;
  const n = typeof db === "number" ? db : parseFloat(db);
  const v = Number.isFinite(n) ? n : null;
  const strip = strips.get(el);
  if (strip) {
    strip.gainDb = v;
    applyNorm(el, snap);
  } else {
    pendingGain.set(el, v);
    // Played direct: the gain is part of the element's volume.
    if (vols.has(el)) applyVol(el);
  }
}

// Called by the player with the ACTIVE track's ReplayGain. `snap` defaults to
// true: the normal caller is a track HANDOVER, where the value must land
// instantly on the still-silent incoming source. The player passes snap=false
// only for a late gain backfill on the currently audible track, where a ramp
// avoids a click.
export function setTrackGain(db, snap = true) {
  setElementGain(currentEl, db, snap);
}

// -- crossfade -------------------------------------------------------------
// The fade gain is a plain 0..1 envelope multiplied onto a source AFTER its
// normalization, so a fade is the same shape whatever the two tracks' levels
// are. Equal-power (cos/sin) rather than linear: two uncorrelated signals sum
// in POWER, so a linear pair dips ~3 dB in the middle — audible as a hole right
// where the two tracks meet.
const FADE_STEPS = 48;
function equalPowerCurve(from, to) {
  const c = new Float32Array(FADE_STEPS);
  for (let i = 0; i < FADE_STEPS; i++) {
    const x = i / (FADE_STEPS - 1);
    // Interpolate the ANGLE, so any (from → to) pair rides the same quarter
    // circle and a fade interrupted half way still resumes on the curve.
    const a = (Math.asin(Math.min(1, Math.max(0, from))) * (1 - x)
      + Math.asin(Math.min(1, Math.max(0, to))) * x);
    c[i] = Math.sin(a);
  }
  return c;
}

// Ramp an element's fade gain to `to` over `seconds`. Returns false when the
// element isn't wired (no graph → no crossfade; the caller falls back). On the
// direct path the envelope is the element's volume (see `vols`).
export function fadeElement(el, to, seconds) {
  if (!el) return false;
  const strip = strips.get(el);
  if (!strip && (direct || vols.has(el))) return fadeVol(el, to, seconds);
  if (!ctx || !strip) return false;
  const g = strip.fade.gain;
  // Start from where the envelope IS at the moment the new ramp starts, so an
  // interrupted fade continues from the audible value: not the last value
  // *scheduled* (the end of the ramp being interrupted), and not `g.value`
  // either, which is the last RENDERED quantum's and already behind.
  const t = ctx.currentTime;
  fadeParam(g, clamp01(valueAt(g, t)), clamp01(to), t, seconds);
  return true;
}

/**
 * Where an element's transition gain is right now (0..1): its fade node on
 * the processed path, its volume envelope on the direct path, 1 for an element
 * neither steers (nothing fades it).
 */
export function fadeLevel(el) {
  if (!el) return 1;
  const strip = strips.get(el);
  if (strip && ctx) return clamp01(valueAt(strip.fade.gain, ctx.currentTime));
  const v = vols.get(el);
  if (v) return currentFade(v, performance.now());
  return 1;
}

// An element whose output is being heard (or about to be, this quantum).
// Only such an element's transition gain is held to « never jumps »: a gain
// set on an element that is paused, has no source or has not buffered moves
// nothing anybody hears.
function audible(el) {
  return !!el && !el.paused && !el.ended && el.readyState >= 2;
}

// The ramp setFade turns a jump into when the element is audible: the skip's
// anti-click ramp, long enough to hide the step, too short to hear as a fade.
const GUARD_RAMP = 0.06;

// Resolve once a fade of `seconds` just started on `el` is over — what a skip
// waits for before it swaps the source. NOT on a timer alone: a backgrounded
// page's timers are throttled to as little as once a minute (a WebView behind
// a car radio's "next" button), and a skip that waited on one sat on the old
// track for anything up to that minute. So the wait follows the clock the fade
// itself runs on: a routed element's envelope is on the audio thread, and an
// AudioScheduledSourceNode's `ended` is dispatched from there, throttled by
// nothing; the timer still races it, so a visible page changes nothing. An
// envelope that is not moving (a suspended context: the element is silent
// anyway; a short direct ramp in a hidden page: fadeVol snapped it) is not
// waited for at all.
//
// The audio thread's `ended` is THE signal; the timer is only a net under it
// (a source that could not be built, a context that stopped rendering), set
// past the fade. Racing it at the fade's own length cut the ramp short: with
// the "playback" latency hint the context renders in bursts, so `seconds` of
// wall clock can elapse with only part of the ramp rendered, and whoever was
// waiting (a retiring title, a softened skip) then cut the element at 0.38
// of its level (measured in test/gainramp/run.mjs, a burst of « Suivant »).
//
// `audioClock`: the net then goes by the AUDIO clock — when it fires while the
// context still runs and its `currentTime` has not reached the ramp's end, the
// audio thread is behind (a loaded machine renders late), and it waits for
// what is left of the ramp, at most `FADE_DONE_CAP` more. ONLY for a title
// leaving the air (`Player.svelte#retireElement`): its timer cut it where its
// ramp had got to (CI, 2026-12-14: a title fading out from 0.675 stopped at
// 0.529, one step). Never for a wait a person is behind: a « Suivant » awaits
// this, and on the audio clock a lagging context held the tap until the next
// one replaced it (CI, same day, flowfade: 2 moves for 3 taps). A tap plays
// NOW (rule 1); a late click on an overloaded machine is the lesser harm.
const FADE_DONE_SLACK = 0.25;
const FADE_DONE_CAP = 1.5;
export function fadeDone(el, seconds, { audioClock = false } = {}) {
  if (!el || !(seconds > 0)) return Promise.resolve();
  const strip = strips.get(el);
  if (!strip) {
    if (pageHidden() && seconds <= HIDDEN_SNAP) return Promise.resolve();
    return new Promise((r) => setTimeout(r, seconds * 1000));
  }
  if (!ctx || ctx.state !== "running") return Promise.resolve();
  return new Promise((resolve) => {
    let done = false;
    let node = null;
    let mute = null;
    const finish = () => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      try {
        node && node.disconnect();
        mute && mute.disconnect();
      } catch {
        /* already gone */
      }
      resolve();
    };
    const end = ctx.currentTime + seconds;
    const giveUpAt = Date.now() + (seconds + FADE_DONE_CAP) * 1000;
    const net = () => {
      if (done) return;
      const left = end - ctx.currentTime;
      if (audioClock && ctx.state === "running" && left > 0.003 && Date.now() < giveUpAt) {
        timer = setTimeout(net, (left + FADE_DONE_SLACK) * 1000);
        return;
      }
      finish();
    };
    let timer = setTimeout(net, (seconds + FADE_DONE_SLACK) * 1000);
    try {
      node = ctx.createConstantSource ? ctx.createConstantSource() : ctx.createOscillator();
      // Pulled by the destination (an unconnected source may never be
      // rendered, and then never ends), at a gain of zero.
      mute = ctx.createGain();
      mute.gain.value = 0;
      node.connect(mute);
      mute.connect(ctx.destination);
      node.onended = finish;
      const t = ctx.currentTime;
      node.start(t);
      node.stop(t + seconds);
    } catch {
      /* the timer alone, then */
    }
  });
}

// Put an element's fade gain back to a known value with no ramp — used to arm
// an incoming source at 0 before it starts, and to reset one after a fade was
// cancelled.
//
// It is the ONE instantaneous write to a transition gain, and it never makes
// that gain jump: on an element that is audible, a value other than the one the
// envelope already has is reached over GUARD_RAMP instead (contract: the gain
// is ramping smoothly or settled, never stepped).
export function setFade(el, v) {
  if (!el) return false;
  v = clamp01(v);
  const strip = strips.get(el);
  if (!strip && (direct || vols.has(el))) {
    if (audible(el) && vols.has(el) && Math.abs(currentFade(vols.get(el), performance.now()) - v) > 1e-3)
      return fadeVol(el, v, GUARD_RAMP);
    return setVolFade(el, v);
  }
  if (!ctx || !strip) return false;
  const t = ctx.currentTime;
  if (audible(el) && Math.abs(valueAt(strip.fade.gain, t) - v) > 1e-3) return fadeElement(el, v, GUARD_RAMP);
  setParam(strip.fade.gain, v, t);
  return true;
}

// Whether an element plays THROUGH the graph — and so through its delays (the
// two compressors' lookahead, the analysis lookahead, the context's own output
// latency), which its currentTime knows nothing about. The listen party needs
// this to publish where the host is HEARD, not where its element is.
export function isWired(el) {
  return !!(ctx && el && strips.has(el));
}

// True when a crossfade is actually possible right now: the graph exists and
// both elements are wired through it — or, on the direct path, neither is and
// their volumes carry the fade. One of each (the moment between the path going
// direct and the player handing its routed element over) cannot blend: one
// envelope would run on the audio clock and the other on a timer.
export function canCrossfade(a, b) {
  if (!a || !b) return false;
  if (direct && !strips.has(a) && !strips.has(b)) return true;
  return !!(ctx && strips.has(a) && strips.has(b));
}

/** Whether the player's sound must stay off Web Audio (lib/audio/output.js). */
export function isDirect() {
  return direct;
}

// -- share-sheet preview ----------------------------------------------------
// The preview joins the SAME processing chain (EQ, bass, limiter, analysers) as
// the player through its own strip, so it carries its own ReplayGain — the
// previewed track is usually NOT the one the player has loaded. The preview and
// the player never sound at the same time (opening the preview pauses the
// player), so the two paths never sum.
let previewEl = null;
let previewGainDb = null;

// Route the share-sheet preview element through the shared graph. Volume/mute
// stay on the element itself, mirroring the player. Unlike registerSource this
// ALWAYS wires: the preview must follow the pipeline even when the player is on
// its pure (effects-off) path, and it is a short, deliberate foreground action,
// so forcing the AudioContext is fine. A no-op if Web Audio is unavailable —
// the element then plays raw, still audible.
export function wirePreview(el) {
  if (!el) return;
  // The direct path routes nothing, the preview included: it plays as it is.
  if (direct) {
    releasePreview();
    return;
  }
  if (previewEl === el) {
    resumeAudio();
    return;
  }
  if (!ensureGraph()) return;
  releasePreview(); // drop any earlier preview element's source first
  wireStrip(el, true);
  if (strips.has(el)) {
    previewEl = el;
    // The share sheet learns the previewed track's gain while it is still
    // building the element, so the value is usually already in hand here —
    // snap it on before the preview's first audible sample.
    setElementGain(el, previewGainDb, true);
  }
  resumeAudio();
}

// Detach the current preview element from the graph (its source node can only be
// created once, so it must be disconnected when the element is discarded).
export function releasePreview() {
  if (previewEl) disconnectSource(previewEl);
  previewEl = null;
  previewGainDb = null;
}

export function setPreviewGain(db, snap = true) {
  const n = typeof db === "number" ? db : parseFloat(db);
  previewGainDb = Number.isFinite(n) ? n : null;
  if (previewEl) setElementGain(previewEl, previewGainDb, snap);
}

function disconnectSource(el) {
  const strip = strips.get(el);
  if (!strip) return;
  for (const n of [strip.source, strip.norm, strip.fade]) {
    try {
      n.disconnect();
    } catch {
      /* ignore */
    }
  }
  strips.delete(el);
}

// Called by the store subscriptions whenever an effect setting changes. Applies
// the new params and, if effects just became active while a track is playing,
// wires the current element so they take effect immediately.
function onFxChange() {
  applyEffects();
  if (direct) {
    applyDirectVolumes(); // a normalization level change moves the volumes
    return;
  }
  if (effectsOn() && currentEl) {
    wireAudio(currentEl);
    resumeAudio();
  }
}

// The player registers the active element here on every play / quality switch.
// We only wire it into the graph when the analysers or an effect actually need
// it — otherwise the pure audio path is preserved (see the file header).
export function registerSource(el) {
  currentEl = el;
  if (!el) return;
  if (direct) {
    manage(el);
    return;
  }
  if (analyserWanted || effectsOn()) wireAudio(el);
}

// The element the player last registered: the one the listener is hearing.
// Read by what has to follow the sound itself (the lyric line), not the store.
export function activeSource() {
  return currentEl;
}

// Called by a visualizer view when it mounts: from now on we need the analysers,
// so wire the current element (and future ones) and make sure the context runs.
export function requestAnalyser() {
  analyserWanted = true;
  analysisActive = true;
  if (direct) {
    // Read a copy; route nothing.
    if (ensureGraph()) captureAll();
  } else if (currentEl) wireAudio(currentEl);
  resumeAudio();
}

/**
 * The engine stopped (no view left, or the page hidden). On the processed path
 * this changes nothing — later elements are still routed, so re-opening the
 * player never re-routes one mid-song. On the direct path the copies are let
 * go and the context is suspended: nothing else is reading it.
 */
export function releaseAnalyser() {
  analysisActive = false;
  if (!direct) return;
  dropCaptures();
  maybeSuspend();
}

// A crossfade has to arm the element that ISN'T active yet, so wiring can't wait
// for registerSource. Wiring an idle, silent element costs nothing.
export function wireAudio(el) {
  wireStrip(el, false);
}

// `preview`: the share sheet's element keeps its own volume (it mirrors the
// player's level itself), so its strip joins AFTER the shared volume node.
function wireStrip(el, preview) {
  if (!el || strips.has(el)) return;
  if (direct) {
    // Nothing is routed on the direct path. The caller (a crossfade arming its
    // incoming element) gets the element's volume as its envelope instead.
    manage(el);
    return;
  }
  if (!ensureGraph()) return;
  try {
    // The chain (input→…→destination) is already connected, so the audible path
    // exists the moment the source joins inputNode — a failure here can't mute.
    const source = ctx.createMediaElementSource(el);
    const norm = ctx.createGain();
    const fade = ctx.createGain();
    norm.gain.value = 1;
    fade.gain.value = 1;
    source.connect(norm);
    norm.connect(fade);
    fade.connect(preview ? eqFilters[0] || bassNode : inputNode);
    const gainDb = pendingGain.has(el) ? pendingGain.get(el) : null;
    // An element that was played direct hands its envelope over to the nodes.
    const was = vols.get(el);
    if (was) {
      fade.gain.value = currentFade(was, performance.now());
      vols.delete(el);
      if (!vols.size) stopRampTimer();
    }
    strips.set(el, { source, norm, fade, gainDb, preview });
    // From here the person's level is the shared volume node's, so the
    // element plays at unity. Set AFTER the source is routed: for the moment
    // both apply, the sound dips (volume²) rather than jumps to full.
    if (!preview && el.volume !== 1) el.volume = 1;
    pendingGain.delete(el);
    // Land the gain on the node NOW, snapped: the strip may have been created
    // under an already-playing element (the user just switched an effect on).
    applyNorm(el, true);
  } catch {
    /* keep any graph we already have */
  }
}

// AudioContexts start suspended until a user gesture; call this on play. On the
// direct path a context nobody is reading stays suspended: the player calls this
// on every progress tick, and it must not wake a context just to render silence.
export function resumeAudio() {
  if (!ctx || ctx.state !== "suspended") return;
  if (direct && !analysisActive && !strips.size) return;
  ctx.resume().catch(() => {});
}

export function getAnalysers() {
  return analyserLo && analyserHi ? { lo: analyserLo, hi: analyserHi } : null;
}

export function getContext() {
  return ctx;
}

// --- the equalizer's pre-limiter tap (lib/audio/saturation.js) --------------
//
// WHERE, exactly: after the ten peaking filters, the bass shelf and its
// compressor, and before the safety limiter. A tap after the limiter could not
// tell what the settings did (the limiter has already undone the peak) and a
// tap before the EQ would not see the boosts at all. The visualizer's two
// analysers stay where they are — on `analysisBus`, after the limiter — since
// they read the sound the listener hears.
//
// One AnalyserNode, no output. Per the Web Audio spec an AnalyserNode works
// with its output unconnected (it is still processed, unlike an ordinary node
// whose result nothing pulls); this is the same thing the two visualizer
// analysers already rely on. It never carries audio anywhere: neither the
// limiter nor the destination sees a second copy.
//
// fftSize is SAT_FFT (4096 → 11.7 Hz bins, 85 ms at 48 kHz): fine enough for
// one-octave bands down to 31 Hz, and half the FFT the visualizer's analysers
// pay. The meter takes its POST-limiter peak from analyserLo, whose window is
// larger, and compares the most recent 4096 samples of each — the same 85 ms
// of audio on both sides of the limiter, whichever way the two sizes move.
// The window is also what makes a 25 Hz reading honest: a transient stays in
// it for two readings, so none can fall between them.
//
// maxDecibels 0: this is dBFS. A band pushed past full scale reads as 0 dB
// rather than a wrapped or clamped value, and the time-domain peak (which is
// not clamped by the analyser) is what reports the overload.
function buildSaturationTap() {
  if (satPre || !ctx || !bassComp) return;
  let a = null;
  try {
    a = ctx.createAnalyser();
    a.fftSize = SAT_FFT;
    // No averaging: the meter's window is its own smoothing, and an IIR would
    // hide the very peaks the saturation warning exists to catch.
    a.smoothingTimeConstant = 0;
    a.minDecibels = -100;
    a.maxDecibels = 0;
    bassComp.connect(a);
    satPre = a;
  } catch {
    // Nothing half-connected survives a failed build: an analyser left on the
    // chain would be rendered into for the rest of the context's life.
    try {
      a?.disconnect();
    } catch {
      /* already gone */
    }
    satPre = null;
  }
}

function teardownSaturationTap() {
  if (!satPre) return;
  try {
    bassComp?.disconnect(satPre);
  } catch {
    /* already gone: its context was closed */
  }
  try {
    satPre.disconnect();
  } catch {
    /* already gone */
  }
  satPre = null;
}

/**
 * Ask for the pre-limiter tap (refcounted; pair with releaseSaturationTap).
 * Does NOT build an AudioContext: a settings screen with nothing playing gets
 * no reading until a graph exists, which is the honest answer.
 */
export function requestSaturationTap() {
  satRefs++;
  buildSaturationTap();
}

export function releaseSaturationTap() {
  satRefs = Math.max(0, satRefs - 1);
  if (!satRefs) teardownSaturationTap();
}

/**
 * What lib/audio/saturation.js reads, or null when the sound is not going
 * through the graph. `pre` is the tap above (EQ, bass and their compressor,
 * before the limiter); `post` is the visualizer's fine analyser, after the
 * limiter. Their fftSizes differ (SAT_FFT against FFT_LO), so the meter reads
 * the most recent min(fftSize) samples of each: the same 85 ms of audio on
 * both sides of the limiter. `running` is false while the context is
 * suspended, when both analysers hold their last window and a reading would be
 * a frozen one.
 */
export function getSaturationTap() {
  if (!ctx || !satPre || !analyserLo) return null;
  return {
    pre: satPre,
    post: analyserLo,
    sampleRate: ctx.sampleRate,
    running: ctx.state === "running",
  };
}

// --- the stereo scope tap ---------------------------------------------------
//
// The two analysers above are USELESS for an oscilloscope, and not by a little:
// an AnalyserNode downmixes whatever it is fed to mono before it measures
// anything. The entire point of two traces is that the two channels are NOT the
// same signal — a wide pad, a hard-panned stab, a mono bass under a stereo lead
// — and a summed reading cannot say any of that. So the scope gets its own tap:
// a ChannelSplitter after the output and one analyser per channel, read with
// getFloatTimeDomainData rather than getFloatFrequencyData.
//
// It taps the analysis bus, BEFORE the look-ahead delay, exactly like the spectrum
// analysers: the scope has to be drawing the same instant of audio the rest of
// the engine is reading, or a scene showing both would show them a third of a
// second apart.
//
// REFCOUNTED and built on demand, like everything else in this file. Two more
// analysers copy every render quantum into their ring buffers whether or not
// anybody reads them, and a session that never opens the scope should never pay
// for that. `requestScope` / `releaseScope` are the pair; the engine holds the
// only reference.
let scopeSplitter = null;
let scopeAnL = null;
let scopeAnR = null;
let scopeRefs = 0;
let scopeWant = 4096; // the fftSize asked for, before the graph exists
// The buffers live here rather than in the caller: they have to match the
// analysers' fftSize, which this file owns, and there is exactly one reader.
const scopeOut = { left: null, right: null, size: 0, sampleRate: 48000 };

// An AnalyserNode's time-domain buffer is exactly `fftSize` samples long, and
// fftSize is a power of two in [32, 32768].
const SCOPE_MIN = 1024;
const SCOPE_MAX = 32768;
function scopePow2(n) {
  let v = SCOPE_MIN;
  while (v < n && v < SCOPE_MAX) v *= 2;
  return v;
}

function buildScope() {
  if (scopeAnL || !ensureGraph()) return;
  try {
    // A ChannelSplitter's channelCount is fixed at its output count and its
    // mode at "explicit", so a MONO source is up-mixed rather than leaving
    // output 1 dead: a mono track shows two identical traces, which is what a
    // real scope with both probes on one signal shows — not one trace and a
    // flat line.
    scopeSplitter = ctx.createChannelSplitter(2);
    scopeAnL = ctx.createAnalyser();
    scopeAnR = ctx.createAnalyser();
    for (const a of [scopeAnL, scopeAnR]) {
      a.fftSize = scopeWant;
      // Smoothing is an IIR over successive FFT frames; it does not touch
      // getFloatTimeDomainData at all. Kept at 0 for the same reason as the
      // others: nothing here wants the analyser's own opinion.
      a.smoothingTimeConstant = 0;
    }
    analysisBus.connect(scopeSplitter);
    scopeSplitter.connect(scopeAnL, 0);
    scopeSplitter.connect(scopeAnR, 1);
    allocScope();
  } catch {
    teardownScope();
  }
}

function allocScope() {
  const n = scopeAnL ? scopeAnL.fftSize : 0;
  if (!n) return;
  if (!scopeOut.left || scopeOut.left.length !== n) {
    scopeOut.left = new Float32Array(n);
    scopeOut.right = new Float32Array(n);
  }
  scopeOut.sampleRate = ctx ? ctx.sampleRate : 48000;
}

function teardownScope() {
  // The connection INTO the splitter belongs to `analysisBus`, so the splitter
  // disconnecting itself only drops its own outputs and leaves the bus still
  // feeding it. Opening and closing the scope a few times would then leave a
  // chain of splitters hanging off it, each one still being rendered into.
  // Drop it from the source side first.
  try {
    if (scopeSplitter) analysisBus?.disconnect(scopeSplitter);
  } catch {
    /* already gone */
  }
  for (const n of [scopeSplitter, scopeAnL, scopeAnR]) {
    try {
      n?.disconnect();
    } catch {
      /* ignore */
    }
  }
  scopeSplitter = scopeAnL = scopeAnR = null;
  scopeOut.left = scopeOut.right = null;
  scopeOut.size = 0;
}

/**
 * Turn the per-channel time-domain tap on and ask for at least `samples` of
 * history (rounded up to a power of two). Refcounted — pair every call with
 * `releaseScope`. Raising the window while it is already running is free: an
 * analyser's fftSize can be reassigned in place.
 */
export function requestScope(samples = 4096) {
  scopeRefs++;
  setScopeWindow(samples);
  if (!scopeAnL) buildScope();
  requestAnalyser();
}

export function releaseScope() {
  scopeRefs = Math.max(0, scopeRefs - 1);
  if (!scopeRefs) teardownScope();
}

/** Grow (or shrink) the tap's window. No-op when nothing is tapping. */
export function setScopeWindow(samples) {
  const want = scopePow2(Math.max(SCOPE_MIN, +samples || 0));
  if (want === scopeWant) return;
  scopeWant = want;
  if (!scopeAnL) return;
  try {
    scopeAnL.fftSize = want;
    scopeAnR.fftSize = want;
    allocScope();
  } catch {
    /* an engine that refused the size keeps the one it had */
  }
}

/**
 * The most recent `fftSize` samples of each channel, oldest first.
 *
 * Returns a SHARED object whose arrays are overwritten on every call — read it
 * inside the frame, exactly like the engine's own frame object. Null when
 * nothing is tapping yet (no graph, or the scene is not on screen).
 */
export function readScope() {
  if (!scopeAnL || !scopeAnR || !scopeOut.left) return null;
  scopeAnL.getFloatTimeDomainData(scopeOut.left);
  scopeAnR.getFloatTimeDomainData(scopeOut.right);
  scopeOut.size = scopeOut.left.length;
  return scopeOut;
}

// How far (seconds) the analysers currently run ahead of the speakers.
// --- the rhythm analyser's tap -----------------------------------------------
//
// lib/audio/engine.js runs the analysis in an AudioWorklet (rhythm.worklet.js)
// and hands its node here to be fed. It taps the analysis bus, BEFORE the
// look-ahead delay, like every other reader of the graph — with a look-ahead
// configured it hears the music before the listener does, which is what lets
// the engine deliver each frame exactly when its audio is heard. A node that
// nothing downstream pulls may never be processed, so it gets a silent path to
// the destination, the same trick the old tick worklet used.
let rhythmTap = null; // { node, mute }

export function tapRhythm(node) {
  if (!ctx || !analysisBus || !node) return false;
  untapRhythm();
  try {
    const mute = ctx.createGain();
    mute.gain.value = 0;
    analysisBus.connect(node);
    node.connect(mute);
    mute.connect(ctx.destination);
    rhythmTap = { node, mute };
    return true;
  } catch {
    return false;
  }
}

export function untapRhythm() {
  if (!rhythmTap) return;
  const { node, mute } = rhythmTap;
  rhythmTap = null;
  try {
    analysisBus?.disconnect(node);
  } catch {
    /* already gone */
  }
  try {
    node.disconnect();
    mute.disconnect();
  } catch {
    /* already gone */
  }
}

export function lookaheadSeconds() {
  // On the direct path nothing audible goes through the delay: what the
  // analysis reads is a copy of what the element is already playing.
  if (direct && !strips.size) return 0;
  return lookaheadNode ? lookaheadNode.delayTime.value : 0;
}

function wantedLead() {
  return fx.lookaheadAuto ? autoLead : Math.max(0, Math.min(LOOKAHEAD_MAX, +fx.lookahead || 0)) / 1000;
}

// Changing the delay time on a running DelayNode resamples its buffer, which is
// audible as a pitch slide: see AUTO_RATE for how slowly an automatic change
// moves. Only a real change is scheduled — applyEffects runs on every EQ tweak.
function applyLookahead() {
  if (!ctx || !lookaheadNode) return;
  const want = wantedLead();
  if (scheduledLead != null && Math.abs(want - scheduledLead) < 0.0005) return;
  scheduledLead = want;
  const p = lookaheadNode.delayTime;
  const t = ctx.currentTime;
  const from = p.value;
  holdParam(p, t);
  if (fx.lookaheadAuto) {
    const seconds = Math.abs(want - from) / AUTO_RATE;
    if (seconds < 0.02) p.setValueAtTime(want, t);
    else p.linearRampToValueAtTime(want, t + seconds);
    leadSettlesAt = performance.now() + seconds * 1000;
  } else {
    p.setTargetAtTime(want, t, 0.25);
    leadSettlesAt = performance.now() + 1500;
  }
  forget(p);
}

/**
 * Whether the look-ahead is the engine's to set (the "auto" mode). Never on the
 * direct path: there is no delay in front of the listener to set, and a frame
 * that arrives late there is late whatever the engine asks for.
 */
export function lookaheadIsAuto() {
  return fx.lookaheadAuto && !direct;
}

/** Where the look-ahead is heading (seconds), ramps included. */
export function lookaheadTarget() {
  if (direct && !strips.size) return 0;
  return scheduledLead ?? wantedLead();
}

/** True once the last change of the look-ahead has fully landed. */
export function lookaheadSettled() {
  return performance.now() >= leadSettlesAt;
}

/**
 * The engine's measured need, in seconds. Applied only in "auto" mode, as a
 * slow ramp, and remembered for this device's next graph.
 */
export function setAutoLookahead(seconds) {
  if (direct) return; // measured against a path the listener is not hearing
  const v = Math.max(0, Math.min(AUTO_LOOKAHEAD_MAX / 1000, +seconds || 0));
  autoLead = v;
  try {
    localStorage.setItem(LEARNED_KEY, String(Math.round(v * 10000) / 10));
  } catch {
    /* private mode */
  }
  if (fx.lookaheadAuto) applyLookahead();
}

// --- the direct path ----------------------------------------------------------
//
// See the file header and lib/audio/output.js for why it exists. Everything
// here keeps the player's calls (setElementGain, fadeElement, setFade,
// canCrossfade, registerSource) meaning what they mean on the processed path,
// with the element's volume standing in for the nodes.

// The player's own level (its volume, mute and sleep fade), which every direct
// element's volume is a fraction of.
let baseVolume = 1;
// el -> { fade, ramp }: the fade envelope of an element played direct. `ramp`
// is { from, to, t0, ms } while a fade runs, driven by one shared timer.
const vols = new Map();
let rampTimer = 0;
// A volume ramp is a staircase: 25 ms steps along a 6 s equal-power curve are
// changes of under 1% each, below anything a listener can hear as a step. The
// envelope is computed from the wall clock at each step, so a late step lands
// where the curve IS rather than where it was — and since a backgrounded
// WebView may throttle timers hard, the player also steps it on every
// `timeupdate` (tickVolumes), which the media pipeline fires four times a
// second whatever the page's timers are doing. A fade can come out coarser in
// the background; it can never stall with the incoming track silent.
const RAMP_TICK = 25;
// ...except a ramp shorter than the gap between two `timeupdate`s: in a hidden
// page nothing would step it before it is over, so it would land as a step
// anyway, LATE. The skip's anti-click ramp (60 ms) is that case: hidden, it is
// a snap, and nothing waits for it (fadeDone).
const HIDDEN_SNAP = 0.3;

function pageHidden() {
  return typeof document !== "undefined" && document.visibilityState === "hidden";
}

const clamp01 = (v) => (v > 1 ? 1 : v > 0 ? v : 0);

function angleOf(v) {
  return Math.asin(clamp01(v));
}

// Where an envelope is at `now` (performance.now() ms): the same quarter
// circle equalPowerCurve samples for the audio clock.
function currentFade(v, now) {
  const r = v.ramp;
  if (!r) return v.fade;
  const x = r.ms > 0 ? (now - r.t0) / r.ms : 1;
  if (x >= 1) return r.to;
  if (x <= 0) return r.from;
  return Math.sin(angleOf(r.from) * (1 - x) + angleOf(r.to) * x);
}

// The normalization a direct element can carry: element.volume stops at 1, so
// a gain can only turn a track DOWN. A quiet master stays as quiet as it is,
// which is the honest failure — the alternative (lowering everything else to
// make room) would make the whole player quieter than the device's own volume.
function directNorm(el) {
  return Math.min(1, normLinearFor(pendingGain.has(el) ? pendingGain.get(el) : null));
}

function applyVol(el, now = performance.now()) {
  const v = vols.get(el);
  if (!v) return;
  const g = clamp01(baseVolume * directNorm(el) * currentFade(v, now));
  // Assigning an unchanged volume still fires `volumechange` and costs a trip
  // to the media thread; skip it — mid-ramp. A SETTLED value is written
  // exactly: a tick in a ramp's last thousandth left 0.9999992 behind, the end
  // then read as "unchanged", and the element stayed short of its target for
  // good (a fade out at 5e-5 rather than silence).
  if (el.volume === g) return;
  if (!v.ramp || Math.abs(el.volume - g) > 1e-4) el.volume = g;
}

/**
 * The volume a direct element playing a track of gain `db` gets at full fade:
 * what the Android app is told to start the next track at when it goes on to
 * it by itself (Player.svelte#updateNativeNext).
 */
export function directVolumeFor(db) {
  const n = typeof db === "number" ? db : parseFloat(db);
  return clamp01(baseVolume * Math.min(1, normLinearFor(Number.isFinite(n) ? n : null)));
}

function applyDirectVolumes() {
  const now = performance.now();
  for (const el of vols.keys()) applyVol(el, now);
}

// Take an element's volume in charge (idempotent). It starts at full fade.
function manage(el) {
  if (!el || strips.has(el)) return;
  if (!vols.has(el)) vols.set(el, { fade: 1, ramp: null });
  applyVol(el);
  if (direct && analysisActive) captureElement(el);
}

function stopRampTimer() {
  if (rampTimer) clearInterval(rampTimer);
  rampTimer = 0;
}

function tickRamps() {
  const now = performance.now();
  let live = 0;
  for (const [el, v] of vols) {
    if (!v.ramp) continue;
    if (now - v.ramp.t0 >= v.ramp.ms) {
      v.fade = v.ramp.to;
      v.ramp = null;
    } else live++;
    applyVol(el, now);
  }
  if (!live) stopRampTimer();
}

/** Step the direct elements' fades now (the player calls it on timeupdate). */
export function tickVolumes() {
  if (rampTimer) tickRamps();
}

function fadeVol(el, to, seconds) {
  manage(el);
  const v = vols.get(el);
  if (!v) return false;
  const now = performance.now();
  // From where the envelope audibly IS, so an interrupted fade continues.
  const from = currentFade(v, now);
  const target = clamp01(to);
  if (!(seconds > 0.01) || (seconds <= HIDDEN_SNAP && pageHidden())) {
    v.fade = target;
    v.ramp = null;
  } else {
    v.fade = from;
    v.ramp = { from, to: target, t0: now, ms: seconds * 1000 };
    if (!rampTimer && typeof setInterval === "function") rampTimer = setInterval(tickRamps, RAMP_TICK);
  }
  applyVol(el, now);
  return true;
}

function setVolFade(el, value) {
  manage(el);
  const v = vols.get(el);
  if (!v) return false;
  v.fade = clamp01(value);
  v.ramp = null;
  applyVol(el);
  return true;
}

/**
 * The player's level, for the elements it names (the playing one, and the
 * outgoing one of a crossfade). A routed element takes it as its volume, as it
 * always has; a direct one takes it times its normalization and its fade.
 */
export function setPlayerVolume(v, elements = []) {
  baseVolume = clamp01(+v || 0);
  // The routed elements' level: the shared node, smoothed (τ 10 ms, settled in
  // ~50 ms) so a slider drag never steps the sound — `element.volume` is
  // applied per buffer, with no ramp.
  // Only a CHANGE is scheduled: the player calls this on every store tick
  // (four a second), and each call would otherwise add an event to the
  // param's timeline.
  if (ctx && volumeNode && volumeLevel !== baseVolume) {
    volumeLevel = baseVolume;
    volumeNode.gain.setTargetAtTime(baseVolume, ctx.currentTime, 0.01);
  }
  for (const el of elements) syncElementVolume(el);
}

/**
 * Give one element the volume it should have for the player's current level:
 * unity when it is routed (the graph's volume node carries the level), its
 * envelope on the direct path, the player's level otherwise. What the player
 * calls on an element it is about to start, instead of copying another
 * element's volume (a routed element's own volume is 1, not the level).
 */
export function syncElementVolume(el) {
  if (!el) return;
  if (vols.has(el)) applyVol(el);
  else if (strips.has(el) && !strips.get(el).preview) {
    if (el.volume !== 1) el.volume = 1;
  } else if (el.volume !== baseVolume) el.volume = baseVolume;
}

// The copies the analysis reads on the direct path: el -> { stream, node,
// trackId, refresh }. HTMLMediaElement.captureStream() tees the element's
// decoded sound into a MediaStream WITHOUT taking it off the speakers (unlike
// createMediaElementSource), and a MediaStreamAudioSourceNode brings it into
// the context — onto the analysis bus only, never toward the destination.
//
// A MediaStreamAudioSourceNode is bound to the track it was built on, and an
// element replaces its tracks whenever its source changes (every track change),
// so the node is rebuilt whenever the live track differs.
const captures = new Map();
// Off for the rest of the session when a copy was measured disturbing the
// playback it copies (timekeeper.js): the animations go quiet, the music stays.
let captureOff = false;

function captureElement(el) {
  if (!el || captureOff || captures.has(el) || !ctx || !analysisBus) return;
  if (typeof el.captureStream !== "function") return; // Firefox reroutes, Safari has none
  let stream;
  try {
    stream = el.captureStream();
  } catch {
    return;
  }
  const cap = { stream, node: null, trackId: null, refresh: null };
  cap.refresh = () => refreshCapture(el, cap);
  try {
    stream.addEventListener("addtrack", cap.refresh);
    stream.addEventListener("removetrack", cap.refresh);
  } catch {
    /* a stream without events: the element's own events below still cover it */
  }
  el.addEventListener("playing", cap.refresh);
  el.addEventListener("loadeddata", cap.refresh);
  captures.set(el, cap);
  cap.refresh();
}

function refreshCapture(el, cap) {
  if (captures.get(el) !== cap || !ctx || !analysisBus) return;
  // The NEWEST live track. Chromium adds a track when the element's source
  // changes and leaves the previous one "live" for good — silent, since nothing
  // feeds it any more. Taking the first live one kept the analysis on that dead
  // track after every change of track: the animations fell flat while the music
  // played on (measured: -Infinity dB on the copy from the first skip on). The
  // older ones are ended, so the stream holds one copy, not one per track.
  let track = null;
  try {
    const live = cap.stream.getAudioTracks().filter((t) => t.readyState === "live");
    track = live.length ? live[live.length - 1] : null;
    for (const t of cap.stream.getAudioTracks())
      if (t !== track) {
        t.stop();
        cap.stream.removeTrack(t);
      }
  } catch {
    track = null;
  }
  const id = track ? track.id : null;
  if (id === cap.trackId && cap.node) return;
  if (cap.node) {
    try {
      cap.node.disconnect();
    } catch {
      /* already gone */
    }
    cap.node = null;
  }
  cap.trackId = id;
  if (!track) return;
  try {
    cap.node = ctx.createMediaStreamSource(new MediaStream([track]));
    cap.node.connect(analysisBus);
  } catch {
    cap.node = null;
  }
}

function dropCapture(el) {
  const cap = captures.get(el);
  if (!cap) return;
  captures.delete(el);
  try {
    cap.stream.removeEventListener("addtrack", cap.refresh);
    cap.stream.removeEventListener("removetrack", cap.refresh);
  } catch {
    /* ignore */
  }
  el.removeEventListener("playing", cap.refresh);
  el.removeEventListener("loadeddata", cap.refresh);
  if (cap.node) {
    try {
      cap.node.disconnect();
    } catch {
      /* ignore */
    }
  }
  // Ending the copy's tracks releases the tee in the element's renderer; the
  // element itself plays on untouched.
  try {
    for (const t of cap.stream.getTracks()) t.stop();
  } catch {
    /* ignore */
  }
}

function dropCaptures() {
  for (const el of [...captures.keys()]) dropCapture(el);
}

function captureAll() {
  if (captureOff) return;
  if (currentEl && !strips.has(currentEl)) manage(currentEl);
  for (const el of vols.keys()) captureElement(el);
}

// Nothing is reading the context and nothing plays through it: let it stop.
function maybeSuspend() {
  if (!ctx || !direct || analysisActive || strips.size) return;
  if (ctx.state === "running") ctx.suspend().catch(() => {});
}

/** Whether the animations are reading a copy of the sound right now. */
export function isCapturing() {
  return captures.size > 0;
}

/**
 * Stop copying the sound for the rest of the session: the timekeeper measured
 * the direct element losing time while a copy was being taken. The animations
 * lose their input; the music is what matters.
 */
export function disableCapture() {
  captureOff = true;
  dropCaptures();
}

/**
 * The player is discarding an element for good (a routed one it replaced to go
 * direct): drop everything the graph holds for it. Once no routed element is
 * left on the direct path, the context is suspended unless the analysis runs.
 */
export function releaseElement(el) {
  if (!el) return;
  disconnectSource(el);
  dropCapture(el);
  vols.delete(el);
  pendingGain.delete(el);
  if (!vols.size) stopRampTimer();
  if (currentEl === el) currentEl = null;
  if (resetWanted && !strips.size) closeContext();
  maybeSuspend();
}

// --- starting again on a fresh context --------------------------------------
//
// A context the timekeeper caught losing audio is not trusted again: whatever
// state it is in (its output stream opened on another device, a render thread
// that fell behind a Bluetooth sink) is exactly what a reconnection cured when
// it was reported. Once no routed element plays through it, it is closed, and
// whatever needs a context next — the animations' copy now, the processed path
// when it is retried — builds a new one against the output as it is now.
let resetWanted = false;
const resetListeners = new Set();

/** Close the context as soon as nothing audible goes through it any more. */
export function requestContextReset() {
  if (!ctx) return;
  resetWanted = true;
  if (!strips.size) closeContext();
}

/** Called after the context was closed and forgotten (the engine starts over). */
export function onContextReset(fn) {
  resetListeners.add(fn);
  return () => resetListeners.delete(fn);
}

function closeContext() {
  resetWanted = false;
  const old = ctx;
  if (!old) return;
  dropCaptures();
  teardownScope();
  untapRhythm();
  ctx = null;
  analyserLo = analyserHi = null;
  inputNode = volumeNode = outputNode = analysisBus = lookaheadNode = null;
  // The mono/balance stage's nodes lived in the context that is closing; the
  // next ensureGraph builds them again and re-applies the persisted setting.
  panGain = panNode = panDry = panLimiter = null;
  panStageOn = false;
  panDirectLive = false;
  panDryLive = false;
  panWetLive = false;
  panMonoSet = false;
  panSerial++; // a pending crossfade cleanup must not touch the new graph
  eqFilters = [];
  bassNode = bassComp = limiterNode = null;
  // Its node lived in the context that is closing; ensureGraph builds it again
  // for whatever still wants it (satRefs is not reset).
  satPre = null;
  scheduledLead = null;
  leadSettlesAt = 0;
  try {
    old.close().catch(() => {});
  } catch {
    /* already closed */
  }
  for (const fn of resetListeners) {
    try {
      fn();
    } catch {
      /* a listener never stops the reset */
    }
  }
  // What was reading the sound goes on reading it, from a fresh context.
  if (analysisActive && ensureGraph()) {
    if (direct) captureAll();
    else if (currentEl) wireAudio(currentEl);
    resumeAudio();
  }
}

/**
 * What the audio path is doing, for diagnostics (window.__nsAudioPath, the
 * browser tests): whether `el` is routed, how many elements the graph routes or
 * steers by volume, whether the animations read a copy, the context's state and
 * the loudest bin the fast analyser sees (dB; -Infinity on silence).
 */
export function pathState(el) {
  let level = null;
  if (analyserHi && ctx && ctx.state === "running") {
    const a = new Float32Array(analyserHi.frequencyBinCount);
    analyserHi.getFloatFrequencyData(a);
    level = -Infinity;
    for (let i = 0; i < a.length; i++) if (a[i] > level) level = a[i];
  }
  return {
    direct,
    wired: isWired(el),
    routed: strips.size,
    steered: vols.size,
    capturing: captures.size,
    // Per copy: is it the playing element's, and which tracks its stream holds
    // (one live one when it is healthy).
    copies: [...captures].map(([e, c]) => ({
      current: e === currentEl,
      node: !!c.node,
      tracks: c.stream.getAudioTracks().map((t) => t.readyState),
    })),
    captureOff,
    context: ctx ? ctx.state : null,
    serial: ctxSerial,
    analysis: analysisActive,
    // The equalizer's meter tap (lib/audio/saturation.js): absent until a
    // meter asks for it, and never a second path for the sound.
    saturation: satPre ? { fft: satPre.fftSize, refs: satRefs } : null,
    // The audible-output stage (lib/audio/pan.js). `stage` is the steady state;
    // `nodes` counts what is BETWEEN outputNode and the look-ahead (0 = the
    // bypass), and `channelCount` is 1 exactly while mono is engaged.
    pan: {
      mono: !!fx.mono,
      balance: fx.balance,
      stage: panStageOn,
      nodes: (panWetLive ? (panNode ? 2 : 1) + (panLimiter ? 1 : 0) : 0) + (panDryLive ? 1 : 0),
      // The last node of the wet path is a limiter (the balance can raise a sample).
      limiter: !!(panWetLive && panLimiter),
      channelCount: panStageOn && panGain ? panGain.channelCount : null,
    },
    level,
  };
}

function setDirect(v) {
  v = !!v;
  if (v === direct) return;
  direct = v;
  if (direct) {
    // Routed elements keep their strips (they are audible through them) until
    // the player replaces them; the element it registers from now on is taken
    // in charge here. The copies start if the engine is running.
    if (currentEl && !strips.has(currentEl)) manage(currentEl);
    if (analysisActive && ensureGraph()) captureAll();
    maybeSuspend();
  } else {
    // Back to the processed path: the copies go (the engine reads the graph's
    // own output again), and the current element is routed as before whenever
    // something wants it. Direct elements keep their volume envelopes until
    // they are routed, so a fade in flight still lands.
    dropCaptures();
    if (currentEl && (analyserWanted || effectsOn())) wireAudio(currentEl);
    resumeAudio();
  }
}

// Drive the graph from the effect stores. Each subscribe fires immediately with
// the current (persisted) value, so `fx` is seeded on load; later changes ramp
// the live nodes and wire audio in if an effect was just switched on.
eqEnabled.subscribe((v) => {
  fx.eq = !!v;
  onFxChange();
});
eqBands.subscribe((v) => {
  fx.bands = Array.isArray(v) && v.length === 10 ? v.map((x) => +x || 0) : new Array(10).fill(0);
  onFxChange();
});
bassBoost.subscribe((v) => {
  fx.bass = Math.max(0, Math.min(1, +v || 0));
  onFxChange();
});
normalization.subscribe((v) => {
  fx.norm = v in NORM_OFFSET ? v : "off";
  onFxChange();
});
crossfadeEnabled.subscribe((v) => {
  fx.crossfade = !!v;
  onFxChange();
});
// The mono fold and the balance (lib/audio/pan.js) live on this graph only, so
// turning one on routes the element exactly like an effect does; once wired,
// `applyPan` ramps the panner and crosses a dry/wet fade into the stage.
// Only the transition INTO the stage runs the general effect pass: the balance
// slider fires on every pointer event, and re-running the ten EQ filters, the
// look-ahead and every source's normalization for each of them would be work
// nobody hears.
panSettings.subscribe((p) => {
  const mono = !!(p && p.mono);
  const balance = clampBalance(p && p.balance);
  const wasOn = fx.mono || Math.abs(fx.balance) > CENTRE_EPS;
  fx.mono = mono;
  fx.balance = balance;
  const isOn = mono || Math.abs(balance) > CENTRE_EPS;
  if (isOn && !wasOn) onFxChange();
  applyPan();
});
vizLookahead.subscribe((v) => {
  fx.lookahead = Math.max(0, Math.min(LOOKAHEAD_MAX, +v || 0));
  applyLookahead();
});
vizLookaheadMode.subscribe((v) => {
  fx.lookaheadAuto = v !== "manual";
  applyLookahead();
});
directOutput.subscribe(setDirect);

// Exposed for the settings UI: the fixed EQ centre frequencies, so the sliders
// can label themselves without hard-coding the list twice.
export { EQ_FREQS, EQ_MIN_DB, EQ_MAX_DB, FFT_LO, FFT_HI };
