// What the show page does with an answer that is only ONE PAGE of a show.
//
// `/api/podcast/<id>` is paginated (50 episodes). The page's poll — the archive
// count, a transcript's progress — re-reads the first page; assigning that
// answer whole threw away every episode « Charger plus d'épisodes » had added
// and left the cursor pointing past rows no longer on screen, so the next
// press skipped a block of episodes. The poll therefore MERGES: the show's own
// fields come from the answer, the episodes already listed are refreshed in
// place, and what the answer holds that the list does not goes where the answer
// puts it: at the head for an episode published meanwhile, after its neighbour
// for an older one that slid into the page because another left the show.

/**
 * @param {object|null} current the show on screen (its episodes may span pages)
 * @param {object} fresh the first page, just read
 * @returns {object} the show to put on screen
 */
export function mergeShowPoll(current, fresh) {
  if (!current || !fresh) return fresh || current;
  const have = current.episodes || [];
  const got = fresh.episodes || [];
  const byId = new Map(got.map((ep) => [String(ep.id), ep]));
  const known = new Set(have.map((ep) => String(ep.id)));
  const head = [];
  const after = new Map(); // a listed episode's id -> the new ones that follow it
  let last = null;
  for (const ep of got) {
    const id = String(ep.id);
    if (known.has(id)) last = id;
    else if (last === null) head.push(ep);
    else after.set(last, [...(after.get(last) || []), ep]);
  }
  return {
    ...current,
    ...fresh,
    episodes: [
      ...head,
      ...have.flatMap((ep) => [byId.get(String(ep.id)) || ep, ...(after.get(String(ep.id)) || [])]),
    ],
  };
}

/** How many episodes the show holds, not how many are listed so far. */
export function showEpisodeCount(show, listed = 0) {
  const total = Number(show && show.episode_count);
  return Number.isFinite(total) && total > listed ? total : listed;
}
