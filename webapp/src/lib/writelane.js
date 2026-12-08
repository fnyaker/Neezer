// One write lane per key: the taps on one heart reach the server in the order
// they were made, and a tap overtaken while it waited is not sent at all (the
// native core's `actions/lanes.rs`, same rule). Two quick taps used to send two
// requests at once; on a mobile link they could land in either order and leave
// the server liked under an empty heart.

const lanes = new Map();

// Runs `write` after every earlier write of `key`. Resolves
// `{ sent, latest }`: `sent` false when a newer tap overtook this one before it
// left (nothing was sent), `latest` whether no newer tap exists once it ends.
// A failure rethrows the cause with `superseded` set when a newer tap owns the
// key, so the caller does not roll back what that tap drew.
export function laneWrite(key, write) {
  let lane = lanes.get(key);
  if (!lane) {
    lane = { latest: 0, pending: 0, tail: Promise.resolve() };
    lanes.set(key, lane);
  }
  const number = ++lane.latest;
  lane.pending += 1;
  const isLatest = () => lane.latest === number;
  const run = lane.tail.then(async () => {
    if (!isLatest()) return { sent: false, latest: false };
    try {
      await write();
    } catch (err) {
      // The API's errors are plain objects ({ status, message, body }): they
      // are kept as they are, so the caller can still name the cause (an
      // `Error(String(err))` read « [object Object] » with no status).
      const cause =
        err instanceof Error ? err : err && typeof err === "object" ? { ...err } : new Error(String(err));
      cause.superseded = !isLatest();
      throw cause;
    }
    return { sent: true, latest: isLatest() };
  });
  lane.tail = run.catch(() => {});
  const done = () => {
    lane.pending -= 1;
    if (lane.pending === 0 && lanes.get(key) === lane) lanes.delete(key);
  };
  run.then(done, done);
  return run;
}

// Lanes still holding a write (tests).
export const laneCount = () => lanes.size;
