// The loudness model, ONE definition for every player in the web app: the main
// graph (`graph.js`), the public playlist page (`routes/SharedPlaylist.svelte`)
// and — copied by value into its inline script, pinned by
// `tests/test_track_share.py` — the server-rendered public track page
// (`neezer/webui/trackshare.py`).
//
// IMPORTANT: Deezer's GAIN (`Track.gain`) is the track's *loudness*, NOT the
// gain to apply. The ReplayGain adjustment that normalizes it to Deezer's
// reference is -(GAIN + 18.4) — the exact transform deemix uses for its
// ReplayGain tags. null when unknown → that track isn't normalized (we never
// invent a gain).
//
// Normalization is STATIC: one fixed gain for the whole track, nothing moving
// during playback. The level shifts the target loudness:
//   low ≈ -16 LUFS · low-medium ≈ -14.5 · medium ≈ -13 · medium-high ≈ -11.5 ·
//   high ≈ -10 LUFS (Spotify « Fort », -11).
// The ReplayGain adjustment turns LOUD tracks down and quiet ones up from an
// already-low peak, so a hotter target does not push peaks toward clipping,
// and the brick-wall limiter at the end of the chain catches what slips.
export const RG_REFERENCE = 18.4; // Deezer's reference loudness offset (dB)
export const NORM_OFFSET = { off: 0, low: 2, "low-medium": 3.5, medium: 5, "medium-high": 6.5, high: 8 }; // dB
export const GAIN_MIN_DB = -24;
export const GAIN_MAX_DB = 12;
// The four levels every version knows (the public pages' menu, the stored
// `fx.normalize`, the party's `norm`).
export const NORM_LEVELS = ["off", "low", "medium", "high"];
// The slider's five notches, quiet to loud: always one in the middle. « Off » is
// not a notch, it is the switch beside it.
export const NORM_NOTCHES = ["low", "low-medium", "medium", "medium-high", "high"];
// An in-between is stored and sent as its LOWER NEIGHBOUR plus a step
// (`fx.normalizeStep`, the party's `normStep`): a client that does not know the
// in-betweens reads the neighbour, 1.5 dB away, and never « off ».
const NEIGHBOUR = { "low-medium": "low", "medium-high": "medium" };

/** `{ level, step }` as stored and sent, for an effective level. */
export function splitNorm(level) {
  if (level in NEIGHBOUR) return { level: NEIGHBOUR[level], step: level };
  return { level: NORM_LEVELS.includes(level) ? level : "off", step: "" };
}

/** The effective level behind a stored/sent pair. A step counts only beside its
 *  own neighbour, so a level written by an older client overrides a stale one. */
export function joinNorm(level, step) {
  if (NEIGHBOUR[step] && NEIGHBOUR[step] === level) return step;
  return NORM_LEVELS.includes(level) ? level : "off";
}

export const dbToGain = (db) => Math.pow(10, db / 20);

/** The static gain (dB) for a track of loudness `gainDb` at `level`; 0 when the
 *  level is off or the loudness unknown. */
export function normalizationDb(gainDb, level) {
  if (!level || level === "off" || gainDb == null || !Number.isFinite(Number(gainDb))) return 0;
  const replayGain = -(Number(gainDb) + RG_REFERENCE);
  return Math.max(GAIN_MIN_DB, Math.min(GAIN_MAX_DB, replayGain + (NORM_OFFSET[level] || 0)));
}

/** The same, as the linear factor a GainNode holds. */
export function normalizationGain(gainDb, level) {
  return dbToGain(normalizationDb(gainDb, level));
}

/**
 * The safety limiter's settings, the same in the native engine
 * (`nz-audio/src/dynamics.rs`, held by `test/vectors/sound.json`).
 *
 * Its threshold is FULL SCALE, not a hair under it. At -0.5 dB it cut every
 * master that touches 0 dBFS, which is what a finished master does, and the
 * node's automatic make-up (0.285 dB at 20:1) then raised everything else: with
 * no effect that changes a level, a -8 LUFS master came out with -40 dB of
 * distortion and 0.5 dB of « reduction ». At 0 dB the curve is the identity up
 * to full scale and the make-up is exactly 1: the same master comes out with
 * -152 dB, a float's rounding. What passes full scale is what WE raised.
 */
export const LIMITER = { threshold: 0, knee: 0, ratio: 20, attack: 0.002, release: 0.06 };

/** The limiter every chain ends on: transparent up to full scale. */
export function makeLimiter(c) {
  const l = c.createDynamicsCompressor();
  for (const k in LIMITER) l[k].value = LIMITER[k];
  return l;
}

// The tone, the same bank on both sides (`nz-audio/src/tone.rs`): ten peaking
// bands, then the bass lift's shelf.
export const EQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
export const EQ_Q = 1.1;
export const EQ_MIN_DB = -16;
export const EQ_MAX_DB = 16;
export const BASS_HZ = 120;
export const BASS_MAX_DB = 12;

/** The compressor behind the bass lift, for a lift of 0..1: the more lift, the
 *  lower its threshold and the higher its ratio. Out of the path at none. */
export function bassComp(amount) {
  const a = Math.max(0, Math.min(1, +amount || 0));
  return { threshold: -6 - a * 14, knee: 30, ratio: 2 + a * 4, attack: 0.012, release: 0.22 };
}

// The « Gain » bar: a preamplifier, as foobar2000's and VLC's (−20..+20 dB, 0 at
// rest). 0 dB is nothing at all.
export const PREAMP_MIN_DB = -20;
export const PREAMP_MAX_DB = 20;
export const PREAMP_STEP_DB = 0.5;
export const clampPreamp = (v) =>
  Number.isFinite(+v) ? Math.max(PREAMP_MIN_DB, Math.min(PREAMP_MAX_DB, Math.round(+v / PREAMP_STEP_DB) * PREAMP_STEP_DB)) : 0;

/** Whether these settings can raise a sample past full scale: only then is the
 *  limiter in the path (`Master::wants_limiter` in the native engine). */
export function canExceed({ eq, bands, bass, norm, gain, crossfade, mono, balance }) {
  return (
    (!!eq && bands.some((g) => g !== 0)) ||
    bass > 0.001 ||
    (!!norm && norm !== "off") ||
    gain > 0 ||
    !!crossfade ||
    !!mono ||
    Math.abs(balance) >= 0.005
  );
}
