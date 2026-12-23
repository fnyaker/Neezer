// The last order of a playlist the SERVER is known to hold.
//
// The playlist page edits optimistically and saves through one serialized
// chain; a removal is sent as an INDEX, resolved by the server against its
// own order. So the list on screen may only ever be "the confirmed order plus
// the operations still queued": the day a refused operation is left painted,
// the next index names another title and the server deletes the wrong one
// (audit WEBROUTES02-08/-09). This ledger is that confirmed order. Every
// operation the server accepted is replayed on it, in the order it was sent;
// a refusal puts the page back on `tracks()` and drops what was queued.

export function createLedger() {
  let confirmed = [];
  return {
    /** A payload from the server (first load, resync, reload). */
    reset(list) {
      confirmed = Array.isArray(list) ? list.slice() : [];
    },
    /** The server accepted the removal of the title at `index`. */
    removed(index) {
      if (index < 0 || index >= confirmed.length) return;
      confirmed = confirmed.filter((_, i) => i !== index);
    },
    /** The server accepted these titles, at the end of the list or at `at`. */
    added(batch, at = confirmed.length) {
      confirmed = [...confirmed.slice(0, at), ...(batch || []), ...confirmed.slice(at)];
    },
    /** The server accepted this order (the rows as the page held them). */
    reordered(list) {
      if (Array.isArray(list)) confirmed = list.slice();
    },
    /** A copy: the page owns the array it paints. */
    tracks() {
      return confirmed.slice();
    },
  };
}

/** What a refused mutation calls for, by cause. `conflict` and `gone` already
 *  have their own paths on the page; every other refusal restores the
 *  confirmed list and drops the queue, and a refusal that does not say
 *  whether the write happened (5xx, 429, a proxy's answer) also re-reads the
 *  playlist once. */
export function refusalPlan(err) {
  const status = err?.status;
  if (status === 409) return { kind: "conflict", restore: false, resync: false };
  if (status === 404) return { kind: "gone", restore: false, resync: false };
  if (status === 403) return { kind: "forbidden", restore: true, resync: false };
  if (err?.offline || status === 0) return { kind: "offline", restore: true, resync: false };
  return { kind: "refused", restore: true, resync: true };
}
