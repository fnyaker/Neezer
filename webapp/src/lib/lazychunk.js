// A screen whose code is fetched when it is opened can FAIL to arrive: a phone
// on a bad link, or a page still running a build the server has replaced. The
// router then rendered nothing, for ever, and the shell's own lazy screens
// (the invitation, a party, a public playlist…) stayed on « … » (audit
// webroutes01-02 and -03). This is the pure half of the answer: what the
// failure is called, and what « Réessayer » does.

/** The failure, in the shape `LoadFailed.svelte` and `failureCause` read. */
export function chunkError(err, online = true) {
  if (!online) return { status: 0, message: "network", offline: true };
  const text = err && err.message ? String(err.message) : "";
  // A stale build asks for a file the server no longer has: say so, the
  // browser's own sentence ("Failed to fetch dynamically imported module")
  // names neither the cause nor what to do.
  return {
    message: "le code de cet écran n'a pas pu être téléchargé",
    detail: text,
  };
}

/**
 * What a press on « Réessayer » does. The first press asks for the chunk
 * again; if that already failed once while the link is up, the file is gone
 * (a newer build replaced it), and only a reload — which boots the build the
 * service worker has staged — can bring the screen back.
 */
export function retryPlan(failedRetries, online = true) {
  return online && failedRetries >= 1 ? "reload" : "import";
}

// The failure of the route being rendered, handed from the loader to the
// component that shows it (routes/ChunkFailed.svelte reads it once, on mount).
let pending = null;

/**
 * Wrap a route's `() => import(...)`: a rejection resolves to `Failed`, the
 * component that prints the cause and retries, instead of leaving the router
 * with nothing to render.
 */
export function lazyRoute(load, Failed, isOnline = () => navigator.onLine !== false) {
  return async () => {
    try {
      return await load();
    } catch (e) {
      pending = { load, error: chunkError(e, isOnline()) };
      return Failed;
    }
  };
}

/** The failure `lazyRoute` just recorded (once). */
export function takeFailure() {
  const f = pending;
  pending = null;
  return f;
}
