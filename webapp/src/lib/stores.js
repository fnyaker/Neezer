import { tellShell } from "./swipe.js";
import { writable, derived, get } from "svelte/store";
import { logInfo, flushLog } from "./log.js";
import { REMOTE } from "./remote/mode.js";
import { scopedKey, activeOwner, onOwnerChange, onAccountSuspend, onSessionEnd } from "./account.js";
import { trackKey, migrateKey } from "./trackkey.js";
import { clampPreamp, joinNorm, splitNorm } from "./audio/loudness.js";

// -- auth -------------------------------------------------------------------

export const user = writable(null);
export const authChecked = writable(false);

// Only the admin owns the Deezer account: its playlists, favorites, Flow,
// recommendations and listen telemetry. Everyone else is a guest — Deezer is
// just a content source, their favorites are private/local. The UI hides the
// owner-only bits accordingly (the backend enforces it regardless).
export const isAdmin = derived(user, ($u) => !!($u && $u.admin));

// -- small persistence helper ----------------------------------------------

// Every persisted store, by key — what a remote control mirrors (the player's
// device settings, see lib/remote/settings.js) is looked up here.
export const persistedStores = new Map();

// While this page drives another of the account's players (lib/remote/driving.js)
// the settings on screen are THAT player's: nothing of them is written here, and
// this device's own come back when it stops.
let lentSettings = null; // Map key -> this device's own value
export function lendSettings(keys) {
  lentSettings = new Map();
  for (const k of keys) if (persistedStores.has(k)) lentSettings.set(k, get(persistedStores.get(k)));
}
export function takeBackSettings() {
  const own = lentSettings;
  if (!own) return;
  for (const [k, v] of own) persistedStores.get(k).set(v);
  lentSettings = null;
}

function persisted(key, initial, personal = false) {
  // A remote control keeps its own copy of every setting, apart from this
  // device's: what it shows (and writes) is the controlled player's, mirrored
  // in, and driving somebody else's player must never rewrite your own.
  const deviceKey = REMOTE ? "remote:" + key : key;
  const keyNow = () => (personal ? scopedKey(key) || (REMOTE ? deviceKey : null) : deviceKey);
  let start = initial;
  const first = keyNow();
  if (first) {
    try {
      const raw = localStorage.getItem(first);
      if (raw !== null) start = JSON.parse(raw);
    } catch {
      /* ignore */
    }
  }
  const store = writable(start);
  store.subscribe((v) => {
    if (lentSettings && lentSettings.has(key)) return;
    const storageKey = keyNow();
    if (!storageKey) return;
    try {
      localStorage.setItem(storageKey, JSON.stringify(v));
    } catch {
      /* ignore */
    }
  });
  persistedStores.set(key, store);
  return store;
}

// -- UI panels --------------------------------------------------------------

export const nowPlayingOpen = persisted("ui.nowPlaying", false);
// The player docked beside the page on a wide window (lib/dock.js): folded or
// not, and its width (« one », « half », « wide »; « auto » until one is chosen).
export const dockOpen = persisted("ui.dock", true);
export const dockStep = persisted("ui.dockStep", "auto");
// The end of every progress bar: the title's length, or what is left of it.
export const timeLeft = persisted("ui.timeLeft", false);
export const sidebarOpen = writable(false); // mobile drawer
export const immersiveOpen = writable(false); // full-screen now-playing view
// The full-screen player is COVERING the screen: true from its `introend` to
// its `outrostart` (transitions.md M12). The app's ground hides on THIS, not on
// `immersiveOpen`, so the page keeps its own ground under the still-sliding
// player instead of blanking beneath it (P3). Event-driven, never a timer.
export const immersiveShown = writable(false);
// Seek request (seconds) consumed by the <audio> owner (Player.svelte), so any
// view can drive the transport without holding the element.
export const seekTo = writable(null);

// How far the current track is buffered ahead (seconds), published by the audio
// owner so every seek bar can paint the loaded region. Seeking past it means a
// re-buffer (a brief pause), so showing it makes that behaviour legible.
export const buffered = writable(0);

// What the player is actually DOING when it isn't cleanly playing — so the UI
// can say why "it isn't playing even though I pressed play" instead of showing
// a lying pause icon over silence. Driven solely by Player.svelte.
//   idle            — playing normally (or nothing loaded): show nothing
//   loading         — a new track's source is being attached
//   buffering       — the element ran out of data mid-play (waiting/stalled)
//   archiving       — server is fetching/transcoding this track for the 1st time
//   waiting-network — offline; holding the track, will resume on reconnect
//   recovering      — a stall/error is being retried (carries attempt/max)
//   error           — the track could not be played at all
export const playbackStatus = writable({ state: "idle", since: 0, attempt: 0, max: 0 });
export function setPlaybackStatus(state, extra = {}) {
  playbackStatus.update((s) =>
    s.state === state && s.attempt === (extra.attempt || 0)
      ? s
      : { state, since: Date.now(), attempt: extra.attempt || 0, max: extra.max || 0 }
  );
}

// The last title this player gave up on, and why (the sentence its toast said).
// Only a device in front of the player sees that toast: a remote control is
// told through the state the player publishes (lib/remote/host.js), or a tap
// on a title that cannot play there seemed to do nothing at all.
export const playbackFault = writable({ n: 0, text: "", at: 0 });
export function notePlaybackFault(text) {
  playbackFault.update((f) => ({ n: f.n + 1, text: String(text || ""), at: Date.now() }));
}

// « Inverser le glissement des titres »: off, the finger drags the titles (left
// is the next one). One option for every surface of this device (lib/swipe.js);
// the car mode of the Android shell is told of it.
export const swipeInverted = persisted("player.swipeInverted", false);
swipeInverted.subscribe(tellShell);

// Web-player streaming quality (FLAC | MP3_320 | MP3_128).
export const quality = persisted("player.quality", "FLAC");

