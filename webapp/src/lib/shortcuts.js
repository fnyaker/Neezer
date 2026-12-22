// The shell's player shortcuts, as ONE pure decision (App.svelte#onKey).
//
// Two rules, each paid for (audit webroutes01-01 and -12):
//
// - A key held with Ctrl, Cmd or Alt belongs to the browser or the system.
//   Ctrl+R used to cycle the repeat mode on its way to the reload (and the
//   mode is persisted), Ctrl+S reshuffled the live queue, Cmd+M muted. Only
//   the two arrows are shortcuts WITH a modifier (Ctrl/Cmd+→ and ←).
// - A screen that owns a key keeps the player out of it. The genre studio is
//   driven from the keyboard («s» skips a candidate, Espace previews it): the
//   shell answered the same press, so every skip toggled the shuffle and
//   stopping a preview restarted the queue. A screen listens in the CAPTURE
//   phase and calls `preventDefault()` on what it consumes; this decision then
//   returns nothing for an event already `defaultPrevented`.
//
// Returns the name of a `player` method, « seekForward » / « seekBack » (SEEK_S,
// Shift + an arrow), or null when the key is not ours. A HELD Shift+arrow is one jump: each one can cost a request.
export const SEEK_S = 10;

/** Where a jump of ± SEEK_S lands: inside the title, and never on its last
 *  quarter of a second (that would be « suivant », a key of its own). */
export function seekTarget(action, position, duration) {
  const to = (position || 0) + (action === "seekBack" ? -SEEK_S : SEEK_S);
  return Math.max(0, Math.min(to, duration - 0.25));
}

export function playerShortcut(e) {
  if (!e || e.defaultPrevented) return null;
  const mod = !!(e.ctrlKey || e.metaKey);
  if (e.key === "ArrowRight" || e.key === "ArrowLeft") {
    const right = e.key === "ArrowRight";
    if (e.altKey) return null;
    if (mod) return right ? "skipNext" : "prev";
    return e.shiftKey && !e.repeat ? (right ? "seekForward" : "seekBack") : null;
  }
  if (mod || e.altKey) return null;
  switch (e.key) {
    case " ":
      return "toggle";
    case "m":
      return "toggleMute";
    case "s":
      return "toggleShuffle";
    case "r":
      return "cycleRepeat";
    default:
      return null;
  }
}
