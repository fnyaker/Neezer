// Row-level edits of Réglages → « Appareils et amis » (LanSettings.svelte).
//
// The screen is optimistic: a rename, a revoke, a scope change paints at once
// and is undone if the server refuses. The undo used to put back a snapshot of
// the WHOLE list taken before the request, so a refusal on one row also undid
// whatever another row had done meanwhile (a revoked tablet came back as
// active). These put back ONE row, and leave the rest of the list as it is now
// (audit webcomp02-N). `upsertFriend` keeps one row per account: adding a
// friend twice is idempotent on the server and must be on the screen too
// (audit webcomp02-M).

/**
 * The `friends` payload with `friend` in it once: replaced in place when the
 * account is already listed, appended otherwise.
 */
export function upsertFriend(payload, friend) {
  const base = payload || { shares_to: [], trusted_by: [] };
  if (!friend || friend.user_id == null) return base;
  const id = String(friend.user_id);
  const list = base.shares_to || [];
  const at = list.findIndex((f) => String(f.user_id) === id);
  const shares = at < 0 ? [...list, friend] : list.map((f, i) => (i === at ? { ...f, ...friend } : f));
  return { ...base, shares_to: shares };
}

/**
 * One friend's scope set to `all` and/or `playlists`, the playlists kept as
 * the `{id, title}` pairs the server sends (lib/lan.js#withScope turns them
 * into strings, which `sharedIds` then reads as "undefined").
 */
export function setFriendScope(payload, userId, { all, playlists } = {}) {
  if (!payload) return payload;
  const id = String(userId);
  const shares = (payload.shares_to || []).map((f) => {
    if (String(f.user_id) !== id) return f;
    const next = { ...f };
    if (typeof all === "boolean") next.all = all;
    if (Array.isArray(playlists)) {
      next.playlists = playlists.map((p) =>
        p && typeof p === "object" ? { id: String(p.id), title: p.title ?? "" } : { id: String(p), title: "" }
      );
    }
    return next;
  });
  return { ...payload, shares_to: shares };
}

/**
 * `item` back in `list` at (about) `index` when no row with its key is there
 * any more; the list unchanged when it is. Used to undo a removal without
 * undoing anything else.
 */
export function putBack(list, item, index, key = (x) => x?.id) {
  const rows = list || [];
  if (!item) return rows;
  const k = String(key(item));
  if (rows.some((r) => String(key(r)) === k)) return rows;
  const at = Math.max(0, Math.min(rows.length, Number.isInteger(index) ? index : rows.length));
  return [...rows.slice(0, at), item, ...rows.slice(at)];
}

/** The `friends` payload with one removed friend put back (see `putBack`). */
export function putFriendBack(payload, friend, index) {
  const base = payload || { shares_to: [], trusted_by: [] };
  return { ...base, shares_to: putBack(base.shares_to, friend, index, (f) => f?.user_id) };
}
