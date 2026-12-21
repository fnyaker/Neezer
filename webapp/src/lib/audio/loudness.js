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
//   low ≈ -16 LUFS · medium ≈ -13 LUFS · high ≈ -10 LUFS (Spotify « Fort », -11).
// The ReplayGain adjustment turns LOUD tracks down and quiet ones up from an
// already-low peak, so a hotter target does not push peaks toward clipping,
// and the brick-wall limiter at the end of the chain catches what slips.
export const RG_REFERENCE = 18.4; // Deezer's reference loudness offset (dB)
export const NORM_OFFSET = { off: 0, low: 2, medium: 5, high: 8 }; // dB
export const GAIN_MIN_DB = -24;
export const GAIN_MAX_DB = 12;
export const NORM_LEVELS = ["off", "low", "medium", "high"];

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

/** The brick-wall safety limiter every chain ends on: threshold just below
 *  0 dBFS, high ratio, fast attack — transparent below its threshold. */
export function makeLimiter(c) {
  const l = c.createDynamicsCompressor();
  l.threshold.value = -0.5;
  l.knee.value = 0;
  l.ratio.value = 20;
  l.attack.value = 0.002;
  l.release.value = 0.06;
  return l;
}
