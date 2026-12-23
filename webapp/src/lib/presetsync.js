// The account's copy of the presets, without a browser: what to send, and what
// the device holds after an answer. The device's list (`fx.presets`) stays what
// the card reads and writes, offline or not; this file only compares it with
// the state the account last gave, so a change is seen whoever made it (the
// card, a remote control, an older build of the app).
//
// The server's half is `neezer/webui/soundpresets.py` (the last write wins, a
// deletion is dated); the phone's is `nz-core/src/audiofx/account.rs`, held to
// the same answers by `test/vectors/presetsync.json`.

/** Nothing exchanged yet with `user`. */
export const freshSync = (user = null) => ({ user, base: {}, pending: {}, last: 0 });

const n3 = (v) => (Number.isFinite(+v) ? +v : 0).toFixed(3).replace(/^-(0\.000)$/, "$1");

/** What a preset IS, in one comparable line: its name, its mark, its sound. */
export function signature(p) {
  return [
    String(p.name || "Sans nom"),
    p.fav ? "1" : "0",
    p.eq === false ? "0" : "1",
    (Array.isArray(p.bands) ? p.bands : []).map(n3).join(","),
    n3(p.bass),
    p.gain == null ? "-" : n3(p.gain),
    p.gainAuto == null ? "-" : p.gainAuto ? "1" : "0",
    p.norm || "off",
    p.normStep || "",
  ].join("|");
}

/** The row as the account answers it, in the shape the device stores. */
function stored(row) {
  const { id, name, fav, eq, bands, bass, gain, gainAuto, norm, normStep } = row;
  const out = { id, name, eq, bands, bass, norm };
  if (normStep) out.normStep = normStep;
  if (gain != null) out.gain = gain;
  if (gainAuto != null) out.gainAuto = gainAuto;
  if (fav) out.fav = true;
  return out;
}

/**
 * Another account on this device: the presets the last one holds safely leave
 * with it, the ones it never received stay.
 */
export function forUser(state, list, user) {
  const s = state && state.base && state.pending ? state : null;
  if (s && s.user === user) return { state: s, list };
  if (!s || !s.user) return { state: freshSync(user), list };
  return {
    state: freshSync(user),
    list: list.filter((p) => s.base[p.id]?.sig !== signature(p)),
  };
}

/** Compare the list with what the account holds; what differs is dated `now`. */
export function note(state, list, now) {
  // The first meeting: the presets were here before the account had any. They
  // are dated from before everything, so an old one never beats a deletion.
  const first = !state.last && !Object.keys(state.base).length;
  const pending = {};
  let last = state.last;
  const at = () => (last = first ? 1 : Math.max(Math.floor(now), last + 1));
  const seen = new Set();
  for (const p of list) {
    if (!p || typeof p.id !== "string" || seen.has(p.id)) continue;
    seen.add(p.id);
    const sig = signature(p);
    const was = state.pending[p.id];
    if (state.base[p.id]?.sig === sig) continue;
    pending[p.id] = was && was.sig === sig ? was : { at: at(), sig };
  }
  for (const id of Object.keys(state.base)) {
    if (seen.has(id)) continue;
    const was = state.pending[id];
    pending[id] = was && was.gone ? was : { at: at(), gone: true };
  }
  return { ...state, pending, last };
}

/** Is there anything the account does not know (and did not refuse as it is)? */
export function unsent(state) {
  return Object.values(state?.pending || {}).some((p) => !p.refused);
}

/** The body of the request, or null: then a read is enough. */
export function outgoing(state, list) {
  if (!unsent(state)) return null;
  const gone = Object.entries(state.pending)
    .filter(([, p]) => p.gone)
    .map(([id, p]) => ({ id, at: p.at, gone: true }))
    .sort((a, b) => a.at - b.at || (a.id < b.id ? -1 : 1));
  // The deletions first: they make the room the others may need.
  const rows = list
    .filter((p, i) => state.pending[p.id] && !state.pending[p.id].gone && list.findIndex((x) => x.id === p.id) === i)
    .map((p) => ({ ...p, at: state.pending[p.id].at }));
  return [...gone, ...rows];
}

/**
 * The device's list and state after `answer`. `sent` is the state the request
 * was made from: what changed since then is kept, and still to send. The
 * device's order is kept, what other devices added comes after.
 */
export function merged(state, list, answer, sent) {
  const theirs = new Map((answer.presets || []).map((p) => [p.id, p]));
  const refused = new Set(answer.refused || []);
  const base = {};
  let last = state.last;
  for (const [id, p] of theirs) {
    base[id] = { at: p.at, sig: signature(stored(p)) };
    last = Math.max(last, p.at);
  }
  const pending = {};
  for (const [id, p] of Object.entries(state.pending)) {
    const was = sent?.pending?.[id];
    if (!was || was.at !== p.at) pending[id] = p;
    else if (refused.has(id)) pending[id] = { ...p, refused: true };
  }
  const next = [];
  const placed = new Set();
  for (const p of list) {
    if (pending[p.id] && !pending[p.id].gone) next.push(p);
    else if (theirs.has(p.id)) next.push(stored(theirs.get(p.id)));
    else continue;
    placed.add(p.id);
  }
  for (const [id, p] of theirs) if (!placed.has(id) && !pending[id]?.gone) next.push(stored(p));
  return { list: next, state: { ...state, base, pending, last } };
}
