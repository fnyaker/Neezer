// Keep the queue topped up so a radio plays endlessly without a gap.
//
// The trigger runs on EVERY player-store notification (~4×/s during playback),
// so this function's job is to ask the server as rarely as possible. Three
// guards do that, all load-bearing:
//
//  - `exhausted`: a source that returned only tracks already in the queue will
//    return them again, so the same (source, queue length) is never asked
//    twice. Without it, a radio whose tracks were all queued already turned
//    into a permanent request storm — a /api/radio/track call every ~250ms for
//    hours, pegging the main thread until the UI stopped responding to taps.
//  - `MIN_GAP`: a floor between two attempts of one queue whatever the reason.
//    The top-up fires with three tracks (many minutes of audio) still to play,
//    so nothing here is time-critical — and no future change to the conditions
//    can turn this back into a hot loop.
//  - the QUEUE it was asked for (`player.queueId()`): the answer lands seconds
//    later on a phone. Another queue started meanwhile must not receive it, a
//    « Vider la file » must not be refilled by it, and the new queue's own
//    top-up does not wait for it.
import { get } from "svelte/store";

const MIN_GAP = 5000;
const BUFFER = 3; // titles still to play

export function createTopup({ player, online, seedOf, ask, onExhausted = () => {}, now = Date.now }) {
  let asking = null; // the queue whose request is in flight
  let exhausted = null;
  let last = { id: null, at: 0 };
  return async function ensureUpcoming() {
    if (!get(online)) return; // a radio needs the network
    const s = get(player);
    if (!s.autoplay || s.index < 0) return;
    if (s.index < s.queue.length - BUFFER) return; // still buffered
    const id = player.queueId();
    if (asking === id) return;
    const cur = s.queue[s.index];
    if ((cur && cur.podcast) || (s.context && s.context.kind === "podcast")) return;
    // The Flow chooses its next title itself, late (lib/flow.js#tick).
    if (s.context && s.context.kind === "flow") return;
    const seed = seedOf(s);
    if (!seed) return;
    const key = `${seed.kind + ":" + seed.id}|${s.queue.length}`;
    if (key === exhausted) return;
    if (last.id === id && now() - last.at < MIN_GAP) return;
    last = { id, at: now() };
    asking = id;
    try {
      const more = await ask(s);
      if (player.queueId() !== id) return;
      // extend() reports what it actually appended: nothing means this source
      // has no more to give at this queue length, so stop asking it.
      if (!player.extend(more)) {
        exhausted = key;
        onExhausted(key);
      }
    } catch {
      /* the next title asks again */
    } finally {
      if (asking === id) asking = null;
    }
  };
}
