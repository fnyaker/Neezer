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
// Returns the name of a `player` method, or null when the key is not ours.

export function playerShortcut(e) {
  if (!e || e.defaultPrevented) return null;
  const mod = !!(e.ctrlKey || e.metaKey);
  if (e.key === "ArrowRight") return mod && !e.altKey ? "skipNext" : null;
  if (e.key === "ArrowLeft") return mod && !e.altKey ? "prev" : null;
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
