// The controlling side of a remote control: this page drives somebody else's
// player, through the same app.
//
// Nothing on screen knows. The player store is the one every view already
// reads and writes; on a remote control its methods are rebound to SEND what
// they would have done (commands.js#commandFor) while still doing it locally
// at once, so a tap answers instantly. The controlled player's state comes
// back about once a second and REPLACES the local view — except while a
// command of ours has not landed yet (the server echoes the last one the
// player ran, `ack`), which is what keeps a tap from flickering back for the
// half-second it takes to arrive. The position runs locally on the player's
// own line (a position at a server instant), extrapolated four times a second,
// so the seek bar moves as smoothly as it does over local audio.
//
// It resumes on its own. A dropped network, a sleeping phone, a server
// restart, the controlled player going away for a minute: the loop keeps
// asking, less and less often up to a few seconds, and asks at once when the
// browser says the network is back or the page is shown again. Commands are
// never queued across an outage — a pause pressed a minute ago is not what
// anyone wants when the link comes back — so a tap while offline says so.

import { trackKey } from "../trackkey.js";
import { writable, get } from "svelte/store";
import { player, current, seekTo, setPlaybackStatus, toasts } from "../stores.js";
import { beginTrack, audioReady } from "../ladder.js";
import { onRemoteEnded } from "../api.js";
import { logInfo } from "../log.js";
import { REMOTE, atLeast, forgetRemote, reloadHome } from "./mode.js";
import { MAX_ADD, commandFor, opLevel, playableId } from "./commands.js";
import { mirroredEntries, sameValue } from "./settings.js";
import { wire } from "./wire.js";
import { deviceId } from "./device.js";

const POLL_MS = 1000;
const POLL_FAST_MS = 300; // just after a command: show its effect promptly
const POLL_HIDDEN_MS = 5000;
const FAST_WINDOW_MS = 3000;
const ACK_WAIT_MS = 2500; // how long a local, optimistic view is held
const RETRY_MAX_MS = 8000;
const TICK_MS = 250;

/**
 * What the banner shows. `phase`: connecting | live | reconnecting | ended.
 * `online`: whether the controlled player itself is reachable.
 */
export const remoteStatus = writable({
  phase: "connecting",
  online: false,
  level: REMOTE ? REMOTE.level : null,
  owner: REMOTE ? REMOTE.owner : "",
  device: REMOTE ? REMOTE.device : "",
  label: REMOTE ? REMOTE.label : "",
  restored: null,
  since: Date.now(),
});

// Every player-store verb a screen calls that commands.js#commandFor can put
// on the wire. A verb left out of this list still runs on the LOCAL store, so
// the controller's picture changes for a second and the player being driven
// never hears of it: `skipNext` (every « Suivant » button), `move` (the queue's
// handle) and `clearUpcoming` (« Vider ») were in that case.
// test/audit-remote.test.mjs holds the list to what the screens call.
const METHODS = [
  "playQueue",
  "playTrack",
  "shufflePlay",
  "addToQueue",
  "extend",
  "autoExtend",
  "playNext",
  "removeAt",
  "move",
  "clearUpcoming",
  "next",
  "skipNext",
  "prev",
  "jump",
  "toggle",
  "play",
  "pause",
  "setVolume",
  "toggleMute",
  "toggleShuffle",
  "cycleRepeat",
];
// Methods whose local effect lands on another track: the position restarts.
const MOVES = new Set(["playQueue", "playTrack", "shufflePlay", "next", "skipNext", "jump", "autoExtend"]);
/** The rebound verbs, for the test that holds them to what the screens call. */
export const REBOUND = METHODS;

let started = false;
let ended = false;
let pollTimer = null;
let tickTimer = null;
let failures = 0;
let qv = null;
let sv = null;
let anchor = null; // {p, t (server ms), playing, duration}
let skew = 0; // server clock minus this one, ms
let pending = { seq: 0, at: 0 };
let fastUntil = 0;
let applyingSettings = false;
let settingsReady = false;
let known = {}; // the controlled player's settings, as last received
const orig = {};

const serverNow = () => Date.now() + skew;

