// Where each playlist was left: the title, its place in the list, the second.
//
// The server keeps it per person (neezer/webui/playlist_marks.py), so the way
// back works from another device; this device keeps its own copy at once, so it
// works offline and after a tab that was killed. The latest of the two wins.
//
// Nothing is sent while music simply goes on: the `/listen` of every change of
// title already moves the server's bookmark. One PUT leaves when the music
// stops for good (a pause that lasts, another queue, the page going away), and
// only when it says more than the server knows.
//
// A shuffled listening has no place in the list: it neither reads nor moves it.
import { get, writable } from "svelte/store";
import { api } from "./api.js";
import { activeOwner, onOwnerChange, scopedKey } from "./account.js";
import { isLocalId } from "./format.js";
import { online, reconnectedAt } from "./net.js";
import { REMOTE } from "./remote/mode.js";
import { player, resumePlaylists } from "./stores.js";
import { trackKey } from "./trackkey.js";

const KEY = "playlist.marks";
const MAX = 200; // playlists remembered on the device, the oldest go first
const STEP = 10; // seconds of music between two writes on the device
const TAIL = 10; // this close to its end, a title gives way to the next one
const HEAD = 15; // the first seconds of the first title are not worth a resume
const PAUSE_MS = 3000; // a pause shorter than this is not a stop
const MAX_SENDS = 10; // what one reconnection may send

// { [playlistId]: { id, place, t, at, sent } }: `at` in epoch ms, `sent` the
// second the server is known to hold for this very title (-1: none).
let marks = load();
/** Moves whenever a mark does: what a page's « Reprendre » is derived from. */
export const marksMoved = writable(0);

function load() {
  try {
    const kept = JSON.parse(localStorage.getItem(scopedKey(KEY)) || "{}");
    return kept && typeof kept === "object" && !Array.isArray(kept) ? kept : {};
  } catch {
    return {};
  }
}

function keep(plId, mark) {
  if (mark) marks[plId] = mark;
  else delete marks[plId];
  const all = Object.entries(marks);
  if (all.length > MAX) marks = Object.fromEntries(all.sort((a, b) => b[1].at - a[1].at).slice(0, MAX));
  try {
    const key = scopedKey(KEY);
    if (key) localStorage.setItem(key, JSON.stringify(marks));
  } catch {
    /* a full storage loses the device's copy: the server has its own */
  }
  marksMoved.update((n) => n + 1);
}

/** The server's bookmark, as `GET /playlist/<id>` carries it (`resume`). */
export function heardFromServer(plId, resume) {
  const mine = marks[plId];
  if (!resume || (mine && mine.at > resume.at)) return;
  keep(plId, { id: resume.id, place: resume.place, t: resume.position, at: resume.at, sent: resume.position });
}

/**
 * Where a mark falls in the list as it is NOW: `{ index, at }`, or null when
 * the list starts from its top. The title may have moved (its copy nearest to
 * where it was), have left (what took its place), or be past the end: heard
 * through. Same rule as nz-core `playlist/resume.rs`.
 */
export function whereLeft(mark, tracks) {
  if (!mark || !tracks?.length) return null;
  let index = -1;
  if (mark.id)
    tracks.forEach((t, i) => {
      if (trackKey(t) !== mark.id) return;
      if (index < 0 || Math.abs(i - mark.place) < Math.abs(index - mark.place)) index = i;
    });
  let at = index < 0 ? 0 : mark.t;
  if (index < 0) index = mark.place;
  if (index >= tracks.length) return null;
  const length = tracks[index].duration || 0;
  if (length && at >= length - TAIL) {
    at = 0;
    if (++index >= tracks.length) return null;
  }
  return index === 0 && at < HEAD ? null : { index, at };
}

/** Where « Reprendre » goes on, or null (switched off, nothing kept, heard through). */
export function resumePoint(plId, tracks) {
  return get(resumePlaylists) ? whereLeft(marks[plId], tracks) : null;
}

/** What the person's own shuffle of the list forgets, and gives back on undo. */
export function takeMark(plId) {
  const mark = marks[plId] || null;
  keep(plId, null);
  return mark;
}
export function giveMark(plId, mark) {
  if (!mark) return;
  keep(plId, { ...mark, at: Date.now(), sent: -1 });
  send(plId);
}

