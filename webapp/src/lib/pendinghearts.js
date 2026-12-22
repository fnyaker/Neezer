// Hearts put on a playlist the server is still importing (`"pending": true` in
// the answer of `POST /favorite/playlist`; neezer/webui/favimport.py). The
// heart stays lit; `GET /favorites/pending` says how it ended.
//
// It is asked only while THIS device remembers such a heart: 3 s after the tap
// (or the launch), then further and further apart up to a minute; never while
// the page is hidden or the link is down, and it yields to what plays. A heart
// that is in the answer no more is done; one that failed is said once, by the
// device that remembers it. The server keeps both across a restart.
export const FIRST_MS = 3000;
export const GROWTH = 1.7;
export const MAX_MS = 60000;

/**
 * @param ask     () -> { pending: [{ deezer_id, title, state, error }] }
 * @param load    () -> { [id]: { title, at } }, what the device remembers
 * @param save    (hearts) -> void
 * @param allowed () -> bool: visible, online, signed in
 * @param busy    (id) -> bool: a tap on that heart is on its way
 * @param ended   (id, { title, error }) -> void, `error` null when it is there
 */
export function createPendingHearts({ ask, load, save, allowed, busy = () => false, ended, now = Date.now }) {
  let timer = null;
  let asking = false;
  let delay = FIRST_MS;
  let run = 0; // an answer asked for another account is nobody's

  const stop = () => {
    clearTimeout(timer);
    timer = null;
  };
  function arm() {
    if (timer || asking || !allowed() || !Object.keys(load()).length) return;
    timer = setTimeout(look, delay);
    delay = Math.min(MAX_MS, Math.round(delay * GROWTH));
  }

  async function look() {
    timer = null;
    if (!allowed()) return;
    const mine = run;
    const asked = now();
    asking = true;
    let rows = null;
    try {
      const answer = await ask();
      rows = Array.isArray(answer?.pending) ? answer.pending : [];
    } catch (err) {
      if (err?.status === 404) rows = []; // a server that knows nothing of it
    }
    if (mine !== run) return;
    asking = false;
    if (rows) {
      const said = new Map(rows.map((row) => [String(row.deezer_id), row]));
      // Read again: another tab, or a tap, may have settled one meanwhile.
      const kept = load();
      const over = [];
      for (const [id, heart] of Object.entries(kept)) {
        if (heart.at >= asked || busy(id)) continue;
        const row = said.get(id);
        if (row && row.state !== "failed") continue;
        delete kept[id];
        over.push([id, { title: row?.title || heart.title || "", error: row ? row.error || "" : null }]);
      }
      if (over.length) save(kept);
      for (const [id, end] of over) ended(id, end);
    }
    arm();
  }

  return {
    has: (id) => String(id) in load(),
    add(id, title = "") {
      save({ ...load(), [String(id)]: { title, at: now() } });
      delay = FIRST_MS;
      stop();
      arm();
    },
    remove(id) {
      const kept = load();
      if (!(String(id) in kept)) return;
      delete kept[String(id)];
      save(kept);
      if (!Object.keys(kept).length) stop();
    },
    /** The page shows again, the link is back, the app starts, somebody signed in. */
    resume() {
      delay = FIRST_MS;
      stop();
      arm();
    },
    pause: stop,
    /** Another account, or none. */
    forget() {
      run += 1;
      asking = false;
      stop();
    },
  };
}
