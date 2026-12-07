// How long a status poll waits after it FAILED (audit webroutes01-10).
//
// A job's progress is polled on a short, fixed period while the answers come.
// A poll that fails is another matter: retried on that same period for ever it
// is a request every two seconds into a dead link, and the screen keeps
// showing the last progress as if the job were merely slow. So the wait
// doubles from `base` to `cap`, and from the second failure in a row the
// screen says why (`shouldSay`).

export function failureDelay(failures, base = 2000, cap = 30000) {
  const n = Math.max(1, Math.floor(Number(failures) || 1));
  return Math.min(cap, base * 2 ** Math.min(n - 1, 10));
}

/** One failed poll is a blip; two in a row are worth a sentence. */
export function shouldSay(failures) {
  return failures >= 2;
}