// -- following the player ------------------------------------------------------

function reading(s) {
  const c = s.context;
  const track = s.queue[s.index];
  if (c?.kind !== "playlist" || s.shuffle || !track || !isLocalId(c.id)) return null;
  return { plId: String(c.id), track };
}

let last = null; // { plId, key, index, t, playing } of the last look at the player
let pauseTimer = null;

function note(s, { plId, track }, seconds) {
  const t = Math.floor(seconds || 0);
  const length = track.duration || s.duration || 0;
  const over = length > TAIL && t >= length - TAIL;
  const next = over ? s.queue[s.index + 1] : track;
  const id = next ? trackKey(next) : null;
  const known = marks[plId];
  const same = known && known.id === id;
  keep(plId, {
    id,
    place: over ? s.index + 1 : s.index,
    t: over ? 0 : t,
    at: Date.now(),
    // A title reached by itself is known to the server through its /listen.
    sent: same ? known.sent : get(online) ? 0 : -1,
  });
}

function follow(s) {
  // « Appareils »: the player driven keeps the bookmark, this one says where
  // its own music stopped and nothing more.
  const now = player.isLent() ? null : reading(s);
  if (last && (!now || now.plId !== last.plId)) {
    settle();
    last = null;
  }
  if (!now) return;
  const key = trackKey(now.track);
  const moved = !last || last.key !== key || last.index !== s.index;
  const stopped = last?.playing && !s.playing;
  // A queue given back after a restart is where it was, not a new position.
  if (!last && !s.playing) {
    last = { plId: now.plId, key, index: s.index, t: s.currentTime, playing: false };
    return;
  }
  // A title just chosen still wears the time of the one before it.
  const t = !moved ? s.currentTime : s.startAt?.seq === s.seq ? s.startAt.at : last ? 0 : s.currentTime;
  if (moved || stopped || Math.abs(t - last.t) >= STEP) {
    last = { plId: now.plId, key, index: s.index, t, playing: s.playing };
    note(s, now, t);
  }
  last.playing = s.playing;
  if (stopped) {
    clearTimeout(pauseTimer);
    pauseTimer = setTimeout(settle, PAUSE_MS);
  } else if (s.playing && pauseTimer) {
    clearTimeout(pauseTimer);
    pauseTimer = null;
  }
}

/** The music stopped, or the page goes away: tell the server if it knows less. */
function settle() {
  clearTimeout(pauseTimer);
  pauseTimer = null;
  if (last) send(last.plId);
}

const unsent = (m) => m.sent < 0 || Math.abs(m.t - m.sent) >= STEP;

function send(plId) {
  const m = marks[plId];
  if (!m || !unsent(m) || !get(online)) return Promise.resolve();
  const was = m.sent;
  m.sent = m.t;
  const age = Math.max(0, Math.round((Date.now() - m.at) / 1000));
  return api.playlistResume(plId, { id: m.id, place: m.place, position: m.t, age }).then(
    (r) => {
      if (marks[plId] === m) keep(plId, m); // what the server knows is worth a write
      heardFromServer(plId, r?.resume);
    },
    (e) => {
      // Gone, or no longer ours to read: nothing to say about it again.
      if (e?.status === 404 || e?.status === 400) return keep(plId, null);
      if (marks[plId] === m) keep(plId, { ...m, sent: was });
    }
  );
}

async function sendAll() {
  const due = Object.entries(marks).filter(([, m]) => unsent(m));
  for (const [plId] of due.sort((a, b) => b[1].at - a[1].at).slice(0, MAX_SENDS)) await send(plId);
}

let started = false;
/** Follows the player from here on; what an earlier visit could not say goes out. */
export function initPlaylistMarks() {
  // The driven player writes its own.
  if (started || REMOTE) return;
  started = true;
  player.subscribe(follow);
  reconnectedAt.subscribe((n) => n && sendAll());
  window.addEventListener("pagehide", settle);
  sendAll();
}

onOwnerChange(() => {
  clearTimeout(pauseTimer);
  pauseTimer = null;
  last = null;
  marks = activeOwner() ? load() : {};
  marksMoved.update((n) => n + 1);
});
