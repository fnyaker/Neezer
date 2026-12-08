// Following a server job from a screen: read its state now and then, for as
// long as the screen is open and the job runs — and not one request more.
//
// Three cards (Réglages → Serveur's credits backfill, the auto-match panel of
// « Indisponibles », the account picker's refresh) each had their own loop, and
// each had the same two holes:
//  - a read in flight when the card closed came back after `onDestroy` and armed
//    a new timer, so the card went on polling for the whole job, invisibly, and
//    toasted its end on another screen;
//  - one failed read was taken as a verdict: the progress vanished or froze and
//    the following stopped for good, on a phone link where one request in a
//    hundred simply does not come back.
// Here a read that lands after `stop()` is dropped, and a failed read is retried
// with a doubling delay (capped), its cause handed to the card so it can say it.

/**
 * @param {object} o
 * @param {() => Promise<any>} o.read             one status request
 * @param {(data: any) => boolean} o.onData        apply it; true = keep following
 * @param {(err: any, failures: number) => boolean} [o.onError]
 *        say it; false = stop (a 403, say). Default: keep retrying.
 * @param {number} [o.every]     ms between reads while the job runs
 * @param {number} [o.maxDelay]  cap of the back-off after failures
 */
export function pollJob({
  read,
  onData,
  onError = () => true,
  every = 1500,
  maxDelay = 15000,
  setTimer = (fn, ms) => setTimeout(fn, ms),
  clearTimer = (t) => clearTimeout(t),
}) {
  let alive = true;
  let timer = null;
  let failures = 0;
  let inflight = false;

  function arm(ms) {
    if (!alive) return;
    if (timer !== null) clearTimer(timer);
    timer = setTimer(tick, ms);
  }

  async function tick() {
    timer = null;
    if (!alive || inflight) return;
    inflight = true;
    let data;
    try {
      data = await read();
    } catch (err) {
      inflight = false;
      if (!alive) return;
      failures += 1;
      if (onError(err, failures) !== false) arm(Math.min(maxDelay, every * 2 ** failures));
      return;
    }
    inflight = false;
    if (!alive) return;
    failures = 0;
    if (onData(data)) arm(every);
  }

  return {
    /** Read now (a mount, a « Réessayer »). */
    now() {
      if (timer !== null) clearTimer(timer);
      timer = null;
      return tick();
    },
    /** Read after the usual delay (right after starting a job). */
    later(ms = every) {
      arm(ms);
    },
    /** The card is gone: nothing more is asked, nothing that lands is applied. */
    stop() {
      alive = false;
      if (timer !== null) clearTimer(timer);
      timer = null;
    },
    get alive() {
      return alive;
    },
    get failures() {
      return failures;
    },
  };
}