// Which of the account's own devices this page drives ({device, name}), or
// null: a link's session, whose player the server already knows. `onEnd` is
// told when that player lets go (lib/remote/driving.js).
let own = null;
let onEnd = null;
const undo = []; // what stopController() has to undo
/** Names the player in a request; nothing on a link's own session. */
const aim = () => (own ? { device: own.device, from: deviceId() } : {});
const aimQuery = () =>
  own ? `&device=${encodeURIComponent(own.device)}&from=${encodeURIComponent(deviceId())}` : "";

/** The state read that takes control of one of the account's own devices: it
 * sends that player nothing. Also what tells it is reachable at all. */
export const attach = (device) =>
  wire(
    `/api/remote/state?sv=&attach=1&device=${encodeURIComponent(device)}&from=${encodeURIComponent(deviceId())}`,
    { timeout: 6000 }
  );

export function startController(target = null, ended_ = null) {
  if (started || (!REMOTE && !target)) return;
  started = true;
  ended = false;
  own = target;
  onEnd = ended_;
  failures = posted = 0;
  qv = sv = anchor = faultSeen = reading = asked = null;
  queue = [];
  pending = { seq: 0, at: 0 };
  settingsReady = false;
  known = {};
  remoteStatus.set({
    phase: "connecting",
    online: !!own,
    waking: !!own,
    level: own ? "admin" : REMOTE.level,
    owner: own ? "" : REMOTE.owner,
    device: own ? own.name : REMOTE.device,
    label: own ? "" : REMOTE.label,
    restored: null,
    since: Date.now(),
  });
  rebindPlayer();
  undo.push(watchSeek(), watchTrack(), ...watchSettings());
  if (!own) onRemoteEnded(end);
  const shown = () => {
    if (!document.hidden) pollAfresh();
  };
  window.addEventListener("online", pollAfresh);
  document.addEventListener("visibilitychange", shown);
  undo.push(() => {
    window.removeEventListener("online", pollAfresh);
    document.removeEventListener("visibilitychange", shown);
  });
  tickTimer = setInterval(tick, TICK_MS);
  poll();
  const whose = own ? "one of our own players" : `${REMOTE.owner}'s player (${REMOTE.level})`;
  logInfo("remote", `controlling ${whose}`, own ? own.name : REMOTE.device, { important: true });
}

/** Stops driving one of the account's own devices: the player store's verbs
 * are this page's again. The caller puts its queue back. */
export function stopController(tell = true) {
  if (!started || !own) return;
  const mine = aim();
  halt();
  while (undo.length) undo.pop()();
  for (const name of [...METHODS, "flushSession"]) player[name] = orig[name];
  started = false;
  own = onEnd = null;
  setPlaybackStatus("idle");
  if (tell) wire("/api/remote/leave", { method: "POST", body: JSON.stringify(mine), timeout: 6000 });
}

// -- the player store, rebound --------------------------------------------------

function rebindPlayer() {
  for (const name of [...METHODS, "flushSession"]) orig[name] = player[name];
  // playTrack calls this.playQueue: locally it must reach the ORIGINAL, or the
  // one tap would be sent twice.
  const local = {};
  for (const name of METHODS) local[name] = orig[name].bind(player);
  local.playTrack = (track, context) => local.playQueue([track], 0, context);
  for (const name of METHODS) {
    player[name] = (...args) => {
      const before = get(player);
      const cmd = commandFor(name, args, before);
      if (!cmd) return undefined;
      if (!atLeast(opLevel(cmd.op, cmd.args))) {
        refuse();
        return undefined;
      }
      const out = local[name](...args);
      afterLocal(name, before);
      const told = send(cmd);
      return name === "clearUpcoming" ? putBack(before, local, told) : out;
    };
  }
  // Nothing of the controlled player's is ever saved on this device.
  player.flushSession = () => {};
}

// « Annuler » on « File vidée ». The store's own would only put the picture back:
// the player being driven gets the rows again, in the order it had them. Once;
// not once this page let that player go (they would land in its own queue), nor
// behind another title than the one they followed (that queue is gone).
function putBack(before, local, told) {
  let gone = before.queue.slice(before.index + 1);
  const playing = trackKey(before.queue[before.index]);
  const whose = own;
  return async () => {
    const s = get(player);
    const rows = gone;
    gone = [];
    if (!started || ended || own !== whose || s.index < 0 || trackKey(s.queue[s.index]) !== playing) return;
    const have = new Set(s.queue.map(trackKey));
    const back = rows.filter((t) => playableId(t) && !have.has(trackKey(t)));
    local.extend(back);
    // One after the other, the clearing first: two at once could land in the
    // wrong order.
    if (!(await told)) return;
    for (let i = 0; i < back.length; i += MAX_ADD) {
      const cmd = commandFor("extend", [back.slice(i, i + MAX_ADD)]);
      if (own !== whose || !(await post(cmd))) return;
    }
  };
}