// -- audio effects (opt-in DSP chain) ---------------------------------------
// All three default OFF: when nothing is engaged the player keeps a PURE audio
// path (no Web Audio graph), which is what preserves reliable background
// playback on mobile. Enabling any effect routes audio through the processor.
//
// Ten-band graphic EQ. Frequencies are fixed (see audio/graph.js EQ_FREQS);
// each entry is a gain in dB in [-12, +12], 0 = flat.
export const eqEnabled = persisted("fx.eq.enabled", false);
export const eqBands = persisted("fx.eq.bands", [0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
// Bass enhancement, 0..1 (a low-shelf lift). A brick-wall limiter always sits
// at the end of the chain so a heavy lift can't clip/saturate the output.
export const bassBoost = persisted("fx.bass", 0);
// The « Gain » bar under the equalizer, in dB (0: nothing), and « Gain
// automatique »: the forecast (lib/audio/forecast.js) then holds the gain and the
// bar's own value waits.
export const fxGain = persisted("fx.gain", 0);
export const fxGainAuto = persisted("fx.gainAuto", false);
// Volume normalization level (lib/audio/loudness.js): "off" or one of the five
// notches of the slider. One effective value over two stored ones: the level
// every version knows, and the in-between's step beside it (`splitNorm`).
const normLevel = persisted("fx.normalize", "off");
const normStep = persisted("fx.normalizeStep", "");
const normEffective = derived([normLevel, normStep], ([$l, $s]) => joinNorm($l, $s));
export const normalization = {
  subscribe: normEffective.subscribe,
  set(v) {
    const { level, step } = splitNorm(v);
    // A step only counts beside its own neighbour, so with the step written
    // first an in-between never passes through another audible level.
    if (step) normStep.set(step);
    normLevel.set(level);
    if (!step) normStep.set("");
  },
  update(fn) {
    normalization.set(fn(get(normEffective)));
  },
};
// The notch the switch comes back to.
export const lastNormalization = persisted("fx.normalizeLast", "medium");
normalization.subscribe((v) => {
  if (v !== "off") lastNormalization.set(v);
});

// -- where the sound goes (lib/audio/output.js) ------------------------------
// "auto" | "direct" | "graph". DIRECT keeps the <audio> element on the
// browser's own media output and never routes it through Web Audio; GRAPH
// routes it through the processor whenever something asks for it (the
// animations, an effect, the crossfade); AUTO is GRAPH, and DIRECT only while
// the processed path is measured losing audio on the current output.
export const audioOutput = persisted("audio.output", "auto");
// The faults measured on the processed path (lib/audio/timekeeper.js), by
// route key: { at, conn, why, ratio, backoff, retryAt, probing, good, count }.
// One connection of one output each; lib/audio/output.js owns the rules.
export const glitchRoutes = persisted("audio.glitchRoutes", {});
// The Android app plays through its own player (Media3, NativeAudio.kt)
// instead of the WebView's media pipeline (lib/audio/nativeplayer.js), where
// the app offers it. null: the app decides — on wherever its player carries
// the EQ, the bass lift and the animations too (bridge version 6); true /
// false: the person's own choice. The old switch ("audio.native", off by
// default) carries over only when it was turned ON: "off" was nobody's choice.
// Read once, then the old key goes: the new one holds the answer from then on.
export const nativePlayer = persisted("audio.native.choice", null);
try {
  if (!REMOTE && localStorage.getItem("audio.native") !== null) {
    if (localStorage.getItem("audio.native") === "true" && get(nativePlayer) === null) nativePlayer.set(true);
    localStorage.removeItem("audio.native");
  }
} catch {
  /* ignore */
}
// The app's player itself failed on this device (a decoder, the audio output
// it opens: NativeAudio.kt), so the page's plays instead: { at, app, why }.
// Held for a day and for this version of the app (nativeplayer.js#faultHolds).
export const nativeFault = persisted("audio.native.fault", null);

// -- crossfade between tracks ------------------------------------------------
// Off by default: crossfading needs the Web Audio graph, and the default (pure
// element playback) is what keeps a backgrounded tab from ever being silenced
// by a suspended AudioContext. Switching it on is an explicit choice, exactly
// like switching on an effect.
export const crossfadeEnabled = persisted("fade.enabled", false);
// Overlap length in seconds. 0 means "no overlap", which is still useful with
// silence trimming on: the next track simply starts where the audio does.
export const crossfadeSeconds = persisted("fade.seconds", 6);
// Also fade when the user skips by hand, not only at the natural end of a
// track. A skip is a deliberate act, so this is a taste setting.
export const crossfadeOnSkip = persisted("fade.onSkip", true);
// How long the two tracks overlap on a manual next / previous. Shorter than the
// end-of-track fade on purpose: the listener asked for the change, so it should
// land quickly. 0 keeps the old behaviour (a 60 ms ramp, no overlap).
export const crossfadeSkipSeconds = persisted("fade.skipSeconds", 1.5);
// « Lire » of a playlist goes on where it was left (lib/resume.js). Off, the
// place is still kept: switched back on, it is there.
export const resumePlaylists = persisted("play.resumePlaylists", true);
// Trim the silence at both ends of a file so the fade meets real audio. The
// threshold is what counts as silence, in dBFS.
export const trimSilence = persisted("fade.trim", true);
export const trimThresholdDb = persisted("fade.trimDb", -45);

// -- animations / visualizer -------------------------------------------------
// Eco mode: NO animation anywhere in the app. Not a smaller one, not a slower
// one — none. It is a per-device switch (a phone on 8% battery, a laptop on a
// train) that sits above every other animation setting without destroying it,
// so turning it off again restores exactly the setup that was there before.
// It also stops the decorative work that is not the visualizer: the blurred
// backdrop's crossfades and the live lyric line, both of which tick for the
// whole length of a track for no functional reason.
export const ecoMode = persisted("viz.eco", false);

// The interface's transitions off, WITHOUT eco: pages, sheets, menus and rows
// stop moving, while the glass, the blurred backdrop and the visualizer stay
// (reported 2026-12-03: « une option anim off sans le mode éco »). The phone
// stores the same key (`nz-core` settings, `ui.motionOff`).
export const motionOff = persisted("ui.motionOff", false);

// The scene drawn in the full-screen player: "off" (the plain, original player),
// "bars", "pulse", "scope", "aurora" or "smart" (the style-aware engine).
export const vizMode = persisted("viz.mode", "bars");
// Rendering effort: "auto" reads the device, the rest are explicit.
export const vizQuality = persisted("viz.quality", "auto");
// Where the colours come from: the cover art, the spectrum itself, or a fixed
// scheme.
export const vizPalette = persisted("viz.palette", "cover");
// How far the scenes push — amplitude of motion, not brightness.
export const vizIntensity = persisted("viz.intensity", 0.7);
// Rhythm analysis (tempo, beat grid, kick and style detection). It costs a few
// hundred microseconds a frame, so it is opt-out rather than always-on for
// people who only ever want bars.
export const vizBeatDetect = persisted("viz.beat", true);
// Show what the engine thinks it is listening to, in the player.
export const vizShowStyle = persisted("viz.showStyle", true);
// Milliseconds the analysis runs AHEAD of the speakers (see lib/audio/graph.js).
// 0 = the audio path is untouched. Only read in "manual" mode: "auto" (the
// default) lets the engine measure how much it needs on this device, from the
// output latency the OS reports (engine.js#tuneLookahead). Somebody who had
// set a value by hand before the automatic mode existed keeps it.
export const vizLookahead = persisted("viz.lookahead", 0);
export const vizLookaheadMode = persisted(
  "viz.lookahead.mode",
  (() => {
    try {
      return +JSON.parse(localStorage.getItem("viz.lookahead")) > 0 ? "manual" : "auto";
    } catch {
      return "auto";
    }
  })()
);
// Output latency that NO API reports, in ms, per device: a Bluetooth speaker
// that does not tell the OS, a TV or an AV receiver doing its own processing
// (lib/audio/latency.js). The animations, the lyric line and the listen party
// all read it, so it is set once and every one of them agrees. It was the
// party's own "Décalage" before, and that value is carried over.
export const outputTrim = persisted(
  "audio.outputTrim",
  (() => {
    try {
      const v = parseFloat(localStorage.getItem("party.latency"));
      return Number.isFinite(v) ? v : 0;
    } catch {
      return 0;
    }
  })()
);
// Frame-rate ceiling for the scenes. 0 = whatever the display does.
export const vizFps = persisted("viz.fps", 60);
// Let a scene paint the whole background of the full-screen player rather than
// only its own strip.
export const vizFullBleed = persisted("viz.fullBleed", true);
// The oscilloscope's own two settings, shared by the player and the projector
// (the SCENE is per screen; how the instrument is laid out and coloured is a
// preference about the instrument, not about the screen it is on).
// "horizontal" = two bands stacked · "vertical" = two columns side by side.
export const vizScopeOrientation = persisted("viz.scope.orientation", "horizontal");
// How the two channels are coloured, on top of whatever palette SOURCE is
// picked above: "duo" (the palette's two ends), "mono", "sweep" (the hue walks
// along the trace, exactly as it walks across the bars).
export const vizScopeColour = persisted("viz.scope.colour", "duo");
// The separate projector window keeps its own scene + effort, because a big
// screen wants a different answer from a phone.
export const vizScreenMode = persisted("viz.screen.mode", "smart");
export const vizScreenQuality = persisted("viz.screen.quality", "high");
// The smart engine's world: "auto" lets the genre choose (lib/viz/skins.js),
// anything else pins one world from the catalogue whatever is playing. One per
// screen, for the same reason the mode is.
export const vizWorld = persisted("viz.world", "auto");
export const vizScreenWorld = persisted("viz.screen.world", "auto");
// Flashes and strobes: "off", "soft", "full" or "unleashed". Up to "full" the
// engine holds every level under the WCAG general-flash threshold (three a
// second) — those choose how bright a flash is, never how often one may happen,
// and a projector in a room of people is exactly where that matters.
// "unleashed" lifts the cap and turns the engine into a strobe; the settings
// only offer it behind a photosensitivity warning, and `vizFlashAck` is the
// time that warning was accepted on this device.
export const vizFlash = persisted("viz.flash", "soft");
export const vizFlashAck = persisted("viz.flash.ack", 0);
// What the renderers are actually handed. A stored "unleashed" without an
// accepted warning — a value from another build, a hand-edited storage — is
// played as "full": the warning is the condition, not a formality.
export const flashLevel = derived([vizFlash, vizFlashAck], ([$f, $ack]) =>
  $f === "unleashed" && !$ack ? "full" : $f
);

// The user's own saved presets. A preset captures the WHOLE audio setup —
// EQ on/off + the ten band gains, the bass lift and the normalization level —
// not just the curve, because that's what "my setup for headphones" or "my
// setup for the car" actually means.
// The account keeps them too (lib/presetaccount.js); this list is what plays.
//   [{ id, name, fav?: bool, eq: bool, bands: number[10], bass: number, gain?: number, gainAuto?: bool,
//      norm: string, normStep?: string }]
// How fast each podcast is played, by show (channel id -> rate). A show you
// listen to at 1.5x is at 1.5x the next time too; music is never touched.
export const podcastSpeeds = persisted("podcast.speeds", {}, true);

export const fxPresets = persisted("fx.presets", []);
// When each preset was last chosen on THIS device (id -> ms), and the sheet's order.
export const fxPresetsUsed = persisted("fx.presetsUsed", {});
export const fxPresetsSort = persisted("fx.presetsSort", "recent");

// `norm` stays one of the four levels an older build restores; the in-between
// rides beside it.
function presetNorm(v) {
  const { level, step } = splitNorm(v);
  return step ? { norm: level, normStep: step } : { norm: level };
}

export const newPresetId = () => "p" + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);

export function saveFxPreset(name) {
  const clean = String(name || "").trim().slice(0, 40);
  if (!clean) return null;
  const snapshot = {
    id: newPresetId(),
    name: clean,
    eq: get(eqEnabled),
    bands: get(eqBands).slice(),
    bass: get(bassBoost),
    gain: clampPreamp(get(fxGain)),
    gainAuto: !!get(fxGainAuto),
    ...presetNorm(get(normalization)),
  };
  fxPresets.update((list) => {
    // Saving under an existing name overwrites it rather than piling up
    // near-duplicates — that's what the user means by re-saving.
    const i = list.findIndex((p) => p.name.toLowerCase() === clean.toLowerCase());
    if (i < 0) return [...list, snapshot];
    const next = list.slice();
    next[i] = { ...snapshot, id: list[i].id, ...(list[i].fav ? { fav: true } : {}) };
    return next;
  });
  return snapshot;
}

export function applyFxPreset(preset) {
  if (!preset) return;
  if (Array.isArray(preset.bands) && preset.bands.length === 10)
    eqBands.set(preset.bands.slice());
  eqEnabled.set(!!preset.eq);
  bassBoost.set(Math.max(0, Math.min(1, +preset.bass || 0)));
  // A preset from before the « Gain » bar was shaped without it: 0 dB is the
  // sound it had. « Gain automatique » then stays as the person left it.
  fxGain.set(clampPreamp(preset.gain));
  if (typeof preset.gainAuto === "boolean") fxGainAuto.set(preset.gainAuto);
  normalization.set(joinNorm(preset.norm, preset.normStep));
}

/** The preset was chosen: it comes first in the sheet. Forgets the deleted ones. */
export function usedFxPreset(id) {
  const mine = new Set(get(fxPresets).map((p) => p.id));
  fxPresetsUsed.update((used) => {
    const kept = Object.fromEntries(Object.entries(used || {}).filter(([k]) => mine.has(k)));
    return mine.has(id) ? { ...kept, [id]: Date.now() } : kept;
  });
}

/** One field or two of a stored preset (its name, its heart). */
export function editFxPreset(id, change) {
  fxPresets.update((list) => list.map((p) => (p.id === id ? { ...p, ...change } : p)));
}

export function deleteFxPreset(id) {
  fxPresets.update((list) => list.filter((p) => p.id !== id));
}

// -- the account's playlists ------------------------------------------------
// One shared, reactive copy of the playlist list. EVERY view that lists
// playlists (the sidebar, the library tab, the "add to playlist" picker) reads
// this store, so creating / renaming / deleting one from any of them shows up
// in all of them at once — a mounted screen has no stale array of its own to go
// out of date. Owned by lib/actions.js (userPlaylists / invalidatePlaylists).
// null = never loaded yet (skeleton), [] = loaded and empty.
export const playlists = writable(null);

export const playlistFolders = writable(null);
export const openFolders = persisted("playlistfolders.open", []);
export const closedSections = persisted("playlistfolders.closed", []);

export const folderSheet = writable(null);
export function openFolderSheet(payload) {
  folderSheet.set(payload || { mode: "create" });
}
export function closeFolderSheet() {
  folderSheet.set(null);
}

export const moveToFolder = writable(null);
export function openMoveToFolder(payload) {
  if (payload?.playlist?.id) moveToFolder.set({ playlist: payload.playlist });
}
export function closeMoveToFolder() {
  moveToFolder.set(null);
}


// -- offline / downloads ----------------------------------------------------

// Default quality used when downloading a track to the device (overridable per
// download). Opus 320 is the sweet spot of quality vs on-device size.
export const downloadQuality = persisted("offline.quality", "OPUS_320");
// Set of track ids currently stored on the device, and the total bytes used —
// kept in memory (loaded from IndexedDB at startup) for instant UI state.
export const downloads = writable(new Set());
export const downloadsSize = writable(0);
// Track ids whose download is in flight (for spinners / progress).
export const downloading = writable(new Set());
// Cached cover art (from BOTH permanent downloads and the playback cache): maps
// a remote cover URL (what the UI renders) to a local blob: object URL, so
// pochettes show offline. Populated from IndexedDB at startup; both offline.js
// and playcache.js merge into it, and Cover.svelte resolves through it.
export const offlineCovers = writable({});

// -- playback cache (ephemeral, LRU, capped) --------------------------------
// Distinct from downloads: the next track is prefetched here during playback so
// a network drop doesn't interrupt it, and re-buffers are served locally. Auto-
// managed — evicted oldest-first once over the cap.
export const playCacheLimit = persisted("cache.limit", 1024 * 1024 * 1024); // 1 GB
export const playCacheSize = writable(0);
// Whether to prefetch upcoming tracks into the cache during playback. On by
// default (resilience); can be turned off to save mobile data.
export const prefetchEnabled = persisted("cache.prefetch", true);
// How many upcoming tracks to keep ahead in that cache (1..10). One is enough to
// ride out a network drop; a bigger buffer is what carries you through a tunnel,
// a plane, or a dead cell — at the cost of data and disk. Clamped on read so a
// hand-edited localStorage value can't ask for a thousand.
export const PREFETCH_MAX = 10;
export const prefetchCount = persisted("cache.prefetchCount", 1);
export function setPrefetchCount(n) {
  const v = Math.round(Number(n));
  prefetchCount.set(Number.isFinite(v) ? Math.max(1, Math.min(PREFETCH_MAX, v)) : 1);
}
export function prefetchAhead() {
  const v = Math.round(Number(get(prefetchCount)));
  return Number.isFinite(v) ? Math.max(1, Math.min(PREFETCH_MAX, v)) : 1;
}

// When offline, only queue tracks that are actually available on the device
// (downloaded / local) instead of trying — and skipping through — unplayable
// ones. On by default; the toggle is for people who'd rather queue everything.
export const offlineOnlyDownloaded = persisted("offline.onlyDownloaded", true);

// Filter applied to a queue when starting playback (play-all / shuffle / tap).
// Injected at startup (playfilter.js) so the offline-availability logic stays
// out of the store. Default identity — no effect until registered.
let _queueFilter = (tracks) => tracks;
export function setQueueFilter(fn) {
  _queueFilter = typeof fn === "function" ? fn : (t) => t;
}
export function filterQueue(tracks) {
  return _queueFilter(tracks);
}
// Track ids currently held in the playback cache (in-memory mirror for instant,
// synchronous lookups on the play path).
export const cachedIds = writable(new Set());

// Tracks the server has confirmed unplayable during THIS session. Lists already
// receive an `unavailable` flag from the API, but a track that dies mid-session
// (or was never listed) has to show up as such immediately, everywhere it
// appears, without refetching every page.
export const unavailableIds = writable(new Set());
export function markUnavailable(id) {
  if (!id) return;
  unavailableIds.update((s) => {
    const key = String(id);
    if (s.has(key)) return s;
    const next = new Set(s);
    next.add(key);
    return next;
  });
}
// The last track that stopped being a problem — replaced, deleted, or simply
// playable again. The library's "Indisponibles" list is fetched once and kept in
// component state; without this signal it kept showing a track the user had
// already dealt with, which reads as "it didn't work".
export const resolvedUnavailable = writable(null);

// Bumped once the SERVER has finished acting on it. The replace/delete work
// happens in a worker thread, so a list refetched at the moment the sheet closes
// still sees the old state — the row would vanish and then come back, which
// looks exactly like a failure.
export const unavailableVersion = writable(0);
export function unavailableChanged() {
  unavailableVersion.update((n) => n + 1);
}

export function clearUnavailable(id) {
  if (!id) return;
  resolvedUnavailable.set(String(id));
  unavailableIds.update((s) => {
    const key = String(id);
    if (!s.has(key)) return s;
    const next = new Set(s);
    next.delete(key);
    return next;
  });
}

// True while a manual Deezer sync is running (shared so every entry point — the
// sidebar button and the mobile library button — reflects/guards the same job).
export const syncing = writable(false);

// -- toasts -----------------------------------------------------------------

// At most this many toasts on screen (motion M4: a screen never holds more
// than a handful). A burst of failures stacked one per item over the player.
export const TOAST_MAX = 4;

function createToasts() {
  const { subscribe, update } = writable([]);
  let id = 0;
  return {
    subscribe,
    // `action` ({ label, run }) puts one button in the toast ("Annuler"); such
    // a toast stays long enough to reach it.
    push(message, kind = "info", ttl = 2600, action = null) {
      // Every verdict the app shows the user belongs in the log — a toast is
      // often the ONLY trace of a failure that was handled and swallowed.
      logInfo("toast", `[${kind}] ${message}`, null, { important: kind === "error" });
      if (action) ttl = Math.max(ttl, 6000);
      const t = { id: ++id, message, kind, action };
      update((list) => {
        // The same sentence already on screen is not said twice (« Suivant »
        // pressed four times at the end of a queue piled four « Fin de la
        // file »): the same pill, newest again, with the newest action and its
        // time started over.
        const same = list.find((x) => x.message === message && x.kind === kind && !x.action === !action);
        if (same) {
          t.id = same.id;
          return [...list.filter((x) => x !== same), t];
        }
        const next = [...list, t];
        while (next.length > TOAST_MAX) {
          // The oldest plain toast goes first: an « Annuler » still on screen
          // is the one the person may be reaching for.
          const plain = next.findIndex((x) => !x.action && x !== t);
          next.splice(plain >= 0 ? plain : 0, 1);
        }
        return next;
      });
      // By identity, not by id: a repeated pill has replaced `t`, and the timer
      // of the one before must not take it away.
      setTimeout(() => update((list) => (list.includes(t) ? list.filter((x) => x !== t) : list)), ttl);
    },
    dismiss(tid) {
      update((list) => list.filter((x) => x.id !== tid));
    },
    clear: () => update((list) => (list.length ? [] : list)),
  };
}
export const toasts = createToasts();

// -- notices ----------------------------------------------------------------
// A toast says "done"; a notice says "something is wrong / something is
// available" and STAYS until it's resolved or dismissed. Used for the things
// the user must actually see: an expired Deezer credential, a downloaded app
// update waiting to be applied, a newer Android build to install.
//
// Keyed by id, so re-publishing the same condition updates it in place instead
// of stacking duplicates (the Deezer status is polled — without this, every
// poll would add another banner).
function createNotices() {
  const { subscribe, update } = writable([]);
  return {
    subscribe,
    // { id, kind: "info"|"warn"|"error", message, actionLabel?, action?,
    //   dismissible = true }
    push(notice) {
      if (!notice || !notice.id) return;
      logInfo("notice", `[${notice.kind || "info"}] ${notice.message}`, null, {
        important: notice.kind === "error",
      });
      update((list) => {
        const next = { dismissible: true, kind: "info", ...notice };
        const i = list.findIndex((n) => n.id === next.id);
        if (i === -1) return [...list, next];
        const copy = [...list];
        copy[i] = next;
        return copy;
      });
    },
    dismiss(id) {
      update((list) => list.filter((n) => n.id !== id));
    },
  };
}
export const notices = createNotices();

// -- playlists (quick-add UX) -------------------------------------------------

// Last playlist a track was added to ({id, title} | null), persisted — powers
// the one-tap "Ajouter à « X »" entry in the track menu.
export const lastPlaylist = persisted("playlist.lastUsed", null, true);

// Playlist picker sheet: pick (or search, or create) a playlist for a track.
// { track } | { mode: "new" } | { mode: "queue" } | null — mounted once in
// App.svelte, opened from anywhere. The three entry points share one sheet:
// a track's "+", the sidebar's new-playlist button, and "save the queue".
export const playlistPicker = writable(null);
export function openPlaylistPicker(track) {
  playlistPicker.set({ track });
}
export function openNewPlaylist() {
  playlistPicker.set({ mode: "new" });
}
export function openQueueSave() {
  playlistPicker.set({ mode: "queue" });
}
export function closePlaylistPicker() {
  playlistPicker.set(null);
}

// -- share sheet -------------------------------------------------------------
// { track } | null — the full share UI (whole file or waveform-selected clip).
// Mounted once in App.svelte, opened from anywhere (menus, players).

// Listen party host controls (components/PartySheet.svelte).
// The owner's remote-control sheet (components/RemoteSheet.svelte): links that
// let someone else drive this player.
export const remoteSheet = writable(false);
export function openRemoteSheet() {
  remoteSheet.set(true);
}
export function closeRemoteSheet() {
  remoteSheet.set(false);
}

// « Appareils » (components/DevicesSheet.svelte): the players of this account.
export const devicesSheet = writable(false);
// « Diffuser » (components/ScreenSheet.svelte): { id } | { code } | {} | null.
export const screenSheet = writable(null);

export const partySheet = writable(false);
export function openPartySheet() {
  partySheet.set(true);
}
export function closePartySheet() {
  partySheet.set(false);
}

export const shareSheet = writable(null);
export function openShare(track) {
  if (trackKey(track)) shareSheet.set({ track });
}
export function closeShare() {
  shareSheet.set(null);
}

// -- credits sheet -----------------------------------------------------------
// { track } | null — who wrote, composed and produced a track, opened from any
// track's menu (the full-screen player shows the same under the cover).
export const creditsSheet = writable(null);
export function openCredits(track) {
  if (trackKey(track) && !track.podcast) creditsSheet.set({ track });
}
export function closeCredits() {
  creditsSheet.set(null);
}

// -- replacement sheet -------------------------------------------------------
// { track } | null — a track that can no longer be played, and the sheet that
// finds it a stand-in (a close match, or a file of your own) and swaps it
// everywhere it appears. Mounted once in App.svelte, opened from the track menu,
// from the badge on a dead row, and from the library's "indisponibles" section.
export const replaceSheet = writable(null);
export function openReplace(track) {
  if (trackKey(track)) replaceSheet.set({ track });
}
export function closeReplace() {
  replaceSheet.set(null);
}

// -- genre tag sheet ---------------------------------------------------------
// { track } | null — the genre this track IS, applied from inside the player.
// The studio is where a tagging pass happens; this is the other half of it, the
// moment you are already listening and know the answer. Admin-only in effect
// (the writes behind it are), and mounted once in App.svelte like the rest.
// Tag a whole album / playlist / artist (components/GenreBulkSheet.svelte):
// `{ kind, title, cover, tracks }`, or `{ kind: "artist", artist, title, cover }`
// for every library track of that artist.
export const genreBulkSheet = writable(null);
export function openGenreBulk(scope) {
  if (scope && (scope.artist || scope.tracks?.length)) genreBulkSheet.set(scope);
}
export function closeGenreBulk() {
  genreBulkSheet.set(null);
}

export const genreTagSheet = writable(null);
export function openGenreTag(track) {
  if (trackKey(track)) genreTagSheet.set({ track });
}
export function closeGenreTag() {
  genreTagSheet.set(null);
}

// -- export sheet ------------------------------------------------------------
// { kind: "playlist" | "album" | "favorites", id, title, canManage } | null —
// pick a format and download the whole thing as a ZIP. Mounted once in
// App.svelte. `canManage` is the playlist's own capability: only the owner or
// an admin is offered the « Lien public » tab (the server answers 403 to an
// editor, so the client never shows a control that would fail).

export const exportSheet = writable(null);
export function openExport(kind, id, title = "", options = {}) {
  if (kind && id)
    exportSheet.set({
      kind,
      id: String(id),
      title,
      canManage: kind === "playlist" && !!options.canManage,
    });
}
export function closeExport() {
  exportSheet.set(null);
}

// -- transcript export sheet -------------------------------------------------
// { id, title } | null — pick a season (or the whole show) and a text format,
// then download one ZIP. Mounted once in App.svelte; the sheet reads the season
// list itself when it opens, one request.

export const transcriptExportSheet = writable(null);
export function openTranscriptExport(id, title = "") {
  if (id) transcriptExportSheet.set({ id: String(id), title });
}
export function closeTranscriptExport() {
  transcriptExportSheet.set(null);
}

// -- context menu -----------------------------------------------------------
// { x, y, items: [{label, icon, action, danger, sub:[...]}, "divider"] } | null

export const contextMenu = writable(null);

export function openMenu(event, items) {
  event?.preventDefault?.();
  event?.stopPropagation?.();
  // The menu hands the focus back to what opened it when it closes (Escape,
  // Tab), and ContextMenu remembers `document.activeElement` at the moment the
  // store flips — so a pointer-opened menu focuses its trigger on the way in.
  // A right-click does not focus what it lands on; a keyboard call already has.
  // Callers that hand over a coordinate shim (the players' ⋯ buttons) have no
  // currentTarget: the button they were clicked from is the active element.
  const active = typeof document !== "undefined" ? document.activeElement : null;
  const node =
    event?.currentTarget || (active && active !== document.body ? active : null);
  if (node && typeof node.focus === "function" && node.isConnected && !node.contains(document.activeElement)) {
    node.focus({ preventScroll: true });
  }
  contextMenu.set({ x: Number(event?.clientX) || 0, y: Number(event?.clientY) || 0, items });
}
export function closeMenu() {
  contextMenu.set(null);
}

// -- favorites (set of deezer track ids for accurate heart state) -----------

function createFavorites() {
  const { subscribe, update, set } = writable(new Set());
  return {
    subscribe,
    set,
    add(id) {
      update((s) => new Set(s).add(String(id)));
    },
    remove(id) {
      update((s) => {
        const n = new Set(s);
        n.delete(String(id));
        return n;
      });
    },
    has(id) {
      return get({ subscribe }).has(String(id));
    },
  };
}
export const favorites = createFavorites();
// The titles the person said they do not like (same keys as the hearts): they
// leave the Flow, the radios and the mixes (neezer/dislikes.py).
export const disliked = createFavorites();
// The artists, by every id a client may hold for each (its row, its Deezer id).
export const dislikedArtists = createFavorites();
export const isArtistDisliked = (set, a) => !!a && (set.has(String(a.id || "")) || set.has(String(a.deezer_id || "")));
// What a shelf of suggestions still shows once an artist was disliked (the
// server filters its next answer): titles by their main artist, or artists.
export const wanted = (set, tracks) =>
  set.size ? (tracks || []).filter((t) => !isArtistDisliked(set, t?.artist)) : tracks || [];
export const wantedArtists = (set, artists) =>
  set.size ? (artists || []).filter((a) => !isArtistDisliked(set, a)) : artists || [];

// Asked by player.next() at the end of the queue: a track to append and play,
// or null (lib/flow.js holds the Flow's reserve title there).
let queueEndHook = null;
export function setQueueEndHook(fn) {
  queueEndHook = fn;
}

// Full favorite tracks (with metadata), cached so re-opening the library is
// instant. null = never loaded yet. See actions.loadMyFavorites.
export const favTracks = writable(null);

// -- recently played (client-side) ------------------------------------------

export const recent = persisted("recent.tracks", [], true);
export function pushRecent(track) {
  const key = trackKey(track);
  if (!key) return;
  recent.update((list) => {
    const next = [track, ...list.filter((t) => trackKey(t) !== key)];
    return next.slice(0, 30);
  });
}

// -- player -----------------------------------------------------------------

const savedVolume = persisted("player.volume", 1);
const savedMuted = persisted("player.muted", false);
const savedShuffle = persisted("player.shuffle", false);
const savedRepeat = persisted("player.repeat", "off"); // off | all | one
// Last session (queue/index/position/context), so a reload — or Android
// killing the backgrounded tab — resumes where you left off. Written through
// writeSession (not the `persisted` helper) so a quota failure can retry with
// a tighter queue window instead of silently saving nothing.
const SESSION_KEY = "player.session";
// A window opened as the projector display (#/viz) is a SCREEN, not a player.
// It restores the session so it can name what is playing, but it must never
// write it back: its snapshot is frozen at the moment it opened, and writing
// that would roll the real player's saved position back to then.
// A listen party guest (#/party/<id>) is the same: it plays the host's audio
// through its own engine, and must never touch this device's own session.
// A remote control is the third: the queue it shows is the controlled
// player's, and it must neither restore this device's session nor save over it.
const DISPLAY_ONLY =
  !!REMOTE ||
  (typeof window !== "undefined" &&
    ((window.location.hash || "").startsWith("#/viz") ||
      (window.location.hash || "").startsWith("#/party/")));
// The playhead position lives in its OWN tiny key ({index, id, time}, ~60
// bytes). During plain playback only this key is refreshed — re-serializing
// the whole queue (potentially hundreds of KB) 30×/min just to move the
// position was a pointless CPU/storage cost. The full session is only written
// on real actions: track/queue changes and play/pause.
const POS_KEY = "player.pos";
// Persisted-queue caps: keep as much of the queue as the quota allows (~1000
// tracks is well under localStorage limits), fall back to a tight window
// around the playing track if the write still fails.
const SESSION_CAP = 1000;
const SESSION_CAP_MIN = 100;

const sessionKey = () => scopedKey(SESSION_KEY);
const posKey = () => scopedKey(POS_KEY);

function readJSON(key) {
  if (!key) return null;
  try {
    const raw = localStorage.getItem(key);
    return raw !== null ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

function writeJSON(key, value) {
  if (!key) return false;
  try {
    localStorage.setItem(key, JSON.stringify(value));
  } catch {
    return false;
  }
  return true;
}

function readSession() {
  const sess = readJSON(sessionKey());
  if (!sess) return null;
  // Overlay the position tick when it's FRESHER than the full snapshot (both
  // carry a write timestamp) — during playback the tick is the up-to-date one,
  // right after a queue change the full snapshot is.
  //
  // The tick carries the INDEX as well as the time, and is trusted for both:
  // that's what lets a plain track change skip rewriting the whole queue (see
  // the subscriber below). The id at that index still has to match — but a
  // mismatch is repaired rather than dropped, see below.
  const pos = readJSON(posKey());
  // The single most valuable line in the log: exactly what the two keys held at
  // boot, so a resume that lands on the wrong track can be explained instead of
  // guessed at.
  logInfo("restore", "read", {
    sess: sess && { i: sess.index, n: sess.queue?.length, age: Date.now() - (sess.at || 0) },
    pos: pos && { i: pos.i, id: pos.id, t: pos.t, age: Date.now() - (pos.at || 0) },
  }, { important: true });
  if (!pos || !Number.isInteger(pos.i) || typeof pos.t !== "number") {
    logInfo("restore", "no usable tick -> snapshot index " + sess.index);
    return sess;
  }
  if ((pos.at || 0) < (sess.at || 0)) {
    logInfo("restore", "snapshot is fresher -> index " + sess.index);
    return sess; // the snapshot is the fresh one
  }
  const queue = Array.isArray(sess.queue) ? sess.queue : [];
  // A tick written before the app keyed on UUIDs names the track by its Deezer
  // id; the same track, so the same place.
  const wantId = migrateKey(pos.id);
  if (queue[pos.i] && trackKey(queue[pos.i]) === wantId) {
    sess.index = pos.i;
    sess.currentTime = pos.t;
    logInfo("restore", `tick accepted -> index ${pos.i} @ ${pos.t.toFixed(1)}s`);
    return sess;
  }

  // The tick doesn't line up with the snapshot's queue — but it is still the
  // FRESHER of the two, so simply ignoring it rewinds playback to wherever it
  // was at the last full save. That is what "coming back to the app jumps
  // several tracks back" was: the queue had been extended in the background
  // (Flow/radio topping itself up) and that write hadn't landed, while the
  // position ticks kept running on into the tracks it never recorded.
  // Recover rather than rewind.
  let found = -1;
  let ambiguous = false;
  for (let k = 0; k < queue.length; k++) {
    if (trackKey(queue[k]) !== wantId) continue;
    if (found >= 0) {
      ambiguous = true; // the same track twice: no way to tell which one
      break;
    }
    found = k;
  }
  if (found >= 0 && !ambiguous) {
    // Same queue, shifted indices (a re-windowed snapshot).
    sess.index = found;
    sess.currentTime = pos.t;
    logInfo("restore", `tick relocated ${pos.i} -> ${found}`, null, { important: true });
  } else if (found < 0 && queue.length && pos.i >= queue.length) {
    // Playback ran past everything the snapshot knows about. The exact track
    // is unrecoverable, but the last one we DO know about is far closer than
    // the stale index — and resuming forward never replays a whole run of
    // tracks the listener already heard.
    sess.index = queue.length - 1;
    sess.currentTime = 0;
    logInfo("restore", `tick ran past the queue (${pos.i} >= ${queue.length}) -> clamped`,
            null, { important: true });
  } else {
    logInfo("restore", `tick unusable (found=${found}, ambiguous=${ambiguous}) -> snapshot index ${sess.index}`,
            null, { important: true });
  }
  return sess;
}

// Run `fn` when the main thread is next idle, so a big serialize+write never
// lands in the same frame as a user interaction. Falls back to a short timer
// where requestIdleCallback isn't available (Safari before 16.4).
const runIdle =
  typeof requestIdleCallback === "function"
    ? (fn) => requestIdleCallback(fn, { timeout: 1000 })
    : (fn) => setTimeout(fn, 1);
const cancelIdle =
  typeof cancelIdleCallback === "function" ? cancelIdleCallback : clearTimeout;

function shuffled(arr) {
  const a = arr.slice();
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
}

// Where a track sits in `list`: the very object first (the same title can be
// queued twice, as two rows), then the first row with the same key (a queue
// restored from storage holds copies, never the same objects).
function rowOf(list, track) {
  let at = list.indexOf(track);
  if (at < 0 && track) {
    const key = trackKey(track);
    at = list.findIndex((t) => trackKey(t) === key);
  }
  return at;
}

function createPlayer() {
  const sess = (REMOTE ? null : readSession()) || {};
  const restoredQueue = Array.isArray(sess.queue) ? sess.queue : [];
  const { subscribe, update, set } = writable({
    queue: restoredQueue,
    index:
      Number.isInteger(sess.index) && sess.index < restoredQueue.length
        ? sess.index
        : restoredQueue.length
          ? 0
          : -1,
    playing: false, // never auto-resume audio without a user gesture
    currentTime: sess.currentTime || 0, // seek bar starts where we left off
    duration: 0,
    // Bumped on every *deliberate* navigation (next/prev/jump/new queue). The
    // audio owner watches it so it can restart a track even when the next slot
    // holds the SAME deezer id (a duplicate in the queue, or a "restart current"
    // prev), where a plain id-change check would miss the transition.
    seq: 0,
    volume: get(savedVolume),
    muted: get(savedMuted),
    shuffle: get(savedShuffle),
    repeat: get(savedRepeat),
    // Keep going past the end of the queue (radio / Flow). On until the user
    // clears the queue (clearUpcoming), off until they start a new one.
    autoplay: true,
    // Bumped by skipNext() when a "next" lands on the last title and cannot
    // move: a deliberate no-op that the audio owner turns into a continuation
    // and a "Fin de la file" toast. Deliberately NOT part of the saved session
    // (snapshot() lists its fields): a reload starts at 0.
    atEndSeq: 0,
    context: sess.context || null,
    _orig: Array.isArray(sess._orig) ? sess._orig : null,
  });

  // Persistence is split by WHAT CHANGES, not by when:
  //   POS_KEY  — {index, id, time}, ~60 bytes. Where playback is. Written
  //              synchronously on every track change and roughly every 2s of
  //              progress, and it is what a resume reads.
  //   SESSION_KEY — the queue (plus context/shuffle/repeat). Big, and written
  //              only when the queue itself changes, on an idle callback.
  // Splitting it this way is what keeps a track change costing 60 bytes instead
  // of a quarter of a megabyte, and it means a resume never depends on the two
  // keys agreeing with each other — see readSession.
  let saveIdle = null;
  let lastQueue = null;
  let lastPlaying = null;
  let lastIndexKey = "";
  let latest = null;
  // Offset of the persisted queue window inside the LIVE queue. A capped queue
  // is stored as a window around the playing track, so its indices are shifted;
  // the position tick has to record its index in the same coordinate space or
  // the restore would land on the wrong track.
  let savedOffset = 0;
  // How many titles that window holds (0: nothing written yet). A capped queue
  // whose playhead leaves [savedOffset, savedOffset + savedCount) is written
  // again — see the subscriber.
  let savedCount = 0;
  // When the last position tick was written, so the background path can pace
  // itself off the clock rather than off a timer the browser may not run.
  let lastPosAt = 0;
  function snapshot(s, cap = SESSION_CAP) {
    // Cap the persisted queue with a window AROUND the playing track — a plain
    // head slice restored the wrong track whenever the index was past the cap.
    let queue = s.queue;
    let index = s.index;
    let start = 0;
    if (queue.length > cap) {
      start = Math.min(Math.max(0, index - (cap >> 1)), queue.length - cap);
      queue = queue.slice(start, start + cap);
      index = index - start; // still -1 when nothing was playing (start is 0)
    }
    // The order un-shuffling goes back to is capped to the SAME titles as the
    // window, in their original order. A head slice of it was another set of
    // titles altogether (the window is cut from the SHUFFLED run): after a
    // reload, turning the shuffle off replaced the queue with the first `cap`
    // titles of the original list, and three times out of four (4 000 titles)
    // the one playing was not among them.
    let _orig = s._orig || null;
    if (_orig && (start > 0 || _orig.length > cap)) {
      const kept = new Set(queue.map(trackKey));
      _orig = _orig.filter((t) => kept.has(trackKey(t))).slice(0, cap);
    }
    return {
      queue,
      index,
      start,
      currentTime: s.currentTime,
      context: s.context,
      shuffle: s.shuffle,
      repeat: s.repeat,
      _orig,
      at: Date.now(),
    };
  }
  // This device's own state while the store shows another player (lend()).
  let lent = null;
  function save(s) {
    if (DISPLAY_ONLY || lent) return;
    const key = sessionKey();
    if (!key) return;
    // Quota blown by a huge queue: retry with a tight window around the
    // playing track so at least the position and nearby tracks survive.
    let snap = snapshot(s);
    if (!writeJSON(key, snap)) {
      snap = snapshot(s, SESSION_CAP_MIN);
      writeJSON(key, snap);
    }
    savedOffset = snap.start;
    savedCount = snap.queue.length;
    logInfo("session", `queue written: n=${snap.queue.length} i=${snap.index} start=${snap.start}`,
            null, { important: true });
  }
  function savePos(s) {
    if (DISPLAY_ONLY || lent) return;
    lastPosAt = Date.now();
    logInfo("pos", `i=${s.index - savedOffset} id=${trackKey(s.queue[s.index]) ?? "-"} t=${(s.currentTime || 0).toFixed(1)}`);
    writeJSON(posKey(), {
      i: s.index - savedOffset, // same coordinates as the persisted window
      id: trackKey(s.queue[s.index]),
      t: s.currentTime,
      at: Date.now(),
    });
  }
  // Serialising a long queue and handing it to localStorage is synchronous
  // main-thread work — localStorage is disk I/O — so it runs on the next idle
  // moment instead of inside the store update. Measured at 6× CPU throttle with
  // a 1000-track queue: ~255 KB and 5–7 ms of blocking. That is why only a real
  // QUEUE change comes through here; a track change costs the ~60 byte tick.
  // Losing one of these to an idle callback that never fires is survivable —
  // the tick was already written synchronously and carries the track id, so the
  // restore repairs itself against the older queue (see readSession).
  function scheduleSave() {
    if (saveIdle !== null) return;
    saveIdle = runIdle(() => {
      saveIdle = null;
      if (latest) save(latest);
    });
  }
  // Write the freshest full state NOW — called when the page is hidden/frozen/
  // closed, the moments after which timers can't be trusted.
  function flushSession() {
    if (!latest) return;
    if (saveIdle !== null) {
      cancelIdle(saveIdle);
      saveIdle = null;
    }
    savePos(latest); // the position first: it is what a resume actually needs
    save(latest);
  }
  subscribe((s) => {
    latest = s;
    // What gets written, and how often:
    //
    //  - the POSITION tick ({index, id, time}, ~60 bytes) on every track change
    //    and, while playing, about every two seconds. It is the AUTHORITATIVE
    //    record of where playback is — readSession takes the position from it,
    //    never from the queue blob, so the two never have to agree.
    //  - the QUEUE blob only when the queue itself actually changes. It is the
    //    expensive one (a 1000-track queue is ~255 KB of JSON, 5-7 ms of
    //    blocking at 6x CPU throttle), and re-writing it on every track change
    //    is what used to hitch the player — and what made a resume depend on
    //    two keys agreeing.
    //
    // Deliberately NOT keyed off `document.hidden`. The Android app never calls
    // webView.onPause() (that is what kept background playback alive), so the
    // WebView is never told it is hidden and `document.hidden` stays false the
    // whole time the screen is off. A hidden-only path is dead code exactly
    // where it is needed most.
    const queueChanged = s.queue !== lastQueue;
    const playChanged = s.playing !== lastPlaying;
    const idxKey = `${s.index}|${trackKey(s.queue[s.index]) ?? ""}`;
    const moved = idxKey !== lastIndexKey;
    lastQueue = s.queue;
    lastPlaying = s.playing;
    lastIndexKey = idxKey;

    if (queueChanged) {
      // Write the position FIRST and synchronously: it is tiny, it can't fail
      // for want of an idle moment, and it keeps the resume correct however
      // late the blob lands (or if it never does).
      savePos(s);
      scheduleSave();
    } else if (moved || playChanged) {
      savePos(s);
      // A capped queue is stored as a window, and the playhead just left it (a
      // jump far down a 4 000-title queue, or 500 titles played through): the
      // tick now names an index the stored window does not have, so a resume
      // would land on the window's LAST title at 0:00. Write the window again
      // around the new position — once per exit, on the idle path, and never
      // for a queue that fits (savedCount is then the whole queue).
      if (moved && savedCount && s.queue.length > savedCount) {
        const rel = s.index - savedOffset;
        if (rel < 0 || rel >= savedCount) scheduleSave();
      }
    } else if (Date.now() - lastPosAt >= 2000) {
      // Plain progress inside a track. Rate-limited off the CLOCK rather than a
      // timer: the store is updated ~4x/second by the audio element's
      // `timeupdate`, which keeps firing while audio plays, whereas a
      // setTimeout is throttled to as little as once a minute in a backgrounded
      // page and never runs at all in a frozen one.
      savePos(s);
    }
  });

  function clean(tracks) {
    return (tracks || []).filter((t) => t && trackKey(t));
  }

  // The move a "next" makes, shared by next() and skipNext() so the queue rule
  // (advance; wrap under repeat "all"; let the Flow append one) has ONE copy.
  // Returns the new state, or null when there is nowhere to go.
  function advance(s) {
    if (s.index < s.queue.length - 1)
      return { ...s, index: s.index + 1, playing: true, seq: s.seq + 1 };
    if (s.repeat === "all" && s.queue.length)
      return { ...s, index: 0, playing: true, seq: s.seq + 1 };
    // A queue that is chosen one title at a time (the Flow) may hold the
    // next one off the queue: it plays at once.
    const more = queueEndHook ? queueEndHook(s) : null;
    if (more) {
      const extra = clean([more]);
      if (extra.length)
        return {
          ...s,
          queue: [...s.queue, ...extra],
          _orig: s._orig ? [...s._orig, ...extra] : null,
          index: s.index + 1,
          playing: true,
          seq: s.seq + 1,
        };
    }
    return null;
  }

  // The last choice wins. A start that asks the network first (a radio, an
  // album from its card) lands seconds later on a phone, over whatever the
  // person did meanwhile: `choice` moves with every verb that chooses WHAT
  // plays, `asked` is the request of the start still waited for, and `held` is
  // whether the last thing said about playing was « pause ».
  let choice = 0;
  // WHICH queue this is: moves when another one is installed or this one is
  // cleared, never when it is edited or moved through. What a refill compares
  // before it appends (lib/topup.js).
  let queueRun = 0;
  let asked = null;
  let held = false;
  function chose() {
    choice++;
    held = false;
    if (asked) asked.abort();
    asked = null;
  }

  const player = {
    subscribe,
    set,
    update,

    queueId: () => queueRun,

    // The store is about to show another device's player: this one's session is
    // written now, kept whole aside, and nothing is saved until takeBack().
    lend() {
      if (lent) return;
      chose();
      flushSession();
      lent = latest;
    },

    /** The store shows ANOTHER player: nothing it says is about this device. */
    isLent: () => lent !== null,

    // This device's own queue again, where it was, paused.
    takeBack() {
      const own = lent;
      if (!own) return;
      chose();
      queueRun++;
      lent = null;
      set({ ...own, playing: false, seq: latest.seq + 1 });
    },

    // Asked BEFORE the first `await` of a start. `signal` drops its request
    // once something else is chosen; `current()` says whether its answer (or
    // its failure) still concerns anybody; `play()` is playQueue for that
    // answer: nothing when another choice was made, and the queue installed
    // PAUSED when a pause came meanwhile, so « Lecture » starts it at once.
    starting() {
      chose();
      const mine = choice;
      const ctl = new AbortController();
      asked = ctl;
      return {
        signal: ctl.signal,
        current: () => mine === choice,
        play(tracks, start = 0, context = null, at = null) {
          if (mine !== choice) return false;
          asked = null; // answered: its cached copy may still be being written
          const paused = held && !get({ subscribe }).playing;
          player.playQueue(tracks, start, context, paused, at);
          // Remote control: the wire's play_queue always plays.
          if (paused) player.pause();
          return true;
        },
      };
    },

    resetForAccount() {
      lent = null; // another account's: never given back
      chose();
      queueRun++;
      const sess = !REMOTE && activeOwner() ? readSession() : null;
      const queue = Array.isArray(sess?.queue) ? sess.queue : [];
      savedOffset = 0;
      savedCount = 0;
      set({
        queue,
        index:
          Number.isInteger(sess?.index) && sess.index < queue.length
            ? sess.index
            : queue.length
              ? 0
              : -1,
        playing: false,
        currentTime: (sess && sess.currentTime) || 0,
        duration: 0,
        seq: latest ? latest.seq + 1 : 1,
        volume: get(savedVolume),
        muted: get(savedMuted),
        shuffle: get(savedShuffle),
        repeat: get(savedRepeat),
        autoplay: true,
        context: (sess && sess.context) || null,
        _orig: sess && Array.isArray(sess._orig) ? sess._orig : null,
        atEndSeq: 0,
      });
    },

    // `at` (seconds, null for a plain start) goes on in the list where it was
    // left: from that second of the title, in the list's own order whatever the
    // shuffle was. `startAt` is for the load of this very start (Player.svelte).
    playQueue(tracks, start = 0, context = null, paused = false, at = null) {
      // Logged with a stack hint: if the player ever resets itself on returning
      // to the foreground, this is what will name the culprit.
      logInfo(
        "queue",
        `playQueue n=${(tracks || []).length} start=${start} ctx=${context?.kind || "-"}:${context?.id || "-"}`,
        { from: (new Error().stack || "").split("\n").slice(2, 5).join(" | ") },
        { important: true }
      );
      // Resolve the tapped track from the ORIGINAL list first: `start` is an
      // index into what the user saw, but clean() drops unplayable entries and
      // would shift the index, starting playback on the wrong track.
      const src = tracks || [];
      const wanted = src[Math.min(Math.max(start, 0), Math.max(0, src.length - 1))];
      let queue = clean(src);
      if (!queue.length) return;
      const startTrack = wanted && trackKey(wanted) ? wanted : queue[0];
      queue = filterQueue(queue);
      if (!queue.length) return;
      let index = queue.indexOf(startTrack);
      if (index < 0) index = 0;
      let _orig = null;
      chose();
      queueRun++;
      if (at !== null) savedShuffle.set(false);
      update((s) => {
        if (at !== null)
          return {
            ...s, queue, index, playing: !paused, context, _orig, autoplay: true, seq: s.seq + 1,
            shuffle: false, startAt: at > 0 ? { seq: s.seq + 1, at } : null,
          };
        if (s.shuffle) {
          const cur = queue[index];
          _orig = queue;
          queue = [cur, ...shuffled(queue.filter((_, i) => i !== index))];
          index = 0;
        }
        return { ...s, queue, index, playing: !paused, context, _orig, autoplay: true, seq: s.seq + 1 };
      });
    },

    playTrack(track, context = null) {
      this.playQueue([track], 0, context);
    },

    // Re-label what is playing without touching the queue (a Flow queue saved
    // by an older app gets a session of its own: lib/flow.js#session).
    setContext(context) {
      update((s) => ({ ...s, context }));
    },

    shufflePlay(tracks, context = null) {
      const q = filterQueue(clean(tracks));
      if (!q.length) return;
      chose();
      queueRun++;
      savedShuffle.set(true);
      update((s) => ({
        ...s,
        shuffle: true,
        queue: shuffled(q),
        index: 0,
        playing: true,
        context,
        _orig: q,
        autoplay: true,
        seq: s.seq + 1,
      }));
    },

    addToQueue(tracks) {
      const extra = clean(tracks);
      if (!extra.length) return;
      update((s) => ({
        ...s,
        queue: [...s.queue, ...extra],
        _orig: s._orig ? [...s._orig, ...extra] : null,
        index: s.index < 0 ? 0 : s.index,
        playing: s.index < 0 ? true : s.playing,
      }));
      toasts.push(
        extra.length > 1 ? `${extra.length} titres ajoutés à la file` : "Ajouté à la file"
      );
    },

    // Append more tracks to the end of the queue, de-duplicated, no toast,
    // without changing the current index (used to keep Flow/radio endless).
    // Returns how many tracks were actually appended, so the caller can tell an
    // extension that did something from one that was entirely duplicates.
    extend(tracks) {
      const extra = clean(tracks);
      if (!extra.length) return 0;
      // Compute the delta BEFORE touching the store, and leave the store alone
      // when there is nothing to add. Returning the unchanged state from
      // update() is NOT free: svelte's safe_not_equal is unconditionally true
      // for objects, so subscribers fire anyway — and this store's subscribers
      // include the reactive block that calls the queue top-up, which then asks
      // for more tracks, gets the same duplicates, and notifies again. A radio
      // whose tracks are all already queued span that into a permanent request
      // storm (a /api/radio/track call every ~250ms, for hours), which pegs the
      // main thread and makes the whole UI stop responding.
      const s = get({ subscribe });
      const have = new Set(s.queue.map(trackKey));
      // `picked`: brought by the app, not by the person (actions.js#dropArtistAhead).
      const add = extra.filter((t) => !have.has(trackKey(t))).map((t) => ({ ...t, picked: true }));
      if (!add.length) return 0;
      update((cur) => ({
        ...cur,
        queue: [...cur.queue, ...add],
        _orig: cur._orig ? [...cur._orig, ...add] : null,
      }));
      return add.length;
    },

    // Swap everything AFTER the playing track for `tracks` (the Flow re-tuned
    // to a new discovery level). The playing track and what was heard stay;
    // `seq` is not bumped, so the audio does not restart.
    replaceUpcoming(tracks) {
      const extra = clean(tracks);
      update((s) => {
        if (s.index < 0) return s;
        const kept = s.queue.slice(0, s.index + 1);
        const have = new Set(kept.map(trackKey));
        const add = extra.filter((t) => !have.has(trackKey(t)));
        const queue = [...kept, ...add];
        return { ...s, queue, _orig: s._orig ? queue.slice() : null };
      });
    },

    // Append + advance silently (used by autoplay/radio continuation). A pause
    // pressed while the refill travelled stands.
    autoExtend(tracks) {
      const extra = clean(tracks).map((t) => ({ ...t, picked: true }));
      if (!extra.length) return;
      update((s) => ({
        ...s,
        queue: [...s.queue, ...extra],
        _orig: s._orig ? [...s._orig, ...extra] : null,
        index: s.index + 1,
        playing: s.playing || !held,
        seq: s.seq + 1,
      }));
    },

    playNext(tracks) {
      const extra = clean(tracks);
      if (!extra.length) return;
      update((s) => {
        const at = s.index < 0 ? 0 : s.index + 1;
        const queue = s.queue.slice();
        queue.splice(at, 0, ...extra);
        // Under shuffle the title also joins the order un-shuffling goes back
        // to, right after the one that plays: left out, turning the shuffle
        // off dropped it from the queue — and when it was the title PLAYING,
        // swapped it for the first title of the original list.
        let _orig = s._orig;
        if (_orig) {
          const cur = s.index < 0 ? -1 : rowOf(_orig, s.queue[s.index]);
          _orig = _orig.slice();
          _orig.splice(cur < 0 ? _orig.length : cur + 1, 0, ...extra);
        }
        return {
          ...s,
          queue,
          _orig,
          index: s.index < 0 ? 0 : s.index,
          playing: s.index < 0 ? true : s.playing,
        };
      });
      toasts.push("Sera lu ensuite");
    },

    removeAt(i) {
      update((s) => {
        if (i < 0 || i >= s.queue.length) return s;
        const queue = s.queue.slice();
        const [gone] = queue.splice(i, 1);
        // Removed from the order un-shuffling goes back to as well, or turning
        // the shuffle off brought the title back.
        let _orig = s._orig;
        if (_orig) {
          const at = rowOf(_orig, gone);
          if (at >= 0) {
            _orig = _orig.slice();
            _orig.splice(at, 1);
          }
        }
        // Emptied the queue: stop, don't leave playing=true with index -1 (which
        // kept the <audio> element playing a track no longer in the queue while
        // the UI showed "nothing playing").
        if (!queue.length) return { ...s, queue, _orig: null, index: -1, playing: false };
        let index = s.index;
        if (i < s.index) index--;
        else if (i === s.index) index = Math.min(index, queue.length - 1);
        return { ...s, queue, _orig, index };
      });
    },

    // Move the track at `from` so that it ends up at index `to` (both indices
    // into the queue as it is now). The playing track keeps playing: only its
    // index follows, and `seq` is deliberately NOT bumped, or the audio owner
    // would take it for a deliberate navigation and restart the track.
    // Under shuffle `_orig` is left alone: it is the order un-shuffling goes
    // back to, and a hand-made reorder of the shuffled run is not part of it.
    move(from, to) {
      const s = get({ subscribe });
      const n = s.queue.length;
      if (!Number.isInteger(from) || !Number.isInteger(to) || from < 0 || from >= n) return;
      to = Math.max(0, Math.min(n - 1, to));
      // Nothing to do is decided BEFORE touching the store: an update that
      // returns the same state still notifies, and the queue top-up listens.
      if (from === to) return;
      update((cur) => {
        const queue = cur.queue.slice();
        const [t] = queue.splice(from, 1);
        queue.splice(to, 0, t);
        let index = cur.index;
        if (from === index) index = to;
        else if (from < index && to >= index) index--;
        else if (from > index && to <= index) index++;
        return { ...cur, queue, index };
      });
    },

    // Drop everything after the playing track. It also ends the endless
    // continuation: clearing the queue and having a radio refill it five
    // seconds later would be the opposite of what was asked. A new queue
    // (playQueue / shufflePlay) turns it back on.
    // Returns the toast's « Annuler »: while nothing touched the queue since,
    // it puts back exactly what was there (rows, the shuffle's original order,
    // the continuation); once the queue was edited, the cleared rows come back
    // after it, without duplicates, and the edit stands; another queue since, nothing.
    clearUpcoming() {
      let before = null;
      let after = null;
      queueRun++;
      update((s) => {
        const queue = s.index < 0 ? [] : s.queue.slice(0, s.index + 1);
        before = s;
        after = { ...s, queue, _orig: null, autoplay: false };
        return after;
      });
      const gone = before.queue.slice(before.index < 0 ? 0 : before.index + 1);
      if (!gone.length) return () => {};
      let used = false;
      return () => {
        if (used) return;
        used = true;
        const s = get({ subscribe });
        if (s.queue === after.queue && s.index === after.index) {
          update((cur) => ({
            ...cur,
            queue: before.queue,
            _orig: before._orig,
            autoplay: before.autoplay,
          }));
          return;
        }
        // Another queue since (an album played): the cleared rows belong to
        // the one that is gone, they are not grafted onto this one.
        if (s.index < 0 || s.queue[s.index] !== after.queue[after.index]) return;
        const have = new Set(s.queue.map(trackKey));
        const back = gone.filter((t) => !have.has(trackKey(t)));
        update((cur) => ({
          ...cur,
          queue: [...cur.queue, ...back],
          _orig: cur._orig ? [...cur._orig, ...back] : null,
          autoplay: before.autoplay,
        }));
      };
    },

    // Line up the next track and stop there: what a sleep timer set to "end of
    // the track" does when the track ends. Bumping `seq` makes the audio owner
    // load the new source, and playing:false has it wait paused instead of
    // starting it.
    advancePaused() {
      held = true;
      update((s) => {
        if (s.repeat !== "one" && s.index < s.queue.length - 1)
          return { ...s, index: s.index + 1, playing: false, currentTime: 0, seq: s.seq + 1 };
        return { ...s, playing: false };
      });
    },

    // The queue's own advance (a title that ended or failed): nobody's choice,
    // a start still waited for keeps its turn. The person's is skipNext().
    next() {
      let moved = false;
      update((s) => {
        const ns = advance(s);
        if (ns) {
          moved = true;
          return ns;
        }
        // Natural end of the queue: stop. The state change is the contract —
        // crossfade and Flow callers depend on `playing: false` here.
        return { ...s, playing: false };
      });
      return moved ? { moved: true, atEnd: false } : { moved: false, atEnd: true };
    },

    // The user's own "next" button (bar, full-screen players, keyboard,
    // MediaSession, remote). A move is exactly next(); at the last title it must
    // not swallow the tap into a silent pause: it leaves `playing` and `index`
    // alone and bumps atEndSeq, which the audio owner (Player.svelte) answers
    // with a continuation attempt and a "Fin de la file" toast.
    skipNext() {
      chose();
      let moved = false;
      update((s) => {
        const ns = advance(s);
        if (ns) {
          moved = true;
          return ns;
        }
        return { ...s, atEndSeq: (s.atEndSeq || 0) + 1 };
      });
      return moved ? { moved: true, atEnd: false } : { moved: false, atEnd: true };
    },

    prev() {
      chose();
      update((s) => {
        // restart current track if we're past 3s, else go back
        if (s.currentTime > 3) return { ...s, currentTime: 0, seq: s.seq + 1 };
        if (s.index > 0) return { ...s, index: s.index - 1, playing: true, seq: s.seq + 1 };
        return { ...s, currentTime: 0, seq: s.seq + 1 };
      });
    },

    jump(i) {
      chose();
      this.follow(i);
    },

    // The index moved with the audio itself (the native player's own advance,
    // the wrap under repeat « all »): jump() without a choice.
    follow(i) {
      update((s) =>
        i >= 0 && i < s.queue.length
          ? { ...s, index: i, playing: true, seq: s.seq + 1 }
          : s
      );
    },

    toggle() {
      held = latest.playing;
      update((s) => (s.index >= 0 ? { ...s, playing: !s.playing } : s));
    },

    play() {
      held = false;
      update((s) => (s.index >= 0 ? { ...s, playing: true } : s));
    },

    pause() {
      held = true;
      this.halt();
    },

    // The music stopped by itself (the end of the queue, a title that cannot be
    // played): not a pause, a start still waited for plays when it lands.
    halt() {
      update((s) => ({ ...s, playing: false }));
    },

    setProgress(currentTime, duration) {
      update((s) => ({ ...s, currentTime, duration: duration || s.duration }));
    },

    setVolume(volume) {
      savedVolume.set(volume);
      savedMuted.set(false);
      update((s) => ({ ...s, volume, muted: false }));
    },

    toggleMute() {
      update((s) => {
        const muted = !s.muted;
        savedMuted.set(muted);
        return { ...s, muted };
      });
    },

    toggleShuffle() {
      update((s) => {
        const shuffle = !s.shuffle;
        savedShuffle.set(shuffle);
        if (!s.queue.length) return { ...s, shuffle };
        const cur = s.queue[s.index];
        if (shuffle) {
          const _orig = s.queue;
          const queue = [cur, ...shuffled(s.queue.filter((_, i) => i !== s.index))];
          return { ...s, shuffle, queue, index: 0, _orig };
        }
        let base = s._orig || s.queue;
        // Find the playing track by IDENTITY first — an id lookup could point
        // at another copy when the queue holds the same track twice.
        let index = cur ? rowOf(base, cur) : -1;
        if (index < 0 && cur) {
          // The original order does not hold the title that plays. Falling
          // back to index 0 made ANOTHER title the current one, and the audio
          // owner loads whatever is current: the music was cut. The playing
          // title leads instead.
          base = [cur, ...base];
          index = 0;
        }
        index = Math.max(0, index);
        return { ...s, shuffle, queue: base, index, _orig: null };
      });
    },

    cycleRepeat() {
      update((s) => {
        const order = { off: "all", all: "one", one: "off" };
        const repeat = order[s.repeat] || "off";
        savedRepeat.set(repeat);
        return { ...s, repeat };
      });
    },

    flushSession,
  };

  return player;
}

export const player = createPlayer();

function hydrateAccount(store, key, initial) {
  let value = initial;
  const storageKey = scopedKey(key);
  if (storageKey) {
    try {
      const raw = localStorage.getItem(storageKey);
      if (raw !== null) value = JSON.parse(raw);
    } catch {}
  }
  store.set(value);
}
// The session expired: the queue and the position are written as they are now,
// for the same account's next sign-in (lib/account.js).
onAccountSuspend(() => player.flushSession());
// What is laid OVER the shell (App.svelte mounts it beside the sign-in screen
// too) is the account's that is leaving: its toasts, its open sheet, its menu.
onSessionEnd(() => {
  toasts.clear();
  for (const sheet of [remoteSheet, devicesSheet, partySheet]) sheet.set(false);
  for (const sheet of [
    screenSheet,
    shareSheet,
    creditsSheet,
    replaceSheet,
    genreBulkSheet,
    genreTagSheet,
    exportSheet,
    transcriptExportSheet,
    contextMenu,
    playlistPicker,
    folderSheet,
    moveToFolder,
  ])
    sheet.set(null);
});
onOwnerChange(() => {
  player.resetForAccount();
  hydrateAccount(recent, "recent.tracks", []);
  hydrateAccount(lastPlaylist, "playlist.lastUsed", null);
  hydrateAccount(podcastSpeeds, "podcast.speeds", {});
});

// Flush the session at every "last reliable moment" of the page lifecycle:
// backgrounding (Android may kill the tab without any further event), the
// page-freeze that precedes it, and an outright close/navigation. This is
// what makes the position/queue survive the OS reclaiming a paused player.
if (typeof document !== "undefined") {
  document.addEventListener("visibilitychange", () => {
    logInfo("page", "visibilitychange -> " + document.visibilityState, null, { important: true });
    if (document.visibilityState === "hidden") player.flushSession();
  });
  window.addEventListener("hashchange", () => {
    logInfo("nav", location.hash || "#/");
  });
  logInfo("nav", "start at " + (location.hash || "#/"));
  window.addEventListener("pagehide", () => {
    logInfo("page", "pagehide", null, { important: true });
    player.flushSession();
    flushLog();
  });
  // Page Lifecycle API (Chrome): fired right before a hidden tab is frozen.
  document.addEventListener("freeze", () => {
    logInfo("page", "freeze", null, { important: true });
    player.flushSession();
    flushLog();
  });
}

export const current = derived(player, ($p) =>
  $p.index >= 0 && $p.index < $p.queue.length ? $p.queue[$p.index] : null
);

// Lightweight stores that only change on track/play-state changes — NOT on every
// timeupdate. Track rows subscribe to these instead of the whole player store,
// so long lists (e.g. thousands of favorites) don't re-render 4×/second.
export const currentId = derived(current, ($c) => trackKey($c));
export const playing = derived(player, ($p) => $p.playing);
