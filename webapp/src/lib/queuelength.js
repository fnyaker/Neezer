/** Seconds of what follows the playing row. A track of unknown length counts for
 *  nothing: 0 says « not known », and the queue's head then says only the count. */
export function secondsAfter(items, idx) {
  let sum = 0;
  for (let i = Math.max(0, idx + 1); i < (items?.length || 0); i++) sum += Number(items[i]?.duration) || 0;
  return sum;
}