// Re-anchor the local line on what the tap just did, so the extrapolation
// runs from where the user now expects it to be.
function afterLocal(name, before) {
  const s = get(player);
  const moved = MOVES.has(name) && (s.index !== before.index || s.queue !== before.queue);
  if (moved) {
    const t = s.queue[s.index];
    player.setProgress(0, (t && t.duration) || 0);
  }
  const now = get(player);
  anchor = {
    p: moved ? 0 : now.currentTime || 0,
    t: serverNow(),
    playing: !!now.playing,
    duration: now.duration || 0,
  };
}

function refuse() {
  toasts.push(
    REMOTE && REMOTE.level === "queue"
      ? "Ce lien ne permet que la lecture et la file d'attente"
      : "Ce lien est en lecture seule",
    "info"
  );
}

// -- sending -------------------------------------------------------------------

// A drag on the seek bar or the volume slider fires dozens of inputs a second;
// only the last one of each burst is worth a request.
const COALESCE_MS = 150;
const coalesced = new Map(); // op -> {timer, cmd}
// These leave the title a held seek was meant for: sent after them, it would
// move the next one instead.
const LEAVES = new Set(["next", "prev", "jump", "play_queue", "shuffle_play"]);

function send(cmd) {
  fastUntil = Date.now() + FAST_WINDOW_MS;
  if (cmd.op === "seek" || cmd.op === "volume") {
    const c = coalesced.get(cmd.op);
    if (c) {
      c.cmd = cmd;
      return;
    }
    const entry = { cmd, timer: null };
    entry.timer = setTimeout(() => {
      coalesced.delete(cmd.op);
      post(entry.cmd);
    }, COALESCE_MS);
    coalesced.set(cmd.op, entry);
    // Hold the local view from the first input of the burst.
    pending = { seq: Number.MAX_SAFE_INTEGER, at: Date.now() };
    return;
  }
  if (LEAVES.has(cmd.op) && coalesced.has("seek")) {
    clearTimeout(coalesced.get("seek").timer);
    coalesced.delete("seek");
  }
  return post(cmd);
}

let posted = 0; // the commands sent so far

async function post(cmd) {
  const number = ++posted;
  pending = { seq: Number.MAX_SAFE_INTEGER, at: Date.now() };
  const r = await wire("/api/remote/cmd", {
    method: "POST",
    body: JSON.stringify({ ...cmd, ...aim() }),
    timeout: 6000,
  });
  if (ended) return;
  if (r.ok && r.data && r.data.seq) {
    // Only the LAST command says what the view waits for: with « Suivant » twice,
    // the first one's answer let the player's state after ONE skip put the title
    // of the second back.
    if (number === posted && !coalesced.size) pending = { seq: r.data.seq, at: Date.now() };
    schedulePoll(POLL_FAST_MS);
    return true;
  }
  // Whatever went wrong, the controlled player's own state is the truth: drop
  // the local view at the next read.
  if (number === posted) pending = { seq: 0, at: 0 };
  if (r.status === 401 && r.data && r.data.error === "remote ended") return end(r.data.restored);
  if (own && (r.status === 401 || r.status === 410)) return end(null, r.status);
  if (r.status === 409) toasts.push("Le lecteur est injoignable pour l'instant", "error");
  else if (r.status === 403) refuse();
  else if (r.network) toasts.push("Connexion perdue — l'action n'a pas été envoyée", "error");
  else toasts.push("Action refusée par le lecteur", "error");
  pollNow();
}

