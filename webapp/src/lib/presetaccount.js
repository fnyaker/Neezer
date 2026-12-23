// The presets of the account, on this device: when to ask, when to send. The
// rules are `presetsync.js`; the card only touches `fxPresets`, as before.
//
// One request when the screen opens (a read, or the waiting changes, whose answer
// is the list), one per change after a pause, nothing on a screen nobody opens.
// Offline, the change waits on the device and leaves when the network is back.
import { get } from "svelte/store";
import { api } from "./api.js";
import { online } from "./net.js";
import { REMOTE } from "./remote/mode.js";
import { fxPresets, toasts, user } from "./stores.js";
import { forUser, merged, note, outgoing, unsent } from "./presetsync.js";

export const SYNC_KEY = "fx.presetsSync";
const SETTLE_MS = 1200;

let state = null;
let started = false;
let running = null;
let again = false;
let timer = 0;

function read() {
  try {
    return JSON.parse(localStorage.getItem(SYNC_KEY));
  } catch {
    return null;
  }
}
function keep(next) {
  state = next;
  try {
    localStorage.setItem(SYNC_KEY, JSON.stringify(next));
  } catch {
    /* a full storage: the account is asked again at the next visit */
  }
}

/** Follow the presets, the account and the network from now on. */
export function start() {
  if (started || REMOTE) return;
  started = true;
  const listOf = () => (Array.isArray(get(fxPresets)) ? get(fxPresets) : []);
  user.subscribe((u) => {
    if (!u?.id) return;
    const got = forUser(state || read(), listOf(), String(u.id));
    keep(got.state);
    if (got.list !== get(fxPresets)) fxPresets.set(got.list);
    keep(note(state, listOf(), Date.now()));
  });
  fxPresets.subscribe(() => {
    if (!state?.user) return;
    keep(note(state, listOf(), Date.now()));
    if (!unsent(state)) return;
    clearTimeout(timer);
    timer = setTimeout(sync, SETTLE_MS);
  });
  online.subscribe((up) => {
    if (up && state?.user && unsent(state)) sync();
  });
}

/** Exchange with the account once; a change made meanwhile goes right after. */
export function sync() {
  if (REMOTE || !state?.user) return Promise.resolve();
  if (running) {
    again = true;
    return running;
  }
  clearTimeout(timer);
  const sent = state;
  const list = get(fxPresets);
  const rows = outgoing(sent, Array.isArray(list) ? list : []);
  running = (rows ? api.soundPresetsPut(rows) : api.soundPresets())
    .then((answer) => {
      if (!answer || !Array.isArray(answer.presets) || state?.user !== sent.user) return;
      const got = merged(state, get(fxPresets) || [], answer, sent);
      keep(got.state);
      if (JSON.stringify(got.list) !== JSON.stringify(get(fxPresets))) fxPresets.set(got.list);
      if (answer.refused?.length && answer.presets.length >= answer.limit)
        toasts.push(`Ton compte garde ${answer.limit} préréglages au plus : le reste demeure sur cet appareil.`);
    })
    // Offline, or a server from before the account had presets: they wait here.
    .catch(() => {})
    .finally(() => {
      running = null;
      if (again) {
        again = false;
        if (unsent(state)) sync();
      }
    });
  return running;
}
