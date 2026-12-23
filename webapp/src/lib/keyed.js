// The rows of a keyed `{#each}`, each with a key of its own.
//
// Svelte throws `each_key_duplicate` in production when two rows share one, and
// the whole page dies; what a row says of itself can come twice (a title on a
// single and on its album, a record under two artists, an entity with no id at
// all). The first keeps its key, a repeat is numbered: nothing is hidden, and
// the index `i` of the block stays the list's own.
//
//   {#each keyed(albums, entityRef) as { item: a, rowKey } (rowKey)}
//
// test/keyed.test.mjs keeps every block on it, but those keyed by the row's own
// `id`, by position, or over a constant.
export function keyed(list, keyOf) {
  const taken = new Set();
  const counts = new Map();
  return Array.from(list || [], (item, i) => {
    const own = String(keyOf(item, i) ?? "");
    let rowKey = own;
    while (taken.has(rowKey)) {
      const rank = (counts.get(own) || 0) + 1;
      counts.set(own, rank);
      rowKey = `${own}#${rank}`;
    }
    taken.add(rowKey);
    return { item, rowKey };
  });
}