function watchSeek() {
  // Every view seeks through `seekTo` (the engine's inbox on a local player).
  // Here it is the controller's: move the local line, send the position.
  return seekTo.subscribe((t) => {
    if (t == null || ended) return;
    seekTo.set(null);
    const d = get(player).duration || 0;
    const at = Math.max(0, d ? Math.min(+t, d) : +t);
    player.setProgress(at, d);
    anchor = { ...(anchor || {}), p: at, t: serverNow(), playing: get(player).playing, duration: d };
    send({ op: "seek", args: { t: at } });
  });
}

// What waits on "the audio of this track is under way" (lib/ladder.js: the
// lyrics) waits on the element Player.svelte drives — which a remote control
// never mounts. There is no audio here to race, so each track is ready the
// moment it is the current one. A queue-only link reads no lyrics at all.
function watchTrack() {
  if (!atLeast("read")) return () => {};
  let id = null;
  return current.subscribe((t) => {
    const next = trackKey(t);
    if (next === id) return;
    id = next;
    beginTrack(next);
    if (next) audioReady(next);
  });
}

function watchSettings() {
  return mirroredEntries().map(([key, store]) =>
    store.subscribe((value) => {
      if (applyingSettings || !settingsReady || ended) return;
      if (!(key in known) || sameValue(value, known[key])) return;
      const cmd = { op: "set", args: { key, value } };
      if (!atLeast(opLevel("set", cmd.args))) {
        // Put it back: this link cannot change that setting.
        applyingSettings = true;
        store.set(known[key]);
        applyingSettings = false;
        refuse();
        return;
      }
      known = { ...known, [key]: value };
      send(cmd);
    })
  );
}

// -- reading -------------------------------------------------------------------

// ONE read at a time: two answers on a slow link could land in the wrong order,
// and the older one put back what the person had just changed. A read asked for
// meanwhile (every tap asks for one) follows the one under way.
let reading = null; // the read under way
let asked = null; // ms: the soonest read asked for since it left

function schedulePoll(ms) {
  if (ended) return;
  if (reading) {
    asked = Math.min(asked ?? ms, ms);
    return;
  }
  clearTimeout(pollTimer);
  pollTimer = setTimeout(poll, ms);
}

function pollNow() {
  if (!ended) schedulePoll(0);
}

/** The link is new (back online, page shown again): a read left on the old one may
 * hang until its timeout, so it is dropped rather than waited for. */
function pollAfresh() {
  reading = asked = null;
  pollNow();
}

async function poll() {
  pollTimer = null;
  if (ended) return;
  const mine = (reading = {});
  const stale = () => ended || reading !== mine;
  let next = POLL_MS;
  try {
    next = await read(stale);
  } finally {
    if (!stale()) {
      const sooner = asked;
      reading = asked = null;
      schedulePoll(sooner === null ? next : Math.min(next, sooner));
    }
  }
}

/** Reads the controlled player once; answers when to read again, in ms. */
async function read(stale) {
  const t0 = Date.now();
  const r = await wire(`/api/remote/state?sv=${encodeURIComponent(sv ?? "")}${aimQuery()}`, { timeout: 6000 });
  const t1 = Date.now();
  if (stale()) return;
  if (own && [401, 404, 410].includes(r.status)) return end(null, r.status);
  if (r.status === 401) return end(r.data && r.data.error === "remote ended" ? r.data.restored : null);
  if (!r.ok || !r.data) {
    failures += 1;
    remoteStatus.update((s) => ({ ...s, phase: "reconnecting" }));
    asked = null; // the link is down: the back-off decides, not the taps
    return Math.min(RETRY_MAX_MS, 500 * 2 ** Math.min(failures, 4));
  }
  failures = 0;
  const d = r.data;
  // The server's clock, to the round trip: good to well under the tenth of a
  // second a seek bar can show.
  if (typeof d.now === "number") skew = d.now - (t0 + t1) / 2;
  remoteStatus.update((s) => ({
    ...s,
    phase: "live",
    online: !!d.online,
    waking: !!d.waking,
    screen: !!d.screen,
    blocked: !!(d.state && d.state.blocked),
    level: d.remote ? d.remote.level : s.level,
    label: d.remote ? d.remote.label : s.label,
    device: d.remote && d.remote.device ? d.remote.device : s.device,
  }));
  if (d.settings) applySettings(d.settings, d.sv);
  if (d.state) {
    if (d.state.qv !== qv) await loadQueue(d.state.qv, stale);
    if (stale()) return;
    applyState(d.state, d.ack || 0);
  }
  const hidden = typeof document !== "undefined" && document.hidden;
  return hidden ? POLL_HIDDEN_MS : Date.now() < fastUntil ? POLL_FAST_MS : POLL_MS;
}

