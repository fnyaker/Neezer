// The sleep timer: stop the music after a while, or at the end of the track.
//
// Two shapes, one store:
//   { kind: "minutes", minutes, endsAt }  — a wall-clock deadline
//   { kind: "track" }                     — when the playing track ends
//
// The deadline is compared with Date.now(), never counted down in ticks: a
// page that is throttled, frozen or asleep for a while (which is what a phone
// on a bedside table is) still ends up where the clock says it should. The
// last SLEEP_FADE_MS bring the volume down instead of cutting it — through
// `sleepFade`, a multiplier the audio owner applies on top of the volume, so
// the user's own level is never touched and never has to be put back.
//
// When it fires the player is PAUSED, not stopped: the queue and the position
// are where they were, and one tap on play resumes.
//
// That tap, within SLEEP_REARM_MS of the stop, sets the same timer again: who
// presses play half asleep wants the music to stop by itself again, not to set
// the timer a second time in the dark (Pocket Casts' « Auto Restart Sleep
// Timer », same five minutes). A toast says so; « Désactiver » is one tap away.
// Later than that, play is just play.
import { writable, get } from "svelte/store";
import { player, toasts } from "./stores.js";

export const SLEEP_CHOICES = [5, 10, 15, 30, 45, 60, 90]; // minutes
export const SLEEP_FADE_MS = 15000;
export const SLEEP_REARM_MS = 5 * 60000;

/** "30 minutes", "1 heure", "1 h 30": a choice, said the way the menu says it. */
export function sleepName(m) {
  if (m < 60) return `${m} minutes`;
  if (m === 60) return "1 heure";
  return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, "0")}`;
}

/** null, or the timer that is running. */
export const sleepTimer = writable(null);
/** 0..1, what the audio owner multiplies the volume by. */
export const sleepFade = writable(1);

let tick = null;
// The deadline's SECOND clock: the player store, which the playing audio
// updates about four times a second for as long as it plays. A backgrounded
// page's timers are throttled to once a minute and then not run at all, so the
// interval alone let the music run past the deadline (and skipped the fade)
// exactly where the timer is used: a phone left on a bedside table.
let unwatch = null;

function halt() {
  if (tick !== null) clearInterval(tick);
  tick = null;
  if (unwatch) unwatch();
  unwatch = null;
  forgetRearm();
}

// The timer that just stopped the music, waiting for a play to set it again.
let unrearm = null;
function forgetRearm() {
  if (unrearm) unrearm();
  unrearm = null;
}
function offerRearm(timer) {
  const at = Date.now();
  let first = true;
  const stop = player.subscribe((s) => {
    if (first) return void (first = false);
    if (!s.playing) return;
    forgetRearm();
    if (Date.now() - at > SLEEP_REARM_MS) return;
    if (timer.kind === "minutes") sleepIn(timer.minutes);
    else sleepAtTrackEnd();
    toasts.push(
      `Minuteur relancé : ${timer.kind === "minutes" ? sleepName(timer.minutes) : "fin du titre"}`,
      "info"
    );
  });
  unrearm = stop;
}

/** The gain for `left` ms still to go: 1 before the fade, 0 at the end. */
export function fadeAt(left) {
  if (left >= SLEEP_FADE_MS) return 1;
  if (left <= 0) return 0;
  // Amplitude squared: what the ear hears as an even ramp down.
  const x = left / SLEEP_FADE_MS;
  return x * x;
}

function fire() {
  const t = get(sleepTimer);
  halt();
  sleepTimer.set(null);
  player.pause();
  if (t) offerRearm(t);
  // Put the level back only once the element is really paused, or the last
  // instant of the track comes back at full volume.
  setTimeout(() => sleepFade.set(1), 400);
}

function step(now = Date.now()) {
  const t = get(sleepTimer);
  if (!t || t.kind !== "minutes") return halt();
  const left = t.endsAt - now;
  if (left <= 0) return fire();
  const g = fadeAt(left);
  if (g !== get(sleepFade)) sleepFade.set(g);
}

export function cancelSleep() {
  halt();
  sleepTimer.set(null);
  sleepFade.set(1);
}

/** Stop in `minutes` minutes. */
export function sleepIn(minutes, now = Date.now()) {
  halt();
  sleepFade.set(1);
  sleepTimer.set({ kind: "minutes", minutes, endsAt: now + minutes * 60000 });
  tick = setInterval(step, 250);
  // step() is a store read and a subtraction; fire() halts first, so the
  // pause it makes does not come back in here.
  let first = true;
  unwatch = player.subscribe(() => {
    if (first) first = false; // the subscription's own first call
    else step();
  });
}

/** Stop when the playing track ends (and line up the next one). */
export function sleepAtTrackEnd() {
  halt();
  sleepFade.set(1);
  sleepTimer.set({ kind: "track" });
}

/** Is the player going to stop where the current track ends? Read by what
 *  would otherwise hand over early (the crossfade, the silence trim). */
export function sleepStopsAtTrackEnd() {
  const t = get(sleepTimer);
  return !!t && t.kind === "track";
}

/**
 * The current track has ended: if that is what the timer was waiting for,
 * spend it — line the next track up, paused — and say so.
 */
export function finishSleepAtTrackEnd() {
  if (!sleepStopsAtTrackEnd()) return false;
  cancelSleep();
  player.advancePaused();
  offerRearm({ kind: "track" });
  return true;
}

/** "12 min", "45 s": what is left, for the button. */
export function leftLabel(t, now = Date.now()) {
  if (!t) return "";
  if (t.kind === "track") return "fin du titre";
  // Never more than was asked for: a reading taken a moment before the timer
  // was set (a stale `now`) must not say "6 min" for a 5 minute timer.
  const ms = Math.min(t.minutes * 60000, Math.max(0, t.endsAt - now));
  if (ms >= 60000) return Math.ceil(ms / 60000) + " min";
  return Math.max(1, Math.ceil(ms / 1000)) + " s";
}
