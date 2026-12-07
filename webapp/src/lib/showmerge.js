// What the show page does with an answer that is only ONE PAGE of a show.
//
// `/api/podcast/<id>` is paginated (50 episodes). The page's poll — the archive
// count, a transcript's progress — re-reads the first page; assigning that
// answer whole threw away every episode « Charger plus d'épisodes » had added
// and left the cursor pointing past rows no longer on screen, so the next
// press skipped a block of episodes. The poll therefore MERGES: the show's own
// fields come from the answer, the episodes already listed are refreshed in
// place, and what the answer holds that the list does not (an episode
// published meanwhile) goes to the head, where the newest ones are.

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
  const added = got.filter((ep) => !known.has(String(ep.id)));
  return {
    ...current,
    ...fresh,
    episodes: [...added, ...have.map((ep) => byId.get(String(ep.id)) || ep)],
  };
}

/** How many episodes the show holds, not how many are listed so far. */
export function showEpisodeCount(show, listed = 0) {
  const total = Number(show && show.episode_count);
  return Number.isFinite(total) && total > listed ? total : listed;
}