let queue = [];
async function loadQueue(want, stale) {
  const r = await wire(`/api/remote/queue?${aimQuery().slice(1)}`, { timeout: 10000 });
  if (stale()) return;
  if (!r.ok || !r.data || !Array.isArray(r.data.queue)) return;
  queue = r.data.queue;
  qv = r.data.qv;
  if (qv !== want) qv = null; // moved again under us: read it once more next time
}

function applyState(st, ack) {
  // Our own tap is still on its way: keep showing what it did.
  if (pending.seq > ack && Date.now() - pending.at < ACK_WAIT_MS) return;
  pending = { seq: 0, at: 0 };
  anchor = { p: st.p || 0, t: st.t || serverNow(), playing: !!st.playing, duration: st.duration || 0 };
  let q = queue;
  let index = st.index;
  if (qv !== st.qv) {
    // That queue did not load. The rows on screen stay while they still name the
    // playing title; otherwise the title shows alone, or its index would mark a
    // row of the previous queue as playing.
    q = get(player).queue;
    if (st.track && trackKey(q[index]) !== trackKey(st.track)) {
      q = [st.track];
      index = Math.min(index, 0);
    }
  }
  player.update((s) => {
    const was = s.queue[s.index];
    const now = q[index];
    const changed = trackKey(was) !== trackKey(now);
    return {
      ...s,
      queue: q,
      index,
      playing: !!st.playing,
      currentTime: position(),
      duration: st.duration || (now && now.duration) || 0,
      volume: st.volume,
      muted: !!st.muted,
      shuffle: !!st.shuffle,
      repeat: st.repeat || "off",
      context: st.context || null,
      seq: changed ? s.seq + 1 : s.seq,
    };
  });
  setPlaybackStatus(st.status || "idle");
  sayFault(st.fault);
}

// The player gave up on a title (its own toast is on ITS screen): say it here
// too, once per fault. The first state read only sets the mark, so joining
// never replays a failure from before.
let faultSeen = null;
function sayFault(f) {
  const n = f && typeof f.n === "number" ? f.n : 0;
  if (faultSeen !== null && n && n !== faultSeen && typeof f.text === "string" && f.text)
    toasts.push(f.text, "error");
  faultSeen = n;
}

function applySettings(settings, version) {
  applyingSettings = true;
  try {
    for (const [key, store] of mirroredEntries()) {
      if (!(key in settings)) continue;
      if (!sameValue(get(store), settings[key])) store.set(settings[key]);
    }
  } finally {
    applyingSettings = false;
  }
  known = { ...settings };
  sv = version;
  settingsReady = true;
}

function position() {
  if (!anchor) return 0;
  const p = anchor.p + (anchor.playing ? (serverNow() - anchor.t) / 1000 : 0);
  return anchor.duration ? Math.max(0, Math.min(anchor.duration, p)) : Math.max(0, p);
}

function tick() {
  if (ended || !anchor || !anchor.playing) return;
  const s = get(player);
  player.setProgress(position(), s.duration);
}

// -- ending --------------------------------------------------------------------

function halt() {
  ended = true;
  clearTimeout(pollTimer);
  clearInterval(tickTimer);
  for (const c of coalesced.values()) clearTimeout(c.timer);
  coalesced.clear();
}

function end(restored, status = 0) {
  if (ended) return;
  halt();
  if (own) {
    if (onEnd) onEnd(status);
    return;
  }
  forgetRemote();
  player.update((s) => ({ ...s, playing: false }));
  remoteStatus.update((s) => ({ ...s, phase: "ended", online: false, restored: restored || null }));
  logInfo("remote", "control ended", restored ? restored.name : null, { important: true });
}

/** Stop driving and hand the browser back its own account, if it had one. */
export async function leaveRemote() {
  let restored = null;
  try {
    const r = await wire("/api/remote/leave", { method: "POST", body: "{}" });
    restored = r.data && r.data.restored;
  } finally {
    forgetRemote();
    reloadHome();
  }
}

export { reloadHome };

export const remoteController = { poll: pollNow };
